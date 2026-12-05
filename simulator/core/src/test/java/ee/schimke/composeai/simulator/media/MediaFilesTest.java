package ee.schimke.composeai.simulator.media;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/** Fixtures made with ffmpeg; expected values are ffprobe's. */
public class MediaFilesTest {

  @Test
  public void mp3HasItsFramesAndDuration() throws Exception {
    List<MediaFiles.Track> tracks = MediaFiles.read(fixture("tone-1s.mp3"));
    assertEquals(1, tracks.size());
    MediaFiles.Track track = tracks.get(0);
    assertEquals("audio/mpeg", track.mime());
    assertEquals(44_100, track.format.get("sample-rate"));
    assertEquals(1, track.format.get("channel-count"));
    // ffprobe: 1.044898 s, 40 frames of 1152 samples (the Xing frame is not audio).
    assertEquals(40, track.samples.size());
    assertEquals(1_044_897L, track.format.get("durationUs"));
    assertEquals(0L, track.samples.get(0).timeUs());
    assertEquals(26_122L, track.samples.get(1).timeUs());
  }

  @Test
  public void m4aHasItsAacTrackSamplesAndConfig() throws Exception {
    List<MediaFiles.Track> tracks = MediaFiles.read(fixture("tone-1s.m4a"));
    assertEquals(1, tracks.size());
    MediaFiles.Track track = tracks.get(0);
    assertEquals("audio/mp4a-latm", track.mime());
    assertEquals(44_100, track.format.get("sample-rate"));
    assertEquals(1, track.format.get("channel-count"));
    // AAC-LC, 44.1 kHz, mono: an AudioSpecificConfig starting 0x12 0x08 (ffmpeg appends the
    // backward-compatible SBR sync extension, as Android's extractor also reports).
    byte[] csd = (byte[]) track.format.get("csd-0");
    assertArrayEquals(new byte[] {0x12, 0x08}, java.util.Arrays.copyOf(csd, 2));
    assertEquals(45, track.samples.size());
    long durationUs = (Long) track.format.get("durationUs");
    assertTrue("duration " + durationUs, durationUs >= 1_000_000L && durationUs <= 1_050_000L);
    // Samples follow each other in the file, 1024 samples apart.
    MediaFiles.Sample first = track.samples.get(0);
    MediaFiles.Sample second = track.samples.get(1);
    assertEquals(first.offset() + first.size(), second.offset());
    assertEquals(23_219L, second.timeUs());
  }

  @Test
  public void wavIsRawPcmInChunks() throws Exception {
    List<MediaFiles.Track> tracks = MediaFiles.read(fixture("tone-0.5s.wav"));
    MediaFiles.Track track = tracks.get(0);
    assertEquals("audio/raw", track.mime());
    assertEquals(48_000, track.format.get("sample-rate"));
    assertEquals(2, track.format.get("channel-count"));
    assertEquals(2, track.format.get("pcm-encoding"));
    assertEquals(500_000L, track.format.get("durationUs"));
    int bytes = track.samples.stream().mapToInt(MediaFiles.Sample::size).sum();
    assertEquals(48_000 / 2 * 4, bytes);
  }

  @Test
  public void mp3BehindAnId3TagSkipsTheTagAndTheInfoFrame() throws IOException {
    // ID3v2 with a 20-byte body, then an Info frame and three audio frames of MPEG-1 layer III,
    // 64 kbps, 44.1 kHz, mono: 208 bytes each.
    byte[] frame = mpeg1LayerIiiMono64k();
    byte[] info = frame.clone();
    System.arraycopy("Info".getBytes(), 0, info, 4 + 17, 4);
    byte[] id3 = new byte[10 + 20];
    id3[0] = 'I';
    id3[1] = 'D';
    id3[2] = '3';
    id3[3] = 4;
    id3[9] = 20;
    File file = File.createTempFile("tagged", ".mp3");
    file.deleteOnExit();
    Files.write(file.toPath(), concat(id3, info, frame, frame, frame));

    MediaFiles.Track track = MediaFiles.read(file.toPath()).get(0);
    assertEquals(3, track.samples.size());
    assertEquals(30L + 208, track.samples.get(0).offset());
    assertEquals(3 * 1152 * 1_000_000L / 44_100, track.format.get("durationUs"));
  }

