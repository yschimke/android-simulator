package ee.schimke.composeai.cli.simulator

import java.io.File
import java.lang.management.ManagementFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A scenario's `matrix`: the scenario run once for each combination of its axes' values, each run a
 * launch of its own (a fresh device), its report in a directory of its own under `--report-dir`.
 *
 * ```yaml
 * matrix:
 *   device: [phone, tablet]        # --device
 *   locale: [en-US, de-DE]         # a configuration change once the app is up
 *   fontScale: [1.0, 1.3]          # --font-scale
 *   theme: [light, dark]           # a configuration change: +notnight / +night
 * ```
 *
 * `device` and `fontScale` are launch flags, so the app starts with them; `locale` and `theme` are
 * configuration changes (the `qualifiers` command) made right after the app is ready, as a person
 * switching them in Settings would, since the launch's `--qualifiers` are its display's.
 */
internal object ScenarioMatrix {
  const val REPORT_SCHEMA = "android-simulator-scenario-matrix/v1"

  /** The cell a matrix run's child launch is, as JSON: set by [run] for each launch. */
  const val CELL_ENV = "ANDROID_SIMULATOR_SCENARIO_CELL"

  /** The matrix's root report directory, so every cell writes `storeShot`s to one store tree. */
  const val STORE_ROOT_ENV = "ANDROID_SIMULATOR_STORE_ROOT"

  val AXES = listOf("device", "locale", "fontScale", "theme")
  private val THEMES = mapOf("light" to "+notnight", "dark" to "+night")

  /** One combination: each axis and its value, in [AXES] order. */
  data class Cell(val values: Map<String, String>) {
    /** A directory name: the values joined, e.g. `phone-de-DE-1.3-dark`. */
    val name: String =
      values.values.joinToString("-") { it.replace(Regex("[^A-Za-z0-9._+-]"), "_") }

    fun toJson(): JsonObject = JsonObject(values.mapValues { JsonPrimitive(it.value) })
  }

  /** Every combination of [matrix]'s axes, the first axis varying slowest. */
  fun cells(matrix: JsonObject): List<Cell> {
    val unknown = matrix.keys - AXES.toSet()
    require(unknown.isEmpty()) {
      "matrix: unknown ${unknown.joinToString()} (axes are ${AXES.joinToString()})"
    }
    val axes =
      AXES.filter { it in matrix }
        .map { axis ->
          val values =
            when (val v = matrix.getValue(axis)) {
              is JsonArray -> v.map { (it as? JsonPrimitive)?.content ?: badValue(axis) }
              is JsonPrimitive -> listOf(v.content)
              else -> badValue(axis)
            }
          require(values.isNotEmpty()) { "matrix: $axis has no values" }
          values.forEach { check(axis, it) }
          axis to values
        }
    require(axes.isNotEmpty()) { "matrix: no axes (${AXES.joinToString()})" }
    var out = listOf(emptyMap<String, String>())
    for ((axis, values) in axes) {
      out = out.flatMap { partial -> values.map { partial + (axis to it) } }
    }
    return out.map(::Cell)
  }

  private fun badValue(axis: String): Nothing =
    throw IllegalArgumentException("matrix: $axis takes a list of values")

  private fun check(axis: String, value: String) {
    when (axis) {
      "device" ->
        require(value in AndroidSimulatorCommand.DEVICES) {
          "matrix: device $value is not one of ${AndroidSimulatorCommand.DEVICES.joinToString()}"
        }
      "fontScale" ->
        require(value.toFloatOrNull()?.let { it > 0f } == true) {
          "matrix: fontScale $value is not a positive number"
        }
      "theme" ->
        require(value in THEMES) { "matrix: theme $value is not ${THEMES.keys.joinToString()}" }
      "locale" ->
        require(Regex("[a-zA-Z]{2,3}([-_]r?[a-zA-Z]{2}|[-_][0-9]{3})?").matches(value)) {
          "matrix: locale $value is not a language with an optional region (de, de-DE)"
        }
    }
  }

  /** The launch flags [cell] sets: `--device` and `--font-scale`. */
  fun flags(cell: Cell): Map<String, List<String>> = buildMap {
    cell.values["device"]?.let { put("--device", listOf(it)) }
    cell.values["fontScale"]?.let { put("--font-scale", listOf(it)) }
  }

  /** The steps run before the scenario's own: [cell]'s locale and theme, then a settle. */
  fun prologue(cell: Cell): List<JsonObject> {
    val qualifiers =
      listOfNotNull(
        cell.values["locale"]?.let(::localeQualifier),
        cell.values["theme"]?.let(THEMES::get),
      )
    if (qualifiers.isEmpty()) return emptyList()
    return qualifiers.map {
      buildJsonObject {
        put("cmd", "qualifiers")
        put("value", it)
      }
    } +
      buildJsonObject {
        put("cmd", "wait")
        put("until", "still")
        put("ms", 3000)
      }
  }

