# Testing an app in the simulator

The control channel (`--control stdio`, [SIMULATOR.md](SIMULATOR.md#the-control-channel)) is
everything a test needs, but every app's tests used to start by rebuilding the same harness: a
process wrapper, waiting for the screen to settle, finding a label that is a node's text in one
place and a content description in another, tapping the second of two "Sign in"s, telling the
app's errors from Play services' startup noise, and playing a Bluetooth peripheral. Two client
libraries carry that, so an app's tests hold only what is its own: its scenarios, and the devices
it talks to.

| | Python | Kotlin (JVM) |
| --- | --- | --- |
| Where | [`clients/python`](../clients/python) (`android_simulator`, standard library only) | `:simulator-testing` (`ee.schimke.composeai:simulator-testing`) |
| Starts the simulator | the `android-simulator` CLI (`$SIM_CLI`, else on the `PATH`, else `compose-preview android-simulator`), any flag it takes | `:simulator-launch`'s `AppSimulatorLauncher` in the test's JVM (`ANDROID_SIMULATOR_HOME`, Java 21, `android.jar`) |
| Test framework | any (`unittest`, `pytest`, a script) | JUnit 4: `SimulatorRule`, skipped where the simulator cannot run |
| Device peers | `GattPeripheral`, `RfcommPeer` | `GattPeripheral`, `RfcommPeer` |
| Browser modes | `Simulator(browser=…)`: `device` (the CLI's default for a driven launch), `script`, `host`, `none` | `Simulator.start(browser = …)`: `device`, `script`, `none` (the default); `host` is the CLI's |

## What both give you

- **Commands**: `cmd("usb", op="attach", …)` / `command("usb", "op" to "attach", …)` — every
  command of the control channel, a failure (`ok: false`) raised with the simulator's error.
- **Labels**: `find`, `wait_for` / `waitFor`, `tap` and `scroll_to` / `scrollTo` take a label and
  try a node's text, then its content description, then text or a description containing it.
  Compose merges a button's label into the button and a toolbar icon has only a description; one
  label finds either. With several matches, `index` chooses, `-1` the last (a card's button after
  its title of the same text). A label that is not there fails with what the screen shows.
- **Settling**: `tap` waits for the screen to stop changing (`wait until:still`) unless told not
  to; `wait_still` / `waitStill` on its own.
- **Displays**: every UI helper takes `display=` (default 0), next to `device`: a glasses app's
  projected activity is on the phone's display 1 after "Show on glasses", so
  `tap("Lamp", display=1)` / `tap("Lamp", display = 1)` finds, taps and settles there, and
  `scroll_to` swipes that display. `key("DPAD_DOWN", display=1)` sends the glasses' D-pad.
- **AI glasses**: `touchpad("swipe_forward")` (or `swipe_backward`, `swipe_up`, `swipe_down`,
  `tap`) strokes the glasses' touchpad. A Glimmer app moves its focus on a swipe and clicks the
  focused item on a tap, by default on the connected glasses' display.
- **Typing**: `type_text(text)` / `typeText(text)` types into the focused field;
  `replace=True` / `replace = true` empties it first, in the simulator (Terrazzo's pre-filled server
  URL): a `TextView` is cleared, a Compose field or a page in the device's browser gets select-all
  and Delete a frame apart, so the test sends neither.
- **The browser**: `sim.browser()` is the app's browser in the run's `--browser` mode
  ([SIMULATOR.md](SIMULATOR.md#the-browser---browser)). `available()` says whether a link opens a
  page (`False` for `none`, or once Chromium could not start; `start=True` starts a device browser's
  Chromium now), with the `reason`. `wait_open` / `awaitOpen` returns the `browser` event `op: open`
  (its `url`), `wait_return` / `awaitReturn` the URL the page handed back. In `script` mode
  `answer(url)` sends the browser to the app's redirect, `cancel()` backs out. In `host` and `device`
  mode `fill(selector, value)`, `click(selector)`, `wait(selector | url=…)` / `waitFor` and
  `screenshot` work the page: through the CLI's `browser` command on the host's Chromium, or by
  tapping and typing into the page's nodes on the device's screen. `#id` and `text=Label` select
  alike in both; any other selector is CSS on the host and a label on the device.
- **Events**: `events`, `mark()` and `wait_event(name, since=…, **fields)` / `awaitEvent`;
  `on(name, handler)` / `onEvent` runs a handler on an event thread of its own, so it may answer
  with commands.
- **App errors**: `app_errors()` / `appErrors()` are the `error` events less the `startService` /
  `bindService` intents every app using Google Play services sends to its internal services
  (`com.google.android.gms`), which the simulator provides at the API level instead.
- **System**: `permissions(…)`, `notifications()`, `wait_notification` / `awaitNotification`,
  `screenshot`, `back`, `key`, `activity`, `info`.
- **Device fixtures**: `Simulator(state=["fixtures/pool.yaml", {...}])` starts from
  [`--state`](SIMULATOR.md#device-state) files (or dicts of the same document): the Bluetooth,
  USB and other devices present at launch, battery, network and accounts, the `launch` flags the
  setup needs and the `services` it talks to. The same file works with the CLI by hand. (The
  Kotlin client doesn't take fixtures yet: their `include`, `launch` and `services` are resolved
  by the CLI, and it launches without one.)
- **Bluetooth LE peripherals**: `GattPeripheral` advertises a peripheral with a GATT server and
  answers the app's writes (`on_write(rx, handler, reply_on=tx)` / `onWrite(rx, replyOn = tx)`)
  with notifications, retried until the app has subscribed. The app's real Bluetooth code runs.
  An app's own device (a radio, a sensor, headphones' control channel) is its protocol on top:
  a function from a written frame to the frames it answers.
- **RFCOMM devices**: `RfcommPeer` connects a classic Bluetooth device (`bluetooth connect`, bonded,
  audio profiles unless `profiles=[]`) offering its service `uuids`; each socket the app connects to
  one is the test's. `on_data(handler)` / `onData` answers each write, in order, on the socket it
  came on; `send`, `close`, `wait_open` / `awaitOpen`, `wait_closed` and `writes()` do the rest.

## Python

```python
from android_simulator import Characteristic, GattPeripheral, Simulator

with Simulator(["app-debug.apk"], args=["--launcher"], log="out/sim.log") as sim:
    sim.permissions(policy="grant")
    radio = GattPeripheral(sim, "C0:FF:EE:12:34:56", "MeshCore-SIM1",
                           services={NUS: [Characteristic(RX, "write"), Characteristic(TX, "notify")]})
    radio.on_write(RX, lambda frame: answer(frame), reply_on=TX)
    radio.advertise()
    sim.tap("BLE")
    sim.tap("Connect")
    sim.wait_for("SimNode", timeout=40)
    assert not sim.app_errors()
```

A headset's RFCOMM control channel (Cadence's OpenSwim protocol), and a sign-in in `script` mode:

```python
with Simulator(["cadence.apk"], args=["--launcher"], browser="none") as sim:
    headset = RfcommPeer(sim, "A4:C1:38:00:5A:02", "Pool Phones", uuids=[OPENSWIM], battery=70)
    headset.on_data(lambda request: acknowledge(request))   # bytes in, bytes (or a list) out
    sim.tap("Bluetooth controls")
    m = sim.mark()
    headset.connect()
    headset.wait_open(since=m)
    sim.tap("MP3")

with Simulator(["terrazzo.apk"], browser="script") as sim:
    sim.tap("http://homeassistant:8123")
    sim.type_text("http://10.0.2.2:8123", replace=True)
    m = sim.mark()
    sim.tap("Connect")
    page = sim.browser().wait_open(since=m)
    sim.browser().answer("rcha://auth-callback?code=…&state=" + state_of(page["url"]))
```

Install it with `pip install "git+https://github.com/yschimke/android-simulator#subdirectory=clients/python"`,
or put `clients/python` on `PYTHONPATH`. MeshCore's
[`scripts/simulator`](https://github.com/yschimke/meshcore-mobile/tree/main/scripts/simulator) is a
full example: a fake companion radio from a JSON device file, pairing, sync, messaging,
background notifications and a paired watch.

### When a test fails

`android_simulator.testing` keeps what the screen showed. Derive a `unittest` case from
`SimulatorTestCase` (or mix `CaptureOnFailure` into your own base) and keep the session in
`self.sim`: a test or `setUp` that fails or errors writes its evidence before `tearDown` closes the
session, and the failure is re-raised unchanged. Under pytest the plugin the client registers
(`pytest11`) does the same for any test with a `Simulator` among its fixtures. Elsewhere (a
script), call `save_failure(sim, name, error)` yourself.

```python
from android_simulator import Simulator
from android_simulator.testing import SimulatorTestCase

class SettingsTest(SimulatorTestCase):
    def setUp(self):
        self.sim = Simulator(["app-debug.apk"], args=["--launcher"], log="build/simulator/sim.log")
        self.sim.wait_ready()

    def tearDown(self):
        self.sim.close()
```

The files go to `$SIM_ARTIFACTS` (default `build/simulator/artifacts`), named after the test id:
`<id>.png` (the screen), `.nodes.json` (the UI tree, `hierarchy`), `.logcat.txt` (`logcat`
`op: dump`), `.har` (when the network inspector was recording), `.pcapng` (with
`SIM_CAPTURE_NETWORK=1`, which makes every session start with `--inspect-network --pcap`; a
passing test's capture is deleted), `.stderr.txt` (the tail of the session's `log` file),
`.events.json` and `.error.txt`. Each is best effort: a simulator that has exited still leaves its
stderr tail, events and the error.

`python3 -m android_simulator.testing` takes `python3 -m unittest`'s arguments and also writes
JUnit XML (`$SIM_JUNIT`, default `<artifacts>/junit/unittest.xml`), each failure with its
screenshot as a property; pytest's `--junitxml` gets the same properties from the plugin.

## Kotlin

```kotlin
class StorageTest {
  @get:Rule
  val simulator = SimulatorRule { Simulator.start(File("build/outputs/apk/debug/app-debug.apk"), launcher = true) }

  @Test
  fun usbHeadphonesAreOffered() {
    val sim = simulator.sim
    sim.command("usb", "op" to "attach", "vendorId" to "05E3", "productId" to "0761",
      "storage" to mapOf("label" to "SWIM PRO", "uuid" to "1A2B-3C4D"))
    sim.tap("Storage")
    sim.waitFor("Your headphones")
    assertEquals(emptyList(), sim.appErrors())
  }
}
```

A failing test leaves a screenshot (`<class>.<method>.png`), the UI tree (`.nodes.json`) and the
simulator's stderr tail (`.stderr.txt`) in `$SIM_ARTIFACTS` when it is set (the reusable workflow
sets it), else `build/simulator-test`.
`SimulatorIntegrationTest` in `:simulator-testing` runs this against a real APK, with Cadence's
OpenSwim headset as an `RfcommPeer`: `./gradlew :simulator-testing:test
-PsimulatorTestApk=<cadence.apk>`. `BrowserIntegrationTest` signs in to Terrazzo with
`browser = "script"`: `-PsimulatorTestBrowserApk=<terrazzo.apk>`.

A sign-in through the browser, in any mode:

```kotlin
val sim = Simulator.start(apk, browser = "device")
val browser = sim.browser()
assumeTrue(browser.reason ?: "", browser.available(start = true))
sim.tap("http://homeassistant:8123")
sim.typeText("http://10.0.2.2:8123", replace = true)
val mark = sim.mark()
sim.tap("Connect")
browser.awaitOpen(since = mark)
browser.fill("#username", "restore")
browser.fill("#password", password)
browser.click("text=Log in")
browser.awaitReturn(since = mark)
```

## In CI: the reusable workflow

`yschimke/android-simulator/.github/workflows/simulator-tests.yml` runs an app's simulator tests on
a GitHub-hosted runner against a released android-simulator, from the first release that contains
it (the one after 0.6.0). The workflow and `version` name the same release:

```yaml
jobs:
  simulator:
    uses: yschimke/android-simulator/.github/workflows/simulator-tests.yml@v0.7.0
    with:
      version: 0.7.0
      build: ./gradlew :app:assembleDebug
      test: python3 -m unittest discover -s simulator
```

It checks the caller out, sets up the build's JDK (`java-version`, default 21) and a JDK 21 for the
simulator, the Android SDK (`sdk-packages`, default `platform-tools platforms;android-36`), Gradle
(`gradle`, its cache read-only off the default branch), and Python with the client (`python`).
It runs `build` (or downloads `apk-artifact` into `apk-path`), installs the release with
`SIM_CLI`, `ANDROID_SIMULATOR_HOME`, `COMPOSE_PREVIEW_SIMULATOR_JAVA` and `SIM_ARTIFACTS` set, and runs `test`. Then, pass
or fail, it uploads `SIM_ARTIFACTS` and `artifacts-path` (default `build/simulator`) as
`artifact-name` (default `simulator-report`) and writes the job summary: a table of each test from
the JUnit XML with its result, duration and, for a failure, its screenshot's file name; the
simulator's stderr tail; the artifact's link; and an `::error file=…,line=…::` annotation where a
failure's traceback names a file in the repository. `python3 -m unittest …` in `test` runs as
`python3 -m android_simulator.testing …`, and a pytest run gets `--junitxml`, so both are in the
table (`junit: false` turns that off). The CLI release, apksim, the Robolectric runtime, pip and Gradle are
cached.

Since apksim is the default engine on Linux, these tests run on it. To keep a suite on Robolectric (its golden
images were taken there, or it uses a command that apksim lacks), start `test` with
`export ANDROID_SIMULATOR_BACKEND=robolectric`, or pass `--backend robolectric` in a launch's own arguments.

| Input | Default | |
| --- | --- | --- |
| `version` | (required) | the release, without the `v` |
| `build` | | shell command that builds the APK(s) |
| `apk-artifact`, `apk-path` | , `build/apk` | download an artifact of the run (an APK an earlier job built) instead |
| `test` | | shell command that runs the tests (optional only with `common-checks`) |
| `python`, `python-version` | `true`, `3.13` | set up Python and install the client |
| `junit` | `true` | JUnit XML from unittest and pytest runs |
| `java-version`, `java-distribution` | `21`, `temurin` | the build's JDK; the simulator always gets a 21 |
| `sdk-packages` | `platform-tools platforms;android-36` | for `android-actions/setup-android` |
| `gradle` | `true` | `gradle/actions/setup-gradle` |
| `capture-network` | `false` | Python sessions record HTTP and capture TCP; a failure keeps its `.har` and `.pcapng` |
| `common-checks`, `apk`, `check-args` | `false` | also `android-simulator check <apk>` ([above](#common-checks)), in the same report |
| `secret-env` | | names of secrets to export to `build` and `test` (with `secrets: inherit`) |
| `artifact-name`, `artifacts-path` | `simulator-report`, `build/simulator` | what is uploaded |
| `timeout-minutes`, `runs-on` | `45`, `ubuntu-latest` | |
| `simulator-ref`, `cli-path` | | android-simulator's own CI: the action and client from a commit, a CLI built from source |

Outputs: `artifact-name`, `artifact-url` (the run's URL if nothing was uploaded) and
`failed-count`, so a later job can comment on the pull request. A caller that wants one run per
branch, and secrets for its build:

```yaml
concurrency:
  group: simulator-${{ github.ref }}
  cancel-in-progress: true

jobs:
  simulator:
    uses: yschimke/android-simulator/.github/workflows/simulator-tests.yml@v0.7.0
    secrets: inherit
    with:
      version: 0.7.0
      build: ./gradlew :app:assembleDebug
      secret-env: GRADLE_CACHE_TOKEN
      test: python3 -m pytest simulator
      common-checks: true
      apk: app/build/outputs/apk/debug/app-debug.apk
  comment:
    needs: simulator
    if: failure() && needs.simulator.outputs.failed-count != '0'
    runs-on: ubuntu-latest
    steps:
      - run: echo "${{ needs.simulator.outputs.failed-count }} failed; ${{ needs.simulator.outputs.artifact-url }}"
```

Why the workflow checks itself out: in a reusable workflow `uses: ./…` is a path in the caller's
checkout, and `uses:` takes no expressions, so it cannot name "this workflow's own ref". The
workflow checks yschimke/android-simulator out at `v<version>` (`simulator-ref`) into
`.android-simulator/` and runs the install action, client and report from there.

Without the reusable workflow, the install action alone does the setup in a job of your own; it
needs `ANDROID_HOME` and a JDK 21, installs the client into the current Python, and sets
`SIM_CLI`, `ANDROID_SIMULATOR_HOME` (for Kotlin `SimulatorRule` tests), `COMPOSE_PREVIEW_SIMULATOR_JAVA` and `SIM_ARTIFACTS`:

```yaml
      - uses: yschimke/android-simulator/.github/actions/install@v0.7.0
        with:
          version: 0.7.0
```

A Kotlin `SimulatorRule` suite writes its evidence to `SIM_ARTIFACTS` too, and its Gradle test
results can go in `artifacts-path` to be in the table (`build/test-results/test`).

## From the app's own androidTest suite

The clients drive the simulator from outside the app. An `androidTest` suite run in the simulator
(`--instrument`, `--android-test`) is inside it, and plays the devices around the app with
`:simulator-device`'s `SimulatorDevice` rule (`ee.schimke.composeai:simulator-device`):
`device.usb.attach(…)`, `device.bluetooth.connect(…)`, `device.command("network", …)` mid-test,
then Compose or Espresso assertions on what the app shows. It needs nothing but the test APK's
dependency; on a device or an emulator it skips the test.
[SIMULATOR.md](SIMULATOR.md#devices-from-inside-the-test) has the details, and
[`samples/usb`](../samples/usb) a suite.

## Common checks

`android-simulator check app.apk --out build/simulator-check` runs the checks every app should
pass, with no configuration: the first frame, a navigation sweep with Back, re-creation, dark
theme, 2× font, right to left, offline, notifications, unhandled intents and denied permissions
([SIMULATOR.md](SIMULATOR.md#common-checks-check)). It writes JUnit XML for CI. From Kotlin,
`CommonChecks(Simulator.startCli(listOf(apk)), outDir).run()`.

`android-simulator crawl app.apk --out build/simulator-crawl` goes further than the navigation
sweep, also with no test code: it explores the app breadth first and writes a sitemap of its
screens (`index.html`, `graph.json`, a PNG a screen), with the errors the app raised on the way
([SIMULATOR.md](SIMULATOR.md#a-sitemap-of-an-app-crawl)). From Kotlin, `Crawler(sim, outDir).run()`.

## Laying out an app's simulator tests

```
simulator/              (or scripts/simulator/)
  fixtures/*.yaml       --state files: the devices in range or plugged in, the services, the flags
  devices/*.json        the devices the app talks to, as data: a radio's contacts, a drive's label
  peers/                their behaviour: the protocol on top of GattPeripheral, runnable as a
                        simulator peer (`Simulator.peer()`) that a fixture's `peer` section starts
  *_test.py / src/test  the scenarios
```

Keep the app free of simulator checks (`Build.FINGERPRINT == "robolectric"` and the like): give
the test the devices and data it needs instead, so the app under test is the app that ships.
