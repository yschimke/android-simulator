pluginManagement {
  repositories {
    gradlePluginPortal()
    mavenCentral()
  }
}

dependencyResolutionManagement {
  repositories {
    // Published to the Gradle Plugin Portal only: asking Maven Central first costs a 404, or a 429
    // that fails the build when it rate-limits CI runners.
    exclusiveContent {
      forRepository { gradlePluginPortal() }
      filter { includeGroup("com.ncorti.ktfmt.gradle") }
    }
    google {
      mavenContent {
        includeGroupAndSubgroups("androidx")
        includeGroupAndSubgroups("com.android")
        includeGroupAndSubgroups("com.google")
      }
    }
    mavenCentral()
    gradlePluginPortal()
  }
  versionCatalogs {
    create("libs") { from(files("../gradle/libs.versions.toml")) }
  }
}

rootProject.name = "build-logic"
