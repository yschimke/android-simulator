#!/usr/bin/env bash
# Builds the sim guest's base image: the root disk of the VM sim.coo.ee runs sim-run in, with
# everything this release's simulator needs and nothing a deployment decides. Run as root by
# release.yml, which attaches the result to the release as sim-guest-<version>.qcow2:
#
#   simulator/service/guest/build-image.sh VERSION SIMULATOR_SERVICE_TGZ ANDROID_SIMULATOR_TGZ OUT.qcow2
#
# Every download is checked against its pin in versions.env before it is used, and the image is
# assembled offline with virt-customize: the build host downloads Debian's packages, and neither the
# appliance that installs them nor the guest it makes has a network. What goes in:
#   - Debian 13 genericcloud, with OpenJDK 21, bubblewrap, socat, ffmpeg (the simulator's audio
#     codecs: MP3, AAC, FLAC, Opus, Vorbis), Mesa's EGL and OpenGL ES (the host GL that apps'
#     own native renderers, Unity's among them, draw through on llvmpipe) and WebKitGTK with Xvfb (the
#     pages of apps' WebViews on the apksim backend) from snapshot.debian.org at
#     DEBIAN_SNAPSHOT (so a rebuild installs the same versions), and no SSH server, cloud-init,
#     network configuration or root password;
#   - this release's simulator-service at /opt/simulator-service and android-simulator
#     distribution at /opt/android-simulator, the Android SDK platform's android.jar under
#     /opt/android-sdk, and Robolectric's android-all jars for ANDROID_ALL_SDKS at /opt/android-all,
#     so sim-run never needs to download anything;
#   - host builds of apps' native libraries (AndroidX sqlite-bundled's sqliteJni, graphics-path,
#     Ink, …) for linux-x86_64 at /opt/host-natives, from the host-natives index as of this
#     release's tag, and, when FLUTTER_ENGINE_REVISION is pinned, Flutter's Linux embedder engine
#     for that revision at /opt/host-natives/flutter/<revision>;
#   - our build of aglose's apksim at /opt/apksim, the one this release's `--backend aglose` uses,
#     for a deployment that sets SIM_AGLOSE_APKSIM to it;
#   - /etc/sim-guest-release, naming the release.
# What a deployment adds (sim-run's users, units and settings, the state disk's mount, sysctls, a
# DWF runtime) it adds to a copy, offline: yschimke/preview-coo-ee's deploy/sim/guest/build-image.sh.
#
# The image is written compressed (qcow2's own zstd compression, which qemu reads as it is) and
# moved into place only once complete.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
version=${1:?usage: build-image.sh VERSION SIMULATOR_SERVICE_TGZ ANDROID_SIMULATOR_TGZ OUT.qcow2}
service_tgz=${2:?usage: build-image.sh VERSION SIMULATOR_SERVICE_TGZ ANDROID_SIMULATOR_TGZ OUT.qcow2}
simulator_tgz=${3:?usage: build-image.sh VERSION SIMULATOR_SERVICE_TGZ ANDROID_SIMULATOR_TGZ OUT.qcow2}
dest=${4:?usage: build-image.sh VERSION SIMULATOR_SERVICE_TGZ ANDROID_SIMULATOR_TGZ OUT.qcow2}
# shellcheck source=versions.env
source "$here/versions.env"
for pin in DEBIAN_IMAGE_URL DEBIAN_IMAGE_SHA512 DEBIAN_SNAPSHOT TEMURIN_JRE_URL \
  TEMURIN_JRE_SHA256 ANDROID_PLATFORM_URL ANDROID_PLATFORM_SHA256 ANDROID_ALL_SDKS; do
  [[ -n ${!pin:-} ]] || { echo "build-image: $pin is not pinned in versions.env" >&2; exit 2; }
done
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] ||
  { echo "build-image: VERSION is a release version, such as 0.49.0" >&2; exit 2; }
