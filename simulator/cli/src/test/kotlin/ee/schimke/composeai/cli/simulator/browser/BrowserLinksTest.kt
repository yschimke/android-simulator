package ee.schimke.composeai.cli.simulator.browser

import ee.schimke.composeai.chromium.Chromium
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** [BrowserLinks]: which navigations a browser hands to the device, and as what intent. */
class BrowserLinksTest {

  private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject

  @Test
  fun `the web and the browser's own pages stay in the browser`() {
    for (url in
      listOf(
        "http://10.0.2.2:8123/auth/authorize?x=1",
        "https://example.com/",
        "about:blank",
        "data:text/html,hi",
        "blob:https://a.b/123",
        "javascript:void(0)",
        "chrome-error://chromewebdata/",
        "relative/path",
      )) {
      assertTrue(BrowserLinks.loadsItself(url), url)
      assertNull(BrowserLinks.intentFor(url), url)
    }
  }

  @Test
  fun `a custom scheme becomes a browsable VIEW of it`() {
    assertEquals(
      json(
        """{"action":"android.intent.action.VIEW","data":"rcha://auth-callback?code=abc&state=xyz",
          "categories":["android.intent.category.BROWSABLE"],"flags":["NEW_TASK"]}""",
      ),
      BrowserLinks.intentFor("rcha://auth-callback?code=abc&state=xyz"),
    )
    assertEquals(
      "mailto:a@b.c",
      BrowserLinks.intentFor("mailto:a@b.c")!!["data"].toString().trim('"'),
    )
    assertEquals("com.example.app", BrowserLinks.schemeOf("com.example.app:/oauth2redirect"))
  }

  @Test
  fun `an intent URL is the intent it encodes`() {
    assertEquals(
      json(
        """{"action":"android.intent.action.VIEW","data":"myapp://cb/path?x=1",
          "package":"com.example","categories":["android.intent.category.BROWSABLE"],
          "flags":["NEW_TASK"],
          "extras":{"browser_fallback_url":"https://example.com/a b","flag":true,
            "n":{"type":"int","value":3}}}""",
      ),
      BrowserLinks.intentFor(
        "intent://cb/path?x=1#Intent;scheme=myapp;package=com.example;" +
          "S.browser_fallback_url=https%3A%2F%2Fexample.com%2Fa%20b;B.flag=true;i.n=3;end",
      ),
    )
    assertEquals(
      json(
        """{"action":"com.example.SCAN",
          "categories":["android.intent.category.BROWSABLE","android.intent.category.DEFAULT"],
          "flags":["NEW_TASK"]}""",
      ),
      BrowserLinks.intentFor(
        "intent:#Intent;action=com.example.SCAN;category=android.intent.category.DEFAULT;" +
          "component=com.example/.Scan;end",
      ),
    )
    assertNull(BrowserLinks.fromIntentUrl("intent://nothing-encoded"))
  }

  @Test
  fun `only a browser's VIEW of a web link opens a tab`() {
    assertEquals(
      "https://example.com/x",
      BrowserBroker.linkOf(
        json(
          """{"event":"handoff","handler":"com.android.browser",
            "intent":{"action":"android.intent.action.VIEW","data":"https://example.com/x"}}""",
        ),
      ),
    )
    // AppAuth's Custom Tab intent: a VIEW with the browser's package and extras.
    assertEquals(
      "http://10.0.2.2:8123/auth/authorize?a=1",
      BrowserBroker.linkOf(
        json(
          """{"event":"handoff","handler":"com.android.browser",
            "intent":{"action":"android.intent.action.VIEW","package":"com.android.browser",
              "data":"http://10.0.2.2:8123/auth/authorize?a=1",
              "extras":{"android.support.customtabs.extra.SESSION":null}}}""",
        ),
      ),
    )
    for (other in
      listOf(
        """{"event":"handoff","handler":"com.android.dialer",
          "intent":{"action":"android.intent.action.DIAL","data":"tel:123"}}""",
        """{"event":"handoff","handler":"com.android.intentresolver",
          "intent":{"action":"android.intent.action.SEND"}}""",
        """{"event":"activity","intent":{"action":"android.intent.action.VIEW",
          "data":"https://example.com"}}""",
      )) {
      assertNull(BrowserBroker.linkOf(json(other)), other)
    }
  }

  @Test
  fun `the sandbox is off where it cannot start`() {
    assertTrue(Chromium.sandboxUnavailable("root", null))
    // A runner's user, on Ubuntu with unprivileged user namespaces restricted.
    assertTrue(Chromium.sandboxUnavailable("runner", "1\n"))
    assertFalse(Chromium.sandboxUnavailable("runner", "0\n"))
  }
}
