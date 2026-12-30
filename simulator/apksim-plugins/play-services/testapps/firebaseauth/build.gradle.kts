dependencies {
  // -PfirebaseAuth=23.2.1 for another release of the client
  val client = providers.gradleProperty("firebaseAuth").getOrElse("24.0.1")
  "implementation"("com.google.firebase:firebase-auth:$client")
  "implementation"("com.google.android.libraries.identity.googleid:googleid:1.2.1")
  "implementation"("androidx.credentials:credentials:1.6.0")
}
