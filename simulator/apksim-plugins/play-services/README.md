# Google Play services for apksim

Answers Google's own, unmodified clients in an app (`play-services-*`, Firebase Messaging, Play Billing, Play
Core, Credential Manager), so an app that needs Play services runs on a device that has none. It works at the
Binder, below the client's code, so an app shrunk by R8 works too. Nothing goes to Google: accounts, tokens,
prices, ads and cards are made up.

| Part | Clients | Commands |
| --- | --- | --- |
| `location` | fused location, geofences, detected activity | `gms-location` |
| `messaging` | Firebase Cloud Messaging: the token, and messages | `fcm` |
| `signin` | `GoogleSignIn`, `Identity`, Credential Manager, passkeys, Restore Credentials | `google` |
| `store` | Play Billing, in-app updates, reviews, Play Integrity | `billing`, `update`, `review`, `integrity` |
| `maps` | Google Maps | `map` |
| `utilities` | advertising id, app set id, SMS codes, code scanner, Block Store, install referrer | `adid`, `sms`, `scan`, `blockstore`, `referrer` |
| `ads` | Google Mobile Ads | `ads` |
| `wallet` | Google Pay, Google Wallet | `pay` |
| `cast` | Google Cast | `cast` |
| `nearby` | Nearby Connections | `nearby` |
| `home` | Matter and Thread | `matter`, `thread` |
| `genai` | AICore, for ML Kit's GenAI Prompt and Agent APIs | `genai` |

Each command answers as `plugin play-services COMMAND [ARGS...]`, the form that apksim gives a plugin's commands
([aglose/apksim#1610](https://github.com/aglose/apksim/pull/1610)), and still by its bare name, which is what
`adb shell apksim` and a test have. `plugin play-services state` is all of them at once, in a line of JSON: what each
command answers without arguments (`answers`) and the parts the app has asked something of (`used`). The
`controls` command of `aglose-bridge` makes its control panels from it.

[SERVICES.md](SERVICES.md) has each part in detail: its commands, what was guessed and what is not there. The
Wearable Data Layer is apksim's own (`--experimental-gms-wearable`), which `aglose-bridge` passes beside this.

On a watch, `play/wear/WearCompanion` answers for the Wear OS companion's two services that
`androidx.wear:wear-phone-interactions` binds: notification bridging keeps what the app asks and does nothing with it, and a
sign-in on the phone says that no phone is connected.

**How it is put together.** `PlayServicesPlugin` installs the parts. `gms/` is what they share: the service
broker's handshake (`GmsBinder`), Google's packages and certificate (`GmsPackages`), its parcel format
(`SafeParcels`), its loader of modules (`ModuleLoader`) and the dialogs (`Sheet`, `Screens`). Google's clients
load some classes by name from Play services' package, whose class loader is the app's here, so
`appPackages` names every package but the plugin's own class. `src/hidden` has the few framework classes the
SDK leaves out, to compile against.

**What it was checked with.** `testapps/` has an app for each part, on Google's own client, with tests:

```bash
./gradlew :simulator-apksim-plugin-play-services:jar
./gradlew -p simulator/apksim-plugins/play-services/testapps assembleDebug assembleDebugAndroidTest
export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
simulator/apksim-plugins/play-services/check.sh OUT_DIR [APP...]
```

`check.sh` uses each app by hand (`checks/<app>.sh`), then runs its tests. An app builds on another release of
its client with the property in its `build.gradle.kts`, as `-PmapsClient=18.0.0`. Not compared with a Play
services emulator, and not run on a Mac or on arm64.
