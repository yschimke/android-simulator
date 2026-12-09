package ee.schimke.composeai.cli.simulator

/**
 * Where Robolectric downloads `android-all` from, when it downloads it itself.
 *
 * Left alone, Robolectric 4.18 tries Maven Central and, when that fails, Google's mirror of it.
 * [ENV] (or Robolectric's own `-Drobolectric.dependency.repo.url` on the CLI's JVM) picks one
 * repository instead: `google` for the mirror, `central` for Maven Central alone, or any Maven
 * repository's URL. Robolectric then uses only that one, with no fallback.
 */
internal object RobolectricRepository {
  const val ENV: String = "ANDROID_SIMULATOR_MAVEN_REPO"
  const val URL_PROPERTY: String = "robolectric.dependency.repo.url"
  const val GOOGLE_MIRROR: String = "https://maven-central.storage-download.googleapis.com/maven2"
  const val MAVEN_CENTRAL: String = "https://repo1.maven.org/maven2"

  /** Robolectric's properties naming the chosen repository, or none to keep its default. */
  fun properties(
    env: (String) -> String? = System::getenv,
    property: (String) -> String? = System::getProperty,
  ): Map<String, String> {
    val chosen =
      env(ENV)?.trim()?.takeIf { it.isNotEmpty() }
        ?: property(URL_PROPERTY)?.trim()?.takeIf { it.isNotEmpty() }
        ?: return emptyMap()
    val url =
      when (chosen.lowercase()) {
        "google",
        "mirror" -> GOOGLE_MIRROR
        "central",
        "maven-central" -> MAVEN_CENTRAL
        else -> {
          require(
            chosen.startsWith("https://") ||
              chosen.startsWith("http://") ||
              chosen.startsWith("file:"),
          ) {
            "$ENV takes google, central or a repository URL, not '$chosen'"
          }
          chosen.trimEnd('/')
        }
      }
    return mapOf(URL_PROPERTY to url)
  }
}
