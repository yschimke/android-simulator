package ee.schimke.composeai.simulator.gms.phenotype;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Tracks native Cronet provider suppressions triggered by {@link CronetFallbackPlugin} so callers
 * can confirm an app fell back to Cronet's pure-Java {@code HttpURLConnection} engine.
 */
public final class CronetFallbackState {

  private static final AtomicLong nativeSuppressed = new AtomicLong();
  private static final AtomicLong playServicesSuppressed = new AtomicLong();
  private static final List<String> events = new CopyOnWriteArrayList<>();

  private CronetFallbackState() {}

  public static void recordNativeSuppressed(String providerClass) {
    nativeSuppressed.incrementAndGet();
    if (events.size() < 100) events.add("suppressed:" + providerClass);
  }

  public static void recordPlayServicesSuppressed(String providerClass) {
    playServicesSuppressed.incrementAndGet();
    if (events.size() < 100) events.add("suppressed:" + providerClass);
  }

  public static long nativeSuppressedCount() {
    return nativeSuppressed.get();
  }

  public static long playServicesSuppressedCount() {
    return playServicesSuppressed.get();
  }

  public static List<String> events() {
    return Collections.unmodifiableList(new ArrayList<>(events));
  }

  public static void reset() {
    nativeSuppressed.set(0);
    playServicesSuppressed.set(0);
    events.clear();
  }

  public static JSONObject describe() throws JSONException {
    JSONObject out = new JSONObject();
    out.put("enabled", true);
    out.put("nativeSuppressed", nativeSuppressed.get());
    out.put("playServicesSuppressed", playServicesSuppressed.get());
    out.put("events", new JSONArray(events));
    return out;
  }
}
