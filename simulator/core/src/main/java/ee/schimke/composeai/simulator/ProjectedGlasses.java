package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.XmlResourceParser;
import android.os.Bundle;
import android.companion.virtual.VirtualDeviceManager;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Build;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.Executor;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

/**
 * A pair of AI glasses connected to the phone, as the glasses' companion (Glasses Core, {@code
 * com.google.android.glasses.core}) connects them on the AI glasses emulator: a virtual device
 * named {@code ProjectionDevice-<glasses name>} with a display, {@code ProjectionDisplay}, of 450×394
 * at 160 dpi. Jetpack XR's {@code ProjectedContext} matches the device by that prefix and the
 * display by that exact name — {@code isProjectedDeviceConnected} reads true, {@code
 * createProjectedActivityOptions} names the display, {@code getProjectedDeviceName} returns the
 * whole device name — so a glasses app's phone half can start its projected activity, which then
 * runs in the phone's process on that display beside the phone's (see {@code Displays}: {@code
 * screenshot} and {@code tap} take its {@code display} id). An activity there is the projected
 * device's, as on a device: its context's {@code getDeviceId()} is the glasses', so {@code
 * ProjectedContext.isProjectedDeviceContext} reads true for it.
 *
 * <p>Connected on a phone launch of an APK that declares a projected activity ({@link
 * #enabled}). Not simulated: the glasses' system UI display ({@code ProjectionDisplaySysui},
 * 450×450, private), the virtual navigation touchpad and D-pad Glasses Core attaches to each
 * display, the glasses' sensors, camera and microphone, and the projected device's own permissions
 * and system services ({@code createProjectedDeviceContext} gets the phone's).
 */
public final class ProjectedGlasses {

  static final String PROPERTY = "composeai.simulator.projectedGlasses";

  /** {@code ProjectedContext.PROJECTED_DEVICE_NAME}, a prefix, then the glasses' own name. */
  static final String DEVICE_NAME = "ProjectionDevice-Glasses Simulator";

  /** {@code ProjectedContext.PROJECTED_DISPLAY_NAME}, matched exactly. */
  static final String DISPLAY_NAME = "ProjectionDisplay";

  /** The projected display as the AI glasses emulator's Glasses Core creates it. */
  static final int DISPLAY_WIDTH = 450;

  static final int DISPLAY_HEIGHT = 394;
  static final int DISPLAY_DPI = 160;

  /** The connected glasses' {@code ProjectionDisplay}; -1 when no glasses are connected. */
  private static volatile int displayId = -1;

  /** The connected glasses' virtual device; 0 ({@code DEVICE_ID_DEFAULT}) when none is. */
  private static volatile int deviceId;

  /** The connected glasses' {@code ProjectionDisplay}, or -1. */
  public static int displayId() {
    return displayId;
  }

  private ProjectedGlasses() {}

  /**
   * Whether to connect the glasses: {@value #PROPERTY} when a launcher set it (the CLI does, from
   * the APK), otherwise whether a phone launch's app declares a projected activity (one whose
   * {@code requiredDisplayCategory} is projected), so a launcher that does not
   * inspect the APK, such as the service's, connects them the same.
   */
  public static boolean enabled(Context app) {
    String explicit = System.getProperty(PROPERTY);
    if (explicit != null) return Boolean.parseBoolean(explicit);
    return FormFactor.current() == FormFactor.PHONE && declaresProjectedActivity(app);
  }

  /** {@code requiredDisplayCategory} values of a glasses app's projected activity. */
  static final Set<String> DISPLAY_CATEGORIES =
      Set.of("xr_projected", "android.hardware.display.category.XR_PROJECTED");

  private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

