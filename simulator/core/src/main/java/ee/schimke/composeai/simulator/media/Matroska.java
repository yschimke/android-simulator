package ee.schimke.composeai.simulator.media;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads a Matroska or WebM file's tracks and frames for {@link MediaFiles}: each video and audio
 * track's format (as {@code MediaExtractor} reports it) and every frame's offset, size, time and
 * keyframe flag, from the clusters' {@code SimpleBlock}s and {@code BlockGroup}s, laced frames
 * included. It walks the element tree with seeks and reads only the headers, so a large file is
 * not loaded into memory. Subtitle and other tracks are left out.
 */
final class Matroska {

  // Element ids, with their length marker bits, as the specification lists them.
  static final int EBML = 0x1A45DFA3;
  private static final int SEGMENT = 0x18538067;
  private static final int INFO = 0x1549A966;
  private static final int TIMESTAMP_SCALE = 0x2AD7B1;
  private static final int DURATION = 0x4489;
  private static final int TRACKS = 0x1654AE6B;
  private static final int TRACK_ENTRY = 0xAE;
  private static final int TRACK_NUMBER = 0xD7;
  private static final int TRACK_TYPE = 0x83;
  private static final int CODEC_ID = 0x86;
  private static final int CODEC_PRIVATE = 0x63A2;
  private static final int DEFAULT_DURATION = 0x23E383;
  private static final int CONTENT_ENCODINGS = 0x6D80;
  private static final int CODEC_DELAY = 0x56AA;
  private static final int SEEK_PRE_ROLL = 0x56BB;
  private static final int VIDEO = 0xE0;
  private static final int PIXEL_WIDTH = 0xB0;
  private static final int PIXEL_HEIGHT = 0xBA;
  private static final int COLOUR = 0x55B0;
  private static final int TRANSFER_CHARACTERISTICS = 0x55BA;
  private static final int AUDIO = 0xE1;
  private static final int SAMPLING_FREQUENCY = 0xB5;
  private static final int OUTPUT_SAMPLING_FREQUENCY = 0x78B5;
  private static final int CHANNELS = 0x9F;
  private static final int BIT_DEPTH = 0x6264;
  private static final int CLUSTER = 0x1F43B675;
  private static final int CLUSTER_TIMESTAMP = 0xE7;
  private static final int SIMPLE_BLOCK = 0xA3;
  private static final int BLOCK_GROUP = 0xA0;
  private static final int BLOCK = 0xA1;
  private static final int REFERENCE_BLOCK = 0xFB;
  private static final int BLOCK_DURATION = 0x9B;

  /** The top-level elements that end a cluster of unknown size (a live recording's). */
  private static final List<Integer> LEVEL_1 =
      List.of(
          CLUSTER, 0x1C53BB6B /* Cues */, 0x1254C367 /* Tags */, 0x1941A469 /* Attachments */,
          0x1043A770 /* Chapters */, INFO, TRACKS, 0x114D9B74 /* SeekHead */);

  /** {@code MediaFormat.COLOR_TRANSFER_ST2084} and {@code COLOR_TRANSFER_HLG}. */
  private static final int COLOR_TRANSFER_ST2084 = 6;

  private static final int COLOR_TRANSFER_HLG = 7;

  private static final long UNKNOWN = -1;

  private final Reader in;
  private long timestampScaleNs = 1_000_000;
  private double durationTicks = -1;

  /** The tracks read, by track number, in file order. */
  private final Map<Long, Entry> entries = new LinkedHashMap<>();

  private static final class Entry {
    final Map<String, Object> format = new LinkedHashMap<>();
    final List<MediaFiles.Sample> samples = new ArrayList<>();
    long defaultDurationNs;
    boolean encoded;
    int nalLengthSize;
  }

  private Matroska(Reader in) {
    this.in = in;
  }

  /** The tracks of [file], or null when it is not a Matroska file or has no track this reads. */
  static List<MediaFiles.Track> read(Path file) throws IOException {
    try (Reader in = new Reader(file)) {
      return new Matroska(in).read();
    }
  }

