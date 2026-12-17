package main

import (
	"bytes"
	"encoding/base64"
	"strings"
	"testing"
)

const testOVPN = `#comment
dev tun
proto udp
remote 203.0.113.7 1194
cipher AES-128-CBC
auth SHA1
<ca>
-----BEGIN CERTIFICATE-----
AAAA
-----END CERTIFICATE-----
</ca>
`

func TestParseGateList(t *testing.T) {
	config := base64.StdEncoding.EncodeToString([]byte(strings.ReplaceAll(testOVPN, "\n", "\r\n")))
	body := "*vpn_servers\r\n#HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,LogType,Operator,Message,OpenVPN_ConfigData_Base64\r\n" +
		"vpn1,203.0.113.7,900,12,1000,Japan,JP,3,1,2,3,2weeks,someone,,"
	list, err := parseGateList(body + config + "\r\nbroken,line\r\n*\r\n")
	if err != nil || len(list) != 1 {
		t.Fatalf("got %v, %v", list, err)
	}
	if s := list[0]; s.Country != "JP" || !s.UDP || s.Address != "203.0.113.7:1194" || s.Host != "vpn1" {
		t.Errorf("got %+v", s)
	}
	if list, _ := parseGateList("<html>blocked</html>"); len(list) != 0 {
		t.Error("a block page became servers")
	}
}

func TestSplitDatagram(t *testing.T) {
	address, data, err := splitDatagram(append([]byte{0, 0, 0, 1, 8, 8, 4, 4, 0, 53}, "hi"...))
	if err != nil || address != "8.8.4.4:53" || string(data) != "hi" {
		t.Errorf("IPv4: %q %q %v", address, data, err)
	}
	address, _, err = splitDatagram(append([]byte{0, 0, 0, 3, 4}, "a.ir\x01\xbbx"...))
	if err != nil || address != "a.ir:443" {
		t.Errorf("name: %q %v", address, err)
	}
	whole := append([]byte{0, 0, 0, 3, 4}, "a.ir\x01\xbb"...)
	for i := range whole {
		if _, _, err := splitDatagram(whole[:i]); err == nil {
			t.Errorf("%d bytes passed as a datagram", i)
		}
	}
	if _, _, err := splitDatagram([]byte{0, 0, 1, 1, 8, 8, 4, 4, 0, 53}); err == nil {
		t.Error("a fragment passed")
	}
}

func TestCandidates(t *testing.T) {
	s := func(host, country string, score int64, udp bool) VPNServer {
		return VPNServer{Host: host, Address: host + ":1", Country: country, Score: score, UDP: udp}
	}
	p := &Tunnels{servers: []VPNServer{s("a", "JP", 9, false), s("b", "JP", 8, true), s("c", "KR", 7, false), s("d", "DE", 1, true)}}
	names := func(list []VPNServer) (out string) {
		for _, s := range list {
			out += s.Host
		}
		return
	}
	if got := names(p.candidates()); got != "acdb" {
		t.Errorf("every country should get a turn, got %s", got)
	}
	p.proven = []VPNServer{s("d", "DE", 1, true)}
	if got := names(p.candidates()); got != "dacb" {
		t.Errorf("the proven one comes first, got %s", got)
	}
	p.relayed = true
	if got := names(p.candidates()); got != "ac" {
		t.Errorf("inside a tunnel only TCP servers work, got %s", got)
	}
	p.relayed, p.region = false, "jp"
	if got := names(p.candidates()); got != "ab" {
		t.Errorf("region: got %s", got)
	}
}

func TestWindow(t *testing.T) {
	var w window
	for i, c := range []struct {
		id uint32
		ok bool
	}{{1, true}, {3, true}, {2, true}, {2, false}, {5000, true}, {4999, true}, {3, false}, {5000, false}, {0, false}} {
		if got := w.take(c.id); got != c.ok {
			t.Errorf("step %d, packet %d: got %v", i, c.id, got)
		}
	}
}

func TestDataKeys(t *testing.T) {
	for _, c := range []struct{ cipher, auth string }{{"AES-128-CBC", "SHA1"}, {"AES-256-CBC", "SHA512"}, {"AES-256-GCM", ""}, {"AES-128-GCM", ""}} {
		for _, v2 := range []bool{false, true} {
			// The same keys both ways, so one end can read itself.
			half := make([]byte, 128)
			for i := range half {
				half[i] = byte(i * 7)
			}
			k, err := newDataKey(1, c.cipher, c.auth, append(half, half...))
			if err != nil {
				t.Fatal(c.cipher, err)
			}
			plain := []byte("a packet of some length, not a multiple of sixteen")
			sealed := k.seal(plain, v2, 5)
			changed := bytes.Clone(sealed)
			changed[len(changed)-1] ^= 1
			if _, err := k.open(changed, v2); err == nil {
				t.Errorf("%s: a changed packet passed", c.cipher)
			}
			if got, err := k.open(bytes.Clone(sealed), v2); err != nil || !bytes.Equal(got, plain) {
				t.Errorf("%s: %q, %v", c.cipher, got, err)
			}
			if _, err := k.open(bytes.Clone(sealed), v2); err == nil {
				t.Errorf("%s: a replayed packet passed", c.cipher)
			}
			for n := range sealed {
				if _, err := k.open(bytes.Clone(sealed[:n]), v2); err == nil {
					t.Errorf("%s: %d bytes passed", c.cipher, n)
				}
			}
		}
	}
}
