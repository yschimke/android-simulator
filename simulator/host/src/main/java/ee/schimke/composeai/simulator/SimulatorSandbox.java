package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.shadows.ShadowDisplayControlLock;
import ee.schimke.composeai.simulator.shadows.ShadowDisplayOffloadManager;
import ee.schimke.composeai.simulator.shadows.ShadowReactSystemClock;
import ee.schimke.composeai.simulator.shadows.ShadowSoLoader;
import ee.schimke.composeai.simulator.shadows.gms.ShadowGoogleApiAvailability;
import ee.schimke.composeai.simulator.shadows.gms.ShadowGooglePlayServicesUtilLight;
import ee.schimke.composeai.simulator.shadows.ShadowLocalStorage;
import ee.schimke.composeai.simulator.shadows.ShadowPlatformStorage;
import ee.schimke.composeai.simulator.shadows.ShadowWearHapticFeedbackConstants;
import ee.schimke.composeai.simulator.shadows.gms.ShadowWearable;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowActivityClient;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowAlarmManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowAppFunctionManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowAppWidgetHostView;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowAppWidgetHost;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowAppWidgetManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowLauncherApps;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowBluetoothGatt;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowCompanionDeviceManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowConnectivityManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowDnsResolver;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowContentResolver;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowWindowInsets;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowContextImpl;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowCredentialManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowJobScheduler;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowPackageManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowRemoteViewsAdapter;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowResources;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowResultReceiver;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowNotificationManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowSettings;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowEGL14;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowSurface;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowSurfaceTexture;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowSurfaceView;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowTextureView;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowTelephonyManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowTextToSpeech;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowStorageManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowWifiManager;
import com.google.common.collect.ImmutableList;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import org.robolectric.android.AndroidSdkShadowMatcher;
import org.robolectric.annotation.ResourcesMode;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.interceptors.AndroidInterceptors;
import org.robolectric.internal.AndroidSandbox;
import org.robolectric.internal.SandboxManager;
import org.robolectric.internal.bytecode.ClassHandler;
import org.robolectric.internal.bytecode.ClassHandlerBuilder;
import org.robolectric.internal.bytecode.InstrumentationConfiguration;
import org.robolectric.internal.bytecode.Interceptors;
import org.robolectric.internal.bytecode.MethodRef;
import org.robolectric.internal.bytecode.ShadowMap;
import org.robolectric.internal.bytecode.ShadowProviders;
import org.robolectric.pluginapi.Sdk;
import org.robolectric.pluginapi.SdkProvider;
import org.robolectric.simulator.SimulatorClassLoader.JarCollection;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;
import org.robolectric.util.inject.Injector;

/**
 * The simulator's sandbox: Robolectric 4.17's {@code org.robolectric.simulator.SandboxBuilder}
 * (Apache-2.0), with one binding added — {@link SimulatorTestEnvironment} as the test
 * environment, so the manifest's content providers are created before {@code
 * Application.onCreate()} as on a device. Upstream's builder offers no way to bind it; keep the
 * rest in step with the Robolectric pin.
 */
public final class SimulatorSandbox {

  /**
   * The shadows of {@code --webview [mode]}: the framework's WebView with a provider of the
   * simulator's, its cookies and default user agent; none for {@code none}, which keeps
   * Robolectric's WebView, so nothing starts a Chromium.
   */
  static List<String> webViewShadows(String mode) {
    if (!WebViewMode.enabled(mode)) return List.of();
    return List.of(
        "ee.schimke.composeai.simulator.shadows.SimulatorShadowWebView",
        "ee.schimke.composeai.simulator.shadows.SimulatorShadowCookieManager",
        "ee.schimke.composeai.simulator.shadows.SimulatorShadowWebSettings");
  }

