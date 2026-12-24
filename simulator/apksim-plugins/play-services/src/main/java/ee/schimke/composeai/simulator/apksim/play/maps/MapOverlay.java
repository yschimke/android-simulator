package ee.schimke.composeai.simulator.apksim.play.maps;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.IBinder;
import android.os.Parcel;
import android.view.View;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.ArrayList;
import java.util.List;

/** Something the app put on the map, as it holds on to it. The call numbers are the client's. */
abstract class MapOverlay extends MapsBinder {
  /** The numbers of the calls that all have, each interface its own; 0 for one it lacks. */
  record Calls(int id, int setZ, int getZ, int setVisible, int isVisible, int setClickable, int isClickable, int setTag, int getTag,
      int equals, int hash) {}

  final MapSurface map;
  private final Calls calls;
  final String id;
  float z;
  boolean visible = true;
  boolean clickable;
  private Object tag;
  boolean removed;

  MapOverlay(MapSurface map, String descriptor, Calls calls, String prefix) {
    super(MODEL + descriptor);
    this.map = map;
    this.calls = calls;
    this.id = prefix + map.nextId();
  }

  abstract void draw(Canvas canvas);

  /** Whether a tap there is on it. */
  boolean at(float x, float y) {
    return false;
  }

  /** The numbers of its own. */
  abstract boolean own(int code, Parcel data, Parcel reply);

  void remove() {
    removed = true;
    map.removed(this);
  }

  @Override
  public final boolean call(int code, Parcel data, Parcel reply) {
    if (code == 1) {
      remove();
      return true;
    }
    if (code == calls.id) return answer(reply, id);
    if (code == calls.getZ) return answer(reply, z);
    if (code == calls.isVisible) return answer(reply, visible);
    if (code == calls.isClickable) return answer(reply, clickable);
    if (code == calls.getTag) return answer(reply, wrap(tag));
    if (code == calls.equals) return answer(reply, data.readStrongBinder() == this);
    if (code == calls.hash) return answer(reply, System.identityHashCode(this));
    if (code == calls.setZ) {
      z = data.readFloat();
      map.sort();
    } else if (code == calls.setVisible) {
      visible = data.readInt() != 0;
    } else if (code == calls.setClickable) {
      clickable = data.readInt() != 0;
    } else if (code == calls.setTag) {
      tag = unwrap(data.readStrongBinder());
    } else if (!own(code, data, reply)) {
      return false;
    }
    if (reply == null || reply.dataSize() == 0) map.changed();  // it only asked: an info window's adapter does as it is drawn
    return true;
  }

  // Lines: their pattern (type 0 dash, 1 dot, 2 gap; length) and corners (0 miter, 1 bevel, 2 round)

  private record Pattern(int type, float length) {}

  final class Line {
    float width = 10;
    int color = Color.BLACK;
    int joint;
    private List<Pattern> pattern;

    void pattern(List<SafeParcels.Fields> items) {
      pattern = new ArrayList<>();
      for (SafeParcels.Fields f : items) pattern.add(new Pattern(f.integer(2, 0), f.floating(3, 0)));
      if (pattern.isEmpty()) pattern = null;
    }

    boolean readPattern(Parcel data) {
      List<SafeParcels.Fields> items = new ArrayList<>();
      int n = data.readInt();
      for (int i = 0; i < n; i++) items.add(SafeParcels.readArgument(data));
      pattern(items);
      return true;
    }

    boolean answerPattern(Parcel reply) {
      reply.writeNoException();
      reply.writeInt(pattern == null ? -1 : pattern.size());
      if (pattern == null) return true;
      for (Pattern p : pattern) {
        reply.writeInt(1);
        int at = SafeParcels.beginSafeParcel(reply);
        SafeParcels.writeIntField(reply, 2, p.type);
        if (p.type != 1) {
          int field = SafeParcels.beginField(reply, 3);
          reply.writeFloat(p.length);
          SafeParcels.finishField(reply, field);
        }
        SafeParcels.finishSafeParcel(reply, at);
      }
      return true;
    }

