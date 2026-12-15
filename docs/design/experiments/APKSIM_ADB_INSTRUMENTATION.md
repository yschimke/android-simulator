# Experiment: adb and instrumentation against apksim

A time-boxed experiment (about 90 minutes, 2026-12-15). It asks how far standard Android tooling
gets against the Android CLI's hidden `android apksim`, and how that would fit android-simulator.
Nothing here is production code.

## Verdict

- **The real `adb` works against apksim.** `android apksim -- adbd` is listed by the adb server as
  `emulator-5554`. `install`, `uninstall`, `shell`, `getprop`, `pm`, `am start`, `am instrument`,
  `input`, `logcat`, `push` and `pull` work.
- **androidTest suites run, today, with no new code.** `adb shell am instrument -w` ran this
  repository's `samples/accessibility` suite (AndroidJUnitRunner, Espresso, Compose UI test,
  UiAutomator): 18 of 20 tests passed in 23 s. AGP's own
  `./gradlew :samples:accessibility:connectedDebugAndroidTest` ran the same 20 tests against it and
  wrote its usual JUnit XML. The Robolectric simulator passes all 20.
- **The gaps are the screen and the sockets.** apksim's adbd refuses `screencap`, `uiautomator`,
  `screenrecord`, `adb forward` connections, `adb reverse`, `jdwp`, `app_process` and shell
  operators. So scrcpy and (by reading its requirements, not by running it) Maestro are blocked.
- **The simulator's adb front end already has what apksim's lacks**, and apksim has what the
  simulator's lacks (`am instrument`, several packages at once). The useful product is the
  simulator's virtual device in front of an apksim back end, not a second adb.

## Setup

| | |
| --- | --- |
| Host | Linux x86_64 cloud container, headless, software rendering |
| Android CLI | 1.1.17205650; `droidsim 0.1.0-bazel`, framework `android-17.0.0_r1` (API 37) |
| adb | 1.0.41, platform-tools 37.0.3 |
| App and tests | `samples/accessibility` debug APK and its `androidTest` APK (20 tests) |
| Robolectric side | `android-simulator` built from main (`:simulator-cli:installDist`), JDK 21 |

```sh
export ANDROID_CLI_APKSIM=1
android --no-metrics apksim -- adbd --port 5555 --headless --instance a11y -v
adb -s emulator-5554 install samples/accessibility/build/outputs/apk/debug/accessibility-debug.apk
adb -s emulator-5554 install samples/accessibility/build/outputs/apk/androidTest/debug/accessibility-debug-androidTest.apk
adb -s emulator-5554 shell am instrument -w -r \
  ee.schimke.composeai.samples.accessibility.test/androidx.test.runner.AndroidJUnitRunner
```

`--instance` matters. Without it, adbd puts each package in a sandbox named after the package, so
the test APK cannot see its target:

```
INSTRUMENTATION_STATUS: Error=Unable to find instrumentation target package: ee.schimke.composeai.samples.accessibility
INSTRUMENTATION_FAILED: ee.schimke.composeai.samples.accessibility.test/androidx.test.runner.AndroidJUnitRunner
```

With `--instance a11y` both packages are installed in `~/.apksim/run/a11y`, and `am instrument`
starts one VM that holds the app and the tests. That answers "the test APK and the app in one
process".

## 1. adb commands

"Simulator" is `android-simulator --adb --headless` (Robolectric), driven by the same `adb`. Where
the simulator column says "docs", the result is from `docs/SIMULATOR.md` and was not re-run.

