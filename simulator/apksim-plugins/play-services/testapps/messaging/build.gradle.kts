configure<com.android.build.api.dsl.ApplicationExtension> {
  buildFeatures.resValues = true
  defaultConfig {
    // What the google-services plugin makes of a google-services.json, for a project that does not
    // exist
    resValue("string", "project_id", "apksim-messaging-fixture")
    resValue("string", "gcm_defaultSenderId", "123456789012")
    resValue("string", "google_app_id", "1:123456789012:android:0123456789abcdef")
    resValue("string", "google_api_key", "AIza" + "0".repeat(35))
  }
}

dependencies {
  // -PmessagingClient=23.4.1 for another release of the client
  val client = providers.gradleProperty("messagingClient").getOrElse("26.0.3")
  "implementation"("com.google.firebase:firebase-messaging:$client")
  // What the client asks Play services through; here because a test asks it as the newer Firebase releases do
  "implementation"("com.google.android.gms:play-services-cloud-messaging:17.5.0-eap01")
}
