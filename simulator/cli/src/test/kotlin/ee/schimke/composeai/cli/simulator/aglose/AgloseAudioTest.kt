package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.simulator.desktop.DesktopSound
import ee.schimke.composeai.cli.simulator.desktop.HostSpeaker
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.SourceDataLine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** The app's sound: [AgloseMixer], the `audio` command over it, and the shell's [DesktopSound]. */
val AgloseAudioTest by testSuite {
  test("a line of audiowatch is a chunk, another kind of line is none, and a broken one an error") {
    val pcm = tone(440, 48_000, 1, 480)
    val chunk = assertNotNull(AgloseAudio.chunk(line(12_000, 3, 48_000, 1, pcm)))
    assertEquals(listOf(3, 48_000, 1), listOf(chunk.track, chunk.rate, chunk.channels))
    assertEquals(12_000, chunk.presentedMicros)
    assertContentEquals(pcm, chunk.pcm)
    assertNull(AgloseAudio.chunk("ok audiowatch"))
    assertFailsWith<IOException> { AgloseAudio.chunk("u now 3 48000 1 AAAA") }
  }

  test("a mono track of another rate is heard at its own pitch on both sides") {
    val clock = Clock()
    val mixer = AgloseMixer(clock::micros)
    // One second in writes of 100 ms, whose times are off by a few ms as apksim's estimates are.
    val whole = tone(500, 22_050, 1, 22_050)
    for (i in 0 until 10) {
      val part = whole.copyOfRange(i * 4410, (i + 1) * 4410)
      val at = clock.now + 100_000L * (i + 1) + if (i % 2 == 0) 4_000 else 0
      mixer.offer(AgloseMixer.Chunk(1, 22_050, 1, at, part))
    }
    val heard = played(mixer, clock, 1500)
    assertTrue(heard.indices.step(2).all { heard[it] == heard[it + 1] })
    val left = heard.filterIndexed { i, _ -> i % 2 == 0 }
    val loud = left.dropWhile { abs(it.toInt()) < 100 }.dropLastWhile { abs(it.toInt()) < 100 }
    assertTrue(loud.size in 47_000..48_100, "${loud.size} frames")
    val crossings = loud.zipWithNext().count { (a, b) -> a < 0 && b >= 0 }
    assertTrue(crossings in 495..501, "$crossings Hz")
    // No seam between two writes: a sine of this pitch never moves further than this in a sample.
    assertTrue(loud.zipWithNext().maxOf { (a, b) -> abs(a - b) } < 700)
  }

  test("two tracks are added up and never wrap around") {
    val clock = Clock()
    val mixer = AgloseMixer(clock::micros)
    val loud = constant(20_000, 4_800)
    for (track in 1..2) {
      mixer.offer(AgloseMixer.Chunk(track, 48_000, 2, clock.now + 50_000, loud))
    }
    assertEquals(setOf(1, 2), mixer.tracks().map { it.track }.toSet())
    assertEquals(Short.MAX_VALUE, played(mixer, clock, 300).max())
  }

  test("what a track queued before a seek is not heard after it") {
    val clock = Clock()
    val mixer = AgloseMixer(clock::micros)
    mixer.offer(AgloseMixer.Chunk(1, 48_000, 2, clock.now, constant(1_000, 48_000)))
    clock.now += 200_000
    val before = played(mixer, clock, 0)
    mixer.offer(AgloseMixer.Chunk(1, 48_000, 2, clock.now, constant(2_000, 4_800)))
    val after = played(mixer, clock, 1_000)
    assertEquals(1_000, before.max())
    assertEquals(9_600, after.count { it.toInt() == 2_000 })
    // 60 ms of the old sound were still due.
    assertTrue(after.count { it.toInt() == 1_000 } <= 2 * 3_840)
  }

  test("nothing is made while nothing plays") {
    val clock = Clock()
    val mixer = AgloseMixer(clock::micros)
    assertEquals(0, played(mixer, clock, 2_000).size)
    assertEquals(false, mixer.playing)
    assertEquals(0L, mixer.seq)
  }

  test("a sound that comes after nobody listened for minutes is heard") {
    val clock = Clock()
    val mixer = AgloseMixer(clock::micros)
    for (sound in 1..2) {
      clock.now += 180_000_000
      // The write is here before the mix is asked for again.
      mixer.offer(AgloseMixer.Chunk(1, 48_000, 2, clock.now, constant(3_000, 4_800)))
      assertEquals(9_600, played(mixer, clock, 1_000).count { it.toInt() == 3_000 }, "$sound")
    }
  }

  test("a recording keeps the time between two sounds, and before the first") {
    val clock = Clock()
    val app = SoundApp()
    val dir = Files.createTempDirectory("audio").toFile()
    val file = File(dir, "sound.wav")
    val audio = AgloseAudio(micros = clock::micros) { app }
    audio.ask("""{"cmd":"audio","record":"${file.path}"}""")
    val from = clock.now
    val starts = listOf(1_000_000L, 4_000_000L)
    for ((i, start) in starts.withIndex()) {
      clock.now = from + start
      app.heard!!(AgloseMixer.Chunk(1, 48_000, 2, clock.now, constant(9_000, 4_800)))
      clock.now += 500_000
      // The sound and the 300 ms after it.
      eventually("sound $i is written") { file.length() >= 44 + (start + 300_000) * 192 / 1_000 }
    }
    audio.ask("""{"cmd":"audio","record":null}""")
    val heard = shorts(file.readBytes().drop(44).toByteArray())
    val loud = heard.indices.filter { it % 2 == 0 && heard[it].toInt() == 9_000 }.map { it / 2 }
    assertEquals(9_600, loud.size)
    // The file starts with what was due when it was asked for: 60 ms before then.
    assertEquals(listOf(50_880, 194_880), listOf(loud.first(), loud[4_800]))
    audio.close()
    dir.deleteRecursively()
  }

  test("a viewer pulls the samples after those it has") {
    val clock = Clock()
    val app = SoundApp()
    val audio = AgloseAudio(micros = clock::micros) { app }
    val first = audio.ask("""{"cmd":"audio","pull":true,"sinceSeq":-1,"pcm":true}""")
    assertNull(first["pcmBase64"])
    app.heard!!(AgloseMixer.Chunk(1, 48_000, 2, clock.now, constant(9_000, 4_800)))
    clock.now += 170_000
    var seq = first.number("seq")
    val pcm = ByteArrayOutputStream()
    eventually("the samples") {
      val next = audio.ask("""{"cmd":"audio","pull":true,"sinceSeq":$seq,"pcm":true}""")
      next["pcmBase64"]?.let {
        pcm.write(Base64.getDecoder().decode((it as JsonPrimitive).content))
      }
      seq = next.number("seq")
      shorts(pcm.toByteArray()).count { it.toInt() == 9_000 } == 9_600
    }
    audio.close()
    eventually("it hangs up") { app.heard == null }
  }

  test("a recording is a WAV file of what was played") {
    val clock = Clock()
    val app = SoundApp()
    val dir = Files.createTempDirectory("audio").toFile()
    val file = File(dir, "a/sound.wav")
    val audio = AgloseAudio(micros = clock::micros) { app }
    assertEquals(
      file.path,
      audio.ask("""{"cmd":"audio","record":"${file.path}"}""").text("recording"),
    )
    app.heard!!(AgloseMixer.Chunk(1, 48_000, 2, clock.now, constant(9_000, 4_800)))
    clock.now += 200_000
    eventually("it is written") { file.length() >= 44 + 4_800 * 4 }
    val done = audio.ask("""{"cmd":"audio","record":null}""")
    assertEquals(file.path, done["recorded"]!!.jsonObject.text("path"))
    javax.sound.sampled.AudioSystem.getAudioInputStream(file).use {
      assertEquals(48_000f, it.format.sampleRate)
      assertEquals(2, it.format.channels)
      assertEquals(9_600, shorts(it.readAllBytes()).count { s -> s.toInt() == 9_000 })
    }
    audio.close()
    dir.deleteRecursively()
  }

  test("mute reaches the shell that plays, and only when it is asked for") {
    val audio = AgloseAudio(AgloseAudio.SHELL) { SoundApp() }
    fun muted() = audio.ask("""{"cmd":"audio","pull":true,"sinceSeq":0}""").text("muted")
    assertEquals("false", muted())
    val status = audio.ask("""{"cmd":"audio","mute":true}""")
    assertEquals(listOf("host", "true"), listOf(status.text("mode"), status.text("muted")))
    assertEquals("true", muted())
    audio.ask("""{"cmd":"audio","mute":false}""")
    assertEquals("false", muted())
    audio.close()
  }

  test("an app that starts again on a Mac is still muted") {
    val app = SoundApp()
    val audio = AgloseAudio(AgloseAudio.HOST, native = true) { app }
    audio.started()
    assertEquals(emptyList(), app.sent)
    audio.ask("""{"cmd":"audio","mute":true}""")
    audio.started()
    assertEquals(listOf("audio mute", "audio mute"), app.sent)
    audio.close()
  }

  test("a launch without sound refuses the command by the option's name") {
    val audio = AgloseAudio(AgloseAudio.NONE) { SoundApp() }
    val why = assertFailsWith<IllegalStateException> { audio.ask("""{"cmd":"audio"}""") }
    assertTrue("--audio none" in why.message!!)
  }

  test("only a Mac's apksim is told of the speakers, and none is silence everywhere") {
    assertEquals(emptyList(), AgloseAudio.options(AgloseAudio.MUTE, native = false))
    assertEquals(listOf("--audio", "mute"), AgloseAudio.options(AgloseAudio.MUTE, native = true))
    assertEquals(emptyList(), AgloseAudio.options(AgloseAudio.HOST, native = true))
    for (native in listOf(true, false)) {
      assertEquals(listOf("--audio", "off"), AgloseAudio.options(AgloseAudio.NONE, native))
    }
  }

  test("the shell plays what it pulls, each block once, until it closes") {
    val line = Line()
    val asked = CopyOnWriteArrayList<Long>()
    val sound =
      DesktopSound(
        send = { request ->
          val since = request.number("sinceSeq")
          asked += since
          val seq = if (since < 0) 7 else minOf(since + 1, 9)
          CompletableFuture.completedFuture(
            buildJsonObject {
              put("seq", seq)
              put("muted", seq == 8L)
              put("sampleRate", 48_000)
              put("channels", 2)
              if (since >= 0 && seq > since) {
                put("pcmBase64", Base64.getEncoder().encodeToString(ByteArray(4) { seq.toByte() }))
              }
            },
          )
        },
        log = {},
        speaker = { rate, channels -> HostSpeaker(rate, channels) { _, _ -> line.proxy } },
      )
    sound.start()
    eventually("the block that is not muted plays") { line.played.size() == 4 }
    eventually("it goes on asking") { asked.count { it == 9L } > 1 }
    sound.close()
    assertContentEquals(byteArrayOf(9, 9, 9, 9), line.played.toByteArray())
    eventually("the line is closed") { line.closed }
  }

  test("a computer without speakers is said once and the app goes on") {
    val said = CopyOnWriteArrayList<String>()
    val sound =
      DesktopSound(
        send = {
          CompletableFuture.completedFuture(
            Json.parseToJsonElement(
                """{"seq":${it.number("sinceSeq") + 1},"sampleRate":48000,"channels":2,"pcmBase64":"AAAA"}""",
              )
              .jsonObject,
          )
        },
        log = said::add,
        speaker = { rate, channels ->
          HostSpeaker(rate, channels) { _, _ -> throw LineUnavailableException("none here") }
        },
      )
    sound.start()
    eventually("it says so") { said.isNotEmpty() }
    Thread.sleep(150)
    assertEquals(1, said.size)
    assertTrue("none here" in said.single())
    sound.close()
  }
}