[[ $DEBIAN_SNAPSHOT =~ ^[0-9]{8}T[0-9]{6}Z$ ]] ||
  { echo "build-image: DEBIAN_SNAPSHOT is a snapshot.debian.org time, YYYYMMDDTHHMMSSZ" >&2; exit 2; }
[[ $ANDROID_ALL_SDKS =~ ^[0-9]+(,[0-9]+)*$ ]] ||
  { echo "build-image: ANDROID_ALL_SDKS is a comma-separated list of API levels" >&2; exit 2; }
command -v virt-customize >/dev/null || { echo "build-image: needs libguestfs-tools" >&2; exit 2; }
command -v virt-resize >/dev/null || { echo "build-image: needs libguestfs-tools" >&2; exit 2; }
command -v virt-copy-out >/dev/null || { echo "build-image: needs libguestfs-tools" >&2; exit 2; }
command -v apt-get >/dev/null || { echo "build-image: needs apt-get (Debian's packages are downloaded on the host)" >&2; exit 2; }
command -v java >/dev/null || { echo "build-image: needs a JRE (simulator-service names the android-all jars)" >&2; exit 2; }

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
# Every download gives up on a stalled connection (under 10 KB/s for a minute) and retries, rather
# than hanging until the job's timeout, as a rate-limited Maven Central did to sim.coo.ee's own
# builds on 2026-12-08: a 429, then a connection that sent nothing for 45 minutes, every run.
dl() { # dl out url
  curl --fail --silent --show-error --location --proto '=https' --tlsv1.2 --connect-timeout 30 \
    --speed-limit 10240 --speed-time 60 --retry 3 --retry-delay 5 --retry-all-errors -o "$1" "$2"
}
fetch() { # url sha-tool expected out
  dl "$4" "$1"
  echo "$3  $4" | "$2" --check --quiet - ||
    { echo "build-image: $1 is not the pinned $2" >&2; exit 1; }
}
fetch "$DEBIAN_IMAGE_URL" sha512sum "$DEBIAN_IMAGE_SHA512" "$work/base.qcow2"
fetch "$TEMURIN_JRE_URL" sha256sum "$TEMURIN_JRE_SHA256" "$work/temurin-jre.tar.gz"
fetch "$ANDROID_PLATFORM_URL" sha256sum "$ANDROID_PLATFORM_SHA256" "$work/platform.zip"

mkdir -p "$work/opt/java" "$work/opt/simulator-service" "$work/opt/android-simulator" \
  "$work/opt/android-all" "$work/opt/android-sdk/platforms" "$work/platform"
tar -xzf "$work/temurin-jre.tar.gz" -C "$work/opt/java" --strip-components=1 \
  --no-same-owner --no-same-permissions
tar -xzf "$service_tgz" -C "$work/opt/simulator-service" --strip-components=1 \
  --no-same-owner --no-same-permissions
tar -xzf "$simulator_tgz" -C "$work/opt/android-simulator" --strip-components=1 \
  --no-same-owner --no-same-permissions
