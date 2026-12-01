package ee.schimke.composeai.chromium;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Finding a Chromium, its command line, its sandbox, and starting one (real or a stand-in). */
public class ChromiumTest {

  private File root;

  @Before
  public void makeRoot() throws IOException {
    root = Files.createTempDirectory("chromium-test").toFile();
  }

  @After
  public void deleteRoot() {
    Chromium.deleteTree(root);
  }

  private File executable(String path) throws IOException {
    File file = new File(root, path);
    file.getParentFile().mkdirs();
    Files.writeString(file.toPath(), "#!/bin/sh\nexit 0\n");
    assertTrue(file.setExecutable(true));
    return file;
  }

  private ChromiumFinder.Lookup lookup(String property, Map<String, String> env) {
    return new ChromiumFinder.Lookup(
        property,
        env,
        new File(root, "home"),
        List.of(new File(root, "Applications")),
        new File(root, "opt/pw-browsers"));
  }

  private File find(String property, Map<String, String> env) {
    return ChromiumFinder.find(lookup(property, env));
  }

  @Test
  public void theChoicesAreTakenInOrder() throws IOException {
    File headlessShell = executable("bin/chrome-headless-shell");
    Map<String, String> env = new HashMap<>();
    env.put("PATH", new File(root, "bin").getPath());
    assertEquals("only a headless shell: that one", headlessShell, find(null, env));

    File playwrightShell =
        executable(
            "home/.cache/ms-playwright/chromium_headless_shell-1200/"
                + "chrome-headless-shell-linux64/chrome-headless-shell");
    env.put("PATH", "");
    assertEquals(playwrightShell, find(null, env));

    File system = executable("opt/pw-browsers/chromium-1100/chrome-linux64/chrome");
    assertEquals("a full Chromium before any headless shell", system, find(null, env));
    executable("home/.cache/ms-playwright/chromium-1000/chrome-linux64/chrome");
    File newest = executable("home/.cache/ms-playwright/chromium-1243/chrome-linux64/chrome");
    assertEquals("the user's cache, newest build", newest, find(null, env));
    File given = executable("custom/chromium-7/chrome-linux/chrome");
    env.put("PLAYWRIGHT_BROWSERS_PATH", new File(root, "custom").getPath());
    assertEquals(given, find(null, env));

    File mac = executable("Applications/Google Chrome.app/Contents/MacOS/Google Chrome");
    assertEquals(mac, find(null, env));

    executable("bin/google-chrome");
    File chromium = executable("bin2/chromium");
    env.put("PATH", new File(root, "bin").getPath() + File.pathSeparator + new File(root, "bin2"));
    assertEquals("each name in every directory, before the next name", chromium, find(null, env));

    env.put("CHROME_PATH", "/somewhere/chrome");
    assertEquals(new File("/somewhere/chrome"), find(null, env));
    env.put("COMPOSE_PREVIEW_CHROMIUM", "/elsewhere/chromium");
    assertEquals(new File("/elsewhere/chromium"), find(null, env));
    assertEquals(new File("/the/property"), find("/the/property", env));
  }

  @Test
  public void aHeadlessLaunchTakesTheHeadlessShellFirstAfterAnExplicitChoice() throws IOException {
    File chromium = executable("bin/chromium");
    File shell =
        executable(
            "home/.cache/ms-playwright/chromium_headless_shell-1200/"
                + "chrome-headless-shell-linux64/chrome-headless-shell");
    Map<String, String> env = new HashMap<>();
    env.put("PATH", new File(root, "bin").getPath());
    assertEquals("a window: the full Chromium", chromium, find(null, env));
    assertEquals(
        "headless: the lighter shell", shell, ChromiumFinder.find(lookup(null, env), true));
    env.put("CHROME_PATH", "/somewhere/chrome");
    assertEquals(
        "$CHROME_PATH, which other tools share, is for a window",
        new File("/somewhere/chrome"),
        find(null, env));
    assertEquals(
        "headless: the shell before $CHROME_PATH", shell, ChromiumFinder.find(lookup(null, env), true));
    env.put("COMPOSE_PREVIEW_CHROMIUM", "/elsewhere/chromium");
    assertEquals(
        "the simulator's own choice still wins",
        new File("/elsewhere/chromium"),
        ChromiumFinder.find(lookup(null, env), true));
    assertEquals(
        new File("/the/property"), ChromiumFinder.find(lookup("/the/property", env), true));
  }

  @Test
  public void aHeadlessLaunchWithNoShellTakesTheFullChromium() throws IOException {
    File chromium = executable("bin/chromium");
    Map<String, String> env = Map.of("PATH", new File(root, "bin").getPath());
    assertEquals(chromium, ChromiumFinder.find(lookup(null, env), true));
  }

  @Test
  public void nothingFoundIsNull() {
    assertNull(find(null, Map.of("PATH", new File(root, "bin").getPath())));
  }

  @Test
  public void theCommandLineMapsTheEmulatorsHostAlias() {
    File chromium = new File("/usr/bin/chromium");
    File profile = new File("/tmp/profile");
    List<String> headless = Chromium.commandLine(chromium, profile, true, false);
    assertTrue(headless.contains("--host-resolver-rules=MAP 10.0.2.2 127.0.0.1"));
    assertTrue(headless.contains("--remote-debugging-port=0"));
    assertTrue(headless.contains("--user-data-dir=/tmp/profile"));
    assertTrue(headless.contains("--headless=new"));
    assertFalse(headless.contains("--no-sandbox"));
    assertTrue(Chromium.commandLine(chromium, profile, true, true).contains("--no-sandbox"));
    assertFalse(Chromium.commandLine(chromium, profile, false, false).contains("--headless=new"));
    assertTrue(
        "a headless shell has no window to show",
        Chromium.commandLine(new File("/opt/chrome-headless-shell"), profile, false, false)
            .contains("--headless=new"));
  }

