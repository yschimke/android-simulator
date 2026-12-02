package ee.schimke.composeai.simulator;

import android.content.Context;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Wear SDK services that simulator plugins add to {@code com.google.wear.Sdk.getWearManager}. The
 * built-in ones (ambient, remote interactions, watch face push) stay in {@code Sdk}; a plugin such
 * as {@code wear-complications} registers its manager's class here from a startup hook, and the
 * app's {@code getWearManager(context, type)} then gets what the factory returns for its context
 * (null when the factory declines, as the platform answers for a service it does not have).
 */
public final class WearManagers {

  private static final Map<Class<?>, Function<Context, ?>> FACTORIES = new ConcurrentHashMap<>();

  private WearManagers() {}

  /** Makes {@code getWearManager(context, type)} answer with {@code factory.apply(context)}. */
  public static <T> void register(Class<T> type, Function<Context, ? extends T> factory) {
    FACTORIES.put(type, factory);
  }

  /** Removes a registration, for tests and plugin shutdown. */
  public static void unregister(Class<?> type) {
    FACTORIES.remove(type);
  }

  /** The registered manager of {@code type} for {@code context}, or null. */
  public static <T> T get(Context context, Class<T> type) {
    Function<Context, ?> factory = FACTORIES.get(type);
    if (factory == null) return null;
    Object manager = factory.apply(context);
    return manager == null ? null : type.cast(manager);
  }
}
