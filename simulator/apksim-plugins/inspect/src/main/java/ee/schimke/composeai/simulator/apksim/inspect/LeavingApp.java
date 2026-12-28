package ee.schimke.composeai.simulator.apksim.inspect;

import android.app.Activity;
import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The web pages the app opened in the browser and what it shared last, kept for a control client to answer: the {@code
 * leaving} command. apksim goes on with each as it does without this, so a caller waiting for a result has its
 * RESULT_CANCELED at once, which is what a browser and a share sheet answer with too.
 */
final class LeavingApp {
  static final String COMMAND = "leaving";
  private static final String USAGE =
      "usage: leaving pages | leaving close ID | leaving share | leaving share dismiss | leaving share copy | leaving share to TARGET | leaving share keep on|off";
  private static final String CUSTOM_TAB = "android.support.customtabs.extra.SESSION";
  private static final int MAX_PAGES = 100;

  private record Page(int id, String url, boolean customTab) {
    JSONObject json() throws JSONException {
      return new JSONObject().put("id", id).put("url", url).put("customTab", customTab);
    }
  }

  private record Target(ComponentName component, String label, boolean own) {
    JSONObject json() throws JSONException {
      return new JSONObject().put("component", component.flattenToShortString()).put("label", label).put("own", own);
    }

    boolean named(String name) {
      return component.flattenToShortString().equals(name) || component.flattenToString().equals(name)
          || component.getPackageName().equals(name) || label.equalsIgnoreCase(name);
    }
  }

  private record Share(int id, Intent chooser, Intent what, String title, String text, List<Uri> files, List<Target> targets) {
    JSONObject json() throws JSONException {
      JSONArray list = new JSONArray();
      for (Target t : targets) list.put(t.json());
      return new JSONObject().put("id", id).put("title", title).put("text", text).put("files", files.size()).put("targets", list);
    }
  }

  private static final List<Page> PAGES = new ArrayList<>();
  private static Share share;
  private static boolean keepShares = true;
  private static int ids;

  private LeavingApp() {}

