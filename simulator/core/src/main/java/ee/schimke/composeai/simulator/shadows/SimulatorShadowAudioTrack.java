package ee.schimke.composeai.simulator.shadows;

import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.PlaybackParams;
import android.os.Build;
import ee.schimke.composeai.simulator.media.HostAudio;
import java.nio.ByteBuffer;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowAudioTrack;

/**
 * Robolectric's {@code AudioTrack} shadow backed by {@link HostAudio}: PCM writes are paced in real
 * time with finite-buffer backpressure, {@code getPlaybackHeadPosition()} and {@code
 * getTimestamp()} advance smoothly at the track's sample rate (for Media3 / ExoPlayer's {@code
 * AudioTrackPositionTracker}), and audio streams to the host's speakers when unmuted.
 *
 * <p>Added to the shadow map by name by {@link SimulatorSandbox} unless {@code --audio none}.
 */
@Implements(className = "android.media.AudioTrack")
public class SimulatorShadowAudioTrack extends ShadowAudioTrack {

  private static final int DEFAULT_LATENCY_MS = 40;
  private static final int DEFAULT_OUTPUT_SAMPLE_RATE = 48_000;

  @RealObject private AudioTrack realTrack;
  private HostAudio.Track hostTrack;
  private float pendingLeftGain = 1.0f;
  private float pendingRightGain = 1.0f;
  private float pendingSpeed = 1.0f;

  private synchronized HostAudio.Track ensureTrack() {
    if (hostTrack != null) return hostTrack;
    int sampleRate = 44_100;
    int channels = 2;
    int encoding = AudioFormat.ENCODING_PCM_16BIT;
    try {
      AudioFormat fmt = realTrack.getFormat();
      if (fmt != null) {
        if (fmt.getSampleRate() > 0) sampleRate = fmt.getSampleRate();
        if (fmt.getChannelCount() > 0) channels = fmt.getChannelCount();
        if (fmt.getEncoding() != AudioFormat.ENCODING_INVALID) encoding = fmt.getEncoding();
      }
    } catch (RuntimeException ignored) {
      if (realTrack.getSampleRate() > 0) sampleRate = realTrack.getSampleRate();
      if (realTrack.getChannelCount() > 0) channels = realTrack.getChannelCount();
      if (realTrack.getAudioFormat() != AudioFormat.ENCODING_INVALID) {
        encoding = realTrack.getAudioFormat();
      }
    }
    int bufferFrames = 0;
    try {
      bufferFrames = super.native_get_buffer_size_frames();
    } catch (RuntimeException ignored) {
    }
    if (bufferFrames <= 0) bufferFrames = sampleRate / 4; // 250 ms default buffer
    hostTrack =
        HostAudio.get().openTrack("AudioTrack", sampleRate, channels, encoding, bufferFrames);
    hostTrack.setGain(pendingLeftGain, pendingRightGain);
    hostTrack.setPlaybackSpeed(pendingSpeed);
    return hostTrack;
  }

  @Implementation
  protected static int native_get_min_buff_size(
      int sampleRateInHz, int channelCount, int audioFormat) {
    if (sampleRateInHz <= 0 || channelCount <= 0) {
      return ShadowAudioTrack.native_get_min_buff_size(sampleRateInHz, channelCount, audioFormat);
    }
    int bps = HostAudio.bytesPerSample(audioFormat);
    if (bps <= 0) bps = 2;
    int frameBytes = channelCount * bps;
    // ~40 ms minimum buffer, rounded up to whole frames and at least 4096 bytes.
    int target = Math.max(4096, (sampleRateInHz / 25) * frameBytes);
    int frames = (target + frameBytes - 1) / frameBytes;
    return frames * frameBytes;
  }

  @Implementation
  protected static int native_get_output_sample_rate(int streamType) {
    return DEFAULT_OUTPUT_SAMPLE_RATE;
  }

  @Implementation(minSdk = Build.VERSION_CODES.N)
  protected int native_get_buffer_capacity_frames() {
    int size = super.native_get_buffer_size_frames();
    return size > 0 ? size : (hostTrack != null ? hostTrack.bufferSizeInFrames : 4096);
  }

  @Implementation
  @Override
  protected int native_get_latency() {
    int base = super.native_get_latency();
    return base > 0 ? base : DEFAULT_LATENCY_MS;
  }

  @Implementation
  @Override
  protected void play() {
    super.play();
    ensureTrack().play();
  }

  @Implementation
  protected void native_pause() {
    HostAudio.Track t = hostTrack;
    if (t != null) t.pause();
  }

  @Implementation
  protected void native_stop() {
    HostAudio.Track t = hostTrack;
    if (t != null) t.stop();
  }

