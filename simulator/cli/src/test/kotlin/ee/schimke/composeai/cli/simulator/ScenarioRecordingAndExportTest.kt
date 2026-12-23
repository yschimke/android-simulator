package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.simulator.scenario.CrashMatcher
import ee.schimke.composeai.simulator.scenario.ScenarioPhoneSteps
import ee.schimke.composeai.simulator.scenario.ScenarioRecorder
import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import ee.schimke.composeai.simulator.scenario.ScenarioShrinker
import ee.schimke.composeai.simulator.scenario.ScenarioTestExporter
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScenarioRecordingAndExportTest {

  private fun node(
    cls: String,
    bounds: List<Int>,
    text: String? = null,
    desc: String? = null,
    resourceId: String? = null,
    flags: List<String> = emptyList(),
    children: List<JsonObject> = emptyList(),
  ): JsonObject = buildJsonObject {
    put("cls", cls)
    text?.let { put("text", it) }
    desc?.let { put("desc", it) }
    resourceId?.let { put("resourceId", it) }
    put("bounds", buildJsonArray { bounds.forEach { add(JsonPrimitive(it)) } })
    if (flags.isNotEmpty())
      put("flags", buildJsonArray { flags.forEach { add(JsonPrimitive(it)) } })
    if (children.isNotEmpty()) put("children", JsonArray(children))
  }

  private fun screen(vararg children: JsonObject): JsonObject = buildJsonObject {
    put(
      "windows",
      JsonArray(
        listOf(
          node(
            cls = "android.widget.FrameLayout",
            bounds = listOf(0, 0, 1080, 1920),
            children = children.toList(),
          ),
        ),
      ),
    )
  }

  @Test
  fun recordsSelectorsCoalescesTextCollapsesScrollCapturesCrashAndState() {
    val homeScreen =
      screen(
        node(
          "android.widget.Button",
          listOf(10, 10, 200, 100),
          text = "Catalog",
          resourceId = "com.example:id/nav_catalog",
          flags = listOf("clickable"),
        ),
        node(
          "android.widget.Button",
          listOf(10, 120, 200, 220),
          text = "Add",
          flags = listOf("clickable"),
        ),
        node(
          "android.widget.Button",
          listOf(10, 240, 200, 340),
          text = "Add",
          flags = listOf("clickable"),
        ),
        node(
          "android.widget.ImageButton",
          listOf(10, 360, 200, 460),
          desc = "Cart",
          flags = listOf("clickable"),
        ),
        node("android.view.View", listOf(10, 480, 200, 580)),
      )
    val checkoutScreen =
      screen(
        node(
          "android.widget.EditText",
          listOf(10, 10, 500, 100),
          resourceId = "com.example:id/promo",
          flags = listOf("editable"),
        ),
        node(
          "android.widget.Button",
          listOf(10, 500, 500, 620),
          text = "Place Order",
          flags = listOf("clickable"),
        ),
      )

    var activeHierarchy = homeScreen
    val recorder =
      ScenarioRecorder(
        name = "cart-crash",
        query = { cmd ->
          when ((cmd["cmd"] as? JsonPrimitive)?.contentOrNull) {
            "hierarchy" -> activeHierarchy
            else -> null
          }
        },
        initialState = mapOf("permissions" to buildJsonObject { put("policy", "grant") }),
      )

    recorder.onEvent(
      buildJsonObject {
        put("event", "ready")
        put("screenFingerprint", ScenarioPhoneSteps.screenFingerprint(homeScreen))
      },
    )

    // 1. Tap node with resourceId -> { resourceId: "nav_catalog" }
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "down")
        put("x", 50)
        put("y", 50)
      },
      homeScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "up")
        put("x", 52)
        put("y", 51)
      },
      homeScreen,
    )

    // A pinch, or a gesture taken away, is no step: neither a tap nor a swipe says what it was.
    for (action in listOf("down", "pointerDown", "move", "pointerUp", "up", "down", "cancel")) {
      recorder.onCommand(
        buildJsonObject {
          put("cmd", "touch")
          put("action", action)
          put("x", 50)
          put("y", 280)
        },
        homeScreen,
      )
    }

    // 2. Tap second "Add" button -> { text: "Add", index: 1 }
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "down")
        put("x", 50)
        put("y", 280)
      },
      homeScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "up")
        put("x", 50)
        put("y", 280)
      },
      homeScreen,
    )

    // 3. Tap desc-only button -> { desc: "Cart" }
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "down")
        put("x", 50)
        put("y", 400)
      },
      homeScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "up")
        put("x", 50)
        put("y", 400)
      },
      homeScreen,
    )

    // 4. Tap unlabeled view -> falls back to { x, y }
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "down")
        put("x", 50)
        put("y", 520)
      },
      homeScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "up")
        put("x", 50)
        put("y", 520)
      },
      homeScreen,
    )

    // 5. Device command -> shorthand step
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "network")
        put("mode", "offline")
      },
    )

    // Screen changes to checkoutScreen
    activeHierarchy = checkoutScreen

    // 6. Swipe then tap newly visible "Place Order" -> waitFor screen + scrollTo "Place Order" +
    // tap "Place Order"
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "swipe")
        put("x1", 500)
        put("y1", 1200)
        put("x2", 500)
        put("y2", 300)
      },
      homeScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "text")
        put("text", "S")
      },
      checkoutScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "text")
        put("text", "A")
      },
      checkoutScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "text")
        put("text", "V")
      },
      checkoutScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "text")
        put("text", "E")
      },
      checkoutScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "key")
        put("key", "BACK")
      },
      checkoutScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "down")
        put("x", 100)
        put("y", 550)
      },
      checkoutScreen,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "up")
        put("x", 100)
        put("y", 550)
      },
      checkoutScreen,
    )

    // Crash occurs!
    recorder.onEvent(
      buildJsonObject {
        put("event", "error")
        put("kind", "crash")
        put("exception", "java.lang.IllegalStateException")
        put("message", "java.lang.IllegalStateException: Cart is empty")
        put(
          "stack",
          buildJsonArray {
            add(JsonPrimitive("com.example.CartViewModel.checkout(CartViewModel.kt:42)"))
            add(JsonPrimitive("android.view.View.performClick(View.java:7500)"))
          },
        )
      },
    )

    val dir = Files.createTempDirectory("scenario-record-test").toFile()
    try {
      val outFile = File(dir, "cart-crash.yaml")
      val result = recorder.writeTo(outFile)
      assertTrue(outFile.isFile)
      val stateFile = File(dir, "cart-crash.state.yaml")
      assertTrue(stateFile.isFile)
      assertNotNull(result.crash)

      // Parse back via ScenarioRunner to guarantee round-trip YAML validity.
      val parsed = ScenarioRunner.parseScenarioFile(outFile)
      assertEquals("cart-crash", parsed.name)
      assertEquals(listOf(stateFile), parsed.state)

      // Verify recorded selectors, text coalescing, back, screen waitFor, and crash expectation.
      assertTrue(result.scenarioYaml.contains("resourceId: nav_catalog"))
      assertTrue(result.scenarioYaml.contains("text: Add"))
      assertTrue(result.scenarioYaml.contains("index: 1"))
      assertTrue(result.scenarioYaml.contains("desc: Cart"))
      assertTrue(result.scenarioYaml.contains("x: 50"))
      assertTrue(result.scenarioYaml.contains("network: { mode: offline }"))
      assertTrue(result.scenarioYaml.contains("text: SAVE"))
      assertTrue(result.scenarioYaml.contains("back: true"))
      assertTrue(result.scenarioYaml.contains("waitFor: { screen:"))
      assertTrue(result.scenarioYaml.contains("exception: IllegalStateException"))
      assertTrue(result.scenarioYaml.contains("frame: com.example.CartViewModel.checkout"))
    } finally {
      dir.deleteRecursively()
    }
  }

  /** A page's pointer is in fractional pixels: its touches are taps all the same. */
  @Test
  fun fractionalTouchesRecordATap() {
    val screen =
      screen(
        node(
          "android.widget.Button",
          listOf(0, 400, 500, 600),
          text = "TAP ME",
          flags = listOf("clickable"),
        ),
      )
    val recorder = ScenarioRecorder(name = "fractional")
    for (action in listOf("down", "up")) {
      recorder.onCommand(
        buildJsonObject {
          put("cmd", "touch")
          put("action", action)
          put("x", 270.0)
          put("y", 494.4)
        },
        screen,
      )
    }
    assertEquals(
      listOf("TAP ME"),
      recorder.snapshotSteps().map { (it["tap"] as? JsonPrimitive)?.contentOrNull },
    )
  }

  /** A recording with no steps still parses. */
  @Test
  fun anEmptyRecordingParses() {
    val result = ScenarioRecorder(name = "empty").finish()
    val file = Files.createTempFile("empty", ".yaml").toFile()
    file.writeText(result.scenarioYaml)
    assertTrue(ScenarioRunner.parseScenarioFile(file).steps.isEmpty())
    file.delete()
  }

  @Test
  fun scrollFollowedByNewlyVisibleTapCollapsesIntoScrollTo() {
    val before = screen(node("android.widget.TextView", listOf(0, 0, 500, 100), text = "Header"))
    val after =
      screen(
        node("android.widget.TextView", listOf(0, 0, 500, 100), text = "Header"),
        node(
          "android.widget.Button",
          listOf(0, 500, 500, 600),
          text = "Checkout",
          flags = listOf("clickable"),
        ),
      )
    val recorder = ScenarioRecorder(name = "scroll-test")
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "swipe")
        put("x1", 500)
        put("y1", 1200)
        put("x2", 500)
        put("y2", 300)
      },
      before,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "down")
        put("x", 100)
        put("y", 550)
      },
      after,
    )
    recorder.onCommand(
      buildJsonObject {
        put("cmd", "touch")
        put("action", "up")
        put("x", 100)
        put("y", 550)
      },
      after,
    )

    val steps = recorder.snapshotSteps()
    assertTrue(steps.any { (it["scrollTo"] as? JsonPrimitive)?.contentOrNull == "Checkout" })
    assertFalse(steps.any { "swipe" in it })
  }

  @Test
  fun crashMatcherEvaluatesEventsAndReplaysInScenarioRunner() {
    val crashEvent = buildJsonObject {
      put("event", "error")
      put("kind", "crash")
      put("exception", "java.lang.IllegalStateException")
      put("message", "java.lang.IllegalStateException: Cart is empty")
      put(
        "stack",
        buildJsonArray {
          add(JsonPrimitive("com.example.CartViewModel.checkout(CartViewModel.kt:42)"))
        },
      )
    }

    val spec = buildJsonObject {
      put("exception", "IllegalStateException")
      put("frame", "com.example.CartViewModel.checkout")
    }
    assertTrue(CrashMatcher.evaluate(spec, listOf(crashEvent)).passed)
    assertFalse(CrashMatcher.evaluate(spec, emptyList()).passed)
    assertFalse(CrashMatcher.evaluate(JsonPrimitive(false), listOf(crashEvent)).passed)
    assertTrue(CrashMatcher.evaluate(JsonPrimitive(false), emptyList()).passed)
    assertTrue(CrashMatcher.evaluate(JsonPrimitive(true), listOf(crashEvent)).passed)

    val parsedStack =
      CrashMatcher.parseStackTrace(
        """
        java.lang.IllegalStateException: Cart is empty
            at com.example.CartViewModel.checkout(CartViewModel.kt:42)
            at android.view.View.performClick(View.java:7500)
        """
          .trimIndent(),
      )
    assertEquals("IllegalStateException", (parsedStack["exception"] as JsonPrimitive).content)
    assertEquals(
      "com.example.CartViewModel.checkout",
      (parsedStack["frame"] as JsonPrimitive).content,
    )

    // Replay through ScenarioRunner: tap triggers crash on the app; expect.crash passes!
    val yaml =
      """
      name: checkout-crash
      steps:
        - tap: Checkout
          expect:
            crash:
              exception: IllegalStateException
              frame: com.example.CartViewModel.checkout
      """
        .trimIndent()
    val parsedScenario = ScenarioRunner.parseScenario(yaml, jsonFormat = false)
    val dir = Files.createTempDirectory("crash-replay").toFile()
    try {
      val emittedEvents = mutableListOf<JsonObject>()
      val transport =
        object : ScenarioRunner.Transport {
          override fun awaitReady(expectedDevices: Int, timeoutMs: Long) {}

          override fun send(command: JsonObject, timeoutMs: Long): JsonObject {
            return when ((command["cmd"] as? JsonPrimitive)?.contentOrNull) {
              "find" ->
                buildJsonObject {
                  put("ok", true)
                  put(
                    "result",
                    buildJsonObject {
                      put(
                        "nodes",
                        JsonArray(
                          listOf(
                            node(
                              "android.widget.Button",
                              listOf(0, 0, 100, 100),
                              text = "Checkout",
                            ),
                          ),
                        ),
                      )
                    },
                  )
                }
              "tap" -> {
                emittedEvents += crashEvent
                buildJsonObject {
                  put("ok", false)
                  put("error", "java.lang.IllegalStateException: Cart is empty")
                }
              }
              else ->
                buildJsonObject {
                  put("ok", true)
                  put("result", buildJsonObject {})
                }
            }
          }

          override fun events(): List<JsonObject> = emittedEvents.toList()

          override fun close() {}
        }

      val report = ScenarioRunner.execute(parsedScenario, dir, transport)
      assertTrue(
        "expected crash scenario to pass when crash matches: ${report.steps}",
        report.passed,
      )

      // Now simulate the bug being fixed (no crash event, tap succeeds): expect.crash should fail.
      emittedEvents.clear()
      val fixedTransport =
        object : ScenarioRunner.Transport {
          override fun awaitReady(expectedDevices: Int, timeoutMs: Long) {}

          override fun send(command: JsonObject, timeoutMs: Long): JsonObject =
            when ((command["cmd"] as? JsonPrimitive)?.contentOrNull) {
              "find" ->
                buildJsonObject {
                  put("ok", true)
                  put(
                    "result",
                    buildJsonObject {
                      put(
                        "nodes",
                        JsonArray(
                          listOf(
                            node(
                              "android.widget.Button",
                              listOf(0, 0, 100, 100),
                              text = "Checkout",
                            ),
                          ),
                        ),
                      )
                    },
                  )
                }
              else ->
                buildJsonObject {
                  put("ok", true)
                  put("result", buildJsonObject {})
                }
            }

          override fun events(): List<JsonObject> = emptyList()

          override fun close() {}
        }
      val fixedReport = ScenarioRunner.execute(parsedScenario, dir, fixedTransport)
      assertFalse("expected crash scenario to fail once bug is fixed", fixedReport.passed)
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun shrinkerMinimisesToEssentialSteps() {
    val steps = (1..6).map { i -> buildJsonObject { put("tap", "Step $i") } }
    // Only Step 2 followed by Step 5 triggers the crash.
    val minimal =
      ScenarioShrinker.shrink(steps) { candidate ->
        val labels = candidate.mapNotNull { (it["tap"] as? JsonPrimitive)?.contentOrNull }
        val i2 = labels.indexOf("Step 2")
        val i5 = labels.indexOf("Step 5")
        i2 >= 0 && i5 > i2
      }
    assertEquals(
      listOf("Step 2", "Step 5"),
      minimal.map { (it["tap"] as JsonPrimitive).content },
    )
  }

  @Test
  fun exportsComposeTestAndEspressoTests() {
    val yaml =
      """
      name: checkout-empty-cart
      steps:
        - tap: { resourceId: nav_cart }
        - waitFor: { screen: a1b2c3d4e5f60718 }
        - scrollTo: Checkout
        - tap: { text: Add, index: 1 }
        - tap: { desc: Close }
        - text: PROMO20
        - back: true
        - waitFor: Total
        - tap: Checkout
          expect:
            shown: Confirmation
            crash:
              exception: IllegalStateException
              frame: com.example.CartViewModel.checkout
      """
        .trimIndent()
    val spec = ScenarioRunner.parseScenario(yaml, jsonFormat = false)

    val compose =
      ScenarioTestExporter.export(
        spec,
        ScenarioTestExporter.Options(
          target = ScenarioTestExporter.Target.COMPOSE_TEST,
          packageName = "com.example.shop",
          activityClass = "com.example.shop.MainActivity",
        ),
      )
    assertTrue(compose.contains("package com.example.shop"))
    assertTrue(compose.contains("createAndroidComposeRule<MainActivity>()"))
    assertTrue(compose.contains("composeRule.onNodeWithTag(\"nav_cart\").performClick()"))
    assertTrue(compose.contains("composeRule.waitForIdle() // screen a1b2c3d4e5f60718"))
    assertTrue(compose.contains("composeRule.onNodeWithText(\"Checkout\").performScrollTo()"))
    assertTrue(compose.contains("composeRule.onAllNodesWithText(\"Add\")[1].performClick()"))
    assertTrue(
      compose.contains("composeRule.onNodeWithContentDescription(\"Close\").performClick()"),
    )
    assertTrue(compose.contains("composeRule.onNode(isFocused()).performTextInput(\"PROMO20\")"))
    assertTrue(compose.contains("Espresso.pressBack()"))
    assertTrue(compose.contains("composeRule.waitUntil(5000)"))
    assertTrue(compose.contains("composeRule.onNodeWithText(\"Confirmation\").assertIsDisplayed()"))

    val espresso =
      ScenarioTestExporter.export(
        spec,
        ScenarioTestExporter.Options(
          target = ScenarioTestExporter.Target.ESPRESSO,
          packageName = "com.example.shop",
          activityClass = "com.example.shop.MainActivity",
        ),
      )
    assertTrue(espresso.contains("ActivityScenarioRule(MainActivity::class.java)"))
    assertTrue(espresso.contains("onView(withId(R.id.nav_cart)).perform(click())"))
    assertTrue(espresso.contains("onView(withText(\"Checkout\")).perform(scrollTo())"))
    assertTrue(espresso.contains("onView(atIndex(withText(\"Add\"), 1)).perform(click())"))
    assertTrue(espresso.contains("onView(withContentDescription(\"Close\")).perform(click())"))
    assertTrue(espresso.contains("onView(hasFocus()).perform(typeText(\"PROMO20\"))"))
    assertTrue(espresso.contains("Espresso.pressBack()"))
    assertTrue(
      espresso.contains("onView(withText(\"Confirmation\")).check(matches(isDisplayed()))"),
    )
  }

  @Test
  fun scenarioCommandExportsToOutputFile() {
    val dir = Files.createTempDirectory("scenario-cmd-test").toFile()
    try {
      val yamlFile = File(dir, "login.yaml")
      yamlFile.writeText(
        """
        name: login-flow
        steps:
          - tap: { resourceId: btn_login }
          - waitFor: Welcome
        """
          .trimIndent(),
      )
      val outFile = File(dir, "LoginFlowTest.kt")
      ScenarioCommand(
          listOf(
            "export",
            "--to",
            "compose-test",
            "--package",
            "com.example.auth",
            "-o",
            outFile.absolutePath,
            yamlFile.absolutePath,
          ),
        )
        .run()
      assertTrue(outFile.isFile)
      val content = outFile.readText()
      assertTrue(content.contains("package com.example.auth"))
      assertTrue(content.contains("class LoginFlowTest"))
      assertTrue(content.contains("onNodeWithTag(\"btn_login\").performClick()"))
    } finally {
      dir.deleteRecursively()
    }
  }
}
