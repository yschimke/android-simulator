// On-demand DEX-to-JVM bytecode translation and fast-launch optimizations adapted from
// aglose/apksim (Apache-2.0).
//
// Plain Java on the JDK + ASM + Robolectric sandbox slices alone (no Kotlin stdlib to collide with
// the simulated APK's own classes). Shipped inside `lib-simulator/` via `:simulator-host` ahead of
// Robolectric's jars so `InvokeDynamicSupport` can bind ConstantCallSites in single-app launches,
// and kept outside Robolectric's sandbox class loader for `dev.apksim.*` and
// `ee.schimke.composeai.simulator.aglose.*`.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

dependencies {
  compileOnly(libs.asm)
  compileOnly(libs.asm.commons)
  compileOnly(libs.robolectricSandbox) { isTransitive = false }
  compileOnly(libs.robolectricShadowapi) { isTransitive = false }
  compileOnly(libs.robolectricUtils) { isTransitive = false }

  testImplementation(libs.junit)
  testImplementation(libs.asm)
  testImplementation(libs.asm.commons)
  testImplementation(libs.robolectricShadowapi) { isTransitive = false }
}
