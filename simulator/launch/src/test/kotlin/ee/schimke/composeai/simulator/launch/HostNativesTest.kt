package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.rules.TemporaryFolder

/** [HostNatives.fromDirectory]: the launcher's read of a provisioned directory. */
val HostNativesTest by testSuite {
  testFixture { HostNativesFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("an APK gets its exact build from the directory") {
        val root = provisioned()
        val bikeshare =
          apk(
            "bikeshare.apk",
            "lib/arm64-v8a/libsqliteJni.so" to "",
            "lib/x86_64/libsqliteJni.so" to "",
            "META-INF/androidx.sqlite_sqlite-bundled.version" to "2.7.1",
          )
        val resolution = HostNatives.fromDirectory(root, bikeshare, 35, "linux-x86_64")
        assertEquals(listOf(File(root, "files/$sha271/linux-x86_64")), resolution.dirs)
        assertEquals(setOf("libsqliteJni.so"), resolution.served)
      }

      test("JNA in the ELF loader takes no host build, nor does what it opens") {
        val root = provisioned()
        val index = File(root, HostNatives.PROVISIONED_INDEX)
        index.writeText(
          index
            .readText()
            .replace(
              """"upstream": {"ignored": true},""",
              """"properties": {"jna.library.path": "{dir}"},""",
            ),
        )
        val app = apk("rust.apk", "lib/x86_64/libsqliteJni.so" to "")
        fun resolve(ownJna: Boolean) =
          HostNatives.fromDirectory(root, app, 35, "linux-x86_64", ownJna = ownJna)
        assertEquals(setOf("libsqliteJni.so"), resolve(false).served)
        assertEquals(HostNatives.Resolution.NONE, resolve(true))
      }

      test("an older APK gets the nearest build the directory holds, and nothing is written") {
        val root = provisioned()
        val older =
          apk(
            "older.apk",
            "lib/arm64-v8a/libsqliteJni.so" to "",
            "META-INF/androidx.sqlite_sqlite-bundled.version" to "2.6.2",
          )
        val before = root.walkTopDown().map { it.path }.toSet()
        val logs = mutableListOf<String>()
        val resolution = HostNatives.fromDirectory(root, older, 35, "linux-x86_64") { logs += it }
        assertEquals(listOf(File(root, "files/$sha271/linux-x86_64")), resolution.dirs)
        assertTrue(logs.single().contains("may not match"), logs.toString())
        assertEquals(before, root.walkTopDown().map { it.path }.toSet())
      }

      test("a library the directory holds no build of is skipped with a note") {
        val root = provisioned()
        File(root, "files/$sha271").deleteRecursively()
        val logs = mutableListOf<String>()
        val bikeshare = apk("bikeshare.apk", "lib/arm64-v8a/libsqliteJni.so" to "")
        assertEquals(
          HostNatives.Resolution.NONE,
          HostNatives.fromDirectory(root, bikeshare, 35, "linux-x86_64") { logs += it },
        )
        assertTrue(logs.single().contains("no sqliteJni build"), logs.toString())
      }

      test("no index, no native code, or no platform is nothing") {
        val plain = apk("plain.apk", "classes.dex" to "")
        val native = apk("native.apk", "lib/x86_64/libsqliteJni.so" to "")
        assertEquals(
          HostNatives.Resolution.NONE,
          HostNatives.fromDirectory(provisioned(), plain, 35, "linux-x86_64"),
        )
        assertEquals(
          HostNatives.Resolution.NONE,
          HostNatives.fromDirectory(tmp.newFolder("empty"), native, 35, "linux-x86_64"),
        )
        assertEquals(
          HostNatives.Resolution.NONE,
          HostNatives.fromDirectory(provisioned("other"), native, 35, null),
        )
      }

      test("search path properties join every library's directory, others keep the last") {
        fun choice(name: String, properties: Map<String, String>): HostNatives.Choice {
          val entry = HostNatives.Entry("https://x/$name.tar.gz", "d".repeat(64), "lib$name.so")
          val build = HostNatives.Build("1.0", mapOf("linux-x86_64" to entry))
          return HostNatives.Choice(
            HostNatives.Library(
              name,
              artifact = "g:$name",
              properties = properties,
              builds = listOf(build),
            ),
            name,
            build,
            entry,
            null,
            HostNatives.Match.BUILD_ID,
          )
        }
        val a = choice("a", mapOf("jna.library.path" to "{dir}", "x" to "{dir}"))
        val b = choice("b", mapOf("jna.library.path" to "{dir}", "x" to "{dir}"))
        val resolution = HostNatives.resolution(listOf(a, b)) { File("/h/${it.loadName}") }
        assertEquals(
          mapOf(
            "jna.library.path" to listOf("/h/a", "/h/b").joinToString(File.pathSeparator),
            "x" to "/h/b",
          ),
          resolution.properties,
        )
      }

      test("joined properties append search paths and replace the rest") {
        val sep = File.pathSeparator
        assertEquals(
          mapOf(
            "jna.library.path" to listOf("/h/a", "/h/b", "/bionic").joinToString(sep),
            "x" to "2",
            "y" to "3",
          ),
          HostNatives.joinProperties(
            mapOf("jna.library.path" to listOf("/h/a", "/h/b").joinToString(sep), "x" to "1"),
            mapOf(
              "jna.library.path" to listOf("/h/b", "/bionic").joinToString(sep),
              "x" to "2",
              "y" to "3",
            ),
          ),
        )
      }

      test("the index parser keeps every field and rejects another schema") {
        val index =
          HostNatives.parseIndex(File(provisioned(), HostNatives.PROVISIONED_INDEX).readText())
        assertEquals(listOf("sqliteJni", "jnidispatch"), index.libraries.map { it.library })
        assertEquals(
          mapOf("jna.boot.library.path" to "{dir}"),
          index.libraries[1].properties,
        )
        assertEquals(listOf("2.6.2", "2.7.1"), index.libraries[0].builds.map { it.version })
        assertFailsWith<IllegalArgumentException> {
          HostNatives.parseIndex("""{"schema": "other/v9", "libraries": []}""")
        }
      }

      test(
        "a versioned load name gets the nearest build aliased under its own name, outside the directory",
      ) {
        val root = tmp.newFolder("zstd")
        val sha = "c".repeat(64)
        File(root, HostNatives.PROVISIONED_INDEX)
          .writeText(
            """
        {"schema": "${HostNatives.SCHEMA}", "libraries": [
          {"library": "zstd-jni", "libraryPattern": "zstd-jni-(.+)",
           "artifact": "com.github.luben:zstd-jni",
           "builds": [{"version": "1.6.0-1", "platforms": {"linux-x86_64": {
             "url": "https://x/zstd.jar", "sha256": "$sha",
             "entry": "linux/amd64/libzstd-jni-1.6.0-1.so"}}}]}]}
        """,
          )
        File(root, "files/$sha/linux-x86_64").mkdirs()
        File(root, "files/$sha/linux-x86_64/libzstd-jni-1.6.0-1.so").writeText("elf")
        val apk = apk("zstd.apk", "lib/arm64-v8a/libzstd-jni-1.5.7-18.so" to "")
        val before = root.walkTopDown().map { it.path }.toSet()

        val logs = mutableListOf<String>()
        assertEquals(
          HostNatives.Resolution.NONE,
          HostNatives.fromDirectory(root, apk, 35, "linux-x86_64") { logs += it },
          "never served under a name the app does not load",
        )
        assertTrue(logs.any { it.contains("no file of its name") }, logs.toString())

        val aliases = tmp.newFolder("aliases")
        val resolution =
          HostNatives.fromDirectory(root, apk, 35, "linux-x86_64", aliasRoot = aliases)
        val dir = resolution.dirs.single()
        assertEquals(File(aliases, "files/$sha/linux-x86_64"), dir)
        assertEquals("elf", File(dir, "libzstd-jni-1.5.7-18.so").readText())
        assertEquals(
          before,
          root.walkTopDown().map { it.path }.toSet(),
          "the directory is untouched",
        )
      }
    }
}

