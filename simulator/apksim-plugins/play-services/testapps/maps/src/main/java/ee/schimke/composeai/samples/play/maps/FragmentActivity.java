package ee.schimke.composeai.samples.play.maps;

import android.app.Activity;
import android.os.Bundle;
import android.widget.FrameLayout;
import com.google.android.gms.maps.GoogleMap;
import com.google.android.gms.maps.GoogleMapOptions;
import com.google.android.gms.maps.MapFragment;
import com.google.android.gms.maps.model.CameraPosition;

/** A map in a fragment, with options. */
public class FragmentActivity extends Activity {
  GoogleMap map;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    FrameLayout frame = new FrameLayout(this);
    frame.setId(1);
    setContentView(frame);
    if (state == null) {
      MapFragment made = MapFragment.newInstance(new GoogleMapOptions().mapType(GoogleMap.MAP_TYPE_TERRAIN)
          .camera(new CameraPosition.Builder().target(MainActivity.TOWER).zoom(15).bearing(90).build()));
      getFragmentManager().beginTransaction().add(1, made).commit();
      getFragmentManager().executePendingTransactions();
    }
    ((MapFragment) getFragmentManager().findFragmentById(1)).getMapAsync(m -> map = m);
  }

  /** Another fragment in its place, and back: the view is made again. */
  void again() {
    MapFragment made = (MapFragment) getFragmentManager().findFragmentById(1);
    getFragmentManager().beginTransaction().replace(1, new android.app.Fragment()).addToBackStack(null).commit();
    getFragmentManager().executePendingTransactions();
    getFragmentManager().popBackStackImmediate();
    made.getMapAsync(m -> map = m);
  }
}
