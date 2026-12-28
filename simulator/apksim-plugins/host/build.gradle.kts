// What an app on apksim asks of the computer it runs on: links, shares, pickers and the clipboard,
// for the desktop window. README.md.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

tasks.jar { archiveFileName = "host.jar" }

dependencies { compileOnly(project(":simulator-apksim-plugin-api")) }
