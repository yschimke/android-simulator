package ee.schimke.composeai.simulator.gms.phenotype;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import java.util.List;
import java.util.Map;

/**
 * Simulated {@code content://com.google.android.gms.phenotype/<package>} provider.
 *
 * <p>Google apps read Phenotype/Mendel flag snapshots by querying this authority; returning a
 * {@link MatrixCursor} with {@code (key, value)} rows lets unmodified production code receive
 * simulator-controlled overrides and records every queried package/key for flag discovery.
 */
public final class PhenotypeContentProvider extends ContentProvider {

  private final GmsPhenotype store;

  public PhenotypeContentProvider(GmsPhenotype store) {
    this.store = store;
  }

  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public Cursor query(
      Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
    String pkg = packageFromUri(uri);
    store.recordObserved(pkg, null);
    if (selectionArgs != null) {
      for (String arg : selectionArgs) {
        if (arg != null && !arg.isEmpty()) store.recordObserved(pkg, arg);
      }
    }
    MatrixCursor cursor = new MatrixCursor(new String[] {"key", "value"});
    for (Map.Entry<String, Object> e : store.flagsForPackage(pkg).entrySet()) {
      cursor.addRow(new Object[] {e.getKey(), String.valueOf(e.getValue())});
    }
    return cursor;
  }

  @Override
  public String getType(Uri uri) {
    return "vnd.android.cursor.dir/vnd.com.google.android.gms.phenotype";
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

  private static String packageFromUri(Uri uri) {
    if (uri == null) return GmsPhenotype.WILDCARD_PACKAGE;
    List<String> segs = uri.getPathSegments();
    if (segs == null || segs.isEmpty()) return GmsPhenotype.WILDCARD_PACKAGE;
    return segs.get(0);
  }
}
