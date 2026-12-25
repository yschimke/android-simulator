package ee.schimke.composeai.simulator.apksim.play.gms;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;

/**
 * An interface of a module that a client loads from Play services into its own process, such as the map or the ads:
 * objects cross as they are, in a wrapper.
 */
public abstract class ModuleBinder extends GmsBinder {
  public ModuleBinder(String descriptor) {
    super(descriptor, List.of());
  }

  @Override
  public final boolean isService() {
    return false;
  }

  // Answers. A call without one needs nothing written.

  public static boolean answer(Parcel reply, boolean value) {
    return answer(reply, value ? 1 : 0);
  }

  public static boolean answer(Parcel reply, int value) {
    reply.writeNoException();
    reply.writeInt(value);
    return true;
  }

  public static boolean answer(Parcel reply, float value) {
    reply.writeNoException();
    reply.writeFloat(value);
    return true;
  }

  public static boolean answer(Parcel reply, String value) {
    reply.writeNoException();
    reply.writeString(value);
    return true;
  }

  public static boolean answer(Parcel reply, IBinder value) {
    reply.writeNoException();
    reply.writeStrongBinder(value);
    return true;
  }

  /** An object for the client, which finds it in the only field of its Binder. */
  private static final class Wrapped extends Binder {
    private final Object object;

    Wrapped(Object object) {
      this.object = object;
    }
  }

  /** Never null, also for a null object: the client opens it without looking. */
  public static IBinder wrap(Object object) {
    return new Wrapped(object);
  }

  /** The object in a wrapper, the client's or one from {@link #wrap}. */
  public static Object unwrap(IBinder wrapper) {
    if (wrapper == null) return null;
    if (wrapper instanceof Wrapped w) return w.object;
    for (Field f : wrapper.getClass().getDeclaredFields()) {
      if (f.isSynthetic() || Modifier.isStatic(f.getModifiers())) continue;
      try {
        f.setAccessible(true);
        return f.get(wrapper);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
    }
    return null;
  }
}
