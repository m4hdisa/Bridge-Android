package main

// Connections inside an OpenVPN tunnel: gVisor's TCP/IP stack turns them into the packets the tunnel
// carries, so Windows gets no network adapter and nothing but Bridge uses the tunnel.

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/icmp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

// Small enough that a packet with OpenVPN's own bytes around it still fits every line.
const tunnelMTU = 1360

func newBigReader(r io.Reader) io.Reader { return bufio.NewReaderSize(r, 1<<17) }

// Tunnel is an open OpenVPN tunnel with a network stack on it.
type Tunnel struct {
	vpn    *VPN
	stack  *stack.Stack
	link   *channel.Endpoint
	names  *Resolver
	cancel context.CancelFunc
}

// openTunnel connects over conn, which it owns from here on.
func openTunnel(ctx context.Context, conn net.Conn, config VPNConfig) (*Tunnel, error) {
	t := &Tunnel{link: channel.New(2048, tunnelMTU, "")}
	t.stack = stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol, icmp.NewProtocol4},
	})
	// Far servers (Japan from Iran) need room for what is on the way.
	recv := tcpip.TCPReceiveBufferSizeRangeOption{Min: 4096, Default: 1 << 20, Max: 8 << 20}
	send := tcpip.TCPSendBufferSizeRangeOption{Min: 4096, Default: 1 << 20, Max: 8 << 20}
	sack, moderate := tcpip.TCPSACKEnabled(true), tcpip.TCPModerateReceiveBufferOption(true)
	control := tcpip.CongestionControlOption("cubic")
	for _, o := range []tcpip.SettableTransportProtocolOption{&recv, &send, &sack, &moderate, &control} {
		_ = t.stack.SetTransportProtocolOption(tcp.ProtocolNumber, o)
	}
	if err := t.stack.CreateNIC(1, t.link); err != nil {
		return nil, errors.New(err.String())
	}
	t.stack.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}})

	vpn, err := openVPN(ctx, conn, config, func(packet []byte) {
		if header.IPVersion(packet) != header.IPv4Version {
			return
		}
		p := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(append([]byte(nil), packet...))})
		t.link.InjectInbound(ipv4.ProtocolNumber, p)
		p.DecRef()
	})
	if err != nil {
		t.stack.Close()
		return nil, err
	}
	t.vpn = vpn
	if err := t.stack.AddProtocolAddress(1, tcpip.ProtocolAddress{Protocol: ipv4.ProtocolNumber, AddressWithPrefix: tcpip.AddrFrom4(vpn.Address.As4()).WithPrefix()}, stack.AddressProperties{}); err != nil {
		t.Close()
		return nil, errors.New(err.String())
	}
	run, cancel := context.WithCancel(context.Background())
	t.cancel = cancel
	go func() {
		for {
			p := t.link.ReadContext(run)
			if p == nil {
				return
			}
			view := p.ToView()
			_ = vpn.Send(view.AsSlice())
			view.Release()
			p.DecRef()
		}
	}()
	go func() {
		<-vpn.Done()
		t.Close()
	}()
	// Names are asked inside the tunnel, encrypted, so neither this line nor who runs the server reads them.
	t.names = newResolver()
	t.names.alone = true
	t.names.http = &http.Client{Timeout: 6 * time.Second, Transport: &http.Transport{
		DialContext:         func(ctx context.Context, _, address string) (net.Conn, error) { return t.dialIP(ctx, address) },
		TLSHandshakeTimeout: 6 * time.Second, ForceAttemptHTTP2: true, IdleConnTimeout: 90 * time.Second,
	}}
	return t, nil
}

func (t *Tunnel) Close() {
	t.vpn.Close()
	if t.cancel != nil {
		t.cancel()
	}
	t.stack.Close()
}

func (t *Tunnel) Done() <-chan struct{} { return t.vpn.Done() }

func fullAddress(a netip.AddrPort) tcpip.FullAddress {
	return tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(a.Addr().AsSlice()), Port: a.Port()}
}

func (t *Tunnel) dialIP(ctx context.Context, address string) (net.Conn, error) {
	a, err := netip.ParseAddrPort(address)
	if err != nil {
		return nil, err
	}
	a = netip.AddrPortFrom(a.Addr().Unmap(), a.Port())
	if !a.Addr().Is4() {
		return nil, &refusal{"that it has no IPv6"}
	}
	conn, err := gonet.DialContextTCP(ctx, t.stack, fullAddress(a), ipv4.ProtocolNumber)
	if err != nil {
		return nil, err
	}
	return conn, nil
}

// resolve gives address with a number instead of a name.
func (t *Tunnel) resolve(ctx context.Context, address string) (string, error) {
	host, port, err := net.SplitHostPort(address)
	if err != nil {
		return "", err
	}
	ips, err := t.names.Lookup(ctx, host)
	if err != nil {
		return "", err
	}
	return net.JoinHostPort(ips[0], port), nil
}

func (t *Tunnel) Dial(ctx context.Context, address string) (net.Conn, error) {
	at, err := t.resolve(ctx, address)
	if err != nil {
		return nil, err
	}
	return t.dialIP(ctx, at)
}

// ListenUDP opens a port inside the tunnel that any address can be reached from.
func (t *Tunnel) ListenUDP() (net.PacketConn, error) {
	return gonet.DialUDP(t.stack, &tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(t.vpn.Address.AsSlice())}, nil, ipv4.ProtocolNumber)
}

// probe fetches a small page through the tunnel; the time is that of the request alone.
func (t *Tunnel) probe(ctx context.Context) (int64, error) {
	ctx, cancel := context.WithTimeout(ctx, probeTimeout)
	defer cancel()
	// Numbers, not names: this tells whether the tunnel carries traffic, whatever DNS does.
	began := time.Now()
	conn, err := t.dialIP(ctx, "1.1.1.1:80")
	if err != nil {
		return 0, err
	}
	defer conn.Close()
	_ = conn.SetDeadline(began.Add(probeTimeout))
	if _, err := fmt.Fprint(conn, "GET /cdn-cgi/trace HTTP/1.1\r\nHost: 1.1.1.1\r\nConnection: close\r\n\r\n"); err != nil {
		return 0, err
	}
	res, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil {
		return 0, err
	}
	_ = res.Body.Close()
	return time.Since(began).Milliseconds(), nil
}

// speed downloads for a moment and returns the megabits per second. Opening the connection, which takes a
// far server several seconds, is not part of it.
func (t *Tunnel) speed(limit time.Duration) float64 {
	ctx, cancel := context.WithTimeout(context.Background(), 3*limit)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, "GET", "https://speed.cloudflare.com/__down?bytes=8000000", nil)
	if err != nil {
		return 0
	}
	res, err := (&http.Transport{DialContext: t.DialAny, DisableKeepAlives: true}).RoundTrip(req)
	if err != nil {
		return 0
	}
	defer res.Body.Close()
	began := time.Now()
	defer time.AfterFunc(limit, cancel).Stop()
	got, _ := io.Copy(io.Discard, res.Body)
	return float64(got) * 8 / 1e6 / time.Since(began).Seconds()
}

// DialAny is Dial for an http.Transport.
func (t *Tunnel) DialAny(ctx context.Context, _, address string) (net.Conn, error) {
	return t.Dial(ctx, address)
}
