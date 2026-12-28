package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val PrivacyReportTest by testSuite {
  test("compares observed egress against play console csv and simple json") {
    val csv = File.createTempFile("play-data-safety", ".csv").apply { deleteOnExit() }
    csv.writeText(
      """
      Question ID,Response ID,Response value
      PSL_DATA_TYPES_IDENTIFIERS:PSL_DEVICE_ID,PSL_DEVICE_ID,true
      PSL_DATA_TYPES_LOCATION:PSL_PRECISE_LOCATION,PSL_PRECISE_LOCATION,false
      """
        .trimIndent(),
    )
    val declared = DataSafetyDeclaration.parse(csv)
    assertEquals(1, declared.size)
    assertEquals("Device or other IDs", declared.first().category)

    val observed =
      listOf(
        DataSafetyDeclaration.ObservedItem(
          category = "Device or other IDs",
          dataType = "Advertising ID",
          sent = true,
          sdks = listOf("com.google.android.gms.ads"),
          destinations = listOf("googleads.g.doubleclick.net"),
        ),
        DataSafetyDeclaration.ObservedItem(
          category = "Personal info",
          dataType = "Email address",
          sent = true,
          sdks = listOf("com.google.firebase.analytics"),
          destinations = listOf("app-measurement.com"),
        ),
      )
    val comparison = DataSafetyDeclaration.compare(csv.path, declared, observed)
    assertEquals(1, comparison.matched.size)
    assertEquals(1, comparison.undeclared.size)
    assertEquals("Email address", comparison.undeclared.first().dataType)
  }

  test("builds and writes json and html reports with categories sdks consent and limitations") {
    val snapshot =
      Json.parseToJsonElement(
          """
          {
            "enabled": true,
            "canariesSeeded": true,
            "package": "com.example.demo",
            "accesses": [
              {
                "timestampMs": 1000,
                "api": "AdvertisingIdClient.getAdvertisingIdInfo",
                "category": "advertising_id",
                "dataSafetyCategory": "Device or other IDs",
                "sdk": {"id": "com.google.android.gms.ads", "name": "Google Mobile Ads", "packagePrefix": "com.google.android.gms.ads", "mavenCoordinate": "com.google.android.gms:play-services-ads", "version": "23.0.0", "role": "advertising", "isApp": false},
                "stack": ["com.google.android.gms.ads.identifier.AdvertisingIdClient.getAdvertisingIdInfo"],
                "beforeConsent": true
              }
            ],
            "egress": [
              {
                "timestampMs": 1010,
                "channel": "firebase",
                "destination": "app-measurement.com",
                "canaryId": "email",
                "dataSafetyCategory": "Personal info",
                "dataType": "Email address",
                "encoding": "sha256",
                "summary": "com.google.firebase.analytics sent Email address (sha256) via firebase to app-measurement.com",
                "sdk": {"id": "com.google.firebase.analytics", "name": "Firebase Analytics", "packagePrefix": "com.google.firebase.analytics", "mavenCoordinate": "com.google.firebase:firebase-analytics", "role": "analytics", "isApp": false},
                "stack": [],
                "beforeConsent": true
              }
            ],
            "trackerCalls": [],
            "preConsentViolations": [],
            "apkLibraries": [],
            "limitations": [
              "Native code (JNI / C / C++ / NDK) direct syscalls and native HTTP stacks are not observed.",
              "WebView JavaScript execution and WebView-internal network traffic are not observed."
            ]
          }
          """
            .trimIndent(),
        )
        .jsonObject

    val consent =
      PrivacyReport.ConsentSummary(
        checked = true,
        label = "Accept",
        passed = false,
        violations = snapshot["egress"]!!.jsonArray.map { it.jsonObject },
      )
    val built = PrivacyReport.build("demo.apk", snapshot, consent = consent, declaredFile = null)
    val outDir =
      java.nio.file.Files.createTempDirectory("privacy-report-test").toFile().apply {
        deleteOnExit()
      }
    val (jsonFile, htmlFile) = PrivacyReport.write(built, outDir)

    val parsed = Json.parseToJsonElement(jsonFile.readText()).jsonObject
    assertEquals(PrivacyReport.SCHEMA, parsed["schema"]!!.jsonPrimitive.content)
    assertEquals(2, parsed["byDataSafetyCategory"]!!.jsonArray.size)
    assertEquals(2, parsed["bySdk"]!!.jsonArray.size)
    assertEquals(2, parsed["notObserved"]!!.jsonArray.size)

    val html = htmlFile.readText()
    assertTrue("com.google.firebase.analytics" in html)
    assertTrue("app-measurement.com" in html)
    assertTrue("What Was Not Observed" in html)
    assertTrue("Native code" in html)
    assertTrue("WebView" in html)
    assertTrue("FAILED" in html)
  }
}
