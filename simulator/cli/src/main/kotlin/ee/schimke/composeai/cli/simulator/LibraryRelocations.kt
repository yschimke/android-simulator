package ee.schimke.composeai.cli.simulator

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The app's own copy of Guava, where the simulator's would break it: `:simulator-core`'s
 * `LibraryRelocation`, run on a converted jar.
 *
 * The sandbox serves the app's own classes first, except Guava, which Robolectric's sandboxed code
 * links against and so comes from the simulator's runtime (`SimulatorSandboxClassLoader`). A
 * release (R8) APK's Guava has been rewritten, and its code calls what only that copy has.
 * `LibraryRelocation` finds the packages whose references fail against the runtime's copy and
 * renames the app's classes in them, writing a second jar beside the converted one:
 * ```
 * <converter stamp>/
 *   classes.jar                          the converted classes (and the incremental index's input)
 *   relocation-<stamp>.json              what the relocation decided, for these runtime jars
 *   classes-relocated-<stamp>.jar        the jar the simulator runs, when anything was relocated
 *   classes-relocated-<stamp>.jar.renames  the digest of the renames that jar was written with
 *   previous-*                           the previous build's jars, between its conversion and
 *                                        this relocation, which copies its unchanged classes
 * ```
 *
 * Kept out of the converter stamp on purpose: the decision depends on the simulator's own jars,
 * which change with every release, and re-running it takes seconds where a conversion takes
 * minutes. Its stamp is the runtime jars' names and sizes.
 */
internal object LibraryRelocations {
  const val MAIN = "ee.schimke.composeai.simulator.LibraryRelocation"
  const val RUNTIME_PROPERTY = "composeai.simulator.relocation.runtime"
  const val BOUNDARY_PROPERTY = "composeai.simulator.relocation.boundary"
  const val CONTEXT_PROPERTY = "composeai.simulator.relocation.context"
  const val PREVIOUS_PROPERTY = "composeai.simulator.relocation.previous"

  /** Names the previous build's jars take in the new entry's directory. */
  const val PREVIOUS_PREFIX = "previous-"
  const val RENAMES_SUFFIX = ".renames"

  /** `0` turns relocation off: the app runs against the runtime's copies, as before. */
  const val ENV = "COMPOSE_PREVIEW_SIMULATOR_RELOCATION"

  const val HEAP = "2g"

  /** What a relocation decided: [jar] to run, if anything moved, and the [packages] that did. */
  data class Outcome(val jar: File?, val packages: List<String>, val summary: String)