  @Test
  public void chromiumRunsWithoutItsSandboxWhereItCannotStart() {
    assertTrue("root", Chromium.sandboxUnavailable("root", null));
    // GitHub's Ubuntu runners: AppArmor restricts unprivileged user namespaces.
    assertTrue("restricted", Chromium.sandboxUnavailable("runner", "1\n"));
    assertFalse(Chromium.sandboxUnavailable("runner", "0\n"));
    assertFalse(Chromium.sandboxUnavailable("runner", null));
  }

  @Test
  public void theUserAgentIsAPhonesChromeOfTheSameVersion() {
    assertEquals("158.0.8127.36", Chromium.chromeVersion("Chrome/158.0.8127.36"));
    assertEquals("158.0.8127.36", Chromium.chromeVersion("HeadlessChrome/158.0.8127.36"));
  }

  @Test
  public void theWebsSchemesStayInTheBrowser() {
    assertTrue(WebSchemes.isWeb("https://example.com"));
    assertTrue(WebSchemes.isWeb("about:blank"));
    assertTrue(WebSchemes.isWeb("/relative"));
    assertFalse(WebSchemes.isWeb("myapp://cb"));
    assertFalse(WebSchemes.isWeb("intent://cb#Intent;scheme=myapp;end"));
    assertFalse(WebSchemes.isWeb("com.example.app:/oauth2redirect"));
    assertTrue(WebSchemes.protocolPattern(), WebSchemes.protocolPattern().contains("|https|"));
  }

  /** Temporary directories this JVM's launches made. */
  private static Set<String> launchDirs() {
    File[] dirs =
        new File(System.getProperty("java.io.tmpdir"))
            .listFiles(f -> f.getName().startsWith("simulator-chromium"));
    return dirs == null
        ? Set.of()
        : Arrays.stream(dirs).map(File::getName).collect(Collectors.toSet());
  }

  @Test
  public void aChromiumThatBlamesItsSandboxIsStartedOnceMoreWithoutIt() throws Exception {
    assumeTrue("a POSIX shell", new File("/bin/sh").canExecute());
    File calls = new File(root, "calls");
    // A stand-in that writes its arguments and dies as Chromium does without a usable sandbox.
    File binary = new File(root, "chromium");
    Files.writeString(
        binary.toPath(),
        "#!/bin/sh\necho \"$*\" >> '"
            + calls.getPath()
            + "'\necho 'FATAL:zygote_host_impl_linux.cc No usable sandbox!'\nexit 1\n");
    assertTrue(binary.setExecutable(true));
    Set<String> before = launchDirs();
    try {
      Chromium.launch(binary, true);
      fail("it exits");
    } catch (IllegalStateException e) {
      assertTrue("the log's end says why: " + e.getMessage(), e.getMessage().contains("sandbox"));
    }
    List<String> lines = Files.readAllLines(calls.toPath(), StandardCharsets.UTF_8);
    // Twice, and no more: the second start is without the sandbox, whatever the first was.
    assertEquals(lines.toString(), 2, lines.size());
    assertTrue(lines.get(1).contains("--no-sandbox"));
    assertEquals("no profile is left behind", before, launchDirs());
  }

  @Test
  public void aChromiumThatExitsForAnotherReasonIsStartedOnceMoreAsItWas() throws Exception {
    assumeTrue("a POSIX shell", new File("/bin/sh").canExecute());
    File calls = new File(root, "calls");
    // Dies at start as a busy CI runner's Chromium can, saying nothing of its sandbox.
    File binary = new File(root, "chromium");
    Files.writeString(
        binary.toPath(),
        "#!/bin/sh\necho \"$*\" >> '"
            + calls.getPath()
            + "'\necho 'FATAL:platform_shared_memory_region_posix.cc Creating shared memory failed'\nexit 1\n");
    assertTrue(binary.setExecutable(true));
    Set<String> before = launchDirs();
    try {
      Chromium.launch(binary, true);
      fail("it exits");
    } catch (IllegalStateException e) {
      assertTrue("the log's end says why: " + e.getMessage(), e.getMessage().contains("memory"));
    }
    List<String> lines = Files.readAllLines(calls.toPath(), StandardCharsets.UTF_8);
    assertEquals(lines.toString(), 2, lines.size());
    // As the first, but for its own fresh profile directory.
    assertEquals(
        "the second start is as the first",
        lines.get(0).replaceAll("simulator-chromium\\d+", "simulator-chromium"),
        lines.get(1).replaceAll("simulator-chromium\\d+", "simulator-chromium"));
    assertEquals("no profile is left behind", before, launchDirs());
  }

  @Test
  public void aRealChromiumStartsAnswersAndLeavesNothingBehind() throws Exception {
    File binary = Chromium.find();
    assumeTrue("no Chromium installed", binary != null);
    Set<String> before = launchDirs();
    File profileDir;
    try (Chromium chromium = Chromium.launch(binary, true)) {
      assertTrue(chromium.version, chromium.version.contains("/"));
      assertTrue(chromium.headless);
      assertTrue(chromium.webSocketUrl, chromium.webSocketUrl.startsWith("ws://127.0.0.1:"));
      assertTrue(chromium.isAlive());
      assertTrue(chromium.mobileUserAgent().contains("Mobile Safari"));
      profileDir = chromium.log.getParentFile();
      assertTrue(profileDir.isDirectory());
    }
    assertFalse("the profile is deleted", profileDir.exists());
    assertEquals(before, launchDirs());
  }
}
