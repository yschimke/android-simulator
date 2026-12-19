package ee.schimke.composeai.cli.simulator.device

import com.android.emulator.control.AndroidEvent
import com.android.emulator.control.BatteryState
import com.android.emulator.control.BrightnessValue
import com.android.emulator.control.ClipData
import com.android.emulator.control.DisplayConfiguration
import com.android.emulator.control.DisplayConfigurations
import com.android.emulator.control.DisplayMode
import com.android.emulator.control.DisplayModeValue
import com.android.emulator.control.EmulatorControllerGrpc
import com.android.emulator.control.Fingerprint
import com.android.emulator.control.GpsState
import com.android.emulator.control.InputEvent
import com.android.emulator.control.KeyboardEvent
import com.android.emulator.control.MicrophoneState
import com.android.emulator.control.MouseEvent
import com.android.emulator.control.Notification
import com.android.emulator.control.PaneEntry
import com.android.emulator.control.ParameterValue
import com.android.emulator.control.Pen
import com.android.emulator.control.PenEvent
import com.android.emulator.control.PhoneResponse
import com.android.emulator.control.PhysicalModelValue
import com.android.emulator.control.Posture
import com.android.emulator.control.SensorValue
import com.android.emulator.control.SmsMessage
import com.android.emulator.control.ThemingStyle
import com.android.emulator.control.Touch
import com.android.emulator.control.TouchEvent
import com.android.emulator.control.TouchpadEvent
import com.android.emulator.control.UiControllerGrpc
import com.android.emulator.control.WheelEvent
import com.google.protobuf.Empty
import ee.schimke.composeai.cli.simulator.ApkFormFactor
import io.grpc.CallCredentials
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.stub.StreamObserver
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

class EmulatorTransportTest {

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

