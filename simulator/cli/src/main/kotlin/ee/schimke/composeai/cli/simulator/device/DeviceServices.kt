package ee.schimke.composeai.cli.simulator.device

import ee.schimke.composeai.cli.simulator.device.AdbWire.ShellV2
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The services the virtual device's adb transport opens, by name, as `adbd`'s `service_to_fd`
 * dispatches them. Supports `shell:`, `shell,v2:`, `exec:`, `abb_exec:`, `sync:`, `tcp:` and
 * `localabstract:` (for `adb forward`), `reverse:` (for `adb reverse`), `reboot:`, `root:`,
 * `unroot:`, `remount:`, `track-jdwp:` / `track-app:` (the simulator JVM's pid), and `jdwp:<pid>`
 * (its debugger).
 */
internal class DeviceServices(private val device: VirtualDevice) : AutoCloseable {

  private val sync = SyncService(device.storage)
  private val reverseForwards = ConcurrentHashMap<String, ReverseForward>()

  override fun close() {
    // A snapshot that tolerates a transport's disconnect hook removing an entry meanwhile: Kotlin's
    // toList() reads size and then the iterator, and threw NoSuchElementException in that window.
    val entries = ArrayList(reverseForwards.values)
    reverseForwards.clear()
    entries.forEach { it.close() }
  }

  fun resolve(name: String): AdbService? {
    // adb opens these without a colon. `adb jdwp` opens `jdwp`: the pids as lines, unframed.
    if (name == "jdwp" || name == "track-jdwp" || name == "track-app") {
      return AdbService { track(name, it) }
    }
    val colon = name.indexOf(':')
    if (colon < 0) return null
    val service = name.substring(0, colon)
    val argument = name.substring(colon + 1)
    return when {
      service == "shell" -> AdbService { shellV1(argument, it) }
      service.startsWith("shell,") -> {
        val options = service.split(',').drop(1)
        if ("v2" in options) AdbService { shellV2(argument, "pty" in options, it) }
        else AdbService { shellV1(argument, it) }
      }
      service == "exec" ->
        AdbService { stream ->
          device.shell.run(
            argument,
            stream.input,
            ShellOutput(stream.output, stream.output, stream::isClosed),
          )
        }
      service == "abb_exec" ->
        AdbService { stream ->
          val args = argument.split('\u0000').filter { it.isNotEmpty() }
          val line =
            if (args.firstOrNull() == "package")
              (listOf("pm") + args.drop(1)).joinToString(" ") { quote(it) }
            else (listOf("cmd") + args).joinToString(" ") { quote(it) }
          device.shell.run(
            line,
            stream.input,
            ShellOutput(stream.output, stream.output, stream::isClosed),
          )
        }
      service == "sync" -> sync
      service == "tcp" -> {
        val port = argument.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        Forward { connectTcp(port) }
      }
      service in LOCAL_SOCKETS -> Forward { connectLocal(name) }
      service == "reverse" -> AdbService { stream -> reverse(argument, stream) }
      service == "reboot" -> AdbService { device.reboot() }
      service == "root" -> AdbService { it.write("adbd is already running as root\n") }
      service == "unroot" -> AdbService { it.write("adbd not running as root\n") }
      service == "remount" ->
        AdbService { it.write("remount is not supported: the simulator has no system partition\n") }
      service == "track-jdwp" || service == "track-app" ->
        AdbService { stream -> track(service, stream) }
      service == "jdwp" -> {
        val pid = argument.toLongOrNull() ?: return null
        val simulator = device.debuggable(pid) ?: return null
        AdbService { stream -> jdwp(simulator, stream) }
      }
      else -> null
    }
  }

  /**
   * `track-jdwp:` / `track-app:` — the debuggable processes, sent at once and again whenever they
   * change (an install or reboot starts a new simulator JVM), until the host closes the stream.
   */
  private fun track(service: String, stream: AdbDeviceServer.AdbStream) {
    val closed = java.util.concurrent.atomic.AtomicBoolean()
    Thread(
        {
          runCatching { while (stream.input.read() >= 0) Unit }
          closed.set(true)
        },
        "adb-$service-in",
      )
      .apply {
        isDaemon = true
        start()
      }
    var sent: List<Long>? = null
    var version = -1
    try {
      while (!closed.get() && !device.exit.isDone) {
        val now = device.processesVersion
        if (now != version) {
          version = now
          val pids = device.debuggablePids()
          if (pids != sent) {
            sent = pids
            stream.write(
              when (service) {
                "jdwp" -> pids.joinToString("") { "$it\n" }.toByteArray()
                "track-jdwp" -> Jdwp.trackJdwp(pids)
                else -> Jdwp.trackApp(pids, if (device.abi() == "arm64-v8a") "arm64" else "x86_64")
              },
            )
          }
        }
        Thread.sleep(100)
      }
    } catch (_: IOException) {
      // The host went away.
    }
  }

  /** `jdwp:<pid>` — the simulator JVM's JDWP agent, behind [Jdwp.Proxy]. */
  private fun jdwp(simulator: SimulatorLink, stream: AdbDeviceServer.AdbStream) {
    val port = simulator.jdwpPort ?: return
    var counted = false
    try {
      Jdwp.Proxy(
          port,
          device.jdwpProcess(simulator),
          onDebugger = {
            counted = true
            device.debuggers.incrementAndGet()
            device.log("jdwp: a debugger attached to ${simulator.pid}")
          },
          log = device.log,
        )
        .run(stream.input, stream.output, closeHost = stream::close)
    } finally {
      if (counted) device.debuggers.decrementAndGet()
    }
  }

  /** An `adb forward` stream, bridged to what [connect] reaches and refused when that is null. */
  private inner class Forward(private val connect: () -> Peer?) : AdbService {
    override fun accept(): AdbService? {
      val peer = connect() ?: return null
      return AdbService { stream -> bridge(peer, stream) }
    }

    override fun run(stream: AdbDeviceServer.AdbStream) {
      accept()?.run(stream)
    }
  }

  /** `tcp:<port>` — a loopback socket on [port], null when nothing listens there. */
  private fun connectTcp(port: Int): Peer? {
    val socket = Socket()
    return try {
      socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 2_000)
      socket.tcpNoDelay = true
      Peer.of(socket)
    } catch (e: IOException) {
      device.log("adb tcp:$port connect failed: ${e.message}")
      runCatching { socket.close() }
      null
    }
  }

  /** `localabstract:<name>` — a server on a local socket of the device's, null when none. */
  private fun connectLocal(name: String): Peer? =
    try {
      val path = localSocket("find", name) ?: throw IOException("no server listens on it")
      Peer.of(SocketChannel.open(UnixDomainSocketAddress.of(path)))
    } catch (e: IOException) {
      device.log("adb $name connect failed: ${e.message}")
      null
    } catch (e: SimulatorLink.SimulatorError) {
      device.log("adb $name connect failed: ${e.message}")
      null
    }

  /** The host's file for the local socket [name], which the simulator keeps; null when none. */
  private fun localSocket(op: String, name: String): String? =
    (device
        .simulator()
        .request("localSocket", "op" to JsonPrimitive(op), "name" to JsonPrimitive(name))["path"]
        as? JsonPrimitive)
      ?.contentOrNull

  /**
   * `reverse:<command>` — implements AOSP `adbd`'s reverse-forward service:
   * `forward:[norebind:]<remote>;<local>`, `list-forward`, `killforward:<remote>`, and
   * `killforward-all`.
   */
  private fun reverse(command: String, stream: AdbDeviceServer.AdbStream) {
    when {
      command.startsWith("forward:") -> {
        var spec = command.removePrefix("forward:")
        val norebind = spec.startsWith("norebind:")
        if (norebind) spec = spec.removePrefix("norebind:")
        val sep = spec.indexOf(';')
        if (sep <= 0 || sep == spec.lastIndex) {
          stream.write(adbFail("bad forward spec '$spec'"))
          return
        }
        val remote = spec.substring(0, sep)
        val local = spec.substring(sep + 1)
        if (remote.substringBefore(':') in LOCAL_SOCKETS) {
          reverseLocal(remote, local, norebind, stream)
          return
        }
        if (!remote.startsWith("tcp:")) {
          stream.write(
            adbFail(
              "unsupported reverse remote '$remote' (tcp:<port> and local sockets are supported)",
            ),
          )
          return
        }
        val requestedPort =
          remote.removePrefix("tcp:").toIntOrNull()?.takeIf { it in 0..65535 }
            ?: run {
              stream.write(adbFail("invalid reverse port in '$remote'"))
              return
            }
        if (requestedPort != 0 && norebind && reverseForwards.containsKey(remote)) {
          stream.write(adbFail("cannot rebind existing socket"))
          return
        }
        if (requestedPort != 0) {
          reverseForwards.remove(remote)?.close()
        }
        val server =
          try {
            ServerSocket(requestedPort, 50, InetAddress.getLoopbackAddress())
          } catch (e: IOException) {
            stream.write(adbFail("cannot bind $remote: ${e.message}"))
            return
          }
        val boundRemote = "tcp:${server.localPort}"
        val entry =
          ReverseForward(boundRemote, local, stream.connection, server) { Peer.of(server.accept()) }
        reverseForwards.put(boundRemote, entry)?.close()
        entry.start()
        if (requestedPort == 0) {
          val portText = server.localPort.toString()
          stream.write("OKAY" + String.format("%04x", portText.length) + portText)
        } else {
          stream.write("OKAY")
        }
      }
      command == "list-forward" -> {
        val body =
          reverseForwards.values.joinToString("") { "${it.hostPrefix} ${it.remote} ${it.local}\n" }
        stream.write(String.format("%04x", body.length) + body)
      }
      command.startsWith("killforward:") -> {
        val remote = command.removePrefix("killforward:")
        val removed = reverseForwards.remove(remote)
        if (removed == null) {
          stream.write(adbFail("listener '$remote' not found"))
        } else {
          removed.close()
          stream.write("OKAY")
        }
      }
      command == "killforward-all" -> {
        close()
        stream.write("OKAY")
      }
      else -> stream.write(adbFail("unknown reverse command '$command'"))
    }
  }

  /** `adb reverse localabstract:<name>`: listens where the device's `LocalSocket` connects. */
  private fun reverseLocal(
    remote: String,
    local: String,
    norebind: Boolean,
    stream: AdbDeviceServer.AdbStream,
  ) {
    if (norebind && reverseForwards.containsKey(remote)) {
      stream.write(adbFail("cannot rebind existing socket"))
      return
    }
    reverseForwards.remove(remote)?.close()
    val server =
      try {
        val path = localSocket("reserve", remote) ?: throw IOException("no socket")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
          bind(UnixDomainSocketAddress.of(path))
        }
      } catch (e: IOException) {
        stream.write(adbFail("cannot bind $remote: ${e.message}"))
        return
      } catch (e: SimulatorLink.SimulatorError) {
        stream.write(adbFail("cannot bind $remote: ${e.message}"))
        return
      }
    val release = AutoCloseable {
      server.close()
      localSocket("release", remote)
    }
    val entry =
      ReverseForward(remote, local, stream.connection, release) { Peer.of(server.accept()) }
    reverseForwards.put(remote, entry)?.close()
    entry.start()
    stream.write("OKAY")
  }

  /** The device's end of a bridged stream: a socket of either kind. */
  private class Peer(
    val input: InputStream,
    val output: OutputStream,
    private val closing: AutoCloseable,
  ) : AutoCloseable by closing {
    companion object {
      fun of(socket: Socket) = Peer(socket.getInputStream(), socket.getOutputStream(), socket)

      /** Not `Channels`' streams, of which Java 17's reads and writes wait for each other. */
      fun of(channel: SocketChannel) =
        Peer(
          object : InputStream() {
            override fun read(): Int {
              val one = ByteArray(1)
              return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int =
              channel.read(ByteBuffer.wrap(b, off, len))
          },
          object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))

            override fun write(b: ByteArray, off: Int, len: Int) {
              val buffer = ByteBuffer.wrap(b, off, len)
              while (buffer.hasRemaining()) channel.write(buffer)
            }
          },
          channel,
        )
    }
  }

  private inner class ReverseForward(
    val remote: String,
    val local: String,
    private val connection: AdbDeviceServer.Connection,
    private val server: AutoCloseable,
    private val accept: () -> Peer,
  ) : AutoCloseable {
    @Volatile private var closed = false
    val hostPrefix: String = "host-1"
    private var disconnectHook: AutoCloseable? = null

    fun start() {
      disconnectHook = connection.onClose {
        if (reverseForwards.remove(remote, this)) {
          close()
        }
      }
      Thread(
          {
            while (!closed) {
              val client =
                try {
                  accept()
                } catch (_: IOException) {
                  break
                }
              // Here, not on its thread: the host's connections come in the order the device's did,
              // which scrcpy tells its video socket from its control one by.
              val remoteStream = connection.openRemote(local)
              if (remoteStream == null) {
                runCatching { client.close() }
                continue
              }
              Thread(
                  {
                    try {
                      bridge(client, remoteStream)
                    } finally {
                      remoteStream.close()
                    }
                  },
                  "adb-reverse-$remote",
                )
                .apply {
                  isDaemon = true
                  start()
                }
            }
          },
          "adb-reverse-accept-$remote",
        )
        .apply {
          isDaemon = true
          start()
        }
    }

    override fun close() {
      closed = true
      disconnectHook?.let { runCatching { it.close() } }
      disconnectHook = null
      runCatching { server.close() }
    }
  }

  private fun bridge(peer: Peer, stream: AdbDeviceServer.AdbStream) {
    val pumpOut =
      Thread(
          {
            try {
              val buf = ByteArray(32 * 1024)
              val input = peer.input
              while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) stream.write(buf.copyOf(n))
              }
            } catch (_: IOException) {
              // Socket or stream closed.
            } finally {
              runCatching { peer.close() }
              stream.close()
            }
          },
          "adb-bridge-out",
        )
        .apply {
          isDaemon = true
          start()
        }
    try {
      val buf = ByteArray(32 * 1024)
      val out = peer.output
      while (true) {
        val n = stream.input.read(buf)
        if (n < 0) break
        if (n > 0) {
          out.write(buf, 0, n)
          out.flush()
        }
      }
    } catch (_: IOException) {
      // Socket or stream closed.
    } finally {
      runCatching { peer.close() }
      runCatching { pumpOut.join(1_000) }
    }
  }

  private fun adbFail(message: String): String =
    "FAIL" + String.format("%04x", message.length) + message

  /** `shell:` — stdout and stderr on the one stream, no exit code; interactive when empty. */
  private fun shellV1(command: String, stream: AdbDeviceServer.AdbStream) {
    val out = ShellOutput(stream.output, stream.output, stream::isClosed)
    if (command.isBlank()) interactive(stream.input, out)
    else device.shell.run(command, stream.input, out)
  }

  /** `shell,v2:` — the shell protocol: packets on both directions, and an exit packet last. */
  private fun shellV2(command: String, pty: Boolean, stream: AdbDeviceServer.AdbStream) {
    val stdin = ShellV2Input(stream.input)
    val stdout = PacketOutput(stream, ShellV2.STDOUT)
    // A pty has one output, as a terminal does.
    val stderr = if (pty) stdout else PacketOutput(stream, ShellV2.STDERR)
    val out = ShellOutput(stdout, stderr, stream::isClosed)
    val exit =
      if (command.isBlank()) interactive(stdin, out) else device.shell.run(command, stdin, out)
    stdout.flush()
    stderr.flush()
    stream.write(ShellV2.packet(ShellV2.EXIT, byteArrayOf(exit.toByte())))
  }

  /** A shell with a prompt, echoing what is typed as a terminal on a pty does. */
  internal fun interactive(terminal: InputStream, session: ShellOutput): Int {
    // A foreground command writes from its own thread: one lock keeps its output, the prompt's
    // echo and the packets they are buffered into whole.
    val out = locked(session)
    val prompt = "${device.config.serial}:/ $ "
    val input = Typed(terminal)
    out.write(prompt.toByteArray())
    out.stdout.flush()
    val line = StringBuilder()
    var exit = 0
    while (true) {
      val c = input.read()
      if (c < 0 || (c == 4 && line.isEmpty())) return exit
      when (c) {
        '\r'.code,
        '\n'.code -> {
          out.write("\r\n".toByteArray())
          val text = line.toString().trim()
          line.clear()
          if (text == "exit") return exit
          if (text.isNotEmpty()) exit = foreground(text, prompt, input, out)
          else out.write(prompt.toByteArray())
        }
        0x7f,
        0x08 ->
          if (line.isNotEmpty()) {
            line.setLength(line.length - 1)
            out.write("\b \b".toByteArray())
          }
        3 -> {
          line.clear()
          out.write("^C\r\n$prompt".toByteArray())
        }
        else ->
          if (c >= 0x20) {
            line.append(c.toChar())
            out.write(byteArrayOf(c.toByte()))
          }
      }
      out.stdout.flush()
    }
  }

  /**
   * Runs [text] as the terminal's foreground command: what is typed while it runs is its stdin, and
   * Ctrl-C (or Ctrl-D) ends that stdin after handing it the `0x03` (`0x04`), as an interrupt ends
   * `logcat` or `screenrecord` on a device. The command reads its own [Keys], never the terminal:
   * when it ends they close, so a reader it leaves behind cannot take the prompt's keys, and what
   * it did not read (lines pasted or piped after it) goes back to the prompt in order. The
   * command's thread writes the next [prompt] as it ends, since this one is waiting for a key.
   */
  private fun foreground(text: String, prompt: String, input: Typed, out: ShellOutput): Int {
    val keys = Keys()
    val unread = java.util.concurrent.CompletableFuture<List<Int>>()
    val done = java.util.concurrent.CompletableFuture<Int>()
    val interrupted = java.util.concurrent.atomic.AtomicBoolean()
    val terminal = crlf(ShellOutput(out.stdout, out.stderr, out.hungUp, interrupted::get))
    Thread(
        {
          val code = runCatching {
            device.shell.run(text, keys, terminal)
          }
            .getOrElse {
              out.write("${it.message ?: it}\r\n".toByteArray())
              1
            }
          // An interrupt was the command's; the rest of what it left is the prompt's.
          unread.complete(keys.drain().filter { it >= 0 && it != 3 && it != 4 })
          // Written before it is done: the prompt's thread then returns to a quiet output.
          out.write(prompt.toByteArray())
          out.stdout.flush()
          done.complete(code)
        },
        "shell-foreground",
      )
      .apply {
        isDaemon = true
        start()
      }
    var late: Int? = null
    while (!done.isDone) {
      val c = input.read()
      if (done.isDone) {
        // The command ended while this waited for a key: the key is the prompt's.
        late = c
        break
      }
      if (!keys.offer(c)) {
        // The command ended (and gave back its keys) just as this one came: the prompt's too.
        late = c
        break
      }
      if (c < 0) break
      if (c == 3 || c == 4) {
        if (c == 3) {
          out.write("^C\r\n".toByteArray())
          interrupted.set(true)
        }
        out.stdout.flush()
        keys.offer(-1)
      }
    }
    val code = done.get()
    input.unread(unread.get() + listOfNotNull(late?.takeIf { it >= 0 }))
    return code
  }

  /** The terminal's keys, with those a foreground command left unread put back first. */
  private class Typed(private val terminal: InputStream) {
    private val pending = ArrayDeque<Int>()
    private var ended = false

    fun read(): Int =
      pending.removeFirstOrNull()
        ?: if (ended) -1 else terminal.read().also { if (it < 0) ended = true }

    fun unread(keys: List<Int>) {
      pending.addAll(0, keys)
    }
  }

  /** A foreground command's stdin: the keys typed while it runs, `-1` ending them. */
  private class Keys : InputStream() {
    private val lock = Object()
    private val queue = ArrayDeque<Int>()
    private var ended = false
    private var closed = false

    /** Queues [c] for the command; false once it has ended and [drain]ed them. */
    fun offer(c: Int): Boolean =
      synchronized(lock) {
        if (closed) return false
        queue.addLast(c)
        lock.notifyAll()
        true
      }

    override fun read(): Int {
      synchronized(lock) {
        while (!ended && !closed && queue.isEmpty()) lock.wait()
        if (ended || closed) return -1
        val c = queue.removeFirst()
        if (c < 0) ended = true
        return c
      }
    }

    /** The keys typed so far, once there is one: a line reaches the command when it is entered. */
    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      synchronized(lock) {
        val first = read()
        if (first < 0) return -1
        b[off] = first.toByte()
        var count = 1
        while (count < len && !closed && (queue.firstOrNull() ?: -1) >= 0) {
          b[off + count++] = queue.removeFirst().toByte()
        }
        return count
      }
    }

    /** Ends the keys for good, returning those still queued. */
    fun drain(): List<Int> =
      synchronized(lock) {
        closed = true
        lock.notifyAll()
        queue.toList().also { queue.clear() }
      }
  }

  /** [out] with every write and flush, to either stream, under one lock. */
  private fun locked(out: ShellOutput): ShellOutput {
    val lock = Any()
    fun wrap(target: OutputStream) =
      object : OutputStream() {
        override fun write(b: Int) = synchronized(lock) { target.write(b) }

        override fun write(b: ByteArray, off: Int, len: Int) =
          synchronized(lock) { target.write(b, off, len) }

        override fun flush() = synchronized(lock) { target.flush() }
      }
    return ShellOutput(wrap(out.stdout), wrap(out.stderr), out.hungUp, out.interrupted)
  }

  /** A terminal in raw mode wants `\r\n`. */
  private fun crlf(out: ShellOutput): ShellOutput {
    fun wrap(target: OutputStream) =
      object : OutputStream() {
        override fun write(b: Int) {
          if (b == '\n'.code) target.write('\r'.code)
          target.write(b)
        }
      }
    return ShellOutput(wrap(out.stdout), wrap(out.stderr), out.hungUp, out.interrupted)
  }

  /** Buffers one stream's output into shell-protocol packets. */
  private class PacketOutput(private val stream: AdbDeviceServer.AdbStream, private val id: Int) :
    OutputStream() {
    private val buffer = ByteArrayOutputStream()

    override fun write(b: Int) {
      buffer.write(b)
      if (buffer.size() >= 32 * 1024) flush()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
      buffer.write(b, off, len)
      if (buffer.size() >= 32 * 1024) flush()
    }

    override fun flush() {
      if (buffer.size() == 0) return
      stream.write(ShellV2.packet(id, buffer.toByteArray()))
      buffer.reset()
    }
  }

  /** The stdin packets of the shell protocol, as a stream; ends at `CLOSE_STDIN`. */
  private class ShellV2Input(private val raw: InputStream) : InputStream() {
    private val reader = LeReader(raw)
    private var current = ByteArray(0)
    private var at = 0
    private var ended = false

    override fun read(): Int {
      val one = ByteArray(1)
      return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      while (at >= current.size) {
        if (ended) return -1
        val id =
          try {
            reader.bytes(1)[0].toInt()
          } catch (_: java.io.EOFException) {
            ended = true
            return -1
          }
        val data = reader.bytes(reader.int())
        when (id) {
          ShellV2.STDIN -> {
            current = data
            at = 0
          }
          ShellV2.CLOSE_STDIN -> ended = true
          else -> Unit // window size changes
        }
      }
      val n = minOf(len, current.size - at)
      System.arraycopy(current, at, b, off, n)
      at += n
      return n
    }
  }

  private companion object {
    /** adb's names for a local socket, by where its name is. */
    val LOCAL_SOCKETS = setOf("localabstract", "localreserved", "localfilesystem")

    /** Quotes an `abb_exec` argument back into a shell word. */
    fun quote(arg: String): String =
      if (arg.isNotEmpty() && arg.all { it.isLetterOrDigit() || it in "-_./:=,+@%" }) arg
      else "'" + arg.replace("'", "'\\''") + "'"
  }
}
