package ee.schimke.composeai.simulator.service

import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import kotlin.io.path.createTempDirectory
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An app kept on a repository's releases: which are installed, which runs, and what is refused. */
val SimulatorReleaseSyncTest by testSuite {
  testFixture { SimulatorReleaseSyncFixture() } closeWith
    {
      tearDown()
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("apps on one repository share its listing, which a pass refreshes") {
        val shared =
          SimulatorReleaseSync(
            registry,
            host,
            onLog = {},
            listingTtlMillis = 60_000,
            clock = { now },
          )
        for (app in listOf("demo", "other")) {
          assertTrue(
            registry.putConfig(
              app,
              SimulatorAppConfig(
                release = SimulatorReleaseSource("acme/app", "$app-{version}.apk"),
              ),
            ) is SimulatorAppRegistry.Result.Ok,
          )
        }
        host.release(
          "v1.0.0",
          100,
          assets = arrayOf("demo-1.0.0.apk" to phone("demo"), "other-1.0.0.apk" to phone("other")),
        )
        shared.use {
          it.syncAll()
          assertEquals(listOf("acme/app"), host.listed, "one listing for both apps")
          assertEquals("v1.0.0", registry.get("other")!!.apks.single().version)

          // A sync within the TTL reuses it; past the TTL, or in a new pass, it lists again.
          it.sync("demo")
          assertEquals(1, host.listed.size)
          now += 60_000
          it.sync("demo")
          assertEquals(2, host.listed.size)
          it.syncAll()
          assertEquals(3, host.listed.size, "a pass starts from a fresh listing")
        }
      }

      test("the newest releases are installed and the newest runs by default") {
        configure()
        host.release("v1.0.0", 100, assets = arrayOf("app-1.0.0.apk" to phone("one")))
        host.release("v1.1.0", 200, assets = arrayOf("app-1.1.0.apk" to phone("two")))
        host.release("v1.2.0", 300, assets = arrayOf("app-1.2.0.apk" to phone("three")))

        val outcome = sync.sync("demo")
        assertTrue(outcome.ok, outcome.message)
        assertEquals(listOf("v1.2.0", "v1.1.0"), outcome.versions)
        val app = assertNotNull(registry.get("demo"))
        assertEquals(listOf("v1.2.0", "v1.1.0"), app.versions.map { it.version })
        assertEquals("com.example.three", app.apks.single().packageName)
        assertEquals("v1.2.0", app.apks.single().version)
        assertEquals(listOf("phone"), app.modes)
        assertContentEquals(
          phone("two"),
          assertNotNull(registry.apkFile("demo", SimulatorDevice.PHONE, "v1.1.0")).readBytes(),
        )
        assertNull(registry.apkFile("demo", SimulatorDevice.PHONE, "v1.0.0"), "past the two kept")

        // Nothing new: nothing is fetched again.
        host.downloads.clear()
        assertTrue(sync.sync("demo").ok)
        assertEquals(emptyList(), host.downloads)

        // A new release takes over, and the oldest kept one goes.
        host.release("v1.3.0", 400, assets = arrayOf("app-1.3.0.apk" to phone("four")))
        assertEquals(listOf("v1.3.0", "v1.2.0"), sync.sync("demo").versions)
        assertEquals(listOf("v1.3.0/app-1.3.0.apk"), host.downloads)
        assertEquals("com.example.four", registry.get("demo")!!.apks.single().packageName)
        assertNull(registry.version("demo", "v1.1.0"))
      }

      test("a release counts only with every asset, published, and not a prerelease") {
        configure(watch = "wear-{tag}.apk", versions = 5)
        val watch = SimulatorFixtures.watchApk("com.example.one")
        host.release(
          "v1.0.0",
          100,
          assets = arrayOf("app-1.0.0.apk" to phone("one"), "wear-v1.0.0.apk" to watch),
        )
        host.release("v1.1.0", 200, assets = arrayOf("app-1.1.0.apk" to phone("two")))
        host.release(
          "v2.0.0-rc1",
          300,
          prerelease = true,
          assets = arrayOf("app-2.0.0-rc1.apk" to phone("rc"), "wear-v2.0.0-rc1.apk" to watch),
        )
        host.release("release/3", 400, assets = arrayOf("app-release/3.apk" to phone("odd")))

        assertEquals(listOf("v1.0.0"), sync.sync("demo").versions)
        assertEquals(listOf("phone", "watch", "paired"), registry.get("demo")!!.modes)

        configure(watch = "wear-{tag}.apk", versions = 5, prereleases = true)
        assertEquals(listOf("v2.0.0-rc1", "v1.0.0"), sync.sync("demo").versions)
      }

      test("an asset that is not the APK it should be is not offered") {
        configure(versions = 4)
        host.release("v1.0.0", 100, assets = arrayOf("app-1.0.0.apk" to phone("one")))
        host.release("v1.1.0", 200, assets = arrayOf("app-1.1.0.apk" to "not an apk".toByteArray()))
        host.release(
          "v1.2.0",
          300,
          assets = arrayOf("app-1.2.0.apk" to SimulatorFixtures.watchApk()),
        )
        // The digest GitHub gives is of other bytes than it serves.
        host.release("v1.3.0", 400, assets = arrayOf("app-1.3.0.apk" to phone("four")))
        host.files["v1.3.0/app-1.3.0.apk"] = phone("swapped")

        val outcome = sync.sync("demo")
        assertTrue(outcome.ok)
        assertEquals(listOf("v1.0.0"), outcome.versions)
        assertContains(outcome.message.orEmpty(), "digest")
        assertContains(outcome.message.orEmpty(), "Wear OS")
        assertEquals(listOf("v1.0.0"), registry.get("demo")!!.versions.map { it.version })
        assertNoStagedApks()
      }

      test("an asset whose digest does not match leaves nothing behind") {
        configure()
        host.release("v1.0.0", 100, assets = arrayOf("app-1.0.0.apk" to phone("one")))
        host.files["v1.0.0/app-1.0.0.apk"] = phone("swapped")

        val outcome = sync.sync("demo")
        assertFalse(outcome.ok)
        assertContains(outcome.message.orEmpty(), "does not match the digest")
        assertEquals(emptyList(), registry.get("demo")!!.versions)
        assertNoStagedApks()
        assertEquals(
          emptyList(),
          dir.resolve("demo/apks").toFile().listFiles().orEmpty().map { it.name },
        )
      }

      test("a download that fails part way leaves nothing behind") {
        configure(watch = "wear-{version}.apk")
        host.release(
          "v1.0.0",
          100,
          assets =
            arrayOf(
              "app-1.0.0.apk" to phone("one"),
              "wear-1.0.0.apk" to SimulatorFixtures.watchApk(),
            ),
        )
        // The phone's asset arrives; the watch's breaks off after writing some of itself.
        host.breaksOff = "v1.0.0/wear-1.0.0.apk"

        val outcome = sync.sync("demo")
        assertFalse(outcome.ok)
        assertContains(outcome.message.orEmpty(), "connection reset")
        assertEquals(
          listOf("v1.0.0/app-1.0.0.apk", "v1.0.0/wear-1.0.0.apk"),
          host.downloads.sorted(),
        )
        assertNoStagedApks()
      }

      test("a release with one bad asset is not offered with the other") {
        configure(watch = "wear-{version}.apk", versions = 3)
        val watch = SimulatorFixtures.watchApk("com.example.one")
        host.release(
          "v1.0.0",
          100,
          assets = arrayOf("app-1.0.0.apk" to phone("one"), "wear-1.0.0.apk" to watch),
        )
        // The watch asset is a phone app, which only the registry can tell.
        host.release(
          "v1.1.0",
          200,
          assets = arrayOf("app-1.1.0.apk" to phone("two"), "wear-1.1.0.apk" to phone("two")),
        )
        // The watch asset cannot be fetched.
        host.release(
          "v1.2.0",
          300,
          assets = arrayOf("app-1.2.0.apk" to phone("three"), "wear-1.2.0.apk" to watch),
        )
        host.files.remove("v1.2.0/wear-1.2.0.apk")

        val outcome = sync.sync("demo")
        assertEquals(listOf("v1.0.0"), outcome.versions, outcome.message)
        val app = registry.get("demo")!!
        assertEquals(listOf("v1.0.0"), app.versions.map { it.version })
        assertNull(registry.version("demo", "v1.1.0"))
        assertNull(registry.version("demo", "v1.2.0"))
        assertEquals(listOf("phone", "watch", "paired"), app.modes)

        // With no good release at all, none is left half-installed either.
        host.releases.removeAll { it.tag == "v1.0.0" }
        configure(watch = "wear-{version}.apk", versions = 3)
        assertFalse(sync.sync("demo").ok)
        assertEquals(listOf("v1.0.0"), registry.get("demo")!!.versions.map { it.version })
      }

      test("a fetch that outlives its config installs nothing") {
        configure()
        host.release("v1.0.0", 100, assets = arrayOf("app-1.0.0.apk" to phone("one")))
        // The operator deletes the app while its APK is on the way.
        host.onDownload = { registry.delete("demo") }
        assertFalse(sync.sync("demo").ok)
        assertNull(registry.get("demo"), "the fetch does not bring the app back")

        // Or points it at other files: the fetch under way is not theirs.
        configure()
        host.onDownload = { configure(phone = "other-{version}.apk") }
        assertFalse(sync.sync("demo").ok)
        assertEquals(emptyList(), registry.get("demo")!!.versions)
        assertEquals(emptyList(), registry.get("demo")!!.apks)
      }

      test("another source's releases are not kept under the same tags") {
        configure()
        host.release(
          "v1.0.0",
          100,
          digest = false,
          assets = arrayOf("app-1.0.0.apk" to phone("one")),
        )
        assertTrue(sync.sync("demo").ok)
        // The same tag and asset name, from another repository, with no digest to tell them apart.
        host.files["v1.0.0/app-1.0.0.apk"] = phone("other")
        assertTrue(
          registry.putConfig(
            "demo",
            SimulatorAppConfig(release = SimulatorReleaseSource("acme/other", "app-{version}.apk")),
          ) is SimulatorAppRegistry.Result.Ok,
        )
        assertEquals(emptyList(), registry.get("demo")!!.versions)
        assertTrue(sync.sync("demo").ok)
        assertEquals("com.example.other", registry.get("demo")!!.apks.single().packageName)
      }

      test("a superseded release's file outlives it briefly, for a session just handed it") {
        configure(versions = 1)
        host.release("v1.0.0", 100, assets = arrayOf("app-1.0.0.apk" to phone("one")))
        assertTrue(sync.sync("demo").ok)
        // What a starting session holds before the pool knows of it.
        val handed = assertNotNull(registry.apkFile("demo", SimulatorDevice.PHONE))
        host.release("v1.1.0", 200, assets = arrayOf("app-1.1.0.apk" to phone("two")))
        assertTrue(sync.sync("demo").ok)
        assertNull(registry.version("demo", "v1.0.0"))
        assertTrue(handed.isFile)
        now += SimulatorAppRegistry.PRUNE_GRACE_MILLIS
        assertTrue(sync.sync("demo").ok)
        assertFalse(handed.isFile, "and goes at the next fetch")
      }

      test("a failed sync changes nothing") {
        configure()
        host.release("v1.0.0", 100, assets = arrayOf("app-1.0.0.apk" to phone("one")))
        assertTrue(sync.sync("demo").ok)
        host.down = true
        val outcome = sync.sync("demo")
        assertFalse(outcome.ok)
        assertContains(outcome.message.orEmpty(), "503")
        assertEquals(listOf("v1.0.0"), registry.get("demo")!!.versions.map { it.version })

        host.down = false
        host.releases.clear()
        assertFalse(sync.sync("demo").ok, "no release has the asset")
        assertEquals("v1.0.0", registry.get("demo")!!.apks.single().version)
        assertFalse(sync.sync("absent").ok)
      }

      test("a republished asset is fetched again when its digest changed") {
        configure()
        host.release("v1.0.0", 100, assets = arrayOf("app-1.0.0.apk" to phone("one")))
        assertTrue(sync.sync("demo").ok)
        host.release("v1.0.0", 100, assets = arrayOf("app-1.0.0.apk" to phone("again")))
        assertTrue(sync.sync("demo").ok)
        assertEquals("com.example.again", registry.get("demo")!!.apks.single().packageName)
      }

      test("a source names a repository and apk assets") {
        fun problem(
          repository: String = "acme/app",
          phone: String? = "app.apk",
          watch: String? = null,
          versions: Int = 3,
        ) =
          SimulatorAppConfig(release = SimulatorReleaseSource(repository, phone, watch, versions))
            .problem()
        assertNull(problem())
        assertNull(problem(phone = "app-{version}.apk", watch = "wear-{tag}.apk"))
        assertNotNull(problem(repository = "https://github.com/acme/app"))
        assertNotNull(problem(repository = "acme"))
        assertNotNull(problem(phone = null))
        assertNotNull(problem(phone = "../app.apk"))
        assertNotNull(problem(phone = "app.aab"))
        assertNotNull(problem(phone = "app-{sha}.apk"))
        assertNotNull(problem(versions = 0))
        assertNotNull(problem(versions = 11))
        assertEquals(
          "app-1.2.3.apk",
          SimulatorReleaseSource.assetName("app-{version}.apk", "v1.2.3"),
        )
        assertEquals("app-v1.2.3.apk", SimulatorReleaseSource.assetName("app-{tag}.apk", "v1.2.3"))
      }

      test("GitHub's releases are read, and a download follows only GitHub's redirects") {
        val apk = phone("one")
        var redirect = "/storage/app-1.0.0.apk"
        val github =
          HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/repos/acme/many/releases") { ex ->
              // A hundred drafts fill the first page; the release is on the second.
              val draft = """{"tag_name":"d","draft":true,"published_at":null,"assets":[]}"""
              val body =
                when (ex.requestURI.query) {
                  "per_page=100&page=1" -> List(100) { draft }.joinToString(",", "[", "]")
                  "per_page=100&page=2" ->
                    """[{"tag_name":"v2.0.0","draft":false,"prerelease":false,
                     "published_at":"2026-01-02T03:04:05Z","assets":[]}]"""
                  else -> "[]"
                }.toByteArray()
              ex.sendResponseHeaders(200, body.size.toLong())
              ex.responseBody.use { it.write(body) }
            }
            createContext("/repos/acme/app/releases") { ex ->
              val body =
                """[
              {"tag_name":"v1.0.0","draft":false,"prerelease":false,
               "published_at":"2026-01-02T03:04:05Z",
               "assets":[{"name":"app-1.0.0.apk","size":${apk.size},
                          "digest":"sha256:${sha256(apk)}"},{"name":"notes.txt","size":3}]},
              {"tag_name":"v1.1.0","draft":true,"prerelease":false,"published_at":null,"assets":[]}
            ]"""
                  .toByteArray()
              ex.sendResponseHeaders(200, body.size.toLong())
              ex.responseBody.use { it.write(body) }
            }
            createContext("/acme/app/releases/download/v1.0.0/app-1.0.0.apk") { ex ->
              ex.responseHeaders.add("Location", redirect)
              ex.sendResponseHeaders(302, -1)
              ex.close()
            }
            createContext("/acme/app/releases/download/v1.0.0/slow.apk") { ex ->
              // Headers at once, then a body that never finishes in time.
              ex.sendResponseHeaders(200, apk.size.toLong())
              ex.responseBody.write(apk, 0, 8)
              ex.responseBody.flush()
              runCatching {
                Thread.sleep(5_000)
                ex.responseBody.use { it.write(apk, 8, apk.size - 8) }
              }
            }
            createContext("/storage/app-1.0.0.apk") { ex ->
              ex.sendResponseHeaders(200, apk.size.toLong())
              ex.responseBody.use { it.write(apk) }
            }
            start()
          }
        try {
          val base = "http://127.0.0.1:${github.address.port}"
          val releases = GithubReleaseHost(api = base, web = base)
          val release = releases.releases("acme/app").single()
          assertEquals("v1.0.0", release.tag)
          assertEquals(1767323045000, release.publishedAtEpochMillis)
          assertEquals(sha256(apk), release.assets.first().sha256)
          assertNull(release.assets.last().sha256)
          val target = dir.resolve("download.apk").toFile()
          releases.download("acme/app", "v1.0.0", "app-1.0.0.apk", 1 shl 20, target)
          assertContentEquals(apk, target.readBytes())
          val capped =
            assertFailsWith<IOException> {
              releases.download("acme/app", "v1.0.0", "app-1.0.0.apk", 8, target)
            }
          assertContains(capped.message.orEmpty(), "larger than 8 bytes")
          assertFailsWith<IOException> {
            releases.download("acme/app", "v9", "app-9.apk", 1 shl 20, target)
          }
          redirect = "http://example.com/app.apk"
          val refused =
            assertFailsWith<IOException> {
              releases.download("acme/app", "v1.0.0", "app-1.0.0.apk", 1 shl 20, target)
            }
          assertContains(refused.message.orEmpty(), "leaves GitHub")
          assertFailsWith<IOException> { releases.releases("acme/other") }
          assertEquals(listOf("v2.0.0"), releases.releases("acme/many").map { it.tag })
          val impatient = GithubReleaseHost(base, base, downloadTimeout = Duration.ofMillis(300))
          val started = System.nanoTime()
          val stalled =
            assertFailsWith<IOException> {
              impatient.download("acme/app", "v1.0.0", "slow.apk", 1 shl 20, target)
            }
          assertContains(stalled.message.orEmpty(), "took longer")
          assertTrue(System.nanoTime() - started < 3_000_000_000, "the stalled body is given up on")
        } finally {
          github.stop(0)
        }
      }
    }
}

