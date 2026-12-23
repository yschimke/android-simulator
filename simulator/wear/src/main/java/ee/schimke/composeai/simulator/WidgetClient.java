package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Outline;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.json.JSONObject;

/**
 * One Wear Widget, as the watch's widget host drives it: binds the app's Glance Wear widget
 * service by {@code androidx.glance.wear.action.BIND_WIDGET_PROVIDER} and speaks its AIDL ({@code
 * IWearWidgetProvider}) in process, asking for a document of the container's size; the answer is
 * a Remote Compose document, played by the View-based {@code RemoteComposePlayer} (staged in
 * {@code lib-simulator/}; a Compose player would bring a second Compose onto the app's class
 * path). The player gets the watch's health data as the named values the widget reads ({@link
 * SystemData#widgetValues}), and again whenever {@code health} changes them.
 *
 * <p>The request and response are Wire protos, built and read with the app's own Glance Wear
 * classes, reflectively, as {@link TileClient} does for tiles.
 */
final class WidgetClient {

  interface Listener {
    void rendered(WidgetClient widget, View view, String error);

    /** A tap in the widget sent [pending], the app's {@code PendingIntent} for it. */
    void tapped(WidgetClient widget, PendingIntent pending);
  }

  /** {@code MODIFIER_GRAPHICS_LAYER}, what {@code RemoteModifier.alpha} writes. */
  private static final int GRAPHICS_LAYER = 224;

  /** {@code PendingIntentAction.ACTION_NAME}: the host action a click in a widget runs. */
  private static final String SEND_PENDING_INTENT = "SendPendingIntent";

  /** {@code WearWidgetCapture.PENDING_INTENT_KEY}: a bundle of them, by the action's value. */
  private static final String PENDING_INTENTS = "pending_intents";

  private static final String PARCEL = "androidx.glance.wear.parcel.";
  private static final String PROTO = "androidx.glance.wear.proto.";

  /** {@code WidgetInstanceId.WIDGET_CAROUSEL_NAMESPACE}: Glance Wear looks widgets up by it. */
  private static final String NAMESPACE = "tiles";

  /** {@code ContainerInfo.CONTAINER_TYPE_LARGE} / {@code _SMALL}. */
  static final int LARGE = 1;

  static final int SMALL = 2;

  /** {@code ContainerInfo.CONTAINER_TYPE_TILE_COMPAT}: a widget shown in a tile's place. */
  static final int TILE_COMPAT = 0;

  /**
   * The slot a watch's host gives a widget: its size, the padding it keeps inside, and the corner
   * radius it masks the widget's background to. The document paints its own background over the
   * whole slot (Glance Wear's container), so the host draws nothing around it. Values are Glance
   * Wear's own preview parameters for each host shape: a round watch's stadium (corners of 999dp,
   * clamped to a pill) and a square watch's squircle (26dp), each sized for a large screen
   * (227dp across) or a small one: 216dp for Glance Wear's round host, 204dp for its squircle one.
   *
   * <p>A widget with a page of its own ({@link #tileCompat}, {@link #page}) is drawn larger than
   * the size its request reports, so {@link #drawnWidthDp} and {@link #drawnHeightDp} are the slot on screen.
   */
  static final class Container {
    final int type;
    final float widthDp;
    final float heightDp;
    final float horizontalPaddingDp;
    final float verticalPaddingDp;
    final float cornerRadiusDp;
    final float drawnWidthDp;
    final float drawnHeightDp;

    Container(int type, float w, float h, float hPad, float vPad, float corner) {
      this(type, w, h, hPad, vPad, corner, w, h);
    }

    private Container(
        int type,
        float w,
        float h,
        float hPad,
        float vPad,
        float corner,
        float drawnWidth,
        float drawnHeight) {
      this.type = type;
      this.widthDp = w;
      this.heightDp = h;
      this.horizontalPaddingDp = hPad;
      this.verticalPaddingDp = vPad;
      this.cornerRadiusDp = corner;
      this.drawnWidthDp = drawnWidth;
      this.drawnHeightDp = drawnHeight;
    }

