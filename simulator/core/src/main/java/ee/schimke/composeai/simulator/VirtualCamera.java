package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.util.SizeF;
import android.view.Surface;
import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import ee.schimke.composeai.simulator.media.VideoFrames;
import org.json.JSONArray;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowCameraCharacteristics;
import org.robolectric.shadows.ShadowCameraManager;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.StreamConfigurationMapBuilder;
import org.robolectric.shadows.TotalCaptureResultBuilder;

/**
 * A phone's cameras: a back one ({@code "0"}) and a front one ({@code "1"}) in {@code
 * CameraManager}, which film a scene (a test card, or an image the {@code camera} command gives),
 * whole and centred on a pale wall.
 *
 * <p>A capture session's requests ({@link
 * ee.schimke.composeai.simulator.shadows.SimulatorShadowCameraCaptureSessionImpl}) are filled at 15
 * frames a second while one repeats: each target surface gets the scene, and
 * the request's callback a capture result with converged 3A (autofocus locks when triggered). A
 * preview surface ({@code SurfaceView}, {@code TextureView}) is drawn into; an {@code ImageReader}
 * gets the frame in its format (YUV_420_888, JPEG or RGBA_8888), served by {@link
 * ee.schimke.composeai.simulator.shadows.SimulatorShadowImageReader} without a native buffer, which
 * a host has no camera producer for.
 *
 * <p>The sensors are mounted as the display is ({@code SENSOR_ORIENTATION} 0), so a frame is
 * upright whichever way an app shows it: a {@code TextureView} it transforms itself and a {@code
 * SurfaceView} the platform transforms for it are drawn the same.
 */
public final class VirtualCamera {

  private VirtualCamera() {}

  static final String BACK = "0";
  static final String FRONT = "1";

  /** The largest frame each camera gives; others are scaled from it. */
  private static final Size[] SIZES = {
    new Size(1280, 960), new Size(1280, 720), new Size(640, 480), new Size(320, 240)
  };

  private static final int FRAME_MS = 66;

  /** Around a scene of another shape than the frame: a pale wall, which a code's quiet zone needs. */
  private static final int BACKDROP = Color.rgb(232, 232, 232);

  private static final int HAL_BLOB = 0x21;
  private static final int HAL_IMPLEMENTATION_DEFINED = 0x22;

  private static Bitmap scene;
  private static String sceneName = "test card";

  /** A video the cameras film instead, its frame chosen by the device's clock; or null. */
  private static VideoFrames video;

  private static long videoStart;
  private static boolean videoLoop = true;
  private static int videoIndex = -1;

  /** The scene the live feed replaced, to go back to when it stops; or null when not live. */
  private static Object[] beforeLive;

  /** Frames of the live feed: each one the scene until the next. */
  private static long liveFrames;

  /** Each scene change, so a frame encoded from an earlier one is not reused. */
  private static long generation;

  /** What has a camera streaming (a repeating request, an old-API preview), by camera id. */
  private static final Map<Object, String> USERS = new java.util.IdentityHashMap<>();

  private static Protocol protocol;

  /** The part of the frame the scene fills. */
  private static float size = 1f;
  private static long frames;

  /** Camera frames the app's image readers took, and gave back. */
  private static long acquired;

  private static long released;

  /** Which ImageReader made each surface, so a frame for it goes to the reader. */
  private static final Map<Surface, WeakReference<ImageReader>> READERS = new WeakHashMap<>();

  /** Frames waiting for their reader to acquire them. */
  private static final Map<ImageReader, ArrayDeque<Frame>> QUEUED = new WeakHashMap<>();

  /** The frame each acquired image holds. */
  private static final Map<Image, Frame> HELD = new WeakHashMap<>();

  /** Sessions with a repeating request, for the {@code camera} command. */
  private static final List<Repeating> REPEATING = new ArrayList<>();

  /** One frame in a reader's format: its planes, each with its row and pixel stride. */
  public record Frame(
      int width, int height, int format, ByteBuffer[] planes, int[] rowStrides, int[] pixelStrides,
      long timestamp) {}

  /** Installs the cameras on a phone or tablet; an app runs without them if they cannot be. */
  public static void install(Application app) {
    if (FormFactor.current() != FormFactor.PHONE) return;
    try {
      installCameras(app);
    } catch (RuntimeException e) {
      System.err.println("simulator: no cameras: " + e);
    }
  }

