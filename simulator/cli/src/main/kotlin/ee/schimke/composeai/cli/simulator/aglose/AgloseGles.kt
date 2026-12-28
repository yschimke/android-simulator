package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.HostNativesProvision
import ee.schimke.composeai.cli.simulator.SimulatorRuntimeSupport
import java.io.File

/**
 * OpenGL ES for apksim on a Mac, which has none of its own. apksim carries none either: it takes
 * Google's ANGLE from the Android SDK's emulator or from `apksim gles install`. Where neither is
 * there it gets this distribution's ANGLE (`lib-angle/`), so nobody has to install one.
 */
internal object AgloseGles {
  private const val CHOSEN = "APKSIM_GLES_DIR"

  /** The options that name our library; none where apksim finds one itself. */
  fun options(
    env: (String) -> String? = System::getenv,
    home: File = File(System.getProperty("user.home")),
    platform: String? = HostNativesProvision.currentPlatformToken(),
    lib: File? =
      SimulatorRuntimeSupport.locateSidecarJars(AgloseBridge.PLUGINS)
        .firstOrNull()
        ?.parentFile
        ?.resolveSibling("lib-angle"),
  ): List<String> {
    if (platform?.startsWith("macos") != true || env(CHOSEN)?.isNotBlank() == true) return listOf()
    val sdk = (env("ANDROID_HOME") ?: env("ANDROID_SDK_ROOT"))?.ifBlank { null }?.let(::File)
    val found =
      listOfNotNull(sdk, home.resolve("Library/Android/sdk")).map {
        it.resolve("emulator/lib64/gles_angle")
      } + home.resolve(".apksim-versions/gles")
    val own = lib?.resolve(platform)
    if (own == null || !complete(own) || found.any(::complete)) return listOf()
    return listOf("--jvm", "-Dapksim.gles.dir=$own")
  }

  private fun complete(folder: File): Boolean =
    listOf("libEGL.dylib", "libGLESv2.dylib").all { folder.resolve(it).isFile }
}
