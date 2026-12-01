package ee.schimke.composeai.simulator.media;

import ee.schimke.composeai.simulator.AudioMode;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;

/**
 * Host audio playback engine for the simulator.
 *
 * <p>Android's {@code AudioTrack} (used by ExoPlayer / Media3, synthesizers and games), {@code
 * MediaPlayer} and {@code SoundPool} write PCM frames into {@link Track}s here. Each track:
 *
 * <ul>
 *   <li>normalizes any Android linear PCM encoding (8/16/24/32-bit integer or 32-bit float) and
 *       channel count to 16-bit signed little-endian PCM (mono or stereo);
 *   <li>enforces real-time playback head advancement and finite-buffer backpressure (critical for
 *       Media3's {@code DefaultAudioSink} in {@code WRITE_NON_BLOCKING} mode) using a monotonic
 *       clock, so playback timing, seek, pause/resume and gapless transitions work faithfully even
 *       on headless machines without audio hardware;
 *   <li>streams PCM to a host {@link SourceDataLine} when unmuted and a host audio device is
 *       available, applying both track gain and the simulated {@code STREAM_MUSIC} volume;
 *   <li>tracks RMS / peak signal levels and can record the rendered PCM to a WAV file for
 *       automated verification.
 * </ul>
 *
 * <p>Pure Java with no Android framework types so its pacing, conversion and WAV capture can be
 * unit-tested directly on the host JVM.
 */
public final class HostAudio {

  /** Android {@code AudioFormat.ENCODING_*} constants mirrored without linking android.jar. */
  public static final int ENCODING_PCM_16BIT = 2;
  public static final int ENCODING_PCM_8BIT = 3;
  public static final int ENCODING_PCM_FLOAT = 4;
  public static final int ENCODING_PCM_24BIT_PACKED = 21;
  public static final int ENCODING_PCM_32BIT = 22;

  private static final int MAX_RECENT_TRACKS = 16;
  private static final int MAX_STREAM_CHUNKS = 64;
  private static final long STREAM_LEVEL_DECAY_NANOS = 400_000_000L;
  private static final byte[] EMPTY_BYTES = new byte[0];
  private static final int SILENCE_THRESHOLD = 16; // ~ -66 dBFS on 16-bit full scale

  private static final HostAudio INSTANCE = new HostAudio(System::nanoTime, true);

  public static HostAudio get() {
    return INSTANCE;
  }

  private record StreamChunk(long seq, int sampleRate, int channels, byte[] pcm16) {}

  /** One pull of live audio state and optional PCM bytes for remote/web viewers. */
  public record StreamPull(
      boolean playing, double level, long seq, int sampleRate, int channels, byte[] pcm16) {}

  private final LongSupplier clock;
  private final boolean allowHostAudio;
  private final AtomicInteger nextTrackId = new AtomicInteger(1);
  private final List<Track> activeTracks = new CopyOnWriteArrayList<>();
  private final Deque<TrackSnapshot> recentTracks = new ArrayDeque<>();

  private final Object mixLock = new Object();
  private final Object streamLock = new Object();
  private final Deque<StreamChunk> streamChunks = new ArrayDeque<>();
  private long streamSeq;
  private double liveRms;
  private long lastSignalNanos;
  private int lastSampleRate = 44_100;
  private int lastChannels = 2;

  private volatile boolean muted;
  private volatile float streamVolumeGain = 1.0f;
  private volatile boolean hostDeviceUnavailable;
  private volatile String hostUnavailableReason;

  private final Object recordLock = new Object();
  private WavRecorder recorder;

