package com.example.client

import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.database.ContentObserver
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.example.vault.IVault
import com.example.vault.IVaultCallback
import java.io.File
import java.io.FileNotFoundException

/**
 * Calls into `com.example.vault`, which runs in a simulator of its own, and into the device's
 * shared storage. Each button runs one group of checks; each check logs `PASS <name>` or `FAIL
 * <name>: <why>` under the tag `Interop`, and a group ends with `DONE <group> <passed>/<total>`.
 */
class ClientActivity : ComponentActivity() {
  private val main = Handler(Looper.getMainLooper())
  private lateinit var log: TextView
  private var passed = 0
  private var total = 0

  // ---------------------------------------------------------------------------------------------
  // Reporting

  private fun report(ok: Boolean, name: String, detail: Any?) {
    total++
    if (ok) passed++
    val line = if (ok) "PASS $name" else "FAIL $name: $detail"
    Log.i(TAG, line + if (ok && detail != null) " ($detail)" else "")
    log.append(line + "\n")
  }

  private fun check(name: String, block: () -> Any?) {
    try {
      report(true, name, block())
    } catch (t: Throwable) {
      report(false, name, t.toString())
    }
  }

  private fun expect(name: String, actual: Any?, expected: Any?) =
    report(actual == expected, name, "expected <$expected> but was <$actual>")

  private inline fun <reified T : Throwable> expectThrows(name: String, block: () -> Any?) {
    try {
      val result = block()
      report(false, name, "no ${T::class.simpleName}, got $result")
    } catch (t: Throwable) {
      report(t is T, name, t.toString())
    }
  }

  private fun begin() {
    passed = 0
    total = 0
  }

  private fun done(group: String) {
    val line = "DONE $group $passed/$total"
    Log.i(TAG, line)
    log.append(line + "\n")
  }

  // ---------------------------------------------------------------------------------------------
  // Content providers

