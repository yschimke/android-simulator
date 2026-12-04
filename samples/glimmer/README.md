# Jetpack Compose Glimmer demos

AndroidX's Glimmer demo app (`xr/glimmer/integration-tests/demos`), built here against the
published `androidx.xr.glimmer:glimmer` 1.0.0-alpha23 and `androidx.xr.projected:projected`
1.0.0-alpha15, so it runs in the simulator as a phone app with a pair of AI glasses.

Its sources are copied from AndroidX at
[`ab58401298dbc69aec7b6d304f1271e4ddd4b904`](https://android.googlesource.com/platform/frameworks/support/+/ab58401298dbc69aec7b6d304f1271e4ddd4b904/xr/glimmer/)
(Apache 2.0): the demos under `androidx.xr.glimmer.demos`, and the samples they show from
`xr/glimmer/glimmer/samples`. Changes from the original:

- the circular progress indicator's samples and demos are removed: that API is newer than
  alpha23;
- `androidx.annotation.Sampled` is a local stand-in, as `annotation-sampled` is not published.

On the phone, `DemoActivity` sends the demo list to the glasses as soon as they are connected.
On the glasses it is driven by the touchpad and the D-pad, which the simulator's **AI glasses**
panel (and the `touchpad` and `key` commands) send:

```sh
./gradlew :simulator-cli:installDist :samples:glimmer:assembleDebug
simulator/cli/build/install/android-simulator/bin/android-simulator \
  --form-factor phone samples/glimmer/build/outputs/apk/debug/glimmer-debug.apk
```

## On sim.coo.ee

Three Glimmer apps, each run as a phone with the glasses connected. A page shows a **Phone /
Glasses** switch above the device for the glasses' display. Each config is the body of `PUT
/admin/simulator/apps/{app}`, with the APK uploaded to `…/apks/phone`.

`glimmer-demos`: this sample (`glimmer-debug.apk`).

```json
{"label": "Glimmer demos", "repository": "yschimke/android-simulator",
 "description": "Jetpack Compose Glimmer's own demos, on a pair of AI glasses.",
 "access": "signed-in"}
```

`xr-snippets`: the `xr` module of [android/snippets](https://github.com/android/snippets)
(`./gradlew :xr:assembleDebug`, tested at `c1a949b`). Its phone activity's Launch button opens the
Glimmer card on the glasses.

```json
{"label": "XR snippets", "repository": "android/snippets",
 "description": "The Android XR and AI glasses snippets from developer.android.com.",
 "access": "signed-in"}
```

`glimmer-weather`: [jpcottin/CliWeatherApp](https://github.com/jpcottin/CliWeatherApp) (MIT,
`./gradlew :app:assembleDebug`, tested at `4551bc6`). "Send to Glasses" shows the forecast as a
Glimmer card. It reads [Open-Meteo](https://open-meteo.com) (no key), so it needs a network and
the two hosts, which must also be on the runner's egress list (`SIM_EGRESS_HOSTS`):

```json
{"label": "Glimmer weather", "repository": "jpcottin/CliWeatherApp",
 "description": "A weather app with an AI glasses card, on Open-Meteo.",
 "access": "signed-in", "network": "wifi",
 "allowHosts": ["api.open-meteo.com", "air-quality-api.open-meteo.com"]}
```

In the simulator the forecast loads but the place name reads "Unknown".
