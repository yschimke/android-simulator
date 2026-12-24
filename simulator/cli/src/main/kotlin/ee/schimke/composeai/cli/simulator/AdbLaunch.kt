package ee.schimke.composeai.cli.simulator

import java.io.File

/** A launch on a device that adb reaches: `android-simulator <apk> --backend adb`. */
internal data class AdbLaunch(
  val apk: File,
  val serial: String?,
  val fresh: Boolean,
  val uninstall: Boolean,
) {
  companion object {
    private const val BACKEND_FLAG = "--backend"

    /** Whether [args] ask for this backend; `<device>=<backend>` is another launch's. */
    fun asked(args: List<String>): Boolean =
      args.flagValuesAll(BACKEND_FLAG).lastOrNull { '=' !in it } == AdbBridge.BACKEND

    /** What is wrong with [args] of another backend's launch: an option only this one has. */
    fun misplaced(args: List<String>): String? =
      args
        .map { it.substringBefore('=') }
        .firstOrNull { it in OWN }
        ?.let { "$it is an option of $BACKEND_FLAG ${AdbBridge.BACKEND} only" }

    /**
     * The launch that [args] describe. An option it has no answer to is refused by name: the device
     * has a screen, an Android version and a network of its own.
     */
    fun parse(args: List<String>): AdbLaunch {
      val apks = mutableListOf<String>()
      val values = mutableMapOf<String, String>()
      val switches = mutableSetOf<String>()
      var i = 0
      while (i < args.size) {
        val arg = args[i++]
        val flag = arg.substringBefore('=')
        when {
          !arg.startsWith("-") -> apks += arg
          arg in SWITCHES -> switches += arg
          flag in VALUES ->
            values[flag] =
              if ('=' in arg) arg.substringAfter('=')
              else requireNotNull(args.getOrNull(i++)) { "$flag requires a value" }
          else ->
            throw IllegalArgumentException(
              "the adb backend does not take $flag " +
                "(it takes ${(SWITCHES + VALUES).sorted().joinToString()})",
            )
        }
      }
      values["--control"]?.let {
        require(it == "stdio") { "the adb backend has --control stdio only" }
      }
      require(apks.size == 1) { "the adb backend runs one APK, not ${apks.size}" }
      val apk = File(apks.single()).absoluteFile
      require(apk.isFile) { "no such APK: $apk" }
      return AdbLaunch(apk, values["--serial"], "--fresh" in switches, "--uninstall" in switches)
    }

    /** `--headless` and `--control stdio` are how this backend always is. */
    private val SWITCHES = setOf("--fresh", "--uninstall", "--headless")
    private val OWN = setOf("--serial", "--fresh", "--uninstall")
    private val VALUES = setOf("--serial", "--control", BACKEND_FLAG)
  }
}
