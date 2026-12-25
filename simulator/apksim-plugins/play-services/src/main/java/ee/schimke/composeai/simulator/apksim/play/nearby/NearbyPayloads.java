package ee.schimke.composeai.simulator.apksim.play.nearby;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeBoolField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeByteArrayField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeLongField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeParcelableField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.net.Uri;
import android.os.Environment;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * What goes over the connections: bytes, files and streams. What the app sends is read to its end, at once, and a line
 * of it is kept for the command to tell. All of its state is guarded by {@link Nearby}'s lock.
 */
final class NearbyPayloads {
  private static final String LISTENER = "com.google.android.gms.nearby.internal.connection.IPayloadListener";
  private static final int BYTES = 1;
  private static final int FILE = 2;
  private static final int STREAM = 3;
  private static final int SUCCESS = 1;
  private static final int FAILURE = 2;
  private static final int IN_PROGRESS = 3;
  private static final int CANCELED = 4;
  private static final int KEPT = 20;
  private static final int SHOWN = 200;

  private final List<String> sent = new ArrayList<>();
  /** What is still read from the app. */
  private final List<Transfer> going = new ArrayList<>();
  private boolean fails;
  private long made;

  /** A file or a stream on its way to one or more phones. */
  private static final class Transfer {
    final long id;
    final List<NearbyPhone> to;
    final String name;  // null for a stream
    final long size;  // -1 for not known
    final ByteArrayOutputStream first = new ByteArrayOutputStream();
    long read;
    boolean over;
    boolean toApp;

    Transfer(long id, List<NearbyPhone> to, String name, long size) {
      this.id = id;
      this.to = to;
      this.name = name;
      this.size = size;
    }
  }

  void reset() {
    forget();
    sent.clear();
    fails = false;
    made = 0;
  }

  /** Nobody is there to hear of what is on its way. */
  void forget() {
    for (Transfer t : going) t.over = true;
    going.clear();
  }

  void fail(boolean fails) {
    this.fails = fails;
  }

  boolean fails() {
    return fails;
  }

  List<String> sent() {
    return sent;
  }

  // From the app.

  /** The app sends {@code payload} (ParcelablePayload) to all of {@code to}, which are connected; none if that is refused. */
  void send(List<NearbyPhone> to, SafeParcels.Fields payload) {
    long id = payload.longer(1, 0);
    int type = payload.integer(2, 0);
    if (type == BYTES) {
      byte[] bytes = bytes(payload);
      keep(to, "bytes " + (bytes == null ? "" : text(bytes)));
      long size = bytes == null ? 0 : bytes.length;
      update(to, id, bytes == null || fails ? FAILURE : SUCCESS, size, fails ? 0 : size);
      return;
    }
    ParcelFileDescriptor data = payload.parcelable(4, ParcelFileDescriptor.CREATOR);
    ParcelFileDescriptor status = payload.parcelable(7, ParcelFileDescriptor.CREATOR);
    if (to.isEmpty()) {
      close(data);
      close(status);
      return;
    }
    boolean file = type == FILE;
    Transfer t = new Transfer(id, new ArrayList<>(to), file ? name(payload) : null, file ? payload.longer(6, -1) : -1);
    going.add(t);
    long offset = payload.longer(9, 0);
    String path = file ? payload.string(5) : null;
    Thread reader = new Thread(() -> read(t, data, path, status, offset), "apksim-nearby-payload-" + id);
    reader.setDaemon(true);
    reader.start();
  }

  private static void close(ParcelFileDescriptor f) {
    try {
      if (f != null) f.close();
    } catch (IOException e) {
      // it is not read either
    }
  }

  private static byte[] bytes(SafeParcels.Fields payload) {
    SafeParcels.Fields shared = payload.object(11);  // more than 32 KB: in a file, after their number
    if (shared == null) return payload.bytes(3);
    try (DataInputStream in = new DataInputStream(new ParcelFileDescriptor.AutoCloseInputStream(shared.parcelable(1, ParcelFileDescriptor.CREATOR)))) {
      return in.readNBytes(in.readInt());
    } catch (IOException e) {
      System.err.println("[apksim] nearby: no bytes in the payload: " + e);
      return null;
    }
  }

