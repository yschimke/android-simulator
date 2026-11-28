package com.example.vault

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

private fun Activity.column(background: Int, vararg views: android.view.View) =
  setContentView(
    LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER
      setBackgroundColor(background)
      views.forEach(::addView)
    },
  )

private fun Activity.label(text: String) =
  TextView(this).apply {
    this.text = text
    textSize = 20f
    setTextColor(Color.WHITE)
    gravity = Gravity.CENTER
  }

class VaultActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    column(Color.rgb(90, 40, 120), label("Vault"))
  }
}

/** Asks the person which secret to share; the result's data is a read grant to it. */
class PickSecretActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val who = callingPackage
    column(
      Color.rgb(120, 40, 60),
      label("Share a secret with $who?"),
      Button(this).apply {
        text = "Share secret"
        isAllCaps = false
        setOnClickListener {
          setResult(
            RESULT_OK,
            Intent()
              .setData(SecretsProvider.uri(intent.getStringExtra("name") ?: "door"))
              .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
              .putExtra("caller", who),
          )
          finish()
        }
      },
      Button(this).apply {
        text = "Keep it"
        isAllCaps = false
        setOnClickListener {
          setResult(RESULT_CANCELED)
          finish()
        }
      },
    )
  }
}

/** Answers at once: the extras it was sent, their sum and who called. */
class EchoActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val extras = intent.extras ?: Bundle()
    setResult(
      RESULT_OK,
      Intent()
        .putExtras(extras)
        .putExtra("sum", extras.getInt("a") + extras.getInt("b"))
        .putExtra("caller", callingPackage)
        .putExtra("callingActivity", callingActivity?.flattenToShortString())
        .putExtra("action", intent.action),
    )
    finish()
  }
}

class PrivateActivity : Activity()
