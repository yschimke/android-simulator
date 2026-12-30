package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val ApkFormFactorTest by testSuite {
  test("a required watch feature makes a wear app") {
    val signals =
      ManifestSignals.read(
        manifest(
          Element("manifest", emptyMap()),
          Element("uses-feature", mapOf("name" to "android.hardware.type.watch")),
        ),
      )
    assertEquals(setOf("android.hardware.type.watch"), signals.requiredFeatures)
    assertEquals(ApkFormFactor.WEAR, ApkFormFactor.classify(signals, emptySequence()))
  }

  test("an optional watch feature does not") {
    val signals =
      ManifestSignals.read(
        manifest(
          Element(
            "uses-feature",
            mapOf("name" to "android.hardware.type.watch", "required" to false),
          ),
        ),
      )
    assertEquals(setOf("android.hardware.type.watch"), signals.features)
    assertEquals(emptySet(), signals.requiredFeatures)
    assertEquals(ApkFormFactor.PHONE, ApkFormFactor.classify(signals, emptySequence()))
  }

  test("a projected activity makes a glimmer app, and a required xr feature an xr app") {
    val projected =
      ManifestSignals.read(
        manifest(
          Element(
            "activity",
            mapOf("name" to ".Glasses", "requiredDisplayCategory" to "xr_projected"),
          ),
        ),
      )
    assertEquals(ApkFormFactor.GLIMMER, ApkFormFactor.classify(projected, emptySequence()))

    val spatial =
      ManifestSignals.read(
        manifest(
          Element(
            "uses-feature",
            mapOf("name" to "android.software.xr.api.spatial"),
          ),
        ),
      )
    assertEquals(ApkFormFactor.XR, ApkFormFactor.classify(spatial, emptySequence()))

    // Optional: a phone app with a spatial mode, which a phone runs as a phone.
    val optional =
      ManifestSignals.read(
        manifest(
          Element(
            "uses-feature",
            mapOf("name" to "android.software.xr.api.spatial", "required" to false),
          ),
        ),
      )
    assertEquals(ApkFormFactor.PHONE, ApkFormFactor.classify(optional, emptySequence()))
  }

  test("a glasses app's projected activity is found beside its phone launcher") {
    val root = Files.createTempDirectory("form-factor").toFile()
    try {
      val apk = File(root, "glasses.apk")
      ZipOutputStream(apk.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
        zip.write(
          manifest(
            Element("manifest", mapOf("package" to "com.example.glasses")),
            Element("activity", mapOf("name" to ".PhoneActivity")),
            Element(
              "activity",
              mapOf(
                "name" to ".GlassesActivity",
                "requiredDisplayCategory" to "android.hardware.display.category.XR_PROJECTED",
              ),
            ),
          ),
        )
        zip.closeEntry()
      }
      assertEquals(
        ApkFormFactor.Detected(ApkFormFactor.GLIMMER, "com.example.glasses.GlassesActivity"),
        ApkFormFactor.inspect(apk),
      )
    } finally {
      root.deleteRecursively()
    }
  }

  test("a forced glimmer launch of an app with no projected activity keeps its launcher") {
    val signals =
      ManifestSignals.read(
        manifest(
          Element("manifest", mapOf("package" to "com.example")),
          Element("activity", mapOf("name" to "com.example.Main")),
        ),
      )
    assertEquals(emptyList(), signals.projectedActivities)
  }

  test("code that uses glimmer decides when the manifest does not, xr compose alone does not") {
    fun dex(type: String) = sequenceOf("dex\n035\u0000...$type...".toByteArray())
    val none = ManifestSignals()
    assertEquals(
      ApkFormFactor.GLIMMER,
      ApkFormFactor.classify(none, dex("Landroidx/xr/glimmer/Card;")),
    )
    // A phone app with an optional spatial mode: a phone, until its manifest says XR.
    assertEquals(
      ApkFormFactor.PHONE,
      ApkFormFactor.classify(none, dex("Landroidx/xr/compose/spatial/SubspaceKt;")),
    )
    assertEquals(
      ApkFormFactor.PHONE,
      ApkFormFactor.classify(none, dex("Landroidx/xr/scenecore/Entity;")),
    )
    assertEquals(
      ApkFormFactor.PHONE,
      ApkFormFactor.classify(none, dex("Landroidx/compose/ui/Modifier;")),
    )
  }

  test("detect reads the apk, and anything unreadable is a phone") {
    val root = Files.createTempDirectory("form-factor").toFile()
    try {
      val apk = File(root, "wear.apk")
      ZipOutputStream(apk.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
        zip.write(manifest(Element("uses-feature", mapOf("name" to "android.hardware.type.watch"))))
        zip.closeEntry()
      }
      assertEquals(ApkFormFactor.WEAR, ApkFormFactor.detect(apk))
      assertEquals(ApkFormFactor.PHONE, ApkFormFactor.detect(File(root, "missing.apk")))
    } finally {
      root.deleteRecursively()
    }
  }

  test("a required automotive feature, or a car app service with no launcher, makes a car app") {
    val automotive =
      ManifestSignals.read(
        manifest(Element("uses-feature", mapOf("name" to "android.hardware.type.automotive"))),
      )
    assertEquals(ApkFormFactor.CAR, ApkFormFactor.classify(automotive, emptySequence()))

    val carService =
      ManifestSignals.Component(
        "service",
        "com.example.CarService",
        actions = listOf(ApkFormFactor.CAR_APP_SERVICE),
      )
    val carOnly = ManifestSignals(components = listOf(carService))
    assertEquals(ApkFormFactor.CAR, ApkFormFactor.classify(carOnly, emptySequence()))

    // A phone app that adds Android Auto stays a phone; `--form-factor car` shows its car screen.
    val launcher =
      ManifestSignals.Component(
        "activity",
        "com.example.Main",
        actions = listOf("android.intent.action.MAIN"),
        categories = listOf("android.intent.category.LAUNCHER"),
      )
    val phoneWithAuto = ManifestSignals(components = listOf(launcher, carService))
    assertEquals(ApkFormFactor.PHONE, ApkFormFactor.classify(phoneWithAuto, emptySequence()))
    assertEquals("w1024dp-h768dp-land-car-mdpi", ApkFormFactor.byId("car")?.qualifiers)
  }

  test("complication sources and wear widgets are wear surfaces, a tile alone is not") {
    fun service(vararg actions: String) =
      ManifestSignals(
        components =
          listOf(ManifestSignals.Component("service", "com.example.S", actions.toList())),
      )
    assertTrue(
      ApkFormFactor.hasWearSurfaces(
        service("android.support.wearable.complications.ACTION_COMPLICATION_UPDATE_REQUEST"),
      ),
    )
    assertTrue(
      ApkFormFactor.hasWearSurfaces(
        service(
          "androidx.glance.wear.action.BIND_WIDGET_PROVIDER",
          "androidx.wear.tiles.action.BIND_TILE_PROVIDER",
        ),
      ),
    )
    assertFalse(
      ApkFormFactor.hasWearSurfaces(service("androidx.wear.tiles.action.BIND_TILE_PROVIDER")),
    )
    assertFalse(ApkFormFactor.hasWearSurfaces(ManifestSignals()))

    val detected =
      ApkFormFactor.Detected(ApkFormFactor.WEAR, null, minSdkVersion = 30, hasWearSurfaces = true)
    assertEquals(detected, ApkFormFactor.decode(ApkFormFactor.encode(detected)))
    assertFalse(
      ApkFormFactor.decode("formFactor=wear\twff=false\tpushClient=false")!!.hasWearSurfaces,
      "a record from before surfaces were read has none",
    )
  }

  test("whether an app has App Functions is kept with the rest") {
    val detected = ApkFormFactor.Detected(ApkFormFactor.PHONE, null, hasAppFunctions = true)
    assertEquals(detected, ApkFormFactor.decode(ApkFormFactor.encode(detected)))
    assertFalse(ApkFormFactor.decode("formFactor=phone\twff=false")!!.hasAppFunctions)
  }

  test("whether an app has Firebase Auth is kept with the rest") {
    val detected = ApkFormFactor.Detected(ApkFormFactor.PHONE, null, hasFirebaseAuth = true)
    assertEquals(detected, ApkFormFactor.decode(ApkFormFactor.encode(detected)))
    assertFalse(ApkFormFactor.decode("formFactor=phone\twff=false")!!.hasFirebaseAuth)
  }

  test("glimmer and xr displays are the emulators'") {
    // The AI glasses emulator's projected display, as a projected activity's configuration reads
    // it: sw394dp w450dp h394dp 160dpi smll land night finger dpad.
    assertEquals(
      "w450dp-h394dp-small-land-night-mdpi-finger-dpad",
      ApkFormFactor.byId("glimmer")?.qualifiers,
    )
    // The Android XR emulator's Home Space panel: sw640dp w1024dp h640dp 320dpi lrg land night.
    assertEquals("w1024dp-h640dp-large-land-night-xhdpi", ApkFormFactor.byId("xr")?.qualifiers)
    assertEquals(
      Triple(450, 394, 160),
      AndroidSimulatorCommand.displayPixels(ApkFormFactor.GLIMMER.qualifiers),
    )
    assertEquals(
      Triple(2048, 1280, 320),
      AndroidSimulatorCommand.displayPixels(ApkFormFactor.XR.qualifiers),
    )
  }

  test("--screen-size sizes the display in pixels") {
    assertEquals(
      "420dpi-1080x2400",
      AndroidSimulatorCommand.withScreenSize("w411dp-h914dp-420dpi", "1080x2400"),
    )
    // Ahead of the version, where Robolectric's qualifier order puts the screen dimension.
    assertEquals(
      "en-port-420dpi-1080x2400-v35",
      AndroidSimulatorCommand.withScreenSize(
        "en-w411dp-h914dp-port-420dpi-720x1280-v35",
        "1080x2400",
      ),
    )
    assertEquals(
      Triple(1080, 2400, 420),
      AndroidSimulatorCommand.displayPixels("420dpi-1080x2400"),
    )
  }

  test("leanback feature or leanback launcher detects tv without stealing hybrid phone apps") {
    val requiredLeanback =
      ManifestSignals.read(
        manifest(Element("uses-feature", mapOf("name" to ApkFormFactor.LEANBACK_FEATURE))),
      )
    assertEquals(ApkFormFactor.TV, ApkFormFactor.classify(requiredLeanback, emptySequence()))

    val leanbackOnly =
      ManifestSignals(
        components =
          listOf(
            ManifestSignals.Component(
              "activity",
              "com.example.TvActivity",
              actions = listOf("android.intent.action.MAIN"),
              categories = listOf(ApkFormFactor.LEANBACK_LAUNCHER_CATEGORY),
            ),
          ),
      )
    assertEquals(ApkFormFactor.TV, ApkFormFactor.classify(leanbackOnly, emptySequence()))

    // Dedicated TV app (like homeassistant-remotecompose :tv): optional leanback + optional
    // touchscreen + one activity with both LEANBACK_LAUNCHER and LAUNCHER.
    val dedicatedTvWithLauncher =
      ManifestSignals(
        features = setOf(ApkFormFactor.LEANBACK_FEATURE, ApkFormFactor.TOUCHSCREEN_FEATURE),
        requiredFeatures = emptySet(),
        components =
          listOf(
            ManifestSignals.Component(
              "activity",
              "ee.schimke.terrazzo.tv.TvMainActivity",
              actions = listOf("android.intent.action.MAIN"),
              categories =
                listOf(
                  ApkFormFactor.LEANBACK_LAUNCHER_CATEGORY,
                  "android.intent.category.LAUNCHER",
                ),
            ),
          ),
      )
    assertEquals(ApkFormFactor.TV, ApkFormFactor.classify(dedicatedTvWithLauncher, emptySequence()))

    // Single activity with LEANBACK_LAUNCHER + LAUNCHER and androidx.tv code in dex.
    val tvCodeOnly =
      ManifestSignals(
        components =
          listOf(
            ManifestSignals.Component(
              "activity",
              "com.example.TvActivity",
              actions = listOf("android.intent.action.MAIN"),
              categories =
                listOf(
                  ApkFormFactor.LEANBACK_LAUNCHER_CATEGORY,
                  "android.intent.category.LAUNCHER",
                ),
            ),
          ),
      )
    assertEquals(
      ApkFormFactor.TV,
      ApkFormFactor.classify(
        tvCodeOnly,
        sequenceOf("Landroidx/tv/material3/TextKt;".toByteArray()),
      ),
    )

    // Hybrid phone + TV app with separate phone launcher and TV launcher stays a phone.
    val hybridPhoneAndTv =
      ManifestSignals(
        features = setOf(ApkFormFactor.LEANBACK_FEATURE, ApkFormFactor.TOUCHSCREEN_FEATURE),
        requiredFeatures = emptySet(),
        components =
          listOf(
            ManifestSignals.Component(
              "activity",
              "com.example.MainActivity",
              actions = listOf("android.intent.action.MAIN"),
              categories = listOf("android.intent.category.LAUNCHER"),
            ),
            ManifestSignals.Component(
              "activity",
              "com.example.TvActivity",
              actions = listOf("android.intent.action.MAIN"),
              categories = listOf(ApkFormFactor.LEANBACK_LAUNCHER_CATEGORY),
            ),
          ),
      )
    assertEquals(ApkFormFactor.PHONE, ApkFormFactor.classify(hybridPhoneAndTv, emptySequence()))

    assertEquals(
      "w960dp-h540dp-large-land-television-xhdpi-dpad",
      ApkFormFactor.byId("tv")?.qualifiers,
    )
    assertEquals(
      Triple(1920, 1080, 320),
      AndroidSimulatorCommand.displayPixels(ApkFormFactor.TV.qualifiers),
    )
  }

  test("vr headtracking or oculus vr launcher detects quest without stealing hybrid phone apps") {
    val headtracking =
      ManifestSignals.read(
        manifest(Element("uses-feature", mapOf("name" to ApkFormFactor.VR_HEADTRACKING_FEATURE))),
      )
    assertEquals(ApkFormFactor.QUEST, ApkFormFactor.classify(headtracking, emptySequence()))

    val optionalHeadtracking =
      ManifestSignals.read(
        manifest(
          Element(
            "uses-feature",
            mapOf("name" to ApkFormFactor.VR_HEADTRACKING_FEATURE, "required" to false),
          ),
        ),
      )
    assertEquals(ApkFormFactor.PHONE, ApkFormFactor.classify(optionalHeadtracking, emptySequence()))

    val vrOnly =
      ManifestSignals(
        components =
          listOf(
            ManifestSignals.Component(
              "activity",
              "ee.schimke.terrazzo.quest.QuestActivity",
              actions = listOf("android.intent.action.MAIN"),
              categories = listOf(ApkFormFactor.OCULUS_VR_CATEGORY),
            ),
          ),
      )
    assertEquals(ApkFormFactor.QUEST, ApkFormFactor.classify(vrOnly, emptySequence()))

    val vrWithLauncher =
      ManifestSignals(
        components =
          listOf(
            ManifestSignals.Component(
              "activity",
              "ee.schimke.terrazzo.quest.QuestActivity",
              actions = listOf("android.intent.action.MAIN"),
              categories =
                listOf(ApkFormFactor.OCULUS_VR_CATEGORY, "android.intent.category.LAUNCHER"),
            ),
          ),
      )
    assertEquals(ApkFormFactor.QUEST, ApkFormFactor.classify(vrWithLauncher, emptySequence()))

    val hybridPhoneAndQuest =
      ManifestSignals(
        components =
          listOf(
            ManifestSignals.Component(
              "activity",
              "com.example.MainActivity",
              actions = listOf("android.intent.action.MAIN"),
              categories = listOf("android.intent.category.LAUNCHER"),
            ),
            ManifestSignals.Component(
              "activity",
              "com.example.QuestActivity",
              actions = listOf("android.intent.action.MAIN"),
              categories = listOf(ApkFormFactor.OCULUS_VR_CATEGORY),
            ),
          ),
      )
    assertEquals(ApkFormFactor.PHONE, ApkFormFactor.classify(hybridPhoneAndQuest, emptySequence()))

    assertEquals("w1024dp-h640dp-large-land-night-xhdpi", ApkFormFactor.byId("quest")?.qualifiers)
    assertEquals(
      Triple(2048, 1280, 320),
      AndroidSimulatorCommand.displayPixels(ApkFormFactor.QUEST.qualifiers),
    )
  }

  test("form factors are named for the flag") {
    assertEquals(ApkFormFactor.WEAR, ApkFormFactor.byId("Wear"))
    assertEquals(ApkFormFactor.TV, ApkFormFactor.byId("TV"))
    assertEquals(ApkFormFactor.QUEST, ApkFormFactor.byId("Quest"))
    assertEquals(null, ApkFormFactor.byId("unknown"))
    assertEquals("w227dp-h227dp-round-watch-xhdpi", ApkFormFactor.WEAR.qualifiers)
  }

  test(
    "a wff apk whose dex the platform ignores (hasCode false) is still wff, one with code is not",
  ) {
    val root = Files.createTempDirectory("form-factor").toFile()
    try {
      fun apk(name: String, hasCode: Boolean?): File =
        File(root, name).also { file ->
          ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(
              manifest(
                Element("manifest", mapOf("package" to "net.example.gshark")),
                Element(
                  "application",
                  if (hasCode == null) emptyMap() else mapOf("hasCode" to hasCode),
                ),
                Element(
                  "property",
                  mapOf("name" to ApkFormFactor.WATCH_FACE_FORMAT_PROPERTY, "value" to "2"),
                ),
              ),
            )
            zip.closeEntry()
            // What the Android Gradle plugin's debug build of a WFF face carries.
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write("dex\n035\u0000".toByteArray())
            zip.closeEntry()
          }
        }
      assertTrue(ApkFormFactor.inspect(apk("ignored-dex.apk", hasCode = false)).isWffWatchFace)
      assertFalse(ApkFormFactor.inspect(apk("with-code.apk", hasCode = true)).isWffWatchFace)
      assertFalse(ApkFormFactor.inspect(apk("default.apk", hasCode = null)).isWffWatchFace)
    } finally {
      root.deleteRecursively()
    }
  }

  test("a watch face format apk is detected as wear and resource-only wff") {
    val root = Files.createTempDirectory("form-factor").toFile()
    try {
      val byProperty = File(root, "wff-property.apk")
      ZipOutputStream(byProperty.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
        zip.write(
          manifest(
            Element("manifest", mapOf("package" to "com.google.wear.watchface.simpledigital")),
            Element("uses-feature", mapOf("name" to "android.hardware.type.watch")),
            Element(
              "property",
              mapOf("name" to ApkFormFactor.WATCH_FACE_FORMAT_PROPERTY, "value" to "1"),
            ),
          ),
        )
        zip.closeEntry()
      }
      assertEquals(
        ApkFormFactor.Detected(ApkFormFactor.WEAR, null, isWffWatchFace = true),
        ApkFormFactor.inspect(byProperty),
      )
      assertEquals("com.google.wear.watchface.simpledigital", ApkFormFactor.packageOf(byProperty))

      val byXml = File(root, "wff-xml.apk")
      ZipOutputStream(byXml.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
        zip.write(
          manifest(
            Element("manifest", mapOf("package" to "com.example.wff")),
            Element("uses-feature", mapOf("name" to "android.hardware.type.watch")),
          ),
        )
        zip.closeEntry()
        zip.putNextEntry(ZipEntry("res/raw/watchface.xml"))
        zip.write("<WatchFace width=\"450\" height=\"450\"/>".toByteArray())
        zip.closeEntry()
      }
      assertEquals(
        ApkFormFactor.Detected(ApkFormFactor.WEAR, null, isWffWatchFace = true),
        ApkFormFactor.inspect(byXml),
      )

      val pushClient = File(root, "watchface-push-client.apk")
      ZipOutputStream(pushClient.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
        zip.write(
          manifest(
            Element("manifest", mapOf("package" to "com.google.android.wearable.watchfacepush")),
            Element("uses-sdk", mapOf("minSdkVersion" to 36)),
            Element("uses-feature", mapOf("name" to "android.hardware.type.watch")),
            Element(
              "uses-permission",
              mapOf("name" to ApkFormFactor.PUSH_WATCH_FACES_PERMISSION),
            ),
          ),
        )
        zip.closeEntry()
        zip.putNextEntry(ZipEntry("classes.dex"))
        zip.write("dex\n035\u0000".toByteArray())
        zip.closeEntry()
      }
      assertEquals(
        ApkFormFactor.Detected(
          ApkFormFactor.WEAR,
          null,
          isWffWatchFace = false,
          minSdkVersion = 36,
          isWatchFacePushClient = true,
        ),
        ApkFormFactor.inspect(pushClient),
      )
    } finally {
      root.deleteRecursively()
    }
  }
}

