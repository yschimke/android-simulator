package ee.schimke.composeai.cli.simulator

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class CrawlCommandTest {
  @Test
  fun theSummaryLineSaysWhatWasFoundAndWhatItCost() {
    val summary = buildJsonObject {
      put("screens", 10)
      put("edgesToAnotherScreen", 37)
      put("errors", 1)
      put("actions", 75)
      put("restarts", 29)
      put("seconds", 439.487)
      put("secondsPerAction", 5.8598)
    }
    assertEquals(
      "10 screens, 37 links, 1 errors; 75 actions and 29 restarts in 439.5 s (5.9 s an action)",
      CrawlCommand.summaryLine(summary),
    )
  }

  @Test
  fun crawlsOwnOptionsAreNotLaunchOptionsAndTheUsageNamesEachOfThem() {
    val args = listOf("--max-actions", "20", "app.apk", "--state", "pool.yaml", "--out=map")
    val rest = CheckCommand.withoutOptions(args, CrawlCommand.OWN_OPTIONS)
    assertEquals(listOf("app.apk", "--state", "pool.yaml"), rest)
    for (option in CrawlCommand.OWN_OPTIONS) assertTrue(option in CrawlCommand.USAGE, option)
  }

  @Test
  fun `the apksim backend keeps the bridge alive and takes only the bridge's launch options`() {
    assertEquals(
      listOf("--fresh", "--keep-alive", "--profile", "wear", "--window"),
      CrawlCommand.apksimArgs(listOf("--profile", "wear", "--window")),
    )
    val refused = runCatching {
      CrawlCommand.apksimArgs(listOf("--form-factor", "wear"))
    }
      .exceptionOrNull()
    assertTrue(refused?.message.orEmpty().contains("not --form-factor"), "$refused")
    assertTrue("--backend" in CrawlCommand.OWN_OPTIONS)
  }

  @Test
  fun `a crawl given no backend leaves it to the launch`() {
    assertEquals(emptyList(), CrawlCommand.backendArgs(null))
    assertEquals(listOf("--backend", "aglose"), CrawlCommand.backendArgs("aglose"))
  }

  @Test
  fun `the APK is found after a bridge transport option`() {
    assertEquals("app.apk", CrawlCommand.apkArgument(listOf("--transport", "cli", "app.apk")))
    assertEquals("app.apk", CrawlCommand.apkArgument(listOf("--profile", "wear", "app.apk")))
  }
}
