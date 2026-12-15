package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.simulator.scenario.GoldenScreenshots
import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * A `shots` manifest: the screens of one app and the configurations to draw each in. A screen is an
 * activity (with extras) or one `@Preview` function, shown by Compose's `PreviewActivity`.
 *
 * ```yaml
 * apk: app/build/outputs/apk/debug/app-debug.apk
 * clock: "2026-06-01T09:30:00Z"
 * configs:
 *   phone: { widthDp: 411, heightDp: 914, densityDpi: 420 }
 *   german-large: { widthDp: 411, heightDp: 914, densityDpi: 420, locale: de-DE, fontScale: 1.5 }
 * shots:
 *   - name: settings
 *     activity: .SettingsActivity
 *     extras: { faulty: true }
 *   - name: conferences
 *     preview: com.example.MainActivityKt.ConferencesPreview
 * ```
 */
internal data class ShotsManifest(
  /** The app, when the manifest names it; `--apk` names it otherwise. */
  val apk: File?,
  /** Where goldens are kept, a directory per backend and configuration under it. */
  val goldens: File,
  /** The wall clock every screen is drawn at (ISO-8601), or null for the host's. */
  val clock: String?,
  val timeZone: String,
  val configs: List<ShotConfig>,
  val shots: List<Shot>,
) {
  companion object {
    /** A clock no manifest set: any fixed instant, so that a date on screen never changes. */
    const val DEFAULT_CLOCK = "2026-01-01T12:00:00Z"
    const val DEFAULT_SETTLE_MS = 3_000
    const val PREVIEW_ACTIVITY = "androidx.compose.ui.tooling.PreviewActivity"
    private val NAME = Regex("[A-Za-z0-9_-]+")
    private val MANIFEST_KEYS =
      setOf("apk", "goldens", "clock", "timeZone", "animations", "settleMs", "configs", "shots")
    private val CONFIG_KEYS =
      setOf(
        "widthDp",
        "heightDp",
        "densityDpi",
        "locale",
        "night",
        "fontScale",
        "qualifiers",
        "animations",
      )
    private val SHOT_KEYS =
      setOf(
        "name",
        "title",
        "activity",
        "preview",
        "extras",
        "configs",
        "settleMs",
        "tolerance",
        "maxDiffRatio",
        "maxDiffPixels",
        "mask",
      )
    private val GOLDEN_KEYS = setOf("tolerance", "maxDiffRatio", "maxDiffPixels", "mask")

    fun read(file: File): ShotsManifest {
      require(file.isFile) { "no such manifest: $file" }
      val json = file.extension.equals("json", ignoreCase = true)
      return parse(
        ScenarioRunner.parseDocument(file.readText(), json),
        file.absoluteFile.parentFile,
      )
    }

    /** [doc] as a manifest, its relative paths resolved against [baseDir]. */
    fun parse(doc: JsonObject, baseDir: File): ShotsManifest {
      doc.requireKnown(MANIFEST_KEYS, "the manifest")
      val animations = doc.boolean("animations") ?: false
      val settleMs = doc.int("settleMs") ?: DEFAULT_SETTLE_MS
      require(settleMs >= 0) { "settleMs must be 0 or more" }
      val configs =
        when (val c = doc["configs"]) {
          null -> listOf(ShotConfig(name = "default", animations = animations))
          is JsonObject -> c.map { (name, value) -> config(name, value, animations) }
          else -> throw IllegalArgumentException("configs is a map of name to configuration")
        }
      require(configs.isNotEmpty()) { "configs is empty" }
      val shotList =
        doc["shots"] as? JsonArray ?: throw IllegalArgumentException("the manifest needs shots")
      val shots = shotList.map { shot(it, settleMs, configs.map(ShotConfig::name)) }
      require(shots.isNotEmpty()) { "shots is empty" }
      shots
        .groupBy(Shot::name)
        .filterValues { it.size > 1 }
        .keys
        .firstOrNull()
        ?.let { throw IllegalArgumentException("shot '$it' is named twice") }
      val clock = doc.string("clock") ?: DEFAULT_CLOCK
      return ShotsManifest(
        apk = doc.string("apk")?.let { baseDir.resolve(it).normalize() },
        goldens = baseDir.resolve(doc.string("goldens") ?: "goldens").normalize(),
        clock = clock.takeUnless { it == "host" },
        timeZone = doc.string("timeZone") ?: "UTC",
        configs = configs,
        shots = shots,
      )
    }

    private fun config(name: String, value: JsonElement, animations: Boolean): ShotConfig {
      require(name.matches(NAME)) { "config '$name': a name is letters, digits, '_' and '-'" }
      val o = value as? JsonObject ?: throw IllegalArgumentException("config '$name' is a map")
      o.requireKnown(CONFIG_KEYS, "config '$name'")
      val fontScale = (o["fontScale"] as? JsonPrimitive)?.doubleOrNull
      require(fontScale == null || fontScale > 0) { "config '$name': fontScale must be positive" }
      return ShotConfig(
        name = name,
        widthDp = o.int("widthDp"),
        heightDp = o.int("heightDp"),
        densityDpi = o.int("densityDpi"),
        locale = o.string("locale"),
        night = o.boolean("night"),
        fontScale = fontScale,
        qualifiers = o.string("qualifiers"),
        animations = o.boolean("animations") ?: animations,
      )
    }

    private fun shot(value: JsonElement, settleMs: Int, configs: List<String>): Shot {
      val o = value as? JsonObject ?: throw IllegalArgumentException("a shot is a map")
      val name = o.string("name") ?: throw IllegalArgumentException("a shot needs a name")
      require(name.matches(NAME)) { "shot '$name': a name is letters, digits, '_' and '-'" }
      o.requireKnown(SHOT_KEYS, "shot '$name'")
      val activity = o.string("activity")
      val preview = o.string("preview")
      require((activity == null) != (preview == null)) {
        "shot '$name' needs one of activity and preview"
      }
      val extras =
        when (val e = o["extras"]) {
          null -> JsonObject(emptyMap())
          is JsonObject -> e
          else -> throw IllegalArgumentException("shot '$name': extras is a map")
        }
      val only =
        (o["configs"] as? JsonArray)?.map {
          (it as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalArgumentException("shot '$name': configs is a list of names")
        }
      only
        ?.firstOrNull { it !in configs }
        ?.let { throw IllegalArgumentException("shot '$name' names no such config '$it'") }
      val settle = o.int("settleMs") ?: settleMs
      require(settle >= 0) { "shot '$name': settleMs must be 0 or more" }
      val golden =
        GoldenScreenshots.Options.parse(
          buildJsonObject {
            put("name", name)
            GOLDEN_KEYS.forEach { key -> o[key]?.let { put(key, it) } }
          },
          name,
        )
      return Shot(
        name = name,
        title = o.string("title"),
        activity = activity,
        preview = preview,
        extras = extras,
        configs = only,
        settleMs = settle,
        golden = golden,
      )
    }

    private fun JsonObject.requireKnown(known: Set<String>, where: String) {
      (keys - known).firstOrNull()?.let {
        throw IllegalArgumentException(
          "$where has no '$it' (it takes ${known.sorted().joinToString()})",
        )
      }
    }

    private fun JsonObject.string(key: String): String? =
      (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(key: String): Int? =
      this[key]?.let {
        (it as? JsonPrimitive)?.intOrNull
          ?: throw IllegalArgumentException("'$key' must be a whole number")
      }

    private fun JsonObject.boolean(key: String): Boolean? =
      this[key]?.let {
        (it as? JsonPrimitive)?.booleanOrNull
          ?: throw IllegalArgumentException("'$key' must be true or false")
      }
  }
}

/** One device configuration every shot is drawn in; a field left null is the backend's default. */
internal data class ShotConfig(
  val name: String,
  val widthDp: Int? = null,
  val heightDp: Int? = null,
  val densityDpi: Int? = null,
  /** A BCP-47 tag, `de-DE`. */
  val locale: String? = null,
  val night: Boolean? = null,
  val fontScale: Double? = null,
  /** The backend's own display qualifiers, in place of a size and density from the fields above. */
  val qualifiers: String? = null,
  /** Whether animations run. Off, an animation is at its end in every frame. */
  val animations: Boolean = false,
)

internal data class Shot(
  val name: String,
  val title: String? = null,
  /** The activity to start, `.Name` or fully qualified; or [preview]. */
  val activity: String? = null,
  /** A `@Preview` function as `PreviewActivity` names it: `<file class>.<function>`. */
  val preview: String? = null,
  val extras: JsonObject = JsonObject(emptyMap()),
  /** The configurations this shot is drawn in; null for all of them. */
  val configs: List<String>? = null,
  /** How far the device's clock is moved on once the screen is still, before the frame is taken. */
  val settleMs: Int = ShotsManifest.DEFAULT_SETTLE_MS,
  val golden: GoldenScreenshots.Options,
) {
  /** The `startActivity` intent that shows this screen. */
  fun intent(): JsonObject = buildJsonObject {
    put("component", activity ?: ShotsManifest.PREVIEW_ACTIVITY)
    val all =
      if (preview == null) extras else JsonObject(extras + ("composable" to JsonPrimitive(preview)))
    if (all.isNotEmpty()) put("extras", all)
  }
}

/** A running app, driven over the simulator's JSON-lines control channel. */
internal interface ShotsDevice : AutoCloseable {
  /** Sends [cmd] with [args] and returns its result, or throws [ShotsCommandException]. */
  fun command(cmd: String, args: JsonObject = JsonObject(emptyMap())): JsonObject
}

/** The device answered a command with an error. */
internal class ShotsCommandException(val cmd: String, message: String) : Exception(message)

/**
 * What runs the app. Everything `shots` does to a running app goes through [ShotsDevice.command]; a
 * backend only starts the app in a configuration.
 */
internal interface ShotsBackend {
  /** Names the golden directory: goldens differ between backends, so each keeps its own. */
  val name: String

  /**
   * Starts [apk] in [config], its clock at [clock] in [timeZone] (null: the host's) from before the
   * app's first code where the backend can.
   */
  fun launch(apk: File, config: ShotConfig, clock: String?, timeZone: String): ShotsDevice
}

/** What became of one shot in one configuration. */
internal data class ShotResult(
  val id: String,
  val config: String,
  val shot: String,
  val title: String,
  /** `passed`, `updated`, `recorded`, `failed`, `unstable` or `error`. */
  val status: String,
  val detail: String,
  val file: File? = null,
  val sha256: String? = null,
  val golden: File? = null,
  val diff: File? = null,
) {
  val ok: Boolean
    get() = status == "passed" || status == "updated"
}

internal data class ShotsReport(
  val backend: String,
  val runs: Int,
  val results: List<ShotResult>,
  /** What the backend could not do, each said once: a screen may then differ between runs. */
  val warnings: List<String>,
) {
  val passed: Boolean
    get() = results.all(ShotResult::ok)

  fun toJson(): JsonObject = buildJsonObject {
    put("backend", backend)
    put("runs", runs)
    put("passed", passed)
    put(
      "shots",
      buildJsonArray {
        results.forEach { r ->
          add(
            buildJsonObject {
              put("id", r.id)
              put("config", r.config)
              put("shot", r.shot)
              put("status", r.status)
              put("detail", r.detail)
              r.file?.let { put("file", it.path) }
              r.sha256?.let { put("sha256", it) }
              r.golden?.let { put("golden", it.path) }
              r.diff?.let { put("diff", it.path) }
            },
          )
        }
      },
    )
    put("warnings", buildJsonArray { warnings.forEach { add(JsonPrimitive(it)) } })
  }
}

/**
 * Draws every shot of a [ShotsManifest] in every configuration and checks each against its golden.
 *
 * One app is started per configuration. Before each shot the clock is put back to the manifest's
 * instant and stopped, the app is force-stopped and the screen started; once the screen is still
 * the device's clock is moved on by the shot's `settleMs`, so that what the framework draws from
 * elapsed time (a list's scrollbar fading out) is over, and the frame is taken when the screen is
 * still again. With animations off, an animation that never ends is drawn at one fixed frame.
 *
 * With [runs] above one, the whole capture is repeated in a new app each time and a shot whose
 * bytes differ between runs is `unstable`.
 */
internal class ShotsRunner(
  private val manifest: ShotsManifest,
  private val backend: ShotsBackend,
  private val apk: File,
  private val out: File,
  private val goldens: File = manifest.goldens,
  private val update: Boolean = false,
  private val runs: Int = 1,
  private val onlyShots: Set<String>? = null,
  private val onlyConfigs: Set<String>? = null,
  private val log: (String) -> Unit = {},
) {
  private val warnings = linkedSetOf<String>()
  private val prettyJson = Json { prettyPrint = true }

  fun run(): ShotsReport {
    require(runs >= 1) { "--repeat must be 1 or more" }
    out.mkdirs()
    val configs = manifest.configs.filter { onlyConfigs == null || it.name in onlyConfigs }
    require(configs.isNotEmpty()) { "no configuration is left to run" }
    val results = linkedMapOf<String, ShotResult>()
    for (run in 1..runs) {
      for (config in configs) {
        val shots =
          manifest.shots.filter {
            (onlyShots == null || it.name in onlyShots) &&
              (it.configs == null || config.name in it.configs)
          }
        if (shots.isEmpty()) continue
        log("${config.name}: starting the app (run $run of $runs)")
        runConfig(config, shots, run, results)
      }
    }
    require(results.isNotEmpty()) { "no shot is left to run" }
    val report = ShotsReport(backend.name, runs, results.values.toList(), warnings.toList())
    writeIndex(report)
    File(out, "report.json")
      .writeText(prettyJson.encodeToString(JsonObject.serializer(), report.toJson()) + "\n")
    return report
  }

  private fun runConfig(
    config: ShotConfig,
    shots: List<Shot>,
    run: Int,
    results: MutableMap<String, ShotResult>,
  ) {
    val device =
      try {
        backend.launch(apk, config, manifest.clock, manifest.timeZone)
      } catch (e: Exception) {
        shots.forEach { shot ->
          val id = id(config, shot)
          val first = results[id]
          val detail = "the app did not start: ${e.message}"
          results[id] =
            if (run == 1 || first == null) error(config, shot, detail)
            else first.copy(status = "error", detail = "run $run: $detail")
        }
        return
      }
    device.use {
      if (!config.animations) {
        ANIMATION_SCALES.forEach { key ->
          optional(device, "settings", "turn animations off") {
            put("op", "put")
            put("namespace", "global")
            put("key", key)
            put("value", "0")
          }
        }
      }
      for (shot in shots) {
        val id = id(config, shot)
        val first = results[id]
        if (run > 1 && (first == null || first.file == null)) continue
        val file = if (run == 1) File(out, "$id.png") else File(out, "$id.run$run.png")
        val failure = capture(device, shot, file)
        if (failure != null) {
          file.delete()
          if (run == 1) results[id] = error(config, shot, failure)
          else results[id] = first!!.copy(status = "error", detail = "run $run: $failure")
          log("  $id: error: $failure")
          continue
        }
        if (run == 1) {
          results[id] = check(config, shot, file)
          log("  $id: ${results[id]!!.status}")
        } else if (file.readBytes().contentEquals(first!!.file!!.readBytes())) {
          file.delete()
        } else {
          results[id] =
            first.copy(
              status = "unstable",
              detail =
                "run $run drew a different frame than run 1 (${file.name} beside ${first.file.name})",
            )
          log("  $id: unstable in run $run")
        }
      }
    }
  }

  /** Shows [shot] and writes its frame to [file]; returns what went wrong, or null. */
  private fun capture(device: ShotsDevice, shot: Shot, file: File): String? {
    try {
      manifest.clock?.let { at ->
        optional(device, "clock", "set the clock") {
          put("time", at)
          put("timeZone", manifest.timeZone)
          put("frozen", true)
        }
      }
      device.command(
        "startActivity",
        buildJsonObject {
          put("intent", shot.intent())
          put("forceStop", true)
        },
      )
      still(device)
      if (shot.settleMs > 0) {
        optional(device, "clock", "move the clock on") { put("advanceMs", shot.settleMs) }
        still(device)
      }
      file.absoluteFile.parentFile?.mkdirs()
      val reply = device.command("screenshot", buildJsonObject { put("path", file.absolutePath) })
      if (!file.isFile) {
        val png =
          (reply["png"] as? JsonPrimitive)?.contentOrNull ?: return "the screenshot wrote no file"
        file.writeBytes(java.util.Base64.getDecoder().decode(png))
      }
      return null
    } catch (e: ShotsCommandException) {
      return "${e.cmd}: ${e.message}"
    }
  }

  private fun still(device: ShotsDevice) {
    val reply = optional(device, "wait", "wait for a still screen") { put("until", "still") }
    if ((reply?.get("still") as? JsonPrimitive)?.booleanOrNull == false) {
      warnings += "a screen was still changing when its frame was taken: it may differ between runs"
    }
  }

  /** A command a backend may not have: its failure is a warning, said once, and not the shot's. */
  private fun optional(
    device: ShotsDevice,
    cmd: String,
    what: String,
    args: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
  ): JsonObject? =
    try {
      device.command(cmd, buildJsonObject(args))
    } catch (e: ShotsCommandException) {
      warnings += "${backend.name} could not $what (${e.message}): screens may differ between runs"
      null
    }

  private fun check(config: ShotConfig, shot: Shot, file: File): ShotResult {
    val frame = ImageIO.read(file) ?: return error(config, shot, "$file is not a readable PNG")
    val outcome =
      GoldenScreenshots.check(
        frame,
        shot.golden,
        GoldenScreenshots.Context(
          dir = File(goldens, "${backend.name}/${config.name}"),
          update = update,
          reportDir = File(out, "diff/${config.name}"),
        ),
      )
    val status =
      when {
        outcome.actual == "updated" -> "updated"
        outcome.actual == "recorded" -> "recorded"
        outcome.passed -> "passed"
        else -> "failed"
      }
    return ShotResult(
      id = id(config, shot),
      config = config.name,
      shot = shot.name,
      title = title(config, shot),
      status = status,
      detail = outcome.detail,
      file = file,
      sha256 = sha256(file),
      golden = outcome.goldenFile,
      diff = outcome.diffFile,
    )
  }

  private fun error(config: ShotConfig, shot: Shot, detail: String) =
    ShotResult(id(config, shot), config.name, shot.name, title(config, shot), "error", detail)

  private fun id(config: ShotConfig, shot: Shot) = "${config.name}.${shot.name}"

  private fun title(config: ShotConfig, shot: Shot) = "${shot.title ?: shot.name} (${config.name})"

  /** `index.json`, as `.github/web-preview/web_preview.py` reads it: the frames in order. */
  private fun writeIndex(report: ShotsReport) {
    val index = buildJsonArray {
      report.results
        .filter { it.file != null }
        .forEach { r ->
          add(
            buildJsonObject {
              put("id", r.id)
              put("title", r.title)
            },
          )
        }
    }
    File(out, "index.json")
      .writeText(prettyJson.encodeToString(JsonArray.serializer(), index) + "\n")
  }

  companion object {
    val ANIMATION_SCALES =
      listOf("animator_duration_scale", "transition_animation_scale", "window_animation_scale")

    fun sha256(file: File): String =
      MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") {
        "%02x".format(it)
      }
  }
}
