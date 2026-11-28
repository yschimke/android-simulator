// An androidx watch face for the simulator's desk clock (`android-simulator open <apk>`,
// `--desk-clock`): an analog face that ticks once a second, an outline in ambient, and one
// complication slot fed by the APK's own data source, whose tap action counts the taps. Small on
// purpose, so the desk clock's CPU in each mode is the simulator's and not the face's.
// `samples/watchface/README.md` has the launch command and the checks.
//
// Not published; the desk clock's manual and usability checks build it.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.watchface"
  compileSdk = 36

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.watchface"
    minSdk = 30
    targetSdk = 34
    versionCode = 1
    versionName = "1.0"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation(libs.wear.watchface)
  implementation(libs.wear.watchface.complications.data.source.ktx)
  implementation(libs.wear.watchface.complications.rendering)
}
