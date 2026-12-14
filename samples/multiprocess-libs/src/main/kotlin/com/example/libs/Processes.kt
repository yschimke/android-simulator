package com.example.libs

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.MultiProcessDataStoreFactory
import androidx.datastore.core.Serializer
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.startup.AppInitializer
import androidx.startup.Initializer
import androidx.work.WorkManager
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

const val TAG = "Libs"

/** Each process's own: a device gives every process its own statics. */
object Statics {
  @Volatile var initializerRan = 0
  @Volatile var applicationCreated = 0
  @Volatile var providersBeforeApplication = 0
}

/** One line per event, in the files directory the app's processes share. */
fun log(context: Context, line: String) {
  synchronized(Statics) { File(context.filesDir, "libs.log").appendText("$line\n") }
}

fun lines(context: Context): List<String> =
  File(context.filesDir, "libs.log").takeIf { it.isFile }?.readLines().orEmpty()

class LibsApp : Application() {
  override fun onCreate() {
    super.onCreate()
    Statics.applicationCreated++
    Log.i(TAG, "Application.onCreate in ${getProcessName()} pid ${Process.myPid()}")
    log(this, "onCreate ${getProcessName()} initializerRan=${Statics.initializerRan}")
  }
}

/** Listed in InitializationProvider's meta-data: a device runs it in the default process only. */
class ProcessInitializer : Initializer<String> {
  override fun create(context: Context): String {
    Statics.initializerRan++
    val process = Application.getProcessName()
    // The default process's first code: a new run of the app, whose log starts empty, as the data
    // directory outlives a launch on a device.
    File(context.filesDir, "libs.log").delete()
    log(context, "ProcessInitializer $process")
    return process
  }

  override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}

/** Not in the manifest, on purpose: initialized on demand, in whichever process asks. */
@android.annotation.SuppressLint("EnsureInitializerMetadata")
class LazyInitializer : Initializer<String> {
  override fun create(context: Context): String = Application.getProcessName()

  override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}

/** An Int, as the multi-process DataStore keeps it. */
object IntSerializer : Serializer<Int> {
  override val defaultValue = 0

  override suspend fun readFrom(input: InputStream): Int = runCatching {
    DataInputStream(input).readInt()
  }
    .getOrDefault(0)

  override suspend fun writeTo(t: Int, output: OutputStream) = DataOutputStream(output).writeInt(t)
}

/** One per process, over the one file. */
object Store {
  @Volatile private var store: DataStore<Int>? = null

  fun get(context: Context): DataStore<Int> =
    store
      ?: synchronized(this) {
        store
          ?: MultiProcessDataStoreFactory.create(
              serializer = IntSerializer,
              produceFile = { File(context.applicationContext.filesDir, "counter.pb") },
            )
            .also { store = it }
      }
}

/** In `:remote`: answers what the default process asks about this process. */
class RemoteProbe : ContentProvider() {
  override fun onCreate(): Boolean {
    if (Statics.applicationCreated == 0) Statics.providersBeforeApplication++
    return true
  }

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    val context = context!!
    val out = Bundle()
    when (method) {
      "probe" -> {
        out.putString("process", Application.getProcessName())
        out.putInt("pid", Process.myPid())
        out.putString("thread", Thread.currentThread().name)
        out.putBoolean("onMain", android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        out.putInt("initializerRan", Statics.initializerRan)
        out.putInt("applicationCreated", Statics.applicationCreated)
        out.putInt("providersBeforeApplication", Statics.providersBeforeApplication)
        out.putBoolean(
          "eager",
          AppInitializer.getInstance(context).isEagerlyInitialized(ProcessInitializer::class.java),
        )
        out.putString(
          "lazy",
          runCatching {
            AppInitializer.getInstance(context).initializeComponent(LazyInitializer::class.java)
          }
            .getOrElse { "threw $it" },
        )
        out.putString(
          "workManager",
          runCatching {
            WorkManager.getInstance(context)
            "initialized"
          }
            .getOrElse { it.javaClass.simpleName },
        )
        out.putString(
          "processLifecycle",
          runCatching {
            runOnMain { ProcessLifecycleOwner.get().lifecycle.currentState.name }
          }
            .getOrElse { "threw $it" },
        )
        out.putString(
          "anyProcess",
          runCatching {
            context.contentResolver
              .call(Uri.parse("content://com.example.libs.any"), "where", null, null)!!
              .let { "${it.getString("process")} pid ${it.getInt("pid")}" }
          }
            .getOrElse { "threw $it" },
        )
      }
      "notify" ->
        context.contentResolver.notifyChange(
          Uri.parse("content://com.example.libs.remote/items"),
          null,
        )
      "dsWrite" -> {
        val value = arg!!.toInt()
        runBlocking { Store.get(context).updateData { value } }
        out.putInt("value", value)
      }
      "dsRead" -> out.putInt("value", runBlocking { Store.get(context).data.first() })
    }
    return out
  }

  override fun query(
    u: Uri,
    p: Array<String>?,
    s: String?,
    a: Array<String>?,
    o: String?,
  ): Cursor? = null

  override fun getType(uri: Uri): String? = null

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0

  override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}

private fun <T> runOnMain(block: () -> T): T {
  val main = android.os.Handler(android.os.Looper.getMainLooper())
  val latch = java.util.concurrent.CountDownLatch(1)
  var result: Result<T>? = null
  main.post {
    result = runCatching(block)
    latch.countDown()
  }
  check(latch.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "main thread never ran it" }
  return result!!.getOrThrow()
}

/** `android:multiprocess`, declared in the default process: answers from whichever creates it. */
class AnyProcessProvider : ContentProvider() {
  override fun onCreate(): Boolean {
    log(context!!, "AnyProcessProvider.onCreate ${Application.getProcessName()}")
    return true
  }

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle =
    Bundle().apply {
      putString("process", Application.getProcessName())
      putInt("pid", Process.myPid())
      putString("thread", Thread.currentThread().name)
      putBoolean("onMain", android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
    }

  override fun query(
    u: Uri,
    p: Array<String>?,
    s: String?,
    a: Array<String>?,
    o: String?,
  ): Cursor? = null

  override fun getType(uri: Uri): String? = null

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0

  override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}

/** In `:remote`: registers a receiver at run time, not exported, for the default process's ping. */
class RemoteService : Service() {
  private val receiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) {
        log(context, "ping heard in ${Application.getProcessName()}")
      }
    }

  override fun onCreate() {
    super.onCreate()
    registerReceiver(receiver, IntentFilter(PING), RECEIVER_NOT_EXPORTED)
    log(this, "RemoteService registered in ${Application.getProcessName()}")
  }

  override fun onDestroy() {
    unregisterReceiver(receiver)
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  companion object {
    const val PING = "com.example.libs.PING"
  }
}

/** Declared in `:remote`: a device creates it there. */
class RemoteActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    log(this, "RemoteActivity ${Application.getProcessName()} pid ${Process.myPid()}")
    finish()
  }
}

/** Declared in `:remote`, and stays: it says where it runs. */
class RemoteScreenActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(
      android.widget.TextView(this).apply {
        text = "Drawn in ${Application.getProcessName()}"
        textSize = 24f
      },
    )
    log(this, "RemoteScreenActivity ${Application.getProcessName()}")
  }
}
