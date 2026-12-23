package ee.schimke.composeai.simulator;

import android.hardware.display.DisplayManager;
import android.os.HandlerThread;
import android.os.Looper;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowUiAutomation;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowClipboardManager;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The {@code deviceProcess} command: {@code app_process}, which runs the {@code main} of a class in
 * a file pushed to the device. Device tools start a server this way, as the shell user and with no
 * APK installed, to read the screen and inject input.
 *
 * <p>On a device it is a process of its own. Here it shares the simulator's: its classes, converted
 * already, are read by a class loader of its own ({@link HelperInstrumentations.HelperClassLoader})
 * and run on threads of its own, and what they do to their process ({@code System.exit}, standard
 * output, the main looper) is done to the run alone ({@link DeviceProcessRewriter}). What it
 * writes, and its exit, are sent as {@code deviceProcess} events, and a child process it starts is
 * run by the adb device's shell.
 */
public final class DeviceProcesses {

  private DeviceProcesses() {}

  private static final Map<String, Run> RUNS = new ConcurrentHashMap<>();

  /** How long a thread of a killed process has to end before it is interrupted again. */
  private static final long KILL_RETRY_MS = 200;

  /** The {@code deviceProcess} command, on the main thread. */
  static JSONObject command(JSONObject c, Protocol protocol) throws JSONException {
    String op = c.optString("op", "list");
    switch (op) {
      case "start":
        return start(c, protocol);
      case "stop":
        {
          Run run = RUNS.get(c.getString("run"));
          boolean stopped = run != null && run.end(c.optInt("code", KILLED), true);
          return new Protocol.Json().put("stopped", stopped).object();
        }
      case "input":
        {
          Run run = RUNS.get(c.getString("run"));
          if (run != null) {
            if (c.has("data")) run.in.add(Base64.getDecoder().decode(c.getString("data")));
            if (c.optBoolean("end")) run.in.end();
          }
          return new Protocol.Json().put("running", run != null).object();
        }
      case "child":
        {
          Run run = RUNS.get(c.getString("run"));
          Child child = run == null ? null : run.children.get(c.getString("child"));
          if (child != null) {
            Base64.Decoder decoder = Base64.getDecoder();
            child.wrote(
                decoder.decode(c.optString("stdout")), decoder.decode(c.optString("stderr")));
            if (c.has("code") && run.children.remove(child.id, child)) {
              child.ended(c.getInt("code"));
            }
          }
          return new Protocol.Json().put("running", child != null).object();
        }
      case "list":
        {
          JSONArray runs = new JSONArray();
          for (Run run : RUNS.values()) {
            runs.put(new Protocol.Json().put("run", run.id).put("class", run.mainClass).object());
          }
          return new Protocol.Json().put("runs", runs).object();
        }
      default:
        throw new IllegalArgumentException(
            "deviceProcess op is start, stop, input, child or list, not " + op);
    }
  }

  /** The exit code of a process ended by SIGKILL, as a shell reports it. */
  private static final int KILLED = 137;

  private static JSONObject start(JSONObject c, Protocol protocol) throws JSONException {
    String id = c.getString("run");
    JSONArray jars = c.getJSONArray("classes");
    List<File> classes = new ArrayList<>();
    for (int i = 0; i < jars.length(); i++) {
      File jar = new File(jars.getString(i));
      if (!jar.isFile()) throw new IllegalArgumentException("no such classes jar: " + jar);
      classes.add(jar);
    }
    JSONArray given = c.optJSONArray("arguments");
    String[] arguments = new String[given == null ? 0 : given.length()];
    for (int i = 0; i < arguments.length; i++) arguments[i] = given.getString(i);
    Run run = new Run(id, c.getString("class"), protocol);
    run.properties.putAll(strings(c.optJSONObject("properties")));
    run.environment.putAll(strings(c.optJSONObject("environment")));
    run.files.putAll(strings(c.optJSONObject("files")));
    ProcessClassLoader loader;
    try {
      loader = new ProcessClassLoader(classes, run);
    } catch (IOException e) {
      throw new IllegalArgumentException("cannot read " + classes + ": " + e, e);
    }
    run.loader = loader;
    if (RUNS.putIfAbsent(id, run) != null) {
      throw new IllegalArgumentException("already running: " + id);
    }
    Thread main = new Thread(run.threads, () -> run.main(arguments), "main");
    // What it starts inherits this, and one that is not a daemon keeps the process running.
    main.setDaemon(false);
    main.setContextClassLoader(loader);
    main.start();
    return new Protocol.Json().put("run", id).object();
  }

