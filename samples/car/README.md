# Car rooms

A Car App Library app for the simulator's car form factor (see
[docs/SIMULATOR.md, "Form factors"](../../docs/SIMULATOR.md#form-factors)). It has no activity: a
car's templates host binds its `CarAppService`, and the simulator is that host.

| Part | Exercises |
| --- | --- |
| `RoomsCarAppService` | the `androidx.car.app.CarAppService` action, which makes the APK a car app; `ALLOW_ALL_HOSTS_VALIDATOR`, since the simulator's host is not a signed Android Auto or AAOS host |
| `RoomsScreen` | `ListTemplate`: a header with the app icon, rows with texts and a click that pushes a screen, a row with a `Toggle`, and an action strip |
| `RoomScreen` | `PaneTemplate` with the back action, an image, an action that changes state and calls `invalidate()`, and one that is disabled while the lights are off |
| `ModeScreen` | a selectable `ListTemplate` (`setOnSelectedListener`): a tap selects the row through the list's delegate |
| `PlacesScreen` | `PlaceListMapTemplate` with `DistanceSpan` and `ForegroundCarColorSpan` text, as a point-of-interest app (Confetti) writes it |
| `ScenesScreen` | `GridTemplate`, whose items have an image and show a `CarToast`, and one that is loading |

```
./gradlew :simulator-cli:installDist :samples:car:assembleDebug
simulator/cli/build/install/android-simulator/bin/android-simulator \
    samples/car/build/outputs/apk/debug/car-debug.apk
```

Driven over the control channel (`--control stdio`), `{"cmd":"tap","text":"Living room"}` opens
the room's pane, `{"cmd":"tap","text":"Turn off"}` switches its lights, `{"cmd":"back"}` returns to
the list (now "Lights off"), and `{"cmd":"tap","text":"Away  [off]"}` flips the toggle.
