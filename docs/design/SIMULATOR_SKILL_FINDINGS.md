# Runtime findings that point at Android skills

Status: partly built. `--findings` (docs/SIMULATOR.md, "Runtime findings") has the finding event,
the registry, the `findings` command, the MCP and `check` integration, the passive rules (crashes,
`error` events, ignored permissions, the main-thread watchdog, recomposition loops, predictive back)
and the screen rules (touch targets, labels, contrast, overlapping text, round-screen clipping,
system bars, the IME, stretched layouts). Still open: StrictMode (Robolectric's JVM has no BlockGuard,
so the watchdog's stack sampling stands in for it), the Wear perturbations (rotary, swipe-to-dismiss,
ambient), the state diff after `recreate` and `kill`, a dark-theme judgement, and the simulator's own
`SKILL.md`.

An agent building an Android app can now load Google's official **Android skills**: modular
`SKILL.md` guides served by the `android` CLI. They are mostly checklists, such as "pass
`ScreenScaffold`'s `contentPadding` to the `TransformingLazyColumn`" or "every `TextField` has
an `imePadding()` parent". An agent only applies a skill when it decides to read it, and it only
checks the result if it thinks to look.

The simulator already runs the app and sees its hierarchy, frames, logs, lifecycle and
permission requests. This proposal has the simulator watch for the runtime symptoms of the
mistakes those skills exist to prevent. It then reports each symptom as a **finding** that names
the skill and the section that fixes it. The agent's loop becomes: run, read findings, load the
named skill, fix, run again.

## 1. The skills that exist

The skills are in the `android` CLI catalogue (`android skills list`, `android skills find
<keyword>`, `android skills add <id>`). The source is under `~/.android/cli/skills/<area>/<id>/`.
The ones relevant to UI and form factors:

| Skill id | Area | What its checklist covers that has a runtime symptom |
|---|---|---|
| `wear-compose-m3` | wear | `AppScaffold`/`ScreenScaffold`, `TransformingLazyColumn` (padding, morphing, rotary + snap together), `EdgeButton` in the scaffold slot, no hard-coded colours or text sizes, layouts that never scroll "even with the largest system font", ambient (`AmbientTickEffect`, no manual burn-in shifting), swipe-to-dismiss navigation, one-handed gestures |
| `wear-widgets` | wear | Glance Wear / Remote Compose widgets, `SMALL`/`LARGE` containers, picker previews, legacy `TileService` migration |
| `edge-to-edge` | system | `enableEdgeToEdge()`, content and FABs clear of the system bars, the IME not covering text fields, system bar icon contrast |
| `adaptive` | compose | window-size layouts, nav bar to nav rail, list-detail, state that survives configuration changes (scroll, navigation, media), foldables, keyboard and mouse |
| `jetpack-compose-performance` | compose | stability, backwards writes, lazy-layout keys, effects in pre-fetched items, animation, drawing |
| `navigation-event` | navigation | predictive back, `NavigationBackHandler` in place of `BackHandler` |
| `navigation-3` | navigation | back stacks, scenes, saved state |
| `anr-audit-and-fix` | performance | main-thread I/O, locks, binder calls; ANR traces |
| `android-profiler` | performance | Perfetto traces for jank, startup, memory |
| `glance-appwidget-updates-and-memory` | widgets | stale widgets, bitmap memory, `ForegroundServiceStartNotAllowedException` from receivers |
| `migrate-xml-views-to-jetpack-compose` | compose | XML to Compose |
| `testing-setup` | testing | screenshot and UI tests |
| `android-permissions-security`, `android-intent-security` | security | runtime permission flows, exported components |
| `display-glasses-with-jetpack-compose-glimmer`, `android-for-cars-parked-apps`, `leanback-to-compose-tv-migration` | other form factors | glasses, car, TV |

The catalogue's README says these skills target "use cases and workflows where evaluations show
LLMs underperform", and that "basic Jetpack Compose best practices" are left out. So general
accessibility (touch targets, content descriptions, contrast) has **no** Android skill.
Accessibility findings point at the platform guidance or at `design:accessibility-review`
instead.

## 2. What the simulator can see today

These are the hook points the detectors build on.

