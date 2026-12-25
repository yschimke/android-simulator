package ee.schimke.composeai.simulator.apksim.play.maps;

import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import java.util.function.Consumer;
import java.util.function.Function;

/** One of the map's interfaces. A call that is not answered gives the client 0, false or null. */
abstract class MapsBinder extends ModuleBinder {
  static final String MAPS = "com.google.android.gms.maps.internal.";
  static final String MODEL = "com.google.android.gms.maps.model.internal.";

  MapsBinder(String descriptor) {
    super(descriptor);
  }

  static boolean answer(Parcel reply, LatLng value) {
    reply.writeNoException();
    value.write(reply);
    return true;
  }

  /** Calls a listener of the client's, and reads what it says. */
  static <T> T ask(IBinder listener, String name, int code, Consumer<Parcel> arguments, Function<Parcel, T> answer) {
    return askAs(listener, MAPS + name, code, arguments, answer);
  }

  static <T> T askAs(IBinder listener, String descriptor, int code, Consumer<Parcel> arguments, Function<Parcel, T> answer) {
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(descriptor);
      arguments.accept(data);
      listener.transact(code, data, reply, 0);
      reply.setDataPosition(0);
      reply.readException();
      return answer.apply(reply);
    } catch (RemoteException e) {
      throw new IllegalStateException(e);
    } finally {
      data.recycle();
      reply.recycle();
    }
  }
}
