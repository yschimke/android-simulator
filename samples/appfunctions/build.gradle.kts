// An app with App Functions and a screen that acts as its agent: it finds them, asks what they are
// and calls them, with the platform's own classes. apksim's app-functions plugin is checked with it
// (simulator/apksim-plugins/app-functions). Not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.appfunctions"
  // Searching for functions is API 37's.
  compileSdk = 37

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.appfunctions"
    minSdk = 37
    targetSdk = 37
    versionCode = 1
    versionName = "1.0"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}
