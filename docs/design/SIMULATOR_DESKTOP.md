# Phone apps as desktop apps

**Status: proposal, 2026-11-28.** Nothing here is built yet. It describes what a desktop mode of
the simulator would be for, what it needs on top of what exists, and how to run an APK you did not
write without giving it your computer.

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
android-simulator desktop app.apk
 ├─ shell (trusted; the CLI JVM)
 │   ├─ window          draws streamed frames; mouse, keys, IME → input
 │   ├─ broker          answers handoff / pick / clipboard / notification / open-url
 │   ├─ net proxy       the device's only route out (optional allowlist)
 │   └─ profile         ~/.local/share/android-simulator/apps/<pkg>/   (data, settings, grants)
 │
 └─ device (untrusted; sandboxed, headless)
     simulator JVM  --headless --control <socket>
       ├─ frames + input   the emulator gRPC endpoint (EmulatorGrpc), mmap transport
       ├─ control channel  the JSON-lines protocol, over a Unix socket
       └─ /data, /sdcard   the profile directory, bind-mounted read-write
```

This reuses what `--adb` mode already proves. There, the simulator JVM runs behind the CLI's
supervisor, and Android Studio's Running Devices window draws the display from
`EmulatorController.streamScreenshot` and sends touches, mouse, wheel and keys back. The shell
would be a second client of the same endpoint, with the `mmap` image transport over a shared
directory, so frames are not copied through a socket.

The split costs one frame of latency and is worth it for three reasons:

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
| 10 | **Packaging** | One CLI command. | `android-simulator desktop install app.apk` converts the APK, reads its label and launcher icon, and writes a launcher entry (`.desktop` + icon, a small `.app` bundle, a Start-menu shortcut). The entry runs `android-simulator desktop run <pkg>` and registers the schemes from row 3. A rebuilt or newer APK goes through `update`, which keeps the data. |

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

`10.0.2.2` → host routing stays opt-in for developers (`--host-network`), since it exposes the
host's own services.

### Several apps

Each app gets its own sandbox and profile. `--install`'s shared `/sdcard`, `DeviceBus` broadcasts
and clipboard become things two apps share only when the user runs them as one device on purpose.
By default, two desktop apps are as separate as two apps from different developers on a phone.

## Phasing

1. **Shell and headless device, unsandboxed.** The shell draws `streamScreenshot` frames and sends
   input. Profiles and restore (row 1), links out (2), the `host` picker policy (4), resize (5) and
   the clipboard (6). This alone makes HTTP-only apps that need no sign-in usable every day.
2. **Sandbox.** The bwrap and Seatbelt backends, the conversion sandbox, the network proxy, and a
   pre-launch check that lists the APK's blockers (Play services, native libraries).
3. **Links back and packaging** (rows 3 and 10): scheme registration, single instance, launcher
   entries. Apps with an OAuth sign-in start working.
4. **Polish:** input methods and shortcuts (7), host notifications and the tray (8), sound (9).
5. **Podman image** for the pool and CI, and Windows.

## Open questions

- **Keystore persistence.** Software keys persisted under a host-keychain key are still readable
  by anyone who can run the simulator as that user. Is that acceptable for apps that use the
  keystore to protect tokens? It is no worse than browser profiles.
- **Merging App Bundles.** It is needed to run store installs at all. Should `desktop install`
  accept an `.apks` / `.xapk` set and merge it?
- **Frame transport.** `mmap` over the shared directory is fine at 60 Hz for a phone-sized display.
  A 1920×1080 desktop display at 60 Hz is about 500 MB/s of RGBA. Is damage tracking (sending only
  the rectangles that changed) needed, or is the device's own redraw rate low enough?
- **Licensing and terms.** Running a third-party APK outside its store is between the user and the
  app's terms. The tool should never fetch APKs itself.
