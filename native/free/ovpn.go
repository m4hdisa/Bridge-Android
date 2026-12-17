package main

// A small OpenVPN client, for the free networks that speak it (VPN Gate, Riseup). It carries IP packets
// for the network stack in netstack.go, so it needs no driver and no administrator rights.
//
// It speaks what those servers speak: TLS for the control channel, the key exchange called "key method 2",
// and AES-CBC with an HMAC or AES-GCM for the data. No static keys (tls-auth, tls-crypt), no compression.

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/md5"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/sha512"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"errors"
	"fmt"
	"hash"
	"io"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// VPNConfig is what it takes to connect to one server.
type VPNConfig struct {
	UDP            bool
	Cipher, Auth   string
	CA             *x509.CertPool
	Cert           *tls.Certificate
	User, Password string
}

const (
	opSoftReset       = 3
	opControl         = 4
	opAck             = 5
	opData            = 6
	opResetClient     = 7
	opResetServer     = 8
	opDataV2          = 9
	controlChunk      = 1100
	controlWindow     = 6
	vpnHandshakeLimit = 20 * time.Second
	vpnRenewKeys      = 61 * time.Minute // servers renew after 60; this only steps in when one doesn't
	vpnOldKeyLife     = time.Minute
)

var (
	vpnPing = []byte{0x2a, 0x18, 0x7b, 0xf3, 0x64, 0x1e, 0xb4, 0xcb, 0x07, 0xed, 0x2d, 0x0a, 0x98, 0x1f, 0xc7, 0x48}
	// Tells a server over UDP that the client leaves, so it doesn't hold the session.
	vpnBye = []byte{0x28, 0x7f, 0x34, 0x6b, 0xd4, 0xef, 0x7a, 0x81, 0x2d, 0x56, 0xb8, 0xd3, 0xaf, 0xc5, 0x45, 0x9c, 6}
)

var errVPNClosed = errors.New("the tunnel is closed")

// VPN is one open tunnel.
type VPN struct {
	conn   net.Conn
	config VPNConfig
	sid    [8]byte
	remote [8]byte
	// Address is the one the server gave this computer inside the tunnel.
	Address netip.Addr

	send   sync.Mutex // whole packets only
	mu     sync.Mutex
	ctl    [8]*control
	recv   [8]*dataKey
	sendBy atomic.Pointer[dataKey]
	peer   uint32
	v2     bool
	suite  string
	push   []string

	packets   func([]byte) // gets each IP packet that arrives
	lastSent  atomic.Int64
	lastHeard atomic.Int64
	keyed     atomic.Int64

	once sync.Once
	done chan struct{}
	err  error
}

// openVPN connects over conn, which it owns from here on.
func openVPN(ctx context.Context, conn net.Conn, config VPNConfig, packets func([]byte)) (*VPN, error) {
	v := &VPN{conn: conn, config: config, suite: strings.ToUpper(config.Cipher), packets: packets, done: make(chan struct{})}
	_, _ = rand.Read(v.sid[:])
	ctx, cancel := context.WithTimeout(ctx, vpnHandshakeLimit)
	defer cancel()
	stop := context.AfterFunc(ctx, func() { v.fail(errors.New("the server didn't finish the handshake in time")) })
	defer stop()
	c := v.newControl(0)
	go v.read()
	c.queue(opResetClient, nil)
	if err := v.exchange(ctx, c); err != nil {
		v.Close()
		if v.err != nil && !errors.Is(err, errVPNRefused) {
			err = v.err
		}
		return nil, err
	}
	if !stop() {
		v.Close()
		return nil, v.err
	}
	go v.keep()
	return v, nil
}

func (v *VPN) fail(err error) {
	v.once.Do(func() {
		v.err = err
		close(v.done)
		_ = v.conn.Close()
		v.mu.Lock()
		all := v.ctl
		v.mu.Unlock()
		for _, c := range all {
			if c != nil {
				c.wake()
			}
		}
	})
}

func (v *VPN) Close() {
	if v.config.UDP && v.sendBy.Load() != nil {
		_ = v.Send(vpnBye)
	}
	v.fail(errVPNClosed)
}

func (v *VPN) Done() <-chan struct{} { return v.done }

