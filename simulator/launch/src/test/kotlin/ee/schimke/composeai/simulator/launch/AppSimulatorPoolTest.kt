package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.rules.TemporaryFolder

val AppSimulatorPoolTest by testSuite {
  testFixture { AppSimulatorPoolFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("a pooled JVM starts with its key's device and level and no app") {
        val key = AppSimulatorPool.Key(AppSimulatorDevice.WATCH, sdk = 37, webview = "none")
        val command =
          AppSimulatorLauncher.pooledCommand(
            environment,
            key,
            robolectricProperties = mapOf("robolectric.offline" to "true"),
            jailProperties = mapOf("java.io.tmpdir" to "/jail/tmp"),
            physicalMemoryBytes = 16L shl 30,
          )
        assertEquals(SimulatorJvm.LAUNCH_MAIN, command.last(), "no APK, no classes")
        val props = properties(command)
        assertEquals("true", props[SimulatorJvm.PROPERTY_POOLED])
        assertEquals("37", props["robolectric.deviceconfig.sdk"])
        assertEquals("wear", props[SimulatorJvm.PROPERTY_FORM_FACTOR])
        assertEquals("none", props[SimulatorJvm.PROPERTY_WEBVIEW])
        assertEquals("stdio", props[SimulatorJvm.PROPERTY_CONTROL])
        assertEquals("true", props["robolectric.offline"])
        assertEquals("/jail/tmp", props["java.io.tmpdir"])
        assertEquals("true", props["composeai.simulator.singleShadowMap"])
        assertTrue("-Xmx2048m" in command)
      }

      test("pooledBindLine forwards prebuilt slot dexCacheDir for lazy API 37 launches") {
        val apk = File("/apps/phone.apk")
        val slotApk = File("/jail/slot/app.apk")
        val slotDexCache = File("/jail/slot/dex-cache")
        val line =
          AppSimulatorLauncher.pooledBindLine(
            environment = environment,
            launch = AppSimulatorLaunch(mapOf(AppSimulatorDevice.PHONE to apk)),
            device = AppSimulatorDevice.PHONE,
            apk = apk,
            classes = apk,
            apkIn = slotApk,
            classesIn = null,
            robolectricProperties = emptyMap(),
            extraDeviceProperties = emptyMap(),
            libraryPath = emptyList(),
            dexCacheDir = slotDexCache,
          )
        val bind = Json.parseToJsonElement(line).jsonObject["bind"]!!.jsonObject
        val props = bind["properties"]!!.jsonObject
        assertEquals(
          "apksim",
          (props["composeai.simulator.dexTranslator"] as? JsonPrimitive)?.content,
        )
        assertEquals(
          slotDexCache.path,
          (props["composeai.simulator.dexTranslator.cacheDir"] as? JsonPrimitive)?.content,
        )
        val pairedLine =
          AppSimulatorLauncher.pooledBindLine(
            environment = environment,
            launch =
              AppSimulatorLaunch(
                mapOf(
                  AppSimulatorDevice.PHONE to apk,
                  AppSimulatorDevice.WATCH to File("/apps/watch.apk"),
                ),
                deferred = setOf(AppSimulatorDevice.WATCH),
              ),
            device = AppSimulatorDevice.PHONE,
            apk = apk,
            classes = apk,
            apkIn = slotApk,
            classesIn = null,
            robolectricProperties = emptyMap(),
            extraDeviceProperties = emptyMap(),
            libraryPath = emptyList(),
            dexCacheDir = slotDexCache,
            hubAddress = "/jail/share/dl.sock",
          )
        val pairedProps =
          Json.parseToJsonElement(pairedLine)
            .jsonObject["bind"]!!
            .jsonObject["properties"]!!
            .jsonObject
        for ((k, v) in SimulatorJvm.dataLayerProperties("/jail/share/dl.sock", "phone")) {
          assertEquals(v, (pairedProps[k] as? JsonPrimitive)?.content, "expected $k=$v")
        }
      }

      test(
        "a launch's key is what its JVM reads before its app, and its own properties may not move it",
      ) {
        val launch =
          AppSimulatorLaunch(
            mapOf(AppSimulatorDevice.PHONE to File("/apps/phone.apk")),
            setups = mapOf(AppSimulatorDevice.PHONE to AppSimulatorDeviceSetup(sdk = 35)),
            maxHeap = "1g",
          )
        assertEquals(
          AppSimulatorPool.Key(AppSimulatorDevice.PHONE, sdk = 35, maxHeap = "1g"),
          AppSimulatorLauncher.poolKey(launch, AppSimulatorDevice.PHONE),
        )
        assertEquals(
          AppSimulatorPool.Key(AppSimulatorDevice.PHONE),
          AppSimulatorLauncher.poolKey(
            AppSimulatorLaunch(mapOf(AppSimulatorDevice.PHONE to File("/apps/phone.apk"))),
            AppSimulatorDevice.PHONE,
          ),
          "the default level",
        )
        assertTrue(AppSimulatorLauncher.fixedWhenPooled("robolectric.offline"))
        assertTrue(AppSimulatorLauncher.fixedWhenPooled(SimulatorJvm.PROPERTY_FORM_FACTOR))
        assertTrue(AppSimulatorLauncher.fixedWhenPooled(SimulatorJvm.PROPERTY_DISABLE_PLUGINS))
        assertTrue(AppSimulatorLauncher.fixedWhenPooled("composeai.simulator.singleShadowMap"))
        assertFalse(AppSimulatorLauncher.fixedWhenPooled(SimulatorJvm.PROPERTY_LOCATION))
        assertFalse(AppSimulatorLauncher.fixedWhenPooled(SimulatorJvm.PROPERTY_QUALIFIERS))
      }

      test("pruneApksimPacks enforces keepApks and maxBytes while preserving the current entry") {
        val root = tmp.newFolder("apksim-packs")
        fun entry(name: String, mtime: Long, bytes: Int): Pair<File, File> {
          val apkDir = File(root, name).apply { mkdirs() }
          val stampDir = File(apkDir, "stamp1").apply { mkdirs() }
          File(stampDir, "a.pack").writeBytes(ByteArray(bytes))
          apkDir.setLastModified(mtime)
          return apkDir to stampDir
        }
        val (oldApk, _) = entry("old", 1_000L, 100)
        val (midApk, _) = entry("mid", 2_000L, 100)
        val (newApk, newStamp) = entry("new", 3_000L, 100)
        val staleStamp = File(newApk, "old-stamp").apply { mkdirs() }

        AppSimulatorLauncher.pruneApksimPacks(
          packsRoot = root,
          keepApks = 2,
          maxBytes = 250,
          keepApkDir = newApk,
          keepStampDir = newStamp,
        )
        assertFalse(oldApk.exists(), "oldest entry past keepApks should be pruned")
        assertTrue(midApk.exists(), "second newest entry within limits should stay")
        assertTrue(newApk.exists(), "current entry should stay")
        assertFalse(staleStamp.exists(), "superseded stamp in current entry should be pruned")
      }

      test("slot files are links to the host's, and a tree leaves its symbolic links out") {
        val source = tmp.newFolder("restore")
        File(source, "shared_prefs").mkdirs()
        File(source, "shared_prefs/a.xml").writeText("<map/>")
        val secret = tmp.newFile("secret").apply { writeText("host") }
        Files.createSymbolicLink(File(source, "link").toPath(), secret.toPath())
        val slot = tmp.newFolder("slot")
        val copied = SlotFiles.linkTree(source, File(slot, "restore"))
        assertEquals("<map/>", File(copied, "shared_prefs/a.xml").readText())
        assertFalse(File(copied, "link").exists(), "a link is never followed into the slot")

        val jar = tmp.newFile("classes.jar").apply { writeText("classes") }
        val linked = SlotFiles.link(jar, File(slot, "classes.jar"))
        assertEquals(
          Files.getAttribute(jar.toPath(), "unix:ino"),
          Files.getAttribute(linked.toPath(), "unix:ino"),
          "a hard link on one file system",
        )

        val apks = tmp.newFolder("apks")
        Files.createSymbolicLink(
          File(apks, "app.apk").toPath(),
          apks.toPath().relativize(jar.toPath()),
        )
        val viaLink = SlotFiles.link(File(apks, "app.apk"), File(slot, "app.apk"))
        assertFalse(Files.isSymbolicLink(viaLink.toPath()), "a symbolic link is resolved first")
        assertEquals("classes", viaLink.readText())
      }

      test("a pooled jail's network is the launch's, set up when its app is bound") {
        val sandbox = AppSimulatorSandbox(Bubblewrap(), tmp.newFolder("work"))
        sandbox.pooledSimulator().use { jail ->
          val slot = assertNotNull(jail.slot)
          assertTrue(slot.isDirectory)
          assertFalse(
            slot.startsWith(jail.dir),
            "the slot is not in the directory the app may write",
          )
          assertNull(
            jail.properties[SimulatorJvm.PROPERTY_PROXY_SOCKET],
            "no network before the bind",
          )
          val network =
            jail.bindNetwork(AppSimulatorNetwork.Proxy(allowHosts = setOf("example.com")))
          val socket = File(assertNotNull(network[SimulatorJvm.PROPERTY_PROXY_SOCKET]))
          assertTrue(socket.startsWith(jail.dir))
          assertTrue(socket.exists(), "the proxy listens")
        }
        sandbox.simulator().use { jail -> assertNull(jail.slot, "a launch's own jail has none") }
      }

      test("a jail's proxy asks the network's approvals about a host off its list") {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val approvals =
          ee.schimke.composeai.simulator.launch.sandbox.HostApprovals(
            onRequest = { asked += it.host },
            waitMs = 1,
          )
        val sandbox = AppSimulatorSandbox(Bubblewrap(), tmp.newFolder("work"))
        sandbox.pooledSimulator().use { jail ->
          val network =
            jail.bindNetwork(AppSimulatorNetwork.Proxy(anyHost = true, approvals = approvals))
          val socket = File(assertNotNull(network[SimulatorJvm.PROPERTY_PROXY_SOCKET]))
          java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX).use { channel
            ->
            channel.connect(java.net.UnixDomainSocketAddress.of(socket.toPath()))
            val output = java.nio.channels.Channels.newOutputStream(channel)
            output.write("CONNECT api.example.test:443 HTTP/1.1\r\n\r\n".toByteArray())
            val reply =
              java.nio.channels.Channels.newInputStream(channel).bufferedReader().readLine()
            // Asked, unanswered: refused, not let through as anyHost alone would.
            assertTrue(reply.startsWith("HTTP/1.1 403"), reply)
          }
          assertEquals(listOf("api.example.test"), asked.toList())
        }
      }

      test(
        "a jailed JVM reads what is linked into its slot after it started, and cannot write it",
      ) {
        assumeTrue(Bubblewrap.probe() == null, "needs bubblewrap")
        val source = tmp.newFolder("app").resolve("Slot.java")
        source.writeText(SLOT_READER)
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val sandbox = AppSimulatorSandbox(Bubblewrap(), tmp.newFolder("work"))
        sandbox.pooledSimulator().use { jail ->
          val slot = assertNotNull(jail.slot)
          val process =
            ProcessBuilder(
                jail.wrap(
                  listOf(java, source.absolutePath),
                  reads = setOfNotNull(SandboxPolicy.jdkOf(File(java)), source),
                ),
              )
              .redirectErrorStream(true)
              .start()
          // The JVM is running before its file is there: as a pooled one waits for its app.
          val host = tmp.newFile("app.apk").apply { writeText("the app") }
          val linked = SlotFiles.link(host, File(slot, "app.apk"))
          process.outputStream.bufferedWriter().apply {
            write(linked.path)
            newLine()
            flush()
          }
          val text = process.inputStream.bufferedReader().readText()
          assertTrue(process.waitFor(2, TimeUnit.MINUTES))
          assertTrue("read=the app" in text, text)
          assertTrue("write=refused" in text, text)
          assertEquals("the app", host.readText(), "the host's file is as it was")
        }
      }

      /**
       * A pooled jail's share: what a session makes there once it adopts it, after the JVM started
       * (its device's bus socket, its `/sdcard`), the jailed JVM connects to and writes. Adopted,
       * it outlives the jail, for the session's later JVMs; never adopted, it goes with the jail.
       */
      test("a pooled jail's share is the session's, made after its JVM started") {
        assumeTrue(Bubblewrap.probe() == null, "needs bubblewrap")
        val source = tmp.newFolder("app").resolve("Share.java")
        source.writeText(SHARE_USER)
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val sandbox = AppSimulatorSandbox(Bubblewrap(), tmp.newFolder("work"))
        val unadopted = sandbox.pooledSimulator().use { sandbox.workDir.listFiles()!!.toSet() }
        assertTrue(
          sandbox.workDir.listFiles()!!.none { it in unadopted },
          "a share never adopted goes with its jail",
        )
        lateinit var share: File
        sandbox.pooledSimulator().use { jail ->
          val process =
            ProcessBuilder(
                jail.wrap(
                  listOf(java, source.absolutePath),
                  reads = setOfNotNull(SandboxPolicy.jdkOf(File(java)), source),
                ),
              )
              .redirectErrorStream(true)
              .start()
          share = jail.adoptShare()
          val socket = File(share, "bus.sock")
          val server =
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
              bind(UnixDomainSocketAddress.of(socket.toPath()))
            }
          val sdcard = File(share, "sdcard").apply { mkdirs() }
          process.outputStream.bufferedWriter().apply {
            write(socket.path)
            newLine()
            write(sdcard.path)
            newLine()
            flush()
          }
          val heard = server.use { listening ->
            listening.accept().use { client ->
              val buffer = ByteBuffer.allocate(16)
              while (client.read(buffer) >= 0) Unit
              String(buffer.array(), 0, buffer.position())
            }
          }
          val text = process.inputStream.bufferedReader().readText()
          assertTrue(process.waitFor(2, TimeUnit.MINUTES))
          assertEquals("hello", heard, text)
          assertEquals("written", File(sdcard, "file").readText(), text)
        }
        assertTrue(File(share, "sdcard/file").isFile, "an adopted share outlives its jail")
      }

      test(
        "two pooled bwrap jails relay frames across separate share sockets via DataLayerHub addListener",
      ) {
        assumeTrue(Bubblewrap.probe() == null, "needs bubblewrap")
        val source = tmp.newFolder("dl").resolve("Peer.java")
        source.writeText(
          """
          import java.io.*;
          import java.net.*;
          import java.nio.channels.*;
          import java.nio.charset.StandardCharsets;
          import java.nio.file.Path;
          public class Peer {
            static void send(DataOutputStream out, String s) throws Exception {
              byte[] b = s.getBytes(StandardCharsets.UTF_8);
              out.writeInt(b.length);
              out.write(b);
              out.flush();
            }
            static String recv(DataInputStream in) throws Exception {
              byte[] b = new byte[in.readInt()];
              in.readFully(b);
              return new String(b, StandardCharsets.UTF_8);
            }
            public static void main(String[] a) throws Exception {
              BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
              String sock = br.readLine();
              String role = a[0];
              try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                ch.connect(UnixDomainSocketAddress.of(Path.of(sock)));
                DataOutputStream out = new DataOutputStream(Channels.newOutputStream(ch));
                DataInputStream in = new DataInputStream(Channels.newInputStream(ch));
                send(out, "{\"type\":\"hello\",\"from\":\"" + role + "\"}");
                if (role.equals("phone")) {
                  send(out, "{\"type\":\"message\",\"from\":\"phone\",\"to\":\"watch\",\"path\":\"/ping\"}");
                  String m = recv(in);
                  while (m.contains("\"type\":\"hello\"")) m = recv(in);
                  System.out.println("phone=" + m);
                } else {
                  String m = recv(in);
                  while (m.contains("\"type\":\"hello\"")) m = recv(in);
                  System.out.println("watch=" + m);
                  send(out, "{\"type\":\"message\",\"from\":\"watch\",\"to\":\"phone\",\"path\":\"/pong\"}");
                }
              }
            }
          }
          """
            .trimIndent(),
        )
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val sandbox = AppSimulatorSandbox(Bubblewrap(), tmp.newFolder("work-paired"))
        sandbox.pooledSimulator().use { phoneJail ->
          sandbox.pooledSimulator().use { watchJail ->
            val phoneProc =
              ProcessBuilder(
                  phoneJail.wrap(
                    listOf(java, source.absolutePath, "phone"),
                    reads = setOfNotNull(SandboxPolicy.jdkOf(File(java)), source),
                  ),
                )
                .redirectErrorStream(true)
                .start()
            val watchProc =
              ProcessBuilder(
                  watchJail.wrap(
                    listOf(java, source.absolutePath, "watch"),
                    reads = setOfNotNull(SandboxPolicy.jdkOf(File(java)), source),
                  ),
                )
                .redirectErrorStream(true)
                .start()
            val phoneShare = phoneJail.adoptShare()
            val watchShare = assertNotNull(watchJail.shareDir)
            DataLayerHub().startOn(File(phoneShare, "dl.sock")).use { hub ->
              val watchSock = hub.addListener(File(watchShare, "dl.sock"))
              phoneProc.outputStream.bufferedWriter().apply {
                write(hub.address)
                newLine()
                flush()
              }
              watchProc.outputStream.bufferedWriter().apply {
                write(watchSock.path)
                newLine()
                flush()
              }
              val phoneOut = phoneProc.inputStream.bufferedReader().readText()
              val watchOut = watchProc.inputStream.bufferedReader().readText()
              assertTrue(phoneProc.waitFor(2, TimeUnit.MINUTES))
              assertTrue(watchProc.waitFor(2, TimeUnit.MINUTES))
              assertTrue("/pong" in phoneOut, "phone output: $phoneOut")
              assertTrue("/ping" in watchOut, "watch output: $watchOut")
            }
          }
        }
      }

      /**
       * A launch served by a pooled JVM, jailed when bubblewrap runs here: as quick as the pool
       * makes it, and the same app as a launch of its own. Off unless `APP_SIMULATOR_E2E_DIR` holds
       * `phone.apk` (see [AppSimulatorLauncherTest]); writes `pool-results.json` and the two
       * screenshots there.
       */
      test("a pooled JVM runs a phone app as a JVM of its own does") {
        val e2e = System.getenv("APP_SIMULATOR_E2E_DIR")?.let(::File)
        assumeTrue(e2e != null && File(e2e!!, "phone.apk").isFile, "APP_SIMULATOR_E2E_DIR not set")
        val sandbox =
          if (Bubblewrap.probe() == null) AppSimulatorSandbox(Bubblewrap(), tmp.newFolder("work"))
          else null
        val host =
          AppSimulatorHost(
            processBuilder = { command ->
              ProcessBuilder(command).also {
                it.environment().clear()
                it.environment()["PATH"] = "/usr/bin:/bin"
              }
            },
            sandbox = sandbox,
          )
        val launch = AppSimulatorLaunch(mapOf(AppSimulatorDevice.PHONE to File(e2e, "phone.apk")))
        // Converted first, as the service's prewarm does: what is measured is the JVM.
        AppSimulatorLauncher.prepare(File(e2e, "phone.apk"), host)
        val key = AppSimulatorLauncher.poolKey(launch, AppSimulatorDevice.PHONE)
        val results = linkedMapOf<String, String>()
        val texts = mutableMapOf<String, List<String>>()
        AppSimulatorPool(host, mapOf(key to 1)).start().use { pool ->
          val until = System.currentTimeMillis() + 60_000
          while (pool.idle()[key] != 1 && System.currentTimeMillis() < until) Thread.sleep(200)
          assertEquals(1, pool.idle()[key])
          // Prepared: its sandbox built and the framework loaded, as a pool's JVM is between
          // launches.
          Thread.sleep(15_000)
          for ((label, from) in listOf("pooled" to pool, "cold" to null)) {
            val events = CopyOnWriteArrayList<JsonObject>()
            val t0 = System.nanoTime()
            AppSimulatorLauncher.start(launch, host, from) { _, event -> events += event }
              .use { session ->
                assertTrue(
                  session.awaitReady(180_000),
                  "$label never ready: ${session.stderrTail(AppSimulatorDevice.PHONE).takeLast(10)}",
                )
                val readyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                // Events reach the callback on a thread of their own, after the ready they follow.
                val until = System.currentTimeMillis() + 10_000
                while (
                  events.none { it["event"] == JsonPrimitive("ready") } &&
                    System.currentTimeMillis() < until
                ) {
                  Thread.sleep(50)
                }
                val startup =
                  events.first { it["event"] == JsonPrimitive("ready") }["startup"] as JsonObject
                assertEquals(
                  label == "pooled",
                  startup["pooled"] == JsonPrimitive(true),
                  "$startup",
                )
                val shot =
                  session.command(AppSimulatorDevice.PHONE, cmd("screenshot")) as JsonObject
                File(e2e, "pool-$label.png")
                  .writeBytes(Base64.getDecoder().decode((shot["png"] as JsonPrimitive).content))
                texts[label] = texts(session)
                results[label] = "ready ${readyMs}ms, startup $startup"
              }
          }
        }
        assertEquals(texts["cold"], texts["pooled"], "the same app, on screen")
        File(e2e, "pool-results.json")
          .writeText(JsonObject(results.mapValues { JsonPrimitive(it.value) }).toString())
      }

      /**
       * An app of two processes on a pooled JVM: its default process binds to the pooled JVM, and
       * `:remote` starts as any launch's when the default process calls into it. Off unless
       * `APP_SIMULATOR_E2E_DIR` holds `multiprocess.apk` (`samples/multiprocess`).
       */
      test("a pooled JVM runs the default process of an app of several") {
        val apk = e2eApk("multiprocess.apk")
        val launch = AppSimulatorLaunch(mapOf(AppSimulatorDevice.PHONE to apk), network = "offline")
        // Unjailed: in a jail, the app's own startup calls between its processes (from
        // Application.onCreate) fail with or without a pool. What a jail adds to a pooled JVM, its
        // share, is the test below.
        onPooledJvm(launch, AppSimulatorDevice.PHONE, listOf(apk), jailed = false) { session ->
          val (main, remote) = session.apps
          assertEquals("com.example.multi:remote", remote.process)
          awaitTrue(
            ":remote never started: ${session.stderrTail(AppSimulatorDevice.PHONE).takeLast(40).joinToString("\n")}",
          ) {
            session.isRunning(remote)
          }
          fun lines(): List<String> =
            ((session.command(
                main,
                buildJsonObject {
                  put("cmd", "logcat")
                  put("op", "dump")
                  put("filters", buildJsonObject { put("Multi", "V") })
                  put("default", "S")
                },
              ) as JsonObject)["entries"]
                as JsonArray)
              .map { (it.jsonObject["message"] as JsonPrimitive).content }
          session.command(
            main,
            buildJsonObject {
              put("cmd", "permissions")
              put("grant", JsonArray(listOf(JsonPrimitive("android.permission.READ_CONTACTS"))))
            },
          )
          for (attempt in 1..3) {
            session.command(
              main,
              buildJsonObject {
                put("cmd", "tap")
                put("text", "Run")
              },
            )
            if (
              runCatching { awaitTrue("Run never started", 10_000) { lines().isNotEmpty() } }
                .isSuccess
            )
              break
          }
          awaitTrue("the checks never finished: ${lines().takeLast(5)}") {
            lines().any { it.startsWith("DONE remote ") }
          }
          val results = lines()
          assertEquals(emptyList(), results.filter { it.startsWith("FAIL") }, "$results")
          assertTrue(
            session.pids(remote).isNotEmpty() &&
              session.pids(main).none { it in session.pids(remote) },
            "a JVM for each process",
          )
        }
      }

      /**
       * A Watch Face Format face on a pooled watch JVM: the DWF runtime is the app, and the face,
       * linked into the jail's slot at the bind, is installed beside it. Off unless
       * `APP_SIMULATOR_E2E_DIR` holds `face.apk` (a WFF face) and `dwf-runtime.apk`.
       */
      test("a pooled JVM runs a Watch Face Format face") {
        val face = e2eApk("face.apk")
        val runtime = e2eApk("dwf-runtime.apk")
        val launch =
          AppSimulatorLaunch(mapOf(AppSimulatorDevice.WATCH to face), dwfRuntime = runtime)
        onPooledJvm(launch, AppSimulatorDevice.WATCH, listOf(runtime)) { session ->
          // The runtime names the face it draws (its renderer's banner, in logcat).
          val log =
            session
              .command(
                AppSimulatorDevice.WATCH,
                buildJsonObject {
                  put("cmd", "logcat")
                  put("op", "dump")
                },
              )
              .toString()
          val pkg = assertNotNull(ApkPackage.name(face))
          assertTrue(pkg in log, "the runtime drew $pkg")
          val shot = session.command(AppSimulatorDevice.WATCH, cmd("screenshot")) as JsonObject
          File(face.parentFile, "pool-face.png")
            .writeBytes(Base64.getDecoder().decode((shot["png"] as JsonPrimitive).content))
        }
      }
    }
}