private class SimulatorReleaseSyncFixture {
  val dir: Path = createTempDirectory()

  var now = 1_000L

  val registry by lazy { SimulatorAppRegistry(dir.toFile(), clock = { now }, onLog = {}) }

  val host = FakeHost()

  // A fresh listing every sync, as each test adds releases between them; sharing has its own test.
  val sync by lazy {
    SimulatorReleaseSync(registry, host, onLog = {}, listingTtlMillis = 0, clock = { now })
  }

  fun tearDown() = sync.close()

  fun configure(
    phone: String? = "app-{version}.apk",
    watch: String? = null,
    versions: Int = 2,
    prereleases: Boolean = false,
  ) {
    assertTrue(
      registry.putConfig(
        "demo",
        SimulatorAppConfig(
          release =
            SimulatorReleaseSource("acme/app", phone, watch, versions, prereleases = prereleases),
        ),
      ) is SimulatorAppRegistry.Result.Ok,
    )
  }

  fun phone(marker: String) = SimulatorFixtures.phoneApk("com.example.$marker")

  /** Every APK fetched on its way in was installed or deleted: none is left staged. */
  fun assertNoStagedApks() =
    assertEquals(
      emptyList(),
      dir.resolve(".staging").toFile().listFiles().orEmpty().map { it.name },
    )
}

