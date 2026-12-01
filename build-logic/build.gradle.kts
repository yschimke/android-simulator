plugins { `kotlin-dsl` }

dependencies {
  implementation(libs.asm)
  implementation(libs.asm.commons)
  implementation(libs.ktfmt.gradle.plugin)
  implementation(libs.maven.publish.gradle.plugin)
}

gradlePlugin {
  plugins {
    register("baseConventions") {
      id = "composeai.base-conventions"
      implementationClass = "ee.schimke.composeai.buildlogic.ComposeAiBaseConventionsPlugin"
    }
    register("mavenPublishing") {
      id = "composeai.maven-publishing"
      implementationClass = "ee.schimke.composeai.buildlogic.ComposeAiMavenPublishingPlugin"
    }
    register("jvmConventions") {
      id = "composeai.jvm-conventions"
      implementationClass = "ee.schimke.composeai.buildlogic.ComposeAiJvmConventionsPlugin"
    }
  }
}