private class AppSimulatorPoolFixture {
  val tmp = TemporaryFolder().apply { create() }

  val environment =
    AppSimulatorLauncher.Environment(
      java = File("/jdk/bin/java"),
      simulatorJars = listOf(File("/lib-simulator/simulator-host-1.jar")),
      robolectricJars = listOf(File("/lib-robolectric/robolectric-4.jar")),
      dex2jarJars = emptyList(),
      androidJar = File("/sdk/platforms/android-36/android.jar"),
    )

  fun properties(command: List<String>): Map<String, String> =
    command
      .filter { it.startsWith("-D") }
      .associate { it.removePrefix("-D").substringBefore('=') to it.substringAfter('=') }

  fun e2eApk(name: String): File {
    val e2e = System.getenv("APP_SIMULATOR_E2E_DIR")?.let(::File)
    assumeTrue(e2e != null && File(e2e!!, name).isFile, "APP_SIMULATOR_E2E_DIR has no $name")
    return File(e2e, name)
  }

  /** [launch] started from a pool of one prepared JVM, jailed where bubblewrap runs; [check]ed. */
  fun onPooledJvm(
    launch: AppSimulatorLaunch,
    device: AppSimulatorDevice,
    convert: List<File>,
    jailed: Boolean = true,
    check: (AppSimulatorSession) -> Unit,
  ) {
    val sandbox =
      if (jailed && Bubblewrap.probe() == null) {
        AppSimulatorSandbox(Bubblewrap(), tmp.newFolder("work"))
      } else null
    val host =
      AppSimulatorHost(
        processBuilder = { command ->
          ProcessBuilder(command).also {
            it.environment().clear()
            it.environment()["PATH"] = "/usr/bin:/bin"
          }
        },
        sandbox = sandbox,
      )
    convert.forEach { AppSimulatorLauncher.prepare(it, host) }
    val key = AppSimulatorLauncher.poolKey(launch, device)
    AppSimulatorPool(host, mapOf(key to 1)).start().use { pool ->
      awaitTrue("the pool never prepared a JVM", 60_000) { pool.idle()[key] == 1 }
      val events = CopyOnWriteArrayList<JsonObject>()
      AppSimulatorLauncher.start(launch, host, pool) { _, event -> events += event }
        .use { session ->
          assertTrue(
            session.awaitReady(180_000),
            "never ready: ${session.stderrTail(device).takeLast(10)}",
          )
          // The first process's: an app's other process, started meanwhile, says ready too.
          val first = session.apps.first().address
          fun ready() = events.firstOrNull {
            it["event"] == JsonPrimitive("ready") &&
              (it["app"] ?: JsonPrimitive(first)) == JsonPrimitive(first)
          }
          awaitTrue("no ready event from $first", 10_000) { ready() != null }
          val startup = ready()!!["startup"] as JsonObject
          assertEquals(JsonPrimitive(true), startup["pooled"], "on the pooled JVM: $startup")
          check(session)
        }
    }
  }

