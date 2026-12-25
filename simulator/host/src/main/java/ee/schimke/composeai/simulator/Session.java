package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.NotificationManager;
import android.app.UiAutomation;
import android.content.Intent;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import ee.schimke.composeai.simulator.inspect.HttpExchange;
import ee.schimke.composeai.simulator.inspect.HttpInspector;
import ee.schimke.composeai.simulator.inspect.NavigationInspector;
import ee.schimke.composeai.simulator.video.ScreenVideo;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.RuntimeEnvironment;

/**
 * The control channel: reads one JSON command per line from stdin on a background thread, and
 * runs each on the main thread from {@link SimulatorControl#onCycle}. Input that spans time (a long
 * press, a swipe) is spread over loop turns, so the app's handlers run between its events, as on a
 * device. Commands that change the UI answer only after that and {@code settleMs} more of simulated
 * time (default {@value #DEFAULT_SETTLE_MS} ms), so a {@code tap} followed by a {@code screenshot}
 * sees the result; commands run strictly in order.
 * Closing stdin ends the process, so a client that dies takes its simulator with it.
 *
 * <p>The command set is documented in {@code docs/SIMULATOR.md}.
 */
public final class Session {

  /** Set by `android-simulator --desktop`: a desktop shell, not an agent, is the client. */
  static final String DESKTOP_PROPERTY = "composeai.simulator.desktop";

  static final long DEFAULT_SETTLE_MS = SessionSettle.DEFAULT_MS;

  private final Application app;
  private final UiAutomation ui;
  private final Protocol protocol;
  private final Navigator navigator;
  /** The app's settings a device's Settings changes (the {@code appSettings} command). */
  private final AppSettings appSettings;
  private final Device device;
  private final Logcat logcat;
  /** Runtime findings ({@code --findings}): off until a rule is turned on. */
  private final FindingWatch findings;
  /** Simulated screen reader ({@code --screen-reader} / {@code screenReader} command). */
  private final ScreenReader screenReader;
  /** Keyboard and D-pad focus traversal and auditing ({@code focus} command). */
  private final KeyboardFocus keyboardFocus = new KeyboardFocus();
  private static final long FOCUS_FRAMES_MS = 50;
  private final AppFiles files;
  private final DeviceDisplay display;
  private final DeviceState state;
  private final Displays displays;
  private final NotificationStream notifications;
  /** The Wear system UI ({@code --launcher}), or null. */
  private final WearSystemUi wear;
  /** The Wear global status bar ({@code --global-status-bar}), or null outside Wear. */
  private final WearStatusBar wearStatusBar;
  /** Health metrics holder when {@link #wear} is absent (standalone Wear app without --launcher). */
  private final SystemData fallbackSystemData;
  /** On, ambient or off, and the gestures between them. */
  private final ScreenPower screen;
  private final WidgetHost widgets;
  /** Which of the device's apps is on screen. */
  private final DeviceApps deviceApps;

  /** The home screen, with {@code --launcher}; null without. */
  private final HomeScreen home;

  /** Whether the device's home screen is a home app's ({@code --home}), not {@link #home}. */
  private final boolean homeApp;

  /** The phone's status bar and notification shade, with {@code --launcher} or {@code --home}. */
  private final PhoneSystemUi phoneUi;
  private final Handoffs handoffs;

  /** The phone's share sheet over the app; null on a watch, a car, a TV and the headsets. */
  private final ShareSheet shareSheet;
  private final Radios radios;
  private final SystemPrompts prompts;
  private final BackgroundWork background;
  private final DeviceClock clock;
  private final SystemPickers pickers;
  /** {@code --browser script}'s browser, or null without it. */
  private final ScriptBrowser scriptBrowser;
  private final DeviceBrowser deviceBrowser;
  private final AppActions appActions;
  private final AppFunctions appFunctions;
  private final SimulatorPluginHost plugins;
  private final AgentOverlay overlay = new AgentOverlay();
  private final TimeTick timeTick = new TimeTick();

  /** The device's battery, networks and clock, when its world keeps them. */
  private WorldDeviceState worldState;
  private final Queue<String> inbox = new ConcurrentLinkedQueue<>();

  /** Where a command's answer goes: the control channel, or the peer that sent it. */
  interface Replies {
    void ok(Object id, JSONObject result);

    void error(Object id, String message);
  }

  /** A command line from a peer, and the peer to answer. */
  private record PeerLine(String line, Replies replies) {}

  private final Queue<PeerLine> peerInbox = new ConcurrentLinkedQueue<>();

  /** Posts to the main looper: Robolectric's loop sleeps until it has a message. */
  private final android.os.Handler wakeMain =
      new android.os.Handler(android.os.Looper.getMainLooper());

