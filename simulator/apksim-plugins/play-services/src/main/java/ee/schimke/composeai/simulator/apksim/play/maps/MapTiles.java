package ee.schimke.composeai.simulator.apksim.play.maps;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pictures of the world in squares: the app's own (a TileProvider), or the map under everything, which is only there with
 * {@code -Dapksim.maps.tiles=URL}, where the URL has {z}, {x} and {y}. The latter are kept on disk (in
 * {@code -Dapksim.maps.cache=DIR}, else the temporary folder), so a server is asked for each once.
 */
final class MapTiles {
  static final Bitmap NONE = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);  // there is none, so don't ask again
  private static final int KEPT = 256;
  private static final String PROVIDER = "com.google.android.gms.maps.model.internal.ITileProviderDelegate";

  /** Of all maps. */
  private static final ExecutorService LOADER = Executors.newFixedThreadPool(4, r -> {
    Thread t = new Thread(r, "apksim-map-tiles");
    t.setDaemon(true);
    return t;
  });

  private interface Source {
    Bitmap load(int z, int x, int y) throws IOException;
  }

  private final Source source;
  private final Runnable arrived;
  private final int most;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Map<String, Bitmap> memory = new LinkedHashMap<>(64, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Bitmap> eldest) {
      return size() > KEPT;
    }
  };
  private final Set<String> loading = new HashSet<>();
  private final Set<String> failed = new HashSet<>();  // for a while
  private volatile boolean closed;
  private volatile int clears;

  private MapTiles(Source source, int most, Runnable arrived) {
    this.source = source;
    this.most = most;
    this.arrived = arrived;
  }

  /** The largest zoom asked for: above it, tiles are drawn larger. */
  int most() {
    return most;
  }

  /** An app's TileProvider. It is asked off the main thread, as on a device. */
  static MapTiles of(IBinder provider, Runnable arrived) {
    return new MapTiles((z, x, y) -> tile(provider, z, x, y), 22, arrived);
  }

  private static Bitmap tile(IBinder provider, int z, int x, int y) {
    SafeParcels.Fields[] tile = new SafeParcels.Fields[1];
    byte[] png = MapsBinder.askAs(provider, PROVIDER, 1, p -> {
      p.writeInt(x);
      p.writeInt(y);
      p.writeInt(z);
    }, reply -> {
      tile[0] = SafeParcels.readArgument(reply);
      return tile[0] == null ? null : tile[0].bytes(4);
    });
    if (tile[0] == null) return null;  // later
    Bitmap b = png == null ? null : BitmapFactory.decodeByteArray(png, 0, png.length);
    return b == null ? NONE : b;
  }

  /** The map under everything, or null. */
  static MapTiles base(Runnable arrived) {
    String url = System.getProperty("apksim.maps.tiles");
    if (url == null) return null;
    String host;
    try {
      host = URI.create(url.replaceAll("[{}]", "")).getHost();
    } catch (IllegalArgumentException e) {
      host = null;
    }
    if (host == null || !url.contains("{z}") || !url.contains("{x}") || !url.contains("{y}")) {
      System.err.println("[apksim] apksim.maps.tiles is a URL with {z}, {x} and {y}, not " + url);
      return null;
    }
    Path kept = Path.of(System.getProperty("apksim.maps.cache", System.getProperty("java.io.tmpdir") + "/apksim-map-tiles"), host + "-" + Integer.toHexString(url.hashCode()));
    return new MapTiles((z, x, y) -> fetch(url, kept, z, x, y), 19, arrived);
  }

  /** What the server wants said. */
  static String attribution() {
    String said = System.getProperty("apksim.maps.attribution");
    return said != null ? said : System.getProperty("apksim.maps.tiles", "").contains("openstreetmap.org") ? "© OpenStreetMap contributors" : null;
  }

  private static Bitmap fetch(String template, Path kept, int z, int x, int y) throws IOException {
    Path file = kept.resolve(z + "-" + x + "-" + y);
    if (Files.isRegularFile(file)) {
      byte[] png = Files.readAllBytes(file);
      return BitmapFactory.decodeByteArray(png, 0, png.length);
    }
    String url = template.replace("{z}", "" + z).replace("{x}", "" + x).replace("{y}", "" + y);
    HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
    c.setRequestProperty("User-Agent", "apksim (+https://github.com/aglose/apksim)");
    c.setConnectTimeout(10_000);
    c.setReadTimeout(20_000);
    byte[] png;
    try (InputStream in = c.getInputStream()) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      in.transferTo(out);
      png = out.toByteArray();
    } finally {
      c.disconnect();
    }
    Bitmap b = BitmapFactory.decodeByteArray(png, 0, png.length);
    if (b == null) throw new IOException("not a picture, but " + png.length + " bytes");
    Files.createDirectories(kept);
    Path part = Files.createTempFile(kept, "part", "");
    Files.write(part, png);
    Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
    return b;
  }

  /** Null for one that is not there yet, which is then loaded. On the main thread. */
  Bitmap get(int z, int x, int y) {
    String key = z + "/" + x + "/" + y;
    Bitmap b = memory.get(key);
    if (b != null || closed || failed.contains(key) || !loading.add(key)) return b;
    int asked = clears;
    LOADER.execute(() -> {
      if (asked != clears || closed) return;  // nobody waits for it any more
      Bitmap loaded;
      try {
        loaded = source.load(z, x, y);
      } catch (IOException | RuntimeException e) {  // the latter from an app's TileProvider
        System.err.println("[apksim] map tile " + key + ": " + e);
        loaded = null;
      }
      Bitmap got = loaded;
      main.post(() -> {
        if (asked != clears || closed) return;
        loading.remove(key);
        if (got != null) {
          memory.put(key, got);
        } else {
          failed.add(key);
          main.postDelayed(() -> {  // asked again when it is drawn again
            if (failed.remove(key) && !closed) arrived.run();
          }, 30_000);
        }
        arrived.run();
      });
    });
    return null;
  }

  boolean idle() {
    return loading.isEmpty();
  }

  void clear() {
    clears++;
    memory.clear();
    loading.clear();
    failed.clear();
  }

  void close() {
    closed = true;
  }
}
