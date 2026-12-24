package ee.schimke.composeai.simulator;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/** Reads the car app library's {@code ListDelegate}s, which hold a section's items. */
final class CarListDelegates {
  private CarListDelegates() {}

  /**
   * Every item of [listDelegate], which answers through an {@code OnDoneCallback} ([onDoneType])
   * with a {@code Bundleable} list. The app is in this process and on this thread, so the answer
   * has arrived when the request returns.
   */
  static List<Object> items(Object listDelegate, Class<?> onDoneType) {
    List<Object> out = new ArrayList<>();
    try {
      int size = (int) listDelegate.getClass().getMethod("getSize").invoke(listDelegate);
      if (size <= 0) return out;
      Object callback =
          Proxy.newProxyInstance(
              onDoneType.getClassLoader(),
              new Class<?>[] {onDoneType},
              (proxy, method, args) -> {
                switch (method.getName()) {
                  case "onSuccess":
                    if (value(args[0]) instanceof Iterable<?> items) {
                      for (Object item : items) out.add(item);
                    }
                    return null;
                  case "onFailure":
                    System.err.println(
                        "car: the app failed to give a section's items: " + value(args[0]));
                    return null;
                  case "equals":
                    return proxy == args[0];
                  case "hashCode":
                    return System.identityHashCode(proxy);
                  case "toString":
                    return "CarListDelegates.callback";
                  default:
                    return null;
                }
              });
      listDelegate
          .getClass()
          .getMethod("requestItemRange", int.class, int.class, onDoneType)
          .invoke(listDelegate, 0, size - 1, callback);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("car: failed to read ListDelegate: " + e);
    }
    return out;
  }

  private static Object value(Object bundleable) throws ReflectiveOperationException {
    return bundleable == null ? null : bundleable.getClass().getMethod("get").invoke(bundleable);
  }
}
