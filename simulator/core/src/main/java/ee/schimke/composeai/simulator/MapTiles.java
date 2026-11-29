package ee.schimke.composeai.simulator;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Raster map tiles (Web-Mercator {@code z/x/y} PNGs) under the simulator's own maps: Google Maps'
 * {@code MapView} / {@code GoogleMap} and the car host's {@code PlaceListMapTemplate}. Off unless
 * the launch asks for them ({@code --map-tiles osm} or a URL template), so screenshots stay the same
 * offline and in CI.
 *
 * <p>Tiles are fetched in the background, two at a time, with a {@code User-Agent} naming the
 * simulator, and kept on disk under the simulator's cache (per tile source) and in memory: a tile
 * is fetched once per machine and never again, as OpenStreetMap's tile usage policy asks. When the
 * server refuses (403, 418, 429) fetching stops for ten minutes. A tile not yet loaded
 * draws nothing, and the map redraws when it arrives. Every map that draws tiles shows the
 * server's attribution.
 */
public final class MapTiles {

  /** The tile source: {@code osm}, or a URL template with {@code {z}}, {@code {x}}, {@code {y}}. */
  public static final String PROPERTY = "composeai.simulator.mapTiles";

  /** Where tiles are kept between launches; the CLI passes its cache directory. */
  public static final String CACHE_PROPERTY = "composeai.simulator.mapTilesCache";

  static final String OSM = "https://tile.openstreetmap.org/{z}/{x}/{y}.png";
  static final String OSM_ATTRIBUTION = "© OpenStreetMap contributors";
  static final String USER_AGENT =
      "android-simulator (+https://github.com/yschimke/android-simulator)";
  public static final int TILE_SIZE = 256;
  public static final int MAX_ZOOM = 19;
  /** How long fetching stops after the server refuses us (403, 418 or 429). */
  static final long REFUSED_MILLIS = 10 * 60_000;
  static final long RETRY_MILLIS = 30_000;

  private static volatile MapTiles instance;
  private static volatile boolean resolved;

