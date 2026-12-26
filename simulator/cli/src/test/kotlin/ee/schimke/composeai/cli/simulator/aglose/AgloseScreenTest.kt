package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.desktop.ScreenRecording
import ee.schimke.composeai.simulator.video.ScreenVideo
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test

/** [AgloseScreen] over an app whose screen is one color. */
class AgloseScreenTest {
  private var color = RED
  private var captures = 0
  private var opened = 0
  @Volatile private var closed = 0
  private var streams = true

  private inner class FakeApp : AgloseApp {
    override fun command(line: String) = "ok"

    override fun shell(command: List<String>) = "ok"

    override fun info() = throw UnsupportedOperationException()

    override fun screenshot(): ByteArray {
      captures++
      val image = BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB)
      for (y in 0 until H) for (x in 0 until W) image.setRGB(x, y, color)
      return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    override fun frames(): AgloseFrames {
      if (!streams) throw IOException("the app is starting")
      opened++
      return object : AgloseFrames {
        private var given: Int? = null

        override fun next(timeoutMs: Long): AgloseFrames.Frame? {
          if (given == color) return null
          given = color
          return AgloseFrames.Frame(W, H, 0) { it.fill(color, 0, W * H) }
        }

        override fun close() {
          closed++
        }
      }
    }

    override val pid = 1L
    override val exit = CompletableFuture<AgloseApp.Exit>()

    override fun close() {}
  }

  private val app = FakeApp()
  private var screen = AgloseScreen(ffmpeg = { throw IOException("none") })

  @After fun close() = screen.close()

  private fun ask(fields: String = "", on: AgloseApp? = app, named: String? = null): JsonObject =
    screen.answer(
      Json.parseToJsonElement("""{"cmd":"screenshot"$fields}""").jsonObject,
      named,
      0,
      on,
      app::screenshot,
    )

  private fun image(reply: JsonObject): BufferedImage =
    ImageIO.read(ByteArrayInputStream(Base64.getDecoder().decode(reply.string("data"))))

  @Test
  fun `a plain one is a PNG and opens no stream`() {
    val reply = ask()
    assertEquals("png", reply.string("codec"))
    assertEquals(reply.string("data"), reply.string("png"))
    assertEquals(RED, image(reply).getRGB(3, 3))
    assertEquals(0, opened)
  }

  @Test
  fun `a viewer's come from the live frames, whose digest is the PNG's too`() {
    val png = ask()
    val still = ask(""","format":"jpeg","ifNoneMatch":"${png.string("digest")}"""")
    assertEquals(true, still.boolean("unchanged"))
    assertNull(still.string("data"))
    color = BLUE
    val moved = ask(""","format":"jpeg","quality":90,"ifNoneMatch":"${png.string("digest")}"""")
    assertEquals("jpeg", moved.string("codec"))
    assertEquals(W, image(moved).width)
    assertNotEquals(png.string("digest"), moved.string("digest"))
    assertEquals(1, captures, "the PNG's alone")
    assertEquals(1, opened)
    // Lossless again, and only when it is another picture.
    val same = ask(""","ifNoneMatch":"${moved.string("digest")}"""")
    assertEquals(true, same.boolean("unchanged"))
    assertEquals(BLUE, image(ask(""","ifNoneMatch":"${png.string("digest")}"""")).getRGB(3, 3))
  }

  @Test
  fun `without an encoder a video's is a JPEG`() {
    assertEquals("jpeg", ask(""","format":"h264","key":true""").string("codec"))
  }

  @Test
  fun `video is one key unit and then the changes`() {
    val exe = ScreenRecording.ffmpeg
    assumeTrue("ffmpeg with libx264", exe != null)
    screen =
      AgloseScreen(
        ffmpeg =
          ScreenVideo.Ffmpeg {
            ProcessBuilder(listOf(exe!!) + it)
              .redirectError(ProcessBuilder.Redirect.DISCARD)
              .start()
          },
      )
    val first = ask(""","format":"h264","key":true""")
    assertEquals("h264", first.string("codec"))
    assertEquals(true, first.boolean("key"))
    color = BLUE
    val next = ask(""","format":"h264","ifNoneMatch":"${first.string("digest")}"""")
    assertEquals("h264", next.string("codec"))
    assertEquals(false, next.boolean("key"))
    // Another app's video is no part of this one: it starts by itself, and this one goes on.
    assertEquals(true, ask(""","format":"h264"""", named = "other").boolean("key"))
    color = RED
    assertEquals(false, ask(""","format":"h264"""").boolean("key"))
  }

  @Test
  fun `without live frames it takes pictures`() {
    streams = false
    assertEquals("jpeg", ask(""","format":"jpeg"""").string("codec"))
    assertEquals("jpeg", ask(""","format":"jpeg"""", on = null).string("codec"))
    assertEquals(2, captures)
  }

  @Test
  fun `another start of the app, and nobody asking, end the stream`() {
    screen = AgloseScreen(ffmpeg = { throw IOException("none") }, idleMs = 200)
    ask(""","format":"jpeg"""")
    ask(""","format":"jpeg"""", on = FakeApp())
    assertEquals(2, opened)
    assertEquals(1, closed)
    val until = System.nanoTime() + 10_000_000_000
    while (closed < 2 && System.nanoTime() < until) Thread.sleep(10)
    assertEquals(2, closed)
    ask(""","format":"jpeg"""")
    assertEquals(3, opened)
  }

  @Test
  fun `another format is refused by name`() {
    assertTrue(
      "webp" !in
        assertFailsWith<IllegalArgumentException> { ask(""","format":"webp"""") }.message!!,
    )
  }

  private companion object {
    const val W = 64
    const val H = 48
    const val RED = 0xFFFF0000.toInt()
    const val BLUE = 0xFF0000FF.toInt()
  }
}
