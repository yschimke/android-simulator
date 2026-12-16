package ee.schimke.composeai.simulator.gms.auth;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Play services' account picker for the legacy {@code GoogleSignInClient}, drawn by the simulator
 * over the app under the {@code auth} {@code picker: ask} policy: the device's accounts, each a row
 * to tap, and Cancel. An account that has not signed in to this app before then asks for consent,
 * as Google does on a first sign-in: what Google will share with the app, Cancel and Continue. A
 * returning account signs straight in. A tap, Cancel, Back or the {@code auth} {@code answer}
 * finishes it, and its result is what {@code getSignedInAccountFromIntent} reads. A person in the
 * simulator's window and an agent's {@code tap} answer it the same way.
 */
public final class GoogleAccountPickerActivity extends Activity implements GmsAuth.PickerScreen {

  private final GmsAuth engine;
  private final int requestId;
  private boolean completed;
  private boolean consent;
  private boolean watch;
  private int background;
  private int text;
  private int secondary;
  private int row;

  GoogleAccountPickerActivity(GmsAuth engine, int requestId) {
    this.engine = engine;
    this.requestId = requestId;
  }

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    watch =
        (getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK)
            == Configuration.UI_MODE_TYPE_WATCH;
    background = watch ? Color.BLACK : Color.WHITE;
    text = watch ? Color.WHITE : 0xFF1F1F1F;
    secondary = watch ? 0xFFC4C7C5 : 0xFF444746;
    row = watch ? 0xFF2A2B2E : 0xFFF0F4F9;

    LinearLayout column = column();
    TextView google = label("Google", watch ? 13 : 15, secondary, false);
    column.addView(google, wrap());
    TextView title = label("Choose an account", watch ? 16 : 22, text, true);
    title.setPadding(0, dp(4), 0, 0);
    column.addView(title, wrap());
    String app = appLabel();
    if (app != null) {
      TextView to = label("to continue to " + app, watch ? 12 : 14, secondary, false);
      to.setPadding(0, dp(2), 0, dp(watch ? 8 : 16));
      column.addView(to, wrap());
    }

    JSONArray accounts;
    try {
      accounts = engine.accountsJson();
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    for (int i = 0; i < accounts.length(); i++) {
      JSONObject account = accounts.optJSONObject(i);
      if (account == null) continue;
      column.addView(accountRow(account, text, secondary, row, watch), rowParams());
    }
    if (accounts.length() == 0) {
      TextView none =
          label("No Google account on this device", watch ? 13 : 14, secondary, false);
      none.setPadding(0, dp(8), 0, dp(8));
      column.addView(none, wrap());
    }

    TextView cancel = label("Cancel", watch ? 14 : 15, text, true);
    cancel.setPadding(dp(12), dp(10), dp(12), dp(10));
    cancel.setBackground(rounded(row));
    cancel.setContentDescription("Cancel");
    cancel.setOnClickListener(v -> engine.cancelOnScreen(requestId));
    column.addView(cancel, rowParams());
    show(column);
  }

  /**
   * The consent step for [account], on its first sign-in to this app: "Sign in to <app>", the
   * account, what Google will share, then Cancel and Continue.
   */
  @Override
  public void showConsent(JSONObject account) {
    runOnUiThread(() -> buildConsent(account));
  }