    Paint paint() {
      Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(width);
      p.setColor(color);
      p.setStrokeJoin(joint == 2 ? Paint.Join.ROUND : joint == 1 ? Paint.Join.BEVEL : Paint.Join.MITER);
      if (pattern == null) return p;
      List<Float> steps = new ArrayList<>();  // on, off, on, off
      for (Pattern item : pattern) {
        boolean on = item.type != 2;
        float length = item.type == 1 ? 0.1f : item.length;
        if (item.type == 1) p.setStrokeCap(Paint.Cap.ROUND);
        if (steps.isEmpty() && !on) steps.add(0f);
        boolean last = !steps.isEmpty() && steps.size() % 2 == 1;  // the one on
        if (!steps.isEmpty() && last == on) steps.set(steps.size() - 1, steps.get(steps.size() - 1) + length);
        else steps.add(length);
      }
      if (steps.size() % 2 == 1) steps.add(0f);
      float[] all = new float[steps.size()];
      float sum = 0;
      for (int i = 0; i < all.length; i++) sum += all[i] = steps.get(i);
      if (sum > 0.5f) p.setPathEffect(new DashPathEffect(all, 0));
      return p;
    }
  }

  static Path path(float[] points, boolean closed) {
    Path path = new Path();
    for (int i = 0; i < points.length; i += 2) {
      if (i == 0) path.moveTo(points[0], points[1]);
      else path.lineTo(points[i], points[i + 1]);
    }
    if (closed && points.length > 0) path.close();
    return path;
  }

  private static double distance(float x, float y, float ax, float ay, float bx, float by) {
    double dx = bx - ax;
    double dy = by - ay;
    double length = dx * dx + dy * dy;
    double part = length == 0 ? 0 : Math.max(0, Math.min(1, ((x - ax) * dx + (y - ay) * dy) / length));
    return Math.hypot(x - ax - part * dx, y - ay - part * dy);
  }

  private static boolean inside(float x, float y, float[] ring) {
    boolean in = false;
    for (int i = 0, j = ring.length - 2; i < ring.length; j = i, i += 2) {
      if (ring[i + 1] > y != ring[j + 1] > y && x < (ring[j] - ring[i]) * (y - ring[i + 1]) / (ring[j + 1] - ring[i + 1]) + ring[i]) in = !in;
    }
    return in;
  }

  static final class Polyline extends MapOverlay {
    private record Span(int color, double segments) {}

    private List<LatLng> points;
    private final Line line = new Line();
    private boolean geodesic;
    private int startCap;
    private int endCap;
    private List<Span> spans = List.of();

    Polyline(MapSurface map, SafeParcels.Fields f) {
      super(map, "IPolylineDelegate", new Calls(2, 9, 10, 11, 12, 17, 18, 27, 28, 15, 16), "pl");
      points = LatLng.of(f.objects(2));
      line.width = f.floating(3, 10);
      line.color = f.integer(4, Color.BLACK);
      z = f.floating(5, 0);
      visible = f.integer(6, 1) != 0;
      geodesic = f.integer(7, 0) != 0;
      clickable = f.integer(8, 0) != 0;
      startCap = cap(f.object(9));
      endCap = cap(f.object(10));
      line.joint = f.integer(11, 0);
      line.pattern(f.objects(12));
      spans(f.objects(13));
    }

    private static int cap(SafeParcels.Fields f) {
      return f == null ? 0 : f.integer(2, 0);
    }

    private void spans(List<SafeParcels.Fields> all) {
      spans = new ArrayList<>();
      for (SafeParcels.Fields f : all) {
        SafeParcels.Fields style = f.object(2);
        spans.add(new Span(style == null ? line.color : style.integer(3, line.color), f.doubled(3, 1)));
      }
    }

