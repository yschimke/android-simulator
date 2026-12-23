package ee.schimke.composeai.cli.simulator

import java.io.File
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What in an APK the simulator cannot run, or only simulates, found before it starts: the native
 * libraries it has no desktop build of, and the Google Play services and Play APIs it calls.
 * `--desktop` prints these before the window opens, and `--blockers` prints them and exits, so a
 * person learns why an app will not work before waiting for it to fail.
 */
internal object ApkBlockers {

  enum class Status(val id: String) {
    /** Calls fail: a native library that will not load, an API with nothing behind it. */
    UNAVAILABLE("unavailable"),
    /** The app's own fallback takes over: a crash reporter's native half, ads. */
    DEGRADES("degrades"),
    /** The simulator answers it in Play services' place. */
    SIMULATED("simulated"),
  }

  data class Finding(val kind: String, val name: String, val status: Status, val detail: String) {
    fun toJson(): JsonObject = buildJsonObject {
      put("kind", kind)
      put("name", name)
      put("status", status.id)
      put("detail", detail)
    }

    fun line(): String = "$kind $name: ${status.id} — $detail"
  }

  /**
   * Native libraries known to catch their own load failure and carry on without it
   * (design/SIMULATOR_NATIVE_LIBRARIES.md): crash reporters' NDK halves, DataStore's counter.
   */
  private val SELF_DEGRADING =
    listOf("sentry", "crashlytics", "bugsnag", "datadog", "datastore_shared_counter")

  /**
   * Frameworks whose engine is the app: its UI comes from native code (design/
   * SIMULATOR_NATIVE_LIBRARIES.md, "frameworks that are the app"). Each is found by its engine's
   * load names or, when an APK's libraries were split off, its embedding classes, and is no blocker
   * when the launch has a host build of every engine library: React Native's on Linux x86_64
   * (SIMULATOR_REACT_NATIVE.md, SIMULATOR_BIONIC.md), Flutter's shim there (SIMULATOR_FLUTTER.md).
   */
  internal data class Framework(
    val name: String,
    val libraries: Set<String>,
    val classPrefix: String,
    val detail: String,
  )

  internal val FRAMEWORKS =
    listOf(
      Framework(
        "React Native",
        setOf(
          "reactnative",
          "reactnativejni",
          "hermes",
          "hermesvm",
          "hermestooling",
          "jsi",
          "jscexecutor",
        ),
        "com/facebook/react/",
        "its UI is built by React Native's native core (Hermes, fbjni, libreactnative), which " +
          "the simulator loads only on Linux x86_64, from the APK's own x86_64 libraries " +
          "(lib-bionic) or host builds; the app stops at startup",
      ),
      Framework(
        "Flutter",
        setOf("flutter"),
        "io/flutter/embedding/",
        "its UI is drawn by the Flutter engine (libflutter), which the simulator runs only on " +
          "Linux x86_64, as Flutter's Linux engine for a debug APK (lib-flutter); the app stops " +
          "at startup",
      ),
      Framework(
        "Unity",
        setOf("unity", "il2cpp"),
        "com/unity3d/player/",
        "its UI is drawn by the Unity player (libunity), which runs only from the APK's own " +
          "x86_64 libraries on a Linux x86_64 host (build with the x86-64 target architecture)",
      ),
    )

  /** Play APIs by their package, as the simulator stands with each. */
  private val PLAY_APIS: List<Triple<String, String, Status>> =
    listOf(
      Triple("com/google/android/gms/wearable/", "Wearable Data Layer", Status.SIMULATED),
      Triple("com/google/android/gms/auth/", "Sign-in and Identity", Status.SIMULATED),
      Triple("com/google/android/gms/fido/", "FIDO2", Status.SIMULATED),
      Triple("com/google/android/gms/location/", "Location", Status.SIMULATED),
      Triple("com/google/android/gms/maps/", "Maps", Status.SIMULATED),
      Triple("com/google/android/gms/wallet/", "Pay and Wallet", Status.SIMULATED),
      Triple("com/google/android/gms/pay/", "Pay and Wallet", Status.SIMULATED),
      Triple("com/google/android/gms/cast/", "Cast", Status.SIMULATED),
      Triple("com/android/billingclient/", "Play Billing", Status.SIMULATED),
      Triple("com/google/android/play/core/appupdate/", "Play In-App Updates", Status.SIMULATED),
      Triple("com/google/android/play/core/review/", "Play In-App Reviews", Status.SIMULATED),
      Triple("com/google/firebase/messaging/", "Firebase Cloud Messaging", Status.SIMULATED),
      // Before their families' wider prefixes below: the first match names the API.
      Triple(
        "com/google/android/gms/nearby/connection/",
        "Nearby Connections",
        Status.SIMULATED,
      ),
      Triple("com/google/android/gms/home/", "Home and Matter", Status.SIMULATED),
      Triple("com/google/android/gms/threadnetwork/", "Thread network", Status.SIMULATED),
      Triple("com/google/mlkit/vision/codescanner/", "Code scanner", Status.SIMULATED),
      Triple("com/google/mlkit/vision/documentscanner/", "Document scanner", Status.SIMULATED),
      Triple("com/google/mlkit/genai/prompt/", "ML Kit GenAI prompts", Status.SIMULATED),
      Triple("com/google/mlkit/genai/agent/", "ML Kit GenAI agents", Status.SIMULATED),
      Triple("com/android/installreferrer/", "Play Install Referrer", Status.SIMULATED),
      Triple("androidx/health/connect/client/", "Health Connect", Status.SIMULATED),
      Triple("com/google/android/gms/ads/", "Mobile Ads", Status.DEGRADES),
      Triple("com/google/android/gms/safetynet/", "SafetyNet", Status.UNAVAILABLE),
      Triple("com/google/android/play/core/integrity/", "Play Integrity", Status.UNAVAILABLE),
      Triple("com/google/android/play/integrity/", "Play Integrity", Status.UNAVAILABLE),
      Triple("com/google/android/gms/fitness/", "Fit", Status.UNAVAILABLE),
      Triple("com/google/android/gms/nearby/", "Nearby", Status.UNAVAILABLE),
      Triple("com/google/android/gms/games/", "Play Games", Status.UNAVAILABLE),
      Triple("com/google/android/gms/drive/", "Drive", Status.UNAVAILABLE),
      Triple("com/google/mlkit/", "ML Kit", Status.UNAVAILABLE),
      Triple("com/google/android/gms/vision/", "Mobile Vision", Status.UNAVAILABLE),
    )

