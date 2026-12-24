package ee.schimke.composeai.simulator.apksim.xr;

import android.os.Build;
import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.CommandHandler;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.xr.scene.XrNatives;
import ee.schimke.composeai.simulator.apksim.xr.scene.XrScene;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;

/**
 * An Android XR headset: its features, its system library ({@code com.android.extensions.xr}), its
 * room ({@link XrScene}) and the `xr` control command.
 */
public final class XrPlugin implements ApksimPlugin {
  /** Jetpack XR looks for the first two. */
  private static final List<String> FEATURES =
      List.of(
          "android.software.xr.api.spatial",
          "android.software.xr.api.openxr",
          "android.hardware.xr.input.hand_tracking",
          "android.hardware.xr.input.controller",
          "android.hardware.xr.input.eye_tracking");

  private static final Set<String> QUERIES = Set.of("info");

  @Override
  public String id() {
    return "xr";
  }

  @Override
  public void onInstall(PluginContext context) {
    for (String feature : FEATURES) context.addSystemFeature(feature, 1);
    beADevice();
    XrScene.install(context);
    context.setWindowScene(XrScene.WINDOWS);
    context.setAppNatives(new XrNatives());
    context.addCommand(
        "xr",
        new CommandHandler() {
          @Override
          public String handle(String[] args) {
            return XrScene.command(args);
          }

          @Override
          public boolean changesApp(String[] args) {
            return args.length > 1 && !QUERIES.contains(args[1]);
          }
        });
  }

  @Override
  public void onReset() {
    XrScene.clear();
  }

  /**
   * Jetpack XR takes a Build.FINGERPRINT of "robolectric" for no headset at all. A test run keeps
   * it, for Compose's test idling: apksim has the library read another there.
   */
  private static void beADevice() {
    if (!"robolectric".equals(Build.FINGERPRINT) || System.getProperty("apksim.instrument") != null)
      return;
    try {
      Field field = Build.class.getField("FINGERPRINT");
      field.setAccessible(true);
      field.set(null, "apksim/headset");
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }
}