/** One element of a manifest: its name and its `android:` attributes. */
private data class Element(val name: String, val attributes: Map<String, Any>)

// -----------------------------------------------------------------------------------------------
// A minimal binary XML writer: a UTF-16 string pool and one start element per [Element], the
// shape aapt2 writes. Attribute names are matched by name, so no resource map is needed.
private fun manifest(vararg elements: Element): ByteArray {
  val strings = mutableListOf<String>()
  fun index(value: String): Int =
    strings.indexOf(value).takeIf { it >= 0 }
      ?: strings.run {
        add(value)
        size - 1
      }
  val chunks = ByteArrayOutputStream()
  for (element in elements) {
    val attributes = element.attributes.entries.toList()
    val size = 16 + 20 + attributes.size * 20
    val chunk = buffer(size)
    chunk.putShort(0x0102.toShort()).putShort(16.toShort()).putInt(size).putInt(1).putInt(-1)
    chunk.putInt(-1).putInt(index(element.name))
    chunk
      .putShort(20.toShort())
      .putShort(20.toShort())
      .putShort(attributes.size.toShort())
      .putShort(0.toShort())
    chunk.putShort(0.toShort()).putShort(0.toShort())
    for ((name, value) in attributes) {
      chunk.putInt(-1).putInt(index(name))
      when (value) {
        is Boolean ->
          chunk
            .putInt(-1)
            .putShort(8.toShort())
            .put(0.toByte())
            .put(0x12.toByte())
            .putInt(if (value) -1 else 0)
        is Int ->
          chunk.putInt(-1).putShort(8.toShort()).put(0.toByte()).put(0x10.toByte()).putInt(value)
        else -> {
          val text = index(value.toString())
          chunk.putInt(text).putShort(8.toShort()).put(0.toByte()).put(0x03.toByte()).putInt(text)
        }
      }
    }
    chunks.write(chunk.array())
  }

  val data = ByteArrayOutputStream()
  val offsets = IntArray(strings.size)
  for ((i, value) in strings.withIndex()) {
    offsets[i] = data.size()
    val bytes = buffer(2 + value.length * 2 + 2)
    bytes.putShort(value.length.toShort())
    value.forEach { bytes.putChar(it) }
    bytes.putShort(0.toShort())
    data.write(bytes.array())
  }
  while (data.size() % 4 != 0) data.write(0)
  val poolHeader = 28
  val poolSize = poolHeader + strings.size * 4 + data.size()
  val pool = buffer(poolSize)
  pool.putShort(0x0001.toShort()).putShort(poolHeader.toShort()).putInt(poolSize)
  pool.putInt(strings.size).putInt(0).putInt(0).putInt(poolHeader + strings.size * 4).putInt(0)
  offsets.forEach { pool.putInt(it) }
  pool.put(data.toByteArray())

  val total = 8 + poolSize + chunks.size()
  val file = buffer(total)
  file.putShort(0x0003.toShort()).putShort(8.toShort()).putInt(total)
  file.put(pool.array()).put(chunks.toByteArray())
  return file.array()
}

private fun buffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
