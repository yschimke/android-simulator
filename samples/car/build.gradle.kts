// A Car App Library app for the simulator's car form factor (`android-simulator launch
// car.apk`): an Android Auto app with no activity, whose `CarAppService` the simulator's car host
// binds and whose templates it draws. A list of rooms with a toggle, a pane per room, and a grid of
// scenes in the action strip: the templates and delegates the host covers. `samples/car/README.md`
// has the launch command and what it checks.
//
// Not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.car"
  compileSdk = 36

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.car"
    minSdk = 30
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies { implementation(libs.car.app) }
