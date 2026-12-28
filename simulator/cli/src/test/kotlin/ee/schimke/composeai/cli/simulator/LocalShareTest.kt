package ee.schimke.composeai.cli.simulator

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.simulator.LocalShare.Companion.send
import java.io.BufferedReader
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.rules.TemporaryFolder

/** A session's channel with more than one client, over a real socket. */
val LocalShareTest by testSuite {
  testFixture { LocalShareFixture() } closeWith
    {
      tearDown()
      tmp.delete()
    } asContextForEach
    {
      test("a client's reply is its own, under its own id, and events are everyone's") {
        val (share, simulator) = open()
        share.line("""{"event":"launch","apps":["phone"]}""")
        share.line("""{"event":"ready","device":"phone","package":"old"}""")
        share.line("""{"event":"ready","device":"phone","package":"com.example"}""")
        val agent = Client("Claude\u0007")
        // What it missed: the launch, and the latest that is ready.
        assertThat(agent.next().text("event")).isEqualTo("launch")
        assertThat(agent.next().text("package")).isEqualTo("com.example")
        assertThat(shown.next())
          .isEqualTo(
            Json.parseToJsonElement("""{"event":"agent","state":"joined","name":"Claude"}"""),
          )

        type("""{"id":7,"cmd":"info"}""")
        assertThat(simulator.readLine()).isEqualTo("""{"id":7,"cmd":"info"}""")
        agent.send("""{"id":7,"cmd":"tap","text":"Send"}""")
        val asked = Json.parseToJsonElement(simulator.readLine()).jsonObject
        assertThat(asked.text("cmd")).isEqualTo("tap")
        val wire = asked.text("id")!!
        assertThat(wire).isNotEqualTo("7")

        // The launcher's own answer passes; the agent's is kept from it.
        assertThat(share.line("""{"id":7,"ok":true,"result":{"x":1}}""")).isFalse()
        assertThat(share.line("""{"id":"$wire","ok":true,"result":{"x":10,"y":20}}""")).isTrue()
        val reply = agent.next()
        assertThat(reply.text("id")).isEqualTo("7")
        assertThat(reply["result"]!!.jsonObject.text("x")).isEqualTo("10")
        val seen = shown.next()
        assertThat(seen.text("event")).isEqualTo("input")
        assertThat(seen.text("by")).isEqualTo("agent")
        assertThat(seen.text("name")).isEqualTo("Claude")
        assertThat(seen.text("x")).isEqualTo("10")

        share.line("""{"event":"activity","state":"resumed"}""")
        assertThat(agent.next().text("event")).isEqualTo("activity")
      }

      test("a command sent with no id is answered with none") {
        val (share, simulator) = open()
        val agent = Client("Claude")
        shown.next()
        agent.send("""{"cmd":"info"}""")
        val wire = Json.parseToJsonElement(simulator.readLine()).jsonObject.text("id")
        share.line("""{"id":"$wire","ok":true,"result":{"x":1}}""")
        assertThat(agent.next())
          .isEqualTo(Json.parseToJsonElement("""{"ok":true,"result":{"x":1}}"""))
      }

      test("a client whose input ends still gets its replies, and leaves no thread behind") {
        fun writers() =
          Thread.getAllStackTraces().keys.filter { it.name == "share-client-out" && it.isAlive }
        val before = writers().toSet()
        val (share, simulator) = open()
        val agent = Client("Claude")
        shown.next()
        agent.send("""{"id":1,"cmd":"info"}""")
        agent.channel.shutdownOutput()
        val wire = Json.parseToJsonElement(simulator.readLine()).jsonObject.text("id")
        Thread.sleep(200)
        share.line("""{"id":"$wire","ok":true,"result":{"x":1}}""")
        assertThat(agent.next().text("id")).isEqualTo("1")
        assertThat(shown.next().text("state")).isEqualTo("left")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while ((writers() - before).isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
        assertThat(writers() - before).isEmpty()
      }

      test("clients are told what the launcher and the window's person did") {
        val (share, simulator) = open()
        val agent = Client("Claude")
        shown.next()
        type("""{"id":"a","cmd":"text","text":"hunter2"}""")
        simulator.readLine()
        share.line("""{"id":"a","ok":true,"result":{}}""")
        val typed = agent.next()
        assertThat(typed.text("by")).isEqualTo("host")
        assertThat(typed.text("length")).isEqualTo("7")
        assertThat(typed.toString()).doesNotContain("hunter2")

        share.person("""{"id":"desktop-1","cmd":"touch","action":"down","x":5,"y":6}""")
        share.person("""{"id":"desktop-2","cmd":"touch","action":"up","x":5,"y":6}""")
        share.person("""{"id":"desktop-3","cmd":"resize","widthDp":400,"heightDp":800}""")
        val tapped = agent.next()
        assertThat(tapped.text("by")).isEqualTo("person")
        assertThat(tapped.text("cmd")).isEqualTo("tap")
        // An agent that launched the window's session hears of the person there too.
        assertThat(shown.next().text("by")).isEqualTo("person")
      }

      test("a client leaves without ending the session, and cannot answer for the person") {
        val (share, simulator) = open(window = true)
        val left = LinkedBlockingQueue<String>()
        share.onClient = { name, joined -> left.put("""{"name":"$name","joined":$joined}""") }
        val agent = Client("Claude")
        assertThat(left.next().text("joined")).isEqualTo("true")
        agent.send("""{"id":1,"cmd":"hosts","allow":["example.com"]}""")
        assertThat(agent.next().text("ok")).isEqualTo("false")
        agent.send("""{"id":2,"cmd":"quit"}""")
        assertThat(agent.next().text("result")).isEqualTo("detached")
        assertThat(left.next().text("joined")).isEqualTo("false")
        // Neither reached the simulator, whose stream is still open to the next.
        Client("Other").send("""{"id":1,"cmd":"back"}""")
        assertThat(simulator.readLine()).contains("back")
      }

      test("the launcher's stdin ending ends the session's") {
        val (_, simulator) = open()
        type("""{"cmd":"back"}""")
        stdin.close()
        assertThat(simulator.readLine()).contains("back")
        assertThat(simulator.readLine()).isNull()
      }

      test("running sessions are listed, are their owner's alone, and go when they close") {
        java.io.File(tmp.root, "999999999.sock").writeText("")
        val (share, _) = open()
        val running = LocalShare.running(tmp.root)
        assertThat(running.map { it.name }).containsExactly("jetchat")
        assertThat(java.io.File(tmp.root, "999999999.sock").exists()).isFalse()
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(tmp.root.toPath())))
          .isEqualTo("rwx------")
        assertThat(AttachCommand.pick(running, null).getOrThrow().pid).isEqualTo(pid)
        assertThat(AttachCommand.pick(running, "JetChat").isSuccess).isTrue()
        assertThat(AttachCommand.pick(running, "other").exceptionOrNull())
          .hasMessageThat()
          .contains("jetchat ($pid)")
        share.close()
        assertThat(LocalShare.running(tmp.root)).isEmpty()
      }
    }
}

