package ee.schimke.composeai.simulator.service

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** [GoogleFontFaces]: a family's faces in the host's cache, as a player's `fonts.json`. */
class GoogleFontFacesTest {
  private val dir: File = Files.createTempDirectory("fonts").toFile()

  private fun put(path: String, text: String = "font") =
    File(dir, path).apply {
      parentFile.mkdirs()
      writeText(text)
    }

  @Test
  fun `a family's faces are the files its apps were handed`() {
    put("play/open-sans-400.ttf")
    put("play/open-sans-700i.ttf")
    put("play/open-sans-condensed-400.ttf")
    put("play/lato-400.ttf")
    put("play/open-sans-400.ttf.missing")
    val sha = "a".repeat(64)
    put("gstatic/$sha.ttf")
    put("gstatic/$sha.name", "Open Sans_300italic")
    val fonts = GoogleFontFaces(dir)

    val manifest = Json.parseToJsonElement(fonts.manifest("Open Sans")!!).jsonObject
    val family = manifest["families"]!!.jsonArray.single().jsonObject
    assertEquals("open sans", family["name"]!!.jsonPrimitive.content)
    val faces =
      family["fonts"]!!.jsonArray.map {
        val face = it.jsonObject
        Triple(
          face["file"]!!.jsonPrimitive.content,
          face["weight"]!!.jsonPrimitive.int,
          face["style"]?.jsonPrimitive?.content,
        )
      }
    assertEquals(
      listOf(
        Triple("$sha.ttf", 300, "italic"),
        Triple("open-sans-400.ttf", 400, null),
        Triple("open-sans-700i.ttf", 700, "italic"),
      ),
      faces,
    )
    assertEquals(
      File(dir, "play/open-sans-700i.ttf"),
      fonts.file("open sans", "open-sans-700i.ttf"),
    )
  }

  @Test
  fun `only a family's own faces are served`() {
    put("play/lato-400.ttf")
    val fonts = GoogleFontFaces(dir)
    assertNull(fonts.file("open sans", "lato-400.ttf"))
    assertNull(fonts.file("lato", "../play/lato-400.ttf"))
    assertNull(fonts.manifest("../play"))
    assertNull(fonts.manifest("open sans"))
  }
}
