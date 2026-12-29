#!/usr/bin/env bash
# Builds the apksim that `--backend aglose` runs from source, so that work in our fork can be tried here before it is
# in a Linux build of the fork (AgloseInstall). Prints the launcher's path, and nothing else, on standard output:
#
#   export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
#   android-simulator app.apk --backend aglose
#
# Usage: scripts/aglose-source-build.sh [COMMIT | BRANCH | DIR]
#   COMMIT, BRANCH  of github.com/yschimke/apksim (default: main). A commit is built once and kept.
#   DIR             a checkout of apksim, as it is there with uncommitted changes. Built each time.
#
# It starts from the pinned Linux build, downloaded if it is not here yet, and replaces what the source makes: the
# runtime, the launcher and its scripts, the plugins and, where they changed, the native libraries and the Wear tile
# host, which draws tiles and watch faces. Kept from the pinned build: the third-party libraries, the Java runtime and
# FFmpeg's and the media encoders' libraries. It says so when the source wants another version of the libraries.
#
# It needs about 250 MB for the framework once and 150 MB for each build. Remove a build by deleting its folder.
#
# Needs git, curl, unzip, python3, gcc and a JDK 22 or later in APKSIM_JDK or JAVA_HOME; for native changes also Expat's headers
# (and WebKitGTK's for WebView's library: libwebkit2gtk-4.1-dev and libxtst-dev, else the pinned build's stays),
# and for a changed tile host the Android SDK in ANDROID_HOME and a JDK for Gradle (17 to 25) in JAVA_HOME. Without the SDK the
# pinned build's is kept.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
REPO=https://github.com/yschimke/apksim
CACHE="${XDG_CACHE_HOME:-$HOME/.cache}/composeai/simulator/aglose-apksim"
WHAT="${1:-main}"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
say() { echo "aglose-source-build: $*" >&2; }
fail() { say "$*"; exit 1; }
[[ $# -le 1 && "$WHAT" != -* ]] || fail "usage: aglose-source-build.sh [COMMIT | BRANCH | DIR]"
[[ "$(uname -s)" == Linux ]] || fail "only for Linux; on a Mac build apksim in its own checkout and name that launcher"

JDK="${APKSIM_JDK:-${JAVA_HOME:-}}"
[[ -x "$JDK/bin/javac" ]] || fail "no JDK: set APKSIM_JDK to a JDK 22 or later"
MAJOR="$(sed -n 's/^JAVA_VERSION="\([0-9]*\).*/\1/p' "$JDK/release")"
[[ "${MAJOR:-0}" -ge 22 ]] || fail "$JDK is Java ${MAJOR:-?}: set APKSIM_JDK to a JDK 22 or later"
export APKSIM_JDK="$JDK"
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS  # what they print would end up in the output of the tools below

# The pinned build, as AgloseInstall has it.
INSTALL="$ROOT/simulator/cli/src/main/kotlin/ee/schimke/composeai/cli/simulator/aglose/AgloseInstall.kt"
VERSION="$(sed -n 's/.*const val VERSION = "\(.*\)"/\1/p' "$INSTALL")"
case "$(uname -m)" in x86_64) ARCH=x64 ;; aarch64) ARCH=arm64 ;; *) fail "no Linux build for $(uname -m)" ;; esac
BASE="$CACHE/apksim-fork-$VERSION-linux-$ARCH"
SHA="$(grep -A1 "linux-$ARCH\"" "$INSTALL" | sed -n 's/.*"\([0-9a-f]\{64\}\)".*/\1/p')"
[[ -n "$VERSION" && -n "$SHA" ]] || fail "cannot read the pinned build from $INSTALL"
mkdir -p "$CACHE"
TMP="$(mktemp -d "$CACHE/.source-XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
if [[ ! -x "$BASE/apksim" ]]; then
  say "downloading the pinned build $VERSION"
  curl -fsSL -o "$TMP/base.tar.gz" "$REPO/releases/download/linux-$VERSION/$(basename "$BASE").tar.gz"
  echo "$SHA  $TMP/base.tar.gz" | sha256sum -c - >&2
  tar -xzf "$TMP/base.tar.gz" -C "$TMP"
  [[ -x "$BASE/apksim" ]] || mv -T "$TMP/$(basename "$BASE")" "$BASE"
  rm "$TMP/base.tar.gz"
