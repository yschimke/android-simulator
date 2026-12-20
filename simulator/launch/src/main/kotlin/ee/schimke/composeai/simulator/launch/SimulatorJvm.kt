package ee.schimke.composeai.simulator.launch

import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The simulator JVM's command line: `:simulator-host`'s `LaunchMain` on Robolectric, shaped the way
 * the simulator needs whoever launches it — `compose-preview android-simulator`, or a host that
 * launches simulators itself (`AppSimulatorLauncher` in `:render-host`). Each caller decides the
 * system properties ([baseProperties] and the `PROPERTY_*` names below); the JVM's own shape is
 * stated once, here.
 */
public object SimulatorJvm {
  public const val LAUNCH_MAIN: String = "ee.schimke.composeai.simulator.LaunchMain"

  /** The name `:simulator-host`'s jar starts with in `lib-simulator/`. */
  public const val HOST_JAR_PREFIX: String = "simulator-host"

  /**
   * Settings for every simulator JVM: launch speed, then the collector's.
   *
   * A launch is class loading and one-off code: Robolectric's sandbox defines and instruments some
   * 20,000 classes before the first frame. The JVM's second compiler (C2) spends most of that time
   * competing for the CPU on code that has finished running before it is compiled, so the simulator
   * stops at C1 (`-XX:TieredStopAtLevel=1`): 0.6 s off a 6.4 s launch, and no slower once running
   * (screenshots and hierarchy dumps were 10% faster). Verifying the bytecode of every class the
   * sandbox defines is another 0.4 s: the platform's own classes, Robolectric's instrumented
   * copies, and the app's (`-XX:-BytecodeVerificationRemote`, which the JDK's own classes never get
   * either). A reference to a class nobody has then fails where it runs, as on ART, not when its
   * caller loads. Together, 1.1 s. A later `--jvm-opt` wins: `-XX:TieredStopAtLevel=4` brings C2
   * back.
   *
   * Android's graphics objects — bitmaps, render nodes, canvases — are small on the Java heap and
   * own native memory that is freed only when the collector finds them unreachable. An app idling
   * on an animated screen allocates them every frame but too little heap to trigger a collection,
   * so native memory grows without bound: Confetti went from 850 MB to 2.3 GB in two idle minutes
   * with 116 MB of live heap, and to 5.4 GB in longer runs whatever its `-Xmx`. A periodic
   * collection, only when none has run for that long, keeps it flat (990 MB).
   */
  public val JVM_ARGS: List<String> =
    listOf(
      "-XX:TieredStopAtLevel=1",
      "-XX:+UnlockDiagnosticVMOptions",
      "-XX:-BytecodeVerificationRemote",
      "-XX:G1PeriodicGCInterval=5000",
    )

  /**
   * What Robolectric needs before anything initialises: native access and the `--add-opens` set for
   * JDK 17+ / SDK 36 sandboxes. `android-simulator` and `AppSimulatorLauncher` both pass it.
   */
  public val ROBOLECTRIC_JVM_ARGS: List<String> =
    listOf(
      "--enable-native-access=ALL-UNNAMED",
      "--add-opens=java.base/java.io=ALL-UNNAMED",
      "--add-opens=java.base/java.lang=ALL-UNNAMED",
      "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      // Core library desugaring's j$.util.DesugarCollections reads the synchronized collections'
      // `mutex` by reflection, as ART allows; an APK desugared for API < 24 (TinyBit Launcher)
      // fails its class initialisation without it.
      "--add-opens=java.base/java.util=ALL-UNNAMED",
      "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
    )

  public const val PROPERTY_QUALIFIERS: String = "composeai.simulator.qualifiers"

  /** A display preset (`--device`: `phone`, `foldable`, …), which wins over the qualifiers. */
  public const val PROPERTY_DEVICE_PRESET: String = "composeai.simulator.device"
  public const val PROPERTY_FORM_FACTOR: String = "composeai.simulator.formFactor"
  /** Explicit activity to start instead of the launcher (e.g. a Glimmer projected activity). */
  public const val PROPERTY_LAUNCH_ACTIVITY: String = "composeai.simulator.launchActivity"
  /** Connects a projected AI-glasses display and Glasses Core on a phone launch. */
  public const val PROPERTY_PROJECTED_GLASSES: String = "composeai.simulator.projectedGlasses"
  public const val PROPERTY_CONTROL: String = "composeai.simulator.control"
  public const val PROPERTY_NETWORK: String = "composeai.simulator.network"