  /**
   * Whether the app's manifest has an activity with a projected {@code requiredDisplayCategory}.
   * Read from the APK's own manifest: Robolectric's package parsing leaves that attribute unset.
   */
  private static boolean declaresProjectedActivity(Context app) {
    try (XmlResourceParser parser = app.getAssets().openXmlResourceParser("AndroidManifest.xml")) {
      for (int event = parser.next();
          event != XmlPullParser.END_DOCUMENT;
          event = parser.next()) {
        if (event != XmlPullParser.START_TAG) continue;
        String tag = parser.getName();
        if (!"activity".equals(tag) && !"activity-alias".equals(tag)) continue;
        String category = parser.getAttributeValue(ANDROID_NS, "requiredDisplayCategory");
        if (category != null && DISPLAY_CATEGORIES.contains(category)) return true;
      }
    } catch (IOException | XmlPullParserException | RuntimeException e) {
      System.err.println("glasses: cannot read " + app.getPackageName() + "'s manifest: " + e);
    }
    return false;
  }

  /** Connects the glasses; logs and does nothing where the platform cannot. */
  static void connect(Application app) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
      System.err.println("glasses: projected displays need API 35; not connected");
      return;
    }
    try {
      VirtualDeviceManager manager = app.getSystemService(VirtualDeviceManager.class);
      // VirtualDeviceParams and createVirtualDevice are system APIs: the companion app's.
      Class<?> paramsBuilder = Class.forName("android.companion.virtual.VirtualDeviceParams$Builder");
      Object builder = paramsBuilder.getConstructor().newInstance();
      paramsBuilder.getMethod("setName", String.class).invoke(builder, DEVICE_NAME);
      Object params = paramsBuilder.getMethod("build").invoke(builder);
      Method create =
          VirtualDeviceManager.class.getMethod(
              "createVirtualDevice",
              int.class,
              Class.forName("android.companion.virtual.VirtualDeviceParams"));
      Object device = create.invoke(manager, 1, params);
      int deviceId = (int) device.getClass().getMethod("getDeviceId").invoke(device);
      VirtualDisplayConfig config =
          new VirtualDisplayConfig.Builder(DISPLAY_NAME, DISPLAY_WIDTH, DISPLAY_HEIGHT, DISPLAY_DPI)
              .build();
      Executor direct = Runnable::run;
      Object display =
          device
              .getClass()
              .getMethod(
                  "createVirtualDisplay",
                  VirtualDisplayConfig.class,
                  Executor.class,
                  Class.forName("android.hardware.display.VirtualDisplay$Callback"))
              .invoke(device, config, direct, null);
      int displayId =
          ((android.hardware.display.VirtualDisplay) display).getDisplay().getDisplayId();
      ProjectedGlasses.displayId = displayId;
      ProjectedGlasses.deviceId = deviceId;
      app.registerActivityLifecycleCallbacks(new DeviceAssociation());
      System.err.println("glasses: connected " + DEVICE_NAME + ", " + DISPLAY_NAME + " is display " + displayId);
    } catch (ReflectiveOperationException | RuntimeException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      System.err.println("glasses: cannot connect the projected device: " + cause);
    }
  }

  /**
   * Associates each activity launched on the glasses' display with their virtual device before its
   * {@code onCreate}, as the system does for an activity on a virtual device's display.
   */
  private static final class DeviceAssociation implements Application.ActivityLifecycleCallbacks {
    @Override
    public void onActivityPreCreated(Activity activity, Bundle savedInstanceState) {
      int display = displayId;
      if (display < 0 || Displays.launchedOn(activity) != display) return;
      Context base = activity.getBaseContext();
      try {
        // Context.updateDeviceId is hidden: ContextImpl checks the id names a virtual device.
        Context.class.getMethod("updateDeviceId", int.class).invoke(base, deviceId);
      } catch (ReflectiveOperationException | RuntimeException e) {
        System.err.println("glasses: cannot put " + activity + " on the glasses' device: " + e);
      }
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

    @Override
    public void onActivityStarted(Activity activity) {}

    @Override
    public void onActivityResumed(Activity activity) {}

    @Override
    public void onActivityPaused(Activity activity) {}

    @Override
    public void onActivityStopped(Activity activity) {}

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

    @Override
    public void onActivityDestroyed(Activity activity) {}
  }
}
