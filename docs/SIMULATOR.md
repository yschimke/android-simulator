# Running an APK in the simulator

> The user-facing guide — what the simulator can test and where its gaps are — is the
> [simulator site](https://preview.coo.ee/start/simulator/) (source: `site/simulator/`). This file
> is the full reference.

`android-simulator <app.apk>` (also reachable as `compose-preview android-simulator` or
`compose-preview launch`, deprecated aliases that take the same flags) runs an Android app in a simulator: a desktop
window showing the app, driven by mouse and keyboard, or — with `--control stdio` — a JSON-lines
control channel an agent drives instead. No emulator, no device, no `adb`.

**What the app runs on.** On Linux (x86-64 and arm64) and Apple silicon Macs an app runs on [apksim](#apksim-the-default-on-linux-and-macs);
elsewhere, and for a launch that apksim has no answer to, on this repository's own simulator over
Robolectric, which most of this file describes. `--backend robolectric` picks the second for one
launch, `ANDROID_SIMULATOR_BACKEND=robolectric` for all.

```
android-simulator app-debug.apk                               # a window
android-simulator app-debug.apk --control stdio               # the agent, no window
android-simulator app-debug.apk --control stdio --window      # a window an agent drives
android-simulator app-debug.apk --prepare                     # convert and cache only
android-simulator phone.apk --pair wear.apk --control stdio   # a phone and its watch, paired
android-simulator app-debug.apk --display 1280x720,name=TV    # with an external display
android-simulator app-debug.apk --launcher                    # over a home screen, with widgets
android-simulator --form-factor wear                          # no app: a watch face, nothing installed
android-simulator --watchface wf.apk --install comp.apk       # a WFF watch face and its complication app
android-simulator wf.apk --scenario scenario.jsonl            # scripted scenario run with screenshots + assertions
android-simulator --adb                                       # a device adb and Android Studio see
android-simulator agent.apk --install app.apk --control stdio # two apps on one device
android-simulator app-debug.apk --screen-lock --control stdio # with a screen lock: cloud backup, restore keys
android-simulator app-debug.apk --browser script --control stdio # links wait for the agent's answer
android-simulator app-debug.apk --browser host --control stdio   # links open in the host's Chromium
android-simulator app-debug.apk --browser none --control stdio   # links are handoff events only
android-simulator app-debug.apk --asset-links enforce --control stdio # a restore key needs its rp.id's asset links
```

With `--control stdio` there is no window, so an agent's runs do not open one over a person's
work; add `--window` and a person can watch the agent work: every tap
the agent sends is drawn as a ring (filled for a long press), every swipe as a trail, and the
command along the bottom of the window and in its title. The overlay lives on the Swing window's
glass pane, not in the Android display, so the agent's own screenshots never contain it, and the
person's clicks still reach the app. `--hide-agent` turns it off. `--headless` is the default with `--control stdio`, and
when there is no display, as in CI or a cloud sandbox: the simulator's JVM is started without
`DISPLAY`, since Robolectric opens a window whenever one is set.

**Zoom.** The window, and each secondary display's, is resizable: dragging its edge fits the
display to the window, letterboxed. ⌘ `=` / `-` / `0` (Ctrl on Linux and Windows), or the
window's View menu, zoom in, out and back to one device pixel per point; View → Fit to Screen
fits it to the screen. A display bigger than the screen starts fitted to 85% of it, and every
window is kept on its screen, its title bar and View menu first, so it can always be moved,
closed and zoomed out; a secondary display opens fitted into the room beside the phone. The
window goes behind others like any window; View → Keep on Top floats it above them. Tools opens
the [network](#inspecting-traffic) and [layout](#inspecting-layout) inspectors. Only the
picture scales: clicks are mapped back to device pixels, and `screenshot`, `hierarchy` bounds and
the control channel's coordinates stay in device pixels. The `zoom` command does the same from the
control channel.

![The 540×960 display at 92% (fitted to a 1000-point screen), 50% and 150%](design/evidence/simulator-launch/window-zoom.png)

![A 1233×2673 phone at 31% and a 1920×1080 TV display beside it, both fitted on a 1600×1000 screen](design/evidence/simulator-launch/window-fit.png)

It needs Java 21+ for the simulator JVM (`--java <jdk>`, or `COMPOSE_PREVIEW_SIMULATOR_JAVA`; the
CLI itself still runs on 17) and an Android SDK platform's `android.jar` (`ANDROID_HOME`, or
`local.properties` `sdk.dir`).

## The simulator, an emulator or a device

| Use | When |
| --- | --- |
| **The simulator** | An agent or CI needs a Compose or View app running in seconds, with no KVM, GPU or emulator image: in a cloud sandbox, a container, a laptop on battery. Scripted device state (a paired watch, Bluetooth peripherals, network modes, permissions, Play services answers, Firebase) and checks that read the hierarchy and take screenshots. |
| **An emulator** | Pixel-exact rendering, GPU, camera or media pipelines, native code with no [host build](#constraints), Unity apps built only for ARM, React Native or Flutter apps off Linux x86_64 or Flutter release builds (`--blockers` names them), real Play services, or behaviour the system enforces (Doze, process death, recents). |
| **A device** | Performance, sensors, radios, push delivery, and anything the hardware decides. |

The simulator is not an emulator: it runs the app's classes on the host JVM over Robolectric's
Android, with the system around them simulated. What that leaves out is in
[Constraints](#constraints).

### The apksim backend (experimental)

The Android CLI (1.1 and later) carries an experimental `android apksim`: the real AOSP framework
(API 37) on a host build of ART, with system services faked in one process, on macOS arm64 and
Linux x86_64. It installs and runs an APK's own dex with no conversion, so a plain phone app is
idle in under a second where the simulator's first launch converts its classes first. It has none
of what this document describes beyond that: no Play services, form factors, system UI, scripted
device state, findings or reload.

`simulator_launch` with `backend: "apksim"` runs the app there, through `android-simulator
apksim-bridge <apk>`, which speaks [the control channel](#the-control-channel) over apksim's own
commands. It takes `apk`, `headless`, `formFactor` (as apksim's profile: phone, wear, tv, car as
`auto`) and `fresh`, and refuses the other launch arguments. These commands are mapped: `info`,
`ping`, `screenshot`, `hierarchy`, `find`, `tap` and `longPress` (by point or
[selector](#the-control-channel)), `touch` (one finger), `scroll`, `swipe`, `key`, `back`, `text`,
`rotate`, `resize`, `display`, `uimode`, `location`, `startActivity`, `broadcast`, `forceStop`,
`logcat`, `wait` (`until: still`, or `ms`) and `quit`; `{"cmd":"apksim","args":[...]}` runs any
`android apksim` subcommand (`dumpsys`, `am`, `ctl <instance> ...`). `restart` starts the app again
in its instance, keeping its data unless `keepData` is false, about 2 s. The bridge ends when the app
does, unless it was started with `--keep-alive`: then it reports the `exit` and waits for a `restart`
(or `quit`), as `crawl` needs when Back finishes the last activity. With `--relaunch` it starts the
app again itself, its data kept. Any other command, and any field a
mapped command cannot honour here (another display, `startActivity`'s `forceStop`, `screenshot`'s
`vision`), answers an error naming the backend. The app's log is `simulator_logs`'.

**What a backend can do.** A backend's `ready` event may carry `capabilities`:
`{"commands": [...], "limits": [...]}`. `commands` are the control commands it answers, and `limits`
say in words what it lacks. `apksim-bridge` lists the commands that the installed Android CLI's engine
has, so an older one offers fewer. A client offers only those commands. A backend that sends no
`capabilities`, as this simulator, answers the whole control channel. All that a backend must do is
start an APK and answer `screenshot`.

A server can offer it too: see [Other backends](SIMULATOR_SERVICE.md#other-backends).

apksim checks APK signatures as a device does (a debug build is signed). Commands go over the
control socket that apksim's engine serves for the app (`~/.apksim/run/<instance>/control.sock`,
the one `android apksim` itself talks to): a tap or key takes about 2 ms, a hierarchy about 50 ms
and a screenshot about 150 ms. The `ready` event and `info` say which `transport` is in use. That
socket is undocumented, so when it is missing or a command cannot be sent the bridge falls back to
one `android apksim` invocation per command, about 0.6 s each; `--transport cli` (or
`ANDROID_SIMULATOR_APKSIM_TRANSPORT=cli`) always does. `android` is found on `PATH`, or
`ANDROID_SIMULATOR_APKSIM_ANDROID` names it; the first launch downloads apksim's pack (about
320 MB).

### The adb backend (experimental)

`--backend adb` runs the app on a real Android that adb reaches: an emulator, a phone, a watch or
TV, or [Waydroid](https://waydro.id). It uses only adb and the device's own shell, so nothing else
is installed there:

```sh
android-simulator app.apk --backend adb --serial emulator-5554 --control stdio
```

`simulator_launch` takes the same with `backend: "adb"`, `apk`, `serial`, `fresh` and `uninstall`.
Without `--serial` it is `ANDROID_SERIAL`, or the only device attached; with several it refuses to
pick one. It waits for the device to boot (up to 3 minutes), wakes the screen, installs the APK over
the version there and starts its launcher activity. `--fresh` clears the app's data first. At the
end it stops the app and puts back the rotation, size and night mode it changed; `--uninstall` also
removes the app, unless the device had it before. The simulator's other options are refused.

The commands are `info`, `ping`, `screenshot`, `hierarchy`, `find`, `tap`, `longPress`, `touch` (one
finger, API 30 and later), `swipe`, `key`, `back`, `text`, `rotate`, `resize`, `display`, `uimode`
(API 29 and later), `permissions` (`grant`, `deny`), `startActivity`, `broadcast`, `forceStop`,
`logcat` (the app's own lines), `wait`, `restart` and `quit`; `{"cmd":"adb","args":[...]}` runs any
other adb command. `text` types ASCII only, as Android's `input` does. Each command is one run of
adb, and the UI tree is `uiautomator dump`'s, which waits for the screen to be idle: an app that
never stops animating has none.

Where the device opens apps in windows, as Waydroid can, the bridge sizes the app's window to the
screen, again after each `rotate`, `resize`, `restart` and `startActivity`, and the `limits` say so.
`rotate` to `landscape` or `portrait` is relative to how the screen is made: a screen that is wide
to begin with is `landscape` at 0.

On Waydroid, connect with `adb connect <its address>:5555`, and set its property
`persist.waydroid.suspend` to `false`: otherwise it freezes, adb with it, when its screen sleeps. Its
official images are Android 13 for x86, with no ARM translation, so an app with native libraries
needs x86 ones.

**Mixing backends.** In a multi-device launch, `--backend <device>=apksim` runs that device on
apksim while the others stay in this simulator, all on one control channel: commands carry
`"device"` as for any other launch. The first device stays in this simulator, and an apksim device
runs exactly one app, started at launch. It gets apksim's profile for its form factor, found as for any
device (a `watch` is a watch, `tv` a TV, `car` a car, otherwise the APK's): phone, wear, tv or
auto. apksim has no glasses or XR profile, so those devices are refused.
An apksim device joins no device bus: it does not see the other
devices' broadcasts or providers. In a Wear pairing (a watch and another device) it can join the
Wearable Data Layer, but only with `--experimental`; without it such a launch is refused (see
[Pairing across backends](#pairing-across-backends-experimental)). `restart` works on an apksim device: by default the app keeps its data, which stays in its
named apksim instance, and with `clearData` it starts fresh, as every launch does. `restore` from a
backup set is refused on an apksim device. `wait` `until: still` compares screenshots, about
0.25 s apart over the socket, so it settles more coarsely than the simulator's. A `swipe` with
`holdMs` is a drag of `down`, a pause and five `move`s.

```sh
android-simulator --app phone:app.apk --app tablet:other.apk --backend tablet=apksim --control stdio
```

**Pairing across backends (experimental).** `--experimental` lets an apksim device join the
launch's Wearable Data Layer as a Robolectric device does, so a phone and a watch pair across the
two backends: messages, data items and the rest of `wear-datalayer/1` go through the launch's own
`DataLayerHub`.

> **Experimental: do not rely on it.** It works through undocumented apksim internals, and may
> break on any `android update`. Those internals are the launcher's `--set` keys `classpath`,
> `main_class` and `sysprop`, droidsim's `com.droidsim.Bootstrap.main`, and the framework's
> `ActivityManager` singleton and `DexPathList`. The launch prints a warning saying so.

```sh
# A Robolectric phone and an apksim watch
android-simulator phone.apk --pair watch.apk --backend watch=apksim --experimental --control stdio
# An apksim phone and a Robolectric watch (the first device stays in this simulator)
android-simulator watch.apk --app phone:phone.apk --backend phone=apksim --experimental --control stdio
```

Without `--experimental`, a launch that pairs an apksim device with a watch, or puts an apksim
watch beside another device, fails with an error naming the flag. `simulator_launch` takes the same
choice as `pairBackend: "apksim"` (the `pair` APK's watch on apksim) with `experimental: true`.
`scripts/apksim_pair_e2e.py` runs the datalayer sample pair either way round and checks that the
phone's message and data item reach the watch.

How it works:

- **The shim.** `apksim-bridge` runs the app with `lib-apksim/apksim-peer.jar`
  (`:simulator-apksim-peer`) as droidsim's `main_class`. Before droidsim boots, the jar puts a proxy
  into the app's `ActivityManager`.
- **The app's Play services.** When the app attaches, the proxy puts the jar's dex ahead of the
  app's own classes. The app's `com.google.android.gms.wearable.Wearable` is then the simulator's.
  It hands out the same `DataLayer` clients as the Robolectric simulator's `ShadowWearable`, built
  from the same sources, and those link against the app's own Play services.
- **What it doesn't do yet.** The app's other cross-app calls (services, providers, broadcasts,
  activities of other packages) are still droidsim's, which refuses them. `GoogleApiAvailability`
  is the app's own, and so reports no Play services. The watch's companion flows (remote auth,
  phone-side activities) are not on apksim.
- **Early loads.** An app that loads `Wearable` before its first activity, from its `Application`
  for example, keeps Play services' own and pairs with nothing.

**Comparing backends.** `android-simulator compare <app.apk> [--steps steps.jsonl] [--out dir]`
runs the APK on both backends at the same display: apksim first, and this simulator with
qualifiers matching apksim's dp size and density. It sends each step (one control-channel command
a line, as `{"cmd":"tap","text":"Photos"}`) to both, and after the launch and each step captures
both screens and their UI text. `<out>/index.html` shows them side by side with a difference image,
and `report.json` lists each capture's pixel difference, text on one screen only, and commands that
failed on one backend only. It exits 1 when any capture differs by more than `--threshold` (2% of
the pixels by default). A difference means one of them is wrong, most often a shadow here. Some
differences are expected: apksim exits when its last activity finishes, so `back` from the first
screen leaves it with no screenshot. `--with aglose` compares with the backend below instead.

### apksim, the default on Linux and Macs

[aglose/apksim](https://github.com/aglose/apksim) shares its name with the Android CLI's and nothing else: Robolectric's framework in one process,
with a renderer and a DEX translator of its own. `android-simulator aglose-bridge <apk>` runs the
APK there through that project's JVM client and speaks the control channel. An ordinary launch on
Linux or an Apple silicon Mac does the same, and `--backend aglose` asks for it by name:

```sh
android-simulator app.apk                                    # in the simulator's own desktop window
android-simulator app.apk --control stdio                    # or `start`, or MCP's simulator_launch
android-simulator app.apk --backend aglose                   # refused, not moved, if apksim can't run it
android-simulator app.apk --backend robolectric              # this repository's own simulator
android-simulator compare app.apk --with aglose --steps steps.jsonl
export ANDROID_SIMULATOR_BACKEND=robolectric                 # for every launch that names none
```

What to know of the default:

- `info` and `ready` have `"backend": "aglose"` on it, and no `backend` on Robolectric.
- **A launch that apksim cannot run** goes to Robolectric, with a line on stderr that says why: another
  API level than 37, several devices but a phone and [its watch](#a-paired-phone-and-watch), `--instrument`, an option that is not in
  the list below, a [scenario](#scenarios) with golden images, a step it lacks or a `waitFor: { screen: … }`,
  or a download that failed. `--backend aglose` refuses such a launch instead.
- **A command that apksim lacks** fails and says so, with `--backend robolectric` as the way out. `ready`
  lists the ones it has. These are not there: `appSettings`, `appfunctions`, `assistant`, `bindService`,
  `capture`, `data`, `displayList`, `displays`, `downloads`, `inspector`,
  `navigation`, `networkSecurity`, `palm`, `pcap`, `playServices`, `roles`, `serviceStubs`, `shortcut`,
  `shortcuts`, `speech`, `splash`, `split`, `tilt`, `unbindService`, `usb`, `webview`, `wifi`, `zoom`.
- **The [control panels](#control-panels) are there with what apksim can do**: `controls` lists the
  same panels as the simulator's own, less the controls that apksim has nothing for (a display name in
  `gms-auth`, a map's tilt). `location` is on every device, `widgets` for an app that has some, `whs` on a
  watch, `tv-remote`, `car`, `glasses` and `xr` on theirs, and one for each Google service that the Play
  services plugin answers. Firebase, Health Connect, complications, watch faces, Wear widgets, other
  plugins' and an app's own panels are not there. Once a client has listed them they are read every second, so a
  value that changes in the app is an event up to a second later.
- **The first launch downloads** apksim's build, about 420 MB (350 on a Mac), once for a machine and each version.
  `android-simulator aglose-bridge --install` does it ahead of time; a fresh CI runner needs it in its
  cache (`~/.cache/composeai/simulator/aglose-apksim`), as the [install action](TESTING.md) does.
- **The screen without `--qualifiers`** is a phone of 822x1782 at density 2 (411x891 dp); Robolectric's is
  540x960. So screenshots differ from those taken before: golden images need the same backend each time.
- **An app that draws with OpenGL ES needs Mesa** on the machine, as it does on Robolectric:
  `apt-get install libegl1 libegl-mesa0 libgles2 libgl1-mesa-dri` on Debian and Ubuntu. Without it the
  app runs and the surface stays empty.
- **On a Mac OpenGL ES is Google's ANGLE**, from the Android SDK's emulator or, without one, from this
  distribution's own build. `APKSIM_GLES_DIR` names another folder with `libEGL.dylib` and `libGLESv2.dylib`.
- `--desktop` is on apksim too on Linux, [except where an app would lose something](#a-desktop-app-on-apksim).
- **An app with no activity to start** is on Robolectric: a media app that a car's own player shows, or
  complications alone. An app of tiles alone starts at apksim's watch face, its tiles beside it.
- `check`, `compare`'s other side, `scenario` (the subcommand) and `shots` stay on Robolectric unless
  their own option says otherwise.

The launch options it takes are `--control stdio`, `--window`, `--headless`, `--form-factor` (phone,
wear, tv, xr, glimmer and car), `--qualifiers` (a width with a height, density, orientation, `night`, a language, a watch's `round` and `watch`),
`--screen-size` (rounded to whole dp: 1080x2400 at 420dpi is 1078x2399 there), `--device` (`foldable` is a Pixel 10 Pro Fold there, and `phone`, `tablet` and
`desktop` are apksim's own), `--location` (`lat,lng`, no city names), `--fingerprint`, `--model`,
`--anr-timeout`, `--findings`, `--findings-ignore`, `--strict-mode`, `--detect-leaks`, `--privacy-canaries`, `--state`, `--screen-reader`, `--debug`, `--debug-port`, `--font-scale`, `--one-process`, `--relaunch` (this backend's alone: an app that ends, or that Back leaves with no `--launcher`, opens again), `--cutout`, `--from-snapshot`, `--audio` and `--audio-record`, `--install` and `--apps`, on a phone and a watch `--launcher`, on a watch `--wear-renderers`, `--watchface` and `--dwf-runtime`,
`--network` (`wifi`, `cellular`, `offline`), `--inspect-network`, `--no-inspect-network`,
`--network-replay` (a HAR file), `--project` with `--module`, `--variant`, `--gradle-arg` and `--live`, and `--sdk 37`, the one API level it has. `--backend aglose` refuses any other by name.
`shots` takes the backend by [its own option](#golden-screenshots-of-many-screens-shots). [`--scenario`](#scenarios) runs there too, with its matrix, goldens and store screenshots; the step `browser` has nothing behind it there, and a `waitFor: { screen: … }` needs a fingerprint that this backend recorded. [`--state`](#device-state) sets the device up before the app's first screen (after its `Application.onCreate`; a car app, a watch face and an app under `--launcher` get it once they show), with every section whose command works there; a section or field that does not is refused by name at launch, and `configure` lists it as `skipped`. `screenReader` and `--screen-reader` are apksim's own reader, whose words and order can differ from this one's; `focus` goes by Tab on a TV too. `check --backend aglose` runs the common checks there, and with `--findings` the rules that it has an answer to; the others are skipped by name. [`privacy`](#privacy-and-data-safety-audit-android-simulator-privacy---privacy-canaries) audits an app there with `--backend aglose`. `scenario` and `compare`'s other side always use this simulator.
The app is not sandboxed, and starts with no data; when it ends, a control client can `restart` it.
[`--desktop`](#a-desktop-app-on-apksim) is the exception: there it is sandboxed and its data is kept.

[Live reload](#live-reload) there is simpler. `reload` and `--live` always have Gradle build the APK
(`assemble<Variant>`), and start the app again on it with its data kept, so `mode` is `apk` or `unchanged`. There is no hot swap, no
warm compile and no `--standby`, and with several apps the whole device starts again. After an edit to one file of apksim's test app that took about
7 seconds on Linux: 4 for Gradle, less than 3 for the app, whose unchanged classes apksim does not translate again. A reload's
`hotswap` and `compile` are accepted and change nothing. `update` works as here.

[Named snapshots](#named-snapshots) work there too. apksim keeps them in a layout of its own, so a
launch starts only from a snapshot that its own backend saved; `list` says which with `backend`. The app's keystore
keys are in them, and a `--state` document is not.
`backup` and `restore` work there as well. Android's own backup code picks the files, in the app's agent
where it has one. A set is in apksim's layout too, `excludedFiles` only counts what was left out, and Play services' data is
not in it.

`screenshot` takes `format` (`png`, `jpeg`, `h264`), `quality`, `key` and `ifNoneMatch` as here. A
viewer that polls with one of them is answered from apksim's shared live frames, which end 10 s
after it last asked. `touch` takes several fingers, but not the times and past places of `t` and
`history`: apksim times a touch as it comes.

An app's [other processes](#an-apps-other-processes) run there too, each an apksim of its own (about
190 MB) that starts when something first calls into it. Services, receivers and providers run in
the process they name; activities and jobs run in the app's default one, and the control channel has
only that one, `logcat` included.

[Several apps on one device](#a-directory-of-apps-started-when-needed) (`--install`, `--apps` beside an APK) run there too, each
in an apksim of its own that starts when it is opened or another app needs it. They start each other's activities, also for a result, bind services, use providers and send broadcasts. `foreground`, `"device":"phone/<package>"`, `info`'s
`onScreen` and `otherApps`, and the `foreground` and `appStarting` events are as here. What differs: every app gets the
launch's options, `restart`, `clearData`, `reload` and `update` are the whole device's (its first app is the one that the last two replace), `logcat` has all the apps' lines under one process ID, there is no home screen
(when the last app in front is left, commands fail until `foreground`), and `split`, `--home`, snapshots and `--debug` are not
there. The session ends with its first app.

A **`WebView`** there shows web addresses, pages the app gives it as text and pages in its own files, and
`hierarchy` lists what is on them. Pages use the app's network and share its `CookieManager`'s
cookies. WebKit draws them, not Chromium, so text can measure differently. JavaScript's `alert`,
`confirm` and `prompt` are answered as if the user had dismissed them, and no dialog is shown.

A Mac has WebKit. Linux needs WebKitGTK 4.1, `libXtst` and `Xvfb`, an X server that shows nothing;
for H.264 video also GStreamer's FFmpeg plugin. On Debian 13 and Ubuntu 24.04:

```sh
sudo apt-get install libwebkit2gtk-4.1-0 libxtst6 xvfb gstreamer1.0-libav
```

The `.deb` recommends them, so `apt` installs them with it. Without them a page fails with
`net::ERR_FAILED`, and the app's log names what is missing.

Both halves come from [releases of our fork](https://github.com/yschimke/apksim/releases). The
client is built in, pinned by the version catalog. apksim's own build (`AgloseInstall`; about
420 MB for Linux x86-64 and arm64, 350 MB for Apple silicon Macs) is downloaded on first use,
checked against its SHA-256 and kept in `~/.cache/composeai/simulator/aglose-apksim`;
`android-simulator aglose-bridge --install` fetches it ahead of time. There is none for an Intel
Mac. To run another build, name its launcher in
`ANDROID_SIMULATOR_AGLOSE_APKSIM`.

To try work in the fork before it is in one of those builds (Linux only), build a commit, a branch
or a checkout of it. That takes about a minute on top of the downloaded build, and a commit is built
once. Watch faces also need `ANDROID_HOME`, as the part of apksim that draws them is an APK:

```sh
export APKSIM_JDK=/path/to/jdk-24                            # a JDK 22 or later
export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
android-simulator app.apk --backend aglose
```

An app's first launch on a new build takes some seconds longer. The first source build also downloads
the Android framework with its classes (240 MB).

To build with another client, name its jar (`scripts/build-client.sh` in apksim makes it):
`-Pandroid-simulator.agloseClient=<apksim>/work/dist/apksim-launcher.jar`. The apksim that runs has
to be our fork's, from its [Linux build](https://github.com/yschimke/apksim/releases) 2026.12.23.2
or later: the client's checked commands, log and shared frames are not in aglose's yet, and with an
older one the bridge does not start.

It answers these commands, and refuses any other command or field by name. Replies keep the
simulator's field names but hold only what apksim says, and a command that apksim says failed is an
error here too.

- The app: `info`, `ping`, `screenshot`, `hierarchy`, `find`, `nodeAt`, `wait` (`until: still`),
  `activities`, `startActivity`, `startService`, `broadcast`, `launch`, `home` (the app goes to the
  background; see `--launcher` below), `recreate`, `kill` (the app is back at once, from
  its saved state), `restart`, `reload`, `update`, `package` (no permissions or data folder), `packages`, `logcat`
  (`dump`, `clear`), `quit`.
- The app's life: `components`, `finish` (the activity in front), `savedState` (it is stopped and brought
  back for it, unless it is behind already), `forceStop` (the process ends and comes back without an
  activity: `startActivity` opens one; not with several apps on the device) and `stopService` (by `component` or `action` alone).
- The screen's power: `sleep`, `wake` and `screen` (`on`, `off`, and `ambient` on a watch, with `burnIn` and
  `lowBit`). A phone locks as it goes dark, and `wake` unlocks it.
- `posture` on a folding device: `book`, `tabletop`, `half-opened`, `flat`. The fold runs across the display
  one way only, so the other posture needs `rotate` first, and it is `none` only when closed.
- What the app leaves for, which is not drawn and has no event: ask for it after the tap. `browser` lists the
  web pages it opened as `pending`; `url` sends the app to an address and `cancel` closes the page, and an
  address that no activity takes is an error. `share` has the last share as `sheet`, with its text and the
  apps' activities it can go to; `answer` is one of them, `copy` or `dismiss`, and `policy` as here.
- `credentials`, for Credential Manager's sheet of passwords, passkeys and Google accounts: `policy`,
  `answer` (`continue`, `cancel`, `google` or an entry's `id`), and `save` (`id` and `password`) and `forget`
  for the saved passwords.
- Input: `tap`, `longPress`, `touch`, `scroll`, `swipe`, `key`, `back`, `text`, `rotary`. apksim
  answers once the input is queued, so `wait` before reading what it did.
- The display: `rotate`, `resize` (a watch and a television keep their density), `device`, `fold`, `fontScale`,
  `qualifiers` (a language, `night`, `notnight`, `ldrtl`, `ldltr`), `display` (what the display is, and `cutout`; the cutout is not drawn).
- Around the app: `keyboard`, `toasts` (`text` and `time`, not those shown while the app starts),
  `lockScreen` (`status`, `lock`, `unlock`; no PIN), `navigationBar` (`mode`).
- The device: `location` (`lat` and `lng`, `route` as `run`, `bike`, `drive` or a `.gpx` file, which
  always loops, `op: stop`), `network` (`mode` `wifi`, `cellular` or `offline`, `wifi`, `data`,
  `latencyMs` and `kbps`), `settings` (`get`, `put`, `delete`), `getprop`, `shell` (apksim's own
  device shell, which has no pipes and fewer commands than ours), `battery` (`level`, `plugged` or `charging`, `powerSave`), `health`
  (`steps`, and on a watch `heartRate` and `stepGoal`), `weather` (on a watch; not `isDay` or the
  texts, and `hours` and `days` join those set before), `accel` (all of `x`, `y`, `z`), `bluetooth`
  (`status`, `enable`, `disable`, and [audio](#network-wi-fi-and-bluetooth) and serial devices with
  `connect`, `disconnect`, `remove`, `battery`, `rfcomm` and `rfcommClose`, with their events; no BLE
  peripherals, discovery, `deviceClass` or `request`. After the end of a serial socket the app's read
  throws, or is -1 for an app that targets Android 17), `timezone`, `clipboard`, and `ambient` on a watch (not `op`, and
  only for an app that uses ambient mode through the Wear shared library).
- A watch's Health Services, `whs`: `status`, `exerciseUpdate`, `metrics`, `availability`
  (`HEART_RATE_BPM` or `LOCATION`), `autoPause`, `autoResume`, `endExercise` (the `AUTO_END_` reasons
  but `SUPERSEDED`), `otherAppExercise`, `healthEvent` (a fall), `userActivity` (`PASSIVE`, `ASLEEP`),
  `capabilities` (`exerciseTypes`, `autoPause`) and `reset`, which leaves the app's exercise going.
  An exercise's `steps`, `distanceMeters`, `calories` and `floors` can only go up, and count for the
  day as well. The active time runs by itself, and the elevation gained follows
  `absoluteElevationMeters`. There is no `lap` or `permissionLost`.
- `camera` (`image`, or none for the test card; not `video`, `frame`, `live` or `size`): a phone or
  tablet there has a back and a front camera, a watch and a television have none.
- `audio` (`mute`, `record`, and `pull` with `sinceSeq`, `pcm` and `maxBytes`; not `volume`): what plays and how
  loud, a WAV file of it, or its samples, as a session's page in the browser plays them. All apps on the device are in it.
  `--audio host`, the default with a window, plays it on this computer. `AudioTrack` is heard, which Media3 plays through,
  and so are `MediaPlayer` and `SoundPool`. Not heard anywhere there: `ToneGenerator`, and
  apps that play through OpenSL ES or AAudio, as many games do.
- `microphone`, with all its fields and events: `AudioRecord`
  and `MediaRecorder` (AAC in MP4 and 3GP only) hear a tone, a file or a person's own microphone. `recording` is 0 or 1. A television has none.
- `screenrecord` (`start`, `stop`, `status`, `path`, `format`, `fps` up to 30, `maxSeconds`): apksim
  writes Motion-JPEG, which the host's `ffmpeg` makes an MP4 or GIF of when it stops. Without
  `ffmpeg`, or with an `.avi` path, the AVI itself is kept. Turning or resizing the display ends the
  movie there, and the next `stop` keeps what it has.
- The app's storage: `files` (every `op`; its data and `/sdcard`, not `/data/local/tmp` or a USB
  drive), read and written in apksim's folders on this machine, and `clearData`, after which the app
  starts again with none.
- `clock`: `time` (ISO-8601), `timeMillis`, `timeZone`, `frozen`, `reset`, and `advanceMs` up to
  60000, which waits that long. A restarted app is started with it. `startActivity`
  takes `forceStop`: the app's process ends and comes back for that activity alone.
- [Its databases and preferences](#databases-and-datastore): `db`, `datastore`, and `prefs` on
  SharedPreferences. A DataStore is only read there, and proto and MMKV stores are listed or left
  out, not read. After a `db` write, a screen that watches a Room query updates when the app itself
  writes next, not at once. They need a build with apksim's `db` and `prefs` commands.
- `content` (and `query`): `query`, `insert`, `update` and `delete` on any provider the app can reach. apksim
  has no `content://settings`: that is `settings`. It needs a build with apksim's `content` command.
- `errors` (`list`, `clear`): the app's own from its log, its crashes and hangs, the requests that
  failed (the newest few by name, the rest under `dropped`), and as `simulator` the framework's
  native methods that apksim has nothing behind. apksim's own counts start again when the app does.
- `findings`, with the `finding` event and `--findings` at launch: the simulator's own rules, on
  apksim's accessibility tree, insets and screenshot. The screen is judged by itself when it comes
  to rest. `anr.main-stall` is only reported when a hang ends the app (`--anr-timeout`), and since apksim does
  not say how large a text is, `a11y.contrast` holds large text to 4.5:1 too. `unchecked` in the answer
  names the rules that are on and that nothing there checks: `app.error`, `app.fgs-not-started`,
  `state.unparcelable`, `perm.ignored`, `anr.main-thread-blocking`, `compose.recomposition-loop`,
  `back.predictive-disabled`, `a11y.unreachable`, `a11y.focus-trap` and `a11y.invisible-focus`.
- `composition`, with `count`, and `theme`. apksim names the composables of what is composed after
  they are first asked for, so the first `composition` of a launch says `named: false` and to
  `recreate`. `file`, `line`, `package` and `lib` are of the place that makes the call, so a library's
  composable called by the app is the app's, and `key` is apksim's own id. Calls without a name are
  left out. `count` says how often a call composed since counting began.
- `strictMode` (`list`, `clear`, `enable`) and `--strict-mode`: the violations in the app's own code,
  one entry for each kind and place. `replaced` names a policy that the app has set its own over.
- `leaks` (`status`, `analyze`, `clear`), the `leaks` event and `--detect-leaks`: activities that the
  app closed and still holds, analysed by the simulator's own analyzer on a heap dump from apksim.
  Fragments, views and services are not watched there. These, `strictMode` and `theme` are
  [our plugin](../simulator/apksim-plugins/inspect/README.md) for apksim.
- [`privacy`](#privacy-and-data-safety-audit-android-simulator-privacy---privacy-canaries), with the
  `privacy` event and `--privacy-canaries` at launch. The
  device's Android ID, clipboard text and location are marked, not its accounts, phone number, IMEI,
  contacts, advertising ID or shared files. It looks for them when asked (`scan`), in the requests,
  the log and the app's files, and lists the calls that read personal data, each with its stack.
  apksim does not say which code sent a request, so that is put down to the app, or to the SDK of a
  known tracker's host. A connection that failed counts as a call of its host's tracker, but what it
  would have sent is not known: without a network, answer the hosts with `http` routes or
  `--network-replay`.
  `limitations` in the answer says the rest.
- [What the app sends](#inspecting-traffic), `http`: `record`, `clear`, `exchange`, `limit`, `har` (a
  path) and `routes`, `addRoute`, `clearRoutes`, with the `http` event. apksim's own inspector reads
  the traffic, so some things differ. Requests to `localhost` and `127.0.0.1` are neither listed nor
  answered. Credentials always come out redacted. A route can `respond`, late if asked, or `fail` with
  `connectionReset`, `eof` or `timeout`, not `dnsError` or `tlsError`. There is no `netlog` or
  `logcat`, and a recording to replay is chosen at launch, where a request it lacks gets a 599.
- What the app asked for: `permissions` (`grant`, `deny`, `answer`, `policy`, `reset`), `biometric`
  (`enrolled`, `answer`), `pick` (`files`, `path` or `cancel`, for the one picker that waits; no
  spaces in a path), `notifications` (`op: clear`), `notification` (`tap`, `action`, `dismiss`, and
  `reply` with one line of `text`), `services`, `jobs`, `alarms`. Permission requests are granted, as by default here; `--permissions ask` leaves
  them for `answer`.
- The [watch's own screens](#wear-system-ui), on a Wear app launched with `--launcher`: `home` goes
  to the watch face, `launcher` (`index`, `component` or `label` starts an app of its list),
  `notifications` (`op: open`, `close`), `tiles` (`list`, `show`, `add`, `refresh`, `remove`, by
  `component` or `index`; every tile of the app is there from the start, and `status` says when one
  is drawn), `ongoing` (`list`, `tap`), and the `surface` in `info` and `activities`. With
  `--wear-renderers` the tiles and Wear widgets are drawn by this simulator's own renderers, also a
  plugin of ours. The start is then a cold one, as with any plugin.
- Watch faces, on a Wear app: `--watchface <class>` starts on one of the app's, and an APK in the
  Watch Face Format (as the app, or with `--watchface face.apk` and no app) is drawn by Google's
  runtime, from `--dwf-runtime` or `android-simulator dwf-runtime pull --from-adb`. apksim has no
  renderer of its own for these, and shows one app, so such a face has no app beside it.
  `--dwf-runtime builtin` draws it with this simulator's player instead, a plugin of ours, and needs
  no file of Google's; the compiler for it (`lib-rcjvm`) is in `compose-preview`'s distribution, not
  in the standalone one. `watchface`
  takes `status`, `set`, `unset`, `config` (`values` with option ids, no spaces in them; no `flavor`), `complication` (`component`, a
  source of the app's or `battery`, `date`, `time`, `day-of-week`, `day-and-date`, `world-clock`,
  `notifications`, `steps` or `heart-rate`; not a made-up one), `uncomplication` (by `slot`) and
  `tap` (by `slot`). With no face, `complication` asks one of the app's sources for its data and `tap` fires it, but
  nothing is drawn.
- Google Play services and the Play Store, answered to Google's own clients in the app, so an app
  that R8 shrank works too: `billing` (`addProduct`, `grant`, `revoke`, `available`, and `outcome`
  as `ok`, `pending`, `user_canceled` or `error`), `playCore`, `maps` (the camera's `lat`, `lng` and
  `zoom`, `tap`, and `tapMarker` by `title`; a marker is listed by where it is on the view),
  `scanner` (`scanBarcode`, `barcodeOutcome: canceled`; no documents), `auth` (`signIn`, `signOut`,
  `addAccount`, `removeAccount` and `selectAccount` by `email`, `picker`, `sms`, where `{hash}` in
  the `message` is the app's, and `clear`; no names, tokens or errors to set), `passkeys` (`add` with `rpId`, `userId` and
  `userName`, and `clear`), `restoreCredential` (`state`, `clear`), `ads` (`adOutcome`, `errorCode`;
  no advertising id), `blockstore`
  (`state`, `put` with a `value`, `clear`), `referrer` (its text) and `firebase` (`status`, `fcmSend` with
  `data` and `notification`, `fcmToken`, `authListUsers`, and `authEmulator` for the simulator's own [Auth
  emulator](#sign-in-with-google-into-firebase-auth)), `sms` (`from` and `body`, to Play services' SMS Retriever and
  User Consent only: with no app waiting there it is an error, as apksim delivers no text messages) and `gmsLocation` (`lat`
  and `lng`, `available`, `settingsEnabled`, `activity` with `confidence`, which stays until `clear`,
  and `geofence` with `transition`), and `pay` (as the simulator's,
  with `error` and `developer_error` as Google's 8 and 10; `clear` leaves the saved passes). Google sign-in and the Wearable
  Data Layer are answered too, and a sign-in or a passkey takes the current account without asking, as here by
  default. Each reply has apksim's own words as `status`.

- [App widgets](#home-screen-and-widgets): `widgets`, and `widget` (`add`, `remove`, `resize`, `update`,
  `reconfigure`, and `pin` with `answer`), on a home screen that opens with the first one; it needs no
  `--launcher`.
- A phone's [home screen](#home-screen-and-widgets) with `--launcher`: `home` (`surface` and `items`, without
  cells), `drawer`, `shortcuts` and `shortcut`. HOME and Back go there, and the widgets are on it. It has no
  `picker` command (a long press on the wallpaper opens one), recents, notification shade or quick settings.
- A headset (`--form-factor xr`): `xr`, with `space`, the view, the head, `focus`, `roomGuides`,
  `passthroughOpacity` and the `action`s. A panel's `bounds` are its place on the screen.
- AI glasses: `glasses` (the state, and `action: camera`) and `touchpad` (`gesture` only). An app with a
  phone half and an activity for the glasses runs that activity on their own screen, and with
  `--form-factor phone` its phone half with glasses connected: `screenshot` takes their `display`, which
  `glasses` names, while `hierarchy` and `tap` are the phone's.
- A car app (`--form-factor car`) opens on its Car App Library screens, on apksim's own car host. A
  headset's room (`--form-factor xr`) is apksim's own too.

apksim has nothing behind a named `place`. `--frames FILE` writes the live screen in the desktop
window's shared frame format, from the raw pixels that apksim shares, so no frame is encoded or
decoded.

## What Robolectric already has

Robolectric ships the window half itself: the `simulator` module (beta since 4.15, on both
`master` and `google`, published as `org.robolectric:simulator`) and a `simulator-gradle-plugin`
that adds a `simulate<Variant>` task to an app module. `SimulatorMain <apk> [extra jars]` builds a
sandbox, loads the APK as its *resource* APK, starts the launcher activity, and runs a loop that
paints `UiAutomation.takeScreenshot()` into a Swing panel and turns mouse and keys into injected
events. Its `pluginapi.RemoteControl` (found by `ServiceLoader`, ranked by `@Priority`) is called on
every loop turn, on the main thread — the hook this command builds on.

What it does not do, and this command adds:

- **Read code from an APK.** The APK supplies resources and the binary manifest only; the
  Gradle plugin passes the unit-test classpath as JVM classes. Here the APK's dex is converted.
- **Navigate.** Under Robolectric `startActivity` / `startService` are recorded, not acted on, so a
  simulated app stops at its first screen.
- **Remote control.** The default `RemoteControl` is a no-op; Google's internal one is not
  published.

## Design principle: system services and process boundaries first

When emulating Android platform capabilities in `:simulator-host`, implement them through real Android **system services, binder/AIDL interfaces, `ContentProvider`s, or process boundaries** (`Navigator` service binding, `DeviceServices`, `DeviceProviders`, `SystemApps`) so the simulated app executes its unmodified production IPC code paths. Fall back to **in-app Robolectric shadows only as a last resort** when no service or process boundary exists (or when the framework itself requires a shadow hook to intercept the IPC).

## How it works

```
android-simulator app.apk
 ├─ ApkClassConverter (own JVM, lib-dex2jar/)      APK dex ─► classes.jar   [cached by APK sha256]
 └─ simulator JVM (Java 21+)
     classpath: lib-simulator/  (Robolectric simulator + :simulator-host, :simulator-core,
                                 :simulator-wearable, :simulator-mobile, :simulator-wear)
                lib-robolectric/  (Robolectric 4.x + native graphics, androidx.test; staged by
                                   :simulator-cli, with compose-preview's lib-daemon-android/ as
                                   fallback when lib-robolectric/ is absent)
                android.jar
     LaunchMain ─► SimulatorMain app.apk classes.jar
                     └─ SimulatorControl (RemoteControl)
                          ├─ Navigator   app startActivity/startService/stopService → real lifecycle
                          └─ Session     --control stdio commands
```

**Module layout.** The simulator is split into Gradle modules under `simulator/` so platform
surfaces can evolve independently while `:simulator-host` stages them together into `lib-simulator/`:

- `:simulator-core` — device framework, lifecycle (`Navigator`), protocol, displays, inputs,
  networking (including `10.0.2.2` → `127.0.0.1` host-alias routing), media, permissions,
  notifications, `ApkClassConverter`, and core shadows.
- `:simulator-wearable` — shared mobile + Wear companion surfaces (Play Services Wearable Data
  Layer, channels, remote intents, peer presence, `WearCompanion` / `PhoneCompanion`, GMS shadows).
- `:simulator-mobile` — phone launcher (`PhoneHome`, `HomeScreen`), lock screen, navigation bar,
  app widgets, shortcuts, picture-in-picture, and soft keyboard.
- `:simulator-wear` — Wear OS launcher (`WearHome`, `WearSystemUi`), watch state, Wear Platform
  Services, Wear Health Services, tiles, Wear widgets, watch faces (DWF/WFF), and complications.
- `:simulator-firebase-emulator` — real Firebase Local Emulator Suite integration (Hub discovery,
  `firebase.json` parsing, Firestore/Auth/RTDB REST admin client, reflective SDK `useEmulator()`
  auto-wiring).
- `:simulator-firebase-messaging` — local Android IPC emulation for Firebase Cloud Messaging (GMS
  C2DM token registration and `FirebaseMessagingService` push/data/token-rotation delivery).
- `:simulator-firebase-telemetry` — local Remote Config overrides, Analytics event/property
  capture, and Crashlytics non-fatal/log/key capture.
- `:simulator-firebase` — thin composition root (`FirebaseServices`) wiring the three Firebase
  modules into the `firebase` control-channel command.
- `:simulator-host` — thin composition root (`Session`, `SimulatorControl`, `SimulatorSandbox`,
  `LaunchMain`, `-javaagent` hot swap, and `META-INF/services`) that exports all modules.
- `:simulator-screen-video` — the screen as H.264 for a live viewer, through the host's `ffmpeg`:
  each picture in, its access unit out (the `screenshot` command's `format` `h264`).
- `:simulator-findings` — what a run noticed: the runtime findings' rules (`Findings`, `FindingScan`),
  the error report (`ErrorReport`), and the privacy audit's marked values (`PrivacyCanaries`) and
  table of SDKs (`SdkAttribution`). Plain Java on the JDK and `org.json`, for the simulator JVM
  and for the CLI, which judges an app on the aglose backend with it.
- `:simulator-chromium` — the host Chromium of the browser modes: finding one (`ChromiumFinder`),
  launching it (`Chromium`), its DevTools client (`Cdp`), and the guard that keeps a page's
  navigation to an app's scheme from Chromium (`ExternalNavigations`). Plain Java on the JDK and
  `org.json`, so it runs both in the simulator JVM (`--browser device`, through `:simulator-core`)
  and in the CLI (`--browser host`).

Two more run on the host, not in the simulator JVM:

- `:simulator-cli` — the `android-simulator` binary itself: the supervisor, `--pair` and `--app`
  topologies, live reload, the virtual adb device, scenarios, host natives.
- `:simulator-launch` (published as `ee.schimke.composeai:simulator-launch`) — what launching a
  simulator JVM takes, shared by the CLI and by hosts that launch simulators themselves: the
  converted-APK cache (`ApkConversionCache`), the converter's invocation (`ApkConverter`), the
  simulator JVM's command line (`SimulatorJvm`), the Data Layer hub that pairs two
  (`DataLayerHub`), `AppSimulatorLauncher`, and the sandbox (`sandbox/`: `Bubblewrap`,
  `Seatbelt`, `SandboxPolicy`, the filtering `SandboxProxy`, `RuntimeAssetCache`) that `--desktop`
  and a host's `AppSimulatorSandbox` both run in. No Tooling API, gRPC or Ktor, so a server can link
  it.

**From a host process.** `AppSimulatorLauncher` starts a phone, a watch, or both paired, one
simulator JVM per device and no CLI JVM between them (the CLI's own is about 85 MB a session), and
hands back an `AppSimulatorSession`: the same JSON-lines commands, answered by id from any thread,
the unasked events with their device, `awaitReady`, the JVMs' pids, and `pause` / `resume`
(`SIGSTOP` / `SIGCONT`). It runs from an `android-simulator` distribution
(`ANDROID_SIMULATOR_HOME`, else the one over `COMPOSE_PREVIEW_SIMULATOR`'s `bin/`): its
`lib-simulator/`, `lib-dex2jar/` and Robolectric (`lib-robolectric/`, else `lib-daemon-android/`),
each overridable with the CLI's `-Dcomposeai.cli.lib<Name>Dir`. It converts through the same cache
and stamp as the CLI, so a conversion either makes serves the other. What it leaves out: host
natives, live reload, the adb device and scenarios. The hosted simulator service, `simulator-service`
([SIMULATOR_SERVICE.md](SIMULATOR_SERVICE.md), sim.coo.ee), is its first user. Measured on this repository's own distribution: a phone 508 MB, a watch 515 MB, a
paired pair 1058 MB, each one JVM per device.

```kotlin
AppSimulatorLauncher.start(
  AppSimulatorLaunch(
    apks = mapOf(AppSimulatorDevice.PHONE to phoneApk, AppSimulatorDevice.WATCH to watchApk),
    network = "offline",
  ),
) { device, event -> println("$device $event") }
  .use { session ->
    session.awaitReady(timeoutMillis = 120_000)
    session.command(AppSimulatorDevice.WATCH, buildJsonObject { put("cmd", "screenshot") })
  }
```

**Sandboxed, for APKs the host did not build.** `AppSimulatorHost(sandbox = AppSimulatorSandbox(
Bubblewrap(), workDir, network))` runs every child JVM in the same jail as `--desktop` (**The
sandbox**, below): each APK's converter with no network, writing only its cache entry, and each
simulator with one directory of its own under `workDir` (its `HOME` and `java.io.tmpdir`, deleted
without following links when the session ends) and the rest of the machine read-only or absent. What a jail may read is the list the launcher
builds from the files it put on the command line (the JDK, the simulator's jars, the APK and its
classes, Robolectric's `android-all`), never what it finds by reading the command line, which
carries strings the APK chose; and an APK whose package or `android:process` names are not
Android's grammar (`AndroidNames`) is refused before it is launched, by the launcher and by
`--desktop` alike. A jail's environment is `AppSimulatorSandbox.environment` (`PATH`, the locale
and the time zone by default), never the host's.
`network` is `AppSimulatorNetwork.None` (the default) or `Proxy(allowHosts)`: the app's HTTP clients
go through a `SandboxProxy` on a socket in its directory, which refuses the host's loopback and own
addresses and, by default here, private, link-local, shared and reserved addresses (IPv6 prefixes
that a gateway turns into IPv4, such as NAT64 and 6to4, included), a cloud's metadata service among
them (`blockPrivateNetworks`, off for `--desktop`, whose user may want a backend on their LAN). It
reaches an allowed host only at `ports` (80 and 443), sends a plain request's `Host` as the host it
checked, and serves at most 64 connections a jail. An empty `allowHosts` is refused unless
`anyHost` says every public host is meant. `start` and `unavailableReason` refuse a sandbox that
cannot run here rather than run unsandboxed.

What one hostile app can cost the host process is bounded too. Each line a simulator prints is read
up to a cap (16 MB on its control channel, which ends a simulator that sends more, and 2,000 bytes a
line of its stderr). An APK's manifest is read up to 4 MB, its strings decoded only when asked
for, and a conversion is ended after an hour. An app may run at most `maxProcesses` JVMs (4) and
start each at most `MAX_STARTS` times a session. Each JVM's jail is closed with it, once it has
exited. A hub accepts a limited number of connections, closes one that says no `hello` within 30
seconds, reads a frame as its bytes arrive, and holds at most 4 MB of requests for apps being
started. bubblewrap always makes a user namespace, drops every capability, forbids a nested user
namespace (`--disable-userns`, so bubblewrap 0.8 or later) and sizes the jail's `/tmp` at 256 MB.
None of this limits memory, processes or CPU across a session: that is the host's cgroup's to do.

A sandboxed session of several JVMs (a pair, `installs`, an app's other processes) meets over Unix
sockets rather than the host's loopback, which a jail's network namespace cannot reach: each
`DataLayerHub` listens on a socket alone (`startOn`, with no loopback port) in a directory of the
session's own under `workDir`, a jailed simulator is told the socket's path where others get the port
(`composeai.simulator.datalayer.hub` and `composeai.simulator.device.bus` take either), and each
jail is given, read-only, only the sockets it uses and its device's other APKs, and, writable, its
device's shared `/sdcard` and its app's data directory. The session's directory is deleted with it,
without following links, each directory opened relative to its parent, through any the app made
unreadable. Each sandboxed launch also copies Robolectric's runtime assets into its own temporary
directory (about 165 MB, 1.2 s), which `--desktop` avoids with `RuntimeAssetCache`'s warm-up.

```kotlin
val host =
  AppSimulatorHost(
    sandbox =
      AppSimulatorSandbox(
        Bubblewrap(),
        workDir = stateDir.resolve("jails"),
        network = AppSimulatorNetwork.Proxy(allowHosts = setOf("api.example.com")),
      ),
  )
AppSimulatorLauncher.unavailableReason(host)?.let { error(it) }
AppSimulatorLauncher.start(AppSimulatorLaunch(apks = mapOf(AppSimulatorDevice.PHONE to apk)), host)
```

**Bundles.** `AppSimulatorLaunch.installs` puts more apps beside a device's app, as `--install`
does: each in a simulator JVM of its own, on the device's bus, seeing the others in
`PackageManager`, sharing `/sdcard`, the first on screen and the others started in the background.
`AppSimulatorSession.apps` lists them by package; `command(device, …)` goes to the app on that
device's screen (`onScreen`, which follows `foreground` events), and `command(app, …)` to any one.
Events from a device of several apps carry their `app`. An installed app costs what a launched one
does, its JVM: measured, 531 MB in the background beside 541 MB on screen. With
`AppSimulatorLaunch.lazyInstalls`, as `--apps` does, an install costs nothing until it is needed:
opened, called into, or named by `command(app, …)`. The bus relay holds the call until its JVM has
started (`DataLayerHub`'s `startOnDemand`); one that exits starts again the next time it is needed;
`isRunning(app)` says which run. Measured with two phone apps: 532 MB with the second waiting, its
app on screen 6.5 s after the first opened it, 1062 MB with both.

What one simulator JVM is made of (a phone, Java 21, Native Memory Tracking): about 165–220 MB of
committed heap over a 110–130 MB live set, about 140 MB of class metadata, 45 MB of G1's own
structures and 25 MB of compiled code. The Serial collector with C1 alone takes a phone from about
490–530 MB to 410 MB, at 50 ms a screenshot against 36. A dynamic CDS archive maps Robolectric's
sandbox classes (`android.view.View` included) but saves nothing measurable: each JVM still
defines about 7,400 hidden `LambdaForm` classes of Robolectric's invokedynamic instrumentation,
which no archive can hold.

**Converting dex.** `ApkClassConverter` runs [dex2jar](https://github.com/ThexXTURBOXx/dex2jar)
over every `classes*.dex`, with three repairs of its own:

- an integer comparison with the zero on the left (`if-le 0, x`) is mirrored before code
  generation, which dex2jar gets backwards: it loads `x` and keeps the operator, so `0 <= x`
  became `x <= 0`. Compose's `MutableVector.contains` has that shape, and Now in Android's UI froze
  on the `ArrayIndexOutOfBoundsException` that followed;
- a class dex2jar cannot translate with debug info is translated again without it (Now in
  Android has one);
- a constructor R8 inlined is called again through the class's own. R8 drops a constructor that
  only calls its superclass's, and calls that one directly on the `new` instance (`new-instance
  Lz80;` then `invoke-direct Ljava/lang/Object;-><init>`), often after moving the instance around
  a loop or across a branch first. ART accepts it; a JVM rejects it ("Call to wrong `<init>`
  method"), and dex2jar then writes `new java/lang/Object` in place of the class. The instance is
  followed back through its moves and phis to its one `new`, the call is pointed at a forwarding
  constructor synthesised on the class, and an instance that might be anything else is left as
  it is. An R8-shrunk Compose app has hundreds of these (the system apps' clock, 704 sites).
  R8 also leaves the call naming the class whose constructor it dropped (`new-instance Lq;`
  then `invoke-direct Lq;-><init>()V`, with no such constructor on `q`): ART resolves it up the
  chain, a JVM throws `NoSuchMethodError`. The call is resolved as ART does, to the nearest
  ancestor that declares the constructor, and bridged the same way (Antimine's libGDX classes,
  which R8 merged into `androidx.appcompat.widget.q`);

Then an ASM pass makes the output acceptable to a *verifying* JVM:

- static and private interface calls become interface method references (dex does not record the
  owner's kind, so dex2jar writes class `Methodref`s, which fail every Kotlin `$default` call with
  `IncompatibleClassChangeError`);
- stack-map frames and `max_stack` are computed from scratch, resolving supertypes from the APK,
  then `android.jar`, then the JDK. dex2jar writes no frames and undercounts `max_stack` around
  exception handlers; with verification simply switched off, the first GC that builds an oop map
  for such a frame crashes the JVM;
- protected members become public. The JVM lets another package's subclass reach a protected
  member only through its own type, ART does not check, and shrunk code (Play Services') relies
  on it.

On the sample app that is 21,870 classes, 1,818 interface calls fixed, 0 failed methods, in about
40 seconds; ASM's `BasicVerifier` passes every one of its 142,691 methods.

The converter reads one class at a time, keeping only the class-level facts (inner-class
annotations, then each class's header) for the rest, and runs on a 1 GB serial heap, retried once
on 3 GB if that runs out. dex2jar's own driver reads the whole APK into one tree first: Home
Assistant needed 3.8 GB, and now converts in under 1 GB.

Translation runs on a thread per processor (`-Dcomposeai.converter.threads=n`, 1 for none), a few
classes per thread in flight, while one thread reads the dex (dex2jar's reader decodes into a
shared buffer) and writes each class in the APK's order. On 4 cores a 16,000-class debug build of
the clock converts in 23 s instead of 33 s, and the R8-shrunk clock in 9 s instead of 11 s; the
JIT's compiler threads take much of the rest. dex2jar walks hash sets of identity-hashed IR, whose
order changes with the thread and with whatever ran before, so locals are numbered in the order the
code first uses them and phi copies are placed in program order: the same APK converts to the same
classes on any number of threads, except a rare expression dex2jar's `AggTransformer` folds
differently (one class in each system app).

**The cache** lives under `<cache>/composeai/simulator/<apk sha256>/<converter stamp>/`. The APK is
keyed by content. The stamp covers the converter's own classes and the shared-library classes in
the simulator host jar, dex2jar and the platform jar — not the rest of the simulator, so a change to
`Navigator` does not reconvert every APK. A cache hit takes about 0.25 s, and a launch from a warm
cache reaches its first frame in about 7 seconds.

A rebuilt APK converts incrementally. Beside each `classes.jar` the converter writes
`classes.jar.index`: per class, a digest of its smali (instructions, constants, annotations and
debug info, with names resolved, so it does not shift when another class adds a string to the dex)
and of the inner-class facts it takes from other classes, and every supertype lookup its frames
were computed from. Converting the next build of the same APK path copies each class whose digest
matches and whose lookups still resolve the same way, and translates the rest. Per class, not per
`classesN.dex`, because D8 reshuffles dex files between builds. A three-class edit to Now in Android
reconverts in 31 s instead of 115 s.

A copied class keeps the bytes the previous jar stored it as, deflated, so only the classes
translated again are compressed; the relocation pass below copies its unchanged classes the same
way. Every entry has the same fixed time, so the same classes make the same jar. For Cadence
(56,446 classes), a two-class edit reconverts in 7 s instead of 15 s, and relocates in 4.3 s
instead of 12 s; a first conversion takes 84 s instead of 91 s, since dex2jar's intermediate jar
is no longer compressed.

Pruning never deletes an entry that a conversion holds (`<sha>.lock`) or a running simulator uses
(`<sha>.inuse`, a shared lock each launch holds): after a conversion the earlier build of the same
path is removed, the APK's other converter stamps go, and then the least recently used APKs beyond
eight or 2 GB.

### Split APKs (.apks, .apkm, .xapk)

An app from a store comes as split APKs: a base, and splits for each density, language and ABI,
and for feature modules and asset packs. `launch` (and `--pair`, `--install`, `--app`) takes the
set as it comes — bundletool's `.apks`, APKMirror's `.apkm`, APKPure's `.xapk`, a zip of APKs or a
directory of them — and merges it into one APK, as a universal APK would be built:

```
android-simulator app.apkm
android-simulator app.apks --sdk 35   # the variant for API 35
android-simulator ./splits/           # base.apk, split_config.*.apk, …
```

- **Which APKs.** In a `.apks`, the variant targeting the highest SDK at or below `--sdk`, and in
  it every install-time module's splits (all densities, languages and ABIs, so the merged APK
  serves any device configuration) and the install-time asset packs; a variant that is a
  standalone APK is used as it is. Elsewhere, every APK of the app's package; the base is the one
  whose manifest names no `split`.
- **Resources.** The splits' `resources.arsc` tables are joined into the base's: their value
  pools merged (styled strings first, spans renamed with them), their key pools appended, every
  type chunk written again with its references renumbered (dense, whatever the split's encoding:
  sparse, 16-bit offsets or compact entries), spec flags joined, and a feature module's package
  (`0x7e`) added whole. `aapt2 dump resources` of the merged APK lists the base's and the splits'
  entries, configuration for configuration.
- **The rest.** A split's code becomes `classesN.dex` after the base's; its native libraries,
  assets and other files are added. The merged APK is zipaligned (4 bytes, a page for a `.so`),
  and keeps the base's manifest, signature files and APK Signing Block, so the app's signing
  certificates are still reported (unverified).

A merge is made once per bundle, under `<cache>/composeai/simulator/merged/`, and then converted
like any APK.

### Prebuilt bundles (`.simapp`)

`bundle` converts an app ahead of time, so that a launch processes nothing:

```
android-simulator bundle app.apk -o app.simapp    # also a split set (.apks, …)
android-simulator app.simapp --control stdio      # anywhere an APK goes
```

A bundle is a directory:

| File | What it is |
| --- | --- |
| `app.apk` | the APK (a split set merged) without its `classes*.dex`: manifest, resources, assets, native libraries, and its APK Signing Block, so its certificates are still reported |
| `classes.jar` | the classes the app runs from, converted and, where it needs it, [relocated](#release-builds-and-the-apps-guava) |
| `bundle.json` | the package, the source APK's name and SHA-256, what the [form-factor detection](#form-factors) found in its dex, the packages relocated, the converter's summary, the platform it was converted against, and two stamps |

A launch from a bundle runs `classes.jar` as it is: no conversion, no relocation, nothing written
to the conversion cache, and the `conversion` event reports `cached: true` and `ms: 0`. It takes
a bundle wherever it takes an APK (the app, `--install`, `--pair`, `--app`), except as the app a
test APK runs against (`--instrument`), which needs the app's own dex.

**Ahead of time only.** A bundle carries no dex, so it is never converted again. It runs only when
two stamps are this simulator's:

- `converter`: the converter's classes, dex2jar, and the androidx.test classes the converter drops
  (the [cache](#how-it-works)'s stamp, without the platform);
- `relocation`: the shared libraries the relocation decision was made against (the names and sizes
  of `lib-simulator/` and Robolectric's jars).

Any other simulator refuses it, naming which stamp differs and the `bundle` command that remakes
it. A release's bundles always match the release they are built with; a bundle made by one release
does not run on the next.

`bundle.json` also records the `platform` the classes were converted against (`android-36`), but a
simulator with another platform runs the bundle all the same. The platform's `android.jar` only
resolves supertypes for the converter's stack-map frames, and converted classes run on
Robolectric's `android-all` for `--sdk`, never on the jar that converted them: a cache entry made
against the highest platform installed runs on API 36 the same way. Converting one APK against
`android-36` and `android-37.0` gives the same classes but for the local-variable slots of about a
fifth of them; converting it twice against one platform gives the same bytes.

### Release builds and the app's Guava

The sandbox serves an app its own copy of each class, except Guava (see **Classes** below). An R8
build's Guava has been rewritten for that app, and the app's code calls what only its copy has:
before this pass Tasks.org stopped on `NoSuchFieldError: ImmutableSet … $r8$clinit`, NewPipe on
`NoSuchMethodError: Joiner.<init>(String, int)`, and LibreTube on an `IllegalAccessError` reaching
Guava's package-private `Splitter$Strategy` from OkHttp, into which R8 had merged it.

Only classes converted ahead can be relocated. At API 37 an app's classes are otherwise translated as
they load, so the launch first compares the Guava in the APK's dex with the simulator's
(`BundledGuava`): a class or member the app could use that the simulator's copy lacks means the app is
converted ahead, once. Of 26 F-Droid apps, 12 have Guava and all 12 needed it; the other 14 start
without converting. `ANDROID_SIMULATOR_DEX_TRANSLATOR=apksim` skips the comparison and `dex2jar` always
converts ahead.

After converting, `:simulator-core`'s `LibraryRelocation` checks every reference the app makes to a
Guava class against the simulator's copy: that the class and member exist, are reachable with that
access, and are static or not, an interface or not, as called. Each package with a reference that
fails runs from the app's own copy, renamed under `composeai.relocated.` with every reference to
it, while Robolectric keeps the simulator's. The check repeats until nothing more fails: a runtime
method declared with a type the app now has its own copy of moves its package too. A debug APK's
Guava passes, and nothing changes.

Some Guava types are shared with the simulator's own code and keep their names — `ListenableFuture`,
which the AppSearch stand-in returns to the app. They are found from `lib-simulator/`'s
`ee.schimke.composeai` classes: what they shadow, extend, cast to, catch or name in a string, and
the types of what they get from or give to such an object. A package that cannot move without
splitting one of them from the rest stays the runtime's, and the summary says why.

The decision is cached beside `classes.jar`, as `relocation-<stamp>.json`, and the relocated jar as
`classes-relocated-<stamp>.jar`, keyed by the runtime jars' names and sizes rather than the
converter stamp: a new simulator re-runs only this (seconds), not the conversion. The `conversion`
event's `relocated` lists the packages. A test APK (`--instrument`) takes its app's renames as they
are, without analysis, so its references reach the app's classes by their new names.
`COMPOSE_PREVIEW_SIMULATOR_RELOCATION=0` turns it off. Not rewritten: Kotlin metadata, and class
names a library builds at run time; a hot reload's overlay classes refer to the original names,
which a release build does not reload against anyway.

**Libraries the platform also has.** From API 34 Robolectric's android-all jar carries the
libraries of the system server: CBOR (`co.nstant.in.cbor`), Apache Commons, XZ (`org.tukaani`),
Brotli, zstd-jni (`com.github.luben`), TagSoup (`org.ccil.cowan`), ICU4J (`com.ibm.icu`) and
cryptauth. A device's app never sees those; the sandbox served them ahead of the app's own copy,
so Gadgetbridge's CBOR `MapEncoder$1`, a javac class in android-all and an R8 one in the app, stopped
on an `IllegalAccessError`. `SimulatorSandboxClassLoader` serves a class under those packages from
the APK when the APK has it.

**Android's own Java internals.** An app that reaches `java.nio.NioUtils` by name (Apache Commons
Compress through Material Files' zip support) gets `AndroidNioUtils`: the converter sends
`Class.forName` through `AppClasses`, which names stand-ins for libcore classes the JDK has not got.
A `SimpleDateFormat` pattern with `c`, the stand-alone day of the week, which Android accepts and the
JDK rejects, gets `E`: the converter passes the pattern of each `SimpleDateFormat` constructor and
`applyPattern` through `AppDateFormats`. Core library desugaring names `java.time`'s days with
`cccc`, so an app below `minSdk` 26 that showed a `DayOfWeek`'s name crashed (JetLagged).
Native code that asks JNI for `FileDescriptor.descriptor`, libcore's name for the JDK's `fd`, gets
`fd`: the bionic loader wraps the JNI `GetFieldID` once, through JVMTI's JNI function table, so
libarchive and its like no longer abort the process.

**Navigation.** `Navigator` drains Robolectric's recorded intents every loop turn and does what the
system would: activities go onto a back stack through `ActivityController` (the one below is paused
and stopped, so its window is neither drawn nor touchable), `setResult` reaches a
`startActivityForResult` caller (whose activity the one started names in `getCallingActivity()`), a finished activity resumes the one below, and services are created, started, bound and destroyed through
`ServiceController` (including `stopSelf`). The launcher activity takes the same path, so the stack
has one owner. A stopped activity's dialogs and bottom sheets are hidden with it. The app's own
explicit `sendBroadcast` (a component or package named) reaches its manifest receivers too, on the
main thread, as a device delivers it; Robolectric delivers an app's broadcasts to runtime receivers
alone, which is also all an implicit one reaches on a device since API 26.

**Launch modes.** A start does what the target's manifest `android:launchMode` and the intent's
flags make it do on a device (`LaunchModes`, tested without the framework in `LaunchModesTest`):

| Start | Outcome |
| --- | --- |
| `standard` | a new instance on top |
| `singleTop`, or `FLAG_ACTIVITY_SINGLE_TOP` | `onNewIntent` to the instance on top; a new one when it is lower down |
| `singleTask`, `singleInstance`, `singleInstancePerTask` | `onNewIntent` to the running instance, everything above it finished; a new one when none runs |
| `CLEAR_TOP` on a `standard` activity | everything above the topmost instance finishes, and it is replaced by a new one |
| `CLEAR_TOP` with `SINGLE_TOP`, or on any other launch mode | everything above it finishes and it gets `onNewIntent` |
| `REORDER_TO_FRONT` (ignored with `CLEAR_TOP`) | the running instance moves to the front, nothing finishes, and it gets `onNewIntent` |
| `CLEAR_TASK` | the app's activities on the display finish first, whatever else is set |
| `android:noHistory`, or `FLAG_ACTIVITY_NO_HISTORY` | the activity finishes as soon as another covers it or the app goes home |
| a launcher's start of a running app (`RESET_TASK_IF_NEEDED`) | the task comes forward; a `clearTaskOnLaunch` root has everything above it finished, and `finishOnTaskLaunch` activities finish |

The simulator keeps one task per display, so `singleInstance` does not get a task of its own: what
it starts goes on top of it. Each activity a start finishes is a `destroyed` event.

**Saved state and process death.** Three commands exercise the paths an app's state survives by:

- `recreate` re-creates the top activity as a configuration change it does not handle does
  (`onSaveInstanceState`, `onDestroy`, `onCreate` with the state); on the default display its
  `ViewModel`s survive, as they do on a device.
- `kill` is the system killing the app in the background (`am kill`, low memory): every activity
  is stopped and its state saved through a `Parcel`, as it leaves for the system server, then the
  activities and services go. The next start of the app — `launch`, the home screen's icon, any
  `startActivity` — re-creates the task from that state: the top activity resumes with it, those
  below it are created with theirs and stopped (on a device they wait until Back reaches them).
  What comes back is what `rememberSaveable`, `SavedStateHandle` and `onSaveInstanceState` kept;
  `ViewModel`s do not. A state that does not parcel (a value neither `Parcelable` nor
  `Serializable`) crashes a device's app at the first stop; `kill` reports it in `error` and
  restores nothing. One JVM cannot lose a process, so the `Application`, singletons and statics
  live on, and `onDestroy` runs where a dead process runs nothing.
- `savedState` returns the top activity's instance state: `bundle`, readable JSON (Compose's
  `rememberSaveable` values sit under `androidx.lifecycle.BundlableSavedStateRegistry.key`), and
  `savedState`, the parcelled bytes in base64. A resumed activity goes through `onPause`,
  `onSaveInstanceState` and `onStop` and back, as when the user leaves it and returns. Hand
  `savedState` back to `launch` or `startActivity` to create the activity from it — a screen in a
  known state, in any later session of the same build:

```jsonl
{"id":1,"cmd":"savedState"}
{"id":2,"cmd":"startActivity","forceStop":true,"intent":{"component":".MainActivity"},"savedState":"<base64 from 1>"}
```

**Startup** follows a device's order, through a Robolectric test environment of our own: the
manifest's content providers are created after `attachBaseContext()` and before
`Application.onCreate()`, so `androidx.startup` (WorkManager, OkHttp's platform) is ready when
`onCreate()` uses it. Before that, three things a device has and Robolectric does not are filled in:

- the manifest's `appComponentFactory`, which Robolectric reads from a source manifest and finds
  unset in an APK, comes from the framework's parse of the APK. The application, its content
  providers, and every activity, service and manifest receiver `Navigator` creates are built
  through that factory, as dependency-injected apps need (Cadence's Metro factory constructs its
  activities);
- the process name, unset for an APK too, defaults to the package as on a device: WorkManager
  compares it with its own to decide it may run work at all;
- a launcher declared as an `<activity-alias>` starts its `targetActivity`;
- a validated Wi-Fi network (or what `launch --network` names): `ConnectivityManager` answers
  from the simulator's own network model and each registered `NetworkCallback` is told what a
  device would tell it, so offline banners clear and `CONNECTED` work runs (see
  [Network, Wi-Fi and Bluetooth](#network-wi-fi-and-bluetooth));
- a binder for every manifest service, so the app's own `bindService` connects; the service is
  created and bound when the app first calls the binder. Robolectric matches a bind by its whole
  intent, so each bind's own intent is registered as the app makes it, resolved by component as
  on a device (Firebase Sessions binds with an action of `"0"`).

**Classes** come from the APK first, except Guava, which Robolectric's own code links against: an
app's older copy is not served to it (Now in Android's lacks `toImmutableList`). A release (R8)
APK's Guava is no older copy but a rewritten one — members added (`$r8$clinit`), constructors
changed, an interface merged into an unrelated class — and its code calls what only that copy has;
those packages run from the app's own copy, relocated ([below](#release-builds-and-the-apps-guava)).
A platform class
the simulated SDK lacks comes from the SDK's `android.jar` stub, the newest platform installed:
apps reference newer platform classes behind `SDK_INT` checks, which ART leaves unresolved and the
JVM's verifier does not. A class no installed platform has either (an app built against API 37, an
SDK with only `android-36`) gets an empty stand-in, named on stderr, when the app's code names it
(a name only asked for, as `LayoutInflater` asks for `android.widget.ViewStub`, stays missing): a `RuntimeException` or an
`Error` when its name ends that way, as a `catch` needs, and otherwise an interface, which the
verifier accepts any value for. Guarded code that did run fails at its first call into one
(`NoSuchMethodError`), where the real stub throws "Stub!"; installing the platform the app
compiles against gives it the real stub. `android.support`, `android.arch` and
`android.databinding` are libraries' names, not the platform's, and stay missing.

## Form factors

`launch` reads the APK's binary manifest and its dex for the device it was built for, and picks the
display and the input that device has. `--form-factor phone|wear|tv|glimmer|xr|quest|car` overrides the
detection, `--qualifiers` the display.

| Form factor | Detected by | Display | Input beyond touch |
| --- | --- | --- | --- |
| phone | anything else | `w360dp-h640dp-hdpi` | |
| wear | a required `<uses-feature android:name="android.hardware.type.watch">` | `w227dp-h227dp-round-watch-xhdpi`, 454×454, drawn round | `rotary` (the crown) |
| tv | a required `<uses-feature android:name="android.software.leanback">`, a `LEANBACK_LAUNCHER` activity with no `LAUNCHER`, or a single-launcher APK whose launcher carries `LEANBACK_LAUNCHER` alongside TV signals (`leanback`, `touchscreen required="false"`, or `androidx.tv` / `androidx.leanback` code) | `w960dp-h540dp-large-land-television-xhdpi-dpad`, 1080p Android TV (1920×1080 at 320 dpi) in the `television` UI mode | D-pad (`key`) |
| glimmer | an activity whose `requiredDisplayCategory` is `xr_projected`, or code referencing `androidx.xr.glimmer` | `w450dp-h394dp-small-land-night-mdpi-finger-dpad`, the AI glasses emulator's projected display (450×394 at 160 dpi) | `touchpad` (the glasses' touchpad) |
| xr | a required `<uses-feature android:name="android.software.xr.api.*">` (one with `required="false"`, or code referencing `androidx.xr.compose` / `androidx.xr.scenecore` alone, is a phone app's optional spatial mode, and stays a phone) | `w1024dp-h640dp-large-land-night-xhdpi`, the Android XR emulator's Home Space panel (2048×1280 at 320 dpi) | |
| quest | a required `<uses-feature android:name="android.hardware.vr.headtracking">`, or a `com.oculus.intent.category.VR` activity with no phone-only `LAUNCHER` | `w1024dp-h640dp-large-land-night-xhdpi`, a Meta Quest Horizon OS 2D panel (2048×1280 at 320 dpi) | |
| car | a required `<uses-feature android:name="android.hardware.type.automotive">` (Android Automotive OS), or a Car App Library `CarAppService` in an APK with no launcher activity (a phone app that adds Android Auto stays a phone) | `w1024dp-h768dp-land-car-mdpi`, the AAOS emulator's landscape panel in the `car` UI mode | the car host's back |

**Wear.** The display is Android Studio's `wearos_large_round`, with the `round` and `watch`
qualifiers, so `Configuration.isScreenRound()` and the `watch` UI mode read as on a watch and Wear
Compose lays out for a round screen. As the preview renderer does for a round `@Preview`, a
`screenshot` is cropped to the inscribed circle, transparent outside it (`"square":true` keeps the
corners), and the window paints the corners black. `rotary` sends the crown's rotary-encoder
`ACTION_SCROLL` events to the focused view, which is what `rotaryScrollable` (Wear's
`ScalingLazyColumn` and `TransformingLazyColumn`) scrolls on: Robolectric's `UiAutomation` would
deliver them as touches.

**TV.** The display is a 1080p Android TV (`960×540dp` at `xhdpi`, 1920×1080 px) in the `television`
UI mode with `dpad` navigation, and `PackageManager` reports `android.software.leanback` and
`android.hardware.type.television`. Launch resolves `CATEGORY_LEANBACK_LAUNCHER` before falling back
to `CATEGORY_LAUNCHER`, so a phone app that adds a separate TV activity stays a phone by default and
starts its TV activity under `--form-factor tv`. A TV has no touchscreen, so its windows start out
of touch mode: each window's first layout gives its default view focus, and the first focusable
item shows its focused state before any D-pad press. (A car's panel is a touchscreen: its windows
start in touch mode, as a phone's do, until the **Car** panel turns its touchscreen off: see "The car panel" below.) The **TV remote** control panel, on every TV launch,
is laid out like a remote and presses its keys as `key` does: the round D-pad with OK in the middle
(`DPAD_UP`, `DPAD_LEFT`, `DPAD_CENTER`, `DPAD_RIGHT`, `DPAD_DOWN`), then Back, Home (which goes home
only with `--launcher`) and Play / pause, with the last key pressed beneath them. An agent presses
one with `{"cmd":"controls","op":"set","panel":"tv-remote","key":"DPAD_DOWN","value":true}`, or
with `key` directly. `tap` is a touch, which an app made for the remote (Compose for TV's buttons and
cards among them) ignores, as on a device. To use a control by its name,
`{"cmd":"focus","op":"to","label":"Settings"}` moves focus to it with the D-pad and
`{"cmd":"focus","op":"activate"}` presses OK.

**Glimmer.** Jetpack Compose Glimmer is plain Compose: the app runs as is, on the glasses display, a
pure-black additive canvas, and its cards and list items answer `tap`. On glasses a person
reaches them with the touchpad instead: `touchpad` strokes it, as the glasses' companion replays
their touchpad on the phone (see below). When the app declares an
activity for the projected display, as a glasses app beside its phone launcher does, that activity
is started instead of the launcher (on a device the phone app sends it to the glasses); otherwise,
as with `--form-factor glimmer` on an app without one, the launcher is. Launched as a phone
(`--form-factor phone`), an app that declares a projected activity gets a pair of glasses
connected (the simulator reads the APK's manifest for it, so every launcher, the service's
included, connects them alike), as the AI glasses emulator's companion (Glasses Core) connects them: a virtual device
named `ProjectionDevice-Glasses Simulator` with a display, `ProjectionDisplay` (450×394 at
160 dpi). Jetpack XR's `ProjectedContext` matches the device by its `ProjectionDevice` prefix and
the display by its exact name, and `getProjectedDeviceName` returns the whole device name. So
`isProjectedDeviceConnected` reads true, `createProjectedActivityOptions` names that display, and
the phone half's "show on glasses" starts the projected activity there, in the phone app's own
process as on the emulator pair, beside the phone, where `screenshot` (`"display":"all"`), `tap`
and `hierarchy` reach it by its display id.

**The glasses' touchpad.** On the emulator pair the glasses stream their touchpad's raw touches to
the phone, where Glasses Core replays them from a virtual navigation touchpad on the glasses'
display (`projection-vnt-N`: sources `TOUCHPAD | TOUCH_NAVIGATION`, raw X 0–1541 and Y 0–296).
`touchpad` does the same: `{"cmd":"touchpad","gesture":"swipe_forward"}` (or `swipe_backward`,
`swipe_up`, `swipe_down`, `tap`), a stroke of its own (`x1`, `y1`, `x2`, `y2`), or a tap at `x`,
`y`, in touchpad coordinates, from a touchpad registered with those ranges, so Compose takes X as
the stroke's primary axis. The `SOURCE_TOUCH_NAVIGATION` events go to the focused view of the
display's focused window, by default the connected glasses' display, else the default display.
A window on the glasses' display starts out of touch mode, as on a display nobody touches, so its
first layout gives its default view focus: the first focusable Glimmer card or list item is
focused, with its focused border and ambient highlight, before any stroke. Compose turns the
stroke into an indirect pointer event for the focused node: a Glimmer list moves its focus on a
swipe forward or backward (about two items for the default 220-pixel swipe) and clicks the
focused item on a tap. `adb shell input
touchnavigation tap|swipe` sends the same.

```
→ {"id":1,"cmd":"touchpad","gesture":"swipe_forward"}
← {"id":1,"ok":true,"result":{"gesture":"swipe_forward","display":1,"x1":661,"y1":148.5,"x2":881,"y2":148.5,"durationMs":150}}
→ {"id":2,"cmd":"touchpad","gesture":"tap"}
```

In the glasses display's window (display 1 on a phone launch, the window itself on a `glimmer`
launch) the keyboard stands in for the touchpad: → and ← swipe forward and backward, ↑ and ↓ swipe
up and down, and Enter or Space taps. A key held down repeats at the strokes' pace. With a
modifier held, a key is the window's own (zoom) or goes to the app as before. The mouse wheel
strokes it too, down forward and up backward, at most one stroke every 150 ms.

**Seeing the glasses.** Each way of running an app shows the glasses' display beside the phone's:

- A windowed launch (and `--adb`) opens a window for the glasses as soon as they connect, titled
  `Glasses — display 1`. Closing it leaves the glasses connected.
- `--desktop` on a `glimmer` launch sizes the app's window to the glasses' display (450×394 dp,
  `small-land-night`, at the screen's density) and fixes it there: no resizing, no rotation. Its
  wheel, arrows, Enter and Space stroke the touchpad. On a phone launch whose app declares a
  projected activity, a second window shows the glasses' display beside the app's, on its left;
  it takes clicks, the wheel and the keys above, and Escape or Backspace goes back on the glasses.
- `remote run --window` puts a Phone / Glasses switch above a device with the glasses connected,
  as the service's page does; on Glasses the wheel and the keys above stroke the touchpad.

**The glasses' D-pad.** Glasses Core also gives each glasses display a virtual D-pad,
`projection-dpad-N` (`KEYBOARD | DPAD`). A D-pad key sent there by `key` (or `adb shell input -d
<id> keyevent`) comes from that device, with its sources, and the window first leaves touch mode,
so Compose moves focus with it as on the glasses. Other keys go as they would anywhere else.

**Glasses Core's Projected service.** Jetpack XR's `androidx.xr.projected` talks to the glasses
through a system service of Glasses Core's: `ProjectedDeviceController`, the battery and device
state, the camera button and the glasses' permission prompt all bind to it, and without one
`ProjectedDeviceController.create` fails with "System doesn't include a service supporting
Projected XR devices." With projected glasses (a phone launch of an app with a projected activity,
or a `glimmer` launch) the glasses plugin (`simulator/glasses`) installs a stand-in for it: a
platform-signed system package, `com.google.android.glasses.core`, with the two services Jetpack XR
looks for (`androidx.xr.projected.ACTION_BIND`, found as the one system service for its action, and
`ACTION_ENGAGEMENT_BIND`), speaking version 1 of `androidx.xr.projected.platform`'s stable AIDL.
The glasses report a display, no audio devices, 80 % battery and the active state; visuals and
audio are on; a permission request is allowed, with a pending intent for the glasses' prompt. An
activity started on the glasses' display is that virtual device's context
(`Context.getDeviceId()`), so `ProjectedContext.isProjectedDeviceContext` reads true there.

**The glasses panel.** The plugin's control panel, **AI glasses**, drives that display from the
desktop window or a page: the touchpad (swipe backward and forward, up and down, tap), the D-pad
and back on the glasses' display, the camera button, and the glasses' state: active, visuals,
audio, battery level and charging. It shows which display it drives, whether the app is connected
to the glasses' service and the last camera or touchpad input. The same state is the `glasses`
command:

```
→ {"id":1,"cmd":"glasses","batteryLevel":15,"charging":false}
→ {"id":2,"cmd":"glasses","active":false}
→ {"id":3,"cmd":"glasses","action":"camera"}
← {"id":3,"ok":true,"result":{"display":1,"deviceName":"ProjectionDevice-Glasses Simulator","active":false,"batteryLevel":15,"charging":false,"visualsOn":true,"audioOn":true,…,"lastInput":"camera: 1 listener(s)"}}
```

Each change reaches the app's listeners as the real service sends it: battery and device state,
the engagement mode's visuals and audio flags, and the camera button as `TOGGLE_APP_CAMERA` to an
input listener, or else to the app's registered input receiver.

Not simulated, beside what a real pair has:

- the glasses' system UI display (`ProjectionDisplaySysui`, 450×450, private), and the display
  flags Glasses Core's displays carry (`TRUSTED`, `ALWAYS_UNLOCKED`, `TOUCH_FEEDBACK_DISABLED`,
  30 fps);
- the glasses' sensors (Glasses Core gives the virtual device an accelerometer, gyroscope,
  magnetometer, light, temperature and game rotation vector), camera and microphone, and the
  projected device's own permissions and system services (`createProjectedDeviceContext` returns
  a context whose services are the phone's).

The `glimmer` display is the projected display's configuration (`small`, `night`, `dpad`
navigation). The Glimmer previews' `AI_GLASSES_DEVICE_SPEC`, 960×720 at 30 pixels per degree, is
larger than the emulator's display.

**XR.** An Android XR app launches on a landscape `1024×640dp` (`2048×1280` at `xhdpi`) headset
display, reporting the Jetpack XR system features (`android.software.xr.api.spatial`,
`android.software.xr.api.openxr`) and headset input features (`controller`, `hand_tracking`,
`eye_tracking`). The XR plugin (`:simulator-xr`) activates on `--form-factor xr` and registers
Jetpack XR 1.x `ServiceLoader` providers for `SceneRuntime`, `RenderingRuntime`, and
`PerceptionRuntime`, so `Session.create(activity)` succeeds without an emulator or native OpenXR
driver.

An app starts in Home Space by default (or directly in Full Space if the manifest declares
`android.window.PROPERTY_XR_ACTIVITY_START_MODE` as `XR_ACTIVITY_START_MODE_FULL_SPACE_MANAGED` /
`UNMANAGED`, or with `-Dcomposeai.simulator.xrSpace=full`). Calling `requestFullSpace()` transitions
`SpatialCapabilities` to all capabilities enabled and `ActivitySpace.bounds` to infinity, hides the
main window when a `Subspace` takes over, and attaches each `SpatialPanel` and `Orbiter` view to
`WindowManager`. In Full Space, the spatial compositor projects every visible panel in 3D
perspective over a dim passthrough room with floor grid and room wall guides, routes pointer taps,
drags, and scrolls back through inverse homography to the hit panel, and projects accessibility
bounds so `hierarchy`, `find`, and `tap` work on 3D panels. ARCore perception exposes the headset's
`ArDevice` head pose, simulated room planes (floor, front/left/right walls, table), raycast
`hitTest`, and locally persisted `Anchor`s (`AnchorEntity`).

The **Android XR** control panel and the `xr` control-channel command switch between Home and Full
Space (`space: "home" | "full"`), orbit the 3D viewpoint (`yaw`, `pitch`, `distance`, `focus`,
`action: "reset"`), adjust passthrough dimming and room guides (`passthroughOpacity`, `roomGuides`),
and move the ARCore head pose (`head: {x, y, z, yaw, pitch}`):

```json
→ {"id":1,"cmd":"xr","space":"full","yaw":-18,"pitch":-4,"distance":1.6}
→ {"id":2,"cmd":"xr","head":{"x":0.0,"y":0.0,"z":1.3,"yaw":15}}
→ {"id":3,"cmd":"xr","action":"reset"}
```

3D glTF / custom mesh rendering (`GltfEntity`, `MeshEntity`), stereo eye rendering, and hand/eye
skeleton tracking remain stubbed.

**Quest.** A Meta Quest 2D panel app runs on a landscape `1024×640dp` (`2048×1280` at `xhdpi`)
`night` panel, with `PackageManager` reporting `android.hardware.vr.headtracking` and
`oculus.hardware.standalone_vr`. Launch resolves `com.oculus.intent.category.VR` before falling back
to `CATEGORY_LAUNCHER`, so a phone app that also declares a Quest VR activity stays a phone by
default and opens its VR activity under `--form-factor quest`. Meta Spatial SDK activities
(`AppSystemActivity`, `MRUKFeature`, `VRFeature`) still require Horizon OS's native runtime and
cannot start under Robolectric.

**Car.** An Android Automotive OS app with activities of its own runs as any app does, on the car
display in the `car` UI mode, with `android.hardware.type.automotive`,
`android.software.car.templates_host`, a `car_service` (`android.car.ICar` / `ICarProperty` /
`ICarUxRestrictionsManager`) binder, and `content://androidx.car.app.connection` (`CarConnection`)
reporting `CONNECTION_TYPE_NATIVE`. A projected Android Auto phone app launched with
`--form-factor car` reports `android.software.car.templates_host` and `CONNECTION_TYPE_PROJECTION`
without `android.hardware.type.automotive`, so apps and `CarHardwareManager` take their projected
Android Auto path rather than looking for `app-automotive`.

A Car App Library app (Android Auto, or AAOS templates) has no activity to start: the simulator is
its templates host (`:simulator-car`'s `CarHostActivity`, started in place of a launcher). It binds
the app's `CarAppService` and speaks the library's host AIDL in process — the handshake at the
app's latest car API level, `onAppCreate` / start / resume, `IAppHost`, `IConstraintHost`
(`ConstraintManager`), `INavigationHost` (`NavigationManager`), and `ICarHardwareHost`, then the
`app` manager's template — with the app's own car-app classes, reflectively, so any library version
works. It draws `ListTemplate` (single or sectioned), `GridTemplate`, `PaneTemplate`,
`MessageTemplate`, `LongMessageTemplate`, `PlaceListMapTemplate`, `TabTemplate`, `SearchTemplate`,
`SignInTemplate`, `SectionedItemTemplate`, `MapWithContentTemplate`, and `NavigationTemplate` as
plain views: the header (its back or app-icon action, title and end actions), the action strip,
tabs, search/sign-in inputs, rows with their texts (`DistanceSpan` and `DurationSpan` expanded),
secondary actions and toggles, grid items in a grid (a section's too), and actions, a list's or
grid's own floating over it. Images draw where the template has them (`CarIcon`, the app's own or a
standard one, in its tint), and an action in its `CarColor` background; an action with only an icon
is described by the icon's resource name, or `(icon)`. A tap sends the item's click (a toggle's
checked change, a tab selection, search/input submit, or a selectable list's selection of its row)
to the app, `back` is the host's back (`IAppManager.onBackPressed`), and the app's `invalidate()`
and screen-stack changes draw the new template. `CarToast` shows as a toast. `samples/car` is a
small app to try it on.

**The car panel.** A car is a touchscreen by default, as the AAOS emulator is: its windows start in
touch mode, with nothing focused. The **Car** control panel's **Touchscreen** toggle turns it off,
for a car driven by a rotary controller alone: the car's windows leave touch mode, each gives its
default view focus, so the first item shows focused, and new windows start out of touch mode.
`key` (`DPAD_UP`, `DPAD_DOWN`, …) then moves the focus, as a controller's nudges do. Turning it back on returns the windows to touch mode. Agents set it with
`controls`:

```
→ {"id":1,"cmd":"controls","op":"set","panel":"car","key":"touchscreen","value":false}
```

Under the toggle, the panel draws the car's rotary controller from above: a round pad that nudges
the knob four ways (`nudgeUp`, `nudgeLeft`, `nudgeRight`, `nudgeDown`, sent as the D-pad keys) and
pushes it to select (`select`, `DPAD_CENTER`), a turn either side of it (`rotateLeft`,
`rotateRight`) and Back (`back`), with the last one pressed beneath. A turn moves the focus to the
previous or next item, which is what Android Automotive's rotary service makes of one; the simulator
has no rotary service, so it sends Shift+Tab and Tab. Each is an action:
`{"cmd":"controls","op":"set","panel":"car","key":"rotateRight","value":true}`.

A `PlaceListMapTemplate` draws a map above its list: the anchor and each row's `Place`, plotted
on a Web-Mercator map fitted to them and labelled with the place's marker label (else the row's
number), over a plain grid or, with `--map-tiles osm`, OpenStreetMap's tiles
([Map tiles](#map-tiles)); its description (`map: anchor (…); 1 <title> (lat, lng); …`)
is what `hierarchy` and `find` read. As a car's host does, it shows the first 6 rows and places,
matching the limits `IConstraintHost` reports to `ConstraintManager`, and says on stderr how many
it left out. `CarContext.startCarApp` is answered as a car's host answers
it: an intent for the app's own car app goes to its session's `onNewIntent`; `ACTION_NAVIGATE` (a
`geo:` URI) opens the car's navigation app and `ACTION_DIAL` / `ACTION_CALL` (a `tel:` URI) its
phone app, which the simulator shows as a host screen ("Navigating to …", "Calling …") that back or
its end action leaves; anything else starts as an activity. Each is a `car` event, `op:
"startCarApp"`, with what `handled` it (`newIntent`, `navigation`, `phone`, `activity`), the
`action` and the `data`.

Not simulated for a car: colour and icon spans in texts (`ForegroundCarColorSpan`, `CarIconSpan`),
the limit of five templates in a task (a real host closes an app that goes past it), the navigation
and map templates' surfaces (`setSurfaceCallback`), alerts, the microphone and location from the
host, live vehicle telemetry values from `CarHardwareManager` (the manager initializes cleanly on
both AAOS and projected Android Auto with empty property lists), and media apps
(`MediaBrowserService`, which Android Auto draws itself). Host validation is the simulator's: it
replaces the app's `HostValidator` with `ALLOW_ALL_HOSTS_VALIDATOR`, so an app that allow-lists
Android Auto's and AAOS's signed hosts runs unchanged. The app's template is read from its
`ScreenManager` rather than through the library's serialization, which Robolectric's `__robo_data__`
field on a `CarSpan` (`DistanceSpan`, `ForegroundCarColorSpan`) would fail. A phone app that also
has a `CarAppService` runs its phone UI by default; `--form-factor car` shows its car screen
instead.

## The control channel

Tests drive it through the [Python and Kotlin clients](TESTING.md), which add the UI helpers,
event waits and device peers every app's tests need.

With `--control stdio`, each line on stdin is one JSON command and each line on stdout is one JSON
object; everything else the app and Robolectric print goes to stderr, and so does anything a native
library writes to the simulator's stdout (Filament's logger, say). Closing stdin ends the
simulator.

For one-shot shell commands without MCP or a custom stdio harness, the built-in session daemon
(`start`, `cmd`, `events`, `logs`, `stop`, `sessions`) holds `--control stdio` open over a Unix
domain socket, demultiplexes unsolicited async events, and prints `id`-matched replies:

```sh
android-simulator start app-debug.apk               # defaults to --headless; pass --window to show it
android-simulator cmd tap --text "Open Now Playing"
android-simulator cmd --device watch '{"cmd":"hierarchy","flat":true}'
android-simulator events --event datalayer
android-simulator logs --tail 100
android-simulator stop
```

`stop` returns once the simulator has exited and its socket is gone, so a `start` straight after it
starts afresh; a `start` that finds a session still stopping (another client's `stop`) waits for it
to go rather than calling it running.

```
→ {"id":1,"cmd":"tap","text":"Open Now Playing"}
← {"event":"activity","state":"resumed","activity":"com.example.NowPlayingActivity",...}
← {"id":1,"ok":true,"result":{"x":183.5,"y":348,"node":{...}}}
→ {"id":2,"cmd":"screenshot","path":"/tmp/now-playing.png"}
← {"id":2,"ok":true,"result":{"width":540,"height":960,"path":"/tmp/now-playing.png"}}
```

Replies are `{"id":…,"ok":true,"result":{…}}` or `{"id":…,"ok":false,"error":"…"}`; an exception
the app throws while handling a command becomes an error reply, and the simulator keeps running.
Events arrive unasked: from the CLI, `launch` first (`apps`: each app's name on the channel, as
`phone`, `watch` or `phone/<package>`, so a client knows which `ready`s to wait for); then, for
each app whose simulator JVM starts, `started` (`device`: its name, `pid`: the JVM's), again with
the new `pid` when a `restart`, `update` or `reload` replaces it, and `exited` (`device`, `code`)
when it ends, or when a replacement fails to become ready: an app started on demand (`--apps`,
not among `launch`'s `apps`) or an app's other process (`phone/<process>`) starts only when first
needed and can exit while the session goes on; then `ready`
(once per app, with `info`), `activity` (`resumed` / `newIntent` /
`destroyed`, `stopped` when the app goes to the background, or `empty` when the last one
finishes), `service`, `providers`, `permissions`, `notification` (`posted` / `updated` /
`removed`), `log` (while `logcat` follows), `pick` and `handoff` ([below](#pickers-sharing-and-other-apps)),
`http` (an exchange the [network inspector](#inspecting-traffic) saw end), `navigation` (a Jetpack Navigation destination change with `destination`, `backStackDepth`, `visited` and `total`), `prompt`, `credentials` and `speak` ([below](#prompts-sign-in-and-the-keystore)), `usb` and `storage` ([below](#usb-devices-and-removable-storage)), `rfcomm` ([below](#network-wi-fi-and-bluetooth)), `alarm`, `job`
and `download` ([below](#alarms-jobs-and-downloads)), `error` for an intent the app sent that
nothing handles (and for a foreground service that misses its deadline), and with `--launcher` `home`, `widget` and `shortcut` on a phone (see [Home screen and
widgets](#home-screen-and-widgets)) or `surface`, `tile` and `widget` on a watch (see [Wear system
UI](#wear-system-ui)).

Commands run in order. Those that change the UI answer after `settleMs` of simulated time (default
250), so a `tap` followed by a `screenshot` sees the result; any command takes `settleMs`.

A stream of input (a monkey, a fuzzer, a replay) sends `"settleMs": 0`: the command then answers
as soon as it has run. A `tap` takes about 275 ms by default, 250 of it the settle. With
`"settleMs": 0` it takes about 1 ms where nothing redraws and 20 to 50 ms on a button, which is the
frames its ripple draws: the next command waits for the frame in progress, as input does on a
device.

An **ANR** is reported without a rule turned on: when app code keeps the main thread for five
seconds, the simulator sends an `error` event with `kind: anr`, the app's frame (`frame`), what it
waits on (`reason`: I/O, a sleep, a lock), how long (`ms`) and the main thread's `stack`, as a
crash's `error` event has. The log has `ANR in <package>` with the stack, and the
[`errors`](#the-control-channel) report lists it (area `anr`). The app is not ended: the event comes
once for each stall, and commands answer again when the main thread is free. `--anr-timeout
<seconds>` changes the five seconds; 0 turns the report off. Time spent while Robolectric
instruments a class the app loads does not count. The [`anr.*` findings](#runtime-findings---findings)
are the earlier, opt-in warnings (2 s, and any blocking call).

### Sharing a session

A person and an agent can use the same simulator at once. A simulator whose control channel is on
stdio (an IDE's, `start`'s, the MCP server's, with or without `--adb`) and a `--desktop` window can
be joined from the same account on the same machine:

```sh
android-simulator attach --list           # the sessions here, as JSON
android-simulator attach                  # join the only one; or name it: attach <name|pid>
```

`attach` is `--control stdio` again: commands on stdin, replies (with your own `id`s) and events on
stdout, starting with the `ready` of each app. Its end leaves the session running, as `quit` sent
through it does. An agent does the same with the MCP tool `simulator_attach`, and then
`simulator_command`, `simulator_screenshot` and `simulator_logs` as for a simulator it launched;
`simulator_stop` only leaves.

Each side hears what the other did, as an `input` event:
`{"event":"input","by":"agent","name":"Claude","cmd":"tap","x":183,"y":348}`. `by` is `person` (the
window), `agent` (joined) or `host` (whoever launched it). A touch is told once, as the tap, long
press or swipe it made; typed text by its `length` alone; reads not at all. `agent` events (`state`
`joined` or `left`) say who is there, and the desktop window shows them.

Each session listens on a Unix socket under the cache directory (`simulator/shared`) that only its
own user can open. Whoever joins can do everything the control channel can, as that user already
could. `ANDROID_SIMULATOR_SHARE=0` in a launch's environment turns it off, and
`ANDROID_SIMULATOR_SESSION_NAME` names the session. A plain windowed launch, with neither
`--desktop` nor `--control stdio`, has no channel to join. For a session on a server, see
[Joining a session someone shared](#joining-a-session-someone-shared).

Each command's arguments are in a JSON Schema,
[`docs/schema/android-simulator-control.schema.json`](schema/android-simulator-control.schema.json),
which this table and the Python client's `sim.commands` methods are generated from
([`scripts/control_protocol.py`](../scripts/control_protocol.py)).

<!-- control-protocol: generated from docs/schema/android-simulator-control.schema.json by scripts/control_protocol.py; edit the schema -->
| Command | Arguments | Does |
| --- | --- | --- |
| `info` | `display`? | package, version, SDK, form factor, qualifiers, `round`, display size, `display` (as below), top activity; with `--launcher`, `surface` (`app`, `home`, `drawer`, `picker`). With `display`, `width`, `height`, `density` and `activity` are that display's |
| `ping` | | uptime |
| `zoom` | `value`? (`in`, `out`, `actual`, `fit`, `"75%"` or `0.75`) | the window's [zoom](#running-an-apk-in-the-robolectric-simulator); returns `scale`, the device and shown sizes, where the display is on screen (`screenX`, `screenY`) and `alwaysOnTop`. Errors with `--headless` |
| `wait` | `ms` (or `settleMs`), `until`?, `quietMs`?, `display`? | lets the app run; with `"until":"still"`, until the screen (`display`'s, else the default display's) has stopped changing for `quietMs` (400), sampled at once and then once per quiet period (two equal frames prove it, so a screen already at rest answers after one quiet period), or `ms` (3000) has passed, answering `still`, `waitedMs` (the simulator's virtual clock) and `wallMs` (real time) |
| `screenshot` | `path`?, `display`? (an id, or `"all"`), `square`?, `app`?, `vision`?, `radius`? | PNG to `path`, else base64 in `png`; `"all"` writes one per display, `<path>-display<id>.png` beside `path`; a round display's is cropped to the circle unless `square`; on a [split screen](#split-screen) both halves, unless `app` asks for this app's alone; `vision` filters the image as a [colour-vision deficiency or blurred vision](#vision-deficiencies) sees it (`radius`: the blur's, in pixels) |
| `screenrecord` | `op`? (`start`, `stop`, `status`), `path`?, `format`? (`auto`, `mp4`, `gif`), `fps`?, `maxSeconds`?, `display`? | records a display as `adb shell screenrecord` does: `start` writes an MP4 (through the host's `ffmpeg` with `libx264`) or else an animated GIF to `path` (a `.gif` path is a GIF; the extension is made to match the format), `fps` times a second (MP4 15, GIF 10, at most 60), until `stop` or `maxSeconds` (default 180, `0` for none) and a `screenrecord` event with `state` `stopped`; `status` (the default with no `path`) says whether one runs. One at a time; a quit finishes it. Answers `path`, `format`, `width`, `height`, `fps`, `elapsedMs` and `frames` (screens captured) |
| `capture` | `start`?, `until`?, `path`?, `quietMs`?, `maxMs`?, `pollMs`?, `threshold`?, `tolerance`?, `maxFrames`?, `contactSheet`?, `columns`?, `thumbWidth`?, `semantics`?, `trace`? (`app`, `all`, a prefix, or `false`), `display`? | the frames that change between a start and an end, as [Capturing redraws](#capturing-redraws) describes: runs `start` (a command, `{"<cmd>":{…}}` or `{"cmd":…}`, a list of them, or `"now"`; a `wait`'s `ms`, an action's `settleMs` or a gesture still under way holds the next one while the capture samples), samples the screen every `pollMs` (16) of the simulator's clock and keeps a frame when its pixels changed (a channel by more than `tolerance`, on more than `threshold` of the pixels), until `until`: `"idle"` (the default: nothing changed for `quietMs`, 1000, and neither the main looper nor Compose has work due), `{"log":{"tag":…,"message":…}}`, `{"ms":…}`, `{"then":[…]}` (each action in turn once idle, then idle) or a list of them (whichever comes first; a time or a log line ends it whatever is left to run), or `maxMs` (15000). Writes `frame-NNN.png` (each with its metadata as PNG text), `contact-sheet.png` and `capture.json` to `path` (a directory); answers `frames`, `stoppedBy`, `clock` (`uptimeMs`, `wallMs`, `driftMs`, `lagStartMs`, `lagEndMs`, `ratio`), `actions`, `swaps`, `trace` and `frameList`: per frame `uptimeMs`, `sinceStartMs`, `wallMs`, `wallTime`, `clockLagMs`, `changedPixels`, `region`, `after` (the action before it), `afterInput`, the app's `trace` sections, and the semantics `added`, `removed`, `changed`, `moved` and `swaps` (capture.json has the nodes). Further commands wait until it ends |
| `displayList` | `path`?, `display`?, `reset`?, `whole`? | the frame as drawing operations ([`displaylist/1`](design/SIMULATOR_DISPLAY_LISTS.md)), a frontend redraws at its own scale; JSON to `path` (answering `ops` and `rasters` counts), else the frame itself. A display's images are sent once; `reset` sends them all again. A frame's `stream` and `seq` number a display's frames: a gap is a frame another reader took. `whole` is a frame of its own, every image in it, leaving the display's images as they were |
| `hierarchy` | `flat`?, `path`? (JSON written there), `format`? (`uiautomator`: the active window as the `xml` of a device's `uiautomator dump`) | windows → views and Compose semantics (via accessibility nodes): `cls`, `text`, `desc`, `resourceId`, `hint`, `state`, `bounds`, `flags` |
| `composition` | `count`? (true starts counting recompositions from zero, false stops), `display`? | the Compose tree (the Layout Inspector's): each Compose view's composables on screen, `name`, `file`, `line`, `package`, `lib` (a library's), `bounds`, `children`, and while counting `count`, the times each composed since counting began (per call site) |
| `data` | `kind`?, `record`?, `reset`?, `display`? | compose-preview-daemon's data products, read off the screen by the daemon's own extractors (the jars in `lib-extractors/`, each a `DataExtractor` it finds by `ServiceLoader`, run in the app's classloader): without `kind`, `kinds`, each with its `schemaVersion`; with it, `roots`, one per Compose root on screen, each with its `name`, its `bounds` on screen and that kind's `payload` (as the daemon writes it, for example `layout/inspector`'s layout tree) or an `error`. A kind that accrues while the app runs (`compose/recomposition`) is recorded: `record` true starts it on each Compose root on screen (each root says whether it is: `recordingOn`), false stops it; while it records, a read answers with `recordingOn` and the payload since it started, or with `reset` since the last read |
| `theme` | `display`? | the Material themes and fonts on screen, in compose-preview-daemon's `compose/theme` and `fonts/used` shapes: `themes`, each a `MaterialTheme` the layouts on screen were composed under (the most used first), with its `system` (`material3`, `material`, `wear-material3`, `wear-material`), `resolvedTokens` (`colorScheme` role to `#AARRGGBB`, `typography` role to its style, `shapes` role to its description), `nodes` and `bounds`; and `fonts.fonts`, each family, weight and style the text on screen resolved, with `uses` and a few `samples` |
| `find` | selector | matching nodes |
| `nodeAt` | `x`, `y`, `display`? | the node drawn at that device pixel (the Layout Inspector's pick): the deepest one there in the top-most window, as `find` lists it; `null` where none is |
| `http` | `record`?, `clear`?, `exchange`? (an id it listed), `har`? (a path), `netlog`? (a path), `redact`? (true), `limit`? (50), `logcat`? (`none` / `basic` / `headers` / `body`), `replay`?, `replayMiss`?, `ignoreQueryParams`?, `matchBody`?, `routes`?, `addRoute`?, `clearRoutes`?, `resetReplay`? | the [network inspector](#inspecting-traffic) and [replay / fault injection](#network-replay-and-fault-injection): `recording`, `hook`, `kept`, `replay`, `routes` and the newest `exchanges`; with `exchange`, that one's headers and bodies; with `har`, a HAR 1.2 file of all kept; with `netlog`, a [Chrome NetLog](#chrome-netlog) of them and their sockets; with `logcat`, [each exchange in logcat](#debug-tools-without-them-in-the-apk) as it ends |
| `db` | `name`?, `sql`?, `args`? (bound in order), `limit`? (200), `write`? (false) | the app's SQLite databases, as Android Studio's Database Inspector: with no `sql`, each database (the files in `databases/` and every one the app has open, in-memory ones as `:memory:`) with its tables, views and columns; with `sql`, the statement's `columns` and `rows` (blobs as `{"base64":…}`), run on the app's live connection when it has the database open, else on the file read-only. A statement that writes needs `write`, and then Room's invalidation trackers refresh so observed queries re-emit ([below](#databases-and-datastore)) |
| `datastore` | `name`? | the app's Preferences DataStore files (`files/datastore/*.preferences_pb`) decoded to JSON: each key's `type` and `value`, for every store or the one `name` names |
| `navigation` | `clear`?, `display`? | live navigation state: `activity`, `activityBackStack`, `hook` (`hooked` / `skipped: …`), Jetpack Navigation `controllers` (their `graph.destinations`, `current` destination and `backStack`), active AndroidX `fragments`, and `coverage` (`destinationsVisited` / `destinationsTotal`, `unvisitedDestinations`, `activitiesVisited` / `activitiesTotal`, `fragmentsVisited`); `clear: true` resets visited counts |
| `pcap` | `path`? (starts a capture there), `stop`?, `summary`? | a [Wireshark capture](#wireshark-capture) of the app's TCP connections: `capturing`, `path`, `connections`, `packets`, `bytes`, `dropped`; with `summary`, `tshark`'s conversations and HTTP counts when it is installed |
| `inspector` | `open` (`network` or `layout`) | opens the window's Tools → Network or Layout Inspector for the person watching. Errors with `--headless` |
| `tap` | `x`,`y` or selector, `index`? | touch down/up at the point or the node's center |
| `longPress` | as `tap`, `durationMs`? | |
| `swipe` | `x1`,`y1`,`x2`,`y2`, `durationMs`?, `steps`?, `holdMs`? | `holdMs` holds still first, as a drag starts |
| `touch` | `action` (`down` / `move` / `up` / `cancel`; more fingers: `pointerDown` / `pointerUp`), `x`, `y`, `pointers`? (every finger down, each with `id`, `x`, `y`), `pointerIndex`? (which of them went down or up), `t`? (when the client saw it, in its own ms), `history`? (`[x, y, t]` samples a move stands for), `display`? | one pointer event, answered at once without settling: for relaying a person's touches as they happen (what the emulator gRPC endpoint of [`--adb`](#as-a-device-adb-and-android-studio) sends) |
| `rotary` | `delta`? (-1), `count`? (1), `intervalMs`? (20) | turns a watch's crown: rotary-encoder `ACTION_SCROLL`s to the focused view; negative scrolls down. The scroll animates: `wait` a second or two before a `screenshot` |
| `touchpad` | `gesture`? (`tap`, `swipe_forward`, `swipe_backward`, `swipe_up`, `swipe_down`), or `x1`,`y1`,`x2`,`y2`, or `x`,`y`; `durationMs`? (150, a tap 50), `display`? | a stroke on the AI glasses' touchpad, in its coordinates (X 0–1541, Y 0–296): `SOURCE_TOUCH_NAVIGATION` events to the focused view, by default on the glasses' display (see [Form factors](#form-factors)) |
| `key` | `key` (`"BACK"`, `"ENTER"`, a code, or an array of them), `longPress`? | key down/up; with `--launcher`, `HOME` goes home, as the window manager takes it before the app; `POWER`, `SLEEP` and `WAKEUP` are the [screen's](#screen-power-and-ambient-mode) |
| `back` | `display`? | Back, as the system delivers it (see [Back](#back)); `key BACK` and `adb shell input keyevent KEYCODE_BACK` do the same. The reply's `via` says how: `key`, `OnBackInvokedCallback`, `Activity.finish` or `system` |
| `text` | `text`, `replace`? | types into the focused field; with `replace: true` what the field held goes first: a `TextView` is emptied, any other field (a Compose text field, the device browser's page) is sent select-all and delete as a hardware keyboard's Ctrl+A and Delete, a frame apart so a field whose state the app holds takes the selection first (`cleared`: `editable` or `keys`) |
| `split` | `package`, or `action: "off"` | of [several apps on a device](#split-screen): this app and the one `package` names share the screen, this one first; `off` gives this one the whole screen again. Returns this app's `split` and `display` |
| `foreground` | `package`? | of [several apps on a device](#switching-between-them): this app, or the one `package` names, comes on the device's screen and the one there goes to the background; returns the `package` and `onScreen` |
| `launch` | `display`?, `savedState`? | starts the launcher activity; with `--launcher`, as tapping its icon: a running app's task comes forward; after a `kill`, the task is re-created from its saved state |
| `forceStop` | | destroys every activity and service and cancels notifications (see [adb](#adb-equivalents)) |
| `clearData` | | `forceStop`, deletes the app's data and external files, resets permissions |
| `kill` | | the system killing the app in the background: state saved, activities and services gone, the task re-created from the state on the next start (see [Saved state and process death](#how-it-works)) |
| `recreate` | `display`? | re-creates the top activity from its saved state, as an unhandled configuration change |
| `savedState` | `display`? | the top activity's instance state: `bundle` (JSON), `bytes`, and `savedState` (base64) for a later `startActivity` |
| `finish` | `display`? | finishes the top activity without a key press |
| `activities` | | the back stack, each activity with its `display` |
| `startActivity` | `intent`, `forceStop`?, `display`?, `savedState`? | deep links resolve through the manifest's real intent filters; `display` launches there, as `ActivityOptions.setLaunchDisplayId` does; the target's `launchMode` and the flags decide the stack ([launch modes](#how-it-works)); `savedState` (base64, from `savedState`) creates a new instance from that state |
| `startService` / `stopService` | `intent` | |
| `bindService` / `unbindService` | `intent` | `onBind`, reports the binder's interface |
| `services` | | running services, started/bound state, foreground notification |
| `broadcast` | `intent` | runtime-registered and manifest receivers; reports who received it |
| `notifications` / `notification` | see [Wear system UI](#wear-system-ui) | what the app posted, with keys and extras; tap, act on, reply to or dismiss one (any form factor) |
| `query` | `uri`, `projection`?, `selection`?, `args`?, `sort`?, `limit`? | a content provider query |
| `content` | `op` (`query` / `insert` / `update` / `delete`), `uri`, `values`?, as `query` | provider reads and writes; `values` is `{"col":value}` or `{"col":{"type":"long","value":1}}` |
| `settings` | `op` (`get` / `put` / `delete`), `namespace` (`system` / `secure` / `global`), `key`, `value`? | `Settings.*`; a put the system acts on is applied (below) |
| `network` | `mode`? (`wifi` / `cellular` / `ethernet` / `vpn` / `captive` / `bluetooth` / `wear` / `offline`), `wifi`?, `bluetooth`?, `data`?, `mobile`? (a `wear` watch's LTE: `none` / `off` / `auto` / `on`), `wifiWhenCharging`?, `airplane`?, `metered`?, `cellular`? (`5g` / `lte` / `3g` / `2g`), `downKbps`? / `upKbps`?, `latencyMs`?, `kbps`?, `block`? (hosts), `lanHosts`? (name → address), `dataSaver`? | the networks, radios and the app's real traffic ([below](#network-wi-fi-and-bluetooth)); returns the state |
| `networkSecurity` | `host`? (a name, or a list), `enforce`?, `userCertificates`? (PEM or DER files) | the app's [network security config](#network-security-config) (`source`, `base`, `domainConfigs`, `debugOverrides`), the cleartext requests it refused (`enforcement`) and the handshakes its trust anchors and pins refused (`trust`); with `host`, which configuration each host gets and whether it may use cleartext; with `userCertificates`, the device's user-installed CAs |
| `hosts` | `allow`? (a host, or a list), `deny`? (a host, or a list), `forget`? (a host, or a list) | answered by the CLI, with `--desktop --host-approval`: the hosts the sandboxed app asked for off `--allow-host` this session (`state` `pending` / `granted` / `denied`, `by`, `port`, the proxy's `connections` and `refused`); `allow` lets one through for the session (its subdomains too) and answers the connections waiting on it, `deny` refuses it, `forget` asks again next time ([below](#as-a-desktop-app)); on sim.coo.ee, the operator's, for an app whose config sets `hostApproval` ([SIMULATOR_SERVICE.md](SIMULATOR_SERVICE.md)) |
| `wifi` | `op` (`status` / `scan` / `connect` / `disconnect` / `request`), `networks`?, `ssid`?, `bssid`?, `rssi`?, `answer`?, `policy`?, `requestId`? | access points in range, the one associated with, and the app's peer-to-peer requests |
| `bluetooth` | `op` (`status` / `enable` / `disable` / `request` / `advertise` / `found` / `remove` / `bond` / `unbond` / `connect` / `battery` / `rfcomm` / `rfcommClose` / `notify` / `disconnect`), `address`?, `name`?, `rssi`?, `serviceUuids`?, `serviceData`?, `manufacturerData`?, `gatt`?, `characteristic`?, `value`?, `profiles`?, `uuids`? / `rfcomm`?, `socket`?, `battery`? / `level`?, `answer`?, `policy`? | the adapter, its enable dialog, peripherals in range and a GATT server behind each, classic audio devices (headphones) connecting over A2DP and HFP, and RFCOMM sockets to them ([below](#network-wi-fi-and-bluetooth)) |
| `usb` | `op` (`status` / `attach` / `detach` / `request`), `vendorId`?, `productId`?, `manufacturer`?, `product`?, `serial`?, `deviceClass`?, `permission`?, `storage`? (`{label, dir?, uuid?}`), `device`?, `policy`? / `answer`? / `requestId`? | USB devices plugged in and out, the system's open-with and permission dialogs, and a mass-storage device's removable volume ([below](#usb-devices-and-removable-storage)) |
| `instrument` | `op`? (`list` / `start` / `stop`), `run`, `component`, `apk`, `classes`, `target`? (`{package, apk, classes}`), `arguments`? (`{key: string}`), `package` | an instrumentation APK beside the app (`am instrument`), as a device tool's helper is run: `start` runs `component` from `apk`, its classes already converted to a JVM jar in `classes`, in a class loader and with a context of its own while the app stays up. It must instrument its own package, or with `target` another beside the app (its `package`, `apk` and `classes`). Each `sendStatus` and the result arrive as `instrumentation` events (`run`, `kind` `status` / `finished`, `code`, `results`). `stop` ends a package's runs (`stopped`); `list` gives those going (`runs`). The [adb device](#as-a-device-adb-and-android-studio) sends it |
| `deviceProcess` | `op`? (`list` / `start` / `stop` / `input` / `child`), `run`, `class`, `classes` (`[path]`), `arguments`? (`[string]`), `properties`?, `environment`?, `files`? (`{string: string}`), `code`?, `data`?, `end`?, `child`, `stdout`?, `stderr`? | a program run beside the app as `app_process` runs one on a device: `start` calls the `main` of `class` with `arguments`, its `classes` (JVM jars, converted already) in a class loader and on threads of its own. `System.exit`, the standard streams, the main looper and child processes are the run's, not the simulator's; `files` maps a device directory to the host's. It arrives as `deviceProcess` events (`run`, `kind`): `stdout` / `stderr` with `data` (base64), `child` (a `command` it runs, which `child` commands answer: its output as it is written, then its `code`), `childInput` (`data`, `end`, or `kill`), and `exit` with its `code`. `input` writes to its standard input, `stop` kills it (`stopped`), `list` gives those going (`runs`). The [adb device](#as-a-device-adb-and-android-studio) sends it |
| `localSocket` | `op` (`find` / `reserve` / `release`), `name` (`localabstract:<name>`) | the device's local sockets (`LocalServerSocket`), each a Unix domain socket of the host's: `find` gives the `path` of the one a server listens on (null when none does), `reserve` a path for the caller to listen on, where the device's connections to the name then go, and `release` ends that. The [adb device](#as-a-device-adb-and-android-studio) sends it for `adb forward` and `adb reverse` |
| `logcat` | `op` (`dump` / `clear` / `follow` / `stop`), `filters`? (`{tag: level}`), `default`? (level), `regex`?, `tail`?, `since`?, `generation`? | the app's `android.util.Log`, as `threadtime` `lines` and as `entries` (`time`, `level`, `tag`, `message`, `pid`); `follow` streams each as a `log` event. A `dump`'s `next` is the `since` to ask with next time, for only what was logged after; send back its `generation` too (the log's clears) so that a clear since is noticed however far the log has grown again (`reset: true`, and the entries are from its start): how the viewer and the desktop window's Logcat poll without taking `adb logcat`'s follower |
| `errors` | `op`? (`list` / `clear`), `max`? | the run's error report: each distinct error once, with its `count`, as `errors` (`source`, `area`, `message`, `count`). `source` is `simulator` (what the simulator refused or failed to do for the app: a library that would not load, an API with nothing behind it), `network` (a host the app could not resolve or reach) or `app` (its own error and fatal logs, Java's and native code's, and its uncaught exceptions). Also `counts` per source, `dropped` (past the cap), and `summary`, the lines the simulator prints at the end of the run. `clear` starts the report again. See [SIMULATOR_ERRORS.md](design/SIMULATOR_ERRORS.md) |
| `serviceStubs` | `op`? (`list` / `clear`), `max`? | the system-service calls nothing answered: each method of a system service that Robolectric's `ServiceManager` answers from an empty proxy (null, zero or false) and the app reached, once, with its `count`, as `stubs` (`service`, `interface`, `method`, `returns`, `count`), the most called first. Also `methods`, `calls`, `services` (how many such services the app has asked for) and `truncated`. A call a shadow or a stand-in answers is not listed. `clear` starts the counts again. See [SIMULATOR_ERRORS.md](design/SIMULATOR_ERRORS.md#system-services-nothing-answers) |
| `leaks` | `op`? (`status` / `analyze` / `clear`), `wait`? (with `analyze`), `hprof`? (a path to keep the dump) | the [leak detector](#debug-tools-without-them-in-the-apk): `retained` (each `key`, `className`, `description`, `ageMs`), `pending`, `analyzing`, `analyses`, the `leaks` found so far by signature, `libraryLeaks` and the `last` analysis. `analyze` dumps the heap and runs Shark; with `wait`, the reply is the analysis (`applicationLeaks`, `libraryLeaks`, each with its leak `trace`), and otherwise it comes as a `leaks` event |
| `strictMode` | `op`? (`list` / `clear` / `enable`) | [StrictMode](#debug-tools-without-them-in-the-apk)'s violations under `--strict-mode` (or since `enable`): `enabled`, `total`, and `violations` (each `type`, `message`, `thread`, `count`, `stack`), grouped by kind and stack |
| `files` | `op` (`list` / `read` / `write` / `mkdir` / `delete` / `pull` / `push`), `path`, `to`? / `from`?, `text`? / `base64`?, `recursive`? | the app's storage; every answer carries `hostPath` |
| `getprop` | `name`? | `ro.build.*`, `ro.product.*` and a few more, from `Build` |
| `package` / `packages` | `filter`? | version, APK path, data dir, permission state / the one package |
| `shell` | `command` (an adb shell line) or `args` (its argv) | runs the [equivalent command](#adb-equivalents); replies `{command, result}` |
| `components` | | the manifest's activities, services, receivers, providers |
| `permissions` | `policy`? (`grant` / `deny` / `ask`), `grant`? / `deny`? (permission names), `answer`?, `requestId`?, `reset`? | how the app's runtime permission requests are answered ([below](#runtime-permissions)); `grant` / `deny` also apply now (a deny revokes); `answer` answers a request waiting under `ask`. Returns the policy, the per-permission answers, the waiting requests, the state of each requested permission, and which show a rationale or are denied for good |
| `appSettings` | `set`? (`{"<setting>": true \| false}`), `channels`? (`{"<id>": "none" \| "min" \| "low" \| "default" \| "high"}`) | the app's settings a device's Settings changes, each as the app reads it, and its channels' importance; `set` and `channels` change them, as the user does in Settings, and the reply names what `changed` ([below](#app-settings)) |
| `roles` | `grant`? / `revoke`? (a role or a list: `sms`, `dialer`, `browser`, `assistant`, `call_screening`, `call_redirection`, or `android.app.role.<NAME>`), `policy`? (`grant` \| `cancel`) | the app as the default for those roles, as the user picks one in Settings (`isRoleHeld`, `getRoleHolders`, and for SMS and the dialer `Telephony.Sms.getDefaultSmsPackage` and `TelecomManager.getDefaultDialerPackage`); `policy` is how the app's next `RoleManager.createRequestRoleIntent` is answered (`cancel` by default; never for the home role, which is `--home`'s). Replies `held`, `available` and `policy` |
| `sms` | `from`? (a number; `+15550100` by default), `body`?, `clear`? | a text message from `from` arrives, as a network delivers one in 3GPP PDUs: `SMS_DELIVER` to the default SMS app (`roles`), which stores it itself, or straight into the inbox otherwise, and `SMS_RECEIVED` to an app that holds `RECEIVE_SMS`. Replies `received` and `sent`: what the app sent through `SmsManager`, each reported sent (`RESULT_OK`) and delivered (a status report) to its pending intents; `clear` empties the list. The Telephony provider (`content://sms`, `content://mms`, `content://mms-sms`: messages, parts, conversations and canonical addresses) is in memory |
| `camera` | `image`? (a PNG or JPEG path; `null` or empty for the test card), `video`? (a video path, decoded by the host's `ffmpeg`: up to 60 s, its frame for each moment of the device's clock), `loop`? (with `video`; `false` holds its last frame), `frame`? (a JPEG or PNG as `{"base64": …}`: a live feed's next frame), `live`? (`false`: the feed stopped, back to the scene before it), `size`? (the scene's share of the frame, 0 to 1) | what the phone's cameras see. A phone has a back camera (`0`) and a front one (`1`, mirrored) for Camera2, CameraX and the old `Camera` API: a preview surface gets the scene at 15 frames a second, an `ImageReader` gets it as YUV, JPEG or RGBA images (a barcode scanner decodes a QR code shown here), autofocus locks, and a picture is the scene as a JPEG. The app starting to stream from a camera is a `camera` event (`state` `open`, `camera`, `facing`), and all of it stopping for a second is one with `state` `closed`: the browser viewer then asks the person whether to use their own camera (and the browser asks its permission), and the desktop app asks whether to use the computer's (through `ffmpeg`); either sends `frame`s only while the app streams. Replies `cameras`, `scene` (`live` for a feed), `video` (`frames`, `durationMs`, `loop`), `inUse`, `size`, `frames`, `images` (`acquired`, `released`) and `streaming` (each repeating request's targets). A code to scan should fill less of the frame (`size` 0.4) than an app's scan window |
| `microphone` | `tone`? (a sine wave's frequency in Hz; `0` for silence), `audio`? (a sound file's path, decoded by the host's `ffmpeg`; `null` or empty for silence), `loop`? (with `audio`; `false` is silence after it), `samples`? (16-bit little-endian mono PCM as `{"base64": …}`: a live feed's next samples), `rate`? (`samples`' rate, 8000 to 192000; default 48000), `live`? (`false`: the feed stopped, back to the sound before it) | what the phone's microphone hears, on the device's clock: an `AudioRecord` reads it at its own rate, channels and encoding, and a `MediaRecorder` records it into its file. The app starting to record is a `microphone` event (`state` `open`), and all of it stopping for a second is one with `state` `closed`: the browser viewer then asks the person whether to use their own microphone (and the browser asks its permission), and the desktop app asks whether to use the computer's (through `ffmpeg`); either sends `samples` only while the app records. A live feed that falls behind is heard as silence. Replies `source` (`silence`, `tone`, `audio` or `live`), `tone`, `durationMs` and `loop` (for `audio`), `liveMs` and `bufferedMs` (for `live`), `inUse` and `recording` |
| `toasts` | `clear`? | the toasts the app showed, oldest first, each with its `text` (null for a custom view), `duration` (`short` / `long`) and `time`; the last 50 are kept. Each is also a `toast` event as it shows. Robolectric draws no toast window, so neither a screenshot nor the hierarchy has one |
| `biometric` | `policy`? (`ask` / `succeed` / `cancel`), `answer`? (`succeed` / `fail` / `cancel` / `negative` / `lockout` / an error code), `requestId`?, `enrolled`?, `secure`? | the biometric prompt and the device-credential confirmation ([below](#prompts-sign-in-and-the-keystore)); `enrolled` and `secure` set what `BiometricManager` and `KeyguardManager` report |
| `speech` | `policy`? (`ask` / `cancel`), `text`? (a string or several), `cancel`?, `requestId`? | answers `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` with what was "said" |
| `credentials` | `policy`? (`auto` / `ask` / `cancel`), `answer`? (`continue`, `{"credentialId"}`, `anotherDevice`, `scanned`, `saveAnotherWay`, `{"provider"}`, `{"entry"}`, `reset`, `{"id","password"}`, `{"type","data"}`, `google`, `save`, `none`, `cancel`), `requestId`?, `save`? (`{"id","password"}`), `forget`? | Credential Manager's sign-in and save requests (API 34+), and the saved passwords; with Play services, passkeys go to Google Password Manager's sheets ([below](#passkeys-google-password-manager)), and enabled third-party providers' entries join them ([below](#third-party-credential-providers)) |
| `restoreCredential` | `action`? (`state` / `clear`), `package`?, `assetLinks`? (`rp.id` → statement list, `null` removes), `assetLinksMode`? (`report` / `enforce` / `off`), `largeBlob`? (`true` / `false`) | Restore Credentials' restore keys, one per app, each with its create's Digital Asset Links result, the asset-links mode and copies, and the recent calls ([below](#digital-asset-links---asset-links)); `clear` deletes the app's key, as an uninstall does; `assetLinks` supplies `assetlinks.json` copies read instead of the network; `largeBlob: false` plays Play services older than 26.43, which ignores the WebAuthn `largeBlob` extension ([below](#restore-credentials-largeblob)) |
| `passkeys` | `assetLinks`? (`rp.id` → statement list, `null` removes), `add`? (`{rpId, userId?, userName?, displayName?, account?, otherDevice?}`), `delete`? (a credential id), `clear`?, `otherDevice`? (`true` / `false`), `locked`? (`true` / `false`), `timeout`? (`true`: the next create) | Google Password Manager's passkeys (never their private keys), a nearby phone's for the QR code, and the `assetlinks.json` copies read instead of the network ([below](#passkeys-google-password-manager)); `add` seeds one as if made on another phone, `delete` removes one, `clear` all; `otherDevice` puts a phone nearby to scan the QR code; `locked` and `timeout` give GPM's own failures |
| `blockstore` | `action`? (`state` / `put` / `delete` / `e2ee` / `clear`), `key`?, `value`? / `base64`?, `cloud`?, `available`? | Block Store's entries; `put` `cloud: true` stores one as `setShouldBackupToCloud(true)`; `e2ee` is end-to-end encrypted backup's availability, which Restore Credentials shares |
| `backup` | `to`, `transport`? (`cloud` / `d2d` / `reinstall`) | the app's backup set, as `bmgr backupnow` makes it, by the manifest's rules, into the empty directory `to` ([below](#backup-restore-and-restore-credentials)) |
| `clipboard` | `text`?, `label`?, `clear`? | the primary clip: sets it, or reads it back |
| `alarms` | `fire`? (an index, or `"next"`), `exact`? (bool) | the alarms set through every context, soonest first, with `inMs`; `fire` delivers one now; `exact` grants or revokes exact alarms ([below](#alarms-jobs-and-downloads)) |
| `jobs` | `run`? (a job id) | the `JobScheduler` jobs pending and what each `waitingFor` (`latency`, `network`, `charging`, …); `run` starts one now |
| `downloads` | | the `DownloadManager` requests: `pending`, `running`, `successful` or `failed`, with destination and bytes |
| `pick` | `policy`? (`ask` / `cancel`), `answer`? (a request id, or `"next"`), `files`?, `path`?, `cancel`? | the documents, photo and camera pickers the app opened ([below](#pickers-sharing-and-other-apps)); without an answer, the policy and the requests waiting |
| `share` | `policy`? (`sheet` / `handoff`), `answer`? (`dismiss` / `copy` / a target's component, package or label) | the share sheet a phone draws when the app shares ([below](#pickers-sharing-and-other-apps)): answers it as a tap would, or sets whether shares draw it; without arguments, the policy and the sheet showing |
| `browser` | `answer`? (a page id, or `"next"`), `url`?, `cancel`? | with `--browser script`, the pages open in the device's browser ([below](#the-browser---browser)); `url` answers one with where the browser went, `cancel` closes it; without an answer, the mode and the open pages |
| `browser` (`--browser device`) | `url`?, `start`? | the device browser's open pages (`url`, `title`, `customTab`), and `available: false` with the `error` once its Chromium could not start; `start` starts it now rather than on the first link (`available` either way); `url` opens one, as a link from elsewhere does ([below](#the-browser---browser)) |
| `browser` (`--browser host`) | `op`? (`state` / `open` / `screenshot` / `fill` / `click` / `eval` / `wait` / `close`), `tab`?, `url`?, `selector`?, `value`?, `expression`?, `path`?, `timeoutMs`? (10000) | answered by the CLI: the host Chromium's tabs ([below](#the-browser---browser)); `state` (the default) lists `tabs` (`tab`, `url`, `title`, `opener`); `fill` types `value` into `selector`, `click` clicks it, `wait` waits for `selector` or for `url` in the tab's URL (`met`), `eval` returns the `value` of `expression`, `screenshot` writes a PNG to `path` (else base64 `png`). All but `state` and `open` act on `tab`, default the last opened still open |
| `webview` | `eval`?, `tab`?, `timeoutMs`? (10000) | the app's WebViews ([below](#webview---webview)): `tabs` (`tab`, `url`, `title`, `progress`, `canGoBack`, `attached`, `shown`, `interfaces`), `available` and why not; with `eval`, the script's value in `tab` (else the newest on screen, else the newest) as `evaluateJavascript` reports it (`result`, JSON) |
| `assistant` | `invoke`? (a capability, e.g. `actions.intent.OPEN_APP_FEATURE`), `params`? (built-in intent parameter → value) | the App Actions capabilities of the app's `shortcuts.xml`; `invoke` starts the activity the first fulfilling intent names, as Assistant does ([below](#app-actions-appsearch-and-app-functions)) |
| `appfunctions` | `execute`? (a function id), `params`? (JSON), `service`?, `describe`? | the app's `AppFunctionService`s and function ids; `describe` adds each function's `metadata` (description, JSON Schemas of its parameters and result); `execute` calls one (`--sdk 36`), replying with its result document |
| `qualifiers` | `value` (e.g. `+night`, `+fr-rFR`) | a configuration change on the top activity; one that changes the display's size makes it a new display, as `display size` does: upright, with no preset and no fold |
| `dataLayer` | `addCapability?`, `removeCapability?`, `oauthResponse?` | with `--pair`: this node, its peers and their capabilities, every data item, the open `ChannelClient` channels; adds or drops a capability of this node as if its `android_wear_capabilities` declared it; on the phone, `oauthResponse` answers the watch's open `RemoteAuthClient` request with that redirect URL |
| `companion` | `policy?` (`accept` / `reject` / `ask`), `answer?` (`accept` / `reject`), `requestId?`, `address?`, `disassociate?` (an id) | `CompanionDeviceManager`'s associations (each Data Layer peer is one, with a stable MAC; on the phone a watch has `DEVICE_PROFILE_WATCH`) and how `associate()` is answered: by policy (default `accept`, the first candidate: a peer, or a Bluetooth device in range that matches one of the request's device filters (address, name pattern, service UUIDs)), or with `ask` a `companion` event `{state: chooser, request}` that waits for `answer`. API 33+ answers `onAssociationCreated`; earlier APIs' chooser `IntentSender` is not driven, so `onFailure` |
| `auth` | `action`? (`signIn` / `signOut` / `appSignOut` / `addAccount` / `removeAccount` / `selectAccount` / `sms` / `clear`), `userId`?, `email`?, `displayName`?, `givenName`?, `familyName`?, `idToken`?, `accessToken`?, `serverAuthCode`?, `scopes`?, `signedIn`?, `accounts`?, `addAccount`?, `removeAccount`?, `selectAccount`?, `appSignedIn`? (a boolean or an account's email), `picker`? (`auto` / `ask` / `cancel`), `phoneHint`? (`pick` / `cancel`), `answer`? (`account` / `continue` / `cancel` / a status), `consent`?, `requestId`?, `errorCode`?, `fidoAvailable`?, `authorized`?, `serverClientIds`? (the registered web clients; `null` for any), `smsConsent`? (`allow` / `deny`), `message`?, `full`? | the device's Google accounts, the current one of which One Tap, `GoogleSignIn`, `AuthorizationClient` and Credential Manager's Sign in with Google ([above](#prompts-sign-in-and-the-keystore)) hand the app, and `SmsRetriever` / FIDO; `authorized` makes the account a returning user for `filterByAuthorizedAccounts`, and `signOut` clears it. `appSignedIn` is whether the app has signed in with legacy `GoogleSignIn`, `picker` is its account picker's policy and `answer` answers a waiting picker. Without an action it sets the fields given; the ID token is rebuilt from the account unless `idToken` is given; `clear` returns to the launch state; `full` adds tokens and scopes to the reply |
| `peer` | `op`? (`start` / `stop` / `status`), `name`, `command` (a list, or a string run by `sh -c`), `addresses`? / `address`?, `events`?, `dir`?, `env`? | a [peer](#peers): a process playing a device, given its device's events and running the commands it sends; `start` replies its `pid`, `stop` ends it and what it started |
| `configure` | `state` (a [device state](#device-state) document) | applies each section of the document as the command it names, in order; replies `applied` and `skipped` (sections this device has no command for) |
| `playServices` | `state`? (`installed` / `none` / `outdated` / `disabled` / `invalid`) | Google Play services as availability checks report it ([below](#google-play-services)); returns the state, status and version |
| `resize` | `widthDp`, `heightDp`, `density`? (`hdpi`, `420dpi`, or a number), `posture`?, `orientation`?, `hingeDp`? | resizes the display, as dragging a resizable emulator or a desktop window does; the window has no fold unless `posture` gives it one |
| `device` | `value` (`phone`, `foldable`, `foldable-folded`, `tablet`, `desktop`), `density`? | switches to a reference device's size and fold (a zero-width one, whatever hinge was set before), upright |
| `rotate` | `value`? (`0`/`90`/`180`/`270`, `portrait`, `landscape`; default a quarter turn) | turns the display; the fold turns with it. A phone also turns by itself for the top activity's fixed orientation ([below](#display-fold-and-device-state)) |
| `posture` | `value` (`none`, `flat`, `half-opened`, `book`, `tabletop`), `orientation`? (`vertical` / `horizontal`), `hingeDp`? | the fold the app's `WindowInfoTracker` reports; on an open foldable its hinge follows (180° flat, 90° half-opened) |
| `fold` | `value`? (`open`, `half`, `close`) or `angle`? (0 shut to 180 flat), `durationMs`? (800 for a named `value`, else 0; at most 60000) | turns a foldable's hinge ([below](#display-fold-and-device-state)), as a hand opens or closes it: below 30° the app is on the cover screen, from 30° the inner one, half-opened up to 150° and flat from there. Replies at once; `fold` events follow |
| `fontScale` | `value` | the system font size, as a configuration change |
| `display` | `size`? (`"WxH"` px or `reset`), `density`? (dpi or `reset`), `cutout`? (`none` | `punch-hole` | `tall` | `double` | `corner` | `waterfall`) | without arguments: size, density, orientation, rotation, font scale, night, locale, fold, cutout and qualifiers; with them, as `wm size` / `wm density`, or the display cutout an emulator cutout overlay gives it |
| `displays` | `action`? (`list`, `add`, `remove`, `change`), `display`, `name`?, `type`? (`external` / `virtual` / `rear`), `widthDp`?, `heightDp`?, `density`?, `qualifiers`? | the displays, and secondary ones plugged in, unplugged and resized; see [More than one display](#more-than-one-display) |
| `battery` | `level`?, `plugged`? (`ac` / `usb` / `wireless` / `none`) or `charging`?, `powerSave`? | `BatteryManager`, the sticky `BATTERY_CHANGED`, and the power connected / disconnected, low / okay (at 15% / 20%, as `BatteryService` does) and power-save broadcasts |
| `location` | `place`? or `lat` + `lng`, `locality`?, `adminArea`?, `country`?, `countryCode`?, `postalCode`?, `address`?, `accuracy`?, `altitude`?, `bearing`?, `speed`?; or `route`, `speed`? (a multiplier), `loop`?, `intervalMs`?, `metersPerSecond`?; or `op` (`get` / `status` / `pause` / `resume` / `stop`) | a fix from the platform's GPS, network and fused providers (and GMS fused location), shared across every context's `LocationManager`. Starts at Mountain View (matching the Android Emulator) unless `--location` (`COMPOSE_PREVIEW_SIMULATOR_LOCATION`, or `SIM_LOCATION` in `simulator-service`) sets another city, `lat,lng`, or `none`. `Geocoder` resolves built-in cities and custom places offline for both reverse and forward lookups. With `route`, plays a route back: a `.gpx`, `.kml` or `.geojson` file (absolute, or relative to the simulator's working directory; a `--state` file's or scenario's relative to that file) or a preset (`run`, `cycle`, `drive`) from the current fix, a fix every `intervalMs` (1000) of the simulator's clock, so `clock advance` steps through it; `speed` is then a multiplier. A `location` event reports each fix and each change of state; a fix of its own stops the route. See [Location routes](#location-routes) |
| `controls` | `op`? (`list` / `set`), `panel`, `key` + `value` or `values` | lists the control panels (`location`, on a watch `whs`, and plugins') with their controls, values and whether the app is using each, or sets values within each control's range; see [Control panels](#control-panels) |
| `splash` | `op`? (`state` / `show` / `hide`) | the splash screen's state and its last launch's; `show` holds the resumed activity's splash up until `hide`; see [Splash screen](#splash-screen) |
| `timezone` | `value` (`Asia/Tokyo`) | the default time zone, and `TIMEZONE_CHANGED` |
| `screen` / `ambient` / `tilt` / `wake` / `palm` / `sleep` | see [Screen power and ambient mode](#screen-power-and-ambient-mode) | the screen on, in ambient or off: `isInteractive`, `Display.getState()`, the screen broadcasts, the app's ambient callbacks and the wrist-tilt gesture |
| `home` | | with `--launcher`: the app goes to the background and the home screen shows; returns the grid and what is on it |
| `drawer` | `action`? (`open` / `close`) | the app drawer |
| `shortcuts` | `action`? (`list` / `open`), `activity`? | the app's static, dynamic and pinned shortcuts; `open` shows a launcher icon's long-press popup |
| `shortcut` | `shortcutId` | opens a shortcut, as tapping it in the popup does |
| `widgets` | | the app's widget providers (sizes, spans, resize mode, configure, preview) and the widgets placed |
| `widget` | `action` (`add` / `remove` / `resize` / `update` / `reconfigure` / `pin`), `provider`, `widgetId`, `cellX`? `cellY`? `spanX`? `spanY`?, `configure`?, `answer`? | places, removes, resizes and updates the app's widgets on the home screen; `pin` answers a `requestPinAppWidget` (`"answer":"accept"` / `"reject"`) |
| `picker` | `action`? (`open` / `close`) | the widget picker |
| `restart` | `keepData`? (true), `settle`? (true) | the app again in a fresh simulator JVM, its data kept; see [Restart and update](#restart-and-update) |
| `update` | `apk`, `keepData`? (true), `settle`? (true) | another APK (a rebuild) in a fresh simulator JVM, as `adb install -r` |
| `reload` | `full`?, `keepData`? (true), `settle`? (true) | with `--project`: compiles the edit and restarts the app on the changed classes; see [Live reload](#live-reload) |
| `restore` | `from`? (a `backup` set), `transport`? (`cloud`), `settle`? (true) | the app on a new phone: a fresh simulator JVM started from a backup set, or from one taken now ([below](#backup-restore-and-restore-credentials)) |
| `snapshotData` | `to` | copies the app's data directory and external storage to `to/data` and `to/external` (what `restart` keeps), Play services' data for the app (`play-services.json`), its `AndroidKeyStore` keys (`keystore.json`), and its runtime permissions (`permissions.json`: the grants, the policy, the per-permission answers and the dialog denials), which a restarted or updated app keeps as `adb install -r` does |
| `snapshot` | `save`, `overwrite`, `list`, `all`, `delete` | named full-state snapshots: `save` keeps what `snapshotData` copies (data, external storage, Play services data, permissions, app settings) under a name, per package, with the app's versionCode and the launch's `--state` document; `overwrite` replaces one of that name. `list` (the default; `all` for every package) and `delete`. `launch --from-snapshot <name>` starts from one, before `Application.onCreate()`, warning when it was saved by another versionCode |
| `quit` | | exits |
<!-- control-protocol: end -->

### Runtime permissions

A request — `ActivityResultContracts.RequestMultiplePermissions`, `RequestPermission`,
`Activity.requestPermissions`, `ActivityCompat.requestPermissions`, Accompanist — is answered in
place of the system's dialog, and its result reaches the activity the way the dialog's does:
`onRequestPermissionsResult`, and the `ActivityResultRegistry` with `EXTRA_PERMISSIONS` /
`EXTRA_PERMISSION_GRANT_RESULTS`, in request order with duplicates kept. What the permission
controller decides without a dialog is decided as on a device:

| A requested permission that is | gets | `by` |
| --- | --- | --- |
| already granted | granted, even under `deny` | `alreadyGranted` |
| not in the manifest | denied | `notInManifest` |
| not a runtime permission | its install-time state | `installTime` |
| denied twice in the dialog (Android 11's "don't ask again") | denied until `grant` or `reset` | `dontAskAgain` |
| in a group with one already granted (contacts, calendar, phone, SMS, nearby devices, storage) | granted | `groupGranted` |
| newer than the device (`POST_NOTIFICATIONS` below 13, `READ_MEDIA_VISUAL_USER_SELECTED` below 14, the Bluetooth ones below 12); `ACCESS_FINE_LOCATION` without `ACCESS_COARSE_LOCATION` (12+); background location asked with foreground location not yet granted, or before it (11+); `BODY_SENSORS_BACKGROUND` likewise before `BODY_SENSORS` (13+) | denied, with the platform's `reason` | `ignored` |

Everything else is the dialog's (`by: dialog`), answered by the permission's own `grant` / `deny`
answer, else the policy. Under `ask` the request waits: a `permissions` event with `state:
"waiting"`, its `requestId` and the permissions it `ask`s about, until `permissions` with `answer`:
`grant`, `deny`, `dismiss` (backed out: denied, not counted), `approximate` (coarse location only),
`selected` (`READ_MEDIA_VISUAL_USER_SELECTED` only, the 14+ partial photo access), or an object of
permission → `grant` / `deny` / `dismiss` for each one. Switching the policy back to `grant` or
`deny` answers what is waiting. A dialog deny is counted: after one,
`shouldShowRequestPermissionRationale` is true; after two it is false again and the permission is
denied without asking. `grant` (or `pm grant`) lifts that, as Settings does; `reset` forgets it.
Every request ends with a `permissions` event, `state: "answered"`, listing what was `granted` and
`denied` and, per permission, `by`, `rationale` and `dontAskAgain`:

```
→ {"id":1,"cmd":"permissions","policy":"ask"}
← {"event":"permissions","state":"waiting","requestId":3,"requestCode":7,"ask":["android.permission.ACCESS_FINE_LOCATION","android.permission.ACCESS_COARSE_LOCATION"],"results":[]}
→ {"id":2,"cmd":"permissions","answer":"approximate"}
← {"event":"permissions","state":"answered","requestId":3,"granted":["android.permission.ACCESS_COARSE_LOCATION"],"denied":["android.permission.ACCESS_FINE_LOCATION"],"results":[…]}
```

An empty request throws `IllegalArgumentException` in the app, as on a device; a second request
from an activity whose first is still waiting is cancelled (empty arrays), as the platform does.

### App settings

Some of what an app may do the system keeps for it, and only the user changes, in Settings: the
screens an app sends them to with `Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`,
`ACTION_REQUEST_SCHEDULE_EXACT_ALARM`, `ACTION_MANAGE_OVERLAY_PERMISSION` and the rest, and
whether its notifications and each of its channels are on. Each is held where the app's own call
reads it:

| Setting | The app reads it with | A fresh install | When it changes |
| --- | --- | --- | --- |
| `unrestrictedBattery` | `PowerManager.isIgnoringBatteryOptimizations` | `false` | |
| `exactAlarms` | `AlarmManager.canScheduleExactAlarms` (API 31+) and the `SCHEDULE_EXACT_ALARM` app op | whether the manifest asks for `SCHEDULE_EXACT_ALARM` or `USE_EXACT_ALARM` | a grant sends `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` to the app; a revocation sends nothing |
| `overlay` | `Settings.canDrawOverlays` and the `SYSTEM_ALERT_WINDOW` app op | `false` | |
| `writeSettings` | `Settings.System.canWrite` and the `WRITE_SETTINGS` app op | `false` | |
| `installUnknownApps` | `PackageManager.canRequestPackageInstalls` and the `REQUEST_INSTALL_PACKAGES` app op | `false` | |
| `allFilesAccess` | `Environment.isExternalStorageManager` (API 30+) and the `MANAGE_EXTERNAL_STORAGE` app op | `false` | |
| `fullScreenIntent` | `NotificationManager.canUseFullScreenIntent` (API 34+) | whether the manifest asks for `USE_FULL_SCREEN_INTENT` | |
| `notifications` | `NotificationManager.areNotificationsEnabled` | `true` | `ACTION_APP_BLOCK_STATE_CHANGED` with `EXTRA_BLOCKED_STATE` |
| a channel's importance | `NotificationChannel.getImportance` | as the app created it | blocking or unblocking one sends `ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED` with its id |

`write settings` and `all-files access` start denied, as on a device; Robolectric's app ops start
allowed, which is what an app saw before.

```
→ {"id":1,"cmd":"appSettings","set":{"unrestrictedBattery":true,"exactAlarms":true},"channels":{"news":"none"}}
← {"event":"appSettings","setting":"unrestrictedBattery","value":true}
← {"event":"appSettings","setting":"exactAlarms","value":true}
← {"event":"appSettings","channel":"news","importance":"none"}
← {"id":1,"ok":true,"result":{"unrestrictedBattery":true,"exactAlarms":true,"overlay":false,…,"channels":{"news":"none"},"changed":{…}}}
```

Each change is an `appSettings` event, however it was made: the command, `alarms` `exact`, or adb's
`appops set <package> <op> allow|deny` (for the ops above) and `dumpsys deviceidle whitelist
+<package>` / `-<package>` (`cmd deviceidle` too). A `restart` keeps them, as a device keeps an
app's settings when its process starts again, a channel's importance included: when the restarted
app creates the channel again, it gets the importance the user set, not the one it asks for. The
app's [other processes](#an-apps-other-processes) hold the same settings: each change the default
process makes reaches those running, and one that starts later finds them. Another app on the device cannot change them yet: the device's
Settings app ([system apps](#pickers-sharing-and-other-apps)) answers its requests with a result
code only, until it calls the platform's own privileged APIs (the next step of
[the design](design/SIMULATOR_SYSTEM_APPS.md)).

### Prompts, sign-in and the keystore

**Biometric prompts.** A `BiometricPrompt.authenticate` (androidx.biometric's, on API 28+) raises a
`prompt` event, `kind: biometric`, with its title, subtitle, description, negative button and
allowed authenticators. Under the `ask` policy (the default with `--control`) it waits for
`biometric` `answer`: `succeed`, `fail` (not recognised; the prompt stays up), `cancel`,
`negative` (the negative button, `ERROR_NEGATIVE_BUTTON`), `lockout`, or an error code. The
`succeed` and `cancel` policies answer at once (`cancel` is the default without `--control`).
`enrolled: false` makes `canAuthenticate` report no biometrics; `secure: true` gives the device a
screen lock, so `isDeviceSecure` is true and `createConfirmDeviceCredentialIntent` returns an intent
whose start is the same kind of prompt (`kind: deviceCredential`, `RESULT_OK` on `succeed`).

**Voice input.** `ACTION_RECOGNIZE_SPEECH` resolves (to Google's voice-input activity, as on most
devices) and raises a `prompt` event, `kind: speech`; `speech` `text` answers it with
`EXTRA_RESULTS` (and confidence scores), `cancel` backs out. **Text to speech** initialises as a
device's engine does (`onInit(SUCCESS)` on the main thread, the device's language available), and
each `speak` is a `speak` event, with the utterance's `onStart` and `onDone`; nothing is heard.
**The clipboard** is read and written with `clipboard`.

**Credential Manager** (API 34+, androidx.credentials' platform path): under the `auto` policy (the
default) a request for passwords gets the saved one, as one-tap sign-in does, and anything else
`TYPE_NO_CREDENTIAL` ("No credentials available."); a `CreatePasswordRequest` saves the password
for the next request. Passkeys go to Google Password Manager when the app has Play services
([below](#passkeys-google-password-manager)); without it, a passkey create is cancelled.
`credentials` `save` adds a password beforehand. Under `ask`
each request is a `credentials` event that waits for `answer`: `{"id","password"}`, any credential
as `{"type","data"}` (the bundle a provider returns, such as a passkey's
`androidx.credentials.BUNDLE_KEY_AUTHENTICATION_RESPONSE_JSON`), `save`, `none` or `cancel`.

**Sign in with Google** through Credential Manager (`GetGoogleIdOption`,
`GetSignInWithGoogleOption`, API 34+) is answered, under `auto`, with the device's Google account,
the one the `auth` command signs in and out (`simulator@example.com` by default): a
`GoogleIdTokenCredential` whose ID token is a JWT for the request's server client id (`aud`) and
`nonce`, signed by nobody, so a server that checks Google's signature rejects it (set one with
`auth` `idToken`). As on a device, `filterByAuthorizedAccounts = true` finds no account until it has
signed in to the app once (`auth` `authorized: true` makes it a returning user), and a signed-out
device has none. Under `ask`, `"answer":"google"` answers with it. Play services also refuses a `serverClientId`
that isn't one of the app's OAuth web clients in its Google Cloud project; `auth`
`serverClientIds` lists the registered ones (unset: any is accepted). For one it doesn't list,
`GetGoogleIdOption` is `NoCredentialException` "No credentials available" (Play services'
wording, without the framework's period) and `GetSignInWithGoogleOption` shows the account chooser
and then fails with `GetCredentialCancellationException` "[16] Account reauth failed.", as on an
emulator with Play services 26.48.32.

**`prepareGetCredential`** answers as for an app without the privileged
`CREDENTIAL_MANAGER_QUERY_CANDIDATE_CREDENTIALS`: `hasCredentialResults`, `hasAuthenticationResults`
and `hasRemoteResults` throw `SecurityException` "caller doesn't have the permission to query
credential results", and `getCredential` with its `PendingGetCredentialHandle` shows the prepared
request then, its sheets and answers as any get. **`clearCredentialState`** also tells every
enabled [third-party provider](#third-party-credential-providers) (`onClearCredentialState`)
before it answers.

**Legacy `GoogleSignIn`** separates the device's account from the app's sign-in, as a phone does.
A fresh install has the device's account but `getLastSignedInAccount` is null until the app signs in
with it. The sign-in is kept where Play services keeps it, in the app's own
`com.google.android.gms.signin` shared preferences, so a `restart` keeps it and a
[restore](#backup-restore-and-restore-credentials) brings it back only if the app's backup rules
include that file. The `GoogleSignInClient` from `GoogleSignIn.getClient` is answered without Play
services:

- `getSignInIntent` opens the account picker. Under the `auth` `picker` policy `auto` (the
  default) it picks the device's current account, or is cancelled when the device has none;
  `cancel` backs out every time. Under `ask` the picker is drawn over the app ("Choose an
  account", a row per account, Cancel), so a person in the window or an agent's `tap` on an
  account's email chooses, and Back cancels. It also raises a `prompt` event, `kind:
  googleSignIn`, with the `accounts` it offers, which `auth` `answer` resolves without a tap:
  `account` picks the current account, or the one `email` names (adding it first when the device
  does not have it, as the picker's "add account" does), `cancel` backs out, and a number fails
  with that status. An `errorCode` fails the picker at once. The account picked becomes the
  current one.
- The first time an account signs in to the app, Google asks for consent after the picker, and
  the simulator does the same under `ask`. The screen reads "Sign in to <app>", shows the account
  and says Google will share its name, email address, language preference and profile picture,
  with Continue and Cancel. A returning account, one that granted the app before (`authorized`),
  signs straight in from the picker, which makes a second sign-in one tap. The `prompt` event's
  `step` is `chooseAccount` or `consent`, the consent step carries the `account` and what it
  `shares`, and each of the picker's `accounts` says whether it is `authorized`. On the consent
  step, `answer` `continue` signs in and `cancel` backs out with `SIGN_IN_CANCELLED`, granting
  nothing, as does Back. `"answer":"account","consent":true` picks and consents in one command.
  `revokeAccess`, or `auth` `authorized: false`, makes the account new to the app again, as
  removing the app from the Google Account's third-party connections does. `auto` signs in
  without asking.
- `getSignedInAccountFromIntent` returns an already complete task, as Play services does. It holds
  the account the picker signed the app in with, `SIGN_IN_CANCELLED` (12501), or the error.
- `signOut` signs the app out and leaves the device's account. `silentSignIn` signs a returning
  user back in without the picker (`SIGN_IN_REQUIRED` otherwise). `revokeAccess` signs out and
  forgets the returning user.
- `auth` `appSignedIn: true` (also in a `--state` fixture) starts the app signed in, with the
  current account or, as `appSignedIn: "bob@example.com"`, with that one. `action: appSignOut`
  signs it out. A signed-in app is also a returning user (`authorized`), and the reply's
  `appAccount` is the email it signed in with.

**Authorization and the phone number hint.** As on a device:

- `AuthorizationClient.authorize` returns a result with a resolution, and no token, the first time
  the app asks for a scope: the app starts its `PendingIntent`, Play services' "Choose an account"
  screen (the picker, as `picker` sets it), and `getAuthorizationResultFromIntent` gives the token
  once an account is picked, or fails with `CANCELED` (16). Later requests for granted scopes
  have the token at once; `revokeAccess` and `signOut` forget the grants, which the reply lists as
  `grantedScopes`. Every app counts as registered in the Google Cloud console here, where a
  device would fail an unregistered one with `UNREGISTERED_ON_API_CONSOLE` (8).
- `SignInClient.getPhoneNumberHintIntent`'s sheet is answered by `auth` `phoneHint`: `pick` (the
  default) shares the device's number in E.164 (`telephony` `phoneNumber`, else an emulator's
  `+15551234567`), `cancel` backs out, so `getPhoneNumberFromIntent` throws `CANCELED` (16).

**The device's accounts.** The device can hold several Google accounts. The current one is what
One Tap, Credential Manager and `AuthorizationClient` hand out, and what the reply's `email` and
friends describe; the reply's `accounts` lists them all, the current one first.

- `addAccount` adds one, as an email or `{email, displayName, givenName, familyName, userId}`,
  the names made from the email when not given. It becomes current only on a device with none.
- `removeAccount` (an email) removes one. Removing the app's account signs the app out, and
  removing the current one makes the next current, or leaves the device signed out.
- `selectAccount` (an email) makes another account current.
- `accounts`, a list of emails or account objects, replaces them all, the first current. This is
  the way to set them in a `--state` fixture:
  `{"auth": {"picker": "ask", "accounts": ["ada@example.com", "bob@example.com"]}}`.
- Each is also an `action` with `email`, as in `{"cmd":"auth","action":"addAccount","email":…}`.
  `action: signOut` removes every account.

The Google sign-in control panel lists the accounts, adds and removes one by email, and sets
whether the app is signed in and the picker's policy.

**AndroidKeyStore** is a JCA provider of the simulator's: `KeyStore.getInstance("AndroidKeyStore")`,
`KeyGenerator` (AES, HMAC) and `KeyPairGenerator` (EC, RSA, each with a self-signed `CN=fake`
certificate) work from a `KeyGenParameterSpec`, so androidx.security's `MasterKey` and
`EncryptedSharedPreferences` and Tink's Android keysets start. The keys are software keys in memory:
the spec's purposes, user-authentication requirement and attestation are not enforced. They are the
device's: `restart`, `update` and a named snapshot carry them with the app's data (`keystore.json`,
the keys in the clear), so what the app encrypted can still be read. `clearData`, `keepData: false`
and `restore`, which is a new phone, start with an empty keystore.

#### Credential Manager on a watch

On a watch (`--form-factor wear`) Credential Manager answers as Wear OS 6 does (measured on an
emulator not paired with a phone, Play services 25.11):

| Call | Answer |
| --- | --- |
| `createCredential` (a passkey, a password, a restore credential) | `CreateCredentialUnsupportedException` "createCredential is not supported on this device" (androidx's own check) |
| `getCredential` for a passkey or a password, nothing saved | the `chooseSignIn` sheet, "Choose a sign in": "Sign-in Options" (Manage sign-ins, Open Google Password Manager) and "Dismiss"; dismissed, `TYPE_USER_CANCELED` "User cancelled the selector" |
| `getCredential` for a restore credential | `TYPE_UNKNOWN`, Play services' `17: API: RestoreCredential.API is not available on this device…` in its message |
| `clearCredentialState` | `ClearCredentialUnknownException` "Clear restore credential failed for unknown reason." |
| `prepareGetCredential`'s `has…Results` | `SecurityException`, as on a phone |
| Block Store (every call) | `ApiException` `17: API: Blockstore.API is not available on this device…` |

The simulator's watch has its `auth` accounts, as every physical watch has a Google account. Only
an emulator without one answers Sign in with Google with "No credentials available". Answers on a
watch paired with a phone were not measured.

#### Passkeys (Google Password Manager)

With Play services, Credential Manager's passkeys go to Google Password Manager, the device's
Google account's (`auth`), as they do on a phone. The simulator does what Play services 26.48.32
does on an Android 37.2 Google Play emulator; each step and error below was checked there:

- **Create** (`CreatePublicKeyCredentialRequest`). GPM's sheet comes first ("Create passkey to sign
  in to <app>?", with the user's `displayName` and `name`), before anything is checked. Then the
  `rp.id`'s [Digital Asset Links](#digital-asset-links---asset-links): `assetlinks.json` must name
  the app's package and signing certificate (`get_login_creds` or `handle_all_urls`), or the app
  gets `CreatePublicKeyCredentialDomException` (`DataError`) "RP ID cannot be validated.". GPM makes
  only ES256 keys: `pubKeyCredParams` without `-7` is `NotSupportedError` "None of the algorithms
  are supported to generate keys", before anything is saved. A
  device without a screen lock shows "Set up screen lock to create passkeys" and fails with
  `ConstraintError` "Screen lock is missing.". Then the screen lock ("Google Password Manager",
  "Use your screen lock", "<app> needs to verify it's you."), whatever `userVerification` asked.
  A key the request's `excludeCredentials` names is `InvalidStateError` "One of the excluded
  credentials exists on the local device.", after the screen lock. Otherwise the key is saved
  and the registration returned.
- **Get** (`GetPublicKeyCredentialOption`, with `GetPasswordOption` too if asked). The `rpId`'s
  passkeys, if its asset links name the app, narrowed to `allowCredentials`, and the saved
  passwords: one is "Use your saved passkey for <app>" (or password), several passkeys "Choose a
  saved passkey for <app>", passkeys and passwords "Choose an account for <app>". Every passkey option is searched, each with its own `rpId`, `allowCredentials` and
  challenge. A passkey is returned after the screen lock, a password without it; on a device
  without a screen lock, picking a passkey shows "Set up screen lock to use passkeys", which ends
  in `GetPublicKeyCredentialDomException` (`ConstraintError`) "Screen lock is missing.". With nothing
  to offer, the "Sign in another way" sheet is dismissed: `GetCredentialCancellationException`
  "User cancelled the selector" (an `rpId` that isn't verified looks the same). With
  `allowCredentials` naming no saved passkey, "Choose which device has your passkey" is
  cancelled: `GetPublicKeyCredentialDomException` (`NotAllowedError`) "User canceled the request".
- **The responses.** A 16-byte credential id, a P-256 key (ES256), `none` attestation with GPM's
  AAGUID `ea9b8d66-4d01-1d21-3ce4-b6b48cb575d4`, authenticator flags UP UV BE BS (and AT on a
  create: `0x5d`, `0x1d` on a get), a sign counter of 0, `transports` `["internal","hybrid"]`,
  and a `clientDataJSON` with the app's `android:apk-key-hash:` origin and `androidPackageName`.
  `credProps: true` answers `{"rk":true}`. An assertion verifies with the registered public key.
- **Where they live.** In the Google account that was signed in when each was saved, not the app:
  only that account's passkeys are offered or used, so an `auth` `removeAccount`, a sign-out or a
  switch to another account takes them out of reach until it is back. `pm clear` and an uninstall
  keep them, and every `backup` / `restore` takes them, as a new phone signed in to the account
  has them. A new passkey for the same account, `rp.id` and `user.id` replaces the old one.
- **The app cancelling** (its `CancellationSignal`) stops the flow where it is: a passkey being
  checked or waiting on the screen lock isn't saved (nor an old one replaced), and a waiting
  screen-lock `prompt` is `cancelled`.

Under `auto` each sheet continues with its first entry and the screen lock succeeds, as a person
tapping through. Under `ask` each sheet is a `credentials` event with `sheet` (its name, `title`,
and for a get its `entries`) that waits for `answer`: `continue` (Continue, or the first entry),
`{"credentialId":…}` or `{"id":…}` (an entry), or `cancel` (the error the sheet gives); and the
screen lock is a `prompt` event (`kind: deviceCredential`) that the `biometric` policy answers,
`cancel` failing the call with `CreateCredentialCancellationException` / 
`GetCredentialCancellationException` "[16] Canceled on BiometricPromptFragment.".

**Other flows**, each as on the emulator:

- **No Google account** (`{"cmd":"auth","signedIn":false}`): a create's sheet is "Create passkey on
  another device?", then the QR code; backing out of it is `NotAllowedError` "User canceled the
  request". A get finds nothing ("Sign in another way").
- **Another device** (hybrid, the QR code): "Save another way" lists Google Password Manager and
  "Another device" ("Save passkey to"); a get's sheets offer "Use another device". Either shows a
  QR code (`sheet: qrCode`, with a `FIDO:/` `uri`) for a phone to scan. Cancelling it is
  `NotAllowedError` "User canceled the request". The phone is held to the same rules as this one:
  the `rpId`'s asset links must name the app, `excludeCredentials` and ES256 are checked on it.
- **Your passkeys aren't unlocked** (the account's passkeys were made with another device's
  screen lock): after Continue, GPM offers only "Reset passkeys", which deletes them; the call
  ends with GPM's own `CreateCredentialCustomException` (type `Google Password Manager`) "[15] Flow
  has timed out.", as it does when the sheets are left too long.

The `passkeys` command controls them:

| Knob | What it plays |
| --- | --- |
| `add: {rpId, userId?, userName?, displayName?, account?}` | a passkey the account already has, as if made on another phone; the reply's `added` has its `credentialId`, `userId` and `publicKey` (SPKI, base64url) for a test server |
| `otherDevice: true` | a phone nearby that scans the QR code; under `auto` a get with nothing on this phone signs in with the nearby phone's passkey for the `rpId`, and a signed-out create saves there |
| `add: {…, otherDevice: true}` | a passkey on that nearby phone |
| `locked: true` | the account's passkeys aren't unlocked: each create shows the reset screen, until `reset` (or `locked: false`) |
| `timeout: true` | the next create fails with "[15] Flow has timed out." |
| `delete`, `clear` | remove one passkey, or all of both phones' |
| `assetLinks` | `assetlinks.json` copies (`rp.id` → statement list) read instead of the network, as `--asset-links-file` and a `--state` fixture's `passkeys` section do; without one the simulator fetches `https://<rp.id>/.well-known/assetlinks.json` through the app's network |

Under `ask` the sheets wait, and `credentials` `answer` drives each: `saveAnotherWay` opens "Save
passkey to", `{"provider":"gpm"}` or `{"provider":"anotherDevice"}` picks one, `anotherDevice`
opens the QR code from any sheet, `scanned` (or `{"credentialId":…}`, one of the nearby phone's)
is the phone scanning it (which needs `otherDevice: true`), `reset` taps "Reset passkeys", and
`cancel` backs out with the error that sheet gives.

```
→ {"id":1,"cmd":"passkeys","otherDevice":true,"add":{"rpId":"example.com","userName":"alice","otherDevice":true}}
→ {"id":2,"cmd":"credentials","policy":"ask"}
  (the app signs in: nothing on this phone)
← {"event":"credentials","op":"get","sheet":{"sheet":"noCredentials",…},"state":"waiting"}
→ {"id":3,"cmd":"credentials","answer":"anotherDevice"}
← {"event":"credentials","op":"get","sheet":{"sheet":"qrCode","uri":"FIDO:/0123…","otherDevice":true},"state":"waiting"}
→ {"id":4,"cmd":"credentials","answer":"scanned"}
```

What a phone that scans the QR code returns could not be checked on an emulator: the simulator
answers as Google Password Manager on that phone does locally, with `authenticatorAttachment`
`cross-platform`. The nearby phone's passkeys are not part of this phone's data: a `restart`
starts without them.

```
→ {"id":1,"cmd":"passkeys","assetLinks":{"example.com":[{"relation":["delegate_permission/common.get_login_creds"],"target":{"namespace":"android_app","package_name":"com.example","sha256_cert_fingerprints":["06:A4:…:14:73"]}}]}}
→ {"id":2,"cmd":"biometric","secure":true}
  (the app creates a passkey for example.com)
← {"event":"credentials","op":"create","sheet":{"sheet":"createPasskey","title":"Create passkey to sign in to Example?",…},"state":"answered","answer":"continue"}
← {"event":"prompt","kind":"deviceCredential","title":"Google Password Manager","state":"answered","answer":"succeed",…}
← {"event":"credentials","op":"create","state":"saved","answer":"passkey"}
```

#### Third-party credential providers

Another app of the device ([`--install`](#several-apps-on-one-device) / `--app`) that declares a
`CredentialProviderService` (a password manager: Google's MyVault sample, KeePassDX, Bitwarden) is
one of Credential Manager's providers once it is enabled, as on a device:
`{"cmd":"shell","command":"settings put secure credential_service <package>/<service>"}` (several
joined with `:`), which every app of the device reads. Then, as on an Android 37 emulator with
MyVault and KeePassDX enabled:

- The system binds each enabled provider's service, as only the system may
  (`BIND_CREDENTIAL_PROVIDER_SERVICE`), and asks it with `onBeginCreateCredential` /
  `onBeginGetCredential`, the provider's own code answering in its own app. It waits up to 5 s.
- **Create.** Google Password Manager's sheet comes first, as with Play services; "Save another
  way" (`saveTo`) lists Google Password Manager, each provider's create entries (its label, the
  entry's account and description) and Another device. Without Play services, the providers'
  entries are the sheet, and `auto` takes the first.
- **Get.** The providers' credential entries and unlock actions ("Select to unlock") are on the
  sheet beside Google Password Manager's passkeys and the saved passwords (`kind: provider` /
  `unlock`, with `provider`, `component`, `title`, `subtitle` and `type`).
- **Choosing one** starts the entry's PendingIntent in the provider's app for a result: that app
  comes on screen with its own activity (MyVault's `CreatePasskeyActivity`, its own screen-lock
  prompt; KeePassDX's "Save mode"), with `EXTRA_CREATE_CREDENTIAL_REQUEST` /
  `EXTRA_GET_CREDENTIAL_REQUEST` (the request and the calling app's `CallingAppInfo`: package and
  signing certificates). Its `EXTRA_*_RESPONSE` is the app's answer, its `EXTRA_*_EXCEPTION` the
  app's error, and backing out "User cancelled the selector"; the app comes back on screen. An
  unlock's `EXTRA_BEGIN_GET_CREDENTIAL_RESPONSE` replaces that provider's entries on the sheet.

Under `ask`, `credentials` `answer` picks a provider's entry with `{"provider":"<label>"}` (or its
component, package or `index`) on "Save passkey to", and `{"entry":<n>}` or `continue` on a get's
sheet; the provider's own screens are then that app's (`--device phone/<package>`), driven like any
app: its `biometric` prompt, its taps. The response is the provider's own: MyVault's registration
(a 32-byte id, a zero AAGUID) and assertion (its own package as `androidPackageName`) are the same
in the simulator as on the emulator.

### Backup, restore and Restore Credentials

Google Play's quality checks ask that an app survives a move to a new phone: its data comes back from
the cloud backup or a device-to-device transfer, and a signed-in user is still signed in (zero-tap
sign-in restoration, built on Credential Manager's Restore Credentials). Each part can be checked here.

**Restore Credentials.** androidx.credentials sends `CreateRestoreCredentialRequest`,
`GetRestoreCredentialOption` and `ClearCredentialStateRequest(TYPE_CLEAR_RESTORE_CREDENTIAL)` to Play
services on every API level, and the simulated Play services answers them: one restore key per app
(a create replaces it), a discoverable P-256 credential whose registration and assertion responses
verify (the assertion's `userHandle` is the `user.id` it was created with, its origin the app's
`android:apk-key-hash:`), `NoCredentialException` when the app has none, and
`E2eeUnavailableException` for `isCloudBackupEnabled = true` on a device without a screen lock or
while `blockstore` `e2ee` is off. A launch has no screen lock: `--screen-lock` starts with one (the
way to give an `--instrument` or `--android-test` run one), and `{"cmd":"biometric","secure":true}`
sets one while the app runs. As Play services 26.48.32 answers them on an emulator: a create without
`rp.id` or `challenge`, or a get without `challenge`, drops the call (status 20,
`CreateCredentialUnknownException` / `GetCredentialUnknownException`); a `user.id` that is not 1 to
64 bytes fails Play services' FIDO check (`RESTORE_CREDENTIAL_FIDO_FAILURE`, 40202, with no more
detail for the app; the `restoreCredential` history says what failed); a get returns the app's key
whatever `rpId` it names; and every key's authenticator data has the UP and BE flags (never UV or BS,
cloud or not) and a sign counter that stays 0. `pm clear`
(`clearData`) deletes the app's key, as on a device. Each create checks the `rp.id`'s Digital Asset
Links, reported by default ([below](#digital-asset-links---asset-links)).

**Backup.** `{"cmd":"backup","to":"/tmp/set","transport":"cloud"}` writes what auto backup would take,
read from the manifest:

- `android:allowBackup="false"`: no cloud backup; a device-to-device transfer (`d2d`) still copies an
  app targeting API 31+, and nothing below it.
- `android:dataExtractionRules` (target API 31+): its `<cloud-backup>` or `<device-transfer>`, a missing
  section meaning everything. `disableIfNoEncryptionCapabilities="true"` turns cloud backup off on a
  device without a screen lock: `{"cmd":"biometric","secure":true}` sets one.
- Otherwise `android:fullBackupContent` for both (`"false"`: nothing), else everything.
- `<include>` limits the set to what it names, `<exclude>` takes away, `requireFlags`
  (`clientSideEncryption`, `deviceToDeviceTransfer`) keeps an include only on such a transport; the
  `file`, `database` (with `-wal`, `-shm`, `-journal`), `sharedpref`, `root` and `external` domains.
- Never: `cache/`, `code_cache/`, `no_backup/` (`noBackupFilesDir`), `lib/`. The `external` domain is
  `getExternalFilesDir(null)` (the set's `external-files/`), so the external cache beside it is never
  in a set. A cloud set over
  25 MB is refused, as the transport refuses it.
- A key/value `android:backupAgent` (without `fullBackupOnly`) is the app's own code; the reply says
  it is not run, and backs up no files.

The reply lists the `rules` used, `included` and `excluded` files (each with `why`), and `disabled`
with the reason when nothing of the app's was taken. Play services' own data goes in the set whatever
the app's settings, as `play-services.json`: on `cloud`, Block Store entries stored with
`setShouldBackupToCloud(true)` and restore keys created with `isCloudBackupEnabled`, both only while
E2EE is available; on `d2d`, all of them; on `reinstall` (Play restoring the cloud backup after an
uninstall), the cloud's Block Store entries and no restore key, since an uninstall deletes it. The
device's Google accounts (the `auth` accounts and whether each is a returning user) go on every
transport, since the new phone is signed in to the same account; `errorCode`, the picker policy
and the other test switches do not. An app's legacy `GoogleSignIn` sign-in is the app's own data
(`sharedpref:com.google.android.gms.signin.xml`) and goes by its backup rules.

**Restore.** `{"cmd":"restore","from":"/tmp/set"}` starts the app on a new phone: a fresh simulator JVM
(an empty keystore, no `noBackupFilesDir`), the set's files and Play services' data put back before
the application starts, and, for an app with a full-backup `android:backupAgent`, its
`onRestoreFinished` called first, where the Restore Credentials guide reads the restore key (the
reply's `startup.restoreAgent`), once the keystore and Play services' Block Store and Restore
Credentials are ready. An agent that throws makes the restore fail (`startup.restoreError`). A
restore without `from` that fails to start or restore keeps its backup set, and the next `restart`
restores from it. Without `from`, `restore` takes a backup now (`transport`) and
restores from it. A `restart` keeps Play services' data too, as the same device does.

```
→ {"id":1,"cmd":"biometric","secure":true}
→ {"id":2,"cmd":"backup","to":"/tmp/set","transport":"cloud"}
← {"id":2,"ok":true,"result":{"rules":"dataExtractionRules <cloud-backup>","files":4,"included":["file:credential_vault.json",…],"excluded":[{"file":"root:no_backup/credential_vault_dek.json","why":"no_backup/ is never backed up"},…],"playServices":{"restoreCredentials":{…}}}}
→ {"id":3,"cmd":"restore","from":"/tmp/set"}
← {"id":3,"ok":true,"result":{"reason":"restore","startup":{"restoredFiles":4,…},…}}
```

#### Restore Credentials `largeBlob`

The [Restore Credentials guide](https://developer.android.com/identity/sign-in/restore-credentials-implementation#store-metadata-largeblob)
lets an app attach up to 16 KiB to its restore key with the WebAuthn Level 3 `largeBlob`
extension (Play services 26.43 and later): a sign-in token or account metadata that moves to the new
phone with the key, end-to-end encrypted, with no WebAuthn server. The simulated Play services
(26.48) answers it:

- **Create.** `"extensions":{"largeBlob":{"support":"preferred"}}` (or `"required"`, or
  `"largeBlob":{}` with no `support`) in `CreateRestoreCredentialRequest`'s JSON answers
  `clientExtensionResults.largeBlob.supported: true`. Any other `support` value (`"bogus"`, `true`)
  gets no `largeBlob` result. `read` or `write` in a create fails Play services' FIDO check
  (`CreateRestoreCredentialDomException`).
- **Write.** A `GetRestoreCredentialOption` with `"extensions":{"largeBlob":{"write":"<base64url>"}}`
  stores the bytes in the key and returns `clientExtensionResults.largeBlob.written: true`. Every key
  holds a blob, whatever its create asked. Each write replaces the last, and `""` stores an empty
  blob. The value is decoded as `android.util.Base64.decode(…, URL_SAFE)` does: padding (`AQ==`),
  spaces and line breaks are accepted, and the blob is kept unpadded. These fail, as
  `GetCredentialUnknownException` (40202, `RESTORE_CREDENTIAL_FIDO_FAILURE`), leaving the blob as it
  was: `+` or `/`, padding that doesn't end a whole quantum (`AQ=`, `AQ==AQ`), a length of 1 mod 4,
  `null`, a number, more than 16,384 bytes, more than one `allowCredentials` entry, and `read: true`
  with `write`. One `allowCredentials` entry, even naming another credential, writes to the app's key.
- **Read.** `"extensions":{"largeBlob":{"read":true}}` returns the bytes twice, as
  `clientExtensionResults.largeBlob.blob` and `.read`, or `largeBlob: {}` when none was written. The
  assertion is returned either way. A `read` that isn't `true` (`false`, `"yes"`, `1`) and an empty
  `largeBlob: {}` in a get have no result.
- **Where it goes.** The blob is part of the key: it moves with it on `backup` / `restore` (cloud
  only for a key created with `isCloudBackupEnabled`), it keeps the key's backup setting, and a
  `clearCredentialState(TYPE_CLEAR_RESTORE_CREDENTIAL)`, `pm clear`, an uninstall or the command's
  `clear` deletes it with the key. A new key starts with none.
- **An older Play services.** `{"cmd":"restoreCredential","largeBlob":false}` (or a `--state`
  fixture's `restoreCredential` section) plays one older than 26.43: the extension is ignored, so a
  create succeeds without `supported` and a read has no `blob`, which is the fallback the guide
  asks apps to handle.

`restoreCredential`'s state has `largeBlob` (whether the extension is answered) and, per key,
`largeBlobSupported` (what its create answered) and `largeBlobBytes`, the size of the blob held (not
its contents). The history says what each call did: `created (cloud), largeBlob supported`,
`returned, largeBlob written`, `returned, largeBlob read (312 bytes)`, `returned, no largeBlob`.

All of the above was checked against Google Play services 26.48.32 (260800-1038320082) on an Android
37.2 Google Play emulator, with cloud and device-transfer-only keys, which answered alike. Not yet
checked: an actual cloud restore or device transfer of the blob to a second phone, and a Play services
older than 26.43.

#### Digital Asset Links (`--asset-links`)

Credential Manager ties a WebAuthn credential to a domain, its `rp.id`, through that domain's
`https://<rp.id>/.well-known/assetlinks.json`: the file must name the app's package and its signing
certificate's SHA-256. It is required for passkeys ([above](#passkeys-google-password-manager)).
Play services 26.48.32 doesn't check it for a Restore Credential (a create for an `rp.id` whose
`assetlinks.json` is a 404 succeeds on an emulator), so the simulator checks it on every `create`
and, by default, only reports the result, which says whether a later passkey for that `rp.id` would
work. `--asset-links <mode>` picks what a failed check does:

| Mode | On `create` |
| --- | --- |
| `report` (default) | checks, records the result, creates the key whatever it is |
| `enforce` | checks; a failed check fails the create as Play services fails a request it cannot validate: status `RESTORE_CREDENTIAL_FIDO_FAILURE` (40202), "The incoming request cannot be validated", which androidx.credentials turns into `CreateRestoreCredentialDomException` (`DataError`) |
| `off` | no fetch and no check, as before the check existed |

A statement passes when its `target` is `namespace: android_app`, its `package_name` is the app's
package, its `sha256_cert_fingerprints` holds the APK's signing-certificate fingerprint (the
certificate the origin `android:apk-key-hash:` is made from; compared ignoring case), and its
`relation` holds `delegate_permission/common.get_login_creds`, the relation the Credential Manager
guide names for sharing sign-in credentials. `delegate_permission/common.handle_all_urls` alone
passes too: the same guide lists it beside `get_login_creds`, and the FIDO2 API's guide used it on
its own. The result says which `relation` matched. `include` statements are not followed.

**Where the file comes from.** The simulator JVM fetches it, over the app's own network, when the
app calls `create` (on a thread of its own; the task completes when the check does). It does so
because a phone's Play services fetches it over the phone's network: `--network offline`, the
`network` command's `offline`, `captive` and `block` apply to it as to the app, and only the
simulator knows the `rp.id`, when the app asks. A redirect is not followed (the guide: a 301 or 302
fails verification), and the answer must be HTTP 200 with `Content-Type: application/json` and a
JSON array. For offline CI, or a file not published yet, give a copy, read instead of the network
(`source: fixture`):

- `--asset-links-file yschimke.github.io=assetlinks.json` (repeatable; the CLI reads the file, so a
  sandboxed simulator needs no access to it; a relative path is the working directory's);
- `{"cmd":"restoreCredential","assetLinks":{"yschimke.github.io":[…statements…]}}`, at run time or as
  a `--state` fixture's `restoreCredential` section, applied before the app starts; a `null` value
  removes a copy;
- in a fixture's `launch`: `assetLinks: enforce`, `assetLinksFile: yschimke.github.io=…`. The Kotlin
  client's `Simulator.start(…, assetLinks = "enforce")` or `AppSimulatorLaunch.properties` with
  `SimulatorJvm.PROPERTY_ASSET_LINKS` (`composeai.simulator.assetLinks`) set the mode;
  `{"cmd":"restoreCredential","assetLinksMode":"enforce"}` changes it at run time.

An invalid mode or copy from any of these (a fixture's `assetLinksMode: enfore`) fails the launch,
naming the section, so a run asking for `enforce` never runs without it. A clear of the app's key
while a create is still checking (`pm clear`, the app's own clear, the command's `clear`) cancels
that create: it fails (`cancelled: the app's key was cleared during the create` in the history)
and no key comes back, as on a phone, where `pm clear` kills the app and deletes its key.

**The result** is the package's `assetLinks` in `restoreCredential`'s state (with the key, and under
`assetLinks.last` whether or not a key was made), a history entry `op: assetLinks` just before the
`create` entry (which keeps its shape), a `restoreCredential` event with `op: assetLinks`, and a
`restoreCredential: asset links of …` line in the log. Under `enforce`, an app sees
`CreateRestoreCredentialDomException: The request did not match the fido spec, failure: 40202: The
incoming request cannot be validated`, and gets no key. The fields:

| Field | |
| --- | --- |
| `mode` | `report`, `enforce` or `off` |
| `checked` | a statement list was read and matched; `false` for a fetch error and `off` |
| `ok` | passed; absent for `off` |
| `reason` | `ok`; `package-not-listed`, `fingerprint-not-listed`, `relation-missing`; a fetch error: `dns`, `connect` (refused, or a proxy refusing the tunnel), `timeout`, `tls`, `redirect`, `http-<status>`, `content-type`, `bad-json`, `io`; `off` |
| `detail` | the failure in words |
| `rpId`, `package`, `url` | what was checked, and where |
| `fingerprint` | this build's signing-certificate SHA-256, as `assetlinks.json` must list it (`AB:CD:…`, uppercase): the debug key's for a debug build, the release key's for a release one |
| `listedFingerprints` | the package's fingerprints the file lists |
| `relation` | the relation that passed |
| `source` | `network` or `fixture` |
| `httpStatus` | the network's answer, when there was one |

```
→ {"id":1,"cmd":"restoreCredential"}
← {"id":1,"ok":true,"result":{"assetLinks":{"mode":"report","fixtures":[],"last":{…}},"packages":{"ee.schimke.harc":{"rpId":"yschimke.github.io",…,"assetLinks":{"mode":"report","checked":true,"ok":false,"reason":"fingerprint-not-listed","fingerprint":"B1:BF:FE:E0:…:A2:34:7C","listedFingerprints":["9F:…"],"source":"network",…}}},"history":[{"op":"assetLinks",…},{"op":"create","package":"ee.schimke.harc","outcome":"created (cloud)"}]}}
```

### Signing certificates

The `PackageManager` reports each package's real signing certificates, read from its APK as a
device reads them at install, so an app that checks its own signature (or a peer's, or the
platform's) gets an answer. Robolectric's parse of an APK collects none.

- **Where they come from.** The APK Signing Block's v3.1 block, else v3, else v2, else the v1 JAR
  signature's `META-INF/*.RSA|DSA|EC`. A v3 / v3.1 signer is the one whose SDK range covers the
  simulated SDK, so a key rotated for Android 13+ (apksig's default) is the new key under
  `--sdk 33` and up and the original below it. Nothing is verified: the simulator runs the APK it
  was given. The startup log names what it found:
  `signing: org.schabi.newpipe v3 SHA-256 cb84069b…`, the digest `apksigner verify --print-certs`
  prints.
- **What reports them.** `PackageInfo.signingInfo` (`GET_SIGNING_CERTIFICATES`): the current
  signers (`getApkContentsSigners`), and with key rotation the v3 lineage, oldest first
  (`hasPastSigningCertificates`, `getSigningCertificateHistory`). `PackageInfo.signatures`
  (`GET_SIGNATURES`): the signers, or with rotation the original key alone, as on a device.
  `hasSigningCertificate` (by package or uid; raw X.509 or SHA-256) matches the current signers
  and the lineage; `checkSignatures` (by package or uid) compares the current signers.
- **Which packages.** The app, every [`--install`ed peer](#several-apps-on-one-device), and
  Watch Face Format APKs. The platform packages the simulator seeds (`android`, `com.android.shell`,
  `com.android.settings`) share a fixed `CN=Android Simulator Platform` certificate standing in for
  the platform key: a media session's `PackageValidator` (NewPipe's `PlayerService`) hashes
  `android`'s to recognise system callers, and refuses to start without one.
- **Unsigned APKs.** A device refuses to install one; the simulator runs it and reports a fixed
  `CN=Android Simulator Unsigned APK` certificate, the same on every run, rather than none. It
  never matches the platform's.

### Alarms, jobs and downloads

Robolectric records what an app schedules and runs none of it; here the system's side runs, each
cycle, over every context's `AlarmManager` and `JobScheduler` (each context caches its own, where a
device has one service).

**Clock & fast-forward.** The `clock` command works on every form factor (`set`, `advance`,
`advanceMs`, `rate`, `freeze`/`frozen`, `timeZone`, `autoTime`, `is24Hour`, `reset`, plus the Wear
watchface shorthands `time`, `timeMillis`, `iso`, `hour`/`minute`/`second`). Converted app code
(`System.currentTimeMillis()`, `java.time.*.now()`, `Clock.system*()`, `Calendar.getInstance()`)
and the instrumented Android framework (`WallTimeInterceptor`) all read the same simulated wall
clock, while host JDK TLS/HTTPS stays on host real time so long jumps do not invalidate real server
certificates. `clock` with `set` jumps the wall clock and broadcasts `ACTION_TIME_CHANGED` (and
sets `AUTO_TIME` off unless `autoTime: true`); `clock` with `advance` (ISO-8601 like `P30D`,
`PT2H`, `P1W`, or shorthand like `30d`, `2h`) moves both wall time and monotonic time
(`SystemClock.elapsedRealtime()` / `uptimeMillis()` and the main `Looper`) together, stepping
chronologically through due alarms, `JobScheduler` jobs, WorkManager periodic work, Doze
maintenance windows, DST transitions (`ACTION_TIMEZONE_CHANGED`) and plugin timers (Play Billing
subscription renewals/expiries). A `--state` `clock:` section applies before `Application.onCreate()`.

**The main looper's clock and real time.** Between `clock` commands the monotonic clock
(`SystemClock.uptimeMillis()`, the main `Looper`, so `postDelayed`, a `delay` or `withTimeout` on
`Dispatchers.Main`) keeps to the host's real time, as on a device: Robolectric's loop moves it by
the real time each turn of the main thread takes, so a `withTimeoutOrNull(1_000)` on the main
dispatcher around 0.9 s of real I/O on `Dispatchers.IO` gets its result
([`samples/redraw`](../samples/redraw/README.md)). Two differences remain. The clock moves between
turns, not during one: through a long turn (a new screen's first composition can take most of a
second) it stands still, so a timer set late in that turn runs early by up to the turn's length.
And it runs ahead where something moves it: a `clock` `advance`, or a `SystemClock.sleep` on the
main thread, which moves the clock at once rather than blocking (off the main thread a sleep is
real). Compose's own frame clock dispatcher times a `delay` in a `LaunchedEffect` on the host's
clock. `wait` answers with both clocks (`waitedMs` and `wallMs`).

**Alarms** go off when due on their own clock (`RTC*` on the wall clock, `ELAPSED_REALTIME*` on
elapsed time): a `PendingIntent` is sent as the system sends it (a broadcast reaches manifest
receivers, an activity the back stack), an `OnAlarmListener` runs on its handler or executor, and a
repeating alarm is set again an interval later. Each firing is an `alarm` event. `clock` `advance`
steps through alarms on schedule; `alarms` `fire` still delivers one immediately. Exact alarms
are allowed when the manifest asks for `SCHEDULE_EXACT_ALARM` or `USE_EXACT_ALARM`
(`canScheduleExactAlarms` true, as on a device that granted them); `alarms` `exact: false` revokes
them, and `true` grants them with `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`.

**Jobs** start once their minimum latency has passed and the device meets their constraints (a
network, an unmetered one, charging, idle), or once their deadline passes whatever the constraints:
the `JobService` is created and bound, and `startJob` goes through its own `JobServiceEngine`, so
`onStartJob`, `jobFinished` and `onStopJob` behave as on a device. A one-off job leaves the
schedule as it starts; a periodic one runs again an interval later. `job` events report
`started` and `finished` (with `wantsReschedule`). WorkManager runs its work in-process and its
periodic schedule steps forward during `clock` `advance`, emitting `job` events as each run
completes.

**Doze and App Standby.** `idle` (`{enabled, whitelist?, maintenance?}`) puts the device into Doze
mode (`PowerManager.isDeviceIdleMode()` and `ACTION_DEVICE_IDLE_MODE_CHANGED`). For non-whitelisted
apps, Doze blocks app network access outside maintenance windows, defers standard alarms and jobs
until a maintenance window (1h, 2h, 4h, then every 6h for 5 minutes during `clock` `advance`), and
throttles `set*AndAllowWhileIdle` alarms to once every 9 minutes. `standby` (`{bucket: active |
working_set | frequent | rare | restricted}`) sets `UsageStatsManager`'s App Standby bucket and
throttles alarms and jobs to the platform's bucket cadence.

**Downloads** enqueued with `DownloadManager` wait for a network, then fetch on a thread of their
own over the simulated network (the `network` command's offline, slow and blocked hosts apply),
with the request's headers, into the request's destination (the public `Download` directory by
default). The request then reads `STATUS_SUCCESSFUL` or `STATUS_FAILED` through `query`, and
`ACTION_DOWNLOAD_COMPLETE` reaches the app's receivers. `download` events report each step.

**Foreground services.** A service started with `startForegroundService` that has not called
`startForeground` within 10 seconds is reported as an `error` event (`kind: foregroundService`):
a device stops the app there (`ForegroundServiceDidNotStartInTimeException`). The app runs on.
### Pickers, sharing and other apps

A device answers some intents with a system app: the documents picker, the photo picker, the
camera, the share sheet, a browser, a dialer, Settings. Those are installed here as stand-ins:
packages with an activity and intent filters but no code, so `resolveActivity` and
`queryIntentActivities` find them as on a device, and the simulator answers in their place.

| Package | Intents it takes | Answered by |
| --- | --- | --- |
| `com.android.documentsui` | `OPEN_DOCUMENT`, `CREATE_DOCUMENT`, `GET_CONTENT`, `OPEN_DOCUMENT_TREE` | a `pick` |
| `com.android.providers.media.module` | `PICK_IMAGES` | a `pick` |
| `com.android.camera2` | `IMAGE_CAPTURE` (a `pick`); `VIDEO_CAPTURE`, `STILL_IMAGE_CAMERA`, `VIDEO_CAMERA` | a `pick`, else a handoff |
| `com.android.intentresolver` | `CHOOSER`, `SEND`, `SEND_MULTIPLE` | on a phone, [the share sheet](#the-share-sheet); elsewhere a handoff |
| `com.android.browser` | `VIEW` of `http(s)` | [the browser](#the-browser---browser) |
| `com.android.dialer` | `DIAL`, `VIEW`, `CALL` of `tel:` | a handoff |
| `com.android.email` | `SENDTO`, `VIEW` of `mailto:`; `SEND`, `SEND_MULTIPLE` of any type | a handoff |
| `com.android.settings` | the `Settings.ACTION_*` screens, with or without a `package:` URI (app details, notification and channel settings, battery optimisation, overlay, exact alarms, all-files access, the app's locale, location, accessibility, …) | a `systemUi` event for the radios' screens and panels and the home and default-apps screens, a handoff for the rest |
| `com.android.deskclock` | `AlarmClock`'s `SET_ALARM`, `SHOW_ALARMS`, `DISMISS_ALARM`, `SNOOZE_ALARM`, `SET_TIMER`, `SHOW_TIMERS`, `DISMISS_TIMER` | a handoff |
| `com.android.contacts` | `PICK` of a contact, phone, email or address list; `INSERT` / `INSERT_OR_EDIT` a contact; `VIEW` / `EDIT` / `QUICK_CONTACT` of one; `SHOW_OR_CREATE_CONTACT` of `mailto:` / `tel:` | a handoff |
| `com.android.messaging` | `SENDTO`, `VIEW` of `sms:`, `smsto:`, `mms:`, `mmsto:`; `SEND`, `SEND_MULTIPLE` of text, images, video and audio | a handoff |
| `com.android.calendar` | `INSERT`, `EDIT`, `VIEW` of an event; `VIEW` of `content://com.android.calendar/…` | a handoff |
| `com.android.gallery3d` | `VIEW` of `image/*`, `video/*`; `PICK` of an image or video | a handoff |
| `com.google.android.apps.maps` | `VIEW` of `geo:`, `google.navigation:`, `google.streetview:` | a handoff |
| `com.android.vending` | `VIEW` of `market:` | a handoff |

Which are there follows the device. A watch has Settings, the clock and the first seven; a car
Settings and the first seven; Contacts, Messages, Calendar, the gallery and Maps are a handheld's
(phone, glasses' host, XR). Maps needs a Google image (`--image google_apis` or the default
`google_apis_playstore`), and the Play Store `google_apis_playstore` with Play services installed,
so an AOSP image's `geo:` and `market:` links resolve to nothing, as on an AOSP emulator, and an
app has to cope with `ActivityNotFoundException`.

A stand-in is never loaded into the app: nothing of its runs, no class of its is on the app's class
path, and its component names name no class. A real app wins over one. An APK of the same package
on the device (`--install`, `--apps`, or the app itself) is installed instead of the stand-in, and
an intent that another app of the device handles goes to that app (`--install`'s shared
manifests), so a real clock or contacts app takes its intents once it is installed.

**System apps.** A release also carries real apps for two of these, prebuilt as
[bundles](#prebuilt-bundles-simapp) in its `lib-apps/`:

| Package | What it does |
| --- | --- |
| `com.android.deskclock` (Clock) | alarms and timers: `SET_ALARM`, `DISMISS_ALARM`, `SNOOZE_ALARM`, `SET_TIMER` and `DISMISS_TIMER` (its activity for them declares `com.android.alarm.permission.SET_ALARM`, as a device's clock does), and `SHOW_ALARMS` / `SHOW_TIMERS`. It keeps what it was asked for, schedules each with `AlarmManager` (an alarm as an alarm clock), and rings by notification; `EXTRA_SKIP_UI` keeps it off screen |
| `com.android.settings` (Settings) | the `Settings.ACTION_*` screens above but the radios' and the home app's: an app's details, its notification and channel settings, the installed apps, the permission requests (battery optimisation, exact alarms, overlays, all-files access, …) with Allow and Don't allow, and the rest by title |

They are installed on a phone of several apps (`--install`, `--apps`, `--app`, `--pair`), each
started only when it is opened or called into, as `--apps`' are, and in place of the code-less
stand-in of their package; `--system-apps` installs them beside a single app too (not with
`--adb`, `--instrument`, `--desktop` or `--data-layer`), and `--no-system-apps` leaves them out. A
single app's launch without `--system-apps` keeps the stand-ins, since it runs one simulator JVM and
the system apps need the device's bus. Their data is kept between launches, as an app's is.

What they cannot do is change the asking app's state: that app runs in a simulator of its own, and
on a device only the system changes another app's settings. Allowing a request in Settings returns
`RESULT_OK` and changes nothing else (`isIgnoringBatteryOptimizations` stays as it was), and an
alarm the clock sets is in its own `AlarmManager`, not the app's `getNextAlarmClock`.

A bundle that another simulator made is skipped, with a line on stderr, and the stand-in stays.
They are built from `system-apps/` with `-Pandroid-simulator.systemApps=true`, which the release,
its installers and CI pass (`:simulator-cli:stageSystemApps`, on the Java 21 of
`COMPOSE_PREVIEW_SIMULATOR_JAVA` or `-PsimulatorJava`); a plain `installDist` leaves them out. They
are shrunk with R8, as a release build is, which keeps each bundle at about 3.5 MB.

The `startActivity` command (`am start`) starts a stand-in's intent the same way, as if the app on
screen had started it, and replies with the stand-in that took it
(`{"systemApp":"com.android.deskclock","intent":{…}}`), rather than failing on the class it does
not have.

**Pickers.** `OPEN_DOCUMENT` and `GET_CONTENT` (androidx's `OpenDocument`, `OpenMultipleDocuments`,
`GetContent`), `CREATE_DOCUMENT` (`CreateDocument`), `OPEN_DOCUMENT_TREE` (`OpenDocumentTree`),
`PICK_IMAGES` (`PickVisualMedia`, `PickMultipleVisualMedia`) and `IMAGE_CAPTURE` (`TakePicture`)
each raise a `pick` event, `kind` `open`, `create`, `tree`, `media` or `camera`, with the MIME types
asked for and whether several may be picked. Under the `ask` policy (the default with
`--control`) the request waits, as the picker would on screen, until `pick` answers it:

| `kind` | answer with | the app gets |
| --- | --- | --- |
| `open`, `media` | `files`: device paths (`/sdcard/…`) or host files (copied to `/sdcard/Download/` first) | a document URI each, in `data`, or a `ClipData` when several may be picked |
| `create` | `path`? (default `/sdcard/Download/<the suggested name>`, numbered if taken) | the new, empty document's URI, writable |
| `tree` | `path`? (a directory, default `/sdcard/Download`) | a tree URI, with persistable read and write grants |
| `camera` | `files`? (an image; default a generated 640×480 test card) | the image written to the request's `EXTRA_OUTPUT`, else a thumbnail in `data` |

`cancel: true` answers `RESULT_CANCELED`, as backing out does; the `cancel` policy (the default
without `--control`) answers every request that way at once. The URIs are the external storage
provider's, `content://com.android.externalstorage.documents/document/primary%3ADownload%2F…`,
served from the simulated `/sdcard` by a `DocumentsProvider` of the simulator's: they query with
`OpenableColumns`, open for reading and writing, and a tree lists, creates, renames and deletes
through `DocumentsContract`. `takePersistableUriPermission` is kept, and
`DocumentsContract.isDocumentUri` knows the provider, as the system's is listed with the
`DocumentsProvider` intent filter.

```
→ {"id":1,"cmd":"tap","text":"Import"}
← {"event":"pick","id":1,"kind":"open","action":"android.intent.action.OPEN_DOCUMENT","mimeTypes":["application/pdf"],"multiple":false,"waiting":true}
→ {"id":2,"cmd":"pick","answer":"next","files":["/home/me/invoice.pdf"]}
← {"id":2,"ok":true,"result":{"id":1,"kind":"open","answer":"RESULT_OK","uris":["content://com.android.externalstorage.documents/document/primary%3ADownload%2Finvoice.pdf"],…}}
```

**Handoffs.** An intent that only one of those system apps handles and nothing else answers
(`ACTION_CHOOSER` and `SEND` where no [share sheet](#the-share-sheet) is drawn, a `VIEW` of an `http(s)` link where the device has no
[browser](#the-browser---browser), `DIAL` / `VIEW` of `tel:`, `SENDTO` `mailto:`, a settings
screen, an alarm, a contact, a map, …) goes nowhere, as if the
other app had opened and been closed: a `handoff` event names the `handler` package, the intent
(a chooser's inner one), its `text`, and each content URI it hands over (`data`, `EXTRA_STREAM`,
its clip) read through the app's own grant and copied to `/data/local/tmp/handoff/<n>/`, with
`hostPath`, so what the app shared from its `FileProvider` can be checked. A caller waiting for a
result gets `RESULT_CANCELED`. A chooser also lists `appTargets`, the app's own activities that
take the inner intent, which `startActivity` can open; an intent one of the app's activities
handles (its own App Link) is the app's, as on a device. A chooser around a picker's intent (`createChooser(GET_CONTENT)`, say) that
none of the app's own activities takes is that picker's, answered by `pick` as the bare intent
is.

A for-result start that nothing handles at all is answered `RESULT_CANCELED` too, beside its
`error` event: a device throws `ActivityNotFoundException`, which Robolectric does not, and the
caller would otherwise wait for good.
### The share sheet

On a phone (and a tablet), an app's share opens the share sheet, drawn over the app as a device's
`com.android.intentresolver` is: `Intent.createChooser(...)`, or a `SEND` / `SEND_MULTIPLE` that
none of the app's own activities takes. From the top it shows a preview of what is shared (the
shared intent's `EXTRA_TITLE` over its text, or "Sharing 2 files"), a **Copy** action, and a grid
of the apps that take the shared intent: the app's own activities first, then every other app
that does, by label. The Messages and email stand-ins take `SEND`, as a device's Messages and
Gmail do, so a plain phone lists them; another app installed with `--install` or `--apps` is
listed when it takes the intent, and the chooser's `EXTRA_EXCLUDE_COMPONENTS` are left out.

Opening it is a `handoff` event as before, with `sheet: true`, its `shareId`, and the `targets`
it lists (`component`, `label`, `own`, `standIn`); `answer` is null, as a caller waiting for a
result still waits. The sheet stays until it is answered:

| Answer | By touch | By command | What follows |
| --- | --- | --- | --- |
| Dismiss | Back, or a tap on the dimmed app | `share {answer: "dismiss"}` | nothing more |
| Copy | **Copy** | `share {answer: "copy"}` | the text (or the first file's URI) is the primary clip |
| A target | its icon (`sim:id/share_target`, the component as its description) | `share {answer: "<component, package or label>"}` | the app's own activity or another installed app is started with what was shared; a stand-in is a `handoff` to it (`via: "shareSheet"`) |

Each ends with a `share` event (`shareId`, `outcome`: `dismissed`, `copied` or `chosen`, the
`target` picked), then the chooser's `EXTRA_CHOSEN_COMPONENT_INTENT_SENDER` hears the pick, and a
caller for a result gets `RESULT_CANCELED`, as a device's sheet answers. A second share while one
is showing dismisses the first. `info` reports `surface: "shareSheet"` while it is up, and its views
carry `sim:id/share_sheet`, `share_preview`, `share_copy`, `share_target` and `share_empty` (no app
takes it) for `find` and `tap`.

`share {policy: "handoff"}` goes back to the bare handoff: the event, `RESULT_CANCELED` at once and
nothing drawn, as on a watch, a car, a TV and the headsets, which have no share sheet.
`share {policy: "sheet"}` draws it again. In the desktop window (`--desktop`) the sheet is drawn in
the window, and what a person picks there is shared through the host as a handoff is.

### The browser (`--browser`)

A link the app opens in the browser (a `VIEW` of an `http(s)` URL only the browser handles, a
Custom Tab among them) opens in the device's own browser by default, as on a phone: `--browser
device`, below. `--browser <mode>` picks another:

- **`none`**: no browser. The link is a [handoff](#pickers-sharing-and-other-apps): reported, and the
  browser comes and goes at once. That ends an OAuth sign-in (AppAuth, a Custom Tab) before it
  starts, since the page that would send the app its redirect never loads. It is the default of the
  runs no one watches, `--instrument`, `--android-test` and `--scenario`, so that a test or a
  scenario neither needs nor starts a Chromium, and of `--desktop`, whose links the host's own
  browser opens. A host that launches simulator JVMs itself (`AppSimulatorLauncher`, the Gradle
  managed device) sets no mode, and gets this too.

- **`script`**: the page is a request an agent answers with its outcome, without loading it. A
  `browser` event (`op: open`, `waiting: true`) reports it: its `id` (also as `tab`, the name `host` and `device` give a page), `url`, `customTab` (whether the
  intent carries Custom Tabs' session extra) and `intent`. `{"cmd":"browser","url":…}` answers it
  with where the browser went last; the browser closes and starts that URL as a browser starts a link
  it does not open itself: `VIEW`, category `BROWSABLE`, a new task, resolved through the intent
  filters, so an OAuth redirect to the app's scheme (`rcha://auth-callback?code=…&state=…`) reaches
  the activity that takes it, AppAuth's `RedirectUriReceiverActivity` among them. An `intent:` URL is
  parsed as Chrome parses one, its component dropped. `{"cmd":"browser","cancel":true}` closes it with
  nothing handed back, as backing out of the browser does. While any page is open the browser
  covers the app: its top activity is paused and stopped, and comes back when the last page is cancelled (AppAuth's `onResume` then reports the user cancelled),
  or under the activity a returned URL starts. A `url` none of the app's activities takes is an error
  and leaves the page open, to answer again. A caller that started the browser for a
  result gets `RESULT_CANCELED` either way, which is what a browser returns. `answer` names the page,
  else the oldest open one; the events that follow are `op: return` (with `to`) and `op: closed`.
- **`host`**: the page loads in a real browser, a Chromium of the host's that the CLI starts and
  drives over its DevTools protocol, with a profile of its own deleted at exit. It is headless when
  the app's window is (no display, `--headless`, or `--control stdio` without `--window`), else it
  opens a window beside the app's. The device's alias for the host, `10.0.2.2`, is mapped to
  `127.0.0.1` for it (`--host-resolver-rules="MAP 10.0.2.2 127.0.0.1"`), as for the app's own
  traffic, so a sign-in page on a server of the host's loads there too. When a page navigates to a
  URL the browser does not load itself (a scheme that is not the web's, `rcha://auth-callback?code=…`,
  or an `intent:` URL), by script, a link, a form or a server's redirect, the navigation is stopped
  and the CLI starts it on the device as a browser does, with `startActivity`: `VIEW` of the URL,
  `BROWSABLE`, a new task (an `intent:` URL as Chrome parses it, its component dropped). The tab then
  closes, as a Custom Tab does when it hands back; one the device refused stays open. The device
  holds each page as `script` mode does, so the app is covered while its tab is open, and a tab closed
  without handing back (the `browser` command's `close`, the page's own `window.close()`, the browser
  quitting) cancels it: the app comes back as the screen and keyguard allow, and AppAuth reports the
  user cancelled. Popups
  (`window.open`, `target=_blank`) are tabs too, with their `opener`. It works with `--control stdio`,
  with `--desktop` (where it takes the links the host's default browser would get), with a one-app
  `--scenario` (its events go to the scenario's), and with none of them (the events then go to
  stderr). The browser is found and started as below ([Chromium](#chromium)).

  `browser` events report each tab by its number, `tab`, from 1: `op: open` (`url`, `opener`?,
  `headless`), `navigate` (the top frame's `url`), `return` (`to`, the `intent` started, `ok`, and
  `error` if the device refused it), `closed` (`reason`: `returned`, `command`, `page` or `browser`;
  `returned`, whether it handed back), and `error` when the browser cannot start. The `browser`
  command is the CLI's in this mode, never the simulator's, so an agent can complete a page no one
  sees. Its selectors search open shadow roots at every step (a web component's inner `input`
  matches `input[name=username]`); `text=Log in` is the innermost element containing that text,
  and `a >>> b` searches `b` inside each `a`. `fill`
  focuses the element, clears it and types as a keyboard does (`Input.insertText`), so the page's
  own listeners see the input; `click` scrolls it into view and clicks its centre with the mouse.
  Both wait up to `timeoutMs` for the element to appear.

  A navigation to a URL that is not the web's is caught as in `device` mode, below, before Chromium
  follows it: a full Chromium that follows one shows its external-protocol dialog, which no one
  sees, and its tab takes no pointer input after, so a tab the device refused would be stuck. Each
  navigation is handed back once; following the same link again hands it back again.
- **`device`** (the default): the device has a working default browser, as a phone does. `com.android.browser` is
  a browser activity of the simulator's, on the device's own screen: started for the link, over the
  app's task as a Custom Tab is (the app's top activity paused and stopped under it), not a
  `handoff`. Its toolbar shows the page's title and URL, and for a Custom Tab (the intent carries
  `android.support.customtabs.extra.SESSION`) a close button (`desc` `Close tab`) in the tab's
  `TOOLBAR_COLOR`. The page is a tab of a headless Chromium the simulator JVM starts on first use
  and drives over its DevTools protocol (the JDK's WebSocket client, nothing more), with a profile
  of its own deleted at exit and `--host-resolver-rules="MAP 10.0.2.2 127.0.0.1"`. The tab is the
  browser screen's size and density (`Emulation.setDeviceMetricsOverride`, mobile, touch, a phone
  Chrome's user agent) and is painted into it by `Page.startScreencast`, and after each touch or key
  by `Page.captureScreenshot`, so a `screenshot` right after a `tap` shows what the tap did.

  Everything the control channel does to a screen works on it. A touch that stays put is a click
  (`Input.dispatchMouseEvent` press and release at the point, in CSS pixels); one that moves
  scrolls (`mouseWheel`). Keys typed into it (`text`, `key`, the on-screen keyboard's commits) go to
  the page's focused element: characters as `Input.insertText`, Enter, Backspace, Delete, Tab,
  Escape, the arrows, Home, End and the page keys as `Input.dispatchKeyEvent`, and Ctrl / Meta with
  A, C, V, X or Z as `selectAll`, `copy`, `paste`, `cut` and `undo`. `hierarchy` and `find` see the
  page's links, buttons, fields, headings and text in view, open shadow roots included (a web
  component's inner `input`): each an `EditText` (a field: its value as `text`, its label as `desc`
  and `hint`, `password`, `focused`), a `Button` (a link or a control) or a `TextView`, with the
  element's `id` as its `resourceId` and its bounds on screen. So `tap {"resourceId":"username"}`,
  `text`, then `tap {"text":"Log in"}` signs in. They are read from the page (a script over the
  DOM, `Runtime.evaluate`) each time the hierarchy is asked for. Back goes back in the page's
  history, then closes the browser.

  When the page navigates to a URL that is not the web's (`rcha://auth-callback?code=…`, an
  `intent:` URL, `tel:`), by script, a link, a form or a server's redirect, Chromium never follows
  it: a script run before each document's own cancels it in the Navigation API's `navigate` event
  and reports it (`Runtime.addBinding`), and a document's `3xx` to one is failed at
  `Fetch.requestPaused`; `Page.frameRequestedNavigation` and a document's `Network.requestWillBeSent`
  catch what those miss, and stop the page's loading. (A full Chromium that follows one asks, in a
  dialog no one sees, whether to open an external application, and its tab takes no pointer input
  after.) Each navigation is reported once, however many of those see it. The
  browser starts the URL as Chrome on a phone does: `VIEW`, `BROWSABLE`, a new task (an `intent:`
  URL as Chrome parses it, its component dropped), through `startActivity`, so it resolves through
  the package manager like any intent and the app's `RedirectUriReceiverActivity` receives it. A
  Custom Tab closes first, so the app is on top again. A URL nothing takes leaves the page where it
  is (an `intent:` URL's `S.browser_fallback_url` loads instead).

  The browser serves Custom Tabs' connection too (`android.support.customtabs.action.CustomTabsService`
  in `com.android.browser`), so `CustomTabsClient.getPackageName` finds it and AppAuth's
  `BrowserSelector` opens a Custom Tab rather than a plain browser intent. The service answers
  every call (`warmup`, `newSession`, `mayLaunchUrl`, …) with `false` or nothing: no warm-up and
  no sessions, so a `CustomTabsSession`'s callbacks never come.

  `browser` events carry `mode: device`, the page's number `tab` (from 1, as in `host` mode), its
  `url` and `customTab`: `op: open` (with the `intent`), `navigate` (each document the top frame
  commits, and its `title` once it has one), `return` (`to`, the URL handed to the device, `ok`, and
  the `intent` started, or `handled: false` and any `fallback`), `closed` (`returned`: whether it
  handed a URL back) and `error` when Chromium cannot start (the screen then says so). The `browser`
  command lists the open pages as `tabs` (`pages` is the older name of the same list) with the
  newest one's `tab`, and with `url` opens one. The engine is one headless Chromium for the
  simulator JVM, found and started as below, on the first link.
  `-Dcomposeai.simulator.browser.trace=true` (in `COMPOSE_PREVIEW_SIMULATOR_JVM_OPTIONS`) prints
  every page event but frames to stderr.

  Without a Chromium, or one that will not start, the first link says so once (a `browser` event
  `op: error` and a line on stderr, naming how to install one or point `COMPOSE_PREVIEW_CHROMIUM` at
  one) and is handed off, as with `none`, as is every link after; the `browser` command answers
  `available: false` with the reason.

The device's browser, `com.android.browser`, is signed with the platform key's stand-in, as the other
system apps are: a browser picker (AppAuth's `BrowserSelector`) reads each browser's signatures.

#### Chromium

`host` and `device` find, start and drive their Chromium the same way (`:simulator-chromium`). The
browser is the first of:

1. `-Dcomposeai.simulator.chromium` (the simulator JVM's, through
   `COMPOSE_PREVIEW_SIMULATOR_JVM_OPTIONS`), then `$COMPOSE_PREVIEW_CHROMIUM`;
2. `$CHROME_PATH`;
3. the Chromium family on `PATH`: `chromium`, `chromium-browser`, `google-chrome`,
   `google-chrome-stable`, `chrome`, `microsoft-edge`, `microsoft-edge-stable` (each name in every
   directory before the next name);
4. macOS's `/Applications` (and `~/Applications`): Chromium, Google Chrome, Microsoft Edge;
5. Playwright's caches, `$PLAYWRIGHT_BROWSERS_PATH`, `~/.cache/ms-playwright`,
   `~/Library/Caches/ms-playwright` and `/opt/pw-browsers`: each one's newest `chromium-<n>` build;
6. `chrome-headless-shell`, on `PATH` or in those caches, only when there is nothing else (it has
   no window, so it always runs headless).

A headless launch (`device`, and `host` without a window) takes `chrome-headless-shell` straight
after the first, ahead of `$CHROME_PATH` (which other tools share), when one is installed (`npx playwright install chromium-headless-shell`): it
needs about 40% less memory than a full Chromium (232 MB against 373 MB for the same sign-in).

The first three are taken as given: a path that is wrong fails to start rather than running another
browser. Each launch has a profile of its own in a temporary directory, deleted when the browser
ends or fails to start; DevTools on a port the OS picks (`--remote-debugging-port=0`, read back from
the profile's `DevToolsActivePort`); `--host-resolver-rules="MAP 10.0.2.2 127.0.0.1"`; `--headless=new`
when there is no window; and an environment without `LD_LIBRARY_PATH` / `LD_PRELOAD` (the
simulator's host natives are not Chromium's). Chromium runs without its sandbox as root or where
AppArmor keeps unprivileged processes from making user namespaces
(`kernel.apparmor_restrict_unprivileged_userns`, GitHub's Ubuntu runners), and is started once more
without it if it exits blaming the sandbox. A Chromium that will not start fails with the end of
its own log. The DevTools client is the JDK's WebSocket and nothing more: its socket thread only
completes answers and queues events, which go to their listeners on a thread of their own, so a
caller waiting for an answer never holds up its arrival, whatever it holds.

```
→ {"id":1,"cmd":"tap","text":"Connect"}
← {"event":"browser","id":1,"mode":"script","op":"open","waiting":true,"url":"http://10.0.2.2:8123/auth/authorize?redirect_uri=rcha%3A%2F%2Fauth-callback&state=…","customTab":false,…}
→ {"id":2,"cmd":"browser","url":"rcha://auth-callback?code=6f1…&state=…"}
← {"event":"browser","id":1,"op":"return","to":"rcha://auth-callback?code=6f1…&state=…",…}
← {"id":2,"ok":true,"result":{"answer":"return","started":{…"activity":"net.openid.appauth.RedirectUriReceiverActivity"…},…}}
```

With the default `--browser device`, the same sign-in on the device's screen, Home Assistant's login page in
its browser:

```
→ {"id":1,"cmd":"tap","text":"Connect"}
← {"event":"browser","mode":"device","op":"open","tab":1,"url":"http://10.0.2.2:8123/auth/authorize?…","customTab":true,"intent":{…}}
← {"event":"activity","state":"resumed","activity":"ee.schimke.composeai.simulator.BrowserActivity",…}
← {"event":"browser","mode":"device","op":"navigate","tab":1,"url":"http://10.0.2.2:8123/auth/authorize?…","customTab":true,"title":"Home Assistant"}
→ {"id":2,"cmd":"tap","resourceId":"username"}
→ {"id":3,"cmd":"text","text":"restore"}
→ {"id":4,"cmd":"tap","resourceId":"password"}
→ {"id":5,"cmd":"text","text":"…"}
→ {"id":6,"cmd":"tap","text":"Log in"}
← {"event":"browser","mode":"device","op":"return","tab":1,"to":"rcha://auth-callback?code=…&state=…","ok":true,"intent":{…},…}
← {"event":"activity","state":"resumed","activity":"net.openid.appauth.RedirectUriReceiverActivity",…}
← {"event":"browser","mode":"device","op":"closed","tab":1,"returned":true,…}
← {"event":"activity","state":"newIntent","activity":"net.openid.appauth.AuthorizationManagementActivity",…}
```

![Home Assistant's login page in the device's browser, a Custom Tab](design/evidence/browser-device/ha-login.png)

With `--browser host`, the same sign-in, completed in the page:

```
→ {"id":1,"cmd":"tap","text":"Connect"}
← {"event":"handoff","handler":"com.android.browser","intent":{"action":"android.intent.action.VIEW","data":"http://10.0.2.2:8123/auth/authorize?…",…},…}
← {"event":"browser","mode":"host","op":"open","tab":1,"url":"http://10.0.2.2:8123/auth/authorize?…","headless":true}
← {"event":"browser","mode":"host","op":"navigate","tab":1,"url":"http://10.0.2.2:8123/auth/authorize?…"}
→ {"id":2,"cmd":"browser","op":"fill","selector":"input[name=username]","value":"restore"}
→ {"id":3,"cmd":"browser","op":"fill","selector":"input[name=password]","value":"…"}
→ {"id":4,"cmd":"browser","op":"click","selector":"text=Log in"}
← {"event":"browser","mode":"host","op":"return","tab":1,"to":"rcha://auth-callback?code=…&state=…","intent":{…},"ok":true}
← {"event":"activity","state":"resumed","activity":"net.openid.appauth.RedirectUriReceiverActivity",…}
← {"event":"browser","mode":"host","op":"closed","tab":1,"reason":"returned","returned":true}
```

### WebView (`--webview`)

An app's `android.webkit.WebView` loads and draws its pages, whatever `--browser` says: `--webview
chromium`, the default for every kind of launch (driven, unattended, the Kotlin client's
`AppSimulatorLauncher`), wherever a Chromium is found. Each WebView is a page (a DevTools target) of
the same host Chromium the device browser uses (found and started as there, on first use), in a
browser context the app's WebViews share, so they share cookies and storage as a device's WebView
profile does, apart from the device browser's. `--webview none` keeps Robolectric's WebView, which
records its calls and loads nothing, and starts no Chromium: for a run that must not start a
browser. Without a Chromium (or one that will not start), the first WebView says so once (a
`webview` event `op: error` and a line on stderr) and every WebView stays blank, as with `none`.
`AppSimulatorLaunch.webview` and a fixture's `launch: {webview: none}` set it too.

The framework's own `WebView` class runs: the simulator gives it a `WebViewProvider` (and the
framework's `WebViewFactory` a factory), as a device's Chromium package does, so an app's subclass,
a Compose `AndroidView`, and every overload reach it.

- **The view.** The page is the view's laid-out size in CSS pixels at the display's density
  (`Emulation.setDeviceMetricsOverride`, mobile, touch), resized with it, and painted into it by
  `Page.startScreencast` while the view is attached and shown, and after each touch or key by
  `Page.captureScreenshot`, so a `screenshot` right after a `tap` shows what the tap did. A touch
  that stays put is a click (`Input.dispatchMouseEvent`); one that moves scrolls (`mouseWheel`).
  Keys and text (`text`, `key`, the on-screen keyboard's commits) go to the focused element as in
  the device browser. `hierarchy`, `find` and `tap {"resourceId":…}` see the page's links,
  buttons, fields and text in view (`EditText`, `Button`, `TextView` nodes under the
  `android.webkit.WebView`), read from the DOM when asked. `computeVerticalScrollOffset` and
  `canScrollVertically` follow the page, so a `SwipeRefreshLayout` around it works.
- **Loading.** `loadUrl` (its headers sent with the request: `Fetch.continueRequest`), `postUrl`,
  `loadData`, `loadDataWithBaseURL` (a page at the base URL's origin, its body answered through
  `Fetch.fulfillRequest`), `reload`, `stopLoading`, `goBack` / `goForward` / `goBackOrForward` and
  their `canGo…`, `getUrl`, `getOriginalUrl`, `getTitle`, `getProgress`, `getContentHeight`,
  `copyBackForwardList`, `clearHistory`, `destroy` (which closes the page). `file:///android_asset/`
  and `file:///android_res/` are the APK's assets and resources: Chromium cannot pause a `file:`
  load, so such a page is at a stand-in origin (`https://android-asset.invalid/`) that no network
  serves, and every URL the app sees is mapped back.
- **JavaScript.** `evaluateJavascript(script, callback)`: `Runtime.evaluate`, its value as a
  device's WebView hands it back (JSON: `"text"`, `3`, `{"a":1}`, `null` for `undefined` or an
  exception), the callback on the main thread. `addJavascriptInterface(object, name)` puts `name` on
  `window` from the next document on, before its own scripts run (`Page.addScriptToEvaluateOnNewDocument`),
  with each of the object's `@JavascriptInterface` methods: one returning nothing calls back
  through `Runtime.addBinding`; one returning a value makes a synchronous request (to
  `/__simulator_java_bridge__` on the page's origin) that is answered through `Fetch` with the
  method's value. Methods run on a `JavaBridge` thread, as on a device, with JavaScript's arguments
  converted to their parameters' types. `removeJavascriptInterface` takes effect from the next
  document. `javaScriptEnabled` is off until the app turns it on, as on a device.
- **`WebViewClient`.** `shouldOverrideUrlLoading` (the `WebResourceRequest` overload, whose default
  calls the deprecated `String` one) hears every navigation the page starts in its main frame: a
  link, `location`, a form's `GET`, a server's redirect (`isRedirect`), each paused at
  `Fetch.requestPaused` until it answers; `true` cancels it. A navigation to a scheme that is not
  the web's (`homeassistant://auth-callback?code=…`, `intent:`, `tel:`) never reaches Chromium's
  own handling (the device browser's guard) and is asked about the same way; one the client leaves
  fails with `ERROR_UNSUPPORTED_SCHEME`. Without a client, the WebView starts such a URL as a
  device's does (`Intent.parseUri`, `BROWSABLE`). `onPageStarted` (the main frame's commit),
  `onPageFinished` (its `load`, or a page restored from the back-forward cache),
  `doUpdateVisitedHistory` (`canGoBack` already right), `onLoadResource`, `onReceivedError`
  (`net::ERR_…` as `ERROR_HOST_LOOKUP`, `ERROR_CONNECT`, `ERROR_TIMEOUT`, …), `onReceivedHttpError`
  (a status of 400 or more). `shouldInterceptRequest`, when the client overrides it, is asked about
  every request, on a thread of its own, and a `WebResourceResponse` answers it.
- **`WebChromeClient`.** `onConsoleMessage` (each `console` call and uncaught exception; one the
  client does not take goes to logcat as `chromium`), `onProgressChanged`, `onReceivedTitle`,
  `onJsAlert` / `onJsConfirm` / `onJsPrompt` / `onJsBeforeUnload` (`Page.javascriptDialogOpening`;
  the `JsResult` answers the page). A dialog the client leaves is shown as a device's WebView shows
  it, an `AlertDialog` over the activity; without a chrome client, dialogs are dismissed.
- **`CookieManager`** is the WebViews' context's cookie jar: `setCookie`, `getCookie`,
  `removeAllCookies`, `removeSessionCookies`, `hasCookies`, `flush`. A cookie the app sets before its
  first WebView is kept and handed to the context when it starts. `setAcceptCookie(false)` keeps the
  pages from sending or keeping cookies: the context's cookies are kept aside (the app's own calls
  still read and change them) until cookies are accepted again, `document.cookie` is off, and a
  response that sets one anyway has the context cleared after it. That is not full enforcement:
  Chromium stores a `Set-Cookie` before DevTools sees the response, so until the clear lands, a
  request in between can still carry it: the redirect that response leads to, and subresource
  requests the page makes in parallel. Enforcing it fully would need every request intercepted
  while cookies are refused, to strip its `Cookie` header.
- **`WebSettings`**: `userAgentString` (a device WebView's own by default,
  `… (Linux; Android 16; <model> Build/<id>; wv) … Version/4.0 Chrome/<version> Mobile …`, also
  `WebSettings.getDefaultUserAgent`), `javaScriptEnabled` (`Emulation.setScriptExecutionDisabled`,
  off until the app turns it on), `textZoom` (`-webkit-text-size-adjust`), `blockNetworkLoads`
  (the page offline) and `useWideViewPort` reach the page; the others are recorded only (DOM
  storage is always on). As on a device, a page lays out at the view's width unless the app turns
  `useWideViewPort` on, when its viewport tag decides (980 CSS pixels without one).
- **Background.** `setBackgroundColor` is the page's background where it draws none. A transparent
  one shows the window behind the view, as on a device, since frames then keep their alpha.
- **Navigation state.** `getUrl`, `getOriginalUrl` (what each main-frame navigation asked for,
  before a server's redirect: the app's, the page's own and history's), `getTitle` (current by
  `onPageFinished`), `getProgress`, `canGoBack` / `canGoForward` and `copyBackForwardList` follow the
  page, not only the app's calls.
- **androidx.webkit.** `WebView.getCurrentWebViewPackage()` (and `WebViewCompat`'s) is
  `com.google.android.webview` at Chromium's version. Its support library glue reports only the
  `WebSettings` features the framework's own settings carry (`ALGORITHMIC_DARKENING`,
  `FORCE_DARK`, `OFF_SCREEN_PRERASTER`, `SAFE_BROWSING_ENABLE`, `DISABLED_ACTION_MODE_MENU_ITEMS`),
  each call going to the framework method of the same name, so `WebSettingsCompat` works where
  API 33+ reports them supported. Every other feature is unsupported (`WEB_MESSAGE_LISTENER`,
  `DOCUMENT_START_SCRIPT`, `FORCE_DARK_STRATEGY`, …) and the app falls back, as with an old
  WebView: Home Assistant Companion uses its `externalApp` bridge, not `addWebMessageListener`.
- **Lifecycle.** Each WebView is a page of its own; `destroy()` closes it; a detached or hidden
  view is not painted (its scripts still run); a WebView the app drops without `destroy()` is
  garbage-collected as on a device, and its page closes with it.

`webview` events report each WebView by its number, `tab` (from 1), with its `url` and `title`:
`op: open` (`engine`: whether it has a Chromium, `class`), `navigate` (each document the main frame
commits; `sameDocument` for the History API), `loaded`, `title`, `override` (a navigation
`shouldOverrideUrlLoading` was asked about: `to`, `overridden`), `bridge` (a call of an
`addJavascriptInterface` object: `interface`, `method`, never its arguments), `console` (`level`,
`message`, `source`, `line`), `dialog` (`type`, `message`), `error` (the main frame's: `to`,
`error`, `code`; or no Chromium), `crashed` (the page's renderer went away) and `closed`
(`collected` when the app dropped it). The `webview` command lists the open WebViews (`tabs`:
`tab`, `url`, `title`, `progress`, `canGoBack`, `attached`, `shown`, `interfaces`) and with `eval`
runs a script in one (`tab`, else the newest on screen, else the newest), answering its value as `evaluateJavascript` would.
`-Dcomposeai.simulator.browser.trace=true` prints every page event but frames to stderr.

Home Assistant Companion, against a real Home Assistant: onboarding's WebView shows HA's login
page, the page's redirect to the app reaches `shouldOverrideUrlLoading`, and the frontend's external
bus authenticates through the app's `externalApp` interface
([`ha_companion_e2e.py`](design/evidence/webview/ha_companion_e2e.py)):

```
→ {"id":4,"cmd":"tap","text":"Connect"}
← {"event":"webview","op":"open","tab":1,"url":null,"engine":true,"class":"android.webkit.WebView"}
← {"event":"webview","op":"navigate","tab":1,"url":"http://10.0.2.2:8133/auth/authorize?response_type=code&client_id=https://home-assistant.io/android&redirect_uri=homeassistant://auth-callback"}
→ {"id":5,"cmd":"tap","resourceId":"username"}
→ {"id":6,"cmd":"text","text":"restore"}
→ …
→ {"id":9,"cmd":"tap","text":"Log in"}
← {"event":"webview","op":"override","tab":1,"to":"homeassistant://auth-callback?code=…","overridden":true,…}
→ …
← {"event":"webview","op":"open","tab":3,…}
← {"event":"webview","op":"navigate","tab":3,"url":"http://10.0.2.2:8133/?external_auth=1"}
← {"event":"webview","op":"bridge","tab":3,"interface":"externalApp","method":"externalBus",…}
← {"event":"webview","op":"bridge","tab":3,"interface":"externalApp","method":"getExternalAuth",…}
← {"event":"webview","op":"title","tab":3,"url":"http://10.0.2.2:8133/home/overview?external_auth=1","title":"Overview – Home Assistant"}
→ {"id":20,"cmd":"webview","eval":"document.querySelector('home-assistant').hass.user.name"}
← {"id":20,"ok":true,"result":{"tab":3,"url":"…/home/overview?external_auth=1","result":"\"Simulator Test\""}}
```

![Home Assistant's login page in Home Assistant Companion's onboarding WebView](design/evidence/webview/1-login.png)
![Home Assistant Companion's dashboard, signed in through the external bus](design/evidence/webview/3-dashboard.png)

### App Actions, AppSearch and App Functions

**App Actions.** `assistant` lists the `<capability>` elements of the `shortcuts.xml` the app's
activities declare (`android.app.shortcuts` metadata), each with its fulfilling `<intent>`s and
their `<parameter>`s, and the shortcuts bound to it (`<capability-binding>`, the inline inventory).
`invoke` with `params` builds the first intent whose required parameters are given: a
`<url-template>` is expanded (`{var}`, `{+var}`, `{#var}`, `{?a,b}`, `{&a}`, with parameters
named by their built-in intent name or their `android:key`), otherwise each parameter becomes an
extra under its key. The intent starts with `FLAG_ACTIVITY_NEW_TASK`, as from Assistant.

```
→ {"id":1,"cmd":"assistant","invoke":"actions.intent.OPEN_APP_FEATURE","params":{"feature":"inbox"}}
← {"id":1,"ok":true,"result":{"capability":"actions.intent.OPEN_APP_FEATURE","intent":{"action":"android.intent.action.VIEW","data":"myapp://feature?feature=inbox",…},"result":{…}}}
```

**AppSearch.** androidx.appsearch's `LocalStorage` (whose Icing engine is a native library that
cannot load here) and `PlatformStorage` (whose framework `AppSearchManager` Robolectric does not
have) both hand out an in-memory session, kept apart per storage and database: schemas, put, get
and remove by id, remove by query, namespaces, and search (each query term must match a word of a
string property, as a prefix or exactly per the spec's term match; filtered by schema type and
namespace; newest first, paged by `resultCountPerPage`). The data lasts as long as the simulator.
The framework's own `AppSearchManager`, used without androidx, is still absent.

**App Functions.** `appfunctions` lists the services that handle
`android.app.appfunctions.AppFunctionService` (the platform's, or androidx.appfunctions'
`PlatformAppFunctionService`) and the function ids their generated `app_functions.xml` /
`app_functions_v2.xml` assets name. `execute` calls the service's `onExecuteFunction` as the system
does for an agent, from `com.android.shell` (as `adb shell cmd app_function execute-app-function`
does), with `params` as the parameter document (strings, numbers, booleans, objects, arrays of
one of them), and replies with the result document's properties (`androidAppfunctionsReturnValue`
for androidx's) or the function's error; a function that answers later sends an `appFunction`
event. It needs API 36 or later, where the platform type exists; the default level, 37, has it.
On [apksim](#apksim-the-default-on-linux-and-macs) an app finds and calls its own functions, as an agent in it does;
the command, and other apps' functions, are Robolectric's.

The metadata is every XML asset whose root is `<appfunctions>`: androidx.appfunctions 1.0 names
each service's file (`appFunctionXmlFileName`, which the service's `android.app.appfunctions.v2`
property points at), and earlier versions used `app_functions_v2.xml` / `app_functions.xml`. Where
a function's parameters and response are declared, `params` is converted as the library reads it,
by the declared type rather than the JSON one: an `Int` or `Long` is a long property (`2.0` will
do, `2.5` will not), a `Float` or `Double` a double (`2` will do), a list a property of every value
(an empty list or a list of one included), bytes base64, and a nested object a document whose
schema type is its class (`"@type"` names which class a `oneOf` value is, by qualified or simple
name). The result comes back the same way: a list is always a list. A value no parameter document
could hold is refused with `ERROR_INVALID_ARGUMENT` before the app is called; a parameter the
metadata does not declare is passed as its JSON type, as a caller could. `describe` gives each
function's `inputSchema` and `outputSchema` (`result`, absent for `Unit`), `enabledByDefault`,
`deprecated`, `schema` (category, name, version) and the `service` that runs it.

```
→ {"id":1,"cmd":"appfunctions","execute":"ee.schimke.probe.Notes#createNote",
   "params":{"note":{"title":"Milk"},"tags":["shop"],"weight":1}}
← {"id":1,"ok":true,"result":{"requestId":1,"function":"ee.schimke.probe.Notes#createNote","pending":true,…}}
← {"event":"appFunction","requestId":1,"function":"ee.schimke.probe.Notes#createNote",
   "result":{"androidAppfunctionsReturnValue":{"id":7,"title":"Milk","tags":["shop"],"weight":1}}}
```

#### App Functions as MCP tools

`android-simulator mcp serve --app-functions` (or `ANDROID_SIMULATOR_MCP_APP_FUNCTIONS=1`), or a
`simulator_launch` with `appFunctions: true`, makes each App Function the launched app declares an
MCP tool of its own, so the agent under test calls the app as an assistant would on a device.
Nothing is exposed otherwise; a launch can opt out with `appFunctions: false`.

- The tool is `app_<function>` (the method of `Class#method`), `app_<Class>_<function>` when two
  functions share a name, and `app_<simulator>_<Class>_<function>` when two simulators do. Its
  description is the function's KDoc with its id and app; its input schema is the parameters, its
  output schema the return value under `result`; `_meta["ee.schimke.android-simulator/appFunction"]`
  has the simulator, device, package, function id and service.
- A call is `appfunctions execute` from `com.android.shell`, waiting for the `appFunction` event of
  a function that answers later. The result is `{"result": <return value>}`; an
  `AppFunctionException` is an error result with `structuredContent.error` (`code`, `name` such as
  `ERROR_INVALID_ARGUMENT`, `message`).
- The launch's result lists the tools (`appFunctions.tools`), and the host is sent
  `notifications/tools/list_changed` as they come with a launch, are read again after
  `simulator_restart` / `simulator_update` / `simulator_reload`, and go with `simulator_stop` or
  an exit. With `install` or `pair`, every app's functions are tools, each called on its device.
- `appFunctions` needs API 36 or later, which the default level (37) is; a launch that names a
  level below 36 says why there are no tools.
- What the simulator does not do: the system's enabled state (`setAppFunctionEnabled`; a function
  not enabled by default says so in its description but still runs), functions an app registers
  at run time rather than from a service, and `Parcelable` parameters, which JSON cannot carry.

### Location routes

`location` with `route` plays a route back, as the emulator's extended controls play a GPX or KML
file and Xcode plays City Run or Freeway Drive. It is a file, or a preset laid out from the current
fix:

```
→ {"cmd":"location","route":"fixtures/routes/city-jog.gpx"}
→ {"cmd":"location","route":"run","speed":2,"loop":true}
→ {"cmd":"location","op":"pause"}            pause, resume, stop; status reports it
→ {"cmd":"clock","advance":"5m"}             300 fixes, each at its own time
```

| Route | What it is |
| --- | --- |
| a `.gpx` file | its track points (`trkpt`), else its route points, else its waypoints, with `ele` and `time` |
| a `.kml` file | a `gx:Track`'s `gx:coord`s and `when`s, else its `LineString`s' and `Point`s' coordinates |
| a `.geojson` file | `LineString`, `MultiLineString`, `MultiPoint` and `Point` coordinates (`[lng, lat, alt]`), timed by a feature's `coordTimes` (or `times`) |
| `run` | a 2 km loop at 3 m/s, climbing and falling 8 m |
| `cycle` | a 6 km loop at 6 m/s, climbing and falling 15 m |
| `drive` | 20 km out along a gently curving road at 30 m/s (108 km/h), and back a lane over |

A file's points move at their own times; points without times at `metersPerSecond` (5). A path is
absolute or relative to the simulator's working directory; in a `--state` file
(`location: { route: city-jog.gpx }`) or a scenario's step it is relative to that file. `speed`
plays it faster or slower (the reported ground speed scales with it), `loop` starts it again at its
end, and `intervalMs` (1000) is the time between fixes. A route that does not loop ends on its last
point.

Each fix is interpolated along the route with its bearing (the segment's), ground speed, altitude
and accuracy (5 m, `drive` 10 m), and goes where a `location` fix goes: the platform's GPS, network
and fused providers, Google Play services' fused location, and plugins that observe location.
On a watch, Health Services' exercise follows a route as a run does: while the exercise is active,
each fix is an exercise update with the new `LOCATION`, its `SPEED`, `PACE` and
`ABSOLUTE_ELEVATION`, and adds the ground from the last fix to `DISTANCE` and the climb or descent
to `ELEVATION_GAIN` / `ELEVATION_LOSS` (their totals and stats too, so distance goals fire). Ground
covered while paused is not counted (the first fix during or after the pause is where it resumes),
and a jump faster than 100 m/s (a new place set by
hand) is not counted. `whs` reports the latest fix's values under `location`. Fixes follow the simulator's own clock: while the app runs they
come a second apart in real time, and `clock advance` steps to each fix's time in turn, so a jump
of a minute delivers sixty fixes with their own timestamps, the same on every run. A `location`
event reports each one (`state: "fix"`, `index`, `lat`, `lng`, `altitude`, `bearing`, `speed`,
`accuracy`, `routeMs`, `time`, and `lap` when looping) and each change (`started`, `paused`,
`resumed`, `stopped`, `finished`). A fix of its own (`lat`/`lng` or `place`) stops the route, as
it does in the emulator. In a scenario, the step is `location: { route: … }`, and the recorder
keeps it. The emulator console's `geo fix` and `geo nmea` set single fixes, which is what Android
Studio's route playback sends.
[`fixtures/routes`](../fixtures/routes) has a 200-second jog to try.

### Display, fold and device state

The emulator's extended controls, over the same channel. Every display command is a
configuration change made as a device makes one: Robolectric's display and resources change, then
the top activity gets `onConfigurationChanged` if its manifest `configChanges` covers what changed
(`screenSize|smallestScreenSize|screenLayout|orientation` for a resize), and is recreated
otherwise, through the app's `AppComponentFactory` (an activity Metro or Dagger constructs has no
no-argument constructor) and keeping its `ViewModel`s. A resize derives the smallest width, the
`small`…`xlarge` and `long` buckets and the orientation from the new size, as the framework does
(Robolectric's `+` merge would keep the old ones); locale, night mode and density carry over. Each
reply is the `display` object. [`samples/adaptive`](../samples/adaptive) is a responsive,
fold-aware app to try them on.

A phone (tablets and foldables included) also turns its display for the top activity, as the
window manager does. An activity locked to landscape or portrait (the manifest's
`screenOrientation`, or `setRequestedOrientation`: `landscape`, `sensorLandscape`, `userPortrait`
and the like) turns a display in the other orientation when it resumes or asks, so a landscape
game (Pixel Wheels) fills a phone rather than being letterboxed in portrait. When an unlocked
activity, the home screen included, is back on top, the display returns to where it was. A
display command (`rotate`, `resize`, `device`, ...) is the user's choice and is kept. A TV, car,
watch, headset and a `desktop` window keep their display, as on those devices. On Android 16 and
later, a large screen ignores the lock as it does on a device (`sw` 600dp and up, `targetSdk` 36+,
not a game).

The presets are Android Studio's reference devices: `phone` 411×891dp, `foldable` 673×841dp open
with a flat vertical fold, `foldable-folded` its 411×891dp outer screen with none, `tablet`
1280×800dp, `desktop` 1920×1080dp at mdpi. The others use the launch's density (the window
draws one device pixel per screen pixel). `launch --device <preset>` starts on one.

**A foldable's hinge.** On `foldable` and `foldable-folded` the device has a hinge, at an angle
from 0° (shut) to 180° (open flat), and `fold` turns it: `{"cmd":"fold","value":"close"}` shuts it
over 800 ms, `{"cmd":"fold","value":"open","durationMs":1500}` opens it more slowly, and
`{"cmd":"fold","angle":100}` sets it at once. The angle decides what the device does, by the
emulator's foldable postures: below 30° the app is on the cover screen (`foldable-folded`'s
411×891dp, no fold), from 30° on the inner screen (673×841dp) with a `HALF_OPENED` fold, and from
150° with a `FLAT` one. Crossing a boundary is a configuration change, as on a device, so an app
that keeps its state through one keeps it across a fold; turning within one only moves the hinge.
The turn eases in and out, a step a frame on the main thread. A turned display (`rotate`) keeps
its orientation as it folds, and the fold's axis turns with it, so a landscape device half-opened
is in tabletop. `display` reports the hinge as `hinge` (`angle`, `posture`: `shut`,
`half-opened` or `flat`, `screen`: `inner` or `outer`, both screens' sizes `innerDp` and
`outerDp`, the `density`, and while it turns `from`, `to`, `durationMs` and `elapsedMs`), and each
change is a `fold` event carrying the same with a `state`: `turning` as a turn starts, `posture`
when it crosses a boundary (`changed`), `set` when it ends, and `none` when the device stops
being a foldable (`device phone`, a `resize`). The emulator console's `fold` and `unfold`, and
Android Studio's hinge angle and posture controls (`setPhysicalModel` `HINGE_ANGLE0`, `POSTURE`),
set it at once.

**Folds** reach the app through Jetpack WindowManager, the way a device's do. A device's system
image ships the WindowManager *extensions* (`androidx.window.extensions`), which apps compile
against and do not bundle; Robolectric has none, so an app's `WindowInfoTracker` found nothing and
reported no display features. `:simulator-host` carries its own extensions at vendor API level 2
(`Foldables`), which the app's `androidx.window` finds and validates by reflection as on a device.
They report one `FoldingFeature` across the middle of the window — `FLAT` or `HALF_OPENED`,
vertical or horizontal, a zero-width `FOLD` or, with `hingeDp`, a `HINGE` band (a dual-screen
device) — or none. So Compose's `currentWindowAdaptiveInfo()` sees the posture (`isTabletop`) and
the hinge list, `NavigationSuiteScaffold` moves to a bottom bar in tabletop, and Material 3's pane
scaffolds avoid a separating hinge. Activity embedding and rear-display window areas are not
implemented; the library finds them missing and reports them unsupported.

### Developer options

The developer options an app is tested against, each a setting as on a device (`adb shell settings
put …`, or `{"cmd":"settings","namespace":…,"key":…,"value":…}`, which puts when it has a value):

- **Don't keep activities** (`global always_finish_activities` 1, or `--dont-keep-activities` from
  launch). An activity the user leaves, for another of the app's, the home screen, or another app
  (a [`--browser`](#the-browser---browser) page, an app the simulator hands off to), is destroyed once it stops,
  though not one the screen merely sleeps over, keeping only its saved state, which goes through a parcel as the system
  keeps it. When it comes back (Back, the launcher's icon, a result) it is created again from that
  state through the app's `AppComponentFactory`: `onCreate` with the bundle, `onStart`,
  `onRestoreInstanceState`, `onActivityResult` when it asked for one, then `onResume`. The
  `activity` events say so: `destroyed` with `dontKeepActivities: true`, then `created` with
  `restored: true`. State that does not parcel is an `error` event (`kind: savedState`). The
  [`dontKeepActivities` check](#common-checks-check) leaves the first screen and comes back.
  `kill` is the harsher case: the whole process goes, services included.
- **Pseudo-locales** (`en-XA`, `ar-XB`). Set the locale as a configuration change,
  `{"cmd":"qualifiers","value":"+en-rXA"}` (or `+ar-rXB`). An APK built with
  `pseudoLocalesEnabled` has its own pseudo-localised strings; otherwise the simulator makes them
  as resources are read, as `aapt2` would have: `en-XA` accents each letter, brackets the string
  and lengthens it by about a third (`[Šéţţîñĝš one two]`), and `ar-XB` wraps it in right-to-left
  marks and lays the app out right to left. Format arguments, markup, URLs and class names are left
  alone. The `localization` command audits the screen in that locale (ellipsized, clipped or
  overlapping text, missing translations, and hard-coded strings, which a pseudo-locale shows up
  as not pseudo-localised), and `check --locales en-XA,ar-XB` runs it with a screenshot of each.
- **Show taps** (`system show_touches` 1) and **Pointer location** (`system pointer_location` 1).
  Screenshots of the default display draw them as the system draws them over the screen: a disc
  under each finger, and a strip of the pointer's coordinates (`P: 0 / 1  X: … Y: …`) over the
  last gesture's trail, with crosshairs at its end. A screenshot comes after the gesture, so a
  finger lifted within the last second is still drawn. The window has its own marks for the
  agent's input (`showAgent`).
- **Remove animations** (`global animator_duration_scale` 0): `ValueAnimator`'s duration scale, as
  the system sets it when the setting changes; 0 ends each animator at once, as a test device with
  animations off does. `transition_animation_scale` and `window_animation_scale` are stored for the
  app to read.

### Display cutouts and edge-to-edge

The default display can have a **cutout**, shaped as the emulator's cutout overlays shape it
(Developer options › Simulate a display with a cutout, `cmd overlay enable
com.android.internal.display.cutout.emulation.<name>`): `none` (the default), `punch-hole` (the
overlay's `hole`), `tall`, `double`, `corner` or `waterfall`. Each is the overlay's own
`config_mainBuiltInDisplayCutout` path, status bar height and waterfall edges, built by the
framework's `DisplayCutout.fromSpec` and turned with the display (`DisplayCutouts`). `hole`'s path
is in pixels for a 420 dpi screen; here it is the same shape in dp, so it is the same size at any
density.

```bash
android-simulator start app.apk --cutout tall
android-simulator cmd '{"cmd":"display","cutout":"punch-hole"}'
adb shell cmd overlay enable com.android.internal.display.cutout.emulation.corner
adb shell cmd overlay disable com.android.internal.display.cutout.emulation.corner
```

The app sees the cutout as it would on a device:

- **`WindowInsets.getDisplayCutout()`** with its bounding rects, safe insets, waterfall insets and
  path (`getBoundingRects`, `getSafeInsets`, `getCutoutPath`), and **`displayCutout()` insets**
  (`WindowInsets.Type.displayCutout()`, `WindowInsetsCompat.Type.displayCutout()`, Compose's
  `WindowInsets.displayCutout` and so `safeDrawing`), from the per-side insets sources a device's
  window manager adds. Robolectric's `SystemUi` sets neither; `SimulatorShadowInsetsState` adds
  both to every window's insets state, so a window laid out below the status bar sees none of it and
  an edge-to-edge one all of it.
- **`Display.getCutout()`**, for the display's size and rotation.
- **A status bar as tall as the overlay makes it** (48dp for `tall`, `double` and `corner`, the hole's
  52dp, 28dp in landscape), never shorter than the cutout, so `statusBars()` insets and the
  simulator's own status bar grow with it.

Screenshots and the desktop window draw the cutout filled black over every window, as the emulator
does (`config_fillMainBuiltInDisplayCutout`); a waterfall display has no notch, so its curved edges
are shaded instead. `display` reports `cutout` (`name`, `overlay`, `boundingRects`, `safeInsets`,
`waterfallInsets`, `statusBarHeightPx`), and a change is a `cutout` event. Changing it lays every
window out again, as an overlay change does.

| `cutout` | ![none](design/evidence/display-cutouts/none.png) | ![punch-hole](design/evidence/display-cutouts/punch-hole.png) | ![tall](design/evidence/display-cutouts/tall.png) | ![double](design/evidence/display-cutouts/double.png) | ![corner](design/evidence/display-cutouts/corner.png) | ![waterfall](design/evidence/display-cutouts/waterfall.png) |
|---|---|---|---|---|---|---|
| | `none` | `punch-hole` | `tall` | `double` | `corner` | `waterfall` |

![The tall cutout turned to landscape: at the left edge, where no bar covers it, the app pads its list clear of it](design/evidence/display-cutouts/tall-landscape.png)

**`layoutInDisplayCutoutMode`.** Every window gets the cutout through its insets, so `SHORT_EDGES`,
`ALWAYS`, and `DEFAULT` with the cutout inside a system bar (portrait) behave as on a device, and on
API 35 and later, where edge to edge is enforced (for an app targeting it), so do all of them,
`NEVER` included, for every window but a floating one. Without that, a window that asks for
`NEVER`, or `DEFAULT` with a cutout at the side in landscape, is moved clear of the cutout on a
device; the simulator does not move its frame, but leaves it out of `e2e.under-cutout`. A
floating window (a dialog, `windowIsFloating`) is not made edge to edge and keeps its own mode,
and with `DEFAULT` it is laid out clear of the bars and so of the whole cutout: its text and
controls are judged by that, not by the activity's window under it.

**Edge to edge.** Together with the [navigation bar](#navigation-bar-and-lock-screen) these make an
edge-to-edge check: on API 35 and later every window is laid out behind transparent system bars
(and `enableEdgeToEdge()` does the same before it); `navigationBar {"mode":"gesture"|"buttons"}`
switches between the 24dp handle with no scrim and the 48dp three-button bar, whose contrast scrim
a window can turn off; the keyboard's `ime()` insets come and go with it (at once: there is no
`WindowInsetsAnimation` progress). The findings `e2e.under-system-bar` and `e2e.under-cutout` (in
`--findings e2e`) report text and controls the bars or the cutout hide, so
`--cutout tall --findings e2e` on a landscape turn (`rotate`) finds the list item under the notch
that no status bar covers.

### More than one display

An app can use more than one display, as a phone with a monitor or TV attached does. `launch
--display <spec>` (repeatable) connects one before the app starts — a size in dp with an optional
density, then `name=` and `type=`: `--display 1280x720@mdpi,name=TV`, `--display rear,411x891`
— and `displays` adds, changes and removes them while it runs:

```
→ {"cmd":"displays","action":"add","name":"TV","widthDp":960,"heightDp":540,"density":"mdpi"}
← {"event":"display","state":"added","display":{"id":1,"name":"TV","type":"external",...}}
→ {"cmd":"tap","textContains":"tap the presentation","display":1}
→ {"cmd":"screenshot","display":"all","path":"/tmp/shot.png"}   # shot.png, shot-display1.png
→ {"cmd":"startActivity","intent":{"component":".SecondActivity"},"display":1}
→ {"cmd":"displays","action":"change","display":1,"widthDp":640,"heightDp":360,"density":"xhdpi"}
→ {"cmd":"displays","action":"remove","display":1}
```

The app hears of each one as from a device's display manager: `DisplayListener.onDisplayAdded`,
`onDisplayChanged` and `onDisplayRemoved`. An `external` display (the default type; 960×540dp at
mdpi unless given) and a `virtual` one are presentation displays — `getDisplays(
DISPLAY_CATEGORY_PRESENTATION)` finds them, and an `android.app.Presentation`
shown on one draws there; a `rear` display is a built-in one flagged as the rear screen. Each
display draws and takes input on its own:

- **Pictures.** `screenshot` takes `display`, or `"all"`. Robolectric composes every window into
  one picture whatever its display, so a presentation would cover the phone; `:simulator-host`
  replaces its `UiAutomation` shadow (`SimulatorShadowUiAutomation`) so the default display's
  picture — the one its window paints — holds only that display's windows, and `Displays` draws
  the others.
- **Windows.** With a screen, each secondary display gets a Swing window of its own, titled with
  its name and display id, beside the phone's. It takes the mouse and keyboard; closing it
  unplugs the display.
- **Input.** `tap`, `longPress`, `swipe`, `key`, `back`, `text`, `hierarchy`, `find` and `finish`
  take `display`, and act on that display's windows alone: a touch goes to the top-most window
  under it there, a key to that display's focused window. Without `display`, the default display.
- **Activities.** An activity started with `ActivityOptions.setLaunchDisplayId` — by the app, or
  by `startActivity` / `launch` with `display` — goes on that display, and one that an activity
  there starts without naming a display stays on it, as a device launches on the caller's display.
  It goes above that display's own top activity and leaves the others resumed, as a device keeps a
  task stack per display. It gets that display's configuration (size, density, orientation, window
  bounds): Now in Android started on a 1280×720dp display lays itself out with a navigation rail
  and list-detail panes while the phone stays on its bottom bar. `activities` and `displays` say
  which display each is on. When a display changes size, its activities get
  `onConfigurationChanged` if their manifest `configChanges` covers the change and are otherwise
  re-created there from their saved state; when it is removed, they finish. A `displays change`
  keeps whatever it leaves out (name, type, width, height, density).

A presentation window sits above the activities on its display, as on a device: an activity the
app launches onto a display it is presenting on stays under the presentation until the app
dismisses it. `Presentation` itself dismisses on a display size change, as the framework does.

A **selector** is any of `text` / `desc` (exact), `textContains` / `descContains` (case-insensitive),
`resourceId` (whole, or the part after `:id/` — a Compose `testTag` once the app sets
`testTagsAsResourceId`), `cls` (class-name suffix) and `clickable`; given inline or as
`"selector":{…}`.

An **intent** is `{"action","data","type","package","component","categories","flags","extras"}`.
`component` takes `pkg/cls`, `pkg/.Cls`, `.Cls` or a class name; `flags` an int or names
(`"NEW_TASK"`, `"CLEAR_TOP"`); an extra's JSON type picks its Java type, or
`{"type":"long","value":1}` names it (`string int long float double boolean uri component null
string[] int[]`).

### Network, Wi-Fi and Bluetooth

The device's radios and what it is connected through, as an app sees them and as its traffic meets
them. `launch --network wifi|cellular|ethernet|vpn|captive|bluetooth|wear|offline` (with `,airplane`, or
`airplane` alone) starts in a mode; `network` changes it at run time.

**Networks.** `ConnectivityManager` answers from the simulator's networks, each with consistent
transports, capabilities, link properties (`wlan0`, `rmnet_data0`, `eth0`, `tun0`) and legacy
`NetworkInfo`:

| Mode | Default network | Notes |
| --- | --- | --- |
| `wifi` | Wi-Fi: `INTERNET`, `VALIDATED`, `NOT_METERED`; its `WifiInfo` as transport info | the default |
| `cellular` | cellular, metered (no `NOT_METERED`); `TelephonyManager` data network type `LTE` (`NR`, `HSPAP`, `EDGE` for `cellular` `5g` / `3g` / `2g`), data state connected | needs `data` (mobile data) on and airplane mode off |
| `ethernet` | Ethernet, unmetered | stays in airplane mode |
| `vpn` | a VPN (`TRANSPORT_VPN` and Wi-Fi, no `NOT_VPN`) over a Wi-Fi network | a `NOT_VPN` request (the default `NetworkRequest`) sees the Wi-Fi network |
| `captive` | Wi-Fi behind a captive portal: `CAPTIVE_PORTAL`, never `VALIDATED`; no internet | |
| `bluetooth` | a watch's Bluetooth link to its phone, which proxies its traffic: `TRANSPORT_BLUETOOTH`, unmetered, about 700 / 300 kbps, `bt-pan` | the link alone, with no other radio. Up only while a phone is connected over the Data Layer, and `VALIDATED` with internet only while the phone's own network has it: a phone offline, captive or in airplane mode leaves the watch connected with nothing reachable, and the phone leaving takes the network away (`onLost`). Off the home network: its names do not resolve ([below](#home-network-names)). Gone in airplane mode |
| `wear` | what Wear OS would choose: Bluetooth through the phone, else Wi-Fi, else LTE ([below](#a-watchs-networks)) | a paired watch's default |
| `offline` | none: `getActiveNetwork()` and `getActiveNetworkInfo()` are null | |

`metered` overrides metering (a metered hotspot, an unmetered plan); `downKbps` / `upKbps` override
the bandwidth estimates. A change reaches each callback as a device delivers it: a
default-network callback follows the default network, a `registerNetworkCallback` sees each network
its request is satisfied by (`canBeSatisfiedBy`) — so WorkManager's `UNMETERED` constraint, a
`NOT_METERED` request, waits on cellular and runs on Wi-Fi — and a `requestNetwork` gets the best
match. A network that appears is `onAvailable`, `onCapabilitiesChanged`, `onLinkPropertiesChanged`
and `onBlockedStatusChanged`; one that changes is `onCapabilitiesChanged`; one that goes is
`onLost`. A callback registered later hears the current state on the next cycle.
`CONNECTIVITY_ACTION` is sent when the default network changes, and `isActiveNetworkMetered`,
`getNetworkCapabilities` and `NetworkInfo` agree with the callbacks. `dataSaver` sets
`getRestrictBackgroundStatus` and sends `ACTION_RESTRICT_BACKGROUND_CHANGED`.

**A paired watch** is on `wear` ([below](#a-watchs-networks)): `--network` names the phone's
network, and `airplane` is both devices'. A phone started `offline` or `captive` starts the watch
out of reach of Wi-Fi too, so both are cut off. Each device tells the other over the Data Layer when
its network gains or loses the internet (the hub's frames, not seen by apps); the agent playing the
phone (`--data-layer agent`) says so with `connect`'s `internet` (default true) and
`{"cmd":"dataLayer","action":"network","internet":false}`.

**Radios.** `wifi`, `data` and `airplane` are the device's switches, and `airplane_mode_on`,
`wifi_on`, `mobile_data` and `bluetooth_on` in `Settings.Global` follow them (a `settings put` of
any of them does the same). Airplane mode takes cellular away and turns Wi-Fi and Bluetooth off,
sends `AIRPLANE_MODE` and puts `TelephonyManager`'s service state at `STATE_POWER_OFF`; Wi-Fi or
Bluetooth can be turned back on while it lasts, and turning it off restores what was on before.

**Real traffic.** The app's own connections meet the simulated network. With no network, or one
without internet (`captive`), a connection to a host name fails with `UnknownHostException: Unable
to resolve host "…": No address associated with hostname`, one to an address with `ConnectException:
… ENETUNREACH (Network is unreachable)`, and connections already open are cut (`Software caused
connection abort`), so a pooled keep-alive connection does not carry a request through an outage.
The machine itself (loopback) stays reachable, except through a proxy the host JVM is configured
with. Online, `latencyMs` delays each connect and each response, `kbps` caps each socket's
throughput both ways (and the bandwidth estimates with it), and `block` refuses hosts (`api.x.com`,
`*.ads.net`) as if they did not resolve. Three `java.net` seams do this (`NetworkGate`): a
`ProxySelector` that answers `DIRECT` for an unreachable host, so a host JVM behind an HTTP proxy
still fails on the name; the JVM's `InetAddress` resolver, wrapped; and a `SocketImplFactory` around
the platform's sockets. Clients on `java.net.Socket` — OkHttp, `HttpURLConnection`, Ktor's OkHttp
and Android engines — are covered; NIO channels (Ktor CIO, `java.net.http.HttpClient`) and SOCKS
proxies see only the resolver. Server sockets the app opens (an `SSLServerSocket` included) go
through the gate's own factory too, so they can accept once the client factory is set, but the
connections they accept are not shaped: the client end is. The reply's `traffic` counts what was
`refused` and `cut`.

#### A watch's networks

In `wear` mode the watch has three radios and picks between them as Wear OS does. Android's guide
([network access on Wear OS](https://developer.android.com/training/wearables/data/network-access))
gives the order; the details are those of the connectivity service in the published Wear SDK
sources (Android 10), and later releases may differ:

| | Comes up | Preferred over |
| --- | --- | --- |
| Bluetooth, through the phone | while the phone is connected and has internet itself | Wi-Fi and LTE |
| Wi-Fi | when Bluetooth has no network, or an app's `requestNetwork` asks for `TRANSPORT_WIFI` | LTE |
| LTE (`mobile: auto`) | when neither has a network, or an app's `requestNetwork` asks for `TRANSPORT_CELLULAR` | |

So a watch started without its phone is on Wi-Fi, moves to Bluetooth when the phone joins, and
back when the phone leaves, goes offline or turns its Bluetooth off. A radio an app asked for goes
off again when the app unregisters its callback, at once: a watch keeps it about 30 seconds more.
Unlike a watch, a bandwidth asked for in a request turns no radio on.

The options are `network`'s, at run time or in a state file:

- `bluetooth`, `wifi`: each radio's switch.
- `mobile`: `none` (the default, a watch without LTE), `off`, `auto` or `on` (always up, as the
  watch's Mobile setting). `launch --network wifi,lte` starts the paired watch with `auto`. Mobile
  `data` off, or airplane mode, takes it away.
- `wifi disconnect`: no Wi-Fi network in reach, so LTE takes over if there is one.
  `launch --network wear,no-wifi` starts a watch that way.
- `wifiWhenCharging`: a watch on a charger turns Wi-Fi on and prefers it to Bluetooth. Wear OS does
  this by default. Here it is off, because a simulated device starts on a charger.

```yaml
devices:
  watch:
    network: { mobile: auto, bluetooth: false }   # an LTE watch, out and about
```

A watch launched alone is on plain `wifi`; `launch --network wear` gives it these rules.

#### Home network names

A name only the home network answers resolves only on it, as on a device: `homeassistant.local`
(mDNS), a router's `nas.lan`, a `*.home.arpa` or `*.internal` name, and any name the `network`
command's `lanHosts` names. On Wi-Fi (a captive portal's too), Ethernet or a VPN over Wi-Fi the
device is on the home network (`lan` in the reply); on `cellular`, and on a watch's `bluetooth`
(its phone proxies the traffic but not the phone's DNS), it is not, and such a name fails with
`UnknownHostException: Unable to resolve host "…": No address associated with hostname`, before any
socket opens. Its address still connects: only the name is lost, as a Wear OS app talking to
`http://homeassistant.local:8123` over Bluetooth finds (an app can ask the phone to resolve it over
the Data Layer, and connect to the address it answers). Leaving the home network cuts connections
open to such a name.

`lanHosts` maps a name (or `*.suffix`) to the address the home network's DNS answers, so a test
can serve one from this machine; `null` leaves the name to the host's own resolver. The home
network's DNS server is its router (`192.168.1.1` on Wi-Fi, `192.168.0.1` on Ethernet) in the link
properties, and `8.8.8.8` elsewhere. Set it for both devices of a pair, the watch off the home
network:

```yaml
network: { lanHosts: { homeassistant.local: 10.0.2.2 } }   # Home Assistant on this machine's 8123
devices:
  watch:
    network: { mode: bluetooth }
```

#### Network security config

The app's [network security config](https://developer.android.com/privacy-and-security/security-config)
is read at start as Android reads it: the manifest's `android:networkSecurityConfig` XML, its
`<base-config>`, nested `<domain-config>`s (a domain named exactly wins, then the longest
`includeSubdomains` match, then the base; unset attributes inherit from the enclosing config, then
the platform's defaults), `<trust-anchors>`, `<pin-set>` and, for a debuggable app,
`<debug-overrides>`. Without one, Android's defaults apply: cleartext is permitted below targetSdk 28
unless `android:usesCleartextTraffic` says otherwise (which Android ignores once there is a config).

**Cleartext.** `NetworkSecurityPolicy.isCleartextTrafficPermitted()` and
`isCleartextTrafficPermitted(host)` answer from it (Robolectric's always said yes), and a plain
`http://` request the config does not permit fails as on a device:

| Client | Fails with |
| --- | --- |
| OkHttp (Retrofit, Coil, Ktor's OkHttp engine) | `java.net.UnknownServiceException: CLEARTEXT communication to <host> not permitted by network security policy` |
| `HttpURLConnection` (Volley, Glide, Ktor's Android engine) | `java.io.IOException: Cleartext HTTP traffic to <host> not permitted` |

So an app that reaches its local backend at `http://10.0.2.2:8080` fails here as it would on a phone,
until its config permits `10.0.2.2`. The decision is the URL's host as the app wrote it (the name it
connected by, or a proxied request's absolute URL; never a `Host` header the app set), before
`10.0.2.2` is rewritten to the loopback. Only
the app's own requests are refused, those with a class from the APK on the stack: the simulator's
own fetches (map tiles, fonts, `DownloadManager`) are not. The JVM's clients never ask the policy,
so the check is in the `NetworkGate` seams: the `ProxySelector` refuses an `http://` URI before
`HttpURLConnection` connects, and the socket refuses a cleartext HTTP/1.x request (or HTTP/2's
cleartext preface) on any other client once its request line is complete, before anything after
it is sent, however it is split across writes. TLS, a proxy's `CONNECT` and other protocols
on a raw socket (a line that does not end in an HTTP version, like Redis's `GET /key`) are never
refused, as on Android. Unlike a device, an OkHttp request has already
connected when it is refused, so a server that is down fails the connect first. A WebView's page
loads, NIO clients (Ktor CIO, `java.net.http.HttpClient`) and replayed routes are not checked.

**Trust anchors and pins** are enforced on the app's TLS handshakes. The platform's default trust
manager (`TrustManagerFactory.getInstance(getDefaultAlgorithm()).init(null)`, the default
`SSLContext` and `HttpsURLConnection`'s factory, and so OkHttp, Ktor and Coil unless the app brings
its own) checks a server's chain against the anchors of the configuration its host gets, plus the
`<debug-overrides>` of a debuggable app:

| Anchor | Trusts |
| --- | --- |
| `system` | the host JVM's roots, with any `--proxy-ca` [below](#your-own-proxy-mockserver) |
| `user` | the device's user-installed CAs: none unless `--user-ca <pem>` (repeatable) installs some at launch, or `networkSecurity`'s `userCertificates` does later |
| `@raw/…` | the PEM or DER certificates in that resource, one or several |

So an app that trusts its staging server's self-signed CA through `@raw/staging_ca` connects here
as on a phone, and one whose config lacks the anchor fails as a phone does, with
`javax.net.ssl.SSLHandshakeException: … java.security.cert.CertPathValidatorException: Trust anchor
for certification path not found.` A `<pin-set>` then wants one of its SPKI SHA-256 digests in the
chain (or in the anchor that issued it), unless that anchor has `overridePins="true"` or the set's
`expiration` has passed; otherwise the handshake fails with `Pin verification failed`. As on a
device, an intercepting proxy is trusted only where the config trusts its CA (`--proxy-ca` is a
`system` root, not a `user` one) and pins fail behind one. A trust manager the app builds from its
own `KeyStore` bypasses the config, as on Android; only the app's handshakes are checked, the
simulator's own use the JVM's roots.

A library that asks the policy itself refuses on its own, as on a device: OkHttp 5's Android
build (`okhttp-android`, or OkHttp 5 in an Android app) picks its Android platform whatever the
JVM, and its `UnknownServiceException` comes from that answer. The seams catch the rest: OkHttp 4
and below, and OkHttp 5's JVM build, run on their JVM platform here and never ask.

`networkSecurity` shows the config (`source`: the XML resource, `android:usesCleartextTraffic`, or
`default (targetSdk N)`; each configuration's `trustAnchors`, and the subjects of the `certificates`
its resources hold), with `host` which configuration each host gets, `enforcement`: what the seams
refused, the last few with their host and client (a library's own refusals are not counted), and
`trust`: the user CAs and the handshakes refused, with their host and why (`untrusted` or `pins`).
`network`'s `traffic.cleartextRefused` counts the cleartext refusals too. `enforce: false` turns
the config's refusals off for the rest of the run, cleartext and TLS alike (the app's handshakes
then get the JVM's roots); `NetworkSecurityPolicy` still answers from the config.
`userCertificates` takes PEM or DER files and replaces the user CAs (`[]` removes them), as
installing a CA in the device's settings does. `--user-ca` installs them before the app starts,
so its first requests already see them.

```json
{"id":1,"cmd":"networkSecurity","host":["10.0.2.2","api.example.com"]}
{"id":2,"cmd":"networkSecurity","userCertificates":["charles-ca.pem"]}
```

#### Inspecting traffic

The network inspector shows what the app's OkHttp 5 sent and received, as Android Studio's does:
every request after the app's own interceptors and OkHttp's bridge (with the `Host`,
`Accept-Encoding` and `User-Agent` headers sent), its response, and both bodies, gzip decoded. A
redirect, retry or reused-connection failure is an exchange of its own, as it was on the wire.
It records once asked: `--inspect-network` from launch, `http` with `"record":true`, or the
window's Tools → Network Inspector. Agents get each exchange as an `http` event when it ends
(`id`, `state`, `method`, `url`, `code`, `protocol`, `bytes`, `ms`, `error`), list them with `http`,
read one in full with `"exchange":<id>`, and write a HAR 1.2 file with `"har":"<path>"`, which
Chrome DevTools (Network → Import HAR) and HAR viewers open. The last 1000 exchanges are kept, and
the first MiB of each body.

```
→ {"id":7,"cmd":"http","record":true}
← {"event":"http","id":1,"state":"complete","method":"GET","url":"https://api.example.com/items","code":200,"protocol":"h2","bytes":5120,"ms":84,"error":null}
→ {"id":8,"cmd":"http","exchange":1}
→ {"id":9,"cmd":"http","har":"build/network.har"}
```

`Authorization`, `Proxy-Authorization`, `Cookie` and `Set-Cookie` values leave the simulator as
`<redacted>` (in events, replies and HAR files) unless the command says `"redact":false`; the
window, on this machine, shows them.

How it hooks in. OkHttp 5's `RealCall.getResponseWithInterceptorChain` reads the client's network
interceptors once per call; the sandbox's class loader rewrites that one read (the APK is not
converted again) to ask the inspector, which hands back that list with its interceptor after the
app's own while recording, and always with one that only reports a
[refused simulated sign-in](#refused-sign-in). The client the app sees is never
changed: its `networkInterceptors()` and `newBuilder()` keep the app's list. The interceptor keeps
to a network interceptor's contract (one `proceed`, the request untouched) and copies a response
body as the app reads it, never ahead, so a stream (server-sent events, a long poll) flows as it
did. A request body is copied only when it can be written twice (not `isOneShot()` or
`isDuplex()`) and its length is known. An inspector failure is recorded (`inspectorError`) and
the call goes on uninspected. WebSockets are not inspected: OkHttp skips network interceptors for
them.

Only OkHttp 5 is hooked. The version comes from the APK's `okhttp3.OkHttp.VERSION`; OkHttp 4 and
below, a release build whose R8 renamed or inlined OkHttp, and a `RealCall` that is not the shape
OkHttp 5 has are left byte for byte, and `http` says why (`hook`: `hooked 5.4.0`, or `skipped:
OkHttp 4.12.0 (the inspector needs 5)`). `--no-inspect-network` turns the rewrite off. Traffic
that is not OkHttp's (`HttpURLConnection`, Ktor CIO, Cronet, a WebView) is not seen. `samples/network`
is an app to try it on; [`samples/debug-tools`](../samples/debug-tools) adds Chucker and
`HttpLoggingInterceptor` in front of it, both of which the inspector runs after.

#### Network replay and fault injection

The same OkHttp 5 hook can answer matching requests from a HAR 1.2 recording or from per-route
rules without opening a socket, so CI runs stay hermetic and work even with `--network offline`:

- **Replay from launch**: `--network-replay <file.har>` (and `--network-replay-miss fail|pass|error`,
  default `fail`). A HAR written by `http {"har": "..."}` loads back unchanged, keeping redacted
  credential headers (`<redacted>`) redacted. Requests match by method, URL (query-order
  insensitive, with optional `ignoreQueryParams`), and request body when multiple entries share a
  URL (or always when `matchBody: true`). Unmatched requests fail and emit an `error` event
  (`fail`), emit `error` and hit the real network (`error`), or pass through quietly (`pass`).
- **Mid-flow control (`http` or `network`)**: set or clear `replay`, `replayMiss`,
  `ignoreQueryParams`, `matchBody`, `routes`, `addRoute`, `clearRoutes`, or `resetReplay` at any
  point during a session or scenario.
- **Per-route rules in `--state` fixtures** (applied before `Application.onCreate()`):

```yaml
network:
  routes:
    - match: { method: GET, url: "https://api.example.com/v1/feed*" }
      respond: { status: 503, delayMs: 2000 }
    - match: { url: "*/v1/profile" }
      respond: { status: 200, bodyFile: fixtures/profile-missing-fields.json }
    - match: { host: "*.analytics.example" }
      fail: connectionReset
```

Per-route rules run before HAR replay in list order (first match wins). `fail` accepts
`connectionReset`, `timeout`, `dnsError`, `eof`, `tlsError`, or an object `{kind, message?,
delayMs?}`. `match` supports `method`, `url`, `host`, `path`, `bodyContains`, `headers`, and
`times`. Only OkHttp 5 HTTP calls are intercepted; `HttpURLConnection`, Ktor CIO, Cronet, gRPC and
WebSockets are not covered by this hook.

#### Your own proxy (MockServer)

`--http-proxy host:port` sends every HTTP and HTTPS request the app makes to a proxy of yours, and
`--proxy-ca <pem>` (repeatable) adds the certificate authority that proxy signs its HTTPS answers
with to the roots the app trusts. Point them at a [MockServer](https://www.mock-server.com) and
program it over its own REST API: the app's whole backend is then made up, for any HTTP client
(OkHttp, `HttpURLConnection`, Ktor's engines), not only the OkHttp 5 the routes above hook.

```sh
java -jar mockserver-netty-no-dependencies-5.15.0.jar -serverPort 1080 &
unzip -p mockserver-netty-no-dependencies-5.15.0.jar \
  org/mockserver/socket/CertificateAuthorityCertificate.pem > mockserver-ca.pem
curl -X PUT localhost:1080/mockserver/expectation -d '{
  "httpRequest": {"path": "/xrpc/app.bsky.feed.getFeed"},
  "httpResponse": {"body": {"type": "JSON", "json": {"feed": []}}}}'
android-simulator app.apk --network wifi \
  --http-proxy 127.0.0.1:1080 --proxy-ca mockserver-ca.pem
```

They are the JVM's own `http(s).proxyHost` and `javax.net.ssl.trustStore` (the JVM's roots plus
yours), set before the app's code runs. Requests to the app's own loopback stay direct; the
simulated network still applies, so in airplane mode the proxy is unreachable too. A client that
pins certificates, or brings its own trust manager, refuses the proxy's certificates as it would on a
device. The network inspector still records what the app sent and what came back. A sandboxed
`--desktop` app reaches the network only through the shell's proxy, so `--http-proxy` there needs
`--sandbox-network host` or `--no-sandbox`. On the service, an app's `httpProxy` and `proxyCaPem`
do the same ([SIMULATOR_SERVICE.md](SIMULATOR_SERVICE.md)).
[`samples/mocked-backend`](../samples/mocked-backend) records an app against one as an `.rcrec`,
with a live card a Compose composition serves.

#### Canned answers for an engine's own services (`--fake-services`)

`--fake-services unity` answers the services a game engine calls by itself, rather than letting
them reach the real ones: Unity's analytics (`cdp.cloud.unity3d.com`) and remote settings
(`config.uca.cloud.unity3d.com`), which every Unity player with analytics on calls at start, each
get `200` and `{}` (no remote settings, the events accepted). A Unity game runs as it does against
the real answers, and sends Unity nothing.

```sh
android-simulator game.apk --fake-services unity
```

The answers come from a proxy in the simulator's JVM that both kinds of client use: Java's, through
`http(s).proxyHost`, as `--http-proxy` sets them, and native code's, through `https_proxy` and the
rest in the process's environment, which the [bionic route](design/SIMULATOR_BIONIC.md) sets
before the APK's libraries load. Unity's `UnityWebRequest` is libcurl inside `libunity.so`, which
no Java hook sees. The proxy answers HTTPS with a certificate for those hosts from a CA minted for
the run with the JDK's `keytool` (about two seconds at start), trusted as a `--proxy-ca` is.
Everything else goes on as it would have: through `--http-proxy` or the sandbox's proxy when one is
set, else the proxy the environment's `https_proxy` names, else straight out. Each distinct request
answered is logged once (`android-simulator: fake-services: POST https://cdp.cloud.unity3d.com/v1/events -> 200`).
Offline, the proxy refuses as the services would be unreachable.

#### Chrome NetLog

`http` with `"netlog":"<path>"`, or the Network Inspector's Save NetLog, writes what the inspector
recorded as a Chrome NetLog: the JSON `chrome://net-export` writes, which the netlog viewer
(netlog-viewer.appspot.com) opens. Each HTTP exchange is a `URL_REQUEST` source (`REQUEST_ALIVE`,
`URL_REQUEST_START_JOB` with the URL and method, the request and response headers, the bytes
read, and `FAILED` with Chrome's net error for a failure: `ERR_EMPTY_RESPONSE`,
`ERR_CONNECTION_RESET`, `ERR_TIMED_OUT`, …). Each socket the app opened while recording is a
`SOCKET` source (`TCP_CONNECT` with the host and address, and the local address it got, each burst
of bytes sent and received, and the close), from the same socket seam as the [Wireshark
capture](#wireshark-capture). Requests and sockets are not linked to each other: OkHttp does not
say which pooled connection carried a request. Times are the host's monotonic clock, as NetLog
keeps them, with `timeTickOffset` the wall-clock time they count from. Credential headers are
redacted unless `"redact":false`, as net-export's "Strip private information" does. Sockets are
recorded while the inspector records (`--inspect-network`, `"record":true` or the window), the
last 50,000 events kept.

#### Wireshark capture

`--pcap <file>` writes a pcapng capture of the app's TCP connections from launch; `pcap` with a
`path` starts one at any time and `"stop":true` ends it, as does the Network Inspector's Wireshark
capture button. Open the file in Wireshark: plain HTTP/1.1 and WebSockets are
dissected in full, and HTTPS shows its TLS handshake (server name, ALPN, certificates) with the
application data encrypted. The [network inspector](#inspecting-traffic) is the view of what
HTTPS carried. Host names the app connected by are in the file's name-resolution records, so
Wireshark shows them in place of addresses.

```
→ {"id":3,"cmd":"pcap","path":"build/app.pcapng"}
→ {"id":9,"cmd":"pcap","stop":true,"summary":true}
← {"id":9,"ok":true,"result":{"capturing":false,"path":"…/build/app.pcapng","connections":2,"packets":19,"bytes":922,"dropped":0,"tshark":true,"summary":"…"}}
```

Nothing is installed for it: the file is written by the simulator itself. When Wireshark's
`tshark` is on the `PATH` (or named by `-Dcomposeai.simulator.tshark=<path>`), `"summary":true`
adds its TCP conversations and HTTP request and response counts to the reply; without it,
`summary` says so and the file is the same.

For a live view, capture to a named pipe that Wireshark reads:

```sh
mkfifo /tmp/app.pcapng
wireshark -k -i /tmp/app.pcapng &
android-simulator app.apk --pcap /tmp/app.pcapng
```

The capture is taken at the [socket seam](#network-wi-fi-and-bluetooth) every client on
`java.net.Socket` goes through, OkHttp's included, so it sees what those see, not NIO channels
(Ktor CIO, `java.net.http.HttpClient`). The payload bytes are exact; the TCP around them is
reconstructed: a handshake when the connection opens (or when the capture starts, for one already
open), the bytes in the order the app wrote and read them, each burst ACKed, and a FIN when the
app closes it (an RST when the simulated network cuts it). A read is stamped when the app read it,
not when it arrived. Sequence numbers, windows and segment sizes (16 KiB at most) are synthetic,
and a socket bound to the wildcard address is shown as the emulator's device address
(`10.0.2.15`, `fec0::15`). Through a proxy (the host JVM's, or a sandbox's) the connections are to
the proxy, each HTTPS one starting with its `CONNECT`. The file is written on a thread of its own
through a bounded queue, so a socket never waits on the disk or on Wireshark; what the queue could
not take is counted as `dropped`.

#### Heap dumps and LeakCanary

`Debug.dumpHprofData(path)` writes a heap dump, as ART's does: the simulator JVM's own (HotSpot's
`dumpHeap`, live objects only), which is the same HPROF format. So
[LeakCanary](https://square.github.io/leakcanary/) runs as on a phone: it watches destroyed
activities, fragments and view models, dumps the heap when it finds some retained (or when its
notification is tapped), and Shark reports each leak's path from its GC root. The dump holds the
whole JVM, so the framework's and Robolectric's objects sit beside the app's, but a path through the
app's classes is the one a device has. Analysis takes seconds: about 15 s for
[`samples/debug-tools`](../samples/debug-tools)' one leaked activity.

The app does not see the simulator's JUnit. LeakCanary, like other libraries, reads a findable
`org.junit.Test` as "running in a unit test" and turns itself off. A lookup from the APK's own code
(`Class.forName`, or a class it links) finds `org.junit.*` and `junit.*` only when the APK bundles
JUnit or the run is an [instrumentation run](#instrumentation-tests).

#### Debug tools without them in the APK

What an app's debug build adds for its developers, the simulator does for any APK, debug or release,
without rebuilding it: find leaked activities (LeakCanary), run StrictMode, and log OkHttp's traffic
(`HttpLoggingInterceptor`). Each writes to logcat, so it reaches whoever can read the app's log,
the hosted service's operator included; each also has a command for an agent.

```sh
android-simulator app.apk --detect-leaks --strict-mode --log-network headers
```

**Leaks** (`--detect-leaks`, the `leaks` command). The simulator watches every activity the app
destroys (a weak reference each, always). One still reachable five seconds later, after a garbage
collection, is *retained*, as LeakCanary's `ObjectWatcher` decides. Analysing it dumps the simulator
JVM's heap (as above) and runs [Shark](https://square.github.io/leakcanary/shark/), LeakCanary's
analyzer, with LeakCanary's Android reference matchers and object inspectors, for each retained
object's shortest strong path from a GC root: its leak trace, in LeakCanary's format. Shark comes
from the distribution's `lib-leaks/`, loaded in a class loader of its own, so an APK that bundles
LeakCanary (and its own Shark) changes nothing, and both find the same leak.

- `--detect-leaks` checks each watched activity when it is due and, two seconds after the last one
  retained, analyses: `LeakDetector` in logcat (`1 APPLICATION LEAK, 0 LIBRARY LEAKS`, then each
  leak's trace) and a `leaks` event with the result.
- Without it, nothing is collected or dumped until asked. `{"cmd":"leaks"}` collects garbage and
  lists what is `retained`, what is `pending` (destroyed less than five seconds ago) and the leaks
  found so far, by signature. `{"cmd":"leaks","op":"analyze","wait":true}` waits for the pending
  ones, dumps and analyses, and answers with `applicationLeaks` and `libraryLeaks` (each
  `signature`, `shortDescription`, `className`, `leakingReason`, `retainedBytes`, `count`,
  `trace`), `dumpMillis` and `analysisMillis`; without `wait` it answers at once and the result
  comes as a `leaks` event. `"hprof":"<path>"` keeps the dump there (otherwise it is deleted).
  `op: clear` forgets everything watched and found.
- An analysis takes seconds while the app runs on: [`samples/debug-tools`](../samples/debug-tools)'
  release build, with no LeakCanary in it, dumps in about 0.3 s and Shark takes about 8 s. Each
  retained object is analysed once.
- The trace starts at a thread of the simulator's and runs through the sandbox's class loader to
  the leaking class (`ClassLoader.classes`, then `static LeakyActivity.leaked`): on a device the
  same static field is reached from a system class. The part through the app's classes is the
  same.
- Only activities are watched. Fragments, view models and services are not yet.

**StrictMode** (`--strict-mode`, the `strictMode` command). The app's main thread runs under
`ThreadPolicy.detectAll()`, and its VM under the checks a JVM can see the app make (leaked
closeables, SQLite objects and registrations, file URIs, content URIs without permission, incorrect
context use, unsafe intent launches), all with `penaltyLog`, set before its content providers and
`Application.onCreate()`, as a debug build that turns StrictMode on does. Violations are in logcat
under `StrictMode`, as `strictMode` events (the first of each kind and stack) and in
`{"cmd":"strictMode"}`: each `type` (`DiskReadViolation`, `CustomViolation`, …), `message`,
`thread`, `count` and `stack` from the app's caller down. The simulator's own work on the main thread
runs under no policy, and a violation whose nearest caller outside the platform is the simulator's
is left out. `{"cmd":"strictMode","op":"enable"}` turns it on in a session launched without the
flag, from then on; `op: clear` empties the list. An app that sets its own policies replaces these,
as on a device: its violations are still in logcat, but not in the list. Disk reads and writes are
the ones the framework itself reports (`SharedPreferences`, `Context.getCacheDir`'s first
`mkdir`, …) and those that pass through Android's `libcore` (`android.system.Os`): the JVM's own
file and socket calls do not go through its `BlockGuard`, so most main-thread I/O, network included,
goes unreported.

**Network logcat** (`--log-network <basic|headers|body>`, or `http` with `"logcat":"<level>"`). The
network inspector's exchanges are written to logcat under `NetworkInspector`, line for line as
OkHttp's `HttpLoggingInterceptor` writes them at that level, once each exchange ends: `--> POST
https://… h2`, its headers and body, `--> END POST (22-byte body)`, then `<-- 200 OK https://…
(84ms)`, headers, body and `<-- END HTTP`. They are the inspector's view, after the app's own
interceptors and OkHttp's bridge (with `Host`, `Accept-Encoding` and `User-Agent`), with gzip bodies
decoded. `Authorization`, `Proxy-Authorization`, `Cookie` and `Set-Cookie` values are always written
as `██`. It turns recording on, and needs the inspector's hook: only OkHttp 5, and not with
`--no-inspect-network`. `"logcat":"none"` stops it.

`.github/scripts/simulator_smoke.py --check debug-tools` runs samples/debug-tools' release build
with `--log-network basic`, and checks its GET in logcat and its leak in `leaks`.

#### Inspecting layout

The window's Tools → Layout Inspector shows what `hierarchy` sees (views, and Compose semantics
through their accessibility nodes) as a tree, the selected node's class, id, text, description,
state, bounds and flags beside it, and its bounds outlined on the device window. The outline is on
the window's glass pane, like the agent's marks, so screenshots never contain it. Refresh takes a
new snapshot on the app's main thread, and Live takes one a second. Pick finds a node by pointing at it, as
Studio's and Chrome's inspectors do: hovering over the device window outlines the node under the
pointer and names it in the status line, and a click selects it in the tree; while picking, the
window's clicks go to the inspector, not the app, and Escape cancels. `nodeAt` is the same pick for
an agent. Studio's own Layout Inspector
needs a device's app-inspection agent and does not attach (see [debugging](#as-a-device-adb-and-android-studio)).

compose-preview-daemon's data products read the screen too, through `data`. Each extractor jar in
the distribution's `lib-extractors/` (or `-Dcomposeai.cli.libExtractorsDir`) registers a
`DataExtractor` (the daemon's `data-extractor-api`) for one kind, `layout/inspector` first, and
`data` finds them by `ServiceLoader`: without `kind` it lists them, and with one it runs that kind
on each Compose root on screen and returns the payload the daemon would write for a preview. The
extractors are the daemon's own code, run against the app's own Compose: they load in a class
loader over the app's, which reads only their own classes and kotlinx serialization from the jars
first, and their calls into the app are renamed as they load to the names its dex-converted classes
have (`getX_impl` for `getX-impl`). A new kind is a new jar. The web viewer's Inspect shows
`layout/inspector` as Layout: each layout node named for the composable that wrote it, with its size,
modifiers and the design tokens they resolve to. The distribution ships the extractors when the
build's `composeai.extractorsVersion` names a daemon release that has them.

A kind that accrues while the app runs is recorded instead of read: `compose/recomposition` counts
how often each composable recomposed. `data` with `record: true` starts it on each Compose root on
screen, observing the root's `Recomposer`; a read while it records returns the counts since then
(with `reset`, since the last read), each scope named for its composable, with its file, its bounds
in the root and why it recomposed (a state it read, or its caller re-running it with new
arguments); `record: false` stops it. A window that opens while it records is not counted.

**Wi-Fi.** `WifiManager` reports the radio (`WIFI_STATE_CHANGED` when it changes), the access point
(SSID `AndroidWifi` unless `wifi connect` names another; `NETWORK_STATE_CHANGED` on each
association), and the scan results `wifi scan` puts in range (`SCAN_RESULTS_AVAILABLE`); `wifi
connect` associates with one, Wi-Fi becoming the network. The app's requests:

- a `requestNetwork` with a `WifiNetworkSpecifier` (Android 10+'s peer-to-peer connect), which a
  device shows as a system dialog: a `wifiRequest` event names the SSID or pattern, and it is
  answered by `wifi request` `policy` (`accept`, the default; `reject`; `ask` to hold it) or by
  `answer`. Accepted, the callback gets `onAvailable` for a local-only Wi-Fi network (no
  `INTERNET`) while the default network stays; rejected, `onUnavailable`. Releasing the callback
  disconnects it;
- `addNetworkSuggestions`, reported as a `wifiSuggestions` event; connecting to a suggestion that
  asked for it (`setIsAppInteractionRequired`) sends the app
  `WIFI_NETWORK_SUGGESTION_POST_CONNECTION`;
- the settings screens and panels (`Settings.Panel.ACTION_INTERNET_CONNECTIVITY`, `ACTION_WIFI`,
  `WIFI_SETTINGS`, `WIFI_ADD_NETWORKS`, `BLUETOOTH_SETTINGS`, airplane mode, data usage…), reported
  as a `systemUi` event and, if started for a result, closed with `RESULT_CANCELED`.

**Bluetooth.** The device declares `android.hardware.bluetooth` and `android.hardware.bluetooth_le`
(libraries such as Kable check the feature before connecting). The adapter is on unless airplane
mode or `bluetooth disable` turned it off; each
change sends `ACTION_STATE_CHANGED` through `TURNING_ON` / `TURNING_OFF`, including the app's own
`enable()`. `ACTION_REQUEST_ENABLE`, a dialog on a device, is reported as a `bluetoothRequest` event
and answered by `bluetooth request` `policy` (`accept`, the default; `reject`; `ask`) or `answer`,
the activity result following. In range:

- `bluetooth advertise` puts a BLE peripheral on air: its name, service UUIDs (16- or 128-bit),
  service and manufacturer data and TX power become real advertising bytes, parsed by the framework
  into a `ScanRecord`, and each `BluetoothLeScanner` scan whose filters match gets it
  (`onScanResult`, `onBatchScanResults` with a report delay, a `PendingIntent` scan's intent, or the
  old `startLeScan` callback) — now, and when a scan starts later, reported as a `bleScan` event;
- `bluetooth found` answers classic discovery: `startDiscovery()` sends `DISCOVERY_STARTED`,
  `ACTION_FOUND` for each such device, and `DISCOVERY_FINISHED` after 12 seconds;
- `bluetooth bond` adds to `getBondedDevices()` (`ACTION_BOND_STATE_CHANGED`).

A connectable peripheral with a `gatt` spec (`{"services":[{"uuid","characteristics":[{"uuid",
"properties":["read","write","writeNoResponse","notify","indicate"],"value"}]}]}`) is a GATT server:
`connectGatt` connects on the next cycle, `discoverServices` finds those services (each notifying
characteristic with its `2902` descriptor), a read answers with the value, and the app's writes,
reads, MTU requests and subscriptions are `gatt` events — the agent plays the peripheral, answering
with `bluetooth notify` (`onCharacteristicChanged`) or `disconnect`. A `connectGatt` to a device not
in range fails with status 133, as a device's times out. Bytes are hex (`"0a1b"`), `{"text":…}`,
`{"base64":…}` or a number array.

**Audio devices.** `bluetooth connect` connects a classic audio device (headphones, earbuds, a car
kit) by `address`, with its `name`, `profiles` (`["a2dp", "hfp"]` by default) and `battery`. It
is bonded, gets a headphones `BluetoothClass` (unless `deviceClass` says otherwise) and the
profiles' service UUIDs (plus any `uuids`), and connects as a device reports it: `ACL_CONNECTED`,
then each profile's `CONNECTION_STATE_CHANGED` (connecting, connected) and the adapter's. The A2DP
and HEADSET proxies `getProfileProxy` hands out list it in `getConnectedDevices()`,
`getProfileConnectionState` follows, and `AudioManager` has a `TYPE_BLUETOOTH_A2DP` (and
`TYPE_BLUETOOTH_SCO`) output device, its `AudioDeviceCallback`s told. `bluetooth battery`
(`address`, `level`) changes the level, with `BATTERY_LEVEL_CHANGED`. `bluetooth disconnect`, `remove`
and turning the radio off disconnect it: `AUDIO_BECOMING_NOISY` first (media apps pause on it),
then each profile's state, the adapter's and `ACL_DISCONNECTED`. Each is a `bluetooth` event
(`connected` / `disconnected`, with the profiles). An app that closes its profile proxies and asks
again (`closeProfileProxy`, then `getProfileProxy`) gets them back, as on a device.

**RFCOMM.** A connected device (`bluetooth connect`; `profiles: []` for one without audio, a
serial-port device) accepts RFCOMM sockets to the services it offers: its `rfcomm` UUIDs, or its
service `uuids`. `createRfcommSocketToServiceRecord` (and the insecure one) makes a new socket each
time; `connect()` succeeds to an offered service and otherwise fails as a device's does (`read
failed, socket might closed or timeout`), decided when the app connects, not when it creates the
socket. Only a connected socket is the test's: one created and never connected receives nothing.
The test plays the device: what the app writes is an
`rfcomm` event (`op: write`, hex `value`, the `socket` id), as it arrives; `bluetooth rfcomm`
(`address`, `value`, `socket`? — default the newest open one) writes what the app reads, and
`bluetooth rfcommClose` closes the channel from the device's side. `open`, `refused` and `close`
are `rfcomm` events too. `close` means the app closed its socket, or the device closed it: by
`rfcommClose`, `disconnect`, `remove` or the radio going off. Each of those ends both directions:
the app's reads return -1 and its writes fail.

```
→ {"cmd":"bluetooth","op":"connect","address":"A4:C1:38:00:5A:02","name":"Pool Phones","uuids":["fef0"]}
← {"event":"rfcomm","op":"open","address":"A4:C1:38:00:5A:02","uuid":"0000fef0-…","socket":1}
← {"event":"rfcomm","op":"write","socket":1,"value":"a55a3000010000002c00…"}
→ {"cmd":"bluetooth","op":"rfcomm","address":"A4:C1:38:00:5A:02","socket":1,"value":"a55a2c00010100002800…"}
← {"event":"rfcomm","op":"close","socket":1,…}
```

### Databases and DataStore

`db` is Android Studio's Database Inspector over the control channel (and MCP's
`simulator_command`): what the app has stored in SQLite, read and changed while it runs.

```
{"cmd":"db"}                                                     # every database, its tables and columns
{"cmd":"db","name":"app.db","sql":"SELECT * FROM item WHERE price > ?","args":[2],"limit":50}
{"cmd":"db","name":"app.db","sql":"UPDATE item SET price = 3 WHERE id = 1","write":true}
{"cmd":"datastore"}                                              # Preferences DataStore files as JSON
adb shell run-as com.example sqlite3 databases/app.db "SELECT count(*) FROM item"
```

The list holds the files in the app's `databases/` directory (not SQLite's own `-wal`, `-shm` and
`-journal`) and every database the app has open, in-memory ones as `:memory:`, `:memory:1`, …
Each comes with its `version` (`PRAGMA user_version`), whether it is `open`, `room` when Room made
it, and its tables and views: their `CREATE` statement and columns (`name`, `type`, `notNull`,
`primaryKey`, `default`). `name` is the file's name, its path (`databases/app.db`,
`/data/data/<pkg>/databases/app.db`) or the in-memory label.

A query runs on the app's **live** connection when it has the database open: the simulator runs
SQLite natively (Robolectric's `NATIVE` mode), so the platform's own `SQLiteDatabase` is what Room,
`SupportSQLiteOpenHelper` and `SQLiteOpenHelper` open, and it tracks what is open as on a device
(`SQLiteDatabase.getActiveDatabases`, which `dumpsys dbinfo` reads). So a query sees what the app
sees: rows still in the WAL, and in-memory databases. A database the app has not opened is opened
read-only for the query and closed after it. The answer is `columns`, `rows` (integers, reals,
strings, `null`, and blobs as `{"base64":…}`), `count`, and `truncated` past `limit` (200).

A statement that changes anything (anything but `SELECT`, `EXPLAIN`, a `WITH … SELECT` and a
`PRAGMA` that sets nothing) is refused without `"write":true`. With it, the statement runs in a
transaction on the live connection, the answer carries `changes` (and `lastInsertRowId` for an
insert), and every Room `InvalidationTracker` refreshes (`invalidated`, how many), so the app's
`Flow` and `LiveData` queries re-run and the screen follows, as Studio's inspector does. The
simulator finds the trackers by hooking `androidx.room.InvalidationTracker`'s constructors as the
app's classes load; an R8 build that renamed Room's classes keeps its data readable but its screens
do not refresh. Room on the bundled SQLite driver (`androidx.sqlite:sqlite-bundled`) does not use
the platform's connection, so its databases read from the file.

`run-as <pkg> sqlite3 <db> "<sql>"` (or `sqlite3 /data/data/<pkg>/databases/<db> …`) is the same
command, printed as sqlite3's list mode prints it (`|` between values, `NULL` empty), with `.tables`
and `.schema`; a statement that writes runs, as sqlite3 on a device runs it. One statement per
line and no interactive shell.

`datastore` decodes each Preferences DataStore file (`files/datastore/<name>.preferences_pb`) to
JSON, each key's `type` and `value`; `prefs` reads and edits them, SharedPreferences and Proto
DataStore files too.

A cross-platform framework's own stores are offered only for an app built with it: the simulator
checks the app's classes for React Native's bridge (`com.facebook.react`) or Flutter's embedding
(`io.flutter.embedding`), and `prefs list` names what it found (`framework`). For a React Native
app it also lists the MMKV stores (`files/mmkv/<id>`, as `react-native-mmkv` and NitroMmkv write
them) as `mmkv`, and `prefs get` with `store: "mmkv"` reads one. MMKV keeps no types, so each value
is shown as what it most likely is (text, a boolean, a double as React Native writes every number,
an integer, else bytes); MMKV's native code has the file mapped, so these stores are read-only, and
an encrypted one reads as `unreadable`.

### USB devices and removable storage

`usb attach` plugs in a USB device (`vendorId`, `productId`, as numbers or hex strings like
`"05E3"`; `manufacturer`, `product`, `serial`, `deviceClass`): `UsbManager.getDeviceList()` lists
it and `USB_DEVICE_ATTACHED` (with `EXTRA_DEVICE`) reaches the app's runtime and manifest
receivers. As on a device, an activity whose `USB_DEVICE_ATTACHED` filter and `usb-device` filter
resource match it is offered the device (the system's "Open … to handle …?" dialog): under the
`accept` policy (the default) it starts with the attach intent and the app is granted the device;
`reject` leaves it; `ask` raises a `usb` event (`state: waiting`, `request: open`) that waits for
`usb request` `answer`. `UsbManager.requestPermission` is the permission dialog, answered the same
way, its `PendingIntent` sent with `EXTRA_PERMISSION_GRANTED`; `permission: true` attaches a device
the app may already use. `usb detach` (`device`, or `vendorId` / `productId`, else the last
attached) unplugs it: `USB_DEVICE_DETACHED`.

With `storage` (`{"label": "SWIM PRO", "dir": "/host/dir", "uuid": "1A2B-3C4D"}`) the device is a
mass-storage device (a USB drive, or headphones and cameras that present one) and the phone mounts
it: a removable volume backed by the host directory (`dir`, default one in the simulator's data;
`uuid` defaults to one derived from the serial). `StorageManager.getStorageVolumes()` lists it
(removable, not emulated, mounted, `getUuid()` the UUID, described by the label),
`MEDIA_MOUNTED` announces it, and the external storage documents provider serves it as a root, as
Android's does: document ids `1A2B-3C4D:Music/a.mp3`, a root titled by the label. Its device path
is `/storage/1A2B-3C4D`, as on a phone, for the control channel's `files` and `shell` commands
and for the [`--adb` device](#as-a-device-adb-and-android-studio)'s own `adb push`, `adb pull` and
`adb shell ls` (`ls /storage` lists it beside `emulated` and `self`); the app's own
APIs (`StorageVolume.getDirectory()`) report the host directory, as they do for the shared storage.
To pass a drive on the host through, see [the host's own devices](#the-hosts-own-devices).
A detach ejects and unmounts it first (`MEDIA_EJECT`, `MEDIA_UNMOUNTED`): it leaves the volume list, and its
documents, granted trees included, no longer open (`FileNotFoundException`). Each step is a `storage`
event (`mounted` / `unmounted`).

`OPEN_DOCUMENT_TREE` reaches it as on a device: `pick` with `path` `/storage/1A2B-3C4D/…`, or with no
`path` where the picker opened, the request's `EXTRA_INITIAL_URI` (an app that opens the picker on
the drive's root gets that root back, as "Use this folder" there does); the `pick` event carries the
`initialUri`.

```
→ {"cmd":"usb","op":"attach","vendorId":"05E3","productId":"0761","product":"SWIM PRO","storage":{"label":"SWIM PRO","dir":"/tmp/swim","uuid":"1A2B-3C4D"}}
← {"event":"usb","state":"attached","device":"/dev/bus/usb/001/002","vendorId":"05E3","productId":"0761",…}
← {"event":"usb","state":"answered","request":"open","answer":"accept",…}
← {"event":"storage","state":"mounted","uuid":"1A2B-3C4D","label":"SWIM PRO",…}
→ {"cmd":"tap","text":"Add a folder"}
← {"event":"pick","kind":"tree","initialUri":"content://com.android.externalstorage.documents/document/1A2B-3C4D%3A","waiting":true,…}
→ {"cmd":"pick","answer":"next"}
← {"result":{"answer":"RESULT_OK","uris":["content://com.android.externalstorage.documents/tree/1A2B-3C4D%3A"]},…}
```

### Storage volumes

The device has one storage device, its internal storage, as most phones and watches do, plus a
removable volume for each mass-storage device [plugged in by USB](#usb-devices-and-removable-storage). The
storage service (`mount`, `IStorageManager`) is the simulator's (`DeviceStorage`), registered
before the app starts in place of Robolectric's, whose every answer is null. `StorageManager`'s
own code runs on it unchanged:

| Call | Answer |
| --- | --- |
| `getUuidForPath(file)` | `StorageManager.UUID_DEFAULT` for a path under `/data`, the app's data directory (`getFilesDir`, `getCacheDir`, …), or the shared storage (`/sdcard`, `getExternalFilesDir`, …); any other path throws `FileNotFoundException`, as on a device |
| `getStorageVolumes()`, `getPrimaryStorageVolume()` | the one primary volume: the shared storage, emulated, not removable, mounted, described as "Internal shared storage", `getUuid()` null and `getStorageUuid()` `UUID_DEFAULT` |
| `getStorageVolume(file)` | that volume for a file in the shared storage (an app's own external directories included), null otherwise |
| `getAllocatableBytes(uuid)`, `allocateBytes(uuid, n)` | the free space of the host's disk under the app's data directory; `allocateBytes` fails with an `IOException` beyond it |
| `getCacheQuotaBytes(uuid)`, `getCacheSizeBytes(uuid)` | the system's default quota, 64 MiB; what the app's cache directories hold |

A UUID other than `UUID_DEFAULT` names a volume the device does not have: those calls throw an
`IOException`. Robolectric shadows the volume list itself (`getStorageVolumes`,
`getStorageVolume(File)`, `getVolumeList`), so a shadow of the simulator's answers those from the
service's `getVolumeList`, as the platform asks it; volumes a test adds to Robolectric's list
follow. Robolectric's `Environment.getDataDirectory()` is a `/data` the host does not have, so the
app's data directory is a second root of the internal volume, and the shared storage covers both
of Robolectric's external-storage directories where it keeps them apart (an app alone on its
device; [`--app`](#several-apps-on-one-device) shares one `/sdcard`). `StorageStatsManager` is still
Robolectric's.

### Google Play services

The simulated device has Google Play services, as a phone or watch from a store does, so an app
that gates code on `GoogleApiAvailability.isGooglePlayServicesAvailable(context) == SUCCESS` takes
that path. Play services itself does not run: its common clients are answered by simulated ones,
each with its control command (`auth`, `blockstore`, `restoreCredential`, `gmsLocation`, `maps`,
`billing`, `playCore`, `cast`, `nearby`, `pay`, `ads`, `scanner`, `genai`, `referrer`, `healthConnect`), and
availability is answered as follows:

| Check | Answer (`installed`, the default) |
| --- | --- |
| `GoogleApiAvailability` / `GoogleApiAvailabilityLight` / `GooglePlayServicesUtil(Light)` `.isGooglePlayServicesAvailable` | `SUCCESS`; `SERVICE_VERSION_UPDATE_REQUIRED` for a minimum newer than the installed version |
| `getApkVersion` | 264832038 (Play services 26.48.32, `26.48.32 (260800-1038320082)`, as an Android 37.2 Google Play emulator reports it; the Play Store beside it is 55.0.19-34) |
| `verifyGooglePlayServicesIsAvailable`, `makeGooglePlayServicesAvailable` | succeed |
| `PackageManager` | `com.google.android.gms` and `com.android.vending` installed, system, enabled, with no components |
| `checkApiAvailability` (the `GoogleApi`, `HasApiKey` and `Executor` overloads) | the Wearable `DataClient`, `MessageClient`, `NodeClient`, `CapabilityClient` and `ChannelClient` are available on a watch, and on a phone with a Wear OS companion app ([below](#no-companion-app-on-the-phone): by default under `--pair` or `--data-layer agent`, not on a phone launched alone), with or without a peer connected; any other API (and every Wearable client of a phone without a companion app) fails at once with an `AvailabilityException` of `API_UNAVAILABLE` |
| Horologist `WearableApiAvailability.isAvailable`, `DataLayerAppHelper.isAvailable` | true when the device has the Data Layer, false otherwise, from `checkApiAvailability` |

`launch --play-services none|outdated|disabled|invalid` (or `{"cmd":"playServices","state":…}`
while the app runs) breaks it instead, to drive an app's error paths: every check reports
`SERVICE_MISSING`, `SERVICE_VERSION_UPDATE_REQUIRED` (version 11.9.75), `SERVICE_DISABLED` or
`SERVICE_INVALID`, as does `checkApiAvailability` for every API, `getErrorDialog` builds Play
services' own dialog for it, and `PackageManager` drops or disables the package. The command
sends the `PACKAGE_ADDED` / `CHANGED` / `REMOVED` broadcast a device would; an app that cached an
earlier answer keeps it. Under `--pair` the simulated Wearable clients still answer an app that
uses them without checking.

#### Block Store

A watch has no Block Store: every call fails with `ApiException` 17, `API: Blockstore.API is not
available on this device` ([on a watch](#credential-manager-on-a-watch)).

`BlockstoreClient` keeps each app's entries as Play services 26.48.32 does on an emulator: an
entry's key (an explicit one; the default key's name is not counted) and its bytes together hold at
most 4096, or `storeBytes` fails with `ApiException` 40000 `MAX_SIZE_EXCEEDED. Max size allowed:
4096`; an app keeps at most 16 entries, the default one among them, and a 17th key fails with 40001
`TOO_MANY_ENTRIES. Max entries allowed: 16` (replacing one is fine); storing empty bytes deletes the
entry and answers 0. `deleteBytes` answers whether anything was deleted. The `blockstore` command's
`put` is the test's own and is not limited.

#### Permissions Play services checks

The simulated clients refuse an app that lacks a permission as Play services 26.48.32 does on an
Android 37.2 emulator, so an app's own permission flow is exercised (grant or deny with
`permissions` or `adb shell pm grant|revoke`):

| Client | Without the permission |
| --- | --- |
| `FusedLocationProviderClient` `getLastLocation`, `getCurrentLocation`, `getLocationAvailability`, `requestLocationUpdates` | the Task fails with `SecurityException` `uid N does not have any of [android.permission.ACCESS_FINE_LOCATION, android.permission.ACCESS_COARSE_LOCATION].`; `flushLocations` names them coarse first; `removeLocationUpdates` needs neither |
| `GeofencingClient.addGeofences` | coarse is not enough: `SecurityException` `uid N does not have android.permission.ACCESS_FINE_LOCATION.`; `removeGeofences` needs nothing |
| `ActivityRecognitionClient`, every call, removing too | `SecurityException` `Activity detection usage requires the ACTIVITY_RECOGNITION permission` (`com.google.android.gms.permission.ACTIVITY_RECOGNITION` for an app targeting below 29) |
| `ConnectionsClient.startAdvertising` / `startDiscovery` | `ApiException` for the first one missing: `ACCESS_WIFI_STATE` 8032 and `CHANGE_WIFI_STATE` 8033 (declared), then `BLUETOOTH_ADVERTISE` 8038 to advertise, or `NEARBY_WIFI_DEVICES` 8029, `BLUETOOTH_SCAN` 8037, `ACCESS_COARSE_LOCATION` 8034 and `ACCESS_FINE_LOCATION` 8036 to discover, as `8032: MISSING_PERMISSION_ACCESS_WIFI_STATE` |

With every permission held, an emulator without radios then fails Nearby with 8 `INTERNAL_ERROR`;
the simulator advertises and discovers. A coarse-only app is given the precise location.

#### Play services on a watch

A watch's Play services lacks APIs a phone's has. On a watch (`--form-factor wear`) they fail as
Wear OS 6 fails them (Play services 25.11):

| API | Answer |
| --- | --- |
| `AdvertisingIdClient.getAdvertisingIdInfo` | `IOException` "AdvertisingIdClient cannot reconnect." (cause "Connection failure") |
| `SmsRetriever` `startSmsRetriever` / `startSmsUserConsent` | `ApiException` `17: API: SmsRetriever.API is not available on this device…` |
| `PaymentsClient.isReadyToPay` | `ApiException` `10: isReadyToPay failed with 1 validation errors:`, for a valid request too |
| `GeofencingClient.addGeofences` (with fine location) | `1004` (`GEOFENCE_INSUFFICIENT_LOCATION_PERMISSION`) without background location, `1000` (`GEOFENCE_NOT_AVAILABLE`) with it |
| `AppUpdateManager.getAppUpdateInfo` | `InstallException` -3, `ERROR_API_NOT_AVAILABLE` |
| `ReviewManager.requestReviewFlow` | the library's "Failed to bind to the service." |
| `GmsBarcodeScanner.startScan` | `MlKitException` 200, "Waiting for the Barcode UI module to be downloaded." |
| `GmsDocumentScanner.getStartScanIntent` | `MlKitException` 14, "Feature not available in the current version of the Google Play services" |

App Set ID, TrustedTime, the Install Referrer, fused location, Activity Recognition and Nearby's
permission checks answer as on a phone. `ModuleInstall` is not simulated (Wear OS 6 reports the
code scanner's module unavailable).

#### On-device model (Gemini Nano)

ML Kit's GenAI Prompt API (`Generation.getClient()`, `com.google.mlkit:genai-prompt`) gets a
`GenerativeModel` the simulator answers, in place of AICore. The Agent API (`genai-agent`) is built
on the same client, so its loop, its sessions and its calls to the app's App Functions are the
app's real ones: only the model's words come from elsewhere. An app sees no model until asked, as on
an emulator. Set one up before launch, since apps ask once and keep the answer:

```yaml
# state.yaml, for --state
genai:
  status: available              # unavailable (default) | downloadable | downloading | available
  tokensPerSecond: 20            # an answer's pace; 0 (default) gives it whole
```

The Agent API finds an app's functions through the platform's search, which needs API 37, the
default level: with a lower `--sdk` the agent runs with no tools.

A prompt is answered by the first of these that is set up:

1. **`replies`**: answers given ahead, used in order, for a repeatable test. Each is `{text}`,
   `{functionCalls: [{name, arguments}]}` or `{error: BUSY}` (a `GenAiException.ErrorCode` name).
2. **`rules`**: answers kept for whatever fits them, used every time, for clicking through an app
   with no model. The first rule that fits answers:

   ```yaml
   genai:
     rules:
       - match: "about (\\w+)"          # a regular expression, found in the user's message
         reply: {functionCalls: [{name: searchSessions, arguments: {query: "$1"}}]}
       - after: searchSessions          # once that function's result is in
         reply: {text: "Try these:\n${title:3}"}
       - after: searchSessions          # the result had no title
         reply: {text: "I found nothing."}
   ```

   In a reply, `$1` is `match`'s first group, `${title}` the first `title` anywhere in the function's
   result, and `${title:3}` a list of up to three different ones. A rule whose reply names something
   the result lacks doesn't fit. A prompt no rule fits goes on to the next of these.
3. **`endpoint` and `model`**: any OpenAI-compatible server, streamed. Gemini Nano 4 is built on
   Gemma 4, so an open Gemma 4 E2B or E4B is the closest a computer runs:
   `genai: {endpoint: "http://localhost:11434/v1", model: "gemma4:e4b"}` with Ollama. It is close,
   not the same: Nano has its own tuning, safety filters and accelerator. The endpoint's traffic is the
   host's, so the model still answers in airplane mode. No API key is sent.
   [`simulator/nano`](../simulator/nano/README.md) is E2B as a container that frees its memory while
   unused, for several simulators to share.
4. **The agent driving the simulator.** Each prompt is a `genai` event, `{"event":"genai",
   "op":"request", "promptId":1, "promptTokens":…, "request":{messages, tools, …}}`, the request in
   OpenAI's chat format. Answer it with `{"cmd":"genai","op":"respond","promptId":1,"text":"…"}`, or
   with `functionCalls` or `error` as above; or send the text as it is written, each piece as
   `delta`, then a `respond` without one to end it. Over MCP, `op: requests` lists what is waiting.
   Unanswered, it fails with `BUSY` after `timeoutMs` (five minutes).

| Argument | |
| --- | --- |
| `op` | `state` (default; sets what it is given), `requests`, `request` + `promptId`, `respond`, `clear` |
| `downloadOutcome` | `ok`, or anything else for a download that fails |
| `tokenLimit` | the longest prompt, with its history and tools: 4000, ML Kit's documented limit. A longer one fails with `REQUEST_TOO_LARGE`. Tokens are estimated at four characters each |
| `modelName` | what `getBaseModelName()` says |

Not simulated: typed (structured) output, context caches, thinking, and ML Kit's other GenAI APIs
(summarization, proofreading and so on). On Robolectric also the `ListenableFuture` client, and a release
build whose shrinker renamed ML Kit's classes: both work on [apksim](#apksim-the-default-on-linux-and-macs),
where the model answers as AICore's service does.

#### Map tiles

Google Maps' `MapView` / `GoogleMap` (the `maps` client) and the car host's `PlaceListMapTemplate`
are drawn by the simulator: markers, circles and polylines over a plain grid, so screenshots are the
same on every machine, offline and in CI. `--map-tiles osm` draws OpenStreetMap's raster tiles under
them instead (`--map-tiles https://tiles.example.com/{z}/{x}/{y}.png` another Web-Mercator tile
server's, `--map-tiles none` the grid). The camera is the map's own: a `GoogleMap`'s target, zoom and
bearing (its world 256·2^zoom px wide, as Google Maps' is), and for the car map a view fitted to the
places. `MAP_TYPE_NONE` stays blank. [`samples/maps`](../samples/maps/README.md) is a `MapView` app
to try it on, and `samples/car`'s "Places" screen the car map.

Tiles follow [OpenStreetMap's tile usage policy](https://operations.osmfoundation.org/policies/tiles/):
each is fetched once, two at a time, with a `User-Agent` naming the simulator, then kept on disk
under the simulator's cache (`~/.cache/composeai/simulator/map-tiles/<host>-<hash of the URL template>/z/x/y.png`,
shared by every launch on the machine) and never fetched again; a server that answers 403 or 429 is left
alone for ten minutes, queued tiles included. The map credits the server in its corner. Fetches go through the device's
network (`--network offline` stops them; cached tiles still draw), and a tile not loaded yet leaves
its square blank until it arrives and the map redraws.

#### TrustedTime

`TrustedTime.createClient` (from an `Activity` or a `Context`) gives a client that reads the
simulator's clock, as Play services 26.48.32 does on an emulator synced to network time:
`computeCurrentUnixEpochMillis` and `computeCurrentInstant` are the device's wall-clock time
(`clock` moves both), and `getLatestTimeSignal` is a signal with a 5 ms acquisition error whose
`computeCurrentInstant` has the time and no estimated error. After `dispose`, all three are null.

#### Cast

The `cast` client is a network with one receiver, "Living Room TV" (a `Chromecast`); `addDevice`
(`name`, `model`, `deviceId`?), `removeDevice` and `clearDevices` change it. `CastContext`,
`SessionManager`, `CastSession`, `CastDevice` and `RemoteMediaClient` are simulated. When the app
has `androidx.mediarouter`, each receiver is also a route of the app's own `MediaRouter`, as Play
services' Cast provider publishes it: `CastContext.getMergedSelector()` selects the receivers
running the receiver app the app's `OptionsProvider` names (the Default Media Receiver without
one), so a `MediaRouteButton`, a `MediaRouteChooserDialog` or the app's own list of
`MediaRouter.getRoutes()` shows them. Selecting a route starts the Cast session and unselecting it
ends it; a session started or ended any other way (`SessionManager`, the `cast` command's `connect`
and `disconnect`, the control panel) selects or unselects its route.

The receiver plays what it is loaded with in real time: `PLAYING` until the end of the stream, then
idle with `IDLE_REASON_FINISHED` (with a progress listener registered); `stop` leaves it idle with
`IDLE_REASON_CANCELED`, and `{"cmd":"cast","action":"error"}` with `IDLE_REASON_ERROR`, as a stream
the receiver cannot fetch or decode does.

By default the receiver does not fetch the media. With `fetch` (`{"cmd":"cast","action":"receiver",
"fetch":true}`, or `cast: {fetch: true}` in a `--state` file, for an app that casts as it starts)
it fetches what it is loaded with over real HTTP, as the Default Media Receiver's player does, and
plays only what it got:

- **Progressive** (MP4, WebM, audio): `Range: bytes=0-`, checking the first bytes are media; then,
  while it plays, ranges ahead of the playhead in proportion to the stream's duration.
- **HLS**: the playlist (the first variant of a master playlist), its `EXT-X-MAP` and key, and
  segments up to `bufferAheadMs` (10 s) past the playhead, reloading a playlist without
  `EXT-X-ENDLIST`. A live or growing (`EVENT`) playlist is joined three segments from its end,
  unless the load names a start time. The playlist and segments must carry
  `Access-Control-Allow-Origin`, as the receiver's player is a web page; a segment that is not the
  `hlsSegmentFormat` the load declares fails.
- **DASH**: the manifest, with CORS; its segments are not fetched.

The player is `LOADING` until the first segments arrive, `BUFFERING` while the playhead waits for a
segment the playlist does not have yet, and idle with `IDLE_REASON_ERROR` when a request fails (no
connection, an HTTP error, no CORS header, bytes that are not media). A URL at the phone's own
address (its simulated Wi-Fi address, which an app serving media to the receiver puts in the URL)
is fetched from this host's loopback interface. `state` reports the fetch as `receiver.load`: its
`status`, `error`, `segments`, `bufferedMs`, `warnings` and the last requests; each load sends a
`cast` event, `receiverLoaded`, `receiverBuffering`, `receiverPlaying` or `receiverError`.

As in Play services, the app's `CastContext`, `SessionManager`, `Session` and `RemoteMediaClient`
calls throw `IllegalStateException: Must be called from the main thread.` off the main thread
(`mainThread: false` turns the check off). On Android 17 (`--sdk 37`), a `CastContext` started
before the app holds `ACCESS_LOCAL_NETWORK` discovers no receivers, and none after the grant until
the app restarts, as a device's media router does: `state` reports `discoveryBlocked`.

#### SMS Retriever and User Consent

Every message the `sms` command delivers is heard by Play services too, as on a device, whatever
the app's SMS permissions (the reply's `playServices` says what it did):

- **SMS Retriever** (`SmsRetriever.getClient(…).startSmsRetriever()`): a message holding the app's
  11-character hash (Google's `AppSignatureHelper` computation, from its package and signing
  certificate) is broadcast once as `SMS_RETRIEVED_ACTION`, status `SUCCESS` and the whole message
  in `EXTRA_SMS_MESSAGE`; a message without the hash is not.
- **User Consent** (`startSmsUserConsent(sender)`): the next message from that sender (any, with
  `null`) holding a one-time code (4 to 10 letters and digits, a digit among them) is broadcast with
  status `SUCCESS`, no message, and `EXTRA_CONSENT_INTENT`; the app starting that intent for a
  result gets the message in `EXTRA_SMS_MESSAGE` (`auth` `smsConsent: "allow"`, the default) or
  `RESULT_CANCELED` (`"deny"`).

Either listens once, for 5 minutes of the simulator's clock (`clock` advances it): with no message
matched, it ends with `SMS_RETRIEVED_ACTION`, status `TIMEOUT` (15) and an empty message, as on a
device. Both are sent as Play services, which holds `SmsRetriever.SEND_PERMISSION`, so a receiver the app
registers with that permission hears them, as each matched what Play services 26.48.32 broadcast
on an emulator for an `adb emu sms send`. `auth` `sms` still broadcasts a message straight to the
retriever, hash or not.

### Device state

Defaults are a starting point, not behaviour: the simulator signs in as `simulator@example.com`,
reports a full battery, and so on, but every such default can be replaced. `--state <file>` starts
the device in a known state; the same document works at run time with the `configure` command, so a
[scenario](#running-an-apk-in-the-robolectric-simulator) step and a launch share one format.

```yaml
# signed-out-low-battery.yaml
schema: android-simulator-state/v1   # optional
name: signed-out, low battery
auth:    { signedIn: false, fidoAvailable: false }
battery: { level: 9, plugged: none }
pay:     [ { readyToPay: false } ]
```

Every key but `schema`, `name` and `description` is a control command, and its value that
command's arguments (one object, or a list applied in order), so there is nothing new to learn and
whatever a command sets can be preset. The file is JSON or YAML (the subset scenarios use).
`--state` repeats: files layer in order, each section's entries concatenated, so a shared
`base.yaml` plus a per-test `low-battery.yaml` composes, and the later file wins where both set a
field. A section for a command the device lacks (`auth` on an image without Google Play services,
`widgets` on a watch) is reported on stderr and skipped, so one file can serve several form factors;
a malformed document or a command that fails stops the launch, so a typo is not a silent default.

A file can pull in others and keep state per device:

```yaml
# paired.yaml
include: [shared/signed-in.yaml]    # relative to this file; merged first, so this file wins
battery: { level: 60 }
devices:
  watch:                            # only the watch's simulator
    battery: { level: 15 }
    auth: { signedIn: false }
```

`include` takes a path or a list, resolved against the including file; a cycle is an error.
`devices` maps a device's name to sections for it alone, applied after the shared ones: an
[`--app`](#devices-and-their-apps) device's name, else `watch` for a Wear app and the form factor
(`phone`, `car`, `xr`, …) otherwise. The launcher resolves both; the `configure` command takes the
resolved sections only, and rejects either key.

A state file is also a **device fixture**: what is in range or plugged in at launch is a section
like any other, so a manual run, a [client](TESTING.md) test and a scenario start from one file.
The repository's [`fixtures/`](../fixtures/README.md) has the ones several apps need, each usable
unchanged on its own or through `include`: headphones (Bluetooth audio, an RFCOMM control channel
and USB storage), a Nordic UART serial device, a paired watch, Google sign-in with the Firebase
Auth emulator, OAuth through a Custom Tab in each browser mode, and a Home Assistant instance.

```yaml
# fixtures/pool.yaml
name: at the pool
battery:   { level: 40, plugged: none }
network:   { mode: offline }
location:  { lat: 59.437, lng: 24.7536 }
bluetooth:
  - { op: advertise, address: "C0:FF:EE:00:00:01", name: MeshCore-SIM1,
      serviceUuids: ["6e400001-b5a3-f393-e0a9-e50e24dcca9e"], gatt: { services: [...] } }
  - { op: connect, address: "A4:C1:38:00:5A:02", name: OpenSwim Pro, battery: 70,
      uuids: ["0000fef0-0000-1000-8000-00805f9b34fb"] }
usb:
  - { op: attach, vendorId: "05E3", productId: "0761", product: SWIM PRO,
      storage: { label: SWIM PRO, uuid: 1A2B-3C4D } }
launch:                                # flags this setup needs
  launcher: true
  browser: host
services:                              # servers the app talks to
  - name: homeassistant
    command: [docker, run, --rm, --name, ha-sim, -p, "8123:8123", ghcr.io/home-assistant/home-assistant:stable]
    ready:   { url: "http://127.0.0.1:8123/manifest.json", timeoutSeconds: 300 }
    setup:   [[python3, onboard.py, --url, "http://127.0.0.1:8123"]]
    stop:    [docker, stop, ha-sim]
```

Two more keys are the launcher's, like `include` and `devices`:

- **`launch`** sets command-line flags: each key is a flag without `--` (`formFactor` or
  `form-factor`), a string or number its value, a list repeats it, `true` a switch, and `false`
  takes an earlier file's switch back off. The command line wins (`--browser device` beats a file's
  `browser: host`), and a later file beats an earlier one. A key that isn't a documented flag fails
  the launch, as do `state` (use `include`), `control`, `scenario` and `report-dir`. For one,
  `browser: none` keeps a client test (a driven launch, so `device` by default) from starting a
  Chromium.
- **`services`** are started in order before the simulator, each up (and set up) before the next,
  and stopped in reverse when it exits: `stop` runs first if given, then the process is
  terminated. `ready` is a `url` (any HTTP status below 500) or a `port` (a TCP connection), with
  `timeoutSeconds` (default 120). A service that already answers is **reused**, not started, and
  its `setup` is not run, as a running server is taken as set up (`reuse: false` starts it
  regardless). One with only `ready` is waited for, not started. `command`, `setup` steps and
  `stop` take an argv list, or a string run through `sh -c`. `dir` (default: the file's
  directory) and `env` apply to each. Output goes to `<name>.log` under `--report-dir`'s
  `services/`, or the temp directory's `android-simulator-services/`; a service that exits early
  or doesn't answer in time fails the launch with the log's tail. A later file's service of the
  same `name` replaces an earlier one's.

Neither key may sit under `devices`: they belong to the launch, not to one device.
[`docs/schema/android-simulator-state.schema.json`](schema/android-simulator-state.schema.json) is
the document's JSON Schema, for an editor's completion and checking. It describes the device
sections' arguments (`bluetooth`, `usb`, `battery`, `network`, `location`) and accepts any other
command's section. A command ignores arguments it doesn't know, so the schema is how a typo like
`network: { type: offline }` gets caught.

The control channel's `id` is the request's, on every command, so commands name their own ids
apart: `auth`'s `userId`, `billing` `addProduct`'s `productId`, `maps` `tapMarker`'s `markerId`
and `cast` `addDevice`'s `deviceId`. The last three still read a bare `id` when that key is
missing, for older scripts that send no request id.

The Google Play services and Play Store engines (`auth`, `ads`, `billing`, `blockstore`, `cast`,
`genai`, `gmsHome`, `gmsLocation`, `healthConnect`, `maps`, `nearby`, `pay`, `playCore`, `referrer`,
`scanner`) read their section when they are created, before `Application.onCreate`, so the app's
first read already sees it: owned purchases, Block Store entries and Health Connect records can be
there from the start. Each treats its section as its baseline: its `clear` returns to it, not to
the built-in defaults, so a section cannot itself contain a `clear` (nor, for `auth`, an `sms`).
The `firebase` section's Remote Config entries (`remoteConfigSet`, `remoteConfigClear`) also apply
before `Application.onCreate`, in order, so an app that reads a flag once in `onCreate` sees its
launch value; its other entries apply when the session starts. Every other section is applied as a
command when the session starts. In a Robolectric test, call
`LaunchState.load(json)` before the engine installs, or send the engine's `command(json)`
afterwards; `GmsAuth.current().configure(json)` sets the account directly.

### Named snapshots

`--state` describes a device in a few lines of what the simulator should *say*: signed in or not,
the battery, Play's answers. A named snapshot keeps what the app itself *wrote*: its databases,
preferences, DataStore files, caches and external storage, as an emulator's Quick Boot snapshot or
`xcrun simctl clone` does. Get the app to a state once, by hand or with a scenario, save it, and
start any number of later launches from it.

```
{"cmd":"snapshot","save":"onboarded"}                 # → {"name":…,"path":…,"versionCode":…,"files":…}
{"cmd":"snapshot","save":"onboarded","overwrite":true}
{"cmd":"snapshot"}                                    # list this app's ({"all":true}: every package's)
{"cmd":"snapshot","delete":"onboarded"}
```

```sh
compose-preview launch app-debug.apk --from-snapshot onboarded
```

`save` copies what `snapshotData` (and so `restart`) does: the app's data directory and external
storage, Play services' data for the app, its runtime permissions and its per-app settings. It goes
to `~/.local/state/android-simulator/snapshots/<package>/<name>/` (`$XDG_STATE_HOME` when set,
`$COMPOSE_PREVIEW_SIMULATOR_SNAPSHOTS` in place of the whole path), written beside it first and
renamed into place, so a failed save leaves the previous one whole. A name exists once per package;
saving over it needs `"overwrite":true`.

`--from-snapshot <name>` (MCP `simulator_launch` `fromSnapshot`, a scenario's top-level
`snapshot: <name>`) restores it into a fresh simulator before the `Application` and its providers
are created, the moment `restart` uses. A value with a `/` is a directory instead: any
`snapshotData` output, or a snapshot copied from another machine or checked into a test's fixtures.
An unknown name fails the launch with the names the package has.

Each snapshot records the app's `versionCode` and `versionName` in `snapshot.json`. Restoring one
saved by another version works (as `adb install -r` over old data does, so a Room migration runs),
with a warning on stderr; `list` reports `"sameVersion"` for each.

When the launch that saved it had `--state` fixtures, the snapshot keeps the merged document as
`state.json` and a later `--from-snapshot` launch with no `--state` of its own applies it, so the
simulated world and the app's data stay together. A `--state` given at launch wins.

| | `--state` fixtures | named snapshot |
|---|---|---|
| What | the simulated device and services: account, battery, Play, network, peers | the app's own files: databases, prefs, DataStore, caches, external storage, permissions |
| Form | YAML or JSON you write and review | a directory the simulator writes |
| Survives an app update | yes: it names no app internals | mostly: data migrates as on a phone, with a warning |
| Use for | "signed out on a low battery" | "after onboarding, with 40 items in the cart" |

`--from-snapshot` is not combined with `--adb` (the virtual device boots its own simulator) or
`--desktop` (which keeps the app's data in its profile; a desktop app's `snapshot save` goes under
that profile's `snapshots/`, which its sandbox may write). The snapshot is the first simulator's
data only: a later `restart` keeps the running app's data, and `"clearData":true` starts empty.

### Peers

A device that answers the app (a radio's protocol, a headset's RFCOMM commands, a sensor) is a
**peer**: a process the simulator starts that plays it. The peer gets its device's events on
stdin and sends commands on stdout, as control-channel JSON lines, and reads each command's reply
on stdin, as a client does. It needs no `--control`, so a manual run with a window has peers too.
A fixture names it, and then a manual run, a scenario and either client all start from the same
setup:

```yaml
# scripts/simulator/fixtures/companion.yaml
peer:
  - name: radio
    dir: ..                                     # relative to this file (default: its directory)
    command: [python3, meshcore_radio.py, devices/meshcore-companion.json]
    addresses: ["C0:FF:EE:12:34:56"]
```

```bash
android-simulator app-debug.apk --state scripts/simulator/fixtures/companion.yaml
```

- **What it gets:** the events whose `address` is one of its `addresses` (a `gatt` write, an
  `rfcomm` socket's bytes, a `bluetooth` connection change), and the events named in `events`
  whatever their address (`ready`, or `*` for all). It needs one or the other.
- **What it sends:** any control command (`bluetooth advertise`, `notify`, `rfcomm`, `usb attach`,
  …). These run on the main thread like the control channel's, and the replies go to it alone.
  `quit` is refused. A line that isn't a JSON object is its log, written to stderr as
  `[peer <name>] …`, as its own stderr is.
- **Lifecycle:** a `peer` event (`op: start`, then `op: exit` with its `status`) reports it, and
  `peer op=status` lists the running ones. `peer op=stop` ends it and everything it started,
  as the simulator does on exit. In a paired launch, put the peer under its device in `devices:`,
  or each device's simulator starts its own.

In Python, `Simulator.peer()` is the client end of a peer: `GattPeripheral` and the rest work
unchanged over the peer's stdin and stdout, so the same device code serves a test that plays it
in-process and a fixture that runs it as a peer:

```python
if __name__ == "__main__":
    radio = MeshCoreRadio.load(sys.argv[1])
    sim = Simulator.peer()      # print() goes to stderr from here: stdout is the channel
    radio.attach(sim)
    sim.serve()                 # until the simulator ends it
```

### The host's own devices

`android_simulator.host` passes devices on the host through to the simulated phone, as peers, so
an app talks to real hardware without a phone (Linux only):

- **A USB drive** (`android_simulator.host.usb`): while a drive with the given ids is mounted on
  the host, it is plugged into the phone (`usb attach`) with its own manufacturer, product and
  serial, and a removable volume with the filesystem's UUID and label (a FAT serial upper-cased,
  `1A2B-3C4D`, as Android reports it), backed by the host's mount point: what the app writes goes
  to the drive. It is unplugged when the host unmounts it. `--list` shows the mounted drives.
- **A paired Bluetooth device** (`android_simulator.host.bluetooth`): connected on the phone, and
  each RFCOMM socket the app opens to it relayed over BlueZ to the RFCOMM channel the device
  offers the service on (`sdptool browse <address>`). Either side closing closes the other. With
  `--record`, every frame both ways is one JSON line, to compare with a scripted device.
  `--transport tcp:HOST:PORT` relays to a TCP socket instead.

```yaml
peer:
  - name: headset
    command: [python3, -m, android_simulator.host.bluetooth, "A4:C1:38:00:5A:02", --uuid, fef0,
              --channel, "3", --record, build/headset.jsonl]
    addresses: ["A4:C1:38:00:5A:02"]
  - name: drive
    command: [python3, -m, android_simulator.host.usb, --vendor, "05E3", --product, "0761"]
    events: [ready]
```

**Nothing on the host is passed through until you allow it there**, whatever a fixture asks for: a
fixture can come from any repository, and the list of devices it may reach is yours, on this
machine. A bridge asked for a device that is not on it says how to allow it and leaves it alone.

```bash
python3 -m android_simulator.host.allow usb 05E3:0761 [--serial 000000001206]
python3 -m android_simulator.host.allow bluetooth A4:C1:38:00:5A:02
python3 -m android_simulator.host.allow --list            # --revoke takes one off
```

The list is `~/.config/android-simulator/host-devices.json`, or the file
`$ANDROID_SIMULATOR_HOST_DEVICES` names. A drive must also be asked for by its ids (`--vendor`,
`--product`): there is no "any drive". A `--transport tcp:` stand-in is not the host's device and
needs no opt-in.

Quote the ids: YAML reads `05E3` as the number 5000. For tests without the hardware,
`android_simulator.host.fake` has a `FakeUsbHost` (a drive in a fake sysfs, mount table and
`/dev/disk`, plugged in and out by the test) and a `TcpDevice` (an RFCOMM service on a local port,
answering each write), for the same bridges.

### Common checks (`check`)

`android-simulator check <app.apk>` runs a suite of checks against any APK with no configuration,
writes a screenshot per step and `check-results.xml` (JUnit) to `--out` (default
`build/simulator-check`), prints one line per check, and exits 1 when one fails:

| Check | What it does |
| --- | --- |
| `firstFrame` | the first activity is up and drawn, with no app errors on the way |
| `navigation` | each clickable label on the first screen (at most `--max-labels`, default 8) opens without an error, and Back comes back to the first screen. Text fields and taps that change nothing are not navigation; Back leaving the app (after onboarding's "Skip") is noted, not failed |
| `recreate` | the top activity re-created from its saved state, as a configuration change does |
| `dontKeepActivities` | with [Don't keep activities](#developer-options) on, the first screen's activity left for another through one of its labels is destroyed; Back creates it again from its saved state, without an error and with its text |
| `darkTheme`, `fontScale`, `rightToLeft` | `+night`, a 2× font and `+ldrtl` as configuration changes, each with a screenshot |
| `textOverflow` | text on the first screen ellipsized, clipped, overflowing or overlapping |
| `localization` | opt-in (`--locales en-XA,ar-XB,de-DE`, or `--only localization` for the two [pseudo-locales](#developer-options)): each locale on the fly, with a screenshot, its overflows, missing translations and hard-coded strings |
| `displayCutout` | the emulator's `tall` [cutout](#display-cutouts-and-edge-to-edge), upright and turned to landscape, each with a screenshot and a findings scan (`--findings e2e` reports what it hides) |
| `offline` | no network, and the screen re-created, without an error |
| `notifications` | each posted notification has a channel, and tapping one with a content intent opens the app |
| `unhandledIntents` | intents the app started that nothing handles, over the run |
| `deniedPermissions` | every runtime permission denied, then a fresh start (`restart`) |
| `ignoredPermissions` | permission requests the platform ignores (FINE without COARSE, say), over the run |

`--only firstFrame,navigation` runs some of them. Every other option is a launch option and applies
to the app's launch (`--state` fixtures, `--form-factor`, `--browser`, …): `check` starts the app
through this same CLI. A check that fails records why and its screenshots, and the next one runs; one
that leaves the app gets it restarted first. In a JVM test, the same suite is
`CommonChecks(sim, outDir).run()` in `:simulator-testing` (`Simulator.startCli` launches through the
CLI, fixtures included).

With `--findings <rules>` the runtime findings below also judge every step's screen (the dark theme,
the 2× font, right to left, each screen the navigation sweep opens), and each rule the launch turned
on is a result of its own, `findings:<rule id>`. It fails when a `warn` or `error` rule found
something and lists what, with the skill that fixes it; an `info` rule passes and lists what it found.
`--only findings` runs just those.

### A sitemap of an app (`crawl`)

`android-simulator crawl <app.apk>` explores an app with no test code and writes a sitemap of its
screens to `--out` (default `build/simulator-crawl`):

- `index.html`: a card a screen, with its screenshot, the taps that reach it and where its own
  taps lead;
- `graph.json`: the same as data (`screens`, `edges`, and a `summary` with the counts and what
  each command cost);
- a PNG a screen (`s0.png`, …), and the simulator's log.

It prints a line a screen as it finds it, then the totals:

```
$ android-simulator crawl accessibility-debug.apk
s0 ViewsActivity: Order · Name · Gift wrap
s1 ViewsActivity: Order · Name · Gift wrap after "SUBMIT"
s2 ComposeActivity: Settings · Wi-Fi · Volume down after "SETTINGS"
3 screens, 2 links, 0 errors; 13 actions and 3 restarts in 46.1 s (3.5 s an action)
```

How it explores:

- **Breadth first.** On each screen it taps each clickable node once (text fields are left
  alone) and swipes up once, inside what scrolls. What a tap leads to is a new screen when its
  fingerprint is new, and new screens are explored in the order they were found.
- **A screen is its named nodes.** The fingerprint hashes the nodes that have text, a
  description, a resource id or a click, in order, without bounds and with digits replaced. So a
  counter ("3 items") is one screen and not one a value, and the layout boxes, ripples and tab
  indicators that come and go on the same screen do not make a new one. Two list rows that differ
  only in a number are one screen too. Screens of one template share a `layout` in `graph.json`.
- **A screen is read when it is still.** The crawler waits for the screen to stop changing
  (`wait` `until: still`), then reads the hierarchy until two reads agree: two equal reads alone
  would take a crossfade, with both screens in the tree, for a screen.
- **Coming back.** It presses Back, and when that does not lead back to the screen it was
  exploring (or leaves the app) it starts the app afresh (`restart` with `keepData: false`) and
  taps its way down the screen's path again. An app where Back has never led back stops being
  asked after three tries.
- **Errors.** An `error` event the app raised during an action is on that action's edge, and
  marked on the sitemap. A tap that finishes the app is an edge to `exit`.

| Option | Default | |
| --- | --- | --- |
| `--out <dir>` | `build/simulator-crawl` | where the sitemap goes |
| `--max-actions <n>` | 150 | taps and swipes to spend, those that replay a path included |
| `--max-depth <n>` | 4 | screens further than this from the first are recorded, not explored |
| `--backend <b>` | as for a launch | `robolectric`, or `apksim` runs the app on [apksim](#the-apksim-backend-experimental) instead, `aglose` on aglose's |

Every other option is a launch option, as for `check`: `--state` fixtures to start past a sign-in,
`--form-factor`, `--browser`, …. With `--backend apksim` the app runs in a fresh, throwaway apksim
instance through the bridge's `--keep-alive` mode, so a Back that finishes the app is followed by a
`restart` (about 2 s rather than 7 s). The launch options there are the bridge's: `--profile`,
`--window` and `--transport`; any other is refused.

What it does not do:

- **Type, long-press or swipe sideways.** A screen behind a form stays behind it; start past it
  with `--state`.
- **Tell a change of state from a change of screen.** A screen of toggles is a screen a
  combination until the budget runs out, and a path of taps does not always lead back to the same
  state: `summary.lost` counts screens whose path stopped leading to them, which are left
  half-explored.
- **Open what nothing links to.** An exported activity no screen starts is not found.
- **Go fast.** A restart is a new simulator JVM (about 7 s, or about 2 s on apksim), and an app
  where Back leaves needs one for most taps: `summary.medianMs` and `secondsPerAction` say what a run cost.

The crawler speaks only [the control channel](#the-control-channel) (`info`, `hierarchy`, `tap`,
`swipe`, `back`, `screenshot`, `wait`, `restart`), so it explores whatever answers those commands.
In a JVM test it is `Crawler(sim, outDir).run()` in `:simulator-testing`, which returns
`graph.json`'s content.

### Runtime findings (`--findings`)

Opt-in. `--findings <rules>` has the simulator watch the running app for problems and report each as
a **finding**: what is wrong, where, the rule it broke and, where one covers it, the
[Android skill](https://developer.android.com/tools/agents/android-skills) and section that fixes it
(`android skills add <id>`). It is meant for an agent's loop: run the app, read the findings, load
the named skill, fix, run again. Nothing is checked until a rule is turned on.

`<rules>` is `all`, a group, or rule ids, comma-separated and repeatable; `--findings-ignore <rules>`
leaves some off again (`--findings all --findings-ignore a11y.contrast,back`). The `findings`
command changes both while the app runs.

| Rule | Group | Severity | What breaks it | Fix |
| --- | --- | --- | --- | --- |
| `crash.uncaught` | crash | error | an uncaught exception, on any thread, with the app's frame | — |
| `app.error` | app | warn | an `error` event: an activity, service or broadcast the app starts can't run | — |
| `app.fgs-not-started` | app | error | `startForegroundService()` without `startForeground()` in time | `glance-appwidget-updates-and-memory` |
| `state.unparcelable` | state | error | `kill` finds saved state that does not parcel | `adaptive` (step 6) |
| `perm.ignored` | perm | warn | a permission request the platform ignores | `android-permissions-security` |
| `anr.main-stall` | anr | warn | app code holds the main thread for 2 s or more | `anr-audit-and-fix` (path B) |
| `anr.main-thread-blocking` | anr | warn | app code on the main thread in disk or network I/O, a sleep, a wait or a lock | `anr-audit-and-fix` (path A) |
| `compose.recomposition-loop` | compose | info | Compose recomposes 20+ times a second for 5 s, with no input, while the screen's pixels do not change | `jetpack-compose-performance` |
| `back.predictive-disabled` | back | info | a resumed activity without the callback API (`enableOnBackInvokedCallback`) | `navigation-event` |
| `a11y.touch-target` | a11y | warn | a clickable under 48 × 48 dp | — |
| `a11y.missing-label` | a11y | warn | a clickable with no text or content description in it (a toggle whose label is a sibling) | — |
| `a11y.contrast` | a11y | warn | text under 4.5:1 against its background, from the screen's pixels (3:1 for a TextView's large text, 24 dp or 18.7 dp bold; Compose's text, whose size is not known, needs 4.5:1) | — |
| `text.overlap` | text | warn | two pieces of text overlapping by a quarter or more (a large font scale, say) | — |
| `wear.round-clip` | wear | warn | on a round screen, text or a control reaching outside the circle, by its bounds or by text pixels drawn past it | `wear-compose-m3` (scaffolds, `TransformingLazyColumn` padding) |
| `e2e.under-system-bar` | e2e | warn | text or a control drawn under the status or navigation bar | `edge-to-edge` (step 3) |
| `e2e.under-cutout` | e2e | warn | text or a control reaching 4dp or more into the display cutout ([`--cutout`](#display-cutouts-and-edge-to-edge)), in a window that does not ask to be kept clear of it | `edge-to-edge` (display cutouts) |
| `e2e.ime-covers-field` | e2e | error | the keyboard covering the focused text field | `edge-to-edge` (IME) |
| `adaptive.stretched` | adaptive | info | on a window 840 dp or wider, a button over 600 dp or a paragraph over 720 dp wide | `adaptive` (steps 2 and 4) |

The **passive** rules (crash to back) watch the app's events, its main thread and its recomposer as it
runs. The **screen** rules (a11y to adaptive) judge the top activity's window once nothing has been
sent to it for half a second, at most once a second and only when the screen changed, or at once with
`findings {"scan": true}`. Each finding is reported once per rule and subject (a node's label or test
tag, an exception's app frame), as an event:

```json
{"event":"finding","seq":3,"id":"a11y.missing-label","severity":"warn","confidence":"high",
 "summary":"a clickable View (wifi) has no text or content description: a toggle's label beside it must be merged into it (toggleable on the row)",
 "subject":"android.view.View|wifi","rule":"Clickable elements have text or a content description.",
 "doc":"https://developer.android.com/guide/topics/ui/accessibility/apps",
 "evidence":{"cls":"android.view.View","bounds":[105,90,183,162],"resourceId":"wifi"},
 "activity":"com.example.SettingsActivity"}
```

A rule a skill covers carries `"skill":{"id":"wear-compose-m3","section":"…","install":"android skills
add wear-compose-m3"}` in place of `doc`.

```
→ {"cmd":"findings"}                                   every finding so far, the rules on, and next
→ {"cmd":"findings","since":3}                         those after seq 3
→ {"cmd":"findings","scan":true}                       judge the screen now, then answer
→ {"cmd":"findings","enable":"a11y,wear","ignore":"a11y.contrast"}
→ {"cmd":"findings","rules":true}                      every rule, its skill, and whether it is on
→ {"cmd":"findings","clear":true}                      forget what was found (it is reported again)
→ {"cmd":"findings","reset":true}                      every rule off
```

The MCP tools take `findings` and `findingsIgnore` at launch; `simulator_logs` returns the `finding`
events, and `simulator_command` sends `findings`. The clients have `sim.findings(since=…, scan=…)`
(Python) and `sim.findings(since, scan)` (Kotlin).

Times are the simulator's, not a device's: the main-thread rules report the stack, not a frame budget,
and leave out Robolectric instrumenting a class on first use. The contrast reads the screen's own
pixels, so a font the simulator draws differently can move it. Each finding says how sure it is
(`confidence`); an `info` rule is a prompt to look, not a bug.

### Capturing redraws

`capture` records what the screen did between two events, as the frames that changed and what
changed in them, so an agent can answer "did anything redraw after I did X?" without a video, a
guessed `sleep` or an image tool. It runs `start` (any command: a `tap`, `swipe`, `key`, a list of
them, or `"now"`; in a list, `{"wait":{"ms":500}}`, an action's `settleMs` or a gesture still under
way (a swipe, a long press) holds the next action while the capture samples on), then samples the screen every frame of the simulator's clock and keeps a frame
only when its pixels changed, until `until`:

- `"idle"` (the default): nothing changed for `quietMs` (1000), and neither the main looper nor a
  Compose `Recomposer` has work due. Work on another thread that has not yet reached the screen is
  not seen, which is what `quietMs` is for.
- `{"log":{"tag":"Livery","message":"warm"}}`: a logcat line (`regex` in place of `message` for a
  pattern; a bare string matches the message).
- `{"ms":3000}`: a time on the simulator's clock.
- `{"then":[{"tap":{"text":"Back"}}]}`: each action in turn whenever the capture is idle, then
  idle once more; frames after each are marked as following it.
- a list of these, whichever comes first: with `then`, only idle runs the next action, and a
  time or a log line ends the capture, before any action still waiting to run; `maxMs` (15000)
  ends it whatever happens.

```json
{"cmd":"capture","start":{"tap":{"text":"droidcon London 2026"}},"until":"idle","path":"out/open"}
```

`path` is a directory: `frame-000.png` (the screen before `start`), one PNG per changed frame (its
metadata as PNG text, under `capture:frame`), `contact-sheet.png` (the frames in a grid, each
labelled with its number and time on the simulator's clock; a frame that follows input is framed
in blue, one with a swap in red), and `capture.json`, which the command also answers without each
frame's node lists. `threshold` (a fraction of the pixels) and `tolerance` (per channel, 0–255)
leave out small changes; `maxFrames` (200) caps the PNGs; `contactSheet: false`, `columns` and
`thumbWidth` shape the sheet. Further commands wait until the capture ends.

Each frame has its time on both clocks (`uptimeMs` and `sinceStartMs` on the simulator's, `wallMs`
since the start and `wallTime` on the host's, and `clockLagMs`, how far the simulator's clock stood
behind real time as the frame was taken: it stands still through a turn of the main loop, a long
one such as a new screen's first composition included, and catches up after it), `changedPixels` and the changed `region`, `after`
(the action that preceded it) and `afterInput`, and, from the app's semantics (Compose's unmerged
tree with each `testTag`, whether or not the app exposes tags as resource ids, and views' text,
descriptions and ids), what changed since the frame before: nodes `added`, `removed`, `changed`
(content at the same identity) and `moved` (groups that moved by one offset: a scroll, or a list
that jumped). A **swap** is a region whose content changed with no input since the frame before:
text replaced in place, or one node replaced by another over the same bounds, with `within` the
smallest node with a test tag that holds the new one. A scroll is not a swap (nodes are matched by
identity, then by content at an offset), nor is a new screen (most of the nodes at once), nor a
change in the first frame whose semantics changed after an action that acts on the UI (a read, such
as a `screenshot`, is not input).

```json
{
  "stoppedBy": "idle", "frames": 23,
  "clock": {"uptimeMs": 3144, "wallMs": 2319, "driftMs": 1, "lagStartMs": 833, "lagEndMs": 9, "ratio": 1},
  "actions": [{"action": "tap {\"text\":\"droidcon London 2026\"}", "sinceStartMs": 0, "tookMs": 0, "tookWallMs": 113}],
  "swaps": [{"kind": "replaced", "frame": 22, "sinceStartMs": 1334,
    "before": {"text": "Bookmarked Sessions", "bounds": [24, 24, 272, 60]},
    "after": {"text": "Bookmarked", "bounds": [24, 24, 227, 72]},
    "within": {"testTag": "livery:section:bookmarks", "bounds": [24, 24, 516, 216]}}],
  "trace": [{"name": "redraw:load-design", "thread": "DefaultDispatcher-worker-1",
    "beginMs": 240, "endMs": 1273, "beginFrame": 1, "endFrame": 21}],
  "frameList": [
    {"index": 1, "sinceStartMs": 240, "wallMs": 364, "afterInput": true, "screenChanged": true, "added": 13, "removed": 3},
    {"index": 22, "sinceStartMs": 1334, "wallMs": 1335, "afterInput": false, "swaps": 1,
      "moved": [{"by": [0, 96], "nodes": 10}]}
  ]
}
```

`trace` holds the app's `android.os.Trace` sections (`androidx.tracing`'s too) that began during the
capture, with the thread, both clocks and the frames each began and ended at; each frame lists the
sections that began since the one before. The framework's and Compose's own sections are left out
unless `trace:"all"`; a prefix keeps only the sections it starts, and `false` none. `clock` compares
the two over the whole capture: `uptimeMs` and `wallMs` differ by the lags at either end
(`lagStartMs` here is a capture sent while the app was still busy launching), and `driftMs` is how
far the simulator's clock ran ahead of real time besides, about 0 as
[the main looper's clock](#alarms-jobs-and-downloads) keeps to real time; `ratio` is real time and
drift over real time. `screenrecord` records a
video at a steady rate for a person to watch; `capture` with `"until":{"ms":…}` and `"start":"now"`
is its frames-that-changed counterpart. [`samples/redraw`](../samples/redraw/README.md) is an app to
try it on.

### Vision deficiencies

`screenshot` with `vision` returns the screen as someone with a colour-vision deficiency or blurred
vision sees it, as Chrome DevTools' **Rendering → Emulate vision deficiencies** shows a page. Only
the image is filtered; the app, its configuration and its accessibility tree are unchanged:

```
→ {"cmd":"screenshot","vision":"deuteranopia","path":"deuteranopia.png"}
← {"ok":true,"result":{"width":540,"height":960,"vision":"deuteranopia","path":"deuteranopia.png"}}
```

| `vision` | Who | Model |
| --- | --- | --- |
| `deuteranopia` | no green cones, the commonest (about 1 man in 20 has deuteranomaly or deuteranopia) | Machado, Oliveira & Fernandes 2009, full severity, in linear RGB (Chromium's matrices) |
| `protanopia` | no red cones: reds also darken | the same |
| `tritanopia` | no blue cones (rare) | the same |
| `achromatopsia` | no colour at all | Rec. 709 luminance |
| `blurred` | low acuity | a three-pass box blur, about Gaussian, of `radius` pixels (default 2 dp) |

![The adaptive sample's Photos tab: as drawn, then deuteranopia, protanopia, tritanopia, achromatopsia and blurred](design/evidence/vision-filters/photos-tab.png)

The MCP `simulator_screenshot` tool takes `vision` (and `radius`) too, and a scenario takes one as
a named snapshot, `- snapshot: { name: protan, vision: protanopia }` (`radius` beside it for
`blurred`), which a hosted scenario returns with its other snapshots. Use it beside
the [`a11y.contrast` finding](#runtime-findings---findings): contrast catches text too faint for
everyone, `vision` catches state that only colour carries (a red error field, a green "online"
dot, a chart's series).

### Privacy and Data Safety audit (`android-simulator privacy`, `--privacy-canaries`)

Opt-in. `--privacy-canaries` (or a `privacy` section in `--state`) seeds the simulated device with
unique, marked fake values — account email and name, phone number, precise location, contacts,
Android ID, Advertising ID, IMEI, clipboard text, and a file in shared storage — turns on network
inspection, logs sensitive API reads with calling stacks, and scans outgoing HTTP requests (URL,
headers, body, including gzip), Firebase/Ads SDK telemetry, written files, logcat lines, and
inter-app intents for those canaries in raw, URL-encoded, Base64, Base64URL, SHA-256, SHA-1, and
MD5 forms.

Each sensitive API access and egress hit is attributed to an SDK using a package-prefix table
enriched with Maven coordinates discovered in the APK (`META-INF/*.version`, `*.kotlin_module`,
`pom.properties`, `firebase-*.properties`), and emitted as a `privacy` event (`kind`: `access`,
`egress`, or `tracker`).

```sh
android-simulator privacy app.apk \
  --out build/simulator-privacy \
  --consent-label "Accept" \
  --declared play-data-safety.csv
```

- `--consent-label <label>` runs `noTrackingBeforeConsent`: fails (exit 1) if any request to a
  known tracker host or any canary egress leaves before `<label>` is tapped, then taps `<label>`
  and continues auditing post-consent behaviour.
- `--declared <csv|json>` compares observed egress against a Play Console Data Safety CSV export
  (or simple CSV/JSON) and fails (exit 1) when sent data types are not declared.
- Writes `privacy-report.json` and `privacy-report.html` grouped by Play Data Safety category and
  by SDK, with an explicit **What Was Not Observed** section noting native code, WebViews, custom
  encryption, and unexercised code paths.

In a `--scenario` file, `noTrackingBeforeConsent: "Accept"` (or `{ label: "Accept", allowHosts: […],
extraTrackerHosts: […] }`) asserts no tracking occurred before tapping the consent button; in
`android-simulator check`, `--only noTrackingBeforeConsent` runs the same check. Over the control
channel:

```
→ {"cmd":"privacy","scan":true}                        scan logs/files/sockets and return snapshot
→ {"cmd":"privacy","canaries":true}                    seed default canaries and start auditing
→ {"cmd":"privacy","consentGranted":true,"consentLabel":"Accept"}
→ {"cmd":"privacy","clear":true}                       clear recorded accesses and egress hits
```

### Scenarios

`--scenario <file>` runs steps over the control channel with no client, writes `report.json` (and
any snapshots) to `--report-dir` (default `build/compose-previews/scenario/<name>`), and exits 2
when a step fails. At the first failed step it also writes the simulator's threads beside them,
`threads-step<N>.txt` (`threads-boot.txt` when the app never says it is ready), and that step's
`threads` names the file: each JVM's Java threads and their locks (`jcmd Thread.print`), and their
native frames (`gdb`, where it is installed and may attach), so a hang says where it is stuck. The watch face steps are [below](#wear-system-ui);
a phone app's flow reads like the Python client's, and a fixture's peer plays the device:

```yaml
# beside MeshCore's fixture (samples/scenarios/meshcore/pair_companion.yaml takes it from --state)
name: meshcore-pair-companion
state: ../fixtures/companion.yaml          # fixtures, relative to this file
groups:
  open-ble-scanner:
    - tap: BLE
    - tap: { label: Grant permission, optional: true }
steps:
  - permissions: { policy: grant }
  - include: open-ble-scanner
  - waitFor: { label: MeshCore-SIM1, timeoutMs: 30000 }
  - tap: Connect
  - waitFor: { label: SimNode, timeoutMs: 40000 }
  - waitFor: Alice
    snapshot: connected
    expect:
      shown: [SimNode, Alice]
      events.contains: { event: gatt, op: write }
```

- **A step** is a control command (`{cmd: wait, until: still}`), a shorthand naming one
  (`permissions`, `bluetooth`, `usb`, `peer`, `location`, `network`, `battery`, `notification`,
  …), or one of the steps below, with `device` (and `display`) to aim it, then `snapshot` and
  `expect`.
- **Labels** follow the clients' rules: a node's text, else its content description, else a text
  or description containing it. `tap: Connect` taps the first match and waits for the screen to
  settle; `tap: { label: Connect, index: -1 }` taps the last (a card's button after its title of
  the same text), `optional: true` does nothing when the label isn't shown, and `settle: false`
  doesn't wait. A tap waits (up to 10 s) while its node is covered: `find` and `tap` report
  `coveredBy`, the clickable node drawn over its centre, such as a WebView's loading overlay still
  up although the page's nodes are already listed. A selector (`{ resourceId: username }`, `text`, `desc`, `textContains`,
  `descContains`, `cls`, `clickable`) stands in for a label anywhere. A `tap` with a point or a
  selector and none of those keys is the `tap` command, as before.
- **`waitFor`** polls, letting the app run half a second between looks, until a label is shown
  (`waitFor: SimNode`), or gone (`{ label: Connecting, gone: true }`), or an event has come
  (`{ event: gatt, op: write }`: its other keys must match; `new: true` counts only events after
  the step started). `timeoutMs` defaults to 20 s; a failure says what the screen shows. The step's
  result (the nodes, or the event) is `last` for `expect`.
- **`expect`** without a `status.` key never asks for `watchface status`: `shown` / `notShown`
  (a label, a selector or a list), `appErrors` (the app's `error` events, Google Play services'
  startup service intents left out, matched like any value: `0`, `"< 2"`), `info.<path>` (the
  `info` command: `info.activity`), `last.<path>` and `events.contains`.
- **`browser`** works the page in the launch's [browser mode](#the-browser---browser): `url`,
  `cancel` and `answer` go to the `browser` command (in `script`, `url` answers the page with the
  redirect, `rcha://auth-callback?code=…`); `fill: <element>, value: …` and `click: <element>`
  fill and click, in `host` through the CLI's browser command (a CSS selector, or `text=Log in`)
  and in `device` as taps and text on the device's browser screen (a label or selector); `op`
  passes any `host` operation through; `waitFor: open` (or `{ op: return }`) waits for that
  `browser` event. A scenario runs with `--browser none` unless it (`browser: device`), a fixture's
  `launch` or the command line asks for a mode.
- **`include`** inlines steps: a group of the file's `groups`, another scenario file's `steps`
  (relative to this one), `{ file: common.yaml, group: sign-in }`, or a list. A `device` beside it
  aims each included step that names none. A cycle is an error.
- **Setup keys**: `state` adds `--state` fixtures (before the command line's), and `launch` sets
  flags as a fixture's `launch` does (`browser` is short for `launch: { browser: … }`). The command
  line wins over the scenario, and the scenario over its fixtures.
- **`matrix`** runs the scenario once per combination, each in a launch of its own with its report
  in `<report-dir>/<cell>` (`phone-de-DE-1.3-dark`), and writes `<report-dir>/report.json` listing
  the cells; it exits 2 if any failed.

  ```yaml
  matrix:
    device: [phone, tablet]       # --device
    locale: [en-US, de-DE]        # the qualifiers command, once the app is up: +de-rDE
    fontScale: [1.0, 1.3]         # --font-scale
    theme: [light, dark]          # the qualifiers command: +notnight / +night
  ```

  `device` and `fontScale` are launch flags, so the app starts with them; `locale` and `theme` are
  configuration changes made once the app is ready, as a person changing them in Settings, since
  `--qualifiers` are the display's. A matrix axis can't also be given on the command line.
- **Recording (`--record <scenario.yaml>`)**: records a desktop window session, a `--control stdio`
  session, or a hosted viewer session (the viewer's **Record scenario** button) into a replayable
  scenario YAML:
  - taps resolve from the hit node's `resourceId` → `text` → `desc` (adding `index` when ambiguous),
    falling back to coordinates only when no node carries a selector;
  - consecutive typed characters coalesce into a single `text` step, `BACK` becomes `back: true`,
    swipes/scrolls before a newly visible target collapse into `scrollTo`, and device commands
    (`permissions`, `network`, `location`, `clock`, …) are emitted as shorthand steps;
  - screen transitions insert `waitFor: { screen: <fingerprint> }` using `info.screenFingerprint`
    (a structural hash of the visible hierarchy with dynamic text and repeated list lengths masked);
  - any starting `--state` is written alongside as `<name>.state.yaml` and referenced via `state:`.
- **Session recordings (`.rcrec`)**: while a hosted viewer records a scenario, the service also
  records the session as an [RC stream recording](https://github.com/yschimke/rc-players/blob/main/docs/design/RC_STREAM_RECORDING.md),
  which the viewer saves as `<app>.rcrec` when the recording stops
  (`GET /api/simulator/v1/sessions/{id}/recordings/{recording}.rcrec`, with the session's secret,
  until the session ends). Each device's screen is a track, a version each time it draws a new frame,
  as a [Remote Compose document](design/SIMULATOR_DISPLAY_LISTS.md#experimental-remote-compose), with
  the images it names. What the viewer did is in it as input records
  (taps, touches, swipes, scrolls, rotary, keys and text, with typed text withheld: only its length),
  so a player shows what went on. They don't drive a replay: the recorded scenario goes in as assets
  (`android-simulator:scenario/<name>.yaml`, and `android-simulator:state/<name>.state.yaml`), and
  `--scenario <file>.rcrec` (and `scenario export`) unpacks them and replays the scenario's
  selectors.
- <a id="golden-screenshots"></a>**Golden screenshots (`frame.matchesGolden`)**: compares the
  step's frame with a PNG checked in beside the scenario, as Playwright's `toHaveScreenshot` and
  Paparazzi do:

  ```yaml
  goldens: goldens/checkout          # optional; default goldens/<name> beside this file
  steps:
    - waitFor: Order placed
      snapshot: confirmation
      expect:
        frame.matchesGolden: confirmation   # goldens/checkout/confirmation.png
    - tap: Details
      expect:
        frame.matchesGolden:
          name: details                     # defaults to the step's snapshot
          tolerance: 8                      # per channel, 0-255, still the same pixel
          maxDiffRatio: 0.001               # share of pixels that may differ
          maxDiffPixels: 20                 # or a count; whichever allows more
          mask: [{ x: 0, y: 0, width: 1080, height: 63 }]   # the status bar's clock
  ```

  A golden that is missing is written from the run and the step **fails**, so a first run in CI
  can't pass by recording; check it in. `--update-goldens` rewrites every golden from the run and
  passes. A mismatch writes `goldens/<name>.diff.png` (the golden greyed, each differing pixel
  magenta, masks blue) and `goldens/<name>.golden.png` to the report directory, and the assertion's
  `actual` gives `diffPixels`, `diffRatio` and `maxChannelDelta`; a size change always fails. Under
  `matrix` each cell keeps its goldens in a subdirectory of its name (`phone-de-DE-1.3-dark/`).
  Rendering is Robolectric's on the host, so goldens are reproducible across runs on one host
  and JDK, but keep them per OS (or a small `tolerance`) if CI and laptops differ. A hosted
  session's scenarios read no files and fail the assertion.
- **Crash matching (`expect.crash`)**: `expect: { crash: { exception: IllegalStateException,
  frame: "com.example.CartViewModel.checkout" } }` passes when the run raises an `error` event whose
  exception class (simple or full name, including causes) and stack frame match; `crash: false`
  asserts no app crash occurred.
- **Exporting to `androidTest`**:
  `android-simulator scenario export --to compose-test|espresso [--package <pkg>] [--class <Name>] [--activity <fqcn>] [-o <file>] <scenario.yaml>`
  emits a Kotlin JUnit4 `androidTest` (`onNodeWithTag`/`onNodeWithText` for Compose,
  `withId`/`withText` for Espresso, `waitUntil`/`waitForIdle` for waits) that runs under
  `--instrument` and on a real device.
- **Bug report → repro → PR flow**:
  1. Reproduce the bug interactively (`--record repro.yaml`) or over `--control stdio`.
  2. Replay headless (`--scenario repro.yaml`) to confirm the `expect.crash` signature matches the
     ticket's stack trace.
  3. Minimise the step list (`ScenarioShrinker`) and export to an `androidTest`
     (`android-simulator scenario export --to compose-test repro.yaml -o ...`).
  4. Verify the exported test fails under `--instrument` before the fix and passes after the fix,
     then commit scenario + fixture + test in the PR.

### Golden screenshots of many screens (`shots`)

A [scenario's golden](#golden-screenshots) checks one frame of a flow. `android-simulator shots`
checks a matrix: each screen of an app, alone, in each of a list of configurations. A screen is an
activity (with extras) or one `@Preview` function.

```yaml
# shots.yaml
apk: app/build/outputs/apk/debug/app-debug.apk   # or --apk
clock: "2026-06-01T09:30:00Z"     # the wall clock of every frame; default 2026-01-01T12:00:00Z
timeZone: UTC                     # default
configs:                          # default: one, `default`, the simulator's own display
  phone:
    widthDp: 411
    heightDp: 914
    densityDpi: 420
  german-large:
    widthDp: 360
    heightDp: 640
    densityDpi: 320
    locale: de-DE
    night: true
    fontScale: 1.5
shots:
  - name: settings
    activity: .SettingsActivity
  - name: settings-faulty
    title: Settings, with faults  # the frame's title in index.json; default the name
    activity: .SettingsActivity
    extras:
      faulty: true
  - name: conferences
    preview: com.example.MainActivityKt.ConferencesPreview
    configs: [phone]              # default: every configuration
    mask: [{ x: 0, y: 0, width: 1080, height: 63 }]
```

```sh
android-simulator shots shots.yaml --update-goldens   # record
android-simulator shots shots.yaml                    # compare; exit 0, or 2 on a difference
android-simulator shots shots.yaml --repeat 3         # and fail a frame that differs between runs
```

- **A shot** has a `name`, and an `activity` (`.Name` or fully qualified, with `extras`) or a
  `preview`: a `@Preview` function as `<file class>.<function>`, private ones too, shown by
  Compose's `androidx.compose.ui.tooling.PreviewActivity`. That activity is in the app when it has
  `debugImplementation("androidx.compose.ui:ui-tooling")`. It calls the function and nothing more:
  the annotation's `widthDp`, `showBackground`, `uiMode`, `locale` and `fontScale` are not read, so
  the frame is the whole display in the shot's configuration.
- **A configuration** has `widthDp`, `heightDp`, `densityDpi`, `locale` (a BCP-47 tag), `night`
  and `fontScale`, each optional. The app is started once per configuration. One with a size or
  density is a display of its own, in place of the form factor's. One with only a `locale`, `night`
  or `fontScale` keeps the form factor's display and changes that: a watch app's German
  configuration is still the round watch. `qualifiers` gives the launch's `--qualifiers` as they
  are, for a display the fields cannot say (`w227dp-h227dp-round-watch-xhdpi`); `locale`, `night`
  and `fontScale` apply over it.
- **Goldens** are `<goldens>/<backend>/<config>/<shot>.png` (`goldens`: the manifest's, default
  `goldens/` beside it, or `--goldens`). They are compared as a scenario's are: a shot takes
  `tolerance`, `maxDiffRatio`, `maxDiffPixels` and `mask`, a missing golden is recorded and the
  shot **fails**, and `--update-goldens` writes them all. The backend is in the path because two
  backends do not draw the same pixels.
- **`--backend aglose`** draws on [aglose's apksim](#apksim-the-default-on-linux-and-macs) instead of this
  simulator (`robolectric`), in every configuration that `--backend aglose` can launch: a size
  needs both `widthDp` and `heightDp`. It needs a build of apksim that can stop its clock, or
  `clock: host`. There `settleMs` is waited, not skipped.
- **Output** (`--out`, default `build/shots`): `<config>.<shot>.png`, `report.json` (each shot's
  `status`, `detail`, `sha256`, golden and diff), `index.json` (the frames in order, the format
  `.github/web-preview/web_preview.py` compares for the `UI previews` comment), a mismatch's
  `diff/<config>/goldens/<shot>.diff.png`, and each simulator's log in `logs/`.
- `--only <shot,...>` and `--config <name,...>` narrow a run; flags after `--` go to each simulator
  launch (`-- --java <JDK 21> --sdk 36`).

**Each frame is taken the same way**, so that the same APK gives the same bytes:

1. The clock is set to the manifest's `clock` and stopped ([`clock`](#the-control-channel),
   `frozen`), from before `Application.onCreate()` and again before each shot. A date on screen
   does not change from one day to the next. `clock: host` leaves the host's time.
2. Animations are off (`animator_duration_scale`, `transition_animation_scale` and
   `window_animation_scale` at 0), unless the manifest or a configuration says `animations: true`.
   An animation that never ends, an indeterminate progress indicator, is then drawn at one frame.
3. The app is force-stopped and the screen started, so no shot sees another's state.
4. When the screen is still (`wait`, `until: still`), the device's clock is moved on by `settleMs`
   (default 3000; the manifest's or a shot's), which runs what the framework draws from elapsed
   time to its end: a list's scrollbar has faded out. The frame is taken when the screen is still
   again.

`--repeat <n>` is the check that this worked: everything is drawn `n` times, each time in a newly
started simulator, and a shot whose PNG differs in any byte is `unstable`, its other frame kept as
`<config>.<shot>.run<n>.png`. What it cannot make the same is a blinking text cursor, which follows
the simulator's uptime: a screen that opens with focus in a text field needs a `mask` over it.

Everything `shots` does to the running app is a [control channel](#the-control-channel) command
(`settings`, `clock`, `startActivity`, `wait`, `screenshot`); a backend only starts the app in a
configuration. A backend that has no `clock`, `settings` or `wait` still draws: `shots` warns once
that its frames may differ between runs.

### Home screen and widgets

The home screen is an activity in the app's process, as nothing else could host the app's widgets
there, but it reports its lifecycle to an `Application` of its own. Going home therefore stops the
app's last activity as a launcher in another process would, so `ActivityLifecycleCallbacks`,
`ProcessLifecycleOwner` and the app's own foreground checks see the app go to the background.

`launch --launcher` puts a home screen under the app, as a phone's launcher sits under every app,
so the app can be left and returned to and its **app widgets** placed, sized, updated and tapped
the way a device's launcher does it. `--widget <provider>` (repeatable; implies `--launcher`)
starts with one placed: the app starts once, then the home screen comes forward with the widget.

![The app, HOME, the icon tapped (the same task comes back), and the icon's shortcuts](design/evidence/simulator-launch/launcher-home.png)

**The home screen** is an activity of the simulator's (`PhoneHome`), plain `android.view` with no
Compose, since the app's Compose is the only one on the sandbox's class path. It sits at the
bottom of the default display's back stack, and `Navigator` moves between it and the app as the
system does:

- `home` or `key HOME` stops the app's top activity (`onPause`, `onStop`) and shows the home
  screen; nothing is destroyed. Back from the app's root also lands there (`empty` follows).
- Tapping the app's icon (or `launch`) brings its task forward (`onRestart`, `onResume`) when it
  runs that activity at its root, else starts it. Any activity started while the home screen
  shows (a widget's click, a shortcut) goes into the app's task, over the home screen.
- `forceStop` and `CLEAR_TASK` leave the home screen alone. `am start -c
  android.intent.category.HOME` and `input keyevent HOME` go home too.

The grid follows the display: cells of 72dp, 8dp apart (the preview runtime's launcher grid, so a
4×2 widget is 312×152dp in a `@Preview` and here), as many as fit — 4×6 on the default 360×640dp
phone, 5×9 on the `phone` preset, 7×3 turned to landscape — centred. The app's launchable
activities (`<activity-alias>`es included) are icons on the bottom row and in the drawer (`drawer`,
the Apps handle, or a swipe up). A resize, rotation or fold re-flows it (`home` `reflowed` event):
what no longer fits moves, and a widget that has to shrink is told its new size.

**Shortcuts.** A long press on an icon (or `shortcuts` `open`) shows the activity's static
shortcuts (`android.app.shortcuts` metadata, parsed through the app's resources) and its dynamic
ones (`ShortcutManager`), then Widgets when the app has any. Opening one starts its intents with
`NEW_TASK | CLEAR_TASK` on the first. A shortcut the app pins with `requestPinShortcut` becomes an
icon on the home screen (`shortcut` `pinned` event); Robolectric's `ShortcutManager` pins it
without a confirm sheet.

**Widgets.** The app's providers come from its manifest: receivers handling `APPWIDGET_UPDATE`
with `android.appwidget.provider` metadata, the `<appwidget-provider>` XML parsed through the
app's resources into an `AppWidgetProviderInfo` (sizes, target cells, resize limits and mode,
category, features, configure activity, preview, description, update period). `:simulator-host`
replaces Robolectric's `AppWidgetManager` shadow, so `getAppWidgetIds`, `getAppWidgetInfo`,
`getAppWidgetOptions`, `updateAppWidget`, `partiallyUpdateAppWidget`,
`notifyAppWidgetViewDataChanged`, `requestPinAppWidget` and `setWidgetPreview` answer from the
home screen's widgets, as `AppWidgetService` does on a device. Adding one does what the system and
a launcher do between them:

1. **Bind** a new id (`widget` `bound` event), with the size options it will get.
2. **Broadcast** `APPWIDGET_ENABLED` for a provider's first widget, then `APPWIDGET_UPDATE`,
   through `Navigator` to the app's own receiver; Glance's `GlanceAppWidgetReceiver` takes the
   same path.
3. **Configure**, if the provider has a configure activity: it starts over the home screen for a
   result with `EXTRA_APPWIDGET_ID`. `RESULT_OK` places the widget, anything else removes it
   (`APPWIDGET_DELETED`, then `APPWIDGET_DISABLED` for the last). `WIDGET_FEATURE_CONFIGURATION_OPTIONAL`
   skips it unless `"configure":true`; `reconfigure` (or Settings on the resize frame) re-runs it
   for a `WIDGET_FEATURE_RECONFIGURABLE` widget.
4. **Size** it: `APPWIDGET_OPTIONS_CHANGED` with `OPTION_APPWIDGET_MIN_WIDTH` / `MAX_WIDTH` /
   `MIN_HEIGHT` / `MAX_HEIGHT` and `OPTION_APPWIDGET_SIZES`, the size it is drawn at, so a
   responsive `RemoteViews(Map<SizeF, RemoteViews>)` picks its layout.
5. **Draw** what the app passes to `updateAppWidget` in an `AppWidgetHostView` on the grid —
   the framework's own, not Robolectric's shadow of it, so layouts are picked by size, partial
   updates merge, and errors show the error view — and redraw on every update (`widget`
   `updated` event with the layout, whether it was partial, the update count and a `reason`).

The span is `targetCellWidth` × `targetCellHeight` when set, else the fewest cells that hold
`minWidth` / `minHeight` (a launcher never gives a widget less than its minimum); `resize` stays
within `minResize*` (rounded up the same way) and `maxResize*` (the cells that fit in it) along
the axes `resizeMode` allows. `widget
update` sends `APPWIDGET_UPDATE`, as a launcher refresh does; `updatePeriodMillis` ticks follow the
simulated clock (at least 30 minutes, as the system clamps it). An update's `reason` is the home
screen's last prompt to that widget within ten simulated seconds (`bind`, `update`, `options`,
`click`, `configure`), else `app`: the app updating on its own, from a worker, a broadcast or its
UI. It is a best guess; the system does not say.

![The picker, a widget placed from it, its resize frame, and resized by its handle](design/evidence/simulator-launch/launcher-widget-resize.png)

**Taps.** The home screen installs the interaction handler a launcher does, so a view's
`setOnClickPendingIntent`, a compound button's `setOnCheckedChangeResponse` (with
`EXTRA_CHECKED`), and a collection row's fill-in intent under the list's
`setPendingIntentTemplate` are sent as the system sends them, through `Navigator`: an activity
onto the app's task, a broadcast to runtime and manifest receivers, a service started (`widget`
`clicked` event, with the intent). Glance's actions are this underneath: `actionRunCallback`
reaches Glance's `ActionCallbackBroadcastReceiver`, the callback runs, and the `update()` it calls
recomposes the widget in a Glance session worker (WorkManager) and arrives as an `updated` event
with reason `click`.

![A Glance widget's actionRunCallback counting taps](design/evidence/simulator-launch/launcher-glance-callback.png)

**Collections.** For `setRemoteAdapter` with a `RemoteViewsService`, the service is bound through
`Navigator` (a `service` `bound` event) and its `RemoteViewsFactory` driven in-process:
`onDataSetChanged`, `getCount`, `getViewAt`, each row flagged as a collection child and wrapped as
the device's adapter wraps it, so the template click finds the row's fill-in intent.
`notifyAppWidgetViewDataChanged` reloads it (`dataChanged` event). `RemoteCollectionItems` (and
Glance's lazy lists, which use them) need no service and just inflate.

![A collection widget: configure, a row toggled, the list scrolled, the title opening the app](design/evidence/simulator-launch/launcher-collection.png)

**The Widgets panel.** For a person, the `widgets` [control panel](#control-panels) does this without
commands: choose one of the app's widgets and **Add** it (its configure activity opens first when it
has one), then choose a placed widget to change its width and height within the spans it allows,
open its settings again (**Configure**, for a `WIDGET_FEATURE_RECONFIGURABLE` widget), **Update** or
**Remove** it. A widget with no room to grow where it is moves to the first place that has, where
`widget resize` refuses; a change there is no room for says so in the panel's first line.

![The Widgets panel, the home screen's widgets, and one's settings opened with Configure](design/evidence/widgets-panel/panel.png)

**The picker and pinning.** `picker` (or Widgets in the wallpaper's or an icon's long-press menu)
lists the providers with label, span, description and preview: the generated preview the app set
with `setWidgetPreview` (API 35), else its `previewLayout` inflated, else its `previewImage`, else
the app's icon, as Launcher3 picks. A long press on a preview places the widget. The app's
`requestPinAppWidget` brings the home screen forward with a confirm sheet (`widget`
`pinRequested` event); `widget` `pin` with `"answer":"accept"` (or tapping Add) places the widget
and sends the success callback with `EXTRA_APPWIDGET_ID` filled in, `"reject"` drops it.

![requestPinAppWidget's sheet, the widget pinned, the drawer, and the grid re-flowed in landscape](design/evidence/simulator-launch/launcher-pin-drawer.png)

`hierarchy`, `find` and `tap` see the home screen's views, each with a `sim:id/…` resource id:
`icon`, `shortcut_icon`, `drawer_handle`, `drawer`, `drawer_icon`, `shortcuts`, `shortcut`,
`shortcut_widgets`, `home_menu`, `home_widgets`, `widget` (its description names the widget, id
and span), `widget_resize`, `widget_resize_handle` (the corner; `widget_resize_right` and `widget_resize_bottom` drag one edge, as Launcher3's edge handles do), `widget_remove`, `widget_reconfigure`,
`picker`, `picker_preview`, `pin_sheet`, `pin_accept`, `pin_reject`. A widget's own views appear
under its `widget`, with their text, so `{"cmd":"tap","text":"+1"}` taps a widget's button.

```
→ {"cmd":"home"}
→ {"cmd":"widget","action":"add","provider":"TaskListWidgetReceiver"}
← {"event":"widget","state":"configuring","widgetId":1,"configure":"…TaskListConfigureActivity"}
→ {"cmd":"tap","textContains":"work"}
← {"event":"widget","state":"configured","widgetId":1,"spanX":3,"spanY":3,…}
→ {"cmd":"tap","textContains":"Work task 2"}
← {"event":"widget","state":"clicked","widgetId":1,"sent":{"kind":"broadcast",…}}
← {"event":"widget","state":"updated","widgetId":1,"partial":true,"reason":"click",…}
→ {"cmd":"widget","action":"resize","widgetId":1,"spanX":4,"spanY":4}
```

`id` is the command's own, so a widget is `widgetId` and a shortcut `shortcutId`. The home screen
belongs to the default display: a secondary display gets no launcher.

### Another launcher as the home screen

`--home <launcher.apk>` makes a launcher APK the phone's home screen, in place of the simulator's
own (`--launcher`, which it does not combine with). The launcher is one more app on the device
([several apps on one device](#several-apps-on-one-device)), in a simulator JVM of its own, as a
launcher runs in a process of its own:

```
android-simulator notes.apk --home kiss-launcher.apk --control stdio
android-simulator --home kiss-launcher.apk        # boots to the launcher
```

- **HOME** goes to it: `key HOME`, the navigation bar's home, the `home` command, `startActivity`
  of `CATEGORY_HOME` (an app's or the command's), and `am start -c android.intent.category.HOME`.
  The launcher comes on screen and its `HOME` activity is started with `NEW_TASK`; a launcher
  declares it `singleTask`, so pressed again it hears `onNewIntent`, as on a device. The app goes
  to the background as with any other app coming forward (`foreground` events).
- **Back from an app's root** finishes it and brings the launcher forward, as the system shows the
  home screen under the app's task. Finishing the launcher's own home activity starts it again.
- **The device's apps** are the launcher's to list and open. `PackageManager` holds every app's
  manifest (`queryIntentActivities` for `MAIN` / `LAUNCHER`), and `LauncherApps` answers from it:
  `getActivityList`, `resolveActivity`, `isPackageEnabled`, `isActivityEnabled`,
  `startMainActivity`, `getProfiles` and `getLauncherUserInfo` (Robolectric's shadow lists only
  what a test added and starts nothing), and `hasShortcutHostPermission` is true for the launcher. Each
  app tells the others its label and its launcher icons, drawn from its own resources, so
  `loadLabel`, `loadIcon`, `getActivityIcon` and `LauncherActivityInfo.getLabel` / `getIcon` show
  them as on a device. Opening one brings that app on screen.
- **The HOME role** is the launcher's: `RoleManager.isRoleHeld(ROLE_HOME)` is true in it, and
  `getRoleHolders(ROLE_HOME)` names it in every app. A role request
  (`createRequestRoleIntent`) is answered `RESULT_OK` for a role the app holds and
  `RESULT_CANCELED` otherwise. `android.settings.HOME_SETTINGS` and
  `MANAGE_DEFAULT_APPS_SETTINGS` are reported as `systemUi` events and cancelled.
- **The wallpaper** shows through any window that asks for it (`android:windowShowWallpaper`,
  `FLAG_SHOW_WALLPAPER`), as it does behind a launcher's translucent window: the image set with
  `WallpaperManager.setBitmap`, else the simulator home screen's gradient.
- The status bar, shade and navigation bar are each app's, as with `--launcher`.

Checked with six launchers from F-Droid, each as `--home` beside Fossify Notes: HOME brings the
launcher forward, its app list shows Notes with its own label and icon, tapping it brings Notes on
screen, and Back from Notes' root returns to the launcher.

| Launcher | Version | UI | Where it lists apps |
| --- | --- | --- | --- |
| KISS (`fr.neamar.kiss`) | 3.28.1 | views | the launcher button, and search |
| Fossify Launcher (`org.fossify.home`) | 1.10.0 | views | drawer (swipe up) |
| Olauncher (`app.olauncher`) | v6.10.27 | views | drawer (swipe up) |
| Discreet Launcher (`com.vincent_falzon.discreetlauncher`) | v7.8.4 | views | drawer (swipe up) |
| TinyBit Launcher (`rocks.tbog.tblauncher`) | 43 | views | the grid button |
| Kvaesitso (`de.mm20.launcher2.release`) | 2026091500 | Compose | search |

Each found a gap in the simulator or in Robolectric, now filled: a default keyboard in
`Settings.Secure` (KISS), a display mode (Olauncher), the HOME role (Fossify), core library
desugaring's `java.util` access and binds made inside a service's `onCreate` (TinyBit), the primary
storage volume, an unlocked user and the battery's properties (Kvaesitso), and `LauncherApps`
itself (all of them).

What a launcher does that is not yet simulated: **hosting another app's widgets** (its
`AppWidgetHost` binds widgets this process's `AppWidgetManager` knows; the providers' code runs in
their own apps), **another app's shortcuts** through `LauncherApps.getShortcuts`, live wallpapers,
and `--home` on a watch (a Wear launcher is the watch's system UI, `--launcher`). The Robolectric
gaps a launcher ran into, and how the simulator covers each, are in
[`design/ROBOLECTRIC_UPSTREAM.md`](design/ROBOLECTRIC_UPSTREAM.md).

### Status bar and notification shade

On a phone, `--launcher` also brings the system UI over every app: a **status bar** along the top
of the default display, the **notification shade** pulled down from it, and a **heads-up** card for
a notification that interrupts. Each is a window of its own above the app's (`PhoneSystemUi`), as
SystemUI's are, so screenshots show it and it takes touches over whatever is on screen.

![App under the status bar, heads-up, shade, inline reply, replied, expanded picture, tap opened the app, home in airplane mode at 12%](design/evidence/simulator-launch/phone-shade.png)

**The status bar** shows the clock, an icon per notification, Wi-Fi, mobile signal or airplane mode,
and the battery (low and charging drawn as such), from the same state the `network`, `wifi` and
`battery` commands set. Robolectric's own status bar inset is switched on with it, so the app is
laid out below the bar (`WindowInsets` report it), or under it when it draws edge to edge. The bar
takes the window's status bar colour when the app is laid out below it, light or dark icons as the
app asked (`APPEARANCE_LIGHT_STATUS_BARS`), and hides, taking no touches, while the app hides it.
The home screen draws its wallpaper under it.

**The shade** opens with a swipe down from the bar or `notifications {"op":"open"}`: the clock,
quick settings tiles (Internet, mobile data, airplane mode, battery) and each notification the app
has showing, interrupting ones first and newest first. Each is inflated from its own `RemoteViews`,
as the preview renderer in `runtimes/notification` does: `createContentView()` collapsed,
`createBigContentView()` expanded (the top one starts expanded), measured at the heights SystemUI
gives them, so the platform's templates (`MessagingStyle`, `BigPictureStyle`, progress, actions)
and an app's custom views draw as on a device. The template's expand button toggles one. A group
shows its children, not the summary.

- a tap on a notification sends its content intent (auto-cancel honored); an activity it starts
  closes the shade, as on a device;
- its action buttons press the action; a reply action opens an inline reply field under it, with
  the input's label and the app's suggested replies, and send fills the `RemoteInput`;
- a sideways swipe dismisses it (an ongoing one springs back), and "Clear all" dismisses every one
  it shows that a person could;
- Back, HOME, a swipe up, or a tap below the list closes the shade.

A **media player** stands in for a player's `MediaStyle` notification (platform or AndroidX),
under the tiles as Android 13+ shows it: its art (the large icon) behind the title and artist, and
its actions as the player's buttons, the compact ones first. A button sends that action, as a
press in the template would; a tap opens its content intent. It is drawn from the notification,
not a `MediaSession`: Robolectric's sessions are stubs, so a controller has no metadata or playback
state to read, and the player follows the notification as the app posts it again. Ids:
`media_player` (the key), `media_title`, `media_action` (`<key>/<index>`). The sample's
`NotificationDemoReceiver` posts one with the action `com.example.sampleandroid.POST_MEDIA`.

![A player in the shade; Pause and Next pressed, as the app re-posts it](design/evidence/simulator-launch/phone-media.png)

A **heads-up** card shows the heads-up view of a newly posted notification on a high-importance
channel for five seconds, while the shade is closed: a tap opens it, a sideways swipe dismisses it,
a swipe up puts it away, and a reply action opens the shade at its reply field.

These are the stream the Wear system UI draws too (`NotificationStream`), so the
[`notification`](#wear-system-ui) command acts on the same notifications: `tap`, `action`,
`reply`, `dismiss` and `snooze` work with the shade open or not. On a phone a notification's own
actions are offered, not its `WearableExtender` ones. Commands:

| Command | Arguments | Does |
| --- | --- | --- |
| `notifications` | `op`? (`open` / `close` / `clear`) | opens or closes the shade, or clears every dismissible notification the shade shows (not those it hides); without `op`, the list ([Wear system UI](#wear-system-ui)) |
| `notification` | `key`, `op`: `expand` / `collapse`, or the Wear ops | expands or collapses one in the shade |
| `quickSettings` | `wifi`?, `data`?, `airplane`? | switches those radios, opens the shade with quick settings expanded (the brightness slider over the tiles, no notifications), and returns the battery, radios and default network |
| `statusBar` | | `surface`, and the bar: `visible`, `drawnBy` (`app`, or `host` under `--host-status-bar`), `heightPx`, `density`, `fontScale`, `contentPx` (`[start, end]`, clear of a cutout), `cutoutsPx` (the cutout rects in the bar), `time`, `is24Hour` (the clock format the app resolved), `notifications` (keys, in the bar's order), `wifi`, `cellular`, `airplane`, `battery`, `charging`, `darkIcons`, `background`; `shade`, `headsUp` |

`info`'s `surface` is `notificationShade` while the shade is open, and a `surface` event follows it
opening and closing; a `headsUp` event names the key a card shows. The views carry ids for `find`
and `tap`: `status_bar` (its description reads out the clock, notifications, radios and battery),
`notification_shade`, `shade_clock`, `qs_wifi`, `qs_data`, `qs_airplane`, `qs_battery`,
`qs_brightness` (expanded quick settings only),
`notification_card` (description: the key), `notification_expand` (the key),
`notification_action` (`<key>/<index>`, with the button's text), `notification_reply`
(`<key>/<index>/<choice>`), `notification_reply_text` and `notification_reply_send`
(`<key>/<index>`), `notifications_manage` (opens Settings' notifications page),
`notifications_clear_all`, `notifications_empty` and `heads_up`. The sample app
posts a set to try it with:

```
→ {"cmd":"permissions","grant":["android.permission.POST_NOTIFICATIONS"]}
→ {"cmd":"broadcast","intent":{"action":"com.example.sampleandroid.POST_NOTIFICATIONS","component":".NotificationDemoReceiver"}}
← {"event":"headsUp","key":"1"}
→ {"cmd":"swipe","x1":270,"y1":10,"x2":270,"y2":700}
← {"event":"surface","surface":"notificationShade"}
→ {"cmd":"tap","resourceId":"sim:id/notification_action","desc":"1/0"}
→ {"cmd":"tap","resourceId":"sim:id/notification_reply","desc":"1/0/Sounds good"}
← {"event":"systemUi","result":{"key":"1","action":"Reply","reply":"Sounds good","sent":{"kind":"broadcast",…}}}
← {"event":"notification","state":"updated","key":"1",…}
```

A touch gesture stays with the window its down went to, on any display, as a device's input
dispatcher keeps it: a drag that starts on the status bar is the bar's however far it goes.

### Splash screen

On API 31 and up a phone shows Android 12's **splash screen** (the `splash-screen` plugin) as
the system does: a starting window, put up before the launched activity's `onCreate` and taken
away when its window first draws. An app that holds its first frame (a pre-draw listener that
returns false, as `SplashScreen.setKeepOnScreenCondition` does) keeps it up until it lets the
frame through. It is drawn from the activity's manifest theme, read before an
`installSplashScreen()` swaps in its `postSplashScreenTheme`:

- the background is `windowSplashScreenBackground`, else the `windowBackground` color, else
  `colorBackground`;
- the icon is `windowSplashScreenAnimatedIcon` (started if it is `Animatable`), else the launched
  activity's icon (an alias's own, when one launched it), masked to a circle: on a 240 dp grid
  (160 dp shown) over `windowSplashScreenIconBackgroundColor` or the adaptive icon's own background
  layer, or on a 288 dp grid (192 dp shown) when the icon's background layer is the splash's
  color;
- `windowSplashScreenBrandingImage` sits at the bottom, up to 200 × 80 dp.

A launch shows one when it starts from the launcher (`MAIN` + `LAUNCHER`), or by any intent while
none of the app's activities is alive (a cold start, or a restore after `kill`), unless its theme
is translucent or `windowNoDisplay`. An activity recreated for a configuration change gets none,
and a trampoline that finishes before drawing hands its splash to the activity it starts. The
window is `TYPE_APPLICATION_STARTING`: over the app's window in screenshots and recordings, but
never focused or touched, so the accessibility tree and taps reach the app beneath it. Watches,
cars and TVs get none.

Not simulated: the exit animation (the splash goes in one frame) and
`SplashScreen.setOnExitAnimationListener`, which is never called. A splash is taken away after
10 seconds whatever the app does, so a first frame the simulator misses cannot leave one up
forever. `--disable-plugin splash-screen` launches without it.

```text
← {"event":"splash","state":"shown","activity":"com.example/.MainActivity"}
← {"event":"splash","state":"hidden","activity":"com.example/.MainActivity","ms":196,"reason":"drawn"}
→ {"cmd":"splash","op":"show"}
← {"result":{"showing":true,"held":true,"shown":2,"activity":"com.example/.MainActivity","look":{"background":"#FF0F1317","icon":"VectorDrawable","iconBackground":…,"branding":false},…}}
```

`reason` is `drawn`, `transferred`, `destroyed`, `timeout` or `command`. The `splash` command
describes the splash; `op: show` puts the resumed activity's splash up and holds it, to be looked
at, until `op: hide`.

### Navigation bar and lock screen

The phone's system UI also has a **navigation bar** and a **lock screen** (`NavigationBar`,
`LockScreen`), each a window of its own.

![Home over gesture navigation, the three buttons, the lock screen, the PIN bouncer, the notification tapped on it opened](design/evidence/simulator-launch/phone-navbar-lock.png)

**The navigation bar** is gesture navigation's handle by default, along the bottom. Robolectric's
navigation bar inset is switched on with it, so apps get its `WindowInsets` (24dp for gestures,
48dp for buttons) and are laid out above it, or under it when they draw edge to edge; a window
that draws its own navigation bar colour (a Material theme's black, where edge to edge is not
enforced) shows it there. A swipe up from the handle goes home; Back is the edge swipe
([Back](#back)). `navigationBar {"mode":"buttons"}` switches to the three buttons — Back, Home,
and Overview, sent as `KEYCODE_APP_SWITCH` since there is no recents screen — with no edge swipe,
as on a device; `"none"` removes the bar and its inset. The bar takes light or dark icons as the
app asks (`APPEARANCE_LIGHT_NAVIGATION_BARS`) and hides, taking no touches, while the app hides
it. The home screen draws its wallpaper under both bars.

**The lock screen** comes on when the screen goes off (`key POWER`, `sleep`, the `screen`
timeout). When the screen wakes, the app stays stopped behind it until it is unlocked, as on a
device; `KeyguardManager` reports `isKeyguardLocked` (and `isDeviceLocked` when secure). It shows
the clock, the date and up to three notifications. A swipe up unlocks, as does
`lockScreen {"op":"unlock"}`; with a PIN set (`lockScreen {"op":"pin","pin":"2580"}`, or
`biometric {"secure":true}`, which takes `1234`) a swipe opens the PIN bouncer instead and the
`unlock` command needs the `pin`. Unlocking resumes the app and broadcasts `ACTION_USER_PRESENT`.
A notification tapped on the lock screen opens once unlocked. HOME and Back go nowhere while it
shows (Back closes the bouncer); the shade still pulls down over it.

What apps ask of it is answered:

- `KeyguardManager.requestDismissKeyguard` dismisses an insecure lock screen at once
  (`onDismissSucceeded`), and opens the bouncer on a secure one;
- an activity that shows when locked (`setShowWhenLocked(true)`, `android:showWhenLocked`, or
  `FLAG_SHOW_WHEN_LOCKED`) is drawn over the lock screen, as an alarm or a call is;
- an activity that turns the screen on (`setTurnScreenOn(true)`, `android:turnScreenOn`, or
  `FLAG_TURN_SCREEN_ON`) wakes a dark screen when it comes to the top.

| Command | Arguments | Does |
| --- | --- | --- |
| `navigationBar` | `mode`? (`gesture` / `buttons` / `none`) | switches the mode; returns `mode`, `side`, `sizePx`, `visible`, `darkIcons`, `background`, `edgeBack` |
| `lockScreen` | `op`? (`status` / `lock` / `unlock` / `pin`), `pin`?, `screenOff`? | `lock` locks now (`screenOff: true` sleeps the screen too); `unlock` unlocks, with `pin` when secure (`unlocked: false` for a wrong one); `pin` sets the PIN, or clears it with `null`. Returns `locked`, `showing`, `secure`, `bouncer`, `keyguardLocked`, `deviceLocked`, and the activity `held` behind it |

`info`'s `surface` is `lockScreen` while it shows, and `lockScreen` events report `locked`,
`bouncer`, `wrongPin` and `unlocked` (with `via`); `navigationBar` events name a button pressed.
View ids: `navigation_bar`, `lock_screen`, `lock_clock`, `lock_notification` (description: the
key), `lock_hint`, `lock_pin` and `lock_pin_enter`.

```
→ {"cmd":"lockScreen","op":"pin","pin":"2580"}
→ {"cmd":"key","key":"POWER"}
← {"event":"lockScreen","state":"locked","reason":"screenOff"}
→ {"cmd":"key","key":"POWER"}
→ {"cmd":"tap","resourceId":"sim:id/lock_notification","desc":"3"}
← {"event":"lockScreen","state":"bouncer"}
→ {"cmd":"tap","resourceId":"sim:id/lock_pin"}
→ {"cmd":"text","text":"2580"}
→ {"cmd":"tap","resourceId":"sim:id/lock_pin_enter"}
← {"event":"lockScreen","state":"unlocked","via":"bouncer"}
← {"event":"activity","state":"resumed","activity":"…NowPlayingActivity",…}
```

### Picture-in-picture

On a phone with `--launcher`, an activity goes into picture-in-picture as on a device
(`PictureInPicture`): when it calls `enterPictureInPictureMode` (from a button, or in
`onUserLeaveHint`, which HOME now delivers), or on HOME when its `PictureInPictureParams` set
`setAutoEnterEnabled(true)`. The device declares `FEATURE_PICTURE_IN_PICTURE`, and the params the
app sets are kept, which Robolectric drops. The activity is paused, not stopped; the home screen
comes forward under it, and its window shrinks to the bottom-right corner at its params' aspect
ratio (16:9 without one), unfocusable, as SystemUI's is. It hears
`onPictureInPictureModeChanged(true, …)` with the window's size as the configuration's, so it can
show only its video.

A tap on the window shows its controls for three seconds: expand (back to full screen, resumed,
`onPictureInPictureModeChanged(false, …)`) and close (stopped and destroyed). Tapping the app's
icon expands it too. `PictureInPictureParams` actions are not shown.

![The player; HOME with auto-enter; its controls; expanded; its own button; closed](design/evidence/simulator-launch/phone-pip.png)

| Command | Arguments | Does |
| --- | --- | --- |
| `pip` | `op`? (`status` / `expand` / `close`) | returns `active`, the `activity`, its window's `bounds` and whether its `controls` show; `expand` and `close` do what the controls do |

`pip` events report `entered`, `expanded` and `closed`. View ids: `pip` (the window's touch
layer; description: the activity), `pip_expand`, `pip_close`. `samples/android`'s
`PlayerActivity` (started with `startActivity`) auto-enters on HOME and has a button for it.

### On-screen keyboard

The phone's system UI has a soft keyboard (`SoftKeyboard`), drawn to match the interactive
previews' keyboard band (the same QWERTY layout, 240dp, palettes, light and dark), but a real
input method window: its keys type into the app.

![The chat composer, the keyboard up with the field above it, "See you!" typed with shift and symbols, sent, and the keyboard down after Back](design/evidence/simulator-launch/phone-keyboard.png)

It comes up as a device's IME does: when the app asks for it (`InputMethodManager.showSoftInput`,
`WindowInsetsController.show(ime())`), or when a tap focuses a text editor (an `EditText`, or a
Compose text field, whose `AndroidComposeView` reports an input session). A field focused by
default, without a tap, does not raise it. It goes when the app hides it, Back is pressed (before
the app hears Back), the command hides it, or another activity comes to the top. While it is up the
app's windows get the IME's `WindowInsets` (`Type.ime()`, over the keyboard), so `imePadding()`,
`WindowInsets.ime` and `adjustResize` lay the app out above it, as on a device; `imeInsets` says
whether that reached the app (it uses hidden platform API, API 34+).

Its keys go to the focused field as key events, as the `text` command's do: letters, shift (one
letter), `?123` (digits and symbols) and back, comma, space, period, delete and enter. `text`
still types without it.

| Command | Arguments | Does |
| --- | --- | --- |
| `keyboard` | `op`? (`status` / `show` / `hide`) | shows or hides it; returns `shown`, `heightPx`, `layout` (`letters` / `shift` / `symbols`), `imeInsets`, and whether the app `requested` it |

A `keyboard` event follows each change, with its `reason` (`app`, `back`, `focus`, `command`).
View ids: `keyboard`; `key` for each character key (its text is the character, so
`tap {"resourceId":"sim:id/key","text":"q"}` presses it), and `key_shift`, `key_delete`,
`key_symbols`, `key_space` and `key_enter`. `samples/android`'s `ChatActivity` (started with
`startActivity`) is an edge-to-edge composer to try it with.

### Back

Back goes where a device's `ViewRootImpl` sends it, to the focused window (a dialog or popup over
the activity takes it first):

- **A window that opted in to the callback API** (API 33+, `android:enableOnBackInvokedCallback`)
  never sees a key. Its top `OnBackInvokedCallback` is invoked, as `ViewRootImpl` intercepts
  `KEYCODE_BACK` before the view tree; an `OnBackAnimationCallback` hears `onBackStarted` first,
  at the left edge with progress 0. That callback is androidx's `OnBackPressedDispatcher` while it
  has an enabled callback — Compose's `BackHandler`, Wear's `SwipeDismissableNavHost`, Navigation,
  Horologist — so one Back pops one screen. While nothing in the app wants Back, the top callback is
  the activity's own default, which asks the system server to finish the activity or move its task
  back; with no server under Robolectric, `onBackPressed` stands in, and the activity finishes.
- **Any other window gets `KEYCODE_BACK`**, which `Activity.onKeyUp` turns into `onBackPressed`;
  `ComponentActivity` hands that to the same `OnBackPressedDispatcher`, and with nothing registered
  the activity finishes. Robolectric 4.17 does not turn on the targetSdk 36 default, so an app
  opts in only through the manifest attribute, on the `<application>` or on an `<activity>` (which
  overrides the application's either way). Neither Robolectric's `ApplicationInfo` for an APK nor
  the platform's legacy `PackageParser` carries it, so the simulator reads it from the APK's
  manifest and sets the flags `WindowOnBackInvokedDispatcher` checks (`BackOptIn`).
- **The simulator's own home** (`WearHome`, `PhoneHome`) takes Back itself whatever the app opted
  in to: back from a launcher, stream or tile surface goes to the watch face.

Finishing the root activity lands on the watch face (or home screen) with `--launcher`, and
otherwise empties the back stack (`activity` event `empty`).

**The Back gesture.** On a phone, a swipe in from the left or right edge is Back, as gesture
navigation makes it, however the touch arrives: the simulator's window, `touch` (Android Studio's
Running Devices), `swipe`, `adb shell input swipe`. As a device's `EdgeBackGestureHandler` does,
a touch that goes down within 24dp of an edge is the app's until it moves inward past the touch
slop, more across than along the edge; then the app's pointer is cancelled (as `pilferPointers`
does) and the swipe is the system's. An opted-in window's top callback follows it: an
`OnBackAnimationCallback` (API 34+) hears `onBackStarted`, `onBackProgressed` with each move
(`BackEvent` progress linear across the rest of the display, and the edge), then `onBackInvoked` when
the finger lifts 48dp or more in, or `onBackCancelled` when it lifts short of that. That is what
androidx's `PredictiveBackHandler`, Navigation and Material animate from. A window that has not
opted in gets Back on a committed release, the same Back as the `back` command. A touch that moves
along the edge first stays the app's.

![A Back swipe over the sample's predictive-back screen: following the finger, back toward the edge, cancelled, then committed](design/evidence/simulator-launch/edge-back-swipe.png)

A watch has no edge gesture: a `swipe` from its left edge is a touch, which Wear Compose's
`SwipeToDismissBox` (in `SwipeDismissableNavHost`) handles itself in a window that has not opted
in; an opted-in watch window gets no `onBackProgressed` stream from a swipe, so use `back`.

### Wear system UI

On a Wear app, `--launcher` (or a `--tile`) puts a Wear OS system UI under it instead of the phone
home screen: a demo watch face at the
bottom of the back stack, with the launcher, notification stream, tiles and widgets carousel and
quick settings around it. It is plain Android views in the simulator's own `WearHome` activity
(Compose there would put a second Compose on the app's class path), so the app's lifecycle runs as
on a watch: leaving the app stops it, coming back restarts it, and back from its root lands on the
watch face. `info` and `activities` report the `surface`: `watchface`, `launcher`,
`notifications`, `tiles`, `quickSettings` or `app`.

**What a watch adds of the app by default.** As a person would after installing it, the watch puts
the app's Wear Widgets in its carousel and binds each of its complication data sources to a slot of
the watch face as the session starts: on the built-in face each source takes a slot of its own (the
face draws them in a row, three at most, those that supply text first), on the app's own face the first free slot that takes one of the source's
`SUPPORTED_TYPES` (short text first, then ranged value, goal progress, long text and images). Tiles
stay on the carousel's add page, as each is a whole page of its own. A Wear app with either gets
this system UI without `--launcher` — from the CLI, the desktop launcher and sim.coo.ee alike.
`--no-auto-surfaces` (the launch property `composeai.simulator.autoSurfaces=false`) adds neither
and leaves the launch as it was; `--tile` chooses the carousel's contents itself. The
`wear-watchface` and `wear-widgets` [control panels](#control-panels) change both while the app
runs.

| On a watch | Goes to | Command |
| --- | --- | --- |
| back from the app's root, Home | the watch face | `home`, `key HOME` |
| the side button | the launcher (again: the face) | `key STEM_PRIMARY`, `launcher` |
| swipe up on the face | the notification stream | `notifications op:open` |
| swipe left / right on the face | the carousel | `tiles op:next / prev / show` |
| swipe down on the face | quick settings | `quickSettings` |
| swipe right on a list, or back | the face | `home` |

The crown (`rotary`) scrolls the launcher, stream and quick settings. Every system view carries a
`sim:id/...` resource id and its item's identity as its description, so `find` and `tap` reach
them as they do the app's: `tap {"resourceId":"notification_card","desc":"3"}` opens a
notification, `notification_action` / `notification_reply` (`<key>/<action>[/<choice>]`),
`notification_open`, `notification_dismiss`, `launcher_item` and `ongoing_row` (by component or
key), `ongoing_chip`, `tile`, `widget`, `tile_add`, `qs_airplane`, `qs_wifi`.

**Notifications** are the shadow notification manager's, drawn as Wear does from their extras, not
`RemoteViews`: title, text, big text, `MessagingStyle` messages, big picture, the actions (a
`WearableExtender`'s replace the phone's) and the inline-reply choices. Long text expands on tap;
a group summary collapses its children; a high-importance post peeks over the watch face for four
seconds. Every app gets the stream as `notification` events (`posted` / `updated` / `removed`),
launcher or not, and the `notification` command acts on one by `key` (its id, or `tag:id`).

**Ongoing activities** (`androidx.wear.ongoing`) are read back from their notification with the
app's own library and shown as the face's chip and the launcher's first rows, their `Status` timers
on the simulator clock.

**Global system status bar (`--global-status-bar`).** Matches the Wear OS 7.1 Canary (API 37.2)
system status bar contract that Wear Compose Material 3 1.8 (`AppScaffold` / `ScreenScaffold`)
integrates with:

- Pass `--global-status-bar` on a Wear launch (defaults `--sdk` to `37`, reporting Wear API
  `WEAR_CINNAMON_BUN_2` via `com.google.wear.Sdk.VERSION_CODES.lookup` / `Sdk.isApiVersionAtLeast`).
  Without `--global-status-bar`, API 37 reports `WEAR_CINNAMON_BUN_1` (Wear OS 7.1 stable) and keeps
  the status bar off.
- Activates only when the app targets API 35+ (`targetSdkVersion >= 35`) and declares
  `<meta-data android:name="com.google.wear.ENABLE_GLOBAL_STATUS_BAR" android:value="true" />`
  (merged automatically by `androidx.wear.compose:compose-material3:1.8.0-alpha02+`, or added
  explicitly by View-based apps). `com.google.wear.settings.WearSettings.isStatusBarEnabled(context)`
  enforces all three checks so non-opted-in and legacy apps keep their in-app `TimeText`.
- When active, supplies top `WindowInsets.Type.statusBars()` insets (including
  `statusBarsIgnoringVisibility`), renders the 12 o'clock time + single priority status indicator
  pill (`sim:id/status_bar`), and tracks `WindowInsetsController.hide/show(statusBars())` so
  scroll-away, `Modifier.suppressStatusBar()`, dialogs, pickers and steppers hide and restore it.
- The `statusBar` control command reports `enabled`, `platformEnabled`, `appOptIn`, `targetSdk`,
  `wearApiVersion`, `visible`, `heightPx`, `time`, `indicator`, and active mode/privacy flags
  (`microphone`, `location`, `airplane`, `dnd`, `bedtime`, `theater`, `batterySaver`), and accepts
  optional boolean fields (`microphone`, `location`, `dnd`, `bedtime`, `theater`) to toggle them.
  At most one icon is shown at a time by priority: `microphone` > `location` > `airplane` > `dnd` >
  `bedtime` > `theater` > `batterySaver` > `charging` > `lowBattery` > `offline`.

![Wear OS global status bar: fallback, active, modes, suppression, scroll-away, and custom TimeText](design/evidence/simulator-launch/wear-global-status-bar.png)

A tap in a Wear Widget sends the `PendingIntent` the widget gave for what is under it, as on a
watch: an activity opens over the carousel, a broadcast reaches the app's receiver, a service
starts. Each is a `systemUi` event with the `widget` and what the `tap` became.

**The carousel** holds the app's widgets and what the agent adds (`tiles op:add`, `--tile`, the
`wear-widgets` panel, or the carousel's own add page): each tile is a whole page, and the Wear Widgets share one page, a scrolling list whose items
shrink and fade toward the round screen's edges as a `TransformingLazyColumn`'s do, as Samsung's
watches show them. `tiles op:layout value:tiles` (or the panel's **Widgets as** choice) switches to
Wear OS's compatibility mode instead: each widget is a carousel page of its own in a tile's place,
its container a little below the centre, under its label; `value:list` switches back. A widget is then asked for a
document for the `CONTAINER_TYPE_TILE_COMPAT` container, and drawn larger than the size it was told,
by the 8dp padding on each side, with 26dp corners. The sizes are those of Wear OS 7's emulator image
(API 37): 165.6x114.2272dp reported and 181.6x130.2272dp drawn on a 227dp screen, 156.8x109.0576dp and
172.8x125.0576dp on a 216dp one, and other screens on the line through those. `value:pages` is
how Wear OS 7 shows a widget in its small or large container, sized from the same
image: each has a page to itself, centred, with no label or page indicator, small ones too. It is
asked for 187.392dp by 112dp (large) or 72dp (small) on a 227dp screen, 177.536dp by 96dp or 72dp on a 216dp
one, with 8dp of padding, and drawn larger by that padding with 26dp corners. On that image only its debug commands
add a widget that way: the watch's own **Add new** screen added one as a compatibility tile, so `tiles` is what a
person sees there. `tiles op:list` gives each widget's `frame` (what it was asked for, and `drawnWidthDp` /
`drawnHeightDp`) and `tileCompatProblem`, why a watch that shows widgets as tiles would not offer it
(no `BIND_TILE_PROVIDER` filter, or no `tiles_schema_*_version` of 1.600), or null. `tiles op:show
component:<widget>` centres that widget in the list. A page indicator follows the bottom edge of a
round screen, as Wear Compose's `HorizontalPageIndicator` curves it, the current page a wider white
pill. Tiles are
bound by `BIND_TILE_PROVIDER` and spoken to over their AIDL (request, resources, add / enter /
leave / remove), and drawn by the protolayout tile renderer the CLI stages in `lib-simulator/`
(apps do not ship it); a `LoadAction` requests the tile again with the clicked state and a
`LaunchAction` starts its activity. Widgets are bound by Glance Wear's `BIND_WIDGET_PROVIDER`,
asked for a document of their container's size and played with the View-based Remote Compose
player. A widget is shown as a watch shows it: just its container, the provider's
`preferredType` (small, 2x1, or large, 2x2), with no card or label around it. The document
paints its own background and the host only masks it to the container's shape: on a round
watch a stadium (large 160x136dp, small 200x60dp; 150x120dp and 182x54dp on a 216dp screen), on a square one a 26dp-cornered squircle
(200x108dp, 200x60dp), the sizes Glance Wear's own previews use. Wear OS 7 gives a widget
another slot (`value:pages`), so a fault in the list need not show there. Glance Wear
keeps a widget to the operations its watch's renderer lists, and throws for any other. `tiles op:renderer
value:base`, the default, lists Glance Wear's own fallback (renderer 1.6.0). That is all a widget gets on the
Wear OS 7.0 and 7.1 images as shipped, which send no list: `RemoteModifier.alpha` fails there with "Operation 224 is not
supported for this version". `value:latest` lists what the Play Store's renderer (1.6.5.46)
does on Wear OS 7.1, graphics layers and core text among them, less the few operations the player here lacks.
An app that asks for an update gets one: `TileService.getUpdater().requestUpdate` and Glance Wear's
`triggerUpdate` / `triggerUpdateAll` have the tile or widget asked again, and from API 37 Glance Wear pushes the
widget's new document instead (`requests` and `pushes` in `tiles op:list`). `GlanceWearWidgetManager.fetchActiveWidgets`
lists the carousel. Every update is taken at once: Wear OS 7 asks a widget at most every 20 seconds, merging what
comes between, and not while the screen is off.
Both get the watch's system data: `health` sets the Wear Health Services values tiles read
through `PlatformHealthSources` and widgets through Glance Wear's `HealthData`.

![Navigation: app, watch face, launcher, quick settings](design/evidence/simulator-launch/wear-navigation.png)
![Notifications: stream, expanded card, reply choices, reply delivered, heads-up](design/evidence/simulator-launch/wear-notifications.png)
![Ongoing activity: chip on the face and row in the launcher](design/evidence/simulator-launch/wear-ongoing.png)
![Tiles and widgets following the simulated heart rate and steps](design/evidence/simulator-launch/wear-tiles-widgets.png)
![Widgets as their host containers: large stadium and small pill, no card](design/evidence/simulator-launch/wear-widget-containers.png)

**Watch faces, Watch Face Push, complications and dynamic theme colors.** `watchface op:set` (or
`--watchface <apk|pkg|component>` on `launch`) replaces the demo face with either an androidx watch
face (`androidx.wear.watchface.WatchFaceService`, including `ListenableWatchFaceService`) or a
Declarative / Watch Face Format (`watch_face_info.xml`) watch face:

- **AndroidX watch faces** bind the library's `WatchFaceControlService`, create a headless instance
  at the display's size, and draw each frame (`DrawMode.INTERACTIVE` or `DrawMode.AMBIENT`), using
  the same headless path Wear's face editor and Android Studio's previews use.
- **Declarative / Watch Face Format (WFF) watch faces** run in two modes (`--dwf-runtime <apk|auto>`
  or `$COMPOSE_PREVIEW_DWF_RUNTIME_APK`): when Google's `DeclarativeWatchFaceRuntime.apk` is cached
  or pulled from a Wear emulator (`android-simulator dwf-runtime pull --from-adb | install <apk> |
  status`), the runtime's `WatchFaceControlService` hosts the WFF package directly via
  `WffWatchFaces`; otherwise `--dwf-runtime auto` (and plain `launch <wff.apk>`) compiles the WFF
  XML to Remote Compose and plays it in-process (`DwfWatchFaceClient`), driving `[STEP_PERCENT]`,
  `[BATTERY_PERCENT]`, `[HEART_RATE]`, `[WEATHER.*]`, `[ACCELEROMETER_ANGLE_*]`, `[CONFIGURATION.*]`
  and `[COMPLICATION.*]` expressions live from `WatchState`.
- **Complications** (`watchface op:complication`) bind a `ComplicationDataSourceService` either in
  the same APK or in another APK installed beside it with `--install <comp.apk>` (bridged across
  processes over `DeviceBus` with wire `ComplicationData` parcels, timeline selection at the
  simulated clock, and `tapAction` PendingIntents fired by `watchface op:tap`). Omitting
  `component` injects an inline fake complication (`slot`, `type`, `text`, `title`, `value`, `min`,
  `max`).
- **Watch Face Push** (`androidx.wear.watchfacepush.WatchFacePushManager`) is backed by a simulated
  `com.google.wear.services.watchfaces.watchfacepush.WatchFacePushManager` in `WatchFacePushStore`:
  both an app calling `addWatchFace` / `updateWatchFace` / `listWatchFaces` / `removeWatchFace` /
  `setWatchFaceAsActive` and the control channel's `watchface op:push | pushed | removePush` install
  and activate WFF watch face APKs at run time. On `--backend aglose` the app's own calls work too, by
  [a plugin](../simulator/apksim-plugins/watch-face-push/README.md); the `watchface` ops do not. The
  face is drawn there when compose-preview's `lib-rcjvm` is installed.
- **Complication updates through the Wear SDK** (the `wear-complications` plugin, API 34+): a
  `ComplicationDataSourceUpdateRequester` on a watch with the Wear SDK asks
  `com.google.wear.services.complications.ComplicationsManager` for the face's active slots and
  pushes data to them. The plugin's manager answers with the slots `watchface op:complication`
  bound to one of the app's data sources, and an update to one of them has the host ask that source
  again, so the face shows the new data; an update to a slot that is not active fails, as on a
  watch. `{"cmd":"wearComplications"}` lists the active slots and what each app pushed (`type`,
  `count` and the fields it set). Before this, Horologist's media sample stopped playback with
  `NoClassDefFoundError` on its first track change.
  Two limits: only data sources in the watch's own process count as active (one served by an
  `--install` peer over `DeviceBus` does not yet), and the face shows what the source returns when
  asked again, not the pushed `ComplicationData` itself, which androidx builds from the same
  source's `onComplicationRequest`.
- **Dynamic Material 3 theme colors** (`--theme-from-watchface`, on by default on Wear;
  `--no-theme-from-watchface` or `watchface op:theme` to toggle) extract the active watch face's
  accent palette (from its active `ColorConfiguration` / `UserStyle` option or rendered frame),
  report `colors: {primary, secondary, tertiary, source}` in `watchface op:status`, emit a
  `watchfaceColors` event on every palette change, and populate `android.R.color.system_accent1..3_*`
  / `system_neutral1..2_*` / `system_primary_dark` / `system_surface_container_*` plus
  `Settings.Global.dynamic_color_theme_enabled = 1` so Wear Material 3 `dynamicColorScheme(context)`
  follows the watch face.
- **Scenario runner** (`--scenario <file.jsonl|json|yaml> [--report-dir <dir>]`) replays steps
  headlessly against single-app or `--install` multi-app topologies. A step is a control command
  (`{"cmd":"clock",…}`, or the `clock` / `health` / `battery` / `weather` / `accel` / `watchface` /
  `ambient` / `tap` shorthands), optionally with `snapshot` (a named PNG in the report directory; `{name, vision, radius}`
  takes it [as a vision deficiency sees it](#vision-deficiencies)) and
  `expect` (dotted paths into `last` — the step's command result — `status` (`watchface op:status`)
  and `events`, matched by value, `#RRGGBB±tol`, `"> 0.1"`-style comparisons, `contains`,
  `events.contains` and `frame.changedFrom` / `unchangedFrom` / `litPixelRatio` / `regionColor` /
  [`matchesGolden`](#golden-screenshots)).
  It writes `report.json` and exits 2 on any failed step; a phone app's steps (labels, `waitFor`,
  `browser`, `include`, `matrix`) are in [Scenarios](#scenarios). Full architecture and protocol details
  live in
  [`design/SIMULATOR_WEAR_WATCHFACE_SCENARIOS.md`](design/SIMULATOR_WEAR_WATCHFACE_SCENARIOS.md).

![The app's androidx face; its slot fed by the app's complication source; ambient; a complication on the demo face](design/evidence/simulator-launch/wear-watchface-host.png)
![Declarative WFF watch face driven across clock, steps/stepGoal arc, and battery](design/evidence/simulator-watchface-scenarios/dwf-time-steps-battery.png)
![Cross-APK ComplicationDataSourceService bound over DeviceBus, inline complication, and sparse ambient](design/evidence/simulator-watchface-scenarios/dwf-complication-and-ambient.png)
![Watch face accent flavor switching re-theming both the WFF dial and a Wear app's dynamic Material 3 system colors](design/evidence/simulator-watchface-scenarios/dwf-flavor-dynamic-theme.png)
![Watch Face Push installing and activating a new WFF watch face APK live in the session](design/evidence/simulator-watchface-scenarios/dwf-watchface-push.png)

| Command | Arguments | Does |
| --- | --- | --- |
| `home` | | the watch face |
| `launcher` | `index`? / `component`? / `label`? | without one, opens the launcher and lists its apps and ongoing activities; with one, launches it (bringing the app's task back when it is that task's root) |
| `notifications` | `op`? (`open` / `close` / `clear`) | without `op`, every active notification with its `package`, key, channel, category, extras, actions, `ongoingActivity`, and `shown: false` plus `hiddenBecause` for one a watch would drop (blocked channel, `POST_NOTIFICATIONS` denied; a media session's player is shown without it, as Android 13 exempts it). The other apps' too, as their posts (not with `--no-world`). `clear` reports this app's `cleared` keys and the others' it `sent` to their owners |
| `notification` | `key`, `package`?, `node`?, `op` (`tap` / `action` / `reply` / `dismiss` / `snooze`), `index`?, `text`?, `ms`? | with another app's `package`, sends the act to that app (with a bridged notification's `node`, to that paired device's app), which answers with a `notificationAct` event (`started`, or the `error` it failed with: `code`, `message`); snooze is the app's own. Otherwise sends its content intent (auto-cancel honored), presses action `index`, fills the action's `RemoteInput` with `text` (the first reply action without `index`), sends the delete intent and cancels (not when ongoing), or snoozes for `ms`. Activities land on the back stack, broadcasts reach manifest receivers, services start; an immutable `PendingIntent` drops a reply as on a device (`fillInDropped`) |
| `ongoing` | `op`? (`list` / `tap`), `index`? | the ongoing activities, or sends one's touch intent |
| `tiles` | `op` (`list` / `add` / `remove` / `show` / `next` / `prev` / `refresh` / `layout` / `renderer`), `component`?, `index`?, `value`? | the carousel: its pages, what the app offers (a widget with its `container`), each tile's and widget's render state, `widgetLayout` and `widgetRenderer`; `show` takes a page index or a component; `layout` takes `value` `list` (the widgets on one scrolling page), `tiles` (a page each, as compatibility tiles) or `pages` (a page each, in their own containers); `renderer` takes `base` or `latest`, the operations widgets may use |
| `watchface` | `op` (`status` / `set` / `unset` / `render` / `config` / `complication` / `uncomplication` / `tap` / `theme` / `push` / `pushed` / `removePush`), `component`?, `watchface`?, `slot`?, `type`?, `config`?, `flavor`?, `apk`?, `token`?, `slotId`?, `themeFromWatchface`? | hosts androidx and Declarative / WFF watch faces, binds local or `--install` cross-app complication providers or inline fake complications (`text`, `title`, `value`, `min`, `max`), updates user style / `ColorConfiguration` / `BooleanConfiguration` options and flavors, triggers complication tap actions, toggles dynamic Material 3 theming from the face's palette, and manages Watch Face Push slots |
| `clock` | `time`? (ISO-8601 or `HH:mm[:ss]`), `timeMillis`?, `timeZone`?, `is24Hour`?, `frozen`?, `rate`?, `dstMode`?, `reset`? | pins, scales or resets the simulated watch clock, broadcasting `ACTION_TIME_CHANGED` / `ACTION_TIMEZONE_CHANGED` and redrawing the watch face |
| `health` | `heartRate`?, `heartRateAccuracy`? (`unknown` … `high`), `steps`?, `stepGoal`?, `distanceMeters`?, `calories`?, `floors`? | sets the simulated health data, delivering `SensorManager` events (`TYPE_HEART_RATE`, `TYPE_STEP_COUNTER`), pushing updates to Wear Health Services (`PassiveMonitoringClient`, `MeasureClient`, active `ExerciseClient`), and redrawing watch faces, tiles and widgets |
| `whs` | `op` (`status` / `exerciseUpdate` / `availability` / `autoPause` / `autoResume` / `endExercise` / `otherAppExercise` / `healthEvent` / `userActivity` / `permissionLost` / `capabilities` / `metrics` / `reset`), `dataType`?, `availability`?, `heartRate`?, `calories`?, `distanceMeters`?, `steps`?, `floors`?, `activeDurationSeconds`?, `speedMps`?, `paceMillisPerKm`?, `elevationGainMeters`?, `latitude`?, `longitude`?, `type`?, `state`?, `reason`?, `active`?, `exerciseType`? | controls the Wear Health Services platform binders (`ExerciseClient`, `MeasureClient`, `PassiveMonitoringClient`, `HealthServicesClient`, `VersionApiService`): pushes live exercise updates and goal/milestone completions, changes sensor/GPS availability, triggers auto-pause/resume/end, simulates another app tracking an exercise, emits passive `HealthEvent`s / `UserActivityInfo` / `onPermissionLost`, or overrides advertised capabilities |
| `weather` | `available`?, `condition`?, `temperature`?, `temperatureHigh`?, `temperatureLow`?, `temperatureUnit`?, `chanceOfPrecipitation`?, `uvIndex`?, `hours`?, `days`? | sets current, hourly and daily weather conditions for WFF `[WEATHER.*]` expressions |
| `accel` | `x`?, `y`?, `z`? | sets wrist accelerometer / tilt angles for WFF gyro expressions and `TYPE_ACCELEROMETER` listeners |
| `quickSettings` | `airplane`?, `wifi`? | opens quick settings (battery, airplane mode, Wi-Fi), switching either first |

The face dims to its ambient outline while the screen dozes; see [Screen power and ambient
mode](#screen-power-and-ambient-mode) for `ambient`, `tilt` and `palm`, which work with or without
`--launcher`.

### Screen power and ambient mode

The screen is `on`, `ambient` (a watch's always-on doze) or `off`, and moves between them as a
device's does. Every change sets `PowerManager.isInteractive()` and the default display's
`Display.getState()` (`STATE_ON`, `STATE_DOZE`, `STATE_OFF`), broadcasts `ACTION_SCREEN_OFF` /
`ACTION_SCREEN_ON`, and is reported as a `screen` event. What happens to the app depends on
whether it opted into ambient:

- **An ambient app** stays resumed on screen and gets its callbacks: `onEnterAmbient` with the
  burn-in-protection and low-bit details (`burnIn`, `lowBit`), `onUpdateAmbient` once a minute of
  simulated time (or on `ambient op:update`), and `onExitAmbient` on wake. That covers androidx.wear's
  `AmbientLifecycleObserver`, the legacy `AmbientModeSupport` / `AmbientMode`, Horologist's
  `AmbientAware` (all through the Wear OS shared library's `WearableActivityController`) and Wear
  Compose's `rememberAmbientModeManager()` (through the Wear SDK's `AmbientManager`).
- **Any other app** is paused and stopped as it leaves the screen: for the watch face with
  `--launcher` (which dims to its ambient outline), in place without. On wake it restarts and
  resumes, as a watch returns to the last app.
- **Off**, every app is stopped, ambient or not, and screenshots are black. So is an ambient-mode
  screenshot with nothing that draws in ambient: no ambient app and no `--launcher` face.

The two libraries are system libraries on a watch (`<uses-library
android:name="com.google.android.wearable">`, `wear-sdk`), which apps compile against and do not
ship. `:simulator-host` provides both classes, and drops any copy an APK carries when it converts
it (some ship compile stubs of the Wear SDK), as a device's library class loader would come first.

Sleeping (`palm`, `sleep`, `KEYCODE_SLEEP`, the timeout) goes to ambient on a watch with always-on
on (the default) and off otherwise; waking (`tilt`, `wake`, `KEYCODE_WAKEUP`) goes back on. While
the screen sleeps, a `tap`, `longPress`, `swipe`, `rotary` or `key` wakes it and goes no further, as
a watch's first touch does; the reply says `consumed`. A watch also has a wrist-tilt gesture sensor
(`Sensor.TYPE_WRIST_TILT_GESTURE`, 26), and `tilt` delivers an event to its listeners before
waking.

| Command | Arguments | Does |
| --- | --- | --- |
| `screen` | `state`? (`on` / `ambient` / `off`), `timeoutMs`?, `alwaysOn`?, `burnIn`?, `lowBit`? | without arguments, the state: `dark` (the default display shows nothing: a screenshot is black), `interactive`, `displayState`, the settings, whether the app is in ambient or was stopped by the sleep, and each registered ambient activity (`api`, `ready`, `ambient`). `timeoutMs` sleeps the screen after that long without input (0, the default, never); `alwaysOn:false` makes a sleep go off; `burnIn` / `lowBit` are the details the next `onEnterAmbient` reports |
| `ambient` | `value`?, `op`? (`update`), `burnIn`?, `lowBit`? | Wear only: enters ambient (`true`) or wakes (`false`); toggles without `value`. `op:update` sends `onUpdateAmbient` now rather than at the next minute |
| `tilt` / `wake` | | the wrist-tilt gesture: `tilt` reports a `TYPE_WRIST_TILT_GESTURE` event to its listeners (`wristTiltListeners` counts them), then both wake the screen |
| `palm` / `sleep` | | a palm over the screen: ambient on an always-on watch, off otherwise |
| `key` | `POWER`, `SLEEP`, `WAKEUP` | `POWER` toggles sleep and wake; `adb shell input keyevent KEYCODE_POWER` maps to it |

![Each ambient API in a probe app, interactive and in ambient](design/evidence/simulator-launch/wear-ambient-probe.png)
![Home Assistant Wear leaving for the ambient face and coming back on tilt](design/evidence/simulator-launch/wear-ambient-ha.png)

### adb equivalents

`{"cmd":"shell","command":"am start -a android.intent.action.VIEW -d https://…"}` takes an `adb
shell` line and runs the control command it means, so an agent can use the adb it already knows. A
leading `adb [-s serial] shell` is dropped, and `adb exec-out`, `adb logcat`, `adb pull` and `adb
push` are understood too. The line is split as `sh` would (quotes, backslashes); pipes, `;`, `&&`
and redirection are refused — one command per line — except a trailing `> file` on `screencap`,
`uiautomator dump` and `run-as … cat`. The reply is `{"command":{…},"result":{…}}`: the translated
command, then its usual JSON result, not adb's text (commands whose adb output is a value, such as
`settings get`, `getprop`, `wm size` and `pm path`, add it as `output`).

Paths: `screencap`, `uiautomator dump`, `run-as`, `pull` and `push` take device paths. A relative
path, `/data/data/<pkg>/…` and `/data/user/0/<pkg>/…` are the app's data directory; `/sdcard/…` and
`/storage/emulated/0/…` its simulated external storage; `/data/local/tmp/…` a scratch directory.
All are directories on the host (Robolectric's temporary ones), returned as `hostPath`. Any other
absolute path given to `screencap` is a host path. Other packages' paths are refused.

| adb | Simulator | Notes |
| --- | --- | --- |
| `am start` / `start-activity` | `startActivity` | `-a -d -t -c -n -p -f`, `--es --esn --ez --ei --el --ef --ed --eu --ecn --esa --eia`, `--activity-*` / `--grant-*` flags, a trailing URI (with `VIEW`), component or package; `-W` is implicit; `-S` force-stops first; `--display <id>` starts it on that display |
| `am start-service` / `start-foreground-service` / `stopservice` | `startService` / `stopService` | |
| `am broadcast` | `broadcast` | runtime and manifest receivers; `--receiver-*` flags; `--user` and `--receiver-permission` ignored |
| `am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE` / `DEBUG_SYSUI --es operation …` | `debugSurface` → `tiles` / `watchface` / `widget` | Android Studio's Wear run configurations ([below](#android-studios-wear-run-configurations)): `version` (`4`), `add-tile` / `add-widget` (`--ecn component`) add to the carousel and show it, replying with its page `index`; `show-tile` (`--ei index`), `remove-tile` / `remove-widget`; `set-watchface` (`--ecn component` or `--es watchFaceId`), `set-complication` (`--ecn component --ecn watchface --ei slot --ei type`), `unset-watchface`, `unset-complication`, `show-watchface`; `set-debug-app` / `clear-debug-app`. On a phone with the home screen, `add-widget` places an app widget |
| `am set-debug-app [-w] [--persistent] <pkg>` / `am clear-debug-app` | `debugApp` | recorded; on the [`--adb` device](#debugging-jdwp) `-w` makes the next `am start` of the app wait for a debugger. Elsewhere attach with [`--debug`](#debugging-jdwp) / `--wait-for-debugger` |
| `am start -D` | `startActivity` | on the [`--adb` device](#debugging-jdwp) the app's process starts again, stopped until a debugger attaches; elsewhere `-D` is accepted and ignored |
| `dumpsys package com.google.android.wearable.protolayout.renderer` | | on a watch, `versionName=1.6.1`: Studio's Wear Widget launch requires that renderer, and the simulator hosts widgets itself |
| `am force-stop` | `forceStop` | partly: see below |
| `am kill` | `kill` | the task comes back from its saved state on the next start; partly: see below |
| `am stack list` | `activities` | |
| `pm grant` / `revoke` | `permissions` `grant` / `deny` | short names (`CAMERA`) take `android.permission.`; the answer also applies to later requests; a grant lifts "don't ask again" |
| `appops set <pkg> <op> allow\|deny` / `appops get <pkg> <op>` (`cmd appops` too) | `appops` | an op an [app setting](#app-settings) is (`SYSTEM_ALERT_WINDOW`, `WRITE_SETTINGS`, `MANAGE_EXTERNAL_STORAGE`, `REQUEST_INSTALL_PACKAGES`, `SCHEDULE_EXACT_ALARM`, `USE_FULL_SCREEN_INTENT`) changes that setting, with its broadcast and event |
| `dumpsys deviceidle whitelist [+\|-]<pkg>` (`cmd deviceidle` too) | `appSettings` `unrestrictedBattery` | with no package, the app's settings |
| `pm reset-permissions` | `permissions` `reset` | runtime permissions revoked and never asked about, policy back to grant |
| `pm clear` | `clearData` | partly: see below |
| `pm list packages` / `pm path` / `pm dump` | `packages` / `package` | the one installed package |
| `pm list permissions` | `permissions` | the app's requested permissions and their state, not the device's |
| `input tap` / `swipe` / `motionevent` / `roll` / `text` / `keyevent` / `draganddrop` / `press` | `tap` / `swipe` / `touch` / `touchpad` / `rotary` / `scroll` / `text` / `key` | source words accepted (`touchscreen`, `touchnavigation`, `touchpad`, `rotaryencoder`…); `touchnavigation`/`touchpad` `tap`, `swipe`, and `motionevent` drive the AI glasses touchpad (`touchpad`); `rotaryencoder scroll` turns a watch crown (`rotary`); `text` turns `%s` into a space; `keyevent --longpress`; `-d <id>` acts on that display |
| `settings get` / `put` / `delete` (`--user` ignored) | `settings` | puts applied: `global airplane_mode_on`, `global wifi_on`, `global mobile_data`, `global bluetooth_on` (radios), `global animator_duration_scale` (`ValueAnimator`: "Remove animations" at 0), `global always_finish_activities` ([Don't keep activities](#developer-options)), `system show_touches` and `system pointer_location` (drawn into screenshots), `system font_scale` (configuration change), `system user_rotation` (`rotate`), `system time_12_24` (`TIME_SET` broadcast); others are stored for the app to read; unset `system font_scale`, `user_rotation`, and `screen_brightness` report live defaults |
| `content query` / `insert` / `update` / `delete` | `content` | `--uri --projection a:b --where --sort --bind name:type:value` (`s b i l f d n`) |
| `cmd overlay enable` / `disable` `com.android.internal.display.cutout.emulation.<name>` (and `enable-exclusive`) | `display` `{cutout}` | the emulator's display-cutout overlays: `hole` (`punch-hole`), `tall`, `double`, `corner`, `waterfall`; `cmd overlay list` describes the display |
| `cmd uimode night` [`yes` / `no` / `auto`] | `uimode` | sets night mode as a configuration change (`auto` is day); prints `Night mode: yes`, and bare reports it, as Android Studio's Device Settings reads |
| `cmd device_state print-states` / `print-state` / `state <0\|1\|2\|reset>` | `deviceState` | foldable device state (`0` `CLOSED`, `1` `HALF_OPENED`, `2` `OPENED`), folding/unfolding between cover and inner screens |
| `cmd statusbar expand-notifications` / `expand-settings` / `collapse` | `notifications` / `quickSettings` | opens or closes the phone notification shade or Quick Settings |
| `setprop debug.layout true`, `service call activity 1599295570` | `setprop`, `sysprops` | Show layout bounds: the property, then the poke that makes every window re-read it (`getprop debug.layout` reports it); other properties are refused |
| `wm size [WxH\|reset]` / `wm density [N\|reset]` | `display` | pixels, as on a device: a density change keeps the pixel size; `reset` restores the launch qualifiers (both) |
| `svc wifi` / `svc data enable` / `disable`, `cmd wifi set-wifi-enabled`, `cmd connectivity airplane-mode`, `cmd netpolicy set restrict-background` | `network` | the radios and data saver, as [above](#network-wi-fi-and-bluetooth) |
| `cmd wifi status` / `list-scan-results` / `start-scan` / `connect-network <ssid> …` | `wifi` | |
| `svc bluetooth enable` / `disable`, `cmd bluetooth_manager enable` / `disable` | `bluetooth` | |
| `dumpsys activity [activities\|top\|services]`, `dumpsys notification`, `dumpsys window`, `dumpsys input_method`, `dumpsys power`, `dumpsys package`, `dumpsys battery [set …\|unplug\|reset]`, `dumpsys location`, `dumpsys device_state`, `dumpsys connectivity` / `wifi` / `bluetooth_manager` | `activities`, `services`, `notifications`, `info`, `package`, `battery`, `location`, `deviceState`, `network` / `wifi` / `bluetooth` | `battery`, `location`, and `device_state` include standard dumpsys text in `output` |
| `logcat` `-d -c -s -t -e`, `TAG:LEVEL` / `*:LEVEL` | `logcat` | without `-d` / `-c` / `-t` it follows: `log` events until `{"cmd":"logcat","op":"stop"}`; `-v -b --pid` ignored; times are wall-clock, pid and tid the simulator JVM's |
| `screencap -p [file]` | `screenshot` | PNG only; `-d <id>` captures that display (the simulator's display id, from `displays`) |
| `screenrecord [--time-limit N] [--fps N] [--display-id N] <file>` | `screenrecord` | MP4 through the host's `ffmpeg` (with `libx264`), else an animated GIF (a `.gif` file asks for one); `--size` / `--bit-rate` ignored. On the [adb device](#as-a-device-adb-and-android-studio) it blocks as a device's does, until the time limit (180 s), `pkill -2 screenrecord` (Android Studio's **Record screen** stops it so) or Ctrl-C at a terminal (`adb shell -t`, or at the `adb shell` prompt); a client that just disconnects leaves it to its time limit; over the control channel it returns at once and `screenrecord --stop` (not adb's) or the time limit ends it, with a `screenrecord` event |
| `uiautomator dump [file]` | `hierarchy` `flat` | JSON nodes; on the [adb device](#as-a-device-adb-and-android-studio) UI Automator's own XML of the active window, in `/sdcard/window_dump.xml` or the file named (`/dev/tty` for the output) |
| `run-as <pkg> ls [-R]` / `cat` / `rm [-r]` / `mkdir`; the same on `/data/data/<pkg>` paths | `files` | `cat … > file` pulls |
| `adb pull` / `adb push` | `files` `pull` / `push` | files or directories |
| `run-as <pkg> sqlite3 <db> "<sql>"`, `sqlite3 /data/data/<pkg>/databases/<db> …` | `db` | on the app's live connection when it has the database open; sqlite3's list-mode output; `.tables` and `.schema` ([Databases](#databases-and-datastore)) |
| `getprop [name]` | `getprop` | |
| `monkey -p <pkg> 1` | `launch` | only as a launcher; random events are refused |

**Partly:** a single-process simulator cannot kill the process. `am kill` saves each activity's
state and destroys them and the services, and the next start re-creates the task from that state
(see [Saved state and process death](#how-it-works)). `am force-stop` destroys every
activity (top first) and service, and cancels the app's notifications; the `Application`, its
singletons, open databases and threads live on, so the next `launch` or `am start` starts
activities into a warm process rather than a cold one. `pm clear` does that, then deletes the data
and external-files directories and resets runtime permissions — but state already in memory
(a Room database's open connection, cached `SharedPreferences`, a DataStore) still holds the old
data. Robolectric's data directory is a fresh temporary one per launch, so for a truly clean start,
quit and launch again.

**Not supported**, with the reason:

| adb | Why |
| --- | --- |
| `install`, `uninstall`, `pm install` | the simulator runs the one APK it was launched with; [`launch --adb`](#as-a-device-adb-and-android-studio) answers them from outside it, by booting a simulator on the new APK |
| `am instrument` | the [adb device](#helper-apks-beside-the-app) runs an APK's instrumentation beside the app; an app's own tests are `--instrument` |
| `app_process` | the [adb device](#servers-run-with-app_process) runs a pushed file's `main` beside the app |
| `am profile`, `am start -P/--start-profiler`, `am dumpheap` | no profiler or ART heap |
| `intent:` URIs, `--selector`, `--ela`/`--efa` array extras | not mapped; use `-a -d -n` and the scalar or `--esa`/`--eia` extras |
| `svc power`, `svc nfc`, `svc usb` | power is the `screen` command (`svc power stayon` is not mapped); no NFC or USB model |
| `settings list` | Robolectric's settings store cannot be enumerated |
| `dumpsys meminfo` / `gfxinfo` / others | no such services: one JVM, Robolectric's graphics |
| `monkey` with random events | not mapped; use `tap`, `swipe` and `key` |
| `reboot`, `root`, `sh` scripts, pipes, `&&` | no device to reboot; one command per line |
| `pm disable` / `enable` components | not mapped |
| `logcat -b crash/events/radio`, `bugreport` | there is one buffer: the app's `android.util.Log` |

## As a desktop app

`--desktop` runs one app as a desktop app rather than a device on a desk: its own window, whose
size is the app's display, and the host's own browser, file dialogs and clipboard where the app
asks for the system's. Why, and what comes next (a sandbox, links back into the app, packaging):
[`design/SIMULATOR_DESKTOP.md`](design/SIMULATOR_DESKTOP.md).

```
android-simulator --desktop app.apk                       # a window
android-simulator --desktop app.apk --control stdio       # an agent shares it
android-simulator --desktop app.apk --profile ~/apps/x    # its data kept there
```

The simulator JVM runs headless (and without `DISPLAY`); this process draws its frames, which
`FrameStream` writes into a memory-mapped file after each draw, and drives it through the control
channel as an agent does.

- **The window** starts at 412×732 dp, at the screen's density (160 dpi per window point, so
  `xhdpi` on a 2× screen). Resizing it resizes the app's display once the drag rests for 150 ms
  (`resize`), so an app's window-size classes and adaptive layouts follow it.
- **Input.** The left button touches, the right one long-presses, the wheel scrolls the view under
  the pointer (`scroll`, a mouse `ACTION_SCROLL`), typed characters are typed, and Backspace,
  Delete, Enter, Tab, the arrows, Home, End and Page Up/Down are pressed. Escape and the mouse's
  back button are Back. Ctrl (⌘ on macOS) with A, C, V, X, Z or Y reaches the app as a hardware
  keyboard's shortcut (`key` with `"meta":"ctrl"`); a paste first gives the app the host's
  clipboard.
- **Links** the app opens in a browser (`http`, `https`) open in the host's after one confirmation
  a session (`--links ask`; `open` skips it, `block` refuses them all). `mailto:` opens the host's
  mail client. A number to call or text is copied to the clipboard; shared text too, and a shared
  file is offered to save.
- **Pickers** are the host's file dialogs: `OPEN_DOCUMENT`, `GET_CONTENT`, the photo picker and
  `IMAGE_CAPTURE` copy the files picked into `/sdcard/Download` and hand the app their documents;
  `CREATE_DOCUMENT` asks where to save, and the document the app writes is copied there each time
  it changes (checked twice a second). `OPEN_DOCUMENT_TREE` grants `/sdcard/Download` without
  asking.
- **The clipboard** follows the host's both ways: the app's clip goes onto the host's clipboard
  (a `clipboard` event, sent only to a desktop shell), and the host's comes to the app when the
  window gains focus and before a paste.
- **The camera** is the computer's, if the person says so: when the app starts streaming from a
  camera the window asks (once a session) whether it may use this computer's camera, which
  `ffmpeg` on the `PATH` then reads (`v4l2`, `avfoundation` or DirectShow, whose own permission
  prompt the OS shows) until the app stops. Saying no, or no `ffmpeg`, leaves the test card.
- **The microphone** is the computer's in the same way: when the app starts recording the window
  asks (once a session) whether it may use this computer's microphone, which `ffmpeg` then reads
  (PulseAudio, `avfoundation` or DirectShow) until the app stops. Saying no, or no `ffmpeg`, leaves
  silence.
- **The app's data** is kept between launches in a profile, `android-simulator/apps/<package>` in
  the platform's data directory (`$XDG_DATA_HOME`, `~/Library/Application Support`, `%APPDATA%`):
  restored before the app starts, as `restart` does, and saved every minute and when the window
  closes. Closing the control channel's input closes the window the same way, saving first.
  `--no-profile` keeps nothing.

**The sandbox.** An APK's code runs as ordinary JVM bytecode, so `--desktop` runs it, and the
converter that parses its dex, in a sandbox: on Linux, [bubblewrap](https://github.com/containers/bubblewrap)
(`bwrap`, Flatpak's). Inside, the system's software is read-only, the simulator's own jars and caches
are there at their paths, the app's profile and a directory shared with the shell are writable, and
nothing else of the machine is: not `~`, not `/tmp`, not the display. The converter writes only its
cache entry and has no network. `--sandbox auto` (the default) uses bubblewrap where it runs and
otherwise says why and runs unsandboxed (no `bwrap`, user namespaces turned off, a container that
forbids them, not Linux); `--sandbox bwrap` fails instead; `--no-sandbox` (`--sandbox none`) turns
it off.

On macOS, `--sandbox seatbelt` runs the app under Seatbelt (`sandbox-exec`) with a profile that
denies everything but the system's software, the same paths and the proxy. It has not been run on a
Mac yet, so `auto` stays unsandboxed there and says so. It differs from bubblewrap in three ways.
Paths are filtered, not remapped, so the runtime-asset cache is a symbolic link. There is no network
namespace: the profile allows the proxy's socket and the relay's one loopback port, fixed before
launch, so the host's other loopback services stay out of reach. And there is no private `/tmp`:
the app's temporary directory is in the shared one, as on Linux.

The sandboxed app's only network is the shell's proxy (`--sandbox-network proxy`): an HTTP proxy on a
Unix socket the sandbox binds in, which the simulator's `ProxyRelay` makes the JVM's `http.proxyHost`
and `https.proxyHost`, so OkHttp, `HttpURLConnection` and Ktor go through it. It takes `CONNECT`
(HTTPS) and plain HTTP, goes out through the host's own proxy when the shell's JVM has one, and with
`--allow-host` (repeatable; `example.com` takes its subdomains) refuses every other host, which the
window's status line says. A raw socket that skips the proxy goes nowhere. `--sandbox-network none`
has no network at all; `host` is the host's, unfiltered. The proxy refuses the host's own loopback
under every name (`localhost`, `127.0.0.1`, `[::1]`, `0.0.0.0`, and a name that resolves to one), and
inside the sandbox `localhost` is the sandbox's own. The emulator's host alias, `10.0.2.2`, goes
through the proxy to the host's loopback, but only on the ports `--allow-host-ports` lists
(`--allow-host-ports 8080,9099` for a local backend or the Firebase emulator suite), so a sandboxed
app cannot see what listens on the host unless asked. The `desktop` command's `network` lists each
host the app reached or was refused, with counts.

`--host-approval` decides those hosts while the app runs, for this session only, instead of refusing
every host off `--allow-host` (and with no `--allow-host`, instead of letting every host through:
then none is open until someone says so). The first time the app connects to such a host, its
connection waits up to 30 s for an answer, and other connections to the same host wait on the same
question. `--host-approval ask` asks the person in a dialog ("… wants to connect to api.example.com /
Allow it for this session?", Allow or Block, Block the default); an agent on `--control stdio` is told too and may answer first.
`--host-approval agent` asks only the agent: it gets a `hostRequest` event (`host`, `port`, `mode`)
and answers with the `hosts` command:

```json
{"event":"hostRequest","host":"api.example.com","port":443,"mode":"agent"}
{"id":7,"cmd":"hosts","allow":"api.example.com"}
{"id":8,"cmd":"hosts","deny":["ads.example.net"],"forget":"cdn.example.org"}
```

A grant covers the host's subdomains, as an `--allow-host` entry does, and lets the waiting
connections through; a deny refuses at once from then on, and a host's own deny outranks a grant of
its parent domain. An unanswered request is refused when its wait ends but stays `pending`, so a
later grant lets the app's next try through; at most 32 hosts wait at once. `forget` asks again next
time. The `hosts` answer, and `hostApproval` in the `desktop` command's, list each host with its
`state` (`pending`, `granted`, `denied`), who decided it (`by`: `person` or `agent`), its `port`
and the proxy's counts. Nothing is saved: the next launch asks again. A grant never reaches what the
proxy refuses on other grounds: the host's loopback, and ports off its list.

Robolectric unpacks about 160 MB of fonts, ICU data and hyphenation patterns into
`java.io.tmpdir` on every start that finds them missing, and a sandbox's temporary directory is
always new. So the first sandboxed launch boots the system image once, unsandboxed and with no app,
into `~/.cache/composeai/simulator/sandbox-runtime/` (about 6 s; its log is `warm-up.log`
there), and every sandboxed launch after binds that copy in read-only. An app cannot change what
the next app reads. A different simulator build or SDK warms a new copy.

`--blockers` lists what the APK uses that the simulator cannot run, and exits: a framework whose
engine is the app (React Native, Flutter or Unity where the simulator has no [route](#constraints)
for it, such as Unity's libraries off the [bionic route](design/SIMULATOR_BIONIC.md); `kind`
`framework`, listed first), native libraries
with no desktop build, and the Google Play services and Play APIs it calls, each `unavailable`,
`degrades` (the app's own fallback takes over: a crash reporter's NDK half, ads) or `simulated`.
`--desktop` prints the same before the window opens, the window's status line names the
`unavailable` ones, and the `desktop` command answers them as `blockers`.

```
android-simulator app.apk --blockers
{"apk":"app.apk","blockers":[{"kind":"native","name":"libsqlcipher.so","status":"unavailable",
  "detail":"no desktop build; loading it fails with UnsatisfiedLinkError"}, ...]}
```

The window's View menu shows the frame rate and how long a frame takes from capture to the
screen. The `desktop` command answers the same, with where the window is on the screen; `size`
(`widthDp`, `heightDp`) sizes it, `save` saves the app's data, `close` closes it.

The Device menu takes a screenshot of the screen as a PNG (⌘/Ctrl+Shift+S) or copies it to the
clipboard (⌘/Ctrl+Shift+C). It also records the screen (⌘/Ctrl+Shift+R, again to stop): as an MP4
when `ffmpeg` with `libx264` is on the `PATH`, else as an animated GIF. **Rotate** (⌘/Ctrl+Shift+O)
swaps the window's width and height. **Dark theme** and **Font size** change the device's display
settings (`uimode night`, `fontScale`). Screenshots go to `~/Pictures/Android Simulator` and
recordings to `~/Videos` (or `~/Movies`)`/Android Simulator`, each named for the app and the time.
The `desktop` command does the same: `screenshot: true` answers the PNG's path as `screenshot`, and
`record: true` / `false` starts and stops a recording, answering its path as `recording`.

```
→ {"id":1,"cmd":"desktop","size":{"widthDp":1000,"heightDp":640}}
← {"id":1,"ok":true,"result":{"framesPainted":2228,"fps":72.5,"latencyMsMedian":2.36,"latencyMsP90":3.18,"writeMs":0.107,"widthDp":412,"heightDp":732,"dpi":160,"scale":1.0,"panelX":494,"panelY":85,"profile":"…/android-simulator/apps/ee.schimke.composeai.samples.desktop","mirrors":1}}
```

`samples/desktop` is an app with one row for each of these, and the check that drives it with
real desktop input.

### A desktop app on apksim

On Linux the app of this window runs on [aglose's apksim](#apksim-the-default-on-linux-and-macs), like any other launch:

```
android-simulator --desktop app.apk
android-simulator --desktop app.apk --backend robolectric            # this repository's own simulator
android-simulator desktop install app.apk -- --backend robolectric   # for every launch from the menu
```

A launch that names no backend stays on Robolectric, and says why, for an app that

- has data here that the simulator's Android keystore encrypted, which apksim cannot take over;
- is opened from the computer's menu before apksim's build (about 420 MB) is on it. The build is fetched meanwhile, and
  the next launch has it. `desktop install` fetches it first.

The window, the sandbox and its proxy, links, shares, file pickers, the clipboard, `--control stdio` and the options of
this section are the same. The differences:

- **The data is apksim's own.** Each engine keeps an app's data in its own layout, so apksim's is in `apksim/` inside
  the app's profile. The first launch there starts from a copy of the data that the simulator kept, which stays as it
  is; from then on each has its own. With `--backend aglose`, an app whose data the simulator's Android keystore encrypted
  starts new, and the launch says so. `apksim/state` holds the converted classes, about 55 MB for a small app, so a later start is quick.
- **A phone app only.** A watch, TV, car, headset or glasses app, `--device`, `--project`, `--pair`, `--adb`, `--scenario`
  and `--install`, and an app opened from a simulator server, are refused with `--backend aglose`. Without
  it they stay in this simulator, and the launch says why. A desk clock is always this simulator's.
- **No home screen.** When Back or Home leaves the app, apksim shows a screen that a click leaves for the app again.
- **The microphone and the camera** are this computer's, allowed and shown as in the simulator.
- **The sound** is played by the window (`--audio host`, the default), as the sandbox has no speakers. `--audio mute` leaves it out.
- **What the window's menus ask that apksim has no command for** is refused in the status line.

### The 3D device view

**3D device** in the View menu (⌘/Ctrl+3) shows the device's body in perspective, three-quarters
on, with the app's live frame on its screen. Drag beside the body to turn it and use the wheel
there to zoom; **Face the screen** (⌘/Ctrl+0) turns it square on. A press, drag or wheel on the
drawn screen goes to the app where it lands on the device, at any angle. Resizing the window
resizes the picture, not the device, and **Rotate** turns the device inside it. The `desktop`
command answers `view` (`flat` or `3d`), and in 3D the `orbit`, the `body` and where its numbers
came from (`bodySource`).

A foldable (`--device foldable` or `foldable-folded`) is drawn round its own two screens: the
inner one across both halves on the front, the cover one on the back of the left half. Its hinge
follows the device's as `fold` turns it, frame by frame, with the app on the screen the device is
using, bent across the hinge while half-opened; as it shuts the view swings round to the cover
screen, and back as it opens. The Device menu's **Fold** item opens it flat (⇧⌘/Ctrl+U), half
opens it (⇧⌘/Ctrl+H) or closes it (⇧⌘/Ctrl+F). While the device is a foldable its screens are its
own: the window takes the size of the one in use rather than resizing the device, and **Rotate**
turns the device. In 3D the `desktop` command adds the `hinge` angle drawn and the `screen` in use.

A body is drawn from published dimensions: the screen size the device's frame stands for picks the
table's row (a Pixel 9 for 1080 × 2424), and any other size gets a generic body built round its
screen. Nothing on it is a vendor asset. The bodies and their table are ported from
[simee](https://github.com/kaeawc/simee) (MIT; `simulator/device-body/NOTICE`).

Filament draws it: the host build of filament-jni the simulator gives apps that use Filament
(`host-natives/filament`), fetched on first use like an app's, and Filament's own Java classes from
the distribution's `lib-filament/`, loaded apart from the CLI's classes. It needs EGL with OpenGL
ES 3 (Mesa's, or a GPU vendor's) on Linux; on macOS the build carries ANGLE. Without them the
menu item says why and the window stays flat. To look at every body,
`./gradlew :simulator-device-filament:renderBodies -PfilamentJniDir=<dir>` renders the table into
`simulator/device-filament/build/device-bodies`; `renderTurntable` (same options, plus
`-PscreenImage=<png>` for what the screen shows) renders each body turning a full circle, a
foldable opening first, as frames for a video in `build/turntables/<body>/`
(`ffmpeg -framerate 30 -i %03d.png -pix_fmt yuv420p turntable.mp4`). `-PbodyFilter=<text>` takes
only the bodies whose names hold it. The UI previews (`desktopPreviews`) render a sheet of bodies
and a foldable's turntable as GIFs, and the desktop window's 3D view of the `foldable` device
folding and opening, so a PR that changes how a body draws shows it.

### Installing an app

`desktop install` makes an APK an app of the desktop, for the current user and without root: an
entry in its menu, dock, Launchpad or Start menu, with the app's own name and icon, that opens it
with `--desktop`.

```
android-simulator desktop install app.apk                    # convert, read its label and icon, write its launcher
android-simulator desktop install app.apk -- --links open    # options every launch gets
android-simulator desktop list                               # package, label, version, launcher
android-simulator desktop run com.example.app                # what the launcher does, with its options
android-simulator desktop uninstall com.example.app          # the launcher and APK; the data stays
android-simulator desktop uninstall com.example.app --purge  # the data too
```

Install converts the APK first (`--prepare`; `--no-prepare` leaves it to the first launch), so a
launch from the menu starts in seconds, and a failed conversion installs nothing. Split APKs
(`.apks`, `.apkm`, `.xapk`) are merged first. The label and icon are the launcher activity's
(`MAIN` and `LAUNCHER`), else the application's, in the default language. An adaptive icon is
drawn from its layers: its background and foreground (vector paths, colours, linear and radial
gradients, insets, layer lists, shapes), the middle 72 of their 108 dp, in a circle (macOS: the
rounded square of Apple's icon grid). When it uses something that cannot be drawn here (a theme
attribute, a sweep gradient), the densest bitmap of at least 96 px is used instead; with neither,
the label's first letter. WebP bitmaps need an ImageIO WebP reader on the classpath.

What it writes, per OS:

| | Launcher | Icon |
|---|---|---|
| Linux | `$XDG_DATA_HOME/applications/android-simulator-<package>.desktop` (`desktop-file-validate` clean) | `$XDG_DATA_HOME/icons/hicolor/<n>x<n>/apps/android-simulator-<package>.png`, 48 to 512 px |
| macOS | `~/Applications/<Label>.app`: `Info.plist` with bundle id `ee.schimke.androidsimulator.<package>`, `CFBundleShortVersionString` and `CFBundleVersion` from `versionName` and `versionCode`, and a launcher script | `Contents/Resources/AppIcon.icns`, 16 to 1024 px |
| Windows | `Start menu/Programs/Android Simulator/<Label>.lnk`, made with PowerShell's `WScript.Shell`, running `launch.cmd` in the profile (a shortcut cannot set the environment) | `icon.ico` in the profile |

The launcher runs `bin/android-simulator --desktop <installed APK>` of the distribution that
installed it, or the installed CLI's own launcher (`/opt/android-simulator/bin/android-simulator`,
`android-simulator.exe`, the `.app`'s) when the CLI came from a release's installer
(`composeai.cli.launcher`; `--command` names another), with `JAVA_HOME`, `COMPOSE_PREVIEW_SIMULATOR_JAVA`,
`ANDROID_HOME` and `ANDROID_SDK_ROOT` as they were at install, since an app opened from a menu or
the Finder does not get the shell's environment. On macOS it also names the Dock's title and icon
(`-Xdock:name`, `-Xdock:icon`).

The installed APK (`app.apk`) and what install wrote (`install.json`) sit in the app's profile
directory, beside its data, so `uninstall` removes exactly those files and keeps the data unless
`--purge`. Installing again (a newer APK) replaces the APK and the launcher and keeps the data.

**One app, one window class.** `--desktop` sets the window's X11 `WM_CLASS` to
`android-simulator-<package>`, the `.desktop` entry's `StartupWMClass` and file name, so a dock
(GNOME, KDE, and XWayland generally) shows the running app under its own launcher and icon, not
as `java`. The window's icon is the app's launcher icon on every OS. The start script opens
`sun.awt.X11` to set it (`--add-opens`, on Linux only); a JVM started otherwise keeps AWT's class.

Not yet: a URL scheme registered for the app (links back into it, the design's row 3), file
associations for an installed app's own document types (`.apk` itself is `open --register`'s,
[below](#a-watch-face-on-the-desk)), a single running instance per app, and signing: the bundle is unsigned, which macOS
allows for a bundle written locally. The Windows shortcut has not been run on Windows.

## A watch face on the desk

`open` runs an APK the way it is meant to be seen: a watch face as a desk clock, anything else as
a desktop app (`--desktop`). Why and how, with measurements:
[`design/SIMULATOR_DESKTOP.md`](design/SIMULATOR_DESKTOP.md#a-watch-face-on-the-desk).

```
android-simulator open face.apk                       # a round desk clock
android-simulator open face.apk --size large --tray   # bigger, with a tray icon
android-simulator open face.apk --screensaver         # full screen until a key, click or move
android-simulator open face.apk --still ~/face.png    # no window: a still each minute, for a widget
android-simulator open app.apk                        # not a face: the same as --desktop app.apk
android-simulator open --register                     # "Open with" for .apk files (--default too)
```

A watch face is a Watch Face Format APK, or one with a watch face service (an
`android.service.wallpaper.WallpaperService` in the
`com.google.android.wearable.watchface.category.WATCH_FACE` category, as androidx's
`WatchFaceService` declares). Options after the APK go to the launch (`--desk-clock` and
`--form-factor wear`, set by `open`). A WFF APK may carry a `classes.dex` (the Android Gradle
plugin's debug builds do) and still be one: its `android:hasCode="false"` makes the platform ignore
it, and the simulator too.

**Watch Face Format faces need Google's Declarative Watch Face runtime**
(`DeclarativeWatchFaceRuntime.apk`, which this distribution cannot ship). `open` takes it as
needed: cached (`android-simulator dwf-runtime status`), or else pulled once from a Wear OS
emulator or watch on adb and cached. With neither, and no WFF compiler sidecar (`lib-rcjvm`), it
says so and stops, rather than show the simulator's demo face in the face's place. Use a recent
runtime: Wear OS 6.1's (`system-images;android-36.1;android-wear-signed`) runs CASINO G-SHARK and a
minimal WFF face; Wear OS 5's (API 34, August 2024) fails as its renderer starts, for any face.
Without an emulator that can run (no KVM, as in a container), the runtime is in the image's
`system` partition at `/system/priv-app/DeclarativeWatchFaceRuntimePrebuilt/`, from where
`dwf-runtime install --apk` takes it.

- **The window** is the face alone (no launcher, tiles or system UI), undecorated, on top of other
  windows (`--no-on-top`; the menu toggles it) and round: antialiased where the desktop composites
  translucent windows, else cut to an ellipse (`Window.setShape`), else square with the watch's
  black corners. On X11 without a compositor Java claims translucency it cannot show and the
  corners are black: `--window-shape clip` cuts the window instead. Drag it by the face; the wheel
  (or `+` / `-`) sizes it, as `--size small|medium|large|huge|<points>` does at launch. Its place
  and size are kept in the face's profile.
- **Right-click** for the menu: size, always on top, ambient now, back to the face, close.
- **Ambient.** With no pointer over the face for 15 s (`--ambient-after <s>`, 0 for never), the
  window minimized or hidden, or the screen locked (logind on Linux, the lock screen's process on
  Windows), the watch goes to ambient, and the pointer over the face wakes it. In ambient the
  simulator draws once a second (`composeai.simulator.dozeFrameMs`), so the sample face costs about
  1.5% of a core, and the window 1% (it was about 20% before).
- **Clicks** tap the face: one on a complication fires its tap action (`watchface op:tap`); a
  click in ambient only wakes, as a watch's first touch does. Escape goes back to the face from
  whatever a tap action opened.
- **`--tray`** adds a tray / menu-bar icon with the face drawn small, to show or hide the window.

**Style.** Right-click → Style lists what the face lets its wearer choose, as a watch's face
editor does: an androidx face's user style settings (a list as a submenu of its options, a
colour's with its swatch, an on/off as a check) and a Watch Face Format face's configurations and
flavors (presets of them). A choice applies at once (`watchface op:config`) and is kept in the
face's profile (`desk-clock-style.json`), put back each time the face starts; "Reset to the face's
defaults" forgets them. `--style <setting>=<option>` (repeatable) and `--flavor <id>` choose for one
launch, overriding the menu; the `desktop` command's `style` lists each setting's `value` and
`options`, and `"style":{"setting":"accent","option":"rose"}` (or `"flavor"`, or `"reset":true`)
chooses as the menu does.

**Complications, and the desktop's own data.** Right-click → Complications lists the face's slots
(by where they are: top, left, …) and what each can show:

| Choice | Shows |
| --- | --- |
| Face default | the slot's default, below |
| None | nothing: the slot empty |
| *Source* (this face) | one of the face APK's own `ComplicationDataSourceService`s, bound as a watch binds it (its tap action fires on a click) |
| Weather here (desktop) | the temperature and condition where the desktop is; a ranged value from the day's low to its high where the slot takes one |
| Sunrise / sunset (desktop) | the next of the two, in the host's clock format |
| Battery (desktop) | the host's battery level, and whether it is charging; offered only on a host with a battery |

A choice is kept in the face's profile (`desk-clock-complications.json`). `--complication
<slot>=<choice>` (repeatable) chooses for one launch, overriding the menu: `weather`, `battery`,
`sun`, `none`, or another APK's source as `<package>/<class>[@<type>]` (install it beside the face
with `--install`). A data source is asked for the first of the slot's types it takes, or `<type>`
(`SHORT_TEXT`, `RANGED_VALUE`, …). Left to their default, the slots get the face's own sources in
order (the simulator does not read an androidx face's default data source policy), then the
desktop's weather, battery and sun, by position: one slot's choice never moves another's default.
A Watch Face Format face names its slots' defaults (`DefaultProviderPolicy`), usually apps a
desktop does not have (a weather app's, Fitbit's steps): the desktop's data stands in for the
ones it has an equivalent for (a weather provider gets the weather, a solar or sunrise one the
sun, a battery one the battery), and the rest keep the face's own (the runtime's fallback, fed
the simulator's health data). The desktop's weather and sun show once there is a forecast; until
then the slot is the face's.

The watch also gets the desktop's data as a watch gets its phone's, whatever its slots show: the
host's time zone and 12/24-hour clock (`clock`), its battery level (`battery`, so a Watch Face
Format face's `[BATTERY_PERCENT]` is the laptop's) and the weather (`weather`: now, the next
hours and days, for `[WEATHER.*]`), refreshed every minute and half hour.

The weather is [Open-Meteo](https://open-meteo.com)'s: free, with no key or account, for
non-commercial use. `--weather <place>` names where (a place name, geocoded once with its
geocoding API, or `<lat>,<lon>`); by default it is the city of the host's time zone
(`Europe/London` → London; a zone with no city, such as `UTC`, gives no weather), and `--weather
off` asks for none. The request carries that place and a generic user agent, nothing else; the
unit is Fahrenheit where the host's locale reads it (the US), else Celsius. The free tier is
limited per IP address: when it refuses (`Daily API request limit exceeded`), the last forecast
stays and it asks again in 15 minutes. `ANDROID_SIMULATOR_OPEN_METEO_URL` points both APIs at
another server (a self-hosted Open-Meteo).

The `desktop` command answers for the desk clock too, with `deskClock`, `sizePt`, `screen`
(`on`, `ambient`), `shape`, `alwaysOnTop`, `hostLocked` and `complications` (each slot's `where`,
`choice` and what it `shows`, the weather's place and last report, the battery);
`"complication":{"slot":3,"choice":"sun"}` chooses as the menu does. `desktop install face.apk`
writes a launcher that runs `open`.

**Stills, for widgets.** `--still <png>` needs no display: the face is written to the PNG (beside
it, then renamed over it) on each minute (`--still-every <s>`), `--still-size` pixels across
(360), a disc on transparency (`--still-square` keeps the corners). Between stills the watch is in
ambient; each still wakes it, takes the awake face and puts it back to sleep (`--still-ambient`
writes the ambient face and never wakes; `--still-awake` stays awake, for stills a second apart).
Once a minute, the sample face costs 3.2% of a core for the simulator and 0.5% for the shell.
Anything that shows a picture and refreshes it can host it: a KDE Plasma or GNOME image widget,
Übersicht on macOS, a WidgetKit extension of your own, a status bar.

**Screensavers.** `--screensaver` (or `/s`) is the face full screen on black, closed by a key, a
click or moving the mouse, in ambient after a minute.
- *Windows:* `open` takes a `.scr`'s arguments: `/s` shows it, `/c` explains there are no settings,
  `/p <hwnd>` (the settings dialog's preview) draws nothing. A `.scr` must be an executable, so it
  is a launcher `.exe` (jpackage's) renamed, run with `ANDROID_SIMULATOR_SCR=1` and
  `ANDROID_SIMULATOR_SCR_APK=<face.apk>`; the release's `.bat` cannot be one.
- *xscreensaver:* add a hack line `android-simulator open /path/face.apk -root` (xscreensaver passes
  `-window-id`, or sets `$XSCREENSAVER_WINDOW`). Java cannot draw into xscreensaver's window, so a
  still is written every second and ImageMagick's `display -window` puts it there; ImageMagick must
  be installed.
- *Live wallpaper:* Lively Wallpaper (Windows) can host `--screensaver` as an application
  wallpaper, xwinwrap can on X11, and a KDE Plasma wallpaper can show the `--still` image. macOS
  has no public live wallpaper API.

**Open with.** `open --register` makes android-simulator an "Open with" choice for `.apk` files,
for this user: a `NoDisplay` desktop entry for `application/vnd.android.package-archive` (and the
type's `*.apk` glob, for a system without it) on Linux; `~/Applications/Android Simulator.app`,
which declares `com.android.package-archive` at rank `Alternate`, on macOS (the Finder's file
arrives as an Apple Event, which `open` waits for); an `AndroidSimulator.apk` ProgID in
`HKCU\Software\Classes\.apk\OpenWithProgids` on Windows. `--default` also makes it the default
(`xdg-mime default`, or `.apk`'s class on Windows; on macOS, Get Info's "Change All").
`open --unregister` removes what it wrote (`associations.json` beside the installed apps). macOS
and Windows are covered by tests of what is written, not by a run.

`samples/watchface` is a face to try it with, and its `usability/` check drives the desk clock with
real desktop input.

## As a device: adb and Android Studio

`android-simulator` with no APK boots the device itself: the system UI with nothing installed,
the phone's home screen or, with `--form-factor wear`, the watch face. Underneath it is a
generated package with a manifest and nothing else (`SystemApk`), and `:simulator-host`'s
`NoAppActivity` stands in for a launcher activity and finishes at once, so the home screen is what
shows.

`--adb` goes further: the simulator becomes a device adb and Android Studio see, the way they see
an emulator.

```
android-simulator --adb                          # emulator-5554, a phone, nothing installed
android-simulator --adb --form-factor wear       # a watch
android-simulator --adb app.apk                  # with app.apk installed (not started)
android-simulator --adb --project ~/src/myapp --module wear   # the module built once, then installed

adb devices                                           # emulator-5554  device
adb install app-debug.apk                             # Performing Streamed Install / Success
adb shell am start -n com.example/.MainActivity       # Starting: Intent { cmp=com.example/.MainActivity }
adb exec-out screencap -p > screen.png
adb shell am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE \
    --es operation add-tile --ecn component com.example/.MyTileService
adb uninstall com.example
```

With `--project`, the module's APK is built with Gradle once, as Android Studio's Run builds it,
and installed on the device once it is up; there is no `reload`, so `--live` is refused. Rebuild
and `adb install -r` to update it.

```
android-simulator --adb   (this process: the device)
 ├─ adb transport   127.0.0.1:5555    the adbd protocol: shell (v1, v2), exec, abb_exec, sync
 ├─ console         127.0.0.1:5554    avd name/path/id, geo fix, power, rotate, fold, unfold, kill
 ├─ emulator gRPC   127.0.0.1:8554    EmulatorController: display frames, touch, keys
 │   └─ discovery file  <registration dir>/pid_<pid>.ini, AVD dir with config.ini
 └─ simulator JVM   --control stdio   what runs on the device; replaced on install
```

**Screen and input.** The device has a screen two ways, both live and both taking input, and
they show the same simulator. With a display, the simulator's own window opens as it does
without `--adb`: mouse and keyboard drive it (right-click is Back), and an install closes it and
opens the next simulator's in its place. Headless, or from Android Studio, the emulator gRPC
endpoint below streams the display and takes touches and keys, which is what Studio's Running
Devices window draws and sends. Input from adb (`input tap`), the window and gRPC all reach the
one app, so a person can watch and use the device while a tool drives it.

![A click in the window on the installed app's icon launches it](design/evidence/simulator-adb/window-click-launches-app.png)
![Over gRPC: the streamed frames as a streamed tap opens Now Playing and GoBack closes it](design/evidence/simulator-adb/grpc-stream-touch-back.png)

**Finding it.** Like an emulator it takes the first free port pair from 5554/5555 (free meaning
nothing answers on 127.0.0.1, so a running emulator's ports are skipped; with its gRPC port free
too), tells a
running adb server about itself (`host:emulator:5555`), and is found by one started later, which
scans 5555–5585. Its serial is `emulator-<console port>`, and `getprop` answers as an emulator's
system image does (`ro.kernel.qemu`, `ro.boot.qemu.avd_name`, `sys.boot_completed` once the
simulator is up, `ro.build.characteristics` with `watch` on a watch). `adb connect localhost:5555`
also works. With `--control stdio` the device announces itself on the channel too:
`{"event":"device","serial":"emulator-5554","adbPort":5555,"consolePort":5554,"grpcPort":8554,"avd":…,"formFactor":…}`,
then `installed` / `uninstalled` (`package`) as packages come and go, and `installFailed`
(`apk`, `error`) when an APK given to `launch --adb` cannot be installed. An APK given to `launch
--adb` is installed before the device boots, so the device boots once, on it; one that cannot be
installed leaves the device empty.

**Installing.** A Robolectric sandbox is built around one APK, so the device is this process and
the simulator is what runs on it: `adb install` (streamed with `abb_exec`, `exec:cmd package`, or
pushed then `pm install`), the session commands Studio and `install-multiple` use
(`install-create`, `install-write`, `install-commit`), and `uninstall` each stop the simulator
and boot one on the new package (or on the system package again). The adb connection stays up
across it. The new simulator boots as a device does after an install: the app is installed, not
started, so the home screen or watch face shows until `am start` (or a tap on its icon). One app
at a time: a second install replaces the first, except an instrumentation APK, which is
installed [beside it](#helper-apks-beside-the-app). A split install (`install-multiple`) is merged
into one APK first, as `launch` merges [split APKs](#split-apks-apks-apkm-xapk). The first install of an APK converts its dex, as `launch` does, so
it takes as long as a first `launch` (a minute or two); a repeat install of the same APK starts in
seconds.

**The shell.** `adb shell` (one command, a `;` / `&&` / `||` sequence, `| grep` / `| head` /
`| tail` filters, `2>/dev/null`, `> file`) and an interactive `adb shell`. The device answers
packages (`pm list packages`, `pm path`, `pm list features`, `pm resolve-activity --brief`),
`getprop`, `screencap`, `echo`/`id`/`true`, `date` (and `date +%s`), `export` (ignored) and
`exec`, `logcat`, and the files below itself; everything else goes to
the simulator's [adb equivalents](#adb-equivalents), and its JSON answer is printed as a device
prints it where tools read the text (`Starting: Intent { … }`, `Broadcast completed: …`,
`Physical size: 540x960`, a setting's value), and otherwise as the JSON.

`dumpsys window`, `dumpsys activity` and `dumpsys input_method` print the lines tools read off a
device first (`mCurrentFocus=`, `mFocusedApp=`, `topResumedActivity=`, `mInputShown=`), then the
simulator's JSON. `pidof <package>` is the simulator JVM's pid while the package has an activity or
service up, and nothing (exit 1) after `am force-stop`.

**Logcat.** `adb logcat` prints the log and then follows it, each entry as the app logs it, until
the client closes the stream; `-d` dumps, `-t N` dumps the last N, `-T N` follows from the last N,
`-c` clears, `-m N` stops after N. Filterspecs (`TAG:LEVEL`, `*:LEVEL`, `-s`) and `-e REGEX`
filter; `-v` takes `threadtime` (the default), `long`, `brief`, `time`, `tag`, `process` and
`raw`, with the `epoch` and `year` modifiers (`color`, `uid` and the like change nothing), or `--proto` (below); `-b`,
`--pid` and `--uid` are accepted, as there is one buffer and one process. Android Studio's Logcat
window runs `date +%s`, then follows with `logcat -v long -v epoch -T N`, or on API 36 and later
`logcat --proto -T N`: each entry a little-endian 64-bit length and a `LogcatEntryProto`, with
the installed package as its `process_name`. Studio reads both as from a device. The simulator
follows once, unfiltered, and the device hands each entry to every follower in its own filter and
format, so Studio and a terminal can follow at once; an install's new simulator follows for them
too, and the simulator stops following when the last one leaves. An entry logged as a follower
starts, in both the printed log and the stream, is printed once. The pid is the simulator JVM's
(Robolectric's `Process.myPid()` is 0), which is also the pid `track-jdwp` lists and whose
`HELO` names the installed package ([Debugging](#debugging-jdwp)); Studio learns process names
that way, so its text formats can show the package rather than `pid-N` (not yet checked against
Studio's `package:mine` filter). `adb push` / `pull`
and `ls`, `rm`, `mkdir`, `cat` reach `/data/local/tmp` and `/sdcard`, kept under the device's
directory in the cache; an app's private files are `run-as`, which the simulator answers. A
native binary pushed there (Studio's deployer) does not run: `can't execute`, exit 126.

**Android Studio.** Studio lists the device under its serial, installs and launches through the
commands above, and finds the emulator gRPC endpoint through the discovery file every emulator
writes (`$XDG_RUNTIME_DIR/avd/running` on Linux, `~/Library/Caches/TemporaryItems/avd/running` on
macOS, `%LOCALAPPDATA%\Temp\avd\running` on Windows) beside an AVD directory whose `config.ini`
gives the display (`hw.lcd.*`), device type (`tag.id=android-wear`, `ai-glasses`, `google-xr`,
`android-automotive`, `android-tv`), hinge and posture definitions on foldables (`--device foldable`
/ `foldable-folded`), touchpad capabilities on AI glasses (`--form-factor glimmer`), and virtual
sensors. Studio reads that directory before it embeds the device and drops it from Running Devices
without all of: `config.ini`, the `hardware-qemu.ini` a running emulator writes (its
`android.sdk.root` is the AVD directory itself here), and `image.sysdir.1`'s `source.properties`
with the API level. The endpoint implements `EmulatorController` and `UiController` from Studio's
own `emulator_controller.proto` and `ui_controller_service.proto`
(`com.android.tools.emulator:proto`), with the discovery file's token:

| RPC | Simulator |
| --- | --- |
| `getStatus`, `getVmState`, `setVmState` | booted state, hardware/platform config, `getprop`, `multidisplay=available`; shut down or reboot |
| `getDisplayConfigurations`, `setDisplayConfigurations` | lists all displays and adds, resizes, or removes secondary displays (`displays`) |
| `getDisplayMode`, `setDisplayMode` | resizable device presets (`PHONE`, `FOLDABLE`, `TABLET`, `DESKTOP`) via `device` |
| `setPosture`, `getPhysicalModel`, `setPhysicalModel`, `streamPhysicalModel` | foldable posture (`POSTURE`), hinge angle (`HINGE_ANGLE0..2` via `fold`, folding/unfolding between cover and inner screens and updating `TYPE_HINGE_ANGLE`), rotation (`ROTATION`), heart rate (`HEART_RATE`), wrist tilt (`WRIST_TILT`), environmental sensors (`TEMPERATURE`, `PROXIMITY`, `LIGHT`, `PRESSURE`, `HUMIDITY`, `MAGNETIC_FIELD`), and live physical-model streams |
| `getScreenshot`, `streamScreenshot` | `screenshot`, as PNG, RGB888 or RGBA8888, scaled to fit the requested size; reports `format.rotation`, `format.displayMode`, and `format.foldedDisplay`; writes a local client's shared-memory file when named |
| `sendTouch`, `sendMouse`, `sendKey`, `injectWheel`, `streamInputEvent` | single- and multi-touch `touch` (pinch-to-zoom via `pointerDown`/`pointerUp`/`pointers`), `pen`, `key` (W3C key names, Wear stem aliases, and ≥500 ms hold → `longPress`) / `text`, `AndroidEvent` (`EV_KEY` and `EV_SW` `SW_LID`), wheel (`rotary` on Wear, `touchpad` swipe on Glimmer, `scroll` elsewhere), and `TouchpadEvent` (streaming `touchpad` down/move/up). On `glimmer` (AI glasses), clicks/drags on the viewport and navigation keys also route to the glasses touchpad |
| `getBattery`, `setBattery`, `getGps`, `setGps` | `battery` (level, charger, status, health, present) and `location` |
| `getClipboard`, `setClipboard`, `streamClipboard` | `clipboard` read, write, and live stream |
| `sendSms`, `sendFingerprint` | `sms` delivery and `biometric` prompt authentication |
| `getSensor`, `setSensor`, `streamSensor`, `getBrightness`, `setBrightness`, `getMicrophoneState`, `setMicrophoneState` | `sensor` (unary and streaming), `settings system screen_brightness`, and host microphone passthrough (`microphone`) |
| `streamAudio`, `injectAudio` | live speaker PCM stream (`audio` `pull`, resampled and converted to requested `S16`/`U8` mono/stereo) and live microphone PCM injection (`microphone`) |
| `getLogcat`, `streamLogcat`, `streamNotification` | unary and live logcat (`Text` or `Parsed`) and live notifications (boot completed, posture, display power mode, display config changes, brightness, microphone) |
| `UiController` (`showExtendedControls`, `closeExtendedControls`, `setUiTheme`, `getUserConfig`) | extended-controls state and UI theme configuration |
| `sendPhone`, `setPhoneNumber` | simulated voice call lifecycle (init, accept, hold, resume, disconnect/reject) and device phone number (`telephony`, updating `TelephonyManager` state/listeners and broadcasting `android.intent.action.PHONE_STATE`), shared with console `gsm call`/`accept`/`hold`/`cancel`/`list` |
| `getXrOptions`, `setXrOptions`, XR `InputEvent`s | XR passthrough/environment options (`xr` `passthroughOpacity`, `Notification.xrOptions`), hand/eye pointers, head pose/movement/velocity, and `RECENTER` (`xr` `action=reset` + zeroed `head`) |
| `getEnvironment`, `setEnvironment`, `getHostCameras`, `rotateVirtualSceneCamera`, `setVirtualSceneCameraVelocity` | device environment variables, virtual scene camera listing, and XR virtual camera rotation/velocity (`UNIMPLEMENTED` on non-XR form factors) |
| `SnapshotService` (`listSnapshots`, `saveSnapshot`, `loadSnapshot`, `deleteSnapshot`, `getScreenshot`, `updateSnapshot`) | per-AVD snapshots stored under `snapshots/<id>/` via `snapshotData` and `screenshot`, restored on `loadSnapshot` |

The emulator console (`telnet localhost 5554` and `adb emu …`; `~/.emulator_console_auth_token` is
created automatically when absent so `adb emu` prints command output) supports `avd`, `fold`,
`unfold`, `posture`, `resize-display`, `rotate`, `geo fix` (velocity in knots, as the emulator's) and
`geo nmea` (a `$GPGGA` or `$GPRMC` sentence, as Android Studio's GPX/KML playback sends), `power`, `sms send`, `finger`, `sensor`,
`physics`, `network`, `gsm` (`status`, `data`, `call`, `accept`, `hold`, `cancel`, `list`),
`multidisplay`, `screenrecord screenshot`, `event`, `restart`, `ping`, and `kill`.

Studio's channel has no decompressors, not even `identity`, and grpc-java's server always names
`grpc-encoding: identity` in its response headers, which fails every call ("Can't find decompressor
for identity"); the endpoint drops that header, as the emulator's own server never sends it.

Everything else answers `UNIMPLEMENTED`. **Verified here** with real `adb` 37 (devices, shell and
exit codes, streamed install, `am start`, `screencap`, push / pull, interactive shell, uninstall,
`DEBUG_SURFACE`) and a gRPC client built on Studio's stubs (status, displays, screenshots in each
format, the frame stream, mouse input, the token check), the stream following a streamed touch
tap and a `GoBack` key, and a real mouse click in the simulator's window under a virtual X
display. Studio's Device Settings panel (Dark Theme, Font Size, Display Size, Show Layout Bounds)
is adb shell: `cmd uimode night`, `settings get|put system font_scale`, `wm density` and
`setprop debug.layout` with its `service call` poke, each answered as a device does
([adb equivalents](#adb-equivalents)). The volume keys step the media volume (`AudioManager`, after
the app has seen the key) and show the phone's volume panel with `--launcher`.

![Over adb and gRPC as Studio sends them: Dark Theme on (the sample's chat follows it, the keyboard too); Show Layout Bounds; Volume Up's panel; Rotate Right](design/evidence/simulator-adb/studio-device-settings.png)

**Verified with Android Studio** (2026.1.1 preview, macOS, beside a running emulator):
the device appears in Device Manager and Running Devices, which streams the display and takes
clicks and drags; a drag in from an edge is [the Back gesture](#back). Studio's process tracker, a native binary, cannot run (`can't execute`, logged
and harmless). The host process stays out of the macOS Dock and app switcher
(`apple.awt.UIElement`); only the simulator's window is an app there.

### Helper APKs beside the app

Tools that drive a device over adb often install a small APK of their own and run its
`Instrumentation` to read the screen and inject input through `UiAutomation`, faster than
`uiautomator dump` and `input`. The device takes such an APK without giving up the app:

```
adb install app.apk                                     # the app; the simulator boots on it
adb install helper.apk                                  # beside it: nothing restarts
adb shell pm list instrumentation                       # instrumentation:com.example.helper/.Snapshot …
adb shell am instrument -w -e key value com.example.helper/.Snapshot
adb shell am force-stop com.example.helper              # its runs end; the app is left alone
```

An APK goes beside the app when its manifest has no launcher activity (`androidx.test.core`'s own
do not count) and it either declares an `<instrumentation>` or has nothing else the simulator shows
(a tile, a watch face, a widget, a wallpaper, a car app). A helper can so come as two APKs, a server
and the test APK that instruments it, as Maestro's and Appium's do. `am start` of an activity in a
package kept beside the app makes that package the app. `am instrument` runs a helper inside the
simulator that is up, on classes, resources and a data directory of its own, and prints
`INSTRUMENTATION_STATUS`, `INSTRUMENTATION_RESULT` and `INSTRUMENTATION_CODE` as `am` does (`-r`,
`-w` and `-e` are honoured), or `-m`'s protocol buffer. Starting one ends the run before it of the
same package. A TCP server it opens is on the simulator host's loopback, where `adb forward` finds
it. Its `UiAutomation` reads the app's windows (`getWindows()`, from
simulated API 34, with each window's nodes at their place on the screen; `getRootInActiveWindow()`)
and injects touches and keys.

What differs from a device:

- The helper shares the simulator's JVM. An exception it does not catch ends its run
  (`shortMsg` in the result) and not the app, but `System.exit` or a leaked thread is the
  simulator's too.
- It must instrument its own package or another beside the app. A test APK that instruments the app
  installs, but `am instrument` refuses it, and so Gradle's `connectedAndroidTest` fails: run an
  app's tests with `--instrument`.
- The device and the host share one loopback, so `adb forward tcp:N tcp:N` with the same port twice
  clashes with the server it forwards to.
- A `LocalServerSocket` is a Unix domain socket of the host's, reached with
  `adb forward tcp:N localabstract:<name>`. Its read timeouts and passing file descriptors are not
  supported.
- An APK that is only an input method is refused, as the simulator has its own keyboard.

Tried unmodified, against `samples/accessibility`:

| Tool | Works | Does not |
| --- | --- | --- |
| [agent-device](https://github.com/callstack/agent-device) 0.22.10 | opening, reading, filling, pressing, scrolling and closing an app | |
| [Maestro](https://github.com/mobile-dev-inc/Maestro) 2.14.0 | launching (with `clearState`), tapping by text and id, long and double taps, text, scrolling, swiping, back and home, orientation, location, airplane mode, links, screenshots, recording | `inputText` with characters outside ASCII (Maestro types those through an input method of its own) |
| [Appium](https://appium.io) 4.1.0, UiAutomator2 driver 10.8.8 | finding by id, accessibility id, XPath and `UiSelector`, clicking, typing, `UiScrollable`, W3C gestures, page source, screenshots, starting activities | a session without `appium:skipDeviceInitialization`: Appium's settings app has a launcher activity and so replaces the app |
| [mobile-mcp](https://github.com/mobile-next/mobile-mcp) 1.0.23 | listing the device, launching and stopping apps, reading the screen, tapping, typing, buttons, orientation, screenshots | |
| [uiautomator2](https://github.com/openatx/uiautomator2) 3.15.2 (Python) | selectors, XPath, clicking, `set_text`, scrolling, swiping, dragging, the clipboard, orientation, keys, page source, screenshots, starting and stopping apps | `send_keys`, which installs an input method (`set_text` does not) |
| [scrcpy](https://github.com/Genymobile/scrcpy) 5.0 and 3.3.4 | live H.264 video, recording, taps, typing and BACK from its window | `--no-audio`; the host's `ffmpeg` with `libx264`; see [mirroring](#mirroring-the-screen-scrcpy) |

A session of Appium's:

```json
{"platformName": "Android", "appium:automationName": "UiAutomator2", "appium:udid": "emulator-5554",
 "appium:appPackage": "com.example.app", "appium:appActivity": ".MainActivity",
 "appium:noReset": true, "appium:skipDeviceInitialization": true}
```

### Servers run with `app_process`

`adb shell CLASSPATH=<file> app_process / <class> [args]` runs the class's `main` from an APK, a jar
of dex files or a bare `.dex` pushed to `/data/local/tmp`, as a device does for tools that need the
shell user rather than an app: Python's uiautomator2 and mobile-mcp start their servers this way. The file is
converted once, and the program runs in the simulator's JVM beside the app, in a class loader and on
threads of its own. `UiAutomation` and `ActivityThread.systemMain()` give it the running device.

What a program does to its process it does to itself alone: `System.exit`, standard input and
output, system properties, the main looper and `Runtime.exec` (which runs a command of this device's
shell). `ps -A` lists it with a pid of its own, `kill` and `pkill` end it, as does closing the
`adb shell` it runs in, and the sockets it listens on close with it. Paths under `/data/local/tmp`
and `/sdcard` that it opens are the device's files.

What differs: a thread that neither ends nor sleeps when interrupted outlives its process, native
libraries are not loaded, and `--zygote` is refused.

#### Mirroring the screen (scrcpy)

```
scrcpy -s emulator-5554 --no-audio                       # a window that shows and drives the app
scrcpy -s emulator-5554 --no-audio --no-window -r a.mp4  # a recording
```

A server that mirrors the screen makes a virtual display that shows another one
(`DisplayManager.createVirtualDisplay` with a display to mirror) on the input surface of an H.264
`MediaCodec`. Both work here: the encoder is the host's `ffmpeg` with `libx264`, which must be on the
`PATH`. A frame is sent when the screen changes, up to 30 a second, and about 0.1 s passes from a tap
in scrcpy's window to its effect there.

- **Android 17 and rotation:** scrcpy, up to 5.0, asks Android 17 for the wrong display events and
  does not see the screen turn. Its own reset (MOD+Shift+r) shows the new size; until then the picture is
  fitted into the old one, and taps land in the wrong place.
- **Recording:** scrcpy 5.0 can crash as a recording starts (about 1 in 10 here). It uses the file
  before it has opened it when the first frame comes quickly. Run it again.
- **Not supported:** audio, so scrcpy stops at once without `--no-audio`; other codecs (`--video-codec=h265`, `av1`); scrcpy
  before 2.2, which uses calls that Android 14 removed; and an app's own encoder fed by a surface it
  draws on itself.

### Android Studio's Wear run configurations

Studio launches a Wear surface with `am broadcast`s to the watch's system UI (its
`AndroidTile`, `AndroidWearWidget`, `AndroidComplication` and `AndroidWatchFaceConfigurationExecutor`).
Every launch first asks `DEBUG_SURFACE version` and refuses a device that answers below 2. A
**Debug** launch wraps the same commands in `am set-debug-app -w` / `DEBUG_SURFACE set-debug-app`
and their `clear-debug-app` counterparts. Each sequence below was replayed over `adb shell` against
`launch --adb --form-factor wear`, with a test APK carrying a tile, a stub Wear Widget service, a
complication data source and an androidx watch face:

| Run configuration | Studio sends | Simulator |
| --- | --- | --- |
| Wear OS Tile | `version`; `add-tile --ecn component` (reads `Index=[n]`); `DEBUG_SYSUI show-tile --ei index n`; on stop `remove-tile` | tile added to the carousel and shown |
| Wear OS Widget | `dumpsys package …protolayout.renderer` (needs ≥ 1.6.1); `version`; `add-tile --ecn component`; `DEBUG_SYSUI show-tile`; on stop `remove-tile` | widget added to the carousel's widgets page and shown |
| Wear OS Complication | `version` (≥ 2); `set-complication --ecn component --ecn watchface --ei slot --ei type` per slot; `DEBUG_SYSUI show-watchface`; on stop `unset-complication`, `unset-watchface` | the source bound to the slot of the app's face, or shown on the demo face when the named face is Studio's own test face (another package: the simulator runs one) |
| Wear OS Watch Face | `version` (≥ 2); `set-watchface --ecn component`; `DEBUG_SYSUI show-watchface`; on stop `unset-watchface` | the app's androidx face hosted |
| Watch Face Format face | `version` (≥ 4); `set-watchface --es watchFaceId` | hosted via `--dwf-runtime` (`DeclarativeWatchFaceRuntime.apk`) or built-in WFF→RemoteCompose compilation |

**Not yet:** `--pair` with `--adb`; `adb root` (it reports already root). `adb forward tcp:… tcp:…` and `adb reverse tcp:… tcp:…` (including
`tcp:0`, `norebind`, `--list`, `--remove`, and `--remove-all`) are supported over loopback.

### Debugging (JDWP)

The app's code runs on a real host JVM (its dex converted to JVM classes), so a Java debugger
attaches to it the way it attaches to any JVM: through the JDK's own JDWP agent, on a loopback
port.

```
android-simulator app.apk --debug                 # JDWP on a free port, printed on stderr
android-simulator app.apk --debug-port 5005       # on 5005: IntelliJ's "Remote JVM Debug"
android-simulator app.apk --wait-for-debugger     # stopped before main until one attaches
jdb -attach 127.0.0.1:5005
```

`--wait-for-debugger` is `suspend=y`: the JVM stops before anything runs (Robolectric's setup,
`Application.onCreate()`, the first activity) until a debugger attaches and resumes it, so a
breakpoint in `onCreate` hits on the first launch. With several simulator JVMs (`--pair`,
`--app`) each gets a free port of its own; `--debug-port` is the first's.

**On the `--adb` device** every simulator JVM runs the agent, and adb reaches it the way it
reaches an app on a device: `track-jdwp` (and `track-app`, adb's protobuf of the same) lists the
simulator JVM's pid, and `jdwp:<pid>` is its debugger connection.

```
adb jdwp                                          # 41234 (the simulator JVM's pid)
adb forward tcp:8700 jdwp:41234
jdb -attach localhost:8700
adb shell am set-debug-app -w com.example         # the next am start waits for a debugger
adb shell am start -n com.example/.MainActivity   # or am start -D …, as Studio's Debug runs it
```

`am start -D`, or an `am start` after `am set-debug-app -w` names the installed app, starts the
app's process again stopped until a debugger attaches, as a device starts a new process for a
debug launch: `track-jdwp` lists the new pid at once, and the activity starts once the debugger
lets the JVM run. `am start` returns at once, as on a device; other commands wait for the app
meanwhile. `set-debug-app` without `--persistent` is used up by that launch. Only `am start`
waits: a tile or watch face Studio debugs on a watch runs in the process already running, which
the debugger attaches to all the same.

ART also answers DDM (JDWP command set `0xc7`), which ddmlib and Android Studio use to name a
process (`HELO`) and ask what it supports (`FEAT`). HotSpot has no DDM, so the device answers it
for the JVM: `HELO` gives the pid, the installed package as the app and process name, and the ABI,
and every other chunk (heap, thread and allocation tracking) an empty reply. Everything else on
`jdwp:` passes to the JVM untouched. Like ART, the device counts a debugger only once a
connection sends a command that is not DDM, as ddmlib keeps a DDM-only connection to every
debuggable process it sees.

What a debugger sees:

- **Breakpoints and line numbers.** The converter keeps the dex's line tables and each class's
  source file, so a breakpoint on a line of a Kotlin or Java source hits and a frame reads
  `ComposeActivity.onCreate (ComposeActivity.kt:44)`. Local variable names and Kotlin's inline
  function mappings (`SourceDebugExtension`) do not come through: `locals` has none, and a line
  inside an inlined lambda maps to the caller. A release build's R8 output also needs its mapping
  file, as on a device.
- **Stacks.** Below the app's frames are Robolectric's and the simulator's (`org.robolectric.*`,
  `ee.schimke.composeai.simulator.*`) where a device shows `android.app.ActivityThread`'s, and
  framework classes are Robolectric's instrumented copies of `android-all`: stepping into one
  steps into its JVM build, whose sources an IDE does not attach by default.
- **One debugger at a time.** HotSpot's agent serves one connection; a second `jdwp:` (or a
  second `jdb -attach`) is not answered while the first is attached, and the device closes it
  after ten seconds. Studio's own DDM connection to the process
  is one: with Studio connected, attach from Studio.
- **Not in the desktop sandbox.** A sandboxed `--desktop` app cannot open a loopback port, so
  `--debug` with it fails; add `--no-sandbox` to debug it.
- **No standby while debugging.** `--debug` turns off `--standby` (and `--project`'s default
  standby): the second JVM's agent would need the port the running one holds. `restart` and
  `reload` still keep it, as the old JVM is stopped before the new one starts.
- **Hot swap.** The debugger's own class redefinition works within the JVM's limits (method
  bodies); [Hot swap](#hot-swap) is the simulator's richer route.

Not yet: `am start -N` (native debugging), `am attach-agent`, `am profile` and DDM's heap and
method tracing.

## On a simulator service

`android-simulator remote` uses a deployed `simulator-service`
([SIMULATOR_SERVICE.md](SIMULATOR_SERVICE.md)), by default `https://sim.coo.ee`, in two ways:
run an app there and drive it from here, or download its APKs and run them here.

```sh
android-simulator remote login                  # sign in through the browser, once a week
android-simulator remote apps                   # what you may start ([download]: and download)
android-simulator remote run confetti --mode paired --window
android-simulator remote local confetti --mode paired
```

**Running there.** `remote run <app> [--mode phone|watch|paired] [--version <tag>]` starts a session
on the service and speaks `--control stdio` to it: commands on stdin, replies (with your own `id`s)
and events on stdout, `launch` and one `ready` per device when it is live, as a local launch prints
them. So the session daemon drives it too:

```sh
android-simulator start --server sim.coo.ee confetti --mode paired
android-simulator cmd --device phone tap --text Next
android-simulator cmd --device watch screenshot --path watch.png
android-simulator stop
```

What it may do is the service's decision. The operator's token gets the operator tier, and a
signed-in account the viewer tier (input and reading the screen); `ready` lists the commands
allowed. `screenshot` with a `path` is fetched and written here, since the service never writes
host paths, and `quit` ends the session. `--window` shows the screens in a desktop window and sends
the mouse, wheel and keys as the service's own page does; `--keep` leaves the session running when
the command ends. Commands, events and frames go over the session's WebSocket; where a proxy drops
WebSocket upgrades, `remote run` says so and falls back to REST (`--transport rest` asks for it).
Commands and screenshots still work then, but events do not arrive.

The debug tools need no flags there: at the operator tier, `leaks` (`status`, `analyze`, `clear`;
the dump stays on the service and is deleted), `strictMode` (with `op: enable`) and `http` (its
`logcat` level, `record`, `clear`, `limit` and `exchange`; credential headers redacted, no HAR or
NetLog paths) are allowed, and `logcat` reads what they write. So are the app's storage commands, `prefs`,
`datastore` and `db`, with stores named rather than given as paths (a `prefs set` names its value's type
`valueType`, since a command's `type` is its envelope's); the service's page shows them
in its **Storage** tab. See
[Debug tools without them in the APK](#debug-tools-without-them-in-the-apk).

**As an adb device.** `remote adb <app> [--mode phone|watch|…] [--version <tag>] [--port <n>]`
asks you to allow one session in your browser, starts it on the service as an
[adb device](#as-a-device-adb-and-android-studio) and runs `adb connect` to it here, so whatever
drives a device through adb drives the hosted one:

```sh
android-simulator remote adb confetti      # prints the device's serial, 127.0.0.1:<port>
adb -s 127.0.0.1:<port> install other.apk
maestro --device 127.0.0.1:<port> test flow.yaml
scrcpy -s 127.0.0.1:<port> --no-audio
```

The app is installed and the device shows its home screen, as with `--adb`: `am start` opens it. The
serial is the one line on stdout, printed once the device is ready; the rest goes to stderr. The
command runs until Ctrl-C, which disconnects adb and ends the session. The session also ends at its
time limit, or after ten minutes with nothing sent to it. `--no-connect` leaves `adb connect` to you.

- You allow each session: the command opens a page of the service, where you are signed in with
  GitHub, and that page and the terminal show the same short code. Allow it only when they match.
  The app's config on the service must have `"adb": true` and name your account in `"adbUsers"`
  ([SIMULATOR_SERVICE.md](SIMULATOR_SERVICE.md#adb-to-a-session)).
- It uses no token: not the operator's, nor the one `remote login` saved. What you allow starts one
  session, of 30 minutes at most, and leaves nothing behind that could start another.
- One device: no `paired`, and no session already running can become one.
- It needs a WebSocket to the service. A proxy that drops upgrades stops it, and there is no
  fallback.
- The port is on this machine's loopback with no authentication, as an emulator's is: any user of
  this machine can connect to it while the command runs.
- Treat the device as you would any you plug in: `adb reverse` lets what runs there reach the
  address here that you name, and only that.
- `adb forward` reaches ports inside the session's jail, not the service's host.

**Running here.** `remote pull <app> [--device phone|watch] [--version <tag>] [-o <dir>]` downloads an
app's APKs and keeps each only if its SHA-256 is the one the service sent. `remote local <app>
[--mode …] [launch flags…]` downloads them to the cache and runs them as `android-simulator
<phone.apk> [--pair <watch.apk>] [launch flags…]` would. Nothing is converted on the service: the
local simulator converts and caches the APKs as it does any other. An app's operator decides whether
it may be downloaded (its config's `"download": true`); the operator always may.

#### Joining a session someone shared

On a session's page, **Share with an agent** makes a link, `https://<server>/agent#<session>.<token>`.
Give it to the MCP tool `simulator_attach` (`link`), or:

```sh
android-simulator remote attach - --name Claude   # reads the link from stdin's first line
```

It then speaks `--control stdio` as `remote run` does, beside the person at the page: they see who
joined and where it taps, and what they do arrives as [`input` events](#sharing-a-session). The link
is all it needs, so no sign-in of yours is sent. It allows the commands the session itself does, and
its end leaves the session running. What the link may do is in
[SIMULATOR_SERVICE.md](SIMULATOR_SERVICE.md#sharing-a-session-with-an-agent).

#### Signing in

**Who you are.** `remote login` opens the service's sign-in in the browser, and the service hands
this machine a token, good for a week, kept in `remote.json` under the per-user config directory
(`~/.config/android-simulator`, `~/Library/Application Support/android-simulator`,
`%APPDATA%\android-simulator`), readable only by you. `remote logout` forgets it, and `remote whoami`
reports who the service takes you for. `--admin-token-file <file>` or
`ANDROID_SIMULATOR_ADMIN_TOKEN` sends the operator's token instead, and `ANDROID_SIMULATOR_TOKEN` a
login token (for CI). `--server` or `ANDROID_SIMULATOR_SERVER` picks the service, which must use
https unless it runs on this machine. A credential goes only to that service's origin, redirects are
not followed, and each session's own routes get only that session's secret.

## Memory

Each simulator JVM gets `-Xmx` of an eighth of the machine, between 768 MB and 2 GB
(`--max-heap` overrides it), and a periodic collection every 5 seconds without one
(`-XX:G1PeriodicGCInterval=5000`). Apps' live heaps are small — about 120 MB for Now in Android and
Confetti once ready — but the framework's graphics objects own native memory that only a
collection frees, and an app idling on an animated screen makes too little garbage to trigger one:
Confetti grew from 850 MB to 2.3 GB in two idle minutes before, and stays near 1 GB with it. A pair
runs two JVMs; `--max-heap 1g` suits a phone app and `768m` a watch.

For a faster launch, a simulator JVM compiles with C1 only (`-XX:TieredStopAtLevel=1`) and does not
verify the bytecode its class loaders define (`-XX:-BytecodeVerificationRemote`): together about a
second of a six-second launch, with no loss once the app runs. A later `--jvm-opt` wins, such as
`--jvm-opt -XX:TieredStopAtLevel=4` for the full compiler. A headless simulator also leaves out
Robolectric's Swing frame listener, which built a panel no window showed and copied every frame into
it (`-Dcomposeai.simulator.headlessUi.enabled=false` keeps it).

## Restart and update

`launch --control stdio` keeps the simulator JVM behind a supervisor in the CLI, so the app can be
replaced without ending the session or the client's connection:

- **`restart`** starts the app again in a fresh simulator JVM from the same converted classes. It is
  a new process, as after `am force-stop` on a device, but statics, singletons and in-memory state
  are really gone. Its data is kept: the old simulator copies its data directory and external
  storage and its keystore keys (`snapshotData`), and the new one restores them before the `Application` and its
  providers are created. `"keepData":false` starts from a clean install.
- **`update`** `{"apk":…}` does the same with another APK, usually a rebuild of the running one,
  as `adb install -r` does. Its classes come from the conversion cache: a hit when that exact APK
  was converted before, and otherwise only the classes the rebuild changed are converted again.
  Keeping data needs the same package.

With `"device":"watch"` in a `--pair` session, each replaces the watch's simulator instead of the
phone's.

Each answers only once the new app's screen has come to rest, so a `screenshot` straight after it
shows the app's first screen rather than its entry animation: after `ready` it waits (`wait`
`"until":"still"`) until nothing on screen has changed for 400 ms, for at most 3 s, and reports
that as `settle` (`still`, `waitedMs`; `still: false` when the app was still animating at the
timeout). `"settle":false` answers at `ready` instead. `reload` does the same when it restarts; a
hot swap already answers after its re-creation has settled.

Each answers with the new simulator's `info` and where the time went: `snapshotMs`, `stopMs` and
`startMs`, `settle`, `totalMs`, and `startup`, which every `ready` event also carries. `startup` has `jvmMs`
to `main`, `sandboxMs` for Robolectric's sandbox, `applicationMs` to `Application.onCreate()`
returning, and `firstActivityMs` to the first activity's first frame. `update` adds `conversion`.
Every launch also sends a `conversion` event before `ready`, saying whether the APK's classes came
from the cache (`cached`) and what it cost (`ms`).

**`--standby`** keeps a second simulator JVM prepared, which the next `restart` takes over. It is
started with the same APK and classes and waits at the last point before the app's own code: the
manifest is asked for the app's `AppComponentFactory`, just before the `Application` is created.
By then the JVM, Robolectric's sandbox and the framework's setup of the app's resources, display
and configuration are paid, which is more than half of a launch. The standby is told to go with the
data to restore; `startup` then reports `standby: true` and `preparedMs`. A new standby is prepared
after each restart. It costs a second JVM's memory while it waits: about 400 MB idle.
`restart`, `update` and `--standby` need an APK to run: a launch with none boots the system
package in one plain simulator, and `--adb` runs its own device, so both reject `--standby`.

Measured on a shared 15 GB host with other simulators running, each from the conversion cache,
keeping the app's data:

| | Probe app (Views, 7,578 classes) | Sunflower (Compose, Hilt, Room; 19,540 classes, `--sdk 36`) |
| --- | --- | --- |
| Launch to `ready` | 7.9 s | 6.8 to 12.0 s |
| `restart` | 10.7 s | 7.1 to 7.5 s |
| `restart` with `--standby` | 4.9 to 5.7 s | 3.7 to 3.8 s |
| `update` to an APK in the cache | 12.6 s | 6.7 s |

A cold Sunflower restart's `startup` is 0.2 s of JVM, 1.2 s of sandbox, 3.7 s to
`Application.onCreate()` returning and 1.5 s to the first frame. From a standby it is 0.9 s and
2.3 s, with the rest paid ahead. Snapshotting and restoring the data takes about 30 ms, and
stopping the old JVM 0.4 s. A waiting standby holds about 390 MB.

**A pooled JVM** goes one step further back: it boots before its app is named, so one JVM can be
kept warm for any app of an SDK and form factor. It starts with `-Dcomposeai.simulator.pooled=true`
and no arguments, builds Robolectric's sandbox with no APK classes, loads (without initializing)
the framework and runtime classes every launch loads, `preload-classes.txt` in `simulator-host`, and
prints `{"event":"pooled"}`. It then reads one line from stdin:

```json
{"bind":{"apk":"/path/app.apk","classes":["/path/classes.jar"],"properties":{"java.library.path":"/path/natives"}}}
```

`properties` are set as system properties before anything reads them; `java.library.path` is read
again for each native library, so an app's natives can be named at bind. The APK's jars are then
put behind the sandbox's class loader and the launch goes on as any other, its control channel
included. A bind line that cannot be read exits 2, and stdin closing first exits 0. `startup`
reports `pooled: true`, `preparedMs` for the boot paid ahead, and `applicationMs` and `totalMs`
from the bind. Properties read while the sandbox is built, such as the device and the SDK, are
fixed when the JVM starts: a pool is kept per SDK, device and those properties. `SimulatorJvm`'s
`pooledCommand` and `bindLine` build both halves.

The index holds only classes that any app loads from the same jars: the framework's, Robolectric's
and the simulator's own, but not androidx, Kotlin or anything else an APK can bring its own copy
of. A class an APK does bring, which the index preloaded from the runtime, is named in a warning
at bind. Regenerate the index after a Robolectric or SDK update with `scripts/preload_index.py`,
which boots a phone and a watch with `-Dcomposeai.simulator.recordPreloadIndex=<file>` and merges
what each loaded. `-Dcomposeai.simulator.preloadIndex=<file>` uses another index, or `none`.

Measured from the bind line to `ready`, against a cold launch of the same APK, with screenshots
identical to the cold launch's:

| App | Cold launch | Pooled, bind to `ready` |
| --- | --- | --- |
| Phone system UI sample | 4.6 s | 2.2 to 2.5 s |
| Interop sample | 4.9 s | 2.4 s |
| Network sample | 5.0 s | 2.8 s |
| Watch system UI sample | 5.3 s | 2.5 s |

Preparing a pooled JVM takes about 2.1 s, and a waiting one holds about 250 MB. A launch that
names no `--sdk` runs the default level, API 37, so a pool of the default level's JVMs serves most
launches. `simulator-launch`'s `AppSimulatorPool` keeps them, by device, level, WebView mode and
heap, and `AppSimulatorLauncher.start(launch, host, pool)` starts a launch of one app on one device
on one when it has one; the service keeps one phone's and one watch's (`SIM_POOL`, in
[SIMULATOR_SERVICE.md](SIMULATOR_SERVICE.md)). A Watch Face Format face counts as one app: the DWF
runtime is bound, and the face installed beside it. An app of several processes binds its default
process; its others start as any launch's, when something calls into them. A paired phone and
watch, a launch with plugins, and a launch of several apps start cold.

Jailed, a pooled JVM's jail has a slot directory it may only read, bound before its app is known,
where the app's files (and a face) are hard-linked at the bind, and a share it may write, which the
session takes for what its JVMs share: its device's bus socket, its `/sdcard`, an app's data
directory across its processes. Its network is set up at the bind. A jail is a pid namespace of
its own, so every jailed JVM is pid 2 there: the launcher gives each of a session's another
(`composeai.simulator.pid`, from 1000), which `Process.myPid()` and the device's bus report. The
CLI does not keep a pool yet.

Why a new JVM rather than a new class loader in this one: Robolectric's sandbox and the framework's
classes belong to a class loader, so a fresh sandbox costs almost what a fresh JVM does. Starting the
JVM itself is about 0.3 s of the total. The native graphics runtime also binds to one class loader
per process. A new JVM also gives the app a clean process, as a real reinstall does. UI state, such
as the back stack and scroll positions, is not kept: the app starts at its launcher activity, as
after `adb install -r`.

## Live reload

`launch --project <dir>` adds the app's Gradle build, so an edit reaches the simulator without an
APK. `--module` names the app module (default `app`), `--variant` the variant (default `debug`),
and with no APK given the CLI builds one first. The control channel's **`reload`** then:

1. compiles the edit: when only `.kt` files changed, the [warm compiler](#warm-compile) compiles
   those files alone; otherwise it runs `:<module>:compile<Variant>JavaWithJavac` and
   `:<module>:process<Variant>Resources` through the Tooling API: Kotlin's compile, KSP or kapt, and
   aapt2's link. The connection stays open between reloads, so the daemon stays warm;
2. compares every project module's compiler output with what it was at launch:
   `build/tmp/kotlin-classes/<variant>`, AGP 9's built-in Kotlin output,
   `intermediates/javac/…/classes`, JVM modules' `build/classes/*/main`, and a Kotlin
   Multiplatform module's Android target (`build/classes/kotlin/android/main`). Included builds and
   `buildSrc` are build logic and are skipped;
3. copies each class that changed or is new into an overlay directory. Over an APK converted ahead,
   it is renamed as the converter names classes; over one whose dex is translated as it loads (the
   default), it keeps its names. dex2jar turns every `-` in a name into `_`, so kotlinc's `constructor-impl` and
   `lambda-1` would otherwise call names the converted jar does not have;
4. hot-swaps the edit into the running app when it can ([below](#hot-swap)), and otherwise
   restarts the app on the APK's converted classes with the overlay in front, keeping its data, as
   [`restart`](#restart-and-update) does. Nothing is dexed, packaged or converted. `--project`
   turns `--standby` on, so the restart takes over a prepared JVM.

When aapt2's linked resources changed, such as an edited layout, string or drawable, the simulator's
resource APK becomes the launched APK with the new `resources.arsc`, `res/` and manifest swapped
in. When resource ids moved, the module's R classes are overlaid too. Assets and native libraries
only reach an APK by packaging it, so a change there, or `{"cmd":"reload","full":true}`, runs
`assemble<Variant>` and `update`s to the result. A compile error is the command's error, with the
compiler's `e:` lines, and the running app is left alone.

`--live` reloads after every edit to a module's `src/`, once the edits have settled for 400 ms, and
reports each as a `reload` event. `--gradle-arg` (repeatable) passes arguments to the build, such
as `--max-workers=2`.

`reload` answers like `restart`, plus `mode` (`hotswap`, `classes`, `resources`, `apk`, or
`unchanged` when the build changed nothing the app does not already run), `build` (`ok`, `ms`,
`tasks`, `errors`), `classesChanged` with the first few names, and `prepareMs` for the overlay and
resource merge. A restart says why it did not hot-swap in `hotswapSkipped`; a hot swap's `hotswap`
has `redefined`, `redefineMs` and `recreateMs`.

The build asks for Gradle's configuration cache, which saves about half a second of each warm
compile, unless `--gradle-arg` already chooses. When the build fails on the configuration cache
itself, the reload builds again without it, and later reloads leave it off.

### Warm compile

Gradle's Kotlin compile is most of a reload's time, and for a Kotlin Multiplatform module all of
it: an edit to a shared source set (`commonMain`) makes Kotlin's incremental compiler rebuild every
source of the module (KT-62686), the Build Tools API included, since it is the same compiler. So a
`--project` session keeps a Kotlin compiler of its own running, and compiles an edit's `.kt` files
alone:

- Every Gradle build the session runs asks the Kotlin plugin to print each compilation's arguments
  (`-Pkotlin.internal.compiler.arguments.log.level=warning`), and the warm compiler keeps them. The
  compiler is the project's own `kotlin-compiler-embeddable`, at the version those arguments name,
  from the Gradle cache, in a process of its own that stays up. Nothing ships with the simulator.
- An edit's changed files compile with their compilation's arguments, against the module's own
  output (on the class path, and as a friend path for `internal`), without the multiplatform
  fragment arguments: the other fragments' declarations come from that output. The classes go
  where Gradle's compile writes them, all but the module's `.kotlin_module`, which lists every
  file's top-level declarations and must not be replaced by one listing only these.
- An edit spanning compilations (a library module and its caller, an app and its tests) compiles
  them in the order their class paths reach into each other, and each later one compiles against
  what the earlier ones just wrote, ahead of the jars Gradle last built. What the warm compiler
  wrote since Gradle's last build stays ahead of those jars for the edits after it, and is a
  friend path (for `internal`) only within its own module.
- A compilation owns the files its arguments list, and the files under its source sets'
  directories: an Android module's arguments list only its Java sources, so its `src/main`,
  `src/<variant>` and `src/<build type>` (and `src/androidTest…` for its tests) are inferred from
  where it writes.
- After the build that first shows it the arguments, the compiler starts in the background and
  compiles the module's largest file once, so the first edit does not pay for a cold compiler.

Gradle compiles instead, and the reload's `build` says why:

- until a build has shown it the arguments, and after a build that failed (a failed Kotlin
  compile may have cleared its outputs);
- for a file added or removed, an edit to anything but a `.kt` file (resources, Java, build
  scripts, version catalogs, and every file of `buildSrc/` and included builds) or to a file no
  compilation seen lists, and for compilations whose class paths reach into each other both ways;
- when the compile fails, so Gradle reports the errors as they are;
- when an edit changes what other files use: a class's declaration (its JVM header, and Kotlin's
  own view of it: supertypes with their type arguments, type parameters, modifiers, enum entries,
  sealed subclasses); a non-private member's signature, access or constant value, or a synthetic
  entry point such as a function's `$default` (its default arguments), removed or changed; a
  non-private declaration as Kotlin sees it in `@kotlin.Metadata` (nullability, generic
  arguments, `T & Any`, platform types from Java, `suspend`, `inline`, contracts, parameter names and which have defaults, which the JVM
  descriptors do not show) removed or changed; a new abstract member, which the other files'
  implementations lack; a new overload of a name the class or what it inherits within the module,
  or for a top-level declaration the package's other files in the module, already had, which a
  call in another file may now resolve to; a new member of a class extending one outside the
  module (an `Activity`, a `ViewModel`), whose inherited names it cannot see; a new enum constant, or a new class extending or implementing one of the module's
  types (a sealed type's new subtype), which an exhaustive `when` in another file does not
  handle; or a named class removed or renamed (a removed anonymous class, which only its file
  used, is deleted). Metadata from a Kotlin newer than the simulator's reader counts as changed
  whenever it differs at all;
- in a module an annotation processor reads (its compilation includes KSP or kapt output), when
  any declaration, private ones included, or an annotation value changes: the processor's output
  would change with it (Room's `@Query` SQL). Function bodies, which processors never see, still
  compile warm.

Added members and classes compile warm. A changed body of an `inline` function that other files
call, and an annotation with `SOURCE` retention that a processor reads, are the changes it cannot
see; `{"cmd":"reload","full":true}` covers them. The compiler runs on this runtime's `java`, else
`COMPOSE_PREVIEW_SIMULATOR_JAVA`, else `JAVA_HOME`'s. `--no-warm-compile` compiles every reload
with Gradle.

Cadence, an edit to a string in a composable in its KMP `shared` module (a 1,260-line file),
hot-swapped each time:

| Reload | Compile | Edit to pixels |
| --- | --- | --- |
| First, with Gradle (it shows the warm compiler the arguments) | 32–51 s | 44–61 s |
| First warm edit, after the background warm-up | 5.7 s | 6.1 s |
| Next edits, warm | 3.7–4.3 s | 4.1–4.7 s |

A parameter added to a function other files call went to Gradle (35 s), and the next edit compiled
warm again; a compile error went to Gradle, which reported it, and the app kept running.

### Hot swap

A composable edit reaches the running app without a restart: the changed classes are redefined in
the simulator's JVM (its `simulator-host` jar is also its `-javaagent`), then the activity is
re-created from its saved state, as a configuration change re-creates it. The app keeps its process,
its data, its `ViewModel`s and what it saves across a rotation, such as `rememberSaveable` and a
saveable navigation back stack; plain `remember` state starts over, as on a rotation. A reload hot-swaps
only when all of this holds, and restarts otherwise, saying why in `hotswapSkipped`:

- no resource and no resource id changed;
- every class changed since what the app runs already runs as compiler output. The first edit of a
  class since the launch restarts: the app runs it from the converted APK, whose shape is dex2jar's,
  not the compiler's. Its later edits can swap;
- no field or method was added or removed, and no declaration changed, which the JVM's
  redefinition does not allow;
- every method whose code changed takes a `Composer`, so the re-created activity runs it again.
  Other code, an `onCreate` or an initializer, has already run, and a swap would hide the edit.
  Line numbers are ignored, since an edit shifts every method below it;
- the app has one activity alive, on the default display: re-creation refreshes only that one;
- a class reverted to its launch version restarts, to load the APK's copy.

The swap is all or nothing: the simulator checks before redefining, and the JVM redefines every
class or none. `{"cmd":"reload","hotswap":false}` always restarts.

A restarting `reload`, `restart` or `update` answers once the new app's screen has come to rest
(`settle`: `still`, `waitedMs` on the simulator's clock, `wallMs` and `totalMs` of real time), so a
`screenshot` straight after shows its first screen rather than its entry animation; `"settle":
false` answers at `ready`. On ComposeStarter the sampling costs about 1.4 s; the rest of the wait
is the app drawing its first frame, which a screenshot taken at `ready` caught half done:

| Answered at `ready` (`settle: false`) | Answered once still |
| --- | --- |
| ![](design/evidence/simulator-launch/restart-settle-composestarter-before.png) | ![](design/evidence/simulator-launch/restart-settle-composestarter-after.png) |

`{"cmd":"reload","compile":false}` skips the Gradle build and only compares the class directories,
for a caller that has just compiled the edit itself. The preview daemon's in-process compiler (the
MCP server's `notify_file_changed`) writes its output where Gradle's Kotlin compile does, with the
module's own compiler plugins, so a reload after it costs only the comparison and the hot swap:
about 0.8 s on ComposeStarter, against 1.0–1.2 s more for a warm Gradle compile. Nothing links
resources then, so a resource edit needs a compiling reload.

ComposeStarter (Wear OS), a string in a composable, 15 edits in a row, one session:

| Edit | Mode | Edit to pixels | Where the time went |
| --- | --- | --- | --- |
| 1st | `classes` (restart: first edit of the class) | 5.0 s | compile 1.4 s, restart from the standby |
| 2nd–15th | `hotswap`, 14 of 14 | 1.8–2.0 s warm (2.8 s on the 2nd) | compile 1.0–1.2 s, redefine 65–105 ms, re-create 140–210 ms, settle 250 ms |

Before hot swap the same edit took 8.2 s warm: compile 2.9 s, restart 2.4 s, and 2.4 s before the
restarted app's first frame. On the list screen, a hot-swapped edit to that screen stays on it:

| On the list screen | After a hot swap of its card title (2.0 s) |
| --- | --- |
| ![](design/evidence/simulator-launch/hot-swap-composestarter-list-before.png) | ![](design/evidence/simulator-launch/hot-swap-composestarter-list-after.png) |

Sunflower (Compose, Hilt, Room; `--sdk 36`), its empty garden screen. A three-line edit to the
`EmptyGarden` composable's `Text` (its text, style and color), then a string resource:

| Before | Three-line Compose edit (6.3 s) | String resource edit (11.1 s) |
| --- | --- | --- |
| ![](design/evidence/simulator-launch/live-reload-sunflower-before.png) | ![](design/evidence/simulator-launch/live-reload-sunflower-code.png) | ![](design/evidence/simulator-launch/live-reload-sunflower-resource.png) |

| Edit | Answered in | Where the time went |
| --- | --- | --- |
| Three lines of a composable | 6.3 s | compile 3.4 s, overlay 0.1 s (6 classes), restart from the standby 2.3 s |
| A string resource | 11.1 s | compile 2.3 s, resource merge 1.7 s, restart 6.7 s: the standby held the old resources, so a cold JVM |
| A type error | 3.3 s | compile only; the error is the `e:` line, and the app keeps running |

That session's launch from the project took 46 s to `ready`: an up-to-date `assembleDebug` (13 s),
and a conversion of the APK that reused its previous build's unchanged classes (12 s).

What a reload does not keep or cover:

- **UI state, on a restart.** The back stack, scroll positions and anything not on disk are lost:
  the app starts at its launcher activity, as after `adb install -r`. A [hot swap](#hot-swap) keeps
  what a rotation keeps. Structural edits (a method added or removed) would need the JetBrains
  Runtime's enhanced class redefinition, which is not attempted: they restart.
- **Desugared library APIs.** Overlaid classes are kotlinc's and javac's JVM output, not D8's. An
  app using core library desugaring passes `java.time` where the APK's classes expect `j$.time`,
  so a changed class must not exchange those types with one that did not change.
- **Release builds.** Shrunk (R8) APKs rename classes; reload against a debug variant.
- **Modules elsewhere.** A module outside the project directory, or in an included build, is not
  overlaid; edit those and reload with `full`.
- **Pairs.** In a `--pair` session, `reload` and `--live` are the phone's: `--project` builds the
  phone app.

## Several apps on one device

`--install <other.apk>` (repeatable) puts more apps on the device, each in a simulator JVM of its
own, as each app runs in a process of its own on a device. The first APK is the one on screen; the
others start their process in the background with no activity, as an app does when something calls
into it. With `--control stdio` each is a `device` of the channel, `phone/<package>` (see [devices
and their apps](#devices-and-their-apps)): a command with `"device":"phone/com.example.other"`, or
the package alone, goes to that app, one with `"device":"phone"` or none to the app on the phone's
screen, and every line the simulators print carries its `device`, as with
[`--pair`](#a-paired-phone-and-watch).

What the apps share:

- **Their manifests.** Each app's `PackageManager` holds the others, parsed from their APKs as the
  system parses them at install: `getPackageInfo`, `queryIntentActivities` / `queryIntentServices`
  find them, and `packages` (`pm list packages`) lists every app.
- **Package visibility.** An app that targets API 30 or later sees another app only when its
  `<queries>` names it (its package, an intent one of its components handles, or one of its
  providers' authorities), it holds `QUERY_ALL_PACKAGES`, or the other app has called into it.
  Otherwise `getPackageInfo` / `getApplicationInfo` throw `NameNotFoundException`, and
  `getInstalledPackages`, the `queryIntent*` and `resolve*` calls leave it out. Only the app's own
  code (its libraries' included) is filtered: the simulator's navigation and system UI see every
  app.
- **Permissions another app declares.** One it declares `dangerous` is a runtime permission, not
  granted at install; one it declares `signature` is granted only to an app signed with the same
  key.
- **Their uids.** Each app has a uid of its own, the same in every app's simulator (worked out from
  the package names): `Process.myUid()` in one app is the `Binder.getCallingUid()` another sees it
  call with, and `getPackageUid` / `getPackagesForUid` agree everywhere.
- **A bus**, the Data Layer hub's relay, that calls between apps cross as the binder carries them
  on a device, each request run on the receiving app's main thread, with `Binder.getCallingUid()`
  the caller's.
- **Credential providers.** An app's `CredentialProviderService`, once enabled in
  `credential_service`, is one of every app's Credential Manager providers
  ([above](#third-party-credential-providers)): bound by the system, its entries on the sheets,
  its activity started for a result in its own app.
- **App Functions.** `AppFunctionManager.executeAppFunction` from an app that declares
  `EXECUTE_APP_FUNCTIONS` (an agent, an assistant) reaches the target app's `AppFunctionService`
  in its own simulator, which runs the function with the caller's package and returns its result
  document; without the permission the call is `ERROR_DENIED`, and an app that is not installed is
  `ERROR_FUNCTION_NOT_FOUND`. An app calling its own functions needs no permission, from any
  thread. API 36 (`--sdk 36`). From API 37, `searchAppFunctions` and `getAppFunctionStates` find the
  app's own functions, as an in-app agent (ML Kit's `genai-agent`) looks for its tools; other
  installed apps' are not listed.
- **Broadcasts.** What an app sends with `sendBroadcast`, `sendOrderedBroadcast` or
  `sendStickyBroadcast` reaches the other apps too, its extras typed (the intent is marshalled as
  the binder marshals it).
  - An implicit broadcast reaches every app's receivers registered at run time, except those
    registered `RECEIVER_NOT_EXPORTED`, and, as since API 26, none declared in a manifest. One
    naming another app, by package or component, goes to that app alone, its exported manifest
    receivers included.
  - An ordered broadcast goes to every app's receivers one at a time, highest priority first, each
    seeing the result code, data and extras the last left, until one calls `abortBroadcast`; the
    sender's result receiver then gets the final result. Receivers in another app's other
    processes (`android:process`) are steps of the chain too, the process started for a named
    receiver of its own. One no other app receives keeps Robolectric's own delivery.
  - A sticky broadcast is kept by every app, so a receiver another app registers later gets it.
  - A receiver permission is checked against the receiving app's permissions. Each app that gets
    one reports a `broadcast` event naming the sender (`from`). The system's own implicit
    broadcasts (`TIME_TICK`, `CONNECTIVITY_CHANGE`) are each app's simulator's, and follow the
    device's one battery, networks and clock (below).
- **Content providers.** Each app reaches the others' providers by authority, every call run by
  the owning app's provider in its own simulator with the caller as its `getCallingPackage()`:
  `query` (typed rows: integers, floats, strings, blobs, nulls), `insert`, `update`, `delete`,
  `getType` and `call`, and `openFile` / `openInputStream` / `openOutputStream` (the provider's
  `getCallingPackage()` names the caller there too). Reading hands the
  caller a copy; writing hands it a copy that the owning app writes through its provider when the
  caller closes it, before the close returns. A provider's `SecurityException`,
  `IllegalArgumentException` and `FileNotFoundException` are thrown in the caller as such.
  - Access is the owning app's to grant. A provider that is not exported answers another app only
    for a URI granted to it: by an intent the owner sent it (a cross-app `startActivity`, a
    broadcast, or an activity result's `setResult` data) with `FLAG_GRANT_READ_URI_PERMISSION` / `FLAG_GRANT_WRITE_URI_PERMISSION` on its
    data, clip or `EXTRA_STREAM` (`FLAG_GRANT_PREFIX_URI_PERMISSION` covers the URIs under it), or
    by `grantUriPermission`, until `revokeUriPermission`. An exported provider's read or write
    permission is checked against the caller, which a grant also satisfies, and so are its
    `<path-permission>`s, as `ContentProvider` checks them.
  - A change an app's provider reports with `notifyChange` on its own authority reaches the other
    apps' `ContentObserver`s.
- **Services.** `startService`, `startForegroundService`, `stopService`, `bindService` and
  `unbindService` naming another app's service run it in that app's simulator: started there, it
  gets `onStartCommand` and is destroyed on `stopService`. Bound, the caller's connection gets a
  binder whose every `transact` the service's own binder runs in its app, the `Parcel`s marshalled
  each way, so AIDL interfaces and `Messenger`s work; a `FLAG_ONEWAY` call does not wait. A
  `ParcelFileDescriptor` inside a call (an argument, a return value, a pipe's end) is the same
  file in the other app, which reads what this one wrote and writes what it reads, opened there at
  the position it had. Unlike a descriptor passed over the binder, it is not one open file: each
  side moves its own offset from then on, so two sides writing through one descriptor in turn
  overwrite rather than append (a JVM cannot pass an open descriptor to another). A pipe (`ParcelFileDescriptor.createPipe()`, a provider's
  `openPipeHelper`) is a real one, a named FIFO, within an app and across apps: its reader waits
  for what the writer has not written yet and sees the end only when the writer closes, where
  Robolectric's pipe is a file whose reader ran out early. `onBind` sees the
  bind's intent, its action included, once per distinct intent, and the last unbind calls
  `onUnbind` and destroys a service that was not started.
- **Binders inside a call.** A binder object an app passes to another, in a service call, its
  reply or an intent's extras (an AIDL callback, a `Messenger`'s `replyTo`, a `Messenger` handed
  to `startService`, an interface a method returns), reaches the other app as a proxy whose calls
  come back to the object in the app it came from, its parcels crossing the same way. The owning
  app runs them on a binder thread, as a device does, so a callback made while the caller waits on
  its own call does not deadlock. One object is one proxy in each app, so `RemoteCallbackList`
  recognises a callback registered twice or unregistered; a proxy whose app has gone fails with
  `DeadObjectException`.
- **Death.** When an app or process ends (its JVM exits, or `Process.killProcess` of one of an
  app's other processes), the others hear it as from the binder driver: the `linkToDeath`
  recipients of its binders get `binderDied`, a connection to its service gets
  `onServiceDisconnected` and, bound with `BIND_AUTO_CREATE`, is bound again (which starts the
  app or process again where it starts on demand) and gets `onServiceConnected`; the bindings it
  made to the others' services are unbound.
- **PendingIntents.** A `PendingIntent` an app hands another (in an intent's extras, a service
  call, a result) reaches it as a stand-in whose `getCreatorPackage()` and `getCreatorUid()` name
  the app that made it; each `send` goes back to that app, which sends its own as the system sends
  one on its creator's behalf (an activity started, a broadcast to its receivers, those not
  exported among them, a service started), with the sender's fill-in intent; a `send` naming a
  receiver permission reaches only the receivers that hold it, and its `OnFinished` is called once
  the send is done. Robolectric's own
  parcelling of one is an index into its JVM's list, which another app's simulator could not read.
  `Activity.createPendingResult` gives one that, sent by any app, delivers its result code and
  data to the activity's `onActivityResult`.
- **Clipboard and settings.** The device has one clipboard: a primary clip one app sets, or a
  command to it sets, every app reads, marshalled with its URIs and intents, and their
  `OnPrimaryClipChangedListener`s hear of it; clearing it clears it everywhere. As since Android 10,
  an app that targets API 29 or later reads no clip while it is in the background (another app on
  screen, or one of an app's other processes): `getPrimaryClip()` is null and `hasPrimaryClip()`
  false until it comes on screen. Likewise
  `Settings.System`, `Settings.Secure` and `Settings.Global`: a value one app writes, or the
  `settings` command writes through it, every app reads, and their observers of that setting's URI
  hear of it. What the system does on a setting (`font_scale`, the radios'
  `airplane_mode_on` / `wifi_on`) happens in the app the command went to.
- **`/sdcard`.** The device's shared storage is one directory for all its apps, so a file one app
  writes to `Download/` or `Pictures/` the others read. Each app's own `Android/data/<package>` is
  under it. It is a temporary directory, deleted when the launch ends.
- **Calendar.** `content://com.android.calendar` is an in-memory SQLite database per app:
  `calendars`, `events` (with its calendar's columns, as the platform's view joins them),
  `reminders`, `attendees`, `colors`, `extendedproperties`, `calendar_alerts` and `syncstate`
  take SQL selections, and a column is added the first time a write or query names it.
  `instances/when`, `whenbyday` and `groupbyday` give each event in the range, a recurring one
  only at its first occurrence (its `RRULE` is not expanded). A change notifies each table's URI,
  so an observer of `events` or `instances` hears it (Robolectric delivers a notification only to
  observers of that URI and its descendants, not of its ancestors).
- **MediaStore.** The device has one media store, as it has one MediaProvider: an item one app
  inserts has the same id and URI in every app. Each item records its `OWNER_PACKAGE_NAME` (on API 34+,
  null to an app the owner is not visible to, by package visibility), and
  the others see it as scoped storage lets them: an item `IS_PENDING` is its owner's alone (and a
  collection query leaves it out for every app); another app's images, video and audio are visible
  with `READ_MEDIA_IMAGES` / `_VIDEO` / `_AUDIO` (`READ_EXTERNAL_STORAGE` below a target of API
  33); its downloads and other files are not. Only the owner updates, deletes or writes an item;
  another app gets a `SecurityException`, where a device would ask the person
  (`RecoverableSecurityException`). Changing `DISPLAY_NAME` or `RELATIVE_PATH` moves the file.

```
android-simulator agent.apk --install probe.apk --sdk 36 --control stdio
→ {"id":1,"cmd":"packages"}
← {"device":"phone/ee.schimke.agent","id":1,"ok":true,"result":{"packages":["ee.schimke.agent","ee.schimke.probe"],…}}
   (the agent calls executeAppFunction("ee.schimke.probe", "…ProbeFunctions#add", {a: 20, b: 22}):
    the probe's service runs with callingPackage ee.schimke.agent, and the agent's receiver gets 42)
→ {"id":2,"device":"phone/ee.schimke.probe","cmd":"logcat","op":"dump","filters":{"Probe":"V"}}
```

### An app's other processes

A component an app declares in another process (`android:process=":remote"`, or a full process
name) runs in a simulator JVM of its own, as it runs in a process of its own on a device. The app's
default process starts with the launch; each other one starts the first time something calls into
it: a start or bind of its service, a call into its content provider, or a broadcast naming its
receiver. A service the default process starts or binds from its `Application.onCreate()`, before
it joins the device's bus, goes to its process once it has. Each process:

- runs `Application.onCreate()`, and has its own statics, its own `Process.myPid()` (its JVM's) and
  `Application.getProcessName()` (`<package>:remote`), and the app's uid;
- opens the app's one data directory: what one process writes to its files, preferences or
  databases, another reads, with no more coordination than on a device;
- runs only its own components. A service, provider or receiver of another process is reached over
  the device's bus, as the binder reaches it: its AIDL arguments are marshalled (an `in` argument
  is a copy), `Stub.asInterface` gives a proxy, and `Binder.getCallingPid()` is the caller's. A
  call into a provider of another process (or app) runs there on a binder thread, as on a device,
  not on that process's main thread. A provider declared `android:multiprocess="true"` is not
  reached in its declared process: each of the app's processes that asks it creates its own, on
  first use, as a device lets it.

`ActivityManager.getRunningAppProcesses()` lists the app's processes running now.
`Process.killProcess` of one of the app's other processes ends its JVM, as on a device: what was
bound to it hears it die ([above](#several-apps-on-one-device)), and the next call starts it again.

An activity declared in another process runs there, which takes the screen as another app does
([several apps](#several-apps-on-one-device)): `startActivity` from the default process (or the
`startActivity` command) starts that process if it is not running, and once its activity is on
screen, the commands to `phone` (a screenshot, the hierarchy, a tap, Back) go to it. Started without
asking for a result, it is in the starting process's task: when that process's last activity
finishes, the process that started it comes back on screen with its activity resumed. Started for a
result, the result comes back as from another app's activity. An activity it starts in the default
process goes back there, in a task of its own, so Back from that one does not return to it. With
`--control stdio` each other process is a `device` of the channel, `phone/<package>:remote`. `--one-process` (or
`AppSimulatorLaunch.oneProcess`) runs every component in the app's one simulator, as before, and
another app's components are then reached at that app. Another app calls a component of this app's
other processes there directly (its exported service, provider or receiver), and sees this app's
runtime permissions, which the default process shares with the others. Each app on a device has its
JVM's own `Process.myPid()`, the pid its calls carry. `samples/multiprocess` checks all of this,
and with the interop pair, what another app reaches in its `:remote` process.
`samples/multiprocess-libs` checks what the libraries that choose a process do: androidx.startup's
initializers (and so WorkManager's and `ProcessLifecycleOwner`'s) only in the default process,
multi-process DataStore, a runtime receiver and a `ContentObserver` across the two, and an activity
declared in `:remote`.

Each device has its world on its bus (`--no-world` drops it; a lone app's bus then goes too, and a
device of several apps keeps a bus with no world on it): a process serving system services to every
app on the device over binder-wire/1, as `system_server` does, starting with `thermalservice`, so
every app's `PowerManager` reads one thermal status. It also keeps the device's notifications: the
shade, heads-up card and status bar icons of the app on screen show every app's, each drawn by the
app that posted it (its own cards, replayed), keyed `<package>/<key>` in `hierarchy`
(`notification_card`, `notification_action`, `notification_click` for a custom view's own controls, and its text). A tap, action, reply, swipe or Clear all on another
app's notification is done by that app, which answers with a `notificationAct` event. The
`notifications` command lists every app's, and `notification` names another app's by `package` and
`key`. A notification's `PendingIntent`s are records the world holds, so it outlives the app's
process, as on a device (but for a foreground service's): a tap or an action on it then starts the
app (with `--apps`) and sends its intent; a reply or a custom view's control needs the app running.
The device's battery, networks and wall clock are the world's too: a `battery`, `network` or
`clock` command to any app (or its quick settings, or a setting it writes) changes every app's
`BatteryManager`, `ConnectivityManager` and clock, each app sends the broadcasts a device would
(`ACTION_BATTERY_CHANGED`, `CONNECTIVITY_ACTION`, `ACTION_TIME_CHANGED`), every status bar draws
the same ones, and `TIME_TICK` comes on the same minute. An app's own HTTP replay and routes stay
its own. Another app's `clock advance` moves this app's clock as a `set` does: its alarms due by
then fire on its next cycle.
A watch paired with `--pair` shows its phone's notifications, as the Wear OS app bridges them: the
phone's world sends the watch's every one it shows that is neither `localOnly` nor ongoing, and the
watch lists them after its own, each with `node` `phone-sim` (in `notifications`, its stream and its
cards), with its `WearableExtender` actions in place of its own where it has any. A tap, action,
reply or dismissal of one on the watch is done by the phone's app, as from the phone's shade
(`notification` with that `node`), and what the phone's app changes the watch shows. A
watch app's `BridgingManager.setConfig` keeps its phone app's notifications off the watch, or those
of an excluded bridge tag.
See
[`design/SIMULATOR_WORLD.md`](design/SIMULATOR_WORLD.md) and
[`design/SIMULATOR_SYSUI_WORLD.md`](design/SIMULATOR_SYSUI_WORLD.md).

### A directory of apps, started when needed

`--apps <dir>` installs every APK in a directory on the phone, and starts none of them until
something needs it, as a device's apps are installed but not running. A simulator JVM starts for an
app when:

- **it is opened:** a launcher's tap (the built-in home screen, or a `--home` launcher through
  `LauncherApps`), `startActivity` of one of its activities, or `foreground`;
- **another app calls into it:** a bind or `startService` of its service, a call into its content
  provider, or a broadcast naming it (its manifest receiver). An implicit broadcast does not start
  an app, as since API 26 it reaches only running apps' receivers;
- **a command names it:** `{"device":"phone/<package>", …}`.

The device's bus holds a call into an app that is not running until that app has started, up to
three minutes (a first start converts its classes), then delivers it. The app that opens another
stays on screen until the other can take it (an `appStarting` event, then the usual `foreground`
events). An app that exits is started again the next time it is needed, a tap on a notification it left
in the shade among them; only the apps started with the launch end the session.

```
android-simulator --apps ~/apks --home fr.neamar.kiss --control stdio
android-simulator --apps ~/apks                  # the built-in home screen
android-simulator --apps ~/apks --index          # learn labels and icons, exit
```

`--home` takes a package of the directory as well as an APK path. With neither an APK nor
`--home`, the device boots to its home screen with the directory's apps on it.

**The index.** The directory keeps `.android-simulator/index.json`, brought up to date at each
launch: an APK added is read, one replaced (another size or modification time) is read again, and
one removed is dropped. For each APK it holds what the manifest says: package, version, and each
activity, alias, service, receiver and provider with its intent filters' actions and categories and
a provider's authorities. It also holds what only the running app can tell, since labels and adaptive
icons come from its own resources: its label, its launcher activities' icons as PNGs
(`.android-simulator/icons/<package>/`), and its label resources. An app tells them the first time
it runs; from then on every launcher shows them without starting it. `--index` runs each app not
yet learned once, headless and with no activity, to learn them all, and exits. Until an app has
run, a launcher shows the default icon and its activity's name.

### Switching between them

The device has one screen, and one of its apps is on it. Another comes on screen:

- **From the home screen** (`--launcher`): every app's launcher icons are on it and in the drawer,
  each app's home screen showing them all. Tapping another app's icon brings that app forward.
- **When an app starts another's activity**: an explicit intent naming it, or an implicit one that
  only the other app handles (one the app itself also handles stays in the app). The other app
  starts it, in a task of its own, its extras typed. Started for a result, it joins the caller's
  task, and its `getCallingActivity()` and `getCallingPackage()` name the caller from `onCreate`
  on: when it finishes, or is torn down, its result and data (`RESULT_CANCELED` without one) come
  back to the caller's `onActivityResult`, an `activityResult` event, and the caller comes back on
  screen unless the two apps share a split screen. An activity the other app does not export, or
  guards with an `android:permission` the caller does not hold, is refused: `startActivity` throws
  `SecurityException`, as on a device.
- **With the `foreground` command**: `{"cmd":"foreground","device":"phone/com.example.other"}`
  brings that app forward, as does `{"cmd":"foreground","package":"com.example.other"}` sent to
  the app on screen. `startActivity` with another app's component starts it there too.

The app that was on screen goes to the background as it does on `HOME`: its top activity is paused
and stopped. The app coming forward resumes its task, or starts its launcher activity the first
time. In a window, the app on screen has the device's one window; the other apps' windows are
hidden, and each app comes forward where the last one was. Each change is a `foreground` event
from both apps (`{"event":"foreground","package":…,"onScreen":true}`), `info` reports `onScreen`
and the device's `otherApps`, and `"device":"phone"` follows the app on screen. An app's resources
are in its own process, so each draws its launcher icons and tells the others them and its label
over the bus: every home screen shows each app as its own does.

### Split screen

Two of the device's apps can share its screen, as on a foldable or a tablet:

- **From the home screen**: long-press another app's icon and choose **Split screen**. The app
  whose home screen it is takes the first half, and the other app the second.
- **With the `split` command**: `{"cmd":"split","package":"com.example.other"}`, sent to an app,
  puts that app first and the other second. `{"cmd":"split","action":"off"}` gives the app it is
  sent to the whole screen again.

The display is cut along a foldable's fold, which puts each app on one side of the hinge. Without a
fold it is cut across its longer side: side by side in landscape, one above the other in portrait.
On the open `foldable` preset (673×841dp, its fold top to bottom) that is 336 and 337dp wide.

What each app sees of its half:

- **Its size**: its configuration and window metrics are its half, as its window's bounds are on a
  device, so its layout and window size class follow. No fold runs through either half: the fold
  is the edge between them.
- **Multi-window mode**: `isInMultiWindowMode()` is true for every activity, from `onCreate`, and
  each gets `onMultiWindowModeChanged`. Both apps stay resumed.

In a window, the second app's window opens beside the first's. Each app's `info` reports its
`split` (`side`, `with`), and its `foreground` event carries its `side`.

The split ends when either app goes to the background or another app comes on screen. The app left
on screen gets the whole display back, its preset and fold included. A `screenshot` is the whole
screen, both halves in their places, whichever app takes it (the other app draws its own half);
`"app": true` takes the app's own half alone. Each app draws its own status bar, and there is no
divider between the halves.

On a watch the `foreground` command switches apps, but the watch's launcher lists only its
own app. `--install` combines with `--pair` (and both with `--app`), but
not with `--adb`.

## Devices and their apps

`--app <device>:<apk>` (repeatable) says the whole topology at once: devices, each with its apps,
every app in a simulator JVM of its own. A device is a lower-case name; `watch` (or `watch-…`) is a
Wear OS watch, drawn round with the rotary input (`--pair-qualifiers`), anything else a phone. The
APK argument, `--pair` and `--install` are shorthands: the first app of its device (the phone's,
or the watch's for a Wear app), the watch's app, and apps beside the first. Without an APK
argument the first `--app` is the one on screen.

```
android-simulator --app phone:notes.apk --app phone:agent.apk \
                       --app watch:notes-wear.apk --app watch:fitness.apk --control stdio
```

- **On a device**, the apps share its [bus](#several-apps-on-one-device) and know each other's
  manifests; its first app is on screen and the others start in the background without an
  activity, until one [comes on screen](#switching-between-them).
- **Between devices** the [Wearable Data Layer](#a-paired-phone-and-watch) connects them, one node
  per device. As Play services does, messages, data items, channels and the remote activity and
  sign-in requests go to the app of the same package on the other node: the phone's
  `com.example.notes` talks to the watch's `com.example.notes`, never to `fitness`. Which nodes are
  connected and what they are capable of is the device's, seen by every app on it; a node stays
  connected while any of its apps runs.
- **On the control channel** an app alone on its device is the device's name (`phone`, `watch`, as
  with `--pair`); apps sharing one are `<device>/<package>`, the device's name standing for the
  app on its screen and a package alone for its app when only one device has it.

`--app` does not combine with `--adb`, or with `--data-layer agent`, which plays the other device
itself.

## A paired phone and watch

On apksim, the default, `--pair <wear.apk>` runs the two apps in an apksim each, joined by the Wearable
Data Layer of our build: data items, messages, requests, capabilities, channels and "open on phone".
`--pair-qualifiers`, `"device":"watch"` and the prefixed log lines are as below. It lacks the
`dataLayer` command and the `datalayer` events, and does not show the phone's notifications on the
watch: `--backend robolectric` has them. `--project`, `--pair-module`, `--scenario`,
`--from-snapshot`, `--install` and `--apps` with a pair run on Robolectric too. What follows is
Robolectric's.

`--pair <wear.apk>` runs a Wear OS APK in a second simulator (a round watch display,
`--pair-qualifiers` to change it) and joins the two with a simulated Wearable Data Layer:
with `--project <dir> --module :androidApp --pair-module :wearApp` (MCP: `pairModule`), one
Gradle invocation builds both APKs, pairs them, and lets `reload` target `"device":"watch"` too.
`Wearable.getDataClient` / `MessageClient` / `NodeClient` / `CapabilityClient` answer from the
simulator instead of Play services, so messages, requests, data items and capabilities cross
between the apps and reach their listeners and manifest `WearableListenerService`s, and
`ChannelClient` channels stream bytes between them (`openChannel`, the streams, `sendFile` /
`receiveFile`, `ChannelCallback`s and `CHANNEL_EVENT` services). As with Play services, no task a
client returns is complete yet: each completes on a later turn of the main looper (or off-main if
the main thread blocks waiting on it, e.g. `runBlocking { task.await() }`). Each peer
is also a `CompanionDeviceManager` association (the [`companion`](#the-control-channel) command),
and on the watch `RemoteActivityHelper.availabilityStatus` follows the peer's connects and
disconnects. With
`--control stdio`, `"device":"watch"` sends a command to the watch, every line carries its
`device`, and each crossing is a `datalayer` event. Every other line either simulator prints — the
app's logcat, Robolectric's logging and stack traces on stderr, and without the control channel its
stdout too — is prefixed with its device, `[phone] ` or `[watch] `. `RemoteActivityHelper` launches, Horologist's
`DataLayerAppHelper`, and on the watch `RemoteAuthClient`, `BridgingManager` and
`PhoneTypeHelper` work across the pair too. A prototype; the design, evidence and what is
missing are in [`design/SIMULATOR_DATALAYER.md`](design/SIMULATOR_DATALAYER.md).

### Limits and errors Play services reports

The Data Layer refuses what Play services refuses, with its status codes and words (measured on
Wear OS 5.1 and 6.0 emulators, Play services 24.35 and 25.11, which agree):

| Call | Answer |
| --- | --- |
| `sendMessage` / `sendRequest` to the local node | delivered to the app's own listeners, `RpcService`s and services, from its own node id |
| `sendMessage` to a node that is not connected (an unknown id, `""`, `*`) | `4000: TARGET_NODE_NOT_CONNECTED` |
| `sendRequest` to a node that is not connected | never answered |
| a request whose `RpcService` task fails or is cancelled, or that nothing answers | `15: TIMEOUT` after 60 s (the `config` `requestTimeoutMs`) |
| a request answered with `null` | an empty array |
| a message or request over 1,040,160 bytes | `8: data parcel size N bytes` (the binder call's parcel; Play services' own call above about 512 KB never completes, which is not simulated) |
| `putDataItem` over 102,384 bytes (a `DataMap` with one byte array: 102,363) | `4003: DATA_ITEM_TOO_LARGE` |
| a path without one leading `/`, or empty, for `PutDataRequest` | `IllegalArgumentException` (the library's own check) |
| `getDataItem` with a `*` or no node | `13: ERROR` |
| `getDataItems` of a URI that is not `wear:` | `8: ` |
| `getFdForAsset` of an unknown digest; of an `Asset.createFromBytes` | `4005: ASSET_UNAVAILABLE`; `IllegalArgumentException("invalid asset")` |
| an asset's `DataItemAsset.getId()` | its SHA-1 in URL-safe base64, no padding |
| `addLocalCapability` of one the node has, or of `""`; `removeLocalCapability` of one it lacks | `4006: DUPLICATE_CAPABILITY`; `4007: UNKNOWN_CAPABILITY` |
| `openChannel` to a node that is not connected | `13: ERROR` |
| on a watch, `getCompanionPackageForNode` of a node that is not its phone | `10: DEVELOPER_ERROR` |
| `getNodeId` | `13: ERROR` |
| a `DataEventBuffer` kept after `onDataChanged` returns | released: `get` throws `IllegalArgumentException("Buffer is closed.")` (freeze what you keep) |
| a deleted item's event | `TYPE_DELETED`, `getData()` null |

Adding a listener twice, removing an unknown one, and deleting what is not there succeed, as in Play
services. A channel to the local node, which Play services opens, fails here with `13: ERROR`.

### The agent as the peer

`--data-layer agent` (with `--control stdio`) simulates the Data Layer for one app with no second
simulator: the control channel plays every peer device. Each frame the app sends is a
`datalayer` event of kind `send`: `type` `hello` (its node and capabilities, answered on each
connect), `message` (with a `requestId` for a `sendRequest`), `response`, `data`, `capabilities`,
`activity` (a `startRemoteActivity`), `oauth`, or a channel's `channelOpen` (with its `token` and
`path`), `channelData`, `channelEof` and `channelClose`, with its payload as base64 `data`, a `text`
preview and, when the bytes are a `DataMap`, a `dataMap` JSON object; a data item's assets come
as `assets` (key → base64, up to 4 MiB of base64 each, larger ones named in `assetsOmitted`).
Both are in the form `put` takes, so a captured item can be put back as it was. A channel's life
on either side is also a `datalayer` event of kind `channel` (`state` `opened`, `data`,
`inputClosed`, `outputClosed`, `closed`, with the `channel` token). The agent answers with
`{"cmd":"dataLayer","action":…}`:

| `action` | Arguments | The peer… |
| --- | --- | --- |
| `connect` | `node?` (its id; `phone-agent` / `watch-agent`), `name?`, `package?`, `capabilities?`, `nearby?`, `internet?` (its own network's, default true) | joins: `getConnectedNodes`, capability listeners, then receives the app's data items |
| `disconnect` | `node?` | leaves |
| `capabilities` | `node?`, `capabilities` | changes its capabilities |
| `network` | `node?`, `internet` | its own network gains or loses the internet: a watch on `bluetooth` follows it |
| `put` / `delete` | `node?`, `path`, a payload, `assets?` | writes or deletes a data item, delivered to listeners and services |
| `message` / `request` | `node?`, `path`, a payload | sends a message, or a request the app answers (a `send` event of type `response`) |
| `reply` | `requestId`, a payload or `error`; `result` for a remote activity; `responseUrl` for OAuth | answers the app's request |
| `config` | `requestTimeoutMs` | sets how long the app's requests wait (default 60 s, as Play services, then `TIMEOUT`) |
| `channelOpen` | `node?`, `path`, `channel?` (a token; one is made up) | opens a `ChannelClient` channel to the app (`onChannelOpened`, `CHANNEL_EVENT` services); answers its `channel` token |
| `channelWrite` | `channel`, a payload | writes bytes the app's input stream reads |
| `channelEof` | `channel` | closes its output: the app's input ends (`onInputClosed`) |
| `channelClose` | `channel`, `errorCode?` | closes the channel (`onChannelClosed`, `CLOSE_REASON_REMOTE_CLOSE`) |

A payload is `text`, `data` (base64) or `dataMap` (JSON: strings, booleans and ints bare, other
values `{"type":"long"|"float"|"double"|"bytes"|"string[]"|"stringList"|"intList"|"dataMapList"|…,
"value":…}`, nested objects as `DataMap`s; `"list"` picks the list type from its elements). `node` defaults to the only connected peer; with none, the app's
`sendMessage` fails with `TARGET_NODE_NOT_CONNECTED` and its `sendRequest` is never answered.

### No companion app on the phone

On a real phone the Wearable Data Layer exists only once a Wear OS companion app is installed:
Play services enables it for the Pixel Watch app, Samsung's Galaxy Wearable or the Wear OS app.
Without one every `Wearable` client call fails, and apps that assume it never does crash or hang
on most phones. `--wear-companion none|pixel|samsung` (MCP: `wearCompanion`) picks the
phone's companion app:

| `--wear-companion` | Package installed | The phone's Data Layer |
| --- | --- | --- |
| `none` (default for a phone launched alone) | none | every call of every Wearable client (`getConnectedNodes`, `putDataItem`, `addListener`, …) fails with `ApiException` `17: API: Wearable.API is not available on this device. Connection failed with: ConnectionResult{statusCode=API_UNAVAILABLE, …}` (`API_NOT_CONNECTED`), each reported as a `datalayer` event of kind `unavailable` naming the call; `checkApiAvailability` reports `API_UNAVAILABLE`; under `--pair` the watch never sees the phone |
| `pixel` (default with `--pair`, `--app` devices or `--data-layer agent`) | `com.google.android.apps.wear.companion` (Pixel Watch, with its launcher activity and tile-editor deep link) | works; alone, no node is ever connected (`getConnectedNodes` is empty, `sendMessage` fails with `TARGET_NODE_NOT_CONNECTED`) |
| `samsung` | `com.samsung.android.app.watchmanager` (Galaxy Wearable) | as `pixel` |

Only the Pixel Watch app takes Horologist's tile-install deep link, so `samsung` is where an
app's install-tile prompt finds nothing to offer. A niche `--wear-companion wearos` installs the
older Wear OS app (`com.google.android.wearable.app`) instead, behaving as `samsung`, for an app
suspected of treating it differently.

The installed package is what `PackageManager` lists and what `NodeClient.getCompanionPackageForNode`
names for a connected watch, so Horologist's `startCompanion` launches it. A watch always has the
Data Layer, alone too (no phone connected), and ignores the option. Play services that are
missing or broken (`--play-services`) fail every Wearable call with their own status instead. The
`dataLayer` command reports `wearableApi` (`available`, or the failing status), `companion` and
`companionPackage` on the phone.

`--fingerprint <f>` replaces Robolectric's `Build.FINGERPRINT` (`robolectric`), which some apps
compare against to skip real work in tests and previews: MeshCore's watch shows canned preview
data, and never touches the Data Layer, unless it is set.

`--prop <name=value>` (repeatable, on apksim only) is a system property the device starts with, and
the `Build` field Android reads from it. By default `getprop` describes a developer's device:
`ro.build.type=userdebug`, `ro.build.tags=test-keys`, `ro.debuggable=1` and `ro.secure=0`. To
describe a production build instead:

```sh
android-simulator app.apk --prop ro.build.type=user --prop ro.build.tags=release-keys \
  --prop ro.debuggable=0 --prop ro.secure=1
```

`simulator_launch` takes them as `props`. They change what the device says about itself, not how it
behaves.

`--model <m>` replaces Robolectric's `Build.MODEL` (`robolectric`). AndroidX's screenshot rule
(`AndroidXScreenshotTestRule`) skips every test unless the model contains `gphone`, and names its
goldens after it, so AndroidX screenshot suites run with `--sdk 35 --model sdk_gphone64_x86_64
--qualifiers w411dp-h914dp-420dpi --screen-size 1080x2400` (an API 35 emulator's model, density
and screen) to match their `*_emulator.png` goldens.

`--screen-size <WxH>` sizes the display in exact pixels. Qualifiers size it in whole dp, and a
screen that isn't a whole number of dp comes out short: `w411dp-h914dp-420dpi` is 1078x2399, where
the emulator's 1080x2400 is 411.4x914.3dp. It replaces the qualifiers' `wNdp` and `hNdp` with
Robolectric's `WxH` pixel qualifier, which Robolectric derives the dp from, so the display, the
window and every `Resources`' metrics agree, through configuration changes too. `--qualifiers
420dpi-1080x2400` says the same.

The shared storage is mounted, as on a device: `Environment.getExternalStorageState()` and
`getExternalStorageState(File)` for the shared storage and the app's own external directories
answer `MEDIA_MOUNTED` (uiautomator 2.4 needs one of `getExternalMediaDirs()` mounted to start).

The simulator provides the `android.test.mock` library's `MockContentResolver` (`<uses-library
android:name="android.test.mock">`): it resolves only the providers `addProvider` adds and drops
change notifications. The library's other classes are not provided yet.

## Instrumentation tests

A prototype: an app's `androidTest` suite runs inside the simulator, beside the app, as
`am instrument` runs it on a device or emulator — `connectedDebugAndroidTest` with no device.

**API levels: 33 and up.** Robolectric's simulator draws with real draw traversals, which
Robolectric supports from API 33, so `--sdk` takes 33 to the newest level and anything lower is
refused before the simulator starts, with that range in the message (and in `--test-json`'s
`error`). A suite whose CI runs an emulator below 33 runs here at 33 or above.

### From Gradle (Gradle Managed Device)

The preview plugin registers `SimulatorManagedDevice` with AGP's Gradle Managed Devices
(`managedDeviceRegistry`) on every Android application, library, standalone `com.android.test`,
and KMP-Android module with `withDeviceTest {}` enabled, and registers a default `"simulator"`
device automatically in `managedDevices.allDevices` (unless a device with that name already exists,
or `composePreview { simulatorManagedDevice = false }` /
`-PcomposePreview.simulatorManagedDevice=false` opts out). It does not need the module to have
previews, and `check` does not depend on it, so it runs only when asked for:

```sh
./gradlew :app:simulatorDebugAndroidTest
./gradlew :app:simulatorDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.example.LoginTest,com.example.CartTest#checkout
./gradlew :app:simulatorCheck
./gradlew :lib:simulatorDebugAndroidTest
```

Because it hooks into AGP's managed device framework, you can also declare additional
prefix-named simulator devices and device groups in `android.testOptions.managedDevices`:

```kotlin
import ee.schimke.composeai.plugin.SimulatorManagedDevice

android {
  testOptions {
    managedDevices {
      allDevices {
        register<SimulatorManagedDevice>("pixelApi35") {
          apiLevel.set(35)
          device.set("phone") // or qualifiers.set("w411dp-h914dp-xxhdpi") instead of device
          shards.set(2)
          pool.set(true)
        }
      }
      groups {
        create("fast") {
          targetDevices.add(allDevices.getByName("pixelApi35"))
        }
      }
    }
  }
}
```

AGP generates `<device>Setup` (which validates Java/SDK and pre-provisions the Android daemon
sidecar + `android-all` via `android-simulator --prepare-runtime`),
`<device><Variant>AndroidTest` (e.g. `pixelApi35DebugAndroidTest`), `<device>Check`,
`<group>Group<Variant>AndroidTest`, `allDevices<Variant>AndroidTest`, and `allDevicesCheck`.
Library modules instrument their own `androidTest` APK automatically, and concurrent simulator
JVMs across multi-module builds are bounded by a shared `BuildService`
(`-PcomposePreview.simulatorMaxParallel`). Tasks are cacheable under AGP's `ManagedDeviceTestTask`;
pass `--rerun` to force a fresh run.

When `enableAndroidTestCoverage = true` is enabled on a build type, the managed device task passes
`--coverage-out` so JaCoCo `.ec` execution data lands in AGP's managed-device coverage directory
for `createManagedDevice<Variant>AndroidTestCoverageReport`. When
`-Pandroid.enableAdditionalTestOutput=true` is enabled, `--additional-test-output-dir` is wired
through to `android.test.additionalTestOutputDir`.

Results and reports land in AGP's standard managed-device locations:

- `build/outputs/androidTest-results/managedDevice/<variant>/<device>/TEST-<device>.xml`: JUnit XML;
- `build/outputs/androidTest-results/managedDevice/<variant>/<device>/results.json`: the same for agents;
- `build/reports/androidTests/managedDevice/<variant>/<device>/index.html`: AGP's HTML test report.

```json
{"tests":3,"passed":2,"failed":1,"skipped":0,"durationMs":5210,"cases":[
  {"class":"com.example.CartTest","method":"checkout","status":"failed","durationMs":840,
   "message":"expected:<2> but was:<1>","trace":"java.lang.AssertionError: …"}, …]}
```

A run that cannot start its tests (no such class, a crash before the first test) writes
`{"tests":0,…,"error":"…"}` instead, so the report alone says why there are no results.

Gradle properties (used as conventions on every `SimulatorManagedDevice`, overridden by explicit
DSL values):

| Property | Default |
| --- | --- |
| `composePreview.simulatorManagedDevice` | `true`: auto-register the default `"simulator"` managed device |
| `composePreview.simulatorMaxParallel` | half of host CPUs, clamped to `1..4` (build-wide `BuildService` concurrency limit) |
| `composePreview.cli` | `COMPOSE_PREVIEW_CLI`, else `compose-preview` on `PATH` |
| `composePreview.simulatorJava` | a JDK 21 toolchain Gradle knows; else the CLI looks for one |
| `composePreview.simulatorSdk` | the CLI's default Android SDK level |
| `composePreview.simulatorDevice` | unset (uses form-factor default; e.g. `phone`, `tablet`) |
| `composePreview.simulatorFormFactor` | auto-detected from the APK (`phone`, `wear`, `glimmer`, `xr`) |
| `composePreview.simulatorQualifiers` | unset (uses device/form-factor default) |
| `composePreview.simulatorShards` | `android.experimental.androidTest.numManagedDeviceShards`, else 1 ([Sharding](#sharding)) |
| `composePreview.simulatorPool` | false: each run boots its own simulator ([A pool of started simulators](#a-pool-of-started-simulators)) |

**Note on app launch / Android Studio's Run device picker:** AGP's Managed Devices API only covers
instrumented test execution (`<device><Variant>AndroidTest`, `<device>Check`, `allDevicesCheck`);
AGP and Android Studio do not use managed devices as targets for `installDebug` or Studio's Run
deployment dropdown. To make the simulator appear as a live device in `adb devices` and Android
Studio's Running Devices / Run dropdown, start it with `android-simulator --adb`
([As a device: adb and Android Studio](#as-a-device-adb-and-android-studio)) or install the
`compose-preview-ide` plugin (which registers a lazy `DeviceProvisionerPlugin` in Android Studio).

### From the CLI

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
android-simulator app/build/outputs/apk/debug/app-debug.apk \
  --instrument app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk \
  --tests com.example.LoginTest,com.example.CartTest#checkout \
  --test-report build/simulator-tests/TEST-simulator.xml \
  --test-json build/simulator-tests/results.json
```

It exits 0 when every test passed. It is headless, and the app's process starts with none of its
activities, as `am instrument` leaves it; on a phone the home screen is up behind it (as
`--launcher`), as a device's launcher is, for tests that press HOME or pin and resize widgets. The
display is the phone default, 360×640 dp: a suite written against a Pixel-sized emulator may need
`--device phone` (411×891 dp) or `--qualifiers w411dp-h914dp-xxhdpi`, since Compose leaves what is
scrolled off screen out of the accessibility tree UiAutomator searches. The tests run on a thread of their own while the main
thread keeps looping, which is the device's arrangement and not a Robolectric unit test's:
`runOnMainSync`, `ActivityScenario`, Espresso and the Compose test rules post to the main thread and
wait for it. Each test is reported on stderr as it finishes (`SKIPPED` for a failed assumption).

`--tests` takes classes and `Class#method`s. Every selector must match, or the run fails before
any test starts. A class named whole runs all of its tests, a suite included; a parameterised
method runs every parameter. Without `--tests`, discovery finds concrete classes with `@RunWith`, a
`@Test` method or a JUnit 3 `TestCase` superclass (inherited ones included). It leaves out suites,
whose member classes are found on their own, and the libraries the test APK bundles (`androidx.`,
`kotlin.`, `dagger.`, Google's libraries by their own packages such as `com.google.common.` and
`com.google.android.material.`, and the like): name such a class with `--tests` to run it. A
project's own tests under `com.google` (Google's samples) are found.

`samples/android-instrumented` is the suite CI runs through `simulatorDebugAndroidTest`
(InstrumentationRegistry, `runOnMainSync`, an Espresso click through `ActivityScenario`, and a
Compose rule with `recreate()`). From warm caches the CLI run takes about 9 s on four cores:
under a second in the CLI before the simulator starts, then the simulator's boot to the app and the
tests. The CLI used to spend several seconds there (3.4 s for Cadence's 104 MB APK) hashing the
APKs and scanning their dex for the form factor on every launch; those facts are now remembered
under `<cache>/simulator/facts/`, keyed by path and checked against each file's size, modification
time and inode, so only a rebuilt APK is read again.

### From a project

For an app being edited, `--project <dir> --android-test` runs the module's `androidTest` suite
from what the compiler wrote, as [live reload](#live-reload) runs an edit: nothing is dexed,
packaged or converted after the first run. `--module` and `--variant` are as for live reload, and
`--tests`, `--test-json`, `--test-report`, `--shards` and `--pool` as for `--instrument`.

```sh
android-simulator --project . --module app --android-test --tests com.example.LoginTest
```

- The first run builds the app and test APKs (`assemble<Variant>`, `assemble<Variant>AndroidTest`)
  and converts both, as `--instrument` would. They are the run's base, and the fingerprint of the
  class directories they were built from is kept beside it, under `<cache>/simulator/project-tests/`.
- Each later run compiles the edit with the [warm compiler](#warm-compile), the app's modules and
  its tests in order, and otherwise in one Gradle build (`compile<Variant>JavaWithJavac`,
  `compile<Variant>AndroidTestJavaWithJavac`). What the warm compiler has learned (the
  compilations' arguments, and what it compiled since Gradle last did) is kept beside the base, so
  the next run, a process of its own, starts from it; the compiler itself starts cold in each run.
  `--no-warm-compile` always uses Gradle. Then it diffs both against the base, as `reload` does: the app's changed classes go ahead of its converted jar (its
  relinked resources too, when they changed), and the tests' changed classes over the converted
  test APK's in one jar, which the runner reads its tests from.
- What only packaging delivers (assets, native libraries, a class removed) rebuilds that APK, and
  it becomes the new base; so does an APK another build rewrote since, and any change to the
  build's scripts, version catalogs or `gradle.properties`, where its dependencies are declared (a
  library upgraded without an API or resource change compiles exactly as before).
- Overlays are named by their content, so a run with nothing new has the last run's command, and
  `--pool` finds the standby it left.

The overlaid classes are the compiler's, not D8's, with [live reload's
limits](#live-reload): an app using core library desugaring passes `java.time` where unchanged
classes expect `j$.time`, and a changed class is not relocated off the simulator's Guava
([Release builds and the app's Guava](#release-builds-and-the-apps-guava)), which matters only to
a changed class that calls into a relocated package itself.

Cadence (13 tests), after a one-line edit to a composable in its KMP `shared` module: 85 s, of
which 39 s is the Gradle compile (Kotlin rebuilds all of `shared` for a common-source edit) and 33
s the tests. Rebuilding both APKs and running `--instrument` took about 127 s. A test added and an
app function changed in one edit ran from the overlays alone: a new test method, calling a new
function, passed; changing what the function returns failed it. With nothing changed since the
base, a run takes 12 s.

With the warm compiler, the same suite's `MainActivityLaunchTest` after its base:

| Edit | Compile | Run |
| --- | --- | --- |
| A body in `shared` and its caller's test, with Gradle | 20–42 s | 30–73 s |
| A new test method | 4.2 s (warm) | 13.9 s |
| A new function in `shared` and a test calling it (two compilations, in order) | 4.8 s (warm) | 14.3 s |
| That function's body changed (the test failed, as it should) | 4.0 s (warm) | — |
| Its return type made nullable | Gradle, 22 s | — |

### Devices from inside the test

A test plays the devices around the app with `:simulator-device`'s `SimulatorDevice` rule
(`ee.schimke.composeai:simulator-device`, package `ee.schimke.simulator.device`), on the test APK's
class path: `androidTestImplementation("ee.schimke.composeai:simulator-device:<version>")`.

```kotlin
@get:Rule(order = 0) val device = SimulatorDevice()
@get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

@Test
fun showsTheDrive() {
  val name = device.usb.attach(vendorId = 0x0781, productId = 0x5581, product = "Ultra Fit")
  compose.waitUntil { compose.onAllNodesWithText("Ultra Fit").fetchSemanticsNodes().isNotEmpty() }
  device.usb.detach(name)
}
```

- **`usb`**: `attach` (`vendorId`, `productId`, `product`, `manufacturer`, `serial`,
  `deviceClass`, `storage` a volume label, `storageDir`, `permission`; returns the device name),
  `detach`, `policy`, `answer`, `status`: the [`usb` command](#usb-devices-and-removable-storage).
- **`bluetooth`**: `enable`, `disable`, `connect` (headphones, or `profiles = listOf()` for a
  serial-port device), `advertise` (a BLE peripheral, with a `gatt` spec), `disconnect`,
  `remove`, `battery`, `rfcomm`, `status`: the [`bluetooth` command](#network-wi-fi-and-bluetooth).
- **`command(cmd, args)`** runs any control-channel command (`network`, `notifications`,
  `clipboard`, …) and returns its result; **`shell(line)`** runs an adb shell line through the
  [translation](#adb-equivalents). A command that fails throws `SimulatorCommandException` with the
  simulator's error.

The instrumentation runs in the simulator's JVM, so a command is a call into it, not a socket: the
rule finds `SimulatorHooks.command` by reflection, which runs the command on the main thread as a
line of `--control` runs, and answers with its result as JSON text. Nothing waits for the UI to
settle after it (a `wait` is refused): the test waits for what it expects, with Compose's
`waitUntil` or Espresso, on its own thread while the main thread keeps looping. Events (`usb`,
`gatt`, `rfcomm`) are not delivered to the test; it reads state with `status()`. Every test of a
run shares one simulator, so after each test the rule unplugs what it plugged in through `usb` and
removes what it connected or advertised through `bluetooth` (unbonding what `connect` bonded, which
`remove` alone leaves in `getBondedDevices()`); `afterTest { … }` adds a cleanup of the test's
own. On a device or an emulator the rule skips the test (an assumption failure).

**The browser.** An `--instrument` or `--android-test` run starts with `--browser none`, where a
link or a Custom Tab is a `handoff` and nothing opens. The mode is chosen when the simulator
starts and does not change during a run, so a test that signs in through a Custom Tab declares
the mode it needs, `SimulatorDevice(browser = "device")`, and the run passes it:
`--instrument test.apk --browser device` (or `script`, `host`). In a run with another mode the
rule fails the test, naming the flag, rather than letting the sign-in hang. `browserMode` reads
the run's mode.

[`samples/usb`](../samples/usb) attaches USB devices mid-test and asserts on the Compose UI.

### Sharding

`--shards N` (Gradle: `-PcomposePreview.simulatorShards=N`) runs one suite across N simulators at
once, as AndroidJUnitRunner's `-e numShards` does: each test belongs to the shard its display
name's hash picks, so every selected test runs exactly once. The shards' output is interleaved on
stderr behind `[i/N]`. Their reports are merged into the one `--test-json` (with `"shards": N` and
the wall time as `durationMs`) and `--test-report`. The run fails when any test fails or any shard
ends without a report, which the merged `error` names.

Each shard boots the app on its own, and a boot is mostly CPU, so sharding pays only once the
tests outlast a boot. Measured on four cores, from warm caches:

| Suite | 1 simulator | Sharded |
| --- | --- | --- |
| `samples/android-instrumented` (8 tests, 6 s of tests) | 9.1 s | 11.7 s (2) |
| Cadence (13 tests, 4 s of tests) | 9.5 s | 15.9 s (3) |
| Confetti (8 Compose UI tests, 35 s of tests) | 50 s | 42 s (2) |

Shards run in separate JVMs, so nothing in memory is shared between tests of different shards; a
suite whose tests depend on each other's order should stay in one.

### A pool of started simulators

`--pool` (Gradle: `-PcomposePreview.simulatorPool=true`; `COMPOSE_PREVIEW_SIMULATOR_POOL=1` for
every run) runs the tests in a simulator started ahead of the run, so the JVM's start,
Robolectric's sandbox and the framework's setup of the app's resources, display and configuration
drop out of it. It is meant for the loop an agent runs: edit, rebuild, run the suite again.

The first `--pool` run starts the pool, a background process per user listening on a Unix socket
in `<cache>/simulator/pool/` (its log is `pool.log` there). The pool keeps standbys: simulators
launched with the run's own command plus `composeai.simulator.standby`, which stop just before the
app's `AppComponentFactory` creates the application, before any of the app's code has run. A run
takes a standby launched with the same command, less what one run of a suite changes (`--tests`,
the shard, the report paths), from the same working directory and with the same values of the
environment variables the simulator reads (`PATH`, `COMPOSE_PREVIEW_*`, the Java and library
paths): the run's own values go to it in its go line. `--pool-stop` ends runs under way as well as
the standbys. The pool relays its output and exit
code, and only once the run has ended starts the next standby, so that boot does not compete with
the tests. With `--shards N` it keeps N.

A rebuilt app or test APK converts to new jars, so its command matches no standby: that run boots
as without the pool and leaves a standby for the next. The pool keeps standbys for its two most
recent commands, four in all; each is an idle simulator JVM of a few hundred megabytes. It exits
after 30 minutes with no run, and `android-simulator --pool-stop` ends it at once. A run whose
client goes away (Ctrl-C, a cancelled build) takes its simulator with it.

Measured on four cores (each run after the first takes a started simulator):

| Suite | Without the pool | With it |
| --- | --- | --- |
| `samples/android-instrumented` | 9.1 s | 7.2 s (6.7 s in the simulator, from 11.1 s cold) |
| Cadence | 9.5 s | 7.9 s |

How the pieces fit:

- **Classes.** The test APK is converted and cached like the app's, and its classes go on the
  sandbox class path after the app's, so the app's own copy of a shared library wins (AGP leaves
  those out of the test APK anyway). The test APK is converted against the app's classes: test
  code calls into the app, a Kotlin interface's `$default` methods among its calls, and only the
  app's classes say such an owner is an interface. Tests are found by reading the test classes
  with ASM, not by loading them.
- **Two contexts.** `getTargetContext()` is the app's. `getContext()` is the test APK's, as on a
  device: its assets and resources (`androidTest/assets`, `androidTest/res`) and the test package
  name, over the app's files and services, since one process serves both.
- **Runner.** JUnit's `JUnitCore` stands in for `AndroidJUnitRunner`. `AndroidJUnit4` is pointed
  at androidx.test's device runner (`android.junit.runner`), since left alone it picks
  Robolectric's whenever that is on the class path, which would start a sandbox of its own. The
  instrumentation is the one the simulator already registered with `InstrumentationRegistry`.
- **The test APK's runner chooses the application.** The `<instrumentation android:name>` runner
  is instantiated and asked, through its `newApplication`, which `Application` it creates: a Hilt
  project's runner answers `HiltTestApplication`, which the app is then created as, as
  `am instrument` creates it. The runner is otherwise not used.
- **A device's fingerprint.** `Build.FINGERPRINT` is an emulator image's in a test run (unless
  `--fingerprint` says otherwise): Robolectric's own makes Compose's test rule pick Robolectric's
  idling strategy, which assumes the test thread is the main one, and Espresso then stopped
  waiting for Compose.
- **The home screen is not the app's.** The simulator's home screen runs in the app's process,
  but androidx.test's activity monitor does not see it, as a launcher in its own process is not
  seen: Back from the app's last activity leaves no activity resumed (Espresso's
  `NoActivityResumedException`).
- **androidx.test's device implementations.** Robolectric registers its own `ActivityInvoker`,
  `UiController` and `ControlledLooper` through `ServiceLoader`; they drive a paused main looper
  from the test thread, which the simulator's looping main thread refuses. The test and main
  threads see the sandbox without those registrations, so androidx.test uses what it uses on a
  device: activities start with `startActivity`, which `Navigator` carries out, and Espresso
  synchronises with the main thread.
- **The test APK's manifest.** `ActivityScenario` starts androidx.test.core's `BootstrapActivity`,
  `EmptyActivity` and `EmptyFloatingActivity`, which a device finds in the test APK's manifest.
  They are declared under the app's package, since one process serves both, with framework themes
  in place of the test APK's, whose resources are not loaded.
- **The instrumentation.** `waitForIdleSync`, `runOnMainSync` and `startActivitySync` from the
  test thread are handed to the main thread and waited for; `startActivitySync` waits for the
  activity to resume, as on a device.
- **Espresso's clock.** Espresso's `UiController` loops the main queue itself, and Robolectric's
  paused queue waits there for the simulated clock, which only the simulator's loop advances. While
  Espresso holds the main thread that way, the clock is advanced in real time.
- **UiAutomator.** The test APK's `androidx.test.uiautomator` classes are its own: the converter
  drops only the androidx.test classes the simulator itself carries (core, monitor, runner, rules,
  espresso), read from its jars. `UiDevice` searches the window in front in the simulator's back
  stack (a dialog, a bottom sheet, the home screen brought forward by a widget pin request), read
  on the main thread; `waitForIdle`, which UiAutomator calls before every search, waits for the
  windows to stop drawing (150 ms quiet, 1.5 s at most), so a sheet's items are not tapped while
  they slide in. `pressBack` and `pressHome` go where the `key` command sends them: Back to the
  shade, the home screen's sheets (it cancels a widget pin request) or the app's
  `OnBackInvokedCallback`.
- **Accessibility.** A test that connects `UiAutomation` (`getUiAutomation()`, which
  `UiDevice.getInstance` calls) turns accessibility on, as the system server does on a device:
  `AccessibilityManager.isEnabled()` reads true in the app from then on (touch exploration stays
  off, as without TalkBack), and the `AccessibilityEvent`s views send (clicks, focus, scrolls,
  window state and content changes, live regions) reach `executeAndWaitForEvent` and the listener
  UiAutomator sets. So `clickAndWait(Until.newWindow())` returns true when the click opens a
  window, and `scroll`, `scrollUntil` and `fling` report the end of a list, instead of timing out.
  Google's Accessibility Test Framework runs unchanged, through Espresso's `AccessibilityChecks`,
  Compose's `enableAccessibilityChecks()` or on UiAutomation's nodes with a screenshot for its
  contrast checks; [`samples/accessibility`](../samples/accessibility) covers each.
- **Assistive-tech flows.** Beyond static rules, `--screen-reader` (or the `screenReader` command)
  runs a simulated screen reader over the live accessibility tree: it computes an approximate
  TalkBack-style linear traversal order (`traversalBefore`/`After`, `isScreenReaderFocusable`,
  merged Compose semantics, headings, live regions, pane titles), builds announcement text (label,
  state, role, hint, `stateDescription`, collection info), and acts strictly through accessibility
  actions (`ACTION_ACCESSIBILITY_FOCUS`, `ACTION_CLICK`, `ACTION_LONG_CLICK`, scroll, custom
  actions). Passing `switchAccess: true` restricts scanning to actionable controls. Real keyboard
  and D-pad focus traversal (`Tab`, `Shift+Tab`, arrows, `Enter`/`Space`) works on phones, tablets
  and ChromeOS form factors, with the `focus` command reporting focus traps and invisible focus.
  On a TV, whose remote has no Tab key, `focus`'s `to` and `audit` walk with the D-pad instead,
  towards the control when it is on the screen, and `activate` presses OK (`DPAD_CENTER`). Left and
  right also change a focused slider, so a walk over one can move it.
  Scenarios support `a11yNext`, `a11yPrevious`, `a11yTo`, `a11yActivate`, `a11yScroll`, and
  `expect.announced`, and any label-based scenario can be rerun unchanged with
  `--input-mode screen-reader`, `--input-mode keyboard`, or `--input-mode switch`; the report
  records the announcement transcript, unlabelled/unreachable controls, and focus traps (and emits
  `a11y.missing-label`, `a11y.unreachable`, `a11y.focus-trap`, and `a11y.invisible-focus`
  findings when `--findings a11y` is enabled). TalkBack itself is closed-source, so the traversal
  order and announcement phrasing are documented approximations.
- **Which tests run.** As AndroidJUnitRunner's filters: a test whose `@SdkSuppress` (on the
  method, else the class) excludes the simulated API level and code name is left out, as is one
  marked `@RequiresDevice`.
- **An app's own widgets.** An `AppWidgetHost` the app runs itself allocates ids from the
  device's id space; `bindAppWidgetIdIfAllowed` binds them to the app's provider and sends it
  `APPWIDGET_ENABLED` and `APPWIDGET_UPDATE`, as the service does for a host holding
  `BIND_APPWIDGET` (which a test adopts from the shell); the provider's `updateAppWidget` reaches
  the host views the app created, and `updateAppWidgetOptions` sends `APPWIDGET_OPTIONS_CHANGED`.
- **Frame commits.** `ViewTreeObserver.registerFrameCommitCallback` callbacks run on the main
  thread once the frame they were registered for is drawn; Robolectric's native renderer never
  calls them back.
- **Back and focus.** Espresso's injected keys go where the system sends them, as UiAutomator's
  do: Back to an opted-in window's `OnBackInvokedCallback` (API 33's static opt-in check
  included). A dialog over the resumed activity has window focus, as on a device, so
  `inRoot(isDialog())` finds it. While Espresso holds the main thread, the simulator's cycle still
  runs, so a finish or a start an action causes is applied before Espresso looks.
- **Screenshots from the test thread.** `PixelCopy.request`, which Compose's `captureToImage()`
  calls, copies on the main thread while the test's thread waits.

The simulator fixes that came out of it apply to every launch, not only tests:

- the top resumed activity of each display has window focus (`hasWindowFocus()`,
  `onWindowFocusChanged`); Robolectric's `ActivityController.setup()` gives none;
- an app's own `Activity.recreate()` re-creates through `Navigator`, as the `recreate` command
  does, instead of crashing in `ActivityController.recreate()`; an activity the app's
  `AppComponentFactory` constructs (Hilt, Koin, Metro) is built through that factory again, with its
  non-configuration instances (ViewModels) kept;
- `InputManager.injectInputEvent` (how Espresso and `Instrumentation.sendPointerSync` inject)
  reaches the window, as `UiAutomation`'s does;
- audio: `MediaExtractor` reads real files, audio decoders and an AAC encoder are in
  `MediaCodecList`, and `AudioTrack` / `MediaPlayer` / `SoundPool` play through the host
  ([Audio playback, files and codecs](#audio-playback-files-and-codecs));
- a service bound from another thread (a `Messenger` from an app's worker, as Firebase's session
  client sends) is created on the main thread;
- every converted class is public, as ART treats classes for reflection: HotSpot refused a public
  member of a non-public class (a Kotlin `private data object`'s `INSTANCE`, read by
  kotlinx.serialization);
- the simulated clock keeps up with real time. Robolectric's loop advanced it by the time it spent
  waiting, not the time it spent running tasks and drawing, so a busy UI fell three to four times
  behind, while other threads (a test's waits, network timeouts, a long press held for real) count
  real time;
- `SystemClock.sleep` off the main thread sleeps, as on a device, instead of jumping the clock:
  UiAutomator's long press is a down, a sleep and an up;
- the home screen's resize frame sits on the widget (it was drawn without the status bar's
  offset), with Launcher3's edge handles, and stays on the widget after each resize
  ([before and after](design/evidence/simulator-launch/widget-resize-frame-before-after.png)); and an app
  that asked to pin a widget from the front comes back once the request is answered, as a device's
  launcher shows its confirmation as a dialog over the app.

Cadence's own suite (13 tests: launch, notifications, Media3 transcoding with chapter splits, a
storage tree URI) passes at `--sdk 36` (its notification tests assume API 36). Home Assistant
RemoteCompose's app suite, which drives the launcher with UiAutomator (long-press menus, widget
pinning with cancel and confirm, resize handles), hosts its own widgets with an `AppWidgetHost`
and captures Compose screenshots, passes 43 of its 47 tests at `--sdk 36 --qualifiers
w411dp-h914dp-xxhdpi`, every UiAutomator and `captureToImage` test among them (its one API 37 test
is left out by its `@SdkSuppress`, as on an API 36 device). Of the rest, two are skipped by the
suite itself; one IME test measures a doubled bottom inset at that density (it passes at the
default display); and a preview comparison passes alone but not after the rest of the suite.

Four of the `android` organisation's projects, their own suites unchanged, at the levels from 33
their CI runs (or their targetSdk): architecture-samples 38 of 38 (API 35; Hilt through its
`CustomTestRunner`), nav3-recipes 21 of 21 (API 33; predictive Back, dialogs), nowinandroid's app
11 of 11 (API 34; Hilt, `NiaTestRunner`), compose-samples' JetNews 4 of 4 and Jetchat 11 of 13 (API
33; the two failing use `Modifier.blur`'s runtime shader, which Robolectric's native shader
compiler rejects). A library module's test APK instruments itself: pass it as both APKs
(`android-simulator lib-androidTest.apk --instrument lib-androidTest.apk`); nowinandroid's eight
non-Hilt module suites pass that way.

Not yet:

- `InstrumentationRegistry.getArguments()` is empty (no `-e` arguments), and there is no
  orchestrator, `ClassRule`-level isolation or per-test process.
- `UiAutomation.executeShellCommand` knows `am wait-for-broadcast-idle`; anything else runs
  through the [adb shell translation](#adb-equivalents) and answers with that command's JSON, not
  the device tool's text. Screenshots through
  `DeviceCapture`, and permissions granted with `GrantPermissionRule` are untried. UiAutomator
  searches only the active window (multi-window search needs `AccessibilityWindowInfo`s the
  simulator does not provide), and logs that it cannot verify its service flags, since
  `UiAutomation.getServiceInfo()` is null. An `AccessibilityEvent`'s `getSource()` is null: it
  needs a service's connection to the window.
- A crash on the main thread ends the simulator, as it ends the process on a device; the run then
  reports no summary.
- `--instrument` is not combined with `--control`, `--pair`, `--install` or `--app`; with
  `--project`, `--android-test` takes its place ([below](#from-a-project)).

## Audio playback, files and codecs

Robolectric's `MediaExtractor` knows only tracks a test registered, it has no codecs at all, and its
`AudioTrack`, `MediaPlayer` and `SoundPool` produce no sound or real-time pacing. The simulator
answers all three:

- **Playback (`AudioTrack`, `MediaPlayer`, `SoundPool`).** PCM written to `AudioTrack` (such as from
  Media3 / ExoPlayer's `DefaultAudioSink`), as well as real files, URIs and raw resources played
  through `MediaPlayer` and `SoundPool`, flow through `HostAudio`. Files are decoded by the host's
  `ffmpeg` ([codecs](#audio-playback-files-and-codecs) below), or without one by the simulator
  itself: Ogg Vorbis, WAV, AIFF and AU. One nothing decodes plays in `MediaPlayer` as silence (a
  second of it where its length is not known), and the [error report](design/SIMULATOR_ERRORS.md)
  says so:
  - **Real-time pacing and backpressure.** `getPlaybackHeadPosition()` and `getTimestamp()` advance
    at the track's sample rate while playing, freeze on `pause()`, and reset on `flush()` / `stop()`.
    `WRITE_NON_BLOCKING` respects the track's buffer capacity so ExoPlayer streams smoothly in real
    time instead of draining a whole song instantaneously.
  - **Host speakers.** When running with a window (`--audio host`, the default windowed), PCM plays
    to the host's speakers via `javax.sound.sampled.SourceDataLine`, scaled by both the track's gain
    and `AudioManager.STREAM_MUSIC` volume (with a **View → Mute Sound** toggle). On machines without
    audio hardware, or when headless (`--control stdio`, CI, `--audio mute`), playback falls back to
    silent real-time pacing with full level metering and optional WAV capture. Pass `--audio none`
    to keep Robolectric's no-op audio shadows.
  - **Volume and outputs.** A built-in speaker (`TYPE_BUILTIN_SPEAKER`) is present at startup;
    `AudioManager` volume changes adjust host playback immediately and broadcast
    `android.media.VOLUME_CHANGED_ACTION` (so AndroidX `MediaRouter` and Horologist's
    `SystemAudioRepository` stay in sync); `bluetooth connect` also selects the Bluetooth A2DP route
    in `MediaRouter`.
  - **Control channel (`audio`) and WAV capture.** `{"cmd":"audio"}` reports playback state, active
    and recent tracks, output devices, volume, `rmsDb` / `peakDb`, `nonSilentFrames` and `hostOutput`.
    Optional fields toggle mute (`"mute":true|false`), set media volume (`"volume":10`), or start and
    stop WAV recording (`"record":"/path/to/out.wav"` / `"record":false`; or `--audio-record <path>`
    at launch).
- **`MediaExtractor`** reads a path, a `file:` or `content:` URI, or an `http(s)` URL (with the
  request headers given) that is an MP3, WAV, MP4 / M4A (not fragmented), or Matroska / WebM. A
  URL or `content:` source is copied to read once its first bytes show one of those, so an HLS or
  MPEG-TS stream is not fetched. It reports each track's format (`mime`, sample rate, channels,
  `durationUs`, `csd-0` for AAC, width and height for video; from Matroska also the frame rate,
  an HDR `color-transfer` and each codec's `CodecPrivate` as `csd-0`, split into `csd-0` and
  `csd-1` for Vorbis) and its samples (`readSampleData`, `advance`, `getSampleTime`,
  `getSampleFlags`, `seekTo`). Anything else falls back to Robolectric's registered tracks.
- **Codecs.** `c2.simulator.mp3.decoder` (`audio/mpeg`), `c2.simulator.aac.decoder`
  (`audio/mp4a-latm`), `c2.simulator.flac.decoder` (`audio/flac`), `c2.simulator.opus.decoder`
  (`audio/opus`), `c2.simulator.vorbis.decoder` (`audio/vorbis`), and `c2.simulator.aac.encoder`
  (PCM to `audio/mp4a-latm`, AAC-LC) are in `MediaCodecList`, so Media3's `ExoPlayer` and
  `Transformer` (and an app's own `MediaCodec`) find them. They run in both synchronous and
  asynchronous (`setCallback`) modes on the host's `ffmpeg`, one process per codec instance, with
  real output: what the codec makes comes back as it makes it, not one output per input as
  Robolectric's own fake codecs do. `ffmpeg` is `-Dcomposeai.simulator.ffmpeg` or
  `COMPOSE_PREVIEW_FFMPEG` if set (`none` turns the codecs off), else the first on `PATH`; without
  one, no codec is listed and media work fails as it did before. `ffmpeg` runs on the host's own
  loader (`LD_LIBRARY_PATH` dropped), not the simulator JVM's.

- **Muxer.** `MediaMuxer` writes a real MP4 or 3GPP file for AAC audio and H.264 video tracks
  (`esds` and `avcC` from the tracks' `csd-*`, each sample timed from its presentation time), so a
  recorder built on `AudioRecord`, `MediaCodec` and `MediaMuxer` saves a file that plays. Another
  output format (WebM, Ogg) or track type is written as Robolectric did: the samples alone.
- **Recording.** `AudioRecord` and `MediaRecorder` record the [`microphone`](#the-control-channel): a blocking
  read waits as long as a device's does, `getMaxAmplitude` follows the sound, and `MediaRecorder`
  encodes what it heard with the host's `ffmpeg` into the output format asked for (a WAV without
  one). Its video sources are not recorded.

Not yet: video codecs (Media3 writes MP4 with its own muxer).

## Firebase

The simulator supports both **real Firebase Local Emulator Suite backends** and **local platform
emulation** for Firebase services that have no official emulator:

- <a id="the-real-firebase"></a>**The real Firebase is off by default.** An app under test should
  not write to its production project, so the simulator refuses the hosts only Firebase's SDKs talk
  to, as if they did not resolve. `--firebase-live` (`firebaseLive` over MCP, or in a `--state`
  file's `launch`) lets them through.

  | Service | Default | Instead |
  | --- | --- | --- |
  | Telemetry uploads (Crashlytics, Sessions, Performance, Cloud Messaging's own events) | taken in the simulator, never sent, so the SDK neither logs a failure nor retries | `status` counts them as `uploadsKept`; [the privacy audit](#privacy-and-data-safety-audit-android-simulator-privacy---privacy-canaries) sees each |
  | Analytics | `logEvent`, user properties and ids are captured; the SDK's own upload is refused | `analyticsEvents` |
  | Installations | a local id and token | |
  | Cloud Messaging | a local token | `fcmSend` |
  | Remote Config | a fetch fails as it does offline, leaving the app's defaults | `remoteConfigSet` |
  | Auth | answered by [the simulator's own Auth emulator](#sign-in-with-google-into-firebase-auth) | `--firebase-emulator auth`, or `auth=none` for nothing: refused |
  | Firestore, Realtime Database | refused: the SDKs work from their offline cache | `--firebase-emulator firestore`, `database` |
  | App Check, In-App Messaging, Data Connect, AI Logic, ML | refused | |
  | Cloud Storage, Functions, Hosting | reachable: apps also use them by plain URL, such as an image's download link | `--firebase-emulator storage`, `functions` |

  With `--firebase-live`, sign-in with the simulated Google account still fails, as real Firebase
  checks its token's signature, and Cloud Messaging keeps its local token. An app whose release build
  renamed the SDK's classes loses the stand-ins for telemetry and installations, but its hosts are
  still refused. `--disable-plugin firebase` turns all of this off, the refusal with it. A page in a
  Chromium WebView has its own network stack and is not covered.
- **`10.0.2.2` host-alias routing.** `NetworkGate` rewrites connections to `10.0.2.2` (the Android
  Emulator host alias) to `127.0.0.1` automatically, so APKs that already call
  `useEmulator("10.0.2.2", ...)` reach a running local emulator suite directly.
- **Firebase Local Emulator Suite (`--firebase-emulator`).** Pass:
  - `--firebase-emulator auth` or `--firebase-emulator auth,firestore` (bare service names: reuses
    an already-running Emulator Hub if it serves those services; otherwise writes a temporary
    `firebase.json` cleaned up on exit and starts `firebase emulators:start --only ...`, falling
    back to `npx --yes firebase-tools` when `firebase` is not on `PATH`),
  - `--firebase-emulator auto` (discover running emulators via Emulator Hub `127.0.0.1:4400/emulators`),
  - `--firebase-emulator hub=host:port` or `--firebase-emulator auth=9099,firestore=8080,database=9000,storage=9199,functions=5001`,
  - `--firebase-emulator auth=none` (not the simulator's own Auth emulator, which an app with
    Firebase Auth otherwise starts on; [below](#sign-in-with-google-into-firebase-auth)), or
  - `--firebase-emulator path/to/firebase.json` (reuses a running Hub on its configured port, or
    starts `firebase emulators:start` and tears it down automatically when the simulator exits).
  Use `--firebase-project <id>` to override the project ID. Otherwise, with a discovered Hub,
  it is the project that Hub was started for, read from the locator file `firebase emulators:start`
  writes (`<tmpdir>/hub-<project>.json`). A suite started for a `demo-*` project keeps every
  account and document under that project whatever project the app's requests name, so the admin
  actions below must use it. Failing that, it is `.firebaserc`, the APK's `string/project_id`
  resource from `google-services.json` (inferred from `resources.arsc`), the app's `FirebaseOptions`,
  or `demo-simulator`. On launch, `:simulator-firebase-emulator` reflectively
  wires bundled `FirebaseAuth`, `FirebaseFirestore`, `FirebaseDatabase`, `FirebaseStorage`, and
  `FirebaseFunctions` instances via `useEmulator(host, port)`. The app may send plain HTTP to each
  of those addresses, at that port, even where its
  [network security config](#network-security-config) forbids it.
- **Control channel (`firebase`).**
  - Emulator admin: `status`, `connect`, `clear` (`service: all|firestore|auth|database`),
    `authCreateUser`, `authListUsers`, `authOobCodes`, `authVerificationCodes`, `firestoreGet`,
    `firestoreSet`, `firestoreDelete`, `databaseGet`, `databaseSet`.
  - **FCM (local IPC):** handles GMS `com.google.android.c2dm.intent.REGISTER`/`UNREGISTER` with a
    deterministic simulator token, and delivers `com.google.android.c2dm.intent.RECEIVE` /
    `NEW_TOKEN` to the app's manifest `FirebaseMessagingService` via `fcmToken`, `fcmRotateToken`,
    `fcmSend`, `fcmMessages`, `fcmClear`.
  - **Remote Config, Analytics, Crashlytics (local capture/override):** `remoteConfigSet`,
    `remoteConfigGet`, `remoteConfigClear`, `analyticsEvents`, `analyticsClear`, `crashlytics`,
    `crashlyticsClear`.
  - In a `--state` file, the `firebase` section's Remote Config entries apply before
    `Application.onCreate()`, so a flag read once at startup sees its launch value:

    ```yaml
    firebase:
      action: remoteConfigSet
      values:
        livery_enabled: "true"
    ```
- **Sign in with Google into Firebase Auth.** An app that signs in with Google through Credential
  Manager and hands the ID token to `FirebaseAuth.signInWithCredential(GoogleAuthProvider…)` signs
  in end to end against the Auth emulator: the simulator answers [Sign in with
  Google](#prompts-sign-in-and-the-keystore) with the `auth` command's account, and the emulator
  accepts its token, which nobody signs. Real Firebase does not: there the sign-in fails, and the app
  stays signed out. The simulator's own Auth emulator ([next](#sign-in-with-google-into-firebase-auth))
  is there by default. For Firebase's, a single flag starts it and infers the project ID from the
  APK's `google-services` resources:

  ```
  android-simulator app-debug.apk --firebase-emulator auth --control stdio
  ```

  Or against an Auth emulator you started separately:

  ```
  firebase emulators:start --only auth --project <the app's project id>
  android-simulator app-debug.apk --firebase-emulator auth=9099 --firebase-project <id> --control stdio
  ```

  After the app's sign-in, `{"cmd":"firebase","action":"authListUsers"}` lists the user, with a
  `google.com` provider whose `rawId` is the `auth` account's id. Confetti's sign-in (Credential
  Manager's `GetSignInWithGoogleOption`, then Firebase Auth) runs this way: its Account screen shows
  the signed-in user.
- <a id="sign-in-with-google-into-firebase-auth"></a>**The built-in Auth emulator.** The
  simulator answers Firebase Auth itself, with no Firebase CLI and no network, for every app that
  bundles `FirebaseAuth` under its own name. It stays out of the way of an Auth emulator given by
  address, and of `--firebase-live` (add `--firebase-emulator auth=builtin` to have both). To
  launch without it, so that every sign-in fails as it does offline:

  ```
  android-simulator app-debug.apk --firebase-emulator auth=none --control stdio
  ```

  It signs in with an identity provider's ID token (Google's), an email and password, and
  anonymously, with the account updates, linking and token refreshes that follow. Phone numbers,
  email links and codes, and multi-factor sign-in need the real emulator. Its accounts are
  kept through a `restart`, though an app comes back signed out: Firebase encrypts its session with
  a key from the keystore, which a restart empties. `{"cmd":"firebase","authEmulator":true}`, or **Auth emulator** in the
  Firebase control panel, turns it on in a running app (one that initialises Firebase itself,
  after `Application.onCreate()`, needs this) and `false` turns it off. Firebase's SDK has
  no way back from an emulator, so off leaves the app on it, refusing new sign-ins (an account
  signed in stays so). The apksim backend has it too, with `authEmulator`, `authListUsers`, `--firebase-live` and
  `--firebase-emulator auth=none` or `auth=builtin`; there the app stays signed in after a `restart`, and `auth=none` leaves it on the
  real Firebase. As with the real emulator, nobody signs the tokens, so an app's own server
  that verifies them refuses them, however signed in the app looks.
  <a id="refused-sign-in"></a>Logcat then has a `SimulatorSignIn` warning for each refusal, and the
  [error report](design/SIMULATOR_ERRORS.md) an entry, with the server's own reason: Confetti says only "Error while adding bookmark".
  It covers a 401 or 403 to a request whose `Authorization: Bearer` is a token of the simulator's
  (Google's simulated account's too), sent with OkHttp 5 under its own names, whether or not the
  network inspector records. It is said once the app has read the refusal or closed it, and quotes
  what the app read. On the apksim backend it is any HTTP client's request with
  an `Authorization` header, refused while the app is signed in with a simulated account: apksim redacts the header, so
  that it was the simulated token is likely, not known. It comes from the network inspector, so not with
  `--no-inspect-network`, and is in the simulator's own `logcat` and `errors`, not in `adb logcat`.

## Plugins

Every built-in Google Play services, Play Store, Health Connect, and Firebase module is loaded
through the published plugin SPI, **`ee.schimke.composeai:simulator-plugin-api`**, using standard
Java `ServiceLoader`. Apps and SDK authors can implement their own plugins against the same API to
register Robolectric shadows, startup hooks, system-UI/intent interceptors, persistent stores, and
custom control-channel commands.

### Writing a plugin

Depend on `ee.schimke.composeai:simulator-plugin-api` as `compileOnly` (the simulator provides it
at runtime with zero Kotlin stdlib or Robolectric runtime coupling):

```kotlin
dependencies {
  compileOnly("ee.schimke.composeai:simulator-plugin-api:<version>")
  // Only needed if your plugin defines @Implements Robolectric shadows:
  compileOnly("org.robolectric:annotations:4.19-beta-1")
  compileOnly("org.robolectric:shadowapi:4.19-beta-1")
}
```

Implement `ee.schimke.composeai.simulator.plugin.SimulatorPlugin`:

```java
package com.example.sim;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.Set;
import org.json.JSONObject;

public final class ExampleSdkPlugin implements SimulatorPlugin {
  @Override
  public String id() {
    return "example-sdk";
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment env) {
    sandbox.addShadow("com.example.sdk.ExampleClient", "com.example.sim.ShadowExampleClient");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    // Install engines, register SystemUi/IntentSender handlers, take --state entries, or emit events.
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("exampleSdk");
  }

  @Override
  public String commandUsage(String commandName) {
    // Optional: what `plugins` reports, so an agent can use the command without knowing the plugin.
    return "{op?: status|reset} the example SDK's state";
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) {
    return new JSONObject().put("ok", true);
  }
}
```

Register the implementation class in
`META-INF/services/ee.schimke.composeai.simulator.plugin.SimulatorPlugin`:

```text
com.example.sim.ExampleSdkPlugin
```

**System screens.** A plugin whose SDK opens a screen of Play services' or the system's (an
account picker, a consent sheet) can catch the intent with `addSystemUiHandler` and draw that
screen itself: `context.startSystemScreen(screen, request, requester, requestCode)` puts an
`Activity` of the plugin's over the app as another process's screen, and what it passes to
`setResult` before `finish()` reaches the app's `onActivityResult`. The legacy Google Sign-In
picker (`GoogleAccountPickerActivity`) is one.

### Control panels

A plugin can also give people controls for the state it simulates: a fitness SDK's step count, a
sensor's reading, a fake server's mode. Implement `ControlPanel` and register it from
`onSessionStart`; sim.coo.ee shows it under the device, the desktop simulator in its Controls
window (View › Controls), and the MCP App in a Controls drawer that stays hidden until its ⋯ menu
opens it (there each control is a plain HTML input, not the panel's document). Every host shows
the **featured** panels (generally useful whatever the app does: `location`, `widgets` for an app that has some, and on a watch `whs`
and `wear-watchface`)
and those the app is using; the rest wait behind a menu. On sim.coo.ee the featured panels, those
the app is using and those it has used this session are on the page; an **Add a control panel**
menu lists the rest, and a panel added from it stays (for that app, in that browser) until its ×
takes it off (a featured panel taken off stays off until it is added again). The desktop's Controls
window and the MCP App's drawer put the rest behind **Show N more panels**. Each panel is a Remote Compose document, written by default from the
panel's controls, so a plugin writes no UI:

```java
@Override
public void onSessionStart(PluginSessionContext context) {
  context.addControlPanel(
      new ControlPanel() {
        public String id() { return "example-sdk"; }
        public String title() { return "Example SDK"; }
        public List<ControlSpec> controls() {
          return List.of(
              ControlSpec.integer("pending", "Pending orders", 0, 50),
              ControlSpec.choice("mode", "Server", "ok", "slow", "down"),
              ControlSpec.action("push", "Send a push"));
        }
        public JSONObject values() { return engine.values(); } // {"pending": 3, "mode": "ok"}
        public boolean isActive() { return engine.hasClients(); } // the app is using it now
        public void setValues(JSONObject values) { engine.apply(values); }
      });
}
```

- **Controls** are `number`, `integer` (a slider and a field, `min`..`max` by `step`), `toggle`,
  `choice`, `text` and `action` (a button), each with an optional `withUnit` and `inGroup`.
  `ControlSpec.coerce` checks every value against its range before `setValues` sees it.
- **Status** (`ControlSpec.status(key, label)`) is read-only output: a line of text from
  `values()` that says what the simulated service is doing (an exercise's state and laps, a
  download's progress, the devices a Home app has commissioned). `setValues` never receives one.
- **`CommandControlPanel`** is a panel over a plugin's own command, for plugins whose state is
  already a `describe()` JSON and a `command(JSONObject)`: give it a `ControlPanelSpec` (id, title,
  order, controls) and it reads values from `describe()` (plus `derived()` for status lines and
  renamed fields), sends edits as one `command(fields)` and an action as `command({"action":
  key})`.
- **Featured.** `isFeatured()` (or `ControlPanelSpec`'s `featured` argument) marks a panel that is
  worth offering before the app uses it, such as the device's location; the `controls` listing and
  event carry it as `featured`. Leave it `false` for a panel about one service: hosts show those
  once the app uses them.
- **Activity.** The simulator polls `isActive()` and `values()` every main-loop cycle, at most
  every 250 ms, and sends `{"event":"controls","panel":{…}}` when either changes. sim.coo.ee opens a
  panel by itself when it becomes active (the app registered a callback, asked for updates) and
  leaves it collapsed, marked *not in use*, until then; the desktop's Controls window shows itself
  the first time one does, unless it was closed. Keep both methods cheap and free of side effects.
- **Built in:** `location` (latitude, longitude, accuracy, altitude, speed, bearing; the `location`
  command's fix) is active while the app holds a `LocationManager` request on any provider, or a
  fused location request, current-location request or geofence through `gms-location`. A plugin
  adds its own signal with `PluginSessionContext.addLocationUsage`. On a watch, `whs` (heart rate,
  steps, distance, calories, floors; the `health` command's values, which reach data providers,
  `SensorManager` listeners and Health Services clients) is active while the app holds a Health
  Services measure or passive callback, a passive listener service, or an exercise update listener.
- **Built-in plugins' panels** (each `<Plugin>ControlsSpec`, Android-free so the previews and
  tests below see the same controls as a session):

  | panel | sets | shows (status) | actions | in use when the app… |
  | --- | --- | --- | --- | --- |
  | `location` (10) | latitude, longitude, accuracy, altitude, speed, bearing | | | holds a location request, current-location request or geofence |
  | `fused-location` (15) | available, settings on, activity and confidence | requests, geofences | Reset | holds a fused location callback, listener, `PendingIntent` or geofence |
  | `whs` (20, watch) | heart rate, steps, distance, calories, floors | exercise state and type, laps, active time, the exercise's distance, steps and calories | Pause, Resume, Lap, End exercise | holds a Health Services callback, passive listener or exercise listener |
  | `widgets` (22, phone with a home screen) | the widget to add, the placed widget to change, its width and height in cells | the home screen's widgets (or why a change was refused), the chosen widget's size and description | Add, Picker, Show home, Configure, Update, Remove | has a widget on the home screen |
  | `wear-watchface` (24, watch) | the face shown, each slot's complication source, the face's flavor and style options | the face and how many slots are filled | Show watch face | shows its own face or has a complication bound |
  | `wear-complications` (25) | | active slots, pushes, last push | | has a complication slot showing |
  | `wear-widgets` (26, watch) | a switch per tile and Wear Widget the app offers: in the carousel or not | what the carousel holds | Show carousel | has a tile or widget in the carousel |
  | `gms-auth` (30) | signed in, email, display name, returning user, error code, FIDO available | signed-in account, SMS retriever | Reset | signs in, authorizes or waits for an SMS |
  | `play-billing` (35) | billing available, Play country, next purchase's outcome | products, purchases | Reset | connects a `BillingClient` |
  | `gms-pay` (40) | ready to pay, Pay API available, next payment's outcome, card network and last 4, next pass save | saved passes | Reset | asks whether it can pay, pays or saves a pass |
  | `gms-ads` (45) | next ad load, error code, placeholder, advertising ID, limit ad tracking | banners, last ad | Reset | initializes Mobile Ads or loads a banner |
  | `gms-cast` (50) | volume, muted | session, player | Connect, Disconnect, Play, Pause, Reset | listens for Cast sessions or is connected |
  | `gms-home` (55) | next commissioning's outcome | devices, shares, preferred Thread network | Add a device, Forget Thread networks, Reset | uses the Home APIs |
  | `gms-nearby` (60) | | advertising, discovering, discovered, pending, connected | Accept pending, Reject pending, Disconnect, Reset | advertises, discovers or holds a connection |
  | `gms-scanner` (65) | next barcode value and format, next barcode and document scan, page count | queued barcodes, scans | Reset | scans a barcode or document |
  | `mlkit-genai` (67) | whether Gemini Nano is there, tokens per second | who answers, waiting prompts, prompts, the last prompt | Reset | asks ML Kit GenAI whether the model is there |
  | `gms-maps` (70) | camera latitude, longitude, zoom, tilt, bearing, map type | overlays | Reset | shows a `MapView` |
  | `play-core` (75) | update available, version code, staleness, priority, flexible, immediate, install status, next update flow, next review | download, review prompts shown | Reset | launches an update flow, listens for install state or asks for a review |
  | `health-connect` (80) | SDK status | granted permissions, records, change log | Revoke all permissions, Reset | calls Health Connect or holds a changes token |
  | `firebase` (85) | | project, emulators, FCM token, Remote Config overrides, Analytics events, Crashlytics exceptions | Rotate token, Clear analytics, Clear crashes | registers for FCM, logs an event or records an exception |
  | `gms-blockstore` (90) | end-to-end encryption | entries, packages | Reset | stores or retrieves Block Store data |
  | `gms-restore-credential` (92) | asset links mode | credentials, last call | Clear app's key | creates or reads a restore credential |
  | `play-install-referrer` (95) | referrer, click and install-begin times, Google Play Instant, response code | | Reset | reads its install referrer |

  The watch's two panels are built from the app: `wear-widgets` from the tiles and widgets its
  manifest declares (and only when it has some), `wear-watchface` from the faces, sources, and the
  showing face's slots and style settings, which an androidx face reports once it has started.
- **Controls that change.** `controls()` is read once; a panel that offers other controls later
  registers again with the same id (`wear-watchface` does when the face changes, `widgets` when a
  widget is placed or removed), and the next
  poll sends it whole. sim.coo.ee and the desktop's Controls window play a new document for it
  when its controls differ from those they drew.

  A panel that has been in use stays so for the session, except where the service has a live
  registration to lose (location, Health Services, Nearby, Cast, maps, complications).
- **Command:** `{"cmd":"controls"}` lists every panel (`{"panels":[{id, title, order, active,
  document, controls, values}]}`); `{"cmd":"controls","op":"set","panel":"whs","key":"steps","value":9000}`
  or `…,"values":{"lat":51.5,"lng":-0.12}` changes values and replies with the panel;
  `{"cmd":"controls","op":"document","panel":"whs"}` answers with the panel's own document
  (base64), or `null` for the default one. sim.coo.ee lets viewers send `controls`, since each
  value is bounded by the panel's own spec; the raw `location` command stays operator-only.

#### As Remote Compose documents

Every panel is one Remote Compose document that draws the whole panel, its title and "in use"
badge included, written with rc-players' Compose Multiplatform creation API. A plugin writes its
own (Health Services' is `HealthServicesPanel`: the exercise as a card, with its buttons in a row,
above the daily readings); a panel without one gets a default written from its controls
(`NativeControlPanelDocument`), a row per control:

| control | default row |
| --- | --- |
| `integer`, `number` | its value, a bar, − and + (and −− and ++ for long ranges), each a host action |
| `integer` wider than a float holds exactly (±2^24, Play's version code) | `rc:input/number:v1`, typed |
| `toggle` | a switch; the whole row toggles it |
| `choice` | its options as chips, the chosen one filled |
| `action` | a button; consecutive actions share a row |
| `status` | its label over the line of text the panel reports |
| `text` | `rc:input/text:v1`, the one custom component |

`:simulator-controls-rc`'s `PanelControls` has these as components for a plugin's own panel
(`Header`, `NumberControl`, `ToggleControl`, `ChoiceControl`, `ActionRow` and `ActionButton`,
`StatusLine`, `TextField`), beside any Remote Compose of its own.

A document holds no state; the panel's controls are the contract between it, the host and the
plugin:

- **In:** the host sets a named value per control from the panel's `values`: a float per number,
  a boolean per toggle, text per choice, status and text, and the chosen option's index as the
  integer `<key>#index`; `panel.title` and `panel.active`. An integer too wide for a float is text.
- **Out:** a host action named for a control's key carries its new value (a float, 1 or 0, the
  option's text); one with no value presses an action. The host checks it against the control's
  spec (onto the step grid and range, one of the options, within the length) and sends it as
  `controls` `set`; the simulator applies it and reports the panel, and the document follows.
  Typed text and numbers go once the field is left or on Enter.

- **Desktop:** the Controls window plays each panel with rc-players' CMP player
  (`NativePanelPlayer`: `RcComposePlayer` in a Swing `ComposePanel`), sized from the document's
  own header. The CLI carries Compose Desktop and Skia for Linux, macOS and Windows.
- **sim.coo.ee:** the page plays each panel with rc-players' TypeScript player, which the service
  serves from its own origin as `/rc-player/bundle.js` (`remote-compose-player-js-dist`), and sets
  its values through the player's host API. The service answers `controls` `document` with the
  default document when the panel has none of its own, capturing it once per set of controls.

A plugin's own document is captured **at build time**: capture needs Compose and Skia on the JVM,
which the Android sandbox the plugin runs in doesn't have. The plugin ships the bytes as the
resource `simulator-panels/<id>.rc` and returns them from `ControlPanel.document()`, read once
when the panel is registered:

```java
@Override
public byte[] document() {
  return ControlPanel.bundledDocument(HealthControls.class, "whs");
}
```

In this repository, `:simulator-controls-rc`'s `capturePanelDocuments` task writes each panel in
`PanelDocuments` and a plugin module adds the output to its resources (`:simulator-wear` does,
for `whs`). A plugin built elsewhere runs `PanelDocuments.write`, or `ControlPanelDocument.capture`
on its own `@RemoteComposable`, from a Gradle task in its build:

```kotlin
val bytes =
  ControlPanelDocument.capture(widthDp = 360, heightDp = 200) {
    RemoteColumn {
      PanelControls.Header("Example SDK")
      PanelControls.NumberControl("pending", "Pending orders", min = 0.0, max = 50.0, step = 1.0)
      PanelControls.ActionRow { PanelControls.ActionButton("push", "Send a push") }
    }
  }
```

`:simulator-controls-previews` has a `@Preview` of every panel, with the values a demo session
might show (Health Services' own document beside the default ones), played by the desktop's player
(`:simulator-controls-player`). The Compose Preview workflow
(`.github/workflows/compose-preview.yml`) renders them with
[compose-preview](https://github.com/yschimke/compose-ai-tools) and posts a before/after diff on
each pull request; locally, `compose-render render --module :simulator-controls-previews`.

### Loading and managing plugins

- **CLI:** pass `--plugin <jar-or-dir>` (repeatable) to `android-simulator`. Pass
  `--disable-plugin <id>` (repeatable or comma-separated) to turn off any plugin by id.
- **Programmatic (`simulator-launch` / `simulator-testing`):** pass `plugins = listOf(...)` on
  `AppSimulatorLaunch` or `Simulator.start(...)`.
- **APK-bundled:** a plugin and its `META-INF/services/…` descriptor packaged in a debug or
  `androidTest` APK are discovered automatically without `--plugin`.
- **Introspection:** send `{"cmd":"plugins"}` on the control channel to list all active plugins,
  their `order`, their `commands`, each command's `usage` where the plugin gives one
  (`commandUsage`), and `startupMs`, what its start-up hooks (`onBeforeProviders`,
  `onBeforeApplicationCreate`, `onSessionStart`) took, with the plugins' total beside the list;
  `{"cmd":"controls"}` lists their control panels.
- **UI settles:** a command waits out the UI settle only when the plugin that handles it says it
  `changesUi` (by name, or by name and payload with `changesUi(name, payload)`, as Firebase does:
  its reads answer at once, every other action settles); no other plugin is asked. The simulator's
  own reads (`info`, `hierarchy`, `screenshot`, a bare `permissions`) answer at once; any command
  not known to be a read settles.
- **Over MCP:** `simulator_command`'s schema enumerates the built-in commands and the bundled
  plugins', but its `cmd` also takes any other name, so a plugin's command is sent like any other,
  with its arguments beside `cmd`. `plugins` is how an agent finds them, and an `unknown command`
  error names the commands the loaded plugins add.

Built-in plugin IDs: `firebase`, `gms-ads`, `gms-auth`, `gms-blockstore`, `gms-cast`, `gms-home`,
`gms-location`, `gms-maps`, `gms-nearby`, `gms-pay`, `gms-provider-installer`,
`gms-restore-credential`, `gms-scanner`, `gms-trusted-time`, `health-connect`, `mlkit-genai`,
`play-billing`, `play-core`, `play-install-referrer`, `splash-screen`, `wear-complications`, with a
phone's home screen `widgets`, and on a watch `wear-watchface` and `wear-widgets`.

## Constraints

What runs: apps whose UI is Compose or Views over the framework Robolectric shadows, with their
real `Application.onCreate()`. The sample app's Compose screens, `androidx.startup`, WorkManager
and its Room database start as they would on a device.

Two real apps, from their debug APKs: [Now in Android](https://github.com/android/nowinandroid)'s
demo flavor runs its Hilt graph, WorkManager sync and Room database, and every tab and Settings
work; [Confetti](https://github.com/joreilly/Confetti) starts with Firebase, Koin and Compose
Multiplatform resources on `--sdk 36` (its OkHttp needs API 36's classes) and runs its onboarding.
Home Assistant RemoteCompose (alias launchers), Cadence (Metro's `AppComponentFactory`) and
MeshCore run too. Renders are in
[`design/evidence/simulator-launch/`](design/evidence/simulator-launch/).

What does not, or not yet:

- **Native code.** `.so` files are built for Android (bionic). Unless a host build, the
  bionic route or the ELF loader below serves a library, `System.loadLibrary` throws `UnsatisfiedLinkError`; the simulator
  names the library and, on the control channel, sends an `error` event with `kind` `native`
  instead of exiting with no message. `Build.SUPPORTED_ABIS` leads with the host ABI, and
  `nativeLibraryDir` is a real directory. The first exception is a library with a host build in
  [`host-natives/index.json`](../host-natives/index.json):
  - graphics-path 1.0.1, which every stable Compose UI up to 1.12.x pins (`--sdk 34` and up);
  - AndroidX sqlite-bundled and Ink;
  - zstd-jni, JNA and libsignal.

  Conscrypt needs no host build: the simulator loads `org.conscrypt` from Robolectric's runtime,
  whose desktop Conscrypt brings its own library.

  `launch` reads that index at run time. It takes the build whose Android library has the same GNU
  build ID as the APK's, else the one at the APK's version, else the nearest, with a warning. It
  downloads that build once into `${XDG_CACHE_HOME:-~/.cache}/composeai/host-natives` and puts it
  on the simulator's `java.library.path`. `COMPOSE_PREVIEW_HOST_NATIVES_INDEX` points at another
  index (a URL or a file). Ahead of an offline run, `android-simulator host-natives` fetches the
  index and either what each `--apk` needs or each library's newest build (`--all-versions`: every
  build), checking each sha256. With `--dir <dir>` (and `--platform`, `--ref <release tag>` for a
  pinned index) it fills a directory instead of the cache, which `COMPOSE_PREVIEW_HOST_NATIVES_DIR`
  then serves read-only, fetching nothing; a simulator service reads it as `SIM_HOST_NATIVES_DIR`
  ([`SIMULATOR_SERVICE.md`](SIMULATOR_SERVICE.md#apps-with-native-code)). Which common
  libraries are affected, and the plan for the rest:
  [`design/SIMULATOR_NATIVE_LIBRARIES.md`](design/SIMULATOR_NATIVE_LIBRARIES.md).

  The second is the APK's own libraries that no host build serves, unrebuilt, in the
  [ELF loader](design/SIMULATOR_NATIVE_LIBRARIES.md#the-elf-loader). One it cannot serve fails with an
  `UnsatisfiedLinkError` that names what it needs.
  - On a Linux x86_64 host it runs the `lib/x86_64` ones, with native graphics and audio: an app's own
    C or C++, games, Unity, and all of a React Native APK's libraries.
    `ANDROID_SIMULATOR_ELF_LOADER=off` goes back to the [bionic route](design/SIMULATOR_BIONIC.md),
    which has glibc load them; so does a directory of stand-ins in `ANDROID_SIMULATOR_BIONIC`. With
    `ANDROID_SIMULATOR_BIONIC=off` as well, neither runs.
  - On a Mac with Apple silicon it runs the `lib/arm64-v8a` ones: plain JNI libraries, with no native
    graphics or audio, and not React Native. Antimine and MMKV run this way on an M4 Mac.
    `ANDROID_SIMULATOR_ELF_LOADER=off` turns it off.

  The next is a Flutter debug APK on a Linux x86_64 host. Its `libflutter.so` is not loaded: the
  distribution's `lib-flutter/libflutter.so` stands in for it, a shim that implements the Android
  embedding's `FlutterJNI` natives over Flutter's Linux embedder engine. `launch` reads the engine
  revision from the APK, downloads that revision's `linux-x64-embedder.zip` from Flutter's storage
  once (43 MB; `FLUTTER_STORAGE_BASE_URL` for a mirror) into
  `${XDG_CACHE_HOME:-~/.cache}/composeai/host-natives/flutter/`, and runs the APK's Dart kernel on
  it in JIT mode. Channels, plugins' Java halves, `tap` and `hierarchy` (from Flutter's semantics)
  work; release and profile builds (AOT), textures and platform views do not.
  `ANDROID_SIMULATOR_FLUTTER=off` turns it off; a directory holding `libflutter_engine.so` and
  `icudtl.dat` replaces the download. How it works:
  [`design/SIMULATOR_FLUTTER.md`](design/SIMULATOR_FLUTTER.md).
- **Google Play services, DRM** — Play services is reported installed but does not run
  ([above](#google-play-services)): its common clients (sign-in, Block Store, Restore Credentials,
  location, Maps, billing, Play Core, Cast, Nearby, Pay, ads, the scanner and more) are simulated
  in its place, and the Wearable Data Layer (with peers under `--pair` or `--data-layer agent`,
  and on a phone only with a [companion app](#no-companion-app-on-the-phone)); an API without
  one reports `API_UNAVAILABLE`. Firebase works
  against the real Local Emulator Suite (`--firebase-emulator`) plus local FCM, Remote Config,
  Analytics and Crashlytics support ([above](#firebase)).
- **GPU content.** No video producer for a `TextureView` (the cameras draw theirs: `camera` above).
  Java's OpenGL ES draws on the host's own: a `GLSurfaceView` or game engine (libGDX) gets, through
  `EGL10`, a display, the config it asks for, a context and a window surface; an OpenGL ES 2 or 3
  context is a real one on the host's EGL (Mesa's, headless, on Linux: llvmpipe draws where there
  is no GPU; the host needs `libEGL.so.1` and Mesa's EGL, `libegl1 libegl-mesa0 libgles2` on
  Ubuntu; on an Apple silicon Mac, ANGLE over Metal, which the distribution carries in
  `lib-angle/`; `--jvm-opt -Dorg.lwjgl.egl.libname=<libEGL>` names another), each surface a pbuffer at its size, and `GLES20` and `GLES30` calls go to it through
  LWJGL. Each `eglSwapBuffers`, paced at 60 frames a second, reads the frame back into the window:
  the `SurfaceView`'s surface, under the window through its hole, or a `TextureView`'s.
  `samples/gl` draws its triangle this way, and so does Shattered Pixel Dungeon (libGDX 1.14.1,
  from F-Droid), title screen to the first floor, its `libgdx` and `libgdx-freetype` served as
  libGDX's own desktop builds ([host builds](design/SIMULATOR_NATIVE_LIBRARIES.md#how-launch-serves-host-builds)).
  The log says which at the first EGL use
  (`android-simulator: OpenGL ES on the host: llvmpipe …`). Where the host has no EGL (a Linux
  host without Mesa's) or with `ANDROID_SIMULATOR_GL=off`, and for an OpenGL ES 1
  context, the calls answer as a small GPU would (a version string, limits, names, compiled
  shaders and linked programs) and draw nothing: the game's loop, input, audio and lifecycle still
  work on a black screen. `EGL14` from Java still
  hands out tokens with no context behind them. An APK's own native OpenGL ES, on the
  [bionic route](design/SIMULATOR_BIONIC.md) (Linux x86_64), draws on the same host EGL: an
  `ANativeWindow` made from a `SurfaceView`'s surface takes an EGL window surface, a pbuffer whose
  frames each `eglSwapBuffers` shows in the view as Java's are, so a game engine's render thread
  (Unity's player, `samples/native-gl`) shows what it draws; with no host EGL its `libEGL` finds no
  display. How the pieces share one host EGL and one way to the screen:
  [`SIMULATOR_OPENGL.md`](design/SIMULATOR_OPENGL.md). GL
  from native code the simulator serves a host build of can render too: Rive's Compose
  API draws with the host's EGL and OpenGL ES (Mesa), and `SimulatorShadowEGL14` presents each frame
  into the `TextureView`. A `TextureView` does get a
  texture: its first draw makes it and calls `onSurfaceTextureAvailable`, as on a device, and a
  `Surface` made from it draws with `lockCanvas` (or `lockHardwareCanvas`); each frame posted is
  drawn as the view's content, under its `setTransform`, and calls `onSurfaceTextureUpdated`. That
  is how Rive's `RiveAnimationView` draws in the simulator: `host-natives/rive` serves a host
  `librive-android` whose `RiveAnimationView` takes its Canvas renderer, as on a device without the
  Rive renderer (`samples/rive`). A `SurfaceView` does get a
  surface: its holder runs `surfaceCreated`, `surfaceChanged` and `surfaceDestroyed` as the view is
  attached, laid out, shown and hidden. What the app draws, with `holder.lockCanvas()` or a hardware
  canvas on `holder.getSurface()`, shows under the window through the hole the view punches, or
  over it with `setZOrderOnTop`. A resize replaces the surface rather than resizing it, and a
  software `lockCanvas` straight on `holder.getSurface()` draws nothing.
  `samples/surface-view` shows both ways in. Filament renders into one through its host library,
  `host-natives/filament`: the OpenGL backend on headless EGL, each frame read back onto the
  surface. On Linux that is Mesa's (its software drivers will do; the host needs `libEGL.so.1`,
  `libGLESv2.so.2` and `libGL.so.1`); on macOS, ANGLE over Metal, which the library brings.
- **Bindings across processes.** An app's binding to its own service connects; one to another
  package's (Play services) does not.
- **Process and task model.** One task. Each other process an app declares runs in a JVM of its
  own ([above](#an-apps-other-processes)), its activities included, but the default process is
  never killed (so `am kill`, `am force-stop` and `pm clear` are partial: see
  [adb equivalents](#adb-equivalents)). An activity of another process started from one in the
  default process returns to it on Back; one started the other way is in a task of its own. A `NEW_TASK` start of the running root activity with
  its launcher intent brings the task forward, as on a device, so `launch` (or another app's
  "open the app") does not stack a second instance; without `--launcher`, `HOME` does nothing,
  and there are no recents or task switching either way.
- **Content providers** start before `Application.onCreate()` as on a device; `--no-providers`
  skips them.
- **Runtime permissions** have no dialog on screen: the agent answers in its place ([above](#runtime-permissions)).
  As under a device's dialog, the requesting activity is paused while its request waits and
  resumed after its result. Groups are approximated (a
  dialog per permission, not per group), and Android 16's health permissions that replace
  `BODY_SENSORS` are plain runtime permissions.
- **Prompts and credentials.** The biometric and device-credential prompts, voice input and
  Credential Manager are answered, not drawn ([above](#prompts-sign-in-and-the-keystore)); a
  `CryptoObject` passed to a prompt comes back with the success unchecked against its key, Credential Manager below API 34 (Play
  services' path) is not simulated, except Restore Credentials, and `prepareGetCredential` is not answered. The keystore's
  keys are software keys, kept in memory only.
- **Backup.** Auto backup's rules are applied to the files ([above](#backup-restore-and-restore-credentials)),
  but a key/value `BackupAgent`'s `onBackup` / `onRestore` are not run, `bmgr` is not mapped, and a
  backup is taken when asked, not on the device's daily schedule. Whether Block Store keeps an entry
  stored without `setShouldBackupToCloud` across an uninstall is not modelled: a `reinstall` keeps only
  the cloud's. Block Store's E2EE (`blockstore` `e2ee`) does not follow the screen lock, as a device's
  does; Restore Credentials and the backup rules do.
- **Background work.** Alarms, jobs, downloads, Doze (`idle`) and App Standby buckets (`standby`)
  run ([above](#alarms-jobs-and-downloads)), but a job's battery-not-low, storage-not-low and
  content-URI triggers are not checked, and a `jobFinished(params, true)` retry waits its initial
  backoff each time, not a growing one; a download has no notification, and is neither paused nor
  retried. A foreground service's type is not checked against its manifest declaration or
  permissions.
- **Several apps.** Each `--install`ed app is a manifest to the others and a target of App
  Functions calls ([above](#several-apps-on-one-device)), and its activities start in its own
  simulator, which comes on screen ([switching](#switching-between-them)); broadcasts, content
  providers, with their URI grants and change notifications, `/sdcard` and its services are
  shared and its activities' results come back; the clipboard and settings are the device's.
- **App integrations.** App Actions are invoked by capability, not by a spoken query, and slices,
  `<fulfillment>`-only legacy actions.xml and web inventories are not read. AppSearch has no
  ranking expressions, joins, projections, snippets, suggestions, blobs, visibility or global
  search. App Functions' enabled state and caller permission (`EXECUTE_APP_FUNCTIONS`) are not
  checked.
- **System UI.** The radio dialogs and settings panels, the documents, photo and camera pickers,
  the share sheet, browser and dialer are answered ([above](#network-wi-fi-and-bluetooth),
  [above](#pickers-sharing-and-other-apps)); there is no media store of picked photos (the photo
  picker serves documents), no video capture, and a chooser does not pick one of the app's own
  targets itself. Any other intent only the system handles (the live-wallpaper picker Muzei
  opens, other settings screens) reaches no activity and is reported as an `error` event.
- **The device's browser** (`--browser device`) is a host Chromium's page painted into an activity
  of the simulator's, not Chrome or a WebView: the app's own `WebView`s still have no engine. It
  runs in each app's simulator JVM, so with several apps each has a browser of its own, and the
  simulated network (offline, blocked hosts, latency) does not reach it. Pointer input is a mouse:
  a tap is a click and a drag a wheel scroll, with no multi-touch, long press, text selection
  handles or fling; the screencast is JPEG at 85%. Custom Tabs sessions, engagement signals and
  `postMessage` are not served. `hierarchy` lists what a script finds in the DOM, not Chrome's
  accessibility tree (no closed shadow roots, no iframes' contents), and a `kill` closes the browser
  with the app. Chromium must be able to run where the simulator JVM runs and
  sees (untested with `--desktop`'s sandbox).
- **Bluetooth.** On, with nothing in range until the agent puts peripherals there
  ([above](#network-wi-fi-and-bluetooth)). Robolectric's adapter reports LE off in airplane mode
  even when Bluetooth is turned back on. No classic sockets (RFCOMM), audio profiles, LE
  advertising by the app, or GATT server in the app. `CompanionDeviceManager.associate` is
  answered by the [`companion`](#the-control-channel) command's policy, from API 33.
- **Network.** Online, requests go out through the host JVM, its proxy and its trust store; the
  simulated network decides only whether they may, and how fast. A mode is one default network (a
  VPN adds the Wi-Fi beneath it): no Wi-Fi-to-cellular fallback when Wi-Fi drops, no roaming,
  no per-app blocked status under data saver.
- **Split APKs** are merged into one ([above](#split-apks-apks-apkm-xapk)), but a feature module's
  manifest is not, so its activities and services are not declared; an `.aab` needs
  `bundletool build-apks` first; an encrypted `.apkm` and protected APKs are out.
- **Fidelity.** Robolectric's native graphics, not a device's GPU: close, not pixel-identical. The
  window draws one device pixel per screen pixel, hence the `w360dp-h640dp-hdpi` default, and
  resizes to the display after each display command; a tablet or desktop at hdpi may be larger
  than the screen.
- **Device controls.** Secondary displays are separate screens (above); there is no multi-window
  or freeform on one display, and no activity embedding. A `rear` display is a display only:
  Jetpack WindowManager's `WindowAreaController` (rear display mode, dual screen) needs the
  extensions' `WindowAreaComponent`, which `Foldables` does not provide, so it reports them
  unsupported. Activities on a removed display finish rather than move to the default display. A configuration change reaches the top activity; activities below it in the back
  stack keep the old configuration until they are next shown, and are not recreated then. The
  fold is always at the middle of the window. A foldable's hinge angle reaches the app only as its
  posture and display: there is no `Sensor.TYPE_HINGE_ANGLE`. Location reaches the platform `LocationManager`
  and Play services' simulated fused provider (`gmsLocation`). Time zone and wall-clock changes
  (`clock`) reach the app and framework; host JDK TLS/HTTPS certificate validation stays on host
  real time so long jumps do not make real servers look expired.
- **Wear.** The [system UI](#wear-system-ui) hosts androidx `CanvasRenderer` watch faces headless
  (a `GlesRenderer` needs EGL, which Robolectric lacks), Declarative / Watch Face Format faces (via
  `--dwf-runtime` or built-in Remote Compose compilation), Watch Face Push slots, same-APK and
  `--install` cross-APK complication data sources (including complication `tapAction`s), simulated
  clock / health / battery / weather / accelerometer inputs (`WatchState`), and dynamic Material 3
  system colors derived from the active watch face; the interactive on-watch face editor UI itself
  is not drawn (`watchface op:config` sets configurations directly). A tile's `TileUpdateRequester` is not wired to the
  carousel (`tiles op:refresh` requests it again), widgets are drawn as their large container only,
  and the paired phone's launcher entries are not shown (its notifications are). Ambient mode
  reaches the app ([above](#screen-power-and-ambient-mode)), but nothing enforces it: the system
  does not dim, shift for burn-in or cap the frame rate of an ambient app's drawing, ambient
  offload (`setAmbientOffloadEnabled`) and auto-resume are accepted and ignored, and the Wear SDK's
  `AmbientTransitionListener` is not called. Without `--pair` or `--data-layer agent` the Data Layer has no
  paired phone: the `Wearable` clients are available, but no node is ever connected.
- **Home screen.** Only with `--launcher` ([above](#home-screen-and-widgets)), and only the app's
  own widgets and shortcuts: there is one package. No wallpaper picker,
  keyguard or search widgets, or widget drag between cells (`widget add` takes `cellX`/`cellY`).
  A pin request brings the home screen forward rather than showing its sheet over the app, and
  `requestPinShortcut` pins without one. Widgets render with Robolectric's graphics and the
  framework's `RemoteViews`; a widget whose content comes from the network shows its placeholder
  where this sandbox refuses the host.
- **Status bar, shade, navigation bar and lock screen.** Phones only, with `--launcher`. No
  recents screen, notification history, snooze or per-channel settings in the shade, conversation
  or bubble sections, media output switching or a seek bar, or Do Not Disturb; one keyboard layout (US QWERTY, no
  suggestions, emoji, voice or IME switcher); no pattern or password lock, fingerprint
  unlock, lock screen widgets or shortcuts, and an activity started while locked (but not shown
  when locked) is resumed behind the lock screen rather than held; notification sounds and vibration are not
  played. Quick settings tiles are the four above, not the app's `TileService`s. Robolectric posts
  every notification of one task at the same instant, so ties are ordered by `when`, then id.
- **XR.** No Full Space: nothing renders a `Subspace`, `SpatialPanel` or 3D content, and a request
  to enter Full Space is not acted on. An app that calls `Session.create` itself gets no session:
  Jetpack XR's `*-testing` runtime fakes, which the preview renderer adds for XR previews, are not
  on the simulator's classpath (`--jar` can add them).
- **Glimmer.** No touchpad and no input focus (above): focus-driven navigation does not work;
  the display is shown as is, not composited onto a scene as the preview environment backdrops
  do, and there is no projection from a phone app.
- **Stack traces say `Unknown Source`** for app frames (dex2jar keeps line numbers, not the source
  file attribute).
- **SDK level.** One of Robolectric's supported levels (`--sdk`, default 37), fetched as
  `android-all-instrumented` on first use like any Robolectric run.
