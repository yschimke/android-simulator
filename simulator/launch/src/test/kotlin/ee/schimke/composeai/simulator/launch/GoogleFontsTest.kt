package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.io.IOException
import java.net.URI
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.rules.TemporaryFolder

/** [GoogleFonts]: what a simulator's `font` event asks for, and how the cache is filled. */
val GoogleFontsTest by testSuite {
  testFixture { GoogleFontsFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("a font event names a file by its hash or a family at a weight") {
        val gstatic =
          assertIs<GoogleFonts.Request.Gstatic>(
            GoogleFonts.request(event("""{"event":"font","source":"gstatic","sha256":"$sha"}""")),
          )
        assertEquals("gstatic/$sha.ttf", gstatic.key)
        val play =
          GoogleFonts.request(
            event(
              """{"event":"font","source":"play","family":"Open Sans","weight":700,"italic":true}""",
            ),
          )
        assertEquals("play/open-sans-700i.ttf", play?.key)
        assertEquals(
          "play/lato-400.ttf",
          GoogleFonts.request(event("""{"source":"play","family":"Lato"}"""))?.key,
        )
        // Nothing that could name a path, a URL or another host.
        for (bad in
          listOf(
            """{"source":"gstatic","sha256":"../../etc"}""",
            """{"source":"play","family":"../x"}""",
            """{"source":"play","family":"Lato&x=1"}""",
            """{"source":"play","family":"Lato","weight":5000}""",
            """{"source":"other"}""",
          )) {
          assertNull(GoogleFonts.request(event(bad)), bad)
        }
        assertFalse(fonts(emptyMap()).onEvent(event("""{"event":"foreground"}""")))
      }

      test("a google_fonts file is kept only when it matches its hash") {
        val url = "https://fonts.gstatic.com/s/a/$sha.ttf"
        fonts(mapOf(url to font)).fill(GoogleFonts.Request.Gstatic(sha))
        assertContentEquals(font, File(tmp.root, "gstatic/$sha.ttf").readBytes())

        // Named by a later request, once: what a Flutter app is seeded with.
        fonts(emptyMap()).fill(GoogleFonts.Request.Gstatic(sha, "Lobster_regular"))
        fonts(emptyMap()).fill(GoogleFonts.Request.Gstatic(sha, "Other_regular"))
        assertEquals("Lobster_regular", File(tmp.root, "gstatic/$sha.name").readText())
        assertEquals(1, asked.size, "kept: not fetched again")
        assertNull(
          GoogleFonts.request(
              event("""{"source":"gstatic","sha256":"$sha","name":"../x_regular"}"""),
            )
            .let { (it as? GoogleFonts.Request.Gstatic)?.name },
          "a name that could be a path is dropped",
        )

        val other = "0".repeat(64)
        fonts(mapOf("https://fonts.gstatic.com/s/a/$other.ttf" to font))
          .fill(GoogleFonts.Request.Gstatic(other))
        assertFalse(File(tmp.root, "gstatic/$other.ttf").exists(), "a file under another hash")
        assertTrue(File(tmp.root, "gstatic/$other.ttf.missing").isFile)
      }

      test("a Play services font comes from the CSS API's TrueType URL") {
        val ttf = "https://fonts.gstatic.com/s/opensans/v44/abc.ttf"
        val css = """@font-face { font-family: 'Open Sans'; src: url($ttf) format('truetype'); }"""
        val fonts =
          fonts(
            mapOf(
              "https://fonts.googleapis.com/css2?family=Open+Sans:ital,wght@1,700" to
                css.toByteArray(),
              ttf to font,
            ),
          )
        fonts.fill(GoogleFonts.Request.Play("Open Sans", 700, italic = true))
        assertContentEquals(font, File(tmp.root, "play/open-sans-700i.ttf").readBytes())
        // Kept: asked once.
        fonts.fill(GoogleFonts.Request.Play("Open Sans", 700, italic = true))
        assertEquals(2, asked.size)
      }

      test("what is not a font, or is off Google Fonts, is not kept") {
        val css = { url: String -> "src: url($url) format('truetype');".toByteArray() }
        val api = "https://fonts.googleapis.com/css2?family=Lato:ital,wght@0,400"
        fonts(
            mapOf(
              api to css("https://fonts.gstatic.com/x.ttf"),
              "https://fonts.gstatic.com/x.ttf" to "<html>".toByteArray(),
            ),
          )
          .fill(GoogleFonts.Request.Play("Lato", 400, italic = false))
        assertFalse(File(tmp.root, "play/lato-400.ttf").exists(), "not a font file")
        File(tmp.root, "play/lato-400.ttf.missing").delete()
        asked.clear()
        fonts(mapOf(api to css("https://evil.example/x.ttf")))
          .fill(
            GoogleFonts.Request.Play("Lato", 400, italic = false),
          )
        assertEquals(listOf(URI(api)), asked, "another host is never fetched")
      }

      test("a missing font is not asked for again for a day, and a failed fetch is asked again") {
        val request = GoogleFonts.Request.Gstatic(sha)
        fonts(emptyMap(), now = 1_000_000).fill(request)
        assertEquals(1, asked.size)
        fonts(emptyMap(), now = 2_000_000).fill(request)
        assertEquals(1, asked.size, "known missing")
        fonts(emptyMap(), now = 1_000_000 + GoogleFonts.MISSING_FOR_MILLIS + 1).fill(request)
        assertEquals(2, asked.size, "a day later")

        val offline =
          GoogleFonts(tmp.newFolder("offline"), fetch = { throw IOException("offline") })
        offline.fill(request)
        assertFalse(File(offline.dir, "gstatic/$sha.ttf.missing").exists(), "not marked: try again")
      }
    }
}

private class GoogleFontsFixture {
  val tmp = TemporaryFolder().apply { create() }

  val font = byteArrayOf(0, 1, 0, 0) + ByteArray(60) { it.toByte() }

  val sha = GoogleFonts.sha256(font)

  val asked = mutableListOf<URI>()

  fun fonts(answers: Map<String, ByteArray>, now: Long = 1_000_000): GoogleFonts =
    GoogleFonts(
      tmp.root,
      fetch = { uri ->
        asked += uri
        answers[uri.toString()]
      },
      clock = { now },
    )

  fun event(json: String) = Json.parseToJsonElement(json).jsonObject
}
