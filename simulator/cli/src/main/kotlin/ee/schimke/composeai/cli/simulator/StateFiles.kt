package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * `--state <file>`: reads a device's preconfigured state (JSON or YAML, the subset
 * [ScenarioRunner.MiniYamlParser] reads) and merges any number of them into the one JSON document
 * the simulator's JVM takes as `-Dcomposeai.simulator.state` (`LaunchState` in `:simulator-core`).
 *
 * Each top-level key but the metadata (`schema`, `name`, `description`) is a control-channel
 * command and its value one object of arguments or a list of them. Merging concatenates each key's
 * entries in file order, so the last file has the last word without losing what an earlier one set.
 *
 * Four keys are resolved here, never by the simulator:
 * - `include`: a path or a list of paths, relative to the including file, merged before the file's
 *   own sections (so the including file wins). A cycle is an error.
 * - `devices`: a map from a device's name (`phone`, `watch`, an `--app` device) to sections for
 *   that device alone, applied after the shared ones. [forDevice] picks them for one simulator JVM.
 * - `launch`: command-line flags the setup needs (`browser: host`, `launcher: true`,
 *   `firebaseEmulator: auto`), each key a flag's name without `--` (camelCase or kebab-case). The
 *   command line wins over a file, and a later file over an earlier one. See [withLaunchFlags].
 * - `services`: servers started before the simulator and stopped after it ([FixtureServices]). A
 *   later file's service of the same `name` replaces an earlier one's, in its place.
 */
internal object StateFiles {
  const val SCHEMA = "android-simulator-state/v1"
  private val METADATA = setOf("schema", "name", "description")
  private const val INCLUDE = "include"
  private const val DEVICES = "devices"
  private const val LAUNCH = "launch"
  private const val SERVICES = "services"
  private const val PEER = "peer"
  private const val NETWORK = "network"
  private const val HTTP = "http"
  private const val LOCATION = "location"
  private val ROUTE_PRESETS = setOf("run", "cycle", "drive")

