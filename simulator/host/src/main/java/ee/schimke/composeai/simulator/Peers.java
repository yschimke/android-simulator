package ee.schimke.composeai.simulator;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The {@code peer} command: device behaviour as a process. A radio's protocol, a headset's RFCOMM
 * commands, a sensor's readings: a program the simulator starts, which receives its device's
 * events on stdin and sends control-channel commands on stdout, in the control channel's own JSON
 * lines, and reads each command's reply on stdin as a client does.
 *
 * <pre>
 * peer:
 *   - name: radio
 *     command: [python3, peers/meshcore_radio.py, devices/sim1.json]
 *     addresses: ["C0:FF:EE:12:34:56"]
 * </pre>
 *
 * <p>A peer gets the events whose {@code address} is one of its {@code addresses} (a {@code gatt}
 * write, an {@code rfcomm} socket's bytes), and the events named in its {@code events} whatever
 * their address ({@code ready}, say). Its commands run on the main thread like the control
 * channel's; replies go to it alone, as an event a peer caused (a notification it sent) goes to
 * whoever it concerns. It needs no {@code --control}: a manual run with a window has peers too.
 *
 * <p>A line a peer writes that isn't a JSON object is its log, passed to stderr with its name, as
 * is its stderr. A peer exiting is a {@code peer} event ({@code op: exit}, {@code name}, {@code
 * status}); the simulator ends its peers when it exits.
 */
final class Peers {

  /** Runs one command line a peer sent, on the main thread, answering through [replies]. */
  interface Dispatch {
    void submit(String line, Session.Replies replies);
  }

  private final Protocol protocol;
  private final Dispatch dispatch;
  private final Map<String, Peer> peers = new LinkedHashMap<>();

  Peers(Protocol protocol, Dispatch dispatch) {
    this.protocol = protocol;
    this.dispatch = dispatch;
    protocol.addListener(this::offer);
    Runtime.getRuntime().addShutdownHook(new Thread(this::stopAll, "simulator-peers-stop"));
  }

  private final class Peer implements Session.Replies {
    final String name;
    final Process process;
    final Set<String> addresses;
    final Set<String> events;
    final LinkedBlockingQueue<String> outbox = new LinkedBlockingQueue<>();
    /**
     * Every process it has started, seen while it runs: a worker it spawned is still its own
     * after it exits (when the worker is no longer its descendant), and is ended with it.
     */
    final Set<ProcessHandle> owned = java.util.concurrent.ConcurrentHashMap.newKeySet();
    volatile boolean stopped;

    Peer(String name, Process process, Set<String> addresses, Set<String> events) {
      this.name = name;
      this.process = process;
      this.addresses = addresses;
      this.events = events;
    }

    boolean wants(JSONObject line) {
      String event = line.optString("event", null);
      if (event == null) return false;
      // Its own exit and other peers' lifecycle are for the client, not the peer.
      if (event.equals("peer")) return false;
      if (events.contains(event) || events.contains("*")) return true;
      String address = Protocol.string(line, "address");
      return address != null && addresses.contains(address.toUpperCase(Locale.ROOT));
    }

    void send(String line) {
      if (!stopped) outbox.add(line);
    }

    @Override
    public void ok(Object id, JSONObject result) {
      send(new Protocol.Json().put("id", id).put("ok", true).put("result", result).object().toString());
    }

    @Override
    public void error(Object id, String message) {
      send(new Protocol.Json().put("id", id).put("ok", false).put("error", message).object().toString());
    }

    void start() {
      daemon("peer-" + name + "-in", this::write);
      daemon("peer-" + name + "-out", this::read);
      daemon("peer-" + name + "-err", this::log);
      daemon("peer-" + name + "-exit", this::awaitExit);
    }

    private void write() {
      try (Writer out =
          new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8)) {
        while (!stopped) {
          String line = outbox.poll(200, TimeUnit.MILLISECONDS);
          if (line == null) continue;
          out.write(line);
          out.write('\n');
          out.flush();
        }
      } catch (IOException | InterruptedException e) {
        // It exited, or is being stopped.
      }
    }

    private void read() {
      try (BufferedReader in =
          new BufferedReader(
              new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = in.readLine()) != null) {
          String trimmed = line.trim();
          if (trimmed.isEmpty()) continue;
          if (!trimmed.startsWith("{")) {
            System.err.println("[peer " + name + "] " + line);
            continue;
          }
          dispatch.submit(trimmed, this);
        }
      } catch (IOException e) {
        // It exited.
      }
    }

    private void log() {
      try (BufferedReader err =
          new BufferedReader(
              new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = err.readLine()) != null) System.err.println("[peer " + name + "] " + line);
      } catch (IOException e) {
        // It exited.
      }
    }

    private void awaitExit() {
      try {
        while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
          process.descendants().forEach(owned::add);
        }
        int status = process.exitValue();
        stopped = true;
        // What it started and left running goes with it.
        terminate(new ArrayList<>(owned));
        synchronized (peers) {
          if (peers.get(name) == this) peers.remove(name);
        }
        protocol.event(
            "peer",
            new Protocol.Json().put("op", "exit").put("name", name).put("status", status).object());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    void stop() {
      stopped = true;
      List<ProcessHandle> tree = new ArrayList<>();
      tree.add(process.toHandle());
      process.descendants().forEach(tree::add);
      for (ProcessHandle h : owned) if (!tree.contains(h)) tree.add(h);
      terminate(tree);
    }

    JSONObject describe() {
      return new Protocol.Json()
          .put("name", name)
          .put("pid", process.pid())
          .put("alive", process.isAlive())
          .put("addresses", new JSONArray(addresses))
          .put("events", new JSONArray(events))
          .object();
    }
  }

  /** Asks each of [tree] to stop, waits up to 5 seconds for all of them, then kills the rest. */
  private static void terminate(List<ProcessHandle> tree) {
    tree.forEach(ProcessHandle::destroy);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    for (ProcessHandle h : tree) {
      long left = deadline - System.nanoTime();
      if (left <= 0) break;
      try {
        h.onExit().get(left, TimeUnit.NANOSECONDS);
      } catch (Exception e) {
        // Killed below.
      }
    }
    for (ProcessHandle h : tree) if (h.isAlive()) h.destroyForcibly();
  }

  private static void daemon(String name, Runnable body) {
    Thread t = new Thread(body, name);
    t.setDaemon(true);
    t.start();
  }

  /** Every event the simulator reports: each peer that wants it gets it. */
  private void offer(JSONObject line) {
    List<Peer> all;
    synchronized (peers) {
      if (peers.isEmpty()) return;
      all = new ArrayList<>(peers.values());
    }
    String text = null;
    for (Peer p : all) {
      if (!p.wants(line)) continue;
      if (text == null) text = line.toString();
      p.send(text);
    }
  }

  /** {@code peer}: {@code op} {@code start} (the default) / {@code stop} / {@code status}. */
  JSONObject command(JSONObject c) throws JSONException, IOException {
    String op = c.optString("op", "start");
    switch (op) {
      case "start":
        return start(c);
      case "stop":
        {
          String name = c.getString("name");
          Peer p;
          synchronized (peers) {
            p = peers.remove(name);
          }
          if (p == null) throw new IllegalArgumentException("no peer " + name);
          p.stop();
          return new Protocol.Json().put("stopped", name).object();
        }
      case "status":
        return status();
      default:
        throw new IllegalArgumentException("peer op is start, stop or status, not " + op);
    }
  }

  private JSONObject start(JSONObject c) throws JSONException, IOException {
    String name = c.getString("name");
    List<String> command = commandLine(c.get("command"));
    File dir = c.has("dir") ? new File(c.getString("dir")) : new File(".");
    if (!dir.isDirectory()) throw new IllegalArgumentException("peer " + name + ": no dir " + dir);
    Set<String> addresses = new HashSet<>();
    JSONArray a = c.optJSONArray("addresses");
    if (a != null) for (int i = 0; i < a.length(); i++) addresses.add(a.getString(i).toUpperCase(Locale.ROOT));
    if (c.has("address")) addresses.add(c.getString("address").toUpperCase(Locale.ROOT));
    Set<String> events = new HashSet<>();
    JSONArray e = c.optJSONArray("events");
    if (e != null) for (int i = 0; i < e.length(); i++) events.add(e.getString(i));
    if (addresses.isEmpty() && events.isEmpty()) {
      throw new IllegalArgumentException(
          "peer " + name + ": name its device's addresses, or the events it takes (\"*\" for all)");
    }
    synchronized (peers) {
      if (peers.containsKey(name)) throw new IllegalArgumentException("peer " + name + " is running");
    }
    ProcessBuilder pb = new ProcessBuilder(command).directory(dir);
    JSONObject env = c.optJSONObject("env");
    if (env != null) {
      java.util.Iterator<String> keys = env.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        pb.environment().put(key, env.getString(key));
      }
    }
    Process process;
    try {
      process = pb.start();
    } catch (IOException ex) {
      throw new IllegalArgumentException(
          "peer " + name + ": cannot start " + command.get(0) + ": " + ex.getMessage(), ex);
    }
    Peer p = new Peer(name, process, addresses, events);
    synchronized (peers) {
      peers.put(name, p);
    }
    p.start();
    JSONObject out = p.describe();
    protocol.event("peer", new Protocol.Json().put("op", "start").put("name", name).put("pid", process.pid()).object());
    return out;
  }

  private static List<String> commandLine(Object value) throws JSONException {
    List<String> out = new ArrayList<>();
    if (value instanceof String) {
      out.add("sh");
      out.add("-c");
      out.add((String) value);
    } else if (value instanceof JSONArray) {
      JSONArray a = (JSONArray) value;
      for (int i = 0; i < a.length(); i++) out.add(String.valueOf(a.get(i)));
    }
    if (out.isEmpty()) throw new IllegalArgumentException("peer command must be a string or a list");
    return out;
  }

  JSONObject status() {
    JSONArray all = new JSONArray();
    synchronized (peers) {
      for (Peer p : peers.values()) all.put(p.describe());
    }
    return new Protocol.Json().put("peers", all).object();
  }

  private void stopAll() {
    List<Peer> all;
    synchronized (peers) {
      all = new ArrayList<>(peers.values());
      peers.clear();
    }
    for (Peer p : all) p.stop();
  }
}
