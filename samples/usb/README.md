# USB devices app

A Compose app that lists the USB devices plugged into the phone: `UsbManager.getDeviceList()`,
re-read when `USB_DEVICE_ATTACHED` or `USB_DEVICE_DETACHED` comes, each device by its product name
(a mass-storage device's is its volume label), vendor and product ids, and device name. Its
`androidTest` suite plugs devices in while the app is on screen, through
[`:simulator-device`](../../simulator/device)'s `SimulatorDevice` rule, and asserts on the UI:

```kotlin
@get:Rule(order = 0) val device = SimulatorDevice()
@get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

@Test
fun showsADeviceAttachedMidTest() {
  val name = device.usb.attach(vendorId = 0x0781, productId = 0x5581, product = "Ultra Fit")
  compose.waitUntil(5_000) { compose.onAllNodesWithText("Ultra Fit attached").fetchSemanticsNodes().isNotEmpty() }
  compose.onNodeWithText("0781:5581").assertIsDisplayed()
  device.usb.detach(name)
  …
}
```

| Test | Covers |
| --- | --- |
| `showsADeviceAttachedMidTest` | an attach mid-test: the broadcast, the list, `UsbManager.getDeviceList()` from the test; then the detach |
| `listsEveryAttachedDevice` | two devices, one of them mass storage; left attached, so the next test checks that the rule unplugged them |

Build it and the CLI, then run the suite in the simulator:

```sh
./gradlew :simulator-cli:installDist :samples:usb:assembleDebug :samples:usb:assembleDebugAndroidTest
simulator/cli/build/install/android-simulator/bin/android-simulator \
  samples/usb/build/outputs/apk/debug/usb-debug.apk \
  --instrument samples/usb/build/outputs/apk/androidTest/debug/usb-debug-androidTest.apk \
  --sdk 36 --test-json build/usb-tests.json
```

Both pass in about 7 s of tests. CI runs it after the unit tests. On a device or an emulator the
rule skips both tests, since nothing there plays the USB devices.
