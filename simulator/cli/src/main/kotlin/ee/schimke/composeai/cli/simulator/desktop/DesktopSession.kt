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
  /** The sandboxed app's network: the shell's proxy, started with the session. */
  private val proxy:
    ((onBlocked: (String) -> Unit) -> ee.schimke.composeai.cli.simulator.sandbox.SandboxProxy)? =
    null,
  /** The app's launcher icon at a few sizes, for the window and the dock; none for Java's. */
  icons: List<java.awt.Image> = emptyList(),
  /** What the APK uses that the simulator cannot run or only simulates ([ApkBlockers]). */
  private val blockers: List<ee.schimke.composeai.cli.simulator.ApkBlockers.Finding> = emptyList(),
  /**
   * The window, made for this session: the app's resizable [DesktopWindow] when null, else the desk
   * clock's ([DeskClockWindow], [StillWriter]).
   */
  windowFactory: ((DesktopInput) -> ShellWindow)? = null,
  /** The desk clock's face: its own complication sources are bound to its slots once it is set. */
  private val deskClock: DeskClock.Face? = null,
  /**
   * `--complication <slot>=<component>[@<type>]`: these in place of the face's own sources; without
   * a type, the first of the slot's types the binding takes.
   */
  private val complications: List<Pair<Int, String>> = emptyList(),
) : DesktopInput {

  /** Sends a line to the simulator after every command before it: the supervisor's `submit`. */
  lateinit var submit: (String) -> Unit
  /** Ends the simulator: the supervisor's `close`. */
  lateinit var end: () -> Unit

  private val ids = AtomicLong(1)
  private val replies = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
  private val link = DeviceLink(::send)
  @Volatile private var title = initialTitle
  private val window: ShellWindow =
    windowFactory?.invoke(this)
      ?: DesktopWindow(frames, initialTitle, initialWidthDp, initialHeightDp, this, icons)
  private val broker =
    DesktopBroker(
      AwtDesktopHost({ window.owner }, window::notice),
      link,
      links = links,
      appName = { title },
      stage = ::stage,
      copyOut = copyOut ?: DesktopBroker::copyAtomically,
    )
  private val staged = AtomicLong()
  private val network = proxy?.invoke { host ->
    window.notice("Blocked the app's connection to $host")
  }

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
    when ((json["event"] as? JsonPrimitive)?.contentOrNull) {
      "ready" -> {
        ready = true
        // The window may have been sized by the window manager before the app was there.
        val size = window.panelSizeDp()
        if (window.resizesDevice && size.width > 0 && size.height > 0) {
          resize(size.width, size.height, window.dpi)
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
      "watchface" ->
        if (
          deskClock != null &&
            (json["state"] as? JsonPrimitive)?.contentOrNull == "set" &&
            complicationsBound.compareAndSet(false, true)
        ) {
          Thread(::bindComplications, "desk-clock-complications").apply { isDaemon = true }.start()
        }
      else -> broker.onEvent(json)
    }
  }

  private val complicationsBound = AtomicBoolean(false)

  /**
   * The desk clock's complications: [complications] as given, or else the face APK's own data
   * sources, each in the first slot that takes it. A face's default data sources
   * (`DefaultComplicationDataSourcePolicy`) are not read by the simulator, and a face's own sources
   * are what it ships them for.
   */
  private fun bindComplications() {
    val face = deskClock ?: return
    if (complications.isEmpty() && face.complicationSources.isEmpty()) return
    // Each slot's supported wire types, in the face's order: a binding asks for one of them, as
    // the host otherwise asks for short text, which a slot that takes only (say) ranged values
    // refuses.
    val status = runCatching {
      send(
          buildJsonObject {
            put("cmd", "watchface")
            put("op", "status")
          },
        )
        .get(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }
      .getOrNull()
    val slotTypes: Map<Int, List<Int>> =
      (status?.get("slots") as? kotlinx.serialization.json.JsonArray)
        .orEmpty()
        .mapNotNull { it as? JsonObject }
        .filter { it["enabled"]?.jsonPrimitive?.booleanOrNull != false }
        .mapNotNull { slot ->
          val id = slot["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
          id to
            (slot["supportedTypes"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull {
              it.jsonPrimitive.intOrNull
            }
        }
        .toMap()
    fun bindAs(slot: Int, component: String, type: JsonPrimitive?): Boolean = runCatching {
      send(
          buildJsonObject {
            put("cmd", "watchface")
            put("op", "complication")
            put("slot", slot)
            put("component", component)
            type?.let { put("type", it) }
          },
        )
        .get(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }
      .isSuccess
    /** [component] in [slot] as [type], else as the first of the slot's types it takes. */
    fun bind(slot: Int, component: String, type: String? = null): Boolean {
      val types =
        type?.let { listOf(it.toIntOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(it)) }
          ?: slotTypes[slot]?.takeIf { it.isNotEmpty() }?.map(::JsonPrimitive)
          ?: listOf(null)
      return types
        .any { bindAs(slot, component, it) }
        .also { if (!it) log("android-simulator: no complication $component in slot $slot") }
    }
    if (complications.isNotEmpty()) {
      // `<package>/<class>[@<type>]`.
      for ((slot, spec) in complications) {
        bind(slot, spec.substringBefore('@'), spec.substringAfter('@', "").ifEmpty { null })
      }
      return
    }
    val remaining = face.complicationSources.toMutableList()
    for (slot in slotTypes.keys) {
      val source = remaining.firstOrNull { bind(slot, qualified(face.packageName, it)) } ?: continue
      remaining.remove(source)
      if (remaining.isEmpty()) break
    }
  }

  private fun qualified(packageName: String, cls: String): String = "$packageName/$cls"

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
   * saved documents out now, and `close` closes the window as its close button does.
   */
  fun command(json: JsonObject): JsonObject {
    if (json["close"]?.jsonPrimitive?.booleanOrNull == true) {
      closing()
      return buildJsonObject { put("closing", true) }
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
    return buildJsonObject {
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
      for ((key, value) in window.describe()) {
        when (value) {
          is Number -> put(key, JsonPrimitive(value))
          is Boolean -> put(key, value)
          else -> put(key, value.toString())
        }
      }
      network?.let { proxy ->
        put(
          "network",
          buildJsonObject {
            for ((host, stats) in proxy.hosts.toSortedMap()) {
              put(
                host,
                buildJsonObject {
                  put("connections", stats.connections.get())
                  put("refused", stats.refused.get())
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
      nextMove = x to y
      if (moveInFlight.compareAndSet(false, true)) sendMove()
      return
    }
    nextMove = null
    fire(
      buildJsonObject {
        put("cmd", "touch")
        put("action", action)
        put("x", x)
        put("y", y)
      },
    )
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

  override fun longPress(x: Int, y: Int) =
    fire(
      buildJsonObject {
        put("cmd", "longPress")
        put("x", x)
        put("y", y)
      },
    )

  override fun scroll(x: Int, y: Int, vscroll: Double, hscroll: Double) =
    fire(
      buildJsonObject {
        put("cmd", "scroll")
        put("x", x)
        put("y", y)
        put("vscroll", vscroll)
        put("hscroll", hscroll)
      },
    )

  override fun text(text: String) =
    fire(
      buildJsonObject {
        put("cmd", "text")
        put("text", text)
      },
    )

  override fun key(key: KeyMapping.Key) {
    val command = buildJsonObject {
      put("cmd", "key")
      put("key", key.name)
      if (key.meta.isNotEmpty()) {
        put("meta", kotlinx.serialization.json.JsonArray(key.meta.map(::JsonPrimitive)))
      }
    }
    // A paste pastes what the host's clipboard holds now, not when the window was focused.
    if (key.name == "V" && "ctrl" in key.meta) {
      broker.syncClipboard().whenComplete { _, _ -> fire(command) }
    } else fire(command)
  }

  override fun resize(widthDp: Int, heightDp: Int, dpi: Int) {
    if (!ready) return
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

  override fun focusGained() {
    if (ready) broker.syncClipboard()
  }

  override fun closing() {
    if (!closing.compareAndSet(false, true)) return
    window.notice("Saving…")
    Thread(
        {
          if (ready && profile != null) save()
          broker.close()
          network?.close()
          saver.shutdownNow()
          window.close()
          end()
        },
        "desktop-close",
      )
      .start()
  }

  // ---- the app's data -------------------------------------------------------------------------

  @Synchronized
  private fun save() {
    val profile = profile ?: return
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
    private const val SAVE_TIMEOUT_MS = 60_000L
    private const val COMMAND_TIMEOUT_MS = 30_000L
    private const val REPLY_MARKER = "\"id\":\"desktop-"
    private const val EVENT_MARKER = "\"event\":"
    private val INTERESTING =
      listOf("ready", "activity", "handoff", "pick", "clipboard", "screen", "watchface").map {
        "\"event\":\"$it\""
      }
  }
}
