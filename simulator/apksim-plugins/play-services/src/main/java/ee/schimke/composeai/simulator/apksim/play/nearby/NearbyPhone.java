package ee.schimke.composeai.simulator.apksim.play.nearby;

import android.os.IBinder;
import java.nio.charset.StandardCharsets;

/** A made-up phone near this one, which runs the app too. */
final class NearbyPhone {
  /** Four letters and digits, as Play services makes them for each run of the app over there, or what the command gave. */
  final String id;
  final String name;
  /** The service it advertises, null for any the app looks for. */
  final String service;

  /** Whether the app's discovery, as it runs now, was told of it. */
  boolean found;
  /** Whether one ever was: the app may stop looking before it asks for the connection. */
  boolean known;
  /** Of the connection, from the request on: the app's ConnectionLifecycleCallback, null without one. */
  IBinder lifecycle;
  /** The app's PayloadCallback, once it has accepted. */
  IBinder payloads;
  /** Whether the other side has accepted. */
  boolean accepted;
  /** Whether it says no once the app has answered. */
  boolean refuses;
  boolean connected;

  NearbyPhone(String id, String name, String service) {
    this.id = id;
    this.name = name;
    this.service = service;
  }

  byte[] info() {
    return name.getBytes(StandardCharsets.UTF_8);
  }

  boolean pending() {
    return lifecycle != null && !connected;
  }

  /** There is no connection, nor one asked for. */
  void apart() {
    lifecycle = null;
    payloads = null;
    accepted = false;
    refuses = false;
    connected = false;
  }

  @Override
  public String toString() {
    String is = connected ? "connected" : payloads != null ? "to accept" : lifecycle != null ? "asked" : found || known ? "found" : "near";
    return id + " \"" + name + "\" " + is;
  }
}
