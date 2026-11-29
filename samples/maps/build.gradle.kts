// A Google Maps app for the simulator's maps (`android-simulator maps.apk`): one activity with a
// `MapView` showing conference venues in London as markers, a walking route as a polyline and a
// circle around the main venue, and buttons that move the camera (zoom, rotate, fit). The simulator
// draws the map itself, over a grid or, with `--map-tiles osm`, OpenStreetMap's tiles.
// `samples/maps/README.md` has the launch command and what it checks.
//
// Not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.maps"
  compileSdk = 36

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.maps"
    minSdk = 30
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies { implementation(libs.play.services.maps) }
