package ee.schimke.composeai.cli.simulator.mcp

import ee.schimke.composeai.cli.simulator.mcp.protocol.CallToolResult
import ee.schimke.composeai.cli.simulator.mcp.protocol.ContentBlock
import ee.schimke.composeai.cli.simulator.mcp.protocol.ToolDef
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * An app's App Functions as MCP tools: with `simulator_launch` `appFunctions` (or `mcp serve
 * --app-functions`), each function a running app declares is a tool of its own, so a local agent
 * under test calls it as an assistant would call the app on a device.
 *
 * - The tool's input schema is the function's parameters and its output schema the return value,
 *   both from the metadata androidx.appfunctions' compiler generated (the simulator's `appfunctions
 *   describe`), descriptions included. A function whose metadata declares no parameters (the
 *   platform's legacy format) takes any object.
 * - A call is the simulator's `appfunctions execute`: the app's `AppFunctionService` runs
 *   `onExecuteFunction` as the system runs it for an agent, called from `com.android.shell`, with
 *   the arguments as the parameter document in the declared types. The answer is the return value
 *   (`structuredContent.result`), or the `AppFunctionException` the app or the system raised, as an
 *   error result naming its code.
 *
 * Nothing is exposed unless asked for: the tools act on the app, which a test should opt into.
 */
internal object AppFunctionTools {

  /** The `_meta` key a tool's function identity goes under. */
  const val META_KEY: String = "ee.schimke.android-simulator/appFunction"

  /** Every App Functions tool's name starts so, to keep clear of the `simulator_*` tools. */
  const val PREFIX: String = "app_"

  /** MCP's limit on a tool name that hosts keep to. */
  private const val MAX_NAME = 64

  /** One function of one app in one simulator, as `appfunctions describe` lists it. */
  data class Entry(
    val simulator: String,
    /** The simulator's device the app runs on; null for a single-app simulator. */
    val device: String?,
    val packageName: String,
    val metadata: JsonObject,
  ) {
    val functionId: String
      get() = metadata.string("id").orEmpty()

    val service: String?
      get() = metadata.string("service")
  }

  /** An exposed function: its tool's name and definition, and what a call executes. */
  data class Tool(val name: String, val entry: Entry, val def: ToolDef)

  /** The entries `appfunctions describe`'s [reply] lists, for [device] of [simulator]. */
  fun entries(simulator: String, device: String?, reply: JsonObject): List<Entry> {
    val pkg = reply.string("package").orEmpty()
    return (reply["metadata"] as? JsonArray).orEmpty().mapNotNull { element ->
      (element as? JsonObject)
        ?.takeIf { !it.string("id").isNullOrEmpty() }
        ?.let { Entry(simulator, device, pkg, it) }
    }
  }

  /**
   * A tool for each entry, named `app_<function>` (the method of `Class#method`), with the class,
   * then the simulator and device, added where two would otherwise share a name.
   */
  fun tools(entries: List<Entry>): List<Tool> {
    val levels = entries.map { candidateNames(it) }
    val chosen = Array(entries.size) { "" }
    var pending = entries.indices.toList()
    for (level in 0 until CANDIDATE_LEVELS) {
      val names = pending.associateWith { levels[it][level] }
      val counts = names.values.groupingBy { it }.eachCount()
      val taken = chosen.filter { it.isNotEmpty() }.toSet()
      pending = pending.filter { i ->
        val name = names.getValue(i)
        if (counts.getValue(name) == 1 && name !in taken) {
          chosen[i] = name
          false
        } else {
          true
        }
      }
    }
    val used = chosen.filter { it.isNotEmpty() }.toMutableSet()
    for (i in pending) {
      val base = levels[i].last()
      var n = 2
      var name = base
      while (name in used) name = clip(base, "_${n++}")
      chosen[i] = name
      used += name
    }
    return entries.mapIndexed { i, entry -> Tool(chosen[i], entry, toolDef(chosen[i], entry)) }
  }

  private const val CANDIDATE_LEVELS = 3

  private fun candidateNames(entry: Entry): List<String> {
    val id = entry.functionId
    val method = sanitize(id.substringAfterLast('#').substringAfterLast('.'))
    val owner =
      sanitize(id.substringBefore('#', "").substringAfterLast('.').substringAfterLast('$'))
    val withClass = if (owner.isEmpty()) method else "${owner}_$method"
    val where =
      sanitize(listOfNotNull(entry.simulator, entry.device?.substringBefore('/')).joinToString("_"))
    return listOf(
      clip(PREFIX + method),
      clip(PREFIX + withClass),
      clip("$PREFIX${where}_$withClass"),
    )
  }

  private fun sanitize(s: String): String =
    s.replace(Regex("[^A-Za-z0-9_]+"), "_").trim('_').ifEmpty { "function" }

  private fun clip(name: String, suffix: String = ""): String =
    if (name.length + suffix.length <= MAX_NAME) name + suffix
    else name.take(MAX_NAME - suffix.length) + suffix

  private fun toolDef(name: String, entry: Entry): ToolDef {
    val m = entry.metadata
    val description = buildString {
      m.string("description")?.takeIf { it.isNotBlank() }?.let { append(it.trim()).append("\n\n") }
      append("App function `${entry.functionId}` of ${entry.packageName}")
      append(" (simulator ${entry.simulator}")
      entry.device?.let { append(", device $it") }
      append("). Calling this tool executes it as Android does for an agent: the app's ")
      append("AppFunctionService runs onExecuteFunction, called from com.android.shell, with the ")
      append("arguments as its parameters. `result` is the function's return value.")
      if (m.boolean("typed") == false) {
        append(" Its metadata declares no parameter types: each argument goes as its JSON type.")
      }
      if (m.toString().contains("\"@type\"")) {
        append(" An object of several possible classes names its class in \"@type\".")
      }
      m.string("deprecated")?.let {
        append(" Deprecated: ").append(it.ifBlank { "yes" }).append('.')
      }
      if (m.boolean("enabledByDefault") == false) {
        append(
          " Not enabled by default: the app enables it (AppFunctionManager.setAppFunctionEnabled).",
        )
      }
    }
    val meta = buildJsonObject {
      putJsonObject(META_KEY) {
        put("simulator", entry.simulator)
        entry.device?.let { put("device", it) }
        put("package", entry.packageName)
        put("functionId", entry.functionId)
        entry.service?.let { put("service", it) }
        m.string("asset")?.let { put("asset", it) }
        (m["schema"] as? JsonObject)?.let { put("schema", it) }
      }
    }
    return ToolDef(
      name = name,
      title = "${entry.packageName}: ${entry.functionId.substringAfterLast('#')}",
      description = description,
      inputSchema = m["inputSchema"] as? JsonObject ?: buildJsonObject { put("type", "object") },
      outputSchema = m["outputSchema"] as? JsonObject,
      meta = meta,
    )
  }

  /** The `appfunctions execute` command that calls [tool] with [arguments]. */
  fun executeCommand(tool: Tool, arguments: JsonObject): JsonObject = buildJsonObject {
    put("cmd", "appfunctions")
    put("execute", tool.entry.functionId)
    put("params", arguments)
    tool.entry.service?.let { put("service", it) }
    tool.entry.device?.let { put("device", it) }
  }

  /**
   * [outcome] (the command's reply, or the `appFunction` event a function that answers later sends)
   * as the tool's result: the return value, or the error.
   */
  fun result(tool: Tool, outcome: JsonObject): CallToolResult {
    val error = outcome["error"] as? JsonObject
    if (error != null) {
      val code = (error["code"] as? JsonPrimitive)?.intOrNull
      val name = code?.let(::errorName)
      val message = error.string("message").orEmpty()
      val structured = buildJsonObject {
        putJsonObject("error") {
          code?.let { put("code", it) }
          name?.let { put("name", it) }
          put("message", message)
        }
      }
      return errorCallToolResult(
        "${tool.entry.functionId}: ${name ?: "error"}${code?.let { " ($it)" } ?: ""}: $message",
        structured,
      )
    }
    val document = outcome["result"] as? JsonObject ?: JsonObject(emptyMap())
    val typed = tool.entry.metadata.boolean("typed") != false
    val value: JsonElement? =
      when {
        !typed -> document
        RETURN_VALUE in document -> document[RETURN_VALUE]
        // A platform (non-androidx) service answers with its own document.
        document.isNotEmpty() -> document
        else -> null
      }
    val structured = buildJsonObject { value?.let { put("result", it) } }
    return CallToolResult(
      content = listOf(ContentBlock.Text(structured.toString())),
      structuredContent = structured,
    )
  }

  /** androidx.appfunctions' result document's property holding the return value. */
  const val RETURN_VALUE: String = "androidAppfunctionsReturnValue"

  /** `AppFunctionException`'s error code names. */
  fun errorName(code: Int): String =
    when (code) {
      1000 -> "ERROR_DENIED"
      1001 -> "ERROR_INVALID_ARGUMENT"
      1002 -> "ERROR_DISABLED"
      1003 -> "ERROR_FUNCTION_NOT_FOUND"
      1500 -> "ERROR_RESOURCE_NOT_FOUND"
      1501 -> "ERROR_LIMIT_EXCEEDED"
      1502 -> "ERROR_RESOURCE_ALREADY_EXISTS"
      2000 -> "ERROR_SYSTEM_ERROR"
      2001 -> "ERROR_CANCELLED"
      2002 -> "ERROR_ENTERPRISE_POLICY_DISALLOWED"
      3000 -> "ERROR_APP_UNKNOWN_ERROR"
      3500 -> "ERROR_PERMISSION_REQUIRED"
      3501 -> "ERROR_NOT_SUPPORTED"
      in 1000..1999 -> "request error"
      in 2000..2999 -> "system error"
      in 3000..3999 -> "app error"
      else -> "error"
    }

  private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

  private fun JsonObject.boolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull
}
