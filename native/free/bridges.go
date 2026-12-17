package main

// Tests Tor bridges with their real handshake. An open port says little: filtering lets it open and
// then cuts what comes after. lyrebird, the Tor Project's own transport program, is started as Tor
// starts it (pt-spec, a "managed" client), and only answers once the handshake with the bridge is done.

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"strings"
	"time"
)

const (
	bridgeTimeout = 9 * time.Second
	bridgesAtOnce = 64
	bridgesHard   = 25 * time.Second
	// Once enough bridges answered, how long the others still get.
	bridgesGrace = 700 * time.Millisecond
	// And once the first one did.
	bridgesSettle = 4 * time.Second
)

type bridgeLine struct {
	text      string
	transport string
	address   string
	args      string
}

// parseBridge reads a line as Tor writes them: obfs4 1.2.3.4:443 FINGERPRINT cert=... iat-mode=0
func parseBridge(line string) (bridgeLine, bool) {
	words := strings.Fields(strings.TrimPrefix(strings.TrimSpace(line), "Bridge "))
	if len(words) < 3 || (words[0] != "obfs4" && words[0] != "webtunnel") {
		return bridgeLine{}, false
	}
	a, err := netip.ParseAddrPort(words[1])
	// webtunnel's address is only a label (2001:db8::/32); its url says where it is.
	if err != nil || (words[0] == "obfs4" && !onInternet(a.Addr().String())) {
		return bridgeLine{}, false
	}
	var args []string
	for _, w := range words[2:] {
		if strings.Contains(w, "=") {
			args = append(args, strings.NewReplacer(`\`, `\\`, `;`, `\;`).Replace(w))
		}
	}
	if len(args) == 0 {
		return bridgeLine{}, false
	}
	return bridgeLine{text: strings.Join(words, " "), transport: words[0], address: a.String(), args: strings.Join(args, ";")}, true
}

func testBridges(ctx context.Context, lyrebird, file, state string, want int) error {
	raw, err := os.ReadFile(file)
	if err != nil {
		return err
	}
	var lines []bridgeLine
	seen := map[string]bool{}
	for _, l := range strings.Split(string(raw), "\n") {
		if b, ok := parseBridge(l); ok && !seen[b.text] {
			seen[b.text] = true
			lines = append(lines, b)
		}
	}
	if len(lines) == 0 {
		return errors.New("there is no bridge to test")
	}
	ctx, cancel := context.WithTimeout(ctx, bridgesHard)
	defer cancel()
	ports, stop, err := startTransports(ctx, lyrebird, state)
	if err != nil {
		return err
	}
	defer stop()

	type result struct {
		b  bridgeLine
		ms int64
		ok bool
	}
	results := make(chan result, len(lines))
	slots := make(chan struct{}, bridgesAtOnce)
	for _, b := range lines {
		go func() {
			select {
			case slots <- struct{}{}:
				defer func() { <-slots }()
			case <-ctx.Done():
				return
			}
			port := ports[b.transport]
			if port == "" {
				results <- result{b: b}
				return
			}
			c, cancel := context.WithTimeout(ctx, bridgeTimeout)
			defer cancel()
			began := time.Now()
			conn, err := socksDial(c, port, b.args, b.address)
			if conn != nil {
				_ = conn.Close()
			}
			results <- result{b, time.Since(began).Milliseconds(), err == nil}
		}()
	}
	var enough, settled <-chan time.Time
	tested, working := 0, 0
	for tested < len(lines) {
		select {
		case r := <-results:
			tested++
			if !r.ok {
				continue
			}
			working++
			// They come in the order they answered, so the fastest are first.
			emit(event{Type: "bridge", Text: r.b.text, Ms: r.ms})
			if settled == nil {
				settled = time.After(bridgesSettle)
			}
			if working == want {
				enough = time.After(bridgesGrace)
			}
			continue
		case <-enough:
		case <-settled:
		case <-ctx.Done():
		}
		break
	}
	logf("%d of %d Tor bridge(s) tested completed their handshake", working, tested)
	return nil
}

// startTransports runs lyrebird and returns the local SOCKS address of each transport.
func startTransports(ctx context.Context, lyrebird, state string) (map[string]string, func(), error) {
	if err := os.MkdirAll(state, 0o700); err != nil {
		return nil, nil, err
	}
	cmd := exec.Command(lyrebird)
	cmd.Env = append(os.Environ(),
		"TOR_PT_MANAGED_TRANSPORT_VER=1",
		"TOR_PT_STATE_LOCATION="+state,
		"TOR_PT_CLIENT_TRANSPORTS=obfs4,webtunnel",
		"TOR_PT_EXIT_ON_STDIN_CLOSE=1")
	hide(cmd)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, nil, err
	}
	if err := cmd.Start(); err != nil {
		return nil, nil, err
	}
	stop := func() {
		_ = stdin.Close()
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
	}
	ports := map[string]string{}
	done := make(chan error, 1)
	go func() {
		scan := bufio.NewScanner(stdout)
		for scan.Scan() {
			f := strings.Fields(scan.Text())
			switch {
			case len(f) == 4 && f[0] == "CMETHOD" && f[2] == "socks5":
				if _, _, err := net.SplitHostPort(f[3]); err == nil {
					ports[f[1]] = f[3]
				}
			case len(f) == 2 && f[0] == "CMETHODS" && f[1] == "DONE":
				done <- nil
				// Read on, so it never waits for a full pipe.
				for scan.Scan() {
				}
				return
			case len(f) > 0 && (f[0] == "ENV-ERROR" || f[0] == "VERSION-ERROR"):
				done <- fmt.Errorf("lyrebird: %s", scan.Text())
				return
			}
		}
		done <- errors.New("lyrebird ended")
	}()
	select {
	case err = <-done:
	case <-time.After(8 * time.Second):
		err = errors.New("lyrebird didn't start")
	case <-ctx.Done():
		err = ctx.Err()
	}
	if err != nil {
		stop()
		return nil, nil, err
	}
	return ports, stop, nil
}
