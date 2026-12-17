package main

// VPN Gate: relay servers that volunteers run, in a project of the University of Tsukuba. It publishes
// its list as CSV "to make your own VPN Gate client app" (vpngate.net); the list holds about a hundred
// servers and changes every few minutes. A volunteer may log who connects, and for how long.

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/csv"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"time"
)

var gateLists = []string{"https://www.vpngate.net/api/iphone/", "https://download.vpngate.jp/api/iphone/"}

type VPNGate struct{ http *http.Client }

func apiClient(r *Route) *http.Client {
	return &http.Client{Transport: &http.Transport{
		DialContext: r.DialContext, TLSHandshakeTimeout: 8 * time.Second, ResponseHeaderTimeout: 15 * time.Second, IdleConnTimeout: 30 * time.Second,
	}}
}

func newVPNGate(r *Route) *VPNGate { return &VPNGate{http: apiClient(r)} }

// fetch reads a page of at most 8 MB.
func fetch(ctx context.Context, client *http.Client, url string) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, "GET", url, nil)
	if err != nil {
		return nil, err
	}
	res, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("%s: %s", url, res.Status)
	}
	return io.ReadAll(io.LimitReader(res.Body, 8<<20))
}

func (g *VPNGate) List(ctx context.Context) ([]VPNServer, error) {
	var last error
	for _, url := range gateLists {
		c, cancel := context.WithTimeout(ctx, 25*time.Second)
		raw, err := fetch(c, g.http, url)
		cancel()
		if err == nil {
			var found []VPNServer
			if found, err = parseGateList(string(raw)); err == nil {
				return found, nil
			}
		}
		last = err
	}
	return nil, last
}

func parseGateList(text string) ([]VPNServer, error) {
	at := strings.Index(text, "#HostName")
	if at < 0 {
		return nil, errors.New("that isn't VPN Gate's list")
	}
	r := csv.NewReader(strings.NewReader(text[at+1:]))
	r.FieldsPerRecord, r.LazyQuotes = -1, true
	head, err := r.Read()
	if err != nil {
		return nil, err
	}
	column := map[string]int{}
	for i, h := range head {
		column[h] = i
	}
	for _, need := range []string{"HostName", "Score", "CountryShort", "OpenVPN_ConfigData_Base64"} {
		if _, ok := column[need]; !ok {
			return nil, errors.New("VPN Gate's list has changed its form")
		}
	}
	var out []VPNServer
	for {
		f, err := r.Read()
		if err == io.EOF {
			break
		}
		if err != nil {
			return nil, err
		}
		if len(f) < len(head) {
			continue
		}
		raw, err := base64.StdEncoding.DecodeString(f[column["OpenVPN_ConfigData_Base64"]])
		if err != nil {
			continue
		}
		s, err := parseOVPN(string(raw))
		if err != nil {
			continue
		}
		s.Host, s.Country = f[column["HostName"]], strings.ToUpper(f[column["CountryShort"]])
		s.Score, _ = strconv.ParseInt(f[column["Score"]], 10, 64)
		// The name and password everyone uses there.
		s.User, s.Pass = "vpn", "vpn"
		// An exit in Iran opens nothing that is blocked.
		if s.Country != "IR" {
			out = append(out, s)
		}
	}
	if len(out) == 0 {
		return nil, errors.New("VPN Gate's list is empty")
	}
	return out, nil
}

// parseOVPN reads an OpenVPN settings file: only what this client uses. Nothing in it is run.
func parseOVPN(text string) (VPNServer, error) {
	var s VPNServer
	blocks := map[string]*string{"ca": &s.CA, "cert": &s.Cert, "key": &s.Key}
	inside := ""
	port := ""
	host := ""
	for _, line := range strings.Split(text, "\n") {
		line = strings.TrimSpace(line)
		if inside != "" {
			if line == "</"+inside+">" {
				inside = ""
			} else if to := blocks[inside]; to != nil {
				*to += line + "\n"
			}
			continue
		}
		if line == "" || line[0] == '#' || line[0] == ';' {
			continue
		}
		if line[0] == '<' && strings.HasSuffix(line, ">") {
			inside = strings.Trim(line, "<>")
			if inside == "tls-auth" || inside == "tls-crypt" || inside == "tls-crypt-v2" {
				return s, errors.New("it needs a static key")
			}
			continue
		}
		f := strings.Fields(line)
		if len(f) < 2 {
			continue
		}
		switch f[0] {
		case "proto":
			s.UDP = strings.HasPrefix(f[1], "udp")
		case "remote":
			host = f[1]
			if len(f) > 2 {
				port = f[2]
			}
		case "cipher":
			s.Cipher = f[1]
		case "auth":
			s.Auth = f[1]
		}
	}
	if n, err := strconv.Atoi(port); err != nil || n < 1 || n > 65535 || !onInternet(host) || s.CA == "" {
		return s, errors.New("it names no server")
	}
	s.Address = net.JoinHostPort(host, port)
	return s, nil
}

func (g *VPNGate) Config(s VPNServer) (VPNConfig, error) { return configOf(s) }

func configOf(s VPNServer) (VPNConfig, error) {
	c := VPNConfig{Cipher: s.Cipher, Auth: s.Auth, User: s.User, Password: s.Pass, CA: x509.NewCertPool()}
	if c.Cipher == "" {
		c.Cipher = "AES-128-CBC"
	}
	if c.Auth == "" {
		c.Auth = "SHA1"
	}
	if !c.CA.AppendCertsFromPEM([]byte(s.CA)) {
		return c, errors.New("its certificate authority can't be read")
	}
	if s.Cert != "" && s.Key != "" {
		pair, err := tls.X509KeyPair([]byte(s.Cert), []byte(s.Key))
		if err != nil {
			return c, err
		}
		c.Cert = &pair
	}
	return c, nil
}
