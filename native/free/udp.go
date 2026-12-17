package main

// UDP through SOCKS5 (RFC 1928, section 7), for calls and games.

import (
	"context"
	"encoding/binary"
	"errors"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"time"
)

// Port opens a UDP port inside the tunnel in use.
func (t *Tunnels) Port(ctx context.Context) (net.PacketConn, func(context.Context, string) (string, error), error) {
	r, err := t.current(ctx)
	if err != nil {
		return nil, nil, err
	}
	p, err := r.ListenUDP()
	return p, r.resolve, err
}

// associate serves one UDP association; it lasts as long as the connection that asked for it.
func associate(ctx context.Context, c net.Conn, network datagrams) {
	local, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		reply(c, socksFailed)
		return
	}
	defer local.Close()
	d, cancel := context.WithTimeout(ctx, 10*time.Second)
	far, resolve, err := network.Port(d)
	cancel()
	if err != nil {
		reply(c, socksFailed)
		return
	}
	defer far.Close()
	at := local.LocalAddr().(*net.UDPAddr)
	if _, err := c.Write(binary.BigEndian.AppendUint16([]byte{5, socksOK, 0, 1, 127, 0, 0, 1}, uint16(at.Port))); err != nil {
		return
	}

	var mu sync.Mutex
	var program *net.UDPAddr // who to answer: the first that sends
	go func() {
		buf := make([]byte, 1<<16)
		for {
			n, from, err := local.ReadFromUDP(buf)
			if err != nil {
				_ = far.Close()
				return
			}
			mu.Lock()
			if program == nil {
				program = from
			}
			ours := program.Port == from.Port
			mu.Unlock()
			if !ours {
				continue
			}
			address, data, err := splitDatagram(buf[:n])
			if err != nil {
				continue
			}
			to, err := netip.ParseAddrPort(address)
			if err != nil {
				// A name. Looking it up must not hold the packets behind it.
				data = append([]byte(nil), data...)
				go func() {
					look, cancel := context.WithTimeout(ctx, 8*time.Second)
					defer cancel()
					if found, err := resolve(look, address); err == nil {
						if a, err := netip.ParseAddrPort(found); err == nil {
							_, _ = far.WriteTo(data, net.UDPAddrFromAddrPort(a))
						}
					}
				}()
				continue
			}
			if to.Addr().Unmap().Is4() {
				_, _ = far.WriteTo(data, net.UDPAddrFromAddrPort(netip.AddrPortFrom(to.Addr().Unmap(), to.Port())))
			}
		}
	}()
	go func() {
		buf := make([]byte, 1<<16)
		for {
			n, from, err := far.ReadFrom(buf)
			if err != nil {
				_ = local.Close()
				_ = c.Close()
				return
			}
			a, ok := from.(*net.UDPAddr)
			mu.Lock()
			to := program
			mu.Unlock()
			if !ok || to == nil || a.IP.To4() == nil {
				continue
			}
			p := append([]byte{0, 0, 0, 1}, a.IP.To4()...)
			p = binary.BigEndian.AppendUint16(p, uint16(a.Port))
			_, _ = local.WriteToUDP(append(p, buf[:n]...), to)
		}
	}()
	// Nothing more comes on this connection; its end is the sign to stop.
	_, _ = c.Read(make([]byte, 1))
}

// splitDatagram takes the SOCKS5 header off a datagram.
func splitDatagram(p []byte) (address string, data []byte, err error) {
	bad := errors.New("bad datagram")
	if len(p) < 4 || p[2] != 0 {
		return "", nil, bad
	}
	kind := p[3]
	p = p[4:]
	host, size := "", 0
	switch kind {
	case 1, 4:
		size = net.IPv4len
		if kind == 4 {
			size = net.IPv6len
		}
		if len(p) < size+2 {
			return "", nil, bad
		}
		host = net.IP(p[:size]).String()
	case 3:
		if len(p) < 1 || len(p) < 1+int(p[0])+2 {
			return "", nil, bad
		}
		size = 1 + int(p[0])
		host = string(p[1:size])
	default:
		return "", nil, bad
	}
	return net.JoinHostPort(host, strconv.Itoa(int(binary.BigEndian.Uint16(p[size:])))), p[size+2:], nil
}
