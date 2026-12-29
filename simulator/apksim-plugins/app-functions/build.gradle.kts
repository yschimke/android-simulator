// The App Functions an app declares, for an agent in it to find and call on apksim: README.md.
import javax.inject.Inject

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

// The framework classes used here that the SDK leaves out, or has from API 37 only, to compile
// against: apksim has the framework's own.
val hidden = sourceSets.create("hidden")

/** The simulator's reader of the functions' metadata. */
val simulatorClasses =
  configurations.create("simulatorClasses") {
    isCanBeResolved = true
    isCanBeConsumed = false
    isTransitive = false
  }

interface Archives {
  @get:Inject val operations: ArchiveOperations
}

tasks.jar {
  val archives = objects.newInstance<Archives>().operations
  archiveFileName = "app-functions.jar"
  from(simulatorClasses.elements.map { jars -> jars.map { archives.zipTree(it) } }) {
    for (name in listOf("AppFunctions", "AppFunctionMetadata")) {
      include("ee/schimke/composeai/simulator/$name.class")
      include("ee/schimke/composeai/simulator/$name\$*.class")
    }
    include("ee/schimke/composeai/simulator/Protocol\$Json.class")
  }
}

dependencies {
  // Before the SDK, whose classes of the same names have less.
  compileOnly(hidden.output)
  compileOnly(project(":simulator-apksim-plugin-api"))
  add(hidden.compileOnlyConfigurationName, project(":simulator-apksim-plugin-api"))
  compileOnly(project(":simulator-core")) { isTransitive = false }
  "simulatorClasses"(project(":simulator-core"))
}
