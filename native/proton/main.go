// Bridge's own client for Proton VPN: the user signs in with their own Proton account (the free
// plan is enough), and Bridge connects to Proton's WireGuard servers in its own network stack and
// offers them as a local SOCKS5 port, like its other free ways. Proton's apps and its API client
// (github.com/ProtonVPN, GPL-3.0) show how the API is spoken to; SRP comes from Proton's go-srp
// (MIT) and WireGuard from wireguard-go (MIT). Not made, sponsored or endorsed by Proton AG.
//
//	libproton.so login  --data DIR        reads the e-mail or user name, then the password, one a line, from stdin
//	libproton.so places --data DIR        the countries this account can use
//	libproton.so connect --data DIR --port P [--country CC] [--relay HOST:PORT]
//	libproton.so logout --data DIR
//
// Every line meant for Bridge starts with "BRIDGE-PROTON ".
package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha512"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/cookiejar"
	"net/netip"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	srp "github.com/ProtonMail/go-srp"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

const api = "https://vpn-api.proton.me"

// appVersion says what client this is. Bridge doesn't pass itself off as one of Proton's own apps.
var appVersion = "Other"

func say(format string, a ...any) { fmt.Printf("BRIDGE-PROTON "+format+"\n", a...) }

// withCodes: while signing in, an error from Proton starts with its number ("ERROR 8002 ..."), so
// Bridge can say it in the user's language. Other commands keep the plain text they always had.
var withCodes bool

// codedError is an error worded by Bridge that still carries Proton's number.
type codedError struct {
	Code int
	Text string
}

func (e *codedError) Error() string { return e.Text }

func fail(err error) {
	text := strings.ReplaceAll(err.Error(), "\n", " ")
	if withCodes {
		var ce *codedError
		var ae *apiError
		if errors.As(err, &ce) && ce.Code != 0 {
			text = fmt.Sprintf("%d %s", ce.Code, text)
		} else if errors.As(err, &ae) && ae.Code != 0 {
			text = fmt.Sprintf("%d %s", ae.Code, text)
		}
	}
	say("ERROR %s", text)
	os.Exit(1)
}

func main() {
	if len(os.Args) < 2 {
		fail(errors.New("usage: libproton.so login|places|connect|logout --data DIR"))
	}
	cmd := os.Args[1]
	fs := flag.NewFlagSet(cmd, flag.ExitOnError)
	data := fs.String("data", ".", "folder for the session and the WireGuard key")
	port := fs.Int("port", 0, "connect: local SOCKS5 port")
	country := fs.String("country", "", "connect: two-letter country code; empty is the fastest")
	fs.StringVar(&appVersion, "app", appVersion, "the x-pm-appversion header")
	dns := fs.String("dns", "", "the phone's DNS servers, comma-separated; Go can't find them by itself on Android")
	apiProxy := fs.String("api-proxy", "", "a local SOCKS5 port (host:port) for Proton's API, where the API is blocked; WireGuard still goes straight")
	relay := fs.String("relay", "", "connect: a local SOCKS5 port (host:port) of another way that carries UDP; WireGuard (and the API, without --api-proxy) goes through it")
	_ = fs.Parse(os.Args[2:])
	_ = os.MkdirAll(*data, 0o700)
	for _, d := range strings.Split(*dns, ",") {
		if d = strings.TrimSpace(d); d != "" {
			phoneDNS = append(phoneDNS, d)
		}
	}
	// Proton's Session-Id cookie ties its check (captcha) to this program: without it each request is a new
	// visitor, the answer to the check is refused, the check comes again, and then "too many tries".
	jar, _ := cookiejar.New(nil)
	c := &client{dir: *data, http: &http.Client{Jar: jar, Timeout: 30 * time.Second, Transport: &http.Transport{DialContext: directDial, TLSHandshakeTimeout: 20 * time.Second}}}
	apiVia := *apiProxy
	if apiVia == "" && cmd == "connect" {
		apiVia = *relay
	}
	if apiVia != "" {
		c.http = &http.Client{Jar: jar, Timeout: 60 * time.Second, Transport: &http.Transport{DialContext: socksDialer(apiVia), TLSHandshakeTimeout: 30 * time.Second}}
	}
	var err error
	switch cmd {
	case "login":
		withCodes = true
		err = c.login()
	case "places":
		err = c.places()
	case "connect":
		err = c.connect(*port, strings.ToUpper(*country), apiVia != "", *relay)
	case "logout":
		c.logout()
	default:
		err = fmt.Errorf("unknown command %q", cmd)
	}
	if err != nil {
		fail(err)
	}
}

// ---------- the API ----------

type session struct {
	UID          string
	AccessToken  string
	RefreshToken string
	User         string
}

type client struct {
	dir  string
	http *http.Client
	s    session
}

type apiError struct {
	Code    int
	Message string
	Details json.RawMessage
}

func (e *apiError) Error() string { return fmt.Sprintf("Proton said: %s (code %d)", e.Message, e.Code) }