  /**
   * A paired watch's network, from the launch's [network] (the phone's): Bluetooth to its phone,
   * which proxies its traffic, so it has internet only while the phone does; airplane mode is both
   * devices'. A state file's `devices.watch.network` puts the watch on Wi-Fi of its own.
   */
  public fun pairedWatchNetwork(network: String?): String =
    if (network?.split(',')?.any { it.trim() == "airplane" } == true) "bluetooth,airplane"
    else "bluetooth"

  /** Default startup location: a city name (e.g. `London`), `lat,lng`, or `none`. */
  public const val PROPERTY_LOCATION: String = "composeai.simulator.location"
  public const val PROPERTY_LAUNCHER: String = "composeai.simulator.launcher"
  public const val PROPERTY_WEBVIEW: String = "composeai.simulator.webview"
  public const val PROPERTY_NO_LAUNCH: String = "composeai.simulator.noLaunch"
  /**
   * Watch Face Format APKs the DWF runtime installs, path-separated (the CLI's `--dwf-runtime`).
   */
  public const val PROPERTY_WFF_APKS: String = "composeai.simulator.wffApks"
  /** The watch face set at start: a package or a component (the CLI's `--watchface`). */
  public const val PROPERTY_WATCHFACE: String = "composeai.simulator.watchface"
  public const val PROPERTY_SHOW_AGENT: String = "composeai.simulator.showAgent"

  /**
   * `--asset-links`: `report` (the default), `enforce` or `off`, for Restore Credentials' Digital
   * Asset Links check. Set it in [AppSimulatorLaunch.properties].
   */
  public const val PROPERTY_ASSET_LINKS: String = "composeai.simulator.assetLinks"
  /**
   * The Unix socket of a sandbox's filtering proxy (`SandboxProxy`), which the simulator's
   * `ProxyRelay` makes the JVM's HTTP and HTTPS proxy.
   */
  public const val PROPERTY_PROXY_SOCKET: String = "composeai.simulator.proxySocket"
  /** The loopback port that relay listens on, where a sandbox shares the host's loopback. */
  public const val PROPERTY_PROXY_PORT: String = "composeai.simulator.proxyPort"
  /**
   * `--http-proxy host:port`: the HTTP proxy all of the app's HTTP and HTTPS traffic goes to (a
   * MockServer, say). Read by the simulator's `UpstreamProxy`.
   */
  public const val PROPERTY_HTTP_PROXY: String = "composeai.simulator.httpProxy"
  /** `--proxy-ca <pem>`: CA certificates the app trusts as well, path-separated PEM files. */
  public const val PROPERTY_PROXY_CA: String = "composeai.simulator.proxyCa"