fi

# The framework with its classes: an install has them only in work/runtime/android-all-flat.jar, which build.sh makes anew.
FRAMEWORK="$(basename "$BASE"/work/runtime/lib/android-all-instrumented-*.jar)"
if [[ ! -f "$CACHE/$FRAMEWORK" ]]; then
  V="${FRAMEWORK#android-all-instrumented-}"
  URL="https://repo1.maven.org/maven2/org/robolectric/android-all-instrumented/${V%.jar}/$FRAMEWORK"
  say "downloading the Android framework (240 MB, once)"
  curl -fsSL --retry 8 -o "$TMP/$FRAMEWORK" "$URL"
  echo "$(curl -fsSL --retry 8 "$URL.sha1")  $TMP/$FRAMEWORK" | sha1sum -c - >&2
  mv "$TMP/$FRAMEWORK" "$CACHE/$FRAMEWORK"
fi

# The source, in a folder of its own: a build writes into work/ beside it.
SRC="$TMP/src"
mkdir "$SRC"
if [[ -d "$WHAT" ]]; then
  GIT="$(cd "$WHAT" && git rev-parse --show-toplevel)"
  COMMIT="$(git -C "$GIT" rev-parse HEAD)"
  # A path that contains no work/, which holds apksim's own builds; one that was deleted is left out.
  (cd "$GIT" && git ls-files -z --cached --others --exclude-standard \
    | while IFS= read -r -d '' f; do if [[ -e "$f" ]]; then printf '%s\0' "$f"; fi; done \
    | tar --null -T - -cf -) | tar -xf - -C "$SRC"
  NAME="source-$(basename "$GIT")"
else
  GIT="$CACHE/source.git"
  [[ -d "$GIT" ]] || git init -q --bare "$GIT"
  git -C "$GIT" fetch -q --depth 1 "$REPO" "$WHAT" >&2 || fail "no commit or branch $WHAT in $REPO (a commit by its full SHA)"
  COMMIT="$(git -C "$GIT" rev-parse FETCH_HEAD)"
  NAME="source-${COMMIT:0:12}-on-$VERSION"
  # One made without the Android SDK may have an older tile host, so it is made again once there is an SDK.
  if [[ -x "$CACHE/$NAME/apksim" && ( -e "$CACHE/$NAME/work/tile-host-current" || ! -d "$SDK" ) ]]; then
    say "${COMMIT:0:12} is built already"
    echo "$CACHE/$NAME/apksim"
    exit 0
  fi
  git -C "$GIT" archive "$COMMIT" | tar -xf - -C "$SRC"
fi
say "building ${COMMIT:0:12} from $WHAT"

# What the pinned build was made from, to see what else than Java changed.
git -C "$GIT" fetch -q --depth 1 "$REPO" "refs/tags/linux-$VERSION" >&2
PINNED="$TMP/pinned"
mkdir "$PINNED"
git -C "$GIT" archive FETCH_HEAD native docker/Dockerfile build.gradle.kts wear-tile-host | tar -xf - -C "$PINNED"

# The pinned build once more, as links: every step below replaces a file rather than writing into it.
OUT="$TMP/out"
cp -al "$BASE" "$OUT"
ln -f "$CACHE/$FRAMEWORK" "$OUT/work/runtime/lib/$FRAMEWORK"
rm "$OUT/work/runtime/android-all-flat.jar"
ln -s "$OUT/work" "$SRC/work"

# build.sh without its first step, which makes work/runtime/lib from libraries the pinned build has only as made.
grep -q '"$ROOT/scripts/relocate-libs.java" "$ROOT/work/lib" "$ROOT/work/runtime/lib"' "$SRC/scripts/build.sh" \
  || fail "apksim's scripts/build.sh has changed: this script has to follow"
