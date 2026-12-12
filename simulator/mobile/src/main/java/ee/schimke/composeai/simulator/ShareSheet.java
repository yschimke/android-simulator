package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentCallbacks;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;
import java.util.Locale;

/**
 * The phone's share sheet: what a device's {@code com.android.intentresolver} shows when an app
 * shares ({@code Intent.createChooser}, or a {@code SEND} for no one in particular). {@link
 * Handoffs} decides what it lists; this draws it, in a window of its own above the app, as the
 * system's chooser is drawn over the app that opened it.
 *
 * <p>From the top: a preview of what is shared (its title, and the text or how many files), a Copy
 * action, then a grid of the apps that take it, the app's own first. A tap on an app picks it,
 * Copy copies, and Back or a tap on the dimmed app above dismisses the sheet; the {@code share}
 * command answers it the same way. Views carry {@code sim:id/share_*} ids for {@code find} and
 * {@code tap}: {@code share_sheet}, {@code share_preview}, {@code share_copy}, and {@code
 * share_target} for each app, its component as the description, in {@code share_targets}, which
 * scrolls when the apps outgrow the screen. Plain views only, as the rest of
 * the phone's system UI.
 */
final class ShareSheet implements Handoffs.Sheet {

  /** Above the app and the status bar, below the notification shade, as the chooser's activity. */
  private static final int TYPE_SHEET = WindowManager.LayoutParams.TYPE_STATUS_BAR + 16;

  /** Apps in a row of the grid, as the chooser lays them out on a phone. */
  private static final int COLUMNS = 4;

  private final Application app;
  private final Handoffs handoffs;
  private final WindowManager windows;
  private final Context context;
  private Handoffs.Share share;
  private View root;
  private WindowManager.LayoutParams params;

  /** The display size the sheet was laid out for: [width, height] in pixels. */
  private int builtWidth;

  private int builtHeight;

  private ShareSheet(Application app, Handoffs handoffs) {
    this.app = app;
    this.handoffs = handoffs;
    this.windows = SystemWindows.of(app);
    this.context = new ContextThemeWrapper(app, android.R.style.Theme_DeviceDefault_DayNight);
  }

  /** The share sheet on a phone (or tablet), drawing [handoffs]' shares; else null. */
  static ShareSheet create(Application app, Handoffs handoffs) {
    if (FormFactor.current() != FormFactor.PHONE) return null;
    ShareSheet sheet = new ShareSheet(app, handoffs);
    handoffs.sheet(sheet);
    app.registerActivityLifecycleCallbacks(sheet.new Foreground());
    app.registerComponentCallbacks(
        new ComponentCallbacks() {
          @Override
          public void onConfigurationChanged(Configuration newConfig) {
            sheet.followDisplay();
          }

          @Override
          public void onLowMemory() {}
        });
    return sheet;
  }

  /**
   * The app's started activities. When the last one stops (HOME, the launcher, another app over
   * it) the sheet is dismissed: it is a window of the system's, so nothing else would take it off
   * the screen, and the chooser it stands for finishes when its task leaves the foreground.
   */
  private final class Foreground implements Application.ActivityLifecycleCallbacks {
    private int started;

    @Override
    public void onActivityStarted(Activity activity) {
      started++;
    }

    @Override
    public void onActivityStopped(Activity activity) {
      started = Math.max(0, started - 1);
      // A rotation stops and recreates the activity; the chooser outlives that on a device.
      if (started == 0 && share != null && !activity.isChangingConfigurations()) {
        finish("dismissed", null);
      }
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

    @Override
    public void onActivityResumed(Activity activity) {
      // After a rotation recreates the app under the sheet.
      followDisplay();
    }

    @Override
    public void onActivityPaused(Activity activity) {}

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

    @Override
    public void onActivityDestroyed(Activity activity) {}
  }

  @Override
  public void show(Handoffs.Share share) {
    // A second share while one shows replaces it, as a second chooser start does on a device.
    if (this.share != null) handoffs.close(this.share, "dismissed", null);
    this.share = share;
    root = build(share);
    params =
        new WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            TYPE_SHEET,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
    params.gravity = Gravity.TOP | Gravity.START;
    params.setFitInsetsTypes(0);
    params.setTitle("ShareSheet");
    windows.addView(root, params);
  }

