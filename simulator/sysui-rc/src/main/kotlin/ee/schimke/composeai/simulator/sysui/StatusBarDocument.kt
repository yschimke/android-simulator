@file:OptIn(ExperimentalRcCreationApi::class)

package ee.schimke.composeai.simulator.sysui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.common.RcProfiles
import ee.schimke.composeai.rccreation.compose.capture.Profile
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rccreation.compose.capture.RemoteDensity
import ee.schimke.composeai.rccreation.compose.capture.RemoteDensityBehavior
import ee.schimke.composeai.rccreation.compose.capture.captureCommonRemoteDocument
import ee.schimke.composeai.rccreation.compose.layout.RemoteAlignment
import ee.schimke.composeai.rccreation.compose.layout.RemoteArrangement
import ee.schimke.composeai.rccreation.compose.layout.RemoteBox
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteRow
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.alpha
import ee.schimke.composeai.rccreation.compose.modifier.background
import ee.schimke.composeai.rccreation.compose.modifier.border
import ee.schimke.composeai.rccreation.compose.modifier.clip
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxHeight
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxWidth
import ee.schimke.composeai.rccreation.compose.modifier.height
import ee.schimke.composeai.rccreation.compose.modifier.padding
import ee.schimke.composeai.rccreation.compose.modifier.size
import ee.schimke.composeai.rccreation.compose.modifier.width
import ee.schimke.composeai.rccreation.compose.shapes.RemoteRoundedCornerShape
import ee.schimke.composeai.rccreation.compose.state.RemoteBoolean
import ee.schimke.composeai.rccreation.compose.state.RemoteColor
import ee.schimke.composeai.rccreation.compose.state.RemoteFloat
import ee.schimke.composeai.rccreation.compose.state.RemoteString
import ee.schimke.composeai.rccreation.compose.state.rdp
import ee.schimke.composeai.rccreation.compose.state.rf
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rccreation.compose.state.rsp
import ee.schimke.composeai.rccreation.compose.state.selectIfGt
import ee.schimke.composeai.rccreation.compose.text.RemoteFontWeight
import kotlinx.coroutines.runBlocking

/**
 * The phone's status bar as one Remote Compose document, drawn by the host rather than by a
 * `PhoneSystemUi` window in the sandbox of the app on screen (`SIMULATOR_SYSUI_WORLD.md`, phase 2).
 *
 * The document is written once and holds no state: the host sets the named values below from the
 * device's world (its clock, battery, networks and notification list; [StatusBarValues]) and every
 * player draws them. What it draws is `PhoneSystemUi`'s bar: the clock and a mark per notification
 * on the left, airplane mode, the mobile signal, Wi-Fi, the battery's percent and its glyph on the
 * right, light icons or dark ones ([DARK]).
 */
object StatusBarDocument {
  /**
   * The bar's standard height, as `PhoneSystemUi.STATUS_BAR_DP`; a cutout's bar is taller, and the
   * document fills it, its row centred.
   */
  const val HEIGHT_DP = 24

  /** The width the document is written at; a player lays it out at its own. */
  const val WIDTH_DP = 412

  /** The most notifications marked; more show as the last mark. */
  const val MAX_MARKS = 4

  /** The named text: the time as the bar shows it (`9:30`, `21:30`). */
  const val TIME = "bar.time"

  /** The named float: the battery's level, 0 to 100. */
  const val BATTERY = "bar.battery"

  /** The named boolean: whether the battery is charging. */
  const val CHARGING = "bar.charging"

  /** The named boolean: whether Wi-Fi is connected. */
  const val WIFI = "bar.wifi"

  /** The named boolean: whether the mobile network is up. */
  const val CELLULAR = "bar.cellular"

  /** The named boolean: airplane mode. */
  const val AIRPLANE = "bar.airplane"

  /** The named float: how many notifications the bar marks. */
  const val NOTIFICATIONS = "bar.notifications"

  /** The named boolean: dark icons, for an app with a light status bar. */
  const val DARK = "bar.dark"

  private const val LIGHT_FG = 0xFFFFFFFF.toInt()
  private const val DARK_FG = 0xFF1F1F1F.toInt()
  private const val LOW = 0xFFE53935.toInt()
  private const val CHARGE = 0xFF43A047.toInt()

  private val PROFILE =
    Profile(profileFlags = RcProfiles.PROFILE_ANDROIDX or RcProfiles.PROFILE_EXPERIMENTAL)

