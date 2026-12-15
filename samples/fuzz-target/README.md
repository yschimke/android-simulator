# Fuzz target sample

A grid of 24 buttons with failures a fuzzer can reach, for the
[apksim fuzz farm experiment](../../docs/design/experiments/APKSIM_FUZZ_FARM.md). Views only, no
dependencies; it is not published.

- **CRASH**: throws on the main thread.
- **BG**: throws on a background thread 100 ms later.
- **ANR**: blocks the main thread for a minute.
- **B7**, **B14**, **B21** tapped in that order, with no other button between them: throws
  `DeepCrash`.

The launch intent's `only` extra leaves only the named failures armed: `--es only deep`, or
`crash,bg`.

```sh
./gradlew :samples:fuzz-target:assembleDebug
python3 scripts/spikes/apksim/fuzz_farm.py \
  samples/fuzz-target/build/outputs/apk/debug/fuzz-target-debug.apk --instances 4 --seconds 25
```
