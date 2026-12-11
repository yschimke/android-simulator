package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Intents that leave the app: the share sheet ({@code ACTION_CHOOSER}, {@code SEND}), a link for
 * the browser, a number for the dialer, an address for email — anything that resolves only to one
 * of {@link SystemApps}, which run nothing. A device opens another app; here the intent is reported
 * as a {@code handoff} event with what it carried, and the app goes on as if the other app had come
 * and gone: a caller waiting for a result gets {@code RESULT_CANCELED}.
 *
 * <p>Content the intent hands over ({@code data}, {@code EXTRA_STREAM}, its clip) is read through
 * the app's own grant, as the receiving app would read it, and copied to {@code
 * /data/local/tmp/handoff/}, whose host path the event names: what the app shared from its {@code
 * FileProvider} can be inspected after.
 *
 * <p>An intent that one of the app's own activities handles is left alone, unless it is a chooser:
 * a device's share sheet lists the app's own targets beside the others, and the event names them
 * ({@code appTargets}) for the agent to start if it wants.
 *
 * <p>On a phone the share sheet is drawn ({@link Sheet}, the mobile module's {@code ShareSheet}):
 * a chooser, or a {@code SEND} no activity of the app takes, opens it over the app and its {@code
 * handoff} event says so ({@code sheet: true}, with the {@code targets} it lists). It stays until
 * a person or the {@code share} command dismisses it, copies the text, or picks a target; then a
 * {@code share} event says which, and only then does a caller waiting for a result hear {@code
 * RESULT_CANCELED}. Picking one of the app's own activities or another installed app starts it,
 * as a device's sheet does; picking a stand-in ({@link SystemApps}) is a {@code handoff} to it.
 * The {@code share} command's {@code policy: handoff} goes back to the bare event.
 */
final class Handoffs {

  /** Draws the share sheet over the app: a phone's, set by the session; else none is drawn. */
  interface Sheet {
    /** Shows [share] over the app. It ends with {@link Handoffs#close}, once. */
    void show(Share share);

    /** The sheet showing, or null. */
    Share showing();

    /** [share] ended (picked, copied or dismissed, by a person or the command): take it down. */
    void closed(Share share);
  }

  /** One app a share sheet lists. */
  static final class Target {
    final ComponentName component;
    final String label;

    /** One of the app's own activities. */
    final boolean own;

    /** A stand-in ({@link SystemApps}): picking it is a {@code handoff}, as it runs nothing. */
    final boolean standIn;

    Target(ComponentName component, String label, boolean own, boolean standIn) {
      this.component = component;
      this.label = label;
      this.own = own;
      this.standIn = standIn;
    }

    JSONObject toJson() {
      return new Protocol.Json()
          .put("component", component.flattenToShortString())
          .put("label", label)
          .put("own", own)
          .put("standIn", standIn)
          .object();
    }
  }

  /** A share sheet's request: what the app shared, and who waits for it to close. */
  static final class Share {
    final int id;

    /** The {@code ACTION_CHOOSER} intent, or null for a bare {@code SEND}. */
    final Intent chooser;

    /** What is shared: the chooser's {@code EXTRA_INTENT}, or the bare {@code SEND}. */
    final Intent target;

    final String title;
    final String text;
    final List<Target> targets;
    final JSONArray files;
    final int requestCode;
    final Activity requester;
    boolean closed;

    Share(
        int id,
        Intent chooser,
        Intent target,
        String title,
        String text,
        List<Target> targets,
        JSONArray files,
        int requestCode,
        Activity requester) {
      this.id = id;
      this.chooser = chooser;
      this.target = target;
      this.title = title;
      this.text = text;
      this.targets = Collections.unmodifiableList(targets);
      this.files = files;
      this.requestCode = requestCode;
      this.requester = requester;
    }

    /** How many files it hands over: the sheet says "Sharing 2 files" for those. */
    int fileCount() {
      return files == null ? 0 : files.length();
    }

    JSONObject toJson() {
      JSONArray list = new JSONArray();
      for (Target t : targets) list.put(t.toJson());
      return new Protocol.Json()
          .put("id", id)
          .put("title", title)
          .put("text", text)
          .put("files", fileCount())
          .put("targets", list)
          .object();
    }
  }

  static final String POLICY_SHEET = "sheet";
  static final String POLICY_HANDOFF = "handoff";

  private final Application app;
  private final Protocol protocol;
  private final Navigator navigator;
  private int sequence;
  private int nextShare = 1;
  private Sheet sheet;
  private String policy = POLICY_SHEET;

  Handoffs(Application app, Protocol protocol, Navigator navigator) {
    this.app = app;
    this.protocol = protocol;
    this.navigator = navigator;
    navigator.addSystemUi(this::handle);
  }

  /** The phone's share sheet, which draws the shares from here on. */
  void sheet(Sheet sheet) {
    this.sheet = sheet;
  }

  private boolean handle(Intent intent, int requestCode, Activity requester) {
    boolean chooser = Intent.ACTION_CHOOSER.equals(intent.getAction());
    @SuppressWarnings("deprecation")
    Intent target = chooser ? intent.getParcelableExtra(Intent.EXTRA_INTENT) : intent;
    String handler;
    JSONArray appTargets = new JSONArray();
    if (chooser) {
      handler = SystemApps.RESOLVER;
      if (target != null) {
        for (ComponentName own : appActivities(target)) appTargets.put(own.flattenToShortString());
      }
    } else {
      if (intent.getComponent() != null) {
        handler = intent.getComponent().getPackageName();
        if (!SystemApps.isSystemApp(handler)) return false;
      } else {
        if (!appActivities(intent).isEmpty()) return false;
        // A SEND for no one in particular is the share sheet's, however many apps take it: a
        // device asks which (the resolver), and Messages and email take SEND too.
        handler = isSend(intent) ? SystemApps.RESOLVER : systemHandler(intent);
        if (handler == null) return false;
      }
    }
    boolean drawn =
        sheet != null
            && POLICY_SHEET.equals(policy)
            && SystemApps.RESOLVER.equals(handler)
            && (chooser ? target != null : isSend(intent));
    Protocol.Json event =
        new Protocol.Json()
            .put("action", intent.getAction())
            .put("handler", handler)
            .put("intent", Intents.toJson(target != null ? target : intent))
            .put("requestCode", requestCode)
            .put("answer", requestCode >= 0 ? "RESULT_CANCELED" : null);
    if (chooser) {
      CharSequence title = intent.getCharSequenceExtra(Intent.EXTRA_TITLE);
      event.put("title", title == null ? null : title.toString()).put("appTargets", appTargets);
    }
    String text = null;
    JSONArray files = null;
    if (target != null) {
      CharSequence shared = target.getCharSequenceExtra(Intent.EXTRA_TEXT);
      text = shared == null ? null : shared.toString();
      files = copyShared(target);
      event.put("text", text);
      event.put("files", files);
    }
    if (!drawn) {
      protocol.event("handoff", event.object());
      cancel(requester, requestCode);
      return true;
    }
    Intent shared = chooser ? target : intent;
    Share share =
        new Share(
            nextShare++,
            chooser ? intent : null,
            shared,
            title(chooser ? intent : null, shared),
            text,
            targets(chooser ? intent : null, shared),
            files,
            requestCode,
            requester);
    JSONArray listed = new JSONArray();
    for (Target t : share.targets) listed.put(t.toJson());
    // Until the sheet closes, nobody has answered: a caller for a result still waits.
    event.put("answer", null).put("sheet", true).put("shareId", share.id).put("targets", listed);
    protocol.event("handoff", event.object());
    sheet.show(share);
    return true;
  }

  private void cancel(Activity requester, int requestCode) {
    if (requester != null && requestCode >= 0 && navigator.isRunning(requester)) {
      navigator.deliverResult(requester, requestCode, Activity.RESULT_CANCELED, null);
    }
  }

  private static boolean isSend(Intent intent) {
    return Intent.ACTION_SEND.equals(intent.getAction())
        || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction());
  }

  /** The preview's title: the shared intent's {@code EXTRA_TITLE}, as Android 10+ shows it. */
  private static String title(Intent chooser, Intent shared) {
    CharSequence title = shared.getCharSequenceExtra(Intent.EXTRA_TITLE);
    if (title == null && chooser != null) title = chooser.getCharSequenceExtra(Intent.EXTRA_TITLE);
    return title == null ? null : title.toString();
  }

  /**
   * The apps a sheet lists for [shared]: every activity that takes it but the resolver itself, the
   * app's own first, then by label, less the chooser's {@code EXTRA_EXCLUDE_COMPONENTS}.
   */
  List<Target> targets(Intent chooser, Intent shared) {
    Set<ComponentName> excluded = new LinkedHashSet<>();
    if (chooser != null) {
      android.os.Parcelable[] list =
          chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS);
      if (list != null) {
        for (android.os.Parcelable p : list) {
          if (p instanceof ComponentName) excluded.add((ComponentName) p);
        }
      }
    }
    Intent query = new Intent(shared).setComponent(null);
    PackageManager manager = app.getPackageManager();
    List<Target> own = new ArrayList<>();
    List<Target> others = new ArrayList<>();
    Set<ComponentName> seen = new LinkedHashSet<>();
    for (ResolveInfo info : manager.queryIntentActivities(query, 0)) {
      if (info.activityInfo == null) continue;
      String pkg = info.activityInfo.packageName;
      if (SystemApps.RESOLVER.equals(pkg)) continue;
      ComponentName component = new ComponentName(pkg, info.activityInfo.name);
      if (excluded.contains(component) || !seen.add(component)) continue;
      CharSequence label;
      try {
        label = info.loadLabel(manager);
      } catch (RuntimeException e) {
        label = null;
      }
      String name = label == null || label.length() == 0 ? pkg : label.toString();
      boolean mine = pkg.equals(app.getPackageName());
      Target t = new Target(component, name, mine, SystemApps.isSystemApp(pkg));
      (mine ? own : others).add(t);
    }
    others.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
    own.addAll(others);
    return own;
  }

  /** The share command: the policy, the sheet showing, or an answer to it. */
  JSONObject command(String name, JSONObject c) throws JSONException {
    if (!"share".equals(name)) return null;
    if (c.has("policy")) {
      String wanted = c.getString("policy").trim();
      if (!POLICY_SHEET.equals(wanted) && !POLICY_HANDOFF.equals(wanted)) {
        throw new IllegalArgumentException("share policy is sheet or handoff, not " + wanted);
      }
      policy = wanted;
    }
    Share showing = sheet == null ? null : sheet.showing();
    if (c.has("answer")) {
      if (showing == null) throw new IllegalStateException("no share sheet is showing");
      String answer = c.getString("answer").trim();
      switch (answer.toLowerCase(Locale.ROOT)) {
        case "dismiss":
        case "cancel":
          close(showing, "dismissed", null);
          break;
        case "copy":
          close(showing, "copied", null);
          break;
        default:
          Target picked = find(showing, answer);
          if (picked == null) {
            throw new IllegalArgumentException(
                "the share sheet lists no " + answer + ": answer dismiss, copy, or a target");
          }
          close(showing, "chosen", picked);
      }
      showing = null;
    }
    return new Protocol.Json()
        .put("policy", policy)
        .put("drawn", sheet != null)
        .put("sheet", showing == null ? null : showing.toJson())
        .object();
  }

  /** The target [answer] names: its component, its package or its label. */
  private static Target find(Share share, String answer) {
    for (Target t : share.targets) {
      if (t.component.flattenToShortString().equals(answer)
          || t.component.flattenToString().equals(answer)) {
        return t;
      }
    }
    for (Target t : share.targets) {
      if (t.component.getPackageName().equals(answer) || t.label.equalsIgnoreCase(answer)) {
        return t;
      }
    }
    return null;
  }

  /**
   * Ends [share], as the sheet closing does: [outcome] is {@code dismissed}, {@code copied} or
   * {@code chosen} ([picked]). A {@code share} event says which; the chooser's {@code
   * EXTRA_CHOSEN_COMPONENT_INTENT_SENDER} hears a pick, and a caller for a result {@code
   * RESULT_CANCELED}, as a device's sheet answers.
   */
  void close(Share share, String outcome, Target picked) {
    if (share.closed) return;
    share.closed = true;
    if (sheet != null) sheet.closed(share);
    if ("copied".equals(outcome)) copy(share);
    protocol.event(
        "share",
        new Protocol.Json()
            .put("shareId", share.id)
            .put("outcome", outcome)
            .put("target", picked == null ? null : picked.component.flattenToShortString())
            .put("requestCode", share.requestCode)
            .put("answer", share.requestCode >= 0 ? "RESULT_CANCELED" : null)
            .object());
    if (picked != null) {
      chosen(share, picked);
      start(share, picked);
    }
    cancel(share.requester, share.requestCode);
  }

  /** Copy: the shared text, or the first file's URI, as the primary clip. */
  private void copy(Share share) {
    ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
    if (clipboard == null) return;
    if (share.text != null) {
      clipboard.setPrimaryClip(ClipData.newPlainText(share.title, share.text));
      return;
    }
    // EXTRA_STREAM is one Uri for SEND and a list for SEND_MULTIPLE; a share may carry its files
    // only as ClipData.
    Set<Uri> uris = sharedUris(share.target);
    if (!uris.isEmpty()) {
      Uri first = uris.iterator().next();
      clipboard.setPrimaryClip(ClipData.newUri(app.getContentResolver(), share.title, first));
    }
  }

  /** The chooser's callback for the pick ({@code EXTRA_CHOSEN_COMPONENT}), if it asked for one. */
  private void chosen(Share share, Target picked) {
    if (share.chooser == null) return;
    IntentSender sender =
        share.chooser.getParcelableExtra(Intent.EXTRA_CHOSEN_COMPONENT_INTENT_SENDER);
    if (sender == null) return;
    try {
      sender.sendIntent(
          app,
          0,
          new Intent().putExtra(Intent.EXTRA_CHOSEN_COMPONENT, picked.component),
          null,
          null);
    } catch (IntentSender.SendIntentException | RuntimeException e) {
      protocol.event(
          "error",
          new Protocol.Json()
              .put("kind", "share")
              .put("message", "the chooser's IntentSender failed: " + e)
              .object());
    }
  }

  /** Opens [picked] with what was shared: a stand-in is a handoff to it, as it runs nothing. */
  private void start(Share share, Target picked) {
    Intent intent = new Intent(share.target).setComponent(picked.component);
    if (picked.standIn) {
      protocol.event(
          "handoff",
          new Protocol.Json()
              .put("action", intent.getAction())
              .put("handler", picked.component.getPackageName())
              .put("intent", Intents.toJson(intent))
              .put("requestCode", -1)
              .put("answer", null)
              .put("text", share.text)
              .put("files", share.files)
              .put("via", "shareSheet")
              .put("shareId", share.id)
              .object());
      return;
    }
    // As the sheet starts it: a new task, the shared content's grants with it.
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    try {
      app.startActivity(intent);
    } catch (RuntimeException e) {
      protocol.event(
          "error",
          new Protocol.Json()
              .put("kind", "share")
              .put("intent", Intents.toJson(intent))
              .put("message", String.valueOf(e))
              .object());
    }
  }

  /** The app's own activities that handle [intent]. */
  private List<ComponentName> appActivities(Intent intent) {
    List<ComponentName> own = new ArrayList<>();
    if (intent.getComponent() != null) {
      if (intent.getComponent().getPackageName().equals(app.getPackageName())) {
        own.add(intent.getComponent());
      }
      return own;
    }
    for (ResolveInfo info : app.getPackageManager().queryIntentActivities(intent, 0)) {
      if (info.activityInfo != null && info.activityInfo.packageName.equals(app.getPackageName())) {
        own.add(new ComponentName(info.activityInfo.packageName, info.activityInfo.name));
      }
    }
    return own;
  }

  /** The system app that would take [intent], or null when none does. */
  private String systemHandler(Intent intent) {
    for (ResolveInfo info : app.getPackageManager().queryIntentActivities(intent, 0)) {
      if (info.activityInfo != null && SystemApps.isSystemApp(info.activityInfo.packageName)) {
        return info.activityInfo.packageName;
      }
    }
    return null;
  }

  /** The content URIs [intent] hands over, each copied out; one that cannot be read says why. */
  private JSONArray copyShared(Intent intent) {
    Set<Uri> uris = sharedUris(intent);
    JSONArray files = new JSONArray();
    if (uris.isEmpty()) return files;
    File dir =
        new File(
            Environment.getExternalStorageDirectory().getParentFile(),
            "local-tmp/handoff/" + (++sequence));
    dir.mkdirs();
    for (Uri uri : uris) files.put(copy(uri, dir));
    return files;
  }

  /** The content URIs [intent] hands over: its data, EXTRA_STREAM (one or a list) and its clip. */
  private static Set<Uri> sharedUris(Intent intent) {
    Set<Uri> uris = new LinkedHashSet<>();
    Uri data = intent.getData();
    if (data != null && "content".equals(data.getScheme())) uris.add(data);
    Object stream = intent.getExtras() == null ? null : intent.getExtras().get(Intent.EXTRA_STREAM);
    if (stream instanceof Uri) uris.add((Uri) stream);
    if (stream instanceof List) {
      for (Object item : (List<?>) stream) if (item instanceof Uri) uris.add((Uri) item);
    }
    ClipData clip = intent.getClipData();
    if (clip != null) {
      for (int i = 0; i < clip.getItemCount(); i++) {
        Uri uri = clip.getItemAt(i).getUri();
        if (uri != null) uris.add(uri);
      }
    }
    return uris;
  }

  private JSONObject copy(Uri uri, File dir) {
    Protocol.Json json = new Protocol.Json().put("uri", uri.toString());
    String name = displayName(uri);
    json.put("name", name).put("type", app.getContentResolver().getType(uri));
    String base = name == null || name.contains("/") || name.startsWith(".") ? "file" : name;
    // Two shared files of one name (photo.jpg from two folders) keep apart.
    File out = new File(dir, DocumentIds.unique(base, n -> new File(dir, n).exists()));
    try (InputStream in = app.getContentResolver().openInputStream(uri)) {
      if (in == null) throw new java.io.FileNotFoundException("no content for " + uri);
      long size = Files.copy(in, out.toPath(), StandardCopyOption.REPLACE_EXISTING);
      json.put("size", size)
          .put("path", "/data/local/tmp/handoff/" + dir.getName() + "/" + out.getName())
          .put("hostPath", out.getPath());
    } catch (Exception e) {
      json.put("error", String.valueOf(e));
    }
    return json.object();
  }

  private String displayName(Uri uri) {
    try (Cursor cursor =
        app.getContentResolver()
            .query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
    } catch (RuntimeException e) {
      // The provider has no name for it; fall back to the path.
    }
    return uri.getLastPathSegment();
  }
}
