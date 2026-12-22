package ee.schimke.composeai.simulator.media;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import org.lwjgl.stb.STBVorbis;
import org.lwjgl.stb.STBVorbisInfo;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Ogg Vorbis, the sounds most games ship, on a host with no {@code ffmpeg}: stb_vorbis, which LWJGL
 * carries for each host the simulator runs on.
 */
final class Vorbis {
  /** As much of a file as {@link #is} looks at: an Ogg page's longest header, and what follows. */
  static final int HEADER_BYTES = 27 + 255 + 7;

  private static final int FRAMES = 4096;

  private Vorbis() {}

  /** Whether [bytes], a file or its first {@link #HEADER_BYTES}, are an Ogg file whose first stream is Vorbis (not Opus or FLAC). */
  static boolean is(byte[] bytes) {
    if (bytes.length < 35 || bytes[0] != 'O' || bytes[1] != 'g' || bytes[2] != 'g' || bytes[3] != 'S') {
      return false;
    }
    int packet = 27 + (bytes[26] & 0xff); // after the page's header and its segment table
    byte[] start = {1, 'v', 'o', 'r', 'b', 'i', 's'};
    if (packet + start.length > bytes.length) return false;
    for (int i = 0; i < start.length; i++) if (bytes[packet + i] != start[i]) return false;
    return true;
  }

  /** [bytes] as 16-bit LE PCM, at most [maxOutputBytes] of it, or null when they do not decode. */
  static HostAudioDecoder.DecodedPcm decode(byte[] bytes, int maxOutputBytes) {
    ByteBuffer file = MemoryUtil.memAlloc(bytes.length);
    ShortBuffer samples = null;
    long decoder = 0;
    try (MemoryStack stack = MemoryStack.stackPush()) {
      file.put(bytes).flip();
      IntBuffer error = stack.mallocInt(1);
      decoder = STBVorbis.stb_vorbis_open_memory(file, error, null);
      if (decoder == 0) return null;
      STBVorbisInfo info = STBVorbis.stb_vorbis_get_info(decoder, STBVorbisInfo.malloc(stack));
      int channels = Math.min(2, info.channels());
      samples = MemoryUtil.memAllocShort(FRAMES * channels);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] chunk = new byte[FRAMES * channels * 2];
      ShortBuffer littleEndian = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
      while (out.size() < maxOutputBytes) {
        int frames = STBVorbis.stb_vorbis_get_samples_short_interleaved(decoder, channels, samples);
        if (frames <= 0) break;
        littleEndian.clear();
        littleEndian.put(0, samples, 0, frames * channels);
        out.write(chunk, 0, Math.min(frames * channels * 2, maxOutputBytes - out.size()));
      }
      if (out.size() == 0) return null;
      return new HostAudioDecoder.DecodedPcm(out.toByteArray(), info.sample_rate(), channels);
    } finally {
      if (decoder != 0) STBVorbis.stb_vorbis_close(decoder);
      if (samples != null) MemoryUtil.memFree(samples);
      MemoryUtil.memFree(file);
    }
  }
}
