// A Compose app that lists the USB devices plugged into the phone (UsbManager.getDeviceList(),
// refreshed on USB_DEVICE_ATTACHED and USB_DEVICE_DETACHED), and an androidTest suite that plugs
// them in mid-test through `:simulator-device`'s SimulatorDevice rule, then asserts on the screen.
// `samples/usb/README.md` has the commands; it is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "ee.schimke.composeai.samples.usb"
  // Compose 1.12 (the stable BOM) publishes minCompileSdk 37 metadata.
  compileSdk = 37
  buildFeatures { compose = true }

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.usb"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  packaging { resources { excludes += "META-INF/*" } }
}

dependencies {
  implementation(platform(libs.compose.bom.stable))
  implementation(libs.compose.ui)
  implementation(libs.compose.foundation)
  implementation(libs.compose.material3)
  implementation(libs.activity.compose)

  androidTestImplementation(project(":simulator-device"))
  androidTestImplementation(platform(libs.compose.bom.stable))
  androidTestImplementation(libs.junit)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation("androidx.compose.ui:ui-test-junit4")
  debugImplementation("androidx.compose.ui:ui-test-manifest")
}
