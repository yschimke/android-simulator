package ee.schimke.composeai.simulator.gms.cast;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The virtual receiver fetching what it is loaded with, as the Default Media Receiver's player
 * does: real HTTP requests to the sender's URL, from the receiver's side of the network.
 *
 * <ul>
 *   <li><b>Progressive</b> (MP4, WebM, audio): {@code Range: bytes=0-}, sniffing the first bytes;
 *       then, while it plays, ranges ahead of the playhead in proportion to the stream's duration.
 *   <li><b>HLS</b>: the playlist, the first variant of a master playlist, its {@code EXT-X-MAP} and
 *       key, and segments up to {@link #bufferAheadMs} past the playhead, reloading a playlist that
 *       has no {@code EXT-X-ENDLIST}. A live (or growing {@code EVENT}) playlist is joined three
 *       segments from its end unless the load names a start time. The playlist and every segment
 *       must carry {@code Access-Control-Allow-Origin}: the receiver's player is a web page using
 *       Media Source Extensions. A segment whose bytes are not the declared {@code
 *       hlsSegmentFormat} fails the load.
 *   <li><b>DASH</b>: the manifest, with CORS; its segments are not fetched.
 * </ul>
 *
 * A request that fails (no connection, an HTTP error, a missing CORS header, bytes that are not
 * media) fails the load, as {@code IDLE_REASON_ERROR}; a segment the playhead needs that the
 * playlist does not have yet buffers, until it does.
 *
 * <p>The sender's own address (its simulated Wi-Fi address, which an app serving media to the
 * receiver puts in the URL) is this host: those requests go to the loopback interface.
 */
final class CastReceiver implements Runnable {

  /** What the receiver tells the engine. Called on the receiver's thread. */
  interface Listener {
    /** The media loaded: playback can start at [startMs]; [durationMs] is 0 when unknown. */
    void loaded(CastReceiver receiver, long startMs, long durationMs, boolean live);

    /** The playhead reached the end of what is fetched ([stalled]), or more arrived (![stalled]). */
    void buffering(CastReceiver receiver, boolean stalled);

    /** The stream ended at [durationMs] (a growing playlist got its {@code EXT-X-ENDLIST}). */
    void duration(CastReceiver receiver, long durationMs);

    void failed(CastReceiver receiver, String reason);
  }

  /** One load: what the {@code MediaInfo} said. */
  static final class Request {
    final String url;
    final String contentType;
    final String hlsSegmentFormat;
    final String hlsVideoSegmentFormat;
    final boolean live;
    final long durationMs;
    final long startMs;

    Request(
        String url,
        String contentType,
        String hlsSegmentFormat,
        String hlsVideoSegmentFormat,
        boolean live,
        long durationMs,
        long startMs) {
      this.url = url;
      this.contentType = contentType;
      this.hlsSegmentFormat = hlsSegmentFormat;
      this.hlsVideoSegmentFormat = hlsVideoSegmentFormat;
      this.live = live;
      this.durationMs = durationMs;
      this.startMs = startMs;
    }
  }

  static final long DEFAULT_BUFFER_AHEAD_MS = 10_000L;
  private static final int SNIFF_BYTES = 64 * 1024;
  private static final int MAX_LOG = 40;
  private static final int CONNECT_TIMEOUT_MS = 5_000;
  private static final int READ_TIMEOUT_MS = 20_000;

  final Request request;
  private final Listener listener;
  private final LongSupplier playhead;
  private final Set<String> senderAddresses;
  private final long bufferAheadMs;

  private volatile boolean cancelled;
  private volatile Thread thread;

  // What it did, for `cast` `state`.
  private volatile String kind = "unknown";
  private volatile String status = "loading";
  private volatile String error;
  private volatile String variant;
  private volatile long bufferedMs;
  private final List<String> warnings = new ArrayList<>();
  private final AtomicLong requests = new AtomicLong();
  private final AtomicLong bytes = new AtomicLong();
  private final AtomicLong segments = new AtomicLong();
  private final Deque<JSONObject> log = new ArrayDeque<>();

