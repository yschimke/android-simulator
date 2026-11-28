plugins {
  base
  alias(libs.plugins.kotlin.jvm) apply false
  alias(libs.plugins.kotlin.serialization) apply false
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

val rootCheck = tasks.named("check") { group = "verification" }

subprojects {
  // Only projects with a `check`: a container like `:samples` has none.
  plugins.withId("lifecycle-base") { rootCheck.configure { dependsOn(tasks.named("check")) } }
  plugins.withId("com.ncorti.ktfmt.gradle") {
    ktfmtCheckAll.configure { dependsOn(tasks.named("ktfmtCheck")) }
    ktfmtFormatAll.configure { dependsOn(tasks.named("ktfmtFormat")) }
  }
}