// ---------- packets on the wire ----------

func (v *VPN) write(p []byte) error {
	v.send.Lock()
	defer v.send.Unlock()
	if !v.config.UDP {
		p = append(binary.BigEndian.AppendUint16(make([]byte, 0, len(p)+2), uint16(len(p))), p...)
	}
	_ = v.conn.SetWriteDeadline(time.Now().Add(20 * time.Second))
	_, err := v.conn.Write(p)
	if err != nil && !v.config.UDP {
		v.fail(err)
	}
	return err
}

func (v *VPN) read() {
	buf := make([]byte, 1<<16)
	var r io.Reader = v.conn
	if !v.config.UDP {
		r = newBigReader(v.conn)
	}
	for {
		n := 0
		var err error
		if v.config.UDP {
			n, err = r.Read(buf)
		} else if _, err = io.ReadFull(r, buf[:2]); err == nil {
			n = int(binary.BigEndian.Uint16(buf))
			_, err = io.ReadFull(r, buf[:n])
		}
		if err != nil {
			// An "unreachable" for an earlier datagram says nothing about the next one.
			var gone *net.OpError
			if v.config.UDP && errors.As(err, &gone) && !errors.Is(err, net.ErrClosed) {
				select {
				case <-v.done:
					return
				case <-time.After(200 * time.Millisecond):
					continue
				}
			}
			v.fail(fmt.Errorf("the server closed the connection (%w)", err))
			return
		}
		if n > 0 {
			v.take(buf[:n])
		}
	}
}

func (v *VPN) take(p []byte) {
	op, id := p[0]>>3, p[0]&7
	switch op {
	case opData, opDataV2:
		v.mu.Lock()
		k := v.recv[id]
		v.mu.Unlock()
		if k == nil {
			return
		}
		plain, err := k.open(p, op == opDataV2)
		if err != nil {
			return
		}
		v.lastHeard.Store(time.Now().UnixNano())
		if len(plain) == 0 || bytes.Equal(plain, vpnPing) {
			return
		}
		v.packets(plain)
	case opResetServer, opSoftReset, opControl, opAck:
		if len(p) < 10 {
			return
		}
		v.mu.Lock()
		c := v.ctl[id]
		if op == opResetServer && v.remote == [8]byte{} {
			copy(v.remote[:], p[1:9])
		}
		known := bytes.Equal(p[1:9], v.remote[:])
		v.mu.Unlock()
		if !known {
			return
		}
		if op == opSoftReset && (c == nil || c.settled.Load()) && v.sendBy.Load() != nil {
			// The server wants new keys.
			c = v.newControl(id)
			go v.renew(c, false)
		}
		if c != nil {
			v.lastHeard.Store(time.Now().UnixNano())
			c.take(op, p[9:])
		}
	}
}

// Send carries one IP packet (or one of OpenVPN's own messages) to the server.
func (v *VPN) Send(packet []byte) error {
	k := v.sendBy.Load()
	if k == nil {
		return errVPNClosed
	}
	v.lastSent.Store(time.Now().UnixNano())
	return v.write(k.seal(packet, v.v2, v.peer))
}

// keep answers silence with pings, and gives up on a server that went quiet.
func (v *VPN) keep() {
	ping, limit := 10*time.Second, 60*time.Second
	for _, o := range v.push {
		f := strings.Fields(o)
		if len(f) != 2 {
			continue
		}
		n, err := strconv.Atoi(f[1])
		if err != nil || n < 1 {
			continue
		}
		switch f[0] {
		case "ping":
			ping = time.Duration(n) * time.Second
		case "ping-restart", "ping-exit":
			limit = max(time.Duration(n)*time.Second, 20*time.Second)
		}
	}
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	for {
		select {
		case <-v.done:
			return
		case <-tick.C:
		}
		now := time.Now()
		if now.Sub(time.Unix(0, v.lastSent.Load())) >= ping {
			_ = v.Send(vpnPing)
		}
		if now.Sub(time.Unix(0, v.lastHeard.Load())) >= limit {
			v.fail(errors.New("the server went quiet"))
			return
		}
		if now.Sub(time.Unix(0, v.keyed.Load())) >= vpnRenewKeys {
			v.keyed.Store(now.UnixNano())
			id := v.sendBy.Load().id%7 + 1
			go v.renew(v.newControl(id), true)
		}
	}
}

