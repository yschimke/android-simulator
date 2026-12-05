package ee.schimke.composeai.simulator.shadows;

import android.graphics.Canvas;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;
import ee.schimke.composeai.simulator.VirtualCamera;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.util.ReflectionHelpers;

/**
 * The old camera API on the simulator's cameras ({@link VirtualCamera}): while the preview runs, the
 * scene is drawn into the preview display or texture at 15 frames a second and given to the preview
 * callback as NV21; autofocus succeeds; and a picture is the scene as a JPEG at the picture size.
 * Robolectric's camera records these calls and delivers nothing, so Open Camera's preview stayed
 * black, its focus timed out and its shutter took no photo.
 */
@Implements(Camera.class)
public class SimulatorShadowCamera extends ShadowCamera {

  private static final int FRAME_MS = 66;

  @RealObject private Camera camera;

  private final Handler main = new Handler(Looper.getMainLooper());
  private SurfaceTexture texture;
  private Surface textureSurface;
  private boolean pumping;

  @Implementation
  protected void setPreviewTexture(SurfaceTexture surfaceTexture) {
    texture = surfaceTexture;
    if (textureSurface != null) textureSurface.release();
    textureSurface = null;
  }

  @Implementation
  @Override
  protected void startPreview() {
    super.startPreview();
    if (!pumping) {
      pumping = true;
      int id = ReflectionHelpers.getField(this, "id");
      VirtualCamera.streaming(this, String.valueOf(id), true);
      main.post(this::tick);
    }
  }

  @Implementation
  @Override
  protected void stopPreview() {
    stop();
    super.stopPreview();
  }

  @Implementation
  @Override
  protected void release() {
    stop();
    if (textureSurface != null) textureSurface.release();
    textureSurface = null;
    super.release();
  }

  @Implementation
  @Override
  protected void autoFocus(Camera.AutoFocusCallback callback) {
    super.autoFocus(callback);
    if (callback != null) main.postDelayed(() -> callback.onAutoFocus(true, camera), FRAME_MS);
  }

  /**
   * The shutter, no raw picture, then the scene as a JPEG at the picture size; the preview stops,
   * as a device's does, until the app starts it again.
   */
  @Implementation
  @Override
  protected void takePicture(
      Camera.ShutterCallback shutter, Camera.PictureCallback raw, Camera.PictureCallback jpeg) {
    stop();
    super.stopPreview();
    Camera.Size size = camera.getParameters().getPictureSize();
    boolean mirror = front();
    main.post(
        () -> {
          if (shutter != null) shutter.onShutter();
          if (raw != null) raw.onPictureTaken(null, camera);
          if (jpeg != null) {
            jpeg.onPictureTaken(
                VirtualCamera.bytes(size.width, size.height, ImageFormat.JPEG, mirror), camera);
          }
        });
  }

  private void stop() {
    if (pumping) VirtualCamera.streaming(this, null, false);
    pumping = false;
    main.removeCallbacksAndMessages(null);
  }

  private boolean front() {
    int id = ReflectionHelpers.getField(this, "id");
    Camera.CameraInfo info = new Camera.CameraInfo();
    try {
      Camera.getCameraInfo(id, info);
    } catch (RuntimeException e) {
      return false;
    }
    return info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
  }

  private void tick() {
    if (!pumping || !isPreviewing()) return;
    boolean mirror = front();
    try {
      drawPreview(mirror);
      Camera.Parameters parameters = camera.getParameters();
      Camera.Size size = parameters.getPreviewSize();
      if (size != null) {
        invokePreviewCallback(
            VirtualCamera.bytes(size.width, size.height, ImageFormat.NV21, mirror));
      }
      VirtualCamera.counted();
    } catch (RuntimeException e) {
      // A surface its owner let go of mid-frame: the next frame skips it.
    }
    if (pumping) main.postDelayed(this::tick, FRAME_MS);
  }

  private void drawPreview(boolean mirror) {
    SurfaceHolder holder = getPreviewDisplay();
    if (holder != null) {
      Canvas canvas = holder.lockCanvas();
      if (canvas == null) return;
      try {
        VirtualCamera.paint(canvas, mirror);
      } finally {
        holder.unlockCanvasAndPost(canvas);
      }
      return;
    }
    if (texture == null) return;
    if (textureSurface == null) textureSurface = new Surface(texture);
    if (!textureSurface.isValid()) return;
    Canvas canvas = textureSurface.lockCanvas(null);
    try {
      VirtualCamera.paint(canvas, mirror);
    } finally {
      textureSurface.unlockCanvasAndPost(canvas);
    }
  }
}
