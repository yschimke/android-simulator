// A Wear OS app with what a watch's system UI shows of an app: a tile (protolayout Material 3),
// two Glance Wear widgets (a large and a small container), notifications and an ongoing activity.
// `.github/sysui/wear_shots.py` drives it through every Wear system UI state for the screenshots
// that check the simulator's watch face, carousel, quick settings and notification stream. It is
// not
// published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "ee.schimke.composeai.samples.wearsysui"
  compileSdk = 37

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.wearsysui"
    minSdk = 30
    targetSdk = 35
    versionCode = 1
    versionName = "1.0"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation(libs.wear.tiles)
  implementation(libs.wear.protolayout.material3)
  implementation(libs.glance.wear)
  implementation(libs.concurrent.futures)
}
