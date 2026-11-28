package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.maps.GmsMaps;
import ee.schimke.composeai.simulator.gms.maps.GmsMapsDelegates;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.google.android.gms.maps.model.Marker} routing public overlay getters and
 * mutators directly to {@link GmsMaps.MarkerRecord}, independent of obfuscated SDK delegate method
 * names.
 */
@Implements(className = ShadowMarker.MARKER, isInAndroidSdk = false)
public class ShadowMarker {

  public static final String MARKER = "com.google.android.gms.maps.model.Marker";
  private static final String LAT_LNG = "com.google.android.gms.maps.model.LatLng";

  @RealObject private Object realMarker;

  private GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> ref() {
    return GmsMapsDelegates.markerRefFor(realMarker);
  }

  @Implementation
  protected String getId() {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    return r != null ? r.record.id : "";
  }

  @Implementation
  protected @ClassName(LAT_LNG) Object getPosition() {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    if (r == null) return null;
    return GmsMapsDelegates.buildLatLng(
        realMarker.getClass().getClassLoader(), r.record.lat, r.record.lng);
  }

  @Implementation
  protected void setPosition(@ClassName(LAT_LNG) Object latLng) {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    if (r == null || latLng == null) return;
    double[] pos = GmsMapsDelegates.readLatLng(latLng);
    r.record.lat = pos[0];
    r.record.lng = pos[1];
    r.engine.notifyChanged();
  }

  @Implementation
  protected String getTitle() {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    return r != null ? r.record.title : null;
  }

  @Implementation
  protected void setTitle(String title) {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    if (r == null) return;
    r.record.title = title;
    r.engine.notifyChanged();
  }

  @Implementation
  protected String getSnippet() {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    return r != null ? r.record.snippet : null;
  }

  @Implementation
  protected void setSnippet(String snippet) {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    if (r == null) return;
    r.record.snippet = snippet;
    r.engine.notifyChanged();
  }

  @Implementation
  protected boolean isVisible() {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    return r != null && r.record.visible;
  }

  @Implementation
  protected void setVisible(boolean visible) {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    if (r == null) return;
    r.record.visible = visible;
    r.engine.notifyChanged();
  }

  @Implementation
  protected void remove() {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    if (r != null) r.engine.removeMarker(r.record.id);
  }

  @Override
  @Implementation
  public boolean equals(Object other) {
    if (realMarker == other) return true;
    if (other == null || other.getClass() != realMarker.getClass()) return false;
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> a = ref();
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> b = GmsMapsDelegates.markerRefFor(other);
    return a != null && b != null && a.engine == b.engine && a.record.id.equals(b.record.id);
  }

  @Override
  @Implementation
  public int hashCode() {
    GmsMapsDelegates.OverlayRef<GmsMaps.MarkerRecord> r = ref();
    return r != null ? r.record.id.hashCode() : System.identityHashCode(realMarker);
  }
}
