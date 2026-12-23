package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.InstrumentationInfo;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import android.os.Looper;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The {@code instrument} command: {@code am instrument} of an APK installed beside the app on the
 * adb device, which instruments itself rather than the app. Device tools install such helpers to
 * read the screen and inject input through {@code UiAutomation}, and run them while the app they
 * look at stays up.
 *
 * <p>On a device a helper is a process of its own. Here it shares the app's: its converted classes
 * are read by a class loader of its own, ahead of the app's, so the two never see each other's
 * copies of a library, and its context has its own package, resources and data directory. {@code
 * Instrumentation.sendStatus} and {@code finish} are what the platform's are, with each status and
 * the result sent as an {@code instrumentation} event, which the adb device prints as {@code am}
 * does.
 *
 * <p>An app's own instrumented tests are {@link InstrumentationRun}, a run of the simulator rather
 * than something started in one.
 */
public final class HelperInstrumentations {

  private HelperInstrumentations() {}

  private static final Map<Instrumentation, Run> RUNS = new ConcurrentHashMap<>();

  /** Whether [instrumentation] is a helper's, started here. */
  public static boolean isHelper(Instrumentation instrumentation) {
    return RUNS.containsKey(instrumentation);
  }

  /** {@code Instrumentation.start()} of a helper: {@code onStart} on a thread of the run's own. */
  public static boolean start(Instrumentation instrumentation) {
    Run run = RUNS.get(instrumentation);
    if (run == null) return false;
    Thread thread =
        new Thread(
            run.threads, instrumentation::onStart, "Instr: " + instrumentation.getClass().getName());
    thread.setDaemon(true);
    thread.setContextClassLoader(run.loader);
    thread.start();
    return true;
  }

  /** {@code Instrumentation.finish} of a helper: ends its run; false for any other. */
  public static boolean finish(Instrumentation instrumentation, int code, Bundle results) {
    Run run = RUNS.get(instrumentation);
    if (run == null) return false;
    run.end(code, results);
    return true;
  }

  /** The {@code instrument} command, on the main thread. */
  static JSONObject command(JSONObject c, Application app, Protocol protocol) throws JSONException {
    String op = c.optString("op", "list");
    switch (op) {
      case "start":
        return start(c, app, protocol);
      case "stop":
        {
          int stopped = stop(c.getString("package"));
          return new Protocol.Json().put("stopped", stopped).object();
        }
      case "list":
        {
          JSONArray runs = new JSONArray();
          for (Run run : RUNS.values()) {
            runs.put(
                new Protocol.Json()
                    .put("run", run.id)
                    .put("component", run.component.flattenToShortString())
                    .object());
          }
          return new Protocol.Json().put("runs", runs).object();
        }
      default:
        throw new IllegalArgumentException("instrument op is start, stop or list, not " + op);
    }
  }

  /** Ends the runs of [packageName]'s instrumentations and those of others instrumenting it. */
  private static int stop(String packageName) {
    int stopped = 0;
    for (Run run : RUNS.values()) {
      if (!run.component.getPackageName().equals(packageName)
          && !run.targetPackage.equals(packageName)) {
        continue;
      }
      Bundle results = new Bundle();
      results.putString("shortMsg", "Process crashed.");
      if (run.end(0, results)) stopped++;
    }
    return stopped;
  }

