package ee.schimke.composeai.cli.simulator.browser

import kotlinx.serialization.json.JsonElement

/**
 * A browser the broker ([BrowserBroker]) opens the app's pages in and reads back from: the host's
 * Chromium over DevTools ([CdpBrowser]), or a fake in tests. Tabs are numbered from 1 in the order
 * they open, the app's and the pages' own (`window.open`, `target=_blank`) alike.
 */
internal interface BrowserHost : AutoCloseable {

  /** What the browser tells the broker, from a thread of its own. */
  interface Listener {
    /** A tab opened: one [BrowserHost.open] asked for, or a popup of [opener]'s. */
    fun opened(tab: Int, url: String, opener: Int?)

    /** [tab]'s top frame navigated to [url]. */
    fun navigated(tab: Int, url: String)

    /**
     * [tab] started to navigate to [url], which the browser does not load itself
     * ([BrowserLinks.loadsItself]); the navigation is stopped.
     */
    fun handBack(tab: Int, url: String)

    /**
     * [tab] closed: asked to ([close]'s reason), by the page (`page`), or with the browser
     * (`browser`).
     */
    fun closed(tab: Int, reason: String)
  }

  data class Tab(val tab: Int, val url: String, val title: String, val opener: Int?)

  /** Whether the browser is headless (no window). */
  val headless: Boolean

  /** What the browser is (its binary), for `state`. */
  val description: String

  /** Opens [url] in a new tab; its number. */
  fun open(url: String): Int

  fun tabs(): List<Tab>

  /** Closes [tab]; its `closed` event gives [reason]. */
  fun close(tab: Int, reason: String)

  /** Whether the browser is still there: a headed one ends when its last window closes. */
  val alive: Boolean

  /** [tab]'s viewport as a PNG. */
  fun screenshot(tab: Int): ByteArray

  /**
   * Types [value] into the element [selector] matches ([BrowserSelectors]), replacing what it held,
   * waiting up to [timeoutMs] for it to appear.
   */
  fun fill(tab: Int, selector: String, value: String, timeoutMs: Long)

  /** Clicks the element [selector] matches, as the mouse does, waiting up to [timeoutMs]. */
  fun click(tab: Int, selector: String, timeoutMs: Long)

  /** Evaluates [expression] in [tab]'s page, awaiting a promise; its JSON value. */
  fun eval(tab: Int, expression: String): JsonElement

  /**
   * Waits up to [timeoutMs] for [selector] to match an element, or (with a null selector) for
   * [urlContains] to be in the tab's URL. Whether it happened.
   */
  fun waitFor(tab: Int, selector: String?, urlContains: String?, timeoutMs: Long): Boolean
}
