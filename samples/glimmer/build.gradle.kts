// Jetpack Compose Glimmer's own demo app (AndroidX `xr/glimmer/integration-tests/demos`, with the
// `xr/glimmer/glimmer/samples` it shows), built against the published Glimmer artifacts instead of
// AndroidX's project dependencies. Its phone activity starts the same demos on the AI glasses'
// projected display as soon as a pair connects, which a phone launch of the simulator does. It is
// one of sim.coo.ee's Glimmer apps; `samples/glimmer/README.md` has the source revision and the
// commands. It is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  // Upstream's package, so the sources stay a plain copy of AndroidX's.
  namespace = "androidx.xr.glimmer.demos"
  compileSdk { version = release(37) { minorApiLevel = 2 } }
  buildFeatures { compose = true }

  defaultConfig {
    applicationId = "androidx.xr.glimmer.demos"
    minSdk = 35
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
  implementation("androidx.xr.glimmer:glimmer:1.0.0-alpha23")
  implementation("androidx.xr.glimmer:glimmer-google-fonts:1.0.0-alpha23")
  implementation("androidx.xr.projected:projected:1.0.0-alpha15")
  implementation("androidx.navigation3:navigation3-runtime:1.2.2")
  implementation("androidx.navigation3:navigation3-ui:1.2.2")
  implementation(platform(libs.compose.bom.stable))
  implementation(libs.compose.ui)
  implementation(libs.compose.foundation)
  implementation("androidx.compose.ui:ui-tooling")
  implementation(libs.activity.compose)
  implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
}
