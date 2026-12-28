package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals

val Utf8StdioTest by testSuite {
  test("writes UTF-8 whatever the platform encoding") {
    val bytes = ByteArrayOutputStream()
    val out = Utf8Stdio.printStream(bytes)
    // Chucker's time (U+202F before PM) and HttpLoggingInterceptor's redaction (U+2588).
    out.println("""{"text":"3:06 PM","log":"Authorization: ██"}""")
    assertEquals(
      """{"text":"3:06${" "}PM","log":"Authorization: ██"}""" + System.lineSeparator(),
      bytes.toString(Charsets.UTF_8),
    )
  }
}
