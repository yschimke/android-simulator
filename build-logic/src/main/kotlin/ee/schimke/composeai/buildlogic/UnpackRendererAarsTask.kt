package ee.schimke.composeai.buildlogic

import java.io.File
import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Unpacks a tile renderer's AARs for a class path that no Android build makes: each one's classes as `tile-renderer-NAME.jar`, and
 * the source of an `R` for each, whose ids are its own and whose other resources are absent (0) but for [overrides]
 * (`PACKAGE:TYPE.NAME` to a Java expression).
 */
@CacheableTask
abstract class UnpackRendererAarsTask : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val aars: ConfigurableFileCollection
  @get:OutputDirectory abstract val jars: DirectoryProperty
  @get:OutputDirectory abstract val sources: DirectoryProperty
  @get:Input abstract val overrides: MapProperty<String, String>

  @TaskAction
  fun unpack() {
    val jarDir =
      jars.get().asFile.apply {
        deleteRecursively()
        mkdirs()
      }
    val sourceDir =
      sources.get().asFile.apply {
        deleteRecursively()
        mkdirs()
      }
    var nextId = 0x7e7e0001
    for (aar in aars.files.sortedBy { it.name }) {
      ZipFile(aar).use { zip ->
        val name = aar.name.removeSuffix(".aar")
        zip.getEntry("classes.jar")?.let { entry ->
          zip.getInputStream(entry).use { input ->
            File(jarDir, "tile-renderer-$name.jar").outputStream().use { input.copyTo(it) }
          }
        }
        val manifest = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).reader().readText()
        val pkg = Regex("""package="([^"]+)"""").find(manifest)!!.groupValues[1]
        val rTxt = zip.getEntry("R.txt")?.let { e -> zip.getInputStream(e).reader().readText() }
        if (rTxt.isNullOrBlank()) return@use
        val byType = sortedMapOf<String, MutableList<String>>()
        for (line in rTxt.lines().filter { it.isNotBlank() }) {
          val (kind, type, field, value) = line.split(" ", limit = 4)
          val initializer =
            when {
              overrides.get().containsKey("$pkg:$type.$field") ->
                overrides.get().getValue("$pkg:$type.$field")
              kind == "int[]" ->
                "{ " +
                  value.trim().removePrefix("{").removeSuffix("}").trim().let { v ->
                    v.split(",").map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")
                  } +
                  " }"
              type == "styleable" -> value
              type == "id" -> "0x" + Integer.toHexString(nextId++)
              else -> "0"
            }
          byType.getOrPut(type) { mutableListOf() } +=
            "    public static ${if (kind == "int[]") "int[]" else "int"} $field = $initializer;"
        }
        val file = File(sourceDir, pkg.replace('.', '/') + "/R.java")
        file.parentFile.mkdirs()
        file.writeText(
          buildString {
            appendLine("// Generated from $name's R.txt.")
            appendLine("package $pkg;")
            appendLine("public final class R {")
            for ((type, fields) in byType) {
              appendLine("  public static final class $type {")
              fields.forEach { appendLine(it) }
              appendLine("  }")
            }
            appendLine("}")
          },
        )
      }
    }
  }
}
