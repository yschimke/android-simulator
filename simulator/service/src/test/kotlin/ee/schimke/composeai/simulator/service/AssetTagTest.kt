package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The validators the players' files carry, so a later visit revalidates rather than refetches. */
val AssetTagTest by testSuite {
  test("a tag is a stable quoted hash of the bytes") {
    val tag = assetTag("skiko".encodeToByteArray())
    assertEquals(tag, assetTag("skiko".encodeToByteArray()))
    assertNotEquals(tag, assetTag("skikO".encodeToByteArray()))
    assertTrue(tag.startsWith("\"") && tag.endsWith("\"") && tag.length == 34, tag)
  }

  test("if none match accepts the tag as an edge weakened it") {
    val tag = assetTag("rcPlayer".encodeToByteArray())
    assertTrue(ifNoneMatchHits(tag, tag))
    assertTrue(ifNoneMatchHits("W/$tag", tag))
    assertTrue(ifNoneMatchHits("\"other\", W/$tag", tag))
    assertTrue(ifNoneMatchHits("*", tag))
    assertFalse(ifNoneMatchHits(null, tag))
    assertFalse(ifNoneMatchHits("\"other\"", tag))
  }
}
