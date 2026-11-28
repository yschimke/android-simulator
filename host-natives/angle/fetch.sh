#!/usr/bin/env bash
# Puts ANGLE for macOS (universal libEGL.dylib and libGLESv2.dylib, include/, LICENSE) into $1: the
# build angle.properties pins, from its release (.github/workflows/angle.yml) where that is out, else
# built from source by build.sh (about an hour). Prints nothing on stdout.
#
#   fetch.sh <out>
#
# HOST_NATIVES_ANGLE_SOURCE=1 always builds from source. The release is looked up in
# $GITHUB_REPOSITORY (yschimke/android-simulator by default).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
out="$1"
prop() { sed -n "s/^$1=//p" "$here/angle.properties"; }
commit="$(prop commit)"
tag="angle-${commit:0:12}-$(prop revision)"

if [[ -f "$out/.angle-tag" && "$(cat "$out/.angle-tag")" == "$tag" ]]; then
  echo "host-natives: ANGLE $tag already in $out" >&2
  exit 0
fi

if [[ "${HOST_NATIVES_ANGLE_SOURCE:-}" != 1 ]]; then
  base="https://github.com/${GITHUB_REPOSITORY:-yschimke/android-simulator}/releases/download/$tag"
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  if curl -fsSL --retry 3 -o "$tmp/SHA256SUMS" "$base/SHA256SUMS"; then
    curl -fsSL --retry 3 -o "$tmp/angle-macos-universal.tar.gz" "$base/angle-macos-universal.tar.gz"
    (cd "$tmp" && shasum -a 256 -c SHA256SUMS >&2)
    rm -rf "$out"
    mkdir -p "$out"
    tar -xzf "$tmp/angle-macos-universal.tar.gz" -C "$out"
    echo "$tag" >"$out/.angle-tag"
    echo "host-natives: ANGLE $tag from its release" >&2
    exit 0
  fi
  echo "host-natives: no release $tag yet; building ANGLE from source" >&2
fi
# build.sh reuses <out> by commit alone; a new revision of the same commit has to build again.
rm -f "$out/.angle-commit"
mkdir -p "$(dirname "$out")"
"$here/build.sh" "$out" "$commit"
echo "$tag" >"$out/.angle-tag"
