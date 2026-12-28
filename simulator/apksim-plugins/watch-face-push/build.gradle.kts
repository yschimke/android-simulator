// Wear OS 6's Watch Face Push for apksim: the slots an app installs watch faces into. README.md.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

tasks.jar { archiveFileName = "watch-face-push.jar" }

dependencies { compileOnly(project(":simulator-apksim-plugin-api")) }
