package ee.schimke.composeai.simulator.gms.utilities;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.SSLException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Digital Asset Links for a WebAuthn relying party: whether {@code
 * https://<rp.id>/.well-known/assetlinks.json} names the app (its package and its signing
 * certificate's SHA-256) with a relation that lets it use the site's credentials. Credential Manager
 * requires this for passkeys; the simulator checks it for Restore Credentials too ({@code
 * --asset-links report|enforce|off}), since whether Play services does is not confirmed.
 *
 * <p>Plain Java and {@code java.net}, so a test runs it on a plain JVM with a {@link Fetcher} of
 * its own.
 */
final class AssetLinks {

  /** {@code --asset-links}'s system property. */
  static final String MODE_PROPERTY = "composeai.simulator.assetLinks";

  /**
   * {@code --asset-links-file host=path}'s system property: a JSON object from each {@code rp.id} to
   * its statement list, read by the CLI.
   */
  static final String DOCUMENTS_PROPERTY = "composeai.simulator.assetLinksDocuments";

  static final String MODE_REPORT = "report";
  static final String MODE_ENFORCE = "enforce";
  static final String MODE_OFF = "off";

  /** The relation Credential Manager's guide names for sharing sign-in credentials. */
  static final String GET_LOGIN_CREDS = "delegate_permission/common.get_login_creds";

  /**
   * App Links' relation, which the same guide pairs with {@link #GET_LOGIN_CREDS} and the FIDO2
   * API's guide used alone: accepted too.
   */
  static final String HANDLE_ALL_URLS = "delegate_permission/common.handle_all_urls";

  static final String SOURCE_NETWORK = "network";
  static final String SOURCE_FIXTURE = "fixture";

  // Reasons, stable for a test to compare against.
  static final String OK = "ok";
  static final String OFF = "off";
  static final String PACKAGE_NOT_LISTED = "package-not-listed";
  static final String FINGERPRINT_NOT_LISTED = "fingerprint-not-listed";
  static final String RELATION_MISSING = "relation-missing";
  static final String NO_RP_ID = "no-rp-id";
  static final String DNS = "dns";
  static final String CONNECT = "connect";
  static final String TIMEOUT = "timeout";
  static final String TLS = "tls";
  static final String REDIRECT = "redirect";
  static final String CONTENT_TYPE = "content-type";
  static final String BAD_JSON = "bad-json";
  static final String HTTP_PREFIX = "http-";
  static final String IO = "io";

  private static final int CONNECT_TIMEOUT_MS = 5_000;
  private static final int READ_TIMEOUT_MS = 10_000;
  private static final int MAX_BYTES = 1 << 20;

  private AssetLinks() {}

  /** The mode a value names, or null when it names none. */
  static String mode(String value) {
    if (value == null) return null;
    String mode = value.trim().toLowerCase(Locale.ROOT);
    switch (mode) {
      case MODE_REPORT:
      case MODE_ENFORCE:
      case MODE_OFF:
        return mode;
      default:
        return null;
    }
  }

  /** What a GET of an asset-links URL answered. */
  static final class Response {
    final int status;
    final String contentType;
    final String location;
    final String body;

    Response(int status, String contentType, String location, String body) {
      this.status = status;
      this.contentType = contentType;
      this.location = location;
      this.body = body;
    }
  }

  /** Fetches a URL without following redirects. Throws for a request that got no response. */
  interface Fetcher {
    Response fetch(String url) throws IOException;
  }

  /** {@link HttpURLConnection}, through the app's own network: the simulator's gate applies. */
  static final Fetcher HTTP =
      url -> {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
          connection.setInstanceFollowRedirects(false);
          connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
          connection.setReadTimeout(READ_TIMEOUT_MS);
          connection.setRequestProperty("Accept", "application/json");
          int status = connection.getResponseCode();
          String body = null;
          if (status == HttpURLConnection.HTTP_OK) {
            try (InputStream in = connection.getInputStream()) {
              body = read(in);
            }
          }
          return new Response(
              status,
              connection.getContentType(),
              connection.getHeaderField("Location"),
              body);
        } finally {
          connection.disconnect();
        }
      };

  private static String read(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    int n;
    while ((n = in.read(buffer)) > 0) {
      out.write(buffer, 0, n);
      if (out.size() > MAX_BYTES) throw new IOException("over " + MAX_BYTES + " bytes");
    }
    return new String(out.toByteArray(), StandardCharsets.UTF_8);
  }

  /** The URL Credential Manager reads for [rpId]. */
  static String url(String rpId) {
    return "https://" + rpId + "/.well-known/assetlinks.json";
  }

  /**
   * A signing certificate's SHA-256 as {@code assetlinks.json} lists it: colon-separated
   * uppercase hex ({@code keytool}'s form). Null for no certificate.
   */
  static String fingerprint(byte[] certificate) {
    if (certificate == null) return null;
    try {
      byte[] digest = RestoreKeys.sha256(certificate);
      StringBuilder out = new StringBuilder();
      for (byte b : digest) {
        if (out.length() > 0) out.append(':');
        out.append(String.format(Locale.ROOT, "%02X", b & 0xff));
      }
      return out.toString();
    } catch (GeneralSecurityException e) {
      return null;
    }
  }

  /**
   * The check, for the app [pkg] with signing-certificate [fingerprint] and the relying party
   * [rpId], in [mode] (not {@code off}): [fixture] is the statement list a fixture supplied for
   * [rpId], used instead of the network; else [fetcher] fetches it.
   */
  static JSONObject check(
      String mode, String rpId, String pkg, String fingerprint, JSONArray fixture, Fetcher fetcher)
      throws JSONException {
    JSONObject result =
        new JSONObject()
            .put("mode", mode)
            .put("rpId", rpId == null ? JSONObject.NULL : rpId)
            .put("package", pkg)
            .put("fingerprint", fingerprint == null ? JSONObject.NULL : fingerprint);
    if (rpId == null || rpId.isEmpty()) {
      return fail(result, NO_RP_ID, "the request has no rp.id").put("checked", false);
    }
    result.put("url", url(rpId));
    JSONArray statements;
    if (fixture != null) {
      result.put("source", SOURCE_FIXTURE);
      statements = fixture;
    } else {
      result.put("source", SOURCE_NETWORK);
      statements = fetch(result, fetcher, url(rpId));
      if (statements == null) return result.put("checked", false);
    }
    result.put("checked", true);
    return match(result, statements, pkg, fingerprint);
  }

  /** The statement list at [url], or null with the failure put in [result]. */
  private static JSONArray fetch(JSONObject result, Fetcher fetcher, String url)
      throws JSONException {
    Response response;
    try {
      response = fetcher.fetch(url);
    } catch (UnknownHostException e) {
      fail(result, DNS, String.valueOf(e.getMessage()));
      return null;
    } catch (SocketTimeoutException e) {
      fail(result, TIMEOUT, String.valueOf(e.getMessage()));
      return null;
    } catch (SSLException e) {
      fail(result, TLS, String.valueOf(e.getMessage()));
      return null;
    } catch (ConnectException e) {
      fail(result, CONNECT, String.valueOf(e.getMessage()));
      return null;
    } catch (IOException | RuntimeException e) {
      // A refused proxy tunnel ("Unable to tunnel through proxy") is an IOException of its own.
      String message = String.valueOf(e.getMessage());
      fail(result, message.contains("tunnel") ? CONNECT : IO, message);
      return null;
    }
    result.put("httpStatus", response.status);
    if (response.status >= 300 && response.status < 400) {
      // Credential Manager's guide: a 301 or 302 fails verification.
      fail(result, REDIRECT, "HTTP " + response.status + " to " + response.location);
      return null;
    }
    if (response.status != HttpURLConnection.HTTP_OK) {
      fail(result, HTTP_PREFIX + response.status, "HTTP " + response.status);
      return null;
    }
    String type = response.contentType == null ? "" : response.contentType.toLowerCase(Locale.ROOT);
    if (!type.startsWith("application/json")) {
      fail(result, CONTENT_TYPE, "Content-Type " + response.contentType + ", not application/json");
      return null;
    }
    try {
      return new JSONArray(response.body);
    } catch (JSONException | NullPointerException e) {
      fail(result, BAD_JSON, "not a JSON array of statements: " + e.getMessage());
      return null;
    }
  }

  /** Matches [statements] against the app: package, then fingerprint, then relation. */
  private static JSONObject match(
      JSONObject result, JSONArray statements, String pkg, String fingerprint)
      throws JSONException {
    List<JSONObject> forPackage = new ArrayList<>();
    for (int i = 0; i < statements.length(); i++) {
      JSONObject statement = statements.optJSONObject(i);
      JSONObject target = statement == null ? null : statement.optJSONObject("target");
      if (target == null || !"android_app".equals(target.optString("namespace"))) continue;
      if (pkg.equals(target.optString("package_name"))) forPackage.add(statement);
    }
    if (forPackage.isEmpty()) {
      return fail(result, PACKAGE_NOT_LISTED, "no android_app statement for " + pkg);
    }
    List<JSONObject> forCertificate = new ArrayList<>();
    JSONArray listed = new JSONArray();
    for (JSONObject statement : forPackage) {
      JSONArray fingerprints = statement.getJSONObject("target").optJSONArray("sha256_cert_fingerprints");
      if (fingerprints == null) continue;
      boolean found = false;
      for (int i = 0; i < fingerprints.length(); i++) {
        String value = fingerprints.optString(i, "");
        listed.put(value);
        if (fingerprint != null && fingerprint.equalsIgnoreCase(value.trim())) found = true;
      }
      if (found) forCertificate.add(statement);
    }
    result.put("listedFingerprints", listed);
    if (forCertificate.isEmpty()) {
      return fail(
          result,
          FINGERPRINT_NOT_LISTED,
          pkg + " is listed, but not with this build's certificate " + fingerprint);
    }
    for (JSONObject statement : forCertificate) {
      JSONArray relations = statement.optJSONArray("relation");
      if (relations == null) continue;
      for (String wanted : new String[] {GET_LOGIN_CREDS, HANDLE_ALL_URLS}) {
        for (int i = 0; i < relations.length(); i++) {
          if (wanted.equals(relations.optString(i))) {
            return result.put("ok", true).put("reason", OK).put("relation", wanted);
          }
        }
      }
    }
    return fail(
        result,
        RELATION_MISSING,
        "the statement for " + pkg + " grants neither " + GET_LOGIN_CREDS + " nor " + HANDLE_ALL_URLS);
  }

  private static JSONObject fail(JSONObject result, String reason, String detail)
      throws JSONException {
    return result.put("ok", false).put("reason", reason).put("detail", detail);
  }
}