// renew agrees on new keys while the old ones stay in use.
func (v *VPN) renew(c *control, ours bool) {
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	stop := context.AfterFunc(ctx, c.wake)
	defer stop()
	c.queue(opSoftReset, nil)
	if err := v.exchange(ctx, c); err != nil {
		v.fail(fmt.Errorf("renewing the keys failed (%w)", err))
	}
}

// ---------- the control channel: packets in order, each acknowledged, carrying TLS ----------

type pending struct {
	raw  []byte
	at   time.Time
	wait time.Duration
}

type control struct {
	v       *VPN
	id      byte
	mu      sync.Mutex
	changed *sync.Cond
	next    uint32 // the number of the next packet sent
	expect  uint32 // the number of the next packet taken
	waiting map[uint32]*pending
	early   map[uint32][]byte
	in      bytes.Buffer
	over    bool
	settled atomic.Bool
}

func (v *VPN) newControl(id byte) *control {
	c := &control{v: v, id: id, waiting: map[uint32]*pending{}, early: map[uint32][]byte{}}
	c.changed = sync.NewCond(&c.mu)
	v.mu.Lock()
	old := v.ctl[id]
	v.ctl[id] = c
	v.mu.Unlock()
	if old != nil {
		old.wake()
	}
	go c.resend()
	return c
}

// wake ends every wait in it.
func (c *control) wake() {
	c.mu.Lock()
	c.over = true
	c.changed.Broadcast()
	c.mu.Unlock()
}

func (c *control) header(op byte) []byte {
	return append([]byte{op<<3 | c.id}, c.v.sid[:]...)
}

func (c *control) queue(op byte, payload []byte) {
	c.mu.Lock()
	n := c.next
	c.next++
	raw := append(c.header(op), 0)
	raw = append(binary.BigEndian.AppendUint32(raw, n), payload...)
	c.waiting[n] = &pending{raw, time.Now(), 2 * time.Second}
	c.mu.Unlock()
	_ = c.v.write(raw)
}

func (c *control) resend() {
	tick := time.NewTicker(250 * time.Millisecond)
	defer tick.Stop()
	for {
		select {
		case <-c.v.done:
			return
		case <-tick.C:
		}
		c.mu.Lock()
		if c.over {
			c.mu.Unlock()
			return
		}
		var late [][]byte
		// TCP delivers by itself.
		if c.v.config.UDP {
			for _, p := range c.waiting {
				if time.Since(p.at) >= p.wait {
					p.at, p.wait = time.Now(), min(p.wait*2, 8*time.Second)
					late = append(late, p.raw)
				}
			}
		}
		c.mu.Unlock()
		for _, raw := range late {
			_ = c.v.write(raw)
		}
	}
}

func (c *control) take(op byte, p []byte) {
	n := int(p[0])
	p = p[1:]
	if n > 0 {
		if len(p) < n*4+8 {
			return
		}
		c.mu.Lock()
		for i := range n {
			delete(c.waiting, binary.BigEndian.Uint32(p[i*4:]))
		}
		c.changed.Broadcast()
		c.mu.Unlock()
		p = p[n*4+8:]
	}
	if op == opAck || len(p) < 4 {
		return
	}
	id := binary.BigEndian.Uint32(p)
	c.mu.Lock()
	if id >= c.expect && id < c.expect+64 {
		if _, seen := c.early[id]; !seen {
			c.early[id] = append([]byte(nil), p[4:]...)
		}
		for {
			next, ok := c.early[c.expect]
			if !ok {
				break
			}
			delete(c.early, c.expect)
			c.expect++
			c.in.Write(next)
		}
		c.changed.Broadcast()
	}
	far := id >= c.expect+64
	c.mu.Unlock()
	if far {
		return
	}
	ack := append(c.header(opAck), 1)
	ack = binary.BigEndian.AppendUint32(ack, id)
	_ = c.v.write(append(ack, c.v.remote[:]...))
}

// control is the connection TLS runs on.
func (c *control) Read(p []byte) (int, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	for c.in.Len() == 0 {
		if c.over {
			return 0, io.EOF
		}
		c.changed.Wait()
	}
	return c.in.Read(p)
}

