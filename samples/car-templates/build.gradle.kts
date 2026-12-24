// A Car App Library app that apksim's car plugin is checked with (simulator/apksim-plugins/car): a
// `CarAppService` with a screen for each kind of template the plugin draws, and a map of its own.
// No
// launcher activity, as an app for the car alone may have none. The `minified` build is R8's: the
// host reads what the library sends, so an app whose classes are renamed works too.
//
// Not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.cartemplates"
  compileSdk = 36

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.cartemplates"
    minSdk = 30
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

dependencies { implementation(libs.car.app) }