  private fun providers() {
    begin()
    val resolver = contentResolver
    check("provider query") {
      resolver.query(NOTES, null, null, null, "_id")!!.use { c ->
        require(c.moveToFirst()) { "no rows" }
        require(c.getString(c.getColumnIndexOrThrow("title")) == "first") { "title" }
        require(c.getDouble(c.getColumnIndexOrThrow("stars")) == 4.5) { "stars" }
        require(c.isNull(c.getColumnIndexOrThrow("blob"))) { "blob not null" }
        "${c.count} rows, columns ${c.columnNames.toList()}"
      }
    }
    expect(
      "provider getType",
      resolver.getType(NOTES),
      "vnd.android.cursor.dir/vnd.com.example.vault.note",
    )
    expect(
      "provider call whoami",
      resolver.call(NOTES, "whoami", null, null)?.getString("caller"),
      packageName,
    )

    val changes = java.util.concurrent.atomic.AtomicInteger()
    val observer =
      object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
          changes.incrementAndGet()
        }
      }
    resolver.registerContentObserver(NOTES, true, observer)

    var inserted: Uri? = null
    check("provider insert") {
      inserted =
        resolver.insert(
          NOTES,
          ContentValues().apply {
            put("title", "from client")
            put("body", "written across apps")
            put("stars", 3.25)
            put("blob", byteArrayOf(1, 2, 3))
          },
        )!!
      inserted
    }
    val id = inserted?.let(ContentUris::parseId) ?: -1
    check("provider query by id, typed") {
      resolver.query(inserted!!, arrayOf("title", "stars", "blob"), null, null, null)!!.use { c ->
        require(c.count == 1 && c.moveToFirst()) { "rows ${c.count}" }
        require(c.getString(0) == "from client") { "title ${c.getString(0)}" }
        require(c.getType(1) == android.database.Cursor.FIELD_TYPE_FLOAT) { "type ${c.getType(1)}" }
        require(c.getBlob(2).toList() == listOf<Byte>(1, 2, 3)) { "blob" }
      }
    }
    expect(
      "provider update",
      resolver.update(inserted!!, ContentValues().apply { put("body", "edited") }, null, null),
      1,
    )
    expect(
      "provider call count",
      resolver.call(NotesAuthority, "count", null, null)?.getLong("count"),
      2L,
    )
    val attachment = Uri.withAppendedPath(inserted, "attachment")
    check("provider openOutputStream") {
      resolver.openOutputStream(attachment, "w")!!.use { it.write("attached".toByteArray()) }
    }
    expect(
      "provider openInputStream",
      resolver.openInputStream(attachment)?.use { it.readBytes().decodeToString() },
      "attached",
    )
    expect(
      "provider openFile sees the caller",
      resolver.call(NotesAuthority, "lastOpener", null, null)?.getString("caller"),
      packageName,
    )
    expectThrows<FileNotFoundException>("provider missing file") {
      resolver.openInputStream(Uri.withAppendedPath(NOTES, "999/attachment"))
    }
    expectThrows<IllegalArgumentException>("provider bad uri") {
      resolver.insert(Uri.parse("content://$NotesAuthorityName/nope"), ContentValues())
    }
    expectThrows<SecurityException>("provider not exported, no grant") {
      resolver.openInputStream(Uri.parse("content://com.example.vault.secrets/secret/door"))
    }
    expect(
      "provider unknown authority",
      resolver.query(Uri.parse("content://no.such/x"), null, null, null, null),
      null,
    )
    expect("provider delete", resolver.delete(Uri.withAppendedPath(NOTES, "$id"), null, null), 1)
    expectThrows<SecurityException>("provider path permission the client lacks") {
      resolver.query(Uri.parse("content://$NotesAuthorityName/private"), null, null, null, null)
    }
    expect(
      "permission: another app's dangerous one is not granted at install",
      checkSelfPermission("com.example.vault.permission.READ_DIARY"),
      android.content.pm.PackageManager.PERMISSION_DENIED,
    )
    expect(
      "permission: another app's signature one, same signer",
      checkSelfPermission("com.example.vault.permission.SAME_SIGNER"),
      android.content.pm.PackageManager.PERMISSION_GRANTED,
    )
    // A third app (the e2e run installs one), which the vault's manifest has no <queries> for
    // and which has not called into it: hidden from the vault. The client sees it through its own
    // <queries> (a provider authority of the third app's).
    expect(
      "visibility: an app not in <queries> is hidden (from the vault)",
      resolver.call(NOTES, "sees", "com.example.multi", null)?.getBoolean("sees"),
      false,
    )
    expect(
      "visibility: the vault sees this app, which called into it",
      resolver.call(NOTES, "sees", packageName, null)?.getBoolean("sees"),
      true,
    )
    check("visibility: installed packages") {
      val names = packageManager.getInstalledPackages(0).map { it.packageName }
      require(VAULT in names) { "$names" }
      names.size
    }
    main.postDelayed(
      {
        // The vault's changes come over the device bus, in real time, which the main thread's
        // clock may have run ahead of: up to five seconds more for them, off the main thread.
        Thread {
          val until = System.currentTimeMillis() + 5000
          while (changes.get() < 3 && System.currentTimeMillis() < until) Thread.sleep(50)
          main.post {
            resolver.unregisterContentObserver(observer)
            report(
              changes.get() >= 3,
              "provider ContentObserver across apps",
              "${changes.get()} changes",
            )
            done("providers")
          }
        }
          .start()
      },
      1500,
    )
  }

  // ---------------------------------------------------------------------------------------------
  // Services

  private fun vaultIntent(cls: String) = Intent().setClassName(VAULT, "$VAULT.$cls")

  private fun services() {
    begin()
    val connection =
      object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
          report(true, "aidl connected", name.flattenToShortString())
          val vault = IVault.Stub.asInterface(binder)
          expect("aidl add", runCatching { vault.add(20, 22) }.getOrElse { it }, 42)
          expect("aidl echo", runCatching { vault.echo("hi") }.getOrElse { it }, "vault: hi")
          check("aidl Bundle round trip") {
            vault.put(
              "k",
              Bundle().apply {
                putInt("i", 7)
                putString("s", "seven")
                putStringArray("a", arrayOf("x", "y"))
                putBundle("nested", Bundle().apply { putLong("l", 1L shl 40) })
              },
            )
            val back = vault.get("k")!!
            require(back.getInt("i") == 7 && back.getString("s") == "seven") { "$back" }
            require(back.getStringArray("a")!!.toList() == listOf("x", "y")) { "array" }
            require(back.getBundle("nested")!!.getLong("l") == 1L shl 40) { "nested" }
          }
          expect(
            "aidl Binder.getCallingUid",
            runCatching { vault.callingUid() }.getOrElse { it },
            Process.myUid(),
          )
          expect(
            "aidl calling package",
            runCatching { vault.callingPackage() }.getOrElse { it },
            packageName,
          )
          var pong: String? = null
          check("aidl callback binder sent") {
            vault.ping(
              object : IVaultCallback.Stub() {
                override fun onPong(text: String?) {
                  pong = text
                }
              },
              "hi",
            )
          }
          expect(
            "aidl synchronous callback while waiting",
            runCatching {
              vault.ask(
                object : com.example.vault.IVaultQuestion.Stub() {
                  override fun answer(question: String?) =
                    if (question == "what is 6 x 7?") "42" else "?"
                },
              )
            }
              .getOrElse { it },
            "the client says 42",
          )
          expect(
            "aidl re-entrant callback",
            runCatching {
              vault.askAgain(
                object : com.example.vault.IVaultQuestion.Stub() {
                  // Calls the vault again, while the vault waits on this answer.
                  override fun answer(question: String?) = "${vault.add(40, 2)}"
                },
              )
            }
              .getOrElse { it },
            "again: 42",
          )
          check("fd: read a file the vault opened") {
            val text =
              android.os.ParcelFileDescriptor.AutoCloseInputStream(vault.openReport()).use {
                it.readBytes().decodeToString()
              }
            require(text == "the vault's report") { text }
            text
          }
          check("fd: the vault writes into the client's file") {
            val file = File(filesDir, "from-vault.txt")
            val pfd =
              android.os.ParcelFileDescriptor.open(
                file,
                android.os.ParcelFileDescriptor.MODE_WRITE_ONLY or
                  android.os.ParcelFileDescriptor.MODE_CREATE or
                  android.os.ParcelFileDescriptor.MODE_TRUNCATE,
              )
            vault.writeInto(pfd)
            pfd.close()
            require(file.readText() == "written by vault") { file.readText() }
          }
          check("fd: a pipe written while it is read, in this app") {
            val (read, write) = android.os.ParcelFileDescriptor.createPipe()
            val expected = (0 until 5).joinToString("") { "chunk $it\n" }
            Thread {
              android.os.ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                for (line in expected.lines().filter { it.isNotEmpty() }) {
                  out.write("$line\n".toByteArray())
                  out.flush()
                  Thread.sleep(50)
                }
              }
            }
              .start()
            val text =
              android.os.ParcelFileDescriptor.AutoCloseInputStream(read).use {
                it.readBytes().decodeToString()
              }
            require(text == expected) { "read <$text>" }
          }
          check("fd: a provider's stream, written as it is read (openPipeHelper)") {
            val text =
              contentResolver
                .openInputStream(Uri.parse("content://$NotesAuthorityName/stream"))!!
                .use { it.readBytes().decodeToString() }
            val expected = (0 until 5).joinToString("") { "chunk $it\n" }
            require(text == expected) { "read <$text>" }
          }
          check("fd: a pipe's read end from the vault, written as it is read") {
            val text =
              android.os.ParcelFileDescriptor.AutoCloseInputStream(vault.streamReport()).use {
                it.readBytes().decodeToString()
              }
            val expected = (0 until 5).joinToString("") { "part $it\n" }
            require(text == expected) { "read <$text>" }
          }
          check("fd: a pipe's write end from the vault, which reads the other end") {
            android.os.ParcelFileDescriptor.AutoCloseOutputStream(vault.openSink()).use {
              it.write("to the vault".toByteArray())
            }
            val text = vault.sinkText()
            require(text == "to the vault") { "the vault read <$text>" }
          }
          check("fd: a pipe's writer fails once its reader is gone") {
            val (read, write) = android.os.ParcelFileDescriptor.createPipe()
            read.close()
            // More than a pipe holds: a writer that also counted as a reader would block here.
            val failed = java.util.concurrent.CompletableFuture<Throwable?>()
            Thread {
              failed.complete(
                runCatching {
                  android.os.ParcelFileDescriptor.AutoCloseOutputStream(write).use {
                    it.write(ByteArray(1 shl 20))
                  }
                }
                  .exceptionOrNull(),
              )
            }
              .apply { isDaemon = true }
              .start()
            val error = runCatching { failed.get(5, java.util.concurrent.TimeUnit.SECONDS) }
            require(error.getOrNull() is java.io.IOException) { "the writer gave $error" }
          }
          check("fd: a pipe the vault writes into") {
            val (read, write) = android.os.ParcelFileDescriptor.createPipe()
            vault.writeInto(write)
            write.close()
            val text =
              android.os.ParcelFileDescriptor.AutoCloseInputStream(read).use {
                it.readBytes().decodeToString()
              }
            require(text == "written by vault") { text }
            text
          }
          val listener =
            object : IVaultCallback.Stub() {
              override fun onPong(text: String?) {}
            }
          expect(
            "aidl RemoteCallbackList keeps one binder once",
            runCatching {
              listOf(
                vault.listen(listener, true),
                vault.listen(listener, true),
                vault.listen(listener, false),
              )
            }
              .getOrElse { it },
            listOf(1, 1, 0),
          )
          main.postDelayed(
            {
              expect("aidl callback called back", pong, "pong: hi")
              unbindService(this)
              messenger()
            },
            1500,
          )
        }

        override fun onServiceDisconnected(name: ComponentName) {}
      }
    check("aidl bind by action") {
      require(
        bindService(Intent(VAULT_BIND).setPackage(VAULT), connection, Context.BIND_AUTO_CREATE),
      )
    }
  }

  private fun messenger() {
    var answer: Message? = null
    val replies =
      Messenger(
        object : Handler(Looper.getMainLooper()) {
          override fun handleMessage(msg: Message) {
            answer = Message.obtain(msg)
          }
        },
      )
    val connection =
      object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
          check("messenger send") {
            Messenger(binder).send(Message.obtain(null, 1, 21, 0).apply { replyTo = replies })
          }
          main.postDelayed(
            {
              expect("messenger reply to replyTo", answer?.arg1, 42)
              unbindService(this)
              startedServices()
            },
            1500,
          )
        }

        override fun onServiceDisconnected(name: ComponentName) {}
      }
    check("messenger bind") {
      require(bindService(vaultIntent("MessengerService"), connection, Context.BIND_AUTO_CREATE))
    }
  }

  private fun startedServices() {
    var answered: Int? = null
    val replies =
      Messenger(
        object : Handler(Looper.getMainLooper()) {
          override fun handleMessage(msg: Message) {
            if (msg.what == 3) answered = msg.arg1
          }
        },
      )
    check("startService with a Messenger extra") {
      startService(
        vaultIntent("JournalService")
          .putExtra("entry", "with messenger")
          .putExtra("replyTo", replies),
      )
    }
    main.postDelayed(
      {
        expect(
          "started service answered through the Messenger extra",
          answered,
          "with messenger".length,
        )
        moreStartedServices()
      },
      1500,
    )
  }

  private fun moreStartedServices() {
    check("startService") {
      startService(vaultIntent("JournalService").putExtra("entry", "first"))!!
        .flattenToShortString()
    }
    check("startService again") {
      startService(vaultIntent("JournalService").putExtra("entry", "second"))
    }
    expect("stopService", stopService(vaultIntent("JournalService")), true)
    expect(
      "started service ran in the vault",
      contentResolver.call(NotesAuthority, "journal", null, null)?.getString("journal"),
      "with messenger\nfirst\nsecond\ndestroyed\n",
    )
    val nobody =
      object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {}

        override fun onServiceDisconnected(name: ComponentName) {}
      }
    expectThrows<SecurityException>("bind not exported service") {
      bindService(vaultIntent("HiddenService"), nobody, Context.BIND_AUTO_CREATE)
    }
    expectThrows<SecurityException>("bind service behind a permission") {
      bindService(vaultIntent("LockedService"), nobody, Context.BIND_AUTO_CREATE)
    }
    expectThrows<SecurityException>("start not exported activity") {
      startActivity(vaultIntent("PrivateActivity"))
    }
    check("package visibility: the vault's components") {
      val info =
        packageManager.getPackageInfo(
          VAULT,
          android.content.pm.PackageManager.GET_PROVIDERS or
            android.content.pm.PackageManager.GET_SERVICES,
        )
      require(info.services!!.size == 6) { "services ${info.services?.map { it.name }}" }
      require(packageManager.resolveContentProvider("com.example.vault.notes", 0) != null) {
        "no notes provider"
      }
      require(packageManager.queryIntentServices(Intent(VAULT_BIND), 0).size == 1) { "bind action" }
      "${info.providers?.size} providers"
    }
    expect(
      "package uid agrees with the vault",
      packageManager.getPackageUid(packageName, 0),
      Process.myUid(),
    )
    done("services")
  }

  // ---------------------------------------------------------------------------------------------
  // Activity results

  private val echo =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      val data = result.data
      expect("echo resultCode", result.resultCode, RESULT_OK)
      expect("echo sum", data?.getIntExtra("sum", -1), 42)
      expect("echo caller", data?.getStringExtra("caller"), packageName)
      expect(
        "echo callingActivity",
        data?.getStringExtra("callingActivity"),
        "$packageName/.ClientActivity",
      )
      expect("echo string array", data?.getStringArrayExtra("tags")?.toList(), listOf("a", "b"))
      expect("echo nested bundle", data?.getBundleExtra("nested")?.getDouble("d"), 2.5)
      expect("echo action", data?.getStringExtra("action"), "com.example.client.ECHO")
      done("echo")
    }

  private fun startEcho() {
    begin()
    echo.launch(
      vaultIntent("EchoActivity")
        .setAction("com.example.client.ECHO")
        .putExtra("a", 20)
        .putExtra("b", 22)
        .putExtra("tags", arrayOf("a", "b"))
        .putExtra("nested", Bundle().apply { putDouble("d", 2.5) }),
    )
  }

  private val pickSecret =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      if (result.resultCode != RESULT_OK) {
        report(true, "pick secret cancelled", result.resultCode)
        done("pick")
        return@registerForActivityResult
      }
      val uri = result.data?.data
      expect("pick secret caller", result.data?.getStringExtra("caller"), packageName)
      expect("pick secret uri", uri?.authority, "com.example.vault.secrets")
      check("pick secret read through the grant") {
        val text = contentResolver.openInputStream(uri!!)!!.use { it.readBytes().decodeToString() }
        require(text == "the secret of door") { text }
        text
      }
      check("pick secret display name") {
        contentResolver.query(uri!!, null, null, null, null)!!.use { c ->
          c.moveToFirst()
          c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        }
      }
      done("pick")
    }

  private fun startPick() {
    begin()
    pickSecret.launch(Intent(PICK_SECRET).putExtra("name", "door"))
  }

  // ---------------------------------------------------------------------------------------------
  // Broadcasts, the clipboard and settings, shared with another app

  private var settingChanges = 0
  private var clipChanges = 0

  private fun heard(): List<String> =
    contentResolver.call(NotesAuthority, "heard", null, null)!!.getStringArrayList("lines")!!

  private fun broadcasts() {
    begin()
    sendBroadcast(Intent("com.example.interop.HELLO").putExtra("text", "hi"))
    sendBroadcast(
      Intent("com.example.interop.HELLO").putExtra("text", "guarded"),
      "com.example.client.permission.HEAR",
    )
    sendBroadcast(Intent("com.example.interop.PRIVATE"))
    sendBroadcast(Intent("com.example.vault.PING").putExtra("how", "implicit"))
    sendBroadcast(Intent("com.example.vault.PING").setPackage(VAULT).putExtra("how", "explicit"))
    // A third app's receiver in its :remote process (the e2e run checks it heard).
    sendBroadcast(
      Intent()
        .setComponent(ComponentName("com.example.multi", "com.example.multi.RemoteReceiver"))
        .putExtra("text", "from client"),
    )
    // ...and ordered: the chain reaches it in :remote too.
    sendOrderedBroadcast(
      Intent()
        .setComponent(ComponentName("com.example.multi", "com.example.multi.RemoteReceiver"))
        .putExtra("text", "ordered from client"),
      null,
    )
    @Suppress("DEPRECATION")
    sendStickyBroadcast(Intent("com.example.interop.STICKY").putExtra("text", "stuck"))
    // The client's own ordered receiver, below the vault's (priority 10).
    var ownOrdered = 0
    val own =
      object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          ownOrdered++
          resultData = "$resultData,client"
        }
      }
    registerReceiver(
      own,
      android.content.IntentFilter("com.example.interop.ORDERED"),
      RECEIVER_EXPORTED,
    )
    val finals = mutableListOf<String?>()
    fun ordered(abort: Boolean) =
      sendOrderedBroadcast(
        Intent("com.example.interop.ORDERED").putExtra("abort", abort),
        null,
        object : android.content.BroadcastReceiver() {
          override fun onReceive(context: Context, intent: Intent) {
            finals += resultData
          }
        },
        main,
        0,
        "start",
        null,
      )
    ordered(abort = false)
    ordered(abort = true)
    getSystemService(android.content.ClipboardManager::class.java)
      .setPrimaryClip(android.content.ClipData.newPlainText("client", "from client"))
    main.postDelayed(
      {
        val heard = runCatching { heard() }.getOrElse { listOf("$it") }
        expect(
          "broadcast: implicit reaches the vault's runtime receiver",
          "hello hi" in heard,
          true,
        )
        expect(
          "broadcast: not to a receiver without its permission",
          "hello guarded" in heard,
          false,
        )
        expect("broadcast: not to a receiver not exported", "private" in heard, false)
        expect(
          "broadcast: explicit reaches the vault's manifest receiver",
          "ping explicit" in heard,
          true,
        )
        expect(
          "broadcast: implicit does not reach a manifest receiver",
          "ping implicit" in heard,
          false,
        )
        expect("broadcast: ordered, priority first", finals.getOrNull(0), "start,vault,client")
        expect("broadcast: ordered, aborted by the vault", finals.getOrNull(1), "start,vault")
        expect("broadcast: the aborted one skips the client's receiver", ownOrdered, 1)
        unregisterReceiver(own)
        expect(
          "broadcast: sticky, for a receiver registered later",
          contentResolver.call(NotesAuthority, "sticky", null, null)?.getString("text"),
          "stuck",
        )
        expect(
          "clipboard: hidden from the vault in the background",
          contentResolver.call(NotesAuthority, "clip", null, null)?.getString("text"),
          null,
        )
        val before = clipChanges
        contentResolver.call(NotesAuthority, "setClip", "from vault", null)
        main.postDelayed(
          {
            expect(
              "clipboard: the vault's clip, read on screen",
              getSystemService(android.content.ClipboardManager::class.java)
                .primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
              "from vault",
            )
            expect("clipboard: the client's listener heard it", clipChanges > before, true)
            expect(
              "settings: a global setting written through the vault",
              android.provider.Settings.Global.getString(contentResolver, "interop_flag"),
              "on",
            )
            expect("settings: the client's observer heard it", settingChanges > 0, true)
            expect(
              "settings: the vault reads it too",
              contentResolver
                .call(NotesAuthority, "setting", "interop_flag", null)
                ?.getString("value"),
              "on",
            )
            done("broadcasts")
          },
          1000,
        )
      },
      2000,
    )
  }

  // ---------------------------------------------------------------------------------------------
  // PendingIntents handed to another app

  private fun fire(
    pending: android.app.PendingIntent,
    code: Int = 0,
    finished: Boolean = false,
    permission: String? = null,
  ) {
    startService(
      vaultIntent("FireService")
        .putExtra("pending", pending)
        .putExtra("code", code)
        .putExtra("finished", finished)
        .putExtra("permission", permission),
    )
  }

  private fun guarded(requestCode: Int, mine: String) =
    android.app.PendingIntent.getBroadcast(
      this,
      requestCode,
      Intent(this, GuardedReceiver::class.java).putExtra("mine", mine),
      android.app.PendingIntent.FLAG_IMMUTABLE,
    )

  private fun pendingIntents() {
    begin()
    Callbacks.broadcast = null
    Callbacks.activity = null
    Callbacks.result = null
    Callbacks.oneShot = 0
    Callbacks.guarded.clear()
    val flags =
      android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
    var finished = false
    registerReceiver(
      object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          finished = true
        }
      },
      android.content.IntentFilter("com.example.client.FIRE_FINISHED"),
      RECEIVER_EXPORTED,
    )
    check("PendingIntent broadcast handed over") {
      fire(
        android.app.PendingIntent.getBroadcast(
          this,
          1,
          Intent(this, CallbackReceiver::class.java).putExtra("mine", "kept"),
          flags,
        ),
        finished = true,
      )
    }
    check("PendingIntent activity handed over") {
      fire(
        android.app.PendingIntent.getActivity(
          this,
          2,
          Intent(this, CallbackActivity::class.java).putExtra("mine", "kept"),
          flags,
        ),
      )
    }
    var canceled = false
    registerReceiver(
      object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          canceled = true
        }
      },
      android.content.IntentFilter("com.example.client.FIRE_CANCELED"),
      RECEIVER_EXPORTED,
    )
    check("PendingIntent cancelled before it is sent") {
      val pending =
        android.app.PendingIntent.getBroadcast(
          this,
          3,
          Intent(this, CallbackReceiver::class.java).putExtra("mine", "cancelled"),
          flags,
        )
      pending.cancel()
      fire(pending)
    }
    check("one-shot PendingIntent sent twice") {
      startService(
        vaultIntent("FireService")
          .putExtra(
            "pending",
            android.app.PendingIntent.getBroadcast(
              this,
              4,
              Intent(this, OneShotReceiver::class.java),
              android.app.PendingIntent.FLAG_ONE_SHOT or android.app.PendingIntent.FLAG_IMMUTABLE,
            ),
          )
          .putExtra("times", 2),
      )
    }
    check("PendingIntent sent with a receiver permission") {
      // The client holds WRITE_NOTES, but not the vault's LOCKED.
      fire(guarded(5, "held"), permission = "com.example.vault.permission.WRITE_NOTES")
      fire(guarded(6, "not held"), permission = "com.example.vault.permission.LOCKED")
    }
    expectThrows<android.app.PendingIntent.CanceledException>(
      "createPendingResult cancelled, then sent",
    ) {
      createPendingResult(PENDING_RESULT + 1, Intent(), flags).apply { cancel() }.send()
    }
    expectThrows<android.app.PendingIntent.CanceledException>(
      "createPendingResult one-shot, sent twice",
    ) {
      val once =
        createPendingResult(
          PENDING_RESULT + 2,
          Intent(),
          android.app.PendingIntent.FLAG_ONE_SHOT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
      once.send()
      once.send()
    }
    check("createPendingResult handed over") {
      fire(createPendingResult(PENDING_RESULT, Intent(), flags), code = RESULT_OK)
    }
    main.postDelayed(
      {
        val broadcast = Callbacks.broadcast
        expect(
          "PendingIntent broadcast sent by the vault",
          broadcast?.getStringExtra("firedBy"),
          VAULT,
        )
        expect(
          "PendingIntent broadcast keeps its extras",
          broadcast?.getStringExtra("mine"),
          "kept",
        )
        expect(
          "PendingIntent creator seen by the vault",
          broadcast?.getStringExtra("creator"),
          packageName,
        )
        expect(
          "PendingIntent mutable as the vault holds it",
          broadcast?.getBooleanExtra("holderImmutable", true),
          false,
        )
        val activity = Callbacks.activity
        expect(
          "PendingIntent activity started by the vault",
          activity?.getStringExtra("firedBy"),
          VAULT,
        )
        expect("PendingIntent activity keeps its extras", activity?.getStringExtra("mine"), "kept")
        val result = Callbacks.result
        expect("PendingIntent cancelled: the vault's send() threw", canceled, true)
        expect("one-shot PendingIntent ran once", Callbacks.oneShot, 1)
        expect("PendingIntent send's OnFinished called in the vault", finished, true)
        expect(
          "PendingIntent receiver permission: only the receiver holding it",
          Callbacks.guarded.sorted(),
          listOf("held"),
        )
        expect("createPendingResult code", result?.first, RESULT_OK)
        expect("createPendingResult data", result?.second?.getStringExtra("firedBy"), VAULT)
        done("pending")
      },
      2500,
    )
  }

  @Deprecated("createPendingResult answers through onActivityResult")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode == PENDING_RESULT) Callbacks.result = resultCode to data
  }

  // ---------------------------------------------------------------------------------------------
  // Shared storage

  private fun storage() {
    begin()
    check("app-specific external files") {
      val dir = getExternalFilesDir(null)!!
      File(dir, "mine.txt").writeText("only mine")
      require(File(dir, "mine.txt").readText() == "only mine")
      require(dir.path.contains("Android/data/$packageName")) { dir.path }
      dir.path
    }
    var download: Uri? = null
    check("MediaStore.Downloads insert") {
      val values =
        ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, "client-note.txt")
          put(MediaStore.Downloads.MIME_TYPE, "text/plain")
          put(MediaStore.Downloads.RELATIVE_PATH, "Download/")
          put(MediaStore.Downloads.IS_PENDING, 1)
        }
      download = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
      contentResolver.openOutputStream(download!!)!!.use { it.write("from client".toByteArray()) }
      contentResolver.update(
        download!!,
        ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
        null,
        null,
      )
      download
    }
    check("MediaStore.Downloads query") {
      contentResolver
        .query(
          MediaStore.Downloads.EXTERNAL_CONTENT_URI,
          arrayOf(
            MediaStore.Downloads.DISPLAY_NAME,
            MediaStore.Downloads.SIZE,
            MediaStore.Downloads.RELATIVE_PATH,
          ),
          "${MediaStore.Downloads.DISPLAY_NAME} = ?",
          arrayOf("client-note.txt"),
          null,
        )!!
        .use { c ->
          require(c.moveToFirst()) { "not found" }
          require(c.getLong(1) == 11L) { "size ${c.getLong(1)}" }
          "${c.getString(0)} in ${c.getString(2)}"
        }
    }
    expect(
      "shared Download seen by the vault",
      contentResolver
        .call(NotesAuthority, "readShared", "client-note.txt", null)
        ?.getString("text"),
      "from client",
    )
    var published: Uri? = null
    check("vault publishes to MediaStore") {
      published =
        Uri.parse(
          contentResolver
            .call(NotesAuthority, "publishImage", "vault.png", null)!!
            .getString("uri"),
        )
      published
    }
    check("MediaStore.Images: another app's picture") {
      contentResolver
        .query(
          MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
          arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.OWNER_PACKAGE_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
          ),
          "${MediaStore.Images.Media.DISPLAY_NAME} = ?",
          arrayOf("vault.png"),
          null,
        )!!
        .use { c ->
          require(c.moveToFirst()) { "not found" }
          require(c.getString(1) == VAULT) { "owner ${c.getString(1)}" }
          val uri =
            ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
          val bitmap = contentResolver.openInputStream(uri)!!.use(BitmapFactory::decodeStream)
          require(bitmap.width == 32) { "width ${bitmap.width}" }
          "${c.getString(2)} owned by ${c.getString(1)}"
        }
    }
    check("MediaStore ids agree across apps") {
      val found =
        contentResolver
          .query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.DISPLAY_NAME} = ?",
            arrayOf("vault.png"),
            null,
          )!!
          .use { c ->
            if (c.moveToFirst())
              ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
            else null
          }
      require(found == published) { "found $found, the vault inserted $published" }
      found
    }
    expectThrows<SecurityException>("MediaStore: another app's picture is read-only") {
      contentResolver.delete(published!!, null, null)
    }
    check("MediaStore: another app's download is hidden") {
      val theirs =
        Uri.parse(
          contentResolver
            .call(NotesAuthority, "publishDownload", "vault-note.txt", null)!!
            .getString("uri"),
        )
      val seen =
        contentResolver
          .query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Downloads.DISPLAY_NAME),
            null,
            null,
            null,
          )!!
          .use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList() }
      require("vault-note.txt" !in seen && "client-note.txt" in seen) { "$seen" }
      require(contentResolver.query(theirs, null, null, null, null)!!.use { it.count } == 0) {
        "by id"
      }
      seen
    }
    check("MediaStore: another app's download, granted") {
      val granted =
        Uri.parse(
          contentResolver
            .call(NotesAuthority, "grantDownload", "granted.txt", null)!!
            .getString("uri"),
        )
      val text = contentResolver.openInputStream(granted)!!.use { it.readBytes().decodeToString() }
      require(text == "granted to you") { text }
      text
    }
    check("MediaStore: another app's download, granted write-only") {
      val uri =
        Uri.parse(
          contentResolver
            .call(NotesAuthority, "grantWriteOnly", "write-only.txt", null)!!
            .getString("uri"),
        )
      contentResolver.openOutputStream(uri, "w")!!.use {
        it.write("client wrote this".toByteArray())
      }
      val back =
        contentResolver.call(NotesAuthority, "readUri", uri.toString(), null)!!.getString("text")
      require(back == "client wrote this") { "the vault read <$back>" }
      require(runCatching { contentResolver.openInputStream(uri) }.isFailure) {
        "readable without a read grant"
      }
      back
    }
    check("MediaStore move by RELATIVE_PATH") {
      val uri =
        contentResolver.insert(
          MediaStore.Downloads.EXTERNAL_CONTENT_URI,
          ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, "moving.txt") },
        )!!
      contentResolver.openOutputStream(uri)!!.use { it.write("moving".toByteArray()) }
      contentResolver.update(
        uri,
        ContentValues().apply { put(MediaStore.Downloads.RELATIVE_PATH, "Documents/Moved/") },
        null,
        null,
      )
      val f =
        File(
          android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOCUMENTS,
          ),
          "Moved/moving.txt",
        )
      require(f.readText() == "moving") { "$f" }
      require(contentResolver.delete(uri, null, null) == 1)
      f.path
    }
    check("MediaStore.Images insert and delete own") {
      val uri =
        contentResolver.insert(
          MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
          ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "client.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
          },
        )!!
      contentResolver.openOutputStream(uri)!!.use {
        android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
          .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
      }
      require(contentResolver.delete(uri, null, null) == 1) { "not deleted" }
    }
    done("storage")
  }

  private val openDocument =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      begin()
      expect("SAF open document picked", uri != null, true)
      if (uri != null) {
        expect(
          "SAF open document read",
          contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() },
          "from client",
        )
        check("SAF open document name") {
          contentResolver.query(uri, null, null, null, null)!!.use { c ->
            c.moveToFirst()
            c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
          }
        }
        expect("SAF isDocumentUri", DocumentsContract.isDocumentUri(this, uri), true)
        check("SAF document visible to the vault") {
          // The vault reads the same file in shared storage.
          contentResolver
            .call(NotesAuthority, "readShared", "client-note.txt", null)!!
            .getString("text")!!
        }
      }
      done("open")
    }

  private val createDocument =
    registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
      begin()
      expect("SAF create document", uri != null, true)
      if (uri != null) {
        check("SAF create document write") {
          contentResolver.openOutputStream(uri)!!.use { it.write("report body".toByteArray()) }
        }
        expect(
          "SAF create document read back",
          contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() },
          "report body",
        )
      }
      done("create")
    }

  private val openTree =
    registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
      begin()
      expect("SAF tree picked", tree != null, true)
      if (tree == null) return@registerForActivityResult done("tree")
      val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
      check("SAF takePersistableUriPermission") {
        contentResolver.takePersistableUriPermission(tree, flags)
        require(
          contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission },
        ) {
          "${contentResolver.persistedUriPermissions}"
        }
      }
      val treeDoc =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
      fun children(): List<String> {
        val uri =
          DocumentsContract.buildChildDocumentsUriUsingTree(
            tree,
            DocumentsContract.getTreeDocumentId(tree),
          )
        return contentResolver
          .query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)!!
          .use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList() }
      }
      check("SAF tree list children") {
        children().also { require("client-note.txt" in it) { "$it" } }
      }
      var made: Uri? = null
      check("SAF tree createDocument") {
        made =
          DocumentsContract.createDocument(
            contentResolver,
            treeDoc,
            "text/plain",
            "made-in-tree.txt",
          )!!
        contentResolver.openOutputStream(made!!)!!.use { it.write("tree".toByteArray()) }
        made
      }
      check("SAF tree renameDocument") {
        made = DocumentsContract.renameDocument(contentResolver, made!!, "renamed.txt")!!
        require("renamed.txt" in children()) { "${children()}" }
        made
      }
      check("SAF tree createDocument directory") {
        val dir =
          DocumentsContract.createDocument(
            contentResolver,
            treeDoc,
            DocumentsContract.Document.MIME_TYPE_DIR,
            "sub",
          )!!
        DocumentsContract.createDocument(contentResolver, dir, "text/plain", "deep.txt")!!
      }
      check("SAF tree deleteDocument") {
        require(DocumentsContract.deleteDocument(contentResolver, made!!))
        require("renamed.txt" !in children()) { "${children()}" }
      }
      check("SAF tree file is in shared storage") {
        val f =
          File(
            android.os.Environment.getExternalStoragePublicDirectory(
              android.os.Environment.DIRECTORY_DOWNLOADS,
            ),
            "sub/deep.txt",
          )
        require(f.exists()) { "$f" }
        f.path
      }
      done("tree")
    }

  // ---------------------------------------------------------------------------------------------
  // Another app's :remote process (samples/multiprocess, which the e2e run installs)

  private fun remoteApp() {
    begin()
    val multi = "com.example.multi"
    val remote = "$multi:remote"
    val shared = Uri.parse("content://com.example.multi.shared")
    check("remote app: visible through this app's <queries>") {
      packageManager.getPackageInfo(multi, 0).packageName
    }
    // In :remote, or in the app's one process when the device runs each app in one (--one-process):
    // the e2e run checks which, from these INFO lines.
    check("remote app: its exported provider runs in its process and sees this app") {
      val who = contentResolver.call(shared, "who", null, null)!!
      val process = who.getString("process")
      Log.i(TAG, "INFO remote provider process $process")
      require(process == remote || process == multi) { "process $process" }
      require(who.getString("callingPackage") == packageName) {
        "callingPackage ${who.getString("callingPackage")}"
      }
      require(who.getInt("callingUid") == Process.myUid()) {
        "callingUid ${who.getInt("callingUid")}"
      }
      require(who.getInt("uid") != Process.myUid()) { "the same uid as this app" }
    }
    expect(
      "remote app: a signature permission is refused to another signer",
      contentResolver.call(shared, "sameSigner", null, null)?.getInt("granted"),
      android.content.pm.PackageManager.PERMISSION_DENIED,
    )
    bindService(
      Intent().setComponent(ComponentName(multi, "$multi.SharedService")),
      object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
          check("remote app: its exported service runs in its process and sees this app") {
            val data = android.os.Parcel.obtain()
            val reply = android.os.Parcel.obtain()
            try {
              binder.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)
              val process = reply.readString()
              val uid = reply.readInt()
              val pid = reply.readInt()
              Log.i(TAG, "INFO remote service process $process")
              require(process == remote || process == multi) { "process $process" }
              require(uid == Process.myUid()) { "callingUid $uid" }
              require(pid == Process.myPid()) { "callingPid $pid" }
            } finally {
              data.recycle()
              reply.recycle()
            }
          }
          // The service registered an exported runtime receiver in :remote as it started.
          sendBroadcast(
            Intent("com.example.multi.PACKAGE").setPackage(multi).putExtra("text", "plain"),
          )
          var ordered: String? = null
          sendOrderedBroadcast(
            Intent("com.example.multi.PACKAGE").setPackage(multi),
            null,
            object : android.content.BroadcastReceiver() {
              override fun onReceive(context: Context, intent: Intent) {
                ordered = resultData
              }
            },
            null,
            RESULT_OK,
            null,
            null,
          )
          // :remote's PendingIntents, as this app's notification's content and action.
          val pending = contentResolver.call(shared, "pending", null, null)!!
          val broadcast =
            pending.getParcelable("broadcast", android.app.PendingIntent::class.java)!!
          val start = pending.getParcelable("service", android.app.PendingIntent::class.java)!!
          expect("remote app: its PendingIntent's creator", broadcast.creatorPackage, multi)
          // ...and as this app's alarms, an hour out: the e2e run fires them now (alarms fire).
          val alarms = getSystemService(android.app.AlarmManager::class.java)
          val inAnHour = System.currentTimeMillis() + 60 * 60 * 1000L
          alarms.set(
            android.app.AlarmManager.RTC,
            inAnHour,
            pending.getParcelable("alarmBroadcast", android.app.PendingIntent::class.java)!!,
          )
          alarms.set(
            android.app.AlarmManager.RTC,
            inAnHour + 1000,
            pending.getParcelable("alarmService", android.app.PendingIntent::class.java)!!,
          )
          val notifications = getSystemService(android.app.NotificationManager::class.java)
          notifications.createNotificationChannel(
            android.app.NotificationChannel(
              "remote",
              "Remote app",
              android.app.NotificationManager.IMPORTANCE_DEFAULT,
            ),
          )
          notifications.notify(
            REMOTE_NOTIFICATION,
            android.app.Notification.Builder(this@ClientActivity, "remote")
              .setSmallIcon(android.R.drawable.ic_dialog_info)
              .setContentTitle("Another app's PendingIntents")
              .setContentIntent(broadcast)
              .addAction(
                android.app.Notification.Action.Builder(null, "Start its service", start).build(),
              )
              .build(),
          )
          main.postDelayed(
            {
              check("remote app: a broadcast to its package reaches :remote's runtime receiver") {
                val heard =
                  contentResolver.call(shared, "heard", null, null)!!.getStringArrayList("heard")!!
                require("package plain" in heard) { "$heard" }
              }
              check("remote app: ...and an ordered one, its result") {
                require(ordered == "heard in $remote" || ordered == "heard in $multi") {
                  "$ordered"
                }
              }
              unbindService(this)
              // The e2e run taps the notification and its action, and checks :remote heard them.
              done("remote")
            },
            1500,
          )
        }

        override fun onServiceDisconnected(name: ComponentName) {}
      },
      BIND_AUTO_CREATE,
    )
  }

  // ---------------------------------------------------------------------------------------------

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    contentResolver.registerContentObserver(
      android.provider.Settings.Global.getUriFor("interop_flag"),
      false,
      object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
          settingChanges++
        }
      },
    )
    getSystemService(android.content.ClipboardManager::class.java).addPrimaryClipChangedListener {
      clipChanges++
    }
    log = TextView(this).apply { setTextColor(Color.WHITE) }
    fun button(text: String, action: () -> Unit) =
      Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { action() }
      }
    setContentView(
      ScrollView(this).apply {
        setBackgroundColor(Color.rgb(20, 60, 90))
        fitsSystemWindows = true
        addView(
          LinearLayout(this@ClientActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(button("Providers", ::providers))
            addView(button("Services", ::services))
            addView(button("Echo", ::startEcho))
            addView(button("Pick secret", ::startPick))
            addView(button("Storage", ::storage))
            addView(button("Pending intents", ::pendingIntents))
            addView(button("Broadcasts", ::broadcasts))
            addView(button("Remote app", ::remoteApp))
            addView(button("Open document") { openDocument.launch(arrayOf("text/plain")) })
            addView(button("Create document") { createDocument.launch("report.txt") })
            addView(button("Open tree") { openTree.launch(null) })
            addView(log)
          },
        )
      },
    )
  }

  companion object {
    const val TAG = "Interop"
    const val REMOTE_NOTIFICATION = 86
    const val PENDING_RESULT = 77
    const val VAULT = "com.example.vault"
    const val VAULT_BIND = "com.example.vault.action.BIND"
    const val PICK_SECRET = "com.example.vault.action.PICK_SECRET"
    const val NotesAuthorityName = "com.example.vault.notes"
    val NotesAuthority: String = NotesAuthorityName
    val NOTES: Uri = Uri.parse("content://$NotesAuthorityName/notes")
  }
}