  @Test
  public void seekingToASyncSampleLandsOnItInEveryMode() {
    List<MediaFiles.Sample> samples =
        List.of(
            new MediaFiles.Sample(0, 1, 0, true),
            new MediaFiles.Sample(1, 1, 500, false),
            new MediaFiles.Sample(2, 1, 1_000, true),
            new MediaFiles.Sample(3, 1, 2_000, true));
    for (int mode : new int[] {MediaFiles.SEEK_PREVIOUS, MediaFiles.SEEK_NEXT, MediaFiles.SEEK_CLOSEST}) {
      assertEquals(0L, MediaFiles.syncTime(samples, 0, mode));
      assertEquals(1_000L, MediaFiles.syncTime(samples, 1_000, mode));
    }
    // Between sync samples: before, after, or the nearer.
    assertEquals(1_000L, MediaFiles.syncTime(samples, 1_400, MediaFiles.SEEK_PREVIOUS));
    assertEquals(2_000L, MediaFiles.syncTime(samples, 1_400, MediaFiles.SEEK_NEXT));
    assertEquals(1_000L, MediaFiles.syncTime(samples, 1_400, MediaFiles.SEEK_CLOSEST));
    assertEquals(2_000L, MediaFiles.syncTime(samples, 1_600, MediaFiles.SEEK_CLOSEST));
    // Past the last one, every mode has only the last.
    assertEquals(2_000L, MediaFiles.syncTime(samples, 9_000, MediaFiles.SEEK_NEXT));
  }

  @Test
  public void otherFilesAreNotRead() throws IOException {
    File file = File.createTempFile("not-media", ".bin");
    file.deleteOnExit();
    Files.write(file.toPath(), "just some text, no media here".getBytes());
    assertNull(MediaFiles.read(file.toPath()));
  }

  @Test
  public void streamsAreSniffedFromTheirFirstBytes() throws Exception {
    for (String name : new String[] {"tone-1s.mp3", "tone-1s.m4a", "tone-0.5s.wav"}) {
      byte[] head = Arrays.copyOf(Files.readAllBytes(fixture(name)), 12);
      assertTrue(name, MediaFiles.mayRead(head, head.length));
    }
    assertTrue(MediaFiles.mayRead(Arrays.copyOf(mpeg1LayerIiiMono64k(), 12), 12));
    byte[] mkv = Arrays.copyOf(Files.readAllBytes(fixture("clip-1s.mkv")), 12);
    assertTrue(MediaFiles.mayRead(mkv, 12));
    // An MPEG-TS packet and an HLS playlist are not fetched to be read.
    byte[] ts = new byte[12];
    ts[0] = 0x47;
    assertFalse(MediaFiles.mayRead(ts, 12));
    assertFalse(MediaFiles.mayRead("#EXTM3U\n#EXT-X".getBytes(), 12));
    assertFalse(MediaFiles.mayRead(new byte[4], 4));
  }

  @Test
  public void matroskaHasItsVideoAndAudioTracksAndFrames() throws Exception {
    // ffmpeg: 160x90 H.264 at 25 fps with a keyframe every 10 frames, and 48 kHz stereo AAC.
    Path file = fixture("clip-1s.mkv");
    List<MediaFiles.Track> tracks = MediaFiles.read(file);
    assertEquals(2, tracks.size());
    MediaFiles.Track video = tracks.get(0);
    assertEquals("video/avc", video.mime());
    assertEquals(160, video.format.get("width"));
    assertEquals(90, video.format.get("height"));
    assertEquals(25, video.format.get("frame-rate"));
    assertEquals(1_021_000L, video.format.get("durationUs"));
    // As Android's extractor gives the avcC record: the SPS, then the PPS, behind start codes.
    byte[] sps = (byte[]) video.format.get("csd-0");
    byte[] pps = (byte[]) video.format.get("csd-1");
    assertArrayEquals(new byte[] {0, 0, 0, 1, 0x67}, Arrays.copyOf(sps, 5));
    assertArrayEquals(new byte[] {0, 0, 0, 1, 0x68}, Arrays.copyOf(pps, 5));
    // ffprobe: 25 packets, keyframes at 0, 0.4 and 0.8 s, the first 2175 bytes.
    assertEquals(25, video.samples.size());
    assertEquals(2175, video.samples.get(0).size());
    assertEquals(40_000L, video.samples.get(1).timeUs());
    List<Long> keyframes = new java.util.ArrayList<>();
    for (MediaFiles.Sample sample : video.samples) if (sample.sync()) keyframes.add(sample.timeUs());
    assertEquals(List.of(0L, 400_000L, 800_000L), keyframes);
    // A frame's bytes are the frame: an H.264 access unit, 4-byte NAL lengths first.
    byte[] first = new byte[video.samples.get(0).size()];
    try (java.io.RandomAccessFile in = new java.io.RandomAccessFile(file.toFile(), "r")) {
      in.seek(video.samples.get(0).offset());
      in.readFully(first);
    }
    long nalLength =
        ((first[0] & 0xffL) << 24) | ((first[1] & 0xff) << 16) | ((first[2] & 0xff) << 8)
            | (first[3] & 0xff);
    assertTrue("first NAL " + nalLength, nalLength > 0 && nalLength < first.length);

    MediaFiles.Track audio = tracks.get(1);
    assertEquals("audio/mp4a-latm", audio.mime());
    assertEquals(48_000, audio.format.get("sample-rate"));
    assertEquals(2, audio.format.get("channel-count"));
    // AAC-LC, 48 kHz, stereo: an AudioSpecificConfig of 0x11 0x90.
    assertArrayEquals(
        new byte[] {0x11, (byte) 0x90},
        Arrays.copyOf((byte[]) audio.format.get("csd-0"), 2));
    assertEquals(48, audio.samples.size());
    assertEquals(288, audio.samples.get(0).size());
    // The block's own time: ffprobe shows -0.021 s, having applied the track's CodecDelay.
    assertEquals(0L, audio.samples.get(0).timeUs());
    assertTrue(audio.samples.stream().allMatch(MediaFiles.Sample::sync));
  }

