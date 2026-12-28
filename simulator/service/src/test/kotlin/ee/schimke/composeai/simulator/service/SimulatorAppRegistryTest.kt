package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.service.SimulatorAppRegistry.Result
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val SimulatorAppRegistryTest by testSuite {
  testFixture { SimulatorAppRegistryFixture() } closeWith
    {
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("an app's modes follow its APKs") {
        val phone =
          assertIs<Result.Ok>(
            registry.installApk("demo", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk()),
          )
        assertEquals(listOf("phone"), phone.app.modes)
        assertEquals(
          SimulatorAppConfig(),
          phone.app.config,
          "a new app starts with the safe defaults",
        )
        val both =
          assertIs<Result.Ok>(
            registry.installApk("demo", SimulatorDevice.WATCH, SimulatorFixtures.watchApk()),
          )
        assertEquals(listOf("phone", "watch", "paired"), both.app.modes)
        assertTrue(
          both.app.warnings.single().contains("same package"),
          "different packages cannot pair",
        )
        registry.installApk(
          "same",
          SimulatorDevice.PHONE,
          SimulatorFixtures.phoneApk("com.example.app"),
        )
        val same =
          assertIs<Result.Ok>(
            registry.installApk(
              "same",
              SimulatorDevice.WATCH,
              SimulatorFixtures.watchApk("com.example.app"),
            ),
          )
        assertEquals(emptyList(), same.app.warnings)
        assertEquals(
          mapOf("phone" to "com.example.phone", "watch" to "com.example.watch"),
          both.app.apks.associate { it.device to it.packageName },
        )
        val watchOnly = assertIs<Result.Ok>(registry.removeApk("demo", SimulatorDevice.PHONE))
        assertEquals(listOf("watch"), watchOnly.app.modes)
      }

      test("an APK is installed from a file, which it consumes") {
        val bytes = SimulatorFixtures.phoneApk()
        val staged = registry.stagingFile().apply { writeBytes(bytes) }
        val ok = assertIs<Result.Ok>(registry.installApk("demo", SimulatorDevice.PHONE, staged))
        val apk = ok.app.apks.single()
        assertEquals(bytes.size.toLong(), apk.sizeBytes)
        val installed = assertNotNull(registry.apkFile("demo", SimulatorDevice.PHONE))
        assertEquals("${apk.sha256}.apk", installed.name)
        assertTrue(bytes.contentEquals(installed.readBytes()))
        assertFalse(staged.exists(), "the staged file is moved into place")

        // A refused one is deleted, whatever refused it.
        for (appId in listOf("demo", "../etc")) {
          val bad = registry.stagingFile().apply { writeBytes("not a zip".toByteArray()) }
          assertIs<Result.Invalid>(registry.installApk(appId, SimulatorDevice.PHONE, bad))
          assertFalse(bad.exists())
        }
        val empty = registry.stagingFile()
        assertIs<Result.Invalid>(registry.installApk("demo", SimulatorDevice.PHONE, empty))
        assertFalse(empty.exists())
        assertEquals(emptyList(), File(dir.toFile(), ".staging").list().orEmpty().toList())
      }

      test("what a dead process left staged goes when the registry starts") {
        val leftover = File(dir.toFile(), ".staging/.upload-1.apk.tmp")
        leftover.parentFile.mkdirs()
        leftover.writeBytes(ByteArray(16))
        SimulatorAppRegistry(dir.toFile(), onLog = {})
        assertFalse(leftover.exists())
        assertEquals(emptyList(), registry.list(), "staging is not an app")
      }

      test("a slot refuses the other form factor and non-APKs") {
        assertIs<Result.Invalid>(
          registry.installApk("demo", SimulatorDevice.PHONE, SimulatorFixtures.watchApk()),
        )
        assertIs<Result.Invalid>(
          registry.installApk("demo", SimulatorDevice.WATCH, SimulatorFixtures.phoneApk()),
        )
        assertIs<Result.Invalid>(
          registry.installApk(
            "demo",
            SimulatorDevice.PHONE,
            SimulatorFixtures.apk("a.b", watch = false, dex = false),
          ),
        )
        assertIs<Result.Invalid>(
          registry.installApk("demo", SimulatorDevice.PHONE, "not a zip".toByteArray()),
        )
        assertIs<Result.Invalid>(
          registry.installApk("../etc", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk()),
        )
        assertNull(registry.get("demo"))
      }

      test("a Watch Face Format face has no code and is still an APK") {
        fun face(name: String, extra: String, watchfaceXml: Boolean): File {
          val out = java.io.ByteArrayOutputStream()
          java.util.zip.ZipOutputStream(out).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
            zip.write(SimulatorFixtures.binaryManifest("com.example.face", extra))
            zip.closeEntry()
            if (watchfaceXml) {
              zip.putNextEntry(java.util.zip.ZipEntry("res/raw/watchface.xml"))
              zip.write("<WatchFace/>".toByteArray())
              zip.closeEntry()
            }
          }
          return File(dir.toFile(), name).apply { writeBytes(out.toByteArray()) }
        }
        val byXml = face("xml.apk", "android.hardware.type.watch", watchfaceXml = true)
        val info = assertNotNull(SimulatorAppRegistry.inspectApk(byXml))
        assertEquals("com.example.face", info.packageName)
        assertTrue(info.watch)
        assertIs<Result.Ok>(registry.installApk("face", SimulatorDevice.WATCH, byXml))
        val byProperty =
          face("prop.apk", "com.google.wear.watchface.format.version", watchfaceXml = false)
        assertEquals("com.example.face", SimulatorAppRegistry.inspectApk(byProperty)?.packageName)
        val neither = face("none.apk", "android.hardware.type.watch", watchfaceXml = false)
        assertNull(SimulatorAppRegistry.inspectApk(neither))
      }

      test("an app without a launcher's activity, a car screen or a tile has no screen") {
        fun app(extra: String): File {
          val out = java.io.ByteArrayOutputStream()
          java.util.zip.ZipOutputStream(out).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
            zip.write(SimulatorFixtures.binaryManifest("com.example.app", extra))
            zip.closeEntry()
          }
          return File(dir.toFile(), "screen.apk").apply { writeBytes(out.toByteArray()) }
        }
        val screens =
          listOf(
            "android.intent.category.LAUNCHER",
            "android.intent.category.LEANBACK_LAUNCHER",
            "androidx.car.app.CarAppService",
            "androidx.wear.tiles.action.BIND_TILE_PROVIDER",
          )
        for (name in screens) assertFalse(SimulatorAppRegistry.hasNoScreen(app(name)), name)
        assertTrue(
          SimulatorAppRegistry.hasNoScreen(app("android.media.browse.MediaBrowserService")),
        )
        val unreadable = File(dir.toFile(), "unreadable.apk").apply { writeText("no zip") }
        assertFalse(SimulatorAppRegistry.hasNoScreen(unreadable), "that is for the start to say")
      }

      test("an APK's framework is read from its file names") {
        fun apk(name: String, vararg entries: String): File {
          val out = java.io.ByteArrayOutputStream()
          java.util.zip.ZipOutputStream(out).use { zip ->
            (listOf("AndroidManifest.xml") + entries).forEach {
              zip.putNextEntry(java.util.zip.ZipEntry(it))
              zip.write(byteArrayOf(0))
              zip.closeEntry()
            }
          }
          return File(dir.toFile(), name).apply { writeBytes(out.toByteArray()) }
        }
        fun of(vararg entries: String) =
          SimulatorAppRegistry.frameworkOf(
            apk("${entries.size}-${entries.hashCode()}.apk", *entries),
          )
        assertEquals(
          "flutter",
          of("classes.dex", "lib/x86_64/libflutter.so", "lib/x86_64/libapp.so"),
        )
        assertEquals("react-native", of("classes.dex", "lib/arm64-v8a/libreactnativejni.so"))
        assertEquals("react-native", of("classes.dex", "assets/index.android.bundle"))
        assertEquals("unity", of("classes.dex", "lib/arm64-v8a/libunity.so"))
        assertEquals("watch-face", of("res/raw/watchface.xml"))
        assertEquals(
          "compose",
          of("classes.dex", "META-INF/androidx.compose.runtime_runtime.version"),
        )
        assertEquals("views", of("classes.dex", "META-INF/androidx.appcompat_appcompat.version"))
        assertNull(SimulatorAppRegistry.frameworkOf(File(dir.toFile(), "missing.apk")))

        val installed =
          assertIs<Result.Ok>(
            registry.installApk("demo", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk()),
          )
        assertEquals(listOf("views"), registry.frameworks(installed.app))
      }

      test("an APK whose manifest inflates past the cap is not an APK") {
        // A highly compressed manifest would otherwise inflate into sim-web's heap.
        val manifest =
          SimulatorFixtures.binaryManifest("com.example.big", "android.intent.action.MAIN") +
            ByteArray(SimulatorAppRegistry.MAX_MANIFEST_BYTES)
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
          zip.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
          zip.write(manifest)
          zip.closeEntry()
          zip.putNextEntry(java.util.zip.ZipEntry("classes.dex"))
          zip.write("dex\n035\u0000".toByteArray())
          zip.closeEntry()
        }
        val big = File(dir.toFile(), "big.apk").apply { writeBytes(out.toByteArray()) }
        assertTrue(big.length() < 64 * 1024, "the fixture is small on disk: ${big.length()}")
        assertNull(SimulatorAppRegistry.inspectApk(big))
        val ok = File(dir.toFile(), "ok.apk").apply { writeBytes(SimulatorFixtures.phoneApk()) }
        assertEquals("com.example.phone", SimulatorAppRegistry.inspectApk(ok)?.packageName)
      }

      test("a replaced APK is kept until the next replacement") {
        registry.installApk("demo", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk("a.one"))
        val first = assertNotNull(registry.apkFile("demo", SimulatorDevice.PHONE))
        registry.installApk("demo", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk("a.two"))
        val second = assertNotNull(registry.apkFile("demo", SimulatorDevice.PHONE))
        assertTrue(first.isFile, "a session started on the first build keeps its file")
        registry.installApk("demo", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk("a.three"))
        assertTrue(!first.isFile && second.isFile)
      }

      test("an app's proxy is host and port, needs a network, and its CA a certificate") {
        fun config(
          proxy: String? = "127.0.0.1:1080",
          ca: String? = null,
          network: String = "wifi",
          hosts: List<String> = emptyList(),
        ) =
          registry.putConfig(
            "demo",
            SimulatorAppConfig(
              network = network,
              httpProxy = proxy,
              proxyCaPem = ca,
              allowHosts = hosts,
            ),
          )
        val pem = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n"
        assertIs<Result.Ok>(config())
        assertIs<Result.Ok>(config("mockserver:1080", ca = pem))
        assertIs<Result.Invalid>(config("mockserver"), "no port")
        assertIs<Result.Invalid>(config("http://mockserver:1080"), "no scheme")
        assertIs<Result.Invalid>(config(network = "offline"), "offline: no network")
        assertIs<Result.Invalid>(config(hosts = listOf("example.com")), "one way out")
        assertIs<Result.Invalid>(config(ca = "not a certificate"), "a PEM certificate")
        assertIs<Result.Invalid>(config(ca = pem + "-----BEGIN PRIVATE KEY-----"), "no private key")
      }

      test("an app that asks about hosts needs a network and no proxy of its own") {
        fun config(network: String = "wifi", proxy: String? = null) =
          registry.putConfig(
            "demo",
            SimulatorAppConfig(network = network, httpProxy = proxy, hostApproval = true),
          )
        assertIs<Result.Ok>(config())
        assertIs<Result.Invalid>(config(network = "offline"), "offline: no network")
        assertIs<Result.Invalid>(config(proxy = "mockserver:1080"), "one way out")
      }

      test("an app's hosts are names, a few of them, and need a network") {
        fun config(vararg hosts: String, network: String = "wifi") =
          registry.putConfig(
            "demo",
            SimulatorAppConfig(network = network, allowHosts = hosts.toList()),
          )
        assertIs<Result.Ok>(config("confetti-app.dev", "sessionize.com"))
        assertIs<Result.Invalid>(
          config("confetti-app.dev", network = "offline"),
          "offline: no network",
        )
        assertIs<Result.Invalid>(config("10.0.0.5"), "an address, not a name")
        assertIs<Result.Invalid>(config("*.example.com"), "no wildcards")
        assertIs<Result.Invalid>(config("example.com:443"), "no ports")
        assertIs<Result.Invalid>(config("Example.com"), "lower case")
        assertIs<Result.Invalid>(config("localhost"), "one label")
        assertIs<Result.Invalid>(config(*Array(21) { "h$it.example.com" }), "at most 20")
        assertIs<Result.Ok>(registry.putConfig("demo", SimulatorAppConfig()), "none is the default")
      }

      test("configs are validated") {
        for (login in listOf("", "-a", "a b", "*", "github:a", "a".repeat(40))) {
          val config = SimulatorAppConfig(adb = true, adbUsers = listOf(login))
          assertIs<Result.Invalid>(registry.putConfig("demo", config), login)
        }
        val many = SimulatorAppConfig(adbUsers = List(21) { "user$it" })
        assertIs<Result.Invalid>(registry.putConfig("demo", many))
        assertIs<Result.Invalid>(
          registry.putConfig("demo", SimulatorAppConfig(access = "everyone")),
        )
        assertIs<Result.Invalid>(registry.putConfig("demo", SimulatorAppConfig(memoryMb = 100)))
        assertIs<Result.Invalid>(registry.putConfig("demo", SimulatorAppConfig(memoryMb = 100_000)))
        assertIs<Result.Ok>(registry.putConfig("demo", SimulatorAppConfig(memoryMb = 3_072)))
        assertIs<Result.Invalid>(registry.putConfig("demo", SimulatorAppConfig(network = "lan")))
        assertIs<Result.Invalid>(
          registry.putConfig(
            "demo",
            SimulatorAppConfig(embed = SimulatorEmbedPolicy(enabled = true)),
          ),
        )
        assertIs<Result.Invalid>(
          registry.putConfig(
            "demo",
            SimulatorAppConfig(
              embed =
                SimulatorEmbedPolicy(enabled = true, origins = listOf("https://*.example.com")),
            ),
          ),
        )
        assertIs<Result.Invalid>(
          registry.putConfig(
            "demo",
            SimulatorAppConfig(
              embed =
                SimulatorEmbedPolicy(enabled = true, origins = listOf("https://example.com/docs")),
            ),
          ),
        )
        val ok =
          assertIs<Result.Ok>(
            registry.putConfig(
              "demo",
              SimulatorAppConfig(
                label = "Demo",
                embed =
                  SimulatorEmbedPolicy(
                    enabled = true,
                    origins = listOf("https://docs.example.com", "http://localhost:3000"),
                  ),
              ),
            ),
          )
        assertEquals(emptyList(), ok.app.modes, "configured but no APK yet")
      }

      test("delete removes everything") {
        registry.installApk("demo", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk())
        assertIs<Result.Ok>(registry.delete("demo"))
        assertTrue(!File(dir.toFile(), "demo").exists())
        assertEquals(Result.NotFound, registry.delete("demo"))
      }

      test("additional form-factor APKs expose their modes and release assets") {
        for (device in
          listOf(
            SimulatorDevice.TV,
            SimulatorDevice.GLIMMER,
            SimulatorDevice.XR,
            SimulatorDevice.QUEST,
            SimulatorDevice.CAR,
          )) {
          val ok =
            assertIs<Result.Ok>(
              registry.installApk(
                "ha",
                device,
                SimulatorFixtures.phoneApk("com.example.${device.id}"),
              ),
            )
          assertTrue(device.id in ok.app.modes, "${device.id} in ${ok.app.modes}")
          assertIs<Result.Invalid>(
            registry.installApk("ha", device, SimulatorFixtures.watchApk()),
            "Wear APK is refused on ${device.id}",
          )
        }
        val release =
          SimulatorReleaseSource(
            repository = "acme/ha",
            tvAsset = "ha-tv-{tag}.apk",
            glimmerAsset = "ha-glasses-{tag}.apk",
            questAsset = "ha-quest-{tag}.apk",
          )
        assertNull(release.problem())
        assertEquals(
          mapOf(
            SimulatorDevice.TV to "ha-tv-{tag}.apk",
            SimulatorDevice.GLIMMER to "ha-glasses-{tag}.apk",
            SimulatorDevice.QUEST to "ha-quest-{tag}.apk",
          ),
          release.assets(),
        )
      }
    }
}

private class SimulatorAppRegistryFixture {
  val dir: Path = createTempDirectory()

  val registry by lazy { SimulatorAppRegistry(dir.toFile(), clock = { 1_000 }, onLog = {}) }
}
