package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

/** {@link Peers}: a process that gets its device's events and sends commands back. */
public class PeersTest {

  /**
   * A peer that logs a line, then for each {@code gatt} write sends a {@code bluetooth notify} of
   * the same value, and reports each reply it reads on stderr.
   */
  private static final String PEER =
      "import json, sys\n"
          + "print('peer up', flush=True)\n"
          + "n = 0\n"
          + "for line in sys.stdin:\n"
          + "    m = json.loads(line)\n"
          + "    if m.get('event') == 'gatt':\n"
          + "        n += 1\n"
          + "        print(json.dumps({'id': n, 'cmd': 'bluetooth', 'op': 'notify',"
          + " 'address': m['address'], 'value': m['value']}), flush=True)\n"
          + "    elif 'id' in m:\n"
          + "        print('reply', m['id'], m['ok'], file=sys.stderr, flush=True)\n";

  private record Submitted(String line, Session.Replies replies) {}

  private final LinkedBlockingQueue<Submitted> submitted = new LinkedBlockingQueue<>();
  private final LinkedBlockingQueue<JSONObject> events = new LinkedBlockingQueue<>();
  private final Protocol protocol = Protocol.create();
  private final Peers peers =
      new Peers(protocol, (line, replies) -> submitted.add(new Submitted(line, replies)));

  {
    protocol.addListener(events::add);
  }

  @After
  public void stop() throws Exception {
    JSONArray all = peers.status().getJSONArray("peers");
    for (int i = 0; i < all.length(); i++) {
      peers.command(
          new JSONObject().put("op", "stop").put("name", all.getJSONObject(i).getString("name")));
    }
  }

  private JSONObject start(String name, String address) throws Exception {
    return peers.command(
        new JSONObject()
            .put("name", name)
            .put("command", new JSONArray().put("python3").put("-c").put(PEER))
            .put("addresses", new JSONArray().put(address)));
  }

  private JSONObject event(String name, long timeoutSeconds) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
    while (System.nanoTime() < deadline) {
      JSONObject e = events.poll(100, TimeUnit.MILLISECONDS);
      if (e != null && name.equals(e.optString("event"))) return e;
    }
    return null;
  }

  @Test
  public void aPeerGetsOnlyItsDevicesEventsAndItsCommandsAreRunWithRepliesBackToIt()
      throws Exception {
    JSONObject started = start("radio", "c0:ff:ee:00:00:01");
    assertTrue(started.getBoolean("alive"));
    assertEquals("C0:FF:EE:00:00:01", started.getJSONArray("addresses").getString(0));

    protocol.event(
        "gatt", new JSONObject().put("address", "AA:AA:AA:AA:AA:AA").put("op", "write").put("value", "ff"));
    protocol.event(
        "gatt", new JSONObject().put("address", "C0:FF:EE:00:00:01").put("op", "write").put("value", "0102"));

    Submitted command = submitted.poll(10, TimeUnit.SECONDS);
    assertNotNull("the peer sent no command", command);
    JSONObject sent = new JSONObject(command.line());
    assertEquals("notify", sent.getString("op"));
    assertEquals("0102", sent.getString("value"));
    // Only its own device's event reached it: one command, for the second event.
    assertNull(submitted.poll(500, TimeUnit.MILLISECONDS));

    command.replies().ok(sent.get("id"), new JSONObject().put("delivered", 1));
    JSONObject stopped = peers.command(new JSONObject().put("op", "stop").put("name", "radio"));
    assertEquals("radio", stopped.getString("stopped"));
    JSONObject exit = event("peer", 10);
    while (exit != null && !"exit".equals(exit.optString("op"))) exit = event("peer", 10);
    assertNotNull("no exit event", exit);
    assertEquals("radio", exit.getString("name"));
    assertEquals(0, peers.status().getJSONArray("peers").length());
  }

  @Test
  public void aPeerNeedsAnAddressOrEventsAndANameNotInUse() throws Exception {
    JSONObject noFilter =
        new JSONObject().put("name", "x").put("command", new JSONArray().put("true"));
    assertThrows(IllegalArgumentException.class, () -> peers.command(noFilter));
    start("radio", "C0:FF:EE:00:00:02");
    assertThrows(IllegalArgumentException.class, () -> start("radio", "C0:FF:EE:00:00:03"));
    assertThrows(
        IllegalArgumentException.class,
        () -> peers.command(new JSONObject().put("op", "stop").put("name", "missing")));
  }

  @Test
  public void aWorkerAPeerLeftRunningIsEndedWhenThePeerExits() throws Exception {
    java.io.File pid = java.io.File.createTempFile("worker", ".pid");
    pid.deleteOnExit();
    // A wrapper that starts a worker in the background and exits: the worker is no longer its
    // descendant once it has gone.
    peers.command(
        new JSONObject()
            .put("name", "wrapper")
            .put("command", "sleep 600 & echo $! > " + pid + "; sleep 1")
            .put("events", new JSONArray().put("ready")));
    JSONObject exit = event("peer", 10);
    while (exit != null && !"exit".equals(exit.optString("op"))) exit = event("peer", 10);
    assertNotNull(exit);
    long worker = Long.parseLong(new String(java.nio.file.Files.readAllBytes(pid.toPath())).trim());
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (ProcessHandle.of(worker).map(ProcessHandle::isAlive).orElse(false)
        && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertFalse(
        "the worker outlived its peer",
        ProcessHandle.of(worker).map(ProcessHandle::isAlive).orElse(false));
  }

  @Test
  public void aPeerThatExitsIsReportedAndForgotten() throws Exception {
    peers.command(
        new JSONObject()
            .put("name", "short")
            .put("command", "exit 3")
            .put("events", new JSONArray().put("ready")));
    JSONObject exit = event("peer", 10);
    while (exit != null && !"exit".equals(exit.optString("op"))) exit = event("peer", 10);
    assertNotNull(exit);
    assertEquals(3, exit.getInt("status"));
    assertEquals(0, peers.status().getJSONArray("peers").length());
    assertFalse(exit.has("address"));
  }
}
