package ee.schimke.composeai.simulator.shadows;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.SoundPool;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.media.HostAudio;
import ee.schimke.composeai.simulator.media.HostAudioDecoder;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowSoundPool;

/**
 * Robolectric's {@code SoundPool} shadow extended with real audio playback through {@link
 * HostAudio}: loaded files, raw resources and {@code AssetFileDescriptor}s are decoded to PCM in
 * memory, {@code OnLoadCompleteListener} is notified on the main thread, and {@code play} streams
 * the clip to {@link HostAudio}.
 */
@Implements(SoundPool.class)
public class SimulatorShadowSoundPool extends ShadowSoundPool {

  private static final int MAX_CLIP_PCM_BYTES = 4 * 1024 * 1024;

  @RealObject private SoundPool realSoundPool;

  private final Map<Integer, HostAudioDecoder.DecodedPcm> clips = new ConcurrentHashMap<>();
  private final Map<Integer, HostAudio.Track> activeStreams = new ConcurrentHashMap<>();
  private final AtomicInteger nextStreamId = new AtomicInteger(1);
  private volatile SoundPool.OnLoadCompleteListener loadListener;

  @Implementation
  @Override
  protected void setOnLoadCompleteListener(SoundPool.OnLoadCompleteListener listener) {
    loadListener = listener;
    super.setOnLoadCompleteListener(listener);
  }

  @Implementation
  @Override
  protected int load(String path, int priority) {
    int id = super.load(path, priority);
    if (path != null) {
      HostAudioDecoder.DecodedPcm pcm = HostAudioDecoder.decodeFile(new File(path), MAX_CLIP_PCM_BYTES);
      if (pcm != null) {
        clips.put(id, pcm);
        notifyLoaded(id, 0);
      }
    }
    return id;
  }

  @Implementation
  @Override
  protected int load(Context context, int resId, int priority) {
    int id = super.load(context, resId, priority);
    if (context != null && resId != 0) {
      try (InputStream in = context.getResources().openRawResource(resId)) {
        HostAudioDecoder.DecodedPcm pcm =
            HostAudioDecoder.decodeBytes(in.readAllBytes(), MAX_CLIP_PCM_BYTES);
        if (pcm != null) {
          clips.put(id, pcm);
          notifyLoaded(id, 0);
        }
      } catch (IOException | RuntimeException ignored) {
      }
    }
    return id;
  }

  @Implementation
  protected int load(AssetFileDescriptor afd, int priority) {
    int id = super.load("afd:" + System.identityHashCode(afd), priority);
    if (afd != null) {
      try (InputStream in = afd.createInputStream()) {
        HostAudioDecoder.DecodedPcm pcm =
            HostAudioDecoder.decodeBytes(in.readAllBytes(), MAX_CLIP_PCM_BYTES);
        if (pcm != null) {
          clips.put(id, pcm);
          notifyLoaded(id, 0);
        }
      } catch (IOException | RuntimeException ignored) {
      }
    }
    return id;
  }

  private void notifyLoaded(int soundId, int status) {
    SoundPool.OnLoadCompleteListener l = loadListener;
    if (l != null) {
      new Handler(Looper.getMainLooper())
          .post(() -> l.onLoadComplete(realSoundPool, soundId, status));
    }
  }

  @Implementation
  @Override
  protected int _play(
      int soundID, float leftVolume, float rightVolume, int priority, int loop, float rate) {
    super._play(soundID, leftVolume, rightVolume, priority, loop, rate);
    return startClip(soundID, leftVolume, rightVolume, loop, rate);
  }

  @Implementation
  @Override
  protected int _play(
      int soundID,
      float leftVolume,
      float rightVolume,
      int priority,
      int loop,
      float rate,
      int playerIId) {
    super._play(soundID, leftVolume, rightVolume, priority, loop, rate, playerIId);
    return startClip(soundID, leftVolume, rightVolume, loop, rate);
  }

  private int startClip(int soundId, float left, float right, int loop, float rate) {
    HostAudioDecoder.DecodedPcm pcm = clips.get(soundId);
    int streamId = nextStreamId.getAndIncrement();
    if (pcm == null) return streamId;
    HostAudio.Track track =
        HostAudio.get()
            .openTrack(
                "SoundPool#" + soundId,
                pcm.sampleRate(),
                pcm.channels(),
                HostAudio.ENCODING_PCM_16BIT,
                pcm.sampleRate() / 4);
    track.setGain(left, right);
    if (rate > 0f) track.setPlaybackSpeed(rate);
    track.play();
    activeStreams.put(streamId, track);
    Thread t =
        new Thread(
            () -> {
              try {
                int remainingLoops = loop;
                byte[] data = pcm.pcm16();
                while (!track.isReleased()) {
                  track.writeBytes(data, 0, data.length, true);
                  if (remainingLoops == 0) break;
                  if (remainingLoops > 0) remainingLoops--;
                }
                while (!track.isReleased() && track.framesPlayed() < track.framesWritten()) {
                  try {
                    Thread.sleep(10);
                  } catch (InterruptedException e) {
                    break;
                  }
                }
              } finally {
                activeStreams.remove(streamId, track);
                track.release();
              }
            },
            "host-soundpool-" + streamId);
    t.setDaemon(true);
    t.start();
    return streamId;
  }

  @Implementation
  protected void stop(int streamID) {
    HostAudio.Track track = activeStreams.remove(streamID);
    if (track != null) track.release();
  }

  @Implementation
  protected void pause(int streamID) {
    HostAudio.Track track = activeStreams.get(streamID);
    if (track != null) track.pause();
  }

  @Implementation
  protected void resume(int streamID) {
    HostAudio.Track track = activeStreams.get(streamID);
    if (track != null) track.play();
  }

  @Implementation
  protected void setVolume(int streamID, float leftVolume, float rightVolume) {
    HostAudio.Track track = activeStreams.get(streamID);
    if (track != null) track.setGain(leftVolume, rightVolume);
  }

  @Implementation
  protected void autoPause() {
    for (HostAudio.Track track : activeStreams.values()) track.pause();
  }

  @Implementation
  protected void autoResume() {
    for (HostAudio.Track track : activeStreams.values()) track.play();
  }

  @Implementation
  protected boolean unload(int soundID) {
    return clips.remove(soundID) != null;
  }

  @Implementation
  protected void release() {
    for (HostAudio.Track track : activeStreams.values()) track.release();
    activeStreams.clear();
    clips.clear();
  }
}
