# Fuzz target sample

A grid of 24 buttons with failures a tap can reach: the fixture for the simulator's ANR report
(`Simulator smoke (anr)` in CI) and for timing input. Views only, no dependencies; it is not
published.

- **CRASH**: throws on the main thread.
- **BG**: throws on a background thread 100 ms later.
- **ANR**: blocks the main thread for a minute.
- **B7**, **B14**, **B21** tapped in that order, with no other button between them: throws
  `DeepCrash`.

The launch intent's `only` extra leaves only the named failures armed: `--es only deep`, or
`crash,bg`.

```sh
./gradlew :samples:fuzz-target:assembleDebug :simulator-cli:installDist
python3 .github/scripts/simulator_smoke.py --check anr --sdk 36 \
  --cli simulator/cli/build/install/android-simulator/bin/android-simulator \
  --apk samples/fuzz-target/build/outputs/apk/debug/fuzz-target-debug.apk
```
