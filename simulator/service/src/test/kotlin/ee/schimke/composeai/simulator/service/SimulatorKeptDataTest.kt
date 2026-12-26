package ee.schimke.composeai.simulator.service

import com.android.apksig.ApkSigner
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.service.SimulatorKeptData.Build
import ee.schimke.composeai.simulator.service.SimulatorKeptData.Opened
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Whose kept app data is given to what, and when it goes. */
val SimulatorKeptDataTest by testSuite {
  testFixture { SimulatorKeptDataFixture() } closeWith
    {
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("an account gets its own data back, and nobody else's") {
        val store = store()
        assertTrue(store.keep("github:1", data = "one"))
        store.keep("github:2", data = "two")
        assertEquals("one", store.phone("github:1"))
        assertEquals("two", store.phone("github:2"))
        assertNull(store.phone("github:3"))
        assertNull(store.phone("github:1", app = "other"))
        // Across a restart, and names that would walk out of the directory are only names.
        assertEquals("one", store().phone("github:1"))
        store.keep("../../x", app = "../y", data = "odd")
        assertEquals("odd", store.phone("../../x", app = "../y"))
        assertEquals(3, root.listFiles()!!.size)
      }

      test("a build signed with another key, or by nobody, is refused and leaves what is kept") {
        val store = store()
        store.keep("github:1")
        assertEquals("signed in", store.phone("github:1", build = build("v2 by acme")))
        assertEquals("refused", store.phone("github:1", build = build("v2 by mallory")))
        assertEquals("refused", store.phone("github:1", build = build("v2")))
        assertEquals("refused", store.phone("github:1", build = build("v1 by acme", "com.other")))
        assertEquals("signed in", store.phone("github:1"))
        // An unsigned build's data is for that very build.
        store.keep("github:2", build = build("unsigned"))
        assertEquals("signed in", store.phone("github:2", build = build("unsigned")))
        assertEquals("refused", store.phone("github:2", build = build("unsigned too")))
      }

      test("a pair's data is given whole or not at all") {
        val store = store()
        val phone = build("v1 by acme")
        val watch = build("w1 by acme")
        val both =
          mapOf(
            SimulatorDevice.PHONE to (phone to "p".toByteArray()),
            SimulatorDevice.WATCH to (watch to "w".toByteArray()),
          )
        store.save("github:1", "demo", both) { true }
        fun open(watch: Build) =
          store.open(
            "github:1",
            "demo",
            mapOf(SimulatorDevice.PHONE to phone, SimulatorDevice.WATCH to watch),
          )
        assertContentEquals(
          "w".toByteArray(),
          assertIs<Opened.Data>(open(watch)).zips[SimulatorDevice.WATCH],
        )
        assertEquals(Opened.Refused, open(build("w2 by mallory")))
        // A session of the phone alone replaces the phone's, and the watch's stays.
        store.keep("github:1", data = "p2")
        val zips = assertIs<Opened.Data>(open(watch)).zips.mapValues { it.value.decodeToString() }
        assertEquals(mapOf(SimulatorDevice.PHONE to "p2", SimulatorDevice.WATCH to "w"), zips)
      }

      test("it goes when forgotten, and a session told to forget puts nothing back") {
        val store = store()
        store.keep("github:1")
        store.keep("github:1", app = "other")
        assertTrue(store.forget("github:1", "demo"))
        assertFalse(store.forget("github:1", "demo"))
        assertNull(store.phone("github:1"))
        assertEquals(listOf("other"), store.list("github:1").map { it.appId })
        val late = mapOf(SimulatorDevice.PHONE to (build("v1 by acme") to "late".toByteArray()))
        assertFalse(store.save("github:1", "demo", late) { false })
        assertNull(store.phone("github:1"))
        store.forget("github:1", "other")
        assertEquals(0, root.walk().count { it.isFile }, "nothing is left on disk")
      }

      test("it goes after days unused, and using it keeps it") {
        val store = store(SimulatorKeptData.Policy(days = 2))
        val day = TimeUnit.DAYS.toMillis(1)
        store.keep("github:1")
        store.keep("github:2")
        now.addAndGet(day + day / 2)
        assertNotNull(store.phone("github:1"))
        now.addAndGet(day)
        assertNull(store.phone("github:2"), "expired, swept or not")
        assertEquals(emptyList(), store.list("github:2"))
        store.sweep()
        assertEquals(1, root.listFiles()!!.size)
        assertNotNull(store.phone("github:1"))
      }

      test("past the limits, the least recently used go") {
        val store = store(SimulatorKeptData.Policy(maxBytes = 25, maxAppsPerPerson = 2))
        for (app in listOf("a", "b", "c")) {
          now.addAndGet(1000)
          store.keep("github:1", app = app, data = "x")
        }
        assertEquals(setOf("b", "c"), store.list("github:1").map { it.appId }.toSet())
        now.addAndGet(1000)
        store.keep("github:2", data = "x".repeat(24))
        assertEquals(listOf("c"), store.list("github:1").map { it.appId })
        assertNotNull(store.phone("github:2"))
      }

      test(
        "a save that takes the app over the limit, other devices counted, leaves what was kept",
      ) {
        val store = store(SimulatorKeptData.Policy(maxBytes = 10))
        store.keep("github:1", data = "x".repeat(6))
        val watch = mapOf(SimulatorDevice.WATCH to (build("w1 by acme") to ByteArray(6)))
        assertFailsWith<java.io.IOException> { store.save("github:1", "demo", watch) }
        assertEquals(6, store.list("github:1").single().bytes)
        assertEquals("x".repeat(6), store.phone("github:1"))
      }

      test("a pair keeps no more than its next session can be sent") {
        val store = store()
        fun pair(mb: Int) =
          mapOf(
            SimulatorDevice.PHONE to (build("v1 by acme") to ByteArray(mb * 1024 * 1024)),
            SimulatorDevice.WATCH to (build("w1 by acme") to ByteArray(mb * 1024 * 1024)),
          )
        store.save("github:1", "demo", pair(5))
        assertFailsWith<SimulatorKeptData.TooLargeException> {
          store.save("github:1", "demo", pair(7))
        }
        assertEquals(10L * 1024 * 1024, store.list("github:1").single().bytes)
        val inBase64 = SimulatorKeptData.MAX_ENTRY_BYTES * 4 / 3
        assertTrue(inBase64 + 1024 * 1024 < RunnerWire.MAX_FRAME)
      }

      test("only the service's user reads it, and a save replaces the last") {
        val store = store()
        store.keep("github:1", data = "first")
        store.keep("github:1", data = "second")
        val files = root.walk().filter { it.isFile }.toList()
        assertEquals(2, files.size, "$files")
        for (file in files) assertEquals("rw-------", modeOf(file))
        for (d in root.walk().filter { it.isDirectory }) assertEquals("rwx------", modeOf(d))
        assertTrue(files.none { "github" in it.path }, "$files")
      }

      test("a signature counts only when the APK still matches it") {
        val acme = sign(key("acme"))
        assertEquals(1, SimulatorKeptData.verifiedSigners(acme)!!.size)
        assertEquals(64, SimulatorKeptData.verifiedSigners(acme)!!.single().length)
        val other = SimulatorKeptData.verifiedSigners(sign(key("other")))
        assertTrue(other != null && other != SimulatorKeptData.verifiedSigners(acme))
        assertNull(SimulatorKeptData.verifiedSigners(unsigned()))
        assertNull(SimulatorKeptData.verifiedSigners(File(dir.toFile(), "none.apk")))
        // The certificate is still named in it, but it is no longer what acme signed.
        val bytes = acme.readBytes()
        val index = String(bytes, Charsets.ISO_8859_1).indexOf("the app's code")
        assertTrue(index >= 0)
        bytes[index] = 'T'.code.toByte()
        val tampered = File(dir.toFile(), "tampered.apk").apply { writeBytes(bytes) }
        assertNull(SimulatorKeptData.verifiedSigners(tampered))
      }
    }
}

