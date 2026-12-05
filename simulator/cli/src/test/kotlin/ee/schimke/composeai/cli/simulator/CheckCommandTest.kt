package ee.schimke.composeai.cli.simulator

import kotlin.test.Test
import kotlin.test.assertEquals

class CheckCommandTest {
  private val own = setOf("--out", "--only", "--junit", "--max-labels")

  @Test
  fun checksOwnOptionsAndTheirValuesAreNeverTheApkOrALaunchOption() {
    val args =
      listOf(
        "--only",
        "firstFrame",
        "--out=results",
        "--max-labels",
        "3",
        "app.apk",
        "--state",
        "pool.yaml",
        "--junit",
        "x.xml",
      )
    val rest = CheckCommand.withoutOptions(args, own)
    assertEquals(listOf("app.apk", "--state", "pool.yaml"), rest)
    assertEquals("app.apk", firstSimulatorPositional(rest))
  }

  @Test
  fun localizationIsOptInUnlessLocalesOrOnlyLocalizationIsGiven() {
    assertEquals(emptyList(), CheckCommand.resolveLocales(null, null))
    assertEquals(emptyList(), CheckCommand.resolveLocales(null, setOf("firstFrame")))
    assertEquals(
      ee.schimke.composeai.simulator.testing.CommonChecks.DEFAULT_LOCALES,
      CheckCommand.resolveLocales(null, setOf("localization")),
    )
    assertEquals(
      listOf("en-XA", "de-DE"),
      CheckCommand.resolveLocales("en-XA, de-DE", null),
    )
  }
}