// call sends one request; out gets the answer. The session's tokens go along once there is one.
func (c *client) call(method, path string, in, out any, extra map[string]string) error {
	var body io.Reader
	if in != nil {
		b, _ := json.Marshal(in)
		body = bytes.NewReader(b)
	}
	req, err := http.NewRequest(method, api+path, body)
	if err != nil {
		return err
	}
	req.Header.Set("x-pm-appversion", appVersion)
	req.Header.Set("Accept", "application/vnd.protonmail.v1+json")
	if in != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if c.s.UID != "" {
		req.Header.Set("x-pm-uid", c.s.UID)
		if c.s.AccessToken != "" {
			req.Header.Set("Authorization", "Bearer "+c.s.AccessToken)
		}
	}
	for k, v := range extra {
		req.Header.Set(k, v)
	}
	res, err := c.http.Do(req)
	if err != nil {
		return fmt.Errorf("Proton's server didn't answer: %w", err)
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 16<<20))
	var head struct {
		Code    int
		Error   string
		Details json.RawMessage
	}
	_ = json.Unmarshal(raw, &head)
	if res.StatusCode == 401 {
		return errUnauthorized
	}
	if res.StatusCode >= 300 || (head.Code != 0 && head.Code != 1000 && head.Code != 1001) {
		msg := head.Error
		if msg == "" {
			msg = fmt.Sprintf("HTTP %d", res.StatusCode)
		}
		return &apiError{head.Code, msg, head.Details}
	}
	if out != nil {
		return json.Unmarshal(raw, out)
	}
	return nil
}

var errUnauthorized = errors.New("Proton signed this session out")

// authed calls with the saved session, renewing its token once if Proton asks for that.
func (c *client) authed(method, path string, in, out any) error {
	if c.s.UID == "" {
		if err := c.load(); err != nil {
			return err
		}
	}
	err := c.call(method, path, in, out, nil)
	if !errors.Is(err, errUnauthorized) {
		return err
	}
	if err := c.refresh(); err != nil {
		return err
	}
	return c.call(method, path, in, out, nil)
}

func (c *client) file(name string) string { return filepath.Join(c.dir, name) }

func (c *client) load() error {
	b, err := os.ReadFile(c.file("session.json"))
	if err != nil {
		return errors.New("not signed in to Proton")
	}
	return json.Unmarshal(b, &c.s)
}

func (c *client) save() error {
	b, _ := json.Marshal(c.s)
	return os.WriteFile(c.file("session.json"), b, 0o600)
}

func (c *client) refresh() error {
	var out struct{ AccessToken, RefreshToken string }
	in := map[string]string{"UID": c.s.UID, "RefreshToken": c.s.RefreshToken, "ResponseType": "token", "GrantType": "refresh_token", "RedirectURI": "https://protonmail.ch"}
	c.s.AccessToken = ""
	if err := c.call("POST", "/auth/v4/refresh", in, &out, nil); err != nil {
		if errors.Is(err, errUnauthorized) {
			return errors.New("Proton ended this sign-in; sign in again")
		}
		return err
	}
	c.s.AccessToken, c.s.RefreshToken = out.AccessToken, out.RefreshToken
	return c.save()
}

// ---------- signing in ----------

func readLine(r *bufio.Reader) string {
	s, _ := r.ReadString('\n')
	return strings.TrimRight(s, "\r\n")
}

func (c *client) login() error {
	in := stdin
	user := strings.TrimSpace(readLine(in))
	password := readLine(in)
	if user == "" || password == "" {
		return errors.New("the e-mail and the password are both needed")
	}
	if err := c.tryLogin(user, []byte(password)); err != nil {
		return err
	}
	// Proton may let the sign-in through and hold the session until a person is seen: its check then
	// comes on the next request, and the same request goes again after it.
	if err := withCheck(func(hv map[string]string) error { return c.call("GET", "/vpn/v2", nil, nil, hv) }); err != nil {
		var e *apiError
		var ce *codedError
		if (errors.As(err, &e) && e.Code == 9001) || (errors.As(err, &ce) && ce.Code == 12087) || err.Error() == "Proton's check wasn't finished" {
			return err
		}
	}
	c.s.User = user
	if err := c.save(); err != nil {
		return err
	}
	// The countries now, through the same way in: Bridge then needn't open a second way just for them.
	_ = c.places()
	plan, tier := c.plan()
	say("OK %s", jsonText(map[string]any{"user": user, "plan": plan, "tier": tier}))
	return nil
}