func (c *control) Write(p []byte) (int, error) {
	sent := 0
	for sent < len(p) {
		c.mu.Lock()
		for len(c.waiting) >= controlWindow && !c.over {
			c.changed.Wait()
		}
		over := c.over
		c.mu.Unlock()
		if over {
			return sent, net.ErrClosed
		}
		n := min(len(p)-sent, controlChunk)
		c.queue(opControl, p[sent:sent+n])
		sent += n
	}
	return sent, nil
}

func (c *control) Close() error                     { return nil }
func (c *control) LocalAddr() net.Addr              { return c.v.conn.LocalAddr() }
func (c *control) RemoteAddr() net.Addr             { return c.v.conn.RemoteAddr() }
func (c *control) SetDeadline(time.Time) error      { return nil }
func (c *control) SetReadDeadline(time.Time) error  { return nil }
func (c *control) SetWriteDeadline(time.Time) error { return nil }

// ---------- agreeing on keys ----------

var errVPNRefused = errors.New("the server refused the sign-in")

func (v *VPN) tlsConfig() *tls.Config {
	t := &tls.Config{
		MinVersion: tls.VersionTLS12,
		// Checked below: the certificate must come from the network's own authority. There is no name to check.
		InsecureSkipVerify: true,
		VerifyConnection: func(cs tls.ConnectionState) error {
			between := x509.NewCertPool()
			for _, c := range cs.PeerCertificates[1:] {
				between.AddCert(c)
			}
			_, err := cs.PeerCertificates[0].Verify(x509.VerifyOptions{Roots: v.config.CA, Intermediates: between, KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageAny}})
			return err
		},
	}
	for _, s := range append(tls.CipherSuites(), tls.InsecureCipherSuites()...) {
		// Volunteers' older servers still offer only the RSA key exchange.
		if !strings.Contains(s.Name, "RC4") && !strings.Contains(s.Name, "3DES") {
			t.CipherSuites = append(t.CipherSuites, s.ID)
		}
	}
	if v.config.Cert != nil {
		t.Certificates = []tls.Certificate{*v.config.Cert}
	}
	return t
}

func (v *VPN) options() string {
	key, proto, mac := 128, "TCPv4_CLIENT", 20
	if strings.Contains(v.config.Cipher, "256") {
		key = 256
	}
	if v.config.UDP {
		proto = "UDPv4"
	}
	if strings.EqualFold(v.config.Auth, "SHA512") {
		mac = 64
	} else if strings.EqualFold(v.config.Auth, "SHA256") {
		mac = 32
	}
	link := 1500 + 1 + mac + 16 + 20
	if !v.config.UDP {
		link += 2
	}
	return fmt.Sprintf("V4,dev-type tun,link-mtu %d,tun-mtu 1500,proto %s,cipher %s,auth %s,keysize %d,key-method 2,tls-client", link, proto, v.config.Cipher, v.config.Auth, key)
}

func lengthString(b []byte, s string) []byte {
	b = binary.BigEndian.AppendUint16(b, uint16(len(s)+1))
	return append(append(b, s...), 0)
}