  private List<MediaFiles.Track> read() throws IOException {
    if (readId() != EBML) return null;
    long headerSize = readSize();
    if (headerSize == UNKNOWN) return null;
    in.seek(in.position() + headerSize);
    while (in.position() < in.length()) {
      int id = readId();
      long size = readSize();
      long start = in.position();
      long end = size == UNKNOWN ? in.length() : Math.min(start + size, in.length());
      if (id == SEGMENT) {
        segment(start, end);
        break;
      }
      in.seek(end);
    }
    List<MediaFiles.Track> tracks = new ArrayList<>();
    for (Entry entry : entries.values()) {
      // Encrypted or compressed frames (ContentEncodings) are not what a decoder takes.
      if (entry.encoded || entry.format.get("mime") == null) continue;
      MediaFiles.Track track = new MediaFiles.Track();
      track.format.putAll(entry.format);
      long durationUs = durationUs();
      if (durationUs <= 0 && !entry.samples.isEmpty()) {
        durationUs = entry.samples.get(entry.samples.size() - 1).timeUs();
      }
      if (durationUs > 0) track.format.put("durationUs", durationUs);
      track.samples.addAll(entry.samples);
      track.nalLengthSize = entry.nalLengthSize;
      tracks.add(track);
    }
    return tracks.isEmpty() ? null : tracks;
  }

  private long durationUs() {
    return durationTicks < 0 ? -1 : Math.round(durationTicks * timestampScaleNs / 1000.0);
  }

  /**
   * The segment's Info, Tracks and Clusters. Matroska lets Info and Tracks follow the clusters,
   * found through the SeekHead: then the blocks read before them had no track or the wrong
   * timestamp scale, and the clusters are read again once both are known.
   */
  private void segment(long start, long end) throws IOException {
    if (segmentPass(end, true) && !entries.isEmpty()) {
      for (Entry entry : entries.values()) entry.samples.clear();
      in.seek(start);
      segmentPass(end, false);
    }
  }

  /** Reads the segment's children; true when Info or Tracks came after a cluster. */
  private boolean segmentPass(long end, boolean metadata) throws IOException {
    boolean clusterSeen = false;
    boolean metadataAfterClusters = false;
    while (in.position() < end) {
      int id = readId();
      long size = readSize();
      long start = in.position();
      if (id == CLUSTER) {
        clusterSeen = true;
        cluster(size == UNKNOWN ? end : Math.min(start + size, end), size == UNKNOWN);
        continue;
      }
      if (size == UNKNOWN) break; // only a cluster may have an unknown size here
      long elementEnd = Math.min(start + size, end);
      if (metadata && (id == INFO || id == TRACKS)) {
        metadataAfterClusters |= clusterSeen;
        if (id == INFO) info(elementEnd);
        else tracks(elementEnd);
      }
      in.seek(elementEnd);
    }
    return metadataAfterClusters;
  }

  private void info(long end) throws IOException {
    while (in.position() < end) {
      int id = readId();
      long size = readSize();
      long next = in.position() + size;
      if (id == TIMESTAMP_SCALE) timestampScaleNs = readUnsigned(size);
      else if (id == DURATION) durationTicks = readFloat(size);
      in.seek(next);
    }
  }

  private void tracks(long end) throws IOException {
    while (in.position() < end) {
      int id = readId();
      long size = readSize();
      long next = in.position() + size;
      if (id == TRACK_ENTRY) trackEntry(next);
      in.seek(next);
    }
  }

