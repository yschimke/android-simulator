package ee.schimke.composeai.simulator;

import android.app.ActivityManager;
import android.app.Application;
import android.content.pm.ComponentInfo;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowProcess;

/**
 * An app's processes ({@code android:process}), each a simulator JVM of its own on the device bus,
 * as each is a process of its own on a device. The CLI starts one for the app's default process and
 * one, when something first calls into it, for each other process its components declare:
 *
 * <ul>
 *   <li>each runs {@code Application.onCreate()}, has its own statics, its own {@code
 *       Process.myPid()} (its JVM's) and {@code Application.getProcessName()} ({@code
 *       <package>:remote}), and the same uid;
 *   <li>all of them open the app's one data directory ({@link #DATA_PROPERTY}): files, preferences
 *       and databases one process writes, another reads, as on a device;
 *   <li>a service, content provider or receiver runs only in its own process: a start, bind, call
 *       or broadcast from another goes over the bus to it ({@link DeviceServices}, {@link
 *       DeviceProviders}, {@link DeviceBroadcasts}), its parcels marshalled as the binder does.
 * </ul>
 *
 * Each process is on the bus at its process name; the default one at the package, as an app alone.
 */
public final class AppProcesses {

  /** This JVM's process name, when it is one of the app's other processes. */
  static final String PROCESS_PROPERTY = "composeai.simulator.process";

  /** The app's processes, comma-separated, its default one first: set when it has several. */
  static final String PROCESSES_PROPERTY = "composeai.simulator.processes";

  /** Set when the device runs every app's components in its one JVM (--one-process). */
  static final String ONE_PROCESS_PROPERTY = "composeai.simulator.device.oneProcess";

  /**
   * The bus address of another app's component [info], of package [pkg]: the process it declares
   * when that is not the app's default one and the device runs processes apart; [pkg] otherwise.
   */
  static String peerAddress(android.content.pm.ComponentInfo info, String pkg) {
    if (info == null || Boolean.getBoolean(ONE_PROCESS_PROPERTY)) return pkg;
    String process = info.processName;
    String main = info.applicationInfo == null ? null : info.applicationInfo.processName;
    return process != null && !process.equals(pkg) && !process.equals(main) ? process : pkg;
  }

  /** The data directory the app's processes share. */
  static final String DATA_PROPERTY = "composeai.simulator.process.data";

  /**
   * This JVM's pid as its device sees it, where the launcher names one: a jailed JVM is in a pid
   * namespace of its own, so every jail's JVM is pid 2, and the processes of one app would share it.
   */
  static final String PID_PROPERTY = "composeai.simulator.pid";

  /** [PID_PROPERTY], else the JVM's own pid. */
  static int ownPid() {
    return Integer.getInteger(PID_PROPERTY, (int) ProcessHandle.current().pid());
  }

  private static volatile String packageName;
  private static volatile Application app;

  private AppProcesses() {}

  /** Whether the app runs in several processes, each a simulator of its own. */
  public static boolean multi() {
    String all = System.getProperty(PROCESSES_PROPERTY);
    return all != null && all.contains(",");
  }

  /** The app's processes, its default one first; just the package when it has one. */
  static List<String> all() {
    String all = System.getProperty(PROCESSES_PROPERTY);
    if (all == null || all.isEmpty()) return List.of(String.valueOf(packageName));
    return Arrays.asList(all.split(","));
  }

  /**
   * This simulator's process name: its {@link #PROCESS_PROPERTY}, else the app's default process
   * (the package, unless {@code <application android:process>} names another).
   */
  public static String current() {
    String process = System.getProperty(PROCESS_PROPERTY);
    if (process != null && !process.isEmpty()) return process;
    return multi() ? all().get(0) : packageName;
  }

  /**
   * Where [process], one of the app's, is on the device's bus: the default process at the package,
   * as an app alone; each other at its name.
   */
  static String address(String process) {
    return multi() && process.equals(all().get(0)) ? packageName : process;
  }

