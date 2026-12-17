package main

import (
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"time"
)

// Cloudflare's WARP gateways. The relay connects nowhere else, so another program on this PC that
// finds its port can't use it as a general proxy. The same ranges as isWarpGateway in warp.ts.
var gateways = []netip.Prefix{
	netip.MustParsePrefix("162.159.0.0/16"),
	netip.MustParsePrefix("188.114.96.0/20"),
	netip.MustParsePrefix("2606:4700::/32"),
}

func allowed(a netip.Addr) bool {
	for _, p := range gateways {
		if p.Contains(a.Unmap()) {
			return true
		}
	}
	return false
}

// part is one send: `oob` marks its last byte as TCP urgent data.
type part struct {
	data []byte
	oob  bool
}

// junk is the urgent byte. Windows and Linux both take an urgent byte out of the stream, so
// Cloudflare never sees it; a firewall that just joins the packets finds a stray byte in the
// handshake and can't read the server name.
const junk = 'a'

// pause keeps the parts in packets of their own, in order.
const pause = 30 * time.Millisecond

// split says how to send a TLS ClientHello. Style 0 puts the junk byte before everything and the
// first 43 bytes (up to the end of the random) in a packet of their own; style 1 puts it after the
// first byte. Anything that isn't a ClientHello goes out as it is.
func split(hello []byte, style int) []part {
	if len(hello) < 60 || hello[0] != 0x16 {
		return []part{{data: hello}}
	}
	if style == 1 {
		return []part{{data: []byte{hello[0], junk}, oob: true}, {data: hello[1:]}}
	}
	return []part{{data: []byte{junk}, oob: true}, {data: hello[:43]}, {data: hello[43:]}}
}

// readHello reads the client's first bytes: the whole first TLS record when it is one.
func readHello(c net.Conn) ([]byte, error) {
	buf := make([]byte, 5+1<<14)
	n, err := c.Read(buf)
	if err != nil {
		return nil, err
	}
	if buf[0] != 0x16 {
		return buf[:n], nil
	}
	_ = c.SetReadDeadline(time.Now().Add(2 * time.Second))
	defer c.SetReadDeadline(time.Time{})
	want := 5
	for {
		if n >= 5 {
			want = min(5+int(binary.BigEndian.Uint16(buf[3:5])), len(buf))
		}
		if n >= want {
			return buf[:n], nil
		}
		m, err := c.Read(buf[n:])
		n += m
		if err != nil {
			return nil, err
		}
	}
}

const (
	replyOK          = 0
	replyNotAllowed  = 2
	replyUnreachable = 4
	replyCommand     = 7
	replyAddress     = 8
)

func reply(c net.Conn, code byte) error {
	_, err := c.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
	return err
}

// socksRequest does the server side of a SOCKS5 CONNECT, up to its reply.
func socksRequest(c net.Conn) (netip.AddrPort, error) {
	none := netip.AddrPort{}
	head := make([]byte, 2)
	if _, err := io.ReadFull(c, head); err != nil {
		return none, err
	}
	if head[0] != 5 {
		return none, errors.New("not SOCKS5")
	}
	if _, err := io.ReadFull(c, make([]byte, head[1])); err != nil {
		return none, err
	}
	if _, err := c.Write([]byte{5, 0}); err != nil {
		return none, err
	}
	req := make([]byte, 4)
	if _, err := io.ReadFull(c, req); err != nil {
		return none, err
	}
	size := map[byte]int{1: 4, 4: 16}[req[3]]
	if size == 0 {
		_ = reply(c, replyAddress)
		return none, errors.New("only IP addresses")
	}
	rest := make([]byte, size+2)
	if _, err := io.ReadFull(c, rest); err != nil {
		return none, err
	}
	if req[1] != 1 {
		_ = reply(c, replyCommand)
		return none, errors.New("only CONNECT")
	}
	ip, _ := netip.AddrFromSlice(rest[:size])
	to := netip.AddrPortFrom(ip.Unmap(), binary.BigEndian.Uint16(rest[size:]))
	if !allowed(to.Addr()) {
		_ = reply(c, replyNotAllowed)
		return none, errors.New(to.String() + " is not a WARP gateway")
	}
	return to, nil
}

// route is one default route of this PC.
type route struct {
	index  uint32
	name   string // the adapter, as Windows shows it
	metric uint64
	// A real network card, not another VPN's adapter.
	hardware bool
	gateway  netip.Addr
}

// vpnAdapter is the name of Bridge's own adapter (interface_name in config.ts).
const vpnAdapter = "Bridge"

// pickRoute is the way out past Bridge's VPN: a real card's default route before another tool's
// tunnel, then the lowest metric. The same choice as networkInfo in system.ts.
func pickRoute(routes []route) (route, bool) {
	var best route
	found := false
	for _, r := range routes {
		if r.name == vpnAdapter {
			continue
		}
		if !found || (r.hardware && !best.hardware) || (r.hardware == best.hardware && r.metric < best.metric) {
			best, found = r, true
		}
	}
	return best, found
}
