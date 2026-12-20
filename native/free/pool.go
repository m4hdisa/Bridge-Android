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
	"sync/atomic"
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
	// When it last carried a request, in Unix seconds.
	Seen int64 `json:"seen,omitempty"`
	// When it last won a race (see raceAmong), in Unix seconds.
	Won int64 `json:"won,omitempty"`

	ms int64
}

const (
	startTimeout = 60 * time.Second
	probeTimeout = 9 * time.Second
	// Servers as near as each other can differ thirtyfold in speed (7 and 200 Mbit/s at 190 ms, measured), and what
	// runs inside Opera lives on one connection to one of them. So the nearest few race over a small download
	// before the first is used, and the winner is remembered.
	raceAmong = 4
	raceBytes = 1 << 20
	raceTime  = 2500 * time.Millisecond
	raceKeeps = 24 * time.Hour
	// Once one server works, how long the others get to show they are faster.
	probeGrace  = 1200 * time.Millisecond
	probeAtOnce = 24
	dialTimeout = 10 * time.Second
	dialTries   = 3
	// The guest's sign-in and the servers' passwords are renewed this often.
	renewEvery = 4 * time.Hour
	renewRetry = 2 * time.Minute
	// When a location had no server to give, it is asked again this soon, then after twice as long each time.
	shortRetry = 3 * time.Minute
	// With nothing to connect to, it is asked this often before giving up.
	shortTries = 5
	// Servers that worked are remembered this long, at most this many of each location.
	rememberFor  = 3 * 24 * time.Hour
	rememberEach = 12
	// Servers that worked this lately are tried before signing in, for at most beforeWait.
	beforeFor  = 24 * time.Hour
	beforeWait = 5 * time.Second
	// With this many servers working, a location that had none to give is no reason to sign in again soon.
	enough = 3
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

// How long it waits in between.
var shortPause = 4 * time.Second

// renewer is a network whose servers take any of its guests, so one that worked before is worth trying also
// when the network doesn't list it now. It keeps the sign-in it worked with: one made later can be refused by
// every server (502) while the older one goes on working, as when the API is asked from an Iranian line (logs
// of 2026-12-17: 0.9.0 kept the old one and connected; 0.9.7 to 0.9.9 replaced it and were cut).
type renewer interface{ Renew(Server) Server }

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
	// short: a location gave no server the last time it was asked, so there may soon be better ones.
	short bool
	// gave: at least one location had a server to give then.
	gave bool
	// patient asks again and again while the network has nothing to give. Without it that counts as the
	// sign-in not working from here: to some countries' addresses Opera's API never gives a server, while
	// the servers themselves take them (an Iranian line's log, 2026-12-17).
	patient bool
	// proxied: signing in goes through another tunnel this time.
	proxied bool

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

// otherSignIn is, for each of `found`, the same server with the sign-in to try when that one fails: the one it
// worked with for a server just listed, the present one for a server from before. By address.
func (p *Pool) otherSignIn(found []Server) map[string]Server {
	out := map[string]Server{}
	r, ok := p.network.(renewer)
	if !ok {
		return out
	}
	p.login.Lock()
	defer p.login.Unlock()
	p.mu.Lock()
	defer p.mu.Unlock()
	differs := func(a, b Server) bool { return a.User != b.User || a.Password != b.Password }
	for _, s := range found {
		if now := r.Renew(s); differs(now, s) {
			out[s.Address] = now
		}
		for _, list := range [][]Server{p.last, p.servers} {
			for _, x := range list {
				if x.Address == s.Address && differs(x, s) {
					out[s.Address] = x
				}
			}
		}
	}
	return out
}

// remembered is the servers of the chosen location that worked before, without those in `but`.
func (p *Pool) remembered(but []Server) []Server {
	known := map[string]bool{}
	for _, s := range but {
		known[s.Address] = true
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	var out []Server
	for _, s := range p.last {
		if !known[s.Address] && (p.region == "" || strings.EqualFold(s.Region, p.region)) {
			out = append(out, s)
		}
	}
	return out
}

// remember is what to keep of the servers that worked: the ones that do now, then, where the network
// takes them back, the ones that did lately. working and before are fastest or latest first.
func remember(working, before []Server, now time.Time, keepOld bool) []Server {
	out := make([]Server, 0, len(working))
	seen := map[string]bool{}
	each := map[string]int{}
	for _, s := range working {
		s.Seen = now.Unix()
		seen[s.Address] = true
		each[s.Region]++
		out = append(out, s)
	}
	if !keepOld {
		return out
	}
	for _, s := range before {
		if seen[s.Address] || each[s.Region] >= rememberEach || now.Sub(time.Unix(s.Seen, 0)) > rememberFor {
			continue
		}
		seen[s.Address] = true
		each[s.Region]++
		out = append(out, s)
	}
	return out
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

// discover returns every server of the chosen location, or of all of them: the ones listed now, and
// where the network takes them, the ones that worked before.
func (p *Pool) discover(ctx context.Context) ([]Server, error) {
	p.setShort(true)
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
	// "Fastest" on a network with many far-away places (1VPN has about 76) only tries the near ones:
	// probing hundreds of servers stalls a phone, and a pool spread over continents keeps changing
	// the country sites see, which breaks sign-ins.
	if n, ok := p.network.(nearer); ok && p.region == "" {
		var near []string
		for _, l := range places {
			if n.Near(l) {
				near = append(near, l.Code)
			}
		}
		if len(near) > 0 {
			regions = near
		}
	}
	p.login.Lock()
	defer p.login.Unlock()
	var all []Server
	var failed error
	gave, answered := 0, false
	// One after the other, as the networks' own programs ask.
	for _, r := range regions {
		found, err := p.network.Servers(ctx, r)
		if err != nil {
			failed = err
			var no *apiError
			answered = answered || errors.As(err, &no)
			warnf("%s: %v", p.nameOf(r), err)
			continue
		}
		if len(found) > 0 {
			gave++
		}
		all = append(all, found...)
	}
	p.noteGuest()
	p.mu.Lock()
	p.short, p.gave = gave < len(regions), gave > 0
	p.mu.Unlock()
	listed := len(all)
	if _, ok := p.network.(renewer); ok {
		all = append(all, p.remembered(all)...)
	}
	if len(all) == 0 {
		if failed == nil {
			failed, answered = errors.New("the network gave no server"), true
		}
		if answered {
			return nil, &shortage{failed}
		}
		return nil, failed
	}
	if before := len(all) - listed; before > 0 {
		logf("%d server(s) in %d location(s), and %d that worked before", listed, gave, before)
	} else {
		logf("%d server(s) in %d location(s)", listed, gave)
	}
	return all, nil
}

// nearer is a network whose "Fastest" should only try the places near Iran.
type nearer interface{ Near(l Location) bool }

// shortage is the network answering that it has no server to give now, which passes by itself.
type shortage struct{ why error }

func (s *shortage) Error() string { return s.why.Error() }

func (p *Pool) isShort() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.short
}

func (p *Pool) setShort(short bool) {
	p.mu.Lock()
	p.short = short
	p.mu.Unlock()
}

// nextRenewal is how long to wait before signing in again; `shorts` counts the waits in a row since a
// location had nothing to give.
func nextRenewal(short bool, shorts int) time.Duration {
	if !short {
		return renewEvery
	}
	wait := shortRetry << min(shorts, 7)
	return min(wait, renewEvery)
}

// start finds servers that work. signIn tells that the error came from the API, not from them.
func (p *Pool) start(ctx context.Context) (signIn bool, err error) {
	if !p.proxied && p.startBefore(ctx) {
		return false, nil
	}
	c, cancel := context.WithTimeout(ctx, startTimeout)
	defer cancel()
	var none *shortage
	for try := 1; ; try++ {
		var found []Server
		found, err = p.discover(c)
		if err == nil {
			if err = p.keepWorking(ctx, found); err == nil {
				return false, nil
			}
			// Only servers from before were left to try, and none works now: what passes is the shortage.
			if !p.isShort() {
				return false, err
			}
		} else if !errors.As(err, &none) {
			break
		}
		if !p.patient && !p.gave {
			return true, err
		}
		if try == shortTries || c.Err() != nil {
			return false, err
		}
		logf("none works yet (%v); asking for other servers in %d s", err, int(shortPause.Seconds()))
		select {
		case <-c.Done():
			return false, err
		case <-time.After(shortPause):
		}
	}
	// The API may be blocked here while the servers are not.
	found := p.remembered(nil)
	if len(found) > 0 && ctx.Err() == nil {
		warnf("couldn't sign in (%v); trying the %d server(s) that worked before", err, len(found))
		if p.keepWorking(ctx, found) == nil {
			return false, nil
		}
	}
	return true, err
}

// startBefore starts with the servers that worked last time, with the sign-in they worked with, before the API
// is asked anything: it is quicker, and some lines get nothing from the API.
func (p *Pool) startBefore(ctx context.Context) bool {
	if _, ok := p.network.(renewer); !ok {
		return false
	}
	var fresh []Server
	for _, s := range p.remembered(nil) {
		if time.Since(time.Unix(s.Seen, 0)) < beforeFor {
			fresh = append(fresh, s)
		}
	}
	if len(fresh) == 0 {
		return false
	}
	c, cancel := context.WithTimeout(ctx, beforeWait)
	defer cancel()
	if err := p.keepWorking(c, fresh); err != nil {
		logf("the %d server(s) from last time don't work now (%v)", len(fresh), err)
		return false
	}
	if len(p.places) > 0 {
		emit(event{Type: "locations", Locations: p.places})
	}
	return true
}

// keepWorking tries every server and keeps the ones that answer. It returns soon after the first
// works; slower ones join when they answer.
func (p *Pool) keepWorking(ctx context.Context, found []Server) error {
	type result struct {
		s   Server
		err error
	}
	results := make(chan result, len(found))
	others := p.otherSignIn(found)
	slots := make(chan struct{}, probeAtOnce)
	for _, s := range found {
		go func() {
			slots <- struct{}{}
			defer func() { <-slots }()
			ms, err := p.probe(ctx, s)
			if other, ok := others[s.Address]; err != nil && ok && ctx.Err() == nil {
				if again, e := p.probe(ctx, other); e == nil {
					s, ms, err = other, again, nil
				}
			}
			s.ms = ms
			results <- result{s, err}
		}()
	}
	var working []Server
	var failed error
	var grace <-chan time.Time
	// The server in use stays first while it works: another would change the country and address sites see.
	// Only one that answers in less than half the time is worth that.
	stay := ""
	p.mu.Lock()
	if len(p.servers) > 0 {
		stay = p.servers[0].Address
	}
	p.mu.Unlock()
	publish := func() {
		sort.SliceStable(working, func(i, j int) bool { return working[i].ms < working[j].ms })
		best := working[0].ms
		sort.SliceStable(working, func(i, j int) bool {
			if a, b := working[i].Address == stay && working[i].ms <= 2*best, working[j].Address == stay && working[j].ms <= 2*best; a != b {
				return a
			}
			return working[i].ms < working[j].ms
		})
		p.mu.Lock()
		p.servers = append([]Server(nil), working...)
		_, keepOld := p.network.(renewer)
		p.last = remember(working, p.last, time.Now(), keepOld)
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
	if stay == "" {
		stay = p.quickest(ctx, working)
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
		logf("%d of %d server(s) work; the one in use answered in %d ms (%s)", len(working), len(found), working[0].ms, p.nameOf(working[0].Region))
	}()
	return nil
}

// quickest is the address of the server to use of those that just answered: the one that won a race lately, or
// the winner of one now. The nearest stays when it is about as fast.
func (p *Pool) quickest(ctx context.Context, working []Server) string {
	near := append([]Server(nil), working...)
	sort.SliceStable(near, func(i, j int) bool { return near[i].ms < near[j].ms })
	n := 1
	for n < len(near) && n < raceAmong && near[n].ms <= near[0].ms*3/2+30 {
		n++
	}
	near = near[:n]
	if n == 1 {
		return near[0].Address
	}
	for _, s := range near {
		if s.Won > 0 && time.Since(time.Unix(s.Won, 0)) < raceKeeps {
			return s.Address
		}
	}
	c, cancel := context.WithTimeout(ctx, raceTime)
	defer cancel()
	got := make([]atomic.Int64, n)
	var all sync.WaitGroup
	for i, s := range near {
		all.Add(1)
		go func() {
			defer all.Done()
			p.download(c, s, &got[i])
			if got[i].Load() >= raceBytes {
				cancel()
			}
		}()
	}
	all.Wait()
	won := 0
	for i := range near {
		if got[i].Load()*7/10 > got[won].Load() || (won != 0 && got[i].Load() > got[won].Load()) {
			won = i
		}
	}
	if got[won].Load() == 0 {
		return near[0].Address
	}
	logf("of the %d nearest servers the quickest download came from number %d (%d KB; the nearest %d KB)", n, won+1, got[won].Load()>>10, got[0].Load()>>10)
	for i := range working {
		if working[i].Address == near[won].Address {
			working[i].Won = time.Now().Unix()
		}
	}
	return near[won].Address
}

// download counts into got what arrives through s until it is enough or ctx ends.
func (p *Pool) download(ctx context.Context, s Server, got *atomic.Int64) {
	conn, err := p.dial(ctx, s)
	if err != nil {
		return
	}
	defer conn.Close()
	defer context.AfterFunc(ctx, func() { _ = conn.Close() })()
	c, err := connect(conn, s, raceHost+":80")
	if err != nil {
		return
	}
	if _, err := fmt.Fprintf(c, "GET %s HTTP/1.1\r\nHost: %s\r\nRange: bytes=0-%d\r\nConnection: close\r\n\r\n", racePath, raceHost, raceBytes-1); err != nil {
		return
	}
	res, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil || (res.StatusCode != http.StatusOK && res.StatusCode != http.StatusPartialContent) {
		return
	}
	buf := make([]byte, 32<<10)
	for {
		n, err := res.Body.Read(buf)
		if got.Add(int64(n)) >= raceBytes || err != nil {
			return
		}
	}
}

// A large file on Google's download servers, which Opera's servers reach well. speed.cloudflare.com answers 429 to
// addresses many people share (measured).
const (
	raceHost = "edgedl.me.gvt1.com"
	racePath = "/edgedl/chrome/install/GoogleChromeStandaloneEnterprise64.msi"
)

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
	shorts := 0
	due := func() time.Duration {
		p.mu.Lock()
		defer p.mu.Unlock()
		short := p.short && len(p.servers) < enough
		wait := nextRenewal(short, shorts)
		if short {
			shorts++
		} else {
			shorts = 0
		}
		return wait
	}
	wait := due()
	for {
		select {
		case <-ctx.Done():
			return
		case <-time.After(wait):
			logf("renewing the guest sign-in")
		case <-p.again:
			logf("looking for working servers again")
			// Mostly the line failed for a moment, not the servers.
			if p.keepWorking(ctx, p.remembered(nil)) == nil {
				continue
			}
		}
		c, cancel := context.WithTimeout(ctx, startTimeout)
		found, err := p.discover(c)
		cancel()
		if err == nil {
			err = p.keepWorking(ctx, found)
		}
		wait = due()
		if err != nil && ctx.Err() == nil {
			warnf("that didn't work (%v); the servers found before stay in use", err)
			wait = max(min(wait, renewEvery/8), renewRetry)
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

// testRoots is nil outside the tests: the system's certificates count.
var testRoots *x509.CertPool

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
			_, err := cs.PeerCertificates[0].Verify(x509.VerifyOptions{DNSName: s.Verify, Intermediates: between, Roots: testRoots})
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

// What a server is tried with: the second only when it answers that it can't open the first.
var probePages = []struct{ host, path string }{{"www.gstatic.com", "/generate_204"}, {"detectportal.firefox.com", "/success.txt"}}

// probe fetches a small page through a server; the time is that of the request alone.
func (p *Pool) probe(ctx context.Context, s Server) (ms int64, err error) {
	for _, page := range probePages {
		var about *hiccup
		if ms, err = p.fetch(ctx, s, page.host, page.path); err == nil || !errors.As(err, &about) {
			break
		}
	}
	return ms, err
}

func (p *Pool) fetch(ctx context.Context, s Server, host, path string) (int64, error) {
	ctx, cancel := context.WithTimeout(ctx, probeTimeout)
	defer cancel()
	conn, err := p.dial(ctx, s)
	if err != nil {
		return 0, err
	}
	defer conn.Close()
	began := time.Now()
	c, err := connect(conn, s, host+":80")
	if err != nil {
		return 0, err
	}
	_ = c.SetDeadline(began.Add(probeTimeout))
	if _, err := fmt.Fprintf(c, "GET %s HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", path, host); err != nil {
		return 0, err
	}
	res, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil {
		return 0, err
	}
	if res.StatusCode != http.StatusNoContent && res.StatusCode != http.StatusOK {
		return 0, fmt.Errorf("the test page answered %s", res.Status)
	}
	return time.Since(began).Milliseconds(), nil
}
