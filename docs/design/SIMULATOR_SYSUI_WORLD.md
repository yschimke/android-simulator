# The system UI as a device process, not a copy in every app

**Status:** steps 1–7 built; step 6 was phase 2's spike (`--host-status-bar`, experimental), and
its findings are below. Every device has its world (`--no-world` runs none): its apps post their
notifications to the world's `NotificationService`, every shade on the device lists them all, and
the battery, networks and clock are the device's, not each app's. The rest proposes moving the phone's and the watch's system UI
(status bar, notification shade, heads-up, home screen, watch face host, tiles carousel) out of each
app's simulator into the device's world (`SIMULATOR_WORLD.md`). That is one owner per device, in the
host JVM that already runs, speaking the bus contracts in `SIMULATOR_WIRE_CONTRACTS.md`.
Notifications and the shade come first.

## The problem

On a device, SystemUI and the launcher are processes of their own. They hold the device's
notifications, draw the status bar from the device's state, and keep running whichever app is in
front. In the simulator they are code in `:simulator-mobile` and `:simulator-wear` that runs
**inside every app's Robolectric sandbox** (`PhoneSystemUi`, `HomeScreen`, `PhoneHome`,
`WidgetHost`, `WearSystemUi`, `WatchFaceHost`, `TileHost`). That has three costs:

1. **It is wrong on a device of several apps.** The shade lists "each notification the app has
   showing" (`SIMULATOR.md` → Status bar and notification shade): `NotificationStream` reads the
   shadow `NotificationManager` of its own JVM. App B's notifications are never in app A's shade,
   and they vanish when B's JVM exits, where a device keeps them until they are cancelled. The status
   bar draws the network, battery and clock of the app it is in. The system's own broadcasts
   (`TIME_TICK`, `CONNECTIVITY_CHANGE`) "are each app's simulator's", so two apps can show two
   batteries.
