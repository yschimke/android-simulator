// What a run noticed: the runtime findings' rules and what they make of a screen (`Findings`,
// `FindingScan`), the error report (`ErrorReport`), and what the privacy audit looks for and whose it
// is (`PrivacyCanaries`, `SdkAttribution`).
//
// Plain Java on the JDK alone, as `:simulator-chromium` is and for its reasons: the simulator JVM
// loads it in Robolectric's sandbox (through `:simulator-core`), and `:simulator-cli` judges an app
// that runs on another backend with it. `org.json` is compile-only: android-all's in the sandbox,
// `:simulator-cli`'s own in the CLI.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

dependencies {
  compileOnly(libs.json.org)

  testImplementation(libs.junit)
  testImplementation(libs.json.org)
}
