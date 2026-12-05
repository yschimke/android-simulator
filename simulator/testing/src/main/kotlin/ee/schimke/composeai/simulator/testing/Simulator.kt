package ee.schimke.composeai.simulator.testing

import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import ee.schimke.composeai.simulator.launch.AppSimulatorHost
import ee.schimke.composeai.simulator.launch.AppSimulatorLaunch
import ee.schimke.composeai.simulator.launch.AppSimulatorLauncher
import ee.schimke.composeai.simulator.launch.AppSimulatorSession
import ee.schimke.composeai.simulator.launch.SimulatorJvm
import java.io.File
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * An app running in the simulator, driven from a JVM test: the control channel's commands
 * (`docs/SIMULATOR.md`), the events it reports, and the helpers tests need on top.
 *
 * ```
 * Simulator.start(File("app-debug.apk"), launcher = true).use { sim ->
 *   sim.permissions("policy" to "grant")
 *   sim.tap("Settings")              // a node's text, else its content description
 *   sim.waitFor("Dark theme")
 *   assertEquals(emptyList(), sim.appErrors())
 * }
 * ```
 *
 * Every call takes a [AppSimulatorDevice] for a paired phone and watch; it defaults to [device].
 * Handlers registered with [onEvent] run on a thread of their own, in order, so a handler may
 * answer an event with a command (a peripheral answering a GATT write).
 */
