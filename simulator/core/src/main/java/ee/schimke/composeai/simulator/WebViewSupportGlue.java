package ee.schimke.composeai.simulator;

import android.webkit.WebSettings;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

/**
 * The WebView's support library glue, as a WebView APK's {@code SupportLibReflectionUtil} hands it
 * to androidx.webkit: the features it reports ({@code WebViewFeature.isFeatureSupported}) and the
 * calls behind them, which arrive as boundary interface methods on these {@link InvocationHandler}s.
 *
 * <p>Only {@link WebSettings} features the framework's own settings carry are reported, each call
 * going to the framework method of the same name: on API 33+ androidx.webkit reports {@code
 * ALGORITHMIC_DARKENING} supported because the framework has it, but sets it only through the glue,
 * so without one {@code WebSettingsCompat.setAlgorithmicDarkeningAllowed} threw. K-9 Mail's message
 * view crashed on it, as would every app that themes its WebView so.
 */
public final class WebViewSupportGlue {

  /** The features reported, by androidx.webkit's internal names. */
  static final List<String> FEATURES =
      List.of(
          "ALGORITHMIC_DARKENING",
          "FORCE_DARK",
          "OFF_SCREEN_PRERASTER",
          "SAFE_BROWSING_ENABLE",
          "DISABLED_ACTION_MODE_MENU_ITEMS");

  private WebViewSupportGlue() {}

  /** {@code WebViewProviderFactoryBoundaryInterface}. */
  public static InvocationHandler factory() {
    InvocationHandler converter =
        (proxy, method, args) ->
            switch (method.getName()) {
              case "convertSettings" -> settings((WebSettings) args[0]);
              default -> common(proxy, method, args);
            };
    return (proxy, method, args) ->
        switch (method.getName()) {
          case "getSupportedFeatures" -> FEATURES.toArray(new String[0]);
          case "getWebkitToCompatConverter" -> converter;
          default -> common(proxy, method, args);
        };
  }

  /** {@code WebSettingsBoundaryInterface} for [settings]: each call, the framework's own. */
  static InvocationHandler settings(WebSettings settings) {
    return (proxy, method, args) -> {
      Method own;
      try {
        own = settings.getClass().getMethod(method.getName(), method.getParameterTypes());
      } catch (NoSuchMethodException e) {
        return common(proxy, method, args);
      }
      try {
        return own.invoke(settings, args);
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
    };
  }

  private static Object common(Object proxy, Method method, Object[] args) {
    switch (method.getName()) {
      case "hashCode":
        return System.identityHashCode(proxy);
      case "equals":
        return proxy == args[0];
      case "toString":
        return "SimulatorWebViewSupportGlue";
      default:
        Class<?> type = method.getReturnType();
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return null;
    }
  }
}