  @Test
  public void avcAndHevcSamplesGetStartCodesInPlaceOfTheirLengths() throws Exception {
    // clip-1s.mkv's avcC says 4-byte lengths: the first frame's become start codes.
    MediaFiles.Track video = MediaFiles.read(fixture("clip-1s.mkv")).get(0);
    assertEquals(4, video.nalLengthSize);
    MediaFiles.Sample first = video.samples.get(0);
    byte[] raw = Arrays.copyOfRange(Files.readAllBytes(fixture("clip-1s.mkv")), (int) first.offset(), (int) first.offset() + first.size());
    byte[] annexB = MediaFiles.toAnnexB(raw, 4);
    assertEquals(raw.length, annexB.length);
    assertArrayEquals(new byte[] {0, 0, 0, 1}, Arrays.copyOf(annexB, 4));
    // 2-byte lengths grow by two bytes a unit.
    assertArrayEquals(
        new byte[] {0, 0, 0, 1, 0x65, 0x11, 0, 0, 0, 1, 0x41},
        MediaFiles.toAnnexB(new byte[] {0, 2, 0x65, 0x11, 0, 1, 0x41}, 2));
    // Lengths that run past the sample: left as they are.
    byte[] broken = {0, 9, 0x65};
    assertArrayEquals(broken, MediaFiles.toAnnexB(broken, 2));
    // Audio tracks are served as they are.
    assertEquals(0, MediaFiles.read(fixture("clip-1s.mkv")).get(1).nalLengthSize);
  }

  @Test
  public void matroskaInfoAndTracksAfterTheClustersStillGiveTheirFrames() throws IOException {
    // RFC 9559 lets Info and Tracks follow the clusters (the SeekHead points at them): a block at
    // 40 ticks, then a 0.5 ms timestamp scale, then its track.
    byte[] cluster =
        element(
            0x1F43B675,
            element(0xE7, 0),
            element(0xA3, concat(new byte[] {(byte) 0x81, 0, 40, (byte) 0x80}, fill(7))));
    byte[] info = element(0x1549A966, element(0x2AD7B1, 500_000));
    byte[] tracks =
        element(
            0x1654AE6B,
            element(
                0xAE,
                element(0xD7, 1),
                element(0x83, 2),
                element(0x86, "A_MPEG/L3".getBytes()),
                element(0xE1, element(0x9F, 1))));
    byte[] file =
        concat(
            element(0x1A45DFA3, element(0x4282, "matroska".getBytes())),
            element(0x18538067, cluster, info, tracks));
    File mka = File.createTempFile("late-tracks", ".mka");
    mka.deleteOnExit();
    Files.write(mka.toPath(), file);

    MediaFiles.Track track = MediaFiles.read(mka.toPath()).get(0);
    assertEquals(1, track.samples.size());
    assertEquals(7, track.samples.get(0).size());
    assertEquals(20_000L, track.samples.get(0).timeUs());
  }

