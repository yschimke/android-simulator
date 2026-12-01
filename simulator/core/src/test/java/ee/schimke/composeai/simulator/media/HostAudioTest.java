package ee.schimke.composeai.simulator.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.AudioMode;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class HostAudioTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void audioModeDefaults() {
    assertTrue(AudioMode.enabled(null));
    assertTrue(AudioMode.enabled("host"));
    assertTrue(AudioMode.enabled("mute"));
    assertFalse(AudioMode.enabled("none"));
    assertFalse(AudioMode.enabled("robolectric"));

    assertFalse(AudioMode.mutedByDefault(null, false));
    assertTrue(AudioMode.mutedByDefault(null, true));
    assertFalse(AudioMode.mutedByDefault("host", true));
    assertTrue(AudioMode.mutedByDefault("mute", false));
    assertTrue(AudioMode.mutedByDefault("none", false));
  }

  @Test
  public void nonBlockingBackpressureAndRealTimePacing() {
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    HostAudio engine = new HostAudio(clockNs::get, false);
    // 48 kHz stereo, 4800-frame buffer (100 ms).
    HostAudio.Track track =
        engine.openTrack("test", 48_000, 2, HostAudio.ENCODING_PCM_16BIT, 4_800);
    try {
      track.play();
      // Buffer holds 4800 frames = 19200 bytes. Trying to write 8000 frames accepts only 4800.
      byte[] chunk = sinePcm16(48_000, 2, 440.0, 8_000);
      int accepted = track.writeBytes(chunk, 0, chunk.length, false);
      assertEquals(4_800 * 4, accepted);
      assertEquals(4_800, track.framesWritten());
      assertEquals(0, track.framesPlayed());

      // Buffer is now full: non-blocking write returns 0.
      assertEquals(0, track.writeBytes(chunk, 0, chunk.length, false));

      // Advance clock by 50 ms -> 2400 frames played, 2400 frames free.
      clockNs.addAndGet(50_000_000L);
      assertEquals(2_400, track.framesPlayed());
      int accepted2 = track.writeBytes(chunk, 0, chunk.length, false);
      assertEquals(2_400 * 4, accepted2);
      assertEquals(7_200, track.framesWritten());

      // Pause holds head position even as clock advances.
      track.pause();
      clockNs.addAndGet(200_000_000L);
      assertEquals(2_400, track.framesPlayed());

      // Resume and advance 25 ms at 2x speed -> +2400 frames played (total 4800).
      track.setPlaybackSpeed(2.0f);
      track.play();
      clockNs.addAndGet(25_000_000L);
      assertEquals(4_800, track.framesPlayed());

      // Flush resets head and written count.
      track.flush();
      assertEquals(0, track.framesPlayed());
      assertEquals(0, track.framesWritten());
      assertTrue(track.lifetimeFramesWritten() >= 7_200);
      assertTrue(track.lifetimeFramesPlayed() >= 4_800);
    } finally {
      track.release();
    }
  }

  @Test
  public void underrunRebasesClockSoLateAudioDoesNotSkip() {
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    HostAudio engine = new HostAudio(clockNs::get, false);
    HostAudio.Track track =
        engine.openTrack("late", 44_100, 2, HostAudio.ENCODING_PCM_16BIT, 4_410);
    try {
      track.play();
      // 500 ms pass before first write arrives (typical while ExoPlayer buffers).
      clockNs.addAndGet(500_000_000L);
      assertEquals(0, track.framesPlayed());
      assertEquals(0, track.underrunCount());

      byte[] pcm = sinePcm16(44_100, 2, 440.0, 4_410);
      assertEquals(pcm.length, track.writeBytes(pcm, 0, pcm.length, false));
      // Immediately after writing, 0 frames should have been played yet!
      assertEquals(0, track.framesPlayed());

      // Advance 50 ms -> ~2205 frames played.
      clockNs.addAndGet(50_000_000L);
      assertEquals(2_205, track.framesPlayed());
    } finally {
      track.release();
    }
  }

  @Test
  public void pcmFloatAndShortConversionAndWavRecording() throws Exception {
    AtomicLong clockNs = new AtomicLong(0L);
    HostAudio engine = new HostAudio(clockNs::get, false);
    Path wav = new File(tmp.getRoot(), "capture.wav").toPath();
    engine.startRecording(wav);

    HostAudio.Track floatTrack =
        engine.openTrack("float", 44_100, 2, HostAudio.ENCODING_PCM_FLOAT, 8_820);
    try {
      floatTrack.play();
      float[] floats = new float[4_410 * 2];
      for (int i = 0; i < 4_410; i++) {
        float s = (float) (0.5 * Math.sin(2 * Math.PI * 440.0 * i / 44_100.0));
        floats[i * 2] = s;
        floats[i * 2 + 1] = s;
      }
      int written = floatTrack.writeFloats(floats, 0, floats.length, false);
      assertEquals(floats.length, written);
      assertTrue("non-silent frames detected", floatTrack.nonSilentFrames() > 3_000);
      HostAudio.StatusSnapshot snap = engine.status();
      assertTrue("peak above -20 dBFS: " + snap.peakDb(), snap.peakDb() > -20.0);
      assertTrue("rms above -25 dBFS: " + snap.rmsDb(), snap.rmsDb() > -25.0);
    } finally {
      floatTrack.release();
    }

    HostAudio.RecordingResult rec = engine.stopRecording();
    assertNotNull(rec);
    assertEquals(44_100, rec.sampleRate());
    assertEquals(2, rec.channels());
    assertEquals(4_410 * 4L, rec.dataBytes());
    byte[] raw = Files.readAllBytes(wav);
    assertEquals(44 + 4_410 * 4, raw.length);
    assertEquals('R', raw[0]);
    assertEquals('I', raw[1]);
    assertEquals('F', raw[2]);
    assertEquals('F', raw[3]);
    assertEquals('W', raw[8]);
    assertEquals('A', raw[9]);
    assertEquals('V', raw[10]);
    assertEquals('E', raw[11]);
    int dataSize = ByteBuffer.wrap(raw, 40, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    assertEquals(4_410 * 4, dataSize);
  }

  @Test
  public void adtsHeaderMatchesAudioSpecificConfig() {
    // AAC-LC (objectType=2), 44.1 kHz (freqIdx=4), stereo (ch=2): 0x12 0x10.
    byte[] csd0 = HostCodecs.aacLcConfig(44_100, 2);
    byte[] header = HostCodec.adtsHeader(200, csd0, 44_100, 2);
    assertEquals(7, header.length);
    assertEquals(0xFF, header[0] & 0xFF);
    assertEquals(0xF1, header[1] & 0xFF);
    int frameLen =
        ((header[3] & 0x3) << 11) | ((header[4] & 0xFF) << 3) | ((header[5] & 0xE0) >>> 5);
    assertEquals(207, frameLen);
    byte[] framed = new byte[207];
    System.arraycopy(header, 0, framed, 0, 7);
    assertTrue(HostCodec.isAdtsFrame(framed));
  }

  @Test
  public void prebufferedWritesArePreservedUntilPlayOrClear() {
    AtomicLong clock = new AtomicLong(0);
    HostAudio audio = new HostAudio(clock::get, true);
    audio.setMuted(false);
    HostAudio.Track track = audio.openTrack("prebuf", 44_100, 2, HostAudio.ENCODING_PCM_16BIT, 8820);
    byte[] chunk = sinePcm16(44_100, 2, 440.0, 2_205);

    // Writing before play() preserves PCM in the host output queue instead of dropping it.
    assertEquals(chunk.length, track.writeBytes(chunk, 0, chunk.length, false));
    assertEquals(1, track.pendingHostChunks());
    assertEquals(2_205, track.framesWritten());

    track.flush();
    assertEquals(0, track.pendingHostChunks());

    // Prebuffer again, then clear on stop().
    assertEquals(chunk.length, track.writeBytes(chunk, 0, chunk.length, false));
    assertEquals(1, track.pendingHostChunks());
    track.stop();
    assertEquals(0, track.pendingHostChunks());
    track.release();
  }

  @Test
  public void audioDecoderReadsWavFileWithoutFfmpeg() throws Exception {
    String prev = System.getProperty("composeai.simulator.ffmpeg");
    System.setProperty("composeai.simulator.ffmpeg", "none");
    try {
      Path wav = tmp.newFile("fallback.wav").toPath();
      AtomicLong clock = new AtomicLong(0);
      HostAudio audio = new HostAudio(clock::get, false);
      audio.startRecording(wav);
      HostAudio.Track track = audio.openTrack("wav", 44_100, 2, HostAudio.ENCODING_PCM_16BIT, 8820);
      byte[] pcm = sinePcm16(44_100, 2, 440.0, 4_410);
      track.play();
      track.writeBytes(pcm, 0, pcm.length, false);
      track.release();
      audio.stopRecording();

      HostAudioDecoder.DecodedPcm decoded = HostAudioDecoder.decodeFile(wav.toFile(), 1024 * 1024);
      assertNotNull("AudioSystem WAV fallback must decode unbuffered File stream", decoded);
      assertEquals(44_100, decoded.sampleRate());
      assertEquals(2, decoded.channels());
      assertEquals(pcm.length, decoded.pcm16().length);
    } finally {
      if (prev == null) System.clearProperty("composeai.simulator.ffmpeg");
      else System.setProperty("composeai.simulator.ffmpeg", prev);
    }
  }

  @Test
  public void streamPullReturnsLiveLevelAndIncrementalPcm() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    // Headless/muted host audio still publishes stream chunks & live level for remote web viewers.
    HostAudio audio = new HostAudio(clock::get, false);
    audio.setStreamVolumeGain(0.5f);
    HostAudio.Track track = audio.openTrack("web", 44_100, 2, HostAudio.ENCODING_PCM_16BIT, 17_640);
    byte[] chunk1 = sinePcm16(44_100, 2, 440.0, 2_205);
    byte[] chunk2 = sinePcm16(44_100, 2, 880.0, 2_205);

    track.play();
    track.writeBytes(chunk1, 0, chunk1.length, false);

    // Level-only pull (default muted browser): reports active level with zero PCM bytes.
    HostAudio.StreamPull mutedPull = audio.pullStream(-1, false, 65_536);
    assertTrue(mutedPull.playing());
    assertTrue("live level reflects signal, was " + mutedPull.level(), mutedPull.level() > 0.3);
    assertEquals(0, mutedPull.pcm16().length);
    assertEquals(1, mutedPull.seq());

    // Initial unmute (sinceSeq < 0) anchors at live tail without replaying old chunks.
    HostAudio.StreamPull anchor = audio.pullStream(-1, true, 65_536);
    assertEquals(0, anchor.pcm16().length);
    assertEquals(1, anchor.seq());

    // Next write streams incrementally when pulling with sinceSeq = anchor.seq().
    clock.addAndGet(50_000_000L);
    track.writeBytes(chunk2, 0, chunk2.length, false);
    HostAudio.StreamPull pcmPull = audio.pullStream(anchor.seq(), true, 65_536);
    assertEquals(2, pcmPull.seq());
    assertEquals(44_100, pcmPull.sampleRate());
    assertEquals(2, pcmPull.channels());
    assertEquals(chunk2.length, pcmPull.pcm16().length);

    // Once paused, live visual level settles immediately to 0.
    track.pause();
    HostAudio.StreamPull pausedPull = audio.pullStream(pcmPull.seq(), false, 65_536);
    assertFalse(pausedPull.playing());
    assertEquals(0.0, pausedPull.level(), 1e-6);

    // Playing again without fresh writes decays level to 0 after 400 ms.
    track.play();
    clock.addAndGet(500_000_000L);
    HostAudio.StreamPull decayedPull = audio.pullStream(pcmPull.seq(), false, 65_536);
    assertEquals(0.0, decayedPull.level(), 1e-6);
    track.release();
  }

  private static byte[] sinePcm16(int sampleRate, int channels, double freqHz, int frames) {
    ByteBuffer bb = ByteBuffer.allocate(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < frames; i++) {
      short s = (short) Math.round(16000.0 * Math.sin(2.0 * Math.PI * freqHz * i / sampleRate));
      for (int c = 0; c < channels; c++) bb.putShort(s);
    }
    return bb.array();
  }
}
