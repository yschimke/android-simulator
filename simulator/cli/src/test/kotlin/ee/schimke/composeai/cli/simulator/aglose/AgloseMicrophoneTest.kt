package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** The `microphone` command and its events over apksim's `micwatch`. */
val AgloseMicrophoneTest by testSuite {
  test("an app that records is one event, and one that it stopped once it stays stopped") {
    val device = Device(closeMs = 300)
    device.record(true)
    assertEquals("open", device.event())
    device.record(false)
    device.record(true)
    assertNull(device.event(600), "stopped and started again")
    device.record(false)
    assertEquals("closed", device.event())
  }

  test("a tone is made only while an app records, without a gap") {
    val device = Device()
    assertEquals("tone", device.ask("""{"tone":440}""").string("source"))
    assertNull(device.next(300))
    device.record(true)
    val pieces = List(3) { assertNotNull(device.next()) }
    assertTrue(pieces.all { it.rate == 48_000 && it.samples.size == 4_800 })
    val sound = pieces.flatMap { it.samples.toList() }
    val crossings = sound.zipWithNext().count { (a, b) -> a < 0 && b >= 0 }
    assertTrue(crossings in 131..133, "$crossings in 0.3 s")
    assertTrue(sound.zipWithNext().maxOf { (a, b) -> kotlin.math.abs(a - b) } < 1_000)
    device.record(false)
    assertTrue(device.untilEnd())
    assertNull(device.next(300))
  }

  test("a file is heard over and over, or once") {
    val file = File.createTempFile("microphone", ".wav").apply { deleteOnExit() }
    val device = Device(decode = { ShortArray(2_400) { 7 } + ShortArray(2_400) { 9 } })
    device.record(true)
    val looped = device.ask("""{"audio":"$file"}""")
    assertEquals(
      "$file 100 true",
      listOf("source", "durationMs", "loop").joinToString(" ") { looped[it].toString().trim('"') },
    )
    repeat(3) {
      assertEquals(setOf<Short>(7, 9), assertNotNull(device.next()).samples.toSet())
    }
    device.ask("""{"audio":"$file","loop":false}""")
    val once = List(5) { assertNotNull(device.next()).samples.toList() }.flatten()
    assertEquals(List<Short>(480) { 0 }, once.takeLast(480))
    assertEquals("silence", device.ask("""{"audio":null}""").string("source"))
    assertTrue(device.untilEnd())
    assertContains(
      assertFailsWith<IllegalArgumentException> { device.ask("""{"audio":"/no/such.wav"}""") }
        .message!!,
      "no such file",
    )
  }

  test("a person's own microphone is heard instead of the tone, which comes back after it") {
    val device = Device()
    device.ask("""{"tone":1000}""")
    device.record(true)
    assertNotNull(device.next())
    val own = Base64.getEncoder().encodeToString(byteArrayOf(1, 0, 2, 0))
    val answer = device.ask("""{"samples":{"base64":"$own"},"rate":16000}""")
    assertEquals("""{"source":"live","inUse":true}""", answer.toString())
    val sent = generateSequence { device.next() }.first { it.rate == 16_000 }
    assertEquals(listOf<Short>(1, 2), sent.samples.toList())
    assertNull(device.next(300), "the tone went on")
    assertEquals("live", device.ask("{}").string("source"))
    assertEquals("tone", device.ask("""{"live":false}""").string("source"))
    assertEquals(48_000, assertNotNull(device.next()).rate)
    assertFailsWith<IllegalArgumentException> { device.ask("""{"samples":"$own"}""") }
    assertFailsWith<IllegalArgumentException> {
      device.ask("""{"samples":{"base64":"$own"},"rate":10}""")
    }
  }

  test("an app started again has it too, and the one before no longer counts") {
    val device = Device()
    device.record(true)
    assertEquals("open", device.event())
    val before = device.recording
    device.microphone.started()
    assertEquals("closed", device.event())
    before(true)
    assertNull(device.event(300))
    device.record(true)
    assertEquals("open", device.event())
  }

  test("an apksim without one says so") {
    val device = Device(present = false)
    assertContains(
      assertFailsWith<IllegalStateException> { device.ask("{}") }.message!!,
      "has none",
    )
  }
}

/** A microphone started on an app whose recording the test says, and what that app is sent. */
private class Device(
  present: Boolean = true,
  closeMs: Long = 50,
  decode: (File) -> ShortArray = { error("no file") },
) {
  class Piece(val rate: Int, val samples: ShortArray)

  private val events = LinkedBlockingQueue<JsonObject>()
  /** An empty one is `end`. */
  private val sent = LinkedBlockingQueue<Piece>()
  @Volatile lateinit var recording: (Boolean) -> Unit

  private val app =
    object : AgloseApp by unused() {
      override fun microphone(recording: (Boolean) -> Unit): AgloseMicrophone.Line {
        this@Device.recording = recording
        return object : AgloseMicrophone.Line {
          override fun send(rate: Int, pcm: ByteArray) {
            val samples = ShortArray(pcm.size / 2)
            ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
            sent += Piece(rate, samples)
          }

          override fun end() {
            sent += Piece(0, ShortArray(0))
          }

          override fun close() {}
        }
      }
    }

  val microphone =
    AgloseMicrophone(present, { events += it }, decode, closeMs) { app }.also { it.started() }

  fun record(on: Boolean) = recording(on)

  fun ask(fields: String) = microphone.handle(Json.parseToJsonElement(fields).jsonObject)

  fun event(ms: Long = 5_000): String? = events.poll(ms, TimeUnit.MILLISECONDS)?.string("state")

  /** The next sound sent. */
  fun next(ms: Long = 5_000): Piece? {
    while (true) {
      val piece = sent.poll(ms, TimeUnit.MILLISECONDS) ?: return null
      if (piece.rate != 0) return piece
    }
  }

  fun untilEnd(): Boolean = generateSequence { sent.poll(5, TimeUnit.SECONDS) }.any { it.rate == 0 }

  private companion object {
    fun unused() =
      Proxy.newProxyInstance(Device::class.java.classLoader, arrayOf(AgloseApp::class.java)) {
        _,
        m,
        _ ->
        error("${m.name} is not used here")
      } as AgloseApp
  }
}
