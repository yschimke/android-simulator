import com.android.build.api.dsl.ApplicationExtension

plugins { id("com.android.application") version "9.5.2" apply false }

// What the apps have in common. An app's own file holds its clients, whose versions are properties:
// `-PmapsClient=18.0.0` builds it on another release.
subprojects {
  apply(plugin = "com.android.application")

  configure<ApplicationExtension> {
    val id = "ee.schimke.composeai.samples.play.${project.name}"
    namespace = id
    compileSdk = 37
    defaultConfig {
      applicationId = id
      minSdk = 26
      targetSdk = 36
      versionCode = 1
      versionName = "1.0"
      testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
      sourceCompatibility = JavaVersion.VERSION_17
      targetCompatibility = JavaVersion.VERSION_17
    }
  }

  dependencies {
    "androidTestImplementation"("junit:junit:4.13.2")
    "androidTestImplementation"("androidx.test:runner:1.7.0")
    "androidTestImplementation"("androidx.test.ext:junit:1.3.0")
  }
}
