package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcplayer.editstream.RcRecordedInput
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecording
import java.io.File
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

val SimulatorSessionRecordingTest by testSuite {
  test("commands are input records") {
    fun inputs(command: String) = SimulatorSessionRecording.recordedInputs(json(command))
    assertEquals(
      listOf(RcRecordedInput.Pointer(RcRecordedInput.Pointer.MOVE, 0, 3f, 4f)),
      inputs("""{"cmd":"touch","action":"move","x":3,"y":4}"""),
    )
    val fingers = """"x":1,"y":2,"pointers":[{"id":0,"x":1,"y":2},{"id":1,"x":5,"y":6}]"""
    assertEquals(
      listOf(RcRecordedInput.Pointer(RcRecordedInput.Pointer.DOWN, 1, 5f, 6f)),
      inputs("""{"cmd":"touch","action":"pointerDown","pointerIndex":1,$fingers}"""),
    )
    assertEquals(
      listOf(
        RcRecordedInput.Pointer(RcRecordedInput.Pointer.MOVE, 0, 1f, 2f),
        RcRecordedInput.Pointer(RcRecordedInput.Pointer.MOVE, 1, 5f, 6f),
      ),
      inputs("""{"cmd":"touch","action":"move",$fingers}"""),
    )
    assertEquals(
      listOf(
        RcRecordedInput.Pointer(RcRecordedInput.Pointer.DOWN, 0, 1f, 2f),
        RcRecordedInput.Pointer(RcRecordedInput.Pointer.UP, 0, 5f, 6f),
      ),
      inputs("""{"cmd":"swipe","x1":1,"y1":2,"x2":5,"y2":6}"""),
    )
    assertEquals(
      listOf(RcRecordedInput.Key(down = true, 67), RcRecordedInput.Key(down = false, 67)),
      inputs("""{"cmd":"key","key":"DEL"}"""),
    )
    assertEquals(
      listOf(RcRecordedInput.Key(down = true, 4), RcRecordedInput.Key(down = false, 4)),
      inputs("""{"cmd":"back"}"""),
    )
    assertEquals(
      listOf(RcRecordedInput.Scroll(0f, 0f, 0f, -1f)),
      inputs("""{"cmd":"rotary","delta":-1}"""),
    )
    assertEquals(listOf(RcRecordedInput.Text("hi")), inputs("""{"cmd":"text","text":"hi"}"""))
    // Queries and settings are no input.
    assertEquals(emptyList(), inputs("""{"cmd":"hierarchy"}"""))
    assertEquals(emptyList(), inputs("""{"cmd":"touch","action":"hover","x":1,"y":1}"""))
  }

  /** The screens, the input (typed text withheld) and the scenario, read back from the file. */
  test("a recording reads back") {
    val dir = createTempDirectory("session-recording").toFile()
    val file = File(dir, "session.rcrec")
    var nanos = 0L
    val recording =
      SimulatorSessionRecording(
        "r1",
        file,
        SimulatorSessionRecording.meta("com.example", listOf(SimulatorDevice.PHONE)),
        clock = { nanos },
      )
    val display = SimulatorRemoteDisplay("/i/")
    val png = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
    val frames =
      ArrayDeque(listOf(frame(1, """"1":{"png":"$png","width":2,"height":2}"""), frame(2)))
    val read = { _: Boolean -> frames.removeFirst() }
    recording.version(
      SimulatorDevice.PHONE,
      assertNotNull(display.document(read)),
      display.imagesByUrl(),
    )
    nanos = 10_000_000
    recording.command(SimulatorDevice.PHONE, json("""{"cmd":"tap","x":5,"y":5}"""))
    recording.command(SimulatorDevice.PHONE, json("""{"cmd":"text","text":"secret"}"""))
    nanos = 20_000_000
    recording.finish("login", "name: login\nsteps: []\n", "prefs: {}\n")

    val read2 = RcStreamRecording.read(file.readBytes())
    assertTrue(read2.complete)
    assertEquals("com.example", read2.meta["title"])
    val track = read2.tracks.single()
    assertEquals("phone", track.meta["title"])
    assertNotNull(track.versionAt(0))
    assertEquals(
      listOf(
        RcRecordedInput.Pointer(RcRecordedInput.Pointer.DOWN, 0, 5f, 5f),
        RcRecordedInput.Pointer(RcRecordedInput.Pointer.UP, 0, 5f, 5f),
        RcRecordedInput.Text(null, 6),
      ),
      track.inputs.map { it.value },
    )
    assertTrue(track.inputs.all { it.micros == 10_000L })
    val image = read2.assets.keys.single { it.startsWith("/i/") }
    assertEquals(listOf<Byte>(1, 2, 3), read2.assets.getValue(image).content.toList())
    assertEquals(
      "name: login\nsteps: []\n",
      read2.assets
        .getValue(SimulatorSessionRecording.SCENARIO_PREFIX + "login.yaml")
        .content
        .decodeToString(),
    )
    assertTrue(SimulatorSessionRecording.STATE_PREFIX + "login.state.yaml" in read2.assets)
    dir.deleteRecursively()
  }
}

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private fun frame(seq: Int, images: String = ""): JsonObject =
  json(
    """{"format":"displaylist/1","width":10,"height":10,"stream":1,"seq":$seq,
      "images":{$images},"ops":[["image",1,null,[0,0,2,2],null]]}""",
  )
