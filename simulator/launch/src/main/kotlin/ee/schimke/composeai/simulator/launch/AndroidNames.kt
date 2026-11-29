package ee.schimke.composeai.simulator.launch

import java.io.File

/**
 * Android's grammar for the names an APK's manifest gives: its package and its processes. A name
 * outside it is refused before it reaches a command line, where it is a string the APK chose: a
 * process named `:/` would otherwise read as a path anywhere a command line's paths are looked for.
 */
public object AndroidNames {
  /** A package: two or more dot-separated segments, each a letter then letters, digits or `_`. */
  private val PACKAGE = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")

  /**
   * A fully named process (`Application.getProcessName()`): a package-shaped name, then for a
   * private one `:` and a dot-separated name of letters, digits and `_`.
   */
  private val PROCESS =
    Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+(:[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)*)?""")

  public fun isPackageName(name: String): Boolean =
    name.length <= MAX_LENGTH && PACKAGE.matches(name)

  public fun isProcessName(name: String): Boolean =
    name.length <= MAX_LENGTH && PROCESS.matches(name)

  /**
   * Throws [IllegalArgumentException] naming [apk] when its [packageName] or any of its [processes]
   * is outside Android's grammar. A null package is one that could not be read.
   */
  public fun requireValid(apk: File, packageName: String?, processes: List<String>) {
    if (packageName != null) {
      require(isPackageName(packageName)) {
        "${apk.name} declares the package ${quoted(packageName)}, which is not an Android package name"
      }
    }
    processes
      .firstOrNull { !isProcessName(it) }
      ?.let {
        throw IllegalArgumentException(
          "${apk.name} declares the process ${quoted(it)}, which is not an Android process name",
        )
      }
  }

  private fun quoted(name: String): String =
    "\"" + name.take(80).map { if (it.isISOControl()) '?' else it }.joinToString("") + "\""

  /** Longer than any real one, and short enough to quote. */
  private const val MAX_LENGTH = 255
}