    /**
     * The slot of a widget shown as a tile, as Wear OS 7's emulator image (API 37, renderer
     * 1.6.1) asks for and draws it. Its requests report 165.6 x 114.2272dp on a 227dp screen and
     * 156.8 x 109.0576dp on a 216dp one, each with 8dp of padding and 26dp corners, and the
     * document is drawn over the reported size and that padding again. Sizes for other screens
     * are on the line through those two.
     */
    static Container tileCompat(int screenWidthDp) {
      float width = screenWidthDp * 0.8f;
      float height = screenWidthDp * 0.47f + 23.5372f;
      float padding = 8;
      return new Container(
          TILE_COMPAT,
          width - 2 * padding,
          height - 2 * padding,
          padding,
          padding,
          26,
          width,
          height);
    }

    /**
     * The space under a compatibility tile, so that it sits below the screen's centre, under its
     * label: a sixth of the screen, by the tile's place on the same two screens.
     */
    static float tileCompatBottomDp(int screenWidthDp) {
      return screenWidthDp / 6f;
    }

    /**
     * The slot of a small or large widget on a carousel page of its own, as Wear OS 7's emulator
     * image (API 37, renderer 1.6.1) asks for and draws it: 187.392dp wide on a 227dp screen and
     * 177.536dp on a 216dp one, 72dp high when small and 112dp or 96dp when large, with 8dp of
     * padding and 26dp corners, drawn over the reported size and that padding again. Widths for
     * other screens are on the line through those two; the large height is assumed to change at
     * Wear's 225dp breakpoint.
     */
    static Container page(int type, int screenWidthDp) {
      float width = screenWidthDp * 0.896f;
      float height = type == SMALL ? 88 : screenWidthDp >= 225 ? 128 : 112;
      float padding = 8;
      return new Container(
          type,
          width - 2 * padding,
          height - 2 * padding,
          padding,
          padding,
          26,
          width,
          height);
    }

    static Container of(int type, boolean round, int screenWidthDp) {
      boolean large = screenWidthDp >= (round ? 220 : 210);
      if (round) {
        if (type == SMALL) {
          return large
              ? new Container(SMALL, 200, 60, 15, 8, 999)
              : new Container(SMALL, 182, 54, 13, 8, 999);
        }
        return large
            ? new Container(LARGE, 160, 136, 35, 16, 999)
            : new Container(LARGE, 150, 120, 29, 16, 999);
      }
      if (type == SMALL) {
        return large
            ? new Container(SMALL, 200, 60, 8, 8, 26)
            : new Container(SMALL, 166, 60, 8, 8, 26);
      }
      return large
          ? new Container(LARGE, 200, 108, 8, 8, 26)
          : new Container(LARGE, 166, 96, 8, 8, 26);
    }

    String name() {
      return type == SMALL ? "small" : type == LARGE ? "large" : "tileCompat";
    }

    JSONObject describe() {
      return new Protocol.Json()
          .put("type", name())
          .put("widthDp", widthDp)
          .put("heightDp", heightDp)
          .put("horizontalPaddingDp", horizontalPaddingDp)
          .put("verticalPaddingDp", verticalPaddingDp)
          .put("cornerRadiusDp", cornerRadiusDp)
          .put("drawnWidthDp", drawnWidthDp)
          .put("drawnHeightDp", drawnHeightDp)
          .object();
    }
  }

  final ComponentName component;
  final int instanceId;
  private final Application app;
  private final Navigator navigator;
  private final SystemData systemData;
  private final Listener listener;
  private Object provider;
  private View player;
  private byte[] document;
  private String error;
  private Context context;
  private ViewGroup parent;
  private Container container = Container.of(LARGE, true, 227);
  private boolean latestRenderer;
  private int requests;
  private int pushes;

  /** Of the latest document asked for or pushed: an answer to an earlier request is stale. */
  private int serial;

  WidgetClient(
      Application app,
      Navigator navigator,
      SystemData systemData,
      ComponentName component,
      int instanceId,
      Listener listener) {
    this.app = app;
    this.navigator = navigator;
    this.systemData = systemData;
    this.component = component;
    this.instanceId = instanceId;
    this.listener = listener;
    systemData.onChange(this::applySystemData);
  }

  View view() {
    return player;
  }

  String error() {
    return error;
  }

