// An Android XR headset for apksim: Jetpack XR's system library, its room and the `xr` command.
// README.md.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

tasks.jar { archiveFileName = "xr.jar" }

dependencies { compileOnly(project(":simulator-apksim-plugin-api")) }
