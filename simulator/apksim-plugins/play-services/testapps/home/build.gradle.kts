configure<com.android.build.api.dsl.ApplicationExtension> { compileOptions { isCoreLibraryDesugaringEnabled = true } }

dependencies {
  "coreLibraryDesugaring"("com.android.tools:desugar_jdk_libs:2.1.5")
  "implementation"("com.google.android.gms:play-services-home:${providers.gradleProperty("home").getOrElse("16.0.0")}")
  "implementation"("com.google.android.gms:play-services-threadnetwork:${providers.gradleProperty("thread").getOrElse("16.3.0")}")
  "implementation"("androidx.lifecycle:lifecycle-process:2.8.7")  // suppressHalfSheetNotification uses it
}
