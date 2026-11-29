package com.example.vault

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileNotFoundException

/**
 * Notes, exported to every app: anyone reads them, only a holder of `WRITE_NOTES` writes them.
 * `content://com.example.vault.notes/notes[/<id>[/attachment]]`, plus `call` methods for what a row
 * cannot say (who is calling, the journal the started service keeps, publishing to MediaStore).
 */
class NotesProvider : ContentProvider() {
  private lateinit var db: SQLiteOpenHelper
  @Volatile private var lastOpener: String? = null

  override fun onCreate(): Boolean {
    Heard.register(context!!)
    db =
      object : SQLiteOpenHelper(context, "notes.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
          db.execSQL(
            "CREATE TABLE notes (_id INTEGER PRIMARY KEY, title TEXT, body TEXT, stars REAL, blob BLOB)",
          )
          db.execSQL("INSERT INTO notes (title, body, stars) VALUES ('first', 'hello', 4.5)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
      }
    return true
  }

  override fun query(
    uri: Uri,
    projection: Array<out String>?,
    selection: String?,
    selectionArgs: Array<out String>?,
    sortOrder: String?,
  ): Cursor {
    Log.i(TAG, "query $uri from $callingPackage")
    val (where, args) = scope(uri, selection, selectionArgs)
    return db.readableDatabase
      .query("notes", projection, where, args, null, null, sortOrder)
      .apply { setNotificationUri(context!!.contentResolver, NOTES) }
  }

  override fun getType(uri: Uri): String =
    when (matcher.match(uri)) {
      NOTES_ALL -> "vnd.android.cursor.dir/vnd.com.example.vault.note"
      NOTE -> "vnd.android.cursor.item/vnd.com.example.vault.note"
      ATTACHMENT -> "text/plain"
      else -> throw IllegalArgumentException("Unknown URI $uri")
    }

  override fun insert(uri: Uri, values: ContentValues?): Uri {
    require(matcher.match(uri) == NOTES_ALL) { "Cannot insert into $uri" }
    val id = db.writableDatabase.insertOrThrow("notes", null, values)
    Log.i(TAG, "insert $id from $callingPackage")
    context!!.contentResolver.notifyChange(NOTES, null)
    return ContentUris.withAppendedId(NOTES, id)
  }

  override fun update(
    uri: Uri,
    values: ContentValues?,
    selection: String?,
    selectionArgs: Array<out String>?,
  ): Int {
    val (where, args) = scope(uri, selection, selectionArgs)
    return db.writableDatabase.update("notes", values, where, args).also {
      if (it > 0) context!!.contentResolver.notifyChange(NOTES, null)
    }
  }

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
    val (where, args) = scope(uri, selection, selectionArgs)
    return db.writableDatabase.delete("notes", where, args).also {
      if (it > 0) context!!.contentResolver.notifyChange(NOTES, null)
    }
  }

  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    if (matcher.match(uri) == STREAM) {
      // Generated as it is read, through a pipe, as a provider streams content it makes: the
      // reader waits for each chunk, and sees the end only when the writer closes.
      return openPipeHelper(uri, "text/plain", null, null) { output, _, _, _, _ ->
        ParcelFileDescriptor.AutoCloseOutputStream(output).use { out ->
          for (line in STREAMED.lines().filter { it.isNotEmpty() }) {
            out.write("$line\n".toByteArray())
            out.flush()
            Thread.sleep(100)
          }
        }
      }
    }
    if (matcher.match(uri) != ATTACHMENT) throw FileNotFoundException("No file at $uri")
    lastOpener = callingPackage
    val file = File(context!!.filesDir, "attachments/${uri.pathSegments[1]}.txt")
    file.parentFile!!.mkdirs()
    if (!file.exists()) {
      if (mode == "r") throw FileNotFoundException("No attachment for ${uri.pathSegments[1]}")
      file.createNewFile()
    }
    Log.i(TAG, "openFile $uri $mode from $callingPackage")
    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
  }

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
    when (method) {
      "whoami" -> Bundle().apply { putString("caller", callingPackage) }
      // Whether the vault, which has no <queries>, sees package [arg] (API 30+ visibility).
      "sees" ->
        Bundle().apply {
          putBoolean(
            "sees",
            runCatching { context!!.packageManager.getPackageInfo(arg!!, 0) }.isSuccess,
          )
        }
      "heard" -> Bundle().apply { putStringArrayList("lines", ArrayList(Heard.lines)) }
      "sticky" -> Bundle().apply { putString("text", Heard.sticky(context!!)) }
      "clip" -> Bundle().apply { putString("text", Heard.clip(context!!)) }
      "setClip" -> Bundle().also { Heard.setClip(context!!, arg!!) }
      "setting" ->
        Bundle().apply {
          putString(
            "value",
            android.provider.Settings.Global.getString(context!!.contentResolver, arg),
          )
        }
      "lastOpener" -> Bundle().apply { putString("caller", lastOpener) }
      "grantDownload" ->
        // One of the vault's downloads, hidden from other apps, granted to the caller alone.
        Bundle().apply {
          val resolver = context!!.contentResolver
          val uri =
            resolver.insert(
              MediaStore.Downloads.EXTERNAL_CONTENT_URI,
              ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, arg) },
            )!!
          resolver.openOutputStream(uri)!!.use { it.write("granted to you".toByteArray()) }
          context!!.grantUriPermission(
            callingPackage,
            uri,
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
          )
          putString("uri", uri.toString())
        }
      "grantWriteOnly" ->
        // One of the vault's downloads the caller may write, but not read.
        Bundle().apply {
          val resolver = context!!.contentResolver
          val uri =
            resolver.insert(
              MediaStore.Downloads.EXTERNAL_CONTENT_URI,
              ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, arg) },
            )!!
          context!!.grantUriPermission(
            callingPackage,
            uri,
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
          )
          putString("uri", uri.toString())
        }
      "readUri" ->
        Bundle().apply {
          putString(
            "text",
            context!!.contentResolver.openInputStream(Uri.parse(arg))?.use {
              it.readBytes().decodeToString()
            },
          )
        }
      "publishDownload" ->
        Bundle().apply {
          val resolver = context!!.contentResolver
          val uri =
            resolver.insert(
              MediaStore.Downloads.EXTERNAL_CONTENT_URI,
              ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, arg)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
              },
            )!!
          resolver.openOutputStream(uri)!!.use { it.write("the vault's own".toByteArray()) }
          putString("uri", uri.toString())
        }
      "count" ->
        Bundle().apply {
          putLong(
            "count",
            android.database.DatabaseUtils.queryNumEntries(db.readableDatabase, "notes"),
          )
        }
      "journal" ->
        Bundle().apply {
          putString(
            "journal",
            File(context!!.filesDir, "journal.txt").takeIf { it.exists() }?.readText(),
          )
        }
      "publishImage" ->
        Bundle().apply { putString("uri", publishImage(arg ?: "vault.png").toString()) }
      "readShared" ->
        // A file in the device's shared Download directory, written there by another app.
        Bundle().apply {
          putString(
            "text",
            File(
                android.os.Environment.getExternalStoragePublicDirectory(
                  android.os.Environment.DIRECTORY_DOWNLOADS,
                ),
                arg!!,
              )
              .takeIf { it.exists() }
              ?.readText(),
          )
        }
      else -> throw IllegalArgumentException("No method $method")
    }

  /** Adds a picture to the device's shared `Pictures/Vault/`, owned by the vault. */
  private fun publishImage(name: String): Uri {
    val resolver = context!!.contentResolver
    val values =
      ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, name)
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Vault")
        put(MediaStore.Images.Media.IS_PENDING, 1)
      }
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
    resolver.openOutputStream(uri)!!.use { out ->
      val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
      Canvas(bitmap).drawColor(Color.MAGENTA)
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    }
    resolver.update(
      uri,
      ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
      null,
      null,
    )
    Log.i(TAG, "published $uri")
    return uri
  }

  private fun scope(
    uri: Uri,
    selection: String?,
    args: Array<out String>?,
  ): Pair<String?, Array<out String>?> =
    when (matcher.match(uri)) {
      NOTES_ALL -> selection to args
      NOTE ->
        listOfNotNull("_id = ?", selection?.let { "($it)" }).joinToString(" AND ") to
          (arrayOf(uri.lastPathSegment!!) + (args ?: emptyArray()))
      else -> throw IllegalArgumentException("Unknown URI $uri")
    }

  companion object {
    const val TAG = "Vault"
    const val AUTHORITY = "com.example.vault.notes"
    val NOTES: Uri = Uri.parse("content://$AUTHORITY/notes")
    private const val NOTES_ALL = 1
    private const val NOTE = 2
    private const val ATTACHMENT = 3
    private const val STREAM = 4

    /** What the stream URI writes, a chunk at a time, while the reader reads. */
    val STREAMED = (0 until 5).joinToString("") { "chunk $it\n" }
    private val matcher =
      UriMatcher(UriMatcher.NO_MATCH).apply {
        addURI(AUTHORITY, "notes", NOTES_ALL)
        addURI(AUTHORITY, "notes/#", NOTE)
        addURI(AUTHORITY, "notes/#/attachment", ATTACHMENT)
        addURI(AUTHORITY, "stream", STREAM)
      }
  }
}
