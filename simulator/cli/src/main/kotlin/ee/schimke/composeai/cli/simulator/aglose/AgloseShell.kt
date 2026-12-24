package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The control protocol's commands that apksim's device shell answers (settings, properties, the
 * package, starting the app), a shell line itself, and the app leaving the screen or dying.
 */
internal class AgloseShell(private val watch: AgloseWatch, private val app: () -> AgloseApp) {

  fun handle(cmd: String, request: JsonObject): JsonObject =
    when (cmd) {
      "shell" -> shell(request)
      "settings" -> settings(request)
      "getprop" -> getprop(request)
      "package" -> packageInfo()
      "packages" -> packages(request)
      "launch" -> {
        val name = app().info().packageName
        run("monkey", "-p", name, "-c", "android.intent.category.LAUNCHER", "1")
        onTop()
      }
      "home" -> {
        act("home")
        buildJsonObject { watch.surface()?.let { put("surface", it) } }
      }
      "kill" ->
        buildJsonObject {
          // apksim brings the app back at once, so there is no killed app to start again.
          put("answer", act("process-death"))
          onTop().forEach { (key, value) -> put(key, value) }
        }
      "pick" -> pick(request)
      "ambient" -> ambient(request)
      else -> error("unreachable: $cmd")
    }

  /**
   * `command` goes to the shell as it is, with its quotes, `;` and `&&` (apksim has no pipes);
   * `args` are its words.
   */
  private fun shell(request: JsonObject): JsonObject {
    val line = request.string("command")
    val args = request.strings("args")
    require((line == null) == args.isNotEmpty()) { "shell: `command` or `args` is required" }
    // As the client's own `shell` sends one, which takes only words.
    val sent = line ?: args.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
    val answer = act("tabshell full " + Base64.getEncoder().encodeToString(sent.toByteArray()))
    val parts = answer.split(" ", limit = 3)
    val status = parts.getOrNull(1)?.toIntOrNull()
    check(parts.first() == "ok" && status != null) { "shell: apksim answered $answer" }
    val output = String(Base64.getDecoder().decode(parts.getOrElse(2) { "" }))
    if (status != 0) {
      throw AgloseCommandFailed("shell: exit $status: ${output.trim()}".removeSuffix(": "))
    }
    return buildJsonObject {
      put("command", line ?: args.joinToString(" "))
      put("result", buildJsonObject { put("output", output) })
    }
  }

  private fun settings(request: JsonObject): JsonObject {
    val value = request.string("value")
    val op = request.string("op") ?: if (value == null) "get" else "put"
    val namespace = request.required("namespace")
    val key = request.required("key")
    require(namespace in NAMESPACES) {
      "settings: `namespace` is ${NAMESPACES.joinToString()}, not $namespace"
    }
    require(op == "put" || value == null) { "settings: `value` goes with `put`" }
    val put =
      when (op) {
        "get" -> null
        "put" -> request.required("value").also { run("settings", "put", namespace, key, it) }
        "delete" -> null.also { run("settings", "delete", namespace, key) }
        else -> throw IllegalArgumentException("settings: `op` is get, put or delete, not $op")
      }
    return buildJsonObject {
      put("namespace", namespace)
      put("key", key)
      if (op == "delete") put("deleted", true)
      else if (put != null) put("value", put)
      else {
        // A setting that is not there prints this word, as a device's `settings` does.
        val got = run("settings", "get", namespace, key)
        put("value", if (got == "null") JsonNull else JsonPrimitive(got))
        put("output", got)
      }
    }
  }

  private fun getprop(request: JsonObject): JsonObject {
    val name = request.string("name")
    val output = if (name == null) run("getprop") else run("getprop", name)
    return buildJsonObject {
      if (name == null) {
        put(
          "properties",
          buildJsonObject {
            PROPERTY.findAll(output).forEach { put(it.groupValues[1], it.groupValues[2]) }
          },
        )
      } else {
        put("name", name)
        put("value", output)
      }
      put("output", output)
    }
  }

