package ee.schimke.composeai.simulator.launch

/**
 * Where `android-all` is downloaded from.
 *
 * The CLI and the simulator service download it themselves ([AndroidAllProvision]): from Google's
 * mirror of Maven Central, then Maven Central, retrying a 429. When that cannot, Robolectric
 * downloads it, trying Maven Central and, when that fails, the mirror. [ENV] (or Robolectric's own
 * `-Drobolectric.dependency.repo.url` on the CLI's JVM) picks one repository instead: `google` for
 * the mirror, `central` for Maven Central alone, or any Maven repository's URL. Both then use only
 * that one.
 */
public object RobolectricRepository {
  public const val ENV: String = "ANDROID_SIMULATOR_MAVEN_REPO"
  public const val URL_PROPERTY: String = "robolectric.dependency.repo.url"
  public const val GOOGLE_MIRROR: String =
    "https://maven-central.storage-download.googleapis.com/maven2"
  public const val MAVEN_CENTRAL: String = "https://repo1.maven.org/maven2"

  /** The repositories the CLI downloads `android-all` from, in order: the chosen one, else both. */
  public fun repositories(
    env: (String) -> String? = System::getenv,
    property: (String) -> String? = System::getProperty,
  ): List<String> =
    properties(env, property)[URL_PROPERTY]?.let(::listOf) ?: listOf(GOOGLE_MIRROR, MAVEN_CENTRAL)

  /** Robolectric's properties naming the chosen repository, or none to keep its default. */
  public fun properties(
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
