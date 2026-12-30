// The simulator's own Firebase Auth emulator for an app on apksim. README.md.
import javax.inject.Inject

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

/** The emulator itself, which the simulator's other engine has too. */
val emulator =
  configurations.create("emulator") {
    isCanBeResolved = true
    isCanBeConsumed = false
    isTransitive = false
  }

interface Archives {
  @get:Inject val operations: ArchiveOperations
}

tasks.jar {
  val archives = objects.newInstance<Archives>().operations
  archiveFileName = "firebase-auth.jar"
  from(emulator.elements.map { jars -> jars.map { archives.zipTree(it) } }) {
    include("ee/schimke/composeai/simulator/firebase/*.class")
  }
}

dependencies {
  compileOnly(project(":simulator-apksim-plugin-api"))
  compileOnly(project(":simulator-firebase-emulator")) { isTransitive = false }
  "emulator"(project(":simulator-firebase-emulator"))
}
