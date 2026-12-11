package ee.schimke.composeai.simulator;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.FontsContract.Columns;
import java.io.File;
import java.io.FileNotFoundException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A stand-in for Play services' downloadable fonts provider ({@code com.google.android.gms.fonts}),
 * answering from the host's Google Fonts cache ({@link GoogleFontsCache}): a font the cache has, or
 * that the host fetches into it within {@link #WAIT_MILLIS}, is served as on a device; any other is
 * not found ({@code FAIL_REASON_FONT_NOT_FOUND}), and the app falls back as it would offline. With
 * no cache (a host that keeps none), it knows no fonts at all. A test that serves fonts itself does
 * so through a {@code MockContentResolver}, which never reaches this.
 *
 * <p>A query is a {@code FontRequest}'s: a family name alone ({@code Open Sans}), or its
 * parameters ({@code name=Open Sans&weight=700&italic=1&besteffort=true}, as AndroidX's Compose
 * {@code GoogleFont} sends). Each font served gets a file id, opened read-only from the cache.
 */
public final class PlayServicesFontsProvider extends ContentProvider {
  /**
   * How long a query waits for the host to fetch a font it lacks. Requests are made off the main
   * thread ({@code FontsContract}, AndroidX's {@code FontRequestWorker}), and an app's own timeout
   * then falls back.
   */
  static final long WAIT_MILLIS = 5_000;

  private static final String[] COLUMNS = {
    Columns._ID,
    Columns.FILE_ID,
    Columns.TTC_INDEX,
    Columns.VARIATION_SETTINGS,
    Columns.WEIGHT,
    Columns.ITALIC,
    Columns.RESULT_CODE,
  };

  private static final AtomicLong NEXT_ID = new AtomicLong(1);
  private static final Map<Long, File> FILES = new ConcurrentHashMap<>();
  private static final Map<File, Long> IDS = new ConcurrentHashMap<>();

  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public Cursor query(
      Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
    MatrixCursor cursor = new MatrixCursor(COLUMNS);
    if (selectionArgs == null || selectionArgs.length == 0 || selectionArgs[0] == null) {
      return cursor;
    }
    Request request = Request.parse(selectionArgs[0]);
    if (request == null) return cursor;
    File font =
        GoogleFontsCache.play(request.family, request.weight, request.italic, WAIT_MILLIS);
    if (font == null) return cursor;
    long id = IDS.computeIfAbsent(font, f -> NEXT_ID.getAndIncrement());
    FILES.put(id, font);
    cursor.addRow(
        new Object[] {
          id, id, 0, null, request.weight, request.italic ? 1 : 0, Columns.RESULT_CODE_OK
        });
    return cursor;
  }

  @Override
  public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
    File font = null;
    try {
      font = FILES.get(Long.parseLong(uri.getLastPathSegment()));
    } catch (NumberFormatException | NullPointerException e) {
      // Not a file id: no file.
    }
    if (font == null) throw new FileNotFoundException("No font: " + uri);
    return ParcelFileDescriptor.open(font, ParcelFileDescriptor.MODE_READ_ONLY);
  }

  @Override
  public String getType(Uri uri) {
    return null;
  }

  @Override
  public Uri insert(Uri uri, ContentValues values) {
    return null;
  }

  @Override
  public int delete(Uri uri, String selection, String[] selectionArgs) {
    return 0;
  }

  @Override
  public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
    return 0;
  }

  /** A {@code FontRequest} query: a family, at a weight (400 unless named), maybe italic. */
  static final class Request {
    final String family;
    final int weight;
    final boolean italic;

    Request(String family, int weight, boolean italic) {
      this.family = family;
      this.weight = weight;
      this.italic = italic;
    }

    static Request parse(String query) {
      String text = query.trim();
      if (!text.contains("=")) return text.isEmpty() ? null : new Request(text, 400, false);
      String family = null;
      int weight = 400;
      boolean italic = false;
      for (String pair : text.split("&")) {
        int eq = pair.indexOf('=');
        if (eq <= 0) continue;
        String key = pair.substring(0, eq).trim().toLowerCase(Locale.ROOT);
        String value = pair.substring(eq + 1).trim();
        switch (key) {
          case "name":
            family = value;
            break;
          case "weight":
            try {
              weight = (int) Float.parseFloat(value);
            } catch (NumberFormatException e) {
              return null;
            }
            break;
          case "italic":
            italic = value.equals("1") || value.equalsIgnoreCase("true") || value.startsWith("1.");
            break;
          default:
            break;
        }
      }
      return family == null || family.isEmpty() ? null : new Request(family, weight, italic);
    }
  }
}
