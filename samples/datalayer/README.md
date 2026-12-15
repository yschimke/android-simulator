# Data Layer pair

A phone app and a watch app of one package, `com.example.pair`, that talk over the Wearable Data
Layer, which delivers only between the same package on each device:

| Module | Shows | Does |
| --- | --- | --- |
| `:samples:datalayer-phone` | `Phone: <n> taps`, then `Phone: <n> sent to <nodes>` | its button counts taps, sends `hi <n>` to every connected node (alone, the node list fails: a phone alone has no Wear OS companion app, `--wear-companion`) and puts the count as the data item `/count` |
| `:samples:datalayer-watch` | `Watch got <message>`, or `Watch: <n> taps`; below it `Data: count <n>` | shows each message it hears and the phone's `/count` data item; its button counts taps |

They are the fixtures for `AppSimulatorLauncherTest`'s paired and bundle runs: the phone's message
must arrive on the watch, and the phone app is the second app of a bundle. Build them and point the
test at them:

```
./gradlew :samples:datalayer-phone:assembleDebug :samples:datalayer-watch:assembleDebug
cp samples/datalayer/phone/build/outputs/apk/debug/datalayer-phone-debug.apk "$APP_SIMULATOR_E2E_DIR/pairphone.apk"
cp samples/datalayer/watch/build/outputs/apk/debug/datalayer-watch-debug.apk "$APP_SIMULATOR_E2E_DIR/pairwatch.apk"
```

Or run the pair directly:

```
android-simulator samples/datalayer/phone/build/outputs/apk/debug/datalayer-phone-debug.apk \
  --pair samples/datalayer/watch/build/outputs/apk/debug/datalayer-watch-debug.apk
```

Both depend on a current `androidx.activity`, as a real app does through AppCompat or Compose.
`play-services-base` names `ActivityResultLauncher` (activity 1.2+) in `GoogleApiAvailability`'s
method signatures and brings only activity 1.0 itself; ART resolves those signatures when a method
is called, the simulator's JVM when the class initialises, so without it the watch cannot start.
