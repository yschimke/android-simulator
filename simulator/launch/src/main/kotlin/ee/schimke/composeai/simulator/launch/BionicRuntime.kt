package ee.schimke.composeai.simulator.launch

import java.io.File
import java.util.jar.JarFile

/**
 * The bionic build of Robolectric's native runtime, for Android hosts (Termux, or another bionic
 * userland) where the glibc `libandroid_runtime.so` in Robolectric's `android-all` jar cannot load.
 *
 * The distribution carries `robolectric-bionic-sdk36.jar` as `lib-robolectric-bionic/`; a host may
 * name another jar or directory with `-Dcomposeai.simulator.bionicRuntime` or
 * `ANDROID_SIMULATOR_BIONIC_RUNTIME`. The jar has `native/linux/aarch64/libandroid_runtime.so` and
 * a `Bionic-Runtime-Sdk` manifest attribute; [forSdk] picks the jar for the launch's API level. The
 * JVM is given the jar as a system property, and `BionicNativeRuntimeLoader` serves it to
 * Robolectric on a bionic host; on glibc hosts the loader ignores it and Robolectric keeps its own
 * library.
 */
public object BionicRuntime {
  /** The distribution's bionic runtime directory, beside `lib-robolectric/`. */
  public const val SIDECAR: String = "lib-robolectric-bionic"

  /** System property naming the jar, read by the simulator JVM's Robolectric loader. */
  public const val PROPERTY: String = "composeai.simulator.bionicRuntime"

  /** Environment variable naming the jar, when the property is not set. */
  public const val ENV: String = "ANDROID_SIMULATOR_BIONIC_RUNTIME"

  /** Manifest attribute naming the simulated API level the jar's library was built for. */
  public const val SDK_ATTRIBUTE: String = "Bionic-Runtime-Sdk"

  /** The API level of a jar with no [SDK_ATTRIBUTE]. */
  public const val DEFAULT_SDK: Int = 36

  private const val NATIVE_RESOURCE = "native/linux/aarch64/libandroid_runtime.so"

  /**
   * The bionic runtime jars available to a launch: the explicit property or environment variable (a
   * jar or a directory of jars), else [home]'s [SIDECAR] jars.
   */
  public fun jars(
    home: File?,
    env: (String) -> String? = System::getenv,
    property: (String) -> String? = System::getProperty,
  ): List<File> {
    val explicit =
      property(PROPERTY)?.takeIf { it.isNotBlank() } ?: env(ENV)?.takeIf { it.isNotBlank() }
    if (explicit != null) {
      val path = File(explicit.trim()).absoluteFile
      return if (path.isDirectory) jarsIn(path) else listOf(path)
    }
    val dir = home?.let { File(it, SIDECAR) }?.takeIf(File::isDirectory) ?: return emptyList()
    return jarsIn(dir)
  }

  /** The jar in [candidates] that carries the bionic runtime for [sdk], in preference order. */
  public fun forSdk(candidates: List<File>, sdk: Int): File? = candidates.firstOrNull {
    supports(it, sdk)
  }

  /**
   * Whether [jar] has the SDK's native library; a jar with no manifest SDK is SDK [DEFAULT_SDK].
   */
  public fun supports(jar: File, sdk: Int): Boolean {
    if (!jar.isFile) return false
    return runCatching {
        JarFile(jar).use { file ->
          val value = file.manifest?.mainAttributes?.getValue(SDK_ATTRIBUTE)
          val jarSdk = if (value.isNullOrBlank()) DEFAULT_SDK else value.trim().toIntOrNull()
          jarSdk == sdk && file.getEntry(NATIVE_RESOURCE) != null
        }
      }
      .getOrDefault(false)
  }

  private fun jarsIn(dir: File): List<File> =
    dir.listFiles { file -> file.isFile && file.extension == "jar" }?.sortedBy { it.name }.orEmpty()
}