  /** `de-DE` / `de_DE` / `de-rDE` → `+de-rDE`; `de` → `+de`. */
  fun localeQualifier(locale: String): String {
    val parts = locale.split('-', '_')
    if (parts.size == 1) return "+${parts[0].lowercase()}"
    val region = parts[1].removePrefix("r").uppercase()
    return "+${parts[0].lowercase()}-r$region"
  }

  /** The cell this launch is (a child of [run]), or null. */
  fun currentCell(env: Map<String, String> = System.getenv()): Cell? =
    env[CELL_ENV]?.let { json ->
      val obj = Json.parseToJsonElement(json) as JsonObject
      Cell(obj.mapValues { (it.value as JsonPrimitive).content })
    }

  /** The outcome of one cell's launch. */
  data class Outcome(val cell: Cell, val exit: Int, val reportDir: File)

  /**
   * Runs each of [cells] with [launch] (its report directory under [reportDir]), then writes
   * `report.json` there listing them; returns 0 when every cell passed, else 2.
   */
  fun run(cells: List<Cell>, reportDir: File, launch: (Cell, File) -> Int): Int {
    reportDir.mkdirs()
    val outcomes = cells.mapIndexed { i, cell ->
      val dir = File(reportDir, cell.name)
      System.err.println(
        "android-simulator --scenario: matrix cell ${i + 1}/${cells.size}: ${cell.values}",
      )
      Outcome(cell, launch(cell, dir), dir)
    }
    val report = buildJsonObject {
      put("schema", REPORT_SCHEMA)
      put("ok", outcomes.all { it.exit == 0 })
      put(
        "cells",
        buildJsonArray {
          for (o in outcomes) {
            add(
              buildJsonObject {
                put("name", o.cell.name)
                put("values", o.cell.toJson())
                put("ok", o.exit == 0)
                put("exit", o.exit)
                put("report", File(o.reportDir, "report.json").absolutePath)
              },
            )
          }
        },
      )
    }
    val file = File(reportDir, "report.json")
    file.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), report))
    println(
      "Scenario matrix: ${outcomes.count { it.exit == 0 }}/${outcomes.size} cells passed",
    )
    for (o in outcomes) {
      println("  [${if (o.exit == 0) "PASS" else "FAIL"}] ${o.cell.name} (exit ${o.exit})")
    }
    println("  Report: ${file.absolutePath}")
    return if (outcomes.all { it.exit == 0 }) 0 else 2
  }

  /**
   * [commandLine] for a cell's own launch: its `--report-dir` replaced with [reportDir]. The cell
   * goes to the child in [CELL_ENV], its flags added there from the scenario.
   */
  fun childArgs(commandLine: List<String>, reportDir: File): List<String> {
    val out = mutableListOf<String>()
    var i = 0
    while (i < commandLine.size) {
      val arg = commandLine[i]
      when {
        arg == "--report-dir" -> i += 2
        arg.startsWith("--report-dir=") -> i++
        else -> {
          out += arg
          i++
        }
      }
    }
    return out + listOf("--report-dir", reportDir.absolutePath)
  }

  /** The matrix's root report directory when running inside a child cell, or null. */
  fun storeRoot(env: Map<String, String> = System.getenv()): File? =
    env[STORE_ROOT_ENV]?.takeIf { it.isNotBlank() }?.let(::File)

  /** The command of this CLI's JVM again, running `android-simulator` with [args]. */
  fun command(args: List<String>): List<String> {
    val java = ProcessHandle.current().info().command().orElse("java")
    val jvmArgs = ManagementFactory.getRuntimeMXBean().inputArguments
    return listOf(java) +
      jvmArgs +
      listOf("-cp", System.getProperty("java.class.path"), MAIN_CLASS) +
      args
  }

  /** `android-simulator` with [args]: a cell's launch. */
  fun relaunch(args: List<String>, cell: Cell, storeRoot: File? = null): Int {
    val process =
      ProcessBuilder(command(args))
        .inheritIO()
        .also {
          it.environment()[CELL_ENV] = cell.toJson().toString()
          if (storeRoot != null) it.environment()[STORE_ROOT_ENV] = storeRoot.absolutePath
        }
        .start()
    return process.waitFor()
  }

  private const val MAIN_CLASS = "ee.schimke.composeai.cli.simulator.SimulatorMainKt"
}