2. **It is copied N times and kept in step by broadcasts.** Every app draws its own home screen and
   tells the others its icons and label (`DeviceApps`'s `foreground` and `label` broadcasts). Each
   keeps its own copy of settings, the clipboard and the watch face palette (`settingsSync`,
   `clipboardSync`, `watchfacePaletteSync`). A joining app asks, and every app already there
   rebroadcasts its whole state to every app.
3. **It costs a Robolectric JVM even when no app needs one.** With no APK the device "boots to its
   system UI alone" (`android-simulator --help`): a simulator JVM on its own system package. One
   simulator JVM is 410–530 MB and seconds to start (`SIMULATOR.md` → Bundles), all of it to draw a
   home screen or a watch face.

## Options considered

**(a) Stand-ins in another language (Rust).** A small process speaking the bus contracts would cost a
few MB. But what makes a stand-in cheap is that it is *not a Robolectric sandbox*, not that it is not
a JVM. The host JVM (the CLI, the desktop app or the service) runs anyway and already hosts the device
bus's hub and the world, so a service there costs a thread and some heap. Rust would add a second
toolchain and, for UI, a second renderer, for no saving on a host that has a JVM. It pays off where
there is none: a browser or Wasm build, or many sessions packed onto one machine on sim.coo.ee. The
contracts keep that a port for later. **Not now.**

**(b) One JVM running several simulators.** Robolectric's statics are per sandbox class loader, so
several sandboxes in one JVM are possible in principle. But:
- most of a simulator's memory is per sandbox anyway: about 140 MB of instrumented framework class
  metadata, which no class loader can share, plus a 110–130 MB live heap;
- a lot of state is global to the JVM: about 330 `composeai.simulator.*` system properties configure
  a simulator, its stdout is its control channel, `Session` calls `System.exit`, and process death is
  simulated by ending the JVM (`ProcessDeath`);
- a native library binds to one class loader per JVM, so two apps could not both load
  `libflutter.so`, React Native's libraries or a SoLoader host build;
- the native graphics runtime (`GraphicsMode.NATIVE`) would have to be shown to serve two sandboxes;
- one app's OOM or hang would take the others down with it.

The saving is the JVM's own overhead, perhaps 100–150 MB of 530. **Rejected for apps.** It also does
not help the system UI, which needs no sandbox at all.

**(c) The system UI as a device process in the world.** **Chosen.** One owner per device holds the
system UI's state. Each app renders only what is its own and runs only its own intents. The system
UI's chrome is drawn from data. This is how a device divides the work. The repository already has
most pieces: the world (`:simulator-world`, plain Kotlin, in the host JVM), cross-app `PendingIntent`
tokens (`PendingIntentTokens`, which have to become durable, below), frames as data (`displaylist/1`, `DisplayLists`; RemoteCompose
`.rc` streams), and a UI drawn as Remote Compose documents outside the sandbox (`:simulator-controls-rc`,
played by rc-players' CMP player on the desktop and its TypeScript player on the service's pages).
The watch already works this way for faces: the app's face draws a frame and the host composites it
(`WatchFaceHost.Display.frame(Bitmap)`).

## Who does what

| Piece | Today | Proposed owner |
|---|---|---|
| The device's notifications: active list, ranking, groups, heads-up, snooze, timeouts | each app's `NotificationStream`, its own only | **world** (`notifications` service) |
| A notification's views (`contentView`, `bigContentView`, heads-up, custom `RemoteViews`) | inflated in the app's sandbox | **the posting app**: it inflates and draws them (only it has the resources and classes) and sends the drawing as `displaylist/1` |
| What a tap, an action, a reply or a dismissal does | in the app's sandbox | **the world** sends the notification's `PendingIntent` through a durable record it holds, which the creator runs (started if it has to be); replies and dismissals go to the owner by key |
| Status bar state: clock, radios, battery, notification icons | each app's `NetworkSim`, battery and clock | **world**: device state services, read by every app's managers (as `ThermalService` is) |
| Which app is on screen, the tasks, recents | `DeviceApps` broadcasts between apps | **world** (`activity` service: the `foreground` events become requests to it) |
| Home grid, icons, labels, placed widgets, shortcuts | every app's `HomeScreen` | **world** holds the layout; icons are already sent by each app; a widget is drawn by its own app, as a notification is |
| Drawing the chrome (bar, shade, home, heads-up, watch face frame, tiles carousel) | Android views in the app's sandbox | phase 1: the foreground app's sandbox, from the world's state; phase 2: the host, as Remote Compose documents |
| Watch face frames, complication data, tile layouts | `WatchFaceHost` / `ComplicationSourceClient` / `TileHost` in the watch app's sandbox, over bus ops | **world** hosts and binds; the face's, source's and tile's own apps render, as they do now over the bus |

## The contract: `sim-sysui/1`

Device-bus ops to and from the world (address `android`), in the envelope of `sim-device-bus/1`, with
values in `android-values/1` where they carry Android objects. First the notification ops (the
device's battery, networks and clock follow the `PendingIntent` records, below):

The schema is [`docs/schema/sim-sysui.schema.json`](../schema/sim-sysui.schema.json), with a sample
transcript of every op in [`fixtures/wire/sim-sysui.jsonl`](../../fixtures/wire/sim-sysui.jsonl).
`fixtures/test_wire.py` checks both. It also checks that a post carries every field the `notification`
command describes (`NotificationStream.describe`), so the two cannot drift apart.

| Op | From → to | Body |
|---|---|---|
| `notificationPost` | app → world | `package` and `key`; the key is the app-local one the `notification` command already uses (`NotificationStream.keyOf`: `<id>` or `<tag>:<id>`), and the pair names the notification on the device. Then the `notification` command's description of it, with richer types where the world needs them: `channel` is `{id, importance, name}` and not just an id (importance 0 is a blocked channel), and `contentIntent` / `deleteIntent` / each action's `intent` are `PendingIntent` references and not booleans. `shown` + `hiddenBecause` (decided by the app's simulator: channel blocked, `POST_NOTIFICATIONS` denied). Also `postTime`, `when`, `onlyAlertOnce`, `autoCancel`, `sortKey`, `visibility`, the `smallIcon` / `largeIcon` images, `fullScreenIntent`, `media` (for the shade's player), and `views`: `collapsed`, `expanded`, `headsUp`, each a self-contained `displaylist/1` frame at the width the app draws its own shade at (`widthPx`, `density`, `night`), with `hits` for the buttons. When those change (a rotation, a fold, night mode) the app draws them again and posts again |
| `notificationRemove` | app → world | `package`, `key`, `reason` (`cancel`, `timeout`, `snooze`) |
| `notificationList` | anyone → world | no fields: every notification on the device, in shade order, each its whole `notificationPost` body (what a shade draws from). A shade leaves out what its own process posted, which it has already; another process of the same app (an `android:process` service, a JVM of its own) is listed like another app's, and acted on by that process |
| `notificationAct` | app → world → app | a person's `act` on a notification (`package`, `key`) in the shade of the app on screen: `tap`, `action` (with its index, `action`), `reply` (with `action` and exactly one of `text` / `choice`), `dismiss` (`clearAll` for Clear all) or `click`: a control of the notification's custom view that sends a `PendingIntent` of its own (`setOnClickPendingIntent`), named by the card it was on (`view`) and its `notification_click` hit (`click`), which the owner finds again in the same card drawn again. The world sends the body unchanged to the process that posted it, which does what the `notification` command does, and passes on its reply: what sending the intent `started` (`activity`, `broadcast`, `service`; a shade closes for an `activity`), `{}` for a dismissal, or a bus error (an ongoing notification). Once the process that posted it has left, the world acts on it from its records (below) |

After each change to its list (a post, a removal, a process that leaves) the world broadcasts
`notificationsChanged` to every app, a bus `broadcast` frame with no answer, and each app's shade
lists the others' notifications again.

**`PendingIntent`s have to outlive the process that made them.** `PendingIntentTokens`, which
carries a `PendingIntent` from one app to another, cannot: the creating JVM keeps it in a static map,
and each token carries that JVM's random `DeviceBus.LIFE`. A restarted app answers a token from its
earlier life with `canceled`, rightly so for a binder, but wrong for a `PendingIntent`. On a device,
`system_server` owns a `PendingIntent` (`PendingIntentRecord`): its creator package, its kind
(activity, broadcast, service, foreground service), its request code, intent, resolved type and
flags. It survives the creator's death, and sending one starts the creator's process if it has to.
The world does the same:

| Op | From → to | Body |
|---|---|---|
| `pendingIntentRecord` | app → world | the record's fields above (`package`, `kind`, `requestCode`, `flags`), its intents in `android-values/1`; answered with a durable `id`. A record matching one the world holds by `(package, kind, requestCode, Intent.filterEquals)` of its last intent is that record, its flags and intents replaced: the creator's own `PendingIntent.get*` has applied `FLAG_UPDATE_CURRENT` / `FLAG_CANCEL_CURRENT` already |
| `pendingIntentCancel` | app → world | `id`: the app cancelled it, for every holder |
| `pendingIntentSend` | anyone → world | `id`, `code`, `fillIn` (an intent), `permission`; the world consumes a `FLAG_ONE_SHOT` record and asks the creator to run it, answering with its reply, or `canceled` for a record it does not hold |
| `pendingIntentRun` | world → creator | the record, `code`, `fillIn`, `permission`: the process that recorded it while it lives, else the app, which the hub starts first if it is installed but not running (`--apps`). The creator sends its own `PendingIntent` if it still holds it, or makes it again from the record (as mutable as it was), fills `fillIn` in as `Intent.fillIn` does unless it is immutable, and sends it as itself |

The creator applies the fill-in, not the world: `Intent.fillIn`'s rules (`FILL_IN_*`, selector,
clip data) are the framework's, and the creator has the framework.

**Done** for notifications ([`sim-sysui.schema.json`](../schema/sim-sysui.schema.json),
[`android-values.schema.json`](../schema/android-values.schema.json)): `AndroidValues` writes and
reads intents and bundles; `PendingIntentService` (`:simulator-world`) holds the records;
`WorldNotifications` records a notification's content, delete and full-screen intents and its
actions' before it posts, and the post names them `{id, mutable}`. A process that leaves keeps its
notifications in the world, but for a foreground service's (`foregroundService`), and the world
lists them without their `process`. A person's act on one while its process lives still goes to that
process (it keeps the app's own state: auto-cancel, the reply's `RemoteInput`, a custom view's
controls); once it has left, the world acts itself: a tap sends the content intent's record (and
removes an auto-cancel notification), an action its intent's, a dismissal removes it and sends the
delete intent's. A reply and a custom control's click need the app's own notification, which a new
process of it does not have: refused until the world can fill in `RemoteInput` results itself. Either
way, when what a tap or an action started is an activity of the other app, the shade's app hands
that app the screen (`DeviceApps.show`), as a device brings the started activity forward.

