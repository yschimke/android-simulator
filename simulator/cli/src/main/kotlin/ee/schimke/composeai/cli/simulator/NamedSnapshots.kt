package ee.schimke.composeai.cli.simulator

import java.io.File

/**
 * `--from-snapshot <name|dir>`: the named snapshots `{"cmd":"snapshot","save":…}` keeps (the
 * simulator's `SnapshotStore`), found on the CLI's side so a launch can restore one before the
 * app's `Application` is created.
 */
internal object NamedSnapshots {

  /** `:simulator-core`'s `SnapshotStore.DIR_PROPERTY`. */
  const val DIR_PROPERTY = "composeai.simulator.snapshotsDir"

  /** `SnapshotStore.STATE`: the launch's `--state` document, when it had one. */
  const val STATE = "state.json"

  /**
   * `$COMPOSE_PREVIEW_SIMULATOR_SNAPSHOTS`, else `$XDG_STATE_HOME/android-simulator/snapshots`,
   * else `~/.local/state/android-simulator/snapshots`.
   */
  fun root(
    env: Map<String, String> = System.getenv(),
    home: File = File(System.getProperty("user.home")),
  ): File {
    env["COMPOSE_PREVIEW_SIMULATOR_SNAPSHOTS"]
      ?.takeIf { it.isNotEmpty() }
      ?.let {
        return File(it).absoluteFile
      }
    val base =
      env["XDG_STATE_HOME"]?.takeIf { it.isNotEmpty() }?.let(::File) ?: File(home, ".local/state")
    return File(base, "android-simulator/snapshots").absoluteFile
  }

  /**
   * The snapshot directory [value] names: a path (one with a `/`, or `.`-relative, or an existing
   * directory), else a name under [root]`/<package>/`. Fails, listing what [packageName] has, when
   * there is none.
   */
  fun resolve(value: String, packageName: String?, root: File = root()): File {
    val asPath = File(value)
    if ('/' in value || value.startsWith(".") || File.separatorChar in value) {
      require(asPath.isDirectory) { "--from-snapshot $value: no such directory" }
      return asPath.absoluteFile
    }
    requireNotNull(packageName) {
      "--from-snapshot $value: the app's package is unknown; give the snapshot's directory"
    }
    val dir = File(File(root, packageName), value)
    if (dir.isDirectory) return dir
    val known =
      File(root, packageName)
        .listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
        ?.map { it.name }
        ?.sorted()
        .orEmpty()
    throw IllegalArgumentException(
      "--from-snapshot $value: no snapshot of $packageName by that name in ${File(root, packageName)}" +
        if (known.isEmpty())
          " (it has none; save one with {\"cmd\":\"snapshot\",\"save\":\"$value\"})"
        else " (it has ${known.joinToString()})",
    )
  }

  /** The `--state` document saved with [dir], when there is one. */
  fun state(dir: File): String? = File(dir, STATE).takeIf { it.isFile }?.readText()
}
