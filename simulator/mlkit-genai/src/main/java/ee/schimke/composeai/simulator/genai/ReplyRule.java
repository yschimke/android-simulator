package ee.schimke.composeai.simulator.genai;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * An answer kept for every prompt it fits, however often it is asked: {@code {match?, after?,
 * reply}}.
 *
 * <ul>
 *   <li>{@code match}: a regular expression found, ignoring case, in the user's last message. Left
 *       out, any message fits.
 *   <li>{@code after}: the function whose result the model was just given. Left out, the rule
 *       answers the user's message itself, before any function was called.
 *   <li>{@code reply}: as a {@code replies} entry. In its text and its arguments {@code $1} is
 *       {@code match}'s first group, {@code ${title}} the first {@code title} anywhere in the
 *       function's result, and {@code ${title:3}} a list of up to three of them. A rule whose reply
 *       names something the result lacks doesn't fit, so a later rule can answer for it.
 * </ul>
 */
final class ReplyRule {
  private static final Pattern PLACEHOLDER =
      Pattern.compile("\\$(?:(\\d)|\\{([A-Za-z_][A-Za-z0-9_]*)(?::(\\d{1,2}))?\\})");

  private final Pattern match;
  private final String after;
  private final JSONObject reply;

  private ReplyRule(Pattern match, String after, JSONObject reply) {
    this.match = match;
    this.after = after;
    this.reply = reply;
  }

  static ReplyRule parse(JSONObject json) throws JSONException {
    JSONObject reply = json.optJSONObject("reply");
    if (reply == null) throw new IllegalArgumentException("a rule needs a reply");
    Pattern match;
    try {
      match =
          Pattern.compile(
              json.optString("match", ""), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    } catch (PatternSyntaxException e) {
      throw new IllegalArgumentException("a rule's match is a regular expression: " + e.getMessage());
    }
    int groups = match.matcher("").groupCount();
    Matcher used = PLACEHOLDER.matcher(reply.toString());
    while (used.find()) {
      if (used.group(1) != null && Integer.parseInt(used.group(1)) > groups) {
        throw new IllegalArgumentException(
            "a rule's reply uses $" + used.group(1) + ", which its match has no group for");
      }
    }
    return new ReplyRule(match, json.optString("after", ""), reply);
  }

  /** The reply to {@code request}, filled in, or null when this rule doesn't fit it. */
  JSONObject replyTo(JSONObject request) throws JSONException {
    JSONArray messages = request.optJSONArray("messages");
    if (messages == null || messages.length() == 0) return null;
    JSONObject last = messages.getJSONObject(messages.length() - 1);
    boolean result = "tool".equals(last.optString("role"));
    if (result != !after.isEmpty()) return null;
    if (result && !after.equals(functionOf(messages, last.optString("tool_call_id")))) return null;
    Matcher asked = match.matcher(OnDeviceModel.userText(request));
    if (!asked.find()) return null;
    Object given = null;
    if (result) {
      String content = OnDeviceModel.text(last);
      try {
        given = new JSONTokener(content).nextValue();
      } catch (JSONException e) {
        given = content;
      }
    }
    return (JSONObject) fill(reply, asked, given);
  }

  private static String functionOf(JSONArray messages, String callId) {
    for (int i = messages.length() - 1; i >= 0; i--) {
      JSONArray calls = messages.optJSONObject(i).optJSONArray("tool_calls");
      for (int c = 0; calls != null && c < calls.length(); c++) {
        JSONObject call = calls.optJSONObject(c);
        if (!callId.equals(call.optString("id"))) continue;
        JSONObject function = call.optJSONObject("function");
        return function == null ? "" : function.optString("name");
      }
    }
    return "";
  }

  /** {@code value} with its strings' placeholders filled in, or null when one can't be. */
  private static Object fill(Object value, Matcher asked, Object given) throws JSONException {
    if (value instanceof String) return fillText((String) value, asked, given);
    if (value instanceof JSONObject) {
      JSONObject from = (JSONObject) value;
      JSONObject out = new JSONObject();
      JSONArray names = from.names();
      for (int i = 0; names != null && i < names.length(); i++) {
        Object filled = fill(from.get(names.getString(i)), asked, given);
        if (filled == null) return null;
        out.put(names.getString(i), filled);
      }
      return out;
    }
    if (value instanceof JSONArray) {
      JSONArray from = (JSONArray) value;
      JSONArray out = new JSONArray();
      for (int i = 0; i < from.length(); i++) {
        Object filled = fill(from.get(i), asked, given);
        if (filled == null) return null;
        out.put(filled);
      }
      return out;
    }
    return value;
  }

  private static String fillText(String text, Matcher asked, Object given) {
    Matcher at = PLACEHOLDER.matcher(text);
    StringBuffer out = new StringBuffer();
    while (at.find()) {
      String with;
      if (at.group(1) != null) {
        with = asked.group(Integer.parseInt(at.group(1)));
      } else {
        boolean list = at.group(3) != null;
        Set<String> found = new LinkedHashSet<>();
        collect(given, at.group(2), list ? Integer.parseInt(at.group(3)) : 1, found);
        List<String> lines = new ArrayList<>();
        for (String one : found) lines.add(list ? "- " + one : one);
        with = lines.isEmpty() ? null : String.join("\n", lines);
      }
      if (with == null) return null;
      at.appendReplacement(out, Matcher.quoteReplacement(with));
    }
    return at.appendTail(out).toString();
  }

  /** The first {@code most} different values under {@code key}, at any depth, into {@code out}. */
  private static void collect(Object from, String key, int most, Set<String> out) {
    if (from instanceof JSONArray) {
      JSONArray list = (JSONArray) from;
      for (int i = 0; i < list.length() && out.size() < most; i++) {
        collect(list.opt(i), key, most, out);
      }
    } else if (from instanceof JSONObject) {
      JSONObject object = (JSONObject) from;
      Object here = object.opt(key);
      if ((here instanceof String && !((String) here).isEmpty()) || here instanceof Number) {
        if (out.size() < most) out.add(here.toString());
      }
      JSONArray names = object.names();
      for (int i = 0; names != null && i < names.length() && out.size() < most; i++) {
        collect(object.opt(names.optString(i)), key, most, out);
      }
    }
  }
}
