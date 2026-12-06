package ee.schimke.composeai.cli.simulator.device

import com.android.emulator.control.DisplayPowerModeNotification
import com.android.emulator.control.EmulatorControllerGrpc
import com.android.emulator.control.KeyboardEvent
import com.android.emulator.control.LogMessage
import com.android.emulator.control.LogcatEntry
import com.android.emulator.control.Notification
import com.android.emulator.control.ParameterValue
import com.android.emulator.control.PhysicalModelValue
import com.android.emulator.control.Posture
import com.android.emulator.control.SensorValue
import com.android.emulator.control.Touch
import com.android.emulator.control.TouchEvent
import com.google.protobuf.Empty
import ee.schimke.composeai.cli.simulator.ApkFormFactor
import io.grpc.CallCredentials
import io.grpc.Context
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.stub.StreamObserver
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class EmulatorInputAndStreamsTest {

  private fun freePort(): Int =
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

  private fun bearer(token: String): CallCredentials =
    object : CallCredentials() {
      override fun applyRequestMetadata(
        requestInfo: RequestInfo,
        appExecutor: Executor,
        applier: MetadataApplier,
      ) {
        val headers = Metadata()
        headers.put(
          Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
          "Bearer $token",
        )
        applier.apply(headers)
      }
    }

  private fun withFakeDevice(
    clockMs: () -> Long = System::currentTimeMillis,
    block: (device: VirtualDevice, grpc: EmulatorGrpc, commands: () -> List<JsonObject>) -> Unit,
  ) {
    val dir = Files.createTempDirectory("emu-input-streams-test").toFile()
    val logFile = File(dir, "commands.jsonl")
    val script = File(dir, "fake_sim.py")
    script.writeText(
      """
      import json, sys

      log_path = sys.argv[1]
      state = {
          "screen": "on",
          "posture": "flat",
          "hingeAngle": 180.0,
          "sensors": {"light": [400.0], "temperature": [21.5]},
          "logs": [
              {"time": "12-05 10:00:00.001", "pid": 4242, "level": "I", "tag": "App", "message": "booted"},
              {"time": "12-05 10:00:00.002", "pid": 4242, "level": "W", "tag": "Net", "message": "slow"},
          ],
      }

      print(json.dumps({"event": "ready"}), flush=True)
      for raw in sys.stdin:
          raw = raw.strip()
          if not raw:
              continue
          msg = json.loads(raw)
          with open(log_path, "a", encoding="utf-8") as fh:
              fh.write(json.dumps(msg) + "\n")
          cmd = msg.get("cmd")
          req_id = msg.get("id")
          result = {}
          if cmd == "display":
              result["hinge"] = {"posture": state["posture"], "angle": state["hingeAngle"]}
              result["rotation"] = 0
          elif cmd == "fold":
              if "angle" in msg:
                  a = float(msg["angle"])
                  state["hingeAngle"] = a
                  state["posture"] = "closed" if a < 30 else ("half-opened" if a < 150 else "flat")
              elif msg.get("value") == "close":
                  state["posture"] = "closed"
                  state["hingeAngle"] = 0.0
              elif msg.get("value") == "half":
                  state["posture"] = "half-opened"
                  state["hingeAngle"] = 90.0
              else:
                  state["posture"] = "flat"
                  state["hingeAngle"] = 180.0
          elif cmd == "sensor":
              name = msg.get("name", "")
              if "values" in msg:
                  state["sensors"][name] = msg["values"]
              result["name"] = name
              result["values"] = state["sensors"].get(name, [0.0])
          elif cmd == "key":
              key = msg.get("key")
              if key == "POWER":
                  state["screen"] = "off" if state["screen"] == "on" else "on"
                  result["state"] = state["screen"]
              elif key == "SLEEP":
                  state["screen"] = "ambient"
                  result["state"] = state["screen"]
              elif key == "WAKEUP":
                  state["screen"] = "on"
                  result["state"] = state["screen"]
          elif cmd == "logcat":
              since = int(msg.get("since", 0))
              sliced = state["logs"][since:]
              result["entries"] = sliced
              result["lines"] = [f"{e['time']} {e['pid']} {e['pid']} {e['level']} {e['tag']}: {e['message']}" for e in sliced]
              result["next"] = len(state["logs"])
          reply = {"ok": True, "result": result}
          if req_id is not None:
              reply["id"] = req_id
          print(json.dumps(reply), flush=True)
      """
        .trimIndent(),
    )

    val dummyApk = File(dir, "system.apk").apply { writeBytes(ByteArray(0)) }
    val config =
      VirtualDevice.Config(
        consolePort = 5554,
        avdName = "Test_Phone",
        sdk = 35,
        formFactor = ApkFormFactor.PHONE,
        widthPx = 1080,
        heightPx = 2400,
        densityDpi = 420,
        dir = dir,
        systemApk = dummyApk,
        devicePreset = "foldable",
      )
    val device =
      VirtualDevice(
        config = config,
        simulatorCommand = { listOf("python3", "-u", script.absolutePath, logFile.absolutePath) },
        onLine = {},
        log = {},
      )
    val token = "test-token"
    val grpc = EmulatorGrpc(device, freePort(), token, clockMs = clockMs)
    try {
      device.start()
      device.simulator(10_000)
      grpc.start()
      val readCommands = {
        if (!logFile.exists()) emptyList()
        else
          logFile
            .readLines()
            .filter { it.isNotBlank() }
            .map { Json.parseToJsonElement(it).jsonObject }
      }
      block(device, grpc, readCommands)
    } finally {
      grpc.close()
      device.stop()
      dir.deleteRecursively()
    }
  }

  @Test
  fun `multi-touch pinch emits pointerDown, multi-pointer move, pointerUp, and preserves remaining pointer id`() =
    withFakeDevice { _, grpc, commands ->
      val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      try {
        val stub =
          EmulatorControllerGrpc.newBlockingStub(channel).withCallCredentials(bearer("test-token"))

        // 1. Standard single-finger tap with id=0 keeps legacy single-pointer touch command.
        stub.sendTouch(
          TouchEvent.newBuilder()
            .addTouches(Touch.newBuilder().setIdentifier(0).setX(100).setY(200).setPressure(1024))
            .build(),
        )
        stub.sendTouch(
          TouchEvent.newBuilder()
            .addTouches(Touch.newBuilder().setIdentifier(0).setX(100).setY(200).setPressure(0))
            .build(),
        )

        // 2. Two-finger pinch: both down in one TouchEvent, drag apart, then lift id=0 before id=1.
        stub.sendTouch(
          TouchEvent.newBuilder()
            .addTouches(Touch.newBuilder().setIdentifier(0).setX(200).setY(400).setPressure(1024))
            .addTouches(Touch.newBuilder().setIdentifier(1).setX(400).setY(400).setPressure(1024))
            .build(),
        )
        stub.sendTouch(
          TouchEvent.newBuilder()
            .addTouches(Touch.newBuilder().setIdentifier(0).setX(120).setY(400).setPressure(1024))
            .addTouches(Touch.newBuilder().setIdentifier(1).setX(480).setY(400).setPressure(1024))
            .build(),
        )
        stub.sendTouch(
          TouchEvent.newBuilder()
            .addTouches(Touch.newBuilder().setIdentifier(0).setX(120).setY(400).setPressure(0))
            .addTouches(Touch.newBuilder().setIdentifier(1).setX(480).setY(400).setPressure(1024))
            .build(),
        )
        stub.sendTouch(
          TouchEvent.newBuilder()
            .addTouches(Touch.newBuilder().setIdentifier(1).setX(500).setY(410).setPressure(1024))
            .build(),
        )
        stub.sendTouch(
          TouchEvent.newBuilder()
            .addTouches(Touch.newBuilder().setIdentifier(1).setX(500).setY(410).setPressure(0))
            .build(),
        )

        val touches = commands().filter { it["cmd"]?.jsonPrimitive?.contentOrNull == "touch" }
        assertEquals(
          listOf("down", "up", "down", "pointerDown", "move", "pointerUp", "move", "up"),
          touches.map { it["action"]?.jsonPrimitive?.contentOrNull },
        )

        // Legacy single-finger id=0 omits pointers array.
        assertNull(touches[0]["pointers"])
        assertNull(touches[1]["pointers"])

        // Multi-touch pointerDown carries both pointers and pointerIndex=1.
        assertEquals(1, touches[3]["pointerIndex"]?.jsonPrimitive?.intOrNull)
        assertEquals(2, (touches[3]["pointers"] as JsonArray).size)

        // Multi-touch move carries both updated coordinates.
        val movePointers = touches[4]["pointers"] as JsonArray
        assertEquals(120, movePointers[0].jsonObject["x"]?.jsonPrimitive?.intOrNull)
        assertEquals(480, movePointers[1].jsonObject["x"]?.jsonPrimitive?.intOrNull)

        // Lifting id=0 first emits pointerUp with pointerIndex=0 while both pointers are present.
        assertEquals(0, touches[5]["pointerIndex"]?.jsonPrimitive?.intOrNull)
        assertEquals(2, (touches[5]["pointers"] as JsonArray).size)

        // Subsequent single-finger move/up for remaining id=1 keeps pointers array so pointerId=1
        // is preserved.
        val remainingMovePointers = touches[6]["pointers"] as JsonArray
        assertEquals(1, remainingMovePointers.size)
        assertEquals(1, remainingMovePointers[0].jsonObject["id"]?.jsonPrimitive?.intOrNull)
        assertEquals(500, remainingMovePointers[0].jsonObject["x"]?.jsonPrimitive?.intOrNull)
        val remainingUpPointers = touches[7]["pointers"] as JsonArray
        assertEquals(1, remainingUpPointers.size)
        assertEquals(1, remainingUpPointers[0].jsonObject["id"]?.jsonPrimitive?.intOrNull)
      } finally {
        channel.shutdownNow()
      }
    }

  @Test
  fun `key long-press, wear button aliases, and displayPowerMode notifications work`() {
    val now = AtomicLong(1_000L)
    withFakeDevice(clockMs = { now.get() }) { _, grpc, commands ->
      val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      val ctx = Context.current().withCancellation()
      try {
        val stub =
          EmulatorControllerGrpc.newBlockingStub(channel).withCallCredentials(bearer("test-token"))
        val asyncStub =
          EmulatorControllerGrpc.newStub(channel).withCallCredentials(bearer("test-token"))

        val notifications = CopyOnWriteArrayList<Notification>()
        val bootedLatch = CountDownLatch(1)
        val powerLatch = CountDownLatch(3)
        ctx.run {
          asyncStub.streamNotification(
            Empty.getDefaultInstance(),
            object : StreamObserver<Notification> {
              override fun onNext(value: Notification) {
                notifications += value
                if (value.hasBooted()) bootedLatch.countDown()
                if (value.hasDisplayPowerMode()) powerLatch.countDown()
              }

              override fun onError(t: Throwable) = Unit

              override fun onCompleted() = Unit
            },
          )
        }
        assertTrue(bootedLatch.await(5, TimeUnit.SECONDS))

        // Short Power press (< 500ms) -> screen off, no longPress flag.
        stub.sendKey(
          KeyboardEvent.newBuilder()
            .setEventType(KeyboardEvent.KeyEventType.keydown)
            .setKey("Power")
            .build(),
        )
        now.addAndGet(150L)
        stub.sendKey(
          KeyboardEvent.newBuilder()
            .setEventType(KeyboardEvent.KeyEventType.keyup)
            .setKey("Power")
            .build(),
        )

        // Long Power press (>= 500ms, with repeated keydown while held) -> screen on,
        // longPress=true.
        stub.sendKey(
          KeyboardEvent.newBuilder()
            .setEventType(KeyboardEvent.KeyEventType.keydown)
            .setKey("Power")
            .build(),
        )
        now.addAndGet(300L)
        stub.sendKey(
          KeyboardEvent.newBuilder()
            .setEventType(KeyboardEvent.KeyEventType.keydown)
            .setKey("Power")
            .build(),
        )
        now.addAndGet(300L)
        stub.sendKey(
          KeyboardEvent.newBuilder()
            .setEventType(KeyboardEvent.KeyEventType.keyup)
            .setKey("Power")
            .build(),
        )

        // Sleep key -> ambient -> DOZE power mode.
        stub.sendKey(
          KeyboardEvent.newBuilder()
            .setEventType(KeyboardEvent.KeyEventType.keypress)
            .setKey("Sleep")
            .build(),
        )

        // Wear button aliases.
        for (alias in listOf("WearButton1", "WearButton2", "StemPrimary")) {
          stub.sendKey(
            KeyboardEvent.newBuilder()
              .setEventType(KeyboardEvent.KeyEventType.keypress)
              .setKey(alias)
              .build(),
          )
        }

        assertTrue(powerLatch.await(5, TimeUnit.SECONDS))
        val powerModes =
          notifications.filter { it.hasDisplayPowerMode() }.map { it.displayPowerMode.powerMode }
        assertEquals(
          listOf(
            DisplayPowerModeNotification.PowerMode.OFF,
            DisplayPowerModeNotification.PowerMode.ON,
            DisplayPowerModeNotification.PowerMode.DOZE,
          ),
          powerModes,
        )

        val keys = commands().filter { it["cmd"]?.jsonPrimitive?.contentOrNull == "key" }
        assertEquals("POWER", keys[0]["key"]?.jsonPrimitive?.contentOrNull)
        assertFalse(keys[0]["longPress"]?.jsonPrimitive?.booleanOrNull == true)
        assertEquals("POWER", keys[1]["key"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, keys[1]["longPress"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(
          listOf("STEM_1", "STEM_2", "STEM_PRIMARY"),
          keys.takeLast(3).map { it["key"]?.jsonPrimitive?.contentOrNull },
        )
      } finally {
        ctx.cancel(null)
        channel.shutdownNow()
      }
    }
  }

  @Test
  fun `streamSensor and streamPhysicalModel deliver initial values and live updates`() =
    withFakeDevice { _, grpc, _ ->
      val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      val sensorCtx = Context.current().withCancellation()
      val physCtx = Context.current().withCancellation()
      try {
        val stub =
          EmulatorControllerGrpc.newBlockingStub(channel).withCallCredentials(bearer("test-token"))
        val asyncStub =
          EmulatorControllerGrpc.newStub(channel).withCallCredentials(bearer("test-token"))

        val lightEvents = CopyOnWriteArrayList<SensorValue>()
        val lightInitial = CountDownLatch(1)
        val lightUpdates = CountDownLatch(3)
        sensorCtx.run {
          asyncStub.streamSensor(
            SensorValue.newBuilder().setTarget(SensorValue.SensorType.LIGHT).build(),
            object : StreamObserver<SensorValue> {
              override fun onNext(value: SensorValue) {
                lightEvents += value
                lightInitial.countDown()
                lightUpdates.countDown()
              }

              override fun onError(t: Throwable) = Unit

              override fun onCompleted() = Unit
            },
          )
        }

        val postureEvents = CopyOnWriteArrayList<PhysicalModelValue>()
        val postureInitial = CountDownLatch(1)
        val postureUpdates = CountDownLatch(4)
        physCtx.run {
          asyncStub.streamPhysicalModel(
            PhysicalModelValue.newBuilder()
              .setTarget(PhysicalModelValue.PhysicalType.POSTURE)
              .build(),
            object : StreamObserver<PhysicalModelValue> {
              override fun onNext(value: PhysicalModelValue) {
                postureEvents += value
                postureInitial.countDown()
                postureUpdates.countDown()
              }

              override fun onError(t: Throwable) = Unit

              override fun onCompleted() = Unit
            },
          )
        }

        val hingeEvents = CopyOnWriteArrayList<PhysicalModelValue>()
        val hingeInitial = CountDownLatch(1)
        val hingeUpdates = CountDownLatch(4)
        physCtx.run {
          asyncStub.streamPhysicalModel(
            PhysicalModelValue.newBuilder()
              .setTarget(PhysicalModelValue.PhysicalType.HINGE_ANGLE0)
              .build(),
            object : StreamObserver<PhysicalModelValue> {
              override fun onNext(value: PhysicalModelValue) {
                hingeEvents += value
                hingeInitial.countDown()
                hingeUpdates.countDown()
              }

              override fun onError(t: Throwable) = Unit

              override fun onCompleted() = Unit
            },
          )
        }

        assertTrue(lightInitial.await(5, TimeUnit.SECONDS))
        assertTrue(postureInitial.await(5, TimeUnit.SECONDS))
        assertTrue(hingeInitial.await(5, TimeUnit.SECONDS))

        // Trigger updates via setSensor, setPhysicalModel, setPosture, and notifyPosture.
        stub.setSensor(
          SensorValue.newBuilder()
            .setTarget(SensorValue.SensorType.LIGHT)
            .setValue(ParameterValue.newBuilder().addData(950f))
            .build(),
        )
        stub.setPhysicalModel(
          PhysicalModelValue.newBuilder()
            .setTarget(PhysicalModelValue.PhysicalType.LIGHT)
            .setValue(ParameterValue.newBuilder().addData(1200f))
            .build(),
        )
        stub.setPosture(
          Posture.newBuilder().setValue(Posture.PostureValue.POSTURE_HALF_OPENED).build(),
        )
        grpc.notifyPosture("half-opened", hingeAngle = 120f)
        grpc.notifyPosture("closed")

        assertTrue(lightUpdates.await(5, TimeUnit.SECONDS))
        assertTrue(postureUpdates.await(5, TimeUnit.SECONDS))
        assertTrue(hingeUpdates.await(5, TimeUnit.SECONDS))

        assertEquals(listOf(400f, 950f, 1200f), lightEvents.map { it.value.dataList.first() })
        assertEquals(
          listOf(
            Posture.PostureValue.POSTURE_OPENED.number.toFloat(),
            Posture.PostureValue.POSTURE_HALF_OPENED.number.toFloat(),
            Posture.PostureValue.POSTURE_HALF_OPENED.number.toFloat(),
            Posture.PostureValue.POSTURE_CLOSED.number.toFloat(),
          ),
          postureEvents.map { it.value.dataList.first() },
        )
        assertEquals(listOf(180f, 90f, 120f, 0f), hingeEvents.map { it.value.dataList.first() })
      } finally {
        sensorCtx.cancel(null)
        physCtx.cancel(null)
        channel.shutdownNow()
      }
    }

  @Test
  fun `unary getLogcat supports Text and Parsed formats with start and next cursor`() =
    withFakeDevice { _, grpc, _ ->
      val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      try {
        val stub =
          EmulatorControllerGrpc.newBlockingStub(channel).withCallCredentials(bearer("test-token"))

        val text =
          stub.getLogcat(
            LogMessage.newBuilder().setStart(0).setSort(LogMessage.LogType.Text).build(),
          )
        assertEquals(2L, text.next)
        assertTrue("I App: booted" in text.contents, text.contents)
        assertTrue("W Net: slow" in text.contents, text.contents)

        val parsed =
          stub.getLogcat(
            LogMessage.newBuilder().setStart(0).setSort(LogMessage.LogType.Parsed).build(),
          )
        assertEquals(2L, parsed.next)
        assertEquals(2, parsed.entriesCount)
        assertEquals("App", parsed.getEntries(0).tag)
        assertEquals("booted", parsed.getEntries(0).msg)
        assertEquals(LogcatEntry.LogLevel.INFO, parsed.getEntries(0).level)
        assertEquals(LogcatEntry.LogLevel.WARN, parsed.getEntries(1).level)
        // Recorded timestamps preserve the 1 ms delta and remain stable across repeated reads.
        assertEquals(1L, parsed.getEntries(1).timestamp - parsed.getEntries(0).timestamp)
        val parsedAgain =
          stub.getLogcat(
            LogMessage.newBuilder().setStart(0).setSort(LogMessage.LogType.Parsed).build(),
          )
        assertEquals(parsed.getEntries(0).timestamp, parsedAgain.getEntries(0).timestamp)
        assertEquals(parsed.getEntries(1).timestamp, parsedAgain.getEntries(1).timestamp)

        // Incremental fetch from cursor returns empty until new logs arrive.
        val emptyNext =
          stub.getLogcat(
            LogMessage.newBuilder()
              .setStart(parsed.next)
              .setSort(LogMessage.LogType.Parsed)
              .build(),
          )
        assertEquals(2L, emptyNext.next)
        assertEquals(0, emptyNext.entriesCount)
      } finally {
        channel.shutdownNow()
      }
    }
}
