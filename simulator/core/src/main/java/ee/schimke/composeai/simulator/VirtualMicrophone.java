package ee.schimke.composeai.simulator;

import android.media.AudioFormat;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.media.HostAudioDecoder;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import java.util.Map;
import org.json.JSONObject;

/**
 * The phone's microphone: what it hears is a timeline of 48 kHz mono samples, in real time. It is
 * silence, or a tone, or an audio file the {@code microphone} command gives (from its start then,
 * looping by default), or a live feed: the person's own microphone in the browser or the desktop
 * app, or an agent's samples. Each {@code AudioRecord} ({@link
 * ee.schimke.composeai.simulator.shadows.SimulatorShadowAudioRecord}) and {@code MediaRecorder}
 * ({@link ee.schimke.composeai.simulator.shadows.SimulatorShadowMediaRecorder}) reads it through a
 * {@link Reader} at its own rate and format, a blocking read waiting as a device's does for the
 * samples to be heard.
 */
public final class VirtualMicrophone {

  private VirtualMicrophone() {}

  /** The timeline's sample rate. */
  public static final int RATE = 48_000;

  private static final long EPOCH = System.nanoTime();

  /** A live feed's buffer: ten seconds. */
  private static final int RING = RATE * 10;

  /** How far a live feed may fall behind before what it missed is silence. */
  private static final int LIVE_SLACK = RATE / 2;

  /** How long the microphone stays idle before that is a {@code closed} event. */
  private static final long CLOSE_DELAY_MS = 1_000;

  private static short[] clip;
  private static long clipStart;
  private static boolean clipLoop = true;
  private static double toneHz;
  private static String sourceName = "silence";

  private static final short[] ring = new short[RING];

  /** The live feed's next sample's place on the timeline; -1 when it is not live. */
  private static long liveHead = -1;

  /** The source the live feed replaced: [clip, clipStart, clipLoop, toneHz, sourceName]. */
  private static Object[] beforeLive;

  private static long liveSamples;

  /** What is recording, for the events: each {@code AudioRecord} or {@code MediaRecorder}. */
  private static final Map<Object, Boolean> USERS = new IdentityHashMap<>();

  private static boolean announced;
  private static Protocol protocol;

  /** The control channel the {@code microphone} events go to. */
  static void install(Protocol channel) {
    protocol = channel;
  }

  /** Now, as a place on the timeline. */
  static long now() {
    return (System.nanoTime() - EPOCH) * RATE / 1_000_000_000L;
  }

  /** How far the timeline can be read: now, or for a live feed what it has sent. */
  static synchronized long available() {
    if (liveHead < 0) return now();
    return Math.max(liveHead, now() - LIVE_SLACK);
  }

  /** The sample at [i] on the timeline. */
  private static short sample(long i) {
    if (liveHead >= 0) {
      return i < liveHead && i >= liveHead - RING ? ring[(int) (i % RING)] : 0;
    }
    if (clip != null && clip.length > 0) {
      long at = i - clipStart;
      if (at < 0) return 0;
      if (clipLoop) return clip[(int) (at % clip.length)];
      return at < clip.length ? clip[(int) at] : 0;
    }
    if (toneHz > 0) {
      return (short) (Math.sin(2 * Math.PI * toneHz * i / RATE) * 0.5 * Short.MAX_VALUE);
    }
    return 0;
  }

  /** [count] samples from [from] on, into [out]. */
  static synchronized void read(long from, short[] out, int count) {
    for (int k = 0; k < count; k++) out[k] = sample(from + k);
  }

  /** A live feed's next samples (16-bit, [rate] Hz, mono), heard from now on. */
  static synchronized void live(short[] samples, int rate) {
    long now = now();
    if (liveHead < 0) {
      beforeLive = new Object[] {clip, clipStart, clipLoop, toneHz, sourceName};
      clip = null;
      toneHz = 0;
      sourceName = "live";
      liveHead = now;
    }
    // Fallen behind: what it missed is silence, not ten seconds ago.
    if (liveHead < now - LIVE_SLACK) {
      long from = Math.max(liveHead, now - LIVE_SLACK - RING);
      for (long i = from; i < now - LIVE_SLACK; i++) ring[(int) (i % RING)] = 0;
      liveHead = now - LIVE_SLACK;
    }
    short[] resampled = resample(samples, rate, RATE);
    for (short s : resampled) ring[(int) (liveHead++ % RING)] = s;
    liveSamples += resampled.length;
  }

  /** The live feed stopped: back to the source before it. */
  static synchronized void endLive() {
    if (liveHead < 0) return;
    liveHead = -1;
    clip = (short[]) beforeLive[0];
    clipStart = (long) beforeLive[1];
    clipLoop = (boolean) beforeLive[2];
    toneHz = (double) beforeLive[3];
    sourceName = (String) beforeLive[4];
    beforeLive = null;
  }