The device's state is the world's the same way (`DeviceStateService`):

| Op | From → to | Body |
|---|---|---|
| `deviceState` | anyone → world | no fields: each part of the device's state an app has set, `battery`, `network` and `clock`. An app joining the device makes its own state the parts there are, and sets the others from its own |
| `deviceStateSet` | app → world | parts an app changed, each whole: `battery` (`level`, `plugged`, `health`, a forced `status`, `present`, `powerSave`), `network` (the radios, `mode`, `associated`, `metered`, `cellular`, the bandwidth estimates, the apps' traffic's `latencyMs` / `kbps` / `block`, `lanHosts`, `dataSaver`; not an app's own HTTP replay) and `clock` (below) |

After each set the world broadcasts `deviceStateChanged`: the parts, and `by` whom, in the order it
took them. Every app, the one that set them too, makes its own state these, so two apps changing the
battery at once both end with the one the world took last. Each set is the state's next `version`,
which `deviceState` and `deviceStateChanged` carry: a reply and a broadcast travel separately, so an
app joining the device may hear a later change before the state it asked for, and keeps the later
part. A frozen clock is compared to the millisecond, a running one within a second. A part is what the `battery`, `network`
and `clock` commands set, and the app's simulator still keeps it where it did (`DeviceState`,
`NetworkSim`, `DeviceClock`): Robolectric's shadows answer the app's managers, which no binder
reaches, so the world decides what they say rather than answering them itself. Whatever changes a
part in an app (a command, its quick settings, a setting it wrote, its launch state) is sent on that
app's next cycle (`WorldDeviceState`).

