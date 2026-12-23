package ee.schimke.composeai.simulator;

import android.media.AudioRecord;
import android.os.Looper;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;

/**
 * What an {@code app_process} program's calls to its own process do in the simulator's
 * ({@link DeviceProcessRewriter} sends them here): each takes the original's arguments, then the
 * class that called.
 */
public final class DeviceProcessCalls {

  private DeviceProcessCalls() {}

  private static DeviceProcesses.Run run(Class<?> caller) {
    return ((DeviceProcesses.ProcessClassLoader) caller.getClassLoader()).run();
  }

  public static PrintStream out(Class<?> caller) {
    return run(caller).out;
  }

  public static PrintStream err(Class<?> caller) {
    return run(caller).err;
  }

  public static InputStream in(Class<?> caller) {
    return run(caller).in;
  }

  public static String getProperty(String key, Class<?> caller) {
    return getProperty(key, null, caller);
  }

  public static String getProperty(String key, String fallback, Class<?> caller) {
    String own = run(caller).properties.get(key);
    return own != null ? own : AppSystemProperties.getProperty(key, fallback);
  }

  public static String setProperty(String key, String value, Class<?> caller) {
    String before = getProperty(key, caller);
    // Read by the JDK as well as by the program (java.io.tmpdir), so a host path.
    run(caller).properties.put(key, path(value, caller));
    return before;
  }

  public static String getenv(String name, Class<?> caller) {
    return run(caller).environment.get(name);
  }

  /** The one with the process's classes and Android's; the host's has neither. */
  public static ClassLoader getSystemClassLoader(Class<?> caller) {
    return caller.getClassLoader();
  }

  public static void exit(int code, Class<?> caller) {
    run(caller).exit(code);
  }

  public static void exit(Runtime runtime, int code, Class<?> caller) {
    run(caller).exit(code);
  }

  public static void addShutdownHook(Runtime runtime, Thread hook, Class<?> caller) {
    run(caller).hooks.add(hook);
  }

  public static Process exec(Runtime runtime, String command, Class<?> caller) throws IOException {
    return exec(runtime, command, null, null, caller);
  }

  public static Process exec(
      Runtime runtime, String command, String[] environment, Class<?> caller) throws IOException {
    return exec(runtime, command, environment, null, caller);
  }

  public static Process exec(
      Runtime runtime, String command, String[] environment, File directory, Class<?> caller)
      throws IOException {
    StringTokenizer words = new StringTokenizer(command);
    String[] argv = new String[words.countTokens()];
    for (int i = 0; i < argv.length; i++) argv[i] = words.nextToken();
    return exec(runtime, argv, environment, directory, caller);
  }

  public static Process exec(Runtime runtime, String[] command, Class<?> caller)
      throws IOException {
    return exec(runtime, command, null, null, caller);
  }

  public static Process exec(
      Runtime runtime, String[] command, String[] environment, Class<?> caller)
      throws IOException {
    return exec(runtime, command, environment, null, caller);
  }

  /** {@code directory} changes nothing: the device's shell has no working directory. */
  public static Process exec(
      Runtime runtime, String[] command, String[] environment, File directory, Class<?> caller)
      throws IOException {
    DeviceProcesses.Run run = run(caller);
    Map<String, String> variables = new LinkedHashMap<>(run.environment);
    if (environment != null) {
      variables.clear();
      for (String variable : environment) {
        int equals = variable.indexOf('=');
        if (equals > 0) variables.put(variable.substring(0, equals), variable.substring(equals + 1));
      }
    }
    return run.exec(List.of(command), variables, false);
  }

  public static Process start(ProcessBuilder builder, Class<?> caller) throws IOException {
    DeviceProcesses.Run run = run(caller);
    // Its environment is a copy of the simulator's own; only what the program put there is the
    // device's.
    Map<String, String> variables = new LinkedHashMap<>(run.environment);
    builder
        .environment()
        .forEach(
            (name, value) -> {
              if (!value.equals(System.getenv(name))) variables.put(name, value);
            });
    return run.exec(List.copyOf(builder.command()), variables, builder.redirectErrorStream());
  }

