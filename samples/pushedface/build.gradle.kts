// A face in the Watch Face Format, which has no code, as `samples/facepush` installs it: a first
// and a second version, and one whose package is not that app's to push. It is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.pushedface"
  compileSdk = 37
  enableKotlin = false

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.facepush.watchfacepush.dot"
    minSdk = 33
    targetSdk = 36
    versionName = "1.0"
  }
  flavorDimensions += "face"
  productFlavors {
    create("first") {
      versionCode = 1
      manifestPlaceholders["color"] = "green"
    }
    create("second") {
      versionCode = 2
      manifestPlaceholders["color"] = "blue"
    }
    create("stranger") {
      applicationId = "ee.schimke.composeai.samples.elsewhere.watchfacepush.dot"
      versionCode = 1
      manifestPlaceholders["color"] = "red"
    }
  }
  // Leaves out the classes that a debug build makes of its own: a watch refuses a face with code.
  buildTypes { debug { isMinifyEnabled = true } }
}
