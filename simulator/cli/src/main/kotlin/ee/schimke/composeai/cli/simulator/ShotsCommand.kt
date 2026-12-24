package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.simulator.desktop.DesktopCommand
import java.io.BufferedWriter
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * `android-simulator shots <manifest> [--apk <apk>] [--out <dir>] [--goldens <dir>]
 * [--update-goldens] [--repeat <n>] [--only <shot,...>] [--config <name,...>] [--backend
 * robolectric|aglose] [--simulator <launcher>] [-- <simulator flags>]`: golden screenshots of an
 * app's screens, each in every configuration of a [ShotsManifest].
 *
 * Writes `<config>.<shot>.png` per frame, `index.json` (the frames in order, as the repository's
 * `UI previews` comment reads them) and `report.json` into `--out`, and exits 0 when every frame
 * matches its golden, 2 otherwise.
 */
internal class ShotsCommand(private val args: List<String>) {

  fun run() {
    if (args.isEmpty() || args.first() in setOf("-h", "--help", "help")) {
      println(USAGE)
      return
    }
    val split = args.indexOf("--")
    val own = if (split < 0) args else args.subList(0, split)
    val passthrough = if (split < 0) emptyList() else args.subList(split + 1, args.size)
    val report =
      try {
        runner(own, passthrough).run()
      } catch (e: IllegalArgumentException) {
        System.err.println("android-simulator shots: ${e.message}")
        exitProcess(2)
      }
    report.results.forEach { r ->
      if (!r.ok) System.err.println("${r.status.uppercase()} ${r.id}: ${r.detail}")
    }
    report.warnings.forEach { System.err.println("warning: $it") }
    val failed = report.results.count { !it.ok }
    println(
      "${report.results.size} shots on ${report.backend}" +
        (if (report.runs > 1) ", ${report.runs} runs each" else "") +
        ": ${report.results.size - failed} passed, $failed failed",
    )
    if (!report.passed) exitProcess(2)
  }

  private fun runner(own: List<String>, passthrough: List<String>): ShotsRunner {
    val manifestPath =
      positionals(own).firstOrNull() ?: throw IllegalArgumentException("missing <manifest>")
    val manifest = ShotsManifest.read(File(manifestPath))
    val apk =
      own.flagValue("--apk")?.let(::File)
        ?: manifest.apk
        ?: throw IllegalArgumentException("no app: the manifest has no apk, and there is no --apk")
    require(apk.isFile) { "no such APK: $apk" }
    val out = File(own.flagValue("--out") ?: "build/shots")
    val backend =
      when (val name = own.flagValue("--backend") ?: RobolectricShotsBackend.NAME) {
        RobolectricShotsBackend.NAME ->
          RobolectricShotsBackend(launcher(own), passthrough, File(out, "logs"))
        AgloseShotsBackend.NAME -> AgloseShotsBackend(launcher(own), passthrough, File(out, "logs"))
        else ->
          throw IllegalArgumentException(
            "unknown backend '$name' (this build has ${RobolectricShotsBackend.NAME} and " +
              "${AgloseShotsBackend.NAME})",
          )
      }
    val repeat =
      own.flagValue("--repeat")?.let {
        it.toIntOrNull() ?: throw IllegalArgumentException("--repeat takes a number")
      } ?: 1
    return ShotsRunner(
      manifest = manifest,
      backend = backend,
      apk = apk.absoluteFile,
      out = out,
      goldens = own.flagValue("--goldens")?.let(::File) ?: manifest.goldens,
      update = "--update-goldens" in own,
      runs = repeat,
      onlyShots = own.flagValue("--only")?.split(',')?.toSet(),
      onlyConfigs = own.flagValue("--config")?.split(',')?.toSet(),
      log = { System.err.println(it) },
    )
  }

  private fun launcher(own: List<String>): File =
    own.flagValue("--simulator")?.let(::File)
      ?: DesktopCommand.launcherScript()
      ?: throw IllegalArgumentException(
        "cannot tell where the android-simulator launcher is; pass --simulator <path>",
      )

  private fun positionals(own: List<String>): List<String> = buildList {
    var i = 0
    while (i < own.size) {
      val a = own[i]
      when {
        a in VALUE_FLAGS -> i += 2
        a.startsWith("-") -> i++
        else -> {
          add(a)
          i++
        }
      }
    }
  }