// withCheck sends one request. When Proton wants to see a person (9001), Bridge shows its check page,
// then sends the very same request again. As in Proton's own Linux app, the page is opened as a full
// page, not embedded: solving it there records the answer on Proton's own token, and the request goes
// back with that token. (The token an embedded page hands over was refused, the check came again, and
// then Proton said "too many tries".)
func withCheck(send func(hv map[string]string) error) error {
	var hv map[string]string
	for tries := 0; ; tries++ {
		err := send(hv)
		var e *apiError
		if !errors.As(err, &e) || (e.Code != 9001 && e.Code != 12087) {
			return err
		}
		if e.Code == 12087 || tries >= 2 {
			return &codedError{12087, "Proton didn't accept its check; wait a few minutes and sign in again"}
		}
		var d struct {
			HumanVerificationToken   string
			HumanVerificationMethods []string
			WebUrl                   string
		}
		_ = json.Unmarshal(e.Details, &d)
		if d.HumanVerificationToken == "" {
			return err
		}
		page := d.WebUrl
		if u, perr := url.Parse(page); perr != nil || u.Scheme != "https" || u.Host != "verify.proton.me" {
			methods := "captcha"
			if len(d.HumanVerificationMethods) > 0 {
				methods = strings.Join(d.HumanVerificationMethods, ",")
			}
			page = fmt.Sprintf("https://verify.proton.me/?methods=%s&token=%s", url.QueryEscape(methods), url.QueryEscape(d.HumanVerificationToken))
		}
		say("CHECK %s", page)
		answer := strings.Fields(readLine(stdin))
		if len(answer) < 2 {
			return errors.New("Proton's check wasn't finished")
		}
		kind := answer[1]
		if kind != "captcha" && !strings.HasPrefix(kind, "ownership-") {
			kind = "captcha"
		}
		hv = map[string]string{"x-pm-human-verification-token": d.HumanVerificationToken, "x-pm-human-verification-token-type": kind}
	}
}

// tryLogin signs in with SRP; a check Proton asks for goes back with the request that asked for it.
func (c *client) tryLogin(user string, password []byte) error {
	c.s = session{}
	var info struct {
		Version                                   int
		Modulus, ServerEphemeral, Salt, SRPSession string
	}
	if err := withCheck(func(hv map[string]string) error {
		return c.call("POST", "/auth/v4/info", map[string]string{"Username": user, "Intent": "Proton"}, &info, hv)
	}); err != nil {
		return err
	}
	auth, err := srp.NewAuth(info.Version, user, password, info.Salt, info.Modulus, info.ServerEphemeral)
	if err != nil {
		return fmt.Errorf("Proton's sign-in data didn't check out: %w", err)
	}
	proofs, err := auth.GenerateProofs(2048)
	if err != nil {
		return err
	}
	var out struct {
		UID, AccessToken, RefreshToken, ServerProof string
		TwoFA                                       struct{ Enabled int } `json:"2FA"`
	}
	in := map[string]string{
		"Username":        user,
		"ClientEphemeral": base64.StdEncoding.EncodeToString(proofs.ClientEphemeral),
		"ClientProof":     base64.StdEncoding.EncodeToString(proofs.ClientProof),
		"SRPSession":      info.SRPSession,
	}
	if err := withCheck(func(hv map[string]string) error { return c.call("POST", "/auth/v4", in, &out, hv) }); err != nil {
		var e *apiError
		if errors.As(err, &e) && e.Code == 8002 {
			return &codedError{8002, "the e-mail or the password is wrong"}
		}
		return err
	}
	if out.ServerProof != base64.StdEncoding.EncodeToString(proofs.ExpectedServerProof) {
		return errors.New("Proton's server didn't prove who it is; Bridge stopped signing in")
	}
	c.s = session{UID: out.UID, AccessToken: out.AccessToken, RefreshToken: out.RefreshToken}
	if out.TwoFA.Enabled&1 != 0 {
		// A mistyped code shouldn't end the whole sign-in: three tries, then it stops.
		say("CODE")
		for try := 1; ; try++ {
			code := strings.TrimSpace(readLine(stdin))
			err := c.call("POST", "/auth/v4/2fa", map[string]string{"TwoFactorCode": code}, nil, nil)
			if err == nil {
				break
			}
			var e *apiError
			if !errors.As(err, &e) || e.Code == 2028 {
				return fmt.Errorf("the code didn't work: %w", err)
			}
			if try >= 3 {
				// No number here: Proton's (often 8002) would read as a wrong password in Bridge.
				return &codedError{0, "the code didn't work: " + err.Error()}
			}
			say("CODE AGAIN")
		}
	} else if out.TwoFA.Enabled != 0 {
		return errors.New("this account signs in with a security key only; Bridge can use a code from an authenticator app")
	}
	return nil
}

// stdin carries the sign-in's answers: the e-mail, the password, then a code or Proton's check if asked.
var stdin = bufio.NewReader(os.Stdin)

func (c *client) plan() (string, int) {
	var v struct {
		VPN struct {
			PlanName string
			MaxTier  int
		}
	}
	if err := c.authed("GET", "/vpn/v2", nil, &v); err != nil {
		if err := c.authed("GET", "/vpn", nil, &v); err != nil {
			return "", 0
		}
	}
	return v.VPN.PlanName, v.VPN.MaxTier
}

func (c *client) logout() {
	if c.load() == nil {
		_ = c.call("DELETE", "/auth/v4", nil, nil, nil)
	}
	_ = os.Remove(c.file("session.json"))
	_ = os.Remove(c.file("key.json"))
	say("OK {}")
}

func jsonText(v any) string {
	b, _ := json.Marshal(v)
	return string(b)
}

// ---------- servers ----------

type logical struct {
	Name, ExitCountry, City string
	Tier, Features, Status  int
	Score                   float64
	Servers                 []struct {
		EntryIP, Domain, X25519PublicKey, Label string
		Status                                  int
	}
}

