// A grid of buttons with deliberate failures a tap can reach: an immediate crash, a
// background-thread crash, an ANR, and a crash behind a three-tap sequence. The fixture for the
// simulator's ANR report (`Simulator smoke (anr)`). Views only, no dependencies, so it builds and
// starts fast. It is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.fuzztarget"
  compileSdk = 37

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.fuzztarget"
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
