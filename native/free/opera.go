package main

// Opera's free VPN, the one built into the Opera browser. It is run by SurfEasy (sec-tunnel.com):
// an anonymous subscriber with one device, a list of regions, and HTTPS proxies in each. The steps
// and constants follow opera-proxy (github.com/Snawoot/opera-proxy and its fork
// github.com/Alexey71/opera-proxy, MIT).

import (
	"context"
	"crypto/md5"
	"crypto/rand"
	"crypto/sha1"
	"crypto/tls"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/cookiejar"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const (
	operaAPI    = "https://api2.sec-tunnel.com/v4/"
	operaSuffix = "0.sec-tunnel.com"
	// The same for every Opera browser, not a person's.
	operaClient = "se0316"
	operaKey    = "SILrMEPBmJuhomxWkfm3JalqHX2Eheg1YhlEZiMh8II"
	operaAgent  = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36 OPR/114.0.0.0"
)

type operaGuest struct {
	Email, Password, Hash    string
	DeviceID, DevicePassword string
}

type Opera struct {
	http  *http.Client
	guest operaGuest
}

func newOpera(r *Route) *Opera {
	jar, _ := cookiejar.New(nil)
	return &Opera{http: &http.Client{
		Jar: jar,
		Transport: &http.Transport{
			// Without a server name in the ClientHello, as opera-proxy does: the name is what filtering
			// looks for. The API then answers with a certificate that doesn't verify, so this connection
			// isn't checked. It carries only a guest's identity, and the proxies it names are checked for
			// themselves before anything goes through them (see Pool.open).
			DialTLSContext: func(ctx context.Context, network, address string) (net.Conn, error) {
				raw, err := r.DialContext(ctx, network, address)
				if err != nil {
					return nil, err
				}
				c, cancel := context.WithTimeout(ctx, 12*time.Second)
				defer cancel()
				conn := tls.Client(raw, &tls.Config{InsecureSkipVerify: true})
				if err := conn.HandshakeContext(c); err != nil {
					_ = raw.Close()
					return nil, err
				}
				return conn, nil
			},
			ResponseHeaderTimeout: 12 * time.Second,
			IdleConnTimeout:       30 * time.Second,
		},
	}}
}

func (o *Opera) Load(raw json.RawMessage) { _ = json.Unmarshal(raw, &o.guest) }
func (o *Opera) Save() any                { return o.guest }

func sha1Hex(s string) string {
	h := sha1.Sum([]byte(s))
	return strings.ToUpper(hex.EncodeToString(h[:]))
}

func randomBytes(n int) []byte {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return b
}

func (o *Opera) Login(ctx context.Context) error {
	if o.guest.DeviceID != "" {
		err := o.call(ctx, "subscriber_login", map[string]string{"login": o.guest.Email, "password": o.guest.Password, "client_type": operaClient}, nil)
		if err == nil {
			err = o.renewPassword(ctx)
		}
		if err == nil {
			return nil
		}
		var refused *apiError
		if !errors.As(err, &refused) {
			return err
		}
		logf("the saved guest is no longer accepted (%v), so a new one is made", err)
	}
	g := operaGuest{Hash: o.guest.Hash}
	g.Email = fmt.Sprintf("%s@%s.best.vpn", base64.StdEncoding.EncodeToString(randomBytes(32)), operaClient)
	g.Password = sha1Hex(g.Email)
	if g.Hash == "" {
		g.Hash = strings.ToUpper(hex.EncodeToString(randomBytes(20)))
	}
	if err := o.call(ctx, "register_subscriber", map[string]string{"email": g.Email, "password": g.Password}, nil); err != nil {
		return err
	}
	var device struct {
		ID       string `json:"device_id"`
		Password string `json:"device_password"`
	}
	if err := o.call(ctx, "register_device", map[string]string{"client_type": operaClient, "device_hash": g.Hash, "device_name": "Opera-Browser-Client"}, &device); err != nil {
		return err
	}
	g.DeviceID, g.DevicePassword = device.ID, device.Password
	o.guest = g
	return nil
}

func (o *Opera) renewPassword(ctx context.Context) error {
	var r struct {
		Password string `json:"device_password"`
	}
	if err := o.call(ctx, "device_generate_password", map[string]string{"device_id": o.guest.DeviceID}, &r); err != nil {
		return err
	}
	o.guest.DevicePassword = r.Password
	return nil
}

// Opera's regions are continents.
var operaNames = map[string]string{"EU": "Europe", "AM": "Americas", "AS": "Asia"}

func (o *Opera) Locations(ctx context.Context) ([]Location, error) {
	var r struct {
		Geos []struct {
			Country string `json:"country"`
			Code    string `json:"country_code"`
		} `json:"geos"`
	}
	if err := o.call(ctx, "geo_list", map[string]string{"device_id": sha1Hex(o.guest.DeviceID)}, &r); err != nil {
		return nil, err
	}
	places := make([]Location, 0, len(operaNames))
	listed := map[string]bool{}
	for _, g := range r.Geos {
		name := operaNames[g.Code]
		if name == "" {
			name = g.Country
		}
		listed[g.Code] = true
		places = append(places, Location{Code: g.Code, Name: name})
	}
	// A region leaves the list for the moments it has no free server for new guests, sometimes all of
	// them at once, and is back seconds or minutes later (measured). It is still a region.
	for _, code := range []string{"AM", "AS", "EU"} {
		if !listed[code] {
			places = append(places, Location{Code: code, Name: operaNames[code]})
		}
	}
	return places, nil
}

