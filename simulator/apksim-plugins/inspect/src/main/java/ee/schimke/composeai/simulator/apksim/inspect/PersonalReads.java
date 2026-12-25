package ee.schimke.composeai.simulator.apksim.inspect;

import android.net.Uri;
import dev.apksim.plugin.ApksimPlugin;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Which code in the app reads personal data: device and SIM ids, accounts, contacts, calendar, call log, messages,
 * location, the clipboard, the list of installed apps. The `reads` command lists the reads by API and place in the app,
 * with the stack that tells a library's from the app's own, and when the first and the last were, so that a reader can
 * say what came before a consent. The value that was read is in none of it, nor what was looked up.
 *
 * <p>apksim tells the plugin of each call of the methods that its descriptor names ({@link #called}): those in
 * {@link #WATCHED}. What an app reads in attachBaseContext comes before the plugin has its options, so reads are kept from
 * the start, and forgotten by {@link #install} if nobody asked.
 */
final class PersonalReads {
  static final String USAGE = "error: usage: reads [on | off | clear]";

  /** The most places kept, and the stack frames of each. */
  private static final int MAX_KEPT = 500, MAX_FRAMES = 24;

  /** By class, then method: what it reads. A `?` is for {@link #data} to say from the arguments. The descriptor's `calls`. */
  private static final Map<String, Map<String, String>> WATCHED =
      Map.of(
          "android.telephony.TelephonyManager",
          Map.ofEntries(
              Map.entry("getLine1Number", "phone number"),
              Map.entry("getDeviceId", "device id"),
              Map.entry("getImei", "device id"),
              Map.entry("getMeid", "device id"),
              Map.entry("getSubscriberId", "SIM id"),
              Map.entry("getSimSerialNumber", "SIM id"),
              Map.entry("getAllCellInfo", "location"),
              Map.entry("requestCellInfoUpdate", "location"),
              Map.entry("getCellLocation", "location")),
          "android.telephony.SubscriptionManager",
          Map.of("getPhoneNumber", "phone number", "getActiveSubscriptionInfoList", "SIM id"),
          "android.os.Build",
          Map.of("getSerial", "device id"),
          "android.accounts.AccountManager",
          Map.of(
              "getAccounts", "accounts",
              "getAccountsByType", "accounts",
              "getAccountsByTypeForPackage", "accounts",
              "getAccountsByTypeAndFeatures", "accounts"),
          "android.content.ClipboardManager",
          Map.of("getPrimaryClip", "clipboard"),
          "android.location.LocationManager",
          Map.of(
              "getLastKnownLocation", "location",
              "getCurrentLocation", "location",
              "requestLocationUpdates", "location",
              "requestSingleUpdate", "location"),
          "android.app.ApplicationPackageManager",
          Map.of("getInstalledPackages", "installed apps", "getInstalledApplications", "installed apps"),
          "android.provider.Settings$Secure",
          Map.of("getString", "?"),
          "android.content.ContentResolver",
          Map.of("query", "?"),
          "android.content.ContentProviderClient",
          Map.of("query", "?"));

  /** An apksim from before {@code ApksimPlugin.onCall} never calls {@link #called}. */
  private static final boolean HEARS =
      Arrays.stream(ApksimPlugin.class.getMethods()).anyMatch(m -> m.getName().equals("onCall"));

  private static volatile boolean on = true;
  private static final Map<String, Kept> KEPT = new LinkedHashMap<>();

  private PersonalReads() {}

  private static final class Kept {
    final String api, data, detail, thread;
    final List<String> stack;
    final long first = System.currentTimeMillis();
    long last;
    int count;

    Kept(String api, String data, String detail, String thread, List<String> stack) {
      this.api = api;
      this.data = data;
      this.detail = detail;
      this.thread = thread;
      this.stack = stack;
    }
  }

  /** On or off, as the launch asked. */
  static void install(boolean asked) {
    on = asked;
    if (!asked) clear();
  }

  private static void clear() {
    synchronized (KEPT) {
      KEPT.clear();
    }
  }

  /** A call of a method in {@link #WATCHED}, on the caller's thread, before it runs. */
  static void called(String className, String method, Object[] args) {
    if (!on) return;
    Map<String, String> methods = WATCHED.get(className);
    String data = methods == null ? null : methods.get(method);
    if (data == null) return;
    String detail = null;
    if (method.equals("getString")) {
      if (!"android_id".equals(args[1])) return;
      data = "device id";
      detail = "android_id";
    } else if (method.equals("query")) {
      if (!(args[0] instanceof Uri uri) || (data = data(uri)) == null) return;
      detail = "content://" + uri.getAuthority() + path(uri);
    } else if (data.equals("accounts") && args.length > 0 && args[0] instanceof String type) {
      detail = type;
    }
    keep(name(className) + "." + method, data, detail);
  }

  /** As the app writes it: `Secure`, not `Settings$Secure`. */
  private static String name(String className) {
    return className.substring(Math.max(className.lastIndexOf('.'), className.lastIndexOf('$')) + 1);
  }

  private static String data(Uri uri) {
    String authority = uri.getAuthority();
    if (authority == null) return null;
    return switch (authority) {
      case "com.android.contacts", "contacts" -> "contacts";
      case "com.android.calendar" -> "calendar";
      case "call_log" -> "call log";
      case "sms", "mms", "mms-sms" -> "messages";
      default -> null;
    };
  }

  /** What the providers' addresses are made of: anything else may be a name, a number or an id. */
  private static final Set<String> PATHS =
      Set.of(
          "contacts", "data", "phones", "emails", "postals", "contactables", "callables", "raw_contacts", "raw_contact_entities", "groups",
          "groups_summary", "profile", "entities", "photo", "display_photo", "as_vcard", "strequent", "frequent", "directories",
          "status_updates", "settings", "calendars", "events", "instances", "attendees", "reminders", "calendar_alerts",
          "event_entities", "colors", "calls", "inbox", "sent", "draft", "outbox", "conversations", "part");

  /** After one of these comes what the app looks up, whatever word it is. */
  private static final Set<String> LOOKUPS =
      Set.of(
          "filter", "filter_enterprise", "lookup", "lookup_enterprise", "phone_lookup", "phone_lookup_enterprise", "group", "when",
          "whenbyday", "search", "searchbyday");

  /** The path without what the app looks up: a number, a name or an address is itself personal. */
  private static String path(Uri uri) {
    StringBuilder out = new StringBuilder();
    List<String> parts = uri.getPathSegments();
    for (int i = 0; i < parts.size(); i++) {
      String part = parts.get(i);
      boolean lookup = LOOKUPS.contains(part);
      out.append('/').append(lookup || PATHS.contains(part) ? part : "…");
      if (!lookup) continue;
      if (i < parts.size() - 1) out.append("/…");
      break;
    }
    return out.toString();
  }

  private static void keep(String api, String data, String detail) {
    AppStack at = AppStack.of(new Throwable().getStackTrace(), PersonalReads::reports);
    if (at == null) return;
    // One of these that is made of another (getAccounts, of getAccountsByType) is one read, by the name the app calls.
    String called = api;
    for (int i = at.app - 1; i >= 0; i--) {
      String frame = at.stack.get(i);
      int end = frame.indexOf('('), dot = frame.lastIndexOf('.', end);
      Map<String, String> methods = WATCHED.get(frame.substring(0, dot));
      if (methods == null || !methods.containsKey(frame.substring(dot + 1, end))) continue;
      called = name(frame.substring(0, dot)) + frame.substring(dot, end);
      break;
    }
    if (!called.equals(api)) return;
    String key = api + "\n" + detail + "\n" + at.place();
    synchronized (KEPT) {
      Kept k = KEPT.get(key);
      if (k == null) {
        if (KEPT.size() >= MAX_KEPT) return;
        KEPT.put(key, k = new Kept(api, data, detail, Thread.currentThread().getName(), at.first(MAX_FRAMES)));
      }
      k.count++;
      k.last = System.currentTimeMillis();
    }
  }

  /** The plugin's and apksim's own frames, on top of the call. */
  private static boolean reports(String c) {
    return c.startsWith(PersonalReads.class.getPackageName() + ".") || c.equals("dev.apksim.Plugins") || c.startsWith("java.lang.invoke.");
  }

  /** `reads [on | off | clear]`. */
  static String command(String[] a) throws JSONException {
    if (a.length > 2) return USAGE;
    if (!HEARS) return "error: this apksim does not tell plugins which methods the app calls, which `reads` needs";
    switch (a.length == 1 ? "" : a[1]) {
      case "" -> {}
      case "on" -> on = true;
      case "off" -> on = false;
      case "clear" -> clear();
      default -> {
        return USAGE;
      }
    }
    JSONArray reads = new JSONArray();
    synchronized (KEPT) {
      for (Kept k : KEPT.values()) {
        JSONObject o = new JSONObject().put("api", k.api).put("data", k.data);
        if (k.detail != null) o.put("detail", k.detail);
        reads.put(o.put("count", k.count).put("firstMs", k.first).put("lastMs", k.last).put("thread", k.thread)
            .put("stack", new JSONArray(k.stack)));
      }
    }
    return new JSONObject().put("on", on).put("reads", reads).toString();
  }
}
