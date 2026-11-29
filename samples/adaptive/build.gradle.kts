// A responsive, fold-aware app for the simulator's display and fold commands (`device`, `resize`,
// `rotate`, `posture`): a NavigationSuiteScaffold (bottom bar, rail or drawer by window size), a
// list-detail pane scaffold (one pane or two), an adaptive photo grid, and a tabletop layout that
// moves the controls below a half-opened fold. Each layout logs one `AdaptiveSample: STATE ...`
// line; `samples/adaptive/README.md` has the commands. It is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "ee.schimke.composeai.samples.adaptive"
  // Compose 1.12 (the stable BOM) publishes minCompileSdk 37 metadata.
  compileSdk = 37
  buildFeatures { compose = true }

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.adaptive"
    // AppComponentFactory is API 28.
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
  implementation(libs.compose.foundation)
  implementation(libs.compose.material3)
  implementation(libs.compose.material3.adaptive)
  implementation(libs.compose.material3.adaptive.layout)
  implementation(libs.compose.material3.adaptive.navigation)
  implementation(libs.compose.material3.adaptive.navigation.suite)
  implementation(libs.androidx.window)
  implementation(libs.activity.compose)
}
