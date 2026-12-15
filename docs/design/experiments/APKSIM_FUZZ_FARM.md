# Experiment: a crash/ANR fuzz farm on apksim

A time-boxed experiment (about two hours, 2026-12-15), not a design that is built. The question:
is `android apksim` fast enough to run many instances in parallel, feed each random input, and
catch crashes and ANRs with their stacks?

**Verdict: yes, with one condition.** One instance takes about 250 input events a second and
0.5 of a core; a 4-core machine does about 880 events a second across four instances; crashes and
ANRs come back with an exit code and a full Java stack; a recorded session replayed 5 times out of
5. The condition: events must go over apksim's control socket, which is undocumented. Through the
documented route (`android apksim input ...`, which `apksim-bridge` in #610 uses) an event costs
0.6 s, and the farm is 150 times slower. The Robolectric simulator's `tap` managed 3.7 a second
here, so it is where a finding is reproduced and explained, not where it is searched for.

Everything below was measured on one machine: a 4-vCPU cloud VM (Xeon 2.3 GHz), 15 GB, Linux
x86_64, no GPU (apksim's software renderer), apksim `droidsim 0.1.0`, framework
`android-17.0.0_r1` (API 37), Android CLI pack 1.1.17205650. [What was not verified](#not-verified)
is a long list; read it before relying on a number.

## What was run

The target is [`samples/fuzz-target`](../../../samples/fuzz-target): 24 buttons in a grid, views
only. Four of its failures are deliberate:

| Failure | How it is reached | Chance per random tap |
| --- | --- | --- |
| `CRASH` | one tap; `IllegalStateException` on the main thread | 1 in 24 |
| `BG` | one tap; `IllegalArgumentException` on another thread, 100 ms later | 1 in 24 |
| `ANR` | one tap; the main thread sleeps for a minute | 1 in 24 |
| `DeepCrash` | `B7`, `B14`, `B21` in that order with no other button between | 1 in 13,824 |

`--es only deep` on the launch intent leaves only the named failures armed.

The farm is [`scripts/spikes/apksim/fuzz_farm.py`](../../../scripts/spikes/apksim/fuzz_farm.py),
under 400 lines of standard-library Python. Each instance is a thread that starts
`android apksim <apk> --headless --fresh --instance fuzz-N`, waits for `DROIDSIM-RUN idle`, and
sends a stream of events seeded with `<seed>/<instance>/<session>`: 80% taps, 10% swipes, 5% keys,
3% text, 2% scrolls. When the process dies it files the session under a signature (the exception
and the first frame that is the app's) with the events sent and the report, and starts a fresh
session.

```sh
./gradlew :samples:fuzz-target:assembleDebug
APK=samples/fuzz-target/build/outputs/apk/debug/fuzz-target-debug.apk
python3 scripts/spikes/apksim/fuzz_farm.py $APK --instances 4 --seconds 25 --seed 11
python3 scripts/spikes/apksim/fuzz_farm.py $APK --instances 4 --seconds 90 --seed 1 \
  --stop-on DeepCrash -- --es only deep
python3 scripts/spikes/apksim/fuzz_farm.py $APK \
  --replay build/apksim-fuzz/findings/<signature>/events.txt -- --es only deep
```

## Numbers

### Events per second, per instance

| Route | Events/s | Note |
| --- | --- | --- |
| control socket, one connection | 240 to 265 | `fuzz-target`, phone profile; a tap's round trip is 1 to 3 ms |
| the same, Compose app (`samples/redraw`) | 322 | |
| the same, `--profile wear` | 293 | |
| `android apksim input ...` per event | 1.5 to 1.7 | 0.59 s each: the CLI's JVM starts every time |
| Robolectric simulator, `tap` over `--control stdio` | 3.7 | 74 taps in 20 s; why was not diagnosed |

The socket rate is not CPU-bound: the engine used 0.62 of a core on the phone profile, 0.45 on
`phone-small`, 0.26 on `wear`, 0.37 for the Compose app. Something else paces it, probably frames;
this was not investigated.

### Instances per machine

20 seconds each, no failure armed (`--es only none`), sessions never restarted:

| Instances | Events/s, total | Events/s, each | Start to idle | Load average |
| --- | --- | --- | --- | --- |
| 1 | 254 | 266 | 0.87 s | |
| 2 | 483 | 257 | 1.2 s | |
| 4 | 882 | 238 | 1.4 s | 2.4 |
| 8 | 590 | 87 | 2.9 s | 4.6 |
| 16 | 409 | 34 | 4.6 s | 8.7 |

- **CPU is the limit, and oversubscribing costs.** Throughput peaks at one instance per core and
  falls past it: 16 instances did less than half of what 4 did. Plan one instance per core.
- **Memory is not the limit.** The engine's RSS peaked at 250 to 285 MB (phone; 198 MB for wear),
  and the `android` CLI's own JVM stays alive beside each instance at about 95 MB. Much of the
  engine's memory is shared: available memory fell by about 160 MB per instance (15.2 GB with one,
  12.7 GB with sixteen). This machine would hold about 80 instances and can feed 4.
- Four instances of the Compose app did 1,143 events/s.
- "Start to idle" includes the CLI's JVM. With 16 starting at once it is 4.6 s.

### Finding the planted failures

All four armed, 4 instances, 25 s, seed 11: all three shallow failures were filed within 7.3 s
(`CRASH` at 1.3 s, `BG` at 1.5 s, `ANR` at 7.2 s; an ANR takes the watchdog's 5 s to declare), 30
failing sessions in 34.

`DeepCrash` only (`--es only deep`, 4 instances, stop at the first):

| Seed | Time to find | Events, all instances | Session, events in it |
| --- | --- | --- | --- |
| 1 | 13.6 s | 10,478 | `1/1/0`, 2,630 |
| 2 | 68.1 s | 57,746 | `2/0/2`, 4,846 |
| 3 | 39.1 s | 33,377 | `3/2/1`, 3,638 |
| 4 | 13.7 s | 11,264 | `4/3/0`, 2,767 |
| 5 | 22.4 s | 19,293 | `5/2/0`, 4,771 |
| 1 again | 11.9 s | 10,005 | `1/1/0`, 2,630 |

Found in 5 of 5 seeds, in 12 to 68 s. A 1-in-13,824 sequence is what blind random input can reach
in a minute at this rate; each further required step multiplies the time by 24.

### Crash and ANR stacks

Both are recoverable, without logcat:

- **Exit code**: 1 for a crash, 3 for an ANR, through the `android` wrapper unchanged.
- **A crash** writes `~/.apksim/run/<instance>/last_crash.txt`: the reason line and the Java
  stack, for a main-thread and a background-thread exception alike. The same `FATAL EXCEPTION`
  block is on stderr, and stdout has `DROIDSIM-RUN crash thread=main exception=<class>`.
- **An ANR** puts `ANR in <package>`, the reason and the main thread's stack on stderr, and
  `DROIDSIM-RUN anr process=... waited_ms=5000 main_top=<frame>` on stdout. There is no report
  file for it.
- `logcat --instance X` reads an in-process buffer, so it is gone with the process. The run's
  stderr is the log to keep.

### Reproducibility

- **The same seed gives the same finding**: seed 1 found `DeepCrash` twice in session `1/1/0` with
  the same 2,630 events. Which session finds it first is fixed by the seed; the wall time is not.
- **Replay**: each finding's `events.txt` replayed into a fresh instance gave the same signature
  5 times out of 5, for `CRASH`, `BG`, `ANR` and a 4,846-event `DeepCrash` (19 s to replay).
- **The last event is not the culprit.** A tap is acknowledged before the click it posts has run,
  so 1 to 6 more events are sent before the socket closes. A log needs minimising before a person
  reads it; that was not built.
- **One crash had no stack.** Once, `BG` was tapped and then `ANR` within its 100 ms: the process
  exited 1 with no `FATAL EXCEPTION` on stderr and no `last_crash.txt`. It was seen once and not
  investigated; the farm files it as `crash: no stack`.

### Monkey-like support in apksim

None. `help` lists `input` (tap, swipe, down/move/up, key, text, scroll, pinch), `am`
(start, broadcast, force-stop, instrument), `ctl` and `rotate`; there is no `monkey` and no
random-event option. `adbd` lets the real `adb` reach an instance, and its help names `shell am
start|instrument` only; `adb shell monkey` through it was not tried. The randomness has to be the
caller's, which is also what makes it seedable.

### Against the Robolectric simulator

The same APK in `android-simulator --headless --control stdio --sdk 36`, one instance:

| | apksim | Robolectric simulator |
| --- | --- | --- |
| Start to ready | 0.8 to 1.4 s | 19.2 s the first time, 4.4 to 5.2 s after |
| Taps per second | 240 to 265 | 3.7 |
| Memory per instance | 250 to 285 MB, plus 95 MB of CLI | 710 to 760 MB across its processes |
| Main-thread crash | exit 1, stack | exit 1, stack on stderr |
| Background-thread crash | exit 1, stack | an `error` event (`kind: crash`, thread, stack); the app keeps running |
| ANR | exit 3 after 5 s, main thread's stack | nothing: `tap` had not answered after 30 s |

At these rates the 1-in-13,824 crash costs about a minute of one apksim instance and about an hour of
one Robolectric instance. That is an extrapolation from the tap rate; the Robolectric search was
not run, and neither was Robolectric in parallel.

## What is blocked

- **The control socket is undocumented.** Its protocol was read from a `strace` of apksim's own
  `input` command: a command line in, `OK <bytes>\n` and the payload out, many commands on one
  connection, an error as one line. It may change with any pack. Without it the farm does 1.7
  events/s per instance.
- **apksim is hidden and experimental**: `ANDROID_CLI_APKSIM=1`, a 320 MB pack on first use, the
  native binary refuses to run outside the `android` wrapper.
- **No ANR detection in the Robolectric simulator**, so a farm on that backend finds crashes only.
- **No Play services in apksim**, so an app that needs sign-in or Firebase stops at its first
  screen, and random input there finds nothing.
- **Blind random input is shallow.** Three ordered steps were reachable; an app behind a login
  form or a long list is not, without the view tree (`ctl <instance> dump-views` gives it as
  JSON) steering the events.

## Recommended design

1. **One fuzz loop, in the backend, behind one control command.** `{"cmd":"fuzz","seed":"1",
   "events":5000,"weights":{...}}` answers `{"sent":N,"outcome":"crash|anr|finished|alive",
   "signature":..., "report":..., "events":[...]}`. Per-event round trips over the control channel
   are what make both backends slow from outside; the loop belongs next to the app.
2. **A farm above it that is only process management**: one instance per core, a session of a few
   thousand events from fresh data, the seed `<seed>/<instance>/<session>`, findings filed by
   signature keeping the shortest log.
3. **Replay and minimise before reporting**: replay a finding to confirm it, then drop events
   (halves, then singles) while the signature holds.
4. **Steer with the view tree**: tap the centres of clickable nodes most of the time, random
   points the rest; type into focused editors. This is the step that makes real apps reachable.
5. **Confirm on Robolectric** where a finding needs explaining: replay the minimised log there
   and attach its `errors` report.

## How it fits android-simulator

### The surface

- **A CLI verb, `android-simulator fuzz <apk>`**, beside `start`, `scenario` and `store` in
  `SimulatorMain.kt`: `--seed`, `--events`, `--seconds`, `--instances`, `--backend`, `--replay
  <events>`, writing `build/fuzz/<apk>/report.md` and `report.json` in the shape
  `scripts/apk_triage.py` writes. This is the first surface: a fuzz run is a batch job with files
  as its result, which is what a verb is for and what CI calls.
- **`adb shell monkey` on the virtual ADB device.** `docs/SIMULATOR.md` maps `monkey -p <pkg> 1`
  to `launch` and refuses random events. Mapping `monkey -p <pkg> -s <seed> <count>` to the `fuzz`
  command is the surface people already know, and costs little once the command exists.
- **MCP: no new tool at first.** `simulator_command` already carries any control command, so
  `{"cmd":"fuzz",...}` works there for one session. A farm is minutes of CPU on every core, which
  is a poor fit for a tool call; the android-simulator skill should name the CLI verb as the
  workflow ("fuzz this APK, then open the finding in `simulator_launch`").
- **sim.coo.ee: later.** The service would need apksim installed, which is not ours to ship while
  it is hidden, and a job queue for work that takes every core. A Robolectric-only fuzz there is
  too slow to offer.

### Which backend does what

| Part | Backend | Why |
| --- | --- | --- |
| The search: many seeded sessions | apksim | 250 events/s, 1 s restarts, ANR detection, the real framework |
| Apps that need Play services, Firebase, a paired watch or a second device | Robolectric | apksim has none of them; its fakes and multi-device world are the simulator's |
| Confirming and explaining a finding | Robolectric | the `errors` report, the network inspector, shadows that say what was refused |
| Regression: a minimised log as a test | either | a few dozen events run in seconds on both |

It should run on both through one control command, not through one implementation. Through the
existing `apksim-bridge` as it is in #610 the search would do 1.7 events/s, so the bridge has to
speak the control socket first (or the loop has to run inside one `android apksim` call, which
apksim does not offer). The `--backend <device>=apksim` work is the right selector: `fuzz
--backend apksim` for the search, the default backend for the confirmation.

### What it reuses

- **`apksim-bridge`** (#610): the launch, the wait for `DROIDSIM-RUN idle`, the exit-code reading
  and the command mapping. It needs a socket transport and the `fuzz` command.
- **The control protocol** (`docs/schema/android-simulator-control.schema.json`): `fuzz` is one
  more command there, generated into `docs/SIMULATOR.md` and the Python client by
  `scripts/control_protocol.py`. A finding can reuse the `error` event's crash shape (`kind`,
  `exception`, `thread`, `stack`), which the Robolectric backend already emits; `anr` is a new
  kind.
- **`scripts/apk_triage.py`**: its report layout and its `Simulator` driver
  (`.github/scripts/simulator_smoke.py`); the fuzz report is a triage report with findings.
- **Screenshots and compare**: a screenshot after replaying a minimised log, one event before the
  failure, is the evidence a person wants; apksim's `screenshot` is already mapped by the bridge.
  Comparing the two backends' screens on the same log would say whether a finding is the app's or
  a backend's. Neither was tried.
- **androidTest support**: a minimised log could be written out as an instrumented test. apksim
  has `am instrument`; it was not tried here.
- **The simulator's errors** (`docs/design/SIMULATOR_ERRORS.md`, `crash.uncaught`): the signature
  a finding is filed under should be the one the `errors` report already computes, not a second
  scheme.

### The smallest first PR

`apksim-bridge` speaks the control socket for `tap`, `swipe`, `key` and `text`, falling back to
the CLI when the socket does not answer as expected, with a test on the framing. It ships nothing
new to a user, makes every apksim session about 300 times faster per input, and is the piece the
fuzz command cannot work without. The second PR is `{"cmd":"fuzz"}` in the bridge plus
`android-simulator fuzz`, marked experimental like the backend.

What blocks it:

- apksim is hidden and experimental, and its socket is not an interface anyone promised. The
  fallback to the CLI keeps the bridge working when it changes; the farm's speed does not survive
  that. Asking the Android CLI's owners for a stable `input` batch mode, or for the socket to be
  documented, is the real unblocker.
- Platforms: only Linux x86_64 was run here. Whether the pack exists for other hosts was not
  checked.
- API 37 only, v2-signed APKs only, no Play services.
- #610 has to merge first.

## Effort

| Piece | Estimate |
| --- | --- |
| Socket transport in `apksim-bridge`, with fallback and tests | 1 to 2 days |
| `fuzz` control command (apksim), `android-simulator fuzz`, findings and replay | 3 to 4 days |
| Minimiser | 1 to 2 days |
| View-tree steering | 2 to 3 days |
| `fuzz` on the Robolectric backend, with an in-process loop and an ANR watchdog | 3 to 5 days |
| `adb shell monkey` mapping, skill workflow, docs | 1 to 2 days |
| A service feature on sim.coo.ee | not estimated; blocked on apksim's status |

About two weeks for a useful local tool on apksim; the Robolectric half is separate and optional.

## Not verified

- Any real app. Both targets are this repository's samples; one is views, one is Compose.
- Apps with native code, a native (signal) crash, WebView, Play services, or network.
- The `tv`, `auto`, `tablet` and `foldable` profiles; `wear` only for its event rate.
- More than 16 instances, a machine with more than 4 cores, a GPU renderer, macOS.
- Runs longer than 90 s: leaks, drift, disk use of `~/.apksim/run`.
- Why the socket rate is about 250 events/s when the engine is not CPU-bound.
- Why the Robolectric `tap` takes 270 ms, and whether it has a faster mode.
- The Robolectric simulator in parallel, and the hour-long search on it.
- `adb shell monkey` through `adbd`, `am instrument`, and `--transport cli` beyond a 15 s run.
- The crash with no stack: seen once.
- Timing-dependent failures in general: every replay here was of a failure that depends only on
  the order of events.
- `apksim-bridge` itself was not run; its per-command cost is the CLI's, measured directly.
