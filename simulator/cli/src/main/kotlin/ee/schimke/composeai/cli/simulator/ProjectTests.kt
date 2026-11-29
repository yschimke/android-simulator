package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.simulator.launch.ApkConversionCache
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * `android-simulator --project <dir> --android-test`: the module's androidTest suite run from what
 * the compiler wrote, over APKs converted once, as `reload` runs an edit.
 *
 * The app and test APKs are a base, built (`assemble<Variant>` and `assemble<Variant>AndroidTest`)
 * when there is none, and [state] records the class directories' fingerprint they were built from.
 * Each later run compiles both (one Gradle build) and hands [LiveReload.prepare]'s diff to the
 * simulator: the app's changed classes in an overlay ahead of its converted jar, and the tests'
 * changed classes over the converted test APK's in one jar (the runner finds tests by reading a
 * jar). What only packaging delivers rebuilds that APK, and it becomes the new base.
 *
 * A run is its own process, so the base outlives it in [stateDir]: the APKs' paths and digests, and
 * both fingerprints. A base whose APKs changed since (another build wrote them) is built again, as
 * is one whose [buildStamp] changed: a dependency upgraded without an API or resource change leaves
 * every fingerprint as it was, while the APK still carries the old one. Overlays are named by their
 * content, so an unchanged run's command is the last one's, and `--pool` finds its standby.
 */
