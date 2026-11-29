package ee.schimke.composeai.simulator;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.View;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The map of a {@code PlaceListMapTemplate} as the car's host draws it from the template's own
 * data: the anchor and each row's {@code Place}, plotted where their coordinates fall relative to
 * each other, with the row's marker label (else its number in the list). There are no map tiles:
 * the points and labels are what an app puts on the host's map, and what a test checks.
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
   * [markers]' positions in a [width] x [height] box, inset by [inset]: an equirectangular
   * projection scaled by the latitude's cosine, fitted to the points' extent (at least about a
   * kilometre, so one point sits in the middle), north up.
   */
  static float[][] project(List<Marker> markers, float width, float height, float inset) {
    float[][] out = new float[markers.size()][2];
    if (markers.isEmpty()) return out;
    double minLat = Double.MAX_VALUE, maxLat = -Double.MAX_VALUE;
    double minLng = Double.MAX_VALUE, maxLng = -Double.MAX_VALUE;
    for (Marker m : markers) {
      minLat = Math.min(minLat, m.latitude);
      maxLat = Math.max(maxLat, m.latitude);
      minLng = Math.min(minLng, m.longitude);
      maxLng = Math.max(maxLng, m.longitude);
    }
    double scale = Math.cos(Math.toRadians((minLat + maxLat) / 2));
    double spanX = Math.max((maxLng - minLng) * scale, 0.01);
    double spanY = Math.max(maxLat - minLat, 0.01);
    double usableW = Math.max(width - 2 * inset, 1);
    double usableH = Math.max(height - 2 * inset, 1);
    double pixels = Math.min(usableW / spanX, usableH / spanY);
    double centerX = (minLng + maxLng) / 2 * scale;
    double centerY = (minLat + maxLat) / 2;
    for (int i = 0; i < markers.size(); i++) {
      Marker m = markers.get(i);
      out[i][0] = (float) (width / 2 + (m.longitude * scale - centerX) * pixels);
      out[i][1] = (float) (height / 2 - (m.latitude - centerY) * pixels);
    }
    return out;
  }

  @Override
  protected void onDraw(Canvas canvas) {
    float density = getResources().getDisplayMetrics().density;
    float w = getWidth();
    float h = getHeight();
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(LAND);
    canvas.drawRoundRect(0, 0, w, h, 12 * density, 12 * density, paint);
    paint.setColor(GRID);
    paint.setStrokeWidth(density);
    for (float x = w / 6; x < w; x += w / 6) canvas.drawLine(x, 0, x, h, paint);
    for (float y = h / 4; y < h; y += h / 4) canvas.drawLine(0, y, w, y, paint);

    float radius = 12 * density;
    float[][] points = project(markers, w, h, radius * 2);
    paint.setTypeface(Typeface.DEFAULT_BOLD);
    paint.setTextAlign(Paint.Align.CENTER);
    for (int i = 0; i < markers.size(); i++) {
      Marker m = markers.get(i);
      float x = points[i][0];
      float y = points[i][1];
      paint.setColor(m.anchor ? ANCHOR : MARKER);
      canvas.drawCircle(x, y, m.anchor ? radius * 0.7f : radius, paint);
      if (!m.anchor && m.label != null) {
        paint.setColor(LABEL);
        paint.setTextSize(12 * density);
        canvas.drawText(m.label, x, y + 4 * density, paint);
      }
    }
    paint.setColor(TEXT);
    paint.setTypeface(Typeface.DEFAULT);
    paint.setTextAlign(Paint.Align.LEFT);
    paint.setTextSize(11 * density);
    canvas.drawText("Simulated map (no tiles)", 8 * density, h - 8 * density, paint);
  }
}
