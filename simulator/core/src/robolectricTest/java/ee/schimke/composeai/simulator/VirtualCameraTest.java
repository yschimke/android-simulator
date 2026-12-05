package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Size;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** The phone's cameras as an app finds them, and the scene they see, in a real sandbox. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class VirtualCameraTest {

  private Application app;

  @Before
  public void install() throws Exception {
    app = RuntimeEnvironment.getApplication();
    VirtualCamera.install(app);
    VirtualCamera.command(new JSONObject().put("image", "").put("size", 1));
  }

  /** A back and a front camera, each saying which way it faces and what it streams. */
  @Test
  public void aPhoneHasABackAndAFrontCamera() throws Exception {
    CameraManager manager = app.getSystemService(CameraManager.class);
    assertArrayEquals(new String[] {"0", "1"}, manager.getCameraIdList());
    CameraCharacteristics back = manager.getCameraCharacteristics("0");
    assertEquals(
        CameraMetadata.LENS_FACING_BACK, (int) back.get(CameraCharacteristics.LENS_FACING));
    assertEquals(
        CameraMetadata.LENS_FACING_FRONT,
        (int) manager.getCameraCharacteristics("1").get(CameraCharacteristics.LENS_FACING));
    StreamConfigurationMap streams =
        back.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
    assertNotNull(streams);
    assertTrue(streams.isOutputSupportedFor(ImageFormat.JPEG));
    assertTrue(streams.isOutputSupportedFor(ImageFormat.YUV_420_888));
    assertTrue(
        java.util.Arrays.asList(streams.getOutputSizes(ImageFormat.JPEG))
            .contains(new Size(640, 480)));
    assertTrue(app.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
  }

  /** A picture is the scene as a JPEG at the size asked for. */
  @Test
  public void aPictureIsAJpegOfTheScene() {
    byte[] jpeg = VirtualCamera.bytes(640, 480, ImageFormat.JPEG, false);
    Bitmap picture = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
    assertEquals(640, picture.getWidth());
    assertEquals(480, picture.getHeight());
  }

  /** A preview frame is NV21: a full luma plane, then chroma at a quarter of it. */
  @Test
  public void aPreviewFrameIsNv21() {
    assertEquals(320 * 240 * 3 / 2, VirtualCamera.bytes(320, 240, ImageFormat.NV21, false).length);
  }

  /**
   * A repeating request stopped from its own capture callback, on a direct executor, ends its
   * sequence at the frame that callback was for.
   */
  @Test
  public void stoppingFromACaptureCallbackEndsAtThatFrame() throws Exception {
    CameraManager manager = app.getSystemService(CameraManager.class);
    android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    CameraDevice[] opened = new CameraDevice[1];
    manager.openCamera(
        "0",
        new CameraDevice.StateCallback() {
          @Override
          public void onOpened(CameraDevice camera) {
            opened[0] = camera;
          }

          @Override
          public void onDisconnected(CameraDevice camera) {}

          @Override
          public void onError(CameraDevice camera, int error) {}
        },
        main);
    shadowOf(android.os.Looper.getMainLooper()).idle();
    CaptureRequest request = opened[0].createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).build();
    VirtualCamera.Repeating[] repeating = new VirtualCamera.Repeating[1];
    long[] started = {-1};
    List<String> ends = new ArrayList<>();
    repeating[0] =
        new VirtualCamera.Repeating(
            null,
            List.of(request),
            new CameraCaptureSession.CaptureCallback() {
              @Override
              public void onCaptureStarted(
                  CameraCaptureSession session, CaptureRequest request, long ts, long frame) {
                started[0] = frame;
              }

              @Override
              public void onCaptureCompleted(
                  CameraCaptureSession session, CaptureRequest request, TotalCaptureResult result) {
                repeating[0].stop();
              }

              @Override
              public void onCaptureSequenceCompleted(
                  CameraCaptureSession session, int sequence, long frame) {
                ends.add("completed " + frame);
              }

              @Override
              public void onCaptureSequenceAborted(CameraCaptureSession session, int sequence) {
                ends.add("aborted");
              }
            },
            Runnable::run,
            7);
    repeating[0].start();
    shadowOf(android.os.Looper.getMainLooper()).idle();
    assertEquals(List.of("completed " + started[0]), ends);
  }

  @Test
  public void theCommandNamesTheCamerasAndScene() throws Exception {
    JSONObject reply = VirtualCamera.command(new JSONObject().put("size", 0.5));
    assertEquals(2, reply.getJSONArray("cameras").length());
    assertEquals(0.5, reply.getDouble("size"), 0.0);
  }
}