  /**
   * Starts a lightweight fake simulator JVM-protocol process (written in Python) that logs every
   * control command to [logFile] and replies with realistic simulator state.
   */
  private fun withFakeDevice(
    formFactor: ApkFormFactor = ApkFormFactor.PHONE,
    devicePreset: String? = null,
    widthPx: Int = 1080,
    heightPx: Int = 2400,
    densityDpi: Int = 420,
    block:
      (
        device: VirtualDevice,
        grpc: EmulatorGrpc,
        console: EmulatorConsole,
        commands: () -> List<JsonObject>,
      ) -> Unit,
  ) {
    val dir = Files.createTempDirectory("emu-transport-test").toFile()
    val logFile = File(dir, "commands.jsonl")
    val script = File(dir, "fake_sim.py")
    val presetPy = devicePreset?.let { "\"$it\"" } ?: "None"
    val posturePy = if (devicePreset == "foldable") "\"flat\"" else "\"none\""
    script.writeText(
      """
      import json, sys

      log_path = sys.argv[1]
      state = {
          "preset": $presetPy,
          "posture": $posturePy,
          "hingeAngle": 180.0,
          "rotation": 0,
          "width": $widthPx,
          "height": $heightPx,
          "dpi": $densityDpi,
          "battery": {"level": 85, "plugged": "usb", "status": "charging", "health": "good", "present": True},
          "location": {"lat": 37.422, "lng": -122.084, "altitude": 10.0, "speed": 1.5, "bearing": 45.0},
          "clipboard": "initial clip",
          "brightness": "180",
          "sensors": {"temperature": [22.5], "light": [400.0], "heart-rate": [72.0], "hinge-angle": [180.0]},
          "displays": [{"id": 0, "width": $widthPx, "height": $heightPx, "densityDpi": $densityDpi}],
          "nextDisplayId": 1,
      }

      sys.stdout.write(json.dumps({"event": "ready", "info": {"width": state["width"], "height": state["height"]}}) + "\n")
      sys.stdout.flush()

      for raw in sys.stdin:
          raw = raw.strip()
          if not raw:
              continue
          msg = json.loads(raw)
          cmd = msg.get("cmd")
          req_id = msg.get("id")
          with open(log_path, "a") as f:
              f.write(json.dumps(msg) + "\n")
          if cmd == "quit":
              sys.stdout.write(json.dumps({"id": req_id, "ok": True, "result": {"quitting": True}}) + "\n")
              sys.stdout.flush()
              break
          res = {}
          if cmd == "display":
              res = {
                  "preset": state["preset"],
                  "width": state["width"],
                  "height": state["height"],
                  "density": state["dpi"] / 160.0,
                  "rotation": state["rotation"],
                  "fold": {"posture": "none" if state["posture"] == "shut" else state["posture"], "hingeAngle": state["hingeAngle"]},
                  "hinge": {"angle": state["hingeAngle"], "posture": state["posture"]},
              }
          elif cmd == "fold":
              if "angle" in msg:
                  ang = float(msg["angle"])
                  state["hingeAngle"] = ang
                  state["posture"] = "shut" if ang < 30 else ("half-opened" if ang < 150 else "flat")
              elif "value" in msg:
                  v = msg["value"]
                  if v in ("close", "closed", "shut", "fold"):
                      state["hingeAngle"] = 0.0
                      state["posture"] = "shut"
                  elif v in ("half", "half-opened"):
                      state["hingeAngle"] = 90.0
                      state["posture"] = "half-opened"
                  else:
                      state["hingeAngle"] = 180.0
                      state["posture"] = "flat"
              res = {"hinge": {"angle": state["hingeAngle"], "posture": state["posture"]}}
          elif cmd == "posture":
              if "value" in msg:
                  state["posture"] = msg["value"]
                  state["hingeAngle"] = 0.0 if msg["value"] == "closed" else (90.0 if msg["value"] in ("half-opened", "book", "tabletop") else 180.0)
              res = {"fold": {"posture": state["posture"], "hingeAngle": state["hingeAngle"]}}
          elif cmd == "device":
              state["preset"] = msg.get("value")
              res = {"preset": state["preset"]}
          elif cmd == "rotate":
              state["rotation"] = int(msg.get("value", (state["rotation"] + 90) % 360))
              res = {"rotation": state["rotation"]}
          elif cmd == "battery":
              for k in ("level", "plugged", "status", "health", "present"):
                  if k in msg:
                      state["battery"][k] = msg[k]
              res = dict(state["battery"])
          elif cmd == "location":
              if "lat" in msg and "lng" in msg:
                  state["location"]["lat"] = msg["lat"]
                  state["location"]["lng"] = msg["lng"]
                  for k in ("altitude", "speed", "bearing"):
                      if k in msg:
                          state["location"][k] = msg[k]
              res = dict(state["location"])
          elif cmd == "clipboard":
              if "text" in msg:
                  state["clipboard"] = msg["text"]
              res = {"items": [{"text": state["clipboard"]}]}
          elif cmd == "sensor":
              name = msg.get("name")
              if not name:
                  res = {"sensors": state["sensors"], "output": "\n".join(f"{k}: enabled." for k in state["sensors"])}
              else:
                  if "values" in msg:
                      state["sensors"][name] = msg["values"]
                  vals = state["sensors"].get(name, [0.0])
                  res = {"name": name, "values": vals, "output": f"{name} = " + ":".join(str(v) for v in vals)}
          elif cmd == "settings":
              if msg.get("op") == "put" and msg.get("key") == "screen_brightness":
                  state["brightness"] = str(msg.get("value"))
              res = {"value": state["brightness"], "output": state["brightness"]}
          elif cmd == "displays":
              action = msg.get("action", "list")
              if action == "add":
                  dpi = int(msg.get("density", 160))
                  d = {
                      "id": state["nextDisplayId"],
                      "width": int(msg["widthDp"]) * dpi // 160,
                      "height": int(msg["heightDp"]) * dpi // 160,
                      "densityDpi": dpi,
                  }
                  state["nextDisplayId"] += 1
                  state["displays"].append(d)
                  res = d
              elif action == "remove":
                  rid = int(msg["display"])
                  state["displays"] = [d for d in state["displays"] if d["id"] != rid]
                  res = {"removed": {"id": rid}}
              elif action == "change":
                  cid = int(msg["display"])
                  dpi = int(msg.get("density", 160))
                  for d in state["displays"]:
                      if d["id"] == cid:
                          d["width"] = int(msg["widthDp"]) * dpi // 160
                          d["height"] = int(msg["heightDp"]) * dpi // 160
                          d["densityDpi"] = dpi
                          res = d
              else:
                  res = {"displays": state["displays"]}
          elif cmd == "network":
              res = {"mode": "wifi", "data": True, "latencyMs": msg.get("latencyMs", 0), "kbps": msg.get("kbps", 0)}
          sys.stdout.write(json.dumps({"id": req_id, "ok": True, "result": res}) + "\n")
          sys.stdout.flush()
      """
        .trimIndent(),
    )
    val consolePort = freePort()
    val config =
      VirtualDevice.Config(
        formFactor = formFactor,
        sdk = 35,
        consolePort = consolePort,
        avdName = "Test_Device",
        dir = dir,
        systemApk = File(dir, "system.apk"),
        widthPx = widthPx,
        heightPx = heightPx,
        densityDpi = densityDpi,
        devicePreset = devicePreset,
      )
    val device =
      VirtualDevice(
        config = config,
        simulatorCommand = { listOf("python3", "-u", script.absolutePath, logFile.absolutePath) },
        onLine = {},
        log = {},
      )
    val grpcRef = java.util.concurrent.atomic.AtomicReference<EmulatorGrpc?>(null)
    val console =
      EmulatorConsole(
          device,
          dir.absolutePath,
          { null },
          onPostureChanged = { grpcRef.get()?.notifyPosture(it) },
        )
        .start()
    val grpc = EmulatorGrpc(device, 0, "secret-token").start().also { grpcRef.set(it) }
    try {
      device.start()
      device.simulator()
      block(device, grpc, console) {
        if (!logFile.exists()) emptyList()
        else
          logFile
            .readLines()
            .filter { it.isNotBlank() }
            .map { Json.parseToJsonElement(it) as JsonObject }
      }
    } finally {
      grpc.close()
      console.close()
      device.stop()
      dir.deleteRecursively()
    }
  }