// usable lists the servers this account may use: on, not Secure Core or Tor, within its plan.
func (c *client) usable() ([]logical, error) {
	_, tier := c.plan()
	var out struct{ LogicalServers []logical }
	if err := c.authed("GET", "/vpn/v1/logicals?SecureCoreFilter=all", nil, &out); err != nil {
		return nil, err
	}
	var list []logical
	for _, l := range out.LogicalServers {
		if l.Status == 1 && l.Tier <= tier && l.Features&(1|2) == 0 {
			list = append(list, l)
		}
	}
	if len(list) == 0 {
		return nil, errors.New("Proton gave no server for this account")
	}
	sort.Slice(list, func(i, j int) bool { return list[i].Score < list[j].Score })
	// Kept for when Proton's API can't be reached from here: the servers themselves often can.
	if b, err := json.Marshal(list); err == nil {
		_ = os.WriteFile(c.file("servers.json"), b, 0o600)
	}
	return list, nil
}

// saved is the server list from the last time Proton's API answered.
func (c *client) saved() ([]logical, error) {
	var list []logical
	b, err := os.ReadFile(c.file("servers.json"))
	if err == nil {
		err = json.Unmarshal(b, &list)
	}
	if err != nil || len(list) == 0 {
		return nil, errors.New("no saved Proton server list")
	}
	return list, nil
}

func (c *client) places() error {
	list, err := c.usable()
	if err != nil {
		return err
	}
	seen := map[string]bool{}
	var places []map[string]string
	for _, l := range list {
		if l.ExitCountry != "" && !seen[l.ExitCountry] {
			seen[l.ExitCountry] = true
			places = append(places, map[string]string{"code": l.ExitCountry, "country": l.ExitCountry, "name": l.ExitCountry})
		}
	}
	say("PLACES %s", jsonText(places))
	return nil
}

// ---------- the WireGuard key ----------

type keys struct {
	Seed       []byte
	Expires    int64
	ServerMode string
}

// key returns this device's key, registered with Proton for WireGuard, renewing its certificate when it is near its end.
func (c *client) key() (ed25519.PrivateKey, error) {
	var k keys
	if b, err := os.ReadFile(c.file("key.json")); err == nil {
		_ = json.Unmarshal(b, &k)
	}
	if len(k.Seed) != ed25519.SeedSize {
		k = keys{Seed: make([]byte, ed25519.SeedSize)}
		if _, err := rand.Read(k.Seed); err != nil {
			return nil, err
		}
	}
	private := ed25519.NewKeyFromSeed(k.Seed)
	if time.Until(time.Unix(k.Expires, 0)) > time.Hour {
		return private, nil
	}
	der, err := x509.MarshalPKIXPublicKey(private.Public())
	if err != nil {
		return nil, err
	}
	public := string(pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der}))
	var out struct{ ExpirationTime int64 }
	if err := c.authed("POST", "/vpn/v1/certificate", map[string]string{"ClientPublicKey": public, "Duration": "10080 min"}, &out); err != nil {
		return nil, fmt.Errorf("Proton didn't register this device's key: %w", err)
	}
	k.Expires = out.ExpirationTime
	b, _ := json.Marshal(k)
	_ = os.WriteFile(c.file("key.json"), b, 0o600)
	return private, nil
}

// keyValid says whether this device's key can be used without asking Proton again.
func (c *client) keyValid() bool {
	var k keys
	b, err := os.ReadFile(c.file("key.json"))
	if err != nil || json.Unmarshal(b, &k) != nil {
		return false
	}
	return len(k.Seed) == ed25519.SeedSize && time.Until(time.Unix(k.Expires, 0)) > time.Hour
}

// ---------- names ----------

// phoneDNS are the phone's own DNS servers. Without them Go on Android asks a server on the phone
// itself, which isn't there ("connection refused").
var phoneDNS []string

var dohServers = []string{"https://1.1.1.1/dns-query?name=%s&type=A", "https://8.8.8.8/resolve?name=%s&type=A", "https://1.0.0.1/dns-query?name=%s&type=A"}

// lookup finds a name's addresses with DNS over HTTPS first (some networks answer blocked names with
// a made-up address), then with the phone's own DNS servers.
func lookup(ctx context.Context, host string) ([]string, error) {
	if net.ParseIP(host) != nil {
		return []string{host}, nil
	}
	plain := &http.Client{Timeout: 6 * time.Second}
	for _, u := range dohServers {
		req, _ := http.NewRequestWithContext(ctx, "GET", fmt.Sprintf(u, url.QueryEscape(host)), nil)
		req.Header.Set("Accept", "application/dns-json")
		res, err := plain.Do(req)
		if err != nil {
			continue
		}
		var a struct {
			Answer []struct {
				Type int
				Data string `json:"data"`
			}
		}
		err = json.NewDecoder(io.LimitReader(res.Body, 1<<20)).Decode(&a)
		res.Body.Close()
		var ips []string
		for _, x := range a.Answer {
			if x.Type == 1 && net.ParseIP(x.Data) != nil {
				ips = append(ips, x.Data)
			}
		}
		if err == nil && len(ips) > 0 {
			return ips, nil
		}
	}
	servers := phoneDNS
	if len(servers) == 0 {
		servers = []string{"1.1.1.1", "8.8.8.8"}
	}
	r := &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
		var d net.Dialer
		var last error
		for _, s := range servers {
			c, err := d.DialContext(ctx, network, net.JoinHostPort(s, "53"))
			if err == nil {
				return c, nil
			}
			last = err
		}
		return nil, last
	}}
	return r.LookupHost(ctx, host)
}

