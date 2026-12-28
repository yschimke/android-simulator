package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The desk clock's complication choices and the desktop data behind them. */
val DeskClockComplicationsTest by testSuite {
  testFixture { DeskClockComplicationsFixture() } asContextForEach
    {
      test("a forecast is the weather now, the hours after, the days after, and the sun") {
        val requests = mutableListOf<String>()
        val meteo =
          OpenMeteo("http://meteo", "http://geo") {
            requests += it
            forecast
          }
        val report = meteo.forecast(london, fahrenheit = false)
        assertTrue(
          requests.single().startsWith("http://meteo/v1/forecast?latitude=51.5&longitude=-0.12"),
        )
        assertFalse("temperature_unit" in requests.single())
        assertEquals(7.4, report.temperature)
        assertEquals("LIGHT_RAIN", report.condition)
        assertEquals(9.8, report.high)
        assertEquals(4.1, report.low)
        assertEquals(85, report.precipitation)
        assertEquals(LocalDateTime.of(2026, 11, 28, 15, 56), report.sunset)
        // The current hour is "now": the watch's hours start at the next.
        assertEquals(listOf(7.0, 6.1), report.hours.map { it.temperature })
        assertEquals(listOf(11.0), report.days.map { it.high })
        assertEquals(ZoneId.of("Europe/London"), report.zone)

        val command = OpenMeteo.command(report)
        assertEquals("weather", command["cmd"]!!.jsonPrimitive.content)
        assertEquals("LIGHT_RAIN", command["condition"]!!.jsonPrimitive.content)
        assertEquals("C", command["temperatureUnit"]!!.jsonPrimitive.content)
        assertEquals(2, command["hours"]!!.jsonArray.size)
        assertEquals(
          "CLEAR",
          command["hours"]!!.jsonArray[1].jsonObject["condition"]!!.jsonPrimitive.content,
        )

        OpenMeteo("http://meteo", "http://geo") {
            assertTrue("&temperature_unit=fahrenheit" in it)
            forecast
          }
          .forecast(london, fahrenheit = true)
      }

      test("a place by name is geocoded, by coordinates it is not") {
        val meteo =
          OpenMeteo("http://meteo", "http://geo") {
            assertEquals("http://geo/v1/search?name=New+York&count=1&language=en&format=json", it)
            """{"results":[{"name":"New York","latitude":40.71,"longitude":-74.0}]}"""
          }
        assertEquals(OpenMeteo.Place("New York", 40.71, -74.0), meteo.place("New York"))
        val none = OpenMeteo { error("not fetched") }
        assertEquals(OpenMeteo.Place("48.85,2.35", 48.85, 2.35), none.place("48.85,2.35"))
        assertFailsWith<OpenMeteo.Unavailable> {
          OpenMeteo { """{"generationtime_ms":0.1}""" }.place("Nowhere")
        }
      }

      test("the free tier's limit is unavailable, not a crash") {
        val e =
          assertFailsWith<OpenMeteo.Unavailable> {
            OpenMeteo {
                """{"error":true,"reason":"Daily API request limit exceeded. Please try again tomorrow."}"""
              }
              .forecast(london, false)
          }
        assertTrue(e.message!!.contains("limit"))
      }

      test("wmo codes are the watch's conditions") {
        assertEquals("SUNNY", OpenMeteo.condition(0, isDay = true))
        assertEquals("CLEAR", OpenMeteo.condition(0, isDay = false))
        assertEquals("PARTLY_CLOUDY", OpenMeteo.condition(2, true))
        assertEquals("FOG", OpenMeteo.condition(48, true))
        assertEquals("HEAVY_RAIN", OpenMeteo.condition(82, true))
        assertEquals("SLEET", OpenMeteo.condition(66, true))
        assertEquals("HEAVY_SNOW", OpenMeteo.condition(75, true))
        assertEquals("THUNDERSTORM", OpenMeteo.condition(99, true))
        assertEquals("UNKNOWN", OpenMeteo.condition(42, true))
      }

      // ---- the host
      // --------------------------------------------------------------------------------
      test("the host battery on each os") {
        val sys = File(root, "power_supply")
        File(sys, "AC")
          .apply { mkdirs() }
          .let {
            File(it, "type").writeText("Mains\n")
            File(it, "online").writeText("1\n")
          }
        File(sys, "BAT0")
          .apply { mkdirs() }
          .let {
            File(it, "type").writeText("Battery\n")
            File(it, "capacity").writeText("87\n")
            File(it, "status").writeText("Not charging\n")
          }
        assertEquals(HostData.Battery(87, charging = true), HostData.linuxBattery(sys))
        assertNull(HostData.linuxBattery(File(root, "no-such")))
        assertEquals(
          HostData.Battery(64, charging = false),
          HostData.parsePmset(
            "Now drawing from 'Battery Power'\n -InternalBattery-0 (id=1234)\t64%; discharging; 3:12 remaining present: true\n",
          ),
        )
        assertNull(HostData.parsePmset("Now drawing from 'AC Power'\n"))
        assertEquals(
          HostData.Battery(55, charging = true),
          HostData.parseWindowsBattery("55 2\r\n"),
        )
        assertEquals(HostData.Battery(55, charging = false), HostData.parseWindowsBattery("55 1"))
        assertNull(HostData.parseWindowsBattery(""))
      }

      test("the place, clock and unit follow the host") {
        assertEquals("New York", HostData.placeOfZone(ZoneId.of("America/New_York")))
        assertEquals("London", HostData.placeOfZone(ZoneId.of("Europe/London")))
        assertNull(HostData.placeOfZone(ZoneId.of("UTC")))
        assertNull(HostData.placeOfZone(ZoneId.of("Etc/GMT+1")))
        assertTrue(HostData.is24Hour(Locale.UK))
        assertFalse(HostData.is24Hour(Locale.US))
        assertTrue(HostData.fahrenheit(Locale.US))
        assertFalse(HostData.fahrenheit(Locale.GERMANY))
      }

      test("by default the face's own sources, then the desktop's weather, battery and sun") {
        val watch = DeskClockComplicationsWatch()
        val c = started(complications(watch))
        assertEquals(
          mapOf(1 to "com.example.face/com.example.face.Taps", 2 to "weather", 3 to "battery"),
          c.effective(),
        )
        assertEquals(listOf("bottom", "left", "right"), c.slots().map { it.where })
        // The watch gets the host's zone and battery, and the weather.
        eventually {
          watch.sentAny { it.str("cmd") == "clock" && it.str("timeZone") == "Europe/London" }
        }
        eventually { watch.sentAny { it.str("cmd") == "battery" && it.str("level") == "80" } }
        eventually { watch.sentAny { it.str("cmd") == "weather" } }
        // The weather in the slot taking a ranged value is one, from the day's low to its high.
        eventually {
          watch.sentAny {
            it.str("op") == "complication" && it.str("slot") == "2" && it.str("text") == "7°"
          }
        }
        val weather =
          synchronized(watch.sent) { watch.sent.toList() }
            .last { it.str("op") == "complication" && it.str("slot") == "2" }
        assertEquals("5", weather.str("type"))
        assertEquals("4.1", weather.str("min"))
        c.close()
      }

      test("without a battery or a place, the desktop offers only what it has") {
        val c = started(complications(DeskClockComplicationsWatch(), battery = null, place = null))
        assertEquals(
          mapOf(1 to "com.example.face/com.example.face.Taps", 2 to "none", 3 to "none"),
          c.effective(),
        )
        val options = c.options(c.slots()[1]).map { it.value }
        assertEquals(listOf("default", "none", "com.example.face/com.example.face.Taps"), options)
        c.close()
      }

      test("a menu choice is applied and kept, a launch's choice wins") {
        val state = File(root, "choices.json")
        val watch = DeskClockComplicationsWatch()
        val c = started(complications(watch, state = state))
        c.choose(3, "sun")
        c.choose(1, "none")
        eventually { watch.sentAny { it.str("op") == "uncomplication" && it.str("slot") == "1" } }
        assertEquals("sun", c.effective()[3])
        // A slot left to its default keeps it, whatever the others chose.
        assertEquals("weather", c.effective()[2])
        c.close()
        val again =
          started(
            complications(
              DeskClockComplicationsWatch(),
              launch = mapOf(3 to "battery"),
              state = state,
            ),
          )
        assertEquals("none", again.choice(1))
        assertEquals("battery", again.choice(3))
        again.close()
      }

      test("the desktop data's types, places and next sun") {
        assertEquals(5, DeskClockComplications.pickType(listOf(5, 3), hasValue = true))
        assertEquals(3, DeskClockComplications.pickType(listOf(5, 3), hasValue = false))
        assertEquals(4, DeskClockComplications.pickType(listOf(4), hasValue = false))
        assertNull(DeskClockComplications.pickType(listOf(7, 8), hasValue = true))
        assertEquals("top", DeskClockComplications.where(227, 100, 454))
        assertEquals("centre", DeskClockComplications.where(227, 230, 454))
        assertEquals(3 to "weather", DeskClockComplications.parseChoice("3=weather"))
        assertEquals(
          1 to "a.b/a.b.C@RANGED_VALUE",
          DeskClockComplications.parseChoice("1=a.b/a.b.C@RANGED_VALUE"),
        )
        assertNull(DeskClockComplications.parseChoice("x=weather"))
        assertNull(DeskClockComplications.parseChoice("1=rainbow"))

        val c = complications(DeskClockComplicationsWatch())
        val report = OpenMeteo.report(Json.parseToJsonElement(forecast).jsonObject, london, false)
        val morning = LocalDateTime.of(2026, 11, 28, 6, 0)
        assertEquals(
          "Sunrise" to LocalDateTime.of(2026, 11, 28, 7, 42),
          c.nextSunEvent(report, morning),
        )
        assertEquals("Sunset", c.nextSunEvent(report, morning.withHour(12))!!.first)
        assertEquals(
          "Sunrise" to LocalDateTime.of(2026, 11, 29, 7, 42),
          c.nextSunEvent(report, morning.withHour(20)),
        )
        c.close()
      }

      test("a slot taking only a ranged value gets the weather once the forecast gives it one") {
        val rangedOnly =
          """{"slots":[{"id":7,"enabled":true,"supportedTypes":[5],"bounds":{"centerX":227,"centerY":100}}]}"""
        val sent = mutableListOf<JsonObject>()
        val forecastGate = java.util.concurrent.CountDownLatch(1)
        val c =
          DeskClockComplications(
            DeskClock.Face(DeskClock.Kind.SERVICE, "com.example.face", "com.example.face.F"),
            { command ->
              synchronized(sent) { sent += command }
              CompletableFuture.completedFuture(
                if (command["op"]?.jsonPrimitive?.content == "status")
                  Json.parseToJsonElement(rangedOnly).jsonObject
                else JsonObject(emptyMap()),
              )
            },
            log = {},
            launchChoices = mapOf(7 to "weather"),
            weatherPlace = "51.5,-0.12",
            // The forecast comes after the slots are first filled.
            weather =
              OpenMeteo {
                forecastGate.await()
                forecast
              },
            battery = { null },
            zone = { ZoneId.of("Europe/London") },
            is24Hour = true,
            fahrenheit = false,
          )
        c.start(454)
        eventually { c.slots().isNotEmpty() }
        Thread.sleep(200)
        fun weatherSent() =
          synchronized(sent) { sent.toList() }
            .any { it.str("op") == "complication" && it.str("slot") == "7" }
        // No value yet: a ranged-only slot cannot show the placeholder.
        assertFalse(weatherSent())
        forecastGate.countDown()
        eventually { weatherSent() }
        c.close()
      }

      test("a slot chosen empty is cleared at once, one left to an empty default is not") {
        val watch = DeskClockComplicationsWatch()
        val c =
          started(complications(watch, launch = mapOf(2 to "none"), battery = null, place = null))
        eventually { watch.sentAny { it.str("op") == "uncomplication" && it.str("slot") == "2" } }
        // Slot 3's default is empty here (no weather, no battery): the face keeps whatever it
        // shows.
        assertFalse(watch.sentAny { it.str("op") == "uncomplication" && it.str("slot") == "3" })
        c.close()
      }

      test(
        "a wff face's own defaults, the desktop standing in for weather, sun and battery, the rest staying",
      ) {
        val xml =
          """
      <WatchFace><Scene>
        <ComplicationSlot slotId="1"><DefaultProviderPolicy primaryProvider="com.fitbit/x.StepsService" primaryProviderType="SHORT_TEXT" defaultSystemProvider="STEP_COUNT"/></ComplicationSlot>
        <ComplicationSlot slotId="2"><DefaultProviderPolicy primaryProvider="com.google.android.apps.weather/x.solar.SolarComplicationService" defaultSystemProvider="SUNRISE_SUNSET"/></ComplicationSlot>
        <ComplicationSlot slotId="3"><DefaultProviderPolicy primaryProvider="com.google.android.apps.weather/x.currentweather.CWComplicationService"/></ComplicationSlot>
        <ComplicationSlot slotId="4"><DefaultProviderPolicy defaultSystemProvider="WATCH_BATTERY"/></ComplicationSlot>
        <ComplicationSlot slotId="5"><DefaultProviderPolicy defaultSystemProvider="EMPTY"/></ComplicationSlot>
        <ComplicationSlot slotId="6"></ComplicationSlot>
      </Scene></WatchFace>
      """
        assertEquals(
          listOf(DeskClock.FACE_OWN, "sun", "weather", "battery", null, null),
          DeskClock.slotDefaults(xml),
        )
        val six =
          """{"slots":[""" +
            (11..16).joinToString(",") { """{"id":$it,"enabled":true,"supportedTypes":[3,5]}""" } +
            "]}"
        val c =
          DeskClockComplications(
            DeskClock.Face(
              DeskClock.Kind.WFF,
              "net.example.face",
              slotDefaults = DeskClock.slotDefaults(xml),
            ),
            { command ->
              CompletableFuture.completedFuture(
                if (command["op"]?.jsonPrimitive?.content == "status")
                  Json.parseToJsonElement(six).jsonObject
                else JsonObject(emptyMap()),
              )
            },
            log = {},
            weatherPlace = "51.5,-0.12",
            weather = OpenMeteo { forecast },
            battery = { HostData.Battery(50, false) },
            zone = { ZoneId.of("Europe/London") },
            is24Hour = true,
            fahrenheit = false,
          )
        c.start(454)
        eventually { c.slots().size == 6 }
        // Steps stay the face's; the sun, weather and battery are the desktop's; with all three
        // standing in, the slots without a default are left empty.
        assertEquals(
          mapOf(
            11 to "none",
            12 to "sun",
            13 to "weather",
            14 to "battery",
            15 to "none",
            16 to "none",
          ),
          c.effective(),
        )
        c.close()
      }

      test("a disabled slot does not shift the defaults of the slots after it") {
        // The runtime numbers the slots its own way (here 11, 12) and the weather slot is disabled.
        val c =
          wffModel(
            weatherThenSteps,
            """{"slots":[{"id":11,"enabled":false,"supportedTypes":[3]},{"id":12,"enabled":true,"supportedTypes":[3]}]}""",
          )
        c.start(454)
        eventually { c.slots().size == 1 }
        // The steps slot keeps the face's own default: the desktop's weather is not put over it.
        assertEquals(mapOf(12 to "none"), c.effective())
        c.close()
      }

      test("slots are matched by their xml ids where the host reports the same ids") {
        val c =
          wffModel(
            weatherThenSteps,
            """{"slots":[{"id":2,"enabled":true,"supportedTypes":[3]},{"id":1,"enabled":true,"supportedTypes":[3]}]}""",
          )
        c.start(454)
        eventually { c.slots().size == 2 }
        assertEquals(mapOf(2 to "none", 1 to "weather"), c.effective())
        c.close()
      }
    }
}

