package ee.schimke.composeai.simulator.shadows;

import android.opengl.GLSurfaceView;
import org.robolectric.annotation.Implements;

/**
 * A {@code GLSurfaceView} that is the simulator's {@code SurfaceView} ({@link
 * SimulatorShadowSurfaceView}): its holder has a surface and runs its callbacks, so the view's GL
 * thread makes its EGL context and surface ({@link SimulatorShadowEGLImpl}) and calls the
 * renderer's {@code onSurfaceCreated}, {@code onSurfaceChanged} and {@code onDrawFrame}, and
 * {@code onPause} and {@code onResume} pause and resume it as on a device.
 *
 * <p>Robolectric's own shadow extends its {@code SurfaceView} shadow, which the simulator
 * replaces, so a {@code GLSurfaceView} failed to construct (a {@code ClassCastException} in {@code
 * getHolder()}). Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(GLSurfaceView.class)
public class SimulatorShadowGLSurfaceView extends SimulatorShadowSurfaceView {}
