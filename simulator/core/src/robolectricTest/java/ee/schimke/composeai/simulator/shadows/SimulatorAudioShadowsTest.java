package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaPlayer;
import android.media.MediaRouter;
import android.media.SoundPool;
import android.os.Handler;
import android.os.HandlerThread;
import ee.schimke.composeai.simulator.media.HostAudio;
import ee.schimke.composeai.simulator.media.HostCodecs;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(
    sdk = 35,
    shadows = {
      SimulatorShadowAudioTrack.class,
      SimulatorShadowAudioManager.class,
      SimulatorShadowMediaCodec.class,
      SimulatorShadowMediaExtractor.class,
      SimulatorShadowMediaPlayer.class,
      SimulatorShadowMediaRouterRouteInfo.class,
      SimulatorShadowSoundPool.class,
    })
public class SimulatorAudioShadowsTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  @Before
  public void setUp() {
    HostAudio.get().setMuted(true);
    HostAudio.get().resetForTest();
  }

  @After
  public void tearDown() {
    HostAudio.get().resetForTest();
  }

  @Test
  public void audioTrackPacesAndAdvancesByteBufferOnce() throws Exception {
    int sampleRate = 44_100;
    int minBuf =
        AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
    assertTrue("min buffer size should be >= 4096, was " + minBuf, minBuf >= 4096);
    assertEquals(48_000, AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC));

    int bufferBytes = sampleRate * 4 / 4; // 250 ms
    AudioTrack track =
        new AudioTrack.Builder()
            .setAudioAttributes(
                new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
            .setAudioFormat(
                new AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build())
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build();
    try {
      assertEquals(AudioTrack.STATE_INITIALIZED, track.getState());
      track.setVolume(0.8f);
      track.play();

      ByteBuffer pcm = sineBuffer(sampleRate, 2, 440.0, sampleRate / 5); // 200 ms
      int expectedBytes = pcm.remaining();
      int written = track.write(pcm, expectedBytes, AudioTrack.WRITE_NON_BLOCKING);
      assertEquals(expectedBytes, written);
      // AudioTrack.write advances position once; shadow must not double-advance it.
      assertEquals(expectedBytes, pcm.position());
      assertEquals(0, pcm.remaining());

      Thread.sleep(80);
      int pos = track.getPlaybackHeadPosition();
      assertTrue("playback head should advance in real time, was " + pos, pos > 500);
      AudioTimestamp ts = new AudioTimestamp();
      assertTrue("getTimestamp returns true while playing", track.getTimestamp(ts));
      assertTrue("timestamp framePosition advances", ts.framePosition > 0);
      assertTrue("timestamp nanoTime populated", ts.nanoTime > 0);

      HostAudio.StatusSnapshot snap = HostAudio.get().status();
      assertTrue("AudioTrack reports playing", snap.playing());
      assertTrue("non-silent frames recorded", snap.totalNonSilentFrames() > 1000);
      assertTrue("peak dBFS above -20", snap.peakDb() > -20.0);

      track.pause();
      int pausedPos = track.getPlaybackHeadPosition();
      Thread.sleep(40);
      assertEquals("head position stays frozen while paused", pausedPos, track.getPlaybackHeadPosition());

      track.flush();
      assertEquals(0, track.getPlaybackHeadPosition());
      track.stop();
    } finally {
      track.release();
    }
  }

  @Test
  public void audioManagerSyncsVolumeAndBroadcastsAndDisablesOffload() {
    Application app = RuntimeEnvironment.getApplication();
    AudioManager audio = app.getSystemService(AudioManager.class);
    assertNotNull(audio);

    AudioFormat mp3 =
        new AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_MP3)
            .setSampleRate(44_100)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build();
    AudioAttributes attrs =
        new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build();
    assertFalse(AudioManager.isOffloadedPlaybackSupported(mp3, attrs));
    assertEquals(
        AudioManager.PLAYBACK_OFFLOAD_NOT_SUPPORTED,
        AudioManager.getPlaybackOffloadSupport(mp3, attrs));

    List<Integer> observed = new ArrayList<>();
    BroadcastReceiver receiver =
        new BroadcastReceiver() {
          @Override
          public void onReceive(Context context, Intent intent) {
            observed.add(
                intent.getIntExtra(SimulatorShadowAudioManager.EXTRA_VOLUME_STREAM_VALUE, -1));
          }
        };
    app.registerReceiver(
        receiver,
        new IntentFilter(SimulatorShadowAudioManager.ACTION_VOLUME_CHANGED),
        Context.RECEIVER_NOT_EXPORTED);

    int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
    int cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
    int target = cur == max ? Math.max(0, max - 1) : cur + 1;
    audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
    org.robolectric.shadows.ShadowLooper.idleMainLooper();
    assertEquals(target / (float) max, HostAudio.get().streamVolumeGain(), 0.02f);
    assertTrue("VOLUME_CHANGED_ACTION broadcast delivered", observed.contains(target));
  }

  @Test
  public void asyncMediaCodecDecodesAacAndMp3ToNonSilentPcm() throws Exception {
    HostCodecs.install();
    String ffmpeg = HostCodecs.ffmpegPath();
    Assume.assumeNotNull("ffmpeg required for codec decode test", ffmpeg);

    File m4a = new File(tmp.getRoot(), "tone.m4a");
    generateAudioWithFfmpeg(ffmpeg, m4a, "aac");
    assertTrue("decoded AAC PCM has audio energy", decodeFileAsync(m4a) > 8000);

    File mp3 = new File(tmp.getRoot(), "tone.mp3");
    generateAudioWithFfmpeg(ffmpeg, mp3, "libmp3lame");
    assertTrue("decoded MP3 PCM has audio energy", decodeFileAsync(mp3) > 8000);
  }

  @Test
  public void mediaPlayerAndSoundPoolPlayRealWavThroughHostAudio() throws Exception {
    File wav = new File(tmp.getRoot(), "beep.wav");
    writeWavFile(wav, 44_100, 2, 440.0, 44_100 / 2);

    MediaPlayer mp = new MediaPlayer();
    try {
      mp.setDataSource(wav.getAbsolutePath());
      mp.prepare();
      mp.start();
      assertTrue(mp.isPlaying());
      awaitNonSilentFrames(500, 5_000);
      assertTrue(
          "MediaPlayer writes non-silent frames",
          HostAudio.get().status().totalNonSilentFrames() > 500);
      mp.pause();
      assertFalse(mp.isPlaying());
    } finally {
      mp.release();
    }

    HostAudio.get().resetForTest();
    SoundPool pool = new SoundPool.Builder().setMaxStreams(2).build();
    try {
      int soundId = pool.load(wav.getAbsolutePath(), 1);
      int streamId = pool.play(soundId, 1f, 1f, 1, 0, 1f);
      assertTrue(streamId > 0);
      awaitNonSilentFrames(500, 5_000);
      assertTrue(
          "SoundPool writes non-silent frames",
          HostAudio.get().status().totalNonSilentFrames() > 500);
    } finally {
      pool.release();
    }
  }

  @Test
  public void mediaPlayerRestartsAfterCompletionAndResumesAfterPauseWithoutFfmpeg()
      throws Exception {
    String prev = System.getProperty("composeai.simulator.ffmpeg");
    System.setProperty("composeai.simulator.ffmpeg", "none");
    try {
      File shortWav = new File(tmp.getRoot(), "short.wav");
      int shortFrames = 44_100 / 8; // 125 ms
      writeWavFile(shortWav, 44_100, 2, 440.0, shortFrames);

      AtomicInteger completions = new AtomicInteger();
      MediaPlayer mp = new MediaPlayer();
      try {
        mp.setOnCompletionListener(p -> completions.incrementAndGet());
        mp.setDataSource(shortWav.getAbsolutePath());
        mp.prepare();
        mp.start();
        awaitCondition(
            () -> {
              org.robolectric.shadows.ShadowLooper.idleMainLooper();
              return completions.get() >= 1 && !mp.isPlaying();
            },
            5_000);
        assertEquals("first play completed", 1, completions.get());
        assertFalse("not playing after completion", mp.isPlaying());
        long afterFirst = HostAudio.get().status().totalFramesWritten();
        assertTrue("first play wrote frames", afterFirst >= shortFrames);

        // Restarting after completion must recreate the pump and play from the beginning again.
        mp.start();
        awaitCondition(
            () -> {
              org.robolectric.shadows.ShadowLooper.idleMainLooper();
              return completions.get() >= 2 && !mp.isPlaying();
            },
            5_000);
        assertEquals("second play after completion also completed", 2, completions.get());
        assertTrue(
            "restart wrote another full pass of frames",
            HostAudio.get().status().totalFramesWritten() >= afterFirst + shortFrames);
      } finally {
        mp.release();
      }

      // Pause mid-playback and resume: no buffered audio should be dropped.
      HostAudio.get().resetForTest();
      File medWav = new File(tmp.getRoot(), "medium.wav");
      int medFrames = 44_100 * 3 / 5; // 600 ms (> 250 ms track buffer, so writeBytes blocks)
      writeWavFile(medWav, 44_100, 2, 440.0, medFrames);
      AtomicInteger medDone = new AtomicInteger();
      MediaPlayer mp2 = new MediaPlayer();
      try {
        mp2.setOnCompletionListener(p -> medDone.incrementAndGet());
        mp2.setDataSource(medWav.getAbsolutePath());
        mp2.prepare();
        mp2.start();
        awaitNonSilentFrames(500, 3_000);
        mp2.pause();
        Thread.sleep(60);
        assertFalse(mp2.isPlaying());
        assertEquals("pause must not prematurely complete", 0, medDone.get());
        mp2.start();
        awaitCondition(
            () -> {
              org.robolectric.shadows.ShadowLooper.idleMainLooper();
              return medDone.get() >= 1 && !mp2.isPlaying();
            },
            5_000);
        assertEquals("resumed clip completed", 1, medDone.get());
        assertEquals(
            "all frames written without dropping chunks across pause",
            medFrames,
            HostAudio.get().status().totalFramesWritten());
      } finally {
        mp2.release();
      }

      // Undecodable local file with ffmpeg disabled must clear isPlaying() instead of hanging.
      File undecodable = new File(tmp.getRoot(), "not-audio.aac");
      java.nio.file.Files.write(undecodable.toPath(), new byte[] {1, 2, 3, 4});
      MediaPlayer mp3 = new MediaPlayer();
      try {
        mp3.setDataSource(undecodable.getAbsolutePath());
        mp3.prepare();
        mp3.start();
        awaitCondition(() -> !mp3.isPlaying(), 3_000);
        assertFalse("decoder failure must clear isPlaying()", mp3.isPlaying());
      } finally {
        mp3.release();
      }
    } finally {
      if (prev == null) System.clearProperty("composeai.simulator.ffmpeg");
      else System.setProperty("composeai.simulator.ffmpeg", prev);
    }
  }

  /** An Ogg asset with no ffmpeg on the host, as a game's sounds are on many a Mac. */
  @Test
  public void aSoundNothingDecodesPlaysAsSilence() throws Exception {
    String prev = System.getProperty("composeai.simulator.ffmpeg");
    System.setProperty("composeai.simulator.ffmpeg", "none");
    File sound = new File(tmp.getRoot(), "sound.opus");
    java.nio.file.Files.write(sound.toPath(), new byte[] {1, 2, 3, 4});
    AtomicInteger completions = new AtomicInteger();
    MediaPlayer mp = new MediaPlayer();
    try (java.io.FileInputStream in = new java.io.FileInputStream(sound)) {
      mp.setOnCompletionListener(p -> completions.incrementAndGet());
      mp.setDataSource(in.getFD(), 0, sound.length());
      mp.prepare();
      assertEquals(1000, mp.getDuration());
      mp.start();
      assertTrue(mp.isPlaying());
      awaitCondition(
          () -> {
            org.robolectric.shadows.ShadowLooper.idleMainLooper();
            return completions.get() == 1;
          },
          5_000);
      assertEquals("it ends, as a sound does", 1, completions.get());
      assertEquals(0, HostAudio.get().status().totalNonSilentFrames());
    } finally {
      mp.release();
      if (prev == null) System.clearProperty("composeai.simulator.ffmpeg");
      else System.setProperty("composeai.simulator.ffmpeg", prev);
    }
  }

  @Test
  public void mediaPlayerStreamingRestartsAndResumesWithoutDroppingPcm() throws Exception {
    String ffmpeg = HostCodecs.ffmpegPath();
    Assume.assumeNotNull("ffmpeg required for streaming MediaPlayer test", ffmpeg);

    File medWav = new File(tmp.getRoot(), "stream-med.wav");
    int medFrames = 44_100 * 3 / 5; // 600 ms
    writeWavFile(medWav, 44_100, 2, 440.0, medFrames);

    AtomicInteger completions = new AtomicInteger();
    MediaPlayer mp = new MediaPlayer();
    try {
      mp.setOnCompletionListener(p -> completions.incrementAndGet());
      mp.setDataSource(medWav.getAbsolutePath());
      mp.prepare();
      mp.start();
      awaitNonSilentFrames(500, 3_000);
      mp.pause();
      Thread.sleep(60);
      assertFalse(mp.isPlaying());
      mp.start();
      awaitCondition(
          () -> {
            org.robolectric.shadows.ShadowLooper.idleMainLooper();
            return completions.get() >= 1 && !mp.isPlaying();
          },
          5_000);
      assertEquals("streaming play completed after resume", 1, completions.get());
      long firstTotal = HostAudio.get().status().totalFramesWritten();
      assertTrue(
          "streaming pause/resume did not drop PCM (got " + firstTotal + ")",
          firstTotal >= medFrames - 2048);

      // Restart after completion via ffmpeg stream path.
      mp.start();
      awaitCondition(
          () -> {
            org.robolectric.shadows.ShadowLooper.idleMainLooper();
            return completions.get() >= 2 && !mp.isPlaying();
          },
          5_000);
      assertEquals("second streaming play completed", 2, completions.get());
      assertTrue(
          "second streaming play wrote full clip",
          HostAudio.get().status().totalFramesWritten() >= firstTotal + medFrames - 2048);
    } finally {
      mp.release();
    }
  }

  private static void awaitCondition(
      java.util.function.BooleanSupplier cond, long timeoutMs) throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (cond.getAsBoolean()) return;
      Thread.sleep(20);
    }
  }

  @Test
  public void mediaRouterRouteInfoDelegatesVolumeToAudioManager() {
    Application app = RuntimeEnvironment.getApplication();
    AudioManager audio = app.getSystemService(AudioManager.class);
    MediaRouter router = app.getSystemService(MediaRouter.class);
    assertNotNull(audio);
    assertNotNull(router);

    MediaRouter.RouteInfo route = router.getDefaultRoute();
    assertNotNull(route);
    int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
    assertEquals(max, route.getVolumeMax());

    route.requestSetVolume(8);
    assertEquals(8, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
    assertEquals(8, route.getVolume());
    assertEquals(8 / (float) max, HostAudio.get().streamVolumeGain(), 0.02f);

    route.requestUpdateVolume(2);
    assertEquals(10, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
    assertEquals(10, route.getVolume());

    route.requestUpdateVolume(-3);
    assertEquals(7, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
  }

  @Test
  public void asyncMediaCodecBackpressureDoesNotDeadlock() throws Exception {
    HostCodecs.install();
    String ffmpeg = HostCodecs.ffmpegPath();
    Assume.assumeNotNull("ffmpeg required for codec decode test", ffmpeg);

    // 6 s stereo MP3 (~1 MB PCM): exceeds Linux pipe buffers and MAX_READY_PACKETS, so any
    // lock inversion between stdin writes and stdout reads deadlocks when output drains slowly.
    File longMp3 = new File(tmp.getRoot(), "long.mp3");
    ProcessBuilder pb =
        new ProcessBuilder(
                ffmpeg,
                "-hide_banner",
                "-loglevel",
                "error",
                "-y",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:sample_rate=44100:duration=6",
                "-ac",
                "2",
                "-c:a",
                "libmp3lame",
                longMp3.getAbsolutePath())
            .redirectErrorStream(true);
    // ffmpeg on the host's own loader, as HostCodecs runs it.
    pb.environment().remove("LD_LIBRARY_PATH");
    Process p = pb.start();
    assertEquals(0, p.waitFor());
    assertTrue("decoded 6s MP3 under backpressure", decodeFileAsync(longMp3, 3) > 500_000);
  }

  @Test
  public void matroskaAvcSamplesAreReadInAnnexB() throws Exception {
    // The media tests' 1 s H.264 + AAC clip: 25 frames, NAL units behind 4-byte lengths.
    File mkv = new File("src/test/resources/media/clip-1s.mkv");
    assertTrue(mkv.getAbsolutePath(), mkv.isFile());

    MediaExtractor extractor = new MediaExtractor();
    extractor.setDataSource(mkv.getAbsolutePath());
    extractor.selectTrack(0);
    java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(1 << 20);
    int frames = 0;
    do {
      long size = extractor.getSampleSize();
      int read = extractor.readSampleData(buffer, 0);
      assertEquals(size, read);
      // Each NAL unit behind a start code, where the file has its length.
      assertEquals(0x00000001, buffer.getInt(0));
      frames++;
    } while (extractor.advance());
    assertEquals(25, frames);
    extractor.release();
  }

  private static void awaitNonSilentFrames(long target, long timeoutMs) throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (HostAudio.get().status().totalNonSilentFrames() > target) return;
      Thread.sleep(25);
    }
  }

  private static int decodeFileAsync(File file) throws Exception {
    return decodeFileAsync(file, 0);
  }

  private static int decodeFileAsync(File file, long outputDelayMs) throws Exception {
    MediaExtractor extractor = new MediaExtractor();
    extractor.setDataSource(file.getAbsolutePath());
    extractor.selectTrack(0);
    MediaFormat format = extractor.getTrackFormat(0);
    String mime = format.getString(MediaFormat.KEY_MIME);

    HandlerThread thread = new HandlerThread("codec-async-test");
    thread.start();
    CountDownLatch eos = new CountDownLatch(1);
    CountDownLatch fmtChanged = new CountDownLatch(1);
    AtomicInteger nonSilentBytes = new AtomicInteger();

    MediaCodec codec = MediaCodec.createDecoderByType(mime);
    try {
      codec.setCallback(
          new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec mc, int index) {
              ByteBuffer in = mc.getInputBuffer(index);
              if (in == null) return;
              int size = extractor.readSampleData(in, 0);
              if (size < 0) {
                mc.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
              } else {
                long pts = extractor.getSampleTime();
                mc.queueInputBuffer(index, 0, size, pts, 0);
                extractor.advance();
              }
            }

            @Override
            public void onOutputBufferAvailable(
                MediaCodec mc, int index, MediaCodec.BufferInfo info) {
              if (outputDelayMs > 0) {
                try {
                  Thread.sleep(outputDelayMs);
                } catch (InterruptedException ignored) {
                }
              }
              ByteBuffer out = mc.getOutputBuffer(index);
              if (out != null && info.size > 0) {
                byte[] pcm = new byte[info.size];
                out.get(pcm);
                int nonZero = 0;
                for (int i = 0; i + 1 < pcm.length; i += 2) {
                  short s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
                  if (Math.abs(s) > 100) nonZero += 2;
                }
                nonSilentBytes.addAndGet(nonZero);
              }
              mc.releaseOutputBuffer(index, false);
              if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                eos.countDown();
              }
            }

            @Override
            public void onError(MediaCodec mc, MediaCodec.CodecException e) {
              eos.countDown();
            }

            @Override
            public void onOutputFormatChanged(MediaCodec mc, MediaFormat newFormat) {
              fmtChanged.countDown();
            }
          },
          new Handler(thread.getLooper()));
      codec.configure(format, null, null, 0);
      codec.start();
      assertTrue("onOutputFormatChanged fired", fmtChanged.await(5, TimeUnit.SECONDS));
      assertTrue("async decode reached EOS", eos.await(10, TimeUnit.SECONDS));
    } finally {
      codec.stop();
      codec.release();
      extractor.release();
      thread.quitSafely();
    }
    return nonSilentBytes.get();
  }

  private static void generateAudioWithFfmpeg(String ffmpeg, File out, String encoder)
      throws Exception {
    ProcessBuilder pb =
        new ProcessBuilder(
            ffmpeg,
            "-y",
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:sample_rate=44100:duration=0.4",
            "-ac",
            "2",
            "-c:a",
            encoder,
            out.getAbsolutePath());
    pb.environment().remove("LD_LIBRARY_PATH");
    pb.environment().remove("DYLD_LIBRARY_PATH");
    Process p = pb.start();
    assertEquals(0, p.waitFor());
  }

  private static ByteBuffer sineBuffer(int sampleRate, int channels, double freqHz, int frames) {
    ByteBuffer bb =
        ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < frames; i++) {
      short s = (short) Math.round(16000.0 * Math.sin(2.0 * Math.PI * freqHz * i / sampleRate));
      for (int c = 0; c < channels; c++) bb.putShort(s);
    }
    bb.flip();
    return bb;
  }

  private static void writeWavFile(File file, int sampleRate, int channels, double freqHz, int frames)
      throws Exception {
    int dataSize = frames * channels * 2;
    ByteBuffer b = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
    b.put((byte) 'R').put((byte) 'I').put((byte) 'F').put((byte) 'F');
    b.putInt(36 + dataSize);
    b.put((byte) 'W').put((byte) 'A').put((byte) 'V').put((byte) 'E');
    b.put((byte) 'f').put((byte) 'm').put((byte) 't').put((byte) ' ');
    b.putInt(16);
    b.putShort((short) 1);
    b.putShort((short) channels);
    b.putInt(sampleRate);
    b.putInt(sampleRate * channels * 2);
    b.putShort((short) (channels * 2));
    b.putShort((short) 16);
    b.put((byte) 'd').put((byte) 'a').put((byte) 't').put((byte) 'a');
    b.putInt(dataSize);
    for (int i = 0; i < frames; i++) {
      short s = (short) Math.round(16000.0 * Math.sin(2.0 * Math.PI * freqHz * i / sampleRate));
      for (int c = 0; c < channels; c++) b.putShort(s);
    }
    try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
      raf.write(b.array());
    }
  }
}
