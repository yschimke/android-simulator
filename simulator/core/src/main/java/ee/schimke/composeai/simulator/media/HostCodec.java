package ee.schimke.composeai.simulator.media;

import android.media.MediaCodec;
import android.media.MediaFormat;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/**
 * One {@code MediaCodec} the simulator serves from the host's {@code ffmpeg} ({@link
 * HostCodecs}), in both synchronous and asynchronous ({@code setCallback}) modes: input buffers
 * are written to an {@code ffmpeg} process as they are queued, and what it produces comes back as
 * output buffers, as many and as late as the codec makes them.
 *
 * <p>For raw-frame codecs whose {@code MediaCodec} input carries container-stripped access units
 * (AAC, FLAC, Opus, Vorbis), this class adds the minimal framing {@code ffmpeg} expects (ADTS
 * headers for AAC, FLAC STREAMINFO header, or Ogg pages for Opus/Vorbis).
 *
 * <p>Timestamps follow the audio: output {@code n} is at the first input's time plus the samples
 * produced before it.
 */
public class HostCodec {

  static final int BUFFER_COUNT = 8;

  /**
   * Cap on unread output packets before async {@code onInputBufferAvailable} applies backpressure.
   * Prevents fast producers (ExoPlayer pre-buffering) from decoding an entire file ahead into RAM
   * or saturating the ffmpeg pipe while {@code AudioTrack} drains at 1x real time.
   */
  static final int MAX_READY_PACKETS = 16;

  /** Callback sink for asynchronous {@code MediaCodec.setCallback} mode. */
  public interface AsyncSink {
    void onInputBufferAvailable(int index);

    void onOutputFormatChanged(MediaFormat format);

    void onOutputBufferAvailable(int index, MediaCodec.BufferInfo info);
  }

  /** A produced buffer, with its {@code MediaCodec.BUFFER_FLAG_*}. */
  record Packet(byte[] bytes, long timeUs, int flags) {
    static Packet endOfStream(long timeUs) {
      return new Packet(new byte[0], timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
    }
  }

  public final HostCodecs.Kind kind;
  private final String ffmpeg;

  private ByteBuffer[] inputs;
  private ByteBuffer[] outputs;
  private final BlockingDeque<Integer> freeInputs = new LinkedBlockingDeque<>();
  private final BlockingDeque<Integer> heldAsyncInputs = new LinkedBlockingDeque<>();
  private final BlockingDeque<Integer> freeOutputs = new LinkedBlockingDeque<>();
  private final BlockingDeque<Packet> ready = new LinkedBlockingDeque<>();

  /**
   * Serializes writes to ffmpeg's stdin outside {@code synchronized (this)} so {@link #emit} on
   * the stdout reader thread can never deadlock against a blocked stdin pipe write.
   */
  private final Object stdinLock = new Object();

  MediaFormat inputFormat;
  volatile MediaFormat outputFormat;
  boolean formatReported;
  private int sampleRate;
  private int channels;
  private int bitrate;
  private boolean inputIsAdts;
  private byte[] csd0;
  private byte[] csd1;

  volatile AsyncSink asyncSink;
  private Process process;
  private OutputStream stdin;
  private Thread reader;
  private volatile long baseTimeUs = -1;
  private volatile long producedSamples;
  private boolean inputEnded;

  /** Ogg page state for Opus / Vorbis decoding (guarded by {@link #stdinLock}). */
  private int oggSequence;
  private long oggGranule;

  /** Which process's output {@code ready} holds: a flushed process's late output is dropped. */
  volatile int generation;

  HostCodec(HostCodecs.Kind kind, String ffmpeg) {
    this.kind = kind;
    this.ffmpeg = ffmpeg;
  }

  /** How much output nobody has taken yet. */
  synchronized int backlog() {
    return ready.size();
  }

  public synchronized void setAsyncSink(AsyncSink sink) {
    this.asyncSink = sink;
  }

  public boolean isAsync() {
    return asyncSink != null;
  }

