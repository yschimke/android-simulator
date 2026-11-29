package com.example.multi

import android.app.Application
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import android.os.Process
import android.util.Log
import java.io.File

/** State a process keeps to itself: each process has its own copy of every static. */
object Statics {
  @Volatile var counter = 0
  @Volatile var applicationCreated = 0
}

/** Writes one line per process to the files directory the app's processes share. */
fun log(context: Context, line: String) {
  synchronized(Statics) { File(context.filesDir, "processes.log").appendText("$line\n") }
}

class MultiApp : Application() {
  override fun onCreate() {
    super.onCreate()
    Statics.applicationCreated++
    Log.i("Multi", "Application.onCreate in ${getProcessName()} pid ${Process.myPid()}")
    log(this, "onCreate ${getProcessName()}")
    // From the main process's own startup: the service runs in :remote all the same.
    if (getProcessName() == packageName) {
      // A PendingIntent made before this process is on the device's bus, which :remote sends back.
      registerReceiver(
        object : BroadcastReceiver() {
          override fun onReceive(context: Context, intent: Intent) {
            log(context, "startup pending heard in ${Application.getProcessName()}")
          }
        },
        android.content.IntentFilter("com.example.multi.STARTUP_PENDING"),
        RECEIVER_NOT_EXPORTED,
      )
      val pending =
        android.app.PendingIntent.getBroadcast(
          this,
          0,
          Intent("com.example.multi.STARTUP_PENDING").setPackage(packageName),
          android.app.PendingIntent.FLAG_IMMUTABLE,
        )
      startService(Intent(this, StartupService::class.java).putExtra("pending", pending))
      // ...and asks :remote's provider, which answers at once, before this process has started.
      val where = runCatching {
        contentResolver
          .call(android.net.Uri.parse("content://com.example.multi.remote"), "where", null, null)
          ?.getString("process")
      }
        .getOrElse { "failed: $it" }
      log(this, "startup provider $where")
      // One of :remote's PendingIntents, read here before this process serves.
      val creator = runCatching {
        contentResolver
          .call(android.net.Uri.parse("content://com.example.multi.shared"), "pending", null, null)
          ?.getParcelable("broadcast", android.app.PendingIntent::class.java)
          ?.creatorPackage
      }
        .getOrElse { "failed: $it" }
      log(this, "startup read pending $creator")
    }
  }
}

/** In `:remote`: cancels the PendingIntent it is handed, one of the main process's. */
class CancelService : Service() {
  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    intent?.getParcelableExtra("pending", android.app.PendingIntent::class.java)?.cancel()
    log(this, "CancelService cancelled in ${Application.getProcessName()}")
    stopSelf(startId)
    return START_NOT_STICKY
  }

  override fun onBind(intent: Intent): IBinder? = null
}

/** In `:remote`, started by the main process's `Application.onCreate`. */
class StartupService : Service() {
  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    log(this, "StartupService ${Application.getProcessName()}")
    try {
      intent?.getParcelableExtra("pending", android.app.PendingIntent::class.java)?.send()
    } catch (e: android.app.PendingIntent.CanceledException) {
      log(this, "startup pending cancelled: $e")
    }
    stopSelf(startId)
    return START_NOT_STICKY
  }

  override fun onBind(intent: Intent): IBinder? = null
}

class Note(var text: String) : Parcelable {
  override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeString(text)

  override fun describeContents() = 0

  companion object CREATOR : Parcelable.Creator<Note> {
    override fun createFromParcel(source: Parcel) = Note(source.readString()!!)

    override fun newArray(size: Int) = arrayOfNulls<Note>(size)
  }
}

/** In `:remote`. */
class RemoteService : Service() {
  private val binder =
    object : IRemote.Stub() {
      override fun processName(): String = Application.getProcessName()

      override fun pid() = Process.myPid()

      override fun counter() = Statics.counter

      override fun edit(note: Note): Note {
        note.text = "${note.text} (edited in ${Application.getProcessName()})"
        return note
      }

      override fun readLog(): String = File(filesDir, "processes.log").readText()

      override fun uid() = Process.myUid()

      override fun callerUid() = android.os.Binder.getCallingUid()

      override fun die() {
        Process.killProcess(Process.myPid())
      }
    }

  override fun onCreate() {
    super.onCreate()
    log(this, "RemoteService.onCreate ${Application.getProcessName()}")
    // A runtime receiver in :remote, for a broadcast the app sends to its own package.
    registerReceiver(
      object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          if (isOrderedBroadcast) {
            // An ordered one: the default process's result receiver reads where it ran.
            resultData = "heard in ${Application.getProcessName()}"
            return
          }
          log(context, "sibling ${Application.getProcessName()} ${intent.getStringExtra("text")}")
        }
      },
      android.content.IntentFilter("com.example.multi.SIBLING").apply {
        addAction("com.example.multi.ORDERED")
      },
      RECEIVER_NOT_EXPORTED,
    )
  }

  override fun onBind(intent: Intent): IBinder = binder
}

/** In `:remote`: answers which process it is in. */
class RemoteProvider : ContentProvider() {
  override fun onCreate() = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle =
    Bundle().apply {
      putString("process", Application.getProcessName())
      putInt("pid", Process.myPid())
      putInt("counter", Statics.counter)
      putInt("applicationCreated", Statics.applicationCreated)
      putInt(
        "readContacts",
        context!!.checkSelfPermission(android.Manifest.permission.READ_CONTACTS),
      )
    }

  override fun query(
    uri: Uri,
    projection: Array<out String>?,
    selection: String?,
    selectionArgs: Array<out String>?,
    sortOrder: String?,
  ): Cursor? = null

  override fun getType(uri: Uri): String? = null

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

  override fun update(
    uri: Uri,
    values: ContentValues?,
    selection: String?,
    selectionArgs: Array<out String>?,
  ) = 0
}

/** In `:remote`: notes the broadcast in the shared log. */
class RemoteReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    // An ordered one's sender reads where it ran in its result.
    if (isOrderedBroadcast) resultData = "RemoteReceiver in ${Application.getProcessName()}"
    val line = "RemoteReceiver ${Application.getProcessName()} ${intent.getStringExtra("text")}"
    Log.i("Multi", line)
    log(context, line)
  }
}

/** In the main process. */
class LocalService : Service() {
  override fun onBind(intent: Intent): IBinder =
    object : IRemote.Stub() {
      override fun processName(): String = Application.getProcessName()

      override fun pid() = Process.myPid()

      override fun counter() = Statics.counter

      override fun edit(note: Note): Note = note.also { it.text += " (edited locally)" }

      override fun readLog(): String = ""

      override fun uid() = Process.myUid()

      override fun callerUid() = android.os.Binder.getCallingUid()

      override fun die() {}
    }
}
