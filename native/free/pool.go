package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"sort"
	"strings"
	"sync"
	"time"
)

// Server is one HTTPS proxy.
type Server struct {
	Address  string `json:"address"`
	Region   string `json:"region"`
	SNI      string `json:"sni,omitempty"` // empty: no server name in the ClientHello
	Verify   string `json:"verify"`        // the name its certificate must carry
	User     string `json:"user"`
	Password string `json:"password"`

	ms int64
}

const (
	startTimeout = 60 * time.Second
	probeTimeout = 9 * time.Second
	// Once one server works, how long the others get to show they are faster.
	probeGrace  = 1200 * time.Millisecond
	probeAtOnce = 24
	dialTimeout = 10 * time.Second
	dialTries   = 3
	// The guest's sign-in and the servers' passwords are renewed this often.
	renewEvery = 4 * time.Hour
	renewRetry = 2 * time.Minute
	// At least this long between two searches after connections failed on every server.
	researchWait = 30 * time.Second
	warmConns    = 3
	// Opera's servers answer 509 once a guest holds about 120 connections open on one of them
	// (measured), while the others still take more. A browser, Telegram and Discord together get
	// there, so new connections move to the next server a little before.
	maxOpen = 100
	// How long a server that said it is full is left alone.
	fullFor  = 15 * time.Second
	warmLife = 25 * time.Second
)

// Pool keeps the servers that work, fastest first.
type Pool struct {
	network Network
	region  string
	file    string
	route   *Route

	login sync.Mutex // the network is asked one thing at a time
	mu    sync.Mutex
	// What is written to file: the guest, the locations, and the servers that worked last, for when
	// the API can't be reached.
	id      json.RawMessage
	places  []Location
	last    []Server
	servers []Server

	warm       []warmConn
	warming    bool
	lastSearch time.Time
	again      chan struct{}

	open   map[string]int       // connections open now, by server address
	full   map[string]time.Time // servers that said they are full, until when
	noted  time.Time            // when refusals were last logged
	denied int                  // refusals since then
}

type warmConn struct {
	conn   net.Conn
	server Server
	at     time.Time
}

type saved struct {
	ID      json.RawMessage `json:"id"`
	Places  []Location      `json:"places"`
	Servers []Server        `json:"servers"`
}

func newPool(network Network, region, file string, route *Route) *Pool {
	p := &Pool{network: network, region: region, file: file, route: route, again: make(chan struct{}, 1), open: map[string]int{}, full: map[string]time.Time{}}
	var s saved
	if raw, err := os.ReadFile(file); err == nil && json.Unmarshal(raw, &s) == nil {
		p.id, p.places, p.last = s.ID, s.Places, s.Servers
		if len(s.ID) > 0 {
			network.Load(s.ID)
		}
	}
	return p
}

func (p *Pool) save() {
	p.mu.Lock()
	raw, err := json.Marshal(saved{ID: p.id, Places: p.places, Servers: p.last})
	p.mu.Unlock()
	if err == nil {
		_ = os.WriteFile(p.file, raw, 0o600)
	}
}

// noteGuest keeps the guest as it is now; p.login is held.
func (p *Pool) noteGuest() {
	id, err := json.Marshal(p.network.Save())
	if err != nil {
		return
	}
	p.mu.Lock()
	p.id = id
	p.mu.Unlock()
}

// locations signs in and asks for the list.
func (p *Pool) locations(ctx context.Context) ([]Location, error) {
	p.login.Lock()
	defer p.login.Unlock()
	if err := p.network.Login(ctx); err != nil {
		return nil, err
	}
	p.noteGuest()
	places, err := p.network.Locations(ctx)
	if err != nil {
		return nil, err
	}
	if len(places) == 0 {
		return nil, errors.New("the network listed no location")
	}
	p.noteGuest()
	p.mu.Lock()
	p.places = places
	p.mu.Unlock()
	p.save()
	return places, nil
}

// discover returns every server of the chosen location, or of all of them.
func (p *Pool) discover(ctx context.Context) ([]Server, error) {
	places, err := p.locations(ctx)
	if err != nil {
		return nil, err
	}
	emit(event{Type: "locations", Locations: places})
	var regions []string
	for _, l := range places {
		if p.region == "" || strings.EqualFold(l.Code, p.region) {
			regions = append(regions, l.Code)
		}
	}
	if len(regions) == 0 {
		return nil, fmt.Errorf("the location %s is not offered any more; pick another one", p.region)
	}
	p.login.Lock()
	defer p.login.Unlock()
	var all []Server
	var failed error
	// One after the other, as the networks' own programs ask.
	for _, r := range regions {
		found, err := p.network.Servers(ctx, r)
		if err != nil {
			failed = err
			warnf("%s: %v", p.nameOf(r), err)
			continue
		}
		all = append(all, found...)
	}
	p.noteGuest()
	if len(all) == 0 {
		if failed == nil {
			failed = errors.New("the network gave no server")
		}
		return nil, failed
	}
	logf("%d server(s) in %d location(s)", len(all), len(regions))
	return all, nil
}

