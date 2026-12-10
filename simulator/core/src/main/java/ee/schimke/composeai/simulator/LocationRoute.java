package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A route the {@code location} command plays back: the points of a GPX, KML or GeoJSON file, or a
 * built-in preset ({@code run}, {@code cycle}, {@code drive}, after Xcode's City Run, City Bicycle
 * Ride and Freeway Drive) laid out around a starting fix. {@link #sample} interpolates a fix at
 * any time along it, with its bearing, ground speed and altitude.
 *
 * <p>Plain Java (no Android types), so it is tested on the JVM; {@link LocationPlayback} delivers
 * its fixes.
 */
final class LocationRoute {

  static final double EARTH_RADIUS_M = 6_371_000.0;

  /** Speed for a file whose points carry no times, in metres a second (a brisk cycle). */
  static final double DEFAULT_SPEED_MPS = 5.0;

  /** One point of a route, as its file gave it. {@code timeMs} is -1 without a time. */
  static final class Point {
    final double lat;
    final double lng;
    final double altitude;
    final long timeMs;

    Point(double lat, double lng, double altitude, long timeMs) {
      this.lat = lat;
      this.lng = lng;
      this.altitude = altitude;
      this.timeMs = timeMs;
    }
  }

  /** A fix along the route: where, which way, how fast and how high. */
  static final class Fix {
    final double lat;
    final double lng;
    final double altitude;
    final double bearing;
    final double speed;
    final double accuracy;

    Fix(double lat, double lng, double altitude, double bearing, double speed, double accuracy) {
      this.lat = lat;
      this.lng = lng;
      this.altitude = altitude;
      this.bearing = bearing;
      this.speed = speed;
      this.accuracy = accuracy;
    }
  }

  final String name;
  final List<Point> points;
  final double accuracy;

  /** Route time (ms from its start) at each point, and the distance (m) to it. */
  private final long[] times;

  private final double[] distances;

  private LocationRoute(String name, List<Point> points, double speedMps, double accuracy) {
    if (points.size() < 2) {
      throw new IllegalArgumentException("location route '" + name + "' needs at least two points");
    }
    this.name = name;
    this.points = Collections.unmodifiableList(points);
    this.accuracy = accuracy;
    int n = points.size();
    times = new long[n];
    distances = new double[n];
    boolean timed = true;
    for (Point p : points) {
      if (p.timeMs < 0) timed = false;
    }
    for (int i = 1; i < n; i++) {
      distances[i] = distances[i - 1] + distanceM(points.get(i - 1), points.get(i));
    }
    if (timed && points.get(n - 1).timeMs > points.get(0).timeMs) {
      long start = points.get(0).timeMs;
      for (int i = 0; i < n; i++) {
        // A file's times must not go backwards; hold a point that does at its predecessor's.
        times[i] = Math.max(i == 0 ? 0 : times[i - 1], points.get(i).timeMs - start);
      }
    } else {
      double speed = speedMps > 0 ? speedMps : DEFAULT_SPEED_MPS;
      for (int i = 0; i < n; i++) times[i] = Math.round(distances[i] / speed * 1000.0);
    }
    if (times[n - 1] <= 0) {
      throw new IllegalArgumentException("location route '" + name + "' does not move");
    }
  }

  static LocationRoute of(String name, List<Point> points, double speedMps, double accuracy) {
    return new LocationRoute(name, new ArrayList<>(points), speedMps, accuracy);
  }

  /** How long the route takes at 1×, in milliseconds. */
  long durationMs() {
    return times[times.length - 1];
  }

  /** Its length, in metres. */
  double lengthM() {
    return distances[distances.length - 1];
  }

  /**
   * The fix {@code routeMs} into the route (clamped to its ends). {@code speedMultiplier} scales
   * the ground speed reported, as the route is played faster or slower.
   */
  Fix sample(long routeMs, double speedMultiplier) {
    long t = Math.max(0, Math.min(routeMs, durationMs()));
    int i = 0;
    // The segment [i, i + 1] holding t; a segment of zero time is skipped.
    while (i < times.length - 2 && times[i + 1] <= t) i++;
    Point a = points.get(i);
    Point b = points.get(i + 1);
    long span = times[i + 1] - times[i];
    double f = span <= 0 ? 1.0 : (double) (t - times[i]) / span;
    double lat = a.lat + (b.lat - a.lat) * f;
    double lng = wrapLongitude(a.lng + shortestDelta(a.lng, b.lng) * f);
    double altitude =
        Double.isNaN(a.altitude) || Double.isNaN(b.altitude)
            ? (Double.isNaN(a.altitude) ? b.altitude : a.altitude)
            : a.altitude + (b.altitude - a.altitude) * f;
    double segment = distances[i + 1] - distances[i];
    double speed = span <= 0 ? 0 : segment / (span / 1000.0) * speedMultiplier;
    double bearing = segment > 0 ? bearingDeg(a, b) : 0;
    return new Fix(lat, lng, altitude, bearing, speed, accuracy);
  }

  /**
   * The signed degrees from {@code from} to {@code to} the short way round: across the
   * antimeridian (179.999° to -179.999°) it is 0.002°, not -359.998°.
   */
  static double shortestDelta(double from, double to) {
    double d = (to - from) % 360.0;
    if (d > 180.0) d -= 360.0;
    if (d < -180.0) d += 360.0;
    return d;
  }

  /** {@code lng} in [-180, 180). */
  static double wrapLongitude(double lng) {
    double w = ((lng + 180.0) % 360.0 + 360.0) % 360.0 - 180.0;
    return w;
  }

  JSONObject describe() throws JSONException {
    return new JSONObject()
        .put("name", name)
        .put("points", points.size())
        .put("lengthM", Math.round(lengthM() * 10) / 10.0)
        .put("durationMs", durationMs());
  }

  // ---------------------------------------------------------------------------------------------
  // Presets

  static final List<String> PRESETS = List.of("run", "cycle", "drive");

  static boolean isPreset(String name) {
    return name != null && PRESETS.contains(name.toLowerCase(Locale.ROOT));
  }

  /**
   * A preset route starting at {@code lat}/{@code lng}: {@code run} a 2 km loop at 3 m/s (about a
   * 5:30 km), {@code cycle} a 6 km loop at 6 m/s, {@code drive} 20 km out along a gently curving
   * road at 30 m/s (108 km/h) and back. Loops climb and fall a few metres, as streets do.
   */
  static LocationRoute preset(String name, double lat, double lng) {
    switch (name.toLowerCase(Locale.ROOT)) {
      case "run":
        return loop("run", lat, lng, 2_000, 3.0, 8, 5);
      case "cycle":
        return loop("cycle", lat, lng, 6_000, 6.0, 15, 8);
      case "drive":
        return drive(lat, lng);
      default:
        throw new IllegalArgumentException(
            "unknown location route preset '" + name + "' (one of " + PRESETS + ")");
    }
  }

  private static LocationRoute loop(
      String name,
      double lat,
      double lng,
      double circumferenceM,
      double speedMps,
      double climbM,
      double accuracy) {
    double radius = circumferenceM / (2 * Math.PI);
    // The loop's centre is due north of the start, so the run sets off heading west.
    double[] centre = offset(lat, lng, radius, 0);
    int steps = 48;
    List<Point> points = new ArrayList<>();
    for (int i = 0; i <= steps; i++) {
      double angle = 2 * Math.PI * i / steps;
      // From the centre, the start is due south (bearing 180°); each step turns clockwise.
      double bearing = Math.toDegrees(Math.PI + angle);
      double[] p = i == steps ? new double[] {lat, lng} : offset(centre[0], centre[1], radius, bearing);
      points.add(new Point(p[0], p[1], 20 + climbM * Math.sin(angle), -1));
    }
    return new LocationRoute(name, points, speedMps, accuracy);
  }

  private static LocationRoute drive(double lat, double lng) {
    List<Point> out = new ArrayList<>();
    double[] here = {lat, lng};
    out.add(new Point(lat, lng, 30, -1));
    // 20 one-kilometre legs, the heading swinging between 30° and 60° as a freeway's does.
    for (int i = 1; i <= 20; i++) {
      double heading = 45 + 15 * Math.sin(i / 3.0);
      here = offset(here[0], here[1], 1_000, heading);
      out.add(new Point(here[0], here[1], 30 + 10 * Math.sin(i / 5.0), -1));
    }
    List<Point> back = new ArrayList<>(out);
    Collections.reverse(back);
    // The way back, a lane over: offset a few metres so the two directions do not coincide.
    for (int i = 1; i < back.size(); i++) {
      Point p = back.get(i);
      double[] lane = offset(p.lat, p.lng, 8, 135);
      out.add(new Point(lane[0], lane[1], p.altitude, -1));
    }
    out.add(new Point(lat, lng, 30, -1));
    return new LocationRoute("drive", out, 30.0, 10);
  }

  // ---------------------------------------------------------------------------------------------
  // Files

  /** A route from a {@code .gpx}, {@code .kml} or {@code .geojson} / {@code .json} file. */
  static LocationRoute load(File file, double speedMps) throws IOException {
    String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    return parse(file.getName(), text, speedMps);
  }

  /** A route from a file's text; its kind is told by {@code name}'s extension, else its content. */
  static LocationRoute parse(String name, String text, double speedMps) {
    String lower = name.toLowerCase(Locale.ROOT);
    String trimmed = text.trim();
    List<Point> points;
    if (lower.endsWith(".gpx") || (!lower.endsWith(".kml") && trimmed.contains("<gpx"))) {
      points = parseGpx(text);
    } else if (lower.endsWith(".kml") || trimmed.startsWith("<")) {
      points = parseKml(text);
    } else {
      points = parseGeoJson(text);
    }
    if (points.size() < 2) {
      throw new IllegalArgumentException(
          "location route '" + name + "' has " + points.size() + " point(s); it needs two or more");
    }
    return new LocationRoute(name, points, speedMps, 5);
  }

  private static final Pattern GPX_POINT =
      Pattern.compile(
          "<(trkpt|rtept|wpt)\\b([^>]*?)(?:/>|>(.*?)</\\1\\s*>)", Pattern.DOTALL);
  private static final Pattern ATTR =
      Pattern.compile("\\b(lat|lon)\\s*=\\s*[\"']([^\"']+)[\"']");
  private static final Pattern ELE = Pattern.compile("<ele>\\s*([^<]+?)\\s*</ele>");
  private static final Pattern TIME = Pattern.compile("<time>\\s*([^<]+?)\\s*</time>");

  /** A GPX file's track points, else its route points, else its waypoints. */
  static List<Point> parseGpx(String text) {
    List<Point> trk = new ArrayList<>();
    List<Point> rte = new ArrayList<>();
    List<Point> wpt = new ArrayList<>();
    Matcher m = GPX_POINT.matcher(text);
    while (m.find()) {
      Double lat = null;
      Double lon = null;
      Matcher a = ATTR.matcher(m.group(2));
      while (a.find()) {
        double v = Double.parseDouble(a.group(2).trim());
        if (a.group(1).equals("lat")) lat = v;
        else lon = v;
      }
      if (lat == null || lon == null) continue;
      String body = m.group(3) == null ? "" : m.group(3);
      Matcher e = ELE.matcher(body);
      double ele = e.find() ? Double.parseDouble(e.group(1)) : Double.NaN;
      Matcher t = TIME.matcher(body);
      long time = t.find() ? parseTime(t.group(1)) : -1;
      Point p = new Point(lat, lon, ele, time);
      switch (m.group(1)) {
        case "trkpt":
          trk.add(p);
          break;
        case "rtept":
          rte.add(p);
          break;
        default:
          wpt.add(p);
      }
    }
    return !trk.isEmpty() ? trk : !rte.isEmpty() ? rte : wpt;
  }

  private static final Pattern KML_COORDS =
      Pattern.compile("<coordinates>(.*?)</coordinates>", Pattern.DOTALL);
  private static final Pattern GX_COORD = Pattern.compile("<gx:coord>(.*?)</gx:coord>");
  private static final Pattern KML_WHEN = Pattern.compile("<when>\\s*([^<]+?)\\s*</when>");

  /**
   * A KML file's {@code gx:Track} (with its {@code when}s), else the coordinates of its {@code
   * LineString}s and {@code Point}s in order.
   */
  static List<Point> parseKml(String text) {
    List<Point> out = new ArrayList<>();
    Matcher gx = GX_COORD.matcher(text);
    List<Long> whens = new ArrayList<>();
    Matcher w = KML_WHEN.matcher(text);
    while (w.find()) whens.add(parseTime(w.group(1)));
    int i = 0;
    while (gx.find()) {
      String[] parts = gx.group(1).trim().split("\\s+");
      if (parts.length < 2) continue;
      double lng = Double.parseDouble(parts[0]);
      double lat = Double.parseDouble(parts[1]);
      double alt = parts.length > 2 ? Double.parseDouble(parts[2]) : Double.NaN;
      long time = i < whens.size() ? whens.get(i) : -1;
      out.add(new Point(lat, lng, alt, time));
      i++;
    }
    if (!out.isEmpty()) return out;
    Matcher m = KML_COORDS.matcher(text);
    while (m.find()) {
      for (String tuple : m.group(1).trim().split("\\s+")) {
        if (tuple.isEmpty()) continue;
        String[] parts = tuple.split(",");
        if (parts.length < 2) continue;
        double lng = Double.parseDouble(parts[0]);
        double lat = Double.parseDouble(parts[1]);
        double alt = parts.length > 2 ? Double.parseDouble(parts[2]) : Double.NaN;
        out.add(new Point(lat, lng, alt, -1));
      }
    }
    return out;
  }

  /**
   * A GeoJSON document's {@code LineString}, {@code MultiLineString} and {@code Point}
   * coordinates in order ({@code [lng, lat, alt?]}), timed by a feature's {@code
   * properties.coordTimes} (as {@code togeojson} writes them) or {@code properties.times}.
   */
  static List<Point> parseGeoJson(String text) {
    List<Point> out = new ArrayList<>();
    try {
      collectGeoJson(new JSONObject(text), null, out);
    } catch (JSONException e) {
      throw new IllegalArgumentException("not a GPX, KML or GeoJSON route: " + e.getMessage(), e);
    }
    return out;
  }

  private static void collectGeoJson(JSONObject node, JSONArray times, List<Point> out)
      throws JSONException {
    String type = node.optString("type", "");
    switch (type) {
      case "FeatureCollection":
        {
          JSONArray features = node.optJSONArray("features");
          for (int i = 0; features != null && i < features.length(); i++) {
            collectGeoJson(features.getJSONObject(i), null, out);
          }
          return;
        }
      case "Feature":
        {
          JSONObject props = node.optJSONObject("properties");
          JSONArray t = null;
          if (props != null) {
            t = props.optJSONArray("coordTimes");
            if (t == null) t = props.optJSONArray("times");
          }
          JSONObject geometry = node.optJSONObject("geometry");
          if (geometry != null) collectGeoJson(geometry, t, out);
          return;
        }
      case "GeometryCollection":
        {
          JSONArray geometries = node.optJSONArray("geometries");
          for (int i = 0; geometries != null && i < geometries.length(); i++) {
            collectGeoJson(geometries.getJSONObject(i), null, out);
          }
          return;
        }
      case "Point":
        out.add(point(node.getJSONArray("coordinates"), times, 0));
        return;
      case "LineString":
      case "MultiPoint":
        {
          JSONArray coords = node.getJSONArray("coordinates");
          for (int i = 0; i < coords.length(); i++) {
            out.add(point(coords.getJSONArray(i), times, i));
          }
          return;
        }
      case "MultiLineString":
        {
          JSONArray lines = node.getJSONArray("coordinates");
          for (int l = 0; l < lines.length(); l++) {
            JSONArray coords = lines.getJSONArray(l);
            JSONArray lineTimes = times != null ? times.optJSONArray(l) : null;
            for (int i = 0; i < coords.length(); i++) {
              out.add(point(coords.getJSONArray(i), lineTimes, i));
            }
          }
          return;
        }
      default:
        // Polygons and the like are not routes.
    }
  }

  private static Point point(JSONArray c, JSONArray times, int i) throws JSONException {
    double alt = c.length() > 2 ? c.getDouble(2) : Double.NaN;
    long time = -1;
    if (times != null && i < times.length()) {
      Object t = times.get(i);
      time = t instanceof Number ? ((Number) t).longValue() : parseTime(String.valueOf(t));
    }
    return new Point(c.getDouble(1), c.getDouble(0), alt, time);
  }

  /** An ISO-8601 time ({@code 2026-06-01T09:30:00Z}, with an offset or fractions), or -1. */
  static long parseTime(String text) {
    String s = text.trim();
    try {
      return Instant.parse(s).toEpochMilli();
    } catch (RuntimeException e) {
      try {
        return OffsetDateTime.parse(s).toInstant().toEpochMilli();
      } catch (RuntimeException e2) {
        return -1;
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Geometry

  static double distanceM(Point a, Point b) {
    return SimulatorLocations.haversineKm(a.lat, a.lng, b.lat, b.lng) * 1000.0;
  }

  /** The initial great-circle bearing from {@code a} to {@code b}, 0–360°. */
  static double bearingDeg(Point a, Point b) {
    double phi1 = Math.toRadians(a.lat);
    double phi2 = Math.toRadians(b.lat);
    double dLambda = Math.toRadians(b.lng - a.lng);
    double y = Math.sin(dLambda) * Math.cos(phi2);
    double x = Math.cos(phi1) * Math.sin(phi2) - Math.sin(phi1) * Math.cos(phi2) * Math.cos(dLambda);
    double deg = Math.toDegrees(Math.atan2(y, x));
    return (deg + 360.0) % 360.0;
  }

  /** The point {@code meters} from {@code lat}/{@code lng} on {@code bearingDeg}. */
  static double[] offset(double lat, double lng, double meters, double bearingDeg) {
    double delta = meters / EARTH_RADIUS_M;
    double theta = Math.toRadians(bearingDeg);
    double phi1 = Math.toRadians(lat);
    double lambda1 = Math.toRadians(lng);
    double phi2 =
        Math.asin(
            Math.sin(phi1) * Math.cos(delta) + Math.cos(phi1) * Math.sin(delta) * Math.cos(theta));
    double lambda2 =
        lambda1
            + Math.atan2(
                Math.sin(theta) * Math.sin(delta) * Math.cos(phi1),
                Math.cos(delta) - Math.sin(phi1) * Math.sin(phi2));
    return new double[] {Math.toDegrees(phi2), ((Math.toDegrees(lambda2) + 540) % 360) - 180};
  }
}