  public synchronized void configure(MediaFormat format) {
    inputFormat = format;
    // A new session (stop, configure, start) reports its format again, as a device's codec does.
    formatReported = false;
    sampleRate =
        format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
            ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            : 44_100;
    channels =
        format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
            ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            : 2;
    bitrate =
        format.containsKey(MediaFormat.KEY_BIT_RATE)
            ? format.getInteger(MediaFormat.KEY_BIT_RATE)
            : 128_000;
    inputIsAdts =
        format.containsKey(MediaFormat.KEY_IS_ADTS)
            && format.getInteger(MediaFormat.KEY_IS_ADTS) != 0;
    csd0 = readCsd(format, "csd-0");
    csd1 = readCsd(format, "csd-1");

    int frameBytes = 2 * channels;
    int inputSize;
    int outputSize;
    if (kind.encoder) {
      inputSize = 4096 * frameBytes;
      outputSize = 8192;
      outputFormat = MediaFormat.createAudioFormat(kind.mime, sampleRate, channels);
      outputFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
      outputFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, 2);
      outputFormat.setByteBuffer(
          "csd-0", ByteBuffer.wrap(HostCodecs.aacLcConfig(sampleRate, channels)));
    } else {
      inputSize =
          format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
              ? Math.max(16_384, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
              : 32_768;
      outputSize = 4608 * frameBytes;
      outputFormat =
          MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, sampleRate, channels);
      outputFormat.setInteger(MediaFormat.KEY_PCM_ENCODING, 2); // AudioFormat.ENCODING_PCM_16BIT
    }
    allocate(inputSize, outputSize);
  }

  /** The codec's buffers: an output buffer grows when it is given more than its size. */
  final void allocate(int inputSize, int outputSize) {
    inputs = new ByteBuffer[BUFFER_COUNT];
    outputs = new ByteBuffer[BUFFER_COUNT];
    for (int i = 0; i < BUFFER_COUNT; i++) {
      inputs[i] = ByteBuffer.allocateDirect(inputSize).order(ByteOrder.LITTLE_ENDIAN);
      outputs[i] = ByteBuffer.allocateDirect(outputSize).order(ByteOrder.LITTLE_ENDIAN);
    }
  }

  private static byte[] readCsd(MediaFormat format, String key) {
    if (!format.containsKey(key)) return null;
    ByteBuffer bb = format.getByteBuffer(key);
    if (bb == null) return null;
    ByteBuffer dup = bb.duplicate();
    byte[] bytes = new byte[dup.remaining()];
    dup.get(bytes);
    return bytes;
  }

  public MediaFormat inputFormat() {
    return inputFormat;
  }

  public MediaFormat outputFormat() {
    return outputFormat;
  }

  public void start() {
    int gen;
    AsyncSink sink;
    MediaFormat outFmt;
    synchronized (this) {
      stopProcess();
      generation++;
      gen = generation;
      freeInputs.clear();
      heldAsyncInputs.clear();
      freeOutputs.clear();
      ready.clear();
      for (int i = 0; i < BUFFER_COUNT; i++) {
        inputs[i].clear();
        outputs[i].clear();
        freeInputs.add(i);
        freeOutputs.add(i);
      }
      baseTimeUs = -1;
      producedSamples = 0;
      inputEnded = false;
      oggSequence = 0;
      oggGranule = 0;
      startFfmpegLocked(gen);
      sink = asyncSink;
      outFmt = outputFormat;
      if (sink != null) {
        formatReported = true;
      }
    }
    if (sink != null && takesInputBuffers()) {
      sink.onOutputFormatChanged(outFmt);
      for (int i = 0; i < BUFFER_COUNT; i++) {
        Integer idx = takeFreeInput(gen);
        if (idx != null) sink.onInputBufferAvailable(idx);
      }
    }
  }

  /** Whether the app queues this codec's input, rather than drawing it on a surface. */
  boolean takesInputBuffers() {
    return true;
  }

