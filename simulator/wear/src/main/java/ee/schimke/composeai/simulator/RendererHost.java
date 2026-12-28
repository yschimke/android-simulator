package ee.schimke.composeai.simulator;

import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.function.Consumer;

/**
 * What {@link TileClient} and {@link WidgetClient} need of the runtime they draw in: the simulator's
 * own ({@link SimulatorRendererHost}) or apksim's, as its {@code wear-renderers} plugin
 * (simulator/apksim-plugins/wear-renderers).
 */
interface RendererHost {
  /**
   * Has the tiles, protolayout, Glance Wear and Remote Compose classes the clients call by
   * reflection: the app's own, or copies that see nothing of the app, with which everything crosses
   * as a parcel.
   */
  ClassLoader classes();

  /** What the app's service returns for [intent], or null. */
  IBinder bind(Intent intent);

  void unbind(Intent intent);

  long currentTimeMillis();

  boolean round();

  /** Loads the images a widget's document names by URL. */
  SimulatorBitmapLoader images();

  /**
   * The AIDL callback [type] (an {@code IInterface} of {@link #classes}) whose method [method] hands
   * its argument to [onResult]. This one is for a service with the same classes, which calls it as
   * an object: it reads no parcel.
   */
  default Object callback(Class<?> type, String method, Consumer<Object> onResult) {
    Binder binder = new Binder();
    InvocationHandler handler =
        (proxy, m, args) -> {
          if (m.getName().equals(method)) {
            onResult.accept(args[0]);
            return null;
          }
          switch (m.getName()) {
            case "getInterfaceVersion":
              try {
                return type.getField("VERSION").getInt(null);
              } catch (ReflectiveOperationException e) {
                return 1;
              }
            case "asBinder":
              return binder;
            case "hashCode":
              return System.identityHashCode(proxy);
            case "equals":
              return proxy == args[0];
            case "toString":
              return "RendererHost." + method;
            default:
              return null;
          }
        };
    return Proxy.newProxyInstance(classes(), new Class<?>[] {type}, handler);
  }

  /** What went wrong, without the reflection around it. */
  static Throwable rootCause(Throwable t) {
    Throwable root = t;
    while ((root instanceof InvocationTargetException
            || root instanceof java.util.concurrent.ExecutionException)
        && root.getCause() != null) {
      root = root.getCause();
    }
    return root;
  }
}
