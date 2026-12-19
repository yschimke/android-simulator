#!/usr/bin/env bash
# Installs the android-simulator command line from this repository's GitHub releases, and nothing
# else: no agent skills, no other tools.
#
#   curl -fsSL https://raw.githubusercontent.com/yschimke/android-simulator/main/scripts/install.sh | bash
#   curl -fsSL …/install.sh | bash -s -- 0.6.0        # a given release instead of the newest
#
# The release's `android-simulator-<version>.tar.gz` is unpacked into
# ${ANDROID_SIMULATOR_HOME:-${XDG_DATA_HOME:-~/.local/share}/android-simulator}/<version>/, `current`
# is pointed at it, and ~/.local/bin/android-simulator links to `current/bin/android-simulator`.
# Running it again installs the newest release beside the old one and moves the links, which is all
# `android-simulator self-update` does. Older versions are removed once the new one is in place.
#
# Needs curl, tar and Java 21+ to run the simulator. The .deb, .msi, .dmg and pacman packages are
# the alternative with a bundled Java; they update through their own package manager.
set -euo pipefail

REPO="yschimke/android-simulator"
HOME_DIR="${ANDROID_SIMULATOR_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-simulator}"
BIN_DIR="${ANDROID_SIMULATOR_BIN_DIR:-$HOME/.local/bin}"
VERSION="${1:-}"

say() { printf '==> %s\n' "$*" >&2; }
die() { printf 'error: %s\n' "$*" >&2; exit 1; }

command -v curl >/dev/null || die "curl is required"
command -v tar >/dev/null || die "tar is required"

if [[ -z "$VERSION" ]]; then
  # The newest published release: GitHub redirects releases/latest to its tag.
  latest="$(curl -fsSLo /dev/null -w '%{url_effective}' "https://github.com/$REPO/releases/latest")" \
    || die "could not reach github.com to find the newest release"
  VERSION="${latest##*/}"
fi
VERSION="${VERSION#v}"
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+([.-][A-Za-z0-9._-]+)?$ && "$VERSION" != *..* ]] \
  || die "not a release version: '$VERSION'"

target="$HOME_DIR/$VERSION"
if [[ -x "$target/bin/android-simulator" ]]; then
  say "android-simulator $VERSION is already installed"
else
  asset="android-simulator-$VERSION.tar.gz"
  url="https://github.com/$REPO/releases/download/v$VERSION/$asset"
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  say "downloading $url"
  curl -fSL --progress-bar -o "$tmp/$asset" "$url" || die "no $asset in release v$VERSION"
  mkdir -p "$tmp/unpacked"
  tar -xzf "$tmp/$asset" -C "$tmp/unpacked"
  unpacked="$(find "$tmp/unpacked" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
  [[ -x "$unpacked/bin/android-simulator" ]] || die "$asset has no bin/android-simulator"
  mkdir -p "$HOME_DIR"
  rm -rf "$target"
  mv "$unpacked" "$target"
fi

ln -sfn "$VERSION" "$HOME_DIR/current"
mkdir -p "$BIN_DIR"
ln -sfn "$HOME_DIR/current/bin/android-simulator" "$BIN_DIR/android-simulator"

# Keep only the version just installed.
for old in "$HOME_DIR"/*/; do
  old="${old%/}"
  [[ "$(basename "$old")" == "$VERSION" || "$(basename "$old")" == current ]] && continue
  [[ -x "$old/bin/android-simulator" ]] && rm -rf "$old"
done

say "installed android-simulator $VERSION: $BIN_DIR/android-simulator"
case ":$PATH:" in
  *":$BIN_DIR:"*) ;;
  *)
    say "add $BIN_DIR to your PATH (or invoke $BIN_DIR/android-simulator directly in non-interactive shells):"
    say "  export PATH=\"$BIN_DIR:\$PATH\""
    ;;
esac
say "update with: android-simulator self-update"
say "for an agent: register the stdio MCP server \`android-simulator mcp serve\`"
