// An app with what a phone's system UI shows of an app: home-screen widgets (a small one, a list,
// a resizable one with a preview), static and dynamic shortcuts, and notifications of each style.
// `.github/scripts/sysui_shots.py` drives it through every system UI state for the screenshots that
// check the simulator's home screen, shade, quick settings and lock screen. It is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.sysui"
  compileSdk = 36

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.sysui"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}
