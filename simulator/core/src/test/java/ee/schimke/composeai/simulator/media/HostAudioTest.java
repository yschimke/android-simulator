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

  /** tone.ogg: half a second of a 440 Hz tone, 22050 Hz mono Vorbis. */
  @Test
  public void audioDecoderReadsOggVorbisWithoutFfmpeg() throws Exception {
    String prev = System.getProperty("composeai.simulator.ffmpeg");
    System.setProperty("composeai.simulator.ffmpeg", "none");
    try (java.io.InputStream in = HostAudioTest.class.getResourceAsStream("/media/tone.ogg")) {
      byte[] ogg = in.readAllBytes();
      HostAudioDecoder.DecodedPcm decoded = HostAudioDecoder.decodeBytes(ogg, 1024 * 1024);
      assertNotNull(decoded);
      assertEquals(22_050, decoded.sampleRate());
      assertEquals(1, decoded.channels());
      assertEquals(500, decoded.durationMs(), 30);
      int peak = 0;
      java.nio.ShortBuffer samples =
          java.nio.ByteBuffer.wrap(decoded.pcm16())
              .order(java.nio.ByteOrder.LITTLE_ENDIAN)
              .asShortBuffer();
      while (samples.hasRemaining()) peak = Math.max(peak, Math.abs(samples.get()));
      assertTrue("the tone is heard, peak " + peak, peak > 2000);
      assertEquals(1000, HostAudioDecoder.decodeBytes(ogg, 1000).pcm16().length);
    } finally {
      if (prev == null) System.clearProperty("composeai.simulator.ffmpeg");
      else System.setProperty("composeai.simulator.ffmpeg", prev);
    }
  }

  @Test
  public void streamPullPlaysPrebufferedPcmOnlyWhenPlayingAndMixesConcurrentTracks() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    // Headless/muted host audio still streams played PCM & live level for remote web viewers.
    HostAudio audio = new HostAudio(clock::get, false);
    audio.setStreamVolumeGain(0.5f);
    HostAudio.Track track1 = audio.openTrack("music", 44_100, 2, HostAudio.ENCODING_PCM_16BIT, 17_640);
    byte[] chunk1 = sinePcm16(44_100, 2, 440.0, 4_410); // 100 ms

    // Prebuffering before play() must NOT leak PCM or show playing level yet.
    track1.writeBytes(chunk1, 0, chunk1.length, false);
    HostAudio.StreamPull prebufPull = audio.pullStream(0, true, 65_536);
    assertFalse(prebufPull.playing());
    assertEquals(0.0, prebufPull.level(), 1e-6);
    assertEquals(0, prebufPull.pcm16().length);

    // Start playback and advance 50 ms: muted level-only pull reports active level with 0 PCM.
    track1.play();
    clock.addAndGet(50_000_000L);
    HostAudio.StreamPull mutedPull = audio.pullStream(-1, false, 65_536);
    assertTrue(mutedPull.playing());
    assertTrue("live level reflects signal, was " + mutedPull.level(), mutedPull.level() > 0.3);
    assertEquals(0, mutedPull.pcm16().length);
    assertEquals(1, mutedPull.seq());

    // Initial unmute (sinceSeq < 0) anchors at live tail without replaying old chunks.
    HostAudio.StreamPull anchor = audio.pullStream(-1, true, 65_536);
    assertEquals(0, anchor.pcm16().length);
    assertEquals(1, anchor.seq());

    // Start a second concurrent track (SFX) and advance 50 ms: both tracks must be MIXED into one
    // 50 ms slice (2205 stereo frames = 8820 bytes), NOT concatenated into 100 ms (17640 bytes).
    HostAudio.Track track2 = audio.openTrack("sfx", 44_100, 2, HostAudio.ENCODING_PCM_16BIT, 17_640);
    byte[] sfx = sinePcm16(44_100, 2, 880.0, 2_205); // 50 ms
    track2.play();
    track2.writeBytes(sfx, 0, sfx.length, false);
    clock.addAndGet(50_000_000L);

    HostAudio.StreamPull mixedPull = audio.pullStream(anchor.seq(), true, 65_536);
    assertEquals(2, mixedPull.seq());
    assertEquals(44_100, mixedPull.sampleRate());
    assertEquals(2, mixedPull.channels());
    assertEquals("concurrent 50 ms tracks mix to 50 ms (not 100 ms)", 2_205 * 4, mixedPull.pcm16().length);

    // Pause both tracks and write while paused: no PCM streams while paused, and level settles to 0.
    track1.pause();
    track2.pause();
    track1.writeBytes(sfx, 0, sfx.length, false);
    clock.addAndGet(50_000_000L);
    HostAudio.StreamPull pausedPull = audio.pullStream(mixedPull.seq(), true, 65_536);
    assertFalse(pausedPull.playing());
    assertEquals(0.0, pausedPull.level(), 1e-6);
    assertEquals(0, pausedPull.pcm16().length);

    // Flushing while paused discards buffered audio so resuming does not play it.
    track1.flush();
    track1.play();
    clock.addAndGet(500_000_000L);
    HostAudio.StreamPull afterFlush = audio.pullStream(pausedPull.seq(), true, 65_536);
    assertEquals(0, afterFlush.pcm16().length);
    assertEquals(0.0, afterFlush.level(), 1e-6);
    track1.release();
    track2.release();
  }

  @Test
  public void streamPullResamplesByPlaybackSpeed() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    HostAudio audio = new HostAudio(clock::get, false);
    HostAudio.Track track =
        audio.openTrack("fast", 44_100, 2, HostAudio.ENCODING_PCM_16BIT, 44_100);
    // Write 300 ms of source audio (13,230 frames).
    byte[] source = sinePcm16(44_100, 2, 440.0, 13_230);
    track.writeBytes(source, 0, source.length, false);
    track.setPlaybackSpeed(2.0f);
    track.play();

    // Advance 60 ms wall time at 2x speed: 120 ms of source frames played, resampled to 60 ms PCM.
    clock.addAndGet(60_000_000L);
    HostAudio.StreamPull fastPull = audio.pullStream(0, true, 65_536);
    assertEquals(44_100, fastPull.sampleRate());
    assertEquals(2, fastPull.channels());
    assertEquals("60 ms wall time at 2x streams 60 ms PCM", 2_646 * 4, fastPull.pcm16().length);

    // Switch to 0.5x speed and advance 60 ms wall time: 30 ms of source frames resampled to 60 ms.
    track.setPlaybackSpeed(0.5f);
    clock.addAndGet(60_000_000L);
    HostAudio.StreamPull slowPull = audio.pullStream(fastPull.seq(), true, 65_536);
    assertEquals("60 ms wall time at 0.5x streams 60 ms PCM", 2_646 * 4, slowPull.pcm16().length);
    track.release();
  }

  @Test
  public void streamPullPreservesPlayedClipAcrossStop() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    HostAudio audio = new HostAudio(clock::get, false);
    HostAudio.Track track =
        audio.openTrack("click", 44_100, 2, HostAudio.ENCODING_PCM_16BIT, 17_640);
    // Write 100 ms, play for 50 ms, then stop and release before any viewer pulls.
    byte[] clip = sinePcm16(44_100, 2, 660.0, 4_410);
    track.writeBytes(clip, 0, clip.length, false);
    track.play();
    clock.addAndGet(50_000_000L);
    track.stop();
    track.release();

    // Viewer pulling after stop/release still receives the 50 ms that played, not the unplayed tail.
    HostAudio.StreamPull pull = audio.pullStream(0, true, 65_536);
    assertEquals(2_205 * 4, pull.pcm16().length);
  }

  @Test
  public void streamPullPreservesSequentialTrackOffsetsBetweenPolls() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    HostAudio audio = new HostAudio(clock::get, false);
    HostAudio.Track trackA =
        audio.openTrack("first", 44_100, 2, HostAudio.ENCODING_PCM_16BIT, 17_640);
    HostAudio.Track trackB =
        audio.openTrack("second", 44_100, 2, HostAudio.ENCODING_PCM_16BIT, 17_640);
    byte[] toneA = sinePcm16(44_100, 2, 440.0, 2_205); // 50 ms
    byte[] toneB = sinePcm16(44_100, 2, 880.0, 2_205); // 50 ms

    // Play track A for 50 ms and pause, then play track B for 50 ms before a single pull.
    trackA.writeBytes(toneA, 0, toneA.length, false);
    trackA.play();
    clock.addAndGet(50_000_000L);
    trackA.pause();

    trackB.writeBytes(toneB, 0, toneB.length, false);
    trackB.play();
    clock.addAndGet(50_000_000L);

    HostAudio.StreamPull pull = audio.pullStream(0, true, 65_536);
    assertEquals(
        "sequential 50 ms clips between pulls produce 100 ms total",
        4_410 * 4,
        pull.pcm16().length);
    // First half matches track A and second half matches track B without overlapping.
    byte[] firstHalf = new byte[toneA.length];
    byte[] secondHalf = new byte[toneB.length];
    System.arraycopy(pull.pcm16(), 0, firstHalf, 0, toneA.length);
    System.arraycopy(pull.pcm16(), toneA.length, secondHalf, 0, toneB.length);
    org.junit.Assert.assertArrayEquals(toneA, firstHalf);
    org.junit.Assert.assertArrayEquals(toneB, secondHalf);
    trackA.release();
    trackB.release();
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