  fun awaitTrue(message: String, timeoutMillis: Long = 60_000, condition: () -> Boolean) {
    val until = System.currentTimeMillis() + timeoutMillis
    while (!condition()) {
      check(System.currentTimeMillis() < until) { message }
      Thread.sleep(200)
    }
  }

  fun cmd(name: String) = buildJsonObject { put("cmd", name) }

  fun texts(session: AppSimulatorSession): List<String> {
    val tree =
      session.command(
        AppSimulatorDevice.PHONE,
        buildJsonObject {
          put("cmd", "hierarchy")
          put("flat", true)
        },
      ) as JsonObject
    return (tree["nodes"] as JsonArray).mapNotNull {
      (it.jsonObject["text"] as? JsonPrimitive)?.content
    }
  }
}

/** Reads a socket's path and a directory's from stdin, then says hello there and writes. */
private const val SHARE_USER =
  """
    import java.nio.file.*;
    public class Share {
      public static void main(String[] a) throws Exception {
        var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
        String socket = in.readLine();
        String dir = in.readLine();
        try (var c = java.nio.channels.SocketChannel.open(java.net.UnixDomainSocketAddress.of(socket))) {
          c.write(java.nio.ByteBuffer.wrap("hello".getBytes()));
        }
        Files.writeString(Path.of(dir, "file"), "written");
        System.out.println("done");
      }
    }
    """

/** Reads a path from stdin, then the file there, then tries to write it. */
private const val SLOT_READER =
  """
    import java.nio.file.*;
    public class Slot {
      public static void main(String[] a) throws Exception {
        String path = new java.io.BufferedReader(new java.io.InputStreamReader(System.in)).readLine();
        System.out.println("read=" + Files.readString(Path.of(path)));
        try {
          Files.writeString(Path.of(path), "the jail's");
          System.out.println("write=allowed");
        } catch (Exception e) {
          System.out.println("write=refused");
        }
      }
    }
    """
