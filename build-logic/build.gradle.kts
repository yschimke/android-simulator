plugins { `kotlin-dsl` }

dependencies { implementation(libs.ktfmt.gradle.plugin) }

gradlePlugin {
  plugins {
    register("baseConventions") {
      id = "composeai.base-conventions"
      implementationClass = "ee.schimke.composeai.buildlogic.ComposeAiBaseConventionsPlugin"
    }
    register("jvmConventions") {
      id = "composeai.jvm-conventions"
      implementationClass = "ee.schimke.composeai.buildlogic.ComposeAiJvmConventionsPlugin"
    }
  }
}