private class DeskClockComplicationsFixture {
  val root: File = Files.createTempDirectory("complications").toFile()

  // ---- Open-Meteo ------------------------------------------------------------------------------
  val forecast =
    """
    {"latitude":51.5,"longitude":-0.12,"timezone":"Europe/London",
     "current":{"time":"2026-11-28T14:00","temperature_2m":7.4,"weather_code":61,"is_day":1},
     "hourly":{"time":["2026-11-28T14:00","2026-11-28T15:00","2026-11-28T16:00"],
               "temperature_2m":[7.4,7.0,6.1],"weather_code":[61,3,0],"is_day":[1,1,0],"uv_index":[0.4,0.2,0]},
     "daily":{"time":["2026-11-28","2026-11-29"],"weather_code":[61,2],
              "temperature_2m_max":[9.8,11.0],"temperature_2m_min":[4.1,5.0],
              "precipitation_probability_max":[85,30],"uv_index_max":[0.9,1.2],
              "sunrise":["2026-11-28T07:42","2026-11-29T07:43"],"sunset":["2026-11-28T15:56","2026-11-29T15:55"]}}
    """
      .trimIndent()

  val london = OpenMeteo.Place("London", 51.5, -0.12)

  // ---- the choices -----------------------------------------------------------------------------
  val face =
    DeskClock.Face(
      DeskClock.Kind.SERVICE,
      "com.example.face",
      "com.example.face.F",
      listOf("com.example.face.Taps"),
    )

