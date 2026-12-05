package ee.schimke.composeai.simulator.xr;

import androidx.xr.arcore.runtime.Anchor;
import androidx.xr.arcore.runtime.AnchorInvalidUuidException;
import androidx.xr.arcore.runtime.ArDevice;
import androidx.xr.arcore.runtime.ConversationState;
import androidx.xr.arcore.runtime.Depth;
import androidx.xr.arcore.runtime.Eye;
import androidx.xr.arcore.runtime.Face;
import androidx.xr.arcore.runtime.Geospatial;
import androidx.xr.arcore.runtime.Hand;
import androidx.xr.arcore.runtime.HitResult;
import androidx.xr.arcore.runtime.PerceptionManager;
import androidx.xr.arcore.runtime.RenderViewpoint;
import androidx.xr.arcore.runtime.Trackable;
import androidx.xr.runtime.math.Pose;
import androidx.xr.runtime.math.Ray;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Concrete {@link PerceptionManager} backed by {@link XrCore}'s simulated room planes, head pose,
 * and persisted anchors.
 *
 * <p>Implemented directly (rather than via {@link java.lang.reflect.Proxy}) so {@link
 * #loadAnchor(UUID)} can throw Kotlin's undeclared checked {@link AnchorInvalidUuidException}
 * directly without {@code Proxy} wrapping it in {@code UndeclaredThrowableException}.
 */
final class SimulatorPerceptionManager implements PerceptionManager {

  private final XrCore core;
  private final ClassLoader loader;
  private final ArDevice arDevice;
  private final RenderViewpoint leftViewpoint;
  private final RenderViewpoint rightViewpoint;
  private final RenderViewpoint monoViewpoint;
  private final Geospatial geospatial;
  private final List<Trackable> planeTrackables;

  SimulatorPerceptionManager(
      XrCore core,
      ClassLoader loader,
      ArDevice arDevice,
      RenderViewpoint leftViewpoint,
      RenderViewpoint rightViewpoint,
      RenderViewpoint monoViewpoint,
      Geospatial geospatial,
      List<Trackable> planeTrackables) {
    this.core = core;
    this.loader = loader;
    this.arDevice = arDevice;
    this.leftViewpoint = leftViewpoint;
    this.rightViewpoint = rightViewpoint;
    this.monoViewpoint = monoViewpoint;
    this.geospatial = geospatial;
    this.planeTrackables = Collections.unmodifiableList(new ArrayList<>(planeTrackables));
  }

  @Override
  public Anchor createAnchor(Pose pose) {
    return (Anchor) XrRuntimeProxies.createAnchorProxy(core, loader, core.createAnchor(XrRuntimeProxies.fromXrPose(pose)));
  }

  @Override
  public List<HitResult> hitTest(Ray ray) {
    if (ray == null) return Collections.emptyList();
    XrMath.Vec3 origin = XrRuntimeProxies.fromXrVec3(ray.getOrigin());
    XrMath.Vec3 dir = XrRuntimeProxies.fromXrVec3(ray.getDirection());
    List<XrCore.PlaneRecord> records = core.planes();
    List<HitResult> results = new ArrayList<>();
    for (int i = 0; i < Math.min(records.size(), planeTrackables.size()); i++) {
      XrCore.PlaneRecord plane = records.get(i);
      float t = XrMath.intersectRayPlane(origin, dir, plane.pose, plane.extentX, plane.extentZ);
      if (t > 0f) {
        XrMath.Vec3 hitPos = origin.add(dir.normalized().scale(t));
        XrMath.Pose3d hitPose = new XrMath.Pose3d(hitPos, plane.pose.rot);
        results.add(
            new HitResult(
                t, (Pose) XrRuntimeProxies.toXrPose(loader, hitPose), planeTrackables.get(i)));
      }
    }
    results.sort((a, b) -> Float.compare(a.getDistance(), b.getDistance()));
    return results;
  }

  @Override
  public List<UUID> getPersistedAnchorUuids() {
    return core.persistedAnchorUuids();
  }

  @Override
  public Anchor loadAnchor(UUID uuid) {
    XrCore.AnchorRecord loaded = core.loadAnchor(uuid);
    if (loaded == null) {
      sneakyThrow(new AnchorInvalidUuidException());
    }
    return (Anchor) XrRuntimeProxies.createAnchorProxy(core, loader, loaded);
  }

  @Override
  public void unpersistAnchor(UUID uuid) {
    core.unpersistAnchor(uuid);
  }

  @Override
  public int getImageDatabaseMaxLoadedImageCount() {
    return 0;
  }

  @Override
  public boolean isPhysicalSizeEstimationSupported() {
    return false;
  }

  @Override
  public boolean isQrCodeSizeEstimationSupported() {
    return false;
  }

  @Override
  public Collection<Trackable> getTrackables() {
    return planeTrackables;
  }

  @Override
  public Eye getLeftEye() {
    return null;
  }

  @Override
  public Eye getRightEye() {
    return null;
  }

  @Override
  public Hand getLeftHand() {
    return null;
  }

  @Override
  public Hand getRightHand() {
    return null;
  }

  @Override
  public ArDevice getArDevice() {
    return arDevice;
  }

  @Override
  public RenderViewpoint getLeftRenderViewpoint() {
    return leftViewpoint;
  }

  @Override
  public RenderViewpoint getRightRenderViewpoint() {
    return rightViewpoint;
  }

  @Override
  public RenderViewpoint getMonoRenderViewpoint() {
    return monoViewpoint;
  }

  @Override
  public Geospatial getGeospatial() {
    return geospatial;
  }

  @Override
  public Depth getLeftDepth() {
    return null;
  }

  @Override
  public Depth getRightDepth() {
    return null;
  }

  @Override
  public Depth getMonoDepth() {
    return null;
  }

  @Override
  public Face getUserFace() {
    return null;
  }

  @Override
  public ConversationState getConversationSceneSignal() {
    return null;
  }

  @SuppressWarnings("unchecked")
  private static <E extends Throwable> void sneakyThrow(Throwable t) throws E {
    throw (E) t;
  }
}
