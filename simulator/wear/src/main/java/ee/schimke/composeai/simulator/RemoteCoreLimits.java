package ee.schimke.composeai.simulator;

import java.lang.reflect.Field;

/** Raises the limits Remote Compose's player keeps documents to ({@code core.Limits}). */
final class RemoteCoreLimits {
  static final int MAX_OP_COUNT = 200_000;
  static final int MAX_BITMAP_MEMORY_BYTES = 256 * 1024 * 1024;
  private static final int MAX_DECOMPRESSED_BYTES = 128 * 1024 * 1024;

  static void raise(Class<?> limitsType) {
    if (limitsType == null) return;
    raise(limitsType, "MAX_OP_COUNT", MAX_OP_COUNT);
    raise(limitsType, "MAX_BITMAP_MEMORY", MAX_BITMAP_MEMORY_BYTES);
    raise(limitsType, "MAX_DECOMPRESSED_SIZE", MAX_DECOMPRESSED_BYTES);
    enable(limitsType, "ENABLE_IMAGE_URLS");
    enable(limitsType, "ENABLE_IMAGE_FILES");
  }

  private static void raise(Class<?> owner, String name, int least) {
    try {
      Field field = owner.getField(name);
      if (field.getInt(null) < least) field.setInt(null, least);
    } catch (ReflectiveOperationException | RuntimeException ignored) {
      // A player without that limit.
    }
  }

  private static void enable(Class<?> owner, String name) {
    try {
      owner.getField(name).setBoolean(null, true);
    } catch (ReflectiveOperationException | RuntimeException ignored) {
      // A player without that switch.
    }
  }

  private RemoteCoreLimits() {}
}
