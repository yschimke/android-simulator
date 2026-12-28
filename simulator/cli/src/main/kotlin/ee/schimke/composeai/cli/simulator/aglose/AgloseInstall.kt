package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.HostNativesProvision
import ee.schimke.composeai.cli.simulator.SimulatorHostEnvironment
import ee.schimke.composeai.io.composeAiCacheDir
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * The apksim that [AgloseBridge] runs: the launcher script a person names, or the build this
 * version was checked with, downloaded from our fork's releases on first use and kept.
 */
internal class AgloseInstall(
  private val root: File = File(composeAiCacheDir("simulator"), "aglose-apksim"),
  private val fetcher: HostNativesProvision.Fetcher =
    HostNativesProvision.retrying(HostNativesProvision.defaultFetcher, attempts = 3),
  private val networkDisabled: () -> Boolean = {
    SimulatorHostEnvironment.STANDALONE.isNetworkDisabled()
  },
  private val platform: String? = HostNativesProvision.currentPlatformToken(),
  private val builds: Map<String, Build> = BUILDS,
  private val log: (String) -> Unit = System.err::println,
) {
  /** A release asset: `<name>.tar.gz`, which holds one directory `<name>`. */
  data class Build(val name: String, val sha256: String, val megabytes: Int)

  /** Why [launcher] has nothing to run on this machine; null when it has. */
  fun unavailable(): String? =
    if (platform in builds) null
    else
      "there is no apksim build for ${platform ?: "this machine"} (only for " +
        "${builds.keys.joinToString()}); name one with ${AgloseBridge.LAUNCHER_ENV}"

  /** Whether [launcher] would have to download the build first. */
  fun missing(): Boolean {
    val build = builds[platform] ?: return false
    return !File(File(root, build.name), "apksim").canExecute()
  }

  /** The pinned build's launcher script, downloading the build when it is not here yet. */
  fun launcher(): File {
    unavailable()?.let { error(it) }
    val build = builds.getValue(platform!!)
    val launcher = File(File(root, build.name), "apksim")
    if (launcher.canExecute()) return launcher
    check(!networkDisabled()) { "apksim ${build.name} is not downloaded, and the network is off" }
    root.mkdirs()
    // Launches at the same time download it once: the others wait here, then find it.
    RandomAccessFile(File(root, "${build.name}.lock"), "rw").use { lock ->
      lock.channel.lock().use { if (!launcher.canExecute()) install(build) }
    }
    return launcher
  }

  private fun install(build: Build) {
    val url = "$RELEASES/$TAG/${build.name}.tar.gz"
    log("aglose: downloading apksim (${build.megabytes} MB, once) from $url")
    val stage = File(root, ".stage-${UUID.randomUUID()}").apply { mkdirs() }
    try {
      val archive = File(stage, "apksim.tar.gz")
      fetcher.fetchTo(url, archive)
      val sha = HostNativesProvision.sha256(archive)
      check(sha == build.sha256) { "$url has sha256 $sha, not ${build.sha256}" }
      HostNativesProvision.unpackTarGz(archive, stage)
      val unpacked = File(stage, build.name)
      check(File(unpacked, "apksim").canExecute()) { "$url has no ${build.name}/apksim" }
      val target = File(root, build.name)
      target.deleteRecursively()
      // Whole or not at all: an interrupted download leaves nothing that looks installed.
      Files.move(unpacked.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
      log("aglose: installed apksim into $target")
    } finally {
      stage.deleteRecursively()
    }
  }

  companion object {
    private const val RELEASES = "https://github.com/yschimke/apksim/releases/download"
    private const val VERSION = "2026.12.28.4"
    private const val TAG = "linux-$VERSION"

    /**
     * From the release's `SHA256SUMS`, and the Mac build's own `.sha256` beside it. The client
     * pinned in the version catalog drives these.
     */
    val BUILDS: Map<String, Build> =
      mapOf(
        "linux-x86_64" to
          Build(
            "apksim-fork-$VERSION-linux-x64",
            "50feb723b8e0dc2bb68b61648d1e8e7ab826db5cc1adc01aacd272842e1eea77",
            megabytes = 427,
          ),
        "linux-arm64" to
          Build(
            "apksim-fork-$VERSION-linux-arm64",
            "d94f1e620f2f875eb549e2c314434d3af5fa0a659525f10386a13d984b8204e9",
            megabytes = 424,
          ),
        "macos-arm64" to
          Build(
            "apksim-fork-$VERSION-macos-arm64",
            "7da272a2bfb1fc4097e35eee5e789a0f6e32ca22803762d2b97981a535c44591",
            megabytes = 348,
          ),
      )
  }
}