  /** Where the document plays: [parent], sized to [container]. */
  void attach(Context context, ViewGroup parent, Container container) {
    this.context = context;
    this.parent = parent;
    this.container = container;
  }

  /**
   * Which renderer the widget is told draws it, by the operations its host lists: the first one
   * with widgets (1.6.0, what Glance Wear assumes of a host that lists none), or the Play Store's
   * with {@link WidgetOperations#LATEST_ADDS} too, less the few the player here does not have. Glance Wear keeps a document to those listed, and throws for
   * any other: "Operation 224 is not supported for this version" for {@code RemoteModifier.alpha}
   * on the first.
   */
  void latestRenderer(boolean latest) {
    latestRenderer = latest;
  }

  Container container() {
    return container;
  }

  /** Whether [container] is a slot on a page, rather than the default no page has set yet. */
  boolean attached() {
    return parent != null;
  }

  int requests() {
    return requests;
  }

  int pushes() {
    return pushes;
  }

  private Object provider() throws ReflectiveOperationException {
    if (provider == null) {
      IBinder binder =
          navigator.bindForHost(new Intent(TileHost.WIDGET_ACTION).setComponent(component));
      if (binder == null) throw new IllegalStateException(component + " returned no binder");
      provider =
          load(PARCEL + "IWearWidgetProvider$Stub")
              .getMethod("asInterface", IBinder.class)
              .invoke(null, binder);
    }
    return provider;
  }

  void release() {
    if (provider == null) return;
    navigator.unbindService(new Intent(TileHost.WIDGET_ACTION).setComponent(component));
    provider = null;
  }

  /** Asks the widget for its document; the answer arrives on the main looper. */
  void request() {
    try {
      float density = app.getResources().getDisplayMetrics().density;
      Class<?> requestType = load(PROTO + "WearWidgetRequestProto");
      Class<?> byteString = load("okio.ByteString");
      Object empty = byteString.getField("EMPTY").get(null);
      // What the player can draw: its Remote Compose core's Wear Widgets and AndroidX profiles, which
      // it reads the document with (WidgetOperations.playable). Listing more gets a document the reader refuses. The
      // document keeps only operations the host lists and folds the rest (named values among them)
      // into constants.
      Class<?> core = loadRemote("core.CoreDocument");
      Class<?> profiles = loadRemote("core.RcProfiles");
      int apiLevel = core.getField("DOCUMENT_API_LEVEL").getInt(null);
      int profile =
          profiles.getField("PROFILE_WEAR_WIDGETS").getInt(null)
              | profiles.getField("PROFILE_ANDROIDX").getInt(null);
      Object known =
          loadRemote("core.Operations")
              .getMethod("getOperations", int.class, int.class)
              .invoke(null, apiLevel, profile);
      // The renderer version is on the watch renderer's scale (Glance's safe fallback is 1.6.0): an
      // older one gets a document without named values. The newest the app's library knows.
      int[] version = rendererVersion();
      Class<?> operation = load(PROTO + "PlayerOperation");
      List<Object> operations = new ArrayList<>();
      Object baseOperations = baseOperations();
      for (Object code : (java.util.Set<?>) known.getClass().getMethod("keySet").invoke(known)) {
        if (!onRenderer((Integer) code, baseOperations)) continue;
        operations.add(
            operation.getConstructor(int.class, byteString).newInstance((Integer) code, empty));
      }
      Object request =
          requestType
              .getConstructor(
                  int.class, String.class, float.class, float.class, int.class, float.class,
                  float.class, float.class, int.class, int.class, int.class, List.class,
                  byteString)
              .newInstance(
                  instanceId,
                  NAMESPACE,
                  container.widthDp,
                  container.heightDp,
                  container.type,
                  container.horizontalPaddingDp,
                  container.verticalPaddingDp,
                  container.cornerRadiusDp,
                  version[0],
                  version[1],
                  version[2],
                  operations,
                  empty);
      byte[] payload = encode(requestType, request);
      Class<?> parcelType = load(PARCEL + "WearWidgetRequestParcel");
      Object parcel = parcelType.getConstructor().newInstance();
      parcelType.getField("payload").set(parcel, payload);
      Class<?> callbackType = load(PARCEL + "IWearWidgetCallback");
      // An answer to an earlier request, for another container, is not played in this one's place.
      requests++;
      int asked = ++serial;
      Object callback =
          callback(
              callbackType,
              content -> {
                if (asked == serial) content(content);
              });
      load(PARCEL + "IWearWidgetProvider")
          .getMethod("onWidgetRequest", parcelType, callbackType)
          .invoke(provider(), parcel, callback);
    } catch (ReflectiveOperationException | RuntimeException e) {
      fail(e);
    }
  }

