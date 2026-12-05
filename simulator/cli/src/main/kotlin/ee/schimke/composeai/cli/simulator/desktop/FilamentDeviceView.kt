package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.cli.HostNativesProvision
import ee.schimke.composeai.cli.simulator.SimulatorRuntimeSupport
import ee.schimke.composeai.simulator.body.DeviceRenderer
import java.io.File
import java.net.URLClassLoader
import java.util.Properties

/**
 * Loads the 3D device view's renderer (`:simulator-device-filament`) from the distribution's
 * `lib-filament/`: that module's jar, Filament's Java classes and the Android stand-ins
 * filament-jni's `JNI_OnLoad` looks up, in a class loader of their own whose parent is the CLI's,
 * so the renderer sees `:simulator-device-body` (the [DeviceRenderer] contract and the bodies) and
 * no `android.*` class reaches the CLI's own loader.
 *
 * filament-jni is the host build the simulator gives apps that use Filament
 * ([HostNativesProvision.library]), at the version `lib-filament/`'s Filament classes are from: the
 * loader answers Filament's `System.loadLibrary("filament-jni")` with its path. A JNI library binds
 * to one class loader per process, so the renderer is loaded once and shared.
 */
internal object FilamentDeviceView {
  private const val SIDECAR = "lib-filament"
  private const val RENDERER = "ee.schimke.composeai.simulator.filament.FilamentDeviceRenderer"
  private const val PROPERTIES = "ee/schimke/composeai/simulator/filament/filament.properties"
  private const val LIBRARY = "filament-jni"

  @Volatile private var loaded: Result<DeviceRenderer>? = null

  /**
   * The renderer, loaded on first use; the failure, as a message for the window's status line, when
   * `lib-filament/` or filament-jni is missing or Filament would not start (no EGL, say).
   */
  @Synchronized
  fun renderer(log: (String) -> Unit = { System.err.println(it) }): Result<DeviceRenderer> =
    loaded ?: runCatching { load(log) }.also { loaded = it }

  private fun load(log: (String) -> Unit): DeviceRenderer {
    val jars = SimulatorRuntimeSupport.locateSidecarJars(SIDECAR)
    check(jars.isNotEmpty()) {
      "no $SIDECAR/ in this install (${SimulatorRuntimeSupport.sidecarSearchDescription(SIDECAR)})"
    }
    val loader = FilamentLoader(jars, javaClass.classLoader)
    val version =
      loader
        .getResourceAsStream(PROPERTIES)
        ?.use { Properties().apply { load(it) } }
        ?.getProperty("version") ?: error("$SIDECAR/ does not say which Filament it is")
    val dir =
      HostNativesProvision.library(LIBRARY, version, log = log)
        ?: error("no host build of $LIBRARY $version for this computer")
    loader.library = File(dir, System.mapLibraryName(LIBRARY))
    val renderer = loader.loadClass(RENDERER).getDeclaredConstructor().newInstance()
    return renderer as DeviceRenderer
  }

  /** `lib-filament/`'s jars, answering `loadLibrary("filament-jni")` with [library]. */
  private class FilamentLoader(jars: List<File>, parent: ClassLoader) :
    URLClassLoader("lib-filament", jars.map { it.toURI().toURL() }.toTypedArray(), parent) {
    @Volatile var library: File? = null

    override fun findLibrary(libname: String): String? =
      library?.takeIf { libname == LIBRARY }?.absolutePath
  }
}
