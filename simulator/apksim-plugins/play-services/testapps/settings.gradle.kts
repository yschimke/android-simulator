// Small apps on Google's own unmodified clients, one for each part of Play services the plugin
// answers, with the tests that check it. A build of its own: only ../check.sh and CI build them.
pluginManagement {
  repositories {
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
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google {
      mavenContent {
        includeGroupAndSubgroups("androidx")
        includeGroupAndSubgroups("com.android")
        includeGroupAndSubgroups("com.google")
      }
    }
    mavenCentral()
  }
}

rootProject.name = "play-services-testapps"

include(
  ":ads",
  ":cast",
  ":firebaseauth",
  ":genai",
  ":home",
  ":location",
  ":maps",
  ":messaging",
  ":nearby",
  ":signin",
  ":store",
  ":utilities",
  ":wallet",
)
