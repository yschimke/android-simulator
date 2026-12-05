package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public class HttpReplayTest {

  @After
  public void reset() {
    HttpReplay.reset();
    HttpReplay.setMissListener(null);
  }

  @Test
  public void globMatchesUrlsHostsAndPaths() {
    assertTrue(
        HttpReplay.globMatches(
            "https://api.example.com/v1/feed*",
            "https://api.example.com/v1/feed?page=2",
            false));
    assertTrue(
        HttpReplay.globMatches("*/v1/profile", "https://api.example.com/v1/profile", false));
    assertTrue(
        HttpReplay.globMatches("*.analytics.example", "Events.Analytics.Example", true));
    assertFalse(
        HttpReplay.globMatches("*.analytics.example", "api.example.com", true));
    assertTrue(HttpReplay.globMatches("/v?/items", "/v1/items", false));
    assertFalse(HttpReplay.globMatches("/v?/items", "/v10/items", false));
  }

  @Test
  public void normalizeUrlSortsAndIgnoresQueryParams() {
    String a =
        HttpReplay.normalizeUrl(
            "https://api.example.com/feed?b=2&ts=111&utm_source=app&a=1#frag",
            Set.of("ts", "utm_*"));
    String b =
        HttpReplay.normalizeUrl(
            "https://api.example.com/feed?a=1&b=2&ts=222", Set.of("ts", "utm_*"));
    assertEquals("https://api.example.com/feed?a=1&b=2", a);
    assertEquals(a, b);
  }

  @Test
  public void sequentialHarEntriesAdvanceAndRepeatLast() throws Exception {
    JSONObject har =
        new JSONObject()
            .put(
                "log",
                new JSONObject()
                    .put("version", "1.2")
                    .put(
                        "entries",
                        new JSONArray()
                            .put(harEntry("GET", "https://api.example.com/poll", 200, "first", false))
                            .put(harEntry("GET", "https://api.example.com/poll", 200, "second", false))));
    HttpReplay.loadHar(har, "mem.har");

    HttpReplay.Decision d1 =
        HttpReplay.decide("GET", "https://api.example.com/poll", "api.example.com", "/poll", List.of(), null);
    HttpReplay.Decision d2 =
        HttpReplay.decide("GET", "https://api.example.com/poll", "api.example.com", "/poll", List.of(), null);
    HttpReplay.Decision d3 =
        HttpReplay.decide("GET", "https://api.example.com/poll", "api.example.com", "/poll", List.of(), null);

    assertEquals("first", new String(((HttpReplay.Decision.Respond) d1).body(), StandardCharsets.UTF_8));
    assertEquals("second", new String(((HttpReplay.Decision.Respond) d2).body(), StandardCharsets.UTF_8));
    assertEquals("second", new String(((HttpReplay.Decision.Respond) d3).body(), StandardCharsets.UTF_8));
  }

  @Test
  public void base64HarContentDecodesBinaryBytes() throws Exception {
    byte[] png = new byte[] {(byte) 0x89, 0x50, 0x4e, 0x47};
    JSONObject har =
        new JSONObject()
            .put(
                "log",
                new JSONObject()
                    .put("version", "1.2")
                    .put(
                        "entries",
                        new JSONArray()
                            .put(
                                harEntry(
                                    "GET",
                                    "https://cdn.example.com/img.png",
                                    200,
                                    Base64.getEncoder().encodeToString(png),
                                    true))));
    HttpReplay.loadHar(har, "img.har");
    HttpReplay.Decision d =
        HttpReplay.decide("GET", "https://cdn.example.com/img.png", "cdn.example.com", "/img.png", List.of(), null);
    HttpReplay.Decision.Respond r = (HttpReplay.Decision.Respond) d;
    assertEquals(4, r.body().length);
    assertEquals((byte) 0x89, r.body()[0]);
  }

  @Test
  public void routeRulesTakePrecedenceOverHarAndHonorTimes() throws Exception {
    JSONObject har =
        new JSONObject()
            .put(
                "log",
                new JSONObject()
                    .put("version", "1.2")
                    .put(
                        "entries",
                        new JSONArray()
                            .put(harEntry("GET", "https://api.example.com/feed", 200, "from-har", false))));
    HttpReplay.loadHar(har, "feed.har");

    HttpReplay.applyCommand(
        new JSONObject()
            .put(
                "routes",
                new JSONArray()
                    .put(
                        new JSONObject()
                            .put("match", new JSONObject().put("path", "/feed").put("times", 1))
                            .put("respond", new JSONObject().put("status", 503).put("body", "down")))));

    // First call hits the route rule (503)
    HttpReplay.Decision first =
        HttpReplay.decide("GET", "https://api.example.com/feed", "api.example.com", "/feed", List.of(), null);
    assertEquals(503, ((HttpReplay.Decision.Respond) first).status());

    // Second call falls through to HAR replay (200)
    HttpReplay.Decision second =
        HttpReplay.decide("GET", "https://api.example.com/feed", "api.example.com", "/feed", List.of(), null);
    assertEquals(200, ((HttpReplay.Decision.Respond) second).status());
    assertEquals("from-har", new String(((HttpReplay.Decision.Respond) second).body(), StandardCharsets.UTF_8));
  }

  @Test
  public void errorMissPolicyReportsAndPassesThrough() throws Exception {
    JSONObject har =
        new JSONObject()
            .put("log", new JSONObject().put("version", "1.2").put("entries", new JSONArray()));
    HttpReplay.loadHar(har, "empty.har");
    HttpReplay.setMissPolicy(HttpReplay.MissPolicy.ERROR);
    String[] reported = new String[1];
    HttpReplay.setMissListener(msg -> reported[0] = msg);

    HttpReplay.Decision d =
        HttpReplay.decide("GET", "https://api.example.com/x", "api.example.com", "/x", Collections.emptyList(), null);
    HttpReplay.Decision.Miss miss = (HttpReplay.Decision.Miss) d;
    assertFalse(miss.fail());
    assertTrue(miss.reportError());
    assertTrue(reported[0].contains("GET https://api.example.com/x"));
  }

  @Test
  public void distinctRecordedBodiesRejectUnmatchedBody() throws Exception {
    JSONObject e1 = harEntry("POST", "https://api.example.com/rpc", 200, "r1", false);
    e1.getJSONObject("request")
        .put("postData", new JSONObject().put("mimeType", "application/json").put("text", "{\"n\":1}"));
    JSONObject e2 = harEntry("POST", "https://api.example.com/rpc", 200, "r2", false);
    e2.getJSONObject("request")
        .put("postData", new JSONObject().put("mimeType", "application/json").put("text", "{\"n\":2}"));
    JSONObject har =
        new JSONObject()
            .put("log", new JSONObject().put("version", "1.2").put("entries", new JSONArray().put(e1).put(e2)));
    HttpReplay.loadHar(har, "rpc.har");

    HttpReplay.Decision hit =
        HttpReplay.decide(
            "POST",
            "https://api.example.com/rpc",
            "api.example.com",
            "/rpc",
            List.of(),
            "{\"n\":2}".getBytes(StandardCharsets.UTF_8));
    assertEquals("r2", new String(((HttpReplay.Decision.Respond) hit).body(), StandardCharsets.UTF_8));

    HttpReplay.Decision miss =
        HttpReplay.decide(
            "POST",
            "https://api.example.com/rpc",
            "api.example.com",
            "/rpc",
            List.of(),
            "{\"n\":3}".getBytes(StandardCharsets.UTF_8));
    assertTrue("expected replay miss for unmatched body, got " + miss, miss instanceof HttpReplay.Decision.Miss);
  }

  private static JSONObject harEntry(
      String method, String url, int status, String body, boolean base64) throws Exception {
    JSONObject content = new JSONObject().put("mimeType", base64 ? "image/png" : "text/plain").put("text", body);
    if (base64) content.put("encoding", "base64");
    return new JSONObject()
        .put("request", new JSONObject().put("method", method).put("url", url))
        .put(
            "response",
            new JSONObject()
                .put("status", status)
                .put("statusText", "OK")
                .put("httpVersion", "HTTP/1.1")
                .put("headers", new JSONArray())
                .put("content", content));
  }
}
