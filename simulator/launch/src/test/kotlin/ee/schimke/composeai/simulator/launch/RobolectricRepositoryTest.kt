package ee.schimke.composeai.simulator.launch

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import org.junit.Assert.assertThrows

val RobolectricRepositoryTest by testSuite {
  test("nothing set keeps Robolectric's default of Central then the mirror") {
    assertThat(props()).isEmpty()
    assertThat(props(env = " ")).isEmpty()
  }

  test("google picks the mirror and central picks Maven Central") {
    assertThat(props(env = "google"))
      .containsExactly(RobolectricRepository.URL_PROPERTY, RobolectricRepository.GOOGLE_MIRROR)
    assertThat(props(env = "Central"))
      .containsExactly(RobolectricRepository.URL_PROPERTY, RobolectricRepository.MAVEN_CENTRAL)
  }

  test("a URL is passed on without its trailing slash, and the env var wins over the property") {
    assertThat(props(env = "https://repo.example.com/maven2/"))
      .containsExactly(RobolectricRepository.URL_PROPERTY, "https://repo.example.com/maven2")
    assertThat(props(env = "google", property = "https://repo.example.com/maven2"))
      .containsExactly(RobolectricRepository.URL_PROPERTY, RobolectricRepository.GOOGLE_MIRROR)
    assertThat(props(property = "https://repo.example.com/maven2"))
      .containsExactly(RobolectricRepository.URL_PROPERTY, "https://repo.example.com/maven2")
  }

  test("anything else is refused") {
    assertThrows(IllegalArgumentException::class.java) { props(env = "goggle") }
  }

  test("the CLI downloads from the mirror then Central, or the chosen repository alone") {
    assertThat(RobolectricRepository.repositories(env = { null }, property = { null }))
      .containsExactly(RobolectricRepository.GOOGLE_MIRROR, RobolectricRepository.MAVEN_CENTRAL)
      .inOrder()
    assertThat(
        RobolectricRepository.repositories(
          env = { if (it == RobolectricRepository.ENV) "central" else null },
          property = { null },
        ),
      )
      .containsExactly(RobolectricRepository.MAVEN_CENTRAL)
  }
}

private fun props(env: String? = null, property: String? = null) =
  RobolectricRepository.properties(
    env = { if (it == RobolectricRepository.ENV) env else null },
    property = { if (it == RobolectricRepository.URL_PROPERTY) property else null },
  )
