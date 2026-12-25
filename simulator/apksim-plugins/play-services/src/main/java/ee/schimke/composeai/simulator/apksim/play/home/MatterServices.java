package ee.schimke.composeai.simulator.apksim.play.home;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeListField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeLongField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeParcelableField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** The two services around a Matter device: its own on the network, and the app's that adds it to the app's network. */
final class MatterServices {
  /** The one every test device has. */
  static final int TEST_PASSCODE = 20202021;
  private static final String RESOLVED = "com.google.android.gms.home.internal.IResolveServiceCallback";
  private static final int TIMEOUT = 15;

  private MatterServices() {}

  // On the network.

  /** A device's DNS-SD service, as the command describes it. */
  record Found(String instance, String type, String address, int port, List<String> records) {
    static Found of(String[] a, int from) {
      if (a.length < from + 3 || !a[from + 2].matches("[1-9][0-9]{0,4}") || !a[from + 1].matches("[0-9.]+|[0-9A-Fa-f.:]+:[0-9A-Fa-f.:]*(%[0-9]+)?")) return null;
      List<String> records = List.of(a).subList(from + 3, a.length);
      int port = Integer.parseInt(a[from + 2]);
      return port > 0xFFFF || records.stream().anyMatch(r -> r.indexOf('=') < 1) ? null : new Found(a[from], null, a[from + 1], port, records);
    }

    Found of(String type) {
      return new Found(instance, type, address, port, records);
    }

    @Override
    public String toString() {
      return instance + " " + address + " " + port + (records.isEmpty() ? "" : " " + String.join(" ", records));
    }
  }

  static void resolve(String instance, String type, IBinder callback) {
    Found found = Home.service(instance, type);
    if (found == null) {
      GmsBinder.send(callback, RESOLVED, 2, p -> {
        p.writeInt(1);
        GmsBinder.writeStatus(p, TIMEOUT, "No such service on the made-up network.", null);
      });
      return;
    }
    GmsBinder.send(callback, RESOLVED, 1, p -> {
      p.writeInt(1);
      int result = beginSafeParcel(p);
      writeParcelableField(p, 1, out -> {
        int info = beginSafeParcel(out);  // DnsSdServiceInfo
        writeListField(out, 1, found.records(), (at, record) -> {
          int txt = beginSafeParcel(at);
          writeStringField(at, 1, record.substring(0, record.indexOf('=')));
          writeStringField(at, 2, record.substring(record.indexOf('=') + 1));
          finishSafeParcel(at, txt);
        });
        writeListField(out, 2, List.of(found), (at, f) -> writeLocation(at, f.address(), f.port()));
        writeStringField(out, 3, found.instance());
        writeStringField(out, 4, found.type());
        finishSafeParcel(out, info);
      });
      finishSafeParcel(p, result);
    });
  }

  private static void writeLocation(Parcel p, String address, int port) {
    int o = beginSafeParcel(p);
    writeIntField(p, 2, port);
    writeStringField(p, 3, address);
    finishSafeParcel(p, o);
  }

  // The app's.

  private static final String SERVICE = "com.google.android.gms.home.internal.ICommissioningService";
  private static final String SERVICE_CALLBACK = "com.google.android.gms.home.internal.ICommissioningServiceCallback";
  /** Ours: an app that never answers would otherwise hang without a word. */
  private static final long PATIENCE_MS = 60_000;
  private static final List<Connection> running = new ArrayList<>();

  /**
   * Has the app's CommissioningService add {@code device}. It is told where the device is, an address that is nobody's,
   * and says that it is done, with its own names and token, or what error there was.
   */
  static void commission(Application app, ComponentName service, MatterDevice device, int passcode, Consumer<MatterDevice> done, IntConsumer failed) {
    Connection c = new Connection(app, device, passcode, done, failed);
    synchronized (running) {
      running.add(c);
    }
    if (!app.bindService(new Intent().setComponent(service), c, Context.BIND_AUTO_CREATE)) {
      c.fail("there is no service " + service.flattenToShortString());
    } else {
      c.main.postDelayed(c.tooLate, PATIENCE_MS);
    }
  }

