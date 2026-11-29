package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;

import java.io.File;
import org.junit.Test;

public class MapTilesTest {

  @Test
  public void osmAndUrlTemplatesAreSourcesAndAnythingElseIsNoTiles() {
    assertArrayEquals(
        new String[] {"https://tile.openstreetmap.org/{z}/{x}/{y}.png", "© OpenStreetMap contributors"},
        MapTiles.source("osm"));
    assertArrayEquals(
        new String[] {"http://localhost:8080/{z}/{x}/{y}.png", "Map tiles: localhost"},
        MapTiles.source("http://localhost:8080/{z}/{x}/{y}.png"));
    assertNull(MapTiles.source(null));
    assertNull(MapTiles.source(""));
    assertNull(MapTiles.source("none"));
    assertNull(MapTiles.source("google"));
    assertNull(MapTiles.source("https://tiles.example.com/{z}/{x}.png"));
    assertNull(MapTiles.source("file:///tiles/{z}/{x}/{y}.png"));
  }

  @Test
  public void tilesAreCachedPerSource() {
    File osm = MapTiles.cacheDir(MapTiles.OSM, "/cache/map-tiles");
    assertEquals(new File("/cache/map-tiles"), osm.getParentFile());
    assertEquals("tile.openstreetmap.org-" + MapTiles.sourceHash(MapTiles.OSM), osm.getName());
    assertEquals(12, MapTiles.sourceHash(MapTiles.OSM).length());
    // Two styles on one server keep their tiles apart.
    String streets = "https://tiles.example.com/streets/{z}/{x}/{y}.png";
    String satellite = "https://tiles.example.com/satellite/{z}/{x}/{y}.png";
    assertNotEquals(MapTiles.cacheDir(streets, "/c"), MapTiles.cacheDir(satellite, "/c"));
    assertEquals(
        new File(System.getProperty("java.io.tmpdir"), "composeai-map-tiles"),
        MapTiles.cacheDir(streets, null).getParentFile());
  }

  @Test
  public void urlFillsThePlaceholders() {
    assertEquals(
        "https://tile.openstreetmap.org/12/2046/1362.png",
        MapTiles.url(MapTiles.OSM, 12, 2046, 1362));
  }

  @Test
  public void mercatorMath() {
    assertEquals(0.0, MapTiles.mercatorX(-180), 1e-12);
    assertEquals(0.5, MapTiles.mercatorX(0), 1e-12);
    assertEquals(1.0, MapTiles.mercatorX(180), 1e-12);
    assertEquals(0.5, MapTiles.mercatorY(0), 1e-12);
    assertEquals(0.0, MapTiles.mercatorY(85.05112878), 1e-9);
    assertEquals(1.0, MapTiles.mercatorY(-85.05112878), 1e-9);
    // Clamped beyond Web Mercator's edge.
    assertEquals(0.0, MapTiles.mercatorY(90), 1e-9);
    // London (51.5074, -0.1278) is tile 12/2046/1362, as OpenStreetMap numbers it.
    int tiles = 1 << 12;
    assertEquals(2046, (int) Math.floor(MapTiles.mercatorX(-0.1278) * tiles));
    assertEquals(1362, (int) Math.floor(MapTiles.mercatorY(51.5074) * tiles));
  }

  @Test
  public void zoomIsTheNearestTileZoomWithinTheServersRange() {
    assertEquals(0, MapTiles.zoomFor(256));
    assertEquals(0, MapTiles.zoomFor(10));
    assertEquals(3, MapTiles.zoomFor(256 * 8));
    assertEquals(3, MapTiles.zoomFor(256 * 9));
    assertEquals(4, MapTiles.zoomFor(256 * 12));
    assertEquals(19, MapTiles.zoomFor(256 * Math.pow(2, 22)));
  }

  @Test
  public void tileRangeCoversTheViewportAndClampsY() {
    // 512 x 256 viewport whose top-left is world pixel (100, 300), 256 px tiles at zoom 2.
    assertArrayEquals(new int[] {0, 2, 1, 2}, MapTiles.tileRange(100, 300, 512, 256, 256, 4));
    // A viewport ending on a tile edge does not reach the next tile.
    assertArrayEquals(new int[] {0, 1, 0, 0}, MapTiles.tileRange(0, 0, 512, 256, 256, 4));
    // Past the world's west edge x runs negative (the caller wraps it); y stays in the world.
    assertArrayEquals(new int[] {-1, 0, 0, 3}, MapTiles.tileRange(-50, -100, 100, 2000, 256, 4));
  }
}
