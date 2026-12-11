package ee.schimke.composeai.cli.simulator

import java.io.BufferedOutputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets

/**
 * The CLI's stdout and stderr in UTF-8, whatever the locale says.
 *
 * The simulator JVM writes its control channel and log in UTF-8, and the CLI passes each line on
 * with `println`. Java encodes `System.out` and `System.err` in the platform's encoding, which is
 * ASCII when no locale is set (a container, a CI runner, a service's child with a trimmed
 * environment), so every other character became `?`: Chucker's times (`3:06 PM` has a U+202F),
 * `HttpLoggingInterceptor`'s redacted `██`, any non-English text in `hierarchy`. JSON is UTF-8 (RFC
 * 8259), and the session daemon, the MCP server and the Python client all read these streams as
 * UTF-8.
 */
internal object Utf8Stdio {
  fun install() {
    System.setOut(printStream(FileOutputStream(FileDescriptor.out)))
    System.setErr(printStream(FileOutputStream(FileDescriptor.err)))
  }

  /** As the JVM's own: buffered, and flushed at each line. */
  fun printStream(out: OutputStream): PrintStream =
    PrintStream(BufferedOutputStream(out, 8192), true, StandardCharsets.UTF_8)
}
