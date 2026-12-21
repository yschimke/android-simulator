/*
 * Copyright 2026 The apksim authors
 * Copyright 2026 Yuri Schimke
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Framework-only standby warmup adapted from aglose/apksim's StandbyWarmup.java.
 */
package ee.schimke.composeai.simulator;

import android.app.Activity;
import org.robolectric.Robolectric;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.annotation.experimental.LazyApplication;
import org.robolectric.config.ConfigurationRegistry;
import org.robolectric.internal.AndroidSandbox;
import org.robolectric.manifest.AndroidManifest;
import org.robolectric.pluginapi.config.ConfigurationStrategy;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowTrace;
import org.robolectric.simulator.FixedConfiguration;

/**
 * Warms up the Android framework inside a standby or pooled simulator JVM before any app code runs:
 * loads the native graphics/SQLite runtime, extracts Conscrypt's native library, runs a throwaway
 * {@code NoActionBar} {@link Activity} lifecycle (warming {@code Activity}, {@code PhoneWindow},
 * {@code ViewRootImpl}, {@code Resources}, and linking framework {@code invokedynamic} call sites),
 * and then tears down and resets Robolectric state cleanly.
 *
 * <p>No app classes are loaded or executed during warmup.
 */
public final class StandbyWarmup {

  static final String PROPERTY = "composeai.simulator.standbyWarmup";
  static final String ENV = "ANDROID_SIMULATOR_STANDBY_WARMUP";

  private StandbyWarmup() {}

  public static boolean enabled() {
    String v = System.getProperty(PROPERTY);
    if (v == null || v.isBlank()) v = System.getenv(ENV);
    if (v != null && !v.isBlank()) return Boolean.parseBoolean(v);
    return Integer.getInteger("robolectric.deviceconfig.sdk", 0) == 37;
  }

  /** Runs a framework-only warmup using the default simulator configuration (for pooled JVMs). */
  public static void run(AndroidSandbox sandbox) {
    ConfigurationStrategy.Configuration configuration =
        FixedConfiguration.newBuilder()
            .put(ConscryptMode.Mode.class, ConscryptMode.Mode.OFF)
            .put(LooperMode.Mode.class, LooperMode.Mode.PAUSED)
            .put(LazyApplication.LazyLoad.class, LazyApplication.LazyLoad.OFF)
            .put(GraphicsMode.Mode.class, GraphicsMode.Mode.NATIVE)
            .put(SQLiteMode.Mode.class, SQLiteMode.Mode.NATIVE)
            .put(Config.class, new Config.Builder().build())
            .build();
    run(sandbox, configuration);
  }

  private static volatile boolean running;

  /** True while {@link #run} is executing its throwaway framework warmup lifecycle. */
  public static boolean isRunning() {
    return running;
  }

  /** Runs a framework-only warmup inside the sandbox on the main thread, then resets state. */
  public static void run(AndroidSandbox sandbox, ConfigurationStrategy.Configuration configuration) {
    if (!enabled()) return;
    long t0 = System.nanoTime();
    running = true;
    try {
      // Guava Resources.getResource("build.prop") inside DefaultNativeRuntimeLoader reads the
      // thread context classloader; without this, a pooled JVM or --train-aot fails to load
      // native SQLite/Graphics bindings and leaves DefaultNativeRuntimeLoader marked loaded.
      Thread.currentThread().setContextClassLoader(sandbox.getRobolectricClassLoader());
      ShadowTrace.doNotUseSetCrashOnIncorrectUsage(false);
      AndroidManifest emptyManifest = new AndroidManifest(null, null, null, null, null, null);
      sandbox.getTestEnvironment().setUpApplicationState("warmup", configuration, emptyManifest);
      conscrypt();
      try {
        ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class);
        controller.get().setTheme(android.R.style.Theme_DeviceDefault_NoActionBar);
        controller.setup().pause().stop().destroy();
        ShadowLooper.idleMainLooper();
      } finally {
        sandbox.getTestEnvironment().tearDownApplication();
        sandbox.getTestEnvironment().resetState();
        ConfigurationRegistry.instance = null;
      }
      long ms = (System.nanoTime() - t0) / 1_000_000L;
      System.err.println("android-simulator: standby warmup completed in " + ms + " ms");
    } catch (Throwable t) {
      if (Boolean.getBoolean("composeai.simulator.trainAot")) {
        if (t instanceof RuntimeException re) throw re;
        if (t instanceof Error err) throw err;
        throw new RuntimeException("AOT training warmup failed", t);
      }
      System.err.println("android-simulator: standby warmup skipped: " + t);
    } finally {
      running = false;
    }
  }

  private static void conscrypt() {
    try {
      Class.forName("org.conscrypt.Conscrypt", true, StandbyWarmup.class.getClassLoader())
          .getMethod("isAvailable")
          .invoke(null);
    } catch (ReflectiveOperationException | LinkageError ignored) {
      // Optional; OkHttp will load it on demand if absent.
    }
  }
}
