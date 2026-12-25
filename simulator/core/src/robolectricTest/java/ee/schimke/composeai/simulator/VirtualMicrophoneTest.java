package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Looper;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowAudioRecord;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowMediaRecorder;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/** What the phone's microphone hears, as an app's AudioRecord and MediaRecorder record it. */
@ExtendWith(RobolectricExtension.class)
@Config(
    sdk = 35,
    shadows = {SimulatorShadowAudioRecord.class, SimulatorShadowMediaRecorder.class})
public class VirtualMicrophoneTest {

  private static final int RATE = 16_000;

  @BeforeEach
  public void silence() throws Exception {
    VirtualMicrophone.command(new JSONObject().put("live", false).put("audio", ""));
  }

  @AfterEach
  public void quiet() throws Exception {
    silence();
    // A recorder stopped here is a closed event a second later: heard before the next test.
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
  }

  private static AudioRecord record() {
    int size =
        AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
    AudioRecord record =
        new AudioRecord(
            MediaRecorder.AudioSource.MIC,
            RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            size * 4);
    record.startRecording();
    return record;
  }

  /** A blocking read waits for the sound to be heard, and gets the tone: 440 Hz, half scale. */
  @Test
  public void aBlockingReadHearsTheToneInRealTime() throws Exception {
    VirtualMicrophone.command(new JSONObject().put("tone", 440));
    AudioRecord record = record();
    short[] samples = new short[RATE / 5];
    long started = System.nanoTime();
    assertEquals(samples.length, record.read(samples, 0, samples.length));
    long tookMs = (System.nanoTime() - started) / 1_000_000;
    record.stop();
    record.release();
    assertEquals(RATE, record.getSampleRate());
    assertTrue("read 200 ms of sound in " + tookMs + " ms", tookMs >= 150);
    int crossings = 0;
    int loudest = 0;
    for (int i = 1; i < samples.length; i++) {
      if ((samples[i - 1] < 0) != (samples[i] < 0)) crossings++;
      loudest = Math.max(loudest, Math.abs((int) samples[i]));
    }
    // 440 Hz for 0.2 s: 88 cycles, 176 crossings.
    assertTrue("crossings " + crossings, crossings >= 172 && crossings <= 180);
    assertTrue("loudest " + loudest, loudest > 15_000 && loudest < 17_000);
  }

  /** A live feed's samples are heard, resampled to the record's rate, until the feed stops. */
  @Test
  public void aLiveFeedIsHeardUntilItStops() throws Exception {
    AudioRecord record = record();
    short[] skip = new short[RATE / 20];
    record.read(skip, 0, skip.length);
    ByteBuffer feed = ByteBuffer.allocate(48_000 / 2 * 2).order(ByteOrder.LITTLE_ENDIAN);
    while (feed.hasRemaining()) feed.putShort((short) 1000);
    JSONObject reply =
        VirtualMicrophone.command(
            new JSONObject()
                .put("samples", new JSONObject().put("base64", Base64.getEncoder().encodeToString(feed.array())))
                .put("rate", 48_000));
    assertEquals("live", reply.getString("source"));
    short[] samples = new short[RATE / 4];
    record.read(samples, 0, samples.length);
    int heard = 0;
    for (short s : samples) if (Math.abs(s - 1000) <= 1) heard++;
    assertTrue("heard the feed in " + heard + " samples", heard > samples.length / 2);
    reply = VirtualMicrophone.command(new JSONObject().put("live", false));
    assertEquals("silence", reply.getString("source"));
    record.read(samples, 0, samples.length);
    for (short s : samples) assertEquals(0, s);
    record.release();
  }

  /** A MediaRecorder writes what it heard into its file, and its amplitude follows the sound. */
  @Test
  public void aMediaRecorderSavesWhatItHeard() throws Exception {
    VirtualMicrophone.command(new JSONObject().put("tone", 1000));
    File out = File.createTempFile("voice", ".m4a");
    out.deleteOnExit();
    MediaRecorder recorder = new MediaRecorder();
    recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
    recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
    recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
    recorder.setOutputFile(out.getAbsolutePath());
    recorder.prepare();
    recorder.start();
    Thread.sleep(400);
    int amplitude = recorder.getMaxAmplitude();
    recorder.stop();
    recorder.release();
    assertTrue("amplitude " + amplitude, amplitude > 10_000);
    byte[] bytes = Files.readAllBytes(out.toPath());
    String head = new String(bytes, 0, Math.min(12, bytes.length), "ISO-8859-1");
    if (ee.schimke.composeai.simulator.media.HostCodecs.ffmpegPath() != null) {
      assertTrue("an MPEG-4 file: " + head, head.contains("ftyp"));
    } else {
      assertTrue("a WAV file: " + head, head.startsWith("RIFF"));
    }
  }

  /** Recording starting is a {@code microphone} event, and all of it stopping for a second another. */
  @Test
  public void recordingIsAnEvent() throws Exception {
    Protocol protocol = Protocol.create();
    List<JSONObject> events = new ArrayList<>();
    protocol.addListener(events::add);
    VirtualMicrophone.install(protocol);
    AudioRecord record = record();
    assertEquals(1, events.size());
    assertEquals("microphone", events.get(0).getString("event"));
    assertEquals("open", events.get(0).getString("state"));
    record.stop();
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
    assertEquals(2, events.size());
    assertEquals("closed", events.get(1).getString("state"));
    record.release();
  }
}