  @Test
  public void matroskaHevcHasItsParameterSetsBehindStartCodes() throws Exception {
    // As Android's extractor gives the hvcC record: every NAL unit of its arrays in csd-0.
    MediaFiles.Track video = MediaFiles.read(fixture("hevc-64.mkv")).get(0);
    assertEquals("video/hevc", video.mime());
    byte[] csd = (byte[]) video.format.get("csd-0");
    List<Integer> types = new java.util.ArrayList<>();
    for (int i = 0; i + 4 < csd.length; i++) {
      if (csd[i] == 0 && csd[i + 1] == 0 && csd[i + 2] == 0 && csd[i + 3] == 1) {
        types.add((csd[i + 4] >> 1) & 0x3f);
      }
    }
    assertEquals(List.of(32, 33, 34, 39), types); // VPS, SPS, PPS and x265's SEI
    assertArrayEquals(new byte[] {0, 0, 0, 1}, Arrays.copyOf(csd, 4));
    assertNull(video.format.get("csd-1"));
  }

  @Test
  public void webmOpusHasItsHeaderAsConfig() throws Exception {
    List<MediaFiles.Track> tracks = MediaFiles.read(fixture("tone-1s.webm"));
    assertEquals(1, tracks.size());
    MediaFiles.Track track = tracks.get(0);
    assertEquals("audio/opus", track.mime());
    assertEquals(48_000, track.format.get("sample-rate"));
    assertEquals(1, track.format.get("channel-count"));
    assertEquals(1_008_000L, track.format.get("durationUs"));
    assertEquals("OpusHead", new String((byte[]) track.format.get("csd-0"), 0, 8));
    // CodecDelay and SeekPreRoll, as native-order nanoseconds.
    assertEquals(6_500_000L, nativeLong(track.format.get("csd-1")));
    assertEquals(80_000_000L, nativeLong(track.format.get("csd-2")));
    // ffprobe: 51 packets, the first 300 bytes.
    assertEquals(51, track.samples.size());
    assertEquals(300, track.samples.get(0).size());
  }

