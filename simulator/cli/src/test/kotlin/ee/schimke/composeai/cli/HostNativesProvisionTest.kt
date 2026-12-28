package ee.schimke.composeai.cli

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.HostNatives
import ee.schimke.composeai.simulator.launch.HostNatives.Build
import ee.schimke.composeai.simulator.launch.HostNatives.Entry
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [HostNativesProvision], with the fetch seam faked: no network. */
val HostNativesProvisionTest by testSuite {
  testFixture { HostNativesProvisionFixture() } closeWith
    {
      cleanup()
    } asContextForEach
    {
      test("platform tokens name os and architecture") {
        assertEquals("linux-x86_64", HostNatives.platformToken("Linux", "amd64"))
        assertEquals("linux-arm64", HostNatives.platformToken("Linux", "aarch64"))
        assertEquals("macos-arm64", HostNatives.platformToken("Mac OS X", "aarch64"))
        // Intel Macs are not supported: no token, and a reason to say so.
        assertNull(HostNatives.platformToken("Mac OS X", "x86_64"))
        assertEquals(
          HostNatives.INTEL_MAC_UNSUPPORTED,
          HostNatives.unsupportedHost("Mac OS X", "x86_64"),
        )
        assertNull(HostNatives.unsupportedHost("Mac OS X", "aarch64"))
        assertNull(HostNatives.unsupportedHost("Linux", "amd64"))
        assertEquals("windows-x86_64", HostNatives.platformToken("Windows 11", "amd64"))
        assertNull(HostNatives.platformToken("Linux", "riscv64"))
        assertEquals("libsqliteJni.dylib", HostNatives.fileName("sqliteJni", "macos-arm64"))
        assertEquals("sqliteJni.dll", HostNatives.fileName("sqliteJni", "windows-x86_64"))
      }

      test("the exact version wins, else the nearest older, else the nearest newer") {
        val builds = listOf(build("2.5.0"), build("2.6.2"), build("2.7.1"))
        assertEquals("2.6.2", HostNatives.chooseBuild(builds, "2.6.2")?.version)
        assertEquals("2.7.1", HostNatives.chooseBuild(builds, "2.8.0-alpha03")?.version)
        assertEquals("2.6.2", HostNatives.chooseBuild(builds, "2.7.0")?.version)
        assertEquals("2.5.0", HostNatives.chooseBuild(builds, "2.4.0")?.version)
        assertEquals("2.7.1", HostNatives.chooseBuild(builds, null)?.version)
        assertNull(HostNatives.chooseBuild(emptyList(), "1.0.0"))
      }

      test("plan matches carried libraries, honours minSdk and fixedIn, and picks per platform") {
        val logs = mutableListOf<String>()
        val apk =
          natives(
            setOf("androidx.graphics.path", "sqliteJni", "other"),
            mapOf(
              "META-INF/androidx.graphics_graphics-path.version" to "1.0.1",
              "META-INF/androidx.sqlite_sqlite-bundled.version" to "2.7.1",
            ),
          )
        val plan = HostNatives.plan(apk, 35, index, "linux-x86_64") { logs += it }
        assertEquals(listOf("1.0.1", "2.6.2"), plan.map { it.build.version })
        // 2.7.1 has no Linux build, so the nearest that does, said out loud.
        assertTrue(logs.single().contains("using 2.6.2's"), logs.toString())
        // Below graphics-path's minSdk only sqlite remains.
        assertEquals(
          listOf("sqliteJni"),
          HostNatives.plan(apk, 33, index, "linux-x86_64").map { it.loadName },
        )
        // graphics-path 1.1.0 loads nothing off Android.
        val fixed =
          natives(
            setOf("androidx.graphics.path"),
            mapOf("META-INF/androidx.graphics_graphics-path.version" to "1.1.0"),
          )
        assertEquals(emptyList(), HostNatives.plan(fixed, 35, index, "linux-x86_64"))
      }

      test("a build ID names the exact build, a pattern carries the version, else the newest") {
        val conscrypt =
          HostNatives.Library(
            library = "conscrypt_jni",
            artifact = "org.conscrypt:conscrypt-android",
            builds =
              listOf(
                Build("2.7.0", linux("c1"), androidBuildIds = listOf("aaaa1111")),
                Build("2.8.0", linux("c2"), androidBuildIds = listOf("bbbb2222")),
              ),
          )
        val zstd =
          HostNatives.Library(
            library = "zstd-jni",
            libraryPattern = "zstd-jni-(.+)",
            artifact = "com.github.luben:zstd-jni",
            builds = listOf(Build("1.5.7-9", linux("z1")), Build("1.5.7-25", linux("z2"))),
          )
        val idx = HostNatives.Index(HostNatives.SCHEMA, listOf(conscrypt, zstd))
        val logs = mutableListOf<String>()
        fun plan(apk: HostNatives.ApkNatives) =
          HostNatives.plan(apk, 35, idx, "linux-x86_64") { logs += it }

        // The older build, by the ID the APK's arm64 copy carries: no version needed.
        val byId =
          plan(
              natives(
                setOf("conscrypt_jni"),
                buildIds = mapOf("conscrypt_jni" to setOf("aaaa1111")),
              ),
            )
            .single()
        assertEquals("2.7.0" to HostNatives.Match.BUILD_ID, byId.build.version to byId.match)
        // Unknown: the newest, said out loud.
        assertEquals("2.8.0", plan(natives(setOf("conscrypt_jni"))).single().build.version)
        assertTrue(logs.single().contains("version unknown"), logs.toString())

        val named = plan(natives(setOf("zstd-jni-1.5.7-9"))).single()
        assertEquals("zstd-jni-1.5.7-9", named.loadName)
        assertEquals(
          "1.5.7-9" to HostNatives.Match.VERSION,
          named.build.version to named.match,
        )
      }

      test("a build-ID-only library serves only the exact build") {
        val reactNative =
          HostNatives.Library(
            library = "reactnative",
            artifact = "com.facebook.react:react-android",
            buildIdOnly = true,
            builds =
              listOf(
                Build("0.86.0", linux("r1"), androidBuildIds = listOf("aaaa1111")),
                Build("0.88.1", linux("r2"), androidBuildIds = listOf("bbbb2222")),
              ),
          )
        val idx = HostNatives.Index(HostNatives.SCHEMA, listOf(reactNative))
        val logs = mutableListOf<String>()
        fun plan(ids: Set<String>) =
          HostNatives.plan(
            natives(setOf("reactnative"), buildIds = mapOf("reactnative" to ids)),
            35,
            idx,
            "linux-x86_64",
          ) {
            logs += it
          }

        assertEquals(listOf("0.86.0"), plan(setOf("aaaa1111")).map { it.build.version })
        // Another build of it (an app's own, or a version not built yet): nothing, not the newest.
        assertEquals(emptyList(), plan(setOf("cccc3333")))
        assertTrue(logs.single().contains("build ID"), logs.toString())
      }

      test("versions order numeric suffixes after their release and as numbers") {
        val sorted =
          listOf("1.5.7-10", "1.5.7", "1.5.7-9", "1.5.7-rc1", "1.5.6")
            .sortedWith(HostNatives::compareVersions)
        assertEquals(listOf("1.5.6", "1.5.7-rc1", "1.5.7", "1.5.7-9", "1.5.7-10"), sorted)
        assertTrue(HostNatives.compareVersions("2.8.0-alpha03", "2.7.1") > 0)
      }

      test("reads the GNU build ID from an ELF note") {
        // A minimal little-endian ELF64: header, one PT_NOTE program header, one NT_GNU_BUILD_ID
        // note.
        val note =
          java.nio.ByteBuffer.allocate(16 + 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            putInt(4).putInt(4).putInt(3).put("GNU\u0000".toByteArray())
            put(byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte()))
          }
        val elf = java.nio.ByteBuffer.allocate(64 + 56 + 24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        elf.put(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1))
        elf.putLong(0x20, 64).putShort(0x36, 56).putShort(0x38, 1)
        elf.putInt(64, 4).putLong(64 + 8, 120).putLong(64 + 32, 20)
        elf.position(120)
        elf.put(note.array(), 0, 20)
        assertEquals("deadbeef", HostNatives.elfBuildId(elf.array()))
        assertNull(HostNatives.elfBuildId(ByteArray(80)))
      }

      test(
        "resolve fetches the index and the build, renames it, caches both, and sets properties",
      ) {
        val jar = zip(File(tmp, "served/sqlite.jar"), "natives/linux_x64/libsqliteJni.so" to "elf")
        val indexJson =
          """
      {"schema": "${HostNatives.SCHEMA}", "libraries": [
        {"library": "sqliteJni", "artifact": "androidx.sqlite:sqlite-bundled",
         "upstream": {"ignored": true}, "properties": {"sqlite.dir": "{dir}"},
         "builds": [{"version": "2.6.2", "platforms": {"linux-x86_64": {
           "url": "https://maven/sqlite.jar", "sha256": "${sha256(jar)}",
           "entry": "natives/linux_x64/libsqliteJni.so"}}}]}]}
      """
        val fetched = mutableListOf<String>()
        val fetcher = HostNativesProvision.Fetcher { url, dest ->
          fetched += url
          if (url.endsWith("index.json")) dest.writeText(indexJson) else jar.copyTo(dest, true)
        }
        val apk =
          zip(
            File(tmp, "app.apk"),
            "lib/arm64-v8a/libsqliteJni.so" to "",
            "META-INF/androidx.sqlite_sqlite-bundled.version" to "2.6.2",
          )
        fun resolve() =
          HostNativesProvision.resolve(
            apk,
            35,
            fetcher,
            env = env,
            log = {},
            noNetwork = false,
            platform = "linux-x86_64",
          )
        val first = resolve()
        val dir = first.dirs.single()
        assertTrue(File(dir, "libsqliteJni.so").isFile, first.toString())
        assertEquals(mapOf("sqlite.dir" to dir.absolutePath), first.properties)
        assertEquals(first, resolve())
        assertEquals(2, fetched.size, "the index and the jar, once each: $fetched")
        // Offline from here on still works, from the cache.
        assertEquals(
          first,
          HostNativesProvision.resolve(
            apk,
            35,
            { _, _ -> error("offline") },
            env = env,
            log = {},
            noNetwork = true,
            platform = "linux-x86_64",
          ),
        )
      }

      test("the files a library needs beside it are extracted into its directory") {
        val staged = File(tmp, "staged").apply { mkdirs() }
        for (name in listOf("libfilament-jni.dylib", "libEGL.dylib", "libGLESv2.dylib")) {
          File(staged, name).writeText(name)
        }
        val tarball = File(tmp, "served/filament.tar.gz").apply { parentFile.mkdirs() }
        val tar =
          ProcessBuilder("tar", "-czf", tarball.absolutePath, "-C", staged.absolutePath, ".")
            .redirectErrorStream(true)
            .start()
        assertEquals(0, tar.waitFor(), tar.inputStream.bufferedReader().readText())
        val indexJson =
          """
      {"schema": "${HostNatives.SCHEMA}", "libraries": [
        {"library": "filament-jni", "artifact": "com.google.android.filament:filament-android",
         "builds": [{"version": "1.77.3", "platforms": {"macos-arm64": {
           "url": "https://x/filament.tar.gz", "sha256": "${sha256(tarball)}",
           "entry": "libfilament-jni.dylib", "files": ["libEGL.dylib", "libGLESv2.dylib"]}}}]}]}
      """
        val fetcher = HostNativesProvision.Fetcher { url, dest ->
          if (url.endsWith("index.json")) dest.writeText(indexJson) else tarball.copyTo(dest, true)
        }
        val apk = zip(File(tmp, "filament.apk"), "lib/arm64-v8a/libfilament-jni.so" to "")
        val resolution =
          HostNativesProvision.resolve(
            apk,
            35,
            fetcher,
            env = env,
            log = {},
            noNetwork = false,
            platform = "macos-arm64",
          )
        val dir = resolution.dirs.single()
        assertEquals(
          listOf("libEGL.dylib", "libGLESv2.dylib", "libfilament-jni.dylib"),
          dir.list()!!.sorted(),
        )
        assertEquals("libEGL.dylib", File(dir, "libEGL.dylib").readText())

        // A cache holding the library without them (a CLI from before `files`) is filled in.
        File(dir, "libEGL.dylib").delete()
        HostNativesProvision.resolve(
          apk,
          35,
          fetcher,
          env = env,
          log = {},
          noNetwork = false,
          platform = "macos-arm64",
        )
        assertEquals("libEGL.dylib", File(dir, "libEGL.dylib").readText())
      }

      test("a hash mismatch, an APK without natives, and no index all skip") {
        val jar = zip(File(tmp, "served/x.jar"), "lib.so" to "elf")
        val logs = mutableListOf<String>()
        val choice =
          HostNatives.Choice(
            index.libraries[1],
            "sqliteJni",
            index.libraries[1].builds[0],
            Entry("https://x/x.jar", "0".repeat(64), "lib.so"),
            "2.6.2",
            HostNatives.Match.VERSION,
          )
        assertNull(
          HostNativesProvision.ensureFile(
            cache,
            choice,
            "linux-x86_64",
            { _, dest -> jar.copyTo(dest, true) },
            noNetwork = false,
          ) {
            logs += it
          },
        )
        assertTrue(logs.single().contains("the index says"), logs.toString())

        var fetches = 0
        val plain = zip(File(tmp, "plain.apk"), "classes.dex" to "")
        assertEquals(
          HostNatives.Resolution.NONE,
          HostNativesProvision.resolve(
            plain,
            35,
            { _, _ -> fetches++ },
            env = env,
            log = {},
            noNetwork = false,
            platform = "linux-x86_64",
          ),
        )
        assertEquals(0, fetches, "an APK with no native code needs no index")

        val native = zip(File(tmp, "native.apk"), "lib/x86_64/libsqliteJni.so" to "")
        assertEquals(
          HostNatives.Resolution.NONE,
          HostNativesProvision.resolve(
            native,
            35,
            { _, _ -> error("HTTP 404") },
            env = env,
            log = {},
            noNetwork = false,
            platform = "linux-x86_64",
          ),
        )
      }

      test("each index source has its own cache") {
        val fetched = mutableListOf<String>()
        val fetcher = HostNativesProvision.Fetcher { url, dest ->
          fetched += url
          dest.writeText("""{"schema": "${HostNatives.SCHEMA}", "libraries": []}""")
        }
        fun load(url: String?) =
          HostNativesProvision.loadIndex(
            cache,
            fetcher,
            env = { if (it == HostNativesProvision.INDEX_ENV) url else null },
            noNetwork = false,
            log = {},
          )
        load(null)
        load("https://example.com/other.json")
        load(null)
        load("https://example.com/other.json")
        assertEquals(
          listOf(HostNativesProvision.DEFAULT_INDEX_URL, "https://example.com/other.json"),
          fetched,
        )
      }

      test(
        "the index is refetched once older than an hour, and a stale copy covers a failed fetch",
      ) {
        var fetches = 0
        var failing = false
        val fetcher = HostNativesProvision.Fetcher { _, dest ->
          fetches++
          if (failing) error("HTTP 503")
          dest.writeText("{\"schema\": \"${HostNatives.SCHEMA}\", \"libraries\": []}")
        }
        fun load(now: Long, noNetwork: Boolean = false) =
          HostNativesProvision.loadIndex(
            cache,
            fetcher,
            env = { null },
            noNetwork = noNetwork,
            log = {},
            now = now,
          )
        val fetchedAt = System.currentTimeMillis()
        assertTrue(load(fetchedAt) != null)
        assertEquals(1, fetches)
        // The fetch wrote the cache now; age it from there.
        val cached = cache.listFiles { f -> f.name.startsWith("index-") }!!.single()
        cached.setLastModified(fetchedAt)

        val minute = 60_000L
        assertTrue(load(fetchedAt + 59 * minute) != null)
        assertEquals(1, fetches, "a copy under an hour old is used as is")

        assertTrue(load(fetchedAt + 61 * minute) != null)
        assertEquals(2, fetches, "an hour on, the index is fetched again")

        cached.setLastModified(fetchedAt)
        failing = true
        assertTrue(
          load(fetchedAt + 3 * 60 * minute) != null,
          "a failed fetch falls back to the cache",
        )
        assertEquals(3, fetches)
        assertTrue(
          load(fetchedAt + 3 * 60 * minute, noNetwork = true) != null,
          "the network off uses the cache",
        )
        assertEquals(3, fetches)
      }

      test("the checked-in index stays readable by the first released CLI") {
        var dir = File("").absoluteFile
        while (!File(dir, "host-natives/index.json").isFile) dir = dir.parentFile ?: return@test
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val v1 =
          json.decodeFromString(
            V1Index.serializer(),
            File(dir, "host-natives/index.json").readText(),
          )
        assertEquals(HostNatives.SCHEMA, v1.schema)
        assertTrue(v1.libraries.any { it.library == "sqliteJni" && it.builds.isNotEmpty() })
      }

      test("the checked-in index parses") {
        var dir = File("").absoluteFile
        while (!File(dir, "host-natives/index.json").isFile) dir = dir.parentFile ?: return@test
        val parsed = HostNatives.parseIndex(File(dir, "host-natives/index.json").readText())
        assertTrue(parsed.libraries.any { it.library == "androidx.graphics.path" })
      }

      test("host-natives --dir fills a directory a launch then reads read-only, fetching nothing") {
        val jar = zip(File(tmp, "served/sqlite.jar"), "natives/linux_x64/libsqliteJni.so" to "elf")
        val indexFile =
          File(tmp, "pinned-index.json").apply {
            writeText(
              """
          {"schema": "${HostNatives.SCHEMA}", "libraries": [
            {"library": "sqliteJni", "artifact": "androidx.sqlite:sqlite-bundled",
             "properties": {"sqlite.dir": "{dir}"},
             "builds": [{"version": "2.7.1", "platforms": {
               "linux-x86_64": {"url": "https://maven/sqlite.jar", "sha256": "${sha256(jar)}",
                 "entry": "natives/linux_x64/libsqliteJni.so"},
               "macos-arm64": {"url": "https://maven/other.jar", "sha256": "${"0".repeat(64)}",
                 "entry": "natives/mac/libsqliteJni.dylib"}}}]}]}
          """,
            )
          }
        val fetched = mutableListOf<String>()
        val provisioned = File(tmp, "opt/host-natives")
        val root =
          HostNativesProvision.provisionAll(
            fetcher = { url, dest ->
              fetched += url
              jar.copyTo(dest, true)
            },
            env = { null },
            log = {},
            noNetwork = false,
            platform = "linux-x86_64",
            dir = provisioned,
            indexLocation = indexFile.path,
            allVersions = true,
          )
        assertEquals(provisioned, root)
        assertEquals(listOf("https://maven/sqlite.jar"), fetched, "this platform's build only")
        assertEquals(
          indexFile.readText(),
          File(provisioned, HostNatives.PROVISIONED_INDEX).readText(),
        )
        assertTrue(!File(cache, "composeai").exists(), "the cache is untouched")

        // Read-only from here on, as a jail binds it: a launch reads it in place, offline or not.
        provisioned.walkTopDown().forEach { it.setWritable(false, false) }
        try {
          val apk =
            zip(
              File(tmp, "bikeshare.apk"),
              "lib/arm64-v8a/libsqliteJni.so" to "",
              "META-INF/androidx.sqlite_sqlite-bundled.version" to "2.7.1",
            )
          val resolution =
            HostNativesProvision.resolve(
              apk,
              35,
              { url, _ -> error("fetched $url") },
              env = {
                if (it == HostNativesProvision.HOST_NATIVES_DIR_ENV) provisioned.path else null
              },
              log = {},
              noNetwork = false,
              platform = "linux-x86_64",
            )
          val dir = resolution.dirs.single()
          assertEquals("elf", File(dir, "libsqliteJni.so").readText())
          assertEquals(mapOf("sqlite.dir" to dir.absolutePath), resolution.properties)
          assertEquals(
            resolution,
            HostNatives.fromDirectory(provisioned, apk, 35, "linux-x86_64"),
            "the launcher's lookup finds the same",
          )
          // A platform the directory was not filled for has nothing, and fetches nothing.
          val logs = mutableListOf<String>()
          assertEquals(
            HostNatives.Resolution.NONE,
            HostNatives.fromDirectory(provisioned, apk, 35, "macos-arm64") { logs += it },
          )
          assertTrue(logs.single().contains("no sqliteJni build"), logs.toString())
        } finally {
          provisioned.walkTopDown().forEach { it.setWritable(true, false) }
        }
      }

      test("host-natives --dir fails on a build whose sha256 is not the index's") {
        val jar = zip(File(tmp, "served/x.jar"), "lib.so" to "elf")
        val indexFile =
          File(tmp, "index.json").apply {
            writeText(
              """
          {"schema": "${HostNatives.SCHEMA}", "libraries": [
            {"library": "x", "artifact": "a:x", "builds": [{"version": "1.0.0", "platforms": {
              "linux-x86_64": {"url": "https://x/x.jar", "sha256": "${"1".repeat(64)}",
                "entry": "lib.so"}}}]}]}
          """,
            )
          }
        val logs = mutableListOf<String>()
        assertNull(
          HostNativesProvision.provisionAll(
            fetcher = { _, dest -> jar.copyTo(dest, true) },
            env = { null },
            log = { logs += it },
            noNetwork = false,
            platform = "linux-x86_64",
            dir = File(tmp, "out"),
            indexLocation = indexFile.path,
          ),
        )
        assertTrue(logs.any { it.contains("the index says") }, logs.toString())
        assertTrue(!File(tmp, "out/files/${"1".repeat(64)}/linux-x86_64/libx.so").exists())
      }

      test("a pinned index is read at the release tag") {
        assertEquals(
          "https://raw.githubusercontent.com/yschimke/android-simulator/v0.37.0/host-natives/index.json",
          HostNativesProvision.pinnedIndexUrl("v0.37.0"),
        )
      }

      test("provisioning retries a rate-limited download, then gives up") {
        var calls = 0
        val slept = mutableListOf<Long>()
        val flaky =
          HostNativesProvision.retrying(
            { _, dest ->
              if (++calls < 3) error("HTTP 429")
              dest.writeText("ok")
            },
            sleep = { slept += it },
          )
        val dest = File(tmp, "fetched")
        flaky.fetchTo("https://x/y.jar", dest)
        assertEquals("ok", dest.readText())
        assertEquals(listOf(2_000L, 4_000L), slept)

        val failing = HostNativesProvision.retrying({ _, _ -> error("HTTP 404") }, sleep = {})
        assertTrue(runCatching { failing.fetchTo("https://x/z.jar", dest) }.isFailure)
      }

      test("host-natives --dir --apk keeps each build under its own load name") {
        val jar = zip(File(tmp, "served/zstd.jar"), "linux/amd64/libzstd-jni-1.6.0-1.so" to "elf")
        val indexFile =
          File(tmp, "zstd-index.json").apply {
            writeText(
              """
          {"schema": "${HostNatives.SCHEMA}", "libraries": [
            {"library": "zstd-jni", "libraryPattern": "zstd-jni-(.+)",
             "artifact": "com.github.luben:zstd-jni",
             "builds": [{"version": "1.6.0-1", "platforms": {"linux-x86_64": {
               "url": "https://x/zstd.jar", "sha256": "${sha256(jar)}",
               "entry": "linux/amd64/libzstd-jni-1.6.0-1.so"}}}]}]}
          """,
            )
          }
        val apk = zip(File(tmp, "zstd.apk"), "lib/arm64-v8a/libzstd-jni-1.5.7-18.so" to "")
        val provisioned = File(tmp, "out")
        assertEquals(
          provisioned,
          HostNativesProvision.provisionAll(
            apks = listOf(apk),
            fetcher = { _, dest -> jar.copyTo(dest, true) },
            env = { null },
            log = {},
            noNetwork = false,
            platform = "linux-x86_64",
            dir = provisioned,
            indexLocation = indexFile.path,
          ),
        )
        val build = File(provisioned, "files/${sha256(jar)}/linux-x86_64")
        assertEquals(listOf("libzstd-jni-1.6.0-1.so"), build.list()!!.toList())
        // A launch of that APK reads it, aliased in the cache under the name the APK loads.
        val resolution =
          HostNativesProvision.resolve(
            apk,
            35,
            { url, _ -> error("fetched $url") },
            env = {
              when (it) {
                HostNativesProvision.HOST_NATIVES_DIR_ENV -> provisioned.path
                "XDG_CACHE_HOME" -> cache.path
                else -> null
              }
            },
            log = {},
            noNetwork = true,
            platform = "linux-x86_64",
          )
        assertEquals("elf", File(resolution.dirs.single(), "libzstd-jni-1.5.7-18.so").readText())
        assertTrue(resolution.dirs.single().startsWith(cache))
      }
    }
}

