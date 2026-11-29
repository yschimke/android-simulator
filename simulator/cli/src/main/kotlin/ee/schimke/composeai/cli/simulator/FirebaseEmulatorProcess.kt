package ee.schimke.composeai.cli.simulator

import java.io.Closeable
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Resolves `--firebase-emulator <spec>` for `compose-preview android-simulator`, and optionally
 * starts and tears down `firebase emulators:start` when `<spec>` is a `firebase.json` file (or a
 * directory containing one) or a comma-separated list of bare service names (such as `auth` or
 * `auth,firestore`) and no Emulator Hub is already listening with those services.
 */
internal class FirebaseEmulatorProcess(
  /** Serialized config string passed to `-Dcomposeai.simulator.firebase.emulators`. */
  val emulatorSpec: String,
  /** Optional Firebase project ID passed to `-Dcomposeai.simulator.firebase.project`. */
  val projectId: String?,
  private val process: Process? = null,
  private val tempDir: File? = null,
) : Closeable {

  private val shutdownHook: Thread? =
    if (process != null || tempDir != null) {
      Thread(
          {
            process?.let(::stopProcessTree)
            tempDir?.deleteRecursively()
          },
          "compose-preview-firebase-emulator-shutdown",
        )
        .also { Runtime.getRuntime().addShutdownHook(it) }
    } else null

  override fun close() {
    shutdownHook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
    process?.let(::stopProcessTree)
    tempDir?.deleteRecursively()
  }

  companion object {
    const val DEFAULT_PROJECT_ID = "demo-simulator"
    const val DEFAULT_HUB_HOST = "127.0.0.1"
    const val DEFAULT_HUB_PORT = 4400
    private const val STARTUP_TIMEOUT_MS = 60_000L
    private const val POLL_INTERVAL_MS = 300L

    internal val KNOWN_SERVICES: Map<String, Int> =
      linkedMapOf(
        "auth" to 9099,
        "firestore" to 8080,
        "database" to 9000,
        "storage" to 9199,
        "functions" to 5001,
        "dataconnect" to 9399,
      )

    private val SERVICE_ALIASES: Map<String, String> =
      mapOf("rtdb" to "database", "realtime-database" to "database")

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Resolves `--firebase-emulator <spec>`:
     * - `auto`, `hub=...`, or `service=host:port,...`: connects to an already-running suite.
     * - bare service name(s), e.g. `auth` or `auth,firestore`: reuses an already-running Hub that
     *   serves them, or writes a temporary `firebase.json` and spawns `firebase emulators:start
     *   --only <services>`.
     * - path to `firebase.json` (or a directory containing it): reuses an already-running Hub on
     *   its configured port, or spawns `firebase emulators:start` and waits for the Hub to come up.
     */
    fun resolve(
      spec: String,
      projectId: String?,
      verbose: Boolean = false,
      firebaseBinary: String? = null,
      firebaseCommand: List<String> = firebaseBinary?.let(::listOf) ?: findFirebaseCommand(),
      inferredProjectId: String? = null,
    ): FirebaseEmulatorProcess {
      val trimmed = spec.trim()
      val inferred = inferredProjectId?.takeIf { it.isNotBlank() }
      val configFile = resolveFirebaseJsonFile(trimmed)
      if (configFile != null) {
        val parsed = parseFirebaseJson(configFile)
        val explicitProject =
          projectId?.takeIf { it.isNotBlank() }
            ?: readDefaultProjectFromFirebaserc(configFile)
            ?: inferred
        return startOrReuse(
          configFile = configFile,
          hubHost = parsed.hubHost,
          hubPort = parsed.hubPort,
          configuredServices = parsed.configuredServices,
          explicitProject = explicitProject,
          onlyServices = emptySet(),
          verbose = verbose,
          firebaseCommand = firebaseCommand,
          tempDir = null,
        )
      }

      val bareServices = parseBareServices(trimmed)
      if (bareServices != null) {
        val explicitProject = projectId?.takeIf { it.isNotBlank() } ?: inferred
        val existing = probeHub(DEFAULT_HUB_HOST, DEFAULT_HUB_PORT)
        if (existing != null && hasAllConfiguredServices(existing, bareServices)) {
          if (verbose) {
            System.err.println(
              "compose-preview android-simulator: reusing running Firebase Emulator Hub at $DEFAULT_HUB_HOST:$DEFAULT_HUB_PORT",
            )
          }
          return FirebaseEmulatorProcess(
            emulatorSpec =
              hubSpecJson(explicitProject, DEFAULT_HUB_HOST, DEFAULT_HUB_PORT, existing),
            projectId = explicitProject,
          )
        }
        val tempDir = Files.createTempDirectory("android-simulator-firebase").toFile()
        val hubPort = pickPort(DEFAULT_HUB_PORT)
        val servicePorts = bareServices.associateWith { pickPort(KNOWN_SERVICES.getValue(it)) }
        val generated = File(tempDir, "firebase.json")
        generated.writeText(generateFirebaseJson(hubPort, servicePorts))
        return try {
          startOrReuse(
            configFile = generated,
            hubHost = DEFAULT_HUB_HOST,
            hubPort = hubPort,
            configuredServices = bareServices,
            explicitProject = explicitProject,
            onlyServices = bareServices,
            verbose = verbose,
            firebaseCommand = firebaseCommand,
            tempDir = tempDir,
          )
        } catch (t: Throwable) {
          tempDir.deleteRecursively()
          throw t
        }
      }

      // Explicit spec (`auto`, `hub=...`, `auth=9099,firestore=8080`, or inline JSON).
      val effectiveProject = projectId?.takeIf { it.isNotBlank() } ?: inferred
      return FirebaseEmulatorProcess(emulatorSpec = trimmed, projectId = effectiveProject)
    }

    private fun startOrReuse(
      configFile: File,
      hubHost: String,
      hubPort: Int,
      configuredServices: Set<String>,
      explicitProject: String?,
      onlyServices: Set<String>,
      verbose: Boolean,
      firebaseCommand: List<String>,
      tempDir: File?,
    ): FirebaseEmulatorProcess {
      val cliProject = explicitProject ?: DEFAULT_PROJECT_ID

      // Reuse an already-running Firebase Emulator Hub if one is listening on this port.
      val existing = probeHub(hubHost, hubPort)
      if (existing != null && hasAllConfiguredServices(existing, configuredServices)) {
        tempDir?.deleteRecursively()
        if (verbose) {
          System.err.println(
            "compose-preview android-simulator: reusing running Firebase Emulator Hub at $hubHost:$hubPort",
          )
        }
        return FirebaseEmulatorProcess(
          emulatorSpec = hubSpecJson(explicitProject, hubHost, hubPort, existing),
          projectId = explicitProject,
        )
      }

      val command = buildStartCommand(firebaseCommand, configFile, cliProject, onlyServices)
      if (verbose) {
        System.err.println(
          "compose-preview android-simulator: starting Firebase Emulator Suite: ${command.joinToString(" ")}",
        )
      }
      val builder = ProcessBuilder(command).directory(configFile.parentFile)
      builder.redirectErrorStream(true)
      val proc =
        try {
          builder.start()
        } catch (e: Exception) {
          throw IllegalStateException(
            "failed to start Firebase Emulator Suite (${command.first()}): ${e.message}. " +
              "Install firebase-tools (`npm install -g firebase-tools`) or start emulators " +
              "manually and pass `--firebase-emulator auto`.",
            e,
          )
        }

      val outputTail = StringBuilder()
      val reader =
        Thread(
            {
              proc.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                  if (verbose) System.err.println("[firebase-emulator] $line")
                  synchronized(outputTail) {
                    outputTail.appendLine(line)
                    if (outputTail.length > 8_000) {
                      outputTail.delete(0, outputTail.length - 8_000)
                    }
                  }
                }
              }
            },
            "firebase-emulator-log",
          )
          .apply {
            isDaemon = true
            start()
          }

      val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STARTUP_TIMEOUT_MS)
      while (System.nanoTime() < deadline) {
        val discovered = probeHub(hubHost, hubPort)
        if (discovered != null && hasAllConfiguredServices(discovered, configuredServices)) {
          return FirebaseEmulatorProcess(
            emulatorSpec = hubSpecJson(explicitProject, hubHost, hubPort, discovered),
            projectId = explicitProject,
            process = proc,
            tempDir = tempDir,
          )
        }
        if (!proc.isAlive) {
          reader.join(1_000)
          val log = synchronized(outputTail) { outputTail.toString().trim() }
          throw IllegalStateException(
            "Firebase Emulator Suite exited early (status ${proc.exitValue()}):\n$log",
          )
        }
        Thread.sleep(POLL_INTERVAL_MS)
      }

      stopProcessTree(proc)
      val log = synchronized(outputTail) { outputTail.toString().trim() }
      throw IllegalStateException(
        "timed out waiting for Firebase Emulator Hub at $hubHost:$hubPort after " +
          "${STARTUP_TIMEOUT_MS / 1000}s:\n$log",
      )
    }

    internal data class ParsedFirebaseJson(
      val hubHost: String,
      val hubPort: Int,
      val configuredServices: Set<String>,
    )

    internal fun resolveFirebaseJsonFile(spec: String): File? {
      if (spec.isEmpty() || spec.startsWith("{") || spec.equals("auto", ignoreCase = true)) {
        return null
      }
      if ('=' in spec && !File(spec).exists()) return null
      val candidate = File(spec).absoluteFile
      if (candidate.isFile) return candidate
      if (candidate.isDirectory) {
        val nested = File(candidate, "firebase.json")
        if (nested.isFile) return nested
      }
      if (spec.endsWith(".json", ignoreCase = true)) {
        throw IllegalArgumentException("no such Firebase config file: $candidate")
      }
      return null
    }

    internal fun parseFirebaseJson(file: File): ParsedFirebaseJson {
      val root = json.parseToJsonElement(file.readText()).jsonObject
      val emulators = root["emulators"]?.jsonObject
      val hub = emulators?.get("hub")?.jsonObject
      val hubHost = normalizeHost(hub?.get("host")?.jsonPrimitive?.content)
      val hubPort = hub?.get("port")?.jsonPrimitive?.intOrNull ?: DEFAULT_HUB_PORT
      val services =
        emulators
          ?.keys
          ?.filter {
            it in setOf("auth", "firestore", "database", "storage", "functions", "dataconnect")
          }
          ?.toSet()
          .orEmpty()
      return ParsedFirebaseJson(hubHost, hubPort, services)
    }

    internal fun readDefaultProjectFromFirebaserc(firebaseJson: File): String? {
      val rc = File(firebaseJson.parentFile, ".firebaserc")
      if (!rc.isFile) return null
      return runCatching {
        val root = json.parseToJsonElement(rc.readText()).jsonObject
        root["projects"]?.jsonObject?.get("default")?.jsonPrimitive?.content?.takeIf {
          it.isNotBlank()
        }
      }
        .getOrNull()
    }

    internal fun parseBareServices(spec: String): Set<String>? {
      val trimmed = spec.trim()
      if (
        trimmed.isEmpty() ||
          trimmed.startsWith("{") ||
          trimmed.equals("auto", ignoreCase = true) ||
          '=' in trimmed ||
          File(trimmed).exists()
      ) {
        return null
      }
      val tokens = trimmed.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
      if (tokens.isEmpty()) return null
      val result = linkedSetOf<String>()
      for (token in tokens) {
        val canonical = SERVICE_ALIASES[token] ?: token
        if (canonical !in KNOWN_SERVICES) return null
        result += canonical
      }
      return result
    }

    internal fun generateFirebaseJson(hubPort: Int, servicePorts: Map<String, Int>): String =
      buildJsonObject {
        put(
          "emulators",
          buildJsonObject {
            put(
              "hub",
              buildJsonObject {
                put("host", DEFAULT_HUB_HOST)
                put("port", hubPort)
              },
            )
            for ((service, port) in servicePorts) {
              put(
                service,
                buildJsonObject {
                  put("host", DEFAULT_HUB_HOST)
                  put("port", port)
                },
              )
            }
          },
        )
      }
      .toString()

    internal fun inferProjectIdFromApk(apk: File): String? {
      if (!apk.isFile) return null
      return runCatching {
        ZipFile(apk).use { zip ->
          val entry = zip.getEntry("resources.arsc") ?: return@use null
          val arsc =
            zip.getInputStream(entry).use {
              ApkDwfExtractor.parseResourceTableOrNull(it.readBytes())
            } ?: return@use null
          val candidates =
            arsc.entriesById.values.filter {
              it.typeName == "string" &&
                it.keyName == "project_id" &&
                !it.stringValue.isNullOrBlank()
            }
          (candidates.firstOrNull { it.isDefaultConfig } ?: candidates.firstOrNull())
            ?.stringValue
            ?.trim()
        }
      }
        .getOrNull()
    }

    private fun pickPort(preferred: Int): Int {
      val free = runCatching {
        ServerSocket(preferred, 1, InetAddress.getByName(DEFAULT_HUB_HOST)).use { true }
      }
        .getOrDefault(false)
      if (free) return preferred
      return ServerSocket(0, 1, InetAddress.getByName(DEFAULT_HUB_HOST)).use { it.localPort }
    }

    internal fun buildStartCommand(
      firebaseBinary: String,
      configFile: File,
      projectId: String,
    ): List<String> = buildStartCommand(listOf(firebaseBinary), configFile, projectId)

    internal fun buildStartCommand(
      firebaseCommand: List<String>,
      configFile: File,
      projectId: String,
      onlyServices: Set<String> = emptySet(),
    ): List<String> = buildList {
      addAll(firebaseCommand)
      add("emulators:start")
      if (onlyServices.isNotEmpty()) {
        add("--only")
        add(onlyServices.joinToString(","))
      }
      add("--config")
      add(configFile.absolutePath)
      add("--project")
      add(projectId)
    }

    internal fun probeHub(host: String, port: Int): JsonObject? = runCatching {
      val conn =
        (URL("http://$host:$port/emulators").openConnection() as HttpURLConnection).apply {
          requestMethod = "GET"
          connectTimeout = 500
          readTimeout = 1_000
        }
      try {
        if (conn.responseCode !in 200..299) return@runCatching null
        val body = conn.inputStream.bufferedReader().readText()
        json.parseToJsonElement(body).jsonObject
      } finally {
        conn.disconnect()
      }
    }
      .getOrNull()

    internal fun hasAllConfiguredServices(
      hubResponse: JsonObject,
      configuredServices: Set<String>,
    ): Boolean = configuredServices.all { service ->
      hubResponse[service]?.jsonObject?.get("port")?.jsonPrimitive?.intOrNull != null
    }

    internal fun hubSpecJson(
      projectId: String?,
      hubHost: String,
      hubPort: Int,
      hubResponse: JsonObject,
    ): String {
      val known = listOf("auth", "firestore", "database", "storage", "functions", "dataconnect")
      val obj = buildJsonObject {
        if (!projectId.isNullOrBlank()) put("projectId", projectId)
        put(
          "hub",
          buildJsonObject {
            put("host", hubHost)
            put("port", hubPort)
          },
        )
        put(
          "services",
          buildJsonObject {
            for (name in known) {
              val entry = hubResponse[name]?.jsonObject ?: continue
              val port = entry["port"]?.jsonPrimitive?.intOrNull ?: continue
              val host = normalizeHost(entry["host"]?.jsonPrimitive?.content)
              put(
                name,
                buildJsonObject {
                  put("host", host)
                  put("port", port)
                },
              )
            }
          },
        )
      }
      return obj.toString()
    }

    private fun normalizeHost(host: String?): String {
      val trimmed = host?.trim().orEmpty()
      return if (
        trimmed.isEmpty() || trimmed == "0.0.0.0" || trimmed == "::" || trimmed == "10.0.2.2"
      ) {
        DEFAULT_HUB_HOST
      } else {
        trimmed
      }
    }

    internal fun findFirebaseCommand(
      pathEnv: String? = System.getenv("PATH"),
      isWindows: Boolean = System.getProperty("os.name").orEmpty().lowercase().contains("win"),
    ): List<String> {
      val firebase = if (isWindows) "firebase.cmd" else "firebase"
      if (isOnPath(firebase, pathEnv)) return listOf(firebase)
      val npx = if (isWindows) "npx.cmd" else "npx"
      if (isOnPath(npx, pathEnv)) return listOf(npx, "--yes", "firebase-tools")
      return listOf(firebase)
    }

    private fun isOnPath(binary: String, pathEnv: String?): Boolean {
      if (pathEnv.isNullOrBlank()) return false
      return pathEnv
        .split(File.pathSeparatorChar)
        .filter { it.isNotBlank() }
        .any { dir ->
          val f = File(dir, binary)
          f.isFile && f.canExecute()
        }
    }

    private fun stopProcessTree(proc: Process) {
      runCatching {
        proc.toHandle().descendants().forEach { runCatching { it.destroy() } }
        proc.destroy()
        if (!proc.waitFor(3, TimeUnit.SECONDS)) {
          proc.toHandle().descendants().forEach { runCatching { it.destroyForcibly() } }
          proc.destroyForcibly()
        }
      }
    }
  }
}
