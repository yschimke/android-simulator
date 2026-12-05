package ee.schimke.composeai.simulator.shadows;

import android.media.MediaCodec;
import android.media.MediaMuxer;
import ee.schimke.composeai.simulator.media.Mp4Writer;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowMediaMuxer;

/**
 * {@code MediaMuxer} that writes a real MP4 or 3GPP file ({@link Mp4Writer}) for AAC audio and
 * H.264 video tracks: the header, the samples and their index, so the recording plays and other
 * apps read it. Robolectric's wrote the samples back to back with no container, which no player
 * opens; a muxer of another output format (WebM, Ogg) or with another track type still does that.
 *
 * <p>Added to the shadow map by {@code SimulatorSandbox}, in place of Robolectric's.
 */
@Implements(MediaMuxer.class)
public class SimulatorShadowMediaMuxer extends ShadowMediaMuxer {

  private static final class Muxer {
    final FileDescriptor fd;
    final int format;
    Mp4Writer mp4;
    /** Robolectric's muxer for this one, once a track the MP4 writer cannot take is added. */
    long fallback;

    Muxer(FileDescriptor fd, int format) {
      this.fd = fd;
      this.format = format;
    }
  }

  private static final Map<Long, Muxer> MUXERS = new ConcurrentHashMap<>();
  private static final AtomicLong NEXT = new AtomicLong(0x5100_0000_0000L);

  @Implementation
  protected static long nativeSetup(FileDescriptor fd, int format) throws IOException {
    long id = NEXT.incrementAndGet();
    Muxer muxer = new Muxer(fd, format);
    if (format == MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        || format == MediaMuxer.OutputFormat.MUXER_OUTPUT_3GPP) {
      muxer.mp4 = new Mp4Writer(format == MediaMuxer.OutputFormat.MUXER_OUTPUT_3GPP);
    } else {
      muxer.fallback = ShadowMediaMuxer.nativeSetup(fd, format);
    }
    MUXERS.put(id, muxer);
    return id;
  }

  @Implementation
  protected static int nativeAddTrack(long nativeObject, String[] keys, Object[] values) {
    Muxer muxer = MUXERS.get(nativeObject);
    if (muxer == null) return ShadowMediaMuxer.nativeAddTrack(nativeObject, keys, values);
    Map<String, Object> format = new HashMap<>();
    for (int i = 0; i < keys.length; i++) format.put(keys[i], values[i]);
    if (muxer.mp4 != null && !Mp4Writer.supports(String.valueOf(format.get("mime")))) {
      // Another codec: the samples as Robolectric wrote them, rather than a file missing a track.
      try {
        muxer.mp4.close();
        muxer.fallback = ShadowMediaMuxer.nativeSetup(muxer.fd, muxer.format);
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
      muxer.mp4 = null;
    }
    if (muxer.mp4 != null) return muxer.mp4.addTrack(format);
    return ShadowMediaMuxer.nativeAddTrack(muxer.fallback, keys, values);
  }

  @Implementation
  protected static void nativeWriteSampleData(
      long nativeObject,
      int trackIndex,
      ByteBuffer byteBuf,
      int offset,
      int size,
      long presentationTimeUs,
      int flags) {
    Muxer muxer = MUXERS.get(nativeObject);
    if (muxer == null || muxer.mp4 == null) {
      ShadowMediaMuxer.nativeWriteSampleData(
          muxer == null ? nativeObject : muxer.fallback,
          trackIndex,
          byteBuf,
          offset,
          size,
          presentationTimeUs,
          flags);
      return;
    }
    if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return;
    byte[] bytes = new byte[size];
    ByteBuffer d = byteBuf.duplicate();
    d.position(offset);
    d.get(bytes);
    try {
      muxer.mp4.write(
          trackIndex, bytes, presentationTimeUs, (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
    } catch (IOException e) {
      throw new IllegalStateException("could not write a sample: " + e.getMessage(), e);
    }
  }

  @Implementation
  protected static void nativeStop(long nativeObject) {
    Muxer muxer = MUXERS.remove(nativeObject);
    if (muxer == null) {
      ShadowMediaMuxer.nativeStop(nativeObject);
      return;
    }
    if (muxer.mp4 == null) {
      ShadowMediaMuxer.nativeStop(muxer.fallback);
      return;
    }
    try (Mp4Writer mp4 = muxer.mp4) {
      // From the file's start, and no longer than what is written: the descriptor is the app's,
      // so it is left open.
      FileChannel channel = new FileOutputStream(muxer.fd).getChannel();
      channel.truncate(0);
      channel.position(0);
      OutputStream out = Channels.newOutputStream(channel);
      mp4.finish(out);
      out.flush();
    } catch (IOException e) {
      throw new IllegalStateException("could not write the file: " + e.getMessage(), e);
    }
  }
}
