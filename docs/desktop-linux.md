# android-simulator on Linux

Three ways to install the CLI; each puts `android-simulator` on the `PATH`. Every one also needs an
Android SDK platform for the simulator's `android.jar`, which none of them carries (the SDK's
license does not allow it). It is found in a build's `local.properties`, then `ANDROID_HOME` (or
`ANDROID_SDK_ROOT`), then Android Studio's `~/Android/Sdk`. Without Android Studio, Google's
command-line tools install the one platform it needs there:

```sh
sdkmanager --sdk_root="$HOME/Android/Sdk" "platforms;android-36"
```

## Debian and Ubuntu: the .deb

```sh
sudo apt install ./android-simulator-<version>-linux-x64.deb
```

It installs into `/opt/android-simulator` with its own Java 21 (the simulator runs on it too), and
links `/usr/bin/android-simulator`. It recommends `bubblewrap`, so `apt` installs that too: `--desktop`
runs the app in a bubblewrap sandbox when it can ([the sandbox](SIMULATOR.md)). So it does WebKitGTK,
Xvfb and a codec plugin, which show [the pages of WebViews](SIMULATOR.md#apksim-the-default-on-linux-and-macs);
`--no-install-recommends` leaves all of these out. `sudo apt remove
android-simulator` removes the package and the link. It is built by
jpackage on Ubuntu (`.github/workflows/desktop-package.yml`), so its dependencies are Ubuntu's
package names; on another Debian release, `apt` says if one is missing.

## Arch Linux: the pacman repository

Releases publish `android-simulator-bin` to a pacman repository kept as the assets of this
repository's `pacman-repo` release (`.github/workflows/arch-packages.yml`). Add it to
`/etc/pacman.conf`:

```ini
[android-simulator]
SigLevel = Optional TrustAll
Server = https://github.com/yschimke/android-simulator/releases/download/pacman-repo
```

and install it:

```sh
sudo pacman -Sy android-simulator-bin
```

`pacman -Syu` updates it with each release. The packages are not signed (`SigLevel = Optional`);
pacman checks them against the database's checksums, both served from GitHub over HTTPS.

The package repackages the release tarball into `/opt/android-simulator` with a
`/usr/bin/android-simulator` link, and runs on the system's Java (`java-runtime>=21`, for example
`jre21-openjdk`), so it is much smaller than the `.deb`. Its source is
[`packaging/aur/android-simulator-bin/PKGBUILD`](../packaging/aur/android-simulator-bin/PKGBUILD);
to build it by hand, set `pkgver` and `sha256sums` for a release and run `makepkg -si`.

## Anywhere: the tarball

```sh
tar xzf android-simulator-<version>.tar.gz
android-simulator-<version>/bin/android-simulator --help
```

It runs on the Java it finds (`JAVA_HOME`, else `java` on the `PATH`), which must be 21 or later for
the simulator (or name one with `COMPOSE_PREVIEW_SIMULATOR_JAVA`).

## Apps as desktop apps

With any of these, `android-simulator desktop install app.apk` adds the app to the desktop's menu
with its own name and icon, and the dock groups its window under that entry
([`SIMULATOR.md`](SIMULATOR.md#installing-an-app)). Installed from the `.deb`, the entry runs
`/opt/android-simulator/bin/android-simulator`; from the tarball or the Arch package, the start
script it was installed with.

## Fractional scaling (125%, 150%)

Java's X11 toolkit scales windows only by a whole number, so on a 125% or 150% desktop it would
draw everything at 100%: small menus and text. `android-simulator` reads the desktop's scale from
`Xft.dpi` (`xrdb -query`; GNOME and KDE publish it), hands Java the whole number and makes up the
rest itself: Swing's menu and dialog fonts, the Compose windows' density (device window, logcat,
controls) and the device window's starting zoom are all enlarged by the fraction left over.

- `ANDROID_SIMULATOR_UI_SCALE=1.5` sets the scale when the desktop reports none or the wrong one;
  `1` turns this off.
- A scale you set yourself wins: `GDK_SCALE`, `J2D_UISCALE` or `-Dsun.java2d.uiScale` leave Java
  and the windows as they are.
- The desk clock and the glasses window keep their own sizes, as the device they stand for does.

| | 100% | 150% |
|---|---|---|
| Device window | ![device at 100%](design/evidence/linux-ui-scale/device-before.png) | ![device at 150%](design/evidence/linux-ui-scale/device-after-150.png) |
