package ee.schimke.composeai.simulator;

import android.app.Application;
import android.companion.virtual.VirtualDeviceManager;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Build;
import java.lang.reflect.Method;
import java.util.concurrent.Executor;

/**
 * A pair of AI glasses connected to the phone, as the glasses' companion connects them: a virtual
 * device named {@code ProjectionDevice} with one display, {@code ProjectionDisplay}, at the
 * Glimmer display's 960×720 and density 1. That is what Jetpack XR's {@code ProjectedContext}
 * looks for — {@code isProjectedDeviceConnected} reads true, {@code createProjectedActivityOptions}
 * names the display — so a glasses app's phone half can start its projected activity, which then
 * runs on that display beside the phone's (see {@code Displays}: {@code screenshot} and {@code tap}
 * take its {@code display} id).
 *
 * <p>Connected on a phone launch of an APK that declares a projected activity ({@value #PROPERTY},
 * set by the CLI). Not simulated: the glasses' touchpad, camera, microphone, and the projected
 * device's own permissions and system services ({@code createProjectedDeviceContext} gets the
 * phone's).
 */
final class ProjectedGlasses {

  static final String PROPERTY = "composeai.simulator.projectedGlasses";
  static final String DEVICE_NAME = "ProjectionDevice";
  static final String DISPLAY_NAME = "ProjectionDisplay";

  private ProjectedGlasses() {}

  static boolean enabled() {
    return Boolean.getBoolean(PROPERTY);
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
      VirtualDisplayConfig config =
          new VirtualDisplayConfig.Builder(DISPLAY_NAME, 960, 720, 160).build();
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
      System.err.println("glasses: connected " + DEVICE_NAME + ", " + DISPLAY_NAME + " is display " + displayId);
    } catch (ReflectiveOperationException | RuntimeException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      System.err.println("glasses: cannot connect the projected device: " + cause);
    }
  }
}
