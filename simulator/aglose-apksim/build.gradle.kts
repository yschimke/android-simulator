// On-demand DEX-to-JVM bytecode translation adapted from aglose/apksim (Apache-2.0).
//
// Plain Java on the JDK + ASM alone (no Kotlin stdlib to collide with the simulated APK's own
// classes). Shipped inside `lib-simulator/` via `:simulator-host` and kept outside Robolectric's
// sandbox class loader so `dev.apksim.dex.{DexRt,ArtAccess}` and `LazyDexClassProvider` share one
// host copy.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

dependencies {
  compileOnly(libs.asm)

  testImplementation(libs.junit)
  testImplementation(libs.asm)
}
