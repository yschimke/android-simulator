package ee.schimke.composeai.simulator.xr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.xr.arcore.runtime.Anchor;
import androidx.xr.arcore.runtime.AnchorInvalidUuidException;
import androidx.xr.arcore.runtime.HitResult;
import androidx.xr.arcore.runtime.PerceptionManager;
import androidx.xr.arcore.runtime.PerceptionRuntime;
import androidx.xr.arcore.runtime.Plane;
import androidx.xr.arcore.runtime.Trackable;
import androidx.xr.arcore.runtime.TrackingState;
import androidx.xr.runtime.interfaces.Feature;
import androidx.xr.runtime.math.Pose;
import androidx.xr.runtime.math.Quaternion;
import androidx.xr.runtime.math.Ray;
import androidx.xr.runtime.math.Vector2;
import androidx.xr.runtime.math.Vector3;
import androidx.xr.scenecore.runtime.ActivitySpace;
import androidx.xr.scenecore.runtime.AnchorEntity;
import androidx.xr.scenecore.runtime.Dimensions;
import androidx.xr.scenecore.runtime.Entity;
import androidx.xr.scenecore.runtime.PanelEntity;
import androidx.xr.scenecore.runtime.PixelDimensions;
import androidx.xr.scenecore.runtime.RenderingRuntime;
import androidx.xr.scenecore.runtime.SceneRuntime;
import androidx.xr.scenecore.runtime.Space;
import androidx.xr.scenecore.runtime.SpatialCapabilities;
import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlin.coroutines.intrinsics.IntrinsicsKt;
import kotlin.time.ComparableTimeMark;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public class XrRuntimeTest {

  @After
  public void tearDown() {
    XrCore.uninstall();
  }

  @Test
  public void pluginActivatesOnlyForXrFormFactorAndGatesFactoryRequirements() {
    XrPlugin plugin = new XrPlugin();
    assertTrue(plugin.isEnabled(env("xr")));
    assertTrue(plugin.isEnabled(env("XR")));
    assertFalse(plugin.isEnabled(env("phone")));
    assertFalse(plugin.isEnabled(env("wear")));
    assertFalse(plugin.isEnabled(env("tv")));
    assertFalse(plugin.isEnabled(env("glimmer")));
    assertFalse(plugin.isEnabled(env("quest")));
    assertFalse(plugin.isEnabled(env("car")));
    assertFalse(plugin.isEnabled(env("")));

    SimulatorSceneRuntimeFactory sceneFactory = new SimulatorSceneRuntimeFactory();
    SimulatorRenderingRuntimeFactory renderFactory = new SimulatorRenderingRuntimeFactory();
    SimulatorPerceptionRuntimeFactory perceptionFactory = new SimulatorPerceptionRuntimeFactory();

    // Disabled by default: requires all features so ServiceLoader skips on non-XR form factors.
    assertFalse(sceneFactory.getRequirements().isEmpty());
    assertTrue(sceneFactory.getRequirements().contains(Feature.FULLSTACK));
    assertTrue(renderFactory.getRequirements().contains(Feature.SPATIAL));
    assertTrue(perceptionFactory.getRequirements().contains(Feature.OPEN_XR));

    // Once XrCore is installed (xr form factor): empty requirements match Robolectric's empty set.
    XrCore.installForTest(false);
    assertEquals(Collections.emptySet(), sceneFactory.getRequirements());
    assertEquals(Collections.emptySet(), renderFactory.getRequirements());
    assertEquals(Collections.emptySet(), perceptionFactory.getRequirements());
  }

  @Test
  public void sceneRuntimeSwitchesBetweenHomeAndFullSpaceAndNotifiesListeners() throws Exception {
    XrCore core = XrCore.installForTest(false);
    SceneRuntime scene = (SceneRuntime) new SimulatorSceneRuntimeFactory().create(null);
    RenderingRuntime rendering =
        (RenderingRuntime) new SimulatorRenderingRuntimeFactory().create(List.of(scene), null);
    assertNotNull(rendering.getConfig());

    // Initially in Home Space: no spatial UI capability and finite 1m ActivitySpace bounds.
    assertFalse(scene.getSpatialCapabilities().hasCapability(SpatialCapabilities.SPATIAL_CAPABILITY_UI));
    assertEquals(1f, scene.getActivitySpace().getBounds().width, 1e-4f);
    assertFalse(core.isActive(0));

    AtomicReference<SpatialCapabilities> lastCaps = new AtomicReference<>();
    AtomicReference<Dimensions> lastBounds = new AtomicReference<>();
    AtomicInteger modeChanges = new AtomicInteger();

    scene.addSpatialCapabilitiesChangedListener(Runnable::run, lastCaps::set);
    scene.getActivitySpace().addOnBoundsChangedListener(lastBounds::set);
    scene.setSpatialModeChangeListener((pose, scale) -> modeChanges.incrementAndGet());

    // Enter Full Space.
    scene.requestFullSpaceMode();
    assertTrue(core.isFullSpace());
    assertTrue(core.isActive(0));
    assertTrue(scene.getSpatialCapabilities().hasCapability(SpatialCapabilities.SPATIAL_CAPABILITY_UI));
    assertTrue(Float.isInfinite(scene.getActivitySpace().getBounds().width));
    assertNotNull(lastCaps.get());
    assertTrue(lastCaps.get().hasCapability(SpatialCapabilities.SPATIAL_CAPABILITY_UI));
    assertNotNull(lastBounds.get());
    assertTrue(Float.isInfinite(lastBounds.get().width));
    assertEquals(1, modeChanges.get());

    // Hide main panel (as Subspace does) and create a child SpatialPanel + Orbiter.
    scene.getMainPanelEntity().setHidden(true);
    assertTrue(scene.getMainPanelEntity().isHidden(true));

    Entity row =
        scene.createEntity(
            new Pose(new Vector3(0f, 0.1f, -0.2f), Quaternion.Identity),
            "curved-row",
            scene.getActivitySpace());
    PanelEntity panel =
        scene.createPanelEntity(
            null,
            new Pose(new Vector3(-0.3f, 0f, 0.1f), Quaternion.Identity),
            null,
            new PixelDimensions(840, 640),
            "room-panel",
            row);
    assertEquals(840, panel.getSizeInPixels().width);
    assertEquals(640, panel.getSizeInPixels().height);
    assertEquals(0.42f, panel.getSize().width, 1e-3f);
    assertEquals(0.32f, panel.getSize().height, 1e-3f);

    // World pose in ActivitySpace composes parent + child.
    Pose worldPose = panel.getPose(Space.ACTIVITY);
    assertEquals(-0.3f, worldPose.getTranslation().getX(), 1e-4f);
    assertEquals(0.1f, worldPose.getTranslation().getY(), 1e-4f);
    assertEquals(-0.1f, worldPose.getTranslation().getZ(), 1e-4f);

    // Scaling an ancestor scales child translations in ActivitySpace too.
    row.setScale(new Vector3(2f, 2f, 2f), Space.PARENT);
    Pose scaledWorldPose = panel.getPose(Space.ACTIVITY);
    assertEquals(-0.6f, scaledWorldPose.getTranslation().getX(), 1e-4f);
    assertEquals(0.1f, scaledWorldPose.getTranslation().getY(), 1e-4f);
    assertEquals(0.0f, scaledWorldPose.getTranslation().getZ(), 1e-4f);
    // Setting a world pose under a scaled parent round-trips cleanly.
    panel.setPose(new Pose(new Vector3(0.8f, 0.3f, -0.4f), Quaternion.Identity), Space.ACTIVITY);
    Pose roundTrip = panel.getPose(Space.ACTIVITY);
    assertEquals(0.8f, roundTrip.getTranslation().getX(), 1e-4f);
    assertEquals(0.3f, roundTrip.getTranslation().getY(), 1e-4f);
    assertEquals(-0.4f, roundTrip.getTranslation().getZ(), 1e-4f);
    row.setScale(new Vector3(1f, 1f, 1f), Space.PARENT);

    // Pixel -> local meter conversion: center pixel maps to (0, 0, 0).
    Vector3 center = panel.transformPixelCoordinatesToLocalPosition(new Vector2(420f, 320f));
    assertEquals(0f, center.getX(), 1e-4f);
    assertEquals(0f, center.getY(), 1e-4f);

    // Resizing updates both pixel and meter dimensions.
    panel.setSize(new Dimensions(0.6f, 0.4f, 0f));
    assertEquals(1200, panel.getSizeInPixels().width);
    assertEquals(800, panel.getSizeInPixels().height);

    // Returning to Home Space clears spatial capabilities, un-hides main panel, and hides any
    // undisposed spatial panels from Home Space.
    scene.requestHomeSpaceMode();
    assertFalse(core.isFullSpace());
    assertFalse(core.isActive(0));
    assertFalse(scene.getSpatialCapabilities().hasCapability(SpatialCapabilities.SPATIAL_CAPABILITY_UI));
    assertEquals(1f, scene.getActivitySpace().getBounds().width, 1e-4f);
    assertFalse(scene.getMainPanelEntity().isHidden(true));
    assertEquals(1, core.visiblePanels().size());
    assertTrue(core.visiblePanels().get(0).isMainPanel);
    assertEquals(1, core.describe().getInt("visiblePanels"));
    assertEquals(2, modeChanges.get());

    panel.dispose();
    assertEquals(1, core.allPanels().size()); // only MainPanel remains
  }

  @Test
  public void perceptionRuntimeProvidesRoomPlanesHitTestPersistedAnchorsAndNonBlockingUpdate()
      throws Exception {
    XrCore core = XrCore.installForTest(true);
    PerceptionRuntime perception =
        (PerceptionRuntime) new SimulatorPerceptionRuntimeFactory().createRuntime(null, null);
    PerceptionManager manager = perception.getPerceptionManager();

    // Non-null Geospatial runtime required by PerceptionStateExtender.initialize().
    assertNotNull(manager.getGeospatial());
    assertEquals(
        androidx.xr.arcore.runtime.Geospatial.State.NOT_RUNNING,
        manager.getGeospatial().getState());
    assertNotNull(manager.getGeospatial().getGeospatialPose());

    // Default head pose at (0, 0, 1.5).
    assertEquals(1.5f, manager.getArDevice().getDevicePose().getTranslation().getZ(), 1e-4f);
    assertEquals(TrackingState.TRACKING, manager.getArDevice().getTrackingState());

    // Simulated room planes include floor, walls, and table.
    List<Plane> planes = new ArrayList<>();
    for (Trackable t : manager.getTrackables()) {
      if (t instanceof Plane) planes.add((Plane) t);
    }
    assertEquals(5, planes.size());
    assertTrue(planes.stream().anyMatch(p -> p.getLabel() == Plane.Label.WALL));
    assertTrue(planes.stream().anyMatch(p -> p.getLabel() == Plane.Label.FLOOR));

    // Raycast straight ahead from head pose hits front wall at z = -2.2m (distance = 3.7m).
    List<HitResult> hits =
        manager.hitTest(new Ray(new Vector3(0f, 0f, 1.5f), new Vector3(0f, 0f, -1f)));
    assertFalse(hits.isEmpty());
    assertEquals(3.7f, hits.get(0).getDistance(), 1e-2f);

    // Anchor persistence round-trip.
    Anchor anchor = manager.createAnchor(new Pose(new Vector3(0.4f, 0.2f, -2.1f), Quaternion.Identity));
    assertEquals(Anchor.PersistenceState.NOT_PERSISTED, anchor.getPersistenceState());
    anchor.persist();
    assertEquals(Anchor.PersistenceState.PERSISTED, anchor.getPersistenceState());
    UUID uuid = anchor.getUuid();
    assertNotNull(uuid);
    assertTrue(manager.getPersistedAnchorUuids().contains(uuid));

    Anchor loaded = manager.loadAnchor(uuid);
    assertEquals(0.4f, loaded.getPose().getTranslation().getX(), 1e-4f);
    assertEquals(Anchor.PersistenceState.PERSISTED, loaded.getPersistenceState());

    manager.unpersistAnchor(uuid);
    assertFalse(manager.getPersistedAnchorUuids().contains(uuid));
    try {
      manager.loadAnchor(uuid);
      fail("Expected AnchorInvalidUuidException for unpersisted UUID");
    } catch (Throwable expected) {
      assertTrue(
          "Expected unwrapped AnchorInvalidUuidException, got " + expected.getClass().getName(),
          expected instanceof AnchorInvalidUuidException);
    }

    // Non-blocking update(): first call returns a ComparableTimeMark immediately; second suspends
    // cleanly and resumes immediately when head pose changes (no deadlock, no spin).
    Object first = perception.update(noopContinuation());
    assertTrue("First update must return ComparableTimeMark", first instanceof ComparableTimeMark);

    CountDownLatch resumed = new CountDownLatch(1);
    AtomicReference<Object> secondResult = new AtomicReference<>();
    Object second =
        perception.update(
            new Continuation<ComparableTimeMark>() {
              @Override
              public CoroutineContext getContext() {
                return EmptyCoroutineContext.INSTANCE;
              }

              @Override
              public void resumeWith(Object o) {
                secondResult.set(o);
                resumed.countDown();
              }
            });
    assertEquals(IntrinsicsKt.getCOROUTINE_SUSPENDED(), second);
    core.setHeadPose(new XrMath.Pose3d(new XrMath.Vec3(0.2f, 0f, 1.4f), XrMath.Quat.IDENTITY));
    assertTrue("Suspended update should wake on perception state change", resumed.await(1, TimeUnit.SECONDS));
    assertTrue(secondResult.get() instanceof ComparableTimeMark);

    perception.destroy();
  }

  @Test
  public void xrCommandAndControlsUpdateSpaceCameraAndHeadPose() throws Exception {
    XrCore core = XrCore.installForTest(false);
    new SimulatorSceneRuntimeFactory().create(null);

    JSONObject entered =
        core.command(
            new JSONObject()
                .put("space", "full")
                .put("yaw", -25)
                .put("pitch", 10)
                .put("distance", 2.2)
                .put("passthroughOpacity", 0.5)
                .put("roomGuides", false)
                .put("head", new JSONObject().put("x", 0.3).put("y", 0.1).put("z", 1.2)));

    assertEquals("full", entered.getString("space"));
    assertTrue(entered.getBoolean("fullSpace"));
    assertEquals(-25, entered.getInt("yaw"));
    assertEquals(10, entered.getInt("pitch"));
    assertEquals(2.2, entered.getDouble("distance"), 1e-3);
    assertEquals(0.5, entered.getDouble("passthroughOpacity"), 1e-3);
    assertFalse(entered.getBoolean("roomGuides"));
    assertEquals(0.3, entered.getJSONObject("head").getDouble("x"), 1e-3);

    // Control panel exposes live derived status strings.
    XrControls controls = new XrControls(core);
    JSONObject values = controls.values();
    assertEquals("full", values.getString("space"));
    assertEquals("Full Space active", values.getString("session"));
    assertTrue(values.getString("perception").contains("5 planes"));

    // Reset action restores default camera coordinates.
    JSONObject reset = core.command(new JSONObject().put("action", "reset"));
    assertEquals(0, reset.getInt("yaw"));
    assertEquals(-4, reset.getInt("pitch"));
    assertEquals(1.6, reset.getDouble("distance"), 1e-3);

    // AnchorEntity binds an anchor via SceneRuntime and transitions to ANCHORED.
    SceneRuntime scene = (SceneRuntime) new SimulatorSceneRuntimeFactory().create(null);
    PerceptionRuntime perception =
        (PerceptionRuntime) new SimulatorPerceptionRuntimeFactory().createRuntime(null, null);
    Anchor runtimeAnchor =
        perception
            .getPerceptionManager()
            .createAnchor(new Pose(new Vector3(0.5f, 0.25f, -1.8f), Quaternion.Identity));
    AnchorEntity anchorEntity = scene.createAnchorEntity();
    assertEquals(AnchorEntity.State.UNANCHORED, anchorEntity.getState());
    AtomicInteger reportedState = new AtomicInteger(-1);
    anchorEntity.setOnStateChangedListener(reportedState::set);
    assertTrue(anchorEntity.setAnchor(new androidx.xr.arcore.Anchor(runtimeAnchor)));
    assertEquals(AnchorEntity.State.ANCHORED, anchorEntity.getState());
    assertEquals(AnchorEntity.State.ANCHORED, reportedState.get());
    assertEquals(0.5f, anchorEntity.getPose(Space.ACTIVITY).getTranslation().getX(), 1e-4f);
    assertEquals(-1.8f, anchorEntity.getPose(Space.ACTIVITY).getTranslation().getZ(), 1e-4f);
    perception.destroy();
  }

  private static Continuation<ComparableTimeMark> noopContinuation() {
    return new Continuation<ComparableTimeMark>() {
      @Override
      public CoroutineContext getContext() {
        return EmptyCoroutineContext.INSTANCE;
      }

      @Override
      public void resumeWith(Object o) {}
    };
  }

  private static PluginEnvironment env(String formFactor) {
    return new PluginEnvironment() {
      @Override
      public String imageProfile() {
        return "google_apis_playstore";
      }

      @Override
      public int apiLevel() {
        return 36;
      }

      @Override
      public boolean supports(SimulatorCapability capability) {
        return false;
      }

      @Override
      public String property(String key) {
        return XrPlugin.FORM_FACTOR.equals(key) ? formFactor : null;
      }
    };
  }
}