  private static Map<String, String> strings(JSONObject json) throws JSONException {
    Map<String, String> strings = new LinkedHashMap<>();
    if (json == null) return strings;
    for (Iterator<String> keys = json.keys(); keys.hasNext(); ) {
      String key = keys.next();
      strings.put(key, json.getString(key));
    }
    return strings;
  }

  static Object activityThread() {
    return RuntimeEnvironment.getActivityThread();
  }

  /** Thrown in a process's own threads once it has ended, where a device's would be gone. */
  static final class ProcessEnded extends ThreadDeath {}

  /** Whether this is a thread of a process's, not the app's. */
  public static boolean inProcess() {
    for (ThreadGroup g = Thread.currentThread().getThreadGroup(); g != null; g = g.getParent()) {
      if (g instanceof RunThreads) return true;
    }
    return false;
  }

  /**
   * Gives [resource] up with the process whose thread this is, if one's is. It is not kept from
   * being collected: what still runs must hold it itself.
   */
  public static <T extends Closeable> T own(T resource) {
    for (ThreadGroup g = Thread.currentThread().getThreadGroup(); g != null; g = g.getParent()) {
      if (g instanceof RunThreads threads) threads.run.opened(resource);
    }
    return resource;
  }

  /** A process's threads: its main one, and every one started from it. */
  private static final class RunThreads extends ThreadGroup {
    private final Run run;

    RunThreads(Run run) {
      super("app_process " + run.id);
      this.run = run;
    }

    @Override
    public void uncaughtException(Thread thread, Throwable error) {
      run.crashed(thread, error);
    }
  }

  /** One {@code app_process}, from its start to its exit. */
  static final class Run {
    final String id;
    final String mainClass;
    final Protocol protocol;
    final ThreadGroup threads;
    final Map<String, String> properties = new ConcurrentHashMap<>();
    final Map<String, String> environment = new ConcurrentHashMap<>();

    /** The host's directory for each of the device's that has one. */
    final Map<String, String> files = new LinkedHashMap<>();

    final Map<String, Child> children = new ConcurrentHashMap<>();
    final List<Thread> hooks = new CopyOnWriteArrayList<>();
    final PrintStream out = new PrintStream(new Output("stdout"), true, StandardCharsets.UTF_8);
    final PrintStream err = new PrintStream(new Output("stderr"), true, StandardCharsets.UTF_8);
    final Input in = new Input();
    volatile Thread.UncaughtExceptionHandler uncaught;
    volatile Looper mainLooper;
    private volatile ProcessClassLoader loader;
    private final Set<Closeable> open =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final AtomicLong childIds = new AtomicLong();
    private final AtomicBoolean ended = new AtomicBoolean();

    Run(String id, String mainClass, Protocol protocol) {
      this.id = id;
      this.mainClass = mainClass;
      this.protocol = protocol;
      this.threads = new RunThreads(this);
    }

    void main(String[] arguments) {
      Method main;
      try {
        main = Class.forName(mainClass, true, loader).getMethod("main", String[].class);
      } catch (ReflectiveOperationException | LinkageError e) {
        // As AndroidRuntime reports a class it cannot start, before it aborts.
        err.println("ERROR: could not find class '" + mainClass + "': " + e);
        end(ABORTED, false);
        return;
      }
      try {
        main.setAccessible(true);
        main.invoke(null, (Object) arguments);
      } catch (InvocationTargetException e) {
        crashed(Thread.currentThread(), e.getCause());
        return;
      } catch (IllegalAccessException e) {
        throw new IllegalStateException(e);
      }
      // As a VM shuts down: once every thread that is not a daemon has ended.
      try {
        for (Thread worker = worker(); worker != null; worker = worker()) worker.join();
      } catch (InterruptedException e) {
        return;
      }
      exit(0);
    }

    /** A thread that keeps the process running once its main one is done, or null. */
    private Thread worker() {
      for (Thread thread : threads()) {
        if (thread != Thread.currentThread() && !thread.isDaemon()) return thread;
      }
      return null;
    }

    /** The exit code of a process that aborted, as a shell reports SIGABRT. */
    private static final int ABORTED = 134;

    private void crashed(Thread thread, Throwable error) {
      if (error instanceof ProcessEnded || ended.get()) return;
      Thread.UncaughtExceptionHandler handler = uncaught;
      if (handler != null) {
        try {
          handler.uncaughtException(thread, error);
        } catch (Throwable e) {
          if (e instanceof ProcessEnded) return;
        }
      }
      android.util.Log.e("AndroidRuntime", "*** FATAL EXCEPTION IN app_process: " + mainClass, error);
      error.printStackTrace(err);
      end(1, false);
    }

