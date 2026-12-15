# Experiment: apksim as a golden-screenshot runner

A time-boxed experiment (about 90 minutes, 2026-12-15). The question: is `android apksim` — the
Android CLI's hidden runner that puts an APK on the real AOSP framework (API 37) on a host ART — a
viable golden-image screenshot test runner, beside layoutlib (Paparazzi) and Robolectric native
graphics?

## Verdict

**Yes for static screens, with three gaps to design around.**

- A screen with nothing moving is **pixel-exact** every time: 10 fresh launches in sequence, 8 in
  parallel, 100 warm launches in one instance, and cold against warm all gave one SHA-256 per
  screen.
- It is **fast**: a cold launch to a PNG is about 1.9 s, and a warm instance driven over its
  control socket is about **190 ms a screen**.
- Locale, night, font scale, density and size are all a per-run profile file. A single activity,
  an activity with extras, and a single `@Preview` (through Compose's `PreviewActivity`) can all be
  targeted.
- The gaps:
  1. **No clock control.** The wall clock is the host's, and libfaketime stalls apksim before its
     first frame. A screen that prints the date changes its golden at midnight.
  2. **No frame clock.** Anything drawn from elapsed time differs between runs: an indeterminate
     spinner, a list's fading scrollbar, a text cursor. Animator scale 0 fixes the spinner; it does
     not fix the scrollbar, which needs a wait.
  3. **It is hidden and experimental** (`ANDROID_CLI_APKSIM=1`), API 37 only, macOS arm64 and
     Linux x86_64 only, with no Play services. Two of the knobs below (the control socket and the
     settings file) are undocumented and may change.

Everything here ran on one Linux x86_64 container with the **software renderer** (no `libEGL`).
What that leaves unverified is listed [at the end](#not-verified).

## Setup

```sh
export ANDROID_CLI_APKSIM=1
apksim() { /opt/android-sdk/cmdline-tools/latest/bin/android --no-metrics apksim -- "$@"; }
./gradlew :samples:accessibility:assembleDebug :samples:clock:assembleDebug \
  :samples:redraw:assembleDebug :simulator-cli:installDist
ACC=samples/accessibility/build/outputs/apk/debug/accessibility-debug.apk
```

- Android CLI 1.1.17205650; `apksim version`: `droidsim 0.1.0-bazel (framework android-17.0.0_r1,
  Android 17 API 37)`. The first call downloads a 320 MB pack (706 MB unpacked, under
  `~/.android/cli/packs/`).
- Host: 4 cores, 15 GB. The log says `renderer=software` (`dlopen libEGL.so.1` fails), so windows
  draw through `ViewRootImpl.drawSoftware`.
- Samples: `samples/accessibility` (a Views screen, a Compose screen, a `ListView`, and a `faulty`
  boolean extra), `samples/clock` (prints the date), `samples/redraw` (three private `@Preview`s,
  `ui-tooling` in debug).

One shot, cold:

```sh
apksim $ACC --headless --instance s1 --fresh --activity .ComposeActivity > s1.log 2>&1 &
until grep -q "DROIDSIM-RUN idle" s1.log; do sleep 0.02; done
apksim screenshot --instance s1 out.png
apksim ctl s1 quit
```

## 1. Determinism

Compared by SHA-256 of the PNG file, so "identical" means byte-identical, not "within tolerance".

| Run | Result |
| --- | --- |
| `.ComposeActivity`, 10 fresh instances in sequence | 10 of 10 identical |
| `.ComposeActivity`, 8 fresh instances at once (4 cores) | 8 of 8 identical, and identical to the sequential runs |
| `.ViewsActivity`, `.ListActivity`, `.ComposeActivity --ez faulty true`, 3 fresh runs each | 3 of 3 identical each |
| The same four screens, 25 rounds of `am start` in one warm instance | 100 of 100 identical, and identical to the cold runs |
| `samples/clock`, 3 fresh runs | identical, but the screen prints today's date |
| `redraw` `@Preview`s without animation, 2 fresh runs and 1 warm | identical |

What varied, and what controls it:

| Source | Seen | Control |
| --- | --- | --- |
| Wall clock | `samples/clock` draws `Date: 2026-12-15` | **None found.** libfaketime (`LD_PRELOAD`, `FAKETIME_DONT_FAKE_MONOTONIC=1`, clock stopped or ticking) reaches `DROIDSIM-RUN resumed` and never `idle`: `ctl vsync` reports `delivered=0`, the timerfd vsync grid never fires. This is how `.github/sysui/sysui_shots.py` fixes the Robolectric simulator's clock, so it is a real loss. The app has to take its clock from an extra, or the region is masked. |
| Infinite Compose animation | `SessionsLoadingPreview` (a `CircularProgressIndicator`): two fresh runs, two different frames | **Animator scale 0**: 3 of 3 identical at random delays. apksim has no `settings` command; the scales are in `~/.apksim/run/<instance>/data/system/users/0/settings_global.xml` (`animator_duration_scale`, `transition_animation_scale`, `window_animation_scale`). Edit them after a first launch and launch again without `--fresh`. |
| `ListView` scrollbar fade | Three different frames at 0, 1 and 2 s after idle; stable from 2 s | Animator scale 0 does **not** help (still three frames). Wait about 2.5 s, or turn scrollbars off in the app under test. |
| Text cursor blink | An `EditText` focused by a tap: 2 different frames over 6 runs | None found. Don't leave focus in a text field, or mask it. |
| Short transitions | A Compose `Switch` after a tap: identical at 0 to 1 s | Hidden by latency: a CLI command takes 0.6 s, longer than the animation. A socket client at 80 ms will see them, so it needs scale 0. |
| GPU against software | Not seen: this host has no GPU path | `--renderer software` should pin it. Not tested. |
| Font hinting | Not seen: fonts come from the pack's own sysroot (`/system/fonts`, FreeType) | Nothing to set. |

![Two runs of an indeterminate spinner, then the same with animator scale 0](../evidence/apksim-screenshot-tests/spinner-animation-scale.png)

*Run 1, run 2, and every run with the animator scales seeded to 0.*

## 2. Configuration

Every display and configuration value is in the device profile, a JSON file passed as
`--profile FILE` (the built-in ones are in the pack's `lib/apksim/config/profiles/`):

```json
{ "name": "de-night", "apiLevel": 37, "width": 1080, "height": 2400, "densityDpi": 420,
  "locale": "de-DE", "night": true, "fontScale": 1.3, "refreshRate": 60,
  "systemBars": false, "statusBarHeight": 24, "navigationBarHeight": 48, "camera": "none" }
```

| Knob | At launch | In a running instance | Checked |
| --- | --- | --- | --- |
| Locale | `locale` | no | The app's configuration reads `de-DE` and `ar-EG`. The `ar-EG` shot differs from `en-US`; the sample's strings are hard-coded, so translated text and mirroring were not seen. |
| Night | `night` | `ctl <i> night yes\|no\|auto` (the activity is relaunched) | The configuration reads `night=yes`. No sample in this repo has a dark theme, so **no pixel changed**: unverified on screen. |
| Font scale | `fontScale` (0.5 to 3.0) | no | 2.0 draws larger text. |
| Density | `densityDpi` | no | 560 dpi gives 308x685 dp and a larger layout. |
| Size | `width`, `height` | `ctl <i> resize W H`, `rotate` | 720x1280, 945x1680, and a rotation to 1280x720. |
| Form factor | `--profile wear\|tv\|auto\|tablet\|foldable`, `deviceType`, `round` | no | Not run. |
| System bars | `--system-bars` (fake insets; off by default, so shots are edge to edge) | no | Not run. |
| Time, time zone | none | none | See above. |
| Animations | the settings file (see above) | no | Works for Compose's infinite transition. |

## 3. Speed

| Path | Per screen |
| --- | --- |
| Cold: launch to `idle` | 1.05 to 1.36 s |
| Cold: launch to PNG (`idle`, then `screenshot`) | **1.77 to 2.01 s**, and `quit` adds 0.55 s |
| Cold, 8 at once on 4 cores | 8.5 s wall for 8, so about 1.06 s a screen |
| Cold, a 28 MB Compose APK through `PreviewActivity` | 2.7 to 3.4 s |
| Warm, through the CLI (`am start -W`, then `screenshot`) | about 1.9 s: each `android apksim` command costs 0.6 to 1.0 s of JVM start |
| Warm, through the control socket | **187 ms** (100 screens in 18.7 s): `am start -W` 42 to 71 ms, `screenshot` 82 ms |

The control socket is `~/.apksim/run/<instance>/control.sock`: connect, send one `ctl` command and
a newline, shut down the write side, read `OK <length>\n` and then the payload (a PNG for
`screenshot`). It is not documented; `ApksimBridge` does not use it for that reason. It is the
difference between 2 s and 0.2 s a screen.

```python
s = socket.socket(socket.AF_UNIX); s.connect(sock); s.sendall(b"screenshot\n")
s.shutdown(socket.SHUT_WR)   # then read to EOF: b"OK 42149\n" + PNG
```

For scale, the Robolectric simulator on the same APK (`--control stdio --headless`): 72 s to the
first reply on a first-ever launch, 7.7 to 8.7 s after that, then 360 to 1040 ms for
`startActivity` and `screenshot`.

Two costs to plan for: an instance is 12 MB on disk and is not removed by `quit` (48 instances left
581 MB in `~/.apksim/run`), and a warm instance stacks activities (`112 window(s)` after 100
starts), so a long run should `force-stop` or relaunch now and then.

## 4. Fidelity against the Robolectric simulator

The same APK and screens, the simulator with `--qualifiers w411dp-h914dp-420dpi` (SDK 36, its
default), apksim with the `phone` profile (API 37).

| Screen | Pixels that differ | By more than 32/255 |
| --- | --- | --- |
| `.ComposeActivity` | 0.18% | 0.07% |
| `.ComposeActivity`, `faulty` | 0.17% | 0.05% |
| `.ListActivity` | 0.31% | 0.07% |
| `.ViewsActivity` | 0.63% | 0.13% |

![apksim and Robolectric, the Compose and Views screens](../evidence/apksim-screenshot-tests/apksim-vs-robolectric.png)

*Each pair: apksim, then the Robolectric simulator.*

- **Text and layout agree** to the eye: the same Roboto, the same positions.
- **Size:** the simulator's display is 1078x2399 for those qualifiers (dp rounded back to pixels);
  apksim's is 1080x2400. Goldens are not interchangeable between the backends.
- **Shadows:** Robolectric draws the elevation shadow under Material `Button`s; apksim's software
  renderer draws none. A GPU run may differ again.
- **Framework bitmaps:** `android.R.drawable.arrow_down_float` is drawn smaller by apksim. The
  frameworks differ (API 37 against 36).
- **First frame:** the simulator's first `screenshot` after launch was the starting window (the
  app icon); apksim's `idle` is after the activity's first frame. Both were deterministic across
  two runs.

Neither was compared with a device or an emulator, so this says the two agree, not which is right.

## 5. Targeting

| Target | How | Result |
| --- | --- | --- |
| One activity, cold | `--activity .ListActivity` | Works. |
| Extras, cold | `-- --ez faulty true` (`--es`, `--ei`, `--ez` only) | Works. |
| One activity, warm | `am --instance X start -W -n pkg/.Activity --ez faulty true` | Works; the same pixels as cold. |
| One `@Preview` | `--activity androidx.compose.ui.tooling.PreviewActivity -- --es composable <file class>.<function>`, cold or by `am start` | **Works**, for private preview functions too. Needs `debugImplementation(ui-tooling)`, which a Compose app has. |

```sh
apksim redraw-debug.apk --headless --instance pv --fresh --profile p360.json \
  --activity androidx.compose.ui.tooling.PreviewActivity \
  -- --es composable ee.schimke.composeai.samples.redraw.MainActivityKt.ConferencesPreview
```

![Three @Previews through PreviewActivity, and the clock sample](../evidence/apksim-screenshot-tests/preview-activity.png)

`PreviewActivity` only calls the function. It ignores the annotation: no `widthDp`/`heightDp`
(the profile sets the size, so the shot is the whole display, not the composable's bounds), no
`showBackground`, `uiMode`, `locale`, `fontScale` or `device`, and no `@PreviewParameter` beyond
its `parameterProviderClassName` extra. A runner has to read the annotation itself (as
`compose-preview` does) and turn it into a profile, or the app ships its own debug activity.

## Recommended design

A manifest of shots, run against warm instances, compared with the code the repo already has:

```yaml
# shots.yaml
apk: app/build/outputs/apk/debug/app-debug.apk
configs:
  phone:       { profile: phone }
  phone-night: { profile: phone, night: true }
  large-font:  { profile: phone, fontScale: 1.5, locale: de-DE }
shots:
  - name: settings
    activity: .ComposeActivity
  - name: settings-faulty
    activity: .ComposeActivity
    extras: { faulty: true }
  - name: conferences
    preview: ee.schimke.composeai.samples.redraw.MainActivityKt.ConferencesPreview
    settle: 0          # ms after idle; 2500 for a screen with a scrollbar
    mask: [{ x: 0, y: 0, width: 1080, height: 63 }]
```

```sh
android-simulator shots shots.yaml --backend apksim --out build/shots [--update-goldens]
```

1. **One instance per config**, not per shot: write the profile JSON, launch once, seed the
   animator scales to 0 and relaunch, then `am start -W` and `screenshot` per shot over the
   control socket. 50 shots in 3 configs is about 3 launches and 30 s. Configs run in parallel.
2. **Compare with `GoldenScreenshots`** (`simulator/scenario`): tolerance, `maxDiffRatio`, masks,
   `--update-goldens`, a missing golden fails. Default tolerance 0, since the runs here were exact.
3. **Goldens are per backend and per host class** (`goldens/apksim-linux-x86_64-software/…`) until
   cross-host equality is shown.
4. **Write `index.json`** in the `*_shots.py` format, so `web-preview.yml`'s `UI previews` comment
   shows before and after with no new workflow code.
5. A Gradle task is a thin `Exec` over the verb (`assembleDebug`, then `shots`); it is not where
   the logic goes.

Effort, for one person who knows this repo:

| Piece | Days |
| --- | --- |
| A control-socket client in `ApksimBridge`, with the CLI as fallback | 1 |
| Launch arguments to a profile file, and animation seeding | 1 |
| The `shots` verb: manifest, per-config instances, goldens, `index.json`, tests against a fake socket | 2 to 3 |
| `@Preview` discovery and annotation to profile (reusing `compose-preview`'s) | 2 |
| CI: the Android CLI on the runner, the pack cached, one sample's goldens checked in | 1 |
| Gradle task and docs | 1 |

About 8 to 9 days for all of it; 4 to 5 without `@Preview` discovery.

## How it fits android-simulator

### The surface

| Surface | Fit |
| --- | --- |
| **A CLI verb** (`android-simulator shots`, beside `scenario` and the `compare` verb in progress) | **Yes, first.** `SimulatorMain` already dispatches verbs like `scenario` and `apksim-bridge`, and CI and Gradle can both call it. |
| **Scenario goldens** (`frame.matchesGolden`, `--update-goldens`) | **Already the product's golden feature**, for a flow. `shots` is the matrix form of it (many screens, many configs, no steps) and shares `GoldenScreenshots`. A scenario on the apksim backend would need the scenario runner to drive the bridge, which was not checked. |
| **An MCP tool** | Not a new one. `simulator_launch` with `backend: "apksim"` and `simulator_screenshot` already do one shot. What an agent lacks is configuration: the apksim launch takes only `apk`, `headless`, `formFactor`, `fresh`. Let it take `qualifiers` (or locale, night, font scale, size), and an agent can do "show me this screen in German at 1.5x" in two calls. |
| **A skill workflow** | A section in the `android-simulator` skill once the verb exists: "record goldens", "why did this golden change". No code. |
| **A Gradle task** | Later, and thin (see above). The repo ships a CLI, not a Gradle plugin. |
| **sim.coo.ee** | Not now. The service would have to ship a hidden, experimental Google binary and a 700 MB pack. Revisit when apksim is public. |

### Which backend does what

| | apksim | Robolectric simulator |
| --- | --- | --- |
| Framework | the real one, API 37 only | shadows, any SDK the simulator supports |
| Cold launch | 1.2 s | 8 s (72 s the first time) |
| Screen, warm | 0.2 s over the socket | 0.4 to 1.0 s |
| Clock | the host's, not settable | settable (libfaketime works; `sysui_shots.py` uses it) |
| Play services, sign-in, Data Layer | none | fakes |
| Paired watch, several devices, system UI, launcher | none | yes |
| Shadows under elevation | none (software renderer) | yes |

So: **apksim for the screen matrix** — a plain app's activities and previews in many
configurations, where the real framework and the speed matter and nothing needs a date, Play
services or a second device. **Robolectric for everything the simulator exists for** — flows,
anything with a clock, GMS, Wear pairing, system UI — through the scenario goldens it already has.

The verb should run on **both, through the control channel**: `shots` speaks `startActivity` and
`screenshot`, which `apksim-bridge` (PR #610) already maps, and takes `--backend`, matching the
`--backend <device>=apksim` work in progress. That is worth doing even if apksim stays hidden,
because the manifest, the goldens and the PR comment are then useful on Robolectric alone, and
apksim is a faster second engine rather than a dependency. Goldens stay separate per backend
(1078x2399 against 1080x2400, and the shadows).

### What it reuses

- `ApksimBridge` and the control protocol: `startActivity` (with extras), `screenshot`, `rotate`,
  and the `apksim` passthrough for `ctl <i> night`.
- `GoldenScreenshots`: comparison, masks, diff images, `--update-goldens`.
- The `compare` verb being added: the before/after report for two directories of shots. `shots`
  produces the directories; `compare` should not be reimplemented inside it.
- `.github/sysui/*_shots.py` and `.github/web-preview/web_preview.py`: the `index.json` format and
  the PR comment. An apksim harness for the repo's own samples would be a third `*_shots.py`.
- `simulator_smoke.py`'s `Simulator` class drives any `--control stdio` process, so it drives
  `apksim-bridge` unchanged.

### The smallest first PR

**Make `apksim-bridge` fast and configurable; add no verb yet.**

1. `ApksimBridge` sends `screenshot`, `am`, `input`, `rotate` and `night` over the instance's
   control socket, falling back to the CLI when the socket is missing or answers something
   unexpected. Per command: 0.6 s down to under 0.1 s.
2. `apksim-bridge` and `simulator_launch` (`backend: "apksim"`) take `locale`, `night`,
   `fontScale`, `density`, `width`, `height` (or `qualifiers`, parsed) and write a profile file;
   `animations: false` seeds the three scales.
3. Tests against a fake socket, beside `ApksimBridgeTest`; a paragraph in `docs/SIMULATOR.md`.

That is about 2 days, changes no default, and makes the existing MCP tools and any
`--control stdio` client a usable screenshot runner on apksim. The `shots` verb is the second PR.

What blocks more than that:

- **apksim is hidden and experimental.** The flag, the socket protocol, the settings file and the
  profile schema can all change without notice. Keep everything behind `backend: apksim`, and keep
  the CLI fallback.
- **Platforms:** macOS arm64 and Linux x86_64 only. No Windows, no Linux arm64.
- **CI:** GitHub's runners don't have the Android CLI at 1.1; the job installs it and caches a
  320 MB download. Whether the hidden flag is acceptable in this repo's CI is the maintainer's call.
- **No clock.** Until apksim can set the time, date-bearing screens stay on Robolectric or are
  masked.
- **Cross-host equality is unproven**, so checked-in goldens are only safe on the runner class
  that recorded them.

## Not verified

- **Any other host.** One Linux x86_64 container, software renderer. Not macOS arm64, not a host
  with a GPU (`--renderer gpu`), and not whether two different machines produce the same bytes.
  This is the largest hole: checked-in goldens depend on it.
- **Night mode on screen.** The configuration changes; no sample here draws differently for it.
- **Translated strings and RTL mirroring.** Only that the locale reaches the configuration.
- **Wear, TV, auto, tablet and foldable profiles**, `--system-bars`, and round displays.
- **Cursor blink with animator scale 0.** The first measurement (2 frames in 6 runs) stands; the
  retest with scale 0 did not send its tap, so it shows nothing.
- **Whether the scrollbar's final frame is stable beyond 4 s**, and other time-drawn framework
  widgets (ripples, progress bars, `TextClock`, overscroll glow).
- **WebView, `SurfaceView`, video, maps and GL content.**
- **Apps that need Play services, a network, or permissions.** Only this repo's small samples ran.
- **A long warm run.** 100 starts worked; memory and the growing window count were not measured.
- **The scenario runner on the apksim backend**, and the `compare` verb, which is not on `main`.
- **A device or emulator as the reference.** Fidelity was measured only against Robolectric.
- **Stability of the socket protocol** across Android CLI versions: one version was used.
- The timings are from single runs of 3 to 10 samples on a shared 4-core host, not a benchmark.
