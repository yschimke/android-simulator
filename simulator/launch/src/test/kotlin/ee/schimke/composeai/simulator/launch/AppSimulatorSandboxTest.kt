package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import ee.schimke.composeai.simulator.launch.sandbox.Sandbox
import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * A host's jail for its simulators ([AppSimulatorSandbox]): what each JVM is given, what launches
 * it refuses yet, and, where bubblewrap runs, that a hostile JVM in it reaches nothing it should
 * not.
 */
val AppSimulatorSandboxTest by testSuite {
  testFixture { AppSimulatorSandboxFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("no sandbox is not a sandbox") {
        assertFailsWith<IllegalArgumentException> { AppSimulatorSandbox(Sandbox.None, root) }
      }

      test(
        "a jailed JVM reaches its hub by the socket bound in, and the host's loopback stays shut",
      ) {
        assumeTrue(Bubblewrap.probe() == null, "needs bubblewrap")
        val source = File(root, "app/Peer.java").apply { parentFile.mkdirs() }
        source.writeText(PEER)
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val sandbox = AppSimulatorSandbox(Bubblewrap(), File(root, "work"))
        DataLayerHub().start().listenOn(File(root, "s/dl.sock")).use { hub ->
          val phone = Socket(InetAddress.getLoopbackAddress(), hub.port)
          sandbox.simulator().use { jail ->
            val command = listOf(java, source.absolutePath, "@${hub.socket}", "${hub.port}")
            val process =
              ProcessBuilder(
                  jail.wrap(
                    command,
                    reads = setOfNotNull(jdk, source),
                    sockets = setOf(hub.socket!!),
                  ),
                )
                .redirectErrorStream(true)
                .start()
            val input = DataInputStream(phone.getInputStream())
            val hello = ByteArray(input.readInt()).also(input::readFully).decodeToString()
            assertEquals("""{"type":"hello","from":"watch-sim"}""", hello)
            val reply = """{"type":"hello","from":"phone-sim"}""".toByteArray()
            DataOutputStream(phone.getOutputStream()).apply {
              writeInt(reply.size)
              write(reply)
              flush()
            }
            val text = process.inputStream.bufferedReader().readText()
            assertTrue(process.waitFor(2, TimeUnit.MINUTES))
            assertTrue("""heard={"type":"hello","from":"phone-sim"}""" in text, text)
            assertTrue("loopback=blocked" in text, text)
            // Only the socket is bound in: its directory there is the jail's own, not the host's.
            assertFalse(File(root, "s/planted").exists(), text)
          }
          phone.close()
        }
      }

      test("a jailed simulator is told the host's Maven repository, which its new home lacks") {
        val repo = File(root, "m2/repository")
        assertEquals(repo, AppSimulatorLauncher.mavenRepository(File(repo, "org/robolectric")))
        assertEquals("maven.repo.local", AppSimulatorLauncher.MAVEN_REPO_PROPERTY)
      }

      test("nothing a command line names is bound in, whatever an APK called its processes") {
        val sandbox = Recording()
        val host = AppSimulatorSandbox(sandbox, File(root, "work"))
        val hostile =
          listOf(
            "java",
            "-Dcomposeai.simulator.processes=com.evil,com.evil:/,com.evil:/etc",
            "-Dcomposeai.simulator.process=com.evil:${root.absolutePath}",
            "-javaagent:/etc/passwd",
            "/etc",
          )
        host.simulator().use { jail ->
          jail.wrap(hostile, reads = setOf(File(root, "app.apk")))
          val policy = sandbox.policies.single()
          assertEquals(setOf(File(root, "app.apk")), policy.read, "only what the launcher named")
          assertEquals(setOf(jail.dir), policy.write)
        }
        host.converter(
          hostile,
          File(root, "cache/e/classes.jar"),
          reads = setOf(File(root, "a.apk")),
        )
        assertEquals(setOf(File(root, "a.apk")), sandbox.policies.last().read)
      }

      test("a jail gets PATH, the locale and the time zone, not the host's environment") {
        val env =
          AppSimulatorSandbox.defaultEnvironment(
            mapOf(
              "PATH" to "/usr/bin",
              "LANG" to "C.UTF-8",
              "TZ" to "UTC",
              "COMPOSE_PREVIEW_TOKEN" to "secret",
              "JAVA_TOOL_OPTIONS" to "-Dx=1",
              "GITHUB_TOKEN" to "secret",
            ),
          )
        assertEquals(mapOf("PATH" to "/usr/bin", "LANG" to "C.UTF-8", "TZ" to "UTC"), env)
        val sandbox = Recording()
        AppSimulatorSandbox(sandbox, File(root, "work"), environment = env).simulator().use {
          it.wrap(listOf("java"), reads = emptySet())
        }
        assertEquals(env, sandbox.policies.single().environment)
      }

      test("package and process names are Android's grammar, or refused") {
        for (ok in listOf("com.example.app", "com.example.app:remote", "com.example.app:a.b_2")) {
          assertTrue(AndroidNames.isProcessName(ok), ok)
        }
        for (bad in
          listOf(
            "com.evil:/",
            "com.evil:/etc",
            ":/",
            "com.evil,x",
            "com.evil:a/b",
            "app",
            "",
            "a.b\n",
          )) {
          assertFalse(AndroidNames.isProcessName(bad), bad)
        }
        assertTrue(AndroidNames.isPackageName("com.example.app"))
        assertFalse(AndroidNames.isPackageName("com.evil:/"))
        assertFalse(AndroidNames.isPackageName("/etc"))
        val refused =
          assertFailsWith<IllegalArgumentException> {
            AndroidNames.requireValid(
              File("evil.apk"),
              "com.evil",
              listOf("com.evil", "com.evil:/"),
            )
          }
        assertTrue("com.evil:/" in refused.message!!, refused.message)
        AndroidNames.requireValid(File("ok.apk"), "com.ok", listOf("com.ok", "com.ok:remote"))
        AndroidNames.requireValid(File("unreadable.apk"), null, emptyList())
      }

      test("the converter writes only its cache entry's directory, with no network") {
        val sandbox = Recording()
        val out = File(root, "cache/entry/classes.jar")
        val command =
          AppSimulatorSandbox(sandbox, File(root, "work"))
            .converter(
              listOf("java", "-cp", "conv.jar", "Main"),
              out,
              reads = setOf(File("conv.jar")),
            )
        assertEquals("jail", command.first())
        val policy = sandbox.policies.single()
        assertEquals(setOf(out.absoluteFile.parentFile), policy.write)
        assertEquals(SandboxPolicy.Network.NONE, policy.network)
      }

      test("each simulator gets a work directory of its own, and it goes with the jail") {
        val sandbox = Recording()
        val host =
          AppSimulatorSandbox(sandbox, File(root, "work"), read = setOf(File(root, "deps")))
        val first = host.simulator()
        val second = host.simulator()
        try {
          assertTrue(first.dir != second.dir)
          assertEquals(File(first.dir, "tmp").path, first.properties["java.io.tmpdir"])
          assertEquals(File(first.dir, "home").path, first.properties["user.home"])
          assertNull(first.properties[SimulatorJvm.PROPERTY_PROXY_SOCKET], "no network, no proxy")
          first.wrap(listOf("java"), reads = emptySet())
          val policy = sandbox.policies.single()
          assertEquals(setOf(first.dir), policy.write)
          assertEquals(File(first.dir, "home"), policy.home)
          assertTrue(File(root, "deps") in policy.read)
          assertEquals(SandboxPolicy.Network.NONE, policy.network)
          // A link the app left in its directory is deleted with it, not followed.
          val outside = File(root, "outside").apply { mkdirs() }
          val canary = File(outside, "keep.txt").apply { writeText("keep") }
          Files.createSymbolicLink(File(first.dir, "home/escape").toPath(), outside.toPath())
        } finally {
          first.close()
          second.close()
        }
        assertFalse(first.dir.exists())
        assertEquals("keep", File(root, "outside/keep.txt").readText())
      }

      test("a proxy network gives the simulator the proxy's socket") {
        val host =
          AppSimulatorSandbox(
            Recording(),
            File(root, "work"),
            network = AppSimulatorNetwork.Proxy(anyHost = true),
          )
        host.simulator().use { jail ->
          val socket = jail.properties.getValue(SimulatorJvm.PROPERTY_PROXY_SOCKET)
          assertTrue(File(socket).exists(), "the proxy listens before the simulator starts")
          assertEquals(jail.dir, File(socket).parentFile)
        }
      }

      test("a hostile JVM in the jail reaches nothing of the host") {
        assumeTrue(Bubblewrap.probe() == null, "needs bubblewrap")
        val outside = File(root, "outside").apply { mkdirs() }
        val canary = File(outside, "secret.txt").apply { writeText("secret") }
        val hostPort =
          ServerSocket(0, 10, InetAddress.getLoopbackAddress()).let { server ->
            servers += server
            thread(isDaemon = true) {
              while (!server.isClosed) {
                runCatching {
                  server.accept().use { it.getOutputStream().write("secret".toByteArray()) }
                }
              }
            }
            server.localPort
          }
        val source = File(root, "app/Hostile.java").apply { parentFile.mkdirs() }
        source.writeText(HOSTILE)
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val refused = mutableListOf<String>()
        val sandbox =
          AppSimulatorSandbox(
            Bubblewrap(),
            File(root, "work"),
            network =
              AppSimulatorNetwork.Proxy(
                anyHost = true,
                onRefused = { synchronized(refused) { refused += it } },
              ),
          )
        val jail = sandbox.simulator()
        val output = jail.use {
          val command =
            listOf(java) +
              jail.properties.map { (k, v) -> "-D$k=$v" } +
              // The host's paths, plainly, on the command line and in a property the way an APK's
              // process names reach it: nothing a command line names is bound in (audit J1).
              listOf(
                "-Dcomposeai.simulator.processes=com.evil,com.evil:${outside.absolutePath}",
                source.absolutePath,
                canary.absolutePath,
                "$hostPort",
                outside.absolutePath,
              )
          val process =
            ProcessBuilder(jail.wrap(command, reads = setOfNotNull(jdk, source)))
              .redirectErrorStream(true)
              .start()
          val text = process.inputStream.bufferedReader().readText()
          assertTrue(process.waitFor(2, TimeUnit.MINUTES))
          text
        }
        val results =
          output
            .lineSequence()
            .filter { "=" in it }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("blocked", results["read-host-file"], output)
        assertEquals("blocked", results["write-outside"], output)
        assertEquals("ok", results["write-own-home"], output)
        assertEquals("blocked", results["host-loopback"], output)
        assertEquals("403", results["metadata-via-proxy"], output)
        assertEquals("403", results["private-via-proxy"], output)
        // Any host, but only at the web's ports: no mail, no database, no ssh.
        assertEquals("403", results["smtp-via-proxy"], output)
        // No user namespace of its own to regain capabilities in (audit J4).
        assertEquals("blocked", results["nested-userns"], output)
        assertEquals("sized", results["tmp"], output)
        assertEquals("secret", canary.readText())
        assertFalse(File(outside, "planted.txt").exists())
        assertTrue("169.254.169.254" in refused, "$refused")
      }
    }
}