    @Override
    boolean own(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 3 -> points = LatLng.readList(data);
        case 4 -> {
          reply.writeNoException();
          LatLng.writeList(reply, points);
        }
        case 5 -> line.width = data.readFloat();
        case 6 -> answer(reply, line.width);
        case 7 -> {
          line.color = data.readInt();
          spans = List.of();
        }
        case 8 -> answer(reply, line.color);
        case 13 -> geodesic = data.readInt() != 0;
        case 14 -> answer(reply, geodesic);
        case 19 -> startCap = cap(SafeParcels.readArgument(data));
        case 20 -> answerCap(reply, startCap);
        case 21 -> endCap = cap(SafeParcels.readArgument(data));
        case 22 -> answerCap(reply, endCap);
        case 23 -> line.joint = data.readInt();
        case 24 -> answer(reply, line.joint);
        case 25 -> line.readPattern(data);
        case 26 -> line.answerPattern(reply);
        case 29 -> {
          List<SafeParcels.Fields> all = new ArrayList<>();
          int n = data.readInt();
          for (int i = 0; i < n; i++) all.add(SafeParcels.readArgument(data));
          spans(all);
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private static void answerCap(Parcel reply, int cap) {
      reply.writeNoException();
      reply.writeInt(1);
      int at = SafeParcels.beginSafeParcel(reply);
      SafeParcels.writeIntField(reply, 2, cap == 3 ? 0 : cap);  // a picture's cap is drawn and told as a plain end
      SafeParcels.finishSafeParcel(reply, at);
    }

    @Override
    void draw(Canvas canvas) {
      if (points.size() < 2) return;
      Paint paint = line.paint();
      if (paint.getPathEffect() == null) paint.setStrokeCap(startCap == 2 || endCap == 2 ? Paint.Cap.ROUND : startCap == 1 || endCap == 1 ? Paint.Cap.SQUARE : Paint.Cap.BUTT);
      if (spans.isEmpty()) {
        canvas.drawPath(path(map.project(points, geodesic), false), paint);
        return;
      }
      double left = spans.get(0).segments;
      for (int i = 1, s = 0; i < points.size(); i++, left--) {  // whole segments: one shared by two spans has the first's color
        while (left <= 0 && s < spans.size() - 1) left += spans.get(++s).segments;
        paint.setColor(spans.get(s).color);
        canvas.drawPath(path(map.project(points.subList(i - 1, i + 1), geodesic), false), paint);
      }
    }

    @Override
    boolean at(float x, float y) {
      float[] p = map.project(points, geodesic);
      for (int i = 2; i < p.length; i += 2) {
        if (distance(x, y, p[i - 2], p[i - 1], p[i], p[i + 1]) <= line.width / 2 + map.dp(8)) return true;
      }
      return false;
    }
  }

  static final class Polygon extends MapOverlay {
    private List<LatLng> points;
    private List<List<LatLng>> holes = new ArrayList<>();
    private List<?> givenHoles = new ArrayList<>();  // the client's own objects, which it wants back
    private final Line line = new Line();
    private int fill;
    private boolean geodesic;

    Polygon(MapSurface map, SafeParcels.Fields f, List<?> holes) {
      super(map, "IPolygonDelegate", new Calls(2, 13, 14, 15, 16, 21, 22, 27, 28, 19, 20), "pg");
      points = LatLng.of(f.objects(2));
      holes(holes);
      line.width = f.floating(4, 10);
      line.color = f.integer(5, Color.BLACK);
      fill = f.integer(6, 0);
      z = f.floating(7, 0);
      visible = f.integer(8, 1) != 0;
      geodesic = f.integer(9, 0) != 0;
      clickable = f.integer(10, 0) != 0;
      line.joint = f.integer(11, 0);
      line.pattern(f.objects(12));
    }

    private void holes(List<?> all) {
      holes = new ArrayList<>();
      givenHoles = all == null ? List.of() : all;
      for (Object hole : givenHoles) holes.add(LatLng.ofObjects((List<?>) hole));
    }

    @Override
    boolean own(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 3 -> points = LatLng.readList(data);
        case 4 -> {
          reply.writeNoException();
          LatLng.writeList(reply, points);
        }
        case 5 -> holes(data.readArrayList(map.appLoader()));
        case 6 -> {
          reply.writeNoException();
          reply.writeList(givenHoles);
        }
        case 7 -> line.width = data.readFloat();
        case 8 -> answer(reply, line.width);
        case 9 -> line.color = data.readInt();
        case 10 -> answer(reply, line.color);
        case 11 -> fill = data.readInt();
        case 12 -> answer(reply, fill);
        case 17 -> geodesic = data.readInt() != 0;
        case 18 -> answer(reply, geodesic);
        case 23 -> line.joint = data.readInt();
        case 24 -> answer(reply, line.joint);
        case 25 -> line.readPattern(data);
        case 26 -> line.answerPattern(reply);
        default -> {
          return false;
        }
      }
      return true;
    }

    @Override
    void draw(Canvas canvas) {
      if (points.size() < 3) return;
      Path all = path(ring(points), true);
      for (List<LatLng> hole : holes) all.addPath(path(ring(hole), true));
      all.setFillType(Path.FillType.EVEN_ODD);
      Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
      paint.setColor(fill);
      canvas.drawPath(all, paint);
      if (line.width > 0) canvas.drawPath(all, line.paint());
    }

    @Override
    boolean at(float x, float y) {
      if (!inside(x, y, ring(points))) return false;
      for (List<LatLng> hole : holes) if (inside(x, y, ring(hole))) return false;
      return true;
    }

    /** Its last side too follows the great circle. */
    private float[] ring(List<LatLng> corners) {
      if (corners.isEmpty() || corners.get(0).equals(corners.get(corners.size() - 1))) return map.project(corners, geodesic);
      List<LatLng> all = new ArrayList<>(corners);
      all.add(corners.get(0));
      return map.project(all, geodesic);
    }
  }