  public static void sleep(long millis, Class<?> caller) throws InterruptedException {
    DeviceProcesses.Run run = run(caller);
    run.checkRunning();
    Thread.sleep(millis);
    run.checkRunning();
  }

  public static void setDefaultUncaughtExceptionHandler(
      Thread.UncaughtExceptionHandler handler, Class<?> caller) {
    run(caller).uncaught = handler;
  }

  public static void printStackTrace(Throwable error, Class<?> caller) {
    error.printStackTrace(run(caller).err);
  }

  /** A server socket the process has from the start: its port is free once the process ends. */
  public static final class ProcessServerSocket extends ServerSocket {
    public ProcessServerSocket() throws IOException {
      DeviceProcesses.own(this);
    }

    public ProcessServerSocket(int port) throws IOException {
      super(port);
      DeviceProcesses.own(this);
    }

    public ProcessServerSocket(int port, int backlog) throws IOException {
      super(port, backlog);
      DeviceProcesses.own(this);
    }

    public ProcessServerSocket(int port, int backlog, InetAddress address) throws IOException {
      super(port, backlog, address);
      DeviceProcesses.own(this);
    }
  }

  public static Socket accept(ServerSocket server, Class<?> caller) throws IOException {
    DeviceProcesses.Run run = run(caller);
    run.checkRunning();
    run.opened(server);
    Socket socket = server.accept();
    run.opened(socket);
    return socket;
  }

  /** The device's sound is not there to record, and silence would pass for it. */
  public static void startRecording(AudioRecord record, Class<?> caller) {
    throw new UnsupportedOperationException("the simulator has no audio capture");
  }

  public static void prepareMainLooper(Class<?> caller) {
    run(caller).prepareMainLooper();
  }

  /** The process's own, which is none until it prepares it: {@code app_process} does not. */
  public static Looper getMainLooper(Class<?> caller) {
    return run(caller).mainLooper;
  }

  /**
   * {@code new ActivityThread()} by reflection, which a server with no app of its own makes for a
   * system context, gives the simulator's.
   */
  public static Object newInstance(Constructor<?> constructor, Object[] arguments, Class<?> caller)
      throws InstantiationException, IllegalAccessException, InvocationTargetException {
    if (isActivityThread(constructor.getDeclaringClass())) return DeviceProcesses.activityThread();
    return constructor.newInstance(arguments);
  }

  /** {@code ActivityThread.systemMain()} by reflection, for the same reason: the simulator's. */
  public static Object invoke(Method method, Object target, Object[] arguments, Class<?> caller)
      throws IllegalAccessException, InvocationTargetException {
    if (isActivityThread(method.getDeclaringClass()) && method.getName().equals("systemMain")) {
      return DeviceProcesses.activityThread();
    }
    return method.invoke(target, arguments);
  }

  /**
   * {@code Field.set}, except into {@code ActivityThread}, where a server puts what it made up for
   * its own process: the simulator's holds the app's. {@code Looper.sMainLooper} is the process's
   * own main looper.
   */
  public static void setField(Field field, Object target, Object value, Class<?> caller)
      throws IllegalAccessException {
    if (isActivityThread(field.getDeclaringClass())) return;
    if (field.getDeclaringClass() == Looper.class && field.getName().equals("sMainLooper")) {
      run(caller).mainLooper = (Looper) value;
      return;
    }
    field.set(target, value);
  }

  private static boolean isActivityThread(Class<?> type) {
    return type.getName().equals("android.app.ActivityThread");
  }

  /** The host's file for a path the device has, any other as it is. */
  public static String path(String path, Class<?> caller) {
    return run(caller).path(path);
  }
}
