package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.util.Size;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowImageReader;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowImageReaderSurfaceImage;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** The phone's cameras as an app finds them, and the scene they see, in a real sandbox. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class VirtualCameraTest {

  private Application app;

  @BeforeEach
  public void install() throws Exception {
    app = RuntimeEnvironment.getApplication();
    VirtualCamera.install(app);
    VirtualCamera.command(new JSONObject().put("image", "").put("size", 1).put("live", false));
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

  /** An app that falls behind its camera skips to the newest frame, and then none waits. */
  @Test
  @Config(shadows = {SimulatorShadowImageReader.class, SimulatorShadowImageReaderSurfaceImage.class})
  public void theLatestImageIsTheNewestFrame() {
    try (ImageReader reader = ImageReader.newInstance(64, 48, ImageFormat.YUV_420_888, 3)) {
      for (long timestamp = 1; timestamp <= 3; timestamp++) {
        VirtualCamera.queue(reader, VirtualCamera.render(reader, false, timestamp));
      }
      try (Image latest = reader.acquireLatestImage()) {
        assertEquals(3, latest.getTimestamp());
      }
      assertNull(reader.acquireLatestImage());
    }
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

  /** A video is filmed at the device's time: its frame for each moment, holding the last. */
  @Test
  public void aVideoShowsItsFrameForTheDevicesTime() throws Exception {
    String ffmpeg = ee.schimke.composeai.simulator.media.HostCodecs.ffmpegPath();
    org.junit.Assume.assumeNotNull("ffmpeg required for a video scene", ffmpeg);
    java.io.File video = java.io.File.createTempFile("scene", ".mkv");
    video.deleteOnExit();
    ProcessBuilder builder =
        new ProcessBuilder(
                ffmpeg, "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "color=red:s=160x120:d=1:r=30",
                "-f", "lavfi", "-i", "color=blue:s=160x120:d=1:r=30",
                "-filter_complex", "[0][1]concat=n=2:v=1",
                "-c:v", "mjpeg", video.getAbsolutePath())
            .redirectErrorStream(true);
    builder.environment().remove("LD_LIBRARY_PATH");
    Process make = builder.start();
    String output = new String(make.getInputStream().readAllBytes());
    assertEquals(output, 0, make.waitFor());

    JSONObject reply =
        VirtualCamera.command(
            new JSONObject().put("video", video.getAbsolutePath()).put("loop", false));
    assertEquals(60, reply.getJSONObject("video").getInt("frames"));
    assertEquals(Color.RED, centre());
    shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1_500));
    assertEquals(Color.BLUE, centre());
    shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5));
    assertEquals(Color.BLUE, centre());
  }

  /** A live feed's frames are the scene until it stops, and then the scene before it is back. */
  @Test
  public void aLiveFeedIsTheSceneUntilItStops() throws Exception {
    Bitmap green = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888);
    green.eraseColor(Color.GREEN);
    java.io.ByteArrayOutputStream jpeg = new java.io.ByteArrayOutputStream();
    green.compress(Bitmap.CompressFormat.JPEG, 95, jpeg);
    String base64 = java.util.Base64.getEncoder().encodeToString(jpeg.toByteArray());

    JSONObject reply =
        VirtualCamera.command(new JSONObject().put("frame", new JSONObject().put("base64", base64)));
    assertEquals("live", reply.getString("scene"));
    assertEquals(Color.GREEN, centre());
    reply = VirtualCamera.command(new JSONObject().put("live", false));
    assertEquals("test card", reply.getString("scene"));
  }

  /**
   * A camera starting is a {@code camera} event, and all of them stopping for a second is another;
   * one replaced in passing is neither.
   */
  @Test
  public void streamingFromACameraIsAnEvent() throws Exception {
    Protocol protocol = Protocol.create();
    List<JSONObject> events = new ArrayList<>();
    protocol.addListener(events::add);
    VirtualCamera.install(protocol);
    Object preview = new Object();
    Object reader = new Object();
    VirtualCamera.streaming(preview, "1", true);
    VirtualCamera.streaming(reader, "1", true);
    VirtualCamera.streaming(preview, null, false);
    assertEquals(1, events.size());
    // Replaced in passing: no event either way.
    VirtualCamera.streaming(reader, null, false);
    VirtualCamera.streaming(preview, "1", true);
    shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2));
    assertEquals(1, events.size());
    VirtualCamera.streaming(preview, null, false);
    assertEquals(1, events.size());
    shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2));
    assertEquals(2, events.size());
    assertEquals("camera", events.get(0).getString("event"));
    assertEquals("open", events.get(0).getString("state"));
    assertEquals("front", events.get(0).getString("facing"));
    assertEquals("closed", events.get(1).getString("state"));
  }

  /** The colour at the middle of a frame, to the nearest of a few. */
  private static int centre() {
    int pixel = VirtualCamera.frame(160, 120, false).getPixel(80, 60);
    int[] colours = {Color.RED, Color.GREEN, Color.BLUE, Color.WHITE, Color.BLACK};
    int best = pixel;
    int distance = Integer.MAX_VALUE;
    for (int colour : colours) {
      int d =
          Math.abs(Color.red(pixel) - Color.red(colour))
              + Math.abs(Color.green(pixel) - Color.green(colour))
              + Math.abs(Color.blue(pixel) - Color.blue(colour));
      if (d < distance) {
        distance = d;
        best = colour;
      }
    }
    return distance < 120 ? best : pixel;
  }

  @Test
  public void theCommandNamesTheCamerasAndScene() throws Exception {
    JSONObject reply = VirtualCamera.command(new JSONObject().put("size", 0.5));
    assertEquals(2, reply.getJSONArray("cameras").length());
    assertEquals(0.5, reply.getDouble("size"), 0.0);
  }
}
