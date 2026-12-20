// Bridge's one addition inside radiance, for running Lantern inside one of Bridge's relays. The
// build (scripts/fetch-core.mjs in the Windows app, .github/get-lantern.sh in the Android app)
// copies this file into radiance's vpn package and adds two calls to it:
//
//   - bridgeUpstream(&opts) at the end of buildOptions, after jsonRoundTrip, and
//   - list = bridgeUpstreamList(list) at the start of the tunnel's loadOutboundsLocked and
//     updateNonSelectableOutboundsLocked, so servers added later (a fresh config) dial the same way.
//
// With BRIDGE_UPSTREAM_SOCKS set to host:port (bridge-lantern's --through), every Lantern server
// that dials directly is given the detour "bridge-upstream", a SOCKS5 outbound to that address.
// Without it, both calls return at once and nothing changes.
//
// Test 0.9.13 set the detour on the options radiance's server manager still held (they share
// pointers with buildOptions' input), so the manager saved its servers pointing at
// bridge-upstream and Lantern broke even without a relay. Here the detour is only ever set on
// copies: buildOptions' output is fresh from jsonRoundTrip, and bridgeUpstreamList copies each
// server before touching it. bridge-lantern also gives a relayed run its own data folder.

package vpn

import (
	"context"
	"log/slog"
	"net"
	"os"
	"strconv"

	box "github.com/getlantern/lantern-box"
	C "github.com/sagernet/sing-box/constant"
	O "github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json"

	"github.com/getlantern/radiance/servers"
)

const bridgeUpstreamTag = "bridge-upstream"

func bridgeUpstreamAddr() (string, uint16, bool) {
	addr := os.Getenv("BRIDGE_UPSTREAM_SOCKS")
	if addr == "" {
		return "", 0, false
	}
	host, portText, err := net.SplitHostPort(addr)
	port, _ := strconv.Atoi(portText)
	if err != nil || host == "" || port <= 0 || port > 65535 {
		slog.Error("bridge: bad BRIDGE_UPSTREAM_SOCKS, ignored", "value", addr)
		return "", 0, false
	}
	return host, uint16(port), true
}

// bridgeSkips are the outbound types that dial nothing themselves.
func bridgeSkips(kind string) bool {
	switch kind {
	case C.TypeDirect, C.TypeBlock, C.TypeDNS, C.TypeSelector, C.TypeURLTest:
		return true
	}
	return false
}

// bridgeDetour points options that dial directly at bridge-upstream. It reports whether the
// options could dial at all; ones that already dial through another outbound are left alone,
// since that one in turn comes here.
func bridgeDetour(o any) bool {
	w, ok := o.(O.DialerOptionsWrapper)
	if !ok {
		return false
	}
	d := w.TakeDialerOptions()
	if d.Detour == "" {
		d.Detour = bridgeUpstreamTag
		w.ReplaceDialerOptions(d)
	}
	return true
}

// bridgeUpstream changes the options buildOptions returns. They must be fresh from jsonRoundTrip,
// never the options the server manager keeps.
func bridgeUpstream(opts *O.Options) {
	host, port, ok := bridgeUpstreamAddr()
	if !ok {
		return
	}
	routed, left := 0, 0
	for i := range opts.Outbounds {
		if opts.Outbounds[i].Tag == bridgeUpstreamTag || bridgeSkips(opts.Outbounds[i].Type) {
			continue
		}
		if bridgeDetour(opts.Outbounds[i].Options) {
			routed++
		} else {
			left++
		}
	}
	for i := range opts.Endpoints {
		if bridgeDetour(opts.Endpoints[i].Options) {
			routed++
		} else {
			left++
		}
	}
	opts.Outbounds = append(opts.Outbounds, O.Outbound{
		Type: C.TypeSOCKS,
		Tag:  bridgeUpstreamTag,
		Options: &O.SOCKSOutboundOptions{
			ServerOptions: O.ServerOptions{Server: host, ServerPort: port},
			Version:       "5",
		},
	})
	slog.Info("bridge: Lantern's servers dial through Bridge's relay", "upstream", net.JoinHostPort(host, strconv.Itoa(int(port))), "servers", routed, "left_direct", left)
}

// bridgeUpstreamList returns a copy of list whose servers dial through bridge-upstream. The
// servers in list itself, which the server manager keeps and saves, are never changed. A server
// that can't be copied is left out rather than let dial directly.
func bridgeUpstreamList(list servers.ServerList) servers.ServerList {
	if _, _, ok := bridgeUpstreamAddr(); !ok {
		return list
	}
	ctx := box.Context(context.Background())
	out := list
	out.Servers = make([]*servers.Server, 0, len(list.Servers))
	for _, s := range list.Servers {
		if s == nil {
			continue
		}
		c := *s
		switch o := s.Options.(type) {
		case O.Outbound:
			cp, err := bridgeCopy(ctx, o)
			if err != nil {
				slog.Warn("bridge: left out a server that could not be copied", "tag", s.Tag, "error", err)
				continue
			}
			if !bridgeSkips(cp.Type) {
				bridgeDetour(cp.Options)
			}
			c.Options = cp
		case O.Endpoint:
			cp, err := bridgeCopy(ctx, o)
			if err != nil {
				slog.Warn("bridge: left out a server that could not be copied", "tag", s.Tag, "error", err)
				continue
			}
			bridgeDetour(cp.Options)
			c.Options = cp
		}
		if len(s.Detours) > 0 {
			c.Detours = make([]O.Outbound, 0, len(s.Detours))
			copied := true
			for _, d := range s.Detours {
				cp, err := bridgeCopy(ctx, d)
				if err != nil {
					copied = false
					break
				}
				if !bridgeSkips(cp.Type) {
					bridgeDetour(cp.Options)
				}
				c.Detours = append(c.Detours, cp)
			}
			if !copied {
				slog.Warn("bridge: left out a server whose detours could not be copied", "tag", s.Tag)
				continue
			}
		}
		out.Servers = append(out.Servers, &c)
	}
	return out
}

// bridgeCopy makes a deep copy through sing-box's JSON, as jsonRoundTrip does.
func bridgeCopy[T any](ctx context.Context, v T) (T, error) {
	buf, err := json.MarshalContext(ctx, &v)
	if err != nil {
		var zero T
		return zero, err
	}
	return json.UnmarshalExtendedContext[T](ctx, buf)
}