// directDial connects on the phone's own line, finding the name with lookup.
func directDial(ctx context.Context, network, address string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(address)
	if err != nil {
		return nil, err
	}
	ips, err := lookup(ctx, host)
	if err != nil {
		return nil, fmt.Errorf("couldn't find %s: %w", host, err)
	}
	var last error
	for _, ip := range ips {
		d := net.Dialer{Timeout: 10 * time.Second}
		c, err := d.DialContext(ctx, "tcp", net.JoinHostPort(ip, port))
		if err == nil {
			return c, nil
		}
		last = err
	}
	return nil, last
}

// socksDialer reaches addresses through a local SOCKS5 port, for Proton's API only.
func socksDialer(proxy string) func(context.Context, string, string) (net.Conn, error) {
	return func(ctx context.Context, _, address string) (net.Conn, error) {
		var d net.Dialer
		c, err := d.DialContext(ctx, "tcp", proxy)
		if err != nil {
			return nil, err
		}
		_ = c.SetDeadline(time.Now().Add(30 * time.Second))
		host, portText, err := net.SplitHostPort(address)
		if err != nil || len(host) > 255 {
			c.Close()
			return nil, errors.New("bad address")
		}
		port, _ := strconv.Atoi(portText)
		hello := make([]byte, 2)
		if _, err := c.Write([]byte{5, 1, 0}); err != nil {
			c.Close()
			return nil, err
		}
		if _, err := io.ReadFull(c, hello); err != nil || hello[0] != 5 || hello[1] != 0 {
			c.Close()
			return nil, errors.New("the tunnel for Proton's API wants a password")
		}
		req := append([]byte{5, 1, 0, 3, byte(len(host))}, host...)
		req = append(req, byte(port>>8), byte(port))
		if _, err := c.Write(req); err != nil {
			c.Close()
			return nil, err
		}
		head := make([]byte, 4)
		if _, err := io.ReadFull(c, head); err != nil || head[0] != 5 || head[1] != 0 {
			c.Close()
			return nil, errors.New("the tunnel for Proton's API refused")
		}
		var rest int
		switch head[3] {
		case 1:
			rest = 4 + 2
		case 4:
			rest = 16 + 2
		case 3:
			n := []byte{0}
			if _, err := io.ReadFull(c, n); err != nil {
				c.Close()
				return nil, err
			}
			rest = int(n[0]) + 2
		default:
			c.Close()
			return nil, errors.New("the tunnel for Proton's API answered oddly")
		}
		if _, err := io.ReadFull(c, make([]byte, rest)); err != nil {
			c.Close()
			return nil, err
		}
		_ = c.SetDeadline(time.Time{})
		return c, nil
	}
}

// wireguardKey is the X25519 key WireGuard uses, made from the Ed25519 key as Proton's apps make it.
func wireguardKey(k ed25519.PrivateKey) []byte {
	h := sha512.Sum512(k.Seed())
	h[0] &= 248
	h[31] &= 127
	h[31] |= 64
	return h[:32]
}

// ---------- connecting ----------

// Proton's WireGuard servers answer on these ports; filters often only block the first.
var wgPorts = []int{51820, 443, 88, 1224, 500, 4500}

