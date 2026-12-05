package ee.schimke.composeai.simulator.shadows;

import android.media.AudioFormat;
import android.media.AudioRecord;
import ee.schimke.composeai.simulator.VirtualMicrophone;
import java.nio.ByteBuffer;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * {@code AudioRecord} on the simulator's microphone ({@link VirtualMicrophone}): from {@code
 * startRecording} each read gets what it hears at the record's rate, channels and encoding, a
 * blocking read waiting as long as a device's does. Robolectric's answered every read at once with
 * silence, so an app's capture loop spun and its level meter never moved.
 *
 * <p>Added to the shadow map by {@code SimulatorSandbox}, in place of Robolectric's.
 */
@Implements(AudioRecord.class)
public class SimulatorShadowAudioRecord {

  @RealObject private AudioRecord record;

  private VirtualMicrophone.Reader reader;

  @Implementation
  protected static int native_get_min_buff_size(int sampleRate, int channelCount, int format) {
    int sample =
        switch (format) {
          case AudioFormat.ENCODING_PCM_8BIT -> 1;
          case AudioFormat.ENCODING_PCM_FLOAT -> 4;
          default -> 2;
        };
    // 40 ms, as a device's input buffer.
    return Math.max(256, sampleRate / 25 * Math.max(1, channelCount) * sample);
  }

  @Implementation
  protected int native_start(int syncEvent, int sessionId) {
    synchronized (this) {
      if (reader == null) {
        reader =
            new VirtualMicrophone.Reader(
                record.getSampleRate(), record.getChannelCount(), record.getAudioFormat());
      }
    }
    VirtualMicrophone.recording(this, true);
    return AudioRecord.SUCCESS;
  }

  @Implementation
  protected void native_stop() {
    end();
  }

  @Implementation
  protected void native_release() {
    end();
  }

  @Implementation
  protected void native_finalize() {
    end();
  }

  private void end() {
    VirtualMicrophone.Reader was;
    synchronized (this) {
      was = reader;
      reader = null;
    }
    if (was != null) was.close();
    VirtualMicrophone.recording(this, false);
  }

  private synchronized VirtualMicrophone.Reader reader() {
    return reader;
  }

  @Implementation
  protected int native_read_in_byte_array(
      byte[] audioData, int offsetInBytes, int sizeInBytes, boolean isBlocking) {
    VirtualMicrophone.Reader r = reader();
    if (r == null) return AudioRecord.ERROR_INVALID_OPERATION;
    return r.readBytes(audioData, offsetInBytes, sizeInBytes, isBlocking);
  }

  @Implementation
  protected int native_read_in_short_array(
      short[] audioData, int offsetInShorts, int sizeInShorts, boolean isBlocking) {
    VirtualMicrophone.Reader r = reader();
    if (r == null) return AudioRecord.ERROR_INVALID_OPERATION;
    return r.readShorts(audioData, offsetInShorts, sizeInShorts, isBlocking);
  }

  @Implementation
  protected int native_read_in_float_array(
      float[] audioData, int offsetInFloats, int sizeInFloats, boolean isBlocking) {
    VirtualMicrophone.Reader r = reader();
    if (r == null) return AudioRecord.ERROR_INVALID_OPERATION;
    return r.readFloats(audioData, offsetInFloats, sizeInFloats, isBlocking);
  }

  /** The platform writes from the buffer's start, whatever its position. */
  @Implementation
  protected int native_read_in_direct_buffer(Object buffer, int sizeInBytes, boolean isBlocking) {
    VirtualMicrophone.Reader r = reader();
    if (r == null) return AudioRecord.ERROR_INVALID_OPERATION;
    ByteBuffer target = (ByteBuffer) buffer;
    int size = Math.min(sizeInBytes, target.capacity());
    byte[] bytes = new byte[size];
    int read = r.readBytes(bytes, 0, size, isBlocking);
    ByteBuffer at = target.duplicate();
    at.clear();
    at.put(bytes, 0, read);
    return read;
  }

  @Implementation
  protected boolean native_setInputDevice(int deviceId) {
    return true;
  }
}
