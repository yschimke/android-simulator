package ee.schimke.composeai.simulator.media;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A plain (not fragmented) MP4 or 3GPP file from encoded samples, as {@code MediaMuxer} writes one:
 * AAC audio ({@code esds} from its {@code csd-0}) and H.264 video ({@code avcC} from its SPS and
 * PPS, the samples' Annex B start codes turned into lengths), each sample timed from its
 * presentation time. Samples go to a scratch file as they come, so a long recording is not held in
 * memory; {@link #finish} writes the header, the samples and the index.
 */
public final class Mp4Writer implements AutoCloseable {

  public static final String AAC = "audio/mp4a-latm";
  public static final String AVC = "video/avc";

  /** Whether a track of [mime] can be written. */
  public static boolean supports(String mime) {
    return AAC.equals(mime) || AVC.equals(mime);
  }

  private static final class Sample {
    final long offset;
    final int size;
    final long timeUs;
    final boolean key;

    Sample(long offset, int size, long timeUs, boolean key) {
      this.offset = offset;
      this.size = size;
      this.timeUs = timeUs;
      this.key = key;
    }
  }

  private static final class Track {
    final String mime;
    final Map<String, Object> format;
    final List<Sample> samples = new ArrayList<>();
    byte[] sps;
    byte[] pps;

    Track(String mime, Map<String, Object> format) {
      this.mime = mime;
      this.format = format;
    }

    boolean audio() {
      return mime.startsWith("audio/");
    }

    int timescale() {
      return audio() ? Math.max(1, integer(format, "sample-rate", 44_100)) : 90_000;
    }
  }

  private final boolean threeGpp;
  private final File scratch;
  private final RandomAccessFile data;
  private final List<Track> tracks = new ArrayList<>();

  /** An MP4, or a 3GPP file when [threeGpp]. */
  public Mp4Writer(boolean threeGpp) throws IOException {
    this.threeGpp = threeGpp;
    scratch = File.createTempFile("muxer", ".mdat");
    scratch.deleteOnExit();
    data = new RandomAccessFile(scratch, "rw");
  }

  /** A track of [format] (a {@code MediaFormat}'s keys and values); its index. */
  public int addTrack(Map<String, Object> format) {
    Object mime = format.get("mime");
    if (!(mime instanceof String m) || !supports(m)) {
      throw new IllegalArgumentException("an MP4 track of " + mime + " is not supported");
    }
    Track track = new Track(m, format);
    if (AVC.equals(m)) {
      for (String key : new String[] {"csd-0", "csd-1"}) {
        byte[] csd = bytes(format.get(key));
        if (csd != null) parameterSets(track, csd);
      }
    }
    tracks.add(track);
    return tracks.size() - 1;
  }

  /** Sample [bytes] of [track] at [timeUs]; [key] for a sync sample. */
  public synchronized void write(int track, byte[] bytes, long timeUs, boolean key)
      throws IOException {
    Track t = tracks.get(track);
    if (t.audio()) {
      bytes = withoutAdts(bytes);
    } else {
      bytes = lengthPrefixed(t, bytes);
    }
    if (bytes.length == 0) return;
    long offset = data.length();
    data.seek(offset);
    data.write(bytes);
    t.samples.add(new Sample(offset, bytes.length, timeUs, key || t.audio()));
  }

  /** The whole file onto [out]. */
  public synchronized void finish(OutputStream out) throws IOException {
    byte[] ftyp = ftyp();
    long mdatSize = 8 + data.length();
    boolean large = mdatSize > 0xFFFF_FFFFL;
    long mdatStart = ftyp.length + (large ? 16 : 8);
    byte[] moov = moov(mdatStart);
    DataOutputStream o = new DataOutputStream(out);
    o.write(ftyp);
    if (large) {
      o.writeInt(1);
      o.writeBytes("mdat");
      o.writeLong(mdatSize + 8);
    } else {
      o.writeInt((int) mdatSize);
      o.writeBytes("mdat");
    }
    data.seek(0);
    byte[] buffer = new byte[64 * 1024];
    int n;
    while ((n = data.read(buffer)) > 0) o.write(buffer, 0, n);
    o.write(moov);
    o.flush();
  }

  @Override
  public void close() throws IOException {
    data.close();
    scratch.delete();
  }

  private byte[] ftyp() {
    Box b = new Box("ftyp");
    boolean video = tracks.stream().anyMatch(t -> !t.audio());
    if (threeGpp) {
      b.ascii("3gp4").u32(0).ascii("isom").ascii("3gp4");
    } else {
      b.ascii(video ? "isom" : "M4A ").u32(0x200).ascii("isom").ascii("iso2").ascii("mp41");
      if (video) b.ascii("avc1");
    }
    return b.bytes();
  }

  private byte[] moov(long mdatStart) {
    // One timeline for every track: a track starting later than the first keeps its delay.
    long startUs = Long.MAX_VALUE;
    for (Track t : tracks) if (!t.samples.isEmpty()) startUs = Math.min(startUs, t.samples.get(0).timeUs);
    if (startUs == Long.MAX_VALUE) startUs = 0;
    long movieDurationMs = 0;
    for (Track t : tracks) {
      movieDurationMs = Math.max(movieDurationMs, (delayUs(t, startUs) + durationUs(t)) / 1000);
    }
    Box moov = new Box("moov");
    Box mvhd = new Box("mvhd").u32(0).u32(0).u32(0).u32(1000).u32(movieDurationMs);
    mvhd.u32(0x0001_0000).u16(0x0100).u16(0).u32(0).u32(0).matrix();
    for (int i = 0; i < 6; i++) mvhd.u32(0);
    mvhd.u32(tracks.size() + 1);
    moov.add(mvhd);
    for (int i = 0; i < tracks.size(); i++) {
      moov.add(trak(i + 1, tracks.get(i), mdatStart, delayUs(tracks.get(i), startUs)));
    }
    return moov.bytes();
  }

  private Box trak(int id, Track t, long mdatStart, long delayUs) {
    long durationUs = durationUs(t);
    int width = integer(t.format, "width", 0);
    int height = integer(t.format, "height", 0);
    Box tkhd = new Box("tkhd").u32(0x0000_0003).u32(0).u32(0).u32(id).u32(0);
    tkhd.u32((delayUs + durationUs) / 1000).u32(0).u32(0).u16(0).u16(0).u16(t.audio() ? 0x0100 : 0);
    tkhd.u16(0).matrix().u32((long) width << 16).u32((long) height << 16);
    long scale = t.timescale();
    Box mdhd = new Box("mdhd").u32(0).u32(0).u32(0).u32(scale).u32(durationUs * scale / 1_000_000);
    mdhd.u16(0x55C4).u16(0);
    Box hdlr = new Box("hdlr").u32(0).u32(0).ascii(t.audio() ? "soun" : "vide");
    hdlr.u32(0).u32(0).u32(0).ascii(t.audio() ? "SoundHandler" : "VideoHandler").u8(0);
    Box header =
        t.audio()
            ? new Box("smhd").u32(0).u16(0).u16(0)
            : new Box("vmhd").u32(1).u16(0).u16(0).u16(0).u16(0);
    Box dinf = new Box("dinf").add(new Box("dref").u32(0).u32(1).add(new Box("url ").u32(1)));
    Box minf = new Box("minf").add(header).add(dinf).add(stbl(t, mdatStart));
    Box trak = new Box("trak").add(tkhd);
    if (delayUs / 1000 > 0) {
      // An empty edit for the delay, then the media from its first sample.
      Box elst = new Box("elst").u32(0).u32(2);
      elst.u32(delayUs / 1000).u32(0xFFFF_FFFFL).u32(0x0001_0000);
      elst.u32(durationUs / 1000).u32(0).u32(0x0001_0000);
      trak.add(new Box("edts").add(elst));
    }
    return trak.add(new Box("mdia").add(mdhd).add(hdlr).add(minf));
  }

  private Box stbl(Track t, long mdatStart) {
    Box stbl = new Box("stbl").add(new Box("stsd").u32(0).u32(1).add(sampleEntry(t)));
    List<Sample> s = t.samples;
    long scale = t.timescale();
    // Each sample lasts until the next starts; the last as long as the one before it.
    List<long[]> runs = new ArrayList<>();
    for (int i = 0; i < s.size(); i++) {
      long delta;
      if (i + 1 < s.size()) {
        delta = ticks(s.get(i + 1).timeUs, scale) - ticks(s.get(i).timeUs, scale);
      } else if (s.size() > 1) {
        delta = ticks(s.get(i).timeUs, scale) - ticks(s.get(i - 1).timeUs, scale);
      } else {
        delta = t.audio() ? 1024 : scale / 30;
      }
      delta = Math.max(0, delta);
      if (!runs.isEmpty() && runs.get(runs.size() - 1)[1] == delta) {
        runs.get(runs.size() - 1)[0]++;
      } else {
        runs.add(new long[] {1, delta});
      }
    }
    Box stts = new Box("stts").u32(0).u32(runs.size());
    for (long[] run : runs) stts.u32(run[0]).u32(run[1]);
    stbl.add(stts);
    if (!t.audio()) {
      List<Integer> keys = new ArrayList<>();
      for (int i = 0; i < s.size(); i++) if (s.get(i).key) keys.add(i + 1);
      Box stss = new Box("stss").u32(0).u32(keys.size());
      for (int k : keys) stss.u32(k);
      stbl.add(stss);
    }
    stbl.add(new Box("stsc").u32(0).u32(1).u32(1).u32(1).u32(1));
    Box stsz = new Box("stsz").u32(0).u32(0).u32(s.size());
    for (Sample sample : s) stsz.u32(sample.size);
    stbl.add(stsz);
    boolean wide = s.stream().anyMatch(x -> mdatStart + x.offset > 0xFFFF_FFFFL);
    Box stco = new Box(wide ? "co64" : "stco").u32(0).u32(s.size());
    for (Sample sample : s) {
      if (wide) {
        stco.u64(mdatStart + sample.offset);
      } else {
        stco.u32(mdatStart + sample.offset);
      }
    }
    stbl.add(stco);
    return stbl;
  }

  private Box sampleEntry(Track t) {
    if (t.audio()) {
      byte[] csd = bytes(t.format.get("csd-0"));
      int rate = integer(t.format, "sample-rate", 44_100);
      int channels = integer(t.format, "channel-count", 1);
      if (csd == null) csd = audioSpecificConfig(rate, channels);
      Box mp4a = new Box("mp4a").u32(0).u16(0).u16(1).u32(0).u32(0);
      mp4a.u16(channels).u16(16).u16(0).u16(0).u32(rate >= 65536 ? 0 : (long) rate << 16);
      int bitrate = integer(t.format, "bitrate", 0);
      ByteArrayOutputStream decoderSpecific = descriptor(0x05, csd);
      Box config = new Box(null).u8(0x40).u8(0x15).u8(0).u16(0).u32(bitrate).u32(bitrate);
      config.raw(decoderSpecific.toByteArray());
      ByteArrayOutputStream decoderConfig = descriptor(0x04, config.payload());
      Box es = new Box(null).u16(0).u8(0).raw(decoderConfig.toByteArray());
      es.raw(descriptor(0x06, new byte[] {2}).toByteArray());
      Box esds = new Box("esds").u32(0).raw(descriptor(0x03, es.payload()).toByteArray());
      return mp4a.add(esds);
    }
    int width = integer(t.format, "width", 0);
    int height = integer(t.format, "height", 0);
    Box avc1 = new Box("avc1").u32(0).u16(0).u16(1).u16(0).u16(0).u32(0).u32(0).u32(0);
    avc1.u16(width).u16(height).u32(0x0048_0000).u32(0x0048_0000).u32(0).u16(1);
    avc1.raw(new byte[32]).u16(0x0018).u16(0xFFFF);
    Box avcC = new Box("avcC").u8(1);
    byte[] sps = t.sps != null ? t.sps : new byte[] {0x67, 0x42, 0, 0x1E};
    avcC.u8(sps[1] & 0xFF).u8(sps[2] & 0xFF).u8(sps[3] & 0xFF).u8(0xFF).u8(0xE1);
    avcC.u16(sps.length).raw(sps);
    if (t.pps != null) {
      avcC.u8(1).u16(t.pps.length).raw(t.pps);
    } else {
      avcC.u8(0);
    }
    return avc1.add(avcC);
  }

  /** How long after the movie's start [t]'s first sample is. */
  private static long delayUs(Track t, long startUs) {
    return t.samples.isEmpty() ? 0 : Math.max(0, t.samples.get(0).timeUs - startUs);
  }

  private static long durationUs(Track t) {
    List<Sample> s = t.samples;
    if (s.isEmpty()) return 0;
    long first = s.get(0).timeUs;
    long last = s.get(s.size() - 1).timeUs;
    long step = s.size() > 1 ? last - s.get(s.size() - 2).timeUs : 0;
    return Math.max(0, last - first + step);
  }

  private static long ticks(long timeUs, long scale) {
    return timeUs * scale / 1_000_000;
  }

  /** An MPEG-4 descriptor: [tag], its length in the four-byte form, then [body]. */
  private static ByteArrayOutputStream descriptor(int tag, byte[] body) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(tag);
    int n = body.length;
    out.write(0x80 | ((n >> 21) & 0x7F));
    out.write(0x80 | ((n >> 14) & 0x7F));
    out.write(0x80 | ((n >> 7) & 0x7F));
    out.write(n & 0x7F);
    out.writeBytes(body);
    return out;
  }

  /** An AAC-LC AudioSpecificConfig, for a track whose format gave none. */
  static byte[] audioSpecificConfig(int rate, int channels) {
    int[] rates = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
    int index = 4;
    for (int i = 0; i < rates.length; i++) if (rates[i] == rate) index = i;
    int config = (2 << 11) | (index << 7) | (channels << 3);
    return new byte[] {(byte) (config >> 8), (byte) config};
  }

  /** An AAC frame without the ADTS header an encoder may have put on it. */
  private static byte[] withoutAdts(byte[] frame) {
    if (frame.length > 7 && (frame[0] & 0xFF) == 0xFF && (frame[1] & 0xF6) == 0xF0) {
      int header = (frame[1] & 1) == 0 ? 9 : 7;
      if (frame.length > header) {
        byte[] out = new byte[frame.length - header];
        System.arraycopy(frame, header, out, 0, out.length);
        return out;
      }
    }
    return frame;
  }

  /** The NAL units of an Annex B stream, or [bytes] whole when it has no start codes. */
  private static List<byte[]> nalUnits(byte[] bytes) {
    List<byte[]> units = new ArrayList<>();
    int start = -1;
    int i = 0;
    while (i + 2 < bytes.length) {
      if (bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 1) {
        if (start >= 0) units.add(trimmed(bytes, start, i));
        i += 3;
        start = i;
      } else {
        i++;
      }
    }
    if (start < 0) {
      units.add(bytes);
    } else if (start < bytes.length) {
      units.add(trimmed(bytes, start, bytes.length));
    }
    return units;
  }

  /** bytes[from, to) less the zeros of a following four-byte start code. */
  private static byte[] trimmed(byte[] bytes, int from, int to) {
    while (to > from && bytes[to - 1] == 0) to--;
    byte[] out = new byte[to - from];
    System.arraycopy(bytes, from, out, 0, out.length);
    return out;
  }

  private static boolean annexB(byte[] b) {
    return b.length > 3
        && b[0] == 0
        && b[1] == 0
        && (b[2] == 1 || (b[2] == 0 && b[3] == 1));
  }

  private static void parameterSets(Track t, byte[] csd) {
    for (byte[] nal : nalUnits(csd)) {
      if (nal.length == 0) continue;
      int type = nal[0] & 0x1F;
      if (type == 7 && t.sps == null) t.sps = nal;
      if (type == 8 && t.pps == null) t.pps = nal;
    }
  }

  /** A sample's NAL units with four-byte lengths in place of start codes. */
  private static byte[] lengthPrefixed(Track t, byte[] sample) {
    if (!annexB(sample)) return sample;
    ByteArrayOutputStream out = new ByteArrayOutputStream(sample.length + 16);
    for (byte[] nal : nalUnits(sample)) {
      if (nal.length == 0) continue;
      int type = nal[0] & 0x1F;
      if (type == 7 || type == 8) {
        parameterSets(t, nal.length > 0 ? withStart(nal) : nal);
        continue;
      }
      // An access unit delimiter: not kept in MP4.
      if (type == 9) continue;
      int n = nal.length;
      out.write(n >>> 24);
      out.write(n >>> 16);
      out.write(n >>> 8);
      out.write(n);
      out.writeBytes(nal);
    }
    return out.toByteArray();
  }

  private static byte[] withStart(byte[] nal) {
    byte[] out = new byte[nal.length + 3];
    out[2] = 1;
    System.arraycopy(nal, 0, out, 3, nal.length);
    return out;
  }

  static byte[] bytes(Object value) {
    if (value instanceof byte[] b) return b;
    if (value instanceof ByteBuffer buffer) {
      ByteBuffer d = buffer.duplicate();
      d.rewind();
      byte[] out = new byte[d.remaining()];
      d.get(out);
      return out;
    }
    return null;
  }

  static int integer(Map<String, Object> format, String key, int fallback) {
    Object v = format.get(key);
    return v instanceof Number n ? n.intValue() : fallback;
  }

  /** An ISO base media box being built: its type, then its fields and children. */
  private static final class Box {
    private final String type;
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();

    Box(String type) {
      this.type = type;
    }

    Box u8(int v) {
      body.write(v);
      return this;
    }

    Box u16(int v) {
      body.write(v >>> 8);
      body.write(v);
      return this;
    }

    Box u32(long v) {
      body.write((int) (v >>> 24));
      body.write((int) (v >>> 16));
      body.write((int) (v >>> 8));
      body.write((int) v);
      return this;
    }

    Box u64(long v) {
      return u32(v >>> 32).u32(v & 0xFFFF_FFFFL);
    }

    Box ascii(String s) {
      body.writeBytes(s.getBytes(StandardCharsets.US_ASCII));
      return this;
    }

    Box raw(byte[] b) {
      body.writeBytes(b);
      return this;
    }

    /** The identity transform, as every track and movie header carries. */
    Box matrix() {
      return u32(0x0001_0000).u32(0).u32(0).u32(0).u32(0x0001_0000).u32(0).u32(0).u32(0)
          .u32(0x4000_0000);
    }

    Box add(Box child) {
      return raw(child.bytes());
    }

    byte[] payload() {
      return body.toByteArray();
    }

    byte[] bytes() {
      byte[] payload = body.toByteArray();
      ByteBuffer out = ByteBuffer.allocate(8 + payload.length);
      out.putInt(8 + payload.length).put(type.getBytes(StandardCharsets.US_ASCII)).put(payload);
      return out.array();
    }
  }
}
