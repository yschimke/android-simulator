package ee.schimke.composeai.cli.simulator.mcp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.io.File
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/**
 * `simulator_command`'s `cmd` enum against the commands the simulator dispatches, read from its
 * sources: the sandbox host's (`Session.run` and each `command(String name, …)` it delegates to,
 * across `:simulator-core`, `-mobile`, `-wear` and the rest), each bundled plugin's
 * `commandNames()`, and the CLI supervisor's own (`restart`, `restore`, `update`, …). A command
 * added there fails this test until it is in [SimulatorMcp.CONTROL_COMMANDS] or, on purpose, in
 * [SimulatorMcp.INTERNAL_COMMANDS].
 */
class SimulatorCommandSchemaTest {
  private val repo: File =
    generateSequence(File("").absoluteFile) { it.parentFile }
      .first { File(it, "simulator/host/src/main/java").isDirectory }

  private val dispatched: Map<String, Set<String>> by lazy { DispatchedCommands.scan(repo) }

  @Test
  fun `the scan finds the host's, the plugins' and the supervisor's commands`() {
    assertThat(dispatched.keys)
      .containsAtLeast("tap", "info", "statusBar", "whs", "quit", "splash", "auth", "restore")
  }

  @Test
  fun `every command the simulator dispatches is in the schema or excluded by name`() {
    val missing =
      dispatched.keys - SimulatorMcp.CONTROL_COMMANDS.toSet() - SimulatorMcp.INTERNAL_COMMANDS.keys
    assertWithMessage(
        "dispatched but neither in SimulatorMcp.CONTROL_COMMANDS nor INTERNAL_COMMANDS " +
          "(add it, with a line in simulator_command's description): " +
          missing.sorted().associateWith { dispatched.getValue(it) },
      )
      .that(missing)
      .isEmpty()
  }

  @Test
  fun `the schema and the exclusions name only commands the simulator dispatches`() {
    val named = SimulatorMcp.CONTROL_COMMANDS + SimulatorMcp.INTERNAL_COMMANDS.keys
    assertWithMessage("no longer dispatched").that(named.toSet() - dispatched.keys).isEmpty()
    assertThat(SimulatorMcp.CONTROL_COMMANDS).containsNoDuplicates()
    assertThat(SimulatorMcp.CONTROL_COMMANDS.toSet().intersect(SimulatorMcp.INTERNAL_COMMANDS.keys))
      .isEmpty()
  }

  @Test
  fun `the schema's cmd enumerates the commands and still lets a plugin's through`() {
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
