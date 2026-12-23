package ee.schimke.composeai.cli.simulator

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * Whether an APK's own Guava can be replaced by the simulator's, asked of its DEX files before
 * anything is converted.
 *
 * The sandbox takes Guava from the simulator's runtime ([LibraryRelocations]), and only a converted
 * jar can be relocated out of its way: the translator that converts classes as they load renames
 * nothing. So an app whose Guava R8 has rewritten has to be converted ahead. What R8 changes is
 * visible in the declarations: members added or given another signature, classes and members made
 * public, a class merged into another's supertypes. The app's other code can only use what is
 * accessible to it, so only those declarations are compared; one the runtime's copy lacks is a
 * rewritten Guava.
 *
 * It errs toward converting ahead, which only costs the time: [LibraryRelocations] then looks at
 * what the app really refers to.
 */
internal object BundledGuava {
  private const val PREFIX = "com/google/common/"
  private const val VISIBLE = Opcodes.ACC_PUBLIC or Opcodes.ACC_PROTECTED

  /** A class as declared: its members are `name` + descriptor to access flags. */
  internal class Declared(
    val name: String,
    val access: Int,
    val supers: List<String>,
    val fields: Map<String, Int>,
    val methods: Map<String, Int>,
  )

  /**
   * The first declaration of [apk]'s Guava that the copy in [runtime] does not have, for a message;
   * null when it has none, or when every one is there.
   */
  fun rewritten(apk: File, runtime: List<File>): String? {
    val ours = guavaOf(apk)
    if (ours.isEmpty()) return null
    Runtime(runtime).use { theirs ->
      return ours.firstNotNullOfOrNull { theirs.lacks(it) }
    }
  }

  private fun guavaOf(apk: File): List<Declared> =
    ZipFile(apk).use { zip ->
      zip
        .entries()
        .asSequence()
        .filter { it.name.matches(Regex("""classes\d*\.dex""")) }
        .flatMap { entry -> dexClasses(zip.getInputStream(entry).use { it.readBytes() }, PREFIX) }
        .toList()
    }

  /** The simulator's runtime class path, whose classes are read as they are asked for. */
  private class Runtime(jars: List<File>) : AutoCloseable {
    private val zips = jars.filter { it.isFile && it.extension == "jar" }.map { ZipFile(it) }
    private val guava = zips.filter { it.getEntry(PREFIX) != null || it.hasGuava() }
    private val classes = HashMap<String, Declared?>()

    private fun ZipFile.hasGuava() = entries().asSequence().any { it.name.startsWith(PREFIX) }

    private fun find(name: String): Declared? =
      classes.getOrPut(name) {
        val path = "$name.class"
        val bytes =
          if (name.startsWith("java/")) {
            Any::class.java.getResourceAsStream("/$path")?.use { it.readBytes() }
          } else {
            guava.firstNotNullOfOrNull { zip ->
              zip.getEntry(path)?.let { e -> zip.getInputStream(e).use { it.readBytes() } }
            }
          }
        bytes?.let(::jvmClass)
      }

    private fun lineage(name: String): Set<String> {
      val seen = linkedSetOf<String>()
      val next = ArrayDeque(listOf(name))
      while (next.isNotEmpty()) {
        val type = next.removeFirst()
        if (seen.add(type)) find(type)?.supers?.let(next::addAll)
      }
      return seen
    }

    fun lacks(ours: Declared): String? {
      // One only the APK has comes from the APK.
      val theirs = find(ours.name) ?: return null
      if (ours.access and VISIBLE == 0) return null
      val name = ours.name.replace('/', '.')
      if (theirs.access and VISIBLE == 0) return "$name is public"
      if ((ours.access xor theirs.access) and Opcodes.ACC_INTERFACE != 0) {
        return "$name is an interface in only one of the two"
      }
      if (theirs.access and Opcodes.ACC_FINAL != 0 && ours.access and Opcodes.ACC_FINAL == 0) {
        return "$name is not final"
      }
      val lineage = lineage(ours.name)
      ours.supers
        .firstOrNull { it !in lineage }
        ?.let {
          return "$name is a ${it.replace('/', '.')}"
        }
      val types = lineage.mapNotNull(::find)
      return missing(ours.fields, types) { it.fields }?.let { "$name has the field $it" }
        ?: missing(ours.methods, types) { it.methods }?.let { "$name has the method $it" }
    }

    private fun missing(
      ours: Map<String, Int>,
      types: List<Declared>,
      members: (Declared) -> Map<String, Int>,
    ): String? =
      ours.entries
        .firstOrNull { (member, access) ->
          access and VISIBLE != 0 &&
            // Another class's constructor or initializer is not this one's.
            (if (member.startsWith("<")) types.take(1) else types).none { type ->
              val found = members(type)[member]
              found != null &&
                found and VISIBLE != 0 &&
                // R8 makes members public, and then calls them from outside the package.
                (access and Opcodes.ACC_PUBLIC == 0 || found and Opcodes.ACC_PUBLIC != 0) &&
                (found xor access) and Opcodes.ACC_STATIC == 0
            }
        }
        ?.key

    override fun close() = zips.forEach { it.close() }
  }

