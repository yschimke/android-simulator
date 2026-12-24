package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * The car's screen for a Car App Library app: what Android Auto's or Android Automotive OS's
 * templates host draws for it. {@link CarAppHost} drives the app's {@code CarAppService}; this
 * draws each template it returns as plain views — a header with the back action, title and action
 * strip, then the template's rows, grid items, pane or message, and its actions — and sends taps
 * back as the template's click and checked-change delegates. The car's back key is the host's
 * back.
 *
 * <p>Icons and images ({@code CarIcon}) draw in the tint the app gave them, and actions in their
 * background colour. Colour and icon spans in texts and the navigation / map templates' surfaces are
 * left out. A template this does not know shows its class name, and whatever rows or actions it has.
 *
 * <p>Declared to the package manager by {@link #register}, not by any manifest: {@link
 * ApkAppLoader} starts it in place of the launcher when the launch is a car's.
 */
public final class CarHostActivity extends Activity {

  /**
   * The place list's content limit the host reports, the car library's default (its
   * {@code content_limit_place_list}): the simulator's host does not answer {@code
   * ConstraintManager}, so an app reads this, and a host shows no more rows or places than that.
   */
  static final int PLACE_LIST_LIMIT = 6;


  private static final int BACKGROUND = 0xFF0E1114;
  private static final int SURFACE = 0xFF1F242A;
  private static final int ON_SURFACE = 0xFFE8EAED;
  private static final int SECONDARY = 0xFF9AA0A6;
  private static final int ACCENT = 0xFF8AB4F8;

  /** Marks an item's title among its views. */
  private static final String ITEM_TITLE = "car-item-title";
  /** {@code IMAGE_TYPE_LARGE}, the same number for a {@code Row} and a {@code GridItem}. */
  private static final Integer LARGE = 2;

  private CarAppHost host;
  private LinearLayout header;
  private LinearLayout body;
  /** A list's, grid's or section list's own actions, which a host floats over it. */
  private LinearLayout floating;

  public CarHostActivity() {}

  /** Declares this activity to the package manager, as {@code NoAppActivity} is declared. */
  public static ActivityInfo register(android.app.Application application) {
    ActivityInfo info = new ActivityInfo();
    info.name = CarHostActivity.class.getName();
    info.packageName = application.getPackageName();
    info.applicationInfo = application.getApplicationInfo();
    info.exported = false;
    info.enabled = true;
    info.theme = android.R.style.Theme_DeviceDefault_NoActionBar;
    info.configChanges = 0x7fffffff;
    info.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    info.flags |= ActivityInfo.FLAG_HARDWARE_ACCELERATED;
    ShadowPackageManager shadow = Shadow.extract(application.getPackageManager());
    shadow.addOrUpdateActivity(info);
    return info;
  }

