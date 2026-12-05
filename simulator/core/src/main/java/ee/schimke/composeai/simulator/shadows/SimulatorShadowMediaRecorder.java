package ee.schimke.composeai.simulator.shadows;

import android.media.AudioFormat;
import android.media.MediaRecorder;
import ee.schimke.composeai.simulator.VirtualMicrophone;
import ee.schimke.composeai.simulator.media.HostCodecs;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowMediaRecorder;
import org.robolectric.util.ReflectionHelpers;

/**
 * {@code MediaRecorder} that records the simulator's microphone ({@link VirtualMicrophone}): from
 * {@code start} to {@code stop} (less any {@code pause}) what it hears is kept, then encoded by the
 * host's {@code ffmpeg} into the output file in the format asked for (AAC in MPEG-4 or 3GPP, ADTS,
 * Opus in Ogg or WebM; AMR where the host's {@code ffmpeg} has an AMR encoder, else AAC), or a WAV
 * without one; {@code getMaxAmplitude} follows the sound. Robolectric's wrote no file and its
 * amplitude stayed 0, so a voice recorder saved nothing and its meter never moved.
 *
 * <p>Video sources are not recorded: a recording with one has its audio only.
 *
 * <p>Added to the shadow map by {@code SimulatorSandbox}, in place of Robolectric's.
 */
@Implements(MediaRecorder.class)
public class SimulatorShadowMediaRecorder extends ShadowMediaRecorder {

  @RealObject private MediaRecorder recorder;

  private VirtualMicrophone.Reader reader;
  private Thread capture;
  private final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
  private volatile boolean paused;
  private int rate;
  private boolean audio;

  @Implementation
  @Override
  protected void setAudioSource(int audioSource) {
    super.setAudioSource(audioSource);
    audio = true;
  }

  @Implementation
  @Override
  protected void start() {
    super.start();
    // A video-only recording: nothing to hear.
    if (!audio) return;
    rate = getAudioSamplingRate() > 0 ? getAudioSamplingRate() : defaultRate();
    synchronized (pcm) {
      pcm.reset();
    }
    paused = false;
    VirtualMicrophone.Reader r =
        new VirtualMicrophone.Reader(rate, 1, AudioFormat.ENCODING_PCM_16BIT);
    reader = r;
    capture =
        new Thread(
            () -> {
              byte[] chunk = new byte[rate / 50 * 2];
              while (true) {
                int n = r.readBytes(chunk, 0, chunk.length, true);
                if (n <= 0) break;
                if (!paused) {
                  synchronized (pcm) {
                    pcm.write(chunk, 0, n);
                  }
                }
              }
            },
            "simulator-media-recorder");
    capture.setDaemon(true);
    capture.start();
    VirtualMicrophone.recording(this, true);
  }

  @Implementation
  protected void pause() {
    paused = true;
  }

  @Implementation
  protected void resume() {
    paused = false;
  }

  @Implementation
  protected int getMaxAmplitude() {
    VirtualMicrophone.Reader r = reader;
    return r == null ? 0 : r.takePeak();
  }

  @Implementation
  @Override
  protected void stop() {
    super.stop();
    byte[] recorded = finish();
    if (recorded == null) return;
    try {
      write(recorded);
    } catch (IOException e) {
      throw new IllegalStateException("could not write the recording: " + e.getMessage(), e);
    }
  }

  @Implementation
  @Override
  protected void reset() {
    finish();
    super.reset();
  }

  @Implementation
  @Override
  protected void release() {
    finish();
    super.release();
  }

