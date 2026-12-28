package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** [DesktopBroker] with a recording host and a device that answers `pick` as the simulator does. */
val DesktopBrokerTest by testSuite {
  testFixture { DesktopBrokerFixture() } asContextForEach
    {
      test("the app films with this computer's camera only once the person allows it") {
        val camera = FakeCamera()
        DesktopBroker(host, device, "ask", { "Sample" }, camera = camera).use { broker ->
          repeat(2) {
            broker.onEvent(
              event("""{"event":"camera","state":"open","camera":"0","facing":"back"}"""),
            )
            broker.drain()
            assertEquals(1, camera.opened - it)
            assertEquals(
              event("""{"cmd":"camera","frame":{"base64":"AQID"}}"""),
              sent.last { c -> c.containsKey("frame") },
            )
            broker.onEvent(event("""{"event":"camera","state":"closed"}"""))
            broker.drain()
            assertEquals(it + 1, camera.closed)
            assertEquals(event("""{"cmd":"camera","live":false}"""), sent.last())
          }
          assertEquals(1, host.confirms)
        }
      }

      test("an earlier capture ending late does not lose the one after it") {
        val ends = mutableListOf<(String?) -> Unit>()
        var closed = 0
        val camera = HostCamera { _, _, onEnd ->
          ends += onEnd
          AutoCloseable { closed++ }
        }
        DesktopBroker(host, device, "ask", { "Sample" }, camera = camera).use { broker ->
          broker.onEvent(
            event("""{"event":"camera","state":"open","camera":"0","facing":"back"}"""),
          )
          broker.onEvent(event("""{"event":"camera","state":"closed"}"""))
          broker.onEvent(
            event("""{"event":"camera","state":"open","camera":"1","facing":"front"}"""),
          )
          broker.drain()
          // The first ffmpeg exits only now, after the second started.
          ends[0](null)
          broker.onEvent(event("""{"event":"camera","state":"closed"}"""))
          broker.drain()
          assertEquals(2, closed)
        }
      }

      test("the app records with this computer's microphone only once the person allows it") {
        var closed = 0
        val microphone = HostMicrophone { onSamples, _ ->
          onSamples(byteArrayOf(1, 0, 2, 0))
          AutoCloseable { closed++ }
        }
        DesktopBroker(host, device, "ask", { "Sample" }, microphone = microphone).use { broker ->
          broker.onEvent(event("""{"event":"microphone","state":"open"}"""))
          broker.drain()
          assertEquals(
            event("""{"cmd":"microphone","rate":48000,"samples":{"base64":"AQACAA=="}}"""),
            sent.single(),
          )
          broker.onEvent(event("""{"event":"microphone","state":"closed"}"""))
          broker.drain()
          assertEquals(1, closed)
          assertEquals(event("""{"cmd":"microphone","live":false}"""), sent.last())
          assertEquals(1, host.confirms)
        }
      }

      test("a person who says no keeps the test card") {
        val camera = FakeCamera()
        host.confirmAnswer = false
        DesktopBroker(host, device, "ask", { "Sample" }, camera = camera).use { broker ->
          broker.onEvent(
            event("""{"event":"camera","state":"open","camera":"1","facing":"front"}"""),
          )
          broker.onEvent(event("""{"event":"camera","state":"closed"}"""))
          broker.onEvent(
            event("""{"event":"camera","state":"open","camera":"1","facing":"front"}"""),
          )
          broker.drain()
          assertEquals(0, camera.opened)
          assertEquals(1, host.confirms)
          assertTrue(sent.isEmpty())
        }
      }

      test("an ffmpeg multipart stream splits into its JPEGs") {
        val stream =
          "--ffmpeg\r\nContent-type: image/jpeg\r\nContent-length: 3\r\n\r\nabc\r\n" +
            "--ffmpeg\r\nContent-type: image/jpeg\r\nContent-length: 2\r\n\r\nde\r\n"
        val input = java.io.DataInputStream(stream.byteInputStream())
        assertEquals("abc", FfmpegCamera.nextPart(input)!!.decodeToString())
        assertEquals("de", FfmpegCamera.nextPart(input)!!.decodeToString())
        assertEquals(null, FfmpegCamera.nextPart(input))
      }

      test("a link opens in the browser after asking once") {
        broker().use { broker ->
          repeat(2) {
            broker.onEvent(
              event(
                """{"event":"handoff","handler":"com.android.browser",
              "intent":{"action":"android.intent.action.VIEW","data":"https://example.com/$it"}}""",
              ),
            )
          }
          broker.drain()
        }
        assertEquals(
          listOf(URI("https://example.com/0"), URI("https://example.com/1")),
          host.browsed,
        )
        assertEquals(1, host.confirms)
      }

      test("a declined link does not open, and block never asks") {
        host.confirmAnswer = false
        val link =
          """{"event":"handoff","intent":{"action":"android.intent.action.VIEW","data":"http://a.b/"}}"""
        broker().use {
          it.onEvent(event(link))
          it.drain()
        }
        broker("block").use {
          it.onEvent(event(link))
          it.drain()
        }
        assertTrue(host.browsed.isEmpty())
        assertEquals(1, host.confirms)
      }

      test("mail goes to the mail client, a number and shared text to the clipboard") {
        broker().use {
          it.onEvent(
            event(
              """{"event":"handoff","intent":{"action":"android.intent.action.SENDTO","data":"mailto:a@b.c"}}""",
            ),
          )
          it.onEvent(
            event(
              """{"event":"handoff","intent":{"action":"android.intent.action.DIAL","data":"tel:+3725551234"}}""",
            ),
          )
          it.drain()
          assertEquals("+3725551234", host.clipboard)
          it.onEvent(
            event(
              """{"event":"handoff","action":"android.intent.action.CHOOSER","text":"shared words",
            "intent":{"action":"android.intent.action.SEND"},"files":[]}""",
            ),
          )
          it.drain()
        }
        assertEquals(listOf(URI("mailto:a@b.c")), host.mailed)
        assertEquals("shared words", host.clipboard)
      }

      test("a drawn share sheet waits for its pick before the host shares") {
        broker().use {
          it.onEvent(
            event(
              """{"event":"handoff","action":"android.intent.action.CHOOSER","text":"sheet words",
            "sheet":true,"intent":{"action":"android.intent.action.SEND"},"files":[]}""",
            ),
          )
          it.drain()
          assertEquals(null, host.clipboard)
          // Messages picked on the sheet: a handoff to the stand-in, shared through the host.
          it.onEvent(
            event(
              """{"event":"handoff","action":"android.intent.action.SEND","text":"sheet words",
            "handler":"com.android.messaging","via":"shareSheet",
            "intent":{"action":"android.intent.action.SEND"},"files":[]}""",
            ),
          )
          it.drain()
        }
        assertEquals("sheet words", host.clipboard)
      }

      test("an open picker answers with the host's files, or cancels") {
        val file = Files.createTempFile("picked", ".txt").toFile()
        host.files = listOf(file)
        broker().use {
          it.onEvent(
            event("""{"event":"pick","id":3,"kind":"open","multiple":false,"waiting":true}"""),
          )
          it.drain()
          host.files = emptyList()
          it.onEvent(event("""{"event":"pick","id":4,"kind":"open","waiting":true}"""))
          // Already answered (the cancel policy): nothing to do.
          it.onEvent(event("""{"event":"pick","id":5,"kind":"open","answer":"RESULT_CANCELED"}"""))
          it.drain()
        }
        assertEquals(2, sent.size)
        assertEquals(JsonPrimitive(3), sent[0]["answer"])
        assertEquals(
          file.absolutePath,
          (sent[0]["files"] as kotlinx.serialization.json.JsonArray)[0].let {
            (it as JsonPrimitive).content
          },
        )
        assertEquals(JsonPrimitive(true), sent[1]["cancel"])
      }

      test("a created document is copied to the chosen file as the app writes it") {
        val dir = Files.createTempDirectory("create").toFile()
        val inDevice = File(dir, "device/Download/notes.txt").apply { parentFile.mkdirs() }
        inDevice.writeText("")
        createdAt = inDevice
        host.saveTo = File(dir, "host/notes.txt")
        broker().use { broker ->
          broker.onEvent(
            event("""{"event":"pick","id":1,"kind":"create","title":"notes.txt","waiting":true}"""),
          )
          broker.drain()
          assertEquals(1, broker.mirrors.size)
          inDevice.writeText("first")
          broker.syncMirrors()
          assertEquals("first", host.saveTo!!.readText())
          inDevice.writeText("second, longer")
          broker.syncMirrors()
          assertEquals("second, longer", host.saveTo!!.readText())
        }
        dir.deleteRecursively()
      }

      test("the clipboard crosses each way without echoing") {
        broker().use {
          it.onEvent(event("""{"event":"clipboard","text":"from the app"}"""))
          it.drain()
          assertEquals("from the app", host.clipboard)
          // The host still holds the app's clip: nothing to send back.
          it.syncClipboard().get()
          assertTrue(sent.isEmpty())
          host.clipboard = "from the host"
          it.syncClipboard().get()
          assertEquals("from the host", (sent.single()["text"] as JsonPrimitive).content)
          // The app hears its new clip and says so: not news to the host.
          it.onEvent(event("""{"event":"clipboard","text":"from the host"}"""))
          it.drain()
        }
        assertEquals("from the host", host.clipboard)
      }

      test("a saved document that is a link is not copied out") {
        val dir = Files.createTempDirectory("mirror-link").toFile()
        val secret = File(dir, "secret.txt").apply { writeText("secret") }
        val inDevice = File(dir, "device/Download/notes.txt").apply { parentFile.mkdirs() }
        Files.createSymbolicLink(inDevice.toPath(), secret.toPath())
        val target = File(dir, "host/notes.txt")
        broker().use { broker ->
          broker.mirrors[inDevice] = DesktopBroker.Mirror(inDevice, target)
          broker.syncMirrors()
        }
        assertTrue(!target.exists())
        dir.deleteRecursively()
      }
    }
}