  private void buildConsent(JSONObject account) {
    if (completed) return;
    consent = true;
    String app = appLabel();
    String name = app == null ? "this app" : app;
    LinearLayout column = column();
    column.addView(label("Google", watch ? 13 : 15, secondary, false), wrap());
    TextView title = label("Sign in to " + name, watch ? 16 : 22, text, true);
    title.setSingleLine(false);
    title.setMaxLines(2);
    title.setPadding(0, dp(4), 0, dp(watch ? 8 : 16));
    column.addView(title, wrap());

    View chip = accountRow(account, text, secondary, row, watch);
    chip.setClickable(false);
    chip.setOnClickListener(null);
    column.addView(chip, rowParams());

    StringBuilder shares = new StringBuilder();
    for (int i = 0; i < GmsAuth.CONSENT_SHARES.length; i++) {
      if (i > 0) shares.append(i == GmsAuth.CONSENT_SHARES.length - 1 ? ", and " : ", ");
      shares.append(GmsAuth.CONSENT_SHARES[i]);
    }
    TextView body =
        label(
            "By continuing, Google will share your " + shares + " with " + name + ".",
            watch ? 12 : 14,
            secondary,
            false);
    body.setSingleLine(false);
    body.setEllipsize(null);
    body.setGravity(watch ? Gravity.CENTER : Gravity.START);
    body.setPadding(0, dp(watch ? 8 : 16), 0, dp(watch ? 8 : 16));
    column.addView(
        body,
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    TextView cont = button("Continue", Color.WHITE, 0xFF0B57D0);
    cont.setOnClickListener(v -> engine.consentOnScreen(requestId, true));
    TextView cancel = button("Cancel", watch ? text : 0xFF0B57D0, row);
    cancel.setOnClickListener(v -> engine.consentOnScreen(requestId, false));
    if (watch) {
      column.addView(cont, rowParams());
      column.addView(cancel, rowParams());
    } else {
      LinearLayout buttons = new LinearLayout(this);
      buttons.setOrientation(LinearLayout.HORIZONTAL);
      buttons.setGravity(Gravity.END);
      LinearLayout.LayoutParams gap = wrap();
      gap.setMarginEnd(dp(8));
      buttons.addView(cancel, gap);
      buttons.addView(cont, wrap());
      column.addView(
          buttons,
          new LinearLayout.LayoutParams(
              ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }
    show(column);
  }

  private TextView button(String value, int color, int fill) {
    TextView button = label(value, watch ? 14 : 15, color, true);
    button.setPadding(dp(20), dp(10), dp(20), dp(10));
    button.setBackground(rounded(fill));
    button.setContentDescription(value);
    button.setClickable(true);
    return button;
  }

  private LinearLayout column() {
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setGravity(Gravity.CENTER_HORIZONTAL);
    int side = watch ? (int) (getResources().getDisplayMetrics().widthPixels * 0.12f) : dp(24);
    column.setPadding(side, watch ? dp(28) : dp(32), side, watch ? dp(40) : dp(24));
    return column;
  }

  private void show(View column) {
    ScrollView scroll = new ScrollView(this);
    scroll.setBackgroundColor(background);
    scroll.setFillViewport(true);
    scroll.addView(
        column,
        new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    setContentView(scroll);
  }

  private View accountRow(JSONObject account, int text, int secondary, int fill, boolean watch) {
    String email = account.optString("email");
    String name = account.optString("displayName", email);
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.setPadding(dp(10), dp(8), dp(10), dp(8));
    row.setBackground(rounded(fill));
    row.setClickable(true);
    row.setContentDescription(email);
    row.setOnClickListener(v -> engine.pickOnScreen(requestId, email));

    TextView avatar =
        label(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(), 14, Color.WHITE, true);
    GradientDrawable circle = new GradientDrawable();
    circle.setShape(GradientDrawable.OVAL);
    circle.setColor(avatarColor(email));
    avatar.setBackground(circle);
    int size = dp(watch ? 28 : 36);
    LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(size, size);
    avatarParams.setMarginEnd(dp(10));
    row.addView(avatar, avatarParams);

    LinearLayout names = new LinearLayout(this);
    names.setOrientation(LinearLayout.VERTICAL);
    TextView first = label(name, watch ? 14 : 15, text, true);
    first.setGravity(Gravity.START);
    TextView second = label(email, watch ? 11 : 13, secondary, false);
    second.setGravity(Gravity.START);
    names.addView(first);
    names.addView(second);
    row.addView(
        names,
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    return row;
  }

  private static int avatarColor(String email) {
    int[] colors = {0xFF1A73E8, 0xFFD93025, 0xFF188038, 0xFFE37400, 0xFF9334E6, 0xFF007B83};
    return colors[Math.floorMod(email.hashCode(), colors.length)];
  }

  private String appLabel() {
    try {
      CharSequence label = getPackageManager().getApplicationLabel(getApplicationInfo());
      return label == null ? null : label.toString();
    } catch (RuntimeException e) {
      return null;
    }
  }

  private TextView label(String value, int sp, int color, boolean bold) {
    TextView view = new TextView(this);
    view.setText(value);
    view.setTextColor(color);
    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    view.setGravity(Gravity.CENTER);
    view.setSingleLine(true);
    view.setEllipsize(TextUtils.TruncateAt.END);
    if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
    return view;
  }

  private GradientDrawable rounded(int color) {
    GradientDrawable shape = new GradientDrawable();
    shape.setColor(color);
    shape.setCornerRadius(dp(24));
    return shape;
  }

  private LinearLayout.LayoutParams rowParams() {
    LinearLayout.LayoutParams params =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    params.topMargin = dp(6);
    return params;
  }

  private static LinearLayout.LayoutParams wrap() {
    return new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }

  @Override
  public void onBackPressed() {
    if (consent) {
      engine.consentOnScreen(requestId, false);
    } else {
      engine.cancelOnScreen(requestId);
    }
  }

  /** The outcome, from a tap here, Cancel, Back or the {@code auth} {@code answer}. */
  @Override
  public void complete(int status) {
    if (completed) return;
    completed = true;
    Intent data = new Intent(GmsAuth.ACTION_GOOGLE_SIGN_IN);
    data.putExtra(GmsAuth.EXTRA_SIGN_IN_STATUS, status);
    // An authorize resolution's id goes back with the result, as the picker without a screen's.
    Intent started = getIntent();
    if (started != null && started.hasExtra(GmsAuth.EXTRA_GRANT_REQUEST)) {
      data.putExtra(
          GmsAuth.EXTRA_GRANT_REQUEST, started.getIntExtra(GmsAuth.EXTRA_GRANT_REQUEST, -1));
    }
    setResult(status == 0 ? RESULT_OK : RESULT_CANCELED, data);
    finish();
  }
}
