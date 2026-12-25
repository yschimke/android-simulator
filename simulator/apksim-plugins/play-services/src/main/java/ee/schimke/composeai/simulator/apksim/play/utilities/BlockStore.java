package ee.schimke.composeai.simulator.apksim.play.utilities;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeByteArrayField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeListField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeParcelableField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Block Store: small values, by key, that Play services moves to the user's next device. They are kept with the app's
 * data, so a fresh install has none, unless {@code blockstore put} says what came from the old device.
 */
final class BlockStore {
  private static final String DEFAULT_KEY = "com.google.android.gms.auth.blockstore.DEFAULT_BYTES_DATA_KEY";
  private static final int MAX_SIZE = 4000;
  private static final int MAX_ENTRIES = 16;
  private static final int STATUS_MAX_SIZE_EXCEEDED = 40000;
  private static final int STATUS_TOO_MANY_ENTRIES = 40001;
  private static final String USAGE = "usage: blockstore | blockstore put KEY TEXT (KEY default) | blockstore clear";

  private final Application app;

  BlockStore(Application app) {
    this.app = app;
  }

  private SharedPreferences store() {
    return app.getSharedPreferences("apksim.google.blockstore", 0);
  }

  private Map<String, byte[]> all() {
    Map<String, byte[]> out = new TreeMap<>();
    store().getAll().forEach((key, value) -> out.put(key, Base64.getDecoder().decode((String) value)));
    return out;
  }

  private synchronized int put(String key, byte[] bytes) {
    if (bytes.length > MAX_SIZE) return STATUS_MAX_SIZE_EXCEEDED;
    if (!store().contains(key) && store().getAll().size() >= MAX_ENTRIES) return STATUS_TOO_MANY_ENTRIES;
    store().edit().putString(key, Base64.getEncoder().encodeToString(bytes)).apply();
    return GmsBinder.STATUS_SUCCESS;
  }

  /** True when there was one. */
  private synchronized boolean delete(List<String> keys, boolean all) {
    Map<String, ?> before = store().getAll();
    SharedPreferences.Editor e = store().edit();
    boolean found = false;
    for (String key : all ? before.keySet() : keys) {
      found |= before.containsKey(key);
      e.remove(key);
    }
    e.apply();
    return found;
  }

  static final class Service extends GmsBinder {
    private static final String PACKAGE = "com.google.android.gms.auth.blockstore.internal.";

    Service() {
      super(PACKAGE + "IBlockstoreService", List.of("auth_blockstore 3", "blockstore_data_transfer 1", "blockstore_notify_app_restore 1",
          "blockstore_store_bytes_with_options", "blockstore_is_end_to_end_encryption_available 1", "blockstore_enable_cloud_backup 1",
          "blockstore_delete_bytes", "blockstore_retrieve_bytes_with_options 3"));
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      BlockStore store = Utilities.blocks();
      IBinder callback = data.readStrongBinder();
      switch (code) {
        case 2 -> {  // the one without a key
          byte[] bytes = store.all().getOrDefault(DEFAULT_KEY, new byte[0]);
          answer(callback, "IRetrieveBytesCallback", 1, STATUS_SUCCESS, p -> p.writeByteArray(bytes));
        }
        case 10 -> {
          SafeParcels.Fields f = readArgument(data);
          byte[] bytes = f.bytes(1) == null ? new byte[0] : f.bytes(1);
          String key = f.string(3) == null ? DEFAULT_KEY : f.string(3);
          int status = store.put(key, bytes);
          answer(callback, "IStoreBytesCallback", 1, status, p -> p.writeInt(status == STATUS_SUCCESS ? bytes.length : 0));
        }
        case 11 -> answer(callback, "IIsEndToEndEncryptionAvailableCallback", 1, STATUS_SUCCESS, p -> p.writeInt(1));
        case 12 -> {
          SafeParcels.Fields f = readArgument(data);
          Map<String, byte[]> found = store.all();
          if (f.integer(2, 0) == 0) found.keySet().retainAll(keys(f));
          answer(callback, "IRetrieveBytesCallback", 2, STATUS_SUCCESS, p -> {
            p.writeInt(1);
            int o = beginSafeParcel(p);
            writeParcelableField(p, 1, out -> new Bundle().writeToParcel(out, 0));  // of older versions
            writeListField(p, 2, List.copyOf(found.entrySet()), (out, e) -> {
              int one = beginSafeParcel(out);
              writeByteArrayField(out, 1, e.getValue());
              writeStringField(out, 2, e.getKey());
              finishSafeParcel(out, one);
            });
            finishSafeParcel(p, o);
          });
        }
        case 13 -> {
          SafeParcels.Fields f = readArgument(data);
          boolean deleted = store.delete(keys(f), f.integer(2, 0) != 0);
          answer(callback, "IDeleteBytesCallback", 1, STATUS_SUCCESS, p -> p.writeInt(deleted ? 1 : 0));
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private static List<String> keys(SafeParcels.Fields request) {
      List<String> keys = request.strings(1);
      return keys == null || keys.isEmpty() ? List.of(DEFAULT_KEY) : keys;
    }

    private static void answer(IBinder callback, String name, int code, int status, java.util.function.Consumer<Parcel> value) {
      send(callback, PACKAGE + name, code, p -> {
        p.writeInt(1);
        writeStatus(p, status, null, null);
        value.accept(p);
      });
    }
  }

  /** The {@code blockstore} command. */
  String command(String[] a) {
    if (a.length == 1) {
      StringBuilder out = new StringBuilder();
      all().forEach((key, bytes) -> out.append(out.length() == 0 ? "" : " ").append(key.equals(DEFAULT_KEY) ? "default" : key)
          .append('=').append(text(bytes)));
      return out.length() == 0 ? "empty" : out.toString();
    }
    if (a.length == 2 && a[1].equals("clear")) {
      delete(List.of(), true);
      return "ok";
    }
    if (a.length < 4 || !a[1].equals("put")) return USAGE;
    int status = put(a[2].equals("default") ? DEFAULT_KEY : a[2], Utilities.rest(a, 3).getBytes(StandardCharsets.UTF_8));
    return status == STATUS_MAX_SIZE_EXCEEDED ? "error: over " + MAX_SIZE + " bytes"
        : status == STATUS_TOO_MANY_ENTRIES ? "error: " + MAX_ENTRIES + " entries are there already" : "ok";
  }

  /** The text, or how long it is when it is none. */
  private static String text(byte[] bytes) {
    String text = new String(bytes, StandardCharsets.UTF_8);
    return text.chars().allMatch(c -> c >= ' ' && c != 0xFFFD) ? text : "(" + bytes.length + " bytes)";
  }
}
