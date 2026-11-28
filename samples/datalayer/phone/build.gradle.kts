// The phone half of the Data Layer pair (`samples/datalayer/README.md`): its button sends "hi <n>"
// to every connected node and shows "Phone: <n> sent to <nodes>". The paired and bundle tests
// (`AppSimulatorLauncherTest`) run it; it is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.datalayer.phone"
  compileSdk = 36

  defaultConfig {
    // One package on both devices: the Wearable Data Layer delivers only between the same package.
    applicationId = "com.example.pair"
    minSdk = 33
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
  implementation(libs.play.services.wearable)
  // What a real app carries through AppCompat or Compose. play-services-base names
  // ActivityResultLauncher (activity 1.2+) in GoogleApiAvailability's methods; on its own it brings
  // activity 1.0 through fragment 1.1, and the JVM resolves those signatures where ART does not.
  implementation(libs.androidx.activity)
}