  /** This simulator's address on the device's bus. */
  public static String busAddress() {
    return isMain() ? packageName : current();
  }

  /** Whether this simulator runs the app's default process. */
  public static boolean isMain() {
    String process = System.getProperty(PROCESS_PROPERTY);
    return process == null || process.isEmpty();
  }

  /** [info]'s process, fully named: its {@code android:process}, else the app's default. */
  static String processOf(ComponentInfo info) {
    String declared = info.processName;
    String pkg = info.packageName;
    if (declared == null || declared.isEmpty()) {
      declared = info.applicationInfo != null ? info.applicationInfo.processName : null;
    }
    if (declared == null || declared.isEmpty()) return pkg;
    return declared.startsWith(":") ? pkg + declared : declared;
  }

  /**
   * The process [info], one of this app's components, runs in when that is another of the app's
   * running simulators; null when it runs here, or the app has one process.
   */
  public static String elsewhere(ComponentInfo info) {
    if (info == null || !multi() || packageName == null || !packageName.equals(info.packageName)) {
      return null;
    }
    String process = processOf(info);
    return process.equals(current()) || !all().contains(process) ? null : address(process);
  }

  /** Whether [address] is the bus address of another of this app's running processes. */
  public static boolean isSibling(String address) {
    return address != null && others().contains(address);
  }

  /** The bus addresses of the app's processes other than this one; none for an app of one. */
  static List<String> others() {
    List<String> out = new ArrayList<>();
    if (!multi()) return out;
    for (String process : all()) {
      if (!process.equals(current())) out.add(address(process));
    }
    return out;
  }

  /** The package of [address], a bus address: a package, or one of its processes. */
  static String packageOf(String address) {
    if (address == null) return null;
    // As the address's own frames said: a process may have a full name of its own.
    String told = DeviceBus.packageOf(address);
    if (told != null) return told;
    for (String process : all()) {
      if (address(process).equals(address)) return packageName;
    }
    int colon = address.indexOf(':');
    return colon < 0 ? address : address.substring(0, colon);
  }

  /**
   * Before the app opens a file: this process's name and pid, and the app's shared data directory.
   * A no-op for an app of one process.
   */
  public static void install(Application app) {
    AppProcesses.app = app;
    packageName = app.getPackageName();
    // The JVM's pid ([ownPid]), where Robolectric's is 0 for all: each app and process on a device has
    // one, and the others see it as Binder.getCallingPid() of its calls (each bus frame's pid).
    if (multi() || DeviceBus.enabled()) ShadowProcess.setPid(ownPid());
    if (!multi()) return;
    String name = current();
    ShadowProcess.setProcessName(name);
    ShadowApplication.setProcessName(name);
    shareData(app);
    running(app);
  }

  /**
   * The app's data directory, which Robolectric makes afresh per JVM, becomes a link to the one its
   * processes share, so they read and write the same files.
   */
  private static void shareData(Application app) {
    String shared = System.getProperty(DATA_PROPERTY);
    if (shared == null || shared.isEmpty()) return;
    Path own = app.getDataDir().toPath();
    Path target = Path.of(shared);
    try {
      Files.createDirectories(target);
      if (Files.isSymbolicLink(own)) return;
      if (Files.exists(own)) {
        // What Robolectric made already (files/, cache/, ...) moves into the shared directory.
        try (var children = Files.list(own)) {
          for (Path child : (Iterable<Path>) children::iterator) {
            Path there = target.resolve(child.getFileName());
            if (!Files.exists(there)) Files.move(child, there);
          }
        }
        deleteTree(own.toFile());
      }
      Files.createSymbolicLink(own, target);
    } catch (IOException | UnsupportedOperationException | SecurityException e) {
      System.err.println(
          "process " + current() + ": cannot share the data directory " + target + ": " + e);
    }
  }

