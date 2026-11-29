package com.example.vault

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import java.util.concurrent.CopyOnWriteArrayList

/** What the vault's receivers heard, as [NotesProvider]'s `heard` call reports it. */
object Heard {
  val lines = CopyOnWriteArrayList<String>()

  /** The vault's runtime receivers, registered as its process starts. */
  fun register(context: Context) {
    context.registerReceiver(
      object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          lines += "hello ${intent.getStringExtra("text")}"
        }
      },
      IntentFilter("com.example.interop.HELLO"),
      Context.RECEIVER_EXPORTED,
    )
    context.registerReceiver(
      object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          lines += "private"
        }
      },
      IntentFilter("com.example.interop.PRIVATE"),
      Context.RECEIVER_NOT_EXPORTED,
    )
    context.registerReceiver(
      object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          resultData = "$resultData,vault"
          if (intent.getBooleanExtra("abort", false)) abortBroadcast()
        }
      },
      IntentFilter("com.example.interop.ORDERED").apply { priority = 10 },
      Context.RECEIVER_EXPORTED,
    )
  }

  /** The sticky broadcast another app sent, as a receiver registered now gets it at once. */
  fun sticky(context: Context): String? =
    context
      .registerReceiver(null, IntentFilter("com.example.interop.STICKY"), Context.RECEIVER_EXPORTED)
      ?.getStringExtra("text")

  fun clip(context: Context): String? =
    context
      .getSystemService(ClipboardManager::class.java)
      .primaryClip
      ?.getItemAt(0)
      ?.text
      ?.toString()

  fun setClip(context: Context, text: String) {
    context
      .getSystemService(ClipboardManager::class.java)
      .setPrimaryClip(ClipData.newPlainText("vault", text))
  }
}

/** A manifest receiver: records each ping in the shared log the `heard` call reads. */
class PingReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    Heard.lines += "ping ${intent.getStringExtra("how")}"
  }
}
