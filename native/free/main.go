// bridge-free.exe: free VPN networks behind one local SOCKS5 port, and a tester for Tor bridges.
//
//	bridge-free opera|veepn|onevpn|vpngate|riseup --bind 127.0.0.1:1080 --dir <state folder> [--region EU] [--api-proxy 127.0.0.1:9050] [--upstream 127.0.0.1:1080]
//	bridge-free opera|veepn|onevpn|vpngate|riseup --locations --dir <state folder>
//	bridge-free bridges --lyrebird <exe> --file <bridge lines> --dir <state folder> [--want 6]
//
// Opera and VeePN are plain HTTPS proxies: a TLS connection, then CONNECT with a user name and
// password that the network's own API hands to a guest. The program signs in as a guest, asks for
// the servers of one location or of all of them, tries every one with a real request, and keeps the
// ones that work, fastest first. They carry TCP only.
//
// VPN Gate and Riseup are OpenVPN servers (ovpn.go), with a network stack of their own on top
// (netstack.go), so Windows gets no adapter. They carry UDP too.
//
// It tells Bridge what happens in JSON lines on stdout (see event) and ends when stdin closes, so it
// never outlives Bridge. Not made, owned, sponsored or endorsed by Opera, VeePN,
// VPN Gate, Riseup or the Tor Project.
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"sync"
	"time"
)

// Location is a place a network has servers in.
type Location struct {
	Code    string `json:"code"`              // what --region takes
	Country string `json:"country,omitempty"` // ISO code, when it is one country
	Name    string `json:"name"`
}

// event is one line for Bridge.
type event struct {
	Type      string     `json:"type"` // log, locations, ready, error, bridge
	Text      string     `json:"text,omitempty"`
	Warn      bool       `json:"warn,omitempty"`
	Locations []Location `json:"locations,omitempty"`
	Region    string     `json:"region,omitempty"`
	Name      string     `json:"name,omitempty"`
	Ms        int64      `json:"ms,omitempty"`
	// SignIn is set on an error that came before any server was tried: the network's API didn't answer.
	SignIn bool `json:"signIn,omitempty"`
}

var out sync.Mutex

func emit(e event) {
	out.Lock()
	defer out.Unlock()
	_ = json.NewEncoder(os.Stdout).Encode(e)
}

func logf(format string, a ...any) { emit(event{Type: "log", Text: fmt.Sprintf(format, a...)}) }
func warnf(format string, a ...any) {
	emit(event{Type: "log", Warn: true, Text: fmt.Sprintf(format, a...)})
}

