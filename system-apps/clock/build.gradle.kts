// The device's clock, `com.android.deskclock`: a real app standing in for the one an emulator
// comes with. It takes `AlarmClock`'s intents (set, show, dismiss and snooze alarms; set, show and
// dismiss timers), keeps what it was asked for, and rings by notification when an alarm or timer is
// due. The release bundles it into `lib-apps/` (`:simulator-cli:stageSystemApps`), and a phone has
// it installed in place of the code-less stand-in of the same package.
plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "ee.schimke.composeai.systemapps.clock"
  // Compose 1.12 (the stable BOM) publishes minCompileSdk 37 metadata.
  compileSdk = 37
  buildFeatures { compose = true }

  defaultConfig {
    applicationId = "com.android.deskclock"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  buildTypes {
    getByName("release") {
      // Shrunk, so the bundle the release carries is small; signed with the debug key, as a
      // simulator checks no signature but reports it.
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
      signingConfig = signingConfigs.getByName("debug")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  packaging { resources { excludes += "META-INF/*" } }
  // `check` lints the debug variant in full; the release build's own lint-vital pass would only
  // repeat it, for about half a minute, before every bundle.
  lint { checkReleaseBuilds = false }
  // No encrypted dependency report in the signing block: it is for Play, and it is encrypted afresh
  // each build, so the same sources would make a different APK, and a new bundle, every time.
  dependenciesInfo {
    includeInApk = false
    includeInBundle = false
  }
}

// No Compose mapping file: it only retraces R8-shrunk Compose stack traces, and it costs the
// release build a pass of its own over the classes.
composeCompiler { includeComposeMappingFile = false }

dependencies {
  implementation(platform(libs.compose.bom.stable))
  implementation(libs.compose.ui)
  implementation(libs.compose.foundation)
  implementation(libs.compose.material3)
  implementation(libs.activity.compose)
  // Its screens' `@Preview`s (`Previews.kt`), which compose-preview renders on each pull request
  // (`.github/workflows/compose-preview.yml`).
  implementation(libs.compose.ui.tooling.preview)
  debugImplementation(libs.compose.ui.tooling)
}

// The release APK, for `:simulator-cli:stageSystemApps` to bundle into the release's `lib-apps/`.
val systemApp =
  configurations.create("systemApp") {
    isCanBeConsumed = true
    isCanBeResolved = false
  }

androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
  artifacts.add(
    systemApp.name,
    variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.APK),
  )
}

dependencies { testImplementation(libs.junit) }
