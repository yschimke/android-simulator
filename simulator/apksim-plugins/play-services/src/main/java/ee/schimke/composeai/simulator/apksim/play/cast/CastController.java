package ee.schimke.composeai.simulator.apksim.play.cast;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeBoolField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeDoubleField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeParcelableField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Play services' connection to one receiver (ICastDeviceController), by which a CastSession launches the receiver app
 * and talks to it. The client calls it from a thread of its own.
 */
final class CastController extends GmsBinder {
  private static final String LISTENER = "com.google.android.gms.cast.internal.ICastDeviceControllerListener";
  private static final String DEVICE = "com.google.android.gms.cast.EXTRA_CAST_DEVICE";
  private static final int SERVICE = 10;
  private static final int NOT_CONNECTED = 2001;  // INVALID_REQUEST

  private final Application app;
  private final String device;  // null until a client asks for one
  private final Handler main = new Handler(Looper.getMainLooper());
  // On the main thread.
  private final Set<String> namespaces = new HashSet<>();
  private IBinder listener;

  CastController(Application app, String device) {
    super("com.google.android.gms.cast.internal.ICastDeviceController", List.of("cxless_client_minimal 1", "cxless_caf_control 1"));
    this.app = app;
    this.device = device;
  }

  @Override
  public GmsBinder service(Parcel request) {
    SafeParcels.Fields r = SafeParcels.readArgument(request);
    if (r == null || r.integer(2, 0) != SERVICE) return new Settings();
    Bundle extras = r.bundle(7, app.getClassLoader());
    Parcelable wanted = extras == null ? null : extras.getParcelable(DEVICE);
    if (wanted == null) return new CastController(app, null);
    return new CastController(app, SafeParcels.read(SafeParcels.bytes(p -> wanted.writeToParcel(p, 0))).string(2));
  }

  /** The service of the same name that tells a client about Play services' settings: it has none for it. */
  private static final class Settings extends GmsBinder {
    Settings() {
      super("com.google.android.gms.cast.internal.ICastService", List.of());
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      return false;
    }
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 1, 4 -> on(r -> r.leave(this));  // disconnect, leaveApplication
      case 5 -> {
        String session = data.readString();
        on(r -> r.stop(this, session));
      }
      case 6 -> on(r -> device(r));
      case 7 -> {
        double level = data.readDouble();
        on(r -> r.volume(level, r.muted()));
      }
      case 8 -> {
        boolean mute = data.readInt() != 0;
        on(r -> r.volume(r.volume(), mute));
      }
      case 9 -> {
        String namespace = data.readString();
        String text = data.readString();
        long id = data.readLong();
        on(r -> {
          if (r.hears(this, namespace, text)) {
            tell(11, p -> {
              p.writeString(namespace);
              p.writeLong(id);
            });
          } else {
            tell(10, p -> {
              p.writeString(namespace);
              p.writeLong(id);
              p.writeInt(NOT_CONNECTED);
            });
          }
        });
      }
      case 11 -> {
        String namespace = data.readString();
        main.post(() -> namespaces.add(namespace));
      }
      case 12 -> {
        String namespace = data.readString();
        main.post(() -> namespaces.remove(namespace));
      }
      case 13 -> {
        String wanted = data.readString();
        SafeParcels.Fields options = SafeParcels.readArgument(data);
        boolean relaunch = options != null && options.integer(2, 0) != 0;
        on(r -> r.launch(this, wanted, relaunch));
      }
      case 14 -> {
        String wanted = data.readString();
        String session = data.readString();
        on(r -> r.join(this, wanted, session));
      }
      case 17 -> main.post(() -> {
        CastReceiver r = device == null ? null : Cast.receiver(device);
        if (r == null) {
          status(14, 7);  // NETWORK_ERROR
        } else {
          r.connect(this);
        }
      });
      case 18 -> {
        IBinder given = data.readStrongBinder();
        main.post(() -> listener = given);
      }
      case 19 -> main.post(() -> listener = null);
      default -> {
        return false;
      }
    }
    return true;
  }

  private void on(Consumer<CastReceiver> action) {
    main.post(() -> {
      CastReceiver r = device == null ? null : Cast.receiver(device);
      if (r != null) action.accept(r);
    });
  }

  private void tell(int code, Consumer<Parcel> arguments) {
    if (listener != null) send(listener, LISTENER, code, arguments);
  }

  private void status(int code, int status) {
    tell(code, p -> p.writeInt(status));
  }

  void connected() {
    status(14, 0);
  }

  void suspended(int reason) {
    status(15, reason);
  }

  void disconnected(int reason) {
    status(1, reason);
  }

  void notStarted(int error) {
    status(3, error);
  }

  void stopped(int status) {
    status(8, status);
  }

  /** The receiver app is stopped, by another. */
  void ended() {
    status(9, 0);
  }

  void started(CastReceiver r, String session, boolean launched) {
    tell(2, p -> {
      p.writeInt(1);
      metadata(p, r);
      p.writeString(r.player().says());
      p.writeString(session);
      p.writeInt(launched ? 1 : 0);
    });
  }

  /** What the receiver and its app say of themselves. */
  void device(CastReceiver r) {
    tell(12, p -> {
      p.writeInt(1);
      int o = beginSafeParcel(p);
      writeStringField(p, 2, r.app() == null ? null : r.player().says());
      finishSafeParcel(p, o);
    });
    tell(13, p -> {
      p.writeInt(1);
      int o = beginSafeParcel(p);
      writeDoubleField(p, 2, r.volume());
      writeBoolField(p, 3, r.muted());
      writeIntField(p, 4, 1);  // the active input
      if (r.app() != null) writeParcelableField(p, 5, out -> metadata(out, r));
      writeIntField(p, 6, 0);  // not in standby
      writeDoubleField(p, 8, 0.05);
      finishSafeParcel(p, o);
    });
  }

  boolean message(String namespace, String text) {
    if (listener == null || !namespaces.contains(namespace)) return false;
    tell(5, p -> {
      p.writeString(namespace);
      p.writeString(text);
    });
    return true;
  }

  /** An ApplicationMetadata. */
  private void metadata(Parcel p, CastReceiver r) {
    Set<String> known = new java.util.TreeSet<>(namespaces);
    known.add(CastPlayer.NAMESPACE);
    int o = beginSafeParcel(p);
    writeStringField(p, 2, r.app());
    writeStringField(p, 3, r.app().equals(CastReceiver.DEFAULT_APP) ? "Default Media Receiver" : "Receiver " + r.app());
    writeParcelableField(p, 5, out -> out.writeStringList(List.copyOf(known)));
    finishSafeParcel(p, o);
  }
}
