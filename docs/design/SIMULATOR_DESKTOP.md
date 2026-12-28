# Phone apps as desktop apps

**Status: phase 1 built, and phase 3's packaging, 2026-11-28.** `android-simulator --desktop
<app.apk>` runs an app in a window of its own, unsandboxed, and `android-simulator desktop install`
gives it a launcher ([Phasing](#phasing), [Phase 1 results](#phase-1-results),
[Phase 3 packaging](#phase-3-packaging)). The
rest is a proposal: what a desktop mode of the simulator is for, what it needs on top of what
exists, and how to run an APK you did not write without giving it your computer.

## Summary

- **The simulator already runs some real phone apps in a desktop window.** Now in Android, Confetti,
  Sunflower and Home Assistant RemoteCompose run from their APKs ([Constraints](../SIMULATOR.md#constraints)).
  What stops them being usable *as desktop apps* is mostly not Android. It is the boundary with
  the host: data that is lost on the next launch, links that go nowhere, pickers a person cannot
  answer, a window that zooms instead of resizing, a clipboard that does not reach the desktop.
- **Every one of those boundaries already exists as an event or command on the control channel.**
  `handoff`, `pick`, `notification` and `clipboard` events go out; `pick`, `resize`, `text` and
  `startActivity` come in. A desktop mode answers them on the host, where an agent answers them
  today.
- **That answering process should be a separate, trusted *shell*, and the simulator JVM should run
  sandboxed and headless beside it.** Robolectric is not a security boundary: an APK's code runs as
  ordinary JVM bytecode and can call `ProcessBuilder`, `java.io.File` and sockets directly. The
  Java `SecurityManager` is gone (JEP 486, JDK 24), so the only boundary is the OS process.
- **Isolation: bubblewrap on Linux and Seatbelt on macOS for the desktop; Podman for servers,
  pools and CI.** This is the split Flatpak and the agent CLIs made (Claude Code uses bwrap and
  Seatbelt, Codex Landlock and Seatbelt): a sandbox wrapper per OS for a GUI process the user
  starts often, and an OCI container where start-up cost and a VM on macOS do not matter. See
  [Isolation](#isolation).

## What it is for

1. **Phone-only apps with no web or desktop client.** Smart-home and IoT setup, small indie
   utilities, an internal company app, a companion app. The common case is "I need this app for
   five minutes and my phone is across the room."
2. **Developers giving their own app a desktop target.** No emulator, no virtualisation, about
   400 MB of JVM and roughly 7 s to a first frame from a warm cache. It works in a VM, on a
   locked-down laptop and in CI. Demos, QA and support repros without a device.
3. **Large-screen layouts.** With real resizing (below), a phone app's window-size classes,
   list-detail panes and navigation rails respond to the window as they would in ChromeOS
   freeform or Samsung DeX.
4. **Agents.** Unchanged: the control channel stays, and a person can use the same window.

### What will not run

The same list as the [Constraints](../SIMULATOR.md#constraints). For store apps, what matters most is:

- **Play services.** Sign in with Google, FCM from a real server, the fused location provider,
  Maps, Play Integrity and SafetyNet are simulated or absent. An app that refuses to start
  without them will not start.
- **App Bundles.** Most store installs are split APKs, which have to be merged into one APK first
  (a `bundletool`-style merge is a separate piece of work).
- **Native code** without a host build in `host-natives/`, **DRM**, **video codecs**, **camera**.
- **Binding to another package's service**, which includes Chrome Custom Tabs. Custom Tabs falls
  back to an ordinary `VIEW` intent when no browser service binds, which the shell can open (below).

A desktop mode should say which of these an APK hits before it is first launched: the converter
already sees every `System.loadLibrary`, every `com.google.android.gms` reference and the
manifest's `<queries>`.

## Architecture

```
android-simulator --desktop app.apk
 ├─ shell (trusted; the CLI JVM)                                  DesktopSession
 │   ├─ window          draws the frames; mouse, keys → input     DesktopWindow, FrameReader
 │   ├─ broker          answers handoff / pick / clipboard        DesktopBroker
 │   ├─ net proxy       the device's only route out (phase 2)
 │   └─ profile         ~/.local/share/android-simulator/apps/<pkg>/data   DesktopProfile
 │
 └─ device (untrusted; sandboxed from phase 2; headless, no DISPLAY)
     simulator JVM  behind the usual SimulatorSupervisor
       ├─ frames           FrameStream: each captured frame into one memory-mapped file
       ├─ control channel  the JSON-lines protocol (stdin/stdout today; a Unix socket later)
       └─ /data, /sdcard   restored from the profile at start, snapshotted back to it
