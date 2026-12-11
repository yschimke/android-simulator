// An OkHttp 5 app wired with the debug tools apps ship in their debug builds: Chucker's HTTP
// inspector (interceptor, notification and its own UI), OkHttp's HttpLoggingInterceptor,
// LeakCanary and StrictMode. The fixture for checking those tools run in the simulator next to its
// own network inspector. `samples/debug-tools/README.md` has the commands; it is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.debugtools"
  // okhttp-android 5.5 publishes minCompileSdk 37 metadata.
  compileSdk = 37

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.debugtools"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  packaging { resources { excludes += "META-INF/*" } }
}

dependencies {
  implementation("com.squareup.okhttp3:okhttp-android:${libs.versions.okhttp.get()}")
  implementation("com.squareup.okhttp3:logging-interceptor:${libs.versions.okhttp.get()}")
  implementation("com.github.chuckerteam.chucker:library:4.4.0")
  debugImplementation("com.squareup.leakcanary:leakcanary-android:2.14")
}
