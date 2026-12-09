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
  /** The prefix of the assets the service keeps a recording's scenario files under. */
  const val SCENARIO_PREFIX: String = "android-simulator:scenario/"

  private val unpacked = HashMap<File, File>()

  /** [file] itself, or for a `.rcrec`, its scenario unpacked to a temporary directory. */
  @Synchronized
  fun scenarioFile(file: File): File {
    if (!file.name.endsWith(".rcrec")) return file
    return unpacked.getOrPut(file.absoluteFile) { unpack(file.readBytes(), file.name) }
  }

  /** Writes the scenario files in [recording] to a new temporary directory: the scenario's file. */
  fun unpack(recording: ByteArray, name: String = "recording.rcrec"): File {
    val files =
      RcStreamRecording.read(recording)
        .assets
        .filterKeys { it.startsWith(SCENARIO_PREFIX) }
        .mapKeys { (url, _) -> url.removePrefix(SCENARIO_PREFIX) }
        .filterKeys { it.isNotEmpty() && '/' !in it && '\\' !in it && it != "." && it != ".." }
    val scenario =
      files.keys.singleOrNull { it.endsWith(".yaml") && !it.endsWith(".state.yaml") }
        ?: error("$name has no recorded scenario")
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
