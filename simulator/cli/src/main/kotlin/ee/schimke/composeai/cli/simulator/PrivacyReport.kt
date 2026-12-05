package ee.schimke.composeai.cli.simulator

import java.io.File
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Builds the JSON and self-contained HTML privacy audit reports grouped by Google Play Data Safety
 * category and by SDK, with optional consent-check results, Data Safety declaration diff, and an
 * explicit list of what was not observed (native code, WebViews, custom encryption, unvisited
 * paths).
 */
internal object PrivacyReport {

  const val SCHEMA = "android-simulator-privacy-report/v1"

  private val prettyJson = Json { prettyPrint = true }

  data class ConsentSummary(
    val checked: Boolean,
    val label: String?,
    val passed: Boolean,
    val violations: List<JsonObject>,
  )

  data class BuiltReport(
    val json: JsonObject,
    val html: String,
    val observedItems: List<DataSafetyDeclaration.ObservedItem>,
    val comparison: DataSafetyDeclaration.Comparison?,
    val consent: ConsentSummary?,
    val sdkSummaries: List<String>,
  )

  fun build(
    apkName: String,
    privacySnapshot: JsonObject,
    consent: ConsentSummary? = null,
    declaredFile: File? = null,
  ): BuiltReport {
    val pkg = privacySnapshot.str("package") ?: apkName
    val accesses = privacySnapshot["accesses"]?.jsonArray?.map { it.jsonObject }.orEmpty()
    val egress = privacySnapshot["egress"]?.jsonArray?.map { it.jsonObject }.orEmpty()
    val trackerCalls = privacySnapshot["trackerCalls"]?.jsonArray?.map { it.jsonObject }.orEmpty()
    val apkLibraries = privacySnapshot["apkLibraries"]?.jsonArray?.map { it.jsonObject }.orEmpty()
    val limitations =
      privacySnapshot["limitations"]
        ?.jsonArray
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        .orEmpty()

    // Group by Data Safety category
    val byCategory = linkedMapOf<String, MutableList<JsonObject>>()
    val accessByCategory = linkedMapOf<String, MutableList<JsonObject>>()
    for (e in egress) {
      val cat = e.str("dataSafetyCategory") ?: "Other"
      byCategory.getOrPut(cat) { mutableListOf() }.add(e)
    }
    for (a in accesses) {
      val cat = a.str("dataSafetyCategory") ?: "Other"
      accessByCategory.getOrPut(cat) { mutableListOf() }.add(a)
    }
    val allCategories = (byCategory.keys + accessByCategory.keys).distinct()

    // Observed items for Data Safety declaration comparison
    val observedMap = linkedMapOf<Pair<String, String>, MutableList<JsonObject>>()
    for (e in egress) {
      val cat = e.str("dataSafetyCategory") ?: "Other"
      val dt = e.str("dataType") ?: cat
      observedMap.getOrPut(cat to dt) { mutableListOf() }.add(e)
    }
    val observedItems = observedMap.map { (key, hits) ->
      DataSafetyDeclaration.ObservedItem(
        category = key.first,
        dataType = key.second,
        sent = hits.any { it.str("channel") !in setOf("file", "log") },
        sdks = hits.mapNotNull { (it["sdk"] as? JsonObject)?.str("id") }.distinct(),
        destinations = hits.mapNotNull { it.str("destination") }.distinct(),
      )
    }
    val comparison = declaredFile?.let { file ->
      val declared = DataSafetyDeclaration.parse(file)
      DataSafetyDeclaration.compare(file.path, declared, observedItems)
    }

    // Group by SDK
    val sdkMeta = linkedMapOf<String, JsonObject>()
    val sdkEgress = linkedMapOf<String, MutableList<JsonObject>>()
    val sdkAccesses = linkedMapOf<String, MutableList<JsonObject>>()
    val sdkTrackers = linkedMapOf<String, MutableList<JsonObject>>()

    fun registerSdk(entry: JsonObject): String {
      val sdkObj = entry["sdk"] as? JsonObject
      val id = sdkObj?.str("id") ?: "unknown"
      if (sdkObj != null) sdkMeta.putIfAbsent(id, sdkObj)
      return id
    }
    for (e in egress) sdkEgress.getOrPut(registerSdk(e)) { mutableListOf() }.add(e)
    for (a in accesses) sdkAccesses.getOrPut(registerSdk(a)) { mutableListOf() }.add(a)
    for (t in trackerCalls) sdkTrackers.getOrPut(registerSdk(t)) { mutableListOf() }.add(t)
    val allSdks = (sdkEgress.keys + sdkAccesses.keys + sdkTrackers.keys).distinct()

    val sdkSummaries = buildList {
      for (sdkId in allSdks) {
        val hits = sdkEgress[sdkId].orEmpty()
        for (h in hits) {
          add(h.str("summary") ?: "$sdkId -> ${h.str("destination")} (${h.str("dataType")})")
        }
      }
    }

    val json = buildJsonObject {
      put("schema", SCHEMA)
      put("generatedAt", Instant.now().toString())
      put("apk", apkName)
      put("package", pkg)
      put(
        "canariesSeeded",
        privacySnapshot["canariesSeeded"]?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: false,
      )
      put(
        "summary",
        buildJsonObject {
          put("egressCount", egress.size)
          put("accessCount", accesses.size)
          put("trackerCallCount", trackerCalls.size)
          put("sdkCount", allSdks.size)
          put("categoryCount", allCategories.size)
          if (consent != null) put("consentPassed", consent.passed)
          if (comparison != null) put("undeclaredCount", comparison.undeclared.size)
        },
      )
      if (consent != null) {
        put(
          "consentCheck",
          buildJsonObject {
            put("checked", consent.checked)
            consent.label?.let { put("label", it) }
            put("passed", consent.passed)
            put("violationCount", consent.violations.size)
            put("violations", JsonArray(consent.violations))
          },
        )
      }
      put(
        "byDataSafetyCategory",
        buildJsonArray {
          for (cat in allCategories) {
            val catEgress = byCategory[cat].orEmpty()
            val catAccess = accessByCategory[cat].orEmpty()
            add(
              buildJsonObject {
                put("category", cat)
                put(
                  "dataTypes",
                  JsonArray(
                    (catEgress.mapNotNull { it.str("dataType") } +
                        catAccess.mapNotNull { it.str("category") })
                      .distinct()
                      .map { JsonPrimitive(it) },
                  ),
                )
                put(
                  "sdks",
                  JsonArray(
                    (catEgress + catAccess)
                      .mapNotNull { (it["sdk"] as? JsonObject)?.str("id") }
                      .distinct()
                      .map { JsonPrimitive(it) },
                  ),
                )
                put(
                  "destinations",
                  JsonArray(
                    catEgress
                      .mapNotNull { it.str("destination") }
                      .distinct()
                      .map { JsonPrimitive(it) },
                  ),
                )
                put("egress", JsonArray(catEgress))
                put("accesses", JsonArray(catAccess))
              },
            )
          }
        },
      )
      put(
        "bySdk",
        buildJsonArray {
          for (sdkId in allSdks) {
            add(
              buildJsonObject {
                put("id", sdkId)
                sdkMeta[sdkId]?.let { put("sdk", it) }
                put("egress", JsonArray(sdkEgress[sdkId].orEmpty()))
                put("accesses", JsonArray(sdkAccesses[sdkId].orEmpty()))
                put("trackerCalls", JsonArray(sdkTrackers[sdkId].orEmpty()))
              },
            )
          }
        },
      )
      if (comparison != null) {
        put(
          "declarationComparison",
          buildJsonObject {
            put("declaredFile", comparison.declaredFile)
            put(
              "undeclared",
              buildJsonArray {
                for (u in comparison.undeclared) {
                  add(
                    buildJsonObject {
                      put("category", u.category)
                      put("dataType", u.dataType)
                      put("sent", u.sent)
                      put("sdks", JsonArray(u.sdks.map { JsonPrimitive(it) }))
                      put("destinations", JsonArray(u.destinations.map { JsonPrimitive(it) }))
                    },
                  )
                }
              },
            )
            put(
              "declaredButNotObserved",
              buildJsonArray {
                for (d in comparison.declaredButNotObserved) {
                  add(
                    buildJsonObject {
                      put("category", d.category)
                      put("dataType", d.dataType)
                    },
                  )
                }
              },
            )
          },
        )
      }
      put("apkLibraries", JsonArray(apkLibraries))
      put("notObserved", JsonArray(limitations.map { JsonPrimitive(it) }))
    }

    val html =
      renderHtml(
        apkName = apkName,
        pkg = pkg,
        allCategories = allCategories,
        byCategory = byCategory,
        accessByCategory = accessByCategory,
        allSdks = allSdks,
        sdkMeta = sdkMeta,
        sdkEgress = sdkEgress,
        sdkAccesses = sdkAccesses,
        sdkTrackers = sdkTrackers,
        consent = consent,
        comparison = comparison,
        limitations = limitations,
      )
    return BuiltReport(json, html, observedItems, comparison, consent, sdkSummaries)
  }

