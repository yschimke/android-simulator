package ee.schimke.composeai.simulator.testing

import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import java.io.File
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * The app's browser, in whichever `--browser` mode the run has (`docs/SIMULATOR.md`, "The browser";
 * [Simulator.start]'s `browser`).
 *
 * ```
 * val browser = sim.browser()
 * assumeTrue(browser.reason ?: "", browser.available(start = true))
 * val mark = sim.mark()
 * sim.tap("Connect")
 * val page = browser.awaitOpen(since = mark)
 * if (browser.mode == "script") browser.answer("rcha://auth-callback?code=abc&state=…")
 * else {
 *   browser.fill("#username", "restore")
 *   browser.fill("#password", "secret")
 *   browser.click("text=Log in")
 * }
 * browser.awaitReturn(since = mark)
 * ```
 * - `script`: no page loads; the test answers the open page with the URL the browser went to last
 *   ([answer]) or backs out of it ([cancel]).
 * - `host` (the CLI's): the page is a tab of the host's Chromium; [fill], [click], [waitFor] and
 *   [eval] are the CLI's `browser` command, with its selectors.
 * - `device`: the page is on the device's screen, its fields and links nodes of the hierarchy (the
 *   element's `id` is the node's `resourceId`, its label the `desc`), so [fill] and [click] tap and
 *   type there. `#id` and `text=Label` select alike in both modes; any other selector is a CSS
 *   selector in `host` and a label in `device`.
 * - `none`: links are `handoff` events; nothing opens.
 */
public class Browser(private val sim: Simulator, private val on: AppSimulatorDevice = sim.device) {

  /** Why no browser is available, once [available] found none. */
  public var reason: String? = null
    private set

  /**
   * The `browser` command's answer: the `mode`, and the open `pages` (`device`), `pending` ones
   * (`script`) or `tabs` (`host`). Without a browser, `mode` `none` and `available` false.
   */
  public fun state(): JsonObject = stateOrNone(emptyArray())

  /** `device`, `script`, `host` or `none`. */
  public val mode: String
    get() = state().string("mode") ?: "none"

  /**
   * Whether a link opens a page: false for `none`, and for `device` or `host` once Chromium could
   * not start. In `device` mode [start] starts its Chromium now rather than on the first link, so a
   * test learns before it taps whether there is one. [reason] says why there is none.
   */
  public fun available(start: Boolean = false): Boolean {
    val state = stateOrNone(if (start) arrayOf("start" to true) else emptyArray())
    if ((state["available"] as? JsonPrimitive)?.booleanOrNull == false) {
      reason = state.string("error") ?: "no browser"
      return false
    }
    if (state.string("mode") == "host") {
      sim.events
        .lastOrNull { isBrowser(it, "error") }
        ?.let {
          reason = it.string("error") ?: "the host browser did not start"
          return false
        }
    }
    return true
  }

  // -- events ----------------------------------------------------------------------------------

  /**
   * The `browser` event `op: open` at or after [since]: the page's `url`, and its `id` (`script`),
   * `tab` (`host`) or `customTab` and `intent` (`device`, `script`).
   */
  public fun awaitOpen(since: Int = 0, timeoutMillis: Long = 30_000): JsonObject =
    await("open", since, timeoutMillis) { true }

  /** The first `navigate` at or after [since] whose `url` contains [urlContains]. */
  public fun awaitNavigate(
    urlContains: String,
    since: Int = 0,
    timeoutMillis: Long = 30_000,
  ): JsonObject =
    await("navigate", since, timeoutMillis) { urlContains in it.string("url").orEmpty() }

  /** The `return` at or after [since]: the page handed the device a URL (`to`). */
  public fun awaitReturn(since: Int = 0, timeoutMillis: Long = 30_000): JsonObject =
    await("return", since, timeoutMillis) { true }

  public fun awaitClosed(since: Int = 0, timeoutMillis: Long = 30_000): JsonObject =
    await("closed", since, timeoutMillis) { true }

  // -- script mode -----------------------------------------------------------------------------

  /**
   * `script`: the browser went to [url] last; it closes and starts [url] as a browser starts a link
   * it does not load (an OAuth redirect to the app's scheme). [page] is the open page's `id`, else
   * the oldest.
   */
  public fun answer(url: String, page: Int? = null): JsonObject =
    sim.command("browser", "url" to url, *page(page), on = on)

  /** `script`: backs out of the page with nothing handed back. */
  public fun cancel(page: Int? = null): JsonObject =
    sim.command("browser", "cancel" to true, *page(page), on = on)

  // -- the page: host and device ---------------------------------------------------------------

  /** Types [value] into the field [selector] picks, replacing what it held. */
  public fun fill(
    selector: String,
    value: String,
    tab: Int? = null,
    timeoutMillis: Long = 10_000,
  ): JsonObject {
    if (mode == "host") {
      return host(
        "fill",
        tab,
        "selector" to selector,
        "value" to value,
        "timeoutMs" to timeoutMillis,
      )
    }
    tapNode(selector, timeoutMillis, settle = false)
    val reply = sim.typeText(value, on = on, replace = true)
    sim.waitStill(1500, on = on)
    return reply
  }