| Command | apksim adbd | Simulator `--adb` |
| --- | --- | --- |
| `adb devices` | works: `emulator-5554 device product:droidsim_x86_64 model:droidsim`, found without `adb connect` | works: `emulator-5556 … model:Compose_Preview_Simulator` |
| `adb connect 127.0.0.1:5555` | works (a second transport to the same device) | works (docs) |
| `shell echo hi`, `id`, `uname`, `date`, `ls`, `mkdir` | works | works |
| `shell 'a; b'`, pipes | blocked: `droidsim adbd runs single commands only: shell operator ';' (docs/ADB.md 5.1)` | `;` worked here; pipes and `&&` are refused (docs) |
| `shell sh -c …`, `ps`, `pidof`, `service`, `content`, `monkey`, `run-as` | blocked: `<cmd>: not supported by droidsim adbd (docs/ADB.md)`, exit 127 | `ps` refused; `content`, `monkey -p pkg 1`, `run-as` work (docs) |
| `shell cat /system/build.prop` | blocked: `is outside adbd sandbox (/data/local/tmp and /sdcard only)` | not tried |
| `getprop`, `getprop ro.build.version.sdk` | works: `37`, `sys.boot_completed=1`, abi `x86_64` | works: `37` |
| `pm list packages`, `pm path`, `cmd package list packages`, `dumpsys package` | works, every installed package | works, but one app at a time |
| `pm list instrumentation` | works: `instrumentation:…test/androidx.test.runner.AndroidJUnitRunner (target=…)` | blocked: `pm list instrumentation is not supported` |
| `adb install` (streamed) | works, about 1 s: `Success: … uid=10000 versionCode=1 path=/data/app/…` | works, but the simulator boots again on the new APK, and installing the test APK replaced the app |
| `adb uninstall` | works | works for the installed package |
| `pm clear <pkg>` with the app running | **hung** (30 s timeout), and the next `am force-stop` hung too; seen once, not investigated | partly (docs) |
| `pm grant`, `settings get/put`, `wm size`, `wm density` | works (exit 0; effects not checked) | works (docs) |
| `cmd uimode night yes` | partial: prints `Night mode: no` | works (docs) |
| `am start -W -n pkg/.Activity` | works: `Status: ok … TotalTime: 153` | works (docs) |
| `am start -a VIEW -d <url>` with nothing running | blocked: `droidsim adbd needs -n PKG/CLASS or -p PKG when no app is running` | works (docs) |
| `am force-stop` | works | partly: one JVM, the process lives on (docs) |
| `am broadcast` | blocked: `not supported by droidsim adbd yet; supported: am start, am instrument, am force-stop (docs/ADB.md 8.1)`. `android apksim -- am broadcast` works outside adb | works (docs) |
| `am instrument -w [-r] [-e class …]` | **works**, see below | blocked: `Error: am instrument is not supported` |
| `dumpsys activity activities`, `dumpsys window windows` | works while an app runs (real `ActivityRecord`, `Window` lines); `(idle)` otherwise | works, as JSON rather than dumpsys text |
| `logcat -d -t N`, `shell logcat`, following | works: the app's own buffer, threadtime format | works |
| `input tap`, `swipe`, `keyevent`, `text` | exit 0 (effect on screen not checked through adb) | works |
| `shell screencap -p`, `exec-out screencap -p` | blocked: `screencap: not supported by droidsim adbd (docs/ADB.md)`. `android apksim -- screenshot FILE` works outside adb | works: a PNG |
| `uiautomator dump` | blocked: `uiautomator: not supported by droidsim adbd`. `ctl <instance> dump-views` gives a JSON view tree outside adb | partial: JSON nodes, not UI Automator XML |
| `screenrecord` | blocked: `not supported by droidsim adbd` | works: wrote `/sdcard/a.mp4` |
| `adb push` / `pull` to `/sdcard`, `/data/local/tmp` | works | works |
| `adb forward tcp:A tcp:B` | partial: adb prints the port, but the device refuses the connection (`OPEN 'tcp:9998': refused`), so nothing flows | works (docs) |
| `adb reverse` | blocked: `adb: error: closed` | works |
| `adb jdwp`, `track-jdwp` | blocked: `error: closed`. `--debug` on a direct launch opens JDWP on 127.0.0.1:8700 instead | works: prints the JVM's pid |
| `framebuffer:` service | blocked: `closed` | not tried |
| `adb root`, `adb emu …` | blocked: `unable to connect for root: closed`; no console port | console on 5554 (docs) |

## 2. Instrumentation tests

