package main

import (
	"bufio"
	"context"
	"errors"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestOrderLeavesFullServers(t *testing.T) {
	p := newPool(nil, "", filepath.Join(t.TempDir(), "x.json"), nil)
	p.servers = []Server{{Address: "a", Region: "EU"}, {Address: "b", Region: "AM"}, {Address: "c", Region: "EU"}}
	names := func() (s string) {
		for _, x := range p.order() {
			s += x.Address
		}
		return
	}
	if got := names(); got != "acb" {
		t.Fatalf("the same location goes first: %s", got)
	}
	p.open["a"] = maxOpen
	if got := names(); got != "cba" {
		t.Fatalf("a server with many connections goes last: %s", got)
	}
	p.open["a"] = 0
	p.full["c"] = time.Now().Add(time.Minute)
	if got := names(); got != "abc" {
		t.Fatalf("a server that said it is full goes last: %s", got)
	}
}

func TestConnectTellsAnswersApart(t *testing.T) {
	for status, want := range map[string]any{
		"509 Bandwidth Limit Exceeded": new(*busy),
		"503 Service Unavailable":      new(*busy),
		"502 Bad Gateway":              new(*hiccup),
		"403 Forbidden":                new(*refusal),
	} {
		here, there := net.Pipe()
		go func() {
			_, _ = http.ReadRequest(bufio.NewReader(there))
			_, _ = there.Write([]byte("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\n\r\n"))
		}()
		if _, err := connect(here, Server{}, "example.com:443"); !errors.As(err, want) {
			t.Errorf("%s: %T", status, err)
		}
	}
}

// TestManyConnections needs the internet: OPERA_DIR=<folder> go test -run ManyConnections -v
func TestManyConnections(t *testing.T) {
	dir := os.Getenv("OPERA_DIR")
	if dir == "" {
		t.Skip("OPERA_DIR is not set")
	}
	route := &Route{resolver: newResolver()}
	p := newPool(newOpera(route), "", filepath.Join(dir, "opera.json"), route)
	ctx := context.Background()
	if _, err := p.start(ctx); err != nil {
		t.Fatal(err)
	}
	time.Sleep(3 * time.Second)
	var held []net.Conn
	for range 18 {
		ch := make(chan net.Conn, 10)
		for range 10 {
			go func() {
				c, err := p.Dial(ctx, "www.gstatic.com:443")
				if err != nil {
					t.Error(err)
				}
				ch <- c
			}()
		}
		for range 10 {
			if c := <-ch; c != nil {
				held = append(held, c)
			}
		}
	}
	p.mu.Lock()
	t.Log(len(held), "open:", p.open)
	p.mu.Unlock()
	for _, c := range held {
		_ = c.Close()
		_ = c.Close()
	}
	for a, n := range p.open {
		if n != 0 {
			t.Errorf("%s still counts %d", a, n)
		}
	}
}
