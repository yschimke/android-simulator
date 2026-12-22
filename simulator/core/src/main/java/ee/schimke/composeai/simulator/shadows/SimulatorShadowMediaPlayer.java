package ee.schimke.composeai.simulator.shadows;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.media.HostAudio;
import ee.schimke.composeai.simulator.media.HostAudioDecoder;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowMediaPlayer;

/**
 * Robolectric's {@code MediaPlayer} shadow extended with real audio playback through {@link
 * HostAudio}: real files, {@code file:} / {@code http(s):} URIs and raw resources decode via {@link
 * HostAudioDecoder} and play in real time; synthetic test {@code DataSource}s continue to use
 * Robolectric's state machine.
 */
@Implements(MediaPlayer.class)
public class SimulatorShadowMediaPlayer extends ShadowMediaPlayer {

  private static final int MAX_MEMORY_PCM_BYTES = 16 * 1024 * 1024;

  @RealObject private MediaPlayer realPlayer;

  private String hostSource;
  private HostAudioDecoder.DecodedPcm memoryPcm;
  private boolean hostManaged;
  private volatile boolean hostPrepared;
  private volatile boolean hostPlaying;
  private volatile boolean hostCompleted;
  private volatile boolean hostLooping;
  private volatile float hostLeft = 1.0f;
  private volatile float hostRight = 1.0f;
  private volatile int hostDurationMs = -1;
  private volatile int hostBasePositionMs;

  private MediaPlayer.OnPreparedListener hostPreparedListener;
  private MediaPlayer.OnCompletionListener hostCompletionListener;
  private MediaPlayer.OnSeekCompleteListener hostSeekListener;

  private final AtomicInteger streamGen = new AtomicInteger();
  private HostAudio.Track hostTrack;
  private Process decodeProcess;
  private Thread pumpThread;

  @Implementation
  protected static MediaPlayer create(Context context, int resid) {
    return createFromResource(context, resid, null, 0);
  }

  @Implementation
  protected static MediaPlayer create(
      Context context, int resid, AudioAttributes audioAttributes, int audioSessionId) {
    return createFromResource(context, resid, audioAttributes, audioSessionId);
  }

  private static MediaPlayer createFromResource(
      Context context, int resid, AudioAttributes attrs, int sessionId) {
    byte[] raw = readRawResource(context, resid);
    HostAudioDecoder.DecodedPcm pcm =
        raw == null ? null : HostAudioDecoder.decodeBytes(raw, MAX_MEMORY_PCM_BYTES);
    if (pcm == null) {
      MediaPlayer registered =
          attrs == null
              ? ShadowMediaPlayer.create(context, resid)
              : ShadowMediaPlayer.create(context, resid, attrs, sessionId);
      if (registered != null || raw == null) return registered;
      pcm = HostAudioDecoder.silence("the sound resource " + resid, -1, MAX_MEMORY_PCM_BYTES);
    }
    MediaPlayer mp = new MediaPlayer();
    if (attrs != null) mp.setAudioAttributes(attrs);
    if (sessionId > 0) mp.setAudioSessionId(sessionId);
    SimulatorShadowMediaPlayer shadow = Shadow.extract(mp);
    shadow.bindPcm(pcm);
    shadow.hostPrepared = true;
    return mp;
  }

