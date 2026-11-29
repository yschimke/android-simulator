package com.example.client

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle

/** What the client's PendingIntents brought back, as each one ran. */
object Callbacks {
  @Volatile var broadcast: Intent? = null
  @Volatile var activity: Intent? = null
  @Volatile var result: Pair<Int, Intent?>? = null
  @Volatile var oneShot = 0
  /** The `mine` extra of each guarded PendingIntent broadcast that reached the client. */
  val guarded: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
}

/** Reached by PendingIntents the vault sends with a receiver permission. */
class GuardedReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    intent.getStringExtra("mine")?.let { Callbacks.guarded.add(it) }
  }
}

/** Counts each time the one-shot PendingIntent ran: once, however often it is sent. */
class OneShotReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    Callbacks.oneShot++
  }
}

/** Not exported: reached only by a PendingIntent the client made. */
class CallbackReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    Callbacks.broadcast = intent
  }
}

/** Not exported: started only by a PendingIntent the client made. */
class CallbackActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    Callbacks.activity = intent
    finish()
  }
}