  /** The {@code ffmpeg} arguments that turn stdin into stdout. */
  List<String> arguments() {
    List<String> command = new ArrayList<>();
    if (kind.encoder) {
      command.addAll(
          List.of(
              "-f", "s16le", "-ar", "" + sampleRate, "-ac", "" + channels, "-i", "pipe:0",
              "-c:a", "aac", "-b:a", "" + bitrate, "-f", "adts", "pipe:1"));
    } else {
      command.addAll(
          List.of(
              "-fflags", "+nobuffer",
              "-flags", "low_delay",
              "-probesize", kind == HostCodecs.Kind.OPUS_DECODER || kind == HostCodecs.Kind.VORBIS_DECODER ? "4096" : "32",
              "-analyzeduration", "0",
              "-f", kind.ffmpegFormat,
              "-i", "pipe:0",
              "-f", "s16le",
              "-ar", "" + sampleRate,
              "-ac", "" + channels,
              "-flush_packets", "1",
              "pipe:1"));
    }
    return command;
  }

  /** Passes on what {@code ffmpeg} writes, to its end, with {@link #emit}. */
  void read(InputStream stdout, int gen) throws IOException {
    if (kind.encoder) readAdts(stdout, gen);
    else readPcm(stdout, gen);
  }

  /** {@code ffmpeg} runs, and takes its input from {@code stdin}. */
  void started(OutputStream stdin, int gen) {}