  /**
   * Lays the sheet out again for a turned, resized or folded display: Robolectric sizes a {@code
   * MATCH_PARENT} window once, when it is added, so the sheet would keep the old width, and its
   * grid the old cap, as the status bar's {@code followDisplay} explains.
   */
  private void followDisplay() {
    if (root == null || share == null) return;
    android.util.DisplayMetrics metrics = app.getResources().getDisplayMetrics();
    if (metrics.widthPixels == builtWidth && metrics.heightPixels == builtHeight) return;
    windows.removeViewImmediate(root);
    root = build(share);
    windows.addView(root, params);
  }

  @Override
  public Handoffs.Share showing() {
    return share;
  }

  @Override
  public void closed(Handoffs.Share closed) {
    if (closed == share) hide();
  }

  /** Back while the sheet shows dismisses it, before the app hears it; else false. */
  boolean back() {
    if (showing() == null) return false;
    finish("dismissed", null);
    return true;
  }

  boolean open() {
    return showing() != null;
  }

  private void finish(String outcome, Handoffs.Target picked) {
    if (share != null) handoffs.close(share, outcome, picked);
  }

  private void hide() {
    if (root != null) {
      windows.removeViewImmediate(root);
      root = null;
    }
    share = null;
  }

  // ---------------------------------------------------------------------------------------------
  // The views

  private View build(Handoffs.Share share) {
    builtWidth = app.getResources().getDisplayMetrics().widthPixels;
    builtHeight = app.getResources().getDisplayMetrics().heightPixels;
    boolean night =
        (app.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
    int surface = night ? 0xFF211F26 : 0xFFF7F2FA;
    int card = night ? 0xFF2B2930 : 0xFFECE6F0;
    int onSurface = night ? 0xFFE6E0E9 : 0xFF1D1B20;
    int variant = night ? 0xFFCAC4D0 : 0xFF49454F;
    int outline = night ? 0xFF938F99 : 0xFF79747E;

    // The app dimmed behind: a tap there dismisses, as outside a device's sheet.
    FrameLayout scrim = new FrameLayout(context);
    scrim.setBackgroundColor(0x66000000);
    scrim.setOnClickListener(v -> finish("dismissed", null));
    PhoneSystemUi.simId(scrim, "share_scrim");

    LinearLayout panel = new LinearLayout(context);
    panel.setOrientation(LinearLayout.VERTICAL);
    panel.setClickable(true);
    PhoneSystemUi.simId(panel, "share_sheet");
    GradientDrawable background = new GradientDrawable();
    background.setColor(surface);
    float r = dp(28);
    background.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
    panel.setBackground(background);
    panel.setPadding(dp(16), dp(12), dp(16), dp(32));

    View handle = new View(context);
    GradientDrawable pill = new GradientDrawable();
    pill.setColor(outline);
    pill.setCornerRadius(dp(2));
    handle.setBackground(pill);
    LinearLayout.LayoutParams handleParams = new LinearLayout.LayoutParams(dp(32), dp(4));
    handleParams.gravity = Gravity.CENTER_HORIZONTAL;
    handleParams.bottomMargin = dp(16);
    panel.addView(handle, handleParams);

    panel.addView(preview(share, card, onSurface, variant), PhoneSystemUi.wide());

    TextView copy = new TextView(context);
    copy.setText("Copy");
    copy.setTextColor(onSurface);
    copy.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    copy.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    copy.setGravity(Gravity.CENTER);
    copy.setPadding(dp(16), 0, dp(16), 0);
    copy.setCompoundDrawablePadding(dp(8));
    copy.setCompoundDrawablesRelative(new CopyIcon(onSurface), null, null, null);
    GradientDrawable chip = new GradientDrawable();
    chip.setCornerRadius(dp(8));
    chip.setStroke(dp(1), outline);
    copy.setBackground(chip);
    copy.setClickable(true);
    copy.setContentDescription("Copy");
    copy.setOnClickListener(v -> finish("copied", null));
    PhoneSystemUi.simId(copy, "share_copy");
    LinearLayout.LayoutParams copyParams =
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
    copyParams.topMargin = dp(12);
    copyParams.bottomMargin = dp(20);
    panel.addView(copy, copyParams);

    // The apps scroll when there are more rows than fit: the grid gets at most this much of the
    // screen, so the preview and Copy stay in view, as on a device in landscape.
    int maxGrid = app.getResources().getDisplayMetrics().heightPixels * 2 / 5;
    ScrollView apps =
        new ScrollView(context) {
          @Override
          protected void onMeasure(int widthSpec, int heightSpec) {
            // No taller than the panel has left either, so the last row scrolls into view
            // rather than under the screen's edge.
            int cap = maxGrid;
            if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
              cap = Math.min(cap, MeasureSpec.getSize(heightSpec));
            }
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
          }
        };
    apps.setVerticalScrollBarEnabled(true);
    // Shown for as long as the apps outgrow their rows, rather than awoken on each layout and
    // faded on a timer: whether a screenshot caught it mid-fade depended on the machine's speed.
    // A thumb is drawn only when the grid is taller than the rows it has.
    apps.setScrollbarFadingEnabled(false);
    PhoneSystemUi.simId(apps, "share_targets");
    apps.addView(
        grid(share.targets, onSurface, variant),
        new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    panel.addView(apps, PhoneSystemUi.wide());

    FrameLayout.LayoutParams panelParams =
        new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM);
    scrim.addView(panel, panelParams);
    return scrim;
  }

