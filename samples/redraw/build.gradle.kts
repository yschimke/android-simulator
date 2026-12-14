// A Compose list whose section header draws a placeholder, then swaps to a "designed" header once
// a background load (real I/O, about a second) finishes, so the list below it jumps. The load races
// `withTimeoutOrNull(1_000)` on the main dispatcher, which shows whether the main looper's clock
// keeps to real time, and runs inside an `android.os.Trace` section. `samples/redraw/README.md` has
// the commands. It is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "ee.schimke.composeai.samples.redraw"
  // Compose 1.12 (the stable BOM) publishes minCompileSdk 37 metadata.
  compileSdk = 37
  buildFeatures { compose = true }

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.redraw"
    minSdk = 28
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation(platform(libs.compose.bom.stable))
  implementation(libs.compose.ui)
  implementation(libs.compose.ui.tooling.preview)
  debugImplementation(libs.compose.ui.tooling)
  implementation(libs.compose.foundation)
  implementation(libs.compose.material3)
  implementation(libs.activity.compose)
}
