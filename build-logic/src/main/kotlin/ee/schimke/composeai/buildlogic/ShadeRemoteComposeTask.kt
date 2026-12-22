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
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * Unpacks and relocates Remote Compose player artifacts (`.jar` and `.aar`'s `classes.jar`) out of
 * `androidx/compose/remote/` into a simulator-private package so the simulator's bundled player
 * never collides with an app's own Remote Compose classes. The player also gets the one change to
 * its text that the simulator's widgets need to look as they do on a watch: [layOutEllipsizedText].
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
    var patched = false

    fun processJarBytes(jarBytes: ByteArray) {
      ZipInputStream(ByteArrayInputStream(jarBytes)).use { zin ->
        while (true) {
          val entry = zin.nextEntry ?: break
          val name = entry.name
          if (entry.isDirectory || shouldSkip(name)) continue
          val raw = zin.readBytes()
          if (name.endsWith(".class")) {
            val writer = ClassWriter(0)
            val node = ClassNode()
            ClassReader(raw).accept(node, 0)
            if (name == "${from}core/operations/layout/managers/TextLayout.class") {
              layOutEllipsizedText(node)
              patched = true
            }
            node.accept(ClassRemapper(writer, remapper))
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

    check(patched) { "No TextLayout among the Remote Compose artifacts: it is patched here" }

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

  /**
   * Has `LAYOUT_TEXT` lay a single line with an ellipsis out as a paragraph, as the renderer on Wear
   * OS 7.0 does (1.6.1). AndroidX's sources leave that as "TODO: enable forceComplex = true" beside
   * the flag they do set, and only text with a line break gets both. Fails when the code no longer
   * has that shape.
   */
  private fun layOutEllipsizedText(node: ClassNode) {
    var changed = 0
    for (method in node.methods) {
      // `flags |= TEXT_COMPLEX`: first for an ellipsis, then, with `forceComplex = true`, for a
      // line break.
      val flagged =
        method.instructions.filter {
          it.opcode == Opcodes.ISTORE &&
            it.previous?.opcode == Opcodes.IOR &&
            (it.previous.previous as? IntInsnNode)?.operand == TEXT_COMPLEX
        }
      if (flagged.isEmpty()) continue
      check(flagged.size == 2) { "TextLayout.${method.name} sets TEXT_COMPLEX ${flagged.size} times" }
      val (ellipsis, lineBreak) = flagged
      val (one, store) = generateSequence(lineBreak.next) { it.next }.filter { it.opcode >= 0 }.take(2).toList()
      check(one.opcode == Opcodes.ICONST_1 && store.opcode == Opcodes.ISTORE) {
        "TextLayout.${method.name} does not set forceComplex for a line break"
      }
      val force = InsnList()
      force.add(InsnNode(Opcodes.ICONST_1))
      force.add(VarInsnNode(Opcodes.ISTORE, (store as VarInsnNode).`var`))
      method.instructions.insert(ellipsis, force)
      changed++
    }
    check(changed > 0) { "TextLayout no longer sets TEXT_COMPLEX" }
  }

  private companion object {
    /** `PaintContext.TEXT_COMPLEX`. */
    const val TEXT_COMPLEX = 8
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
