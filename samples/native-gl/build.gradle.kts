// A native renderer shaped like a game engine's (Unity's player): a small loader library opens the
// engine from nativeLibraryDir, the engine registers its JNI methods in JNI_OnLoad, makes an
// ANativeWindow of its SurfaceView's Surface and draws OpenGL ES 3 through EGL on its own thread,
// and links OpenSL ES for sound. The simulator runs its x86_64 libraries on the bionic route
// (docs/design/SIMULATOR_BIONIC.md) and draws its frames on the host's OpenGL ES
// (`simulator_smoke.py --check native-gl`). `samples/native-gl/README.md` has the commands; it is
// not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.nativegl"
  compileSdk = 36
  // Pinned so CI installs it before Gradle runs (.github/scripts/android-sdk-install.sh --ndk) and
  // retries a bad download; left to the plugin, it downloads while configuring this project.
  ndkVersion = "28.2.13676358"

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.nativegl"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
    // x86_64 for the simulator's bionic route, arm64 for a device.
    ndk { abiFilters += listOf("x86_64", "arm64-v8a") }
    externalNativeBuild { cmake { arguments += "-DANDROID_STL=none" } }
  }
  externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
  // Extracted at install, with the manifest's extractNativeLibs: the loader opens the engine by its
  // path in nativeLibraryDir, where a device has no file for a library left in the APK.
  packaging { jniLibs { useLegacyPackaging = true } }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}
