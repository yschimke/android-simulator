package android.graphics;

/** A stand-in for the class filament-jni's JNI_OnLoad looks up; see android.view.Surface. */
public class Bitmap {
  public enum Config {
    ARGB_8888
  }

  public static Bitmap createBitmap(int width, int height, Config config) {
    throw new UnsupportedOperationException("the 3D device view has no Bitmap");
  }

  public void copyPixelsFromBuffer(java.nio.Buffer buffer) {}

  public void copyPixelsToBuffer(java.nio.Buffer buffer) {}

  public void eraseColor(int color) {}

  public void recycle() {}
}
