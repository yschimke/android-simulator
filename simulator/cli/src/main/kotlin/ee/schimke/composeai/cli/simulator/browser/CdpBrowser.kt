package ee.schimke.composeai.cli.simulator.browser

import ee.schimke.composeai.chromium.Cdp
import ee.schimke.composeai.chromium.Chromium
import ee.schimke.composeai.chromium.ExternalNavigations
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject

/**
 * [BrowserHost] over the DevTools protocol of a Chromium of the host's ([Chromium], from
 * `:simulator-chromium`): one browser-wide connection ([Cdp]), a flat session per tab.
 *
 * A page's navigation to a URL the browser does not load ([BrowserLinks.loadsItself]) never reaches
 * Chromium's own external-protocol handling, which in a full Chromium asks, in a dialog no one
 * sees, whether to open an application, after which the tab takes no pointer input:
 * [ExternalNavigations] cancels it in the page (a link, `location`, a form) or fails the server's
 * redirect to it (`302 Location: myapp://…`), as `--browser device` does, and the broker gets
 * [BrowserHost.Listener.handBack] once per navigation. A tab the device refused therefore goes on
 * working.
 */
internal class CdpBrowser
private constructor(
  private val chromium: Chromium,
  private val listener: BrowserHost.Listener,
) : BrowserHost {

  private class TabState(
    val tab: Int,
    val targetId: String,
    @Volatile var sessionId: String?,
    val opener: Int?,
  ) {
    @Volatile var url: String = "about:blank"
    @Volatile var guard: ExternalNavigations? = null
  }

  private val cdp: Cdp = chromium.cdp
  private val numbers = AtomicInteger(0)
  private val byTarget = ConcurrentHashMap<String, TabState>()
  private val bySession = ConcurrentHashMap<String, TabState>()
  @Volatile private var closing = false
  @Volatile private var gone = false

  override val headless: Boolean
    get() = chromium.headless

  override val description: String
    get() = chromium.binary.path

  override val alive: Boolean
    get() = !closing && !gone && chromium.isAlive

  private fun start() {
    cdp.listenAll(::onEvent)
    cdp.onClose(::onGone)
    call("Target.setDiscoverTargets", json("discover", true))
    // Every new target is attached paused: a popup's guard and listeners are on before its first
    // navigation (a sign-in popup can redirect to the app's scheme at once), and only then does it
    // run.
    call(
      "Target.setAutoAttach",
      json("autoAttach", true, "waitForDebuggerOnStart", true, "flatten", true),
    )
  }

  override fun open(url: String): Int {
    val created = call("Target.createTarget", json("url", "about:blank"))
    val targetId = created.str("targetId") ?: error("Chromium made no tab")
    val state = TabState(numbers.incrementAndGet(), targetId, null, null)
    byTarget[targetId] = state
    val attached = call("Target.attachToTarget", json("targetId", targetId, "flatten", true))
    val session = attached.str("sessionId") ?: error("Chromium did not attach to the tab")
    state.sessionId = session
    bySession[session] = state
    guard(state, session)
    // A tab waits for us before it runs: let it go on.
    runCatching { call("Runtime.runIfWaitingForDebugger", null, session) }
    // The window Chromium opened with, now that a tab of ours keeps it open.
    if (state.tab == 1) closeStrayPages()
    listener.opened(state.tab, url, null)
    call("Page.navigate", json("url", url), session)
    return state.tab
  }

  private fun guard(state: TabState, session: String) {
    state.guard =
      ExternalNavigations.install(cdp, session) { url -> listener.handBack(state.tab, url) }
  }

  private fun closeStrayPages() {
    val infos = runCatching { call("Target.getTargets") }.getOrNull()?.optJSONArray("targetInfos")
    for (info in infos.objects()) {
      val id = info.optString("targetId")
      if (info.optString("type") == "page" && !byTarget.containsKey(id)) {
        runCatching { call("Target.closeTarget", json("targetId", id)) }
      }
    }
  }

  override fun tabs(): List<BrowserHost.Tab> {
    val infos = runCatching {
      call("Target.getTargets")
    }
      .getOrNull()
      ?.optJSONArray("targetInfos")
      .objects()
      .associateBy { it.optString("targetId") }
    return byTarget.values
      .sortedBy { it.tab }
      .map { state ->
        val info = infos[state.targetId]
        BrowserHost.Tab(
          state.tab,
          info?.str("url") ?: state.url,
          info?.optString("title") ?: "",
          state.opener,
        )
      }
  }

  override fun close(tab: Int, reason: String) {
    val state = stateOf(tab)
    // Forgotten first, so the page's own `targetDestroyed` does not report it as the page's.
    forget(state, reason)
    call("Target.closeTarget", json("targetId", state.targetId))
  }

  override fun screenshot(tab: Int): ByteArray {
    val shot = call("Page.captureScreenshot", json("format", "png"), stateOf(tab).sessionId)
    return Base64.getDecoder().decode(shot.str("data") ?: error("no screenshot"))
  }

  override fun fill(tab: Int, selector: String, value: String, timeoutMs: Long) {
    val session = stateOf(tab).sessionId
    require(waitFor(tab, selector, null, timeoutMs)) { "nothing matches $selector" }
    val focused =
      evaluate(
        session,
        BrowserSelectors.withElement(
          selector,
          """
          if (!el) return false;
          el.focus();
          if ('value' in el) {
            el.value = '';
            el.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
          }
          return true;
          """,
        ),
      )
    require(focused == true) { "nothing matches $selector" }
    // Typed into the focused element as a keyboard would: the page's own input listeners run.
    call("Input.insertText", json("text", value), session)
    evaluate(
      session,
      BrowserSelectors.withElement(
        selector,
        "if (el) el.dispatchEvent(new Event('change', { bubbles: true, composed: true })); " +
          "return true;",
      ),
    )
  }

  override fun click(tab: Int, selector: String, timeoutMs: Long) {
    val session = stateOf(tab).sessionId
    require(waitFor(tab, selector, null, timeoutMs)) { "nothing matches $selector" }
    val box =
      evaluate(
        session,
        BrowserSelectors.withElement(
          selector,
          """
          if (!el) return null;
          el.scrollIntoView({ block: 'center', inline: 'center' });
          const r = el.getBoundingClientRect();
          if (r.width === 0 || r.height === 0) { el.click(); return { clicked: true }; }
          return { x: r.left + r.width / 2, y: r.top + r.height / 2 };
          """,
        ),
      )
        as? JSONObject ?: throw IllegalArgumentException("nothing matches $selector")
    if (box.has("clicked")) return
    val x = box.optDouble("x").takeUnless { it.isNaN() } ?: return
    val y = box.optDouble("y").takeUnless { it.isNaN() } ?: return
    for (type in listOf("mouseMoved", "mousePressed", "mouseReleased")) {
      val params = json("type", type, "x", x, "y", y)
      if (type != "mouseMoved") {
        params.put("button", "left")
        params.put("clickCount", 1)
      }
      try {
        call("Input.dispatchMouseEvent", params, session)
      } catch (e: RuntimeException) {
        // The click handed the app its URL (on the press, or on the release before Chromium
        // answered it) and the tab was closed: Chromium fails what was left of the click
        // ("Session with given id not found", "Target closed"). The click did what it was for.
        if (goneSoon(tab)) return
        throw e
      }
    }
  }

  override fun eval(tab: Int, expression: String): JsonElement =
    toJson(evaluate(stateOf(tab).sessionId, expression))

  override fun waitFor(
    tab: Int,
    selector: String?,
    urlContains: String?,
    timeoutMs: Long,
  ): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (true) {
      val state = byTarget.values.firstOrNull { it.tab == tab } ?: return false
      val met =
        if (selector != null) {
          val found = runCatching {
            evaluate(state.sessionId, BrowserSelectors.withElement(selector, "return !!el;"))
          }
          found.getOrNull() == true
        } else urlContains == null || state.url.contains(urlContains)
      if (met) return true
      if (System.nanoTime() > deadline) return false
      Thread.sleep(POLL_MS)
    }
  }

  /** [expression]'s value in [session]'s page, awaiting a promise: an org.json value or null. */
  private fun evaluate(session: String?, expression: String): Any? {
    val result =
      call(
        "Runtime.evaluate",
        json(
          "expression",
          expression,
          "returnByValue",
          true,
          "awaitPromise",
          true,
          "userGesture",
          true,
        ),
        session,
      )
    result.optJSONObject("exceptionDetails")?.let { details ->
      val description =
        details.optJSONObject("exception")?.str("description") ?: details.optString("text")
      throw IllegalStateException("the page threw: $description")
    }
    val value = result.optJSONObject("result")?.opt("value")
    return if (value == JSONObject.NULL) null else value
  }

  /**
   * Whether [tab] is gone, or goes within [GONE_WAIT_MS]: a call to it can fail before the broker's
   * close or Chromium's `targetDestroyed` has been seen here.
   */
  private fun goneSoon(tab: Int): Boolean {
    val deadline = System.nanoTime() + GONE_WAIT_MS * 1_000_000
    while (byTarget.values.any { it.tab == tab }) {
      if (System.nanoTime() > deadline) return false
      Thread.sleep(POLL_MS)
    }
    return true
  }

  private fun stateOf(tab: Int): TabState =
    byTarget.values.firstOrNull { it.tab == tab }
      ?: throw IllegalArgumentException("no browser tab $tab")

  private fun forget(state: TabState, reason: String) {
    if (byTarget.remove(state.targetId) == null) return
    state.sessionId?.let(bySession::remove)
    state.guard?.close()
    listener.closed(state.tab, reason)
  }

  private fun call(
    method: String,
    params: JSONObject? = null,
    session: String? = null,
  ): JSONObject = cdp.call(session ?: "", method, params, CALL_TIMEOUT_MS)

  // ---- events, on the connection's events thread ---------------------------------------------

  private fun onEvent(sessionId: String, method: String, params: JSONObject) {
    val state = sessionId.takeIf { it.isNotEmpty() }?.let(bySession::get)
    when (method) {
      "Page.frameNavigated" -> {
        val frame = params.optJSONObject("frame") ?: return
        if (state == null || frame.has("parentId")) return
        val url = frame.optString("url") + frame.optString("urlFragment")
        state.url = url
        listener.navigated(state.tab, url)
      }
      "Page.navigatedWithinDocument" -> params.str("url")?.let { state?.url = it }
      "Target.attachedToTarget" -> attached(params)
      "Target.targetInfoChanged" -> {
        val info = params.optJSONObject("targetInfo") ?: return
        val tab = byTarget[info.optString("targetId")] ?: return
        info.str("url")?.let { tab.url = it }
      }
      "Target.targetDestroyed" -> byTarget[params.optString("targetId")]?.let { forget(it, "page") }
      "Target.detachedFromTarget" ->
        bySession[params.optString("sessionId")]?.let { forget(it, "page") }
    }
  }

  /**
   * A target attached, paused ([start]'s auto-attach): a popup of one of our tabs becomes a tab,
   * guarded before it runs; any other (a tab of ours, on a session of its own) just runs. Our own
   * attach ([open]) is reported here too, and left to [open].
   *
   * Nothing here waits for an answer on this thread: an answer can wait for an event behind it (a
   * page's command is not answered while its document's `Fetch.requestPaused` waits here to be
   * continued).
   */
  private fun attached(params: JSONObject) {
    val session = params.str("sessionId") ?: return
    if (bySession.containsKey(session)) return
    val info = params.optJSONObject("targetInfo") ?: return
    val targetId = info.str("targetId") ?: return
    val opener = info.str("openerId")?.let(byTarget::get)
    if (info.str("type") != "page" || opener == null || byTarget.containsKey(targetId)) {
      cdp.send(session, "Runtime.runIfWaitingForDebugger", null)
      return
    }
    val popup =
      TabState(numbers.incrementAndGet(), targetId, session, opener.tab).also {
        it.url = info.str("url") ?: ABOUT_BLANK
        byTarget[targetId] = it
        bySession[session] = it
      }
    Thread(
        {
          runCatching { guard(popup, session) }
          runCatching { call("Runtime.runIfWaitingForDebugger", null, session) }
          listener.opened(popup.tab, popup.url, opener.tab)
        },
        "browser-popup",
      )
      .apply { isDaemon = true }
      .start()
  }

  private fun onGone() {
    gone = true
    if (closing) return
    for (state in byTarget.values.toList()) forget(state, "browser")
  }

  override fun close() {
    closing = true
    chromium.close()
  }

  companion object {
    private const val POLL_MS = 100L
    private const val ABOUT_BLANK = "about:blank"

    /** [key]'s string, or null when it is missing or empty. */
    private fun JSONObject.str(key: String): String? = optString(key).takeIf { it.isNotEmpty() }

    /** A call's budget: a page script's promise (`eval`) may take a while. */
    private const val CALL_TIMEOUT_MS = 30_000L
    /** How long a failed call waits to learn that its tab closed. */
    private const val GONE_WAIT_MS = 2_000L

    /** Starts [binary] ([Chromium.launch]) and connects to it. */
    fun start(binary: File, headless: Boolean, listener: BrowserHost.Listener): CdpBrowser {
      val chromium = Chromium.launch(binary, headless)
      return try {
        CdpBrowser(chromium, listener).also { it.start() }
      } catch (e: Exception) {
        chromium.close()
        throw e
      }
    }

    private fun json(vararg keysAndValues: Any): JSONObject =
      ExternalNavigations.json(*keysAndValues)

    private fun JSONArray?.objects(): List<JSONObject> =
      if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    /** An org.json value ([evaluate]'s) as kotlinx JSON. */
    fun toJson(value: Any?): JsonElement =
      when (value) {
        null,
        JSONObject.NULL -> JsonNull
        is JSONObject,
        is JSONArray -> Json.parseToJsonElement(value.toString())
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        else -> JsonPrimitive(value.toString())
      }
  }
}
