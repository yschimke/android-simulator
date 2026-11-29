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
| Device peers | `GattPeripheral` | `GattPeripheral` |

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
`SimulatorIntegrationTest` in `:simulator-testing` runs this against a real APK:
`./gradlew :simulator-testing:test -PsimulatorTestApk=<cadence.apk>`.

## From the app's own androidTest suite

The clients drive the simulator from outside the app. An `androidTest` suite run in the simulator
(`--instrument`, `--android-test`) is inside it, and plays the devices around the app with
`:simulator-device`'s `SimulatorDevice` rule (`ee.schimke.composeai:simulator-device`):
`device.usb.attach(…)`, `device.bluetooth.connect(…)`, `device.command("network", …)` mid-test,
then Compose or Espresso assertions on what the app shows. It needs nothing but the test APK's
dependency; on a device or an emulator it skips the test.
[SIMULATOR.md](SIMULATOR.md#devices-from-inside-the-test) has the details, and
[`samples/usb`](../samples/usb) a suite.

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
