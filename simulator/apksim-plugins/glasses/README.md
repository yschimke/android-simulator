# The AI glasses plugin

Two ways to run an app's screen for AI glasses on apksim, which the bridge chooses:
- **A phone with glasses connected** (`--glasses`): an app of Jetpack Projected (`androidx.xr.projected`) finds the device,
  starts activities on its display and hears of its battery, state and camera button. They run in the phone's process,
  beside the phone's screen. `glasses connect` and `glasses disconnect` do it while the app runs.
- **The glasses' own screen** (`--device glasses`, the `glimmer` form factor), for a Jetpack Compose Glimmer activity launched
  on its own. For apksim that is `--plugin-opt glasses.screen=device --device 450x394@1 --feature
  android.hardware.touchscreen=false --appearance dark`, without system bars. It is no projected device: the library's own calls
  throw there "Provided Activity is not running on a Projected device".

On any other launch an app finds no glasses, as on a phone.

## What the app sees (`GlassesCore`)
On a device, Glasses Core (`com.google.android.glasses.core`) makes a virtual device and answers two services. Here:
- **The device**: a `VirtualDevice` named `ProjectionDevice-...` with a display named `ProjectionDisplay` (450 x 394 px at 160
  dpi), as the library looks for them, and the display categories `xr_projected` and
  `android.hardware.display.category.XR_PROJECTED`. The display, the activities on it and their drawing are apksim's
  (`PluginContext.addDisplay`; its `docs/internals/plugins.md`).
- **`IProjectedService`** (`androidx.xr.projected.ACTION_BIND`): battery, device state, input events and window flags. A
  permission request is allowed at once, after which the library asks on the phone, by the phone's own prompt.
- **`IEngagementModeService`** (`ACTION_ENGAGEMENT_BIND`): visuals and audio on or off.
- Both are written against the library's stable AIDL, version 1, by transaction number: the app has its own classes of
  it, which R8 renames. A stand-in system package has them.

## `glasses`
`glasses` (state and activities), `info` (JSON), `nodes`, `shot FILE.png`, `tap`, `swipe forward|backward|up|down`, `key
up|down|left|right|center`, `back`, `camera` (its button: to the app's listeners, else its input receiver), `battery LEVEL
[charging]`, `active on|off`, `visuals on|off`, `audio on|off`, `connect`, `disconnect`. On the glasses' own screen, `nodes` and
`shot` are apksim's usual commands. `swipe` and `tap` are strokes on the touchpad (SOURCE_TOUCH_NAVIGATION), which Glimmer
turns into focus moves and clicks; `key` is the D-pad. `settle` may never settle while a Glimmer item has the focus, which goes
on glowing: use `wait`.

## What was checked
`check.sh` drives [`samples/ai-glasses`](../../../samples/ai-glasses), its R8 build (Jetpack Projected 1.0.0-alpha16, Glimmer
1.0.0-alpha22), on apksim: a start on the glasses, both screens used at once, the battery, camera button and visuals, the
touchpad, the D-pad, Back, `recreate()`, a cancelled result, `restart`, disconnecting and connecting again, pixels, and the
glasses' own screen. Nothing was compared with glasses or their emulator.

## Not done
- A touchpad stroke that no view takes is not turned into D-pad keys, as Android does for a touch navigation device.
- Test runs (`--instrument`): the plugin says that it connects no glasses there.
- The glasses' microphone, speakers and camera pictures: the list of audio devices is empty.
- What apksim does not do for a second display is listed in its `docs/internals/plugins.md`.