  private fun packageInfo(): JsonObject {
    val name = app().info().packageName
    val dump = run("dumpsys", "package", name)
    fun said(field: String) = Regex("""\b$field=(\S+)""").find(dump)?.groupValues?.get(1)
    val path = run("pm", "path", name)
    return buildJsonObject {
      put("package", name)
      said("versionName")?.let { put("versionName", it) }
      said("versionCode")?.toLongOrNull()?.let { put("versionCode", it) }
      said("targetSdk")?.toIntOrNull()?.let { put("targetSdk", it) }
      put("path", path.removePrefix(PACKAGE))
      put("output", path)
    }
  }

  private fun packages(request: JsonObject): JsonObject {
    val filter = request.string("filter").orEmpty()
    val listed =
      run("pm", "list", "packages").lines().filter { it.startsWith(PACKAGE) && filter in it }
    return buildJsonObject {
      put("packages", JsonArray(listed.map { JsonPrimitive(it.removePrefix(PACKAGE)) }))
      put("output", listed.joinToString("\n"))
    }
  }

  /** Answers the picker the app opened. apksim has one at a time, and says so when none waits. */
  private fun pick(request: JsonObject): JsonObject {
    val answer = request.string("answer")
    require(answer == null || answer == "next") { "pick: `answer` is next: one picker waits here" }
    val files = request.strings("files") + listOfNotNull(request.string("path"))
    val cancel = request.boolean("cancel") == true
    require(cancel != files.isNotEmpty()) { "pick: `files`, `path` or `cancel` is required" }
    // A command is words of a line, so apksim could not tell where such a name ends.
    files
      .firstOrNull { it.any(Char::isWhitespace) }
      ?.let {
        throw IllegalArgumentException("pick: the aglose backend takes no space in a path: $it")
      }
    val named = files.map { if (it.startsWith(SDCARD)) it else File(it).absolutePath }
    val said = act(if (cancel) "pick cancel" else "pick ${named.joinToString(" ")}")
    return buildJsonObject { put("answer", said) }
  }

  private fun ambient(request: JsonObject): JsonObject {
    require(app().info().round) { "ambient: only a watch has ambient mode" }
    val on = request.boolean("value") ?: !isAmbient()
    val flags =
      listOf("burnIn", "lowBit").filter { request.boolean(it) == true }.map { it.lowercase() }
    require(on || flags.isEmpty()) {
      "ambient: `burnIn` and `lowBit` are of a screen going ambient"
    }
    // Asking for what it is already in changes nothing, but with other flags apksim refuses it.
    if (on != isAmbient() || flags.isNotEmpty()) {
      act((listOf("ambient", if (on) "on" else "off") + flags).joinToString(" "))
    }
    return buildJsonObject { put("ambient", isAmbient()) }
  }

  private fun isAmbient() = act("ambient").startsWith("ambient on")

  private fun onTop(): JsonObject = buildJsonObject {
    app().info().activity?.let { put("activity", it) }
  }

  private fun act(line: String): String = app().command(line)

  private fun run(vararg command: String): String = app().shell(command.toList())

  companion object {
    /** The commands here, and each one's fields. */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "shell" to setOf("command", "args"),
        "settings" to setOf("op", "namespace", "key", "value"),
        "getprop" to setOf("name"),
        "package" to emptySet(),
        "packages" to setOf("filter"),
        "launch" to emptySet(),
        "home" to emptySet(),
        "kill" to emptySet(),
        "pick" to setOf("answer", "files", "path", "cancel"),
        "ambient" to setOf("value", "burnIn", "lowBit"),
      )

    private const val PACKAGE = "package:"
    private const val SDCARD = "/sdcard"
    private val NAMESPACES = listOf("system", "secure", "global")
    private val PROPERTY = Regex("""^\[(.*?)]: \[(.*)]$""", RegexOption.MULTILINE)
  }
}
