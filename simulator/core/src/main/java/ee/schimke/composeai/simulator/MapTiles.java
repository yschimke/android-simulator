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
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Raster map tiles (Web-Mercator {@code z/x/y} PNGs) under the simulator's own maps: Google Maps'
 * {@code MapView} / {@code GoogleMap} and the car host's {@code PlaceListMapTemplate}. Off unless
 * the launch asks for them ({@code --map-tiles osm} or a URL template), so screenshots stay the same
 * offline and in CI.
 *
 * <p>Tiles are fetched in the background, two at a time, with a {@code User-Agent} naming the
 * simulator, and kept on disk under the simulator's cache (per tile server) and in memory: a tile
 * is fetched once per machine, as OpenStreetMap's tile usage policy asks. A tile not yet loaded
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
  static final int TILE_SIZE = 256;
  static final int MAX_ZOOM = 19;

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
  private final Set<String> failed = Collections.synchronizedSet(new HashSet<>());
  private final ExecutorService fetcher =
      Executors.newFixedThreadPool(
          2,
          r -> {
            Thread t = new Thread(r, "map-tiles");
            t.setDaemon(true);
            return t;
          });
  private final Handler main = new Handler(Looper.getMainLooper());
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
    if (spec == null || spec.isBlank() || spec.equals("none")) return null;
    String template;
    String attribution;
    if (spec.equals("osm")) {
      template = OSM;
      attribution = OSM_ATTRIBUTION;
    } else if ((spec.startsWith("https://") || spec.startsWith("http://"))
        && spec.contains("{z}")
        && spec.contains("{x}")
        && spec.contains("{y}")) {
      template = spec;
      attribution = "Map tiles: " + URI.create(spec.replace("{", "").replace("}", "")).getHost();
    } else {
      System.err.println(
          "compose-preview: --map-tiles is osm or a URL with {z}/{x}/{y}, not " + spec);
      return null;
    }
    File root =
        cacheRoot != null && !cacheRoot.isBlank()
            ? new File(cacheRoot)
            : new File(System.getProperty("java.io.tmpdir"), "composeai-map-tiles");
    String host = URI.create(template.replace("{", "").replace("}", "")).getHost();
    return new MapTiles(template, attribution, new File(root, host == null ? "tiles" : host));
  }

  public String attribution() {
    return attribution;
  }

  /** The URL of tile [z]/[x]/[y]. */
  String url(int z, int x, int y) {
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
    int z =
        (int)
            Math.max(
                0, Math.min(MAX_ZOOM, Math.round(Math.log(worldPixels / TILE_SIZE) / Math.log(2))));
    int tiles = 1 << z;
    double tilePixels = worldPixels / tiles;
    double left = centerX * worldPixels - width / 2.0;
    double top = centerY * worldPixels - height / 2.0;
    int firstX = (int) Math.floor(left / tilePixels);
    int lastX = (int) Math.floor((left + width) / tilePixels);
    int firstY = Math.max(0, (int) Math.floor(top / tilePixels));
    int lastY = Math.min(tiles - 1, (int) Math.floor((top + height) / tilePixels));
    boolean complete = true;
    Rect source = new Rect(0, 0, TILE_SIZE, TILE_SIZE);
    RectF target = new RectF();
    for (int ty = firstY; ty <= lastY; ty++) {
      for (int tx = firstX; tx <= lastX; tx++) {
        int wrapped = Math.floorMod(tx, tiles);
        Bitmap tile = tile(z, wrapped, ty, redraw);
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
    drawAttribution(canvas, width, height);
    return complete;
  }

  private void drawAttribution(Canvas canvas, int width, int height) {
    float size = Math.max(10f, Math.min(width, height) / 40f);
    attributionText.setTextSize(size);
    float textWidth = attributionText.measureText(attribution);
    float pad = size / 3;
    canvas.drawRect(
        width - textWidth - 3 * pad, height - size - 2 * pad, width, height, attributionBackground);
    canvas.drawText(attribution, width - textWidth - 1.5f * pad, height - 1.5f * pad, attributionText);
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
    if (failed.contains(key) || !loading.add(key)) return null;
    fetcher.execute(
        () -> {
          try {
            byte[] png = fetch(url(z, x, y));
            File parent = file.getParentFile();
            if (parent != null && (parent.isDirectory() || parent.mkdirs())) {
              File partial = new File(parent, y + ".png.part");
              Files.write(partial.toPath(), png);
              Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            Bitmap decoded = BitmapFactory.decodeByteArray(png, 0, png.length);
            if (decoded != null) memory.put(key, decoded);
            else failed.add(key);
          } catch (IOException | RuntimeException e) {
            failed.add(key);
            System.err.println("compose-preview: map tile " + key + ": " + e);
          } finally {
            loading.remove(key);
            if (redraw != null) main.post(redraw);
          }
        });
    return null;
  }

  private static byte[] fetch(String url) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
    connection.setRequestProperty("User-Agent", USER_AGENT);
    connection.setConnectTimeout(10_000);
    connection.setReadTimeout(20_000);
    try {
      int code = connection.getResponseCode();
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
}