  /** Hears of each start of an activity, and leaves all of them to apksim. */
  static void started(Application app, Intent intent) {
    if (own(app, intent.getComponent())) return;
    String action = intent.getAction();
    if (Intent.ACTION_VIEW.equals(action)) {
      Uri uri = intent.getData();
      String scheme = uri == null || uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
      if (!scheme.equals("http") && !scheme.equals("https") || handles(app, intent)) return;
      if (PAGES.size() >= MAX_PAGES) PAGES.remove(0);
      PAGES.add(new Page(++ids, uri.toString(), intent.hasExtra(CUSTOM_TAB)));
    } else if (keepShares) {
      boolean chooser = Intent.ACTION_CHOOSER.equals(action);
      Intent what = chooser ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class) : intent;
      if (what == null || !chooser && handles(app, what)) return;
      if (!Intent.ACTION_SEND.equals(what.getAction()) && !Intent.ACTION_SEND_MULTIPLE.equals(what.getAction())) return;
      share = share(app, chooser ? intent : null, what);
    }
  }

  static boolean changesApp(String[] a) {
    return a.length > 2;
  }

  static String command(String[] a, Application app) throws JSONException {
    if (a.length == 2 && a[1].equals("pages")) {
      JSONArray open = new JSONArray();
      for (Page p : PAGES) open.put(p.json());
      return new JSONObject().put("pending", open).toString();
    }
    if (a.length == 3 && a[1].equals("close")) {
      Page closed = PAGES.stream().filter(p -> String.valueOf(p.id).equals(a[2])).findFirst().orElse(null);
      if (closed == null) throw new IllegalArgumentException("no page " + a[2] + " is open in the browser");
      PAGES.remove(closed);
      return closed.json().put("open", PAGES.size()).toString();
    }
    if (a.length < 2 || !a[1].equals("share")) return USAGE;
    if (a.length == 4 && a[2].equals("keep") && (a[3].equals("on") || a[3].equals("off"))) {
      keepShares = a[3].equals("on");
      if (!keepShares) share = null;
    } else if (a.length > 2) {
      Share answered = share;
      if (answered == null) throw new IllegalStateException("the app shares nothing now");
      if (a.length == 3 && a[2].equals("copy")) copy(app, answered);
      else if (a.length == 4 && a[2].equals("to")) to(app, answered, Leaks.plain(a[3]));
      else if (a.length != 3 || !a[2].equals("dismiss")) return USAGE;
      if (share == answered) share = null;  // the target may have shared something in turn
    }
    return new JSONObject().put("keep", keepShares).put("share", share == null ? JSONObject.NULL : share.json()).toString();
  }

  private static Share share(Application app, Intent chooser, Intent what) {
    CharSequence text = what.getCharSequenceExtra(Intent.EXTRA_TEXT);
    CharSequence title = what.getCharSequenceExtra(Intent.EXTRA_TITLE);
    if (title == null && chooser != null) title = chooser.getCharSequenceExtra(Intent.EXTRA_TITLE);
    List<ComponentName> excluded = new ArrayList<>();
    if (chooser != null) {
      ComponentName[] given = chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, ComponentName.class);
      if (given != null) excluded.addAll(Arrays.asList(given));
    }
    List<Target> targets = new ArrayList<>();
    for (ResolveInfo r : app.getPackageManager().queryIntentActivities(what, 0)) {
      if (r.activityInfo == null) continue;
      ComponentName c = new ComponentName(r.activityInfo.packageName, r.activityInfo.name);
      if (excluded.contains(c)) continue;
      CharSequence label = r.loadLabel(app.getPackageManager());
      targets.add(new Target(c, label == null || label.length() == 0 ? c.getPackageName() : label.toString(), own(app, c)));
    }
    return new Share(++ids, chooser, what, title == null ? null : title.toString(), text == null ? null : text.toString(), files(what), targets);
  }

  private static List<Uri> files(Intent what) {
    List<Uri> files = new ArrayList<>();
    if (Intent.ACTION_SEND_MULTIPLE.equals(what.getAction())) {
      List<Uri> many = what.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
      if (many != null) files.addAll(many);
    } else {
      Uri one = what.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
      if (one != null) files.add(one);
    }
    ClipData clip = files.isEmpty() ? what.getClipData() : null;
    for (int i = 0; clip != null && i < clip.getItemCount(); i++) {
      if (clip.getItemAt(i).getUri() != null) files.add(clip.getItemAt(i).getUri());
    }
    return files;
  }

  private static void copy(Application app, Share share) {
    if (share.text == null && share.files.isEmpty()) return;
    app.getSystemService(ClipboardManager.class).setPrimaryClip(share.text != null ? ClipData.newPlainText(share.title, share.text)
        : ClipData.newUri(app.getContentResolver(), share.title, share.files.get(0)));
  }

  /** The chooser's caller hears which was picked; one of the app's own activities is started with what was shared. */
  private static void to(Application app, Share share, String name) {
    Target picked = share.targets.stream().filter(t -> t.named(name)).findFirst().orElseThrow(() -> new IllegalArgumentException(
        "the share sheet lists no " + name + ", but " + share.targets.stream().map(t -> t.component.flattenToShortString()).toList()));
    IntentSender chosen = share.chooser == null ? null
        : share.chooser.getParcelableExtra(Intent.EXTRA_CHOSEN_COMPONENT_INTENT_SENDER, IntentSender.class);
    if (chosen != null) {
      try {
        chosen.sendIntent(app, 0, new Intent().putExtra(Intent.EXTRA_CHOSEN_COMPONENT, picked.component), null, null);
      } catch (IntentSender.SendIntentException cancelled) {
        System.err.println("[apksim] share: the app's chooser callback is cancelled");
      }
    }
    if (picked.own) app.startActivity(new Intent(share.what).setComponent(picked.component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  private static boolean own(Application app, ComponentName component) {
    return component != null && component.getPackageName().equals(app.getPackageName());
  }

  private static boolean handles(Application app, Intent intent) {
    if (intent.getComponent() != null) return false;
    return app.getPackageManager().queryIntentActivities(intent, 0).stream()
        .anyMatch(r -> r.activityInfo != null && r.activityInfo.packageName.equals(app.getPackageName()));
  }
}
