package ee.schimke.composeai.samples.play.maps;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.gms.maps.CameraUpdateFactory;
import com.google.android.gms.maps.GoogleMap;
import com.google.android.gms.maps.GoogleMapOptions;
import com.google.android.gms.maps.MapView;
import com.google.android.gms.maps.model.BitmapDescriptorFactory;
import com.google.android.gms.maps.model.CameraPosition;
import com.google.android.gms.maps.model.Circle;
import com.google.android.gms.maps.model.CircleOptions;
import com.google.android.gms.maps.model.Dash;
import com.google.android.gms.maps.model.Gap;
import com.google.android.gms.maps.model.GroundOverlayOptions;
import com.google.android.gms.maps.model.LatLng;
import com.google.android.gms.maps.model.LatLngBounds;
import com.google.android.gms.maps.model.Marker;
import com.google.android.gms.maps.model.MarkerOptions;
import com.google.android.gms.maps.model.Polygon;
import com.google.android.gms.maps.model.PolygonOptions;
import com.google.android.gms.maps.model.Polyline;
import com.google.android.gms.maps.model.PolylineOptions;
import java.util.ArrayList;
import java.util.List;

/** A map of London with one of each thing, and in one line what it last said. */
public class MainActivity extends Activity {
  static final LatLng LONDON = new LatLng(51.5074, -0.1278);
  static final LatLng TOWER = new LatLng(51.5055, -0.0754);
  static final LatLng PARK = new LatLng(51.5313, -0.1570);

  final List<String> said = new ArrayList<>();
  private TextView text;
  MapView view;
  GoogleMap map;
  Marker tower;
  Marker park;
  Polyline line;
  Polygon area;
  Circle circle;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setPadding(0, 100, 0, 100);
    text = new TextView(this);
    column.addView(text);
    Button fit = new Button(this);
    fit.setText("Fit");
    fit.setOnClickListener(v -> fit());
    column.addView(fit);
    view = new MapView(this, new GoogleMapOptions().zoomControlsEnabled(true)
        .camera(new CameraPosition.Builder().target(LONDON).zoom(12).build()));
    column.addView(view, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
    setContentView(column);
    view.onCreate(state == null ? null : state.getBundle("map"));
    view.getMapAsync(this::ready);
  }

  void say(String line) {
    said.add(line);
    text.setText(line);
    android.util.Log.i("MapsFixture", line);
  }

  private void ready(GoogleMap m) {
    map = m;
    tower = m.addMarker(new MarkerOptions().position(TOWER).title("Tower").snippet("Of London")
        .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_AZURE)));
    Bitmap dot = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888);
    new Canvas(dot).drawColor(Color.MAGENTA);
    park = m.addMarker(new MarkerOptions().position(PARK).title("Park").icon(BitmapDescriptorFactory.fromBitmap(dot)).anchor(0.5f, 0.5f).draggable(true));
    line = m.addPolyline(new PolylineOptions().add(LONDON, TOWER).color(Color.BLUE).width(12).pattern(List.of(new Dash(30), new Gap(15))).clickable(true));
    area = m.addPolygon(new PolygonOptions().add(new LatLng(51.49, -0.19), new LatLng(51.49, -0.15), new LatLng(51.51, -0.15), new LatLng(51.51, -0.19))
        .addHole(List.of(new LatLng(51.497, -0.175), new LatLng(51.497, -0.165), new LatLng(51.503, -0.165)))
        .fillColor(0x6000AA00).strokeWidth(4).clickable(true));
    circle = m.addCircle(new CircleOptions().center(LONDON).radius(800).fillColor(0x40FF0000).strokeColor(Color.RED).strokeWidth(3).clickable(true));
    m.setOnMapClickListener(p -> say(String.format("map %.3f,%.3f", p.latitude, p.longitude)));
    m.setOnMapLongClickListener(p -> say("long click"));
    m.setOnMarkerClickListener(k -> {
      say("marker " + k.getTitle() + " " + k.equals(park));
      return false;
    });
    m.setOnInfoWindowClickListener(k -> say("window " + k.getTitle()));
    m.setOnPolygonClickListener(p -> say("polygon " + p.equals(area)));
    m.setOnPolylineClickListener(p -> say("line"));
    m.setOnCircleClickListener(p -> say("circle"));
    m.setOnCameraIdleListener(() -> say(String.format("idle %.3f,%.3f z%.1f", m.getCameraPosition().target.latitude,
        m.getCameraPosition().target.longitude, m.getCameraPosition().zoom)));
    m.setOnMarkerDragListener(new GoogleMap.OnMarkerDragListener() {
      @Override
      public void onMarkerDragStart(Marker k) {
        say("drag");
      }

      @Override
      public void onMarkerDrag(Marker k) {}

      @Override
      public void onMarkerDragEnd(Marker k) {
        say("dropped " + (k.getPosition().latitude < PARK.latitude));
      }
    });
    m.setOnMapLoadedCallback(() -> say("loaded"));
    say("ready");
  }

  void fit() {
    map.animateCamera(CameraUpdateFactory.newLatLngBounds(new LatLngBounds(new LatLng(51.0, -1), new LatLng(52, 1)), 50));
  }

  void picture() {
    Bitmap b = Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888);
    b.eraseColor(Color.YELLOW);
    map.addGroundOverlay(new GroundOverlayOptions().image(BitmapDescriptorFactory.fromBitmap(b)).position(LONDON, 2000));
  }

  @Override
  protected void onStart() {
    super.onStart();
    view.onStart();
  }

  @Override
  protected void onResume() {
    super.onResume();
    view.onResume();
  }

  @Override
  protected void onPause() {
    view.onPause();
    super.onPause();
  }

  @Override
  protected void onStop() {
    view.onStop();
    super.onStop();
  }

  @Override
  protected void onDestroy() {
    view.onDestroy();
    super.onDestroy();
  }

  @Override
  protected void onSaveInstanceState(Bundle state) {
    super.onSaveInstanceState(state);
    Bundle ofMap = new Bundle();
    view.onSaveInstanceState(ofMap);
    state.putBundle("map", ofMap);
  }
}