  CastReceiver(
      Request request,
      Listener listener,
      LongSupplier playhead,
      Collection<String> senderAddresses,
      long bufferAheadMs) {
    this.request = request;
    this.listener = listener;
    this.playhead = playhead;
    this.senderAddresses = Set.copyOf(senderAddresses);
    this.bufferAheadMs = bufferAheadMs > 0 ? bufferAheadMs : DEFAULT_BUFFER_AHEAD_MS;
  }

  void start() {
    Thread t = new Thread(this, "cast-receiver");
    t.setDaemon(true);
    thread = t;
    t.start();
  }

  void cancel() {
    cancelled = true;
    Thread t = thread;
    if (t != null) t.interrupt();
  }

  boolean isCancelled() {
    return cancelled;
  }

  @Override
  public void run() {
    try {
      String type = request.contentType == null ? "" : request.contentType.toLowerCase(Locale.ROOT);
      String path = pathOf(request.url);
      if (type.contains("mpegurl") || path.endsWith(".m3u8")) {
        kind = "hls";
        new Hls().run();
      } else if (type.contains("dash") || path.endsWith(".mpd")) {
        kind = "dash";
        dash();
      } else {
        kind = "progressive";
        progressive();
      }
      if (!cancelled && "loading".equals(status)) status = "loaded";
    } catch (Fail f) {
      fail(f.getMessage());
    } catch (InterruptedException e) {
      // Cancelled: another load, a stop or the session ending.
    } catch (IOException | RuntimeException e) {
      if (!cancelled) fail(describe(e));
    }
  }

  private void loaded(long startMs, long durationMs, boolean live) {
    status = "loaded";
    listener.loaded(this, startMs, durationMs, live);
  }

  private void fail(String reason) {
    if (cancelled) return;
    status = "error";
    error = reason;
    listener.failed(this, reason);
  }

  private static String describe(Throwable e) {
    String message = e.getMessage();
    return e.getClass().getSimpleName() + (message == null ? "" : ": " + message);
  }

  /** A load failure the receiver reports, with its reason. */
  private static final class Fail extends IOException {
    Fail(String message) {
      super(message);
    }
  }

  // ---- Progressive ----

  private void progressive() throws IOException, InterruptedException {
    Response first = get(request.url, "bytes=0-", SNIFF_BYTES, false);
    String container = sniff(first.body);
    if (container == null) {
      throw new Fail(
          "Not media: "
              + request.url
              + " starts with "
              + hex(first.body, 8)
              + (first.contentType == null ? "" : " (" + first.contentType + ")"));
    }
    if (first.status != 206) warn("The server does not answer ranges: the receiver cannot seek");
    long length = first.totalLength;
    long duration = request.durationMs;
    loaded(Math.max(0, request.startMs), 0L, request.live);
    if (first.status != 206 || length <= 0 || duration <= 0) return;
    // Fetch ahead of the playhead, in proportion to the stream's length and duration.
    long fetched = first.body.length;
    while (!cancelled && fetched < length) {
      long want = Math.min(length, (playhead.getAsLong() + bufferAheadMs) * length / duration);
      if (want > fetched) {
        Response next = get(request.url, "bytes=" + fetched + "-", (int) Math.min(want - fetched, 4L << 20), false);
        if (next.body.length == 0) throw new Fail("No bytes at offset " + fetched + " of " + request.url);
        fetched += next.body.length;
      }
      bufferedMs = fetched * duration / length;
      Thread.sleep(500);
    }
    bufferedMs = duration;
  }