// Network is a service of HTTPS proxies; VPNNetwork (tunnels.go) is the other kind.
type Network interface {
	// Load and Save keep the guest identity between runs, so one computer stays one guest.
	Load(raw json.RawMessage)
	Save() any
	Login(ctx context.Context) error
	Locations(ctx context.Context) ([]Location, error)
	Servers(ctx context.Context, region string) ([]Server, error)
}

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: bridge-free opera|veepn|onevpn|vpngate|riseup|bridges --dir <folder> ...")
		os.Exit(2)
	}
	kind := os.Args[1]
	fs := flag.NewFlagSet(kind, flag.ExitOnError)
	bind := fs.String("bind", "127.0.0.1:0", "local SOCKS5 address")
	dir := fs.String("dir", ".", "folder for the guest identity and the last servers that worked")
	region := fs.String("region", "", "one location; empty tries all of them")
	list := fs.Bool("locations", false, "only list the locations")
	apiProxy := fs.String("api-proxy", "", "local SOCKS5 address to sign in through, when the API is blocked here")
	patient := fs.Bool("patient", false, "ask again for a while when the network has no server to give")
	upstream := fs.String("upstream", "", "local SOCKS5 address that everything goes out through (another tunnel)")
	lyrebird := fs.String("lyrebird", "", "lyrebird.exe, for testing Tor bridges and for the obfs4 way into Riseup")
	file := fs.String("file", "", "bridge lines to test, one per line")
	want := fs.Int("want", 6, "how many working bridges are enough")
	_ = fs.Parse(os.Args[2:])

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	go func() {
		_, _ = io.Copy(io.Discard, os.Stdin)
		stop()
	}()
	fail := func(err error, signIn bool) {
		if ctx.Err() == nil {
			emit(event{Type: "error", Text: err.Error(), SignIn: signIn})
		}
		os.Exit(1)
	}
	if err := os.MkdirAll(*dir, 0o700); err != nil {
		fail(err, false)
	}

	if kind == "bridges" {
		if err := testBridges(ctx, *lyrebird, *file, filepath.Join(*dir, "lyrebird"), *want); err != nil {
			fail(err, false)
		}
		return
	}

	route := &Route{resolver: newResolver()}
	if *upstream != "" {
		// The tunnel underneath finds the addresses itself, so this line never sees the names.
		route.resolver.through = func(ctx context.Context, address string) (net.Conn, error) {
			return socksDial(ctx, *upstream, "", address)
		}
	}
	if *apiProxy != "" {
		route.setVia(func(ctx context.Context, address string) (net.Conn, error) {
			return socksDial(ctx, *apiProxy, "", address)
		})
	}
	var network Network
	switch kind {
	case "opera":
		network = newOpera(route)
	case "veepn":
		network = newVeePN(route)
	case "onevpn":
		network = newOneVPN(route)
	case "vpngate", "riseup":
		runTunnels(ctx, kind, *region, *dir, *bind, *lyrebird, *list, *upstream != "", route, fail)
		return
	default:
		fmt.Fprintf(os.Stderr, "unknown network %q\n", kind)
		os.Exit(2)
	}
	pool := newPool(network, *region, filepath.Join(*dir, kind+".json"), route)
	pool.patient, pool.proxied = *patient, *apiProxy != ""

	if *list {
		c, cancel := context.WithTimeout(ctx, 40*time.Second)
		defer cancel()
		places, err := pool.locations(c)
		if err != nil {
			fail(err, true)
		}
		emit(event{Type: "locations", Locations: places})
		return
	}

	// The port is held from the start, so no other program can take it while Bridge connects.
	listener, err := net.Listen("tcp", *bind)
	if err != nil {
		fail(err, false)
	}
	if signIn, err := pool.start(ctx); err != nil {
		fail(err, signIn)
	}
	// From here on the API is asked through the network itself, where filtering doesn't see it.
	route.setVia(pool.Dial)
	go pool.keep(ctx)
	go func() {
		<-ctx.Done()
		_ = listener.Close()
	}()
	serve(ctx, listener, pool.Dial, nil)
}

// runTunnels is main for the networks of OpenVPN servers.
func runTunnels(ctx context.Context, kind, region, dir, bind, lyrebird string, list, relayed bool, route *Route, fail func(error, bool)) {
	var network VPNNetwork = newVPNGate(route)
	if kind == "riseup" {
		network = newRiseup(route)
	}
	t := newTunnels(network, region, filepath.Join(dir, kind+".json"), route)
	t.relayed = relayed
	if list {
		c, cancel := context.WithTimeout(ctx, 60*time.Second)
		defer cancel()
		places, err := t.locations(c)
		if err != nil {
			fail(err, true)
		}
		emit(event{Type: "locations", Locations: places})
		return
	}
	listener, err := net.Listen("tcp", bind)
	if err != nil {
		fail(err, false)
	}
	if kind == "riseup" && lyrebird != "" && !relayed {
		ports, stop, err := startTransports(ctx, lyrebird, filepath.Join(dir, "lyrebird"))
		if err != nil {
			warnf("obfs4 can't be used (%v)", err)
		} else {
			defer stop()
			t.obfs4 = ports["obfs4"]
		}
	}
	if signIn, err := t.start(ctx); err != nil {
		fail(err, signIn)
	}
	route.setVia(t.Dial)
	go t.keep(ctx)
	go func() {
		<-ctx.Done()
		_ = listener.Close()
	}()
	serve(ctx, listener, t.Dial, t)
	t.close()
}