  @Test
  public void matroskaLacedFramesAndUnknownSizedClustersAreRead() throws IOException {
    // One audio track of 20 ms frames, in a segment and a cluster of unknown size, as a live
    // recording writes them: a block of three Xiph-laced frames, one of three EBML-laced frames,
    // one of two fixed-size frames, and a BlockGroup without lacing.
    byte[] track =
        element(
            0xAE,
            element(0xD7, 1),
            element(0x83, 2),
            element(0x86, "A_MPEG/L3".getBytes()),
            element(0x23E383, 20_000_000),
            element(0xE1, element(0x9F, 1)));
    byte[] xiph = concat(new byte[] {(byte) 0x81, 0, 0, 0x02, 2, 10, (byte) 255, 1}, fill(10 + 256 + 7));
    byte[] ebml =
        concat(
            new byte[] {(byte) 0x81, 0, 60, 0x06, 2, (byte) 0x88, (byte) 0xC2}, // 8, then 8 + 3
            fill(8 + 11 + 5));
    byte[] fixed = concat(new byte[] {(byte) 0x81, 0, 120, 0x04, 1}, fill(2 * 6));
    byte[] group = element(0xA0, element(0xA1, concat(new byte[] {(byte) 0x81, 0, (byte) 160, 0}, fill(9))));
    byte[] cluster =
        concat(
            new byte[] {0x1F, 0x43, (byte) 0xB6, 0x75, 0x01, (byte) 0xff, (byte) 0xff, (byte) 0xff,
              (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff},
            element(0xE7, 0),
            element(0xA3, xiph),
            element(0xA3, ebml),
            element(0xA3, fixed),
            group);
    byte[] file =
        concat(
            element(0x1A45DFA3, element(0x4282, "matroska".getBytes())),
            new byte[] {0x18, 0x53, (byte) 0x80, 0x67, 0x01, (byte) 0xff, (byte) 0xff, (byte) 0xff,
              (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff},
            element(0x1654AE6B, track),
            cluster);
    File mkv = File.createTempFile("laced", ".mka");
    mkv.deleteOnExit();
    Files.write(mkv.toPath(), file);

    List<MediaFiles.Track> tracks = MediaFiles.read(mkv.toPath());
    assertEquals(1, tracks.size());
    List<MediaFiles.Sample> samples = tracks.get(0).samples;
    assertEquals("audio/mpeg", tracks.get(0).mime());
    List<Integer> sizes = new java.util.ArrayList<>();
    List<Long> times = new java.util.ArrayList<>();
    for (MediaFiles.Sample sample : samples) {
      sizes.add(sample.size());
      times.add(sample.timeUs());
    }
    assertEquals(List.of(10, 256, 7, 8, 11, 5, 6, 6, 9), sizes);
    assertEquals(
        List.of(0L, 20_000L, 40_000L, 60_000L, 80_000L, 100_000L, 120_000L, 140_000L, 160_000L),
        times);
    // Frames follow each other within their block.
    assertEquals(samples.get(0).offset() + 10, samples.get(1).offset());
    assertEquals(samples.get(3).offset() + 8, samples.get(4).offset());
    // No Duration: the last frame's time stands in.
    assertEquals(160_000L, tracks.get(0).format.get("durationUs"));
  }

  @Test
  public void matroskaPcmHasItsEncodingAndLacedGroupsShareTheirDuration() throws IOException {
    // 24-bit PCM with no DefaultDuration: a BlockGroup of three fixed-laced frames lasting 60 ms.
    byte[] track =
        element(
            0xAE,
            element(0xD7, 1),
            element(0x83, 2),
            element(0x86, "A_PCM/INT/LIT".getBytes()),
            element(
                0xE1,
                element(0x9F, 2),
                element(0x6264, 24),
                // As SBR writes them: the core's rate, then the real one.
                element(0xB5, java.nio.ByteBuffer.allocate(4).putFloat(24_000f).array()),
                element(0x78B5, java.nio.ByteBuffer.allocate(4).putFloat(48_000f).array())));
    byte[] laced = concat(new byte[] {(byte) 0x81, 0, 0, 0x04, 2}, fill(3 * 6));
    byte[] group = element(0xA0, element(0xA1, laced), element(0x9B, 60));
    byte[] file =
        concat(
            element(0x1A45DFA3, element(0x4282, "matroska".getBytes())),
            element(0x18538067, element(0x1654AE6B, track), element(0x1F43B675, element(0xE7, 0), group)));
    File mka = File.createTempFile("pcm", ".mka");
    mka.deleteOnExit();
    Files.write(mka.toPath(), file);

    MediaFiles.Track pcm = MediaFiles.read(mka.toPath()).get(0);
    assertEquals("audio/raw", pcm.mime());
    assertEquals(21, pcm.format.get("pcm-encoding")); // AudioFormat.ENCODING_PCM_24BIT_PACKED
    assertEquals(48_000, pcm.format.get("sample-rate"));
    List<Long> times = new java.util.ArrayList<>();
    for (MediaFiles.Sample sample : pcm.samples) times.add(sample.timeUs());
    assertEquals(List.of(0L, 20_000L, 40_000L), times);
  }

  /** An EBML element: [id] as written (marker bits kept), an 8-byte size, then [parts]. */
  private static byte[] element(int id, byte[]... parts) {
    byte[] body = concat(parts);
    int idLength = id > 0xffffff ? 4 : id > 0xffff ? 3 : id > 0xff ? 2 : 1;
    byte[] out = new byte[idLength + 8 + body.length];
    for (int i = 0; i < idLength; i++) out[i] = (byte) (id >>> (8 * (idLength - 1 - i)));
    out[idLength] = 0x01;
    for (int i = 0; i < 7; i++) out[idLength + 1 + i] = (byte) ((long) body.length >>> (8 * (6 - i)));
    System.arraycopy(body, 0, out, idLength + 8, body.length);
    return out;
  }

  /** An unsigned integer element, in four bytes. */
  private static byte[] element(int id, int value) {
    return element(id, new byte[] {(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value});
  }

  private static byte[] fill(int length) {
    byte[] out = new byte[length];
    Arrays.fill(out, (byte) 0x5a);
    return out;
  }

  /** A silent MPEG-1 layer III frame header: 64 kbps, 44.1 kHz, mono, no padding. */
  private static byte[] mpeg1LayerIiiMono64k() {
    byte[] frame = new byte[144 * 64_000 / 44_100];
    frame[0] = (byte) 0xff;
    frame[1] = (byte) 0xfb; // MPEG-1, layer III, no CRC
    frame[2] = (byte) 0x50; // 64 kbps, 44.1 kHz, no padding
    frame[3] = (byte) 0xc0; // mono
    return frame;
  }

  private static byte[] concat(byte[]... parts) {
    int length = 0;
    for (byte[] part : parts) length += part.length;
    byte[] out = new byte[length];
    int at = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, out, at, part.length);
      at += part.length;
    }
    return out;
  }

  private static long nativeLong(Object csd) {
    return java.nio.ByteBuffer.wrap((byte[]) csd).order(java.nio.ByteOrder.nativeOrder()).getLong();
  }

  private static Path fixture(String name) throws URISyntaxException {
    return Path.of(MediaFilesTest.class.getResource("/media/" + name).toURI());
  }
}
