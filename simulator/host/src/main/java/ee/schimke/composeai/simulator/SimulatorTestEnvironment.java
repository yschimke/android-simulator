package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.media.HostCodecs;
import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.inject.Inject;
import javax.inject.Named;
import org.robolectric.android.internal.AndroidTestEnvironment;
import org.robolectric.android.internal.RoboMonitoringInstrumentation;
import org.robolectric.internal.ShadowProvider;
import org.robolectric.pluginapi.Sdk;
import org.robolectric.pluginapi.TestEnvironmentLifecyclePlugin;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowBluetoothAdapter;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.shadows.ShadowEnvironment;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * Robolectric's test environment with the one step it leaves out for an APK: on a device the
 * process creates the manifest's content providers after {@code Application.attachBaseContext()}
 * and before {@code Application.onCreate()}. {@code androidx.startup}'s {@code
 * InitializationProvider} runs initializers there — WorkManager's among them — and an {@code
 * onCreate()} that uses them fails without it (Now in Android does). Loaded inside the sandbox via
 * {@link SimulatorSandbox}.
 */
public class SimulatorTestEnvironment extends AndroidTestEnvironment {

  @Inject
  public SimulatorTestEnvironment(
      @Named("runtimeSdk") Sdk runtimeSdk,
      @Named("compileSdk") Sdk compileSdk,
      ShadowProvider[] shadowProviders,
      TestEnvironmentLifecyclePlugin[] lifecyclePlugins) {
    super(runtimeSdk, compileSdk, shadowProviders, lifecyclePlugins);
  }

  @Override
  protected Instrumentation pickInstrumentation() {
    return new ProvidersFirstInstrumentation();
  }

  /**
   * Robolectric's Bluetooth adapter starts in no state at all (0), which BLE libraries reject (Kable:
   * "Unsupported bluetooth state: 0"). A device's radio is on, with nothing in range; off when
   * launched in airplane mode ({@link NetworkModel#bluetoothAtStartup}).
   */
  static void bluetoothOn(Application app) {
    BluetoothManager manager = app.getSystemService(BluetoothManager.class);
    BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
    if (adapter == null) return;
    ShadowBluetoothAdapter shadow = Shadow.extract(adapter);
    int state = NetworkModel.bluetoothAtStartup(adapter.getState(), NetworkSim.get().model.airplane);
    shadow.setState(state);
    android.provider.Settings.Global.putInt(
        app.getContentResolver(),
        android.provider.Settings.Global.BLUETOOTH_ON,
        state == BluetoothAdapter.STATE_ON ? 1 : 0);
  }