// exchange runs TLS on c, agrees on keys, and (the first time) asks for this computer's address.
func (v *VPN) exchange(ctx context.Context, c *control) error {
	t := tls.Client(c, v.tlsConfig())
	if err := t.HandshakeContext(ctx); err != nil {
		return err
	}
	ours := randomBytes(48 + 32 + 32)
	hello := append([]byte{0, 0, 0, 0, 2}, ours...)
	hello = lengthString(hello, v.options())
	hello = lengthString(hello, v.config.User)
	hello = lengthString(hello, v.config.Password)
	offer := "AES-256-GCM:AES-128-GCM"
	if !strings.Contains(offer, strings.ToUpper(v.config.Cipher)) {
		offer += ":" + v.config.Cipher
	}
	// IV_PROTO 2: the short data header with a peer number.
	hello = lengthString(hello, "IV_VER=2.6.12\nIV_PLAT=win\nIV_PROTO=2\nIV_NCP=2\nIV_CIPHERS="+offer+"\n")
	if _, err := t.Write(hello); err != nil {
		return err
	}
	buf := make([]byte, 1<<16)
	have := 0
	for have < 5+64+2 {
		n, err := t.Read(buf[have:])
		if err != nil {
			return fmt.Errorf("the server ended the key exchange (%w)", err)
		}
		have += n
		// A refused sign-in comes instead of the keys.
		if bytes.HasPrefix(buf[:have], []byte("AUTH_FAILED")) {
			return errVPNRefused
		}
	}
	if buf[4] != 2 {
		return errors.New("the server wants another kind of key exchange")
	}
	theirs := append([]byte(nil), buf[5:5+64]...)
	first := v.Address == netip.Addr{}
	if first {
		if err := v.askAddress(ctx, t, buf); err != nil {
			return err
		}
	}
	master := tlsPRF(ours[:48], "OpenVPN master secret", append(append([]byte(nil), ours[48:80]...), theirs[:32]...), 48)
	seed := append(append([]byte(nil), ours[80:112]...), theirs[32:64]...)
	seed = append(append(seed, v.sid[:]...), v.remote[:]...)
	material := tlsPRF(master, "OpenVPN key expansion", seed, 256)
	k, err := newDataKey(c.id, v.suite, v.config.Auth, material)
	if err != nil {
		return err
	}
	now := time.Now()
	v.lastHeard.Store(now.UnixNano())
	v.lastSent.Store(now.UnixNano())
	v.keyed.Store(now.UnixNano())
	v.mu.Lock()
	old := v.sendBy.Load()
	v.recv[c.id] = k
	v.mu.Unlock()
	c.settled.Store(true)
	if old != nil {
		// What the server sent before it had the new keys is still on its way.
		time.AfterFunc(vpnOldKeyLife, func() {
			v.mu.Lock()
			if v.recv[old.id] == old {
				v.recv[old.id] = nil
			}
			v.mu.Unlock()
		})
		time.Sleep(300 * time.Millisecond)
	}
	v.sendBy.Store(k)
	go v.listen(t, c)
	return nil
}

// askAddress asks for the settings until they come.
func (v *VPN) askAddress(ctx context.Context, t *tls.Conn, buf []byte) error {
	answered := make(chan struct{})
	defer close(answered)
	go func() {
		for {
			if _, err := t.Write([]byte("PUSH_REQUEST\x00")); err != nil {
				return
			}
			select {
			case <-answered:
				return
			case <-ctx.Done():
				return
			case <-time.After(2 * time.Second):
			}
		}
	}()
	for {
		n, err := t.Read(buf)
		if err != nil {
			return fmt.Errorf("the server gave no address (%w)", err)
		}
		for _, m := range strings.Split(string(buf[:n]), "\x00") {
			if strings.HasPrefix(m, "AUTH_FAILED") {
				return errVPNRefused
			}
			if strings.HasPrefix(m, "RESTART") || strings.HasPrefix(m, "HALT") {
				return errors.New("the server takes no more users")
			}
			rest, ok := strings.CutPrefix(m, "PUSH_REPLY,")
			if !ok {
				continue
			}
			opts := strings.Split(rest, ",")
			v.push = append(v.push, opts...)
			if opts[len(opts)-1] == "push-continuation 2" {
				continue
			}
			return v.settle()
		}
	}
}

func (v *VPN) settle() error {
	for _, o := range v.push {
		f := strings.Fields(o)
		if len(f) < 2 {
			continue
		}
		switch f[0] {
		case "ifconfig":
			a, err := netip.ParseAddr(f[1])
			if err != nil || !a.Is4() {
				return errors.New("the server gave an address that can't be used")
			}
			v.Address = a
		case "peer-id":
			if n, err := strconv.Atoi(f[1]); err == nil && n >= 0 {
				v.peer, v.v2 = uint32(n), true
			}
		case "cipher":
			v.suite = strings.ToUpper(f[1])
		case "compress", "comp-lzo":
			return errors.New("the server wants compression")
		case "key-derivation":
			return errors.New("the server wants another kind of keys")
		}
	}
	if !v.Address.IsValid() {
		return errors.New("the server gave no address")
	}
	return nil
}

