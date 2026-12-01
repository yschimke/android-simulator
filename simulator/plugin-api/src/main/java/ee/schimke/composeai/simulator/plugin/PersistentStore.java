package ee.schimke.composeai.simulator.plugin;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Plugin-owned data stored outside the app's own data directory (such as Play services Block Store
 * or Restore Credentials) that participates in simulator restarts, backups, device-to-device
 * transfers, and reinstalls.
 */
public interface PersistentStore {

  /** How the app's data is moving, determining what survives the transition. */
  enum DataMove {
    /** Same-device restart or update: everything is kept. */
    DEVICE,
    /** Restored from cloud backup on a new device. */
    CLOUD,
    /** Copied to a new device via device-to-device transfer. */
    DEVICE_TRANSFER,
    /** Uninstalled and reinstalled on the same device. */
    REINSTALL
  }

  /**
   * Serializes the portion of this store that survives {@code move}; return {@code null} or an
   * empty {@link JSONObject} when nothing is carried.
   */
  JSONObject save(DataMove move) throws JSONException;

  /** Restores this store's state from a JSON object previously returned by {@link #save}. */
  void load(JSONObject saved) throws JSONException;
}
