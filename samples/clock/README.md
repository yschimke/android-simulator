# Clock sample

A sample app with a 7-day trial, a daily WorkManager periodic sync, and a weekly `AlarmManager`
repeating alarm.

## Run the 30-day fast-forward scenario

```sh
./gradlew :samples:clock:assembleDebug :simulator-cli:installDist
simulator/cli/build/install/android-simulator/bin/android-simulator \
  samples/clock/build/outputs/apk/debug/clock-debug.apk \
  --scenario samples/clock/scenario.yaml
```

The scenario starts the device at `2026-06-01T09:00:00Z` (`state.yaml`), advances the clock by
`P30D`, and asserts the trial-expired screen, 30 daily sync runs, and 4 weekly alarms.
