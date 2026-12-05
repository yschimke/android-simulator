package ee.schimke.composeai.simulator.shadows;

import java.nio.IntBuffer;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * The {@code GL10} a {@code GLSurfaceView} renderer is handed, which libGDX asks for the version
 * and limits: answered as {@link SimulatorShadowGLES20} answers {@code GLES20}. Its drawing calls
 * do nothing. Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(className = "com.google.android.gles_jni.GLImpl", isInAndroidSdk = false)
public class SimulatorShadowGLImpl {

  @Implementation
  protected String _glGetString(int name) {
    return SimulatorShadowGLES20.glGetString(name);
  }

  @Implementation
  protected void glGetIntegerv(int name, int[] params, int offset) {
    SimulatorShadowGLES20.glGetIntegerv(name, params, offset);
  }

  @Implementation
  protected void glGetIntegerv(int name, IntBuffer params) {
    SimulatorShadowGLES20.glGetIntegerv(name, params);
  }

  @Implementation
  protected void glGenTextures(int n, int[] names, int offset) {
    SimulatorShadowGLES20.glGenTextures(n, names, offset);
  }

  @Implementation
  protected void glGenTextures(int n, IntBuffer names) {
    SimulatorShadowGLES20.glGenTextures(n, names);
  }
}
