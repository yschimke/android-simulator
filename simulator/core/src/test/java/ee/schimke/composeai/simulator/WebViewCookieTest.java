package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * How the WebView's cookie jar names a cookie and moves it between Chromium and its own store: a
 * browser's key, partition included, and every attribute {@code Storage.setCookies} takes back.
 */
public class WebViewCookieTest {

  private static JSONObject chromiumCookie() throws Exception {
    // As Storage.getCookies reports a partitioned (CHIPS) cookie.
    return new JSONObject()
        .put("name", "id")
        .put("value", "1")
        .put("domain", "embed.test")
        .put("path", "/")
        .put("expires", 2_000_000_000.0)
        .put("size", 3)
        .put("httpOnly", false)
        .put("secure", true)
        .put("session", false)
        .put("sameSite", "None")
        .put("priority", "High")
        .put("sameParty", false)
        .put("sourceScheme", "Secure")
        .put("sourcePort", 443)
        .put(
            "partitionKey",
            new JSONObject()
                .put("topLevelSite", "https://top.test")
                .put("hasCrossSiteAncestor", true));
  }

  @Test
  public void aHeldCookieKeepsItsPartitionAndEveryAttributeSetCookiesTakes() throws Exception {
    JSONObject param = WebViewTab.cookieParam(chromiumCookie());
    assertEquals(
        "https://top.test", param.getJSONObject("partitionKey").getString("topLevelSite"));
    assertTrue(param.getJSONObject("partitionKey").getBoolean("hasCrossSiteAncestor"));
    assertEquals("High", param.getString("priority"));
    assertEquals("Secure", param.getString("sourceScheme"));
    assertEquals(443, param.getInt("sourcePort"));
    assertFalse(param.getBoolean("sameParty"));
    assertEquals("None", param.getString("sameSite"));
    assertEquals(2_000_000_000.0, param.getDouble("expires"), 0);
    // Reported, not settable.
    assertFalse(param.has("size"));
    assertFalse(param.has("session"));
  }

  @Test
  public void aPartitionedCookieAndAnUnpartitionedOneAreTwoCookies() throws Exception {
    JSONObject partitioned = WebViewTab.cookieParam(chromiumCookie());
    JSONObject unpartitioned = WebViewTab.cookieParam(chromiumCookie());
    unpartitioned.remove("partitionKey");
    JSONObject otherPartition = WebViewTab.cookieParam(chromiumCookie());
    otherPartition.getJSONObject("partitionKey").put("topLevelSite", "https://other.test");
    assertNotEquals(WebViewTab.cookieKey(partitioned), WebViewTab.cookieKey(unpartitioned));
    assertNotEquals(WebViewTab.cookieKey(partitioned), WebViewTab.cookieKey(otherPartition));
    assertEquals(
        WebViewTab.cookieKey(partitioned), WebViewTab.cookieKey(WebViewTab.cookieParam(chromiumCookie())));
  }

  @Test
  public void aDomainWithOrWithoutItsDotIsOneKey() throws Exception {
    JSONObject dotted = new JSONObject().put("name", "a").put("domain", ".x.test").put("path", "/");
    JSONObject bare = new JSONObject().put("name", "a").put("domain", "X.test").put("path", "/");
    assertEquals(WebViewTab.cookieKey(dotted), WebViewTab.cookieKey(bare));
  }
}
