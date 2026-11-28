// The server half of the interop pair (`samples/interop/README.md`): a content provider, an AIDL
// service, a Messenger service, a started service and an activity that returns a result, all for
// `com.example.client` to call from its own simulator. `AppSimulatorLauncherTest` runs the pair;
// it is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "com.example.vault"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.example.vault"
    minSdk = 33
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  buildFeatures { aidl = true }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies { implementation(libs.androidx.activity) }
