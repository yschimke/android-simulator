package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.webkit.WebSettings;
import android.webkit.WebView;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowWebView;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/**
 * The WebView's support library glue ({@link WebViewSupportGlue}), reached as androidx.webkit
 * reaches it: from the WebView's class loader, through proxies of its boundary interfaces.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowWebView.class)
public class WebViewSupportGlueTest {

  /** androidx.webkit's {@code WebViewProviderFactoryBoundaryInterface}, the methods used here. */
  public interface Factory {
    String[] getSupportedFeatures();

    InvocationHandler getWebkitToCompatConverter();
  }

  /** {@code WebkitToCompatConverterBoundaryInterface}. */
  public interface Converter {
    InvocationHandler convertSettings(WebSettings settings);
  }

  /** {@code WebSettingsBoundaryInterface}. */
  public interface Settings {
    void setAlgorithmicDarkeningAllowed(boolean allow);

    boolean isAlgorithmicDarkeningAllowed();

    void setForceDark(int forceDark);

    int getForceDark();
  }

  private static <T> T cast(Class<T> type, InvocationHandler handler) {
    return type.cast(
        Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
  }

  @Test
  public void androidxWebkitSetsAlgorithmicDarkeningThroughTheGlue() throws Exception {
    WebViews.installFactory();
    InvocationHandler made =
        (InvocationHandler)
            Class.forName(
                    "org.chromium.support_lib_glue.SupportLibReflectionUtil",
                    false,
                    WebView.getWebViewClassLoader())
                .getDeclaredMethod("createWebViewProviderFactory")
                .invoke(null);
    Factory factory = cast(Factory.class, made);
    assertTrue(
        java.util.Arrays.asList(factory.getSupportedFeatures()).contains("ALGORITHMIC_DARKENING"));

    WebSettings settings = new SimulatorWebSettings(null);
    Converter converter = cast(Converter.class, factory.getWebkitToCompatConverter());
    Settings compat = cast(Settings.class, converter.convertSettings(settings));

    assertFalse(compat.isAlgorithmicDarkeningAllowed());
    compat.setAlgorithmicDarkeningAllowed(true);
    assertTrue(settings.isAlgorithmicDarkeningAllowed());
    assertTrue(compat.isAlgorithmicDarkeningAllowed());
    compat.setForceDark(WebSettings.FORCE_DARK_ON);
    assertArrayEquals(
        new int[] {WebSettings.FORCE_DARK_ON}, new int[] {settings.getForceDark()});
  }
}
