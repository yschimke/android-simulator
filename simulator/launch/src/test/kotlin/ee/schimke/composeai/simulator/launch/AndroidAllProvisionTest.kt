package ee.schimke.composeai.simulator.launch

import com.google.common.truth.Truth.assertThat
import ee.schimke.composeai.simulator.launch.AndroidAllProvision.Response
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AndroidAllProvisionTest {
  @get:Rule val temp = TemporaryFolder()

  private val fileName = "android-all-instrumented-17-robolectric-16653203-i7.jar"
  private val path = "org/robolectric/android-all-instrumented/17-robolectric-16653203-i7/$fileName"
  private val jar = "the jar".toByteArray()
  private val sha512 =
    MessageDigest.getInstance("SHA-512").digest(jar).joinToString("") { "%02x".format(it) }

  private val mirror = RobolectricRepository.GOOGLE_MIRROR
  private val central = RobolectricRepository.MAVEN_CENTRAL

  /** Serves [jar] from the repositories in [serving]; [status] overrides a URL's answer. */
  private class FakeHttp(
    val files: Map<String, ByteArray>,
    val status: (url: String, attempt: Int) -> Int? = { _, _ -> null },
    val retryAfter: Long? = null,
  ) : AndroidAllProvision.Http {
    val requests = mutableListOf<String>()

    override fun get(url: String): Response {
      requests += url
      val attempt = requests.count { it == url }
      status(url, attempt)?.let {
        return Response(it, retryAfter, null)
      }
      val body = files[url] ?: return Response(404, null, null)
      return Response(200, null, body.inputStream())
    }
  }

  private fun served(vararg repositories: String) =
    repositories
      .flatMap {
        listOf("$it/$path" to jar, "$it/$path.sha512" to "$sha512  $fileName".toByteArray())
      }
      .toMap()

  private val sleeps = mutableListOf<Long>()
  private val logs = mutableListOf<String>()

  private fun provision(
    http: AndroidAllProvision.Http,
    dir: File = temp.root.resolve("deps"),
    mavenLocal: File? = null,
    repositories: List<String> = listOf(mirror, central),
  ) =
    AndroidAllProvision.provision(
      fileName = fileName,
      dir = dir,
      mavenLocal = mavenLocal,
      repositories = repositories,
      http = http,
      sleep = { sleeps += it },
      log = { logs += it },
    )

  @Test
  fun `names the artifact the jar comes from`() {
    assertThat(AndroidAllProvision.coordinates(fileName)?.path).isEqualTo(path)
    assertThat(AndroidAllProvision.coordinates("android-all-14-robolectric-10818077.jar")?.path)
      .isEqualTo(
        "org/robolectric/android-all/14-robolectric-10818077/android-all-14-robolectric-10818077.jar",
      )
    assertThat(AndroidAllProvision.coordinates("something-else.jar")).isNull()
  }

  @Test
  fun `downloads from the mirror first and points Robolectric there offline`() {
    val http = FakeHttp(served(mirror, central))
    val props = provision(http)
    val dir = temp.root.resolve("deps")
    assertThat(dir.resolve(fileName).readBytes()).isEqualTo(jar)
    assertThat(props)
      .containsExactly(
        "robolectric.offline",
        "true",
        "robolectric.dependency.dir",
        dir.absolutePath,
      )
    assertThat(http.requests).containsExactly("$mirror/$path.sha512", "$mirror/$path").inOrder()
    assertThat(dir.listFiles()!!.map { it.name }.filter { it.endsWith(".part") }).isEmpty()
  }

  @Test
  fun `a jar already there is not fetched again`() {
    val http = FakeHttp(served(mirror))
    provision(http)
    provision(http)
    assertThat(http.requests).hasSize(2)
  }

  @Test
  fun `a 429 moves on to the next repository`() {
    val http =
      FakeHttp(
        served(mirror, central),
        status = { url, _ -> 429.takeIf { url.startsWith(mirror) } },
      )
    provision(http)
    assertThat(temp.root.resolve("deps/$fileName").readBytes()).isEqualTo(jar)
    assertThat(http.requests.last()).isEqualTo("$central/$path")
    assertThat(sleeps).isEmpty()
  }

  @Test
  fun `a 429 from every repository is retried after Retry-After`() {
    val http =
      FakeHttp(
        served(mirror, central),
        status = { url, attempt -> 429.takeIf { attempt == 1 && url.endsWith(".sha512") } },
        retryAfter = 7,
      )
    provision(http)
    assertThat(sleeps).containsExactly(7_000L)
    assertThat(temp.root.resolve("deps/$fileName").readBytes()).isEqualTo(jar)
  }

  @Test
  fun `gives up after its rounds, with what each repository said`() {
    val http = FakeHttp(served(mirror, central), status = { _, _ -> 503 })
    val e = assertThrows(IOException::class.java) { provision(http) }
    assertThat(e).hasMessageThat().contains("HTTP 503")
    assertThat(sleeps).hasSize(AndroidAllProvision.ROUNDS - 1)
    assertThat(temp.root.resolve("deps/$fileName").exists()).isFalse()
  }

  @Test
  fun `a jar missing everywhere is not retried`() {
    val http = FakeHttp(emptyMap())
    assertThrows(IOException::class.java) { provision(http) }
    assertThat(sleeps).isEmpty()
  }

  @Test
  fun `a bad checksum is not kept`() {
    val files = served(mirror).toMutableMap()
    files["$mirror/$path"] = "corrupt".toByteArray()
    assertThrows(IOException::class.java) {
      provision(FakeHttp(files), repositories = listOf(mirror))
    }
    assertThat(temp.root.resolve("deps/$fileName").exists()).isFalse()
    assertThat(temp.root.resolve("deps").listFiles()!!.filter { it.name.endsWith(".part") })
      .isEmpty()
  }

  @Test
  fun `Robolectric's own Maven-local copy is used without a download`() {
    val m2 = temp.newFolder("m2")
    m2.resolve(path).apply { parentFile.mkdirs() }.writeBytes(jar)
    val http = FakeHttp(emptyMap())
    provision(http, mavenLocal = m2, repositories = emptyList())
    assertThat(http.requests).isEmpty()
    assertThat(temp.root.resolve("deps/$fileName").readBytes()).isEqualTo(jar)
  }

  @Test
  fun `with downloads off and no copy it says so`() {
    val e =
      assertThrows(IOException::class.java) {
        provision(FakeHttp(emptyMap()), repositories = emptyList())
      }
    assertThat(e).hasMessageThat().contains("downloading is off")
  }
}
