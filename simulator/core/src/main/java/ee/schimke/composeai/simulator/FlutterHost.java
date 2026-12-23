package ee.schimke.composeai.simulator;

import android.content.res.AssetManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.View;
import android.view.accessibility.AccessibilityNodeProvider;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowSurfaceView;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * The simulator's half of the host Flutter engine (design/SIMULATOR_FLUTTER.md). A Flutter APK's
 * {@code libflutter.so} is the Android engine; on the host, {@code System.loadLibrary("flutter")}
 * finds {@code host-natives/flutter}'s shim instead. The shim registers {@code FlutterJNI}'s native
 * methods and runs the app's Dart on Flutter's own desktop embedder engine ({@code
 * libflutter_engine.so}), drawing in software. It calls these methods for what only the simulator
 * can do: run the engine's platform tasks on the app's main thread, give it the app's assets as
 * files, and post its frames to the {@code FlutterSurfaceView}'s surface.
 *
 * <p>Nothing here is called by the simulator itself: the shim finds the class by name, through the
 * app's class loader, and registers {@link #runTask}.
 */
public final class FlutterHost {

  private FlutterHost() {}

  /** The main looper's handler, made on first use so that loading the class needs no looper. */
  private static final class Main {
    static final Handler HANDLER = new Handler(Looper.getMainLooper());
  }

  private static Handler main() {
    return Main.HANDLER;
  }

  /** Runs the engine's platform task [task] of the runner [runner] (the shim's). */
  static native void runTask(long runner, long task);

  /**
   * Queues the engine's platform task [task] on the main thread, [delayNanos] from now: the
   * embedder's platform task runner. On Android the engine's platform thread is the main thread,
   * and {@code FlutterJNI}'s callbacks check that they run on it.
   */
  public static void post(long runner, long task, long delayNanos) {
    Runnable run = () -> runTask(runner, task);
    long delayMillis = TimeUnit.NANOSECONDS.toMillis(Math.max(0, delayNanos));
    if (delayMillis <= 0) {
      main().post(run);
    } else {
      main().postDelayed(run, delayMillis);
    }
  }

  /**
   * Copies the APK's {@code assets/<from>} tree into [to]: the embedder engine reads its assets
   * (the kernel, fonts, images, shaders, the asset manifest) from a directory, where Android's
   * reads them from the APK. A file already there with the same content is kept.
   */
  public static void extractAssets(AssetManager assets, String from, String to)
      throws IOException {
    copy(assets, from, new File(to));
    nativeAssetsForHost(new File(to, "NativeAssetsManifest.json"));
    // Before Dart runs: google_fonts finds the fonts the host keeps, and what it still fetches
    // (and fails to, offline) is filled from the host for its next try.
    GoogleFontsCache.flutterStarting();
  }

  /**
   * Has the manifest of an app's native assets, by which Dart finds the library of an
   * {@code @Native} function, name this host: the engine reads the entry of the system it was built
   * for, and the APK has only Android's.
   */
  static void nativeAssetsForHost(File manifest) throws IOException {
    if (!manifest.isFile()) return;
    String json = Files.readString(manifest.toPath());
    Files.writeString(manifest.toPath(), json.replace("\"android_x64\"", "\"linux_x64\""));
  }

  private static void copy(AssetManager assets, String path, File target) throws IOException {
    String[] children = assets.list(path);
    if (children != null && children.length > 0) {
      target.mkdirs();
      for (String child : children) {
        copy(assets, path + "/" + child, new File(target, child));
      }
      return;
    }
    try {
      if (target.isFile()) {
        try (InputStream asset = assets.open(path)) {
          if (sameContent(asset, target)) return;
        }
      }
      try (InputStream in = assets.open(path)) {
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        try (OutputStream out = new FileOutputStream(target)) {
          in.transferTo(out);
        }
      }
    } catch (FileNotFoundException e) {
      // An empty directory lists no children and does not open: nothing to copy.
    }
  }

  /**
   * Whether [target] already holds [asset]'s bytes. Sizes alone are not enough: an
   * {@code update} that keeps the app's data brings the last APK's extracted files along, and a
   * changed {@code kernel_blob.bin} can keep its length.
   */
  static boolean sameContent(InputStream asset, File target) throws IOException {
    byte[] a = new byte[64 * 1024];
    byte[] b = new byte[64 * 1024];
    try (InputStream file = new FileInputStream(target)) {
      while (true) {
        int n = asset.readNBytes(a, 0, a.length);
        int m = file.readNBytes(b, 0, b.length);
        if (n != m || !Arrays.equals(a, 0, n, b, 0, m)) return false;
        if (n < a.length) return true;
      }
    }
  }

  /**
   * Posts a frame of [width] × [height] [pixels], in Skia's N32 order (BGRA on the hosts the shim
   * builds for), to the surface view whose surface is [surface]. False when [surface] is no live
   * surface view's.
   */
  public static boolean present(Surface surface, ByteBuffer pixels, int width, int height) {
    if (!SimulatorShadowSurfaceView.bitmapBgra()) swapRedBlue(pixels);
    return SimulatorShadowSurfaceView.post(surface, pixels, width, height);
  }

  private static void swapRedBlue(ByteBuffer pixels) {
    int limit = pixels.limit();
    for (int i = 0; i + 3 < limit; i += 4) {
      byte b = pixels.get(i);
      pixels.put(i, pixels.get(i + 2));
      pixels.put(i + 2, b);
    }
  }

  /**
   * {@code FlutterJNI.onFirstFrame()} on the main thread, as the Android engine calls it after the
   * first frame it draws: {@code FlutterSurfaceView} stays transparent until then.
   */
  public static void firstFrame(Object flutterJni) {
    main().post(
        () -> {
          try {
            Method method = flutterJni.getClass().getMethod("onFirstFrame");
            method.invoke(flutterJni);
          } catch (ReflectiveOperationException e) {
            System.err.println("compose-preview flutter: onFirstFrame failed: " + e);
          }
        });
  }

  /**
   * The Flutter semantics of [view] when it is a {@code FlutterView}: its {@code
   * AccessibilityBridge}, which {@code getAccessibilityNodeProvider()} hands out only while
   * accessibility is on. The host engine keeps semantics on, so the bridge always has the tree, and
   * {@code hierarchy}, {@code tap} by text and the checks that read nodes see a Flutter app's
   * widgets as they see a Compose app's. Null for any other view.
   */
  public static AccessibilityNodeProvider provider(View view) {
    for (Class<?> type = view.getClass(); type != null; type = type.getSuperclass()) {
      if (!"io.flutter.embedding.android.FlutterView".equals(type.getName())) continue;
      try {
        Field field = type.getDeclaredField("accessibilityBridge");
        field.setAccessible(true);
        Object bridge = field.get(view);
        return bridge instanceof AccessibilityNodeProvider p ? p : null;
      } catch (ReflectiveOperationException | RuntimeException e) {
        return null;
      }
    }
    return null;
  }
}
