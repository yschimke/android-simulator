package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class AppSimulatorPoolTest {
  @get:Rule val tmp = TemporaryFolder()

  private val environment =
    AppSimulatorLauncher.Environment(
      java = File("/jdk/bin/java"),
      simulatorJars = listOf(File("/lib-simulator/simulator-host-1.jar")),
      robolectricJars = listOf(File("/lib-robolectric/robolectric-4.jar")),
      dex2jarJars = emptyList(),
      androidJar = File("/sdk/platforms/android-36/android.jar"),
    )

  private fun properties(command: List<String>): Map<String, String> =
    command
      .filter { it.startsWith("-D") }
      .associate { it.removePrefix("-D").substringBefore('=') to it.substringAfter('=') }

  @Test
  fun `a pooled JVM starts with its key's device and level and no app`() {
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
    assertTrue("-Xmx2048m" in command)
  }

  @Test
  fun `a launch's key is what its JVM reads before its app, and its own properties may not move it`() {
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
    assertFalse(AppSimulatorLauncher.fixedWhenPooled(SimulatorJvm.PROPERTY_LOCATION))
    assertFalse(AppSimulatorLauncher.fixedWhenPooled(SimulatorJvm.PROPERTY_QUALIFIERS))
  }

  @Test
  fun `slot files are links to the host's, and a tree leaves its symbolic links out`() {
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
    Files.createSymbolicLink(File(apks, "app.apk").toPath(), apks.toPath().relativize(jar.toPath()))
    val viaLink = SlotFiles.link(File(apks, "app.apk"), File(slot, "app.apk"))
    assertFalse(Files.isSymbolicLink(viaLink.toPath()), "a symbolic link is resolved first")
    assertEquals("classes", viaLink.readText())
  }

  @Test
  fun `a pooled jail's network is the launch's, set up when its app is bound`() {
    val sandbox = AppSimulatorSandbox(Bubblewrap(), tmp.newFolder("work"))
    sandbox.pooledSimulator().use { jail ->
      val slot = assertNotNull(jail.slot)
      assertTrue(slot.isDirectory)
      assertFalse(slot.startsWith(jail.dir), "the slot is not in the directory the app may write")
      assertNull(jail.properties[SimulatorJvm.PROPERTY_PROXY_SOCKET], "no network before the bind")
      val network = jail.bindNetwork(AppSimulatorNetwork.Proxy(allowHosts = setOf("example.com")))
      val socket = File(assertNotNull(network[SimulatorJvm.PROPERTY_PROXY_SOCKET]))
      assertTrue(socket.startsWith(jail.dir))
      assertTrue(socket.exists(), "the proxy listens")
    }
    sandbox.simulator().use { jail -> assertNull(jail.slot, "a launch's own jail has none") }
  }

  @Test
  fun `a jailed JVM reads what is linked into its slot after it started, and cannot write it`() {
    assumeTrue("needs bubblewrap", Bubblewrap.probe() == null)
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
   * A launch served by a pooled JVM, jailed when bubblewrap runs here: as quick as the pool makes
   * it, and the same app as a launch of its own. Off unless `APP_SIMULATOR_E2E_DIR` holds
   * `phone.apk` (see [AppSimulatorLauncherTest]); writes `pool-results.json` and the two
   * screenshots there.
   */
  @Test
  fun `a pooled JVM runs a phone app as a JVM of its own does`() {
    val e2e = System.getenv("APP_SIMULATOR_E2E_DIR")?.let(::File)
    assumeTrue("APP_SIMULATOR_E2E_DIR not set", e2e != null && File(e2e!!, "phone.apk").isFile)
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
      // Prepared: its sandbox built and the framework loaded, as a pool's JVM is between launches.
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
            assertEquals(label == "pooled", startup["pooled"] == JsonPrimitive(true), "$startup")
            val shot = session.command(AppSimulatorDevice.PHONE, cmd("screenshot")) as JsonObject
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

  private fun cmd(name: String) = buildJsonObject { put("cmd", name) }

  private fun texts(session: AppSimulatorSession): List<String> {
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

  private companion object {
    /** Reads a path from stdin, then the file there, then tries to write it. */
    const val SLOT_READER =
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
  }
}
