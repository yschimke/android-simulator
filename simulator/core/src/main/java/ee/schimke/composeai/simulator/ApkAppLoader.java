package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.annotation.experimental.LazyApplication;
import org.robolectric.internal.AndroidSandbox;
import org.robolectric.manifest.AndroidManifest;
import org.robolectric.pluginapi.config.Configurer;
import org.robolectric.simulator.FixedConfiguration;
import org.robolectric.simulator.Simulator;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.ShadowPackageParser;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.inject.Injector;

/**
 * Robolectric's {@code AppLoader}: sets up the application from the APK and starts the {@link
 * Simulator} on its launcher activity, except that a launcher declared as an {@code
 * <activity-alias>} runs its {@code targetActivity}. Robolectric loads the alias name as a class;
 * apps that switch launcher icons have only aliases as launchers (Home Assistant RemoteCompose).
 *
 * <p>The manifest also answers {@code appComponentFactory}, which Robolectric reads from a source
 * manifest and finds unset in an APK, from the framework's parse of the APK instead, so the
 * application is created through the app's factory as on a device. A dependency-injection factory
 * wires itself up there (Cadence's Metro factory collects its activity providers), and {@link
 * Navigator} creates components through it.
 *
 * <p>For a Glimmer launch the CLI may name another activity to start: the app's projected one.
 *
 * Runs inside the sandbox.
 */
public final class ApkAppLoader implements Runnable {

  static final String LAUNCH_ACTIVITY_PROPERTY = "composeai.simulator.launchActivity";

  /**
   * Set when the simulator boots as a device rather than to run an app ({@code launch} with no APK,
   * or {@code --adb}): the APK is installed but not started, as {@code adb install} leaves one, or
   * it is the CLI's generated system package with no activities at all. {@link NoAppActivity}
   * stands in for the launcher activity, so the system UI under it is what shows.
   */
  static final String NO_LAUNCH_PROPERTY = "composeai.simulator.noLaunch";

  static boolean noLaunch() {
    return Boolean.getBoolean(NO_LAUNCH_PROPERTY);
  }

  private final AndroidSandbox sandbox;
  private final Path apk;

  public ApkAppLoader(AndroidSandbox sandbox, Path apk) {
    this.sandbox = sandbox;
    this.apk = apk;
  }