public class Simulator(
  public val session: AppSimulatorSession,
  private val log: EventLog,
  /** The device calls go to unless they name one. */
  public val device: AppSimulatorDevice = session.devices.first(),
) : AutoCloseable {

  public companion object {
    /** How long [start] waits for the app's first activity by default: a first run converts it. */
    public const val READY_TIMEOUT_MILLIS: Long = 15 * 60 * 1000L

    /**
     * Starts [apk] on a phone (or a watch, for a Wear OS [formFactor]), with [pair] on a paired
     * watch, as `android-simulator <apk> [--pair <pair>]`. [assetLinks] is `--asset-links`
     * (`report`, `enforce` or `off`; null is the simulator's default, `report`).
     *
     * [browser] is the `--browser` mode: `device` (a page on the device's screen, in a Chromium of
     * the host's), `script` (the test answers each page, [Browser.answer]) or `none`; null is
     * `none`, a link handed off. `host` is the CLI's (it drives the host's Chromium), not one a
     * simulator started here can take.
     *
     * [webview] is `--webview`: `chromium` (null, the default) draws the app's WebView with a host
     * Chromium where one is installed, whatever [browser] is; `none` keeps Robolectric's, which
     * loads nothing and starts no Chromium.
     *
     * @throws IllegalStateException when the simulator is unavailable here
     *   ([AppSimulatorLauncher.unavailableReason]) or the app did not come up in time.
     */
    public fun start(
      apk: File,
      pair: File? = null,
      launcher: Boolean = false,
      network: String? = null,
      sdk: Int = AppSimulatorLaunch.DEFAULT_SDK,
      watch: Boolean = false,
      host: AppSimulatorHost = AppSimulatorHost(),
      readyTimeoutMillis: Long = READY_TIMEOUT_MILLIS,
      browser: String? = null,
      assetLinks: String? = null,
      webview: String? = null,
      plugins: List<File> = emptyList(),
    ): Simulator {
      require(browser == null || browser in BROWSER_MODES) {
        "browser is ${BROWSER_MODES.joinToString(", ")}, not $browser" +
          if (browser == "host") " (host is the CLI's: run the test through android-simulator)"
          else ""
      }
      val first = if (watch) AppSimulatorDevice.WATCH else AppSimulatorDevice.PHONE
      val apks = buildMap {
        put(first, apk)
        if (pair != null) put(AppSimulatorDevice.WATCH, pair)
      }
      return start(
        AppSimulatorLaunch(
          apks = apks,
          network = network,
          launcher = launcher,
          sdk = sdk,
          webview = webview,
          plugins = plugins,
          properties =
            browser?.let { mapOf(BROWSER_PROPERTY to it) }.orEmpty() +
              assetLinks?.let { mapOf(SimulatorJvm.PROPERTY_ASSET_LINKS to it) }.orEmpty(),
        ),
        host,
        readyTimeoutMillis,
      )
    }

    /**
     * Starts [apks] through the `android-simulator` CLI ([CliSession]), with everything it takes:
     * [state] fixtures (devices, services and peers), and further [args] (`--form-factor`,
     * `--browser`, `--launcher`, …). [cli] is the CLI's command line: `$SIM_CLI`, else
     * `android-simulator` on the PATH.
     */
    public fun startCli(
      apks: List<File>,
      args: List<String> = emptyList(),
      state: List<File> = emptyList(),
      cli: List<String> = defaultCli(),
      stderr: File? = null,
      environment: Map<String, String> = emptyMap(),
      readyTimeoutMillis: Long = READY_TIMEOUT_MILLIS,
    ): Simulator {
      val log = EventLog()
      val command =
        cli +
          apks.map { it.absolutePath } +
          state.flatMap { listOf("--state", it.absolutePath) } +
          args
      val session =
        CliSession(command, stderr, environment) { device, event -> log.add(device, event) }
      try {
        check(session.awaitReady(readyTimeoutMillis)) {
          "the simulator did not become ready: " +
            (stderr?.let { f -> "see ${f.path}: " + f.readLines().takeLast(5).joinToString(" | ") }
              ?: session.stderrTail(session.devices.first()).takeLast(15).toString())
        }
      } catch (e: Throwable) {
        session.close()
        throw e
      }
      return Simulator(session, log)
    }

    /** `$SIM_CLI` (split on spaces), else `android-simulator`. */
    public fun defaultCli(): List<String> =
      System.getenv("SIM_CLI")?.takeIf { it.isNotBlank() }?.trim()?.split(Regex("\\s+"))
        ?: listOf("android-simulator")

    /** Starts [launch] and waits for every device's app to be up. */
    public fun start(
      launch: AppSimulatorLaunch,
      host: AppSimulatorHost = AppSimulatorHost(),
      readyTimeoutMillis: Long = READY_TIMEOUT_MILLIS,
    ): Simulator {
      val log = EventLog()
      val session =
        AppSimulatorLauncher.start(launch, host) { device, event -> log.add(device, event) }
      try {
        check(session.awaitReady(readyTimeoutMillis)) {
          "the simulator did not become ready: " +
            session.devices.joinToString { "${it.id}: ${session.stderrTail(it).takeLast(15)}" }
        }
      } catch (e: Throwable) {
        session.close()
        throw e
      }
      return Simulator(session, log)
    }

    /** The system property the `--browser` mode is, for [AppSimulatorLaunch.properties]. */
    public const val BROWSER_PROPERTY: String = "composeai.simulator.browser"

    /** The `--browser` modes a simulator [start]ed here takes. */
    public val BROWSER_MODES: Set<String> = setOf("device", "script", "none")

    /**
     * `startService` / `bindService` intents to Google Play services' own internal services. The
     * simulator provides Play services at the API level, not as services, and every app using it
     * sends some at startup: reported as `error` events, they are not the app's errors.
     */
    public val PLAY_SERVICES_NOISE: Set<String> =
      setOf("com.google.android.gms", "com.android.vending")
  }

  // -- commands --------------------------------------------------------------------------------

  /**
   * Sends `{"cmd": [name], …[args]}` to [on] and returns its `result` (an empty object when there
   * is none). Values are strings, numbers, booleans, lists, maps or [JsonElement]s.
   *
   * @throws IllegalStateException when the simulator answers `ok: false`, with its error.
   */
  public fun command(
    name: String,
    vararg args: Pair<String, Any?>,
    on: AppSimulatorDevice = device,
    timeoutMillis: Long = 120_000,
  ): JsonObject {
    val command =
      JsonObject(mapOf("cmd" to JsonPrimitive(name)) + args.associate { (k, v) -> k to json(v) })
    return session.command(on, command, timeoutMillis) as? JsonObject ?: JsonObject(emptyMap())
  }

  // -- events ----------------------------------------------------------------------------------

  /** Every event so far, in order, each with the `device` it came from. */
  public val events: List<JsonObject>
    get() = log.snapshot()

  /** A position in [events]: pass it as `since` to see only later events. */
  public fun mark(): Int = log.size()

  /** Calls [handler] for each later event named [name] (or every event, for null). */
  public fun onEvent(name: String?, handler: (JsonObject) -> Unit) {
    log.handlers += { event -> if (name == null || event.string("event") == name) handler(event) }
  }

  /**
   * The first event named [name] at or after [since] that [match] accepts.
   *
   * @throws IllegalStateException after [timeoutMillis].
   */
  public fun awaitEvent(
    name: String,
    since: Int = 0,
    timeoutMillis: Long = 30_000,
    match: (JsonObject) -> Boolean = { true },
  ): JsonObject =
    log.await(since, timeoutMillis) { it.string("event") == name && match(it) }
      ?: error("no $name event in ${timeoutMillis}ms")

  /**
   * The `error` events at or after [since] that are the app's: Play services' own service intents
   * ([PLAY_SERVICES_NOISE]) are left out.
   */
  public fun appErrors(since: Int = 0): List<JsonObject> =
    log.snapshot().drop(since).filter { event ->
      if (event.string("event") != "error") return@filter false
      val intent = event["intent"] as? JsonObject
      val target = intent?.string("package") ?: intent?.string("component")?.substringBefore('/')
      !(event.string("kind") in setOf("startService", "bindService") &&
        target in PLAY_SERVICES_NOISE)
    }

  // -- the UI ----------------------------------------------------------------------------------

  /**
   * Lets the app run until [display]'s screen stops changing, at most [ms] of simulated time.
   *
   * Every UI call takes a `display` (default 0, the device's own screen): a glasses app's projected
   * activity is on the phone's display 1 after "Show on glasses".
   */
  public fun waitStill(
    ms: Int = 3000,
    display: Int? = null,
    on: AppSimulatorDevice = device,
  ): JsonObject = command("wait", "until" to "still", "ms" to ms, *at(display), on = on)

  /** `info`; with [display], its `width`, `height`, `density` and `activity` are that display's. */
  public fun info(display: Int? = null, on: AppSimulatorDevice = device): JsonObject =
    command("info", *at(display), on = on)

  /** Every node of the hierarchy, flattened (`text`, `desc`, `resourceId`, `bounds`, `flags`). */
  public fun nodes(display: Int? = null, on: AppSimulatorDevice = device): List<JsonObject> {
    val out = mutableListOf<JsonObject>()
    walk(command("hierarchy", "flat" to true, *at(display), on = on), out)
    return out
  }

  /** Each node's text or description, in hierarchy order. */
  public fun texts(display: Int? = null, on: AppSimulatorDevice = device): List<String> =
    nodes(display, on).flatMap { listOfNotNull(it.string("text"), it.string("desc")) }

  /**
   * The nodes [label] names: a node's text, else its content description, else text or a
   * description containing it. Compose merges a button's label into the button, a toolbar icon has
   * only a description: one label finds either.
   */
  public fun find(
    label: String,
    display: Int? = null,
    on: AppSimulatorDevice = device,
  ): List<JsonObject> {
    for ((key, value) in selectors(label)) {
      val nodes = command("find", key to value, *at(display), on = on)["nodes"]?.jsonArray.orEmpty()
      if (nodes.isNotEmpty()) return nodes.map { it.jsonObject }
    }
    return emptyList()
  }

  /** Waits until [label] is shown; fails with what the screen has instead. */
  public fun waitFor(
    label: String,
    timeoutMillis: Long = 20_000,
    display: Int? = null,
    on: AppSimulatorDevice = device,
  ): List<JsonObject> {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (true) {
      val nodes = find(label, display, on)
      if (nodes.isNotEmpty()) return nodes
      check(System.currentTimeMillis() < deadline) {
        "\"$label\" is not shown; the screen has ${texts(display, on).take(40)}"
      }
      command("wait", "ms" to 500, on = on)
    }
  }

  /**
   * Taps what [label] names ([find]). With several matches [index] chooses, `-1` the last (a card's
   * button after its title of the same text). [scroll] swipes until it is shown first; [settle]
   * waits for the screen to stop changing after.
   */
  public fun tap(
    label: String,
    index: Int? = null,
    scroll: Boolean = false,
    settle: Boolean = true,
    display: Int? = null,
    on: AppSimulatorDevice = device,
  ) {
    if (scroll) scrollTo(label, display = display, on = on)
    val (key, value, count) =
      selectors(label).firstNotNullOfOrNull { (key, value) ->
        val n = command("find", key to value, *at(display), on = on)["nodes"]?.jsonArray?.size ?: 0
        if (n > 0) Triple(key, value, n) else null
      } ?: error("nothing to tap for \"$label\"; the screen has ${texts(display, on).take(40)}")
    val chosen = if (index == null) 0 else Math.floorMod(index, count)
    command("tap", key to value, "index" to chosen, *at(display), on = on)
    if (settle) waitStill(display = display, on = on)
  }

  /** Taps the point ([x], [y]) in device pixels. */
  public fun tapAt(
    x: Int,
    y: Int,
    settle: Boolean = true,
    display: Int? = null,
    on: AppSimulatorDevice = device,
  ) {
    command("tap", "x" to x, "y" to y, *at(display), on = on)
    if (settle) waitStill(display = display, on = on)
  }

  /**
   * A stroke on AI glasses' touchpad: [gesture] is `tap`, `swipe_forward`, `swipe_backward`,
   * `swipe_up` or `swipe_down`, to the focused item, by default on the connected glasses' display
   * ([display] picks another). A Glimmer list moves its focus on a swipe and clicks the focused
   * item on a tap.
   */
  public fun touchpad(
    gesture: String = "tap",
    display: Int? = null,
    settle: Boolean = true,
    on: AppSimulatorDevice = device,
  ): JsonObject {
    val reply = command("touchpad", "gesture" to gesture, *at(display), on = on)
    // The display the stroke went to: the glasses' by default.
    if (settle) waitStill(ms = 1500, display = reply.int("display") ?: display, on = on)
    return reply
  }

  /** Presses [key] (`"ENTER"`, `"DPAD_DOWN"`, a key code) on [display]'s focused window. */
  public fun key(
    key: Any,
    settle: Boolean = true,
    display: Int? = null,
    on: AppSimulatorDevice = device,
  ): JsonObject {
    val reply = command("key", "key" to key, *at(display), on = on)
    if (settle) waitStill(ms = 1500, display = display, on = on)
    return reply
  }

  /** Swipes up (scrolling content down) until [label] is shown. */
  public fun scrollTo(
    label: String,
    maxSwipes: Int = 8,
    display: Int? = null,
    on: AppSimulatorDevice = device,
  ): List<JsonObject> {
    repeat(maxSwipes + 1) {
      val nodes = find(label, display, on)
      if (nodes.isNotEmpty()) return nodes
      val info = info(display, on)
      val w = info.int("width") ?: 540
      val h = info.int("height") ?: 960
      command(
        "swipe",
        "x1" to w / 2,
        "y1" to h * 8 / 10,
        "x2" to w / 2,
        "y2" to h * 3 / 10,
        *at(display),
        on = on,
      )
      waitStill(1500, display, on)
    }
    error("\"$label\" is not shown after $maxSwipes swipes")
  }

  /**
   * Types into the focused field. [replace] empties it first (a pre-filled URL field), in the
   * simulator: no select-all or Delete to send.
   */
  public fun typeText(
    text: String,
    display: Int? = null,
    on: AppSimulatorDevice = device,
    replace: Boolean = false,
  ): JsonObject {
    val args = if (replace) arrayOf<Pair<String, Any?>>("replace" to true) else emptyArray()
    return command("text", "text" to text, *args, *at(display), on = on)
  }

  /** The app's browser on [on], in this run's `--browser` mode: see [Browser]. */
  public fun browser(on: AppSimulatorDevice = device): Browser = Browser(this, on)

  /** Back, as the system delivers it. */
  public fun back(display: Int? = null, on: AppSimulatorDevice = device) {
    command("back", *at(display), on = on)
    waitStill(2000, display, on)
  }

  /** A PNG of [display]'s screen at [file], directories made. */
  public fun screenshot(
    file: File,
    display: Int? = null,
    on: AppSimulatorDevice = device,
  ): File {
    file.absoluteFile.parentFile?.mkdirs()
    command("screenshot", "path" to file.absolutePath, *at(display), on = on)
    return file
  }

  /** The activity on top of [display]. */
  public fun activity(display: Int? = null, on: AppSimulatorDevice = device): String? =
    info(display, on).string("activity")

  // -- system ----------------------------------------------------------------------------------

  /** `permissions`: `"policy" to "grant"`, `"grant" to listOf(…)`, `"answer" to …`. */
  public fun permissions(
    vararg args: Pair<String, Any?>,
    on: AppSimulatorDevice = device,
  ): JsonObject = command("permissions", *args, on = on)

  /**
   * The runtime findings after [since] (a `seq`; pass the answer's `next`), with [scan] judging the
   * screen first. Off until the launch's `--findings` (or a `findings` command's `enable`) turns a
   * rule on; each names the rule it broke and the Android skill that fixes it.
   */
  public fun findings(
    since: Int = 0,
    scan: Boolean = false,
    on: AppSimulatorDevice = device,
  ): List<JsonObject> =
    command("findings", "since" to since, "scan" to scan, on = on)["findings"]
      ?.jsonArray
      .orEmpty()
      .map { it.jsonObject }

  /** The notifications posted and showing. */
  public fun notifications(on: AppSimulatorDevice = device): List<JsonObject> =
    command("notifications", on = on)["notifications"]?.jsonArray.orEmpty().map { it.jsonObject }

  /** The first notification whose title or text contains [text]; fails after [timeoutMillis]. */
  public fun awaitNotification(
    text: String,
    timeoutMillis: Long = 15_000,
    on: AppSimulatorDevice = device,
  ): JsonObject {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (true) {
      notifications(on)
        .firstOrNull { text in it.string("title").orEmpty() || text in it.string("text").orEmpty() }
        ?.let {
          return it
        }
      check(System.currentTimeMillis() < deadline) {
        "no notification \"$text\"; showing ${notifications(on).map { it.string("title") }}"
      }
      command("wait", "ms" to 1000, on = on)
    }
  }

  private val closers = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

  /** Runs [action] when the session closes, after its events stop: a device peer's worker ends. */
  internal fun onClose(action: () -> Unit) {
    closers += action
  }

  override fun close() {
    try {
      session.close()
    } finally {
      log.close()
      for (action in closers) {
        runCatching(action).onFailure { System.err.println("simulator-testing: close hook: $it") }
      }
      closers.clear()
    }
  }
}

