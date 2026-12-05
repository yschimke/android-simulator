package ee.schimke.composeai.simulator.xr;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import androidx.xr.runtime.internal.JxrRuntime;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Dynamic {@link Proxy} implementations of Jetpack XR 1.x's {@code SceneRuntime}, {@code
 * RenderingRuntime}, and {@code PerceptionRuntime} backed by {@link XrCore}.
 *
 * <p>Every Jetpack XR runtime contract ({@code SceneRuntime}, {@code ActivitySpace}, {@code
 * PanelEntity}, {@code AnchorEntity}, {@code SpatialEnvironment}, {@code RenderingRuntime}, {@code
 * PerceptionRuntime}, {@code PerceptionManager}, {@code ArDevice}, {@code Plane}, {@code Anchor})
 * is a Java interface. Proxying against the caller's {@link ClassLoader} means {@code
 * :simulator-xr} ships zero third-party XR jars in {@code lib-simulator/} and adapts cleanly across
 * Jetpack XR 1.0.x minor/RC releases.
 */
final class XrRuntimeProxies {

  private static final long PERCEPTION_IDLE_POLL_MS = 50L;

  private static volatile ScheduledExecutorService fallbackScheduler;

  private XrRuntimeProxies() {}

  // ---------------------------------------------------------------------------------------------
  // SceneRuntime

  static JxrRuntime createSceneRuntime(XrCore core, Activity activity, ClassLoader loader) {
    core.attachSession(activity);
    Class<?> sceneRuntimeClass = load(loader, "androidx.xr.scenecore.runtime.SceneRuntime");
    SceneRuntimeHandler handler = new SceneRuntimeHandler(core, activity, loader);
    return (JxrRuntime) Proxy.newProxyInstance(loader, new Class<?>[] {sceneRuntimeClass}, handler);
  }

  private static final class SceneRuntimeHandler implements InvocationHandler, XrCore.StateListener {
    private final XrCore core;
    private final Activity activity;
    private final ClassLoader loader;
    private volatile Object config;
    private volatile Object keyEntity;
    private volatile Object spatialModeChangeListener;

    private final Map<Object, Executor> capabilityListeners = new ConcurrentHashMap<>();
    private final Map<Object, Executor> perceivedResListeners = new ConcurrentHashMap<>();
    private final Map<Object, Executor> boundaryConsentListeners = new ConcurrentHashMap<>();
    private final List<Object> boundsListeners = new CopyOnWriteArrayList<>();
    private final Map<Object, Executor> passthroughListeners = new ConcurrentHashMap<>();
    private final Map<Object, Executor> envListeners = new ConcurrentHashMap<>();
    private final Map<Object, XrCore.EntityRecord> proxyToRecord = new ConcurrentHashMap<>();

    private final Object activitySpaceProxy;
    private final Object mainPanelProxy;
    private final Object perceptionSpacePoseProxy;
    private final Object spatialEnvironmentProxy;
    private final Object soundPoolProxy;
    private final Object audioTrackProxy;
    private final Object mediaPlayerProxy;

    private volatile Object preferredSpatialEnvironment;
    private volatile float preferredPassthroughOpacity = Float.NaN;

    SceneRuntimeHandler(XrCore core, Activity activity, ClassLoader loader) {
      this.core = core;
      this.activity = activity;
      this.loader = loader;
      this.config = defaultConfig(loader);
      this.activitySpaceProxy = createActivitySpaceProxy();
      this.mainPanelProxy = wrapEntity(core.mainPanel(), "androidx.xr.scenecore.runtime.PanelEntity");
      this.perceptionSpacePoseProxy =
          createScenePoseProxy(null, "androidx.xr.scenecore.runtime.PerceptionSpaceScenePose");
      this.spatialEnvironmentProxy = createSpatialEnvironmentProxy();
      this.soundPoolProxy = stubProxy(loader, "androidx.xr.scenecore.runtime.SoundPoolExtensionsWrapper");
      this.audioTrackProxy = stubProxy(loader, "androidx.xr.scenecore.runtime.AudioTrackExtensionsWrapper");
      this.mediaPlayerProxy = stubProxy(loader, "androidx.xr.scenecore.runtime.MediaPlayerExtensionsWrapper");
      core.addListener(this);
    }

    @Override
    public void onSpaceChanged(boolean fullSpace) {
      Object caps = newSpatialCapabilities(loader, core.spatialCapabilitiesMask());
      for (Map.Entry<Object, Executor> e : capabilityListeners.entrySet()) {
        runOn(e.getValue(), () -> acceptConsumer(e.getKey(), caps));
      }
      Object bounds = activitySpaceBounds();
      for (Object listener : boundsListeners) {
        invokeQuietly(listener, "onBoundsChanged", bounds);
      }
      Object modeListener = spatialModeChangeListener;
      if (modeListener != null) {
        invokeQuietly(
            modeListener,
            "onSpatialModeChanged",
            toXrPose(loader, XrMath.Pose3d.IDENTITY),
            toXrVec3(loader, XrMath.Vec3.ONE));
      }
    }

