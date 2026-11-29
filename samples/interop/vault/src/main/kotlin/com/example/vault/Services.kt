package com.example.vault

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import java.io.File

/** The AIDL service: [IVault], bound by action `com.example.vault.action.BIND` or by name. */
class VaultService : Service() {
  private val store = mutableMapOf<String, Bundle>()
  private val listeners = android.os.RemoteCallbackList<IVaultCallback>()

  private val binder =
    object : IVault.Stub() {
      override fun add(a: Int, b: Int) = a + b

      override fun echo(text: String?) = "vault: $text"

      override fun put(key: String, value: Bundle) {
        store[key] = value
      }

      override fun get(key: String): Bundle? = store[key]

      override fun callingUid() = Binder.getCallingUid()

      override fun callingPackage(): String? =
        packageManager.getPackagesForUid(Binder.getCallingUid())?.firstOrNull()

      override fun ping(callback: IVaultCallback?, text: String?) {
        Log.i(NotesProvider.TAG, "ping with callback $callback")
        callback?.onPong("pong: $text")
      }

      override fun ask(question: IVaultQuestion): String =
        "the client says ${question.answer("what is 6 x 7?")}"

      override fun askAgain(question: IVaultQuestion): String =
        "again: ${question.answer("call me back")}"

      override fun openReport(): android.os.ParcelFileDescriptor {
        val report = File(filesDir, "report.txt").apply { writeText("the vault's report") }
        return android.os.ParcelFileDescriptor.open(
          report,
          android.os.ParcelFileDescriptor.MODE_READ_ONLY,
        )
      }

      override fun streamReport(): android.os.ParcelFileDescriptor {
        val (read, write) = android.os.ParcelFileDescriptor.createPipe()
        Thread {
          android.os.ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
            for (i in 0 until 5) {
              out.write("part $i\n".toByteArray())
              out.flush()
              Thread.sleep(100)
            }
          }
        }
          .start()
        return read
      }

      @Volatile private var sink: java.util.concurrent.CompletableFuture<String>? = null

      override fun openSink(): android.os.ParcelFileDescriptor {
        val (read, write) = android.os.ParcelFileDescriptor.createPipe()
        val text = java.util.concurrent.CompletableFuture<String>()
        sink = text
        Thread {
          android.os.ParcelFileDescriptor.AutoCloseInputStream(read).use {
            text.complete(it.readBytes().decodeToString())
          }
        }
          .start()
        return write
      }

      override fun sinkText(): String = runCatching {
        sink!!.get(5, java.util.concurrent.TimeUnit.SECONDS)
      }
        .getOrElse { "none: $it" }

      override fun writeInto(target: android.os.ParcelFileDescriptor) {
        android.os.ParcelFileDescriptor.AutoCloseOutputStream(target).use {
          it.write("written by vault".toByteArray())
        }
      }

      override fun listen(callback: IVaultCallback, on: Boolean): Int {
        if (on) listeners.register(callback) else listeners.unregister(callback)
        return listeners.registeredCallbackCount
      }
    }

  override fun onBind(intent: Intent): IBinder {
    Log.i(NotesProvider.TAG, "onBind ${intent.action ?: intent.component}")
    return binder
  }

  override fun onUnbind(intent: Intent): Boolean {
    Log.i(NotesProvider.TAG, "onUnbind")
    return false
  }

  override fun onDestroy() {
    Log.i(NotesProvider.TAG, "VaultService destroyed")
  }
}

/** A `Messenger` service: doubles `arg1` and answers to the message's `replyTo`. */
class MessengerService : Service() {
  private val messenger =
    Messenger(
      object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
          Log.i(NotesProvider.TAG, "message ${msg.what} ${msg.arg1} replyTo ${msg.replyTo}")
          msg.replyTo?.send(Message.obtain(null, 2, msg.arg1 * 2, 0))
        }
      },
    )

  override fun onBind(intent: Intent): IBinder = messenger.binder
}

/** A started service: appends each start's `entry` to the journal [NotesProvider] reads back. */
class JournalService : Service() {
  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val entry = intent?.getStringExtra("entry")
    Log.i(NotesProvider.TAG, "journal $startId: $entry")
    File(filesDir, "journal.txt").appendText("$entry\n")
    // A Messenger in the extras: the started service answers through it.
    intent
      ?.getParcelableExtra("replyTo", Messenger::class.java)
      ?.send(Message.obtain(null, 3, entry?.length ?: -1, 0))
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    File(filesDir, "journal.txt").appendText("destroyed\n")
  }

  override fun onBind(intent: Intent): IBinder? = null
}

/** Not exported. */
class HiddenService : Service() {
  override fun onBind(intent: Intent): IBinder = Binder()
}

/** Exported behind a signature permission the client does not hold. */
class LockedService : Service() {
  override fun onBind(intent: Intent): IBinder = Binder()
}

/**
 * Sends the `PendingIntent` in its start's `pending` extra, as the app that made it would be sent
 * one by another app: with a fill-in intent naming who sent it and who made it.
 */
class FireService : Service() {
  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val pending = intent?.getParcelableExtra("pending", android.app.PendingIntent::class.java)
    Log.i(NotesProvider.TAG, "fire $pending from ${pending?.creatorPackage}")
    try {
      repeat(intent?.getIntExtra("times", 1) ?: 1) {
        val fillIn =
          Intent()
            .putExtra("firedBy", packageName)
            .putExtra("creator", pending?.creatorPackage)
            // What the vault, holding it, sees of its mutability.
            .putExtra("holderImmutable", pending?.isImmutable)
        val permission = intent?.getStringExtra("permission")
        if (permission != null) {
          // Only to receivers that hold [permission].
          pending?.send(this, intent.getIntExtra("code", 0), fillIn, null, null, permission)
        } else if (intent?.getBooleanExtra("finished", false) == true) {
          // With a completion callback: it tells the app that handed it over.
          pending?.send(
            this,
            intent.getIntExtra("code", 0),
            fillIn,
            { sent, _, _, _, _ ->
              sendBroadcast(
                Intent("com.example.client.FIRE_FINISHED").setPackage(sent.creatorPackage),
              )
            },
            null,
          )
        } else {
          pending?.send(this, intent?.getIntExtra("code", 0) ?: 0, fillIn)
        }
      }
    } catch (e: android.app.PendingIntent.CanceledException) {
      Log.w(NotesProvider.TAG, "fire: cancelled", e)
      // Tells the app that handed it over that it was cancelled.
      sendBroadcast(Intent("com.example.client.FIRE_CANCELED").setPackage(pending?.creatorPackage))
    }
    stopSelf(startId)
    return START_NOT_STICKY
  }

  override fun onBind(intent: Intent): IBinder? = null
}