Each app's simulator keeps its own clock on its own uptime, which another JVM does not share; the
host's wall clock it does. So a set clock crosses as `wallMillis` at the host's `at`, running at
`rate` from there unless `frozen`, with its `timeZone`, `is24Hour` and `autoTime`; `wallMillis` null
is the host's own time. An app follows a jump of more than a second with `ACTION_TIME_CHANGED`.
Each app then sends `TIME_TICK` as its clock enters a new minute, which is the device's minute. One
app's `clock advance` steps its own alarms and jobs through the time; another app's clock jumps
there as a `set` does, and its alarms due by then fire on its next cycle.

Still to come: `PendingIntent`s handed from app to app (`PendingIntentTokens`), alarms, widgets'
click intents and geofences, which have the same lifetime on a device; a new process's
`cancel` / `cancelAll` of a notification its earlier process posted, which its stream does not know
of yet; and cross-process `FLAG_NO_CREATE` lookups.

## Phase 1: one device list, drawn where it is drawn today

Keep `PhoneSystemUi` and `WearSystemUi` as they are, in the sandbox of the app on screen, and change
only where their list comes from:

- each app's `NotificationStream` stops being the model for the shade. It reports its own
  notifications to the world (`notificationPost` / `notificationRemove`) from the cycle that emits
  `notification` events today;
- the shade, heads-up and status bar icons of whichever app is on screen draw the world's list. Its
  own notifications keep inflating locally, as now. Another app's are replayed from their
  `displaylist/1` frames with `DisplayLists.replay`, which draws onto an Android `Canvas` and so works
  in any sandbox;
- taps, actions, replies and dismissals of another app's notification go through the world to their
  owner.