  static final class Circle extends MapOverlay {
    private LatLng center;
    private double radius;
    private final Line line = new Line();
    private int fill;

    Circle(MapSurface map, SafeParcels.Fields f) {
      super(map, "ICircleDelegate", new Calls(2, 13, 14, 15, 16, 19, 20, 23, 24, 17, 18), "ci");
      center = LatLng.of(f.object(2));
      radius = f.doubled(3, 0);
      line.width = f.floating(4, 10);
      line.color = f.integer(5, Color.BLACK);
      fill = f.integer(6, 0);
      z = f.floating(7, 0);
      visible = f.integer(8, 1) != 0;
      clickable = f.integer(9, 0) != 0;
      line.pattern(f.objects(10));
    }

    @Override
    boolean own(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 3 -> center = LatLng.read(data);
        case 4 -> answer(reply, center);
        case 5 -> radius = data.readDouble();
        case 6 -> {
          reply.writeNoException();
          reply.writeDouble(radius);
        }
        case 7 -> line.width = data.readFloat();
        case 8 -> answer(reply, line.width);
        case 9 -> line.color = data.readInt();
        case 10 -> answer(reply, line.color);
        case 11 -> fill = data.readInt();
        case 12 -> answer(reply, fill);
        case 21 -> line.readPattern(data);
        case 22 -> line.answerPattern(reply);
        default -> {
          return false;
        }
      }
      return true;
    }

    @Override
    void draw(Canvas canvas) {
      if (center == null) return;
      float[] p = map.toScreen(center);
      float r = map.pixels(radius, center.lat());
      Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
      paint.setColor(fill);
      canvas.drawCircle(p[0], p[1], r, paint);
      if (line.width > 0) canvas.drawCircle(p[0], p[1], r, line.paint());
    }

    @Override
    boolean at(float x, float y) {
      float[] p = map.toScreen(center);
      return Math.hypot(x - p[0], y - p[1]) <= map.pixels(radius, center.lat()) + line.width / 2;
    }
  }

  static final class Ground extends MapOverlay {
    private Bitmap image;
    private LatLng place;
    private float width;
    private float height;
    private float bearing;
    private float transparency;
    private final float anchorU;
    private final float anchorV;

    Ground(MapSurface map, SafeParcels.Fields f) {
      super(map, "IGroundOverlayDelegate", new Calls(2, 13, 14, 15, 16, 22, 23, 24, 25, 19, 20), "go");
      image = MapIcon.of(f.binder(2)).bitmap(map.getContext());
      place = LatLng.of(f.object(3));
      width = f.floating(4, 0);
      height = f.floating(5, 0);
      LatLng.Bounds bounds = LatLng.Bounds.of(f.object(6));
      bearing = f.floating(7, 0);
      z = f.floating(8, 0);
      visible = f.integer(9, 1) != 0;
      transparency = f.floating(10, 0);
      anchorU = bounds != null ? 0.5f : f.floating(11, 0.5f);
      anchorV = bounds != null ? 0.5f : f.floating(12, 0.5f);
      clickable = f.integer(13, 0) != 0;
      if (bounds != null) bounds(bounds);
      size(width, height);
    }