  fun write(report: BuiltReport, outDir: File): Pair<File, File> {
    outDir.mkdirs()
    val jsonFile = File(outDir, "privacy-report.json")
    val htmlFile = File(outDir, "privacy-report.html")
    jsonFile.writeText(prettyJson.encodeToString(JsonObject.serializer(), report.json) + "\n")
    htmlFile.writeText(report.html)
    return jsonFile to htmlFile
  }

  private fun renderHtml(
    apkName: String,
    pkg: String,
    allCategories: List<String>,
    byCategory: Map<String, List<JsonObject>>,
    accessByCategory: Map<String, List<JsonObject>>,
    allSdks: List<String>,
    sdkMeta: Map<String, JsonObject>,
    sdkEgress: Map<String, List<JsonObject>>,
    sdkAccesses: Map<String, List<JsonObject>>,
    sdkTrackers: Map<String, List<JsonObject>>,
    consent: ConsentSummary?,
    comparison: DataSafetyDeclaration.Comparison?,
    limitations: List<String>,
  ): String = buildString {
    val totalEgress = byCategory.values.sumOf { it.size }
    val totalAccess = accessByCategory.values.sumOf { it.size }
    appendLine("<!DOCTYPE html>")
    appendLine("<html lang=\"en\">")
    appendLine("<head>")
    appendLine("<meta charset=\"utf-8\">")
    appendLine("<title>Privacy &amp; Data Safety Audit — ${esc(apkName)}</title>")
    appendLine("<style>")
    appendLine(
      "body{font-family:system-ui,-apple-system,sans-serif;max-width:1080px;margin:2rem auto;padding:0 1.25rem;color:#111827;background:#f9fafb;line-height:1.5}",
    )
    appendLine(
      "h1{margin:0 0 .25rem;font-size:1.6rem}h2{margin:2rem 0 .75rem;font-size:1.2rem;border-bottom:1px solid #e5e7eb;padding-bottom:.3rem}",
    )
    appendLine(".meta{color:#4b5563;font-size:.9rem;margin-bottom:1.25rem}")
    appendLine(
      ".cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(160px,1fr));gap:.75rem;margin:1rem 0}",
    )
    appendLine(
      ".card{background:#fff;border:1px solid #e5e7eb;border-radius:8px;padding:.85rem 1rem}",
    )
    appendLine(
      ".card .num{font-size:1.6rem;font-weight:700}.card .lbl{font-size:.8rem;color:#6b7280;text-transform:uppercase;letter-spacing:.04em}",
    )
    appendLine(".banner{padding:.85rem 1rem;border-radius:8px;margin:1rem 0;border:1px solid}")
    appendLine(
      ".pass{background:#ecfdf5;border-color:#10b981;color:#065f46}.fail{background:#fef2f2;border-color:#ef4444;color:#991b1b}",
    )
    appendLine(".warn{background:#fffbeb;border-color:#f59e0b;color:#92400e}")
    appendLine(
      "table{width:100%;border-collapse:collapse;background:#fff;border:1px solid #e5e7eb;border-radius:8px;overflow:hidden;margin:.5rem 0 1.25rem}",
    )
    appendLine(
      "th,td{text-align:left;padding:.6rem .75rem;border-bottom:1px solid #f3f4f6;vertical-align:top;font-size:.9rem}",
    )
    appendLine(
      "th{background:#f3f4f6;font-weight:600;font-size:.8rem;text-transform:uppercase;letter-spacing:.03em;color:#374151}",
    )
    appendLine("code{background:#f3f4f6;padding:.1rem .3rem;border-radius:4px;font-size:.85em}")
    appendLine(
      ".pill{display:inline-block;padding:.1rem .45rem;border-radius:999px;font-size:.75rem;font-weight:600;background:#e5e7eb;color:#374151}",
    )
    appendLine(
      ".pill-red{background:#fee2e2;color:#991b1b}.pill-blue{background:#dbeafe;color:#1e40af}",
    )
    appendLine("</style>")
    appendLine("</head>")
    appendLine("<body>")
    appendLine("<h1>Privacy &amp; Data Safety Audit</h1>")
    appendLine(
      "<div class=\"meta\">APK: <code>${esc(apkName)}</code> &middot; Package: <code>${esc(pkg)}</code></div>",
    )

    appendLine("<div class=\"cards\">")
    appendLine(
      "<div class=\"card\"><div class=\"num\">$totalEgress</div><div class=\"lbl\">Canary Egress Hits</div></div>",
    )
    appendLine(
      "<div class=\"card\"><div class=\"num\">$totalAccess</div><div class=\"lbl\">Sensitive API Reads</div></div>",
    )
    appendLine(
      "<div class=\"card\"><div class=\"num\">${allSdks.size}</div><div class=\"lbl\">Attributed SDKs</div></div>",
    )
    appendLine(
      "<div class=\"card\"><div class=\"num\">${allCategories.size}</div><div class=\"lbl\">Data Safety Categories</div></div>",
    )
    appendLine("</div>")

    if (consent != null) {
      val cls = if (consent.passed) "pass" else "fail"
      val status =
        if (consent.passed) "PASSED"
        else "FAILED (${consent.violations.size} pre-consent violation(s))"
      appendLine(
        "<div class=\"banner $cls\"><strong>Consent Ordering (noTrackingBeforeConsent${consent.label?.let { " — &ldquo;${esc(it)}&rdquo;" } ?: ""}):</strong> $status",
      )
      if (consent.violations.isNotEmpty()) {
        appendLine("<ul>")
        for (v in consent.violations) {
          val text =
            v.str("summary")
              ?: "${(v["sdk"] as? JsonObject)?.str("id") ?: "unknown"} -> ${v.str("destination")} (${v.str("detail").orEmpty()})"
          appendLine("<li><code>${esc(text)}</code></li>")
        }
        appendLine("</ul>")
      }
      appendLine("</div>")
    }

    if (comparison != null) {
      val cls = if (comparison.undeclared.isEmpty()) "pass" else "fail"
      appendLine("<h2>Play Data Safety Declaration Comparison</h2>")
      appendLine(
        "<div class=\"banner $cls\"><strong>Compared against <code>${esc(comparison.declaredFile)}</code>:</strong> ",
      )
      if (comparison.undeclared.isEmpty()) {
        appendLine("All observed egress categories are declared.")
      } else {
        appendLine(
          "${comparison.undeclared.size} observed data type(s) were sent/collected but NOT declared:",
        )
        appendLine("<ul>")
        for (u in comparison.undeclared) {
          appendLine(
            "<li><strong>${esc(u.category)}</strong> / ${esc(u.dataType)} — SDKs: <code>${esc(u.sdks.joinToString())}</code>, destinations: <code>${esc(u.destinations.joinToString())}</code></li>",
          )
        }
        appendLine("</ul>")
      }
      appendLine("</div>")
    }

    appendLine("<h2>By Data Safety Category</h2>")
    if (allCategories.isEmpty()) {
      appendLine("<p>No sensitive API reads or canary egress observed.</p>")
    } else {
      appendLine(
        "<table><thead><tr><th>Category</th><th>Data Types</th><th>SDKs</th><th>Destinations</th><th>Egress</th><th>Reads</th></tr></thead><tbody>",
      )
      for (cat in allCategories) {
        val eg = byCategory[cat].orEmpty()
        val ac = accessByCategory[cat].orEmpty()
        val types =
          (eg.mapNotNull { it.str("dataType") } + ac.mapNotNull { it.str("category") }).distinct()
        val sdks = (eg + ac).mapNotNull { (it["sdk"] as? JsonObject)?.str("id") }.distinct()
        val dests = eg.mapNotNull { it.str("destination") }.distinct()
        appendLine(
          "<tr><td><strong>${esc(cat)}</strong></td><td>${esc(types.joinToString(", "))}</td><td>${sdks.joinToString(" ") { "<code>${esc(it)}</code>" }}</td><td>${dests.joinToString(" ") { "<code>${esc(it)}</code>" }}</td><td>${eg.size}</td><td>${ac.size}</td></tr>",
        )
      }
      appendLine("</tbody></table>")
    }

    appendLine("<h2>By SDK</h2>")
    if (allSdks.isEmpty()) {
      appendLine("<p>No SDK activity attributed.</p>")
    } else {
      for (sdkId in allSdks) {
        val meta = sdkMeta[sdkId]
        val coord = meta?.str("mavenCoordinate")
        val ver = meta?.str("version")
        val role = meta?.str("role")
        appendLine(
          "<h3><code>${esc(sdkId)}</code>${coord?.let { " <span class=\"pill pill-blue\">${esc(it)}${ver?.let { v -> ":$v" } ?: ""}</span>" } ?: ""}${role?.let { " <span class=\"pill\">${esc(it)}</span>" } ?: ""}</h3>",
        )
        val eg = sdkEgress[sdkId].orEmpty()
        val ac = sdkAccesses[sdkId].orEmpty()
        val tr = sdkTrackers[sdkId].orEmpty()
        if (eg.isNotEmpty()) {
          appendLine(
            "<table><thead><tr><th>Canary / Data Type</th><th>Channel</th><th>Destination</th><th>Encoding</th><th>Before Consent</th></tr></thead><tbody>",
          )
          for (e in eg) {
            val pre = (e["beforeConsent"] as? JsonPrimitive)?.booleanOrNull == true
            appendLine(
              "<tr><td>${esc(e.str("dataType") ?: e.str("canaryId").orEmpty())}</td><td><code>${esc(e.str("channel").orEmpty())}</code></td><td><code>${esc(e.str("destination").orEmpty())}</code></td><td><code>${esc(e.str("encoding").orEmpty())}</code></td><td>${if (pre) "<span class=\"pill pill-red\">yes</span>" else "no"}</td></tr>",
            )
          }
          appendLine("</tbody></table>")
        }
        if (ac.isNotEmpty()) {
          appendLine(
            "<p><strong>Sensitive API reads (${ac.size}):</strong> ${ac.mapNotNull { it.str("api") }.distinct().joinToString(", ") { "<code>${esc(it)}</code>" }}</p>",
          )
        }
        if (tr.isNotEmpty() && eg.isEmpty()) {
          appendLine(
            "<p><strong>Tracker calls (${tr.size}):</strong> ${tr.mapNotNull { it.str("destination") }.distinct().joinToString(", ") { "<code>${esc(it)}</code>" }}</p>",
          )
        }
      }
    }

    appendLine("<h2>What Was Not Observed</h2>")
    appendLine("<div class=\"banner warn\"><ul>")
    for (lim in limitations) {
      appendLine("<li>${esc(lim)}</li>")
    }
    appendLine("</ul></div>")
    appendLine("</body></html>")
  }

  private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

  private fun esc(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