  /** The container [head] starts with, or null when it is not media the receiver plays. */
  static String sniff(byte[] head) {
    if (head.length >= 8 && isBox(head, 0)) return "mp4";
    if (head.length >= 4
        && (head[0] & 0xff) == 0x1a
        && (head[1] & 0xff) == 0x45
        && (head[2] & 0xff) == 0xdf
        && (head[3] & 0xff) == 0xa3) {
      return "webm";
    }
    if (head.length >= 3 && head[0] == 'I' && head[1] == 'D' && head[2] == '3') return "mp3";
    if (head.length >= 2 && (head[0] & 0xff) == 0xff && (head[1] & 0xe0) == 0xe0) {
      return (head[1] & 0x06) == 0 ? "aac" : "mp3";
    }
    if (head.length >= 4 && head[0] == 'O' && head[1] == 'g' && head[2] == 'g' && head[3] == 'S') {
      return "ogg";
    }
    if (head.length >= 4 && head[0] == 'f' && head[1] == 'L' && head[2] == 'a' && head[3] == 'C') {
      return "flac";
    }
    if (head.length >= 4 && head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F') {
      return "wav";
    }
    if (isTs(head)) return "ts";
    return null;
  }

  private static final Set<String> MP4_BOXES =
      Set.of("ftyp", "styp", "moof", "moov", "sidx", "mdat", "free", "skip", "emsg", "prft");

  private static boolean isBox(byte[] b, int at) {
    if (b.length < at + 8) return false;
    String type = new String(b, at + 4, 4, StandardCharsets.ISO_8859_1);
    return MP4_BOXES.contains(type);
  }

  private static boolean isTs(byte[] b) {
    if (b.length < 1 || b[0] != 0x47) return false;
    return b.length < 189 || b[188] == 0x47;
  }

  // ---- DASH ----

  private void dash() throws IOException {
    Response manifest = get(request.url, null, Integer.MAX_VALUE, true);
    String text = new String(manifest.body, StandardCharsets.UTF_8);
    if (!text.contains("<MPD")) throw new Fail("Not a DASH manifest: " + request.url);
    warn("DASH: the manifest is checked; its segments are not fetched");
    loaded(Math.max(0, request.startMs), 0L, request.live);
  }

  // ---- HLS ----

  /** A media playlist's segment, at its media sequence number. */
  private static final class Segment {
    final long sequence;
    final String uri;
    final long durationMs;
    long startMs;

    Segment(long sequence, String uri, long durationMs) {
      this.sequence = sequence;
      this.uri = uri;
      this.durationMs = durationMs;
    }
  }

  private static final class MediaPlaylist {
    long targetDurationMs = 6_000;
    long mediaSequence;
    boolean endList;
    String playlistType;
    String mapUri;
    String keyUri;
    final List<Segment> segments = new ArrayList<>();
  }

  private final class Hls {
    private String mediaUrl;
    /** Each segment's start on the receiver's timeline, by media sequence number. */
    private final Map<Long, Long> starts = new LinkedHashMap<>();
    private long timelineEnd = -1;
    private long nextSequence = -1;
    private boolean stalled;
    private String declared;

    void run() throws IOException, InterruptedException {
      declared = declaredFormat();
      // Relative URIs resolve against each playlist's final URL, after any redirect.
      Response first = get(request.url, null, Integer.MAX_VALUE, true);
      String text = playlistText(first, request.url);
      if (text.contains("#EXT-X-STREAM-INF")) {
        String chosen = firstVariant(text, first.url);
        if (chosen == null) throw new Fail("A master playlist with no variant: " + request.url);
        variant = chosen;
        Response media = get(chosen, null, Integer.MAX_VALUE, true);
        text = playlistText(media, chosen);
        mediaUrl = media.url;
      } else {
        mediaUrl = first.url;
      }
      MediaPlaylist playlist = parse(text, mediaUrl);
      place(playlist);
      if (playlist.segments.isEmpty() && playlist.endList) {
        throw new Fail("An HLS playlist with no segments: " + mediaUrl);
      }
      if (playlist.mapUri != null) {
        Response init = get(playlist.mapUri, null, Integer.MAX_VALUE, true);
        if (!isBox(init.body, 0)) {
          throw new Fail("The EXT-X-MAP is not an MP4 initialization segment: " + playlist.mapUri);
        }
      }
      if (playlist.keyUri != null) get(playlist.keyUri, null, Integer.MAX_VALUE, true);

      boolean live = !playlist.endList && !"EVENT".equals(playlist.playlistType) || request.live;
      boolean growing = !playlist.endList;
      long start;
      // Wait for the first segment of a playlist that has none yet.
      while (playlist.segments.isEmpty()) {
        Thread.sleep(reloadDelay(playlist));
        playlist = reload(playlist);
      }
      if (request.startMs >= 0) {
        start = request.startMs;
      } else if (growing) {
        // Join near the live edge: three segments from the end.
        Segment join = playlist.segments.get(Math.max(0, playlist.segments.size() - 3));
        start = join.startMs;
      } else {
        start = 0;
      }
      nextSequence = segmentAt(playlist, start).sequence;
      // The receiver starts once it has a segment or two buffered.
      fetchUpTo(playlist, start + Math.min(bufferAheadMs, 2 * playlist.targetDurationMs));
      long duration = playlist.endList ? timelineEnd : 0L;
      loaded(start, live ? 0L : duration, live);
      follow(playlist);
    }

