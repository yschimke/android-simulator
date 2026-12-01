package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.shadows.ShadowDisplayControlLock;
import ee.schimke.composeai.simulator.shadows.ShadowDisplayOffloadManager;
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

    Interceptors interceptors = new Interceptors(AndroidInterceptors.all());
    SandboxManager.SandboxBuilder sandboxBuilder =
        injector.getInstance(SandboxManager.SandboxBuilder.class);
    SystemImageProfile imageProfile = SystemImageProfile.current();
    int apiLevel = chosenSdk.getApiLevel();
    AndroidSandbox androidSandbox =
        sandboxBuilder.build(
            instrumentationConfiguration(interceptors, imageProfile, apiLevel),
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
                SimulatorShadowWifiManager.class,
                SimulatorShadowTelephonyManager.class,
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
                // TextureView with a texture its app can draw into (Rive's Canvas renderer), and
                // the Surface a texture makes.
                SimulatorShadowTextureView.class,
                SimulatorShadowSurface.class,
                // EGL14 whose tokens a host build's native OpenGL ES renders for (Rive's Compose API).
                SimulatorShadowEGL14.class,
                SimulatorShadowSurfaceTexture.class,
                SimulatorShadowRemoteViewsAdapter.class,
                SimulatorShadowCompanionDeviceManager.class,
                SimulatorShadowTextToSpeech.class,
                SimulatorShadowAlarmManager.class,
                SimulatorShadowJobScheduler.class,
                // canUseFullScreenIntent from the app's settings (AppSettings).
                SimulatorShadowNotificationManager.class,
                // The volume list from the device's storage service (DeviceStorage).
                SimulatorShadowStorageManager.class,
                // Content changes tell the device's other apps (DeviceProviders).
                SimulatorShadowContentResolver.class,
                // No contrast scrim under gesture navigation, as a device's window manager says.
                SimulatorShadowWindowInsets.class,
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
                // Dynamic Material 3 system colors derived from the active watch face palette.
                SimulatorShadowResources.class,
                // Firebase Functions, Remote Config, Analytics and Crashlytics (inert if SDK is absent).
                ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseFunctions.class,
                ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseRemoteConfig.class,
                ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseAnalytics.class,
                ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseCrashlytics.class);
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
      shadows.addShadowClasses(
          // Play services Auth & Identity (Identity, GoogleSignIn, SmsRetriever, FIDO2).
          ee.schimke.composeai.simulator.shadows.gms.ShadowIdentity.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowGoogleSignIn.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowSmsRetriever.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowFido2ApiClient.class,
          // Play services Location (FusedLocation, Geofencing, Settings, ActivityRecognition).
          ee.schimke.composeai.simulator.shadows.gms.ShadowLocationServices.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowActivityRecognition.class,
          // Play services Maps (MapsInitializer, MapView Canvas renderer, GoogleMap, overlays).
          ee.schimke.composeai.simulator.shadows.gms.ShadowMapsInitializer.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowMapView.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowMarker.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowPolyline.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowCircle.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowCameraUpdateFactory.class,
          // Play services Pay & Wallet (PaymentsClient, PayClient).
          ee.schimke.composeai.simulator.shadows.gms.ShadowPaymentsClient.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowPay.class,
          // Play services Ads & Ad ID (AdvertisingIdClient, MobileAds, BaseAdView).
          ee.schimke.composeai.simulator.shadows.gms.ShadowAdvertisingIdClient.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowMobileAds.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowBaseAdView.class,
          // Play services Nearby Connections (Nearby, ConnectionsClient).
          ee.schimke.composeai.simulator.shadows.gms.ShadowNearby.class,
          // Play services Home / Matter commissioning & Thread Network.
          ee.schimke.composeai.simulator.shadows.gms.ShadowMatter.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowCommissioningResult.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowThreadNetwork.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowThreadNetworkCredentials.class,
          // Play services utilities (ProviderInstaller, Trusted Time, Block Store).
          ee.schimke.composeai.simulator.shadows.gms.ShadowProviderInstaller.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowTrustedTime.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowBlockstore.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowRestoreCredential.class,
          // Play services Cast (CastContext, CastButtonFactory, SessionManager, CastSession,
          // CastDevice, RemoteMediaClient).
          ee.schimke.composeai.simulator.shadows.gms.ShadowCastContext.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowCastButtonFactory.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowSessionManager.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowSession.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowCastSession.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowCastDevice.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowRemoteMediaClient.class,
          // Play services Code Scanner and ML Kit Document Scanner.
          ee.schimke.composeai.simulator.shadows.gms.ShadowGmsBarcodeScanning.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanning.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanningResult.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanningPage.class,
          ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanningPdf.class);
      // A paired launch answers the app's Play services Wearable calls itself (DataLayer).
      if (DataLayerLink.enabled()) {
        shadows.addShadowClasses(ShadowWearable.class);
      }
    }
    if (imageProfile.supports(SystemImageProfile.Capability.PLAY_STORE, apiLevel)) {
      shadows.addShadowClasses(
          // Play Core (In-App Updates and In-App Reviews).
          ee.schimke.composeai.simulator.shadows.play.ShadowAppUpdateManagerFactory.class,
          ee.schimke.composeai.simulator.shadows.play.ShadowAppUpdateInfo.class,
          ee.schimke.composeai.simulator.shadows.play.ShadowReviewManagerFactory.class,
          // Play Install Referrer.
          ee.schimke.composeai.simulator.shadows.play.ShadowInstallReferrerClient.class,
          ee.schimke.composeai.simulator.shadows.play.ShadowInstallReferrerClient.ShadowBuilder
              .class);
    }
    if (imageProfile.supportsHealthConnect(apiLevel)) {
      shadows.addShadowClasses(
          // Health Connect (Jetpack HealthConnectClient).
          ee.schimke.composeai.simulator.shadows.ShadowHealthConnectClient.class,
          ee.schimke.composeai.simulator.shadows.ShadowHealthConnectClient.Companion.class);
    }
    if (imageProfile.supports(SystemImageProfile.Capability.HEALTH_CONNECT_PLATFORM, apiLevel)) {
      shadows.addShadowClasses(
          // Health Connect platform Mainline module (android.health.connect, API 34+).
          ee.schimke.composeai.simulator.shadows.ShadowHealthConnectManager.class);
    }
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
    // SystemClock.sleep off the main thread sleeps, as on a device (UiAutomator's long press).
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.os.SystemClock"),
        ClassParameter.from(
            String.class,
            SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowSystemClock"),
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
    // Injected input (Espresso's touches and keys) reaches the simulator's windows.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.hardware.input.InputManager"),
        ClassParameter.from(
            String.class, SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowInputManager"),
        ClassParameter.from(boolean.class, false));
    // MediaCodecs backed by the host's ffmpeg (HostCodecs), beside Robolectric's.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.media.MediaCodec"),
        ClassParameter.from(
            String.class, SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowMediaCodec"),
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
    // Activity.recreate() through Navigator, as its `recreate` command does.
    ReflectionHelpers.callInstanceMethod(
        shadows,
        "addShadowClass",
        ClassParameter.from(String.class, "android.app.Activity"),
        ClassParameter.from(
            String.class, SimulatorSandbox.class.getPackageName() + ".shadows.SimulatorShadowActivity"),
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
    return instrumentationConfiguration(interceptors, SystemImageProfile.current(), 35);
  }

  private static InstrumentationConfiguration instrumentationConfiguration(
      Interceptors interceptors, SystemImageProfile imageProfile, int apiLevel) {
    InstrumentationConfiguration.Builder builder = new InstrumentationConfiguration.Builder();
    for (MethodRef methodRef : interceptors.getAllMethodRefs()) {
      builder.addInterceptedMethod(methodRef);
    }
    builder
        .doNotAcquireClass("org.robolectric.shadow.api.ShadowPicker")
        .doNotAcquireClass("org.robolectric.simulator.SimulatorPanelRegistry");
    builder
        // macOS's look and feel lives in java.desktop. Swing loads it through the context class
        // loader, the sandbox's on the AWT thread; a sandbox copy cannot reach sun.awt, and the
        // window's panel fails to build (IllegalAccessError in AquaUtils).
        .doNotAcquirePackage("apple.")
        .doNotAcquirePackage("com.apple.")
        // One NetworkGate for the launcher, which installs it, and the sandbox, which drives it.
        .doNotAcquirePackage("ee.schimke.composeai.simulator.net.")
        // One HotSwap: the agent and the sandbox class loader set it up outside, Session drives it.
        .doNotAcquirePackage("ee.schimke.composeai.simulator.hotswap.")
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
    if (imageProfile.supports(SystemImageProfile.Capability.GMS, apiLevel)) {
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowIdentity.IDENTITY);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowGoogleSignIn.GOOGLE_SIGN_IN);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowSmsRetriever.SMS_RETRIEVER);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowFido2ApiClient.FIDO2_API_CLIENT);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowLocationServices.LOCATION_SERVICES);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowActivityRecognition
              .ACTIVITY_RECOGNITION);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowMapsInitializer.MAPS_INITIALIZER);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowMapView.MAP_VIEW);
      builder.addInstrumentedClass(ee.schimke.composeai.simulator.shadows.gms.ShadowMarker.MARKER);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowPolyline.POLYLINE);
      builder.addInstrumentedClass(ee.schimke.composeai.simulator.shadows.gms.ShadowCircle.CIRCLE);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowCameraUpdateFactory
              .CAMERA_UPDATE_FACTORY);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowPaymentsClient.PAYMENTS_CLIENT);
      builder.addInstrumentedClass(ee.schimke.composeai.simulator.shadows.gms.ShadowPay.PAY);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowAdvertisingIdClient
              .ADVERTISING_ID_CLIENT);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowMobileAds.MOBILE_ADS);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowBaseAdView.BASE_AD_VIEW);
      builder.addInstrumentedClass(ee.schimke.composeai.simulator.shadows.gms.ShadowNearby.NEARBY);
      builder.addInstrumentedClass(ee.schimke.composeai.simulator.shadows.gms.ShadowMatter.MATTER);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowCommissioningResult
              .COMMISSIONING_RESULT);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowThreadNetwork.THREAD_NETWORK);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowThreadNetworkCredentials
              .THREAD_NETWORK_CREDENTIALS);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowProviderInstaller.PROVIDER_INSTALLER);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowTrustedTime.TRUSTED_TIME);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowBlockstore.BLOCKSTORE);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowRestoreCredential.RESTORE_CREDENTIAL);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowCastContext.CAST_CONTEXT);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowCastButtonFactory.CAST_BUTTON_FACTORY);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowSessionManager.SESSION_MANAGER);
      builder.addInstrumentedClass(ee.schimke.composeai.simulator.shadows.gms.ShadowSession.SESSION);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowCastSession.CAST_SESSION);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowCastDevice.CAST_DEVICE);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowRemoteMediaClient.REMOTE_MEDIA_CLIENT);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowGmsBarcodeScanning.GMS_BARCODE_SCANNING);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanning
              .GMS_DOCUMENT_SCANNING);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanningResult
              .GMS_DOCUMENT_SCANNING_RESULT);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanningPage
              .GMS_DOCUMENT_SCANNING_PAGE);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanningPdf
              .GMS_DOCUMENT_SCANNING_PDF);
    }
    if (imageProfile.supports(SystemImageProfile.Capability.PLAY_STORE, apiLevel)) {
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.play.ShadowAppUpdateManagerFactory.FACTORY);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.play.ShadowAppUpdateInfo.APP_UPDATE_INFO);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.play.ShadowReviewManagerFactory.FACTORY);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.play.ShadowInstallReferrerClient
              .INSTALL_REFERRER_CLIENT);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.play.ShadowInstallReferrerClient.BUILDER);
    }
    if (imageProfile.supportsHealthConnect(apiLevel)) {
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.ShadowHealthConnectClient.HEALTH_CONNECT_CLIENT);
      builder.addInstrumentedClass(
          ee.schimke.composeai.simulator.shadows.ShadowHealthConnectClient.COMPANION);
    }
    builder.addInstrumentedClass(ShadowLocalStorage.LOCAL_STORAGE);
    builder.addInstrumentedClass(ShadowPlatformStorage.PLATFORM_STORAGE);
    builder.addInstrumentedClass(ShadowDisplayOffloadManager.TARGET);
    builder.addInstrumentedClass(ShadowDisplayControlLock.TARGET);
    builder.addInstrumentedClass(
        ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseFunctions.TARGET);
    builder.addInstrumentedClass(
        ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseRemoteConfig.TARGET);
    builder.addInstrumentedClass(
        ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseAnalytics.TARGET);
    builder.addInstrumentedClass(
        ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseCrashlytics.TARGET);
    // `android.jar` deliberately has no Wear SDK surface. Wear Compose calls this optional API
    // during scroll setup, so instrument the app-bundled signature classes and route the small
    // simulator-safe subset through explicit shadows. This is inert for phone apps.
    builder.addInstrumentedPackage("com.google.wear.");
    if (DataLayerLink.enabled()) builder.addInstrumentedClass(ShadowWearable.WEARABLE);
    builder
        .addInstrumentedPackage("dalvik.")
        .addInstrumentedPackage("libcore.")
        .addInstrumentedPackage("android.")
        .addInstrumentedPackage("com.android.internal.")
        .addInstrumentedPackage("org.apache.http.")
        .addInstrumentedPackage("org.ccil.cowan.tagsoup.")
        .addInstrumentedPackage("org.kxml2.");
    return new AppLibraryConfiguration(builder);
  }

  /**
   * Robolectric's configuration, but acquiring {@link #APP_PACKAGES}: app libraries that live under a
   * prefix Robolectric never acquires because the JDK owns most of it. JNA is `com.sun.jna`; left
   * to the parent class loader, which has none of the APK's classes, the app's first use of it
   * fails with NoClassDefFoundError. The builder's collections are passed as they are: `build()`
   * only deduplicates them.
   */
  static final class AppLibraryConfiguration extends InstrumentationConfiguration {
    static final List<String> APP_PACKAGES = List.of("com.sun.jna.");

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
