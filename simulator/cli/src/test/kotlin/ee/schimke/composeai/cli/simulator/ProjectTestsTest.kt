package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val ProjectTestsTest by testSuite {
  testFixture { ProjectTestsFixture() } asContextForEach
    {
      test("the first run builds a base, and later runs overlay what was compiled since") {
        fixture { root ->
          val project = project(root)
          val state = File(root, "state")
          val builds = mutableListOf<List<String>>()

          val first = assertNotNull(tests(project, state, builds).prepare())
          assertEquals(listOf(":app:assembleDebug", ":app:assembleDebugAndroidTest"), builds.last())
          assertNotNull(first.built)
          assertNull(first.appOverlay)
          assertNull(first.testOverlay)
          assertEquals(File(project, appApk), first.appApk)
          assertEquals(File(project, testApk), first.testApk)

          // A later run, a process of its own: nothing compiled differs from the base.
          val unchanged = assertNotNull(tests(project, state, builds).prepare())
          assertEquals(
            listOf(
              ":app:compileDebugJavaWithJavac",
              ":app:processDebugResources",
              ":app:compileDebugAndroidTestJavaWithJavac",
              ":app:processDebugAndroidTestResources",
            ),
            builds.last(),
          )
          assertNull(unchanged.built)
          assertNull(unchanged.appOverlay)
          assertNull(unchanged.testOverlay)

          // An edit to each: the app's class over its converted jar, the test's over the test
          // APK's.
          project.writeClass(appClasses, "com/example/A", "a2")
          project.writeClass(testClasses, "com/example/ATest", "t2")
          val edited = assertNotNull(tests(project, state, builds).prepare())
          assertEquals(listOf("com/example/A.class"), edited.appChanged)
          assertEquals(listOf("com/example/ATest.class"), edited.testChanged)
          val appOverlay = assertNotNull(edited.appOverlay)
          assertEquals("a2", File(appOverlay, "com/example/A.class").readBytes().marker())
          assertTrue(appOverlay.startsWith(state), "kept beside the base, for later runs")
          assertEquals(File(project, appApk), edited.appApk, "the base APK is not rebuilt")

          // The same edit again: the same overlay, so the same command (a pool's standby fits).
          val again = assertNotNull(tests(project, state, builds).prepare())
          assertEquals(appOverlay, again.appOverlay)
          assertEquals(edited.testOverlay, again.testOverlay)
        }
      }

      test("the test jar is the compiled test classes over the converted ones") {
        fixture { root ->
          val project = project(root)
          val state = File(root, "state")
          val builds = mutableListOf<List<String>>()
          tests(project, state, builds).prepare()
          project.writeClass(testClasses, "com/example/ATest", "t2")
          val run = tests(project, state, builds)
          val prepared = assertNotNull(run.prepare())
          val converted =
            zip(
              File(root, "converted.jar"),
              mapOf(
                "com/example/ATest.class" to "converted".toByteArray(),
                "androidx/test/Runner.class" to "runner".toByteArray(),
              ),
            )

          val merged = run.mergeTestJar(assertNotNull(prepared.testOverlay), converted)

          ZipFile(merged).use { jar ->
            assertEquals(
              "t2",
              jar.getInputStream(jar.getEntry("com/example/ATest.class")).readBytes().marker(),
            )
            assertEquals(
              "runner",
              jar
                .getInputStream(jar.getEntry("androidx/test/Runner.class"))
                .readBytes()
                .decodeToString(),
            )
          }
          assertEquals(merged, run.mergeTestJar(prepared.testOverlay!!, converted), "reused")
        }
      }

      test("an apk another build rewrote is no base, so it is built again") {
        fixture { root ->
          val project = project(root)
          val state = File(root, "state")
          val builds = mutableListOf<List<String>>()
          tests(project, state, builds).prepare()

          zip(
            File(project, appApk),
            mapOf("classes.dex" to "another build of the app".toByteArray()),
          )
          val rebuilt = assertNotNull(tests(project, state, builds).prepare())

          assertEquals(listOf(":app:assembleDebug", ":app:assembleDebugAndroidTest"), builds.last())
          assertNotNull(rebuilt.built)
        }
      }

      test("a changed build script or version catalog rebuilds the base") {
        fixture { root ->
          val project = project(root)
          File(project, "gradle").mkdirs()
          val catalog =
            File(project, "gradle/libs.versions.toml").apply { writeText("lib = \"1.0\"") }
          val state = File(root, "state")
          val builds = mutableListOf<List<String>>()
          tests(project, state, builds).prepare()
          assertNull(tests(project, state, builds).prepare()?.built, "nothing changed")

          // A dependency upgraded: no class, resource or asset of the project's differs.
          catalog.writeText("lib = \"1.1\"")
          val upgraded = assertNotNull(tests(project, state, builds).prepare())
          assertEquals(listOf(":app:assembleDebug", ":app:assembleDebugAndroidTest"), builds.last())
          assertNotNull(upgraded.built)

          File(project, "app/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText("dependencies { }")
          }
          assertNotNull(tests(project, state, builds).prepare()?.built, "a module's script too")
          // Scripts under build/ are outputs, not declarations.
          File(project, "app/build/generated.gradle.kts").writeText("x")
          assertNull(tests(project, state, builds).prepare()?.built)
        }
      }

      test("a failed compile is no run") {
        fixture { root ->
          val project = project(root)
          val state = File(root, "state")
          tests(project, state, mutableListOf()).prepare()
          val failing =
            ProjectTests(project, ":app", "debug", emptyList(), state, log = {}) { tasks ->
              LiveReload.Build(ok = false, ms = 1, tasks = tasks, errors = listOf("e: broken"))
            }
          assertNull(failing.prepare())
        }
      }
    }
}