  private static String name(SafeParcels.Fields payload) {
    String given = payload.string(13);
    if (given != null) return given;
    String path = payload.string(5);
    if (path != null) return new File(path).getName();
    Uri uri = payload.parcelable(8, Uri.CREATOR);
    return uri == null || uri.getLastPathSegment() == null ? "unnamed" : uri.getLastPathSegment();
  }

  /** In a test run only the last copy of a descriptor can be read: a file sent twice at once is opened by its {@code path}. */
  private static FileInputStream open(ParcelFileDescriptor data, String path) throws IOException {
    try {
      data.getFileDescriptor();
    } catch (RuntimeException e) {
      if (path == null) throw e;
      return new FileInputStream(path);
    }
    return new ParcelFileDescriptor.AutoCloseInputStream(data);
  }

  /** Reads {@code t} from {@code offset} to its end, without the lock but where it tells of it. */
  private void read(Transfer t, ParcelFileDescriptor data, String path, ParcelFileDescriptor status, long offset) {
    boolean whole = false;
    try (FileInputStream in = open(data, path); ParcelFileDescriptor ends = status) {
      // A file is read by its places: the app may send one descriptor more than once, and they share how far it is read.
      boolean places = t.name != null && in.getChannel().size() > 0;
      if (!places) in.skipNBytes(offset);
      byte[] buffer = new byte[1 << 16];
      long at = offset;
      for (int n; (n = places ? in.getChannel().read(ByteBuffer.wrap(buffer), at) : in.read(buffer)) >= 0; ) {
        at += n;
        if (!progress(t, buffer, n, at)) return;
      }
      // The client says so when the app's own stream broke, and then ends this one like any other.
      whole = ends == null || new FileInputStream(ends.getFileDescriptor()).read() <= 0;
    } catch (IOException | RuntimeException e) {
      System.err.println("[apksim] nearby: could not read what the app sends: " + e);
    }
    synchronized (Nearby.class) {
      end(t, whole && !fails ? SUCCESS : FAILURE);
    }
  }

  /** {@code at} of {@code t} are read, the last {@code n} of them in {@code buffer}. False when no more is to be. */
  private boolean progress(Transfer t, byte[] buffer, int n, long at) {
    synchronized (Nearby.class) {
      if (t.over) return false;
      if (fails) {
        end(t, FAILURE);
        return false;
      }
      boolean told = t.read > 0;
      t.read = at;
      if (t.first.size() <= SHOWN) t.first.write(buffer, 0, Math.min(n, SHOWN + 1));
      if (!told || t.name == null) update(t.to, t.id, IN_PROGRESS, t.size, at);
      return true;
    }
  }

  private void end(Transfer t, int state) {
    if (t.over) return;
    t.over = true;
    going.remove(t);
    if (!t.toApp) keep(t.to, t.name != null ? "file " + t.name + " " + t.read + " bytes" : "stream " + t.read + " bytes " + text(t.first.toByteArray()));
    update(t.to, t.id, state, t.size, t.read);
  }

  /** The app takes back what it sends, or a stream it gets: it hears so at once, which has the client close what the reader may wait for. */
  void cancel(long id) {
    for (Transfer t : List.copyOf(going)) {
      if (t.id == id) end(t, CANCELED);
    }
  }

  /** The connection to {@code phone} ends: what is on its way there does not arrive. */
  void left(NearbyPhone phone) {
    for (Transfer t : List.copyOf(going)) {
      if (t.to.equals(List.of(phone))) {
        end(t, FAILURE);
      } else if (t.to.remove(phone)) {
        update(List.of(phone), t.id, FAILURE, t.size, t.read);
      }
    }
  }

  private void keep(List<NearbyPhone> to, String what) {
    for (NearbyPhone p : to) {
      if (sent.size() == KEPT) sent.remove(0);
      sent.add(p.name + " " + what);
    }
  }

