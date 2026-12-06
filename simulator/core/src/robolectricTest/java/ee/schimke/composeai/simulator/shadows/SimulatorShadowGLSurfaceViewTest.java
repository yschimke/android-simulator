package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.opengl.GLSurfaceView;
import android.os.Looper;
import android.view.View;
import android.widget.FrameLayout;
import ee.schimke.composeai.simulator.gl.HostGl;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.model.FrameworkMethod;
import org.junit.runners.model.InitializationError;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.internal.bytecode.InstrumentationConfiguration;

/**
 * A {@code GLSurfaceView} drawing with OpenGL ES 2 on the host's EGL ({@link HostGl}): its frames
 * reach the surface view's holder. Skipped where the host has no EGL (no Mesa {@code libEGL}).
 */
@RunWith(SimulatorShadowGLSurfaceViewTest.Runner.class)
@Config(
    sdk = 34,
    shadows = {
      SimulatorShadowSurfaceView.class,
      SimulatorShadowGLSurfaceView.class,
      SimulatorShadowEGLImpl.class,
      SimulatorShadowGLES20.class,
      SimulatorShadowGLES30.class,
      SimulatorShadowGLImpl.class
    })
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class SimulatorShadowGLSurfaceViewTest {

  /**
   * As the simulator's sandbox: {@code javax.microedition.khronos} from Android (EGL10, not
   * {@code android.jar}'s stubs), and one LWJGL outside it.
   */
  public static final class Runner extends RobolectricTestRunner {
    public Runner(Class<?> testClass) throws InitializationError {
      super(testClass);
    }

    @Override
    protected InstrumentationConfiguration createClassLoaderConfig(FrameworkMethod method) {
      InstrumentationConfiguration.Builder builder =
          new InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method));
      builder.doNotAcquirePackage("org.lwjgl.");
      return new Khronos(builder);
    }
  }

  static final class Khronos extends InstrumentationConfiguration {
    Khronos(InstrumentationConfiguration.Builder builder) {
      super(
          builder.classNameTranslations,
          builder.interceptedMethods,
          builder.instrumentedPackages,
          builder.instrumentedClasses,
          builder.classesToNotAcquire,
          builder.packagesToNotAcquire,
          builder.classesToNotInstrument,
          builder.packagesToNotInstrument,
          builder.classesToNotInstrumentRegex);
    }

    @Override
    public boolean shouldAcquire(String name) {
      return name.startsWith("javax.microedition.khronos.") || super.shouldAcquire(name);
    }
  }

  private static final String VERTEX =
      "attribute vec2 position;\n"
          + "void main() { gl_Position = vec4(position, 0.0, 1.0); }\n";

  private static final String FRAGMENT =
      "precision mediump float;\n" + "void main() { gl_FragColor = vec4(0.0, 1.0, 0.0, 1.0); }\n";

  /** Clears red and draws a green triangle over the middle, with GLES20. */
  private static class Triangle implements GLSurfaceView.Renderer {
    final AtomicInteger frames = new AtomicInteger();
    final AtomicReference<String> renderer = new AtomicReference<>();
    final AtomicReference<String> failure = new AtomicReference<>();
    private int program;
    private FloatBuffer vertices;

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
      renderer.set(GLES20.glGetString(GLES20.GL_RENDERER));
      program = GLES20.glCreateProgram();
      GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
      GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
      GLES20.glBindAttribLocation(program, 0, "position");
      GLES20.glLinkProgram(program);
      int[] linked = new int[1];
      GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
      if (linked[0] != GLES20.GL_TRUE) failure.set(GLES20.glGetProgramInfoLog(program));
      vertices =
          ByteBuffer.allocateDirect(6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
      vertices.put(new float[] {-0.5f, -0.5f, 0.5f, -0.5f, 0f, 0.5f}).position(0);
    }

    private int shader(int type, String source) {
      int shader = GLES20.glCreateShader(type);
      GLES20.glShaderSource(shader, source);
      GLES20.glCompileShader(shader);
      int[] compiled = new int[1];
      GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
      if (compiled[0] != GLES20.GL_TRUE) failure.set(GLES20.glGetShaderInfoLog(shader));
      return shader;
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int width, int height) {
      gl.glViewport(0, 0, width, height);
    }

    @Override
    public void onDrawFrame(GL10 gl) {
      GLES20.glClearColor(1f, 0f, 0f, 1f);
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
      GLES20.glUseProgram(program);
      GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, vertices);
      GLES20.glEnableVertexAttribArray(0);
      GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3);
      frames.incrementAndGet();
    }
  }

  /**
   * An OpenGL ES 3 renderer that, after each frame, leaves pack state a readback must not inherit:
   * a large row length and skips (which would make a read write past a tight buffer) and a blue
   * framebuffer bound for reading only.
   */
  private static final class LeavesPackState extends Triangle {
    private int framebuffer;

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
      super.onSurfaceCreated(gl, config);
      int[] names = new int[2];
      GLES30.glGenFramebuffers(1, names, 0);
      GLES30.glGenRenderbuffers(1, names, 1);
      GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, names[1]);
      GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_RGBA8, 64, 64);
      GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, names[0]);
      GLES30.glFramebufferRenderbuffer(
          GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_RENDERBUFFER, names[1]);
      GLES30.glClearColor(0f, 0f, 1f, 1f);
      GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
      GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
      framebuffer = names[0];
    }

    @Override
    public void onDrawFrame(GL10 gl) {
      GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0);
      GLES30.glPixelStorei(GLES30.GL_PACK_ROW_LENGTH, 0);
      GLES30.glPixelStorei(GLES30.GL_PACK_SKIP_ROWS, 0);
      super.onDrawFrame(gl);
      GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, framebuffer);
      GLES30.glPixelStorei(GLES30.GL_PACK_ROW_LENGTH, 4096);
      GLES30.glPixelStorei(GLES30.GL_PACK_SKIP_ROWS, 64);
    }
  }

  @Test
  public void glSurfaceViewDrawsOnTheHostsOpenGlEs() throws InterruptedException {
    drawsTheTriangle(2, new Triangle());
  }

  @Test
  public void swapReadsTheWindowWhateverPackStateTheAppLeft() throws InterruptedException {
    drawsTheTriangle(3, new LeavesPackState());
  }

  private void drawsTheTriangle(int version, Triangle triangle) throws InterruptedException {
    assumeTrue("No OpenGL ES on this host: " + HostGl.status(), HostGl.available());
    Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
    FrameLayout root = new FrameLayout(activity);
    GLSurfaceView view = new GLSurfaceView(activity);
    view.setEGLContextClientVersion(version);
    view.setRenderer(triangle);
    root.addView(view, new FrameLayout.LayoutParams(200, 100));
    activity.setContentView(root);

    Bitmap frame = null;
    long deadline = System.currentTimeMillis() + 20_000;
    while (System.currentTimeMillis() < deadline) {
      shadowOf(Looper.getMainLooper()).idle();
      if (triangle.frames.get() >= 2) {
        frame = frameOf(view);
        if (frame != null && frame.getPixel(2, 2) == Color.RED) break;
      }
      Thread.sleep(20);
    }
    view.onPause();
    shadowOf(Looper.getMainLooper()).idle();

    assertEquals(null, triangle.failure.get());
    assertFalse(
        "renderer " + triangle.renderer.get(),
        String.valueOf(triangle.renderer.get()).contains("no GPU"));
    assertTrue("frames drawn: " + triangle.frames.get(), triangle.frames.get() >= 2);
    assertNotNull("no frame reached the surface", frame);
    assertEquals(200, frame.getWidth());
    assertEquals(100, frame.getHeight());
    assertEquals(Color.RED, frame.getPixel(2, 2));
    assertEquals(Color.RED, frame.getPixel(197, 97));
    assertEquals(Color.GREEN, frame.getPixel(100, 50));
    // The triangle's apex is at the top: its tip, not its base, is near the top edge.
    assertEquals(Color.RED, frame.getPixel(60, 30));
    assertEquals(Color.GREEN, frame.getPixel(60, 70));
  }

  private static Bitmap frameOf(View view) {
    List<SimulatorShadowSurfaceView.Frame> frames =
        SimulatorShadowSurfaceView.frames(view.getRootView());
    for (SimulatorShadowSurfaceView.Frame frame : frames) {
      if (frame.view() == view) {
        synchronized (frame.lock()) {
          return frame.bitmap().copy(Bitmap.Config.ARGB_8888, false);
        }
      }
    }
    return null;
  }
}
