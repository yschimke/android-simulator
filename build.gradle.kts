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

tasks.named("check") {
  group = "verification"
  // Each subproject's own check, where it has one: `:samples` only groups `:samples:rive`.
  subprojects.forEach { sub -> dependsOn(sub.tasks.matching { it.name == "check" }) }
}

subprojects {
  plugins.withId("com.ncorti.ktfmt.gradle") {
    ktfmtCheckAll.configure { dependsOn(tasks.named("ktfmtCheck")) }
    ktfmtFormatAll.configure { dependsOn(tasks.named("ktfmtFormat")) }
  }
}