    @Override
    public void onPassthroughChanged(float opacity) {
      for (Map.Entry<Object, Executor> e : passthroughListeners.entrySet()) {
        runOn(e.getValue(), () -> acceptConsumer(e.getKey(), opacity));
      }
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      String name = method.getName();
      if (isObjectMethod(name, args)) return handleObjectMethod(proxy, name, args, "SimulatorSceneRuntime");
      switch (name) {
        case "getConfig":
          return config;
        case "configure":
          if (args != null && args.length > 0 && args[0] != null) config = args[0];
          return null;
        case "initialize":
        case "resume":
        case "pause":
        case "setPreferredAspectRatio":
        case "enablePanelDepthTest":
        case "clearSpatialVisibilityChangedListener":
          return null;
        case "update":
          return null;
        case "getSessionPointer":
          return null;
        case "destroy":
          core.removeListener(this);
          core.detachSession();
          return null;
        case "getSpatialCapabilities":
          return newSpatialCapabilities(loader, core.spatialCapabilitiesMask());
        case "getActivitySpace":
          return activitySpaceProxy;
        case "getPerceptionSpaceActivityPose":
          return perceptionSpacePoseProxy;
        case "getMainPanelEntity":
          return mainPanelProxy;
        case "getKeyEntity":
          return keyEntity;
        case "setKeyEntity":
          keyEntity = args != null && args.length > 0 ? args[0] : null;
          return null;
        case "getSpatialEnvironment":
          return spatialEnvironmentProxy;
        case "getSpatialModeChangeListener":
          return spatialModeChangeListener;
        case "setSpatialModeChangeListener":
          spatialModeChangeListener = args != null && args.length > 0 ? args[0] : null;
          return null;
        case "getSoundPoolExtensionsWrapper":
          return soundPoolProxy;
        case "getAudioTrackExtensionsWrapper":
          return audioTrackProxy;
        case "getMediaPlayerExtensionsWrapper":
          return mediaPlayerProxy;
        case "isBoundaryConsentGranted":
          return true;
        case "getVirtualPixelDensity":
          return core.virtualPixelDensity();
        case "getScenePoseFromPerceptionPose":
          return createScenePoseProxy(
              args != null && args.length > 0 ? fromXrPose(args[0]) : XrMath.Pose3d.IDENTITY,
              "androidx.xr.scenecore.runtime.ScenePose");
        case "requestFullSpaceMode":
          core.requestFullSpaceMode();
          return null;
        case "requestHomeSpaceMode":
          core.requestHomeSpaceMode();
          return null;
        case "setFullSpaceMode":
        case "setFullSpaceModeWithEnvironmentInherited":
          return args != null && args.length > 0 ? args[0] : new Bundle();
        case "addSpatialCapabilitiesChangedListener":
          if (args != null && args.length == 2 && args[1] != null) {
            capabilityListeners.put(args[1], (Executor) args[0]);
          }
          return null;
        case "removeSpatialCapabilitiesChangedListener":
          if (args != null && args.length == 1 && args[0] != null) {
            capabilityListeners.remove(args[0]);
          }
          return null;
        case "setSpatialVisibilityChangedListener":
          if (args != null && args.length == 2 && args[1] != null) {
            Object vis = newInstance(loader, "androidx.xr.scenecore.runtime.SpatialVisibility", 3);
            runOn((Executor) args[0], () -> acceptConsumer(args[1], vis));
          }
          return null;
        case "addPerceivedResolutionChangedListener":
          if (args != null && args.length == 2 && args[1] != null) {
            perceivedResListeners.put(args[1], (Executor) args[0]);
          }
          return null;
        case "removePerceivedResolutionChangedListener":
          if (args != null && args.length == 1 && args[0] != null) {
            perceivedResListeners.remove(args[0]);
          }
          return null;
        case "addOnBoundaryConsentChangedListener":
          if (args != null && args.length == 2 && args[1] != null) {
            boundaryConsentListeners.put(args[1], (Executor) args[0]);
            runOn((Executor) args[0], () -> acceptConsumer(args[1], Boolean.TRUE));
          }
          return null;
        case "removeOnBoundaryConsentChangedListener":
          if (args != null && args.length == 1 && args[0] != null) {
            boundaryConsentListeners.remove(args[0]);
          }
          return null;
        case "createPanelEntity":
          return handleCreatePanelEntity(args);
        case "createEntity":
          return handleCreateEntity(args);
        case "createAnchorEntity":
          return wrapAnchorEntity(core.createAnchorEntity());
        case "createActivityPanelEntity":
          return handleCreateActivityPanelEntity(args);
        case "createSubspaceNodeEntity":
          return handleCreateSubspaceNodeEntity(args);
        default:
          return defaultReturnValue(loader, method.getReturnType());
      }
    }

    private Object handleCreatePanelEntity(Object[] args) {
      // createPanelEntity(Context, Pose, View, Dimensions|PixelDimensions, String, Entity)
      Context ctx = (Context) args[0];
      XrMath.Pose3d pose = fromXrPose(args[1]);
      View view = (View) args[2];
      Object sizeObj = args[3];
      String name = (String) args[4];
      XrCore.EntityRecord parent = resolveRecord(args[5]);

      int pxW = 0;
      int pxH = 0;
      float mW = 0f;
      float mH = 0f;
      if (sizeObj != null) {
        String cls = sizeObj.getClass().getName();
        if (cls.endsWith("PixelDimensions")) {
          pxW = readIntField(sizeObj, "width", 1024);
          pxH = readIntField(sizeObj, "height", 640);
        } else {
          mW = readFloatField(sizeObj, "width", 0.5f);
          mH = readFloatField(sizeObj, "height", 0.4f);
        }
      }
      XrCore.EntityRecord record =
          core.createPanelEntity(ctx, pose, view, pxW, pxH, mW, mH, name, parent);
      return wrapEntity(record, "androidx.xr.scenecore.runtime.PanelEntity");
    }

    private Object handleCreateEntity(Object[] args) {
      XrMath.Pose3d pose = args.length > 0 ? fromXrPose(args[0]) : XrMath.Pose3d.IDENTITY;
      String name = args.length > 1 ? (String) args[1] : "entity";
      XrCore.EntityRecord parent = args.length > 2 ? resolveRecord(args[2]) : null;
      XrCore.EntityRecord record = core.createEntity(name, pose, parent);
      return wrapEntity(record, "androidx.xr.scenecore.runtime.Entity");
    }

    private Object handleCreateActivityPanelEntity(Object[] args) {
      XrMath.Pose3d pose = fromXrPose(args[0]);
      Object pix = args[1];
      String name = (String) args[2];
      XrCore.EntityRecord parent = resolveRecord(args[4]);
      int pxW = readIntField(pix, "width", 1024);
      int pxH = readIntField(pix, "height", 640);
      XrCore.EntityRecord record =
          core.createPanelEntity(activity, pose, null, pxW, pxH, 0f, 0f, name, parent);
      return wrapEntity(record, "androidx.xr.scenecore.runtime.ActivityPanelEntity");
    }

    private Object handleCreateSubspaceNodeEntity(Object[] args) {
      XrCore.EntityRecord record = core.createEntity("subspace-node", XrMath.Pose3d.IDENTITY, null);
      if (args != null && args.length > 1 && args[1] != null) {
        record.widthMeters = readFloatField(args[1], "width", 1f);
        record.heightMeters = readFloatField(args[1], "height", 1f);
      }
      return wrapEntity(record, "androidx.xr.scenecore.runtime.SubspaceNodeEntity");
    }

    private XrCore.EntityRecord resolveRecord(Object entityProxy) {
      if (entityProxy == null) return core.activitySpace();
      XrCore.EntityRecord rec = proxyToRecord.get(entityProxy);
      return rec != null ? rec : core.activitySpace();
    }

    private Object activitySpaceBounds() {
      if (core.isFullSpace()) {
        return newDimensions(
            loader, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY);
      }
      return newDimensions(loader, 1f, 1f, 1f);
    }

    private Object createActivitySpaceProxy() {
      Class<?> iface = load(loader, "androidx.xr.scenecore.runtime.ActivitySpace");
      XrCore.EntityRecord rec = core.activitySpace();
      Object proxy =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {iface},
              (p, method, args) -> {
                String name = method.getName();
                if (isObjectMethod(name, args)) {
                  return handleObjectMethod(p, name, args, "SimulatorActivitySpace");
                }
                switch (name) {
                  case "getBounds":
                    return activitySpaceBounds();
                  case "addOnBoundsChangedListener":
                    if (args != null && args.length == 1 && args[0] != null) {
                      boundsListeners.add(args[0]);
                    }
                    return null;
                  case "removeOnBoundsChangedListener":
                    if (args != null && args.length == 1 && args[0] != null) {
                      boundsListeners.remove(args[0]);
                    }
                    return null;
                  case "getRecommendedContentBoxInFullSpace":
                    return recommendedContentBox(loader);
                  case "hitTestRelativeToActivityPose":
                    return sceneHitTest(
                        core,
                        loader,
                        XrMath.Pose3d.IDENTITY,
                        fromXrVec3(args[0]),
                        fromXrVec3(args[1]));
                  case "setOnOriginChangedListener":
                    return null;
                  case "getPoseInPlatformReferenceSpace":
                    return toXrPose(loader, XrMath.Pose3d.IDENTITY);
                  default:
                    return handleEntityMethod(rec, p, method, args);
                }
              });
      proxyToRecord.put(proxy, rec);
      return proxy;
    }

