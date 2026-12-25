// One app of two processes whose libraries decide what runs where (`samples/multiprocess-libs/
// README.md`): androidx.startup, WorkManager, ProcessLifecycleOwner and multi-process DataStore,
// beside an `android:multiprocess` provider, an activity in `:remote`, and a receiver and observer
// across the two. Its Run button logs, under the tag `Libs`, whether each matches a device. It is
// not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "com.example.libs"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.example.libs"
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
  implementation("androidx.startup:startup-runtime:1.2.0")
  implementation("androidx.work:work-runtime:2.12.0")
  implementation("androidx.lifecycle:lifecycle-process:2.11.1")
  implementation("androidx.datastore:datastore-core-android:1.3.0")
}