  HostAudio(LongSupplier clock, boolean allowHostAudio) {
    this.clock = clock;
    this.allowHostAudio = allowHostAudio;
    this.muted = !allowHostAudio || AudioMode.mutedByDefault();
    if (allowHostAudio) {
      String recordPath = System.getProperty(AudioMode.RECORD_PROPERTY);
      if (recordPath != null && !recordPath.isEmpty()) {
        try {
          startRecording(Path.of(recordPath));
        } catch (IOException e) {
          System.err.println("audio: cannot open recording " + recordPath + ": " + e);
        }
      }
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    for (Track t : activeTracks) t.release();
                    stopRecordingQuietly();
                  },
                  "host-audio-shutdown"));
    }
  }

  public boolean isMuted() {
    return muted;
  }

  public void setMuted(boolean mute) {
    this.muted = mute;
    for (Track t : activeTracks) {
      t.onMuteChanged(mute);
    }
  }

  public float streamVolumeGain() {
    return streamVolumeGain;
  }

  /** Sets the simulated media stream volume as a linear fraction {@code 0..1}. */
  public void setStreamVolumeGain(float gain) {
    this.streamVolumeGain = Math.max(0f, Math.min(1f, gain));
  }

  /** Opens a WAV file to record rendered PCM audio; closes any previous recording first. */
  public Path startRecording(Path path) throws IOException {
    Path absolute = path.toAbsolutePath().normalize();
    File parent = absolute.toFile().getParentFile();
    if (parent != null) parent.mkdirs();
    synchronized (recordLock) {
      if (recorder != null) {
        recorder.close();
        recorder = null;
      }
      recorder = new WavRecorder(absolute);
    }
    return absolute;
  }

  /** Stops the active WAV recording (if any) and returns its path and byte count, or null. */
  public RecordingResult stopRecording() throws IOException {
    synchronized (recordLock) {
      if (recorder == null) return null;
      WavRecorder finished = recorder;
      recorder = null;
      finished.close();
      return new RecordingResult(
          finished.path, finished.sampleRate, finished.channels, finished.dataBytes);
    }
  }

  private void stopRecordingQuietly() {
    try {
      stopRecording();
    } catch (IOException ignored) {
    }
  }

  public Path recordingPath() {
    synchronized (recordLock) {
      return recorder == null ? null : recorder.path;
    }
  }

  private void recordPcm(byte[] pcm16, int len, int sampleRate, int channels) {
    synchronized (recordLock) {
      if (recorder == null || len <= 0) return;
      try {
        recorder.write(pcm16, 0, len, sampleRate, channels);
      } catch (IOException e) {
        System.err.println("audio: recording write failed: " + e);
        try {
          recorder.close();
        } catch (IOException ignored) {
        }
        recorder = null;
      }
    }
  }

  /** Creates and registers a new playback track. */
  public Track openTrack(
      String label, int sampleRate, int channels, int encoding, int bufferSizeInFrames) {
    int rate = sampleRate > 0 ? sampleRate : 44_100;
    int ch = channels > 0 ? channels : 2;
    int enc = bytesPerSample(encoding) > 0 ? encoding : ENCODING_PCM_16BIT;
    int bufFrames = Math.max(bufferSizeInFrames, rate / 10);
    Track track = new Track(this, nextTrackId.getAndIncrement(), label, rate, ch, enc, bufFrames);
    activeTracks.add(track);
    return track;
  }

  private void archiveTrack(Track track) {
    activeTracks.remove(track);
    TrackSnapshot snap = track.snapshot();
    synchronized (recentTracks) {
      recentTracks.addFirst(snap);
      while (recentTracks.size() > MAX_RECENT_TRACKS) recentTracks.removeLast();
    }
  }

  /** Whether any track is currently playing. */
  public boolean isAnyPlaying() {
    for (Track t : activeTracks) {
      if (t.isPlaying()) return true;
    }
    return false;
  }

  /** Current host audio output state: {@code active}, {@code muted}, {@code unavailable}, {@code idle}. */
  public String hostOutputState() {
    if (muted) return "muted";
    if (!allowHostAudio || hostDeviceUnavailable) return "unavailable";
    for (Track t : activeTracks) {
      if (t.hasOpenHostLine()) return "active";
    }
    return "idle";
  }

  public String hostUnavailableReason() {
    return hostUnavailableReason;
  }

  /** Snapshot of all active and recent tracks for status inspection and tests. */
  public StatusSnapshot status() {
    List<TrackSnapshot> active = new ArrayList<>();
    long totalWritten = 0;
    long totalPlayed = 0;
    long totalNonSilent = 0;
    double maxPeak = 0;
    double maxRms = 0;
    boolean playing = false;
    for (Track t : activeTracks) {
      TrackSnapshot s = t.snapshot();
      active.add(s);
      playing |= s.playing;
      totalWritten += s.framesWritten;
      totalPlayed += s.framesPlayed;
      totalNonSilent += s.nonSilentFrames;
      if (s.peak > maxPeak) maxPeak = s.peak;
      if (s.rms > maxRms) maxRms = s.rms;
    }
    List<TrackSnapshot> recent;
    synchronized (recentTracks) {
      recent = new ArrayList<>(recentTracks);
    }
    for (TrackSnapshot s : recent) {
      totalWritten += s.framesWritten;
      totalPlayed += s.framesPlayed;
      totalNonSilent += s.nonSilentFrames;
      if (s.peak > maxPeak) maxPeak = s.peak;
      if (s.rms > maxRms) maxRms = s.rms;
    }
    return new StatusSnapshot(
        AudioMode.current(),
        muted,
        hostOutputState(),
        hostUnavailableReason,
        streamVolumeGain,
        playing,
        active,
        recent,
        totalWritten,
        totalPlayed,
        totalNonSilent,
        toDbfs(maxRms),
        toDbfs(maxPeak),
        recordingPath());
  }

  private record PlayedSlice(
      int sampleRate, int channels, byte[] pcm16, long startNanos, long endNanos) {}

  /**
   * Drains newly played PCM from every active track and mixes simultaneous tracks on a shared
   * timeline into a single chunk in {@link #streamChunks}. Prebuffered or paused writes stay in
   * each track's FIFO until playback consumes them.
   */
  void mixPendingAudio() {
    synchronized (mixLock) {
      List<PlayedSlice> slices = null;
      for (Track t : activeTracks) {
        PlayedSlice slice = t.drainPlayedStreamPcm();
        if (slice != null && slice.pcm16.length > 0) {
          if (slices == null) slices = new ArrayList<>(2);
          slices.add(slice);
        }
      }
      if (slices == null || slices.isEmpty()) return;

      float vol = streamVolumeGain;
      int mixRate;
      int mixChannels;
      byte[] mixed;
      if (slices.size() == 1) {
        PlayedSlice only = slices.get(0);
        mixRate = only.sampleRate;
        mixChannels = only.channels;
        mixed = vol >= 0.999f ? only.pcm16 : Track.scalePcm16(only.pcm16, vol);
      } else {
        mixRate = slices.get(0).sampleRate;
        mixChannels = 1;
        long minStartNanos = Long.MAX_VALUE;
        long maxEndNanos = Long.MIN_VALUE;
        for (PlayedSlice s : slices) {
          if (s.channels > mixChannels) mixChannels = s.channels;
          if (s.startNanos < minStartNanos) minStartNanos = s.startNanos;
          if (s.endNanos > maxEndNanos) maxEndNanos = s.endNanos;
        }
        // Bound the shared timeline span to at most 2 seconds to avoid huge silent allocations if
        // one track was paused long before the pull.
        long timelineStartNanos = Math.max(minStartNanos, maxEndNanos - 2_000_000_000L);
        int[] offsets = new int[slices.size()];
        int[] outFrameCounts = new int[slices.size()];
        int totalOutFrames = 0;
        for (int i = 0; i < slices.size(); i++) {
          PlayedSlice s = slices.get(i);
          int srcFrames = s.pcm16.length / (s.channels * 2);
          int outFrames =
              s.sampleRate == mixRate
                  ? srcFrames
                  : Math.max(1, (int) Math.round((double) srcFrames * mixRate / s.sampleRate));
          int offsetFrames =
              (int)
                  Math.max(
                      0L,
                      Math.round((s.startNanos - timelineStartNanos) * (double) mixRate / 1e9));
          offsets[i] = offsetFrames;
          outFrameCounts[i] = outFrames;
          if (offsetFrames + outFrames > totalOutFrames) {
            totalOutFrames = offsetFrames + outFrames;
          }
        }
        if (totalOutFrames <= 0) return;
        int[] accum = new int[totalOutFrames * mixChannels];
        for (int i = 0; i < slices.size(); i++) {
          PlayedSlice s = slices.get(i);
          int srcFrames = s.pcm16.length / (s.channels * 2);
          int outFrames = outFrameCounts[i];
          int offsetFrames = offsets[i];
          if (srcFrames <= 0 || outFrames <= 0) continue;
          for (int f = 0; f < outFrames; f++) {
            int sf =
                s.sampleRate == mixRate
                    ? f
                    : Math.min(srcFrames - 1, (int) ((long) f * s.sampleRate / mixRate));
            int base = sf * s.channels * 2;
            short left = (short) ((s.pcm16[base] & 0xFF) | (s.pcm16[base + 1] << 8));
            short right =
                s.channels > 1
                    ? (short) ((s.pcm16[base + 2] & 0xFF) | (s.pcm16[base + 3] << 8))
                    : left;
            int dst = (offsetFrames + f) * mixChannels;
            accum[dst] += left;
            if (mixChannels > 1) accum[dst + 1] += right;
          }
        }
        mixed = new byte[accum.length * 2];
        for (int i = 0; i < accum.length; i++) {
          int scaled = Math.round(accum[i] * vol);
          if (scaled > 32767) scaled = 32767;
          else if (scaled < -32768) scaled = -32768;
          mixed[i * 2] = (byte) (scaled & 0xFF);
          mixed[i * 2 + 1] = (byte) ((scaled >>> 8) & 0xFF);
        }
      }

      double rms = computePcm16Rms(mixed);
      long now = clock.getAsLong();
      synchronized (streamLock) {
        streamSeq++;
        streamChunks.addLast(new StreamChunk(streamSeq, mixRate, mixChannels, mixed));
        while (streamChunks.size() > MAX_STREAM_CHUNKS) {
          streamChunks.removeFirst();
        }
        liveRms = rms;
        lastSignalNanos = now;
        lastSampleRate = mixRate;
        lastChannels = mixChannels;
      }
    }
  }

  private static double computePcm16Rms(byte[] pcm16) {
    int samples = pcm16.length / 2;
    if (samples <= 0) return 0.0;
    double sumSq = 0.0;
    for (int i = 0; i + 1 < pcm16.length; i += 2) {
      short s = (short) ((pcm16[i] & 0xFF) | (pcm16[i + 1] << 8));
      double norm = s / 32768.0;
      sumSq += norm * norm;
    }
    return Math.sqrt(sumSq / samples);
  }

  /**
   * Pulls live playback level and optionally concatenated 16-bit LE PCM chunks newer than {@code
   * sinceSeq} (up to {@code maxBytes}), stopping at format changes so one pull always carries a
   * single {@code (sampleRate, channels)} format. Passing {@code sinceSeq < 0} anchors at the live
   * tail without returning historical PCM.
   */
  public StreamPull pullStream(long sinceSeq, boolean includePcm, int maxBytes) {
    mixPendingAudio();
    boolean playing = isAnyPlaying();
    long now = clock.getAsLong();
    synchronized (streamLock) {
      double level = 0.0;
      if (playing && (now - lastSignalNanos) <= STREAM_LEVEL_DECAY_NANOS && liveRms > 1e-6) {
        double dbfs = 20.0 * Math.log10(liveRms);
        double norm = (dbfs + 55.0) / 52.0; // -55 dBFS -> 0.0, -3 dBFS -> 1.0
        level = Math.max(0.0, Math.min(1.0, norm));
      }
      if (!includePcm || sinceSeq < 0) {
        return new StreamPull(
            playing, level, streamSeq, lastSampleRate, lastChannels, EMPTY_BYTES);
      }
      int budget = Math.max(4096, maxBytes);
      int rate = lastSampleRate;
      int ch = lastChannels;
      int total = 0;
      long endSeq = sinceSeq;
      List<byte[]> parts = new ArrayList<>();
      for (StreamChunk c : streamChunks) {
        if (c.seq <= sinceSeq) continue;
        if (parts.isEmpty()) {
          rate = c.sampleRate;
          ch = c.channels;
        } else if (c.sampleRate != rate || c.channels != ch) {
          break;
        }
        if (total + c.pcm16.length > budget && !parts.isEmpty()) break;
        parts.add(c.pcm16);
        total += c.pcm16.length;
        endSeq = c.seq;
      }
      if (parts.isEmpty()) {
        return new StreamPull(playing, level, streamSeq, rate, ch, EMPTY_BYTES);
      }
      byte[] out;
      if (parts.size() == 1) {
        out = parts.get(0);
      } else {
        out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
          System.arraycopy(p, 0, out, off, p.length);
          off += p.length;
        }
      }
      return new StreamPull(playing, level, endSeq, rate, ch, out);
    }
  }

  /** Resets recorded history; for unit tests. */
  public void resetForTest() {
    for (Track t : new ArrayList<>(activeTracks)) t.release();
    synchronized (recentTracks) {
      recentTracks.clear();
    }
    synchronized (streamLock) {
      streamChunks.clear();
      streamSeq = 0;
      liveRms = 0;
      lastSignalNanos = 0;
    }
    stopRecordingQuietly();
  }

  public static int bytesPerSample(int encoding) {
    return switch (encoding) {
      case ENCODING_PCM_8BIT -> 1;
      case ENCODING_PCM_16BIT -> 2;
      case ENCODING_PCM_24BIT_PACKED -> 3;
      case ENCODING_PCM_FLOAT, ENCODING_PCM_32BIT -> 4;
      default -> 0;
    };
  }

  public static double toDbfs(double linear) {
    if (linear <= 1e-6) return -120.0;
    return Math.round(20.0 * Math.log10(linear) * 10.0) / 10.0;
  }

  /** Summary of a completed WAV recording. */
  public record RecordingResult(Path path, int sampleRate, int channels, long dataBytes) {}

  /** Point-in-time snapshot of one track. */
  public record TrackSnapshot(
      int id,
      String label,
      int sampleRate,
      int channels,
      int encoding,
      int bufferSizeInFrames,
      boolean playing,
      boolean released,
      float gain,
      float speed,
      long framesWritten,
      long framesPlayed,
      long nonSilentFrames,
      int underruns,
      double rms,
      double peak) {

    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", id);
      m.put("label", label);
      m.put("sampleRate", sampleRate);
      m.put("channels", channels);
      m.put("encoding", encoding);
      m.put("bufferSizeInFrames", bufferSizeInFrames);
      m.put("playing", playing);
      m.put("released", released);
      m.put("gain", gain);
      m.put("speed", speed);
      m.put("framesWritten", framesWritten);
      m.put("framesPlayed", framesPlayed);
      m.put("nonSilentFrames", nonSilentFrames);
      m.put("underruns", underruns);
      m.put("rmsDb", toDbfs(rms));
      m.put("peakDb", toDbfs(peak));
      return m;
    }
  }

  /** Point-in-time snapshot of the entire audio engine. */
  public record StatusSnapshot(
      String mode,
      boolean muted,
      String hostOutput,
      String hostUnavailableReason,
      float streamVolumeGain,
      boolean playing,
      List<TrackSnapshot> activeTracks,
      List<TrackSnapshot> recentTracks,
      long totalFramesWritten,
      long totalFramesPlayed,
      long totalNonSilentFrames,
      double rmsDb,
      double peakDb,
      Path recording) {}

  // -----------------------------------------------------------------------------------------------
  // Track

  /** One playing or paused PCM audio stream. */
  public static final class Track implements Closeable {

    private static final byte[] STOP_SENTINEL = new byte[0];

    private final HostAudio owner;
    public final int id;
    public final String label;
    public final int sampleRate;
    public final int channels;
    public final int outputChannels;
    public final int encoding;
    public final int frameBytes;
    public final int bufferSizeInFrames;

    private boolean playing;
    private boolean released;
    private float gain = 1.0f;
    private volatile float playbackSpeed = 1.0f;

    /** Frames accepted since creation or last flush/stop. */
    private long framesWritten;
    /** Cumulative frames accepted across the track's lifetime (survives flush/stop). */
    private long lifetimeFramesWritten;
    /** Cumulative frames played across the track's lifetime (survives flush/stop). */
    private long lifetimeFramesPlayed;
    /** Playback head position at {@link #playStartNanos}. */
    private long framesAtPlayStart;
    /** Highest playback head position accounted for in {@link #lifetimeFramesPlayed}. */
    private long lastPlayPos;
    /** Monotonic timestamp (ns) when playback started or last rebased. */
    private long playStartNanos;
    private int underruns;

    /** Signal energy telemetry (post track gain, pre mute). */
    private long nonSilentFrames;
    private double recentRms;
    private double maxPeak;

    /** Async host speaker output pump (opened lazily when unmuted and playing). */
    private final LinkedBlockingQueue<byte[]> hostQueue = new LinkedBlockingQueue<>(64);
    private volatile SourceDataLine hostLine;
    private Thread pumpThread;

    /** Rendered 16-bit LE PCM waiting to be consumed by {@link HostAudio#mixPendingAudio()}. */
    private final Deque<byte[]> streamFifo = new ArrayDeque<>();
    private int streamFifoHeadOffset;
    private int streamFifoBytes;
    private long streamFramesConsumed;
    private long lastPlayAdvanceNanos;

    Track(
        HostAudio owner,
        int id,
        String label,
        int sampleRate,
        int channels,
        int encoding,
        int bufferSizeInFrames) {
      this.owner = owner;
      this.id = id;
      this.label = label == null ? "AudioTrack" : label;
      this.sampleRate = sampleRate;
      this.channels = channels;
      this.outputChannels = Math.min(2, channels);
      this.encoding = encoding;
      this.frameBytes = channels * bytesPerSample(encoding);
      this.bufferSizeInFrames = Math.max(1, bufferSizeInFrames);
    }

    public synchronized void play() {
      if (released || playing) return;
      playing = true;
      playStartNanos = owner.clock.getAsLong();
      if (!owner.muted) ensureHostLineLocked();
      SourceDataLine line = hostLine;
      if (line != null && !line.isRunning()) line.start();
    }

    public synchronized void pause() {
      if (released || !playing) return;
      framesAtPlayStart = framesPlayedLocked();
      playing = false;
      SourceDataLine line = hostLine;
      if (line != null && line.isRunning()) line.stop();
    }

    public void stop() {
      owner.mixPendingAudio();
      synchronized (this) {
        if (released) return;
        // Record played frames before resetting head position.
        if (playing) {
          framesAtPlayStart = framesPlayedLocked();
        }
        playing = false;
        framesWritten = 0;
        framesAtPlayStart = 0;
        lastPlayPos = 0;
        clearStreamFifoLocked();
        hostQueue.clear();
        SourceDataLine line = hostLine;
        if (line != null) {
          line.stop();
          line.flush();
        }
      }
    }

    public void flush() {
      owner.mixPendingAudio();
      synchronized (this) {
        if (released) return;
        if (playing) {
          framesPlayedLocked();
        }
        framesWritten = 0;
        framesAtPlayStart = 0;
        lastPlayPos = 0;
        clearStreamFifoLocked();
        playStartNanos = owner.clock.getAsLong();
        hostQueue.clear();
        SourceDataLine line = hostLine;
        if (line != null) line.flush();
      }
    }

    public void release() {
      owner.mixPendingAudio();
      SourceDataLine lineToClose;
      Thread threadToWake;
      synchronized (this) {
        if (released) return;
        if (playing) framesPlayedLocked();
        released = true;
        playing = false;
        clearStreamFifoLocked();
        lineToClose = hostLine;
        hostLine = null;
        threadToWake = pumpThread;
        pumpThread = null;
      }
      hostQueue.clear();
      hostQueue.offer(STOP_SENTINEL);
      if (threadToWake != null) threadToWake.interrupt();
      if (lineToClose != null) {
        try {
          lineToClose.stop();
          lineToClose.flush();
          lineToClose.close();
        } catch (RuntimeException ignored) {
        }
      }
      owner.archiveTrack(this);
    }

    @Override
    public void close() {
      release();
    }

    public synchronized void setGain(float left, float right) {
      float avg = (Math.max(0f, left) + Math.max(0f, right)) * 0.5f;
      this.gain = Math.min(1.0f, avg);
    }

    public void setPlaybackSpeed(float speed) {
      if (speed <= 0f || Float.isNaN(speed) || Float.isInfinite(speed)) return;
      if (Math.abs(speed - playbackSpeed) > 1e-4f) {
        owner.mixPendingAudio();
      }
      synchronized (this) {
        if (playing) {
          framesAtPlayStart = framesPlayedLocked();
          playStartNanos = owner.clock.getAsLong();
        }
        this.playbackSpeed = speed;
      }
    }

    public synchronized float playbackSpeed() {
      return playbackSpeed;
    }

    public synchronized boolean isPlaying() {
      return playing && !released;
    }

    public synchronized boolean isReleased() {
      return released;
    }

    public synchronized int underrunCount() {
      if (playing) framesPlayedLocked();
      return underruns;
    }

    public synchronized long framesPlayed() {
      return framesPlayedLocked();
    }

    public synchronized long framesWritten() {
      return framesWritten;
    }

    public synchronized long lifetimeFramesWritten() {
      return lifetimeFramesWritten;
    }

    public synchronized long lifetimeFramesPlayed() {
      if (playing) framesPlayedLocked();
      return lifetimeFramesPlayed;
    }

    public synchronized long nonSilentFrames() {
      return nonSilentFrames;
    }

    public synchronized boolean fillTimestamp(long[] outFrameAndNano) {
      if (released || outFrameAndNano == null || outFrameAndNano.length < 2) return false;
      long pos = framesPlayedLocked();
      if (!playing && pos == 0) return false;
      outFrameAndNano[0] = pos;
      outFrameAndNano[1] = owner.clock.getAsLong();
      return true;
    }

    boolean hasOpenHostLine() {
      SourceDataLine line = hostLine;
      return line != null && line.isOpen();
    }

    void onMuteChanged(boolean mute) {
      SourceDataLine lineToFlush = null;
      synchronized (this) {
        if (released) return;
        if (mute) {
          hostQueue.clear();
          lineToFlush = hostLine;
        } else if (playing) {
          ensureHostLineLocked();
          SourceDataLine line = hostLine;
          if (line != null && !line.isRunning()) line.start();
        }
      }
      if (lineToFlush != null) {
        try {
          lineToFlush.flush();
        } catch (RuntimeException ignored) {
        }
      }
    }

    /** Writes raw PCM bytes in this track's configured encoding. Returns bytes accepted. */
    public int writeBytes(byte[] data, int offset, int sizeInBytes, boolean blocking) {
      if (data == null || sizeInBytes <= 0 || offset < 0 || offset + sizeInBytes > data.length) {
        return 0;
      }
      int totalFrames = sizeInBytes / frameBytes;
      if (totalFrames <= 0) return 0;
      int writtenFrames = 0;
      while (writtenFrames < totalFrames) {
        int remaining = totalFrames - writtenFrames;
        int accept = acquireWritableFrames(remaining);
        if (accept <= 0) {
          if (!blocking) break;
          if (!waitForSpace(remaining)) break;
          continue;
        }
        int byteOffset = offset + writtenFrames * frameBytes;
        int byteLen = accept * frameBytes;
        byte[] pcm16 = convertToPcm16(data, byteOffset, byteLen);
        submitPcm16(pcm16, accept);
        writtenFrames += accept;
      }
      return writtenFrames * frameBytes;
    }

    /** Writes PCM shorts (16-bit). Returns shorts accepted. */
    public int writeShorts(short[] data, int offset, int sizeInShorts, boolean blocking) {
      if (data == null || sizeInShorts <= 0 || offset < 0 || offset + sizeInShorts > data.length) {
        return 0;
      }
      int shortsPerFrame = Math.max(1, channels);
      int totalFrames = sizeInShorts / shortsPerFrame;
      if (totalFrames <= 0) return 0;
      int writtenFrames = 0;
      while (writtenFrames < totalFrames) {
        int remaining = totalFrames - writtenFrames;
        int accept = acquireWritableFrames(remaining);
        if (accept <= 0) {
          if (!blocking) break;
          if (!waitForSpace(remaining)) break;
          continue;
        }
        byte[] pcm16 = shortsToPcm16(data, offset + writtenFrames * shortsPerFrame, accept);
        submitPcm16(pcm16, accept);
        writtenFrames += accept;
      }
      return writtenFrames * shortsPerFrame;
    }

    /** Writes PCM floats (32-bit IEEE). Returns floats accepted. */
    public int writeFloats(float[] data, int offset, int sizeInFloats, boolean blocking) {
      if (data == null || sizeInFloats <= 0 || offset < 0 || offset + sizeInFloats > data.length) {
        return 0;
      }
      int floatsPerFrame = Math.max(1, channels);
      int totalFrames = sizeInFloats / floatsPerFrame;
      if (totalFrames <= 0) return 0;
      int writtenFrames = 0;
      while (writtenFrames < totalFrames) {
        int remaining = totalFrames - writtenFrames;
        int accept = acquireWritableFrames(remaining);
        if (accept <= 0) {
          if (!blocking) break;
          if (!waitForSpace(remaining)) break;
          continue;
        }
        byte[] pcm16 = floatsToPcm16(data, offset + writtenFrames * floatsPerFrame, accept);
        submitPcm16(pcm16, accept);
        writtenFrames += accept;
      }
      return writtenFrames * floatsPerFrame;
    }

    /**
     * Writes PCM bytes from {@code buffer} (starting at its current position, up to {@code
     * sizeInBytes}), advancing {@code buffer.position()} by the bytes accepted.
     */
    public int writeBuffer(ByteBuffer buffer, int sizeInBytes, boolean blocking) {
      if (buffer == null || sizeInBytes <= 0) return 0;
      int available = Math.min(sizeInBytes, buffer.remaining());
      int totalFrames = available / frameBytes;
      if (totalFrames <= 0) return 0;
      int writtenFrames = 0;
      while (writtenFrames < totalFrames) {
        int remaining = totalFrames - writtenFrames;
        int accept = acquireWritableFrames(remaining);
        if (accept <= 0) {
          if (!blocking) break;
          if (!waitForSpace(remaining)) break;
          continue;
        }
        int byteLen = accept * frameBytes;
        byte[] raw = new byte[byteLen];
        buffer.get(raw);
        byte[] pcm16 = convertToPcm16(raw, 0, byteLen);
        submitPcm16(pcm16, accept);
        writtenFrames += accept;
      }
      return writtenFrames * frameBytes;
    }

    private synchronized int acquireWritableFrames(int requestedFrames) {
      if (released) return 0;
      long played = framesPlayedLocked();
      long queued = framesWritten - played;
      // When the buffer was completely empty while playing, rebase playback start to now so
      // newly arriving frames play smoothly from this instant instead of catching up instantly.
      if (playing && queued == 0) {
        framesAtPlayStart = framesWritten;
        playStartNanos = owner.clock.getAsLong();
      }
      long free = bufferSizeInFrames - queued;
      if (free <= 0) return 0;
      return (int) Math.min(requestedFrames, free);
    }

    private boolean waitForSpace(int remainingFrames) {
      synchronized (this) {
        if (released || !playing) return false;
      }
      long sleepMs = Math.max(2L, Math.min(10L, remainingFrames * 500L / sampleRate));
      try {
        Thread.sleep(sleepMs);
        return true;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }

    int pendingHostChunks() {
      return hostQueue.size();
    }

    private void submitPcm16(byte[] pcm16, int frames) {
      float trackGain;
      synchronized (this) {
        if (released) return;
        trackGain = this.gain;
      }
      // Measure level & apply track gain before publishing so accepted frame counters and stream
      // FIFO stay strictly atomic to concurrent pulls.
      byte[] rendered = applyGainAndMeasure(pcm16, frames, trackGain);
      boolean active;
      synchronized (this) {
        if (released) return;
        long played = framesPlayedLocked();
        if (playing && framesWritten == played) {
          framesAtPlayStart = framesWritten;
          playStartNanos = owner.clock.getAsLong();
        }
        framesWritten += frames;
        lifetimeFramesWritten += frames;
        enqueueStreamFifoLocked(rendered, played);
        active = playing;
      }
      owner.recordPcm(rendered, rendered.length, sampleRate, outputChannels);
      if (!owner.muted && owner.allowHostAudio && !owner.hostDeviceUnavailable) {
        if (active) {
          synchronized (this) {
            ensureHostLineLocked();
          }
        }
        // Preserve prebuffered and paused writes until play() drains them (stop()/flush() clear).
        if (!active || hostLine != null) {
          // Drop oldest stale chunk if host line fell behind so non-blocking callers never stall.
          while (!hostQueue.offer(rendered)) {
            if (hostQueue.poll() == null) break;
          }
        }
      }
    }

    private void clearStreamFifoLocked() {
      streamFifo.clear();
      streamFifoHeadOffset = 0;
      streamFifoBytes = 0;
      streamFramesConsumed = 0;
    }

    private void enqueueStreamFifoLocked(byte[] rendered, long played) {
      if (rendered == null || rendered.length == 0) return;
      int outFrameBytes = outputChannels * 2;
      float speed = playbackSpeed;
      // Drop already-played stale audio if no remote viewer has pulled for > 0.5 s wall time.
      long staleWindow = Math.max(1L, Math.round(sampleRate * 0.5 * (double) speed));
      long staleFrames = played - streamFramesConsumed - staleWindow;
      if (staleFrames > 0) {
        int dropBytes = (int) Math.min(streamFifoBytes, staleFrames * outFrameBytes);
        dropBytes = (dropBytes / outFrameBytes) * outFrameBytes;
        discardStreamFifoBytesLocked(dropBytes);
        streamFramesConsumed += dropBytes / outFrameBytes;
      }
      streamFifo.addLast(rendered);
      streamFifoBytes += rendered.length;
      long maxFrames =
          Math.max(bufferSizeInFrames * 2L, Math.round(sampleRate * 2.0 * Math.max(1.0, speed)));
      int maxBytes = (int) Math.min(Integer.MAX_VALUE / 4L, maxFrames * outFrameBytes);
      if (streamFifoBytes > maxBytes) {
        int excess = ((streamFifoBytes - maxBytes) / outFrameBytes) * outFrameBytes;
        discardStreamFifoBytesLocked(excess);
        streamFramesConsumed = Math.min(played, streamFramesConsumed + excess / outFrameBytes);
      }
    }

    private void discardStreamFifoBytesLocked(int bytesToDrop) {
      int rem = Math.min(bytesToDrop, streamFifoBytes);
      while (rem > 0 && !streamFifo.isEmpty()) {
        byte[] head = streamFifo.peekFirst();
        int avail = head.length - streamFifoHeadOffset;
        if (rem >= avail) {
          streamFifo.removeFirst();
          streamFifoHeadOffset = 0;
          streamFifoBytes -= avail;
          rem -= avail;
        } else {
          streamFifoHeadOffset += rem;
          streamFifoBytes -= rem;
          rem = 0;
        }
      }
    }

    synchronized PlayedSlice drainPlayedStreamPcm() {
      if (released) return null;
      long played = framesPlayedLocked();
      long delta = played - streamFramesConsumed;
      if (delta <= 0) return null;
      int outFrameBytes = outputChannels * 2;
      float speed = playbackSpeed;
      long maxSourceFrames = Math.max(sampleRate, (long) Math.ceil(sampleRate * (double) speed));
      if (delta > maxSourceFrames) {
        long skipFrames = Math.min(delta - maxSourceFrames, streamFifoBytes / outFrameBytes);
        discardStreamFifoBytesLocked((int) (skipFrames * outFrameBytes));
        delta = maxSourceFrames;
      }
      int availFrames = streamFifoBytes / outFrameBytes;
      int takeFrames = (int) Math.min(delta, availFrames);
      // Advance consumed cursor to played head even on underrun so silence gaps don't accrue debt.
      streamFramesConsumed = played;
      if (takeFrames <= 0) return null;
      int needBytes = takeFrames * outFrameBytes;
      byte[] raw = new byte[needBytes];
      int pos = 0;
      while (pos < needBytes && !streamFifo.isEmpty()) {
        byte[] head = streamFifo.peekFirst();
        int avail = head.length - streamFifoHeadOffset;
        int copy = Math.min(avail, needBytes - pos);
        System.arraycopy(head, streamFifoHeadOffset, raw, pos, copy);
        pos += copy;
        streamFifoBytes -= copy;
        if (copy == avail) {
          streamFifo.removeFirst();
          streamFifoHeadOffset = 0;
        } else {
          streamFifoHeadOffset += copy;
        }
      }
      byte[] out =
          Math.abs(speed - 1.0f) <= 1e-4f
              ? raw
              : resamplePcm16(raw, takeFrames, outputChannels, speed);
      long endNanos = lastPlayAdvanceNanos > 0 ? lastPlayAdvanceNanos : owner.clock.getAsLong();
      int outFrames = out.length / outFrameBytes;
      long durNanos = Math.round(outFrames * 1_000_000_000.0 / sampleRate);
      return new PlayedSlice(sampleRate, outputChannels, out, endNanos - durNanos, endNanos);
    }

    private static byte[] resamplePcm16(byte[] pcm16, int srcFrames, int channels, float speed) {
      int outFrames = Math.max(1, (int) Math.round(srcFrames / (double) speed));
      byte[] out = new byte[outFrames * channels * 2];
      int maxIdx = srcFrames - 1;
      for (int f = 0; f < outFrames; f++) {
        double srcPos = f * (double) speed;
        int i0 = Math.min(maxIdx, (int) srcPos);
        int i1 = Math.min(maxIdx, i0 + 1);
        double frac = srcPos - i0;
        for (int ch = 0; ch < channels; ch++) {
          int off0 = (i0 * channels + ch) * 2;
          int off1 = (i1 * channels + ch) * 2;
          short s0 = (short) ((pcm16[off0] & 0xFF) | (pcm16[off0 + 1] << 8));
          short s1 = (short) ((pcm16[off1] & 0xFF) | (pcm16[off1 + 1] << 8));
          int sample = (int) Math.round(s0 + (s1 - s0) * frac);
          if (sample > 32767) sample = 32767;
          else if (sample < -32768) sample = -32768;
          int dst = (f * channels + ch) * 2;
          out[dst] = (byte) (sample & 0xFF);
          out[dst + 1] = (byte) ((sample >>> 8) & 0xFF);
        }
      }
      return out;
    }

    private byte[] applyGainAndMeasure(byte[] pcm16, int frames, float trackGain) {
      int samples = pcm16.length / 2;
      if (samples == 0) return pcm16;
      byte[] out = new byte[pcm16.length];
      double sumSq = 0;
      int peak = 0;
      long nonSilent = 0;
      int ch = outputChannels;
      for (int f = 0; f < frames; f++) {
        boolean frameNonSilent = false;
        for (int c = 0; c < ch; c++) {
          int idx = (f * ch + c) * 2;
          if (idx + 1 >= pcm16.length) break;
          short raw = (short) ((pcm16[idx] & 0xFF) | (pcm16[idx + 1] << 8));
          int scaled = Math.round(raw * trackGain);
          if (scaled > 32767) scaled = 32767;
          else if (scaled < -32768) scaled = -32768;
          out[idx] = (byte) (scaled & 0xFF);
          out[idx + 1] = (byte) ((scaled >>> 8) & 0xFF);
          int abs = Math.abs(scaled);
          if (abs > peak) peak = abs;
          if (abs > SILENCE_THRESHOLD) frameNonSilent = true;
          double norm = scaled / 32768.0;
          sumSq += norm * norm;
        }
        if (frameNonSilent) nonSilent++;
      }
      double rms = Math.sqrt(sumSq / samples);
      double peakNorm = peak / 32768.0;
      synchronized (this) {
        nonSilentFrames += nonSilent;
        recentRms = rms;
        if (peakNorm > maxPeak) maxPeak = peakNorm;
      }
      return out;
    }

    private long framesPlayedLocked() {
      if (!playing) return framesAtPlayStart;
      long now = owner.clock.getAsLong();
      long elapsedNanos = Math.max(0L, now - playStartNanos);
      long advanced =
          (long) (elapsedNanos * (sampleRate * (double) playbackSpeed) / 1_000_000_000.0);
      long pos = framesAtPlayStart + advanced;
      if (pos > framesWritten) {
        long delta = framesWritten - lastPlayPos;
        if (delta > 0) {
          lifetimeFramesPlayed += delta;
          long consumedFromStart = Math.max(0L, framesWritten - framesAtPlayStart);
          long endAt =
              playStartNanos
                  + Math.round(
                      consumedFromStart * 1_000_000_000.0 / (sampleRate * (double) playbackSpeed));
          lastPlayAdvanceNanos = Math.min(now, endAt);
        }
        if (framesWritten > 0 && advanced > 0) underruns++;
        framesAtPlayStart = framesWritten;
        lastPlayPos = framesWritten;
        playStartNanos = now;
        return framesWritten;
      }
      long delta = pos - lastPlayPos;
      if (delta > 0) {
        lifetimeFramesPlayed += delta;
        lastPlayPos = pos;
        lastPlayAdvanceNanos = now;
      }
      return pos;
    }

    private void ensureHostLineLocked() {
      if (hostLine != null || !owner.allowHostAudio || owner.hostDeviceUnavailable || owner.muted) {
        return;
      }
      AudioFormat format = new AudioFormat(sampleRate, 16, outputChannels, true, false);
      try {
        DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
        SourceDataLine line = (SourceDataLine) AudioSystem.getLine(info);
        int lineBytes = Math.max(4096, (sampleRate / 10) * outputChannels * 2);
        line.open(format, lineBytes);
        if (playing) line.start();
        hostLine = line;
        Thread pump = new Thread(() -> pumpHostLine(line), "host-audio-track-" + id);
        pump.setDaemon(true);
        pumpThread = pump;
        pump.start();
      } catch (LineUnavailableException | IllegalArgumentException | SecurityException e) {
        owner.hostDeviceUnavailable = true;
        owner.hostUnavailableReason = e.getMessage() == null ? e.toString() : e.getMessage();
        hostQueue.clear();
      }
    }

    private void pumpHostLine(SourceDataLine line) {
      while (!released && hostLine == line) {
        if (!isPlaying()) {
          try {
            Thread.sleep(10);
          } catch (InterruptedException e) {
            break;
          }
          continue;
        }
        byte[] chunk;
        try {
          chunk = hostQueue.poll(100, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          break;
        }
        if (chunk == null) continue;
        if (chunk == STOP_SENTINEL || released) break;
        if (owner.muted) continue;
        float vol = owner.streamVolumeGain;
        byte[] toPlay = vol >= 0.999f ? chunk : scalePcm16(chunk, vol);
        try {
          line.write(toPlay, 0, toPlay.length);
        } catch (RuntimeException e) {
          break;
        }
      }
    }

    private static byte[] scalePcm16(byte[] pcm16, float gain) {
      if (gain <= 0.0001f) return new byte[pcm16.length];
      byte[] out = new byte[pcm16.length];
      for (int i = 0; i + 1 < pcm16.length; i += 2) {
        short s = (short) ((pcm16[i] & 0xFF) | (pcm16[i + 1] << 8));
        int scaled = Math.round(s * gain);
        if (scaled > 32767) scaled = 32767;
        else if (scaled < -32768) scaled = -32768;
        out[i] = (byte) (scaled & 0xFF);
        out[i + 1] = (byte) ((scaled >>> 8) & 0xFF);
      }
      return out;
    }

    private byte[] convertToPcm16(byte[] src, int offset, int byteLen) {
      int frames = byteLen / frameBytes;
      if (encoding == ENCODING_PCM_16BIT && channels == outputChannels) {
        byte[] copy = new byte[byteLen];
        System.arraycopy(src, offset, copy, 0, byteLen);
        return copy;
      }
      byte[] out = new byte[frames * outputChannels * 2];
      int bps = bytesPerSample(encoding);
      ByteBuffer bb = ByteBuffer.wrap(src, offset, byteLen).order(ByteOrder.LITTLE_ENDIAN);
      for (int f = 0; f < frames; f++) {
        int frameStart = offset + f * frameBytes;
        for (int c = 0; c < outputChannels; c++) {
          int samplePos = frameStart + c * bps;
          int s16 =
              switch (encoding) {
                case ENCODING_PCM_16BIT ->
                    (short) ((src[samplePos] & 0xFF) | (src[samplePos + 1] << 8));
                case ENCODING_PCM_8BIT -> ((src[samplePos] & 0xFF) - 128) << 8;
                case ENCODING_PCM_24BIT_PACKED ->
                    (short) ((src[samplePos + 1] & 0xFF) | (src[samplePos + 2] << 8));
                case ENCODING_PCM_32BIT ->
                    (short) ((src[samplePos + 2] & 0xFF) | (src[samplePos + 3] << 8));
                case ENCODING_PCM_FLOAT -> {
                  float fv = bb.getFloat(samplePos);
                  int v = Math.round(fv * 32767f);
                  yield Math.max(-32768, Math.min(32767, v));
                }
                default -> 0;
              };
          int dst = (f * outputChannels + c) * 2;
          out[dst] = (byte) (s16 & 0xFF);
          out[dst + 1] = (byte) ((s16 >>> 8) & 0xFF);
        }
      }
      return out;
    }

    private byte[] shortsToPcm16(short[] src, int offset, int frames) {
      byte[] out = new byte[frames * outputChannels * 2];
      for (int f = 0; f < frames; f++) {
        for (int c = 0; c < outputChannels; c++) {
          short s = src[offset + f * channels + c];
          int dst = (f * outputChannels + c) * 2;
          out[dst] = (byte) (s & 0xFF);
          out[dst + 1] = (byte) ((s >>> 8) & 0xFF);
        }
      }
      return out;
    }

    private byte[] floatsToPcm16(float[] src, int offset, int frames) {
      byte[] out = new byte[frames * outputChannels * 2];
      for (int f = 0; f < frames; f++) {
        for (int c = 0; c < outputChannels; c++) {
          float fv = src[offset + f * channels + c];
          int s = Math.max(-32768, Math.min(32767, Math.round(fv * 32767f)));
          int dst = (f * outputChannels + c) * 2;
          out[dst] = (byte) (s & 0xFF);
          out[dst + 1] = (byte) ((s >>> 8) & 0xFF);
        }
      }
      return out;
    }

    public synchronized TrackSnapshot snapshot() {
      if (playing) framesPlayedLocked();
      return new TrackSnapshot(
          id,
          label,
          sampleRate,
          channels,
          encoding,
          bufferSizeInFrames,
          playing && !released,
          released,
          gain,
          playbackSpeed,
          lifetimeFramesWritten,
          lifetimeFramesPlayed,
          nonSilentFrames,
          underruns,
          recentRms,
          maxPeak);
    }
  }

  // -----------------------------------------------------------------------------------------------
  // WAV recording

  private static final class WavRecorder implements Closeable {
    final Path path;
    private final RandomAccessFile out;
    int sampleRate;
    int channels;
    long dataBytes;
    private boolean headerWritten;

    WavRecorder(Path path) throws IOException {
      this.path = path;
      this.out = new RandomAccessFile(path.toFile(), "rw");
      this.out.setLength(0);
    }

    void write(byte[] pcm16, int offset, int length, int rate, int ch) throws IOException {
      if (!headerWritten) {
        sampleRate = rate;
        channels = ch;
        out.write(wavHeader(rate, ch, 0));
        headerWritten = true;
      }
      // If a later track has a different format, keep writing matching format only so the WAV
      // remains valid.
      if (rate != sampleRate || ch != channels) return;
      out.write(pcm16, offset, length);
      dataBytes += length;
      patchSizes();
    }

    private void patchSizes() throws IOException {
      long pos = out.getFilePointer();
      int dataSize = (int) Math.min(Integer.MAX_VALUE, dataBytes);
      int riffSize = 36 + dataSize;
      out.seek(4);
      writeLeInt(out, riffSize);
      out.seek(40);
      writeLeInt(out, dataSize);
      out.seek(pos);
    }

    @Override
    public void close() throws IOException {
      try {
        if (!headerWritten) {
          sampleRate = 44_100;
          channels = 2;
          out.write(wavHeader(sampleRate, channels, 0));
          headerWritten = true;
        } else {
          patchSizes();
        }
      } finally {
        out.close();
      }
    }

    private static byte[] wavHeader(int sampleRate, int channels, int dataSize) {
      ByteBuffer b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
      b.put((byte) 'R').put((byte) 'I').put((byte) 'F').put((byte) 'F');
      b.putInt(36 + dataSize);
      b.put((byte) 'W').put((byte) 'A').put((byte) 'V').put((byte) 'E');
      b.put((byte) 'f').put((byte) 'm').put((byte) 't').put((byte) ' ');
      b.putInt(16); // PCM fmt chunk size
      b.putShort((short) 1); // PCM format
      b.putShort((short) channels);
      b.putInt(sampleRate);
      b.putInt(sampleRate * channels * 2); // byte rate
      b.putShort((short) (channels * 2)); // block align
      b.putShort((short) 16); // bits per sample
      b.put((byte) 'd').put((byte) 'a').put((byte) 't').put((byte) 'a');
      b.putInt(dataSize);
      return b.array();
    }

    private static void writeLeInt(RandomAccessFile f, int v) throws IOException {
      f.write(v & 0xFF);
      f.write((v >>> 8) & 0xFF);
      f.write((v >>> 16) & 0xFF);
      f.write((v >>> 24) & 0xFF);
    }
  }
}
