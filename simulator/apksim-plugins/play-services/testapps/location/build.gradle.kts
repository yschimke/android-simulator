dependencies {
  // -PlocationClient=21.4.0 for another release of the client
  val client = providers.gradleProperty("locationClient").getOrElse("21.3.0")
  "implementation"("com.google.android.gms:play-services-location:$client")
}
