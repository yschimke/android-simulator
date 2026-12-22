package ee.schimke.composeai.simulator.media;

import ee.schimke.composeai.simulator.errors.ErrorReport;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;

/**
 * Decodes audio files, streams and byte buffers to 16-bit signed little-endian PCM for {@code
 * MediaPlayer} and {@code SoundPool}, using the host's {@code ffmpeg} when present and falling back
 * to {@link Vorbis} (Ogg Vorbis) and JDK {@link AudioSystem} (WAV/AIFF/AU) otherwise.
 */
public final class HostAudioDecoder {

  public static final int DEFAULT_SAMPLE_RATE = 44_100;
  public static final int DEFAULT_CHANNELS = 2;
  private static final int SILENCE_SAMPLE_RATE = 8_000;

  /** Decoded PCM buffer held in memory (for {@code SoundPool} or short clips). */
  public record DecodedPcm(byte[] pcm16, int sampleRate, int channels) {
    public int durationMs() {
      int frameBytes = Math.max(1, channels * 2);
      long frames = pcm16.length / frameBytes;
      return (int) (frames * 1000L / Math.max(1, sampleRate));
    }
  }

  /**
   * Decodes [bytes] (an audio file in memory, such as a raw resource) into 16-bit LE PCM, or null
   * when no decoder can read it.
   */
  public static DecodedPcm decodeBytes(byte[] bytes, int maxOutputBytes) {
    if (bytes == null || bytes.length == 0) return null;
    String ffmpeg = HostCodecs.ffmpegPath();
    if (ffmpeg != null) {
      DecodedPcm decoded = decodeWithFfmpeg(ffmpeg, "pipe:0", bytes, maxOutputBytes);
      if (decoded != null) return decoded;
    }
    try {
      return decodeWithoutFfmpeg(new ByteArrayInputStream(bytes), maxOutputBytes);
    } catch (IOException e) {
      return null;
    }
  }

  /** Decodes a local file into 16-bit LE PCM, or null when unreadable. */
  public static DecodedPcm decodeFile(File file, int maxOutputBytes) {
    if (file == null || !file.isFile()) return null;
    String ffmpeg = HostCodecs.ffmpegPath();
    if (ffmpeg != null) {
      DecodedPcm decoded = decodeWithFfmpeg(ffmpeg, file.getAbsolutePath(), null, maxOutputBytes);
      if (decoded != null) return decoded;
    }
    try (InputStream in = new BufferedInputStream(new java.io.FileInputStream(file))) {
      return decodeWithoutFfmpeg(in, maxOutputBytes);
    } catch (IOException e) {
      return null;
    }
  }

  /** Only a Vorbis file is read whole; another streams, as far as [maxOutputBytes]. */
  private static DecodedPcm decodeWithoutFfmpeg(InputStream in, int maxOutputBytes)
      throws IOException {
    in.mark(Vorbis.HEADER_BYTES);
    byte[] header = in.readNBytes(Vorbis.HEADER_BYTES);
    in.reset();
    if (!Vorbis.is(header)) return decodeWithAudioSystem(in, maxOutputBytes);
    try {
      return Vorbis.decode(in.readAllBytes(), maxOutputBytes);
    } catch (LinkageError e) {
      return null; // no LWJGL natives for this host
    }
  }

  /**
   * What stands in for a sound of the app's that nothing here decodes, so that it plays (and ends)
   * unheard rather than failing: [durationMs] of silence, or a second when that is not known. Says
   * so in the {@link ErrorReport}.
   */
  public static DecodedPcm silence(String what, int durationMs, int maxOutputBytes) {
    ErrorReport.simulator(
        "audio",
        "cannot decode "
            + what
            + ", so it plays as silence"
            + (HostCodecs.ffmpegPath() == null ? "; install ffmpeg to hear it" : ""));
    long bytes = 2L * SILENCE_SAMPLE_RATE * (durationMs > 0 ? durationMs : 1000) / 1000;
    return new DecodedPcm(
        new byte[(int) Math.max(2, Math.min(bytes, maxOutputBytes) / 2 * 2)],
        SILENCE_SAMPLE_RATE,
        1);
  }

