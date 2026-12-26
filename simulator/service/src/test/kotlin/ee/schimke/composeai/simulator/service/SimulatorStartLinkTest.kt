package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val SimulatorStartLinkTest by testSuite {
  test("accepts app deep links and app links, and blank is none") {
    assertEquals(
      "cadence://screen/settings",
      SimulatorStartLink.parse(" cadence://screen/settings ").getOrThrow(),
    )
    assertEquals(
      "https://example.com/a?b=1",
      SimulatorStartLink.parse("https://example.com/a?b=1").getOrThrow(),
    )
    assertNull(SimulatorStartLink.parse("").getOrThrow())
    assertNull(SimulatorStartLink.parse(null).getOrThrow())
  }

  test("refuses launch schemes, schemeless text, spaces and overlong links") {
    for (bad in
      listOf(
        "intent://x#Intent;component=a/b;end",
        "file:///data/x",
        "content://settings/system",
        "javascript:alert(1)",
        "settings",
        "/screen/settings",
        "cadence://screen/a b",
        "cadence://" + "x".repeat(SimulatorStartLink.MAX_LENGTH),
      )) {
      assertTrue(SimulatorStartLink.parse(bad).isFailure, bad)
    }
  }
}
