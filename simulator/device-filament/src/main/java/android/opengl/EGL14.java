package android.opengl;

/** A stand-in for the class AndroidPlatform's static initializer calls; see android.view.Surface. */
public class EGL14 {
  public static EGLDisplay eglGetDisplay(int displayId) {
    return null;
  }
}
