package ee.schimke.composeai.cli.simulator

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `--webview`: its modes, the property it sets, and that it is a flag a fixture may set. */
class WebViewModeTest {
  @Test
  fun `without the flag the simulator's default stands, for every launch kind`() {
    // Chromium's WebView wherever one is found: no property, whatever --browser says.
    assertEquals(emptyMap(), webViewProperties(null))
  }

  @Test
  fun `the flag reaches the simulator as its property`() {
    assertEquals(mapOf(WEBVIEW_PROPERTY to "none"), webViewProperties("none"))
    assertEquals(mapOf(WEBVIEW_PROPERTY to "chromium"), webViewProperties("chromium"))
    assertEquals("composeai.simulator.webview", WEBVIEW_PROPERTY)
  }

  @Test
  fun `chromium and none are the modes`() {
    assertEquals(listOf(WEBVIEW_CHROMIUM, WEBVIEW_NONE), WEBVIEW_MODES)
  }

  @Test
  fun `it takes a value and is documented, so a fixture's launch can set it`() {
    assertEquals("app.apk", firstSimulatorPositional(listOf("--webview", "none", "app.apk")))
    assertTrue("--webview <mode>" in AndroidSimulatorCommand.USAGE)
    assertEquals(
      listOf("app.apk", "--webview", "none"),
      StateFiles.withLaunchFlags(listOf("app.apk"), mapOf("--webview" to listOf("none"))),
    )
  }
}
