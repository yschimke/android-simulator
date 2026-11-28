package ee.schimke.composeai.cli.simulator.desktop

import java.awt.Dimension
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * How each desktop starts a screensaver, read from the arguments `open` gets ([parse]):
 * - **Windows** runs a `.scr` with `/s` (show it full screen), `/p <hwnd>` (draw a preview into the
 *   Screen Saver Settings dialog's little window), `/c` or `/c:<hwnd>` (its settings), or nothing
 *   (settings too). Either letter case, `-` for `/`, and `:` before the handle.
 * - **xscreensaver** runs a hack with `-window-id <id>` (or `-root`), or sets
 *   `$XSCREENSAVER_WINDOW`, and the hack draws into that window, which xscreensaver owns.
 *
 * Java cannot draw into a window another process made, so the two that need that are served another
 * way: the xscreensaver window gets still frames a second apart through ImageMagick's `display
 * -window` ([showOnWindow]); a Windows preview is not drawn (the dialog shows its own blank
 * monitor).
 */
internal object Screensaver {

  sealed interface Request {
    /** `/s`: the face full screen, closed by input. */
    data object Show : Request

    /** `/p <hwnd>`: a preview in that window. */
    data class Preview(val hwnd: String?) : Request

    /** `/c`: the settings. */
    data object Configure : Request

    /** xscreensaver's window: an X window id, or `root`. */
    data class XWindow(val id: String) : Request
  }

  /**
   * The screensaver request in [args], and the arguments left once it is taken out; null when there
   * is none. [env] for `$XSCREENSAVER_WINDOW`. [scr] when the launcher runs as a Windows `.scr`
   * (`$ANDROID_SIMULATOR_SCR`, which its wrapper sets), where `-s` is `/s` and no request at all
   * means the settings.
   */
  fun parse(
    args: List<String>,
    env: Map<String, String> = System.getenv(),
    scr: Boolean = false,
  ): Pair<Request, List<String>>? {
    for ((i, arg) in args.withIndex()) {
      val lower = arg.lowercase()
      // `/s`, `/p:123`; `-s` only as a `.scr`, where it cannot be one of the CLI's own flags.
      val windows =
        lower.length >= 2 &&
          (lower[0] == '/' || (scr && lower[0] == '-')) &&
          lower.getOrNull(2).let { it == null || it == ':' }
      if (windows) {
        val value = arg.substringAfter(':', "").ifEmpty { null }
        when (lower[1]) {
          's' -> return Request.Show to args.without(i, 1)
          'c' -> return Request.Configure to args.without(i, 1)
          'p' -> {
            val hwnd = value ?: args.getOrNull(i + 1)?.takeIf { it.all(Char::isDigit) }
            val taken = if (value == null && hwnd != null) 2 else 1
            return Request.Preview(hwnd) to args.without(i, taken)
          }
        }
      }
      when (arg) {
        "-window-id",
        "--window-id" ->
          args.getOrNull(i + 1)?.let {
            return Request.XWindow(it) to args.without(i, 2)
          }
        "-root",
        "--root" -> return Request.XWindow("root") to args.without(i, 1)
      }
    }
    env["XSCREENSAVER_WINDOW"]
      ?.takeIf { it.isNotBlank() }
      ?.let {
        return Request.XWindow(it.trim()) to args
      }
    return if (scr) Request.Configure to args else null
  }

  private fun List<String>.without(at: Int, count: Int): List<String> = take(at) + drop(at + count)

  /** `<w>x<h>` as a size; null when it is not one. */
  fun size(value: String): Dimension? {
    val (w, h) = value.lowercase().split('x').takeIf { it.size == 2 } ?: return null
    val width = w.trim().toIntOrNull()?.takeIf { it > 0 } ?: return null
    val height = h.trim().toIntOrNull()?.takeIf { it > 0 } ?: return null
    return Dimension(width, height)
  }

  /**
   * The size of X window [id] (`xwininfo`), or the screen's when that is not to be had: an
   * xscreensaver window covers the screen, but for its preview in the settings.
   */
  fun xWindowSize(id: String): Dimension? {
    val info =
      runTool(listOf("xwininfo") + if (id == "root") listOf("-root") else listOf("-id", id))
    if (info != null) {
      val w = Regex("""Width:\s+(\d+)""").find(info)?.groupValues?.get(1)?.toIntOrNull()
      val h = Regex("""Height:\s+(\d+)""").find(info)?.groupValues?.get(1)?.toIntOrNull()
      if (w != null && h != null && w > 0 && h > 0) return Dimension(w, h)
    }
    return runCatching { java.awt.Toolkit.getDefaultToolkit().screenSize }.getOrNull()
  }

  /**
   * Puts [png] on X window [id] with ImageMagick's `display -window`, which makes it the window's
   * background: how a program that cannot draw into another's window shows a picture in it.
   */
  fun showOnWindow(id: String): (File) -> Unit {
    var reported = false
    return { png ->
      // `display -window` exits 1 when it has drawn, and says nothing: what it says is the error.
      val out = runTool(listOf("display", "-window", id, png.path), anyExit = true)
      if (out == null || out.isNotBlank()) {
        val message =
          "ImageMagick's `display` could not draw on window $id" +
            (out?.trim()?.lineSequence()?.firstOrNull()?.let { ": $it" } ?: " (is it installed?)")
        // Once: the next still a second later would say the same.
        if (!reported) {
          reported = true
          throw IllegalStateException(message)
        }
      }
    }
  }

  private fun runTool(command: List<String>, anyExit: Boolean = false): String? = runCatching {
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    val text = process.inputStream.bufferedReader().readText()
    if (!process.waitFor(10, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      return null
    }
    if (anyExit || process.exitValue() == 0) text else null
  }
    .getOrNull()
}
