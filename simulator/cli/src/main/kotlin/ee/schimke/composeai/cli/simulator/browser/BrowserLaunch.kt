package ee.schimke.composeai.cli.simulator.browser

import ee.schimke.composeai.chromium.ChromiumFinder
import ee.schimke.composeai.cli.simulator.SimulatorSupervisor
import ee.schimke.composeai.cli.simulator.desktop.DeviceLink
import java.util.concurrent.CompletableFuture
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Wiring `--browser host` into a launch: the broker, its device link and its event tap. */
internal object BrowserLaunch {

  private const val ASK_TIMEOUT_MS = 30_000L
  private const val HANDOFF_MARKER = "\"event\":\"handoff\""

  /**
   * The broker for a launch: its browser is the host's Chromium ([ChromiumFinder]), headless when
   * [headless]; its events go to [emit].
   */
  fun broker(
    headless: Boolean,
    device: DeviceLink,
    emit: (JsonObject) -> Unit,
    log: (String) -> Unit,
  ): BrowserBroker =
    BrowserBroker(
      device = device,
      emit = emit,
      browser = { listener ->
        val binary =
          ChromiumFinder.find(headless)
            ?: throw IllegalStateException(
              "no Chromium, Chrome or Edge found: install one, or set ${ChromiumFinder.BINARY_ENV}",
            )
        CdpBrowser.start(binary, headless, listener)
      },
      log = log,
    )

  /**
   * Sends commands to [supervisor]'s simulator in order with the agent's (on its command worker),
   * as a client of the channel whose replies stay here.
   */
  fun link(supervisor: () -> SimulatorSupervisor): DeviceLink = DeviceLink { command ->
    val future = CompletableFuture<JsonObject>()
    val target = supervisor()
    target.execute {
      target.ask(command, ASK_TIMEOUT_MS).fold(future::complete, future::completeExceptionally)
    }
    future
  }

  /** [emit], with each `handoff` event also offered to [broker]. */
  fun tap(emit: (String) -> Unit, broker: () -> BrowserBroker?): (String) -> Unit = { line ->
    emit(line)
    if (line.contains(HANDOFF_MARKER)) {
      runCatching { Json.parseToJsonElement(line) as? JsonObject }
        .getOrNull()
        ?.let { broker()?.onEvent(it) }
    }
  }
}