func (c *client) connect(port int, country string, routed bool, relay string) error {
	if port == 0 {
		return errors.New("--port is needed")
	}
	if relay != "" {
		// Before anything else: a way that can't carry UDP would only make every server look dead.
		s, err := dialAssociate(relay)
		if err != nil {
			return fmt.Errorf("%s can't carry WireGuard's UDP: %v", relay, err)
		}
		s.close()
		say("NOTE WireGuard goes through %s", relay)
	}
	var list []logical
	var err error
	if saved, serr := c.saved(); serr == nil && (!routed || relay != "") && c.keyValid() {
		// Proton's site is filtered in places like Iran; with the key and the list from last time it isn't needed.
		list = saved
	} else {
		list, err = c.usable()
	}
	if err != nil {
		var saved []logical
		var serr error
		if saved, serr = c.saved(); serr != nil || !c.keyValid() {
			return err
		}
		say("NOTE Proton's API didn't answer (%v); using the server list saved before", err)
		list = saved
	}
	if country != "" {
		var here []logical
		for _, l := range list {
			if l.ExitCountry == country {
				here = append(here, l)
			}
		}
		if len(here) == 0 {
			return fmt.Errorf("this account has no Proton server in %s", country)
		}
		list = here
	}
	private, err := c.key()
	if err != nil {
		return err
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	tried := 0
	for _, l := range list {
		for _, s := range l.Servers {
			if s.Status != 1 || s.X25519PublicKey == "" || s.EntryIP == "" {
				continue
			}
			if tried == 3 {
				return noServer(relay)
			}
			tried++
			ports := wgPorts
			if tried > 1 || relay != "" {
				// The first server showed which ports pass; the next ones get the two most common.
				ports = wgPorts[:2]
			}
			for _, p := range ports {
				say("TRYING %s %s:%d", l.Name, s.EntryIP, p)
				t, err := open(private, s.X25519PublicKey, net.JoinHostPort(s.EntryIP, fmt.Sprint(p)), relay)
				if err != nil {
					say("NOTE %s: %v", l.Name, err)
					continue
				}
				if !t.works(ctx) {
					t.dev.Close()
					say("NOTE %s on port %d: no answer", l.Name, p)
					if ctx.Err() != nil {
						return ctx.Err()
					}
					continue
				}
				say("SERVER %s", jsonText(map[string]any{"name": l.Name, "country": l.ExitCountry, "city": l.City, "port": p}))
				return t.serve(ctx, port)
			}
		}
	}
	return noServer(relay)
}

func noServer(relay string) error {
	if relay != "" {
		return fmt.Errorf("Proton's server didn't answer through %s", relay)
	}
	return errors.New("no Proton server let traffic through from here")
}

type tunnel struct {
	dev   *device.Device
	net   *netstack.Net
	relay bool
}

func open(private ed25519.PrivateKey, serverKey, endpoint, relay string) (*tunnel, error) {
	peer, err := base64.StdEncoding.DecodeString(serverKey)
	if err != nil || len(peer) != 32 {
		return nil, errors.New("Proton gave a server key Bridge can't read")
	}
	tun, tnet, err := netstack.CreateNetTUN([]netip.Addr{netip.MustParseAddr("10.2.0.2")}, []netip.Addr{netip.MustParseAddr("10.2.0.1")}, 1280)
	if err != nil {
		return nil, err
	}
	bind := conn.NewDefaultBind()
	if relay != "" {
		bind = &socksBind{proxy: relay}
	}
	dev := device.NewDevice(tun, bind, device.NewLogger(device.LogLevelSilent, ""))
	conf := fmt.Sprintf("private_key=%s\npublic_key=%s\nendpoint=%s\nallowed_ip=0.0.0.0/0\npersistent_keepalive_interval=25\n",
		hex.EncodeToString(wireguardKey(private)), hex.EncodeToString(peer), endpoint)
	if err := dev.IpcSet(conf); err != nil {
		dev.Close()
		return nil, err
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		return nil, err
	}
	return &tunnel{dev, tnet, relay != ""}, nil
}

// works opens a connection through the tunnel, which only happens once WireGuard's handshake is done.
func (t *tunnel) works(ctx context.Context) bool {
	wait := 8 * time.Second
	if t.relay {
		// One more hop: the handshake takes longer through another way.
		wait = 15 * time.Second
	}
	for _, target := range []string{"1.1.1.1:443"} {
		c, cancel := context.WithTimeout(ctx, wait)
		conn, err := t.net.DialContext(c, "tcp", target)
		cancel()
		if err == nil {
			conn.Close()
			return true
		}
	}
	return false
}

func (t *tunnel) serve(ctx context.Context, port int) error {
	l, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return err
	}
	go func() {
		<-ctx.Done()
		l.Close()
	}()
	say("READY %d", port)
	for {
		c, err := l.Accept()
		if err != nil {
			t.dev.Close()
			return nil
		}
		go t.handle(ctx, c)
	}
}

// ---------- SOCKS5 ----------

func (t *tunnel) handle(ctx context.Context, c net.Conn) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(30 * time.Second))
	b := make([]byte, 262)
	if _, err := io.ReadFull(c, b[:2]); err != nil || b[0] != 5 {
		return
	}
	if _, err := io.ReadFull(c, b[:b[1]]); err != nil {
		return
	}
	_, _ = c.Write([]byte{5, 0})
	if _, err := io.ReadFull(c, b[:4]); err != nil || b[0] != 5 {
		return
	}
	command := b[1]
	address, err := readAddress(c, b[3])
	if err != nil {
		return
	}
	switch command {
	case 1:
		up, err := t.net.DialContext(ctx, "tcp", address)
		if err != nil {
			_, _ = c.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
			return
		}
		defer up.Close()
		_, _ = c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0})
		_ = c.SetDeadline(time.Time{})
		done := make(chan struct{}, 2)
		go func() { _, _ = io.Copy(up, c); done <- struct{}{} }()
		go func() { _, _ = io.Copy(c, up); done <- struct{}{} }()
		<-done
	case 3:
		t.associate(ctx, c)
	default:
		_, _ = c.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
	}
}

