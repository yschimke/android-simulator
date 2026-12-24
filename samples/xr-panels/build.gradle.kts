// An app for a headset, which apksim's XR plugin is checked with (simulator/apksim-plugins/xr):
// panels placed with Jetpack SceneCore, the room's planes and anchors from ARCore for Jetpack XR,
// and a second screen written with Jetpack Compose for XR. The `minified` build is R8's: the plugin
// answers the libraries' natives by class name, so an app whose classes are renamed has to work
// too.
//
// Not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "ee.schimke.composeai.samples.xrpanels"
  compileSdk = 37
  buildFeatures { compose = true }

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.xrpanels"
    minSdk = 34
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
  // Jetpack XR's alphas mark what an app has to call (Session.create, requestFullSpaceMode) as
  // theirs.
  lint { disable += "RestrictedApi" }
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
  implementation(libs.xr.scenecore)
  implementation(libs.xr.arcore)
  implementation(libs.xr.compose)
  // The headset's own system library: R8 has to know it, or it renames what the library implements
  // of it.
  compileOnly(libs.xr.extensions)
}