    /** {@code System.exit}: does not return to the thread that called it. */
    void exit(int code) {
      if (!ended.get()) {
        for (Thread hook : hooks) {
          try {
            hook.start();
            hook.join(TimeUnit.SECONDS.toMillis(2));
          } catch (InterruptedException | IllegalThreadStateException e) {
            // Ended without it.
          }
        }
        hooks.clear();
      }
      end(code, false);
      checkRunning();
    }

    /** Stops a thread of the process that runs on after its end. */
    void checkRunning() {
      if (ended.get() && threads.parentOf(Thread.currentThread().getThreadGroup())) {
        throw new ProcessEnded();
      }
    }

    void opened(Closeable resource) {
      open.add(resource);
      // Closed here when the process ended meanwhile, or its port would stay taken.
      if (ended.get()) close(resource);
    }

    /** Ends the process once: a device takes back all it held, so here each is given up. */
    boolean end(int code, boolean killed) {
      if (!killed) {
        out.flush();
        err.flush();
      }
      if (!ended.compareAndSet(false, true)) return false;
      RUNS.remove(id);
      in.end();
      for (Closeable resource : open.toArray(new Closeable[0])) close(resource);
      for (Child child : children.values()) child.ended(KILLED);
      SimulatorShadowUiAutomation.forget(loader);
      forgetListeners();
      event("exit", new Protocol.Json().put("code", code));
      Thread reaper = new Thread(threads.getParent(), this::reap, "app_process-reaper " + id);
      reaper.setDaemon(true);
      reaper.start();
      return true;
    }

    private static void close(Closeable resource) {
      try {
        resource.close();
      } catch (IOException e) {
        // Given up all the same.
      }
    }

    /**
     * What the process listens to calls it no more: a rotation would post to a looper that has
     * quit, and fail for the app.
     */
    private void forgetListeners() {
      Object displays =
          ReflectionHelpers.callStaticMethod(
              ReflectionHelpers.loadClass(
                  getClass().getClassLoader(), "android.hardware.display.DisplayManagerGlobal"),
              "getInstance");
      List<?> delegates = ReflectionHelpers.getField(displays, "mDisplayListeners");
      for (Object delegate : delegates.toArray()) {
        DisplayManager.DisplayListener listener = ReflectionHelpers.getField(delegate, "mListener");
        if (!mine(listener)) continue;
        ReflectionHelpers.callInstanceMethod(
            displays,
            "unregisterDisplayListener",
            ClassParameter.from(DisplayManager.DisplayListener.class, listener));
      }
      Collection<?> clipboard =
          ReflectionHelpers.getStaticField(ShadowClipboardManager.class, "listeners");
      clipboard.removeIf(this::mine);
    }

    private boolean mine(Object listener) {
      return listener.getClass().getClassLoader() == loader;
    }

    /** Interrupts what still runs, a few times: a loop may swallow the first. */
    private void reap() {
      for (int i = 0; i < 25; i++) {
        Thread[] left = threads();
        if (left.length == 0) return;
        for (Thread thread : left) {
          if (thread instanceof HandlerThread looper) looper.quit();
        }
        Looper looper = mainLooper;
        if (looper != null) looper.quit();
        threads.interrupt();
        try {
          Thread.sleep(KILL_RETRY_MS);
        } catch (InterruptedException e) {
          return;
        }
      }
    }

    private Thread[] threads() {
      Thread[] threads = new Thread[this.threads.activeCount() + 16];
      int count = this.threads.enumerate(threads);
      return Arrays.copyOf(threads, count);
    }

    synchronized void prepareMainLooper() {
      if (mainLooper != null) {
        throw new IllegalStateException("The main Looper has already been prepared.");
      }
      if (Looper.myLooper() == null) Looper.prepare();
      mainLooper = Looper.myLooper();
    }

    String path(String path) {
      if (path == null || !path.startsWith("/")) return path;
      for (Map.Entry<String, String> area : files.entrySet()) {
        String device = area.getKey();
        if (path.equals(device) || path.startsWith(device + "/")) {
          return area.getValue() + path.substring(device.length());
        }
      }
      return path;
    }

    Process exec(List<String> command, Map<String, String> variables, boolean merged) {
      checkRunning();
      String childId = "child-" + childIds.incrementAndGet();
      Child child = new Child(this, childId, merged);
      children.put(childId, child);
      event(
          "child",
          new Protocol.Json()
              .put("child", childId)
              .put("command", new JSONArray(command))
              .put("environment", new JSONObject(variables)));
      return child;
    }

