package ee.schimke.composeai.simulator.service

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import java.security.MessageDigest

/**
 * The pages' script and style, from the jar's `simulator-web/` resources: the viewer (`viewer.js`)
 * and its mouse, trackpad and touch (`gestures.js`), the page of who only watches (`watch.js`), and
 * on both, where others' input landed (`marks.js`) and the moving screen's decoder (`video.js`);
 * the index's favourites (`favourites.js`), quick filters (`filters.js`) and Shift (`start.js`);
 * and every page's style (`viewer.css`). Served from this origin, as the embed's CSP allows, each
 * under a URL carrying its content's hash, so a browser keeps it until a release changes it.
 */
internal object SimulatorWebAssets {
  class Asset(val bytes: ByteArray, val type: ContentType, val version: String)

  private val assets: Map<String, Asset> =
    listOf(
        "viewer.js" to ContentType.Application.JavaScript,
        "gestures.js" to ContentType.Application.JavaScript,
        "marks.js" to ContentType.Application.JavaScript,
        "video.js" to ContentType.Application.JavaScript,
        "watch.js" to ContentType.Application.JavaScript,
        "favourites.js" to ContentType.Application.JavaScript,
        "filters.js" to ContentType.Application.JavaScript,
        "start.js" to ContentType.Application.JavaScript,
        "viewer.css" to ContentType.Text.CSS,
      )
      .associate { (name, type) ->
        val bytes =
          checkNotNull(SimulatorWebAssets::class.java.getResourceAsStream("/simulator-web/$name")) {
              "simulator-web/$name is missing from the jar"
            }
            .use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        name to Asset(bytes, type, digest.take(6).joinToString("") { "%02x".format(it) })
      }

  /** [name]'s URL, versioned by its content. */
  fun url(name: String): String =
    "/simulator-web/$name?v=${checkNotNull(assets[name]) { "no asset $name" }.version}"

  fun asset(name: String): Asset? = assets[name]

  /** Serves `/simulator-web/{name}`: cached for good when asked for by its current version. */
  fun Route.simulatorWebAssets() {
    get("/simulator-web/{name}") {
      val asset = call.parameters["name"]?.let(::asset)
      if (asset == null) {
        call.respondText("not found", status = HttpStatusCode.NotFound)
        return@get
      }
      val current = call.request.queryParameters["v"] == asset.version
      call.response.headers.append(
        HttpHeaders.CacheControl,
        if (current) "public, max-age=31536000, immutable" else "no-cache",
      )
      call.respondBytes(asset.bytes, asset.type)
    }
  }
}
