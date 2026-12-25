package ee.schimke.composeai.simulator.apksim.play.maps;

import android.animation.Animator;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.os.Bundle;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/**
 * The map: a plain View with what the app put on it, drawn in Mercator over a grid of the world (or over tiles, see
 * {@link MapTiles}), which drags, flings nothing, and zooms with two fingers, a double tap or its buttons.
 */
@SuppressLint("ViewConstructor")
final class MapSurface extends FrameLayout {
  // OnCameraMoveStartedListener
  static final int GESTURE = 1;
  static final int API = 2;
  static final int DEVELOPER = 3;
  static final float LEAST_ZOOM = 2;
  static final float MOST_ZOOM = 21;
  private static final int ANIMATION_MS = 500;

  final MapListeners listeners = new MapListeners();
  final MapSettings settings;
  private final MapTiles base = MapTiles.base(this::changed);
  private final List<MapOverlay> overlays = new ArrayList<>();
  private final float density = getResources().getDisplayMetrics().density;
  private int ids;
  private MapCamera camera = new MapCamera(new LatLng(0, 0), LEAST_ZOOM, 0, 0);
  private final int[] padding = new int[4];
  private ValueAnimator moving;
  private Runnable unstarted;  // its start, once the app's call is over
  private Consumer<Boolean> whenDone;
  private boolean gesture;  // the camera is dragged or pinched
  private MapOverlay.Marker window;
  private View windowView;
  private final RectF windowBounds = new RectF();
  private MapOverlay.Marker dragged;
  private Location location;
  private final TextView zoomIn = button("+", "Zoom in");
  private final TextView zoomOut = button("−", "Zoom out");
  private final TextView here = button("◎", "My Location");
  private final TextView compass = button("▲", "Compass");
  private final GestureDetector taps;
  private final ScaleGestureDetector pinch;

