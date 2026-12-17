package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"sync"
	"time"
)

// Route is how the networks' APIs are reached: straight, or through `via` first when there is one.
type Route struct {
	resolver *Resolver
	mu       sync.Mutex
	via      dialer
}

func (r *Route) setVia(d dialer) {
	r.mu.Lock()
	r.via = d
	r.mu.Unlock()
}

func (r *Route) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	r.mu.Lock()
	via := r.via
	r.mu.Unlock()
	if via != nil {
		if conn, err := via(ctx, address); err == nil {
			return conn, nil
		}
	}
	return r.resolver.DialContext(ctx, network, address)
}

// Resolver finds addresses with DNS-over-HTTPS first: some providers answer blocked names with a
// block page's address, and while Bridge is connected Windows gets made-up addresses from it.
type Resolver struct {
	http *http.Client
	mu   sync.Mutex
	seen map[string]answer
	// through, when set, carries every connection instead of this computer's own line.
	through dialer
	// alone: inside a tunnel, where Windows' own answer would be the one of the line outside.
	alone bool
}

type answer struct {
	ips   []string
	until time.Time
}

var dohServers = []string{"https://1.1.1.1/dns-query", "https://8.8.8.8/resolve", "https://1.0.0.1/dns-query", "https://8.8.4.4/resolve"}

func newResolver() *Resolver {
	return &Resolver{http: &http.Client{Timeout: 5 * time.Second}, seen: map[string]answer{}}
}

var fakeRange = netip.MustParsePrefix("198.18.0.0/15")

// onInternet tells a real address from a block page's (10.10.34.x) or a made-up one.
func onInternet(ip string) bool {
	a, err := netip.ParseAddr(ip)
	return err == nil && a.IsGlobalUnicast() && !a.IsPrivate() && !fakeRange.Contains(a.Unmap())
}

func (r *Resolver) ask(ctx context.Context, server, host string) ([]string, error) {
	req, err := http.NewRequestWithContext(ctx, "GET", server+"?type=A&name="+url.QueryEscape(host), nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/dns-json")
	res, err := r.http.Do(req)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return nil, errors.New(res.Status)
	}
	var a struct {
		Answer []struct {
			Type int    `json:"type"`
			Data string `json:"data"`
		} `json:"Answer"`
	}
	if err := json.NewDecoder(res.Body).Decode(&a); err != nil {
		return nil, err
	}
	var ips []string
	for _, x := range a.Answer {
		if x.Type == 1 && onInternet(x.Data) {
			ips = append(ips, x.Data)
		}
	}
	if len(ips) == 0 {
		return nil, errors.New("no address")
	}
	return ips, nil
}

func (r *Resolver) Lookup(ctx context.Context, host string) ([]string, error) {
	if net.ParseIP(host) != nil {
		return []string{host}, nil
	}
	r.mu.Lock()
	known, ok := r.seen[host]
	r.mu.Unlock()
	if ok && time.Now().Before(known.until) {
		return known.ips, nil
	}
	c, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	type result struct {
		ips []string
		err error
	}
	results := make(chan result, len(dohServers)+1)
	for _, s := range dohServers {
		go func() {
			ips, err := r.ask(c, s, host)
			results <- result{ips, err}
		}()
	}
	asked := len(dohServers)
	if !r.alone {
		asked++
	}
	go func() {
		if r.alone {
			return
		}
		// Windows' own answer only when the others are slow or blocked.
		select {
		case <-time.After(1500 * time.Millisecond):
		case <-c.Done():
		}
		all, err := net.DefaultResolver.LookupIP(c, "ip4", host)
		var ips []string
		for _, ip := range all {
			if onInternet(ip.String()) {
				ips = append(ips, ip.String())
			}
		}
		if err == nil && len(ips) == 0 {
			err = errors.New("this network answers with a made-up address")
		}
		results <- result{ips, err}
	}()
	var last error
	for range asked {
		got := <-results
		if len(got.ips) > 0 {
			r.mu.Lock()
			r.seen[host] = answer{got.ips, time.Now().Add(30 * time.Minute)}
			r.mu.Unlock()
			return got.ips, nil
		}
		last = got.err
	}
	if ok {
		return known.ips, nil
	}
	return nil, fmt.Errorf("couldn't find the address of %s: %w", host, last)
}

// DialContext connects to the first address that answers, starting the next one shortly after.
func (r *Resolver) DialContext(ctx context.Context, _, address string) (net.Conn, error) {
	if r.through != nil {
		return r.through(ctx, address)
	}
	host, port, err := net.SplitHostPort(address)
	if err != nil {
		return nil, err
	}
	ips, err := r.Lookup(ctx, host)
	if err != nil {
		return nil, err
	}
	if len(ips) > 4 {
		ips = ips[:4]
	}
	c, cancel := context.WithCancel(ctx)
	defer cancel()
	type result struct {
		conn net.Conn
		err  error
	}
	results := make(chan result, len(ips))
	for i, ip := range ips {
		go func() {
			select {
			case <-time.After(time.Duration(i) * 250 * time.Millisecond):
			case <-c.Done():
				results <- result{nil, c.Err()}
				return
			}
			d := net.Dialer{Timeout: dialTimeout}
			conn, err := d.DialContext(c, "tcp", net.JoinHostPort(ip, port))
			results <- result{conn, err}
		}()
	}
	var last error
	for i := range ips {
		got := <-results
		if got.err != nil {
			last = got.err
			continue
		}
		// Any other that still connects is closed.
		go func() {
			for range len(ips) - i - 1 {
				if x := <-results; x.conn != nil {
					_ = x.conn.Close()
				}
			}
		}()
		return got.conn, nil
	}
	return nil, last
}