  static AndroidSandbox build(List<Path> extraJars, int sdkVersion) {
    JarCollection jarCollection = new JarCollection(extraJars);
    URLClassLoader classLoader =
        new URLClassLoader(jarCollection.getUrls(), SimulatorSandbox.class.getClassLoader());
    Injector injector =
        new Injector.Builder(classLoader)
            .bind(Properties.class, System.getProperties())
            .bind(JarCollection.class, jarCollection)
            .bind(
                AndroidSandbox.TestEnvironmentSpec.class,
                new AndroidSandbox.TestEnvironmentSpec(SimulatorTestEnvironment.class))
            .build();

    Sdk chosenSdk = null;
    for (Sdk sdk : injector.getInstance(SdkProvider.class).getSdks()) {
      if (sdk.getApiLevel() == sdkVersion) chosenSdk = sdk;
    }
    if (chosenSdk == null) {
      throw new IllegalArgumentException("Robolectric has no Android SDK " + sdkVersion);
    }

    Interceptors interceptors =
        new Interceptors(WallTimeInterceptor.wrap(AndroidInterceptors.all()));
    SandboxManager.SandboxBuilder sandboxBuilder =
        injector.getInstance(SandboxManager.SandboxBuilder.class);
    SystemImageProfile imageProfile = SystemImageProfile.current();
    int apiLevel = chosenSdk.getApiLevel();
    ee.schimke.composeai.simulator.plugin.PluginEnvironment pluginEnv =
        SimulatorPlugins.environment(imageProfile, apiLevel);
    SimulatorPlugins.SandboxContributions pluginContributions =
        SimulatorPlugins.collectSandbox(
            SimulatorPlugins.discover(classLoader, pluginEnv), pluginEnv);
    AndroidSandbox androidSandbox =
        sandboxBuilder.build(
            instrumentationConfiguration(interceptors, imageProfile, apiLevel, pluginContributions),
            chosenSdk,
            chosenSdk,
            ResourcesMode.Mode.BINARY,
            SQLiteMode.Mode.NATIVE);

    ShadowProviders shadowProviders = injector.getInstance(ShadowProviders.class);
    ClassHandlerBuilder classHandlerBuilder = injector.getInstance(ClassHandlerBuilder.class);
    ShadowMap.Builder shadows =
        shadowProviders
            .getBaseShadowMap()
            .newBuilder()
            .addShadowClasses(
                SimulatorShadowContextImpl.class,
                SimulatorShadowPackageManager.class,
                SimulatorShadowConnectivityManager.class,
                SimulatorShadowDnsResolver.class,
                SimulatorShadowWifiManager.class,
                SimulatorShadowTelephonyManager.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowLocationManager.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowGeocoder.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowSensorManager.class,
                SimulatorShadowBluetoothGatt.class,
                // UsbManager.requestPermission as the system's permission dialog (UsbSim).
                ee.schimke.composeai.simulator.shadows.SimulatorShadowUsbManager.class,
                // RFCOMM sockets that reach a device the test plays (BluetoothSim).
                ee.schimke.composeai.simulator.shadows.SimulatorShadowBluetoothDevice.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowBluetoothSocket.class,
                // closeProfileProxy releases the caller's handle, not the A2DP/HEADSET service.
                ee.schimke.composeai.simulator.shadows.SimulatorShadowBluetoothAdapter.class,
                SimulatorShadowResultReceiver.class,
                SimulatorShadowActivityClient.class,
                SimulatorShadowAppWidgetManager.class,
                SimulatorShadowAppWidgetHost.class,
                SimulatorShadowAppWidgetHostView.class,
                // LauncherApps from the package manager: a launcher APK lists and opens apps.
                SimulatorShadowLauncherApps.class,
                // No character for a key held with Ctrl, Alt or Meta, so shortcuts are shortcuts.
                ee.schimke.composeai.simulator.shadows.SimulatorShadowKeyCharacterMap.class,
                // SurfaceView with a surface its app can draw into, shown on screen.
                SimulatorShadowSurfaceView.class,
                // A biometric prompt's CryptoObject back with its success (Aegis's unlock).
                ee.schimke.composeai.simulator.shadows.SimulatorShadowBiometricPrompt.class,
                // AsyncQueryHandler's results later, from its worker thread, as on a device.
                ee.schimke.composeai.simulator.shadows.SimulatorShadowAsyncQueryHandler.class,
                // strerror's messages (Os.strerror, ErrnoException): a native Robolectric nulls.
                ee.schimke.composeai.simulator.shadows.SimulatorShadowLinux.class,
                // Text messages sent: their sent and delivery intents told (SmsMessages).
                ee.schimke.composeai.simulator.shadows.SimulatorShadowSmsManager.class,
                // The phone's cameras (VirtualCamera): capture sessions filled with frames,
                // ImageReaders that take them without a native buffer, and the old camera API.
                ee.schimke.composeai.simulator.shadows.SimulatorShadowCameraCaptureSessionImpl.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowCamera.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowImageReader.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowImageReaderSurfaceImage.class,
                // android.text.format.Time with java.time's zones: the platform has no tzdata.
                ee.schimke.composeai.simulator.shadows.SimulatorShadowTimeCalculator.class,
                // TextureView with a texture its app can draw into (Rive's Canvas renderer), and
                // the Surface a texture makes.
                SimulatorShadowTextureView.class,
                SimulatorShadowSurface.class,
                // A vector drawable drawn into a display list as its pixels: it draws natively,
                // past the recording canvas's draw methods.
                ee.schimke.composeai.simulator.shadows.SimulatorShadowVectorDrawable.class,
                // EGL14 whose tokens a host build's native OpenGL ES renders for (Rive's Compose API).
                SimulatorShadowEGL14.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowEGLImpl.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowGLSurfaceView.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowGLES20.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowGLES30.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowGLImpl.class,
                SimulatorShadowSurfaceTexture.class,
                SimulatorShadowRemoteViewsAdapter.class,
                SimulatorShadowCompanionDeviceManager.class,
                SimulatorShadowTextToSpeech.class,
                SimulatorShadowAlarmManager.class,
                SimulatorShadowJobScheduler.class,
                // canUseFullScreenIntent from the app's settings (AppSettings).
                SimulatorShadowNotificationManager.class,
                // Debug.dumpHprofData writes the JVM's heap dump (LeakCanary's).
                ee.schimke.composeai.simulator.shadows.SimulatorShadowDebug.class,
                // The volume list from the device's storage service (DeviceStorage).
                SimulatorShadowStorageManager.class,
                // The services an empty proxy answers, recorded as they are handed out.
                ee.schimke.composeai.simulator.shadows.SimulatorShadowServiceManager.class,
                // No managed configuration reads as an empty bundle, not null.
                ee.schimke.composeai.simulator.shadows.SimulatorShadowRestrictionsManager.class,
                // Content changes tell the device's other apps (DeviceProviders).
                SimulatorShadowContentResolver.class,
                // No contrast scrim under gesture navigation, as a device's window manager says.
                SimulatorShadowWindowInsets.class,
                // The display cutout in every window's insets (DisplayCutouts).
                ee.schimke.composeai.simulator.shadows.SimulatorShadowInsetsState.class,
                // The device's settings, shared by its apps (DeviceSettings).
                SimulatorShadowSettings.SimulatorShadowSystem.class,
                SimulatorShadowSettings.SimulatorShadowSecure.class,
                SimulatorShadowSettings.SimulatorShadowGlobal.class,
                // Play services' availability checks (reports SERVICE_MISSING on AOSP profiles).
                ShadowGooglePlayServicesUtilLight.class,
                ShadowGoogleApiAvailability.class,
                // androidx.appsearch's storages, in memory (AppSearchSessions).
                ShadowLocalStorage.class,
                // Cross-app App Functions calls, over the device bus of --install.
                SimulatorShadowAppFunctionManager.class,
                ShadowPlatformStorage.class,
                // Optional Wear SDK APIs are signature-only Android library classes bundled by
                // Wear apps, not android.jar. The simulator supplies the safe haptic mapping.
                ShadowWearHapticFeedbackConstants.class,
                // Wear OS display offload stubs bundled in DeclarativeWatchFaceRuntime.
                ShadowDisplayOffloadManager.class,
                ShadowDisplayControlLock.class,
                // Dynamic Material 3 system colors derived from the active watch face palette,
                // and on-the-fly pseudolocales (en-XA, ar-XB) for string resources.
                SimulatorShadowResources.class,
                ee.schimke.composeai.simulator.shadows.SimulatorShadowTypedArray.class);
    // WebView on the host Chromium (WebViews), unless --webview none.
    for (String shadow : webViewShadows(System.getProperty(WebViewMode.PROPERTY))) {
      try {
        shadows.addShadowClasses(Class.forName(shadow, false, SimulatorSandbox.class.getClassLoader()));
      } catch (ClassNotFoundException e) {
        throw new IllegalStateException(e);
      }
    }
    if (imageProfile.supports(
        SystemImageProfile.Capability.CREDENTIAL_MANAGER_PLATFORM, apiLevel)) {
      shadows.addShadowClasses(SimulatorShadowCredentialManager.class);
    }
    if (imageProfile.supports(SystemImageProfile.Capability.GMS, apiLevel)) {
      // The simulator answers the app's Play services Wearable calls itself (DataLayer): with its
      // peers when paired, else alone, or failing as on a phone with no Wear OS companion app.
      shadows.addShadowClasses(ShadowWearable.class);
    }
    // Shadows contributed by discovered SimulatorPlugins (built-in GMS/Play/HealthConnect/Firebase
    // and any app-supplied plugins).
    pluginContributions.applyShadows(shadows);
    // By name: loading these classes here, outside the sandbox, would load Robolectric's shadows
    // and the framework classes they name (android.app.UiAutomation) into this class loader, and
    // RemoteControl.connect(UiAutomation, ...) would then refuse the sandbox's SimulatorControl.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.app.UiAutomation"),
        ClassParameter.from(
            String.class, SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowUiAutomation"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(
            String.class, "android.view.accessibility.AccessibilityWindowInfo"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName()
                + ".shadows.SimulatorShadowAccessibilityWindowInfo"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(
            String.class, "android.view.accessibility.AccessibilityNodeInfo"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName()
                + ".shadows.SimulatorShadowAccessibilityNodeInfo"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.app.Instrumentation"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowInstrumentation"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.media.MediaScannerConnection"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName()
                + ".shadows.SimulatorShadowMediaScannerConnection"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.content.ClipboardManager"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowClipboardManager"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.os.ParcelFileDescriptor"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName()
                + ".shadows.SimulatorShadowParcelFileDescriptor"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.os.Process"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowProcess"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.app.PendingIntent"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowPendingIntent"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.app.ActivityManager"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowActivityManager"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.view.accessibility.AccessibilityManager"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName()
                + ".shadows.SimulatorShadowAccessibilityManager"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.widget.Toast"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowToast"),
        ClassParameter.from(boolean.class, false));
    // React Native's SoLoader, loading through java.library.path (see ShadowSoLoader).
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, ShadowSoLoader.SO_LOADER),
        ClassParameter.from(
            String.class, SimulatorSandbox.class.getPackageName() + ".shadows.ShadowSoLoader"),
        ClassParameter.from(boolean.class, false));
    // React Native's timers, on the clock its frames are timed by (see ShadowReactSystemClock).
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, ShadowReactSystemClock.SYSTEM_CLOCK),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.ShadowReactSystemClock"),
        ClassParameter.from(boolean.class, false));
    // Wear SDK API version and global status bar settings (instrumented under com.google.wear.).
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "com.google.wear.Sdk"),
        ClassParameter.from(
            String.class, SimulatorSandbox.class.getPackageName() + ".shadows.ShadowWearSdk"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "com.google.wear.Sdk$VERSION_CODES"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.ShadowWearSdk$VersionCodes"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "com.google.wear.settings.WearSettings"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.ShadowWearSettings"),
        ClassParameter.from(boolean.class, false));
    // PixelCopy (Compose's captureToImage) from a test's own thread, copied on the main thread.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.view.PixelCopy"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowPixelCopy"),
        ClassParameter.from(boolean.class, false));
    // Frame-commit callbacks run once the frame is drawn (the native renderer never calls back).
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.view.ViewRootImpl"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowViewRootImpl"),
        ClassParameter.from(boolean.class, false));
    // A Choreographer on a thread of the app's own (a game engine's) gets frames of its own.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.view.DisplayEventReceiver"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName()
                + ".shadows.SimulatorShadowDisplayEventReceiver"),
        ClassParameter.from(boolean.class, false));
    // A render-thread animation (a ripple) runs to its end: the windows draw while one runs.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.graphics.animation.RenderNodeAnimator"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName()
                + ".shadows.SimulatorShadowRenderNodeAnimator"),
        // Calls its native methods, as Robolectric's own native animator does.
        ClassParameter.from(boolean.class, true));
    // SystemClock.sleep off the main thread sleeps, as on a device (UiAutomator's long press).
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.os.SystemClock"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowSystemClock"),
        ClassParameter.from(boolean.class, false));
    // Trace sections, timed on both clocks, for the capture command's timeline.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.os.Trace"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowTrace"),
        ClassParameter.from(boolean.class, false));
    // PowerManager's thermal status from the device's world when it serves thermalservice.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.os.PowerManager"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowPowerManager"),
        ClassParameter.from(boolean.class, false));
    // StatFs of a path no one registered reports the host's filesystem, not an empty one.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.os.StatFs"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowStatFs"),
        ClassParameter.from(boolean.class, false));
    // VMStack's caller lookups answer as ART's (Flogger names a logger's class from them).
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "dalvik.system.VMStack"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowVMStack"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "dalvik.system.DexFile"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowDexFile"),
        ClassParameter.from(boolean.class, false));
    // Local sockets, on the host's (LocalSockets).
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.net.LocalSocketImpl"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowLocalSocketImpl"),
        ClassParameter.from(boolean.class, false));
    // Injected input (Espresso's touches and keys) reaches the simulator's windows.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.hardware.input.InputManager"),
        ClassParameter.from(
            String.class, SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowInputManager"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.hardware.input.InputManagerGlobal"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowInputManagerGlobal"),
        ClassParameter.from(boolean.class, false));
    // MediaCodecs backed by the host's ffmpeg (HostCodecs), beside Robolectric's.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.media.MediaCodec"),
        ClassParameter.from(
            String.class, SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowMediaCodec"),
        ClassParameter.from(boolean.class, false));
    // A display shown on a surface (DisplayMirrors), for a screen mirroring server.
    for (String type : new String[] {"DisplayManager", "VirtualDisplay"}) {
      ReflectionHelpers.callInstanceMethod(
          shadows,
          "addShadowClass",
          ClassParameter.from(String.class, "android.hardware.display." + type),
          ClassParameter.from(
              String.class,
              SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadow" + type),
          ClassParameter.from(boolean.class, false));
    }
    // NetworkSecurityPolicy answers from the app's network security config (NetworkSecurity).
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.security.NetworkSecurityPolicy"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName()
                + ".shadows.SimulatorShadowNetworkSecurityPolicy"),
        ClassParameter.from(boolean.class, false));
    // MediaExtractor over real files (MP3, WAV, MP4), not only tracks a test registered.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.media.MediaExtractor"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowMediaExtractor"),
        ClassParameter.from(boolean.class, false));
    // Host audio playback (AudioTrack, AudioManager, MediaPlayer, SoundPool), unless --audio none.
    if (AudioMode.enabled()) {
      ReflectionHelpers.callInstanceMethod(
          shadows,
          "addShadowClass",
          ClassParameter.from(String.class, "android.media.AudioTrack"),
          ClassParameter.from(
              String.class,
              SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowAudioTrack"),
          ClassParameter.from(boolean.class, false));
      ReflectionHelpers.callInstanceMethod(
          shadows,
          "addShadowClass",
          ClassParameter.from(String.class, "android.media.AudioManager"),
          ClassParameter.from(
              String.class,
              SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowAudioManager"),
          ClassParameter.from(boolean.class, false));
      ReflectionHelpers.callInstanceMethod(
          shadows,
          "addShadowClass",
          ClassParameter.from(String.class, "android.media.MediaPlayer"),
          ClassParameter.from(
              String.class,
              SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowMediaPlayer"),
          ClassParameter.from(boolean.class, false));
      ReflectionHelpers.callInstanceMethod(
          shadows,
          "addShadowClass",
          ClassParameter.from(String.class, "android.media.SoundPool"),
          ClassParameter.from(
              String.class,
              SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowSoundPool"),
          ClassParameter.from(boolean.class, false));
      ReflectionHelpers.callInstanceMethod(
          shadows,
          "addShadowClass",
          ClassParameter.from(String.class, "android.media.MediaRouter$RouteInfo"),
          ClassParameter.from(
              String.class,
              SimulatorSandbox.class.getPackageName()
                  + ".shadows.SimulatorShadowMediaRouterRouteInfo"),
          ClassParameter.from(boolean.class, false));
    }
    // The phone's microphone (VirtualMicrophone), in place of Robolectric's silent AudioRecord
    // and its MediaRecorder that wrote nothing.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.media.AudioRecord"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowAudioRecord"),
        ClassParameter.from(boolean.class, false));
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.media.MediaRecorder"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowMediaRecorder"),
        ClassParameter.from(boolean.class, false));
    // MP4s from MediaMuxer that play, in place of Robolectric's samples with no container.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.media.MediaMuxer"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowMediaMuxer"),
        ClassParameter.from(boolean.class, false));
    // Activity.recreate() through Navigator, as its `recreate` command does.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.app.Activity"),
        ClassParameter.from(
            String.class, SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowActivity"),
        ClassParameter.from(boolean.class, false));
    // API 34/35/36 foreground service type, permission, BOOT_COMPLETED and timeout rules.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.app.Service"),
        ClassParameter.from(
            String.class, SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowService"),
        ClassParameter.from(boolean.class, false));
    ShadowMap shadowMap = shadows.build();
    androidSandbox.replaceShadowMap(shadowMap);
    ClassHandler classHandler =
        classHandlerBuilder.build(
            shadowMap,
            new AndroidSdkShadowMatcher(chosenSdk.getApiLevel()),
            interceptors,
            ImmutableList.of());
    androidSandbox.configure(classHandler, interceptors);
    return androidSandbox;
  }

  private static InstrumentationConfiguration instrumentationConfiguration(
      Interceptors interceptors) {
    SystemImageProfile profile = SystemImageProfile.current();
    int apiLevel = 35;
    ee.schimke.composeai.simulator.plugin.PluginEnvironment env =
        SimulatorPlugins.environment(profile, apiLevel);
    SimulatorPlugins.SandboxContributions contributions =
        SimulatorPlugins.collectSandbox(
            SimulatorPlugins.discover(SimulatorSandbox.class.getClassLoader(), env), env);
    return instrumentationConfiguration(interceptors, profile, apiLevel, contributions);
  }

  private static InstrumentationConfiguration instrumentationConfiguration(
      Interceptors interceptors,
      SystemImageProfile imageProfile,
      int apiLevel,
      SimulatorPlugins.SandboxContributions pluginContributions) {
    InstrumentationConfiguration.Builder builder = new InstrumentationConfiguration.Builder();
    for (MethodRef methodRef : interceptors.getAllMethodRefs()) {
      builder.addInterceptedMethod(methodRef);
    }
    builder
        .doNotAcquireClass("org.robolectric.shadow.api.ShadowPicker")
        .doNotAcquireClass("org.robolectric.simulator.SimulatorPanelRegistry")
        // One HeadlessUi: the class loader rewrites Simulator with it, the sandbox calls it.
        .doNotAcquireClass("ee.schimke.composeai.simulator.HeadlessUi");
    builder
        // macOS's look and feel lives in java.desktop. Swing loads it through the context class
        // loader, the sandbox's on the AWT thread; a sandbox copy cannot reach sun.awt, and the
        // window's panel fails to build (IllegalAccessError in AquaUtils).
        .doNotAcquirePackage("apple.")
        .doNotAcquirePackage("com.apple.")
        // One NetworkGate for the launcher, which installs it, and the sandbox, which drives it.
        .doNotAcquirePackage("ee.schimke.composeai.simulator.net.")
        // The run's error report: the shadows report, the launcher prints it at exit.
        .doNotAcquirePackage("ee.schimke.composeai.simulator.errors.")
        // NavigationHook runs in the sandbox class loader alongside OkHttpHook.
        .doNotAcquireClass("ee.schimke.composeai.simulator.inspect.NavigationHook")
        // One HotSwap: the agent and the sandbox class loader set it up outside, Session drives it.
        .doNotAcquirePackage("ee.schimke.composeai.simulator.hotswap.")
        // One copy of the startup stdout and stderr, opened by the launcher (ProcessStreams).
        .doNotAcquirePackage("ee.schimke.composeai.simulator.stdio.")
        // On-demand DEX translator (aglose/apksim), BaselineProfile, and runtime helpers. The rest
        // of dev.apksim is the ELF loader's, which belongs in the sandbox: it binds a library's
        // natives to classes of its own class loader, and calls the framework's.
        .doNotAcquirePackage("dev.apksim.dex.")
        .doNotAcquirePackage("dev.apksim.BaselineProfile")
        .doNotAcquirePackage("dev.apksim.FrameworkFlattener")
        .doNotAcquirePackage("ee.schimke.composeai.simulator.aglose.")
        // One LWJGL a process (HostGl): its native libraries load once, into one class loader.
        .doNotAcquirePackage("org.lwjgl.")
        .doNotAcquirePackage("org.bouncycastle.")
        .doNotAcquirePackage("org.conscrypt.")
        // Mockito's InlineByteBuddyMockMaker (and MockK's JVM agent) inject their dispatcher
        // classes directly into the bootstrap class loader; acquiring them in the sandbox fails
        // with ClassNotFoundException. Keep BootJarLoader in the sandbox.
        .doNotAcquirePackage("org.mockito.internal.creation.bytebuddy.inject.")
        .doNotAcquireClass("io.mockk.proxy.jvm.dispatcher.JvmMockKDispatcher")
        .doNotAcquirePackage("org.objectweb.asm")
        .doNotAcquirePackage("org.robolectric.manifest.")
        .doNotAcquirePackage("org.robolectric.res.")
        .doNotAcquirePackage("org.w3c.")
        .doNotAcquirePackage("org.xml.");
    builder
        .addClassNameTranslation(
            "java.net.ExtendedResponseCache", "org.robolectric.fakes.RoboExtendedResponseCache")
        .addClassNameTranslation(
            "java.net.ResponseSource", "org.robolectric.fakes.RoboResponseSource")
        .addClassNameTranslation("java.nio.charset.Charsets", StandardCharsets.class.getName())
        .addClassNameTranslation("java.lang.UnsafeByteSequence", Object.class.getName())
        .addClassNameTranslation("java.util.jar.StrictJarFile", Object.class.getName())
        .addClassNameTranslation("sun.misc.Cleaner", "java.lang.ref.Cleaner$Cleanable");
    builder
        .doNotInstrumentPackage("android.support.constraint.")
        .doNotInstrumentPackage("android.support.v7.view.")
        .doNotInstrumentPackage("android.arch")
        .doNotInstrumentPackage("android.support.test")
        .doNotInstrumentPackage("android.support.wearable.")
        .doNotInstrumentPackage("com.google.wear.watchface.")
        .doNotInstrumentPackage("android.R");
    builder.doNotInstrumentClass("android.app.RecoverableSecurityException");
    builder.addInstrumentedClass(ShadowGooglePlayServicesUtilLight.UTIL_LIGHT);
    builder.addInstrumentedClass(ShadowGoogleApiAvailability.AVAILABILITY);
    if (pluginContributions != null) {
      pluginContributions.applyInstrumentation(builder);
    }
    builder.addInstrumentedClass(ShadowSoLoader.SO_LOADER);
    builder.addInstrumentedClass(ShadowReactSystemClock.SYSTEM_CLOCK);
    builder.addInstrumentedClass(ShadowLocalStorage.LOCAL_STORAGE);
    builder.addInstrumentedClass(ShadowPlatformStorage.PLATFORM_STORAGE);
    builder.addInstrumentedClass(ShadowDisplayOffloadManager.TARGET);
    builder.addInstrumentedClass(ShadowDisplayControlLock.TARGET);
    // `android.jar` deliberately has no Wear SDK surface. Wear Compose calls this optional API
    // during scroll setup, so instrument the app-bundled signature classes and route the small
    // simulator-safe subset through explicit shadows. This is inert for phone apps.
    builder.addInstrumentedPackage("com.google.wear.");
    if (imageProfile.supports(SystemImageProfile.Capability.GMS, apiLevel)) {
      builder.addInstrumentedClass(ShadowWearable.WEARABLE);
    }
    builder
        .addInstrumentedPackage("dalvik.")
        .addInstrumentedPackage("libcore.")
        .addInstrumentedPackage("android.")
        .addInstrumentedPackage("com.android.internal.")
        .addInstrumentedPackage("org.apache.http.")
        .addInstrumentedPackage("org.ccil.cowan.tagsoup.")
        .addInstrumentedPackage("org.kxml2.")
        // EGL10 and its implementation, from the SDK rather than android.jar's stubs.
        .addInstrumentedPackage("javax.microedition.khronos.")
        .addInstrumentedPackage("com.google.android.gles_jni.");
    return new AppLibraryConfiguration(builder);
  }

  /**
   * Robolectric's configuration, but acquiring {@link #APP_PACKAGES}: app libraries that live under a
   * prefix Robolectric never acquires because the JDK owns most of it. JNA is `com.sun.jna`; left
   * to the parent class loader, which has none of the APK's classes, the app's first use of it
   * fails with NoClassDefFoundError. {@code javax.microedition.khronos} is the platform's own: EGL10
   * and the old GL interfaces, which Robolectric acquires only one class of, so that a game's
   * {@code EGLContext.getEGL()} found {@code android.jar}'s stub. The builder's collections are passed as they are: `build()`
   * only deduplicates them.
   */
  static final class AppLibraryConfiguration extends InstrumentationConfiguration {
    static final List<String> APP_PACKAGES = List.of("com.sun.jna.", "javax.microedition.khronos.");

    AppLibraryConfiguration(InstrumentationConfiguration.Builder builder) {
      super(
          builder.classNameTranslations,
          builder.interceptedMethods,
          builder.instrumentedPackages,
          builder.instrumentedClasses,
          builder.classesToNotAcquire,
          builder.packagesToNotAcquire,
          builder.classesToNotInstrument,
          builder.packagesToNotInstrument,
          builder.classesToNotInstrumentRegex);
    }

    @Override
    public boolean shouldAcquire(String name) {
      for (String prefix : APP_PACKAGES) {
        if (name.startsWith(prefix)) return true;
      }
      return super.shouldAcquire(name);
    }
  }

  private SimulatorSandbox() {}
}
