package ee.schimke.composeai.simulator.apksim.play.cast;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * What the Cast framework loads from Play services into the app (ICastDynamiteModule): the state behind CastContext,
 * SessionManager and each session.
 */
public class CastModule extends ModuleBinder {
  private static final int VERSION = 264_832_038;
  /** The app's CastContext, a static in the client and so there from test to test too. */
  private static ContextState context;

  protected CastModule() {
    super("com.google.android.gms.cast.framework.internal.ICastDynamiteModule");
  }

  /** Forgets the session, but not the app's context. */
  static void reset() {
    if (context != null) context.sessions.reset();
  }

  /** Null for none. */
  static CastSession session() {
    return context == null ? null : context.sessions.current();
  }

  /** As if the user chose {@code r}. False when the app has no route to it. */
  static boolean connect(CastReceiver r) {
    return context != null && context.sessions.choose(r.id);
  }

  static void disconnect() {
    if (context != null) context.sessions.end(true, false);
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 1 -> {
        Context app = (Context) unwrap(data.readStrongBinder());
        String receiver = string(readArgument(data), 2);
        IBinder router = data.readStrongBinder();
        context = new ContextState((Application) app.getApplicationContext(), router, receiver, providers(data));
        answer(reply, context);
      }
      case 2 -> {
        String category = data.readString();
        String id = data.readString();
        answer(reply, new CastSession(category, id, data.readStrongBinder(), context == null ? null : context.sessions));
      }
      case 3 -> {
        SafeParcels.Fields options = readArgument(data);
        SafeParcels.Fields launch = options == null ? null : options.object(5);
        CastSession session = (CastSession) unwrap(data.readStrongBinder());
        answer(reply, session.casts(string(options, 2), launch == null ? null : launch.marshall(),
            options != null && options.integer(4, 0) != 0, data.readStrongBinder()));
      }
      case 5 -> answer(reply, new Reconnection());
      case 6, 7 -> {
        if (code == 7) data.readStrongBinder();  // the context
        data.readStrongBinder();  // the task
        data.readStrongBinder();  // who hears of its progress
        answer(reply, new Pictures(data.readInt(), data.readInt()));
      }
      case 8 -> answer(reply, VERSION);
      default -> {
        return false;
      }
    }
    return true;
  }

  private static String string(SafeParcels.Fields f, int field) {
    return f == null ? null : f.string(field);
  }

  private static Map<String, IBinder> providers(Parcel data) {
    Map<String, IBinder> all = data.readHashMap(null);
    return all == null ? Map.of() : all;
  }

  /** Calls the client and reads its answer; {@code absent} when it has no such call. */
  static <T> T ask(IBinder of, String descriptor, int code, Consumer<Parcel> arguments, Function<Parcel, T> answer, T absent) {
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(descriptor);
      arguments.accept(data);
      if (!of.transact(code, data, reply, 0)) return absent;
      reply.readException();
      return answer.apply(reply);
    } catch (RemoteException gone) {
      return absent;
    } finally {
      data.recycle();
      reply.recycle();
    }
  }

  static void bundle(Parcel p, Bundle b) {
    p.writeInt(b == null ? 0 : 1);
    if (b != null) b.writeToParcel(p, 0);
  }

  /** ICastContext. */
  private static final class ContextState extends ModuleBinder implements Application.ActivityLifecycleCallbacks {
    private static final String VISIBILITY = "com.google.android.gms.cast.framework.IAppVisibilityListener";
    final CastSessions sessions;
    private final List<IBinder> visibility = new ArrayList<>();
    private final Set<Activity> started = new HashSet<>();

    ContextState(Application app, IBinder router, String receiver, Map<String, IBinder> providers) {
      super("com.google.android.gms.cast.framework.ICastContext");
      sessions = new CastSessions(router, app.getClassLoader());
      sessions.look(receiver, providers);
      app.registerActivityLifecycleCallbacks(this);
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 1 -> {
          reply.writeNoException();
          bundle(reply, sessions.selector());
        }
        case 3 -> {
          IBinder listener = data.readStrongBinder();
          visibility.add(listener);
          send(listener, VISIBILITY, 2, p -> {});  // it is started in the foreground
        }
        case 4 -> visibility.remove(data.readStrongBinder());
        case 5 -> answer(reply, sessions);
        case 6 -> answer(reply, new Discovery());
        case 11 -> {
          String receiver = data.readString();
          sessions.look(receiver, providers(data));
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private void visible(boolean front) {
      for (IBinder listener : visibility) send(listener, VISIBILITY, front ? 2 : 3, p -> {});
    }

    @Override
    public void onActivityStarted(Activity a) {
      if (started.add(a) && started.size() == 1) visible(true);
    }

    @Override
    public void onActivityStopped(Activity a) {
      started.remove(a);
      if (started.isEmpty()) visible(false);
    }

    @Override
    public void onActivityCreated(Activity a, Bundle state) {}

    @Override
    public void onActivityResumed(Activity a) {}

    @Override
    public void onActivityPaused(Activity a) {}

    @Override
    public void onActivitySaveInstanceState(Activity a, Bundle state) {}

    @Override
    public void onActivityDestroyed(Activity a) {}
  }

  /** IDiscoveryManager, which the framework only hands back. */
  private static final class Discovery extends ModuleBinder {
    Discovery() {
      super("com.google.android.gms.cast.framework.IDiscoveryManager");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      return code == 5 && answer(reply, wrap(this));
    }
  }

  /** IReconnectionService: sessions are not taken up again when the app is. */
  private static final class Reconnection extends ModuleBinder {
    Reconnection() {
      super("com.google.android.gms.cast.framework.IReconnectionService");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      return switch (code) {
        case 1, 4 -> true;
        case 2 -> answer(reply, 2);  // START_NOT_STICKY
        case 3 -> answer(reply, (IBinder) null);
        default -> false;
      };
    }
  }

  /** IFetchBitmapTask: the pictures of the notification and the app's players, called from a thread of the client's. */
  private static final class Pictures extends ModuleBinder {
    private static final int TIMEOUT = 10_000;
    private static final int MOST = 8 << 20;
    private final int width;
    private final int height;

    Pictures(int width, int height) {
      super("com.google.android.gms.cast.framework.media.internal.IFetchBitmapTask");
      this.width = width;
      this.height = height;
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      if (code != 1) return false;
      Bitmap b = data.readInt() == 0 ? null : fetch(Uri.CREATOR.createFromParcel(data));
      reply.writeNoException();
      reply.writeInt(b == null ? 0 : 1);
      if (b != null) b.writeToParcel(reply, 0);
      return true;
    }

    private Bitmap fetch(Uri from) {
      try {
        if (!"http".equalsIgnoreCase(from.getScheme()) && !"https".equalsIgnoreCase(from.getScheme())) throw new IOException("not a web address");
        URLConnection c = PlayServices.context().openConnection(URI.create(from.toString()).toURL());
        c.setConnectTimeout(TIMEOUT);
        c.setReadTimeout(TIMEOUT);
        byte[] bytes;
        try (InputStream in = c.getInputStream()) {
          bytes = in.readNBytes(MOST);
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        o.inJustDecodeBounds = false;
        o.inSampleSize = 1;
        while (width > 0 && height > 0 && o.outWidth / (o.inSampleSize * 2) >= width && o.outHeight / (o.inSampleSize * 2) >= height) o.inSampleSize *= 2;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
      } catch (IOException | RuntimeException e) {
        System.err.println("[apksim] cast: no picture from " + from + ": " + e);
        return null;
      }
    }
  }
}