  /** On one line, and the beginning only of a long one. */
  private static String text(byte[] bytes) {
    boolean cut = bytes.length > SHOWN;
    String text = new String(bytes, 0, Math.min(bytes.length, SHOWN), StandardCharsets.UTF_8);
    if (cut) text = text.replaceFirst("\uFFFD{1,3}$", "");  // a character cut through
    if (text.indexOf('\uFFFD') >= 0 || text.chars().anyMatch(c -> c < ' ' && c != '\n' && c != '\r' && c != '\t')) return "(no text)";
    return "\"" + text.replace("\r", "\\r").replace("\n", "\\n") + (cut ? "..." : "") + "\"";
  }

  // To the app.

  void bytes(NearbyPhone from, byte[] bytes) {
    long id = ++made;
    received(from, id, BYTES, p -> writeByteArrayField(p, 3, bytes));
    update(List.of(from), id, SUCCESS, bytes.length, bytes.length);
  }

  void stream(NearbyPhone from, byte[] bytes) throws IOException {
    long id = ++made;
    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
    received(from, id, STREAM, p -> writeParcelableField(p, 4, out -> pipe[0].writeToParcel(out, 0)));
    pipe[0].close();
    Transfer t = new Transfer(id, new ArrayList<>(List.of(from)), null, -1);
    t.toApp = true;
    going.add(t);
    // Longer than a pipe holds, it is there only once the app has read most of it, or not at all if the app closes it.
    Thread writer = new Thread(() -> {
      boolean whole = false;
      try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
        out.write(bytes);
        whole = true;
      } catch (IOException e) {
        System.err.println("[apksim] nearby: the app did not read the stream to its end: " + e);
      }
      synchronized (Nearby.class) {
        if (whole) t.read = bytes.length;
        end(t, whole ? SUCCESS : FAILURE);
      }
    }, "apksim-nearby-stream-" + id);
    writer.setDaemon(true);
    writer.start();
  }

  /** {@code file} of the host's comes in as Downloads/Nearby/NAME. */
  void file(NearbyPhone from, Path file) throws IOException {
    long id = ++made;
    File folder = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Nearby");
    folder.mkdirs();
    String name = file.getFileName().toString();
    int dot = name.lastIndexOf('.') > 0 ? name.lastIndexOf('.') : name.length();
    File here = new File(folder, name);
    for (int i = 1; here.exists(); i++) here = new File(folder, name.substring(0, dot) + " (" + i + ")" + name.substring(dot));
    Files.copy(file, here.toPath());
    File taken = here;
    long size = here.length();
    Uri uri = PlayServices.context().share(here.toPath());
    received(from, id, FILE, p -> {
      writeStringField(p, 5, taken.getPath());
      writeLongField(p, 6, size);
      writeParcelableField(p, 8, out -> uri.writeToParcel(out, 0));
      writeLongField(p, 12, size);
      writeStringField(p, 13, taken.getName());
    });
    update(List.of(from), id, IN_PROGRESS, size, size / 2);
    update(List.of(from), id, SUCCESS, size, size);
  }

  private static void received(NearbyPhone from, long id, int type, Consumer<Parcel> contents) {
    GmsBinder.send(from.payloads, LISTENER, 2, p -> {
      p.writeInt(1);
      int params = beginSafeParcel(p);  // OnPayloadReceivedParams
      writeStringField(p, 1, from.id);
      writeParcelableField(p, 2, out -> {
        int payload = beginSafeParcel(out);
        writeLongField(out, 1, id);
        writeIntField(out, 2, type);
        contents.accept(out);
        finishSafeParcel(out, payload);
      });
      writeBoolField(p, 3, true);
      finishSafeParcel(p, params);
    });
  }

  private static void update(List<NearbyPhone> of, long id, int state, long total, long transferred) {
    for (NearbyPhone phone : of) {
      if (phone.payloads == null) continue;  // gone meanwhile
      GmsBinder.send(phone.payloads, LISTENER, 3, p -> {
        p.writeInt(1);
        int params = beginSafeParcel(p);  // OnPayloadTransferUpdateParams
        writeStringField(p, 1, phone.id);
        writeParcelableField(p, 2, out -> {
          int update = beginSafeParcel(out);
          writeLongField(out, 1, id);
          writeIntField(out, 2, state);
          writeLongField(out, 3, total);
          writeLongField(out, 4, transferred);
          finishSafeParcel(out, update);
        });
        finishSafeParcel(p, params);
      });
    }
  }
}
