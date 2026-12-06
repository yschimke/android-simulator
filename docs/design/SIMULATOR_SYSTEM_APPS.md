# Design: stand-ins for the apps a device comes with

Status: code-less stand-ins landed, and real clock and Settings apps in the release (see [Pickers, sharing and other apps](../SIMULATOR.md#pickers-sharing-and-other-apps)).

## The problem

Apps expect an emulator's own apps to be there: Settings for the app details and notification
screens, a clock for `SET_ALARM`, Contacts for `PICK`, Messages for `smsto:`, Calendar for an
event, a gallery, Maps for `geo:`, the Play Store for `market:`. An app that checks
`resolveActivity` first hides or disables the feature when nothing resolves; one that doesn't
throws `ActivityNotFoundException` on a device, and here leaves only an `error` event. Before this,
the simulator had code-less stand-ins for the pickers, camera, share sheet, browser, dialer and
email, and nothing for the rest.

## Should the stand-ins be APKs?

No, not by default. In the simulator an APK is a process: every app runs in a simulator JVM of its
own (`--install`, `--apps`), with a dex-to-jar conversion on its first start and its own Robolectric
sandbox. That is a JVM per stand-in, which would be most of a run's memory and startup, for apps
that are almost never opened.

And an APK would not get the app anything more. What an app needs from a system app is:

1. **To be resolvable**: a package with the right intent filters, signed with the platform key,
   which is all `resolveActivity`, `queryIntentActivities`, `getPackageInfo` and a browser picker
   look at.
2. **A deterministic answer an agent can drive**: a `handoff` event with what the intent carried,
   and `RESULT_CANCELED` (or a `pick` that waits for the agent's answer). An APK stand-in would
   produce the same answer with two more hops (the device bus and another JVM's lifecycle).

The APK route stays open where an app needs a *real* other app: shared state across apps
(a contacts provider several apps read), or real screens to drive. That already works: an AOSP or
F-Droid APK given with `--install` or `--apps` replaces the stand-in of the same package, and any
other app that handles the intent takes it first. So the tiers are:

| Tier | Cost | What the app sees |
| --- | --- | --- |
| Stand-in (default) | nothing at run time: a few `PackageManager` entries | the package resolves; the intent is a `handoff` / `systemUi` / `pick` event |
| A stand-in with behaviour (follow-ups) | in-process code in `:simulator-core` | as above, plus the state change a device makes (below) |
| A real APK (`--install`, `--apps`) | a simulator JVM, started when needed | the real app, its screens and providers |

## Will in-process stand-ins pollute the class path?

Not as built, and the rule that keeps it so is the one `:simulator-core` already follows:

- **No class of a stand-in exists.** Its component (`com.android.deskclock.HandleApiCalls`) is a
  name in `PackageManager`, not a class: nothing is loaded into the app's sandbox class loader, so
  nothing can shadow or collide with an app's own class of that name. Starting one goes to the
  system handlers (`Navigator.addSystemUi`), never to `ActivityController`.
- **What runs in-process is plain Java against `android.jar`.** The simulator's own code shares the
  app's class loader. `:simulator-core` has no Kotlin stdlib, androidx or Compose for exactly this
  reason: a second copy, at another version, next to the app's would break one of them. A stand-in
  that grows a screen (as the device browser's `BrowserActivity` did) has to be framework views in
  `ee.schimke.composeai.simulator`. One that needs a richer UI than that is the point to make it an
  APK.
- **The packages are visible, as on a device.** `getInstalledPackages` lists them and their filters
  resolve, which is the device's behaviour, not pollution. One difference: `PackageVisibility`
  filters only the device's other apps (`--install`), so an API 30+ app sees the stand-ins without
  a `<queries>` entry, where a device would hide most of them from `resolveActivity` (never from
  `startActivity`). That is lenient: it can hide an app's missing `<queries>`. A follow-up below.

## What landed

- `SystemApps` installs Settings (the `Settings.ACTION_*` screens, with and without `package:`),
  Clock (`AlarmClock`), Contacts, Messages, Calendar, a gallery, and on a Google image Maps; the
  dialer takes `CALL` and the camera its launch actions. `PlayServicesPackages` gives the Play Store
  its `market:` activity.
- They follow the form factor (a watch has Settings and the clock; Contacts, Messages, Calendar, the
  gallery and Maps are a handheld's) and the system image (no Maps or Play Store on AOSP).
- A stand-in is not installed over a package that is already there (an `--install`ed APK or the app
  itself).
- The `startActivity` command (`am start`) hands a stand-in's intent to the system handlers instead
  of failing on its missing class: `am start -a android.intent.action.SET_ALARM` is a `handoff`.

## Real stand-ins in the release

The clock and Settings are now real apps (`system-apps/clock`, `system-apps/settings`), prebuilt as
bundles in the release's `lib-apps/` and installed on a phone of several apps, each started only
when needed. They are the APK tier above, without its costs: no conversion at run time (a bundle),
and no JVM until something opens or calls into one (lazy, as `--apps`' apps are).

- **Where they run.** On the device's bus, which only the multi-app launch has. A single app's
  launch runs one simulator JVM, and adding the bus to it would change every mode that launch
  supports (the window-only run, `--desktop`, `--instrument`, `--standby`); `--system-apps` opts
  a single app in.
- **What they can change.** Their own state only. A Settings request answered Allow returns
  `RESULT_OK` but cannot set the asking app's battery optimisation or exact-alarm grant: that is the
  asking app's simulator's. The in-process follow-ups below are still the way to that.
- **Which platform.** A bundle's classes are converted against the build machine's `android.jar`,
  and run on Robolectric's `android-all` like any conversion, so a bundle is not refused for
  another platform: `bundle.json` records it, and only the converter and shared-library stamps are
  checked. Converting one APK against `android-36` and `android-37.0` gives the same classes (the
  local-variable slots of about a fifth of them used to differ, from the order of an identity-hashed
  set; they are now numbered in the order the code uses them).
- **Shrunk.** Each is an R8-minified release build, about 1 MB as an APK and 3.5 MB as a bundle.
  That needed the converter to follow a constructor R8 inlined through loops and branches
  (`ApkClassConverter.allocatedTypes`); before, the converted classes failed the JVM's verifier
  ("Call to wrong `<init>` method") and the apps shipped unshrunk, about 22 MB each as bundles.

## Settings that change the asking app

On an emulator, Settings changes another app's state through privileged system APIs, and
`system_server` holds that state. Here each app's simulator holds its own, so the protocol is three
steps:

1. **Each app's settings, where its calls read them** (done: [App settings](../SIMULATOR.md#app-settings)).
   `AppSettings` holds battery optimisation, exact alarms, overlays, write settings, unknown
   sources, all-files access, full-screen intents, notifications and channel importance, with the
   broadcasts a device sends, an `appSettings` command, adb's `appops set` and `dumpsys deviceidle
   whitelist`, and a `restart`'s snapshot.
2. **Settings calls the platform's privileged APIs, and the device's bus carries them** (next):
   `AppOpsManager.setMode`, `PowerExemptionManager.addToPermanentAllowList`,
   `PackageManager.grantRuntimePermission` and `NotificationManager`'s per-package calls, called by
   reflection in the Settings app. In a system app's simulator each is a bus request to the target
   app's simulator, which applies it as `appSettings` does. The target checks the caller as a
   device checks those APIs' signature permissions (`MANAGE_APP_OPS_MODES`, `DEVICE_POWER`,
   `GRANT_RUNTIME_PERMISSIONS`): the caller must be signed with the platform key. The decision is a
   platform test key checked into the repo, as AOSP publishes its test keys, with the stand-in
   platform certificate derived from it and the system apps signed with it, rather than treating
   whatever is in `lib-apps/` as privileged: a real AOSP Settings given with `--apps` and signed
   with that key would work the same way.
3. **The device-wide next alarm**: the clock's `setAlarmClock` seen by every app's
   `AlarmManager.getNextAlarmClock`, with `ACTION_NEXT_ALARM_CLOCK_CHANGED`.

## Follow-ups: stand-ins with behaviour

Each is a small in-process answer instead of `RESULT_CANCELED`, where a device changes state an app
then reads:

- **Settings' permission screens** answered by policy, as `pick` is: `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`
  (then `PowerManager.isIgnoringBatteryOptimizations`), `REQUEST_SCHEDULE_EXACT_ALARM` (the
  `alarms exact` grant), `MANAGE_OVERLAY_PERMISSION` (`Settings.canDrawOverlays`), and the
  notification settings (`areNotificationsEnabled`, a channel's importance).
- **Contacts `PICK`** answered from a contacts provider seeded by a `--state` fixture, returning a
  contact or phone URI the app can query.
- **Gallery `PICK`** through the `pick` command's `media` kind, as `PICK_IMAGES` is.
- **Clock** recording the alarm or timer it was asked for (`SET_ALARM` with `SKIP_UI`), for an agent
  to check, and `AlarmManager.getNextAlarmClock`.
- **Package visibility** for the stand-ins: hidden from an API 30+ app's `resolveActivity` and
  `queryIntentActivities` unless its `<queries>` names the intent or package, as on a device. This
  catches the common missing-`<queries>` bug, so it is worth having, behind the same rules
  `PackageVisibility` applies to `--install`ed apps.
- **Launcher entries** for the stand-ins (Settings, Clock, …) on the phone home screen, once
  opening one has something to show.
