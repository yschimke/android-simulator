package ee.schimke.composeai.simulator.inspect;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * HTTP Archive 1.2 (the format Chrome DevTools' "Save all as HAR" writes, and imports) of the
 * inspector's exchanges. Timings have what OkHttp's network interceptors can tell apart: {@code
 * wait} (to the response headers) and {@code receive} (to the end of the body); connect, DNS and
 * TLS are not split out ({@code -1}) and are counted in {@code wait}.
 */
final class Har {
  private Har() {}

  static JSONObject of(List<HttpExchange> exchanges, boolean redact) throws JSONException {
    JSONArray entries = new JSONArray();
    for (HttpExchange e : exchanges) entries.put(entry(e, redact));
    JSONObject creator = new JSONObject().put("name", "android-simulator").put("version", "1");
    JSONObject log =
        new JSONObject()
            .put("version", "1.2")
            .put("creator", creator)
            .put("pages", new JSONArray())
            .put("entries", entries);
    return new JSONObject().put("log", log);
  }

  static JSONObject entry(HttpExchange e, boolean redact) throws JSONException {
    double wait = Math.max(0, e.waitMs());
    double total = e.totalMs() < 0 ? wait : e.totalMs();
    String version = httpVersion(e.protocol());
    JSONObject request =
        new JSONObject()
            .put("method", e.method)
            .put("url", e.url)
            .put("httpVersion", version)
            .put("cookies", new JSONArray())
            .put("headers", headers(e.requestHeaders, redact))
            .put("queryString", query(e.url))
            .put("headersSize", -1)
            .put("bodySize", e.requestBody != null ? e.requestBody.length : e.requestBodySize);
    if (e.requestBody != null || e.requestBodyOmitted != null) {
      JSONObject post =
          new JSONObject()
              .put("mimeType", e.requestContentType == null ? "" : e.requestContentType);
      if (e.requestBody != null) {
        String text = HttpInspector.utf8(e.requestBody);
        post.put(
            "text",
            text != null ? text : java.util.Base64.getEncoder().encodeToString(e.requestBody));
        if (text == null) post.put("comment", "base64");
      } else {
        post.put("text", "").put("comment", "not kept: " + e.requestBodyOmitted);
      }
      request.put("postData", post);
    }
    JSONObject content =
        new JSONObject()
            .put("mimeType", e.responseContentType() == null ? "" : e.responseContentType());
    HttpInspector.Decoded decoded =
        HttpInspector.decode(e.responseBody(), e.responseHeader("Content-Encoding"));
    content.put("size", decoded.bytes().length);
    if (decoded.bytes().length > 0) {
      String text = decoded.encoding() == null ? HttpInspector.utf8(decoded.bytes()) : null;
      if (text != null) {
        content.put("text", text);
      } else {
        content
            .put("text", java.util.Base64.getEncoder().encodeToString(decoded.bytes()))
            .put("encoding", "base64");
      }
    }
    if (decoded.truncated()) {
      content.put("comment", "decoded body truncated at " + HttpInspector.MAX_BODY + " bytes");
    }
    if (e.responseTruncated()) {
      content.put("comment", "truncated at " + HttpInspector.MAX_BODY + " bytes");
    }
    String location = e.responseHeader("Location");
    JSONObject response =
        new JSONObject()
            .put("status", e.code())
            .put("statusText", e.message() == null ? "" : e.message())
            .put("httpVersion", version)
            .put("cookies", new JSONArray())
            .put("headers", headers(e.responseHeaders(), redact))
            .put("content", content)
            .put("redirectURL", location == null ? "" : location)
            .put("headersSize", -1)
            .put("bodySize", e.responseBytes());
    if (e.error() != null) response.put("_error", e.error());
    JSONObject timings =
        new JSONObject()
            .put("blocked", -1)
            .put("dns", -1)
            .put("connect", -1)
            .put("ssl", -1)
            .put("send", 0)
            .put("wait", wait)
            .put("receive", Math.max(0, total - wait));
    return new JSONObject()
        .put("startedDateTime", Instant.ofEpochMilli(e.startedMillis).toString())
        .put("time", total)
        .put("request", request)
        .put("response", response)
        .put("cache", new JSONObject())
        .put("timings", timings);
  }

  /** OkHttp's protocol name as HAR writes it: {@code HTTP/1.1}, {@code h2}, {@code h3}. */
  static String httpVersion(String protocol) {
    if (protocol == null) return "";
    return protocol.startsWith("http/") ? protocol.toUpperCase(java.util.Locale.ROOT) : protocol;
  }

  private static JSONArray headers(List<HttpExchange.Header> headers, boolean redact)
      throws JSONException {
    JSONArray array = new JSONArray();
    for (HttpExchange.Header h : headers) {
      array.put(
          new JSONObject().put("name", h.name()).put("value", HttpInspector.value(h, redact)));
    }
    return array;
  }

  private static String unescape(String part) {
    try {
      return URLDecoder.decode(part, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      return part;
    }
  }

  private static JSONArray query(String url) throws JSONException {
    JSONArray array = new JSONArray();
    String raw;
    try {
      raw = URI.create(url).getRawQuery();
    } catch (IllegalArgumentException e) {
      return array;
    }
    if (raw == null || raw.isEmpty()) return array;
    for (String pair : raw.split("&")) {
      int eq = pair.indexOf('=');
      String name = eq < 0 ? pair : pair.substring(0, eq);
      String value = eq < 0 ? "" : pair.substring(eq + 1);
      array.put(new JSONObject().put("name", unescape(name)).put("value", unescape(value)));
    }
    return array;
  }
}
