package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.media.MediaFiles;
import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowMediaExtractor;

/**
 * Robolectric's {@code MediaExtractor} shadow, reading real files: a path, a {@code file:} or
 * {@code content:} URI, or an {@code http(s)} URL, that {@link MediaFiles} reads (MP3, WAV, MP4 /
 * M4A) has its own tracks, formats and samples, as on a device. A {@code content:} URI is read
 * through the app's {@code ContentResolver}, and a URL is fetched with the request headers given,
 * each into a temporary copy: only once its first bytes show a container {@link MediaFiles} reads,
 * so a live stream is not fetched. Anything else falls back to Robolectric's tracks registered in
 * advance by a test. Added to the shadow map by name, by {@link SimulatorSandbox}.
 */
@Implements(className = "android.media.MediaExtractor")
public class SimulatorShadowMediaExtractor extends ShadowMediaExtractor {

  /** The largest remote or {@code content:} source copied to read. */
  private static final long MAX_COPY_BYTES = 512L << 20;

  /** The file read, or null when Robolectric's registered tracks serve this extractor. */
  private File file;

  /** Whether [file] is this extractor's own copy of a URL or {@code content:} URI, to delete. */
  private boolean copy;

  private List<MediaFiles.Track> tracks;
  private final TreeSet<Integer> selected = new TreeSet<>();

  /** The selected tracks' samples in file order: {track, sample} pairs. */
  private final List<int[]> order = new ArrayList<>();

  private int cursor;

  @Implementation
  @Override
  protected void setDataSource(String path) {
    if (!open(path) && !openUrl(path, null)) super.setDataSource(path);
  }

  @Implementation
  @Override
  protected void setDataSource(String path, Map<String, String> headers) {
    if (!open(path) && !openUrl(path, headers)) super.setDataSource(path, headers);
  }

  @Implementation
  @Override
  protected void setDataSource(Context context, Uri uri, Map<String, String> headers) {
    String scheme = uri == null ? null : uri.getScheme();
    boolean read;
    if (uri == null) read = false;
    else if (scheme == null || "file".equals(scheme)) read = open(uri.getPath());
    else if ("http".equals(scheme) || "https".equals(scheme)) read = openUrl(uri.toString(), headers);
    else read = openContent(context, uri);
    if (!read) super.setDataSource(context, uri, headers);
  }

