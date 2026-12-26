package ee.schimke.composeai.cli.simulator.mcp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * `simulator_command`'s `cmd` enum against the commands the simulator dispatches, read from its
 * sources: the sandbox host's (`Session.run` and each `command(String name, …)` it delegates to,
 * across `:simulator-core`, `-mobile`, `-wear` and the rest), each bundled plugin's
 * `commandNames()`, and the CLI supervisor's own (`restart`, `restore`, `update`, …). A command
 * added there fails this test until it is in [SimulatorMcp.CONTROL_COMMANDS] or, on purpose, in
 * [SimulatorMcp.INTERNAL_COMMANDS].
 */
val SimulatorCommandSchemaTest by testSuite {
  testFixture { SimulatorCommandSchemaFixture() } asContextForEach
    {
      test("the scan finds the host's, the plugins' and the supervisor's commands") {
        assertThat(dispatched.keys)
          .containsAtLeast("tap", "info", "statusBar", "whs", "quit", "splash", "auth", "restore")
      }

      test("every command the simulator dispatches is in the schema or excluded by name") {
        val missing =
          dispatched.keys -
            SimulatorMcp.CONTROL_COMMANDS.toSet() -
            SimulatorMcp.INTERNAL_COMMANDS.keys
        assertWithMessage(
            "dispatched but neither in SimulatorMcp.CONTROL_COMMANDS nor INTERNAL_COMMANDS " +
              "(add it, with a line in simulator_command's description): " +
              missing.sorted().associateWith { dispatched.getValue(it) },
          )
          .that(missing)
          .isEmpty()
      }

      test("the schema and the exclusions name only commands the simulator dispatches") {
        val named = SimulatorMcp.CONTROL_COMMANDS + SimulatorMcp.INTERNAL_COMMANDS.keys
        assertWithMessage("no longer dispatched").that(named.toSet() - dispatched.keys).isEmpty()
        assertThat(SimulatorMcp.CONTROL_COMMANDS).containsNoDuplicates()
        assertThat(
            SimulatorMcp.CONTROL_COMMANDS.toSet().intersect(SimulatorMcp.INTERNAL_COMMANDS.keys),
          )
          .isEmpty()
      }

      test("the schema's cmd enumerates the commands and still lets a plugin's through") {
        val mcp = SimulatorMcp(start = { _, _ -> error("not started") }, bridgeFile = null)
        val cmd =
          try {
            mcp
              .toolDefs()
              .single { it.name == SimulatorMcp.COMMAND }
              .inputSchema
              .jsonObject["properties"]!!
              .jsonObject["cmd"]!!
              .jsonObject
          } finally {
            mcp.shutdown()
          }
        val anyOf = cmd["anyOf"]!!.jsonArray
        assertThat(anyOf[0].jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
          .containsExactlyElementsIn(SimulatorMcp.CONTROL_COMMANDS)
          .inOrder()
        // The open branch: no enum, so a validating host passes a plugin's command on.
        assertThat(anyOf[1].jsonObject["type"]!!.jsonPrimitive.content).isEqualTo("string")
        assertThat(anyOf[1].jsonObject.keys).doesNotContain("enum")
        assertThat(cmd["description"]!!.jsonPrimitive.content).contains("plugins")
      }

      test("simulator_launch formFactor enum matches ApkFormFactor entries") {
        val mcp = SimulatorMcp(start = { _, _ -> error("not started") }, bridgeFile = null)
        val values =
          try {
            mcp
              .toolDefs()
              .single { it.name == SimulatorMcp.LAUNCH }
              .inputSchema
              .jsonObject["properties"]!!
              .jsonObject["formFactor"]!!
              .jsonObject["enum"]!!
              .jsonArray
              .map { it.jsonPrimitive.content }
          } finally {
            mcp.shutdown()
          }
        assertThat(values)
          .containsExactlyElementsIn(
            ee.schimke.composeai.cli.simulator.ApkFormFactor.entries.map { it.id },
          )
          .inOrder()
      }

      test("the schema accepts the arguments of the commands it names") {
        val mcp = SimulatorMcp(start = { _, _ -> error("not started") }, bridgeFile = null)
        val schema =
          try {
            mcp.toolDefs().single { it.name == SimulatorMcp.COMMAND }.inputSchema.jsonObject
          } finally {
            mcp.shutdown()
          }
        // One representative call each, with the arguments docs/SIMULATOR.md gives them; the shared
        // argument names (action, mode, state, answer, size, command) must not hold them back.
        val calls =
          listOf(
            """{"cmd":"configure","state":{"battery":{"level":20}}}""",
            """{"cmd":"navigationBar","mode":"buttons"}""",
            """{"cmd":"auth","action":"signIn","email":"a@example.com"}""",
            """{"cmd":"billing","action":"addProduct","productId":"pro"}""",
            """{"cmd":"maps","action":"tapMarker","markerId":"m1"}""",
            """{"cmd":"cast","action":"addDevice","deviceId":"tv"}""",
            """{"cmd":"blockstore","action":"put","key":"token","value":"v","cloud":true}""",
            """{"cmd":"restoreCredential","action":"state"}""",
            """{"cmd":"browser","answer":"next","url":"https://example.com/cb"}""",
            """{"cmd":"peer","op":"start","name":"watch","command":["sh","-c","true"]}""",
            """{"cmd":"desktop","size":{"widthDp":1000,"heightDp":640}}""",
            """{"cmd":"lockScreen","op":"unlock","pin":"1234"}""",
            """{"cmd":"keyboard","op":"show"}""",
            """{"cmd":"pip","op":"expand"}""",
            """{"cmd":"statusBar"}""",
            """{"cmd":"whs","op":"exerciseUpdate","heartRate":120,"steps":10}""",
            """{"cmd":"splash","op":"show"}""",
            """{"cmd":"touchpad","gesture":"swipe_forward"}""",
            """{"cmd":"scroll","x":100,"y":200,"vscroll":-1}""",
            """{"cmd":"nodeAt","x":10,"y":20}""",
            """{"cmd":"screenReader","op":"to","label":"Submit","switchAccess":false}""",
            """{"cmd":"focus","op":"to","label":"Submit","maxSteps":32}""",
            """{"cmd":"controls","op":"set","panel":"location","key":"lat","value":51.5}""",
            """{"cmd":"usb","op":"attach","vendorId":4660,"productId":22136}""",
            """{"cmd":"http","record":true}""",
            """{"cmd":"navigation","clear":false}""",
            """{"cmd":"pcap","path":"/tmp/app.pcap"}""",
            """{"cmd":"inspector","open":"layout"}""",
            """{"cmd":"webview","eval":"document.title"}""",
            """{"cmd":"backup","to":"/tmp/backup","transport":"cloud"}""",
            """{"cmd":"restore","from":"/tmp/backup"}""",
            """{"cmd":"glasses"}""",
            """{"cmd":"xr","space":"full","yaw":-18,"pitch":-4,"distance":1.6}""",
            """{"cmd":"wearComplications"}""",
            """{"cmd":"telephony","phoneNumber":"+15550199","callState":"RINGING","incomingNumber":"555-0100"}""",
            """{"cmd":"capture","start":{"tap":{"text":"Open"}},"until":"idle","path":"/tmp/c"}""",
            """{"cmd":"capture","start":[{"tap":{"x":1,"y":2}},{"wait":{"ms":500}},"back"],"until":[{"log":{"tag":"Ready"}},{"ms":3000}],"threshold":0.001,"trace":"app"}""",
            """{"cmd":"capture","start":"now","until":{"then":["back"]},"semantics":false,"contactSheet":false}""",
            """{"cmd":"plugins"}""",
            """{"cmd":"quit"}""",
            // A plugin the server does not know, with its own arguments.
            """{"cmd":"acmePay","action":"charge","mode":"sandbox","state":"pending"}""",
          )
        for (call in calls) {
          val errors = SchemaCheck.errors(schema, Json.parseToJsonElement(call))
          assertWithMessage(call).that(errors).isEmpty()
        }
        // The checker itself: a value outside a closed enum is still refused.
        assertThat(
            SchemaCheck.errors(
              schema,
              Json.parseToJsonElement("""{"cmd":"wait","until":"never"}"""),
            ),
          )
          .isNotEmpty()
      }
    }
}

private class SimulatorCommandSchemaFixture {
  val repo: File =
    generateSequence(File("").absoluteFile) { it.parentFile }
      .first { File(it, "simulator/host/src/main/java").isDirectory }

  val dispatched: Map<String, Set<String>> by lazy { DispatchedCommands.scan(repo) }
}

/**
 * The part of JSON Schema `simulator_command`'s input uses (`type`, `enum`, `anyOf`, `properties`,
 * `required`, `items`), as a validating MCP host applies it.
 */
internal object SchemaCheck {
  fun errors(schema: JsonElement, value: JsonElement, at: String = "$"): List<String> {
    val s = schema.jsonObject
    val errors = mutableListOf<String>()
    s["type"]?.let { type ->
      val types =
        if (type is JsonArray) type.map { it.jsonPrimitive.content }
        else listOf(type.jsonPrimitive.content)
      if (types.none { matches(it, value) }) errors += "$at: not ${types.joinToString("|")}"
    }
    s["enum"]?.let { values ->
      if (value !in values.jsonArray) errors += "$at: $value not in ${values}"
    }
    s["anyOf"]?.let { branches ->
      if (branches.jsonArray.none { errors(it, value, at).isEmpty() }) {
        errors += "$at: matches no anyOf branch"
      }
    }
    if (value is JsonObject) {
      s["required"]?.jsonArray?.forEach {
        if (it.jsonPrimitive.content !in value) errors += "$at: missing ${it.jsonPrimitive.content}"
      }
      val properties = s["properties"]?.jsonObject
      if (properties != null) {
        for ((key, child) in value) {
          properties[key]?.let { errors += errors(it, child, "$at.$key") }
        }
      }
    }
    if (value is JsonArray)
      s["items"]?.let { items ->
        value.forEachIndexed { i, child -> errors += errors(items, child, "$at[$i]") }
      }
    return errors
  }

  private fun matches(type: String, value: JsonElement): Boolean =
    when (type) {
      "object" -> value is JsonObject
      "array" -> value is JsonArray
      "null" -> value is JsonNull
      "string" -> value is JsonPrimitive && value.isString
      "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
      "integer" -> value is JsonPrimitive && !value.isString && value.longOrNull != null
      "number" -> value is JsonPrimitive && !value.isString && value.doubleOrNull != null
      else -> true
    }
}

/** The control-channel commands the simulator's sources dispatch, each with the files that do. */
internal object DispatchedCommands {
  private val HANDLER =
    Regex(
      """\b(?:(?:\w*[cC]ommand|run)\(String name, JSONObject \w+\)|handle\(String line, Replies \w+\))[^{;]*\{""",
    )
  private val COMMAND_NAMES = Regex("""Set<String> commandNames\(\)\s*\{""")
  private val SWITCH_NAME = Regex("""switch \(name\) \{""")
  private val NAME_EQUALS = Regex(""""([^"]+)"\.equals\(name\)|\bname\.equals\("([^"]+)"\)""")
  private val CASE = Regex("""\{|\}|case "([^"]+)"""")
  private val WHEN_CMD = Regex("""when \(cmd\) \{""")
  private val WHEN_LABELS = Regex("""^\s*((?:"[^"]+"\s*,\s*)*"[^"]+")\s*->""")

  /** The CLI's supervisor layer, which answers some commands before the sandbox sees them. */
  private val SUPERVISOR =
    listOf(
      "simulator/cli/src/main/kotlin/ee/schimke/composeai/cli/simulator/SimulatorSupervisor.kt",
      "simulator/cli/src/main/kotlin/ee/schimke/composeai/cli/simulator/AndroidSimulatorCommand.kt",
    )

  fun scan(repo: File): Map<String, Set<String>> {
    val found = sortedMapOf<String, MutableSet<String>>()
    fun add(name: String, file: File) = found.getOrPut(name) { sortedSetOf() }.add(file.name)

    val java =
      File(repo, "simulator").listFiles().orEmpty().flatMap { module ->
        File(module, "src/main/java").walkTopDown().filter { it.extension == "java" }.toList()
      }
    for (file in java) {
      val src = sanitize(file.readText())
      for (handler in HANDLER.findAll(src)) {
        val body = block(src, handler.range.last)
        for (switch in SWITCH_NAME.findAll(body)) {
          var depth = 0
          for (token in CASE.findAll(block(body, switch.range.last))) {
            when (token.value) {
              "{" -> depth++
              "}" -> depth--
              else -> if (depth == 1) add(token.groupValues[1], file)
            }
          }
        }
        for (equals in NAME_EQUALS.findAll(body)) {
          add(equals.groupValues[1].ifEmpty { equals.groupValues[2] }, file)
        }
      }
      for (names in COMMAND_NAMES.findAll(src)) {
        for (literal in Regex(""""([^"]+)"""").findAll(block(src, names.range.last))) {
          add(literal.groupValues[1], file)
        }
      }
    }
    for (path in SUPERVISOR) {
      val file = File(repo, path)
      val src = sanitize(file.readText())
      for (whenCmd in WHEN_CMD.findAll(src)) {
        var depth = 0
        for (line in block(src, whenCmd.range.last).lines()) {
          if (depth == 1) {
            WHEN_LABELS.find(line)?.let { labels ->
              Regex(""""([^"]+)"""").findAll(labels.groupValues[1]).forEach {
                add(it.groupValues[1], file)
              }
            }
          }
          depth += line.count { it == '{' } - line.count { it == '}' }
        }
      }
    }
    return found
  }

  /** The block opening at [open] (a `{`), through its closing brace. */
  private fun block(src: String, open: Int): String {
    check(src[open] == '{')
    var depth = 0
    for (i in open until src.length) {
      when (src[i]) {
        '{' -> depth++
        '}' -> if (--depth == 0) return src.substring(open, i + 1)
      }
    }
    error("unbalanced braces from $open")
  }

  /**
   * Java or Kotlin source without its comments, and with the braces inside string and character
   * literals blanked, so brace counting follows the code. String contents otherwise stay.
   */
  private fun sanitize(src: String): String {
    val out = StringBuilder(src.length)
    var i = 0
    fun literal(quote: String) {
      out.append(quote)
      i += quote.length
      while (i < src.length && !src.startsWith(quote, i)) {
        if (src[i] == '\\' && quote.length == 1) {
          out.append("  ")
          i += 2
          continue
        }
        val c = src[i++]
        out.append(if (c == '{' || c == '}') ' ' else c)
      }
      out.append(quote)
      i += quote.length
    }
    while (i < src.length) {
      when {
        src.startsWith("//", i) -> while (i < src.length && src[i] != '\n') i++
        src.startsWith("/*", i) -> {
          val end = src.indexOf("*/", i + 2)
          i = if (end < 0) src.length else end + 2
          out.append(' ')
        }
        src.startsWith("\"\"\"", i) -> literal("\"\"\"")
        src[i] == '"' -> literal("\"")
        src[i] == '\'' -> literal("'")
        else -> out.append(src[i++])
      }
    }
    return out.toString()
  }
}
