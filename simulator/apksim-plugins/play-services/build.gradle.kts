// Google Play services and the Play Store for apksim: answers Google's own clients in the app.
// README.md.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

// The few framework classes used here that the SDK leaves out, to compile against: apksim has the
// framework's own.
val hidden = sourceSets.create("hidden")

tasks.jar { archiveFileName = "play-services.jar" }

dependencies {
  compileOnly(project(":simulator-apksim-plugin-api"))
  add(hidden.compileOnlyConfigurationName, project(":simulator-apksim-plugin-api"))
  compileOnly(hidden.output)
}