// start finds servers that work. signIn tells that the error came from the API, not from them.
func (p *Pool) start(ctx context.Context) (signIn bool, err error) {
	c, cancel := context.WithTimeout(ctx, startTimeout)
	defer cancel()
	found, err := p.discover(c)
	if err == nil {
		return false, p.keepWorking(ctx, found)
	}
	// The API may be blocked here while the servers are not.
	for _, s := range p.last {
		if p.region == "" || strings.EqualFold(s.Region, p.region) {
			found = append(found, s)
		}
	}
	if len(found) > 0 && ctx.Err() == nil {
		warnf("couldn't sign in (%v); trying the %d server(s) that worked before", err, len(found))
		if p.keepWorking(ctx, found) == nil {
			return false, nil
		}
	}
	return true, err
}

// keepWorking tries every server and keeps the ones that answer. It returns soon after the first
// works; slower ones join when they answer.
func (p *Pool) keepWorking(ctx context.Context, found []Server) error {
	type result struct {
		s   Server
		err error
	}
	results := make(chan result, len(found))
	slots := make(chan struct{}, probeAtOnce)
	for _, s := range found {
		go func() {
			slots <- struct{}{}
			defer func() { <-slots }()
			ms, err := p.probe(ctx, s)
			s.ms = ms
			results <- result{s, err}
		}()
	}
	var working []Server
	var failed error
	var grace <-chan time.Time
	publish := func() {
		sort.SliceStable(working, func(i, j int) bool { return working[i].ms < working[j].ms })
		p.mu.Lock()
		p.servers = append([]Server(nil), working...)
		p.last = append([]Server(nil), working...)
		p.mu.Unlock()
		p.save()
	}
	left := len(found)
wait:
	for left > 0 {
		select {
		case r := <-results:
			left--
			if r.err != nil {
				failed = r.err
				continue
			}
			working = append(working, r.s)
			if grace == nil {
				grace = time.After(probeGrace)
			}
		case <-grace:
			break wait
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	if len(working) == 0 {
		return fmt.Errorf("none of the %d server(s) carried traffic (%v)", len(found), failed)
	}
	publish()
	best := working[0]
	emit(event{Type: "ready", Region: best.Region, Name: p.nameOf(best.Region), Ms: best.ms})
	go func() {
		for range left {
			if r := <-results; r.err == nil {
				working = append(working, r.s)
			}
		}
		publish()
		logf("%d of %d server(s) work; the fastest answered in %d ms (%s)", len(working), len(found), working[0].ms, p.nameOf(working[0].Region))
	}()
	return nil
}

func (p *Pool) nameOf(region string) string {
	p.mu.Lock()
	defer p.mu.Unlock()
	for _, l := range p.places {
		if strings.EqualFold(l.Code, region) {
			return l.Name
		}
	}
	return region
}

// keep renews the sign-in, and looks for servers again when all of them fail.
func (p *Pool) keep(ctx context.Context) {
	wait := renewEvery
	for {
		select {
		case <-ctx.Done():
			return
		case <-time.After(wait):
			logf("renewing the guest sign-in")
		case <-p.again:
			logf("looking for working servers again")
		}
		c, cancel := context.WithTimeout(ctx, startTimeout)
		found, err := p.discover(c)
		cancel()
		if err == nil {
			err = p.keepWorking(ctx, found)
		}
		wait = renewEvery
		if err != nil && ctx.Err() == nil {
			warnf("that didn't work (%v); the servers found before stay in use", err)
			wait = renewRetry
		}
	}
}

func (p *Pool) searchAgain() {
	p.mu.Lock()
	due := time.Since(p.lastSearch) > researchWait
	if due {
		p.lastSearch = time.Now()
	}
	p.mu.Unlock()
	if due {
		select {
		case p.again <- struct{}{}:
		default:
		}
	}
}

// refusal is an answer about the site asked for, so another server wouldn't help.
type refusal struct{ status string }

func (r *refusal) Error() string { return "the server answered " + r.status }

// busy is a server that takes no more connections for now; the others may.
type busy struct{ status string }

func (b *busy) Error() string { return "the server is full: " + b.status }

// hiccup is a failure that can be the server's own or the site's: one more server tells.
type hiccup struct{ status string }

func (h *hiccup) Error() string { return "the server answered " + h.status }

// order is the servers to try now: the fastest first, then others of its location, so sites keep
// seeing one country, and the full ones last.
func (p *Pool) order() []Server {
	p.mu.Lock()
	defer p.mu.Unlock()
	now := time.Now()
	out := append([]Server(nil), p.servers...)
	if len(out) == 0 {
		return out
	}
	home := out[0].Region
	rank := func(s Server) int {
		switch {
		case p.open[s.Address] >= maxOpen || now.Before(p.full[s.Address]):
			return 2
		case s.Region != home:
			return 1
		}
		return 0
	}
	sort.SliceStable(out, func(i, j int) bool { return rank(out[i]) < rank(out[j]) })
	return out
}

// Dial opens a connection to address through the best server that takes it.
func (p *Pool) Dial(ctx context.Context, address string) (net.Conn, error) {
	servers := p.order()
	last := errors.New("no server works now")
	failed, doubts := 0, 0
	for i, s := range servers {
		var err error
		if i == 0 {
			if conn, ok := p.takeWarm(s); ok {
				var c net.Conn
				if c, err = p.ask(conn, s, address); err == nil {
					return c, nil
				}
				// A spare connection may have died while it waited; an answer is an answer.
				if !answered(err) {
					err = nil
				}
			}
			if err == nil {
				var c net.Conn
				if c, err = p.through(ctx, s, address); err == nil {
					return c, nil
				}
			}
		} else {
			var c net.Conn
			if c, err = p.through(ctx, s, address); err == nil {
				return c, nil
			}
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		last = err
		var about *refusal
		var full *busy
		var doubt *hiccup
		switch {
		case errors.As(err, &about):
			return nil, err
		case errors.As(err, &full):
			p.mu.Lock()
			p.full[s.Address] = time.Now().Add(fullFor)
			p.mu.Unlock()
			p.note(err)
		case errors.As(err, &doubt):
			p.note(err)
			if doubts++; doubts == 2 {
				return nil, &refusal{doubt.status}
			}
		default:
			p.demote(s)
			if failed++; failed == dialTries {
				p.searchAgain()
				return nil, last
			}
		}
	}
	if failed > 0 || len(servers) == 0 {
		p.searchAgain()
	}
	return nil, last
}

func answered(err error) bool {
	var about *refusal
	var full *busy
	var doubt *hiccup
	return errors.As(err, &about) || errors.As(err, &full) || errors.As(err, &doubt)
}

// through opens a new connection to a server and asks it for address.
func (p *Pool) through(ctx context.Context, s Server, address string) (net.Conn, error) {
	conn, err := p.dial(ctx, s)
	if err != nil {
		return nil, err
	}
	return p.ask(conn, s, address)
}

// ask hands address to an open server and counts the connection until it is closed.
func (p *Pool) ask(conn net.Conn, s Server, address string) (net.Conn, error) {
	c, err := connect(conn, s, address)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	go p.warmUp(s)
	p.mu.Lock()
	p.open[s.Address]++
	p.mu.Unlock()
	return &counted{buffered: c, done: func() {
		p.mu.Lock()
		p.open[s.Address]--
		p.mu.Unlock()
	}}, nil
}

// counted tells the pool once when it is closed.
type counted struct {
	*buffered
	once sync.Once
	done func()
}

func (c *counted) Close() error {
	c.once.Do(c.done)
	return c.buffered.Close()
}

// note logs what servers answer instead of connecting, at most once a minute.
func (p *Pool) note(err error) {
	p.mu.Lock()
	p.denied++
	n := p.denied
	due := time.Since(p.noted) > time.Minute
	open := 0
	for _, c := range p.open {
		open += c
	}
	if due {
		p.noted, p.denied = time.Now(), 0
	}
	p.mu.Unlock()
	if due {
		warnf("%v; trying another server (%d such answer(s), %d connection(s) open)", err, n, open)
	}
}

// demote moves a server that failed behind the others.
func (p *Pool) demote(s Server) {
	p.mu.Lock()
	defer p.mu.Unlock()
	var others, same []Server
	for _, x := range p.servers {
		if x.Address == s.Address {
			same = append(same, x)
		} else {
			others = append(others, x)
		}
	}
	p.servers = append(others, same...)
}

// A few connections wait with their TLS handshake done, so opening a site takes fewer round trips.
func (p *Pool) takeWarm(s Server) (net.Conn, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for len(p.warm) > 0 {
		w := p.warm[len(p.warm)-1]
		p.warm = p.warm[:len(p.warm)-1]
		if time.Since(w.at) < warmLife && s.Address == w.server.Address {
			return w.conn, true
		}
		_ = w.conn.Close()
	}
	return nil, false
}

func (p *Pool) warmUp(s Server) {
	p.mu.Lock()
	busy := p.warming
	p.warming = true
	p.mu.Unlock()
	if busy {
		return
	}
	defer func() {
		p.mu.Lock()
		p.warming = false
		p.mu.Unlock()
	}()
	for {
		p.mu.Lock()
		var kept []warmConn
		for _, w := range p.warm {
			if time.Since(w.at) < warmLife {
				kept = append(kept, w)
			} else {
				_ = w.conn.Close()
			}
		}
		p.warm = kept
		full := len(kept) >= warmConns
		p.mu.Unlock()
		if full {
			return
		}
		conn, err := p.dial(context.Background(), s)
		if err != nil {
			return
		}
		p.mu.Lock()
		p.warm = append(p.warm, warmConn{conn, s, time.Now()})
		p.mu.Unlock()
	}
}

// dial connects to a server and checks its certificate.
func (p *Pool) dial(ctx context.Context, s Server) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(ctx, dialTimeout)
	defer cancel()
	raw, err := p.route.resolver.DialContext(ctx, "tcp", s.Address)
	if err != nil {
		return nil, err
	}
	conn := tls.Client(raw, &tls.Config{
		ServerName: s.SNI,
		NextProtos: []string{"http/1.1"},
		// Checked below instead, against the name it must carry, not the one sent (which may be none).
		InsecureSkipVerify: true,
		VerifyConnection: func(cs tls.ConnectionState) error {
			between := x509.NewCertPool()
			for _, c := range cs.PeerCertificates[1:] {
				between.AddCert(c)
			}
			_, err := cs.PeerCertificates[0].Verify(x509.VerifyOptions{DNSName: s.Verify, Intermediates: between})
			return err
		},
	})
	if err := conn.HandshakeContext(ctx); err != nil {
		_ = raw.Close()
		return nil, err
	}
	return conn, nil
}

// connect asks an open server for a connection to address.
func connect(conn net.Conn, s Server, address string) (*buffered, error) {
	_ = conn.SetDeadline(time.Now().Add(dialTimeout))
	auth := base64.StdEncoding.EncodeToString([]byte(s.User + ":" + s.Password))
	if _, err := fmt.Fprintf(conn, "CONNECT %s HTTP/1.1\r\nHost: %s\r\nProxy-Authorization: Basic %s\r\n\r\n", address, address, auth); err != nil {
		return nil, err
	}
	r := bufio.NewReader(conn)
	res, err := http.ReadResponse(r, &http.Request{Method: http.MethodConnect})
	if err != nil {
		return nil, err
	}
	if res.StatusCode != http.StatusOK {
		status := fmt.Sprintf("%d %s", res.StatusCode, http.StatusText(res.StatusCode))
		switch {
		case res.StatusCode == http.StatusProxyAuthRequired || res.StatusCode == http.StatusUnauthorized:
			return nil, fmt.Errorf("the server refused the guest: %s", status)
		// 509 (not in the standard) is what Opera's say; see maxOpen.
		case res.StatusCode == http.StatusTooManyRequests || res.StatusCode == http.StatusServiceUnavailable || res.StatusCode == 509:
			return nil, &busy{status}
		case res.StatusCode >= 500:
			return nil, &hiccup{status}
		}
		return nil, &refusal{status}
	}
	_ = conn.SetDeadline(time.Time{})
	return &buffered{Conn: conn, r: r}, nil
}

// buffered gives back what was read past the proxy's answer.
type buffered struct {
	net.Conn
	r *bufio.Reader
}

func (b *buffered) Read(p []byte) (int, error) { return b.r.Read(p) }

// CloseWrite tells the other side that nothing more comes, while its answer still can.
func (b *buffered) CloseWrite() error {
	if c, ok := b.Conn.(interface{ CloseWrite() error }); ok {
		return c.CloseWrite()
	}
	return nil
}

// probe fetches a small page through a server; the time is that of the request alone.
func (p *Pool) probe(ctx context.Context, s Server) (int64, error) {
	ctx, cancel := context.WithTimeout(ctx, probeTimeout)
	defer cancel()
	conn, err := p.dial(ctx, s)
	if err != nil {
		return 0, err
	}
	defer conn.Close()
	began := time.Now()
	c, err := connect(conn, s, "www.gstatic.com:80")
	if err != nil {
		return 0, err
	}
	_ = c.SetDeadline(began.Add(probeTimeout))
	if _, err := fmt.Fprint(c, "GET /generate_204 HTTP/1.1\r\nHost: www.gstatic.com\r\nConnection: close\r\n\r\n"); err != nil {
		return 0, err
	}
	res, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil {
		return 0, err
	}
	if res.StatusCode != http.StatusNoContent {
		return 0, fmt.Errorf("the test page answered %s", res.Status)
	}
	return time.Since(began).Milliseconds(), nil
}