  companion object {
    private val VALUE_FLAGS =
      setOf(
        "--apk",
        "--out",
        "--goldens",
        "--repeat",
        "--only",
        "--config",
        "--backend",
        "--simulator",
      )

    val USAGE =
      """
      Usage:
        android-simulator shots <manifest.yaml> [options] [-- <simulator flags>]

      Draws each screen of the manifest in each of its configurations and compares the frame
      with its golden, <goldens>/<backend>/<config>/<shot>.png. Writes <config>.<shot>.png,
      index.json and report.json into --out. Exits 0 when every frame matches, 2 otherwise.

      Options:
        --apk <apk>           The app (default: the manifest's apk)
        --out <dir>           Where frames and reports go (default: build/shots)
        --goldens <dir>       Where goldens are kept (default: the manifest's, else goldens/
                              beside it)
        --update-goldens      Write every golden from this run instead of comparing
        --repeat <n>          Draw everything n times, each in a new app, and fail a shot
                              whose bytes differ between runs
        --only <shot,...>     Only these shots
        --config <name,...>   Only these configurations
        --backend <name>      What runs the app: robolectric (default), or aglose for aglose's
                              apksim. Each has goldens of its own
        --simulator <path>    The android-simulator launcher (default: this one)
        -- <flags>            Passed to each simulator launch, e.g. -- --java <JDK 21>
      """
        .trimIndent()
  }
}

/**
 * Runs the app in this simulator, one `android-simulator <apk> --control stdio --headless` process
 * per configuration.
 *
 * A configuration with a size or density is a display of its own: the launch's `--qualifiers`
 * ([launchQualifiers]), which replace the form factor's. One with only a locale or night starts on
 * the form factor's display (a watch's is round) and changes that ([overrides]), so it keeps the
 * rest. The clock is a `--state` file's `clock:` section, which applies before
 * `Application.onCreate()`.
 */
internal open class RobolectricShotsBackend(
  private val launcher: File,
  private val extraFlags: List<String>,
  private val logDir: File,
) : ShotsBackend {
  override val name: String = NAME

  /** The display the app starts on, and what is changed of it once it runs. */
  protected open fun display(config: ShotConfig): Pair<String?, List<String>> =
    launchQualifiers(config) to overrides(config)

  override fun launch(
    apk: File,
    config: ShotConfig,
    clock: String?,
    timeZone: String,
  ): ShotsDevice {
    logDir.mkdirs()
    val (qualifiers, changes) = display(config)
    val command = buildList {
      add(launcher.path)
      add(apk.path)
      addAll(listOf("--control", "stdio", "--headless"))
      addAll(listOf("--backend", name))
      qualifiers?.let { addAll(listOf("--qualifiers", it)) }
      config.fontScale?.let { addAll(listOf("--font-scale", it.toString())) }
      if (clock != null) addAll(listOf("--state", stateFile(clock, timeZone).path))
      addAll(extraFlags)
    }
    val process =
      ProcessBuilder(command)
        .redirectError(File(logDir, "${config.name}.log"))
        .redirectInput(ProcessBuilder.Redirect.PIPE)
        .start()
    val device = ProcessShotsDevice(process)
    try {
      device.command("info", timeoutMs = LAUNCH_TIMEOUT_MS)
      changes.forEach { value ->
        device.command("qualifiers", JsonObject(mapOf("value" to JsonPrimitive(value))))
      }
    } catch (e: Exception) {
      device.close()
      throw IllegalStateException("${e.message} (log: ${File(logDir, "${config.name}.log")})")
    }
    return device
  }

  private fun stateFile(clock: String, timeZone: String): File =
    Files.createTempFile("shots-state", ".yaml").toFile().apply {
      deleteOnExit()
      writeText(
        "schema: android-simulator-state/v1\nname: shots\nclock:\n" +
          "  time: \"$clock\"\n  timeZone: \"$timeZone\"\n  frozen: true\n",
      )
    }

  companion object {
    const val NAME = "robolectric"
    const val LAUNCH_TIMEOUT_MS = 600_000L

    private fun sized(config: ShotConfig) =
      config.widthDp != null || config.heightDp != null || config.densityDpi != null

    /**
     * The display the app starts on, as `--qualifiers` in the order the platform lists them: the
     * configuration's own, else one made of its fields when it has a size or density, else null for
     * the form factor's.
     */
    fun launchQualifiers(config: ShotConfig): String? {
      config.qualifiers?.let {
        return it
      }
      if (!sized(config)) return null
      return listOfNotNull(
          config.locale?.let(::localeQualifier),
          config.widthDp?.let { "w${it}dp" },
          config.heightDp?.let { "h${it}dp" },
          config.night?.let { if (it) "night" else "notnight" },
          config.densityDpi?.let { "${it}dpi" },
        )
        .joinToString("-")
    }

    /**
     * The locale and night of a [config] that starts on a display it did not make, as `qualifiers`
     * commands that change it (`+`). Each goes alone: the simulator cannot parse a locale together
     * with a qualifier that sorts after the layout direction. A size is never changed this way: a
     * display resized after launch is drawn without elevation shadows.
     */
    fun overrides(config: ShotConfig): List<String> {
      if (config.qualifiers == null && sized(config)) return emptyList()
      return listOfNotNull(
        config.locale?.let { "+" + localeQualifier(it) },
        config.night?.let { if (it) "+night" else "+notnight" },
      )
    }

    /** `de` as `de`, `de-DE` as `de-rDE`, and a tag with a script as `b+sr+Latn+RS`. */
    fun localeQualifier(tag: String): String {
      val parts = tag.split('-', '_')
      return when {
        parts.size == 1 -> parts[0]
        parts.size == 2 && parts[1].length == 2 -> "${parts[0]}-r${parts[1].uppercase()}"
        else -> "b+" + parts.joinToString("+")
      }
    }
  }
}