  /** A location section's `route` file relative to [file]; a preset (`run`) stays as it is. */
  private fun withRouteFile(entry: JsonObject, file: File): JsonObject {
    val route = (entry["route"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (route.isNullOrBlank() || route.lowercase() in ROUTE_PRESETS) return entry
    return JsonObject(entry + ("route" to JsonPrimitive(resolvePath(route, file))))
  }

  /** [entry] with `dir` absolute: [file]'s directory, or its `dir` resolved against that. */
  private fun withDir(entry: JsonObject, file: File): JsonObject {
    val given = (entry["dir"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val dir =
      given?.let { File(it).let { d -> if (d.isAbsolute) d else File(file.parentFile, it) } }
        ?: file.parentFile
    return JsonObject(entry + ("dir" to JsonPrimitive(dir.absoluteFile.normalize().path)))
  }

  /** Resolves a relative file path against [file]'s directory (falling back to CWD if present). */
  private fun resolvePath(raw: String, file: File): String {
    val given = File(raw)
    if (given.isAbsolute) return given.normalize().path
    val relativeToFile = File(file.parentFile, raw).absoluteFile.normalize()
    if (relativeToFile.exists()) return relativeToFile.path
    val relativeToCwd = given.absoluteFile.normalize()
    if (relativeToCwd.exists()) return relativeToCwd.path
    return relativeToFile.path
  }

  /** Resolves `replay` / `replay.har` and `routes[].respond.bodyFile` relative to [file]. */
  private fun withNetworkPaths(entry: JsonObject, file: File): JsonObject {
    var updated = entry
    val replay = updated["replay"]
    if (replay is JsonPrimitive && replay.isString && replay.content.isNotBlank()) {
      updated = JsonObject(updated + ("replay" to JsonPrimitive(resolvePath(replay.content, file))))
    } else if (replay is JsonObject) {
      val har = replay["har"]
      if (har is JsonPrimitive && har.isString && har.content.isNotBlank()) {
        val nextReplay =
          JsonObject(replay + ("har" to JsonPrimitive(resolvePath(har.content, file))))
        updated = JsonObject(updated + ("replay" to nextReplay))
      }
    }
    val routes = updated["routes"]
    if (routes is JsonArray) {
      val nextRoutes =
        JsonArray(routes.map { el -> if (el is JsonObject) withRoutePaths(el, file) else el })
      updated = JsonObject(updated + ("routes" to nextRoutes))
    }
    val addRoute = updated["addRoute"]
    if (addRoute is JsonObject) {
      updated = JsonObject(updated + ("addRoute" to withRoutePaths(addRoute, file)))
    }
    return updated
  }

  private fun withRoutePaths(route: JsonObject, file: File): JsonObject {
    val respond = route["respond"] as? JsonObject ?: return route
    val bodyFile = respond["bodyFile"]
    if (bodyFile is JsonPrimitive && bodyFile.isString && bodyFile.content.isNotBlank()) {
      val nextRespond =
        JsonObject(respond + ("bodyFile" to JsonPrimitive(resolvePath(bodyFile.content, file))))
      return JsonObject(route + ("respond" to nextRespond))
    }
    return route
  }

  /** Flags a file cannot set: they choose the files themselves, or belong to the caller. */
  private val NOT_LAUNCH_FLAGS =
    setOf("--state", "--control", "--scenario", "--record", "--report-dir")

  /** The flags `android-simulator --help` documents: a typo in `launch` fails, not ignored. */
  private val usageFlags: Set<String> by lazy {
    Regex("--[a-z][a-z0-9-]*").findAll(AndroidSimulatorCommand.USAGE).map { it.value }.toSet()
  }

  /** What a set of `--state` files resolves to. */
  internal class Resolved(
    /** The merged document for the simulator JVMs, or null for no files. */
    val state: String?,
    /** `launch` as flags, in first-set order: `--flag value`, or `--flag` for a switch. */
    val launch: Map<String, List<String>>,
    val services: List<FixtureServices.Spec>,
  )

  /** Sections in order: each command's entries, concatenated across files. */
  private class Merged {
    val sections = LinkedHashMap<String, MutableList<JsonElement>>()
    val devices = LinkedHashMap<String, Merged>()
    val names = mutableListOf<String>()
    val launch = LinkedHashMap<String, List<String>>()
    val services = LinkedHashMap<String, FixtureServices.Spec>()

    fun toJson(): JsonObject {
      val out = LinkedHashMap<String, JsonElement>()
      out["schema"] = JsonPrimitive(SCHEMA)
      if (names.isNotEmpty()) out["name"] = JsonPrimitive(names.joinToString(" + "))
      for ((key, entries) in sections) out[key] = JsonArray(entries)
      if (devices.isNotEmpty()) {
        out[DEVICES] = JsonObject(devices.mapValues { (_, d) -> JsonObject(d.sectionsJson()) })
      }
      return JsonObject(out)
    }

    fun sectionsJson(): Map<String, JsonElement> = sections.mapValues { JsonArray(it.value) }
  }

  /**
   * The merged document as compact JSON (its `devices` kept for [forDevice]), or null for no files.
   * Fails with a message naming the file.
   */
  fun merge(files: List<File>): String? = resolve(files).state

  /** [merge], with the launcher's own keys: `launch` and `services`. */
  fun resolve(files: List<File>): Resolved {
    if (files.isEmpty()) return Resolved(null, emptyMap(), emptyList())
    val merged = Merged()
    for (file in files) {
      if (!file.isFile) throw IllegalArgumentException("no such --state file: $file")
      addFile(file.absoluteFile.normalize(), merged, ArrayDeque())
    }
    return Resolved(
      Json.encodeToString(JsonObject.serializer(), merged.toJson()),
      merged.launch,
      merged.services.values.toList(),
    )
  }

  /**
   * [args] with [launch]'s flags added where the command line has none of its own: the command line
   * wins, so a file's `browser: host` gives way to an explicit `--browser device`.
   */
  fun withLaunchFlags(args: List<String>, launch: Map<String, List<String>>): List<String> {
    if (launch.isEmpty()) return args
    val out = args.toMutableList()
    for ((flag, value) in launch) {
      if (args.any { it == flag || it.startsWith("$flag=") }) continue
      if (value.isEmpty()) out += flag else value.forEach { out += listOf(flag, it) }
    }
    return out
  }

  /** `browser` / `firebase-emulator` / `--launcher` to the flag `--browser` (etc.). */
  internal fun flagOf(key: String): String =
    "--" +
      key.removePrefix("--").replace(Regex("([a-z0-9])([A-Z])")) {
        "${it.groupValues[1]}-${it.groupValues[2].lowercase()}"
      }

  private fun addLaunch(value: JsonElement, into: Merged, file: File) {
    for ((flag, values) in parseLaunch(value, "--state $file", "a state file")) {
      // A later file's value replaces an earlier one's; `false` takes a switch back off.
      if (values == null) into.launch.remove(flag) else into.launch[flag] = values
    }
  }

  /**
   * A scenario's `launch` ([ScenarioRunner.ScenarioSpec.launch]) as flags, checked as a state
   * file's are. A flag set `false` maps to null: [layerLaunch] keeps it, so it takes a later
   * layer's (a fixture's) switch off without adding one.
   */
  fun launchFlags(value: JsonObject, origin: String): Map<String, List<String>?> =
    parseLaunch(value, origin, "a scenario").toMap(LinkedHashMap())

  /**
   * [layers] of launch flags, the first with a flag winning: a null value takes the flag off for
   * the layers after it and is left out of the result.
   */
  fun layerLaunch(vararg layers: Map<String, List<String>?>): Map<String, List<String>> {
    val out = LinkedHashMap<String, List<String>?>()
    // Not putIfAbsent: it treats a null (taken-off) entry as absent.
    for (layer in layers) for ((flag, values) in layer) if (flag !in out) out[flag] = values
    return out.mapNotNull { (flag, values) -> values?.let { flag to it } }.toMap(LinkedHashMap())
  }

  /** [value]'s flags in order, each with its values: none for a switch, null to take one off. */
  private fun parseLaunch(
    value: JsonElement,
    origin: String,
    what: String,
  ): List<Pair<String, List<String>?>> {
    val map =
      value as? JsonObject
        ?: throw IllegalArgumentException("$origin: launch must map flags to values")
    return map.map { (key, v) ->
      val flag = flagOf(key)
      require(flag !in NOT_LAUNCH_FLAGS) {
        "$origin: launch.$key: $flag cannot come from $what" +
          if (flag == "--state") " (use include)" else ""
      }
      require(flag in usageFlags) { "$origin: launch.$key: $flag is not an android-simulator flag" }
      val values: List<String>? =
        when (v) {
          is JsonNull -> null
          is JsonPrimitive ->
            when {
              v.isString -> listOf(v.content)
              v.booleanOrNull == true -> emptyList()
              v.booleanOrNull == false -> null
              else -> listOf(v.content)
            }
          is JsonArray ->
            v.map {
              (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content
                ?: throw IllegalArgumentException("$origin: launch.$key takes values")
            }
          else -> throw IllegalArgumentException("$origin: launch.$key takes a value")
        }
      flag to values
    }
  }

  /**
   * [state] (from [merge]) for the simulator JVM of [device]: the shared sections, then that
   * device's, with `devices` gone. Null stays null.
   */
  fun forDevice(state: String?, device: String): String? {
    if (state == null) return null
    val root = Json.parseToJsonElement(state) as JsonObject
    val devices = root[DEVICES] as? JsonObject
    if (devices == null) return state
    val out = LinkedHashMap<String, JsonElement>()
    for ((key, value) in root) if (key != DEVICES) out[key] = value
    val own = devices[device] as? JsonObject
    if (own != null) {
      for ((key, value) in own) {
        val before = (out[key] as? JsonArray).orEmpty()
        out[key] = JsonArray(before + (value as JsonArray))
      }
    }
    return Json.encodeToString(JsonObject.serializer(), JsonObject(out))
  }

  private fun addFile(file: File, into: Merged, stack: ArrayDeque<File>) {
    if (file in stack) {
      throw IllegalArgumentException(
        "--state include cycle: ${(stack + file).joinToString(" -> ") { it.name }}",
      )
    }
    if (!file.isFile) {
      val from = stack.lastOrNull()?.let { " (included from $it)" }.orEmpty()
      throw IllegalArgumentException("no such --state file: $file$from")
    }
    val root =
      try {
        parse(file.readText(), json = file.extension.equals("json", ignoreCase = true))
      } catch (e: Exception) {
        throw IllegalArgumentException("--state $file: ${e.message}", e)
      }
    val schema = (root["schema"] as? JsonPrimitive)?.contentOrNull ?: SCHEMA
    require(schema == SCHEMA) { "--state $file: schema '$schema' is not $SCHEMA" }
    stack.addLast(file)
    for (included in includes(root, file)) addFile(included, into, stack)
    stack.removeLast()
    (root["name"] as? JsonPrimitive)?.contentOrNull?.let { into.names += it }
    addSections(root, into, file, allowDevices = true)
  }

  private fun includes(root: JsonObject, file: File): List<File> {
    val value = root[INCLUDE] ?: return emptyList()
    val paths =
      when (value) {
        is JsonPrimitive -> listOf(value.content)
        is JsonArray ->
          value.map {
            // A YAML flow list's plain scalars (`[a.yaml, ../b.yaml]`) parse as unquoted literals.
            (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content
              ?: throw IllegalArgumentException("--state $file: include takes paths")
          }
        else -> throw IllegalArgumentException("--state $file: include takes a path or a list")
      }
    return paths.map { path ->
      val f = File(path)
      (if (f.isAbsolute) f else File(file.parentFile, path)).absoluteFile.normalize()
    }
  }

  private fun addSections(root: JsonObject, into: Merged, file: File, allowDevices: Boolean) {
    for ((key, value) in root) {
      if (key in METADATA || key == INCLUDE) continue
      if (key == LAUNCH || key == SERVICES) {
        require(allowDevices) { "--state $file: $key applies to the launch, not to one device" }
        if (key == LAUNCH) addLaunch(value, into, file)
        else FixtureServices.parse(value, file).forEach { into.services[it.name] = it }
        continue
      }
      if (key == DEVICES) {
        require(allowDevices) { "--state $file: devices cannot nest" }
        val devices =
          value as? JsonObject
            ?: throw IllegalArgumentException("--state $file: devices must map names to sections")
        for ((device, sections) in devices) {
          val obj =
            sections as? JsonObject
              ?: throw IllegalArgumentException(
                "--state $file: devices.$device must be a map of sections",
              )
          addSections(obj, into.devices.getOrPut(device) { Merged() }, file, allowDevices = false)
        }
        continue
      }
      val entries = into.sections.getOrPut(key) { mutableListOf() }
      // A peer's command runs from its file's directory (or `dir`, relative to it), as a service's.
      // Network/http replay and bodyFile paths resolve against the state file's directory too.
      val place: (JsonObject) -> JsonObject =
        when (key) {
          PEER -> { entry ->
            withDir(entry, file)
          }
          NETWORK,
          HTTP -> { entry ->
            withNetworkPaths(entry, file)
          }
          LOCATION -> { entry ->
            withRouteFile(entry, file)
          }
          else -> { entry ->
            entry
          }
        }
      when (value) {
        is JsonObject -> entries += place(value)
        is JsonArray ->
          value.forEach {
            require(it is JsonObject) {
              "--state $file: section '$key' must be an object or a list of objects"
            }
            entries += place(it)
          }
        else ->
          throw IllegalArgumentException(
            "--state $file: section '$key' must be an object or a list of objects",
          )
      }
    }
  }

  internal fun parse(text: String, json: Boolean): JsonObject =
    ScenarioRunner.parseDocument(text, json)
}
