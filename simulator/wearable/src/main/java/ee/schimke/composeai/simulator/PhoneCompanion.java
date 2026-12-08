package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.gms.wearable.Node;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * The phone's Wear OS companion app, as a paired phone has it ({@link WearCompanionApp}): by
 * default the Pixel Watch app ({@code com.google.android.apps.wear.companion}), else Samsung's
 * Galaxy Wearable or the Wear OS app, installed with one launcher activity. {@code
 * NodeClient.getCompanionPackageForNode} names it on the phone, as it does for a real watch, and
 * Horologist's {@code PhoneDataLayerAppHelper} relies on both: {@code startCompanion} launches it
 * ({@code getLaunchIntentForPackage}, so without it every call answered {@code
 * NO_COMPANION_FOUND}, from the phone and from the watch alike), and {@code
 * findWatchToInstallTile} offers the install-tile prompt only for a watch it manages.
 *
 * <p>The activity is the simulator's own, plain views: the watch it is paired with and that it is
 * connected, and the destination of a {@code https://madeby.google.com/wear-companion/navigation}
 * deep link (Horologist's install-tile prompt opens {@code dest=tile_management_add}). Nothing of the real app (setup, watch faces, settings) is simulated.
 */
public final class PhoneCompanion extends Activity {

  /** The Pixel Watch app's deep links ({@code dest=tile_management_add}: the tile editor). */
  static final String LINK_HOST = "madeby.google.com";

  static final String LINK_PATH = "/wear-companion/navigation";

  public PhoneCompanion() {}

  /**
   * Installs [kind]'s package and launcher activity on the phone; nothing for {@link
   * WearCompanionApp.Kind#NONE}.
   */
  static void install(Application app, WearCompanionApp.Kind kind) {
    if (!kind.installed()) return;
    String packageName = kind.packageName;
    String label = kind.label;
    ShadowPackageManager shadow = Shadow.extract(app.getPackageManager());
    ApplicationInfo application = new ApplicationInfo();
    application.packageName = packageName;
    application.name = null;
    application.nonLocalizedLabel = label;
    application.enabled = true;
    application.flags = ApplicationInfo.FLAG_INSTALLED;
    application.sourceDir = app.getApplicationInfo().sourceDir;
    application.publicSourceDir = app.getApplicationInfo().publicSourceDir;
    application.targetSdkVersion = app.getApplicationInfo().targetSdkVersion;

    ActivityInfo activity = new ActivityInfo();
    activity.name = PhoneCompanion.class.getName();
    activity.packageName = packageName;
    activity.applicationInfo = application;
    activity.nonLocalizedLabel = label;
    activity.exported = true;
    activity.enabled = true;
    activity.theme = android.R.style.Theme_Material_Light_NoActionBar;
    activity.configChanges = 0x7fffffff;
    activity.flags |= ActivityInfo.FLAG_HARDWARE_ACCELERATED;

    PackageInfo info = new PackageInfo();
    info.packageName = packageName;
    // Horologist's install-tile prompt needs at least this one, which deep links to tile editing.
    info.versionName = kind.versionName;
    info.applicationInfo = application;
    try {
      // The package first, then its activity: Robolectric indexes a component's intent filters
      // only for one added on its own.
      shadow.installPackage(info);
      ComponentName component = new ComponentName(packageName, activity.name);
      shadow.addActivityIfNotPresent(component);
      shadow.addOrUpdateActivity(activity);
      IntentFilter launcher = new IntentFilter(Intent.ACTION_MAIN);
      launcher.addCategory(Intent.CATEGORY_LAUNCHER);
      shadow.addIntentFilterForActivity(component, launcher);
      // Only the Pixel Watch app takes Horologist's tile-management deep links.
      if (kind != WearCompanionApp.Kind.PIXEL) return;
      IntentFilter links = new IntentFilter(Intent.ACTION_VIEW);
      links.addCategory(Intent.CATEGORY_DEFAULT);
      links.addCategory(Intent.CATEGORY_BROWSABLE);
      links.addDataScheme("https");
      links.addDataAuthority(LINK_HOST, null);
      links.addDataPath(LINK_PATH, android.os.PatternMatcher.PATTERN_PREFIX);
      shadow.addIntentFilterForActivity(component, links);
    } catch (RuntimeException e) {
      // Never fatal: without it, startCompanion answers NO_COMPANION_FOUND as before.
      System.err.println("datalayer: no companion app on the phone: " + e);
    }
  }

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    setTheme(android.R.style.Theme_Material_Light_NoActionBar);
    super.onCreate(savedInstanceState);
    String label = WearCompanionApp.current().label;
    setTitle(label);
    float density = getResources().getDisplayMetrics().density;
    int pad = Math.round(24 * density);
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setGravity(Gravity.CENTER_HORIZONTAL);
    column.setPadding(pad, pad * 2, pad, pad);
    column.setBackgroundColor(Color.WHITE);
    column.addView(text(this, label, 26, 0xFF1F1F1F));
    column.addView(
        text(this, "Simulated Wear OS companion app", 14, 0xFF5F6368));
    DataLayer node = DataLayer.started() ? DataLayer.get() : null;
    java.util.List<Node> watches =
        node != null ? node.connectedNodes() : java.util.Collections.<Node>emptyList();
    android.net.Uri link = getIntent() == null ? null : getIntent().getData();
    String dest = link == null ? null : link.getQueryParameter("dest");
    if (dest != null) {
      column.addView(
          spaced(
              text(
                  this,
                  "tile_management_add".equals(dest) ? "Add a tile to your watch" : dest,
                  18,
                  0xFF0B57D0),
              pad));
    }
    if (watches.isEmpty()) {
      column.addView(spaced(text(this, "No watch connected", 18, 0xFF1F1F1F), pad));
    }
    for (Node watch : watches) {
      column.addView(spaced(text(this, watch.getDisplayName(), 20, 0xFF1F1F1F), pad));
      column.addView(text(this, "Connected · " + watch.getId(), 14, 0xFF146C2E));
    }
    setContentView(column);
  }

  private static TextView spaced(TextView view, int top) {
    view.setPadding(0, top, 0, 0);
    return view;
  }

  private static android.widget.TextView text(
      android.content.Context context, String label, float sp, int color) {
    android.widget.TextView view = new android.widget.TextView(context);
    view.setText(label);
    view.setTextSize(sp);
    view.setTextColor(color);
    return view;
  }
}
