package ee.schimke.composeai.simulator.shadows;

import android.media.MediaCodec;
import android.media.MediaCodec.BufferInfo;
import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.os.IBinder;
import android.view.Surface;
import ee.schimke.composeai.simulator.DeviceProcesses;
import ee.schimke.composeai.simulator.media.HostCodec;
import ee.schimke.composeai.simulator.media.HostCodecs;
import ee.schimke.composeai.simulator.media.HostVideoEncoder;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowMediaCodec;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's {@code MediaCodec} shadow, with the simulator's {@link HostCodecs} in it: a codec
 * created by one of their names (or by a type only they serve) runs on a {@link HostCodec}, in
 * both synchronous and asynchronous ({@code setCallback}) modes; every other codec is
 * Robolectric's. Added to the shadow map by name, by {@link SimulatorSandbox}.
 */
@Implements(className = "android.media.MediaCodec")
public class SimulatorShadowMediaCodec extends ShadowMediaCodec {

  private static final int EVENT_CALLBACK = 1;
  private static final int CB_INPUT_AVAILABLE = 1;
  private static final int CB_OUTPUT_AVAILABLE = 2;
  private static final int CB_OUTPUT_FORMAT_CHANGE = 4;

  @RealObject private MediaCodec realCodec;
  private HostCodec host;
  private boolean encodesAvc;

  /** What was set before {@code configure} chose the codec that calls it. */
  private MediaCodec.Callback callback;

  @Implementation
  @Override
  protected void __constructor__(String name, boolean nameIsType, boolean encoder) {
    refuseWithoutEncoder(name, nameIsType, encoder);
    super.__constructor__(name, nameIsType, encoder);
    HostCodecs.Kind kind = HostCodecs.kindFor(name, nameIsType, encoder);
    if (kind != null) host = HostCodecs.create(kind);
    encodesAvc = encoder && nameIsType && MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(name);
  }

