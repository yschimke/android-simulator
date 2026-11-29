package ee.schimke.composeai.simulator;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BiPredicate;
import org.json.JSONArray;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBluetoothSocket;

/**
 * RFCOMM sockets between the app and a classic Bluetooth device the test plays (a headset's vendor
 * control channel, a serial-port device): {@code createRfcommSocketToServiceRecord(uuid)} connects
 * when the device is connected and offers [uuid] (its {@code rfcomm} services, or its service
 * UUIDs), and fails otherwise as a device's does, with {@code IOException: read failed, socket
 * might closed or timeout}.
 *
 * <p>A connected socket's bytes are the test's: what the app writes is an {@code rfcomm} event
 * ({@code op: write}, hex {@code value}, the {@code socket} id), as it arrives; {@code bluetooth
 * rfcomm} writes into what the app reads, and {@code bluetooth rfcommClose} ends that stream (the
 * app's read returns -1). The app closing its socket is {@code op: close}.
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
    boolean closed;

    Link(int id, BluetoothDevice device, UUID uuid, ShadowBluetoothSocket shadow) {
      this.id = id;
      this.device = device;
      this.uuid = uuid;
      this.shadow = shadow;
    }
  }

  BluetoothRfcomm(Protocol protocol, BiPredicate<BluetoothDevice, UUID> offers) {
    this.protocol = protocol;
    this.offers = offers;
  }

  /** The app created [socket] to [uuid] on [device]: it may connect only to what is offered. */
  void created(BluetoothDevice device, UUID uuid, BluetoothSocket socket, boolean secure) {
    ShadowBluetoothSocket shadow = Shadow.extract(socket);
    if (!offers.test(device, uuid)) {
      // What BluetoothSocket.connect() throws when the remote end does not answer.
      shadow.setConnectException(
          new IOException("read failed, socket might closed or timeout, read ret: -1"));
      event("refused", device, uuid, -1, null);
      return;
    }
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
    event("close", link.device, link.uuid, link.id, null);
  }

  /** {@code bluetooth rfcomm}: [value] into what the app reads on [address]'s socket. */
  int write(String address, Integer socketId, byte[] value) throws IOException {
    Link link = find(address, socketId);
    OutputStream feeder = link.shadow.getInputStreamFeeder();
    feeder.write(value);
    feeder.flush();
    return link.id;
  }

  /** {@code bluetooth rfcommClose}: the device ends the stream; the app's read returns -1. */
  int close(String address, Integer socketId) throws IOException {
    Link link = find(address, socketId);
    link.shadow.getInputStreamFeeder().close();
    synchronized (links) {
      link.closed = true;
    }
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
      try {
        close(device.getAddress(), l.id);
      } catch (IOException | RuntimeException e) {
        // Already gone.
      }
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
