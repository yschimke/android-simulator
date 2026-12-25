dependencies {
  // -PbillingClient=7.1.1 for another release of the client, 7 or later
  val billing = providers.gradleProperty("billingClient").getOrElse("9.2.1")
  "implementation"("com.android.billingclient:billing:$billing")
  "implementation"("com.google.android.play:app-update:2.1.0")
  "implementation"("com.google.android.play:review:2.0.2")
  "implementation"("com.google.android.play:integrity:${providers.gradleProperty("integrity").getOrElse("1.7.0")}")
}
