package ee.schimke.composeai.simulator.apksim.play.cast;

import static ee.schimke.composeai.simulator.apksim.play.cast.CastModule.ask;
import static ee.schimke.composeai.simulator.apksim.play.cast.CastModule.bundle;

import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.Locale;
import java.util.function.Consumer;

/** ISession: the state behind one Session object of the app's. */
final class CastSession extends ModuleBinder {
  private static final String PROXY = "com.google.android.gms.cast.framework.ISessionProxy";

  private enum State { NEW, CONNECTING, CONNECTED, SUSPENDED, ENDING, ENDED }

  private final String category;
  private final IBinder proxy;  // the Session
  private final CastSessions manager;
  private State state = State.NEW;
  private String id;
  private String route;
  private String device;
  private boolean stopsReceiver;

  CastSession(String category, String id, IBinder proxy, CastSessions manager) {
    super("com.google.android.gms.cast.framework.ISession");
    this.category = category;
    this.id = id;
    this.proxy = proxy;
    this.manager = manager;
  }

  /** The app's Session, wrapped. */
  IBinder wrapped() {
    return ask(proxy, PROXY, 1, p -> {}, Parcel::readStrongBinder, null);
  }

  String route() {
    return route;
  }

  /** The receiver's id. */
  String device() {
    return device;
  }

  String state() {
    return state.name().toLowerCase(Locale.ROOT);
  }

  boolean stopsReceiver() {
    return stopsReceiver;
  }

  boolean connected() {
    return state == State.CONNECTED;
  }

  boolean connecting() {
    return state == State.CONNECTING || state == State.SUSPENDED;
  }

  void start(String route, Bundle extras) {
    this.route = route;
    device = route.substring(route.lastIndexOf(':') + 1);
    state = State.CONNECTING;
    send(proxy, PROXY, 7, p -> bundle(p, extras));  // onStarting
    tell(2, p -> {});
    send(proxy, PROXY, 2, p -> bundle(p, extras));  // start
  }

  void update(Bundle extras) {
    send(proxy, PROXY, 9, p -> bundle(p, extras));
  }

  void end(boolean stop) {
    if (state == State.ENDING || state == State.ENDED) return;
    state = State.ENDING;
    tell(5, p -> {});
    send(proxy, PROXY, 4, p -> p.writeInt(stop ? 1 : 0));  // end, which says when it has
  }

  /** Without a word to the app. */
  void forget() {
    state = State.ENDED;
  }

  private void tell(int code, Consumer<Parcel> more) {
    if (manager != null) manager.tell(code, this, more);
  }

  private void started(String id) {
    if (state != State.CONNECTING) return;
    this.id = id;
    state = State.CONNECTED;
    tell(3, p -> p.writeString(id));
  }

  private void notStarted(int error) {
    if (state != State.CONNECTING) return;
    state = State.ENDED;
    if (manager != null) manager.over(this, 4, error);
  }

  private void ended(int error) {
    if (state == State.ENDED) return;
    state = State.ENDED;
    if (manager != null) manager.over(this, 6, error);
  }

  private void suspended(int reason) {
    if (state != State.CONNECTED) return;
    state = State.SUSPENDED;
    tell(10, p -> p.writeInt(reason));
  }

  private void resumed(boolean wasSuspended) {
    if (state != State.SUSPENDED) return;
    state = State.CONNECTED;
    tell(8, p -> p.writeInt(wasSuspended ? 1 : 0));
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 1 -> answer(reply, wrap(this));
      case 2 -> answer(reply, category);
      case 3 -> answer(reply, id);
      case 5 -> answer(reply, connected());
      case 6 -> answer(reply, state == State.CONNECTING);
      case 7 -> answer(reply, state == State.ENDING);
      case 8 -> answer(reply, state == State.ENDED || state == State.NEW);
      case 9 -> answer(reply, false);  // resuming
      case 10 -> answer(reply, state == State.SUSPENDED);
      // What a Session of the app's own says of itself.
      case 11 -> started(data.readString());
      case 12 -> notStarted(data.readInt());
      case 13 -> ended(data.readInt());
      case 14 -> resumed(data.readInt() != 0);
      case 15 -> ended(data.readInt());
      case 16 -> suspended(data.readInt());
      case 17 -> answer(reply, 12_451_000);
      case 18 -> answer(reply, 0);  // not begun by joining another's
      default -> {
        return false;
      }
    }
    return true;
  }

  /** The part of a session with a receiver. {@code launch} are LaunchOptions. */
  IBinder casts(String receiver, byte[] launch, boolean stopsReceiver, IBinder controller) {
    this.stopsReceiver = stopsReceiver;
    return new Casts(receiver, launch, controller);
  }

  /** ICastSession: it hears of the connection to the receiver, and says what to do with it. */
  private final class Casts extends ModuleBinder {
    private static final String CONTROLLER = "com.google.android.gms.cast.framework.ICastConnectionController";
    private final String receiver;
    private final byte[] launch;
    private final IBinder controller;

    Casts(String receiver, byte[] launch, IBinder controller) {
      super("com.google.android.gms.cast.framework.ICastSession");
      this.receiver = receiver;
      this.launch = launch;
      this.controller = controller;
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 1 -> {  // connected
          if (state == State.SUSPENDED) {
            send(controller, CONTROLLER, 1, p -> {  // join
              p.writeString(receiver);
              p.writeString(id);
            });
          } else if (state == State.CONNECTING) {
            send(controller, CONTROLLER, 2, p -> {
              p.writeString(receiver);
              p.writeInt(launch == null ? 0 : 1);
              if (launch != null) raw(p, launch);
            });
          }
        }
        case 2 -> suspended(data.readInt());
        case 3 -> {  // no connection, or no more
          SafeParcels.Fields result = SafeParcels.readArgument(data);
          failed(result == null ? 13 : result.integer(2, 13));
        }
        case 4 -> {  // the receiver app runs
          SafeParcels.readArgument(data);
          data.readString();  // what it says
          String session = data.readString();
          if (state == State.SUSPENDED) {
            resumed(true);
          } else {
            started(session);
          }
        }
        case 5 -> failed(data.readInt());
        case 6 -> {
          if (data.readInt() != 0 && id != null) send(controller, CONTROLLER, 3, p -> p.writeString(id));  // stop the receiver app
          disconnect(0);
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private void failed(int status) {
      if (state == State.ENDING || state == State.ENDED) return;
      disconnect(status);
      if (state == State.CONNECTING) {
        notStarted(status);
      } else {
        ended(status);
      }
    }

    private void disconnect(int status) {
      send(controller, CONTROLLER, 4, p -> p.writeInt(status));
    }

    private static void raw(Parcel p, byte[] bytes) {
      Parcel from = Parcel.obtain();
      try {
        from.unmarshall(bytes, 0, bytes.length);
        p.appendFrom(from, 0, from.dataSize());  // not the length of the bytes here
      } finally {
        from.recycle();
      }
    }
  }
}