- **Event bus:** `Protocol.addListener` (`simulator/core/.../Protocol.java:46`) gets every
  `event`. `Session.cycle()` (`simulator/host/.../Session.java:487`) runs every Robolectric
  loop turn.
- **Hierarchy:** `Hierarchy.java` walks `AccessibilityNodeInfo`, including Compose's virtual
  tree. That gives class, text, desc, test tag, flags, bounds and draw order.
- **Frames:** `FrameStream.java` sees every frame Robolectric draws. `Stillness.java` decides
  when the screen is at rest and gives up on endless animation. Watch faces already have a cost
  profiler (`WatchFaceFrameCostProfiler.java`).
- **Errors:** `Navigator` emits structured `error` events for activities, services, broadcasts,
  `startForeground` timeouts and unparcelable saved state. `Simulator.appErrors()` filters
  them.
  - Gap: uncaught exceptions only reach stderr (`LaunchMain.java:56`). There is no `crash`
    event.
- **Logs:** `Logcat.java` polls every cycle. The MCP's `simulator_logs` tool returns the tail.
- **Lifecycle and perturbation commands:** `recreate`, `kill`/`savedState`, `qualifiers`
  (night, font scale, RTL, orientation), `display`, folds, `back` (with `BackOptIn` knowing
  whether the app opted in to predictive back), `rotary`, screen power and ambient, and
  `permissions` (with `by:"ignored"` reports).
- **An existing suite:** `CommonChecks` (`android-simulator check`) already perturbs the app:
  firstFrame, navigation, recreate, darkTheme, fontScale, rightToLeft, offline, notifications,
  unhandledIntents and the permission checks. Today it only fails on errors and takes
  screenshots. It doesn't judge what the screenshots show.

Missing pieces this proposal adds:

- a main-thread stall watchdog;
- StrictMode reporting;
- accessibility audits;
- inset and round-screen geometry checks;
- recomposition and idle-frame signals;
- a link from any failure to a skill.

## 3. The finding

Every detector emits one event shape on the existing bus:

```json
{"event": "finding",
 "id": "wear.round-clip",
 "severity": "warn",
 "confidence": "high",
 "summary": "\"Save changes\" is cut off by the round screen edge",
 "evidence": {"node": "/0/2/5", "bounds": [12, 160, 220, 196], "screenshot": "findings/3.png"},
 "skill": {"id": "wear-compose-m3", "section": "Capability 3 › 6. Column and Box",
           "rule": "Use TransformingLazyColumn unless the screen never scrolls, even with the largest system font"},
 "context": {"activity": ".SettingsActivity", "qualifiers": "+fontScale=2.0", "step": "fontScale"}}
```

- `id` is stable and names one rule. It is the key for suppressions and for the registry below.
- `skill` comes from a checked-in registry (`simulator/testing/.../findings/skills.json`), not
  from each detector. That keeps one place to update when Google renames a section.
- An entry with no Android skill names a doc URL instead, for example accessibility.
- Findings are de-duplicated per `(id, activity, node identity)`, so a recomposing screen
  doesn't flood the log.

Surfaces:

- **CLI:** a `findings` command returns those since a cursor, the same way `simulator_logs`
  works.
- **MCP:** a `simulator_findings` tool. The `simulator_screenshot` and `simulator_command`
  results also carry a short `findings: N new` line, so the agent notices without polling.
- **`check`:** a JUnit `<testcase>` per finding id, with skipped for `info` and failed for
  `error`.
- **Web viewer:** a Findings panel next to Logcat.
- **Suppressions:** `--findings-ignore wear.round-clip,a11y.touch-target`, or the same key in
  the `--state` fixture.

## 4. Detectors

There are three tiers, cheapest first. "Passive" detectors run while the agent drives the app.
"Snapshot" detectors run when the screen goes still, so they never judge a frame mid-animation.
"Perturbation" detectors change the device on purpose, so they belong in `check` (and in an
opt-in `findings --probe`).

### 4.1 Passive (always on)