  /** What is shared: the title over the text, or "Sharing N files". */
  private View preview(Handoffs.Share share, int card, int onSurface, int variant) {
    LinearLayout box = new LinearLayout(context);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(dp(16), dp(14), dp(16), dp(14));
    GradientDrawable background = new GradientDrawable();
    background.setColor(card);
    background.setCornerRadius(dp(16));
    box.setBackground(background);
    PhoneSystemUi.simId(box, "share_preview");

    String title = share.title;
    String body = share.text;
    if (body == null) {
      int files = share.fileCount();
      body = files == 1 ? "Sharing 1 file" : files > 1 ? "Sharing " + files + " files" : null;
    }
    if (title == null && body == null) title = "Sharing";
    if (title != null) {
      TextView t = new TextView(context);
      t.setText(title);
      t.setTextColor(onSurface);
      t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
      t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
      t.setMaxLines(2);
      t.setEllipsize(TextUtils.TruncateAt.END);
      box.addView(t, PhoneSystemUi.wide());
    }
    if (body != null) {
      TextView b = new TextView(context);
      b.setText(body);
      b.setTextColor(variant);
      b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
      b.setMaxLines(4);
      b.setEllipsize(TextUtils.TruncateAt.END);
      LinearLayout.LayoutParams params = PhoneSystemUi.wide();
      if (title != null) params.topMargin = dp(4);
      box.addView(b, params);
    }
    box.setContentDescription(body == null ? title : body);
    return box;
  }

  /** The apps, four to a row; or the device's message when none takes what is shared. */
  private View grid(List<Handoffs.Target> targets, int onSurface, int variant) {
    LinearLayout rows = new LinearLayout(context);
    rows.setOrientation(LinearLayout.VERTICAL);
    if (targets.isEmpty()) {
      TextView none = new TextView(context);
      none.setText("No apps can perform this action.");
      none.setTextColor(variant);
      none.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
      none.setGravity(Gravity.CENTER);
      none.setPadding(0, dp(16), 0, dp(16));
      PhoneSystemUi.simId(none, "share_empty");
      rows.addView(none, PhoneSystemUi.wide());
      return rows;
    }
    LinearLayout row = null;
    for (int i = 0; i < targets.size(); i++) {
      if (i % COLUMNS == 0) {
        row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams params = PhoneSystemUi.wide();
        if (i > 0) params.topMargin = dp(16);
        rows.addView(row, params);
      }
      row.addView(target(targets.get(i), onSurface), cell());
    }
    // Pad the last row, so its apps keep their columns. No height: a bare View asked to wrap
    // takes all the height it is offered, which would stretch the sheet to the whole screen.
    for (int i = targets.size() % COLUMNS; i != 0 && i < COLUMNS; i++) {
      row.addView(new View(context), new LinearLayout.LayoutParams(0, 0, 1f));
    }
    return rows;
  }

