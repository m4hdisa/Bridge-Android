package main

// VeePN's free locations, the ones its browser extension gives anyone without an account. A guest
// signs in with a random ID and gets a token; only locations the network itself marks as free are
// listed. How the API works was described by VPeeN (github.com/SirBNL/VPeeN, MIT).

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"time"
)

const veepnAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

// The API's names, as the extension ships them.
var veepnHosts = []string{"antpeak.com", "hibchr.com", "hisball.com", "bitphox.com", "freloop.com", "tronlit.com", "tronyza.com"}

const veepnTokenLife = 7 * 24 * time.Hour

type veepnGuest struct {
	Device  string
	Token   string
	TokenAt time.Time
}

type VeePN struct {
	http *http.Client
	// The name that answered last goes first.
	host  string
	guest veepnGuest
}

func newVeePN(r *Route) *VeePN {
	return &VeePN{http: &http.Client{Transport: &http.Transport{
		DialContext: r.DialContext, TLSHandshakeTimeout: 8 * time.Second, ResponseHeaderTimeout: 12 * time.Second, IdleConnTimeout: 30 * time.Second,
	}}}
}

func (v *VeePN) Load(raw json.RawMessage) { _ = json.Unmarshal(raw, &v.guest) }
func (v *VeePN) Save() any                { return v.guest }

func uuid4() string {
	b := randomBytes(16)
	b[6], b[8] = b[6]&0x0f|0x40, b[8]&0x3f|0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[:4], b[4:6], b[6:8], b[8:10], b[10:])
}

func (v *VeePN) Login(ctx context.Context) error {
	if v.guest.Token != "" && time.Since(v.guest.TokenAt) < veepnTokenLife {
		return nil
	}
	return v.launch(ctx)
}

func (v *VeePN) launch(ctx context.Context) error {
	if v.guest.Device == "" {
		v.guest.Device = uuid4()
	}
	var r struct {
		Access string `json:"access"`
	}
	err := v.ask(ctx, "POST", "/v3/launch/", map[string]any{
		"udid": v.guest.Device, "appVersion": "5.0.2", "platform": "chrome", "platformVersion": veepnAgent, "timeZone": "UTC", "deviceName": "Chrome 130",
	}, "", &r)
	if err != nil {
		return err
	}
	if r.Access == "" {
		return errors.New("the guest sign-in gave no token")
	}
	v.guest.Token, v.guest.TokenAt = r.Access, time.Now()
	return nil
}

// call is ask with the guest's token, renewed once when the API refuses it.
func (v *VeePN) call(ctx context.Context, method, path string, body, data any) error {
	err := v.ask(ctx, method, path, body, v.guest.Token, data)
	var refused *statusError
	if errors.As(err, &refused) && (refused.code == 401 || refused.code == 403) {
		if err := v.launch(ctx); err != nil {
			return err
		}
		return v.ask(ctx, method, path, body, v.guest.Token, data)
	}
	return err
}

type statusError struct {
	code int
	text string
}

func (e *statusError) Error() string { return e.text }

func (v *VeePN) ask(ctx context.Context, method, path string, body any, token string, data any) error {
	hosts := veepnHosts
	if v.host != "" {
		hosts = append([]string{v.host}, veepnHosts...)
	}
	var sent []byte
	if body != nil {
		sent, _ = json.Marshal(body)
	}
	var last error
	for _, host := range hosts {
		req, err := http.NewRequestWithContext(ctx, method, "https://"+host+path, bytes.NewReader(sent))
		if err != nil {
			return err
		}
		req.Header.Set("Accept", "application/json")
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("User-Agent", veepnAgent)
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		res, err := v.http.Do(req)
		if err != nil {
			if ctx.Err() != nil {
				return fmt.Errorf("%s didn't answer in time", host)
			}
			last = err
			continue
		}
		raw, err := io.ReadAll(io.LimitReader(res.Body, 4<<20))
		_ = res.Body.Close()
		if err != nil {
			last = err
			continue
		}
		if res.StatusCode != http.StatusOK {
			text := strings.Join(strings.Fields(string(raw)), " ")
			if len(text) > 160 {
				text = text[:160]
			}
			last = &statusError{res.StatusCode, fmt.Sprintf("%s%s: %s %s", host, path, res.Status, text)}
			// "No" or "too many requests" is an answer, not a name that doesn't work: the other names
			// aren't asked to get around it.
			if res.StatusCode < 500 {
				return last
			}
			continue
		}
		v.host = host
		return json.Unmarshal(raw, data)
	}
	return last
}

func (v *VeePN) Locations(ctx context.Context) ([]Location, error) {
	var r struct {
		Locations []struct {
			Type    int    `json:"proxyType"`
			Name    string `json:"name"`
			Region  string `json:"region"`
			Country string `json:"countryCode"`
		} `json:"locations"`
	}
	if err := v.call(ctx, "GET", "/v3/location/extension/", nil, &r); err != nil {
		return nil, err
	}
	var places []Location
	for _, l := range r.Locations {
		// 0 is free; the others are for paying customers.
		if l.Type == 0 && l.Region != "" {
			places = append(places, Location{Code: l.Region, Country: strings.ToUpper(l.Country), Name: l.Name})
		}
	}
	return places, nil
}

func (v *VeePN) Servers(ctx context.Context, region string) ([]Server, error) {
	var r []struct {
		User      string   `json:"username"`
		Password  string   `json:"password"`
		Port      int      `json:"port"`
		Addresses []string `json:"addresses"`
	}
	if err := v.call(ctx, "POST", "/v3/server/list/", map[string]any{"protocol": "https", "region": region, "type": 0}, &r); err != nil {
		return nil, err
	}
	var servers []Server
	for _, e := range r {
		for _, a := range e.Addresses {
			s := Server{Address: net.JoinHostPort(a, strconv.Itoa(e.Port)), Region: region, Verify: a, User: e.User, Password: e.Password}
			if net.ParseIP(a) == nil {
				s.SNI = a
			}
			servers = append(servers, s)
		}
	}
	return servers, nil
}
