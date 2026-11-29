package ee.schimke.composeai.simulator.net;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What the app's sockets did while the network inspector records, for its NetLog export: each
 * connect (with the host, the address it reached and the local address it got, or its failure), the
 * bytes sent and received, and the close. Kept as plain records, the last {@link #MAX_EVENTS},
 * outside the sandbox with the socket seam that reports them.
 */
public final class SocketLog {

  /** The same switch as the network inspector's ({@code --inspect-network}). */
  static final String RECORD_PROPERTY = "composeai.simulator.inspectNetwork";

  static final int MAX_EVENTS = 50_000;

  /** What happened to a socket. */
  public enum Kind {
    CONNECT_START,
    CONNECTED,
    CONNECT_FAILED,
    SENT,
    RECEIVED,
    CLOSED,
    CUT
  }

  /**
   * One event of socket [socket] at [nanos] ({@link HostClock#nanos}). [host], [remote] and [local]
   * are set on connect events, [bytes] on data events, [error] on a failed connect.
   */
  public record Event(
      long nanos,
      long socket,
      Kind kind,
      String host,
      String remote,
      String local,
      int bytes,
      String error) {}

  private static volatile boolean recording = Boolean.getBoolean(RECORD_PROPERTY);
  private static final AtomicLong ids = new AtomicLong();
  private static final ArrayDeque<Event> events = new ArrayDeque<>();

  private SocketLog() {}

  /** Turns recording on or off, as the network inspector's does. */
  public static void record(boolean on) {
    recording = on;
  }

  public static boolean recording() {
    return recording;
  }

  /** The events kept, oldest first. */
  public static List<Event> events() {
    synchronized (events) {
      return new ArrayList<>(events);
    }
  }

  public static void clear() {
    synchronized (events) {
      events.clear();
    }
  }

  /** A new socket's id, or 0 while not recording (its events are then never kept). */
  static long open() {
    return recording ? ids.incrementAndGet() : 0;
  }

  static void add(
      long socket, Kind kind, String host, String remote, String local, int bytes, String error) {
    if (socket == 0 || !recording) return;
    Event event = new Event(HostClock.nanos(), socket, kind, host, remote, local, bytes, error);
    synchronized (events) {
      events.addLast(event);
      while (events.size() > MAX_EVENTS) events.removeFirst();
    }
  }
}
