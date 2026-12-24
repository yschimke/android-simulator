package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.io.composeAiCacheDir
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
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
      "-XX:CICompilerCount=1",
      "-XX:ReservedCodeCacheSize=64m",
      "-XX:+UseCompressedOops",
      "-XX:+UnlockDiagnosticVMOptions",
      "-XX:-BytecodeVerificationRemote",
      "-XX:SoftRefLRUPolicyMSPerMB=0",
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
   * A paired watch's network, from the launch's [network] (the phone's): `wear`, which chooses as
   * Wear OS does: Bluetooth through its phone, else Wi-Fi, else LTE where the watch has it (`lte`).
   * Airplane mode is both devices'. A phone that is `offline` or `captive` has no Wi-Fi the watch
   * could join either (`no-wifi`). A state file's `devices.watch.network` changes any of it.
   */
  public fun pairedWatchNetwork(network: String?): String =
    network
      .orEmpty()
      .split(',')
      .map { it.trim() }
      .let { named ->
        listOfNotNull(
            "wear",
            "lte".takeIf { it in named },
            "no-wifi".takeIf { named.any { it in setOf("offline", "captive", "no-wifi") } },
            "airplane".takeIf { it in named },
          )
          .joinToString(",")
      }

  /** Default startup location: a city name (e.g. `London`), `lat,lng`, or `none`. */
  public const val PROPERTY_LOCATION: String = "composeai.simulator.location"

  /**
   * `--state`: what the simulator is set to before the app starts, as JSON (starting with `{`) or
   * the path of a JSON file.
   */
  public const val PROPERTY_STATE: String = "composeai.simulator.state"

  /** `--firebase-emulator`: the Firebase emulators the app's SDKs use, as that flag names them. */
  public const val PROPERTY_FIREBASE_EMULATORS: String = "composeai.simulator.firebase.emulators"
  /** `--firebase-live`: `true` lets the app reach the real Firebase, refused otherwise. */
  public const val PROPERTY_FIREBASE_LIVE: String = "composeai.simulator.firebase.live"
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

  /** The EGL that LWJGL loads for `:simulator-core`'s `HostGl`. */
  internal const val PROPERTY_EGL_LIBRARY: String = "org.lwjgl.egl.libname"

  /**
   * The distribution's own `libEGL` for [platform] ([HostNatives.platformToken]), beside the
   * `lib-simulator/` on [classpath]: ANGLE on macOS, which has no EGL. Null where there is none.
   */
  internal fun angleLibrary(classpath: List<File>, platform: String?): File? =
    platform
      ?.let { extractorsDir(classpath)?.resolveSibling("lib-angle/$it/libEGL.dylib") }
      ?.takeIf { it.isFile }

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

  /**
   * Set to `"true"` when the launch needs `-javaagent` for live-reload hot-swap (`--project`).
   * HotSpot disables Project Leyden AOT caches and Dynamic AppCDS when `-javaagent` is present, so
   * launches that do not hot-swap omit `-javaagent` whenever an AOT/CDS cache is active.
   */
  public const val PROPERTY_HOT_SWAP: String = "composeai.simulator.hotSwap"

  /** Environment variable overriding the Project Leyden AOT cache path (or `"off"` to disable). */
  public const val ENV_AOT_CACHE: String = "ANDROID_SIMULATOR_AOT_CACHE"

  /** System property pointing at an offline-flattened `android-all` jar (`FrameworkFlattener`). */
  public const val PROPERTY_FLAT_FRAMEWORK_JAR: String = "composeai.simulator.flatFrameworkJar"

  /**
   * Environment variable disabling (`0` / `false` / `off`) or overriding the flat framework jar.
   */
  public const val ENV_FLAT_FRAMEWORK: String = "ANDROID_SIMULATOR_FLAT_FRAMEWORK"

  private val FORWARDED_UI_PROPERTIES = listOf("sun.java2d.uiScale", "composeai.ui.extraScale")

  private val IS_LINUX: Boolean = System.getProperty("os.name", "").lowercase().contains("linux")

  private val inFlightAotTraining = ConcurrentHashMap.newKeySet<String>()

  /**
   * Reads the feature version (e.g. `21`, `24`) from the `release` file of [java]'s JDK home, or
   * null when [java] has no readable `release` file.
   */
  public fun javaFeatureVersion(java: File): Int? {
    val binary = if (java.isFile) runCatching { java.canonicalFile }.getOrDefault(java) else java
    val home = binary.parentFile?.parentFile ?: return null
    val release = File(home, "release")
    if (!release.isFile) return null
    return runCatching {
      release
        .readLines()
        .first { it.startsWith("JAVA_VERSION=") }
        .substringAfter('=')
        .trim('"')
        .split('.', '-', '+')
        .first()
        .toInt()
    }
      .getOrNull()
  }

  /**
   * Default Project Leyden AOT cache location for [java] and [classpath] on JDK 24+, or null on
   * older JDKs. Prefers a pre-baked `<distDir>/simulator-jdk<feature>.aot` beside `lib-simulator/`
   * when present (as in `sim-guest`), else
   * `<cache>/simulator/aot/simulator-jdk<feature>-<hash>.aot`.
   */
  public fun defaultAotCacheFile(java: File, classpath: List<File>): File? {
    val feature = javaFeatureVersion(java) ?: return null
    if (feature < 24) return null
    val distDir =
      classpath.firstOrNull { it.parentFile?.name == "lib-simulator" }?.parentFile?.parentFile
    if (distDir != null) {
      val prebaked = File(distDir, "simulator-jdk$feature.aot")
      if (prebaked.isFile) return prebaked
    }
    val digest = MessageDigest.getInstance("SHA-256")
    for (entry in classpath) {
      digest.update(entry.name.toByteArray())
      digest.update(0)
      digest.update(entry.length().toString().toByteArray())
      digest.update(0)
      digest.update(entry.lastModified().toString().toByteArray())
      digest.update('\n'.code.toByte())
    }
    val hash = digest.digest().take(8).joinToString("") { "%02x".format(it) }
    return File(composeAiCacheDir("simulator/aot"), "simulator-jdk$feature-$hash.aot")
  }

  /**
   * Default offline-flattened framework jar location for [classpath] and [sdk]. Prefers a pre-baked
   * `<distDir>/android-all-flat-<sdk>.jar` beside `lib-simulator/` (as in `sim-guest`), else
   * `<cache>/simulator/flat/android-all-flat-<sdk>-<hash>.jar`.
   */
  public fun defaultFlatFrameworkFile(classpath: List<File>, sdk: Int = 37): File {
    val distDir =
      classpath.firstOrNull { it.parentFile?.name == "lib-simulator" }?.parentFile?.parentFile
    if (distDir != null) {
      val distRoot = distDir.toPath().toAbsolutePath().normalize()
      // The pre-baked jar was flattened against this distribution's own shadow jars only. Any
      // extra classpath jar (e.g. --plugin) may contribute additional shadows, so fall through to
      // the classpath-hashed cache path instead of reusing the pre-baked jar.
      val hasExtraJars = classpath.any { entry ->
        entry.name != "android.jar" &&
          !entry.toPath().toAbsolutePath().normalize().startsWith(distRoot)
      }
      if (!hasExtraJars) {
        val prebaked = File(distDir, "android-all-flat-$sdk.jar")
        if (prebaked.isFile) return prebaked
      }
    }
    val digest = MessageDigest.getInstance("SHA-256")
    for (entry in classpath) {
      digest.update(entry.name.toByteArray())
      digest.update(0)
      digest.update(entry.length().toString().toByteArray())
      digest.update(0)
      digest.update(entry.lastModified().toString().toByteArray())
      digest.update('\n'.code.toByte())
    }
    val hash = digest.digest().take(8).joinToString("") { "%02x".format(it) }
    return File(composeAiCacheDir("simulator/flat"), "android-all-flat-$sdk-$hash.jar")
  }

  /**
   * Runs `dev.apksim.FrameworkFlattener` offline to rewrite unshadowed Robolectric trampolines in
   * [frameworkJar] into [outFile] (or [defaultFlatFrameworkFile]), scanning all shadow jars on
   * [classpath].
   */
  public fun flattenFramework(
    java: File,
    classpath: List<File>,
    frameworkJar: File,
    outFile: File? = null,
    sdk: Int = 37,
  ): File {
    require(frameworkJar.isFile) { "framework jar not found: ${frameworkJar.path}" }
    val target = outFile ?: defaultFlatFrameworkFile(classpath, sdk)
    target.parentFile?.mkdirs()
    val scanJars = classpath.filter {
      it.isFile &&
        it.name.endsWith(".jar") &&
        it.name != "android.jar" &&
        !it.name.startsWith("android-all-instrumented-") &&
        !it.name.startsWith("nativeruntime-dist-")
    }
    val cmd = buildList {
      add(java.path)
      add("-Xmx1g")
      add("-cp")
      add(classpath.joinToString(File.pathSeparator) { it.path })
      add("dev.apksim.FrameworkFlattener")
      add(frameworkJar.absolutePath)
      add(target.absolutePath)
      scanJars.forEach { add(it.absolutePath) }
    }
    runAotStep("flatten-framework", cmd)
    check(target.isFile && target.length() > 0L) {
      "FrameworkFlattener produced no jar at ${target.path}"
    }
    return target
  }

  /**
   * Trains a JDK 24+ Project Leyden AOT cache (`-XX:AOTMode=record` followed by
   * `-XX:AOTMode=create`) using a framework-only warmup run (`-Dcomposeai.simulator.trainAot=true`)
   * and atomically moves it to [outFile] (or [defaultAotCacheFile]).
   */
  public fun trainAotCache(
    java: File,
    classpath: List<File>,
    robolectricJvmArgs: List<String> = ROBOLECTRIC_JVM_ARGS,
    properties: Map<String, String> = emptyMap(),
    outFile: File? = null,
    maxHeap: String? = null,
    sdk: Int = 37,
  ): File {
    val feature = javaFeatureVersion(java)
    require(feature != null && feature >= 24) {
      "AOT cache training requires JDK 24+, got ${feature ?: "unknown"} (${java.path})"
    }
    val target =
      outFile
        ?: defaultAotCacheFile(java, classpath)
        ?: error("cannot resolve default AOT cache path for ${java.path}")
    target.parentFile?.mkdirs()
    val lockFile = File("${target.path}.lock")
    RandomAccessFile(lockFile, "rw").use { raf ->
      raf.channel.lock().use {
        if (outFile == null && target.isFile) return target
        val pid = ProcessHandle.current().pid()
        val tmpConf = File(target.parentFile, "${target.name}.$pid.conf")
        val tmpAot = File(target.parentFile, "${target.name}.$pid.tmp")
        try {
          val trainProps =
            LinkedHashMap<String, String>().apply {
              putAll(baseProperties(sdk, "w360dp-h640dp-hdpi", "phone"))
              putAll(properties)
              if (sdk == 37 && "composeai.simulator.singleShadowMap" !in this) {
                val singleShadow =
                  System.getProperty("composeai.simulator.singleShadowMap")
                    ?: System.getenv("ANDROID_SIMULATOR_SINGLE_SHADOW_MAP")
                put("composeai.simulator.singleShadowMap", singleShadow ?: "true")
              }
              put("composeai.simulator.trainAot", "true")
              put("composeai.simulator.aotCache", "off")
            }
          val baseHead = buildList {
            add(java.path)
            addAll(robolectricJvmArgs)
            maxHeap?.let { add("-Xmx$it") }
            addAll(JVM_ARGS)
            if (IS_LINUX) add("-XX:TrimNativeHeapInterval=5000")
          }
          val baseTail = buildList {
            add("--enable-native-access=ALL-UNNAMED")
            add("--add-opens=java.base/java.net=ALL-UNNAMED")
            add("-Djava.awt.headless=true")
            for ((key, value) in trainProps) add("-D$key=$value")
            if (PROPERTY_FLAT_FRAMEWORK_JAR !in trainProps) {
              resolveFlatFrameworkFile(classpath, trainProps)?.let {
                add("-D$PROPERTY_FLAT_FRAMEWORK_JAR=${it.path}")
              }
            }
            if (PROPERTY_EXTRACTORS_DIR !in trainProps) {
              extractorsDir(classpath)?.let { add("-D$PROPERTY_EXTRACTORS_DIR=${it.path}") }
            }
            add("-cp")
            add(classpath.joinToString(File.pathSeparator) { it.path })
            add(LAUNCH_MAIN)
          }
          val recordCmd =
            baseHead +
              listOf("-XX:AOTMode=record", "-XX:AOTConfiguration=${tmpConf.path}") +
              baseTail
          runAotStep("record", recordCmd)
          check(tmpConf.isFile && tmpConf.length() > 0L) {
            "AOT record step produced no configuration at ${tmpConf.path}"
          }
          val createCmd =
            baseHead +
              listOf(
                "-XX:AOTMode=create",
                "-XX:AOTConfiguration=${tmpConf.path}",
                "-XX:AOTCache=${tmpAot.path}",
              ) +
              baseTail
          runAotStep("create", createCmd)
          check(tmpAot.isFile && tmpAot.length() > 0L) {
            "AOT create step produced no cache at ${tmpAot.path}"
          }
          try {
            Files.move(
              tmpAot.toPath(),
              target.toPath(),
              StandardCopyOption.ATOMIC_MOVE,
              StandardCopyOption.REPLACE_EXISTING,
            )
          } catch (_: Exception) {
            Files.move(tmpAot.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
          }
          return target
        } finally {
          tmpConf.delete()
          tmpAot.delete()
        }
      }
    }
  }

  /**
   * Starts background training of the default JDK 24+ AOT cache when running on JDK 24+, AOT is not
   * disabled, and the cache does not yet exist. No-op otherwise.
   */
  public fun maybeTrainAotCacheInBackground(
    java: File,
    classpath: List<File>,
    robolectricJvmArgs: List<String> = ROBOLECTRIC_JVM_ARGS,
    properties: Map<String, String> = emptyMap(),
    maxHeap: String? = null,
    sdk: Int = 37,
  ) {
    if (isAotDisabled(properties)) return
    val target = defaultAotCacheFile(java, classpath) ?: return
    if (target.isFile) return
    val key = target.absolutePath
    if (!inFlightAotTraining.add(key)) return
    val thread =
      Thread(
        {
          try {
            trainAotCache(
              java = java,
              classpath = classpath,
              robolectricJvmArgs = robolectricJvmArgs,
              properties = properties,
              outFile = target,
              maxHeap = maxHeap,
              sdk = sdk,
            )
          } catch (t: Throwable) {
            System.err.println("android-simulator: background AOT training skipped: ${t.message}")
          } finally {
            inFlightAotTraining.remove(key)
          }
        },
        "simulator-aot-train",
      )
    thread.isDaemon = true
    thread.start()
  }

  private fun runAotStep(step: String, command: List<String>) {
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val exit = process.waitFor()
    if (exit != 0) {
      throw IllegalStateException(
        "AOT $step failed (exit $exit):\n${output.lines().takeLast(40).joinToString("\n")}",
      )
    }
  }

  private fun isAotDisabled(properties: Map<String, String>): Boolean {
    val aotSetting =
      properties["composeai.simulator.aotCache"]
        ?: System.getProperty("composeai.simulator.aotCache")
        ?: System.getenv(ENV_AOT_CACHE)
    return aotSetting.equals("off", ignoreCase = true) ||
      aotSetting.equals("none", ignoreCase = true) ||
      aotSetting.equals("false", ignoreCase = true)
  }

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
    if (IS_LINUX && (javaFeatureVersion(java) ?: 0) >= 22) {
      add("-XX:TrimNativeHeapInterval=5000")
    }
    if (libraryPath.isNotEmpty()) {
      add("-Djava.library.path=${libraryPath.joinToString(File.pathSeparator)}")
    }
    val aotOrCds = cdsAndAotArgs(java, classpath, properties)
    addAll(aotOrCds)
    addAll(jvmOptions)
    add("--enable-native-access=ALL-UNNAMED")
    // HotSpot disables Project Leyden AOT caches and Dynamic AppCDS when -javaagent is present, so
    // only attach the hot-swap agent when no AOT/CDS cache is active.
    if (aotOrCds.isEmpty()) {
      classpath
        .firstOrNull { it.name.startsWith(HOST_JAR_PREFIX) }
        ?.let { add("-javaagent:${it.path}") }
    }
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
    if (PROPERTY_FLAT_FRAMEWORK_JAR !in properties) {
      resolveFlatFrameworkFile(classpath, properties)?.let {
        add("-D$PROPERTY_FLAT_FRAMEWORK_JAR=${it.path}")
      }
    }
    if (PROPERTY_EXTRACTORS_DIR !in properties) {
      extractorsDir(classpath)?.let { add("-D$PROPERTY_EXTRACTORS_DIR=${it.path}") }
    }
    // One the caller names (`--jvm-opt`) is the one used.
    if (
      PROPERTY_EGL_LIBRARY !in properties &&
        jvmOptions.none { it.startsWith("-D$PROPERTY_EGL_LIBRARY=") }
    ) {
      angleLibrary(classpath, HostNatives.currentPlatformToken())?.let {
        add("-D$PROPERTY_EGL_LIBRARY=${it.path}")
      }
    }
    add("-cp")
    add(classpath.joinToString(File.pathSeparator) { it.path })
    add(LAUNCH_MAIN)
    launchArgs.forEach { add(it.path) }
  }

  private fun resolveFlatFrameworkFile(
    classpath: List<File>,
    properties: Map<String, String>,
  ): File? {
    val setting =
      properties["composeai.simulator.flatFramework"]
        ?: System.getProperty("composeai.simulator.flatFramework")
        ?: System.getenv(ENV_FLAT_FRAMEWORK)
    if (
      setting.equals("0", ignoreCase = true) ||
        setting.equals("false", ignoreCase = true) ||
        setting.equals("off", ignoreCase = true)
    ) {
      return null
    }
    val sdk = properties["robolectric.deviceconfig.sdk"]?.toIntOrNull() ?: return null
    val candidate =
      setting
        ?.takeIf { it.isNotBlank() && !it.equals("true", ignoreCase = true) && it != "1" }
        ?.let(::File) ?: defaultFlatFrameworkFile(classpath, sdk)
    return candidate.takeIf(File::isFile)
  }

  /**
   * Project Leyden AOT cache (JDK 24+, enabled by default unless `ANDROID_SIMULATOR_AOT_CACHE=off`)
   * or optional Dynamic AppCDS (JDK 21, via `ANDROID_SIMULATOR_CDS_ARCHIVE` /
   * `ANDROID_SIMULATOR_CDS_RECORD`). Skipped when [PROPERTY_HOT_SWAP] is `"true"` so `-javaagent`
   * remains active for live reload.
   */
  private fun cdsAndAotArgs(
    java: File,
    classpath: List<File>,
    properties: Map<String, String>,
  ): List<String> = buildList {
    if (properties[PROPERTY_HOT_SWAP].equals("true", ignoreCase = true)) return@buildList
    val aotSetting =
      properties["composeai.simulator.aotCache"]
        ?: System.getProperty("composeai.simulator.aotCache")
        ?: System.getenv(ENV_AOT_CACHE)
    val aotDisabled =
      aotSetting.equals("off", ignoreCase = true) ||
        aotSetting.equals("none", ignoreCase = true) ||
        aotSetting.equals("false", ignoreCase = true)
    if (!aotDisabled) {
      val aotRecord =
        (properties["composeai.simulator.aotRecord"]
            ?: System.getProperty("composeai.simulator.aotRecord")
            ?: System.getenv("ANDROID_SIMULATOR_AOT_RECORD"))
          .equals("true", ignoreCase = true)
      val target =
        aotSetting?.takeIf { it.isNotBlank() }?.let(::File) ?: defaultAotCacheFile(java, classpath)
      if (target != null) {
        if (aotRecord) {
          add("-XX:AOTMode=record")
          add("-XX:AOTConfiguration=${target.path}.conf")
          return@buildList
        } else if (target.isFile) {
          add("-XX:AOTCache=${target.path}")
          add("-XX:ArchiveRelocationMode=0")
          return@buildList
        }
      }
    }
    val cdsArchive =
      properties["composeai.simulator.cdsArchive"]
        ?: System.getProperty("composeai.simulator.cdsArchive")
        ?: System.getenv("ANDROID_SIMULATOR_CDS_ARCHIVE")
    val cdsRecord =
      (properties["composeai.simulator.cdsRecord"]
          ?: System.getProperty("composeai.simulator.cdsRecord")
          ?: System.getenv("ANDROID_SIMULATOR_CDS_RECORD"))
        .equals("true", ignoreCase = true)
    if (!cdsArchive.isNullOrBlank()) {
      if (cdsRecord) {
        add("-XX:ArchiveClassesAtExit=$cdsArchive")
      } else if (File(cdsArchive).isFile) {
        add("-XX:SharedArchiveFile=$cdsArchive")
        add("-XX:ArchiveRelocationMode=0")
      }
    }
  }

  /**
   * Read-only archive and flat-framework files emitted before [LAUNCH_MAIN] on [command], for
   * callers whose sandbox mounts only explicit read paths.
   */
  internal fun archiveReadFiles(command: List<String>): List<File> =
    command
      .takeWhile { it != LAUNCH_MAIN }
      .mapNotNull { arg ->
        when {
          arg.startsWith("-XX:AOTCache=") -> File(arg.removePrefix("-XX:AOTCache="))
          arg.startsWith("-XX:SharedArchiveFile=") ->
            File(arg.removePrefix("-XX:SharedArchiveFile="))
          arg.startsWith("-D$PROPERTY_FLAT_FRAMEWORK_JAR=") ->
            File(arg.removePrefix("-D$PROPERTY_FLAT_FRAMEWORK_JAR="))
          else -> null
        }?.takeIf(File::isFile)
      }
}
