package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.HelperInstrumentations;
import java.util.Collections;
import java.util.Enumeration;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowDexFile;
import org.robolectric.util.ReflectionHelpers;

/**
 * {@code dalvik.system.DexFile}, whose list of classes ART reads out of the dex file and Robolectric
 * leaves null, so {@code entries()} threw. A helper's APK ({@link HelperInstrumentations}) answers
 * with the classes it was converted to, which is how {@code AndroidJUnitRunner} finds its tests;
 * any other file with none.
 */
@Implements(className = SimulatorShadowDexFile.DEX_FILE, isInAndroidSdk = false)
public class SimulatorShadowDexFile extends ShadowDexFile {

  public static final String DEX_FILE = "dalvik.system.DexFile";

  @RealObject private Object realDexFile;

  @Implementation
  protected Enumeration<String> entries() {
    String path = ReflectionHelpers.callInstanceMethod(realDexFile, "getName");
    return Collections.enumeration(HelperInstrumentations.classNames(path));
  }
}
