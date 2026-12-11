package ee.schimke.composeai.simulator.shadows;

import android.media.Image;
import android.media.ImageReader;
import android.view.Surface;
import ee.schimke.composeai.simulator.VirtualCamera;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowNativeImageReader;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's native {@code ImageReader}, plus the frames a camera gives it ({@link
 * VirtualCamera}): an image acquired while one waits holds that frame, with no native buffer
 * behind it, and is given back without one. A host has no camera to fill a native buffer.
 *
 * <p>Each method keeps what it replaces: {@link ShadowNativeImageReader}'s up to API 34, the
 * platform's own native method from API 35, where Robolectric's native runtime registers them.
 * Added to the shadow map by {@code SimulatorSandbox}, in place of the {@link
 * ShadowNativeImageReader} Robolectric's picker chooses in native graphics mode.
 */
@Implements(
    value = ImageReader.class,
    minSdk = 28,
    isInAndroidSdk = false,
    callNativeMethodsByDefault = true)
public class SimulatorShadowImageReader extends ShadowNativeImageReader {

  private static final int ACQUIRE_SUCCESS = 0;
  private static final int ACQUIRE_NO_BUFS = 1;

  @RealObject private ImageReader reader;

  @Implementation
  @Override
  protected Surface getSurface() {
    Surface surface = super.getSurface();
    VirtualCamera.readerSurface(reader, surface);
    return surface;
  }

  /**
   * The platform's {@code acquireLatestImage}, with its drain loop bounded by {@code maxImages}.
   * The platform acquires until the queue reports no buffer, but Robolectric's native reader can
   * keep reporting one: a Flutter texture's 1x1 {@code PRIVATE} reader (a platform view's, such as
   * a map) gave a new image on every acquire, so the loop never ended, the main thread drew nothing
   * more and the images' memory grew until the process was killed. A queue holds at most {@code
   * maxImages} buffers, so a reader that behaves still drains to its latest frame.
   */
  @Implementation
  protected Image acquireLatestImage() {
    Image image = reader.acquireNextImage();
    if (image == null) return null;
    try {
      for (int i = 1; i < Math.max(1, reader.getMaxImages()); i++) {
        Image next = ReflectionHelpers.callInstanceMethod(reader, "acquireNextImageNoThrowISE");
        if (next == null) break;
        image.close();
        image = next;
      }
      Image result = image;
      image = null;
      return result;
    } finally {
      if (image != null) image.close();
      // A MultiResolutionImageReader's part (API 31 on) flushes its siblings, as the platform's.
      Object parent =
          RuntimeEnvironment.getApiLevel() >= 31
              ? ReflectionHelpers.getField(reader, "mParent")
              : null;
      if (parent != null) {
        ReflectionHelpers.callInstanceMethod(
            parent, "flushOther", ClassParameter.from(ImageReader.class, reader));
      }
    }
  }

  /** {@code nativeImageSetup(Image)}: API 28–32, and 34 on. */
  @Implementation
  @Override
  protected int nativeImageSetup(Image image) {
    if (camera(image)) return ACQUIRE_SUCCESS;
    if (VirtualCamera.fedByCamera(reader)) return ACQUIRE_NO_BUFS;
    int api = RuntimeEnvironment.getApiLevel();
    if (api <= 32) return super.nativeImageSetup(image);
    if (api == 34) return super.nativeImageSetupPostT(image);
    return (int)
        NativeBindings.call(
            reader, ImageReader.class, "nativeImageSetup", new Class<?>[] {Image.class}, image);
  }

  /** {@code nativeImageSetup(Image, boolean)}: API 33. */
  @Implementation
  @Override
  protected int nativeImageSetup(Image image, boolean useLegacyImageFormat) {
    if (camera(image)) return ACQUIRE_SUCCESS;
    if (VirtualCamera.fedByCamera(reader)) return ACQUIRE_NO_BUFS;
    return super.nativeImageSetup(image, useLegacyImageFormat);
  }

  @Implementation
  @Override
  protected void nativeReleaseImage(Image image) {
    if (VirtualCamera.release(image)) return;
    if (RuntimeEnvironment.getApiLevel() <= 34) {
      super.nativeReleaseImage(image);
      return;
    }
    NativeBindings.call(
        reader, ImageReader.class, "nativeReleaseImage", new Class<?>[] {Image.class}, image);
  }

  private boolean camera(Image image) {
    if (!VirtualCamera.take(reader, image)) return false;
    VirtualCamera.Frame frame = VirtualCamera.held(image);
    ReflectionHelpers.setField(image, "mTimestamp", frame.timestamp());
    return true;
  }
}