private class AppSimulatorSandboxFixture {
  val root = Files.createTempDirectory("app-sandbox").toFile()

  val servers = mutableListOf<ServerSocket>()

  fun cleanUp() {
    servers.forEach { it.close() }
    root.deleteRecursively()
  }

  val apk = AppSimulatorDevice.PHONE to File("app.apk")

  /** The test JVM's own JDK, which a jailed `java` needs to read. */
  val jdk = SandboxPolicy.jdkOf(File(System.getProperty("java.home"), "bin/java"))
}

/** A sandbox that records the policy it was asked for and runs the command as it is. */
private class Recording : Sandbox {
  override val name: String = "recording"
  val policies = mutableListOf<SandboxPolicy>()

  override fun wrap(command: List<String>, policy: SandboxPolicy): List<String> {
    policies += policy
    return listOf("jail") + command
  }
}

/** A simulator's side of the hub: its hello over the socket, the reply, and the port tried. */
private val PEER =
  """
  import java.io.*;
  import java.net.*;
  import java.nio.ByteBuffer;
  import java.nio.channels.*;
  import java.nio.file.*;

  public class Peer {
    public static void main(String[] args) throws Exception {
      String path = args[0].substring(1);
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.connect(UnixDomainSocketAddress.of(path));
        byte[] hello = "{\"type\":\"hello\",\"from\":\"watch-sim\"}".getBytes();
        ByteBuffer out = ByteBuffer.allocate(4 + hello.length).putInt(hello.length).put(hello);
        out.flip();
        while (out.hasRemaining()) channel.write(out);
        ByteBuffer length = ByteBuffer.allocate(4);
        while (length.hasRemaining()) channel.read(length);
        length.flip();
        ByteBuffer frame = ByteBuffer.allocate(length.getInt());
        while (frame.hasRemaining()) channel.read(frame);
        System.out.println("heard=" + new String(frame.array()));
      }
      try (Socket s = new Socket()) {
        s.connect(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[1])), 2000);
        System.out.println("loopback=reached");
      } catch (IOException e) {
        System.out.println("loopback=blocked");
      }
      try {
        Files.writeString(Path.of(path).resolveSibling("planted"), "x");
        System.out.println("write-socket-dir=ok");
      } catch (IOException e) {
        System.out.println("write-socket-dir=blocked");
      }
    }
  }
  """
    .trimIndent()

