package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * `--asset-links` and `--asset-links-file`: validated, and passed to the simulator as properties.
 */
val AssetLinksFlagsTest by testSuite {
  testFixture { AssetLinksFlagsFixture() } asContextForEach
    {
      test("no flags set no properties, and the simulator reports by default") {
        assertEquals(emptyMap(), assetLinksProperties(null, emptyList()))
        assertEquals(ASSET_LINKS_REPORT, ASSET_LINKS_MODES.first())
      }

      test("each mode becomes the system property") {
        for (mode in listOf("report", "enforce", "off")) {
          assertEquals(mapOf(ASSET_LINKS_PROPERTY to mode), assetLinksProperties(mode, emptyList()))
        }
        assertEquals("composeai.simulator.assetLinks", ASSET_LINKS_PROPERTY)
      }

      test("an unknown mode fails, naming the modes") {
        val e =
          assertFailsWith<IllegalArgumentException> { assetLinksProperties("strict", emptyList()) }
        assertEquals("--asset-links is report, enforce, off, not strict", e.message)
      }

      test("asset links files become one document keyed by host") {
        val read = { file: File ->
          when (file.path) {
            "a.json" -> statements
            "b.json" -> "[]"
            else -> throw IOException("no $file")
          }
        }
        val properties =
          assetLinksProperties(
            "enforce",
            listOf("Yschimke.github.io=a.json", "example.com=b.json"),
            read,
          )
        assertEquals("enforce", properties[ASSET_LINKS_PROPERTY])
        val documents =
          Json.parseToJsonElement(properties[ASSET_LINKS_DOCUMENTS_PROPERTY]!!).jsonObject
        assertEquals(listOf("yschimke.github.io", "example.com"), documents.keys.toList())
        assertEquals(
          "ee.schimke.harc",
          documents["yschimke.github.io"]!!
            .jsonArray[0]
            .jsonObject["target"]!!
            .jsonObject["package_name"]
            .toString()
            .trim('"'),
        )
        assertTrue(documents["example.com"]!!.jsonArray.isEmpty())
      }

      test("a malformed, missing or non-array file fails") {
        val read = { file: File -> if (file.path == "obj.json") "{}" else throw IOException("no") }
        for ((spec, message) in
          listOf(
            "nohost" to "is host=path",
            "=a.json" to "is host=path",
            "host=" to "is host=path",
            "host=missing.json" to "cannot read",
            "host=obj.json" to "not a JSON array",
          )) {
          val e =
            assertFailsWith<IllegalArgumentException>(spec) {
              assetLinksProperties(null, listOf(spec), read)
            }
          assertTrue(message in e.message.orEmpty(), "$spec: ${e.message}")
        }
      }

      test("the flags take values, so their values are not the APK") {
        for (flag in listOf("--asset-links", "--asset-links-file")) {
          assertEquals("app.apk", firstSimulatorPositional(listOf(flag, "value", "app.apk")), flag)
        }
      }

      test("a fixture's launch can set them") {
        val dir =
          kotlin.io.path.createTempDirectory("asset-links").toFile().apply { deleteOnExit() }
        val fixture =
          File(dir, "f.json").apply {
            writeText(
              """{"launch":{"assetLinks":"enforce","assetLinksFile":"yschimke.github.io=a.json"}}""",
            )
          }
        assertEquals(
          mapOf(
            "--asset-links" to listOf("enforce"),
            "--asset-links-file" to listOf("yschimke.github.io=a.json"),
          ),
          StateFiles.resolve(listOf(fixture)).launch,
        )
      }
    }
}

private class AssetLinksFlagsFixture {
  val statements =
    """[{"relation":["delegate_permission/common.get_login_creds"],""" +
      """"target":{"namespace":"android_app","package_name":"ee.schimke.harc",""" +
      """"sha256_cert_fingerprints":["AB:CD"]}}]"""
}