  /**
   * The findings for an APK carrying [nativeLibraries] (load names), of which the host has builds
   * of [hostLibraries], and whose converted classes are [classNames] (`a/b/C.class` entries). Pure.
   */
  fun find(
    nativeLibraries: Set<String>,
    hostLibraries: Set<String>,
    classNames: Sequence<String>,
  ): List<Finding> {
    val findings = mutableListOf<Finding>()
    val classes = classNames.toList()
    // First, so the one line that explains the rest leads the unavailable findings.
    for (framework in FRAMEWORKS) {
      val engine = framework.libraries.filter { it in nativeLibraries }
      if (engine.isNotEmpty() && engine.all { it in hostLibraries }) continue
      if (engine.isEmpty() && classes.none { it.startsWith(framework.classPrefix) }) continue
      findings += Finding("framework", framework.name, Status.UNAVAILABLE, framework.detail)
    }
    for (library in nativeLibraries.sorted()) {
      if (library in hostLibraries) continue
      val degrades = SELF_DEGRADING.any { library.contains(it, ignoreCase = true) }
      findings +=
        Finding(
          "native",
          "lib$library.so",
          if (degrades) Status.DEGRADES else Status.UNAVAILABLE,
          if (degrades) "no desktop build; the library carries on without it"
          else "no desktop build; loading it fails with UnsatisfiedLinkError",
        )
    }
    val apis = PLAY_APIS.map { it.first }.toSet()
    val seen = linkedSetOf<String>()
    for (name in classes) {
      if (!name.endsWith(".class")) continue
      apis.firstOrNull { name.startsWith(it) }?.let(seen::add)
    }
    // Play services APIs the table does not name: none of them is simulated.
    val others = sortedSetOf<String>()
    for (name in classes) {
      if (!name.startsWith(GMS) || apis.any { name.startsWith(it) }) continue
      val api = name.removePrefix(GMS).substringBefore('/', "")
      if (api.isNotEmpty() && api !in GMS_PLUMBING) others += api
    }
    for ((prefix, label, status) in
      PLAY_APIS.filter { it.first in seen }.distinctBy { it.second }) {
      findings +=
        Finding(
          "play",
          label,
          status,
          when (status) {
            Status.SIMULATED -> "answered by the simulator in Play services' place"
            Status.DEGRADES -> "no Play services behind it; the app should carry on without"
            Status.UNAVAILABLE -> "not simulated; its calls fail (API_UNAVAILABLE)"
          },
        )
    }
    for (api in others) {
      findings +=
        Finding("play", "Play services $api", Status.UNAVAILABLE, "not simulated; its calls fail")
    }
    return findings.sortedBy { it.status.ordinal }
  }

  /** [find] over an APK file and its converted classes jar. */
  fun of(apk: File, classesJar: File, hostLibraries: Set<String>): List<Finding> {
    val natives =
      ee.schimke.composeai.cli.HostNativesProvision.readApk(apk)?.libraries ?: emptySet()
    val names = runCatching {
      ZipFile(classesJar).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
    }
      .getOrDefault(emptyList())
    return find(natives, hostLibraries, names.asSequence())
  }

  /**
   * The load names of the libraries in [dirs], the host builds a launch puts on its path: the file
   * name without `lib` and its extension (`.so`, `.so.1`, `.dylib`, `.dll`). A load name can have
   * dots of its own: `libandroidx.graphics.path.so` is `androidx.graphics.path`.
   */
  fun hostLibrariesIn(dirs: List<File>): Set<String> =
    dirs
      .flatMap { it.listFiles().orEmpty().toList() }
      .mapNotNull { file -> LIBRARY_FILE.matchEntire(file.name)?.groupValues?.get(1) }
      .toSet()

  private val LIBRARY_FILE = Regex("""(?:lib)?(.+?)\.(?:so(?:\.\d+)*|dylib|dll)""")

  fun toJson(findings: List<Finding>): JsonArray = JsonArray(findings.map { it.toJson() })

  private const val GMS = "com/google/android/gms/"

  /** Play services' client libraries' own plumbing, which every API pulls in. */
  private val GMS_PLUMBING =
    setOf(
      "common",
      "tasks",
      "internal",
      "dynamic",
      "dynamite",
      "flags",
      "base",
      "stats",
      "measurement",
      "measurement_base",
      "ads_identifier",
      "appset",
      "cloudmessaging",
      "iid",
      "gcm",
      "clearcut",
      "phenotype",
      "security",
      "signin",
      "util",
      "actions",
      "auth_api",
      "basement",
      "R",
      "BuildConfig",
    )
}
