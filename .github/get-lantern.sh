#!/usr/bin/env bash
# Builds Lantern's own client core (github.com/getlantern/radiance, GPL-3.0) at a pinned commit, with
# Bridge's native/lantern as its main, as a local SOCKS/HTTP proxy for each Android ABI:
# lantern-out/<abi>/liblantern.so. Radiance gets one addition, native/lantern/radiance (a relay hook,
# as on Windows); the novpn tag means it opens no VPN of its own. As on Windows (scripts/fetch-core.mjs in bridge-app). Radiance's DNS code
# (outline-sdk) needs cgo on Android, and a part of it is C++, so each ABI is built with the NDK's compilers.
set -euo pipefail
commit=${RADIANCE_COMMIT:?}
# On Android radiance links sing-box's libbox, which reaches into Go's runtime: it needs the same
# link settings as the sing-box library this app builds (see build.yml).
tags=novpn,with_gvisor,with_quic,with_dhcp,with_wireguard,with_utls,with_acme,badlinkname,tfogo_checklinkname0
root=$(pwd)
out=$root/lantern-out
bin=${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin
work=$(mktemp -d)
git clone -q https://github.com/getlantern/radiance.git "$work/radiance"
git -C "$work/radiance" checkout -q "$commit"
mkdir -p "$work/radiance/cmd/bridge-lantern"
cp native/lantern/*.go "$work/radiance/cmd/bridge-lantern/"
# Bridge's one addition inside radiance: dialling Lantern's servers through a relay when asked (--through).
node native/lantern/radiance/apply.mjs "$work/radiance"
while read -r abi arch clang; do
  mkdir -p "$out/$abi"
  (cd "$work/radiance" && CGO_ENABLED=1 GOOS=android GOARCH=$arch GOARM=7 CC="$bin/$clang" CXX="$bin/$clang++" \
    go build -tags "$tags" -trimpath -buildvcs=false -ldflags "-checklinkname=0 -s -w -buildid= -extldflags=-static-libstdc++" -o "$out/$abi/liblantern.so" ./cmd/bridge-lantern)
  # The C++ part is linked in: an app's own program finds no libc++_shared.so on many phones ("CANNOT LINK EXECUTABLE").
  needs=$("$bin/llvm-readelf" -d "$out/$abi/liblantern.so" | grep NEEDED || true)
  echo "$abi needs: $needs"
  if echo "$needs" | grep -q "c++_shared"; then echo "liblantern.so for $abi still needs libc++_shared.so" >&2; exit 1; fi
done <<LIST
arm64-v8a arm64 aarch64-linux-android24-clang
armeabi-v7a arm armv7a-linux-androideabi24-clang
x86_64 amd64 x86_64-linux-android24-clang
LIST
cp "$work/radiance/LICENSE" "$out/LICENSE-GPL-3.0.txt"
cat > "$out/LANTERN-SOURCE.txt" <<NOTE
liblantern.so: Lantern's client core radiance (github.com/getlantern/radiance, GPL-3.0, license text in
  LICENSE-GPL-3.0.txt), commit $commit, built with the novpn tag and a small main of Bridge's own
  (native/lantern in Bridge, GPL-3.0-or-later). One change: native/lantern/radiance/bridge_upstream.go is
  added to its vpn package and called from buildOptions and the tunnel's server loading, so Lantern's
  servers can be dialled through one of Bridge's relays when Bridge asks.
Lantern is a trademark of Brave New Software Project, Inc. Not made, owned, sponsored or endorsed by Lantern.
NOTE
rm -rf "$work"
ls -l "$out"/*/liblantern.so
