// A car's host for Car App Library apps on apksim: the `car` command. README.md.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

tasks.jar { archiveFileName = "car.jar" }

dependencies { compileOnly(project(":simulator-apksim-plugin-api")) }
