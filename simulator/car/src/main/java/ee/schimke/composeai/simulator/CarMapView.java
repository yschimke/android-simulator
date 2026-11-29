package ee.schimke.composeai.simulator;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.View;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The map of a {@code PlaceListMapTemplate} as the car's host draws it from the template's own
 * data: the anchor and each row's {@code Place}, plotted where their coordinates fall relative to
 * each other on a Web-Mercator map, with the row's marker label (else its number in the list). With
 * {@code --map-tiles} the markers sit on raster tiles ({@link MapTiles}); without, on a plain grid.
 * The points and labels are what an app puts on the host's map, and what a test checks.
 */
final class CarMapView extends View {

  /** One marker: where, what it says, and whether it is the template's anchor. */
  static final class Marker {
    final double latitude;
    final double longitude;
    final String label;
    final String name;
    final boolean anchor;

    Marker(double latitude, double longitude, String label, String name, boolean anchor) {
      this.latitude = latitude;
      this.longitude = longitude;
      this.label = label;
      this.name = name;
      this.anchor = anchor;
    }
  }

  private static final int LAND = 0xFF2B3138;
  private static final int GRID = 0xFF353C44;
  private static final int MARKER = 0xFF8AB4F8;
  private static final int ANCHOR = 0xFFF28B82;
  private static final int LABEL = 0xFF0E1114;
  private static final int TEXT = 0xFFE8EAED;

  private final List<Marker> markers;
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Runnable redraw = this::invalidate;

  CarMapView(Context context, List<Marker> markers) {
    super(context);
    this.markers = new ArrayList<>(markers);
    setContentDescription(describe(this.markers));
  }

  /** "map: A droidcon (51.53, -0.10); anchor (51.50, -0.12)", what the hierarchy reads. */
  static String describe(List<Marker> markers) {
    StringBuilder out = new StringBuilder("map:");
    for (int i = 0; i < markers.size(); i++) {
      Marker m = markers.get(i);
      out.append(i == 0 ? " " : "; ");
      out.append(m.anchor ? "anchor" : m.label);
      if (m.name != null && !m.name.isEmpty()) out.append(' ').append(m.name);
      out.append(String.format(Locale.ROOT, " (%.4f, %.4f)", m.latitude, m.longitude));
    }
    return out.toString();
  }

  /**
   * The Web-Mercator camera fitted to [markers] in a [width] x [height] box, inset by [inset]:
   * {centerX, centerY, worldPixels}, the centre in Mercator units (0–1) and how wide the whole world
   * is in pixels. The span is at least about a kilometre, so one point sits in the middle.
   */
  static double[] camera(List<Marker> markers, float width, float height, float inset) {
    double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE;
    double minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
    for (Marker m : markers) {
      double x = MapTiles.mercatorX(m.longitude);
      double y = MapTiles.mercatorY(m.latitude);
      minX = Math.min(minX, x);
      maxX = Math.max(maxX, x);
      minY = Math.min(minY, y);
      maxY = Math.max(maxY, y);
    }
    if (markers.isEmpty()) {
      minX = maxX = 0.5;
      minY = maxY = 0.5;
    }
    double centerY = (minY + maxY) / 2;
    // About a kilometre at the markers' latitude, in Mercator units.
    double latitude = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * centerY))));
    double minSpan = 1000.0 / (40_075_016.686 * Math.cos(Math.toRadians(latitude)));
    double spanX = Math.max(maxX - minX, minSpan);
    double spanY = Math.max(maxY - minY, minSpan);
    double usableW = Math.max(width - 2 * inset, 1);
    double usableH = Math.max(height - 2 * inset, 1);
    double worldPixels = Math.min(usableW / spanX, usableH / spanY);
    worldPixels = Math.min(worldPixels, MapTiles.TILE_SIZE * (double) (1 << MapTiles.MAX_ZOOM));
    return new double[] {(minX + maxX) / 2, centerY, worldPixels};
  }

  /** [markers]' positions in a [width] x [height] box under [camera] (see {@link #camera}). */
  static float[][] project(List<Marker> markers, float width, float height, double[] camera) {
    float[][] out = new float[markers.size()][2];
    for (int i = 0; i < markers.size(); i++) {
      Marker m = markers.get(i);
      out[i][0] = (float) (width / 2 + (MapTiles.mercatorX(m.longitude) - camera[0]) * camera[2]);
      out[i][1] = (float) (height / 2 + (MapTiles.mercatorY(m.latitude) - camera[1]) * camera[2]);
    }
    return out;
  }

  @Override
  protected void onDraw(Canvas canvas) {
    float density = getResources().getDisplayMetrics().density;
    int width = getWidth();
    int height = getHeight();
    float w = width;
    float h = height;
    float corner = 12 * density;
    float radius = 12 * density;
    double[] camera = camera(markers, w, h, radius * 2);
    MapTiles tiles = MapTiles.get();
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(LAND);
    canvas.drawRoundRect(0, 0, w, h, corner, corner, paint);
    if (tiles != null) {
      canvas.save();
      Path clip = new Path();
      clip.addRoundRect(0, 0, w, h, corner, corner, Path.Direction.CW);
      canvas.clipPath(clip);
      tiles.draw(canvas, width, height, camera[0], camera[1], camera[2], redraw);
      canvas.restore();
    } else {
      paint.setColor(GRID);
      paint.setStrokeWidth(density);
      for (float x = w / 6; x < w; x += w / 6) canvas.drawLine(x, 0, x, h, paint);
      for (float y = h / 4; y < h; y += h / 4) canvas.drawLine(0, y, w, y, paint);
    }

    float[][] points = project(markers, w, h, camera);
    paint.setTypeface(Typeface.DEFAULT_BOLD);
    paint.setTextAlign(Paint.Align.CENTER);
    for (int i = 0; i < markers.size(); i++) {
      Marker m = markers.get(i);
      float x = points[i][0];
      float y = points[i][1];
      if (tiles != null) {
        // A dark ring keeps the marker legible on light tiles.
        paint.setColor(LABEL);
        canvas.drawCircle(x, y, (m.anchor ? radius * 0.7f : radius) + 2 * density, paint);
      }
      paint.setColor(m.anchor ? ANCHOR : MARKER);
      canvas.drawCircle(x, y, m.anchor ? radius * 0.7f : radius, paint);
      if (!m.anchor && m.label != null) {
        paint.setColor(LABEL);
        paint.setTextSize(12 * density);
        canvas.drawText(m.label, x, y + 4 * density, paint);
      }
    }
    if (tiles == null) {
      paint.setColor(TEXT);
      paint.setTypeface(Typeface.DEFAULT);
      paint.setTextAlign(Paint.Align.LEFT);
      paint.setTextSize(11 * density);
      canvas.drawText("Simulated map (no tiles)", 8 * density, h - 8 * density, paint);
    }
  }
}
