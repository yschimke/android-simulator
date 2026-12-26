package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `--audio` and `--audio-record`: their modes, properties and fixture support. */
val AudioModeTest by testSuite {
  test("without the flags no audio properties are set") {
    assertEquals(emptyMap(), audioProperties(null, null))
  }

  test("the flags reach the simulator as properties") {
    assertEquals(mapOf(AUDIO_PROPERTY to "host"), audioProperties("host", null))
    assertEquals(mapOf(AUDIO_PROPERTY to "mute"), audioProperties("mute", null))
    assertEquals(mapOf(AUDIO_PROPERTY to "none"), audioProperties("none", null))
    assertEquals("composeai.simulator.audio", AUDIO_PROPERTY)
    assertEquals("composeai.simulator.audioRecord", AUDIO_RECORD_PROPERTY)
    val rec = audioProperties("mute", "out.wav")
    assertEquals("mute", rec[AUDIO_PROPERTY])
    assertEquals(File("out.wav").absolutePath, rec[AUDIO_RECORD_PROPERTY])
  }

  test("host, mute and none are the modes") {
    assertEquals(listOf(AUDIO_HOST, AUDIO_MUTE, AUDIO_NONE), AUDIO_MODES)
  }

  test("they take values and are documented, so a fixture's launch can set them") {
    assertEquals("app.apk", firstSimulatorPositional(listOf("--audio", "host", "app.apk")))
    assertEquals("app.apk", firstSimulatorPositional(listOf("--audio-record", "a.wav", "app.apk")))
    assertTrue("--audio <mode>" in AndroidSimulatorCommand.USAGE)
    assertTrue("--audio-record <path>" in AndroidSimulatorCommand.USAGE)
    assertEquals(
      listOf("app.apk", "--audio", "host"),
      StateFiles.withLaunchFlags(listOf("app.apk"), mapOf("--audio" to listOf("host"))),
    )
  }
}
