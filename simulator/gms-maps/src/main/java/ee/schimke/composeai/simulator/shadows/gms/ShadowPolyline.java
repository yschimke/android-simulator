package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.maps.GmsMaps;
import ee.schimke.composeai.simulator.gms.maps.GmsMapsDelegates;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.google.android.gms.maps.model.Polyline} routing public overlay getters and
 * mutators directly to {@link GmsMaps.PolylineRecord}, independent of obfuscated SDK delegate
 * method names.
 */
@Implements(className = ShadowPolyline.POLYLINE, isInAndroidSdk = false)
public class ShadowPolyline {

  public static final String POLYLINE = "com.google.android.gms.maps.model.Polyline";

  @RealObject private Object realPolyline;

  private GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> ref() {
    return GmsMapsDelegates.polylineRefFor(realPolyline);
  }

  @Implementation
  protected String getId() {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    return r != null ? r.record.id : "";
  }

  @Implementation
  protected List<Object> getPoints() {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    List<Object> out = new ArrayList<>();
    if (r == null) return out;
    ClassLoader loader = realPolyline.getClass().getClassLoader();
    synchronized (r.record.points) {
      for (double[] ll : r.record.points) {
        out.add(GmsMapsDelegates.buildLatLng(loader, ll[0], ll[1]));
      }
    }
    return out;
  }

  @Implementation
  protected void setPoints(List<?> points) {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    if (r == null || points == null) return;
    synchronized (r.record.points) {
      r.record.points.clear();
      for (Object item : points) {
        r.record.points.add(GmsMapsDelegates.readLatLng(item));
      }
    }
    r.engine.notifyChanged();
  }

  @Implementation
  protected int getColor() {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    return r != null ? r.record.color : 0;
  }

  @Implementation
  protected void setColor(int color) {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    if (r == null) return;
    r.record.color = color;
    r.engine.notifyChanged();
  }

  @Implementation
  protected float getWidth() {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    return r != null ? r.record.width : 0f;
  }

  @Implementation
  protected void setWidth(float width) {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    if (r == null) return;
    r.record.width = width;
    r.engine.notifyChanged();
  }

  @Implementation
  protected boolean isVisible() {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    return r != null && r.record.visible;
  }

  @Implementation
  protected void setVisible(boolean visible) {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    if (r == null) return;
    r.record.visible = visible;
    r.engine.notifyChanged();
  }

  @Implementation
  protected void remove() {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    if (r != null) r.engine.removePolyline(r.record.id);
  }

  @Override
  @Implementation
  public boolean equals(Object other) {
    if (realPolyline == other) return true;
    if (other == null || other.getClass() != realPolyline.getClass()) return false;
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> a = ref();
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> b = GmsMapsDelegates.polylineRefFor(other);
    return a != null && b != null && a.engine == b.engine && a.record.id.equals(b.record.id);
  }

  @Override
  @Implementation
  public int hashCode() {
    GmsMapsDelegates.OverlayRef<GmsMaps.PolylineRecord> r = ref();
    return r != null ? r.record.id.hashCode() : System.identityHashCode(realPolyline);
  }
}
