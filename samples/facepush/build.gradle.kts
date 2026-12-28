// A Wear OS app that installs watch faces with androidx's Watch Face Push, for
// `simulator/apksim-plugins/watch-face-push/check.sh`. The faces are `samples/pushedface`. It is
// not
// published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.facepush"
  compileSdk = 37

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.facepush"
    minSdk = 33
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
  implementation(libs.wear.watchfacepush)
  implementation(libs.kotlinx.coroutines.android)
}
