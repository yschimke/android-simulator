package androidx.xr.arcore;

/** Minimal test-only stub so SceneRuntime.createTrackableComponent resolves on the plain JVM classpath. */
public interface Trackable<S extends Trackable.State> {
  interface State {}
}
