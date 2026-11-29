// One app of two processes (`samples/multiprocess/README.md`): a service and a provider declared in
// `android:process=":remote"`, and an activity in the main process that checks what a device
// guarantees across them. `AppSimulatorLauncherTest` runs it; it is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "com.example.multi"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.example.multi"
    minSdk = 33
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  // A key of its own, not the debug key the interop client and vault share: an app of another
  // signer, which their signature permission is refused to (the interop e2e run checks it).
  signingConfigs {
    create("otherSigner") {
      storeFile = file("other-signer.keystore")
      storePassword = "android"
      keyAlias = "other"
      keyPassword = "android"
    }
  }
  buildTypes { getByName("debug") { signingConfig = signingConfigs.getByName("otherSigner") } }
  buildFeatures { aidl = true }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}
