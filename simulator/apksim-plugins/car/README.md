# The car plugin

An app of the Car App Library (`androidx.car.app`) draws nothing itself: its `CarAppService` sends templates to a host,
Android Auto on a phone or the templates host of Android Automotive OS, which is another app and is not here. `car show`
is that host. The bridge passes this plugin to apksim only for a car app, and an app is not told that a car is there otherwise.

## The session (`CarHost`, `CarWire`)
- **The library's wire format, not its classes.** A template arrives as nested Bundles of class and field names
  (`Bundler`), and the interfaces are AIDL with fixed numbers. `CarWire` reads and writes both, so nothing is looked up
  in the app: its R8 build works as its debug build does (the library keeps those names, as a real host has a copy of
  its own), and any version of the library.
- The service is bound as a host binds it, then `getAppInfo`, the handshake, `onAppCreate`, `onAppStart`, `onAppResume`
  and `getTemplate`, which is asked again after each `invalidate`. The handshake gives the app's own package, which every
  `HostValidator` lets in, and the newest API level the app knows.
- Pausing, a change of configuration (`onConfigurationChanged`, no new activity) and leaving reach the session.
- `startCarApp` with the app's own service is `onNewIntent`; `NAVIGATE` and `geo:` open a page that says where to, and a
  phone number one for the call: the car's own apps are not here. Any other intent starts the activity.
- `ConstraintManager` answers the library's defaults (lists of 6, 3 routes, panes of 4). `NavigationManager`'s calls are
  taken and shown nowhere.
- A screen that throws ends the app, as on a device; the log says which call it was. A call the app answers with a
  failure is shown on the screen and in `car`'s status.

## The screen (`CarScreen`)
`HostActivity` is on the app's own stack (`PluginContext.showScreen`): taps, `nodes`, screenshots, `settle` and Back
work as on any screen. It draws the List, Grid, Pane, Message, LongMessage, Search, Tab, SignIn, SectionedItem,
PlaceListMap, PlaceListNavigation, RoutePreviewNavigation, MapWithContent, Map and Navigation templates, with their
actions, toggles, spans (distance, duration, colour, icon, click), alerts and toasts.
- **The map** is the app's own (`AppManager.setSurfaceCallback`): it draws on a `SurfaceView` behind the template. It is
  told the size, the area the template leaves uncovered, taps, and drags once the app's pan button is pressed.
- A template it does not know is a line of text that names it.

`car` says the service, template, title, alert and number of templates; `car info` is one line of JSON for programs.
An app without a launcher activity needs `--no-activity`; `--device auto` is a car's screen, though any device will do.

## What was checked
`check.sh` drives [`samples/car-templates`](../../../samples/car-templates), its R8 build, on apksim: lists, a map beside a
list, navigation, search, tabs with a pane, sign-in, sections, alerts, the map's pixels, `startCarApp` and a screen that
throws. The other templates were looked at once with an app's samples or not at all: Grid, LongMessage and the older map
templates have no check. The look is this host's own, not compared with
Android Auto's.

## Not done
The microphone (`CarAudioRecord`), car hardware (`CarHardwareManager`'s requests are taken and never answered),
`MediaPlaybackTemplate`, a QR code sign-in's picture (its address is shown), limits while driving (every list is shown
whole, and no template count is enforced), the trip on a cluster, zoom by pinch, a host map in PlaceListMap (a plain
ground with the places' markers). Car apps in `--instrument` runs have the library's own test host, which needs none of
this.