| id | Signal | Skill |
|---|---|---|
| `crash.uncaught` | A structured `crash` event from the default handler in `LaunchMain`, which today only prints | the exception's own area; findings attach the top app frame |
| `anr.main-stall` | Watchdog: wall time that `Session.cycle()` spends inside one main-looper message (the virtual clock is useless here), over 2 s at `warn` and 5 s at `error`, with the main thread's stack captured at the threshold | `anr-audit-and-fix` › Path B (trace-driven); the stack is the "ANR dump" it expects |
| `anr.strictmode` | Enable `StrictMode.ThreadPolicy` disk and network detection **for app code only** (the simulator already suppresses it around its own internals), with `penaltyListener` turning each violation into a finding | `anr-audit-and-fix` › Path A |
| `fgs.not-started` | The existing `startForegroundService did not call startForeground` error | `glance-appwidget-updates-and-memory` when the caller is an `AppWidgetProvider`, otherwise none |
| `compose.idle-recomposition` | Screen still by pixels (`Stillness`) while frames keep being produced, or Compose's `Recomposer` keeps running with no input, which is a backwards write or a state write in composition | `jetpack-compose-performance` › 1. State (backwards writes) |
| `compose.unstable-lambda` and similar | Logcat matchers for Compose runtime warnings | `jetpack-compose-performance` |
| `perm.ignored` | The existing `permissions` `by:"ignored"` event | `android-permissions-security` |

### 4.2 Snapshot (when still)

All geometry comes from `Hierarchy`. Colour comes from the frame that `Stillness` already
holds, sampled inside the node's bounds.

