# Running registered APKs in the simulator: sessions, cost, and embedding

To run the service yourself, start with [SELF_HOSTING.md](SELF_HOSTING.md). A service with no GitHub
App signs people in with one shared token (`SIM_SIGN_IN_TOKEN`, `SimTokenAuth`).

## Decision

The service runs operator-registered Android apps in this Robolectric simulator and
streams them to a browser as interactive sessions: a **phone**, a **watch**, or **both paired** over
the simulated Wearable Data Layer. A person drives a session on this server's page
(`/simulator/<app>`, linked from `/`, which lists the apps the visitor may run and offers sign-in),
an agent drives it over REST, and a third-party site can **embed** it in an iframe and script it
with `postMessage`.

It is **its own service**, `simulator-service` (`:simulator-service`, `simulator/service/` in this
repository, released with the simulator), not part of the preview server: a registered app's code
runs on the host that serves it, and the preview server holds the watch-face signing key, the OAuth
and cookie secrets and every admin token. The service shares no process, volume, code or secret
with it. It depends only on `:simulator-launch`, Ktor and its own GitHub sign-in (`SimGithubAuth`:
its own GitHub App; it admits `SIM_GITHUB_ALLOWED_USERS`, active members of `SIM_GITHUB_ALLOWED_ORGS`,
and, with `SIM_GITHUB_ACCESS=repository`, accounts with access to `SIM_GITHUB_REPOSITORY` (write on a public repository, any grant on
a private one), and refuses to start with none of them, which would admit every GitHub account; an
account it does not admit gets no session; a `__Host-` session cookie signed with its own secret, good for a week and across restarts; `checkSimulatorServiceBoundary` keeps the CLI and the preview server's modules
off its classpath), and runs every child JVM in `simulator-launch`'s
`AppSimulatorSandbox`; it refuses to start where the jail cannot run (`SIM_SANDBOX=none` with
`SIM_ALLOW_UNSANDBOXED=1` is the only way round it). Its settings are `SIM_*`
(`SimulatorServiceConfig`); where it is deployed is [design/SIMULATOR_BUILD_PUBLISHING.md](design/SIMULATOR_BUILD_PUBLISHING.md#where-it-runs-one-box-a-guest-vm-on-it).

It runs as **two processes**, so that what runs app code holds no secret:

- **`sim-web`** (`simulator-service`, with `SIM_RUNNER_SOCKET` set): the pages, the REST API and
  sockets, the session pool, sign-in and the admin token. It never starts a simulator, a converter
  or a jail, and never reads an APK beyond sending its bytes and checking its signature. It holds the
  app data people [keep between sessions](#app-data-kept-between-sessions).
- **`sim-run`** (`simulator-service runner`): the launcher and its jail, the converted-APK cache,
  and a store of the APKs `sim-web` sent it, each kept only once its SHA-256 matches the hash it
  was sent as. It refuses to start if given `SIM_ADMIN_TOKEN` or a GitHub secret. It runs as
  another user, never sees the app data `sim-web` keeps beyond what one session starts from, and
  answers on one Unix socket readable only by its user and group
  (`RemoteSimulatorRuntime` ↔ `SimulatorRunner`, length-prefixed JSON frames capped at 16 MB).
  Every session belongs to the connection that started it and ends with it.

A jail escape, or a hostile app that takes `sim-run` down, lands in a process with none of the
secrets, which restarts; `sim-web` sees its sessions end. Without `SIM_RUNNER_SOCKET`, one process
does both, for development.

Implementation, in `simulator/service/`: `SimulatorApps.kt` (registry), `SimulatorReleases.kt`
(apps kept on a repository's releases), `SimulatorControlPolicy.kt`
(what a client may send), `SimulatorRuntime.kt` (the launcher and its jail), `SimulatorSessions.kt`
(the pool: lifecycle, capacity, idle tiers, embed tokens), `ServeSimulatorRoutes.kt` (HTTP +
socket), `ServeSimulatorPage.kt` (the pages' HTML), `src/main/resources/simulator-web/` (their
script and style: `viewer.js`, `favourites.js`, `filters.js`, `start.js`, `viewer.css`, served by `SimulatorWebAssets.kt`
under their content's hash), `SimulatorServiceMain.kt` (the service).

## How the server reaches the simulator

The server starts simulators itself, through `AppSimulatorLauncher` in
[`yschimke/android-simulator`](https://github.com/yschimke/android-simulator)'s published
`ee.schimke.composeai:simulator-launch` (`LauncherSimulatorRuntime`): one simulator JVM per device
and no CLI JVM between them, which saved about 85 MB a session over running
`android-simulator --control stdio`. The launcher converts and caches each APK by
content (the CLI's cache and stamp), runs the two JVMs of a pair over a Data Layer hub, and answers
each device's commands by id. Its command vocabulary is the simulator's own ([SIMULATOR.md](SIMULATOR.md)
there); none of it is restated here.

It runs from an `android-simulator` distribution: `simulator.home`, else `ANDROID_SIMULATOR_HOME`,
else the image's `/opt/android-simulator`. The image lays that out as links to its own
`lib-simulator/`, `lib-dex2jar/` and `lib-daemon-android/`, so nothing is shipped twice and the
simulator runs on the very jars the watch-face renderer does. Converted APKs are cached under the
state directory, the one path a jailed converter can write.

Every child JVM, the converter's and each simulator's, gets a **clean environment** (`PATH`, `HOME`,
`LANG`, `TZ`, `JAVA_HOME`, `ANDROID_HOME`), through the launcher's `AppSimulatorHost.processBuilder`:
the server's holds operator secrets, and the app can read its own environment.

## Security model

Robolectric is not a sandbox: the app's code runs in an ordinary JVM on this host. Four lines follow:

1. **Only registered APKs run.** A session names an app id, never an APK. `PUT
   /admin/simulator/apps/{app}/apks/{phone|watch}` is the operator token's alone. The registry checks
   the APK (a zip with a binary manifest and dex), refuses a watch app in the phone slot and the
   reverse, and warns when a pair's packages differ (the Data Layer delivers only between the same
   package, on a device and in the simulator).
   An app may instead name a GitHub repository whose releases supply its APKs
   ([below](#apps-from-github-releases)): then whoever can publish a release there chooses the code
   that runs, which is the operator's decision to make per app, with the same token.
2. **Clients send an allowlist, never the raw channel.** The simulator's own control channel writes
   and reads host files (`screenshot path`, `files`, `pick files`, `update apk`, `snapshotData`),
   runs `shell`, and exits on `quit`. `SimulatorControlPolicy` forwards a command only when it names
   it for the caller's tier, with only the arguments named for it, each type- and range-checked; no
   kept argument is a host path. Viewers (a page, an embed) get input and reading what is on screen;
   the operator tier (the admin token, an agent testing the app) adds app and device state:
   permissions, network, `startActivity`, notifications, logcat dumps, the Data Layer, battery,
   location, Bluetooth devices (peripherals with a GATT server, headphones, RFCOMM), and the app's own
   storage (`prefs`, `datastore` and `db`: its SharedPreferences, DataStore files and SQLite
   databases, by name, never by path; no SQL that attaches another file or loads an extension). Results and events pass through `redact`, which drops path-valued keys and any string
   naming a host directory; viewers see only listed events and fields. On the service's own page a
   viewer may also set the **watch's** network ([`network`](SIMULATOR.md#a-watchs-networks): `mode`
   `wear` or `offline`, its radios, LTE, metering), and reads back only those and what it is
   connected by. Not the phone's, not in an embed, and not for an app whose `config.network` is
   `offline` or `captive`, whose connections would otherwise open.
3. **A session is a capability.** Its 32-byte secret, returned only to its starter, is required by
   its socket and every per-session route, whatever else the route checks. Its holder can
   make one more, narrower and revocable, for an agent
   ([below](#sharing-a-session-with-an-agent)), and one that only [watches](#letting-others-watch).
4. **Optional jail.** `simulator.sandbox` takes the playground's profiles (`unshare`, `bwrap`,
   `systemd`, `strict`, `custom:`) and wraps the CLI process tree in it, with the state directory the
   one writable path (the CLI's home and conversion cache, so conversions persist). The argv and
   environment are built and unit-checked; **a jailed simulator has not been run end to end yet** —
   rehearse it on the deployment before relying on it.

Access to start a session, per app (`config.access`): `operator` (default) or `signed-in` (any
signed-in account, viewer tier). Embeds are governed by `config.embed` alone (below).

**An app's network.** By default an app has none: `config.network` (`offline`) is only what it is
told, and a jail has no network of its own. `config.allowHosts` (up to 20 lower-case names, each
taking its subdomains too, with a `network` other than `offline`) lets it reach those hosts at
ports 80 and 443. Its jail's `SandboxProxy` refuses every other host, port and private address
literal, then asks the runner's egress proxy (`SIM_EGRESS_PROXY`, a Unix socket) for a `CONNECT
host:port` **by name**: a runner in a guest VM has no network card and no DNS, and its egress socket
is its only way out, bridged over vsock to a proxy on the host. That proxy holds the operator's own
list and refuses private and local addresses by what each name resolves to, so an app that escapes
its jail reaches no more than that list either. TLS passes through untouched. A runner without
`SIM_EGRESS_PROXY` leaves `allowHosts` without effect, and says so in its log.

**Hosts asked about as it runs.** `config.hostApproval` (with a `network` other than `offline`,
and not with `httpProxy`) lets the app ask for hosts off `allowHosts`, or for any public host when
the list is empty. The first time it reaches one, its connection waits up to 30 seconds and the
session's operators (the app's owner in the viewer, or an agent with the admin token) are sent a
`hostRequest` event; the viewer shows them an Allow / Block prompt, and an agent answers with the
`hosts` command (`allow`, `deny`, `forget`), as `android-simulator --desktop --host-approval`
does. Viewers and embeds are not asked and cannot answer. An answer lasts the session; a session
woken from sleep asks again.

The host's egress proxy still decides what leaves the machine. With `SIM_EGRESS_GRANTS`, an
absolute directory set for both sim-web and `simulator-service egress`, sim-web writes each host an
operator allows there (one file per session, `rw-r-----`) before the session hears the answer, and
deletes it when the session ends; the egress proxy lets those hosts through besides
`SIM_EGRESS_HOSTS`. The runner never writes there, so an app that escapes its jail cannot allow a
host for itself. The egress proxy cannot tell sessions apart: a host allowed in one live session
is let through for every runner behind it until that session ends, though each session's own jail
still asks. Without `SIM_EGRESS_GRANTS`, an allowed host reaches no further than
`SIM_EGRESS_HOSTS`.

**A made-up backend.** `config.httpProxy` (`host:port`, with a `network` other than `offline`, and
not with `allowHosts`) sends all of the app's HTTP and HTTPS traffic to a proxy the operator runs, a
MockServer programmed over its own API, and `config.proxyCaPem` (PEM certificates only, at most 16
KB) is the CA its HTTPS answers are signed with, trusted as well as the usual roots: as
`android-simulator --http-proxy` and `--proxy-ca` ([SIMULATOR.md](SIMULATOR.md#your-own-proxy-mockserver)).
Only on a runner without a jail (`SIM_SANDBOX=none`): a jailed app has no route but its jail's
proxy, and a session of such an app fails to start there.

That host-side proxy is `simulator-service egress`: the same `SandboxProxy`, serving the Unix socket
`SIM_EGRESS_LISTEN` (made `rw-rw----`) for the hosts in `SIM_EGRESS_HOSTS`, which it requires,
resolving each name itself and refusing private, link-local, shared and local addresses and every
port but 80 and 443. It holds no secret.

**Signing in through Firebase.** Firebase refuses the simulated Google account, whose ID token
Google did not sign, so an app with Firebase Auth starts on the simulator's own Auth emulator
([SIMULATOR.md](SIMULATOR.md#sign-in-with-google-into-firebase-auth)), which runs in the session's
JVM: it needs no `network`, `allowHosts` or egress. `config.builtInFirebaseAuth: false` starts the
app without it, and a project's config (`PUT /admin/sim/projects/{owner}/{repo}`) takes the same
field for its PR and branch builds. Either way, **Auth emulator** in the viewer's Firebase panel
turns it on or off in a running session, for that session. (`firebaseAuthEmulator`, off by default
in 1.22, is no longer read.)

**The real Firebase is refused.** No session reaches the hosts only Firebase's SDKs talk to, even
where `allowHosts` names one, and telemetry uploads are taken in the session
([SIMULATOR.md](SIMULATOR.md#the-real-firebase)). Storage, Functions and Hosting follow `allowHosts`.

### adb to a session

`config.adb` (off by default) lets the GitHub accounts in `config.adbUsers` start an app's session as
an adb device and connect adb to it over `…/sessions/{id}/adb`, a WebSocket whose binary messages are the adb transport's bytes, 64 KB at most
each. `android-simulator remote adb` is its client
([SIMULATOR.md](SIMULATOR.md#on-a-simulator-service)).

```json
{ "adb": true, "adbUsers": ["octocat"] }
```

adb sets aside two of the lines above: who uses it can install and run any APK in the session, not only
registered ones, and what they send passes no allowlist. What still holds:

- **Who.** An account that `adbUsers` names (403 `simulator_adb_refused` otherwise), and only by
  allowing that one session in the browser. No credential does instead (403
  `simulator_adb_approval_required`): not the operator's token, a `remote login` token, a guest's
  sign-in or an embed. With no GitHub sign-in on the service, or nobody named, there is no adb. The
  socket takes the session's own secret, not an agent's link.
- **How it is allowed.** The CLI opens `/auth/adb?app=…&port=…&challenge=…`, as for
  [a sign-in](#from-the-command-line). The page wants a GitHub sign-in made in that browser within
  the last 15 minutes, and sends an older one through GitHub again. It shows the app, the account and
  a short code made from the challenge, which the terminal shows too, so a request another program
  made can be told apart. **Allow** is a same-origin `POST`, the page cannot be framed, and it answers
  with a code that is held in memory, spent by its first use, good for two minutes, and bound to the
  app and the challenge. The CLI starts the session with it and its verifier:
  `{"adb":true,"adbApproval":{"code","verifier"}}`. `adbUsers` is read again at that point.
- **What is left to steal.** The secret of the one session, which ends with it. A program running as
  you, while the command runs, can use the device it gave adb; and one that can click in your browser
  can allow a session.
- **Where.** Only on a runner with a jail (503 `simulator_adb_unavailable` otherwise), and not
  macOS's Seatbelt, which has no network of its own. The whole
  device, `android-simulator --adb`, runs in one jail in place of the simulator's JVM. It reads the
  JDK, the distribution, the SDK platform and the app's APK, writes a directory deleted with the
  session, and has a network namespace of its own. Another APK installed there gets the network the
  registered app was given: its `allowHosts`, no more.
- **How it is reached.** The jail's ports cannot be reached from outside. The device connects out, to
  a Unix socket the runner owns and binds into the jail read-only, so the runner opens nothing that
  the jail could have replaced.
- **How much.** One device a session, and two adb connections open at once on the whole service:
  adb takes one, and Maestro opens another of its own. A connection uses one of the runner's four.
- **How long.** 30 minutes at most, or `maxSessionMinutes` where that is less. An open connection keeps a session from being paused or abandoned; ten minutes with
  nothing sent ends it sooner. An adb session is never put to sleep, since what adb
  installed would not come back.

It holds one more JVM than another session, `android-simulator`'s own, and converts its app in the
jail each time rather than from the service's cache.

## Apps with native code

A jailed simulator has no network to download host builds of an app's native libraries (AndroidX
`sqlite-bundled`'s `sqliteJni`, graphics-path, Ink, JNA, …), which `android-simulator` fetches on
first use. A runner reads them instead from `SIM_HOST_NATIVES_DIR`, an absolute directory filled
ahead of time for its platform, for example when its image is built:

```sh
android-simulator host-natives --dir /opt/host-natives --platform linux-x86_64 --ref v0.37.0
```

`--ref` reads the index as of that release tag, so the image is reproducible; every build's sha256
is checked against it, and the index is kept as `/opt/host-natives/index.json`. Each simulator
gets the builds its APK needs on its `java.library.path` (the one at the APK's version, else the
nearest the directory holds), bound into its jail read-only; nothing is fetched or written. Without
it, an app whose native code loads at startup exits with `cannot load Android native code`.
`--apk <apk>` provisions only what an APK needs; `--all-versions` every build (hundreds of MB).

## Google Fonts

An app's downloadable fonts come from Google Fonts, which a jailed app cannot reach. With
`SIM_FONTS_DIR` (an absolute directory), a runner keeps them there and fills it on demand:

- **Play services' fonts provider** (`com.google.android.gms.fonts`, which a Compose `GoogleFont` or
  a View `FontRequest` asks) answers from the cache. A font it lacks is asked for with a `font`
  event, and the query waits up to five seconds for it.
- **Flutter's `google_fonts`** fetches `fonts.gstatic.com/s/a/<sha256>.ttf` itself, which fails
  with no network. The simulator reads the failure `google_fonts` logs, has the file fetched, and
  puts it in the app's files directory, where `google_fonts` looks first: the next build of the
  widget that asked finds it. The cache keeps the name `google_fonts` asked for it by beside it, so
  a later launch of any Flutter app has every such font there before its Dart code runs.

The runner's launcher answers each `font` event outside the jail: it fetches through
`SIM_EGRESS_PROXY` when one is set (whose `SIM_EGRESS_HOSTS` must then name `fonts.googleapis.com`
and `fonts.gstatic.com`), else on its own network, and writes the cache, which every jail reads
read-only. A simulator never writes it. A `google_fonts` file is kept only if it matches the SHA-256
its URL names; a provider font comes from the CSS API's TrueType URL on `fonts.gstatic.com` and is
kept only if it is a font file of at most 16 MB. A font that cannot be had is marked missing for a
day. Without `SIM_FONTS_DIR`, apps have no Google Fonts and fall back, as offline.

| Before (no cache) / after | |
|---|---|
| Play services provider (the glimmer sample's Google Sans Flex) | ![](design/evidence/simulator-fonts/fonts-play-glimmer.png) |
| Flutter `google_fonts` (Lobster), on the second launch | ![](design/evidence/simulator-fonts/fonts-flutter-google_fonts.png) |

## Watch Face Format faces

A watch app whose APK is a Watch Face Format face (resource-only, declaring
`com.google.wear.watchface.format.version` or carrying `res/raw/watchface.xml`) runs on Google's
`DeclarativeWatchFaceRuntime.apk` when the runner is given one: `SIM_DWF_RUNTIME_APK`, an absolute
path to the operator's own copy, pulled from a Wear OS emulator (`android-simulator dwf-runtime
pull --from-adb`). The runtime is the app, converted and cached in the face's place; the face is
installed beside it and set as the watch face, over the watch's system UI, as `android-simulator
--dwf-runtime <apk> face.apk` runs it. The runtime is proprietary: it is never downloaded, and an
upload never supplies it. Without one, a face runs as it is. A session on `aglose` is given the same
runtime (`--backend aglose --dwf-runtime <apk>`); without one, a face stays on this simulator.

![Six faces in the Watch Face Format on apksim](design/evidence/apksim-format-faces/faces.png)

## Other backends

A session can run on another engine than this simulator. The app's page then has an Engine menu
(apksim, android-simulator, Android CLI), and names the engine while a session runs; a session's start takes `"backend": "<id>"`, and `/status.json` lists each under `backends` with why it
is unavailable, if it is. The session's lane names the `commands` that the backend answers, its
`limits` and what is `missing`; the page hides the rest. Such a session is one app on one device,
or on `aglose` a phone and a watch, paired. It takes no API level, and skips fixture steps that the backend has no command
for. On `aglose` it sleeps, [keeps its data](#app-data-kept-between-sessions) and moves to the desktop app and back as
one of this simulator does; on any other backend it ends where another would hibernate.

**The default.** A start that names no `backend` runs on this simulator, unless the app's config names
another (`"backend": "aglose"`, in a project's config too) or, for the apps that name none,
`SIM_DEFAULT_BACKEND` does. Such a session still runs on this simulator where the default cannot run
it, or would leave out something the app was set up with: an adb device, app data (kept, or of a handoff) that this
simulator stored with keys in its keystore, which only it can read, another API level, a device it cannot be, a
`fixture` with a command or an argument that apksim lacks (`bluetooth` with a BLE peripheral), `responders` other than
those that answer serial Bluetooth sockets (`rfcomm` events) with such commands, `httpProxy` or
`proxyCaPem`, a square watch (apksim's are round), a face without code where there is no
[runtime for it](#watch-face-format-faces), an app (either one of a pair) with no activity to start, or a backend that is unavailable.
`sim-web` logs which and why, and the start's answer names the `backend` that runs. `"backend":
"simulator"` asks for this simulator, in a start or in an app's config. With a default set, the page's
menu starts on Automatic, which is a start that names none; `?backend=<id>` in the URL chooses for it.
The index page's picture of an app is of the backend that such a start gives, never of one picked by name.

**Its network** is this simulator's: none, or the hosts of [`allowHosts`, and those asked
about](#security-model) through the jail's `SandboxProxy`, at ports 80 and 443. The bridge listens on a loopback
port in the jail, passes each connection to that proxy, and gives the app's VM the usual
`http.proxyHost` and `https.proxyHost` properties, so any build of either backend will do. An app that
ignores them has no network: one that opens a socket itself, looks a name up or sets `Proxy.NO_PROXY`,
and a WebView's pages.

There are two, both on Linux with the sandbox on, and neither related to the other but in name. The
second is experimental.

**`aglose`** is [aglose's apksim](SIMULATOR.md#apksim-the-default-on-linux-and-macs), the engine of
`android-simulator --backend aglose`: a phone, a watch, a TV, a car, an XR headset or AI glasses.
`SIM_AGLOSE_APKSIM` names the folder of an installed build, the one with its `apksim` launcher,
which the runner only reads. `android-simulator aglose-bridge --install` downloads one and prints
its launcher's path. A phone
starts with `--launcher`, a home screen under the app, where the build has one, and a watch with its watch face and list
of apps; the others have neither, so an app that Back leaves opens again there. Its moving screen is
[video](#the-session-protocol) as well: the same scroll of `samples/adaptive` as measured there sent 0.8 MB, 1.3 KB
for a moving frame, where JPEG sent 12.5 MB, 108 KB each. Its wheel and trackpad scroll up and down
only, and a pinch ends for both fingers when the first is lifted. A square watch does not start.

A pair is two of them, each in its own jail, with apksim's own Wearable Data Layer between the two apps: data items,
messages, capabilities, channels and "open on phone". They meet on a Unix socket in a directory that the two jails
share, so a watch started later joins its phone. There are no `datalayer` events and no `dataLayer` command.

The [self-hosting image](SELF_HOSTING.md#the-web-service) has one and offers it. The guest image of
each release (`sim-guest-<version>.qcow2`) has one at `/opt/apksim`, which its deployment offers by
setting `SIM_AGLOSE_APKSIM` to that.

On four cores, the first frame of a Compose phone app came after 4.3 to 4.9 s, and after 8.3 s in
the first session; the usual simulator took 6.9 to 7.6 s with a prepared JVM and the app already
converted. A watch app took 2.9 s against 7.6 s. The phone session held about 500 MB, the bridge's
own JVM included, against 450 MB, and the watch 345 MB against 375 MB.

**`apksim`** is the Android CLI's, on x86_64. `SIM_APKSIM_HOME` names a directory that the runner can read and that
holds an Android CLI with its apksim, about 1 GB. Make it with the Android CLI's own launcher, as its
`$HOME`:

```sh
export HOME=/opt/android-cli ANDROID_CLI_APKSIM=1
install -D "$(command -v android)" $HOME/bin/android   # the launcher, not a wrapper around it
$HOME/bin/android --no-metrics apksim -- version       # downloads the CLI and apksim
```

Each session gets a home of its own in its jail, with these files read-only. Its apps open IPv6 sockets
only, as on a device, so they need a kernel with IPv6 (not one started with `ipv6.disable=1`). The Android CLI comes
under Google's terms: it is not in this project's image or archives.

## Apps from GitHub releases

An app's config may name where its APKs come from, instead of an upload:

```json
{"label": "Terrazzo", "access": "signed-in",
 "release": {"repository": "yschimke/homeassistant-remotecompose",
             "phoneAsset": "harc-{version}.apk", "watchAsset": "harc-wear-{version}.apk",
             "versions": 3}}
```

- **Assets** are named per device (`phoneAsset`, `watchAsset`, `tvAsset`, `glimmerAsset`,
  `xrAsset`, `questAsset`, `carAsset`), with `{version}` for the tag without a leading `v` and `{tag}`
  for the tag as it is. A release counts when it is published, is not a prerelease (unless
  `prereleases`), has every asset named, and its tag is a plain name (letters, digits, `.`, `_`,
  `+`, `-`).
- **What is installed:** the newest `versions` of them (default 3, at most 10), by publication
  date. The newest is the app's current APKs, so everything that runs an app without naming a
  version runs it. A release that leaves the newest is forgotten, its files once no session runs
  them.
- **When:** `sim-web` fetches at start, every `SIM_RELEASE_REFRESH_MINUTES` (default 30; 0 for
  never on its own), when the app's config is stored, and on `POST
  /admin/simulator/apps/{app}/release/sync`, which answers with the app as it now is, or `502
  simulator_release_sync_failed` and why. A failed fetch changes nothing.
- **Checks:** each APK passes the registry's own (an APK, for the right form factor) and matches
  the SHA-256 GitHub gives for the asset. One that does not is not offered, nor is its release. An
  installed release is fetched again only when that digest changes.
- **A version selector:** `GET /api/simulator/v1/apps` lists each app's `versions`, newest first,
  and its current `version`; a start takes `"version": "<tag>"`; the page offers them beside the
  device picker (`?version=<tag>` preselects one, on an embed too). The session's start and status
  name the version it runs. An unknown one is `422 simulator_version_unknown`.
- **Limits:** public repositories on github.com, read with no token, so GitHub's unauthenticated
  rate limit applies to `sim-web`'s address: one request per app per refresh (one more for every
  100 releases past the first hundred, up to 300). Downloads follow
  redirects only over https to GitHub's own hosts, and are capped as an upload is. An upload to
  such an app lasts until the next fetch. Removing `release` from the config, or naming
  another repository or other assets, forgets the installed releases and leaves the app on the
  APKs it has until the next fetch; a fetch under way for the old source installs nothing.

## The session protocol

`POST /api/simulator/v1/apps/{app}/sessions {"mode":"phone|watch|paired|tv|glimmer|xr|quest|car"}`
(and `"version"`, for an app [fed by releases](#apps-from-github-releases)) → `201` with `sessionId`,
`secret`, `socketPath`, `statusPath`, `commandPath`, `screenshotPath`, and `pending`. Then:

- Socket `…/sessions/{id}/ws?secret=…`. Server → client: `stage` (queued with `queueAhead`,
  starting, converting, booting, live, paused, hibernated, failed), `lane` when live (devices with
  their display size and `round`, `launcher`, the commands this tier may send), `frame` per device
  (`composeai-stream/1`'s frame plus `device`, only when the picture changed — or binary packets
  when the client opts in with `hello`), `event`, `result`, `ended`. Client → server: `hello`
  (`{"type":"hello","binary":true,"codecs":["h264","jpeg","png"],"ack":true}`), `frameAck` (`{"type":"frameAck","seq":…}`),
  `command` (`{"type":"command","cmd":"touch","action":"down","x":…,"y":…,"device":"watch"}`; with
  an `id` it is answered), `visibility`, `wake`, `requestFrame`, `view`.
- **Video**: a client whose `hello` lists `h264` (with `binary`) gets the screen as H.264 while it
  moves, and as a PNG once it rests. Such a packet has `"codec":"h264"` and one access unit in
  Annex B, for a decoder of that device's display (`device`, `display`); `"key":true` marks one a
  decoder can start from, with its parameter sets in front. Every unit is sent, in order: each needs
  those before it back to a key one. `{"type":"requestFrame","video":"phone"}` (`"phone@1"` for the
  phone's display 1) asks for a key unit, for a decoder that lost its place, and a new `hello`
  without `h264` goes back to images. The video of an odd width or height is a pixel larger than
  `widthPx` × `heightPx`; the rest of the picture is not the screen's.
- While a launch boots, its `stage` (and `GET …/sessions/{id}`) also carries `phase`: `queued`,
  `starting`, `converting`, `jvm` (the simulator's JVM starting), `sandbox` (Robolectric loading
  Android), `application` (providers and `Application.onCreate()`), `firstActivity` (to its first
  frame), `setup` (fixture, restored screens, start link), then `live`. The simulator reports each
  of its own as it reaches it (a `startup` event, `{"event":"startup","phase":"main"}`), and a
  paired launch is in a phase once both its devices are. `progress` (0–1) and `etaMillis` weigh
  each phase by what that app's launches took before, a moving average learned from every launch
  (defaults until then), so the bar moves at the app's own pace; a phase running long slows
  towards its end rather than passing it, and the bar never goes back. `launchPhases` lists each
  phase so far with its start and duration.
- A device with more than one display (a phone with a pair of AI glasses connected) lists them in
  its lane entry, `displays` (`id`, `name`, `widthPx`, `heightPx`), with the one it shows as
  `display`. `{"type":"view","device":"phone","display":1}` switches what the page shows of that
  device to another of its displays: its frames are that display's, and the input the page sends
  (`touch`, `tap`, `swipe`, `scroll`, `key`, `text`, `back`, and `find`, `hierarchy`, `nodeAt` and
  `wait`) goes there. The page offers it as a switch above the device, Phone or Glasses. The
  first display returns to the device's own. On Glasses the page's wheel and its arrows, Enter and
  Space send `touchpad` strokes (`{"cmd":"touchpad","gesture":"swipe_forward"}`; `swipe_backward`,
  `swipe_up`, `swipe_down`, `tap`), a viewer command, rather than scrolling or typing.
- `POST …/commands` (header `X-Simulator-Session-Secret`): one command, answered — the agent's route.
- `GET …/screenshot?device=watch`: the current PNG.
- Experimental: `GET …/displayList.rc?device=watch` (the session's secret; `&display=` for a screen
  beside the device's own): the screen as a Remote Compose document to keep (`<device>.rc`), its
  images in it, so it draws without the service
  ([design](design/SIMULATOR_DISPLAY_LISTS.md#experimental-remote-compose)). The capture menu's
  **Save as Remote Compose** saves one for each screen.

In place of `mode`, a start may name each device with its display and API level, and whether it
starts now:
`{"devices":[{"device":"phone","profile":"foldable"},{"device":"watch","profile":"watch-small","sdk":35,"start":false}]}`.
The devices named make the mode. Profiles: `phone-large` (the default, 411×891 dp), `phone-small` (360×640 dp; `phone` is its
former name),
`foldable`, `foldable-folded` and `tablet`; `watch-large` (the default, 227 dp round),
`watch-small` (192 dp round) and `watch-square`; `tv` (960×540 dp), `glimmer` (450×394 dp),
`xr` (1024×640 dp), `quest` (1024×640 dp) and `car` (1024×768 dp). A phone may also take `fit-WxH-DPI`, a display
W×H dp at DPI dpi (240–1600 dp, 120–640 dpi), such as `fit-412x915-420`: the viewer's **Full
screen** button on a phone browser starts the phone with its own screen's size and density this way,
so the app fills the screen one to one, and a touch screen also offers it as "This screen" in the
display menu. `sdk` is one of the levels the server offers (its
default first; a jailed runner offers those whose `android-all` it has). A device with
`"start":false` is set up and paired but runs no JVM: it is listed in `pending` and in the lane's
`pending`, its `deviceStates` entry is `waiting`, and
`POST …/sessions/{id}/devices/{device}/start` (the session's secret; optionally
`{"profile":…,"sdk":…}` to change its setup) boots it into the running session, paired with the
others. Its state goes `starting`, then `running`, and the socket sends a new `lane`; if it fails,
it is `waiting` again with the reason in `deviceErrors`. The viewer page uses this: each device is
on the page before it runs, under a scrim with its own Start, display and Android version menus,
and a paired app's watch can be removed before starting or added (and started) later.

The viewer streams a drag as `touch down/move/up` (moves coalesced per animation frame and on the
socket queue), and several fingers on a touch screen as one gesture (`pointerDown`, `pointerUp` and
each finger's place in `pointers`). What a mouse or trackpad does becomes one of these too
(`gestures.js`):

- **Two fingers on a trackpad** drag the content under the cursor as one finger does, one to one
  with the page's own scrolling, so an app answers with its own fling, overscroll, paging and pull
  to refresh. Android does the same for a touchpad. The finger may run past the screen's edge. It
  lifts when the trackpad's fingers do: a Mac or Windows trackpad's events go on afterwards as
  momentum, which the viewer recognises by how it slows and leaves to the app's own fling. Fingers
  put back on the trackpad stop the fling.
- **A mouse's wheel** is a `scroll` (`settleMs: 0`) at the cursor, spread over a few frames, that moves the content
  as far on screen as it would a web page; on a watch it turns the crown (`rotary`, `settleMs: 0`).
- **A trackpad pinch**, or Ctrl and the wheel, is two fingers either side of the cursor.
- **Alt and drag** (or Ctrl, Cmd on a Mac) is two fingers with a mouse, the second mirroring the
  pointer across the middle of the screen, for a pinch or a turn; with Shift as well, they move
  together. Both are drawn on the screen while the key is held.

**The moving screen is video** where the browser has WebCodecs with H.264, which it gives only to
an `https` page (or `localhost`), and the session's simulator an `ffmpeg` with `libx264`, as the
service's images have. Otherwise it is JPEG images; `?video=off` in the page's address asks for
those. The [view-only](#letting-others-watch) page has it too. The simulator encodes its own screen (`simulator/screen-video`), one encoder for all viewers
of a display, which holds about 100 MB while the screen moves and ends 10 s after. Scrolling the
list of `samples/adaptive` on the large phone for 6.5 s sent 0.5 MB, where JPEG sent 7.6 MB, at the
same frame rate (2026-12-25, four cores): 1.5 KB for a moving frame against 69 KB. A screen that
stops is sent once more as a PNG, so it is as sharp as before.

The viewer renders binary frames onto `<canvas>`
off the main thread with `createImageBitmap`, typing into `text` and editing keys into `key`, and
shows Back, Home (with a launcher), Rotate (phone) and crown and side button (watch).

The header's **Screenshot** saves each device's screen as a PNG at its own pixels, from the frame
already on the canvas. **Record** records the screens (side by side in a paired session) with the
browser's `MediaRecorder`, as an MP4 where the browser can write one and WebM otherwise, for up to
10 minutes. Neither asks anything of the server. **Theme** (light or dark, `uimode night`) and
**Font** (`fontScale`) change the device's display settings as its own Settings would. They apply to
every device of the session, and start from what `display` reports. A viewer may send `uimode`,
`fontScale` and a bare `display`, and, on a phone, `posture` (the fold: `none`, `flat`,
`half-opened`, `book`, `tabletop`, with `orientation` and `hingeDp`) and `device` (one of the
reference devices, whose sizes the start profiles already offer). On a session started as a
foldable, the page adds **Fold** (to the folded outer screen and back) and **Posture** (flat, book,
tabletop); the lane names each device's `profile` for it. Any other size stays the operator's:
`resize` (with a density and a fold), `device` with a `density`, `display` with `size` / `density`
(`wm size` / `wm density`) and raw `qualifiers`. A viewer's operator-only arguments are dropped.
Adding displays (`displays`) is not offered; a phone's connected AI glasses are the one display
besides its own a session shows (`view`, above).

### App data kept between sessions

A signed-in member who ticks **Keep app data** on an app's page does a slow sign-in in the app once:
each session starts from what their last one stored. In a start request it is `"keep":true`; without
it a session starts empty and leaves nothing, as before.

What is kept is what a [handoff](#from-the-command-line) carries: the app's files, databases,
preferences and keystore keys, its external storage, permissions and Play services data, zipped, at
most 10 MB a device and 11 MB for a pair. Not the screen it was on. It is read from the running simulator (`exportData`)
as the session ends or hibernates, so a hibernated session that keeps its data also wakes with it.

It can hold the person's sign-ins, so:

- **It is one account's.** It is filed under GitHub's number for the account, not the login, which
  can change hands; on a server with a shared sign-in token, under the browser. Nobody else's session
  is given it, the operator's included. Guests, embeds, adb sessions, PR builds and
  [other backends](#other-backends) than `aglose` keep none, and a sign-in from before the number was recorded has
  to be made again (`403 simulator_keep_refused`).
- **It is one signer's.** `sim-web` gives it to the same APK, or to one of the same package whose
  signature it has verified and whose certificates are the same, for every device of the session. Any
  other build starts empty, says so, and does not replace what is kept. A rotated key counts as
  another. Versions are not compared: an older build can be started on a newer one's data, and
  **Forget** is the way out if it cannot read it.
- **`sim-web` holds it**, in `kept-data` in its state directory, readable by its user only and not
  encrypted. `sim-run`, where app code runs, is sent one session's as it starts.
- **It goes.** `SIM_KEEP_DATA_DAYS` (14) after a session last used it; past 10 apps an account or
  `SIM_KEEP_DATA_MB` (1024) in all, the least recently used first; and at once when the person
  presses **Forget**, which also stops a session still running from keeping any.
  `SIM_KEEP_DATA_DAYS=0` turns the feature off and deletes what was kept.

**Between engines.** What this simulator kept, a session on `aglose` starts from too, without its
keystore keys and permissions. If there are keys in it, the session that would have run on `aglose`
as the default runs on this simulator, and one that names `aglose` is refused that data and says
so. What `aglose` kept, only `aglose` reads.

There is one copy per account and app: a new session that keeps data ends the account's other one,
and waits for it to leave its data. Data that could not be read, put back or stored leaves what was
kept before as it was, and so does a session that ends while it boots or whose simulator died. The
session's status and `stage` carry `kept`: its `state` (`new`, `restored` with `savedAtEpochMillis`,
`refused`, `forgotten`, `failed`) and the `reason`. Ending such a session (`DELETE …/sessions/{id}`)
answers `200 {"kept":true}`, or `false` with the `reason`, once that is known, rather than `204`.

`GET /api/simulator/v1/kept` lists the caller's own, and whether this server keeps data for them
(`available`); `DELETE /api/simulator/v1/kept/{app}` deletes one.

### Sharing a session with an agent

**Share with an agent** on a session's page lets an agent drive the session the person is looking
at. `POST …/sessions/{id}/agent` (the session's secret) answers `{"path":"/agent#<session>.<token>",
"logs":…}`: the same link while the session is shared, a new one after `DELETE …/sessions/{id}/agent`
stops it. The token is in the link's fragment, so opening or previewing the link sends it nowhere;
`GET /agent` is a plain-text guide for an agent that has only the link.

- **The token is not the session's secret**, though it is sent the same way
  (`X-Simulator-Session-Secret`, or the socket's `?secret=`). It opens the session's status,
  commands, scenarios, screenshot and socket, and starts a waiting device, at the session's own
  tier. It answers `403 simulator_agent_refused` to ending the session, handing it off, sharing it
  or unsharing it, and to answering for a [host](#security-model) (`hosts` `allow`, `deny`,
  `forget`). One token at a time, kept only in memory.
- **Stopping is immediate.** Sockets opened with the token get `ended` (`simulator_share_stopped`)
  and close, and the token answers 404. So it does when the session ends.
- **Everyone sees who did what.** An agent names itself in `X-Simulator-Agent-Name` or its `hello`'s
  `name`. The page's socket gets `{"type":"agents","shared":…,"agents":[…]}`, and each side the
  other's `input` events (`by` `person` or `agent`): the page draws an agent's taps and swipes where
  they landed. Typed text is told by its length alone.
- **Logs.** `logcat` `op: dump` is allowed, to the person and their agent, in a session that a
  signed-in member started from the service's own page, besides the operator tier. `clear` is not,
  and guests and embeds have no logs.
- **An embed cannot share**: `403`.

### Letting others watch

**Share a view-only link** (the eye) lets other people see a session live without controlling it.
`POST …/sessions/{id}/watch` (the session's secret) answers `{"path":"/watch#<session>.<token>"}`:
the same link until `DELETE …/sessions/{id}/watch` stops it, then a new one. `GET /watch` is the
page it opens; the token stays in the fragment, so opening or previewing the link sends it nowhere
but to that page's script.

- **The link is all it takes.** Whoever has it watches this one session, signed in or not and
  whatever the app's own `access`: whoever started it chose to share it, and the page says so.
- **They only look.** The token opens one socket, `…/sessions/{id}/watch/ws?token=…`, and no other
  route. That socket sends `stage`, `lane` (sizes and names), binary frames, the taps and swipes of
  the person and their agents, and `ended`. It takes `frameAck` and `visibility`, which pace that
  watcher's own frames, and ignores everything else. Typed text, keys, logs and the app's events are
  not sent; what is on screen is. Sound is not sent.
- **Watching does not count as use.** A session pauses, sleeps and ends as it would with nobody
  watching; the page then shows its last picture until its owner is back.
- **The person sees who is watching**: by account name those signed in, and how many are not
  (`{"type":"watchers","shared":…,"watchers":[…],"anonymous":…}` on their socket). At most
  20 pages watch a session.
- **Stopping is immediate**, as for an agent, and leaves an agent's link as it is. An agent can
  neither make nor stop this link, and an embed has none (`403`).

## From the command line

`android-simulator remote` ([SIMULATOR.md](SIMULATOR.md#on-a-simulator-service)) is a client of the
session protocol above. `remote run` turns a session into the CLI's `--control stdio` (commands over
the socket, ids mapped back), and `remote local` runs an app's APKs on the caller's machine. It
needs two things from the service:

- **A sign-in for a program, not a browser.** This follows RFC 8252's loopback redirect, with a
  PKCE-style challenge. The CLI listens on `127.0.0.1:<port>` and opens
  `/auth/cli/start?port=<port>&challenge=<base64url(SHA-256(verifier))>`. A signed-out visitor is
  sent through sign-in and back. A signed-in one sees who they are and an **Allow** link to the
  loopback port, carrying a code. The code is signed, lasts two minutes and is bound to the
  challenge. The CLI trades it with its verifier at `POST /auth/cli/token`
  `{"code","verifier"}` for `{"token","login","guest","expiresAtEpochMillis"}`: a token signed like
  the session cookie, good for a week (`CLI_TOKEN_SECONDS`), sent as `Authorization: Bearer`.
  Whoever sees the code (a log, the browser history) cannot use it without the verifier, which never
  leaves the CLI. Each payload says what it is, so a token is no cookie, a cookie no token, and a
  code neither. A guest's token signs nobody in once guests are off. Rotating
  `SIM_GITHUB_COOKIE_SECRET` revokes every token and cookie at once. A token is checked for
  admission only when it is made, as a cookie is, so someone removed from the allowlist keeps
  theirs until it expires. Requests that carry `Authorization` are machine requests to the
  same-origin check, and no page can send one cross-origin without CORS, which the service does not
  offer.
- **Downloads.** `GET /api/simulator/v1/apps/{app}/apks/{phone|watch}[?version=<tag>]` returns the
  APK with `X-Simulator-Apk-Sha256`, `X-Simulator-Apk-Package` and, for a release,
  `X-Simulator-Apk-Version`. Only whoever could start the app gets it, and other than the operator
  only when the app's config has `"download": true` (off by default: an upload is the operator's to
  share). An unknown app and one not allowed both answer `404 simulator_apk_unknown`, and `GET …/apps`
  says `downloadable` per app for the caller. The service sends the APK it runs, not its conversion:
  a converted bundle runs only on the simulator build that made it, and a client's is rarely the
  service's.

## Cost: measured

On the released CLI 2.104.0, a 4-core, 16 GB sandbox, Java 21, hand-built test apps (a phone app, a
watch app, and a phone + watch pair using `play-services-wearable` `MessageClient`). Server path
numbers come from `SimulatorE2ETest`, then on the CLI (the pool's own `/proc` meter,
[`evidence/simulator/e2e-results.json`](../evidence/simulator/e2e-results.json)); the breakdown and
concurrency rows from a harness on the CLI directly.

| | Ready | RSS | Idle CPU | Paused CPU | Wake from pause | Wake from hibernation |
| --- | --- | --- | --- | --- | --- | --- |
| Phone | 5.2–5.8 s | 528–610 MB | 10–15% of a core | **0** | 53 ms | 5.8 s |
| Watch | 5.0 s | 540–590 MB | 8–10% | **0** | 39 ms | 5.6 s |
| Paired | 7.0–8.0 s | 1.0–1.06 GB | 16–21% | **0** | 61 ms | 8.6 s |

- **Where the memory is**: the CLI's own JVM ~85 MB; each simulator JVM ~455 MB for a trivial app,
  and `--max-heap 512m` does not lower it — it is Robolectric's native and class-metadata footprint,
  not heap. Real Compose apps add several hundred MB (the CLI's docs cite ~1 GB for Confetti).
- **A viewer at 4 fps** costs ~10 more points of a core per device (20% phone), screenshots 30–50 ms
  p95, ~15–25 KB PNGs for these screens.
- **Four phones at once on 4 cores**: steady state scales linearly (each 0.2 core at 4 fps, latency
  unchanged), but **booting together took 12.5 s each instead of 5 s**, and one first tap took
  0.9 s. Boots, not running sessions, are what contend.
- First conversion of an APK is a one-off per build (0.3 s here; ~40 s for a large app); cached by
  content across sessions and restarts. The service converts ahead of time (`SimulatorPrewarm`):
  every registered app's current APKs and every live PR build's, when they are uploaded, synced or
  published, shortly after start-up (which reconverts after a deploy whose converter changed), and
  every 30 minutes. A launch then goes straight to booting; `converting` shows only on a real cache
  miss. The cache keeps 64 APKs / 8 GB on the service (the CLI's default is 8 / 2 GB), so registered
  apps do not evict one another.

So a session open in a browser but unused costs memory, never CPU, once paused; and memory is the
resource that bounds a host.

## Cost: what the pool does with it

- **Boots are queued**, `maxConcurrentBoots` (half the cores) at a time; the rest wait as `queued`,
  shown with their position.
- **Prepared JVMs** (`SIM_POOL`, `phone:1,watch:1` by default, or `none`): simulator JVMs started
  before their app is known, at the default API level and `SIM_MAX_HEAP`, with Robolectric's sandbox
  built and the framework's classes loaded ([pooled JVMs](SIMULATOR.md#restart-and-update)). A
  session of one app on a phone or a watch starts on one, and the next is prepared 10 s later:
  jailed, its boot measured 4.3 to 4.7 s to `ready` against 6.5 to 7.3 s cold. Each waits in a jail
  of its own, made before its app is known: a slot directory it may only read, where the app's APK,
  classes and restored data are hard-linked at the bind, and its network (the app's `allowHosts`
  proxy) is set up then. A session of several apps or devices, an app of several processes, a watch
  face, another API level or `memoryMb` starts its own JVM as before. Each waiting JVM holds about
  250 MB, outside `SIM_MEMORY_BUDGET_MB`. Name another device (`phone:1,watch:1,tv:1`) once its
  sessions are common.
- **Admission is by memory**, not count: each running session is charged its measured RSS (or, before
  the first sample, the running average for that app and mode, seeded at 900 / 800 / 1700 MB), against
  `simulator.memoryBudgetMb` (default half the machine). `simulator.maxSessions` (default 8) is a
  ceiling on top. An app larger than the whole budget is refused up front.
- **Idle is tiered**:
  1. *Live*: frames are pulled only while a page is visible, at an adaptive rate — every 33 ms (~30
     fps) while input or pixels are actively changing (using [video](#the-session-protocol) while moving, or JPEG
     where there is none, and upgrading to lossless PNG once still), backing off to 100 ms, 300 ms, then 1 s when idle — waking
     immediately on input, skipping unchanged frames before compression (`ifNoneMatch`), and sharing
     one screenshot per device across all viewers.
  2. *Paused* (`SIGSTOP` of the tree): when no page has shown it for 10 s, or nobody has touched it
     for 2 minutes. **0% CPU**, memory kept, back in ~50 ms on any input or when the page shows
     again. Never while a command is running.
  3. *Hibernated*: after 2 minutes paused (on screen or not), or sooner when memory is short for a
     new or waking session (least recently used paused session nobody is looking at first), each
     device's top activity state (`savedState`) is saved and the process ends: no CPU, no memory. The
     next touch re-queues it, boots it (~6–9 s) and recreates the activity from that state: what
     `rememberSaveable`, `onSaveInstanceState` and `SavedStateHandle` hold comes back; `ViewModel`s
     and in-memory state do not, as after process death on a device. What the app had stored comes
     back only in a session that [keeps its data](#app-data-kept-between-sessions).
  4. *Ended*: no input for 10 minutes, past the app's `maxSessionMinutes`, or no viewer and no request
     for 60 s. A signed-in page's session (a *launch*) is hibernated instead of ended for idleness or
     a closed tab, and kept asleep for 24 hours; its time asleep does not count against
     `maxSessionMinutes`. Each launch has its own URL, `/simulator/{app}?launch={sessionId}` (its
     secret stays in that browser's `localStorage`), so a reload or a later visit wakes the same
     session where it was. Embeds are not kept.
- **Fairness**: an owner holds at most two sessions (a new one replaces their oldest: a reload, a
  second tab); an embedded app at most its `maxConcurrentSessions`; each client address six embed
  starts per ten minutes; the queue eight.
- **Guests** (`SIM_GUESTS=on`, off by default): any GitHub account the access rule does not admit
  signs in as a guest, its session cookie marked so, if it is at least `SIM_GUEST_MIN_ACCOUNT_DAYS`
  (30) days old. Guests run the same `signed-in` apps on smaller limits: at most
  `SIM_GUEST_MAX_USERS` (3) guests with a session at once (another is refused with `429
  simulator_busy` until one leaves), one session each, of at most `SIM_GUEST_SESSION_MINUTES` (5)
  whatever the app allows, `SIM_GUEST_STARTS_PER_HOUR` (12) starts each, ended rather than kept
  asleep, and ended first, oldest first, when a member's session would otherwise wait for room.
  `PUT /admin/simulator/guests` `{"enabled":false}` switches them off at once: guest sessions end,
  guest cookies sign nobody in, sign-in admits members only, and a `guests-off` file in the state
  directory keeps it so across restarts until `{"enabled":true}`. `GET` on the same path reports it.
- **Sharing**: the conversion cache and `android-all` are shared on disk; frames are shared between
  every viewer of a session.
- **Per-app memory**: `config.memoryMb` (1024–16384, unset by default) gives an app more memory
  than the runner's default, per simulator JVM: its heap (`-Xmx`) becomes three quarters of it, and
  the pool charges each of its sessions at least `memoryMb` per device, so fewer sessions share the
  host with it. Set it for an app whose sessions end with `simulator_out_of_memory` (below); if the
  host as a whole is short, lower `SIM_MEMORY_BUDGET_MB` or give the runner more memory instead.
- **When a simulator dies**: a session whose simulator ends on its own fails with a code and a
  reason that say how, shown on the page in place of the screen:
  `simulator_out_of_memory` (it threw `OutOfMemoryError`, or got `SIGKILL` while the machine's
  `/proc/vmstat` or the runner cgroup's `memory.events` `oom_kill` count rose; those counts are
  shared by every process, so this is likely rather than certain), `simulator_killed` (another signal: `SIGKILL` with no error of its
  own, or a native crash such as `SIGSEGV`), or `simulator_exited` (an exit status). An operator's
  `GET …/sessions/{id}` adds `diagnostics`: the exit status and signal, the memory last measured
  (every 5 s, so a sudden spike may not show), then the JVM's last stderr lines. A JVM ended by a
  signal prints nothing, so an empty stderr with `SIGKILL` is itself the sign of a memory kill.
- `GET /admin/simulator/capacity` reports budget, charged memory, running / live / booting / paused /
  hibernated / queued counts, total CPU and the per-app estimates; `GET /admin/simulator/sessions`
  each session's RSS, CPU, pauses and hibernations.
- Every launch and wake, live, failed or closed before it was up, is appended to
  `$SIM_STATE_DIR/sim-launches.jsonl` (`compose-preview/simulator-launch/v1`: app, mode, version,
  outcome and failure code, the phase it ended in, each phase's start and duration, and each
  device's own `startup` breakdown from its `ready`), moved to `sim-launches.jsonl.1` past 16 MB, and
  read back on start. `GET /admin/simulator/launches[?appId=…&limit=…]` gives the latest 200, newest
  first, with each app's learned phase times. The log also has one line per launch:
  `serve: simulator … nowinandroid/phone launch live in 14.2s: queued 0.0s, starting 0.3s, …`.

**Capacity, worked**: a 16 GB, 4-core host lending the simulator 8 GB holds about 13 trivial or 8 real
phone sessions, or 4–7 pairs, *at once*; CPU allows ~20 actively viewed phones. With pausing and
hibernation, many more can be *open*: the budget bounds the running ones, and an idle tab costs a
hibernated session's bookkeeping until touched. A popular public instance should size memory for its
concurrently *active* users and let hibernation absorb the rest, at the cost of a ~6–9 s wake.

**The App version menu** has an app's latest release and the newest build of each pull request and
branch (and variant); its "More builds" adds the older ones the service keeps. An imported release's tag
(`sim-<app>-<date>-<commit>-<setup>`) is shown as its day and commit, with the tag on hover. Nothing chosen
starts the latest release.

**Pull request builds** stay off the index: each is offered in its app's version menu, under
"Pull requests", to whoever may list it. A build belongs to the apps of its repository that install
one of its packages, or to every app of that repository when none does (a debug build's suffixed
package). Choosing one opens its page (`/b/{id}`), whose menu leads back to the app's releases.

**Logcat** is on the viewer for a session whose tier may read it (the operator's; its lane lists
`logcat`), under the control panels: each device's log, asked for once a second while open, kept to
the latest 3,000 lines per device, with a lowest level, a text filter, Pause and Clear (which empties
the view, not the device's log). A visitor's session never offers it. With several devices, the
"Add a control panel" menu groups each device's panels under its name.

**Status**: `GET /status` is the service's health for a person, `GET /status.json`
(`android-simulator/status/v1`) the same for a monitor: version, `ok` / `degraded` / `disabled`,
uptime, the simulator's availability and session counts by stage, the API levels offered and the
JVM's heap, threads and GC. Neither names an app, a session or a visitor. `GET /version` is the
version alone and `GET /healthz` answers `ok`. Every page's footer shows the version, linked to its
release, and the status page.

**Startup screens on the index** are each app's first settled frame (`startup-shots/` in the state
directory), taken from a session's first minute. Visitors' sessions supply them, and so does
`SimulatorStartupShotFiller`: shortly after start, when an app's APKs change, and every
`SIM_STARTUP_SHOT_FILL_MINUTES` (default 30; 0 turns it off), it boots each app whose shot is
missing, of an older release, or over a week old, one at a time and only while no other session is
open, and ends the session once shot. It gives way to any visitor waiting for room, and leaves an app
whose session fails alone for six hours.

**Quick filters on the index** narrow the apps by a text search (name, id, description, repository
and packages), by app framework and by form factor; chips within a group are alternatives, and the
search and groups must all match. The framework is read from each installed APK's file names, once
per APK: Flutter's engine, React Native's or Hermes's library (or a JS bundle), Unity's, a Watch Face
Format face with no code, Compose's runtime marker, else Views. It is also in each app summary
(`frameworks`). A chip is offered only for a value some app has, and the filters are kept in the
URL (`?q=`, `?framework=`, `?device=`), so a filtered view can be shared.

## Embedding in other pages

`/simulator/embed/{app}` is the same viewer, framed by other sites under three controls:

1. **The app opts in** with its exact parent origins: `config.embed = {enabled, origins:
   ["https://docs.example.com"], anonymous, maxSessionMinutes (default 5), maxConcurrentSessions}`.
   The page sets its own CSP with `frame-ancestors <origins>` (and `connect-src 'self'`,
   `form-action 'none'`), so only those origins can frame it; the edge's `X-Frame-Options` skips this
   path.
2. **Who may start**: with `anonymous: false` (default) the embedding site's *backend* mints a
   short-lived HMAC token with the admin token — `POST /admin/simulator/apps/{app}/embed-tokens
   {"ttlSeconds":900}` → `{token, embedPath}` — and renders the iframe with it; the token is bound to
   the app, expires (≤ 1 h), and leaves the iframe's address bar on load. With `anonymous: true`
   anyone viewing an allowed page may start one, bounded by the per-app concurrency, the per-address
   rate and the short lifetime.
3. **Viewer tier only**: an embed never gets operator commands.

The embed shows a **Run** button rather than booting on load, so a page view costs nothing until
someone asks. Its parent may script it, from its listed origin only:

```js
const sim = document.querySelector('iframe');   // src: https://server/simulator/embed/demo?token=…&mode=watch
sim.contentWindow.postMessage({target: 'compose-preview-simulator', type: 'start', mode: 'watch'}, origin);
sim.contentWindow.postMessage({target: 'compose-preview-simulator', type: 'command', id: 1,
                               cmd: 'tap', args: {text: 'TAP ME'}}, origin);
window.addEventListener('message', (e) => { /* e.data.source === 'compose-preview-simulator':
  ready, stage, lane, event, result {id, ok, result|error}, ended */ });
```

That is enough for docs that walk a reader through an app ("tap Sign in"), or a store page that
offers "try it".

![The viewer driving a phone app: taps and typed text](../evidence/simulator/viewer-phone.png)

![A paired session: the phone's tap reaches the watch over the Data Layer](../evidence/simulator/viewer-paired.png)

![A page on another origin embedding the watch and tapping it by postMessage](../evidence/simulator/embed-watch.png)

## Findings for compose-ai-tools

- A `tap` issued right after a paired boot, while the app's `getConnectedNodes()` task is still
  pending, waited the full command timeout (60 s): the CLI's settle waits on the app's pending GMS
  task. Waiting for the phone's Data Layer to list its peer first avoids it.
- `find` matches whole texts only; a substring or regex selector would help agents.
- Density: each session pays an ~85 MB CLI JVM, and each simulator JVM ~455 MB of mostly class
  metadata. A render-host `AppSimulatorLauncher` (as `DwfSimulatorLauncher` is for watch faces) would
  remove the former; an AppCDS archive of the simulator classpath could share much of the latter
  between JVMs and shorten boots.

## Test devices, responders and scripts

Three features let a session show more than an app on an empty device: fixtures, responders and
scripts. All three reuse one check: every command they send
goes through `SimulatorControlPolicy`, at a stated tier, exactly as if a client had sent it.
Nothing they carry is code, and nothing reaches the host.

### Fixtures: the devices and data a session starts with (built)

An app's `fixture` (the field of the config body `PUT /admin/simulator/apps/{app}` takes) is the
simulator's own `--state` document. Every key but `devices` is a control command, and its value is that command's arguments:
one object, or a list applied in order. A fixture written for `android-simulator --state` works
here:

```json
{
  "battery": {"level": 9},
  "bluetooth": [
    {"op": "connect", "address": "00:11:22:33:44:55", "name": "Pixel Buds", "battery": 80},
    {"op": "advertise", "address": "C0:FF:EE:00:00:01", "name": "HRM", "serviceUuids": ["180D"],
     "gatt": {"services": [{"uuid": "180D", "characteristics": [
       {"uuid": "2A37", "properties": ["read", "notify"], "value": "0048"}]}]}}
  ],
  "devices": {"watch": {"battery": {"level": 15}}}
}
```

- **What it may hold:** device state only (`SimulatorFixture.COMMANDS`). That covers Bluetooth,
  battery, location, network, permissions, notifications, the Data Layer's capabilities, time zone,
  font scale, qualifiers and the clipboard. Input and screen-reading commands are refused.
- **How it is checked:** each step is checked as an operator command. That adds `bluetooth` to the
  operator tier, with:
  - addresses, UUIDs and the `op` set checked;
  - advertising data, manufacturer data and service data as bounded maps;
  - a GATT spec's services, characteristics and properties;
  - byte values as hex, `{text}`, `{base64}` or a 0–255 array, at most 512 bytes.

  It is checked when stored, against both devices, and again when a session starts.
- **Order:** the shared sections run on each device of the session, then the device's own section
  under `devices`. A paired app's watch can carry its own headphones or battery level.
- **When it runs:** once every device reports `ready`, before a hibernated session's screens are
  restored and before the session goes live. A woken session gets the fixture again, since its new
  simulator starts with none of it.
- **If a step fails:** the session fails with `simulator_fixture_failed`, naming the step, with the
  simulator's reason redacted. This matches `--state`, which stops a launch on a failing command
  rather than starting with a silently different device.
- **Limits:** 64 steps and 64 KB.

### The on-device model sessions share (built)

An app that uses Gemini Nano through ML Kit gets the simulator's on-device model
([`docs/SIMULATOR.md`](SIMULATOR.md#on-device-model-gemini-nano)) when its fixture has a `genai` section:

```json
{"genai": {
  "status": "available",
  "rules": [
    {"match": "about (\\w+)", "reply": {"functionCalls": [{"name": "searchSessions", "arguments": {"query": "$1"}}]}},
    {"after": "searchSessions", "reply": {"text": "Try these:\n${title:3}"}}
  ]
}}
```

- **It is set before the app starts**, unlike the rest of a fixture, because an app asks once whether
  there is a model. So it holds for the whole session and every device, not under `devices`, and is at
  most 32 KB.
- **`rules` and `replies` are canned answers.** They need no model.
- **Any other prompt goes to the shared model**, when the operator named one:
  `SIM_GENAI_URL=http://nano:8080/v1` on sim-web, an OpenAI-compatible server such as
  [`simulator/nano`](../simulator/nano/README.md), which sleeps while nobody uses it. Without one it
  fails, as on a busy device (`BUSY`).
- **sim-web asks the model, not the app or its simulator.** The prompt comes as the session's `genai`
  event and the answer goes back as `genai respond`, a piece at a time, so a runner with no network
  gains no way out. The prompt is the app's, so it is rebuilt first: text, functions and function
  calls only, at most 64 KB, at most 512 tokens of answer, no pictures.
- **A fixture can't name an `endpoint`:** it is refused, since the server would call it.

### Responders: scripted answers from a test device (built)

A fixture puts a device in range, but something must play it. On the CLI that is the agent, or a
**peer**: an arbitrary process given the device's events. A peer is code the publisher chose, so
the service doesn't run one. Instead, `config.responders` (`SimulatorResponders`) is a list of
declarative rules that sim-web evaluates against the session's events:

```json
{"on": {"event": "gatt", "op": "write", "address": "C0:FF:EE:00:00:01", "characteristic": "2A39",
        "value": "01"},
 "send": [{"cmd": "bluetooth", "op": "notify", "address": "C0:FF:EE:00:00:01",
           "characteristic": "2A37", "value": "0050"}],
 "delayMs": 200}
```

- **`on`** matches an event's fields exactly. `event` is required and is `gatt` or `rfcomm`; the
  other fields are `op`, `address`, `characteristic` (a GATT event's UUID), `uuid` (an RFCOMM
  socket's service), and `value` or `valuePrefix` as bytes in any form a command takes (hex,
  `{text}`, `{base64}`, 0–255s). UUIDs match in short or 128-bit form. `valueOffset` (0–511)
  compares `value` or `valuePrefix` with the event's bytes from that offset on, past a header that
  changes with every write: a framed protocol with a length or checksum before its command word
  needs one rule per command, not one per frame.
- **`device`**, optional, limits a rule to one device's events. Its sends go to the device the
  event came from.
- **`send`** is 1–8 fixture-style steps (`{"cmd": "bluetooth", …}`, fixture commands only, no
  `device`), checked by the policy at operator level when stored and again when a session starts.
- **`delayMs`** is 0–10000. Sends run off the event thread, one firing at a time and in order per
  session; a failed send is logged and the rest go on.
- **Limits:**
  - at most 32 rules and 32 KB;
  - a session's rules fire at most 50 times per 10 seconds, so two rules can't feed each other
    forever; matches over the limit are dropped;
  - no state beyond an optional `once`.

That covers a heart-rate monitor answering a control-point write, headphones answering an HFP AT
command over RFCOMM, or a serial device echoing. Anything that needs real logic stays a CLI peer
until a jailed peer exists. A jailed peer would run in the guest beside its app, under the same
bubblewrap profile, and is not planned.

### Scripts: running a scenario against a session (built)

`POST …/sessions/{id}/scenario` (the session's secret, as for its commands) runs a scenario
against the live session and answers with the report and the snapshots. The document is the
simulator's `--scenario` format, JSON or YAML, and the runner is the CLI's own: `ScenarioRunner`
moved out of the CLI into `:simulator-scenario` (`simulator/scenario/`), which both use, so a
scenario written for `android-simulator --scenario` runs here unchanged within the limits below.

- **Every command is the caller's** (`SimulatorScenarios`): each one the runner sends goes through
  the same check as a client's command, at the session's tier. A viewer's scenario may tap, type,
  wait and read; the operator's may also set device state. A command the policy doesn't name
  (`shell`, files) fails its step, and nothing reaches the simulator.
- **Nothing touches the host:** an `include` of a file and a `state` path are refused when the
  document is parsed (only the document's own `groups` expand); `launch` and `matrix`, which start
  simulators, and `peer` and `browser` steps are refused.
- **Snapshots** are the session's own frames, written to a private temporary directory and returned
  base64 in the reply; the report carries no paths. The simulator is never asked to write a file.
- **Bounded:** 64 KB, 200 steps, 16 snapshots, a 10-second `sleep` a step, 5 minutes a run and
  never past the session's lifetime, one run at a time per session.

The reply is `{"report": …, "snapshots": {"<name>": "<base64 PNG>"}}`; `report` is the CLI's
`report.json` (schema `compose-preview-scenario-report/v1`). A failed step or expectation makes
`report.ok` false; the request still answers 200. A document the service won't run is a 400
(`simulator_scenario_invalid`), a second run while one is going a 409.

### Paired phone and watch apps

Already supported: an app with both APKs offers the `paired` mode, which runs both simulators joined
by the simulated Wearable Data Layer (the hubs on Unix sockets inside sim-run's jail). Both APKs must
share a package name. A fixture's `devices` section sets each one up on its own.

## Not done

- Jailed runs end to end (above).
- Keeping app data for PR builds and on the apksim backend, and encrypting it on disk.
- Hibernation keeps state in memory: a server restart ends every session, launches included.
- Audio, camera and sensors are whatever the simulator offers; the viewer shows the screen only.
