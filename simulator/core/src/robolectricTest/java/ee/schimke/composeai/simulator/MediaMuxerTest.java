package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import ee.schimke.composeai.simulator.media.HostCodecs;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowMediaMuxer;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/** A MediaMuxer's file is an MP4 that a player opens, with the time its samples said. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = {SimulatorShadowMediaMuxer.class})
public class MediaMuxerTest {

  @Test
  public void aacSamplesMakeAPlayableMp4() throws Exception {
    String ffmpeg = HostCodecs.ffmpegPath();
    assumeTrue("needs ffmpeg", ffmpeg != null);
    // Two seconds of AAC frames, as an encoder gives them, from the host's ffmpeg.
    File adts = File.createTempFile("tone", ".aac");
    adts.deleteOnExit();
    run(ffmpeg, "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=2",
        "-ac", "1", "-c:a", "aac", "-f", "adts", adts.getAbsolutePath());
    byte[] stream = Files.readAllBytes(adts.toPath());

    File out = File.createTempFile("muxed", ".m4a");
    out.deleteOnExit();
    MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
    MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 1);
    // AAC-LC, 48 kHz, mono.
    format.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[] {0x11, (byte) 0x88}));
    int track = muxer.addTrack(format);
    muxer.start();
    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    int at = 0;
    long frames = 0;
    while (at + 7 <= stream.length) {
      int length = ((stream[at + 3] & 0x03) << 11) | ((stream[at + 4] & 0xFF) << 3)
          | ((stream[at + 5] & 0xE0) >> 5);
      int header = (stream[at + 1] & 1) == 0 ? 9 : 7;
      ByteBuffer frame = ByteBuffer.wrap(stream, at + header, length - header);
      info.set(0, length - header, frames * 1024 * 1_000_000L / 48_000, 0);
      muxer.writeSampleData(track, frame.slice(), info);
      frames++;
      at += length;
    }
    muxer.stop();
    muxer.release();

    byte[] bytes = Files.readAllBytes(out.toPath());
    assertEquals("ftyp", new String(bytes, 4, 4, StandardCharsets.US_ASCII));
    String probe =
        run(ffmpeg.replaceAll("ffmpeg$", "ffprobe"), "-v", "error", "-show_entries",
            "stream=codec_name,sample_rate,channels:format=duration", "-of", "default=nw=1",
            out.getAbsolutePath());
    assertTrue(probe, probe.contains("codec_name=aac"));
    assertTrue(probe, probe.contains("sample_rate=48000"));
    assertTrue(probe, probe.contains("channels=1"));
    double duration =
        Double.parseDouble(probe.replaceAll("(?s).*duration=([0-9.]+).*", "$1"));
    assertTrue(probe, Math.abs(duration - 2.0) < 0.1);
    // And it decodes: every frame, to two seconds of sound.
    String decoded = run(ffmpeg, "-v", "error", "-i", out.getAbsolutePath(), "-f", "s16le", "-");
    assertTrue("decoded " + decoded.length(), decoded.length() > 48_000 * 2 * 19 / 10);
  }

  /** A track that starts a second after the other still starts a second in. */
  @Test
  public void aLaterTrackKeepsItsDelay() throws Exception {
    String ffmpeg = HostCodecs.ffmpegPath();
    assumeTrue("needs ffmpeg", ffmpeg != null);
    File adts = File.createTempFile("tone", ".aac");
    adts.deleteOnExit();
    run(ffmpeg, "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=2",
        "-ac", "1", "-c:a", "aac", "-f", "adts", adts.getAbsolutePath());
    byte[] stream = Files.readAllBytes(adts.toPath());
    File out = File.createTempFile("muxed", ".m4a");
    out.deleteOnExit();
    MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
    int[] tracks = new int[2];
    for (int i = 0; i < 2; i++) {
      MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 1);
      format.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[] {0x11, (byte) 0x88}));
      tracks[i] = muxer.addTrack(format);
    }
    muxer.start();
    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    for (int i = 0; i < 2; i++) {
      int at = 0;
      long frames = 0;
      while (at + 7 <= stream.length) {
        int length = ((stream[at + 3] & 0x03) << 11) | ((stream[at + 4] & 0xFF) << 3)
            | ((stream[at + 5] & 0xE0) >> 5);
        int header = (stream[at + 1] & 1) == 0 ? 9 : 7;
        // Times from 5 s, as an encoder's clock gives them; the second track a second later.
        long timeUs = 5_000_000L + i * 1_000_000L + frames * 1024 * 1_000_000L / 48_000;
        info.set(0, length - header, timeUs, 0);
        muxer.writeSampleData(tracks[i], ByteBuffer.wrap(stream, at + header, length - header).slice(), info);
        frames++;
        at += length;
      }
    }
    muxer.stop();
    muxer.release();
    String probe =
        run(ffmpeg.replaceAll("ffmpeg$", "ffprobe"), "-v", "error", "-show_entries",
            "stream=start_time:format=duration", "-of", "default=nw=1", out.getAbsolutePath());
    String[] starts = probe.replaceAll("(?s)[^\\n]*start_time=([0-9.]+)", "$1 ").trim().split("\\s+");
    assertTrue(probe, Math.abs(Double.parseDouble(starts[0])) < 0.05);
    assertTrue(probe, Math.abs(Double.parseDouble(starts[1]) - 1.0) < 0.05);
    double duration = Double.parseDouble(probe.replaceAll("(?s).*duration=([0-9.]+).*", "$1"));
    assertTrue(probe, Math.abs(duration - 3.0) < 0.1);
  }

  private static String run(String... cmd) throws Exception {
    ProcessBuilder pb = new ProcessBuilder(List.of(cmd));
    pb.environment().remove("LD_LIBRARY_PATH");
    pb.redirectErrorStream(true);
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
    assertEquals(out.length() > 500 ? out.substring(0, 500) : out, 0, p.waitFor());
    return out;
  }
}