private class LocalShareFixture {
  val tmp = TemporaryFolder(java.io.File("/tmp").takeIf { it.isDirectory }).apply { create() }

  val pid = ProcessHandle.current().pid()

  val shown = LinkedBlockingQueue<String>()

  val stdin = java.io.PipedOutputStream()

  var share: LocalShare? = null

  val sockets = mutableListOf<SocketChannel>()

  fun tearDown() {
    sockets.forEach { it.close() }
    share?.close()
  }

  inner class Client(name: String) {
    val channel = LocalShare.connect(pid, name, tmp.root).also { sockets += it }
    private val lines = LinkedBlockingQueue<String>()

    init {
      thread(isDaemon = true) {
        runCatching {
          Channels.newInputStream(channel).bufferedReader().forEachLine { lines.put(it) }
        }
      }
    }

    fun send(line: String) {
      channel.send("$line\n".toByteArray())
    }

    fun next(): JsonObject = lines.next()
  }

  fun LinkedBlockingQueue<String>.next(): JsonObject =
    Json.parseToJsonElement(poll(5, TimeUnit.SECONDS) ?: error("nothing came")).jsonObject

  fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.content

  /** The simulator's end: the commands it reads, a line at a time. */
  fun open(window: Boolean = false): Pair<LocalShare, BufferedReader> {
    val s = LocalShare(owner = if (window) null else shown::put, dir = tmp.root)
    share = s
    assertThat(s.open("jetchat")).isTrue()
    val own = if (window) null else java.io.PipedInputStream(stdin, 1 shl 16)
    return s to s.input(own).bufferedReader()
  }

  fun type(line: String) {
    stdin.write("$line\n".toByteArray())
    stdin.flush()
  }
}