# The platform's android.jar, at ANDROID_HOME/platforms/android-<api>/ as the launcher looks for it.
unzip -q "$work/platform.zip" -d "$work/platform"
api=$(basename "$ANDROID_PLATFORM_URL" .zip); api=${api#platform-}; api=${api%%_*}
top=$(find "$work/platform" -mindepth 1 -maxdepth 1 -type d | head -1)
[[ -f $top/android.jar ]] || { echo "build-image: no android.jar in $ANDROID_PLATFORM_URL" >&2; exit 1; }
mv "$top" "$work/opt/android-sdk/platforms/android-$api"

# Robolectric's android-all jars for every listed API level, under the names this release's
# Robolectric looks for, from Maven Central. Central publishes only SHA-1s for them, so each
# level's SHA-256 is pinned as ANDROID_ALL_SHA256_<api> in versions.env: printed by every build,
# and refused unless it matches.
IFS=, read -ra android_all_sdks <<< "$ANDROID_ALL_SDKS"
missing_all_pins=()
for sdk in "${android_all_sdks[@]}"; do
  all=$("$work/opt/simulator-service/bin/simulator-service" --android-all-name "$work/opt/android-simulator" "$sdk")
  jar_version=${all#android-all-instrumented-}; jar_version=${jar_version%.jar}
  pin_var="ANDROID_ALL_SHA256_$sdk"
  expected=${!pin_var:-}
  out=$work/opt/android-all/$all
  # Google's mirror of Maven Central first: Central rate-limits CI runners (429). Central itself if
  # the mirror fails.
  path=org/robolectric/android-all-instrumented/$jar_version/$all
  dl "$out" "https://maven-central.storage-download.googleapis.com/maven2/$path" ||
    dl "$out" "https://repo1.maven.org/maven2/$path"
  got=$(sha256sum "$out" | cut -d' ' -f1)
  echo "build-image: API $sdk ($all) sha256 $got"
  if [[ -z $expected ]]; then
    missing_all_pins+=("$pin_var=$got")
  elif [[ $got != "$expected" ]]; then
    echo "build-image: $all is not the pinned $pin_var" >&2; exit 1
  fi
done
if (( ${#missing_all_pins[@]} )); then
  for pin in "${missing_all_pins[@]}"; do
    echo "build-image: pin $pin in simulator/service/guest/versions.env" >&2
  done
  exit 2
fi

# Host builds of apps' native libraries: a jail has no network to fetch them, and an app that loads
# one at startup (sqlite-bundled's sqliteJni) exits without it. android-simulator fills the
# directory itself, for the guest's platform, from the host-natives index as of this release's tag
# (so a rebuild takes the same builds), checking every build against the index's SHA-256 and
# failing the build on any it cannot provision. Flutter's Linux embedder engine for
# FLUTTER_ENGINE_REVISION goes in the same directory (<dir>/flutter/<revision>/): a Flutter debug
# APK built on that revision runs on it, through the distribution's lib-flutter shim. Flutter's
# storage publishes no checksum, so both files are checked against versions.env's pins.
mkdir -p "$work/opt/host-natives"
flutter_args=()
if [[ -n ${FLUTTER_ENGINE_REVISION:-} ]]; then
  for pin in FLUTTER_ENGINE_SHA256 FLUTTER_ICU_SHA256; do
    [[ -n ${!pin:-} ]] || { echo "build-image: $pin is not pinned in versions.env" >&2; exit 2; }
  done
  flutter_args=(--flutter-engine "$FLUTTER_ENGINE_REVISION")
fi
"$work/opt/android-simulator/bin/android-simulator" host-natives --dir "$work/opt/host-natives" \
  --platform linux-x86_64 --ref "v$version" "${flutter_args[@]}" >/dev/null
echo "build-image: host natives $(du -sh "$work/opt/host-natives" | cut -f1) at /opt/host-natives"
if (( ${#flutter_args[@]} )); then
  flutter_dir="$work/opt/host-natives/flutter/$FLUTTER_ENGINE_REVISION"
  echo "$FLUTTER_ENGINE_SHA256  $flutter_dir/libflutter_engine.so" | sha256sum -c --quiet - || {
    echo "build-image: Flutter engine $FLUTTER_ENGINE_REVISION does not match FLUTTER_ENGINE_SHA256" >&2
    exit 1
  }
  echo "$FLUTTER_ICU_SHA256  $flutter_dir/icudtl.dat" | sha256sum -c --quiet - || {
    echo "build-image: Flutter ICU data does not match FLUTTER_ICU_SHA256" >&2
    exit 1
  }
  echo "build-image: Flutter engine $FLUTTER_ENGINE_REVISION at /opt/host-natives/flutter"
fi

# The apksim that this release's `--backend aglose` was checked with. The command line tool pins it
# and refuses another SHA-256 (AgloseInstall.kt), so versions.env does not repeat it.
apksim=$(XDG_CACHE_HOME="$work/apksim-cache" \
  "$work/opt/android-simulator/bin/android-simulator" aglose-bridge --install)
[[ $apksim == "$work"/*/apksim && -x $apksim ]] ||
  { echo "build-image: no apksim was installed: $apksim" >&2; exit 1; }
mv "$(dirname "$apksim")" "$work/opt/apksim"
echo "build-image: apksim $(du -sh "$work/opt/apksim" | cut -f1) at /opt/apksim"

# Every package from the pinned snapshot, signed by Debian's archive keys as on the mirrors. A
# snapshot's Release files are past their Valid-Until by design; the pinned time is the point.
snapshot=https://snapshot.debian.org/archive
sources() { # sources KEYRING
  cat <<EOF
Types: deb
URIs: $snapshot/debian/$DEBIAN_SNAPSHOT/
Suites: trixie trixie-updates
Components: main
Signed-By: $1
Check-Valid-Until: no

Types: deb
URIs: $snapshot/debian-security/$DEBIAN_SNAPSHOT/
Suites: trixie-security
Components: main
Signed-By: $1
Check-Valid-Until: no
EOF
}
printf 'android-simulator %s\n' "$version" > "$work/sim-guest-release"

# Grow the root partition and filesystem offline with the disk: the android-all jars plus the JDK
# and simulator do not fit the base image's root, and nothing in the guest (no cloud-init) grows it
# on first boot. Debian's genericcloud root is partition 1.
qemu-img create -q -f qcow2 "$work/root.qcow2" 10G
virt-resize --quiet --expand /dev/sda1 "$work/base.qcow2" "$work/root.qcow2"

# Debian's packages, downloaded here by the host's apt-get against the guest's own package database
# and keyring, then installed in the appliance from its apt cache with no network: an appliance on
# GitHub's runners could not resolve snapshot.debian.org at all (v1.1.0's first two builds). The
# guest gets the same package lists the download used, so its apt-get resolves the same set.
packages=(ca-certificates fontconfig libfreetype6 bubblewrap socat ffmpeg libegl1 libegl-mesa0 libgles2)
# apksim shows a WebView's pages with WebKitGTK on an X server that nobody sees; GStreamer's FFmpeg
# plugin plays their H.264. Not the services WebKitGTK recommends (a name with a "-" is left out).
# .github/workflows/service-images.yml installs these two lists and shows a page.
packages+=(libwebkit2gtk-4.1-0 libxtst6 xvfb gstreamer1.0-libav geoclue-2.0- xdg-desktop-portal-gtk-)
mkdir -p "$work/guest" "$work/apt/etc/apt.conf.d" "$work/apt/etc/preferences.d" \
  "$work/apt/etc/sources.list.d" "$work/apt/state" "$work/sim-apt/lists/partial" \
  "$work/sim-apt/archives/partial"
virt-copy-out -a "$work/root.qcow2" /var/lib/dpkg/status /usr/share/keyrings "$work/guest"
# Debian 13 ships its archive keyring as .pgp; earlier releases as .gpg.
keyring=
for name in debian-archive-keyring.pgp debian-archive-keyring.gpg; do
  [[ -f $work/guest/keyrings/$name && ! -L $work/guest/keyrings/$name ]] && { keyring=$name; break; }
done
[[ -n $keyring ]] || { echo "build-image: the base image has no Debian archive keyring" >&2; exit 1; }
sources "$work/guest/keyrings/$keyring" > "$work/apt/etc/sources.list.d/debian.sources"
sources "/usr/share/keyrings/$keyring" > "$work/debian.sources"
# APT_CONFIG is read before the host's own apt.conf.d, and points apt-get away from all of it.
cat > "$work/apt/apt.conf" <<EOF
Dir::Etc "$work/apt/etc/";
Dir::Etc::Parts "$work/apt/etc/apt.conf.d/";
Dir::Etc::SourceList "/dev/null";
Dir::Etc::SourceParts "$work/apt/etc/sources.list.d/";
Dir::Etc::Preferences "/dev/null";
Dir::Etc::PreferencesParts "$work/apt/etc/preferences.d/";
Dir::State "$work/apt/state/";
Dir::State::status "$work/guest/status";
Dir::State::Lists "$work/sim-apt/lists/";
Dir::Cache "$work/apt/state/";
Dir::Cache::Archives "$work/sim-apt/archives/";
APT::Architecture "amd64";
APT::Architectures "amd64";
APT::Install-Recommends "true";
APT::Sandbox::User "root";
Debug::NoLocking "true";
Acquire::Retries "3";
EOF
APT_CONFIG=$work/apt/apt.conf apt-get -q update
APT_CONFIG=$work/apt/apt.conf apt-get -q -y --download-only install "${packages[@]}"
echo "build-image: $(find "$work/sim-apt/archives" -maxdepth 1 -name '*.deb' | wc -l) packages downloaded"

virt-customize -a "$work/root.qcow2" --no-network \
  --upload "$work/debian.sources:/etc/apt/sources.list.d/debian.sources" \
  --copy-in "$work/sim-apt:/var/tmp" \
  --run-command "mkdir -p /var/lib/apt/lists/partial /var/cache/apt/archives/partial && find /var/tmp/sim-apt/lists -maxdepth 1 -type f -name '*_*' -exec cp -t /var/lib/apt/lists {} + && find /var/tmp/sim-apt/archives -maxdepth 1 -name '*.deb' -exec mv -t /var/cache/apt/archives {} + && rm -rf /var/tmp/sim-apt && DEBIAN_FRONTEND=noninteractive apt-get -q -y --no-download -o Dpkg::Options::=--force-confnew install ${packages[*]}" \
  --uninstall cloud-init,openssh-server,unattended-upgrades \
  --run-command 'systemctl mask systemd-networkd.service systemd-resolved.service networking.service ssh.service getty@tty1.service || true' \
  --run-command 'apt-get clean' \
  --copy-in "$work/opt/java:/opt" \
  --run-command 'ln -sf /opt/java/bin/java /usr/bin/java' \
  --copy-in "$work/opt/simulator-service:/opt" \
  --copy-in "$work/opt/android-simulator:/opt" \
  --copy-in "$work/opt/android-all:/opt" \
  --copy-in "$work/opt/android-sdk:/opt" \
  --copy-in "$work/opt/host-natives:/opt" \
  --copy-in "$work/opt/apksim:/opt" \
  --run-command 'ANDROID_HOME=/opt/android-sdk COMPOSE_PREVIEW_ROBOLECTRIC_DEPS_DIR=/opt/android-all /opt/android-simulator/bin/android-simulator --flatten-framework --java /opt/java/bin/java --sdk 37 --flat-out /opt/android-simulator/android-all-flat-37.jar' \
  --run-command 'ANDROID_HOME=/opt/android-sdk COMPOSE_PREVIEW_ROBOLECTRIC_DEPS_DIR=/opt/android-all /opt/android-simulator/bin/android-simulator --train-aot --java /opt/java/bin/java --sdk 37 --max-heap 1536m --aot-out /opt/android-simulator/simulator-jdk24.aot && rm -f /opt/android-simulator/simulator-jdk24.aot.lock' \
  --run-command 'chown -R root:root /opt/java /opt/simulator-service /opt/android-simulator /opt/android-all /opt/android-sdk /opt/host-natives /opt/apksim && chmod -R a+rX,go-w /opt' \
  --upload "$work/sim-guest-release:/etc/sim-guest-release" \
  --run-command 'passwd --lock root'
# Free space the build left behind reads back as zeros and compresses to nothing.
virt-sparsify --quiet --in-place "$work/root.qcow2"
qemu-img convert -c -o compression_type=zstd -O qcow2 "$work/root.qcow2" "$dest.new"
chmod 0644 "$dest.new"
mv "$dest.new" "$dest"
echo "build-image: wrote $dest ($(du -h "$dest" | cut -f1))"
