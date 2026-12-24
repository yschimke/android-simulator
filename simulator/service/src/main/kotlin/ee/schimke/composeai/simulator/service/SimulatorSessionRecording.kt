package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.rcplayer.editstream.RcRecordedInput
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecorder
import ee.schimke.composeai.rcplayer.editstream.RcStreamRecordingFormat
import java.io.File
import java.io.OutputStream
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * A session recorded while a viewer records a scenario (the page's Record): each device's screen as
 * an `.rcrec` track (rc-players' `RC_STREAM_RECORDING.md`), with the images its documents name, and
 * what the viewer did to it as input records. When it stops, the scenario recorded beside it goes
 * in as assets ([SCENARIO_PREFIX] and its file name, `<name>.yaml`, and [STATE_PREFIX] and the
 * `<name>.state.yaml` it starts from when there is one), so `--scenario` replays the file with the
 * scenario's selectors rather than the recorded coordinates.
 *
 * The screen comes from the device's [SimulatorRemoteDisplay], as Remote Compose documents: a
 * version each time the device draws a new frame. Typed text is withheld from the input records, as
 * a recording keeps it by default; the scenario, which needs it to replay, keeps it.
 *
 * Thread-safe: the socket's frame loop and command loop both call it.
 */
internal class SimulatorSessionRecording(
  val id: String,
  val file: File,
  meta: Map<String, String>,
  private val clock: () -> Long = System::nanoTime,
) {
  private val out: OutputStream = file.outputStream().buffered()
  private val recorder = RcStreamRecorder(sink = { out.write(it) }, meta = meta)
  private val start = clock()
  private val tracks = LinkedHashMap<SimulatorDevice, RcStreamRecorder.Track>()
  private var finished = false

  /** Microseconds since the recording started. */
  private fun now(): Long = (clock() - start) / 1_000

  /**
   * [device]'s screen is [document] now, its images (by URL) among [images]: each new one goes in
   * before the version that names it.
   */
  @Synchronized
  fun version(device: SimulatorDevice, document: ByteArray, images: Map<String, ByteArray>) {
    if (finished) return
    val micros = now()
    for ((url, png) in images) recorder.asset(micros, url, "image/png", png)
    track(device, micros).version(micros, document)
  }

  /** The viewer sent [command] to [device], and the device took it. */
  @Synchronized
  fun command(device: SimulatorDevice, command: JsonObject) {
    if (finished) return
    val inputs = recordedInputs(command)
    if (inputs.isEmpty()) return
    val micros = now()
    val track = track(device, micros)
    for (input in inputs) track.input(micros, input)
  }

  /**
   * Ends the recording, with the scenario recorded beside it ([scenarioYaml], and the [stateYaml]
   * it names as `<name>.state.yaml`) for `--scenario` to replay. The file is whole after this.
   */
  @Synchronized
  fun finish(name: String, scenarioYaml: String?, stateYaml: String?) {
    if (finished) return
    val micros = now()
    fun keep(url: String, yaml: String) =
      recorder.asset(micros, url, "application/yaml", yaml.encodeToByteArray())
    scenarioYaml?.let { keep("$SCENARIO_PREFIX$name.yaml", it) }
    stateYaml?.let { keep("$STATE_PREFIX$name.state.yaml", it) }
    recorder.finish(micros)
    finished = true
    out.close()
  }

  /** Stops without finishing (the session ended): the file plays to its last whole record. */
  @Synchronized
  fun abandon() {
    if (finished) return
    finished = true
    runCatching { out.close() }
  }

  private fun track(device: SimulatorDevice, micros: Long): RcStreamRecorder.Track =
    tracks.getOrPut(device) {
      recorder.track(micros, mapOf(RcStreamRecordingFormat.META_TITLE to device.id))
    }

  companion object {
    /**
     * The scenario recorded beside a recording: an asset named by this and its file name, which
     * `--scenario` unpacks and replays.
     */
    const val SCENARIO_PREFIX: String = "android-simulator:scenario/"

    /** The `--state` the scenario starts from, unpacked beside it under its file name. */
    const val STATE_PREFIX: String = "android-simulator:state/"

    /** Android's `KeyEvent` codes for the keys the viewer sends by name. */
    private val KEY_CODES =
      mapOf(
        "BACK" to 4,
        "HOME" to 3,
        "DPAD_UP" to 19,
        "DPAD_DOWN" to 20,
        "DPAD_LEFT" to 21,
        "DPAD_RIGHT" to 22,
        "DPAD_CENTER" to 23,
        "TAB" to 61,
        "ENTER" to 66,
        "DEL" to 67,
        "PAGE_UP" to 92,
        "PAGE_DOWN" to 93,
        "FORWARD_DEL" to 112,
        "MOVE_HOME" to 122,
        "MOVE_END" to 123,
      )

    /**
     * What a viewer's [command] did, as input records: a pointer's `touch`, a `tap`, `longPress` or
     * `swipe` as its down and up, a `scroll` or watch `rotary`, a `key` or `back` as its down and
     * up, and `text`. Other commands (queries, settings) are no input.
     */
    fun recordedInputs(command: JsonObject): List<RcRecordedInput> {
      fun number(name: String): Float? = (command[name] as? JsonPrimitive)?.doubleOrNull?.toFloat()
      fun pointer(action: Int, x: Float, y: Float) = RcRecordedInput.Pointer(action, 0, x, y)
      fun key(code: Int) =
        listOf(RcRecordedInput.Key(down = true, code), RcRecordedInput.Key(down = false, code))
      return when ((command["cmd"] as? JsonPrimitive)?.contentOrNull) {
        "touch" -> {
          (command["pointers"] as? JsonArray)?.let {
            return fingers(it.filterIsInstance<JsonObject>(), command)
          }
          val x = number("x") ?: return emptyList()
          val y = number("y") ?: return emptyList()
          val action =
            when ((command["action"] as? JsonPrimitive)?.contentOrNull) {
              "down" -> RcRecordedInput.Pointer.DOWN
              "move" -> RcRecordedInput.Pointer.MOVE
              "up" -> RcRecordedInput.Pointer.UP
              "cancel" -> RcRecordedInput.Pointer.CANCEL
              else -> return emptyList()
            }
          listOf(pointer(action, x, y))
        }
        "tap",
        "longPress" -> {
          val x = number("x") ?: return emptyList()
          val y = number("y") ?: return emptyList()
          listOf(
            pointer(RcRecordedInput.Pointer.DOWN, x, y),
            pointer(RcRecordedInput.Pointer.UP, x, y),
          )
        }
        "swipe" -> {
          val x1 = number("x1") ?: return emptyList()
          val y1 = number("y1") ?: return emptyList()
          val x2 = number("x2") ?: return emptyList()
          val y2 = number("y2") ?: return emptyList()
          listOf(
            pointer(RcRecordedInput.Pointer.DOWN, x1, y1),
            pointer(RcRecordedInput.Pointer.UP, x2, y2),
          )
        }
        "scroll" ->
          listOf(
            RcRecordedInput.Scroll(
              number("x") ?: 0f,
              number("y") ?: 0f,
              number("hscroll") ?: 0f,
              number("vscroll") ?: 0f,
            ),
          )
        "rotary" ->
          listOf(RcRecordedInput.Scroll(0f, 0f, 0f, number("delta") ?: return emptyList()))
        "back" -> key(KEY_CODES.getValue("BACK"))
        "key" -> {
          val name = (command["key"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
          key(KEY_CODES[name] ?: name.toIntOrNull() ?: return emptyList())
        }
        "text" ->
          (command["text"] as? JsonPrimitive)?.contentOrNull?.let {
            listOf(RcRecordedInput.Text(it))
          } ?: emptyList()
        else -> emptyList()
      }
    }

    /** Several fingers' [command]: every one of its [pointers] that moved, went down or lifted. */
    private fun fingers(pointers: List<JsonObject>, command: JsonObject): List<RcRecordedInput> {
      val index = (command["pointerIndex"] as? JsonPrimitive)?.intOrNull ?: 0
      val (action, acting) =
        when ((command["action"] as? JsonPrimitive)?.contentOrNull) {
          "down" -> RcRecordedInput.Pointer.DOWN to pointers.take(1)
          "pointerDown" -> RcRecordedInput.Pointer.DOWN to listOfNotNull(pointers.getOrNull(index))
          "move" -> RcRecordedInput.Pointer.MOVE to pointers
          "pointerUp" -> RcRecordedInput.Pointer.UP to listOfNotNull(pointers.getOrNull(index))
          "up" -> RcRecordedInput.Pointer.UP to pointers
          "cancel" -> RcRecordedInput.Pointer.CANCEL to pointers
          else -> return emptyList()
        }
      return acting.mapNotNull { finger ->
        fun number(name: String) = (finger[name] as? JsonPrimitive)?.doubleOrNull?.toFloat()
        RcRecordedInput.Pointer(
          action,
          (finger["id"] as? JsonPrimitive)?.intOrNull ?: pointers.indexOf(finger),
          number("x") ?: return@mapNotNull null,
          number("y") ?: return@mapNotNull null,
        )
      }
    }

    /** A new recording's metadata: what it is of, and when it began. */
    fun meta(appId: String, devices: List<SimulatorDevice>): Map<String, String> =
      mapOf(
        RcStreamRecordingFormat.META_TITLE to appId,
        RcStreamRecordingFormat.META_SOURCE to "android-simulator",
        RcStreamRecordingFormat.META_DEVICE to devices.joinToString(",") { it.id },
        RcStreamRecordingFormat.META_STARTED to Instant.now().toString(),
      )
  }
}