private class HostNativesFixture {
  val tmp = TemporaryFolder().apply { create() }

  val sha271 = "a".repeat(64)

  val sha262 = "b".repeat(64)

  fun provisioned(name: String = "host-natives"): File {
    val root = tmp.newFolder(name)
    File(root, HostNatives.PROVISIONED_INDEX)
      .writeText(
        """
        {"schema": "${HostNatives.SCHEMA}", "libraries": [
          {"library": "sqliteJni", "artifact": "androidx.sqlite:sqlite-bundled",
           "upstream": {"ignored": true},
           "builds": [
             {"version": "2.6.2", "platforms": {"linux-x86_64": {
               "url": "https://x/262.jar", "sha256": "$sha262", "entry": "libsqliteJni.so"}}},
             {"version": "2.7.1", "platforms": {"linux-x86_64": {
               "url": "https://x/271.jar", "sha256": "$sha271", "entry": "libsqliteJni.so"}}}]},
          {"library": "jnidispatch", "artifact": "net.java.dev.jna:jna",
           "properties": {"jna.boot.library.path": "{dir}"}, "builds": []}]}
        """,
      )
    File(root, "files/$sha271/linux-x86_64").mkdirs()
    File(root, "files/$sha271/linux-x86_64/libsqliteJni.so").writeText("elf")
    return root
  }

  fun apk(name: String, vararg entries: Pair<String, String>): File =
    tmp.newFile(name).also { file ->
      ZipOutputStream(file.outputStream()).use { zip ->
        for ((entry, content) in entries) {
          zip.putNextEntry(ZipEntry(entry))
          zip.write(content.toByteArray())
          zip.closeEntry()
        }
      }
    }
}
