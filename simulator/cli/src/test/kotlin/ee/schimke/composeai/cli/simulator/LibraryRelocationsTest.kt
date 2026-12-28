package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val LibraryRelocationsTest by testSuite {
  testFixture { LibraryRelocationsFixture() } asContextForEach
    {
      test("a decision is reused for the same runtime") {
        var runs = 0
        val relocate: (File, List<File>) -> String = { out, _ ->
          runs++
          out.writeText("relocated")
          """{"relocated":["com/google/common/base"],"relocatedClasses":3}"""
        }

        val first = LibraryRelocations.ensure(classesJar, "aaaa", run = relocate)
        val second = LibraryRelocations.ensure(classesJar, "aaaa", run = relocate)

        assertEquals(1, runs)
        assertEquals(listOf("com/google/common/base"), first.packages)
        assertEquals(File(dir, "classes-relocated-aaaa.jar"), second.jar)
        assertEquals("relocated", second.jar!!.readText())
      }

      test("nothing relocated runs from the converted jar and is remembered") {
        var runs = 0
        val outcome =
          LibraryRelocations.ensure(classesJar, "bbbb") { _, _ ->
            runs++
            """{"relocated":[],"relocatedClasses":0}"""
          }
        LibraryRelocations.ensure(classesJar, "bbbb") { _, _ ->
          runs++
          "{}"
        }

        assertNull(outcome.jar)
        assertTrue(outcome.packages.isEmpty())
        assertEquals(1, runs)
        assertFalse(File(dir, "classes-relocated-bbbb.jar").exists())
      }

      test("another runtimes decision stays while in use and goes once stale") {
        val start = 1_000_000_000_000L
        LibraryRelocations.ensure(classesJar, "old0", now = start) { out, _ ->
          out.writeText("x")
          """{"relocated":["lib"]}"""
        }
        // Another simulator version, launching at the same time: the old variant may be in use.
        LibraryRelocations.ensure(classesJar, "new0", now = start) { _, _ ->
          """{"relocated":[]}"""
        }
        assertTrue(File(dir, "relocation-old0.json").exists())
        assertTrue(File(dir, "classes-relocated-old0.jar").exists())

        // A day after its last use, it goes; the current one and the converted jar stay.
        File(dir, "relocation-old0.json").setLastModified(start)
        File(dir, "classes-relocated-old0.jar").setLastModified(start)
        val later = start + LibraryRelocations.STALE_MS + 1
        LibraryRelocations.ensure(classesJar, "new0", now = later) { _, _ ->
          error("decided already")
        }

        assertFalse(File(dir, "relocation-old0.json").exists())
        assertFalse(File(dir, "classes-relocated-old0.jar").exists())
        assertTrue(File(dir, "relocation-new0.json").exists())
        assertTrue(classesJar.exists())
      }

      test("the previous builds relocation is handed over and then removed") {
        // The previous build's entry, relocated with its renames' digest beside the jar.
        val before = Files.createTempDirectory("previous-build").toFile()
        val previousClasses = File(before, "classes.jar").apply { writeText("old classes") }
        File(before, "classes-relocated-cccc.jar").writeText("old relocated")
        File(before, "classes-relocated-cccc.jar.renames").writeText("digest")

        LibraryRelocations.keepPrevious(previousClasses, dir)
        var handed: List<File> = emptyList()
        val outcome =
          LibraryRelocations.ensure(classesJar, "cccc") { out, previous ->
            handed = previous
            assertEquals(listOf("old classes", "old relocated"), previous.map { it.readText() })
            out.writeText("relocated")
            File(out.path + LibraryRelocations.RENAMES_SUFFIX).writeText("digest")
            """{"relocated":["com/google/common/base"]}"""
          }

        assertEquals(
          listOf("previous-classes.jar", "previous-classes-relocated-cccc.jar"),
          handed.map { it.name },
        )
        assertEquals("relocated", outcome.jar!!.readText())
        assertEquals("digest", File(dir, "classes-relocated-cccc.jar.renames").readText())
        assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith("previous-") })
      }

      test("without the renames digest nothing is handed over") {
        val before = Files.createTempDirectory("previous-build").toFile()
        val previousClasses = File(before, "classes.jar").apply { writeText("old classes") }
        File(before, "classes-relocated-dddd.jar").writeText("old relocated")

        LibraryRelocations.keepPrevious(previousClasses, dir)
        LibraryRelocations.ensure(classesJar, "dddd") { _, previous ->
          assertTrue(previous.isEmpty())
          """{"relocated":[]}"""
        }
        assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith("previous-") })
      }

      test("the stamp follows the runtime jars and context") {
        val a = File(dir, "guava.jar").apply { writeText("12345") }
        val b = File(dir, "kotlin-stdlib.jar").apply { writeText("1") }
        val base = LibraryRelocations.stamp(listOf(a, b), null)

        assertEquals(base, LibraryRelocations.stamp(listOf(a, b), null))
        b.writeText("12")
        assertNotEquals(base, LibraryRelocations.stamp(listOf(a, b), null))
        assertNotEquals(
          base,
          LibraryRelocations.stamp(listOf(a, b), File(dir, "app-relocated.jar")),
        )
      }

      test("the command passes the runtime boundary and context") {
        val command =
          LibraryRelocations.command(
            java = File("/jdk/bin/java"),
            classpath = listOf(File("core.jar"), File("asm.jar")),
            classesJar = File("classes.jar"),
            out = File("out.jar"),
            androidJar = File("android.jar"),
            runtime = listOf(File("guava.jar")),
            boundary = listOf(File("simulator-core.jar")),
            context = File("app-relocated.jar"),
            previous = listOf(File("previous-classes.jar"), File("previous-relocated.jar")),
          )

        assertTrue(
          "-D${LibraryRelocations.PREVIOUS_PROPERTY}=previous-classes.jar" +
            File.pathSeparator +
            "previous-relocated.jar" in command,
        )
        assertTrue("-D${LibraryRelocations.RUNTIME_PROPERTY}=guava.jar" in command)
        assertTrue("-D${LibraryRelocations.BOUNDARY_PROPERTY}=simulator-core.jar" in command)
        assertTrue("-D${LibraryRelocations.CONTEXT_PROPERTY}=app-relocated.jar" in command)
        assertEquals(
          listOf(LibraryRelocations.MAIN, "classes.jar", "out.jar", "android.jar"),
          command.takeLast(4),
        )
      }

      test("an unreadable summary relocates nothing") {
        assertTrue(LibraryRelocations.parse("not json").isEmpty())
        assertTrue(LibraryRelocations.parse("""{"relocated":"x"}""").isEmpty())
      }
    }
}

private class LibraryRelocationsFixture {
  val dir: File = Files.createTempDirectory("relocations").toFile()

  val classesJar = File(dir, "classes.jar").apply { writeText("jar") }
}
