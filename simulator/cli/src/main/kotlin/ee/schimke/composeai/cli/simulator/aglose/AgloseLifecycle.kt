package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.ApksimBridge
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The app's activities, services and process as the system handles them, the screen's power and the
 * fold, and what the app leaves for: a page in the browser and a share. What apksim has no command
 * for is our `inspect` plugin's, which every launch with Play services has.
 */
internal class AgloseLifecycle(
  /** Ends the app's process and starts it again with its data and without an activity. */
  private val stopProcess: () -> Unit,
  private val app: () -> AgloseApp,
) {
  fun handle(cmd: String, request: JsonObject): JsonObject =
    when (cmd) {
      "finish" -> finish()
      "savedState" -> savedState()
      "forceStop" -> forceStop()
      "stopService" -> stopService(request)
      "components" -> ask("$CONTROL components")
      "screen" -> screen(request)
      "sleep" -> sleep().let { screen() }
      "wake" -> wake().let { screen() }
      "posture" -> posture(request)
      "browser" -> browser(request)
      "share" -> share(request)
      else -> error("unreachable: $cmd")
    }

  private fun finish(): JsonObject {
    val before = stack()
    val finished = ask("$CONTROL finish").getValue("finished")
    // It is off the stack once apksim's next turns have paused and destroyed it.
    val giveUp = System.nanoTime() + FINISH_NANOS
    while (stack() == before && System.nanoTime() < giveUp) Thread.sleep(POLL_MS)
    return buildJsonObject {
      put("finished", finished)
      put("top", stack().firstOrNull())
    }
  }

  private fun stack(): List<String> = entries("stack", "; ").map { it.substringBeforeLast('=') }

  private fun entries(command: String, separator: String): List<String> =
    act(command).let { if (it == "none") emptyList() else it.split(separator) }

  /**
   * As when the user leaves the app and returns: only an activity that is stopped saves its state.
   */
  private fun savedState(): JsonObject {
    if (behind() != "none") return ask("$CONTROL state")
    act("home")
    try {
      return ask("$CONTROL state")
    } finally {
      act("resume")
    }
  }

  /** Whether [activity], a class name, is all the app has open. */
  fun isAlone(activity: String): Boolean = stack() == listOf(activity)

  /**
   * Makes the activity in front again from [state], as [savedState] gave it, here or in another
   * session: what the system does for an app it has ended meanwhile.
   */
  fun restore(state: String) {
    val file = Files.createTempFile("saved-state", null)
    try {
      Files.writeString(file, state)
      ask("$CONTROL restore ${word(file.toString())}")
      try {
        act("process-death")
      } finally {
        act("$CONTROL restore none")
      }
    } finally {
      Files.deleteIfExists(file)
    }
  }

  private fun forceStop(): JsonObject {
    val activities = stack()
    val services = entries("services", ", ")
    stopProcess()
    return buildJsonObject {
      put("activities", array(activities))
      put("services", array(services))
    }
  }

  private fun stopService(request: JsonObject): JsonObject {
    val more = (request["intent"] as? JsonObject)?.keys.orEmpty() - SERVICE_FIELDS
    require(more.isEmpty()) {
      "stopService: on apksim a service is found by `component` or `action`, not ${more.joinToString()}"
    }
    val args = ApksimBridge.intentArgs(request) { app().info().packageName }
    val named =
      listOf("-n", "-a").firstNotNullOfOrNull { flag ->
        args.indexOf(flag).takeIf { it >= 0 }?.let { args[it + 1] }
      }
    require(named != null) { "stopService: name the service by `component` or `action`" }
    return ask("$CONTROL stop-service ${word(named)}")
  }

  private fun screen(request: JsonObject): JsonObject {
    val flags = listOf("burnIn", "lowBit").filter { it in request }
    val state = request.string("state")
    require(flags.isEmpty() || state == "ambient") {
      "screen: `burnIn` and `lowBit` are of a screen going ambient"
    }
    when (state) {
      null -> {}
      "on" -> wake()
      "off" -> off()
      "ambient" -> {
        require(app().info().round) { "screen: only a watch has ambient mode" }
        wake()
        ambient(flags.filter { request.boolean(it) == true }.map(String::lowercase))
      }
      else -> throw IllegalArgumentException("screen: `state` is on, ambient or off, not $state")
    }
    return screen()
  }

  private fun screen(): JsonObject {
    val ambient = isAmbient()
    val interactive = ask("$CONTROL screen").boolean("interactive") == true
    return buildJsonObject {
      put("state", if (ambient) "ambient" else if (interactive) "on" else "off")
      put("interactive", interactive)
      put("dark", !interactive && !ambient)
    }
  }

  /** A watch goes to ambient, anything else dark. */
  private fun sleep() {
    if (isAmbient()) return
    if (app().info().round) ambient(emptyList()) else off()
  }

  private fun ambient(flags: List<String>) {
    act((listOf("ambient on") + flags).joinToString(" "))
    act("$CONTROL screen off")
  }

  private fun off() {
    if (isAmbient()) act("ambient off")
    if (behind() == "none") act("lock")
    act("$CONTROL screen off")
  }

  private fun wake() {
    val slept = ask("$CONTROL screen").boolean("interactive") == false
    act("$CONTROL screen on")
    if (isAmbient()) act("ambient off")
    if (slept && behind() == "lock") act("unlock")
  }

  private fun isAmbient() = act("ambient").startsWith("ambient on")

  /** `home` or `lock` while that screen is in front of the app, else `none`. */
  private fun behind(): String = BEHIND.find(act("info"))?.groupValues?.get(1) ?: "none"

  /**
   * apksim's fold runs across its display one way only, so a posture of the other way is refused.
   */
  private fun posture(request: JsonObject): JsonObject {
    val value = request.required("value")
    val wanted =
      when (value) {
        "book" -> "vertical"
        "tabletop" -> "horizontal"
        else -> request.string("orientation")
      }
    val now = across(act("fold"))
    require(wanted == null || now == null || wanted == now) {
      "posture: the fold is $now now, not $wanted: `rotate` first"
    }
    when (value) {
      // A phone without a hinge has none already; apksim's says so.
      "none" ->
        require(act("fold").let { "does not fold" in it || it.startsWith("closed") }) {
          "posture: this device has a fold, which shows none only when closed: use `fold`"
        }
      "flat" -> act("fold open")
      "half-opened",
      "book",
      "tabletop" -> act("fold half")
      else ->
        throw IllegalArgumentException(
          "posture: `value` is none, flat, half-opened, book or tabletop, not $value",
        )
    }
    val fold = act("fold")
    val across = across(fold)
    return buildJsonObject {
      put("posture", value)
      across?.let { put("orientation", it) }
      put("answer", fold)
    }
  }

  /** "half, hinge 90 (... 2076x2152 px, fold x=1038)"; null when closed or without one. */
  private fun across(fold: String): String? =
    FOLD.find(fold)?.let { if (it.groupValues[1] == "x") "vertical" else "horizontal" }

  private fun browser(request: JsonObject): JsonObject {
    val url = request.string("url")
    val cancel = request.boolean("cancel") == true
    require(url == null || !cancel) { "browser: `url` or `cancel`, not both" }
    val pending = soon({ ask("$LEAVING pages").objects("pending") }) { it.isNotEmpty() }
    if (url == null && !cancel) {
      require("answer" !in request) { "browser: `answer` goes with `url` or `cancel`" }
      return buildJsonObject {
        put("mode", "script")
        put("pending", array(pending))
      }
    }
    val asked = request.string("answer")?.takeIf { it != "next" }
    val page =
      pending.firstOrNull { asked == null || it.string("id") == asked }
        ?: throw IllegalArgumentException(
          "browser: " + if (asked == null) "no page is open" else "no page $asked is open",
        )
    // Before the page closes, so that one whose address the app does not take stays open.
    if (url != null) act("open $url")
    val left = ask("$LEAVING close ${page.string("id")}").int("open")
    if (cancel && left == 0) {
      // The browser covered the app: a sign-in library takes its coming back as the user's cancel.
      act("home")
      act("resume")
    }
    return JsonObject(
      page +
        buildJsonObject {
          put("answer", if (cancel) "closed" else "return")
          url?.let { put("to", it) }
        },
    )
  }

  private fun share(request: JsonObject): JsonObject {
    request.string("policy")?.let {
      require(it == "sheet" || it == "handoff") { "share: `policy` is sheet or handoff, not $it" }
      act("$LEAVING share keep ${if (it == "sheet") "on" else "off"}")
    }
    val answer = request.string("answer")
    if ("policy" !in request) soon({ ask("$LEAVING share") }) { it["share"] is JsonObject }
    val now =
      ask(
        when (answer) {
          null -> "$LEAVING share"
          "dismiss",
          "cancel" -> "$LEAVING share dismiss"
          "copy" -> "$LEAVING share copy"
          else -> "$LEAVING share to ${word(answer)}"
        },
      )
    return buildJsonObject {
      put("policy", if (now.boolean("keep") == true) "sheet" else "handoff")
      // The app is not covered: the share is answered by this command alone.
      put("drawn", false)
      put("sheet", now["share"] ?: JsonNull)
    }
  }

  /**
   * What a tap just before this leads to is there some frames later: [read] again until [there].
   */
  private fun <T> soon(read: () -> T, there: (T) -> Boolean): T {
    val giveUp = System.nanoTime() + SOON_NANOS
    while (true) {
      val now = read()
      if (there(now) || System.nanoTime() > giveUp) return now
      Thread.sleep(POLL_MS)
    }
  }

  /** One word of a command; the plugin reads `%20` as a space. */
  private fun word(text: String) = text.replace("%", "%25").replace(" ", "%20")

  private fun array(of: List<String>) = JsonArray(of.map(::JsonPrimitive))

  @JvmName("objectArray") private fun array(of: List<JsonObject>) = JsonArray(of)

  private fun JsonObject.objects(key: String): List<JsonObject> =
    (this[key] as? JsonArray).orEmpty().map { it.jsonObject }

  private fun ask(line: String): JsonObject = Json.parseToJsonElement(act(line)).jsonObject

  private fun act(line: String): String = app().command(line)

  companion object {
    /** The rest of an intent does not reach the plugin. */
    private val SERVICE_FIELDS = setOf("component", "action")

    /** The commands here, and each one's fields. */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "finish" to emptySet(),
        "savedState" to emptySet(),
        "forceStop" to emptySet(),
        "stopService" to SERVICE_FIELDS + "intent",
        "components" to emptySet(),
        "screen" to setOf("state", "burnIn", "lowBit"),
        "sleep" to emptySet(),
        "wake" to emptySet(),
        "posture" to setOf("value", "orientation"),
        "browser" to setOf("answer", "url", "cancel"),
        "share" to setOf("policy", "answer"),
      )

    private const val CONTROL = "plugin ${AgloseInspect.PLUGIN} app-control"
    private const val LEAVING = "plugin ${AgloseInspect.PLUGIN} leaving"
    private const val POLL_MS = 20L
    private const val SOON_NANOS = 500_000_000L
    private const val FINISH_NANOS = 2_000_000_000L
    private val BEHIND = Regex(""" behind=(\S+)""")
    private val FOLD = Regex("""\bfold ([xy])=""")
  }
}