private class SimulatorKeptDataFixture {
  val dir: Path = createTempDirectory()

  val now = AtomicLong(1_000_000)

  val root by lazy { File(dir.toFile(), "kept") }

  /** Signers by APK content: `v1 by acme` is signed by `acme`; an APK naming none is unsigned. */
  fun store(policy: SimulatorKeptData.Policy = SimulatorKeptData.Policy()) =
    SimulatorKeptData(
      root,
      policy,
      now::get,
      signersOf = { apk ->
        apk.readText().substringAfter(" by ", "").takeIf { it.isNotEmpty() }?.let { setOf(it) }
      },
      onLog = {},
    )

  fun build(content: String, pkg: String = "com.example"): Build =
    Build(pkg, Files.createTempFile(dir, "app", ".apk").toFile().apply { writeText(content) })

  fun SimulatorKeptData.keep(
    account: String,
    app: String = "demo",
    build: Build = build("v1 by acme"),
    data: String = "signed in",
  ) = save(account, app, mapOf(SimulatorDevice.PHONE to (build to data.toByteArray()))) { true }

  fun SimulatorKeptData.phone(
    account: String,
    app: String = "demo",
    build: Build = build("v1 by acme"),
  ): String? =
    when (val opened = open(account, app, mapOf(SimulatorDevice.PHONE to build))) {
      is Opened.Data -> opened.zips.getValue(SimulatorDevice.PHONE).decodeToString()
      Opened.Refused -> "refused"
      Opened.Empty -> null
    }

