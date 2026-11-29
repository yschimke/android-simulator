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

**Depends**: nothing. **Done when**: `--devices` applies a file covering each kind; documented;
tested in `:simulator-host` or `:simulator-cli`.

### T3. Peers: device behaviour as processes

A device that has to answer the app (a radio's protocol, a headphones' RFCOMM commands) is a
**peer**: a process the simulator starts, which receives that device's events (`gatt` writes,
RFCOMM bytes) on stdin and replies with commands on stdout, in the control channel's JSON lines.

- A fixture names its peer (`peer: ["python3", "peers/meshcore_radio.py", "devices/x.json"]`).
- The simulator starts and stops it, and routes only its device's events to it.
- Peers are then reusable from manual runs, the scenario runner and both clients.

**Depends**: T2. **Done when**: the MeshCore radio runs as a peer from a fixture, and a manual run
(`android-simulator app.apk --devices meshcore.yaml`) pairs with it.

### T4. RFCOMM sockets (classic Bluetooth control channels)

`BluetoothDevice.createRfcommSocketToServiceRecord(uuid).connect()` to a connected device, with
the bytes the app writes as `rfcomm` events and the test (or a peer) answering with `bluetooth
rfcomm` writes. Robolectric's `ShadowBluetoothSocket` has piped streams to build on.

**Depends**: nothing (#103 has the audio connection). **Done when**: Cadence's OpenSwim probe and a
volume or EQ command round-trip against a test-played device, documented in `SIMULATOR.md`.
**Status**: done in this item's PR. Against Cadence 0.1.41, a renamed headset offering `0xFEF0` is
probed and verified over RFCOMM; switching to MP3 and choosing the Vocal EQ each round-trip; each
socket reports `open`, `write` and `close`. A Python or Kotlin `RfcommPeer` like `GattPeripheral`
is left to a follow-up (T1 clients).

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

**Depends**: T1 (Kotlin, for the implementation). **Done when**: it runs in CI for one sample APK
and reports at least one real finding class from the four apps.

### T6. Scenario runner for phone apps

The scenario runner (`--scenario`) is watch-face shaped today. For phone apps it needs:
- assertions that don't fetch `watchface status`;
- `waitFor` steps for a label or an event;
- the label rules of T1;
- reusable step groups (`include`);
- a matrix (device × locale × font scale × theme).

**Depends**: T1's label rules (shared). **Done when**: MeshCore's pairing flow is expressible as a
scenario plus its peer (T3).

### T7. Device control from instrumentation tests

A `SimulatorDevice` rule for `androidTest` suites run on the simulator (Gradle Managed Device or
`--android-test`): `device.usb.attach(…)`, `device.bluetooth.connect(…)` from inside the test, over
a channel the simulator gives the instrumentation process.

**Depends**: nothing. **Done when**: a Compose UI test in `samples/` attaches a USB device mid-test
and asserts on the UI.

### T8. Shared fixtures

Fixtures (T2) and peers (T3) more than one app uses, in `fixtures/`:
- Google sign-in: a Credential Manager answer plus the Firebase Auth emulator;
- a paired watch over the Data Layer;
- "headphones": USB storage plus Bluetooth audio, and the RFCOMM channel once T4 exists;
- a Nordic UART serial device.

**Depends**: T2, T3. **Done when**: two apps use one fixture unchanged.

### T9. Per-app adoption

For each app (MeshCore, Cadence, Confetti, Home Assistant):
- a `simulator/` directory of fixtures and scenarios;
- `android-simulator check` plus its scenarios in CI, uploading the report.

**Depends**: T1, then T2–T5 as they land. **Done when**: each app's CI runs it on pull requests.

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
- **Real-app verification**: build the CLI (`./gradlew :simulator-cli:installDist`). Then set:
  - `SIM_CLI` (Python): `simulator/cli/build/install/android-simulator/bin/android-simulator`;
  - `ANDROID_SIMULATOR_HOME` (Kotlin): its parent directory;
  - `COMPOSE_PREVIEW_SIMULATOR_JAVA`: a JDK 21;
  - `ANDROID_HOME`: an SDK with a platform `android.jar`.

  The released `compose-preview` CLI lags `main`; test against a build of `main`.
- **Where the apps come from**:
  - Cadence and Home Assistant publish release APKs on their GitHub releases.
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
| simulator | no companion-device presence (`startObservingDevicePresence`) | open |
| simulator | no RFCOMM sockets | fixed, T4 |
| simulator | Robolectric's `createRfcommSocketToServiceRecord` returns one static socket for every device and call: after one close, no RFCOMM socket connects again | fixed, T4 |
| simulator | Robolectric's `BluetoothSocket.close()` leaves its streams open: the peer never sees the end, the app's read never returns | fixed, T4 |
| simulator | Robolectric's `closeProfileProxy` unregisters the profile service: an app that closes and re-requests its proxies loses its connected headphones | fixed, T4 |
| simulator | `glimmer` and `xr` displays were guesses (glasses 450×394 at 160 dpi, small, night, D-pad; XR panel 1024×640dp at 320 dpi, night), and so were the glasses' device name and the headset's input features | fixed, #104 |
| simulator | no AI glasses touchpad, so a Glimmer app's focus could not move | fixed (glasses touchpad PR) |
| simulator | no XR Full Space, `SpatialPanel` / `Orbiter` placement or anchors; no glasses system-UI display, sensors, camera or mic | open |
| Home Assistant | `:app` needs API 35, but every Android XR emulator image is API 34 | open |
| MeshCore | watch package differed from the phone's; no `horologist_phone` capability | fixed, meshcore-mobile#863 |
| MeshCore | background messages neither synced nor notified | fixed, meshcore-mobile#863 |
| Cadence | headphone battery level is stale (no `BATTERY_LEVEL_CHANGED` receiver) | open |
| Confetti | a failed sign-in shows nothing and logs nothing | open |
| Confetti | an auth rejection from the backend shows as a connection error | open |
| MeshCore CI | weekly Play captures verify fails: Pillow 11.3.0 has no wheel for Python 3.15 | open |