  @Test
  fun `AvdFiles advertises foldable hinge, AI glasses touchpad, XR, Car, and virtual sensors`() {
    val dir = Files.createTempDirectory("avd-meta").toFile()
    try {
      val foldableConfig =
        VirtualDevice.Config(
          formFactor = ApkFormFactor.PHONE,
          sdk = 35,
          consolePort = 5554,
          avdName = "Compose_Preview_Foldable",
          dir = dir,
          systemApk = File(dir, "sys.apk"),
          widthPx = 1766,
          heightPx = 2208,
          densityDpi = 420,
          devicePreset = "foldable",
        )
      val foldableHw = AvdFiles.hardware(foldableConfig).toMap()
      assertEquals("pixel_fold", foldableHw["hw.device.name"])
      assertEquals("yes", foldableHw["hw.sensor.hinge"])
      assertEquals("1", foldableHw["hw.sensor.hinge.count"])
      assertEquals("0-180", foldableHw["hw.sensor.hinge.ranges"])
      assertEquals("180", foldableHw["hw.sensor.hinge.defaults"])
      assertEquals("1, 2, 3", foldableHw["hw.sensor.posture_list"])
      assertEquals(
        "0-30, 30-150, 150-180",
        foldableHw["hw.sensor.hinge_angles_posture_definitions"],
      )
      assertEquals("1", foldableHw["hw.sensor.hinge.fold_to_displayRegion.0.1_at_posture"])
      assertEquals("yes", foldableHw["hw.accelerometer"])
      assertEquals("yes", foldableHw["hw.gps"])

      val glimmerConfig =
        foldableConfig.copy(
          formFactor = ApkFormFactor.GLIMMER,
          avdName = "Compose_Preview_AI_Glasses",
          widthPx = 450,
          heightPx = 394,
          densityDpi = 160,
          devicePreset = null,
        )
      val glimmerHw = AvdFiles.hardware(glimmerConfig).toMap()
      assertEquals("ai_glasses_device", glimmerHw["hw.device.name"])
      assertEquals("ai-glasses", glimmerHw["tag.id"])
      assertEquals("yes", glimmerHw["hw.touchpad"])
      assertEquals("yes", glimmerHw["hw.dPad"])
      assertEquals("no", glimmerHw["hw.sensor.hinge"])

      val xrHw = AvdFiles.hardware(glimmerConfig.copy(formFactor = ApkFormFactor.XR)).toMap()
      assertEquals("xr_headset_device", xrHw["hw.device.name"])
      assertEquals("google-xr", xrHw["tag.id"])

      val carHw = AvdFiles.hardware(glimmerConfig.copy(formFactor = ApkFormFactor.CAR)).toMap()
      assertEquals("automotive_1024p_landscape", carHw["hw.device.name"])
      assertEquals("android-automotive", carHw["tag.id"])

      val glimmerDevice =
        VirtualDevice(glimmerConfig, simulatorCommand = { emptyList() }, onLine = {}, log = {})
      assertTrue("android.hardware.type.xr_peripheral" in glimmerDevice.packages.features())
      assertFalse("android.hardware.touchscreen.multitouch" in glimmerDevice.packages.features())

      val foldableDevice =
        VirtualDevice(foldableConfig, simulatorCommand = { emptyList() }, onLine = {}, log = {})
      assertTrue("android.hardware.sensor.hinge_angle" in foldableDevice.packages.features())
      // libGDX offers touch controls only on a multitouch screen.
      assertTrue("android.hardware.touchscreen.multitouch" in foldableDevice.packages.features())
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun `gRPC controls foldable posture, hinge angle, resizable modes, Extended Controls, and UiController`() {
    withFakeDevice(formFactor = ApkFormFactor.PHONE, devicePreset = "foldable") {
      _,
      grpc,
      _,
      commands ->
      val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      try {
        val stub =
          EmulatorControllerGrpc.newBlockingStub(channel)
            .withCallCredentials(bearer("secret-token"))
        val asyncStub =
          EmulatorControllerGrpc.newStub(channel).withCallCredentials(bearer("secret-token"))
        val uiStub =
          UiControllerGrpc.newBlockingStub(channel).withCallCredentials(bearer("secret-token"))

        // getStatus exposes platformConfig and multidisplay capability.
        val status = stub.getStatus(Empty.getDefaultInstance())
        assertEquals("yes", status.platformConfigMap["hw.sensor.hinge"])
        assertEquals("available", status.guestConfigMap["multidisplay"])

        // Subscribe to streamNotification to observe live posture & brightness notifications.
        val received = CopyOnWriteArrayList<Notification>()
        val postureLatch = CountDownLatch(1)
        val closedPostureLatch = CountDownLatch(1)
        asyncStub.streamNotification(
          Empty.getDefaultInstance(),
          object : StreamObserver<Notification> {
            override fun onNext(value: Notification) {
              received += value
              if (value.hasPosture()) {
                postureLatch.countDown()
                if (value.posture.value == Posture.PostureValue.POSTURE_CLOSED) {
                  closedPostureLatch.countDown()
                }
              }
            }

            override fun onError(t: Throwable) = Unit

            override fun onCompleted() = Unit
          },
        )
        assertTrue(postureLatch.await(5, TimeUnit.SECONDS))

        // Fold via setPosture and verify notification + getPhysicalModel.
        stub.setPosture(Posture.newBuilder().setValue(Posture.PostureValue.POSTURE_CLOSED).build())
        assertTrue(closedPostureLatch.await(5, TimeUnit.SECONDS))
        val pmPosture =
          stub.getPhysicalModel(
            PhysicalModelValue.newBuilder()
              .setTarget(PhysicalModelValue.PhysicalType.POSTURE)
              .build(),
          )
        assertEquals(
          Posture.PostureValue.POSTURE_CLOSED_VALUE.toFloat(),
          pmPosture.value.dataList.single(),
        )

        // Hinge angle via setPhysicalModel updates posture and reads back.
        stub.setPhysicalModel(
          PhysicalModelValue.newBuilder()
            .setTarget(PhysicalModelValue.PhysicalType.HINGE_ANGLE0)
            .setValue(ParameterValue.newBuilder().addData(90f))
            .build(),
        )
        val pmAngle =
          stub.getPhysicalModel(
            PhysicalModelValue.newBuilder()
              .setTarget(PhysicalModelValue.PhysicalType.HINGE_ANGLE0)
              .build(),
          )
        assertEquals(90f, pmAngle.value.dataList.single())

        // Resizable display modes.
        stub.setDisplayMode(DisplayMode.newBuilder().setValue(DisplayModeValue.TABLET).build())
        assertEquals(
          DisplayModeValue.TABLET,
          stub.getDisplayMode(Empty.getDefaultInstance()).value,
        )

        // Battery read/write.
        val initialBattery = stub.getBattery(Empty.getDefaultInstance())
        assertEquals(85, initialBattery.chargeLevel)
        assertEquals(BatteryState.BatteryCharger.USB, initialBattery.charger)
        stub.setBattery(
          BatteryState.newBuilder()
            .setHasBattery(true)
            .setIsPresent(true)
            .setChargeLevel(25)
            .setCharger(BatteryState.BatteryCharger.NONE)
            .setStatus(BatteryState.BatteryStatus.DISCHARGING)
            .setHealth(BatteryState.BatteryHealth.OVERHEATED)
            .build(),
        )
        val updatedBattery = stub.getBattery(Empty.getDefaultInstance())
        assertEquals(25, updatedBattery.chargeLevel)
        assertEquals(BatteryState.BatteryCharger.NONE, updatedBattery.charger)
        assertEquals(BatteryState.BatteryHealth.OVERHEATED, updatedBattery.health)

        // GPS read/write.
        stub.setGps(
          GpsState.newBuilder()
            .setLatitude(51.5074)
            .setLongitude(-0.1278)
            .setAltitude(20.0)
            .setSpeed(5.0)
            .setBearing(180.0)
            .build(),
        )
        val gps = stub.getGps(Empty.getDefaultInstance())
        assertEquals(51.5074, gps.latitude, 0.0001)
        assertEquals(-0.1278, gps.longitude, 0.0001)

        // Clipboard read/write.
        stub.setClipboard(ClipData.newBuilder().setText("hello studio").build())
        assertEquals("hello studio", stub.getClipboard(Empty.getDefaultInstance()).text)

        // SMS and Fingerprint.
        val smsReply =
          stub.sendSms(
            SmsMessage.newBuilder().setSrcAddress("+15551234").setText("OTP 4242").build(),
          )
        assertEquals(PhoneResponse.Response.OK, smsReply.response)
        stub.sendFingerprint(Fingerprint.newBuilder().setIsTouching(true).setTouchId(1).build())

        // Virtual sensors.
        stub.setSensor(
          SensorValue.newBuilder()
            .setTarget(SensorValue.SensorType.TEMPERATURE)
            .setValue(ParameterValue.newBuilder().addData(31.5f))
            .build(),
        )
        val temp =
          stub.getSensor(
            SensorValue.newBuilder().setTarget(SensorValue.SensorType.TEMPERATURE).build(),
          )
        assertEquals(31.5f, temp.value.dataList.single(), 0.01f)

        // Brightness & Microphone.
        stub.setBrightness(
          BrightnessValue.newBuilder()
            .setTarget(BrightnessValue.LightType.LCD)
            .setValue(220)
            .build(),
        )
        assertEquals(
          220,
          stub
            .getBrightness(
              BrightnessValue.newBuilder().setTarget(BrightnessValue.LightType.LCD).build(),
            )
            .value,
        )
        stub.setMicrophoneState(MicrophoneState.newBuilder().setRealAudioEnabled(false).build())
        assertFalse(stub.getMicrophoneState(Empty.getDefaultInstance()).realAudioEnabled)

        // Multi-display add (non-sequential client ID 2 -> framework ID 1), input routing, resize,
        // and remove.
        val added =
          stub.setDisplayConfigurations(
            DisplayConfigurations.newBuilder()
              .addDisplays(
                DisplayConfiguration.newBuilder()
                  .setDisplay(2)
                  .setWidth(800)
                  .setHeight(600)
                  .setDpi(160),
              )
              .build(),
          )
        assertEquals(2, added.displaysCount)
        assertEquals(4, added.maxDisplays)
        assertEquals(listOf(0, 2), added.displaysList.map { it.display })
        // Touch targeting client display 2 translates to simulator display 1.
        stub.sendTouch(
          TouchEvent.newBuilder()
            .setDisplay(2)
            .addTouches(Touch.newBuilder().setX(40).setY(50).setPressure(100))
            .build(),
        )
        stub.sendTouch(
          TouchEvent.newBuilder()
            .setDisplay(2)
            .addTouches(Touch.newBuilder().setX(40).setY(50).setPressure(0))
            .build(),
        )
        // Reapplying with client ID 2 updates simulator display 1 in place rather than recreating.
        val resized =
          stub.setDisplayConfigurations(
            DisplayConfigurations.newBuilder()
              .addDisplays(
                DisplayConfiguration.newBuilder()
                  .setDisplay(2)
                  .setWidth(1024)
                  .setHeight(768)
                  .setDpi(160),
              )
              .build(),
          )
        assertEquals(listOf(0, 2), resized.displaysList.map { it.display })
        assertEquals(1024, resized.displaysList.first { it.display == 2 }.width)
        val afterTouchAndResize = commands()
        assertTrue(
          afterTouchAndResize.any {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "touch" &&
              it["display"]?.jsonPrimitive?.intOrNull == 1 &&
              it["x"]?.jsonPrimitive?.intOrNull == 40
          },
        )
        assertEquals(
          1,
          afterTouchAndResize.count {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "displays" &&
              it["action"]?.jsonPrimitive?.contentOrNull == "add"
          },
        )
        assertTrue(
          afterTouchAndResize.any {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "displays" &&
              it["action"]?.jsonPrimitive?.contentOrNull == "change" &&
              it["display"]?.jsonPrimitive?.intOrNull == 1
          },
        )
        // Removing client display 2 removes simulator display 1.
        val removed = stub.setDisplayConfigurations(DisplayConfigurations.newBuilder().build())
        assertEquals(listOf(0), removed.displaysList.map { it.display })

        // AndroidEvent SW_LID & PenEvent over streamInputEvent.
        val inputDone = CountDownLatch(1)
        val inputStream =
          asyncStub.streamInputEvent(
            object : StreamObserver<Empty> {
              override fun onNext(value: Empty) = Unit

              override fun onError(t: Throwable) = inputDone.countDown()

              override fun onCompleted() = inputDone.countDown()
            },
          )
        inputStream.onNext(
          InputEvent.newBuilder()
            .setAndroidEvent(
              AndroidEvent.newBuilder()
                .setType(EmulatorConsole.EV_SW)
                .setCode(EmulatorConsole.SW_LID)
                .setValue(1),
            )
            .build(),
        )
        inputStream.onNext(
          InputEvent.newBuilder()
            .setPenEvent(
              PenEvent.newBuilder()
                .addEvents(
                  Pen.newBuilder()
                    .setLocation(Touch.newBuilder().setX(50).setY(60).setPressure(100)),
                ),
            )
            .build(),
        )
        inputStream.onNext(
          InputEvent.newBuilder()
            .setPenEvent(
              PenEvent.newBuilder()
                .addEvents(
                  Pen.newBuilder().setLocation(Touch.newBuilder().setX(50).setY(60).setPressure(0)),
                ),
            )
            .build(),
        )
        inputStream.onCompleted()
        assertTrue(inputDone.await(5, TimeUnit.SECONDS))

        // UiController RPCs.
        assertTrue(
          uiStub
            .showExtendedControls(
              PaneEntry.newBuilder().setIndex(PaneEntry.PaneIndex.VIRT_SENSORS).build(),
            )
            .visibilityChanged,
        )
        assertFalse(
          uiStub
            .showExtendedControls(
              PaneEntry.newBuilder().setIndex(PaneEntry.PaneIndex.BATTERY).build(),
            )
            .visibilityChanged,
        )
        uiStub.setUiTheme(ThemingStyle.newBuilder().setStyle(ThemingStyle.Style.DARK).build())
        val userCfg = uiStub.getUserConfig(Empty.getDefaultInstance())
        assertTrue(userCfg.entriesList.any { it.key == "ui.theme" && it.value == "DARK" })
        assertTrue(uiStub.closeExtendedControls(Empty.getDefaultInstance()).visibilityChanged)

        // Verify key simulator commands arrived.
        val logged = commands()
        assertTrue(logged.any { it["cmd"]?.jsonPrimitive?.contentOrNull == "sms" })
        assertTrue(logged.any { it["cmd"]?.jsonPrimitive?.contentOrNull == "biometric" })
        assertTrue(
          logged.any {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "touch" &&
              it["action"]?.jsonPrimitive?.contentOrNull == "down" &&
              it["x"]?.jsonPrimitive?.intOrNull == 50
          },
        )
      } finally {
        channel.shutdownNow()
      }
    }
  }

  @Test
  fun `gRPC routes TouchpadEvent and Glimmer mouse, touch, wheel, and navigation keys to touchpad`() {
    withFakeDevice(
      formFactor = ApkFormFactor.GLIMMER,
      widthPx = 450,
      heightPx = 394,
      densityDpi = 160,
    ) { _, grpc, _, commands ->
      val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      try {
        val stub =
          EmulatorControllerGrpc.newBlockingStub(channel)
            .withCallCredentials(bearer("secret-token"))
        val asyncStub =
          EmulatorControllerGrpc.newStub(channel).withCallCredentials(bearer("secret-token"))

        // 1. Direct TouchpadEvent stream (down -> move -> up) in raw touchpad coords.
        val padDone = CountDownLatch(1)
        val input =
          asyncStub.streamInputEvent(
            object : StreamObserver<Empty> {
              override fun onNext(value: Empty) = Unit

              override fun onError(t: Throwable) = padDone.countDown()

              override fun onCompleted() = padDone.countDown()
            },
          )
        input.onNext(
          InputEvent.newBuilder()
            .setTouchpadEvent(
              TouchpadEvent.newBuilder()
                .addTouches(Touch.newBuilder().setX(200).setY(148).setPressure(100)),
            )
            .build(),
        )
        input.onNext(
          InputEvent.newBuilder()
            .setTouchpadEvent(
              TouchpadEvent.newBuilder()
                .addTouches(Touch.newBuilder().setX(1200).setY(148).setPressure(100)),
            )
            .build(),
        )
        input.onNext(
          InputEvent.newBuilder()
            .setTouchpadEvent(
              TouchpadEvent.newBuilder()
                .addTouches(Touch.newBuilder().setX(1200).setY(148).setPressure(0)),
            )
            .build(),
        )
        // 2. WheelEvent on Glimmer maps to swipe_forward / swipe_backward.
        input.onNext(
          InputEvent.newBuilder().setWheelEvent(WheelEvent.newBuilder().setDy(-120)).build(),
        )
        input.onCompleted()
        assertTrue(padDone.await(5, TimeUnit.SECONDS))

        // 3. Mouse click & drag on Glimmer viewport scales into touchpad coordinates (0..1541,
        // 0..296).
        stub.sendMouse(MouseEvent.newBuilder().setX(225).setY(197).setButtons(1).build())
        stub.sendMouse(MouseEvent.newBuilder().setX(225).setY(197).setButtons(0).build())

        // 4. TouchEvent on Glimmer also routes to touchpad.
        stub.sendTouch(
          TouchEvent.newBuilder()
            .addTouches(Touch.newBuilder().setX(450).setY(394).setPressure(100))
            .build(),
        )
        stub.sendTouch(
          TouchEvent.newBuilder()
            .addTouches(Touch.newBuilder().setX(450).setY(394).setPressure(0))
            .build(),
        )

        // 5. Navigation keys on Glimmer map to touchpad gestures.
        stub.sendKey(
          KeyboardEvent.newBuilder()
            .setEventType(KeyboardEvent.KeyEventType.keyup)
            .setKey("ArrowRight")
            .build(),
        )
        stub.sendKey(
          KeyboardEvent.newBuilder()
            .setEventType(KeyboardEvent.KeyEventType.keyup)
            .setKey("Enter")
            .build(),
        )

        val touchpadCmds =
          commands().filter { it["cmd"]?.jsonPrimitive?.contentOrNull == "touchpad" }
        // Direct TouchpadEvent down/move/up.
        assertTrue(
          touchpadCmds.any {
            it["action"]?.jsonPrimitive?.contentOrNull == "down" &&
              it["x"]?.jsonPrimitive?.intOrNull == 200
          },
        )
        assertTrue(
          touchpadCmds.any {
            it["action"]?.jsonPrimitive?.contentOrNull == "move" &&
              it["x"]?.jsonPrimitive?.intOrNull == 1200
          },
        )
        assertTrue(
          touchpadCmds.any {
            it["action"]?.jsonPrimitive?.contentOrNull == "up" &&
              it["x"]?.jsonPrimitive?.intOrNull == 1200
          },
        )
        // Wheel -> swipe_forward.
        assertTrue(
          touchpadCmds.any { it["gesture"]?.jsonPrimitive?.contentOrNull == "swipe_forward" },
        )
        // Mouse midpoint (225, 197) scaled to ~770, 148.
        assertTrue(
          touchpadCmds.any {
            it["action"]?.jsonPrimitive?.contentOrNull == "down" &&
              (it["x"]?.jsonPrimitive?.intOrNull ?: -1) in 765..775 &&
              (it["y"]?.jsonPrimitive?.intOrNull ?: -1) in 145..151
          },
        )
        // Touch corner (450, 394) scaled to (1541, 296).
        assertTrue(
          touchpadCmds.any {
            it["action"]?.jsonPrimitive?.contentOrNull == "down" &&
              it["x"]?.jsonPrimitive?.intOrNull == 1541 &&
              it["y"]?.jsonPrimitive?.intOrNull == 296
          },
        )
        // Enter key -> tap gesture.
        assertTrue(touchpadCmds.any { it["gesture"]?.jsonPrimitive?.contentOrNull == "tap" })
      } finally {
        channel.shutdownNow()
      }
    }
  }

  @Test
  fun `EmulatorConsole supports fold, unfold, posture, resize, power, sms, finger, sensor, physics, network, and auth token`() {
    val fakeHome = Files.createTempDirectory("emu-home").toFile()
    try {
      val tokenFile = EmulatorConsole.ensureAuthToken(fakeHome)
      assertTrue(tokenFile.exists())
      val tokenContent = tokenFile.readText().trim()
      assertTrue(tokenContent.isNotEmpty())
      runCatching { Files.getPosixFilePermissions(tokenFile.toPath()) }
        .getOrNull()
        ?.let { perms ->
          assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(perms))
        }
      // Calling again does not overwrite an existing token.
      assertEquals(tokenContent, EmulatorConsole.ensureAuthToken(fakeHome).readText().trim())
    } finally {
      fakeHome.deleteRecursively()
    }

    withFakeDevice(formFactor = ApkFormFactor.PHONE, devicePreset = "foldable") {
      _,
      _,
      console,
      commands ->
      Socket(InetAddress.getLoopbackAddress(), console.port).use { socket ->
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val out = socket.getOutputStream().bufferedWriter()

        fun readBlock(): String {
          val sb = StringBuilder()
          while (true) {
            val line = reader.readLine() ?: break
            sb.appendLine(line)
            if (line == "OK" || line.startsWith("KO:")) break
          }
          return sb.toString().trim()
        }

        fun send(cmd: String): String {
          out.write(cmd)
          out.write("\r\n")
          out.flush()
          return readBlock()
        }

        assertTrue(readBlock().endsWith("OK"))
        assertEquals("OK", send("auth ${console.authToken}"))
        assertEquals("OK", send("fold"))
        assertEquals("closed\nOK", send("posture"))
        assertEquals("OK", send("unfold"))
        assertEquals("flat\nOK", send("posture"))
        assertEquals("OK", send("posture half-opened"))
        assertEquals("half-opened\nOK", send("posture"))
        assertEquals("OK", send("resize-display tablet"))
        assertEquals("OK", send("power capacity 42"))
        assertEquals("OK", send("power ac on"))
        assertEquals("OK", send("power health overheat"))
        val powerDisplay = send("power display")
        assertTrue("capacity: 42" in powerDisplay, powerDisplay)
        assertTrue("AC: online" in powerDisplay, powerDisplay)
        assertEquals("OK", send("sms send +15550001 hello from console"))
        assertEquals("OK", send("finger touch 1"))
        assertEquals("OK", send("finger remove"))
        assertTrue("temperature: enabled." in send("sensor status"))
        assertEquals("OK", send("sensor set light 750.5"))
        assertTrue("750.5" in send("sensor get light"))
        assertEquals("OK", send("physics set hinge-angle0 60"))
        assertEquals("OK", send("network delay edge"))
        assertEquals("OK", send("network speed lte"))
        assertTrue("Current network status:" in send("network status"))
        assertEquals("OK", send("gsm data off"))
        assertTrue("gsm data state:" in send("gsm status"))
        assertEquals("OK", send("multidisplay add 2 800 600 160"))
        assertEquals("OK", send("multidisplay add 2 1024 768 160"))
        assertEquals("OK", send("multidisplay del 2"))
        assertEquals("OK", send("event text hello world"))
        assertEquals("OK", send("event send EV_SW:SW_LID:1"))
        assertEquals("closed\nOK", send("posture"))

        val logged = commands()
        assertEquals(
          1,
          logged.count {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "displays" &&
              it["action"]?.jsonPrimitive?.contentOrNull == "add"
          },
        )
        assertTrue(
          logged.any {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "displays" &&
              it["action"]?.jsonPrimitive?.contentOrNull == "change" &&
              it["display"]?.jsonPrimitive?.intOrNull == 1
          },
        )
        assertTrue(
          logged.any {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "displays" &&
              it["action"]?.jsonPrimitive?.contentOrNull == "remove" &&
              it["display"]?.jsonPrimitive?.intOrNull == 1
          },
        )
        assertTrue(
          logged.any {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "sms" &&
              it["from"]?.jsonPrimitive?.contentOrNull == "+15550001" &&
              it["body"]?.jsonPrimitive?.contentOrNull == "hello from console"
          },
        )
        assertTrue(
          logged.any {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "text" &&
              it["text"]?.jsonPrimitive?.contentOrNull == "hello world"
          },
        )
      }
    }
  }

  @Test
  fun `DisplayIdMap reserves identity IDs before allocating fallback client IDs`() {
    val map = VirtualDevice.DisplayIdMap()
    map.bind(clientId = 2, simId = 3)
    map.reconcile(listOf(0, 1, 2, 3))
    val clientIds = listOf(0, 1, 2, 3).map { map.toClientId(it) }
    assertEquals(listOf(0, 1, 3, 2), clientIds)
    assertEquals(4, clientIds.toSet().size)
    // Exact inverse for every display.
    assertEquals(0, map.toSimulatorId(0))
    assertEquals(1, map.toSimulatorId(1))
    assertEquals(2, map.toSimulatorId(3))
    assertEquals(3, map.toSimulatorId(2))

    // Also bijective when unmapped colliding ID appears before free identity ID.
    val reversed = VirtualDevice.DisplayIdMap()
    reversed.bind(clientId = 2, simId = 3)
    reversed.reconcile(listOf(0, 2, 1, 3))
    assertEquals(listOf(0, 3, 1, 2), listOf(0, 2, 1, 3).map { reversed.toClientId(it) })
  }

  @Test
  fun `EmulatorConsole enforces auth token, drops HTTP requests, and disconnects after repeated failures`() {
    withFakeDevice(formFactor = ApkFormFactor.PHONE, devicePreset = "foldable") { _, _, console, _
      ->
      fun connect(): Triple<Socket, BufferedReader, java.io.BufferedWriter> {
        val socket = Socket(InetAddress.getLoopbackAddress(), console.port)
        socket.soTimeout = 5_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val out = socket.getOutputStream().bufferedWriter()
        while (true) {
          val line = reader.readLine() ?: break
          if (line == "OK" || line.startsWith("KO:")) break
        }
        return Triple(socket, reader, out)
      }

      fun readBlock(reader: BufferedReader): String {
        val sb = StringBuilder()
        while (true) {
          val line = reader.readLine() ?: break
          sb.appendLine(line)
          if (line == "OK" || line.startsWith("KO:")) break
        }
        return sb.toString().trim()
      }

      // 1. Unauthenticated commands are rejected, while ping/help work, and valid auth unlocks.
      val (s1, r1, w1) = connect()
      s1.use {
        fun send(cmd: String): String {
          w1.write("$cmd\r\n")
          w1.flush()
          return readBlock(r1)
        }
        assertTrue(send("ping").endsWith("OK"))
        assertTrue(send("help").endsWith("OK"))
        assertTrue(send("avd name").startsWith("KO:"))
        assertTrue(send("fold").startsWith("KO:"))
        assertTrue(send("auth wrong-token").startsWith("KO:"))
        assertEquals("OK", send("auth ${console.authToken}"))
        assertTrue(send("avd name").endsWith("OK"))
      }

      // 2. An HTTP request line immediately closes the socket.
      val (s2, r2, w2) = connect()
      s2.use {
        w2.write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n")
        w2.flush()
        assertEquals(null, r2.readLine())
      }

      // 3. Repeated unauthorized commands close the connection at the threshold (5).
      val (s3, r3, w3) = connect()
      s3.use {
        repeat(5) {
          w3.write("fold\r\n")
          w3.flush()
          assertTrue(readBlock(r3).startsWith("KO:"))
        }
        assertEquals(null, r3.readLine())
      }
    }
  }
}