private class HostNativesProvisionFixture {
  val tmp = Files.createTempDirectory("host-natives-test-").toFile()

  val cache = File(tmp, "cache")

  val env: (String) -> String? = { if (it == "XDG_CACHE_HOME") cache.path else null }

  fun cleanup() {
    tmp.deleteRecursively()
  }

  fun build(version: String) = Build(version, emptyMap())

  val index =
    HostNatives.Index(
      HostNatives.SCHEMA,
      listOf(
        HostNatives.Library(
          library = "androidx.graphics.path",
          artifact = "androidx.graphics:graphics-path",
          minSdk = 34,
          fixedIn = "1.1.0",
          builds =
            listOf(
              Build(
                "1.0.1",
                mapOf("linux-x86_64" to Entry("https://x/gp.tar.gz", "a".repeat(64), "lib.so")),
              ),
            ),
        ),
        HostNatives.Library(
          library = "sqliteJni",
          artifact = "androidx.sqlite:sqlite-bundled",
          builds =
            listOf(
              Build(
                "2.6.2",
                mapOf("linux-x86_64" to Entry("https://x/s.jar", "b".repeat(64), "n/lib.so")),
              ),
              Build(
                "2.7.1",
                mapOf("macos-arm64" to Entry("https://x/s2.jar", "c".repeat(64), "n/lib.dylib")),
              ),
            ),
        ),
      ),
    )

