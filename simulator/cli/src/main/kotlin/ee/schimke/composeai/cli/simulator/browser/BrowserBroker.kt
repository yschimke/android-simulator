package ee.schimke.composeai.cli.simulator.browser

import ee.schimke.composeai.cli.simulator.desktop.DeviceLink
import java.io.File
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * `--browser host`: the app's browser is a real one of the host's. A `handoff` of a `VIEW` of an
 * `http(s)` URL (a link, AppAuth's or a Custom Tab's sign-in page) opens it in a tab of [browser];
 * when a page in it navigates to a URL the browser does not load itself (`myapp://cb?code=…`, an
 * `intent:` URL), the navigation is stopped, the intent it makes ([BrowserLinks.intentFor]) is
 * started on the device with `startActivity`, as a browser on the device starts it, and the tab is
 * closed, as a Custom Tab closes when it hands back.
 *
 * What happens goes out as `browser` events ([emit]): `open`, `navigate`, `return` and `closed`,
 * each with the `tab`; `error` when the browser cannot start. The `browser` control command
 * ([command]) lets an agent see and work the pages, which a headless browser shows no one.
 *
 * The browser is started the first time it is needed, from [browser] with the broker as its
 * listener; events are handled on a thread of the broker's own, in order.
 */
internal class BrowserBroker(
  private val device: DeviceLink,
  private val emit: (JsonObject) -> Unit,
  private val browser: (BrowserHost.Listener) -> BrowserHost,
  private val log: (String) -> Unit = {},
) : AutoCloseable, BrowserHost.Listener {

  private val worker = Executors.newSingleThreadExecutor { r ->
    Thread(r, "browser-broker").apply { isDaemon = true }
  }
  @Volatile private var host: BrowserHost? = null
  /** The tab opened last and still open: the one a command naming none works on. */
  @Volatile private var current: Int? = null
  private val open = java.util.concurrent.ConcurrentSkipListSet<Int>()
  /**
   * The device's page (its handoff's `page`) each tab shows. The device holds the page, which
   * covers the app; the tab answers it: with the URL it hands back, or cancelled when it closes
   * without one. A tab with none (a popup, one the `browser` command opened) starts its hand-back
   * itself.
   */
  private val pages = java.util.concurrent.ConcurrentHashMap<Int, Int>()

  /** An event from the simulator; true when it is one the broker takes (a link handoff). */
  fun onEvent(event: JsonObject): Boolean {
    val url = linkOf(event) ?: return false
    val page = (event["page"] as? JsonPrimitive)?.intOrNull
    worker.execute {
      runCatching { browser().open(url).also { tab -> if (page != null) pages[tab] = page } }
        .onFailure {
          // No tab will answer the page: it closes, and the app comes back.
          if (page != null) cancelPage(page)
          log("android-simulator --browser host: cannot open $url: ${it.message}")
          val message = "${it.message}"
          emit(
            event("error") {
              put("url", url)
              put("error", message)
            },
          )
        }
    }
    return true
  }

  /** Waits for the events taken so far to be handled (tests). */
  fun drain(timeoutMs: Long = 10_000) {
    worker.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
  }

  @Synchronized
  private fun browser(): BrowserHost {
    host
      ?.takeIf { it.alive }
      ?.let {
        return it
      }
    host?.let { runCatching { it.close() } }
    return browser(this).also { host = it }
  }

  // ---- the browser's -------------------------------------------------------------------------

  override fun opened(tab: Int, url: String, opener: Int?) {
    open += tab
    current = tab
    emit(
      event("open") {
        put("tab", tab)
        put("url", url)
        opener?.let { put("opener", it) }
        host?.let { put("headless", it.headless) }
      },
    )
  }

  override fun navigated(tab: Int, url: String) {
    if (url == ABOUT_BLANK) return
    emit(
      event("navigate") {
        put("tab", tab)
        put("url", url)
      },
    )
  }

  override fun handBack(tab: Int, url: String) {
    val intent = BrowserLinks.intentFor(url) ?: return
    worker.execute {
      val page = pages[tab]
      val result = runCatching {
        device
          .send(
            if (page != null) {
              // The device's page closes and starts the link, as its browser does.
              buildJsonObject {
                put("cmd", "browser")
                put("answer", page)
                put("url", url)
              }
            } else {
              buildJsonObject {
                put("cmd", "startActivity")
                put("intent", intent)
              }
            },
          )
          .get(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      }
      if (result.isSuccess && page != null) pages.remove(tab)
      emit(
        event("return") {
          put("tab", tab)
          put("to", url)
          put("intent", intent)
          put("ok", result.isSuccess)
          result.exceptionOrNull()?.let { put("error", "${it.cause?.message ?: it.message}") }
        },
      )
      // A Custom Tab closes once it hands the app its answer; one the app refused stays.
      if (result.isSuccess) runCatching { host?.close(tab, CLOSED_RETURNED) }
    }
  }

  override fun closed(tab: Int, reason: String) {
    open -= tab
    // Closed without handing back: the device's page is cancelled, as backing out of it is.
    pages.remove(tab)?.let { page -> worker.execute { cancelPage(page) } }
    if (current == tab) current = open.lastOrNull()
    emit(
      event("closed") {
        put("tab", tab)
        put("reason", reason)
        // As in device mode: whether the tab handed the app a URL.
        put("returned", reason == CLOSED_RETURNED)
      },
    )
  }

  private fun cancelPage(page: Int) {
    runCatching {
      device
        .send(
          buildJsonObject {
            put("cmd", "browser")
            put("answer", page)
            put("cancel", true)
          },
        )
        .get(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }
      .onFailure { log("android-simulator --browser host: cannot close page $page: ${it.message}") }
  }

  // ---- the `browser` command -------------------------------------------------------------------

  /**
   * The `browser` control command: `op` `state` (the default), `open` (`url`), `screenshot`
   * (`path`?), `fill` (`selector`, `value`), `click` (`selector`), `eval` (`expression`), `wait`
   * (`selector` or `url`, `timeoutMs`?) and `close`. Each but `state` and `open` works on `tab`,
   * default the tab opened last that is still open.
   */
  fun command(json: JsonObject): JsonObject {
    val op = json.string("op") ?: "state"
    require(op in OPS) { "browser op is ${OPS.joinToString(", ")}; not $op" }
    val timeoutMs = json.long("timeoutMs") ?: DEFAULT_WAIT_MS
    return when (op) {
      "state" -> state()
      "open" -> {
        val url = json.string("url") ?: throw IllegalArgumentException("browser open takes url")
        buildJsonObject { put("tab", browser().open(url)) }
      }
      else -> {
        val host = host ?: throw IllegalStateException("no browser tab is open")
        val tab =
          json["tab"]?.let { (it as? JsonPrimitive)?.intOrNull }
            ?: current
            ?: throw IllegalStateException("no browser tab is open")
        when (op) {
          "screenshot" -> screenshot(host, tab, json.string("path"))
          "fill" -> {
            host.fill(tab, json.required("selector"), json.required("value"), timeoutMs)
            buildJsonObject { put("tab", tab) }
          }
          "click" -> {
            host.click(tab, json.required("selector"), timeoutMs)
            buildJsonObject { put("tab", tab) }
          }
          "eval" ->
            buildJsonObject {
              put("tab", tab)
              put("value", host.eval(tab, json.string("expression") ?: json.required("js")))
            }
          "wait" -> {
            val selector = json.string("selector")
            val url = json.string("url")
            require(selector != null || url != null) { "browser wait takes selector or url" }
            val met = host.waitFor(tab, selector, url, timeoutMs)
            buildJsonObject {
              put("tab", tab)
              put("met", met)
              host.tabs().firstOrNull { it.tab == tab }?.let { put("url", it.url) }
            }
          }
          "close" -> {
            host.close(tab, CLOSED_COMMAND)
            buildJsonObject { put("tab", tab) }
          }
          else -> error("unreachable: $op")
        }
      }
    }
  }

  private fun state(): JsonObject = buildJsonObject {
    put("mode", MODE)
    val host = host
    put("running", host != null)
    if (host != null) {
      put("headless", host.headless)
      put("binary", host.description)
    }
    current?.let { put("tab", it) }
    putJsonArray("tabs") {
      host?.tabs()?.forEach { tab ->
        add(
          buildJsonObject {
            put("tab", tab.tab)
            put("url", tab.url)
            put("title", tab.title)
            tab.opener?.let { put("opener", it) }
          },
        )
      }
    }
  }

  private fun screenshot(host: BrowserHost, tab: Int, path: String?): JsonObject {
    val png = host.screenshot(tab)
    return buildJsonObject {
      put("tab", tab)
      if (path != null) {
        val file = File(path).absoluteFile
        file.parentFile?.mkdirs()
        file.writeBytes(png)
        put("path", file.path)
      } else {
        put("png", Base64.getEncoder().encodeToString(png))
      }
      put("bytes", png.size)
    }
  }

  override fun close() {
    worker.shutdownNow()
    host?.let { runCatching { it.close() } }
  }

  private fun event(op: String, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
    buildJsonObject {
      put("event", "browser")
      put("mode", MODE)
      put("op", op)
      body()
    }

  companion object {
    const val MODE = "host"
    const val BROWSER_PACKAGE = "com.android.browser"
    private const val ACTION_VIEW = "android.intent.action.VIEW"
    private const val ABOUT_BLANK = "about:blank"
    private const val COMMAND_TIMEOUT_MS = 30_000L
    const val DEFAULT_WAIT_MS = 10_000L
    /** The `browser` command's `op`s. */
    val OPS = listOf("state", "open", "screenshot", "fill", "click", "eval", "wait", "close")
    /** A `closed` event's `reason`: the tab handed the app its URL. */
    const val CLOSED_RETURNED = "returned"
    /** A `closed` event's `reason`: the `browser` command's `close`. */
    const val CLOSED_COMMAND = "command"

    /**
     * The `http(s)` URL of a `handoff` event that is a browser's to open (a `VIEW` of it, the
     * system browser named or none), else null.
     */
    fun linkOf(event: JsonObject): String? {
      if (event.string("event") != "handoff") return null
      val intent = event["intent"] as? JsonObject ?: return null
      val action = intent.string("action") ?: event.string("action")
      if (action != null && action != ACTION_VIEW) return null
      val handler = event.string("handler")
      if (handler != null && handler != BROWSER_PACKAGE) return null
      val data = intent.string("data") ?: return null
      val scheme = BrowserLinks.schemeOf(data)
      return data.takeIf { scheme == "http" || scheme == "https" }
    }

    private fun JsonObject.string(key: String): String? =
      (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.required(key: String): String =
      string(key) ?: throw IllegalArgumentException("browser ${string("op")} takes $key")
  }
}