  /**
   * Robolectric has a codec for every type, whose encoder passes its input on as it is: video that a
   * server sends its client must be the real thing, so it is told there is none.
   */
  private static void refuseWithoutEncoder(String name, boolean nameIsType, boolean encoder) {
    if (!encoder || !nameIsType || !name.startsWith("video/")) return;
    if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(name)) return;
    if (!DeviceProcesses.inProcess()) return;
    throw new IllegalArgumentException(
        "Failed to initialize " + name + ", error 0xfffffffe (NAME_NOT_FOUND)");
  }

  /**
   * An H.264 encoder that will draw its input on a surface is the host's too; one given its frames
   * in buffers stays Robolectric's.
   */
  private void chooseVideoEncoder(MediaFormat format) {
    if (!encodesAvc) return;
    boolean surface =
        format.containsKey(MediaFormat.KEY_COLOR_FORMAT)
            && format.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                == CodecCapabilities.COLOR_FormatSurface;
    if (!surface) {
      if (host != null) super.native_setCallback(callback);
      host = null;
      return;
    }
    if (host == null) {
      HostVideoEncoder video = HostCodecs.videoEncoder();
      if (video != null) {
        DeviceProcesses.own(video);
        video.setAsyncSink(sink(callback));
      }
      host = video;
    }
    if (host == null) {
      System.err.println(
          "android-simulator: no H.264 video: it needs ffmpeg with libx264 on the PATH");
    }
  }

  private void configure(MediaFormat format, Runnable robolectric) {
    chooseVideoEncoder(format);
    if (host == null) robolectric.run();
    else host.configure(format);
  }

  /** The host codec's name; Robolectric's have none. */
  @Implementation
  protected String getCanonicalName() {
    if (host != null) return host.kind.name;
    return encodesAvc ? HostCodecs.Kind.AVC_ENCODER.name : null;
  }

  @Implementation(minSdk = 29)
  protected MediaCodecInfo getOwnCodecInfo() {
    return encodesAvc ? HostCodecs.videoEncoderInfo() : null;
  }

  @Implementation
  protected Surface createInputSurface() {
    Surface surface = ReflectionHelpers.callConstructor(Surface.class);
    if (host instanceof HostVideoEncoder video) video.input(surface);
    return surface;
  }

  @Implementation
  protected void signalEndOfInputStream() {
    if (host instanceof HostVideoEncoder video) video.endOfInput();
  }

  @Implementation
  @Override
  protected void native_setCallback(MediaCodec.Callback callback) {
    this.callback = callback;
    if (host == null) super.native_setCallback(callback);
    else host.setAsyncSink(sink(callback));
  }

  private HostCodec.AsyncSink sink(MediaCodec.Callback callback) {
    if (callback == null) return null;
    return new HostCodec.AsyncSink() {
      @Override
      public void onInputBufferAvailable(int index) {
        postNativeEvent(CB_INPUT_AVAILABLE, index, null);
      }

      @Override
      public void onOutputFormatChanged(MediaFormat format) {
        postNativeEvent(CB_OUTPUT_FORMAT_CHANGE, 0, formatMap(format));
      }

      @Override
      public void onOutputBufferAvailable(int index, BufferInfo info) {
        postNativeEvent(CB_OUTPUT_AVAILABLE, index, info);
      }
    };
  }

  private void postNativeEvent(int cbType, int index, Object obj) {
    ReflectionHelpers.callInstanceMethod(
        MediaCodec.class,
        realCodec,
        "postEventFromNative",
        ClassParameter.from(int.class, EVENT_CALLBACK),
        ClassParameter.from(int.class, cbType),
        ClassParameter.from(int.class, index),
        ClassParameter.from(Object.class, obj));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> formatMap(MediaFormat format) {
    try {
      Map<String, Object> internal = ReflectionHelpers.callInstanceMethod(format, "getMap");
      if (internal != null) return new HashMap<>(internal);
    } catch (RuntimeException ignored) {
    }
    return new HashMap<>();
  }

  @Implementation(maxSdk = 25)
  @Override
  protected void native_configure(
      String[] keys, Object[] values, Surface surface, MediaCrypto crypto, int flags) {
    configure(format(keys, values), () -> super.native_configure(keys, values, surface, crypto, flags));
  }

  @Implementation(minSdk = 26, maxSdk = 26)
  @Override
  protected void native_configure(
      String[] keys,
      Object[] values,
      Surface surface,
      MediaCrypto crypto,
      IBinder descramblerBinder,
      int flags) {
    configure(format(keys, values), () -> super.native_configure(keys, values, surface, crypto, descramblerBinder, flags));
  }

  @Implementation(minSdk = 27)
  @Override
  protected void native_configure(
      String[] keys,
      Object[] values,
      Surface surface,
      MediaCrypto crypto,
      @ClassName("android.os.IHwBinder") Object descramblerBinder,
      int flags) {
    configure(format(keys, values), () -> super.native_configure(keys, values, surface, crypto, descramblerBinder, flags));
  }

  @Implementation
  @Override
  protected void native_start() {
    if (host == null) super.native_start();
    else host.start();
  }

  @Implementation
  @Override
  protected void native_flush() {
    if (host == null) super.native_flush();
    else host.flush();
  }

  @Implementation
  protected void native_stop() {
    if (host != null) host.stop();
  }

  @Implementation
  protected void native_reset() {
    callback = null;
    if (host != null) host.reset();
  }

  @Implementation
  protected void native_release() {
    if (host != null) host.stop();
  }

  @Implementation
  @Override
  protected ByteBuffer[] getBuffers(boolean input) {
    return host == null ? super.getBuffers(input) : host.buffers(input);
  }

  @Implementation
  @Override
  protected ByteBuffer getBuffer(boolean input, int index) {
    return host == null ? super.getBuffer(input, index) : host.buffer(input, index);
  }

  @Implementation
  @Override
  protected int native_dequeueInputBuffer(long timeoutUs) {
    return host == null ? super.native_dequeueInputBuffer(timeoutUs) : host.dequeueInputBuffer(timeoutUs);
  }

  @Implementation
  @Override
  protected void native_queueInputBuffer(
      int index, int offset, int size, long presentationTimeUs, int flags) {
    if (host == null) super.native_queueInputBuffer(index, offset, size, presentationTimeUs, flags);
    else host.queueInputBuffer(index, offset, size, presentationTimeUs, flags);
  }

  @Implementation
  @Override
  protected int native_dequeueOutputBuffer(BufferInfo info, long timeoutUs) {
    return host == null
        ? super.native_dequeueOutputBuffer(info, timeoutUs)
        : host.dequeueOutputBuffer(info, timeoutUs);
  }

  @Implementation
  @Override
  protected void releaseOutputBuffer(int index, boolean renderer) {
    if (host == null) super.releaseOutputBuffer(index, renderer);
    else host.releaseOutputBuffer(index);
  }

  @Implementation
  @Override
  protected void releaseOutputBuffer(int index, long renderTimestampNs) {
    if (host == null) super.releaseOutputBuffer(index, renderTimestampNs);
    else host.releaseOutputBuffer(index);
  }

  @Implementation
  @Override
  protected MediaFormat getOutputFormat() {
    return host == null ? super.getOutputFormat() : host.outputFormat();
  }

  @Implementation
  protected MediaFormat getOutputFormat(int index) {
    return host == null ? super.getOutputFormat() : host.outputFormat();
  }

  @Implementation
  @Override
  protected MediaFormat getInputFormat() {
    return host == null ? super.getInputFormat() : host.inputFormat();
  }

  /** The configure call's keys and values as a format, as Robolectric rebuilds them. */
  private static MediaFormat format(String[] keys, Object[] values) {
    MediaFormat format = new MediaFormat();
    if (keys == null || values == null) return format;
    for (int i = 0; i < keys.length && i < values.length; i++) {
      Object value = values[i];
      if (value == null || value instanceof ByteBuffer) format.setByteBuffer(keys[i], (ByteBuffer) value);
      else if (value instanceof Integer v) format.setInteger(keys[i], v);
      else if (value instanceof Long v) format.setLong(keys[i], v);
      else if (value instanceof Float v) format.setFloat(keys[i], v);
      else if (value instanceof String v) format.setString(keys[i], v);
    }
    return format;
  }
}