```

The shell is a client of the control channel like an agent: its commands carry `desktop-<n>` ids
and their replies stay with it, so an agent can share the session (`--desktop --control stdio`).

**Frames.** The first plan was the emulator gRPC endpoint `--adb` serves to Android Studio. It
polls `screenshot`, which encodes a PNG in the simulator and decodes it again: 29 ms a frame
(38 ms p90) at 540×960, so under 30 fps before anything else. Instead, Robolectric's simulator
already captures a frame after each draw for its own window, and hands each to a `ScreenRecorder`
plugin when `robolectric.recordVideo` is set. `:simulator-core`'s `FrameStream` is that plugin: it
writes the frame's pixels into a memory-mapped file (`robolectric.videoPath`) under a sequence
lock, and the shell's `FrameReader` copies them straight into a `BufferedImage`'s array. Writing a
frame costs 0.1 to 0.2 ms, and a frame reaches the screen 2 to 3 ms after its capture. It is
draw-driven: an app that is still costs nothing but the reader's poll.

The split costs 2 to 3 ms a frame ([Phase 1 results](#phase-1-results)) and is worth it for three
reasons:

- **The sandbox does not need a display server.** A process with an X11 socket can read every
  keystroke on the desktop, and an app with a Wayland socket can still open windows of its own.
  Without either, the device draws only into the shell's window.
- **Every host action becomes a request the shell can see, show and refuse,** in the way Flatpak's
  portals work: the app asks for a file and the user picks one, and the app never sees the file
  system.
- **It is the same on every isolation backend.** bwrap, Seatbelt and Podman (where macOS and
  Windows run it in a VM that has no GUI) all only need a socket and a shared directory.

Without a sandbox (`--no-sandbox`, for your own debug builds), the shell and device are still two
processes. That keeps one code path.

## What the shell provides

Most important first. Each row names the existing hook it builds on.

| # | Capability | Today | Desktop mode |
|---|---|---|---|
| 1 | **App data that survives a relaunch** | `AppFiles`: Robolectric keeps the data directory in a temporary directory. Only `restart` inside one session keeps it (`snapshotData`). | A profile per package, restored before `Application.onCreate()` through the same restore path, and written back on exit and periodically. Keystore keys are in memory only today, so they need persisting too (encrypted with a key from the host keychain), or every sign-in and `EncryptedSharedPreferences` is lost on the next launch. |
| 2 | **Links out: browser, mail, phone, share** | `Handoffs` sends a `handoff` event, and the caller gets `RESULT_CANCELED`. | The broker opens `http(s)` with the host's browser (`java.awt.Desktop.browse`, `xdg-open`, `open`) and `mailto:` with its mail client. `tel:` and `sms:` are copied or shown. `SEND` of text goes to the host clipboard or share sheet. `SEND` of a stream is saved through a save dialog. Opening a URL is a user-visible action, so the first one from each app asks. |
| 3 | **Links back: OAuth redirects and App Links** | Nothing. | Sign-in flows (AppAuth, a custom `redirect_uri` scheme, an `https` App Link) open the browser and expect to be called back. The shell registers each installed app's custom schemes with the OS (an `x-scheme-handler` `.desktop` entry, `CFBundleURLTypes`, the Windows registry) and becomes the single instance that receives them. It hands them to the running device as a `VIEW` intent (`startActivity`), or launches the app if it is not running. `https` App Links cannot be claimed from a desktop browser, so for those the shell offers a "paste the redirect URL" fallback. **This decides whether apps that need a sign-in work at all.** |
| 4 | **Files** | `SystemPickers`: the policy is `ask` with a control channel and `cancel` without, so a person at the window can never pick a file. | A `host` policy: `OPEN_DOCUMENT` / `GET_CONTENT` / `PICK_IMAGES` show the native open dialog, and the broker copies the file into the device's `/sdcard/Download`. This is what `pick` with host `files` already does, and it never exposes the host path. `CREATE_DOCUMENT` shows a save dialog and mirrors the created document back to the chosen path whenever the app closes it. `OPEN_DOCUMENT_TREE` copies in on grant, and copying back out is an explicit export. Dropping files on the window is a `SEND` / `SEND_MULTIPLE` to the app's share target, or a `DragEvent` when the view under the cursor takes drops. |
| 5 | **Resizing the window** | `WindowZoom` scales the picture, letterboxed. The device stays the same size. | Resizing the window sends `resize`, which is already a configuration change made as a device makes one (smallest width, buckets, `onConfigurationChanged` or recreation). It is sent once the drag ends (about 150 ms with no change), because a resize can recreate the activity. Density comes from the host's scale factor, so a HiDPI screen gets `xhdpi`, not huge `mdpi` pixels. A **Fit** toggle keeps today's phone-shaped zoom for apps that lock their orientation or break when resized; `android:resizeableActivity="false"` and a fixed `screenOrientation` default to it. |
| 6 | **Clipboard** | `DeviceClipboard` syncs only between simulated apps. | Device → host on each `clipboard` event. Host → device only when the window gains focus, which is when Wayland and macOS allow a read and so that background apps cannot watch it. Text and URIs only at first. |
| 7 | **Keyboard, mouse, text** | One US QWERTY layout. Right-click is Back. | Mouse events with `SOURCE_MOUSE`, so hover, wheel scrolling and right-click context menus behave as with a mouse on Android, and Back moves to Esc, the mouse back button and Alt+←. Host-layout keyboards are sent as `text` plus key codes rather than mapped scan codes. Input methods for Chinese, Japanese and Korean compose on the host (`InputMethodRequests` on the shell's canvas) and commit text to the focused field. Ctrl/⌘ + C, V, X, A, Z go to the app as Android's own `META_CTRL_ON` shortcuts. |
| 8 | **Notifications and background work** | `notification` events. Only drawn in the simulated shade, with `--launcher`. | Host notifications (`notify-send` / the `org.freedesktop.portal.Notification` portal, `UNUserNotificationCenter`, Windows toasts). Clicking one fires the notification's `contentIntent` and raises the window. Closing the window can leave the device running in a tray icon while the app holds a foreground service or has pending alarms or jobs, so reminders still fire. |
| 9 | **Sound** | No `AudioTrack` output. | Sound brokered through the shell: PCM over the shared directory, played by `javax.sound`. Giving the sandbox a PulseAudio or PipeWire socket is simpler, but that also gives it the microphone. |
| 10 | **Packaging** | `desktop install` (built: [Phase 3 packaging](#phase-3-packaging)). | `android-simulator desktop install app.apk` converts the APK, reads its label and launcher icon, and writes a launcher entry (`.desktop` + icon, a small `.app` bundle, a Start-menu shortcut). The entry runs `android-simulator desktop run <pkg>` and registers the schemes from row 3. A rebuilt or newer APK goes through `update`, which keeps the data. |

Not in the first version: camera (a host webcam as the `IMAGE_CAPTURE` source), location from the
host, printing, multiple windows for one app (Android's multi-window), and accounts.

## Isolation

### Threat model

The desktop mode exists to run APKs the user did not build. Treat the device process as hostile:

- it can run any JVM code: exec host binaries, read `~`, open sockets, load JNI from a path it
  wrote;
- `dex2jar` and the class converter parse untrusted dex, so **conversion runs sandboxed too**, with
  only the APK readable and the cache entry writable;
- `host-natives` libraries and `ffmpeg` run inside the device process's sandbox, never in the
  shell.

The goal is the same isolation an app gets between apps on a phone. It may read and write its own
profile, use the network (optionally filtered), and reach the host only through the shell's
broker. Everything else is denied or read-only.

What the device needs:

| Path | Access |
|---|---|
| JDK, `lib-simulator/`, `lib-robolectric/`, `android.jar` | read-only |
| Robolectric's `android-all-instrumented` jars (Maven cache) | read-only; the shell fetches them before the first launch |
| conversion cache entry for this APK, `host-natives` cache | read-only |
| `apps/<pkg>/` (data, `/sdcard`, keystore) | read-write |
| `/tmp` | private tmpfs |
| frame / audio / control directory | read-write; the only place shared with the shell |
| `/dev/dri` | optional, for Mesa GL (Rive's Compose API, Filament); llvmpipe works without it |
| network | none, or only the shell's proxy |

### Options

| | **bubblewrap** (`bwrap`) | **Podman** (rootless) | **Seatbelt** (`sandbox-exec`) | firejail | Flatpak |
|---|---|---|---|---|---|
| Platforms | Linux | Linux natively; macOS and Windows through a VM (`podman machine`) | macOS | Linux | Linux |
| Who uses it | Flatpak, Steam's pressure-vessel, GNOME's thumbnailers, Claude Code's Linux sandbox | Dev containers, CI, services | Chrome, Bazel, Claude Code and Codex's macOS sandboxes | Desktop hardening scripts | Desktop apps |
| Start-up | ms | ~0.3–1 s on Linux; a VM boot and file sharing across it on macOS | ms | ms | — |
| Needs | the `bwrap` binary (packaged everywhere) and unprivileged user namespaces | Podman installed, plus an image | nothing (ships with macOS) | a setuid binary | packaging the whole tool as a Flatpak |
| Files | bind mounts, exactly the table above | volumes; also needs an image with the JDK | path rules in an SBPL profile | profiles | portals (file chooser, OpenURI, notifications) for free |
| Network | all or nothing (`--unshare-net`); filter through a Unix-socket proxy | `pasta` / `slirp4netns`, a network that only reaches the proxy | allow / deny, plus a proxy for filtering | basic filters | all or nothing |
| GUI | possible (Wayland socket); not needed with the split | not across a VM: has to be headless | possible | possible | yes |
| Fit | **Desktop, Linux** | **Servers, pools, CI, Windows** | **Desktop, macOS** | No: a setuid root binary with a long CVE history | Possible later as distribution; a second sandbox *inside* Flatpak needs `flatpak-spawn --sandbox` |

**Recommendation.**

- **Linux desktop: bubblewrap.** It is what people actually use for this: Flatpak is built on it,
  and Claude Code chose it for the same reason, a per-launch sandbox with no daemon and no
  image. The profile is the table above: `--ro-bind` the JDK and libraries, `--bind` the profile,
  `--tmpfs /tmp`, `--unshare-all` (including the network, with the proxy socket bound in),
  `--die-with-parent`, `--new-session`, and a seccomp filter that denies `ptrace`, `keyctl`, `bpf`
  and mount calls. Ubuntu 23.10 and later restrict unprivileged user namespaces through AppArmor;
  distribution `bwrap` packages carry a profile that allows it, and a missing profile is something
  the shell can detect and explain.
- **macOS desktop: Seatbelt.** `sandbox-exec` is officially deprecated but has kept working, and
  Chrome and the agent CLIs rely on it. The profile denies by default and allows the same paths.
- **Podman: for the pool, `--adb` servers, CI and Windows.** It is the right tool when the device
  is already headless and far from a person, and an image pins the JDK and Robolectric jars. It is
  the wrong default for a desktop app: Podman has to be installed, and on macOS every launch
  crosses a VM. With `--runtime runsc` (gVisor) it is also the strongest option, for running many
  untrusted APKs on one host. Docker works with the same image.
- **Landlock** (with seccomp, as Codex uses on Linux) restricts a process's own file access with no
  namespaces and no extra binary, but only from kernel 5.13, and network rules only cover TCP
  ports from 6.7. It is a fallback when user namespaces are disabled, not the default.
- **Windows desktop: later.** AppContainer or a restricted token can isolate a JVM, but needs a
  native launcher. Until then, Windows runs the device in Podman or WSL2 with the shell on the
  Windows side.

[`sandbox-runtime`](https://github.com/anthropic-experimental/sandbox-runtime) (`srt`) packages
exactly the bwrap and Seatbelt pair, with a filtering network proxy, and is worth evaluating before
writing profiles by hand. The fallback is a small `Sandbox` interface in the CLI with one
implementation per backend, which `SimulatorSupervisor` calls in place of spawning the JVM
directly.

### Network

Today requests leave through the host JVM, its proxy and its trust store. In the sandbox, the
device has no network of its own. The JVM's `https.proxyHost` / `http.proxyHost` point at a
loopback port that a relay inside the sandbox forwards to a Unix socket owned by the shell, which
is the proxy. The proxy gives:

- an off switch per app, and an optional allowlist of hosts per app, for when the user knows which
  backend the app should talk to;
- a log the shell can show ("this app has talked to: …");
- the simulated network's modes (`offline`, slow `cellular`), applied where the traffic actually
  goes.

`10.0.2.2` → host routing stays opt-in for developers, port by port (`--allow-host-ports`), since
it exposes the host's own services.

### Several apps

Each app gets its own sandbox and profile. `--install`'s shared `/sdcard`, `DeviceBus` broadcasts
and clipboard become things two apps share only when the user runs them as one device on purpose.
By default, two desktop apps are as separate as two apps from different developers on a phone.

## Phasing

1. **Shell and headless device, unsandboxed. Built.** The shell draws `FrameStream`'s frames and
   sends input. Profiles and restore (row 1), links out (2), the host's file dialogs for the
   pickers (4), resize (5) and the clipboard (6), and from row 7 the wheel, right-click as a long
   press, Escape as Back and the Ctrl shortcuts. This alone makes HTTP-only apps that need no
   sign-in usable every day.
2. **Sandbox. Built for Linux.** The bubblewrap backend, the conversion sandbox and the network
   proxy ([Phase 2 results](#phase-2-results)), the pre-launch blockers check, and `10.0.2.2`
   through the proxy. The Seatbelt backend for macOS is written and opt-in
   (`--sandbox seatbelt`), but has not been run on a Mac.
3. **Links back and packaging** (rows 3 and 10): scheme registration, single instance, launcher
   entries. Apps with an OAuth sign-in start working. **Packaging built**
   ([Phase 3 packaging](#phase-3-packaging)); links back and the single instance are not.
4. **Polish:** input methods and shortcuts (7), host notifications and the tray (8), sound (9).
5. **Podman image** for the pool and CI, and Windows.

## Phase 1 results

`samples/desktop` is a phone app with one row for each thing the shell brokers, and
`samples/desktop/usability/` drives it in the window with real desktop input (`java.awt.Robot`
on the same X server): clicks, typing, the wheel, the file dialogs, the clipboard, a resize, a
close and a relaunch. It reads where things are from the control channel's `find`, and times each
input to the moment its pixels change on the screen. On a 4-core cloud container under Xvfb, with
both JVMs, the X server and the measuring all on those cores:

| | Result |
| --- | --- |
| Links | `https://` opened in the host's browser after one confirmation; `mailto:` in its mail client |
| Share | the shared text on the host's clipboard |
| Open file | the host's dialog; the app read the file (`picked.txt (19 bytes)`) |
| Save file | the host's save dialog; the file on the host has what the app wrote |
| Clipboard | the app's Copy reached the host; the host's text pasted with Ctrl+V |
| Shortcuts | Ctrl+A, Backspace, Ctrl+C, Ctrl+V, and Shift+arrows selecting a word to copy, in a Compose text field |
| Wheel | the list scrolled by 14 rows in 5 turns of the wheel |
| Resize | the app saw `1000x640dp (expanded)` and switched to its two-pane layout 280 to 340 ms after the window changed |
| Data | `Launches: 2` after a close and a relaunch; a save takes about 20 ms |
| Frames | 72 to 75 fps while the sample's spinner turns; capture to screen 2.3 ms median, 3.2 ms p90 |
| Click → screen | 24 to 26 ms median, 31 to 41 ms p90 |
| Key → screen | 43 to 46 ms median, 60 to 83 ms p90; 35 to 44 ms median when typing a key every 40 ms |
| Wheel → screen | 39 to 41 ms median, 60 to 70 ms p90 |
| Cost, animating | shell 10% of a core and 155 MB; simulator 74% of a core and 705 MB |

