package main

// Keeps one good OpenVPN tunnel open, with a second one ready behind it, out of the many servers a
// network offers. The counterpart of pool.go, whose servers are HTTPS proxies.

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"sort"
	"strings"
	"sync"
	"time"
)

// VPNServer is one way into one server.
type VPNServer struct {
	Host    string `json:"host"`
	Address string `json:"address"`
	Country string `json:"country"`
	UDP     bool   `json:"udp,omitempty"`
	// Obfs4 is the settings of the obfs4 transport in front of it, when there is one.
	Obfs4  string `json:"obfs4,omitempty"`
	Cipher string `json:"cipher"`
	Auth   string `json:"auth"`
	CA     string `json:"ca,omitempty"`
	Cert   string `json:"cert,omitempty"`
	Key    string `json:"key,omitempty"`
	User   string `json:"user,omitempty"`
	Pass   string `json:"pass,omitempty"`
	// Score is the network's own opinion of it; more is better.
	Score int64 `json:"score,omitempty"`

	ms   int64
	mbps float64
}

// worth is how good a server is for everyday use: its speed, less the longer each request takes.
func (s VPNServer) worth() float64 { return (min(s.mbps, 50) + 0.2) / (1 + float64(s.ms)/400) }

func (s VPNServer) key() string { return fmt.Sprint(s.Address, s.UDP, s.Obfs4 != "") }

// VPNNetwork is a network of OpenVPN servers.
type VPNNetwork interface {
	// List asks the network for its servers. What it returns is kept for when it can't be asked.
	List(ctx context.Context) ([]VPNServer, error)
	// Config turns a server into what it takes to connect.
	Config(s VPNServer) (VPNConfig, error)
}

const (
	tunnelTries  = 24              // servers tried at the same time
	tunnelGrace  = 2 * time.Second // how long others get to answer once one works
	tunnelWeigh  = 2 * time.Second // how long the quickest few are timed on a download
	weighAtOnce  = 5
	tunnelStart  = 60 * time.Second // for the first one
	tunnelWatch  = 20 * time.Second
	tunnelDead   = 3 // connections in a row that got no answer
	listFresh    = time.Hour
	listRetry    = 10 * time.Minute
	provenAtMost = 12
)

type Tunnels struct {
	network VPNNetwork
	region  string
	file    string
	route   *Route
	// obfs4 is the local SOCKS address of the obfs4 transport; empty when there is none.
	obfs4 string
	// relayed: inside another tunnel, which carries TCP only.
	relayed bool

	mu      sync.Mutex
	servers []VPNServer
	listed  time.Time
	proven  []VPNServer // the ones that worked, best first
	now     *running
	spare   *running
	missed  int
	asked   time.Time // when the list was last asked for behind a working tunnel
	wake    chan struct{}
}

type running struct {
	*Tunnel
	server VPNServer
}

type savedTunnels struct {
	Places  []Location  `json:"places"`
	Servers []VPNServer `json:"vpnServers"`
	Proven  []VPNServer `json:"proven"`
	Listed  time.Time   `json:"listed"`
}

func newTunnels(network VPNNetwork, region, file string, route *Route) *Tunnels {
	t := &Tunnels{network: network, region: region, file: file, route: route, wake: make(chan struct{}, 1)}
	var s savedTunnels
	if raw, err := os.ReadFile(file); err == nil && json.Unmarshal(raw, &s) == nil {
		t.servers, t.proven, t.listed = s.Servers, s.Proven, s.Listed
	}
	return t
}

// placesOf lists the countries the servers are in, the ones with most servers first.
func placesOf(servers []VPNServer) []Location {
	count := map[string]int{}
	seen := map[string]bool{}
	for _, s := range servers {
		if s.Country != "" && !seen[s.Country+s.Host] {
			seen[s.Country+s.Host] = true
			count[s.Country]++
		}
	}
	var out []Location
	for c := range count {
		out = append(out, Location{Code: c, Country: c, Name: c})
	}
	sort.Slice(out, func(i, j int) bool {
		if count[out[i].Code] != count[out[j].Code] {
			return count[out[i].Code] > count[out[j].Code]
		}
		return out[i].Code < out[j].Code
	})
	return out
}

func (t *Tunnels) save() {
	t.mu.Lock()
	raw, err := json.Marshal(savedTunnels{Places: placesOf(t.servers), Servers: t.servers, Proven: t.proven, Listed: t.listed})
	t.mu.Unlock()
	if err == nil {
		_ = os.WriteFile(t.file, raw, 0o600)
	}
}

