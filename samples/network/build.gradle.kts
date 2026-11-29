// An app whose one screen fetches a URL with OkHttp 5 (okhttp-android, as the Home Assistant app
// uses it): the fixture for the network inspector (`http`, `--inspect-network`, Tools → Network
// Inspector). `samples/network/README.md` has the commands; it is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.network"
  // okhttp-android 5.5 publishes minCompileSdk 37 metadata.
  compileSdk = 37

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.network"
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

dependencies { implementation("com.squareup.okhttp3:okhttp-android:${libs.versions.okhttp.get()}") }
