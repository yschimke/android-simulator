// Google Play services and the Play Store for apksim: answers Google's own clients in the app.
// README.md.
import javax.inject.Inject

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

// The few framework classes used here that the SDK leaves out, to compile against: apksim has the
// framework's own.
val hidden = sourceSets.create("hidden")

/** The simulator's on-device model and what it uses, which ML Kit's clients ask here too. */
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
  archiveFileName = "play-services.jar"
  from(simulatorClasses.elements.map { jars -> jars.map { archives.zipTree(it) } }) {
    for (name in
      listOf(
        "EngineBaseline",
        "LaunchState",
        "genai/AsyncQueue",
        "genai/ChatEndpoint",
        "genai/ChatRequests",
        "genai/ModelFailure",
        "genai/ModelReply",
        "genai/ModelStatus",
        "genai/OnDeviceModel",
        "genai/ReplyRule",
      )) {
      include("ee/schimke/composeai/simulator/$name.class")
      include("ee/schimke/composeai/simulator/$name\$*.class")
    }
  }
}

dependencies {
  compileOnly(project(":simulator-apksim-plugin-api"))
  add(hidden.compileOnlyConfigurationName, project(":simulator-apksim-plugin-api"))
  compileOnly(hidden.output)
  for (model in listOf(":simulator-core", ":simulator-mlkit-genai")) {
    compileOnly(project(model)) { isTransitive = false }
    "simulatorClasses"(project(model))
  }
}