  MapSurface(Context context, MapSettings settings) {
    super(context);
    this.settings = settings;
    setWillNotDraw(false);
    setContentDescription(null);
    setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    setFocusable(true);
    LinearLayout zooms = new LinearLayout(context);
    zooms.setOrientation(LinearLayout.VERTICAL);
    zooms.addView(zoomIn);
    zooms.addView(zoomOut);
    addView(zooms, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.RIGHT));
    addView(here, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.RIGHT));
    addView(compass, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT));
    zoomIn.setOnClickListener(v -> animate(m -> m.camera.zoomed(m.camera.zoom() + 1), API, 0, null));
    zoomOut.setOnClickListener(v -> animate(m -> m.camera.zoomed(m.camera.zoom() - 1), API, 0, null));
    compass.setOnClickListener(v -> animate(m -> new MapCamera(m.camera.target(), m.camera.zoom(), 0, 0), API, 0, null));
    here.setOnClickListener(v -> {
      if (listeners.locationButton() || location == null) return;
      LatLng at = new LatLng(location.getLatitude(), location.getLongitude());
      animate(m -> m.camera.at(at).zoomed(Math.max(m.camera.zoom(), 15)), API, 0, null);
    });
    taps = new GestureDetector(context, new Taps());
    pinch = new ScaleGestureDetector(context, new Pinch());
    if (settings.camera != null) camera = clamped(settings.camera);
    settled();
  }

  private TextView button(String label, String description) {
    TextView b = new TextView(getContext());
    b.setText(label);
    b.setContentDescription(description);
    b.setTextSize(20);
    b.setTextColor(0xFF555555);
    b.setGravity(Gravity.CENTER);
    GradientDrawable back = new GradientDrawable();
    back.setColor(0xE6FFFFFF);
    back.setStroke(Math.round(density), 0x33000000);
    back.setCornerRadius(2 * density);
    b.setBackground(back);
    LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(Math.round(dp(40)), Math.round(dp(40)));
    b.setLayoutParams(size);
    b.setWidth(size.width);
    b.setHeight(size.height);
    return b;
  }

  float dp(float n) {
    return n * density;
  }

  int nextId() {
    return ids++;
  }

  ClassLoader appLoader() {
    return getContext().getApplicationContext().getClassLoader();
  }

  // What is on it

  void add(MapOverlay o) {
    overlays.add(o);
    sort();
    changed();
  }

  void removed(MapOverlay o) {
    overlays.remove(o);
    if (window == o) {
      window = null;
      windowView = null;
    }
    if (dragged == o) dragged = null;
    changed();
  }

  void clear() {
    for (MapOverlay o : new ArrayList<>(overlays)) o.remove();
  }

  /** From the bottom up: shapes, then markers, each by their z and then their age. */
  void sort() {
    overlays.sort(Comparator.<MapOverlay>comparingInt(o -> o instanceof MapOverlay.Marker ? 1 : 0).thenComparingDouble(o -> o.z));
  }

  void changed() {
    invalidate();
  }

  /** The first with that title, else with that id. */
  MapOverlay.Marker marker(String title) {
    MapOverlay.Marker byId = null;
    for (MapOverlay o : overlays) {
      if (!(o instanceof MapOverlay.Marker m)) continue;
      if (title.equals(m.title())) return m;
      if (title.equals(m.id)) byId = m;
    }
    return byId;
  }

  String describe() {
    StringBuilder out = new StringBuilder(String.format(java.util.Locale.ROOT, "camera=%.5f,%.5f zoom=%.2f tilt=%.0f bearing=%.0f type=%d",
        camera.target().lat(), camera.target().lng(), camera.zoom(), camera.tilt(), camera.bearing(), settings.type));
    List<String> markers = new ArrayList<>();
    int shapes = 0;
    for (MapOverlay o : overlays) {
      if (o instanceof MapOverlay.Marker m) {
        float[] p = toScreen(m.place());
        markers.add((m.title() == null ? m.id : m.title()) + "@" + Math.round(p[0]) + "," + Math.round(p[1]) + (m.visible ? "" : " hidden"));
      } else {
        shapes++;
      }
    }
    return out + " shapes=" + shapes + " markers=" + markers + (window == null ? "" : " window=" + window.title());
  }

  // Places and pixels

  MapCamera camera() {
    return camera;
  }

  private double world(float zoom) {
    return MapCamera.TILE_DP * density * Math.pow(2, zoom);
  }

  /** What the padding leaves of it. */
  RectF unpadded() {
    return new RectF(padding[0], padding[1], getWidth() - padding[2], getHeight() - padding[3]);
  }

  private float middleX() {
    return (padding[0] + getWidth() - padding[2]) / 2f;
  }

  private float middleY() {
    return (padding[1] + getHeight() - padding[3]) / 2f;
  }

  private float[] turned(double dx, double dy) {
    double a = Math.toRadians(-camera.bearing());
    return new float[] {(float) (middleX() + dx * Math.cos(a) - dy * Math.sin(a)), (float) (middleY() + dx * Math.sin(a) + dy * Math.cos(a))};
  }

  float[] toScreen(LatLng p) {
    double dx = MapCamera.x(p.lng()) - MapCamera.x(camera.target().lng());
    dx -= Math.rint(dx);  // the nearest of the worlds side by side
    double world = world(camera.zoom());
    return turned(dx * world, (MapCamera.y(p.lat()) - MapCamera.y(camera.target().lat())) * world);
  }

  LatLng fromScreen(float x, float y) {
    double a = Math.toRadians(camera.bearing());
    double dx = x - middleX();
    double dy = y - middleY();
    double world = world(camera.zoom());
    return new LatLng(MapCamera.lat(MapCamera.y(camera.target().lat()) + (dx * Math.sin(a) + dy * Math.cos(a)) / world),
        MapCamera.lng(MapCamera.x(camera.target().lng()) + (dx * Math.cos(a) - dy * Math.sin(a)) / world));
  }

  float pixels(double meters, double lat) {
    return (float) (meters / (40_075_016.686 * Math.cos(Math.toRadians(lat))) * world(camera.zoom()));
  }

  /** A line of places, x and y in turn, in one piece also over the date line. */
  float[] project(List<LatLng> points, boolean geodesic) {
    List<LatLng> all = geodesic ? greatCircle(points) : points;
    float[] out = new float[all.size() * 2];
    double world = world(camera.zoom());
    double cy = MapCamera.y(camera.target().lat());
    double before = 0;
    for (int i = 0; i < all.size(); i++) {
      double x = MapCamera.x(all.get(i).lng()) - MapCamera.x(camera.target().lng());
      x -= Math.rint(x - before);
      before = x;
      float[] p = turned(x * world, (MapCamera.y(all.get(i).lat()) - cy) * world);
      out[2 * i] = p[0];
      out[2 * i + 1] = p[1];
    }
    return out;
  }

  private static List<LatLng> greatCircle(List<LatLng> points) {
    List<LatLng> out = new ArrayList<>();
    for (int i = 0; i < points.size(); i++) {
      if (i > 0) {
        double[] a = vector(points.get(i - 1));
        double[] b = vector(points.get(i));
        double angle = Math.acos(Math.max(-1, Math.min(1, a[0] * b[0] + a[1] * b[1] + a[2] * b[2])));
        int parts = (int) Math.ceil(Math.toDegrees(angle));
        for (int n = 1; n < parts && Math.sin(angle) > 1e-9; n++) {
          double s = Math.sin(angle * (parts - n) / parts) / Math.sin(angle);
          double t = Math.sin(angle * n / parts) / Math.sin(angle);
          double x = s * a[0] + t * b[0];
          double y = s * a[1] + t * b[1];
          out.add(new LatLng(Math.toDegrees(Math.atan2(s * a[2] + t * b[2], Math.hypot(x, y))), Math.toDegrees(Math.atan2(y, x))));
        }
      }
      out.add(points.get(i));
    }
    return out;
  }

  private static double[] vector(LatLng p) {
    double lat = Math.toRadians(p.lat());
    double lng = Math.toRadians(p.lng());
    return new double[] {Math.cos(lat) * Math.cos(lng), Math.cos(lat) * Math.sin(lng), Math.sin(lat)};
  }

  // The camera

  /** Where an update takes the map from where it is. */
  interface Update {
    MapCamera apply(MapSurface map);
  }

  private MapCamera clamped(MapCamera c) {
    LatLng at = settings.within == null ? c.target() : settings.within.nearest(c.target());
    return new MapCamera(at, Math.max(settings.minZoom, Math.min(settings.maxZoom, c.zoom())), Math.max(0, Math.min(67.5f, c.tilt())),
        (c.bearing() % 360 + 360) % 360);
  }

  /** So that both corners are in view, in {@code w} by {@code h} pixels when they are given. */
  MapCamera fitting(LatLng.Bounds b, int w, int h, int margin) {
    float width = (w > 0 ? w : getWidth()) - padding[0] - padding[2] - 2f * margin;
    float height = (h > 0 ? h : getHeight()) - padding[1] - padding[3] - 2f * margin;
    if (getWidth() == 0 && w <= 0) {
      throw new IllegalStateException("Error using newLatLngBounds(LatLngBounds, int): Map size can't be 0. Most likely, layout has not yet "
          + "occured for the map view.  Either wait until layout has occurred or use newLatLngBounds(LatLngBounds, int, int, int) which "
          + "allows you to specify the map's dimensions.");
    }
    double across = b.width() / 360;
    double down = MapCamera.y(b.southwest().lat()) - MapCamera.y(b.northeast().lat());
    double scale = Math.min(Math.max(1, width) / Math.max(across, 1e-12), Math.max(1, height) / Math.max(down, 1e-12));
    return new MapCamera(b.center(), (float) Math.min(MOST_ZOOM, Math.log(scale / (MapCamera.TILE_DP * density)) / Math.log(2)), 0, 0);
  }

  MapCamera scrolled(float x, float y) {
    return camera.at(fromScreen(middleX() + x, middleY() + y));
  }

  /** The place under a pixel stays there. */
  MapCamera zoomedAt(float zoom, float x, float y) {
    MapCamera to = clamped(camera.zoomed(zoom));
    double part = 1 - Math.pow(2, camera.zoom() - to.zoom());
    return scrolled((float) ((x - middleX()) * part), (float) ((y - middleY()) * part)).zoomed(to.zoom());
  }

  void move(MapCamera to, int why) {
    stop();
    MapCamera target = clamped(to);
    camera = target;
    settled();
    post(() -> {  // the app hears it once its call is over
      listeners.moveStarted(why);
      listeners.moved();
      listeners.idle(camera);
    });
  }

  void stop() {
    if (unstarted != null) {  // it has told nobody anything yet
      removeCallbacks(unstarted);
      unstarted = null;
      moving = null;
      Consumer<Boolean> done = whenDone;
      whenDone = null;
      if (done != null) done.accept(false);
    } else if (moving != null) {
      moving.cancel();
    }
  }

  /** The view is gone for good. */
  void close() {
    stop();
    if (base != null) base.close();
    for (MapOverlay o : overlays) if (o instanceof MapOverlay.Tiles t) t.close();
  }

  /** {@code done} hears whether it got there. */
  void animate(Update update, int why, int ms, Consumer<Boolean> done) {
    stop();
    MapCamera from = camera;
    MapCamera to = clamped(update.apply(this));
    ValueAnimator a = ValueAnimator.ofFloat(0, 1).setDuration(ms > 0 ? ms : ANIMATION_MS);
    a.addUpdateListener(v -> {
      camera = from.between(to, v.getAnimatedFraction());
      settled();
      listeners.moved();
    });
    a.addListener(new Animator.AnimatorListener() {
      private boolean canceled;

      @Override
      public void onAnimationRepeat(Animator ignored) {}

      @Override
      public void onAnimationStart(Animator ignored) {
        listeners.moveStarted(why);
      }

      @Override
      public void onAnimationCancel(Animator ignored) {
        canceled = true;
        listeners.moveCanceled();
      }

      @Override
      public void onAnimationEnd(Animator ignored) {
        if (moving == a) moving = null;
        if (done != null) done.accept(!canceled);
        if (!canceled) listeners.idle(camera);
      }
    });
    moving = a;
    whenDone = done;
    unstarted = () -> {
      unstarted = null;
      a.start();
    };
    post(unstarted);
  }

  /** The buttons follow the settings and the camera. */
  void settled() {
    zoomIn.setVisibility(settings.zoomControls ? VISIBLE : GONE);
    zoomOut.setVisibility(settings.zoomControls ? VISIBLE : GONE);
    zoomIn.setEnabled(camera.zoom() < settings.maxZoom);
    zoomOut.setEnabled(camera.zoom() > settings.minZoom);
    here.setVisibility(settings.myLocation && settings.myLocationButton ? VISIBLE : GONE);
    compass.setVisibility(settings.compass && (camera.bearing() != 0 || camera.tilt() != 0) ? VISIBLE : GONE);
    compass.setRotation(-camera.bearing());
    changed();
  }

  /** The zoom limits or the bounds changed. */
  void limit() {
    MapCamera now = clamped(camera);
    if (!now.equals(camera)) move(now, DEVELOPER);
    else settled();
  }

  void padding(int left, int top, int right, int bottom) {
    padding[0] = left;
    padding[1] = top;
    padding[2] = right;
    padding[3] = bottom;
    int m = Math.round(dp(10));
    for (int i = 0; i < getChildCount(); i++) {
      ((LayoutParams) getChildAt(i).getLayoutParams()).setMargins(left + m, top + m, right + m, bottom + m);
    }
    requestLayout();
    changed();
  }

  void location(Location at) {
    location = at;
    changed();
  }

  Location location() {
    return location;
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    padding(padding[0], padding[1], padding[2], padding[3]);
    Maps.shown(this, true);
  }

  @Override
  protected void onDetachedFromWindow() {
    super.onDetachedFromWindow();
    Maps.shown(this, false);
  }

  // Drawing

  @Override
  protected void onDraw(Canvas canvas) {
    boolean dark = settings.dark(getResources().getConfiguration());
    int land = switch (settings.type) {
      case 2, 4 -> 0xFF23343B;  // satellite, hybrid
      case 3 -> 0xFFE3EBDD;  // terrain
      default -> dark ? 0xFF242F3E : settings.background != 0 ? settings.background : 0xFFEDEEEA;
    };
    canvas.drawColor(land);
    if (settings.type != 0) {
      if (base != null) drawTiles(canvas, base, 255);
      else grid(canvas, Color.luminance(land) < 0.4f ? 0x33FFFFFF : 0x26405060);
    }
    for (MapOverlay o : overlays) if (o.visible) o.draw(canvas);
    if (settings.myLocation && location != null) drawLocation(canvas);
    if (window != null) drawWindow(canvas);
    String said = base == null || settings.type == 0 ? null : MapTiles.attribution();
    if (said != null) {
      Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
      p.setTextSize(dp(10));
      float w = p.measureText(said);
      p.setColor(0xCCFFFFFF);
      canvas.drawRect(getWidth() - w - dp(6), getHeight() - dp(15), getWidth(), getHeight(), p);
      p.setColor(0xFF333333);
      canvas.drawText(said, getWidth() - w - dp(3), getHeight() - dp(4), p);
    }
    if (listeners.awaitsLoaded() && (base == null || base.idle())) post(listeners::loaded);
  }

  /** Meridians and parallels, at a round distance that suits the zoom, with their degrees. */
  private void grid(Canvas canvas, int color) {
    Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    line.setColor(color);
    line.setStrokeWidth(Math.max(1, density / 2));
    Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    text.setColor(color | 0x66000000);
    text.setTextSize(dp(9));
    double world = world(camera.zoom());
    double step = 0;
    for (double s : new double[] {30, 10, 5, 2, 1, 0.5, 0.2, 0.1, 0.05, 0.02, 0.01, 0.005, 0.002, 0.001, 0.0005, 0.0002, 0.0001, 0.00005}) {
      step = s;
      if (s / 360 * world < dp(110)) break;
    }
    double radius = Math.hypot(getWidth(), getHeight()) / world;
    double cx = MapCamera.x(camera.target().lng());
    double cy = MapCamera.y(camera.target().lat());
    int digits = step >= 1 ? 0 : step >= 0.1 ? 1 : step >= 0.01 ? 2 : step >= 0.001 ? 3 : step >= 0.0001 ? 4 : 5;
    float far = (float) (radius * world);
    for (double lng = Math.ceil(MapCamera.lng(cx - radius) / step) * step; lng <= MapCamera.lng(cx + radius); lng += step) {
      double dx = (MapCamera.x(lng) - cx) * world;
      float[] a = turned(dx, -far);
      float[] b = turned(dx, far);
      canvas.drawLine(a[0], a[1], b[0], b[1], line);
      if (camera.bearing() == 0) canvas.drawText(degrees(new LatLng(0, lng).lng(), digits, "E", "W"), a[0] + dp(2), padding[1] + dp(10), text);
    }
    double top = MapCamera.lat(Math.max(0, cy - radius));
    for (double lat = Math.max(-85, Math.ceil(MapCamera.lat(Math.min(1, cy + radius)) / step) * step); lat <= top; lat += step) {
      double dy = (MapCamera.y(lat) - cy) * world;
      float[] a = turned(-far, dy);
      float[] b = turned(far, dy);
      canvas.drawLine(a[0], a[1], b[0], b[1], line);
      if (camera.bearing() == 0) canvas.drawText(degrees(lat, digits, "N", "S"), padding[0] + dp(2), a[1] - dp(2), text);
    }
  }

  private static String degrees(double d, int digits, String up, String down) {
    return String.format(java.util.Locale.ROOT, "%." + digits + "f°%s", Math.abs(d), Math.abs(d) < 1e-9 ? "" : d > 0 ? up : down);
  }

  void drawTiles(Canvas canvas, MapTiles tiles, int alpha) {
    int z = Math.max(0, Math.min(tiles.most(), Math.round(camera.zoom())));
    int count = 1 << z;
    double world = world(camera.zoom());
    double size = world / count;
    double cx = MapCamera.x(camera.target().lng()) * count;
    double cy = MapCamera.y(camera.target().lat()) * count;
    double reach = Math.hypot(Math.max(middleX(), getWidth() - middleX()), Math.max(middleY(), getHeight() - middleY())) / size;
    double acrossX = camera.bearing() == 0 ? Math.max(middleX(), getWidth() - middleX()) / size : reach;
    double acrossY = camera.bearing() == 0 ? Math.max(middleY(), getHeight() - middleY()) / size : reach;
    Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    paint.setAlpha(alpha);
    canvas.save();
    canvas.translate(middleX(), middleY());
    canvas.rotate(-camera.bearing());
    for (int y = Math.max(0, (int) Math.floor(cy - acrossY)); y <= Math.min(count - 1, (int) Math.floor(cy + acrossY)); y++) {
      for (int x = (int) Math.floor(cx - acrossX); x <= (int) Math.floor(cx + acrossX); x++) {
        Bitmap b = tiles.get(z, Math.floorMod(x, count), y);
        if (b == null || b == MapTiles.NONE) continue;
        canvas.drawBitmap(b, null, new RectF((float) ((x - cx) * size), (float) ((y - cy) * size), (float) ((x + 1 - cx) * size), (float) ((y + 1 - cy) * size)), paint);
      }
    }
    canvas.restore();
  }

  private void drawLocation(Canvas canvas) {
    float[] p = toScreen(new LatLng(location.getLatitude(), location.getLongitude()));
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    paint.setColor(0x334285F4);
    canvas.drawCircle(p[0], p[1], pixels(location.getAccuracy(), location.getLatitude()), paint);
    paint.setColor(Color.WHITE);
    canvas.drawCircle(p[0], p[1], dp(9), paint);
    paint.setColor(0xFF4285F4);
    canvas.drawCircle(p[0], p[1], dp(6.5f), paint);
  }

  // The info window: a picture of a View, as on a device

  MapOverlay.Marker window() {
    return window;
  }

  void showWindow(MapOverlay.Marker of) {
    if (window != null && window != of) {
      MapOverlay.Marker closed = window;
      window = null;
      listeners.onMarker(MapListeners.WINDOW_CLOSE, closed);
    }
    window = of;
    windowView = of == null ? null : windowView();  // asked for once, as it is shown
    if (windowView == null) window = null;
    changed();
  }

  static void layOut(View v, int width, int height) {
    ViewGroup.LayoutParams given = v.getLayoutParams();
    v.measure(given != null && given.width > 0 ? MeasureSpec.makeMeasureSpec(given.width, MeasureSpec.EXACTLY) : MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
        given != null && given.height > 0 ? MeasureSpec.makeMeasureSpec(given.height, MeasureSpec.EXACTLY) : MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST));
    v.layout(0, 0, v.getMeasuredWidth(), v.getMeasuredHeight());
  }

  private View windowView() {
    View whole = listeners.window(window, 1);
    if (whole != null) return whole;
    View contents = listeners.window(window, 2);
    if (contents == null && window.title() == null && window.snippet() == null) return null;
    LinearLayout box = new LinearLayout(getContext());
    box.setOrientation(LinearLayout.VERTICAL);
    int m = Math.round(dp(10));
    box.setPadding(m, m, m, m);
    GradientDrawable back = new GradientDrawable();
    back.setColor(Color.WHITE);
    back.setCornerRadius(dp(8));
    back.setStroke(Math.round(density), 0x33000000);
    box.setBackground(back);
    if (contents != null) {
      if (contents.getParent() instanceof ViewGroup old) old.removeView(contents);
      box.addView(contents);
      return box;
    }
    if (window.title() != null) line(box, window.title(), Color.BLACK, true);
    if (window.snippet() != null) line(box, window.snippet(), 0xFF666666, false);
    return box;
  }

  private void line(LinearLayout box, String text, int color, boolean title) {
    TextView t = new TextView(getContext());
    t.setText(text);
    t.setTextColor(color);
    t.setTextSize(title ? 14 : 12);
    if (title) t.setTypeface(null, android.graphics.Typeface.BOLD);
    box.addView(t);
  }

  private void drawWindow(Canvas canvas) {
    View v = windowView;
    windowBounds.setEmpty();
    if (!window.visible) return;
    layOut(v, getWidth(), getHeight());
    float[] at = window.windowAt();
    windowBounds.set(at[0] - v.getWidth() / 2f, at[1] - v.getHeight(), at[0] + v.getWidth() / 2f, at[1]);
    canvas.save();
    canvas.translate(windowBounds.left, windowBounds.top);
    v.draw(canvas);
    canvas.restore();
  }

  void windowTapped(MapOverlay.Marker of) {
    listeners.onMarker(MapListeners.WINDOW_CLICK, of);
  }

  /** The map as it looks, without its buttons. */
  Bitmap picture(Bitmap into) {
    Bitmap b = into != null ? into : Bitmap.createBitmap(Math.max(1, getWidth()), Math.max(1, getHeight()), Bitmap.Config.ARGB_8888);
    onDraw(new Canvas(b));
    return b;
  }

  // Fingers

  /** What a tap does: the info window's, a marker's, a shape's, or the map's. */
  void tapped(float x, float y) {
    if (window != null && windowBounds.contains(x, y)) {
      windowTapped(window);
      return;
    }
    for (int i = overlays.size() - 1; i >= 0; i--) {
      MapOverlay o = overlays.get(i);
      if (!o.visible || !o.clickable || !o.at(x, y)) continue;
      if (o instanceof MapOverlay.Marker m) tapped(m);
      else listeners.onShape(o);
      return;
    }
    if (settings.myLocation && location != null) {
      float[] p = toScreen(new LatLng(location.getLatitude(), location.getLongitude()));
      if (Math.hypot(x - p[0], y - p[1]) < dp(12) && listeners.onLocation(location)) return;
    }
    showWindow(null);
    listeners.onPlace(MapListeners.MAP_CLICK, fromScreen(x, y));
  }

  /** Unless the app says it has done all there is to do, the map goes there and shows the info window. */
  void tapped(MapOverlay.Marker m) {
    if (listeners.markerClick(m) || m.removed) return;
    showWindow(m);
    animate(map -> map.camera.at(m.place()), API, 0, null);
  }

  private MapOverlay.Marker markerAt(float x, float y) {
    for (int i = overlays.size() - 1; i >= 0; i--) {
      if (overlays.get(i) instanceof MapOverlay.Marker m && m.visible && m.at(x, y)) return m;
    }
    return null;
  }

  private void gestureMoved(MapCamera to) {
    if (!gesture) {
      stop();
      gesture = true;
      listeners.moveStarted(GESTURE);
    }
    camera = clamped(to);
    settled();
    listeners.moved();
  }

  @SuppressLint("ClickableViewAccessibility")
  @Override
  public boolean onTouchEvent(MotionEvent e) {
    if (dragged != null) {
      if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
        dragged.place(fromScreen(e.getX(), e.getY() - dp(20)));  // above the finger
        listeners.drag(2, dragged);
        changed();
      } else if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
        MapOverlay.Marker dropped = dragged;
        dragged = null;
        listeners.drag(3, dropped);
      }
      return true;
    }
    pinch.onTouchEvent(e);
    taps.onTouchEvent(e);
    if (gesture && (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL)) {
      gesture = false;
      listeners.idle(camera);
    }
    return true;
  }

  private final class Taps extends GestureDetector.SimpleOnGestureListener {
    @Override
    public boolean onDown(MotionEvent e) {
      return true;
    }

    @Override
    public boolean onSingleTapUp(MotionEvent e) {
      if (settings.zoomGestures) return false;  // it may be the first of two
      tapped(e.getX(), e.getY());
      return true;
    }

    @Override
    public boolean onSingleTapConfirmed(MotionEvent e) {
      if (settings.zoomGestures) tapped(e.getX(), e.getY());
      return true;
    }

    @Override
    public boolean onDoubleTap(MotionEvent e) {
      if (settings.zoomGestures) animate(m -> m.zoomedAt(m.camera.zoom() + 1, e.getX(), e.getY()), GESTURE, 0, null);
      return true;
    }

    @Override
    public void onLongPress(MotionEvent e) {
      if (window != null && windowBounds.contains(e.getX(), e.getY())) {
        listeners.onMarker(MapListeners.WINDOW_LONG_CLICK, window);
        return;
      }
      MapOverlay.Marker m = markerAt(e.getX(), e.getY());
      if (m != null && m.draggable) {
        dragged = m;
        listeners.drag(1, m);
      } else {
        listeners.onPlace(MapListeners.MAP_LONG_CLICK, fromScreen(e.getX(), e.getY()));
      }
    }

    @Override
    public boolean onScroll(MotionEvent from, MotionEvent to, float dx, float dy) {
      if (settings.scrollGestures && (!pinch.isInProgress() || settings.scrollDuringZoom)) gestureMoved(scrolled(dx, dy));
      return true;
    }
  }

  private final class Pinch extends ScaleGestureDetector.SimpleOnScaleGestureListener {
    @Override
    public boolean onScale(ScaleGestureDetector d) {
      if (settings.zoomGestures) {
        gestureMoved(zoomedAt((float) (camera.zoom() + Math.log(d.getScaleFactor()) / Math.log(2)), d.getFocusX(), d.getFocusY()));
      }
      return true;
    }
  }

  // Accessibility: the map says what it is, and its markers are nodes of their own, which a UI test finds by title

  @Override
  public AccessibilityNodeProvider getAccessibilityNodeProvider() {
    return nodes;
  }

  private final AccessibilityNodeProvider nodes = new AccessibilityNodeProvider() {
    /** The abstract class has it as Robolectric changed it, which javac does not see (as RemoteProviders). */
    public Object $$robo$getData() {
      try {
        return AccessibilityNodeProvider.class.getDeclaredField("__robo_data__").get(this);
      } catch (ReflectiveOperationException e) {
        return null;
      }
    }

    @Override
    public AccessibilityNodeInfo createAccessibilityNodeInfo(int id) {
      if (id == HOST_VIEW_ID) {
        AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(MapSurface.this);
        onInitializeAccessibilityNodeInfo(info);
        if (info.getContentDescription() == null) info.setContentDescription("Google Map");
        for (int i = 0; i < overlays.size(); i++) {
          if (overlays.get(i) instanceof MapOverlay.Marker m && m.visible) info.addChild(MapSurface.this, number(m));
        }
        return info;
      }
      MapOverlay.Marker m = numbered(id);
      if (m == null) return null;
      AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(MapSurface.this, id);
      info.setPackageName(getContext().getPackageName());
      info.setClassName("android.view.View");
      info.setParent(MapSurface.this);
      info.setContentDescription(m.description());
      info.setClickable(true);
      info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
      info.setEnabled(true);
      android.graphics.Rect r = new android.graphics.Rect();
      m.drawn().round(r);
      info.setVisibleToUser(isShown() && r.intersects(0, 0, getWidth(), getHeight()));
      int[] at = new int[2];
      getLocationOnScreen(at);
      r.offset(at[0], at[1]);
      info.setBoundsInScreen(r);
      return info;
    }

    @Override
    public boolean performAction(int id, int action, Bundle arguments) {
      if (id == HOST_VIEW_ID) return performAccessibilityAction(action, arguments);
      MapOverlay.Marker m = numbered(id);
      if (m == null || action != AccessibilityNodeInfo.ACTION_CLICK) return false;
      tapped(m);
      return true;
    }
  };

  private static int number(MapOverlay m) {
    return Integer.parseInt(m.id.substring(1));
  }

  private MapOverlay.Marker numbered(int id) {
    for (MapOverlay o : overlays) if (o instanceof MapOverlay.Marker m && number(m) == id) return m;
    return null;
  }
}
