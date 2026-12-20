package main

// 1VPN's free locations, the ones its open-source browser extension (github.com/1vpn/browser-extension,
// GPL-3.0) gives anyone without an account: HTTPS proxies on port 443, signed in with the free user
// name and password that the extension itself carries in its source (src/utils/constants.js).

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math/rand"
	"net"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// The extension's own API and the backup names it falls back to when the first is blocked.
var onevpnHosts = []string{"1vpn.org", "cloudfactcdn.com", "cloudlogcdn.com", "1vpn.co", "onevpn.com"}

const (
	onevpnUser     = "a2epfq5ugq0u"
	onevpnPassword = "ptkx3fqg6v7n"
)

type onevpnPlace struct {
	City        string `json:"city"`
	Country     string `json:"country"`
	CountryCode string `json:"countryCode"`
	Premium     bool   `json:"isPremium"`
	Hosts       []struct {
		Hostname string `json:"hostname"`
		Port     int    `json:"port"`
	} `json:"hosts"`
}

type OneVPN struct {
	http   *http.Client
	places map[string]onevpnPlace
}

func newOneVPN(r *Route) *OneVPN {
	return &OneVPN{http: &http.Client{Timeout: 20 * time.Second, Transport: &http.Transport{
		DialContext: r.DialContext, TLSHandshakeTimeout: 8 * time.Second, ResponseHeaderTimeout: 12 * time.Second, IdleConnTimeout: 30 * time.Second,
	}}}
}

// No guest identity: the free user is the same for everyone.
func (o *OneVPN) Load(json.RawMessage)          {}
func (o *OneVPN) Save() any                     { return struct{}{} }
func (o *OneVPN) Login(ctx context.Context) error { return nil }

func (o *OneVPN) list(ctx context.Context) (map[string]onevpnPlace, error) {
	if o.places != nil {
		return o.places, nil
	}
	last := errors.New("1VPN's server list didn't answer")
	for _, host := range onevpnHosts {
		req, err := http.NewRequestWithContext(ctx, "GET", "https://"+host+"/api/get_proxy_servers/", nil)
		if err != nil {
			return nil, err
		}
		res, err := o.http.Do(req)
		if err != nil {
			last = fmt.Errorf("1VPN's server list (%s): %w", host, err)
			continue
		}
		var places map[string]onevpnPlace
		err = json.NewDecoder(res.Body).Decode(&places)
		res.Body.Close()
		if res.StatusCode != http.StatusOK || err != nil || len(places) == 0 {
			last = fmt.Errorf("1VPN's server list (%s): HTTP %d", host, res.StatusCode)
			continue
		}
		o.places = places
		return places, nil
	}
	return nil, last
}

func (o *OneVPN) Locations(ctx context.Context) ([]Location, error) {
	places, err := o.list(ctx)
	if err != nil {
		return nil, err
	}
	var out []Location
	for code, p := range places {
		if !p.Premium && len(p.Hosts) > 0 {
			out = append(out, Location{Code: code, Country: strings.ToUpper(p.CountryCode), Name: p.City + ", " + p.Country})
		}
	}
	return out, nil
}

// The countries near Iran that "Fastest" tries; a place the user picks by name always works.
var onevpnNear = map[string]bool{"DE": true, "NL": true, "TR": true, "AE": true, "FR": true, "GB": true, "AT": true, "CH": true, "SE": true, "FI": true, "PL": true, "RO": true, "BG": true, "AM": true, "GE": true, "IT": true, "ES": true, "CZ": true, "HU": true}

func (o *OneVPN) Near(l Location) bool { return onevpnNear[strings.ToUpper(l.Country)] }

func (o *OneVPN) Servers(ctx context.Context, region string) ([]Server, error) {
	places, err := o.list(ctx)
	if err != nil {
		return nil, err
	}
	var servers []Server
	for code, p := range places {
		if p.Premium || (region != "" && code != region) {
			continue
		}
		// Each location has a couple of dozen names for a few servers; a handful of them is enough.
		hosts := append(p.Hosts[:0:0], p.Hosts...)
		rand.Shuffle(len(hosts), func(i, j int) { hosts[i], hosts[j] = hosts[j], hosts[i] })
		if len(hosts) > 6 {
			hosts = hosts[:6]
		}
		for _, h := range hosts {
			port := h.Port
			if port == 0 {
				port = 443
			}
			servers = append(servers, Server{Address: net.JoinHostPort(h.Hostname, strconv.Itoa(port)), Region: code, SNI: h.Hostname, Verify: h.Hostname, User: onevpnUser, Password: onevpnPassword})
		}
	}
	if len(servers) == 0 {
		return nil, fmt.Errorf("1VPN has no free server in %s now", region)
	}
	return servers, nil
}