  private void trackEntry(long end) throws IOException {
    long number = -1;
    int type = 0;
    String codec = null;
    byte[] codecPrivate = null;
    long codecDelayNs = 0;
    long seekPreRollNs = 0;
    Entry entry = new Entry();
    Map<String, Object> media = new LinkedHashMap<>();
    while (in.position() < end) {
      int id = readId();
      long size = readSize();
      long next = in.position() + size;
      switch (id) {
        case TRACK_NUMBER -> number = readUnsigned(size);
        case TRACK_TYPE -> type = (int) readUnsigned(size);
        case CODEC_ID -> codec = readString(size);
        case CODEC_PRIVATE -> codecPrivate = in.bytes((int) size);
        case DEFAULT_DURATION -> entry.defaultDurationNs = readUnsigned(size);
        case CONTENT_ENCODINGS -> entry.encoded = true;
        case CODEC_DELAY -> codecDelayNs = readUnsigned(size);
        case SEEK_PRE_ROLL -> seekPreRollNs = readUnsigned(size);
        case VIDEO -> video(next, media);
        case AUDIO -> audio(next, media);
        default -> {}
      }
      in.seek(next);
    }
    if (number < 0 || codec == null || (type != 1 && type != 2)) return;
    String mime = mime(codec);
    if (mime == null) return;
    entry.format.put("mime", mime);
    entry.format.putAll(media);
    if (mime.equals("audio/raw")) {
      // How AudioTrack and codecs read the samples: Matroska PCM is little-endian integers.
      Object bits = media.get("bits-per-sample");
      Integer encoding = MediaFiles.pcmEncoding(1, bits instanceof Integer b ? b : 16);
      if (encoding != null) entry.format.put("pcm-encoding", encoding);
    }
    if (type == 1 && entry.defaultDurationNs > 0) {
      entry.format.put("frame-rate", (int) Math.round(1e9 / entry.defaultDurationNs));
    }
    codecConfig(mime, codecPrivate, entry.format);
    // Frames as the avcC or hvcC record says: NAL units behind lengths of this many bytes, which
    // the extractor turns into start codes (only where the record was read: csd-0 isn't it).
    if (codecPrivate != null && entry.format.get("csd-0") != codecPrivate) {
      if (mime.equals("video/avc")) entry.nalLengthSize = (codecPrivate[4] & 3) + 1;
      else if (mime.equals("video/hevc")) entry.nalLengthSize = (codecPrivate[21] & 3) + 1;
    }
    if (mime.equals("audio/opus") && entry.format.containsKey("csd-0")) {
      // Android's Opus config: csd-1 the codec delay and csd-2 the seek preroll, in nanoseconds
      // as native-order 64-bit integers.
      entry.format.put("csd-1", nativeLong(codecDelayNs));
      entry.format.put("csd-2", nativeLong(seekPreRollNs));
    }
    entries.put(number, entry);
  }

  private void video(long end, Map<String, Object> format) throws IOException {
    while (in.position() < end) {
      int id = readId();
      long size = readSize();
      long next = in.position() + size;
      if (id == PIXEL_WIDTH) format.put("width", (int) readUnsigned(size));
      else if (id == PIXEL_HEIGHT) format.put("height", (int) readUnsigned(size));
      else if (id == COLOUR) colour(next, format);
      in.seek(next);
    }
  }

  private void colour(long end, Map<String, Object> format) throws IOException {
    while (in.position() < end) {
      int id = readId();
      long size = readSize();
      long next = in.position() + size;
      if (id == TRANSFER_CHARACTERISTICS) {
        // ISO/IEC 23091-4: 16 is SMPTE ST 2084 (PQ), 18 is ARIB STD-B67 (HLG).
        long transfer = readUnsigned(size);
        if (transfer == 16) format.put("color-transfer", COLOR_TRANSFER_ST2084);
        else if (transfer == 18) format.put("color-transfer", COLOR_TRANSFER_HLG);
      }
      in.seek(next);
    }
  }

  private void audio(long end, Map<String, Object> format) throws IOException {
    int channels = 1;
    double sampleRate = 8000;
    double outputRate = 0;
    while (in.position() < end) {
      int id = readId();
      long size = readSize();
      long next = in.position() + size;
      if (id == SAMPLING_FREQUENCY) sampleRate = readFloat(size);
      // SBR's real rate, where the core's is half of it.
      else if (id == OUTPUT_SAMPLING_FREQUENCY) outputRate = readFloat(size);
      else if (id == CHANNELS) channels = (int) readUnsigned(size);
      else if (id == BIT_DEPTH) format.put("bits-per-sample", (int) readUnsigned(size));
      in.seek(next);
    }
    format.put("sample-rate", (int) Math.round(outputRate > 0 ? outputRate : sampleRate));
    format.put("channel-count", channels);
  }

