package ee.schimke.composeai.simulator;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import org.json.JSONArray;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBluetoothSocket;

/**
 * RFCOMM sockets between the app and a classic Bluetooth device the test plays (a headset's vendor
 * control channel, a serial-port device): a socket's {@code connect()} succeeds when the device is
 * connected then and offers the service (its {@code rfcomm} services, or its service UUIDs), and
 * fails otherwise as a device's does, with {@code IOException: read failed, socket might closed or
 * timeout}. Only a connected socket is the test's: a socket created and never connected receives
 * nothing.
 *
 * <p>A connected socket's bytes are the test's: what the app writes is an {@code rfcomm} event
 * ({@code op: write}, hex {@code value}, the {@code socket} id), as it arrives; {@code bluetooth
 * rfcomm} writes into what the app reads, and {@code bluetooth rfcommClose} closes the channel (both
 * directions end). The app closing its socket is {@code op: close}. A write is queued, in order,
 * on a worker of the socket's own, so an app that stops reading fills its pipe without holding up
 * the simulator. {@code rfcommClose} lets what is queued reach the pipe first (for up to a second),
 * and a device going away discards it.
 */
final class BluetoothRfcomm {

  private final Protocol protocol;
  private final BiPredicate<BluetoothDevice, UUID> offers;
  private final List<Link> links = new ArrayList<>();
  private int nextId = 1;

  private static final class Link {
    final int id;
    final BluetoothDevice device;
    final UUID uuid;
    final ShadowBluetoothSocket shadow;
    /** Writes into what the app reads, in order: a full pipe blocks this thread, not the caller. */
    final ExecutorService feeder;
    boolean closed;

    Link(int id, BluetoothDevice device, UUID uuid, ShadowBluetoothSocket shadow) {
      this.id = id;
      this.device = device;
      this.uuid = uuid;
      this.shadow = shadow;
      this.feeder =
          Executors.newSingleThreadExecutor(
              r -> {
                Thread t = new Thread(r, "rfcomm-feed-" + id);
                t.setDaemon(true);
                return t;
              });
    }
  }

  BluetoothRfcomm(Protocol protocol, BiPredicate<BluetoothDevice, UUID> offers) {
    this.protocol = protocol;
    this.offers = offers;
  }

  /**
   * At the app's {@code connect()}: whether [device] takes a connection to [uuid] now. A refusal is
   * an {@code rfcomm} event ({@code op: refused}); the socket's {@code connect()} then fails.
   */
  boolean accepts(BluetoothDevice device, UUID uuid) {
    if (offers.test(device, uuid)) return true;
    event("refused", device, uuid, -1, null);
    return false;
  }

  /** The app's socket to [uuid] on [device] connected: from now on it is the test's to answer. */
  void connected(BluetoothDevice device, UUID uuid, BluetoothSocket socket) {
    ShadowBluetoothSocket shadow = Shadow.extract(socket);
    Link link;
    synchronized (links) {
      link = new Link(nextId++, device, uuid, shadow);
      links.add(link);
    }
    event("open", device, uuid, link.id, null);
    Thread reader = new Thread(() -> read(link), "rfcomm-" + link.id);
    reader.setDaemon(true);
    reader.start();
  }

  /** Forwards what the app writes, as it arrives, until the app closes the socket. */
  private void read(Link link) {
    InputStream sink = link.shadow.getOutputStreamSink();
    byte[] buffer = new byte[4096];
    try {
      while (true) {
        int n = sink.read(buffer);
        if (n < 0) break;
        if (n == 0) continue;
        synchronized (links) {
          if (link.closed) break;
        }
        byte[] value = java.util.Arrays.copyOf(buffer, n);
        event("write", link.device, link.uuid, link.id, AdvertisingData.hex(value));
      }
    } catch (IOException e) {
      // The app closed its socket, or the pipe's writer went away.
    }
    synchronized (links) {
      if (link.closed) return;
      link.closed = true;
    }
    link.feeder.shutdownNow();
    event("close", link.device, link.uuid, link.id, null);
  }

  /** {@code bluetooth rfcomm}: [value] into what the app reads on [address]'s socket. */
  int write(String address, Integer socketId, byte[] value) {
    Link link = find(address, socketId);
    OutputStream feeder = link.shadow.getInputStreamFeeder();
    link.feeder.execute(
        () -> {
          try {
            feeder.write(value);
            feeder.flush();
          } catch (IOException e) {
            // The socket closed (or the wait for the app to read was interrupted by closing it).
          }
        });
    return link.id;
  }

  /**
   * {@code bluetooth rfcommClose}: the device closes the channel, which ends both directions as an
   * RFCOMM disconnect does: the app's reads return -1, its writes fail, and the reader stops.
   */
  int close(String address, Integer socketId) {
    Link link = find(address, socketId);
    // What the device sent before closing reaches the pipe first, unless the app isn't reading.
    link.feeder.shutdown();
    try {
      link.feeder.awaitTermination(1, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return drop(link);
  }

  /** The device went: both directions end, the app's reads return -1 and its writes fail. */
  private int drop(Link link) {
    Object shadow = link.shadow;
    if (shadow instanceof ee.schimke.composeai.simulator.shadows.SimulatorShadowBluetoothSocket) {
      ((ee.schimke.composeai.simulator.shadows.SimulatorShadowBluetoothSocket) shadow).endStreams();
    } else {
      try {
        link.shadow.getInputStreamFeeder().close();
      } catch (IOException e) {
        // Already closed.
      }
    }
    try {
      link.shadow.getOutputStreamSink().close();
    } catch (IOException e) {
      // Already closed.
    }
    return finish(link);
  }

  private int finish(Link link) {
    synchronized (links) {
      // Reported once, whichever side ends it first: here, or the reader seeing the app close.
      if (link.closed) return link.id;
      link.closed = true;
    }
    // A write still waiting for the app to read is interrupted; queued ones are dropped.
    link.feeder.shutdownNow();
    event("close", link.device, link.uuid, link.id, null);
    return link.id;
  }

  /** The device went away: its sockets end. */
  void disconnected(BluetoothDevice device) {
    List<Link> ending = new ArrayList<>();
    synchronized (links) {
      for (Link l : links) {
        if (!l.closed && l.device.getAddress().equalsIgnoreCase(device.getAddress())) ending.add(l);
      }
    }
    for (Link l : ending) {
      drop(l);
    }
  }

  private Link find(String address, Integer socketId) {
    synchronized (links) {
      for (int i = links.size() - 1; i >= 0; i--) {
        Link l = links.get(i);
        if (l.closed || !l.device.getAddress().equalsIgnoreCase(address)) continue;
        if (socketId == null || l.id == socketId) return l;
      }
    }
    throw new IllegalArgumentException("no open RFCOMM socket to " + address
        + (socketId == null ? "" : " with id " + socketId));
  }

  JSONArray describe() {
    JSONArray out = new JSONArray();
    synchronized (links) {
      for (Link l : links) {
        if (l.closed) continue;
        out.put(
            new Protocol.Json()
                .put("socket", l.id)
                .put("address", l.device.getAddress())
                .put("uuid", l.uuid.toString())
                .object());
      }
    }
    return out;
  }

  private void event(String op, BluetoothDevice device, UUID uuid, int id, String value) {
    protocol.event(
        "rfcomm",
        new Protocol.Json()
            .put("op", op)
            .put("address", device.getAddress())
            .put("uuid", uuid.toString())
            .put("socket", id < 0 ? null : id)
            .put("value", value)
            .object());
  }
}
