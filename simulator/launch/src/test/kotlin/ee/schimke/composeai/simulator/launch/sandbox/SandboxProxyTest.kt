package ee.schimke.composeai.simulator.launch.sandbox

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.net.ServerSocket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [SandboxProxy] on a Unix socket, against servers on this machine's loopback, with no upstream
 * proxy: a tunnel carries both ways at once (as a TLS handshake needs), a plain request is
 * forwarded in origin form, and a host off the allow list is refused and reported.
 */
val SandboxProxyTest by testSuite {
  testFixture { SandboxProxyFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("a tunnel carries a conversation in both directions") {
        // Ping-pong, as a TLS handshake goes: the server waits for each line before it answers.
        val port = server { s ->
          val input = s.getInputStream().bufferedReader()
          val output = s.getOutputStream()
          repeat(3) {
            val line = input.readLine() ?: return@server
            output.write("pong $line\n".toByteArray())
            output.flush()
          }
        }
        // The test's servers are on this machine's loopback: the app reaches them as 10.0.2.2.
        SandboxProxy(File(dir, "p.sock"), hostPorts = setOf(port), proxies = null).start().use {
          proxy ->
          client(proxy.socket).use { channel ->
            val input = ChannelStreams.input(channel).bufferedReader()
            val output = ChannelStreams.output(channel)
            output.write(
              "CONNECT 10.0.2.2:$port HTTP/1.1\r\nHost: 10.0.2.2:$port\r\n\r\n".toByteArray(),
            )
            assertTrue(input.readLine().startsWith("HTTP/1.1 200"))
            assertEquals("", input.readLine())
            for (i in 1..3) {
              output.write("ping $i\n".toByteArray())
              assertEquals("pong ping $i", input.readLine())
            }
          }
          assertEquals(1L, proxy.hosts.getValue("10.0.2.2").connections)
        }
      }

      test("a plain request goes to the origin in origin form") {
        val seen = CopyOnWriteArrayList<String>()
        val port = server { s ->
          val head = SandboxProxy.readHead(s.getInputStream()) ?: return@server
          seen += head.lineSequence().first()
          s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray())
        }
        SandboxProxy(File(dir, "q.sock"), hostPorts = setOf(port), proxies = null).start().use {
          proxy ->
          client(proxy.socket).use { channel ->
            ChannelStreams.output(channel)
              .write(
                "GET http://10.0.2.2:$port/path?q=1 HTTP/1.1\r\nHost: 10.0.2.2\r\nProxy-Connection: keep-alive\r\n\r\n"
                  .toByteArray(),
              )
            channel.shutdownOutput()
            val response = ChannelStreams.input(channel).readBytes().decodeToString()
            assertTrue(response.startsWith("HTTP/1.1 200 OK"), response)
            assertTrue(response.endsWith("ok"))
          }
        }
        assertEquals(listOf("GET /path?q=1 HTTP/1.1"), seen)
      }

      test("a host off the allow list is refused, and reported") {
        val blocked = CopyOnWriteArrayList<String>()
        SandboxProxy(
            File(dir, "r.sock"),
            allow = setOf("example.com"),
            onBlocked = { blocked += it },
            proxies = null,
          )
          .start()
          .use { proxy ->
            assertTrue(proxy.allows("api.example.com"))
            assertTrue(proxy.allows("EXAMPLE.com."))
            assertTrue(!proxy.allows("notexample.com"))
            client(proxy.socket).use { channel ->
              ChannelStreams.output(channel)
                .write("CONNECT tracker.example.net:443 HTTP/1.1\r\n\r\n".toByteArray())
              val reply = ChannelStreams.input(channel).bufferedReader().readLine()
              assertTrue(reply.startsWith("HTTP/1.1 403"), reply)
            }
            assertEquals(1L, proxy.hosts.getValue("tracker.example.net").refused)
          }
        assertEquals(listOf("tracker.example.net"), blocked)
      }

      test("a second request on the connection never reaches the host's proxy") {
        // The host's own proxy, recording each request line it is sent on the connection.
        val seen = CopyOnWriteArrayList<String>()
        val upstream = server { s ->
          val input = s.getInputStream()
          while (true) {
            val head = SandboxProxy.readHead(input) ?: break
            seen += head.lineSequence().first()
            val connection = head.lineSequence().filter { it.startsWith("Connection:") }.toList()
            seen += connection
            s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
            // As a proxy does when asked: the connection ends with the response.
            if ("Connection: close" in connection) break
          }
        }
        val viaUpstream =
          object : java.net.ProxySelector() {
            override fun select(uri: java.net.URI) =
              listOf(
                java.net.Proxy(
                  java.net.Proxy.Type.HTTP,
                  java.net.InetSocketAddress("127.0.0.1", upstream),
                ),
              )

            override fun connectFailed(
              uri: java.net.URI,
              sa: java.net.SocketAddress,
              e: java.io.IOException,
            ) = Unit
          }
        SandboxProxy(File(dir, "s.sock"), allow = setOf("allowed.test"), proxies = viaUpstream)
          .start()
          .use { proxy ->
            client(proxy.socket).use { channel ->
              ChannelStreams.output(channel)
                .write(
                  ("GET http://allowed.test/ HTTP/1.1\r\nHost: allowed.test\r\nConnection: keep-alive\r\n\r\n" +
                      "GET http://denied.test/ HTTP/1.1\r\nHost: denied.test\r\n\r\n")
                    .toByteArray(),
                )
              val response = ChannelStreams.input(channel).readBytes().decodeToString()
              assertTrue(response.startsWith("HTTP/1.1 200 OK"), response)
            }
          }
        assertEquals(listOf("GET http://allowed.test/ HTTP/1.1", "Connection: close"), seen)
      }

      test("a response that ends when the server closes ends for the client") {
        val port = server { s ->
          SandboxProxy.readHead(s.getInputStream())
          // HTTP/1.0, no length: the body ends when the connection does.
          s.getOutputStream().write("HTTP/1.0 200 OK\r\n\r\nall of it".toByteArray())
        }
        SandboxProxy(File(dir, "t.sock"), hostPorts = setOf(port), proxies = null).start().use {
          proxy ->
          client(proxy.socket).use { channel ->
            ChannelStreams.output(channel)
              .write("GET http://10.0.2.2:$port/ HTTP/1.0\r\nHost: x\r\n\r\n".toByteArray())
            // The client keeps its side open, as an app's client does while it reads.
            val read =
              java.util.concurrent.CompletableFuture.supplyAsync {
                ChannelStreams.input(channel).readBytes().decodeToString()
              }
            val response = read.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(response.endsWith("all of it"), response)
          }
        }
      }

      test("a request body is passed on whole, by its length or its chunks") {
        val out = java.io.ByteArrayOutputStream()
        SandboxProxy.copyBody(
          listOf("Content-Length: 5"),
          "hello and then more".byteInputStream(),
          out,
        )
        assertEquals("hello", out.toString())
        val chunked = java.io.ByteArrayOutputStream()
        val body = "5\r\nhello\r\n0\r\n\r\nGET http://next/ HTTP/1.1\r\n\r\n"
        SandboxProxy.copyBody(listOf("Transfer-Encoding: chunked"), body.byteInputStream(), chunked)
        assertEquals("5\r\nhello\r\n0\r\n\r\n", chunked.toString())
      }

      test("the host's own loopback is refused under every name, and an unlisted host port") {
        val port = server { s ->
          s.getOutputStream().write("HTTP/1.0 200 OK\r\n\r\nsecret".toByteArray())
        }
        val blocked = CopyOnWriteArrayList<String>()
        SandboxProxy(
            File(dir, "u.sock"),
            hostPorts = setOf(1),
            onBlocked = { blocked += it },
            proxies = null,
          )
          .start()
          .use { proxy ->
            for (target in
              listOf(
                "127.0.0.1:$port",
                "localhost:$port",
                "[::1]:$port",
                "0.0.0.0:$port",
                "10.0.2.2:$port",
              )) {
              client(proxy.socket).use { channel ->
                ChannelStreams.output(channel)
                  .write("CONNECT $target HTTP/1.1\r\n\r\n".toByteArray())
                val reply = ChannelStreams.input(channel).bufferedReader().readLine()
                assertTrue(reply.startsWith("HTTP/1.1 403"), "$target: $reply")
              }
            }
            client(proxy.socket).use { channel ->
              ChannelStreams.output(channel)
                .write("GET http://127.0.0.1:$port/ HTTP/1.0\r\nHost: x\r\n\r\n".toByteArray())
              val reply = ChannelStreams.input(channel).readBytes().decodeToString()
              assertTrue(reply.startsWith("HTTP/1.1 403") && "secret" !in reply, reply)
            }
          }
        assertEquals(6, blocked.size)
        assertEquals("[2001:db8::1]:443", SandboxProxy.authority("2001:db8::1", 443))
        assertEquals("example.com:443", SandboxProxy.authority("example.com", 443))
        assertTrue(SandboxProxy.isLoopback("LOCALHOST."))
        assertTrue(!SandboxProxy.isLoopback("example.com"))
        assertTrue(!SandboxProxy.isLoopback("192.168.1.10"), "the LAN stays reachable")
      }

      test("a server's proxy refuses private, link-local and metadata addresses, by number") {
        val blocked = CopyOnWriteArrayList<String>()
        SandboxProxy(
            File(dir, "n.sock"),
            onBlocked = { blocked += it },
            proxies = null,
            blockPrivateNetworks = true,
          )
          .start()
          .use { proxy ->
            for (target in
              listOf(
                "169.254.169.254:80",
                "10.1.2.3:443",
                "172.16.0.1:443",
                "192.168.1.10:443",
                "100.64.0.1:443",
                "[fd00::1]:443",
                "[fe80::1]:443",
                "[::ffff:10.0.0.1]:443",
              )) {
              client(proxy.socket).use { channel ->
                ChannelStreams.output(channel)
                  .write("CONNECT $target HTTP/1.1\r\n\r\n".toByteArray())
                val reply = ChannelStreams.input(channel).bufferedReader().readLine()
                assertTrue(reply.startsWith("HTTP/1.1 403"), "$target: $reply")
              }
            }
            client(proxy.socket).use { channel ->
              ChannelStreams.output(channel)
                .write(
                  "GET http://169.254.169.254/latest/meta-data/ HTTP/1.0\r\nHost: x\r\n\r\n"
                    .toByteArray(),
                )
              val reply = ChannelStreams.input(channel).readBytes().decodeToString()
              assertTrue(reply.startsWith("HTTP/1.1 403"), reply)
            }
          }
        assertEquals(9, blocked.size)
      }

      test("what counts as private") {
        fun private(address: String) =
          SandboxProxy.isPrivate(java.net.InetAddress.getByName(address))
        for (address in
          listOf(
            "10.0.0.1",
            "172.31.255.255",
            "192.168.0.1",
            "169.254.169.254",
            "100.127.0.1",
            "0.0.0.0",
            "224.0.0.1",
            "fd12::1",
            "fe80::1",
            // Reserved, benchmarking, protocol and documentation blocks, and the broadcast address.
            "192.0.0.1",
            "198.18.0.1",
            "203.0.113.5",
            "240.0.0.1",
            "255.255.255.255",
            // IPv6 that a gateway turns into IPv4 (NAT64, 6to4, Teredo), IPv4-compatible, and
            // documentation and discard (audit F-10).
            "64:ff9b::a9fe:a9fe",
            "64:ff9b:1::1",
            "2002:a9fe:a9fe::1",
            "2001:0:4136:e378::1",
            "::a9fe:a9fe",
            "2001:db8::1",
            "100::1",
          )) {
          assertTrue(private(address), address)
        }
        for (address in listOf("8.8.8.8", "100.128.0.1", "172.32.0.1", "2001:4860:4860::8888")) {
          assertTrue(!private(address), address)
        }
        assertTrue(SandboxProxy.isPrivateLiteral("169.254.169.254"))
        assertTrue(
          !SandboxProxy.isPrivateLiteral("metadata.google.internal"),
          "names are resolved later",
        )
      }

      test(
        "through the host's proxy, a server's proxy sends only checked addresses, and refuses unresolved names",
      ) {
        // The host's own proxy: records each request head, answers a tunnel, then the request in
        // it.
        val heads = CopyOnWriteArrayList<String>()
        val upstream = server { s ->
          val input = s.getInputStream()
          val connect = SandboxProxy.readHead(input) ?: return@server
          heads += connect.lineSequence().first()
          s.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
          val request = SandboxProxy.readHead(input) ?: return@server
          heads += request.lineSequence().first()
          s.getOutputStream().write("HTTP/1.0 200 OK\r\n\r\nhello".toByteArray())
        }
        val selector =
          object : java.net.ProxySelector() {
            override fun select(uri: java.net.URI) =
              listOf(
                java.net.Proxy(
                  java.net.Proxy.Type.HTTP,
                  java.net.InetSocketAddress("127.0.0.1", upstream),
                ),
              )

            override fun connectFailed(
              uri: java.net.URI,
              sa: java.net.SocketAddress,
              e: java.io.IOException,
            ) {}
          }
        SandboxProxy(File(dir, "h.sock"), proxies = selector, blockPrivateNetworks = true)
          .start()
          .use { proxy ->
            client(proxy.socket).use { channel ->
              ChannelStreams.output(channel)
                .write("CONNECT internal-only.invalid:443 HTTP/1.1\r\n\r\n".toByteArray())
              val reply = ChannelStreams.input(channel).bufferedReader().readLine()
              assertTrue(reply.startsWith("HTTP/1.1 403"), reply)
            }
            assertTrue(heads.isEmpty(), "an unresolved name never reaches the host's proxy: $heads")
            client(proxy.socket).use { channel ->
              ChannelStreams.output(channel)
                .write("GET http://8.8.8.8/status HTTP/1.0\r\nHost: 8.8.8.8\r\n\r\n".toByteArray())
              val reply = ChannelStreams.input(channel).readBytes().decodeToString()
              assertTrue(reply.endsWith("hello"), reply)
            }
          }
        // Plain HTTP tunnels too, to the address, and the request in the tunnel is origin-form.
        assertEquals(listOf("CONNECT 8.8.8.8:80 HTTP/1.1", "GET /status HTTP/1.0"), heads.toList())
      }

      test("a server's proxy reaches allowed hosts only at the ports it names") {
        SandboxProxy(File(dir, "p.sock"), proxies = null, ports = setOf(80, 443)).start().use {
          proxy ->
          for (target in listOf("example.com:25", "example.com:22", "example.com:5432")) {
            client(proxy.socket).use { channel ->
              ChannelStreams.output(channel).write("CONNECT $target HTTP/1.1\r\n\r\n".toByteArray())
              val reply = ChannelStreams.input(channel).bufferedReader().readLine()
              assertTrue(reply.startsWith("HTTP/1.1 403"), "$target: $reply")
            }
          }
        }
      }

      test("a plain request carries the host asked for, not the client's Host") {
        val seen = CopyOnWriteArrayList<String>()
        val port = server { s ->
          val head = SandboxProxy.readHead(s.getInputStream()) ?: return@server
          seen += head.lineSequence().filter { it.startsWith("Host:", ignoreCase = true) }
          s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
        }
        SandboxProxy(File(dir, "h.sock"), hostPorts = setOf(port), proxies = null).start().use {
          proxy ->
          client(proxy.socket).use { channel ->
            ChannelStreams.output(channel)
              .write(
                "GET http://10.0.2.2:$port/ HTTP/1.1\r\nHost: other-tenant.example\r\n\r\n"
                  .toByteArray(),
              )
            channel.shutdownOutput()
            ChannelStreams.input(channel).readBytes()
          }
        }
        assertEquals(listOf("Host: 10.0.2.2:$port"), seen)
      }

      test("the hosts recorded are bounded, however many names the app asks for") {
        SandboxProxy(File(dir, "n.sock"), allow = setOf("example.com"), proxies = null)
          .start()
          .use { proxy ->
            repeat(SandboxProxy.MAX_HOSTS + 50) { i ->
              client(proxy.socket).use { channel ->
                ChannelStreams.output(channel)
                  .write("CONNECT h$i.example.net:443 HTTP/1.1\r\n\r\n".toByteArray())
                ChannelStreams.input(channel).bufferedReader().readLine()
              }
            }
            assertEquals(SandboxProxy.MAX_HOSTS + 1, proxy.hosts.size)
            assertEquals(50L, proxy.hosts.getValue(SandboxProxy.OTHER_HOSTS).refused)
            // A name longer than DNS allows is not a host at all.
            client(proxy.socket).use { channel ->
              ChannelStreams.output(channel)
                .write("CONNECT ${"a".repeat(300)}.com:443 HTTP/1.1\r\n\r\n".toByteArray())
              val reply = ChannelStreams.input(channel).bufferedReader().readLine()
              assertTrue(reply.startsWith("HTTP/1.1 400"), reply)
            }
          }
      }

      test("this machine's own addresses are refused to a server's proxy") {
        val own =
          java.net.NetworkInterface.networkInterfaces()
            .toList()
            .flatMap { it.inetAddresses().toList() }
            .filterNot { it.isLoopbackAddress }
        for (address in own) assertTrue(SandboxProxy.isLocalInterface(address), "$address")
        assertTrue(!SandboxProxy.isLocalInterface(java.net.InetAddress.getByName("8.8.8.8")))
      }

      test("with an upstream, every tunnel goes through it by name, and nothing resolves here") {
        val seen = CopyOnWriteArrayList<String>()
        val upstream = egress(seen)
        // blockPrivateNetworks resolves every name itself without an upstream; with one it must
        // not:
        // a guest has no DNS, and `nowhere.invalid` resolves nowhere.
        SandboxProxy(
            File(dir, "u.sock"),
            allow = setOf("nowhere.invalid"),
            proxies = null,
            blockPrivateNetworks = true,
            ports = setOf(443),
            upstream = upstream,
          )
          .start()
          .use { proxy ->
            client(proxy.socket).use { channel ->
              val out = ChannelStreams.output(channel)
              val reader = ChannelStreams.input(channel).bufferedReader()
              out.write("CONNECT api.nowhere.invalid:443 HTTP/1.1\r\n\r\n".toByteArray())
              assertEquals("HTTP/1.1 200 Connection Established", reader.readLine())
              reader.readLine()
              out.write("hello\n".toByteArray())
              assertEquals("echo hello", reader.readLine())
            }
            assertEquals(1L, proxy.hosts["api.nowhere.invalid"]?.connections)
          }
        assertEquals(listOf("CONNECT api.nowhere.invalid:443 HTTP/1.1"), seen.toList())
      }

      test("with approvals, a host off the list waits for an answer, and a grant lets it through") {
        val seen = CopyOnWriteArrayList<String>()
        val upstream = egress(seen)
        val asked = CopyOnWriteArrayList<HostApprovals.Request>()
        val approvals = HostApprovals(onRequest = { asked += it }, waitMs = 10_000)
        SandboxProxy(
            File(dir, "a.sock"),
            proxies = null,
            blockPrivateNetworks = true,
            ports = setOf(443),
            upstream = upstream,
            approvals = approvals,
          )
          .start()
          .use { proxy ->
            // An empty list, asking: nothing is open unasked.
            assertTrue(!proxy.allows("api.example.test"))
            fun ask(target: String): String =
              client(proxy.socket).use { channel ->
                ChannelStreams.output(channel)
                  .write("CONNECT $target HTTP/1.1\r\n\r\n".toByteArray())
                ChannelStreams.input(channel).bufferedReader().readLine().orEmpty()
              }
            val reply =
              java.util.concurrent.CompletableFuture.supplyAsync { ask("api.example.test:443") }
            // The connection waits while the question is out.
            val deadline = System.currentTimeMillis() + 5_000
            while (asked.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertEquals(listOf(HostApprovals.Request("api.example.test", 443)), asked.toList())
            assertTrue(!reply.isDone, "waiting for the answer")
            approvals.grant("example.test")
            val answered = reply.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(answered.startsWith("HTTP/1.1 200"), answered)
            // The grant covers the domain's other names, asked once each: never.
            assertTrue(ask("cdn.example.test:443").startsWith("HTTP/1.1 200"))
            assertEquals(1, asked.size)
            // Never a port off the list, nor a private address, whatever is granted; nor asked
            // about.
            assertTrue(ask("api.example.test:25").startsWith("HTTP/1.1 403"))
            assertTrue(ask("10.0.0.5:443").startsWith("HTTP/1.1 403"))
            // A deny refuses at once, and outranks its parent's grant.
            approvals.deny("ads.example.test")
            assertTrue(ask("ads.example.test:443").startsWith("HTTP/1.1 403"))
            assertEquals(1, asked.size)
          }
        assertEquals(
          listOf("CONNECT api.example.test:443 HTTP/1.1", "CONNECT cdn.example.test:443 HTTP/1.1"),
          seen.toList(),
        )
      }

      test("with approvals, an unanswered host is refused when its wait ends and stays pending") {
        val approvals = HostApprovals(waitMs = 50)
        SandboxProxy(File(dir, "w.sock"), proxies = null, approvals = approvals).start().use { proxy
          ->
          client(proxy.socket).use { channel ->
            ChannelStreams.output(channel)
              .write("CONNECT slow.example.test:443 HTTP/1.1\r\n\r\n".toByteArray())
            val input = ChannelStreams.input(channel).bufferedReader()
            assertTrue(input.readLine().startsWith("HTTP/1.1 403"))
            assertTrue(input.readText().contains("waiting for approval"))
          }
          assertEquals(
            HostApprovals.State.PENDING,
            approvals.decisions.getValue("slow.example.test").state,
          )
          assertEquals(1L, proxy.hosts.getValue("slow.example.test").refused)
        }
      }

      test("with an upstream, the allow list and ports are still checked here first") {
        val seen = CopyOnWriteArrayList<String>()
        val upstream = egress(seen)
        SandboxProxy(
            File(dir, "v.sock"),
            allow = setOf("allowed.test", "refused.test"),
            proxies = null,
            blockPrivateNetworks = true,
            ports = setOf(443),
            upstream = upstream,
          )
          .start()
          .use { proxy ->
            fun ask(target: String): String =
              client(proxy.socket).use { channel ->
                ChannelStreams.output(channel)
                  .write("CONNECT $target HTTP/1.1\r\n\r\n".toByteArray())
                ChannelStreams.input(channel).bufferedReader().readLine().orEmpty()
              }
            assertTrue(ask("elsewhere.test:443").startsWith("HTTP/1.1 403"), "off the list")
            assertTrue(ask("allowed.test:25").startsWith("HTTP/1.1 403"), "off the ports")
            assertTrue(ask("10.0.0.5:443").startsWith("HTTP/1.1 403"), "a private literal")
            assertTrue(ask("refused.test:443").startsWith("HTTP/1.1 403"), "the upstream's refusal")
            assertEquals(1L, proxy.hosts["refused.test"]?.refused)
          }
        // Only the one the list allows reached the upstream.
        assertEquals(listOf("CONNECT refused.test:443 HTTP/1.1"), seen.toList())
      }

      test("with an upstream, a plain request is tunnelled to port 80 and sent in origin form") {
        val seen = CopyOnWriteArrayList<String>()
        val upstream = egress(seen)
        SandboxProxy(
            File(dir, "w.sock"),
            allow = setOf("allowed.test"),
            proxies = null,
            upstream = upstream,
          )
          .start()
          .use { proxy ->
            client(proxy.socket).use { channel ->
              ChannelStreams.output(channel)
                .write(
                  "GET http://allowed.test/path?q=1 HTTP/1.1\r\nHost: allowed.test\r\n\r\n"
                    .toByteArray(),
                )
              // The echo answers the request line, as the origin server would see it.
              val reader = ChannelStreams.input(channel).bufferedReader()
              assertEquals("echo GET /path?q=1 HTTP/1.1", reader.readLine())
            }
          }
        assertEquals(listOf("CONNECT allowed.test:80 HTTP/1.1"), seen.toList())
      }

      test(
        "bare-LF smuggling and invalid hosts are rejected with 400 before allowlist or upstream",
      ) {
        val seen = CopyOnWriteArrayList<String>()
        val upstream = egress(seen)
        SandboxProxy(
            File(dir, "smuggle.sock"),
            allow = setOf("allowed.test"),
            proxies = null,
            upstream = upstream,
          )
          .start()
          .use { proxy ->
            fun raw(request: String): String =
              client(proxy.socket).use { channel ->
                ChannelStreams.output(channel).write(request.toByteArray())
                ChannelStreams.input(channel).bufferedReader().readLine().orEmpty()
              }

            assertTrue(
              raw("CONNECT evil.test:443\n.allowed.test:443 HTTP/1.1\r\nHost: allowed.test\r\n\r\n")
                .startsWith("HTTP/1.1 400"),
              "bare LF in CONNECT target",
            )
            assertTrue(
              raw("CONNECT evil.test\t.allowed.test:443 HTTP/1.1\r\nHost: allowed.test\r\n\r\n")
                .startsWith("HTTP/1.1 400"),
              "control char in CONNECT target",
            )
            assertTrue(
              raw("CONNECT evil.test:443@allowed.test:443 HTTP/1.1\r\nHost: allowed.test\r\n\r\n")
                .startsWith("HTTP/1.1 400"),
              "invalid DNS characters in host",
            )
          }
        assertEquals(emptyList(), seen.toList())

        assertTrue(SandboxProxy.isValidHost("api.allowed.test"))
        assertTrue(SandboxProxy.isValidHost("EXAMPLE.com."))
        assertTrue(SandboxProxy.isValidHost("10.0.2.2"))
        assertTrue(SandboxProxy.isValidHost("2001:db8::1"))
        assertTrue(!SandboxProxy.isValidHost("evil.test\n.allowed.test"))
        assertTrue(!SandboxProxy.isValidHost("evil.test\r.allowed.test"))
        assertTrue(!SandboxProxy.isValidHost("evil.test .allowed.test"))
        assertTrue(!SandboxProxy.isValidHost("evil.test:443"))
        assertTrue(!SandboxProxy.isValidHost("-bad.example.com"))
        assertTrue(!SandboxProxy.isValidHost("bad..example.com"))
      }
    }
}

