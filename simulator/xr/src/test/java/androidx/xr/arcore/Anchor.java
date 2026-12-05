package androidx.xr.arcore;

/** Minimal test-only stub so AnchorEntity.setAnchor resolves on the plain JVM test classpath. */
public final class Anchor {
  private final androidx.xr.arcore.runtime.Anchor runtimeAnchor;

  public Anchor(androidx.xr.arcore.runtime.Anchor runtimeAnchor) {
    this.runtimeAnchor = runtimeAnchor;
  }

  public androidx.xr.arcore.runtime.Anchor getRuntimeAnchor() {
    return runtimeAnchor;
  }
}
