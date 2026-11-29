package com.example.multi

import android.app.Application
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What another app (`samples/interop`'s client) reaches in this app's `:remote` process: an
 * exported service, provider and runtime receiver, each answering with the process it runs in and
 * the caller it sees, and PendingIntents of `:remote`'s for that app to use as its own
 * notification's actions.
 */
object Shared {
  /** What `:remote`'s exported runtime receiver and [SharedService]'s starts heard, in order. */
  val heard = CopyOnWriteArrayList<String>()

  /** The broadcast [SharedService]'s runtime receiver listens for, sent to this package. */
  const val PACKAGE_ACTION = "com.example.multi.PACKAGE"

  /** [SharedService]'s binder call: its process, then the caller's uid and pid. */
  const val WHO = IBinder.FIRST_CALL_TRANSACTION

  fun heard(context: Context, line: String) {
    heard += line
    Log.i("Multi", "heard $line")
    log(context, "heard $line")
  }
}

/**
 * Exported, in `:remote`: bound by another app, it answers [Shared.WHO] with its process and the
 * caller's uid and pid; started, it notes the intent's `text`. While it runs, an exported runtime
 * receiver of [Shared.PACKAGE_ACTION] notes each broadcast, and answers an ordered one.
 */
class SharedService : Service() {
  private val receiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) {
        if (isOrderedBroadcast) {
          resultData = "heard in ${Application.getProcessName()}"
        } else {
          Shared.heard(context, "package ${intent.getStringExtra("text")}")
        }
      }
    }

  override fun onCreate() {
    super.onCreate()
    registerReceiver(receiver, IntentFilter(Shared.PACKAGE_ACTION), RECEIVER_EXPORTED)
  }

  override fun onDestroy() {
    unregisterReceiver(receiver)
    super.onDestroy()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    Shared.heard(this, "service ${intent?.getStringExtra("text")}")
    return START_NOT_STICKY
  }

  override fun onBind(intent: Intent): IBinder =
    object : Binder() {
      override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != Shared.WHO) return super.onTransact(code, data, reply, flags)
        reply!!.writeString(Application.getProcessName())
        reply.writeInt(getCallingUid())
        reply.writeInt(getCallingPid())
        return true
      }
    }
}

/**
 * Exported, in `:remote`: `call("who")` answers with its process and caller; `call("heard")` with
 * what [Shared.heard] holds; `call("pending")` with `:remote`'s PendingIntents, broadcasts to its
 * [RemoteReceiver] and starts of [SharedService], for another app's notification and alarms;
 * `call("sameSigner")` with whether this app holds the interop vault's signature permission, which
 * it, of another signer, must not.
 */
class SharedProvider : ContentProvider() {
  override fun onCreate() = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
    val context = context!!
    return when (method) {
      "who" ->
        Bundle().apply {
          putString("process", Application.getProcessName())
          putString("callingPackage", callingPackage)
          putInt("callingUid", Binder.getCallingUid())
          putInt("uid", Process.myUid())
        }
      "heard" -> Bundle().apply { putStringArrayList("heard", ArrayList(Shared.heard)) }
      "pending" ->
        Bundle().apply {
          putParcelable(
            "broadcast",
            PendingIntent.getBroadcast(
              context,
              1,
              Intent(context, RemoteReceiver::class.java).putExtra("text", "from a notification"),
              PendingIntent.FLAG_IMMUTABLE,
            ),
          )
          putParcelable(
            "service",
            PendingIntent.getService(
              context,
              2,
              Intent(context, SharedService::class.java).putExtra("text", "from an action"),
              PendingIntent.FLAG_IMMUTABLE,
            ),
          )
          // And two for another app's alarms.
          putParcelable(
            "alarmBroadcast",
            PendingIntent.getBroadcast(
              context,
              3,
              Intent(context, RemoteReceiver::class.java).putExtra("text", "from an alarm"),
              PendingIntent.FLAG_IMMUTABLE,
            ),
          )
          putParcelable(
            "alarmService",
            PendingIntent.getService(
              context,
              4,
              Intent(context, SharedService::class.java).putExtra("text", "from an alarm"),
              PendingIntent.FLAG_IMMUTABLE,
            ),
          )
        }
      "sameSigner" ->
        Bundle().apply {
          putInt(
            "granted",
            context.checkSelfPermission("com.example.vault.permission.SAME_SIGNER"),
          )
        }
      else -> null
    }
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
