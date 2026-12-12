package ee.schimke.composeai.simulator;

import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The device the simulator's app shares with other apps ({@code launch a.apk --install b.apk}):
 * each app runs in a simulator JVM of its own, as each app runs in a process of its own on a
 * device, and what passes between them (a call into another app's service) goes over this bus as
 * the binder would carry it. The CLI's hub relays every frame to every other simulator
 * ({@link DataLayerLink}'s framing, one JSON object per frame); each simulator takes the frames
 * addressed to its package.
 *
 * <p>A frame is a {@code request} ({@code from}, {@code to}, {@code id}, {@code op}, {@code body}),
 * a {@code reply} to one ({@code id}, {@code body}), a {@code broadcast} to every app ({@code
 * from}, {@code event}, {@code body}), a {@code hello} as a simulator joins, or the hub's {@code
 * bye} when one leaves, which fails the requests waiting on it. A request runs on the
 * receiving app's main thread through the handler registered for its {@code op}, which replies
 * when it has an answer, now or later.
 */
public final class DeviceBus {

  /**
   * The CLI's hub, set only for a launch of several apps: its localhost port, or its Unix socket's
   * absolute path (a sandboxed simulator's way to it).
   */
  static final String BUS_PROPERTY = "composeai.simulator.device.bus";

  /** The other apps' APKs, {@link java.io.File#pathSeparator}-separated. */
  static final String PEERS_PROPERTY = "composeai.simulator.device.peers";

  /**
   * A request's handler: [reply] takes the answer, on any thread, once. One that throws answers
   * with the error {@link BusError#of} makes of it.
   */
  interface Op {
    void handle(String from, JSONObject body, Reply reply) throws Exception;
  }

  /** A request's answer: its body, or the {@link BusError} it failed with. */
  interface Reply {
    void send(JSONObject body);

    void fail(BusError error);
  }

  /** A broadcast's handler, on the main thread. */
  interface Listener {
    void heard(String from, JSONObject body) throws Exception;
  }

  private static volatile DataLayerLink link;
  private static volatile String self;
  private static final Map<String, Op> ops = new ConcurrentHashMap<>();
  private static final Map<String, Listener> listeners = new ConcurrentHashMap<>();
  private static final Map<Long, Waiting> waiting = new ConcurrentHashMap<>();
  private static final AtomicLong nextId = new AtomicLong(1);

  private static final class Waiting {
    final String to;
    final CompletableFuture<JSONObject> future = new CompletableFuture<>();

    Waiting(String to) {
      this.to = to;
    }
  }

  public static boolean enabled() {
    return System.getProperty(BUS_PROPERTY) != null;
  }

  /** Joins the bus as [packageName]; a no-op without one. */
  static synchronized void start(String packageName) {
    start(packageName, packageName);
  }

  /** As {@link #start(String)}, at [address], one of [pkg]'s processes. */
  static synchronized void start(String address, String pkg) {
    if (!enabled()) return;
    if (link != null) {
      // Joined early (#joinEarly): this app serves now, so what came for it meanwhile is answered.
      // Under the lock, so the reader thread's next frame waits for these, in order.
      synchronized (early) {
        earlyJoin = false;
        // It serves now: the others hear it, as a hub that routes by `to` shows them nothing else.
        link.send(hello().toString());
        java.util.List<String> heard = new java.util.ArrayList<>(early);
        early.clear();
        for (String text : heard) receive(text);
      }
      return;
    }
    ownPackage = pkg;
    String packageName = address;
    self = packageName;
    // From here, what this app sends (an answer to a frame the bus hands it at once) waits for
    // its hello, rather than being lost.
    joining = true;
    DataLayerLink connected;
    try {
      connected =
          DataLayerLink.connect(
              System.getProperty(BUS_PROPERTY),
              DeviceBus::receive,
              () -> failAll("the device bus closed"));
    } catch (IOException | RuntimeException e) {
      System.err.println("device bus: cannot connect: " + e);
      synchronized (held) {
        joining = false;
        held.clear();
      }
      return;
    }
    // Answered as soon as this app is on the bus: an app that waits for another to be running
    // (one the CLI starts on demand, --apps) asks it this first.
    ops.putIfAbsent(PING, (from, body, reply) -> reply.send(new JSONObject()));
    JSONObject hello = hello();
    markEarly(hello);
    connected.send(hello.toString());
    // Then what this app sent before it joined, from it, and only then anything else.
    synchronized (held) {
      for (JSONObject frame : held) {
        try {
          // One made before this app knew its address (from its Application.onCreate).
          if (frame.isNull("from")) frame.put("from", packageName).put("package", ownPackage);
          markEarly(frame);
        } catch (JSONException e) {
          throw new IllegalStateException(e);
        }
        connected.send(frame.toString());
      }
      held.clear();
      link = connected;
      joining = false;
    }
  }

  /** This app's {@code hello}: its address, process id and package, and what it speaks. */
  private static JSONObject hello() {
    return new Protocol.Json()
        .put("type", "hello")
        .put("from", self)
        .put("pid", PID)
        .put("package", ownPackage)
        .put("speaks", new org.json.JSONArray().put(BINDER_WIRE).put(PARCEL_JSER))
        .object();
  }

  /** A parcel as typed items ({@link ParcelItems}): every node on the bus speaks it. */
  static final String BINDER_WIRE = "binder-wire/1";

  /**
   * A parcel as Robolectric's {@code Parcel.marshall()} gives it (Java serialization), which only
   * another Robolectric JVM reads: for a parcel holding what has no {@link #BINDER_WIRE} form.
   */
  static final String PARCEL_JSER = "parcel-jser";

  /** What each address heard from speaks, as its hello said. */
  private static final Map<String, java.util.Set<String>> speaks = new ConcurrentHashMap<>();

  /** Whether [address] said in its hello that it speaks [encoding]. */
  static boolean speaks(String address, String encoding) {
    java.util.Set<String> said = speaks.get(address);
    return said != null && said.contains(encoding);
  }

  /**
   * Hears a hello from another node: what it speaks, and, when it was to every node (one that just
   * joined), this node's hello back to it, so each knows the other.
   */
  private static void heardHello(JSONObject frame, String from) {
    org.json.JSONArray said = frame.optJSONArray("speaks");
    java.util.Set<String> encodings = ConcurrentHashMap.newKeySet();
    for (int i = 0; said != null && i < said.length(); i++) encodings.add(said.optString(i));
    boolean first = speaks.put(from, encodings) == null;
    if (first && !frame.has("to") && self != null) {
      try {
        send(hello().put("to", from));
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /**
   * Marks [frame] as sent before this app serves: the others do not take it for running from it,
   * so they ping it first, and the ping waits until it serves.
   */
  private static void markEarly(JSONObject frame) {
    if (!earlyJoin) return;
    try {
      frame.put("early", true);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Set while this app is on the bus before it serves ({@link #joinEarly}). */
  private static boolean earlyJoin;

  /** The requests and broadcasts that came for this app while it was joined early. */
  private static final java.util.List<String> early = new java.util.ArrayList<>();

  /**
   * Joins the bus now, before this app serves (its {@code Application.onCreate}, a provider's
   * {@code onCreate}), for a call that must be answered at once: a query of a provider another of
   * its processes runs. What comes for this app meanwhile, a ping among it, is held until {@link
   * #start} as {@code Session} calls it, so no other app takes it for running before it serves.
   */
  static void joinEarly(String address, String pkg) {
    if (!enabled() || link != null) return;
    synchronized (DeviceBus.class) {
      if (link != null) return;
      synchronized (early) {
        earlyJoin = true;
      }
      start(address, pkg);
      if (link == null) {
        synchronized (early) {
          earlyJoin = false;
        }
      }
    }
  }

  /** This app's package, which its frames carry: its address may be one of its processes. */
  private static volatile String ownPackage;

  /** The package of each address heard from, as its frames said. */
  private static final Map<String, String> packages = new ConcurrentHashMap<>();

  /**
   * The package of [address], an app or one of its processes, as its frames said; null when it has
   * not been heard from.
   */
  static String packageOf(String address) {
    return address == null ? null : packages.get(address);
  }

  /**
   * This JVM's life, in every token it hands out (a binder, a PendingIntent): a process that died
   * and started again at the same address counts its ids from 1 again, and a token from its earlier
   * life must not name one of the new life's objects.
   */
  static final String LIFE = Long.toHexString(new java.security.SecureRandom().nextLong());

  /** This JVM's pid, which each request carries: its {@code Binder.getCallingPid()} elsewhere. */
  private static final int PID = AppProcesses.ownPid();

  /** The pids of the apps and processes heard from, by address. */
  private static final Map<String, Integer> pids = new ConcurrentHashMap<>();

  /** The app or process whose pid is [pid], as its frames said; null when none is known. */
  static String addressOf(int pid) {
    for (Map.Entry<String, Integer> e : pids.entrySet()) {
      if (e.getValue() == pid) return e.getKey();
    }
    return null;
  }

  /** The pid of [address], as its frames said; 0 when it has not been heard from. */
  static int pidOf(String address) {
    Integer pid = pids.get(address);
    return pid == null ? 0 : pid;
  }

  /** The apps heard from on the bus, and not gone since: those running now. */
  private static final java.util.Set<String> running = ConcurrentHashMap.newKeySet();

  /**
   * The running apps and processes of the device's other apps: each running process of theirs,
   * {@code <package>:remote} among them, has receivers of its own.
   */
  static java.util.List<String> runningPeers() {
    java.util.List<String> out = new java.util.ArrayList<>();
    for (String pkg : DevicePeers.packages()) if (isRunning(pkg)) out.add(pkg);
    for (String address : running) {
      String pkg = packages.get(address);
      if (!out.contains(address) && pkg != null && !pkg.equals(address)
          && DevicePeers.isPeer(pkg)) {
        out.add(address);
      }
    }
    return out;
  }

  /** Whether [packageName] is known to be running: heard from on the bus, and not gone since. */
  static boolean isRunning(String packageName) {
    return running.contains(packageName);
  }

  /** How long a call into an app that is not running waits for it to start. */
  static final long START_TIMEOUT_S = 180;

  /**
   * Waits, up to {@link #START_TIMEOUT_S}, for [packageName] to be running, starting it if it is
   * installed but not running ({@code --apps}); at once when it is. Then a call into it waits only
   * as long as a running app has to answer.
   */
  static void awaitRunning(String packageName) {
    if (isRunning(packageName) || link == null) return;
    try {
      whenRunning(packageName).get(START_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS);
      running.add(packageName);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
      // The call that follows fails as it would have, saying why.
    }
  }

  /** The request every app answers once it has joined: {@link #whenRunning}. */
  static final String PING = "ping";

  /**
   * Completes once [packageName] is on the bus, at once for one already running; the CLI's hub
   * holds the request while it starts an app installed but not running ({@code --apps}).
   */
  static CompletableFuture<JSONObject> whenRunning(String packageName) {
    return request(packageName, PING, new JSONObject());
  }

  private static final java.util.List<java.util.function.Consumer<String>> goneListeners =
      new java.util.concurrent.CopyOnWriteArrayList<>();

  /**
   * Hears, on the bus's reader thread, each app or process that leaves the device (its JVM ended),
   * as a device's binder driver reports a process's death.
   */
  static void onGone(java.util.function.Consumer<String> listener) {
    goneListeners.add(listener);
  }

  /** Handles requests of [op] from now on. */
  static void on(String op, Op handler) {
    ops.put(op, handler);
  }

  /**
   * The ops whose requests run on a binder thread rather than the main one, each with what orders
   * them: requests with the same key run one at a time, in the order they arrived.
   */
  private static final Map<String, java.util.function.BiFunction<String, JSONObject, Object>>
      onBinderThread = new ConcurrentHashMap<>();

  /** Per key, the last request queued in that order ({@link #onBinderThread}). */
  private static final Map<Object, java.util.concurrent.CompletableFuture<Void>> serial =
      new ConcurrentHashMap<>();

  /**
   * Handles requests of [op] from now on, each on a binder thread, as a device runs an incoming
   * binder call: not the main thread, which may itself be waiting on a call of this app's. Requests
   * [order] gives the same non-null key run one after another in the order they arrived (a
   * binder's oneway calls); the others run as they come.
   */
  static void onBinderThread(
      String op, Op handler, java.util.function.BiFunction<String, JSONObject, Object> order) {
    onBinderThread.put(op, order);
    ops.put(op, handler);
  }

  private static final java.util.concurrent.ExecutorService binderThreads =
      java.util.concurrent.Executors.newCachedThreadPool(
          new java.util.concurrent.ThreadFactory() {
            private final AtomicLong count = new AtomicLong(1);

            @Override
            public Thread newThread(Runnable r) {
              Thread thread = new Thread(r, "binder:" + count.getAndIncrement());
              thread.setDaemon(true);
              return thread;
            }
          });

  /** This app's package, as the bus knows it; null off the bus. */
  static String self() {
    return self;
  }

  /**
   * The address this app has, or will have once it joins: a token made before that (an intent
   * its Application.onCreate sends another process) names it, not null.
   */
  static String address() {
    String joined = self;
    return joined != null ? joined : String.valueOf(AppProcesses.busAddress());
  }

  /** Hears the other apps' broadcasts of [event] from now on. */
  static void onBroadcast(String event, Listener listener) {
    listeners.put(event, listener);
  }

  /** Tells every other app on the device [event]; a no-op without a bus. */
  static void broadcast(String event, JSONObject body) {
    send(
        new Protocol.Json()
            .put("type", "broadcast")
            .put("from", self)
            .put("event", event)
            .put("body", body)
            .object());
  }

  /**
   * Sends [op] to the app [to]; the future completes with the reply's body, or fails with a
   * {@link BusError}: the reply's {@code error}, or {@link BusError#DEAD_OBJECT} when that app is
   * not on the bus or leaves before answering.
   */
  public static CompletableFuture<JSONObject> request(String to, String op, JSONObject body) {
    return request(to, op, body, false);
  }

  /**
   * As {@link #request(String, String, JSONObject)}; one made before this app joined the bus (from
   * its {@code Application.onCreate}) is held until it has when [early], and fails otherwise.
   */
  static CompletableFuture<JSONObject> request(
      String to, String op, JSONObject body, boolean early) {
    Waiting pending = new Waiting(to);
    if (!enabled() || (link == null && !early)) {
      pending.future.completeExceptionally(BusError.gone("no device bus"));
      return pending.future;
    }
    long id = nextId.getAndIncrement();
    waiting.put(id, pending);
    JSONObject frame =
        new Protocol.Json()
            .put("type", "request")
            .put("from", self)
            .put("pid", PID)
            .put("package", ownPackage)
            .put("to", to)
            .put("id", id)
            .put("op", op)
            .put("body", body)
            .object();
    markEarly(frame);
    if (link == null) {
      synchronized (held) {
        if (link == null) {
          held.add(frame);
          return pending.future;
        }
      }
    }
    send(frame);
    return pending.future;
  }

  /**
   * Requests made before this app joined the bus (a service its {@code Application.onCreate}
   * starts in another of its processes): sent once it has, after its hello.
   */
  private static final java.util.List<JSONObject> held = new java.util.ArrayList<>();

  /** Whether this app is on the bus yet: it joins after its {@code Application.onCreate}. */
  static boolean joined() {
    return link != null;
  }

  /** Set while this app joins the bus: what it sends then is held until its hello is sent. */
  private static boolean joining;

  private static void send(JSONObject frame) {
    markEarly(frame);
    DataLayerLink current = link;
    if (current == null) {
      synchronized (held) {
        current = link;
        if (current == null) {
          if (joining) held.add(frame);
          return;
        }
      }
    }
    current.send(frame.toString());
  }

  private static void receive(String text) {
    JSONObject frame;
    try {
      frame = new JSONObject(text);
    } catch (JSONException e) {
      return;
    }
    String type = frame.optString("type");
    if (type.equals("bye")) {
      String gone = frame.optString("from");
      speaks.remove(gone);
      running.remove(gone);
      pids.remove(gone);
      AppProcesses.refresh();
      // What waited on it fails first: a listener may ask it again at once (a BIND_AUTO_CREATE
      // binding bound again, which starts it again), and that request must stand.
      for (Map.Entry<Long, Waiting> e : waiting.entrySet()) {
        if (e.getValue().to.equals(gone) && waiting.remove(e.getKey()) != null) {
          e.getValue().future.completeExceptionally(BusError.gone(gone + " is gone"));
        }
      }
      for (java.util.function.Consumer<String> listener : goneListeners) {
        try {
          listener.accept(gone);
        } catch (RuntimeException e) {
          System.err.println("device bus: " + gone + " gone: " + e);
        }
      }
      return;
    }
    // Whoever sent it is on the bus: each app's label broadcast as it joins, and its answers since.
    String sender = frame.optString("from", null);
    if (sender != null && !sender.isEmpty()) {
      if (frame.has("pid")) pids.put(sender, frame.optInt("pid"));
      String pkg = frame.optString("package", null);
      if (pkg != null && !pkg.isEmpty()) packages.put(sender, pkg);
      // One that joined early, before it serves, is not running yet: a call into it pings first.
      if (!frame.optBoolean("early") && running.add(sender)) AppProcesses.refresh();
      if (type.equals("hello") && !sender.equals(self)) heardHello(frame, sender);
    }
    if (type.equals("broadcast") || type.equals("request")) {
      synchronized (early) {
        // Joined early, before this app serves: held until it does (#start).
        if (earlyJoin) {
          early.add(text);
          return;
        }
      }
    }
    if (type.equals("broadcast")) {
      Listener listener = listeners.get(frame.optString("event"));
      if (listener == null) return;
      String from = frame.optString("from");
      JSONObject body = frame.optJSONObject("body");
      new Handler(Looper.getMainLooper())
          .post(
              () -> {
                try {
                  listener.heard(from, body == null ? new JSONObject() : body);
                } catch (Exception e) {
                  System.err.println("device bus: " + frame.optString("event") + ": " + e);
                }
              });
      return;
    }
    if (!self.equals(frame.optString("to"))) return;
    long id = frame.optLong("id");
    if (type.equals("reply")) {
      Waiting pending = waiting.remove(id);
      if (pending == null) return;
      JSONObject error = frame.optJSONObject("error");
      if (error != null) {
        pending.future.completeExceptionally(BusError.fromJson(error));
      } else {
        JSONObject answer = frame.optJSONObject("body");
        pending.future.complete(answer == null ? new JSONObject() : answer);
      }
      return;
    }
    if (!type.equals("request")) return;
    String from = frame.optString("from");
    // An app that calls into this one is visible to it from now on, as on a device.
    if (!PING.equals(frame.optString("op"))) PackageVisibility.interacted(from);
    String op = frame.optString("op");
    JSONObject body = frame.optJSONObject("body");
    Reply reply =
        new Reply() {
          @Override
          public void send(JSONObject answer) {
            DeviceBus.send(replyTo(from, id).put("body", answer).object());
          }

          @Override
          public void fail(BusError error) {
            DeviceBus.send(replyTo(from, id).put("error", error.toJson()).object());
          }
        };
    Op handler = ops.get(op);
    if (handler == null) {
      reply.fail(BusError.noOp(self + " does not handle " + op));
      return;
    }
    Runnable run =
        () -> {
          try {
            handler.handle(from, body == null ? new JSONObject() : body, reply);
          } catch (Exception e) {
            reply.fail(BusError.of(e));
          }
        };
    java.util.function.BiFunction<String, JSONObject, Object> order = onBinderThread.get(op);
    if (order != null) {
      // Frames arrive on one reader thread, so queueing here keeps their order.
      Object key = order.apply(from, body == null ? new JSONObject() : body);
      if (key == null) {
        binderThreads.execute(run);
      } else {
        serial.compute(
            key,
            (k, last) ->
                (last == null ? java.util.concurrent.CompletableFuture.<Void>completedFuture(null) : last)
                    .thenRunAsync(run, binderThreads));
      }
    } else {
      // As a binder call lands on the receiving app's thread; the main one is where its
      // components live.
      new Handler(Looper.getMainLooper()).post(run);
    }
  }

  private static Protocol.Json replyTo(String to, long id) {
    return new Protocol.Json().put("type", "reply").put("from", self).put("to", to).put("id", id);
  }

  private static void failAll(String why) {
    for (Long id : waiting.keySet()) {
      Waiting pending = waiting.remove(id);
      if (pending != null) pending.future.completeExceptionally(BusError.gone(why));
    }
    link = null;
  }

  private DeviceBus() {}
}
