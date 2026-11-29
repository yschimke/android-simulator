# Plan: reusable app-testing infrastructure on the simulator

Status: in progress. This is the shared plan; sessions working on any item update its **Status**
here in the same PR as the work, and add what they learned to **Findings**.

## Why

Testing four apps end to end in the simulator (MeshCore, Cadence, Home Assistant, Confetti) showed
that most of every app's test setup was the same harness rebuilt each time, and only the devices
each app talks to were really its own:

- **Rebuilt per app**:
  - a process wrapper for `--control stdio`, and the environment (`ANDROID_HOME`, Java 21, which
    CLI build), exit codes and reports;
  - waiting for the screen to settle, and finding a label that is a node's text in one place and a
    content description in another (Compose merges a button's label into it; toolbar icons only
    have descriptions);
  - choosing between duplicate labels (a card's title and its button), and scrolling to an item;
  - telling the app's errors from Google Play services' startup noise.
- **Rebuilt per app too, but common checks**: first launch, a navigation sweep, permission
  prompts, background/foreground, process death, opening from a notification, widgets.
- **App-specific**: the devices and services the app talks to:
  - MeshCore's companion radio (BLE GATT, its protocol);
  - Cadence's OpenSwim headphones (USB storage, Bluetooth audio, an RFCOMM control channel);
  - Confetti's Google sign-in (Credential Manager plus the Firebase Auth emulator);
  - Home Assistant's server.

Those runs also found simulator gaps, now fixed:
- Kable's BLE connect: #93.
- R8-merged references to optional libraries: #93.
- The launcher's lifecycle leaking into the app: #98.
- The Firebase emulator project: #98.
- USB, removable storage and Bluetooth audio: #103.

They also found app bugs:
- MeshCore: the watch's package and the `horologist_phone` capability; message notifications.
- Cadence: a stale headphone battery level.
- Confetti: a silent sign-in failure.

The infrastructure below is meant to make the next app cost a device fixture and some scenarios,
not a harness.

## The layers

1. **In the simulator, for every app**: client libraries, device fixtures and peers, a built-in
   common-checks suite, the scenario runner, and device control from instrumentation tests.
2. **In each app's repo, by convention**: a `simulator/` directory of fixtures, peers and
   scenarios, and a CI job.
3. **Shared fixtures**: devices and services more than one app needs.

## Work items

Each item is sized for one session and one PR. **Depends** names what must land first.
**Done when** is the acceptance bar.

### T1. Client libraries (Python and Kotlin)

The control channel with the helpers above, so a test holds only its scenario.

- `clients/python/android_simulator`: `Simulator` (commands, events, `wait_for`, `tap(label,
  index)`, `scroll_to`, `wait_still`, `app_errors`, notifications, permissions) and
  `GattPeripheral`. Standard library only, Python 3.9+, unit-tested against a fake simulator
  process (`clients/python/tests`), run in CI.
- `:simulator-testing` (`ee.schimke.composeai:simulator-testing`): the same surface on
  `:simulator-launch`'s `AppSimulatorLauncher`, plus `SimulatorRule` (JUnit 4: skipped where the
  simulator cannot run; a failure leaves a screenshot and the stderr tail). Unit-tested against a
  fake `AppSimulatorSession`, with an integration test gated on `-PsimulatorTestApk`.
- `docs/TESTING.md`: how to use them.

**Depends**: nothing. **Done when**: both are merged with tests in CI, and MeshCore's
`scripts/simulator` uses the Python client instead of its own copy (T1b).
**Status**: done, #107.

### T1c. Client follow-ups from other form factors and flows

In both clients:
- **`display=` on every helper** (default 0), next to `device`. A glasses app's projected activity
  runs on the phone's second display ("Show on glasses"). Done: every UI helper takes it, `info`
  and `wait until:still` take it in the simulator, and `key` is a helper.
- **`touchpad(gesture)`** (`swipe_forward|swipe_backward|swipe_up|swipe_down|tap`): Glimmer is
  focus-driven, so a user reaches an item by swiping focus to it and tapping, not by tapping at a
  label's position.
