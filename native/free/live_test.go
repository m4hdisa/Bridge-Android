package main

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"sync"
	"testing"
	"time"
)

// TestLive opens every server of a network for real: BRIDGE_LIVE=vpngate go test -run TestLive -v
func TestLive(t *testing.T) {
	kind := os.Getenv("BRIDGE_LIVE")
	if kind == "" {
		t.Skip("set BRIDGE_LIVE to vpngate or riseup")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Minute)
	defer cancel()
	route := &Route{resolver: newResolver()}
	var network VPNNetwork = newVPNGate(route)
	if kind == "riseup" {
		network = newRiseup(route)
	}
	p := newTunnels(network, "", filepath.Join(t.TempDir(), "x.json"), route)
	if l := os.Getenv("BRIDGE_LYREBIRD"); l != "" {
		ports, stop, err := startTransports(ctx, l, t.TempDir())
		if err != nil {
			t.Fatal(err)
		}
		defer stop()
		p.obfs4 = ports["obfs4"]
	}
	if err := p.list(ctx); err != nil {
		t.Fatal(err)
	}
	var mu sync.Mutex
	var lines []string
	failed := map[string]int{}
	worked := 0
	slots := make(chan struct{}, 10)
	var wait sync.WaitGroup
	for _, s := range p.candidates() {
		wait.Add(1)
		go func() {
			defer wait.Done()
			slots <- struct{}{}
			defer func() { <-slots }()
			began := time.Now()
			r, err := p.open(ctx, s)
			if err != nil {
				mu.Lock()
				failed[err.Error()]++
				mu.Unlock()
				return
			}
			defer r.Close()
			ready := time.Since(began)
			client := http.Client{Timeout: 12 * time.Second, Transport: &http.Transport{DialContext: r.DialAny}}
			began = time.Now()
			var got int64
			if res, err := client.Get("https://speed.cloudflare.com/__down?bytes=8000000"); err == nil {
				got, _ = io.Copy(io.Discard, res.Body)
				_ = res.Body.Close()
			}
			mu.Lock()
			worked++
			lines = append(lines, fmt.Sprintf("%7.1f Mbps %5d ms  ready %4.1f s  %s %-5s score %d %s", float64(got)*8/1e6/time.Since(began).Seconds(), r.server.ms, ready.Seconds(), s.Country, transportOf(s), s.Score, s.Host))
			mu.Unlock()
		}()
	}
	wait.Wait()
	sort.Sort(sort.Reverse(sort.StringSlice(lines)))
	for _, l := range lines {
		t.Log(l)
	}
	for e, n := range failed {
		t.Logf("%d failed: %s", n, e)
	}
	t.Logf("%d worked", worked)
}