internal class ProjectTests(
  private val projectDir: File,
  module: String,
  variant: String,
  gradleArguments: List<String>,
  /** Where the base's record and the overlays live, one directory per project, module, variant. */
  private val stateDir: File,
  private val log: (String) -> Unit,
  /** Whether an edit's `.kt` files compile in the [WarmCompiler] (`--no-warm-compile` not). */
  warmCompile: Boolean = true,
  runner: ((List<String>) -> LiveReload.Build)? = null,
) : AutoCloseable {

  /**
   * This run's own files: each build's overlay before it is kept, and resource APKs relinked for
   * it, which the simulator reads for as long as it runs. Gone when this process exits.
   */
  private val work =
    java.nio.file.Files.createTempDirectory("compose-preview-tests").toFile().also { dir ->
      Runtime.getRuntime().addShutdownHook(Thread { dir.deleteRecursively() })
    }
  /**
   * The warm compiler, its state (each compilation's arguments, and the sources the outputs were
   * built from) kept in [warmState] between runs, since each run is a process of its own. Its
   * compiler starts with the run, so a run's compile is a cold one: still seconds where Gradle
   * rebuilds a multiplatform module for an edit to its shared code.
   */
  private val warm: WarmCompiler? =
    if (!warmCompile) null
    else
      WarmCompiler(
        projectDir = projectDir,
        workDir = File(work, "warm"),
        log = log,
        sourceDirs = { app.sourceDirs() },
        warmUp = false,
      )
  private val warmState = File(stateDir, "warm.json")
  val app =
    LiveReload(
      projectDir,
      module,
      variant,
      gradleArguments,
      File(work, "app"),
      log,
      warm = warm,
      runner = runner,
    )
  val tests =
    LiveReload(
      projectDir,
      module,
      variant,
      gradleArguments,
      File(work, "tests"),
      log,
      androidTest = true,
      warm = warm,
      runner = runner,
    )
  private val state = File(stateDir, "base.json")

  /** What a run starts from. */
  data class Prepared(
    /** The app's base APK, whose converted classes run under [appOverlay]. */
    val appApk: File,
    /** The APK the simulator loads resources from: [appApk], or it with relinked resources. */
    val appResourceApk: File,
    /** The app's classes changed since the base, or null. */
    val appOverlay: File?,
    val testApk: File,
    val testResourceApk: File,
    /** The tests' classes changed since the base, or null: [mergeTestJar] puts them over its. */
    val testOverlay: File?,
    val appChanged: List<String>,
    val testChanged: List<String>,
    /** Why an APK was built, when one was. */
    val built: String?,
    val buildMs: Long,
  )

  /** Brings the base up to date and works out this run's overlays; null when a build failed. */
  fun prepare(): Prepared? {
    warm?.restore(warmState)
    try {
      return prepareBase()
    } finally {
      warm?.save(warmState)
    }
  }

  private fun prepareBase(): Prepared? {
    val base = readBase()
    if (base == null) {
      val build = app.run(listOf(app.assembleTask, tests.assembleTask))
      if (!build.ok) return null
      val appApk = app.findApk() ?: return null.also { log("no APK under ${app.assembleTask}") }
      val testApk =
        tests.findApk() ?: return null.also { log("no test APK under ${tests.assembleTask}") }
      app.recordBaseline()
      tests.recordBaseline()
      writeBase(appApk, testApk)
      return Prepared(
        appApk,
        appApk,
        null,
        testApk,
        testApk,
        null,
        emptyList(),
        emptyList(),
        "no base for this project yet",
        build.ms,
      )
    }
    var (appApk, testApk) = base
    // One build compiles both: the tests' compile needs the app's. An edit to .kt files alone
    // compiles in the warm compiler, once a build has shown it the arguments.
    val build = warmBuild() ?: app.run(app.compileTasks + tests.compileTasks)
    if (!build.ok) return null
    var buildMs = build.ms
    var built: String? = null
    val appPlan = app.prepare(appApk, full = false, compile = false)
    val testPlan = tests.prepare(testApk, full = false, compile = false)
    for (plan in listOf(appPlan, testPlan)) {
      if (plan is LiveReload.Plan.Failed) {
        plan.build.errors.forEach { log(it) }
        return null
      }
    }
    if (appPlan is LiveReload.Plan.Rebuild) {
      appApk = appPlan.apk
      built = appPlan.reason
      buildMs += appPlan.build.ms
    }
    if (testPlan is LiveReload.Plan.Rebuild) {
      testApk = testPlan.apk
      built = listOfNotNull(built, "tests: ${testPlan.reason}").joinToString("; ")
      buildMs += testPlan.build.ms
    }
    if (built != null) writeBase(appApk, testApk)
    val appOverlay = appPlan as? LiveReload.Plan.Overlay
    val testOverlay = testPlan as? LiveReload.Plan.Overlay
    return Prepared(
      appApk,
      appOverlay?.resourceApk ?: appApk,
      appOverlay?.overlay?.let { keep(it, "app") },
      testApk,
      testOverlay?.resourceApk ?: testApk,
      testOverlay?.overlay?.let { keep(it, "tests") },
      appOverlay?.changedClasses.orEmpty(),
      testOverlay?.changedClasses.orEmpty(),
      built,
      buildMs,
    )
  }

  /** The edit compiled by the [warm] compiler, or null for Gradle to compile it. */
  private fun warmBuild(): LiveReload.Build? =
    when (val result = warm?.compile()) {
      is WarmCompiler.Result.Compiled ->
        LiveReload.Build(
          ok = true,
          ms = result.ms,
          tasks = listOf("warm compile of ${result.files.size} file(s)"),
          errors = emptyList(),
        )
      is WarmCompiler.Result.Fallback -> {
        log(
          "compose-preview android-simulator: warm compile: ${result.reason}; compiling with Gradle",
        )
        null
      }
      null -> null
    }

  /**
   * [overlay]'s classes over [convertedJar]'s, as one jar: the runner reads test classes from a
   * jar. Named by both, and reused while they are unchanged.
   */
  fun mergeTestJar(overlay: File, convertedJar: File): File {
    val name =
      digest(
        listOf(convertedJar.absolutePath, "${convertedJar.length()}", overlay.name)
          .joinToString("\n"),
      )
    val merged = File(stateDir, "tests-$name.jar")
    if (merged.isFile) return merged.also { it.setLastModified(System.currentTimeMillis()) }
    val partial = File(stateDir, "${merged.name}.partial-${ProcessHandle.current().pid()}")
    val written = HashSet<String>()
    ZipOutputStream(partial.outputStream().buffered()).use { out ->
      overlay
        .walkTopDown()
        .filter { it.isFile }
        .sortedBy { it.path }
        .forEach { file ->
          val entry = file.relativeTo(overlay).invariantSeparatorsPath
          if (written.add(entry)) {
            out.putNextEntry(ZipEntry(entry))
            file.inputStream().use { it.copyTo(out) }
            out.closeEntry()
          }
        }
      ZipFile(convertedJar).use { jar ->
        for (entry in jar.entries()) {
          if (entry.isDirectory || !written.add(entry.name)) continue
          out.putNextEntry(ZipEntry(entry.name))
          jar.getInputStream(entry).use { it.copyTo(out) }
          out.closeEntry()
        }
      }
    }
    partial.renameTo(merged)
    return merged
  }

  /**
   * [overlay] moved to a directory named by its content, beside the base, so a run with the same
   * edit has the same class path. The newest few of each kind are kept.
   */
  private fun keep(overlay: File, kind: String): File {
    val content =
      overlay
        .walkTopDown()
        .filter { it.isFile }
        .sortedBy { it.path }
        .joinToString("\n") {
          "${it.relativeTo(overlay).invariantSeparatorsPath}:${LiveReload.crc(it)}"
        }
    val kept = File(stateDir, "$kind-${digest(content)}")
    if (!kept.isDirectory) {
      val partial = File(stateDir, "${kept.name}.partial-${ProcessHandle.current().pid()}")
      partial.deleteRecursively()
      overlay.copyRecursively(partial)
      if (!partial.renameTo(kept)) partial.deleteRecursively()
    }
    kept.setLastModified(System.currentTimeMillis())
    prune(kind)
    return kept
  }

  /** Each kind's overlays and merged jars past the newest [KEEP]: older edits' classes. */
  private fun prune(kind: String) {
    stateDir
      .listFiles { f -> f.name.startsWith("$kind-") && !f.name.contains(".partial") }
      .orEmpty()
      .sortedByDescending { it.lastModified() }
      .drop(KEEP)
      .forEach { it.deleteRecursively() }
  }

  /** The recorded base's APKs, with both baselines restored; null when there is none, or stale. */
  private fun readBase(): Pair<File, File>? {
    val json =
      runCatching { Json.parseToJsonElement(state.readText()) as JsonObject }.getOrNull()
        ?: return null
    fun apk(key: String): File? {
      val entry = json[key] as? JsonObject ?: return null
      val path = (entry["path"] as? JsonPrimitive)?.contentOrNull ?: return null
      val sha = (entry["sha256"] as? JsonPrimitive)?.contentOrNull ?: return null
      val file = File(path)
      if (!file.isFile || ApkConversionCache.rememberedSha256(file) != sha) {
        log("compose-preview android-simulator: ${file.name} changed since the last run's base")
        return null
      }
      return file
    }
    if ((json["build"] as? JsonPrimitive)?.contentOrNull != buildStamp()) {
      log(
        "compose-preview android-simulator: the build's scripts changed since the last run's base",
      )
      return null
    }
    val appApk = apk("app") ?: return null
    val testApk = apk("tests") ?: return null
    val restored =
      (json["appBaseline"] as? JsonObject)?.let(app::restoreBaseline) == true &&
        (json["testBaseline"] as? JsonObject)?.let(tests::restoreBaseline) == true
    return if (restored) appApk to testApk else null
  }

  private fun writeBase(appApk: File, testApk: File) {
    stateDir.mkdirs()
    val json = buildJsonObject {
      put("build", buildStamp())
      put(
        "app",
        buildJsonObject {
          put("path", appApk.absolutePath)
          put("sha256", ApkConversionCache.rememberedSha256(appApk))
        },
      )
      put(
        "tests",
        buildJsonObject {
          put("path", testApk.absolutePath)
          put("sha256", ApkConversionCache.rememberedSha256(testApk))
        },
      )
      app.baselineJson()?.let { put("appBaseline", it) }
      tests.baselineJson()?.let { put("testBaseline", it) }
    }
    val partial = File(stateDir, "${state.name}.partial-${ProcessHandle.current().pid()}")
    partial.writeText(json.toString())
    if (!partial.renameTo(state)) {
      state.delete()
      partial.renameTo(state)
    }
  }

  /** Closes the Gradle connections; this run's files stay until the process exits. */
  /**
   * What the APKs' dependencies are declared in: every build script, version catalog and
   * `gradle.properties`, and the build logic of `buildSrc` and included builds
   * ([WarmCompiler.buildScripts]), by content. Any change rebuilds the base, which also catches a
   * dependency the compile would not notice.
   */
  fun buildStamp(): String =
    digest(
      WarmCompiler.buildScripts(projectDir).joinToString("\n") {
        "${it.relativeTo(projectDir).invariantSeparatorsPath}:${LiveReload.crc(it)}"
      },
    )

  override fun close() {
    app.close()
    tests.close()
  }

  companion object {
    /** Overlays and merged jars kept per kind: a few recent edits, for `--pool` and reruns. */
    const val KEEP = 4

    /** The [stateDir] for a project's module and variant, under [cacheDir]. */
    fun stateDir(cacheDir: File, projectDir: File, module: String, variant: String): File =
      File(cacheDir, "project-tests/${digest("${projectDir.absolutePath}\n$module\n$variant")}")

    private fun digest(text: String): String =
      MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(16)
  }
}