func readAddress(r io.Reader, kind byte) (string, error) {
	var host string
	switch kind {
	case 1, 4:
		ip := make([]byte, map[byte]int{1: 4, 4: 16}[kind])
		if _, err := io.ReadFull(r, ip); err != nil {
			return "", err
		}
		host = net.IP(ip).String()
	case 3:
		n := []byte{0}
		if _, err := io.ReadFull(r, n); err != nil {
			return "", err
		}
		name := make([]byte, n[0])
		if _, err := io.ReadFull(r, name); err != nil {
			return "", err
		}
		host = string(name)
	default:
		return "", errors.New("unknown address type")
	}
	p := make([]byte, 2)
	if _, err := io.ReadFull(r, p); err != nil {
		return "", err
	}
	return net.JoinHostPort(host, fmt.Sprint(int(p[0])<<8|int(p[1]))), nil
}

// associate relays datagrams (calls, games, QUIC) while the SOCKS connection stays open.
func (t *tunnel) associate(ctx context.Context, c net.Conn) {
	local, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return
	}
	defer local.Close()
	// Bound to the tunnel's own address: with none, netstack picks no network protocol and panics ("invalid protocol number = 0").
	remote, err := t.net.ListenUDP(&net.UDPAddr{IP: net.IPv4(10, 2, 0, 2).To4()})
	if err != nil {
		return
	}
	defer remote.Close()
	a := local.LocalAddr().(*net.UDPAddr)
	_, _ = c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, byte(a.Port >> 8), byte(a.Port)})
	_ = c.SetDeadline(time.Time{})
	var client atomic.Pointer[net.UDPAddr]
	go func() {
		b := make([]byte, 65535)
		for {
			n, from, err := remote.ReadFrom(b)
			if err != nil {
				return
			}
			u, ok := from.(*net.UDPAddr)
			to := client.Load()
			if !ok || to == nil {
				continue
			}
			head := []byte{0, 0, 0, 1}
			ip := u.IP.To4()
			if ip == nil {
				head[3] = 4
				ip = u.IP.To16()
			}
			head = append(append(head, ip...), byte(u.Port>>8), byte(u.Port))
			_, _ = local.WriteToUDP(append(head, b[:n]...), to)
		}
	}()
	go func() {
		b := make([]byte, 65535)
		for {
			n, from, err := local.ReadFromUDP(b)
			if err != nil {
				return
			}
			client.Store(from)
			if n < 4 || b[2] != 0 {
				continue
			}
			r := bytes.NewReader(b[3:n])
			kind, _ := r.ReadByte()
			address, err := readAddress(r, kind)
			if err != nil {
				continue
			}
			payload := b[n-r.Len() : n]
			host, portText, _ := net.SplitHostPort(address)
			ip := net.ParseIP(host)
			if ip == nil {
				c, cancel := context.WithTimeout(ctx, 5*time.Second)
				addrs, err := t.net.LookupContextHost(c, host)
				cancel()
				if err != nil || len(addrs) == 0 {
					continue
				}
				ip = net.ParseIP(addrs[0])
			}
			p, _ := strconv.Atoi(portText)
			_, _ = remote.WriteTo(payload, &net.UDPAddr{IP: ip, Port: p})
		}
	}()
	_, _ = io.Copy(io.Discard, c)
}

// ---------- WireGuard through another way (SOCKS5 UDP ASSOCIATE) ----------

// udpSession is one UDP ASSOCIATE (RFC 1928): the TCP connection that keeps it alive and the UDP
// socket that sends to the address the SOCKS server gave.
type udpSession struct {
	ctrl net.Conn
	udp  *net.UDPConn
	dead chan struct{}
	once sync.Once
}

func (s *udpSession) close() {
	s.once.Do(func() {
		close(s.dead)
		s.ctrl.Close()
		s.udp.Close()
	})
}