  /**
   * Every Android device has a built-in speaker output device and a media stream volume.
   * Robolectric starts with no output devices in {@code AudioManager.getDevices(GET_DEVICES_OUTPUTS)};
   * seeding the speaker lets media apps inspect outputs and syncs {@link
   * ee.schimke.composeai.simulator.media.HostAudio}'s initial media volume.
   */
  static void audioDefaults(Application app) {
    if (!AudioMode.enabled()) return;
    android.media.AudioManager audio = app.getSystemService(android.media.AudioManager.class);
    if (audio == null) return;
    try {
      org.robolectric.shadows.ShadowAudioManager shadow = Shadow.extract(audio);
      android.media.AudioDeviceInfo[] existing =
          audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS);
      if (existing == null || existing.length == 0) {
        android.media.AudioDeviceInfo speaker =
            org.robolectric.shadows.AudioDeviceInfoBuilder.newBuilder()
                .setType(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                .build();
        shadow.addOutputDevice(speaker, false);
      }
      int max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
      int vol = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
      // Robolectric's ShadowAudioManager.AudioStream constructor calls setCurrentVolume(7) before
      // setMaxVolume(max), clamping the initial volume of every stream to 0. Seed a normal device
      // default (~67%, 10/15) so playback is audible out of the box.
      if (vol <= 0 && max > 0) {
        vol = Math.max(1, (max * 2) / 3);
        audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, vol, 0);
      }
      float gain = max <= 0 ? 1f : Math.max(0f, Math.min(1f, vol / (float) max));
      ee.schimke.composeai.simulator.media.HostAudio.get().setStreamVolumeGain(gain);
    } catch (RuntimeException e) {
      System.err.println("audio: cannot initialize default audio output: " + e);
    }
  }

  /**
   * A watch reports {@code android.hardware.type.watch}, which Robolectric leaves out whatever the
   * qualifiers say. Wear libraries branch on it: {@code RemoteActivityHelper} picks the watch's
   * path (a broadcast to the Wear OS app, no companion lookup), and apps check it to tell a watch
   * from a phone.
   */
  static void watchFeature(Application app) {
    int type = app.getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK;
    if (type != Configuration.UI_MODE_TYPE_WATCH) return;
    ShadowPackageManager shadow = Shadow.extract(app.getPackageManager());
    shadow.setSystemFeature(PackageManager.FEATURE_WATCH, true);
  }

  /**
   * The features a TV, car or XR headset reports, which Robolectric leaves out whatever the
   * qualifiers say: {@code android.software.leanback} and {@code android.hardware.type.television}
   * in the {@code television} UI mode (Android TV), {@code android.hardware.type.automotive} in the
   * {@code car} UI mode (Android Automotive OS; the Car App Library and apps branch on it), and on
   * an {@code xr} launch the features the Android XR emulator reports: the Jetpack XR APIs ({@code
   * android.software.xr.api.spatial}, {@code openxr}), which {@code
   * LocalSpatialConfiguration.hasXrSpatialFeature} reads to offer full space, and the headset's
   * input ({@code android.hardware.xr.input.controller}, {@code hand_tracking}, {@code
   * eye_tracking}). The emulator versions the APIs ({@code spatial=1}, {@code openxr=65537}, OpenXR
   * 1.1); Robolectric's features carry no version.
   */
  static void formFactorFeatures(Application app) {
    ShadowPackageManager shadow = Shadow.extract(app.getPackageManager());
    int type = app.getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK;
    if (type == Configuration.UI_MODE_TYPE_TELEVISION || FormFactor.current() == FormFactor.TV) {
      shadow.setSystemFeature(PackageManager.FEATURE_LEANBACK, true);
      shadow.setSystemFeature(PackageManager.FEATURE_TELEVISION, true);
    }
    if (type == Configuration.UI_MODE_TYPE_CAR || FormFactor.current() == FormFactor.CAR) {
      CarSystemServices.install(app);
    }
    if (FormFactor.current() == FormFactor.XR) {
      shadow.setSystemFeature("android.software.xr.api.spatial", true);
      shadow.setSystemFeature("android.software.xr.api.openxr", true);
      shadow.setSystemFeature("android.hardware.xr.input.controller", true);
      shadow.setSystemFeature("android.hardware.xr.input.hand_tracking", true);
      shadow.setSystemFeature("android.hardware.xr.input.eye_tracking", true);
    }
    if (FormFactor.current() == FormFactor.QUEST) {
      shadow.setSystemFeature("android.hardware.vr.headtracking", true);
      shadow.setSystemFeature("oculus.hardware.standalone_vr", true);
    }
  }

  /**
   * A phone, tablet or car screen takes several fingers, and says so: {@code
   * android.hardware.touchscreen.multitouch}, {@code .distinct} and {@code .jazzhand}, as an
   * emulator image reports them. Robolectric reports only {@code android.hardware.touchscreen}, and
   * libGDX reads {@code multitouch} for {@code Peripheral.MultitouchScreen}: games that offer touch
   * controls only on a multitouch screen (Pixel Wheels) otherwise fall back to a keyboard the
   * device does not have. A watch, TV, glasses or headset is left as it is.
   */
  static void multitouch(Application app) {
    int type = app.getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK;
    if (type == Configuration.UI_MODE_TYPE_WATCH || type == Configuration.UI_MODE_TYPE_TELEVISION) {
      return;
    }
    FormFactor form = FormFactor.current();
    if (form != FormFactor.PHONE && form != FormFactor.CAR) return;
    ShadowPackageManager shadow = Shadow.extract(app.getPackageManager());
    shadow.setSystemFeature(PackageManager.FEATURE_FAKETOUCH, true);
    shadow.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH, true);
    shadow.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_DISTINCT, true);
    shadow.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true);
  }

  /**
   * A device always has a keyboard chosen: {@code Settings.Secure.DEFAULT_INPUT_METHOD} and {@code
   * ENABLED_INPUT_METHODS} name it. Robolectric leaves both unset, and launchers that tune their
   * search field to the keyboard (KISS reads the default's id and lower-cases it) throw on the
   * null. The id is the AOSP keyboard's, as an emulator image has it; the keys are drawn by {@code
   * SoftKeyboard}.
   */
  static void inputMethod(Application app) {
    android.content.ContentResolver resolver = app.getContentResolver();
    String ime = "com.android.inputmethod.latin/.LatinIME";
    if (android.provider.Settings.Secure.getString(
            resolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
        == null) {
      android.provider.Settings.Secure.putString(
          resolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD, ime);
    }
    if (android.provider.Settings.Secure.getString(
            resolver, android.provider.Settings.Secure.ENABLED_INPUT_METHODS)
        == null) {
      android.provider.Settings.Secure.putString(
          resolver, android.provider.Settings.Secure.ENABLED_INPUT_METHODS, ime);
    }
  }

  /**
   * A device always has an {@code ANDROID_ID}: since Android 8 sixteen hex digits, one per app
   * signing key and user. Robolectric leaves it unset, and apps that use it as their device's id
   * (Home Assistant Companion's {@code provideDeviceId}) throw on the null. This one is the app's
   * package's, the same on every run.
   */
  static void androidId(Application app) {
    android.content.ContentResolver resolver = app.getContentResolver();
    if (android.provider.Settings.Secure.getString(
            resolver, android.provider.Settings.Secure.ANDROID_ID)
        != null) {
      return;
    }
    long hash = 1125899906842597L;
    for (char c : app.getPackageName().toCharArray()) hash = 31 * hash + c;
    android.provider.Settings.Secure.putString(
        resolver,
        android.provider.Settings.Secure.ANDROID_ID,
        String.format(java.util.Locale.ROOT, "%016x", hash));
  }

  /**
   * A device's panel has at least one display mode, its size at its refresh rate. Robolectric's
   * default display reports none, and apps that pick the highest refresh rate ({@code
   * getSupportedModes().maxOf { it.refreshRate }}, as Olauncher does) throw on the empty array.
   */
  static void displayModes(Application app) {
    android.view.Display display =
        app.getSystemService(android.hardware.display.DisplayManager.class)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY);
    if (display == null || display.getSupportedModes().length > 0) return;
    android.graphics.Point size = new android.graphics.Point();
    display.getRealSize(size);
    float rate = display.getRefreshRate() > 0 ? display.getRefreshRate() : 60f;
    try {
      java.lang.reflect.Method modeOf =
          org.robolectric.shadows.ShadowDisplayManager.class.getDeclaredMethod(
              "displayModeOf", int.class, int.class, int.class, float.class);
      modeOf.setAccessible(true);
      android.view.Display.Mode mode =
          (android.view.Display.Mode)
              modeOf.invoke(null, 1, Math.min(size.x, size.y), Math.max(size.x, size.y), rate);
      org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(
          android.view.Display.DEFAULT_DISPLAY, mode);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("display: cannot set the display's modes: " + e);
    }
  }

  /**
   * A device's primary shared volume is always among the user's external directories: {@code
   * Environment.isExternalStorageManager()} and {@code getExternalStorageDirectory} read the
   * first. Robolectric reports the directory but leaves the list empty unless a test adds one, so
   * {@code isExternalStorageManager()} throws {@code ArrayIndexOutOfBoundsException} (Kvaesitso
   * calls it at startup). After {@link DevicePeers#shareStorage}, which may move the volume.
   */
  @SuppressWarnings("unchecked")
  static void primaryVolume() {
    try {
      java.lang.reflect.Field field =
          org.robolectric.shadows.ShadowEnvironment.class.getDeclaredField("externalDirs");
      field.setAccessible(true);
      java.util.List<java.io.File> dirs = (java.util.List<java.io.File>) field.get(null);
      if (!dirs.isEmpty()) return;
      java.io.File root = android.os.Environment.getExternalStorageDirectory();
      if (root == null) return;
      root.mkdirs();
      dirs.add(root);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("storage: cannot list the primary volume: " + e);
    }
  }

  /**
   * The shared storage is mounted, as on a device. Robolectric reports {@code MEDIA_MOUNTED} for a
   * directory only under a root it was told is mounted, and none is by default, so {@code
   * Environment.getExternalStorageState(File)} answered {@code null} for the app's own external
   * directories: uiautomator 2.4 takes the first of {@code getExternalMediaDirs()} that is mounted
   * and failed to initialise without one ("Cannot get external storage because it's not
   * mounted"). After {@link #primaryVolume}.
   */
  static void externalStorageMounted(Application app) {
    try {
      ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED);
      java.util.List<java.io.File> roots = new java.util.ArrayList<>(DeviceStorage.sharedRoots());
      java.util.Collections.addAll(roots, app.getExternalMediaDirs());
      java.util.Collections.addAll(roots, app.getExternalFilesDirs(null));
      java.util.Collections.addAll(roots, app.getExternalCacheDirs());
      for (java.io.File root : roots) {
        if (root == null) continue;
        root.mkdirs();
        ShadowEnvironment.setExternalStorageState(root, android.os.Environment.MEDIA_MOUNTED);
      }
    } catch (RuntimeException e) {
      System.err.println("storage: cannot mount the shared storage: " + e);
    }
  }

  /**
   * The device's user is running and unlocked, as {@code isUserUnlocked()} already reports.
   * Robolectric's {@code isUserUnlocked(UserHandle)} reads a per-user state it leaves unset, so
   * for the same user it answers locked; Kvaesitso then loads no apps for it.
   */
  static void userUnlocked(Application app) {
    android.os.UserManager users = app.getSystemService(android.os.UserManager.class);
    if (users == null) return;
    org.robolectric.shadows.ShadowUserManager shadow = Shadow.extract(users);
    shadow.setUserState(
        android.os.Process.myUserHandle(),
        org.robolectric.shadows.ShadowUserManager.UserState.STATE_RUNNING_UNLOCKED);
  }

  static final String FINGERPRINT_PROPERTY = "composeai.simulator.fingerprint";
  static final String MODEL_PROPERTY = "composeai.simulator.model";

  /**
   * {@code Build.FINGERPRINT} from {@code launch --fingerprint}. Robolectric's is {@code
   * robolectric}, and apps compare against it to skip real work in tests and previews: MeshCore's
   * watch then uses canned preview data instead of its phone.
   */
  /**
   * {@code Build.SUPPORTED_ABIS} otherwise stays Robolectric's {@code armeabi-v7a} only, which
   * misleads libraries that pick a {@code .so} from that list (#6342). The host ABI comes first.
   */
  static void hostAbis() {
    ShadowBuild.setSupportedAbis(new String[] {hostAbi(), "armeabi-v7a"});
  }

  /**
   * {@code android.os.Trace} never throws on a device, whatever the app does with it. Robolectric's
   * throws when an async section starts twice, or a section ends that never began, to catch a
   * test's mistakes: Horologist's network listener begins a section per connection, so an OkHttp
   * retry on a fresh connection threw, OkHttp 5 cancelled the call, and Coil 2 waited for it
   * forever (the media sample's tile stayed on "Loading"). As on a device, the call goes on; the
   * misuse is only logged.
   */
  static void lenientTracing() {
    org.robolectric.shadows.ShadowTrace.doNotUseSetCrashOnIncorrectUsage(false);
  }

  static String hostAbi() {
    String arch = System.getProperty("os.arch", "");
    if ("aarch64".equals(arch) || "arm64".equals(arch)) return "arm64-v8a";
    if (arch.contains("64")) return "x86_64";
    if (arch.contains("86")) return "x86";
    return "arm64-v8a";
  }

  /**
   * {@code ApplicationInfo.nativeLibraryDir} is null for an APK loaded this way. SoLoader and
   * ReLinker look their libraries up by that path; give them a real directory. On the bionic route
   * it holds the APK's own libraries, as a device's does: links to the readied copies ({@link
   * SoLoaderHost#BIONIC_DIR}), which the dynamic linker takes as the ones already loaded. Unity's
   * {@code libmain.so} opens {@code libunity.so} there by its full path. So it does with the ELF
   * loader ({@link ElfLibraries}).
   */
  static void nativeLibraryDir(Application app) {
    if (app.getApplicationInfo().nativeLibraryDir != null
        && !app.getApplicationInfo().nativeLibraryDir.isEmpty()) {
      return;
    }
    File parent =
        app.getApplicationInfo().dataDir != null
            ? new File(app.getApplicationInfo().dataDir)
            : app.getFilesDir().getParentFile();
    if (parent == null) return;
    File lib = new File(parent, "lib");
    lib.mkdirs();
    app.getApplicationInfo().nativeLibraryDir = lib.getAbsolutePath();
    SoLoaderHost.linkBionicLibraries(lib, System.getProperty(SoLoaderHost.BIONIC_DIR, ""));
    File elf = ElfLibraries.libraryDir();
    if (elf != null) SoLoaderHost.linkBionicLibraries(lib, elf.getPath());
  }

  /** In a launch with the ELF loader, SoLoader's loads go through it as the app's own do. */
  static void soLoader() {
    if (ElfLibraries.active()) SoLoaderHost.elfLoader(ElfLibraries::loadLibrary);
  }

  /**
   * Ensures {@code <dataDir>/shared_prefs} exists before {@code Application.onCreate()} installs
   * {@code StrictMode}; otherwise first-time {@code ContextImpl.getPreferencesDir()} calls {@code
   * Os.mkdir} and triggers {@code DiskWriteViolation}.
   */
  static void sharedPrefsDir(Application app) {
    File dataDir = app.getDataDir();
    if (dataDir == null) return;
    File prefsDir = new File(dataDir, "shared_prefs");
    if (!prefsDir.isDirectory()) prefsDir.mkdirs();
  }

  static void fingerprint() {
    String value = System.getProperty(FINGERPRINT_PROPERTY);
    if (value != null && !value.isEmpty()) ShadowBuild.setFingerprint(value);
    String model = System.getProperty(MODEL_PROPERTY);
    if (model != null && !model.isEmpty()) ShadowBuild.setModel(model);
  }

  /**
   * In a paired launch, {@code Build.DEVICE} and {@code Build.MODEL} name this node ({@code
   * phone-sim}, "Simulated Phone") rather than Robolectric's {@code robolectric}, so an app that
   * labels what it sends with the device it runs on tells the two apart, as Horologist's Data
   * Layer sample does with {@code Build.DEVICE}. {@code Build.FINGERPRINT} stays {@code
   * --fingerprint}'s, and an explicit {@code --model} keeps {@code Build.MODEL}.
   */
  static void pairedDevice() {
    if (!DataLayerLink.enabled()) return;
    String node = System.getProperty(DataLayerLink.NODE_PROPERTY);
    String name = System.getProperty(DataLayerLink.NAME_PROPERTY);
    if (node != null && !node.isEmpty()) ShadowBuild.setDevice(node);
    // An explicit --model wins over the paired node's display name.
    String model = System.getProperty(MODEL_PROPERTY);
    if (name != null && !name.isEmpty() && (model == null || model.isEmpty())) {
      ShadowBuild.setModel(name);
    }
  }

  /** Installs the providers immediately before the application's {@code onCreate()}. */
  public static class ProvidersFirstInstrumentation extends RoboMonitoringInstrumentation {

    // The simulator's main thread loops the main looper itself (PAUSED mode, driven in real time),
    // and Robolectric lets no other thread idle it. An instrumentation test (`--instrument`) calls
    // these from its own thread, as on a device: each is handed to the main thread and waited for,
    // which a device's instrumentation does too.

    private volatile Context testContext;

    // The simulator's own activities (the home screen, the stand-in for an app with nothing
    // started) are the system's: a device's launcher runs in another process, where androidx.test's
    // activity monitor never sees it. Their lifecycle goes through the framework's Instrumentation
    // without the monitor's signals, so Back from the app's last activity leaves no activity
    // resumed (Espresso's NoActivityResumedException), and a test's ActivityScenario never finds
    // the home screen.

    private static boolean systemActivity(android.app.Activity activity) {
      if (!InstrumentationRun.enabled()) return false;
      return activity.getClass().getName().startsWith(SimulatorTestEnvironment.class.getPackageName() + ".");
    }

    /**
     * What the framework's {@code Instrumentation.callActivityOn*} does, without the monitor's
     * signal: a {@code findSpecial} call to it would land in Robolectric's monitoring override
     * all the same (a super call resolves from the direct superclass), so the activity's own
     * lifecycle methods are called, as {@code Instrumentation}'s are.
     */
    private static void unmonitored(String stage, android.app.Activity activity, android.os.Bundle state) {
      switch (stage) {
        case "create" ->
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(
                android.app.Activity.class,
                activity,
                "performCreate",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.os.Bundle.class, state));
        case "start" -> org.robolectric.util.ReflectionHelpers.callInstanceMethod(android.app.Activity.class, activity, "onStart");
        case "restart" ->
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(android.app.Activity.class, activity, "onRestart");
        case "resume" -> {
          org.robolectric.util.ReflectionHelpers.setField(android.app.Activity.class, activity, "mResumed", true);
          org.robolectric.util.ReflectionHelpers.callInstanceMethod(android.app.Activity.class, activity, "onResume");
        }
        case "pause" ->
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(android.app.Activity.class, activity, "performPause");
        case "stop" -> org.robolectric.util.ReflectionHelpers.callInstanceMethod(android.app.Activity.class, activity, "onStop");
        case "destroy" ->
            org.robolectric.util.ReflectionHelpers.callInstanceMethod(
                android.app.Activity.class, activity, "performDestroy");
        default -> throw new IllegalArgumentException(stage);
      }
    }

    @Override
    public void callActivityOnCreate(android.app.Activity activity, android.os.Bundle state) {
      if (systemActivity(activity)) {
        unmonitored("create", activity, state);
      } else {
        super.callActivityOnCreate(activity, state);
      }
    }

    @Override
    public void callActivityOnStart(android.app.Activity activity) {
      if (systemActivity(activity)) {
        unmonitored("start", activity, null);
      } else {
        super.callActivityOnStart(activity);
      }
    }

    @Override
    public void callActivityOnRestart(android.app.Activity activity) {
      if (systemActivity(activity)) {
        unmonitored("restart", activity, null);
      } else {
        super.callActivityOnRestart(activity);
      }
    }

    @Override
    public void callActivityOnResume(android.app.Activity activity) {
      if (systemActivity(activity)) {
        unmonitored("resume", activity, null);
      } else {
        super.callActivityOnResume(activity);
      }
    }

    @Override
    public void callActivityOnPause(android.app.Activity activity) {
      if (systemActivity(activity)) {
        unmonitored("pause", activity, null);
      } else {
        super.callActivityOnPause(activity);
      }
    }

    @Override
    public void callActivityOnStop(android.app.Activity activity) {
      if (systemActivity(activity)) {
        unmonitored("stop", activity, null);
      } else {
        super.callActivityOnStop(activity);
      }
    }

    @Override
    public void callActivityOnDestroy(android.app.Activity activity) {
      if (systemActivity(activity)) {
        unmonitored("destroy", activity, null);
      } else {
        super.callActivityOnDestroy(activity);
      }
    }

    /**
     * The test APK's context under {@code --instrument} ({@link TestApkContext}), else the app's,
     * as Robolectric answers.
     */
    @Override
    public Context getContext() {
      String apk = System.getProperty(InstrumentationRun.APK_PROPERTY);
      if (apk == null || apk.isEmpty()) return super.getContext();
      Context context = testContext;
      if (context == null) {
        synchronized (this) {
          if (testContext == null) {
            Context created = TestApkContext.create(super.getTargetContext(), apk);
            testContext = created != null ? created : super.getContext();
          }
          context = testContext;
        }
      }
      return context;
    }

    @Override
    public void waitForIdleSync() {
      if (onMainThread()) super.waitForIdleSync();
      else onMainAndWait(() -> ProvidersFirstInstrumentation.super.waitForIdleSync());
    }

    @Override
    public void runOnMainSync(Runnable runnable) {
      if (onMainThread()) super.runOnMainSync(runnable);
      else onMainAndWait(() -> ProvidersFirstInstrumentation.super.runOnMainSync(runnable));
    }

    @Override
    public Activity startActivitySync(Intent intent) {
      if (onMainThread()) return super.startActivitySync(intent);
      return startAndAwaitResumed(intent, null);
    }

    @Override
    public Activity startActivitySync(Intent intent, Bundle options) {
      if (onMainThread()) return super.startActivitySync(intent);
      return startAndAwaitResumed(intent, options);
    }

    /**
     * A device's {@code startActivitySync}: the start goes through the system (here {@link
     * Navigator}, which drains {@code startActivity} on the main thread), and the caller waits for
     * the activity to resume and the main thread to go idle. androidx.test's {@code
     * ActivityScenario} starts every activity this way.
     */
    private Activity startAndAwaitResumed(Intent intent, Bundle options) {
      Intent start = new Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      ComponentName wanted = start.getComponent();
      Application app = (Application) getTargetContext().getApplicationContext();
      CountDownLatch resumed = new CountDownLatch(1);
      Activity[] found = new Activity[1];
      Application.ActivityLifecycleCallbacks callbacks =
          new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityResumed(Activity activity) {
              if (found[0] != null) return;
              if (wanted != null
                  && !wanted.getClassName().equals(activity.getComponentName().getClassName())) {
                return;
              }
              found[0] = activity;
              resumed.countDown();
            }

            @Override
            public void onActivityCreated(Activity activity, Bundle state) {}

            @Override
            public void onActivityStarted(Activity activity) {}

            @Override
            public void onActivityPaused(Activity activity) {}

            @Override
            public void onActivityStopped(Activity activity) {}

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle state) {}

            @Override
            public void onActivityDestroyed(Activity activity) {}
          };
      onMainAndWait(
          () -> {
            app.registerActivityLifecycleCallbacks(callbacks);
            app.startActivity(start, options);
          });
      try {
        if (!resumed.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
          throw new IllegalStateException(
              "activity " + wanted + " did not resume within " + START_TIMEOUT_SECONDS + " s");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted starting " + wanted, e);
      } finally {
        onMainAndWait(() -> app.unregisterActivityLifecycleCallbacks(callbacks));
      }
      waitForIdleSync();
      return found[0];
    }

    private static final long START_TIMEOUT_SECONDS = 45;

    private static boolean onMainThread() {
      return Looper.myLooper() == Looper.getMainLooper();
    }

    /** Runs [task] on the main thread and waits, rethrowing what it threw here. */
    private static void onMainAndWait(Runnable task) {
      CountDownLatch done = new CountDownLatch(1);
      Throwable[] thrown = new Throwable[1];
      new Handler(Looper.getMainLooper())
          .post(
              () -> {
                try {
                  task.run();
                } catch (Throwable t) {
                  thrown[0] = t;
                } finally {
                  done.countDown();
                }
              });
      try {
        done.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted waiting for the main thread", e);
      }
      if (thrown[0] instanceof RuntimeException e) throw e;
      if (thrown[0] instanceof Error e) throw e;
      if (thrown[0] != null) throw new RuntimeException(thrown[0]);
    }
    @Override
    public void callApplicationOnCreate(Application app) {
      if (StandbyWarmup.isRunning()) {
        // Framework-only warmup before any APK is bound: never cache DataLayer, WearCompanion,
        // SimulatorPluginHost, or session state against the empty warmup manifest.
        super.callApplicationOnCreate(app);
        return;
      }
      // The simulated monotonic clock level with the host's, before the app's providers and
      // onCreate: its native code reads the host's, and on a device both are one (MonotonicClock).
      MonotonicClock.alignWithHost();
      // A manifest parsed from an APK leaves the process name unset, where a device defaults it
      // to the package. WorkManager compares the two to decide it runs in the app's main process,
      // and otherwise schedules nothing in-process (Robolectric's JobScheduler never runs a job).
      if (app.getApplicationInfo().processName == null) {
        app.getApplicationInfo().processName = app.getPackageName();
      }
      // Patch targetSdkVersion and predictive-back opt-in/opt-out flags before Alarms.grantExact,
      // AppSettings, manifest ContentProviders, and Application.onCreate() run, so API-gated
      // checks see the APK's real targetSdkVersion rather than Robolectric's default 23.
      Permissions.applyTargetSdk(app);
      BackOptIn.apply(app);
      hostAbis();
      lenientTracing();
      // Composables' names, for the Compose tree, from the app's first composition on.
      ComposeTree.collectSourceInformation(app.getClassLoader());
      nativeLibraryDir(app);
      soLoader();
      // Which of the app's processes this is, and their shared data directory, before a file opens.
      AppProcesses.install(app);
      // Its services in its other processes, and other apps', from its onCreate on.
      DeviceServices.install(app);
      Logcat.install();
      // The run's error report: an app that fails in its onCreate or a provider is reported too.
      AppErrors.install();
      // The device's /sdcard, shared with its other apps (--app), before anything opens a file.
      DevicePeers.shareStorage();
      // The storage service (mount): its volumes, before the app's first StorageManager.
      DeviceStorage.install(app);
      primaryVolume();
      externalStorageMounted(app);
      // A restarted or updated simulator's data, before anything opens a file.
      // --screen-lock: before the app or a restore's backup agent asks the keyguard.
      if (Boolean.getBoolean("composeai.simulator.screenLock")) {
        org.robolectric.shadows.ShadowKeyguardManager keyguard =
            org.robolectric.shadow.api.Shadow.extract(
                app.getSystemService(android.app.KeyguardManager.class));
        keyguard.setIsDeviceSecure(true);
        keyguard.setIsKeyguardSecure(true);
      }
      // The app's default process restores its data; its other processes share that directory.
      int restored = AppProcesses.isMain() ? AppFiles.restore(app) : 0;
      if (restored > 0) System.setProperty(Startup.RESTORED_PROPERTY, Integer.toString(restored));
      sharedPrefsDir(app);
      DeviceClock.installEarly(app);
      NetworkSim.connect(app);
      // The app's network security config: cleartext HTTP it does not permit is refused.
      NetworkSecurity.install(app);
      ee.schimke.composeai.simulator.inspect.HttpInspector.install();
      Permissions.grantInstallTime(app);
      // A restart's snapshot: the runtime grants the app had, as a reinstall keeps them.
      if (AppProcesses.isMain()) Permissions.restoreGrants(app);
      // Another of the app's processes: the runtime grants its default process made, one uid's.
      AppProcesses.applySharedPermissions(app);
      bluetoothOn(app);
      audioDefaults(app);
      watchFeature(app);
      formFactorFeatures(app);
      multitouch(app);
      inputMethod(app);
      androidId(app);
      displayModes(app);
      userUnlocked(app);
      // As on a device: unbindService does not call onServiceDisconnected. Robolectric's default
      // does, and a connection that unbinds in onServiceDisconnected (androidx.wear's
      // BridgingManager) then loops forever.
      ShadowApplication shadowApp = Shadow.extract(app);
      shadowApp.setUnbindServiceCallsOnServiceDisconnected(false);
      fingerprint();
      pairedDevice();
      PlayServicesPackages.sync(app);
      // AndroidKeyStore, which encrypted preferences open at startup, and voice input's activity.
      AndroidKeyStoreProvider.install();
      // Password-based encryption from Bouncy Castle, as on a device, not SunJCE (8-byte salts only).
      AndroidPbeProvider.install();
      SystemPrompts.install(app);
      // The system's Credential Manager UI, which credential providers look up.
      CredentialProviders.install(app);
      Alarms.grantExact(app);
      // The app's signing certificates, from its APK, as an app checking its own signature reads.
      PackageSignatures.installApp(app);
      // The other apps of the device (--install): their manifests, here; their code, elsewhere.
      DevicePeers.install(app);
      // The app's settings: full-screen intents as its manifest asks, then a restart's, over the
      // install-time exact-alarm grant above. After the device's uids, as app ops are kept by uid.
      AppSettings.install(app);
      // Another of the app's processes: the settings its default process holds, one package's.
      AppProcesses.applySharedAppSettings(app);
      // The device's home app (--home) holds the HOME role.
      DeviceHome.install(app);
      // Watch Face Format resource APKs hosted by DeclarativeWatchFaceRuntime (--dwf-runtime).
      WffWatchFaces.install(app);
      // ...and their content providers, each call forwarded to the app that owns it.
      DeviceProviders.install(app);
      // The documents and photo pickers, camera, share sheet and browser an intent can reach.
      SystemApps.install(app);
      DocumentsStore.install(app);
      MediaStoreProvider.install(app);
      CalendarProvider.install(app);
      SmsProvider.install(app);
      VirtualCamera.install(app);
      seedSystemPackages(app);
      WearPlatformServices.install(app);
      Navigator.registerBindableServices(app);
      // The host's audio codecs (ffmpeg), in MediaCodecList before the app looks.
      HostCodecs.install();
      // DataLayer names Play services types: an app (or a bundled system app like
      // com.android.settings) may not have them on its classpath. Paired or not, an app that has
      // them gets a node: alone, a watch's or a companion phone's has no peers, and a phone
      // without a Wear OS companion app fails every Wearable call (WearCompanionApp).
      boolean dataLayer = false;
      if (SystemImageProfile.current()
          .supports(SystemImageProfile.Capability.GMS, android.os.Build.VERSION.SDK_INT)) {
        try {
          DataLayer.start(app);
          dataLayer = true;
        } catch (LinkageError e) {
          // The app has no play-services-wearable / play-services-base.
        }
      }
      if (!dataLayer && DataLayerLink.enabled()) {
        // The device is paired all the same, and its network (a watch's Bluetooth through its
        // phone) still is.
        NetworkBeacon.start(app);
      }
      if (!dataLayer
          && (app.getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK)
              == Configuration.UI_MODE_TYPE_WATCH) {
        // A watch still has the Wear OS app's services; with a node, DataLayer registers them.
        try {
          WearCompanion.install(app, null);
        } catch (LinkageError e) {
          // The app has no wear-phone-interactions.
        }
      }
      // Default location (Mountain View, matching Android Emulator, or --location), before plugins'
      // launch-state baselines, privacy canaries, providers and Application.onCreate().
      SimulatorLocations.reset();
      DeviceState.seedDefaultLocation(app);
      // Early plugin initialization (Play Billing binder, Block Store, Restore Credentials,
      // Google account state, GMS Location, and any app plugins) before backup restore agents and
      // providers.
      SimulatorPluginHost pluginHost =
          SimulatorPluginHost.initialize(
              SystemImageProfile.current(), android.os.Build.VERSION.SDK_INT);
      SystemWork.run(
          () -> {
            pluginHost.onBeforeProviders(app);
            return null;
          });
      // The leak detector watches the activities the app destroys (cheap: a weak reference each);
      // --strict-mode's policies, before the app's providers and onCreate, as a debug build's.
      ee.schimke.composeai.simulator.leaks.LeakDetector.install(app);
      StrictModeWatch.install();
      // Privacy audit canaries and hooks, before app providers and Application.onCreate().
      ee.schimke.composeai.simulator.privacy.PrivacyAudit.installBeforeProviders(app);
      // Restored from a backup set: the backup agent's onRestoreFinished, as a restored phone's
      // backup manager calls it, with the keystore and the app's signatures in place.
      AppFiles.runRestoreAgent(app);
      Startup.mark(Startup.PROVIDERS);
      Providers.installBeforeOnCreate(app);
      // Post-provider, pre-Application.onCreate plugin hooks (for example, wiring Firebase
      // emulators right after FirebaseInitProvider so useEmulator() runs before app code).
      SystemWork.run(
          () -> {
            pluginHost.onBeforeApplicationCreate(app);
            return null;
          });
      super.callApplicationOnCreate(app);
      Startup.mark(Startup.APPLICATION);
    }

    private static void seedSystemPackages(Application app) {
      org.robolectric.shadows.ShadowPackageManager pm = Shadow.extract(app.getPackageManager());
      String[] systemPackages = {"android", "com.android.shell", "com.android.settings"};
      for (String pkg : systemPackages) {
        try {
          app.getPackageManager().getPackageInfo(pkg, 0);
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
          android.content.pm.PackageInfo pi = new android.content.pm.PackageInfo();
          pi.packageName = pkg;
          android.content.pm.ApplicationInfo ai = new android.content.pm.ApplicationInfo();
          ai.packageName = pkg;
          ai.flags = android.content.pm.ApplicationInfo.FLAG_SYSTEM;
          pi.applicationInfo = ai;
          pm.installPackage(pi);
        }
        // Signed with the platform key on a device.
        PackageSignatures.installPlatform(app, pkg);
      }
    }
  }
}
