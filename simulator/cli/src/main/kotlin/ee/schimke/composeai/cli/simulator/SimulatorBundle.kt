package ee.schimke.composeai.cli.simulator

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * An app converted ahead of time, so that launching it processes nothing: a `.simapp` directory
 * holding what a launch would otherwise make from the APK.
 *
 * ```
 * app.simapp/
 *   bundle.json   what it was made from and by, and what launch would have read from the dex
 *   app.apk       the APK without its dex: manifest, resources, assets, native libraries, signing
 *   classes.jar   the classes the app runs from, converted (and relocated, when it needs that)
 * ```
 *
 * `android-simulator bundle <app.apk>` makes one, and every place that takes an APK takes one. A
 * bundle is never converted again: it carries no dex. It runs only on a simulator whose converter
 * and shared libraries are the ones that made it, which a release's own bundles always are; any
 * other simulator refuses it ([mismatch]), saying how to rebuild it.
 */
internal data class SimulatorBundle(val dir: File, val manifest: Manifest) {

  /** The APK the simulator loads as its resources, which has no dex. */
  val apk: File
    get() = File(dir, APP_APK)

  /** The classes the app runs from. */
  val classesJar: File
    get() = File(dir, CLASSES_JAR)

  /** What `bundle.json` records. */
  @Serializable
  data class Manifest(
    val format: Int = FORMAT,
    /** The app's package. */
    val packageName: String,
    /** The APK (or split set) the bundle was made from, by name, and its SHA-256. */
    val source: String,
    val sourceSha256: String,
    /**
     * The converter's stamp, without the platform (`ApkConversionCache.portableConverterStamp`).
     */
    val converter: String,
    /** The platform the classes were converted against (`android-36`), for the record. */
    val platform: String,
    /** The stamp of the shared libraries the relocation decision was made against. */
    val relocation: String,
    /** The packages that run from the app's own copy ([LibraryRelocations]). */
    val relocated: List<String> = emptyList(),
    /** What the form-factor detection found in the APK, dex included ([ApkFormFactor]). */
    val formFactor: String,
    /** The converter's summary line. */
    val conversion: String = "{}",
  )

  /**
   * Why this bundle cannot run on a simulator whose converter and shared libraries have the stamps
   * given; null when it can. The platform it was converted against is recorded, not checked: a
   * conversion runs on Robolectric's `android-all`, whatever `android.jar` made it.
   */
  fun mismatch(converter: String, relocation: String): String? {
    val reasons = buildList {
      if (manifest.converter != converter) add("it was converted by another simulator's converter")
      if (manifest.relocation != relocation) {
        add("it was made against another simulator's shared libraries")
      }
    }
    if (reasons.isEmpty()) return null
    return "${dir.name} cannot run here: ${reasons.joinToString("; ")}. A bundle runs only on the " +
      "simulator that made it; rebuild it with this one: android-simulator bundle " +
      "${manifest.source} -o ${dir.name}"
  }

  companion object {
    const val FORMAT = 1
    const val EXTENSION = ".simapp"
    const val BUNDLE_JSON = "bundle.json"
    const val APP_APK = "app.apk"
    const val CLASSES_JAR = "classes.jar"

    private val json = Json {
      prettyPrint = true
      ignoreUnknownKeys = true
      encodeDefaults = true
    }

    /** Whether [file] is a bundle: a directory with a `bundle.json`. */
    fun isBundle(file: File): Boolean = file.isDirectory && File(file, BUNDLE_JSON).isFile

    /**
     * The bundle at [dir].
     *
     * @throws IllegalArgumentException when it is not one, or one of another format.
     */
    fun read(dir: File): SimulatorBundle {
      val file = File(dir, BUNDLE_JSON)
      require(file.isFile) { "$dir is not a bundle: it has no $BUNDLE_JSON" }
      val manifest = json.decodeFromString(Manifest.serializer(), file.readText())
      require(manifest.format == FORMAT) {
        "$dir is a bundle of format ${manifest.format}; this simulator reads format $FORMAT. " +
          "Rebuild it: android-simulator bundle ${manifest.source} -o ${dir.name}"
      }
      val bundle = SimulatorBundle(dir.absoluteFile, manifest)
      require(bundle.apk.isFile && bundle.classesJar.isFile) {
        "$dir is an incomplete bundle: it needs $APP_APK and $CLASSES_JAR"
      }
      return bundle
    }

    /** The bundle whose [apk] [apk] is, or null when it is an APK of its own. */
    fun ownerOf(apk: File): SimulatorBundle? {
      val dir = apk.absoluteFile.parentFile ?: return null
      if (apk.name != APP_APK || !isBundle(dir)) return null
      return runCatching { read(dir) }.getOrNull()
    }

    /**
     * Writes a bundle at [out] from [apk] (merged already, when it was a split set), its runnable
     * [classesJar], and [manifest]. Made in a new directory beside [out] and moved into place,
     * replacing a bundle already there, so a failed run never leaves half a bundle and two runs
     * never share their work in progress.
     */
    fun write(out: File, apk: File, classesJar: File, manifest: Manifest): SimulatorBundle {
      val target = out.absoluteFile
      require(!target.exists() || isBundle(target)) {
        "$target exists and is not a bundle; not replacing it"
      }
      target.parentFile.mkdirs()
      // A directory of this write's own beside the target, so nothing else's is touched.
      val partial =
        Files.createTempDirectory(target.parentFile.toPath(), "${target.name}.partial-").toFile()
      try {
        SplitApks.withoutCode(apk, File(partial, APP_APK))
        Files.copy(
          classesJar.toPath(),
          File(partial, CLASSES_JAR).toPath(),
          StandardCopyOption.REPLACE_EXISTING,
        )
        File(partial, BUNDLE_JSON).writeText(json.encodeToString(Manifest.serializer(), manifest))
        target.deleteRecursively()
        Files.move(partial.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
      } catch (e: Exception) {
        partial.deleteRecursively()
        throw e
      }
      return read(target)
    }
  }
}
