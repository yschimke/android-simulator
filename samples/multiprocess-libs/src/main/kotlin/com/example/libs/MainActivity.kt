package com.example.libs

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.startup.AppInitializer
import androidx.work.WorkManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Checks, from the default process, what the app's libraries do across its processes on a device.
 * Each logs `PASS <name>` or `FAIL <name>: <why>` under the tag `Libs`; the run ends with `DONE
 * libs <passed>/<total>`.
 */
class MainActivity : Activity() {
  private val main = Handler(Looper.getMainLooper())
  private lateinit var log: TextView
  private var passed = 0
  private var total = 0

  private fun report(ok: Boolean, name: String, detail: Any?) {
    total++
    if (ok) passed++
    val line =
      (if (ok) "PASS $name" else "FAIL $name: $detail") +
        if (ok && detail != null) " ($detail)" else ""
    Log.i(TAG, line)
    main.post { log.append(line + "\n") }
  }

  private fun expect(name: String, actual: Any?, expected: Any?) =
    report(
      actual == expected,
      name,
      if (actual == expected) actual else "expected <$expected> but was <$actual>",
    )

  private fun check(name: String, block: () -> Any?) {
    try {
      report(true, name, block())
    } catch (t: Throwable) {
      report(false, name, t.toString())
    }
  }

  private fun awaitLine(prefix: String): String? {
    val until = System.currentTimeMillis() + 10_000
    while (System.currentTimeMillis() < until) {
      lines(this)
        .firstOrNull { it.startsWith(prefix) }
        ?.let {
          return it
        }
      Thread.sleep(100)
    }
    return null
  }