  /** Whether the app has a {@code CarAppService} for a car launch to host. */
  public static boolean hosts(android.app.Application application) {
    return CarAppHost.find(application) != null;
  }

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    setTheme(android.R.style.Theme_DeviceDefault_NoActionBar);
    super.onCreate(savedInstanceState);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(BACKGROUND);
    header = new LinearLayout(this);
    header.setOrientation(LinearLayout.HORIZONTAL);
    header.setGravity(Gravity.CENTER_VERTICAL);
    header.setPadding(dp(16), dp(12), dp(16), dp(12));
    root.addView(header, new LinearLayout.LayoutParams(-1, -2));
    ScrollView scroll = new ScrollView(this);
    body = new LinearLayout(this);
    body.setOrientation(LinearLayout.VERTICAL);
    body.setPadding(dp(16), 0, dp(16), dp(16));
    scroll.addView(body, new ViewGroup.LayoutParams(-1, -2));
    FrameLayout content = new FrameLayout(this);
    content.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
    floating = new LinearLayout(this);
    floating.setOrientation(LinearLayout.HORIZONTAL);
    FrameLayout.LayoutParams corner =
        new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
    corner.setMargins(dp(16), dp(16), dp(16), dp(16));
    content.addView(floating, corner);
    root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1f));
    setContentView(root);

    registerBack();

    ComponentName service = CarAppHost.find(getApplication());
    if (service == null) {
      showError("This app has no CarAppService (action " + CarAppHost.SERVICE_ACTION + ")");
      return;
    }
    host =
        new CarAppHost(
            getApplication(),
            Navigator.current(),
            service,
            (template, error) -> {
              if (error != null) showError(error);
              else render(template);
            });
    host.start();
  }

  /**
   * Back for an app that is opted in to back callbacks, as one targeting Android 16 is by default:
   * its activities, this one included, get no {@link #onBackPressed}, and without a callback Back
   * would close the car's screen. The registration is ignored for any other app.
   */
  private void registerBack() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
    getOnBackInvokedDispatcher()
        .registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::onBackPressed);
  }

  @Override
  public void onBackPressed() {
    if (host != null) host.back();
    else super.onBackPressed();
  }

  @Override
  protected void onDestroy() {
    if (host != null) host.stop();
    super.onDestroy();
  }

  // ---------------------------------------------------------------------------------------------
  // Templates

  private void showError(String error) {
    System.err.println("car: " + error);
    clear();
    header.addView(text("Car app error", 22, ON_SURFACE, true));
    body.addView(text(error, 16, SECONDARY, false));
  }

  private void clear() {
    header.removeAllViews();
    body.removeAllViews();
    floating.removeAllViews();
    body.setPadding(dp(16), 0, dp(16), dp(16));
  }

  private void render(Object template) {
    clear();
    if (template instanceof CarAppHost.HostScreen) {
      CarAppHost.HostScreen screen = (CarAppHost.HostScreen) template;
      System.err.println("car: showing the host's " + screen.title);
      TextView back = text("←", 16, ON_SURFACE, true);
      back.setPadding(dp(12), dp(8), dp(12), dp(8));
      back.setOnClickListener(v -> host.back());
      header.addView(back);
      header.addView(
          text(screen.title, 22, ON_SURFACE, true), new LinearLayout.LayoutParams(0, -2, 1f));
      body.addView(text(screen.detail, 18, ON_SURFACE, false));
      TextView end = text(screen.end, 16, ACCENT, true);
      end.setPadding(dp(12), dp(8), dp(12), dp(8));
      end.setBackground(rounded(SURFACE));
      end.setOnClickListener(v -> host.endHostScreen());
      LinearLayout row = new LinearLayout(this);
      row.setPadding(0, dp(8), 0, 0);
      row.addView(end);
      body.addView(row);
      return;
    }
    renderTemplateBody(template, true);
  }

  private void renderTemplateBody(Object template, boolean populateHeader) {
    if (template == null) return;
    String kind = template.getClass().getSimpleName();
    System.err.println("car: showing " + kind);

    if (populateHeader) {
      Object head = get(template, "getHeader");
      Object startAction = get(head, "getStartHeaderAction");
      if (startAction == null) startAction = get(template, "getHeaderAction");
      if (startAction != null) header.addView(action(startAction, true));
      String title = carText(get(head, "getTitle"));
      if (title == null) title = carText(get(template, "getTitle"));
      TextView titleView = text(title != null ? title : "", 22, ON_SURFACE, true);
      header.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1f));
      for (Object end : list(get(head, "getEndHeaderActions"))) header.addView(action(end, false));
      Object strip = get(template, "getActionStrip");
      for (Object a : list(get(strip, "getActions"))) header.addView(action(a, false));
    }

    if (Boolean.TRUE.equals(get(template, "isLoading"))) {
      body.addView(text("Loading…", 18, SECONDARY, false));
    }
    switch (kind) {
      case "ListTemplate":
        items(get(template, "getSingleList"));
        for (Object section : list(get(template, "getSectionedLists"))) {
          String sectionTitle = carText(get(section, "getHeader"));
          if (sectionTitle != null) body.addView(text(sectionTitle, 14, ACCENT, true));
          items(get(section, "getItemList"));
        }
        floatingActions(list(get(template, "getActions")));
        break;
      case "GridTemplate":
        grid(get(template, "getSingleList"));
        floatingActions(list(get(template, "getActions")));
        break;
      case "PaneTemplate":
        Object pane = get(template, "getPane");
        if (Boolean.TRUE.equals(get(pane, "isLoading"))) {
          body.addView(text("Loading…", 18, SECONDARY, false));
        }
        ImageView paneImage = image(get(pane, "getImage"), 160);
        if (paneImage != null) body.addView(paneImage);
        for (Object row : list(get(pane, "getRows"))) body.addView(item(row));
        actions(list(get(pane, "getActions")));
        break;
      case "MessageTemplate":
      case "LongMessageTemplate":
        ImageView messageIcon = image(get(template, "getIcon"), 72);
        if (messageIcon != null) body.addView(messageIcon);
        String message = carText(get(template, "getMessage"));
        if (message != null) body.addView(text(message, 18, ON_SURFACE, false));
        String debug = carText(get(template, "getDebugMessage"));
        if (debug != null) body.addView(text(debug, 14, SECONDARY, false));
        actions(list(get(template, "getActions")));
        actions(list(get(template, "getActionList")));
        break;
      case "PlaceListMapTemplate":
        // The map a host draws beside the list: the anchor and the rows' places, as many as the
        // place list's content limit (what ConstraintManager tells the app), as a host truncates.
        Object places = get(template, "getItemList");
        int shown = Math.min(list(get(places, "getItems")).size(), PLACE_LIST_LIMIT);
        if (shown < list(get(places, "getItems")).size()) {
          System.err.println(
              "car: PlaceListMapTemplate has "
                  + list(get(places, "getItems")).size()
                  + " rows; the host shows the first "
                  + PLACE_LIST_LIMIT
                  + " (ConstraintManager.CONTENT_LIMIT_TYPE_PLACE_LIST)");
        }
        map(get(template, "getAnchor"), places, shown);
        items(places, shown);
        actions(list(get(template, "getActions")));
        break;
      case "TabTemplate":
        renderTabTemplate(template);
        break;
      case "SearchTemplate":
        renderSearchTemplate(template);
        break;
      case "SignInTemplate":
        renderSignInTemplate(template);
        break;
      case "SectionedItemTemplate":
        renderSectionedItemTemplate(template);
        break;
      case "MapWithContentTemplate":
        renderMapWithContentTemplate(template);
        break;
      case "NavigationTemplate":
        renderNavigationTemplate(template);
        break;
      default:
        // A template this host does not draw: its name, and any list or actions it has.
        body.addView(text(kind + " (not drawn by the simulator's car host)", 16, SECONDARY, false));
        items(get(template, "getItemList"));
        items(get(template, "getSingleList"));
        actions(list(get(template, "getActions")));
    }
  }

  private void renderTabTemplate(Object template) {
    List<Object> tabs = list(get(template, "getTabs"));
    String activeId = (String) get(template, "getActiveTabContentId");
    Object delegate = get(template, "getTabCallbackDelegate");
    if (!tabs.isEmpty()) {
      LinearLayout tabBar = new LinearLayout(this);
      tabBar.setOrientation(LinearLayout.HORIZONTAL);
      tabBar.setPadding(0, 0, 0, dp(12));
      for (Object tab : tabs) {
        String id = (String) get(tab, "getContentId");
        String label = carText(get(tab, "getTitle"));
        boolean active = id != null && id.equals(activeId);
        TextView view =
            text(label != null ? label : (id != null ? id : "Tab"), 16, active ? BACKGROUND : ON_SURFACE, active);
        view.setPadding(dp(14), dp(8), dp(14), dp(8));
        view.setBackground(rounded(active ? ACCENT : SURFACE));
        if (iconBeside(view, get(tab, "getIcon"), 20)) {
          // A host draws a tab's icon in the tab's own colour.
          view.setCompoundDrawableTintList(ColorStateList.valueOf(view.getCurrentTextColor()));
        }
        if (delegate != null && id != null) {
          view.setOnClickListener(v -> host.selectTab(delegate, id));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(0, 0, dp(8), 0);
        tabBar.addView(view, lp);
      }
      body.addView(tabBar);
    }
    Object contents = get(template, "getTabContents");
    Object inner = get(contents, "getTemplate");
    if (inner != null) {
      renderTemplateBody(inner, false);
    }
  }

  private void renderSearchTemplate(Object template) {
    String initial = (String) get(template, "getInitialSearchText");
    String hint = (String) get(template, "getSearchHint");
    Object delegate = get(template, "getSearchCallbackDelegate");
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.setPadding(0, 0, 0, dp(12));

    EditText input = new EditText(this);
    input.setTextColor(ON_SURFACE);
    input.setHintTextColor(SECONDARY);
    input.setBackground(rounded(SURFACE));
    input.setPadding(dp(14), dp(10), dp(14), dp(10));
    input.setSingleLine(true);
    if (hint != null) input.setHint(hint);
    if (initial != null) input.setText(initial);
    if (delegate != null) {
      input.addTextChangedListener(
          new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
              host.searchTextChanged(delegate, s == null ? "" : s.toString());
            }
          });
    }
    row.addView(input, new LinearLayout.LayoutParams(0, -2, 1f));

    TextView submit = text("Search", 16, ACCENT, true);
    submit.setPadding(dp(14), dp(10), dp(14), dp(10));
    submit.setBackground(rounded(SURFACE));
    if (delegate != null) {
      submit.setOnClickListener(v -> host.searchSubmitted(delegate, input.getText().toString()));
    }
    LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(-2, -2);
    btnParams.setMargins(dp(8), 0, 0, 0);
    row.addView(submit, btnParams);
    body.addView(row);

    items(get(template, "getItemList"));
  }

  private void renderSignInTemplate(Object template) {
    String instructions = carText(get(template, "getInstructions"));
    if (instructions != null) body.addView(text(instructions, 18, ON_SURFACE, false));
    Object method = get(template, "getSignInMethod");
    if (method != null) {
      String methodKind = method.getClass().getSimpleName();
      switch (methodKind) {
        case "PinSignInMethod":
          String pin = carText(get(method, "getPinCode"));
          if (pin != null) {
            TextView pinView = text(pin, 28, ACCENT, true);
            pinView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            pinView.setPadding(dp(16), dp(12), dp(16), dp(12));
            pinView.setBackground(rounded(SURFACE));
            body.addView(pinView);
          }
          break;
        case "QRCodeSignInMethod":
          Object uri = get(method, "getUri");
          if (uri != null) body.addView(text("QR: " + uri, 16, ACCENT, false));
          break;
        case "ProviderSignInMethod":
          Object providerAction = get(method, "getAction");
          if (providerAction != null) actions(java.util.Collections.singletonList(providerAction));
          break;
        case "InputSignInMethod":
          renderInputSignInMethod(method);
          break;
        default:
          body.addView(text(methodKind, 16, SECONDARY, false));
      }
    }
    String additional = carText(get(template, "getAdditionalText"));
    if (additional != null) body.addView(text(additional, 14, SECONDARY, false));
    actions(list(get(template, "getActions")));
  }

  private void renderInputSignInMethod(Object method) {
    String hint = carText(get(method, "getHint"));
    String defVal = carText(get(method, "getDefaultValue"));
    String error = carText(get(method, "getErrorMessage"));
    Object delegate = get(method, "getInputCallbackDelegate");

    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.setPadding(0, dp(8), 0, dp(8));

    EditText input = new EditText(this);
    input.setTextColor(ON_SURFACE);
    input.setHintTextColor(SECONDARY);
    input.setBackground(rounded(SURFACE));
    input.setPadding(dp(14), dp(10), dp(14), dp(10));
    input.setSingleLine(true);
    // InputSignInMethod.INPUT_TYPE_PASSWORD
    if (Integer.valueOf(2).equals(get(method, "getInputType"))) {
      input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    }
    if (hint != null) input.setHint(hint);
    if (defVal != null) input.setText(defVal);
    if (delegate != null) {
      input.addTextChangedListener(
          new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
              host.inputTextChanged(delegate, s == null ? "" : s.toString());
            }
          });
    }
    row.addView(input, new LinearLayout.LayoutParams(0, -2, 1f));

    TextView submit = text("Submit", 16, ACCENT, true);
    submit.setPadding(dp(14), dp(10), dp(14), dp(10));
    submit.setBackground(rounded(SURFACE));
    if (delegate != null) {
      submit.setOnClickListener(v -> host.inputSubmitted(delegate, input.getText().toString()));
    }
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
    lp.setMargins(dp(8), 0, 0, 0);
    row.addView(submit, lp);
    body.addView(row);

    if (error != null) body.addView(text(error, 14, 0xFFF28B82, false));
  }

  private void renderSectionedItemTemplate(Object template) {
    for (Object section : list(get(template, "getSections"))) {
      String sectionTitle = carText(get(section, "getTitle"));
      if (sectionTitle != null) body.addView(text(sectionTitle, 14, ACCENT, true));
      List<Object> sectionItems = host.readListDelegate(get(section, "getItemsDelegate"));
      if (sectionItems.isEmpty()) {
        String empty = carText(get(section, "getNoItemsMessage"));
        if (empty != null) body.addView(text(empty, 16, SECONDARY, false));
      } else if (isGridItem(sectionItems.get(0))) {
        gridItems(sectionItems);
      } else {
        for (Object item : sectionItems) body.addView(item(item));
      }
    }
    floatingActions(list(get(template, "getActions")));
  }

  private void renderMapWithContentTemplate(Object template) {
    Object content = get(template, "getContentTemplate");
    if (content != null) {
      renderTemplateBody(content, false);
    }
  }

  private void renderNavigationTemplate(Object template) {
    Object navInfo = get(template, "getNavigationInfo");
    if (navInfo != null) {
      String routing = carText(get(navInfo, "getMessage"));
      if (routing != null) body.addView(text(routing, 18, ON_SURFACE, true));
      Object step = get(navInfo, "getCurrentStep");
      ImageView maneuver = image(get(get(step, "getManeuver"), "getIcon"), 72);
      if (maneuver != null) body.addView(maneuver);
      String cue = carText(get(step, "getCue"));
      if (cue != null) body.addView(text(cue, 20, ON_SURFACE, true));
      String road = carText(get(step, "getRoad"));
      if (road != null) body.addView(text(road, 16, SECONDARY, false));
      Object dist = get(navInfo, "getCurrentDistance");
      String formatted = formatDistance(dist);
      if (formatted != null) body.addView(text(formatted, 16, ACCENT, true));
    }
    Object estimate = get(template, "getDestinationTravelEstimate");
    if (estimate != null) {
      String dist = formatDistance(get(estimate, "getRemainingDistance"));
      Object secs = get(estimate, "getRemainingTimeSeconds");
      String dur = secs instanceof Long ? formatDuration((Long) secs) : null;
      String summary =
          dist != null && dur != null
              ? dur + " · " + dist
              : (dur != null ? dur : dist);
      if (summary != null) body.addView(text(summary, 16, SECONDARY, false));
    }
    Object mapStrip = get(template, "getMapActionStrip");
    actions(list(get(mapStrip, "getActions")));
  }

  /**
   * A {@link CarMapView} of [anchor] (a {@code Place}) and the {@code Place} in each of
   * [itemList]'s rows' metadata, labelled with the place's marker label, else the row's number;
   * nothing when there is no place at all.
   */
  private void map(Object anchor, Object itemList, int limit) {
    List<CarMapView.Marker> markers = new ArrayList<>();
    List<Object> rows = list(get(itemList, "getItems"));
    for (int i = 0; i < Math.min(rows.size(), limit); i++) {
      Object row = rows.get(i);
      Object place = get(get(row, "getMetadata"), "getPlace");
      CarMapView.Marker marker =
          marker(place, Integer.toString(i + 1), carText(get(row, "getTitle")), false);
      if (marker != null) markers.add(marker);
    }
    CarMapView.Marker anchorMarker = marker(anchor, null, null, true);
    if (anchorMarker != null) markers.add(0, anchorMarker);
    if (markers.isEmpty()) return;
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(220));
    params.setMargins(0, dp(4), 0, dp(8));
    body.addView(new CarMapView(this, markers), params);
  }

  private static CarMapView.Marker marker(
      Object place, String fallbackLabel, String name, boolean anchor) {
    Object location = get(place, "getLocation");
    if (location == null) return null;
    Object lat = get(location, "getLatitude");
    Object lng = get(location, "getLongitude");
    if (!(lat instanceof Double) || !(lng instanceof Double)) return null;
    String label = carText(get(get(place, "getMarker"), "getLabel"));
    return new CarMapView.Marker(
        (Double) lat, (Double) lng, label != null ? label : fallbackLabel, name, anchor);
  }

  private void items(Object itemList) {
    items(itemList, Integer.MAX_VALUE);
  }

  /** [itemList]'s rows, the first [limit] of them. */
  private void items(Object itemList, int limit) {
    if (itemList == null) return;
    List<Object> all = list(get(itemList, "getItems"));
    List<Object> items = all.size() > limit ? all.subList(0, limit) : all;
    if (items.isEmpty()) {
      String empty = carText(get(itemList, "getNoItemsMessage"));
      if (empty != null) body.addView(text(empty, 16, SECONDARY, false));
    }
    // A selectable list (ItemList.Builder.setOnSelectedListener): its rows have no click of their
    // own, and a tap selects the row's index through the list's delegate. The host marks the new
    // selection itself, as the ItemList contract has it, whether or not the app invalidates.
    Object onSelected = get(itemList, "getOnSelectedDelegate");
    Object selectedIndex = get(itemList, "getSelectedIndex");
    List<TextView> titles = new ArrayList<>();
    List<String> labels = new ArrayList<>();
    for (int i = 0; i < items.size(); i++) {
      View row = item(items.get(i));
      if (onSelected != null) {
        int index = i;
        TextView title = row.findViewWithTag(ITEM_TITLE);
        titles.add(title);
        labels.add(title.getText().toString());
        row.setOnClickListener(
            v -> {
              markSelected(titles, labels, index);
              host.select(onSelected, index);
            });
      }
      body.addView(row);
    }
    if (onSelected != null) {
      markSelected(titles, labels, selectedIndex instanceof Integer ? (Integer) selectedIndex : 0);
    }
  }

  /** A selectable list's rows, `(•)` on [selected] and `( )` on the others. */
  private static void markSelected(List<TextView> titles, List<String> labels, int selected) {
    for (int i = 0; i < titles.size(); i++) {
      titles.get(i).setText((i == selected ? "(•) " : "( ) ") + labels.get(i));
    }
  }

  private void grid(Object itemList) {
    if (itemList == null) return;
    List<Object> items = list(get(itemList, "getItems"));
    if (items.isEmpty()) {
      String empty = carText(get(itemList, "getNoItemsMessage"));
      if (empty != null) body.addView(text(empty, 16, SECONDARY, false));
    }
    gridItems(items);
  }

  private void gridItems(List<Object> items) {
    int columns = 4;
    LinearLayout row = null;
    for (int i = 0; i < items.size(); i++) {
      if (i % columns == 0) {
        row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams across = new LinearLayout.LayoutParams(-1, -2);
        // Its outer cells' margins are outside the rows' edges, which they line up with.
        across.setMargins(-dp(4), 0, -dp(4), 0);
        body.addView(row, across);
      }
      View cell = item(items.get(i));
      LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1f);
      params.setMargins(dp(4), dp(4), dp(4), dp(4));
      row.addView(cell, params);
    }
    while (row != null && row.getChildCount() < columns) {
      LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1f);
      params.setMargins(dp(4), dp(4), dp(4), dp(4));
      row.addView(new View(this), params);
    }
  }

  private static boolean isGridItem(Object item) {
    return "GridItem".equals(item.getClass().getSimpleName());
  }

  /**
   * A {@code Row}, {@code GridItem} or other item: its image, title, texts, and click. A row's
   * images are beside its texts, a grid item's above them.
   */
  private View item(Object item) {
    boolean cell = isGridItem(item);
    LinearLayout texts = new LinearLayout(this);
    texts.setOrientation(LinearLayout.VERTICAL);
    LinearLayout box = texts;
    if (cell) {
      box.setGravity(Gravity.CENTER_HORIZONTAL);
      ImageView image = image(get(item, "getImage"), LARGE.equals(get(item, "getImageType")) ? 72 : 40);
      if (image != null) box.addView(image);
    } else {
      ImageView image =
          image(get(item, "getImage"), LARGE.equals(get(item, "getRowImageType")) ? 64 : 32);
      ImageView end = image(get(item, "getEndImage"), 32);
      boolean browsable = Boolean.TRUE.equals(get(item, "isBrowsable"));
      if (image != null || end != null || browsable) {
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        if (image != null) {
          ((LinearLayout.LayoutParams) image.getLayoutParams()).setMarginEnd(dp(16));
          box.addView(image);
        }
        box.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        if (end != null) box.addView(end);
        if (browsable) {
          box.addView(new Chevron(this), new LinearLayout.LayoutParams(dp(12), dp(20)));
        }
      }
    }
    box.setPadding(dp(16), dp(12), dp(16), dp(12));
    box.setBackground(rounded(SURFACE));
    String title = carText(get(item, "getTitle"));
    Object toggle = get(item, "getToggle");
    if (toggle != null) {
      boolean checked = Boolean.TRUE.equals(get(toggle, "isChecked"));
      title = (title != null ? title : "") + (checked ? "  [on]" : "  [off]");
      Object delegate = get(toggle, "getOnCheckedChangeDelegate");
      box.setOnClickListener(v -> host.checkedChange(delegate, !checked));
    }
    boolean loading = Boolean.TRUE.equals(get(item, "isLoading"));
    if (title == null && !loading) title = item.getClass().getSimpleName();
    TextView titleView = text(title != null ? title : "", 18, ON_SURFACE, false);
    titleView.setTag(ITEM_TITLE);
    texts.addView(titleView);
    for (Object line : list(get(item, "getTexts"))) {
      String value = carText(line);
      if (value != null) texts.addView(text(value, 14, SECONDARY, false));
    }
    String single = carText(get(item, "getText"));
    if (single != null) texts.addView(text(single, 14, SECONDARY, false));
    if (loading) texts.addView(text("Loading…", 14, SECONDARY, false));
    if (cell) {
      for (int i = 0; i < texts.getChildCount(); i++) {
        if (texts.getChildAt(i) instanceof TextView) {
          ((TextView) texts.getChildAt(i)).setGravity(Gravity.CENTER_HORIZONTAL);
        }
      }
    }
    List<Object> rowActions = list(get(item, "getActions"));
    if (!rowActions.isEmpty()) {
      LinearLayout actionRow = new LinearLayout(this);
      actionRow.setOrientation(LinearLayout.HORIZONTAL);
      actionRow.setPadding(0, dp(6), 0, 0);
      for (Object a : rowActions) actionRow.addView(action(a, false));
      texts.addView(actionRow);
    }
    Object click = get(item, "getOnClickDelegate");
    if (click != null && toggle == null) box.setOnClickListener(v -> host.click(click));
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
    params.setMargins(0, dp(4), 0, dp(4));
    box.setLayoutParams(params);
    return box;
  }

  private void actions(List<Object> actions) {
    if (actions.isEmpty()) return;
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setPadding(0, dp(8), 0, 0);
    for (Object a : actions) row.addView(action(a, false));
    body.addView(row);
  }

  private void floatingActions(List<Object> actions) {
    if (actions.isEmpty()) return;
    for (Object a : actions) floating.addView(action(a, false));
    // What is last in the list can still be scrolled clear of them.
    body.setPadding(dp(16), 0, dp(16), dp(88));
  }

  /**
   * An {@code Action}: its icon and title, or its standard type's ({@code BACK}, {@code
   * APP_ICON}). One with only an icon is described by the icon's resource name, or "(icon)".
   */
  private View action(Object action, boolean start) {
    String title = carText(get(action, "getTitle"));
    Object type = get(action, "getType");
    // Action.TYPE_APP_ICON is 65538, TYPE_BACK 65539 (TYPE_STANDARD | 2, | 3).
    boolean back = Integer.valueOf(65539).equals(type);
    if (Integer.valueOf(65538).equals(type)) {
      ImageView appIcon = new ImageView(this);
      appIcon.setImageDrawable(CarIconImages.appIcon(this));
      appIcon.setContentDescription("App icon");
      LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(dp(32), dp(32));
      at.setMargins(dp(8), dp(4), dp(12), dp(4));
      appIcon.setLayoutParams(at);
      return appIcon;
    }
    Object carIcon = get(action, "getIcon");
    if (title == null && carIcon == null) {
      // Action.TYPE_PAN is 65540, TYPE_COMPOSE_MESSAGE 65541: standard ones the host names.
      if (Integer.valueOf(65540).equals(type)) title = "Pan";
      else if (Integer.valueOf(65541).equals(type)) title = "Compose";
    }
    Object flags = get(action, "getFlags");
    // Action.FLAG_PRIMARY
    boolean primary = flags instanceof Integer && ((Integer) flags & 1) != 0;
    Object background = get(action, "getBackgroundColor");
    int fill = CarValues.color(background, primary ? ACCENT : SURFACE, ACCENT);
    boolean filled = !back && !start;
    int on =
        back || !filled ? ON_SURFACE : fill == SURFACE ? ACCENT : CarValues.on(fill);
    TextView view = text(title != null ? title : back ? "←" : "", 16, on, true);
    view.setPadding(dp(12), dp(8), dp(12), dp(8));
    if (!back) {
      boolean drawn = iconBeside(view, carIcon, 24);
      if (title == null) {
        String name = CarIconImages.name(this, carIcon);
        if (drawn) view.setContentDescription(name != null ? name : "(icon)");
        else if (!start) view.setText("(icon)");
      }
    }
    Object click = get(action, "getOnClickDelegate");
    if (Boolean.FALSE.equals(get(action, "isEnabled"))) {
      view.setEnabled(false);
      view.setAlpha(0.4f);
    } else if (back && click == null) {
      view.setOnClickListener(v -> host.back());
    } else if (click != null) {
      view.setOnClickListener(v -> host.click(click));
    }
    if (filled) view.setBackground(rounded(fill));
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
    params.setMargins(dp(4), 0, dp(4), 0);
    view.setLayoutParams(params);
    return view;
  }

  /** [carIcon] in a view [size] dp high, or null when there is none to draw. */
  private ImageView image(Object carIcon, int size) {
    Drawable drawable = CarIconImages.drawable(this, carIcon, ON_SURFACE, ACCENT);
    if (drawable == null) return null;
    ImageView view = new ImageView(this);
    view.setImageDrawable(drawable);
    view.setScaleType(ImageView.ScaleType.FIT_CENTER);
    int width = drawable.getIntrinsicWidth();
    int height = drawable.getIntrinsicHeight();
    // A picture keeps its shape, up to twice as wide as it is high.
    double shape = width > 0 && height > 0 ? Math.min(2.0, (double) width / height) : 1.0;
    LinearLayout.LayoutParams params =
        new LinearLayout.LayoutParams((int) Math.round(dp(size) * shape), dp(size));
    params.setMargins(0, dp(4), 0, dp(4));
    view.setLayoutParams(params);
    return view;
  }

  /** Puts [carIcon] before [view]'s text; false when there is none to draw. */
  private boolean iconBeside(TextView view, Object carIcon, int size) {
    Drawable drawable = CarIconImages.drawable(this, carIcon, view.getCurrentTextColor(), ACCENT);
    if (drawable == null) return false;
    drawable.setBounds(0, 0, dp(size), dp(size));
    view.setCompoundDrawablesRelative(drawable, null, null, null);
    if (view.length() > 0) view.setCompoundDrawablePadding(dp(8));
    return true;
  }

  // ---------------------------------------------------------------------------------------------
  // Views and reflection

  /** The mark of a row that opens another screen: a drawing, so it is no text on the screen. */
  private static final class Chevron extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    Chevron(Context context) {
      super(context);
      paint.setColor(SECONDARY);
      paint.setStyle(Paint.Style.STROKE);
      paint.setStrokeWidth(2 * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDraw(Canvas canvas) {
      float w = getWidth();
      float h = getHeight();
      canvas.drawLine(w * 0.25f, h * 0.2f, w * 0.75f, h * 0.5f, paint);
      canvas.drawLine(w * 0.75f, h * 0.5f, w * 0.25f, h * 0.8f, paint);
    }
  }

  private TextView text(String value, int sp, int color, boolean bold) {
    TextView view = new TextView(this);
    view.setText(value);
    view.setTextColor(color);
    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
    view.setPadding(0, dp(2), 0, dp(2));
    return view;
  }

  private GradientDrawable rounded(int color) {
    GradientDrawable drawable = new GradientDrawable();
    drawable.setColor(color);
    drawable.setCornerRadius(dp(12));
    return drawable;
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }

  /** Formats a {@code CarText}, expanding {@code DistanceSpan} and {@code DurationSpan}. */
  static String carText(Object carText) {
    return CarTextFormat.carText(carText);
  }

  static String formatDistance(Object distance) {
    return CarTextFormat.formatDistance(distance);
  }

  static String formatDuration(long seconds) {
    return CarTextFormat.formatDuration(seconds);
  }

  private static Object get(Object target, String getter) {
    return CarValues.get(target, getter);
  }

  private static List<Object> list(Object value) {
    List<Object> out = new ArrayList<>();
    if (value instanceof Iterable<?>) for (Object o : (Iterable<?>) value) out.add(o);
    return out;
  }
}
