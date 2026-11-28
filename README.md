# android-simulator

Run Android and Wear OS APKs directly on the JVM via Robolectric's simulator — with a desktop
window, a JSON-lines `--control stdio` channel for agents, virtual ADB/gRPC device hosting,
paired phone + watch Data Layer, live reload, and desktop host builds of native libraries.

Extracted from [yschimke/compose-ai-tools](https://github.com/yschimke/compose-ai-tools). See
[`docs/SIMULATOR.md`](docs/SIMULATOR.md) for the full reference.

## Modules

- `simulator/core` — shared Robolectric simulator core, navigation, displays, inputs, networking,
  media, permissions, notifications, background work, AppSearch, APK dex-to-jar converter.
- `simulator/wearable` — paired phone + Wear OS Wearable Data Layer and companion shadows.
- `simulator/mobile` — phone launcher, system UI, lock screen, AppWidget hosting.
- `simulator/wear` — Wear OS launcher, tiles, watch faces, Watch Face Push, complications.
- `simulator/gms-auth` — Google Play services Auth & Identity simulation.
- `simulator/gms-location` — Google Play services Location simulation (`FusedLocationProviderClient`,
  `GeofencingClient`, `SettingsClient`, `ActivityRecognitionClient`).
- `simulator/gms-maps` — Google Play services Maps simulation (`MapsInitializer`, `MapView` Canvas
  renderer, and `GoogleMap` / `maps-compose` delegate proxy).
- `simulator/play-billing` — Google Play Billing simulation over `com.android.vending`'s
  `IInAppBillingService` AIDL binder.
- `simulator/firebase*` — Firebase services, emulator wiring, messaging, and telemetry hosts.
- `simulator/host` — `LaunchMain`, control protocol, `-javaagent` hot-swap, and module assembly.
- `simulator/cli` — `android-simulator` CLI, supervisor, pool, paired launch, live reload,
  scenario runner, virtual ADB/gRPC device, DWF runtime resolver, and `HostNativesProvision`.
- `host-natives/` — desktop host builds of Android native libraries (`graphics-path`, `filament`,
  `rive`) and their index.

## Build & test

Requires JDK 17+ for Gradle and an Android SDK platform (`ANDROID_HOME` with `platforms/android-36`).

```sh
./gradlew check :simulator-cli:installDist
```