// listen hears what the server still says on the control channel.
func (v *VPN) listen(t *tls.Conn, c *control) {
	buf := make([]byte, 1<<15)
	for {
		n, err := t.Read(buf)
		if err != nil {
			return
		}
		for _, m := range strings.Split(string(buf[:n]), "\x00") {
			if strings.HasPrefix(m, "RESTART") || strings.HasPrefix(m, "HALT") || strings.HasPrefix(m, "AUTH_FAILED") || m == "EXIT" {
				v.fail(errors.New("the server ended the session"))
				return
			}
		}
	}
}

func prfHash(h func() hash.Hash, secret, seed []byte, out []byte) {
	mac := hmac.New(h, secret)
	mac.Write(seed)
	a := mac.Sum(nil)
	for done := 0; done < len(out); {
		mac.Reset()
		mac.Write(a)
		mac.Write(seed)
		b := mac.Sum(nil)
		for i := 0; i < len(b) && done < len(out); i++ {
			out[done] ^= b[i]
			done++
		}
		mac.Reset()
		mac.Write(a)
		a = mac.Sum(nil)
	}
}

// tlsPRF is the one of TLS 1.0, which OpenVPN derives its keys with.
func tlsPRF(secret []byte, label string, seed []byte, n int) []byte {
	out := make([]byte, n)
	all := append([]byte(label), seed...)
	half := (len(secret) + 1) / 2
	prfHash(md5.New, secret[:half], all, out)
	prfHash(sha1.New, secret[len(secret)-half:], all, out)
	return out
}

// ---------- the data channel ----------

type dataKey struct {
	id       byte
	next     atomic.Uint32
	seen     window
	seenLock sync.Mutex

	// AES-GCM.
	sealer, opener cipher.AEAD
	sealIV, openIV [8]byte
	// AES-CBC and an HMAC.
	enc, dec       cipher.Block
	mac            func() hash.Hash
	macOut, macIn  []byte
	macLen         int
	outMac, inMacs sync.Pool
}

func newDataKey(id byte, suite, auth string, m []byte) (*dataKey, error) {
	size := 0
	switch {
	case strings.HasPrefix(suite, "AES-128-"):
		size = 16
	case strings.HasPrefix(suite, "AES-192-"):
		size = 24
	case strings.HasPrefix(suite, "AES-256-"):
		size = 32
	default:
		return nil, fmt.Errorf("the server wants the cipher %s", suite)
	}
	k := &dataKey{id: id}
	enc, err := aes.NewCipher(m[:size])
	if err != nil {
		return nil, err
	}
	dec, err := aes.NewCipher(m[128 : 128+size])
	if err != nil {
		return nil, err
	}
	switch {
	case strings.HasSuffix(suite, "-GCM"):
		if k.sealer, err = cipher.NewGCM(enc); err != nil {
			return nil, err
		}
		if k.opener, err = cipher.NewGCM(dec); err != nil {
			return nil, err
		}
		copy(k.sealIV[:], m[64:72])
		copy(k.openIV[:], m[192:200])
	case strings.HasSuffix(suite, "-CBC"):
		k.enc, k.dec = enc, dec
		switch strings.ToUpper(auth) {
		case "SHA1", "":
			k.mac, k.macLen = sha1.New, sha1.Size
		case "SHA256":
			k.mac, k.macLen = sha256.New, sha256.Size
		case "SHA512":
			k.mac, k.macLen = sha512.New, sha512.Size
		default:
			return nil, fmt.Errorf("the server wants the hash %s", auth)
		}
		k.macOut, k.macIn = m[64:64+k.macLen], m[192:192+k.macLen]
		k.outMac.New = func() any { return hmac.New(k.mac, k.macOut) }
		k.inMacs.New = func() any { return hmac.New(k.mac, k.macIn) }
	default:
		return nil, fmt.Errorf("the server wants the cipher %s", suite)
	}
	return k, nil
}

