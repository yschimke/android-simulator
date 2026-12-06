package ee.schimke.composeai.simulator.shadows;

import java.nio.Buffer;
import java.nio.IntBuffer;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * The {@code GL10} a {@code GLSurfaceView} renderer is handed, which libGDX asks for the version
 * and limits: answered as {@link SimulatorShadowGLES20} answers {@code GLES20}. The calls OpenGL
 * ES 2 shares with ES 1 (clearing, the viewport, state, textures, drawing arrays, reading pixels)
 * go where {@code GLES20}'s go: the host's OpenGL ES on a thread with a host context current, so a
 * renderer that clears through its {@code gl} argument and draws with {@code GLES20} draws both.
 * ES 1's own fixed-function calls do nothing (an ES 1 context has no host context). Added to the
 * shadow map by {@code SimulatorSandbox}.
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

  @Implementation
  protected int glGetError() {
    return SimulatorShadowGLES20.glGetError();
  }

  @Implementation
  protected void glActiveTexture(int texture) {
    SimulatorShadowGLES20.glActiveTexture(texture);
  }

  @Implementation
  protected void glBindTexture(int target, int texture) {
    SimulatorShadowGLES20.glBindTexture(target, texture);
  }

  @Implementation
  protected void glBlendFunc(int sfactor, int dfactor) {
    SimulatorShadowGLES20.glBlendFunc(sfactor, dfactor);
  }

  @Implementation
  protected void glClear(int mask) {
    SimulatorShadowGLES20.glClear(mask);
  }

  @Implementation
  protected void glClearColor(float red, float green, float blue, float alpha) {
    SimulatorShadowGLES20.glClearColor(red, green, blue, alpha);
  }

  @Implementation
  protected void glColorMask(boolean red, boolean green, boolean blue, boolean alpha) {
    SimulatorShadowGLES20.glColorMask(red, green, blue, alpha);
  }

  @Implementation
  protected void glCullFace(int mode) {
    SimulatorShadowGLES20.glCullFace(mode);
  }

  @Implementation
  protected void glDeleteTextures(int n, int[] textures, int offset) {
    SimulatorShadowGLES20.glDeleteTextures(n, textures, offset);
  }

  @Implementation
  protected void glDeleteTextures(int n, IntBuffer textures) {
    SimulatorShadowGLES20.glDeleteTextures(n, textures);
  }

  @Implementation
  protected void glDepthFunc(int func) {
    SimulatorShadowGLES20.glDepthFunc(func);
  }

  @Implementation
  protected void glDepthMask(boolean flag) {
    SimulatorShadowGLES20.glDepthMask(flag);
  }

  @Implementation
  protected void glDisable(int cap) {
    SimulatorShadowGLES20.glDisable(cap);
  }

  @Implementation
  protected void glDrawArrays(int mode, int first, int count) {
    SimulatorShadowGLES20.glDrawArrays(mode, first, count);
  }

  @Implementation
  protected void glDrawElements(int mode, int count, int type, Buffer indices) {
    SimulatorShadowGLES20.glDrawElements(mode, count, type, indices);
  }

  @Implementation
  protected void glEnable(int cap) {
    SimulatorShadowGLES20.glEnable(cap);
  }

  @Implementation
  protected void glFinish() {
    SimulatorShadowGLES20.glFinish();
  }

  @Implementation
  protected void glFlush() {
    SimulatorShadowGLES20.glFlush();
  }

  @Implementation
  protected void glFrontFace(int mode) {
    SimulatorShadowGLES20.glFrontFace(mode);
  }

  @Implementation
  protected void glHint(int target, int mode) {
    SimulatorShadowGLES20.glHint(target, mode);
  }

  @Implementation
  protected void glLineWidth(float width) {
    SimulatorShadowGLES20.glLineWidth(width);
  }

  @Implementation
  protected void glPixelStorei(int pname, int param) {
    SimulatorShadowGLES20.glPixelStorei(pname, param);
  }

  @Implementation
  protected void glReadPixels(
      int x, int y, int width, int height, int format, int type, Buffer pixels) {
    SimulatorShadowGLES20.glReadPixels(x, y, width, height, format, type, pixels);
  }

  @Implementation
  protected void glScissor(int x, int y, int width, int height) {
    SimulatorShadowGLES20.glScissor(x, y, width, height);
  }

  @Implementation
  protected void glTexImage2D(
      int target,
      int level,
      int internalformat,
      int width,
      int height,
      int border,
      int format,
      int type,
      Buffer pixels) {
    SimulatorShadowGLES20.glTexImage2D(
        target, level, internalformat, width, height, border, format, type, pixels);
  }

  @Implementation
  protected void glTexParameterf(int target, int pname, float param) {
    SimulatorShadowGLES20.glTexParameterf(target, pname, param);
  }

  @Implementation
  protected void glTexSubImage2D(
      int target,
      int level,
      int xoffset,
      int yoffset,
      int width,
      int height,
      int format,
      int type,
      Buffer pixels) {
    SimulatorShadowGLES20.glTexSubImage2D(
        target, level, xoffset, yoffset, width, height, format, type, pixels);
  }

  @Implementation
  protected void glViewport(int x, int y, int width, int height) {
    SimulatorShadowGLES20.glViewport(x, y, width, height);
  }
}