Screenshots, `hierarchy` ids (`notification_card`, `notification_action`, …), touch dispatch and the
`notifications` / `notification` / `statusBar` commands are unchanged. So are the system UI preview
shots (`.github/sysui/sysui_shots.py`, `wear_shots.py`): a device of one app must render exactly as
before, and they show it. What changes is a device of several apps: B's notification is in A's
shade. With `PendingIntent`s durable records in the world (above), it also outlives B's process,
and a tap starts B again.

Phase 1 also moves the status bar's sources (battery, connectivity, the wall clock's minute) into
world services. Then every app's managers and the bar agree, and `TIME_TICK` / `CONNECTIVITY_CHANGE`
are the device's.

## Phase 2: the chrome drawn by the host

The status bar, shade, heads-up, home grid and the watch's tiles carousel become Remote Compose
documents written in the world's process, as `:simulator-controls-rc` writes its panels. The device's
screen is then a composite of layers: the app on screen (its frame, or its display list), the system
UI's document, and the embedded app-owned pieces (notification views, widgets, a face's frame, tiles).
Frontends already play `.rc` (the CMP player on the desktop, the TypeScript or Wasm player on
sim.coo.ee).

What that buys:
- **The system UI alone needs no Robolectric JVM.** A device booted with no app, a home screen
  between apps, or an `--apps` device with every app stopped costs the host a document, not 410–530 MB.
- **No sysui code in the sandbox.** No `PhoneSystemUi` window per app, and no N home screens.
- **The browser draws the chrome itself.** It plays the document at its own scale, as display lists
  are meant to be used.

What it costs, and must be designed before it starts:
- **Screenshots and `hierarchy` span processes.** The composite is assembled by the host, not by
  one sandbox's window manager. The host merges the system UI document's semantics (its ids, the same
  `sim:id/...` names) with the app's hierarchy, offsetting each layer by its bounds.
- **Input routing.** A touch is hit-tested against the system UI layer first (the bar, the open shade,
  a heads-up card), then goes to the app, as `InputDispatcher` does with SystemUI's windows.
- **Clocks.** Each app's simulator has its own simulated clock (`clock advance` is per JVM). A
  composite of frames taken at different simulated times must say whose time it shows. The system UI
  takes the device's wall clock from the world. Phase 1 has no such problem, which is one reason to do
  it first.
- **Insets.** The app still needs the status bar's height and visibility (Robolectric's inset is
  switched on today). The world reports them, and each app's window manager applies them.

### Step 6: what the spike found

