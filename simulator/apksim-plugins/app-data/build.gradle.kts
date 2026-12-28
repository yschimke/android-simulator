// What an app keeps and what its content providers answer, on apksim: `plugin app-data`. README.md.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

tasks.jar { archiveFileName = "app-data.jar" }

dependencies { compileOnly(project(":simulator-apksim-plugin-api")) }
