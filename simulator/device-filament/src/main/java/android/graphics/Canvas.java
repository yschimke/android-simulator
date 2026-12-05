package android.graphics;

/** A stand-in for the class filament-jni's JNI_OnLoad looks up; see android.view.Surface. */
public class Canvas {
  public int getWidth() {
    return 0;
  }

  public int getHeight() {
    return 0;
  }

  public int save() {
    return 1;
  }

  public void restore() {}

  public void scale(float sx, float sy, float px, float py) {}

  public void drawBitmap(Bitmap bitmap, float left, float top, Paint paint) {}
}
