package ee.schimke.composeai.simulator.service

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.httpMethod

/**
 * Whether [call] is a state change, or a socket, that a browser sent on the strength of the session
 * cookie alone from a page this service did not serve, or whose body is not the JSON a page's own
 * `fetch` labels. Every `*.coo.ee` host is same-site with every other, so `SameSite=Lax` alone
 * would let a sibling host's page start sessions as the visitor. A request with a header
 * credential, or with neither `Origin` nor `Sec-Fetch-Site` (not a browser page), is not judged.
 * `X-Forwarded-Host` names this host only behind a trusted proxy ([trustForwarded]), which sets it;
 * otherwise a client could name its own origin there.
 */
internal fun refusesBrowserRequest(call: ApplicationCall, trustForwarded: Boolean): Boolean {
  if (!isStateChangingOrUpgrade(call)) return false
  if (!carriesSessionOnly(call)) return false
  if (!isSameOrigin(call, trustForwarded)) return true
  val method = call.request.httpMethod
  return (method == HttpMethod.Post || method == HttpMethod.Put) &&
    !runCatching { call.request.contentType().match(ContentType.Application.Json) }
      .getOrDefault(false)
}

/** A method that changes state, or a WebSocket upgrade: a `GET` whose frames the page can read. */
private fun isStateChangingOrUpgrade(call: ApplicationCall): Boolean {
  val method = call.request.httpMethod
  if (method != HttpMethod.Get && method != HttpMethod.Head && method != HttpMethod.Options) {
    return true
  }
  return call.request.headers[HttpHeaders.Upgrade]?.equals("websocket", ignoreCase = true) == true
}

/** The session cookie is present and no header credential is. */
private fun carriesSessionOnly(call: ApplicationCall): Boolean {
  val cookies = call.request.cookies.rawCookies
  if (
    cookies[SimGithubAuth.SESSION] == null && cookies["__Host-${SimGithubAuth.SESSION}"] == null
  ) {
    return false
  }
  val headers = call.request.headers
  return headers[SIMULATOR_ADMIN_HEADER] == null &&
    headers[SIMULATOR_SECRET_HEADER] == null &&
    headers[HttpHeaders.Authorization] == null
}

/**
 * Whether the browser says a page of this host sent [call]: `Sec-Fetch-Site`, else `Origin` against
 * the host it was addressed to. Neither header is not a browser page, and is left alone.
 */
private fun isSameOrigin(call: ApplicationCall, trustForwarded: Boolean): Boolean {
  val headers = call.request.headers
  val fetchSite = headers["Sec-Fetch-Site"]
  if (fetchSite == "same-origin" || fetchSite == "none") return true
  val origin = headers[HttpHeaders.Origin] ?: return fetchSite == null
  // scheme://host[:port], or `null` from an opaque origin, which matches nothing. Authorities, not
  // origins: behind a TLS-terminating proxy the schemes differ.
  if (!origin.contains("://")) return false
  val authority = origin.substringAfter("://").substringBefore('/')
  if (authority.isEmpty()) return false
  return listOfNotNull(
      headers[HttpHeaders.Host],
      headers["X-Forwarded-Host"]?.takeIf { trustForwarded }?.substringBefore(',')?.trim(),
    )
    .any { it.equals(authority, ignoreCase = true) }
}

/**
 * The visitor's address, for per-address limits: behind a trusted proxy ([trustForwarded]), the
 * last `X-Forwarded-For` entry, the one the proxy appended and a client cannot forge; else the
 * peer.
 */
internal fun clientAddress(call: ApplicationCall, trustForwarded: Boolean): String {
  val forwarded =
    if (!trustForwarded) null
    else
      call.request.headers["X-Forwarded-For"]
        ?.split(',')
        ?.map { it.trim() }
        ?.lastOrNull { it.isNotEmpty() }
  return forwarded ?: call.request.local.remoteAddress
}