    /** In meters; a height below 0 keeps the picture's shape. */
    private void size(float w, float h) {
      width = w;
      height = h >= 0 ? h : w * image.getHeight() / image.getWidth();
    }

    private static final double METERS = 40_075_016.686;  // around the equator

    private void bounds(LatLng.Bounds b) {
      place = b.center();
      double scale = METERS * Math.cos(Math.toRadians(place.lat()));
      width = (float) (b.width() / 360 * scale);
      height = (float) ((MapCamera.y(b.southwest().lat()) - MapCamera.y(b.northeast().lat())) * scale);
    }

    private LatLng.Bounds bounds() {
      double scale = METERS * Math.cos(Math.toRadians(place.lat()));
      double x = MapCamera.x(place.lng()) - width * anchorU / scale;
      double y = MapCamera.y(place.lat()) - height * anchorV / scale;
      return new LatLng.Bounds(new LatLng(MapCamera.lat(y + height / scale), MapCamera.lng(x)),
          new LatLng(MapCamera.lat(y), MapCamera.lng(x + width / scale)));
    }

    @Override
    boolean own(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 3 -> place = LatLng.read(data);
        case 4 -> answer(reply, place);
        case 5 -> size(data.readFloat(), -1);
        case 6 -> size(data.readFloat(), data.readFloat());
        case 7 -> answer(reply, width);
        case 8 -> answer(reply, height);
        case 9 -> bounds(LatLng.Bounds.read(data));
        case 10 -> {
          reply.writeNoException();
          reply.writeInt(1);
          bounds().writeObject(reply);
        }
        case 11 -> bearing = data.readFloat();
        case 12 -> answer(reply, bearing);
        case 17 -> transparency = data.readFloat();
        case 18 -> answer(reply, transparency);
        case 21 -> image = MapIcon.of(data.readStrongBinder()).bitmap(map.getContext());
        default -> {
          return false;
        }
      }
      return true;
    }

    /** From the picture's pixels to the screen's. */
    private Matrix matrix() {
      float[] p = map.toScreen(place);
      float w = map.pixels(width, place.lat());
      float h = map.pixels(height, place.lat());
      Matrix m = new Matrix();
      m.setScale(w / image.getWidth(), h / image.getHeight());
      m.postTranslate(-w * anchorU, -h * anchorV);
      m.postRotate(bearing - map.camera().bearing());
      m.postTranslate(p[0], p[1]);
      return m;
    }

    @Override
    void draw(Canvas canvas) {
      Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
      paint.setAlpha(Math.round(255 * (1 - transparency)));
      canvas.drawBitmap(image, matrix(), paint);
    }