func (k *dataKey) seal(plain []byte, v2 bool, peer uint32) []byte {
	n := k.next.Add(1)
	out := make([]byte, 0, len(plain)+4+4+16+k.macLen+32)
	if v2 {
		out = binary.BigEndian.AppendUint32(out, uint32(opDataV2<<3|k.id)<<24|peer&0xffffff)
	} else {
		out = append(out, opData<<3|k.id)
	}
	if k.sealer != nil {
		head := len(out)
		out = binary.BigEndian.AppendUint32(out, n)
		var nonce [12]byte
		copy(nonce[:4], out[head:])
		copy(nonce[4:], k.sealIV[:])
		about := out[head:]
		if v2 {
			about = out
		}
		sealed := k.sealer.Seal(nil, nonce[:], plain, about)
		// OpenVPN puts the tag in front.
		out = append(out, sealed[len(plain):]...)
		return append(out, sealed[:len(plain)]...)
	}
	macAt := len(out)
	out = out[:macAt+k.macLen]
	ivAt := len(out)
	out = out[:ivAt+aes.BlockSize]
	_, _ = rand.Read(out[ivAt:])
	body := len(out)
	out = append(binary.BigEndian.AppendUint32(out, n), plain...)
	pad := aes.BlockSize - (len(out)-body)%aes.BlockSize
	for range pad {
		out = append(out, byte(pad))
	}
	cipher.NewCBCEncrypter(k.enc, out[ivAt:body]).CryptBlocks(out[body:], out[body:])
	mac := k.outMac.Get().(hash.Hash)
	mac.Reset()
	mac.Write(out[ivAt:])
	mac.Sum(out[:macAt])
	k.outMac.Put(mac)
	return out
}

var errVPNPacket = errors.New("bad packet")

// open returns the packet in p, which it may overwrite.
func (k *dataKey) open(p []byte, v2 bool) ([]byte, error) {
	head := 1
	if v2 {
		head = 4
	}
	var plain []byte
	var n uint32
	if k.opener != nil {
		if len(p) < head+4+16 {
			return nil, errVPNPacket
		}
		var nonce [12]byte
		copy(nonce[:4], p[head:])
		copy(nonce[4:], k.openIV[:])
		n = binary.BigEndian.Uint32(p[head:])
		about := append([]byte(nil), p[:head+4]...)
		if !v2 {
			about = about[head:]
		}
		sealed := make([]byte, 0, len(p)-head-4)
		sealed = append(append(sealed, p[head+20:]...), p[head+4:head+20]...)
		var err error
		if plain, err = k.opener.Open(sealed[:0], nonce[:], sealed, about); err != nil {
			return nil, err
		}
	} else {
		ivAt := head + k.macLen
		body := ivAt + aes.BlockSize
		if len(p) < body+aes.BlockSize || (len(p)-body)%aes.BlockSize != 0 {
			return nil, errVPNPacket
		}
		mac := k.inMacs.Get().(hash.Hash)
		mac.Reset()
		mac.Write(p[ivAt:])
		ok := hmac.Equal(mac.Sum(nil), p[head:ivAt])
		k.inMacs.Put(mac)
		if !ok {
			return nil, errVPNPacket
		}
		cipher.NewCBCDecrypter(k.dec, p[ivAt:body]).CryptBlocks(p[body:], p[body:])
		pad := int(p[len(p)-1])
		if pad < 1 || pad > aes.BlockSize || len(p)-pad < body+4 {
			return nil, errVPNPacket
		}
		n = binary.BigEndian.Uint32(p[body:])
		plain = p[body+4 : len(p)-pad]
	}
	k.seenLock.Lock()
	fresh := k.seen.take(n)
	k.seenLock.Unlock()
	if !fresh {
		return nil, errVPNPacket
	}
	return plain, nil
}

// window remembers the packets that came, so a copy of one isn't taken twice.
type window struct {
	top  uint32
	bits [32]uint64
}

func (w *window) take(n uint32) bool {
	const size = uint32(len(w.bits) * 64)
	if n == 0 || w.top >= size && n <= w.top-size {
		return false
	}
	if n > w.top {
		if n-w.top >= size {
			w.bits = [32]uint64{}
		} else {
			for i := w.top + 1; i <= n; i++ {
				w.bits[i/64%32] &^= 1 << (i % 64)
			}
		}
		w.top = n
	}
	slot, bit := &w.bits[n/64%32], uint64(1)<<(n%64)
	if *slot&bit != 0 {
		return false
	}
	*slot |= bit
	return true
}