  private static LinearLayout.LayoutParams cell() {
    return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
  }

  private View target(Handoffs.Target target, int onSurface) {
    LinearLayout cell = new LinearLayout(context);
    cell.setOrientation(LinearLayout.VERTICAL);
    cell.setGravity(Gravity.CENTER_HORIZONTAL);
    cell.setClickable(true);
    cell.setContentDescription(target.component.flattenToShortString());
    cell.setOnClickListener(v -> finish("chosen", target));
    PhoneSystemUi.simId(cell, "share_target");

    Drawable icon = target.standIn ? null : icon(target);
    View avatar;
    if (icon != null) {
      ImageView image = new ImageView(context);
      image.setImageDrawable(icon);
      image.setScaleType(ImageView.ScaleType.FIT_CENTER);
      avatar = image;
    } else {
      avatar = new Monogram(context, target.label);
    }
    cell.addView(avatar, new LinearLayout.LayoutParams(dp(56), dp(56)));

    TextView label = new TextView(context);
    label.setText(target.label);
    label.setTextColor(onSurface);
    label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    label.setGravity(Gravity.CENTER_HORIZONTAL);
    label.setMaxLines(2);
    label.setEllipsize(TextUtils.TruncateAt.END);
    LinearLayout.LayoutParams params = PhoneSystemUi.wide();
    params.topMargin = dp(8);
    cell.addView(label, params);
    return cell;
  }

  /** The app's launcher icon, as the chooser shows it; null when it has none worth showing. */
  private Drawable icon(Handoffs.Target target) {
    try {
      PackageManager manager = app.getPackageManager();
      Drawable icon = manager.getActivityIcon(target.component);
      return icon != null && icon.getIntrinsicWidth() > 1 ? icon : null;
    } catch (PackageManager.NameNotFoundException | RuntimeException e) {
      return null;
    }
  }

  private int dp(float value) {
    return Math.round(value * app.getResources().getDisplayMetrics().density);
  }

  /** A stand-in's icon: a tinted disc with its initial, as a device's placeholder icons. */
  private final class Monogram extends View {
    private final String letter;
    private final Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    Monogram(Context context, String label) {
      super(context);
      this.letter =
          label.isEmpty() ? "?" : label.substring(0, 1).toUpperCase(Locale.ROOT);
      float[] hsv = {(label.hashCode() & 0x7fffffff) % 360, 0.45f, 0.85f};
      disc.setColor(Color.HSVToColor(hsv));
      text.setColor(Color.WHITE);
      text.setTextAlign(Paint.Align.CENTER);
      text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    }

    @Override
    protected void onDraw(Canvas canvas) {
      float w = getWidth();
      float h = getHeight();
      float radius = Math.min(w, h) / 2f;
      canvas.drawCircle(w / 2f, h / 2f, radius, disc);
      text.setTextSize(radius * 0.9f);
      Paint.FontMetrics metrics = text.getFontMetrics();
      canvas.drawText(letter, w / 2f, h / 2f - (metrics.ascent + metrics.descent) / 2f, text);
    }
  }

  /** Two overlapping rounded pages, as Material's content_copy glyph. */
  private final class CopyIcon extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    CopyIcon(int color) {
      paint.setColor(color);
      paint.setStyle(Paint.Style.STROKE);
      paint.setStrokeWidth(dp(1.6f));
      setBounds(0, 0, dp(18), dp(18));
    }

    @Override
    public void draw(Canvas canvas) {
      float s = getBounds().width();
      float r = s * 0.12f;
      canvas.drawRoundRect(s * 0.32f, s * 0.08f, s * 0.92f, s * 0.72f, r, r, paint);
      canvas.drawRoundRect(s * 0.08f, s * 0.30f, s * 0.68f, s * 0.92f, r, r, paint);
    }

    @Override
    public void setAlpha(int alpha) {
      paint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(android.graphics.ColorFilter filter) {
      paint.setColorFilter(filter);
    }

    @Override
    public int getOpacity() {
      return PixelFormat.TRANSLUCENT;
    }

    @Override
    public int getIntrinsicWidth() {
      return dp(18);
    }

    @Override
    public int getIntrinsicHeight() {
      return dp(18);
    }
  }
}