- **A `browser` helper** for every mode (`--browser device|script|host|none`, #105, #112, #113):
  wait for `browser` `op: open`; in `script` answer with a redirect URL or cancel; in `host` fill,
  click and wait on the page (the CLI's `browser` command); in `device` the page is on the device,
  so `tap` / `text` / `wait_for` reach its fields (#113 exposes them with `resourceId` = the
  element id and the label as `desc` / `hint`); and say whether a browser is available at all
  (`browser` answers `available: false` when no Chromium starts). The Kotlin client's
  `Simulator.start` also needs a `browser` option: today it launches through `AppSimulatorLauncher`,
  which sets no `composeai.simulator.browser`, so a Kotlin test can't reach a Custom Tab's page.
- **`type_text(replace=True)`**: replace a pre-filled field (Terrazzo's URL field) without sending
  Ctrl+A and DEL first. This needs a `text` command option in the simulator.
- **An `RfcommPeer`** like `GattPeripheral`, for T4's sockets.

**Depends**: T1. **Done when**: each has a client test and is used by one app's scenario.
**Status**: done in this item's PR (`display=` and `touchpad` landed earlier). What was built, in
both clients:

- **`Browser`** (`sim.browser()`): `state`, `mode`, `available(start=…)` with its `reason`,
  `wait_open` / `wait_navigate` / `wait_return` / `wait_closed`, `answer` and `cancel` (`script`),
  and `fill`, `click`, `wait`, `eval`, `screenshot` and `close`, which go to the CLI's `browser`
  command in `host` mode and tap and type into the page's nodes in `device` mode (`#id` and
  `text=Label` select alike in both). The simulator's device `browser` command takes `start`, so a
  test learns whether there is a Chromium before the first link. `Simulator(browser=…)` in Python
  and `Simulator.start(browser = …)` in Kotlin set the mode; the Kotlin client takes `device`,
  `script` and `none` (`host` needs the CLI).
- **`type_text(replace=True)`** / `typeText(replace = true)`: the `text` command's `replace`. A
  `TextView` is cleared through its `Editable`; anything else (a Compose field, the device browser's
  page) gets Ctrl+A, then Delete, then the text, a frame (50 ms) apart.
- **`RfcommPeer`**: `connect` (bonded, `uuids` offered, `profiles`, `battery`), `on_data` answering
  each write in order on its socket, `send`, `close`, `wait_open`, `wait_closed`, `writes`, and the
  open `sockets`.

Tests: `clients/python/tests/test_browser.py` (each mode, `replace`, `RfcommPeer`) and
`SimulatorTest` (the same against the fake session), `DeviceBrowserTest` for `start`. Against real
apps:

- Cadence 0.1.41, an `RfcommPeer` headset offering `0xFEF0`: the probe verifies it, MP3 and the
  Vocal EQ each round-trip on a socket of their own, from Python and from Kotlin
  (`SimulatorIntegrationTest.anOpenSwimHeadsetAnswersOverRfcomm`).
- Terrazzo 0.1.107: `type_text("http://127.0.0.1:8123", replace=True)` replaces the pre-filled
  `http://homeassistant:8123` (the old script sent `MOVE_END` and 30 Deletes). Then Connect opens the
  authorize page in each mode: `script` (cancelled: "Login failed: User cancelled flow", also from
  Kotlin, `BrowserIntegrationTest`), and `device` and `host` against a stand-in login page on the
  host, where `fill("#username", …)`, `fill("#password", …)` and `click("text=Log in")` hand
  `rcha://auth-callback?code=code-restore&state=…` back and the app posts that code to
  `/auth/token`.

Not done: a Kotlin `device`-mode run against a real app (the Python one covers the simulator side,
and the Kotlin client sets the same property), and a scenario in an app's own repository.

### T1b. MeshCore on the Python client

Replace `scripts/simulator/simdrive.py` with `android_simulator`, and the radio's Bluetooth
plumbing with `GattPeripheral`, keeping only its protocol. **Depends**: T1 merged.
**Done when**: `pair_companion_test.py --pair` passes 22/22 on the client (verified locally on the
T1 branch). **Status**: in review, yschimke/meshcore-mobile#867.

### T2. Device fixture files

One format for "what is in range or plugged in", loaded at launch (`--devices <file.yaml|json>`) and
by the clients, so a manual run, a scenario and a test start from the same setup.

- Covers BLE peripherals (`advertise` spec), Bluetooth audio devices (`connect`), USB devices and
  their storage (`attach`), network, battery, location, saved credentials and accounts.
- Applied in order at startup through the same commands the control channel has.
- Documented with a JSON Schema in `docs/`.

- **Services, not only devices.** An app's "device" may be a server: Home Assistant (a container,
  plus onboarding of owner, `core_config` and `analytics`), or Confetti's Firebase emulator. A
  fixture can name a service with its start, readiness and setup steps, or point at a peer that
  runs one.
- **The browser mode** (`--browser device|script|host|none`) is settable from a fixture
  (`launch: { browser: … }`, #117); an explicit flag still wins, and unset, the launch's default
  applies (`device` for a driven launch, `none` for unattended runs and `--desktop`, #113).

**Depends**: nothing. **Done when**: `--devices` applies a file covering each kind; documented;
tested in `:simulator-host` or `:simulator-cli`.
**Status**: done in this item's PR, as `--state` rather than a new `--devices`. `--state` already
existed, and it was most of this item: a file of control-channel sections (so `bluetooth`,
`usb`, `battery`, `network`, `location`, `auth` and the rest are each a device kind), with
`include`, per-`devices` sections and layering. This item added:

- `launch`: the flags a setup needs, `browser` among them. The command line wins.
- `services`: started before the simulator, waited for on a URL or port, set up, and stopped
  after it. One that already answers is reused.
- `Simulator(state=[...])` in the Python client.
- `docs/schema/android-simulator-state.schema.json`.

Against Cadence 0.1.41, one file includes a pool fixture and adds a local feed server and
`launcher: true`. With it, the OpenSwim Pro is connected (A2DP/HFP, 70%) and the SWIM PRO drive
is mounted at launch, with the battery at 40% and the home screen up. The server is up and set
up before the app starts, and gone once the simulator exits. The Kotlin client doesn't take
fixtures yet: it launches without the CLI, which resolves them (a follow-up, with T7).

### T3. Peers: device behaviour as processes

A device that has to answer the app (a radio's protocol, a headphones' RFCOMM commands) is a
**peer**: a process the simulator starts, which receives that device's events (`gatt` writes,
RFCOMM bytes) on stdin and replies with commands on stdout, in the control channel's JSON lines.

- A fixture names its peer (`peer: ["python3", "peers/meshcore_radio.py", "devices/x.json"]`).
- The simulator starts and stops it, and routes only its device's events to it.
- Peers are then reusable from manual runs, the scenario runner and both clients.

**Peers are for hardware**, where no real instance can run in CI: a radio, headphones, a sensor.
Where a real instance can run, the fixture starts that, not a fake.
- **Home Assistant:** a pinned `ghcr.io/home-assistant/home-assistant` image with a checked-in
  minimal `configuration.yaml`, onboarded through HA's own REST API, with entities from its own
  configuration or integrations (`demo`, `template`, `input_*`), like Terrazzo's
  `HomeAssistantContainer` and `deploy/demo-ha`.
- **No fakes for services:** no fake HA API, no recorded WebSocket replies. The real instance
  caught things a fake would have hidden: PKCE (`code_challenge` through the login flow), HA's
  IndieAuth fetch of the app's `client_id` page, and the restored phone reusing the same refresh
  token.
- **The one test-only piece:** serve the repo's own `docs/terrazzo-auth/index.html` where HA can
  fetch it, since `github.io` isn't reachable from a sandboxed container. Don't patch HA.

The simulator only wires the app to the instance: the `10.0.2.2` alias, the browser modes,
backup and restore.

**Depends**: T2. **Done when**: the MeshCore radio runs as a peer from a fixture, and a manual run
(`android-simulator app.apk --devices meshcore.yaml`) pairs with it.
**Status**: done in this item's PR, with the MeshCore side in yschimke/meshcore-mobile (its
`scripts/simulator/fixtures/companion.yaml`). What was built:

- **The `peer` command**, so a fixture's `peer` section is one more command section, with `dir`
  resolved against its file. A peer is started in the simulator's JVM, with or without
  `--control`. It gets the events for its `addresses` (or the names in `events`) on stdin. Its
  stdout lines run as commands on the main thread, and the replies go back to it alone. It is
  ended, with what it started, on `stop` or exit.
- **`Simulator.peer()`** in the Python client, so `GattPeripheral` and a device's protocol code
  run unchanged as a peer.

Against MeshCore's debug build, `--state fixtures/companion.yaml` with nothing played by the test
pairs end to end: the scan lists MeshCore-SIM1, Connect completes the handshake to SimNode's
screen, and contacts, the room, the repeater and the queued inbox message sync from the peer. The
real Home Assistant instance is T2's `services` (a fixture starting the container) and T8's
shared fixture. A Kotlin peer API is left to a follow-up; `RfcommPeer` landed with T1c.

### T4. RFCOMM sockets (classic Bluetooth control channels)

`BluetoothDevice.createRfcommSocketToServiceRecord(uuid).connect()` to a connected device, with
the bytes the app writes as `rfcomm` events and the test (or a peer) answering with `bluetooth
rfcomm` writes. Robolectric's `ShadowBluetoothSocket` has piped streams to build on.

**Depends**: nothing (#103 has the audio connection). **Done when**: Cadence's OpenSwim probe and a
volume or EQ command round-trip against a test-played device, documented in `SIMULATOR.md`.
**Status**: done, #109 (writes off the main thread: #114). Against Cadence 0.1.41, a renamed headset offering `0xFEF0` is
probed and verified over RFCOMM; switching to MP3 and choosing the Vocal EQ each round-trip; each
socket reports `open`, `write` and `close`. The clients' `RfcommPeer` (T1c) plays it.

### T5. `android-simulator check`: the common-checks suite

Runs against any APK with no configuration and writes JUnit XML and screenshots:

- the first frame, with no app errors;
- a navigation sweep: each clickable label on the first screen opens without an error and Back
  returns;
- re-creating and killing the app, and checking that state survives;
- denying each runtime permission the app requests;
- offline mode;
- dark theme, 2× font and right-to-left screenshots;
- every posted notification has a channel, and tapping it opens the app;
- the widgets render;
- an intent nothing handles is reported.

Additions from other sessions:
- **Form-factor aware navigation:**
  - on `glimmer`, sweep with touchpad swipes and taps, not taps by label;
  - for a phone app with a projected activity, also cover the projected display after "Show on
    glasses";
  - on `xr`, stay in Home Space: `requestFullSpace()` answers `Unsupported` in the simulator, and
    that isn't an app error.
- **Ignored permission requests:** report a request the platform ignores (FINE without COARSE,
  say). The `permissions` event already reports it, `by: "ignored"` with a reason; this found
  Confetti's car permission bug.
- **Grants survive a restart:** runtime grants survive `restart` (#108).
- **Backup and restore** (a Play requirement from April 2027, zero-tap sign-in restoration), with
  `backup` / `restore` / `restoreCredential` from #78:
  - `backup` (cloud, with a screen lock), then `restore`: the first frame has no app errors;
  - if the app created a Restore Credential, the restored first launch must call `get` (Play's
    "restore key retrieval"); report it when it doesn't;
  - `transport: reinstall` must not come back signed in silently.

- **Links and sign-in pages:** unattended runs default to `--browser none` (#113), so the suite
  asks for `device` when a Chromium is available and checks that an http(s) link or Custom Tab the
  app opens loads without an error page and that Back or close returns to the app; reported as
  skipped, not failed, without a Chromium.

**Depends**: T1 (Kotlin, for the implementation). **Done when**: it runs in CI for one sample APK
and reports at least one real finding class from the four apps.
**Status**: in review in this item's PR.

- **The suite:** `CommonChecks` in `:simulator-testing`, `android-simulator check` in the CLI. It
  has firstFrame, navigation, recreate, darkTheme, fontScale, rightToLeft, offline, notifications,
  unhandledIntents, ignoredPermissions and deniedPermissions, with JUnit XML and a screenshot per
  step.
- **The launch:** `CliSession`, a Kotlin session over the CLI itself, launches the app, so
  `--state` fixtures and every launch option apply. This also closes T2's Kotlin gap.
- **CI:** a `common-checks` job runs it on `samples/adaptive`.
- **Against the four apps:**
  - **Cadence:** passes.
  - **Terrazzo:** passes.
  - **MeshCore:** the navigation sweep found a real bug. Back on the BLE scan tab, with no radio
    ever connected, opens a "Disconnecting / Connecting… Waiting for the radio to respond" screen.

Left out:
- the killed-process check (`kill`, then a start from saved state);
- the widget, ignored-intent-dialog and backup/restore checks;
- the form-factor-aware sweep (`glimmer` touchpad, the projected display, `xr` Home Space);
- the links/sign-in page check.

### T6. Scenario runner for phone apps

The scenario runner (`--scenario`) is watch-face shaped today. For phone apps it needs:
- assertions that don't fetch `watchface status`;
- `waitFor` steps for a label or an event;
- the label rules of T1;
- a `browser` step for each mode (answer an OAuth page with its redirect URL in `script`; fill and
  click in `host`; taps and text in `device`). A scenario runs with `--browser none` unless it or
  its fixture asks for a mode (#113);
- reusable step groups (`include`);
- a matrix (device × locale × font scale × theme).

**Depends**: T1's label rules (shared). **Done when**: MeshCore's pairing flow is expressible as a
scenario plus its peer (T3).
**Status**: done (this PR). `tap` / `waitFor` / `expect: shown` on labels, `waitFor` events,
`browser` (`script` / `host` / `device`; `--browser host` now takes a one-app `--scenario`),
`include` with `groups`, `state` / `launch` / `browser` setup keys, and `matrix` (one launch per
cell). `samples/scenarios/meshcore/pair_companion.yaml` with MeshCore's `companion.yaml` fixture
and its radio peer passes against the debug APK (scan, connect, `SimNode`, `Alice`); a
`theme × locale × fontScale` matrix, `host` and `device` browser steps also ran for real.
Still to do: moving the scenario into meshcore-mobile's `scripts/simulator/` (T9); `script`-mode
`browser` steps are unit-tested only (no app here opens a sign-in page).

### T7. Device control from instrumentation tests

A `SimulatorDevice` rule for `androidTest` suites run on the simulator (Gradle Managed Device or
`--android-test`): `device.usb.attach(…)`, `device.bluetooth.connect(…)` from inside the test, over
a channel the simulator gives the instrumentation process.

The rule also takes the browser mode: `--android-test` runs default to `--browser none` (#113), so
a UI test that signs in through a Custom Tab asks for `device`.

**Depends**: nothing. **Done when**: a Compose UI test in `samples/` attaches a USB device mid-test
and asserts on the UI.
**Status**: done in this item's PR. `:simulator-device` (`ee.schimke.composeai:simulator-device`,
package `ee.schimke.simulator.device`) is a plain JVM library the test APK bundles, with
`SimulatorDevice`: `usb`, `bluetooth`, `command(cmd, args)` and `shell(line)`.
- **The channel**: the instrumentation runs in the simulator's JVM, so it is an in-process call.
  `SimulatorHooks.command(json)` (core) runs a command on the main thread through `Session.run`,
  as a `--control` line runs, and answers `{"ok", "result" | "error"}` as JSON text. The rule finds
  it by reflection, so only strings cross between the test's classes and the simulator's, and the
  library depends on nothing of the simulator's. `org.json` is `compileOnly`: the platform's.
  Nothing settles after a command (`wait` and `quit` are refused); the test waits with Compose's
  `waitUntil`. Events don't reach the test; it reads `status()`. Other options were weighed and not
  taken: `UiAutomation.executeShellCommand` with a JSON line (needs android.jar to compile against
  and overloads the adb shell translation), or a socket (a second protocol for one process).
- **Isolation**: the rule detaches USB devices and removes Bluetooth devices it added after each
  test (every test shares one simulator), unbonding what `connect` bonded first (`remove` leaves
  a bonded device in `getBondedDevices()`), and skips off the simulator.
- **The browser**: the mode is fixed when the simulator starts (`ScriptBrowser` / `DeviceBrowser`
  are installed in `Session`'s constructor), so it can't change mid-run. `SimulatorDevice(browser =
  "device")` declares what a test needs and fails it, naming `--browser device`, in a run with
  another mode; the run passes the flag (`--instrument … --browser device`).
- **The sample**: `samples/usb`, a Compose app listing `UsbManager.getDeviceList()` on
  `USB_DEVICE_ATTACHED` / `DETACHED`, whose `UsbAttachTest` (2 tests) attaches mid-test and asserts
  on the UI; it passes with `--instrument --sdk 36` and runs in CI after the unit tests.
- **Not done**: a Gradle Managed Device taking the browser mode (the managed device is
  compose-ai-tools' plugin, not this repo's); `--android-test` runs the same `InstrumentationRun`
  and was not run separately.

### T8. Shared fixtures

Fixtures (T2) and peers (T3) more than one app uses, in `fixtures/`:
- Google sign-in: a Credential Manager answer plus the Firebase Auth emulator;
- a paired watch over the Data Layer;
- "headphones": USB storage plus Bluetooth audio, and the RFCOMM channel once T4 exists;
- a Nordic UART serial device;
- OAuth sign-in through a Custom Tab (AppAuth): the browser modes (`--browser script` and `host`,
  #105 and #112; `device`, #113), the same shape for Home Assistant, Nextcloud, Immich and others;
- a Home Assistant test instance (T3's service fixture).

**Depends**: T2, T3. **Done when**: two apps use one fixture unchanged.
**Status**: done in this item's PR. `fixtures/` (with a README) has:

- `headphones.yaml`: an "OpenSwim Pro" headset on A2DP/HFP, its `0xFEF0` RFCOMM channel played by
  `peers/openswim_headset.py`, and the SWIM PRO drive on USB;
- `nordic-uart.yaml`: a NUS loopback, `peers/nus_serial.py`;
- `paired-watch.yaml`: `--data-layer agent` with the watch connected from the start, and
  `peers/watch_node.py` logging what the app sends it;
- `google-signin.yaml`: the device's Google account, Credential Manager on `auto`, and the
  Firebase Auth emulator started as a service (`demo-simulator`);
- `oauth/script.yaml`, `host.yaml`, `device.yaml`: the browser modes. In `script`,
  `peers/oauth_browser.py` signs in to Home Assistant through its login flow API (PKCE
  included) and declines any other server's request (`error=access_denied`);
- `home-assistant/instance.yaml` (`ghcr.io/home-assistant/home-assistant:2026.11.1`, a minimal
  `configuration.yaml`, onboarded by `onboard.py`) and `sign-in.yaml` (it plus `oauth/script.yaml`).

`test_fixtures.py` validates each against the schema and tests the peers' protocol code;
`SharedFixturesTest` resolves each, alone and included from another directory. Verified
against real apps, each fixture unchanged:

- **`paired-watch.yaml`, two apps:** MeshCore's debug build and Terrazzo's (`:app:assembleDebug`)
  each see the watch connected. Each sends it its hello (`horologist_phone`,
  `data_layer_app_helper_device_phone`), and Terrazzo its `/wear/settings` data item, logged by
  the peer.
- **`headphones.yaml`:** Cadence 0.1.41 shows the headset (70%) under Bluetooth controls. Switching
  to MP3 (`0x25`) and the Vocal EQ (`0x0E`) each round-trip through the peer, with no app
  errors. MeshCore launches with it unchanged too (the headset, the drive and the peer are
  there), but it has no use for either.
- **`home-assistant/sign-in.yaml`, Terrazzo 0.1.107:** the container starts, is onboarded and
  answers. Terrazzo's AppAuth request (with PKCE) reaches the peer, and HA refuses it ("Invalid
  redirect URI": its IndieAuth fetch of Terrazzo's `github.io` `client_id` page can't leave the
  container), so the app gets `access_denied` through `RedirectUriReceiverActivity`. The container
  is stopped at exit. The peer's sign-in itself, with a `client_id` on HA's own host, gets a real
  code, which the token exchange (with the `code_verifier`) turns into tokens.
- **`google-signin.yaml`, Confetti:** the emulator starts. Credential Manager answers Confetti's
  Sign in with Google with the fixture's account, and `authListUsers` lists it with a
  `google.com` provider. Confetti's own backend then rejects the emulator's token, already listed
  in the Findings.

Not verified with an app: `nordic-uart.yaml`. The peer advertises, but MeshCore's scan only
lists its own radios, and no other app here speaks NUS. The `host` and `device` OAuth fixtures
are only the browser flag.

### T9. Per-app adoption

For each app (MeshCore, Cadence, Confetti, Home Assistant):
- a `simulator/` directory of fixtures and scenarios;
- `android-simulator check` plus its scenarios in CI, uploading the report.

App-specific scenarios:
- **Terrazzo:** sign in → backup → restore → zero-tap, on a real Home Assistant instance and
  `--browser host` (or `script`): in review, homeassistant-remotecompose#1827 (`simulator/`, on
  `android_simulator`, with a reinstall control), green in CI on a stock runner. It can replace
  `:app-container-tests`' `BackupRestoreTest`, which needs an emulator plus Docker; CI has no KVM.
- **Home Assistant Companion (home-assistant/android):** its frontend in the WebView against the
  same real instance: onboarding and sign-in in the WebView, the external bus (`externalApp` V1)
  authenticating, the dashboard loading. Runs with T10 as
  `docs/design/evidence/webview/ha_companion_e2e.py`, locally; CI needs the minimal APK built
  (it fetches `:microwakeword`'s native sources) and Docker.
- **Confetti car:** the permission, the conference map list, a detail, then "Navigate to…".
  Assert on the `car` event (`op: "startCarApp"`, `handled: "navigation"`) and the map's `desc`.

**Depends**: T1, then T2–T5 as they land. **Done when**: each app's CI runs it on pull requests.

### T10. WebView backed by host Chromium

The simulator has no WebView: Robolectric's `WebView` loads and draws nothing, so an app whose UI
is a web page (Home Assistant Companion's frontend, a hybrid app, an in-app sign-in or help page)
shows a blank view. #113's device browser already drives a host Chromium tab per page over the
DevTools protocol, paints its frames into a view and forwards touches and text; a WebView is the
same engine inside the app's own view:

- one Chromium tab per `WebView`, sized to the view's layout, painted into it, input forwarded;
- `loadUrl` / `loadData` / `loadDataWithBaseURL`, history, `reload`, `stopLoading`;
- `evaluateJavascript` (`Runtime.evaluate`, the callback on the main thread);
- `addJavascriptInterface` (an injected object whose methods call back through
  `Runtime.addBinding`). Methods returning `void` are asynchronous and map directly; a method
  returning a value needs a synchronous round trip (for example a synchronous XHR answered through
  `Fetch`) and comes second;
- `WebViewClient`: `shouldOverrideUrlLoading` (the device browser's navigation interception),
  `onPageStarted` / `onPageFinished`, errors, `shouldInterceptRequest` and
  `file:///android_asset/` (through `Fetch`);
- `WebChromeClient`: console messages, `alert` / `confirm` / `prompt`, title, progress;
- `CookieManager` and `WebSettings` (user agent, JavaScript, DOM storage, zoom);
- `hierarchy` / `tap` / `text` reach the page as they do in the device browser;
- androidx.webkit's `WebViewFeature` reports what is supported, so an app falls back cleanly
  (Home Assistant's V2 bridge, `addWebMessageListener`, falls back to V1).

Reuse #113's `ChromiumTab` / `WebSurface`, on T11's one launcher and DevTools client.

**Policy**: the WebView is independent of `--browser` and shares only the engine (T11's launcher
and client). `--webview chromium` is the default for every launch kind (a driven launch, the
unattended `--instrument` / `--android-test` / `--scenario`, the Kotlin client's
`AppSimulatorLauncher`) wherever a Chromium is found; without one, a `webview` event `op: error`
says so once and WebViews stay blank, as Robolectric's. `--webview none` (`AppSimulatorLaunch.webview`,
a fixture's `launch.webview`) keeps Robolectric's WebView and starts no Chromium, for runs that must
not start a browser.

**Depends**: #113, T11. **Done when**: Home Assistant Companion (home-assistant/android, minimal
flavor) loads its frontend in the simulator against a real Home Assistant instance, its external
bus authenticates, and it is signed in, with a test that runs in CI.

**Status**: done in this item's PR. The framework's own `WebView` runs with a `WebViewProvider` of
the simulator's (a proxy of the hidden interface, installed by `SimulatorShadowWebView` in place of
Robolectric's shadow), so subclasses and Compose's `AndroidView` reach it; `WebViewFactory` gets a
factory of the simulator's for the statics, `CookieManager` and the WebView package. Each WebView is
a `WebViewTab`, a target of T11's Chromium in a browser context the app's WebViews share. Covered:
rendering into the view (screencast while attached and shown), touch, keys and text, the page's
elements as accessibility nodes (`hierarchy` / `tap` / `text`); `loadUrl` with headers, `postUrl`,
`loadData`, `loadDataWithBaseURL`, history, `reload`, `stopLoading`, `file:///android_asset/` and
`android_res` (a stand-in origin served through `Fetch`, as Fetch cannot pause `file:` loads);
`evaluateJavascript`; `addJavascriptInterface` with void methods (`Runtime.addBinding`) and
value-returning ones (a synchronous XHR answered by `Fetch.fulfillRequest`); `WebViewClient`
(`shouldOverrideUrlLoading` both overloads, for the page's own main-frame navigations and app
schemes; `onPageStarted` / `onPageFinished` / `doUpdateVisitedHistory` / `onLoadResource` /
`onReceivedError` / `onReceivedHttpError`; `shouldInterceptRequest`); `WebChromeClient` (console,
alert / confirm / prompt / beforeunload, title, progress); `CookieManager`; `WebSettings` (user
agent, JavaScript, text zoom); `WebViewFeature` reporting the support-library features unsupported;
a WebView dropped without `destroy()` collected with its page. `--webview none` per the policy.
`webview` events (`open`, `navigate`, `loaded`, `title`, `override`, `bridge`, `console`, `dialog`,
`error`, `crashed`, `closed`) and a `webview` command (`tabs`, `eval`).

Verified end to end with Home Assistant Companion `:app:assembleMinimalDebug` against the pinned
Home Assistant (2026.11.3) in Docker: the onboarding WebView shows HA's login page, signing in there
reaches the app's `shouldOverrideUrlLoading` (`homeassistant://auth-callback?code=…`; HA's
`indieauth.py` special-cases that client id, so nothing is fetched), the frontend's external bus
calls `externalApp.getExternalAuth` / `externalBus`, the app answers through `evaluateJavascript`,
and the owner's dashboard loads (`docs/design/evidence/webview/`). Tests: `WebViewTabTest` (real
Chromium, skipped without one), `SimulatorShadowWebViewTest` and `WebViewLifecycleTest` (Robolectric
with real Chromium, skipped without one), `InertWebViewTest`, and the flag's `WebViewModeTest`s. The
Companion run itself is not in CI: it needs the APK (whose `:microwakeword` fetches native sources
from GitHub archives at build time) and Docker.

Not covered: `postWebMessage`, `createWebMessageChannel` and `addWebMessageListener` (the first two
are framework APIs androidx reports supported by API level; they do nothing here); `onShowFileChooser`,
`onPermissionRequest`, `onGeolocationPermissionsShowPrompt`, `onReceivedHttpAuthRequest`,
`onReceivedSslError`, `onShowCustomView` and downloads (`DownloadListener`) are never called;
pinch zoom and multi-touch (a touch is a mouse click or wheel); DOM storage is always on; cookies
and storage last as long as the simulator's Chromium, not across a restart; a page loaded from an
asset sees `https://android-asset.invalid` as its origin. With cookies refused
(`setAcceptCookie(false)`), a server's `Set-Cookie` is stored by Chromium before DevTools sees the
response and cleared after it, so a request in between can carry it: the redirect that response
leads to, and subresource requests the page makes in parallel. Full enforcement would need every
request intercepted while cookies are refused, to strip its `Cookie` header. Settings recorded but not
enforced: `useWideViewPort` / `loadWithOverviewMode` (pages lay out as mobile Chrome's, 980 px
without a viewport tag), `loadsImagesAutomatically` / `blockNetworkImage`,
`mediaPlaybackRequiresUserGesture`, `supportMultipleWindows` (a `window.open` opens a page of the
context the app never sees, and `onCreateWindow` is not called); no favicon (`getFavicon`,
`onReceivedIcon`).

### T11. One Chromium launcher and DevTools client

The browser modes grew two of each: the CLI's `HostChromium` and `browser/Cdp.kt` (`--browser host`,
#105, #112) and core's `Chromium` and `Cdp.java` (`--browser device`, #113). They have drifted
already: #112's runner sandbox rule had to be copied into #113, and they find a Chromium in a
different order (core also reads `-Dcomposeai.simulator.chromium`, `$CHROME_PATH`,
`/opt/pw-browsers` and `chrome-headless-shell`; the CLI also reads Playwright's cache). Make one of
each, in a module both the CLI and the simulator JVM can use:

- **Discovery**, one order, documented: `$COMPOSE_PREVIEW_CHROMIUM` (and the system property),
  `$CHROME_PATH`, the Chromium family on `PATH`, macOS `/Applications`, Playwright's caches
  (`$PLAYWRIGHT_BROWSERS_PATH`, `~/.cache/ms-playwright`, `/opt/pw-browsers`), and
  `chrome-headless-shell` where it is the only one, or first for a headless launch (it needs
  about 40% less memory).
- **Launch**: the temporary profile, `--remote-debugging-port=0` read from `DevToolsActivePort`,
  the `10.0.2.2` host alias, headless when there is no window, the environment without
  `LD_LIBRARY_PATH` / `LD_PRELOAD`, one sandbox rule (root, or
  `kernel.apparmor_restrict_unprivileged_userns=1`, plus one retry without the sandbox when it
  exits blaming it), and a failure that carries Chromium's log tail.
- **The DevTools client**: one JDK-WebSocket client (sessions, events, timeouts), with the lesson
  of #118 built in: no lock a caller holds while waiting on a reply is one the receiver thread
  needs.
- **External schemes**: one way to stop a navigation to a non-web URL before a full Chromium shows
  its (invisible) external-protocol dialog, which leaves the tab taking no input; #113 does this
  in the page, `--browser host` does not yet.
- The `browser` command's events and `browser` state the same in `host` and `device` where they
  mean the same thing (`tab` and `id` today).

**Depends**: nothing. **Done when**: `--browser host`, `--browser device` and their tests run on the
one launcher and client, the duplicates are gone, and `host` no longer leaves a tab stuck on the
external-protocol dialog.

**Status**: done in this item's PR. `:simulator-chromium`, plain Java on the JDK and a
compile-only `org.json` (android-all's in the simulator's sandbox, `org.json:json` in the CLI),
holds `ChromiumFinder` (the order above, documented in SIMULATOR.md's
[Chromium](../SIMULATOR.md#chromium)), `Chromium` (the launch), `Cdp` (the client: its socket
thread only completes answers and queues events, which a thread of their own delivers, so no
caller's lock can hold up an answer; `CdpTest` proves it without a Chromium) and
`ExternalNavigations` (#113's guard, now `host`'s too). `:simulator-core` has it as an `api`
dependency, so it reaches `lib-simulator/`; the CLI depends on it directly. `ChromiumTab` stays in
core with its shape. Pages are `tab` in every mode (script mode keeps `id`, which `answer` names;
device state keeps `pages` beside `tabs`), `return` has `ok` and `closed` has `returned` in both
`host` and `device`. A lesson on the way: a DevTools listener must not wait for an answer, since
Chromium holds a page's answers while that page's `Fetch.requestPaused` waits for the listener
(the CLI's popup attach did, for 30 s).

### T12. Digital Asset Links for credentials: report, enforce or off

Credential Manager ties a WebAuthn credential to a domain (`rp.id`) through that domain's
`/.well-known/assetlinks.json`, which must name the app's package and signing-certificate SHA-256
with `delegate_permission/common.get_login_creds`. The simulator signs a Restore Credential's
assertion with the app's real origin (`android:apk-key-hash:` of the APK's actual certificate, so a
debug build has its debug key's), but never reads asset links: Terrazzo's `rp.id`
(`yschimke.github.io`) works here whatever that site serves. Whether Play services checks asset
links for Restore Credentials is not confirmed (#1595, #1636); for passkeys it does.

- **`report`** (the default): on `create`, fetch `https://<rp.id>/.well-known/assetlinks.json`, or
  the copy a fixture supplies (offline CI), and check it for the app's package and the APK's
  signing-certificate fingerprint. The result goes in `restoreCredential` state and an event
  (`assetLinks: {checked, ok, reason, fingerprint}`); the call is not failed. A test can assert on
  it, and an app's open risk shows on every run.
- **`enforce`**: a failed check fails `create` as a phone's would, for passkeys if they are added,
  and for Restore Credentials once Google's behaviour is confirmed.
- **`off`**: today's behaviour.
- **Debug builds**: the report names the fingerprint that would have to be listed (debug or
  release), so an app knows what to publish for the build under test.
- The mode is a flag (`--asset-links report|enforce|off`), settable from a fixture and the Kotlin
  client like `--browser` and `--webview`.

**Depends**: nothing. **Done when**: Terrazzo's zero-tap test reports its asset-links result in
`report` mode (today: not listed), a test covers a listed debug fingerprint, an unlisted one and an
offline fixture copy, and `enforce` fails `create` with the error a phone gives.

**Status**: done in this item's PR. `--asset-links report|enforce|off` (default `report`), and
`--asset-links-file host=path`; both settable from a fixture's `launch`, the Kotlin client's
`Simulator.start(assetLinks = …)` and `SimulatorJvm.PROPERTY_ASSET_LINKS`. A fixture's
`restoreCredential` section (`assetLinks: {<rp.id>: [statements]}`) is the offline copy. The
simulator JVM fetches the file, over the app's own (gated) network, on a thread of its own; the
`restoreCredential` command waits for a check in flight, so a state read after the app's call sees
it. `get_login_creds` or `handle_all_urls` passes. `enforce` fails with Play services'
`RESTORE_CREDENTIAL_FIDO_FAILURE` (40202), "The incoming request cannot be validated": the one
status androidx.credentials (1.6.0) maps to a DOM error for this call,
`CreateRestoreCredentialDomException(DataError)`. The result is in each key's state, under
`assetLinks.last`, as a history entry `op: assetLinks` before the `create` entry (which keeps its
shape, so tests that compare it whole still pass), and a `restoreCredential` event. Terrazzo's
zero-tap test passes unchanged in `report`; see Findings for what it reports.

## Conventions for sessions picking up an item

- **One item per PR.** Update its **Status** here in the same PR, and add **Findings** for
  simulator gaps or app bugs that turn up.
- **Branches and commits**: `agent/...` branches; Conventional Commit titles; no AI co-author
  trailers or agent identities (see AGENTS.md). A rebase that rewrites the committer to the
  sandbox's default identity fails the attribution check, so set `git config user.name/email` to
  the repo's human identity before rebasing.
- **Checks**:
  - `./gradlew ktfmtCheckAll check`;
  - `python3 -m unittest discover -s clients/python/tests -p 'test_*.py'`.

  In a cloud sandbox, `SandboxTest > auto falls back…` fails because bubblewrap can't run there.
  It is not a regression.
- **Browser runs** (`--browser device`, the default for a driven launch, and `host`) need a
  Chromium: `$COMPOSE_PREVIEW_CHROMIUM`, else the discovery order of T11. On GitHub's Ubuntu
  runners it runs without its sandbox (unprivileged user namespaces are restricted). A browser
  test skips without a Chromium and waits longer than Chromium's own 30 s start budget (#115).
  `--browser none` keeps a run from starting one, for reproducibility. The two clients differ:
  the Python client runs the CLI with `--control stdio`, a driven launch, so a Python test gets
  `device` (and starts a Chromium when one is installed) unless it passes `--browser none` or sets
  it in its fixture; the Kotlin client's `Simulator.start` uses `AppSimulatorLauncher` in-process,
  which sets no browser mode, so a Kotlin test gets the handoff (`none`) unless it passes
  `Simulator.start(browser = "device")` (or `script`; T1c). `--webview` is separate: a WebView
  is Chromium's wherever one is found, for every client and launch kind (T10's policy);
  `--webview none` (or `AppSimulatorLaunch.webview`, or a fixture's `launch.webview`) keeps a
  run from starting one through a WebView.
- **Memory in an agent's cloud session** (16 GB, 4 CPUs, often shared with subagents): the
  build daemons, not the simulator, run it out of memory. A zero-tap run peaks at about 1.6 GB
  (simulator JVM 830 MB, CLI 145 MB, Chromium 373 MB, Home Assistant 262 MB); two Gradle and two
  Kotlin daemons held 9.2 GB beside it, and the kernel killed a 2.5 GB JVM and Chromium.
  - Build with `--max-workers=2`.
  - This repo compiles Kotlin inside the Gradle daemon (`kotlin.compiler.execution.strategy`):
    one JVM per checkout, not two. Another repo's checkout still starts its own daemons, and each
    Gradle version its own: `./gradlew --stop` before moving to another repo.
  - A user-level `org.gradle.jvmargs` in `~/.gradle/gradle.properties` (a sandbox's setup script
    that adds a trust store this way) replaces this repo's, and with it the daemon's `-Xmx`. Put
    the trust store in `systemProp.javax.net.ssl.trustStore` there instead.
  - A headless browser run takes `chrome-headless-shell` when it is installed (T11's finder):
    232 MB against 373 MB for the same sign-in.
  - Leave the simulator JVM's collector alone: its periodic G1 collection keeps an animating
    app's native graphics memory flat (`SimulatorJvm.JVM_ARGS`). Serial GC saved 6% on a short
    sign-in and has no periodic collection, and a lower `-Xmx` doesn't lower its footprint (the
    heap commits about 380 MB whatever the cap).
- **Real-app verification**: build the CLI (`./gradlew :simulator-cli:installDist`). Then set:
  - `SIM_CLI` (Python): `simulator/cli/build/install/android-simulator/bin/android-simulator`;
  - `ANDROID_SIMULATOR_HOME` (Kotlin): the distribution root,
    `simulator/cli/build/install/android-simulator` (it holds `lib-simulator/`, not `bin/`);
  - `COMPOSE_PREVIEW_SIMULATOR_JAVA`: a JDK 21;
  - `ANDROID_HOME`: an SDK with a platform `android.jar`.

  The released `compose-preview` CLI lags `main`; test against a build of `main`.
- **Where the apps come from**:
  - Cadence and Terrazzo (the Home Assistant client tested here: yschimke/homeassistant-remotecompose,
    `ee.schimke.harc`, also built with `./gradlew :app:assembleDebug`) publish release APKs on
    their GitHub releases. "Terrazzo" is that client; "Home Assistant Companion" is the official
    app (home-assistant/android, `./gradlew :app:assembleMinimalDebug`), T10's target.
  - Confetti's car UI: until it ships its car service in a buildable module, add the
    `ConfettiCarAppService` `<service>` and the `androidx.car.app.minCarApiLevel` meta-data to
    `androidApp`'s manifest and launch with `--form-factor car`; without the meta-data the host
    handshake fails, as on a real car.
  - Real Android XR / AI glasses emulators, to compare against: `adb screencap` on the headset
    returns a garbled frame (software GPU), so use `adb emu screenrecord screenshot <dir>`; the
    glasses emulator's Projection Client crashes on hosts without camera 0, though driving the app
    from the phone side still works.
  - MeshCore and Confetti build with `./gradlew :app:assembleDebug` /
    `:androidApp:assembleDebug`. Unset `BUILDFETCH_GRADLE_REMOTE_CACHE_TOKEN` if their remote
    build cache stalls with HTTP 429.

## Findings

Simulator gaps and app bugs found while doing this work. Fixed ones name their PR.

| Where | Finding | State |
| --- | --- | --- |
| simulator | Kable's BLE connect needs `FEATURE_BLUETOOTH_LE` | fixed, #93 |
| simulator | R8-merged code storing into an optional library's type failed HotSpot verification | fixed, #93 |
| simulator | the home screen counted as one of the app's started activities | fixed, #98 |
| simulator | Firebase admin actions used the app's project, not the emulator's | fixed, #98 |
| simulator | no USB, removable storage or Bluetooth audio | fixed, #103 |
| simulator | no BLE pairing (PIN, bonding prompt, "insufficient authentication" errors) | open |
| MeshCore | Back on the BLE scan tab with no radio ever connected opens a "Disconnecting / Connecting… Waiting for the radio to respond" screen (`android-simulator check`'s navigation sweep) | open |
| simulator | replacing a pre-filled Compose field took Ctrl+A and Delete from the test, and sent in one frame they delete one character: a field whose state the app holds (Terrazzo's URL) takes the select-all only once it has recomposed | fixed, T1c (`text` `replace`, a frame apart) |
| simulator | whether the device browser has a Chromium was known only after the first link had been handed off | fixed, T1c (`browser` `start`) |
| simulator | the `browser` command fails under `--browser none` rather than answering `mode: none` (the clients report it as not available) | open |
| simulator | a command ignores arguments it doesn't know, so a fixture's `network: { type: none }` silently does nothing; the state schema catches it, the simulator doesn't | open |
| simulator | `:simulator-testing` can't take `--state` fixtures (resolved only by the CLI) | fixed, T5 (`Simulator.startCli` launches through the CLI) |
| simulator | a YAML flow list of plain paths (`include: [instance.yaml, ../oauth/script.yaml]`, the documented form) failed with "include takes paths": its items parse as unquoted JSON literals | fixed, T8 |
| simulator | the Data Layer (`--pair`, `--data-layer agent`) can't start an R8 release build that dropped `com.google.android.gms.wearable.Node` (Cadence 0.1.41, Terrazzo 0.1.107): `NoClassDefFoundError` before `Application.onCreate` | open |
| simulator | `--data-layer agent` needs `--control stdio`, so `fixtures/paired-watch.yaml` can't serve a manual run, though a peer could play the watch | open |
| simulator | no companion-device presence (`startObservingDevicePresence`) | open |
| simulator | no RFCOMM sockets | fixed, T4 |
| simulator | Robolectric's `createRfcommSocketToServiceRecord` returns one static socket for every device and call: after one close, no RFCOMM socket connects again | fixed, T4 |
| simulator | Robolectric's `BluetoothSocket.close()` leaves its streams open: the peer never sees the end, the app's read never returns | fixed, T4 |
| simulator | Robolectric's `closeProfileProxy` unregisters the profile service: an app that closes and re-requests its proxies loses its connected headphones | fixed, T4 |
| simulator | `glimmer` and `xr` displays were guesses (glasses 450×394 at 160 dpi, small, night, D-pad; XR panel 1024×640dp at 320 dpi, night), and so were the glasses' device name and the headset's input features | fixed, #104 |
| simulator | no AI glasses touchpad, so a Glimmer app's focus could not move | fixed (glasses touchpad PR) |
| simulator | no XR Full Space, `SpatialPanel` / `Orbiter` placement or anchors; no glasses system-UI display, sensors, camera or mic | open |
| simulator | the projected (glasses) device context uses the phone's services | open |
| simulator | no browser behind an http(s) `VIEW` or Custom Tab, so an OAuth redirect never reached the app | fixed, #105 (`--browser script`) |
| simulator | system apps were unsigned: AppAuth's `BrowserSelector` threw hashing `com.android.browser`'s signatures and turned browser sign-in off | fixed, #105 |
| simulator | an activity that finishes in `onCreate` still ran `onStart` / `onPostCreate` / `onResume` (AppAuth's `RedirectUriReceiverActivity` threw) | fixed, #105 |
| simulator | car: an app's `HostValidator` allow-list rejected the simulator's host | fixed, #99 |
| simulator | car: a template with a `DistanceSpan` / `ForegroundCarColorSpan` failed to serialize | fixed, #99 |
| simulator | `--headless` alone could open a window, and `--control stdio` showed one by default | fixed, #102 |
| simulator | car: `startCarApp` did nothing, and `PlaceListMapTemplate` drew no map | fixed, #108 |
| simulator | runtime permission grants were lost on `restart` | fixed, #108 |
| simulator | `--browser host` could not start Chromium on GitHub's runners (unprivileged user namespaces restricted, no sandbox) | fixed, #112 |
| Terrazzo | its debug build (`ee.schimke.harc`, signing-certificate SHA-256 `B1:BF:FE:E0:0C:B6:99:44:D1:5C:48:05:0B:E0:5D:2C:75:E6:9B:4D:2C:81:FC:5D:40:C8:33:91:9C:A2:34:7C`) would need listing in `yschimke.github.io/.well-known/assetlinks.json` with `get_login_creds` if Play services checks Restore Credentials as it checks passkeys; the file itself was not reachable from the T12 sandbox (`reason: connect`), and with a fixture copy that lists that fingerprint the zero-tap test passes in `enforce` too | open |
| simulator | `--browser host` missed a popup's first navigation (attached after it started) | fixed, #112 |
| simulator | no WebView: Robolectric's loads and draws nothing, so Home Assistant Companion's frontend is blank | fixed, T10 |
| simulator | `Settings.Secure.ANDROID_ID` was unset: Home Assistant Companion's device id is it, and its launch threw | fixed, T10 |
| simulator | the simulator's own work on the main thread (the `hierarchy` walk, `screenshot`'s encoding, its system UI's `ViewConfiguration.get`) tripped an app's StrictMode death penalty: Home Assistant Companion's debug build exited on the first `screenshot` | fixed, T10 |
| Home Assistant (test instance) | `ha_instance.py`'s configuration has no `mobile_app`, and onboarding's `integration` step stays open, so Home Assistant Companion cannot register its device and its frontend goes to onboarding (T10's run adds both) | open |
| simulator | no browser on the device: a link or Custom Tab only raised a `handoff`; now `--browser device` is the default for a driven launch, falling back to the handoff without a Chromium | fixed, #113 |
| simulator | device browser: a caller that started the browser for a result never got `RESULT_CANCELED` (the stored request was the rewritten intent) | fixed, #118 |
| simulator | device browser: `resize()` held the tab lock across DevTools calls the receiver thread needed, stalling a link for 15 s | fixed, #118 |
| simulator | a full Chromium shows an invisible external-protocol dialog for a custom-scheme navigation it follows, after which the tab takes no input; `--browser host` can hit it on a tab the device refused | fixed, T11 |
| simulator | two Chromium launchers and DevTools clients (CLI and core) with different discovery orders | fixed, T11 |
| simulator | Restore Credentials never read the `rp.id`'s Digital Asset Links, so an app whose `assetlinks.json` doesn't list its certificate passes here | fixed, T12 (`--asset-links`, `report` by default) |
| simulator | car: map and navigation surfaces (`setSurfaceCallback`), `CarIcon` images, `CarHardwareManager` | open |
| simulator | an instrumentation test had no way to run simulator commands (`UiAutomation.executeShellCommand` reached only the adb shell translation) | fixed, T7 (`SimulatorDevice`) |
| simulator | the browser mode can't change during a run: a suite that needs `device` for one test runs all of them with it | open |
| simulator | SIMULATOR.md names `samples/android-instrumented` as the suite CI runs through `simulatorDebugAndroidTest`; this repo has no such sample, and CI ran no instrumented suite before `samples/usb` | open |
| simulator | every scenario snapshot, and every `expect` with `events.contains`, sent `watchface status`, a command a phone doesn't have | fixed, T6 |
| simulator | `--browser host` refused `--scenario` | fixed, T6 |
| simulator | device browser: the toolbar keeps the title the page loaded with; a later `document.title` change doesn't show | open |
| Home Assistant (Terrazzo) | `:app` and `:terrazzo-core` need `minSdk` 35, but every Android XR emulator image (8.0.0 canary included) is API 34, so it can't be installed on the XR emulator | open |
| Home Assistant (Terrazzo) | against `fixtures/home-assistant`, HA refuses the sign-in ("Invalid redirect URI") until its `github.io` `client_id` page is reachable from the container (T3's one test-only piece, for T9) | open |
| Home Assistant (Terrazzo) | right after sign-in, the dashboard loads before the WebSocket connects ("Not connected — call connect() first"), on a new and a restored phone | open |
| Confetti | the shipped phone APK has no `CarAppService` (only `automotiveApp` declares it), so a release build can't reach the car UI | open |
| Confetti | `automotiveApp` is commented out of `settings.gradle.kts` and no longer builds (Kotlin plugin under AGP 9) | open |
| Confetti | the car `PermissionScreen` asks only for `ACCESS_FINE_LOCATION`, which Android 12+ ignores without COARSE: "Grant permission" never grants | open |
| MeshCore | watch package differed from the phone's; no `horologist_phone` capability | fixed, meshcore-mobile#863 |
| MeshCore | background messages neither synced nor notified | fixed, meshcore-mobile#863 |
| Cadence | headphone battery level is stale (no `BATTERY_LEVEL_CHANGED` receiver) | open |
| Confetti | a failed sign-in shows nothing and logs nothing | open |
| Confetti | an auth rejection from the backend shows as a connection error | open |
| MeshCore CI | weekly Play captures verify fails: Pillow 11.3.0 has no wheel for Python 3.15 | open |