  /** Clicks the element [selector] picks (a link, a button). */
  public fun click(selector: String, tab: Int? = null, timeoutMillis: Long = 10_000) {
    if (mode == "host") {
      host("click", tab, "selector" to selector, "timeoutMs" to timeoutMillis)
      return
    }
    tapNode(selector, timeoutMillis, settle = true)
  }

  /**
   * Waits for [selector] to be on the page, or for [url] to be in the page's URL; whether it
   * happened in [timeoutMillis].
   */
  public fun waitFor(
    selector: String? = null,
    url: String? = null,
    tab: Int? = null,
    timeoutMillis: Long = 10_000,
  ): Boolean {
    require(selector != null || url != null) { "waitFor takes a selector or a url" }
    if (mode == "host") {
      val args = buildList {
        add("timeoutMs" to timeoutMillis)
        if (selector != null) add("selector" to selector)
        if (url != null) add("url" to url)
      }
      return (host("wait", tab, *args.toTypedArray())["met"] as? JsonPrimitive)?.booleanOrNull ==
        true
    }
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (true) {
      val met =
        if (url != null) {
          state()["pages"]?.jsonArray.orEmpty().any { url in it.jsonObject.string("url").orEmpty() }
        } else {
          findNode(selector!!).isNotEmpty()
        }
      if (met) return true
      if (System.currentTimeMillis() > deadline) return false
      sim.command("wait", "ms" to 500, on = on)
    }
  }

  /** `host`: [expression]'s value in the page (a promise awaited). */
  public fun eval(expression: String, tab: Int? = null): JsonElement? =
    host("eval", tab, "expression" to expression)["value"]

  /** A PNG of the page at [file]: the tab's (`host`) or the device's screen showing it. */
  public fun screenshot(file: File, tab: Int? = null): File {
    if (mode != "host") return sim.screenshot(file, on = on)
    file.absoluteFile.parentFile?.mkdirs()
    host("screenshot", tab, "path" to file.absolutePath)
    return file
  }

  /**
   * Closes the page without handing back, as backing out of it does: the tab (`host`), the open
   * page (`script`) or the browser screen (`device`, Back until it goes).
   */
  public fun close(tab: Int? = null) {
    when (mode) {
      "host" -> host("close", tab)
      "script" -> cancel()
      else -> {
        repeat(10) {
          if (state()["pages"]?.jsonArray.isNullOrEmpty()) return
          sim.back(on = on)
        }
        error("the device's browser did not close")
      }
    }
  }

  // -- plumbing --------------------------------------------------------------------------------

  private fun stateOrNone(args: Array<Pair<String, Any?>>): JsonObject =
    try {
      sim.command("browser", *args, on = on)
    } catch (e: IllegalStateException) {
      // `none`: the simulator has no browser command to answer.
      JsonObject(
        mapOf(
          "mode" to JsonPrimitive("none"),
          "available" to JsonPrimitive(false),
          "error" to JsonPrimitive(e.message ?: "no browser"),
        ),
      )
    }

  private fun host(op: String, tab: Int?, vararg args: Pair<String, Any?>): JsonObject =
    sim.command(
      "browser",
      "op" to op,
      *args,
      *(if (tab == null) emptyArray() else arrayOf("tab" to tab)),
      on = on,
    )

  private fun page(page: Int?): Array<Pair<String, Any?>> =
    if (page == null) emptyArray() else arrayOf("answer" to page)

  /** A page selector as the device's hierarchy finds it: `#id` is a `resourceId`, else a label. */
  private fun findNode(selector: String): List<JsonObject> =
    if (selector.startsWith("#")) {
      sim
        .command("find", "resourceId" to selector.substring(1), on = on)["nodes"]
        ?.jsonArray
        .orEmpty()
        .map { it.jsonObject }
    } else {
      sim.find(selector.removePrefix("text="), on = on)
    }

  private fun tapNode(selector: String, timeoutMillis: Long, settle: Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (findNode(selector).isEmpty()) {
      check(System.currentTimeMillis() < deadline) {
        "$selector is not on the page; the screen has ${sim.texts(on = on).take(40)}"
      }
      sim.command("wait", "ms" to 500, on = on)
    }
    if (selector.startsWith("#")) {
      sim.command("tap", "resourceId" to selector.substring(1), on = on)
      if (settle) sim.waitStill(on = on)
    } else {
      sim.tap(selector.removePrefix("text="), settle = settle, on = on)
    }
  }

  private fun isBrowser(event: JsonObject, op: String): Boolean =
    event.string("event") == "browser" &&
      event.string("op") == op &&
      event.string("device").let { it == null || it == on.id }

  private fun await(
    op: String,
    since: Int,
    timeoutMillis: Long,
    match: (JsonObject) -> Boolean,
  ): JsonObject = sim.awaitEvent("browser", since, timeoutMillis) { isBrowser(it, op) && match(it) }
}
