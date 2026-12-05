package ee.schimke.composeai.simulator.scenario

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Exports a declarative scenario ([ScenarioRunner.ScenarioSpec]) to a runnable Kotlin JUnit4
 * `androidTest` targeting either Jetpack Compose UI Test (`compose-test`) or Espresso (`espresso`).
 */
object ScenarioTestExporter {

  enum class Target(val cliName: String) {
    COMPOSE_TEST("compose-test"),
    ESPRESSO("espresso");

    companion object {
      fun parse(value: String): Target =
        when (value.lowercase()) {
          "compose-test",
          "compose" -> COMPOSE_TEST
          "espresso" -> ESPRESSO
          else ->
            throw IllegalArgumentException(
              "unknown export target '$value' (expected 'compose-test' or 'espresso')",
            )
        }
    }
  }

  data class Options(
    val target: Target = Target.COMPOSE_TEST,
    val packageName: String = "com.example.regression",
    val className: String? = null,
    val activityClass: String? = null,
  )

  fun export(spec: ScenarioRunner.ScenarioSpec, options: Options = Options()): String =
    when (options.target) {
      Target.COMPOSE_TEST -> exportComposeTest(spec, options)
      Target.ESPRESSO -> exportEspresso(spec, options)
    }

  private fun exportComposeTest(spec: ScenarioRunner.ScenarioSpec, options: Options): String {
    val clsName = options.className ?: toClassName(spec.name)
    val testMethod = toMethodName(spec.name)
    val activitySimple = options.activityClass?.substringAfterLast('.')
    val bodyLines = mutableListOf<String>()

    var usesTag = false
    var usesText = false
    var usesDesc = false
    var usesAllText = false
    var usesAllTag = false
    var usesAllDesc = false
    var usesClick = false
    var usesTouch = false
    var usesLongClick = false
    var usesSwipe = false
    var usesTextInput = false
    var usesScrollTo = false
    var usesDisplayed = false
    var usesNotExist = false
    var usesFocused = false
    var usesRoot = false
    var usesEspressoBack = false
    var usesOffset = false

    fun composeNodeExpr(selector: JsonElement): String {
      return when (selector) {
        is JsonPrimitive -> {
          usesText = true
          "composeRule.onNodeWithText(${ktString(selector.content)})"
        }
        is JsonObject -> {
          val index = (selector["index"] as? JsonPrimitive)?.intOrNull
          val resourceId = (selector["resourceId"] as? JsonPrimitive)?.contentOrNull
          val text = (selector["text"] as? JsonPrimitive)?.contentOrNull
          val textContains = (selector["textContains"] as? JsonPrimitive)?.contentOrNull
          val desc = (selector["desc"] as? JsonPrimitive)?.contentOrNull
          val descContains = (selector["descContains"] as? JsonPrimitive)?.contentOrNull
          val label = (selector["label"] as? JsonPrimitive)?.contentOrNull

          when {
            resourceId != null -> {
              val cleanId = resourceId.substringAfter(":id/")
              if (index != null && index > 0) {
                usesAllTag = true
                "composeRule.onAllNodesWithTag(${ktString(cleanId)})[$index]"
              } else {
                usesTag = true
                "composeRule.onNodeWithTag(${ktString(cleanId)})"
              }
            }
            text != null -> {
              if (index != null && index > 0) {
                usesAllText = true
                "composeRule.onAllNodesWithText(${ktString(text)})[$index]"
              } else {
                usesText = true
                "composeRule.onNodeWithText(${ktString(text)})"
              }
            }
            textContains != null -> {
              if (index != null && index > 0) {
                usesAllText = true
                "composeRule.onAllNodesWithText(${ktString(textContains)}, substring = true)[$index]"
              } else {
                usesText = true
                "composeRule.onNodeWithText(${ktString(textContains)}, substring = true)"
              }
            }
            desc != null -> {
              if (index != null && index > 0) {
                usesAllDesc = true
                "composeRule.onAllNodesWithContentDescription(${ktString(desc)})[$index]"
              } else {
                usesDesc = true
                "composeRule.onNodeWithContentDescription(${ktString(desc)})"
              }
            }
            descContains != null -> {
              if (index != null && index > 0) {
                usesAllDesc = true
                "composeRule.onAllNodesWithContentDescription(${ktString(descContains)}, substring = true)[$index]"
              } else {
                usesDesc = true
                "composeRule.onNodeWithContentDescription(${ktString(descContains)}, substring = true)"
              }
            }
            label != null -> {
              if (index != null && index > 0) {
                usesAllText = true
                "composeRule.onAllNodesWithText(${ktString(label)})[$index]"
              } else {
                usesText = true
                "composeRule.onNodeWithText(${ktString(label)})"
              }
            }
            else -> {
              usesRoot = true
              "composeRule.onRoot()"
            }
          }
        }
        else -> {
          usesRoot = true
          "composeRule.onRoot()"
        }
      }
    }

    for (step in spec.steps) {
      step["scrollTo"]?.let { scrollTo ->
        usesScrollTo = true
        bodyLines += "${composeNodeExpr(scrollTo)}.performScrollTo()"
      }

      step["tap"]?.let { tap ->
        if (
          tap is JsonObject &&
            "x" in tap &&
            "y" in tap &&
            "text" !in tap &&
            "resourceId" !in tap &&
            "desc" !in tap
        ) {
          val x = (tap["x"] as? JsonPrimitive)?.intOrNull ?: 0
          val y = (tap["y"] as? JsonPrimitive)?.intOrNull ?: 0
          usesRoot = true
          usesTouch = true
          usesOffset = true
          bodyLines += "composeRule.onRoot().performTouchInput { click(Offset(${x}f, ${y}f)) }"
        } else {
          usesClick = true
          bodyLines += "${composeNodeExpr(tap)}.performClick()"
        }
      }

      step["longPress"]?.let { lp ->
        usesTouch = true
        usesLongClick = true
        if (lp is JsonObject && "x" in lp && "y" in lp) {
          val x = (lp["x"] as? JsonPrimitive)?.intOrNull ?: 0
          val y = (lp["y"] as? JsonPrimitive)?.intOrNull ?: 0
          usesRoot = true
          usesOffset = true
          bodyLines += "composeRule.onRoot().performTouchInput { longClick(Offset(${x}f, ${y}f)) }"
        } else {
          bodyLines += "${composeNodeExpr(lp)}.performTouchInput { longClick() }"
        }
      }

      step["swipe"]?.let { sw ->
        if (sw is JsonObject) {
          val x1 = (sw["x1"] as? JsonPrimitive)?.intOrNull ?: 500
          val y1 = (sw["y1"] as? JsonPrimitive)?.intOrNull ?: 1200
          val x2 = (sw["x2"] as? JsonPrimitive)?.intOrNull ?: 500
          val y2 = (sw["y2"] as? JsonPrimitive)?.intOrNull ?: 400
          usesRoot = true
          usesTouch = true
          usesSwipe = true
          usesOffset = true
          bodyLines +=
            "composeRule.onRoot().performTouchInput { swipe(Offset(${x1}f, ${y1}f), Offset(${x2}f, ${y2}f)) }"
        }
      }

      step["text"]?.let { txt ->
        val str =
          when (txt) {
            is JsonPrimitive -> txt.content
            is JsonObject -> (txt["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            else -> ""
          }
        usesFocused = true
        usesTextInput = true
        bodyLines += "composeRule.onNode(isFocused()).performTextInput(${ktString(str)})"
      }

      if ((step["back"] as? JsonPrimitive)?.booleanOrNull == true) {
        usesEspressoBack = true
        bodyLines += "Espresso.pressBack()"
      }

      step["waitFor"]?.let { wf ->
        val timeoutMs =
          ((wf as? JsonObject)?.get("timeoutMs") as? JsonPrimitive)?.longOrNull ?: 5_000L
        val screen =
          (wf as? JsonObject)?.get("screen")?.let { (it as? JsonPrimitive)?.contentOrNull }
        if (screen != null) {
          bodyLines += "composeRule.waitForIdle() // screen $screen"
        } else {
          val label =
            when (wf) {
              is JsonPrimitive -> wf.contentOrNull
              is JsonObject ->
                (wf["label"] as? JsonPrimitive)?.contentOrNull
                  ?: (wf["text"] as? JsonPrimitive)?.contentOrNull
              else -> null
            }
          val tag =
            (wf as? JsonObject)?.get("resourceId")?.let { (it as? JsonPrimitive)?.contentOrNull }
          val gone =
            (wf as? JsonObject)?.get("gone")?.let { (it as? JsonPrimitive)?.booleanOrNull } == true
          val cmp = if (gone) "isEmpty()" else "isNotEmpty()"
          when {
            tag != null -> {
              usesAllTag = true
              val cleanId = tag.substringAfter(":id/")
              bodyLines +=
                "composeRule.waitUntil($timeoutMs) { composeRule.onAllNodesWithTag(${ktString(cleanId)}).fetchSemanticsNodes().$cmp }"
            }
            label != null -> {
              usesAllText = true
              bodyLines +=
                "composeRule.waitUntil($timeoutMs) { composeRule.onAllNodesWithText(${ktString(label)}).fetchSemanticsNodes().$cmp }"
            }
            else -> bodyLines += "composeRule.waitForIdle()"
          }
        }
      }

      if ("wait" in step || "sleep" in step) {
        bodyLines += "composeRule.waitForIdle()"
      }

      (step["expect"] as? JsonObject)?.let { expect ->
        expect["shown"]?.let { shown ->
          usesDisplayed = true
          val items = shown as? JsonArray ?: JsonArray(listOf(shown))
          for (item in items) {
            bodyLines += "${composeNodeExpr(item)}.assertIsDisplayed()"
          }
        }
        expect["notShown"]?.let { notShown ->
          usesNotExist = true
          val items = notShown as? JsonArray ?: JsonArray(listOf(notShown))
          for (item in items) {
            bodyLines += "${composeNodeExpr(item)}.assertDoesNotExist()"
          }
        }
        expect["crash"]?.let { crash ->
          bodyLines += "// Regression expectation: this flow previously crashed with $crash"
          bodyLines += "composeRule.waitForIdle()"
        }
      }
    }

    val imports = buildList {
      if (usesDisplayed) add("androidx.compose.ui.test.assertIsDisplayed")
      if (usesFocused) add("androidx.compose.ui.test.isFocused")
      if (activitySimple != null) {
        add("androidx.compose.ui.test.junit4.createAndroidComposeRule")
      } else {
        add("androidx.compose.ui.test.junit4.createEmptyComposeRule")
      }
      if (usesAllDesc) add("androidx.compose.ui.test.onAllNodesWithContentDescription")
      if (usesAllTag) add("androidx.compose.ui.test.onAllNodesWithTag")
      if (usesAllText) add("androidx.compose.ui.test.onAllNodesWithText")
      if (usesDesc) add("androidx.compose.ui.test.onNodeWithContentDescription")
      if (usesTag) add("androidx.compose.ui.test.onNodeWithTag")
      if (usesText) add("androidx.compose.ui.test.onNodeWithText")
      if (usesRoot) add("androidx.compose.ui.test.onRoot")
      if (usesClick) add("androidx.compose.ui.test.performClick")
      if (usesScrollTo) add("androidx.compose.ui.test.performScrollTo")
      if (usesTextInput) add("androidx.compose.ui.test.performTextInput")
      if (usesTouch) add("androidx.compose.ui.test.performTouchInput")
      if (usesTouch && !usesLongClick && !usesSwipe) add("androidx.compose.ui.test.click")
      if (usesLongClick) add("androidx.compose.ui.test.longClick")
      if (usesSwipe) add("androidx.compose.ui.test.swipe")
      if (usesOffset) add("androidx.compose.ui.geometry.Offset")
      if (usesEspressoBack) add("androidx.test.espresso.Espresso")
      add("androidx.test.ext.junit.runners.AndroidJUnit4")
      if (options.activityClass != null && '.' in options.activityClass) {
        add(options.activityClass)
      }
      add("org.junit.Rule")
      add("org.junit.Test")
      add("org.junit.runner.RunWith")
    }
      .distinct()
      .sorted()

    return buildString {
      append("package ").append(options.packageName).append("\n\n")
      for (imp in imports) {
        append("import ").append(imp).append('\n')
      }
      append('\n')
      append("@RunWith(AndroidJUnit4::class)\n")
      append("class ").append(clsName).append(" {\n\n")
      if (activitySimple != null) {
        append("  @get:Rule val composeRule = createAndroidComposeRule<")
          .append(activitySimple)
          .append(">()\n\n")
      } else {
        append("  @get:Rule val composeRule = createEmptyComposeRule()\n\n")
      }
      append("  @Test\n")
      append("  fun ").append(testMethod).append("() {\n")
      for (line in bodyLines) {
        append("    ").append(line).append('\n')
      }
      append("  }\n")
      append("}\n")
    }
  }

  private fun exportEspresso(spec: ScenarioRunner.ScenarioSpec, options: Options): String {
    val clsName = options.className ?: toClassName(spec.name)
    val testMethod = toMethodName(spec.name)
    val activitySimple = options.activityClass?.substringAfterLast('.')
    val bodyLines = mutableListOf<String>()

    var usesClick = false
    var usesLongClick = false
    var usesTypeText = false
    var usesScrollTo = false
    var usesSwipeUp = false
    var usesWithId = false
    var usesWithText = false
    var usesWithDesc = false
    var usesSubstring = false
    var usesDisplayed = false
    var usesNotExist = false
    var usesMatches = false
    var usesPressBack = false
    var usesIsFocused = false
    var usesAtIndex = false

    fun espressoMatcher(selector: JsonElement): String {
      return when (selector) {
        is JsonPrimitive -> {
          usesWithText = true
          "withText(${ktString(selector.content)})"
        }
        is JsonObject -> {
          val index = (selector["index"] as? JsonPrimitive)?.intOrNull
          val resourceId = (selector["resourceId"] as? JsonPrimitive)?.contentOrNull
          val text = (selector["text"] as? JsonPrimitive)?.contentOrNull
          val textContains = (selector["textContains"] as? JsonPrimitive)?.contentOrNull
          val desc = (selector["desc"] as? JsonPrimitive)?.contentOrNull
          val label = (selector["label"] as? JsonPrimitive)?.contentOrNull

          val base =
            when {
              resourceId != null -> {
                usesWithId = true
                "withId(R.id.${resourceId.substringAfter(":id/")})"
              }
              text != null -> {
                usesWithText = true
                "withText(${ktString(text)})"
              }
              textContains != null -> {
                usesWithText = true
                usesSubstring = true
                "withText(containsString(${ktString(textContains)}))"
              }
              desc != null -> {
                usesWithDesc = true
                "withContentDescription(${ktString(desc)})"
              }
              label != null -> {
                usesWithText = true
                "withText(${ktString(label)})"
              }
              else -> {
                usesWithText = true
                "withText(\"\")"
              }
            }
          if (index != null && index > 0) {
            usesAtIndex = true
            "atIndex($base, $index)"
          } else {
            base
          }
        }
        else -> {
          usesWithText = true
          "withText(\"\")"
        }
      }
    }

    for (step in spec.steps) {
      step["scrollTo"]?.let { scrollTo ->
        usesScrollTo = true
        bodyLines += "onView(${espressoMatcher(scrollTo)}).perform(scrollTo())"
      }

      step["tap"]?.let { tap ->
        usesClick = true
        bodyLines += "onView(${espressoMatcher(tap)}).perform(click())"
      }

      step["longPress"]?.let { lp ->
        usesLongClick = true
        bodyLines += "onView(${espressoMatcher(lp)}).perform(longClick())"
      }

      if ("swipe" in step) {
        usesSwipeUp = true
        usesWithId = true
        bodyLines += "onView(withId(android.R.id.content)).perform(swipeUp())"
      }

      step["text"]?.let { txt ->
        val str =
          when (txt) {
            is JsonPrimitive -> txt.content
            is JsonObject -> (txt["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            else -> ""
          }
        usesIsFocused = true
        usesTypeText = true
        bodyLines += "onView(hasFocus()).perform(typeText(${ktString(str)}))"
      }

      if ((step["back"] as? JsonPrimitive)?.booleanOrNull == true) {
        usesPressBack = true
        bodyLines += "Espresso.pressBack()"
      }

      step["waitFor"]?.let { wf ->
        val screen =
          (wf as? JsonObject)?.get("screen")?.let { (it as? JsonPrimitive)?.contentOrNull }
        if (screen != null) {
          bodyLines += "Espresso.onIdle() // screen $screen"
        } else {
          usesMatches = true
          usesDisplayed = true
          bodyLines += "onView(${espressoMatcher(wf)}).check(matches(isDisplayed()))"
        }
      }

      (step["expect"] as? JsonObject)?.let { expect ->
        expect["shown"]?.let { shown ->
          usesMatches = true
          usesDisplayed = true
          val items = shown as? JsonArray ?: JsonArray(listOf(shown))
          for (item in items) {
            bodyLines += "onView(${espressoMatcher(item)}).check(matches(isDisplayed()))"
          }
        }
        expect["notShown"]?.let { notShown ->
          usesNotExist = true
          val items = notShown as? JsonArray ?: JsonArray(listOf(notShown))
          for (item in items) {
            bodyLines += "onView(${espressoMatcher(item)}).check(doesNotExist())"
          }
        }
        expect["crash"]?.let { crash ->
          bodyLines += "// Regression expectation: this flow previously crashed with $crash"
          bodyLines += "Espresso.onIdle()"
        }
      }
    }

    val imports = buildList {
      if (usesAtIndex) {
        add("android.view.View")
        add("org.hamcrest.Description")
        add("org.hamcrest.Matcher")
        add("org.hamcrest.TypeSafeMatcher")
      }
      add("androidx.test.espresso.Espresso")
      add("androidx.test.espresso.Espresso.onView")
      if (usesClick) add("androidx.test.espresso.action.ViewActions.click")
      if (usesLongClick) add("androidx.test.espresso.action.ViewActions.longClick")
      if (usesScrollTo) add("androidx.test.espresso.action.ViewActions.scrollTo")
      if (usesSwipeUp) add("androidx.test.espresso.action.ViewActions.swipeUp")
      if (usesTypeText) add("androidx.test.espresso.action.ViewActions.typeText")
      if (usesNotExist) add("androidx.test.espresso.assertion.ViewAssertions.doesNotExist")
      if (usesMatches) add("androidx.test.espresso.assertion.ViewAssertions.matches")
      if (usesIsFocused) add("androidx.test.espresso.matcher.ViewMatchers.hasFocus")
      if (usesDisplayed) add("androidx.test.espresso.matcher.ViewMatchers.isDisplayed")
      if (usesWithDesc) add("androidx.test.espresso.matcher.ViewMatchers.withContentDescription")
      if (usesWithId) add("androidx.test.espresso.matcher.ViewMatchers.withId")
      if (usesWithText) add("androidx.test.espresso.matcher.ViewMatchers.withText")
      if (activitySimple != null) {
        add("androidx.test.ext.junit.rules.ActivityScenarioRule")
        add("org.junit.Rule")
      }
      add("androidx.test.ext.junit.runners.AndroidJUnit4")
      if (usesSubstring) add("org.hamcrest.CoreMatchers.containsString")
      if (options.activityClass != null && '.' in options.activityClass) {
        add(options.activityClass)
      }
      add("org.junit.Test")
      add("org.junit.runner.RunWith")
    }
      .distinct()
      .sorted()

    return buildString {
      append("package ").append(options.packageName).append("\n\n")
      for (imp in imports) {
        append("import ").append(imp).append('\n')
      }
      append('\n')
      append("@RunWith(AndroidJUnit4::class)\n")
      append("class ").append(clsName).append(" {\n\n")
      if (activitySimple != null) {
        append("  @get:Rule val activityRule = ActivityScenarioRule(")
          .append(activitySimple)
          .append("::class.java)\n\n")
      }
      append("  @Test\n")
      append("  fun ").append(testMethod).append("() {\n")
      for (line in bodyLines) {
        append("    ").append(line).append('\n')
      }
      append("  }\n")
      if (usesAtIndex) {
        append(
          """

  private fun atIndex(matcher: Matcher<View>, index: Int): Matcher<View> =
    object : TypeSafeMatcher<View>() {
      private var seen = 0

      override fun describeTo(description: Description) {
        description.appendText("match at index ").appendValue(index).appendText(": ")
        matcher.describeTo(description)
      }

      override fun matchesSafely(view: View): Boolean =
        matcher.matches(view) && seen++ == index
    }
""",
        )
      }
      append("}\n")
    }
  }

  private fun toClassName(name: String): String {
    val parts = name.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotBlank() }
    val base =
      parts.joinToString("") { part ->
        part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
      }
    val safe = if (base.isEmpty() || base.first().isDigit()) "Scenario$base" else base
    return if (safe.endsWith("Test")) safe else "${safe}Test"
  }

  private fun toMethodName(name: String): String {
    val parts = name.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotBlank() }
    if (parts.isEmpty()) return "replaysScenario"
    val camel =
      parts.first().lowercase() +
        parts.drop(1).joinToString("") { part ->
          part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
    return if (camel.first().isDigit()) "test_$camel" else camel
  }

  private fun ktString(value: String): String =
    "\"" +
      value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("$", "\\$")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t") +
      "\""
}