// dialAssociate asks the SOCKS5 port at proxy for a UDP relay.
func dialAssociate(proxy string) (*udpSession, error) {
	c, err := net.DialTimeout("tcp", proxy, 10*time.Second)
	if err != nil {
		return nil, err
	}
	_ = c.SetDeadline(time.Now().Add(15 * time.Second))
	if _, err := c.Write([]byte{5, 1, 0}); err != nil {
		c.Close()
		return nil, err
	}
	hello := make([]byte, 2)
	if _, err := io.ReadFull(c, hello); err != nil || hello[0] != 5 || hello[1] != 0 {
		c.Close()
		return nil, errors.New("it wants a password")
	}
	// The address we'll send from isn't known yet: zeros, as RFC 1928 allows.
	if _, err := c.Write([]byte{5, 3, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		c.Close()
		return nil, err
	}
	head := make([]byte, 4)
	if _, err := io.ReadFull(c, head); err != nil {
		c.Close()
		return nil, err
	}
	if head[0] != 5 || head[1] != 0 {
		c.Close()
		return nil, fmt.Errorf("it refused UDP (reply %d)", head[1])
	}
	address, err := readAddress(c, head[3])
	if err != nil {
		c.Close()
		return nil, err
	}
	_ = c.SetDeadline(time.Time{})
	host, portText, _ := net.SplitHostPort(address)
	if ip := net.ParseIP(host); ip == nil || ip.IsUnspecified() {
		// "Send to the same place you reached me": the SOCKS server's own address.
		host, _, _ = net.SplitHostPort(proxy)
	}
	to, err := net.ResolveUDPAddr("udp", net.JoinHostPort(host, portText))
	if err != nil {
		c.Close()
		return nil, err
	}
	u, err := net.DialUDP("udp", nil, to)
	if err != nil {
		c.Close()
		return nil, err
	}
	s := &udpSession{ctrl: c, udp: u, dead: make(chan struct{})}
	go func() {
		// The relay lasts as long as this connection; when it ends, the session is over.
		_, _ = io.Copy(io.Discard, c)
		s.close()
	}()
	return s, nil
}

// relayEndpoint is a WireGuard server's address as seen through the relay.
type relayEndpoint struct{ ap netip.AddrPort }

func (e relayEndpoint) ClearSrc()           {}
func (e relayEndpoint) SrcToString() string { return "" }
func (e relayEndpoint) DstToString() string { return e.ap.String() }
func (e relayEndpoint) DstToBytes() []byte  { b, _ := e.ap.MarshalBinary(); return b }
func (e relayEndpoint) DstIP() netip.Addr   { return e.ap.Addr() }
func (e relayEndpoint) SrcIP() netip.Addr   { return netip.Addr{} }

// socksBind is a conn.Bind that carries WireGuard's datagrams through a SOCKS5 port, opening the
// UDP relay again whenever it drops.
type socksBind struct {
	proxy string
	mu    sync.Mutex
	open  *bindRun
}

// bindRun is one Open..Close of the bind; its receive function ends when it is closed.
type bindRun struct {
	mu     sync.Mutex
	s      *udpSession
	closed bool
	done   chan struct{}
}

func (b *socksBind) Open(uint16) ([]conn.ReceiveFunc, uint16, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.open != nil {
		return nil, 0, conn.ErrBindAlreadyOpen
	}
	r := &bindRun{done: make(chan struct{})}
	b.open = r
	return []conn.ReceiveFunc{func(packets [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
		return b.receive(r, packets, sizes, eps)
	}}, 0, nil
}

func (b *socksBind) Close() error {
	b.mu.Lock()
	r := b.open
	b.open = nil
	b.mu.Unlock()
	if r != nil {
		r.mu.Lock()
		if !r.closed {
			r.closed = true
			close(r.done)
			if r.s != nil {
				r.s.close()
			}
		}
		r.mu.Unlock()
	}
	return nil
}

func (b *socksBind) current() *bindRun {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.open
}

// session returns the run's UDP relay, opening it (again) if needed.
func (b *socksBind) session(r *bindRun) (*udpSession, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed {
		return nil, net.ErrClosed
	}
	if r.s != nil {
		select {
		case <-r.s.dead:
			r.s = nil
		default:
			return r.s, nil
		}
	}
	s, err := dialAssociate(b.proxy)
	if err != nil {
		return nil, err
	}
	r.s = s
	return s, nil
}

func (b *socksBind) receive(r *bindRun, packets [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
	buf := make([]byte, 65535)
	for {
		s, err := b.session(r)
		if errors.Is(err, net.ErrClosed) {
			return 0, net.ErrClosed
		}
		if err != nil {
			select {
			case <-r.done:
				return 0, net.ErrClosed
			case <-time.After(time.Second):
			}
			continue
		}
		n, err := s.udp.Read(buf)
		if err != nil {
			s.close()
			continue
		}
		// RSV RSV FRAG ATYP ADDR PORT DATA; fragments aren't used by anyone, so they're dropped.
		if n < 4 || buf[2] != 0 {
			continue
		}
		rd := bytes.NewReader(buf[3:n])
		kind, _ := rd.ReadByte()
		address, err := readAddress(rd, kind)
		if err != nil {
			continue
		}
		ap, err := netip.ParseAddrPort(address)
		if err != nil {
			continue
		}
		payload := buf[n-rd.Len() : n]
		if len(packets) == 0 || len(payload) > len(packets[0]) {
			continue
		}
		sizes[0] = copy(packets[0], payload)
		eps[0] = relayEndpoint{netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port())}
		return 1, nil
	}
}

func (b *socksBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	r := b.current()
	if r == nil {
		return net.ErrClosed
	}
	s, err := b.session(r)
	if err != nil {
		return err
	}
	to := ep.DstIP().Unmap()
	var port uint16
	if e, ok := ep.(relayEndpoint); ok {
		port = e.ap.Port()
	} else if ap, err := netip.ParseAddrPort(ep.DstToString()); err == nil {
		port = ap.Port()
	}
	head := []byte{0, 0, 0, 1}
	if to.Is6() {
		head[3] = 4
	}
	head = append(head, to.AsSlice()...)
	head = append(head, byte(port>>8), byte(port))
	for _, p := range bufs {
		if _, err := s.udp.Write(append(head[:len(head):len(head)], p...)); err != nil {
			s.close()
			return err
		}
	}
	return nil
}

func (b *socksBind) SetMark(uint32) error { return nil }
func (b *socksBind) BatchSize() int       { return 1 }

func (b *socksBind) ParseEndpoint(s string) (conn.Endpoint, error) {
	ap, err := netip.ParseAddrPort(s)
	if err != nil {
		return nil, err
	}
	return relayEndpoint{netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port())}, nil
}
