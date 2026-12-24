package ee.schimke.composeai.simulator;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the app's Car App Library objects by reflection, with nothing of Android's: a section's
 * items and a {@code CarColor}.
 */
final class CarValues {
  private static final int DARK_TEXT = 0xFF0E1114;

  private CarValues() {}

  /** The list behind a {@code ListDelegateImpl}, or null when it doesn't keep it as this expects. */
  static List<Object> ownItems(Object listDelegate) {
    try {
      Field stub = listDelegate.getClass().getDeclaredField("mStub");
      stub.setAccessible(true);
      Object remote = stub.get(listDelegate);
      Field content = remote.getClass().getDeclaredField("mContent");
      content.setAccessible(true);
      return new ArrayList<>((List<?>) content.get(remote));
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  /**
   * The items an {@code OnDoneCallback} call brings: {@code onSuccess} has them in a {@code
   * Bundleable}; {@code onFailure} has the reason there are none.
   */
  static List<Object> deliveredItems(String method, Object[] args)
      throws ReflectiveOperationException {
    List<Object> out = new ArrayList<>();
    Object bundleable = args == null || args.length == 0 ? null : args[0];
    if (bundleable == null) return out;
    Object value = bundleable.getClass().getMethod("get").invoke(bundleable);
    if (!"onSuccess".equals(method)) {
      System.err.println("car: the app did not send a section's items: " + value);
    } else if (value instanceof Iterable<?>) {
      for (Object item : (Iterable<?>) value) out.add(item);
    }
    return out;
  }

  /**
   * [carColor] on the simulator's dark car screen, or [otherwise] when there is none or it is
   * {@code CarColor.DEFAULT}.
   */
  static int color(Object carColor, int otherwise, int primary) {
    Object type = get(carColor, "getType");
    if (!(type instanceof Integer)) return otherwise;
    switch ((Integer) type) {
      case 0: // TYPE_CUSTOM
        Object dark = get(carColor, "getColorDark");
        return dark instanceof Integer ? (Integer) dark : otherwise;
      case 2: // TYPE_PRIMARY
        return primary;
      case 3: // TYPE_SECONDARY
        return 0xFFC58AF9;
      case 4: // TYPE_RED
        return 0xFFF28B82;
      case 5: // TYPE_GREEN
        return 0xFF81C995;
      case 6: // TYPE_BLUE
        return 0xFF8AB4F8;
      case 7: // TYPE_YELLOW
        return 0xFFFDD663;
      default:
        return otherwise;
    }
  }

  /** What is readable on [fill]: dark on a light colour, white on a dark one. */
  static int on(int fill) {
    int red = (fill >> 16) & 0xFF;
    int green = (fill >> 8) & 0xFF;
    int blue = fill & 0xFF;
    return red * 299 + green * 587 + blue * 114 > 140_000 ? DARK_TEXT : 0xFFFFFFFF;
  }

  /** [target]'s no-argument [getter], or null when it has none or [target] is null. */
  static Object get(Object target, String getter) {
    if (target == null) return null;
    try {
      return target.getClass().getMethod(getter).invoke(target);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }
}
