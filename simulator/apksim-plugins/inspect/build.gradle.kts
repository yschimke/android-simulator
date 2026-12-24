// What looks into a running app on apksim: `strictmode`, `leaks` and `ui theme`. README.md.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

tasks.jar { archiveFileName = "inspect.jar" }

dependencies { compileOnly(project(":simulator-apksim-plugin-api")) }
