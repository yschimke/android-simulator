// An app whose androidTest suite exercises the simulator's accessibility surface: the
// AccessibilityNodeInfo tree UiAutomation hands out, UiAutomator's searches and actions over it,
// and Google's Accessibility Test Framework (ATF) through Espresso's AccessibilityChecks, Compose's
// enableAccessibilityChecks and ATF run directly on UiAutomation's node tree. Each screen has a
// well-formed variant and one with known faults ATF must report. `samples/accessibility/README.md`
// has the commands; it is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "ee.schimke.composeai.samples.accessibility"
  // Compose 1.12 (the stable BOM) publishes minCompileSdk 37 metadata.
  compileSdk = 37
  buildFeatures { compose = true }

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.accessibility"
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
  implementation("androidx.compose.material3:material3")
  implementation(libs.activity.compose)

  androidTestImplementation(platform(libs.compose.bom.stable))
  androidTestImplementation(libs.junit)
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.rules)
  androidTestImplementation(libs.androidx.test.espresso.core)
  androidTestImplementation("androidx.test.espresso:espresso-accessibility:3.7.0")
  androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
  androidTestImplementation("androidx.compose.ui:ui-test-junit4")
  androidTestImplementation("androidx.compose.ui:ui-test-junit4-accessibility")
  androidTestImplementation(
    "com.google.android.apps.common.testing.accessibility.framework:accessibility-test-framework:4.1.1",
  )
  // ATF exposes Guava types (ImmutableSet) in its API.
  androidTestImplementation("com.google.guava:guava:33.5.0-android")
  debugImplementation("androidx.compose.ui:ui-test-manifest")
}
