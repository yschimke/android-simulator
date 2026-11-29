package com.example.multi

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/**
 * The main process's checks of what a device guarantees across an app's processes. Each logs `PASS
 * <name>` or `FAIL <name>: <why>` under the tag `Multi`; the run ends with `DONE remote
 * <passed>/<total>`.
 */
class MainActivity : Activity() {
  private val main = Handler(Looper.getMainLooper())
  private lateinit var log: TextView
  private var passed = 0
  private var total = 0

  private fun report(ok: Boolean, name: String, detail: Any?) {
    total++
    if (ok) passed++
    val line = if (ok) "PASS $name" else "FAIL $name: $detail"
    Log.i(TAG, line + if (ok && detail != null) " ($detail)" else "")
    log.append(line + "\n")
  }

  private fun expect(name: String, actual: Any?, expected: Any?) =
    report(actual == expected, name, "expected <$expected> but was <$actual>")

  private fun check(name: String, block: () -> Any?) {
    try {
      report(true, name, block())
    } catch (t: Throwable) {
      report(false, name, t.toString())
    }
  }

  private fun run() {
    passed = 0
    total = 0
    val remoteName = "$packageName:remote"
    expect("main process name", Application.getProcessName(), packageName)
    Statics.counter = 42
    val provider = Uri.parse("content://com.example.multi.remote")
    check("provider in :remote") {
      val answer = contentResolver.call(provider, "where", null, null)!!
      require(answer.getString("process") == remoteName) {
        "process ${answer.getString("process")}"
      }
      require(answer.getInt("pid") != Process.myPid()) { "same pid ${Process.myPid()}" }
      require(answer.getInt("counter") == 0) { "statics shared: ${answer.getInt("counter")}" }
      require(answer.getInt("applicationCreated") == 1) {
        "Application.onCreate ran ${answer.getInt("applicationCreated")} times there"
      }
      answer.getString("process")
    }
    check("a runtime permission granted here is granted in :remote") {
      val here = checkSelfPermission(android.Manifest.permission.READ_CONTACTS)
      val there = contentResolver.call(provider, "where", null, null)!!.getInt("readContacts")
      require(here == android.content.pm.PackageManager.PERMISSION_GRANTED) { "not granted here" }
      require(there == here) { ":remote says $there" }
    }
    sendBroadcast(
      Intent(this, RemoteReceiver::class.java).putExtra("text", "hello :remote"),
    )
    // A PendingIntent of this process's, which :remote cancels: cancelled here too.
    val toCancel =
      android.app.PendingIntent.getBroadcast(
        this,
        7,
        Intent("com.example.multi.CANCELLED").setPackage(packageName),
        android.app.PendingIntent.FLAG_IMMUTABLE,
      )
    startService(Intent(this, CancelService::class.java).putExtra("pending", toCancel))
    bindService(
      Intent(this, RemoteService::class.java),
      object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
          val remote = IRemote.Stub.asInterface(binder)
          check("service is a proxy, not the object") {
            require(remote !is IRemote.Stub) { "Stub.asInterface returned the local Stub" }
          }
          expect(
            "service process name",
            runCatching { remote.processName() }.getOrElse { it },
            remoteName,
          )
          check("service pid differs") {
            val pid = remote.pid()
            require(pid != Process.myPid()) { "same pid $pid" }
            pid
          }
          expect("statics are per process", runCatching { remote.counter() }.getOrElse { it }, 0)
          expect(
            "one uid across processes",
            runCatching { remote.uid() }.getOrElse { it },
            Process.myUid(),
          )
          expect(
            "the caller's uid, as :remote sees it",
            runCatching { remote.callerUid() }.getOrElse { it },
            Process.myUid(),
          )
          check("an in argument is copied") {
            val note = Note("mine")
            val back = remote.edit(note)
            require(note.text == "mine") { "the caller's note became <${note.text}>" }
            require(back.text == "mine (edited in $remoteName)") { "came back <${back.text}>" }
            back.text
          }
          check("Application.onCreate in each process") {
            val lines = File(filesDir, "processes.log").readLines()
            require("onCreate $packageName" in lines && "onCreate $remoteName" in lines) {
              "$lines"
            }
            require("RemoteService.onCreate $remoteName" in lines) { "$lines" }
            lines.size
          }
          check("a service started from Application.onCreate runs in its process") {
            val lines = File(filesDir, "processes.log").readLines()
            require("StartupService $remoteName" in lines) { "$lines" }
          }
          check("a PendingIntent cancelled in :remote is cancelled here") {
            val lines = File(filesDir, "processes.log").readLines()
            require("CancelService cancelled in $remoteName" in lines) { "$lines" }
            // The cancel reaches this process just after :remote logs it: up to a second.
            var cancelled = false
            for (attempt in 1..20) {
              cancelled = runCatching { toCancel.send() }.isFailure
              if (cancelled) break
              Thread.sleep(50)
            }
            require(cancelled) { "send() still went through" }
          }
          check("a PendingIntent from Application.onCreate comes back from :remote") {
            val lines = File(filesDir, "processes.log").readLines()
            require("startup pending heard in $packageName" in lines) { "$lines" }
          }
          check("a PendingIntent from :remote read in Application.onCreate") {
            val lines = File(filesDir, "processes.log").readLines()
            require("startup read pending $packageName" in lines) { "$lines" }
          }
          check("a provider in :remote answers Application.onCreate") {
            val lines = File(filesDir, "processes.log").readLines()
            require("startup provider $remoteName" in lines) { "$lines" }
          }
          check("files directory shared") {
            File(filesDir, "from-main.txt").writeText("main wrote this")
            val there = remote.readLog()
            require("onCreate $packageName" in there) { there }
          }
          // Ordered, naming the app: its :remote manifest receiver, and by package its :remote
          // runtime receiver, are steps.
          var orderedNamed: String? = null
          var orderedPackage: String? = null
          sendOrderedBroadcast(
            Intent().setComponent(ComponentName(this@MainActivity, RemoteReceiver::class.java)),
            null,
            object : android.content.BroadcastReceiver() {
              override fun onReceive(context: Context, intent: Intent) {
                orderedNamed = resultData
              }
            },
            null,
            RESULT_OK,
            null,
            null,
          )
          sendOrderedBroadcast(
            Intent("com.example.multi.ORDERED").setPackage(packageName),
            null,
            object : android.content.BroadcastReceiver() {
              override fun onReceive(context: Context, intent: Intent) {
                orderedPackage = resultData
              }
            },
            null,
            RESULT_OK,
            null,
            null,
          )
          // An implicit ordered broadcast: :remote's runtime receiver, not exported, is a step.
          var orderedResult: String? = null
          sendOrderedBroadcast(
            Intent("com.example.multi.ORDERED"),
            null,
            object : android.content.BroadcastReceiver() {
              override fun onReceive(context: Context, intent: Intent) {
                orderedResult = resultData
              }
            },
            null,
            RESULT_OK,
            null,
            null,
          )
          sendBroadcast(
            Intent("com.example.multi.SIBLING")
              .setPackage(packageName)
              .putExtra("text", "to siblings"),
          )
          check("running processes") {
            val names =
              getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty().map {
                it.processName
              }
            require(names.sorted() == listOf(packageName, remoteName)) { "$names" }
            names
          }
          main.postDelayed(
            {
              check("a broadcast to the app's own package reaches :remote's runtime receiver") {
                val lines = File(filesDir, "processes.log").readLines()
                // Once: the default process's local delivery does not send it on again.
                require(lines.count { it == "sibling $remoteName to siblings" } == 1) { "$lines" }
              }
              check("...and its manifest receiver, in :remote only") {
                val lines = File(filesDir, "processes.log").readLines()
                require(lines.count { it == "RemoteReceiver $remoteName to siblings" } == 1) {
                  "$lines"
                }
                require("RemoteReceiver $packageName to siblings" !in lines) { "ran here: $lines" }
              }
              check("receiver in :remote") {
                val lines = File(filesDir, "processes.log").readLines()
                require("RemoteReceiver $remoteName hello :remote" in lines) { "$lines" }
              }
              expect(
                "an ordered broadcast reaches :remote's runtime receiver",
                orderedResult,
                "heard in $remoteName",
              )
              expect(
                "an ordered broadcast to :remote's manifest receiver",
                orderedNamed,
                "RemoteReceiver in $remoteName",
              )
              expect(
                "an ordered broadcast to the app's package reaches :remote",
                orderedPackage,
                "heard in $remoteName",
              )
              unbindService(this)
              val line = "DONE remote $passed/$total"
              Log.i(TAG, line)
              log.append(line + "\n")
            },
            1500,
          )
        }

        override fun onServiceDisconnected(name: ComponentName) {}
      },
      BIND_AUTO_CREATE,
    )
  }

  /**
   * The `:remote` process dies, killed by its own service: a death recipient and the connection
   * hear of it, the connection (BIND_AUTO_CREATE) is bound again to a new process, and the provider
   * answers from that one.
   */
  private fun kill() {
    passed = 0
    total = 0
    // Set on a binder thread (binderDied) and the main thread: read on the main one.
    val died = java.util.concurrent.atomic.AtomicBoolean()
    val disconnected = java.util.concurrent.atomic.AtomicBoolean()
    var firstPid = 0
    var secondPid = 0
    var oldBinder: IBinder? = null
    // Two more bindings of the same service: one delivered inline (on the binder thread, not the
    // main one), bound again after the death as BIND_AUTO_CREATE says; one that unbinds when it
    // is disconnected, and so is not bound again.
    val inlineConnects = java.util.concurrent.atomic.AtomicInteger()
    val inline =
      object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
          inlineConnects.incrementAndGet()
        }

        override fun onServiceDisconnected(name: ComponentName) {}
      }
    val releaseConnects = java.util.concurrent.atomic.AtomicInteger()
    val release =
      object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
          releaseConnects.incrementAndGet()
        }

        override fun onServiceDisconnected(name: ComponentName) {
          unbindService(this)
        }
      }
    bindService(
      Intent(this, RemoteService::class.java),
      BIND_AUTO_CREATE,
      java.util.concurrent.Executor { it.run() },
      inline,
    )
    bindService(Intent(this, RemoteService::class.java), release, BIND_AUTO_CREATE)
    val connection =
      object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
          val remote = IRemote.Stub.asInterface(binder)
          if (firstPid == 0) {
            firstPid = remote.pid()
            oldBinder = binder
            binder.linkToDeath({ died.set(true) }, 0)
            // Killed once all three bindings are connected.
            val kill =
              object : Runnable {
                override fun run() {
                  if (inlineConnects.get() < 1 || releaseConnects.get() < 1) {
                    main.postDelayed(this, 50)
                  } else {
                    runCatching { remote.die() }
                  }
                }
              }
            main.post(kill)
          } else {
            secondPid = runCatching { remote.pid() }.getOrDefault(-1)
          }
        }

        override fun onServiceDisconnected(name: ComponentName) {
          disconnected.set(true)
        }
      }
    bindService(Intent(this, RemoteService::class.java), connection, BIND_AUTO_CREATE)
    // A new process takes a few seconds to start: checked once it is connected, or after a minute
    // of real time (the main thread's clock can run ahead of it).
    val deadline = System.currentTimeMillis() + 60_000
    val finish =
      object : Runnable {
        override fun run() {
          if (
            (secondPid == 0 || inlineConnects.get() < 2) && System.currentTimeMillis() < deadline
          ) {
            main.postDelayed(this, 500)
            return
          }
          expect("binderDied", died.get(), true)
          expect("onServiceDisconnected", disconnected.get(), true)
          check("bound again to a new process") {
            require(secondPid > 0 && secondPid != firstPid) { "pids $firstPid then $secondPid" }
            secondPid
          }
          expect("an inline binding is bound again", inlineConnects.get(), 2)
          expect("one unbound in onServiceDisconnected is not", releaseConnects.get(), 1)
          check("a binder of the dead process stays dead") {
            val stale = oldBinder!!
            require(!stale.isBinderAlive) { "isBinderAlive" }
            val call = runCatching { IRemote.Stub.asInterface(stale).pid() }
            require(call.exceptionOrNull() is android.os.RemoteException) { "pid() gave $call" }
          }
          check("provider answers from the new process") {
            val pid =
              contentResolver
                .call(Uri.parse("content://com.example.multi.remote"), "where", null, null)!!
                .getInt("pid")
            require(pid == secondPid) { "pid $pid, the service's $secondPid" }
          }
          unbindService(connection)
          unbindService(inline)
          val line = "DONE kill $passed/$total"
          Log.i(TAG, line)
          log.append(line + "\n")
        }
      }
    main.postDelayed(finish, 2000)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    log = TextView(this).apply { setTextColor(Color.WHITE) }
    setContentView(
      ScrollView(this).apply {
        setBackgroundColor(Color.rgb(40, 70, 40))
        fitsSystemWindows = true
        addView(
          LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
              Button(this@MainActivity).apply {
                text = "Run"
                isAllCaps = false
                setOnClickListener { run() }
              },
            )
            addView(
              Button(this@MainActivity).apply {
                text = "Kill remote"
                isAllCaps = false
                setOnClickListener { kill() }
              },
            )
            addView(log)
          },
        )
      },
    )
  }

  companion object {
    const val TAG = "Multi"
  }
}
