//go:build android

package main

// On Android an app may not open the netlink socket sing-box (inside radiance) watches the network
// with, so radiance stopped with "netlink socket in Android is banned by Google". As in Lantern's
// own Android app, the app answers sing-box instead: Bridge passes the phone's real network (Wi-Fi
// or mobile data, never its own VPN, which leaves Bridge out) with --iface and --iface-index. Bridge
// keeps its own programs out of its VPN, so sing-box's sockets need no binding to an interface.
// This follows radiance's own minimal platform (cmd/iosmem/target/platform.go at the pinned commit).

import (
	"errors"
	"fmt"
	"os"
	"sync"
	"syscall"

	"github.com/getlantern/radiance/vpn"
	"github.com/sagernet/sing-box/experimental/libbox"
)

var errUnsupported = errors.New("not supported by bridge-lantern")

type platform struct {
	name  string
	index int32
	kind  int32

	mu        sync.Mutex
	listeners []libbox.InterfaceUpdateListener
}

func newPlatform(name string, index int, kind string) vpn.PlatformInterface {
	if name == "" {
		// Bridge couldn't tell; sing-box still needs a default interface to start dialing.
		name, index = "wlan0", 0
	}
	t := int32(libbox.InterfaceTypeWIFI)
	switch kind {
	case "cellular":
		t = libbox.InterfaceTypeCellular
	case "ethernet":
		t = libbox.InterfaceTypeEthernet
	}
	return &platform{name: name, index: int32(index), kind: t}
}

func (p *platform) OpenTun(libbox.TunOptions) (int32, error) { return -1, errUnsupported }

func (p *platform) StartDefaultInterfaceMonitor(l libbox.InterfaceUpdateListener) error {
	p.mu.Lock()
	p.listeners = append(p.listeners, l)
	p.mu.Unlock()
	l.UpdateDefaultInterface(p.name, p.index, false, false)
	return nil
}

func (p *platform) CloseDefaultInterfaceMonitor(l libbox.InterfaceUpdateListener) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	for i, x := range p.listeners {
		if x == l {
			p.listeners = append(p.listeners[:i], p.listeners[i+1:]...)
			break
		}
	}
	return nil
}

func (p *platform) GetInterfaces() (libbox.NetworkInterfaceIterator, error) {
	// sing-box only dials through interfaces that are up: without these flags it had none
	// ("no available network interface").
	return &ifaceIterator{list: []*libbox.NetworkInterface{{
		Index: p.index,
		MTU:   1500,
		Name:  p.name,
		Flags: syscall.IFF_UP | syscall.IFF_RUNNING | syscall.IFF_MULTICAST,
		Type:  p.kind,
	}}}, nil
}

type ifaceIterator struct{ list []*libbox.NetworkInterface }

func (it *ifaceIterator) HasNext() bool { return len(it.list) > 0 }

func (it *ifaceIterator) Next() *libbox.NetworkInterface {
	n := it.list[0]
	it.list = it.list[1:]
	return n
}

func (p *platform) UnderNetworkExtension() bool                 { return false }
func (p *platform) IncludeAllNetworks() bool                    { return false }
func (p *platform) UsePlatformAutoDetectInterfaceControl() bool { return true }
func (p *platform) AutoDetectInterfaceControl(int32) error      { return nil }
func (p *platform) UseProcFS() bool                             { return false }
func (p *platform) LocalDNSTransport() libbox.LocalDNSTransport { return nil }
func (p *platform) ReadWIFIState() *libbox.WIFIState            { return nil }
func (p *platform) ClearDNSCache()                              {}
func (p *platform) RegisterMyInterface(string)                  {}
func (p *platform) UsePlatformShell() bool                      { return false }
func (p *platform) UsePlatformBridge() bool                     { return false }
func (p *platform) TailscaleHostname() string                   { return "" }

func (p *platform) FindConnectionOwner(int32, string, int32, string, int32) (*libbox.ConnectionOwner, error) {
	return nil, errUnsupported
}
func (p *platform) SendNotification(*libbox.Notification) error { return nil }
func (p *platform) CancelNotification(string, int32) error      { return nil }
func (p *platform) StartNeighborMonitor(libbox.NeighborUpdateListener) error {
	return errUnsupported
}
func (p *platform) CloseNeighborMonitor(libbox.NeighborUpdateListener) error { return nil }
func (p *platform) CheckPlatformShell() error                                { return errUnsupported }
func (p *platform) OpenShellSession(*libbox.PlatformUser, string, libbox.StringIterator, string, int32, int32) (libbox.ShellSession, error) {
	return nil, errUnsupported
}
func (p *platform) LookupUser(string) (*libbox.PlatformUser, error) { return nil, errUnsupported }
func (p *platform) LookupSFTPServer() (string, error)               { return "", errUnsupported }
func (p *platform) ReadSystemSSHHostKey() (string, error)           { return "", errUnsupported }
func (p *platform) CreateBridge(*libbox.BridgeOptions) (libbox.BridgeSession, error) {
	return nil, errUnsupported
}
// RestartService is how radiance rebuilds its tunnel when a platform is given (after a new config,
// say). This program can't rebuild it from outside, so it ends, and Bridge, which watches its
// programs, connects Lantern again.
func (p *platform) RestartService() error {
	fmt.Fprintln(os.Stderr, "lantern could not restart its tunnel in place; stopping so Bridge connects again")
	os.Exit(3)
	return nil
}
func (p *platform) PostServiceClose()     {}
