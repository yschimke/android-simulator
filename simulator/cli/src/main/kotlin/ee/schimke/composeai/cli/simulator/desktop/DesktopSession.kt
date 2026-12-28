package ee.schimke.composeai.cli.simulator.desktop

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `android-simulator --desktop`: one app as a desktop app. The simulator JVM runs headless behind
 * the usual supervisor, writing its frames to [frames]; this process is the shell around it, with
 * the window ([DesktopWindow]), the broker for what the app asks of the host ([DesktopBroker]) and
 * the app's saved data ([profile]).
 *
 * The shell is a client of the simulator's control channel like an agent: its commands carry
 * `desktop-<n>` ids, and their replies stay here. Everything else the simulator says goes on to
 * [agentOutput] when an agent drives the same session (`--desktop --control stdio`), so a person
 * and an agent can share the app; the shell answers the pickers and handoffs either way.
 */
internal class DesktopSession(
  private val frames: File,
  private val profile: DesktopProfile?,
  links: String,
  initialTitle: String,
  initialWidthDp: Int,
  initialHeightDp: Int,
  /** An agent's stdout, with `--control stdio`; null for none. */
  private val agentOutput: ((String) -> Unit)?,
  private val log: (String) -> Unit,
  /**
   * `--browser host`: the broker that opens the app's web links in the host's Chromium and hands
   * back what its pages return, made with the session's way of sending commands; null for the
   * shell's own handling (the host's default browser, per `links`).
   */
  browser: ((DeviceLink) -> ee.schimke.composeai.cli.simulator.browser.BrowserBroker)? = null,
  /** How often the app's data is saved while it runs; 0 for only on close. */
  private val saveIntervalMs: Long = DEFAULT_SAVE_INTERVAL_MS,
  /**
   * With a sandboxed simulator, where files picked on the host are copied for it to read, since it
   * cannot read them where they are: a directory only the shell writes, read-only in the sandbox,
   * so the app cannot plant a link for the shell to write through. Null unsandboxed.
   */
  private val inbox: File? = null,
  /** How a file of the app's is copied out to the host ([DesktopBroker]'s `copyOut`). */
  private val copyOut: ((File, File) -> Unit)? = null,
  /**
   * The sandboxed app's network: the shell's proxy, started with the session, asking [approvals]
   * (null without `--host-approval`) about hosts off its list.
   */
  private val proxy:
    ((
      onBlocked: (String) -> Unit,
      approvals: ee.schimke.composeai.simulator.launch.sandbox.HostApprovals?,
    ) -> ee.schimke.composeai.simulator.launch.sandbox.SandboxProxy)? =
    null,
  /**
   * `--host-approval`: `ask` or `agent` ([DesktopHostApprovals]); null to refuse unlisted hosts.
   */
  hostApproval: String? = null,
  /** The app's launcher icon at a few sizes, for the window and the dock; none for Java's. */
  icons: List<java.awt.Image> = emptyList(),
  /** What the APK uses that the simulator cannot run or only simulates ([ApkBlockers]). */
  private val blockers: List<ee.schimke.composeai.cli.simulator.ApkBlockers.Finding> = emptyList(),
  /**
   * The window, made for this session: the app's resizable [DesktopWindow] when null, else the desk
   * clock's ([DeskClockWindow], [StillWriter]).
   */
  windowFactory: ((DesktopInput) -> ShellWindow)? = null,
  /**
   * The desk clock's complications ([DeskClockComplications]), made once the face is set with the
   * session's way of sending commands; null for an app.
   */
  private val deskClockComplications:
    ((send: (JsonObject) -> CompletableFuture<JsonObject>) -> DeskClockComplications)? =
    null,
  /** The desk clock's face style ([DeskClockStyle]), made once the face is set; null for an app. */
  private val deskClockStyle:
    ((send: (JsonObject) -> CompletableFuture<JsonObject>) -> DeskClockStyle)? =
    null,
  /** The app's display is AI glasses' (a Glimmer app): [DesktopWindow]'s `glasses`. */
  private val glasses: Boolean = false,
  /**
   * Where the simulator streams the connected glasses' display (a glasses app's phone half), for a
   * [GlassesWindow] beside the app's; null for no glasses.
   */
  private val glassesFrames: File? = null,
  /** The shell plays the app's sound, which its own JVM cannot from where it runs. */
  sound: Boolean = false,
  /** `--record <scenario.yaml>`: records user inputs and events as a scenario. */
  private val recordFile: File? = null,
  /** Starting `--state` sections to capture alongside the recorded scenario. */
  private val initialRecordState: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
) : DesktopInput {

  /** Sends a line to the simulator after every command before it: the supervisor's `submit`. */
  lateinit var submit: (String) -> Unit
  /** Ends the simulator: the supervisor's `close`. */
  lateinit var end: () -> Unit

  private val ids = AtomicLong(1)
  private val replies = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
  private val link = DeviceLink(::send)
  private val sound = if (sound) DesktopSound(::send, log) else null
  /** `--browser host`'s broker, which takes the app's web links before [broker] does. */
  val browserBroker = browser?.invoke(link)
  @Volatile private var title = initialTitle
  private val recordingFlushed = AtomicBoolean(false)
  private val recordExecutor =
    if (recordFile != null) {
      Executors.newSingleThreadExecutor { r ->
        Thread(r, "scenario-recorder").apply { isDaemon = true }
      }
    } else null
  private val recorder = recordFile?.let { file ->
    ee.schimke.composeai.simulator.scenario.ScenarioRecorder(
      name = file.nameWithoutExtension,
      query = { cmd -> runCatching { send(cmd).get(1500, TimeUnit.MILLISECONDS) }.getOrNull() },
      initialState = initialRecordState,
    )
  }
  @Volatile private var pendingDownHierarchy: CompletableFuture<JsonObject>? = null
  private val window: ShellWindow =
    windowFactory?.invoke(this)
      ?: DesktopWindow(frames, initialTitle, initialWidthDp, initialHeightDp, this, icons, glasses)

  /** The glasses' display, once the simulator has said which it is. */
  @Volatile private var glassesDisplay: Int? = null
  private val glassesWindow = glassesFrames?.let {
    GlassesWindow(
      it,
      "Glasses — $initialTitle",
      input =
        object : GlassesWindow.Input {
          override fun touch(action: String, x: Int, y: Int) {
            val display = glassesDisplay ?: return
            fire(
              buildJsonObject {
                put("cmd", "touch")
                put("action", action)
                put("x", x)
                put("y", y)
                put("display", display)
              },
            )
          }

          override fun touchpad(gesture: String) = this@DesktopSession.touchpad(gesture)

          override fun back() {
            val display = glassesDisplay ?: return
            fire(
              buildJsonObject {
                put("cmd", "back")
                put("display", display)
              },
            )
          }
        },
    )
  }
  private val desktopHost = AwtDesktopHost({ window.owner }, window::notice)
  private val broker =
    DesktopBroker(
      desktopHost,
      link,
      links = links,
      appName = { title },
      stage = ::stage,
      copyOut = copyOut ?: DesktopBroker::copyAtomically,
    )
  private val staged = AtomicLong()
  /** `--host-approval`'s decisions, when the app has a proxy to make them for. */
  private val hostApprovals =
    hostApproval
      ?.takeIf { proxy != null }
      ?.let { DesktopHostApprovals(it, desktopHost, { title }, agentOutput) }
  private val network =
    proxy?.invoke(
      { host -> window.notice("Blocked the app's connection to $host") },
      hostApprovals?.approvals,
    )

  /** A message for the window's status line, shown for a few seconds. */
  fun notice(message: String) = window.notice(message)

  /**
   * The `hosts` control command ([DesktopHostApprovals.command]): the hosts decided this session,
   * and `allow` / `deny` / `forget` to change them.
   */
  fun hosts(json: JsonObject): JsonObject =
    hostApprovals?.command(json, network)
      ?: throw IllegalStateException(
        "hosts decides a sandboxed --desktop app's hosts; launch with --host-approval ask or agent",
      )

  /** A picked host file, where the simulator can read it ([inbox]). */
  private fun stage(file: File): File {
    val inbox = inbox ?: return file
    val dir = File(inbox, "${staged.incrementAndGet()}").also(File::mkdirs)
    return File(dir, file.name).also {
      java.nio.file.Files.copy(
        file.toPath(),
        it.toPath(),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
      )
    }
  }

  private val saver = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "desktop-profile").apply { isDaemon = true }
  }
  private val closing = AtomicBoolean(false)
  @Volatile private var ready = false
  @Volatile private var lastResize: Triple<Int, Int, Int>? = null
  @Volatile private var lastSave: JsonObject? = null

  fun start() {
    window.show()
    glassesWindow?.show(window.owner)
    if (profile != null && saveIntervalMs > 0) {
      saver.scheduleWithFixedDelay(
        { if (ready && !closing.get()) save() },
        saveIntervalMs,
        saveIntervalMs,
        TimeUnit.MILLISECONDS,
      )
    }
  }

  /** A line the simulator printed (through the supervisor): a reply of the shell's, or not. */
  fun onLine(line: String) {
    if (line.contains(REPLY_MARKER)) {
      val json = parse(line) ?: return
      val id = (json["id"] as? JsonPrimitive)?.contentOrNull
      val future = id?.let(replies::remove)
      if (future != null) {
        if (json["ok"]?.jsonPrimitive?.booleanOrNull == true) {
          future.complete(json["result"] as? JsonObject ?: JsonObject(emptyMap()))
        } else {
          future.completeExceptionally(
            IllegalStateException((json["error"] as? JsonPrimitive)?.contentOrNull ?: line),
          )
        }
        return
      }
    }
    agentOutput?.invoke(line)
    if (!line.contains(EVENT_MARKER)) return
    // Most events are logcat lines: parse only the ones the shell acts on.
    if (INTERESTING.none { line.contains(it) }) return
    val json = parse(line) ?: return
    recorder?.let { rec -> recordExecutor?.execute { rec.onEvent(json) } }
    when ((json["event"] as? JsonPrimitive)?.contentOrNull) {
      "ready" -> {
        ready = true
        sound?.start()
        // The window may have been sized by the window manager before the app was there; a
        // foldable keeps its own screens ([readDisplay] finds out which it is first).
        readDisplay {
          val size = window.panelSizeDp()
          if (window.resizesDevice && size.width > 0 && size.height > 0) {
            resize(size.width, size.height, window.dpi)
          }
        }
        if (glassesWindow != null) findGlasses()
        resumeHandedOver()
        // The control panels there are: each shows in the Controls window, which opens by itself
        // once the app uses one. Off this thread, which carries the reply.
        send(buildJsonObject { put("cmd", "controls") }).whenComplete { result, _ ->
          (result?.get("panels") as? kotlinx.serialization.json.JsonArray)?.forEach {
            (it as? JsonObject)?.let(window::controls)
          }
        }
        val unavailable = blockers.filter {
          it.status == ee.schimke.composeai.cli.simulator.ApkBlockers.Status.UNAVAILABLE
        }
        if (unavailable.isNotEmpty()) {
          window.notice(
            "Won't work here: " +
              unavailable
                .joinToString(", ") { it.name }
                .let { if (it.length > 90) it.take(87) + "…" else it },
          )
        }
      }
      "activity" ->
        (json["title"] as? JsonPrimitive)
          ?.contentOrNull
          ?.takeIf { it.isNotBlank() }
          ?.let {
            title = it
            window.setTitle(it)
          }
      "screen" -> (json["state"] as? JsonPrimitive)?.contentOrNull?.let(window::screenState)
      "fold" -> hinge(Hinge.parse(json, System.nanoTime()))
      "controls" -> (json["panel"] as? JsonObject)?.let(window::controls)
      "watchface" ->
        if (
          (deskClockComplications != null || deskClockStyle != null) &&
            (json["state"] as? JsonPrimitive)?.contentOrNull == "set" &&
            complicationsStarted.compareAndSet(false, true)
        ) {
          val width = json["width"]?.jsonPrimitive?.intOrNull ?: 0
          // Off this thread, which carries the replies the two wait for: the style first, as a
          // flavor brings its own complications, then the slots.
          Thread(
              {
                deskClockStyle?.invoke(::send)?.let { made ->
                  style = made
                  runCatching { made.start() }.onFailure { log("android-simulator: style: $it") }
                }
                deskClockComplications?.invoke(::send)?.let { made ->
                  complications = made
                  made.start(width)
                }
              },
              "desk-clock-face",
            )
            .apply { isDaemon = true }
            .start()
        }
      else -> if (browserBroker?.onEvent(json) != true) broker.onEvent(json)
    }
  }

  private val complicationsStarted = AtomicBoolean(false)

  /** The desk clock's complications, once its face is set. */
  @Volatile private var complications: DeskClockComplications? = null

  override fun complications(): DeskClockComplications? = complications

  /** The desk clock's face style, once its face is set. */
  @Volatile private var style: DeskClockStyle? = null

  override fun style(): DeskClockStyle? = style

  // ---- the desk clock's -------------------------------------------------------------------------

  override fun ambient(on: Boolean) =
    fire(
      buildJsonObject {
        put("cmd", "ambient")
        put("value", on)
      },
    )

  override fun faceTap(x: Int, y: Int) =
    fire(
      buildJsonObject {
        put("cmd", "watchface")
        put("op", "tap")
        put("x", x)
        put("y", y)
      },
    )

  override fun home() = fire(buildJsonObject { put("cmd", "home") })

  override fun control(panel: String, key: String, value: JsonPrimitive) {
    send(
        buildJsonObject {
          put("cmd", "controls")
          put("op", "set")
          put("panel", panel)
          put("key", key)
          put("value", value)
        },
      )
      .whenComplete { result, error ->
        if (error != null) window.notice("$panel: ${error.message}")
        else (result?.get("panel") as? JsonObject)?.let(window::controls)
      }
  }

  override fun controlDocument(panel: String): ByteArray? = runCatching {
    val reply =
      send(
          buildJsonObject {
            put("cmd", "controls")
            put("op", "document")
            put("panel", panel)
          },
        )
        .get(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    (reply["document"] as? JsonPrimitive)?.contentOrNull?.let(java.util.Base64.getDecoder()::decode)
  }
    .getOrNull()

  override fun logcat(since: Int, tail: Int?, generation: Int?): JsonObject? = runCatching {
    send(
        buildJsonObject {
          put("cmd", "logcat")
          put("op", "dump")
          put("since", since)
          tail?.let { put("tail", it) }
          generation?.let { put("generation", it) }
        },
      )
      .get(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
  }
    .getOrNull()

  /**
   * An agent's commands (`--control stdio`), ending as the window's close button does: when the
   * agent closes its input, the app's data is saved before the simulator ends. (Ending the input
   * outright would stop the simulator first.)
   */
  fun agentInput(input: java.io.Reader): java.io.Reader =
    object : java.io.Reader() {
      override fun read(buffer: CharArray, offset: Int, length: Int): Int {
        val n = input.read(buffer, offset, length)
        if (n >= 0) return n
        closing()
        // The close ends the process; until then there is nothing more to read.
        Thread.sleep(Long.MAX_VALUE)
        return -1
      }

      override fun close() = input.close()
    }

  /**
   * The `desktop` control command: the window's frame stats, where its panel is on the screen, and
   * the profile; `size` (`widthDp`, `heightDp`) sizes the window as dragging its edge does, `save`
   * starts saving the app's data (the next answer's `lastSave` says how it went), `sync` copies
   * saved documents out now, and `close` closes the window as its close button does. `screenshot`
   * saves the screen as a PNG (`screenshot` in the answer is its path), and `record` starts
   * (`true`) or stops (`false`) a recording (`recording` is its path), as the Device menu does.
   */
  fun command(json: JsonObject): JsonObject {
    if (json["close"]?.jsonPrimitive?.booleanOrNull == true) {
      closing()
      return buildJsonObject { put("closing", true) }
    }
    // `complication`: {"slot": <id>, "choice": "weather" | "battery" | "sun" | "none" |
    // "default" | "<package>/<class>[@<type>]"}, as the right-click menu chooses.
    (json["complication"] as? JsonObject)?.let { c ->
      val made = complications ?: throw IllegalStateException("complications are the desk clock's")
      val slot = c["slot"]?.jsonPrimitive?.intOrNull
      val choice = (c["choice"] as? JsonPrimitive)?.contentOrNull
      require(slot != null && choice != null) { "desktop complication takes slot and choice" }
      made.choose(slot, choice)
    }
    // `style`: {"setting": <id>, "option": <id>} | {"flavor": <id>} | {"reset": true}, as the
    // right-click menu's Style does.
    (json["style"] as? JsonObject)?.let { c ->
      val made = style ?: throw IllegalStateException("styles are the desk clock's")
      val setting = (c["setting"] as? JsonPrimitive)?.contentOrNull
      val option = (c["option"] as? JsonPrimitive)?.contentOrNull
      val flavor = (c["flavor"] as? JsonPrimitive)?.contentOrNull
      when {
        c["reset"]?.jsonPrimitive?.booleanOrNull == true -> made.reset()
        flavor != null -> made.chooseFlavor(flavor)
        setting != null && option != null -> made.choose(setting, option)
        else ->
          throw IllegalArgumentException("desktop style takes setting and option, flavor, or reset")
      }
    }
    (json["size"] as? JsonObject)?.let { size ->
      val width = size["widthDp"]?.jsonPrimitive?.intOrNull
      val height = size["heightDp"]?.jsonPrimitive?.intOrNull
      require(width != null && height != null && width > 0 && height > 0) {
        "desktop size takes widthDp and heightDp"
      }
      window.resizePanel(width, height)
    }
    // In the background: this runs on the simulator's command thread, which the save's own
    // `snapshotData` goes through. `lastSave` says how it went.
    val saving = json["save"]?.jsonPrimitive?.booleanOrNull == true && profile != null
    if (saving) saver.execute(::save)
    if (json["sync"]?.jsonPrimitive?.booleanOrNull == true) broker.syncMirrors()
    val screenshot =
      if (json["screenshot"]?.jsonPrimitive?.booleanOrNull == true) {
        window.saveScreenshot() ?: throw IllegalStateException("there is no frame to save yet")
      } else null
    val recording =
      when (json["record"]?.jsonPrimitive?.booleanOrNull) {
        true -> window.startRecording() ?: throw IllegalStateException("could not start recording")
        false -> window.stopRecording()
        null -> null
      }
    return buildJsonObject {
      screenshot?.let { put("screenshot", it.path) }
      recording?.let { put("recording", it.path) }
      for ((key, value) in window.stats()) {
        when (value) {
          is Number -> put(key, JsonPrimitive(value))
          else -> put(key, value.toString())
        }
      }
      val size = window.panelSizeDp()
      put("widthDp", size.width)
      put("heightDp", size.height)
      put("dpi", window.dpi)
      put("scale", window.scale)
      window.panelOnScreen()?.let {
        put("panelX", it.x)
        put("panelY", it.y)
      }
      put("profile", profile?.dir?.path)
      if (saving) put("saving", true)
      lastSave?.let { put("lastSave", it) }
      put("mirrors", broker.mirrors.size)
      put("blockers", ee.schimke.composeai.cli.simulator.ApkBlockers.toJson(blockers))
      complications?.let { put("complications", it.describe()) }
      style?.let { put("style", it.describe()) }
      for ((key, value) in window.describe()) put(key, describedJson(value))
      hostApprovals?.let { put("hostApproval", it.describe(network)) }
      network?.let { proxy ->
        put(
          "network",
          buildJsonObject {
            for ((host, stats) in proxy.hosts.toSortedMap()) {
              put(
                host,
                buildJsonObject {
                  put("connections", stats.connections)
                  put("refused", stats.refused)
                },
              )
            }
          },
        )
      }
    }
  }

  // ---- DesktopInput ---------------------------------------------------------------------------

  /** A move still on its way: later moves replace the one waiting behind it. */
  private val moveInFlight = AtomicBoolean(false)
  @Volatile private var nextMove: Pair<Int, Int>? = null

  override fun touch(action: String, x: Int, y: Int) {
    if (action == "move") {
      recorder?.let { rec ->
        val cmd = buildJsonObject {
          put("cmd", "touch")
          put("action", "move")
          put("x", x)
          put("y", y)
        }
        recordExecutor?.execute { rec.onCommand(cmd) }
      }
      nextMove = x to y
      if (moveInFlight.compareAndSet(false, true)) sendMove()
      return
    }
    nextMove = null
    val cmd = buildJsonObject {
      put("cmd", "touch")
      put("action", action)
      put("x", x)
      put("y", y)
    }
    recorder?.let { rec ->
      if (action == "down") {
        val hFuture = send(buildJsonObject { put("cmd", "hierarchy") })
        pendingDownHierarchy = hFuture
        recordExecutor?.execute {
          val h = runCatching { hFuture.get(1500, TimeUnit.MILLISECONDS) }.getOrNull()
          rec.onCommand(cmd, preHierarchy = h)
        }
      } else {
        val hFuture = pendingDownHierarchy
        pendingDownHierarchy = null
        recordExecutor?.execute {
          val h = hFuture?.let { runCatching { it.get(1500, TimeUnit.MILLISECONDS) }.getOrNull() }
          rec.onCommand(cmd, preHierarchy = h)
        }
      }
    }
    fire(cmd)
  }

  private fun sendMove() {
    val (x, y) =
      nextMove
        ?: run {
          moveInFlight.set(false)
          return
        }
    nextMove = null
    send(
        buildJsonObject {
          put("cmd", "touch")
          put("action", "move")
          put("x", x)
          put("y", y)
        },
      )
      .whenComplete { _, _ -> if (nextMove != null) sendMove() else moveInFlight.set(false) }
  }

  override fun longPress(x: Int, y: Int) {
    val cmd = buildJsonObject {
      put("cmd", "longPress")
      put("x", x)
      put("y", y)
    }
    recordInput(cmd)
    fire(cmd)
  }

  override fun scroll(x: Int, y: Int, vscroll: Double, hscroll: Double) {
    val cmd = buildJsonObject {
      put("cmd", "scroll")
      put("x", x)
      put("y", y)
      put("vscroll", vscroll)
      put("hscroll", hscroll)
    }
    recordInput(cmd)
    fire(cmd)
  }

  override fun text(text: String) {
    val cmd = buildJsonObject {
      put("cmd", "text")
      put("text", text)
    }
    recordInput(cmd)
    fire(cmd)
  }

  override fun key(key: KeyMapping.Key) {
    val command = buildJsonObject {
      put("cmd", "key")
      put("key", key.name)
      if (key.meta.isNotEmpty()) {
        put("meta", kotlinx.serialization.json.JsonArray(key.meta.map(::JsonPrimitive)))
      }
    }
    recordInput(command)
    // A paste pastes what the host's clipboard holds now, not when the window was focused.
    if (key.name == "V" && "ctrl" in key.meta) {
      broker.syncClipboard().whenComplete { _, _ -> fire(command) }
    } else fire(command)
  }

  private fun recordInput(cmd: JsonObject) {
    val rec = recorder ?: return
    recordExecutor?.execute { rec.onCommand(cmd) }
  }

  /** The device's hinge, while it is a foldable: its display is its own, not the window's. */
  @Volatile private var foldable = false

  private fun hinge(state: Hinge?) {
    foldable = state != null
    window.hinge(state)
  }

  override fun fold(value: String) =
    fire(
      buildJsonObject {
        put("cmd", "fold")
        put("value", value)
      },
    )

  override fun rotate() = fire(buildJsonObject { put("cmd", "rotate") })

  override fun request(command: JsonObject, done: (JsonObject?, String?) -> Unit) {
    recordInput(command)
    send(command).whenComplete { result, error ->
      val failed =
        error?.let { (it.cause ?: it).message ?: "$it" }
          ?: (result?.get("error") as? JsonPrimitive)?.contentOrNull
      done(result.takeIf { failed == null }, failed)
    }
  }

  override fun resize(widthDp: Int, heightDp: Int, dpi: Int) {
    // A foldable's screens are its own: the window follows them rather than setting them.
    if (!ready || foldable) return
    val size = Triple(widthDp, heightDp, dpi)
    if (size == lastResize) return
    lastResize = size
    fire(
      buildJsonObject {
        put("cmd", "resize")
        put("widthDp", widthDp)
        put("heightDp", heightDp)
        put("density", "${dpi}dpi")
      },
    )
  }

  /**
   * A touchpad stroke on the glasses: the simulator plays it on the glasses' display, the connected
   * glasses' or (a Glimmer app's) the app's own.
   */
  override fun touchpad(gesture: String) =
    fire(
      buildJsonObject {
        put("cmd", "touchpad")
        put("gesture", gesture)
      },
    )

  /** Which display the connected glasses are, by the name the glasses connect it with. */
  private fun findGlasses() {
    send(buildJsonObject { put("cmd", "displays") }).whenComplete { result, _ ->
      val displays = result?.get("displays") as? kotlinx.serialization.json.JsonArray
      glassesDisplay =
        displays
          ?.mapNotNull { it as? JsonObject }
          ?.firstOrNull { (it["name"] as? JsonPrimitive)?.contentOrNull == GLASSES_DISPLAY_NAME }
          ?.get("id")
          ?.jsonPrimitive
          ?.intOrNull
    }
  }

  override fun nightMode(on: Boolean) =
    fire(
      buildJsonObject {
        put("cmd", "uimode")
        put("night", if (on) "yes" else "no")
      },
    )

  override fun fontScale(scale: Double) =
    fire(
      buildJsonObject {
        put("cmd", "fontScale")
        put("value", scale)
      },
    )

  /**
   * The device's dark theme and font size, for the window's menus, and its hinge when it is a
   * foldable; then [then], told or not.
   */
  private fun readDisplay(then: () -> Unit = {}) {
    send(buildJsonObject { put("cmd", "display") }).whenComplete { result, _ ->
      result?.let { hinge(Hinge.parse(it["hinge"] as? JsonObject, System.nanoTime())) }
      then()
      result ?: return@whenComplete
      val night = result["night"]?.jsonPrimitive?.booleanOrNull ?: return@whenComplete
      val scale = result["fontScale"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 1.0
      window.displaySettings(night, scale)
    }
  }

  override fun focusGained() {
    if (ready) broker.syncClipboard()
  }

  override fun closing() {
    if (!closing.compareAndSet(false, true)) return
    window.notice("Saving…")
    Thread(
        {
          if (ready && profile != null) save()
          flushRecording()
          broker.close()
          browserBroker?.close()
          complications?.close()
          style?.close()
          network?.close()
          sound?.close()
          hostApprovals?.close()
          saver.shutdownNow()
          glassesWindow?.close()
          window.close()
          end()
        },
        "desktop-close",
      )
      .start()
  }

  /** Drains the recorder queue and writes the recorded scenario (and state fixture) once. */
  fun flushRecording() {
    val file = recordFile ?: return
    val rec = recorder ?: return
    if (!recordingFlushed.compareAndSet(false, true)) return
    recordExecutor?.shutdown()
    runCatching { recordExecutor?.awaitTermination(5, TimeUnit.SECONDS) }
    val result = rec.writeTo(file)
    log(
      "android-simulator: recorded ${result.stepCount} step(s) to ${file.path}" +
        if (result.stateYaml != null) " (+ ${file.nameWithoutExtension}.state.yaml)" else "",
    )
  }

  // ---- moving to and from the browser ---------------------------------------------------------

  /** Where this app came from, when a simulator server's ([DesktopProfile.originFile]). */
  // A function, not a property: the window, built before this class's initializers run, asks for
  // it as it makes its menus. The file is small and read rarely.
  private fun origin(): JsonObject? =
    profile
      ?.originFile
      ?.takeIf { it.isFile }
      ?.let { runCatching { parse(it.readText()) }.getOrNull() }

  override val browserOrigin: String?
    get() = (origin()?.get("server") as? JsonPrimitive)?.contentOrNull

  /**
   * The screen and display settings a handoff left ([DesktopProfile.resumeFile]), once the app is
   * up: its data was restored at launch, from the profile.
   */
  private fun resumeHandedOver() {
    val file = profile?.resumeFile?.takeIf { it.isFile } ?: return
    val resume = runCatching { parse(file.readText()) }.getOrNull()
    file.delete()
    resume ?: return
    (resume["night"] as? JsonPrimitive)?.booleanOrNull?.let(::nightMode)
    (resume["fontScale"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.let(::fontScale)
    val activity = (resume["activity"] as? JsonPrimitive)?.contentOrNull
    val state = (resume["savedState"] as? JsonPrimitive)?.contentOrNull
    val pkg = (resume["package"] as? JsonPrimitive)?.contentOrNull
    if (pkg != null && activity != null && state != null) {
      send(
          buildJsonObject {
            put("cmd", "startActivity")
            put("forceStop", true)
            put(
              "intent",
              buildJsonObject {
                put(
                  "component",
                  if (activity.startsWith(".")) "$pkg/$pkg$activity" else "$pkg/$activity",
                )
              },
            )
            put("savedState", state)
          },
        )
        .whenComplete { _, e ->
          window.notice(
            if (e == null) "Resumed where you left off in the browser"
            else "Restored the app's data; could not restore its screen: ${e.message}",
          )
        }
    } else window.notice("Restored the app's data from the browser")
  }

  /**
   * Continue in the browser: the app's data (saved now), its screen and display settings go to the
   * server it came from, which a new session there starts from (`?resume=<code>`).
   */
  override fun continueInBrowser() {
    val o = origin() ?: return
    val server = (o["server"] as? JsonPrimitive)?.contentOrNull ?: return
    val appId = (o["appId"] as? JsonPrimitive)?.contentOrNull ?: return
    val device = (o["device"] as? JsonPrimitive)?.contentOrNull ?: return
    window.notice("Saving the app's state for the browser…")
    Thread(
        {
          runCatching {
            // The current data or none: an older snapshot would resume a stale app there.
            if (profile != null && !save()) {
              val why = (lastSave?.get("error") as? JsonPrimitive)?.contentOrNull
              error("could not save the app's data ($why)")
            }
            val snapshot = profile?.snapshot?.takeIf { it.isDirectory }
            val zip = snapshot?.let(ee.schimke.composeai.simulator.launch.AppDataArchive::zip)
            val saved = runCatching {
              send(buildJsonObject { put("cmd", "savedState") }).get(30, TimeUnit.SECONDS)
            }
              .getOrNull()
            val display = runCatching {
              send(buildJsonObject { put("cmd", "display") }).get(10, TimeUnit.SECONDS)
            }
              .getOrNull()
            val body = buildJsonObject {
              put("kind", "resume")
              put("appId", appId)
              // One device runs here: the session there runs that device alone.
              put("mode", device)
              (o["version"] as? JsonPrimitive)?.contentOrNull?.let { put("version", it) }
              put(
                "devices",
                kotlinx.serialization.json.buildJsonArray {
                  add(
                    buildJsonObject {
                      put("device", device)
                      saved?.get("activity")?.let { put("activity", it) }
                      saved?.get("savedState")?.let { put("savedState", it) }
                      display?.get("night")?.let { put("night", it) }
                      (display?.get("fontScale") as? JsonPrimitive)
                        ?.contentOrNull
                        ?.toDoubleOrNull()
                        ?.let { put("fontScale", it) }
                      zip?.let { put("data", java.util.Base64.getEncoder().encodeToString(it)) }
                    },
                  )
                },
              )
            }
            val url = ee.schimke.composeai.cli.simulator.remote.RemoteServer.normalizeUrl(server)
            val remote =
              ee.schimke.composeai.cli.simulator.remote.RemoteServer(
                url,
                ee.schimke.composeai.cli.simulator.remote
                  .RemoteCommand(emptyList(), launchLocal = {})
                  .auth(url, emptyList()),
              )
            val code =
              (remote.uploadResume(appId, body)["code"] as? JsonPrimitive)?.contentOrNull
                ?: error("the server gave no code")
            val page =
              "$url/simulator/${java.net.URLEncoder.encode(appId, Charsets.UTF_8)}" +
                "?resume=${java.net.URLEncoder.encode(code, Charsets.UTF_8)}"
            java.awt.Desktop.getDesktop().browse(java.net.URI(page))
          }
            .onSuccess {
              window.notice("Opened in your browser; this window keeps running until you close it")
            }
            .onFailure {
              window.notice(
                "Could not continue in the browser: ${it.message}" +
                  if (
                    it is ee.schimke.composeai.cli.simulator.remote.RemoteServer.RemoteException &&
                      it.status == 401
                  )
                    " (sign in: android-simulator remote login)"
                  else "",
              )
            }
        },
        "desktop-handoff",
      )
      .start()
  }

  // ---- the app's data -------------------------------------------------------------------------

  /** Saves the app's data into the profile; false when that failed (see [lastSave]). */
  @Synchronized
  private fun save(): Boolean {
    val profile = profile ?: return false
    val started = System.nanoTime()
    val target = profile.prepareSave()
    val result = runCatching {
      send(
          buildJsonObject {
            put("cmd", "snapshotData")
            put("to", target.path)
          },
        )
        .get(SAVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }
    result
      .onSuccess {
        profile.commit(target)
        lastSave = buildJsonObject {
          put("ok", true)
          put("files", it["files"]?.jsonPrimitive?.intOrNull ?: 0)
          put("ms", (System.nanoTime() - started) / 1_000_000)
        }
      }
      .onFailure {
        profile.abandon(target)
        lastSave = buildJsonObject {
          put("ok", false)
          put("error", "$it")
        }
        log("compose-preview android-simulator --desktop: could not save the app's data: $it")
      }
    return result.isSuccess
  }

  // ---- the channel ----------------------------------------------------------------------------

  /**
   * Sends [command] with an id of the shell's. Its reply comes back at once (`settleMs` 0): an
   * agent's input waits for the screen to settle before its reply, and the simulator runs nothing
   * else meanwhile, which held each typed key up to 250 ms behind the one before it. A person sees
   * the screen; the shell has nothing to wait for.
   */
  private fun send(command: JsonObject): CompletableFuture<JsonObject> {
    val id = "desktop-${ids.getAndIncrement()}"
    val future = CompletableFuture<JsonObject>()
    replies[id] = future
    val fields = command + ("id" to JsonPrimitive(id))
    submit(
      JsonObject(if ("settleMs" in command) fields else fields + ("settleMs" to JsonPrimitive(0)))
        .toString(),
    )
    return future
  }

  /** Sends [command] for its effect: a failure is reported, not waited for. */
  private fun fire(command: JsonObject) {
    send(command).whenComplete { _, error ->
      if (error != null)
        log("compose-preview android-simulator --desktop: $command: ${error.message}")
    }
  }

  private fun parse(line: String): JsonObject? = runCatching {
    Json.parseToJsonElement(line) as? JsonObject
  }
    .getOrNull()

  companion object {
    const val DEFAULT_SAVE_INTERVAL_MS = 60_000L
    /**
     * The display the simulator's glasses connect (`ProjectedGlasses`), as Glasses Core names it.
     */
    private const val GLASSES_DISPLAY_NAME = "ProjectionDisplay"
    private const val SAVE_TIMEOUT_MS = 60_000L
    private const val COMMAND_TIMEOUT_MS = 30_000L
    private const val REPLY_MARKER = "\"id\":\"desktop-"
    private const val EVENT_MARKER = "\"event\":"
    private val INTERESTING =
      listOf(
          "ready",
          "activity",
          "handoff",
          "pick",
          "clipboard",
          "screen",
          "fold",
          "watchface",
          "controls",
          "error",
        )
        .map { "\"event\":\"$it\"" }
  }
}

/**
 * A value of a window's `describe()` as JSON: numbers and booleans as themselves, maps (the 3D
 * view's orbit, say) as objects and lists as arrays, all the way down; anything else as its text.
 */
internal fun describedJson(value: Any?): kotlinx.serialization.json.JsonElement =
  when (value) {
    null -> kotlinx.serialization.json.JsonNull
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> ->
      kotlinx.serialization.json.JsonObject(
        value.entries.associate { (k, v) -> k.toString() to describedJson(v) },
      )
    is Iterable<*> -> kotlinx.serialization.json.JsonArray(value.map(::describedJson))
    else -> JsonPrimitive(value.toString())
  }