  private static void installCameras(Application app) {
    CameraManager manager = app.getSystemService(CameraManager.class);
    if (manager == null) return;
    ShadowCameraManager cameras = Shadow.extract(manager);
    cameras.addCamera(BACK, characteristics(CameraMetadata.LENS_FACING_BACK));
    cameras.addCamera(FRONT, characteristics(CameraMetadata.LENS_FACING_FRONT));
    android.hardware.Camera.CameraInfo back = new android.hardware.Camera.CameraInfo();
    back.facing = android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK;
    back.orientation = 0;
    ShadowCamera.addCameraInfo(0, back);
    android.hardware.Camera.CameraInfo front = new android.hardware.Camera.CameraInfo();
    front.facing = android.hardware.Camera.CameraInfo.CAMERA_FACING_FRONT;
    front.orientation = 0;
    ShadowCamera.addCameraInfo(1, front);
    ShadowPackageManager packages = Shadow.extract(app.getPackageManager());
    packages.setSystemFeature(PackageManager.FEATURE_CAMERA, true);
    packages.setSystemFeature(PackageManager.FEATURE_CAMERA_FRONT, true);
    packages.setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true);
    packages.setSystemFeature(PackageManager.FEATURE_CAMERA_AUTOFOCUS, true);
  }

  static CameraCharacteristics characteristics(int facing) {
    CameraCharacteristics c = ShadowCameraCharacteristics.newCameraCharacteristics();
    ShadowCameraCharacteristics s = Shadow.extract(c);
    s.set(CameraCharacteristics.LENS_FACING, facing);
    s.set(CameraCharacteristics.SENSOR_ORIENTATION, 0);
    s.set(
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL,
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED);
    s.set(
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
        new int[] {CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE});
    // The map takes the HAL's formats: JPEG is a BLOB, PRIVATE an implementation-defined one.
    StreamConfigurationMapBuilder map = StreamConfigurationMapBuilder.newBuilder();
    for (Size size : SIZES) {
      map.addOutputSize(ImageFormat.YUV_420_888, size);
      map.addOutputSize(HAL_BLOB, size);
      map.addOutputSize(HAL_IMPLEMENTATION_DEFINED, size);
    }
    StreamConfigurationMap streams = map.build();
    s.set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, streams);
    Size largest = SIZES[0];
    Rect active = new Rect(0, 0, largest.getWidth(), largest.getHeight());
    s.set(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, active);
    s.set(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE, largest);
    s.set(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, new SizeF(4.8f, 3.6f));
    s.set(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE, 1); // REALTIME
    s.set(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE, new Range<>(100, 1600));
    s.set(
        CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE, new Range<>(100_000L, 100_000_000L));
    s.set(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION, 100_000_000L);
    s.set(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, new float[] {4.0f});
    s.set(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES, new float[] {1.8f});
    s.set(
        CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE,
        facing == CameraMetadata.LENS_FACING_BACK ? 10f : 0f);
    s.set(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE, 0.5f);
    s.set(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION, 1);
    s.set(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, new int[] {0});
    s.set(CameraCharacteristics.FLASH_INFO_AVAILABLE, facing == CameraMetadata.LENS_FACING_BACK);
    s.set(
        CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,
        new Range[] {new Range<>(15, 15), new Range<>(7, 30), new Range<>(30, 30)});
    s.set(
        CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
        facing == CameraMetadata.LENS_FACING_BACK
            ? new int[] {0, 1, 3, 4} // OFF, AUTO, CONTINUOUS_VIDEO, CONTINUOUS_PICTURE
            : new int[] {0});
    s.set(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES, new int[] {0, 1, 2, 3});
    s.set(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, new int[] {0, 3});
    s.set(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE, true);
    s.set(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES, new int[] {0, 1, 2, 3, 5, 6});
    s.set(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE, true);
    s.set(CameraCharacteristics.CONTROL_AVAILABLE_MODES, new int[] {0, 1});
    s.set(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES, new int[] {0});
    s.set(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS, new int[] {0});
    s.set(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, new int[] {0});
    s.set(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE, new Range<>(-6, 6));
    s.set(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP, new Rational(1, 3));
    s.set(CameraCharacteristics.CONTROL_MAX_REGIONS_AE, 1);
    s.set(
        CameraCharacteristics.CONTROL_MAX_REGIONS_AF,
        facing == CameraMetadata.LENS_FACING_BACK ? 1 : 0);
    s.set(CameraCharacteristics.CONTROL_MAX_REGIONS_AWB, 0);
    s.set(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE, new Range<>(1f, 4f));
    s.set(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, 4f);
    s.set(CameraCharacteristics.SCALER_CROPPING_TYPE, 0);
    s.set(CameraCharacteristics.REQUEST_PARTIAL_RESULT_COUNT, 1);
    s.set(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH, (byte) 4);
    s.set(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC, 3);
    s.set(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC_STALLING, 1);
    s.set(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_RAW, 0);
    s.set(CameraCharacteristics.SYNC_MAX_LATENCY, 0);
    s.set(CameraCharacteristics.JPEG_AVAILABLE_THUMBNAIL_SIZES, new Size[] {new Size(0, 0), new Size(160, 120)});
    s.set(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES, new int[] {0});
    s.set(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT, 0);
    s.set(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, new int[] {0, 1});
    s.set(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, new int[] {0, 1});
    s.set(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, new int[] {0, 1});
    s.set(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, new int[] {1, 2});
    s.set(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, new int[] {1});
    s.set(CameraCharacteristics.SHADING_AVAILABLE_MODES, new int[] {0, 1});
    s.set(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES, new int[] {0});
    return c;
  }

  // The scene.

  /** What the cameras film: for a video, its frame at this moment of the device's clock. */
  static synchronized Bitmap scene() {
    if (video != null) {
      int index = video.index(SystemClock.elapsedRealtime() - videoStart, videoLoop);
      if (index != videoIndex) {
        byte[] jpeg = video.jpeg(index);
        Bitmap frame = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (frame != null) {
          scene = frame;
          videoIndex = index;
          changed();
        }
      }
    }
    if (scene == null) scene = testCard(SIZES[0].getWidth(), SIZES[0].getHeight());
    return scene;
  }

  /** The scene changed: frames encoded from the last one are dropped. */
  private static synchronized void changed() {
    generation++;
    synchronized (ENCODED) {
      ENCODED.clear();
    }
  }

  /** The control channel the {@code camera} events go to. */
  static void install(Protocol channel) {
    protocol = channel;
  }

  /** The camera the last {@code open} event named, or null after {@code closed}. */
  private static String announced;

  /** How long the cameras stay idle before that is a {@code closed} event. */
  private static final long CLOSE_DELAY_MS = 1_000;

  /**
   * [user] started ([on]) or stopped streaming from camera [id]. A camera starting is a {@code
   * camera} event ({@code state} {@code open}, with the camera and its {@code facing}), and all of
   * them stopping, for a second, is one with {@code state} {@code closed}: an app that replaces a
   * request or reopens a session in passing (CameraX binding its use cases) does not flap a host
   * that shows the person's own camera.
   */
  public static void streaming(Object user, String id, boolean on) {
    boolean idle;
    synchronized (USERS) {
      if (on) USERS.put(user, id);
      else if (USERS.remove(user) == null) return;
      idle = USERS.isEmpty();
    }
    if (on) {
      announce(id);
    } else if (idle) {
      new Handler(Looper.getMainLooper())
          .postDelayed(
              () -> {
                if (!inUse()) announce(null);
              },
              CLOSE_DELAY_MS);
    }
  }

  /** An event for camera [id] opening, or (null) the cameras closing, unless it is already so. */
  private static void announce(String id) {
    synchronized (USERS) {
      if (java.util.Objects.equals(id, announced)) return;
      announced = id;
    }
    Protocol channel = protocol;
    if (channel == null) return;
    JSONObject event = new JSONObject();
    try {
      if (id != null) {
        event.put("state", "open");
        event.put("camera", id);
        event.put("facing", FRONT.equals(id) ? "front" : "back");
      } else {
        event.put("state", "closed");
      }
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
    channel.event("camera", event);
  }

  /** Whether a camera is streaming. */
  static boolean inUse() {
    synchronized (USERS) {
      return !USERS.isEmpty();
    }
  }

  /** A test card: colour bars, a grid, and a circle, so cropping and mirroring show. */
  static Bitmap testCard(int width, int height) {
    Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(bitmap);
    int[] bars = {
      Color.WHITE, Color.YELLOW, Color.CYAN, Color.GREEN, Color.MAGENTA, Color.RED, Color.BLUE
    };
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    float bar = width / (float) bars.length;
    for (int i = 0; i < bars.length; i++) {
      paint.setColor(bars[i]);
      canvas.drawRect(i * bar, 0, (i + 1) * bar, height * 2 / 3f, paint);
    }
    paint.setColor(Color.rgb(32, 32, 32));
    canvas.drawRect(0, height * 2 / 3f, width, height, paint);
    paint.setColor(Color.WHITE);
    paint.setStyle(Paint.Style.STROKE);
    paint.setStrokeWidth(Math.max(2, width / 320f));
    canvas.drawCircle(width / 2f, height / 2f, height * 0.4f, paint);
    paint.setStyle(Paint.Style.FILL);
    paint.setTextSize(height / 12f);
    canvas.drawText("CAM", width * 0.05f, height * 0.92f, paint);
    return bitmap;
  }

  /**
   * The {@code camera} command: [c]'s {@code image} becomes the scene ({@code null}: the card), or
   * its {@code video} (looping unless {@code loop} is false), or a live feed's {@code frame} (until
   * {@code live} false goes back to the scene before it), at {@code size}, the part of the frame it
   * fills (1, all of it, by default; less, a camera held further back).
   */
  public static JSONObject command(JSONObject c) throws Exception {
    if (c.has("frame")) {
      byte[] bytes = AdvertisingData.bytes(c.get("frame"));
      Bitmap frame = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
      if (frame == null) throw new IllegalArgumentException("frame is not a JPEG or PNG");
      synchronized (VirtualCamera.class) {
        if (beforeLive == null) beforeLive = new Object[] {scene, sceneName, video};
        video = null;
        scene = frame;
        sceneName = "live";
        liveFrames++;
        changed();
      }
      // A feed sends a frame each time: it needs no reply but this.
      if (!c.has("image") && !c.has("video") && !c.has("size") && !c.has("live")) {
        return new JSONObject().put("scene", "live").put("inUse", inUse());
      }
    }
    if (c.has("live") && !c.getBoolean("live")) {
      synchronized (VirtualCamera.class) {
        if (beforeLive != null) {
          scene = (Bitmap) beforeLive[0];
          sceneName = (String) beforeLive[1];
          video = (VideoFrames) beforeLive[2];
          videoIndex = -1;
          beforeLive = null;
          changed();
        }
      }
    }
    if (c.has("video")) {
      String path = c.isNull("video") ? null : c.getString("video");
      VideoFrames frames = path == null || path.isEmpty() ? null : VideoFrames.decode(path);
      synchronized (VirtualCamera.class) {
        beforeLive = null;
        video = frames;
        videoStart = SystemClock.elapsedRealtime();
        videoIndex = -1;
        videoLoop = c.optBoolean("loop", true);
        scene = null;
        sceneName = frames == null ? "test card" : path;
        changed();
      }
    }
    if (c.has("size")) {
      double value = c.getDouble("size");
      if (!(value > 0 && value <= 1)) throw new IllegalArgumentException("size is in (0, 1]");
      synchronized (VirtualCamera.class) {
        size = (float) value;
      }
      changed();
    }
    if (c.has("image")) {
      String path = c.isNull("image") ? null : c.getString("image");
      synchronized (VirtualCamera.class) {
        beforeLive = null;
        video = null;
        if (path == null || path.isEmpty()) {
          scene = null;
          sceneName = "test card";
        } else {
          Bitmap image = BitmapFactory.decodeFile(path);
          if (image == null) throw new IllegalArgumentException("not an image: " + path);
          scene = image.copy(Bitmap.Config.ARGB_8888, false);
          sceneName = path;
        }
      }
      changed();
    }
    JSONObject reply = new JSONObject();
    reply.put("cameras", new JSONArray().put(BACK).put(FRONT));
    synchronized (VirtualCamera.class) {
      reply.put("scene", sceneName);
      if (video != null) {
        reply.put(
            "video",
            new JSONObject()
                .put("frames", video.count())
                .put("durationMs", video.durationMs())
                .put("loop", videoLoop));
      }
      if (beforeLive != null) reply.put("liveFrames", liveFrames);
    }
    reply.put("inUse", inUse());
    reply.put("size", (double) size);
    reply.put("frames", frames);
    synchronized (HELD) {
      reply.put("images", new JSONObject().put("acquired", acquired).put("released", released));
    }
    JSONArray streaming = new JSONArray();
    synchronized (REPEATING) {
      for (Repeating r : REPEATING) {
        JSONArray targets = new JSONArray();
        for (Surface surface : targets(r.requests.get(0))) targets.put(describe(surface));
        streaming.put(new JSONObject().put("frames", r.frames).put("targets", targets));
      }
    }
    reply.put("streaming", streaming);
    return reply;
  }

  private static String describe(Surface surface) {
    ImageReader reader = reader(surface);
    if (reader == null) return "preview";
    return "reader " + formatName(reader.getImageFormat()) + " " + reader.getWidth() + "x"
        + reader.getHeight();
  }

  private static String formatName(int format) {
    return switch (format) {
      case ImageFormat.YUV_420_888 -> "YUV_420_888";
      case ImageFormat.JPEG -> "JPEG";
      case ImageFormat.PRIVATE -> "PRIVATE";
      case PixelFormat.RGBA_8888 -> "RGBA_8888";
      default -> "0x" + Integer.toHexString(format);
    };
  }

  // Readers.

  /** [reader] made [surface]. */
  public static void readerSurface(ImageReader reader, Surface surface) {
    if (surface == null) return;
    synchronized (READERS) {
      READERS.put(surface, new WeakReference<>(reader));
    }
  }

  private static ImageReader reader(Surface surface) {
    synchronized (READERS) {
      WeakReference<ImageReader> ref = READERS.get(surface);
      return ref == null ? null : ref.get();
    }
  }

  /** The next frame for [reader], now held by [image]; false when none waits. */
  public static boolean take(ImageReader reader, Image image) {
    Frame frame;
    synchronized (QUEUED) {
      ArrayDeque<Frame> queue = QUEUED.get(reader);
      frame = queue == null ? null : queue.pollFirst();
    }
    if (frame == null) return false;
    synchronized (HELD) {
      HELD.put(image, frame);
      acquired++;
    }
    return true;
  }

  /** Whether a camera fills [reader]: then it is its only producer, and none waits when no frame does. */
  public static boolean fedByCamera(ImageReader reader) {
    synchronized (QUEUED) {
      return QUEUED.containsKey(reader);
    }
  }

  /** The frame [image] holds, or null for a native one. */
  public static Frame held(Image image) {
    synchronized (HELD) {
      return HELD.get(image);
    }
  }

  /** [image] was given back. True when it was a camera frame, which no native buffer backs. */
  public static boolean release(Image image) {
    synchronized (HELD) {
      boolean held = HELD.remove(image) != null;
      if (held) released++;
      return held;
    }
  }

  private static void queue(ImageReader reader, Frame frame) {
    synchronized (QUEUED) {
      ArrayDeque<Frame> queue = QUEUED.computeIfAbsent(reader, r -> new ArrayDeque<>());
      // A reader an app drains slowly keeps its newest frames, as a buffer queue does.
      while (queue.size() >= Math.max(1, reader.getMaxImages())) queue.pollFirst();
      queue.addLast(frame);
    }
    try {
      Method post = ImageReader.class.getDeclaredMethod("postEventFromNative", Object.class);
      post.setAccessible(true);
      post.invoke(null, new WeakReference<>(reader));
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  // Frames.

  /**
   * A session's repeating request or burst, filled until it stops: a burst's requests in turn, a
   * frame each. Its end is reported as a device does: the sequence completed at its last frame, or
   * aborted if it delivered none.
   */
  public static final class Repeating {
    final CameraCaptureSession session;
    final List<CaptureRequest> requests;
    final CameraCaptureSession.CaptureCallback callback;
    final Executor executor;
    final int sequence;
    final Handler handler = new Handler(Looper.getMainLooper());
    long frames;
    long lastFrame = -1;
    volatile boolean stopped;

    public Repeating(
        CameraCaptureSession session,
        List<CaptureRequest> requests,
        CameraCaptureSession.CaptureCallback callback,
        Executor executor,
        int sequence) {
      this.session = session;
      this.requests = List.copyOf(requests);
      this.callback = callback;
      this.executor = executor;
      this.sequence = sequence;
    }

    public void start() {
      synchronized (REPEATING) {
        REPEATING.add(this);
      }
      streaming(this, cameraId(session), true);
      handler.post(this::tick);
    }

    private void tick() {
      if (stopped) return;
      CaptureRequest request = requests.get((int) (frames % requests.size()));
      frames++;
      fill(session, request, callback, executor, sequence, false, number -> lastFrame = number);
      handler.postDelayed(this::tick, FRAME_MS);
    }

    /** Stops the frames and reports the sequence's end to its callback. */
    public void stop() {
      if (stopped) return;
      stopped = true;
      handler.removeCallbacksAndMessages(null);
      synchronized (REPEATING) {
        REPEATING.remove(this);
      }
      streaming(this, null, false);
      if (callback == null) return;
      long last = lastFrame;
      Runnable report =
          last >= 0
              ? () -> callback.onCaptureSequenceCompleted(session, sequence, last)
              : () -> callback.onCaptureSequenceAborted(session, sequence);
      if (executor != null) executor.execute(report);
      else report.run();
    }
  }

  private static long frameNumber;

  /**
   * One frame of [request]: the scene to each target, then the capture's start and result to
   * [callback]; and for a single capture ([last]), the end of its sequence. Returns its frame number.
   */
  public static long fill(
      CameraCaptureSession session,
      CaptureRequest request,
      CameraCaptureSession.CaptureCallback callback,
      Executor executor,
      int sequence,
      boolean last) {
    return fill(session, request, callback, executor, sequence, last, number -> {});
  }

  /**
   * [fill], giving [numbered] the frame's number before its callbacks run: a callback that stops a
   * repeating request on a direct executor then ends its sequence at this frame.
   */
  public static long fill(
      CameraCaptureSession session,
      CaptureRequest request,
      CameraCaptureSession.CaptureCallback callback,
      Executor executor,
      int sequence,
      boolean last,
      java.util.function.LongConsumer numbered) {
    long timestamp = SystemClock.elapsedRealtimeNanos();
    long number;
    synchronized (VirtualCamera.class) {
      number = frameNumber++;
      frames++;
    }
    numbered.accept(number);
    boolean front = isFront(session);
    for (Surface surface : targets(request)) {
      try {
        ImageReader reader = reader(surface);
        if (reader != null) {
          Frame frame = render(reader, front, timestamp);
          if (frame != null) queue(reader, frame);
        } else {
          draw(surface, front);
        }
      } catch (RuntimeException e) {
        // A surface its owner released mid-frame: the next frame skips it.
      }
    }
    if (callback == null) return number;
    TotalCaptureResult result = result(request, timestamp, number, sequence);
    Runnable report =
        () -> {
          callback.onCaptureStarted(session, request, timestamp, number);
          callback.onCaptureCompleted(session, request, result);
          if (last) callback.onCaptureSequenceCompleted(session, sequence, number);
        };
    if (executor != null) executor.execute(report);
    else report.run();
    return number;
  }

  /** The camera [session] streams from; the back one when it cannot say. */
  static String cameraId(CameraCaptureSession session) {
    try {
      return session.getDevice().getId();
    } catch (RuntimeException e) {
      return BACK;
    }
  }

  private static boolean isFront(CameraCaptureSession session) {
    try {
      String id = session.getDevice().getId();
      return FRONT.equals(id);
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** The surfaces [request] targets ({@code CaptureRequest.getTargets}, hidden). */
  @SuppressWarnings("unchecked")
  static Collection<Surface> targets(CaptureRequest request) {
    try {
      Method targets = CaptureRequest.class.getDeclaredMethod("getTargets");
      targets.setAccessible(true);
      return new ArrayList<>((Collection<Surface>) targets.invoke(request));
    } catch (ReflectiveOperationException e) {
      return List.of();
    }
  }

  private static final Map<Long, Boolean> AF_LOCKED = new java.util.HashMap<>();

  private static TotalCaptureResult result(
      CaptureRequest request, long timestamp, long number, int sequence) {
    Integer trigger = request.get(CaptureRequest.CONTROL_AF_TRIGGER);
    Integer afMode = request.get(CaptureRequest.CONTROL_AF_MODE);
    boolean locked;
    synchronized (AF_LOCKED) {
      locked = AF_LOCKED.getOrDefault(0L, false);
      if (trigger != null && trigger == CameraMetadata.CONTROL_AF_TRIGGER_START) locked = true;
      if (trigger != null && trigger == CameraMetadata.CONTROL_AF_TRIGGER_CANCEL) locked = false;
      AF_LOCKED.put(0L, locked);
    }
    int afState;
    if (locked) afState = CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED;
    else if (afMode != null
        && (afMode == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            || afMode == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
      afState = CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED;
    } else afState = CaptureResult.CONTROL_AF_STATE_INACTIVE;
    TotalCaptureResultBuilder builder =
        TotalCaptureResultBuilder.newBuilder()
            .setSequenceId(sequence)
            .set(CaptureResult.SENSOR_TIMESTAMP, timestamp)
            .set(CaptureResult.CONTROL_AF_STATE, afState)
            .set(CaptureResult.CONTROL_AE_STATE, CaptureResult.CONTROL_AE_STATE_CONVERGED)
            .set(CaptureResult.CONTROL_AWB_STATE, CaptureResult.CONTROL_AWB_STATE_CONVERGED)
            .set(CaptureResult.FLASH_STATE, CaptureResult.FLASH_STATE_READY)
            .set(CaptureResult.LENS_STATE, CaptureResult.LENS_STATE_STATIONARY)
            .set(CaptureResult.SENSOR_EXPOSURE_TIME, 16_000_000L)
            .set(CaptureResult.SENSOR_SENSITIVITY, 200)
            .set(CaptureResult.SENSOR_FRAME_DURATION, FRAME_MS * 1_000_000L)
            .set(CaptureResult.LENS_FOCUS_DISTANCE, 1f);
    copy(builder, request, CaptureRequest.CONTROL_MODE, CaptureResult.CONTROL_MODE);
    copy(builder, request, CaptureRequest.CONTROL_AF_MODE, CaptureResult.CONTROL_AF_MODE);
    copy(builder, request, CaptureRequest.CONTROL_AE_MODE, CaptureResult.CONTROL_AE_MODE);
    copy(builder, request, CaptureRequest.CONTROL_AWB_MODE, CaptureResult.CONTROL_AWB_MODE);
    copy(builder, request, CaptureRequest.FLASH_MODE, CaptureResult.FLASH_MODE);
    copy(builder, request, CaptureRequest.SCALER_CROP_REGION, CaptureResult.SCALER_CROP_REGION);
    copy(builder, request, CaptureRequest.CONTROL_ZOOM_RATIO, CaptureResult.CONTROL_ZOOM_RATIO);
    copy(
        builder,
        request,
        CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
        CaptureResult.CONTROL_AE_TARGET_FPS_RANGE);
    TotalCaptureResult result = builder.build();
    try {
      java.lang.reflect.Field field = CaptureResult.class.getDeclaredField("mRequest");
      field.setAccessible(true);
      field.set(result, request);
      java.lang.reflect.Field frame = CaptureResult.class.getDeclaredField("mFrameNumber");
      frame.setAccessible(true);
      frame.setLong(result, number);
    } catch (ReflectiveOperationException e) {
      // The result keeps no request: getRequest() is null, which a few apps read.
    }
    return result;
  }

  private static <T> void copy(
      TotalCaptureResultBuilder builder,
      CaptureRequest request,
      CaptureRequest.Key<T> from,
      CaptureResult.Key<T> to) {
    T value = request.get(from);
    if (value != null) builder.set(to, value);
  }

  /** The scene in a [width] × [height] frame ({@link #place}). */
  static Bitmap frame(int width, int height, boolean mirror) {
    Bitmap source = scene();
    Bitmap out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(out);
    canvas.drawColor(BACKDROP);
    canvas.setMatrix(place(source.getWidth(), source.getHeight(), width, height, mirror));
    canvas.drawBitmap(source, 0, 0, new Paint(Paint.FILTER_BITMAP_FLAG));
    return out;
  }

  /**
   * The scene centred in a [width] × [height] frame, whole (a camera pointed at it), and mirrored
   * for the front camera.
   */
  private static Matrix place(int sw, int sh, int width, int height, boolean mirror) {
    Matrix matrix = new Matrix();
    float scale = Math.min(width / (float) sw, height / (float) sh) * size;
    matrix.setScale(scale, scale);
    matrix.postTranslate((width - sw * scale) / 2f, (height - sh * scale) / 2f);
    if (mirror) matrix.postScale(-1, 1, width / 2f, height / 2f);
    return matrix;
  }

  private static void draw(Surface surface, boolean mirror) {
    if (!surface.isValid()) return;
    Canvas canvas = surface.lockHardwareCanvas();
    if (canvas == null) return;
    try {
      paint(canvas, mirror);
    } finally {
      surface.unlockCanvasAndPost(canvas);
    }
  }

  /** The scene over all of [canvas] ({@link #place}): a preview surface's next frame. */
  public static void paint(Canvas canvas, boolean mirror) {
    Bitmap source = scene();
    canvas.drawColor(BACKDROP);
    canvas.setMatrix(
        place(source.getWidth(), source.getHeight(), canvas.getWidth(), canvas.getHeight(), mirror));
    canvas.drawBitmap(source, 0, 0, new Paint(Paint.FILTER_BITMAP_FLAG));
  }

  /**
   * The scene at [width] × [height] in the old camera API's {@code ImageFormat} [format]: NV21 (its
   * preview default) or JPEG (a picture). Each is encoded once per scene.
   */
  public static byte[] bytes(int width, int height, int format, boolean mirror) {
    Frame frame =
        render(
            width,
            height,
            format == ImageFormat.JPEG ? ImageFormat.JPEG : ImageFormat.YUV_420_888,
            mirror,
            0);
    if (format == ImageFormat.JPEG) return array(frame.planes()[0]);
    // NV21: the Y plane, then V and U interleaved.
    byte[] y = array(frame.planes()[0]);
    byte[] u = array(frame.planes()[1]);
    byte[] v = array(frame.planes()[2]);
    byte[] nv21 = new byte[y.length + 2 * u.length];
    System.arraycopy(y, 0, nv21, 0, y.length);
    for (int i = 0; i < u.length; i++) {
      nv21[y.length + 2 * i] = v[i];
      nv21[y.length + 2 * i + 1] = u[i];
    }
    return nv21;
  }

  private static byte[] array(ByteBuffer buffer) {
    ByteBuffer copy = buffer.duplicate();
    copy.rewind();
    byte[] bytes = new byte[copy.remaining()];
    copy.get(bytes);
    return bytes;
  }

  /** A frame the old camera API delivered: counted with the rest. */
  public static void counted() {
    synchronized (VirtualCamera.class) {
      frames++;
    }
  }


  /** The scene as [reader]'s next image, or null for a format no CPU reads. */
  static Frame render(ImageReader reader, boolean mirror, long timestamp) {
    return render(
        reader.getWidth(), reader.getHeight(), reader.getImageFormat(), mirror, timestamp);
  }

  private static Frame render(int width, int height, int format, boolean mirror, long timestamp) {
    if (format != ImageFormat.YUV_420_888
        && format != ImageFormat.JPEG
        && format != PixelFormat.RGBA_8888
        && format != PixelFormat.RGBX_8888) {
      return null;
    }
    // Each size and format of a scene is encoded once and its planes shared, until it changes.
    scene();
    String key;
    synchronized (VirtualCamera.class) {
      key = generation + "/" + width + "x" + height + "/" + format + (mirror ? "/mirror" : "");
    }
    Frame encoded;
    synchronized (ENCODED) {
      encoded = ENCODED.get(key);
    }
    if (encoded == null) {
      encoded = encode(frame(width, height, mirror), format, 0);
      synchronized (ENCODED) {
        ENCODED.put(key, encoded);
      }
    }
    ByteBuffer[] planes = new ByteBuffer[encoded.planes().length];
    for (int i = 0; i < planes.length; i++) planes[i] = encoded.planes()[i].duplicate();
    return new Frame(
        width,
        height,
        format,
        planes,
        encoded.rowStrides(),
        encoded.pixelStrides(),
        timestamp);
  }

  /** Frames of the current scene, by size, format and mirroring. */
  private static final Map<String, Frame> ENCODED = new java.util.HashMap<>();

  /** [bitmap] in [format]: I420 planes, a JPEG, or RGBA pixels. */
  static Frame encode(Bitmap bitmap, int format, long timestamp) {
    int width = bitmap.getWidth();
    int height = bitmap.getHeight();
    if (format == ImageFormat.JPEG) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
      return new Frame(
          width,
          height,
          format,
          new ByteBuffer[] {direct(out.toByteArray())},
          new int[] {0},
          new int[] {0},
          timestamp);
    }
    int[] argb = new int[width * height];
    bitmap.getPixels(argb, 0, width, 0, 0, width, height);
    if (format == ImageFormat.YUV_420_888) {
      int cw = (width + 1) / 2;
      int ch = (height + 1) / 2;
      byte[] y = new byte[width * height];
      byte[] u = new byte[cw * ch];
      byte[] v = new byte[cw * ch];
      for (int row = 0; row < height; row++) {
        for (int col = 0; col < width; col++) {
          int p = argb[row * width + col];
          int r = (p >> 16) & 0xff;
          int g = (p >> 8) & 0xff;
          int b = p & 0xff;
          y[row * width + col] = (byte) clamp(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
          if ((row & 1) == 0 && (col & 1) == 0) {
            int i = (row / 2) * cw + col / 2;
            u[i] = (byte) clamp(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
            v[i] = (byte) clamp(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
          }
        }
      }
      return new Frame(
          width,
          height,
          format,
          new ByteBuffer[] {direct(y), direct(u), direct(v)},
          new int[] {width, cw, cw},
          new int[] {1, 1, 1},
          timestamp);
    }
    ByteBuffer rgba = ByteBuffer.allocateDirect(width * height * 4);
    for (int p : argb) {
      rgba.put((byte) (p >> 16)).put((byte) (p >> 8)).put((byte) p).put((byte) (p >>> 24));
    }
    rgba.flip();
    return new Frame(
        width,
        height,
        format,
        new ByteBuffer[] {rgba},
        new int[] {width * 4},
        new int[] {4},
        timestamp);
  }

  /**
   * [bytes] in a direct buffer, as an image plane's is: native code reads it by address ({@code
   * GetDirectBufferAddress}), which a heap buffer has not got.
   */
  private static ByteBuffer direct(byte[] bytes) {
    ByteBuffer buffer = ByteBuffer.allocateDirect(bytes.length);
    buffer.put(bytes).flip();
    return buffer;
  }

  private static int clamp(int value) {
    return Math.max(0, Math.min(255, value));
  }
}