    private String declaredFormat() {
      String video = lower(request.hlsVideoSegmentFormat);
      String audio = lower(request.hlsSegmentFormat);
      if (video != null) return video.contains("fmp4") ? "fmp4" : "ts";
      if (audio != null) return audio.contains("fmp4") ? "fmp4" : audio.equals("ts") ? "ts" : null;
      return null;
    }

    /** Keeps the buffer [bufferAheadMs] ahead of the playhead until the stream ends or the load is replaced. */
    private void follow(MediaPlaylist playlist) throws IOException, InterruptedException {
      long lastReload = System.currentTimeMillis();
      while (!cancelled) {
        long position = playhead.getAsLong();
        fetchUpTo(playlist, position + bufferAheadMs);
        boolean exhausted = position >= bufferedMs && !playlist.endList;
        if (exhausted != stalled) {
          stalled = exhausted;
          listener.buffering(CastReceiver.this, stalled);
        }
        if (playlist.endList && nextSequence > last(playlist)) return;
        long now = System.currentTimeMillis();
        if (!playlist.endList && now - lastReload >= reloadDelay(playlist)) {
          boolean wasEnded = playlist.endList;
          playlist = reload(playlist);
          lastReload = now;
          if (playlist.endList && !wasEnded && !request.live) {
            listener.duration(CastReceiver.this, timelineEnd);
          }
        }
        Thread.sleep(250);
      }
    }

    private long reloadDelay(MediaPlaylist playlist) {
      return Math.max(500, playlist.targetDurationMs / 2);
    }

    private MediaPlaylist reload(MediaPlaylist old) throws IOException {
      Response response = get(mediaUrl, null, Integer.MAX_VALUE, true);
      MediaPlaylist next = parse(playlistText(response, mediaUrl), response.url);
      if (!next.segments.isEmpty()
          && !old.segments.isEmpty()
          && next.segments.get(next.segments.size() - 1).sequence < last(old)) {
        warn("The playlist went back: media sequence " + next.mediaSequence + " after " + old.mediaSequence);
      }
      place(next);
      return next;
    }

    /** Gives each segment its start on the receiver's timeline, keeping those already placed. */
    private void place(MediaPlaylist playlist) {
      for (Segment s : playlist.segments) {
        Long known = starts.get(s.sequence);
        if (known != null) {
          s.startMs = known;
        } else {
          s.startMs = Math.max(timelineEnd, 0);
          starts.put(s.sequence, s.startMs);
        }
        timelineEnd = Math.max(timelineEnd, s.startMs + s.durationMs);
      }
      if (timelineEnd < 0) timelineEnd = 0;
    }

    private Segment segmentAt(MediaPlaylist playlist, long positionMs) {
      for (Segment s : playlist.segments) {
        if (positionMs < s.startMs + s.durationMs) return s;
      }
      return playlist.segments.get(playlist.segments.size() - 1);
    }

    private long last(MediaPlaylist playlist) {
      return playlist.segments.isEmpty() ? -1 : playlist.segments.get(playlist.segments.size() - 1).sequence;
    }