sed -i '/-cp "$(ls "$ROOT"\/work\/lib\/asm\*.jar/d; /"$ROOT\/scripts\/relocate-libs.java"/d' "$SRC/scripts/build.sh"
diff -q "$PINNED/build.gradle.kts" "$SRC/build.gradle.kts" >/dev/null \
  || say "warning: build.gradle.kts changed since the pinned build, whose third-party libraries this uses"
"$SRC/scripts/build.sh" >&2
for p in "$SRC"/plugins/*/META-INF/apksim-plugin.properties; do
  if [[ -f "$p" ]]; then "$SRC/scripts/build-plugin.sh" "$(basename "$(dirname "$(dirname "$p")")")" >&2; fi
done

if ! diff -rq "$PINNED/native" "$SRC/native" >/dev/null || ! diff -q "$PINNED/docker/Dockerfile" "$SRC/docker/Dockerfile" >/dev/null; then
  say "native/ or its build changed: compiling the native libraries"
  # The gcc commands of the image's build, each a command of its own once its lines are joined.
  WEBVIEW=()
  if pkg-config --exists webkit2gtk-4.1 xtst 2>/dev/null; then
    WEBVIEW=(webview)
  else
    say "warning: no headers of WebKitGTK (libwebkit2gtk-4.1-dev, libxtst-dev): WebView's library stays the pinned build's"
  fi
  python3 - "$SRC/docker/Dockerfile" "$OUT/work/runtime" "${WEBVIEW[@]}" > "$TMP/native.sh" <<'PY'
import re, sys
text = open(sys.argv[1]).read()
step = next(s for s in re.split(r"(?m)^RUN ", text) if "libelfloader.so native/elfloader.c" in s)
step = re.sub(r"(?m)^\s*#.*\n", "", step).replace("\\\n", " ")
wanted = {"libelfloader.so", "librawslot.so", "libheaptrim.so", "libdevicepaths.so", "libexpatparser.so", "libstandby.so", "apksim-client"}
# A WebView's pages are WebKitGTK's: compiled only where its headers are.
if len(sys.argv) > 3:
    wanted |= {"libwebview.so", "webview-ext/libwebview_ext.so"}
made = set()
for command in re.split(r"&&|;", step):
    out = re.search(r"-o /opt/apksim/work/runtime/(\S+)", command)
    if out and out[1] in wanted:
        made.add(out[1])
        print(command.replace(out[0], f'-o "$NEW/{out[1]}"').strip(), "-w")
        print(f'mv -f "$NEW/{out[1]}" "{sys.argv[2]}/{out[1]}"')
if made != wanted:
    sys.exit(f"docker/Dockerfile no longer builds {sorted(wanted - made)} as this script reads it")
PY
  mkdir -p "$TMP/new/webview-ext"
  (cd "$SRC" && JAVA_HOME="$JDK" NEW="$TMP/new" bash -e "$TMP/native.sh") >&2
fi

TILE_HOST=current
if ! diff -rq "$PINNED/wear-tile-host" "$SRC/wear-tile-host" >/dev/null; then
  if [[ -d "$SDK" ]]; then
    say "wear-tile-host/ changed: building it"
    "$SRC/scripts/build-tile-host.sh" >&2
  else
    TILE_HOST=
    say "warning: wear-tile-host/ changed and there is no Android SDK in ANDROID_HOME: tiles and watch faces may not be drawn"
  fi
fi

# The launcher and the scripts an install has.
cp --remove-destination "$SRC/apksim" "$OUT/apksim"
for f in "$OUT"/scripts/*; do
  if [[ -f "$SRC/scripts/$(basename "$f")" ]]; then cp --remove-destination "$SRC/scripts/$(basename "$f")" "$f"; fi
done
rm -rf "$OUT/work/classes" "$OUT/work/stubs" "$OUT/work/sources.txt" "$OUT"/work/exp-classes-*
if [[ -n "$TILE_HOST" ]]; then touch "$OUT/work/tile-host-current"; fi
rm "$OUT/work/release"  # it is a hard link too
echo "fork-${COMMIT:0:12}" > "$OUT/work/release"

rm -rf "${CACHE:?}/$NAME"
mv -T "$OUT" "$CACHE/$NAME"
say "built $CACHE/$NAME"
echo "$CACHE/$NAME/apksim"
