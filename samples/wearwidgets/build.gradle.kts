// Glance Wear widgets with known layout faults (a clipped last label, content across the curved
// edge, text missing from the first draw) beside a correct one, and one that draws the frame its
// host reported. `.github/sysui/wear_widget_checks.py` runs them as compatibility tiles and in the
// scrolling widgets list. Not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "ee.schimke.composeai.samples.wearwidgets"
  compileSdk = 37

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.wearwidgets"
    minSdk = 30
    targetSdk = 37
    versionCode = 1
    versionName = "1.0"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies { implementation(libs.glance.wear) }
