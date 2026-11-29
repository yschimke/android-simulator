package ee.schimke.composeai.cli.simulator.browser

import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * [BrowserHost] over the DevTools protocol of a Chromium of the host's ([HostChromium]): one
 * browser-wide connection, a flat session per tab.
 *
 * A page's navigation to a URL the browser does not load ([BrowserLinks.loadsItself]) is caught
 * where Chromium reports it: `Network.requestWillBeSent` for the document, which carries a custom
 * scheme's URL whether the page set `location`, followed a link, submitted a form or was redirected
 * there by a server (`302 Location: myapp://…`), and `Page.frameRequestedNavigation`, which a
 * renderer-initiated one raises first. (`Fetch.requestPaused` never sees those schemes: Chromium
 * hands them to its external-protocol handler instead of its network stack, and aborts the load.)
 * The broker then gets [BrowserHost.Listener.handBack] once per URL, and the tab's loading is
 * stopped, so a headed Chromium does not go on to ask the desktop to open the link.
 */
internal class CdpBrowser
private constructor(
  private val chromium: HostChromium,
  private val listener: BrowserHost.Listener,
) : BrowserHost {

  private class TabState(
    val tab: Int,
    val targetId: String,
    @Volatile var sessionId: String?,
    val opener: Int?,
  ) {
    @Volatile var url: String = "about:blank"
    /** The non-web URLs already handed back: each once, however many events report it. */
    val handedBack: MutableSet<String> = ConcurrentHashMap.newKeySet()
  }

  private lateinit var cdp: Cdp
  private val numbers = AtomicInteger(0)
  private val byTarget = ConcurrentHashMap<String, TabState>()
  private val bySession = ConcurrentHashMap<String, TabState>()
  @Volatile private var closing = false

  override val headless: Boolean
    get() = chromium.headless

  override val description: String
    get() = chromium.binary.path

  override val alive: Boolean
    get() = !closing && chromium.alive && !gone

  @Volatile private var gone = false

  private fun start() {
    cdp = Cdp.connect(chromium.webSocketUrl, ::onEvent) { onGone() }
    cdp.call(
      "Target.setDiscoverTargets",
      buildJsonObject { put("discover", true) },
    )
    // Every new target is attached paused: a popup's listeners are on before its first navigation
    // (a sign-in popup can redirect to the app's scheme at once), and only then does it run.
    cdp.call(
      "Target.setAutoAttach",
      buildJsonObject {
        put("autoAttach", true)
        put("waitForDebuggerOnStart", true)
        put("flatten", true)
      },
    )
  }

  override fun open(url: String): Int {
    val created = cdp.call("Target.createTarget", buildJsonObject { put("url", "about:blank") })
    val targetId = created.string("targetId") ?: error("Chromium made no tab")
    val state = TabState(numbers.incrementAndGet(), targetId, null, null)
    byTarget[targetId] = state
    attach(state)
    // The window Chromium opened with, now that a tab of ours keeps it open.
    if (state.tab == 1) closeStrayPages()
    listener.opened(state.tab, url, null)
    cdp.call("Page.navigate", buildJsonObject { put("url", url) }, state.sessionId)
    return state.tab
  }

  private fun attach(state: TabState) {
    val attached =
      cdp.call(
        "Target.attachToTarget",
        buildJsonObject {
          put("targetId", state.targetId)
          put("flatten", true)
        },
      )
    val session = attached.string("sessionId") ?: error("Chromium did not attach to the tab")
    state.sessionId = session
    bySession[session] = state
    cdp.call("Page.enable", sessionId = session)
    cdp.call("Network.enable", sessionId = session)
    // A popup waits for us before it runs: let it go on.
    runCatching { cdp.call("Runtime.runIfWaitingForDebugger", sessionId = session) }
  }

  private fun closeStrayPages() {
    val targets = runCatching { cdp.call("Target.getTargets") }.getOrNull() ?: return
    val infos = targets["targetInfos"] as? kotlinx.serialization.json.JsonArray ?: return
    for (info in infos.mapNotNull { it as? JsonObject }) {
      val id = info.string("targetId") ?: continue
      if (info.string("type") == "page" && !byTarget.containsKey(id)) {
        runCatching { cdp.call("Target.closeTarget", buildJsonObject { put("targetId", id) }) }
      }
    }
  }

  override fun tabs(): List<BrowserHost.Tab> {
    val titles = runCatching {
      cdp.call("Target.getTargets")
    }
      .getOrNull()
      ?.let { it["targetInfos"] as? kotlinx.serialization.json.JsonArray }
      ?.mapNotNull { it as? JsonObject }
      ?.associate { (it.string("targetId") ?: "") to it }
      .orEmpty()
    return byTarget.values
      .sortedBy { it.tab }
      .map { state ->
        val info = titles[state.targetId]
        BrowserHost.Tab(
          state.tab,
          info?.string("url") ?: state.url,
          info?.string("title") ?: "",
          state.opener,
        )
      }
  }

  override fun close(tab: Int, reason: String) {
    val state = stateOf(tab)
    // Forgotten first, so the page's own `targetDestroyed` does not report it as the page's.
    forget(state, reason)
    cdp.call("Target.closeTarget", buildJsonObject { put("targetId", state.targetId) })
  }

  override fun screenshot(tab: Int): ByteArray {
    val shot =
      cdp.call(
        "Page.captureScreenshot",
        buildJsonObject { put("format", "png") },
        stateOf(tab).sessionId,
      )
    return Base64.getDecoder().decode(shot.string("data") ?: error("no screenshot"))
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
    require((focused as? JsonPrimitive)?.booleanOrNull == true) { "nothing matches $selector" }
    // Typed into the focused element as a keyboard would: the page's own input listeners run.
    cdp.call("Input.insertText", buildJsonObject { put("text", value) }, session)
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
        as? JsonObject ?: throw IllegalArgumentException("nothing matches $selector")
    if (box["clicked"] != null) return
    val x = (box["x"] as? JsonPrimitive)?.doubleOrNull ?: return
    val y = (box["y"] as? JsonPrimitive)?.doubleOrNull ?: return
    for (type in listOf("mouseMoved", "mousePressed", "mouseReleased")) {
      cdp.call(
        "Input.dispatchMouseEvent",
        buildJsonObject {
          put("type", type)
          put("x", x)
          put("y", y)
          if (type != "mouseMoved") {
            put("button", "left")
            put("clickCount", 1)
          }
        },
        session,
      )
    }
  }

  override fun eval(tab: Int, expression: String): JsonElement =
    evaluate(stateOf(tab).sessionId, expression)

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
          (found.getOrNull() as? JsonPrimitive)?.booleanOrNull == true
        } else urlContains == null || state.url.contains(urlContains)
      if (met) return true
      if (System.nanoTime() > deadline) return false
      Thread.sleep(POLL_MS)
    }
  }

  private fun evaluate(session: String?, expression: String): JsonElement {
    val result =
      cdp.call(
        "Runtime.evaluate",
        buildJsonObject {
          put("expression", expression)
          put("returnByValue", true)
          put("awaitPromise", true)
          put("userGesture", true)
        },
        session,
      )
    (result["exceptionDetails"] as? JsonObject)?.let { details ->
      val description =
        (details["exception"] as? JsonObject)?.string("description") ?: details.string("text")
      throw IllegalStateException("the page threw: $description")
    }
    val value = result["result"] as? JsonObject ?: return JsonNull
    return value["value"] ?: JsonNull
  }

  private fun stateOf(tab: Int): TabState =
    byTarget.values.firstOrNull { it.tab == tab }
      ?: throw IllegalArgumentException("no browser tab $tab")

  private fun forget(state: TabState, reason: String) {
    if (byTarget.remove(state.targetId) == null) return
    state.sessionId?.let(bySession::remove)
    listener.closed(state.tab, reason)
  }

  // ---- events, on the socket's thread: nothing here waits on an answer -----------------------

  private fun onEvent(method: String, params: JsonObject, sessionId: String?) {
    val state = sessionId?.let(bySession::get)
    when (method) {
      "Network.requestWillBeSent" -> {
        if (state == null || params.string("type") != "Document") return
        val request = params["request"] as? JsonObject ?: return
        val url = (request.string("url") ?: return) + (request.string("urlFragment") ?: "")
        maybeHandBack(state, url)
      }
      "Page.frameRequestedNavigation" ->
        state?.let { maybeHandBack(it, params.string("url") ?: return) }
      "Page.frameNavigated" -> {
        val frame = params["frame"] as? JsonObject ?: return
        if (state == null || frame.string("parentId") != null) return
        val url = (frame.string("url") ?: return) + (frame.string("urlFragment") ?: "")
        state.url = url
        listener.navigated(state.tab, url)
      }
      "Page.navigatedWithinDocument" -> {
        if (state == null) return
        val url = params.string("url") ?: return
        state.url = url
      }
      "Target.attachedToTarget" -> {
        val session = params.string("sessionId") ?: return
        val info = params["targetInfo"] as? JsonObject ?: return
        val targetId = info.string("targetId") ?: return
        val opener = info.string("openerId")?.let(byTarget::get)
        val popup =
          if (info.string("type") == "page" && opener != null && !byTarget.containsKey(targetId)) {
            TabState(numbers.incrementAndGet(), targetId, null, opener.tab).also {
              it.url = info.string("url") ?: "about:blank"
              it.sessionId = session
              byTarget[targetId] = it
              bySession[session] = it
            }
          } else {
            null
          }
        // Off this thread: each call waits on answers this thread delivers. A popup's listeners
        // go on before it is let go; any other target (a tab of ours, attached again on its own
        // session) just runs.
        Thread(
            {
              if (popup != null) {
                runCatching { cdp.call("Page.enable", sessionId = session) }
                runCatching { cdp.call("Network.enable", sessionId = session) }
              }
              runCatching { cdp.call("Runtime.runIfWaitingForDebugger", sessionId = session) }
              if (popup != null && opener != null) {
                listener.opened(popup.tab, popup.url, opener.tab)
              }
            },
            "browser-attach",
          )
          .apply { isDaemon = true }
          .start()
      }
      "Target.targetInfoChanged" -> {
        val info = params["targetInfo"] as? JsonObject ?: return
        val tab = info.string("targetId")?.let(byTarget::get) ?: return
        info.string("url")?.let { tab.url = it }
      }
      "Target.targetDestroyed" ->
        params.string("targetId")?.let(byTarget::get)?.let { forget(it, "page") }
      "Target.detachedFromTarget" ->
        params.string("sessionId")?.let(bySession::get)?.let { forget(it, "page") }
    }
  }

  private fun maybeHandBack(state: TabState, url: String) {
    if (BrowserLinks.loadsItself(url) || !state.handedBack.add(url)) return
    // Stopped, so a headed Chromium does not go on to ask the desktop to open it.
    runCatching { cdp.send("Page.stopLoading", sessionId = state.sessionId) }
    listener.handBack(state.tab, url)
  }

  private fun onGone() {
    gone = true
    if (closing) return
    for (state in byTarget.values.toList()) forget(state, "browser")
  }

  override fun close() {
    closing = true
    runCatching { cdp.close() }
    chromium.close()
  }

  companion object {
    private const val POLL_MS = 100L

    /** Starts [binary] ([HostChromium]) and connects to it. */
    fun start(binary: File, headless: Boolean, listener: BrowserHost.Listener): CdpBrowser {
      val chromium = HostChromium.launch(binary, headless)
      return try {
        CdpBrowser(chromium, listener).also { it.start() }
      } catch (e: Exception) {
        chromium.close()
        throw e
      }
    }

    private fun JsonObject.string(key: String): String? =
      (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
  }
}