/**
 * Runs the app in aglose's apksim, as `android-simulator --backend aglose` does. It starts in any
 * locale or night mode on the display it has, so nothing is changed after the launch.
 */
internal class AgloseShotsBackend(launcher: File, extraFlags: List<String>, logDir: File) :
  RobolectricShotsBackend(launcher, extraFlags, logDir) {
  override val name: String = NAME

  override fun display(config: ShotConfig): Pair<String?, List<String>> =
    launchDisplay(config) to emptyList()

  companion object {
    const val NAME = "aglose"

    fun launchDisplay(config: ShotConfig): String? =
      (listOfNotNull(RobolectricShotsBackend.launchQualifiers(config)) +
          RobolectricShotsBackend.overrides(config).map { it.removePrefix("+") })
        .joinToString("-")
        .ifEmpty { null }
  }
}

/** A simulator process, its stdout read as the control channel's reply and event lines. */
internal class ProcessShotsDevice(private val process: Process) : ShotsDevice {
  private val json = Json { ignoreUnknownKeys = true }
  private val writer: BufferedWriter = process.outputStream.bufferedWriter()
  private val replies = LinkedBlockingQueue<JsonObject>()
  private var nextId = 0

  init {
    thread(isDaemon = true, name = "shots-control") {
      process.inputStream.bufferedReader().useLines { lines ->
        lines.forEach { line ->
          val obj = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull()
          if (obj != null && obj["id"] != null) replies.put(obj)
        }
      }
      replies.put(END)
    }
  }

  override fun command(cmd: String, args: JsonObject): JsonObject =
    command(cmd, args, COMMAND_TIMEOUT_MS)

  fun command(
    cmd: String,
    args: JsonObject = JsonObject(emptyMap()),
    timeoutMs: Long,
  ): JsonObject {
    val id = ++nextId
    val request = JsonObject(args + mapOf("id" to JsonPrimitive(id), "cmd" to JsonPrimitive(cmd)))
    try {
      writer.write(request.toString())
      writer.newLine()
      writer.flush()
    } catch (e: java.io.IOException) {
      throw ShotsCommandException(cmd, "the simulator has exited")
    }
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
      val left = deadline - System.nanoTime()
      val reply =
        replies.poll(left.coerceAtLeast(0), TimeUnit.NANOSECONDS)
          ?: throw ShotsCommandException(cmd, "no answer in ${timeoutMs / 1000} s")
      if (reply === END) {
        replies.put(END)
        throw ShotsCommandException(cmd, "the simulator exited")
      }
      if ((reply["id"] as? JsonPrimitive)?.contentOrNull != id.toString()) continue
      if ((reply["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
        val error = (reply["error"] as? JsonPrimitive)?.contentOrNull ?: "failed"
        throw ShotsCommandException(cmd, error.lineSequence().first())
      }
      return reply["result"] as? JsonObject ?: JsonObject(emptyMap())
    }
  }

  override fun close() {
    runCatching {
      writer.write("""{"id":${++nextId},"cmd":"quit"}""")
      writer.newLine()
      writer.flush()
    }
    if (!process.waitFor(QUIT_GRACE_S, TimeUnit.SECONDS)) destroyTree(process)
  }

  private companion object {
    const val COMMAND_TIMEOUT_MS = 120_000L
    const val QUIT_GRACE_S = 10L
    val END = JsonObject(mapOf("end" to JsonPrimitive(true)))
  }
}