private class DesktopBrokerFixture {
  val host = DesktopBrokerFakeHost()

  val sent = CopyOnWriteArrayList<JsonObject>()

  /** What `pick` with no path answers for a create: where the simulator made the document. */
  var createdAt: File? = null

  val device = DeviceLink { command ->
    sent += command
    CompletableFuture.completedFuture(
      buildJsonObject { createdAt?.let { put("hostPath", it.path) } },
    )
  }

  fun event(json: String) = Json.parseToJsonElement(json).jsonObject

  fun broker(links: String = "ask") = DesktopBroker(host, device, links, { "Sample" })
}

private class DesktopBrokerFakeHost : DesktopHost {
  val browsed = CopyOnWriteArrayList<URI>()
  val mailed = CopyOnWriteArrayList<URI>()
  val notices = CopyOnWriteArrayList<String>()
  var confirms = 0
  var confirmAnswer = true
  var clipboard: String? = null
  var files: List<File> = emptyList()
  var saveTo: File? = null

  override fun browse(uri: URI) = browsed.add(uri)

  override fun mail(uri: URI) = mailed.add(uri)

  override fun chooseFiles(title: String, multiple: Boolean) = files

  override fun chooseSaveFile(title: String, suggestedName: String) = saveTo

  override fun clipboardText() = clipboard

  override fun setClipboardText(text: String) {
    clipboard = text
  }

  override fun confirm(title: String, question: String): Boolean {
    confirms++
    return confirmAnswer
  }

  override fun notice(message: String) {
    notices += message
  }
}

/** A camera that films one frame when opened, and records being closed. */
private class FakeCamera : HostCamera {
  var opened = 0
  var closed = 0

  override fun open(
    facing: String,
    onFrame: (ByteArray) -> Unit,
    onEnd: (String?) -> Unit,
  ): AutoCloseable {
    opened++
    onFrame(byteArrayOf(1, 2, 3))
    return AutoCloseable { closed++ }
  }
}