  @Implementation
  @Override
  protected void flush() {
    super.flush();
    HostAudio.Track t = hostTrack;
    if (t != null) t.flush();
  }

  @Implementation
  protected void native_release() {
    HostAudio.Track t;
    synchronized (this) {
      t = hostTrack;
      hostTrack = null;
    }
    if (t != null) t.release();
  }

  @Implementation
  protected void native_setVolume(float left, float right) {
    synchronized (this) {
      pendingLeftGain = left;
      pendingRightGain = right;
      if (hostTrack != null) hostTrack.setGain(left, right);
    }
  }

  @Implementation
  @Override
  public void setPlaybackParams(PlaybackParams params) {
    super.setPlaybackParams(params);
    if (params != null) {
      try {
        float speed = params.getSpeed();
        if (speed > 0f) {
          synchronized (this) {
            pendingSpeed = speed;
            if (hostTrack != null) hostTrack.setPlaybackSpeed(speed);
          }
        }
      } catch (IllegalStateException ignored) {
        // Speed not set on this PlaybackParams.
      }
    }
  }

  @Implementation
  @Override
  protected int native_write_byte(
      byte[] audioData, int offsetInBytes, int sizeInBytes, int format, boolean isBlocking) {
    if (audioData == null || sizeInBytes <= 0) return 0;
    int written = ensureTrack().writeBytes(audioData, offsetInBytes, sizeInBytes, isBlocking);
    if (written > 0) {
      super.native_write_byte(audioData, offsetInBytes, written, format, isBlocking);
    }
    return written;
  }

  @Implementation(maxSdk = Build.VERSION_CODES.P)
  @Override
  protected int native_write_native_bytes(
      Object audioData, int positionInBytes, int sizeInBytes, int format, boolean isBlocking) {
    if (!(audioData instanceof ByteBuffer buffer) || sizeInBytes <= 0) return 0;
    return writeByteBuffer(buffer, positionInBytes, sizeInBytes, format, isBlocking);
  }

  @Implementation(minSdk = Build.VERSION_CODES.Q)
  @Override
  protected int native_write_native_bytes(
      ByteBuffer audioData, int positionInBytes, int sizeInBytes, int format, boolean isBlocking) {
    if (audioData == null || sizeInBytes <= 0) return 0;
    return writeByteBuffer(audioData, positionInBytes, sizeInBytes, format, isBlocking);
  }

  private int writeByteBuffer(
      ByteBuffer buffer, int positionInBytes, int sizeInBytes, int format, boolean isBlocking) {
    // Do NOT mutate buffer.position(): AudioTrack.write(ByteBuffer, ...) advances it by our
    // returned byte count.
    ByteBuffer dup = buffer.duplicate();
    int limit = Math.min(dup.limit(), positionInBytes + sizeInBytes);
    if (positionInBytes < 0 || positionInBytes >= limit) return 0;
    dup.position(positionInBytes);
    dup.limit(limit);
    int written = ensureTrack().writeBuffer(dup, limit - positionInBytes, isBlocking);
    if (written > 0) {
      ByteBuffer notify = buffer.duplicate();
      notify.position(positionInBytes);
      notify.limit(positionInBytes + written);
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        super.native_write_native_bytes(notify, positionInBytes, written, format, isBlocking);
      } else {
        super.native_write_native_bytes(
            (Object) notify, positionInBytes, written, format, isBlocking);
      }
    }
    return written;
  }

  @Implementation
  protected int native_write_short(
      short[] audioData, int offsetInShorts, int sizeInShorts, int format, boolean isBlocking) {
    if (audioData == null || sizeInShorts <= 0) return 0;
    return ensureTrack().writeShorts(audioData, offsetInShorts, sizeInShorts, isBlocking);
  }

  @Implementation
  protected int native_write_float(
      float[] audioData, int offsetInFloats, int sizeInFloats, int format, boolean isBlocking) {
    if (audioData == null || sizeInFloats <= 0) return 0;
    return ensureTrack().writeFloats(audioData, offsetInFloats, sizeInFloats, isBlocking);
  }

  @Implementation
  @Override
  protected int getPlaybackHeadPosition() {
    HostAudio.Track t = hostTrack;
    return t == null ? 0 : (int) (t.framesPlayed() & 0xFFFFFFFFL);
  }

  @Implementation
  protected int native_get_position() {
    return getPlaybackHeadPosition();
  }

  @Implementation
  protected int native_get_timestamp(long[] timeStamp) {
    HostAudio.Track t = hostTrack;
    return t != null && t.fillTimestamp(timeStamp) ? AudioTrack.SUCCESS : AudioTrack.ERROR;
  }

  @Implementation
  protected int native_get_underrun_count() {
    HostAudio.Track t = hostTrack;
    return t == null ? 0 : t.underrunCount();
  }
}