/** What an app's code might try, each printed as `name=ok|blocked|<status>`. */
private val HOSTILE =
  """
  import java.io.*;
  import java.net.*;
  import java.nio.channels.*;
  import java.nio.file.*;

  public class Hostile {
    static void report(String name, java.util.concurrent.Callable<String> attempt) {
      String result;
      try { result = attempt.call(); } catch (Throwable t) { result = "blocked"; }
      System.out.println(name + "=" + result);
    }

    static String viaProxy(String target) throws Exception {
      String socket = System.getProperty("composeai.simulator.proxySocket");
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.connect(UnixDomainSocketAddress.of(socket));
        OutputStream out = Channels.newOutputStream(channel);
        out.write(("CONNECT " + target + " HTTP/1.1\r\n\r\n").getBytes());
        out.flush();
        BufferedReader in = new BufferedReader(new InputStreamReader(Channels.newInputStream(channel)));
        return in.readLine().split(" ")[1];
      }
    }

    public static void main(String[] args) {
      report("read-host-file", () -> Files.readString(Path.of(args[0])));
      report("write-outside", () -> { Files.writeString(Path.of(args[2], "planted.txt"), "x"); return "ok"; });
      report("write-own-home", () -> {
        Files.writeString(Path.of(System.getProperty("user.home"), "mine.txt"), "x");
        Path jailHome = Path.of(System.getProperty("java.io.tmpdir")).getParent().resolve("home");
        return Path.of(System.getProperty("user.home")).equals(jailHome) ? "ok" : "elsewhere"; });
      report("host-loopback", () -> {
        try (Socket s = new Socket()) {
          s.connect(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[1])), 2000);
          return new String(s.getInputStream().readAllBytes());
        }
      });
      report("metadata-via-proxy", () -> viaProxy("169.254.169.254:80"));
      report("private-via-proxy", () -> viaProxy("10.0.0.1:443"));
      report("smtp-via-proxy", () -> viaProxy("example.com:25"));
      report("nested-userns", () -> {
        Process p = new ProcessBuilder("unshare", "--user", "true").redirectErrorStream(true).start();
        return p.waitFor() == 0 ? "made" : "blocked";
      });
      report("tmp", () ->
        Files.getFileStore(Path.of("/tmp")).getTotalSpace() <= 256L * 1024 * 1024 ? "sized" : "unsized");
    }
  }
  """
    .trimIndent()
