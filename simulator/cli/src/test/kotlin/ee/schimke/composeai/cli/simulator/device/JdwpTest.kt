package ee.schimke.composeai.cli.simulator.device

import com.sun.jdi.Bootstrap
import com.sun.jdi.connect.AttachingConnector
import com.sun.jdi.event.BreakpointEvent
import com.sun.jdi.request.EventRequest
import de.infix.testBalloon.framework.core.testSuite
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A JVM to debug: calls [tick] every 20 ms until killed. */
object JdwpTarget {
  @Volatile var last = 0

  @JvmStatic
  fun main(args: Array<String>) {
    var i = 0
    while (true) {
      tick(i++)
      Thread.sleep(20)
    }
  }

  @JvmStatic
  fun tick(i: Int) {
    last = i * 2
  }
}

val JdwpTest by testSuite {
  testFixture { JdwpFixture() } asContextForEach
    {
      test("the agent option listens on loopback and replaces any other") {
        assertEquals(
          "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5005,quiet=y",
          Jdwp.agent(5005, suspend = false),
        )
        val command =
          Jdwp.withAgent(
            listOf("/jdk/bin/java", "-agentlib:jdwp=old", "-cp", "x", "Main"),
            Jdwp.agent(1, true),
          )
        assertEquals(listOf("/jdk/bin/java", Jdwp.agent(1, true), "-cp", "x", "Main"), command)
        assertEquals(listOf("sh", "-c", "x"), Jdwp.withAgent(listOf("sh", "-c", "x"), "y"))
      }

      test("track-jdwp lists pids behind a hex length") {
        assertEquals("0000", String(Jdwp.trackJdwp(emptyList())))
        assertEquals("000a1234\n5678\n", String(Jdwp.trackJdwp(listOf(1234, 5678))))
      }

      test("track-app is an AppProcesses protobuf behind a hex length") {
        val bytes = Jdwp.trackApp(listOf(300), "x86_64")
        val length = String(bytes, 0, 4).toInt(16)
        assertEquals(bytes.size - 4, length)
        // AppProcesses.process (1, length-delimited) { pid (1) = 300, debuggable (2) = true,
        // architecture (4) = "x86_64" }
        val entry =
          byteArrayOf(0x08, 0xac.toByte(), 0x02, 0x10, 0x01, 0x22, 6) + "x86_64".toByteArray()
        assertContentEquals(
          byteArrayOf(0x0a, entry.size.toByte()) + entry,
          bytes.copyOfRange(4, bytes.size),
        )
      }

      test("HELO names the process as ddmlib reads it") {
        val request = Jdwp.Ddm.chunk("HELO", ByteBuffer.allocate(4).putInt(1).array())
        val (type, payload) = Jdwp.Ddm.chunks(Jdwp.Ddm.reply(request, process)).single()
        assertEquals("HELO", type)
        val buffer = ByteBuffer.wrap(payload)
        assertEquals(1, buffer.int)
        assertEquals(4242, buffer.int)
        val vmLength = buffer.int
        val nameLength = buffer.int
        val vm = String(CharArray(vmLength) { buffer.char })
        assertEquals(process.vmIdent, vm)
        assertEquals("com.example.app", String(CharArray(nameLength) { buffer.char }))
        assertEquals(0, buffer.int) // user
        assertEquals("x86_64", String(CharArray(buffer.int) { buffer.char }))
        assertEquals(0, buffer.int) // JVM flags
        assertEquals(0, buffer.get().toInt()) // native debuggable
        assertEquals("com.example.app", String(CharArray(buffer.int) { buffer.char }))
        assertEquals(0, buffer.remaining())

        assertEquals(0, Jdwp.Ddm.reply(Jdwp.Ddm.chunk("HPIF", ByteArray(0)), process).size)
      }

      test("a debugger attaches through the proxy, stops at a breakpoint and resumes") {
        val port = Jdwp.freePort()
        val java = File(System.getProperty("java.home"), "bin/java").path
        val target =
          ProcessBuilder(
              java,
              // Not quiet: the agent's "Listening" line says when to attach.
              Jdwp.agent(port, suspend = false).removeSuffix(",quiet=y"),
              "-cp",
              // A Gradle test worker's java.class.path is its own: the target's and Kotlin's
              // classes.
              listOf(JdwpTarget::class.java, KotlinVersion::class.java).joinToString(
                File.pathSeparator,
              ) {
                File(it.protectionDomain.codeSource.location.toURI()).path
              },
              JdwpTarget::class.java.name,
            )
            .redirectErrorStream(true)
            .start()
        // What `adb forward tcp:N jdwp:<pid>` gives a debugger: a local port, each connection a
        // `jdwp:` stream.
        val forward = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        var attached = 0
        val acceptor = Thread {
          while (!forward.isClosed) {
            val socket = runCatching { forward.accept() }.getOrNull() ?: break
            Thread {
              socket.use {
                Jdwp.Proxy(port, process, onDebugger = { attached++ }, log = ::println)
                  .run(it.getInputStream(), it.getOutputStream())
              }
            }
              .apply { isDaemon = true }
              .start()
          }
        }
          .apply { isDaemon = true }
        acceptor.start()
        try {
          val output = target.inputStream.bufferedReader()
          while (true) {
            val line = output.readLine() ?: error("the target exited")
            if (line.startsWith("Listening for transport dt_socket")) break
          }
          Thread { output.lineSequence().forEach { println("target: $it") } }
            .apply { isDaemon = true }
            .start()

          // ddmlib's first words: the handshake and HELO, answered by the proxy, not the JVM.
          Socket(InetAddress.getLoopbackAddress(), forward.localPort).use { ddm ->
            ddm.soTimeout = 10_000
            ddm.getOutputStream().write(Jdwp.HANDSHAKE)
            val input = DataInputStream(ddm.getInputStream())
            val answer = ByteArray(Jdwp.HANDSHAKE.size).also(input::readFully)
            assertContentEquals(Jdwp.HANDSHAKE, answer)
            val hello = Jdwp.Ddm.chunk("HELO", ByteBuffer.allocate(4).putInt(1).array())
            ddm.getOutputStream().write(Jdwp.Packet.command(7, 0xc7, 0x01, hello).bytes)
            // A JVM still starting when the debugger connects sends it its VMStart event (a
            // command,
            // not a reply) through the proxy, before or after the HELO's answer.
            val reply = generateSequence { Jdwp.Packet.read(input) }.first { it.isReply }
            assertEquals(7, reply.id)
            assertEquals("HELO", Jdwp.Ddm.chunks(reply.data).single().first)
          }
          assertEquals(0, attached, "DDM alone is not a debugger")

          // Then a debugger, as jdb or Studio attach to the forwarded port.
          val connector =
            Bootstrap.virtualMachineManager().attachingConnectors().first {
              it.transport().name() == "dt_socket"
            } as AttachingConnector
          val arguments = connector.defaultArguments()
          arguments.getValue("hostname").setValue("127.0.0.1")
          arguments.getValue("port").setValue(forward.localPort.toString())
          val vm = attachWithRetry(connector, arguments)
          try {
            val type = vm.classesByName(JdwpTarget::class.java.name).single()
            val location = type.methodsByName("tick").single().allLineLocations().first()
            assertTrue(location.lineNumber() > 0, "line numbers reach the debugger")
            assertEquals("JdwpTest.kt", location.sourceName())
            val request = vm.eventRequestManager().createBreakpointRequest(location)
            request.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD)
            request.enable()
            val hit = generateSequence {
              vm.eventQueue().remove(10_000)
            }
              .flatMap { it.asSequence() }
              .filterIsInstance<BreakpointEvent>()
              .first()
            assertEquals(location, hit.location())
            assertEquals(1, attached)
            request.disable()
            vm.resume()
            hit.thread().resume()
          } finally {
            vm.dispose()
          }
          assertTrue(target.isAlive, "the JVM runs on after the debugger leaves")
        } finally {
          forward.close()
          target.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
      }

      test("the debugger's side ends when the JVM's does") {
        // A JVM that answers the handshake and then exits.
        val vm = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        Thread {
          vm.accept().use { socket ->
            DataInputStream(socket.getInputStream()).readFully(ByteArray(Jdwp.HANDSHAKE.size))
            socket.getOutputStream().write(Jdwp.HANDSHAKE)
            socket.getOutputStream().flush()
          }
        }
          .apply { isDaemon = true }
          .start()
        // An idle debugger: its input stays open until something closes it, as an adb stream's
        // does.
        val debugger = java.io.PipedOutputStream()
        val hostIn = java.io.PipedInputStream(debugger)
        debugger.write(Jdwp.HANDSHAKE)
        debugger.flush()
        val hostOut = java.io.ByteArrayOutputStream()
        var closed = false
        val proxy = Thread {
          Jdwp.Proxy(vm.localPort, process)
            .run(
              hostIn,
              hostOut,
              closeHost = {
                closed = true
                debugger.close()
              },
            )
        }
        proxy.start()
        proxy.join(10_000)
        vm.close()
        assertTrue(!proxy.isAlive, "the proxy returns once the JVM's side ends")
        assertTrue(closed, "the debugger's stream is closed")
        assertContentEquals(Jdwp.HANDSHAKE, hostOut.toByteArray())
      }
    }
}

private class JdwpFixture {
  val process = Jdwp.Process(pid = 4242, packageName = "com.example.app", abi = "x86_64")

  fun attachWithRetry(
    connector: AttachingConnector,
    arguments: Map<String, com.sun.jdi.connect.Connector.Argument>,
  ): com.sun.jdi.VirtualMachine {
    // The agent goes back to listening a moment after the DDM connection closes.
    val deadline = System.currentTimeMillis() + 20_000
    while (true) {
      try {
        return connector.attach(arguments)
      } catch (e: Exception) {
        if (System.currentTimeMillis() > deadline) throw e
        Thread.sleep(200)
      }
    }
  }
}