  /** The {@code MediaFormat} mime a Matroska {@code CodecID} is, or null for one not read. */
  static String mime(String codec) {
    if (codec.startsWith("A_AAC")) return "audio/mp4a-latm";
    if (codec.startsWith("V_MPEG4/ISO/AVC")) return "video/avc";
    if (codec.startsWith("V_MPEG4/ISO/")) return "video/mp4v-es";
    if (codec.startsWith("A_PCM/INT/LIT")) return "audio/raw";
    return switch (codec) {
      case "V_MPEGH/ISO/HEVC" -> "video/hevc";
      case "V_VP8" -> "video/x-vnd.on2.vp8";
      case "V_VP9" -> "video/x-vnd.on2.vp9";
      case "V_AV1" -> "video/av01";
      case "V_MPEG2" -> "video/mpeg2";
      case "A_MPEG/L3" -> "audio/mpeg";
      case "A_MPEG/L2" -> "audio/mpeg-L2";
      case "A_AC3" -> "audio/ac3";
      case "A_EAC3" -> "audio/eac3";
      case "A_TRUEHD" -> "audio/true-hd";
      case "A_DTS", "A_DTS/EXPRESS", "A_DTS/LOSSLESS" -> "audio/vnd.dts";
      case "A_OPUS" -> "audio/opus";
      case "A_VORBIS" -> "audio/vorbis";
      case "A_FLAC" -> "audio/flac";
      default -> null;
    };
  }

  /** The {@code csd-*} buffers a decoder of [mime] takes, from the track's CodecPrivate. */
  private static void codecConfig(String mime, byte[] priv, Map<String, Object> format) {
    if (priv == null || priv.length == 0) return;
    switch (mime) {
      case "audio/vorbis" -> {
        // Xiph-laced: a count byte, two sizes, then the identification, comment and setup
        // headers. A decoder takes the first and the last.
        if ((priv[0] & 0xff) != 2) return;
        int at = 1;
        int[] sizes = new int[2];
        for (int i = 0; i < 2; i++) {
          int b;
          do {
            if (at >= priv.length) return;
            b = priv[at++] & 0xff;
            sizes[i] += b;
          } while (b == 255);
        }
        int setup = at + sizes[0] + sizes[1];
        if (setup > priv.length) return;
        format.put("csd-0", Arrays.copyOfRange(priv, at, at + sizes[0]));
        format.put("csd-1", Arrays.copyOfRange(priv, setup, priv.length));
      }
      case "video/avc" -> {
        if (!avcConfig(priv, format)) format.put("csd-0", priv);
      }
      case "video/hevc" -> {
        if (!hevcConfig(priv, format)) format.put("csd-0", priv);
      }
      default -> format.put("csd-0", priv);
    }
  }

  private static byte[] nativeLong(long value) {
    return ByteBuffer.allocate(8).order(java.nio.ByteOrder.nativeOrder()).putLong(value).array();
  }

  private static final byte[] START_CODE = {0, 0, 0, 1};

  /**
   * An avcC record as Android's extractor gives it: {@code csd-0} the SPS and {@code csd-1} the
   * PPS, each NAL unit behind a start code. False when the record is malformed.
   */
  private static boolean avcConfig(byte[] priv, Map<String, Object> format) {
    if (priv.length < 7 || priv[0] != 1) return false;
    ByteBuffer in = ByteBuffer.wrap(priv);
    in.position(5);
    ByteArrayOutputStream sps = new ByteArrayOutputStream();
    ByteArrayOutputStream pps = new ByteArrayOutputStream();
    if (!nalUnits(in, in.get() & 0x1f, sps) || !in.hasRemaining()) return false;
    if (!nalUnits(in, in.get() & 0xff, pps)) return false;
    format.put("csd-0", sps.toByteArray());
    format.put("csd-1", pps.toByteArray());
    return true;
  }