    void event(String kind, Protocol.Json body) {
      protocol.event("deviceProcess", body.put("run", id).put("kind", kind).object());
    }

    /** Standard output or error: each flush is an event. */
    private final class Output extends BufferedOutputStream {
      Output(String kind) {
        super(
            new OutputStream() {
              @Override
              public void write(int b) {
                write(new byte[] {(byte) b}, 0, 1);
              }

              @Override
              public void write(byte[] bytes, int offset, int length) {
                if (length == 0 || ended.get()) return;
                byte[] data = Arrays.copyOfRange(bytes, offset, offset + length);
                event(kind, new Protocol.Json().put("data", Base64.getEncoder().encodeToString(data)));
              }
            });
      }
    }
  }

  /** A process's standard input, as the shell sends it. */
  static final class Input extends InputStream {
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private int at;
    private boolean ended;

    synchronized void add(byte[] data) {
      if (data.length > 0 && !ended) pending.add(data);
      notifyAll();
    }

    synchronized void end() {
      ended = true;
      notifyAll();
    }

    @Override
    public synchronized int available() {
      return pending.isEmpty() ? 0 : pending.peek().length - at;
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public synchronized int read(byte[] bytes, int offset, int length) throws IOException {
      if (length == 0) return 0;
      while (pending.isEmpty()) {
        if (ended) return -1;
        try {
          wait();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new java.io.InterruptedIOException();
        }
      }
      byte[] first = pending.peek();
      int count = Math.min(length, first.length - at);
      System.arraycopy(first, at, bytes, offset, count);
      at += count;
      if (at == first.length) {
        pending.remove();
        at = 0;
      }
      return count;
    }
  }

  /** A command a process runs, which the adb device's shell answers. */
  private static final class Child extends Process {
    private final Run run;
    private final String id;
    private final boolean merged;
    private final Input out = new Input();
    private final Input err = new Input();
    private final CompletableFuture<Integer> exit = new CompletableFuture<>();

    Child(Run run, String id, boolean merged) {
      this.run = run;
      this.id = id;
      this.merged = merged;
    }

    void wrote(byte[] stdout, byte[] stderr) {
      if (stdout.length > 0) out.add(stdout);
      if (stderr.length > 0) (merged ? out : err).add(stderr);
    }

    void ended(int code) {
      out.end();
      err.end();
      exit.complete(code);
    }

    @Override
    public OutputStream getOutputStream() {
      return new OutputStream() {
        @Override
        public void write(int b) {
          write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
          byte[] data = Arrays.copyOfRange(bytes, offset, offset + length);
          run.event(
              "childInput",
              new Protocol.Json()
                  .put("child", id)
                  .put("data", Base64.getEncoder().encodeToString(data)));
        }

        @Override
        public void close() {
          run.event("childInput", new Protocol.Json().put("child", id).put("end", true));
        }
      };
    }

    @Override
    public InputStream getInputStream() {
      return out;
    }

    @Override
    public InputStream getErrorStream() {
      return err;
    }

    @Override
    public int waitFor() throws InterruptedException {
      try {
        return exit.get();
      } catch (ExecutionException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
      try {
        exit.get(timeout, unit);
        return true;
      } catch (TimeoutException e) {
        return false;
      } catch (ExecutionException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public int exitValue() {
      if (!exit.isDone()) throw new IllegalThreadStateException("process hasn't exited");
      return exit.join();
    }

    @Override
    public void destroy() {
      if (run.children.remove(id) == null) return;
      run.event("childInput", new Protocol.Json().put("child", id).put("kill", true));
      ended(143);
    }
  }

  /** The process's classes, each with its calls to its own process sent to the run. */
  static final class ProcessClassLoader extends HelperInstrumentations.HelperClassLoader {

    static {
      registerAsParallelCapable();
    }

    private final Run run;

    ProcessClassLoader(List<File> classes, Run run) throws IOException {
      super(classes, DeviceProcesses.class.getClassLoader());
      this.run = run;
    }

    Run run() {
      return run;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
      URL resource = findResource(name.replace('.', '/') + ".class");
      if (resource == null) throw new ClassNotFoundException(name);
      try (InputStream in = resource.openStream()) {
        byte[] bytes = DeviceProcessRewriter.rewrite(in.readAllBytes());
        return defineClass(name, bytes, 0, bytes.length);
      } catch (IOException e) {
        throw new ClassNotFoundException(name, e);
      }
    }
  }
}
