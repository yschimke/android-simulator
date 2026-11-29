# Glimmer and XR against Google's emulators

The `glimmer` and `xr` form factors (`docs/SIMULATOR.md` → Form factors) started from values chosen
without a device. This note checks them against Google's AI glasses and Android XR emulators,
running the Home Assistant RemoteCompose apps (`yschimke/homeassistant-remotecompose` at
`07d71b5ce`): `:glasses` (`glasses-debug.apk`, `androidx.xr.projected` 1.0.0-alpha15, Glimmer
1.0.0-alpha22) and `:app` (`app-debug.apk`, `androidx.xr.compose` 1.0.0-rc01). It was done on
2026-11-29.

## Setup

| Device | System image | Build |
| --- | --- | --- |
| AI glasses | `system-images;android-36;ai-glasses;x86_64` 6.0.0 (`ai_glasses_device`) | `sdk_glasses_x86_64` 16 / `BGQ1.260618.001.B7` |
| Phone paired with the glasses | API Canary, Play Store, 16 KB pages (`sdk_gphone16k_x86_64`) | `CANARY/ZP11.261016.008` |
| Android XR headset | `system-images;android-34;google-xr;x86_64` 7.0.0 (`xr_headset_device`) | `gms_sdk_xr64_x86_64` 14 / `UP1A.231005.007.A1` |

The glasses and phone were paired with Android Studio's Pairing Assistant. All emulators ran with
`-gpu swiftshader_indirect` on a host with no GPU (llvmpipe).

- **`:app` on the headset.** `:app` and `:terrazzo-core` declare `minSdk = 35`, and every XR
  image, including the canary 8.0.0, is API 34. The XR checks used an uncommitted build with both
  lowered to 34.
- **Screenshots on the headset.** `adb screencap` returns a garbled frame there, because it reads
  Android's 2D composition, not the 3D scene. `adb emu screenrecord screenshot <dir>` captures what
  the emulator window shows, and is what's used here.

## Glimmer: phone and glasses emulators

### 1. How the glasses appear to the phone (`dumpsys virtualdevice`, `dumpsys display`)

| | Emulator | Simulator before | Verdict → now |
| --- | --- | --- | --- |
| Virtual device name | `ProjectionDevice-Glasses Emulator` | `ProjectionDevice` | Gap → `ProjectionDevice-Glasses Simulator` |
| Owner, profile | `com.google.android.glasses.core`, `COMPANION_DEVICE_NEARBY_DEVICE_STREAMING`, association 2 | the app, association 1 | Not simulated (harmless) |
| Displays | two: `ProjectionDisplay` and `ProjectionDisplaySysui` (450×450, `FLAG_PRIVATE`) | one: `ProjectionDisplay` | Gap: the sysui display is documented, not simulated |
| `ProjectionDisplay` | 450×394, 160 dpi, 30 fps, `TRUSTED`, `ALWAYS_UNLOCKED`, `TOUCH_FEEDBACK_DISABLED` | 960×720, 160 dpi | Gap → 450×394 at 160 dpi; flags documented |
| Input devices | per display, `projection-vnt-N` (navigation touchpad) and `projection-dpad-N` (D-pad) | none | Gap → both, per glasses display (see 4) |
| Sensors | accelerometer, gyroscope, magnetometer (and uncalibrated), light, temperature, game rotation vector | none | Gap, documented |

`androidx.xr.projected`'s `ProjectedContext` matches the device with
`startsWith("ProjectionDevice")` and the display with `== "ProjectionDisplay"`.
`getProjectedDeviceName` returns the whole name, so the simulator now uses the real
`ProjectionDevice-<name>` shape.

### 2. "Show on glasses"

| | Emulator | Simulator | Verdict |
| --- | --- | --- | --- |
| Paired | enabled; tapping it starts `GlassesRoomActivity` on display 2 (`ProjectionDisplay`) | enabled; starts it on display 1 | Match |
| Process | the phone app's own process (`ee.schimke.terrazzo.glasses`, a phone pid) | the same process | Match: the glasses are a second screen of the phone app, not a second app host |
| Unpaired | not checked | `IllegalStateException` → toast | Unverified |

