package ee.schimke.composeai.cli.simulator.device

import com.android.emulator.control.SnapshotDetails
import com.android.emulator.control.SnapshotFilter
import com.android.emulator.control.SnapshotId
import com.android.emulator.control.SnapshotList
import com.android.emulator.control.SnapshotPackage
import com.android.emulator.control.SnapshotScreenshotFile
import com.android.emulator.control.SnapshotServiceGrpc
import com.android.emulator.control.SnapshotUpdateDescription
import com.android.emulator.snapshot.SnapshotOuterClass
import com.google.protobuf.ByteString
import io.grpc.Status
import io.grpc.stub.StreamObserver
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * gRPC `SnapshotService` (`snapshot_service.proto`), storing per-AVD app-data snapshots under
 * `<avdDir>/snapshots/<id>/` via `snapshotData` + `screenshot` and restoring them on `loadSnapshot`
 * via `VirtualDevice.reboot(restoreFrom = ...)`.
 */
internal class EmulatorSnapshots(private val device: VirtualDevice) :
  SnapshotServiceGrpc.SnapshotServiceImplBase() {

  private val root = File(device.config.dir, "snapshots")
  private val lock = Any()
  @Volatile private var loadedSnapshotId: String? = null

  private data class Metadata(
    val id: String,
    val packageName: String,
    val logicalName: String,
    val description: String,
    val creationTimeSec: Long,
    val rotation: Int,
    val folded: Boolean,
  )

  private fun currentPackage(): String =
    device.installed?.packageName ?: VirtualDevice.SYSTEM_PACKAGE

  private fun isCompatible(meta: Metadata, installedPackage: String = currentPackage()): Boolean =
    meta.packageName.isEmpty() || meta.packageName == installedPackage

  override fun listSnapshots(
    request: SnapshotFilter,
    response: StreamObserver<SnapshotList>,
  ) =
    answer(response) {
      val installedPackage = currentPackage()
      val compatibleOnly = request.statusFilter == SnapshotFilter.LoadStatus.CompatibleOnly
      val entries =
        synchronized(lock) {
          root
            .listFiles()
            .orEmpty()
            .filter { it.isDirectory && VALID_ID.matches(it.name) }
            .mapNotNull { dir -> readMetadata(dir)?.let { dir to it } }
            .filter { (_, meta) -> !compatibleOnly || isCompatible(meta, installedPackage) }
            .sortedBy { it.second.creationTimeSec }
            .map { (dir, meta) -> toDetails(dir, meta, installedPackage) }
        }
      SnapshotList.newBuilder().addAllSnapshots(entries).build()
    }

  override fun saveSnapshot(
    request: SnapshotPackage,
    response: StreamObserver<SnapshotPackage>,
  ) =
    answer(response) {
      val id = request.snapshotId.trim()
      val dir = snapshotDir(id)
      if (dir == null) {
        return@answer failure(id, "invalid snapshot id: '$id'")
      }
      try {
        synchronized(lock) {
          val installedPackage = currentPackage()
          dir.mkdirs()
          val staging = File(dir, "data.tmp")
          if (staging.exists()) staging.deleteRecursively()
          device.simulator().request("snapshotData", "to" to JsonPrimitive(staging.absolutePath))

          val shot = runCatching {
            device.simulator().request("screenshot", "settleMs" to JsonPrimitive(0))
          }
            .getOrNull()
          val pngBase64 = shot?.get("png")?.jsonPrimitive?.contentOrNull
          if (!pngBase64.isNullOrEmpty()) {
            File(dir, SCREENSHOT_FILE).writeBytes(Base64.getDecoder().decode(pngBase64))
          }

          val info = runCatching {
            device.simulator().request("display", "settleMs" to JsonPrimitive(0))
          }
            .getOrNull()
          val rotation = info?.get("rotation")?.jsonPrimitive?.intOrNull ?: 0
          val hinge = info?.get("hinge") as? JsonObject
          val fold = info?.get("fold") as? JsonObject
          val posture =
            hinge?.get("posture")?.jsonPrimitive?.contentOrNull
              ?: fold?.get("posture")?.jsonPrimitive?.contentOrNull
              ?: ""
          val folded =
            posture.equals("closed", ignoreCase = true) || posture.equals("shut", ignoreCase = true)

          val targetData = File(dir, DATA_DIR)
          if (targetData.exists()) targetData.deleteRecursively()
          if (staging.exists() && !staging.renameTo(targetData)) {
            staging.copyRecursively(targetData, overwrite = true)
            staging.deleteRecursively()
          }

          val existing = readMetadata(dir)
          val meta =
            Metadata(
              id = id,
              packageName = installedPackage,
              logicalName = existing?.logicalName?.takeIf { it.isNotBlank() } ?: id,
              description = existing?.description.orEmpty(),
              creationTimeSec = System.currentTimeMillis() / 1000L,
              rotation = rotation,
              folded = folded,
            )
          writeMetadata(dir, meta)
          loadedSnapshotId = id
        }
        SnapshotPackage.newBuilder().setSnapshotId(id).setSuccess(true).build()
      } catch (e: Exception) {
        failure(id, e.message ?: e.toString())
      }
    }

  override fun loadSnapshot(
    request: SnapshotPackage,
    response: StreamObserver<SnapshotPackage>,
  ) =
    answer(response) {
      val id = request.snapshotId.trim()
      val dir = snapshotDir(id)
      if (dir == null) {
        return@answer failure(id, "invalid snapshot id: '$id'")
      }
      val installedPackage = currentPackage()
      var stagingDir: File? = null
      try {
        synchronized(lock) {
          val meta = readMetadata(dir) ?: return@answer failure(id, "snapshot '$id' not found")
          if (!isCompatible(meta, installedPackage)) {
            return@answer failure(
              id,
              "snapshot '$id' was saved for package '${meta.packageName}', " +
                "but current package is '$installedPackage'",
            )
          }
          val dataDir = File(dir, DATA_DIR).takeIf { it.isDirectory }
          if (dataDir != null) {
            val tmp = Files.createTempDirectory("emu-snapshot-load-").toFile()
            stagingDir = tmp
            dataDir.copyRecursively(tmp, overwrite = true)
          }
        }
        val restoreError = device.reboot(restoreFrom = stagingDir)
        if (restoreError != null) {
          return@answer failure(id, "snapshot restore failed: $restoreError")
        }
        synchronized(lock) { if (dir.isDirectory) loadedSnapshotId = id }
        SnapshotPackage.newBuilder().setSnapshotId(id).setSuccess(true).build()
      } catch (e: Exception) {
        failure(id, e.message ?: e.toString())
      } finally {
        stagingDir?.deleteRecursively()
      }
    }

  override fun deleteSnapshot(
    request: SnapshotPackage,
    response: StreamObserver<SnapshotPackage>,
  ) =
    answer(response) {
      val id = request.snapshotId.trim()
      val dir = snapshotDir(id)
      if (dir == null) {
        return@answer failure(id, "invalid snapshot id: '$id'")
      }
      val deleted =
        synchronized(lock) {
          if (!dir.isDirectory) return@synchronized false
          val ok = dir.deleteRecursively()
          if (ok && loadedSnapshotId == id) loadedSnapshotId = null
          ok
        }
      if (!deleted) {
        failure(id, "snapshot '$id' not found")
      } else {
        SnapshotPackage.newBuilder().setSnapshotId(id).setSuccess(true).build()
      }
    }

  override fun getScreenshot(
    request: SnapshotId,
    response: StreamObserver<SnapshotScreenshotFile>,
  ) =
    answer(response) {
      val id = request.snapshotId.trim()
      val dir = snapshotDir(id) ?: throw NotFoundException("invalid snapshot id '$id'")
      val bytes =
        synchronized(lock) { File(dir, SCREENSHOT_FILE).takeIf { it.isFile }?.readBytes() }
          ?: throw NotFoundException("screenshot for snapshot '$id' not found")
      SnapshotScreenshotFile.newBuilder()
        .setFormat(SnapshotScreenshotFile.Format.FORMAT_PNG)
        .setData(ByteString.copyFrom(bytes))
        .build()
    }

  override fun updateSnapshot(
    request: SnapshotUpdateDescription,
    response: StreamObserver<SnapshotDetails>,
  ) =
    answer(response) {
      val id = request.snapshotId.trim()
      val dir = snapshotDir(id) ?: throw NotFoundException("invalid snapshot id '$id'")
      val installedPackage = currentPackage()
      synchronized(lock) {
        val existing = readMetadata(dir) ?: throw NotFoundException("snapshot '$id' not found")
        val updated =
          existing.copy(
            logicalName =
              if (request.hasLogicalName()) request.logicalName.value else existing.logicalName,
            description =
              if (request.hasDescription()) request.description.value else existing.description,
          )
        writeMetadata(dir, updated)
        toDetails(dir, updated, installedPackage)
      }
    }

  private fun snapshotDir(id: String): File? {
    if (id.isEmpty() || id == "." || id == ".." || !VALID_ID.matches(id)) return null
    val rootCanon = root.canonicalFile
    val candidate = File(rootCanon, id).canonicalFile
    return if (candidate.parentFile == rootCanon) candidate else null
  }

  private fun readMetadata(dir: File): Metadata? {
    val file = File(dir, META_FILE)
    if (!file.isFile) return null
    return runCatching {
      val obj = Json.parseToJsonElement(file.readText()).jsonObject
      Metadata(
        id = obj["id"]?.jsonPrimitive?.contentOrNull ?: dir.name,
        packageName = obj["packageName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        logicalName = obj["logicalName"]?.jsonPrimitive?.contentOrNull ?: dir.name,
        description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        creationTimeSec = obj["creationTimeSec"]?.jsonPrimitive?.longOrNull ?: 0L,
        rotation = obj["rotation"]?.jsonPrimitive?.intOrNull ?: 0,
        folded = obj["folded"]?.jsonPrimitive?.booleanOrNull ?: false,
      )
    }
      .getOrNull()
  }

  private fun writeMetadata(dir: File, meta: Metadata) {
    val json = buildJsonObject {
      put("id", meta.id)
      put("packageName", meta.packageName)
      put("logicalName", meta.logicalName)
      put("description", meta.description)
      put("creationTimeSec", meta.creationTimeSec)
      put("rotation", meta.rotation)
      put("folded", meta.folded)
    }
    File(dir, META_FILE).writeText(json.toString())
  }

  private fun toDetails(
    dir: File,
    meta: Metadata,
    installedPackage: String = currentPackage(),
  ): SnapshotDetails {
    val status =
      when {
        !isCompatible(meta, installedPackage) -> SnapshotDetails.LoadStatus.Incompatible
        meta.id == loadedSnapshotId -> SnapshotDetails.LoadStatus.Loaded
        else -> SnapshotDetails.LoadStatus.Compatible
      }
    val snapshotProto =
      SnapshotOuterClass.Snapshot.newBuilder()
        .setVersion(1)
        .setCreationTime(meta.creationTimeSec)
        .setLogicalName(meta.logicalName)
        .setDescription(meta.description)
        .setRotation(meta.rotation / 90)
        .setFolded(meta.folded)
        .build()
    return SnapshotDetails.newBuilder()
      .setSnapshotId(meta.id)
      .setStatus(status)
      .setSize(directoryBytes(dir))
      .setDetails(snapshotProto)
      .build()
  }

  private fun directoryBytes(dir: File): Long =
    dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

  private fun failure(id: String, message: String): SnapshotPackage =
    SnapshotPackage.newBuilder()
      .setSnapshotId(id)
      .setSuccess(false)
      .setErr(ByteString.copyFromUtf8(message))
      .build()

  private class NotFoundException(message: String) : RuntimeException(message)

  private fun <T> answer(response: StreamObserver<T>, body: () -> T) {
    try {
      response.onNext(body())
      response.onCompleted()
    } catch (e: NotFoundException) {
      response.onError(Status.NOT_FOUND.withDescription(e.message).asException())
    } catch (e: IllegalArgumentException) {
      response.onError(Status.INVALID_ARGUMENT.withDescription(e.message).asException())
    } catch (e: Exception) {
      response.onError(Status.INTERNAL.withDescription(e.message ?: e.toString()).asException())
    }
  }

  companion object {
    private val VALID_ID = Regex("""[A-Za-z0-9._-]+""")
    private const val META_FILE = "snapshot.json"
    private const val SCREENSHOT_FILE = "screenshot.png"
    private const val DATA_DIR = "data"
  }
}
