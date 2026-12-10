package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.simulator.ApkBlockers.Status
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class ApkBlockersTest {

  private fun statuses(findings: List<ApkBlockers.Finding>) = findings.associate {
    it.name to it.status
  }

  @Test
  fun `native libraries without a host build, and the ones that carry on without`() {
    val findings =
      ApkBlockers.find(
        nativeLibraries = setOf("androidx.graphics.path", "sqlcipher", "sentry-android"),
        hostLibraries = setOf("androidx.graphics.path"),
        classNames = emptySequence(),
      )
    assertEquals(
      mapOf("libsqlcipher.so" to Status.UNAVAILABLE, "libsentry-android.so" to Status.DEGRADES),
      statuses(findings),
    )
  }

  @Test
  fun `a framework that is the app is named first, by its engine or its classes`() {
    val reactNative =
      ApkBlockers.find(
        nativeLibraries = setOf("fbjni", "hermes", "reactnative", "c++_shared"),
        hostLibraries = emptySet(),
        classNames = sequenceOf("com/facebook/react/ReactActivity.class"),
      )
    assertEquals(
      ApkBlockers.Finding(
        "framework",
        "React Native",
        Status.UNAVAILABLE,
        ApkBlockers.FRAMEWORKS.first().detail,
      ),
      reactNative.first(),
    )
    assertEquals(1, reactNative.count { it.kind == "framework" })

    // Natives split into another APK: the embedding classes still name it.
    val flutter =
      ApkBlockers.find(emptySet(), emptySet(), sequenceOf("io/flutter/embedding/Foo.class"))
    assertEquals(listOf("Flutter"), flutter.map { it.name })

    // Once every engine library has a host build, the framework is no longer a blocker.
    val served = ApkBlockers.find(setOf("flutter"), setOf("flutter"), emptySequence())
    assertEquals(emptyList(), served)

    // Unity's player runs on the bionic route, whose readied directory is among the host builds:
    // an APK with x86_64 libraries is no blocker there, an arm64-only one still is.
    val unity = setOf("main", "unity", "il2cpp")
    val classes = sequenceOf("com/unity3d/player/UnityPlayerActivity.class")
    assertEquals(emptyList(), ApkBlockers.find(unity, unity, classes))
    val arm64Only = ApkBlockers.find(unity, emptySet(), classes)
    assertEquals("Unity", arm64Only.first().name)
    assertEquals(Status.UNAVAILABLE, arm64Only.first().status)
  }

  @Test
  fun `Play APIs as the simulator stands with each, plumbing aside`() {
    val classes =
      sequenceOf(
        "com/google/android/gms/maps/GoogleMap.class",
        "com/google/android/gms/auth/api/identity/Identity.class",
        "com/google/android/play/core/integrity/IntegrityManager.class",
        "com/google/android/gms/ads/MobileAds.class",
        "com/google/android/gms/common/api/GoogleApi.class",
        "com/google/android/gms/tasks/Task.class",
        "com/google/android/gms/awareness/Awareness.class",
        "com/example/App.class",
      )
    val findings = ApkBlockers.find(emptySet(), emptySet(), classes)
    assertEquals(
      mapOf(
        "Maps" to Status.SIMULATED,
        "Sign-in and Identity" to Status.SIMULATED,
        "Play Integrity" to Status.UNAVAILABLE,
        "Mobile Ads" to Status.DEGRADES,
        "Play services awareness" to Status.UNAVAILABLE,
      ),
      statuses(findings),
    )
    // The ones that will not work come first.
    assertEquals(Status.UNAVAILABLE, findings.first().status)
  }

  @Test
  fun `a simulated part of a family is named before the rest of it`() {
    val classes =
      sequenceOf(
        "com/google/android/gms/nearby/connection/Payload.class",
        "com/google/android/gms/nearby/messages/Message.class",
        "com/google/mlkit/vision/codescanner/GmsBarcodeScanning.class",
        "com/google/mlkit/vision/label/ImageLabeling.class",
      )
    assertEquals(
      mapOf(
        "Nearby Connections" to Status.SIMULATED,
        "Nearby" to Status.UNAVAILABLE,
        "Code scanner" to Status.SIMULATED,
        "ML Kit" to Status.UNAVAILABLE,
      ),
      statuses(ApkBlockers.find(emptySet(), emptySet(), classes)),
    )
  }

  @Test
  fun `a host library's load name keeps its dots`() {
    val dir = Files.createTempDirectory("natives").toFile()
    listOf("libandroidx.graphics.path.so", "libzstd-jni-1.5.so.1", "librive-android.dylib", "x.txt")
      .forEach { File(dir, it).writeText("") }
    assertEquals(
      setOf("androidx.graphics.path", "zstd-jni-1.5", "rive-android"),
      ApkBlockers.hostLibrariesIn(listOf(dir)),
    )
    dir.deleteRecursively()
  }
}