  private static byte[] readRawResource(Context context, int resid) {
    if (context == null || resid == 0) return null;
    try (InputStream in = context.getResources().openRawResource(resid)) {
      return in.readAllBytes();
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  @Implementation
  @Override
  protected void setDataSource(String path) throws IOException {
    if (tryBindSource(path)) return;
    orSilence(() -> super.setDataSource(path), isRemote(path), "" + path);
  }

  @Implementation
  @Override
  protected void setDataSource(String path, Map<String, String> headers) throws IOException {
    if (tryBindSource(path)) return;
    orSilence(() -> super.setDataSource(path, headers), isRemote(path), "" + path);
  }

  @Implementation
  @Override
  protected void setDataSource(Context context, Uri uri) throws IOException {
    if (tryBindUri(context, uri)) return;
    orSilence(() -> super.setDataSource(context, uri), isReal(context, uri), "" + uri);
  }

  @Implementation
  @Override
  protected void setDataSource(Context context, Uri uri, Map<String, String> headers)
      throws IOException {
    if (tryBindUri(context, uri)) return;
    orSilence(() -> super.setDataSource(context, uri, headers), isReal(context, uri), "" + uri);
  }

  @Implementation
  @Override
  protected void setDataSource(AssetFileDescriptor afd) throws IOException {
    boolean read = false;
    if (afd != null) {
      try (InputStream in = afd.createInputStream()) {
        byte[] bytes = in.readAllBytes();
        if (bindMemory(bytes)) return;
        read = bytes.length > 0;
      } catch (IOException | RuntimeException ignored) {
      }
    }
    orSilence(() -> super.setDataSource(afd), read, "a sound of the app's");
  }

  /**
   * An asset's slice of a file, as libGDX's music opens one ({@code openFd}'s descriptor, offset
   * and length): decoded on the host like an {@link AssetFileDescriptor}.
   */
  @Implementation
  @Override
  protected void setDataSource(java.io.FileDescriptor fd, long offset, long length)
      throws IOException {
    boolean read = false;
    if (fd != null && fd.valid() && length > 0 && length <= Integer.MAX_VALUE) {
      // Positional reads through a stream that is never closed: the descriptor is the app's, which
      // may read other slices from it, and closing a stream over it would close it.
      java.nio.channels.FileChannel channel = new java.io.FileInputStream(fd).getChannel();
      try {
        java.nio.ByteBuffer bytes = java.nio.ByteBuffer.allocate((int) length);
        while (bytes.hasRemaining() && channel.read(bytes, offset + bytes.position()) > 0) {}
        if (bindMemory(bytes.array())) return;
        read = bytes.position() > 0;
      } catch (IOException | RuntimeException ignored) {
      }
    }
    orSilence(() -> super.setDataSource(fd, offset, length), read, "a sound of the app's");
  }

  private boolean bindMemory(byte[] bytes) {
    HostAudioDecoder.DecodedPcm pcm = HostAudioDecoder.decodeBytes(bytes, MAX_MEMORY_PCM_BYTES);
    if (pcm == null) return false;
    bindPcm(pcm);
    return true;
  }

  private synchronized void bindPcm(HostAudioDecoder.DecodedPcm pcm) {
    stopPlaybackLocked();
    memoryPcm = pcm;
    hostSource = null;
    hostManaged = true;
    hostDurationMs = pcm.durationMs();
    hostPrepared = false;
    hostBasePositionMs = 0;
  }

  private interface Source {
    void set() throws IOException;
  }

  /**
   * Hands Robolectric a source the host did not decode, for the synthetic ones a test registers.
   * One it knows nothing of either plays as silence when it is [real]: Robolectric would refuse it
   * here, and an app that carries on then fails in {@code start()}, where a device plays the sound.
   */
  private void orSilence(Source robolectric, boolean real, String what) throws IOException {
    try {
      robolectric.set();
    } catch (IllegalArgumentException e) {
      if (!real) throw e;
      bindPcm(HostAudioDecoder.silence(what, -1, MAX_MEMORY_PCM_BYTES));
    }
  }

  private static boolean isRemote(String source) {
    return source != null && (source.startsWith("http://") || source.startsWith("https://"));
  }

  private boolean tryBindUri(Context context, Uri uri) {
    if (uri == null) return false;
    String scheme = uri.getScheme();
    if ("file".equals(scheme) || scheme == null) {
      return tryBindSource(uri.getPath());
    }
    if ("http".equals(scheme) || "https".equals(scheme)) {
      return tryBindSource(uri.toString());
    }
    if ("content".equals(scheme) || "android.resource".equals(scheme)) {
      if (context != null) {
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
          if (in != null && bindMemory(in.readAllBytes())) return true;
        } catch (IOException | RuntimeException ignored) {
        }
      }
    }
    return false;
  }

  /** Whether [uri] is on the network or has content to read. */
  private static boolean isReal(Context context, Uri uri) {
    if (uri == null) return false;
    if (isRemote(uri.toString())) return true;
    if (context == null) return false;
    try (InputStream in = context.getContentResolver().openInputStream(uri)) {
      return in != null && in.read() >= 0;
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  private synchronized boolean tryBindSource(String source) {
    if (source == null || source.isEmpty()) return false;
    boolean isHttp = isRemote(source);
    File local = isHttp ? null : new File(source);
    if (!isHttp && (local == null || !local.isFile())) return false;
    if (isHttp && ee.schimke.composeai.simulator.media.HostCodecs.ffmpegPath() == null) {
      return false;
    }
    stopPlaybackLocked();
    hostSource = isHttp ? source : local.getAbsolutePath();
    memoryPcm = null;
    hostManaged = true;
    hostPrepared = false;
    hostBasePositionMs = 0;
    hostDurationMs = local != null ? HostAudioDecoder.probeDurationMs(local) : -1;
    return true;
  }

  @Implementation
  @Override
  protected void prepare() {
    if (!hostManaged) {
      super.prepare();
      return;
    }
    synchronized (this) {
      ensureFallbackDecodedLocked();
      hostPrepared = true;
    }
  }

  @Implementation
  @Override
  protected void prepareAsync() {
    if (!hostManaged) {
      super.prepareAsync();
      return;
    }
    synchronized (this) {
      ensureFallbackDecodedLocked();
      hostPrepared = true;
    }
    MediaPlayer.OnPreparedListener listener = hostPreparedListener;
    if (listener != null) {
      new Handler(Looper.getMainLooper()).post(() -> listener.onPrepared(realPlayer));
    }
  }

  private void ensureFallbackDecodedLocked() {
    if (memoryPcm == null
        && hostSource != null
        && !isRemote(hostSource)
        && ee.schimke.composeai.simulator.media.HostCodecs.ffmpegPath() == null) {
      memoryPcm = HostAudioDecoder.decodeFile(new File(hostSource), MAX_MEMORY_PCM_BYTES);
      if (memoryPcm == null) {
        memoryPcm = HostAudioDecoder.silence(hostSource, hostDurationMs, MAX_MEMORY_PCM_BYTES);
      }
      hostDurationMs = memoryPcm.durationMs();
    }
  }

  @Implementation
  @Override
  protected void start() {
    if (!hostManaged) {
      super.start();
      return;
    }
    synchronized (this) {
      if (!hostPrepared) {
        ensureFallbackDecodedLocked();
        hostPrepared = true;
      }
      if (hostPlaying) return;
      if (hostTrack != null && !hostTrack.isReleased() && !hostCompleted) {
        hostPlaying = true;
        hostTrack.play();
      } else {
        int startPos = hostCompleted ? 0 : hostBasePositionMs;
        stopPlaybackLocked();
        hostBasePositionMs = startPos;
        hostPlaying = true;
        startPlaybackFromLocked(startPos);
      }
    }
  }

  @Implementation
  @Override
  protected void _pause() {
    if (!hostManaged) {
      super._pause();
      return;
    }
    synchronized (this) {
      if (!hostPlaying) return;
      hostPlaying = false;
      if (hostTrack != null) hostTrack.pause();
    }
  }

  @Implementation
  @Override
  protected void _stop() {
    if (!hostManaged) {
      super._stop();
      return;
    }
    synchronized (this) {
      stopPlaybackLocked();
      hostBasePositionMs = 0;
    }
  }

  @Implementation
  @Override
  protected void _reset() {
    synchronized (this) {
      stopPlaybackLocked();
      hostManaged = false;
      hostSource = null;
      memoryPcm = null;
      hostPrepared = false;
      hostDurationMs = -1;
      hostBasePositionMs = 0;
    }
    super._reset();
  }

  @Implementation
  @Override
  protected void _release() {
    synchronized (this) {
      stopPlaybackLocked();
      hostManaged = false;
      hostSource = null;
      memoryPcm = null;
    }
    super._release();
  }

  @Implementation
  @Override
  protected void seekTo(int msec) {
    if (!hostManaged) {
      super.seekTo(msec);
      return;
    }
    doHostSeek(msec);
  }

  @Implementation(minSdk = android.os.Build.VERSION_CODES.O)
  @Override
  protected void seekTo(long msec, int mode) {
    if (!hostManaged) {
      super.seekTo(msec, mode);
      return;
    }
    doHostSeek((int) Math.max(0L, Math.min(Integer.MAX_VALUE, msec)));
  }

  private void doHostSeek(int msec) {
    int target = Math.max(0, msec);
    synchronized (this) {
      boolean wasPlaying = hostPlaying;
      stopPlaybackLocked();
      hostBasePositionMs = target;
      if (wasPlaying) {
        hostPlaying = true;
        startPlaybackFromLocked(target);
      }
    }
    MediaPlayer.OnSeekCompleteListener listener = hostSeekListener;
    if (listener != null) {
      new Handler(Looper.getMainLooper()).post(() -> listener.onSeekComplete(realPlayer));
    }
  }

  @Implementation
  @Override
  protected boolean isPlaying() {
    return hostManaged ? hostPlaying : super.isPlaying();
  }

  @Implementation
  @Override
  protected int getCurrentPosition() {
    if (!hostManaged) return super.getCurrentPosition();
    HostAudio.Track t = hostTrack;
    if (t == null) return hostBasePositionMs;
    long playedMs = t.framesPlayed() * 1000L / Math.max(1, t.sampleRate);
    return (int) (hostBasePositionMs + playedMs);
  }

  @Implementation
  @Override
  protected int getDuration() {
    if (!hostManaged) return super.getDuration();
    return hostDurationMs;
  }

  @Implementation
  @Override
  protected void setVolume(float left, float right) {
    hostLeft = left;
    hostRight = right;
    HostAudio.Track t = hostTrack;
    if (t != null) t.setGain(left, right);
    super.setVolume(left, right);
  }

  @Implementation
  @Override
  protected void setLooping(boolean looping) {
    hostLooping = looping;
    super.setLooping(looping);
  }

  @Implementation
  @Override
  protected boolean isLooping() {
    return hostManaged ? hostLooping : super.isLooping();
  }

  @Implementation
  @Override
  protected void setOnPreparedListener(MediaPlayer.OnPreparedListener listener) {
    hostPreparedListener = listener;
    super.setOnPreparedListener(listener);
  }

  @Implementation
  @Override
  protected void setOnCompletionListener(MediaPlayer.OnCompletionListener listener) {
    hostCompletionListener = listener;
    super.setOnCompletionListener(listener);
  }

  @Implementation
  @Override
  protected void setOnSeekCompleteListener(MediaPlayer.OnSeekCompleteListener listener) {
    hostSeekListener = listener;
    super.setOnSeekCompleteListener(listener);
  }

  private void startPlaybackFromLocked(int startMs) {
    ensureFallbackDecodedLocked();
    hostCompleted = false;
    int gen = streamGen.incrementAndGet();
    HostAudioDecoder.DecodedPcm pcm = memoryPcm;
    String src = hostSource;
    int rate = pcm != null ? pcm.sampleRate() : HostAudioDecoder.DEFAULT_SAMPLE_RATE;
    int ch = pcm != null ? pcm.channels() : HostAudioDecoder.DEFAULT_CHANNELS;
    HostAudio.Track track =
        HostAudio.get().openTrack("MediaPlayer", rate, ch, HostAudio.ENCODING_PCM_16BIT, rate / 4);
    track.setGain(hostLeft, hostRight);
    track.play();
    hostTrack = track;

    Thread t =
        new Thread(
            () -> {
              boolean finished = false;
              try {
                if (pcm != null) {
                  finished = playMemoryPcm(pcm, startMs, track, gen);
                } else if (src != null) {
                  finished = playStream(src, startMs, track, gen);
                }
              } finally {
                onStreamEnded(track, gen, finished);
              }
            },
            "host-mediaplayer-" + track.id);
    t.setDaemon(true);
    pumpThread = t;
    t.start();
  }

  private boolean playMemoryPcm(
      HostAudioDecoder.DecodedPcm pcm, int startMs, HostAudio.Track track, int gen) {
    byte[] data = pcm.pcm16();
    int frameBytes = pcm.channels() * 2;
    int startByte =
        (int)
            Math.min(
                data.length,
                ((long) startMs * pcm.sampleRate() / 1000L) * frameBytes);
    startByte = (startByte / frameBytes) * frameBytes;
    int offset = startByte;
    int chunk = Math.max(frameBytes, (pcm.sampleRate() / 20) * frameBytes);
    while (streamGen.get() == gen && !track.isReleased()) {
      int len = Math.min(chunk, data.length - offset);
      if (len <= 0) {
        if (!waitForDrain(track, gen)) return false;
        if (hostLooping && streamGen.get() == gen && !track.isReleased()) {
          offset = 0;
          hostBasePositionMs = 0;
          track.flush();
          continue;
        }
        return true;
      }
      if (!writeAllOrPause(track, data, offset, len, gen)) return false;
      offset += len;
    }
    return false;
  }

  private boolean playStream(String src, int startMs, HostAudio.Track track, int gen) {
    int seekMs = startMs;
    while (streamGen.get() == gen && !track.isReleased()) {
      Process proc;
      try {
        proc = HostAudioDecoder.startStream(src, seekMs);
      } catch (IOException e) {
        return false;
      }
      if (proc == null) return false;
      synchronized (this) {
        if (streamGen.get() != gen) {
          proc.destroyForcibly();
          return false;
        }
        decodeProcess = proc;
      }
      byte[] buf = new byte[8192];
      int filled = 0;
      try (InputStream in = proc.getInputStream()) {
        int n;
        while (streamGen.get() == gen
            && !track.isReleased()
            && (n = in.read(buf, filled, buf.length - filled)) >= 0) {
          filled += n;
          int aligned = (filled / track.frameBytes) * track.frameBytes;
          if (aligned > 0) {
            if (!writeAllOrPause(track, buf, 0, aligned, gen)) return false;
            int carry = filled - aligned;
            if (carry > 0) System.arraycopy(buf, aligned, buf, 0, carry);
            filled = carry;
          }
        }
      } catch (IOException ignored) {
        if (streamGen.get() != gen || track.isReleased()) return false;
      } finally {
        proc.destroyForcibly();
      }
      if (!waitForDrain(track, gen)) return false;
      if (!hostLooping || streamGen.get() != gen || track.isReleased()) return true;
      seekMs = 0;
      hostBasePositionMs = 0;
      track.flush();
    }
    return false;
  }

  /**
   * Writes all {@code length} bytes to {@code track}, sleeping while paused and retrying any
   * unwritten remainder after resume so pause/resume never drops audio or skips position.
   */
  private boolean writeAllOrPause(
      HostAudio.Track track, byte[] data, int offset, int length, int gen) {
    int writtenTotal = 0;
    while (writtenTotal < length && streamGen.get() == gen && !track.isReleased()) {
      while (!hostPlaying && streamGen.get() == gen && !track.isReleased()) {
        try {
          Thread.sleep(20);
        } catch (InterruptedException e) {
          return false;
        }
      }
      if (streamGen.get() != gen || track.isReleased()) return false;
      int w = track.writeBytes(data, offset + writtenTotal, length - writtenTotal, true);
      if (w > 0) {
        writtenTotal += w;
      } else if (hostPlaying) {
        return false;
      }
    }
    return writtenTotal >= length;
  }

  private boolean waitForDrain(HostAudio.Track track, int gen) {
    while (streamGen.get() == gen && !track.isReleased()) {
      if (!hostPlaying) {
        try {
          Thread.sleep(20);
        } catch (InterruptedException e) {
          return false;
        }
        continue;
      }
      if (track.framesPlayed() >= track.framesWritten()) return true;
      try {
        Thread.sleep(15);
      } catch (InterruptedException e) {
        return false;
      }
    }
    return false;
  }

  private void onStreamEnded(HostAudio.Track track, int gen, boolean completedNaturally) {
    boolean notifyCompletion = false;
    HostAudio.Track toRelease = null;
    synchronized (this) {
      if (streamGen.get() == gen && hostTrack == track) {
        hostPlaying = false;
        if (completedNaturally) {
          hostCompleted = true;
          notifyCompletion = true;
        } else {
          // Decoder failed to start or aborted without stop()/seekTo(): release track so
          // isPlaying() does not stick at true and a later start() can retry cleanly.
          hostCompleted = false;
          hostTrack = null;
          toRelease = track;
        }
      }
    }
    if (toRelease != null) {
      toRelease.release();
    }
    if (notifyCompletion) {
      MediaPlayer.OnCompletionListener listener = hostCompletionListener;
      if (listener != null) {
        new Handler(Looper.getMainLooper()).post(() -> listener.onCompletion(realPlayer));
      }
    }
  }

  private void stopPlaybackLocked() {
    streamGen.incrementAndGet();
    hostPlaying = false;
    hostCompleted = false;
    Process proc = decodeProcess;
    decodeProcess = null;
    if (proc != null) proc.destroyForcibly();
    Thread t = pumpThread;
    pumpThread = null;
    if (t != null) t.interrupt();
    HostAudio.Track track = hostTrack;
    hostTrack = null;
    if (track != null) track.release();
  }
}
