package ee.schimke.composeai.cli.simulator

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.ACC_FINAL
import org.objectweb.asm.Opcodes.ACC_PRIVATE
import org.objectweb.asm.Opcodes.ACC_PROTECTED
import org.objectweb.asm.Opcodes.ACC_PUBLIC
import org.objectweb.asm.Opcodes.ACC_STATIC
import org.objectweb.asm.Opcodes.ACC_SUPER
import org.objectweb.asm.Opcodes.V1_8

/**
 * The app's Guava is `guava/rewritten.dex`; the simulator's is written here, a variation a test.
 */
class BundledGuavaTest {
  private val dir: File = Files.createTempDirectory("bundled-guava").toFile()
  private val dex = javaClass.getResource("/guava/rewritten.dex")!!.readBytes()
  private val apk = zip("app.apk", "classes.dex" to dex)

  private fun zip(name: String, vararg entries: Pair<String, ByteArray>): File =
    File(dir, name).also { file ->
      ZipOutputStream(file.outputStream()).use { zip ->
        for ((path, bytes) in entries) {
          zip.putNextEntry(ZipEntry(path))
          zip.write(bytes)
        }
      }
    }

  private fun runtime(
    joinerAccess: Int = ACC_PUBLIC,
    interfaces: Array<String> = arrayOf("java/lang/Comparable"),
    fields: Map<String, Int> = mapOf("count" to (ACC_PUBLIC or ACC_STATIC)),
    methods: Map<String, Int> = METHODS,
  ): List<File> {
    val joiner = ClassWriter(0)
    joiner.visit(V1_8, joinerAccess or ACC_SUPER, JOINER, null, "java/lang/Object", interfaces)
    fields.forEach { (name, access) -> joiner.visitField(access, name, "I", null, null).visitEnd() }
    methods.forEach { (method, access) ->
      val name = method.substringBefore('(')
      joiner.visitMethod(access, name, method.removePrefix(name), null, null).visitEnd()
    }
    joiner.visitEnd()
    return listOf(zip("guava.jar", "$JOINER.class" to joiner.toByteArray()))
  }

  @Test
  fun `declarations are read from the dex`() {
    val classes =
      BundledGuava.dexClasses(dex, "com/google/common/")
        .sortedBy { it.name }
        .associateBy { it.name }
    assertEquals(setOf(JOINER, "com/google/common/collect/Outside"), classes.keys)
    val joiner = classes.getValue(JOINER)
    assertEquals(listOf("java/lang/Object", "java/lang/Comparable"), joiner.supers)
    assertEquals(setOf("count:I", "separator:Ljava/lang/String;"), joiner.fields.keys)
    assertEquals(
      setOf("internal()V") + METHODS.keys + "toString()Ljava/lang/String;",
      joiner.methods.keys,
    )
    assertEquals(emptyList(), BundledGuava.dexClasses(dex, "org/example/"))
  }

  @Test
  fun `the same declarations are not a rewritten Guava`() {
    // toString is Object's there, internal() is no business of the app's, and Outside is the app's.
    assertNull(BundledGuava.rewritten(apk, runtime()))
  }

  @Test
  fun `an app without Guava has nothing to move`() {
    assertNull(BundledGuava.rewritten(zip("none.apk", "assets/a" to ByteArray(1)), runtime()))
  }

  @Test
  fun `what R8 changes is seen`() {
    fun reason(runtime: List<File>) = BundledGuava.rewritten(apk, runtime)
    val name = "com.google.common.base.Joiner"
    assertEquals("$name has the field count:I", reason(runtime(fields = emptyMap())))
    val constructor = METHODS.keys.first()
    assertEquals(
      "$name has the method $constructor",
      reason(runtime(methods = METHODS - constructor)),
    )
    assertEquals(
      "$name has the method $constructor",
      reason(runtime(methods = METHODS + (constructor to ACC_PRIVATE))),
    )
    val on = METHODS.keys.elementAt(1)
    assertEquals(
      "$name has the method $on",
      reason(runtime(methods = METHODS + (on to ACC_PUBLIC))),
    )
    assertEquals(
      "$name has the method $on",
      reason(runtime(methods = METHODS + (on to (ACC_PROTECTED or ACC_STATIC)))),
    )
    assertEquals("$name is public", reason(runtime(joinerAccess = 0)))
    assertEquals("$name is not final", reason(runtime(joinerAccess = ACC_PUBLIC or ACC_FINAL)))
    assertEquals("$name is a java.lang.Comparable", reason(runtime(interfaces = emptyArray())))
  }

  private companion object {
    const val JOINER = "com/google/common/base/Joiner"
    val METHODS =
      linkedMapOf(
        "<init>(Ljava/lang/String;B)V" to ACC_PUBLIC,
        "on(Ljava/lang/String;[J)L$JOINER;" to (ACC_PUBLIC or ACC_STATIC),
        "compareTo(L$JOINER;)I" to ACC_PUBLIC,
        "compareTo(Ljava/lang/Object;)I" to ACC_PUBLIC,
      )
  }
}
