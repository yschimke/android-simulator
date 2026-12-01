// Public SPI for extending the Android simulator with custom shadows, startup hooks,
// system-UI/intent interceptors, and control-channel commands.
//
// Plain Java against android.jar (compileOnly) — zero runtime dependencies and no Kotlin stdlib
// so plugin implementations never collide with the simulated APK's own classes or Kotlin version.
import java.util.Properties

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  id("composeai.maven-publishing")
  `java-library`
}

val androidJar: Provider<File> =
  providers
    .environmentVariable("ANDROID_HOME")
    .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
    .orElse(
      providers
        .fileContents(isolated.rootProject.projectDirectory.file("local.properties"))
        .asText
        .map { text ->
          Properties().apply { load(text.reader()) }.getProperty("sdk.dir").orEmpty().trim()
        },
    )
    .map { sdk ->
      val platforms = File(sdk, "platforms")
      platforms
        .listFiles { f -> f.isDirectory && f.name.startsWith("android-") }
        .orEmpty()
        .map { File(it, "android.jar") }
        .filter { it.isFile }
        .maxByOrNull {
          it.parentFile.name.removePrefix("android-").substringBefore('.').toIntOrNull() ?: 0
        }
        ?: error(
          "`:simulator-plugin-api` compiles against an Android SDK platform's android.jar, and " +
            "none was found under $platforms. Install a platform (sdkmanager \"platforms;android-36\").",
        )
    }

dependencies {
  compileOnly(files(androidJar))

  testCompileOnly(files(androidJar))
  testImplementation(libs.junit)
  testImplementation(libs.json.org)
}

tasks.named<Test>("test") { classpath = classpath.plus(files(androidJar)) }

tasks.withType<Javadoc>().configureEach {
  (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:-missing", "-quiet")
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "simulator-plugin-api",
    displayName = "Android Simulator — Plugin API",
    description =
      "Public ServiceLoader plugin SPI for extending the Robolectric Android simulator with " +
        "custom shadows, lifecycle hooks, intent interceptors, persistent stores, and control-channel commands.",
  )
  inceptionYear.set("2026")
}
