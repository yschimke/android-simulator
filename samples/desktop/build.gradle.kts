// A phone app for the simulator's desktop mode (`android-simulator --desktop <apk>`). Each row
// exercises one thing the desktop shell brokers between the app and the host: links out, share,
// the document pickers, the clipboard, window resizing, mouse-wheel scrolling and app data that
// survives a relaunch. `samples/desktop/README.md` has the launch command and the checks.
//
// Not published; the simulator's desktop tests and manual checks build it.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "ee.schimke.composeai.samples.desktop"
  // Compose 1.12 (the stable BOM) publishes minCompileSdk 37 metadata.
  compileSdk = 37
  buildFeatures { compose = true }

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.desktop"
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

dependencies {
  implementation(platform(libs.compose.bom.stable))
  implementation(libs.compose.ui)
  implementation(libs.compose.foundation)
  implementation(libs.activity.compose)
}