    /** Fetches the segments from [nextSequence] that start before [untilMs]. */
    private void fetchUpTo(MediaPlaylist playlist, long untilMs) throws IOException {
      for (Segment s : playlist.segments) {
        if (cancelled) return;
        if (s.sequence < nextSequence) continue;
        if (s.startMs >= untilMs) break;
        if (s.sequence > nextSequence) {
          throw new Fail(
              "Segment " + nextSequence + " left the playlist before the receiver fetched it");
        }
        Response segment = get(s.uri, null, Integer.MAX_VALUE, true);
        check(segment.body, s.uri);
        segments.incrementAndGet();
        nextSequence = s.sequence + 1;
        bufferedMs = s.startMs + s.durationMs;
      }
    }

    private void check(byte[] body, String uri) throws Fail {
      if (body.length == 0) throw new Fail("An empty segment: " + uri);
      boolean ts = isTs(body);
      boolean fmp4 = isBox(body, 0);
      boolean packedAudio = !ts && !fmp4 && sniff(body) != null;
      if (!ts && !fmp4 && !packedAudio) {
        throw new Fail("Not a media segment: " + uri + " starts with " + hex(body, 8));
      }
      if ("fmp4".equals(declared) && ts) {
        throw new Fail("The load declares fMP4 segments, but " + uri + " is MPEG-TS");
      }
      if ("ts".equals(declared) && fmp4) {
        throw new Fail("The load declares MPEG-TS segments, but " + uri + " is fMP4");
      }
      if (declared == null && fmp4) {
        warnOnce("fMP4 segments with no hlsVideoSegmentFormat: a receiver assumes MPEG-TS unless it is set");
      }
    }
  }

  private String playlistText(Response response, String url) throws Fail {
    String text = new String(response.body, StandardCharsets.UTF_8);
    if (!text.startsWith("#EXTM3U") && !text.startsWith("﻿#EXTM3U")) {
      throw new Fail("Not an HLS playlist: " + url);
    }
    return text;
  }

  private static String firstVariant(String master, String base) {
    String[] lines = master.split("\\r?\\n");
    for (int i = 0; i < lines.length; i++) {
      if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue;
      for (int j = i + 1; j < lines.length; j++) {
        String line = lines[j].trim();
        if (line.isEmpty() || line.startsWith("#")) continue;
        return resolve(base, line);
      }
    }
    return null;
  }