  /**
   * Glance Wear's fallback set, what a widget may use on a renderer that lists nothing newer; null
   * when the app's Glance Wear has no such set.
   */
  private Object baseOperations() {
    try {
      return load("androidx.glance.wear.core.RendererVersion")
          .getMethod("access$getSAFE_FALLBACK_SUPPORTED_OPERATIONS$cp")
          .invoke(null);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  private boolean onRenderer(int code, Object baseOperations) throws ReflectiveOperationException {
    if (latestRenderer && WidgetOperations.LATEST_ADDS.contains(code)) return true;
    if (baseOperations == null) return code != GRAPHICS_LAYER;
    return (Boolean)
        baseOperations.getClass().getMethod("contains", int.class).invoke(baseOperations, code);
  }

  /** {@code RendererVersion.MAX_RENDERER_VERSION} of the app's Glance Wear, else 1.6.0. */
  private int[] rendererVersion() {
    try {
      Class<?> type = load("androidx.glance.wear.core.RendererVersion");
      java.lang.reflect.Method max = type.getMethod("access$getMAX_RENDERER_VERSION$cp");
      Object v = max.invoke(null);
      return new int[] {
        (Integer) type.getMethod("getMajor").invoke(v),
        (Integer) type.getMethod("getMinor").invoke(v),
        (Integer) type.getMethod("getRevision").invoke(v)
      };
    } catch (ReflectiveOperationException | RuntimeException e) {
      return new int[] {1, 6, 0};
    }
  }

  private void content(Object rawContent) {
    try {
      Class<?> type = rawContent.getClass();
      show(
          (byte[]) type.getField("payload").get(rawContent),
          (Bundle) type.getField("extras").get(rawContent));
    } catch (ReflectiveOperationException | RuntimeException e) {
      fail(e);
    }
  }

  /** Shows the document the app made on its own, in place of any it was asked for and still owes. */
  void push(byte[] payload, Bundle extras) {
    serial++;
    pushes++;
    show(payload, extras);
  }

  /**
   * Plays the document in [payload], a {@code WearWidgetRawContentProto}; [extras] has the {@code
   * PendingIntent}s its clicks send.
   */
  private void show(byte[] payload, Bundle extras) {
    try {
      Class<?> contentType = load(PROTO + "WearWidgetRawContentProto");
      Object adapter = contentType.getField("ADAPTER").get(null);
      Object proto = adapter.getClass().getMethod("decode", byte[].class).invoke(adapter, payload);
      Object document = contentType.getMethod("getRc_document").invoke(proto);
      byte[] bytes = (byte[]) document.getClass().getMethod("toByteArray").invoke(document);
      play(bytes, extras == null ? null : extras.getBundle(PENDING_INTENTS));
    } catch (ReflectiveOperationException | RuntimeException e) {
      fail(e);
    }
  }

  private void play(byte[] rawDocument, Bundle pendingIntents) throws ReflectiveOperationException {
    if (context == null || parent == null) return;
    byte[] document = WidgetOperations.playable(rawDocument);
    try {
      DwfWatchFaceClient.configureRemoteCoreLimits(loadRemote("core.Limits"));
    } catch (ClassNotFoundException ignored) {
    }
    Class<?> playerType = loadRemote("player.view.RemoteComposePlayer");
    View view = (View) playerType.getConstructor(Context.class).newInstance(context);
    SimulatorBitmapLoader.installOnPlayer(playerType, view, SimulatorBitmapLoader.shared());
    this.document = document;
    player = view;
    SimulatorBitmapLoader.setDocumentNormalized(playerType, view, document);
    listenForTaps(playerType, view, pendingIntents);
    try {
      loadActionNumbers(view, document);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("compose-preview launch: widget taps may send the wrong intent: " + e);
    }
    // An override reaches only the names the document has registered, which it does as it first
    // draws: the values go in after that first frame, then on each change.
    view.getViewTreeObserver()
        .addOnDrawListener(
            new android.view.ViewTreeObserver.OnDrawListener() {
              private boolean applied;

              @Override
              public void onDraw() {
                if (applied) return;
                applied = true;
                view.post(WidgetClient.this::applySystemData);
              }
            });
    // The host masks the widget to its container's shape; 999dp corners clamp to a pill.
    float radius = container.cornerRadiusDp * app.getResources().getDisplayMetrics().density;
    view.setOutlineProvider(
        new ViewOutlineProvider() {
          @Override
          public void getOutline(View v, Outline outline) {
            outline.setRoundRect(
                0, 0, v.getWidth(), v.getHeight(), Math.min(radius, v.getHeight() / 2f));
          }
        });
    view.setClipToOutline(true);
    parent.removeAllViews();
    parent.addView(
        view,
        new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    error = null;
    listener.rendered(this, view, null);
  }

  /**
   * Has the document's clicks send their {@code PendingIntent}s: Glance Wear writes one as the host
   * action {@link #SEND_PENDING_INTENT}, with its key in [pendingIntents]. The listener goes on the
   * document [view] holds, so it is added once that is set. A host action of any other name is left
   * alone.
   */
  private void listenForTaps(Class<?> playerType, View view, Bundle pendingIntents)
      throws ReflectiveOperationException {
    if (pendingIntents == null) return;
    Object remoteDocument = playerType.getMethod("getDocument").invoke(view);
    Object core = remoteDocument.getClass().getMethod("getDocument").invoke(remoteDocument);
    Class<?> callbackType = loadRemote("core.CoreDocument$ActionCallback");
    Object callback =
        Proxy.newProxyInstance(
            callbackType.getClassLoader(),
            new Class<?>[] {callbackType},
            (proxy, m, args) -> {
              switch (m.getName()) {
                case "onAction":
                  if (SEND_PENDING_INTENT.equals(args[0])) {
                    PendingIntent pending = pendingIntents.getParcelable(String.valueOf(args[1]));
                    if (pending != null) listener.tapped(this, pending);
                  }
                  return null;
                case "hashCode":
                  return System.identityHashCode(proxy);
                case "equals":
                  return proxy == args[0];
                case "toString":
                  return "WidgetClient.taps";
                default:
                  return null;
              }
            });
    core.getClass().getMethod("addActionCallback", callbackType).invoke(core, callback);
  }

  /**
   * Registers the document's named variables with the player's context. The player only finds
   * those at the document's top level, and Glance Wear writes them inside the layout, beside the
   * text that shows them; without this an override of {@code USER:metrics.heart_rate} has no
   * variable to reach.
   */
  private void registerNames() throws ReflectiveOperationException {
    Object context = remoteContext(player);
    if (context == null) return;
    Class<?> named = loadRemote("core.operations.NamedVariable");
    java.lang.reflect.Method register =
        loadRemote("core.RemoteContext")
            .getMethod("loadVariableName", String.class, int.class, int.class);
    for (Object op : operations(document)) {
      if (!named.isInstance(op)) continue;
      register.invoke(
          context,
          named.getField("mVarName").get(op),
          named.getField("mVarId").getInt(op),
          named.getField("mVarType").getInt(op));
    }
  }

  /**
   * Loads the numbers the document declares inside a click's own list of actions, as the watch's
   * renderer does. The player loads only the texts there, and an action that sends such a number
   * would send 0: every tap of a widget whose {@code PendingIntent} keys are written that way, as
   * Livery's are, would send the first.
   */
  private void loadActionNumbers(View player, byte[] document) throws ReflectiveOperationException {
    Object context = remoteContext(player);
    if (context == null) return;
    java.lang.reflect.Method apply =
        loadRemote("core.Operation").getMethod("apply", loadRemote("core.RemoteContext"));
    List<Object> numbers =
        WidgetOperations.inActionLists(
            operations(document),
            loadRemote("core.types.IntegerConstant"),
            loadRemote("core.operations.layout.ActionOperation"),
            loadRemote("core.operations.layout.Container"),
            loadRemote("core.operations.layout.ContainerEnd"));
    for (Object number : numbers) apply.invoke(number, context);
  }

  /** The context [player] plays its document in, or null when its internals moved. */
  private static Object remoteContext(View player) throws ReflectiveOperationException {
    for (Class<?> k = player.getClass(); k != null; k = k.getSuperclass()) {
      for (Field field : k.getDeclaredFields()) {
        if (!field.getType().getName().endsWith(".RemoteComposeView")) continue;
        field.setAccessible(true);
        Object view = field.get(player);
        Field context = view.getClass().getDeclaredField("mARContext");
        context.setAccessible(true);
        return context.get(view);
      }
    }
    return null;
  }

  /** The operations of [document], in the order written: a container's end with a mark. */
  private List<Object> operations(byte[] document) throws ReflectiveOperationException {
    Class<?> bufferType = loadRemote("core.RemoteComposeBuffer");
    Object buffer =
        bufferType
            .getMethod("fromInputStream", java.io.InputStream.class)
            .invoke(null, new java.io.ByteArrayInputStream(document));
    ArrayList<Object> ops = new ArrayList<>();
    bufferType.getMethod("inflateFromBuffer", ArrayList.class).invoke(buffer, ops);
    return ops;
  }

  /** Hands the health values to the player, under the names Glance Wear's widgets read. */
  private void applySystemData() {
    if (player == null) return;
    try {
      registerNames();
    } catch (ReflectiveOperationException | RuntimeException e) {
      // The player's internals moved: the widget shows its defaults.
    }
    for (Map.Entry<String, Number> e : systemData.widgetValues().entrySet()) {
      boolean whole = e.getValue() instanceof Integer;
      try {
        if (whole) {
          player.getClass().getMethod("setUserLocalInt", String.class, int.class)
              .invoke(player, e.getKey(), e.getValue().intValue());
        } else {
          player.getClass().getMethod("setUserLocalFloat", String.class, float.class)
              .invoke(player, e.getKey(), e.getValue().floatValue());
        }
      } catch (ReflectiveOperationException | RuntimeException ex) {
        // A player without that setter: the widget shows its default.
      }
    }
    player.invalidate();
  }

  private void fail(Throwable t) {
    Throwable root = t;
    while (root instanceof java.lang.reflect.InvocationTargetException && root.getCause() != null) {
      root = root.getCause();
    }
    error = String.valueOf(root);
    System.err.println("compose-preview launch: widget " + component.getClassName() + ": " + error);
    root.printStackTrace();
    listener.rendered(this, null, error);
  }

  /** {@code Proto.ADAPTER.encode(proto)}. */
  private static byte[] encode(Class<?> type, Object proto) throws ReflectiveOperationException {
    Object adapter = type.getField("ADAPTER").get(null);
    return (byte[]) adapter.getClass().getMethod("encode", Object.class).invoke(adapter, proto);
  }

  /** The AIDL callback: content goes to [onContent]; the interface version is the AIDL's. */
  private Object callback(Class<?> type, Consumer<Object> onContent) {
    Binder binder = new Binder();
    InvocationHandler handler =
        (proxy, m, args) -> {
          switch (m.getName()) {
            case "updateWidgetContent":
              onContent.accept(args[0]);
              return null;
            case "getInterfaceVersion":
              {
                try {
                  Field version = type.getField("VERSION");
                  return version.getInt(null);
                } catch (ReflectiveOperationException e) {
                  return 1;
                }
              }
            case "asBinder":
              return binder;
            case "hashCode":
              return System.identityHashCode(proxy);
            case "equals":
              return proxy == args[0];
            case "toString":
              return "WidgetClient.callback";
            default:
              return null;
          }
        };
    return Proxy.newProxyInstance(app.getClassLoader(), new Class<?>[] {type}, handler);
  }

  private Class<?> load(String name) throws ClassNotFoundException {
    return Class.forName(name, true, app.getClassLoader());
  }

  private Class<?> loadRemote(String suffix) throws ClassNotFoundException {
    return RemoteComposeClasses.load(app.getClassLoader(), suffix);
  }
}