  private final String template;
  private final String attribution;
  private final File cacheDir;
  private final Map<String, Bitmap> memory =
      Collections.synchronizedMap(
          new LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Bitmap> eldest) {
              return size() > 192;
            }
          });
  private final Set<String> loading = Collections.synchronizedSet(new HashSet<>());
  /** When each failed tile last failed; it is tried again after {@link #RETRY_MILLIS}. */
  private final Map<String, Long> failed = new ConcurrentHashMap<>();
  private final ExecutorService fetcher =
      Executors.newFixedThreadPool(
          2,
          r -> {
            Thread t = new Thread(r, "map-tiles");
            t.setDaemon(true);
            return t;
          });
  private volatile Handler main;
  /** Until when the server is left alone, after it refused a fetch. */
  private volatile long refusedUntil;
  private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Paint attributionBackground = new Paint();
  private final Paint attributionText = new Paint(Paint.ANTI_ALIAS_FLAG);

  MapTiles(String template, String attribution, File cacheDir) {
    this.template = template;
    this.attribution = attribution;
    this.cacheDir = cacheDir;
    attributionBackground.setColor(0xCCFFFFFF);
    attributionText.setColor(0xFF333333);
  }

  /** The launch's tile source, or null when the maps draw without tiles. */
  public static MapTiles get() {
    if (resolved) return instance;
    synchronized (MapTiles.class) {
      if (!resolved) {
        instance = fromSpec(System.getProperty(PROPERTY), System.getProperty(CACHE_PROPERTY));
        resolved = true;
      }
    }
    return instance;
  }

  /** {@code osm} or an {@code http(s)} URL template; null (no tiles) for anything else. */
  static MapTiles fromSpec(String spec, String cacheRoot) {
    String[] source = source(spec);
    if (source == null) return null;
    return new MapTiles(source[0], source[1], cacheDir(source[0], cacheRoot));
  }

  /**
   * The tile URL template and attribution of [spec]: {@code osm}, or an {@code http(s)} URL with
   * {@code {z}}, {@code {x}} and {@code {y}}. Null for none, blank, or anything else (logged).
   */
  static String[] source(String spec) {
    if (spec == null || spec.isBlank() || spec.equals("none")) return null;
    if (spec.equals("osm")) return new String[] {OSM, OSM_ATTRIBUTION};
    String host = spec.startsWith("https://") || spec.startsWith("http://") ? host(spec) : null;
    if (host != null && spec.contains("{z}") && spec.contains("{x}") && spec.contains("{y}")) {
      return new String[] {spec, "Map tiles: " + host};
    }
    System.err.println("compose-preview: --map-tiles is osm or a URL with {z}/{x}/{y}, not " + spec);
    return null;
  }

  /**
   * Where [template]'s tiles are kept under [cacheRoot]: a directory per tile source, named for its
   * host and a hash of the whole template, so two styles on one server never share tiles.
   */
  static File cacheDir(String template, String cacheRoot) {
    File root =
        cacheRoot != null && !cacheRoot.isBlank()
            ? new File(cacheRoot)
            : new File(System.getProperty("java.io.tmpdir"), "composeai-map-tiles");
    String host = host(template);
    return new File(root, (host == null ? "tiles" : host) + "-" + sourceHash(template));
  }

  /** The first 12 hex digits of [template]'s SHA-256. */
  static String sourceHash(String template) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(template.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder();
      for (int i = 0; i < 6; i++) hex.append(String.format("%02x", digest[i] & 0xFF));
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** [template]'s host, its placeholders taken out (a {s} subdomain is a host too). */
  private static String host(String template) {
    try {
      return URI.create(template.replace("{", "").replace("}", "")).getHost();
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  public String attribution() {
    return attribution;
  }

  /** The URL of tile [z]/[x]/[y]. */
  String url(int z, int x, int y) {
    return url(template, z, x, y);
  }

  static String url(String template, int z, int x, int y) {
    return template
        .replace("{z}", Integer.toString(z))
        .replace("{x}", Integer.toString(x))
        .replace("{y}", Integer.toString(y));
  }

  /** Web-Mercator x of [lng], 0 (180°W) to 1 (180°E). */
  public static double mercatorX(double lng) {
    return (lng + 180.0) / 360.0;
  }

  /** Web-Mercator y of [lat], 0 (85.05°N) to 1 (85.05°S). */
  public static double mercatorY(double lat) {
    double clamped = Math.max(-85.05112878, Math.min(85.05112878, lat));
    double sin = Math.sin(Math.toRadians(clamped));
    return 0.5 - Math.log((1 + sin) / (1 - sin)) / (4 * Math.PI);
  }

  /**
   * Draws the tiles of a [width] x [height] viewport whose centre is ({@code centerX}, {@code
   * centerY}) in Mercator units (0–1), where the whole world is {@code worldPixels} wide; then the
   * attribution in the bottom-right corner. Tiles not loaded yet are fetched, and [redraw] runs on
   * the main thread as each arrives. Returns whether every tile was drawn.
   */
  public boolean draw(
      Canvas canvas,
      int width,
      int height,
      double centerX,
      double centerY,
      double worldPixels,
      Runnable redraw) {
    boolean complete = drawTiles(canvas, width, height, centerX, centerY, worldPixels, redraw);
    drawAttribution(canvas, width, height);
    return complete;
  }

  /** {@link #draw} without the attribution, for a caller that rotates or clips the tiles. */
  public boolean drawTiles(
      Canvas canvas,
      int width,
      int height,
      double centerX,
      double centerY,
      double worldPixels,
      Runnable redraw) {
    int z = zoomFor(worldPixels);
    int tiles = 1 << z;
    double tilePixels = worldPixels / tiles;
    double left = centerX * worldPixels - width / 2.0;
    double top = centerY * worldPixels - height / 2.0;
    int[] range = tileRange(left, top, width, height, tilePixels, tiles);
    boolean complete = true;
    Rect source = new Rect();
    RectF target = new RectF();
    for (int ty = range[2]; ty <= range[3]; ty++) {
      for (int tx = range[0]; tx <= range[1]; tx++) {
        Bitmap tile = tile(z, Math.floorMod(tx, tiles), ty, redraw);
        if (tile == null) {
          complete = false;
          continue;
        }
        float x = (float) (tx * tilePixels - left);
        float y = (float) (ty * tilePixels - top);
        target.set(x, y, (float) (x + tilePixels), (float) (y + tilePixels));
        source.set(0, 0, tile.getWidth(), tile.getHeight());
        canvas.drawBitmap(tile, source, target, paint);
      }
    }
    return complete;
  }

  /** The tile zoom whose tiles are closest to 256 px when the world is [worldPixels] wide. */
  static int zoomFor(double worldPixels) {
    double z = Math.log(Math.max(worldPixels, 1) / TILE_SIZE) / Math.log(2);
    return (int) Math.max(0, Math.min(MAX_ZOOM, Math.round(z)));
  }

  /**
   * The tiles under a viewport whose top-left is ([left], [top]) world pixels: {firstX, lastX,
   * firstY, lastY}. X may run past the world's edge (the caller wraps it); y is clamped.
   */
  static int[] tileRange(
      double left, double top, double width, double height, double tilePixels, int tiles) {
    return new int[] {
      (int) Math.floor(left / tilePixels),
      (int) Math.floor((left + width - 1e-9) / tilePixels),
      Math.max(0, (int) Math.floor(top / tilePixels)),
      Math.min(tiles - 1, (int) Math.floor((top + height - 1e-9) / tilePixels)),
    };
  }

  /** The source's attribution in the bottom-right corner of a [width] x [height] map. */
  public void drawAttribution(Canvas canvas, int width, int height) {
    float size = Math.max(10f, Math.min(width, height) / 40f);
    attributionText.setTextSize(size);
    float textWidth = attributionText.measureText(attribution);
    float pad = size / 3;
    canvas.drawRect(
        width - textWidth - 3 * pad, height - size - 2 * pad, width, height, attributionBackground);
    canvas.drawText(
        attribution, width - textWidth - 1.5f * pad, height - 1.5f * pad, attributionText);
  }

  /** Tile [z]/[x]/[y] from memory or disk, else null and fetched in the background. */
  Bitmap tile(int z, int x, int y, Runnable redraw) {
    String key = z + "/" + x + "/" + y;
    Bitmap cached = memory.get(key);
    if (cached != null) return cached;
    File file = new File(cacheDir, key + ".png");
    if (file.isFile()) {
      Bitmap decoded = BitmapFactory.decodeFile(file.getPath());
      if (decoded != null) {
        memory.put(key, decoded);
        return decoded;
      }
    }
    Long failedAt = failed.get(key);
    if (failedAt != null && System.currentTimeMillis() - failedAt < RETRY_MILLIS) return null;
    if (System.currentTimeMillis() < refusedUntil || !loading.add(key)) return null;
    fetcher.execute(
        () -> {
          try {
            // Queued before the server refused: leave it for after the back-off.
            if (System.currentTimeMillis() < refusedUntil) return;
            byte[] png = fetch(url(z, x, y));
            File parent = file.getParentFile();
            if (parent != null && (parent.isDirectory() || parent.mkdirs())) {
              File partial = new File(parent, y + ".png.part");
              Files.write(partial.toPath(), png);
              Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            Bitmap decoded = BitmapFactory.decodeByteArray(png, 0, png.length);
            if (decoded != null) {
              memory.put(key, decoded);
              failed.remove(key);
            } else {
              failed.put(key, System.currentTimeMillis());
            }
          } catch (RefusedException e) {
            if (System.currentTimeMillis() >= refusedUntil) {
              System.err.println(
                  "compose-preview: map tiles: "
                      + e.getMessage()
                      + "; no more fetches for "
                      + REFUSED_MILLIS / 60_000
                      + " minutes");
            }
            refusedUntil = System.currentTimeMillis() + REFUSED_MILLIS;
            failed.put(key, System.currentTimeMillis());
          } catch (IOException | RuntimeException e) {
            failed.put(key, System.currentTimeMillis());
            System.err.println("compose-preview: map tile " + key + ": " + e);
          } finally {
            loading.remove(key);
            if (redraw != null) {
              mainHandler().post(redraw);
              // A still map draws again only when asked: ask once the tile may be tried again.
              long retryAt = retryAt(key);
              long delay = retryAt - System.currentTimeMillis();
              if (retryAt > 0 && delay > 0) mainHandler().postDelayed(redraw, delay + 50);
            }
          }
        });
    return null;
  }

  /** When [key] may be fetched again: after its own retry delay and the server's back-off; 0 if loaded. */
  private long retryAt(String key) {
    Long failedAt = failed.get(key);
    long retry = failedAt == null ? 0 : failedAt + RETRY_MILLIS;
    return failedAt == null && System.currentTimeMillis() >= refusedUntil
        ? 0
        : Math.max(retry, refusedUntil);
  }

  private Handler mainHandler() {
    Handler handler = main;
    if (handler == null) main = handler = new Handler(Looper.getMainLooper());
    return handler;
  }

  private static byte[] fetch(String url) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
    connection.setRequestProperty("User-Agent", USER_AGENT);
    connection.setConnectTimeout(10_000);
    connection.setReadTimeout(20_000);
    try {
      int code = connection.getResponseCode();
      if (code == 403 || code == 418 || code == 429) {
        throw new RefusedException(URI.create(url).getHost() + " answered HTTP " + code);
      }
      if (code != 200) throw new IOException("HTTP " + code);
      try (InputStream in = connection.getInputStream()) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        in.transferTo(out);
        return out.toByteArray();
      }
    } finally {
      connection.disconnect();
    }
  }

  /** The tile server refused us: back off rather than try every tile. */
  private static final class RefusedException extends IOException {
    RefusedException(String message) {
      super(message);
    }
  }
}
