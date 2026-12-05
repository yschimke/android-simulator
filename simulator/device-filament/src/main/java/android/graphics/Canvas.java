package android.graphics;

/** A stand-in for the class filament-jni's JNI_OnLoad looks up; see android.view.Surface. */
public class Canvas {
  public int getWidth() {
    return 0;
  }

  public int getHeight() {
    return 0;
  }

  public void drawBitmap(Bitmap bitmap, float left, float top, Paint paint) {}
}
