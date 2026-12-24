// An app with a screen on AI glasses, which apksim's glasses plugin is checked with
// (simulator/apksim-plugins/glasses): its phone activity starts one on the glasses' display with
// Jetpack Projected, written with Jetpack Compose Glimmer. The `minified` build is R8's: the plugin
// answers the app's half of the glasses' services by its interfaces' names, not its classes'.
//
// Not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "ee.schimke.composeai.samples.aiglasses"
  compileSdk = 37
  buildFeatures { compose = true }

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.aiglasses"
    minSdk = 35
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  buildTypes {
    create("minified") {
      isMinifyEnabled = true
      signingConfig = signingConfigs.getByName("debug")
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation(platform(libs.compose.bom.stable))
  implementation(libs.activity.compose)
  implementation(libs.compose.material3)
  implementation(libs.compose.ui.tooling.preview)
  debugImplementation(libs.compose.ui.tooling)
  // Newer versions of these two are samples/glimmer's; the plugin speaks this one's services.
  implementation("androidx.xr.projected:projected:1.0.0-alpha16")
  implementation("androidx.xr.glimmer:glimmer:1.0.0-alpha22")
}
