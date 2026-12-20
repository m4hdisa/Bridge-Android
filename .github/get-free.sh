#!/usr/bin/env bash
# Puts the programs behind the other free ways in app/src/main/jniLibs. Android runs programs only
# from the app's library folder, so they go there under libraries' names, like Xray and Aether:
#   libfree.so      Bridge's own client for Opera's and VeePN's free services and VPN Gate (native/free)
#   libproton.so    Bridge's own client for Proton VPN with the user's own account (native/proton)
#   libhello.so     Bridge's own relay that hides WARP's server name from the firewall (native/hello)
#   libtor.so, liblyrebird.so   Tor and its bridges' program, unmodified, from the Tor Project's
#                   Tor Expert Bundle for Android, checked against the release's own hashes
# Bridge's two are Go without C: built for Android itself on arm64 and as static Linux programs
# elsewhere (Go needs a C compiler for 32-bit Android), which Android runs as they are, like libfox.so.
set -euo pipefail
tor=16.0.4
go=${GO:-go}
root=$(pwd)
jni=$root/app/src/main/jniLibs
licenses=$root/app/src/main/assets/licenses
assets=$root/app/src/main/assets/tor
tmp=$(mktemp -d)
mkdir -p "$licenses" "$assets"
# Proton's client takes its modules at their released versions until its go.sum is kept in the repository.
if [ ! -f native/proton/go.sum ]; then
  (cd native/proton && "$go" get github.com/ProtonMail/go-srp@v0.0.7 golang.zx2c4.com/wireguard@latest && "$go" mod tidy)
  cat native/proton/go.mod
fi
while read -r abi os arch arm torarch sha; do
  mkdir -p "$jni/$abi"
  for part in free hello proton; do
    (cd "native/$part" && CGO_ENABLED=0 GOOS=$([ "$part" = hello ] && echo linux || echo "$os") GOARCH=$arch GOARM=$arm \
      "$go" build -trimpath -buildvcs=false -ldflags "-s -w -buildid=" -o "$jni/$abi/lib$part.so" .)
  done
  file="tor-expert-bundle-android-$torarch-$tor.tar.gz"
  if [ -n "${TOR_DIR:-}" ] && [ -f "$TOR_DIR/$file" ]; then cp "$TOR_DIR/$file" "$tmp/$file"
  else curl -fsSL -o "$tmp/$file" "https://dist.torproject.org/torbrowser/$tor/$file"; fi
  echo "$sha  $tmp/$file" | sha256sum -c -
  rm -rf "$tmp/x" && mkdir "$tmp/x"
  tar xzf "$tmp/$file" -C "$tmp/x"
  install -m 755 "$tmp/x/tor/libTor.so" "$jni/$abi/libtor.so"
  install -m 755 "$tmp/x/tor/pluggable_transports/lyrebird" "$jni/$abi/liblyrebird.so"
  cp "$tmp/x/tor/pluggable_transports/pt_config.json" "$tmp/x/data/geoip" "$assets/"
  for name in tor lyrebird openssl libevent zlib zstd-bsd; do cp "$tmp/x/docs/$name.txt" "$licenses/tor-bundle-$name.txt"; done
done <<LIST
arm64-v8a android arm64 7 aarch64 b2f633359e1484912cd4edf5ea1290aebb0a9f3f1993f4efcf73cb8fe3e9b9b0
armeabi-v7a linux arm 7 armv7 b4790014395aa1c0c05a01961069bc71b54a3ba6b50684cf4d78d3327d0a753f
x86_64 linux amd64 7 x86_64 012130ae0cdc85ac53447e2b0b27741622a3472406e831ffebf4f4deab0b7e46
LIST
cp "$(cd native/free && "$go" list -m -f '{{.Dir}}' gvisor.dev/gvisor)/LICENSE" "$licenses/LICENSE-Apache-2.0.txt"
cat > "$licenses/PROTON-SOURCE.txt" <<NOTE
libproton.so: part of Bridge (GPL-3.0-or-later), source in native/proton. It signs in with the user's own
  Proton account and connects to Proton VPN's WireGuard servers, as Proton's own apps do (github.com/ProtonVPN, GPL-3.0).
Built on go-srp (github.com/ProtonMail/go-srp, MIT, Copyright Proton AG) with go-crypto and bcrypt of Proton
  (BSD-3-Clause), wireguard-go (golang.zx2c4.com/wireguard, MIT, Copyright WireGuard LLC), gVisor (Apache-2.0)
  and golang.org/x/crypto, x/net and x/sys (BSD-3-Clause, Copyright The Go Authors).
Proton and Proton VPN are trademarks of Proton AG. Bridge is not made, sponsored or endorsed by Proton AG.
NOTE
cat > "$licenses/FREE-SOURCE.txt" <<NOTE
libfree.so and libhello.so: part of Bridge (GPL-3.0-or-later), source in native/free and native/hello.
How Opera's and VeePN's services are spoken to follows opera-proxy (github.com/Snawoot/opera-proxy and
  github.com/Alexey71/opera-proxy, MIT) and VPeeN (github.com/SirBNL/VPeeN, MIT).
1VPN's free servers and its free sign-in come from its own open-source browser extension
  (github.com/1vpn/browser-extension, GPL-3.0). Bridge is not made or endorsed by 1VPN.
VPN Gate's servers are found through the list it publishes for clients of one's own (vpngate.net),
  and reached with an OpenVPN client of Bridge's own, written for it.
Built on gVisor (gvisor.dev) and github.com/google/btree, both Apache-2.0 (Copyright The gVisor Authors,
  Copyright Google Inc.; license text in LICENSE-Apache-2.0.txt), and golang.org/x/sys and x/time
  (BSD-3-Clause, Copyright The Go Authors).
Not made, owned, sponsored or endorsed by Opera, VeePN, the VPN Gate project or the Tor Project.
NOTE
cat > "$licenses/TOR-SOURCE.txt" <<NOTE
libtor.so, liblyrebird.so, pt_config.json and geoip come unmodified from the Tor Project's Tor Expert Bundle $tor for Android.
Their licenses are the tor-bundle-*.txt files here. Source code: https://gitlab.torproject.org/tpo/core/tor and
https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird
Bridge runs them as separate programs. "Tor" is a trademark of The Tor Project, Inc.; Bridge is made independently
of the Tor Project and is not sponsored or endorsed by it.
NOTE
rm -rf "$tmp"
ls -l "$jni"/*/lib{free,hello,tor,lyrebird}.so
