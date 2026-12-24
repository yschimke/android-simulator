// AI glasses for apksim: Glasses Core's services, the glasses' display and touchpad, and the
// `glasses` command. README.md.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

tasks.jar { archiveFileName = "glasses.jar" }

dependencies { compileOnly(project(":simulator-apksim-plugin-api")) }
