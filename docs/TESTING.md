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

A failing test leaves a screenshot and the simulator's stderr tail under `build/simulator-test`.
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