| Runner | apksim | Robolectric simulator |
| --- | --- | --- |
| `adb shell am instrument -w -r` (whole suite) | **18 of 20 pass**, `Time: 22.778`, 23.8 s wall | not available over adb |
| `am instrument -w -e class …EspressoAtfTest#wellFormedViewsPass` | passes, **0.9 s wall** from a cold start | |
| `am instrument -w -e class …ComposeAtfTest` (Compose rule) | `OK (2 tests)`, `Time: 0.472` | |
| `./gradlew :samples:accessibility:connectedDebugAndroidTest` with `ANDROID_SERIAL=emulator-5554` | **runs**: `TEST-emulator-5554 - 17.xml`, 20 tests, the same 2 failures; AGP installed and uninstalled both APKs itself | not applicable: it has its own Gradle Managed Device |
| `android-simulator app.apk --instrument test.apk` | not applicable | **20 of 20 pass**, 24.3 s of tests, 73 s wall on a first run that also converted the APKs |

What passed on apksim: `InstrumentationRegistry`, `ActivityScenario`, Espresso `onView` clicks,
espresso-accessibility (ATF) checks, `createEmptyComposeRule` with `performClick`, `UiAutomation`
accessibility events and node trees, and UiAutomator 2.3 (`UiDevice`, `By`, `Until`,
`dumpWindowHierarchy`). The `-r` stream is the standard `INSTRUMENTATION_STATUS` protocol, which is
why AGP's runner parsed it unchanged.

The two failures are both a Compose toggle whose checked state is read back through the
accessibility tree after a click:

```
NodeTreeTest.composeSemanticsBecomeNodes   AssertionError at NodeTreeTest.kt:107   assertTrue(byTag("wifi").isChecked) after performAction(ACTION_CLICK)
UiAutomatorTest.composeByTestTagAsResourceId   AssertionError at UiAutomatorTest.kt:51   Until.hasObject(By.res("wifi").checked(true)) after wifi.click()
```

The same clicks on Views pass, and the Compose test rule's own click passes. The cause was not
investigated: either the click does not reach the Compose node or the tree is not refreshed.

`samples/usb`'s suite was built but not run: it uses the simulator's own `SimulatorDevice` rule, so
it cannot pass outside the Robolectric simulator.

## 3. Maestro and other adb tools

- **Maestro: not run.** The CLI downloaded (`maestro.zip`, 350 MB), but running it was not
  permitted in this session. By its design it is expected to be **blocked**: it installs a driver
  APK (works here), starts it with `am instrument` (works here), then talks gRPC to it through
  `adb forward tcp:7001`, which apksim's adbd refuses. Since apksim apps run on the host's network
  stack, the driver's port may be reachable on localhost without the forward. That is a guess.
- **AGP / ddmlib / UTP: works**, as above. This is the adb client that matters most for tests.
- **scrcpy: blocked.** It pushes a jar and runs
  `CLASSPATH=… app_process / com.genymobile.scrcpy.Server`: adbd answers
  `CLASSPATH=/data/local/tmp/scrcpy-server.jar: not supported by droidsim adbd` and
  `app_process: not supported`, and `localabstract:` sockets are refused. There is also no
  SurfaceFlinger display for its server to capture.

## 4. Streaming

- Through adb: **blocked** (`screenrecord`, `screencap`, `framebuffer:` and scrcpy all refused).
- Outside adb: **possible by polling.** Each running instance has a Unix socket,
  `~/.apksim/run/<instance>/control.sock`. The protocol is one command line in, `OK <length>\n` and
  the payload out. `screenshot` over it returned 30 full 1080×2400 PNGs in 2.52 s, **about 12
  frames a second** with the software renderer, and `input tap` took about 1 ms. The
  `android apksim -- screenshot` CLI is about 0.55 s a frame, because each call starts the CLI.
