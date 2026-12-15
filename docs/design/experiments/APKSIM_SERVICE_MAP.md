# Experiment: a service-usage map from apksim's `--trace-services`

**Status:** a time-boxed experiment (about two hours), December 2026. Evidence and a verdict, not a
design. The script is a spike: [`scripts/spikes/apksim/service_map.py`](../../../scripts/spikes/apksim/service_map.py).

## Question

`android apksim` (the Android CLI's hidden, experimental subcommand) runs an APK on the real AOSP
framework on a host ART, with `system_server` replaced by fakes in the app's process. Its
`--trace-services` flag records the calls the app makes to those fakes. Can that give, with no
hand work, a picture of which system services and methods an app really calls, and can a diff
against what the Robolectric simulator implements rank the simulator's gaps?

## Verdict

- **The trace is good.** One tab-separated line per binder call, with arguments and results, and a
  ready-made report of the calls apksim itself answered with an empty stub. It needs no parsing
  tricks and it cost nothing measurable to turn on. Building a per-app service surface from it is
  a 30-line job.
- **The diff against the simulator is not automatic.** The trace is at binder level
  (`INotificationManager.enqueueNotificationWithTag`); the simulator's coverage is at API level
  (a shadow of `NotificationManager.notify`). Joining the two by name needed a hand-written table
  of which classes sit in front of each interface and of renamed methods, and still only says "a
  method of this name exists". It cannot say whether the simulator's answer is right, or whether
  the call is even reached. On the samples it left 31 of 108 methods as candidates, and reading
  the top ones found no confirmed gap.
- **The useful product is smaller than the question.** Ship the *surface* (what the app asked the
  system for, and what apksim could not answer) as a section of the triage report, and get the
  simulator's side from the simulator itself: a trace of the calls its own null proxies answered.
  That second trace is the real ranked gap list; apksim's is the reference to read it against.
- **Not a CI gate yet.** apksim is hidden behind an environment variable, the trace format is
  undocumented, and the samples' surfaces are almost entirely framework start-up traffic.

## Method

Everything ran on Linux x86_64 with Android CLI pack `1.1.17205650` (droidsim 0.1.0, framework
`android-17.0.0_r1`, API 37, software renderer because the host has no `libEGL`), against `main` at
`a290e32`.

1. **What the flag records.** `--trace-services[=FILE]` writes `FILE` while the app runs and
   `FILE` with `.report` in place of `.trace` when it exits:

   ```
   # droidsim service trace (P4.3): one line per call to a droidsim fake service
   # seq	ms	thread	interface	method	kind	args	result
   8	124.411	main	INetworkManagementService	setUidCleartextNetworkPolicy	impl	(10000, 0)	void
   30	394.089	WM.task-1	IJobScheduler	getAllPendingJobsInNamespace	impl	("androidx.work.systemjobscheduler")	android.content.pm.ParceledListSlice@97fe6d7
   70	…	main	IUsbManager	getDeviceList	default	(Bundle[{}])	…
   ```

   `kind` is `impl` (one of the 53 hand-written services answered), `default` (an empty stub, or a
   method a hand-written service does not have, answered with a default) or `threw`. Long values
   are cut with their length (`...(988)`). The `.report` file counts calls per method and lists the
   `default` ones as `UNIMPL`, with the first arguments seen. The logcat line
   `service registry installed: 264 services (53 hand-written [...], 210 empty)` names the
   hand-written services.

   What it does not record: anything that is not a call to a service in `ServiceManager`. A content
   provider's queries (`settings`), sensors, native code, intents after they are sent, and anything
   a manager answers in the app's process are invisible.

2. **The runs.** `build-brief ./gradlew :samples:<name>:assembleDebug` for 16 samples, then for
   each APK:

   ```sh
   ANDROID_CLI_APKSIM=1 android --no-metrics apksim -- app.apk --headless --timeout 40 \
     --instance drv-<name> --fresh --trace-services=$PWD/<name>.trace
   ```

   once left alone for 20 s ("launch"), and once driven through `apksim input`: ten taps on a grid,
   a swipe, `text hello`, `rotate`, `key BACK`, then `ctl <instance> quit` ("driven"). No other
   v2-signed APK was available here: the release's own `clock.simapp/app.apk` fails apksim's
   signature check (`INSTALL_PARSE_FAILED_NO_CERTIFICATES`).

3. **The map.** `service_map.py` reads the traces and writes, per run set: calls per app, the
   services each app looked up, and one row per interface and method with its apps, calls, apksim
   kinds and a coverage guess.

4. **The coverage guess**, in the order tried:

   | Coverage | Meaning | Found by |
   | --- | --- | --- |
   | `plumbing` | start-up and window traffic that Robolectric drives itself (`IServiceManager`, `IActivityClientController`, `IWindowSession`, `attachApplication`, …) | a hand-written list |
   | `stand-in` | the simulator serves or hooks the binder | a main source under `simulator/` names the interface |
   | `shadow` | a shadow has a method of that name | the simulator's `@Implements` sources, then the constant pools of Robolectric's `shadows-framework` classes, for the classes in front of the interface (hand-written table) or naming it, under the binder name or a hand-written alias |
   | `delegate` | Robolectric's `ServiceManager` answers from a delegate object | `ShadowServiceManager`'s bytecode |
   | `quiet-default` | the interface is known to Robolectric but no shadow was found by name: if reached, a proxy answers null, zero or false | `ShadowServiceManager`'s bytecode, or any class naming the interface |
   | `missing` | nothing names the interface | none of the above |

   ```sh
   python3 scripts/spikes/apksim/service_map.py traces/*.trace --repo . \
     --shadows-jar ~/.local/share/android-simulator/1.6.0/lib-robolectric/shadows-framework-4.18.1.jar
   ```

## Results

### The surface

| | Launch (20 s) | Driven |
| --- | ---: | ---: |
| Apps that produced a trace | 15 of 16 | 15 of 16 |
| Calls | 1,308 | 2,309 |
| Distinct interface.method | 85 | 108 |
| Interfaces | 28 | 30 |
| Calls per app | 69 to 112 | 69 to 260 |

Driving the apps added 23 methods. Eight of them are activity lifecycle calls from `rotate`, `back`
and `quit`. The rest came from focus and clicks: `IAudioService.playSoundEffect`,
`IAutoFillManager.addClient`, `IInputMethodManager.getImeTrackerService`,
`IActivityTaskManager.startActivity`, `IActivityManager.unregisterReceiver`.

Calls in the driven runs, by coverage guess:

| Coverage | Methods | Calls |
| --- | ---: | ---: |
| missing | 3 | 55 |
| quiet-default | 28 | 561 |
| shadow | 45 | 721 |
| stand-in | 3 | 17 |
| plumbing | 29 | 955 |

41% of the calls are plumbing, and most of the rest is the same on every app: 11 of the 15 apps
make between 144 and 166 calls. `gl` (69) and `interop-client` (85) crashed early. Only
`debug-tools` (260: shortcuts, notifications, a second activity) and `sysui` (199: app widgets,
notifications) stand out.

### A sample of the map: `samples/clock`, driven

166 calls, 68 methods, 21 services looked up. The rows that are not plumbing and are either called
more than twice or specific to this app:

| Coverage | Interface | Method | Calls | Evidence |
| --- | --- | --- | ---: | --- |
| missing | INetworkManagementService | setUidCleartextNetworkPolicy | 3 | |
| missing | IPackageManager | getSdkSandboxPackageName | 2 | |
| quiet-default | IVoiceInteractionManagerService | notifyActivityEventChanged | 8 | "voiceinteraction" proxy |
| quiet-default | IUiModeManager | addCallback | 4 | "uimode" proxy |
| quiet-default | IDisplayManager | registerCallbackWithEventMask | 4 | ShadowDisplayManagerGlobal names the interface |
| shadow | IDisplayManager | getDisplayInfo | 25 | ShadowDisplayManagerGlobal |
| shadow | IActivityManager | checkPermissionForDevice | 4 | ShadowActivityThread (alias `checkPermission`) |
| shadow | IPackageManager | getComponentEnabledSetting | 3 | ShadowApplicationPackageManager |
| shadow | IPackageManager | getPackageInfo | 3 | SimulatorShadowPackageManager.java |
| shadow | IJobScheduler | getAllPendingJobsInNamespace | 1 | ShadowJobScheduler (alias `getAllPendingJobs`) |
| shadow | IJobScheduler | schedule | 1 | SimulatorShadowJobScheduler.java |
| shadow | IAlarmManager | set | 1 | ShadowAlarmManager |

The three rows that say something about *this* app are the last three: WorkManager's job and the
weekly alarm. apksim's own log adds what the trace cuts off:
`DROIDSIM-RUN alarm-set id=1 type=RTC_WAKEUP exact=false repeat=604800000`.

### Ranked gap candidates

Ranked by apps, then calls. "Reading" is what the framework does with a null, zero or false answer,
from the source and from which names Robolectric's shadows carry. **None of these was run in the
simulator to confirm it.**

| # | Call | Apps | Calls | Guess | Reading |
| ---: | --- | ---: | ---: | --- | --- |
| 1 | `IVoiceInteractionManagerService.notifyActivityEventChanged` | 15 | 116 | quiet-default | A one-way notification from `Activity`. No effect on the app. Not a gap. |
| 2 | `IUiModeManager.addCallback`, `getContrast`, `getForceInvertState`, `removeCallback` | 15 | 133 | quiet-default | `ShadowUIModeManager` has `setContrast` but no `getContrast`: whether the getter is answered from a field or from the proxy (0, standard contrast) was not checked. A contrast or force-invert *change* would not reach a listener registered through a null proxy. A candidate only if an app's behaviour depends on contrast. |
| 3 | `IDisplayManager.registerCallbackWithEventMask`, `getOverlaySupport`, `getPreferredWideGamutColorSpaceId` | 15 | 82 | quiet-default | Probably a false positive: Robolectric's `ShadowDisplayManagerGlobal` supplies its own `IDisplayManager`, and the simulator's rotation and folds depend on it. The method names differ from the shadow's. |
| 4 | `IAccessibilityManager.addClient`, `getFocusColor`, `getFocusStrokeWidth`, `getRecommendedTimeoutMillis` | 15 | 60 | quiet-default | Neither Robolectric's nor the simulator's `AccessibilityManager` shadow has these names. A zero stroke width and colour would make the accessibility focus ring invisible; a zero timeout means "no override" and is harmless. Worth one check with a screen reader enabled. |
| 5 | `IInputMethodManager.addClient`, `startInputOrWindowGainedFocus`, `getImeTrackerService` | 15 | 63 | quiet-default | Robolectric shadows `startInputInner`, which is in front of the second; the simulator has its own `text` path. Probably covered. |
| 6 | `IPackageManager.getSdkSandboxPackageName`, `INetworkManagementService.setUidCleartextNetworkPolicy` | 15 | 54 | missing | Both are `ActivityThread` bind-time calls: plumbing the hand-written list missed. Not gaps. |
| 7 | `IInputManager.getInputDeviceIds`, `registerInputDevicesChangedListener`, `getVelocityTrackerStrategy` | 12 | 36 | quiet-default | Not in `ShadowInputManager` or `ShadowInputManagerGlobal` by name. An app that lists input devices (a game looking for a controller) would see none unless a shadow higher up answers. A candidate. |
| 8 | `ITextServicesManager.getCurrentSpellCheckerSubtype` | 4 | 17 | quiet-default | Robolectric has no `ShadowTextServicesManager`. Null means no spell checker, which is what a device without one says. Low. |
| 9 | `IAppWidgetService.getMaxBitmapMemory`, `notifyProviderInheritance` | 1 | 4 | quiet-default | `sysui` only. Zero for the first would make `RemoteViews` refuse every bitmap if it is reached. Unchecked. |
| 10 | `IAutoFillManager.addClient` | 1 | 1 | missing | The `autofill` service is looked up by every app and is not in Robolectric's `ServiceManager`; Robolectric has a `ShadowAutofillManager`. Low. |

The services table adds one more kind of evidence, with no name matching at all: the names apps
looked up that Robolectric's `ServiceManager` does not register.

| Service | Apps | Lookups | Calls traced |
| --- | ---: | ---: | ---: |
| accessibility | 15 | 15 | 60 |
| activity | 15 | 15 | 189 |
| autofill | 15 | 30 | 1 |
| display | 15 | 15 | 455 |
| netstats | 15 | 15 | 0 |
| network_management | 15 | 24 | 24 |
| package | 15 | 15 | 188 |
| content | 3 | 3 | 5 |
| activity_task | 2 | 2 | 3 |

Most of these are not gaps: Robolectric reaches `activity`, `package`, `display` and
`accessibility` through shadows of `ActivityManager.getService`, `ActivityThread.getPackageManager`
and the like, not through `ServiceManager`. That is the experiment's main negative result. **A
static join cannot tell "answered another way" from "not answered"**, and the two cases that matter
most (`activity`, `package`) are the ones it gets wrong.

For comparison, the existing triage report on two of the same APKs, on the released simulator
(1.6.0, three taps, 20 s), says `## Errors: None reported` for both `debug-tools` and `usb`. The
simulator's error report has nothing to say about quiet defaults today, which
[`SIMULATOR_ERRORS.md`](../SIMULATOR_ERRORS.md) already lists under "Next".

### Where apksim is the weaker backend

Calls apksim answered with a default (`UNIMPL` in its report), all runs:

| Call | App | In the simulator |
| --- | --- | --- |
| `IUsbManager.getDeviceList` | usb | `usb` is one of apksim's 210 empty services. The simulator shadows `UsbManager` and has a USB world. |
| `IAppWidgetService.setWidgetPreview` | sysui | `SimulatorShadowAppWidgetManager` names it. |
| `IActivityManager.getMyMemoryState` | datalayer-phone | `ShadowActivityManager` names it. |
| `IPackageManager.getPermissionControllerPackageName` | debug-tools | `ShadowApplicationPackageManager` names it. apksim also logged a `handleApplicationWtf` from `PermissionControllerManager` just after. |
| `IActivityManager.handleApplicationWtf`, `registerStrictModeCallback`, `IActivityTaskManager.registerBackgroundActivityStartCallback` | debug-tools | Notifications to the system. No effect. |

And what stopped a run:

| Sample | What happened | Why |
| --- | --- | --- |
| car | exit 2, `no-launcher-activity` | A car app has no launcher activity, and apksim has no car host. The simulator's `CarAppHost` runs it. |
| interop-client | crash, `ActivityNotFoundException` for `com.example.vault.action.PICK_SECRET` | The run installed one app. apksim's `install` can add a second package to an instance; that was not tried. The simulator runs both apps on one device. |
| gl | crash, `eglGetDisplay failed` | This host has no `libEGL`, and apksim's software renderer does not provide EGL to `GLSurfaceView`. The simulator has its own EGL stand-in. Not checked on a host with a GPU. |

Outside these traces, and known from apksim's own description rather than measured here: no Play
services, no Wear pairing, no multi-device bus.

## Could this be a CI tool?

As a **gate**, no, for now:

- apksim is hidden (`ANDROID_CLI_APKSIM=1`) and experimental. The trace's header carries an internal
  milestone tag (`P4.3`) and no version, and the report format is not documented anywhere the CLI
  ships.
- The first call downloads about 320 MB, and the pack is tied to the CLI version.
- apksim runs API 37; the simulator's default SDK is 36. Binder method names change between
  releases (`getService2`, `relayout2`, `registerReceiverWithFeature`), so a binder-level baseline
  breaks on every framework bump, for reasons that are not the app's or the simulator's.
- On the samples, the surface is mostly the framework's own start-up. A gate would mostly watch
  AOSP.

As a **report**, yes, cheaply. Effort, for one person who knows the code:

| Step | Effort | What it gives |
| --- | --- | --- |
| Capture the trace in `apksim-bridge` and return it from a `services` control command | 1 day | The surface on every surface the bridge already serves |
| A "System services" section in the triage report, from that | 1 day | The surface and apksim's `UNIMPL` list beside the simulator's errors |
| A services trace in the simulator: log the calls Robolectric's `ServiceManager` proxies answered with a default, in the same columns | 2 to 3 days | The simulator's real quiet defaults, with counts. This replaces the static guess |
| Join the two in `compare` | 1 to 2 days | Per call: apksim's answer, the simulator's answer, or "not made here" |
| A scheduled (not per-PR) job over the samples that uploads the maps as artifacts | 1 day | A trend, without a gate |

About a week for the whole chain; two days for the first two rows.

## How it fits android-simulator

### The surface

In order of preference:

1. **A section of the `apk_triage.py` report.** This is where it belongs first. Triage is already
   the "start from a report, not a log" loop ([`SIMULATOR_TRIAGE.md`](../SIMULATOR_TRIAGE.md)); it
   already takes taps and preferences, so a driven run needs nothing new; and its `## Errors`
   section is the thing a service map complements. The section holds: the services the app looked
   up, the non-plumbing calls ranked by count, and apksim's `UNIMPL` list. It should *not* hold the
   static coverage guess from this spike. `report.json` gets the same data for a script.
2. **A `services` command on the control channel**, defined in
   `docs/schema/android-simulator-control.schema.json` next to `errors`, with the same shape
   (`op`: `list` or `clear`; entries with a count). `apksim-bridge` answers it from the trace file.
   Later the Robolectric session answers it from its own trace. Because it is a control command,
   `simulator_command` reaches it with no new MCP tool, and so does the service on sim.coo.ee once
   it can run apksim at all.
3. **`compare`** (from the open apksim PR, #610) gains the join when both backends answer
   `services`. It already runs one APK on both backends with the same steps and writes
   `report.json`.
4. **A skill workflow**: one paragraph in the android-simulator skill, "when an app misbehaves and
   `errors` is empty, read `services`". Not a new skill.

Not a new CLI verb: `SimulatorMain.kt` already has `run`-style launching, `scenario`, `store`,
`remote` and, with #610, `apksim-bridge` and `compare`. A `service-map` verb would repeat
`compare`'s launch code to print one table. Not a new `simulator_*` MCP tool either, for the same
reason `errors` is not one. Not a sim.coo.ee feature until apksim is something the service can
install: a hidden subcommand with a 320 MB pack is not that yet.

### Which backend does which part

| Part | Backend | Why |
| --- | --- | --- |
| What the app asks the system for | apksim | The real framework makes the calls, at binder level, in about half a second from launch. Robolectric's shadows answer above the binder, so most calls never exist there. |
| What a real answer looks like | apksim, for its 53 hand-written services | The trace's `result` column. For the 210 empty services its answer is a default, and the report says so. |
| What the simulator fails to answer | Robolectric | Only the simulator knows which of its proxies answered with a default. A static guess from outside is wrong about the services that matter most. |
| Anything behind Play services, Wear pairing, the Data Layer, a second device or app | Robolectric only | apksim has none of them. An app that stops at a missing Google sign-in shows a surface that ends there. |

So the experiment should run on **both**, through the bridge and the `--backend <device>=apksim`
routing in #610, with the same steps: that is what `compare` already does for pixels. The apksim
half is useful alone and ships first. The Robolectric half is the one that produces a ranked gap
list.

### What it reuses

- **`apksim-bridge`** (`ApksimBridge.kt`, #610): it builds apksim's launch command line. Adding
  `--trace-services=<file in the session's temp dir>` is one flag, and the trace file is complete
  enough to read while the app runs (six seconds into a run the file held every call so far; only
  the `.report` waits for exit).
- **The control protocol**: `services` beside `errors` in the schema, generated into
  `docs/SIMULATOR.md` and `clients/python/android_simulator/commands.py` by
  `scripts/control_protocol.py`.
- **`scripts/apk_triage.py`**: its run loop, taps, `report.md` and `report.json`. It needs a way to
  run the APK on apksim (the bridge speaks the same channel `simulator_smoke` already drives) and
  one more section.
- **[`SIMULATOR_ERRORS.md`](../SIMULATOR_ERRORS.md)**: its "Next" asks for "more of the simulator's
  refusals", because "many shadows and stand-ins still answer with a quiet default". The
  Robolectric half of this work is that item, done for every service at once at the proxy, with
  the trace as the place to look and `ErrorReport` kept for the refusals worth a line.
- **This spike's script**: the trace reader and the tables. The `FRONTS` and `ALIASES` tables and
  the constant-pool reader should be dropped, not grown.

### The smallest first PR

On top of #610: `apksim-bridge` launches with `--trace-services`, a `services` control command
(schema, bridge, generated docs and Python client) returns the calls grouped by interface and
method with counts and kinds plus the looked-up service names, and `ApksimBridgeTest` covers it
with a canned trace. About a day. The triage section is the PR after.

What blocks or limits it:

- **#610 has to land first.** Everything here hangs off the bridge.
- **apksim is hidden and experimental.** The flag, the trace columns and the `P4.3` tag can change
  with any CLI update. The parser should refuse a header it does not know, by name, as the bridge
  does for launch arguments.
- **Platforms.** Verified here on Linux x86_64 only. The task brief says apksim also runs on macOS
  arm64; that and every other host are unverified. The command has to answer "apksim is not
  available on this host" as an ordinary error.
- **Signatures.** apksim checks v2 signatures as a device does. The release's code-less system
  apps do not install, so a report on one of them needs the Robolectric half.
- **One app, no launcher fallback.** A second package needs an `install` step, and an APK with no
  launcher activity needs `--activity`. The bridge does neither today.
- **API level.** apksim is API 37. A report should print it, so nobody reads `getService2` as
  something an API 36 simulator ought to answer.

### Should the service map be a section of the `apk_triage.py` report?

Yes for reading, no for capturing. The report is the right place to *show* it: the reader is
already there asking what the simulator refused, and a list of what the app asked for is the
missing half of that answer. But `apk_triage.py` should not grow its own apksim launcher or trace
parser. The capture belongs behind the `services` command so that triage, `compare`, MCP and a
scenario's `check` all read one thing. Triage then adds a section that calls `services` on
whichever backends the run used. Until the Robolectric half exists, the section should be titled
for what it is ("System services the app called, on apksim") and say plainly that it lists
requests, not simulator gaps.

## Not verified

- No gap candidate was confirmed by running the simulator. The "Reading" column is from source and
  from method names in Robolectric's class files.
- The coverage guess was not measured against ground truth. Known errors: it calls two bind-time
  calls `missing`, calls `IDisplayManager` listeners a quiet default when Robolectric supplies that
  binder itself, and calls `IAudioService` a `stand-in` because one simulator source imports the
  interface.
- Only this repository's samples were traced: small apps, no Play services, no native code beyond
  `gl`. A large third-party app would show a much less uniform surface; none that is v2-signed was
  available here.
- The driven runs used blind taps on a grid, not selectors, so they reach whatever happens to be
  under those points.
- Tracing overhead was not measured, and neither was whether the trace is complete under load or
  across a crash (the `gl` and `interop-client` traces do exist after their crashes).
- `threw` never appeared, so how a throwing service call is written is unknown.
- The `gl` crash was not checked on a host with a GPU, and `interop-client` was not rerun with the
  vault app installed in the same instance.
- macOS arm64, and the sim.coo.ee service, were not tried.
- The raw traces and the full generated map are not committed; the tables above are copied from
  them.
