# Triage: finding why an app misbehaves in the simulator

**Status:** the loop below, with the tools it uses checked in. It comes from getting Unity games to run
on the [bionic route](SIMULATOR_BIONIC.md) (Alto's Odyssey above all), where every step was first
done by hand.

An app that doesn't work in the simulator rarely says why. It hits something the simulator doesn't
have, takes a fallback, and carries on: no sound, a blank screen, a consent prompt it never gets
past. The work is finding that first refusal. The steps below go from cheapest to dearest. Stop at
the first one that names the cause.

## 1. Build the simulator the app needs

```sh
./gradlew :simulator-cli:installDist -Pandroid-simulator.bionic=true
```

- **Bionic stand-ins:** an APK whose code is native needs them. A Linux x86_64 host with clang
  builds them by default; `-Pandroid-simulator.bionic=true` says so on any host.
- **Cache:** the CLI compiles the stand-ins (`host-natives/bionic`) on first use. It keeps them in
  `~/.cache/composeai/host-natives/bionic/<key>`, keyed by their sources, so an edit there gets a
  fresh build.
- **Your own stand-ins:** `ANDROID_SIMULATOR_BIONIC=<dir>` runs a directory you built yourself with
  `host-natives/bionic/build.sh <dir>`, for example a stand-in with extra logging.

## 2. Triage run

```sh
python3 scripts/apk_triage.py app.apk --seconds 120
```

This runs the app headless and writes `build/triage/<apk>/report.md`, `report.json` and the whole
`log.txt`. The report has:

- **Headline:** whether it started and how fast, and whether it crashed or exited.
- **The screen:** screenshots at set times (`--shots`), each with how much is drawn and how much
  changed since the last one. A blank screen, a frozen one and an animating one read differently:
  - Alto's title overlay is about 1–2% drawn, changing slowly;
  - native-gl is 17% drawn, and 85% changes after a tap.
- **The error report:** the [`errors` command](SIMULATOR_ERRORS.md), in three parts:
  - `simulator`: what the simulator refused the app. Start here.
  - `network`: hosts the app could not reach.
  - `app`: the app's own error logs.
- **System services nothing answered:** the [`serviceStubs`
  command](SIMULATOR_ERRORS.md#system-services-nothing-answers). Each system-service method the
  app reached that an empty proxy answered with null, zero or false, most called first. Read it
  when the error report is empty and the app still behaves as if something is missing.

The same summary prints at the end of every simulator run, so a CI log has it too. The
`unity-sample` workflow runs a triage of a store game and puts its report in the job summary.

## 3. Steer the app past what stops it

- **`--pref name:key=value[:type]`** sets a shared preference, then restarts the app with its data
  kept. Use it for a first-run flag, or for a consent answer the app would otherwise wait for.
  Unity keeps `PlayerPrefs` in `<package>.v2.playerprefs`. For example, Alto's GDPR prompt goes away
  with:

  ```sh
  --pref com.noodlecake.altosodyssey.v2.playerprefs:Gdpr.IsGdprApplicable=0:int
  --pref com.noodlecake.altosodyssey.v2.playerprefs:Gdpr.IsGdprConsentGiven=1:int
  ```

- **`--tap x,y@seconds`** taps at a time, measured from the start.
- **Network:** blocked hosts show up as `network` errors, or in the app's own logs (Unity's curl
  reports `CONNECT tunnel failed`). In a sandbox with an allowlist, ask for a host to be allowed;
  don't look for the same data elsewhere.

## 4. Trace what native code asks for

- **`ANDROID_SIMULATOR_TRACE=dlopen`** prints every `dlopen` through bionic's `libc`, with the flags
  asked for and whether it loaded. This shows which optional libraries an engine probes for, and
  which it gives up on: `libaaudio.so`, `libvulkan.so`, `libOpenSLES.so`.
- **`ANDROID_SIMULATOR_TRACE=frames`** prints, once a second, how many frames a native OpenGL ES
  game swapped, at what size, and where the second went: in the game between swaps, or in the
  swap's pacing and readback. It tells "frozen" from "slow": Alto's Odyssey looked stuck on a dark
  screen while drawing 30–40 frames a second. Both switches go together: `dlopen,frames`.
- **`android-simulator app.apk --blockers`** lists, before the app runs, what it uses that the
  simulator lacks, only degrades or only simulates: native libraries, Play services, ad SDKs.
- **A debugger:** attach to the simulator JVM (find its PID with `jps -l` or `pgrep -f <apk>`),
  telling gdb to let the JVM's own signals through:

  ```sh
  gdb -p <pid> -ex 'handle SIGSEGV SIGBUS SIGILL SIGFPE SIGUSR2 nostop noprint pass' \
      -ex 'info threads'
  ```

  `info threads` names an engine's threads. A breakpoint on a stand-in's function, such as
  `AAudioStreamBuilder_openStream` or `slCreateEngine`, shows whether the app ever asks. Attaching is too late for start-up; for that,
  use the trace, or a stand-in with logging through `ANDROID_SIMULATOR_BIONIC`.

## 5. Fix it in general, not for one app

Each refusal found so far was a gap that any app could hit. Fix the stand-in or the shadow, not the
app:

- glibc refused a `dlopen` mode that bionic accepts;
- there was no `libaaudio.so`;
- `AudioManager` had no output properties;
- a crash handler took signals the JVM needs.

Where the simulator still has to say no, report it (`ErrorReport.simulator`, or `report_error` in a
stand-in), so the next app's triage names it.

## 6. Prove the fix

A test that only passes is not evidence. Show it fails without the fix:

```sh
scripts/run-at.sh HEAD~1 host-natives --with host-natives/test_bionic_libc.py -- \
  python3 -m unittest host-natives.test_bionic_libc
```

`run-at.sh` takes the older commit's copy of the named paths (through `git archive`, leaving the
checkout alone) and lays today's test over it. It then runs the command there. Put the failure and
the passing run in the PR.

For a fix an app needs, add a check to a sample, so CI keeps it: `samples/native-gl` probes
AAudio, the `AudioManager` properties, `dlopen`'s modes and the main looper. Its smoke check
(`simulator_smoke.py --check native-gl`) requires each one.
