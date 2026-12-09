package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.rcplayer.editstream.RcStreamRecording
import java.io.File
import java.nio.file.Files

/**
 * `--scenario` given a session's `.rcrec` recording (the service's `record`): the scenario recorded
 * beside it, unpacked from its assets with the `--state` it starts from, side by side under the
 * file names the scenario refers to. Any other file is the scenario itself.
 */
internal object ScenarioRecordings {
  /** The prefix of the asset the service keeps a recording's scenario under, by file name. */
  const val SCENARIO_PREFIX: String = "android-simulator:scenario/"

  /** The prefix of the assets the scenario's `--state` files are under, by file name. */
  const val STATE_PREFIX: String = "android-simulator:state/"

  private val unpacked = HashMap<File, File>()

  /** [file] itself, or for a `.rcrec`, its scenario unpacked to a temporary directory. */
  @Synchronized
  fun scenarioFile(file: File): File {
    if (!file.name.endsWith(".rcrec")) return file
    return unpacked.getOrPut(file.absoluteFile) { unpack(file.readBytes(), file.name) }
  }

  /** Writes the scenario files in [recording] to a new temporary directory: the scenario's file. */
  fun unpack(recording: ByteArray, name: String = "recording.rcrec"): File {
    val assets = RcStreamRecording.read(recording).assets
    fun files(prefix: String) =
      assets
        .filterKeys { it.startsWith(prefix) }
        .mapKeys { (url, _) -> url.removePrefix(prefix) }
        .filterKeys { it.isNotEmpty() && '/' !in it && '\\' !in it && it != "." && it != ".." }
    val scenarios = files(SCENARIO_PREFIX)
    val scenario = scenarios.keys.singleOrNull() ?: error("$name has no recorded scenario")
    // The scenario wins a name both have: it is what runs.
    val files = files(STATE_PREFIX) + scenarios
    val dir = Files.createTempDirectory("android-simulator-scenario-").toFile()
    dir.deleteOnExit()
    files.forEach { (fileName, asset) ->
      dir.resolve(fileName).apply {
        writeBytes(asset.content)
        deleteOnExit()
      }
    }
    return dir.resolve(scenario)
  }
}