- So a scrcpy-like viewer is a loop over that socket feeding the simulator's existing emulator gRPC
  endpoint (`EmulatorGrpc.kt`, which Android Studio's Running Devices already draws) or its
  `screenrecord`. No raw-frame or encoded-video command exists; `window`, `vsync` and `gpu` report
  the host window and compositor. apksim's own SDL window (`--window`) was not tried: the host has
  no display.

Robolectric simulator, for the same items: `screencap` and `screenrecord` work over adb, and the
gRPC endpoint streams frames and takes touches (docs).

## What running androidTest suites on apksim needs

Nothing, for the basic case: the commands under [Setup](#setup) are the whole recipe, and Gradle's
`connected<Variant>AndroidTest` works with `ANDROID_SERIAL` set. To make it a feature someone can
rely on:

| Work | Effort |
| --- | --- |
| A wrapper that starts `adbd --instance`, installs both APKs, runs `am instrument -w -r`, parses the status stream into the simulator's `--test-json` / JUnit XML, and stops adbd | 1–2 days |
| The same without adb: `android apksim -- install --instance X` twice, then `am --instance X instrument -w -r`. Not run here, but it is the documented command behind the adb one | included above |
| Speak `control.sock` directly in `ApksimBridge` instead of one CLI call per command (0.5 s each) | 1 day |
| Triage the two Compose accessibility failures and the `pm clear` hang, and report them upstream | 1–2 days, outcome not in our hands |
| A Gradle Managed Device variant (`SimulatorManagedDevice` with `backend = apksim`) | 2–3 days, after the wrapper |
| Sharding, a pool, coverage (`--coverage-out`), additional test output | unknown: none was tried on apksim |

## How it fits android-simulator

### The surface

Three places, in this order:

1. **CLI: `--instrument` with a backend.** `android-simulator app.apk --instrument test.apk
   --backend apksim` (or the `--backend <device>=apksim` form in progress) is the natural verb: it
   is the flag people already use, and `--tests`, `--test-json` and `--test-report` keep their
   meaning. `SimulatorMain.kt` already routes `apksim-bridge`; the instrument path is a sibling of
   it, not a control-channel command, because a test run has no interactive session.
2. **MCP: no new tool.** `simulator_launch` already takes `backend: "apksim"` (PR #610). Add
   `instrument` to the arguments that backend accepts (`APKSIM_LAUNCH_ARGS` in `SimulatorMcp.kt`),
   and let `simulator_adb` work on an apksim device (below). A `simulator_test` tool is not needed.
3. **Skill: one paragraph.** The android-simulator skill's androidTest workflow gains "for a fast
   first pass on the real framework, add `backend: apksim`; fall back to the default for Play
   services, Wear pairing or a failure that needs triage".

Not a sim.coo.ee feature yet: the service's hosts would need the Android CLI and a 320 MB pack, and
apksim is hidden and unversioned. Revisit when it is public.

### Which backend does which part

| | apksim | Robolectric simulator |
| --- | --- | --- |
| Framework | the real AOSP one, API 37 only | Robolectric's, API 33 and up |
| Cold start | about 1 s; no dex conversion | tens of seconds on a first run, about 9 s warm (docs) |
| `am instrument`, test APK beside the app | yes, natively | yes, through `--instrument` only |
| Several packages installed | yes | one app (plus system apps) |
| Play services, Firebase, sign-in fakes | none | yes |
| Two devices, Wear pairing, Data Layer | no: one app per process | yes |
| Screenshots, hierarchy, recording over adb | no | yes |
| Hosts | macOS arm64, Linux x86_64 | anywhere with JDK 21 |

So: apksim for a quick androidTest pass of an app with no Google dependencies, and as a second
opinion when a test fails on the simulator (is it the app or a shadow?). The Robolectric simulator
for everything involving GMS, more than one device, older API levels, or visual evidence.

**Should the experiment run on both through `apksim-bridge`?** Not the test run itself. The control
channel is an interactive session (`tap`, `screenshot`, `startActivity`), and `am instrument` owns
the process from start to exit. Instrumentation should share the *launch* plumbing with the bridge
(`ApksimCli`, instance naming, the version check, exit codes) and the *reporting* with the
Robolectric runner (`--test-json`, JUnit XML), and sit beside both. What does belong on the bridge
is everything adb-shaped that apksim's adbd refuses: `screenshot`, `hierarchy` and input are
already mapped there.

### Could the simulator's adb front end proxy to apksim's adbd?

Yes, and there are two ways. The first is the better one.

- **Swap the back end, keep the front end (recommended).** `VirtualDevice` drives a child process
  through `SimulatorLink`, which speaks the JSON-lines control protocol on stdio. `apksim-bridge`
  speaks that same protocol. So `android-simulator --adb --backend apksim` can start the bridge
  where it now starts the Robolectric JVM, and the existing `DeviceShell` answers `screencap`,
  `uiautomator dump`, `screenrecord`, `input`, `am start` and `logcat` from control commands the
  bridge already maps (`screenshot`, `hierarchy`, `tap`, `startActivity`, `logcat`). `adb forward`,
  `reverse`, shell operators, the console and the gRPC stream come from the front end unchanged.
  Three things need new code: `am instrument` and `pm list instrumentation` passed through to
  `android apksim -- am instrument` (streaming its stdout); `PackageInstaller` calling
  `android apksim -- install --instance` instead of rebooting a simulator, which also lifts the
  one-package limit; and JDWP, which apksim offers only at launch (`--debug`).
- **Proxy adb streams.** `AdbDeviceServer` could open each service on apksim's adbd and relay it,
  answering the refused ones itself. That gives apksim's exact `pm` and `am` output for free, but
  it means running two adb daemons, an adb client implementation in the CLI, and a per-service
  split that has to track what apksim refuses in each release. Not worth it while apksim's CLI
  offers the same operations directly.

Either way `simulator_adb` needs no change: it runs `adb -s <serial>` against whatever device the
launch reported.

### What it reuses

- `ApksimBridge` / `ApksimCli` (PR #610): finding `android`, the version check, instance names,
  launch flags, exit codes.
- `device/VirtualDevice.kt`, `SimulatorLink.kt`, `DeviceShell.kt`, `AdbDeviceServer.kt`,
  `EmulatorGrpc.kt`: the adb front end, unchanged, once the back end is swappable.
- The `--instrument` reporting: `--tests` selectors (which map to `-e class A,B#m`), `--test-json`,
  `--test-report`, and the Gradle Managed Device's result locations.
- `samples/accessibility` as the fixture, with the two known failures recorded.

### The smallest first PR

`android-simulator app.apk --instrument test.apk --backend apksim`, on top of PR #610:

1. `install --instance <name>` for both APKs, then `am --instance <name> instrument -w -r`
   (`-e class …` from `--tests`), through `ApksimCli`. No adbd.
2. Parse `INSTRUMENTATION_STATUS` into the existing `--test-json` and JUnit XML writers.
3. A unit test with a fake `ApksimCli` replaying the status stream captured here, as
   `ApksimBridgeTest` does. No CI job runs real apksim.
4. A paragraph in `docs/SIMULATOR.md` under "The apksim backend (experimental)".

About 2 days. The adb front end on apksim is the second PR (3–5 days), and it is where screenshots
and streaming arrive.

### What blocks it

- **apksim is hidden and experimental**: behind `ANDROID_CLI_APKSIM=1`, with no published docs (its
  errors cite `docs/ADB.md` and `docs/USAGE.md`, which are not in the pack) and no compatibility
  promise. Anything built on it can break with an Android CLI update. Keep it labelled
  experimental and off by default.
- **macOS arm64 and Linux x86_64 only**, and a 320 MB download on first use. CI on other runners,
  and sim.coo.ee, cannot depend on it.
- **PR #610 is still open.** The first PR stacks on it.
- **API 37 only, no Play services.** Many real suites will fail for that reason alone, so results
  need to say which backend ran.
- **Two unexplained Compose accessibility failures and one hang** (`pm clear` on a running app). A
  backend that disagrees with a device on 2 of 20 tests needs triage before anyone trusts a red
  run.

## Not verified

- Maestro was downloaded but not run. Its row is a prediction from the refused `tcp:` forward.
- scrcpy was not installed; its result is from the two commands it depends on being refused.
- Whether `adb shell input` changes what is on screen: the commands exited 0, and no screenshot was
  compared before and after. Input through `control.sock` and through the tests' own clicks does
  work.
- The effects of `pm grant`, `settings put` and `wm` on the app.
- The cause of the two test failures and of the `pm clear` hang (seen once).
- The adb-free route (`apksim install --instance` then `apksim am instrument`): only the adb route
  and Gradle were run.
- apksim with a window or a GPU, on macOS, or with any form factor other than the phone default.
- A warm Robolectric timing for this suite; the 73 s figure includes a first conversion of both
  APKs. Simulator rows marked "docs" were not re-run. In the simulator's adb run the test APK
  replaced the app, so app-specific commands after that point (`am start`, `run-as`, `monkey`)
  failed for that reason and are reported from the docs instead.
- Sharding, coverage, orchestrator, and any suite other than `samples/accessibility`.