  private static MediaPlaylist parse(String text, String base) {
    MediaPlaylist p = new MediaPlaylist();
    long sequence = -1;
    long pendingDuration = -1;
    for (String raw : text.split("\\r?\\n")) {
      String line = raw.trim();
      if (line.isEmpty()) continue;
      if (line.startsWith("#EXT-X-TARGETDURATION:")) {
        p.targetDurationMs = (long) (parseDouble(line.substring(22)) * 1000);
      } else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
        p.mediaSequence = (long) parseDouble(line.substring(22));
      } else if (line.startsWith("#EXT-X-PLAYLIST-TYPE:")) {
        p.playlistType = line.substring(21).trim();
      } else if (line.startsWith("#EXT-X-ENDLIST")) {
        p.endList = true;
      } else if (line.startsWith("#EXT-X-MAP:")) {
        String uri = attribute(line, "URI");
        if (uri != null) p.mapUri = resolve(base, uri);
      } else if (line.startsWith("#EXT-X-KEY:")) {
        String method = attribute(line, "METHOD");
        String uri = attribute(line, "URI");
        if (uri != null && !"NONE".equals(method)) p.keyUri = resolve(base, uri);
      } else if (line.startsWith("#EXTINF:")) {
        String value = line.substring(8);
        int comma = value.indexOf(',');
        pendingDuration = (long) (parseDouble(comma >= 0 ? value.substring(0, comma) : value) * 1000);
      } else if (!line.startsWith("#")) {
        if (sequence < 0) sequence = p.mediaSequence;
        p.segments.add(new Segment(sequence++, resolve(base, line), Math.max(0, pendingDuration)));
        pendingDuration = -1;
      }
    }
    return p;
  }

  private static double parseDouble(String s) {
    try {
      return Double.parseDouble(s.trim());
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private static String attribute(String line, String name) {
    int at = line.indexOf(name + "=");
    while (at > 0 && line.charAt(at - 1) != ',' && line.charAt(at - 1) != ':') {
      at = line.indexOf(name + "=", at + 1);
    }
    if (at < 0) return null;
    int start = at + name.length() + 1;
    if (start < line.length() && line.charAt(start) == '"') {
      int end = line.indexOf('"', start + 1);
      return end < 0 ? line.substring(start + 1) : line.substring(start + 1, end);
    }
    int end = line.indexOf(',', start);
    return end < 0 ? line.substring(start) : line.substring(start, end);
  }

  private static String resolve(String base, String ref) {
    try {
      return URI.create(base).resolve(ref.replace(" ", "%20")).toString();
    } catch (IllegalArgumentException e) {
      return ref;
    }
  }

  // ---- HTTP ----

  private static final class Response {
    /** The URL that answered, after any redirect, at the address the request named. */
    String url;

    int status;
    String contentType;
    long totalLength = -1;
    byte[] body;
  }

  /**
   * GETs [url] (with [range], when given), reading at most [limit] bytes; with [cors], the answer
   * must allow the receiver's page to read it.
   */
  private Response get(String url, String range, int limit, boolean cors) throws IOException {
    if (cancelled) throw new Fail("cancelled");
    long started = System.nanoTime();
    JSONObject entry = new JSONObject();
    put(entry, "url", url);
    if (range != null) put(entry, "range", range);
    requests.incrementAndGet();
    HttpURLConnection connection = null;
    try {
      URL target = URI.create(url).toURL();
      String scheme = target.getProtocol();
      if (!"http".equals(scheme) && !"https".equals(scheme)) {
        throw new Fail("The receiver cannot fetch a " + scheme + ": URL: " + url);
      }
      URL connectTo = target;
      boolean local = false;
      if (senderAddresses.contains(target.getHost())) {
        connectTo =
            new URL(target.getProtocol(), "127.0.0.1", target.getPort(), target.getFile());
        local = true;
      } else {
        local = isPrivate(target.getHost());
      }
      connection =
          (HttpURLConnection) (local ? connectTo.openConnection(Proxy.NO_PROXY) : connectTo.openConnection());
      connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
      connection.setReadTimeout(READ_TIMEOUT_MS);
      connection.setInstanceFollowRedirects(true);
      connection.setRequestProperty("User-Agent", USER_AGENT);
      if (cors) connection.setRequestProperty("Origin", ORIGIN);
      if (range != null) connection.setRequestProperty("Range", range);
      int code = connection.getResponseCode();
      put(entry, "status", code);
      Response response = new Response();
      response.url = finalUrl(url, connectTo, connection.getURL());
      if (!response.url.equals(url)) put(entry, "redirectedTo", response.url);
      response.status = code;
      response.contentType = connection.getContentType();
      if (response.contentType != null) put(entry, "contentType", response.contentType);
      if (code >= 400) {
        throw new Fail("HTTP " + code + " for " + url);
      }
      if (cors) {
        String allowed = connection.getHeaderField("Access-Control-Allow-Origin");
        if (allowed == null) {
          throw new Fail(
              "No Access-Control-Allow-Origin on "
                  + url
                  + ": the receiver's player cannot read it across origins");
        }
        if (!allowsReceiver(allowed)) {
          throw new Fail(
              "Access-Control-Allow-Origin on "
                  + url
                  + " is "
                  + allowed.trim()
                  + ", not * or "
                  + ORIGIN
                  + ": the receiver's player cannot read it");
        }
      }
      String contentRange = connection.getHeaderField("Content-Range");
      if (contentRange != null && contentRange.contains("/")) {
        String total = contentRange.substring(contentRange.indexOf('/') + 1).trim();
        if (!total.equals("*")) response.totalLength = (long) parseDouble(total);
      } else if (connection.getContentLengthLong() >= 0) {
        response.totalLength = connection.getContentLengthLong();
      }
      try (InputStream in = connection.getInputStream()) {
        response.body = in.readNBytes(limit);
      }
      bytes.addAndGet(response.body.length);
      put(entry, "bytes", response.body.length);
      return response;
    } catch (Fail f) {
      put(entry, "error", f.getMessage());
      throw f;
    } catch (IOException e) {
      put(entry, "error", describe(e));
      throw new Fail("Could not fetch " + url + ": " + describe(e));
    } finally {
      put(entry, "ms", (System.nanoTime() - started) / 1_000_000);
      if (connection != null) connection.disconnect();
      synchronized (log) {
        log.addLast(entry);
        while (log.size() > MAX_LOG) log.removeFirst();
      }
    }
  }

  /** Whether an {@code Access-Control-Allow-Origin} value lets the receiver's page read the answer. */
  static boolean allowsReceiver(String allowed) {
    String value = allowed.trim();
    return value.equals("*") || value.equalsIgnoreCase(ORIGIN);
  }

  /**
   * The URL that answered [requested]: [answered] after a redirect, with the loopback address the
   * request was sent to ([sentTo]) named as the sender's address again, as the receiver sees it.
   */
  static String finalUrl(String requested, URL sentTo, URL answered) {
    if (answered == null || answered.equals(sentTo)) return requested;
    try {
      URL original = URI.create(requested).toURL();
      if (!sentTo.getHost().equals(original.getHost())
          && answered.getHost().equals(sentTo.getHost())
          && answered.getPort() == sentTo.getPort()) {
        return new URL(answered.getProtocol(), original.getHost(), answered.getPort(), answered.getFile())
            .toString();
      }
    } catch (java.net.MalformedURLException | IllegalArgumentException e) {
      return answered.toString();
    }
    return answered.toString();
  }

  /** The Default Media Receiver's page origin. */
  static final String ORIGIN = "https://www.gstatic.com";

  static final String USER_AGENT =
      "Mozilla/5.0 (X11; Linux aarch64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0"
          + " Safari/537.36 CrKey/1.56.500000 DeviceType/Chromecast";

  private static boolean isPrivate(String host) {
    if (host == null) return false;
    if (host.equals("localhost") || host.endsWith(".local")) return true;
    if (!host.matches("[0-9.]+|\\[?[0-9a-fA-F:]+\\]?")) return false;
    try {
      InetAddress address = InetAddress.getByName(host);
      return address.isLoopbackAddress() || address.isSiteLocalAddress() || address.isLinkLocalAddress();
    } catch (IOException e) {
      return false;
    }
  }

  private static String pathOf(String url) {
    try {
      String path = URI.create(url).getPath();
      return path == null ? "" : path.toLowerCase(Locale.ROOT);
    } catch (IllegalArgumentException e) {
      return "";
    }
  }

  private static String lower(String s) {
    return s == null || s.isEmpty() ? null : s.toLowerCase(Locale.ROOT);
  }

  private static String hex(byte[] b, int n) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < Math.min(n, b.length); i++) {
      sb.append(String.format(Locale.ROOT, "%02x", b[i] & 0xff));
    }
    return b.length == 0 ? "nothing" : sb.toString();
  }

  private void warn(String warning) {
    synchronized (warnings) {
      warnings.add(warning);
    }
  }

  private void warnOnce(String warning) {
    synchronized (warnings) {
      if (!warnings.contains(warning)) warnings.add(warning);
    }
  }

  private static void put(JSONObject o, String key, Object value) {
    try {
      o.put(key, value);
    } catch (JSONException ignored) {
    }
  }

  /** What the receiver fetched, for the {@code cast} command's {@code receiver}. */
  JSONObject describe() throws JSONException {
    JSONObject o =
        new JSONObject()
            .put("url", request.url)
            .put("kind", kind)
            .put("status", status)
            .put("requests", requests.get())
            .put("bytes", bytes.get())
            .put("segments", segments.get())
            .put("bufferedMs", bufferedMs);
    if (variant != null) o.put("variant", variant);
    if (error != null) o.put("error", error);
    synchronized (warnings) {
      o.put("warnings", new JSONArray(warnings));
    }
    JSONArray recent = new JSONArray();
    synchronized (log) {
      for (JSONObject entry : log) recent.put(entry);
    }
    return o.put("log", recent);
  }

  String error() {
    return error;
  }
}