  static void stop() {
    synchronized (running) {
      for (Connection c : running) {
        c.over = true;
        c.main.removeCallbacksAndMessages(null);
      }
      running.clear();
    }
  }

  private static final class Connection implements ServiceConnection {
    private static final int INTERNAL_ERROR = 8;
    final Handler main = new Handler(Looper.getMainLooper());
    final Runnable tooLate = () -> fail("the app's service did not answer within " + PATIENCE_MS / 1000 + " seconds");
    private final Application app;
    private final MatterDevice device;
    private final int passcode;
    private final Consumer<MatterDevice> done;
    private final IntConsumer failed;
    private volatile boolean over;

    Connection(Application app, MatterDevice device, int passcode, Consumer<MatterDevice> done, IntConsumer failed) {
      this.app = app;
      this.device = device;
      this.passcode = passcode;
      this.done = done;
      this.failed = failed;
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
      // The app's service hears nobody else.
      PlayServices.context().callAs(GmsPackages.GMS, () -> request(name, service));
    }

    private void request(ComponentName name, IBinder service) {
      try {
        call(service, 2, p -> p.writeStrongBinder(new Answers()));
        call(service, 1, p -> {
          p.writeInt(1);
          int o = beginSafeParcel(p);  // CommissioningRequestMetadata
          writeParcelableField(p, 1, out -> writeLocation(out, "192.0.2.10", 5540));
          writeLongField(p, 2, passcode);
          writeParcelableField(p, 3, device::write);
          finishSafeParcel(p, o);
        });
      } catch (RemoteException | RuntimeException e) {
        fail(name.flattenToShortString() + " does not take the request: " + e);
      }
    }

    /** One call, with what the app's service throws. */
    private static void call(IBinder service, int code, Consumer<Parcel> arguments) throws RemoteException {
      Parcel data = Parcel.obtain();
      Parcel reply = Parcel.obtain();
      try {
        data.writeInterfaceToken(SERVICE);
        arguments.accept(data);
        if (!service.transact(code, data, reply, 0)) throw new RemoteException("it is no CommissioningService");
        reply.readException();
      } finally {
        data.recycle();
        reply.recycle();
      }
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
      fail("the app's service is gone");
    }

    @Override
    public void onNullBinding(ComponentName name) {
      fail(name.flattenToShortString() + " has no Binder");
    }

    void fail(String why) {
      System.err.println("[apksim] Matter: " + why);
      end(() -> failed.accept(INTERNAL_ERROR));
    }

    /** Its first answer, on the main thread. */
    private void end(Runnable then) {
      main.post(() -> {
        if (over) return;
        over = true;
        main.removeCallbacks(tooLate);
        synchronized (running) {
          running.remove(this);
        }
        app.unbindService(this);
        then.run();
      });
    }

    /** ICommissioningServiceCallback: the app calls it from a thread of its own, and reads 0 for a yes. */
    private final class Answers extends Binder {
      Answers() {
        attachInterface(null, SERVICE_CALLBACK);
      }

      @Override
      protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code != 2 && code != 3) return super.onTransact(code, data, reply, flags);
        data.enforceInterface(SERVICE_CALLBACK);
        if (code == 2) {
          SafeParcels.Fields f = readArgument(data);
          List<SafeParcels.Fields> rooms = f.objects(1);
          MatterDevice named = device.as(f.string(2), rooms.isEmpty() ? null : rooms.get(0).string(1), f.string(3));
          end(() -> done.accept(named));
        } else {
          int error = data.readInt();
          System.err.println("[apksim] Matter: the app's service says error " + error);
          end(() -> failed.accept(error));
        }
        reply.writeNoException();
        reply.writeInt(0);
        return true;
      }
    }
  }
}
