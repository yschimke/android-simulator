// The client half of the interop pair (`samples/interop/README.md`): calls the vault's provider,
// services and activities from its own simulator, and uses MediaStore and the storage access
// framework. `AppSimulatorLauncherTest` runs the pair; it is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "com.example.client"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.example.client"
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
