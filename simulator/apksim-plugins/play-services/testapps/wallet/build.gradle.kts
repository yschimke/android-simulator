val wallet = providers.gradleProperty("wallet").getOrElse("20.0.0")

// The older clients have no callbacks.
if (!wallet.startsWith("19.")) {
  configure<com.android.build.api.dsl.ApplicationExtension> {
    sourceSets["main"].java.srcDir("src/callbacks/java")
    sourceSets["androidTest"].java.srcDir("src/androidTestCallbacks/java")
  }
}

dependencies {
  "implementation"("com.google.android.gms:play-services-wallet:$wallet")
  "implementation"("com.google.android.gms:play-services-pay:${providers.gradleProperty("pay").getOrElse("16.5.0")}")
}
