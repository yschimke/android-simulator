package ee.schimke.composeai.simulator.service

/**
 * Where a PR build opens: a deep link into the app, such as `cadence://screen/settings`, that the
 * server opens as soon as the session is live ([SimulatorSessions]). It is opened as an
 * `ACTION_VIEW` intent limited to the app's own package, so a link can only reach a screen the app
 * itself exports a deep link for: never another app, a browser or a system screen.
 */
object SimulatorStartLink {
  const val MAX_LENGTH = 2_000

  /** Schemes that name a way of launching rather than a place in the app. */
  private val REFUSED_SCHEMES =
    setOf("intent", "android-app", "javascript", "file", "content", "data")

  private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")

  /** [raw] as a start link, or why it is not one. Blank is no link. */
  fun parse(raw: String?): Result<String?> {
    val link = raw?.trim().orEmpty()
    if (link.isEmpty()) return Result.success(null)
    if (link.length > MAX_LENGTH) {
      return Result.failure(
        IllegalArgumentException("a start link is at most $MAX_LENGTH characters"),
      )
    }
    if (link.any { it.isWhitespace() || it.isISOControl() }) {
      return Result.failure(
        IllegalArgumentException("a start link has no spaces or control characters"),
      )
    }
    val scheme =
      SCHEME.find(link)?.groupValues?.get(1)?.lowercase()
        ?: return Result.failure(
          IllegalArgumentException(
            "a start link is a URI with a scheme, such as myapp://screen/home",
          ),
        )
    if (scheme in REFUSED_SCHEMES) {
      return Result.failure(IllegalArgumentException("a start link cannot use the $scheme: scheme"))
    }
    return Result.success(link)
  }
}
