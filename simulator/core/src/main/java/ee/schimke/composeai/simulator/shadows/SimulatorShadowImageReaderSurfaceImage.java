package ee.schimke.composeai.simulator.shadows;

import android.media.Image;
import ee.schimke.composeai.simulator.VirtualCamera;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowNativeImageReaderSurfaceImage;

/**
 * Robolectric's native {@code ImageReader} image, plus one holding a camera frame ({@link
 * SimulatorShadowImageReader}): its size, format and planes are the frame's. Any other image keeps
 * {@link ShadowNativeImageReaderSurfaceImage}'s methods up to API 34 and the platform's native ones
 * from API 35.
 */
@Implements(
    className = "android.media.ImageReader$SurfaceImage",
    minSdk = 28,
    isInAndroidSdk = false,
    callNativeMethodsByDefault = true)
public class SimulatorShadowImageReaderSurfaceImage extends ShadowNativeImageReaderSurfaceImage {

  private static final String PLANE = "android.media.ImageReader$SurfaceImage$SurfacePlane";

  @RealObject private Image image;

  @Implementation
  @Override
  protected synchronized Object nativeCreatePlanes(int numPlanes, int readerFormat) {
    VirtualCamera.Frame frame = VirtualCamera.held(image);
    if (frame != null) return planes(frame);
    return super.nativeCreatePlanes(numPlanes, readerFormat);
  }

  @Implementation
  @Override
  protected synchronized Object nativeCreatePlanes(int numPlanes, int readerFormat, long usage) {
    VirtualCamera.Frame frame = VirtualCamera.held(image);
    if (frame != null) return planes(frame);
    if (native35()) {
      return direct(
          "nativeCreatePlanes",
          new Class<?>[] {int.class, int.class, long.class},
          numPlanes,
          readerFormat,
          usage);
    }
    return super.nativeCreatePlanes(numPlanes, readerFormat, usage);
  }

  @Implementation
  @Override
  protected synchronized int nativeGetWidth() {
    VirtualCamera.Frame frame = VirtualCamera.held(image);
    if (frame != null) return frame.width();
    return native35() ? (int) direct("nativeGetWidth", new Class<?>[0]) : super.nativeGetWidth();
  }

  @Implementation
  @Override
  protected synchronized int nativeGetHeight() {
    VirtualCamera.Frame frame = VirtualCamera.held(image);
    if (frame != null) return frame.height();
    return native35() ? (int) direct("nativeGetHeight", new Class<?>[0]) : super.nativeGetHeight();
  }

  @Implementation
  @Override
  protected synchronized int nativeGetFormat(int readerFormat) {
    VirtualCamera.Frame frame = VirtualCamera.held(image);
    if (frame != null) return frame.format();
    return native35()
        ? (int) direct("nativeGetFormat", new Class<?>[] {int.class}, readerFormat)
        : super.nativeGetFormat(readerFormat);
  }

  @Implementation
  @Override
  protected synchronized android.hardware.HardwareBuffer nativeGetHardwareBuffer() {
    if (VirtualCamera.held(image) != null) return null;
    return super.nativeGetHardwareBuffer();
  }

  private static boolean native35() {
    return RuntimeEnvironment.getApiLevel() >= 35;
  }

  private Object direct(String method, Class<?>[] types, Object... arguments) {
    return NativeBindings.call(image, image.getClass(), method, types, arguments);
  }

  private Object planes(VirtualCamera.Frame frame) {
    try {
      Class<?> plane = Class.forName(PLANE, false, image.getClass().getClassLoader());
      Constructor<?> make =
          plane.getDeclaredConstructor(
              image.getClass(), int.class, int.class, java.nio.ByteBuffer.class);
      make.setAccessible(true);
      Object planes = Array.newInstance(plane, frame.planes().length);
      for (int i = 0; i < frame.planes().length; i++) {
        Array.set(
            planes,
            i,
            make.newInstance(
                image,
                frame.rowStrides()[i],
                frame.pixelStrides()[i],
                frame.planes()[i].duplicate()));
      }
      return planes;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }
}
