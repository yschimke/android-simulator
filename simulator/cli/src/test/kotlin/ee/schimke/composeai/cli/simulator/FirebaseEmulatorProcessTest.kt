package ee.schimke.composeai.cli.simulator

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirebaseEmulatorProcessTest {

  @Test
  fun parsesFirebaseJsonAndFirebaserc() {
    val dir = Files.createTempDirectory("firebase-emu-test").toFile()
    try {
      val firebaseJson =
        File(dir, "firebase.json").apply {
          writeText(
            """
            {
              "emulators": {
                "hub": { "host": "0.0.0.0", "port": 4455 },
                "auth": { "port": 9099 },
                "firestore": { "port": 8080 }
              }
            }
            """
              .trimIndent(),
          )
        }
      File(dir, ".firebaserc").writeText("""{"projects":{"default":"my-rc-project"}}""")

      assertEquals(
        firebaseJson.absoluteFile,
        FirebaseEmulatorProcess.resolveFirebaseJsonFile(dir.path),
      )
      assertEquals(
        firebaseJson.absoluteFile,
        FirebaseEmulatorProcess.resolveFirebaseJsonFile(firebaseJson.path),
      )
      assertNull(FirebaseEmulatorProcess.resolveFirebaseJsonFile("auto"))
      assertNull(FirebaseEmulatorProcess.resolveFirebaseJsonFile("auth=9099,firestore=8080"))

      val parsed = FirebaseEmulatorProcess.parseFirebaseJson(firebaseJson)
      assertEquals("127.0.0.1", parsed.hubHost)
      assertEquals(4455, parsed.hubPort)
      assertEquals(setOf("auth", "firestore"), parsed.configuredServices)
      assertEquals(
        "my-rc-project",
        FirebaseEmulatorProcess.readDefaultProjectFromFirebaserc(firebaseJson),
      )

      val cmd = FirebaseEmulatorProcess.buildStartCommand("firebase", firebaseJson, "demo-test")
      assertEquals(
        listOf(
          "firebase",
          "emulators:start",
          "--config",
          firebaseJson.absolutePath,
          "--project",
          "demo-test",
        ),
        cmd,
      )
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun reusesAlreadyRunningEmulatorHubWithoutSpawningProcess() {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/emulators") { exchange ->
      val body =
        """{"auth":{"host":"127.0.0.1","port":9099},"firestore":{"host":"127.0.0.1","port":8080}}"""
          .toByteArray(StandardCharsets.UTF_8)
      exchange.sendResponseHeaders(200, body.size.toLong())
      exchange.responseBody.write(body)
      exchange.close()
    }
    server.start()
    val dir = Files.createTempDirectory("firebase-hub-reuse").toFile()
    try {
      val port = server.address.port
      val firebaseJson =
        File(dir, "firebase.json").apply {
          writeText("""{"emulators":{"hub":{"port":$port},"auth":{"port":9099}}}""")
        }
      // Passing a non-existent binary proves resolve() reused the running Hub without spawning!
      FirebaseEmulatorProcess.resolve(
          spec = firebaseJson.absolutePath,
          projectId = null,
          firebaseBinary = "/nonexistent/firebase-binary",
        )
        .use { resolved ->
          assertNull(resolved.projectId)
          assertTrue(!resolved.emulatorSpec.contains("\"projectId\""))
          assertTrue(resolved.emulatorSpec.contains("\"auth\""))
          assertTrue(resolved.emulatorSpec.contains("9099"))
          assertTrue(resolved.emulatorSpec.contains("\"firestore\""))
        }
    } finally {
      server.stop(0)
      dir.deleteRecursively()
    }
  }

  @Test
  fun parsesBareServiceSpecsAndFallsBackToNpx() {
    assertEquals(setOf("auth"), FirebaseEmulatorProcess.parseBareServices("auth"))
    assertEquals(
      setOf("auth", "firestore"),
      FirebaseEmulatorProcess.parseBareServices("auth, firestore"),
    )
    assertEquals(setOf("database"), FirebaseEmulatorProcess.parseBareServices("rtdb"))
    assertNull(FirebaseEmulatorProcess.parseBareServices("auto"))
    assertNull(FirebaseEmulatorProcess.parseBareServices("auth=9099"))
    assertNull(FirebaseEmulatorProcess.parseBareServices("firebase.json"))
    assertNull(FirebaseEmulatorProcess.parseBareServices("auth,unknown"))

    val dir = Files.createTempDirectory("firebase-path-test").toFile()
    try {
      val npxOnly = File(dir, "npx-only").apply { mkdirs() }
      File(npxOnly, "npx").apply {
        writeText("#!/bin/sh\n")
        setExecutable(true)
      }
      assertEquals(
        listOf("npx", "--yes", "firebase-tools"),
        FirebaseEmulatorProcess.findFirebaseCommand(pathEnv = npxOnly.path, isWindows = false),
      )

      val withFirebase = File(dir, "with-firebase").apply { mkdirs() }
      File(withFirebase, "firebase").apply {
        writeText("#!/bin/sh\n")
        setExecutable(true)
      }
      assertEquals(
        listOf("firebase"),
        FirebaseEmulatorProcess.findFirebaseCommand(
          pathEnv = "${withFirebase.path}${File.pathSeparator}${npxOnly.path}",
          isWindows = false,
        ),
      )

      assertEquals(
        listOf("firebase"),
        FirebaseEmulatorProcess.findFirebaseCommand(pathEnv = "", isWindows = false),
      )

      val cfg = File(dir, "firebase.json")
      assertEquals(
        listOf(
          "npx",
          "--yes",
          "firebase-tools",
          "emulators:start",
          "--only",
          "auth,firestore",
          "--config",
          cfg.absolutePath,
          "--project",
          "my-proj",
        ),
        FirebaseEmulatorProcess.buildStartCommand(
          firebaseCommand = listOf("npx", "--yes", "firebase-tools"),
          configFile = cfg,
          projectId = "my-proj",
          onlyServices = linkedSetOf("auth", "firestore"),
        ),
      )
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun infersProjectIdFromApkResourcesArsc() {
    val dir = Files.createTempDirectory("firebase-apk-arsc").toFile()
    try {
      val apk = File(dir, "app.apk")
      java.util.zip.ZipOutputStream(apk.outputStream()).use { zout ->
        zout.putNextEntry(java.util.zip.ZipEntry("resources.arsc"))
        zout.write(buildStringResourceArsc("project_id", "confetti-test-123"))
        zout.closeEntry()
      }
      assertEquals("confetti-test-123", FirebaseEmulatorProcess.inferProjectIdFromApk(apk))
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun bareAuthSpecGeneratesTempFirebaseJsonAndStartsEmulator() {
    val dir = Files.createTempDirectory("firebase-bare-auth").toFile()
    val capturedArgs = File(dir, "args.txt")
    val fakeFirebase =
      File(dir, "fake_firebase.py").apply {
        writeText(
          """
          import http.server, json, sys, pathlib

          args = sys.argv[1:]
          pathlib.Path(${"\"\"\""}${capturedArgs.absolutePath}${"\"\"\""}).write_text("\n".join(args))
          cfg_path = args[args.index("--config") + 1]
          cfg = json.loads(pathlib.Path(cfg_path).read_text())
          hub_port = cfg["emulators"]["hub"]["port"]
          auth_port = cfg["emulators"]["auth"]["port"]

          class Handler(http.server.BaseHTTPRequestHandler):
              def do_GET(self):
                  body = json.dumps({"auth": {"host": "127.0.0.1", "port": auth_port}}).encode()
                  self.send_response(200)
                  self.end_headers()
                  self.wfile.write(body)
              def log_message(self, *a):
                  pass

          http.server.HTTPServer(("127.0.0.1", hub_port), Handler).serve_forever()
          """
            .trimIndent(),
        )
      }
    try {
      var generatedConfigPath: File? = null
      FirebaseEmulatorProcess.resolve(
          spec = "auth",
          projectId = null,
          firebaseCommand = listOf("python3", "-u", fakeFirebase.absolutePath),
          inferredProjectId = "confetti-test-123",
        )
        .use { resolved ->
          assertEquals("confetti-test-123", resolved.projectId)
          assertTrue(resolved.emulatorSpec.contains("\"projectId\":\"confetti-test-123\""))
          assertTrue(resolved.emulatorSpec.contains("\"auth\""))
          val args = capturedArgs.readLines()
          assertTrue("--only" in args && args[args.indexOf("--only") + 1] == "auth")
          assertTrue(
            "--project" in args && args[args.indexOf("--project") + 1] == "confetti-test-123",
          )
          val configFile = File(args[args.indexOf("--config") + 1])
          assertTrue(configFile.isFile)
          generatedConfigPath = configFile
        }
      assertTrue(generatedConfigPath != null && !generatedConfigPath.exists())
    } finally {
      dir.deleteRecursively()
    }
  }

  private fun buildStringResourceArsc(name: String, value: String): ByteArray {
    fun utf8Pool(strings: List<String>): ByteArray {
      val headerSize = 28
      val offsets = IntArray(strings.size)
      val data = java.io.ByteArrayOutputStream()
      for ((idx, s) in strings.withIndex()) {
        offsets[idx] = data.size()
        val utf8 = s.toByteArray(StandardCharsets.UTF_8)
        data.write(s.length)
        data.write(utf8.size)
        data.write(utf8)
        data.write(0)
      }
      while (data.size() % 4 != 0) data.write(0)
      val stringsStart = headerSize + strings.size * 4
      val totalSize = stringsStart + data.size()
      val buf = java.nio.ByteBuffer.allocate(totalSize).order(java.nio.ByteOrder.LITTLE_ENDIAN)
      buf.putShort(0x0001.toShort())
      buf.putShort(headerSize.toShort())
      buf.putInt(totalSize)
      buf.putInt(strings.size)
      buf.putInt(0)
      buf.putInt(0x00000100) // UTF8_FLAG
      buf.putInt(stringsStart)
      buf.putInt(0)
      for (o in offsets) buf.putInt(o)
      buf.put(data.toByteArray())
      return buf.array()
    }

    val globalPool = utf8Pool(listOf(value))
    val typePool = utf8Pool(listOf("string"))
    val keyPool = utf8Pool(listOf(name))

    val typeHeaderSize = 84
    val entriesStart = typeHeaderSize + 4
    val typeTotal = entriesStart + 16
    val typeChunk =
      java.nio.ByteBuffer.allocate(typeTotal).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
        putShort(0x0201.toShort())
        putShort(typeHeaderSize.toShort())
        putInt(typeTotal)
        put(1.toByte()) // typeId = 1 (string)
        put(0.toByte())
        putShort(0)
        putInt(1) // entryCount
        putInt(entriesStart)
        putInt(64) // ResTable_config size
        position(typeHeaderSize)
        putInt(0) // entry 0 offset
        position(entriesStart)
        putShort(8.toShort()) // entrySize
        putShort(0.toShort()) // flags
        putInt(0) // keyIdx = 0 ("project_id")
        putShort(8.toShort()) // Res_value size
        put(0.toByte())
        put(0x03.toByte()) // TYPE_STRING
        putInt(0) // global string index 0
      }

    val pkgHeaderSize = 288
    val typeStringsOffset = pkgHeaderSize
    val keyStringsOffset = typeStringsOffset + typePool.size
    val pkgBody =
      java.io.ByteArrayOutputStream().apply {
        write(typePool)
        write(keyPool)
        write(typeChunk.array())
      }
    val pkgTotal = pkgHeaderSize + pkgBody.size()
    val pkgBuf =
      java.nio.ByteBuffer.allocate(pkgTotal).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
        putShort(0x0200.toShort())
        putShort(pkgHeaderSize.toShort())
        putInt(pkgTotal)
        putInt(0x7f)
        position(268)
        putInt(typeStringsOffset)
        putInt(1)
        putInt(keyStringsOffset)
        putInt(1)
        position(pkgHeaderSize)
        put(pkgBody.toByteArray())
      }

    val tableTotal = 12 + globalPool.size + pkgTotal
    return java.nio.ByteBuffer.allocate(tableTotal)
      .order(java.nio.ByteOrder.LITTLE_ENDIAN)
      .apply {
        putShort(0x0002.toShort())
        putShort(12.toShort())
        putInt(tableTotal)
        putInt(1)
        put(globalPool)
        put(pkgBuf.array())
      }
      .array()
  }
}
