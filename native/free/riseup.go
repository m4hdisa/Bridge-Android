package main

// Riseup's free VPN. Its provider file says who may use it: "allow_anonymous", "allow_free",
// enrollment "open". The way in is LEAP's, the same its own client and Bitmask use: a list of
// gateways, and a client certificate that says nothing about its holder. It lives on donations
// (riseup.net/vpn).

import (
	"context"
	"crypto/sha256"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"net"
	"net/http"
	"sort"
	"strings"
	"time"
)

const (
	riseupAPI = "https://api.black.riseup.net/3/"
	riseupCA  = "https://black.riseup.net/ca.crt"
	// From https://riseup.net/provider.json.
	riseupFingerprint = "825fe0695d0134e7b7c80dd624cf33780d8e5e7fbd782ca0c8a87e24e108b468"
)

type Riseup struct{ http *http.Client }

func newRiseup(r *Route) *Riseup { return &Riseup{http: apiClient(r)} }

type riseupService struct {
	Gateways []struct {
		Host         string `json:"host"`
		IP           string `json:"ip_address"`
		Location     string `json:"location"`
		Capabilities struct {
			Transport []struct {
				Type      string   `json:"type"`
				Protocols []string `json:"protocols"`
				Ports     []string `json:"ports"`
				Options   struct {
					Cert string `json:"cert"`
					Iat  string `json:"iatMode"`
				} `json:"options"`
			} `json:"transport"`
		} `json:"capabilities"`
	} `json:"gateways"`
	Locations map[string]struct {
		Country string `json:"country_code"`
	} `json:"locations"`
	OpenVPN struct {
		Auth   string `json:"auth"`
		Cipher string `json:"cipher"`
	} `json:"openvpn_configuration"`
}

// checkedCA returns the certificate authority only when it is the one Riseup names.
func checkedCA(raw []byte) (string, error) {
	block, _ := pem.Decode(raw)
	if block == nil {
		return "", errors.New("Riseup's certificate authority can't be read")
	}
	if sum := sha256.Sum256(block.Bytes); hex.EncodeToString(sum[:]) != riseupFingerprint {
		return "", errors.New("Riseup's certificate authority isn't the one it names")
	}
	return string(pem.EncodeToMemory(block)), nil
}

func (u *Riseup) List(ctx context.Context) ([]VPNServer, error) {
	c, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	raw, err := fetch(c, u.http, riseupAPI+"config/eip-service.json")
	if err != nil {
		return nil, err
	}
	var s riseupService
	if err := json.Unmarshal(raw, &s); err != nil {
		return nil, err
	}
	if raw, err = fetch(c, u.http, riseupCA); err != nil {
		return nil, err
	}
	ca, err := checkedCA(raw)
	if err != nil {
		return nil, err
	}
	if raw, err = fetch(c, u.http, riseupAPI+"cert"); err != nil {
		return nil, err
	}
	var cert, key strings.Builder
	for rest := raw; ; {
		var b *pem.Block
		if b, rest = pem.Decode(rest); b == nil {
			break
		}
		if strings.Contains(b.Type, "PRIVATE KEY") {
			_ = pem.Encode(&key, b)
		} else if b.Type == "CERTIFICATE" {
			_ = pem.Encode(&cert, b)
		}
	}
	if cert.Len() == 0 || key.Len() == 0 {
		return nil, errors.New("Riseup gave no certificate")
	}
	var out []VPNServer
	for _, g := range s.Gateways {
		if !onInternet(g.IP) {
			continue
		}
		base := VPNServer{Host: g.Host, Country: strings.ToUpper(s.Locations[g.Location].Country), Cipher: s.OpenVPN.Cipher, Auth: s.OpenVPN.Auth, CA: ca, Cert: cert.String(), Key: key.String()}
		for _, t := range g.Capabilities.Transport {
			for i, port := range t.Ports {
				for _, proto := range t.Protocols {
					v := base
					v.Address = net.JoinHostPort(g.IP, port)
					switch {
					case t.Type == "obfs4" && proto == "tcp":
						v.Obfs4 = "cert=" + t.Options.Cert + ";iat-mode=" + t.Options.Iat
						v.Score = 100
					case t.Type == "openvpn" && (proto == "tcp" || proto == "udp"):
						v.UDP = proto == "udp"
						v.Score = int64(50 - i)
						if v.UDP {
							v.Score += 10
						}
					default:
						continue
					}
					out = append(out, v)
				}
			}
		}
	}
	// One gateway's ways in don't come before every other gateway had a turn.
	sort.SliceStable(out, func(i, j int) bool { return out[i].Score > out[j].Score })
	return out, nil
}

func (u *Riseup) Config(s VPNServer) (VPNConfig, error) {
	c, err := configOf(s)
	if err != nil {
		return c, err
	}
	if leaf, err := x509.ParseCertificate(c.Cert.Certificate[0]); err == nil && time.Now().After(leaf.NotAfter) {
		return c, errors.New("the guest certificate has run out")
	}
	return c, nil
}