  /**
   * Names and sizes of [runtimeJars], and the [context] (an app's relocated jar, for its test APK):
   * what a decision depends on.
   */
  fun stamp(runtimeJars: List<File>, context: File?): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("relocation-2".toByteArray())
    for (jar in runtimeJars) {
      digest.update("${jar.name}:${jar.length()}\n".toByteArray())
    }
    context?.let { digest.update("context:${it.path}:${it.length()}".toByteArray()) }
    return digest.digest().joinToString("") { "%02x".format(it) }.take(16)
  }

  /** The relocation JVM's command line. Pure, for tests. */
  fun command(
    java: File,
    classpath: List<File>,
    classesJar: File,
    out: File,
    androidJar: File,
    runtime: List<File>,
    boundary: List<File>,
    context: File?,
    previous: List<File> = emptyList(),
  ): List<String> =
    listOfNotNull(
      java.path,
      "-Xmx$HEAP",
      "-XX:+UseSerialGC",
      "-D$RUNTIME_PROPERTY=" + runtime.joinToString(File.pathSeparator) { it.path },
      "-D$BOUNDARY_PROPERTY=" + boundary.joinToString(File.pathSeparator) { it.path },
      context?.let { "-D$CONTEXT_PROPERTY=" + it.path },
      previous
        .takeIf { it.isNotEmpty() }
        ?.let { jars ->
          "-D$PREVIOUS_PROPERTY=" + jars.joinToString(File.pathSeparator) { it.path }
        },
      "-cp",
      classpath.joinToString(File.pathSeparator) { it.path },
      MAIN,
      classesJar.path,
      out.path,
      androidJar.path,
    )

  /**
   * Keeps the previous build's converted jar and its relocations beside the new entry's [entryDir],
   * as hard links where it can, before the cache prunes that build: [ensure] hands them to the
   * relocation and then removes them.
   */
  fun keepPrevious(previousClassesJar: File, entryDir: File) {
    val from = previousClassesJar.absoluteFile.parentFile
    val names =
      listOf(previousClassesJar.name) +
        from
          .listFiles { f -> f.name.startsWith("classes-relocated-") && f.isFile }
          .orEmpty()
          .map { it.name }
          .filterNot { it.contains(".partial") }
    for (name in names) {
      val source = File(from, name)
      val target = File(entryDir, PREVIOUS_PREFIX + name)
      runCatching {
        Files.deleteIfExists(target.toPath())
        try {
          Files.createLink(target.toPath(), source.toPath())
        } catch (e: Exception) {
          Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
      }
        .onFailure { target.delete() }
    }
  }

  /** The previous build's jars [keepPrevious] left in [dir]. */
  fun clearPrevious(dir: File) {
    dir.listFiles { f -> f.name.startsWith(PREVIOUS_PREFIX) }.orEmpty().forEach { it.delete() }
  }

  /**
   * [classesJar]'s relocation for [stamp], reusing the decision recorded beside it; otherwise [run]
   * writes the relocated jar to the file it is given (only when something moves) and returns
   * `LibraryRelocation`'s summary line. [run] is also given the previous build's converted and
   * relocated jars, when [keepPrevious] left both, for it to copy the classes that did not change.
   */
  fun ensure(
    classesJar: File,
    stamp: String,
    now: Long = System.currentTimeMillis(),
    run: (out: File, previous: List<File>) -> String,
  ): Outcome {
    val dir = classesJar.absoluteFile.parentFile
    try {
      return ensureIn(dir, stamp, now, run)
    } finally {
      clearPrevious(dir)
    }
  }

  private fun ensureIn(
    dir: File,
    stamp: String,
    now: Long,
    run: (out: File, previous: List<File>) -> String,
  ): Outcome {
    val decision = File(dir, "relocation-$stamp.json")
    val relocated = File(dir, "classes-relocated-$stamp.jar")
    if (decision.isFile) {
      val known = parse(decision.readText())
      if (known.isEmpty() || relocated.isFile) {
        // In use: another simulator's pruning leaves it alone.
        decision.setLastModified(now)
        if (known.isNotEmpty()) relocated.setLastModified(now)
        pruneStale(dir, stamp, now)
        return Outcome(relocated.takeIf { known.isNotEmpty() }, known, decision.readText().trim())
      }
    }
    val partial = File(dir, "${relocated.name}.partial-${ProcessHandle.current().pid()}")
    val partialRenames = File(dir, partial.name + RENAMES_SUFFIX)
    partial.delete()
    partialRenames.delete()
    val previous =
      listOf(
          File(dir, "${PREVIOUS_PREFIX}classes.jar"),
          File(dir, PREVIOUS_PREFIX + relocated.name),
        )
        .takeIf { files ->
          files.all { it.isFile } &&
            File(dir, PREVIOUS_PREFIX + relocated.name + RENAMES_SUFFIX).isFile
        }
        .orEmpty()
    val summary =
      try {
        run(partial, previous).trim()
      } catch (e: Exception) {
        partial.delete()
        partialRenames.delete()
        throw e
      }
    val packages = parse(summary)
    if (packages.isNotEmpty()) {
      check(partial.isFile) { "the relocation named packages but wrote no jar" }
      if (partialRenames.isFile) {
        Files.move(
          partialRenames.toPath(),
          File(dir, relocated.name + RENAMES_SUFFIX).toPath(),
          StandardCopyOption.REPLACE_EXISTING,
        )
      }
      Files.move(partial.toPath(), relocated.toPath(), StandardCopyOption.REPLACE_EXISTING)
    } else {
      partial.delete()
      partialRenames.delete()
    }
    val partialDecision = File(dir, "${decision.name}.partial-${ProcessHandle.current().pid()}")
    partialDecision.writeText(summary + "\n")
    Files.move(
      partialDecision.toPath(),
      decision.toPath(),
      StandardCopyOption.REPLACE_EXISTING,
    )
    pruneStale(dir, stamp, now)
    return Outcome(relocated.takeIf { packages.isNotEmpty() }, packages, summary)
  }

  /**
   * How long another runtime's relocation outlives its last use. Not deleted on sight: another
   * version of the simulator may be launching this APK at the same moment, from its own variant (or
   * still writing it). Each use refreshes a variant, so only one no launch has used for a day goes;
   * the whole entry goes with the APK's conversion when the cache prunes it.
   */
  const val STALE_MS = 24L * 60 * 60 * 1000

  /** Other runtimes' decisions, relocated jars and partial outputs unused for [STALE_MS]. */
  fun pruneStale(dir: File, stamp: String, now: Long) {
    dir
      .listFiles { f ->
        (f.name.startsWith("relocation-") || f.name.startsWith("classes-relocated-")) &&
          !f.name.contains(stamp) &&
          now - f.lastModified() > STALE_MS
      }
      .orEmpty()
      .forEach { it.delete() }
  }

  /** The `relocated` packages of a summary line; empty when there are none or it is unreadable. */
  fun parse(summary: String): List<String> = runCatching {
    (Json.parseToJsonElement(summary.trim()) as JsonObject)["relocated"] as JsonArray
  }
    .getOrNull()
    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
    .orEmpty()
}
