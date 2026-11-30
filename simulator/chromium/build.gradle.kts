// The host Chromium both browser modes drive: finding one, launching it, its DevTools protocol
// client (`Chromium`, `Cdp`), and the guard that keeps a page's navigation to an app's scheme out
// of Chromium's own external-protocol handling (`ExternalNavigations`).
//
// Plain Java on the JDK alone, as `:simulator-core` is: the simulator JVM loads it in Robolectric's
// sandbox (through `:simulator-core`, in `lib-simulator/`), where no Kotlin stdlib may collide with
// the app's own, and `:simulator-cli` runs it for `--browser host`.
//
// `org.json` is compile-only. In the sandbox it is android-all's, as for the rest of
// `:simulator-core`; a second copy on that class path would shadow it. `:simulator-cli` supplies
// `org.json:json` itself.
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

// A real Chromium's failed start says why only in its message (the log's end): CI's default short
// format prints just the exception's type.
tasks.withType<Test>().configureEach {
  testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
