package ee.schimke.composeai.buildlogic

import java.io.ByteArrayInputStream
import java.io.File
import java.util.TreeMap
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper

/**
 * Unpacks and relocates Remote Compose player artifacts (`.jar` and `.aar`'s `classes.jar`) out of
 * `androidx/compose/remote/` into a simulator-private package so the simulator's bundled player
 * never collides with an app's own Remote Compose classes.
 */
@CacheableTask
abstract class ShadeRemoteComposeTask : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val artifacts: ConfigurableFileCollection

  @get:Input abstract val fromPrefix: Property<String>

  @get:Input abstract val toPrefix: Property<String>

  @get:OutputFile abstract val outputJar: RegularFileProperty

  @TaskAction
  fun shade() {
    val from = fromPrefix.get()
    val to = toPrefix.get()
    require(from.endsWith("/") && to.endsWith("/")) {
      "fromPrefix ($from) and toPrefix ($to) must end with '/'"
    }
    val remapper =
      object : Remapper() {
        override fun map(internalName: String): String =
          if (internalName.startsWith(from)) to + internalName.removePrefix(from) else internalName
      }
    val entries = TreeMap<String, ByteArray>()

    fun processJarBytes(jarBytes: ByteArray) {
      ZipInputStream(ByteArrayInputStream(jarBytes)).use { zin ->
        while (true) {
          val entry = zin.nextEntry ?: break
          val name = entry.name
          if (entry.isDirectory || shouldSkip(name)) continue
          val raw = zin.readBytes()
          if (name.endsWith(".class")) {
            val writer = ClassWriter(0)
            ClassReader(raw).accept(ClassRemapper(writer, remapper), 0)
            val newName =
              if (name.startsWith(from)) to + name.removePrefix(from) else name
            entries[newName] = writer.toByteArray()
          } else {
            entries.putIfAbsent(name, raw)
          }
        }
      }
    }

    for (artifact in artifacts.files.sortedBy { it.name }) {
      if (artifact.name.endsWith(".aar")) {
        ZipFile(artifact).use { zip ->
          val classesEntry = zip.getEntry("classes.jar") ?: return@use
          processJarBytes(zip.getInputStream(classesEntry).use { it.readBytes() })
        }
      } else {
        processJarBytes(artifact.readBytes())
      }
    }

    val outFile: File = outputJar.get().asFile
    outFile.parentFile.mkdirs()
    JarOutputStream(outFile.outputStream().buffered()).use { jos ->
      for ((name, bytes) in entries) {
        val jarEntry = JarEntry(name).apply { time = 0L }
        jos.putNextEntry(jarEntry)
        jos.write(bytes)
        jos.closeEntry()
      }
    }
  }

  private fun shouldSkip(name: String): Boolean {
    if (name == "META-INF/MANIFEST.MF") return true
    if (name.startsWith("META-INF/") &&
        (name.endsWith(".SF") ||
          name.endsWith(".DSA") ||
          name.endsWith(".RSA") ||
          name.endsWith(".kotlin_module"))
    ) {
      return true
    }
    return false
  }
}