  /** The document's bytes. */
  fun capture(): ByteArray = runBlocking {
    captureCommonRemoteDocument(
      RemoteCreationDisplayInfo(
        WIDTH_DP,
        HEIGHT_DP,
        160,
        densityBehavior = RemoteDensityBehavior.Dp,
      ),
      // Sizes in dp, which the player scales by the device's density. Text in sp is not: it is
      // sized from the player's font size (14sp at its density and font scale, the device's
      // accessibility text size), so the bar's text scales as the app's does.
      remoteDensity =
        RemoteDensity(1f.rf, RemoteDensity.Host.fontScale * RemoteDensity.Host.density),
      profile = PROFILE,
    ) {
      Bar()
    }
  }

  @Composable
  @RemoteComposable
  private fun Bar() {
    val time = remember { RemoteString.createNamedRemoteString(TIME, "") }
    val battery = remember { RemoteFloat.createNamedRemoteFloat(BATTERY, 100f) }
    val charging = remember { RemoteBoolean.createNamedRemoteBoolean(CHARGING, false) }
    val wifi = remember { RemoteBoolean.createNamedRemoteBoolean(WIFI, false) }
    val cellular = remember { RemoteBoolean.createNamedRemoteBoolean(CELLULAR, false) }
    val airplane = remember { RemoteBoolean.createNamedRemoteBoolean(AIRPLANE, false) }
    val notifications = remember { RemoteFloat.createNamedRemoteFloat(NOTIFICATIONS, 0f) }
    val dark = remember { RemoteBoolean.createNamedRemoteBoolean(DARK, false) }
    val fg = dark.select(DARK_FG, LIGHT_FG)

    RemoteRow(
      modifier = RemoteModifier.fillMaxWidth().fillMaxHeight().padding(horizontal = 16.rdp),
      horizontalArrangement = RemoteArrangement.SpaceBetween,
      verticalAlignment = RemoteAlignment.CenterVertically,
    ) {
      RemoteRow(verticalAlignment = RemoteAlignment.CenterVertically) {
        RemoteText(time, color = fg, fontSize = 14.rsp, fontWeight = RemoteFontWeight(500))
        for (i in 0 until MAX_MARKS) {
          RemoteBox(modifier = RemoteModifier.width(6.rdp))
          RemoteBox(
            modifier =
              RemoteModifier.size(8.rdp)
                .alpha(shownIf(notifications, i))
                .clip(RemoteRoundedCornerShape(4.rdp))
                .background(fg),
          )
        }
      }
      RemoteRow(verticalAlignment = RemoteAlignment.CenterVertically) {
        RemoteText(
          "✈".rs,
          modifier = RemoteModifier.alpha(on(airplane)),
          color = fg,
          fontSize = 12.rsp,
        )
        RemoteBox(modifier = RemoteModifier.width(4.rdp))
        Bars(fg, on(cellular.and(airplane.not())), listOf(4, 6, 8, 10))
        RemoteBox(modifier = RemoteModifier.width(4.rdp))
        Bars(fg, on(wifi), listOf(5, 8, 11))
        RemoteBox(modifier = RemoteModifier.width(6.rdp))
        RemoteText(
          battery.toRemoteInt().toRemoteString() + "%",
          color = fg,
          fontSize = 12.rsp,
        )
        RemoteBox(modifier = RemoteModifier.width(4.rdp))
        val fill =
          charging.select(
            RemoteColor(CHARGE),
            battery.isLessThanOrEqualTo(15f.rf).select(RemoteColor(LOW), fg),
          )
        RemoteBox(
          modifier =
            RemoteModifier.size(20.rdp, 10.rdp)
              .border(1.rdp, fg, RemoteRoundedCornerShape(2.rdp))
              .padding(2.rdp),
        ) {
          RemoteBox(
            modifier =
              RemoteModifier.fillMaxWidth(battery / 100f).fillMaxHeight(1f).background(fill),
          )
        }
      }
    }
  }

  /** Ascending bars, as a signal or Wi-Fi glyph, each [heights] dp tall, at [alpha]. */
  @Composable
  @RemoteComposable
  private fun Bars(color: RemoteColor, alpha: RemoteFloat, heights: List<Int>) {
    RemoteRow(
      modifier = RemoteModifier.height(12.rdp).alpha(alpha),
      verticalAlignment = RemoteAlignment.Bottom,
    ) {
      heights.forEachIndexed { i, h ->
        if (i > 0) RemoteBox(modifier = RemoteModifier.width(1.rdp))
        RemoteBox(modifier = RemoteModifier.size(3.rdp, h.rdp).background(color))
      }
    }
  }

  private fun on(flag: RemoteBoolean): RemoteFloat = flag.select(1f.rf, 0f.rf)

  private fun shownIf(count: RemoteFloat, index: Int): RemoteFloat =
    selectIfGt(count, (index + 0.5f).rf, 1f.rf, 0f.rf)
}
