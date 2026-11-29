package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import ee.schimke.composeai.simulator.net.NetworkGate;
import ee.schimke.composeai.simulator.net.SocketLog;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** The NetLog export against the checks Chrome's netlog viewer makes when it loads a file. */
public class NetLogTest {

  @Test
  public void socketsBecomeSocketSourcesTheViewerAccepts() throws Exception {
    assertTrue(NetworkGate.install().contains("sockets"));
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(200, body.length);
          try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    SocketLog.clear();
    SocketLog.record(true);
    try {
      get("http://localhost:" + server.getAddress().getPort() + "/");
    } finally {
      SocketLog.record(false);
      server.stop(0);
    }

    JSONObject log = NetLog.of(List.of(), SocketLog.events(), true);
    assertViewerLoads(log);
    List<String> names = names(log);
    assertTrue(names.toString(), names.contains("BEGIN TCP_CONNECT"));
    assertTrue(names.toString(), names.contains("END TCP_CONNECT"));
    assertTrue(names.toString(), names.contains("NONE SOCKET_BYTES_SENT"));
    assertTrue(names.toString(), names.contains("NONE SOCKET_BYTES_RECEIVED"));
    assertTrue(names.toString(), names.contains("END SOCKET_ALIVE"));
    JSONObject connect = first(log, "TCP_CONNECT", NetLog.PHASE_BEGIN);
    assertEquals("localhost", connect.getJSONObject("params").getString("host"));
    assertTrue(
        connect.toString(),
        connect
            .getJSONObject("params")
            .getJSONArray("address_list")
            .getString(0)
            .endsWith(":" + server.getAddress().getPort()));
  }

  @Test
  public void netErrorsFollowChromesNames() {
    assertEquals(-105, NetLog.netError("java.net.UnknownHostException: nowhere"));
    assertEquals(-102, NetLog.netError("java.net.ConnectException: Connection refused"));
    assertEquals(-324, NetLog.netError("java.io.IOException: unexpected end of stream on …"));
    assertEquals(-7, NetLog.netError("java.net.SocketTimeoutException: timeout"));
    assertEquals(-2, NetLog.netError("java.io.IOException: something else"));
  }

  /**
   * What the netlog viewer's {@code loadLogDump} and {@code areValidConstants} require (it drops an
   * event that fails them), events in time order, and no END without its BEGIN.
   */
  static void assertViewerLoads(JSONObject log) throws Exception {
    JSONObject constants = log.getJSONObject("constants");
    for (String key :
        new String[] {
          "logEventTypes",
          "clientInfo",
          "logEventPhase",
          "logSourceType",
          "loadFlag",
          "netError",
          "addressFamily"
        }) {
      assertTrue(key, constants.get(key) instanceof JSONObject);
    }
    Long.parseLong(constants.getString("timeTickOffset"));
    assertEquals(1, constants.getInt("logFormatVersion"));
    assertTrue(log.get("events") instanceof JSONArray);
    Map<Integer, String> types = inverse(constants.getJSONObject("logEventTypes"));
    Map<Integer, String> sources = inverse(constants.getJSONObject("logSourceType"));
    Map<Integer, String> phases = inverse(constants.getJSONObject("logEventPhase"));
    Map<String, Integer> open = new HashMap<>();
    JSONArray events = log.getJSONArray("events");
    long last = -1;
    for (int i = 0; i < events.length(); i++) {
      JSONObject e = events.getJSONObject(i);
      assertTrue(e.toString(), e.get("source") instanceof JSONObject);
      assertTrue(e.toString(), e.get("time") instanceof String);
      long time = Long.parseLong(e.getString("time"));
      assertTrue("events in time order", time >= last);
      last = time;
      assertTrue(e.toString(), types.containsKey(e.getInt("type")));
      assertTrue(e.toString(), sources.containsKey(e.getJSONObject("source").getInt("type")));
      String phase = phases.get(e.getInt("phase"));
      assertTrue(e.toString(), phase != null);
      String key = e.getJSONObject("source").getLong("id") + " " + types.get(e.getInt("type"));
      if (phase.equals("PHASE_BEGIN")) open.merge(key, 1, Integer::sum);
      if (phase.equals("PHASE_END")) {
        assertTrue("END without BEGIN: " + key, open.getOrDefault(key, 0) > 0);
        open.merge(key, -1, Integer::sum);
      }
    }
    // A BEGIN left open is a source still alive at export (an open socket, a pooled
    // connection), which the viewer shows as active; an END without its BEGIN is malformed.
  }

  static List<String> names(JSONObject log) throws Exception {
    Map<Integer, String> types =
        inverse(log.getJSONObject("constants").getJSONObject("logEventTypes"));
    String[] phase = {"NONE", "BEGIN", "END"};
    List<String> out = new ArrayList<>();
    JSONArray events = log.getJSONArray("events");
    for (int i = 0; i < events.length(); i++) {
      JSONObject e = events.getJSONObject(i);
      out.add(phase[e.getInt("phase")] + " " + types.get(e.getInt("type")));
    }
    return out;
  }

  static JSONObject first(JSONObject log, String type, int phase) throws Exception {
    int id = log.getJSONObject("constants").getJSONObject("logEventTypes").getInt(type);
    JSONArray events = log.getJSONArray("events");
    for (int i = 0; i < events.length(); i++) {
      JSONObject e = events.getJSONObject(i);
      if (e.getInt("type") == id && e.getInt("phase") == phase) return e;
    }
    throw new AssertionError("no " + type);
  }

  private static Map<Integer, String> inverse(JSONObject map) throws Exception {
    Map<Integer, String> out = new HashMap<>();
    Iterator<String> keys = map.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      out.put(map.getInt(key), key);
    }
    return out;
  }

  /** A request on a socket of its own, read to the end and closed: every event deterministic. */
  private static void get(String url) throws IOException {
    URL u = new URL(url);
    try (java.net.Socket socket = new java.net.Socket()) {
      socket.connect(new InetSocketAddress(u.getHost(), u.getPort()));
      OutputStream out = socket.getOutputStream();
      out.write(
          ("GET "
                  + u.getPath()
                  + " HTTP/1.1\r\nHost: "
                  + u.getHost()
                  + "\r\nConnection: close\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      try (InputStream in = socket.getInputStream()) {
        in.readAllBytes();
      }
    }
  }
}
