dependencies {
  // -PmapsClient=18.0.0 for another release of the client
  val maps = providers.gradleProperty("mapsClient").getOrElse("20.0.0")
  "implementation"("com.google.android.gms:play-services-maps:$maps")
}
