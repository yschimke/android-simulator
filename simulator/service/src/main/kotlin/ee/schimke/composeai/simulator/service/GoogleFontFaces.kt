package ee.schimke.composeai.simulator.service

import java.io.File
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Where a player gets the Google Fonts a device named (`google:<Family>`): the host's cache
 * ([GoogleFontFaces]), or, from `sim-web`, the runner that keeps it ([RemoteSimulatorRuntime]).
 */
interface GoogleFontSource {
  /** [family]'s faces as rc-players' `fonts.json`, or null where there are none. */
  fun manifest(family: String): String?

  /** The bytes of [family]'s face [name], or null for a file that is not one of its faces. */
  fun file(family: String, name: String): ByteArray?
}

/**
 * The Google Fonts a host's cache ([SimulatorServiceConfig.fontsDir]) keeps, by family, for a
 * player that meets a `google:<Family>` it does not have: the device names such text rather than
 * sending the file, as the app got it from this cache. A family's faces are the files its apps were
 * handed — what Play services' fonts provider answered (`play/<family>-<weight>[i].ttf`) and what
 * `google_fonts` fetched by hash (`gstatic/<sha256>.ttf`, named by `<sha256>.name`).
 *
 * Read-only: what is not in the cache is not fetched here, as an app's own request already fetched
 * every face its text was drawn in.
 */
internal class GoogleFontFaces(private val dir: File) : GoogleFontSource {
  /** One face: its file under the family's path, weight and slant, and where it is kept. */
  data class Face(val name: String, val weight: Int, val italic: Boolean, val file: File)

  /** [family]'s faces (any case), or none for a name no Google family could have. */
  fun faces(family: String): List<Face> {
    val key = family.trim().lowercase()
    if (!FAMILY.matches(key)) return emptyList()
    val prefix = key.replace(' ', '-')
    val play =
      File(dir, "play").listFiles().orEmpty().mapNotNull { file ->
        val match = PLAY.matchEntire(file.name) ?: return@mapNotNull null
        if (match.groupValues[1] != prefix) return@mapNotNull null
        val weight = match.groupValues[2].toIntOrNull()?.takeIf { it in 1..1000 }
        weight?.let { Face(file.name, it, match.groupValues[3] == "i", file) }
      }
    val gstatic =
      File(dir, "gstatic")
        .listFiles { _, name -> name.endsWith(".name") }
        .orEmpty()
        .mapNotNull {
          val sha256 = it.name.removeSuffix(".name")
          val font = File(dir, "gstatic/$sha256.ttf")
          val name = runCatching { it.readText().trim() }.getOrNull()
          val match = name?.let(NAME::matchEntire)
          if (!SHA256.matches(sha256) || match == null || !font.isFile) return@mapNotNull null
          if (match.groupValues[1].lowercase() != key) return@mapNotNull null
          val variant = match.groupValues[2]
          val italic = variant.endsWith("italic")
          val weight = variant.removeSuffix("italic").toIntOrNull() ?: 400
          Face("$sha256.ttf", weight, italic, font)
        }
    return (play + gstatic).filter { it.file.isFile }.sortedBy { it.name }
  }

  /**
   * [family]'s faces as rc-players' `fonts.json`, the family under the name it was asked by, or
   * null where the cache has none.
   */
  override fun manifest(family: String): String? {
    val faces = faces(family).takeIf { it.isNotEmpty() } ?: return null
    return buildJsonObject {
      put("version", 1)
      putJsonArray("families") {
        addJsonObject {
          put("name", family.trim().lowercase())
          put("role", "named")
          putJsonArray("fonts") {
            for (face in faces) {
              addJsonObject {
                put("file", face.name)
                put("weight", face.weight)
                if (face.italic) put("style", "italic")
              }
            }
          }
        }
      }
    }
      .toString()
  }

  override fun file(family: String, name: String): ByteArray? =
    faces(family)
      .firstOrNull { it.name == name }
      ?.file
      ?.let { runCatching { it.readBytes() }.getOrNull() }

  private companion object {
    val FAMILY = Regex("[a-z0-9][a-z0-9 -]{0,63}")
    val PLAY = Regex("(.+)-([0-9]{1,4})(i?)\\.ttf")
    val SHA256 = Regex("[0-9a-f]{64}")
    val NAME = Regex("([A-Za-z0-9][A-Za-z0-9 -]{0,63})_(regular|italic|[1-9]00(?:italic)?)")
  }
}
