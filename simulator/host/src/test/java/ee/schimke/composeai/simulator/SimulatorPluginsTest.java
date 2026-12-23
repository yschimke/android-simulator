package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.io.File;
import java.io.FileOutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public class SimulatorPluginsTest {

  private static final Set<String> ALL_BUILTIN_IDS =
      Set.of(
          "firebase",
          "gms-ads",
          "gms-auth",
          "gms-blockstore",
          "gms-cast",
          "gms-home",
          "gms-location",
          "gms-maps",
          "gms-nearby",
          "gms-passkeys",
          "gms-pay",
          "gms-provider-installer",
          "gms-restore-credential",
          "gms-scanner",
          "gms-trusted-time",
          "health-connect",
          "mlkit-genai",
          "play-billing",
          "play-core",
          "play-install-referrer",
          "splash-screen",
          "wear-complications");

  @After
  public void tearDown() {
    SimulatorPluginHost.resetForTest();
  }

  private static Set<String> ids(List<SimulatorPlugin> plugins) {
    Set<String> out = new TreeSet<>();
    for (SimulatorPlugin p : plugins) out.add(p.id());
    return out;
  }

  @Test
  public void discoversAllBuiltinPluginsOnPlayStoreApi36() {
    PluginEnvironment env =
        SimulatorPlugins.environment(SystemImageProfile.GOOGLE_APIS_PLAYSTORE, 36, k -> null);
    List<SimulatorPlugin> plugins =
        SimulatorPlugins.discover(SimulatorPluginsTest.class.getClassLoader(), env);

    assertEquals(ALL_BUILTIN_IDS, ids(plugins));

    SimulatorPlugins.SandboxContributions contributions =
        SimulatorPlugins.collectSandbox(plugins, env);
    // Spot-check shadows across Firebase, GMS, Play Core, Install Referrer, and Health Connect.
    Map<String, String> byTarget = new LinkedHashMap<>();
    for (SimulatorPlugins.ShadowBinding binding : contributions.shadows) {
      byTarget.put(binding.targetClassName, binding.shadowClassName);
    }
    assertEquals(
        "ee.schimke.composeai.simulator.shadows.firebase.ShadowFirebaseAnalytics",
        byTarget.get("com.google.firebase.analytics.FirebaseAnalytics"));
    assertEquals(
        "ee.schimke.composeai.simulator.shadows.gms.ShadowGoogleSignIn",
        byTarget.get("com.google.android.gms.auth.api.signin.GoogleSignIn"));
    assertEquals(
        "ee.schimke.composeai.simulator.shadows.play.ShadowAppUpdateManagerFactory",
        byTarget.get("com.google.android.play.core.appupdate.AppUpdateManagerFactory"));
    assertEquals(
        "ee.schimke.composeai.simulator.shadows.ShadowHealthConnectManager",
        byTarget.get("android.health.connect.HealthConnectManager"));
    // Platform HealthConnectManager is already under android. so instrumentTarget is false.
    assertFalse(
        contributions.instrumentedClasses.contains("android.health.connect.HealthConnectManager"));
    assertTrue(
        contributions.instrumentedClasses.contains(
            "com.google.android.gms.auth.api.signin.GoogleSignIn"));
  }

  @Test
  public void aPhoneWithItsHomeScreenAddsTheWidgetsPanel() {
    PluginEnvironment phone =
        SimulatorPlugins.environment(
            SystemImageProfile.GOOGLE_APIS_PLAYSTORE,
            36,
            k -> k.equals(HomeScreen.PROPERTY) ? "true" : null);
    Set<String> expected = new TreeSet<>(ALL_BUILTIN_IDS);
    expected.add("widgets");
    assertEquals(
        expected,
        ids(SimulatorPlugins.discover(SimulatorPluginsTest.class.getClassLoader(), phone)));
  }

  @Test
  public void aWatchAddsItsSystemUisPanels() {
    PluginEnvironment watch =
        SimulatorPlugins.environment(
            SystemImageProfile.GOOGLE_APIS_PLAYSTORE,
            36,
            k -> k.equals("composeai.simulator.formFactor") ? "wear" : null);
    Set<String> expected = new TreeSet<>(ALL_BUILTIN_IDS);
    expected.add("wear-watchface");
    expected.add("wear-widgets");
    assertEquals(
        expected,
        ids(SimulatorPlugins.discover(SimulatorPluginsTest.class.getClassLoader(), watch)));
  }

  @Test
  public void gatesBuiltinPluginsBySystemImageProfileAndApiLevel() {
    PluginEnvironment aosp33 =
        SimulatorPlugins.environment(SystemImageProfile.AOSP, 33, k -> null);
    assertEquals(
        Set.of("firebase", "splash-screen"),
        ids(SimulatorPlugins.discover(SimulatorPluginsTest.class.getClassLoader(), aosp33)));

    PluginEnvironment aosp34 =
        SimulatorPlugins.environment(SystemImageProfile.AOSP, 34, k -> null);
    assertEquals(
        Set.of("firebase", "health-connect", "splash-screen", "wear-complications"),
        ids(SimulatorPlugins.discover(SimulatorPluginsTest.class.getClassLoader(), aosp34)));

    PluginEnvironment googleApis33 =
        SimulatorPlugins.environment(SystemImageProfile.GOOGLE_APIS, 33, k -> null);
    Set<String> googleApis33Ids =
        ids(SimulatorPlugins.discover(SimulatorPluginsTest.class.getClassLoader(), googleApis33));
    assertTrue(googleApis33Ids.contains("gms-auth"));
    assertTrue(googleApis33Ids.contains("firebase"));
    assertFalse(googleApis33Ids.contains("play-billing"));
    assertFalse(googleApis33Ids.contains("play-core"));
    assertFalse(googleApis33Ids.contains("play-install-referrer"));
    assertFalse(googleApis33Ids.contains("health-connect"));

    // Play Store on API 33 enables Health Connect Jetpack client only, not API 34+ platform manager.
    PluginEnvironment play33 =
        SimulatorPlugins.environment(SystemImageProfile.GOOGLE_APIS_PLAYSTORE, 33, k -> null);
    List<SimulatorPlugin> play33Plugins =
        SimulatorPlugins.discover(SimulatorPluginsTest.class.getClassLoader(), play33);
    // The Wear SDK, and so wear-complications, starts at API 34.
    Set<String> play33Expected = new TreeSet<>(ALL_BUILTIN_IDS);
    play33Expected.remove("wear-complications");
    assertEquals(play33Expected, ids(play33Plugins));
    SimulatorPlugins.SandboxContributions play33Contrib =
        SimulatorPlugins.collectSandbox(play33Plugins, play33);
    boolean hasPlatformManager =
        play33Contrib.shadows.stream()
            .anyMatch(s -> s.targetClassName.equals("android.health.connect.HealthConnectManager"));
    boolean hasJetpackClient =
        play33Contrib.shadows.stream()
            .anyMatch(
                s -> s.targetClassName.equals("androidx.health.connect.client.HealthConnectClient"));
    assertFalse(hasPlatformManager);
    assertTrue(hasJetpackClient);
  }

  @Test
  public void disablePluginsPropertyFiltersByPluginId() {
    PluginEnvironment env =
        SimulatorPlugins.environment(
            SystemImageProfile.GOOGLE_APIS_PLAYSTORE,
            36,
            key -> SimulatorPlugins.DISABLE_PROPERTY.equals(key) ? "gms-ads, firebase" : null);
    Set<String> active =
        ids(SimulatorPlugins.discover(SimulatorPluginsTest.class.getClassLoader(), env));
    assertFalse(active.contains("gms-ads"));
    assertFalse(active.contains("firebase"));
    assertTrue(active.contains("gms-auth"));
  }

  @Test
  public void rejectsDuplicatePluginIds() {
    PluginEnvironment env =
        SimulatorPlugins.environment(SystemImageProfile.AOSP, 36, k -> null);
    SimulatorPlugin first = new SimulatorPlugin() {
      @Override
      public String id() {
        return "dup";
      }
    };
    SimulatorPlugin second = new SimulatorPlugin() {
      @Override
      public String id() {
        return "dup";
      }
    };
    assertThrows(
        IllegalStateException.class, () -> SimulatorPlugins.select(List.of(first, second), env));
  }

  @Test
  public void gmsHomePluginRoutesMatterPayloadOnHomeCommandOnly() throws Exception {
    PluginEnvironment env =
        SimulatorPlugins.environment(SystemImageProfile.GOOGLE_APIS_PLAYSTORE, 36, k -> null);
    SimulatorPlugin gmsHome =
        SimulatorPlugins.discover(SimulatorPluginsTest.class.getClassLoader(), env).stream()
            .filter(p -> p.id().equals("gms-home"))
            .findFirst()
            .orElseThrow();
    assertTrue(gmsHome.handlesCommand("gmsHome", new JSONObject()));
    assertFalse(gmsHome.handlesCommand("home", new JSONObject()));
    assertTrue(gmsHome.handlesCommand("home", new JSONObject().put("action", "state")));
  }

  @Test
  public void onlyTheHandlingPluginDecidesWhetherACommandChangesUi() throws Exception {
    PluginEnvironment env =
        SimulatorPlugins.environment(SystemImageProfile.GOOGLE_APIS_PLAYSTORE, 36, k -> null);
    SimulatorPlugin greedy =
        new SimulatorPlugin() {
          @Override
          public String id() {
            return "greedy";
          }

          @Override
          public Set<String> commandNames() {
            return Set.of("greedy");
          }

          @Override
          public boolean changesUi(String commandName) {
            return true;
          }
        };
    List<SimulatorPlugin> plugins =
        new ArrayList<>(
            SimulatorPlugins.discover(SimulatorPluginsTest.class.getClassLoader(), env));
    plugins.add(greedy);
    SimulatorPluginHost host = SimulatorPluginHost.forTest(env, plugins);
    assertTrue(host.changesUi("greedy", new JSONObject()));
    assertTrue(host.changesUi("splash", new JSONObject()));
    // No plugin answers for a command it does not handle, whatever it says about its own.
    for (String read : List.of("info", "hierarchy", "screenshot", "plugins", "logcat")) {
      assertNull(read, host.changesUi(read, new JSONObject()));
    }
    assertNull(host.changesUi("home", new JSONObject()));
    // A plugin may decide by the payload: Firebase settles after delivering a message, not after a
    // read.
    assertTrue(host.changesUi("firebase", new JSONObject().put("action", "fcmSend")));
    assertFalse(host.changesUi("firebase", new JSONObject().put("action", "fcmMessages")));
    assertFalse(host.changesUi("firebase", new JSONObject()));
    assertTrue(host.changesUi("firebase", new JSONObject().put("action", "fcmRotateToken")));
    assertTrue(host.changesUi("firebase", new JSONObject().put("action", "clear")));
  }

  @Test
  public void hostDrivesFullLifecycleAndCommandDispatch() throws Exception {
    List<String> events = new ArrayList<>();
    SimulatorPlugin plugin =
        new SimulatorPlugin() {
          @Override
          public String id() {
            return "acme-test";
          }

          @Override
          public int order() {
            return -10;
          }

          @Override
          public void onBeforeProviders(PluginStartupContext context) {
            events.add("beforeProviders");
          }

          @Override
          public void onBeforeApplicationCreate(PluginStartupContext context) {
            events.add("beforeAppCreate");
          }

          @Override
          public void onSessionStart(PluginSessionContext context) {
            events.add("sessionStart");
          }

          @Override
          public Set<String> commandNames() {
            return Set.of("acme");
          }

          @Override
          public String commandUsage(String commandName) {
            return "{msg} echoes msg";
          }

          @Override
          public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
            events.add("cmd:" + commandName);
            return new JSONObject().put("echo", payload.optString("msg"));
          }

          @Override
          public void onCycle() {
            events.add("cycle");
          }

          @Override
          public void onClearData(String packageName) {
            events.add("clear:" + packageName);
          }

          @Override
          public void onShutdown() {
            events.add("shutdown");
          }
        };

    PluginEnvironment env =
        SimulatorPlugins.environment(SystemImageProfile.AOSP, 36, k -> null);
    SimulatorPluginHost host = SimulatorPluginHost.forTest(env, List.of(plugin));
    host.onBeforeProviders(null);
    host.onBeforeApplicationCreate(null);
    host.onSessionStart(null, null, null);
    assertTrue(host.changesUi("acme", new JSONObject()));
    assertNull(host.changesUi("other", new JSONObject()));

    JSONObject reply = host.handleCommand("acme", new JSONObject().put("msg", "hi"));
    assertNotNull(reply);
    assertEquals("hi", reply.getString("echo"));
    assertNull(host.handleCommand("unknown", new JSONObject()));

    host.onCycle();
    host.onClearData("com.acme.app");
    host.onShutdown();

    assertEquals(
        List.of(
            "beforeProviders",
            "beforeAppCreate",
            "sessionStart",
            "cmd:acme",
            "cycle",
            "clear:com.acme.app",
            "shutdown"),
        events);

    JSONArray described = host.describe().getJSONArray("plugins");
    assertEquals(1, described.length());
    assertEquals("acme-test", described.getJSONObject(0).getString("id"));
    assertEquals(-10, described.getJSONObject(0).getInt("order"));
    assertEquals("acme", described.getJSONObject(0).getJSONArray("commands").getString(0));
    assertEquals(
        "{msg} echoes msg",
        described.getJSONObject(0).getJSONObject("usage").getString("acme"));
  }

  @Test
  public void loadsExternalAppPluginJarViaServiceLoader() throws Exception {
    File tempDir = Files.createTempDirectory("sim-external-plugin-test").toFile();
    try {
      File srcDir = new File(tempDir, "src/com/example/plugin");
      assertTrue(srcDir.mkdirs());
      File javaFile = new File(srcDir, "CustomAppPlugin.java");
      Files.writeString(
          javaFile.toPath(),
          "package com.example.plugin;\n"
              + "import ee.schimke.composeai.simulator.plugin.*;\n"
              + "import java.util.Set;\n"
              + "import org.json.JSONObject;\n"
              + "public final class CustomAppPlugin implements SimulatorPlugin {\n"
              + "  @Override public String id() { return \"example-custom\"; }\n"
              + "  @Override public void configureSandbox(SandboxContribution s, PluginEnvironment e) {\n"
              + "    s.addShadow(\"com.example.Sdk\", \"com.example.plugin.ShadowSdk\");\n"
              + "  }\n"
              + "  @Override public Set<String> commandNames() { return Set.of(\"exampleSdk\"); }\n"
              + "  @Override public JSONObject handleCommand(String name, JSONObject payload) {\n"
              + "    return new JSONObject().put(\"handled\", name);\n"
              + "  }\n"
              + "}\n",
          StandardCharsets.UTF_8);

      File classesDir = new File(tempDir, "classes");
      assertTrue(classesDir.mkdirs());
      JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
      assertNotNull("JDK compiler required for external plugin jar test", compiler);
      int rc =
          compiler.run(
              null,
              null,
              null,
              "-cp",
              System.getProperty("java.class.path"),
              "-d",
              classesDir.getAbsolutePath(),
              javaFile.getAbsolutePath());
      assertEquals("external plugin compilation failed", 0, rc);

      File pluginJar = new File(tempDir, "example-plugin.jar");
      try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(pluginJar))) {
        jos.putNextEntry(new JarEntry("com/example/plugin/CustomAppPlugin.class"));
        jos.write(Files.readAllBytes(new File(classesDir, "com/example/plugin/CustomAppPlugin.class").toPath()));
        jos.closeEntry();
        jos.putNextEntry(
            new JarEntry("META-INF/services/ee.schimke.composeai.simulator.plugin.SimulatorPlugin"));
        jos.write("com.example.plugin.CustomAppPlugin\n".getBytes(StandardCharsets.UTF_8));
        jos.closeEntry();
      }

      PluginEnvironment env =
          SimulatorPlugins.environment(SystemImageProfile.AOSP, 33, k -> null);
      try (URLClassLoader loader =
          new URLClassLoader(
              new URL[] {pluginJar.toURI().toURL()}, SimulatorPluginsTest.class.getClassLoader())) {
        List<SimulatorPlugin> discovered = SimulatorPlugins.discover(loader, env);
        assertEquals(Set.of("example-custom", "firebase", "splash-screen"), ids(discovered));

        SimulatorPlugins.SandboxContributions contributions =
            SimulatorPlugins.collectSandbox(discovered, env);
        assertTrue(contributions.instrumentedClasses.contains("com.example.Sdk"));
        assertTrue(
            contributions.shadows.stream()
                .anyMatch(
                    b ->
                        b.targetClassName.equals("com.example.Sdk")
                            && b.shadowClassName.equals("com.example.plugin.ShadowSdk")));

        SimulatorPluginHost host = SimulatorPluginHost.forTest(env, discovered);
        JSONObject result = host.handleCommand("exampleSdk", new JSONObject());
        assertNotNull(result);
        assertEquals("exampleSdk", result.getString("handled"));
      }
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void deleteRecursively(File f) {
    if (f.isDirectory()) {
      File[] children = f.listFiles();
      if (children != null) {
        for (File c : children) deleteRecursively(c);
      }
    }
    f.delete();
  }
}