  fun modeOf(file: File) =
    PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))

  fun unsigned(): File {
    val file = Files.createTempFile(dir, "unsigned", ".apk").toFile()
    val code = "the app's code".toByteArray()
    java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
      val entry =
        java.util.zip.ZipEntry("classes.dex").apply {
          method = java.util.zip.ZipEntry.STORED
          size = code.size.toLong()
          crc = java.util.zip.CRC32().apply { update(code) }.value
        }
      zip.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
      zip.write(SimulatorFixtures.binaryManifest("com.example", "android.intent.action.MAIN"))
      zip.closeEntry()
      zip.putNextEntry(entry)
      zip.write(code)
      zip.closeEntry()
    }
    return file
  }

  fun sign(key: Pair<PrivateKey, X509Certificate>): File {
    val out = Files.createTempFile(dir, "signed", ".apk").toFile()
    val signer = ApkSigner.SignerConfig.Builder("key", key.first, listOf(key.second)).build()
    ApkSigner.Builder(listOf(signer))
      .setInputApk(unsigned())
      .setOutputApk(out)
      .setMinSdkVersion(28)
      .setV1SigningEnabled(false)
      .setV2SigningEnabled(true)
      .setV3SigningEnabled(true)
      .setV4SigningEnabled(false)
      .build()
      .sign()
    return out
  }

  /** A fresh key and self-signed certificate, from the JDK's keytool. */
  fun key(name: String): Pair<PrivateKey, X509Certificate> {
    val file = File(dir.toFile(), "$name.p12")
    val keytool = File(System.getProperty("java.home"), "bin/keytool").path
    val made =
      ProcessBuilder(
          listOf(keytool, "-genkeypair", "-alias", "key", "-keyalg", "EC", "-dname", "CN=$name") +
            listOf("-storetype", "PKCS12", "-storepass", "password", "-keystore", file.path),
        )
        .redirectErrorStream(true)
        .redirectOutput(File(dir.toFile(), "$name.log"))
        .start()
        .waitFor()
    check(made == 0) { File(dir.toFile(), "$name.log").readText() }
    val password = "password".toCharArray()
    val store = KeyStore.getInstance("PKCS12")
    file.inputStream().use { store.load(it, password) }
    return store.getKey("key", password) as PrivateKey to
      store.getCertificate("key") as X509Certificate
  }
}
