# The XR plugin

With this plugin apksim is an Android XR headset: an app of Jetpack XR (SceneCore, ARCore for Jetpack XR, Compose for XR)
that asks for Full Space has its panels in a room in front of the screen. The app brings those libraries itself. What the
headset brings is here: its system library, its OpenXR runtime and its compositor. The bridge passes the plugin for the
`xr` form factor only; on any other launch an app sees no headset, as on a phone.

The display is the Home Space panel: 1024 x 640 dp at 320 dpi, the Android XR emulator's, without system bars
(`--device 1024x640@2 --status-bar off --nav-bar off`).

## What the app sees
- **Features**: `android.software.xr.api.spatial` and `.openxr`, with the input ones.
- **Build.FINGERPRINT**: Jetpack XR takes "robolectric" for no headset. A launch has `apksim/headset`; a test run keeps
  the field, for Compose's test idling, and only reads in the library's own packages see another, so an app shrunk by R8
  may get no session in a test run.
- **`com.android.extensions.xr`**: the system library, version 1 of its API. Jetpack XR uses the newer
  `android.extensions.xr` only from version 2 on. Most classes are plain values; `XrExtensions`, `Node` and
  `NodeTransaction` are the doors to `XrScene`. The descriptor's `appPackages` shows them to the app.
- **Natives** (`XrNatives`): Jetpack XR's own `.so` files need the headset's OpenXR loader, so they are not loaded. apksim
  has the native methods of the descriptor's `nativePackages` answered here, by class name, which R8 keeps for a class
  with natives. `Perception` answers those about the room; those of the 3D renderer (Impress) get numbers for what they
  make, are told that what they load is loaded, and nothing is drawn.

## The scene (`XrScene`, `SceneNode`)
A session per activity: the root node, the window's node, and the tree below them. A transaction's changes are applied
together, on the thread that applies them. A panel is a `SurfaceControlViewHost`'s view.
- A node that was never told whether it is visible shows nothing itself and does not hide what is below it: the rows and
  columns of Compose for XR are such nodes. An entity without a parent is in no scene, so its panel is not shown.
- 1000 dp are a metre. As a `WindowScene` it lists the panels in the window's place, the far ones first; each has its own
  matrix, through which apksim draws it, gives its nodes their bounds and sends it touches, so a panel seen from the side is
  pressed where it is seen. Bounds are the rectangle around the turned panel.
- A menu that reaches over its panel's edge is still on that panel, and a dialog of the activity is where its main panel
  is or, hidden by the app, would be. A touch in the room, on no window, reaches no window.
- State, visibility and transform callbacks tell the app what changed. `requestFullSpaceMode` is granted to the activity in
  front only, and `android.window.PROPERTY_XR_ACTIVITY_START_MODE` is followed, as is `createBundleForFullSpaceLaunch` for
  an activity the app starts.

## The room (`Room`, `Perception`)
A floor 1.2 m below the origin, three walls and a table, drawn as lines and given to the app as planes with their labels.
Hit tests against them are answered. Anchors stay where they are put; a persisted one is written to the app's no-backup folder
and found by the next launch. The head is where `xr head` put it, 1.5 m in front of the origin at first. It is not the
screen's view, which `xr view` turns, so a picture can show the panels from the side while the app thinks it is looked at from
the front.

## `xr`
`xr` (the space, panels and view), `xr info` (JSON), `xr space home|full`, `xr view [YAW] [PITCH] [DISTANCE]`, `xr focus
PANEL|none` (one panel alone, filling the screen: the way to read a small one), `xr guides on|off`, `xr passthrough 0-1`, `xr
head X Y Z [YAW] [PITCH]`, `xr move PANEL X Y Z`, `xr resize PANEL W H` (metres; only a panel the app lets the user move or
resize, which hears a start, a middle and an end), `xr anchors [clear]`, `xr reset`.

## What was checked
`check.sh` drives [`samples/xr-panels`](../../../samples/xr-panels), its R8 build (SceneCore and ARCore for Jetpack XR 1.0.0,
Compose for XR 1.0.0-rc02), on apksim: Home and Full Space, panels pressed and typed in from the front and the side, move and
resize, passthrough heard by the app, an activity started in Full Space, planes, head, an anchor, a spatial row with an orbiter,
Back, and pixels. Nothing was compared with a headset or the Android XR emulator: the default sizes, the metre and the room
are this device's own.

## Not done
- Full Space in a test run (`--instrument`): apksim has no activity in front there, so `requestFullSpaceMode` answers "not
  allowed".
- 3D: glTF models, meshes, stereo or spherical video (`SurfaceEntity`) and environments are not drawn. An app is told they
  loaded. Spatial sound has not been tried.
- Hands, eyes, faces, depth, objects, images, QR codes and geospatial tracking: configuring them fails, as on a device without
  them.
- Dragging a panel by its frame with the pointer (`xr move` does it), an activity in a panel (`ActivityPanelEntity` stays empty),
  depth between panels that cut through each other (the nearer centre is drawn last).
- The mouse wheel, `uiautomator dump`, the inspector and the screen reader take a panel's own coordinates, not the screen's.
