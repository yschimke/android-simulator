package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What Google Play services keeps for apps outside the app's own data directory (Block Store
 * entries, Restore Credentials), and how much of it survives each way an app's data moves.
 *
 * <p>Play services' data is not the app's: it is not in the data directory a {@code restart}
 * snapshots or a {@code backup} filters, and it is not deleted by {@code pm clear}. Each simulated
 * API registers a {@link Store} here; {@link AppFiles#snapshot} and {@link AppBackup} write {@link
 * #FILE_NAME} beside the files they copy, and a simulator started from one of them hands each store
 * its part back when it registers, so an app that reads Block Store or its restore credential in
 * {@code Application.onCreate} finds them.
 */
public final class PlayServicesData {

  /** Beside a snapshot's or backup's {@code data} and {@code external}. */
  public static final String FILE_NAME = "play-services.json";

  /** How the app's data is moving, which decides what of Play services' data goes with it. */
  public enum Move {
    /** A {@code restart} or {@code update}: the same device, so everything is kept. */
    DEVICE,
    /** Restored from the cloud backup on a new phone: only what was backed up end-to-end. */
    CLOUD,
    /** Copied to a new phone by device-to-device transfer, which is always end-to-end. */
    DEVICE_TRANSFER,
    /**
     * Uninstalled and installed again on the same phone: Play restores the app's cloud backup, but
     * an uninstall deletes the app's restore credential.
     */
    REINSTALL;

    public static Move parse(String value) {
      switch (value == null ? "" : value) {
        case "device":
          return DEVICE;
        case "cloud":
        case "":
          return CLOUD;
        case "d2d":
        case "deviceTransfer":
        case "device-transfer":
          return DEVICE_TRANSFER;
        case "reinstall":
          return REINSTALL;
        default:
          throw new IllegalArgumentException(
              "transport is cloud, d2d (device-to-device transfer) or reinstall, not " + value);
      }
    }

    public String wire() {
      switch (this) {
        case DEVICE:
          return "device";
        case DEVICE_TRANSFER:
          return "d2d";
        case REINSTALL:
          return "reinstall";
        default:
          return "cloud";
      }
    }
  }

  /** One simulated Play services API's data. */
  public interface Store {
    /** What of this store goes with the app's data on [move]; null or empty when nothing does. */
    JSONObject save(Move move) throws JSONException;

    /** Replaces this store's data with what {@link #save} wrote. */
    void load(JSONObject saved) throws JSONException;
  }

  private static final Map<String, Store> stores = new LinkedHashMap<>();

  /** Read from a snapshot or backup at startup, for stores that register after it. */
  private static JSONObject restored;

  /** Registers [store] under [name], handing it its part of the restored data, if any. */
  public static synchronized void register(String name, Store store) {
    stores.put(name, store);
    if (restored != null && restored.has(name)) {
      try {
        store.load(restored.getJSONObject(name));
      } catch (JSONException e) {
        System.err.println("compose-preview: could not restore Play services' " + name + ": " + e);
      }
    }
  }

  /** Every store's part for [move], by name; stores with nothing to carry are left out. */
  public static synchronized JSONObject save(Move move) throws JSONException {
    JSONObject out = new JSONObject();
    for (Map.Entry<String, Store> entry : stores.entrySet()) {
      JSONObject part = entry.getValue().save(move);
      if (part != null && part.length() > 0) out.put(entry.getKey(), part);
    }
    return out;
  }

  /** Writes {@link #save} into [dir]; the number of stores written. */
  static int writeTo(File dir, Move move) throws IOException {
    try {
      JSONObject saved = save(move);
      if (saved.length() == 0) return 0;
      Files.write(
          new File(dir, FILE_NAME).toPath(), saved.toString(2).getBytes(StandardCharsets.UTF_8));
      return saved.length();
    } catch (JSONException e) {
      throw new IOException(e);
    }
  }

  /** Reads [dir]'s {@link #FILE_NAME}, if there is one, for the stores registered now and later. */
  static synchronized void restoreFrom(File dir) throws IOException {
    File file = new File(dir, FILE_NAME);
    if (!file.isFile()) return;
    try {
      restored =
          new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
      for (Iterator<String> names = restored.keys(); names.hasNext(); ) {
        String name = names.next();
        Store store = stores.get(name);
        if (store != null) store.load(restored.getJSONObject(name));
      }
    } catch (JSONException e) {
      throw new IOException("unreadable " + file + ": " + e.getMessage(), e);
    }
  }

  /** For tests. */
  static synchronized void reset() {
    stores.clear();
    restored = null;
  }

  private PlayServicesData() {}
}