  fun natives(
    libraries: Set<String>,
    versions: Map<String, String> = emptyMap(),
    buildIds: Map<String, Set<String>> = emptyMap(),
  ) =
    HostNatives.ApkNatives(
      libraries.associateWith { buildIds[it] ?: emptySet() },
      versions,
    )

  fun linux(name: String) =
    mapOf("linux-x86_64" to Entry("https://x/$name.jar", name.padEnd(64, '0'), "n/lib.so"))

  fun zip(file: File, vararg entries: Pair<String, String>): File {
    file.parentFile.mkdirs()
    ZipOutputStream(file.outputStream()).use { zip ->
      for ((name, content) in entries) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray())
        zip.closeEntry()
      }
    }
    return file
  }

  fun sha256(file: File) =
    MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") {
      "%02x".format(it)
    }
}

/**
 * The index model as the first CLI to read `index.json` shipped it (#6412), frozen. Every CLI since
 * fetches the same file from `main`, so a field it requires, or a type it cannot read, breaks the
 * whole index for it, not just the new entry: a later field must be optional.
 */
@kotlinx.serialization.Serializable
private data class V1Index(val schema: String, val libraries: List<V1Library>)

@kotlinx.serialization.Serializable
private data class V1Library(
  val library: String,
  val artifact: String,
  val minSdk: Int = 0,
  val fixedIn: String? = null,
  val builds: List<V1Build> = emptyList(),
)

@kotlinx.serialization.Serializable
private data class V1Build(val version: String, val platforms: Map<String, V1Entry>)

@kotlinx.serialization.Serializable
private data class V1Entry(val url: String, val sha256: String, val entry: String)