    private Object wrapAnchorEntity(XrCore.EntityRecord rec) {
      Class<?> iface = load(loader, "androidx.xr.scenecore.runtime.AnchorEntity");
      AtomicReference<Object> stateListener = new AtomicReference<>();
      Object proxy =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {iface},
              (p, method, args) -> {
                String name = method.getName();
                if (isObjectMethod(name, args)) {
                  return handleObjectMethod(p, name, args, "SimulatorAnchorEntity:" + rec.id);
                }
                switch (name) {
                  case "getState":
                    return rec.anchorState;
                  case "setOnStateChangedListener":
                    Object listener = args != null && args.length > 0 ? args[0] : null;
                    stateListener.set(listener);
                    if (listener != null && rec.anchorState == 1) {
                      invokeQuietly(listener, "onStateChanged", 1);
                    }
                    return null;
                  case "setAnchor":
                    if (args != null && args.length > 0 && args[0] != null) {
                      XrCore.AnchorRecord bound = extractAnchorRecord(args[0]);
                      if (bound != null) {
                        rec.boundAnchor = bound;
                        rec.localPose = bound.pose;
                      } else {
                        XrMath.Pose3d pose = extractPoseFromHighLevelAnchor(args[0]);
                        if (pose != null) rec.localPose = pose;
                      }
                      rec.anchorState = 1; // AnchorEntity.State.ANCHORED
                      Object l = stateListener.get();
                      if (l != null) invokeQuietly(l, "onStateChanged", 1);
                      return true;
                    }
                    return false;
                  case "setOnOriginChangedListener":
                    return null;
                  case "getPoseInPlatformReferenceSpace":
                    return toXrPose(loader, rec.worldPose());
                  default:
                    return handleEntityMethod(rec, p, method, args);
                }
              });
      proxyToRecord.put(proxy, rec);
      return proxy;
    }

    private Object wrapEntity(XrCore.EntityRecord rec, String interfaceName) {
      Class<?> iface = load(loader, interfaceName);
      Object proxy =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {iface},
              (p, method, args) -> {
                String name = method.getName();
                if (isObjectMethod(name, args)) {
                  return handleObjectMethod(p, name, args, interfaceName + ":" + rec.name);
                }
                return handleEntityMethod(rec, p, method, args);
              });
      proxyToRecord.put(proxy, rec);
      return proxy;
    }

    private Object handleEntityMethod(
        XrCore.EntityRecord rec, Object proxy, Method method, Object[] args) {
      String name = method.getName();
      switch (name) {
        case "getParent":
          return findProxyFor(rec.parent);
        case "setParent":
          rec.setParent(args != null && args.length > 0 ? resolveRecord(args[0]) : null);
          core.syncPanelVisibility();
          core.markProjectionDirty();
          return null;
        case "getChildren":
          {
            List<Object> out = new ArrayList<>();
            for (XrCore.EntityRecord child : rec.children) {
              Object cp = findProxyFor(child);
              if (cp != null) out.add(cp);
            }
            return out;
          }
        case "addChild":
          if (args != null && args.length > 0 && args[0] != null) {
            XrCore.EntityRecord child = proxyToRecord.get(args[0]);
            if (child != null) {
              child.setParent(rec);
              core.syncPanelVisibility();
              core.markProjectionDirty();
            }
          }
          return null;
        case "addChildren":
          if (args != null && args.length > 0 && args[0] instanceof Iterable<?>) {
            for (Object item : (Iterable<?>) args[0]) {
              XrCore.EntityRecord child = proxyToRecord.get(item);
              if (child != null) child.setParent(rec);
            }
            core.syncPanelVisibility();
            core.markProjectionDirty();
          }
          return null;
        case "getContentDescription":
          return rec.contentDescription;
        case "setContentDescription":
          rec.contentDescription =
              args != null && args.length > 0 && args[0] != null ? (CharSequence) args[0] : "";
          return null;
        case "setHidden":
          if (args != null && args.length > 0 && args[0] instanceof Boolean) {
            rec.hidden = (Boolean) args[0];
            core.syncPanelVisibility();
            core.markProjectionDirty();
          }
          return null;
        case "isHidden":
          boolean includeParents = args == null || args.length == 0 || Boolean.TRUE.equals(args[0]);
          return includeParents ? rec.isEffectivelyHidden() : rec.hidden;
        case "getPose":
          {
            int space = args != null && args.length > 0 ? ((Number) args[0]).intValue() : 0;
            XrMath.Pose3d pose = space == 0 ? rec.localPose : rec.worldPose();
            return toXrPose(loader, pose);
          }
        case "setPose":
          {
            XrMath.Pose3d pose = fromXrPose(args[0]);
            int space = args.length > 1 ? ((Number) args[1]).intValue() : 0;
            if (space == 0 || rec.parent == null) {
              rec.localPose = pose;
            } else {
              XrMath.Pose3d inParent = rec.parent.worldPose().inverse().compose(pose);
              XrMath.Vec3 ps = rec.parent.worldScale();
              XrMath.Vec3 unscaledPos =
                  new XrMath.Vec3(
                      Math.abs(ps.x) > 1e-6f ? inParent.pos.x / ps.x : inParent.pos.x,
                      Math.abs(ps.y) > 1e-6f ? inParent.pos.y / ps.y : inParent.pos.y,
                      Math.abs(ps.z) > 1e-6f ? inParent.pos.z / ps.z : inParent.pos.z);
              rec.localPose = new XrMath.Pose3d(unscaledPos, inParent.rot);
            }
            core.markProjectionDirty();
            return null;
          }
        case "getScale":
          {
            int space = args != null && args.length > 0 ? ((Number) args[0]).intValue() : 0;
            XrMath.Vec3 scale = space == 0 ? rec.localScale : rec.worldScale();
            return toXrVec3(loader, scale);
          }
        case "setScale":
          if (args != null && args.length > 0 && args[0] != null) {
            rec.localScale = fromXrVec3(args[0]);
            core.markProjectionDirty();
          }
          return null;
        case "getAlpha":
          {
            int space = args != null && args.length > 0 ? ((Number) args[0]).intValue() : 0;
            return space == 0 ? rec.localAlpha : rec.effectiveAlpha();
          }
        case "setAlpha":
          if (args != null && args.length > 0 && args[0] instanceof Number) {
            rec.localAlpha = ((Number) args[0]).floatValue();
            core.markProjectionDirty();
          }
          return null;
        case "dispose":
          core.disposeEntity(rec);
          return null;
        case "addComponent":
          if (args != null && args.length > 0 && args[0] != null) {
            rec.components.add(args[0]);
            invokeQuietly(args[0], "onAttach", proxy);
            return true;
          }
          return false;
        case "removeComponent":
          if (args != null && args.length > 0 && args[0] != null) {
            rec.components.remove(args[0]);
            invokeQuietly(args[0], "onDetach", proxy);
          }
          return null;
        case "removeAllComponents":
          for (Object c : rec.components) invokeQuietly(c, "onDetach", proxy);
          rec.components.clear();
          return null;
        case "getComponents":
          return new ArrayList<>(rec.components);
        case "getComponentsOfType":
          {
            List<Object> matched = new ArrayList<>();
            if (args != null && args.length > 0 && args[0] instanceof Class<?>) {
              Class<?> want = (Class<?>) args[0];
              for (Object c : rec.components) {
                if (want.isInstance(c)) matched.add(c);
              }
            }
            return matched;
          }
        case "addInputEventListener":
        case "removeInputEventListener":
          return null;
        // ScenePose methods
        case "getActivitySpacePose":
          return toXrPose(loader, rec.worldPose());
        case "getActivitySpaceScale":
        case "getWorldSpaceScale":
          return toXrVec3(loader, rec.worldScale());
        case "transformPoseTo":
          return transformPose(loader, rec.worldPose(), fromXrPose(args[0]), args[1]);
        case "transformPositionTo":
          return transformPosition(loader, rec.worldPose(), fromXrVec3(args[0]), args[1]);
        case "transformVectorTo":
        case "transformDirectionTo":
          return transformVector(loader, rec.worldPose(), fromXrVec3(args[0]), args[1]);
        case "hitTest":
          return sceneHitTest(
              core, loader, rec.worldPose(), fromXrVec3(args[0]), fromXrVec3(args[1]));
        // PanelEntity methods
        case "getSizeInPixels":
          return newPixelDimensions(loader, rec.widthPx, rec.heightPx);
        case "setSizeInPixels":
          if (args != null && args.length > 0 && args[0] != null) {
            core.updatePanelSizePixels(
                rec, readIntField(args[0], "width", rec.widthPx), readIntField(args[0], "height", rec.heightPx));
          }
          return null;
        case "getSize":
          return newDimensions(loader, rec.widthMeters, rec.heightMeters, 0f);
        case "setSize":
          if (args != null && args.length > 0 && args[0] != null) {
            core.updatePanelSizeMeters(
                rec,
                readFloatField(args[0], "width", rec.widthMeters),
                readFloatField(args[0], "height", rec.heightMeters));
          }
          return null;
        case "getCornerRadius":
          return rec.cornerRadiusMeters;
        case "setCornerRadius":
          if (args != null && args.length > 0 && args[0] instanceof Number) {
            rec.cornerRadiusMeters = Math.max(0f, ((Number) args[0]).floatValue());
          }
          return null;
        case "getPerceivedResolution":
          return newInstance(
              loader,
              "androidx.xr.scenecore.runtime.PerceivedResolutionResult$Success",
              newPixelDimensions(loader, rec.widthPx, rec.heightPx));
        case "transformPixelCoordinatesToLocalPosition":
          {
            float px = readFloatGetter(args[0], "getX", 0f);
            float py = readFloatGetter(args[0], "getY", 0f);
            float lx = rec.widthPx > 0 ? ((px / rec.widthPx) - 0.5f) * rec.widthMeters : 0f;
            float ly = rec.heightPx > 0 ? (0.5f - (py / rec.heightPx)) * rec.heightMeters : 0f;
            return toXrVec3(loader, new XrMath.Vec3(lx, ly, 0f));
          }
        case "transformNormalizedCoordinatesToLocalPosition":
          {
            float nx = readFloatGetter(args[0], "getX", 0f);
            float ny = readFloatGetter(args[0], "getY", 0f);
            return toXrVec3(
                loader,
                new XrMath.Vec3(nx * rec.widthMeters * 0.5f, ny * rec.heightMeters * 0.5f, 0f));
          }
        // SubspaceNodeEntity / ActivityPanelEntity extras
        case "launchActivity":
        case "moveActivity":
        case "setPerceivedResolution":
          return null;
        default:
          return defaultReturnValue(loader, method.getReturnType());
      }
    }

    private Object findProxyFor(XrCore.EntityRecord target) {
      if (target == null) return null;
      for (Map.Entry<Object, XrCore.EntityRecord> e : proxyToRecord.entrySet()) {
        if (e.getValue() == target) return e.getKey();
      }
      return null;
    }

    private Object createScenePoseProxy(XrMath.Pose3d fixedPose, String interfaceName) {
      XrMath.Pose3d pose = fixedPose != null ? fixedPose : XrMath.Pose3d.IDENTITY;
      Class<?> iface = load(loader, interfaceName);
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            if (isObjectMethod(name, args)) return handleObjectMethod(p, name, args, interfaceName);
            switch (name) {
              case "getActivitySpacePose":
                return toXrPose(loader, pose);
              case "getActivitySpaceScale":
              case "getWorldSpaceScale":
                return toXrVec3(loader, XrMath.Vec3.ONE);
              case "transformPoseTo":
                return transformPose(loader, pose, fromXrPose(args[0]), args[1]);
              case "transformPositionTo":
                return transformPosition(loader, pose, fromXrVec3(args[0]), args[1]);
              case "transformVectorTo":
              case "transformDirectionTo":
                return transformVector(loader, pose, fromXrVec3(args[0]), args[1]);
              case "hitTest":
                return sceneHitTest(core, loader, pose, fromXrVec3(args[0]), fromXrVec3(args[1]));
              default:
                return defaultReturnValue(loader, method.getReturnType());
            }
          });
    }

    private Object createSpatialEnvironmentProxy() {
      Class<?> iface = load(loader, "androidx.xr.scenecore.runtime.SpatialEnvironment");
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            if (isObjectMethod(name, args)) {
              return handleObjectMethod(p, name, args, "SimulatorSpatialEnvironment");
            }
            switch (name) {
              case "getCurrentPassthroughOpacity":
                return core.passthroughOpacity();
              case "getPreferredPassthroughOpacity":
                return preferredPassthroughOpacity;
              case "setPreferredPassthroughOpacity":
                {
                  float v = ((Number) args[0]).floatValue();
                  preferredPassthroughOpacity = v;
                  if (Float.isNaN(v) || v < 0f) core.setPassthroughOpacity(1.0f);
                  else core.setPassthroughOpacity(v);
                  return null;
                }
              case "getPreferredSpatialEnvironment":
                return preferredSpatialEnvironment;
              case "setPreferredSpatialEnvironment":
                preferredSpatialEnvironment = args != null && args.length > 0 ? args[0] : null;
                boolean active = preferredSpatialEnvironment != null;
                for (Map.Entry<Object, Executor> e : envListeners.entrySet()) {
                  runOn(e.getValue(), () -> acceptConsumer(e.getKey(), active));
                }
                return null;
              case "isPreferredSpatialEnvironmentActive":
                return preferredSpatialEnvironment != null;
              case "addOnPassthroughOpacityChangedListener":
                if (args != null && args.length == 2 && args[1] != null) {
                  passthroughListeners.put(args[1], (Executor) args[0]);
                }
                return null;
              case "removeOnPassthroughOpacityChangedListener":
                if (args != null && args.length == 1 && args[0] != null) {
                  passthroughListeners.remove(args[0]);
                }
                return null;
              case "addOnSpatialEnvironmentChangedListener":
                if (args != null && args.length == 2 && args[1] != null) {
                  envListeners.put(args[1], (Executor) args[0]);
                }
                return null;
              case "removeOnSpatialEnvironmentChangedListener":
                if (args != null && args.length == 1 && args[0] != null) {
                  envListeners.remove(args[0]);
                }
                return null;
              default:
                return defaultReturnValue(loader, method.getReturnType());
            }
          });
    }
  }

  // ---------------------------------------------------------------------------------------------
  // RenderingRuntime

  static JxrRuntime createRenderingRuntime(ClassLoader loader) {
    Class<?> iface = load(loader, "androidx.xr.scenecore.runtime.RenderingRuntime");
    AtomicReference<Object> config = new AtomicReference<>(defaultConfig(loader));
    return (JxrRuntime)
        Proxy.newProxyInstance(
            loader,
            new Class<?>[] {iface},
            (p, method, args) -> {
              String name = method.getName();
              if (isObjectMethod(name, args)) {
                return handleObjectMethod(p, name, args, "SimulatorRenderingRuntime");
              }
              switch (name) {
                case "getConfig":
                  return config.get();
                case "configure":
                  if (args != null && args.length > 0 && args[0] != null) config.set(args[0]);
                  return null;
                case "initialize":
                case "resume":
                case "pause":
                case "destroy":
                case "update":
                case "getSessionPointer":
                  return null;
                case "getCustomMeshBoundingBox":
                  return recommendedContentBox(loader);
                default:
                  return defaultReturnValue(loader, method.getReturnType());
              }
            });
  }

  // ---------------------------------------------------------------------------------------------
  // PerceptionRuntime & PerceptionManager (ARCore)

  static JxrRuntime createPerceptionRuntime(XrCore core, ClassLoader loader) {
    Class<?> iface = load(loader, "androidx.xr.arcore.runtime.PerceptionRuntime");
    PerceptionRuntimeHandler handler = new PerceptionRuntimeHandler(core, loader);
    return (JxrRuntime) Proxy.newProxyInstance(loader, new Class<?>[] {iface}, handler);
  }

  private static final class PerceptionRuntimeHandler
      implements InvocationHandler, XrCore.StateListener {
    private final XrCore core;
    private final ClassLoader loader;
    private final Object perceptionManagerProxy;
    private volatile Object config;
    private volatile boolean active = true;
    private final AtomicBoolean dirty = new AtomicBoolean(true);
    private final Object waitLock = new Object();
    private Object pendingContinuation;
    private Runnable pendingCancel;

    PerceptionRuntimeHandler(XrCore core, ClassLoader loader) {
      this.core = core;
      this.loader = loader;
      this.config = defaultConfig(loader);
      this.perceptionManagerProxy = createPerceptionManagerProxy();
      core.addListener(this);
    }

    @Override
    public void onSpaceChanged(boolean fullSpace) {
      wakeUpdate(false);
    }

    @Override
    public void onPerceptionChanged() {
      wakeUpdate(false);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      String name = method.getName();
      if (isObjectMethod(name, args)) {
        return handleObjectMethod(proxy, name, args, "SimulatorPerceptionRuntime");
      }
      switch (name) {
        case "getConfig":
          return config;
        case "configure":
          if (args != null && args.length > 0 && args[0] != null) config = args[0];
          wakeUpdate(false);
          return null;
        case "initialize":
          return null;
        case "resume":
          active = true;
          dirty.set(true);
          return null;
        case "pause":
          active = false;
          wakeUpdate(true);
          return null;
        case "destroy":
          active = false;
          core.removeListener(this);
          wakeUpdate(true);
          return null;
        case "getSessionPointer":
          return null;
        case "getPerceptionManager":
          return perceptionManagerProxy;
        case "update":
          return handleUpdate(args != null && args.length > 0 ? args[0] : null);
        default:
          return defaultReturnValue(loader, method.getReturnType());
      }
    }

    /**
     * Non-blocking, non-spinning {@code suspend fun update(): ComparableTimeMark?}.
     *
     * <p>Returns immediately on the first tick after resume or any state change so {@code Session}
     * updates {@code CoreState} on the first frame; otherwise suspends cleanly for {@link
     * #PERCEPTION_IDLE_POLL_MS} so {@code Session.updateLoop} neither deadlocks holding {@code
     * configurationMutex} nor spins the main thread.
     */
    private Object handleUpdate(Object continuation) {
      if (!active) return null;
      if (dirty.compareAndSet(true, false)) {
        return currentTimeMark(loader);
      }
      if (continuation == null) {
        return currentTimeMark(loader);
      }
      Object suspended = coroutineSuspended(loader);
      if (suspended == null) {
        return currentTimeMark(loader);
      }
      synchronized (waitLock) {
        if (!active) return null;
        if (dirty.compareAndSet(true, false)) {
          return currentTimeMark(loader);
        }
        pendingContinuation = continuation;
        pendingCancel = scheduleDelayed(() -> resumePending(false), PERCEPTION_IDLE_POLL_MS);
      }
      return suspended;
    }

    private void wakeUpdate(boolean stopping) {
      dirty.set(!stopping);
      resumePending(stopping);
    }

    private void resumePending(boolean stopping) {
      Object cont;
      Runnable cancel;
      synchronized (waitLock) {
        cont = pendingContinuation;
        cancel = pendingCancel;
        pendingContinuation = null;
        pendingCancel = null;
      }
      if (cancel != null) cancel.run();
      if (cont != null) {
        Object result = stopping || !active ? null : currentTimeMark(loader);
        invokeQuietly(cont, "resumeWith", result);
      }
    }

    private Object createPerceptionManagerProxy() {
      Object arDeviceProxy = createArDeviceProxy();
      Object leftEyeViewpoint = createRenderViewpointProxy(-0.032f);
      Object rightEyeViewpoint = createRenderViewpointProxy(0.032f);
      Object monoViewpoint = createRenderViewpointProxy(0f);
      Object geospatialProxy = createGeospatialProxy();

      List<androidx.xr.arcore.runtime.Trackable> planeProxies = new ArrayList<>();
      for (XrCore.PlaneRecord plane : core.planes()) {
        planeProxies.add((androidx.xr.arcore.runtime.Trackable) createPlaneProxy(plane));
      }

      return new SimulatorPerceptionManager(
          core,
          loader,
          (androidx.xr.arcore.runtime.ArDevice) arDeviceProxy,
          (androidx.xr.arcore.runtime.RenderViewpoint) leftEyeViewpoint,
          (androidx.xr.arcore.runtime.RenderViewpoint) rightEyeViewpoint,
          (androidx.xr.arcore.runtime.RenderViewpoint) monoViewpoint,
          (androidx.xr.arcore.runtime.Geospatial) geospatialProxy,
          planeProxies);
    }

    private Object createGeospatialProxy() {
      Class<?> iface = load(loader, "androidx.xr.arcore.runtime.Geospatial");
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            if (isObjectMethod(name, args)) {
              return handleObjectMethod(p, name, args, "SimulatorGeospatial");
            }
            if ("getState".equals(name)) {
              return readStaticField(
                  loader, "androidx.xr.arcore.runtime.Geospatial$State", "NOT_RUNNING");
            }
            if ("getGeospatialPose".equals(name)) {
              return newInstance(loader, "androidx.xr.runtime.math.GeospatialPose");
            }
            if ("createPoseFromGeospatialPose".equals(name)) {
              return toXrPose(loader, XrMath.Pose3d.IDENTITY);
            }
            return defaultReturnValue(loader, method.getReturnType());
          });
    }

    private Object createArDeviceProxy() {
      Class<?> iface = load(loader, "androidx.xr.arcore.runtime.ArDevice");
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            if (isObjectMethod(name, args)) return handleObjectMethod(p, name, args, "SimulatorArDevice");
            if ("getDevicePose".equals(name)) return toXrPose(loader, core.headPose());
            if ("getTrackingState".equals(name)) return trackingState(loader, "TRACKING");
            return defaultReturnValue(loader, method.getReturnType());
          });
    }

    private Object createRenderViewpointProxy(float eyeOffsetX) {
      Class<?> iface = load(loader, "androidx.xr.arcore.runtime.RenderViewpoint");
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            if (isObjectMethod(name, args)) {
              return handleObjectMethod(p, name, args, "SimulatorRenderViewpoint");
            }
            if ("getPose".equals(name)) {
              XrMath.Pose3d eyePose =
                  core.headPose()
                      .compose(
                          new XrMath.Pose3d(
                              new XrMath.Vec3(eyeOffsetX, 0f, 0f), XrMath.Quat.IDENTITY));
              return toXrPose(loader, eyePose);
            }
            if ("getFieldOfView".equals(name)) {
              return newInstance(
                  loader, "androidx.xr.runtime.math.FieldOfView", -0.78f, 0.78f, 0.52f, -0.52f);
            }
            return defaultReturnValue(loader, method.getReturnType());
          });
    }

    private Object createPlaneProxy(XrCore.PlaneRecord plane) {
      Class<?> iface = load(loader, "androidx.xr.arcore.runtime.Plane");
      float hx = plane.extentX * 0.5f;
      float hz = plane.extentZ * 0.5f;
      List<Object> vertices = new ArrayList<>(4);
      vertices.add(newVector2(loader, -hx, -hz));
      vertices.add(newVector2(loader, hx, -hz));
      vertices.add(newVector2(loader, hx, hz));
      vertices.add(newVector2(loader, -hx, hz));

      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            if (isObjectMethod(name, args)) {
              return handleObjectMethod(p, name, args, "SimulatorPlane:" + plane.id);
            }
            switch (name) {
              case "getType":
                return readStaticField(loader, "androidx.xr.arcore.runtime.Plane$Type", plane.type);
              case "getLabel":
                return readStaticField(loader, "androidx.xr.arcore.runtime.Plane$Label", plane.label);
              case "getCenterPose":
                return toXrPose(loader, plane.pose);
              case "getExtents":
                return newInstance(
                    loader, "androidx.xr.runtime.math.FloatSize2d", plane.extentX, plane.extentZ);
              case "getSubsumedBy":
                return null;
              case "getVertices":
                return Collections.unmodifiableList(vertices);
              case "getTrackingState":
                return trackingState(loader, "TRACKING");
              case "createAnchor":
                return createAnchorProxy(core, loader, core.createAnchor(fromXrPose(args[0])));
              default:
                return defaultReturnValue(loader, method.getReturnType());
            }
          });
    }
  }

  static Object createAnchorProxy(XrCore core, ClassLoader loader, XrCore.AnchorRecord anchor) {
    Class<?> iface = load(loader, "androidx.xr.arcore.runtime.Anchor");
    return Proxy.newProxyInstance(
        loader,
        new Class<?>[] {iface},
        new AnchorInvocationHandler(core, loader, anchor));
  }

  private static final class AnchorInvocationHandler implements InvocationHandler {
    private final XrCore core;
    private final ClassLoader loader;
    final XrCore.AnchorRecord anchor;

    AnchorInvocationHandler(XrCore core, ClassLoader loader, XrCore.AnchorRecord anchor) {
      this.core = core;
      this.loader = loader;
      this.anchor = anchor;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
      String name = method.getName();
      if (isObjectMethod(name, args)) {
        return handleObjectMethod(proxy, name, args, "SimulatorAnchor:" + anchor.uuid);
      }
      switch (name) {
        case "getPose":
          return toXrPose(loader, anchor.pose);
        case "getTrackingState":
          return trackingState(loader, anchor.detached ? "STOPPED" : "TRACKING");
        case "getPersistenceState":
          return readStaticField(
              loader,
              "androidx.xr.arcore.runtime.Anchor$PersistenceState",
              anchor.persisted ? "PERSISTED" : "NOT_PERSISTED");
        case "getUuid":
          return anchor.uuid;
        case "getAnchorToken":
          return null;
        case "persist":
          core.persistAnchor(anchor);
          return null;
        case "detach":
          core.detachAnchor(anchor);
          return null;
        default:
          return defaultReturnValue(loader, method.getReturnType());
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Reflection & math conversion helpers

  private static XrCore.AnchorRecord extractAnchorRecord(Object maybeHighLevelAnchor) {
    if (maybeHighLevelAnchor == null) return null;
    Object runtimeAnchor = maybeHighLevelAnchor;
    if (!Proxy.isProxyClass(runtimeAnchor.getClass())) {
      for (String getter : new String[] {"getRuntimeAnchor$arcore", "getRuntimeAnchor"}) {
        Object candidate = invokeNoArg(maybeHighLevelAnchor, getter);
        if (candidate != null) {
          runtimeAnchor = candidate;
          break;
        }
      }
    }
    if (Proxy.isProxyClass(runtimeAnchor.getClass())) {
      InvocationHandler ih = Proxy.getInvocationHandler(runtimeAnchor);
      if (ih instanceof AnchorInvocationHandler) {
        return ((AnchorInvocationHandler) ih).anchor;
      }
    }
    return null;
  }

  private static XrMath.Pose3d extractPoseFromHighLevelAnchor(Object arcoreAnchor) {
    Object stateFlow = invokeNoArg(arcoreAnchor, "getState");
    Object state = stateFlow != null ? invokeNoArg(stateFlow, "getValue") : null;
    Object pose = state != null ? invokeNoArg(state, "getPose") : null;
    return pose != null ? fromXrPose(pose) : null;
  }

  private static Object transformPose(
      ClassLoader loader, XrMath.Pose3d srcWorld, XrMath.Pose3d localPose, Object destination) {
    XrMath.Pose3d world = srcWorld.compose(localPose);
    XrMath.Pose3d dstWorld = destinationWorldPose(destination);
    return toXrPose(loader, dstWorld.inverse().compose(world));
  }

  private static Object transformPosition(
      ClassLoader loader, XrMath.Pose3d srcWorld, XrMath.Vec3 localPos, Object destination) {
    XrMath.Vec3 world = srcWorld.transformPoint(localPos);
    XrMath.Pose3d dstWorld = destinationWorldPose(destination);
    return toXrVec3(loader, dstWorld.inverse().transformPoint(world));
  }

  private static Object transformVector(
      ClassLoader loader, XrMath.Pose3d srcWorld, XrMath.Vec3 localVec, Object destination) {
    XrMath.Vec3 world = srcWorld.transformVector(localVec);
    XrMath.Pose3d dstWorld = destinationWorldPose(destination);
    return toXrVec3(loader, dstWorld.inverse().transformVector(world));
  }

  private static XrMath.Pose3d destinationWorldPose(Object destination) {
    if (destination == null) return XrMath.Pose3d.IDENTITY;
    Object pose = invokeNoArg(destination, "getActivitySpacePose");
    return pose != null ? fromXrPose(pose) : XrMath.Pose3d.IDENTITY;
  }

  private static Object sceneHitTest(
      XrCore core,
      ClassLoader loader,
      XrMath.Pose3d frameWorld,
      XrMath.Vec3 localOrigin,
      XrMath.Vec3 localDir) {
    XrMath.Vec3 origin = frameWorld.transformPoint(localOrigin);
    XrMath.Vec3 dir = frameWorld.transformVector(localDir).normalized();
    float bestT = Float.POSITIVE_INFINITY;
    XrCore.PlaneRecord bestPlane = null;
    for (XrCore.PlaneRecord plane : core.planes()) {
      float t = XrMath.intersectRayPlane(origin, dir, plane.pose, plane.extentX, plane.extentZ);
      if (t > 0f && t < bestT) {
        bestT = t;
        bestPlane = plane;
      }
    }
    if (bestPlane == null) {
      return newInstance(
          loader, "androidx.xr.scenecore.runtime.HitTestResult", null, null, 0, Float.POSITIVE_INFINITY);
    }
    XrMath.Vec3 hitPos = origin.add(dir.scale(bestT));
    XrMath.Vec3 normal = bestPlane.pose.transformVector(XrMath.Vec3.UP);
    // HitTestSurfaceType.HIT_TEST_RESULT_SURFACE_TYPE_PLANE = 1
    return newInstance(
        loader,
        "androidx.xr.scenecore.runtime.HitTestResult",
        toXrVec3(loader, hitPos),
        toXrVec3(loader, normal),
        1,
        bestT);
  }

  static XrMath.Pose3d fromXrPose(Object xrPose) {
    if (xrPose == null) return XrMath.Pose3d.IDENTITY;
    Object t = invokeNoArg(xrPose, "getTranslation");
    Object r = invokeNoArg(xrPose, "getRotation");
    return new XrMath.Pose3d(fromXrVec3(t), fromXrQuat(r));
  }

  static XrMath.Vec3 fromXrVec3(Object v) {
    if (v == null) return XrMath.Vec3.ZERO;
    return new XrMath.Vec3(
        readFloatGetter(v, "getX", 0f),
        readFloatGetter(v, "getY", 0f),
        readFloatGetter(v, "getZ", 0f));
  }

  private static XrMath.Quat fromXrQuat(Object q) {
    if (q == null) return XrMath.Quat.IDENTITY;
    return new XrMath.Quat(
        readFloatGetter(q, "getX", 0f),
        readFloatGetter(q, "getY", 0f),
        readFloatGetter(q, "getZ", 0f),
        readFloatGetter(q, "getW", 1f));
  }

  static Object toXrPose(ClassLoader loader, XrMath.Pose3d pose) {
    return newInstance(
        loader,
        "androidx.xr.runtime.math.Pose",
        toXrVec3(loader, pose.pos),
        toXrQuat(loader, pose.rot));
  }

  private static Object toXrVec3(ClassLoader loader, XrMath.Vec3 v) {
    return newInstance(loader, "androidx.xr.runtime.math.Vector3", v.x, v.y, v.z);
  }

  private static Object toXrQuat(ClassLoader loader, XrMath.Quat q) {
    return newInstance(loader, "androidx.xr.runtime.math.Quaternion", q.x, q.y, q.z, q.w);
  }

  private static Object newVector2(ClassLoader loader, float x, float y) {
    return newInstance(loader, "androidx.xr.runtime.math.Vector2", x, y);
  }

  private static Object newDimensions(ClassLoader loader, float w, float h, float d) {
    return newInstance(loader, "androidx.xr.scenecore.runtime.Dimensions", w, h, d);
  }

  private static Object newPixelDimensions(ClassLoader loader, int w, int h) {
    return newInstance(loader, "androidx.xr.scenecore.runtime.PixelDimensions", w, h);
  }

  private static Object newSpatialCapabilities(ClassLoader loader, int mask) {
    return newInstance(loader, "androidx.xr.scenecore.runtime.SpatialCapabilities", mask);
  }

  private static Object defaultConfig(ClassLoader loader) {
    return newInstance(loader, "androidx.xr.runtime.Config");
  }

  private static Object recommendedContentBox(ClassLoader loader) {
    try {
      Class<?> cls = load(loader, "androidx.xr.runtime.math.BoundingBox");
      Class<?> vec3 = load(loader, "androidx.xr.runtime.math.Vector3");
      Method fromMinMax = cls.getMethod("fromMinMax", vec3, vec3);
      return fromMinMax.invoke(
          null,
          toXrVec3(loader, new XrMath.Vec3(-0.865f, -0.805f, -0.25f)),
          toXrVec3(loader, new XrMath.Vec3(0.865f, 0.805f, 0.25f)));
    } catch (Throwable e) {
      return null;
    }
  }

  private static Object trackingState(ClassLoader loader, String fieldName) {
    return readStaticField(loader, "androidx.xr.arcore.runtime.TrackingState", fieldName);
  }

  private static Object currentTimeMark(ClassLoader loader) {
    try {
      Class<?> monotonic = Class.forName("kotlin.time.TimeSource$Monotonic", true, loader);
      Object instance = monotonic.getField("INSTANCE").get(null);
      Class<?> iface =
          Class.forName("kotlin.time.TimeSource$WithComparableMarks", true, loader);
      return iface.getMethod("markNow").invoke(instance);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Object coroutineSuspended(ClassLoader loader) {
    try {
      Class<?> cls = Class.forName("kotlin.coroutines.intrinsics.CoroutineSingletons", true, loader);
      return cls.getField("COROUTINE_SUSPENDED").get(null);
    } catch (Throwable ignored) {
      // Fall back to IntrinsicsKt facade.
    }
    try {
      Class<?> cls = Class.forName("kotlin.coroutines.intrinsics.IntrinsicsKt", true, loader);
      Method m = cls.getMethod("getCOROUTINE_SUSPENDED");
      m.setAccessible(true);
      return m.invoke(null);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Runnable scheduleDelayed(Runnable task, long delayMs) {
    try {
      Looper main = Looper.getMainLooper();
      if (main != null) {
        Handler handler = new Handler(main);
        handler.postDelayed(task, delayMs);
        return () -> handler.removeCallbacks(task);
      }
    } catch (Throwable ignored) {
      // Plain JVM unit test without Android Looper.
    }
    ScheduledExecutorService exec = scheduler();
    ScheduledFuture<?> future = exec.schedule(task, delayMs, TimeUnit.MILLISECONDS);
    return () -> future.cancel(false);
  }

  private static ScheduledExecutorService scheduler() {
    ScheduledExecutorService s = fallbackScheduler;
    if (s == null) {
      synchronized (XrRuntimeProxies.class) {
        s = fallbackScheduler;
        if (s == null) {
          s =
              Executors.newSingleThreadScheduledExecutor(
                  r -> {
                    Thread t = new Thread(r, "simulator-xr-perception");
                    t.setDaemon(true);
                    return t;
                  });
          fallbackScheduler = s;
        }
      }
    }
    return s;
  }

  @SuppressWarnings("unchecked")
  private static void acceptConsumer(Object consumer, Object value) {
    if (consumer instanceof Consumer) {
      ((Consumer<Object>) consumer).accept(value);
    } else {
      invokeQuietly(consumer, "accept", value);
    }
  }

  private static void runOn(Executor executor, Runnable r) {
    if (executor != null) executor.execute(r);
    else r.run();
  }

  private static Object stubProxy(ClassLoader loader, String interfaceName) {
    Class<?> iface = load(loader, interfaceName);
    return Proxy.newProxyInstance(
        loader,
        new Class<?>[] {iface},
        (p, m, args) -> {
          String name = m.getName();
          if (isObjectMethod(name, args)) return handleObjectMethod(p, name, args, interfaceName);
          return defaultReturnValue(loader, m.getReturnType());
        });
  }

  private static Object defaultReturnValue(ClassLoader loader, Class<?> returnType) {
    if (returnType == void.class || returnType == Void.class) return null;
    if (returnType == boolean.class || returnType == Boolean.class) return Boolean.FALSE;
    if (returnType == int.class || returnType == Integer.class) return 0;
    if (returnType == long.class || returnType == Long.class) return 0L;
    if (returnType == float.class || returnType == Float.class) return 0f;
    if (returnType == double.class || returnType == Double.class) return 0d;
    if (returnType == String.class || returnType == CharSequence.class) return "";
    if (returnType == List.class) return Collections.emptyList();
    if (returnType == java.util.Set.class) return Collections.emptySet();
    if (returnType == java.util.Collection.class) return Collections.emptyList();
    if (returnType == Map.class) return Collections.emptyMap();
    if (returnType.isInterface()) {
      return stubProxy(loader, returnType.getName());
    }
    return null;
  }

  private static boolean isObjectMethod(String name, Object[] args) {
    int n = args == null ? 0 : args.length;
    return ("equals".equals(name) && n == 1)
        || ("hashCode".equals(name) && n == 0)
        || ("toString".equals(name) && n == 0);
  }

  private static Object handleObjectMethod(Object proxy, String name, Object[] args, String label) {
    if ("equals".equals(name)) return proxy == args[0];
    if ("hashCode".equals(name)) return System.identityHashCode(proxy);
    return label;
  }

  private static Class<?> load(ClassLoader loader, String className) {
    try {
      return Class.forName(className, true, loader);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException("Jetpack XR class not found: " + className, e);
    }
  }

  private static Object readStaticField(ClassLoader loader, String className, String fieldName) {
    try {
      return load(loader, className).getField(fieldName).get(null);
    } catch (Throwable e) {
      return null;
    }
  }

  private static Object newInstance(ClassLoader loader, String className, Object... args) {
    try {
      Class<?> cls = load(loader, className);
      for (Constructor<?> ctor : cls.getConstructors()) {
        if (matchesTypes(ctor.getParameterTypes(), args)) {
          return ctor.newInstance(args);
        }
      }
      throw new IllegalStateException(
          "No matching constructor on " + className + " for " + args.length + " args");
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Failed to instantiate " + className, e);
    }
  }

  private static boolean matchesTypes(Class<?>[] params, Object[] args) {
    if (params.length != args.length) return false;
    for (int i = 0; i < params.length; i++) {
      Object arg = args[i];
      Class<?> p = params[i];
      if (arg == null) {
        if (p.isPrimitive()) return false;
        continue;
      }
      if (p.isPrimitive()) {
        if (p == int.class && arg instanceof Integer) continue;
        if (p == float.class && arg instanceof Float) continue;
        if (p == double.class && arg instanceof Double) continue;
        if (p == long.class && arg instanceof Long) continue;
        if (p == boolean.class && arg instanceof Boolean) continue;
        return false;
      }
      if (!p.isInstance(arg)) return false;
    }
    return true;
  }

  private static Object invokeNoArg(Object target, String methodName) {
    if (target == null) return null;
    try {
      Method m = target.getClass().getMethod(methodName);
      return m.invoke(target);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static void invokeQuietly(Object target, String methodName, Object... args) {
    if (target == null) return;
    try {
      for (Method m : target.getClass().getMethods()) {
        if (m.getName().equals(methodName) && matchesTypes(m.getParameterTypes(), args)) {
          m.setAccessible(true);
          m.invoke(target, args);
          return;
        }
      }
    } catch (Throwable ignored) {
      // Ignore best-effort listener/callback invocations.
    }
  }

  private static float readFloatGetter(Object target, String methodName, float fallback) {
    Object v = invokeNoArg(target, methodName);
    return v instanceof Number ? ((Number) v).floatValue() : fallback;
  }

  private static int readIntField(Object target, String fieldName, int fallback) {
    if (target == null) return fallback;
    try {
      return target.getClass().getField(fieldName).getInt(target);
    } catch (Throwable ignored) {
      return fallback;
    }
  }

  private static float readFloatField(Object target, String fieldName, float fallback) {
    if (target == null) return fallback;
    try {
      return target.getClass().getField(fieldName).getFloat(target);
    } catch (Throwable ignored) {
      return fallback;
    }
  }
}
