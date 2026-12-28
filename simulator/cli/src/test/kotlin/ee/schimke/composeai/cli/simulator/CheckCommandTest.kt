package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val CheckCommandTest by testSuite {
  testFixture { CheckCommandFixture() } asContextForEach
    {
      test("checks own options and their values are never the apk or a launch option") {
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

      test("localization is opt in unless locales or only localization is given") {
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
}

private class CheckCommandFixture {
  val own = setOf("--out", "--only", "--junit", "--max-labels")
}
