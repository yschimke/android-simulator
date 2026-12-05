package android.view;

/**
 * A stand-in for the class filament-jni's JNI_OnLoad looks up (host-natives/filament/host/
 * HostSurface.cpp). The 3D device view renders into a headless swap chain and never passes one.
 */
public class Surface {
  public android.graphics.Canvas lockHardwareCanvas() {
    throw new UnsupportedOperationException("the 3D device view has no Surface");
  }

  public void unlockCanvasAndPost(android.graphics.Canvas canvas) {}

  public boolean isValid() {
    return false;
  }
}
