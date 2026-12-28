# The app data plugin

What an app keeps, and what its content providers answer, for the bridge's own `db`, `prefs`, `datastore`, `content`
and `query` commands. It uses only what is offered to aglose/apksim for service plugins (`api=1`, and one control command
for a plugin), so it needs nothing of our fork.

`plugin app-data COMMAND` answers one line: JSON, `ok`, or `error: …`. apksim calls it on the app's main thread, where a
query could wait for good (a transaction of the app's may hold the database and need the main thread to end). So each
runs on a thread of its own, and one not done within 20 ms answers `{"later":ID}`: ask `plugin app-data later ID` until
the answer is another. Of the answers nobody asks for, the last 32 are kept.

In a word, `%20` is a space. apksim's log shows only the length of a command.

## `db [NAME [write] [limit=N] [args=B64] SQL | sql=B64]` (`Databases`)
Alone, all databases with their tables; with a name, that one; with SQL, its rows (200 unless `limit` says otherwise)
or `changes` and `lastInsertRowId`. `args` is Base64 of a JSON array.
- One that the app has open through `android.database.sqlite` is asked through the app's own object, so what is in its
  WAL and databases in memory (`:memory:`) are there. Another is opened from its file for the one statement.
- What may change something needs `write`. `BEGIN`, `ATTACH` and the like are refused, as is a change to a database
  with a `-wal` file that is not open: the app may have it open with an SQLite of its own (Room's bundled driver).

## `prefs [get NAME | set NAME KEY TYPE VALUE | remove NAME KEY | clear NAME]` (`Preferences`)
SharedPreferences through the app's own, so its listeners hear of a change, on the main thread. TYPE is `boolean`,
`int`, `long`, `float`, `string` or `set` (a JSON array of strings).

## `datastore [NAME]` (`Preferences`)
Preferences DataStores in `files/datastore`, from their files. They are only read: a DataStore keeps a copy in memory
and has no way to be told.

## `content query | insert | update | delete URI [columns=A:B] [where=W] [args=B64] [sort=S] [limit=N] [values=B64]` (`Providers`)
A content provider, asked as the app itself, so one that is not exported answers too. A URI that no provider answers is
an error.

## What was checked
`check.sh` drives [`samples/inspected`](../../../samples/inspected), with data written before it starts.
