package main

import (
	"bytes"
	"net"
	"net/netip"
	"testing"
	"time"
)

func fakeHello(n int) []byte {
	h := bytes.Repeat([]byte{7}, n)
	copy(h, []byte{0x16, 3, 1, byte((n - 5) >> 8), byte(n - 5)})
	return h
}

// What the other side's TCP leaves after taking the urgent bytes out.
func received(parts []part) []byte {
	var got []byte
	for _, p := range parts {
		if p.oob {
			got = append(got, p.data[:len(p.data)-1]...)
		} else {
			got = append(got, p.data...)
		}
	}
	return got
}

func TestSplitLeavesTheHelloWhole(t *testing.T) {
	h := fakeHello(1800)
	for style := range 2 {
		parts := split(h, style)
		if !parts[0].oob || !bytes.Equal(received(parts), h) {
			t.Errorf("style %d: %d parts don't add up to the hello", style, len(parts))
		}
	}
	for _, other := range [][]byte{[]byte("GET / HTTP/1.1\r\n"), bytes.Repeat([]byte{1}, 500), fakeHello(40)} {
		if parts := split(other, 0); len(parts) != 1 || parts[0].oob {
			t.Error("something that isn't a ClientHello was split")
		}
	}
}

func TestReadHelloWaitsForTheWholeRecord(t *testing.T) {
	a, b := net.Pipe()
	h := fakeHello(1800)
	go func() {
		_, _ = a.Write(h[:3])
		_, _ = a.Write(h[3:1400])
		time.Sleep(20 * time.Millisecond)
		_, _ = a.Write(h[1400:])
	}()
	got, err := readHello(b)
	if err != nil || !bytes.Equal(got, h) {
		t.Fatalf("got %d bytes, %v", len(got), err)
	}
}

func TestOnlyWarpGateways(t *testing.T) {
	for ip, want := range map[string]bool{
		"162.159.198.1": true, "188.114.97.3": true, "2606:4700:103::1": true, "::ffff:162.159.199.9": true,
		"8.8.8.8": false, "127.0.0.1": false, "192.168.1.1": false, "188.114.112.1": false, "2001:db8::1": false,
	} {
		if allowed(netip.MustParseAddr(ip)) != want {
			t.Errorf("%s: allowed is not %v", ip, want)
		}
	}
}

func TestSocksRequest(t *testing.T) {
	try := func(req []byte) (netip.AddrPort, byte, error) {
		a, b := net.Pipe()
		defer a.Close()
		code := make(chan byte, 1)
		go func() {
			_, _ = a.Write([]byte{5, 1, 0})
			buf := make([]byte, 10)
			_, _ = a.Read(buf)
			_, _ = a.Write(req)
			n, _ := a.Read(buf)
			if n > 1 {
				code <- buf[1]
			} else {
				code <- 0
			}
		}()
		to, err := socksRequest(b)
		b.Close()
		return to, <-code, err
	}
	if to, _, err := try([]byte{5, 1, 0, 1, 162, 159, 198, 2, 1, 187}); err != nil || to.String() != "162.159.198.2:443" {
		t.Errorf("a gateway: %v %v", to, err)
	}
	if _, code, err := try([]byte{5, 1, 0, 1, 8, 8, 8, 8, 1, 187}); err == nil || code != replyNotAllowed {
		t.Errorf("another address: code %d, %v", code, err)
	}
}

func TestPickRoute(t *testing.T) {
	wifi := route{index: 1, name: "Wi-Fi", metric: 55, hardware: true}
	cable := route{index: 2, name: "Ethernet", metric: 25, hardware: true}
	vpn := route{index: 3, name: vpnAdapter, metric: 0}
	other := route{index: 4, name: "EZConnect", metric: 1}
	if r, ok := pickRoute([]route{vpn, other, wifi, cable}); !ok || r.index != 2 {
		t.Errorf("picked %v", r)
	}
	if r, ok := pickRoute([]route{vpn, other}); !ok || r.index != 4 {
		t.Errorf("picked %v", r)
	}
	if _, ok := pickRoute([]route{vpn}); ok {
		t.Error("the VPN itself is no way past the VPN")
	}
}