private class SandboxProxyFixture {
  val dir = Files.createTempDirectory("proxy").toFile()

  val servers = mutableListOf<ServerSocket>()

  fun cleanUp() {
    servers.forEach { it.close() }
    dir.deleteRecursively()
  }

  /** A loopback server answering each connection with [respond]. */
  fun server(respond: (java.net.Socket) -> Unit): Int {
    val server = ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress())
    servers += server
    thread(isDaemon = true) {
      while (!server.isClosed) {
        val socket = runCatching { server.accept() }.getOrNull() ?: break
        thread(isDaemon = true) { socket.use(respond) }
      }
    }
    return server.localPort
  }

  fun client(socket: File): SocketChannel =
    SocketChannel.open(StandardProtocolFamily.UNIX).apply {
      connect(UnixDomainSocketAddress.of(socket.toPath()))
    }

  /**
   * An egress proxy on a Unix socket, as a guest's bridge to its host is: records each request
   * line, refuses `refused.test` with 403, and otherwise tunnels to an echo that answers each line.
   */
  fun egress(seen: MutableList<String>): File {
    val path = File(dir, "egress.sock")
    val server =
      java.nio.channels.ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
        bind(UnixDomainSocketAddress.of(path.toPath()))
      }
    thread(isDaemon = true) {
      while (server.isOpen) {
        val channel = runCatching { server.accept() }.getOrNull() ?: break
        thread(isDaemon = true) {
          channel.use {
            val input = ChannelStreams.input(it)
            val output = ChannelStreams.output(it)
            val head = SandboxProxy.readHead(input) ?: return@thread
            val line = head.lineSequence().first()
            seen += line
            if (line.startsWith("CONNECT refused.test")) {
              output.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".toByteArray())
              return@thread
            }
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            output.flush()
            val reader = input.bufferedReader()
            while (true) {
              val next = reader.readLine() ?: break
              output.write("echo $next\n".toByteArray())
              output.flush()
            }
          }
        }
      }
    }
    return path
  }
}
