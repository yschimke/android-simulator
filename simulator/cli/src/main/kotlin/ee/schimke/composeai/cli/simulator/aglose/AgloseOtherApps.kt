package ee.schimke.composeai.cli.simulator.aglose

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The control protocol's side of a device with several apps (`--install`, `--apps`): which app a
 * request's `device` names, the `foreground` command, and the `foreground` and `appStarting`
 * events. Requests that name no app are for the one on screen.
 */
internal class AgloseOtherApps(
  /** In the order that [AgloseInstalled.state] has the apps; empty with one app. */
  private val packages: List<String>,
  private val event: (JsonObject) -> Unit,
  /** An app other than the first has started: called with its package once it takes commands. */
  private val up: (String) -> Unit = {},
  private val device: () -> AgloseApp,
) {
  init {
    val twice = packages.groupBy { it }.values.firstOrNull { it.size > 1 }?.first()
    require(twice == null) { "$twice is given twice: each app on a device is one package" }
  }

  private val installed: AgloseInstalled
    get() = checkNotNull(device().installed) { "this launch has one app" }

  /** The launch's own app; empty when it is the only one. */
  val first: String = packages.firstOrNull().orEmpty()

  fun app(pkg: String): AgloseApp = installed.app(state(pkg).name)

  /** The app that [request] is for: the one it names, else the one in front. */
  fun current(request: JsonObject): String {
    if (packages.isEmpty()) return first
    packageOf(request)?.let {
      return it
    }
    val front = installed.state().indexOfFirst { it.front }
    return packages.getOrNull(front) ?: throw AgloseCommandFailed("no app is in front")
  }

  private fun state(pkg: String): AgloseInstalled.State = installed.state()[packages.indexOf(pkg)]

  /**
   * The package that `device` names: `phone/<package>`, or the package alone. Null for the device's
   * own name, which is the app on screen's.
   */
  fun packageOf(request: JsonObject): String? {
    val name = request.string("device")?.substringAfter('/') ?: return null
    if (name in packages) return name
    require(packages.isEmpty() || '.' !in name) {
      "no app $name on this device: it has ${packages.joinToString()}"
    }
    return null
  }

  /** The app that [request] names, started first if it does not run, as a device does for it. */
  fun named(request: JsonObject): AgloseApp? {
    if (packages.isEmpty() || request.string("cmd") in FIELDS) return null
    val app = state(packageOf(request) ?: return null)
    if (app.status == STOPPED) device().command("start ${app.name}")
    return installed.app(app.name)
  }

  /** Refuses what would be done to every app of the device, or to another than was meant. */
  fun check(cmd: String, request: JsonObject) {
    if (packages.isEmpty()) return
    if (cmd in ONE_APP) {
      throw IllegalArgumentException("$cmd: not on apksim with several apps on the device")
    }
    if (cmd in WHOLE_DEVICE) {
      require(packageOf(request).let { it == null || it == packages.first() }) {
        "$cmd: apksim does it to all of the device's apps at once; name none"
      }
    }
    require(request.boolean("forceStop") != true) {
      "$cmd: no `forceStop` on apksim with several apps on the device"
    }
  }

  fun foreground(request: JsonObject): JsonObject {
    require(packages.isNotEmpty()) { "foreground: this device has one app" }
    val pkg =
      request.string("package")
        ?: packageOf(request)
        ?: throw IllegalArgumentException("foreground: `package` or a `device` with one is needed")
    require(pkg in packages) {
      "foreground: no app $pkg on this device: it has ${packages.joinToString()}"
    }
    val app = state(pkg)
    device().command("open ${app.name}")
    // Answered once it is up.
    installed.app(app.name).command("ping")
    return buildJsonObject {
      put("package", pkg)
      put("onScreen", true)
    }
  }

  /** What `info` has more of [pkg]. */
  fun describe(pkg: String): Map<String, JsonElement> {
    if (packages.isEmpty()) return emptyMap()
    return mapOf(
      "onScreen" to JsonPrimitive(state(pkg).front),
      "otherApps" to JsonArray((packages - pkg).map(::JsonPrimitive)),
    )
  }

  private val running = mutableSetOf<String>()

  /** The device starts, for the first time or again, with its first app. */
  @Synchronized
  fun started() {
    running.clear()
    running += first
  }

  private var onScreen: String? = null
  private var starting: String? = null

  /** The apps' state, at the start and at each change. */
  @Synchronized
  fun follow(apps: List<AgloseInstalled.State>) {
    for ((pkg, app) in packages.zip(apps)) {
      if (app.status == STOPPED || app.status == STARTING) running -= pkg
      // It may end again before it has answered.
      else if (running.add(pkg)) runCatching { up(pkg) }
    }
    val front = apps.indexOfFirst { it.front }.takeIf { it >= 0 }
    val up = front?.takeIf { apps[it].status != STARTING }?.let(packages::get)
    val coming = front?.takeIf { apps[it].status == STARTING }?.let(packages::get)
    if (coming != null && coming != starting) {
      event(
        buildJsonObject {
          put("event", "appStarting")
          put("package", coming)
        },
      )
    }
    starting = coming
    // The app that opens another stays the one on screen until the other is up.
    if (coming != null || up == onScreen) return
    onScreen?.let { say(it, false) }
    up?.let { say(it, true) }
    onScreen = up
  }

  private fun say(pkg: String, shown: Boolean) =
    event(
      buildJsonObject {
        put("event", "foreground")
        device(pkg).forEach { (key, value) -> put(key, value) }
        put("package", pkg)
        put("onScreen", shown)
      },
    )

  companion object {
    val FIELDS = mapOf("foreground" to setOf("package"))

    /** What an event of [pkg]'s says of where it comes from: nothing when it is the only app. */
    fun device(pkg: String): Map<String, JsonElement> =
      if (pkg.isEmpty()) emptyMap() else mapOf("device" to JsonPrimitive("phone/$pkg"))

    private const val STOPPED = "stopped"
    private const val STARTING = "starting"

    /** They end the device and start it again, for all of its apps. */
    private val WHOLE_DEVICE = setOf("restart", "clearData", "reload", "update")

    /** They would give every app one app's data, or end them all to stop one. */
    private val ONE_APP = setOf("forceStop", "snapshot", "restore")
  }
}