  /** Stops hearing; what was heard, or null when nothing was recording. */
  private byte[] finish() {
    VirtualMicrophone.Reader r = reader;
    if (r == null) return null;
    reader = null;
    r.close();
    try {
      capture.join(1_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    VirtualMicrophone.recording(this, false);
    synchronized (pcm) {
      return pcm.toByteArray();
    }
  }

  private int defaultRate() {
    int encoder = getAudioEncoder();
    if (encoder == MediaRecorder.AudioEncoder.AMR_NB) return 8_000;
    if (encoder == MediaRecorder.AudioEncoder.AMR_WB) return 16_000;
    return 44_100;
  }

  /** [recorded] encoded into where the app asked for it. */
  private void write(byte[] recorded) throws IOException {
    File temp = File.createTempFile("recording", ".out");
    try {
      if (!encode(recorded, temp)) Files.write(temp.toPath(), wav(recorded, rate));
      String path = getOutputPath();
      if (path == null) path = ReflectionHelpers.getField(recorder, "mPath");
      File file = ReflectionHelpers.getField(recorder, "mFile");
      FileDescriptor fd = getOutputFileDescriptor();
      if (fd == null) fd = ReflectionHelpers.getField(recorder, "mFd");
      if (path != null) {
        Files.copy(temp.toPath(), new File(path).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      } else if (file != null) {
        Files.copy(temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      } else if (fd != null) {
        // From the file's start, and no longer than the recording; not closed: the descriptor is
        // the app's.
        FileChannel channel = new FileOutputStream(fd).getChannel();
        channel.truncate(0);
        channel.position(0);
        OutputStream out = Channels.newOutputStream(channel);
        Files.copy(temp.toPath(), out);
        out.flush();
      } else {
        throw new IOException("no output file");
      }
    } finally {
      temp.delete();
    }
  }

  /** [recorded] through the host's {@code ffmpeg} as the output format asks; false without one. */
  private boolean encode(byte[] recorded, File out) throws IOException {
    String ffmpeg = HostCodecs.ffmpegPath();
    if (ffmpeg == null) return false;
    for (List<String> codec : codecs()) {
      List<String> cmd = new ArrayList<>();
      cmd.addAll(
          List.of(
              ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "s16le", "-ar", "" + rate,
              "-ac", "1", "-i", "pipe:0"));
      if (getAudioEncodingBitRate() > 0) {
        cmd.add("-b:a");
        cmd.add("" + getAudioEncodingBitRate());
      }
      cmd.addAll(codec);
      cmd.add(out.getAbsolutePath());
      ProcessBuilder pb = new ProcessBuilder(cmd);
      pb.environment().remove("LD_LIBRARY_PATH");
      pb.environment().remove("DYLD_LIBRARY_PATH");
      pb.redirectErrorStream(true);
      Process p = pb.start();
      Thread feed =
          new Thread(
              () -> {
                try (OutputStream in = p.getOutputStream()) {
                  in.write(recorded);
                } catch (IOException ignored) {
                  // ffmpeg gave up: its exit says why.
                }
              });
      feed.start();
      p.getInputStream().readAllBytes();
      try {
        if (p.waitFor() == 0 && out.length() > 0) return true;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return false;
  }

  /** ffmpeg's codec and container for the output format, best first. */
  private List<List<String>> codecs() {
    List<String> aacMp4 = List.of("-c:a", "aac", "-f", "mp4");
    List<String> aac3gp = List.of("-c:a", "aac", "-f", "3gp");
    int format = getOutputFormat();
    int encoder = getAudioEncoder();
    boolean opus = encoder == MediaRecorder.AudioEncoder.OPUS;
    return switch (format) {
      case MediaRecorder.OutputFormat.AAC_ADTS -> List.of(List.of("-c:a", "aac", "-f", "adts"));
      case MediaRecorder.OutputFormat.AMR_NB ->
          List.of(List.of("-c:a", "libopencore_amrnb", "-ar", "8000", "-f", "amr"), aac3gp);
      case MediaRecorder.OutputFormat.AMR_WB ->
          List.of(List.of("-c:a", "libvo_amrwbenc", "-ar", "16000", "-f", "amr"), aac3gp);
      case MediaRecorder.OutputFormat.OGG -> List.of(List.of("-c:a", "libopus", "-f", "ogg"));
      case MediaRecorder.OutputFormat.WEBM ->
          List.of(List.of("-c:a", opus ? "libopus" : "libvorbis", "-f", "webm"));
      case MediaRecorder.OutputFormat.THREE_GPP ->
          encoder == MediaRecorder.AudioEncoder.AMR_NB
              ? List.of(List.of("-c:a", "libopencore_amrnb", "-ar", "8000", "-f", "3gp"), aac3gp)
              : List.of(aac3gp);
      default -> List.of(aacMp4);
    };
  }

  /** [pcm] (16-bit mono at [rate]) as a WAV file. */
  static byte[] wav(byte[] pcm, int rate) {
    ByteBuffer b = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
    b.put("RIFF".getBytes()).putInt(36 + pcm.length).put("WAVE".getBytes());
    b.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1);
    b.putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16);
    b.put("data".getBytes()).putInt(pcm.length).put(pcm);
    return b.array();
  }
}