  private void startFfmpegLocked(int gen) {
    List<String> command = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-loglevel", "error"));
    command.addAll(arguments());
    try {
      ProcessBuilder builder =
          new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT);
      // A host binary, on the host's loader: the simulator JVM's library path (a Nix store JDK's,
      // the host natives') would load another libc's libraries into it, and ffmpeg dies at start.
      builder.environment().remove("LD_LIBRARY_PATH");
      builder.environment().remove("DYLD_LIBRARY_PATH");
      process = builder.start();
    } catch (IOException e) {
      throw new IllegalStateException("cannot start " + ffmpeg + ": " + e.getMessage(), e);
    }
    stdin = process.getOutputStream();
    try {
      writeStreamHeaderLocked();
    } catch (IOException e) {
      System.err.println("host codec " + kind.name + " header write failed: " + e);
    }
    InputStream stdout = process.getInputStream();
    Process running = process;
    reader =
        new Thread(
            () -> {
              try {
                read(stdout, gen);
              } catch (IOException e) {
                if (running.isAlive() && gen == generation) {
                  System.err.println("host codec " + kind.name + ": " + e);
                }
              } finally {
                emit(gen, Packet.endOfStream(lastTimeUs()));
              }
            },
            "host-codec " + kind.name);
    reader.setDaemon(true);
    // Before its output is read, which goes by what this sets up.
    started(stdin, gen);
    reader.start();
  }

  private void writeStreamHeaderLocked() throws IOException {
    if (kind == HostCodecs.Kind.FLAC_DECODER && csd0 != null && csd0.length > 0) {
      stdin.write(csd0);
      stdin.flush();
    } else if (kind == HostCodecs.Kind.OPUS_DECODER) {
      byte[] head = csd0 != null && csd0.length >= 19 ? csd0 : buildOpusHead(sampleRate, channels);
      writeOggPage(stdin, head, 0x02, 0, oggSequence++);
      writeOggPage(stdin, buildOpusTags(), 0x00, 0, oggSequence++);
      stdin.flush();
    } else if (kind == HostCodecs.Kind.VORBIS_DECODER && csd0 != null && csd1 != null) {
      writeOggPage(stdin, csd0, 0x02, 0, oggSequence++);
      writeOggPage(stdin, buildVorbisComment(), 0x00, 0, oggSequence++);
      writeOggPage(stdin, csd1, 0x00, 0, oggSequence++);
      stdin.flush();
    }
  }

  private synchronized Integer takeFreeInput(int gen) {
    if (gen != generation) return null;
    return freeInputs.poll();
  }

  final void emit(int from, Packet packet) {
    AsyncSink sink;
    Integer asyncIndex = null;
    MediaCodec.BufferInfo asyncInfo = null;
    synchronized (this) {
      if (from != generation) return;
      sink = asyncSink;
      if (sink != null) {
        Integer idx = freeOutputs.poll();
        if (idx != null) {
          asyncIndex = idx;
          asyncInfo = populateOutputLocked(idx, packet);
        } else {
          ready.add(packet);
        }
      } else {
        ready.add(packet);
      }
    }
    if (sink != null && asyncIndex != null) {
      sink.onOutputBufferAvailable(asyncIndex, asyncInfo);
    }
  }

  private MediaCodec.BufferInfo populateOutputLocked(int index, Packet packet) {
    ByteBuffer out = outputs[index];
    if (out.capacity() < packet.bytes.length) {
      out = ByteBuffer.allocateDirect(packet.bytes.length).order(ByteOrder.LITTLE_ENDIAN);
      outputs[index] = out;
    }
    out.clear();
    out.put(packet.bytes);
    out.flip();
    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    info.set(0, packet.bytes.length, packet.timeUs, packet.flags);
    return info;
  }

  long lastTimeUs() {
    return timeOf(producedSamples);
  }

  private long timeOf(long samples) {
    long base = Math.max(0, baseTimeUs);
    return base + samples * 1_000_000L / sampleRate;
  }

  /** ADTS frames from ffmpeg's AAC encoder, each passed on without its header. */
  private void readAdts(InputStream in, int gen) throws IOException {
    byte[] header = new byte[7];
    while (readFully(in, header, 0, 7)) {
      if ((header[0] & 0xff) != 0xff || (header[1] & 0xf0) != 0xf0) {
        throw new IOException("lost ADTS sync");
      }
      boolean crc = (header[1] & 1) == 0;
      int frameLength =
          ((header[3] & 0x3) << 11) | ((header[4] & 0xff) << 3) | ((header[5] & 0xe0) >>> 5);
      int headerLength = crc ? 9 : 7;
      if (crc && !readFully(in, new byte[2], 0, 2)) break;
      byte[] payload = new byte[frameLength - headerLength];
      if (!readFully(in, payload, 0, payload.length)) break;
      emit(
          gen, new Packet(payload, timeOf(producedSamples), MediaCodec.BUFFER_FLAG_KEY_FRAME));
      producedSamples += 1024;
    }
  }

  /** PCM from ffmpeg's decoder, in output-buffer-sized chunks of whole frames. */
  private void readPcm(InputStream in, int gen) throws IOException {
    int frameBytes = 2 * channels;
    int chunk = outputs[0].capacity() / frameBytes * frameBytes;
    byte[] buffer = new byte[chunk];
    int filled = 0;
    while (true) {
      int n = in.read(buffer, filled, chunk - filled);
      if (n < 0) break;
      filled += n;
      // Pass on what has arrived once it is whole frames, without waiting for a full chunk.
      int whole = filled / frameBytes * frameBytes;
      if (whole > 0 && (filled == chunk || in.available() == 0)) {
        byte[] out = Arrays.copyOf(buffer, whole);
        emit(gen, new Packet(out, timeOf(producedSamples), 0));
        producedSamples += whole / frameBytes;
        System.arraycopy(buffer, whole, buffer, 0, filled - whole);
        filled -= whole;
      }
    }
  }

  static boolean readFully(InputStream in, byte[] b, int off, int len) throws IOException {
    int at = 0;
    while (at < len) {
      int n = in.read(b, off + at, len - at);
      if (n < 0) return false;
      at += n;
    }
    return true;
  }

  public int dequeueInputBuffer(long timeoutUs) {
    if (inputEnded) return MediaCodec.INFO_TRY_AGAIN_LATER;
    Integer index = poll(freeInputs, timeoutUs);
    return index == null ? MediaCodec.INFO_TRY_AGAIN_LATER : index;
  }

  public void queueInputBuffer(int index, int offset, int size, long timeUs, int flags) {
    AsyncSink sink;
    int gen;
    byte[] bytes = null;
    byte[] csd0Snap;
    int sr;
    int ch;
    boolean isAdts;
    OutputStream out;
    Process proc;
    boolean shouldWrite;
    boolean shouldClose;
    boolean eos = (flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
    boolean config = (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
    synchronized (this) {
      if (index < 0
          || index >= BUFFER_COUNT
          || freeInputs.contains(index)
          || heldAsyncInputs.contains(index)) {
        throw new IllegalStateException("Input buffer not owned by client: " + index);
      }
      gen = generation;
      sink = asyncSink;
      if (baseTimeUs < 0 && !config) baseTimeUs = timeUs;
      if (size > 0) {
        bytes = new byte[size];
        ByteBuffer buffer = inputs[index].duplicate();
        buffer.limit(offset + size).position(offset);
        buffer.get(bytes);
      }
      if (config && bytes != null) {
        if (csd0 == null) csd0 = bytes;
        else if (csd1 == null) csd1 = bytes;
      }
      out = stdin;
      proc = process;
      csd0Snap = csd0;
      sr = sampleRate;
      ch = channels;
      isAdts = inputIsAdts;
      shouldWrite = !config && bytes != null && out != null && !inputEnded;
      shouldClose = eos && !inputEnded;
      if (shouldClose) {
        inputEnded = true;
      }
      inputs[index].clear();
    }

    if (shouldWrite || shouldClose) {
      synchronized (stdinLock) {
        if (gen == generation) {
          if (shouldWrite) {
            try {
              writeInputFrame(out, bytes, csd0Snap, sr, ch, isAdts);
              out.flush();
            } catch (IOException e) {
              if (gen == generation && proc != null && proc.isAlive()) {
                throw new IllegalStateException(
                    "host codec " + kind.name + " stopped taking input: " + e, e);
              }
            }
          }
          if (shouldClose && out != null) {
            try {
              out.close();
            } catch (IOException ignored) {
            }
          }
        }
      }
    }

    boolean dispatchInput = false;
    synchronized (this) {
      if (gen == generation) {
        if (sink == null || inputEnded) {
          freeInputs.add(index);
        } else if (ready.size() >= MAX_READY_PACKETS) {
          heldAsyncInputs.add(index);
        } else {
          dispatchInput = true;
        }
      }
    }
    if (dispatchInput && gen == generation) {
      sink.onInputBufferAvailable(index);
    }
  }

  private void writeInputFrame(
      OutputStream out, byte[] bytes, byte[] csd0Snap, int sr, int ch, boolean isAdts)
      throws IOException {
    if (kind == HostCodecs.Kind.AAC_DECODER) {
      if (!isAdts && !isAdtsFrame(bytes)) {
        out.write(adtsHeader(bytes.length, csd0Snap, sr, ch));
      }
      out.write(bytes);
    } else if (kind == HostCodecs.Kind.OPUS_DECODER) {
      oggGranule += 960; // 20 ms default at 48 kHz; ffmpeg reads actual TOC duration
      writeOggPage(out, bytes, 0x00, oggGranule, oggSequence++);
    } else if (kind == HostCodecs.Kind.VORBIS_DECODER) {
      oggGranule += 1024;
      writeOggPage(out, bytes, 0x00, oggGranule, oggSequence++);
    } else {
      out.write(bytes);
    }
  }

  static boolean isAdtsFrame(byte[] b) {
    if (b.length < 7) return false;
    if ((b[0] & 0xff) != 0xff || (b[1] & 0xf6) != 0xf0) return false;
    int frameLength = ((b[3] & 0x3) << 11) | ((b[4] & 0xff) << 3) | ((b[5] & 0xe0) >>> 5);
    return frameLength == b.length;
  }

  /** Builds a 7-byte ADTS header for a raw AAC access unit. */
  static byte[] adtsHeader(int payloadLen, byte[] csd0, int sampleRate, int channels) {
    int profile = 1; // AAC-LC (objectType 2 - 1)
    int freqIdx = HostCodecs.aacFrequencyIndex(sampleRate);
    int chanCfg = channels;
    if (csd0 != null && csd0.length >= 2) {
      int b0 = csd0[0] & 0xff;
      int b1 = csd0[1] & 0xff;
      int objType = b0 >>> 3;
      // HE-AAC (5) / HE-AACv2 (29) wrap an AAC-LC core in ADTS with profile=1.
      profile = (objType == 5 || objType == 29) ? 1 : Math.max(0, Math.min(3, objType - 1));
      int csdFreq = ((b0 & 0x07) << 1) | ((b1 & 0x80) >>> 7);
      if (csdFreq < 13) freqIdx = csdFreq;
      int csdCh = (b1 & 0x78) >>> 3;
      if (csdCh > 0 && csdCh <= 7) chanCfg = csdCh;
    }
    int frameLen = payloadLen + 7;
    return new byte[] {
      (byte) 0xff,
      (byte) 0xf1,
      (byte) (((profile & 0x3) << 6) | ((freqIdx & 0xf) << 2) | ((chanCfg & 0x4) >>> 2)),
      (byte) (((chanCfg & 0x3) << 6) | ((frameLen >>> 11) & 0x3)),
      (byte) ((frameLen >>> 3) & 0xff),
      (byte) (((frameLen & 0x7) << 5) | 0x1f),
      (byte) 0xfc,
    };
  }

  /** Whether {@link #outputFormat} is all there, waiting up to [timeoutUs] for it. */
  boolean formatKnown(long timeoutUs) {
    return true;
  }

  public int dequeueOutputBuffer(MediaCodec.BufferInfo info, long timeoutUs) {
    if (!formatReported) {
      if (!formatKnown(timeoutUs)) return MediaCodec.INFO_TRY_AGAIN_LATER;
      formatReported = true;
      return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED;
    }
    Packet packet = poll(ready, timeoutUs);
    if (packet == null) return MediaCodec.INFO_TRY_AGAIN_LATER;
    Integer index = freeOutputs.poll();
    if (index == null) {
      ready.addFirst(packet);
      return MediaCodec.INFO_TRY_AGAIN_LATER;
    }
    MediaCodec.BufferInfo filled = populateOutputLocked(index, packet);
    info.set(filled.offset, filled.size, filled.presentationTimeUs, filled.flags);
    return index;
  }

  public void releaseOutputBuffer(int index) {
    AsyncSink sink;
    MediaCodec.BufferInfo nextInfo = null;
    List<Integer> wakeInputs = null;
    int gen;
    synchronized (this) {
      if (index < 0 || index >= BUFFER_COUNT || freeOutputs.contains(index)) {
        throw new IllegalStateException("Output buffer not owned by client: " + index);
      }
      outputs[index].clear();
      gen = generation;
      sink = asyncSink;
      if (sink != null) {
        Packet next = ready.poll();
        if (next != null) {
          nextInfo = populateOutputLocked(index, next);
        } else {
          freeOutputs.add(index);
        }
        if (!inputEnded && ready.size() < MAX_READY_PACKETS && !heldAsyncInputs.isEmpty()) {
          wakeInputs = new ArrayList<>(heldAsyncInputs.size());
          Integer inIdx;
          while ((inIdx = heldAsyncInputs.poll()) != null) {
            wakeInputs.add(inIdx);
          }
        }
      } else {
        freeOutputs.add(index);
      }
    }
    if (sink != null && nextInfo != null && gen == generation) {
      sink.onOutputBufferAvailable(index, nextInfo);
    }
    if (sink != null && wakeInputs != null) {
      for (int inIdx : wakeInputs) {
        if (gen != generation) break;
        sink.onInputBufferAvailable(inIdx);
      }
    }
  }

  public ByteBuffer[] buffers(boolean input) {
    return input ? inputs : outputs;
  }

  public ByteBuffer buffer(boolean input, int index) {
    ByteBuffer[] all = input ? inputs : outputs;
    if (all == null || index < 0 || index >= all.length) return null;
    if (input
        ? (freeInputs.contains(index) || heldAsyncInputs.contains(index))
        : freeOutputs.contains(index)) {
      return null;
    }
    return all[index];
  }

  /**
   * Flushes queued buffers and resets the underlying {@code ffmpeg} process.
   *
   * <p>In synchronous mode the codec immediately resumes running; in asynchronous mode it enters
   * the Flushed state and waits for {@link #start()}, matching Android's {@code MediaCodec} spec.
   */
  public void flush() {
    boolean async;
    synchronized (this) {
      async = asyncSink != null;
      if (async) {
        generation++;
        stopProcess();
        freeInputs.clear();
        heldAsyncInputs.clear();
        freeOutputs.clear();
        ready.clear();
        baseTimeUs = -1;
        producedSamples = 0;
        inputEnded = false;
        oggSequence = 0;
        oggGranule = 0;
        if (inputs != null) {
          for (int i = 0; i < BUFFER_COUNT; i++) {
            inputs[i].clear();
            outputs[i].clear();
            freeInputs.add(i);
            freeOutputs.add(i);
          }
        }
      }
    }
    if (!async && process != null) start();
  }

  public synchronized void stop() {
    generation++;
    stopProcess();
    heldAsyncInputs.clear();
    ready.clear();
    inputEnded = false;
  }

  public synchronized void reset() {
    stop();
    asyncSink = null;
    formatReported = false;
    csd0 = null;
    csd1 = null;
  }

  private void stopProcess() {
    if (process == null) return;
    // Destroy the child process first so any concurrent stdin.write() unblocks immediately.
    process.destroy();
    if (stdin != null) {
      try {
        stdin.close();
      } catch (IOException ignored) {
      }
      stdin = null;
    }
    try {
      if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
    }
    process = null;
  }

  private static <T> T poll(BlockingDeque<T> queue, long timeoutUs) {
    try {
      return timeoutUs < 0 ? queue.take() : queue.poll(timeoutUs, TimeUnit.MICROSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Minimal Ogg page muxing for Opus and Vorbis raw MediaCodec packets

  private static final int[] OGG_CRC_TABLE = new int[256];

  static {
    for (int i = 0; i < 256; i++) {
      int r = i << 24;
      for (int j = 0; j < 8; j++) {
        r = (r & 0x80000000) != 0 ? (r << 1) ^ 0x04c11db7 : (r << 1);
      }
      OGG_CRC_TABLE[i] = r;
    }
  }

  private static byte[] buildOpusHead(int sampleRate, int channels) {
    ByteBuffer b = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
    b.put("OpusHead".getBytes(StandardCharsets.US_ASCII));
    b.put((byte) 1); // version
    b.put((byte) channels);
    b.putShort((short) 0); // pre-skip
    b.putInt(sampleRate);
    b.putShort((short) 0); // output gain
    b.put((byte) 0); // channel mapping family
    return b.array();
  }

  private static byte[] buildOpusTags() {
    ByteBuffer b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
    b.put("OpusTags".getBytes(StandardCharsets.US_ASCII));
    b.putInt(0); // vendor length
    b.putInt(0); // comment count
    return b.array();
  }

  private static byte[] buildVorbisComment() {
    ByteBuffer b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
    b.put((byte) 3);
    b.put("vorbis".getBytes(StandardCharsets.US_ASCII));
    b.putInt(0);
    b.putInt(0);
    b.put((byte) 1);
    return b.array();
  }

  static void writeOggPage(OutputStream out, byte[] payload, int headerType, long granule, int seq)
      throws IOException {
    int segments = payload.length / 255 + 1;
    ByteArrayOutputStream page = new ByteArrayOutputStream(27 + segments + payload.length);
    ByteBuffer header = ByteBuffer.allocate(27).order(ByteOrder.LITTLE_ENDIAN);
    header.put("OggS".getBytes(StandardCharsets.US_ASCII));
    header.put((byte) 0); // version
    header.put((byte) headerType);
    header.putLong(granule);
    header.putInt(1); // bitstream serial
    header.putInt(seq);
    header.putInt(0); // CRC placeholder
    header.put((byte) segments);
    page.write(header.array());
    int rem = payload.length;
    for (int i = 0; i < segments - 1; i++) {
      page.write(255);
      rem -= 255;
    }
    page.write(rem);
    page.write(payload);
    byte[] raw = page.toByteArray();
    int crc = oggCrc(raw);
    raw[22] = (byte) (crc & 0xff);
    raw[23] = (byte) ((crc >>> 8) & 0xff);
    raw[24] = (byte) ((crc >>> 16) & 0xff);
    raw[25] = (byte) ((crc >>> 24) & 0xff);
    out.write(raw);
  }

  private static int oggCrc(byte[] data) {
    int crc = 0;
    for (byte b : data) {
      crc = (crc << 8) ^ OGG_CRC_TABLE[((crc >>> 24) ^ (b & 0xff)) & 0xff];
    }
    return crc;
  }
}
