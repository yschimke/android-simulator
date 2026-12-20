package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.stdio.ProcessStreams;
import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.internal.AndroidSandbox;


/**
 * The launched JVM's entry point: what Robolectric's {@code SimulatorMain} does, on a {@link
 * SimulatorSandbox} so the manifest's content providers start before the application, and with two
 * things set first.
 *
 * <ul>
 *   <li>With the control channel on, {@code System.out} is pointed at stderr, so file descriptor 1
 *       carries only {@link Protocol} lines however much the app and Robolectric log.
 *   <li>The launcher activity is started through {@code Context.startActivity} rather than
 *       Robolectric's {@code setupActivity}, so it reaches {@link Navigator} like every activity
 *       the app starts later, and the back stack has one owner.
 * </ul>
 *
 * Arguments: the APK (Robolectric's resource APK, also on the classpath so its {@code
 * resources.arsc} opens), then extra classpath jars (the converted classes). A pooled JVM ({@link
 * PooledLaunch}) takes none: its app's arrive on stdin once the sandbox is ready.
 */
public final class LaunchMain {

  public static void main(String[] args) {
    // Before any app library loads and can move file descriptors 1 and 2 (gomobile does).
    ProcessStreams.capture();
    System.setErr(ProcessStreams.ERR);
    if ("stdio".equals(System.getProperty(Protocol.CONTROL_PROPERTY))) {
      System.setOut(ProcessStreams.ERR);
    }
    System.setProperty("robolectric.useContextStartActivity", "true");
    // Size and position non-fullscreen windows (dialogs, popups) by their measured size and
    // LayoutParams.gravity rather than Robolectric's legacy full-display frame pinned to (0, 0).
    if (System.getProperty("robolectric.windowManager.useRequestedSize") == null) {
      System.setProperty("robolectric.windowManager.useRequestedSize", "true");
    }
    // A Spinner's setSelection tells its OnItemSelectedListener at its next layout, as on a device,
    // not inside the call: Etar's event editor selects its calendar before it has the event the
    // selection is written to.
    if (System.getProperty("robolectric.useRealSpinnerSelection") == null) {
      System.setProperty("robolectric.useRealSpinnerSelection", "true");
    }
    // Android's BouncyCastle provider natively reads legacy BKS v1 trust stores (res/raw/*.bks);
    // desktop bcprov disables them unless this property is set before the provider initializes.
    if (System.getProperty("org.bouncycastle.bks.enable_v1") == null) {
      System.setProperty("org.bouncycastle.bks.enable_v1", "true");
    }
    // The host's fractional UI scale, which Java's Linux toolkit drops: bigger menus and text.
    UiScale.scaleSwingFonts();
    boolean trainAot = Boolean.getBoolean("composeai.simulator.trainAot");
    boolean pooled = PooledLaunch.enabled() || trainAot;
    // A pooled JVM learns its session's network when its app is bound, so it sets it up then.
    if (!pooled) installNetwork();
    // The app's crash reporter (Crashlytics, for one) installs its own handler and chains to the
    // one it found, so set ours first: an app crash is printed instead of ending the process
    // silently. One on this thread (the sandbox failing to start, say) ends the simulator, which
    // would otherwise sit with the window's threads and no app.
    Thread launcher = Thread.currentThread();
    Thread.setDefaultUncaughtExceptionHandler(
        (thread, error) -> {
          System.err.println("Uncaught exception in thread \"" + thread.getName() + "\":");
          NativeCode.report(error);
          // An uncaught UnsatisfiedLinkError is the app failing to load Android native code.
          // Exit so a control client gets more than a bare status 1 with the cause only on a
          // thread that already ended.
          boolean instrumenting =
              System.getProperty("composeai.simulator.instrument") != null
                  && !System.getProperty("composeai.simulator.instrument").isEmpty();
          if (thread == launcher || (!instrumenting && NativeCode.find(error) != null)) {
            System.exit(1);
          }
        });
    if (args.length < 1 && !pooled) {
      System.err.println("usage: LaunchMain <apk> [extra jars]");
      System.exit(2);
    }
    List<Path> classpath = new ArrayList<>();
    for (String arg : args) classpath.add(Path.of(arg));
    int sdk = Integer.parseInt(System.getProperty("robolectric.deviceconfig.sdk", "35"));

    Startup.mark(Startup.MAIN);
    AndroidSandbox sandbox = SimulatorSandbox.build(pooled ? List.of() : classpath, sdk);
    Startup.mark(Startup.SANDBOX);
    SimulatorSandboxClassLoader sandboxLoader =
        (SimulatorSandboxClassLoader) sandbox.getRobolectricClassLoader();
    if (!trainAot) {
      PooledLaunch.recordWhenReady(sandboxLoader);
    }
    if (pooled) {
      List<String> index = PooledLaunch.index();
      int preloaded = PooledLaunch.preload(sandboxLoader, index);
      System.err.println("android-simulator: pooled, " + preloaded + " classes preloaded");
      warmPooledSandbox(sandbox);
      if (trainAot) {
        System.err.println("android-simulator: AOT training warmup complete");
        System.exit(0);
      }
      String[] jars = awaitBind(sandbox);
      classpath.clear();
      for (String jar : jars) classpath.add(Path.of(jar));
      sandboxLoader.bindApk(classpath);
      List<String> shadowed = sandboxLoader.shadowedByApk(index);
      if (!shadowed.isEmpty()) {
        System.err.println(
            "android-simulator: the APK carries "
                + shadowed.size()
                + " class(es) this pooled simulator loaded from its own jars first, which the app"
                + " now shares: "
                + shadowed.subList(0, Math.min(5, shadowed.size())));
      }
      installNetwork();
    }
    File apk = classpath.get(0).toFile();
    try {
      sandbox.runOnMainThread(
          () -> {
            try {
              Class<?> loader = sandbox.bootstrappedClass(ApkAppLoader.class);
              Constructor<?> ctor = loader.getConstructor(AndroidSandbox.class, Path.class);
              ((Runnable) ctor.newInstance(sandbox, apk.toPath())).run();
            } catch (ReflectiveOperationException e) {
              throw new RuntimeException(e);
            }
          });
    } catch (Throwable t) {
      NativeCode.report(t);
      System.exit(1);
    }
  }