  private static void deleteTree(File file) {
    File[] children = file.listFiles();
    if (children != null) for (File child : children) deleteTree(child);
    file.delete();
  }

  /**
   * {@code ActivityManager.getRunningAppProcesses()}: the app's processes running now, as a device
   * lists an app's own. Updated as they join and leave the bus.
   */
  private static final String EXIT = "processExit";

  /**
   * {@code Process.killProcess(pid)} of one of the app's processes other than its default one, as
   * the app may kill its own: this one's JVM ends (its peers hear it die), or another's is told to.
   * True when [pid] is such a process; the default process, like an app alone, keeps Robolectric's
   * record of the call and runs on.
   */
  public static boolean kill(int pid) {
    if (!multi()) return false;
    if (pid == android.os.Process.myPid()) {
      if (isMain()) return false;
      System.err.println("process " + current() + ": killed");
      System.out.flush();
      Runtime.getRuntime().halt(0);
      return true;
    }
    String process = DeviceBus.addressOf(pid);
    if (process == null || packageName == null || process.equals(packageName)) return false;
    boolean ours = false;
    for (String each : all()) ours |= address(each).equals(process);
    if (!ours) return false;
    DeviceBus.request(process, EXIT, new org.json.JSONObject());
    return true;
  }

  /** Answers another of the app's processes' {@link #kill} of this one. */
  static void serve() {
    if (!multi() || isMain()) return;
    DeviceBus.on(EXIT, (from, body, reply) -> kill(android.os.Process.myPid()));
    // The default process's runtime grants and revocations, as the person makes them.
    DeviceBus.onBroadcast(
        PERMISSIONS,
        (from, body) -> {
          Application current = app;
          if (current == null || !packageName.equals(packageOf(from))) return;
          applyGrants(current, body.optJSONObject("grants"));
        });
    // The default process's app settings (AppSettings), as Settings changes them.
    DeviceBus.onBroadcast(
        APP_SETTINGS,
        (from, body) -> {
          Application current = app;
          if (current == null || !packageName.equals(packageOf(from))) return;
          applyAppSettings(current, body.optJSONObject("settings"));
        });
    // And any made between this process's start and now.
    Application current = app;
    if (current != null) {
      applySharedPermissions(current);
      applySharedAppSettings(current);
    }
  }

  private static final String APP_SETTINGS = "processAppSettings";

  /** The file beside the shared data directory that holds the app's settings. */
  private static Path appSettingsFile() {
    String shared = System.getProperty(DATA_PROPERTY);
    if (shared == null || shared.isEmpty()) return null;
    Path data = Path.of(shared);
    return data.resolveSibling(data.getFileName() + ".app-settings.json");
  }

  /**
   * The default process's app settings ({@link AppSettings#state}), which the app's other
   * processes share, as the system keeps them per package: kept for a process that starts later,
   * and sent to those running.
   */
  static void shareAppSettings(org.json.JSONObject settings) {
    if (!multi() || !isMain()) return;
    Path file = appSettingsFile();
    if (file != null) {
      try {
        Files.writeString(file, settings.toString());
      } catch (IOException e) {
        System.err.println("process " + current() + ": cannot share app settings: " + e);
      }
    }
    if (DeviceBus.enabled()) {
      DeviceBus.broadcast(APP_SETTINGS, new Protocol.Json().put("settings", settings).object());
    }
  }

  /** In one of the app's other processes: the app settings the default process shared. */
  static void applySharedAppSettings(Application application) {
    if (!multi() || isMain()) return;
    Path file = appSettingsFile();
    if (file == null || !Files.isRegularFile(file)) return;
    try {
      applyAppSettings(application, new org.json.JSONObject(Files.readString(file)));
    } catch (IOException | org.json.JSONException e) {
      System.err.println("process " + current() + ": cannot read shared app settings: " + e);
    }
  }

