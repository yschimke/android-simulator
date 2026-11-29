package ee.schimke.composeai.cli.simulator

import java.io.File

/**
 * The release's system apps: real apps standing in for those an emulator comes with (the clock,
 * Settings), bundled ahead of time into the install's `lib-apps/`
 * (`:simulator-cli:stageSystemApps`). A phone has them installed, each started only when it is
 * opened or called into, in place of the code-less stand-in of the same package (`SystemApps`).
 */
internal object SystemAppBundles {

  const val DIR = "lib-apps"

  /** The install's `lib-apps/` (or `-Dcomposeai.cli.libAppsDir`), or null without one. */
  fun dir(): File? = SimulatorRuntimeSupport.locateSidecarDir(DIR)

  /**
   * The bundles in [dir] this simulator runs: those whose stamps are [converter] and [relocation].
   * Each other one is left out, and [warn] says which and why: the device keeps the code-less
   * stand-in for its package.
   */
  fun usable(
    dir: File?,
    converter: String,
    relocation: String,
    warn: (String) -> Unit,
  ): List<SimulatorBundle> {
    val bundles = dir?.listFiles { f -> SimulatorBundle.isBundle(f) }.orEmpty().sortedBy { it.name }
    return bundles.mapNotNull { file ->
      val bundle = runCatching {
        SimulatorBundle.read(file)
      }
        .getOrElse {
          warn("skipping the system app ${file.name}: ${it.message}")
          return@mapNotNull null
        }
      bundle.mismatch(converter, relocation)?.let {
        warn("skipping the system app ${file.name}: it was built by another simulator")
        return@mapNotNull null
      }
      bundle
    }
  }
}
