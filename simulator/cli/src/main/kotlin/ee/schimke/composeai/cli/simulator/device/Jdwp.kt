package ee.schimke.composeai.cli.simulator.device

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer

/**
 * The simulator JVM as a debuggable process. The app's code runs on a real host JVM, so a debugger
 * attaches to it the way it attaches to any JVM: through the JDK's own JDWP agent, which [agent]
 * starts on a loopback port.
 *
 * On the virtual device ([VirtualDevice]) the port is not what a debugger is given: as on a device,
 * `track-jdwp` lists the process's pid and `jdwp:<pid>` reaches it, through [Proxy]. That is how
 * `adb forward tcp:N jdwp:<pid>` and Android Studio's "Attach Debugger to Android Process" find and
 * reach the app. ART's VM also answers DDM (the `0xc7` command set ddmlib uses to name a process,
 * `HELO`); HotSpot has no DDM, so the proxy answers those itself and passes the rest on.
 */
internal object Jdwp {

  /** The JDWP handshake: the debugger sends it first, the VM sends it back. */
  val HANDSHAKE: ByteArray = "JDWP-Handshake".toByteArray(Charsets.US_ASCII)

  /** ART's DDM command set: `0xc7` (199), command `0x01` (a chunk). */
  const val DDM_COMMAND_SET: Int = 0xc7
  const val DDM_CHUNK: Int = 0x01

