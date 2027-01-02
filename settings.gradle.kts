pluginManagement {
  includeBuild("build-logic")
  repositories {
    google {
      mavenContent {
        includeGroupAndSubgroups("androidx")
        includeGroupAndSubgroups("com.android")
        includeGroupAndSubgroups("com.google")
      }
    }
    gradlePluginPortal()
    mavenCentral()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
  repositories {
    google {
      mavenContent {
        includeGroupAndSubgroups("androidx")
        includeGroupAndSubgroups("com.android")
        includeGroupAndSubgroups("com.google")
      }
    }
    mavenCentral()
    // The tooling API is only on Gradle's repository. Asked of it alone: Maven Central does not have
    // it, and a 429 from Central on the way there failed the build instead of moving on.
    exclusiveContent {
      forRepository { maven("https://repo.gradle.org/gradle/libs-releases") }
      filter { includeModule("org.gradle", "gradle-tooling-api") }
    }
    // A snapshot of compose-preview-daemon's extractors (`lib-extractors/`), published from its
    // checkout with `publishToMavenLocal`, for trying one before it is released.
    // Likewise a snapshot of rc-players (`publishPlayersToMavenLocal`), while the catalog names one.
    val rcPlayersSnapshot =
      Regex("(?m)^rc-players = \"[^\"]*-SNAPSHOT\"").containsMatchIn(
        file("gradle/libs.versions.toml").readText(),
      )
    if (
      rcPlayersSnapshot ||
        providers.gradleProperty("composeai.extractorsVersion").orNull?.endsWith("-SNAPSHOT") == true
    ) {
      mavenLocal { content { includeGroup("ee.schimke.composeai") } }
    }
  }
}

rootProject.name = "android-simulator"

include(":simulator-chromium")

project(":simulator-chromium").projectDir = file("simulator/chromium")

include(":simulator-findings")

include(":simulator-screen-video")

project(":simulator-findings").projectDir = file("simulator/findings")

project(":simulator-screen-video").projectDir = file("simulator/screen-video")

include(":simulator-plugin-api")

project(":simulator-plugin-api").projectDir = file("simulator/plugin-api")

include(":simulator-core")

project(":simulator-core").projectDir = file("simulator/core")

// `:simulator-core`'s Robolectric tests that are on TestBalloon.
include(":simulator-core-testballoon")

project(":simulator-core-testballoon").projectDir = file("simulator/core-testballoon")

include(":simulator-aglose-apksim")

project(":simulator-aglose-apksim").projectDir = file("simulator/aglose-apksim")

include(":simulator-leaks")

project(":simulator-leaks").projectDir = file("simulator/leaks")

include(":simulator-wearable")

project(":simulator-wearable").projectDir = file("simulator/wearable")

// The Wearable Data Layer for an experimental apksim device (`--experimental`), as a dex jar for the
// Android CLI's `android apksim`: the distribution's `lib-apksim/`.
include(":simulator-apksim-peer")

project(":simulator-apksim-peer").projectDir = file("simulator/apksim-peer")

// Plugins for aglose's apksim (`--backend aglose`), the distribution's `lib-apksim-plugins/`, and the
// API of apksim's that they compile against (simulator/apksim-plugins/README.md).
include(":simulator-apksim-plugin-api")

project(":simulator-apksim-plugin-api").projectDir = file("simulator/apksim-plugins/api")

include(":simulator-apksim-plugin-app-data")

project(":simulator-apksim-plugin-app-data").projectDir = file("simulator/apksim-plugins/app-data")

include(":simulator-apksim-plugin-app-functions")

project(":simulator-apksim-plugin-app-functions").projectDir =
  file("simulator/apksim-plugins/app-functions")

include(":simulator-apksim-plugin-firebase-auth")

project(":simulator-apksim-plugin-firebase-auth").projectDir =
  file("simulator/apksim-plugins/firebase-auth")

include(":simulator-apksim-plugin-host")

project(":simulator-apksim-plugin-host").projectDir = file("simulator/apksim-plugins/host")

include(":simulator-apksim-plugin-inspect")

project(":simulator-apksim-plugin-inspect").projectDir = file("simulator/apksim-plugins/inspect")

include(":simulator-apksim-plugin-privacy")

project(":simulator-apksim-plugin-privacy").projectDir = file("simulator/apksim-plugins/privacy")

include(":simulator-apksim-plugin-wear-renderers")

project(":simulator-apksim-plugin-wear-renderers").projectDir =
  file("simulator/apksim-plugins/wear-renderers")

include(":simulator-apksim-plugin-wff-runtime")

project(":simulator-apksim-plugin-wff-runtime").projectDir =
  file("simulator/apksim-plugins/wff-runtime")

include(":simulator-apksim-plugin-watch-face-push")

project(":simulator-apksim-plugin-watch-face-push").projectDir =
  file("simulator/apksim-plugins/watch-face-push")

include(":simulator-apksim-plugin-play-services")

project(":simulator-apksim-plugin-play-services").projectDir =
  file("simulator/apksim-plugins/play-services")

include(":simulator-mobile")

project(":simulator-mobile").projectDir = file("simulator/mobile")

include(":simulator-car")

project(":simulator-car").projectDir = file("simulator/car")

include(":simulator-wear")

project(":simulator-wear").projectDir = file("simulator/wear")

include(":simulator-wear-complications")

project(":simulator-wear-complications").projectDir = file("simulator/wear-complications")

include(":simulator-wear-surfaces")

project(":simulator-wear-surfaces").projectDir = file("simulator/wear-surfaces")

include(":simulator-gms-ads")

project(":simulator-gms-ads").projectDir = file("simulator/gms-ads")

include(":simulator-gms-auth")

project(":simulator-gms-auth").projectDir = file("simulator/gms-auth")

include(":simulator-gms-cast")

project(":simulator-gms-cast").projectDir = file("simulator/gms-cast")

include(":simulator-gms-home")

project(":simulator-gms-home").projectDir = file("simulator/gms-home")

include(":simulator-gms-location")

project(":simulator-gms-location").projectDir = file("simulator/gms-location")

include(":simulator-gms-maps")

project(":simulator-gms-maps").projectDir = file("simulator/gms-maps")

include(":simulator-gms-nearby")

project(":simulator-gms-nearby").projectDir = file("simulator/gms-nearby")

include(":simulator-gms-pay")

project(":simulator-gms-pay").projectDir = file("simulator/gms-pay")

include(":simulator-gms-scanner")

project(":simulator-gms-scanner").projectDir = file("simulator/gms-scanner")

include(":simulator-mlkit-genai")

project(":simulator-mlkit-genai").projectDir = file("simulator/mlkit-genai")

include(":simulator-gms-utilities")

project(":simulator-gms-utilities").projectDir = file("simulator/gms-utilities")

include(":simulator-glasses")

project(":simulator-glasses").projectDir = file("simulator/glasses")

include(":simulator-xr")

project(":simulator-xr").projectDir = file("simulator/xr")

include(":simulator-play-billing")

project(":simulator-play-billing").projectDir = file("simulator/play-billing")

include(":simulator-play-core")

project(":simulator-play-core").projectDir = file("simulator/play-core")

include(":simulator-splash-screen")

project(":simulator-splash-screen").projectDir = file("simulator/splash-screen")

include(":simulator-health-connect")

project(":simulator-health-connect").projectDir = file("simulator/health-connect")

include(":simulator-firebase")

project(":simulator-firebase").projectDir = file("simulator/firebase")

include(":simulator-firebase-emulator")

project(":simulator-firebase-emulator").projectDir = file("simulator/firebase-emulator")

include(":simulator-firebase-messaging")

project(":simulator-firebase-messaging").projectDir = file("simulator/firebase-messaging")

include(":simulator-firebase-telemetry")

project(":simulator-firebase-telemetry").projectDir = file("simulator/firebase-telemetry")

include(":simulator-launch")

project(":simulator-launch").projectDir = file("simulator/launch")

include(":simulator-world")

project(":simulator-world").projectDir = file("simulator/world")

include(":simulator-controls-player")

project(":simulator-controls-player").projectDir = file("simulator/controls-player")

include(":simulator-controls-previews")

project(":simulator-controls-previews").projectDir = file("simulator/controls-previews")

include(":simulator-displaylist-rc")

project(":simulator-displaylist-rc").projectDir = file("simulator/displaylist-rc")

include(":simulator-controls-rc")

project(":simulator-controls-rc").projectDir = file("simulator/controls-rc")

include(":simulator-sysui-rc")

project(":simulator-sysui-rc").projectDir = file("simulator/sysui-rc")

include(":simulator-scenario")

project(":simulator-scenario").projectDir = file("simulator/scenario")

include(":simulator-device-body")

project(":simulator-device-body").projectDir = file("simulator/device-body")

include(":simulator-device-filament")

project(":simulator-device-filament").projectDir = file("simulator/device-filament")

include(":simulator-service")

project(":simulator-service").projectDir = file("simulator/service")

// render-run: preview.coo.ee's code-running render lanes, in a guest with no network card. The
// guest half serves jailed execs over one socket; the host half (`render-run exec`) is the jailCommand.
include(":render-run")

project(":render-run").projectDir = file("simulator/render-run")

include(":simulator-host")

project(":simulator-host").projectDir = file("simulator/host")

include(":simulator-cli")

project(":simulator-cli").projectDir = file("simulator/cli")

include(":simulator-testing")

project(":simulator-testing").projectDir = file("simulator/testing")

include(":simulator-device")

project(":simulator-device").projectDir = file("simulator/device")

// An Android app for host-natives-rive.yml's verify-rive job, not part of the published simulator.
include(":samples:rive")

// A responsive, fold-aware app for the display and fold commands, not part of the published
// simulator.
include(":samples:adaptive")

// A list whose section header swaps after a background load, for the `capture` command, not part
// of the published simulator.
include(":samples:redraw")

// The desktop mode's test app (`--desktop`), not part of the published simulator.
include(":samples:desktop")

// A watch face for the desk clock (`open`, `--desk-clock`), not part of the published simulator.
include(":samples:watchface")

// An OkHttp 5 app for the network inspector (`http`), not part of the published simulator.
include(":samples:network")

// OkHttp 5 with Chucker, HttpLoggingInterceptor, LeakCanary and StrictMode (samples/debug-tools).
include(":samples:debug-tools")

// The mocked backend sample's live poll server (samples/mocked-backend).
include(":samples:mocked-backend:poll-server")

// A Car App Library app for the car form factor (`--form-factor car`), not part of the published
// simulator.
include(":samples:car")

// A Material 3 app with what simulator/apksim-plugins/inspect/check.sh looks for: slow calls, things
// left open, an activity it holds on to. Not part of the published simulator.
include(":samples:inspected")

// Jetpack Compose Glimmer's demo app, ported from AndroidX to the published artifacts: a phone app
// that projects the demos onto the AI glasses (sim.coo.ee's `glimmer-demos`), not part of the
// published simulator.
include(":samples:glimmer")

// A Google Maps app (a MapView with markers, a polyline and a circle) for the simulator's maps and
// `--map-tiles`, not part of the published simulator.
include(":samples:maps")

// A phone app and a watch app of one package, paired over the Wearable Data Layer: the fixtures for
// the paired and bundle tests (`AppSimulatorLauncherTest`), not part of the published simulator.
include(":samples:datalayer-phone")

project(":samples:datalayer-phone").projectDir = file("samples/datalayer/phone")

include(":samples:datalayer-watch")

project(":samples:datalayer-watch").projectDir = file("samples/datalayer/watch")

// Two phone apps that call each other across their simulators: content providers, services,
// activity results and shared storage. The fixtures for the interop test
// (`AppSimulatorLauncherTest`), not part of the published simulator.
include(":samples:interop-vault")

project(":samples:interop-vault").projectDir = file("samples/interop/vault")

include(":samples:interop-client")

project(":samples:interop-client").projectDir = file("samples/interop/client")

// One app of two processes (android:process=":remote"): the fixture for the multi-process test
// (`AppSimulatorLauncherTest`), not part of the published simulator.
include(":samples:multiprocess")

// The same, with the libraries that decide what runs in which process (androidx.startup,
// WorkManager, ProcessLifecycleOwner, multi-process DataStore). Not published.
include(":samples:multiprocess-libs")
// An androidTest suite over the simulator's accessibility surface (UiAutomation's node tree,
// UiAutomator, ATF), not part of the published simulator.
include(":samples:accessibility")

// An app that finds and calls App Functions of its own, which apksim's app-functions plugin is
// checked with, not part of the published simulator.
include(":samples:appfunctions")

// A Compose app listing USB devices, and an androidTest suite that plugs them in mid-test through
// `:simulator-device`'s SimulatorDevice rule, not part of the published simulator.
include(":samples:usb")

// An app with widgets, shortcuts and notifications, for the system UI screenshots.
include(":samples:sysui")
include(":samples:wearsysui")

// An app that installs watch faces with Watch Face Push, and the faces (Watch Face Format, no code).
include(":samples:facepush")
include(":samples:pushedface")

// Glance Wear widgets with known layout faults, shown as compatibility tiles and in the widgets list.
include(":samples:wearwidgets")

// A sample app with a 7-day trial, daily WorkManager sync and weekly alarm for `clock advance`.
include(":samples:clock")

// An app drawing with OpenGL ES 2 in a GLSurfaceView, which the simulator draws on the host's.
include(":samples:gl")

// A grid of buttons with a deliberate crash, a background-thread crash and an ANR behind them:
// the fixture for the simulator's tap latency and ANR watchdog (samples/fuzz-target).
include(":samples:fuzz-target")

// A native renderer shaped like Unity's player: ANativeWindow and EGL from its own thread, on the
// bionic route.
include(":samples:native-gl")

// Real apps standing in for those an emulator comes with, bundled into the release's `lib-apps/`
// (`:simulator-cli:stageSystemApps`) and installed on a phone in place of the code-less
// stand-ins of the same package (`docs/design/SIMULATOR_SYSTEM_APPS.md`).
include(":system-apps:clock")

include(":system-apps:settings")