/**
 * The events a session reports, in order, and the handlers told of each on a thread of their own.
 * [Simulator.start] fills one from the launcher's `onEvent`; a test of code built on [Simulator]
 * fills its own.
 */
public class EventLog {
  private val events = mutableListOf<JsonObject>()
  private val lock = Object()
  internal val handlers = java.util.concurrent.CopyOnWriteArrayList<(JsonObject) -> Unit>()
  private val dispatch = Executors.newSingleThreadExecutor { r ->
    Thread(r, "simulator-events").apply { isDaemon = true }
  }

  /** Records [event] from [device], adding its `device` when the event has none. */
  public fun add(device: AppSimulatorDevice, event: JsonObject) {
    val tagged =
      if ("device" in event) event else JsonObject(event + ("device" to JsonPrimitive(device.id)))
    synchronized(lock) {
      events += tagged
      lock.notifyAll()
    }
    dispatch.execute {
      for (handler in handlers) {
        runCatching { handler(tagged) }
          .onFailure { System.err.println("simulator-testing: event handler failed: $it") }
      }
    }
  }

  internal fun snapshot(): List<JsonObject> = synchronized(lock) { events.toList() }

  internal fun size(): Int = synchronized(lock) { events.size }

  internal fun await(since: Int, timeoutMillis: Long, match: (JsonObject) -> Boolean): JsonObject? {
    val deadline = System.currentTimeMillis() + timeoutMillis
    synchronized(lock) {
      while (true) {
        events.drop(since).firstOrNull(match)?.let {
          return it
        }
        val left = deadline - System.currentTimeMillis()
        if (left <= 0) return null
        lock.wait(left)
      }
    }
  }

  internal fun close() {
    dispatch.shutdown()
  }
}

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

/** A command's `display` argument, or none: the default display. */
private fun at(display: Int?): Array<Pair<String, Any?>> =
  if (display == null) emptyArray() else arrayOf("display" to display)

private fun selectors(label: String): List<Pair<String, String>> =
  listOf("text" to label, "desc" to label, "textContains" to label, "descContains" to label)

private fun walk(node: JsonElement, out: MutableList<JsonObject>) {
  when (node) {
    is JsonObject -> {
      if ("bounds" in node) out += node
      node.values.forEach { walk(it, out) }
    }
    is JsonArray -> node.forEach { walk(it, out) }
    else -> Unit
  }
}

/** A Kotlin value as JSON: null, strings, numbers, booleans, lists, maps, or JSON as is. */
internal fun json(value: Any?): JsonElement =
  when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is ByteArray -> JsonPrimitive(value.joinToString("") { "%02x".format(it) })
    is Iterable<*> -> JsonArray(value.map(::json))
    is Array<*> -> JsonArray(value.map(::json))
    is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to json(v) })
    else -> throw IllegalArgumentException("not JSON: $value (${value::class})")
  }
