package ee.schimke.composeai.samples.play.maps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.maps.CameraUpdateFactory;
import com.google.android.gms.maps.GoogleMap;
import com.google.android.gms.maps.model.CameraPosition;
import com.google.android.gms.maps.model.LatLng;
import com.google.android.gms.maps.model.LatLngBounds;
import com.google.android.gms.maps.model.Marker;
import com.google.android.gms.maps.model.MarkerOptions;
import com.google.android.gms.maps.model.PolylineOptions;
import com.google.android.gms.maps.model.RoundCap;
import com.google.android.gms.maps.model.Tile;
import com.google.android.gms.maps.model.TileOverlayOptions;
import com.google.android.gms.maps.model.VisibleRegion;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.Test;
import org.junit.runner.RunWith;

/** The unmodified maps client. */
@RunWith(AndroidJUnit4.class)
public class MapsTest {
  private static final Instrumentation IN = InstrumentationRegistry.getInstrumentation();

  private static void until(String what, BooleanSupplier there) throws InterruptedException {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 1000 && !there.getAsBoolean(); i++) never.await(10, TimeUnit.MILLISECONDS);
    assertTrue(what, there.getAsBoolean());
  }

  @SuppressWarnings("unchecked")
  private static <T extends Activity> T launch(Class<T> activity) {
    return (T) IN.startActivitySync(new Intent(IN.getTargetContext(), activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  private static MainActivity shown() throws InterruptedException {
    MainActivity a = launch(MainActivity.class);
    until("ready", () -> a.said.contains("loaded"));
    a.said.clear();
    return a;
  }

  private static void near(LatLng expected, LatLng actual, double by) {
    assertEquals(expected.latitude, actual.latitude, by);
    assertEquals(expected.longitude, actual.longitude, by);
  }

  /** Where a place is on the screen. */
  private static float[] at(MainActivity a, LatLng place) {
    Point p = a.map.getProjection().toScreenLocation(place);
    int[] of = new int[2];
    a.view.getLocationOnScreen(of);
    return new float[] {p.x + of[0], p.y + of[1]};
  }

  /** What a screen reader finds for a marker. */
  private static AccessibilityNodeInfo node(View v, Marker of) {
    if (v.getAccessibilityNodeProvider() != null) {
      return v.getAccessibilityNodeProvider().createAccessibilityNodeInfo(Integer.parseInt(of.getId().substring(1)));
    }
    ViewGroup group = (ViewGroup) v;
    for (int i = 0; i < group.getChildCount(); i++) {
      if (group.getChildAt(i) instanceof ViewGroup || group.getChildAt(i).getAccessibilityNodeProvider() != null) {
        AccessibilityNodeInfo found = node(group.getChildAt(i), of);
        if (found != null) return found;
      }
    }
    return null;
  }

  private static void touch(int action, long down, float x, float y) {
    MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
    IN.sendPointerSync(e);
    e.recycle();
  }

  private static void tap(float[] p) {
    long now = SystemClock.uptimeMillis();
    touch(MotionEvent.ACTION_DOWN, now, p[0], p[1]);
    touch(MotionEvent.ACTION_UP, now, p[0], p[1]);
  }

  private static void swipe(float[] from, float dx, float dy) {
    long now = SystemClock.uptimeMillis();
    touch(MotionEvent.ACTION_DOWN, now, from[0], from[1]);
    for (int i = 1; i <= 10; i++) touch(MotionEvent.ACTION_MOVE, now, from[0] + dx * i / 10, from[1] + dy * i / 10);
    touch(MotionEvent.ACTION_UP, now, from[0] + dx, from[1] + dy);
  }

  @Test
  public void whatIsPutOnTheMapSaysWhatItIs() throws Exception {
    MainActivity a = shown();
    assertEquals("Tower", a.tower.getTitle());
    assertEquals("Of London", a.tower.getSnippet());
    near(MainActivity.TOWER, a.tower.getPosition(), 1e-9);
    assertNull(a.tower.getTag());
    a.tower.setTag("a tag");
    assertEquals("a tag", a.tower.getTag());
    a.tower.setRotation(30);
    a.tower.setAlpha(0.5f);
    a.tower.setZIndex(3);
    assertEquals("30.0 0.5 3.0", a.tower.getRotation() + " " + a.tower.getAlpha() + " " + a.tower.getZIndex());
    assertTrue(a.park.isDraggable() && !a.tower.isDraggable() && !a.tower.isFlat() && a.tower.isVisible());
    assertFalse(a.tower.equals(a.park));
    assertEquals(2, a.line.getPoints().size());
    assertEquals(2, a.line.getPattern().size());
    a.line.setEndCap(new RoundCap());
    assertEquals(new RoundCap(), a.line.getEndCap());
    a.line.setWidth(20);
    assertEquals(Color.BLUE + " 20.0 true", a.line.getColor() + " " + a.line.getWidth() + " " + a.line.isClickable());
    assertEquals(3, a.area.getHoles().get(0).size());
    assertEquals(0x6000AA00, a.area.getFillColor());
    assertEquals(800, a.circle.getRadius(), 0);
    a.circle.setCenter(MainActivity.PARK);
    near(MainActivity.PARK, a.circle.getCenter(), 1e-9);
    a.map.addPolyline(new PolylineOptions().add(new LatLng(0, 179), new LatLng(0, -179)).geodesic(true)).remove();
    a.map.clear();
    assertTrue(shell("apksim map").endsWith("shapes=0 markers=[]"));
  }

  @Test
  public void theCameraMoves() throws Exception {
    MainActivity a = shown();
    CameraPosition at = a.map.getCameraPosition();
    near(MainActivity.LONDON, at.target, 1e-9);
    assertEquals(12, at.zoom, 0);
    a.map.moveCamera(CameraUpdateFactory.newLatLngZoom(MainActivity.TOWER, 14));
    near(MainActivity.TOWER, a.map.getCameraPosition().target, 1e-9);
    until("idle", () -> a.said.contains("idle 51.506,-0.075 z14.0"));
    a.map.moveCamera(CameraUpdateFactory.zoomIn());
    a.map.moveCamera(CameraUpdateFactory.zoomBy(0.5f));
    assertEquals(15.5f, a.map.getCameraPosition().zoom, 0);
    a.map.moveCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder().target(MainActivity.LONDON).zoom(10).bearing(45).tilt(30).build()));
    assertEquals("10.0 45.0 30.0", a.map.getCameraPosition().zoom + " " + a.map.getCameraPosition().bearing + " " + a.map.getCameraPosition().tilt);
    a.map.setMaxZoomPreference(8);
    assertEquals("8.0 8.0", a.map.getCameraPosition().zoom + " " + a.map.getMaxZoomLevel());
    a.map.resetMinMaxZoomPreference();

    boolean[] finished = {false, false};
    a.map.animateCamera(CameraUpdateFactory.newLatLngZoom(MainActivity.PARK, 9), 300, new GoogleMap.CancelableCallback() {
      @Override
      public void onFinish() {
        finished[0] = true;
      }

      @Override
      public void onCancel() {
        finished[1] = true;
      }
    });
    until("finished", () -> finished[0] || finished[1]);
    assertTrue(finished[0]);
    near(MainActivity.PARK, a.map.getCameraPosition().target, 1e-9);
  }

  @Test
  public void aMoveEndsTheAnimationBeforeIt() throws Exception {
    MainActivity a = shown();
    List<String> heard = new ArrayList<>();
    for (String name : List.of("first", "second")) {  // the second before the first has begun
      a.map.animateCamera(CameraUpdateFactory.newLatLngZoom(MainActivity.PARK, 9), 300, new GoogleMap.CancelableCallback() {
        @Override
        public void onFinish() {
          heard.add(name + " finished");
        }

        @Override
        public void onCancel() {
          heard.add(name + " canceled");
        }
      });
    }
    a.map.moveCamera(CameraUpdateFactory.newLatLngZoom(MainActivity.TOWER, 13));
    until("idle", () -> a.said.contains("idle 51.506,-0.075 z13.0"));
    new CountDownLatch(1).await(500, TimeUnit.MILLISECONDS);
    assertEquals(List.of("first canceled", "second canceled"), heard);
    near(MainActivity.TOWER, a.map.getCameraPosition().target, 1e-9);
  }

  @Test
  public void anInfoWindowIsAskedForOnce() throws Exception {
    MainActivity a = shown();
    int[] asked = {0};
    a.map.setInfoWindowAdapter(new GoogleMap.InfoWindowAdapter() {
      @Override
      public View getInfoWindow(Marker m) {
        return null;
      }

      @Override
      public View getInfoContents(Marker m) {
        asked[0]++;
        TextView v = new TextView(a);
        v.setText(m.getTitle() + " " + a.map.getCameraPosition().zoom);
        return v;
      }
    });
    IN.runOnMainSync(a.tower::showInfoWindow);
    new CountDownLatch(1).await(300, TimeUnit.MILLISECONDS);
    assertEquals(1, asked[0]);
    IN.waitForIdleSync();
  }

  @Test
  public void placesArePixels() throws Exception {
    MainActivity a = shown();
    LatLngBounds bounds = new LatLngBounds(new LatLng(40, -10), new LatLng(60, 10));
    a.map.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, 40));
    VisibleRegion seen = a.map.getProjection().getVisibleRegion();
    assertTrue(seen.latLngBounds.contains(bounds.northeast) && seen.latLngBounds.contains(bounds.southwest));
    Point p = a.map.getProjection().toScreenLocation(MainActivity.LONDON);
    near(MainActivity.LONDON, a.map.getProjection().fromScreenLocation(p), 0.05);
    Point north = a.map.getProjection().toScreenLocation(new LatLng(58, -0.1278));
    assertTrue(north.y < p.y && Math.abs(north.x - p.x) <= 1);
  }

  @Test
  public void aTurnedMarkerIsTappedWhereItIsDrawn() throws Exception {
    MainActivity a = shown();
    IN.runOnMainSync(() -> a.tower.setRotation(90));  // the pin lies to the right of its place
    float[] tower = at(a, MainActivity.TOWER);
    tap(new float[] {tower[0], tower[1] - 40});
    until("map", () -> a.said.stream().anyMatch(s -> s.startsWith("map ")));
    assertFalse(a.tower.isInfoWindowShown());
    tap(new float[] {tower[0] + 40, tower[1]});
    until("marker", () -> a.said.contains("marker Tower false"));
    IN.runOnMainSync(() -> a.map.moveCamera(CameraUpdateFactory.newLatLngZoom(MainActivity.LONDON, 12)));
    a.said.clear();
    Rect named = new Rect();
    IN.runOnMainSync(() -> node(a.view, a.tower).getBoundsInScreen(named));
    tap(new float[] {named.exactCenterX(), named.exactCenterY()});
    until("marker by its name", () -> a.said.contains("marker Tower false"));
  }

  @Test
  public void tapsReachWhatIsThere() throws Exception {
    MainActivity a = shown();
    float[] tower = at(a, MainActivity.TOWER);
    tap(new float[] {tower[0], tower[1] - 40});
    until("marker", () -> a.said.contains("marker Tower false"));
    assertTrue(a.tower.isInfoWindowShown());
    until("centred", () -> a.said.contains("idle 51.506,-0.075 z12.0"));
    IN.runOnMainSync(() -> a.map.moveCamera(CameraUpdateFactory.newLatLngZoom(MainActivity.LONDON, 12)));
    tap(at(a, new LatLng(51.505, -0.18)));
    until("polygon", () -> a.said.contains("polygon true"));
    tap(at(a, new LatLng(51.505, -0.13)));
    until("circle", () -> a.said.contains("circle"));
    tap(at(a, new LatLng(51.4984, -0.1668)));  // the hole
    until("map", () -> a.said.contains("map 51.498,-0.167"));
    assertFalse(a.tower.isInfoWindowShown());
    assertEquals("ok", shell("apksim map marker Park"));
    until("park", () -> a.said.contains("marker Park true"));
    assertEquals("ok", shell("apksim map window Park"));
    until("window", () -> a.said.contains("window Park"));
  }

  @Test
  public void fingersMoveTheMapAndAMarker() throws Exception {
    MainActivity a = shown();
    swipe(at(a, new LatLng(51.525, -0.10)), 0, 300);
    until("dragged", () -> a.said.stream().anyMatch(s -> s.startsWith("idle")));
    assertTrue(a.map.getCameraPosition().target.latitude > MainActivity.LONDON.latitude + 0.01);
    a.map.getUiSettings().setScrollGesturesEnabled(false);
    LatLng before = a.map.getCameraPosition().target;
    swipe(at(a, new LatLng(51.525, -0.10)), 0, 300);
    assertEquals(before, a.map.getCameraPosition().target);

    float[] park = at(a, MainActivity.PARK);
    long now = SystemClock.uptimeMillis();
    touch(MotionEvent.ACTION_DOWN, now, park[0], park[1]);
    until("long press", () -> a.said.contains("drag"));
    touch(MotionEvent.ACTION_MOVE, now, park[0], park[1] + 200);
    touch(MotionEvent.ACTION_UP, now, park[0], park[1] + 200);
    assertTrue(a.said.contains("dropped true"));
  }

  @Test
  public void itIsDrawn() throws Exception {
    MainActivity a = shown();
    Bitmap[] seen = new Bitmap[1];
    a.map.snapshot(b -> seen[0] = b);
    until("snapshot", () -> seen[0] != null);
    Point p = a.map.getProjection().toScreenLocation(MainActivity.PARK);
    assertEquals(Color.MAGENTA, seen[0].getPixel(p.x, p.y));
    IN.runOnMainSync(a::picture);
    seen[0] = null;
    a.map.snapshot(b -> seen[0] = b);
    until("snapshot", () -> seen[0] != null);
    p = a.map.getProjection().toScreenLocation(new LatLng(51.509, -0.14));
    assertEquals(Color.YELLOW, seen[0].getPixel(p.x, p.y));
  }

  @Test
  public void theAppsTilesAreDrawn() throws Exception {
    MainActivity a = shown();
    Bitmap green = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
    green.eraseColor(Color.GREEN);
    ByteArrayOutputStream png = new ByteArrayOutputStream();
    green.compress(Bitmap.CompressFormat.PNG, 100, png);
    IN.runOnMainSync(() -> {
      a.map.clear();
      a.map.addTileOverlay(new TileOverlayOptions().tileProvider((x, y, zoom) -> zoom == 12 ? new Tile(8, 8, png.toByteArray()) : null));
    });
    Bitmap[] seen = new Bitmap[1];
    until("green", () -> {
      a.map.snapshot(b -> seen[0] = b);
      return seen[0] != null && seen[0].getPixel(200, 200) == Color.GREEN;
    });
  }

  @Test
  public void aFragmentHasItsOptions() throws Exception {
    FragmentActivity a = launch(FragmentActivity.class);
    until("ready", () -> a.map != null);
    assertEquals(GoogleMap.MAP_TYPE_TERRAIN, a.map.getMapType());
    assertEquals("15.0 90.0", a.map.getCameraPosition().zoom + " " + a.map.getCameraPosition().bearing);

    a.map.addMarker(new MarkerOptions().position(MainActivity.TOWER).title("old"));
    a.map.moveCamera(CameraUpdateFactory.zoomTo(16));
    a.map = null;
    IN.runOnMainSync(a::again);
    until("ready again", () -> a.map != null);
    assertEquals(16, a.map.getCameraPosition().zoom, 0);
    until("shown", () -> shellQuietly("apksim map").endsWith("markers=[]"));
  }

  @Test
  public void myLocationNeedsItsPermission() throws Exception {
    MainActivity a = shown();
    assertThrows(SecurityException.class, () -> a.map.setMyLocationEnabled(true));
    IN.getUiAutomation().grantRuntimePermission(IN.getTargetContext().getPackageName(), "android.permission.ACCESS_FINE_LOCATION");
    assertEquals("ok", shell("apksim location 51.52 -0.12").replaceAll("ok.*", "ok"));
    int[] heard = {0};
    a.map.setOnMyLocationChangeListener(l -> heard[0]++);
    IN.runOnMainSync(() -> a.map.setMyLocationEnabled(true));
    assertTrue(a.map.isMyLocationEnabled());
    until("located", () -> a.map.getMyLocation() != null);
    assertEquals(51.52, a.map.getMyLocation().getLatitude(), 1e-6);
    new CountDownLatch(1).await(100, TimeUnit.MILLISECONDS);
    heard[0] = 0;
    shell("apksim location 51.53 -0.12");
    new CountDownLatch(1).await(500, TimeUnit.MILLISECONDS);
    assertEquals(1, heard[0]);
  }

  private static String shellQuietly(String command) {
    try {
      return shell(command);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static String shell(String command) throws IOException {
    try (var in = new ParcelFileDescriptor.AutoCloseInputStream(IN.getUiAutomation().executeShellCommand(command))) {
      return new String(in.readAllBytes()).trim();
    }
  }
}
