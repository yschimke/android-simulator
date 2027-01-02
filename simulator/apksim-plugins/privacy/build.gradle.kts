// Which code in an app reads personal data, on apksim: `reads`. README.md.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

val stacks: Configuration by configurations.creating { isTransitive = false }

dependencies {
  compileOnly(project(":simulator-apksim-plugin-api"))
  compileOnly(project(":simulator-apksim-plugin-inspect"))
  stacks(project(":simulator-apksim-plugin-inspect"))
}

tasks.jar {
  archiveFileName = "privacy.jar"
  dependsOn(stacks)
  // Each plugin has a class loader of its own, so this one brings how the other reads a stack.
  from({ stacks.map(::zipTree) }) { include("**/inspect/AppStack*.class") }
}