`--host-status-bar` (experimental) has the host draw a phone's status bar: `StatusBarDocument`
(`:simulator-sysui-rc`) is one `.rc` document with named values (`bar.time`, `bar.battery`,
`bar.charging`, `bar.wifi`, `bar.cellular`, `bar.airplane`, `bar.notifications`, `bar.dark`).
`StatusBarValues` sets them from the world's battery level, `clock` part and notification list.
The clock format, charging and the radios are taken from the app's `statusBar` answer: `is24Hour` (a
forced format, else its locale's), `charging` as the app's `BatteryManager` has it, and `wifi`,
`cellular` and `airplane` as its network model resolved them (captive portals, Wi-Fi back on in
airplane mode). Mirroring those models on the host would drift from them. `HostStatusBar` (`:simulator-cli`) plays the document headless
(`StatusBarRenderer`, rc-players' CMP player in an `ImageComposeScene`) and composites it over the
app's `screenshot`. The app's `PhoneSystemUi` keeps the bar's window but paints only the app's status
bar colour there (`composeai.simulator.hostStatusBar`, `statusBar` → `drawnBy`).

![The bar drawn by the app and by the host, for the same device state](evidence/host-status-bar/app-and-host.png)

What it showed:

- **Keep the sandbox's window as a proxy, and paint from the host.** Insets, input and `hierarchy`
  needed no merging for this layer. The window still gives the app its inset, takes the swipe that
  opens the shade, and is the `sim:id/status_bar` node with its content description. Only pixels move.
  The rest of phase 2 can start the same way: the host draws, and the sandbox keeps an empty window
  of the right size for its inset, input and node until the layer's input and semantics move too.
- **Cost, measured on a cloud Linux container.** The first bar in a fresh JVM takes 0.75–0.92 s
  (Skia's natives, Compose, writing the document) and adds about 90 MB RSS. Each later bar takes 2.7 ms.
  An app's simulator JVM is about 420 MB at `ready`. A device with no app would pay the host's 90 MB
  instead of a sandbox's 420 MB.
- **The player eases value changes.** A still bar needs about 300 ms of scene time after its values
  change, which is 20 frames of a headless scene (`StatusBarRenderer.FRAMES`), not one. A document
  for screenshots wants a no-animation mode, or values set without a transition.
- **The per-shot cost is the round trip, not the drawing.** A composited screenshot took about 300 ms
  against the app's 21 ms. About 250 ms of that was asking the app for `statusBar` (dark icons,
  covered by the shade or the lock screen, height). Drawing and compositing took about 20 ms. The app
  should push those few facts to the world when they change, so the host never asks on the shot's path.
- **libfaketime and a host renderer do not mix.** The shot scripts preload libfaketime into the whole
  CLI, with the wall clock stopped. The host's renderer then took 20–40 s a bar. Once the host draws,
  the scripts should stop the device's clock with the world's `clock` part (the bar reads it already)
  instead of preloading libfaketime into the host.
- **Notification icons need images in the document.** The bar marks notifications with dots. The
  app's bar draws each post's small icon, which the world already has as PNG (`smallIcon`). The
  document needs named images, or a host-side image per slot.
- **Only `screenshot` is composited.** Streamed frames (the desktop window, the browser host,
  `screenrecord`, `jpeg`, `vision`) still come from the sandbox alone, so they show the app's colour
  with no icons. Each frontend should play the document over the frame itself, as the desktop window
  plays the Controls panel. That is the next step, not a host-side composite of every frame.

The spike supports going on with phase 2. The memory saved is real, drawing is cheap, and leaving a
proxy window in the sandbox removes the hardest merging work for one layer at a time.

## The watch

- **Notifications.** The same registry feeds `WearSystemUi`'s stream and cards.
- **Bridging.** A paired watch on a device shows the phone's notifications. With the phone's
  notifications in its world, bridging is Data Layer frames between the two worlds, a minor version
  of `wear-datalayer/1`: frames of scope `world`, with the package `android`, which no app takes.
  Each world's `NotificationBridge` joins the pair's hub with a `hello` of that package (so the hub
  says `bye` when it goes). The phone's world sends `notifications`, every one it shows that is
  neither `localOnly` nor ongoing, after each change and to each world that joins; the watch's world
  lists them after its own, each with the `node` that bridged it, less what its watch apps'
  `bridgingConfig` (their `BridgingManager.setConfig`) excludes. An act on one names that `node`: the
  watch's world sends it as `notificationAct` to the phone's, which does it as an act from its own
  shade and answers with `notificationActResult`. So a dismissal on the watch cancels the phone app's
  notification, and its removal from the phone's list takes it off the watch.
- **Watch face, complications, tiles.** `WatchFaceHost`, `ComplicationSourceClient` and `TileHost`
  already split "who binds and hosts" from "who renders" over bus ops (`complicationActivate`,
  `complicationData`, `complicationTap`, …). Hosting moves to the world, and those ops stay as they
  are. Once phase 2 draws the chrome on the host, a watch booted with no app shows its built-in face
  without a simulator JVM.

## Out of scope

The soft keyboard, share sheet, picture-in-picture and the system dialogs stay in the app's sandbox.
They act on the app's own windows or are answered for it. `--home <launcher.apk>` (a real launcher
app) keeps working: the world's home is the default, and an installed home app replaces it, as on a
device.

## Plan

