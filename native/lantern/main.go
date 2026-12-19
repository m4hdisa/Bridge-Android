// bridge-lantern runs Lantern's own client core (github.com/getlantern/radiance, GPL-3.0) as a
// local SOCKS/HTTP proxy for Bridge. It is built inside a radiance checkout with the novpn tag
// (see scripts/fetch-core.mjs), so radiance opens no TUN device and changes nothing on the
// computer: its only entry point is the local proxy.
//
// Usage:
//
//	bridge-lantern --port 18090 --data <dir> [--country DE]
//	bridge-lantern --list --data <dir>
//
// Prints "BRIDGE-LANTERN PLACES <json>" once Lantern's servers are known (the countries on offer),
// then "BRIDGE-LANTERN READY <port>" once the tunnel is up. --list stops after the places. Without
// --country, or when no server of Lantern's is in that country, Lantern picks the server itself.
// Stops when stdin closes (Bridge quitting) or on Ctrl+C.
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"time"

	"github.com/getlantern/radiance/backend"
	"github.com/getlantern/radiance/common/deviceid"
	"github.com/getlantern/radiance/common/env"
	"github.com/getlantern/radiance/servers"
)

type place struct {
	Code    string `json:"code"`
	Country string `json:"country,omitempty"`
	Name    string `json:"name"`
}

// lanternServers waits for Lantern's own servers, from its last saved list or a fresh one.
func lanternServers(ctx context.Context, be *backend.LocalBackend) []*servers.Server {
	for {
		var own []*servers.Server
		for _, s := range be.AllServers() {
			if s.IsLantern && s.Location.CountryCode != "" {
				own = append(own, s)
			}
		}
		if len(own) > 0 {
			return own
		}
		select {
		case <-ctx.Done():
			return nil
		case <-time.After(500 * time.Millisecond):
		}
	}
}

func places(list []*servers.Server) []place {
	seen := map[string]bool{}
	var out []place
	for _, s := range list {
		code := strings.ToUpper(s.Location.CountryCode)
		if seen[code] {
			continue
		}
		seen[code] = true
		name := s.Location.Country
		if s.Location.City != "" {
			name = s.Location.City
		}
		out = append(out, place{Code: code, Country: code, Name: name})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Code < out[j].Code })
	return out
}

func main() {
	port := flag.Int("port", 18090, "local SOCKS/HTTP port")
	data := flag.String("data", "", "data folder (Lantern's settings and its device id)")
	country := flag.String("country", "", "two-letter country to leave from; empty lets Lantern pick")
	list := flag.Bool("list", false, "print the countries on offer and stop")
	iface := flag.String("iface", "", "Android: the phone's real network interface (sing-box may not look it up itself)")
	ifaceIndex := flag.Int("iface-index", 0, "Android: that interface's index")
	ifaceType := flag.String("iface-type", "wifi", "Android: wifi, cellular or ethernet")
	connectFor := flag.Duration("timeout", 3*time.Minute, "how long to wait for a first connection")
	flag.Parse()
	if *data == "" {
		fmt.Fprintln(os.Stderr, "--data is required")
		os.Exit(2)
	}
	logs := filepath.Join(*data, "logs")
	_ = os.MkdirAll(logs, 0o755)

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	// Bridge keeps stdin open; when Bridge goes, so does this.
	go func() {
		_, _ = io.Copy(io.Discard, os.Stdin)
		stop()
	}()

	// On a computer radiance keeps a device id of its own in the data folder. On Android it expects the
	// app to give one, and without it Lantern refuses every request ("request missing Device ID"), so
	// Bridge gives the same kind: one random id, made once and kept in the data folder.
	id := ""
	if runtime.GOOS == "android" {
		id = deviceid.Get(*data)
	}
	be, err := backend.NewLocalBackend(ctx, backend.Options{
		DeviceID:          id,
		PlatformInterface: newPlatform(*iface, *ifaceIndex, *ifaceType),
		DataDir:  *data,
		LogDir:   logs,
		LogLevel: "info",
		Locale:   "en-US",
		EnvOverrides: map[string]string{
			string(env.SocksAddress): fmt.Sprintf("127.0.0.1:%d", *port),
		},
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "lantern could not start:", err)
		os.Exit(1)
	}
	defer be.Close()
	be.Start()

	cctx, cancel := context.WithTimeout(ctx, *connectFor)
	defer cancel()
	own := lanternServers(cctx, be)
	if found, err := json.Marshal(places(own)); err == nil && len(own) > 0 {
		fmt.Printf("BRIDGE-LANTERN PLACES %s\n", found)
	}
	if *list {
		if len(own) == 0 {
			fmt.Fprintln(os.Stderr, "lantern could not get its servers")
			os.Exit(1)
		}
		return
	}

	tag := ""
	if want := strings.ToUpper(*country); want != "" {
		for _, s := range own {
			if strings.ToUpper(s.Location.CountryCode) == want {
				tag = s.Tag
				break
			}
		}
		if tag == "" {
			fmt.Fprintf(os.Stderr, "lantern has no server in %s now; letting it pick\n", want)
		}
	}
	err = be.ConnectVPN(cctx, tag)
	cancel()
	if err != nil {
		slog.Error("connect failed", "error", err)
		fmt.Fprintln(os.Stderr, "lantern could not connect:", err)
		os.Exit(1)
	}
	fmt.Printf("BRIDGE-LANTERN READY %d\n", *port)
	// Lantern may give a free device a monthly allowance; Bridge shows it when there is one.
	go func() {
		qctx, done := context.WithTimeout(ctx, 30*time.Second)
		defer done()
		if info, err := be.DataCapInfo(qctx); err == nil {
			if b, err := json.Marshal(info); err == nil {
				fmt.Printf("BRIDGE-LANTERN CAP %s\n", b)
			}
		} else {
			slog.Warn("data cap unknown", "error", err)
		}
	}()
	<-ctx.Done()
	_ = be.DisconnectVPN()
}