![The sample at the window's first size, 412×732 dp: compact, one column](evidence/simulator-desktop/window-phone.png)
![The same window at 1000×640 dp: expanded, the list beside the actions](evidence/simulator-desktop/window-wide.png)

![A link the app opens asks once a session](evidence/simulator-desktop/link-confirm.png)
![CreateDocument shows the host's save dialog with the app's suggested name](evidence/simulator-desktop/save-dialog.png)

What the test found, and what changed for it:

- **Typing queued behind the agent's settle.** An agent's `text`, `key` and `tap` reply only after
  the screen has settled (250 ms), and the simulator runs nothing else meanwhile, so each typed key
  waited for the one before. The shell sends `settleMs: 0`: it watches the screen, not the reply.
- **A command waited for the next frame.** Robolectric's loop sleeps until the main looper's next
  message or frame, and a command arriving on stdin posted none. It posts one now, which took the
  control channel's round trip from 12 to 7 ms and clicks from 41 to 26 ms (agents gain too).
- **Ctrl shortcuts typed letters.** Robolectric's key map gives Ctrl+A an `a`, so Compose typed it
  instead of selecting all. `SimulatorShadowKeyCharacterMap` gives no character to a chord, as a
  device's `Generic.kcm` does. The `key` command takes `meta` (`ctrl`, `shift`, `alt`, `meta`).
- **Frames held native memory.** Each captured frame is a bitmap whose native pixels go only when
  the GC runs, which a device triggers on native allocation pressure and Robolectric does not. At
  70 fps the simulator held 1.9 to 2.7 GB between its five-second periodic collections; a
  collection every second (`--desktop`'s JVM option) holds it to about 700 MB, with no extra CPU.
  A plain `--headless` run animating at the same rate holds 1.6 GB the same way.
- **Shift was dropped** from keys that type nothing, so Shift+arrows moved the caret and Shift+Tab
  went forward ([review](https://github.com/yschimke/android-simulator/pull/41#discussion_r4728105315)).
  The shell sends it in `meta`. Keys fired faster than a frame (a `Robot` with no gap between
  them) still outrun a text field whose state is a `String`: the sample lost one Shift+Left of
  four. A keyboard's auto-repeat, about 30 a second, does not.
- **Robolectric opens a window whenever `DISPLAY` is set,** whatever `java.awt.headless` says. The
  shell takes `DISPLAY` and `WAYLAND_DISPLAY` out of the simulator's environment, as a sandbox
  will.

Where the remaining latency goes: a key is about three frames of Robolectric's 15 ms frame clock
(the event, the text field's recomposition, the draw and capture), and a click about two. The
transport is 2 to 3 ms of it, the control channel 7 ms.

### On apksim

The same check with `ANDROID_SIMULATOR_BACKEND=aglose` (2026-12-28, a 4-core x86-64 cloud container under Xvfb, in the
bubblewrap sandbox) passes every row. The shell is the same class, `DesktopSession`; `AgloseDesktop` starts
`aglose-bridge` in the sandbox where the simulator's JVM would be, and the
[`host` plugin](../../simulator/apksim-plugins/host/README.md) says what the app asks of the desktop.

| | Result on apksim |
| --- | --- |
| Launch to ready | 4.3 to 6.0 s the first time, 3.3 to 3.5 s after, with the build already downloaded |
| Frames | 114 to 120 fps while the spinner turns |
| Click → screen | 42 to 57 ms median |
| Key → screen | 35 to 40 ms median |
| Wheel → screen | 31 to 38 ms median |
| Resize | the app saw `1000x639dp (expanded)` 261 ms after the window changed |
| Data | `Launches: 2` after a relaunch, and after a first launch in the simulator |
| Probe the host | the canary in `~`, the raw socket and the host's loopback blocked; HTTP through the proxy |

Not in phase 1, or not yet checked:

- the **Fit** toggle for apps that lock their orientation; a fixed `screenOrientation` still
  resizes;
- a folder grant (`OPEN_DOCUMENT_TREE`) stays inside the device: nothing is copied in or out;
- a shared file is offered to save, one dialog per file; pasting images or files;
- hover, input methods for Chinese, Japanese and Korean, and non-US keyboard layouts beyond what
  `keyTyped` gives;
- HiDPI screens, macOS and Windows: the scale-to-density rule is in, but only 1× under Xvfb on
  Linux was run;
- a CI job: the usability check needs a display and JDK 21, which the `ci.yml` build does not set
  up.

## Phase 2 results

`--desktop` runs the simulator JVM and the APK converter in bubblewrap by default (`--sandbox auto`),
with the mount table [above](#threat-model): the system's software read-only; the JDK, the jars, the
APK and Robolectric's `android-all` jars read-only at their own paths (the sandbox reads every path
the command line names); the profile and a directory shared with the shell writable; a private
`/tmp`; and nothing else of the home directory. The shared directory holds the frames, the
simulator's `java.io.tmpdir` (so its data directory and `/sdcard` are where the shell can copy a saved
document out), the files picked in the host's dialogs (copied in, since the app cannot read them where
they are), the proxy's socket and a restart's snapshot. The converter writes only its cache entry and
has no network.

The app's network is the shell's proxy: an HTTP proxy (`CONNECT` and plain HTTP) on a Unix socket in
the shared directory, which `:simulator-host`'s `ProxyRelay` serves inside the sandbox on a loopback
port and makes the JVM's `http(s).proxyHost`. It goes out through the host's own proxy when the
shell's JVM has one, can be limited to `--allow-host` hosts, and records each host. With
`--host-approval ask` or `agent`, a host off that list waits for the person's (a dialog) or the
agent's (a `hostRequest` event and the `hosts` command) answer, which lasts the session
([SIMULATOR.md](../SIMULATOR.md#as-a-desktop-app)).

`samples/desktop`'s "Probe the host" row tries what a hostile app would. On this container:

| | `--no-sandbox` | `--sandbox bwrap` | `--allow-host maven.org` | `--sandbox-network none` |
| --- | --- | --- | --- | --- |
| read a canary in `~` | ok | blocked | blocked | blocked |
| write into `~` (seen on the host) | yes | no | no | no |
| HTTPS through the client | 200 | 200, through the proxy | 200; Compose's font fetches refused | refused |
| a raw socket past the proxy | ok | blocked | blocked | blocked |
| run `/bin/sh` | ok, as the user | ok, inside the sandbox | inside | inside |

The usability check passes in the sandbox as before (the picked file and the saved document go
through the shared directory), with the same latency. The converter converted the sample in 22.8 s in
the sandbox, as outside. Bubblewrap also ran as an unprivileged user here, and where it cannot run
`--sandbox auto` says why and goes on unsandboxed.

A launch to `ready` first took 7.5 to 8.1 s in the sandbox against 5.6 to 6.9 s outside. The
startup timings put nearly all of the difference in `applicationMs`. Robolectric copies its native
runtime's assets (about 160 MB of fonts, ICU and hyphenation data) into `java.io.tmpdir` whenever
they are missing there, and the sandbox's is new each time. The shell now warms them once,
unsandboxed: it boots the system image with no app (about 6 s), into a cache keyed by the
simulator's jars and SDK. Each sandboxed launch then binds that copy in read-only, so an app cannot
plant something the next one parses. Launch to `ready` is now 6.2 to 6.3 s sandboxed against 5.3
to 5.6 s outside. The half second left is in `firstActivityMs` and is not broken down.

Unsandboxed runs still leave a full copy of the assets in `/tmp/robolectric-nativeruntime-assets`
for each simulator build's jar timestamp. This container had gathered about 3 GB of them. That
predates the sandbox and is not fixed here.

`10.0.2.2` and loopback, probed with a server on the host's `127.0.0.1:8765`:

| | `--no-sandbox` | `--sandbox bwrap` | `--allow-host-ports 8765` |
| --- | --- | --- | --- |
| `http://10.0.2.2:8765/` | 200 | 403 from the proxy | 200, through the proxy |
| `http://127.0.0.1:8765/` | 200 | refused (the sandbox's own loopback) | refused |

Before this, the in-sandbox relay sent every request to the proxy, `localhost` included (an empty
`http.nonProxyHosts`), and the proxy forwarded it to the host's loopback. A sandboxed app could
reach anything listening on the host's `127.0.0.1`. The proxy now refuses the loopback under every
name, including a name that resolves to it, and the relay keeps loopback inside the sandbox.

Seatbelt (`--sandbox seatbelt`) is written from the same policy, a deny-by-default profile, and
its tests check the profile's text. It has not run on a Mac, so `auto` does not choose it. Seatbelt
filters rather than remaps, and it has no network namespace. So the asset cache is a symbolic link
the sandbox makes before the command starts, and the proxy relay's port is fixed before launch so
the profile can allow that one loopback port. The program can stat the directories above its paths,
which resolving a path needs; it cannot list them.

`--blockers` was tried on the sample with a fake `libsqlcipher.so` and `libsentry.so` added: the
first is `unavailable` and the second `degrades`. A first version cut the host's library names at
the first dot, so it reported `libandroidx.graphics.path.so` as missing although it was there.

Found on the way:

- **A read-only bind inside a writable one hid it.** `java.io.tmpdir` names a directory inside the
  shared one, so it was on the read list too, and its read-only bind (deeper, so later) made the
  simulator's temporary files unwritable. A path inside a writable directory now stays writable.
- **A TLS handshake through the relay stalled.** `Channels.newInputStream` and `newOutputStream` on
  one Unix-domain channel both hold its blocking lock while they block, so a thread waiting to read
  the server's reply kept the other from sending the client's: plain requests worked and every
  HTTPS request timed out. Both ends now read and write the channel directly.
- **Robolectric looks for `android-all` in the Maven local repository** when no provisioned
  directory is named, a path no command line names: the sandbox lends it `~/.m2/repository/org/robolectric`,
  read-only.

## Phase 3 packaging

`android-simulator desktop install app.apk` (and `uninstall`, `list`, `run`) follows the two desktop
apps of the same author, [cadence](https://github.com/yschimke/cadence) and Terrazzo
([homeassistant-remotecompose](https://github.com/yschimke/homeassistant-remotecompose)), where they
apply to a per-user launcher rather than a jpackage installer
([docs](../SIMULATOR.md#installing-an-app)):

| | cadence / Terrazzo (jpackage) | `desktop install` |
|---|---|---|
| Linux entry | `.desktop` with `StartupWMClass` (the AUR package's) | `~/.local/share/applications/android-simulator-<pkg>.desktop`, `StartupWMClass=android-simulator-<pkg>` |
| WM_CLASS | `XToolkit.awtAppClassName` by reflection, `--add-opens=java.desktop/sun.awt.X11` on Linux | the same, per app, in `--desktop`; the start script adds the option on Linux only |
| Icons | generated per OS by a script: PNG, `.icns`, `.ico` | drawn from the APK's adaptive icon or bitmaps: hicolor PNGs, `.icns`, `.ico` |
| macOS | `bundleID` `ee.schimke.<app>`, version major +1 for jpackage | `~/Applications/<Label>.app`, `ee.schimke.androidsimulator.<pkg>`, `CFBundleVersion` = `versionCode` (no jpackage, so no offset) |
| Windows | MSI with menu entry and shortcut | Start menu `.lnk` through PowerShell (not yet run on Windows) |
| Removal | the OS package manager | `desktop uninstall`, which removes what `install.json` lists and keeps the data unless `--purge` |

Run on Linux under Xvfb with `samples/desktop` (which now has an adaptive icon): the install took
25 s, nearly all of it the conversion; the entry validated; the `Exec` line launched the app; and
`xprop` showed `WM_CLASS = "android-simulator-ee.schimke.composeai.samples.desktop"` with the
icon in `WM_HINTS`. macOS and Windows are covered by tests of what is written, not by a run.

![samples/desktop's launcher icon, drawn from its adaptive icon's vector foreground](evidence/simulator-desktop/launcher-icon.png)

The CLI itself is published as cadence publishes its app:

| | cadence | android-simulator |
|---|---|---|
| Installers | `compose.desktop` `nativeDistributions` (jpackage): deb, msi, dmg | `:simulator-cli:packageInstaller` (jpackage): deb, msi, dmg |
| Runtime | jlinked for the app | jlinked with every module and `bin/`, so the simulator JVM runs on the bundled Java 21 and needs no JDK beside it |
| Versions | macOS major + 1 | the same |
| Linux `PATH` | the AUR package's `/usr/bin` link | the `.deb`'s postinst links `/usr/bin/android-simulator` (`packaging/jpackage/linux`) |
| CI | `desktop-package.yml`: ubuntu, windows, macos intel and arm | the same, staged as `android-simulator-<ver>-<platform>.<ext>` with `SHA256SUMS-<platform>` and attached to the draft release before it is published |
| Arch | `-bin` PKGBUILD from the `.deb`, a pacman repo on the `pacman-repo` prerelease, the AUR when enabled | the same, from the release tarball on the system's Java (`java-runtime>=21`) |

Unsigned, not notarised, no auto-update, as cadence. The `.deb` was installed and run here: the
packaged CLI installed `samples/desktop` with no JDK configured, and the app ran in its window on the
bundled runtime. The msi and dmg are built only by CI, and the PKGBUILD's `package()` was run against
a local tarball but not through makepkg.

## A watch face on the desk

**Built 2026-11-28.** `android-simulator open <face.apk>` runs a watch face as a desk clock: the
face alone in a round window, no launcher, tiles or system UI, going to ambient when nobody looks
at it, as a watch does ([docs](../SIMULATOR.md#a-watch-face-on-the-desk)). It is the `--desktop`
shell with a different window: the same headless simulator, `FrameStream`'s memory-mapped frames,
control channel, profile and sandbox.

![The desk clock: clipped round (--window-shape clip) on X11; in ambient and with the right-click menu, translucent on an X server with no compositor (so black corners); a still for a widget (transparent corners); the screensaver](evidence/simulator-desktop/desk-clock.png)

**`open`, one entry point.** It reads the APK ([`DeskClock.read`](../../simulator/cli/src/main/kotlin/ee/schimke/composeai/cli/simulator/desktop/DeskClock.kt)):
a Watch Face Format APK (`ApkFormFactor`'s `isWffWatchFace`), or a `WallpaperService` with the
`com.google.android.wearable.watchface.category.WATCH_FACE` category (an androidx or legacy face),
opens as a desk clock; anything else runs as `--desktop`. A service face is set as the watch face
of its own APK (`--watchface <service>`), a WFF APK is the launch as before. `open --register`
makes it an "Open with" choice for `.apk` ([`FileAssociations`](../../simulator/cli/src/main/kotlin/ee/schimke/composeai/cli/simulator/desktop/FileAssociations.kt)),
written as `desktop install` writes launchers, beside them: a `NoDisplay` `.desktop` entry with
`MimeType=application/vnd.android.package-archive` on Linux, an `Android Simulator.app` whose
`CFBundleDocumentTypes` takes `com.android.package-archive` at rank `Alternate` on macOS, and an
`AndroidSimulator.apk` ProgID in `.apk\OpenWithProgids` on Windows. `desktop install` of a face
writes a launcher that runs `open`.

**Ambient, and what it costs.** Robolectric's simulator loop re-posts a Choreographer frame
callback every frame, so it turned 60 times a second whether or not anything drew, and each turn
polls the session. Measured on the sample face (`samples/watchface`, which draws a frame a
second) after the JIT settled, as % of one core:

| | Simulator awake | Simulator ambient | Shell ambient |
|---|---|---|---|
| Headless simulator, before | 8.4 | 5.6 | |
| Desktop shell, before (`--desktop`'s GC option) | 33.6 | 19.5 | 0.8 |
| Desk clock | 8 to 15 | **1.3 to 1.6** | 0.7 to 1.1 |
| `--still`, a still a minute (each wakes the face) | | 3.2 | 0.5 |

Two changes made the difference. `--desktop` asks the JVM for a periodic G1 collection every
second (`-XX:G1PeriodicGCInterval=1000`) to free a 70 fps app's frame bitmaps; on an idle face that
concurrent cycle (about 140 ms) was 14% of a core, so the desk clock asks for one every 30 s. And
`composeai.simulator.dozeFrameMs` (`DozeFrames`, in `:simulator-core`) sets Choreographer's frame
interval to a second while the screen dozes or is off, two seconds after it does (the ambient frame
of an androidx face is drawn off the main thread and posted; at a frame a second it took three
seconds to show) and back on wake. Commands still run at once: the control reader posts to the
main looper, which wakes the loop. The shell polls for frames every 250 ms in ambient. The theme
extraction from the face (`--theme-from-watchface`) ran on every frame and has no app to theme
here, so it is off.

**Input.** A click that does not move is `watchface op:tap` at the device point, which fires the
complication's `tapAction` (the slot hit test is the host's); a drag moves the window instead;
the wheel scales the window, not the watch (a face is made once for its display: the display is
sized so the first window size is one device pixel per screen pixel, and later sizes scale the
frames). A first click in ambient only wakes. The simulator does not read a face's
`DefaultComplicationDataSourcePolicy`, so the desk clock binds the APK's own
`ComplicationDataSourceService`s to the face's slots once the face is set (`--complication` names
others).

**The desktop's data.** A desk clock is a watch paired with the desktop: the shell gives it the
host's time zone and clock format, battery and weather (`DeskClockComplications`, `HostData`,
`OpenMeteo`) through the commands a phone's data reaches the simulator by (`clock`, `battery`,
`weather`), and offers them as complications (inline complications, re-sent when the data
changes). Each slot's choice, the face's own sources, the desktop's data, another APK's source or
none, is made in the right-click menu and kept in the face's profile. The weather is Open-Meteo's,
chosen because it needs no key or account: a desk clock should work as soon as it is opened. Its
place defaults to the host time zone's city, so no location service or IP lookup is asked; its
free tier is limited per IP address, and a refusal keeps the last forecast and retries in 15
minutes. Not done: the host's calendar (next event), and steps or heart rate, which a desktop does
not have.

**Style.** The face editor's part of a watch: the face's user style settings (androidx) or
configurations and flavors (Watch Face Format), from `watchface op:status`, set with `op:config`
and kept per face (`DeskClockStyle`), in the right-click menu as submenus, colour swatches and
checks. Building it found that the androidx host read no face's style schema at all: the
schema comes back as a Parcelable (no presence flag before it), its settings and options as
Parcelable list elements (their class name, then `ParcelImpl`), and the parser's field loop read
past an object's last field into the next element, which Robolectric's typed `Parcel` refuses
where a device's would read garbage and stop. `WatchFaceClient` now reads all three, so
`watchface op:status`'s `configurations` lists an androidx face's settings everywhere, not just
in the desk clock.

**A real WFF face: CASINO G-SHARK.** Opening a published Watch Face Format face (CASINO G-SHARK
200M, `net.bonstio.watchface.gshark`, built from its source) found three things. Its debug APK
carries a `classes.dex` with `hasCode="false"`, which detection now honours. Google's runtime is
needed, and taken from an emulator on adb as needed; Wear OS 5's runtime crashes as its renderer
starts (for any face), Wear OS 6.1's runs, once the simulator's Wear SDK has the watch face half
of `AmbientManager` it calls (`AmbientComponentState.WatchFaceStateRegistry`,
`AmbientOptions.makeWatchFaceOptions`, `Controller.isSystemInAmbient`). And its slots' default
providers are phone and watch apps (Fitbit, Pixel Weather): the desktop's data now stands in for
the weather and solar ones, by what the face asked for, instead of filling slots by position.
Ambient on it costs 1.7% of a core.

![CASINO G-SHARK as a desk clock: the desktop's sunrise and weather in its bays](evidence/simulator-desktop/desk-clock-gshark.png)

**Idle.** No pointer over the face for 15 s (`--ambient-after`), the window minimized or hidden, or
the screen locked: logind's `LockedHint` on Linux, `LogonUI.exe` running on Windows; macOS has no
public answer without native code, and its locked screen has no pointer over the face anyway.

### Per-platform surfaces

| Surface | What it can do | Here |
|---|---|---|
| Desk clock window | Undecorated, always on top, round: per-pixel translucency (antialiased disc) where Java has it, else `Window.setShape` (hard edge), else square. Java reports translucency on X11 without a compositor and the corners come out black; `--window-shape clip` | Built; run on Linux (Xvfb) |
| Tray / menu bar | `java.awt.SystemTray`: the face drawn small, once a second awake; show/hide and close | `--tray`; not run (Xvfb has no tray). GNOME needs the AppIndicator extension for any tray icon |
| Windows screensaver | A `.scr` is a PE executable run with `/s`, `/p <hwnd>`, `/c`. `open` takes those arguments (`ANDROID_SIMULATOR_SCR=1`, `ANDROID_SIMULATOR_SCR_APK`), and `/s` is the full-screen face. A renamed `.bat` is not a `.scr`: it needs an `.exe` launcher (jpackage's) renamed, which the release tarball does not have. `/p` draws nothing: Java cannot draw into the dialog's window | Arguments built and tested; not run on Windows |
| Full-screen screensaver | `--screensaver`: the face on black, the pointer hidden, closed by a key, click or move; ambient after a minute. Any screensaver host that runs a program full screen (or a user's idle hook) can run it | Built; run |
| xscreensaver | A hack draws into `$XSCREENSAVER_WINDOW` / `-window-id`. Java cannot, so `open` writes a still every second and ImageMagick's `display -window <id>` puts it on that window | Built; run against the root window (`-root`) |
| Widgets | Still frames from `--still <png>` (atomic rename, aligned to the minute; the face woken for each and asleep between): a KDE Plasma or GNOME widget showing an image, Übersicht or a WidgetKit extension reading a file. WidgetKit needs a signed app extension and its own refresh budget; Windows 11's widget board takes only Adaptive Cards from a packaged widget provider | `--still` built and run; no widget package written |
| Live wallpaper | KDE Plasma: a wallpaper plugin can show the still, or host a window; Windows: Lively Wallpaper's "application" wallpaper hosts any window (`--screensaver`); X11: xwinwrap reparents a program's window under the desktop. No public macOS API for a live wallpaper | Documented only |

## Open questions

- **Keystore persistence.** Software keys persisted under a host-keychain key are still readable
  by anyone who can run the simulator as that user. Is that acceptable for apps that use the
  keystore to protect tokens? It is no worse than browser profiles.
- **Merging App Bundles.** It is needed to run store installs at all. Should `desktop install`
  accept an `.apks` / `.xapk` set and merge it?
- **Frame transport.** The memory-mapped file costs 0.1 to 0.2 ms a frame at 412×732 and holds 70
  fps. A 1920×1080 display at 60 fps is about 500 MB/s of copying, a few percent of a core, while
  the simulator's own software drawing of such a frame costs far more. Damage tracking (copying
  only the rectangles that changed) is likely not worth it before the drawing itself is cheaper.
- **Licensing and terms.** Running a third-party APK outside its store is between the user and the
  app's terms. The tool should never fetch APKs itself.
