package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.maps.GmsMaps;
import ee.schimke.composeai.simulator.gms.maps.GmsMapsDelegates;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.google.android.gms.maps.model.Circle} routing public overlay getters and
 * mutators directly to {@link GmsMaps.CircleRecord}, independent of obfuscated SDK delegate method
 * names.
 */
@Implements(className = ShadowCircle.CIRCLE, isInAndroidSdk = false)
public class ShadowCircle {

  public static final String CIRCLE = "com.google.android.gms.maps.model.Circle";
  private static final String LAT_LNG = "com.google.android.gms.maps.model.LatLng";

  @RealObject private Object realCircle;

  private GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> ref() {
    return GmsMapsDelegates.circleRefFor(realCircle);
  }

  @Implementation
  protected String getId() {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    return r != null ? r.record.id : "";
  }

  @Implementation
  protected @ClassName(LAT_LNG) Object getCenter() {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    if (r == null) return null;
    return GmsMapsDelegates.buildLatLng(
        realCircle.getClass().getClassLoader(), r.record.lat, r.record.lng);
  }

  @Implementation
  protected void setCenter(@ClassName(LAT_LNG) Object latLng) {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    if (r == null || latLng == null) return;
    double[] pos = GmsMapsDelegates.readLatLng(latLng);
    r.record.lat = pos[0];
    r.record.lng = pos[1];
    r.engine.notifyChanged();
  }

  @Implementation
  protected double getRadius() {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    return r != null ? r.record.radiusMeters : 0.0;
  }

  @Implementation
  protected void setRadius(double radius) {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    if (r == null) return;
    r.record.radiusMeters = radius;
    r.engine.notifyChanged();
  }

  @Implementation
  protected int getStrokeColor() {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    return r != null ? r.record.strokeColor : 0;
  }

  @Implementation
  protected void setStrokeColor(int color) {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    if (r == null) return;
    r.record.strokeColor = color;
    r.engine.notifyChanged();
  }

  @Implementation
  protected int getFillColor() {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    return r != null ? r.record.fillColor : 0;
  }

  @Implementation
  protected void setFillColor(int color) {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    if (r == null) return;
    r.record.fillColor = color;
    r.engine.notifyChanged();
  }

  @Implementation
  protected boolean isVisible() {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    return r != null && r.record.visible;
  }

  @Implementation
  protected void setVisible(boolean visible) {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    if (r == null) return;
    r.record.visible = visible;
    r.engine.notifyChanged();
  }

  @Implementation
  protected void remove() {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    if (r != null) r.engine.removeCircle(r.record.id);
  }

  @Override
  @Implementation
  public boolean equals(Object other) {
    if (realCircle == other) return true;
    if (other == null || other.getClass() != realCircle.getClass()) return false;
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> a = ref();
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> b = GmsMapsDelegates.circleRefFor(other);
    return a != null && b != null && a.engine == b.engine && a.record.id.equals(b.record.id);
  }

  @Override
  @Implementation
  public int hashCode() {
    GmsMapsDelegates.OverlayRef<GmsMaps.CircleRecord> r = ref();
    return r != null ? r.record.id.hashCode() : System.identityHashCode(realCircle);
  }
}
