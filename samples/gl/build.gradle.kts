// An app drawing with OpenGL ES 2 in a GLSurfaceView: a yellow triangle on blue, the renderer's
// GL_RENDERER beside it. The simulator draws it on the host's OpenGL ES (Mesa) where it has one
// (`simulator_smoke.py --check gl`). `samples/gl/README.md` has the commands; it is not published.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
}

android {
  namespace = "ee.schimke.composeai.samples.gl"
  compileSdk = 36

  defaultConfig {
    applicationId = "ee.schimke.composeai.samples.gl"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}
