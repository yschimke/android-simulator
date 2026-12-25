package ee.schimke.composeai.simulator.apksim.play.cast;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.os.Parcel;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A made-up Chromecast: the receiver app it runs, its volume and its player. */
final class CastReceiver {
  static final String DEFAULT_APP = "CC1AD845";
  // Of CastStatusCodes.
  private static final int NETWORK_ERROR = 7;
  private static final int APPLICATION_NOT_RUNNING = 2005;
  private static final int CONNECTION_SUSPENDED = 2016;

  final String id;
  final String name;
  private final int number;
  private final CastPlayer player = new CastPlayer(this);
  /** The apps' connections to it. */
  private final List<CastController> connected = new ArrayList<>();
  private String app;  // null for none
  private String session;
  private double volume = 0.5;
  private boolean muted;
  private boolean suspended;

  CastReceiver(String id, String name, int number) {
    this.id = id;
    this.name = name;
    this.number = number;
  }

  /** A CastDevice. */
  void write(Parcel p) {
    int o = beginSafeParcel(p);
    writeStringField(p, 2, id);
    writeStringField(p, 3, "192.0.2." + (number % 250 + 1));  // an address of nobody's
    writeStringField(p, 4, name);
    writeStringField(p, 5, "Chromecast");
    writeStringField(p, 6, "05");
    writeIntField(p, 7, 8009);
    writeIntField(p, 9, 1 | 4);  // video and audio out
    writeIntField(p, 10, 0);
    finishSafeParcel(p, o);
  }

  String app() {
    return app;
  }

  double volume() {
    return volume;
  }

  boolean muted() {
    return muted;
  }

  CastPlayer player() {
    return player;
  }

  /** How the app's route to it stands: 0 disconnected, 1 connecting, 2 connected. */
  int connection() {
    return connected.isEmpty() ? 0 : app == null || suspended ? 1 : 2;
  }

  void connect(CastController c) {
    if (!connected.contains(c)) connected.add(c);
    Cast.changed();
    c.connected();
    c.device(this);
  }

  void leave(CastController c) {
    if (!connected.remove(c)) return;
    if (connected.isEmpty()) suspended = false;
    Cast.changed();
  }

  void launch(CastController c, String wanted, boolean relaunch) {
    int error = Cast.launchError();
    if (error != 0) {
      c.notStarted(error);
      return;
    }
    boolean runs = wanted.equals(app) && !relaunch;
    if (!runs) {
      ended(c);
      app = wanted;
      session = UUID.randomUUID().toString();
    }
    started(c, !runs);
  }

  /** {@code wanted} and {@code wantedSession} are null for any. */
  void join(CastController c, String wanted, String wantedSession) {
    if (app == null || wanted != null && !wanted.equals(app) || wantedSession != null && !wantedSession.equals(session)) {
      c.notStarted(APPLICATION_NOT_RUNNING);
      return;
    }
    started(c, false);
  }

  private void started(CastController c, boolean launched) {
    suspended = false;
    c.started(this, session, launched);
    Cast.changed();
    tell();
  }

  void stop(CastController by, String wantedSession) {
    if (app == null || wantedSession != null && !wantedSession.isEmpty() && !wantedSession.equals(session)) {
      by.stopped(APPLICATION_NOT_RUNNING);
      return;
    }
    ended(by);
    by.stopped(0);
    Cast.changed();
    tell();
  }

  private void ended(CastController by) {
    if (app == null) return;
    player.off();
    app = null;
    session = null;
    for (CastController c : List.copyOf(connected)) {
      if (c != by) c.ended();
    }
  }

  void volume(double level, boolean mute) {
    volume = Math.max(0, Math.min(1, level));
    muted = mute;
    Cast.changed();
    tell();
  }

  /** The receiver's and its app's status, to everyone connected. */
  void tell() {
    if (suspended) return;
    for (CastController c : List.copyOf(connected)) c.device(this);
  }

  /** False when the receiver app does not know {@code namespace}. */
  boolean hears(CastController from, String namespace, String text) {
    if (app == null || suspended) return false;
    if (namespace.equals(CastPlayer.NAMESPACE)) {
      player.receive(from, text);
    } else {
      Cast.heard(namespace, text);
    }
    return true;
  }

  /** A message to all who listen to {@code namespace}. False when nobody does. */
  boolean say(String namespace, String text) {
    boolean said = false;
    if (suspended) return false;
    for (CastController c : List.copyOf(connected)) said |= c.message(namespace, text);
    return said;
  }

  /** The network goes, or comes back. False when it had, or had not. */
  boolean suspend(boolean away) {
    if (away == suspended || connected.isEmpty()) return false;
    suspended = away;
    Cast.changed();
    for (CastController c : List.copyOf(connected)) {
      if (away) {
        c.suspended(CONNECTION_SUSPENDED);
      } else {
        c.connected();
        c.device(this);
      }
    }
    return true;
  }

  /** It is unplugged. */
  void gone() {
    List<CastController> were = List.copyOf(connected);
    off();
    for (CastController c : were) c.disconnected(NETWORK_ERROR);
  }

  void off() {
    connected.clear();
    player.off();
    app = null;
    suspended = false;
  }
}