  private fun run() {
    passed = 0
    total = 0
    val pkg = packageName
    val remote = "$pkg:remote"
    val mainLifecycle = ProcessLifecycleOwner.get().lifecycle.currentState.name
    Thread {
      // androidx.startup
      expect("startup: initializer ran once here", Statics.initializerRan, 1)
      expect(
        "startup: eagerly initialized here",
        AppInitializer.getInstance(this).isEagerlyInitialized(ProcessInitializer::class.java),
        true,
      )
      check("startup: initializer ran before Application.onCreate here") {
        val line = lines(this).firstOrNull { it.startsWith("onCreate $pkg ") }
        require(line == "onCreate $pkg initializerRan=1") { "$line" }
      }
      val probe = Uri.parse("content://com.example.libs.remote")
      val answer =
        try {
          contentResolver.call(probe, "probe", null, null)!!
        } catch (t: Throwable) {
          report(false, "probe :remote", t)
          null
        }
      if (answer != null) {
        expect("probe answers from :remote", answer.getString("process"), remote)
        check("probe pid differs") {
          require(answer.getInt("pid") != Process.myPid()) { "same pid ${Process.myPid()}" }
          answer.getInt("pid")
        }
        expect(
          "a provider call runs on a binder thread in :remote",
          answer.getBoolean("onMain"),
          false,
        )
        Log.i(TAG, "provider call thread in :remote: ${answer.getString("thread")}")
        expect("startup: initializer did not run in :remote", answer.getInt("initializerRan"), 0)
        check("startup: no ProcessInitializer line from :remote") {
          val from = lines(this).filter { it.startsWith("ProcessInitializer ") }
          require(from == listOf("ProcessInitializer $pkg")) { "$from" }
        }
        expect("startup: not eagerly initialized in :remote", answer.getBoolean("eager"), false)
        expect("startup: lazy initializeComponent in :remote", answer.getString("lazy"), remote)
        expect(
          ":remote's own provider created before its Application.onCreate",
          answer.getInt("providersBeforeApplication"),
          1,
        )
        expect("Application.onCreate once in :remote", answer.getInt("applicationCreated"), 1)
        expect(
          "WorkManager: not initialized in :remote",
          answer.getString("workManager"),
          "IllegalStateException",
        )
        expect(
          "ProcessLifecycleOwner: never started in :remote",
          answer.getString("processLifecycle"),
          "INITIALIZED",
        )
        check("android:multiprocess provider: created in :remote, asked from :remote") {
          val any = answer.getString("anyProcess")!!
          require(any.startsWith("$remote pid ${answer.getInt("pid")}")) { any }
          any
        }
      }
      check("a provider call runs on a binder thread here") {
        val t =
          contentResolver.call(Uri.parse("content://com.example.libs.any"), "thread", null, null)!!
        require(!t.getBoolean("onMain")) { "${t.getString("thread")}" }
        t.getString("thread")
      }
      check("WorkManager: initialized here") {
        WorkManager.getInstance(this)
        "ok"
      }
      check("ProcessLifecycleOwner: started here") {
        require(mainLifecycle == "STARTED" || mainLifecycle == "RESUMED") { mainLifecycle }
        mainLifecycle
      }
      check("android:multiprocess provider: asked from here, answers here") {
        val any =
          contentResolver.call(Uri.parse("content://com.example.libs.any"), "where", null, null)!!
        require(any.getString("process") == pkg) { "${any.getString("process")}" }
        require(any.getInt("pid") == Process.myPid()) { "pid ${any.getInt("pid")}" }
      }

      // A runtime receiver in :remote, an implicit broadcast from here limited to the package.
      startService(Intent(this, RemoteService::class.java))
      if (awaitLine("RemoteService registered ") == null) {
        report(false, "runtime receiver in :remote", "RemoteService never registered")
      } else {
        sendBroadcast(Intent(RemoteService.PING).setPackage(pkg))
        expect(
          "runtime receiver in :remote hears this process",
          awaitLine("ping heard "),
          "ping heard in $remote",
        )
      }

      // A ContentObserver here, a notifyChange in :remote.
      val thread = HandlerThread("observer").apply { start() }
      val heard = CountDownLatch(1)
      val items = Uri.parse("content://com.example.libs.remote/items")
      val observer =
        object : ContentObserver(Handler(thread.looper)) {
          override fun onChange(selfChange: Boolean, uri: Uri?) {
            heard.countDown()
          }
        }
      contentResolver.registerContentObserver(items, true, observer)
      check("ContentObserver here hears :remote's notifyChange") {
        contentResolver.call(probe, "notify", null, null)
        require(heard.await(5, TimeUnit.SECONDS)) { "never heard" }
        "heard"
      }
      contentResolver.unregisterContentObserver(observer)
      thread.quitSafely()

      // Multi-process DataStore: :remote writes, this process reads it.
      check("DataStore: a value :remote writes is read here") {
        val before = runBlocking { Store.get(this@MainActivity).data.first() }
        val want = before + 7
        contentResolver.call(probe, "dsWrite", want.toString(), null)
        val read = runBlocking { Store.get(this@MainActivity).data.first() }
        require(read == want) { "wrote $want in :remote, read $read here (was $before)" }
        read
      }
      check("DataStore: a value written here is read in :remote") {
        val want = runBlocking { Store.get(this@MainActivity).updateData { it + 1 } }
        val there = contentResolver.call(probe, "dsRead", null, null)!!.getInt("value")
        require(there == want) { "wrote $want here, :remote read $there" }
        there
      }

      // An activity declared in :remote.
      startActivity(Intent(this, RemoteActivity::class.java))
      val activity = awaitLine("RemoteActivity ")
      check("an activity declared in :remote runs there") {
        require(activity?.startsWith("RemoteActivity $remote ") == true) { "$activity" }
        activity
      }
      // It finished at once: the default process, whose task it was in, is back on screen.
      check("Back from it returns here") {
        requireNotNull(awaitLine("MainActivity resumed again")) { "never resumed again" }
      }

      Log.i(TAG, "DONE libs $passed/$total")
      main.post { log.append("DONE libs $passed/$total\n") }
    }
      .start()
  }

  private var resumes = 0

  override fun onResume() {
    super.onResume()
    if (++resumes > 1) log(this, "MainActivity resumed again")
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    log = TextView(this).apply { textSize = 12f }
    val column =
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(
          Button(this@MainActivity).apply {
            text = "Run"
            setOnClickListener { run() }
          },
        )
        addView(log)
      }
    setContentView(ScrollView(this).apply { addView(column) })
    Log.i(TAG, "MainActivity in ${Application.getProcessName()}")
  }
}