private class ProjectTestsFixture {
  val appClasses = "app/build/tmp/kotlin-classes/debug"

  val testClasses = "app/build/tmp/kotlin-classes/debugAndroidTest"

  val appApk = "app/build/outputs/apk/debug/app-debug.apk"

  val testApk = "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"

  fun fixture(body: (File) -> Unit) {
    val root = Files.createTempDirectory("project-tests-test").toFile()
    try {
      body(root)
    } finally {
      root.deleteRecursively()
    }
  }

  /** A class file for [internalName] under [dir], whose content differs by [marker]. */
  fun File.writeClass(dir: String, internalName: String, marker: String): File {
    val writer = org.objectweb.asm.ClassWriter(0)
    writer.visit(
      org.objectweb.asm.Opcodes.V17,
      org.objectweb.asm.Opcodes.ACC_PUBLIC,
      internalName,
      null,
      "java/lang/Object",
      null,
    )
    writer.visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, marker, "I", null, null).visitEnd()
    writer.visitEnd()
    return File(this, "$dir/$internalName.class").apply {
      parentFile.mkdirs()
      writeBytes(writer.toByteArray())
    }
  }

  fun ByteArray.marker(): String {
    var field = ""
    org.objectweb.asm
      .ClassReader(this)
      .accept(
        object : org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
          override fun visitField(
            access: Int,
            name: String,
            descriptor: String?,
            signature: String?,
            value: Any?,
          ): org.objectweb.asm.FieldVisitor? {
            field = name
            return null
          }
        },
        0,
      )
    return field
  }

  fun zip(file: File, entries: Map<String, ByteArray>): File {
    file.parentFile.mkdirs()
    ZipOutputStream(file.outputStream()).use { zip ->
      for ((name, bytes) in entries) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
      }
    }
    return file
  }

  fun project(root: File): File =
    File(root, "project").apply {
      mkdirs()
      File(this, "settings.gradle.kts").writeText("")
      writeClass(appClasses, "com/example/A", "a1")
      writeClass(testClasses, "com/example/ATest", "t1")
      zip(File(this, appApk), mapOf("classes.dex" to "app".toByteArray()))
      zip(File(this, testApk), mapOf("classes.dex" to "tests".toByteArray()))
    }

  fun tests(project: File, state: File, builds: MutableList<List<String>>) =
    ProjectTests(project, ":app", "debug", emptyList(), state, log = {}) { tasks ->
      builds += tasks
      LiveReload.Build(ok = true, ms = 1, tasks = tasks, errors = emptyList())
    }
}
