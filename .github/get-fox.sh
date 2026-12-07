#!/usr/bin/env bash
# Puts Arman VPN's core (Firefox VPN, GPL-3.0, github.com/armanlife/arman-vpn-client) in
# app/src/main/jniLibs as libfox.so, from its official Linux builds, checked against known
# hashes (the release's SHA256SUMS.txt). They are static Go programs, so Android runs them as
# they are; Android runs programs only from the app's library folder, so it goes there under a
# library's name, like Xray and Aether. Unmodified; its license and source go in the APK's assets.
set -euo pipefail
version=1.0.22
jni=app/src/main/jniLibs
licenses=app/src/main/assets/licenses
tmp=$(mktemp -d)
while read -r abi arch sha; do
  file="arman-vpn-core-$version-linux-$arch.tar.gz"
  curl -fsSL -o "$tmp/$file" "https://github.com/armanlife/arman-vpn-client/releases/download/v$version/$file"
  echo "$sha  $tmp/$file" | sha256sum -c -
  rm -rf "$tmp/x" && mkdir "$tmp/x"
  tar xzf "$tmp/$file" -C "$tmp/x"
  mkdir -p "$jni/$abi" "$licenses"
  install -m 755 "$tmp/x/arman-vpn-core-linux-$arch/arman-vpn-core" "$jni/$abi/libfox.so"
  cp "$tmp/x/arman-vpn-core-linux-$arch/LICENSE" "$licenses/arman-vpn-LICENSE.txt"
done <<LIST
arm64-v8a arm64 b4aabffee2da3f37b4fd6dada228653e8706d813c463a8323501b1b581e18545
armeabi-v7a armv7 6e6b81ce320b11ee7bed4894aa7e4e62ec64daaa48d37469501ebfa9fc11f2be
x86_64 amd64 ddf4baa31a8edb11e0bd571cc8d20a71df7ec7cf8937b0cdde0334bf00e44a48
LIST
cat > "$licenses/FOX-SOURCE.txt" <<NOTE
Firefox VPN in Bridge runs Arman VPN's core $version, unmodified, licensed under GPL-3.0 (see arman-vpn-LICENSE.txt).
Source code: https://github.com/armanlife/arman-vpn-client/tree/v$version
Not made, owned, sponsored or endorsed by Mozilla.
NOTE
rm -rf "$tmp"
ls -l "$jni"/*/libfox.so