  fun complications(
    watch: DeskClockComplicationsWatch,
    launch: Map<Int, String> = emptyMap(),
    state: File? = null,
    battery: HostData.Battery? = HostData.Battery(80, false),
    place: String? = "51.5,-0.12",
  ) =
    DeskClockComplications(
      face,
      watch::send,
      log = {},
      launchChoices = launch,
      stateFile = state,
      weatherPlace = place,
      weather = OpenMeteo { forecast },
      battery = { battery },
      zone = { ZoneId.of("Europe/London") },
      is24Hour = true,
      fahrenheit = false,
    )

  fun started(c: DeskClockComplications): DeskClockComplications {
    c.start(454)
    // The start runs on the model's own thread: wait for the slots.
    eventually { c.slots().isNotEmpty() }
    return c
  }

  /** Waits up to five seconds for [condition]: the model works on a thread of its own. */
  fun eventually(condition: () -> Boolean) {
    val until = System.currentTimeMillis() + 5_000
    while (!condition() && System.currentTimeMillis() < until) Thread.sleep(20)
    assertTrue(condition(), "not within 5 s")
  }

  fun DeskClockComplicationsWatch.sentAny(test: (JsonObject) -> Boolean): Boolean =
    synchronized(sent) { sent.toList() }.any(test)

  fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content

  fun wffModel(xml: String, status: String): DeskClockComplications {
    val slots = DeskClock.slots(xml)
    return DeskClockComplications(
      DeskClock.Face(
        DeskClock.Kind.WFF,
        "net.example.face",
        slotDefaults = slots.map { it.second },
        slotIds = slots.map { it.first ?: -1 },
      ),
      { command ->
        CompletableFuture.completedFuture(
          if (command["op"]?.jsonPrimitive?.content == "status")
            Json.parseToJsonElement(status).jsonObject
          else JsonObject(emptyMap()),
        )
      },
      log = {},
      weatherPlace = "51.5,-0.12",
      weather = OpenMeteo { forecast },
      battery = { null },
      zone = { ZoneId.of("Europe/London") },
      is24Hour = true,
      fahrenheit = false,
    )
  }

  val weatherThenSteps =
    """
    <WatchFace><Scene>
      <ComplicationSlot slotId="1"><DefaultProviderPolicy primaryProvider="com.google.android.apps.weather/x.CWComplicationService"/></ComplicationSlot>
      <ComplicationSlot slotId="2"><DefaultProviderPolicy primaryProvider="com.fitbit/x.StepsService"/></ComplicationSlot>
    </Scene></WatchFace>
    """
}

/** A watch with three slots that answers every command, recording them. */
private class DeskClockComplicationsWatch {
  val sent = mutableListOf<JsonObject>()

  fun send(command: JsonObject): CompletableFuture<JsonObject> {
    synchronized(sent) { sent += command }
    val op = command["op"]?.jsonPrimitive?.content
    return CompletableFuture.completedFuture(
      if (op == "status") Json.parseToJsonElement(STATUS).jsonObject else JsonObject(emptyMap()),
    )
  }

  companion object {
    const val STATUS =
      """{"slots":[
          {"id":1,"enabled":true,"supportedTypes":[3],"bounds":{"centerX":227,"centerY":327}},
          {"id":2,"enabled":true,"supportedTypes":[5,3],"bounds":{"centerX":122,"centerY":227}},
          {"id":3,"enabled":true,"supportedTypes":[3],"bounds":{"centerX":332,"centerY":227}}]}"""
  }
}