  /**
   * The properties for [proxy] (`host:port`) and [caFiles], checked: a malformed proxy or a missing
   * CA file fails here, in the launcher, rather than in the app's JVM.
   */
  public fun httpProxyProperties(proxy: String?, caFiles: List<File>): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    proxy
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?.let {
        val port = it.substringAfterLast(':', "").toIntOrNull()
        require(it.lastIndexOf(':') > 0 && port != null && port in 1..65535) {
          "--http-proxy is host:port, not $it"
        }
        out[PROPERTY_HTTP_PROXY] = it
      }
    if (caFiles.isNotEmpty()) {
      val missing = caFiles.firstOrNull { !it.isFile }
      require(missing == null) { "no such --proxy-ca file: ${missing!!.path}" }
      out[PROPERTY_PROXY_CA] = caFiles.joinToString(File.pathSeparator) { it.absolutePath }
    }
    return out
  }

  public const val PROPERTY_DATALAYER_HUB: String = "composeai.simulator.datalayer.hub"
  public const val PROPERTY_DATALAYER_AGENT: String = "composeai.simulator.datalayer.agent"
  public const val PROPERTY_DATALAYER_NODE: String = "composeai.simulator.datalayer.node"
  public const val PROPERTY_DATALAYER_NAME: String = "composeai.simulator.datalayer.name"

  /** The device bus the apps of one device share (`DeviceBus`): its relay's port. */
  public const val PROPERTY_DEVICE_BUS: String = "composeai.simulator.device.bus"

  /** The device's other apps' APKs, path-separated: each app reads the others' manifests. */
  public const val PROPERTY_DEVICE_PEERS: String = "composeai.simulator.device.peers"

  /**
   * Set when the device runs every app's components in its one JVM
   * ([AppSimulatorLaunch.oneProcess], `--one-process`): another app's component declared in another
   * of its processes is reached at that app, not at a process that never starts.
   */
  public const val PROPERTY_DEVICE_ONE_PROCESS: String = "composeai.simulator.device.oneProcess"

  /** The app's processes, comma-separated, its default one first, when it has several. */
  public const val PROPERTY_PROCESSES: String = "composeai.simulator.processes"

  /** This JVM's process name, when it is one of an app's processes other than its default one. */
  public const val PROPERTY_PROCESS: String = "composeai.simulator.process"

  /** The data directory an app's processes share. */
  public const val PROPERTY_PROCESS_DATA: String = "composeai.simulator.process.data"

  /** The `/sdcard` directory the apps of one device share. */
  public const val PROPERTY_DEVICE_SDCARD: String = "composeai.simulator.device.sdcard"

  /** Set for each app but a device's first: it starts in the background (`DeviceApps`). */
  public const val PROPERTY_DEVICE_BACKGROUND: String = "composeai.simulator.device.background"

  /** Comma-separated `SimulatorPlugin.id()` values disabled for this simulator JVM. */
  public const val PROPERTY_DISABLE_PLUGINS: String = "composeai.simulator.disablePlugins"

  /**
   * Resolves `--plugin` entries (`AppSimulatorLaunch.plugins`): each entry is a `.jar` file or a
   * directory whose immediate `.jar` files are loaded in sorted order. Fails if a path is missing
   * or is a non-jar file.
   */
  public fun resolvePluginJars(paths: List<File>): List<File> {
    if (paths.isEmpty()) return emptyList()
    val out = ArrayList<File>()
    val seen = HashSet<File>()
    for (raw in paths) {
      val path = raw.absoluteFile
      when {
        path.isDirectory -> {
          val jars =
            path
              .listFiles { f -> f.isFile && f.name.endsWith(".jar", ignoreCase = true) }
              .orEmpty()
              .sortedBy { it.name }
          for (jar in jars) {
            if (seen.add(jar.canonicalFile)) out.add(jar)
          }
        }
        path.isFile -> {
          require(path.name.endsWith(".jar", ignoreCase = true)) {
            "simulator plugin must be a .jar file or directory of jars: ${path.path}"
          }
          if (seen.add(path.canonicalFile)) out.add(path)
        }
        else -> {
          throw IllegalArgumentException("simulator plugin path does not exist: ${path.path}")
        }
      }
    }
    return out
  }

  /**
   * The simulator's heap when the caller sets none: an eighth of the machine, between 768 MB and 2
   * GB. The JVM's own default, a quarter of the machine, lets G1 grow far past an app's live set
   * (about 120 MB for Confetti and Now in Android) before it collects, and a pair runs two.
   */
  public fun defaultMaxHeap(physicalMemoryBytes: Long?): String {
    val mb = (physicalMemoryBytes ?: 0L) / (1L shl 20) / 8
    return "${mb.coerceIn(768L, 2048L)}m"
  }

  /** Robolectric's settings every simulator runs with, then its display and form factor. */
  public fun baseProperties(
    sdk: Int,
    qualifiers: String,
    formFactor: String,
  ): LinkedHashMap<String, String> =
    linkedMapOf(
      "robolectric.logging.enabled" to "true",
      "robolectric.logging" to "stdout",
      "robolectric.createActivityContexts" to "true",
      "robolectric.useEmbeddedViewRoot" to "true",
      "robolectric.deviceconfig.sdk" to sdk.toString(),
      PROPERTY_QUALIFIERS to qualifiers,
      PROPERTY_FORM_FACTOR to formFactor,
    )

  /** The two system properties that pair a simulator through a [DataLayerHub] on [hubPort]. */
  public fun dataLayerProperties(hubPort: Int, device: String): Map<String, String> =
    dataLayerProperties(hubPort.toString(), device)

  /**
   * As the port's, for a hub at [hubAddress]: its port, or its Unix socket's absolute path
   * ([DataLayerHub.address]).
   */
  public fun dataLayerProperties(hubAddress: String, device: String): Map<String, String> =
    LaunchManifest.DataLayer.of(hubAddress, device).properties()

  /** Where `:simulator-core`'s `DataExtractors` reads the extractor jars from. */
  public const val PROPERTY_EXTRACTORS_DIR: String = "composeai.cli.libExtractorsDir"

  /** `lib-extractors/` of the distribution whose `lib-simulator/` is on [classpath], if any is. */
  internal fun extractorsDir(classpath: List<File>): File? =
    classpath
      .firstOrNull { it.parentFile?.name == "lib-simulator" }
      ?.parentFile
      ?.resolveSibling("lib-extractors")

  /**
   * The launched JVM's command line. Pure, for tests.
   *
   * @param classpath `lib-simulator/`, the Robolectric sidecar and `android.jar`; its
   *   `simulator-host` jar is also the JVM's agent, which lets a reload redefine changed classes.
   * @param classes the APK's converted classes, then any extra jars.
   * @param properties every system property, in the order they are passed.
   */
  public fun command(
    java: File,
    classpath: List<File>,
    apk: File,
    classes: List<File>,
    robolectricJvmArgs: List<String>,
    properties: Map<String, String>,
    maxHeap: String? = null,
    libraryPath: List<String> = emptyList(),
    jvmOptions: List<String> = emptyList(),
    headless: Boolean = true,
  ): List<String> =
    jvmCommand(
      java,
      classpath,
      listOf(apk) + classes,
      robolectricJvmArgs,
      properties,
      maxHeap,
      libraryPath,
      jvmOptions,
      headless,
    )

  /**
   * A pooled simulator JVM's command line: [command]'s, with no app. It builds the sandbox for
   * [properties]' SDK, loads the framework's classes, prints `{"event":"pooled"}`, and waits for
   * [bindLine] on its stdin. What it was started with is fixed for the app it is given: the SDK,
   * the device, the heap, and every property the sandbox reads as it is built. Pure, for tests.
   */
  public fun pooledCommand(
    java: File,
    classpath: List<File>,
    robolectricJvmArgs: List<String>,
    properties: Map<String, String>,
    maxHeap: String? = null,
    jvmOptions: List<String> = emptyList(),
    headless: Boolean = true,
  ): List<String> =
    jvmCommand(
      java,
      classpath,
      emptyList(),
      robolectricJvmArgs,
      properties + (PROPERTY_POOLED to "true"),
      maxHeap,
      emptyList(),
      jvmOptions,
      headless,
    )

  /**
   * The line that gives a pooled JVM its app: the APK, its converted classes, and the session's
   * properties, set before anything of the app loads. [libraryPath] (the app's native libraries, as
   * [command] takes it) becomes `java.library.path`, which the sandbox reads where a launch's JVM
   * would have, unless [properties] sets it, as on a cold launch's command line.
   */
  public fun bindLine(
    apk: File,
    classes: List<File>,
    properties: Map<String, String>,
    libraryPath: List<String> = emptyList(),
  ): String = buildJsonObject {
    put(
      "bind",
      buildJsonObject {
        put("apk", apk.path)
        put("classes", buildJsonArray { classes.forEach { add(JsonPrimitive(it.path)) } })
        put(
          "properties",
          buildJsonObject {
            // As on a cold command line, a launch's own properties come last and win.
            if (libraryPath.isNotEmpty() && "java.library.path" !in properties) {
              put("java.library.path", libraryPath.joinToString(File.pathSeparator))
            }
            for ((key, value) in properties) put(key, value)
          },
        )
      },
    )
  }
    .toString()

  /** What a pooled JVM prints once it is ready for [bindLine]. */
  public const val EVENT_POOLED: String = "pooled"

  /** Set on a pooled JVM ([pooledCommand]); `:simulator-core`'s `PooledBind` reads it. */
  public const val PROPERTY_POOLED: String = "composeai.simulator.pooled"

  private val FORWARDED_UI_PROPERTIES = listOf("sun.java2d.uiScale", "composeai.ui.extraScale")

  private fun jvmCommand(
    java: File,
    classpath: List<File>,
    launchArgs: List<File>,
    robolectricJvmArgs: List<String>,
    properties: Map<String, String>,
    maxHeap: String?,
    libraryPath: List<String>,
    jvmOptions: List<String>,
    headless: Boolean,
  ): List<String> = buildList {
    add(java.path)
    addAll(robolectricJvmArgs)
    maxHeap?.let { add("-Xmx$it") }
    addAll(JVM_ARGS)
    if (libraryPath.isNotEmpty()) {
      add("-Djava.library.path=${libraryPath.joinToString(File.pathSeparator)}")
    }
    addAll(cdsAndAotArgs())
    addAll(jvmOptions)
    add("--enable-native-access=ALL-UNNAMED")
    classpath
      .firstOrNull { it.name.startsWith(HOST_JAR_PREFIX) }
      ?.let { add("-javaagent:${it.path}") }
    // NetworkGate wraps java.net's socket and resolver, so the simulated network decides what the
    // app's real traffic reaches.
    add("--add-opens=java.base/java.net=ALL-UNNAMED")
    if (headless) add("-Djava.awt.headless=true")
    for ((key, value) in properties) add("-D$key=$value")
    // The host's UI scale as the CLI worked it out (Linux: a whole number for Java, and the
    // fraction it drops), so the device window's menus and zoom match the desktop's.
    if (!headless) {
      for (key in FORWARDED_UI_PROPERTIES) {
        if (key !in properties) System.getProperty(key)?.let { add("-D$key=$it") }
      }
    }
    // The `data` command's extractor jars, `lib-extractors/` beside `lib-simulator/`: named, so a
    // sandbox that reads only the paths its command names reads them too.
    if (PROPERTY_EXTRACTORS_DIR !in properties) {
      extractorsDir(classpath)?.let { add("-D$PROPERTY_EXTRACTORS_DIR=${it.path}") }
    }
    add("-cp")
    add(classpath.joinToString(File.pathSeparator) { it.path })
    add(LAUNCH_MAIN)
    launchArgs.forEach { add(it.path) }
  }

  /**
   * Optional Dynamic AppCDS (JDK 21) or Project Leyden AOT cache (JDK 24+) flags, controlled by
   * `ANDROID_SIMULATOR_CDS_ARCHIVE` / `ANDROID_SIMULATOR_CDS_RECORD` or
   * `ANDROID_SIMULATOR_AOT_CACHE` / `ANDROID_SIMULATOR_AOT_RECORD` (and matching
   * `composeai.simulator.*` system properties).
   */
  private fun cdsAndAotArgs(): List<String> = buildList {
    val aotCache =
      System.getProperty("composeai.simulator.aotCache")
        ?: System.getenv("ANDROID_SIMULATOR_AOT_CACHE")
    val aotRecord =
      (System.getProperty("composeai.simulator.aotRecord")
          ?: System.getenv("ANDROID_SIMULATOR_AOT_RECORD"))
        .equals("true", ignoreCase = true)
    if (!aotCache.isNullOrBlank()) {
      if (aotRecord) {
        add("-XX:AOTMode=record")
        add("-XX:AOTConfiguration=$aotCache.conf")
      } else if (File(aotCache).isFile) {
        add("-XX:AOTCache=$aotCache")
      }
      return@buildList
    }
    val cdsArchive =
      System.getProperty("composeai.simulator.cdsArchive")
        ?: System.getenv("ANDROID_SIMULATOR_CDS_ARCHIVE")
    val cdsRecord =
      (System.getProperty("composeai.simulator.cdsRecord")
          ?: System.getenv("ANDROID_SIMULATOR_CDS_RECORD"))
        .equals("true", ignoreCase = true)
    if (!cdsArchive.isNullOrBlank()) {
      if (cdsRecord) {
        add("-XX:ArchiveClassesAtExit=$cdsArchive")
      } else if (File(cdsArchive).isFile) {
        add("-XX:SharedArchiveFile=$cdsArchive")
      }
    }
  }
}