  /** Warms framework classes, native runtime and call sites in a pooled sandbox before bind. */
  private static void warmPooledSandbox(AndroidSandbox sandbox) {
    sandbox.runOnMainThread(
        () -> {
          try {
            Class<?> warmup = sandbox.bootstrappedClass(StandbyWarmup.class);
            warmup.getMethod("run", AndroidSandbox.class).invoke(null, sandbox);
          } catch (ReflectiveOperationException e) {
            System.err.println("android-simulator: pooled warmup skipped: " + e);
          }
        });
  }

  /** The pooled JVM's wait for its app, in the sandbox ({@code PooledBind}): its jars. */
  private static String[] awaitBind(AndroidSandbox sandbox) {
    String[][] jars = new String[1][];
    sandbox.runOnMainThread(
        () -> {
          try {
            Class<?> bind = sandbox.bootstrappedClass(PooledBind.class);
            jars[0] = (String[]) bind.getMethod("await").invoke(null);
          } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
          }
        });
    return jars[0];
  }

  /**
   * Before any app code builds an HTTP client: the simulated network decides what its traffic
   * reaches (NetworkSim drives it). Online and untouched until then.
   */
  private static void installNetwork() {
    // In a sandbox with no network of its own: the app's traffic goes through the desktop shell's
    // proxy. Set before NetworkGate and any client reads the proxy settings.
    ProxyRelay.install();
    // --fake-services: its CA, minted now, joins --proxy-ca's before the trust store is built.
    FakeServices.prepare();
    // --http-proxy / --proxy-ca: a proxy of the person's own (MockServer), and its CA trusted.
    String upstream = UpstreamProxy.install();
    if (upstream != null) System.err.println("android-simulator: network: " + upstream);
    // --fake-services: its proxy in front of whichever the two above set.
    String fakes = FakeServices.start();
    if (fakes != null) System.err.println("android-simulator: network: " + fakes);
    ee.schimke.composeai.simulator.net.NetworkGate.install();
    // --pcap: the app's connections from its first, before any app code runs.
    ee.schimke.composeai.simulator.net.PcapCapture.startFromProperty();
  }

  private LaunchMain() {}
}
