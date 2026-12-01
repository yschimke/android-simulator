package ee.schimke.composeai.simulator;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.FontsContract.Columns;

/**
 * A stand-in for Play services' downloadable fonts provider ({@code com.google.android.gms.fonts}):
 * it knows no fonts, so a font request finds the provider, as on a device, and is told the font
 * isn't there ({@code FAIL_REASON_FONT_NOT_FOUND}), and the app falls back as it would offline. A
 * test that serves fonts itself does so through a {@code MockContentResolver}, which never reaches
 * this.
 */
public final class PlayServicesFontsProvider extends ContentProvider {

  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public Cursor query(
      Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
    return new MatrixCursor(
        new String[] {
          Columns._ID,
          Columns.FILE_ID,
          Columns.TTC_INDEX,
          Columns.VARIATION_SETTINGS,
          Columns.WEIGHT,
          Columns.ITALIC,
          Columns.RESULT_CODE,
        });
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
}