private class FakeHost : SimulatorReleaseHost {
  val releases = mutableListOf<SimulatorRelease>()
  val files = mutableMapOf<String, ByteArray>()
  val downloads = mutableListOf<String>()
  var down = false
  var onDownload: () -> Unit = {}

  /** An asset (`tag/name`) whose download breaks off after writing part of itself. */
  var breaksOff: String? = null

  fun release(
    tag: String,
    at: Long,
    prerelease: Boolean = false,
    digest: Boolean = true,
    vararg assets: Pair<String, ByteArray>,
  ) {
    releases.removeAll { it.tag == tag }
    releases +=
      SimulatorRelease(
        tag,
        at,
        prerelease,
        assets.map { (name, bytes) ->
          files["$tag/$name"] = bytes
          SimulatorRelease.Asset(name, bytes.size.toLong(), sha256(bytes).takeIf { digest })
        },
      )
  }

  val listed = mutableListOf<String>()

  override fun releases(repository: String): List<SimulatorRelease> {
    listed += repository
    if (down) throw IOException("GitHub answered 503")
    return releases.toList()
  }

  override fun download(
    repository: String,
    tag: String,
    asset: String,
    maxBytes: Long,
    target: File,
  ) {
    downloads += "$tag/$asset"
    onDownload().also { onDownload = {} }
    val bytes = files["$tag/$asset"] ?: throw IOException("no $asset in $tag")
    if (breaksOff == "$tag/$asset") {
      target.writeBytes(bytes.copyOf(bytes.size / 2))
      throw IOException("connection reset")
    }
    target.writeBytes(bytes)
  }
}

private fun sha256(bytes: ByteArray): String =
  MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