  private fun jvmClass(bytes: ByteArray): Declared {
    var access = 0
    var name = ""
    val supers = mutableListOf<String>()
    val fields = HashMap<String, Int>()
    val methods = HashMap<String, Int>()
    ClassReader(bytes)
      .accept(
        object : ClassVisitor(Opcodes.ASM9) {
          override fun visit(
            version: Int,
            flags: Int,
            type: String,
            signature: String?,
            superName: String?,
            interfaces: Array<out String>?,
          ) {
            access = flags
            name = type
            superName?.let(supers::add)
            interfaces?.let(supers::addAll)
          }

          override fun visitField(
            flags: Int,
            field: String,
            descriptor: String,
            signature: String?,
            value: Any?,
          ): FieldVisitor? {
            fields["$field:$descriptor"] = flags
            return null
          }

          override fun visitMethod(
            flags: Int,
            method: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
          ): MethodVisitor? {
            methods[method + descriptor] = flags
            return null
          }
        },
        ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
      )
    return Declared(name, access, supers, fields, methods)
  }

  /** The classes under [prefix] that [bytes], a DEX file, defines. */
  internal fun dexClasses(bytes: ByteArray, prefix: String): List<Declared> {
    val out = mutableListOf<Declared>()
    // From version 041 one file can hold several DEX files, whose offsets are all from its start.
    var header = 0
    while (header + HEADER_SIZE <= bytes.size && bytes[header] == 'd'.code.toByte()) {
      val dex = Dex(bytes, header)
      dex.classes(prefix, out)
      val version = String(bytes, header + 4, 3, Charsets.US_ASCII).toIntOrNull() ?: 0
      if (version < 41 || dex.size <= 0) break
      header += dex.size
    }
    return out
  }

  private const val HEADER_SIZE = 0x70
  private const val NO_INDEX = -1

  /** As much of the DEX format as declarations need. */
  private class Dex(bytes: ByteArray, private val header: Int) {
    private val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val size = buffer.getInt(header + 0x20)
    private val strings = buffer.getInt(header + 0x3c)
    private val types = buffer.getInt(header + 0x44)
    private val protos = buffer.getInt(header + 0x4c)
    private val fields = buffer.getInt(header + 0x54)
    private val methods = buffer.getInt(header + 0x5c)

    private fun short(at: Int) = buffer.getShort(at).toInt() and 0xffff

    private fun string(index: Int): String {
      buffer.position(buffer.getInt(strings + index * 4))
      uleb()
      val start = buffer.position()
      while (buffer.get() != 0.toByte()) Unit
      // Modified UTF-8, but the names compared are ASCII.
      return String(buffer.array(), start, buffer.position() - start - 1, Charsets.UTF_8)
    }

    private fun type(index: Int) = string(buffer.getInt(types + index * 4))

    private fun className(index: Int) = type(index).removeSurrounding("L", ";")

    private fun typeList(at: Int): List<Int> =
      if (at == 0) emptyList() else List(buffer.getInt(at)) { short(at + 4 + it * 2) }

    private fun descriptor(proto: Int): String {
      val at = protos + proto * 12
      return typeList(buffer.getInt(at + 8)).joinToString("", "(", ")", transform = ::type) +
        type(buffer.getInt(at + 4))
    }

    private fun uleb(): Int {
      var value = 0
      var shift = 0
      while (true) {
        val b = buffer.get().toInt()
        value = value or ((b and 0x7f) shl shift)
        if (b and 0x80 == 0) return value
        shift += 7
      }
    }

    fun classes(prefix: String, out: MutableList<Declared>) {
      val count = buffer.getInt(header + 0x60)
      val defs = buffer.getInt(header + 0x64)
      for (i in 0 until count) {
        val def = defs + i * 32
        val name = className(buffer.getInt(def))
        if (!name.startsWith(prefix)) continue
        val superType = buffer.getInt(def + 8)
        val supers =
          listOfNotNull(superType.takeIf { it != NO_INDEX }) + typeList(buffer.getInt(def + 12))
        val (declaredFields, declaredMethods) = members(buffer.getInt(def + 24))
        out +=
          Declared(
            name,
            buffer.getInt(def + 4),
            supers.map(::className),
            declaredFields.associate { (field, access) ->
              val at = fields + field * 8
              "${string(buffer.getInt(at + 4))}:${type(short(at + 2))}" to access
            },
            declaredMethods.associate { (method, access) ->
              val at = methods + method * 8
              string(buffer.getInt(at + 4)) + descriptor(short(at + 2)) to access
            },
          )
      }
    }

    /** Field and method indices with their access flags, from a class's data at [at]. */
    private fun members(at: Int): Pair<List<Pair<Int, Int>>, List<Pair<Int, Int>>> {
      if (at == 0) return emptyList<Pair<Int, Int>>() to emptyList()
      buffer.position(at)
      val counts = List(4) { uleb() }
      fun list(count: Int, code: Boolean): List<Pair<Int, Int>> {
        var index = 0
        return List(count) {
          index += uleb()
          val access = uleb()
          if (code) uleb()
          index to access
        }
      }
      val fields = list(counts[0], false) + list(counts[1], false)
      return fields to list(counts[2], true) + list(counts[3], true)
    }
  }
}