| Step | What | Size |
|---|---|---|
| 1 | `sim-sysui/1` notification ops as a schema (`docs/schema/`), with a transcript, as `wear-datalayer/1`. **Done:** [`sim-sysui.schema.json`](../schema/sim-sysui.schema.json) | 1 day |
| 2 | World `notifications` service; `NotificationStream` reports to it; `--world` only. Notifications of a process that leaves are dropped, as today. **Done:** `NotificationService` (`:simulator-world`) answers `notificationPost` / `Remove` / `List` and refuses an app acting for another package; `WorldNotifications` posts each change from `NotificationStream`'s cycle, in order, with intents as `PendingIntentTokens` references and no views yet. `NotificationServiceTest` replays the transcript's app → world requests against it | 2–3 days |
| 3 | Shade, heads-up and bar icons of the app on screen draw the device list; other apps' views as `displaylist/1`; interactions routed to owners. Evidence: a two-app shade before and after; existing sysui shots unchanged. **Done:** each app's `NotificationStream` lists the device's notifications (`notificationList`) on the world's `notificationsChanged` and shows the other apps' beside its own, as stand-in notifications built from their posts (`ForeignNotifications`). `PhoneSystemUi` draws each of its own app's cards for the world (collapsed, expanded, heads-up, with the buttons' `hits`) and posts them again when the display changes. It replays another app's cards in its shade and heads-up card, with a target over each button; without a drawing (a watch, a peer with no renderer) it inflates the stand-in. A tap, action, reply or dismissal of another app's notification, Clear all included, goes to its owner as `notificationAct`, and so does a tap on a custom view's own control (`click`), and the owner's answer comes back as a `notificationAct` event. The `notifications` and `notification` commands cover the whole device: another app's by `package` and `key`. The recorder balances its saves and restores however the drawing code nests them, so replay stays strict | 3–4 days |
| 3b | `android-values/1` intents, then durable `PendingIntent` records in the world (`pendingIntentRecord` / `Send` / `Run`), replacing `LIFE` tokens for notifications first; notifications then survive their app's process. **Done** for notifications (above): the transcript ends with B's process leaving, its player staying, and a tap in A's shade starting B again. Two processes of an app posting one key now behave as a device's one list: the later post replaces the earlier, and the earlier process's shade shows the later one | 3–4 days |
| 4 | Battery, connectivity and minute ticks as world services; the bar and every app read them. **Done:** `DeviceStateService` (`:simulator-world`) keeps the device's `battery`, `network` and `clock` (`deviceState` / `deviceStateSet` / `deviceStateChanged`, above); each app's `WorldDeviceState` sends a part it changed and follows the others'. Evidence: a `battery` and a `clock` command to one app, and a `network` command to the other, show in both apps' managers and status bars, whose clock now reads the device's clock rather than the host's | 2–3 days |
| 5 | Phone → watch notification bridging between worlds. **Done:** `NotificationBridge` (`:simulator-world`, above), one per world with `--pair`; posts carry `localOnly` and `bridgeTag`; `notificationList` and `notificationAct` carry a bridged notification's `node`; `bridgingConfig` from `WearCompanion`'s `BridgingManager`. Evidence: the phone sample's notifications on the paired watch sample's shade, and a dismissal there cancelling the phone's | 2 days |
| 6 | Phase 2 design spike: the status bar alone as an `.rc` document composited by the desktop host; screenshot, hierarchy and input merging for that one layer; measure a no-app boot. **Done** as `--host-status-bar` (experimental); findings in "Step 6: what the spike found" above | 1 week |
| 7 | `--world` on by default once the sysui shots and the paired evidence runs match. **Done:** a lone app gets a bus and a world of its own; a launch of several apps gets one per device; `--no-world` replaces `--world`, and an instrumented run has none. The sysui and wear shots match the `--world`-less ones (a few icons differ by anti-aliasing), and the paired run bridges the phone's notifications to the watch as `--world` did. Turning it on found one cost: each post drew its cards for other shades on the main thread, 0.6–2 s a notification, so the heads-up card was gone before the shot. A post now carries its drawing only when another app or another process of the app is on the device | — |

Steps 1–5 fix the bugs in "The problem" and need no new rendering path. Step 6 is where the memory is
saved, and it decides whether the rest of phase 2 is worth doing.
