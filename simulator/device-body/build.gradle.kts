// The 3D device view's bodies: what each device looks like from the outside (published sizes,
// corners, cameras, keys, watch bands, a foldable's hinge) and the procedural mesh built from it,
// ported from simee (see NOTICE). Pure Kotlin and the JDK: a renderer reads the mesh, nothing here
// draws.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.testballoon)
}

dependencies {
  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
}
