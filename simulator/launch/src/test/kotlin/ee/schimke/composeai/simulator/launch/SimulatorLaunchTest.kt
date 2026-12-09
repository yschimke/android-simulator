package ee.schimke.composeai.simulator.launch

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SimulatorLaunchTest {
  @Test
  fun `--http-proxy is host and port, and each --proxy-ca a file`() {
    assertEquals(
      mapOf(SimulatorJvm.PROPERTY_HTTP_PROXY to "127.0.0.1:1080"),
      SimulatorJvm.httpProxyProperties("127.0.0.1:1080", emptyList()),
    )
    assertEquals(emptyMap(), SimulatorJvm.httpProxyProperties(null, emptyList()))
    val ca = File.createTempFile("proxy-ca", ".pem").apply { deleteOnExit() }
    assertEquals(
      ca.absolutePath,
      SimulatorJvm.httpProxyProperties(null, listOf(ca))[SimulatorJvm.PROPERTY_PROXY_CA],
    )
    assertFailsWith<IllegalArgumentException> {
      SimulatorJvm.httpProxyProperties("mockserver", emptyList())
    }
    assertFailsWith<IllegalArgumentException> {
      SimulatorJvm.httpProxyProperties("mockserver:99999", emptyList())
    }
    assertFailsWith<IllegalArgumentException> {
      SimulatorJvm.httpProxyProperties(null, listOf(File("/no/such/ca.pem")))
    }
  }

  @Test
  fun `the converter runs from simulator-core, simulator-wear and dex2jar`() {
    val jars =
      listOf(
        File("simulator-host-1.jar"),
        File("simulator-core-1.jar"),
        File("simulator-wearable-1.jar"),
        File("simulator-wear-1.jar"),
      )
    assertEquals(
      listOf("simulator-core-1.jar", "simulator-wear-1.jar", "dex-tools.jar"),
      ApkConverter.converterJars(jars, listOf(File("dex-tools.jar"))).map { it.name },
    )
    assertFailsWith<IllegalStateException> {
      ApkConverter.converterJars(listOf(File("simulator-host-1.jar")), emptyList())
    }
  }

  @Test
  fun `a paired device joins the hub under its node name`() {
    assertEquals(
      mapOf(
        SimulatorJvm.PROPERTY_DATALAYER_HUB to "4100",
        SimulatorJvm.PROPERTY_DATALAYER_NODE to "watch-sim",
        SimulatorJvm.PROPERTY_DATALAYER_NAME to "Simulated Watch",
      ),
      SimulatorJvm.dataLayerProperties(4100, "watch"),
    )
  }

  @Test
  fun `no robolectric, no android-all name`() {
    assertEquals(null, RobolectricAndroidAll.fileName(emptyList(), 35))
    assertEquals(null, RobolectricAndroidAll.fileName(listOf(File("/no/such.jar")), 35))
  }

  /**
   * Off unless `ROBOLECTRIC_SIDECAR_DIR` names a `lib-daemon-android/`: the name its Robolectric
   * gives SDK 35 is an `android-all-instrumented` jar for Android 15.
   */
  @Test
  fun `the sidecar's robolectric names each level's android-all`() {
    val sidecar = System.getenv("ROBOLECTRIC_SIDECAR_DIR")?.let(::File)
    org.junit.Assume.assumeTrue(sidecar != null && sidecar.isDirectory)
    val jars = sidecar!!.listFiles { f -> f.name.endsWith(".jar") }!!.toList()
    val name = RobolectricAndroidAll.fileName(jars, 35)
    kotlin.test.assertTrue(name!!.startsWith("android-all-instrumented-15-robolectric-"), name)
    kotlin.test.assertTrue(name != RobolectricAndroidAll.fileName(jars, 34))
  }

  @Test
  fun `the heap is an eighth of the machine between 768 MB and 2 GB`() {
    assertEquals("768m", SimulatorJvm.defaultMaxHeap(null))
    assertEquals("1024m", SimulatorJvm.defaultMaxHeap(8L shl 30))
    assertEquals("2048m", SimulatorJvm.defaultMaxHeap(64L shl 30))
  }

  @Test
  fun `a pooled JVM is started with no app and told to wait for one`() {
    val command =
      SimulatorJvm.pooledCommand(
        java = File("/jdk/bin/java"),
        classpath = listOf(File("/l/simulator-host-1.jar")),
        robolectricJvmArgs = emptyList(),
        properties = linkedMapOf("k" to "v"),
      )
    assertEquals(SimulatorJvm.LAUNCH_MAIN, command.last())
    assertTrue("-D${SimulatorJvm.PROPERTY_POOLED}=true" in command)
    assertTrue("-Dk=v" in command)
    assertTrue(command.none { it.startsWith("-Djava.library.path") })
  }

  @Test
  fun `a bind line carries the app, its classes, the session's properties and its natives`() {
    val line =
      SimulatorJvm.bindLine(
        apk = File("/a/app.apk"),
        classes = listOf(File("/c/classes.jar")),
        properties = linkedMapOf("composeai.simulator.network" to "offline"),
        libraryPath = listOf("/n/linux-x86_64", "/usr/lib"),
      )
    val bind =
      kotlinx.serialization.json.Json.parseToJsonElement(line)
        .let { it as kotlinx.serialization.json.JsonObject }["bind"]
        .toString()
    assertEquals(
      "{\"apk\":\"/a/app.apk\",\"classes\":[\"/c/classes.jar\"],\"properties\":" +
        "{\"java.library.path\":\"/n/linux-x86_64${File.pathSeparator}/usr/lib\"," +
        "\"composeai.simulator.network\":\"offline\"}}",
      bind,
    )
    assertTrue('\n' !in line)

    val own =
      SimulatorJvm.bindLine(
        apk = File("/a/app.apk"),
        classes = emptyList(),
        properties = mapOf("java.library.path" to "/mine"),
        libraryPath = listOf("/n/linux-x86_64"),
      )
    assertTrue("\"java.library.path\":\"/mine\"" in own, "a launch's own path wins, as when cold")
    assertTrue("/n/linux-x86_64" !in own)
  }

  @Test
  fun `the simulator JVM's shape, around the caller's properties`() {
    val command =
      SimulatorJvm.command(
        java = File("/jdk/bin/java"),
        classpath = listOf(File("/l/simulator-host-1.jar"), File("/l/robolectric.jar")),
        apk = File("/a.apk"),
        classes = listOf(File("/c.jar")),
        robolectricJvmArgs = listOf("-Dr=1"),
        properties = linkedMapOf("k" to "v"),
        maxHeap = "1g",
      )
    assertEquals(
      listOf(
        "/jdk/bin/java",
        "-Dr=1",
        "-Xmx1g",
        "-XX:TieredStopAtLevel=1",
        "-XX:+UnlockDiagnosticVMOptions",
        "-XX:-BytecodeVerificationRemote",
        "-XX:G1PeriodicGCInterval=5000",
        "--enable-native-access=ALL-UNNAMED",
        "-javaagent:/l/simulator-host-1.jar",
        "--add-opens=java.base/java.net=ALL-UNNAMED",
        "-Djava.awt.headless=true",
        "-Dk=v",
        "-cp",
        "/l/simulator-host-1.jar${File.pathSeparator}/l/robolectric.jar",
        SimulatorJvm.LAUNCH_MAIN,
        "/a.apk",
        "/c.jar",
      ),
      command,
    )
  }

  @Test
  fun `the extractor jars beside lib-simulator are named, so a sandbox reads them`() {
    fun command(properties: Map<String, String>) =
      SimulatorJvm.command(
        java = File("/jdk/bin/java"),
        classpath = listOf(File("/d/lib-simulator/simulator-host-1.jar")),
        apk = File("/a.apk"),
        classes = emptyList(),
        robolectricJvmArgs = emptyList(),
        properties = properties,
      )
    assertTrue("-Dcomposeai.cli.libExtractorsDir=/d/lib-extractors" in command(emptyMap()))
    // One the caller names is the one passed.
    val named = command(mapOf(SimulatorJvm.PROPERTY_EXTRACTORS_DIR to "/x"))
    assertEquals(
      listOf("-Dcomposeai.cli.libExtractorsDir=/x"),
      named.filter { "libExtractorsDir" in it },
    )
  }

  @Test
  fun `resolvePluginJars accepts jars and directories and rejects invalid paths`() {
    val dir = java.nio.file.Files.createTempDirectory("sim-plugins-resolve").toFile()
    try {
      val b = File(dir, "b.jar").apply { writeBytes(ByteArray(0)) }
      val a = File(dir, "a.jar").apply { writeBytes(ByteArray(0)) }
      File(dir, "readme.txt").writeText("ignored")
      val extra =
        File(dir, "sub").apply { mkdirs() }.resolve("c.jar").apply { writeBytes(ByteArray(0)) }

      val resolved = SimulatorJvm.resolvePluginJars(listOf(dir, extra, a))
      assertEquals(listOf("a.jar", "b.jar", "c.jar"), resolved.map { it.name })

      assertFailsWith<IllegalArgumentException> {
        SimulatorJvm.resolvePluginJars(listOf(File(dir, "readme.txt")))
      }
      assertFailsWith<IllegalArgumentException> {
        SimulatorJvm.resolvePluginJars(listOf(File(dir, "missing.jar")))
      }
    } finally {
      dir.deleteRecursively()
    }
  }
}
