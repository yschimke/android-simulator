package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.os.StrictMode;
import android.os.strictmode.DiskWriteViolation;
import android.os.strictmode.Violation;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/**
 * Regression tests for {@link SimulatorShadowContextImpl#getSharedPreferences(String, int)} under
 * {@link StrictMode} (#217).
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowContextImpl.class})
public class SimulatorShadowContextImplTest {

  private static void deleteTree(File file) {
    if (!file.exists()) return;
    File[] children = file.listFiles();
    if (children != null) {
      for (File child : children) deleteTree(child);
    }
    file.delete();
  }

  /**
   * Mirrors {@code androidx.wear.tiles.DiskAccessAllowedPrefs.wrap}: allows disk reads only, with
   * disk writes detected on a fresh data dir that has no {@code shared_prefs/} directory yet.
   */
  @Test
  public void getSharedPreferencesDoesNotTriggerDiskWriteViolationWhenSharedPrefsMissing() {
    Application app = RuntimeEnvironment.getApplication();
    File prefsDir = new File(app.getDataDir(), "shared_prefs");
    deleteTree(prefsDir);
    assertFalse("precondition: shared_prefs does not exist yet", prefsDir.exists());

    List<Violation> violations = new ArrayList<>();
    StrictMode.ThreadPolicy previous = StrictMode.getThreadPolicy();
    StrictMode.setThreadPolicy(
        new StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .penaltyListener(Runnable::run, violations::add)
            .build());
    try {
      StrictMode.ThreadPolicy readPolicy = StrictMode.allowThreadDiskReads();
      try {
        SharedPreferences prefs =
            app.getSharedPreferences("active_tiles_shared_preferences", Context.MODE_PRIVATE);
        assertNotNull(prefs);
      } finally {
        StrictMode.setThreadPolicy(readPolicy);
      }
      // StrictMode delivers thread violations via the main looper.
      Shadows.shadowOf(Looper.getMainLooper()).idle();
    } finally {
      StrictMode.setThreadPolicy(previous);
    }

    assertTrue("shared_prefs directory should have been created", prefsDir.isDirectory());
    assertTrue(
        "expected no DiskWriteViolation, got: " + violations,
        violations.stream().noneMatch(v -> v instanceof DiskWriteViolation));
    assertTrue(
        "expected no violations when disk reads were allowed, got: " + violations,
        violations.isEmpty());
  }

  /**
   * Restoring the caller's thread policy before returning from {@code getSharedPreferences} keeps
   * {@code StrictMode} active for subsequent disk writes (such as {@code Os.mkdir}).
   */
  @Test
  public void getSharedPreferencesRestoresStrictModePolicy() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    File prefsDir = new File(app.getDataDir(), "shared_prefs");
    deleteTree(prefsDir);

    List<Violation> violations = new ArrayList<>();
    StrictMode.ThreadPolicy strict =
        new StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .penaltyListener(Runnable::run, violations::add)
            .build();
    StrictMode.ThreadPolicy previous = StrictMode.getThreadPolicy();
    StrictMode.setThreadPolicy(strict);
    try {
      SharedPreferences prefs =
          app.getSharedPreferences("unwrapped_prefs", Context.MODE_PRIVATE);
      assertNotNull(prefs);
      Shadows.shadowOf(Looper.getMainLooper()).idle();
      assertTrue(
          "expected no DiskWriteViolation during getSharedPreferences, got: " + violations,
          violations.stream().noneMatch(v -> v instanceof DiskWriteViolation));

      // Policy must still be active afterwards (not left relaxed).
      File probe = new File(app.getDataDir(), "strictmode_probe_dir");
      deleteTree(probe);
      android.system.Os.mkdir(probe.getAbsolutePath(), 0700);
      Shadows.shadowOf(Looper.getMainLooper()).idle();
      assertTrue(
          "expected StrictMode to still detect subsequent DiskWriteViolation, got: " + violations,
          violations.stream().anyMatch(v -> v instanceof DiskWriteViolation));
    } finally {
      StrictMode.setThreadPolicy(previous);
    }
  }
}
