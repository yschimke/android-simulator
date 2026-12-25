package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;

/** Launcher resolution per {@link FormFactor} in {@link ApkAppLoader#firstActivity}. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class FormFactorLaunchTest {

  private Application app;
  private ShadowPackageManager shadowPm;
  private String previousFormFactor;

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    shadowPm = Shadow.extract(app.getPackageManager());
    previousFormFactor = System.getProperty(FormFactor.PROPERTY);
  }

  @AfterEach
  public void tearDown() {
    if (previousFormFactor == null) System.clearProperty(FormFactor.PROPERTY);
    else System.setProperty(FormFactor.PROPERTY, previousFormFactor);
  }

  private void registerActivity(String className, String... categories) {
    ComponentName component = new ComponentName(app.getPackageName(), className);
    ActivityInfo info = new ActivityInfo();
    info.packageName = component.getPackageName();
    info.name = component.getClassName();
    info.applicationInfo = app.getApplicationInfo();
    info.exported = true;
    info.enabled = true;
    shadowPm.addOrUpdateActivity(info);
    IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
    for (String category : categories) filter.addCategory(category);
    shadowPm.addIntentFilterForActivity(component, filter);
  }

  @Test
  public void tvLaunchPrefersLeanbackLauncherOverPhoneLauncher() {
    registerActivity("com.example.PhoneActivity", Intent.CATEGORY_LAUNCHER);
    registerActivity("com.example.TvActivity", Intent.CATEGORY_LEANBACK_LAUNCHER);

    System.setProperty(FormFactor.PROPERTY, "phone");
    assertEquals("com.example.PhoneActivity", ApkAppLoader.firstActivity(app).name);

    System.setProperty(FormFactor.PROPERTY, "tv");
    assertEquals("com.example.TvActivity", ApkAppLoader.firstActivity(app).name);
  }

  @Test
  public void tvLaunchStartsLeanbackOnlyActivity() {
    registerActivity("com.example.TvOnlyActivity", Intent.CATEGORY_LEANBACK_LAUNCHER);

    System.setProperty(FormFactor.PROPERTY, "tv");
    assertEquals("com.example.TvOnlyActivity", ApkAppLoader.firstActivity(app).name);
  }

  @Test
  public void tvLaunchFallsBackToStandardLauncherWhenNoLeanbackActivityExists() {
    registerActivity("com.example.MainActivity", Intent.CATEGORY_LAUNCHER);

    System.setProperty(FormFactor.PROPERTY, "tv");
    assertEquals("com.example.MainActivity", ApkAppLoader.firstActivity(app).name);
  }

  @Test
  public void questLaunchPrefersOculusVrCategoryOverPhoneLauncher() {
    registerActivity("com.example.PhoneActivity", Intent.CATEGORY_LAUNCHER);
    registerActivity("com.example.QuestActivity", "com.oculus.intent.category.VR");

    System.setProperty(FormFactor.PROPERTY, "phone");
    assertEquals("com.example.PhoneActivity", ApkAppLoader.firstActivity(app).name);

    System.setProperty(FormFactor.PROPERTY, "quest");
    assertEquals("com.example.QuestActivity", ApkAppLoader.firstActivity(app).name);
  }

  @Test
  public void questLaunchStartsVrOnlyActivity() {
    registerActivity("com.example.QuestOnlyActivity", "com.oculus.intent.category.VR");

    System.setProperty(FormFactor.PROPERTY, "quest");
    assertEquals("com.example.QuestOnlyActivity", ApkAppLoader.firstActivity(app).name);
  }
}
