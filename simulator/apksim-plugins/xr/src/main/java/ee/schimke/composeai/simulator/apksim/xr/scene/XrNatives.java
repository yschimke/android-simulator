package ee.schimke.composeai.simulator.apksim.xr.scene;

import android.graphics.SurfaceTexture;
import android.view.Surface;
import dev.apksim.plugin.AppNatives;
import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * Jetpack XR's native methods. Its libraries talk to the headset's OpenXR runtime and its 3D
 * compositor, which are not here, so they are not loaded: apksim has the native methods of its
 * packages, which the plugin's descriptor names, answered here. Perception ({@link Perception}) is
 * answered; the 3D renderer, Impress, is given numbers for what it makes and told that what it
 * loads is loaded, and draws nothing.
 */
public final class XrNatives implements AppNatives {
  private static final String[] LIBRARIES = {
    "androidx.xr.runtime.openxr",
    "androidx.xr.runtime.openxr.test",
    "androidx.xr.arcore.openxr",
    "impress_api_jni",
    "imp_view_split_engine_jni"
  };

  private static long next = 1;

  @Override
  public boolean library(String name) {
    return Arrays.asList(LIBRARIES).contains(name);
  }

  @Override
  public Object call(Class<?> owner, String name, Class<?> type, Object[] args) {
    Object v =
        owner.getName().contains(".openxr.")
            ? Perception.call(name, owner, args)
            : impress(owner, name, args);
    if (v != null) return v;
    if (type == long.class) return number(name);
    return type == int.class ? (Object) (int) number(name) : null;
  }

  /** A new number for what is made; 0 for counts and the like. */
  private static synchronized long number(String name) {
    return name.matches(
            "n(Create|Instance|Setup|GetNext|Get.*Handle|Borrow|GetReflection|Register).*")
        ? next++
        : 0;
  }

  private static Object impress(Class<?> owner, String name, Object[] args) {
    switch (name) {
      case "nRenderNextFrame":
        return -1L; // no frame to try again
      case "nGetGltfModelAnimationName", "nGetImpressNodeName":
        return "";
      case "nGetSurfaceFromStereoSurfaceEntity":
        return new Surface(new SurfaceTexture(false));
      case "nAnimateGltfModel":
        return null; // plays for ever: nobody sees it end
      default:
        break;
    }
    // Loading: the loader hears that the asset, which it knows by its number, is there.
    if (name.startsWith("nLoad") || name.startsWith("nCreate") && name.endsWith("Material")) {
      for (Object a : args) {
        if (a == null || !a.getClass().getName().startsWith("androidx.xr.")) continue;
        long id = number("nCreate");
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> loaded(a, id));
      }
    }
    return null;
  }

  private static void loaded(Object loader, long id) {
    try {
      for (Method m : loader.getClass().getMethods()) {
        if (!m.getName().equals("onSuccess") || m.getParameterCount() != 1) continue;
        m.setAccessible(true);
        m.invoke(loader, id);
        return;
      }
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }
}
