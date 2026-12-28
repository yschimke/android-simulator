package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertContains
import kotlin.test.assertFalse

val SimulatorIndexFiltersTest by testSuite {
  testFixture { SimulatorIndexFiltersFixture() } asContextForEach
    {
      test("each app carries what the filters match it by") {
        val page =
          simulatorIndexBody(viewer = "someone", apps = listOf(reader, face), signIn = null)
        assertContains(
          page,
          """data-search="lnreader lnreader a light novel reader lnreader/lnreader """ +
            """com.rajarsheechatterjee.lnreader" data-frameworks="react-native" data-devices="phone"""",
        )
        assertContains(page, """data-frameworks="watch-face" data-devices="watch"""")
        assertContains(page, SimulatorWebAssets.url("filters.js"))
      }

      test("the filter bar offers only the frameworks and form factors the apps have") {
        val page =
          simulatorIndexBody(viewer = "someone", apps = listOf(reader, face), signIn = null)
        assertContains(page, """<form id="sim-filters"""")
        assertContains(page, """data-value="react-native">React Native</button>""")
        assertContains(page, """data-value="watch-face">Watch face</button>""")
        assertContains(page, """data-value="phone">Phone</button>""")
        assertContains(page, """data-value="watch">Watch</button>""")
        assertFalse(page.contains("""data-value="flutter""""), "no app is a Flutter app")
        assertFalse(page.contains("""data-value="tv""""), "no app runs on a TV")
      }

      test("one app needs no filters") {
        val page = simulatorIndexBody(viewer = "someone", apps = listOf(reader), signIn = null)
        assertFalse(page.contains("sim-filters"))
      }
    }
}

private class SimulatorIndexFiltersFixture {
  val reader =
    SimulatorAppSummaryV1(
      appId = "lnreader",
      label = "LNReader",
      description = "A light novel reader",
      modes = listOf("phone"),
      packages = mapOf("phone" to "com.rajarsheechatterjee.LNReader"),
      embeddable = false,
      repository = "LNReader/lnreader",
      frameworks = listOf("react-native"),
    )

  val face =
    SimulatorAppSummaryV1(
      appId = "face",
      label = "Face",
      modes = listOf("watch"),
      packages = mapOf("watch" to "com.example.face"),
      embeddable = false,
      frameworks = listOf("watch-face"),
    )
}