  /** Reads an {@code http(s)} URL from a copy, sending [headers] as the platform's does. */
  private boolean openUrl(String url, Map<String, String> headers) {
    if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return false;
    try {
      HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
      connection.setConnectTimeout(10_000);
      connection.setReadTimeout(10_000);
      if (headers != null) headers.forEach(connection::setRequestProperty);
      try {
        if (connection.getResponseCode() / 100 != 2) return false;
        long length = connection.getContentLengthLong();
        if (length > MAX_COPY_BYTES) return false;
        try (InputStream in = connection.getInputStream()) {
          return openCopy(in, url);
        }
      } finally {
        connection.disconnect();
      }
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /** Reads a {@code content:} (or {@code android.resource:}) URI through the app's resolver. */
  private boolean openContent(Context context, Uri uri) {
    if (context == null) return false;
    try (InputStream in = context.getContentResolver().openInputStream(uri)) {
      return in != null && openCopy(in, uri.toString());
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /** Copies [in] to a temporary file and reads it, when its first bytes show it can be read. */
  private boolean openCopy(InputStream in, String source) throws IOException {
    byte[] head = in.readNBytes(12);
    if (!MediaFiles.mayRead(head, head.length)) return false;
    File temp = Files.createTempFile("simulator-extractor-", ".media").toFile();
    temp.deleteOnExit();
    boolean read = false;
    try {
      try (OutputStream out = Files.newOutputStream(temp.toPath())) {
        out.write(head);
        byte[] buffer = new byte[64 * 1024];
        long total = head.length;
        for (int n; (n = in.read(buffer)) > 0; ) {
          total += n;
          if (total > MAX_COPY_BYTES) return false;
          out.write(buffer, 0, n);
        }
      }
      read = open(temp.getPath());
      copy = read;
      return read;
    } finally {
      if (!read) temp.delete();
    }
  }

  private boolean open(String path) {
    if (path == null || path.contains("://")) return false;
    File candidate = new File(path);
    if (!candidate.isFile()) return false;
    try {
      List<MediaFiles.Track> read = MediaFiles.read(candidate.toPath());
      if (read == null) return false;
      file = candidate;
      tracks = read;
      return true;
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  @Implementation
  @Override
  protected int getTrackCount() {
    return file == null ? super.getTrackCount() : tracks.size();
  }

  @Implementation
  @Override
  protected MediaFormat getTrackFormat(int index) {
    if (file == null) return super.getTrackFormat(index);
    if (index < 0 || index >= tracks.size()) {
      throw new IllegalArgumentException("No track " + index + " of " + tracks.size());
    }
    MediaFormat format = new MediaFormat();
    for (Map.Entry<String, Object> entry : tracks.get(index).format.entrySet()) {
      Object value = entry.getValue();
      if (value instanceof Integer i) format.setInteger(entry.getKey(), i);
      else if (value instanceof Long l) format.setLong(entry.getKey(), l);
      else if (value instanceof String s) format.setString(entry.getKey(), s);
      else if (value instanceof byte[] b) format.setByteBuffer(entry.getKey(), ByteBuffer.wrap(b));
    }
    return format;
  }

  @Implementation
  @Override
  protected void selectTrack(int index) {
    if (file == null) {
      super.selectTrack(index);
      return;
    }
    if (index < 0 || index >= tracks.size()) throw new IllegalArgumentException("No track " + index);
    selected.add(index);
    reorder(currentTimeUs());
  }

  @Implementation
  @Override
  protected void unselectTrack(int index) {
    if (file == null) {
      super.unselectTrack(index);
      return;
    }
    selected.remove(index);
    reorder(currentTimeUs());
  }

  @Implementation
  @Override
  protected boolean advance() {
    if (file == null) return super.advance();
    if (cursor < order.size()) cursor++;
    return cursor < order.size();
  }

  @Implementation
  @Override
  protected int readSampleData(ByteBuffer byteBuf, int offset) {
    if (file == null) return super.readSampleData(byteBuf, offset);
    byte[] bytes = currentBytes();
    if (bytes == null) return -1;
    if (byteBuf.capacity() - offset < bytes.length) {
      throw new IllegalArgumentException(
          "readSampleData: buffer of " + byteBuf.capacity() + " too small for " + bytes.length);
    }
    // As on a device since API 21: position and limit bracket the sample just read.
    byteBuf.clear();
    byteBuf.position(offset);
    byteBuf.put(bytes);
    byteBuf.limit(offset + bytes.length);
    byteBuf.position(offset);
    return bytes.length;
  }

  @Implementation
  @Override
  protected int getSampleTrackIndex() {
    if (file == null) return super.getSampleTrackIndex();
    return cursor < order.size() ? order.get(cursor)[0] : -1;
  }

  @Implementation
  protected long getSampleTime() {
    if (file == null) return 0;
    MediaFiles.Sample sample = current();
    return sample == null ? -1 : sample.timeUs();
  }

  @Implementation
  protected long getSampleSize() {
    if (file == null) return 0;
    MediaFiles.Sample sample = current();
    if (sample == null) return -1;
    int lengthSize = tracks.get(order.get(cursor)[0]).nalLengthSize;
    // Annex B is the same size when the lengths it replaces were 4 bytes.
    if (lengthSize == 0 || lengthSize == 4) return sample.size();
    byte[] bytes = currentBytes();
    return bytes == null ? -1 : bytes.length;
  }

  @Implementation
  protected int getSampleFlags() {
    if (file == null) return 0;
    MediaFiles.Sample sample = current();
    if (sample == null) return -1;
    return sample.sync() ? MediaExtractor.SAMPLE_FLAG_SYNC : 0;
  }

  @Implementation
  protected void seekTo(long timeUs, int mode) {
    if (file == null) return;
    reorder(syncTime(timeUs, mode));
  }

  /** The sync sample time a seek to [timeUs] lands on, in the first selected track. */
  private long syncTime(long timeUs, int mode) {
    if (selected.isEmpty()) return timeUs;
    return MediaFiles.syncTime(tracks.get(selected.first()).samples, timeUs, mode);
  }

  @Implementation
  protected void release() {
    if (copy && file != null) file.delete();
    copy = false;
    file = null;
    tracks = null;
    selected.clear();
    order.clear();
  }

  /** The current sample's bytes as the platform gives them (AVC and HEVC in Annex B); null at the end. */
  private byte[] currentBytes() {
    MediaFiles.Sample sample = current();
    if (sample == null) return null;
    byte[] bytes = new byte[sample.size()];
    try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
      in.seek(sample.offset());
      in.readFully(bytes);
    } catch (IOException e) {
      return null;
    }
    return MediaFiles.toAnnexB(bytes, tracks.get(order.get(cursor)[0]).nalLengthSize);
  }

  private MediaFiles.Sample current() {
    if (cursor >= order.size()) return null;
    int[] at = order.get(cursor);
    return tracks.get(at[0]).samples.get(at[1]);
  }

  private long currentTimeUs() {
    MediaFiles.Sample sample = current();
    return sample == null ? 0 : sample.timeUs();
  }

  /** Rebuilds the selected tracks' file order and puts the cursor at the first sample from [fromUs]. */
  private void reorder(long fromUs) {
    order.clear();
    for (int track : selected) {
      List<MediaFiles.Sample> samples = tracks.get(track).samples;
      for (int i = 0; i < samples.size(); i++) order.add(new int[] {track, i});
    }
    order.sort(
        Comparator.comparingLong(
            (int[] at) -> tracks.get(at[0]).samples.get(at[1]).offset()));
    cursor = 0;
    while (cursor < order.size() && current().timeUs() < fromUs) cursor++;
  }
}
