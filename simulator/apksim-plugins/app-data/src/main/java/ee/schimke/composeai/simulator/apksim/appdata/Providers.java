package ee.schimke.composeai.simulator.apksim.appdata;

import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import java.util.Arrays;
import java.util.Base64;
import java.util.Iterator;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** {@code content}: asks a content provider as the app itself does. */
final class Providers {
  private static final String USAGE = "error: usage: content query|insert|update|delete URI [columns=A:B] [where=W]"
      + " [args=BASE64_OF_A_JSON_ARRAY] [sort=S] [limit=N] [values=BASE64_OF_A_JSON_OBJECT] (%20 for a space in the words after URI)";
  private static final int LIMIT = 200;

  private Providers() {}

  static JSONObject answer(ContentResolver resolver, String[] a) throws JSONException {
    if (a.length < 3) throw new Words.Usage(USAGE);
    String op = a[1];
    Uri uri = Uri.parse(a[2]);  // its own %20 stays one
    String[] columns = null;
    String where = null;
    String[] args = null;
    String sort = null;
    int limit = LIMIT;
    ContentValues values = null;
    for (int i = 3; i < a.length; i++) {
      int at = a[i].indexOf('=');
      String name = at < 0 ? "" : a[i].substring(0, at);
      String value = a[i].substring(at + 1);
      String of = switch (name) {
        case "columns", "sort", "limit" -> "query";
        case "where", "args" -> "query update delete";
        case "values" -> "insert update";
        default -> throw new Words.Usage(USAGE);
      };
      if (!Arrays.asList(of.split(" ")).contains(op)) throw new Words.Usage(USAGE);
      switch (name) {
        case "columns" -> columns = Words.plain(value).split(":");
        case "where" -> where = Words.plain(value);
        case "sort" -> sort = Words.plain(value);
        case "limit" -> {
          if (!value.matches("\\d{1,9}")) throw new Words.Usage(USAGE);
          limit = Integer.parseInt(value);
        }
        case "args" -> args = strings(Words.text64(value, USAGE));
        default -> values = values(Words.text64(value, USAGE));
      }
    }
    if (!op.matches("query|insert|update|delete")) throw new Words.Usage(USAGE);
    if (!provided(resolver, uri)) throw new Words.Usage("error: no provider answers " + uri);
    switch (op) {
      case "query" -> {
        try (Cursor c = resolver.query(uri, columns, where, args, sort)) {
          if (c == null) throw new Words.Usage("error: the provider answered " + uri + " with no cursor");
          return Words.rows(c, limit, new JSONObject().put("count", c.getCount()));
        }
      }
      case "insert" -> {
        if (values == null) throw new Words.Usage(USAGE);
        Uri made = resolver.insert(uri, values);
        return new JSONObject().put("uri", made == null ? JSONObject.NULL : made.toString());
      }
      case "update" -> {
        if (values == null) throw new Words.Usage(USAGE);
        return new JSONObject().put("updated", resolver.update(uri, values, where, args));
      }
      case "delete" -> {
        return new JSONObject().put("deleted", resolver.delete(uri, where, args));
      }
      default -> throw new Words.Usage(USAGE);
    }
  }

  /**
   * Whether a provider answers this URI. Without one Robolectric's resolver makes up an answer (a new row's URI, one row
   * changed), and one with another scheme would be a file of the computer's.
   */
  private static boolean provided(ContentResolver resolver, Uri uri) {
    if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || uri.getAuthority() == null) return false;
    try (ContentProviderClient client = resolver.acquireContentProviderClient(uri)) {
      return client != null;
    }
  }

  private static String[] strings(String json) {
    try {
      JSONArray given = new JSONArray(json);
      String[] all = new String[given.length()];
      for (int i = 0; i < all.length; i++) all[i] = given.isNull(i) ? null : given.getString(i);
      return all;
    } catch (JSONException e) {
      throw new Words.Usage(USAGE);
    }
  }

  /** A number, a string, true, false and null as they are; `{"base64":...}` is a blob. */
  private static ContentValues values(String json) {
    try {
      JSONObject given = new JSONObject(json);
      ContentValues values = new ContentValues();
      for (Iterator<String> names = given.keys(); names.hasNext(); ) {
        String name = names.next();
        Object v = given.get(name);
        if (v == JSONObject.NULL) values.putNull(name);
        else if (v instanceof Boolean b) values.put(name, b);
        else if (v instanceof Integer n) values.put(name, n);
        else if (v instanceof Long n) values.put(name, n);
        else if (v instanceof Number n) values.put(name, n.doubleValue());
        else if (v instanceof JSONObject o) values.put(name, Base64.getDecoder().decode(o.getString("base64")));
        else values.put(name, v.toString());
      }
      return values;
    } catch (JSONException | IllegalArgumentException e) {
      throw new Words.Usage(USAGE);
    }
  }
}