  @Override
  public void run() {
    Thread.currentThread().setContextClassLoader(sandbox.getRobolectricClassLoader());
    // Its signing certificates, for the package manager (PackageSignatures).
    System.setProperty(PackageSignatures.APK_PROPERTY, apk.toAbsolutePath().toString());
    AndroidManifest manifest =
        new AndroidManifest(null, null, null, null, null, apk) {
          private ApplicationInfo parsed;

          /**
           * Null (the APK's own, read by Robolectric from the parsed package), unless the test
           * APK's runner creates another application in an {@code --instrument} run.
           */
          @Override
          public String getApplicationName() {
            ApplicationInfo info = parsed();
            String name = info.className != null ? info.className : Application.class.getName();
            return TestRunnerApplication.runnerApplication(name, info.packageName);
          }

          @Override
          public String getAppComponentFactory() {
            // The last moment before the app's own classes: a standby waits here.
            Standby.awaitGo();
            return parsed().appComponentFactory;
          }

          /** Parsed on first use, inside application setup, once Robolectric is configured. */
          private ApplicationInfo parsed() {
            if (parsed == null) {
              parsed =
                  ReflectionHelpers.getField(
                      ReflectionHelpers.callStaticMethod(
                          ShadowPackageParser.class,
                          "callParsePackage",
                          ReflectionHelpers.ClassParameter.from(Path.class, apk)),
                      "applicationInfo");
              Permissions.apkTargetSdk = parsed.targetSdkVersion;
            }
            return parsed;
          }
        };
    FixedConfiguration configuration =
        FixedConfiguration.newBuilder()
            .put(ConscryptMode.Mode.class, ConscryptMode.Mode.OFF)
            .put(LooperMode.Mode.class, LooperMode.Mode.PAUSED)
            .put(LazyApplication.LazyLoad.class, LazyApplication.LazyLoad.OFF)
            .put(GraphicsMode.Mode.class, GraphicsMode.Mode.NATIVE)
            .put(SQLiteMode.Mode.class, SQLiteMode.Mode.NATIVE)
            .put(Config.class, defaultConfig())
            .build();
    // The APK's own native libraries, when the CLI readied them (BionicLibraries): loaded before
    // the app's code, which may load one from its Application.
    SoLoaderHost.preloadBionic();
    // Before the Application: its onCreate may call WebView's statics (Status turns on
    // setWebContentsDebuggingEnabled there), which otherwise go looking for a WebView package.
    if (WebViews.enabled()) WebViews.installFactory();
    // Android ignores a trace section begun twice or ended unbegun; Robolectric throws, which
    // stopped Status ("Section is already running") before its first screen.
    org.robolectric.shadows.ShadowTrace.doNotUseSetCrashOnIncorrectUsage(false);
    if (Standby.enabled()) {
      StandbyWarmup.run(sandbox, configuration);
    }
    // Android 15+ ProfilingManager reads ProfilingFrameworkInitializer.getProfilingServiceManager(),
    // which Robolectric leaves null, causing NPEs in Firebase Crashlytics init on API 35+.
    initProfilingServiceManager();
    sandbox.getTestEnvironment().setUpApplicationState("simulator", configuration, manifest);
    manifest.getAppComponentFactory(); // Parses the APK, if setup did not: its target SDK.

    Application application = RuntimeEnvironment.getApplication();
    Permissions.applyTargetSdk(application);
    BackOptIn.apply(application);
    ActivityInfo info = firstActivity(application);
    String name = info.targetActivity != null ? info.targetActivity : info.name;
    try {
      new Simulator(Class.forName(name).asSubclass(Activity.class)).start();
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private static void initProfilingServiceManager() {
    if (android.os.Build.VERSION.SDK_INT < 35) return;
    try {
      ClassLoader cl = ApkAppLoader.class.getClassLoader();
      Class<?> initClass = Class.forName("android.os.ProfilingFrameworkInitializer", false, cl);
      if (initClass.getMethod("getProfilingServiceManager").invoke(null) != null) return;
      Class<?> mgrClass = Class.forName("android.os.ProfilingServiceManager", false, cl);
      Object mgr = mgrClass.getDeclaredConstructor().newInstance();
      initClass.getMethod("setProfilingServiceManager", mgrClass).invoke(null, mgr);
    } catch (Throwable ignored) {
      // Older API levels or frameworks without ProfilingFrameworkInitializer.
    }
  }

  /**
   * The activity the launch starts: the one the CLI names in {@value #LAUNCH_ACTIVITY_PROPERTY} (a
   * Glimmer app's projected activity, which on a device the phone app sends to the glasses), else
   * the first launcher.
   */
  static ActivityInfo firstActivity(Application application) {
    if (noLaunch()) return registerNoAppActivity(application);
    String requested = System.getProperty(LAUNCH_ACTIVITY_PROPERTY);
    if (requested != null && !requested.isBlank()) {
      try {
        return application
            .getPackageManager()
            .getActivityInfo(
                ComponentName.createRelative(application.getPackageName(), requested.trim()),
                PackageManager.MATCH_DISABLED_COMPONENTS);
      } catch (PackageManager.NameNotFoundException e) {
        System.err.println("No activity " + requested + " in the manifest; starting the launcher");
      }
    }
    if (FormFactor.current() == FormFactor.CAR) {
      // A Car App Library app has no activity of its own on a car: the car's templates host binds
      // its CarAppService and draws its templates (CarHostActivity, in :simulator-car).
      ActivityInfo carHost = carHost(application);
      if (carHost != null) return carHost;
    }
    if (DeviceHome.isHome(application)) {
      // The device's home app (--home) boots to its home screen, as a device does.
      List<ResolveInfo> home =
          application
              .getPackageManager()
              .queryIntentActivities(DeviceHome.intent(application.getPackageName()), 0);
      if (!home.isEmpty()) return home.get(0).activityInfo;
    }
    if (FormFactor.current() == FormFactor.TV) {
      Intent leanback =
          new Intent(Intent.ACTION_MAIN)
              .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
              .setPackage(application.getPackageName());
      List<ResolveInfo> tvFound = application.getPackageManager().queryIntentActivities(leanback, 0);
      if (!tvFound.isEmpty()) return firstInManifestOrder(application, tvFound);
    }
    if (FormFactor.current() == FormFactor.QUEST) {
      Intent vr =
          new Intent(Intent.ACTION_MAIN)
              .addCategory("com.oculus.intent.category.VR")
              .setPackage(application.getPackageName());
      List<ResolveInfo> vrFound = application.getPackageManager().queryIntentActivities(vr, 0);
      if (!vrFound.isEmpty()) return firstInManifestOrder(application, vrFound);
    }
    // The app's own: a paired phone also has the simulator's Wear OS companion app installed.
    Intent launcher =
        new Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(application.getPackageName());
    List<ResolveInfo> found = application.getPackageManager().queryIntentActivities(launcher, 0);
    if (found.isEmpty()) {
      if (Boolean.getBoolean(SimulatorHooks.LAUNCHER_PROPERTY)) {
        return registerNoAppActivity(application);
      }
      throw new IllegalArgumentException("Could not find a launcher Activity in provided manifest");
    }
    return firstInManifestOrder(application, found);
  }

  /**
   * The launcher activity a device starts for the app: of several {@code MAIN}/{@code LAUNCHER}
   * activities (Home Assistant's watch app has its own and Assist's), the highest priority, then
   * the first declared, as the package manager orders them and {@code getLaunchIntentForPackage}
   * (Android Studio's default activity, {@code monkey}) picks. Robolectric's {@code
   * queryIntentActivities} sorts them by name instead.
   */
  static ActivityInfo firstInManifestOrder(Application application, List<ResolveInfo> found) {
    List<String> declared = new java.util.ArrayList<>();
    try {
      ActivityInfo[] activities =
          application
              .getPackageManager()
              .getPackageInfo(application.getPackageName(), PackageManager.GET_ACTIVITIES)
              .activities;
      if (activities != null) {
        for (ActivityInfo a : activities) declared.add(a.name);
      }
    } catch (PackageManager.NameNotFoundException e) {
      return found.get(0).activityInfo;
    }
    ResolveInfo best = null;
    int bestIndex = Integer.MAX_VALUE;
    for (ResolveInfo r : found) {
      int index = declared.indexOf(r.activityInfo.name);
      if (index < 0) index = Integer.MAX_VALUE - 1;
      if (best == null
          || r.priority > best.priority
          || (r.priority == best.priority && index < bestIndex)) {
        best = r;
        bestIndex = index;
      }
    }
    return best.activityInfo;
  }

  /**
   * The car's templates host, declared to the package manager, when the app has a {@code
   * CarAppService}; null when it has none (an Android Automotive OS app with activities of its own),
   * or {@code :simulator-car} is not on the classpath.
   */
  private static ActivityInfo carHost(Application application) {
    try {
      Class<?> host = Class.forName("ee.schimke.composeai.simulator.CarHostActivity");
      if (!(Boolean) host.getMethod("hosts", Application.class).invoke(null, application)) {
        return null;
      }
      return (ActivityInfo) host.getMethod("register", Application.class).invoke(null, application);
    } catch (ReflectiveOperationException e) {
      System.err.println("car: no templates host: " + e);
      return null;
    }
  }

  /** Declares {@link NoAppActivity} to the package manager, as {@code HomeScreen} does its own. */
  private static ActivityInfo registerNoAppActivity(Application application) {
    ActivityInfo info = new ActivityInfo();
    info.name = NoAppActivity.class.getName();
    info.packageName = application.getPackageName();
    info.applicationInfo = application.getApplicationInfo();
    // This process's own, whichever of the app's it is: never routed to another (DeviceApps).
    String process = System.getProperty(AppProcesses.PROCESS_PROPERTY);
    if (process != null && !process.isEmpty()) info.processName = process;
    info.exported = false;
    info.enabled = true;
    info.theme = android.R.style.Theme_DeviceDefault_NoActionBar;
    info.flags |= ActivityInfo.FLAG_HARDWARE_ACCELERATED;
    ShadowPackageManager shadow = Shadow.extract(application.getPackageManager());
    shadow.addOrUpdateActivity(info);
    return info;
  }

  private static Config defaultConfig() {
    Injector injector =
        new Injector.Builder().bind(Properties.class, System.getProperties()).build();
    for (Configurer<?> configurer : injector.getInstance(Configurer[].class)) {
      if (configurer.getConfigClass().equals(Config.class)) {
        return (Config) configurer.defaultConfig();
      }
    }
    return null;
  }
}
