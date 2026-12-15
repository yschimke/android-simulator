# Experiment: an app crawler on apksim

A time-boxed experiment (about two hours, 2026-12-15). The question: can `android apksim` support
an autonomous crawler that explores an app with no test code, and writes a sitemap of its screens?

**Verdict: yes, and it should not be an apksim feature.** The crawler is under 400 lines of Python over
[the control channel](../../SIMULATOR.md#the-control-channel), so the same script crawls an app on
apksim (through `apksim-bridge`, PR #610) and on the Robolectric simulator, and finds the same
graph on both for one sample and all but one screen for the other. Compose is not opaque on apksim: its semantics arrive as accessibility nodes. What
decides whether this is a product is not apksim but three things the experiment ran into: how fast
one command is, when a screen counts as settled, and what makes two screens the same.

The script is [`scripts/spikes/apksim/crawl.py`](../../../scripts/spikes/apksim/crawl.py).

```sh
./gradlew :simulator-cli:installDist :samples:adaptive:assembleDebug
python3 scripts/spikes/apksim/crawl.py samples/adaptive/build/outputs/apk/debug/adaptive-debug.apk \
  --out build/crawl/adaptive                      # apksim, through apksim-bridge
python3 scripts/spikes/apksim/crawl.py app.apk --backend robolectric --java <JDK 21>
python3 scripts/spikes/apksim/crawl.py app.apk --backend apksim-socket   # timing only, see below
```

It writes `graph.json` (screens, edges, timings), one PNG a screen and `index.html`, a static
sitemap: a card a screen with its screenshot, the taps that reach it and where its taps lead.

## What the crawler does

- **Fingerprint.** A screen is the hash of its hierarchy's *named* nodes (text, description,
  resource id, or clickable), without bounds and with digits replaced. Two reads in a row must
  agree before a screen counts.
- **Explore breadth-first.** Each clickable node is tapped once, and each screen is swiped up once
  (what is below the fold is another screen). A target is remembered by its label (the text inside
  its bounds) and ordinal, not its coordinates.
- **Return.** Back first. When back does not return to the screen (or leaves the app), the app is
  restarted with fresh data and the path of taps is replayed. After three backs with none
  returning, the crawler stops asking.
- **Budget.** `--actions` taps (replays count) and `--depth` taps from launch.

## Results

All runs on one 4-core Linux x86_64 container with no GPU (apksim on Mesa's llvmpipe), Android CLI
pack 1.1.17205650 (apksim 0.1.0, android-17.0.0_r1). Runs overlapped, so the times are
indicative, not a benchmark.

| Sample | Backend | Screens | Edges | Taps | Restarts | Time | Per tap |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `accessibility` (Views, then a Compose activity) | apksim, bridge | 3 | 12 | 14 | 3 | 67 s | 4.8 s |
| | Robolectric | 3 | 12 | 14 | 3 | 37 s | 2.6 s |
| | apksim, socket | 3 | 12 | 14 | 3 | 14 s | 1.0 s |
| `adaptive` (Compose, one activity) | apksim, bridge | 10 | 55 | 82 | 29 | 497 s | 6.1 s |
| | Robolectric | 9 | 38 | 62 | 26 | 295 s | 4.8 s |
| | apksim, socket | 10 | 41 | 66 | 27 | 104 s | 1.6 s |
| `glimmer` (Compose, 21 demos and categories) | apksim, socket, 200 taps | 34 | 91 | 202 | 53 | 546 s | 2.7 s |

### Coverage

- **`adaptive`: every destination.** Inbox, Photos and Player, six message details (the other five
  hash the same once digits are replaced), and the scrolled inbox. Five layouts (`shapes` in
  `graph.json`) for ten screens: the count of templates falls out of the fingerprint for free.
- **`accessibility`: 2 of 3 activities.** `ViewsActivity` and the `ComposeActivity` its Settings
  button opens. `ListActivity` is exported and nothing links to it, so no tap reaches it. A product
  would seed the crawl with the manifest's exported activities (`startActivity`), which the
  experiment did not do.
- **`glimmer`: 9 of 21 top-level demos opened, in a budget of 200 taps.** The nine on the first
  viewport, plus the four demos under Buttons, both alert dialogs and the scrolled lists. The
  other twelve are below the fold: the crawl saw them after its swipe and ran out of taps before
  opening one, because 15 of its 34 screens are one screen, ToggleButtons, in different on/off
  combinations. That is the state explosion under [Limits](#limits-of-the-experiment), measured.
- **`adaptive` on Robolectric found 9 screens, not 10**: the scrolled inbox is missing there. The
  display differs (540x960 against 1080x2400) and the swipe may not have moved the list; not
  investigated.

### Time per action

Median time of one command, in milliseconds:

| Command | apksim, bridge | Robolectric | apksim, socket |
| --- | --- | --- | --- |
| `hierarchy` | 850 | 25 to 40 | 4 to 47 |
| `tap` | 800 | 270 | 2 to 9 |
| `back` | 750 | 264 | 1 to 3 |
| `screenshot` | 850 | 40 to 70 | 180 to 220 |
| start to ready | 3,800 | 7,000 to 7,600 | 1,600 to 2,000 |

- **The bridge's cost is the launcher, not apksim.** Each bridge command runs `android apksim`
  once, and that JVM takes about 0.6 s to start (0.8 s here, with other runs beside it). The engine
  answers the same commands on its control socket (`~/.apksim/run/<instance>/control.sock`) in
  milliseconds: a line in, `OK <length>` and the payload out. That protocol is undocumented, so
  `--backend apksim-socket` is in the script to measure the engine, not to build on.
- **One explored tap is not one command.** It is a tap, at least two hierarchy reads to settle,
  and usually a return: a back and two more reads, or a restart and a replay. That is why 0.8 s a
  command becomes 5 to 6 s a tap on the bridge.
- **Robolectric is the fastest supported path today** at 2.6 to 4.8 s a tap: slower to start (7 to
  7.6 s, after a one-off 31 s dex conversion for a new APK) but 25 to 40 ms a read, and its `tap`
  and `back` include 250 ms of simulated settling. On `adaptive`, 26 restarts are 180 of its 295 s.
- **Restarts dominate on apps where back leaves.** `adaptive` has one activity and no back handler,
  so back returns from a detail to its list and from nowhere else: 27 to 29 restarts for 10
  screens. apksim's 0.3 s launch matters here; the 1.6 s measured is mostly the `android` launcher
  and the `--fresh` install.

### Fingerprints

- **Layout-only nodes must be left out.** The first fingerprint hashed every node, and on
  `adaptive` it called the inbox a new screen after a visit to Photos (15 screens for 9), because
  Compose keeps a ripple or a tab's indicator in the tree. With named nodes only, 7 of 10 screens
  on `adaptive` were seen with more than one full tree and still hashed the same. With the first
  fingerprint back never appeared to return (0 of 34); with the second it did 23 times of 52.
- **Digits are replaced**, so a counter ("0 items", "Volume 5") is one screen and not eleven. The
  price is that "Message 1: Lunch?" and "Message 7: Lunch?" are one screen too.
- **Two equal reads are not "settled" while something animates.** Glimmer crossfades between
  screens with both in the tree, and 150 ms between reads recorded the crossfade as a screen of its
  own, with the old screen's buttons still clickable. Half a second between reads fixed that run;
  a product needs a real signal (no frame drawn for N ms). The Robolectric simulator has most of
  one: commands answer after `settleMs` of simulated time. It still took a third read 26 times of
  123 on `adaptive`.
- **Reads to settle** (apksim socket, `adaptive`, 150 ms apart): two reads 94 times, three 15
  times, four or five twice. On `glimmer`, 500 ms apart: two 194 times, three 125 times. No run
  was still unsettled after eight.
- **Not measured:** stability across runs, fonts, densities or locales. Text is in the hash, so a
  locale changes every fingerprint; that is right for a sitemap and wrong for comparing two builds.

### Compose in `dump-views`

Not opaque. Under `AndroidComposeView`, apksim's `dump-views` lists the accessibility node
provider's virtual nodes (`"virtual": true`, `virtualId`: the semantics node's id), with bounds on
screen. A Compose screen and a View screen read alike, and the crawler needed nothing
Compose-specific.

| Semantics | In `dump-views` |
| --- | --- |
| text, content description | `text`, `desc` |
| `onClick` | `clickable` |
| toggleable, selectable | `checked`, `selected` |
| role | `class` of an extra child node (`android.widget.Button`), not of the clickable node |
| test tag, scroll, editable, disabled reason, custom actions | not there |

Three things to know:

- **A selected tab is not clickable** (Material's navigation bar), so the crawler never taps the
  tab it is on. Harmless.
- **A label beside its control is not its label.** A switch next to the text "Wi-Fi" is a
  clickable node with no text inside its bounds, so the sitemap calls it "View". Merged semantics
  would say "Wi-Fi"; `dump-views` gives the unmerged tree.
- **No `scrollable`**, so the crawler swipes every screen once and sees what changes. The
  Robolectric `hierarchy` has a `scrollable` flag.

The bridge passes `cls`, `text`, `desc`, `resourceId`, `bounds` and `clickable` through, and drops
`checked`, `selected` and `virtualId`. The crawler did not need them; a product's fingerprint
would want `selected`.

### What broke

- **Glimmer crashed at its first frame with no GPU library**: apksim fell back to its software
  renderer, and `RuntimeShader` throws there (`Software rendering doesn't support RuntimeShader`).
  With Mesa installed (`libegl1`, `libgl1-mesa-dri`) apksim picks llvmpipe and Glimmer runs. A CI
  image needs those packages; apksim's exit status 1 and `last_crash.txt` say why.
- **An app that exits ends the bridge**, as documented. The crawler treats a closed channel as "the
  app left" and starts the bridge again; an `exit` edge is recorded.
- **`lost`: 1 on each apksim run.** A screen whose replayed path did not lead back to it. On
  `accessibility` it is the "Submitted" screen: the crawl first reached it after ticking a checkbox
  and adding an item on the screen before, taps that changed no fingerprint and so are not on the
  path, and a fresh start says "Submitted 0" where the crawl saw "Submitted 1 with gift wrap". A
  path of screen-changing taps does not describe state. The screen's remaining targets were
  skipped.

## Limits of the experiment

- Three sample apps, all small, none with a login, a network call, a WebView, a dialog from the
  system, a permission prompt or Play services. A real app's first screen is often one of those.
- Text fields are tapped, never typed in. No long press, no horizontal swipe, no pinch.
- One swipe a screen: a long list is seen one viewport and a third at a time, each as a new screen.
- Breadth-first with a depth cap: an app with state (a cart, a wizard) explodes, and the crawler
  has no notion of an action that only changes state.
- Restarts use `--fresh`. An app that needs onboarding before every screen pays for it each time.
- No test of flakiness: each configuration ran once.

## How it fits android-simulator

### Written against the control channel, not against apksim

Yes, that is the better design, and the experiment ran that way. The reasons, in order:

1. **It worked unchanged on both.** The same script, the same graph for `accessibility` (3
   screens, 12 edges) and 9 of the same 10 screens for `adaptive`. The one line that differs is
   the launch command.
2. **Each backend covers the other's gap.** apksim runs the real framework and an APK's own dex
   with no conversion, and starts in under two seconds. It has no Play services, so an app that
   signs in, shows a map or reads Remote Config stops at its first screen. Robolectric has those
   fakes, form factors, a paired watch, `--state` fixtures to get past a login, and simulated time
   to settle a screen. A crawler wants the fast one where it works and the faked one where it must.
3. **The channel already has the crawler's words**: `hierarchy` (`flat`), `find` and `tap` by
   selector, `back`, `swipe`, `screenshot` (`path`), `startActivity`, `info`. Nothing was added to
   the schema for this experiment.
4. **The cost of the channel is in the bridge, and it is fixable there.** See the blockers.

What the channel does not have, and a crawler on both backends would want in
`android-simulator-control.schema.json`:

- **A restart that keeps the channel open.** Robolectric has `restart`; the bridge ends when the
  app does. `forceStop` then `startActivity` cannot work through the bridge for the same reason.
- **`settled`**: answer when no frame has been drawn for N ms. Robolectric's `settleMs` is this
  already; on apksim it would read the compositor's counters (`ctl <instance> gpu`).
- **`selected` and `checked` on a node**, as `state`, which the Robolectric `hierarchy` already has.

### The surface

| Surface | Fit |
| --- | --- |
| **CLI verb `android-simulator crawl <apk>`** | The first one. It sits beside `check` and `privacy` in `AndroidSimulatorCommand`: starts the app through the same CLI, takes every launch option (`--state`, `--form-factor`, `--backend`), writes to `--out` (`build/simulator-crawl`), prints one line a screen. |
| **Inside `check`** | `check`'s `navigation` is already a depth-one crawl (each label on the first screen, back, at most 8). The crawler is that check with a queue. Sharing the code (`CommonChecks` in `:simulator-testing`) is the reuse; folding the sitemap into `check` is not, because `check` passes or fails and a sitemap does neither. |
| **MCP tool** | Not a new `simulator_*` tool at first. A crawl takes minutes, and MCP calls in this server are short. `simulator_command` could carry `{"cmd":"crawl", ...}` once the crawler lives behind the channel; until then the skill runs the CLI verb. The sitemap is a natural MCP App resource later (the viewer in `simulator.html` already shows screenshots). |
| **Skill workflow** (`android-simulator` plugin) | Cheap and useful straight away: "map this app" runs `crawl`, reads `graph.json`, then drives the screens it wants with `simulator_command`. An agent's first minutes in an unknown app go on exactly this. |
| **sim.coo.ee** | Later. A crawl is a batch job with an artifact (the sitemap), which fits the service better than a live session does, and apksim's start time suits a shared host. It waits on apksim being available there at all (Linux x86_64 only, 320 MB pack, GPU libraries). |

### Which backend does what

- **Default: the backend the session already uses.** `crawl` takes `--backend`, as
  `simulator_launch` does today, and as the `--backend <device>=apksim` work in progress will for
  a named device. The crawler should not choose.
- **apksim for breadth**: plain apps, CI on every commit, restarts by the dozen.
- **Robolectric for reach**: anything behind sign-in, Play services, a paired watch, a fold, a
  permission. Also for **coverage numbers**: its `navigation` command reports Jetpack Navigation
  destinations and activities visited against the total (`destinationsVisited` /
  `destinationsTotal`, `unvisitedDestinations`), so a crawl there can say "9 of 14 destinations"
  instead of "10 screens". apksim has no such hook.
- **Both, compared**: the same crawl on both backends is a differential test of the simulator
  itself. A screen Robolectric reaches and apksim does not (or the reverse) is a shadow or a fake
  that disagrees with the real framework. That is a use for the crawler this repository has and
  an app developer does not.

### What it reuses

- **`apksim-bridge`** (PR #610): the launch, the `ready` event, `hierarchy`, `tap`, `back`,
  `swipe`, `screenshot`, `info`. Unchanged.
- **The control protocol** and its schema: no new command for a first version.
- **Selectors**: `tap` by `text` and `index` is what a replayed path should send, instead of the
  coordinates the script sends. The script kept coordinates to stay small.
- **`info.screenFingerprint`** on Robolectric, which the scenario recorder already uses for
  `waitFor: { screen: … }`. The crawler's fingerprint and that one should become one definition;
  the findings above (named nodes only, digits replaced) are input to it.
- **Scenarios**: a path to a screen is a list of taps, which is a scenario. Exporting each
  screen's path as a `--scenario` file turns a crawl into replayable tests with no test code, and
  is a small step from `ScenarioRecorder`.
- **`check`'s reporting**: a screenshot a step and JUnit XML, for the crashes and ANRs a crawl
  finds on the way (apksim's exit status 1 and 3 name them).

### The smallest first PR

`android-simulator crawl <apk> [--backend …] [--out …] [--max-actions N] [--max-depth N]`:

- the crawl loop in Kotlin in `:simulator-testing`, beside `CommonChecks`, over the `Simulator`
  client it already has (so it runs on whatever the CLI launched);
- `graph.json` and `index.html` out, the same shape as the script's;
- one test on a sample with a known graph (`samples/accessibility`: three screens), on Robolectric;
- a section in `docs/SIMULATOR.md`, and a preview shot of the sitemap in `WebPreviewShots.kt`,
  since it is UI.

About three to four days: one for the loop and its report, one for restart and replay on both
backends, one for the test, docs and preview shot, and slack for what a real app does to it.
Scenario export, coverage from `navigation`, exported-activity seeds and the MCP surface are each a
follow-up of a day or two.

### What blocks it

- **Nothing blocks it on Robolectric.** It could ship there first and gain apksim when the bridge
  is ready.
- **The bridge is too slow to crawl with**: 5 to 6 s a tap, against 1 to 2.7 s on the socket. The fix is one long-lived connection
  instead of a JVM a command. That needs either apksim's socket protocol documented (it is simple:
  it was spoken from 20 lines of Python here) or a `ctl --batch` mode in the `android` CLI. This
  is a request to the apksim owners, not work in this repository.
- **apksim is hidden and experimental**: behind `ANDROID_CLI_APKSIM=1`, with no compatibility
  promise for its commands, its `dump-views` JSON or its `DROIDSIM-RUN` lines, all of which the
  bridge parses.
- **macOS arm64 and Linux x86_64 only**, a 320 MB download on first use, and GPU libraries for any
  app that uses `RuntimeShader`.
- **APK signing**: apksim checks v2 signatures as a device does; debug builds pass.
- **No Play services on apksim**: the crawl of most store apps ends at the first screen. That is
  the case for running the same crawler on Robolectric, not a blocker.

## Not verified

- macOS. Everything ran on Linux x86_64.
- Any app beyond the three samples: no third-party APK, no app with Play services, WebView, login
  or network.
- apksim with a real GPU, or in a window (all runs `--headless`).
- That the fingerprint is stable from one run to the next, or across fonts and locales.
- The `--backend <device>=apksim` work in progress: it is not on this branch, so the section above
  describes it from its description.
- The effort estimate: it is a judgement, not a measurement.
- The screenshots were looked at for `glimmer` only (which is how the crossfade was found), and
  `index.html` was opened once, for `glimmer`. Neither is in git; the crawl writes them to
  `build/crawl/`.