private class Clock {
  @Volatile var now = 1_000_000_000_000L

  fun micros() = now
}

private class SoundApp : AgloseApp {
  @Volatile var heard: ((AgloseMixer.Chunk) -> Unit)? = null
  override val pid = 1L
  override val installed = null
  override val exit = CompletableFuture<AgloseApp.Exit>()

  override fun sound(heard: (AgloseMixer.Chunk) -> Unit): AutoCloseable {
    this.heard = heard
    return AutoCloseable { this.heard = null }
  }

  val sent = CopyOnWriteArrayList<String>()

  override fun command(line: String) = line.also { sent += it }

  override fun shell(command: List<String>) = error("$command")

  override fun info() = error("info")

  override fun screenshot() = error("screenshot")

  override fun frames() = error("frames")

  override fun close() {}
}

/** A line of the computer's speakers that keeps what it is given. */
private class Line {
  val played = ByteArrayOutputStream()
  @Volatile var closed = false
  val proxy =
    Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SourceDataLine::class.java)) {
      _,
      method,
      args ->
      when (method.name) {
        "write" -> (args[2] as Int).also { played.write(args[0] as ByteArray, args[1] as Int, it) }
        "close" -> null.also { closed = true }
        else -> null
      }
    } as SourceDataLine
}

private fun AgloseAudio.ask(request: String) = handle(Json.parseToJsonElement(request).jsonObject)

