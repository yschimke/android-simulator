#!/usr/bin/env bash
# Puts ANGLE for macOS on Apple silicon (arm64 libEGL.dylib and libGLESv2.dylib, include/, LICENSE)
# into $1: the build angle.properties pins, from its release (.github/workflows/angle.yml) where that
# is out, else built from source by build.sh (about an hour). Prints nothing on stdout.
#
#   fetch.sh <out>
#
# A release holds angle-macos-arm64.tar.gz. Releases from before Intel Macs were dropped hold
# angle-macos-universal.tar.gz instead (arm64 + x86_64), which serves arm64 just as well: fetch.sh
# takes whichever the release's SHA256SUMS lists. While this revision's release is not out yet,
# angle.properties' `fallback` names an earlier release of the same commit to take instead.
#
# HOST_NATIVES_ANGLE_SOURCE=1 always builds from source. The release is looked up in
# $GITHUB_REPOSITORY (yschimke/android-simulator by default).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
out="$1"
prop() { sed -n "s/^$1=//p" "$here/angle.properties"; }
commit="$(prop commit)"
tag="angle-${commit:0:12}-$(prop revision)"
fallback="$(prop fallback)"

if [[ -f "$out/.angle-tag" && "$(cat "$out/.angle-tag")" == "$tag" ]]; then
  echo "host-natives: ANGLE $tag already in $out" >&2
  exit 0
fi

if [[ "${HOST_NATIVES_ANGLE_SOURCE:-}" != 1 ]]; then
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  repo="https://github.com/${GITHUB_REPOSITORY:-yschimke/android-simulator}/releases/download"
  release=""
  for candidate in "$tag" $fallback; do
    if curl -fsSL --retry 3 -o "$tmp/SHA256SUMS" "$repo/$candidate/SHA256SUMS"; then
      release="$candidate"
      break
    fi
    echo "host-natives: no release $candidate yet" >&2
  done
  if [[ -n "$release" ]]; then
    asset=""
    for name in angle-macos-arm64.tar.gz angle-macos-universal.tar.gz; do
      if grep -q " \*\{0,1\}$name\$" "$tmp/SHA256SUMS"; then
        asset="$name"
        break
      fi
    done
    [[ -n "$asset" ]] || {
      echo "host-natives: release $release lists no ANGLE archive in its SHA256SUMS" >&2
      exit 1
    }
    curl -fsSL --retry 3 -o "$tmp/$asset" "$repo/$release/$asset"
    (cd "$tmp" && shasum -a 256 -c SHA256SUMS >&2)
    rm -rf "$out"
    mkdir -p "$out"
    tar -xzf "$tmp/$asset" -C "$out"
    echo "$release" >"$out/.angle-tag"
    echo "host-natives: ANGLE $release from its release ($asset)" >&2
    exit 0
  fi
  echo "host-natives: building ANGLE $tag from source" >&2
fi
# build.sh reuses <out> by commit alone; a new revision of the same commit has to build again.
rm -f "$out/.angle-commit"
mkdir -p "$(dirname "$out")"
"$here/build.sh" "$out" "$commit"
echo "$tag" >"$out/.angle-tag"
