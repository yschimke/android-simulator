plugins {
  base
  alias(libs.plugins.kotlin.jvm) apply false
  alias(libs.plugins.kotlin.serialization) apply false
  alias(libs.plugins.testballoon) apply false
  alias(libs.plugins.ktfmt) apply false
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.compose.compiler) apply false
}

val releaseVersion: String =
  providers.environmentVariable("SIMULATOR_VERSION").orNull?.takeIf { it.isNotBlank() }
    ?: run {
      val manifest = rootDir.resolve(".release-please-manifest.json").readText()
      val base = Regex(""""\."\s*:\s*"([^"]+)"""").find(manifest)?.groupValues?.get(1) ?: "0.1.0"
      "$base-SNAPSHOT"
    }

allprojects {
  group = "ee.schimke.composeai"
  version = releaseVersion
}

val ktfmtCheckAll = tasks.register("ktfmtCheckAll") { group = "verification" }
val ktfmtFormatAll = tasks.register("ktfmtFormat") { group = "formatting" }

tasks.named("check") {
  group = "verification"
  subprojects
    .filter { it.buildFile.exists() && !it.path.startsWith(":samples:") }
    .forEach { sub -> dependsOn("${sub.path}:check") }
}

// `./gradlew check` (every project's `check`, the samples' too) in two halves, for CI's jobs to run
// side by side (ci.yml): the simulator's own modules, and the apps (the samples and system apps).
fun isApp(path: String) = path.startsWith(":samples:") || path.startsWith(":system-apps:")

tasks.register("checkSimulator") {
  group = "verification"
  description = "Runs check in every project but the samples and system apps."
  subprojects
    .filter { it.buildFile.exists() && !isApp(it.path) }
    .forEach { sub -> dependsOn("${sub.path}:check") }
}

tasks.register("checkApps") {
  group = "verification"
  description = "Runs check in the samples and system apps."
  subprojects
    .filter { it.buildFile.exists() && isApp(it.path) }
    .forEach { sub -> dependsOn("${sub.path}:check") }
}

subprojects {
  plugins.withId("com.ncorti.ktfmt.gradle") {
    ktfmtCheckAll.configure { dependsOn(tasks.named("ktfmtCheck")) }
    ktfmtFormatAll.configure { dependsOn(tasks.named("ktfmtFormat")) }
  }

  // On CI, route Robolectric's own android-all downloads in test JVMs through Google's Maven
  // Central mirror so they don't hit repo.maven.apache.org HTTP 429s. Any module/test that
  // explicitly configures robolectric.dependency.repo.url (e.g. host-natives/verify) keeps it.
  if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
    // test-only: begin
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
      if (!systemProperties.containsKey("robolectric.dependency.repo.url")) {
        systemProperty(
          "robolectric.dependency.repo.url",
          "https://maven-central.storage-download.googleapis.com/maven2",
        )
      }
    }
    // test-only: end
  }
}