![The phone emulator's launcher with "Show on glasses"](evidence/glimmer-xr/emulator-phone-launcher.png)

The glasses emulator's own Projection Client, which shows the stream on the glasses, crashed
repeatedly on this host. It asks for camera `0`, and the emulator exposes its only camera as `1`.
So the glasses screen showed a crash dialog, not the room list:

![The glasses emulator's Projection Client crash](evidence/glimmer-xr/emulator-glasses-projection-client.png)

### 3. The glasses display

| | Emulator (`GlassesRoomActivity`'s configuration) | Simulator before | Simulator now |
| --- | --- | --- | --- |
| Size | `sw394dp w450dp h394dp` | `w960dp h720dp` | `sw394dp w450dp h394dp` |
| Density | 160 dpi | mdpi | mdpi |
| Screen size, orientation | `smll land` | `land` | `small land` |
| uiMode | `night` (type normal) | not night | `night` |
| Input | `finger`, navigation `dpad` | `finger`, no navigation | `finger`, `dpad` |
| Round | no | no | no |

The glasses' own display (their system UI) is 450×450 at 160 dpi (`sw450dp port night -touch`),
with one feature, `android.hardware.type.xr_peripheral`. The Glimmer previews'
`AI_GLASSES_DEVICE_SPEC`, 960×720 at 30 pixels per degree, is larger than either.

### 4. Input

| | Emulator | Simulator | Verdict |
| --- | --- | --- | --- |
| Glasses touchpad | `virtio_input_multi_touch_touchpad_0`, multitouch, X 0–1542, Y 0–297 | none | Gap |
| Gestures on the glasses | `GlassesGestureDetector` recognises TAP, SWIPE_FORWARD, SWIPE_BACKWARD, SWIPE_UP, SWIPE_DOWN; `InputEventFilter` drops them ("on-glasses gesture detection flag is disabled") | none | — |
| Transport | the glasses stream the raw `MotionEvent`s (DOWN, MOVE…, UP) to the phone; Glasses Core logs `Received InputEvent from GC` | none | — |
| On the phone | `projection-vnt-N`: sources `TOUCHPAD \| TOUCH_NAVIGATION`, raw X 0–1541, Y 0–296, on `ProjectionDisplay`; `projection-dpad-N`: `KEYBOARD \| DPAD` | none | Gap |
| What the app received | not captured: the Projection Client crash left the app's display inactive (touchpad mapper `DISABLED`, the activity stopped, no focused window), so the events stopped at Glasses Core's system UI | — | Unverified |

### 5. Live sync and 6. The projected device context

Not checked. The glasses side never showed the app, and with no glasses screen I couldn't toggle
anything from the glasses. Both activities run in one process on the emulator pair, as they do in
the simulator.

## XR: the Android XR headset emulator

### 1. Features (`pm list features`)

| Emulator | Simulator before | Simulator now |
| --- | --- | --- |
| `android.software.xr.api.spatial=1` | `spatial` | `spatial` (no version: Robolectric's features carry none) |
| `android.software.xr.api.openxr=65537` (OpenXR 1.1) | `openxr` | `openxr` (no version) |
| `android.hardware.xr.input.controller` | — | added |
| `android.hardware.xr.input.hand_tracking` | — | added |
| `android.hardware.xr.input.eye_tracking` | — | added |

### 2. The Home Space panel

| | Emulator | Simulator before | Simulator now |
| --- | --- | --- | --- |
| `:app`'s panel | `sw640dp w1024dp h640dp 320dpi lrg land night`, freeform, 2048×1280 px, `home space` | `w1024dp-h720dp-land-mdpi` | `w1024dp-h640dp-large-land-night-xhdpi`, 2048×1280 |
| Settings' panel, for comparison | `sw640dp w652dp h640dp 320dpi lrg land night` | — | — |
| Global configuration | `sw1279dp w1280dp h1255dp 320dpi xlrg land night`, display 2560×2558 | — | — |

A panel's width depends on the app, and its height was 640 dp in both. Resizing the panel wasn't
checked, because the panel can't be resized from adb.

![The simulator's xr panel after "Surround me with this room"](evidence/glimmer-xr/simulator-xr-panel.png)

### 3. The spatial room

| | Emulator | Simulator | Verdict |
| --- | --- | --- | --- |
| "Surround me with this room" | offered | offered | Match |
| Tapping it | the task goes to `full-space-managed`; its configuration stays `w1024dp h640dp`; a curved row of three `SpatialPanel`s (room, Garage Door, Garage Door Light) and an `Orbiter` (back, collapse) appear as windows of their own | `requestFullSpace()` answers `Unsupported`; the panel stays 2D | Gap (documented: no XR runtime) |
| "Pin here" | shown on each device panel; not pressed (spatial panels are 3D windows that `adb input` can't reach) | not shown | Unverified |
| Orbiter back / collapse | shown; not pressed, for the same reason | — | Unverified |
| Perception | the image has no `android.hardware.perception.IPerceptionControlPlane` service; no permission prompt appeared | — | ARCore anchors are unlikely to work on this emulator |

![Full Space on the XR emulator: three SpatialPanels and the Orbiter](evidence/glimmer-xr/emulator-xr-full-space.png)

### 4. `requestFullSpace()` and `LocalSpatialCapabilities`

`requestFullSpace()` succeeded on the headset: the task's mode changed to Full Space. The app
doesn't log `LocalSpatialCapabilities`, so its value in each mode wasn't recorded.

### 5. A phone and `required="false"`

On the phone emulator (no `xr` features), "This room" shows no "Surround me with this room" button.
This matches the simulator's `phone` detection for `:app`.

## The simulator after the fixes

![The simulator's glimmer launch: 450×394](evidence/glimmer-xr/simulator-glimmer.png)

![The simulator's phone launch with the glasses connected: "Show on glasses" puts the room on display 1](evidence/glimmer-xr/simulator-phone-and-glasses.png)

## Glimmer input in the simulator

The simulator now has the touchpad Glasses Core gives the phone, as `touchpad` in the control
channel (`docs/SIMULATOR.md` → Form factors → The glasses' touchpad), `touchpad()` in both clients,
and `adb shell input touchnavigation tap|swipe`:

- a touch-navigation `InputDevice` per display, `projection-vnt-N`, with sources
  `TOUCHPAD | TOUCH_NAVIGATION` and X 0–1541, Y 0–296. Compose reads the event's device to pick
  the primary axis, so the ranges matter;
- strokes like the glasses': 220 px along X for forward (+X) and backward, 80 px along Y for up and
  down, and a 50 ms press for a tap;
- the `SOURCE_TOUCH_NAVIGATION` events go to the focused view of the display's focused window,
  which leaves touch mode first, as on a display nobody touches.

On `glasses-debug.apk`, a first tap focuses and clicks the first item (Heater turns off). Each swipe
forward or backward moves focus about two items, and a tap clicks the focused one (Lamp turns off).
This works on a `glimmer` launch, and on a phone launch after "Show on glasses", where the strokes
go to the glasses' display.

The glasses' D-pad is `projection-dpad-N` (`KEYBOARD | DPAD`) on each glasses display: D-pad keys
sent there come from it, after the window leaves touch mode. In the glasses display's window the
arrow keys swipe and Enter or Space taps, as the touchpad. What reaches the app on the real pair is
still unverified; see Input above.