  private static JSONObject start(JSONObject c, Application app, Protocol protocol)
      throws JSONException {
    String id = c.getString("run");
    ComponentName component = ComponentName.unflattenFromString(c.getString("component"));
    if (component == null) {
      throw new IllegalArgumentException("component is package/class, not " + c.get("component"));
    }
    File apk = new File(c.getString("apk"));
    File classes = new File(c.getString("classes"));
    if (!apk.isFile()) throw new IllegalArgumentException("no such APK: " + apk);
    if (!classes.isFile()) throw new IllegalArgumentException("no such classes jar: " + classes);
    // The package it instruments, when that is another one beside the app.
    JSONObject target = c.optJSONObject("target");
    File targetApk = target == null ? null : new File(target.getString("apk"));
    File targetClasses = target == null ? null : new File(target.getString("classes"));
    if (targetApk != null && !targetApk.isFile()) {
      throw new IllegalArgumentException("no such APK: " + targetApk);
    }
    if (targetClasses != null && !targetClasses.isFile()) {
      throw new IllegalArgumentException("no such classes jar: " + targetClasses);
    }
    Bundle arguments = new Bundle();
    JSONObject given = c.optJSONObject("arguments");
    if (given != null) {
      for (Iterator<String> keys = given.keys(); keys.hasNext(); ) {
        String key = keys.next();
        arguments.putString(key, given.getString(key));
      }
    }
    CLASSES.put(apk.getPath(), classes);
    if (targetApk != null) CLASSES.put(targetApk.getPath(), targetClasses);
    String targetPackage =
        target == null ? component.getPackageName() : target.getString("package");
    // A device starts the instrumented package's process afresh, which ends a run already in it.
    stop(targetPackage);
    HelperClassLoader loader = null;
    Run run = null;
    try {
      // The instrumentation's own classes first, as on a device, then those of what it instruments.
      List<File> path = targetClasses == null ? List.of(classes) : List.of(classes, targetClasses);
      loader = new HelperClassLoader(path, HelperInstrumentations.class.getClassLoader());
      Instrumentation instrumentation =
          (Instrumentation)
              Class.forName(component.getClassName(), true, loader)
                  .getDeclaredConstructor()
                  .newInstance();
      Context context = context(app, component.getPackageName(), apk, loader);
      Context targetContext =
          target == null ? context : context(app, targetPackage, targetApk, loader);
      declare(component, context, targetContext);
      run = new Run(id, component, targetPackage, instrumentation, loader, protocol);
      RUNS.put(instrumentation, run);
      attach(instrumentation, context, targetContext, component, run);
      instrumentation.onCreate(arguments);
    } catch (ReflectiveOperationException | IOException | RuntimeException | LinkageError e) {
      Throwable cause =
          e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null
              ? e.getCause()
              : e;
      if (run != null) {
        run.crashed(cause);
      } else {
        close(loader);
        throw new IllegalArgumentException(
            "cannot start " + component.flattenToShortString() + ": " + cause, e);
      }
    }
    return new Protocol.Json().put("run", id).object();
  }

  /** The {@code <instrumentation>} of each helper that has run, for {@code PackageManager}. */
  private static final Map<ComponentName, InstrumentationInfo> DECLARED = new ConcurrentHashMap<>();

  /**
   * {@code PackageManager.getInstrumentationInfo} of a helper: a runner looks its own up for the
   * arguments in its manifest ({@code AndroidJUnitRunner}). Null for any other.
   */
  public static InstrumentationInfo declared(ComponentName component) {
    return DECLARED.get(component);
  }

  /** {@code PackageManager.queryInstrumentation}: the helpers instrumenting [target], or all. */
  public static List<InstrumentationInfo> declaredFor(String target) {
    List<InstrumentationInfo> found = new ArrayList<>();
    for (InstrumentationInfo info : DECLARED.values()) {
      if (target == null || target.equals(info.targetPackage)) found.add(info);
    }
    return found;
  }

  /** The converted classes of each APK a run was given, by the APK's path. */
  private static final Map<String, File> CLASSES = new ConcurrentHashMap<>();