func (t *Tunnels) fresh() bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return len(t.servers) > 0 && time.Since(t.listed) < listFresh
}

// list refreshes the servers when the known ones are old.
func (t *Tunnels) list(ctx context.Context) error {
	if t.fresh() {
		return nil
	}
	found, err := t.network.List(ctx)
	if err != nil {
		return err
	}
	if len(found) == 0 {
		return errors.New("the network listed no server")
	}
	t.mu.Lock()
	t.servers, t.listed = found, time.Now()
	t.mu.Unlock()
	t.save()
	return nil
}

func (t *Tunnels) locations(ctx context.Context) ([]Location, error) {
	if err := t.list(ctx); err != nil {
		return nil, err
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	return placesOf(t.servers), nil
}

// candidates is the servers to try, in order: what worked before, then the best of each country in turn,
// since the nearest country isn't known here.
func (t *Tunnels) candidates(except ...string) []VPNServer {
	t.mu.Lock()
	defer t.mu.Unlock()
	taken := map[string]bool{}
	for _, k := range except {
		taken[k] = true
	}
	var out []VPNServer
	add := func(s VPNServer) {
		if taken[s.key()] || t.region != "" && !strings.EqualFold(s.Country, t.region) {
			return
		}
		// Another tunnel carries only TCP, and the filtering obfs4 hides from isn't inside it.
		if s.Obfs4 != "" && t.obfs4 == "" || t.relayed && (s.UDP || s.Obfs4 != "") {
			return
		}
		taken[s.key()] = true
		out = append(out, s)
	}
	for _, s := range t.proven {
		add(s)
	}
	groups := map[string][]VPNServer{}
	var order []string
	all := append([]VPNServer(nil), t.servers...)
	sort.SliceStable(all, func(i, j int) bool { return all[i].Score > all[j].Score })
	for _, s := range all {
		if groups[s.Country] == nil {
			order = append(order, s.Country)
		}
		groups[s.Country] = append(groups[s.Country], s)
	}
	for left := true; left; {
		left = false
		for _, c := range order {
			if g := groups[c]; len(g) > 0 {
				add(g[0])
				groups[c] = g[1:]
				left = true
			}
		}
	}
	return out
}

// open connects to one server and checks that it carries traffic.
func (t *Tunnels) open(ctx context.Context, s VPNServer) (*running, error) {
	config, err := t.network.Config(s)
	if err != nil {
		return nil, err
	}
	config.UDP = s.UDP
	d, cancel := context.WithTimeout(ctx, dialTimeout)
	defer cancel()
	var conn net.Conn
	switch {
	case s.Obfs4 != "":
		conn, err = socksDial(d, t.obfs4, s.Obfs4, s.Address)
	case s.UDP:
		var u net.Dialer
		conn, err = u.DialContext(d, "udp", s.Address)
		if c, ok := conn.(*net.UDPConn); ok {
			_ = c.SetReadBuffer(4 << 20)
			_ = c.SetWriteBuffer(1 << 20)
		}
	default:
		conn, err = t.route.resolver.DialContext(d, "tcp", s.Address)
	}
	if err != nil {
		return nil, err
	}
	tunnel, err := openTunnel(ctx, conn, config)
	if err != nil {
		return nil, err
	}
	ms, err := tunnel.probe(ctx)
	if err != nil {
		tunnel.Close()
		return nil, fmt.Errorf("it connected but carried nothing (%w)", err)
	}
	s.ms = ms
	return &running{tunnel, s}, nil
}

// find opens servers side by side and returns up to want of them, fastest first.
func (t *Tunnels) find(ctx context.Context, list []VPNServer, want int) ([]*running, error) {
	ctx, cancel := context.WithCancel(ctx)
	type result struct {
		r   *running
		err error
	}
	results := make(chan result, len(list))
	slots := make(chan struct{}, tunnelTries)
	for _, s := range list {
		go func() {
			select {
			case slots <- struct{}{}:
			case <-ctx.Done():
				results <- result{nil, ctx.Err()}
				return
			}
			defer func() { <-slots }()
			if ctx.Err() != nil {
				results <- result{nil, ctx.Err()}
				return
			}
			r, err := t.open(ctx, s)
			results <- result{r, err}
		}()
	}
	var working []*running
	var failed error
	var grace <-chan time.Time
	left := len(list)
wait:
	for left > 0 {
		select {
		case got := <-results:
			left--
			if got.err != nil {
				failed = got.err
				continue
			}
			working = append(working, got.r)
			if grace == nil {
				grace = time.After(tunnelGrace)
			}
		case <-grace:
			break wait
		case <-ctx.Done():
			break wait
		}
	}
	cancel()
	// What still opens now is closed again: these servers are other people's.
	go func() {
		for range left {
			if got := <-results; got.r != nil {
				got.r.Close()
			}
		}
	}()
	if len(working) == 0 {
		if failed == nil {
			failed = errors.New("none answered in time")
		}
		return nil, fmt.Errorf("none of the %d server(s) carried traffic (%v)", len(list), failed)
	}
	sort.SliceStable(working, func(i, j int) bool { return working[i].server.ms < working[j].server.ms })
	// Volunteers' lines differ a hundredfold, and a quick answer says nothing about that.
	if weigh := working[:min(weighAtOnce, len(working))]; len(weigh) > 1 {
		var wait sync.WaitGroup
		for _, r := range weigh {
			wait.Add(1)
			go func() {
				defer wait.Done()
				r.server.mbps = r.speed(tunnelWeigh)
			}()
		}
		wait.Wait()
		sort.SliceStable(weigh, func(i, j int) bool { return weigh[i].server.worth() > weigh[j].server.worth() })
	}
	t.remember(working)
	for _, r := range working[min(want, len(working)):] {
		r.Close()
	}
	return working[:min(want, len(working))], nil
}

func (t *Tunnels) remember(found []*running) {
	t.mu.Lock()
	var list []VPNServer
	seen := map[string]bool{}
	for _, r := range found {
		seen[r.server.key()] = true
		list = append(list, r.server)
	}
	for _, s := range t.proven {
		if !seen[s.key()] {
			list = append(list, s)
		}
	}
	t.proven = list[:min(len(list), provenAtMost)]
	t.mu.Unlock()
	t.save()
}

// forget takes a server that failed off the list of good ones.
func (t *Tunnels) forget(s VPNServer) {
	t.mu.Lock()
	var kept []VPNServer
	for _, p := range t.proven {
		if p.key() != s.key() {
			kept = append(kept, p)
		}
	}
	t.proven = kept
	t.mu.Unlock()
}

// start opens the first tunnel. signIn tells that the list couldn't be had, so there was nothing to try.
func (t *Tunnels) start(ctx context.Context) (signIn bool, err error) {
	c, cancel := context.WithTimeout(ctx, tunnelStart)
	defer cancel()
	// The list is often blocked where the servers aren't, so the ones known from before go first; a new list
	// then comes through the tunnel (see keep).
	if known := t.candidates(); len(known) > 0 && !t.fresh() {
		known = known[:min(len(known), tunnelTries)]
		logf("trying %d server(s) known from before", len(known))
		if found, err := t.find(c, known, 2); err == nil {
			t.use(found)
			return false, nil
		}
	}
	listErr := t.list(c)
	list := t.candidates()
	if len(list) == 0 {
		if listErr != nil {
			return true, listErr
		}
		if t.region != "" {
			return false, fmt.Errorf("the location %s is not offered now; pick another one", t.region)
		}
		return false, errors.New("the network has no server that can be used here")
	}
	if listErr != nil {
		warnf("couldn't get the list (%v); trying the %d server(s) known from before", listErr, len(list))
	}
	logf("trying %d server(s), %d at a time", len(list), tunnelTries)
	found, err := t.find(c, list, 2)
	if err != nil {
		return listErr != nil, err
	}
	t.use(found)
	return false, nil
}

// use starts with the servers found: the first for traffic, the second behind it.
func (t *Tunnels) use(found []*running) {
	t.mu.Lock()
	t.now = found[0]
	if len(found) > 1 {
		t.spare = found[1]
	}
	places := placesOf(t.servers)
	t.mu.Unlock()
	emit(event{Type: "locations", Locations: places})
	s := found[0].server
	logf("using %s in %s over %s, %d ms, %.1f Mbps", s.Host, s.Country, transportOf(s), s.ms, s.mbps)
	emit(event{Type: "ready", Region: s.Country, Name: s.Country, Ms: s.ms})
}

// renew gets a new list behind the tunnel in use.
func (t *Tunnels) renew(ctx context.Context) {
	if t.fresh() || time.Since(t.asked) < listRetry {
		return
	}
	t.asked = time.Now()
	go func() {
		c, cancel := context.WithTimeout(ctx, time.Minute)
		defer cancel()
		if t.list(c) == nil {
			t.mu.Lock()
			places := placesOf(t.servers)
			t.mu.Unlock()
			emit(event{Type: "locations", Locations: places})
		}
	}()
}

func transportOf(s VPNServer) string {
	switch {
	case s.Obfs4 != "":
		return "obfs4"
	case s.UDP:
		return "UDP"
	}
	return "TCP"
}

func ended(r *running) bool {
	if r == nil {
		return true
	}
	select {
	case <-r.Done():
		return true
	default:
		return false
	}
}

// keep watches the tunnel in use, moves to the spare when it dies, and opens a new spare.
func (t *Tunnels) keep(ctx context.Context) {
	for ctx.Err() == nil {
		t.mu.Lock()
		now, spare := t.now, t.spare
		t.mu.Unlock()
		var nowDone, spareDone <-chan struct{}
		if now != nil {
			nowDone = now.Done()
		}
		if spare != nil {
			spareDone = spare.Done()
		}
		check := false
		select {
		case <-ctx.Done():
			return
		case <-nowDone:
		case <-spareDone:
		case <-t.wake:
			check = true
		case <-time.After(tunnelWatch):
			check = true
		}
		if check && !ended(now) {
			if _, err := now.probe(ctx); err != nil && ctx.Err() == nil {
				if _, err = now.probe(ctx); err != nil && ctx.Err() == nil {
					warnf("%s in %s stopped carrying traffic (%v)", now.server.Host, now.server.Country, err)
					t.forget(now.server)
					now.Close()
				}
			}
		}
		t.repair(ctx)
		t.renew(ctx)
	}
}

func (t *Tunnels) repair(ctx context.Context) {
	t.mu.Lock()
	if ended(t.spare) {
		t.spare = nil
	}
	if ended(t.now) {
		if t.now != nil {
			warnf("lost %s in %s (%v)", t.now.server.Host, t.now.server.Country, t.now.vpn.err)
		}
		t.now, t.spare, t.missed = t.spare, nil, 0
		if t.now != nil {
			logf("moved to %s in %s", t.now.server.Host, t.now.server.Country)
		}
	}
	now, spare := t.now, t.spare
	t.mu.Unlock()
	if now != nil && spare != nil {
		return
	}
	c, cancel := context.WithTimeout(ctx, tunnelStart)
	defer cancel()
	if err := t.list(c); err != nil && now == nil {
		warnf("couldn't get the list (%v)", err)
	}
	want, used := 2, []string{}
	if now != nil {
		want, used = 1, append(used, now.server.key())
	}
	list := t.candidates(used...)
	if now != nil {
		// A spare isn't urgent: a few good ones are enough to ask.
		list = list[:min(len(list), 6)]
	}
	if len(list) == 0 {
		t.pause(ctx)
		return
	}
	found, err := t.find(c, list, want)
	if err != nil {
		if ctx.Err() == nil && now == nil {
			warnf("%v; trying again", err)
		}
		t.pause(ctx)
		return
	}
	t.mu.Lock()
	for _, r := range found {
		switch {
		case ended(t.now):
			t.now = r
			logf("moved to %s in %s", r.server.Host, r.server.Country)
		case t.spare == nil:
			t.spare = r
		default:
			r.Close()
		}
	}
	t.mu.Unlock()
}

func (t *Tunnels) pause(ctx context.Context) {
	select {
	case <-ctx.Done():
	case <-time.After(5 * time.Second):
	}
}

// current is the tunnel in use; while there is none, it waits a little for the next.
func (t *Tunnels) current(ctx context.Context) (*running, error) {
	for {
		t.mu.Lock()
		now := t.now
		if ended(now) && !ended(t.spare) {
			now = t.spare
		}
		t.mu.Unlock()
		if !ended(now) {
			return now, nil
		}
		select {
		case <-ctx.Done():
			return nil, errors.New("no server works now")
		case <-time.After(200 * time.Millisecond):
		}
	}
}

func (t *Tunnels) Dial(ctx context.Context, address string) (net.Conn, error) {
	r, err := t.current(ctx)
	if err != nil {
		return nil, err
	}
	d, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	conn, err := r.Dial(d, address)
	silent := err != nil && d.Err() != nil
	t.mu.Lock()
	if err == nil {
		t.missed = 0
	} else if silent {
		t.missed++
	}
	look := t.missed >= tunnelDead
	if look {
		t.missed = 0
	}
	t.mu.Unlock()
	if look {
		select {
		case t.wake <- struct{}{}:
		default:
		}
	}
	return conn, err
}

func (t *Tunnels) close() {
	t.mu.Lock()
	now, spare := t.now, t.spare
	t.mu.Unlock()
	for _, r := range []*running{now, spare} {
		if r != nil {
			r.Close()
		}
	}
}