  /** Where the agent listens: IPv4 loopback, whatever address family the JVM prefers. */
  val LOOPBACK: InetAddress = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))

  /** JDWP's reply flag. */
  const val FLAG_REPLY: Int = 0x80

  /**
   * The JVM option for a JDWP agent on 127.0.0.1:[port]. [suspend] stops the JVM before `main`
   * until a debugger attaches and resumes it, which is what `am set-debug-app -w` asks of a device.
   * `quiet=y` keeps the agent's "Listening for transport…" line off stdout, the control channel.
   */
  fun agent(port: Int, suspend: Boolean): String =
    "-agentlib:jdwp=transport=dt_socket,server=y,suspend=${if (suspend) "y" else "n"}," +
      "address=127.0.0.1:$port,quiet=y"

  /** A loopback port nothing listens on now, for [agent]. */
  fun freePort(): Int = ServerSocket(0, 1, LOOPBACK).use { it.localPort }

  /**
   * [command] (a `java …` line) with [agent] added after the executable, in place of any JDWP agent
   * it had. A command that does not run `java` is returned as it is.
   */
  fun withAgent(command: List<String>, agent: String): List<String> {
    if (command.isEmpty()) return command
    if (!java.io.File(command.first()).name.startsWith("java", ignoreCase = true)) return command
    val rest = command.drop(1).filterNot { it.startsWith("-agentlib:jdwp=") }
    return listOf(command.first(), agent) + rest
  }

  /** A JDWP packet: its 11-byte header and data, as read. */
  class Packet(val bytes: ByteArray) {
    val id: Int
      get() = ByteBuffer.wrap(bytes, 4, 4).int

    val flags: Int
      get() = bytes[8].toInt() and 0xff

    val isReply: Boolean
      get() = flags and FLAG_REPLY != 0

    /** A command's set and command (not meaningful on a reply). */
    val commandSet: Int
      get() = bytes[9].toInt() and 0xff

    val command: Int
      get() = bytes[10].toInt() and 0xff

    val data: ByteArray
      get() = bytes.copyOfRange(HEADER, bytes.size)

    val isDdm: Boolean
      get() = !isReply && commandSet == DDM_COMMAND_SET

    companion object {
      const val HEADER = 11

      /** The next packet on [input], or null at the end of the stream. */
      fun read(input: DataInputStream): Packet? {
        val length =
          try {
            input.readInt()
          } catch (_: EOFException) {
            return null
          }
        if (length < HEADER || length > 64 * 1024 * 1024) {
          throw IOException("bad JDWP packet length $length")
        }
        val bytes = ByteArray(length)
        ByteBuffer.wrap(bytes).putInt(length)
        input.readFully(bytes, 4, length - 4)
        return Packet(bytes)
      }

      /** A reply to [id], with [error] and [data]. */
      fun reply(id: Int, data: ByteArray = ByteArray(0), error: Int = 0): Packet {
        val buffer = ByteBuffer.allocate(HEADER + data.size)
        buffer.putInt(HEADER + data.size).putInt(id).put(FLAG_REPLY.toByte())
        buffer.putShort(error.toShort()).put(data)
        return Packet(buffer.array())
      }

      /** A command packet (the tests' debugger side). */
      fun command(id: Int, commandSet: Int, command: Int, data: ByteArray = ByteArray(0)): Packet {
        val buffer = ByteBuffer.allocate(HEADER + data.size)
        buffer.putInt(HEADER + data.size).putInt(id).put(0)
        buffer.put(commandSet.toByte()).put(command.toByte()).put(data)
        return Packet(buffer.array())
      }
    }
  }

  /** What ddmlib's `HELO` learns about the process, for [Ddm.reply]. */
  data class Process(
    val pid: Int,
    val packageName: String,
    val abi: String,
    /** The VM's own identification, as ART's `HELO` gives `java.vm.name` and version. */
    val vmIdent: String =
      "${System.getProperty("java.vm.name")} v${System.getProperty("java.vm.version")} " +
        "(the simulator's host JVM)",
  )

  /** DDM chunks (`type`, `length`, payload), as ART's `DdmServer` answers them. */
  object Ddm {
    const val HELO = "HELO"
    const val FEAT = "FEAT"

    /** The chunks [data] carries: each type and payload. */
    fun chunks(data: ByteArray): List<Pair<String, ByteArray>> = buildList {
      val buffer = ByteBuffer.wrap(data)
      while (buffer.remaining() >= 8) {
        val type = ByteArray(4).also(buffer::get).toString(Charsets.US_ASCII)
        val length = buffer.int
        if (length < 0 || length > buffer.remaining()) break
        add(type to ByteArray(length).also(buffer::get))
      }
    }

    fun chunk(type: String, payload: ByteArray): ByteArray =
      ByteBuffer.allocate(8 + payload.size)
        .put(type.toByteArray(Charsets.US_ASCII))
        .putInt(payload.size)
        .put(payload)
        .array()

    /**
     * The reply to a DDM request: `HELO` with the process's identity (the fields ddmlib's
     * `HandleHello` reads, in order: protocol version, pid, VM identity, app name, user id, ABI,
     * JVM flags, native-debuggable, package name), `FEAT` with no features, and an empty reply to
     * anything else (heap, thread and allocation tracking the simulator does not offer).
     */
    fun reply(request: ByteArray, process: Process): ByteArray {
      val (type, _) = chunks(request).firstOrNull() ?: return ByteArray(0)
      return when (type) {
        HELO -> chunk(HELO, hello(process))
        FEAT -> chunk(FEAT, ByteBuffer.allocate(4).putInt(0).array())
        else -> ByteArray(0)
      }
    }

    fun hello(process: Process): ByteArray {
      val out = ByteArrayOutputStream()
      fun int(value: Int) = out.write(ByteBuffer.allocate(4).putInt(value).array())
      fun utf16(value: String) = out.write(value.toByteArray(Charsets.UTF_16BE))
      int(1) // DDM protocol version
      int(process.pid)
      int(process.vmIdent.length)
      int(process.packageName.length)
      utf16(process.vmIdent)
      utf16(process.packageName)
      int(0) // user id
      int(process.abi.length)
      utf16(process.abi)
      val jvmFlags = ""
      int(jvmFlags.length)
      utf16(jvmFlags)
      out.write(0) // not native-debuggable
      int(process.packageName.length)
      utf16(process.packageName)
      return out.toByteArray()
    }
  }

  /**
   * One `jdwp:<pid>` stream bridged to the JVM's JDWP agent on [port]. The handshake passes through
   * as it is; then each packet from the debugger goes to the JVM, except DDM commands, which are
   * answered here from [process]. Each whole packet is written under one lock, so a DDM reply never
   * lands inside a packet the JVM sent.
   *
   * [onDebugger] runs once, at the first packet that is not DDM: ddmlib keeps a DDM-only connection
   * to every debuggable process, so the handshake alone does not mean a debugger, as ART does not
   * count one until a real JDWP command arrives.
   */
  class Proxy(
    private val port: Int,
    private val process: Process,
    private val onDebugger: () -> Unit = {},
    private val log: (String) -> Unit = {},
  ) {
    /**
     * Serves one debugger connection, [hostIn] and [hostOut] being the debugger's side. When the
     * JVM's side ends (the JVM exits, or drops the debugger), [closeHost] ends the debugger's, so
     * it sees EOF and [hostIn] stops blocking: an adb stream's [hostOut] does not close it.
     */
    fun run(hostIn: InputStream, hostOut: OutputStream, closeHost: () -> Unit = hostOut::close) {
      val socket = connect() ?: return
      socket.use {
        val vmIn = DataInputStream(socket.getInputStream().buffered())
        val vmOut = socket.getOutputStream()
        val hostData = DataInputStream(hostIn)
        val writeLock = Any()
        fun toHost(bytes: ByteArray) =
          synchronized(writeLock) {
            hostOut.write(bytes)
            hostOut.flush()
          }

        // The handshake, debugger first.
        val hello = ByteArray(HANDSHAKE.size)
        try {
          hostData.readFully(hello)
        } catch (_: EOFException) {
          return
        }
        if (!hello.contentEquals(HANDSHAKE)) {
          log("jdwp: not a JDWP handshake")
          return
        }
        vmOut.write(hello)
        vmOut.flush()
        // A JVM serves one debugger at a time: a second one is not answered.
        socket.soTimeout = 10_000
        val answer = ByteArray(HANDSHAKE.size)
        try {
          vmIn.readFully(answer)
        } catch (e: IOException) {
          log("jdwp: the JVM did not answer the handshake (another debugger attached?)")
          return
        }
        socket.soTimeout = 0
        toHost(answer)

        val pump =
          Thread(
              {
                try {
                  while (true) {
                    val packet = Packet.read(vmIn) ?: break
                    toHost(packet.bytes)
                  }
                } catch (_: IOException) {
                  // Either side closed.
                } finally {
                  runCatching { socket.close() }
                  runCatching(closeHost)
                }
              },
              "jdwp-vm-$port",
            )
            .apply {
              isDaemon = true
              start()
            }
        var debugger = false
        try {
          while (true) {
            val packet = Packet.read(hostData) ?: break
            if (packet.isDdm) {
              val reply =
                if (packet.command == DDM_CHUNK)
                  Packet.reply(packet.id, Ddm.reply(packet.data, process))
                else Packet.reply(packet.id, error = NOT_IMPLEMENTED)
              toHost(reply.bytes)
              continue
            }
            if (!debugger && !packet.isReply) {
              debugger = true
              runCatching(onDebugger)
            }
            vmOut.write(packet.bytes)
            vmOut.flush()
          }
        } catch (_: IOException) {
          // Either side closed.
        } finally {
          runCatching { socket.close() }
          runCatching { pump.join(1_000) }
        }
      }
    }

    /**
     * The agent's port. It accepts one connection and listens again only once that one has gone, a
     * moment after a debugger detaches, so a refused connection is retried for a few seconds.
     */
    private fun connect(): Socket? {
      val deadline = System.currentTimeMillis() + 5_000
      while (true) {
        try {
          // Not inside the socket's apply: there `port` would be Socket.getPort(), 0.
          val address = InetSocketAddress(LOOPBACK, port)
          return Socket(java.net.Proxy.NO_PROXY).apply {
            connect(address, 5_000)
            tcpNoDelay = true
          }
        } catch (e: IOException) {
          if (System.currentTimeMillis() > deadline) {
            log("jdwp: cannot reach the JVM's agent on $port: $e")
            return null
          }
          Thread.sleep(100)
        }
      }
    }

    private companion object {
      /** JDWP's `NOT_IMPLEMENTED` error. */
      const val NOT_IMPLEMENTED = 99
    }
  }

  /** `track-jdwp`'s message: the pids, each on a line, behind adb's four-hex-digit length. */
  fun trackJdwp(pids: List<Long>): ByteArray {
    val body = pids.joinToString("") { "$it\n" }
    return (String.format("%04x", body.length) + body).toByteArray(Charsets.US_ASCII)
  }

  /**
   * `track-app`'s message: an `AppProcesses` protobuf (adb's `app_processes.proto`: each
   * `ProcessEntry` a `pid`, `debuggable`, `profileable` and `architecture`), behind adb's
   * four-hex-digit length.
   */
  fun trackApp(pids: List<Long>, architecture: String): ByteArray {
    val message = ByteArrayOutputStream()
    for (pid in pids) {
      val entry = ByteArrayOutputStream()
      entry.write(0x08)
      varint(entry, pid)
      entry.write(0x10) // debuggable
      entry.write(1)
      val arch = architecture.toByteArray()
      entry.write(0x22)
      varint(entry, arch.size.toLong())
      entry.write(arch)
      message.write(0x0a)
      varint(message, entry.size().toLong())
      entry.writeTo(message)
    }
    val bytes = message.toByteArray()
    return String.format("%04x", bytes.size).toByteArray(Charsets.US_ASCII) + bytes
  }

  private fun varint(out: OutputStream, value: Long) {
    var v = value
    while (v and 0x7fL.inv() != 0L) {
      out.write(((v and 0x7f) or 0x80).toInt())
      v = v ushr 7
    }
    out.write(v.toInt())
  }
}