  /**
   * The {@code microphone} command: {@code audio} (a file, from its start now; {@code null} or
   * empty for silence) looping unless {@code loop} is false, or a {@code tone} in Hz; a live feed's
   * {@code samples} (16-bit little-endian mono at {@code rate}, 48 000 by default), until {@code
   * live} false goes back to the source before it.
   */
  public static JSONObject command(JSONObject c) throws Exception {
    if (c.has("samples")) {
      byte[] bytes = AdvertisingData.bytes(c.get("samples"));
      int rate = c.optInt("rate", RATE);
      if (rate < 8_000 || rate > 192_000) throw new IllegalArgumentException("rate is 8000 to 192000");
      short[] samples = new short[bytes.length / 2];
      ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);
      live(samples, rate);
      // A feed sends samples each time: it needs no reply but this.
      if (!c.has("audio") && !c.has("tone") && !c.has("live")) {
        return new JSONObject().put("source", "live").put("inUse", inUse());
      }
    }
    if (c.has("live") && !c.getBoolean("live")) endLive();
    if (c.has("audio")) {
      String path = c.isNull("audio") ? null : c.getString("audio");
      short[] decoded = null;
      if (path != null && !path.isEmpty()) {
        HostAudioDecoder.DecodedPcm pcm =
            HostAudioDecoder.decodeFile(new File(path), 64 * 1024 * 1024);
        if (pcm == null) throw new IllegalArgumentException("not audio this host can decode: " + path);
        decoded = mono(pcm);
      }
      synchronized (VirtualMicrophone.class) {
        liveHead = -1;
        beforeLive = null;
        clip = decoded;
        clipStart = now();
        clipLoop = c.optBoolean("loop", true);
        toneHz = 0;
        sourceName = decoded == null ? "silence" : path;
      }
    }
    if (c.has("tone")) {
      double hz = c.getDouble("tone");
      if (hz < 0 || hz > RATE / 2.0) throw new IllegalArgumentException("tone is 0 to 24000 Hz");
      synchronized (VirtualMicrophone.class) {
        liveHead = -1;
        beforeLive = null;
        clip = null;
        toneHz = hz;
        sourceName = hz > 0 ? "tone" : "silence";
      }
    }
    JSONObject reply = new JSONObject();
    synchronized (VirtualMicrophone.class) {
      reply.put("source", sourceName);
      if (toneHz > 0) reply.put("tone", toneHz);
      if (clip != null) {
        reply.put("durationMs", clip.length * 1000L / RATE).put("loop", clipLoop);
      }
      if (liveHead >= 0) {
        reply.put("liveMs", liveSamples * 1000L / RATE);
        reply.put("bufferedMs", Math.max(0, liveHead - now()) * 1000L / RATE);
      }
    }
    reply.put("inUse", inUse());
    synchronized (USERS) {
      reply.put("recording", USERS.size());
    }
    return reply;
  }

  /** [pcm] as one channel at {@link #RATE}. */
  private static short[] mono(HostAudioDecoder.DecodedPcm pcm) {
    int channels = Math.max(1, pcm.channels());
    ByteBuffer buf = ByteBuffer.wrap(pcm.pcm16()).order(ByteOrder.LITTLE_ENDIAN);
    int frames = pcm.pcm16().length / (2 * channels);
    short[] mono = new short[frames];
    for (int f = 0; f < frames; f++) {
      int sum = 0;
      for (int ch = 0; ch < channels; ch++) sum += buf.getShort((f * channels + ch) * 2);
      mono[f] = (short) (sum / channels);
    }
    return resample(mono, pcm.sampleRate(), RATE);
  }

  /** [in] at [from] Hz, linearly resampled to [to] Hz. */
  static short[] resample(short[] in, int from, int to) {
    if (from == to || in.length == 0) return in;
    int n = (int) ((long) in.length * to / from);
    short[] out = new short[n];
    for (int i = 0; i < n; i++) {
      double at = (double) i * from / to;
      int a = (int) at;
      int b = Math.min(a + 1, in.length - 1);
      double t = at - a;
      out[i] = (short) Math.round(in[a] * (1 - t) + in[b] * t);
    }
    return out;
  }

  // Who is listening.

  /**
   * [user] started ([on]) or stopped recording. The first to start is a {@code microphone} event
   * ({@code state} {@code open}), and all of them stopping, for a second, one with {@code state}
   * {@code closed}: a host that can give the person's own microphone asks them then.
   */
  public static void recording(Object user, boolean on) {
    boolean idle;
    synchronized (USERS) {
      if (on) USERS.put(user, true);
      else if (USERS.remove(user) == null) return;
      idle = USERS.isEmpty();
    }
    if (on) {
      announce(true);
    } else if (idle) {
      new Handler(Looper.getMainLooper())
          .postDelayed(
              () -> {
                if (!inUse()) announce(false);
              },
              CLOSE_DELAY_MS);
    }
  }

  static boolean inUse() {
    synchronized (USERS) {
      return !USERS.isEmpty();
    }
  }

  private static void announce(boolean open) {
    synchronized (USERS) {
      if (announced == open) return;
      announced = open;
    }
    Protocol channel = protocol;
    if (channel == null) return;
    try {
      channel.event("microphone", new JSONObject().put("state", open ? "open" : "closed"));
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  // Reading.

  /**
   * One recorder's place on the timeline, read at [rate] Hz into [channels] channels of [encoding]
   * ({@code ENCODING_PCM_16BIT}, {@code _8BIT} or {@code _FLOAT}).
   */
  public static final class Reader {
    private final int rate;
    private final int channels;
    private final int encoding;
    private double position;
    private volatile boolean closed;
    private int peak;

    public Reader(int rate, int channels, int encoding) {
      this.rate = rate > 0 ? rate : RATE;
      this.channels = Math.max(1, channels);
      this.encoding = encoding == AudioFormat.ENCODING_DEFAULT ? AudioFormat.ENCODING_PCM_16BIT : encoding;
      // A device's input is a little behind: 20 ms.
      position = available() - RATE / 50.0;
    }

    public int bytesPerFrame() {
      int sample =
          switch (encoding) {
            case AudioFormat.ENCODING_PCM_8BIT -> 1;
            case AudioFormat.ENCODING_PCM_FLOAT -> 4;
            default -> 2;
          };
      return sample * channels;
    }

    /** No more reads: one waiting returns what it has. */
    public void close() {
      closed = true;
    }

    /** The loudest sample read since the last call, 0 to 32767. */
    public synchronized int takePeak() {
      int p = peak;
      peak = 0;
      return p;
    }

    /**
     * Up to [frames] frames, waiting until they are heard when [blocking], as 16-bit mono at the
     * reader's rate; null after {@link #close}.
     */
    public short[] next(int frames, boolean blocking) {
      double step = (double) RATE / rate;
      // Not read for a while (the app stopped pulling): a device drops what overflowed.
      long behind = available() - (long) position;
      if (behind > RATE * 2L) position = available() - RATE / 2.0;
      while (true) {
        if (closed) return null;
        long ready = available() - (long) Math.ceil(position);
        int can = (int) Math.max(0, Math.floor(ready / step));
        if (can >= frames || (!blocking && can >= 0)) {
          int n = Math.min(frames, can);
          return take(n, step);
        }
        try {
          Thread.sleep(Math.max(1, (long) ((frames - can) * 1000.0 / rate / 2)));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return take(Math.max(0, can), step);
        }
      }
    }

    private short[] take(int n, double step) {
      long from = (long) Math.floor(position);
      int span = (int) Math.ceil(n * step) + 2;
      short[] source = new short[span];
      read(from, source, span);
      short[] out = new short[n];
      int loudest = 0;
      for (int i = 0; i < n; i++) {
        double at = position + i * step - from;
        int a = (int) at;
        double t = at - a;
        out[i] = (short) Math.round(source[a] * (1 - t) + source[Math.min(a + 1, span - 1)] * t);
        loudest = Math.max(loudest, Math.abs((int) out[i]));
      }
      position += n * step;
      synchronized (this) {
        peak = Math.max(peak, Math.min(loudest, Short.MAX_VALUE));
      }
      return out;
    }

    /** Up to [bytes] bytes of whole frames in the reader's format into [out] at [offset]. */
    public int readBytes(byte[] out, int offset, int bytes, boolean blocking) {
      short[] mono = next(bytes / bytesPerFrame(), blocking);
      if (mono == null) return 0;
      ByteBuffer buf = ByteBuffer.wrap(out, offset, bytes).order(ByteOrder.LITTLE_ENDIAN);
      for (short s : mono) {
        for (int ch = 0; ch < channels; ch++) {
          switch (encoding) {
            case AudioFormat.ENCODING_PCM_8BIT -> buf.put((byte) ((s >> 8) + 128));
            case AudioFormat.ENCODING_PCM_FLOAT -> buf.putFloat(s / 32768f);
            default -> buf.putShort(s);
          }
        }
      }
      return mono.length * bytesPerFrame();
    }

    /** Up to [count] 16-bit samples (whole frames) into [out] at [offset]. */
    public int readShorts(short[] out, int offset, int count, boolean blocking) {
      short[] mono = next(count / channels, blocking);
      if (mono == null) return 0;
      int k = offset;
      for (short s : mono) for (int ch = 0; ch < channels; ch++) out[k++] = s;
      return mono.length * channels;
    }

    /** Up to [count] float samples (whole frames) into [out] at [offset]. */
    public int readFloats(float[] out, int offset, int count, boolean blocking) {
      short[] mono = next(count / channels, blocking);
      if (mono == null) return 0;
      int k = offset;
      for (short s : mono) for (int ch = 0; ch < channels; ch++) out[k++] = s / 32768f;
      return mono.length * channels;
    }
  }

  /** For tests: the source's name. */
  static synchronized String source() {
    return sourceName;
  }
}