  /**
   * The class names in the APK at [path], as {@code DexFile.entries()} lists them: a runner started
   * without {@code -e class} scans its APKs for tests. Empty for any but a helper's.
   */
  public static List<String> classNames(String path) {
    File classes = path == null ? null : CLASSES.get(path);
    if (classes == null) return List.of();
    try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(classes)) {
      return zip.stream()
          .map(java.util.zip.ZipEntry::getName)
          .filter(name -> name.endsWith(".class") && !name.startsWith("META-INF/"))
          .map(name -> name.substring(0, name.length() - ".class".length()).replace('/', '.'))
          .collect(java.util.stream.Collectors.toList());
    } catch (IOException e) {
      return List.of();
    }
  }

  private static void declare(ComponentName component, Context context, Context target) {
    InstrumentationInfo info = TestApkContext.instrumentation(context.getPackageCodePath(), component);
    if (info == null) info = new InstrumentationInfo();
    info.packageName = component.getPackageName();
    info.name = component.getClassName();
    info.targetPackage = target.getPackageName();
    info.sourceDir = info.publicSourceDir = context.getPackageCodePath();
    info.dataDir = context.getApplicationInfo().dataDir;
    // PackageManager's answer to GET_META_DATA; a runner reads it without a null check.
    if (info.metaData == null) info.metaData = new Bundle();
    DECLARED.put(component, info);
    // Read again for each run: a helper is reinstalled without the simulator restarting.
    for (Context one : List.of(context, target)) {
      ApplicationInfo application = new ApplicationInfo(one.getApplicationInfo());
      application.metaData = TestApkContext.metaData(one.getPackageCodePath());
      APPLICATIONS.put(one.getPackageName(), application);
    }
  }

  /** The {@code <application>} of each package a run was given, for {@code PackageManager}. */
  private static final Map<String, ApplicationInfo> APPLICATIONS = new ConcurrentHashMap<>();

  /**
   * {@code PackageManager.getApplicationInfo} of a helper: its libraries read the {@code
   * <meta-data>} of the package they run in (Play services' version check). Null for any other.
   */
  public static ApplicationInfo application(String packageName) {
    ApplicationInfo info = packageName == null ? null : APPLICATIONS.get(packageName);
    return info == null ? null : new ApplicationInfo(info);
  }

  private static Context context(Application app, String packageName, File apk, ClassLoader loader) {
    Context resources = TestApkContext.create(app, apk.getPath());
    if (resources == null) throw new IllegalStateException("cannot open " + apk.getName());
    return new HelperContext(resources, app, packageName, apk, loader);
  }

  /** {@code Instrumentation.init}, as {@code ActivityThread} calls it, its watcher the run's. */
  private static void attach(
      Instrumentation instrumentation,
      Context context,
      Context targetContext,
      ComponentName component,
      Run run)
      throws ClassNotFoundException {
    ClassLoader framework = Instrumentation.class.getClassLoader();
    Class<?> watcherType = Class.forName("android.app.IInstrumentationWatcher", false, framework);
    Object watcher =
        Proxy.newProxyInstance(
            framework,
            new Class<?>[] {watcherType},
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "instrumentationStatus":
                  run.status((Integer) args[1], (Bundle) args[2]);
                  return null;
                case "hashCode":
                  return System.identityHashCode(proxy);
                case "equals":
                  return proxy == args[0];
                case "toString":
                  return "watcher of " + component.flattenToShortString();
                default:
                  return null;
              }
            });
    ReflectionHelpers.callInstanceMethod(
        Instrumentation.class,
        instrumentation,
        "init",
        ClassParameter.from(
            Class.forName("android.app.ActivityThread", false, framework),
            RuntimeEnvironment.getActivityThread()),
        ClassParameter.from(Context.class, context),
        ClassParameter.from(Context.class, targetContext),
        ClassParameter.from(ComponentName.class, component),
        ClassParameter.from(watcherType, watcher),
        ClassParameter.from(
            Class.forName("android.app.IUiAutomationConnection", false, framework), null));
  }

  private static void close(HelperClassLoader loader) {
    if (loader == null) return;
    try {
      loader.close();
    } catch (IOException e) {
      // The jar is only read; nothing is lost.
    }
  }

  /** One {@code am instrument}, from its start to its {@code finish}, crash or stop. */
  private static final class Run {
    final String id;
    final ComponentName component;
    final String targetPackage;
    final Instrumentation instrumentation;
    final HelperClassLoader loader;
    final Protocol protocol;
    final RunThreads threads;
    private final AtomicBoolean ended = new AtomicBoolean();

    Run(
        String id,
        ComponentName component,
        String targetPackage,
        Instrumentation instrumentation,
        HelperClassLoader loader,
        Protocol protocol) {
      this.id = id;
      this.component = component;
      this.targetPackage = targetPackage;
      this.instrumentation = instrumentation;
      this.loader = loader;
      this.protocol = protocol;
      this.threads = new RunThreads(this);
    }

    void status(int code, Bundle results) {
      if (!ended.get()) event("status", code, results);
    }

    /** An uncaught exception: a device's helper process dies of it, and {@code am} says so. */
    void crashed(Throwable error) {
      if (ended.get()) return;
      android.util.Log.e("AndroidRuntime", component.flattenToShortString() + " crashed", error);
      Bundle results = new Bundle();
      results.putString("shortMsg", error.getClass().getName());
      results.putString("longMsg", String.valueOf(error));
      end(0, results);
    }

    /** Ends the run once: a device kills the process, here its threads are told to stop. */
    boolean end(int code, Bundle results) {
      if (!ended.compareAndSet(false, true)) return false;
      RUNS.remove(instrumentation);
      event("finished", code, results);
      stop(threads);
      return true;
    }

    private void event(String kind, int code, Bundle results) {
      JSONObject values = new JSONObject();
      if (results != null) {
        try {
          for (String key : new TreeSet<>(results.keySet())) {
            Object value = results.get(key);
            values.put(key, value instanceof Integer ? value : String.valueOf(value));
          }
        } catch (JSONException e) {
          throw new IllegalStateException(e);
        }
      }
      protocol.event(
          "instrumentation",
          new Protocol.Json()
              .put("run", id)
              .put("kind", kind)
              .put("code", code)
              .put("results", values)
              .object());
    }
  }

  /**
   * Quits the loopers of {@code threads}, then interrupts them all. In that order: a looper's wait puts
   * an interrupt back and waits again, so one that is only interrupted spins for good.
   */
  static void stop(ThreadGroup threads) {
    for (Looper looper : ShadowLooper.getAllLoopers()) {
      ThreadGroup group = looper.getThread().getThreadGroup();
      // Null once the thread has ended.
      if (group != null && threads.parentOf(group)) looper.quit();
    }
    threads.interrupt();
  }

  /** A run's threads: the one {@code start()} makes, and every one started from it. */
  private static final class RunThreads extends ThreadGroup {
    private final Run run;

    RunThreads(Run run) {
      super("Instr: " + run.id);
      this.run = run;
    }

    @Override
    public void uncaughtException(Thread thread, Throwable error) {
      run.crashed(error);
    }
  }

  /**
   * The helper's classes ahead of the app's. Only the platform's come from the simulator first, as
   * a device's boot class path does; anything the helper does not carry is the simulator's too
   * (what the converter's rewrites call).
   */
  static class HelperClassLoader extends URLClassLoader {

    static {
      registerAsParallelCapable();
    }

    private static final List<String> PLATFORM =
        List.of("java.", "android.", "dalvik.", "libcore.", "com.android.internal.", "org.robolectric.");

    HelperClassLoader(List<File> classes, ClassLoader simulator) throws IOException {
      super(urls(classes), simulator);
    }

    private static URL[] urls(List<File> files) throws IOException {
      URL[] urls = new URL[files.size()];
      for (int i = 0; i < urls.length; i++) urls[i] = files.get(i).toURI().toURL();
      return urls;
    }

    static boolean platform(String name) {
      for (String prefix : PLATFORM) if (name.startsWith(prefix)) return true;
      return false;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (platform(name)) return super.loadClass(name, resolve);
      synchronized (getClassLoadingLock(name)) {
        Class<?> found = findLoadedClass(name);
        if (found == null && findResource(name.replace('.', '/') + ".class") != null) {
          found = findClass(name);
        }
        if (found == null) return super.loadClass(name, resolve);
        if (resolve) resolveClass(found);
        return found;
      }
    }

    @Override
    public URL getResource(String name) {
      URL own = findResource(name);
      return own != null ? own : super.getResource(name);
    }
  }

  /**
   * The helper's own context: its package, resources ({@link TestApkContext}) and class loader, and
   * a data directory beside the app's, so nothing it stores lands among the app's files. The
   * system services are the app's, since one process serves both.
   */
  private static final class HelperContext extends ContextWrapper {
    private final Context app;
    private final ClassLoader loader;
    private final ApplicationInfo info;
    private final File data;

    HelperContext(
        Context resources, Context app, String packageName, File apk, ClassLoader loader) {
      super(resources);
      this.app = app;
      this.loader = loader;
      this.data =
          new File(new File(app.getDataDir().getAbsoluteFile().getParentFile(), "helpers"), packageName);
      this.info = new ApplicationInfo(app.getApplicationInfo());
      info.packageName = packageName;
      info.processName = packageName;
      info.className = null;
      info.sourceDir = apk.getPath();
      info.publicSourceDir = apk.getPath();
      info.dataDir = data.getPath();
    }

    private File dir(String name) {
      File dir = new File(data, name);
      dir.mkdirs();
      return dir;
    }

    @Override
    public String getPackageName() {
      return info.packageName;
    }

    @Override
    public Context getApplicationContext() {
      return this;
    }

    @Override
    public ApplicationInfo getApplicationInfo() {
      return info;
    }

    @Override
    public ClassLoader getClassLoader() {
      return loader;
    }

    @Override
    public String getPackageCodePath() {
      return info.sourceDir;
    }

    @Override
    public String getPackageResourcePath() {
      return info.sourceDir;
    }

    @Override
    public File getDataDir() {
      data.mkdirs();
      return data;
    }

    @Override
    public File getFilesDir() {
      return dir("files");
    }

    @Override
    public File getNoBackupFilesDir() {
      return dir("no_backup");
    }

    @Override
    public File getCacheDir() {
      return dir("cache");
    }

    @Override
    public File getCodeCacheDir() {
      return dir("code_cache");
    }

    @Override
    public File getDir(String name, int mode) {
      return dir("app_" + name);
    }

    @Override
    public File getFileStreamPath(String name) {
      return new File(getFilesDir(), leaf(name));
    }

    @Override
    public File getDatabasePath(String name) {
      return name.startsWith("/") ? new File(name) : new File(dir("databases"), leaf(name));
    }

    // The wrapper's own would open, delete and list the app's: they never ask getDatabasePath.

    @Override
    public SQLiteDatabase openOrCreateDatabase(
        String name, int mode, SQLiteDatabase.CursorFactory factory) {
      return openOrCreateDatabase(name, mode, factory, null);
    }

    @Override
    public SQLiteDatabase openOrCreateDatabase(
        String name,
        int mode,
        SQLiteDatabase.CursorFactory factory,
        DatabaseErrorHandler errorHandler) {
      int flags = SQLiteDatabase.CREATE_IF_NECESSARY;
      if ((mode & Context.MODE_ENABLE_WRITE_AHEAD_LOGGING) != 0) {
        flags |= SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING;
      }
      if ((mode & Context.MODE_NO_LOCALIZED_COLLATORS) != 0) {
        flags |= SQLiteDatabase.NO_LOCALIZED_COLLATORS;
      }
      return SQLiteDatabase.openDatabase(
          getDatabasePath(name).getPath(), factory, flags, errorHandler);
    }

    @Override
    public boolean deleteDatabase(String name) {
      return SQLiteDatabase.deleteDatabase(getDatabasePath(name));
    }

    @Override
    public String[] databaseList() {
      String[] names = dir("databases").list();
      return names == null ? new String[0] : names;
    }

    @Override
    public boolean deleteSharedPreferences(String name) {
      getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit();
      return new File(dir("shared_prefs"), leaf(name) + ".xml").delete();
    }

    @Override
    public java.io.FileInputStream openFileInput(String name)
        throws java.io.FileNotFoundException {
      return new java.io.FileInputStream(getFileStreamPath(name));
    }

    @Override
    public java.io.FileOutputStream openFileOutput(String name, int mode)
        throws java.io.FileNotFoundException {
      return new java.io.FileOutputStream(
          getFileStreamPath(name), (mode & Context.MODE_APPEND) != 0);
    }

    @Override
    public boolean deleteFile(String name) {
      return getFileStreamPath(name).delete();
    }

    @Override
    public String[] fileList() {
      String[] names = getFilesDir().list();
      return names == null ? new String[0] : names;
    }

    @Override
    public SharedPreferences getSharedPreferences(String name, int mode) {
      return ReflectionHelpers.callInstanceMethod(
          Context.class,
          app,
          "getSharedPreferences",
          ClassParameter.from(File.class, new File(dir("shared_prefs"), leaf(name) + ".xml")),
          ClassParameter.from(int.class, mode));
    }

    /** A file name with no path in it, as {@code ContextImpl.makeFilename} requires. */
    private static String leaf(String name) {
      if (name.indexOf('/') >= 0) {
        throw new IllegalArgumentException("File " + name + " contains a path separator");
      }
      return name;
    }
  }
}
