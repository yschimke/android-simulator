package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import java.util.Iterator;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Block Store control panel, over the {@code blockstore} command: end-to-end encryption and
 * what the store holds, in use once the app has a Block Store client or entries of its own.
 */
final class BlockStoreControls extends CommandControlPanel {
  private static final int MAX_LINE = 80;

  private final BlockStoreSim engine;

  BlockStoreControls(BlockStoreSim engine) {
    super(BlockStoreControlsSpec.SPEC);
    this.engine = engine;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return engine.describe();
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    engine.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    StringBuilder packages = new StringBuilder();
    JSONObject byPackage = described.optJSONObject("packages");
    if (byPackage != null) {
      for (Iterator<String> it = byPackage.keys(); it.hasNext(); ) {
        String pkg = it.next();
        JSONObject entries = byPackage.optJSONObject(pkg);
        int count = entries == null ? 0 : entries.length();
        if (count == 0) continue;
        if (packages.length() > 0) packages.append(", ");
        packages.append(pkg).append(" (").append(count).append(')');
      }
    }
    String line = packages.length() == 0 ? "none" : packages.toString();
    if (line.length() > MAX_LINE) line = line.substring(0, MAX_LINE - 3) + "...";
    return new JSONObject()
        .put("e2ee", described.optBoolean("e2eeAvailable", true))
        .put("entries", String.valueOf(described.optInt("entryCount")))
        .put("packages", line);
  }

  @Override
  public boolean isActive() {
    return engine.inUse();
  }
}
