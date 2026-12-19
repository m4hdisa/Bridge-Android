//go:build !android

package main

import "github.com/getlantern/radiance/vpn"

// On a computer radiance watches the network itself (see platform_android.go).
func newPlatform(string, int, string) vpn.PlatformInterface { return nil }