private fun JsonObject.text(field: String) = (get(field) as JsonPrimitive).content

private fun JsonObject.number(field: String) = text(field).toLong()

/** Moves [clock] on by [ms], 10 ms at a time, and gives all that was mixed. */
private fun played(mixer: AgloseMixer, clock: Clock, ms: Int): List<Short> {
  val all = ArrayList<Short>()
  mixer.advance().forEach { block -> all += block.samples.toList() }
  repeat(ms / 10) {
    clock.now += 10_000
    mixer.advance().forEach { block -> all += block.samples.toList() }
  }
  return all
}

private fun tone(pitch: Int, rate: Int, channels: Int, frames: Int): ByteArray =
  bytes(frames * channels) {
    (10_000 * sin(2 * PI * pitch * (it / channels) / rate)).toInt()
  }

private fun constant(level: Int, frames: Int) = bytes(frames * 2) { level }

private fun bytes(samples: Int, at: (Int) -> Int): ByteArray =
  ByteBuffer.allocate(samples * 2)
    .order(ByteOrder.LITTLE_ENDIAN)
    .also { out -> repeat(samples) { out.putShort(at(it).toShort()) } }
    .array()

private fun shorts(pcm: ByteArray): ShortArray =
  ShortArray(pcm.size / 2).also {
    ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)
  }

private fun line(at: Long, track: Int, rate: Int, channels: Int, pcm: ByteArray) =
  "u $at $track $rate $channels ${Base64.getEncoder().encodeToString(pcm)}"

private fun eventually(what: String, done: () -> Boolean) {
  val until = System.nanoTime() + 5_000_000_000
  while (!done()) {
    check(System.nanoTime() < until) { "not in time: $what" }
    Thread.sleep(10)
  }
}
