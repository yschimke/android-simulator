package com.example.vault

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import java.io.File
import java.io.FileNotFoundException

/**
 * The vault's secrets, not exported: `content://com.example.vault.secrets/secret/<name>`. Another
 * app reads one only through a grant, as [PickSecretActivity] hands back.
 */
class SecretsProvider : ContentProvider() {
  override fun onCreate() = true

  private fun file(uri: Uri): File {
    val name = uri.lastPathSegment ?: throw FileNotFoundException("$uri")
    val file = File(context!!.filesDir, "secrets/$name")
    if (!file.exists()) {
      file.parentFile!!.mkdirs()
      file.writeText("the secret of $name")
    }
    return file
  }

  override fun query(
    uri: Uri,
    projection: Array<out String>?,
    selection: String?,
    selectionArgs: Array<out String>?,
    sortOrder: String?,
  ): Cursor {
    val file = file(uri)
    return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
      addRow(arrayOf<Any>(file.name, file.length()))
    }
  }

  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    Log.i(NotesProvider.TAG, "secret $uri opened by $callingPackage")
    return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(mode))
  }

  override fun getType(uri: Uri) = "text/plain"

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0

  override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0

  companion object {
    fun uri(name: String): Uri = Uri.parse("content://com.example.vault.secrets/secret/$name")
  }
}
