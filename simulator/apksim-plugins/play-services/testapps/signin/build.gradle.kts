dependencies {
  // -PauthClient=20.7.0 for another release of the client; 22.0.0 dropped GoogleSignIn
  val client = providers.gradleProperty("authClient").getOrElse("21.6.0")
  "implementation"("com.google.android.gms:play-services-auth:$client")
  "implementation"("com.google.android.libraries.identity.googleid:googleid:1.2.1")
  "implementation"("androidx.credentials:credentials:1.5.0")
  "implementation"("androidx.credentials:credentials-play-services-auth:1.5.0")
}
