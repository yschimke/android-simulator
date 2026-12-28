package ee.schimke.composeai.simulator.apksim.appdata;

import android.database.Cursor;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** What the commands share: how their words are written, and rows as JSON. */
final class Words {
  private Words() {}

  /** What was asked is wrong; the message is the answer. */
  static final class Usage extends RuntimeException {
    Usage(String answer) {
      super(answer);
    }
  }

  static String oneLine(Throwable e) {
    return String.valueOf(e.getMessage() == null ? e : e.getMessage()).replaceAll("\\s*\\R\\s*", " ");
  }

  /** `%20` for a space, which ends a word of a command; a `%` with no two digits of hex after it is itself. */
  static String plain(String word) {
    if (word.indexOf('%') < 0) return word;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] b = word.getBytes(StandardCharsets.UTF_8);
    for (int i = 0; i < b.length; i++) {
      int high = i + 2 < b.length && b[i] == '%' ? Character.digit(b[i + 1], 16) : -1, low = high < 0 ? -1 : Character.digit(b[i + 2], 16);
      if (low < 0) {
        out.write(b[i]);
      } else {
        out.write(high << 4 | low);
        i += 2;
      }
    }
    return out.toString(StandardCharsets.UTF_8);
  }

  static String text64(String s, String usage) {
    try {
      return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      throw new Usage(usage);
    }
  }

  static JSONObject rows(Cursor c, int limit, JSONObject o) throws JSONException {
    JSONArray rows = new JSONArray();
    while (rows.length() < limit && c.moveToNext()) {
      JSONArray row = new JSONArray();
      for (int i = 0; i < c.getColumnCount(); i++) {
        row.put(switch (c.getType(i)) {
          case Cursor.FIELD_TYPE_NULL -> JSONObject.NULL;
          case Cursor.FIELD_TYPE_INTEGER -> c.getLong(i);
          case Cursor.FIELD_TYPE_FLOAT -> Double.isFinite(c.getDouble(i)) ? (Object) c.getDouble(i) : String.valueOf(c.getDouble(i));
          case Cursor.FIELD_TYPE_BLOB -> new JSONObject().put("base64", Base64.getEncoder().encodeToString(c.getBlob(i)));
          default -> c.getString(i);
        });
      }
      rows.put(row);
    }
    boolean more = rows.length() == limit && c.moveToNext();
    o.put("columns", new JSONArray(Arrays.asList(c.getColumnNames()))).put("rows", rows);
    return more ? o.put("truncated", true) : o;
  }
}
