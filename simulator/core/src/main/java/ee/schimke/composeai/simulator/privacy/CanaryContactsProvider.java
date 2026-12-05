package ee.schimke.composeai.simulator.privacy;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.BaseColumns;
import android.provider.ContactsContract;

/**
 * Lightweight {@link ContentProvider} registered on {@code com.android.contacts} and {@code
 * contacts} when {@code --privacy-canaries} is active, returning a single marked canary contact so
 * apps that query {@link ContactsContract} receive searchable canary values.
 */
final class CanaryContactsProvider extends ContentProvider {

  private final PrivacyCanaries canaries;

  CanaryContactsProvider(PrivacyCanaries canaries) {
    this.canaries = canaries;
  }

  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public Cursor query(
      Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
    String path = uri != null && uri.getPath() != null ? uri.getPath() : "";
    boolean isEmail = path.contains("emails");
    boolean isPhone = path.contains("phones");
    String[] cols =
        projection != null && projection.length > 0
            ? projection
            : new String[] {
              BaseColumns._ID,
              ContactsContract.Contacts.DISPLAY_NAME,
              ContactsContract.CommonDataKinds.Phone.NUMBER,
              ContactsContract.CommonDataKinds.Email.ADDRESS,
              ContactsContract.Data.MIMETYPE,
              ContactsContract.Contacts.HAS_PHONE_NUMBER,
            };
    MatrixCursor cursor = new MatrixCursor(cols);
    Object[] row = new Object[cols.length];
    for (int i = 0; i < cols.length; i++) {
      row[i] = valueForColumn(cols[i], isEmail, isPhone);
    }
    cursor.addRow(row);
    return cursor;
  }

  private Object valueForColumn(String col, boolean isEmail, boolean isPhone) {
    if (col == null) return null;
    return switch (col) {
      case BaseColumns._ID, ContactsContract.Data.CONTACT_ID, ContactsContract.Data.RAW_CONTACT_ID ->
          1L;
      case ContactsContract.Contacts.DISPLAY_NAME,
          ContactsContract.Contacts.DISPLAY_NAME_ALTERNATIVE ->
          canaries.contactName;
      case ContactsContract.CommonDataKinds.Phone.NUMBER ->
          isEmail ? canaries.contactEmail : canaries.contactPhone;
      case ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER -> canaries.contactPhone;
      case ContactsContract.Data.MIMETYPE ->
          isEmail
              ? ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE
              : ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE;
      case ContactsContract.Contacts.HAS_PHONE_NUMBER -> 1;
      case ContactsContract.Contacts.LOOKUP_KEY -> "canary-contact-1";
      default -> isPhone ? canaries.contactPhone : (isEmail ? canaries.contactEmail : "");
    };
  }

  @Override
  public String getType(Uri uri) {
    return ContactsContract.Contacts.CONTENT_TYPE;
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