| id | Rule | Skill |
|---|---|---|
| `e2e.under-system-bar` | A clickable or text node intersects the status or navigation bar inset (from `SimulatorShadowWindowInsets`) while the app draws edge-to-edge | `edge-to-edge` › Step 3 (apply insets), Checklist (FAB, first and last list item) |
| `e2e.under-cutout` | A clickable or text node reaches 4dp or more into a display cutout bounding rect (from the window's `WindowInsets.getDisplayCutout()`, `--cutout`), unless the window asks for `LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER` | `edge-to-edge` › display cutouts (`safeDrawing`) |
| `e2e.ime-covers-field` | After focusing an editable node and showing the IME, the node's bounds intersect the IME | `edge-to-edge` › IME |
| `e2e.bar-icon-contrast` | Status bar icon tint against the sampled pixels behind it is under 3:1 | `edge-to-edge` › Navigation Bar Contrast & System Bar Icons |
| `wear.round-clip` | On a round display, a text or clickable node's bounds fall outside the inscribed circle, so its corners are lost | `wear-compose-m3` › `ScreenScaffold`/`TransformingLazyColumn` padding, `minimumVerticalContentPadding` |
| `wear.no-scaffold` | No `TimeText` at the top, and no scroll indicator on a scrollable screen | `wear-compose-m3` › 1. `AppScaffold`/`ScreenScaffold` |
| `wear.edgebutton-in-list` | An `EdgeButton`-shaped node (bottom-anchored, full-width arc) scrolls with the list instead of sitting in the scaffold slot | `wear-compose-m3` › 5. `EdgeButton` |
| `a11y.touch-target` | A clickable node smaller than 48 × 48 dp | none; Material/Wear accessibility docs |
| `a11y.missing-label` | A clickable node with no text, desc or labelled child | none; accessibility docs |
| `a11y.contrast` | Text node foreground against background under 4.5:1 (3:1 for large text) | none; accessibility docs |
| `adaptive.stretched` | On an expanded width (≥ 840 dp), a single text column or button spans more than about 600 dp, or there is no nav rail where the compact layout had a bottom bar | `adaptive` › Step 2 (nav), Step 4 (columns) |

### 4.3 Perturbation (in `check`, or `findings --probe`)

These extend existing `CommonChecks` steps, which today only screenshot, with a judgement.

| id | Perturbation | Rule | Skill |
|---|---|---|---|
| `theme.hardcoded-color` | `darkTheme` (+night) | Most pixels in node bounds are unchanged between day and night, or text disappears (contrast under 1.5:1) | `wear-compose-m3` › 7. Styles, or Material theming |
| `font.clipped` | `fontScale` (2×; Wear's largest) | A text node's measured text is truncated, overlaps a sibling, or (Wear) leaves the screen with no scrollable ancestor | `wear-compose-m3` › 6. Column/Box ("never scroll even with the largest font") |
| `state.lost-on-recreate` | `recreate` and `kill`→restore | Visible texts, the selected tab, scroll offset or navigation depth differ before and after | `adaptive` › Step 6 (6.1 UI state, 6.2 scroll, 6.3 Nav3, 6.4 media) |
| `adaptive.config-change` | Rotation, unfold (`Foldables`), window resize | Same comparison, plus `adaptive.stretched` re-run at the new size | `adaptive` › Steps 2–4, 8 |
| `back.no-predictive` | `back` | The app intercepts back with no `enableOnBackInvokedCallback` opt-in (`BackOptIn`), or uses the legacy `onBackPressed` path | `navigation-event` |
| `wear.swipe-dismiss` | An edge swipe right on a non-root screen | The screen doesn't leave, or the activity finishes when a back stack exists | `wear-compose-m3` › 11. Navigation (`SwipeDismissableSceneStrategy`) |
| `wear.rotary-dead` | `rotary` on a screen with a scrollable node | No scroll offset or frame change | `wear-compose-m3` › 3. `TransformingLazyColumn` (`rotaryScrollableBehavior`) |
| `wear.ambient` | Screen power → ambient (`ScreenPower`) | An activity that opted in (`AmbientClients`) keeps a high lit-pixel ratio (`ScenarioRunner.computeLitPixelRatio` exists), keeps drawing every frame, or shifts content itself | `wear-compose-m3` › 10. Ambient |
| `rtl.mirrored` | `rightToLeft` | Leading icons and text alignment don't mirror | none; RTL docs |

## 5. Getting the agent to act

1. **Ship a simulator skill.** Add `skills/android-simulator/SKILL.md`, in the open agent-skills
   format the Android skills use. It tells the agent:
   - launch with the MCP;
   - drive the app;
   - call `simulator_findings` after each screen and before finishing;
   - for each finding, `android skills add <skill.id>` if it isn't installed, read
     `skill.section`, fix it, then `simulator_reload` and confirm the finding id is gone;
   - treat `confidence: low` as a prompt to look, not a bug.
2. **Make findings unmissable without the skill.** Append a `findings: N new (wear.round-clip,
   …)` line to tool results the agent already reads.
3. **Close the loop in CI.** `check` emits findings as JUnit, so a PR's checks list
   `wear.rotary-dead → wear-compose-m3`. This works the same way the MeshCore Back bug was
   found by the navigation sweep (testing plan T5).
4. **Feed back upstream.** The Android skills already have "Verification" sections (for
   example `wear-widgets`). A finding id that fires often on code a skill produced is evidence
   for a skill change. Keep a small corpus under `fixtures/findings/` (APK, expected finding ids)
   so detector regressions and skill regressions show up separately.

## 6. Fidelity and false positives

- **Timing:** Robolectric frame timing isn't device timing. Don't report absolute jank or frame
  milliseconds.
  - Report only relative or structural signals: idle recomposition, frames with no visible
    change, main-looper stalls in wall time. All are worth fixing anywhere.
  - Point at `android-profiler` for real numbers on a device.
- **Rendering:** software rendering and missing fonts or emoji can skew contrast. Sample the
  median of the node's area, skip nodes that contain images, and mark contrast `medium`
  confidence.
- **Compose semantics:** they don't always match what is drawn (merged nodes, custom drawing).
  Geometry rules use leaf bounds and require a visible pixel change inside them before firing.
- **Duplicates:** each finding fires once per screen and node, with a stable `id` for
  suppression. Start every new detector at `info`, and only promote it after it's quiet on the
  four reference apps and the samples (`samples/adaptive`, `samples/sysui`,
  `samples/wearsysui`).

## 7. Order of work

1. Add the `finding` event, the registry, the `findings` command and the MCP tool. Move the
   existing `error` events and ignored permissions into findings unchanged.
2. Add the `crash` event and the main-looper stall watchdog. Then StrictMode for app code.
3. Add the snapshot geometry checks: round clip, system bars, touch target, missing label. These
   need only `Hierarchy` and insets.
4. Add judgements to the existing `check` steps: fontScale, darkTheme, recreate/kill state
   diff.
5. Add the Wear perturbations: rotary, swipe-dismiss, ambient.
6. Add `skills/android-simulator/SKILL.md` and the fixture corpus.
7. Add colour sampling (contrast, bar icons) and the Compose recomposition signal.
