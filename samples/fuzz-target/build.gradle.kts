// A grid of buttons with deliberate, input-reachable failures behind them: an immediate crash, a
// background-thread crash, an ANR, and a crash behind a three-tap sequence. The target for the
// apksim fuzz farm experiment (docs/design/experiments/APKSIM_FUZZ_FARM.md). Views only, no
// dependencies, so it builds and starts fast. It is not published.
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