  private static void applyAppSettings(Application application, org.json.JSONObject settings) {
    if (settings == null) return;
    try {
      AppSettings.applySaved(application, settings);
    } catch (org.json.JSONException e) {
      System.err.println("process " + current() + ": cannot apply shared app settings: " + e);
    }
  }

  private static final String PERMISSIONS = "processPermissions";

  /** The file beside the shared data directory that holds the app's runtime grants. */
  private static Path permissionsFile() {
    String shared = System.getProperty(DATA_PROPERTY);
    if (shared == null || shared.isEmpty()) return null;
    Path data = Path.of(shared);
    return data.resolveSibling(data.getFileName() + ".permissions.json");
  }

  /**
   * The default process's runtime permission state ([grants]: each permission, granted or not),
   * which the app's other processes share, one uid's as on a device: kept for a process that starts
   * later, and sent to those running.
   */
  static void sharePermissions(java.util.Map<String, Boolean> grants) {
    if (!multi() || !isMain()) return;
    org.json.JSONObject json = new org.json.JSONObject();
    try {
      for (java.util.Map.Entry<String, Boolean> e : grants.entrySet()) json.put(e.getKey(), e.getValue());
    } catch (org.json.JSONException e) {
      return;
    }
    Path file = permissionsFile();
    if (file != null) {
      try {
        Files.writeString(file, json.toString());
      } catch (IOException e) {
        System.err.println("process " + current() + ": cannot share permissions: " + e);
      }
    }
    if (DeviceBus.enabled()) {
      DeviceBus.broadcast(PERMISSIONS, new Protocol.Json().put("grants", json).object());
    }
  }

  /** In one of the app's other processes: the runtime grants the default process shared. */
  static void applySharedPermissions(Application application) {
    if (!multi() || isMain()) return;
    Path file = permissionsFile();
    if (file == null || !Files.isRegularFile(file)) return;
    try {
      applyGrants(application, new org.json.JSONObject(Files.readString(file)));
    } catch (IOException | org.json.JSONException e) {
      System.err.println("process " + current() + ": cannot read shared permissions: " + e);
    }
  }

  private static void applyGrants(Application application, org.json.JSONObject grants) {
    if (grants == null) return;
    org.robolectric.shadows.ShadowApplication shadow =
        org.robolectric.shadow.api.Shadow.extract(application);
    for (java.util.Iterator<String> it = grants.keys(); it.hasNext(); ) {
      String name = it.next();
      if (grants.optBoolean(name)) shadow.grantPermissions(name);
      else shadow.denyPermissions(name);
    }
  }

  /** The running processes again, after one joined or left the bus. */
  static void refresh() {
    Application current = app;
    if (current != null && multi()) running(current);
  }

  /** The app's running processes, as {@link #running} last listed them; null for one process. */
  private static volatile List<ActivityManager.RunningAppProcessInfo> running;

  /**
   * What {@code ActivityManager.getRunningAppProcesses()} answers for an app of several processes
   * ({@code SimulatorShadowActivityManager}); null to let Robolectric answer.
   */
  public static List<ActivityManager.RunningAppProcessInfo> runningProcesses() {
    List<ActivityManager.RunningAppProcessInfo> list = running;
    return list == null ? null : new ArrayList<>(list);
  }

  static synchronized void running(Application app) {
    List<ActivityManager.RunningAppProcessInfo> processes = new ArrayList<>();
    for (String process : all()) {
      boolean here = process.equals(current());
      String address = address(process);
      if (!here && !DeviceBus.isRunning(address)) continue;
      ActivityManager.RunningAppProcessInfo info =
          new ActivityManager.RunningAppProcessInfo(
              process,
              here ? android.os.Process.myPid() : DeviceBus.pidOf(address),
              new String[] {app.getPackageName()});
      info.uid = android.os.Process.myUid();
      info.importance =
          address.equals(packageName)
              ? ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
              : ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE;
      processes.add(info);
    }
    running = processes;
  }
}