  /**
   * Encodes inline screenshots off the main thread so PNG/JPEG compression and Base64 never stall
   * Choreographer animations or incoming scroll/touch events.
   */
  private final ExecutorService screenshotEncoder =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "simulator-screenshot-encode");
            t.setDaemon(true);
            return t;
          });

  /** Each display's video, for a viewer that streams it ({@code screenshot}, format h264). */
  private final Map<Integer, ScreenVideo> videos = new HashMap<>();

  private Replies channel;

  /** The control channel's answers. */
  private Replies channel() {
    if (channel == null) {
      channel =
          new Replies() {
            @Override
            public void ok(Object id, JSONObject result) {
              protocol.ok(id, result);
            }

            @Override
            public void error(Object id, String message) {
              protocol.error(id, message);
            }
          };
    }
    return channel;
  }

  private Peers peers;

  /** The {@code peer} command's engine, made on first use. */
  private Peers peers() {
    if (peers == null) {
      peers =
          new Peers(
              protocol,
              (line, replies) -> {
                peerInbox.add(new PeerLine(line, replies));
                wakeMain.post(() -> {});
              });
    }
    return peers;
  }
  /** Work due at a later uptime, in order; while any is pending no further command starts. */
  private final PriorityQueue<Deferred> deferred = new PriorityQueue<>();
  private long deferredSequence;
  private boolean ready;

  private static final class Deferred implements Comparable<Deferred> {
    final long at;
    final long sequence;
    final Runnable action;

    Deferred(long at, long sequence, Runnable action) {
      this.at = at;
      this.sequence = sequence;
      this.action = action;
    }

    @Override
    public int compareTo(Deferred other) {
      int byTime = Long.compare(at, other.at);
      return byTime != 0 ? byTime : Long.compare(sequence, other.sequence);
    }
  }

  /** The running session, for keys injected around the control channel ({@link #systemKey}). */
  private static volatile Session current;

  /**
   * A key injected through {@code UiAutomation} (UiAutomator's {@code pressBack}, {@code
   * pressHome}), routed as the system routes it: HOME to the home screen, Back to the shade, the
   * home screen's sheets or the focused window's {@code OnBackInvokedCallback} before any key
   * reaches a view, as the {@code key} command does. True when it was taken: its down is
   * delivered here (as the whole key, down and up) and its up dropped. On the main thread.
   */
  public static boolean systemKey(android.view.KeyEvent event, int displayId) {
    Session session = current;
    int code = event.getKeyCode();
    if (session == null
        || (code != android.view.KeyEvent.KEYCODE_BACK
            && code != android.view.KeyEvent.KEYCODE_HOME)) {
      return false;
    }
    if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
      if (event.getRepeatCount() == 0) {
        try {
          session.key(code, false, displayId);
        } catch (JSONException e) {
          throw new IllegalStateException(e);
        }
      }
      return true;
    }
    return event.getAction() == android.view.KeyEvent.ACTION_UP;
  }

  /**
   * A touchpad gesture from a glasses display's window ({@link GlassesTouchpad#installWindowKeys}),
   * on the main thread. A key held down repeats faster than a stroke plays, so one that comes while
   * the last stroke, or anything else deferred, is still playing is dropped.
   */
  static void windowTouchpad(int displayId, String gesture) {
    Session session = current;
    if (session == null || session.busyUntil() > SystemClock.uptimeMillis()) return;
    try {
      JSONObject command =
          new JSONObject().put("cmd", "touchpad").put("gesture", gesture).put("display", displayId);
      session.overlay.status(summary("touchpad", command));
      session.touchpad(command);
    } catch (JSONException | RuntimeException e) {
      System.err.println("glasses: touchpad " + gesture + ": " + e);
    }
  }

  Session(Application app, UiAutomation ui, Protocol protocol) {
    current = this;
    this.app = app;
    this.ui = ui;
    this.protocol = protocol;
    SimulatorHooks.setSystemKeyHandler(Session::systemKey);
    SimulatorHooks.setWearKeyInterceptor(WearSystemUi::intercepts);
    SimulatorHooks.setCycleNowHandler(Session::cycleNow);
    SimulatorHooks.setShellHandler(Session::shell);
    SimulatorHooks.setCommandHandler(Session::inProcess);
    SimulatorHooks.setTouchpadHandler(Session::windowTouchpad);
    this.navigator = new Navigator(app, protocol);
    this.display = new DeviceDisplay(app, navigator);
    this.device = new Device(app, navigator, display);
    this.logcat = new Logcat(protocol);
    this.findings =
        FindingWatch.create(
            app,
            navigator,
            protocol,
            () -> {
              Bitmap shot = ui.takeScreenshot();
              if (shot == null) throw new IllegalStateException("nothing on screen");
              return shot;
            });
    this.screenReader = new ScreenReader(app, protocol);
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.attachEventSink(
        app, body -> protocol.event("privacy", body));
    this.files = new AppFiles(app);
    this.state = new DeviceState(app, navigator);
    // Control panels (location, Health Services, plugins') are this session's: start empty.
    SimulatorControls.reset();
    SimulatorControls.register(new LocationControls(app, state));
    // A TV has no touchscreen: its remote is a panel.
    if (FormFactor.current() == FormFactor.TV) SimulatorControls.register(new TvRemoteControls());
    this.displays = new Displays(app, navigator, protocol);
    // A glasses app's phone half: its glasses are connected, for it to project onto.
    boolean glasses = ProjectedGlasses.enabled(app);
    if (glasses) ProjectedGlasses.connect(app);
    // A glasses display's window plays its arrow keys as touchpad strokes.
    if (glasses || FormFactor.current() == FormFactor.GLIMMER) {
      GlassesTouchpad.installWindowKeys();
    }
    this.notifications = new NotificationStream(app, navigator, protocol);
    this.wear = WearSystemUi.create(app, navigator, protocol, notifications);
    this.wearStatusBar = WearStatusBar.create(app, wear);
    if (this.wear == null && WatchState.current() == null) {
      this.fallbackSystemData = new SystemData(app);
      new WatchState(app, navigator, this.fallbackSystemData);
    } else {
      this.fallbackSystemData = null;
    }
    // A watch's heart rate and daily totals, beside its Health Services.
    if (WearHealthServices.current() != null && WatchState.current() != null) {
      SimulatorControls.register(new HealthControls());
    }
    this.screen = new ScreenPower(app, navigator, protocol, wear);
    this.widgets = new WidgetHost(app, navigator, protocol);
    // --launcher is the Wear system UI on a watch, the phone home screen everywhere else.
    // A home app (--home) is the home screen in place of the simulator's own.
    this.homeApp = DeviceHome.enabled() && wear == null;
    this.home =
        HomeScreen.enabled() && wear == null && !homeApp
            ? new HomeScreen(app, navigator, protocol, widgets)
            : null;
    this.phoneUi =
        home != null || homeApp
            ? PhoneSystemUi.create(
                app,
                navigator,
                protocol,
                notifications,
                code -> {
                  try {
                    key(code, false, android.view.Display.DEFAULT_DISPLAY);
                  } catch (JSONException e) {
                    throw new IllegalStateException(e);
                  }
                },
                text -> text(text, android.view.Display.DEFAULT_DISPLAY, false))
            : null;
    if (phoneUi != null) screen.lockScreen(phoneUi.lockScreen);
    // Only once the node exists: DataLayer needs the app's Play services classes to load at all.
    if (DataLayerLink.started()) {
      try {
        DataLayer.attach(protocol);
      } catch (LinkageError e) {
        // The app has no play-services-wearable / play-services-base.
      }
    }
    this.plugins = SimulatorPluginHost.current();
    // The simulator's own work, not the app's: under no StrictMode policy (--strict-mode).
    SystemWork.run(
        () -> {
          plugins.onSessionStart(app, navigator, protocol);
          return null;
        });
    CompanionDevices.attach(protocol);
    this.radios = new Radios(app, protocol, navigator);
    this.prompts = new SystemPrompts(app, protocol, navigator);
    Credentials.protocol = protocol;
    // The window's layout inspector reads what `hierarchy` reads, and outlines on the overlay.
    LayoutInspectorWindow.source = () -> snapshot(android.view.Display.DEFAULT_DISPLAY);
    LayoutInspectorWindow.overlay = overlay;
    // The leak detector's analyses and StrictMode's violations, each as it comes.
    ee.schimke.composeai.simulator.leaks.LeakDetector.addListener(
        result -> protocol.event("leaks", result));
    StrictModeWatch.addListener(violation -> protocol.event("strictMode", violation));
    // The network inspector's exchanges, each as it ends.
    HttpInspector.addListener(
        exchange -> {
          if (exchange == null) return;
          HttpExchange.State state = exchange.state();
          if (state == HttpExchange.State.COMPLETE || state == HttpExchange.State.FAILED) {
            protocol.event("http", HttpInspector.summary(exchange));
          }
        });
    ee.schimke.composeai.simulator.inspect.HttpReplay.setMissListener(
        message ->
            protocol.event(
                "error",
                new Protocol.Json()
                    .put("source", "networkReplay")
                    .put("message", message)
                    .object()));
    // Jetpack Navigation destination changes, as NavController dispatches them.
    NavigationInspector.attach(app);
    NavigationInspector.addListener(event -> protocol.event("navigation", event));
    this.background = new BackgroundWork(app, protocol, navigator);
    this.clock = DeviceClock.ensure(app);
    this.clock.attachSession(
        navigator,
        background,
        new DeviceClock.PluginTimerBridge() {
          @Override
          public long nextTimerInMs(long wallNowMs, long elapsedNowMs) {
            return plugins.nextTimerInMs(wallNowMs, elapsedNowMs);
          }

          @Override
          public void onCycle() {
            plugins.onCycle();
          }
        });
    this.appSettings = new AppSettings(app, protocol, navigator::broadcast);
    appSettings.grantsThrough(navigator.permissions);
    // After the radios' dialogs: the system's pickers, then intents that leave the app.
    this.pickers = new SystemPickers(app, protocol, navigator, files);
    // An activity of another of the device's apps (--app): that app comes on screen and starts it.
    this.deviceApps = new DeviceApps(app, navigator, protocol, display);
    if (home != null) deviceApps.attach(home);
    // Role requests and the default-apps screens: the permission controller's answers.
    navigator.addSystemUi(
        (intent, requestCode, requester) ->
            DeviceHome.answer(app, navigator, protocol, intent, requestCode, requester));
    // Back from the app's root: the home app comes on screen, or the app's process that started
    // this one's activity.
    if (homeApp || AppProcesses.multi()) navigator.onTaskEmptied(deviceApps::taskEmptied);
    // As this app's screenshot draws it: black while its screen is off or dozing with nothing to
    // draw, as the panel shows.
    deviceApps.screenSource(
        () -> {
          Bitmap bitmap = ui.takeScreenshot();
          if (bitmap == null || !screen.dark()) return bitmap;
          Bitmap black =
              Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(), Bitmap.Config.ARGB_8888);
          black.eraseColor(android.graphics.Color.BLACK);
          return black;
        });
    // --browser script: a link for the browser stays open until the `browser` command answers it.
    this.scriptBrowser = ScriptBrowser.installIfEnabled(app, protocol, navigator, screen::uncovered);
    // --browser device: a browser screen on the device, its page a host Chromium's.
    this.deviceBrowser = DeviceBrowser.installIfEnabled(app, protocol, navigator);
    // WebView on the host Chromium: its events go to the control channel.
    if (WebViews.enabled()) WebViews.install(protocol);
    Toasts.install(protocol);
    VirtualCamera.install(protocol);
    VirtualMicrophone.install(protocol);
    this.handoffs = new Handoffs(app, protocol, navigator);
    this.shareSheet = ShareSheet.create(app, handoffs);
    this.appActions = new AppActions(app, navigator);
    this.appFunctions = new AppFunctions(app, protocol);
    // On a device with other apps (--install): join it, and serve their calls into this one.
    AppFunctions.serveOnBus(app);
    // Broadcasts to and from the device's other apps, and calls into this app's providers.
    DeviceBroadcasts.attach(app, navigator, protocol);
    // Google Fonts the host fetches on demand: the fonts provider's and a Flutter app's.
    GoogleFontsCache.attach(protocol);
    DeviceProviders.serve(app);
    DeviceServices.serve(app);
    ComplicationSourceClient.serveOnBus(app);
    // The device's one clipboard, settings, and watch-face dynamic palette, shared across apps.
    DeviceClipboard.attach(app);
    // A desktop shell (`--desktop`) mirrors the app's clipboard onto the host's.
    if (protocol.enabled() && Boolean.getBoolean(DESKTOP_PROPERTY)) {
      ClipboardEvents.attach(app, protocol);
    }
    DeviceSettings.attach(app);
    WatchFaceDynamicColors.attach(app);
    WatchFaceDynamicColors.setOnPeerPaletteChanged(
        () -> {
          if (wear != null) {
            wear.onThemeColorsChanged();
          } else {
            for (Navigator.Entry entry : navigator.backStack()) {
              if (!entry.system && entry.displayId == android.view.Display.DEFAULT_DISPLAY) {
                try {
                  navigator.recreate(android.view.Display.DEFAULT_DISPLAY);
                } catch (RuntimeException ignored) {
                }
                break;
              }
            }
          }
        });
    // On the bus as its process: the package, or `<package>:remote` for another of its processes.
    DeviceBus.start(AppProcesses.busAddress(), app.getPackageName());
    // The device's world, when it has one: the system services it serves, in ServiceManager.
    if (WorldServices.enabled()) {
      try {
        System.err.println("world: serving " + WorldServices.install());
      } catch (Exception e) {
        System.err.println("world: not installed: " + e);
      }
    }
    // The device's battery, networks and clock are the world's: follow them, and report changes.
    worldState = WorldDeviceState.join(state, clock);
    // What this app set while starting goes out now, and the apps already there answer.
    DeviceClipboard.joined();
    DeviceSettings.joined();
    WatchFaceDynamicColors.joined();
    deviceApps.announce();
  }

  void start() {
    displays.start();
    screen.start();
    SystemFontAliases.seed();
    if (wearStatusBar != null) wearStatusBar.start();
    if (wear != null) wear.start();
    if (wear == null && FormFactor.current() == FormFactor.PHONE) {
      Displays.edgeBack =
          new EdgeBackGesture(
              app,
              navigator,
              displayId -> {
                try {
                  key(KeyEvent.KEYCODE_BACK, false, displayId);
                } catch (JSONException e) {
                  throw new IllegalStateException(e);
                }
              });
    }
    if (home != null) home.start();
    if (phoneUi != null) phoneUi.start();
    // What --state set that no engine took when it installed (battery, network, location, ...).
    try {
      configure(LaunchState.remaining());
    } catch (Exception e) {
      throw new IllegalStateException(e.getMessage(), e);
    }
    // Created before Application.onCreate(); reported now that the channel is open.
    JSONArray providers = Providers.installed();
    if (providers.length() > 0) {
      protocol.event("providers", new Protocol.Json().put("providers", providers).object());
    }
    if (!protocol.enabled()) return;
    Thread.UncaughtExceptionHandler previousHandler = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler(
        (thread, error) -> {
          try {
            protocol.event("error", errorEventPayload(error, thread.getName()));
          } catch (Throwable ignored) {
            // Never mask the original uncaught exception.
          }
          if (previousHandler != null) previousHandler.uncaughtException(thread, error);
        });
    // Robolectric's loop sleeps until the main looper's next message or frame: a command posts one,
    // so it runs now rather than up to a frame later (what a desktop shell's input waited for).
    android.os.Handler wake = new android.os.Handler(android.os.Looper.getMainLooper());
    Thread reader =
        new Thread(
            () -> {
              try (BufferedReader in =
                  new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                  if (!line.isBlank()) {
                    inbox.add(line);
                    wake.post(() -> {});
                  }
                }
              } catch (IOException e) {
                // Treated as end of input.
              }
              // The client went away: so does the simulator.
              System.exit(0);
            },
            "simulator-control");
    reader.setDaemon(true);
    reader.start();
  }

  /** One simulator cycle, on the main thread. */
  /**
   * One cycle of the running session, outside the simulator's loop: while Espresso holds the main
   * thread ({@link InstrumentationRun}). On the main thread.
   */
  static void cycleNow() {
    Session session = current;
    if (session != null) session.cycle();
  }

  void shutdown() {
    stopRecording("quit");
    findings.stop();
    plugins.onShutdown();
  }

  /** The least the host's clock has stood ahead of the simulator's, ms; see {@link #clockFloor}. */
  private long clockFloor = Long.MAX_VALUE;

  /**
   * The least gap between the host's monotonic clock and the simulator's seen so far, updated now:
   * the simulator's clock stands still through each turn of its loop, so the least is the gap at
   * a turn's start. It falls only when the simulator's clock runs ahead of real time.
   */
  long clockFloor() {
    long gap = ee.schimke.composeai.simulator.net.HostClock.nanos() / 1_000_000 - SystemClock.uptimeMillis();
    if (gap < clockFloor) clockFloor = gap;
    return clockFloor;
  }

  void cycle() {
    clockFloor();
    findings.turnStarted();
    try {
      runCycle();
    } finally {
      findings.turnEnded();
    }
  }

  private void runCycle() {
    navigator.pump();
    if (home != null) home.cycle();
    displays.cycle();
    radios.cycle();
    prompts.cycle();
    background.cycle();
    plugins.onCycle();
    SimulatorControls.poll(protocol);
    overlay.round(FormFactor.isRound());
    android.util.DisplayMetrics metrics = app.getResources().getDisplayMetrics();
    WindowZoom.installMain(metrics.widthPixels, metrics.heightPixels);
    logcat.poll();
    notifications.cycle();
    LayoutBounds.cycle();
    if (wear != null) wear.cycle();
    if (wearStatusBar != null) {
      wearStatusBar.ambient(!screen.interactive());
      wearStatusBar.cycle();
    }
    if (phoneUi != null) phoneUi.cycle();
    if (worldState != null) worldState.cycle();
    // A clock that redraws on TIME_TICK (Wear Compose's TimeText) moves with the simulated clock.
    if (timeTick.due(clock.nowMillis())) {
      app.sendBroadcast(new Intent(Intent.ACTION_TIME_TICK));
    }
    screen.cycle();
    recordCycle();
    mirrorCycle();
    // An app installed beside another (--install) or a bare device boots into NoAppActivity, which
    // finishes at once: ready with nothing on screen, or `start` waits on it forever.
    if (!ready && (navigator.top() != null || ApkAppLoader.noLaunch())) {
      ready = true;
      Startup.mark(Startup.READY);
      JSONObject info = info();
      try {
        info.put("startup", Startup.describe());
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
      protocol.event("ready", info);
    }
    long now = SystemClock.uptimeMillis();
    while (!deferred.isEmpty() && deferred.peek().at <= now) {
      Deferred next = deferred.poll();
      try {
        next.action.run();
      } catch (Throwable t) {
        protocol.event("error", errorEventPayload(t, Thread.currentThread().getName()));
      }
    }
    String line;
    while (deferred.isEmpty() && (line = inbox.poll()) != null) handle(line, channel());
    // A peer plays a device: it answers the app whatever the control channel is waiting for (a
    // `wait`, a settle), as a radio answers while a person waits on the screen.
    PeerLine fromPeer;
    while ((fromPeer = peerInbox.poll()) != null) handle(fromPeer.line(), fromPeer.replies());
  }

  /** Runs [action] on the main thread once [delayMs] of simulated time has passed. */
  private void later(long delayMs, Runnable action) {
    deferred.add(new Deferred(SystemClock.uptimeMillis() + delayMs, deferredSequence++, action));
  }

  /** The uptime the last deferred action is due at, or now. */
  private long busyUntil() {
    long until = SystemClock.uptimeMillis();
    for (Deferred d : deferred) until = Math.max(until, d.at);
    return until;
  }

  private void handle(String line, Replies replies) {
    Object id = null;
    try {
      JSONObject command = new JSONObject(line);
      id = command.opt("id");
      String name = command.getString("cmd");
      if (!name.equals("ping")
          && !name.equals("touch")
          && !(name.equals("touchpad") && command.has("action"))
          && !name.equals("scroll")
          && !name.equals("screenshot")) {
        overlay.status(summary(name, command));
      }
      JSONObject shell = null;
      if (name.equals("shell")) {
        // An adb shell line: run the command it translates to, and say what that was.
        shell = shellCommand(command);
        if (command.has("settleMs")) shell.put("settleMs", command.get("settleMs"));
        command = shell;
        name = command.getString("cmd");
        if (name.equals("shell")) throw new IllegalArgumentException("shell inside shell");
      }
      if (name.equals("quit") && replies != channel()) {
        throw new IllegalArgumentException("a peer cannot quit the simulator");
      }
      if (name.equals("quit")) {
        // Wait for any already-captured inline screenshot to finish encoding and flush its reply
        // before acknowledging quit and exiting the JVM.
        screenshotEncoder.shutdown();
        try {
          screenshotEncoder.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        // The reply goes out first and is flushed (the protocol stream autoflushes per line).
        protocol.ok(id, new Protocol.Json().put("quitting", true).object());
        System.exit(0);
        return;
      }
      if (name.equals("wait") && "still".equals(command.optString("until"))) {
        // Answers once the screen has come to rest (or at the timeout), not after a fixed delay.
        long now = SystemClock.uptimeMillis();
        // With `display`, that display's picture: a projected activity's on the glasses' display.
        Integer stillDisplay = command.has("display") ? displays.target(command) : null;
        untilStill(
            replies,
            id,
            new Stillness(
                now,
                command.optLong("quietMs", Stillness.DEFAULT_QUIET_MS),
                command.optLong("ms", Stillness.DEFAULT_TIMEOUT_MS)),
            stillDisplay,
            null,
            System.nanoTime(),
            0);
        return;
      }
      if (name.equals("capture")) {
        // Answers when the capture ends (FrameCapture), as a `wait` does; commands wait behind it.
        startCapture(replies, id, command);
        return;
      }
      if (name.equals("screenshot")
          && replies == channel()
          && shell == null
          && !command.has("path")
          && !"all".equals(command.optString("display"))
          && command.optLong("settleMs", 0) == 0) {
        // Capture the raw pixels synchronously on the main thread so the frame matches this exact
        // point in the command stream, then hash and compress off the main thread.
        ScreenshotEncoder.CapturedFrame captured = captureInlineScreenshot(command);
        Object replyId = id;
        // A viewer's video of this display: used on the encoder's thread alone.
        int shown = displays.target(command);
        boolean keyFrame = command.optBoolean("key");
        screenshotEncoder.execute(
            () -> {
              try {
                ScreenVideo video =
                    "h264".equals(captured.format()) && ScreenRecording.ffmpeg() != null
                        ? videos.computeIfAbsent(
                            shown, d -> new ScreenVideo(ScreenRecording::startFfmpeg))
                        : null;
                replies.ok(replyId, ScreenshotEncoder.encode(captured, video, keyFrame));
              } catch (Throwable t) {
                replies.error(replyId, describe(t));
              }
            });
        return;
      }
      if (name.equals("leaks")
          && ee.schimke.composeai.simulator.leaks.LeakDetector.waitsForAnalysis(command)) {
        // A heap dump and Shark's analysis take seconds: on the detector's thread, answered when
        // done, while the device runs on.
        Object replyId = id;
        ee.schimke.composeai.simulator.leaks.LeakDetector.analyze(
            command, result -> replies.ok(replyId, result));
        return;
      }
      boolean streamingTouchpad = name.equals("touchpad") && command.has("action");
      boolean uiChanging = !streamingTouchpad && changesUi(name, command);
      if (uiChanging) findings.input();
      JSONObject ran = run(name, command);
      findings.answered(name, ran);
      if (replies != channel()) {
        // A peer's command is a device acting, not a step of a script: it isn't held by the
        // control channel's settles and waits. Its own `wait` (or a `settleMs`) still delays its
        // reply, on the simulator's clock, without holding the control channel either.
        long delay =
            name.equals("wait")
                ? command.optLong("settleMs", command.optLong("ms", 0))
                : command.optLong("settleMs", 0);
        if (delay > 0) {
          Object replyId = id;
          wakeMain.postDelayed(() -> replies.ok(replyId, ran), delay);
        } else {
          replies.ok(id, ran);
        }
        return;
      }
      JSONObject result =
          shell == null
              ? ran
              : new Protocol.Json().put("command", shell).put("result", ran).object();
      long settle =
          name.equals("wait")
              ? command.optLong("settleMs", command.optLong("ms", 0))
              : command.optLong(
                  "settleMs",
                  SessionSettle.defaultMs(
                      name, uiChanging, FormFactor.current() == FormFactor.WEAR));
      long replyIn = busyUntil() - SystemClock.uptimeMillis() + settle;
      if (replyIn > 0) {
        Object replyId = id;
        later(replyIn, () -> replies.ok(replyId, result));
      } else {
        replies.ok(id, result);
      }
    } catch (Throwable t) {
      if (isAppCrash(t)) {
        protocol.event("error", errorEventPayload(t, Thread.currentThread().getName()));
      }
      replies.error(id, describe(t));
    }
  }

  /**
   * Samples [display] (the default one when null) after [delayMs], then once per {@link
   * Stillness#pollMs()}, until [still] says the wait is over, then answers [id] with whether the
   * screen came to rest ({@code still}), {@code waitedMs} on the simulator's (virtual) clock and
   * {@code wallMs} of real time since [startNanos]. Further commands wait behind it, as behind any
   * settle. A wait starts with a sample at once, so a screen already at rest is proven still by two
   * samples one quiet period apart, rather than after a period spent waiting for the first.
   */
  private void untilStill(
      Replies replies,
      Object id,
      Stillness still,
      Integer display,
      int[] previous,
      long startNanos,
      long delayMs) {
    later(
        delayMs,
        () -> {
          try {
            long now = SystemClock.uptimeMillis();
            int[] pixels;
            try {
              pixels =
                  pixels(display == null ? ui.takeScreenshot() : Displays.capture(display));
            } catch (Exception e) {
              pixels = null;
            }
            boolean changed = previous == null || !Arrays.equals(previous, pixels);
            if (still.frame(now, pixels != null, changed)) {
              replies.ok(
                  id,
                  new Protocol.Json()
                      .put("still", still.still())
                      .put("waitedMs", still.waitedMs(now))
                      .put("wallMs", (System.nanoTime() - startNanos) / 1_000_000)
                      .object());
            } else {
              untilStill(replies, id, still, display, pixels, startNanos, still.pollMs());
            }
          } catch (Throwable t) {
            replies.error(id, describe(t));
          }
        });
  }

  /** The bitmap's pixels with its size in front, or null when nothing was on screen. */
  private static int[] pixels(Bitmap bitmap) {
    if (bitmap == null) return null;
    try {
      int width = bitmap.getWidth();
      int height = bitmap.getHeight();
      int[] pixels = new int[2 + width * height];
      pixels[0] = width;
      pixels[1] = height;
      bitmap.getPixels(pixels, 2, width, 0, 0, width, height);
      return pixels;
    } finally {
      bitmap.recycle();
    }
  }

  private boolean changesUi(String name, JSONObject command) {
    // A plugin's command: the plugin that handles it decides.
    Boolean plugin = plugins.changesUi(name, command);
    if (plugin != null) return plugin;
    if ("controls".equals(name)
        || DeviceDisplay.changesUi(name)
        || DeviceState.changesUi(name)
        || Displays.changesUi(name)
        || ScreenPower.changesUi(name)
        || HomeScreen.changesUi(name)
        || WearSystemUi.changesUi(name)
        || NotificationStream.changesUi(name)
        || PhoneSystemUi.changesUi(name)
        || Radios.changesUi(name)
        || SystemPrompts.changesUi(name)
        || BackgroundWork.changesUi(name)) {
      return true;
    }
    switch (name) {
      // A state document's sections are commands that may change the UI; settle as they would.
      case "configure":
      case "clock":
      case "tap":
      case "longPress":
      case "swipe":
      case "rotary":
      case "touchpad":
      case "key":
      case "text":
      case "back":
      case "finish":
      case "launch":
      case "startActivity":
      case "foreground":
      case "split":
      case "startService":
      case "stopService":
      case "bindService":
      case "unbindService":
      case "broadcast":
      case "qualifiers":
      case "forceStop":
      case "clearData":
      case "kill":
      case "recreate":
      case "hotswap":
      case "savedState":
      case "display":
      case "settings":
      case "content":
      case "pick":
      case "browser":
      case "webview":
      case "assistant":
      case "appfunctions":
      case "setprop":
      case "sysprops":
        return true;
      default:
        return SessionSettle.changesUi(name, command);
    }
  }

  /**
   * Applies a state document's sections as the commands they name, in order: the {@code
   * configure} command's {@code state}, and at launch the sections no engine took at install (see
   * {@link LaunchState}). A section the device has no command for (an {@code auth} section on an
   * image without Google Play services, a {@code widgets} one on a watch) is reported and skipped,
   * so one file can describe several form factors; a command that fails stops the launch.
   */
  private JSONObject configure(java.util.Map<String, List<JSONObject>> sections) throws Exception {
    JSONArray applied = new JSONArray();
    JSONArray skipped = new JSONArray();
    for (java.util.Map.Entry<String, List<JSONObject>> section : sections.entrySet()) {
      boolean ran = false;
      for (JSONObject entry : section.getValue()) {
        try {
          run(section.getKey(), entry);
          ran = true;
        } catch (IllegalArgumentException e) {
          if (e.getMessage() == null || !e.getMessage().startsWith("unknown command")) {
            throw new IllegalArgumentException(
                "state section '" + section.getKey() + "': " + e.getMessage(), e);
          }
          System.err.println(
              "android-simulator: state section '" + section.getKey() + "' skipped: " + e.getMessage());
          break;
        } catch (Exception e) {
          throw new IllegalStateException(
              "state section '" + section.getKey() + "': " + e.getMessage(), e);
        }
      }
      (ran ? applied : skipped).put(section.getKey());
    }
    return new Protocol.Json().put("applied", applied).put("skipped", skipped).object();
  }

  private JSONObject run(String name, JSONObject c) throws Exception {
    if ("peer".equals(name)) return peers().command(c);
    JSONObject emulated = display.command(name, c);
    if (emulated == null) emulated = state.command(name, c);
    if (emulated == null) emulated = displays.command(name, c);
    if (emulated == null) emulated = screen.command(name, c);
    if (emulated == null) emulated = plugins.handleCommand(name, c);
    if (emulated == null && wear != null) emulated = wear.command(name, c);
    if (emulated == null && wearStatusBar != null) emulated = wearStatusBar.command(name, c);
    if (emulated == null && "whs".equals(name) && WearHealthServices.current() != null) {
      emulated = WearHealthServices.current().command(c);
    }
    if (emulated == null && "health".equals(name) && fallbackSystemData != null) {
      emulated = fallbackSystemData.command(c);
    }
    if (emulated == null && "clock".equals(name)) {
      emulated =
          WatchState.current() != null ? WatchState.current().clockCommand(c) : clock.command(c);
    }
    if (emulated == null && WatchState.current() != null) {
      switch (name) {
        case "weather":
          emulated = WatchState.current().weatherCommand(c);
          break;
        case "accel":
          emulated = WatchState.current().accelCommand(c);
          break;
        default:
          break;
      }
    }
    if (emulated == null && phoneUi != null) emulated = phoneUi.command(name, c);
    if (emulated == null) emulated = handoffs.command(name, c);
    if (emulated == null) emulated = notifications.command(name, c);
    if (emulated == null) emulated = launcherCommand(name, c);
    if (emulated == null) emulated = radios.command(name, c);
    if (emulated == null) emulated = prompts.command(name, c);
    if (emulated == null) emulated = background.command(name, c);
    if (emulated != null) return emulated;
    switch (name) {
      case "ping":
        return new Protocol.Json().put("uptimeMs", SystemClock.uptimeMillis()).object();
      case "hotswap":
        return HotReload.swap(c, navigator);
      case "info":
        return c.has("display") ? info(displays.target(c)) : info();
      case "wait":
        // The settle delay is the whole command.
        return new Protocol.Json().put("waitedMs", c.optLong("settleMs", c.optLong("ms"))).object();
      case "activities":
        return new Protocol.Json().put("activities", navigator.describeStack()).object();
      case "services":
        return new Protocol.Json().put("services", navigator.describeServices()).object();
      case "components":
        return components();
      case "debugSurface":
        return debugSurface(c);
      case "debugApp":
        return debugApp(c);
      case "companion":
        return CompanionDevices.command(c);
      case "credentials":
        return Credentials.command(c);
      case "assistant":
        return appActions.command(c);
      case "appfunctions":
        return appFunctions.command(c);
      case "foreground":
        return deviceApps.command(c);
      case "split":
        return deviceApps.splitCommand(c);
      case "dataLayer":
        try {
          if (DataLayerLink.started() && c.has("action")) return DataLayer.agentCurrent(c);
          if (DataLayerLink.started()) {
            // As if the app's android_wear_capabilities declared (or dropped) one: lets an agent
            // stand in for a capability an app forgot, and see what its peer does with it.
            if (c.has("addCapability")) {
              DataLayer.get().setLocalCapability(c.getString("addCapability"), true);
            }
            if (c.has("removeCapability")) {
              DataLayer.get().setLocalCapability(c.getString("removeCapability"), false);
            }
            if (c.has("oauthResponse")) {
              return DataLayer.get()
                  .answerAuth(c.getString("oauthResponse"), c.optInt("errorCode", -1));
            }
          }
          JSONObject state = DataLayerLink.started() ? DataLayer.describeCurrent() : null;
          if (state == null) {
            throw new IllegalStateException(
                "no data layer: the app does not include Play services Wearable, or the device"
                    + " image has no Play services");
          }
          return state;
        } catch (LinkageError e) {
          throw new IllegalStateException(
              "no data layer: app does not include Play services Wearable");
        }
      case "configure":
        return configure(LaunchState.parse(c.getJSONObject("state")));
      case "playServices":
        if (c.has("state")) PlayServicesPackages.change(app, c.getString("state"));
        return PlayServicesPackages.describe();
      case "systemImage":
        return SystemImageProfile.current().describe(Build.VERSION.SDK_INT);
      case "plugins":
        return plugins.describe();
      case "controls":
        return SimulatorControls.command(c);
      case "http":
        return HttpInspector.command(c);
      case "prefs":
        return ee.schimke.composeai.simulator.inspect.PrefsInspector.command(app, c);
      case "datastore":
        return commandError(() -> ee.schimke.composeai.simulator.inspect.PrefsInspector.datastore(app, c));
      case "db":
        return commandError(
            () -> ee.schimke.composeai.simulator.inspect.DatabaseInspector.command(app, c));
      case "navigation":
        return navigation(c);
      case "audio":
        return AudioControl.command(app, c);
      case "pcap":
        return pcap(c);
      case "networkSecurity":
        return NetworkSecurity.command(c);
      case "inspector":
        return WindowZoom.openTool(c.getString("open"));
      case "hierarchy":
        {
          if ("uiautomator".equals(c.optString("format"))) {
            int displayId = displays.target(c);
            int rotation =
                displayId == android.view.Display.DEFAULT_DISPLAY ? display.rotation() : 0;
            Hierarchy.Node window = new Hierarchy().activeWindow(displayId);
            return new Protocol.Json().put("xml", UiAutomatorDump.xml(window, rotation)).object();
          }
          List<Hierarchy.Node> windows = snapshot(displays.target(c));
          if (c.optBoolean("flat", false)) {
            JSONObject flat = new Protocol.Json().put("nodes", Hierarchy.flatten(windows)).object();
            if (c.has("path")) {
              File file = outputFile(c);
              file.getAbsoluteFile().getParentFile().mkdirs();
              java.nio.file.Files.writeString(file.toPath(), flat.toString(2));
              flat.put("path", file.getPath());
            }
            return flat;
          }
          JSONArray array = new JSONArray();
          for (Hierarchy.Node window : windows) array.put(window.toJson(true));
          return new Protocol.Json().put("windows", array).object();
        }
      case "composition":
        {
          // The Compose tree (the Layout Inspector's), with recomposition counts once counting.
          if (c.has("count")) ComposeTree.count(c.getBoolean("count"), app.getClassLoader());
          return ComposeTree.snapshot(
              Hierarchy.shownRoots(navigator.hiddenWindowTokens(), displays.target(c)));
        }
      case "theme":
        // The Material themes and fonts on screen, as compose/theme and fonts/used report them.
        return ComposeTheme.snapshot(
            Hierarchy.shownRoots(navigator.hiddenWindowTokens(), displays.target(c)), app);
      case "data":
        // compose-preview-daemon's data products (lib-extractors/), by kind, per Compose root;
        // `record` starts (true) or stops (false) one that accrues while the app runs.
        return DataExtractors.command(
            Hierarchy.shownRoots(navigator.hiddenWindowTokens(), displays.target(c)),
            app.getClassLoader(),
            c.has("kind") ? c.getString("kind") : null,
            c.has("record") ? c.getBoolean("record") : null,
            c.optBoolean("reset", false));
      case "nodeAt":
        {
          // The layout inspector's pick, for agents: the node drawn at a device pixel.
          Hierarchy.Node node =
              Hierarchy.nodeAt(snapshot(displays.target(c)), c.getInt("x"), c.getInt("y"));
          return new Protocol.Json().put("node", node == null ? null : node.toJson(false)).object();
        }
      case "find":
        {
          JSONArray array = new JSONArray();
          List<Hierarchy.Node> windows = snapshot(displays.target(c));
          for (Hierarchy.Node node : Hierarchy.find(windows, selector(c))) {
            array.put(withCover(node.toJson(false), windows, node));
          }
          return new Protocol.Json().put("nodes", array).object();
        }
      case "tap":
      case "longPress":
      case "swipe":
      case "rotary":
        {
          // A sleeping screen wakes on the first touch or turn, which goes no further.
          JSONObject woke = onDefaultDisplay(c) ? screen.input(name) : null;
          if (woke != null) return woke;
          if (name.equals("tap")) return tap(c, 0);
          if (name.equals("longPress")) return tap(c, c.optLong("durationMs", 800));
          if (name.equals("swipe")) return swipe(c);
          return rotary(c);
        }
      case "touch":
        return touch(c);
      case "touchpad":
        return touchpad(c);
      case "scroll":
        return scroll(c);
      case "key":
        {
          Object keys = c.get("key");
          boolean longPress = c.optBoolean("longPress", false);
          int target = displays.target(c);
          int meta = metaState(c.opt("meta"));
          if (!(keys instanceof JSONArray)) return key(keyCode(keys), longPress, target, meta);
          JSONArray codes = new JSONArray();
          for (int i = 0; i < ((JSONArray) keys).length(); i++) {
            codes.put(
                key(keyCode(((JSONArray) keys).get(i)), longPress, target, meta).get("keyCode"));
          }
          return new Protocol.Json().put("keyCodes", codes).object();
        }
      case "back":
        return key(KeyEvent.KEYCODE_BACK, false, displays.target(c));
      case "text":
        return text(c.getString("text"), displays.target(c), c.optBoolean("replace", false));
      case "finish":
        return navigator.finishTop(displays.target(c));
      case "screenshot":
        return screenshot(c);
      case "screenrecord":
        return screenrecord(c);
      case "displayList":
        {
          // The frame as drawing operations (displaylist/1) rather than pixels; images are sent
          // once per display until a frame asks for a reset.
          JSONObject frame =
              DisplayLists.recordDisplay(
                  displays.target(c), c.optBoolean("reset", false), c.optBoolean("whole", false));
          if (c.has("path")) {
            File file = outputFile(c);
            file.getAbsoluteFile().getParentFile().mkdirs();
            java.nio.file.Files.writeString(file.toPath(), frame.toString());
            return new Protocol.Json()
                .put("path", file.getPath())
                .put("ops", frame.getJSONArray("ops").length())
                .put("rasters", frame.getInt("rasters"))
                .object();
          }
          return frame;
        }
      case "launch":
        {
          checkPackage(c);
          // From the home screen's icon: a running app's task comes forward.
          if (home != null && !c.has("display")) return home.launch();
          Intent launcher = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
          if (launcher == null) throw new IllegalStateException("the app has no launcher activity");
          return navigator.startActivity(launcher, -1, launchOptions(c), savedState(c));
        }
      case "startActivity":
        {
          Intent intent = intent(c);
          if (home != null && intent.hasCategory(Intent.CATEGORY_HOME)) return home.goHome();
          if (homeApp && isHomeIntent(intent)) return deviceApps.goHome();
          JSONObject inOtherApp = deviceApps.startInOtherApp(intent);
          if (inOtherApp != null) return inOtherApp;
          JSONObject inSystemApp = navigator.startInSystemApp(intent);
          if (inSystemApp != null) return inSystemApp;
          android.os.Bundle savedState = savedState(c);
          if (c.optBoolean("forceStop", false)) navigator.forceStop();
          return navigator.startActivity(intent, -1, launchOptions(c), savedState);
        }
      case "zoom":
        return WindowZoom.command(c.has("value") ? String.valueOf(c.get("value")) : null);
      case "kill":
        checkPackage(c);
        return navigator.kill();
      case "recreate":
        return navigator.recreate(displays.target(c));
      case "savedState":
        return navigator.savedState(displays.target(c));
      case "startService":
        return navigator.startService(intent(c));
      case "stopService":
        return navigator.stopService(intent(c));
      case "bindService":
        return navigator.bindService(intent(c));
      case "unbindService":
        return navigator.unbindService(intent(c));
      case "broadcast":
        return navigator.broadcast(intent(c));
      case "query":
        return device.content(c);
      case "content":
        return device.content(c);
      case "permissions":
        checkPackage(c);
        return navigator.permissions.command(c);
      case "appops":
        return appops(c);
      case "appSettings":
        checkPackage(c);
        return appSettings.command(c);
      case "roles":
        checkPackage(c);
        return DeviceHome.command(app, c);
      case "sms":
        checkPackage(c);
        return SmsMessages.command(app, navigator, c);
      case "telephony":
        checkPackage(c);
        return telephony(c);
      case "camera":
        checkPackage(c);
        return VirtualCamera.command(c);
      case "microphone":
        checkPackage(c);
        return VirtualMicrophone.command(c);
      case "toasts":
        checkPackage(c);
        return Toasts.command(c);
      case "accessibility":
        return accessibilityDump();
      case "screenReader":
        return screenReader.command(c, navigator.hiddenWindowTokens(), displays.target(c));
      case "focus":
        {
          int target = displays.target(c);
          return keyboardFocus.command(
              c,
              target,
              // A few frames, for what focus changes on the screen: a TV's menu opens and shows its
              // labels, and a list scrolls.
              () ->
                  org.robolectric.shadows.ShadowLooper.idleMainLooper(
                      FOCUS_FRAMES_MS, java.util.concurrent.TimeUnit.MILLISECONDS),
              () -> snapshot(target));
        }
      case "pick":
        return pickers.command(c);
      case "browser":
        return browser(c);
      case "webview":
        return WebViews.command(c);
      case "settings":
        return device.settings(c);
      case "display":
        return device.display(c);
      case "getprop":
        return device.getprop(c);
      case "setprop":
        return device.setprop(c);
      case "sysprops":
        // The SYSPROPS_TRANSACTION poke (`service call activity 1599295570`): windows re-read.
        LayoutBounds.apply();
        return new Protocol.Json()
            .put("output", "Result: Parcel(00000000    '....')")
            .object();
      case "package":
        if (wear != null && PROTOLAYOUT_RENDERER.equals(c.optString("package", null))) {
          return protolayoutRenderer();
        }
        checkPackage(c);
        return device.packageInfo();
      case "packages":
        return device.packages(c);
      case "logcat":
        return logcat.command(c);
      case "instrument":
        return HelperInstrumentations.command(c, app, protocol);
      case "deviceProcess":
        return DeviceProcesses.command(c, protocol);
      case "localSocket":
        return LocalSockets.command(c);
      case "findings":
        return findings.command(c);
      case "errors":
        return AppErrors.command(c);
      case "serviceStubs":
        return ServiceStubs.command(c);
      case "leaks":
        return ee.schimke.composeai.simulator.leaks.LeakDetector.command(c);
      case "strictMode":
        return StrictModeWatch.command(c);
      case "localization":
        return localization(c);
      case "privacy":
        {
          ee.schimke.composeai.simulator.privacy.PrivacyAudit audit =
              ee.schimke.composeai.simulator.privacy.PrivacyAudit.getOrCreate(app);
          ee.schimke.composeai.simulator.privacy.PrivacyAudit.attachEventSink(
              app, body -> protocol.event("privacy", body));
          return audit.command(c);
        }
      case "files":
        checkPackage(c);
        return files.command(c);
      case "snapshotData":
        {
          File to = new File(c.getString("to")).getAbsoluteFile();
          JSONObject snapshot = files.snapshot(to);
          navigator.permissions.saveTo(to);
          appSettings.saveTo(to);
          return snapshot;
        }
      case "snapshot":
        return commandError(() -> snapshot(c));
      case "exportData":
        {
          // snapshotData, zipped into the answer: for a host that cannot read this JVM's files
          // (a service's runner, behind a jail), to hand the app's data to another machine.
          File to = java.nio.file.Files.createTempDirectory("export-data").toFile();
          try {
            File snapshotDir = new File(to, "data");
            JSONObject snapshot = files.snapshot(snapshotDir);
            navigator.permissions.saveTo(snapshotDir);
            appSettings.saveTo(snapshotDir);
            byte[] zip = DataArchive.zip(snapshotDir);
            return new Protocol.Json()
                .put("files", snapshot.optInt("files", 0))
                .put("bytes", zip.length)
                .put("zip", Base64.getEncoder().encodeToString(zip))
                .object();
          } finally {
            DataArchive.deleteTree(to);
          }
        }
      case "backup":
        checkPackage(c);
        return new AppBackup(app).command(c);
      case "forceStop":
        {
          checkPackage(c);
          JSONObject stopped = navigator.forceStop();
          app.getSystemService(NotificationManager.class).cancelAll();
          return stopped;
        }
      case "clearData":
        {
          checkPackage(c);
          JSONObject stopped = navigator.forceStop();
          app.getSystemService(NotificationManager.class).cancelAll();
          navigator.permissions.reset();
          int deleted = files.clear();
          // Notify active plugins (for example, Restore Credentials deletes the app's restore key).
          plugins.onClearData(app.getPackageName());
          return new Protocol.Json()
              .put("stopped", stopped)
              .put("deletedFiles", deleted)
              .put(
                  "note",
                  "the process lives on: in-memory state (open databases, cached preferences,"
                      + " singletons) survives until the simulator is relaunched")
              .object();
        }
      case "qualifiers":
        return qualifiers(c.getString("value"));
      default:
        throw new IllegalArgumentException("unknown command: " + name);
    }
  }

  private boolean onDefaultDisplay(JSONObject c) {
    return displays.target(c) == android.view.Display.DEFAULT_DISPLAY;
  }

  /**
   * The version the simulated system UI answers to {@code DEBUG_SURFACE --es operation version},
   * which Android Studio asks before every Wear launch and refuses below 2. 4 is the version its
   * tile, Wear Widget, complication, and declarative (Watch Face Format) watch face launches use.
   */
  static final int DEBUG_SURFACE_VERSION = 4;

  /**
   * The Wear system app that draws Wear Widgets on a watch. Android Studio's Wear Widget launch
   * reads its {@code versionName} from {@code dumpsys package} and refuses one below 1.6.1; the
   * simulator hosts Wear Widgets itself, so on a watch it answers as a renderer that can.
   */
  static final String PROTOLAYOUT_RENDERER = "com.google.android.wearable.protolayout.renderer";

  static final String PROTOLAYOUT_RENDERER_VERSION = "1.6.1";

  private static JSONObject protolayoutRenderer() {
    return new Protocol.Json()
        .put(
            "output",
            "Packages:\n"
                + "  Package ["
                + PROTOLAYOUT_RENDERER
                + "] (simulated: the simulator hosts Wear Widgets itself):\n"
                + "    versionName="
                + PROTOLAYOUT_RENDERER_VERSION
                + "\n")
        .object();
  }

  /** The package {@code am set-debug-app} named, or null. */
  private String debugApp;

  /**
   * {@code am set-debug-app} / {@code clear-debug-app}, and the {@code DEBUG_SURFACE} operations of
   * the same names, which Android Studio sends around a Debug launch of a Wear surface. Recorded and
   * acknowledged; this process does not wait for a debugger ({@code -w}) once it runs: the {@code
   * --adb} device starts the app's process again stopped for one on its next {@code am start}, and
   * {@code --wait-for-debugger} stops a launch before {@code main}.
   */
  private JSONObject debugApp(JSONObject c) {
    String pkg = c.optString("package", null);
    if (pkg != null) checkPackage(c);
    debugApp = pkg;
    return new Protocol.Json().put("debugApp", pkg == null ? JSONObject.NULL : pkg).put("waitsForDebugger", false).object();
  }

  /**
   * Android Studio's Wear surface launches ({@code am broadcast -a …DEBUG_SURFACE} and {@code
   * …DEBUG_SYSUI}, translated by {@link AdbShell#debugSurface}): a tile or Wear Widget goes into the
   * watch's carousel and shows, as the Wear OS system UI does; a watch face or complication goes to
   * {@link WatchFaceHost}; on a phone with the home screen, {@code add-widget} places an app widget. The reply's {@code index} is the carousel page, which
   * {@code show-tile} takes back; a reply's {@code data} is the broadcast's result data.
   */
  private JSONObject debugSurface(JSONObject c) throws Exception {
    String operation = c.getString("operation");
    switch (operation) {
      case "version":
        return new Protocol.Json().put("data", String.valueOf(DEBUG_SURFACE_VERSION)).object();
      case "set-debug-app":
        {
          debugApp(c);
          return new Protocol.Json().put("data", "Set debug app to " + debugApp).object();
        }
      case "clear-debug-app":
        debugApp(new JSONObject());
        return new JSONObject();
      case "add-tile":
      case "add-widget":
        if (wear != null) {
          return run(
              "tiles",
              new Protocol.Json().put("op", "add").put("component", c.getString("component")).object());
        }
        if (home != null && operation.equals("add-widget")) {
          return run(
              "widget",
              new Protocol.Json()
                  .put("action", "add")
                  .put("provider", c.getString("component"))
                  .object());
        }
        throw new IllegalStateException(
            "DEBUG_SURFACE " + operation + " needs the system UI: launch with --launcher");
      case "show-tile":
        if (wear == null) throw new IllegalStateException("show-tile needs the Wear system UI");
        return run(
            "tiles", new Protocol.Json().put("op", "show").put("index", c.optInt("index", 0)).object());
      case "remove-tile":
      case "remove-widget":
        if (wear == null) throw new IllegalStateException(operation + " needs the Wear system UI");
        return run(
            "tiles",
            new Protocol.Json().put("op", "remove").put("component", c.getString("component")).object());
      case "show-watchface":
        if (wear == null) throw new IllegalStateException("show-watchface needs the Wear system UI");
        return run("home", new JSONObject());
      case "set-watchface":
        if (wear == null) throw new IllegalStateException("set-watchface needs the Wear system UI");
        if (!c.has("component")) {
          return run(
              "watchface",
              new Protocol.Json()
                  .put("op", "set")
                  .put("watchFaceId", c.optString("watchFaceId", app.getPackageName()))
                  .object());
        }
        return run(
            "watchface",
            new Protocol.Json().put("op", "set").put("component", c.getString("component")).object());
      case "set-complication":
        if (wear == null) {
          throw new IllegalStateException("set-complication needs the Wear system UI");
        }
        {
          Protocol.Json command =
              new Protocol.Json()
                  .put("op", "complication")
                  .put("component", c.getString("component"))
                  .put("slot", c.optInt("slot", 0))
                  .put("type", c.getInt("type"));
          if (c.has("watchface")) command.put("watchface", c.getString("watchface"));
          return run("watchface", command.object());
        }
      case "unset-complication":
        if (wear == null) return new JSONObject();
        {
          Protocol.Json command = new Protocol.Json().put("op", "uncomplication");
          if (c.has("component")) command.put("component", c.getString("component"));
          return run("watchface", command.object());
        }
      case "unset-watchface":
        if (wear == null) return new JSONObject();
        return run("watchface", new Protocol.Json().put("op", "unset").object());
      default:
        throw new IllegalArgumentException(
            "DEBUG_SURFACE " + operation + " is not a Wear system UI operation the simulator knows");
    }
  }

  /** An intent the system answers with the home screen: {@code HOME}, to no app's activity. */
  private static boolean isHomeIntent(Intent intent) {
    if (!intent.hasCategory(Intent.CATEGORY_HOME)) return false;
    String pkg =
        intent.getComponent() != null ? intent.getComponent().getPackageName() : intent.getPackage();
    return pkg == null || pkg.equals(DeviceHome.packageName());
  }

  /** The home screen's and widgets' commands; refused without {@code --launcher} where needed. */
  private JSONObject launcherCommand(String name, JSONObject c) throws JSONException {
    if (home != null) return home.command(name, c);
    if (homeApp && name.equals("home")) return deviceApps.goHome();
    if (name.equals("widgets")) return widgets.command(name, c);
    if (HomeScreen.needsLauncher(name)) {
      throw new IllegalStateException(name + " needs the home screen: launch with --launcher");
    }
    return null;
  }

  // ---------------------------------------------------------------------------------------------
  // Read

  /**
   * {@link #info()}, with {@code width}, {@code height}, {@code density} and {@code activity} those
   * of display [displayId]: its size in pixels and its top activity.
   */
  JSONObject info(int displayId) throws JSONException {
    JSONObject json = info();
    if (displayId == android.view.Display.DEFAULT_DISPLAY) return json;
    JSONObject d = displays.describe(displayId);
    json.put("width", d.getInt("width"));
    json.put("height", d.getInt("height"));
    json.put("density", d.getInt("densityDpi") / 160f);
    Navigator.Entry top = navigator.top(displayId);
    json.put("activity", top == null ? null : top.activity().getClass().getName());
    json.put("displayId", displayId);
    return json;
  }

  JSONObject info() {
    DisplayMetrics metrics = app.getResources().getDisplayMetrics();
    Protocol.Json json = new Protocol.Json();
    json.put("package", app.getPackageName());
    try {
      PackageInfo pkg = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
      json.put("versionName", pkg.versionName);
    } catch (PackageManager.NameNotFoundException e) {
      json.put("versionName", null);
    }
    json.put("application", app.getClass().getName());
    json.put("sdk", Build.VERSION.SDK_INT);
    json.put("formFactor", FormFactor.current().id());
    json.put("qualifiers", RuntimeEnvironment.getQualifiers());
    json.put("round", FormFactor.isRound());
    json.put("width", metrics.widthPixels);
    json.put("height", metrics.heightPixels);
    json.put("density", metrics.density);
    json.put("display", display.describe());
    json.put("displays", displays.list());
    Navigator.Entry top = navigator.top();
    json.put("activity", top == null ? null : top.activity().getClass().getName());
    json.put("screen", screen.state());
    json.put("keyboardShown", Displays.keyboardShown(android.view.Display.DEFAULT_DISPLAY));
    try {
      json.put(
          "screenFingerprint",
          ScreenFingerprint.of(snapshot(android.view.Display.DEFAULT_DISPLAY)));
    } catch (Throwable ignored) {
      json.put("screenFingerprint", "");
    }
    if (DeviceBus.enabled()) {
      json.put("onScreen", deviceApps.onScreen());
      json.put("split", deviceApps.describeSplit());
      json.put("otherApps", new JSONArray(DevicePeers.packages()));
    }
    if (wear != null) json.put("surface", wear.surface());
    if (home != null) json.put("surface", home.surface());
    if (phoneUi != null) json.put("surface", phoneUi.surface());
    if (shareSheet != null && shareSheet.open()) json.put("surface", "shareSheet");
    json.put("backStack", navigator.backStack().size());
    json.put("services", navigator.describeServices().length());
    return json.object();
  }

  private JSONObject components() throws PackageManager.NameNotFoundException {
    int flags =
        PackageManager.GET_ACTIVITIES
            | PackageManager.GET_SERVICES
            | PackageManager.GET_RECEIVERS
            | PackageManager.GET_PROVIDERS;
    PackageInfo pkg = app.getPackageManager().getPackageInfo(app.getPackageName(), flags);
    Intent launcher =
        app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
    return new Protocol.Json()
        .put(
            "launcher",
            launcher == null || launcher.getComponent() == null
                ? null
                : launcher.getComponent().getClassName())
        .put("activities", names(pkg.activities))
        .put("services", names(pkg.services))
        .put("receivers", names(pkg.receivers))
        .put("providers", names(pkg.providers))
        .object();
  }

  private JSONObject navigation(JSONObject c) throws JSONException {
    if (c.optBoolean("clear", false)) NavigationInspector.clear();
    int displayId = displays.target(c);
    Navigator.Entry top = navigator.top(displayId);
    List<String> stack = new ArrayList<>();
    for (Navigator.Entry entry : navigator.backStack()) {
      if (entry.displayId == displayId && entry.isApps()) {
        stack.add(entry.activity().getClass().getName());
      }
    }
    List<String> declared = new ArrayList<>();
    try {
      PackageInfo pkg =
          app.getPackageManager()
              .getPackageInfo(app.getPackageName(), PackageManager.GET_ACTIVITIES);
      if (pkg.activities != null) {
        for (ComponentInfo act : pkg.activities) {
          if (act.enabled) declared.add(act.name);
        }
      }
    } catch (PackageManager.NameNotFoundException ignored) {
      // Leave declared list empty.
    }
    return NavigationInspector.snapshot(
        app, top == null ? null : top.activity(), stack, declared);
  }

  private static JSONArray names(ComponentInfo[] components) {
    JSONArray array = new JSONArray();
    if (components == null) return array;
    for (ComponentInfo component : components) {
      array.put(
          new Protocol.Json()
              .put("name", component.name)
              .put("exported", component.exported)
              .put("enabled", component.enabled)
              .object());
    }
    return array;
  }

  /** The windows on display [displayId]; those of stopped activities are not on screen. */
  private List<Hierarchy.Node> snapshot(int displayId) {
    return new Hierarchy().snapshot(navigator.hiddenWindowTokens(), displayId);
  }

  /**
   * A PNG of one display ({@code display}, the default display without), or with {@code
   * "display":"all"} one per display: {@code path} for the default display and {@code
   * <path>-display<id>.png} beside it for each other one.
   */
  /** The {@code screenshot} command, as the system takes one ({@link SystemWork}). */
  /** The {@code capture} command running; null when none. */
  private FrameCapture capturing;

  /** {@code capture}: the frames that change from a start to an end ({@link FrameCapture}). */
  private void startCapture(Replies replies, Object id, JSONObject c) throws Exception {
    if (capturing != null) throw new IllegalStateException("a capture is already running");
    int displayId = displays.target(c);
    File dir =
        c.has("path")
            ? outputFile(c)
            : new File(
                System.getProperty("java.io.tmpdir"), "capture-" + System.currentTimeMillis());
    JSONObject shotRequest =
        new JSONObject().put("display", displayId).put("allowFailedWatchFace", true);
    int[] logCursor = {org.robolectric.shadows.ShadowLog.getLogs().size()};
    FrameCapture.Device device =
        new FrameCapture.Device() {
          @Override
          public FrameCapture.Shot shot() {
            try {
              ScreenshotEncoder.CapturedFrame frame = captureInlineScreenshot(shotRequest);
              return new FrameCapture.Shot(frame.pixels(), frame.width(), frame.height());
            } catch (Exception e) {
              return null;
            }
          }

          @Override
          public List<RedrawReport.UiNode> nodes() {
            return UiNodes.collect(
                Hierarchy.shownRoots(navigator.hiddenWindowTokens(), displayId));
          }

          @Override
          public JSONObject act(String name, JSONObject payload) throws Exception {
            // An adb shell line runs as the command it translates to, as the control channel's do.
            JSONObject command = name.equals("shell") ? shellCommand(payload) : payload;
            String cmd = name.equals("shell") ? command.getString("cmd") : name;
            if (cmd.equals("shell") || cmd.equals("capture")) {
              throw new IllegalArgumentException(cmd + " inside capture");
            }
            if (Session.this.changesUi(cmd, command)) findings.input();
            JSONObject ran = run(cmd, command);
            return name.equals("shell")
                ? new Protocol.Json().put("command", command).put("result", ran).object()
                : ran;
          }

          @Override
          public long busyUntil() {
            return Session.this.busyUntil();
          }

          @Override
          public long clockFloorMillis() {
            return clockFloor();
          }

          @Override
          public boolean changesUi(String name, JSONObject payload) {
            if (!name.equals("shell")) return Session.this.changesUi(name, payload);
            try {
              JSONObject command = shellCommand(payload);
              return Session.this.changesUi(command.getString("cmd"), command);
            } catch (JSONException | RuntimeException e) {
              return true;
            }
          }

          @Override
          public long uptimeMillis() {
            return SystemClock.uptimeMillis();
          }

          @Override
          public long wallNanos() {
            return ee.schimke.composeai.simulator.net.HostClock.nanos();
          }

          @Override
          public long wallEpochMillis() {
            return ee.schimke.composeai.simulator.net.HostClock.millis();
          }

          @Override
          public boolean uiBusy() {
            return !org.robolectric.shadows.ShadowLooper.shadowMainLooper().isIdle()
                || UiNodes.composePending(app.getClassLoader());
          }

          @Override
          public List<String[]> newLogs() {
            List<org.robolectric.shadows.ShadowLog.LogItem> logs = org.robolectric.shadows.ShadowLog.getLogs();
            if (logs.size() < logCursor[0]) logCursor[0] = 0;
            List<String[]> out = new ArrayList<>();
            for (int i = logCursor[0]; i < logs.size(); i++) {
              org.robolectric.shadows.ShadowLog.LogItem item = logs.get(i);
              out.add(new String[] {item.tag, String.valueOf(item.msg)});
            }
            logCursor[0] = logs.size();
            return out;
          }
        };
    FrameCapture capture = FrameCapture.start(c, dir, device);
    capturing = capture;
    captureLater(replies, id, capture);
  }

  private void captureLater(Replies replies, Object id, FrameCapture capture) {
    later(
        capture.pollMs,
        () -> {
          try {
            if (!capture.tick()) {
              captureLater(replies, id, capture);
              return;
            }
            capturing = null;
            replies.ok(id, capture.finish());
          } catch (Throwable t) {
            capturing = null;
            try {
              capture.finish();
            } catch (Throwable ignored) {
              // The capture's own error is the one to report.
            }
            replies.error(id, describe(t));
          }
        });
  }

  /** The {@code screenrecord} command's recording; null when none runs. */
  private ScreenRecording recording;

  /** {@code screenrecord}: start, stop or report a recording of a display ({@link ScreenRecording}). */
  private JSONObject screenrecord(JSONObject c) throws Exception {
    String op = c.optString("op", c.has("path") ? "start" : "status");
    switch (op) {
      case "start":
        {
          if (recording != null) {
            throw new IllegalStateException(
                "a recording to " + recording.file + " is running; stop it first");
          }
          int displayId = displays.target(c);
          ScreenshotEncoder.CapturedFrame first =
              captureInlineScreenshot(new JSONObject().put("display", displayId));
          java.awt.image.BufferedImage image =
              new java.awt.image.BufferedImage(
                  first.width(), first.height(), java.awt.image.BufferedImage.TYPE_INT_ARGB);
          image.setRGB(0, 0, first.width(), first.height(), first.pixels(), 0, first.width());
          File path =
              c.has("path")
                  ? outputFile(c)
                  : new File(
                      System.getProperty("java.io.tmpdir"),
                      "screenrecord-" + System.currentTimeMillis() + ".mp4");
          long maxSeconds = c.optLong("maxSeconds", 180);
          recording =
              ScreenRecording.start(
                  path,
                  c.optString("format", "auto"),
                  c.optInt("fps", 0),
                  displayId,
                  Math.max(0, maxSeconds) * 1000,
                  image);
          return recordingJson(recording).put("state", "recording").object();
        }
      case "stop":
        {
          if (recording == null) throw new IllegalStateException("no recording is running");
          ScreenRecording done = recording;
          recording = null;
          done.stop();
          return recordingJson(done).put("state", "stopped").object();
        }
      case "status":
        return recording == null
            ? new Protocol.Json().put("state", "idle").object()
            : recordingJson(recording).put("state", "recording").object();
      default:
        throw new IllegalArgumentException("screenrecord op must be start, stop or status");
    }
  }

  private static Protocol.Json recordingJson(ScreenRecording r) {
    return new Protocol.Json()
        .put("path", r.file.getPath())
        .put("format", r.format.extension)
        .put("width", r.width())
        .put("height", r.height())
        .put("fps", r.fps)
        .put("display", r.display)
        .put("elapsedMs", r.elapsedMillis())
        .put("frames", r.frames());
  }

  /** Each main-loop turn: the screen, when the recording wants one, and its time limit. */
  private void recordCycle() {
    ScreenRecording r = recording;
    if (r == null) return;
    if (r.expired()) {
      stopRecording("timeLimit");
      return;
    }
    if (!r.due()) return;
    try {
      ScreenshotEncoder.CapturedFrame frame =
          captureInlineScreenshot(
              new JSONObject().put("display", r.display).put("allowFailedWatchFace", true));
      r.frame(frame.pixels(), frame.width(), frame.height());
    } catch (Exception e) {
      // Nothing on screen this turn (a display gone, the activity between windows): the last frame
      // holds.
    }
  }

  /** Each main-loop turn: the screen, for each display mirror that wants one. */
  private void mirrorCycle() {
    for (DisplayMirrors.Mirror mirror : DisplayMirrors.due()) {
      try {
        ScreenshotEncoder.CapturedFrame frame =
            captureInlineScreenshot(
                new JSONObject().put("display", mirror.display).put("allowFailedWatchFace", true));
        mirror.frame(frame.pixels(), frame.width(), frame.height());
      } catch (Exception e) {
        // Nothing on screen this turn: the last frame holds.
      } finally {
        mirror.done();
      }
    }
  }

  /** Finishes a running recording, saying so with a {@code screenrecord} event. */
  private void stopRecording(String reason) {
    ScreenRecording r = recording;
    if (r == null) return;
    recording = null;
    Protocol.Json body;
    try {
      r.stop();
      body = recordingJson(r).put("state", "stopped").put("reason", reason);
    } catch (Exception e) {
      body = recordingJson(r).put("state", "failed").put("reason", reason).put("error", "" + e);
    }
    protocol.event("screenrecord", body.object());
  }

  private JSONObject screenshot(JSONObject c) throws Exception {
    return SystemWork.run(() -> screenshotNow(c));
  }

  private ScreenshotEncoder.CapturedFrame captureInlineScreenshot(JSONObject c) throws Exception {
    return SystemWork.run(
        () -> {
          int displayId = displays.target(c);
          Bitmap bitmap = captureBitmap(c, displayId);
          try {
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            int[] pixels = new int[width * height];
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            if (c.has("vision")) {
              VisionFilter.apply(
                  pixels, width, height, c.getString("vision"), visionBlurRadius(c));
            }
            Integer rotation =
                displayId == android.view.Display.DEFAULT_DISPLAY ? display.rotation() * 90 : null;
            String rawFormat = c.optString("format", "png").toLowerCase(Locale.ROOT);
            String format =
                switch (rawFormat) {
                  case "jpeg", "jpg" -> "jpeg";
                  case "h264" -> "h264";
                  default -> "png";
                };
            int quality = Math.max(1, Math.min(100, c.optInt("quality", 82)));
            String ifNoneMatch = Protocol.string(c, "ifNoneMatch");
            return new ScreenshotEncoder.CapturedFrame(
                pixels, width, height, rotation, format, quality, ifNoneMatch);
          } finally {
            bitmap.recycle();
          }
        });
  }

  /**
   * {@code bitmap} as {@code vision} would see it ({@link VisionFilter}), recycling the original;
   * {@code bitmap} itself when the command asks for no filter.
   */
  private Bitmap visionFiltered(JSONObject c, Bitmap bitmap) throws JSONException {
    if (!c.has("vision")) return bitmap;
    String kind = VisionFilter.kind(c.getString("vision"));
    int width = bitmap.getWidth();
    int height = bitmap.getHeight();
    int[] pixels = new int[width * height];
    bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
    VisionFilter.apply(pixels, width, height, kind, visionBlurRadius(c));
    Bitmap filtered = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    bitmap.recycle();
    return filtered;
  }

  /** The {@code blurred} filter's radius: {@code radius} pixels, else 2 dp at the density. */
  private int visionBlurRadius(JSONObject c) {
    if (c.has("radius")) return Math.max(1, Math.min(64, c.optInt("radius", 1)));
    return Math.max(1, Math.round(2 * app.getResources().getDisplayMetrics().density));
  }

  private Bitmap captureBitmap(JSONObject c, int displayId) throws Exception {
    if (displayId == android.view.Display.DEFAULT_DISPLAY
        && wear != null
        && !c.optBoolean("allowFailedWatchFace", false)) {
      String failure = wear.watchFaceFailure();
      if (failure != null) {
        throw new IllegalStateException(
            "the watch face failed to render, and the screen shows the built-in face instead: "
                + failure);
      }
    }
    Bitmap bitmap =
        displayId == android.view.Display.DEFAULT_DISPLAY
            ? ui.takeScreenshot()
            : Displays.capture(displayId);
    if (bitmap == null) throw new IllegalStateException("nothing on screen to capture");
    if (displayId == android.view.Display.DEFAULT_DISPLAY && screen.dark()) {
      // Off, or dozing with nothing that draws in ambient: the panel shows black.
      Bitmap black =
          Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(), Bitmap.Config.ARGB_8888);
      black.eraseColor(android.graphics.Color.BLACK);
      bitmap.recycle();
      bitmap = black;
    }
    if (displayId == android.view.Display.DEFAULT_DISPLAY
        && !screen.dark()
        && !c.optBoolean("app", false)) {
      // A split screen's whole screen, both apps' halves, unless this app's alone is asked for.
      Bitmap whole = deviceApps.wholeScreen(bitmap);
      if (whole != bitmap) bitmap.recycle();
      bitmap = whole;
    }
    if (displayId == android.view.Display.DEFAULT_DISPLAY && !screen.dark()) {
      // Developer options' "Show taps" and "Pointer location", as the system draws them.
      bitmap =
          TouchMarks.draw(
              bitmap, app.getContentResolver(), app.getResources().getDisplayMetrics().density);
    }
    if (displayId == android.view.Display.DEFAULT_DISPLAY
        && FormFactor.isRound()
        && !c.optBoolean("square", false)) {
      Bitmap cropped = FormFactor.cropRound(bitmap);
      if (cropped != bitmap) bitmap.recycle();
      bitmap = cropped;
    }
    return bitmap;
  }

  private JSONObject screenshotNow(JSONObject c) throws Exception {
    if ("all".equals(c.optString("display"))) {
      JSONArray shots = new JSONArray();
      JSONArray all = displays.list();
      for (int i = 0; i < all.length(); i++) {
        int id = all.getJSONObject(i).getInt("id");
        JSONObject one = new JSONObject(c.toString()).put("display", id);
        if (c.has("path") && id != android.view.Display.DEFAULT_DISPLAY) {
          one.put("path", c.getString("path").replaceFirst("(\\.png)?$", "-display" + id + ".png"));
        }
        shots.put(screenshot(one).put("display", id));
      }
      return new Protocol.Json().put("displays", shots).object();
    }
    int displayId = displays.target(c);
    Bitmap bitmap = visionFiltered(c, captureBitmap(c, displayId));
    try {
      Protocol.Json json =
          new Protocol.Json().put("width", bitmap.getWidth()).put("height", bitmap.getHeight());
      if (c.has("vision")) json.put("vision", VisionFilter.kind(c.getString("vision")));
      if (displayId == android.view.Display.DEFAULT_DISPLAY) {
        json.put("rotation", display.rotation() * 90);
      }
      if (c.has("path")) {
        File file = outputFile(c);
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (OutputStream out = new FileOutputStream(file)) {
          bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
        json.put("path", file.getPath());
      } else {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        json.put("png", Base64.getEncoder().encodeToString(out.toByteArray()));
      }
      return json.object();
    } finally {
      bitmap.recycle();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Act

  private JSONObject tap(JSONObject c, long holdMs) throws JSONException {
    int displayId = displays.target(c);
    float x;
    float y;
    JSONObject target = null;
    if (c.has("x") && c.has("y")) {
      x = (float) c.getDouble("x");
      y = (float) c.getDouble("y");
    } else {
      List<Hierarchy.Node> windows = snapshot(displayId);
      List<Hierarchy.Node> matches = Hierarchy.find(windows, selector(c));
      int index = c.optInt("index", 0);
      if (matches.size() <= index) {
        throw new IllegalArgumentException(
            "no node matches " + selector(c) + " (found " + matches.size() + ")");
      }
      Hierarchy.Node node = matches.get(index);
      x = node.bounds.exactCenterX();
      y = node.bounds.exactCenterY();
      target = withCover(node.toJson(false), windows, node);
    }
    if (displayId == android.view.Display.DEFAULT_DISPLAY) overlay.touch(x, y, holdMs > 0);
    long down = SystemClock.uptimeMillis();
    inject(touch(down, down, MotionEvent.ACTION_DOWN, x, y), displayId);
    float upX = x;
    float upY = y;
    Runnable up =
        () ->
            inject(
                touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, upX, upY),
                displayId);
    if (holdMs > 0) later(holdMs, up);
    else up.run();
    return new Protocol.Json()
        .put("x", x)
        .put("y", y)
        .put("display", displayId)
        .put("node", target)
        .object();
  }

  /**
   * [json] with {@code coveredBy}, the node a touch at its centre would reach first ({@link
   * Hierarchy#coveredBy}), when something covers it: a tap there misses it.
   */
  private static JSONObject withCover(
      JSONObject json, List<Hierarchy.Node> windows, Hierarchy.Node node) throws JSONException {
    Hierarchy.Node cover = Hierarchy.coveredBy(windows, node);
    if (cover != null) json.put("coveredBy", cover.toJson(false));
    return json;
  }

  /** The down time of the pointer {@code touch} holds down, or -1. */
  private long touchDown = -1;

  /** Where the held pointer's samples fall on the simulator's clock. */
  private final TouchTimeline touchTimeline = new TouchTimeline();

  /**
   * One pointer event — {@code down}, {@code move} or {@code up} — as a touchscreen streams them:
   * for a client that relays a person's touches as they happen (the emulator gRPC endpoint of
   * {@code launch --adb}) rather than a whole gesture at once. Replies at once, without settling.
   *
   * <p>A client that says when it saw each event ({@code t}, its own milliseconds) and what a move
   * stands for ({@code history}, {@code [x, y, t]} oldest first) has them spaced as the finger
   * moved, not as they arrived: see {@link TouchTimeline}.
   */
  private JSONObject touch(JSONObject c) throws JSONException {
    int displayId = displays.target(c);
    JSONArray pointers = c.optJSONArray("pointers");
    if (pointers != null && pointers.length() > 0) {
      return multiTouch(c, displayId, pointers);
    }
    float x = (float) c.getDouble("x");
    float y = (float) c.getDouble("y");
    String action = c.getString("action");
    double t = c.has("t") ? c.getDouble("t") : Double.NaN;
    long now = SystemClock.uptimeMillis();
    int motion;
    switch (action) {
      case "down":
        if (touchDown >= 0) {
          inject(touch(touchDown, now, MotionEvent.ACTION_CANCEL, x, y), displayId);
          touchDown = -1;
        }
        JSONObject woke = onDefaultDisplay(c) ? screen.input("tap") : null;
        if (woke != null) return woke;
        touchDown = touchTimeline.down(now, t);
        motion = MotionEvent.ACTION_DOWN;
        break;
      case "move":
        if (touchDown < 0) return new Protocol.Json().put("ignored", "no pointer down").object();
        motion = MotionEvent.ACTION_MOVE;
        break;
      case "up":
        if (touchDown < 0) return new Protocol.Json().put("ignored", "no pointer down").object();
        motion = MotionEvent.ACTION_UP;
        break;
      case "cancel":
        if (touchDown < 0) return new Protocol.Json().put("ignored", "no pointer down").object();
        motion = MotionEvent.ACTION_CANCEL;
        break;
      default:
        throw new IllegalArgumentException(
            "touch action is down, pointerDown, move, pointerUp, up or cancel, not " + action);
    }
    if (motion == MotionEvent.ACTION_DOWN) {
      inject(touch(touchDown, now, motion, x, y), displayId);
    } else {
      inject(timedTouch(motion, c.optJSONArray("history"), x, y, t), displayId);
    }
    if (motion == MotionEvent.ACTION_UP || motion == MotionEvent.ACTION_CANCEL) touchDown = -1;
    return new Protocol.Json().put("x", x).put("y", y).put("action", action).object();
  }

  private JSONObject multiTouch(JSONObject c, int displayId, JSONArray pointers)
      throws JSONException {
    String action = c.getString("action");
    int count = pointers.length();
    int pointerIndex = c.optInt("pointerIndex", 0);
    double t = c.has("t") ? c.getDouble("t") : Double.NaN;
    long now = SystemClock.uptimeMillis();
    int motion;
    switch (action) {
      case "down":
        if (touchDown >= 0) {
          inject(buildMultiTouch(touchDown, now, MotionEvent.ACTION_CANCEL, pointers), displayId);
          touchDown = -1;
        }
        JSONObject woke = onDefaultDisplay(c) ? screen.input("tap") : null;
        if (woke != null) return woke;
        touchDown = touchTimeline.down(now, t);
        motion = MotionEvent.ACTION_DOWN;
        break;
      case "pointerDown":
        if (touchDown < 0) return new Protocol.Json().put("ignored", "no pointer down").object();
        if (pointerIndex < 0 || pointerIndex >= count) {
          throw new IllegalArgumentException(
              "pointerIndex " + pointerIndex + " out of range for " + count + " pointers");
        }
        motion =
            MotionEvent.ACTION_POINTER_DOWN | (pointerIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        break;
      case "move":
        if (touchDown < 0) return new Protocol.Json().put("ignored", "no pointer down").object();
        motion = MotionEvent.ACTION_MOVE;
        break;
      case "pointerUp":
        if (touchDown < 0) return new Protocol.Json().put("ignored", "no pointer down").object();
        if (pointerIndex < 0 || pointerIndex >= count) {
          throw new IllegalArgumentException(
              "pointerIndex " + pointerIndex + " out of range for " + count + " pointers");
        }
        motion =
            MotionEvent.ACTION_POINTER_UP | (pointerIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        break;
      case "up":
        if (touchDown < 0) return new Protocol.Json().put("ignored", "no pointer down").object();
        motion = MotionEvent.ACTION_UP;
        break;
      case "cancel":
        if (touchDown < 0) return new Protocol.Json().put("ignored", "no pointer down").object();
        motion = MotionEvent.ACTION_CANCEL;
        break;
      default:
        throw new IllegalArgumentException(
            "touch action is down, pointerDown, move, pointerUp, up or cancel, not " + action);
    }
    long eventTime =
        motion == MotionEvent.ACTION_DOWN
            ? touchDown
            : touchTimeline.place(now, new double[] {t})[0];
    MotionEvent event = buildMultiTouch(touchDown, eventTime, motion, pointers);
    inject(event, displayId);
    if (motion == MotionEvent.ACTION_UP || motion == MotionEvent.ACTION_CANCEL) touchDown = -1;
    JSONObject first = pointers.getJSONObject(0);
    return new Protocol.Json()
        .put("x", (float) first.getDouble("x"))
        .put("y", (float) first.getDouble("y"))
        .put("action", action)
        .put("pointers", count)
        .object();
  }

  static MotionEvent buildMultiTouch(long down, long time, int action, JSONArray pointers)
      throws JSONException {
    int count = pointers.length();
    MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
    MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
    for (int i = 0; i < count; i++) {
      JSONObject p = pointers.getJSONObject(i);
      MotionEvent.PointerProperties prop = new MotionEvent.PointerProperties();
      prop.id = p.optInt("id", i);
      prop.toolType = MotionEvent.TOOL_TYPE_FINGER;
      props[i] = prop;

      MotionEvent.PointerCoords coord = new MotionEvent.PointerCoords();
      coord.x = (float) p.getDouble("x");
      coord.y = (float) p.getDouble("y");
      coord.pressure = (float) p.optDouble("pressure", 1.0);
      coord.size = 1f;
      coords[i] = coord;
    }
    return MotionEvent.obtain(
        down, time, action, count, props, coords, 0, 0, 1f, 1f, 0, 0,
        InputDevice.SOURCE_TOUCHSCREEN, 0);
  }

  /**
   * A move or up at ({@code x}, {@code y}), seen at client time [t], with the samples of [history]
   * batched in front of it as a device's input reader batches a frame's moves.
   */
  private MotionEvent timedTouch(int motion, JSONArray history, float x, float y, double t) {
    int extra = 0;
    if (motion == MotionEvent.ACTION_MOVE && history != null && !Double.isNaN(t)) {
      for (int i = 0; i < history.length(); i++) if (sample(history, i) != null) extra++;
    }
    float[] xs = new float[extra + 1];
    float[] ys = new float[extra + 1];
    double[] ts = new double[extra + 1];
    int n = 0;
    for (int i = 0; extra > 0 && i < history.length(); i++) {
      double[] p = sample(history, i);
      if (p == null) continue;
      xs[n] = (float) p[0];
      ys[n] = (float) p[1];
      ts[n] = p[2];
      n++;
    }
    xs[n] = x;
    ys[n] = y;
    ts[n] = t;
    long[] times = touchTimeline.place(SystemClock.uptimeMillis(), ts);
    MotionEvent event = touch(touchDown, times[0], motion, xs[0], ys[0]);
    for (int i = 1; i < times.length; i++) event.addBatch(times[i], xs[i], ys[i], 1f, 1f, 0);
    return event;
  }

  /** History entry [i] as {x, y, t}, or null if it isn't three finite numbers. */
  private static double[] sample(JSONArray history, int i) {
    JSONArray p = history.optJSONArray(i);
    if (p == null || p.length() != 3) return null;
    double[] out = {p.optDouble(0), p.optDouble(1), p.optDouble(2)};
    for (double d : out) if (!Double.isFinite(d)) return null;
    return out;
  }

  private JSONObject swipe(JSONObject c) throws JSONException {
    float x1 = (float) c.getDouble("x1");
    float y1 = (float) c.getDouble("y1");
    float x2 = (float) c.getDouble("x2");
    float y2 = (float) c.getDouble("y2");
    long duration = Math.max(1, c.optLong("durationMs", 300));
    int steps = Math.max(2, c.optInt("steps", 12));
    // A drag holds still first, long enough to be a long press.
    long hold = Math.max(0, c.optLong("holdMs", 0));
    int displayId = displays.target(c);
    if (displayId == android.view.Display.DEFAULT_DISPLAY) overlay.swipe(x1, y1, x2, y2);
    long down = SystemClock.uptimeMillis();
    inject(touch(down, down, MotionEvent.ACTION_DOWN, x1, y1), displayId);
    for (int i = 1; i < steps; i++) {
      float f = i / (float) steps;
      float x = x1 + (x2 - x1) * f;
      float y = y1 + (y2 - y1) * f;
      later(
          hold + duration * i / steps,
          () ->
              inject(
                  touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y),
                  displayId));
    }
    later(
        hold + duration,
        () ->
            inject(
                touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2), displayId));
    return new Protocol.Json().put("durationMs", duration).put("steps", steps).object();
  }

  /** The down time of the finger {@code touchpad} currently holds down when streaming, or -1. */
  private long touchpadDown = -1;

  /**
   * A stroke or live pointer event on the AI glasses' touchpad ({@link GlassesTouchpad}):
   * streaming {@code action} ({@code down}, {@code move}, {@code up}, {@code cancel}) at {@code x},
   * {@code y}, or a named {@code gesture} ({@code tap}, {@code swipe_forward}, {@code
   * swipe_backward}, {@code swipe_up}, {@code swipe_down}), a stroke from {@code x1}, {@code y1} to
   * {@code x2}, {@code y2}, or a tap at {@code x}, {@code y}, in touchpad coordinates (X 0–1541, Y
   * 0–296), over {@code durationMs} (150; a tap's is 50); {@code adb shell input
   * touchnavigation|touchpad tap|swipe|motionevent} and Android Studio's gRPC {@code TouchpadEvent}
   * send one. The {@code SOURCE_TOUCH_NAVIGATION} events go to the focused view of {@code
   * display}'s focused window: by default the connected glasses' projected display, else the
   * default display. A Glimmer list moves its focus on a swipe forward or backward and clicks the
   * focused item on a tap.
   */
  private JSONObject touchpad(JSONObject c) throws JSONException {
    int displayId = c.has("display") ? displays.target(c) : GlassesTouchpad.defaultDisplay();
    int device = GlassesTouchpad.device(app, displayId);
    if (c.has("action")) {
      float x = (float) c.getDouble("x");
      float y = (float) c.getDouble("y");
      String action = c.getString("action").toLowerCase(Locale.ROOT);
      long now = SystemClock.uptimeMillis();
      int motion;
      switch (action) {
        case "down":
          if (touchpadDown >= 0) {
            inject(
                GlassesTouchpad.event(device, touchpadDown, now, MotionEvent.ACTION_CANCEL, x, y),
                displayId);
            touchpadDown = -1;
          }
          JSONObject woke =
              displayId == android.view.Display.DEFAULT_DISPLAY ? screen.input("tap") : null;
          if (woke != null) return woke;
          touchpadDown = now;
          motion = MotionEvent.ACTION_DOWN;
          break;
        case "move":
          if (touchpadDown < 0) {
            return new Protocol.Json().put("ignored", "no touchpad pointer down").object();
          }
          motion = MotionEvent.ACTION_MOVE;
          break;
        case "up":
          if (touchpadDown < 0) {
            return new Protocol.Json().put("ignored", "no touchpad pointer down").object();
          }
          motion = MotionEvent.ACTION_UP;
          break;
        case "cancel":
          if (touchpadDown < 0) {
            return new Protocol.Json().put("ignored", "no touchpad pointer down").object();
          }
          motion = MotionEvent.ACTION_CANCEL;
          break;
        default:
          throw new IllegalArgumentException(
              "touchpad action is down, move, up or cancel, not " + action);
      }
      inject(GlassesTouchpad.event(device, touchpadDown, now, motion, x, y), displayId);
      if (motion == MotionEvent.ACTION_UP || motion == MotionEvent.ACTION_CANCEL) {
        touchpadDown = -1;
      }
      return new Protocol.Json()
          .put("action", action)
          .put("display", displayId)
          .put("x", x)
          .put("y", y)
          .object();
    }
    boolean positioned = c.has("x1") || c.has("x");
    String gesture = c.optString("gesture", positioned ? "" : "tap");
    float[] stroke;
    if (!gesture.isEmpty()) {
      stroke = GlassesTouchpad.gesture(gesture);
    } else if (c.has("x1")) {
      stroke =
          new float[] {
            (float) c.getDouble("x1"),
            (float) c.getDouble("y1"),
            (float) c.getDouble("x2"),
            (float) c.getDouble("y2")
          };
    } else {
      float x = (float) c.getDouble("x");
      float y = (float) c.getDouble("y");
      stroke = new float[] {x, y, x, y};
    }
    boolean tap = stroke[0] == stroke[2] && stroke[1] == stroke[3];
    long duration = Math.max(1, c.optLong("durationMs", tap ? 50 : 150));
    int steps = tap ? 0 : Math.max(2, (int) (duration / 16));
    long down = SystemClock.uptimeMillis();
    inject(
        GlassesTouchpad.event(device, down, down, MotionEvent.ACTION_DOWN, stroke[0], stroke[1]),
        displayId);
    for (int i = 1; i <= steps; i++) {
      float f = i / (float) steps;
      float x = stroke[0] + (stroke[2] - stroke[0]) * f;
      float y = stroke[1] + (stroke[3] - stroke[1]) * f;
      long at = duration * i / (steps + 1);
      later(
          at,
          () ->
              inject(
                  GlassesTouchpad.event(
                      device, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y),
                  displayId));
    }
    later(
        duration,
        () ->
            inject(
                GlassesTouchpad.event(
                    device, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, stroke[2],
                    stroke[3]),
                displayId));
    return new Protocol.Json()
        .put("gesture", gesture.isEmpty() ? "stroke" : gesture)
        .put("display", displayId)
        .put("x1", stroke[0])
        .put("y1", stroke[1])
        .put("x2", stroke[2])
        .put("y2", stroke[3])
        .put("durationMs", duration)
        .object();
  }

  /**
   * Turns a Wear watch's crown (or a rotating bezel): {@code count} {@code ACTION_SCROLL} events
   * from the rotary encoder, {@code intervalMs} apart, each carrying {@code delta} on {@code
   * AXIS_SCROLL}. As on a device they go to the top window's focused view, where Compose's {@code
   * rotaryScrollable} (Wear's {@code ScalingLazyColumn}, {@code TransformingLazyColumn}) scrolls by
   * {@code -delta} times the scaled vertical scroll factor: a positive delta scrolls up.
   */
  private JSONObject rotary(JSONObject c) throws JSONException {
    float delta = (float) c.optDouble("delta", -1);
    int count = Math.max(1, c.optInt("count", 1));
    long interval = Math.max(1, c.optLong("intervalMs", 20));
    DisplayMetrics metrics = app.getResources().getDisplayMetrics();
    float x = metrics.widthPixels / 2f;
    float y = metrics.heightPixels / 2f;
    for (int i = 0; i < count; i++) {
      Runnable turn =
          () -> {
            long now = SystemClock.uptimeMillis();
            MotionEvent.PointerProperties[] properties = {new MotionEvent.PointerProperties()};
            properties[0].id = 0;
            properties[0].toolType = MotionEvent.TOOL_TYPE_UNKNOWN;
            MotionEvent.PointerCoords[] coords = {new MotionEvent.PointerCoords()};
            coords[0].x = x;
            coords[0].y = y;
            coords[0].setAxisValue(MotionEvent.AXIS_SCROLL, delta);
            MotionEvent event =
                MotionEvent.obtain(
                    now, now, MotionEvent.ACTION_SCROLL, 1, properties, coords, 0, 0, 1f, 1f, 0, 0,
                    InputDevice.SOURCE_ROTARY_ENCODER, 0);
            dispatchToFocus(event);
            event.recycle();
          };
      if (i == 0) turn.run();
      else later(interval * i, turn);
    }
    float factor = SystemWork.viewConfiguration(app).getScaledVerticalScrollFactor();
    return new Protocol.Json()
        .put("delta", delta)
        .put("count", count)
        .put("scrollPx", -delta * factor * count)
        .object();
  }

  /**
   * A mouse wheel or touchpad scroll at {@code x}, {@code y}: one {@code ACTION_SCROLL} from {@code
   * SOURCE_MOUSE} with {@code vscroll} on {@code AXIS_VSCROLL} and {@code hscroll} on {@code
   * AXIS_HSCROLL}, in wheel notches (a positive {@code vscroll} scrolls up, as a device reports a
   * wheel turned away). As on a device it goes to the view under the pointer, through the top
   * window's {@code dispatchGenericMotionEvent}: Compose's scrollables and a {@code RecyclerView}
   * scroll by the notches times their scroll factor.
   */
  private JSONObject scroll(JSONObject c) throws JSONException {
    JSONObject woke = onDefaultDisplay(c) ? screen.input("scroll") : null;
    if (woke != null) return woke;
    int displayId = displays.target(c);
    float x = (float) c.getDouble("x");
    float y = (float) c.getDouble("y");
    float vscroll = (float) c.optDouble("vscroll", 0);
    float hscroll = (float) c.optDouble("hscroll", 0);
    long now = SystemClock.uptimeMillis();
    MotionEvent.PointerProperties[] properties = {new MotionEvent.PointerProperties()};
    properties[0].id = 0;
    properties[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
    MotionEvent.PointerCoords[] coords = {new MotionEvent.PointerCoords()};
    coords[0].x = x;
    coords[0].y = y;
    coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
    coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll);
    MotionEvent event =
        MotionEvent.obtain(
            now, now, MotionEvent.ACTION_SCROLL, 1, properties, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_MOUSE, 0);
    Boolean routed = Displays.dispatchScroll(event, displayId);
    boolean handled =
        routed != null
            ? routed
            : (displayId == android.view.Display.DEFAULT_DISPLAY && dispatchToFocus(event));
    event.recycle();
    return new Protocol.Json()
        .put("x", x)
        .put("y", y)
        .put("vscroll", vscroll)
        .put("hscroll", hscroll)
        .put("handled", handled)
        .object();
  }

  /**
   * Delivers a rotary event as the system does: to the top window's view hierarchy, which routes it
   * to the focused view. Robolectric's {@code UiAutomation} would send it as a touch.
   */
  private boolean dispatchToFocus(MotionEvent event) {
    Navigator.Entry top = navigator.top();
    if (top == null || top.activity().getWindow() == null) return false;
    return top.activity().getWindow().getDecorView().dispatchGenericMotionEvent(event);
  }

  private JSONObject key(int code, boolean longPress, int displayId) throws JSONException {
    return key(code, longPress, displayId, 0);
  }

  /**
   * The {@code key} command's {@code meta}: modifier names ({@code ctrl}, {@code shift}, {@code
   * alt}, {@code meta}), one or an array, as a key event's meta state, the left key of each; or a
   * number, the meta state itself. A desktop shell sends Ctrl+C as {@code
   * {"key":"C","meta":"ctrl"}}, which a text field takes as copy, as with a hardware keyboard.
   */
  static int metaState(Object meta) throws JSONException {
    if (meta == null || meta == JSONObject.NULL) return 0;
    if (meta instanceof Number) return ((Number) meta).intValue();
    if (meta instanceof JSONArray) {
      int state = 0;
      for (int i = 0; i < ((JSONArray) meta).length(); i++) {
        state |= metaState(((JSONArray) meta).get(i));
      }
      return state;
    }
    switch (String.valueOf(meta).toLowerCase(Locale.ROOT)) {
      case "ctrl":
        return KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
      case "shift":
        return KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
      case "alt":
        return KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
      case "meta":
        return KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON;
      default:
        throw new IllegalArgumentException(
            "key meta is ctrl, shift, alt or meta (or a meta state), not " + meta);
    }
  }

  /** The shade or the lock screen is up: drawn above the share sheet, they hear Back first. */
  private boolean systemUiAboveShareSheet() {
    if (phoneUi == null) return false;
    String surface = phoneUi.surface();
    return "notificationShade".equals(surface) || "lockScreen".equals(surface);
  }

  private JSONObject key(int code, boolean longPress, int displayId, int meta)
      throws JSONException {
    if (displayId == android.view.Display.DEFAULT_DISPLAY) {
      // POWER, SLEEP and WAKEUP are the system's; any other key wakes a sleeping screen first.
      JSONObject power = screen.key(code);
      if (power != null) return power.put("keyCode", code);
    }
    if (shareSheet != null
        && displayId == android.view.Display.DEFAULT_DISPLAY
        && BackRoute.isSystemBack(code, longPress)
        && !systemUiAboveShareSheet()
        && shareSheet.back()) {
      // The share sheet's: Back dismisses it, as the chooser's activity finishes on Back. The
      // shade and the lock screen draw above it, so Back closes those first and the share waits.
      return new Protocol.Json()
          .put("keyCode", code)
          .put("via", "systemUi")
          .put("surface", "shareSheet")
          .object();
    }
    if (phoneUi != null
        && displayId == android.view.Display.DEFAULT_DISPLAY
        && BackRoute.isSystemBack(code, longPress)
        && phoneUi.back()) {
      // The shade's: it closes before any app hears Back.
      return new Protocol.Json()
          .put("keyCode", code)
          .put("via", "systemUi")
          .put("surface", phoneUi.surface())
          .object();
    }
    if (code == KeyEvent.KEYCODE_HOME
        && (home != null || homeApp)
        && displayId == android.view.Display.DEFAULT_DISPLAY) {
      // The system's, as the window manager takes HOME before any app sees it.
      if (phoneUi != null && phoneUi.home()) {
        return new Protocol.Json()
            .put("keyCode", code)
            .put("surface", phoneUi.surface())
            .object();
      }
      if (home == null) return deviceApps.goHome().put("keyCode", code);
      home.goHome();
      return new Protocol.Json().put("keyCode", code).put("surface", home.surface()).object();
    }
    if (BackRoute.isSystemBack(code, longPress)) {
      // The system's too: an opted-in window hears it as its OnBackInvokedCallback, not a key,
      // held or not (a long press is one Back, delivered on the release).
      JSONObject routed = SystemBack.dispatch(navigator, displayId);
      if (routed != null) return routed.put("keyCode", code);
    }
    long now = SystemClock.uptimeMillis();
    inject(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta), displayId);
    if (longPress) {
      // As a held key repeats: a second down flagged as a long press, then the up.
      long held = ViewConfiguration.getLongPressTimeout();
      later(
          held,
          () ->
              inject(
                  new KeyEvent(
                      now,
                      SystemClock.uptimeMillis(),
                      KeyEvent.ACTION_DOWN,
                      code,
                      1,
                      0,
                      KeyCharacterMap.VIRTUAL_KEYBOARD,
                      0,
                      KeyEvent.FLAG_LONG_PRESS),
                  displayId));
      later(
          held,
          () ->
              inject(
                  new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0),
                  displayId));
      return new Protocol.Json().put("keyCode", code).put("longPress", true).object();
    }
    inject(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta), displayId);
    Protocol.Json reply = new Protocol.Json().put("keyCode", code);
    if (meta != 0) reply.put("meta", meta);
    if (code == KeyEvent.KEYCODE_BACK) reply.put("via", "key");
    if (displayId == android.view.Display.DEFAULT_DISPLAY) {
      Integer volume = volumeKey(code);
      if (volume != null) reply.put("volume", volume);
    }
    return reply.object();
  }

  /**
   * The volume keys, which the system acts on after the app has seen them (an app's own {@code
   * onKeyDown} sees them first, as on a device): the media volume steps up, down or mutes, and the
   * phone's system UI shows its volume panel. Returns the new volume, or null for another key.
   */
  /** The media volume before a mute, which muting again restores; 0 when not muted. */
  private int unmutedVolume;

  private Integer volumeKey(int code) {
    int direction;
    switch (code) {
      case KeyEvent.KEYCODE_VOLUME_UP:
        direction = android.media.AudioManager.ADJUST_RAISE;
        break;
      case KeyEvent.KEYCODE_VOLUME_DOWN:
        direction = android.media.AudioManager.ADJUST_LOWER;
        break;
      case KeyEvent.KEYCODE_VOLUME_MUTE:
        direction = android.media.AudioManager.ADJUST_TOGGLE_MUTE;
        break;
      default:
        return null;
    }
    android.media.AudioManager audio = app.getSystemService(android.media.AudioManager.class);
    int stream = android.media.AudioManager.STREAM_MUSIC;
    if (direction == android.media.AudioManager.ADJUST_TOGGLE_MUTE) {
      // Muting is the volume at zero, and muting
      // again gives back the volume it had.
      int now = audio.getStreamVolume(stream);
      if (now > 0) {
        unmutedVolume = now;
        audio.setStreamVolume(stream, 0, 0);
      } else if (unmutedVolume > 0) {
        audio.setStreamVolume(stream, unmutedVolume, 0);
        unmutedVolume = 0;
      }
    } else {
      unmutedVolume = 0;
      // One step, within the stream's range, as the system's volume keys move it.
      int step = direction == android.media.AudioManager.ADJUST_RAISE ? 1 : -1;
      int max = audio.getStreamMaxVolume(stream);
      audio.setStreamVolume(
          stream, Math.max(0, Math.min(max, audio.getStreamVolume(stream) + step)), 0);
    }
    int volume = audio.getStreamVolume(stream);
    if (phoneUi != null) phoneUi.showVolume(volume, audio.getStreamMaxVolume(stream));
    return volume;
  }

  /**
   * The time a field gets between the keys of {@code text}'s {@code replace}: a Compose text field
   * whose state the app holds takes a select-all only once it has recomposed with it, so a Delete
   * sent in the same frame deletes one character at the cursor.
   */
  private static final long REPLACE_STEP_MS = 50;

  /**
   * Types [text] into the focused field of [displayId]'s focused window, as a keyboard does. With
   * [replace], what the field held goes first: a {@code TextView}'s text is emptied (its watchers
   * see the edit); any other field (a Compose text field, the device browser's page) is sent
   * select-all and Delete, as a hardware keyboard's Ctrl+A and Delete, a frame apart, and the text
   * after them (the next command waits for it).
   */
  private JSONObject text(String text, int displayId, boolean replace) {
    KeyEvent[] events =
        KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray());
    if (events == null) throw new IllegalArgumentException("cannot type " + text);
    Protocol.Json reply = new Protocol.Json().put("typed", text.length());
    Runnable type =
        () -> {
          for (KeyEvent event : events) inject(event, displayId);
        };
    if (!replace) {
      type.run();
    } else if (clearEditable(displayId)) {
      reply.put("cleared", "editable");
      type.run();
    } else {
      reply.put("cleared", "keys");
      press(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON, displayId);
      later(REPLACE_STEP_MS, () -> press(KeyEvent.KEYCODE_DEL, 0, displayId));
      later(2 * REPLACE_STEP_MS, type);
    }
    return reply.object();
  }

  /** Empties the focused field on [displayId] when it is an editable {@code TextView}. */
  private boolean clearEditable(int displayId) {
    android.view.View window = Displays.focusedWindow(displayId);
    android.view.View focus = window == null ? null : window.findFocus();
    if (!(focus instanceof android.widget.TextView)) return false;
    android.widget.TextView field = (android.widget.TextView) focus;
    CharSequence held = field.getText();
    if (!field.onCheckIsTextEditor() || !(held instanceof android.text.Editable)) return false;
    ((android.text.Editable) held).clear();
    return true;
  }

  /** A key's down and up on [displayId]'s focused window. */
  private void press(int code, int meta, int displayId) {
    long now = SystemClock.uptimeMillis();
    inject(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta), displayId);
    inject(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta), displayId);
  }

  private JSONObject qualifiers(String value) {
    display.qualifiers(value);
    return info();
  }

  private JSONObject telephony(JSONObject c) throws JSONException {
    if (c.has("phoneNumber")) {
      String number = c.optString("phoneNumber", "");
      ee.schimke.composeai.simulator.shadows.SimulatorShadowTelephonyManager
          .setConfiguredLine1Number(app, number);
    }
    String stateName = null;
    if (c.has("callState")) {
      stateName = c.getString("callState").toUpperCase(Locale.ROOT);
      int stateCode;
      switch (stateName) {
        case "IDLE":
          stateCode = android.telephony.TelephonyManager.CALL_STATE_IDLE;
          break;
        case "RINGING":
          stateCode = android.telephony.TelephonyManager.CALL_STATE_RINGING;
          break;
        case "OFFHOOK":
          stateCode = android.telephony.TelephonyManager.CALL_STATE_OFFHOOK;
          break;
        default:
          throw new IllegalArgumentException(
              "callState must be IDLE, RINGING or OFFHOOK, not " + stateName);
      }
      String incomingNumber = c.optString("incomingNumber", null);
      ee.schimke.composeai.simulator.shadows.SimulatorShadowTelephonyManager
          .setConfiguredCallState(app, stateCode, incomingNumber);
      android.content.Intent phoneState =
          new android.content.Intent(android.telephony.TelephonyManager.ACTION_PHONE_STATE_CHANGED);
      phoneState.putExtra(android.telephony.TelephonyManager.EXTRA_STATE, stateName);
      if (incomingNumber != null) {
        phoneState.putExtra(
            android.telephony.TelephonyManager.EXTRA_INCOMING_NUMBER, incomingNumber);
      }
      navigator.broadcast(phoneState);
    }
    Protocol.Json out = new Protocol.Json();
    String line1 =
        ee.schimke.composeai.simulator.shadows.SimulatorShadowTelephonyManager
            .configuredLine1Number();
    if (line1 != null) out.put("phoneNumber", line1);
    if (stateName != null) out.put("callState", stateName);
    return out.object();
  }

  private ResourceStrings resourceStrings;


  /**
   * Runs an inspector's command: what it throws (a refused write, bad SQL, an unknown name) is the
   * command's error, raised here so {@link #isAppCrash} does not take it for the app's.
   */
  private static JSONObject commandError(java.util.concurrent.Callable<JSONObject> command)
      throws Exception {
    try {
      return command.call();
    } catch (JSONException e) {
      throw e;
    } catch (RuntimeException e) {
      // The message alone: its frames are the inspector's, and would only repeat it.
      throw new IllegalArgumentException(
          e instanceof IllegalArgumentException && e.getMessage() != null
              ? e.getMessage()
              : e.toString());
    }
  }

  /**
   * Named snapshots of the app's data: {@code save} (what {@code snapshotData} copies, kept
   * under a name for {@code launch --from-snapshot}), {@code list} and {@code delete}.
   */
  private JSONObject snapshot(JSONObject c) throws Exception {
    if (c.has("save")) {
      String name = SnapshotStore.checkName(c.getString("save"));
      return SnapshotStore.save(
          app,
          name,
          c.optBoolean("overwrite", false),
          to -> {
            JSONObject snapshot = files.snapshot(to);
            navigator.permissions.saveTo(to);
            appSettings.saveTo(to);
            return snapshot;
          });
    }
    if (c.has("delete")) return SnapshotStore.delete(app, c.getString("delete"));
    return SnapshotStore.list(app, c.optBoolean("all", false));
  }

  private JSONObject localization(JSONObject c) throws JSONException {
    if (resourceStrings == null) {
      resourceStrings = ResourceStrings.fromApk(LocalizationAudit.apkFile(app));
    }
    java.util.Set<String> allowList = new java.util.HashSet<>();
    JSONArray allow = c.optJSONArray("allowList");
    if (allow != null) {
      for (int i = 0; i < allow.length(); i++) {
        String item = allow.optString(i, "");
        if (!item.isEmpty()) allowList.add(item);
      }
    }
    return LocalizationAudit.audit(app, snapshot(displays.target(c)), resourceStrings, allowList);
  }

  private static MotionEvent touch(long down, long time, int action, float x, float y) {
    MotionEvent event = MotionEvent.obtain(down, time, action, x, y, 0);
    event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
    return event;
  }

  /** Into the windows on display [displayId] alone, as a device's input dispatcher does. */
  private void inject(android.view.InputEvent event, int displayId) {
    Displays.inject(event, displayId);
  }

  /** {@code ActivityOptions} launching on the command's {@code display}, or none. */
  /** The state a start creates its activity from: base64, as the {@code savedState} command gave. */
  private android.os.Bundle savedState(JSONObject c) {
    String state = c.optString("savedState", "");
    return state.isEmpty() ? null : SavedStates.decode(state, app.getClassLoader());
  }

  private android.os.Bundle launchOptions(JSONObject c) {
    if (!c.has("display")) return null;
    return android.app.ActivityOptions.makeBasic()
        .setLaunchDisplayId(displays.target(c))
        .toBundle();
  }

  private static int keyCode(Object key) {
    if (key instanceof Number) return ((Number) key).intValue();
    String name = String.valueOf(key).toUpperCase(Locale.ROOT);
    if (!name.startsWith("KEYCODE_")) name = "KEYCODE_" + name;
    try {
      return KeyEvent.class.getField(name).getInt(null);
    } catch (ReflectiveOperationException e) {
      throw new IllegalArgumentException("unknown key " + key);
    }
  }

  // ---------------------------------------------------------------------------------------------

  /** The {@code browser} command: the mode {@code --browser} chose, and script mode's pages. */
  private JSONObject browser(JSONObject c) throws JSONException {
    if (scriptBrowser != null) return scriptBrowser.command(c);
    if (deviceBrowser != null) return deviceBrowser.command(c);
    String mode = ScriptBrowser.mode();
    if (mode == null) {
      throw new IllegalArgumentException(
          "no browser: links are handed off (a handoff event); start with --browser device"
              + " or script");
    }
    return new JSONObject().put("mode", mode);
  }

  private Intent intent(JSONObject c) throws JSONException {
    JSONObject spec = c.optJSONObject("intent");
    return Intents.fromJson(spec != null ? spec : c, app);
  }

  /**
   * An adb shell line run as the {@code shell} command runs it, for {@code
   * UiAutomation.executeShellCommand}: its result as JSON text, or an error line. On the main
   * thread.
   */
  public static String shell(String line) {
    Session session = current;
    if (session == null) return "/system/bin/sh: no simulator session\n";
    try {
      JSONObject command = shellCommand(new JSONObject().put("command", line));
      return session.run(command.getString("cmd"), command).toString() + "\n";
    } catch (Throwable t) {
      return "/system/bin/sh: " + line + ": " + t.getMessage() + "\n";
    }
  }

  /**
   * A control-channel command from code in this process ({@link SimulatorHooks#command}): an
   * instrumentation test's {@code SimulatorDevice} rule. It runs as a line of {@code --control}
   * runs, a {@code shell} line translated first, but its answer is not held for a settle: the test
   * waits for what it expects itself (Compose's {@code waitUntil}, Espresso's idling), on its own
   * thread, while the main thread keeps looping. On the main thread.
   */
  static String inProcess(String json) {
    Session session = current;
    try {
      if (session == null) throw new IllegalStateException("no simulator session");
      JSONObject command = new JSONObject(json);
      String name = command.getString("cmd");
      if (name.equals("shell")) {
        command = shellCommand(command);
        name = command.getString("cmd");
        if (name.equals("shell")) throw new IllegalArgumentException("shell inside shell");
      }
      switch (name) {
        case "quit":
        case "wait":
          throw new IllegalArgumentException(
              name + " is not run from a test: the test's own thread waits, and the run ends"
                  + " with its last test");
        default:
          break;
      }
      session.overlay.status(summary(name, command));
      JSONObject result = session.run(name, command);
      return new JSONObject().put("ok", true).put("result", result).toString();
    } catch (Throwable t) {
      try {
        return new JSONObject().put("ok", false).put("error", describe(t)).toString();
      } catch (JSONException e) {
        return "{\"ok\":false,\"error\":\"" + t.getClass().getName() + "\"}";
      }
    }
  }

  /** A command translated from {@code command} (an adb shell line) or {@code args} (its argv). */
  private static JSONObject shellCommand(JSONObject c) throws JSONException {
    java.util.Map<String, Object> translated;
    JSONArray args = c.optJSONArray("args");
    if (args != null) {
      java.util.List<String> argv = new java.util.ArrayList<>();
      for (int i = 0; i < args.length(); i++) argv.add(args.getString(i));
      translated = AdbShell.translate(argv, null);
    } else {
      translated = AdbShell.translate(c.getString("command"));
    }
    return (JSONObject) toJson(translated);
  }

  private static Object toJson(Object value) {
    if (value instanceof java.util.Map) {
      JSONObject object = new JSONObject();
      for (java.util.Map.Entry<?, ?> e : ((java.util.Map<?, ?>) value).entrySet()) {
        try {
          object.put((String) e.getKey(), toJson(e.getValue()));
        } catch (JSONException ex) {
          throw new IllegalArgumentException(ex);
        }
      }
      return object;
    }
    if (value instanceof java.util.List) {
      JSONArray array = new JSONArray();
      for (Object item : (java.util.List<?>) value) array.put(toJson(item));
      return array;
    }
    return value == null ? JSONObject.NULL : value;
  }

  /** A file a command writes: a host path, or a device path when the shell translation says so. */
  /**
   * The control channel's {@code pcap}: {@code path} starts a Wireshark capture there, {@code
   * stop} ends it, neither reports; {@code summary} adds {@code tshark}'s view of the file when
   * {@code tshark} is installed.
   */
  private JSONObject pcap(JSONObject c) throws Exception {
    java.util.Map<String, Object> state;
    if (c.optBoolean("stop", false)) {
      state = ee.schimke.composeai.simulator.net.PcapCapture.stop();
    } else if (c.has("path")) {
      state = ee.schimke.composeai.simulator.net.PcapCapture.start(outputFile(c));
    } else {
      state = ee.schimke.composeai.simulator.net.PcapCapture.state();
    }
    Protocol.Json out = new Protocol.Json();
    for (java.util.Map.Entry<String, Object> e : state.entrySet()) out.put(e.getKey(), e.getValue());
    if (c.optBoolean("summary", false) && state.get("path") != null) {
      String summary =
          ee.schimke.composeai.simulator.net.Tshark.summary(new File((String) state.get("path")));
      out.put("tshark", summary != null);
      out.put("summary", summary != null ? summary : "tshark is not installed: open the file in Wireshark");
    }
    return out.object();
  }

  private File outputFile(JSONObject c) throws JSONException {
    String path = c.getString("path");
    // `screencap -p s.png` or `/sdcard/s.png` writes on the "device", where a later pull by the
    // same name finds it; another absolute path, and a `> file` redirect, are host paths.
    if (c.optBoolean("devicePath", false) && files.isDevicePath(path)) return files.resolve(path);
    return new File(path).getAbsoluteFile();
  }

  /** Refuses a {@code package} other than the app's: it is the only one installed. */
  private void checkPackage(JSONObject c) {
    String pkg = c.optString("package", null);
    if (pkg != null && !pkg.equals(app.getPackageName())) {
      if (DevicePeers.isPeer(pkg)) {
        throw new IllegalArgumentException(
            pkg + " runs in a simulator of its own: send this command with \"device\":\"" + pkg + "\"");
      }
      throw new IllegalArgumentException(
          pkg + " is not installed; the simulator runs only " + app.getPackageName());
    }
  }

  /** What a command does, in a few words, for the person watching the window. */
  private static String summary(String name, JSONObject c) {
    String target = null;
    if (name.equals("shell")) target = c.optString("command", null);
    else if (c.has("text")) target = "\"" + c.optString("text") + "\"";
    else if (c.has("textContains")) target = "\"" + c.optString("textContains") + "\"…";
    else if (c.has("desc")) target = "\"" + c.optString("desc") + "\"";
    else if (c.has("resourceId")) target = "#" + c.optString("resourceId");
    else if (c.has("x") && c.has("y")) target = c.optInt("x") + "," + c.optInt("y");
    else if (c.has("key")) target = c.optString("key");
    else if (c.has("value")) target = c.optString("value");
    else if (c.has("uri")) target = c.optString("uri");
    else {
      JSONObject intent = c.optJSONObject("intent");
      if (intent != null) {
        target = intent.optString("data", intent.optString("component", intent.optString("action")));
      }
    }
    return target == null || target.isEmpty() ? name : name + " " + target;
  }

  private static JSONObject selector(JSONObject c) throws JSONException {
    JSONObject nested = c.optJSONObject("selector");
    if (nested != null) return nested;
    JSONObject selector = new JSONObject();
    for (String key :
        new String[] {
          "text", "textContains", "desc", "descContains", "resourceId", "cls", "clickable"
        }) {
      if (c.has(key)) selector.put(key, c.get(key));
    }
    return selector;
  }

  private JSONObject appops(JSONObject c) throws JSONException {
    String action = c.getString("action");
    String pkg = c.getString("package");
    String op = c.optString("op", "");
    String opStr = normalizeAppOp(op);
    android.app.AppOpsManager aom =
        (android.app.AppOpsManager) app.getSystemService(android.content.Context.APP_OPS_SERVICE);
    int uid = app.getApplicationInfo().uid;
    try {
      uid = app.getPackageManager().getApplicationInfo(pkg, 0).uid;
    } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {
      // Fall back to current app uid.
    }
    if ("set".equals(action)) {
      String modeName = c.getString("mode").toLowerCase(java.util.Locale.ROOT);
      int mode =
          switch (modeName) {
            case "allow" -> android.app.AppOpsManager.MODE_ALLOWED;
            case "ignore" -> android.app.AppOpsManager.MODE_IGNORED;
            case "deny" -> android.app.AppOpsManager.MODE_ERRORED;
            case "foreground" -> android.app.AppOpsManager.MODE_FOREGROUND;
            default -> android.app.AppOpsManager.MODE_DEFAULT;
          };
      // An op Settings owns for this app goes through its settings, with what a device sends.
      AppSettings.Setting setting =
          pkg.equals(app.getPackageName()) ? AppSettings.forOp(opStr) : null;
      if (setting != null
          && (mode == android.app.AppOpsManager.MODE_ALLOWED
              || mode == android.app.AppOpsManager.MODE_ERRORED
              || mode == android.app.AppOpsManager.MODE_IGNORED)) {
        appSettings.set(setting, mode == android.app.AppOpsManager.MODE_ALLOWED);
      }
      if (aom != null && !opStr.isEmpty()) {
        org.robolectric.shadows.ShadowAppOpsManager shadow =
            org.robolectric.shadow.api.Shadow.extract(aom);
        shadow.setMode(opStr, uid, pkg, mode);
      }
      if ("MANAGE_EXTERNAL_STORAGE".equalsIgnoreCase(op)
          || "android:manage_external_storage".equalsIgnoreCase(opStr)) {
        boolean allow = mode == android.app.AppOpsManager.MODE_ALLOWED;
        for (String setter :
            new String[] {"setExternalStorageManager", "setIsExternalStorageManager"}) {
          try {
            org.robolectric.shadows.ShadowEnvironment.class
                .getMethod(setter, boolean.class)
                .invoke(null, allow);
            break;
          } catch (ReflectiveOperationException ignored) {
            // Try next Robolectric method name.
          }
        }
      }
      return new Protocol.Json()
          .put("package", pkg)
          .put("op", opStr)
          .put("mode", modeName)
          .object();
    }
    int mode =
        aom != null && !opStr.isEmpty()
            ? aom.unsafeCheckOpNoThrow(opStr, uid, pkg)
            : android.app.AppOpsManager.MODE_DEFAULT;
    String modeName =
        switch (mode) {
          case android.app.AppOpsManager.MODE_ALLOWED -> "allow";
          case android.app.AppOpsManager.MODE_IGNORED -> "ignore";
          case android.app.AppOpsManager.MODE_ERRORED -> "deny";
          case android.app.AppOpsManager.MODE_FOREGROUND -> "foreground";
          default -> "default";
        };
    return new Protocol.Json()
        .put("package", pkg)
        .put("op", opStr)
        .put("mode", modeName)
        .put("output", op + ": " + modeName + "\n")
        .object();
  }

  private static String normalizeAppOp(String op) {
    if (op == null || op.isEmpty()) return "";
    if (op.contains(":")) return op.toLowerCase(java.util.Locale.ROOT);
    return "android:" + op.toLowerCase(java.util.Locale.ROOT);
  }

  private JSONObject accessibilityDump() throws JSONException {
    String enabled =
        android.provider.Settings.Secure.getString(
            app.getContentResolver(),
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
    StringBuilder out = new StringBuilder();
    JSONArray services = new JSONArray();
    if (enabled != null && !enabled.isBlank()) {
      for (String component : enabled.split(":")) {
        String trimmed = component.trim();
        if (trimmed.isEmpty()) continue;
        services.put(trimmed);
        android.content.ComponentName cn = android.content.ComponentName.unflattenFromString(trimmed);
        String label = trimmed;
        if (cn != null) {
          try {
            android.content.pm.ServiceInfo si = app.getPackageManager().getServiceInfo(cn, 0);
            CharSequence l = si.loadLabel(app.getPackageManager());
            if (l != null && l.length() > 0) label = l.toString();
          } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {
            // Keep component name as label.
          }
        }
        out.append("Service[label=").append(label).append(", component=").append(trimmed).append("]\n");
      }
    }
    return new Protocol.Json()
        .put("services", services)
        .put("output", out.toString())
        .object();
  }

  private static boolean isAppCrash(Throwable t) {
    if (t instanceof JSONException) return false;
    StackTraceElement[] frames = t.getStackTrace();
    if (frames.length > 0) {
      String topClass = frames[0].getClassName();
      if (topClass.startsWith("org.json.")
          || topClass.equals(Session.class.getName())
          || topClass.startsWith(Session.class.getName() + "$")) {
        return false;
      }
    }
    return true;
  }

  static JSONObject errorEventPayload(Throwable t, String threadName) {
    Protocol.Json json =
        new Protocol.Json()
            .put("kind", "crash")
            .put("exception", t.getClass().getName())
            .put("message", describe(t))
            .put("thread", threadName)
            .put("stack", stackArray(t));
    JSONArray causes = new JSONArray();
    Throwable cause = t.getCause();
    int depth = 0;
    while (cause != null && cause != t && depth++ < 8) {
      causes.put(
          new Protocol.Json()
              .put("exception", cause.getClass().getName())
              .put("message", cause.getMessage())
              .put("stack", stackArray(cause))
              .object());
      Throwable next = cause.getCause();
      if (next == cause) break;
      cause = next;
    }
    if (causes.length() > 0) json.put("causes", causes);
    return json.object();
  }

  private static JSONArray stackArray(Throwable t) {
    JSONArray frames = new JSONArray();
    StackTraceElement[] trace = t.getStackTrace();
    int limit = Math.min(trace.length, 64);
    for (int i = 0; i < limit; i++) {
      frames.put(trace[i].toString());
    }
    return frames;
  }

  static String describe(Throwable t) {
    Throwable root = t;
    while (root.getCause() != null && root.getCause() != root) root = root.getCause();
    String message = t.toString();
    if (root != t) message += " (caused by " + root + ")";
    StackTraceElement[] frames = root.getStackTrace();
    if (frames.length > 0) message += " at " + frames[0];
    return message;
  }
}