  /**
   * An hvcC record as Android's extractor gives it: {@code csd-0} its VPS, SPS and PPS (every NAL
   * unit of its arrays), each behind a start code. False when the record is malformed.
   */
  private static boolean hevcConfig(byte[] priv, Map<String, Object> format) {
    if (priv.length < 23) return false;
    ByteBuffer in = ByteBuffer.wrap(priv);
    in.position(22);
    int arrays = in.get() & 0xff;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < arrays; i++) {
      if (in.remaining() < 3) return false;
      in.get(); // array_completeness and the NAL unit type
      if (!nalUnits(in, in.getShort() & 0xffff, out)) return false;
    }
    format.put("csd-0", out.toByteArray());
    return true;
  }

  /** Copies [count] 16-bit-length-prefixed NAL units from [in] to [out], each behind a start code. */
  private static boolean nalUnits(ByteBuffer in, int count, ByteArrayOutputStream out) {
    for (int i = 0; i < count; i++) {
      if (in.remaining() < 2) return false;
      int length = in.getShort() & 0xffff;
      if (in.remaining() < length) return false;
      out.writeBytes(START_CODE);
      out.write(in.array(), in.position(), length);
      in.position(in.position() + length);
    }
    return true;
  }

  private void cluster(long end, boolean unknownSize) throws IOException {
    long clusterTicks = 0;
    while (in.position() < end) {
      long elementStart = in.position();
      int id = readId();
      if (unknownSize && LEVEL_1.contains(id)) {
        in.seek(elementStart);
        return;
      }
      long size = readSize();
      if (size == UNKNOWN) return;
      long next = Math.min(in.position() + size, end);
      switch (id) {
        case CLUSTER_TIMESTAMP -> clusterTicks = readUnsigned(size);
        case SIMPLE_BLOCK -> block(next, clusterTicks, null, 0);
        case BLOCK_GROUP -> blockGroup(next, clusterTicks);
        default -> {}
      }
      in.seek(next);
    }
  }

  private void blockGroup(long end, long clusterTicks) throws IOException {
    long blockAt = -1;
    long blockEnd = -1;
    boolean referenced = false;
    long durationTicks = 0;
    while (in.position() < end) {
      int id = readId();
      long size = readSize();
      long next = Math.min(in.position() + size, end);
      if (id == BLOCK) {
        blockAt = in.position();
        blockEnd = next;
      } else if (id == REFERENCE_BLOCK) {
        referenced = true;
      } else if (id == BLOCK_DURATION) {
        durationTicks = readUnsigned(size);
      }
      in.seek(next);
    }
    if (blockAt < 0) return;
    in.seek(blockAt);
    // A Block's keyframe is told by the group: one that references no other frame is one.
    block(blockEnd, clusterTicks, !referenced, durationTicks);
  }

  /**
   * A block's frames: [keyframe] from the group, or null for a SimpleBlock's own flag; laced frames
   * are spaced by the track's DefaultDuration, else by the group's [durationTicks] shared out.
   */
  private void block(long end, long clusterTicks, Boolean keyframe, long durationTicks)
      throws IOException {
    long track = readVint(false);
    Entry entry = entries.get(track);
    if (entry == null) return;
    int relative = (short) ((in.u8() << 8) | in.u8());
    int flags = in.u8();
    boolean sync = keyframe != null ? keyframe : (flags & 0x80) != 0;
    int lacing = (flags >> 1) & 3;
    long timeUs = Math.round((clusterTicks + relative) * (double) timestampScaleNs / 1000.0);
    long[] sizes;
    if (lacing == 0) {
      sizes = new long[] {end - in.position()};
    } else {
      int frames = in.u8() + 1;
      sizes = new long[frames];
      long total = 0;
      switch (lacing) {
        case 1 -> { // Xiph: each size but the last as a run of bytes, 255 meaning "more"
          for (int i = 0; i < frames - 1; i++) {
            int b;
            do {
              b = in.u8();
              sizes[i] += b;
            } while (b == 255);
            total += sizes[i];
          }
        }
        case 3 -> { // EBML: the first size, then signed differences
          sizes[0] = readVint(false);
          total = sizes[0];
          for (int i = 1; i < frames - 1; i++) {
            long start = in.position();
            long raw = readVint(false);
            int length = (int) (in.position() - start);
            long bias = (1L << (7 * length - 1)) - 1;
            sizes[i] = sizes[i - 1] + (raw - bias);
            total += sizes[i];
          }
        }
        default -> { // fixed: equal frames
          long each = (end - in.position()) / frames;
          Arrays.fill(sizes, each);
          total = each * (frames - 1);
        }
      }
      sizes[frames - 1] = end - in.position() - total;
    }
    double frameNs =
        entry.defaultDurationNs > 0
            ? entry.defaultDurationNs
            : durationTicks * (double) timestampScaleNs / sizes.length;
    long offset = in.position();
    for (int i = 0; i < sizes.length; i++) {
      if (sizes[i] <= 0 || offset + sizes[i] > end) return;
      long frameUs = timeUs + Math.round(i * frameNs / 1000.0);
      // Audio frames are each a sync sample, as MediaExtractor reports them.
      boolean frameSync = sync || entry.format.get("mime").toString().startsWith("audio/");
      entry.samples.add(new MediaFiles.Sample(offset, (int) sizes[i], frameUs, frameSync));
      offset += sizes[i];
    }
  }

  // EBML primitives ------------------------------------------------------------------------------

  /** An element id, its length marker kept, as ids are written. */
  private int readId() throws IOException {
    int first = in.u8();
    int length = Integer.numberOfLeadingZeros(first) - 23;
    if (length < 1 || length > 4) throw new IOException("Bad element id at " + in.position());
    int id = first;
    for (int i = 1; i < length; i++) id = (id << 8) | in.u8();
    return id;
  }

  /** An element's data size, or {@link #UNKNOWN} for the all-ones "unknown" size. */
  private long readSize() throws IOException {
    long start = in.position();
    long value = readVint(false);
    int length = (int) (in.position() - start);
    return value == (1L << (7 * length)) - 1 ? UNKNOWN : value;
  }

  /** A variable-length integer, its length marker removed (or kept, for an id). */
  private long readVint(boolean keepMarker) throws IOException {
    int first = in.u8();
    int length = Integer.numberOfLeadingZeros(first) - 23;
    if (length < 1 || length > 8) throw new IOException("Bad varint at " + in.position());
    long value = keepMarker ? first : first & (0xff >> length);
    for (int i = 1; i < length; i++) value = (value << 8) | in.u8();
    return value;
  }

  private long readUnsigned(long size) throws IOException {
    long value = 0;
    for (int i = 0; i < size; i++) value = (value << 8) | in.u8();
    return value;
  }

  private double readFloat(long size) throws IOException {
    long bits = readUnsigned(size);
    if (size == 4) return Float.intBitsToFloat((int) bits);
    if (size == 8) return Double.longBitsToDouble(bits);
    return 0;
  }

  private String readString(long size) throws IOException {
    byte[] b = in.bytes((int) size);
    int length = 0;
    while (length < b.length && b[length] != 0) length++;
    return new String(b, 0, length, StandardCharsets.US_ASCII);
  }

  /** Positioned reads through a window of the file, so a block header costs no system call. */
  private static final class Reader implements AutoCloseable {
    private final RandomAccessFile file;
    private final long length;
    private final byte[] window = new byte[64 * 1024];
    private long windowStart;
    private int windowLength;
    private long position;

    Reader(Path path) throws IOException {
      file = new RandomAccessFile(path.toFile(), "r");
      length = file.length();
    }

    long length() {
      return length;
    }

    long position() {
      return position;
    }

    void seek(long to) {
      position = to;
    }

    int u8() throws IOException {
      if (position < windowStart || position >= windowStart + windowLength) {
        if (position >= length) throw new IOException("Unexpected end of file");
        file.seek(position);
        windowStart = position;
        windowLength = Math.max(0, file.read(window, 0, window.length));
      }
      return window[(int) (position++ - windowStart)] & 0xff;
    }

    byte[] bytes(int count) throws IOException {
      if (count < 0 || position + count > length) throw new IOException("Unexpected end of file");
      byte[] out = new byte[count];
      for (int i = 0; i < count; i++) out[i] = (byte) u8();
      return out;
    }

    @Override
    public void close() throws IOException {
      file.close();
    }
  }
}
