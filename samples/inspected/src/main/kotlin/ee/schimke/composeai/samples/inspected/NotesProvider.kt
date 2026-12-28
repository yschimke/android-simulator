package ee.schimke.composeai.samples.inspected

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri

/**
 * A list of notes in memory, for `content`. It is not exported, so only the app itself reaches it.
 */
class NotesProvider : ContentProvider() {
  private val notes = sortedMapOf(1L to "first note")

  override fun onCreate() = true

  override fun query(
    uri: Uri,
    projection: Array<String>?,
    selection: String?,
    selectionArgs: Array<String>?,
    sortOrder: String?,
  ): Cursor {
    val columns = projection ?: arrayOf("_id", "text", "weight")
    val ids = if (sortOrder == "_id DESC") notes.keys.reversed() else notes.keys.toList()
    return MatrixCursor(columns).apply {
      for (id in ids) {
        val row = mapOf("_id" to id, "text" to notes[id], "weight" to id / 2.0)
        addRow(columns.map { row[it] })
      }
    }
  }

  override fun insert(uri: Uri, values: ContentValues?): Uri {
    val id = (notes.keys.maxOrNull() ?: 0) + 1
    notes[id] = values?.getAsString("text").orEmpty()
    return ContentUris.withAppendedId(uri, id)
  }

  override fun update(
    uri: Uri,
    values: ContentValues?,
    selection: String?,
    selectionArgs: Array<String>?,
  ): Int {
    val id = ContentUris.parseId(uri)
    // `_id = ?`, with the same id: what was asked arrives whole.
    if (selection != null && selectionArgs?.singleOrNull() != "$id") return 0
    return if (notes.replace(id, values?.getAsString("text").orEmpty()) == null) 0 else 1
  }

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int =
    if (notes.remove(ContentUris.parseId(uri)) == null) 0 else 1

  override fun getType(uri: Uri): String = "vnd.android.cursor.dir/vnd.inspected.note"
}