    @Override
    boolean at(float x, float y) {
      Matrix back = new Matrix();
      if (!matrix().invert(back)) return false;
      float[] p = {x, y};
      back.mapPoints(p);
      return p[0] >= 0 && p[1] >= 0 && p[0] <= image.getWidth() && p[1] <= image.getHeight();
    }
  }

  static final class Tiles extends MapOverlay {
    private final MapTiles tiles;
    private float transparency;
    private boolean fade;

    Tiles(MapSurface map, SafeParcels.Fields f) {
      super(map, "ITileOverlayDelegate", new Calls(3, 4, 5, 6, 7, 0, 0, 0, 0, 8, 9), "to");
      tiles = MapTiles.of(f.binder(2), map::changed);
      visible = f.integer(3, 1) != 0;
      z = f.floating(4, 0);
      fade = f.integer(5, 1) != 0;
      transparency = f.floating(6, 0);
    }

    @Override
    boolean own(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 2 -> tiles.clear();
        case 10 -> fade = data.readInt() != 0;
        case 11 -> answer(reply, fade);
        case 12 -> transparency = data.readFloat();
        case 13 -> answer(reply, transparency);
        default -> {
          return false;
        }
      }
      return true;
    }

    @Override
    void remove() {
      super.remove();
      close();
    }

    void close() {
      tiles.close();
    }

    @Override
    void draw(Canvas canvas) {
      map.drawTiles(canvas, tiles, Math.round(255 * (1 - transparency)));
    }
  }

  static final class Marker extends MapOverlay {
    private LatLng place;
    private String title;
    private String snippet;
    private MapIcon icon;
    private View iconView;
    private float anchorU;
    private float anchorV;
    boolean draggable;
    private boolean flat;
    private float rotation;
    private float windowU;
    private float windowV;
    private float alpha;
    private final String contentDescription;
    private final RectF bounds = new RectF();

    Marker(MapSurface map, SafeParcels.Fields f) {
      super(map, "IMarkerDelegate", new Calls(2, 27, 28, 14, 15, 0, 0, 29, 30, 16, 17), "m");
      place = LatLng.of(f.object(2));
      title = f.string(3);
      snippet = f.string(4);
      icon = MapIcon.of(f.binder(5));
      anchorU = f.floating(6, 0.5f);
      anchorV = f.floating(7, 1);
      draggable = f.integer(8, 0) != 0;
      visible = f.integer(9, 1) != 0;
      flat = f.integer(10, 0) != 0;
      rotation = f.floating(11, 0);
      windowU = f.floating(12, 0.5f);
      windowV = f.floating(13, 0);
      alpha = f.floating(14, 1);
      z = f.floating(15, 0);
      iconView = (View) unwrap(f.binder(18));
      contentDescription = f.string(20);
      icon.bitmap(map.getContext());  // a picture that is not one is refused here
      clickable = true;
    }

    String title() {
      return title;
    }

    String snippet() {
      return snippet;
    }

    LatLng place() {
      return place;
    }

    void place(LatLng to) {
      place = to;
    }

    /** What a screen reader says of it. */
    String description() {
      if (contentDescription != null) return contentDescription;
      return title == null && snippet == null ? "Map Marker" : ((title == null ? "" : title + ". ") + (snippet == null ? "" : snippet + ".")).trim();
    }

    boolean windowShown() {
      return map.window() == this;
    }

    @Override
    boolean own(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 3 -> place = LatLng.read(data);
        case 4 -> answer(reply, place);
        case 5 -> title = data.readString();
        case 6 -> answer(reply, title);
        case 7 -> snippet = data.readString();
        case 8 -> answer(reply, snippet);
        case 9 -> draggable = data.readInt() != 0;
        case 10 -> answer(reply, draggable);
        case 11 -> map.showWindow(this);
        case 12 -> {
          if (windowShown()) map.showWindow(null);
        }
        case 13 -> answer(reply, windowShown());
        case 18 -> {
          MapIcon to = MapIcon.of(data.readStrongBinder());
          to.bitmap(map.getContext());
          icon = to;
        }
        case 19 -> {
          anchorU = data.readFloat();
          anchorV = data.readFloat();
        }
        case 20 -> flat = data.readInt() != 0;
        case 21 -> answer(reply, flat);
        case 22 -> rotation = data.readFloat();
        case 23 -> answer(reply, rotation);
        case 24 -> {
          windowU = data.readFloat();
          windowV = data.readFloat();
        }
        case 25 -> alpha = data.readFloat();
        case 26 -> answer(reply, alpha);
        case 33 -> iconView = (View) unwrap(data.readStrongBinder());
        case 34 -> answer(reply, wrap(iconView));
        default -> {
          return false;
        }
      }
      return true;
    }

    /** Where it is drawn, before it is turned. */
    RectF bounds() {
      float w;
      float h;
      if (iconView != null) {
        MapSurface.layOut(iconView, map.getWidth(), map.getHeight());
        w = iconView.getWidth();
        h = iconView.getHeight();
      } else {
        w = icon.width(map.getContext());
        h = icon.height(map.getContext());
      }
      float[] p = map.toScreen(place);
      bounds.set(p[0] - w * anchorU, p[1] - h * anchorV, p[0] + w * (1 - anchorU), p[1] + h * (1 - anchorV));
      return bounds;
    }

    /** The middle of the bottom edge of its info window. */
    float[] windowAt() {
      RectF b = bounds();
      return new float[] {b.left + b.width() * windowU, b.top + b.height() * windowV};
    }

    @Override
    void draw(Canvas canvas) {
      RectF b = bounds();
      if (!RectF.intersects(drawn(), new RectF(0, 0, map.getWidth(), map.getHeight()))) return;
      float[] p = map.toScreen(place);
      canvas.save();
      canvas.rotate(turned(), p[0], p[1]);
      canvas.translate(b.left, b.top);
      if (iconView != null) {
        iconView.draw(canvas);
      } else {
        icon.draw(canvas, map.getContext(), alpha);
      }
      canvas.restore();
    }

    /** The upright box around it as it is drawn. */
    RectF drawn() {
      float[] p = map.toScreen(place);
      Matrix turn = new Matrix();
      turn.setRotate(turned(), p[0], p[1]);
      RectF box = new RectF(bounds());
      turn.mapRect(box);
      return box;
    }

    /** How far it is turned on the screen around its place, clockwise. */
    private float turned() {
      return rotation - (flat ? map.camera().bearing() : 0);
    }

    @Override
    boolean at(float x, float y) {
      RectF b = new RectF(bounds());
      float more = map.dp(6);
      b.inset(-more, -more);
      float[] p = map.toScreen(place);
      double back = Math.toRadians(-turned());
      float dx = x - p[0];
      float dy = y - p[1];
      return b.contains(p[0] + (float) (dx * Math.cos(back) - dy * Math.sin(back)), p[1] + (float) (dx * Math.sin(back) + dy * Math.cos(back)));
    }
  }

  /** What a BitmapDescriptor stands for: a picture, or the pin in a color. */
  static final class MapIcon {
    private static final MapIcon RED = new MapIcon(0, null);

    interface Source {
      Bitmap load(Context context);
    }

    private final float hue;
    private final Source source;
    private Bitmap bitmap;

    MapIcon(float hue, Source source) {
      this.hue = hue;
      this.source = source;
    }

    static MapIcon of(IBinder descriptor) {
      return unwrap(descriptor) instanceof MapIcon i ? i : RED;
    }

    /** Null for the pin. Throws for what is not a picture, a vector drawable included, as Google's does. */
    Bitmap bitmap(Context context) {
      if (source == null || bitmap != null) return bitmap;
      bitmap = source.load(context);
      if (bitmap == null) throw new IllegalArgumentException("Failed to decode image. The provided image must be a Bitmap.");
      return bitmap;
    }

    float width(Context context) {
      Bitmap b = bitmap(context);
      return b != null ? b.getWidth() : 27 * context.getResources().getDisplayMetrics().density;
    }

    float height(Context context) {
      Bitmap b = bitmap(context);
      return b != null ? b.getHeight() : 43 * context.getResources().getDisplayMetrics().density;
    }

    void draw(Canvas canvas, Context context, float alpha) {
      Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
      Bitmap b = bitmap(context);
      if (b != null) {
        paint.setAlpha(Math.round(255 * alpha));
        canvas.drawBitmap(b, 0, 0, paint);
        return;
      }
      float dp = context.getResources().getDisplayMetrics().density;
      Path pin = new Path();  // 27 x 43 dp, its tip at the middle of the bottom
      pin.moveTo(13.5f * dp, 43 * dp);
      pin.cubicTo(12 * dp, 30 * dp, dp, 25 * dp, dp, 13.5f * dp);
      pin.arcTo(new RectF(dp, dp, 26 * dp, 26 * dp), 180, 180);
      pin.cubicTo(26 * dp, 25 * dp, 15 * dp, 30 * dp, 13.5f * dp, 43 * dp);
      pin.close();
      paint.setColor(Color.HSVToColor(Math.round(255 * alpha), new float[] {hue, 0.77f, 0.92f}));
      canvas.drawPath(pin, paint);
      paint.setStyle(Paint.Style.STROKE);
      paint.setStrokeWidth(dp);
      paint.setColor(Color.HSVToColor(Math.round(255 * alpha), new float[] {hue, 0.85f, 0.7f}));
      canvas.drawPath(pin, paint);
      paint.setStyle(Paint.Style.FILL);
      canvas.drawCircle(13.5f * dp, 13.5f * dp, 4.5f * dp, paint);
    }
  }
}
