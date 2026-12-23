package ee.schimke.composeai.simulator.controls.previews

import ee.schimke.composeai.simulator.BuiltInControlPanels
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import ee.schimke.composeai.simulator.controls.player.heightDp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every panel's spec writes a whole document: no control dropped, ids unique. */
class PanelPreviewsTest {
  private val all = BuiltInControlPanels.ALL + PLUGIN_PANELS

  @Test
  fun everyControlOfEveryPanelReachesItsDocument() {
    for (spec in all) {
      val panel = builtIn(spec, emptyMap())
      val controls = ControlPanelDocument.controls(panel)
      assertEquals(
        spec.controls.map { it.key() },
        controls.map { it.key },
        "${spec.id}: a control its document cannot draw",
      )
      assertTrue(ControlPanelDocument.capture(panel).isNotEmpty(), spec.id)
    }
  }

  @Test
  fun panelIdsAreUnique() {
    assertEquals(all.size, all.map { it.id }.toSet().size, all.map { it.id }.toString())
  }

  @Test
  fun previewHeightsFitTheirPanels() {
    // The previews' fixed heights: a panel that gains a control needs its preview taller.
    val expected =
      mapOf(
        "fused-location" to 7,
        "gms-auth" to 14,
        "widgets" to 12,
        "wear-complications" to 3,
        "wear-watchface" to 7,
        "wear-widgets" to 5,
        "play-billing" to 6,
        "gms-pay" to 8,
        "gms-ads" to 8,
        "gms-cast" to 9,
        "gms-home" to 7,
        "gms-nearby" to 9,
        "gms-scanner" to 8,
        "mlkit-genai" to 7,
        "gms-maps" to 8,
        "play-core" to 12,
        "health-connect" to 6,
        "firebase" to 10,
        "gms-blockstore" to 4,
        "gms-restore-credential" to 4,
        "play-install-referrer" to 6,
        "glasses" to 20,
        "xr" to 10,
        "car" to 11,
        "whs" to 13,
        "location" to 7,
        "tv-remote" to 9,
      )
    for (spec in all) {
      assertEquals(
        expected[spec.id],
        spec.controls.size,
        "${spec.id}: update its @Preview heightDp to ${heightDp(spec.controls.size)}",
      )
    }
  }
}
