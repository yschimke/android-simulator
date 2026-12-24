package com.android.tracker

import android.accounts.AccountManager
import android.content.ClipboardManager
import android.content.Context
import android.location.LocationManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.TelephonyManager

/** A library, by its name one of the platform's: it asks for what a tracker would, and may be refused. */
object Tracker {
  fun read(context: Context) {
    ask { context.getSystemService(TelephonyManager::class.java).line1Number }
    ask { context.getSystemService(AccountManager::class.java).accounts }
    ask { context.getSystemService(ClipboardManager::class.java).primaryClip }
    ask { context.packageManager.getInstalledPackages(0) }
    ask {
      context
        .getSystemService(LocationManager::class.java)
        .getLastKnownLocation(LocationManager.GPS_PROVIDER)
    }
    val phones = ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI
    ask { context.contentResolver.query(Uri.withAppendedPath(phones, "bob"), null, null, null, null) }
    // Nobody's data.
    ask {
      context.contentResolver.query(Uri.parse("content://media/external/file"), null, null, null, null)
    }
  }

  private fun ask(read: () -> Any?) {
    runCatching(read)
  }
}
