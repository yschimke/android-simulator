// A screen as video for a live viewer: each picture in, one H.264 access unit out, through the
// host's `ffmpeg`.
//
// Plain Java on the JDK alone, as `:simulator-findings` is and for its reasons: the simulator JVM
// loads it in Robolectric's sandbox (through `:simulator-host`), and `:simulator-cli` encodes the
// screen of an app that runs on another backend with it.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

dependencies { testImplementation(libs.junit) }
