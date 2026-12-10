package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class LocationRouteTest {

  private static final String GPX =
      "<?xml version=\"1.0\"?><gpx version=\"1.1\"><trk><trkseg>"
          + "<trkpt lat=\"37.0\" lon=\"-122.0\"><ele>10</ele><time>2026-06-01T09:00:00Z</time></trkpt>"
          + "<trkpt lon=\"-122.0\" lat=\"37.001\"><ele>20</ele><time>2026-06-01T09:00:10Z</time></trkpt>"
          + "<trkpt lat='37.002' lon='-122.0'><time>2026-06-01T09:00:30.000+00:00</time></trkpt>"
          + "</trkseg></trk></gpx>";

  @Test
  public void gpxTrackPointsCarryTheirTimesAndElevation() {
    LocationRoute route = LocationRoute.parse("a.gpx", GPX, 0);
    assertEquals(3, route.points.size());
    assertEquals(30_000, route.durationMs());
    // Due north: 0.001° of latitude is about 111 m, covered in 10 s.
    LocationRoute.Fix mid = route.sample(5_000, 1.0);
    assertEquals(37.0005, mid.lat, 1e-9);
    assertEquals(15.0, mid.altitude, 1e-9);
    assertEquals(0.0, mid.bearing, 0.01);
    assertEquals(11.1, mid.speed, 0.1);
    // The second leg takes twice as long: half the speed.
    assertEquals(5.56, route.sample(20_000, 1.0).speed, 0.05);
    // Played at 2×, the ground speed doubles.
    assertEquals(22.2, route.sample(5_000, 2.0).speed, 0.2);
    // Clamped at the ends.
    assertEquals(37.002, route.sample(99_000, 1.0).lat, 1e-9);
    assertEquals(37.0, route.sample(-5, 1.0).lat, 1e-9);
  }

  @Test
  public void untimedPointsMoveAtTheGivenSpeed() {
    String kml =
        "<kml><Document><Placemark><LineString><coordinates>\n"
            + "  -122.0,37.0,5 -122.0,37.001,5\n"
            + "  -121.999,37.001\n"
            + "</coordinates></LineString></Placemark></Document></kml>";
    LocationRoute route = LocationRoute.parse("r.kml", kml, 10.0);
    assertEquals(3, route.points.size());
    assertEquals(Math.round(route.lengthM() / 10.0 * 1000), route.durationMs());
    // The second leg heads east.
    assertEquals(90.0, route.sample(route.durationMs() - 100, 1.0).bearing, 0.1);
    assertEquals(10.0, route.sample(1000, 1.0).speed, 0.01);
  }

  @Test
  public void kmlTrackUsesItsWhens() {
    String kml =
        "<kml xmlns:gx=\"http://www.google.com/kml/ext/2.2\"><gx:Track>"
            + "<when>2026-06-01T09:00:00Z</when><when>2026-06-01T09:01:00Z</when>"
            + "<gx:coord>-122.0 37.0 3</gx:coord><gx:coord>-122.0 37.01 4</gx:coord>"
            + "</gx:Track></kml>";
    LocationRoute route = LocationRoute.parse("t.kml", kml, 0);
    assertEquals(60_000, route.durationMs());
    assertEquals(3.5, route.sample(30_000, 1).altitude, 1e-9);
  }

  @Test
  public void geoJsonLineStringWithCoordTimes() {
    String json =
        "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\","
            + "\"properties\":{\"coordTimes\":[\"2026-06-01T09:00:00Z\",\"2026-06-01T09:00:20Z\"]},"
            + "\"geometry\":{\"type\":\"LineString\",\"coordinates\":[[-122,37],[-122,37.001]]}}]}";
    LocationRoute route = LocationRoute.parse("r.geojson", json, 0);
    assertEquals(20_000, route.durationMs());
    assertEquals(-122.0, route.sample(10_000, 1).lng, 1e-9);
    assertTrue(Double.isNaN(route.sample(10_000, 1).altitude));
  }

  @Test
  public void aRouteNeedsTwoPoints() {
    assertThrows(
        IllegalArgumentException.class,
        () -> LocationRoute.parse("one.gpx", "<gpx><wpt lat=\"1\" lon=\"2\"/></gpx>", 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> LocationRoute.parse("bad.geojson", "not json", 0));
  }

  @Test
  public void presetsStartAndLoopBackAtTheFix() {
    for (String name : LocationRoute.PRESETS) {
      LocationRoute route = LocationRoute.preset(name, 51.5074, -0.1278);
      LocationRoute.Fix start = route.sample(0, 1);
      LocationRoute.Fix end = route.sample(route.durationMs(), 1);
      assertEquals(name, 51.5074, start.lat, 1e-6);
      assertEquals(name, -0.1278, start.lng, 1e-6);
      assertEquals(name, 51.5074, end.lat, 1e-6);
      assertEquals(name, -0.1278, end.lng, 1e-6);
    }
    LocationRoute run = LocationRoute.preset("run", 0, 0);
    assertEquals(2_000, run.lengthM(), 10);
    assertEquals(3.0, run.sample(60_000, 1).speed, 0.05);
    LocationRoute drive = LocationRoute.preset("drive", 0, 0);
    assertEquals(40_000, drive.lengthM(), 200);
    assertEquals(30.0, drive.sample(60_000, 1).speed, 0.05);
    assertFalse(LocationRoute.isPreset("walk"));
    assertThrows(IllegalArgumentException.class, () -> LocationRoute.preset("walk", 0, 0));
  }

  @Test
  public void theSharedFixtureParses() throws Exception {
    File gpx = new File("../../fixtures/routes/city-jog.gpx");
    LocationRoute route = LocationRoute.load(gpx, 0);
    assertEquals(21, route.points.size());
    assertEquals(200_000, route.durationMs());
    assertEquals(3.0, route.sample(15_000, 1).speed, 0.05);
  }

  @Test
  public void playbackDeliversAFixAnIntervalInOrderAndFinishes() {
    LocationRoute route = LocationRoute.parse("a.gpx", GPX, 0);
    long[] clock = {1_000};
    List<Long> routeTimes = new ArrayList<>();
    List<String> states = new ArrayList<>();
    LocationPlayback playback =
        new LocationPlayback(
            route,
            2.0,
            false,
            1_000,
            () -> clock[0],
            new LocationPlayback.Sink() {
              @Override
              public void fix(int index, int lap, long routeMs, LocationRoute.Fix fix, long late) {
                assertEquals(routeTimes.size(), index);
                routeTimes.add(routeMs);
              }

              @Override
              public void state(String state) {
                states.add(state);
              }
            });
    playback.start();
    assertEquals(List.of(0L), routeTimes);
    assertEquals(1_000, playback.nextDueInMs());
    clock[0] += 3_000;
    playback.tick();
    assertEquals(List.of(0L, 2_000L, 4_000L, 6_000L), routeTimes);
    playback.pause();
    clock[0] += 60_000;
    playback.tick();
    assertEquals(4, routeTimes.size());
    assertEquals(Long.MAX_VALUE, playback.nextDueInMs());
    playback.resume();
    clock[0] += 20_000;
    playback.tick();
    // 30 s of route at 2× is 15 s of playback: the last fix is the route's end.
    assertEquals(16, routeTimes.size());
    assertEquals(30_000L, (long) routeTimes.get(15));
    assertEquals(List.of("started", "paused", "resumed", "finished"), states);
    assertEquals("finished", playback.state());
  }

  @Test
  public void aLoopingRouteStartsAgain() {
    LocationRoute route = LocationRoute.parse("a.gpx", GPX, 0);
    long[] clock = {0};
    List<Integer> laps = new ArrayList<>();
    List<Long> times = new ArrayList<>();
    LocationPlayback playback =
        new LocationPlayback(
            route,
            10.0,
            true,
            1_000,
            () -> clock[0],
            new LocationPlayback.Sink() {
              @Override
              public void fix(int index, int lap, long routeMs, LocationRoute.Fix fix, long late) {
                laps.add(lap);
                times.add(routeMs);
              }

              @Override
              public void state(String state) {}
            });
    playback.start();
    clock[0] = 4_000;
    playback.tick();
    assertEquals(List.of(0L, 10_000L, 20_000L, 0L, 10_000L), times);
    assertEquals(List.of(0, 0, 0, 1, 1), laps);
    assertTrue(playback.running());
  }

  @Test
  public void aSegmentAcrossTheAntimeridianGoesTheShortWay() throws Exception {
    LocationRoute route =
        LocationRoute.parse(
            "dateline.geojson",
            "{\"type\":\"LineString\",\"coordinates\":[[179.999,0],[-179.999,0]]}",
            1.0);
    // About 222 m: not most of the way round the world.
    assertTrue(route.lengthM() < 300);
    LocationRoute.Fix middle = route.sample(route.durationMs() / 2, 1.0);
    assertEquals(180.0, Math.abs(middle.lng), 0.0005);
    LocationRoute.Fix quarter = route.sample(route.durationMs() / 4, 1.0);
    assertEquals(179.9995, quarter.lng, 0.0002);
    LocationRoute.Fix late = route.sample(route.durationMs() * 3 / 4, 1.0);
    assertEquals(-179.9995, late.lng, 0.0002);
    assertEquals(90.0, middle.bearing, 0.5);
  }
}