// Renew gives a server this guest's present sign-in. Opera's servers take any guest, also the ones its
// list doesn't name now.
func (o *Opera) Renew(s Server) Server {
	s.User, s.Password = sha1Hex(o.guest.DeviceID), o.guest.DevicePassword
	return s
}

func (o *Opera) Servers(ctx context.Context, region string) ([]Server, error) {
	serial := sha1Hex(o.guest.DeviceID)
	var r struct {
		IPs []struct {
			Geo struct {
				Code string `json:"country_code"`
			} `json:"geo"`
			IP    string `json:"ip"`
			Ports []int  `json:"ports"`
		} `json:"ips"`
	}
	// The quotes are part of the format.
	if err := o.call(ctx, "discover", map[string]string{"serial_no": serial, "requested_geo": `"` + region + `"`}, &r); err != nil {
		return nil, err
	}
	var servers []Server
	for _, e := range r.IPs {
		port := 443
		if len(e.Ports) > 0 {
			port = e.Ports[0]
		}
		servers = append(servers, Server{
			Address: net.JoinHostPort(e.IP, strconv.Itoa(port)), Region: region,
			Verify: strings.ToLower(region) + operaSuffix, User: serial, Password: o.guest.DevicePassword,
		})
	}
	return servers, nil
}

// apiError is the API saying no, rather than not answering.
type apiError struct{ text string }

func (e *apiError) Error() string { return e.text }

func (o *Opera) call(ctx context.Context, method string, params map[string]string, data any) error {
	form := url.Values{}
	for k, v := range params {
		form.Set(k, v)
	}
	body := form.Encode()
	auth := ""
	for try := 0; ; try++ {
		req, err := http.NewRequestWithContext(ctx, "POST", operaAPI+method, strings.NewReader(body))
		if err != nil {
			return err
		}
		req.Header["SE-Client-Version"] = []string{"Stable 114.0.5282.21"}
		req.Header["SE-Operating-System"] = []string{"Windows"}
		req.Header.Set("User-Agent", operaAgent)
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		req.Header.Set("Accept", "application/json")
		if auth != "" {
			req.Header.Set("Authorization", auth)
		}
		res, err := o.http.Do(req)
		if err != nil {
			return err
		}
		raw, err := io.ReadAll(io.LimitReader(res.Body, 1<<20))
		_ = res.Body.Close()
		if err != nil {
			return err
		}
		if res.StatusCode == http.StatusUnauthorized && try == 0 {
			if auth, err = digest(res.Header.Get("WWW-Authenticate"), "POST", req.URL.RequestURI()); err != nil {
				return err
			}
			continue
		}
		if res.StatusCode != http.StatusOK {
			return fmt.Errorf("%s: %s", method, res.Status)
		}
		var answer struct {
			Data   json.RawMessage   `json:"data"`
			Status map[string]string `json:"return_code"`
		}
		if err := json.Unmarshal(raw, &answer); err != nil {
			return fmt.Errorf("%s: %w", method, err)
		}
		for code, text := range answer.Status {
			if code != "0" {
				return &apiError{fmt.Sprintf("%s: %s (%s)", method, text, code)}
			}
		}
		if data == nil {
			return nil
		}
		return json.Unmarshal(answer.Data, data)
	}
}

var digestField = regexp.MustCompile(`(\w+)=(?:"([^"]*)"|([^,\s]+))`)

// digest answers an HTTP Digest challenge (RFC 2617: MD5, with qop=auth or without).
func digest(challenge, method, uri string) (string, error) {
	if !strings.HasPrefix(strings.ToLower(challenge), "digest ") {
		return "", fmt.Errorf("the API asks for an unknown sign-in: %q", challenge)
	}
	f := map[string]string{}
	for _, m := range digestField.FindAllStringSubmatch(challenge, -1) {
		f[strings.ToLower(m[1])] = m[2] + m[3]
	}
	h := func(s string) string { return fmt.Sprintf("%x", md5.Sum([]byte(s))) }
	ha1, ha2 := h(operaClient+":"+f["realm"]+":"+operaKey), h(method+":"+uri)
	head := fmt.Sprintf(`Digest username="%s", realm="%s", nonce="%s", uri="%s"`, operaClient, f["realm"], f["nonce"], uri)
	if strings.Contains(f["qop"], "auth") {
		cnonce := hex.EncodeToString(randomBytes(8))
		head += fmt.Sprintf(`, qop=auth, nc=00000001, cnonce="%s", response="%s"`, cnonce, h(strings.Join([]string{ha1, f["nonce"], "00000001", cnonce, "auth", ha2}, ":")))
	} else {
		head += fmt.Sprintf(`, response="%s"`, h(ha1+":"+f["nonce"]+":"+ha2))
	}
	if f["opaque"] != "" {
		head += fmt.Sprintf(`, opaque="%s"`, f["opaque"])
	}
	return head, nil
}
