package org.chromium.support_lib_glue;

import ee.schimke.composeai.simulator.WebViewSupportGlue;
import java.lang.reflect.InvocationHandler;

/**
 * Where androidx.webkit looks for a WebView APK's support library glue, in the WebView's class
 * loader ({@code WebViewGlueCommunicator}): the simulator's, {@link WebViewSupportGlue}.
 */
public final class SupportLibReflectionUtil {

  private SupportLibReflectionUtil() {}

  public static InvocationHandler createWebViewProviderFactory() {
    return WebViewSupportGlue.factory();
  }
}
