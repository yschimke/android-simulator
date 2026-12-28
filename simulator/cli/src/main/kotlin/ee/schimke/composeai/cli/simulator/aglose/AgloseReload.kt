package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.LiveReload
import ee.schimke.composeai.cli.simulator.flagValue
import ee.schimke.composeai.cli.simulator.flagValuesAll
import ee.schimke.composeai.cli.simulator.toJson
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Which APK the app is started from, and the two commands that change it: `update` to another file,
 * `reload` to what the app's Gradle build ([project]) makes of its sources now.
 *
 * A reload builds the APK and starts the app again on it. apksim keeps each class it has translated
 * by its content, so that start costs little more than a `restart`. There is no hot swap.
 */
internal class AgloseReload(
  apk: File,
  /** Builds the app's APK; null without `--project`. */
  private val project: (() -> Pair<LiveReload.Build, File?>)? = null,
  /** Where a built APK is copied to: Gradle writes the next one over the file it built before. */
  private val work: File? = null,
) {
  /** What the next start runs. */
  @Volatile
  var apk: File = apk
    private set

  init {
    if (project != null) this.apk = copy(apk)
  }

  /** The app came up on [apk]; if it did not, a reload that changes nothing starts it again. */
  private var up = true

  /** What a build made: [apk] is a copy, null when nothing was. */
  class Built(val build: LiveReload.Build, val apk: File?, val order: Int)

  private var builds = 0

  /** The order of the build that the app runs. */
  private var runs = 0

  /** Builds the APK. One at a time: an edit's own reload and a client's may meet. */
  fun build(): Built {
    val build =
      checkNotNull(project) { "reload needs a launch with --project <dir>, the app's Gradle build" }
    return synchronized(build) {
      val (made, file) = build()
      Built(made, if (made.ok) file?.let(::copy) else null, ++builds)
    }
  }

  private fun copy(built: File): File =
    Files.createTempDirectory(checkNotNull(work).toPath(), "apk")
      .toFile()
      .resolve(built.name)
      .also { Files.copy(built.toPath(), it.toPath()) }

  /** Starts the app on what [build] made, if that is not what it runs. */
  fun reload(
    request: JsonObject,
    built: Built = build(),
    restart: (keepData: Boolean, reason: String) -> JsonObject,
  ): JsonObject {
    val made = built.build
    check(made.ok) { "the build failed; the app keeps running.\n" + made.errors.joinToString("\n") }
    val next = checkNotNull(built.apk) { "the build made no APK" }
    val same =
      up && request.boolean("full") != true && Files.mismatch(next.toPath(), apk.toPath()) < 0
    if (same || built.order < runs) {
      next.parentFile.deleteRecursively()
      return buildJsonObject {
        put("mode", "unchanged")
        put("build", made.toJson())
      }
    }
    runs = built.order
    val answer = replace(next, request) { restart(it, "reload") }
    return JsonObject(
      answer + mapOf("mode" to JsonPrimitive("apk"), "build" to made.toJson()),
    )
  }

  fun update(
    request: JsonObject,
    restart: (keepData: Boolean, reason: String) -> JsonObject,
  ): JsonObject {
    val next =
      request.string("apk")?.let(::file)
        ?: throw IllegalArgumentException("update needs `apk`, the path of the new APK")
    require(next.isFile) { "no such APK: $next" }
    if (keepsData(request)) {
      val running = ApkFormFactor.packageOf(apk)
      val updated = ApkFormFactor.packageOf(next)
      require(running == updated) {
        "$next is $updated, not $running: its data cannot carry over (pass keepData: false)"
      }
    }
    // The build may write to the same file again, and what runs is compared with that.
    return replace(if (work == null) next else copy(next), request) { restart(it, "update") }
  }

  private fun replace(
    next: File,
    request: JsonObject,
    restart: (keepData: Boolean) -> JsonObject,
  ): JsonObject {
    val old = apk
    apk = next
    up = false
    val answer = restart(keepsData(request))
    up = true
    if (old != next && old.startsWith(work ?: next)) old.parentFile.deleteRecursively()
    return answer
  }

  private fun keepsData(request: JsonObject): Boolean =
    request.boolean("keepData") ?: (request.boolean("clearData") != true)

  companion object {
    const val PROJECT = "--project"
    const val LIVE = "--live"

    /** What says how [PROJECT] is built, beside its directory. */
    val OPTIONS = setOf("--module", "--variant", "--gradle-arg")

    /**
     * `compile` and `hotswap` say how the simulator is to avoid making an APK. Here one is always
     * made, so either value has the result asked for.
     */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "reload" to setOf("keepData", "clearData", "full", "compile", "hotswap"),
        "update" to setOf("apk", "keepData", "clearData"),
      )

    /**
     * The APK at [path] as apksim can open it: on a Mac Android's asset loader refuses a path with
     * `..` or `.` in it.
     */
    fun file(path: String): File {
      val file = File(path).absoluteFile
      return if (file.toPath().any { "$it" == ".." || "$it" == "." }) file.canonicalFile else file
    }

    /** The Gradle build that a launch's [args] name. */
    fun build(args: List<String>, work: File, log: (String) -> Unit): LiveReload {
      val dir = File(checkNotNull(args.flagValue(PROJECT))).absoluteFile
      require(listOf("settings.gradle.kts", "settings.gradle").any { dir.resolve(it).isFile }) {
        "$PROJECT $dir is not a Gradle build (no settings.gradle(.kts))"
      }
      return LiveReload(
        projectDir = dir,
        module = ":" + (args.flagValue("--module") ?: "app").removePrefix(":"),
        variant = args.flagValue("--variant") ?: "debug",
        gradleArguments = args.flagValuesAll("--gradle-arg"),
        workDir = work,
        log = log,
      )
    }

    /** An event that says how an edit's own reload went. */
    fun event(result: Result<Map<String, JsonElement>>): JsonObject =
      result.fold(
        { JsonObject(mapOf("event" to JsonPrimitive("reload")) + it) },
        {
          buildJsonObject {
            put("event", "reload")
            put("ok", false)
            put("error", it.message ?: "$it")
          }
        },
      )
  }
}