  /**
   * Starts a streaming {@code ffmpeg} decoder process outputting 44.1 kHz stereo 16-bit LE PCM on
   * stdout, optionally seeking to {@code startMs}. Returns null when {@code ffmpeg} is unavailable.
   */
  public static Process startStream(String inputSpec, int startMs) throws IOException {
    String ffmpeg = HostCodecs.ffmpegPath();
    if (ffmpeg == null || inputSpec == null || inputSpec.isEmpty()) return null;
    List<String> cmd = new ArrayList<>();
    cmd.add(ffmpeg);
    cmd.addAll(List.of("-hide_banner", "-loglevel", "error"));
    if (startMs > 0) {
      cmd.add("-ss");
      cmd.add(String.format(java.util.Locale.ROOT, "%.3f", startMs / 1000.0));
    }
    cmd.addAll(
        List.of(
            "-i",
            inputSpec,
            "-vn",
            "-f",
            "s16le",
            "-ar",
            "" + DEFAULT_SAMPLE_RATE,
            "-ac",
            "" + DEFAULT_CHANNELS,
            "-flush_packets",
            "1",
            "pipe:1"));
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.environment().remove("LD_LIBRARY_PATH");
    pb.environment().remove("DYLD_LIBRARY_PATH");
    return pb.start();
  }

  /** Best-effort duration lookup in milliseconds for a local file using {@link MediaFiles}. */
  public static int probeDurationMs(File file) {
    if (file == null || !file.isFile()) return -1;
    try {
      List<MediaFiles.Track> tracks = MediaFiles.read(file.toPath());
      if (tracks != null) {
        for (MediaFiles.Track t : tracks) {
          Object d = t.format.get("durationUs");
          if (d instanceof Long us && us > 0) return (int) (us / 1000L);
        }
      }
    } catch (IOException | RuntimeException ignored) {
    }
    return -1;
  }

  private static DecodedPcm decodeWithFfmpeg(
      String ffmpeg, String input, byte[] stdinBytes, int maxOutputBytes) {
    Process process = null;
    try {
      ProcessBuilder pb =
          new ProcessBuilder(
              ffmpeg,
              "-hide_banner",
              "-loglevel",
              "error",
              "-i",
              input,
              "-vn",
              "-f",
              "s16le",
              "-ar",
              "" + DEFAULT_SAMPLE_RATE,
              "-ac",
              "" + DEFAULT_CHANNELS,
              "pipe:1");
      pb.environment().remove("LD_LIBRARY_PATH");
      pb.environment().remove("DYLD_LIBRARY_PATH");
      process = pb.start();
      if (stdinBytes != null) {
        Process running = process;
        Thread writer =
            new Thread(
                () -> {
                  try (OutputStream os = running.getOutputStream()) {
                    os.write(stdinBytes);
                  } catch (IOException ignored) {
                  }
                },
                "host-audio-decode-in");
        writer.setDaemon(true);
        writer.start();
      } else {
        process.getOutputStream().close();
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      try (InputStream in = process.getInputStream()) {
        int n;
        while ((n = in.read(buf)) >= 0) {
          int allow = Math.min(n, maxOutputBytes - out.size());
          if (allow > 0) out.write(buf, 0, allow);
          if (out.size() >= maxOutputBytes) break;
        }
      }
      process.waitFor(5, TimeUnit.SECONDS);
      byte[] pcm = out.toByteArray();
      int frameBytes = DEFAULT_CHANNELS * 2;
      int aligned = (pcm.length / frameBytes) * frameBytes;
      if (aligned <= 0) return null;
      if (aligned != pcm.length) pcm = java.util.Arrays.copyOf(pcm, aligned);
      return new DecodedPcm(pcm, DEFAULT_SAMPLE_RATE, DEFAULT_CHANNELS);
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      return null;
    } finally {
      if (process != null) process.destroyForcibly();
    }
  }

  private static DecodedPcm decodeWithAudioSystem(InputStream raw, int maxOutputBytes) {
    InputStream buffered = raw.markSupported() ? raw : new BufferedInputStream(raw);
    try (AudioInputStream src = AudioSystem.getAudioInputStream(buffered)) {
      AudioFormat base = src.getFormat();
      int rate = base.getSampleRate() > 0 ? Math.round(base.getSampleRate()) : DEFAULT_SAMPLE_RATE;
      int ch = Math.max(1, Math.min(2, base.getChannels() > 0 ? base.getChannels() : 2));
      AudioFormat target = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, rate, 16, ch, ch * 2, rate, false);
      try (AudioInputStream pcmIn = AudioSystem.getAudioInputStream(target, src)) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = pcmIn.read(buf)) >= 0) {
          int allow = Math.min(n, maxOutputBytes - out.size());
          if (allow > 0) out.write(buf, 0, allow);
          if (out.size() >= maxOutputBytes) break;
        }
        byte[] pcm = out.toByteArray();
        int aligned = (pcm.length / (ch * 2)) * (ch * 2);
        if (aligned <= 0) return null;
        if (aligned != pcm.length) pcm = java.util.Arrays.copyOf(pcm, aligned);
        return new DecodedPcm(pcm, rate, ch);
      }
    } catch (UnsupportedAudioFileException | IOException | IllegalArgumentException e) {
      return null;
    }
  }

  private HostAudioDecoder() {}
}
