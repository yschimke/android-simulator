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
      buildList {
        add("/jdk/bin/java")
        add("-Dr=1")
        add("-Xmx1g")
        add("-XX:TieredStopAtLevel=1")
        add("-XX:CICompilerCount=1")
        add("-XX:ReservedCodeCacheSize=64m")
        add("-XX:+UseCompressedOops")
        add("-XX:+UnlockDiagnosticVMOptions")
        add("-XX:-BytecodeVerificationRemote")
        add("-XX:SoftRefLRUPolicyMSPerMB=0")
        add("-XX:G1PeriodicGCInterval=5000")
        add("--enable-native-access=ALL-UNNAMED")
        add("-javaagent:/l/simulator-host-1.jar")
        add("--add-opens=java.base/java.net=ALL-UNNAMED")
        add("-Djava.awt.headless=true")
        add("-Dk=v")
        add("-cp")
        add("/l/simulator-host-1.jar${File.pathSeparator}/l/robolectric.jar")
        add(SimulatorJvm.LAUNCH_MAIN)
        add("/a.apk")
        add("/c.jar")
      },
      command,
    )
  }

  @Test
  fun `JDK 24 AOT cache enables -XX AOTCache and omits -javaagent unless disabled or hot-swapping`() {
    val isLinux = System.getProperty("os.name", "").lowercase().contains("linux")
    val root = java.nio.file.Files.createTempDirectory("sim-aot-test").toFile()
    try {
      val jdk24 = File(root, "jdk24").apply { mkdirs() }
      File(jdk24, "release").writeText("JAVA_VERSION=\"24.0.2\"\n")
      val javaBin =
        File(jdk24, "bin/java").apply {
          parentFile.mkdirs()
          writeText("#!/bin/sh\n")
        }
      val dist = File(root, "dist")
      val libSim = File(dist, "lib-simulator").apply { mkdirs() }
      val hostJar = File(libSim, "simulator-host-1.jar").apply { writeBytes(ByteArray(0)) }
      val prebakedAot = File(dist, "simulator-jdk24.aot").apply { writeBytes(ByteArray(16)) }

      assertEquals(24, SimulatorJvm.javaFeatureVersion(javaBin))
      assertEquals(prebakedAot, SimulatorJvm.defaultAotCacheFile(javaBin, listOf(hostJar)))

      val withAot =
        SimulatorJvm.command(
          java = javaBin,
          classpath = listOf(hostJar),
          apk = File("/a.apk"),
          classes = emptyList(),
          robolectricJvmArgs = emptyList(),
          properties = emptyMap(),
        )
      if (isLinux) assertTrue("-XX:TrimNativeHeapInterval=5000" in withAot)
      assertTrue("-XX:AOTCache=${prebakedAot.path}" in withAot)
      assertTrue("-XX:ArchiveRelocationMode=0" in withAot)
      assertTrue(withAot.none { it.startsWith("-javaagent:") })

      // SandboxPolicy.pathsIn and SimulatorJvm.archiveReadFiles must pick up the AOT cache file so
      // both CLI sandboxes and explicit-read AppSimulatorSandbox jails mount it read-only.
      assertTrue(
        prebakedAot.absoluteFile in
          ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy.pathsIn(withAot),
      )
      assertEquals(listOf(prebakedAot), SimulatorJvm.archiveReadFiles(withAot))
      assertEquals(
        emptyList(),
        SimulatorJvm.archiveReadFiles(
          listOf(javaBin.path, SimulatorJvm.LAUNCH_MAIN, "-XX:AOTCache=${prebakedAot.path}"),
        ),
      )

      // Kill switch disables AOT cache and keeps -javaagent.
      val disabled =
        SimulatorJvm.command(
          java = javaBin,
          classpath = listOf(hostJar),
          apk = File("/a.apk"),
          classes = emptyList(),
          robolectricJvmArgs = emptyList(),
          properties = mapOf("composeai.simulator.aotCache" to "off"),
        )
      assertTrue(disabled.none { it.startsWith("-XX:AOTCache=") })
      assertTrue("-javaagent:${hostJar.path}" in disabled)

      // Hot-swap (--project) disables AOT cache and keeps -javaagent.
      val hotSwap =
        SimulatorJvm.command(
          java = javaBin,
          classpath = listOf(hostJar),
          apk = File("/a.apk"),
          classes = emptyList(),
          robolectricJvmArgs = emptyList(),
          properties = mapOf(SimulatorJvm.PROPERTY_HOT_SWAP to "true"),
        )
      assertTrue(hotSwap.none { it.startsWith("-XX:AOTCache=") })
      assertTrue("-javaagent:${hostJar.path}" in hotSwap)

      // Pre-baked android-all-flat-37.jar beside lib-simulator/ is emitted and mounted read-only.
      val prebakedFlat = File(dist, "android-all-flat-37.jar").apply { writeBytes(ByteArray(16)) }
      assertEquals(prebakedFlat, SimulatorJvm.defaultFlatFrameworkFile(listOf(hostJar), 37))
      val withFlat =
        SimulatorJvm.command(
          java = javaBin,
          classpath = listOf(hostJar),
          apk = File("/a.apk"),
          classes = emptyList(),
          robolectricJvmArgs = emptyList(),
          properties = mapOf("robolectric.deviceconfig.sdk" to "37"),
        )
      assertTrue("-D${SimulatorJvm.PROPERTY_FLAT_FRAMEWORK_JAR}=${prebakedFlat.path}" in withFlat)
      assertTrue(prebakedFlat in SimulatorJvm.archiveReadFiles(withFlat))
      val flatOff =
        SimulatorJvm.command(
          java = javaBin,
          classpath = listOf(hostJar),
          apk = File("/a.apk"),
          classes = emptyList(),
          robolectricJvmArgs = emptyList(),
          properties =
            mapOf(
              "robolectric.deviceconfig.sdk" to "37",
              "composeai.simulator.flatFramework" to "false",
            ),
        )
      assertTrue(flatOff.none { it.startsWith("-D${SimulatorJvm.PROPERTY_FLAT_FRAMEWORK_JAR}=") })

      // Extra plugin jars outside distDir may contribute additional shadows and must not reuse the
      // distribution's pre-baked flat framework jar.
      val pluginJar =
        File(root, "plugins/custom-shadow-plugin.jar").apply {
          parentFile.mkdirs()
          writeBytes(ByteArray(0))
        }
      val withPlugin =
        SimulatorJvm.command(
          java = javaBin,
          classpath = listOf(hostJar, pluginJar),
          apk = File("/a.apk"),
          classes = emptyList(),
          robolectricJvmArgs = emptyList(),
          properties = mapOf("robolectric.deviceconfig.sdk" to "37"),
        )
      assertTrue(
        withPlugin.none { it.startsWith("-D${SimulatorJvm.PROPERTY_FLAT_FRAMEWORK_JAR}=") },
      )
    } finally {
      root.deleteRecursively()
    }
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
  fun `the distribution's EGL is the simulator's, unless one is named`() {
    val dir = java.nio.file.Files.createTempDirectory("sim-angle").toFile()
    try {
      val classpath = listOf(File(dir, "lib-simulator/simulator-host-1.jar"))
      assertEquals(null, SimulatorJvm.angleLibrary(classpath, "macos-arm64"))
      // As if built for this host, whichever it is.
      val host = HostNatives.currentPlatformToken() ?: return
      val egl = File(dir, "lib-angle/$host/libEGL.dylib")
      egl.parentFile.mkdirs()
      egl.writeText("")
      assertEquals(egl, SimulatorJvm.angleLibrary(classpath, host))
      assertEquals(null, SimulatorJvm.angleLibrary(classpath, "another-host"))
      assertEquals(null, SimulatorJvm.angleLibrary(classpath, null))

      fun named(properties: Map<String, String>, jvmOptions: List<String>) =
        SimulatorJvm.command(
            java = File("/jdk/bin/java"),
            classpath = classpath,
            apk = File("/a.apk"),
            classes = emptyList(),
            robolectricJvmArgs = emptyList(),
            properties = properties,
            jvmOptions = jvmOptions,
          )
          .filter { it.startsWith("-Dorg.lwjgl.egl.libname=") }
      val x = "-Dorg.lwjgl.egl.libname=/x"
      assertEquals(listOf("-Dorg.lwjgl.egl.libname=${egl.path}"), named(emptyMap(), emptyList()))
      assertEquals(listOf(x), named(emptyMap(), listOf(x)))
      assertEquals(listOf(x), named(mapOf("org.lwjgl.egl.libname" to "/x"), emptyList()))
    } finally {
      dir.deleteRecursively()
    }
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
