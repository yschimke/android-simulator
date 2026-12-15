package ee.schimke.composeai.samples.fuzztarget

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.GridLayout
import android.widget.TextView

/**
 * Four columns by six rows of buttons. Most only count taps. The others fail on purpose, so a
 * fuzzer has something to find:
 * - `CRASH` (row 1, column 2) throws on the main thread;
 * - `BG` (row 2, column 3) throws on a background thread 100 ms later;
 * - `ANR` (row 4, column 1) blocks the main thread for a minute;
 * - `B7`, `B14`, `B21` tapped in that order, with no other button between them, throw [DeepCrash]:
 *   the failure that takes thousands of random taps to reach.
 *
 * The launch intent's `only` extra (`--es only deep`, or `crash,bg`) leaves only the named failures
 * armed, so a run can go after one of them.
 */
class MainActivity : Activity() {
  private var taps = 0
  private var deepStep = 0
  private var armedDeep = true
  private lateinit var status: TextView

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val armed =
      intent.getStringExtra("only")?.split(',')?.toSet() ?: setOf("crash", "bg", "anr", "deep")
    val grid = GridLayout(this).apply { columnCount = COLUMNS }
    status = TextView(this).apply { text = "taps 0" }
    grid.addView(
      status,
      GridLayout.LayoutParams(
        GridLayout.spec(GridLayout.UNDEFINED),
        GridLayout.spec(0, COLUMNS, GridLayout.FILL),
      ),
    )
    for (index in 0 until COLUMNS * ROWS) {
      val special = SPECIAL[index]
      val button =
        Button(this).apply {
          text = special?.uppercase() ?: "B$index"
          setOnClickListener { onTap(index, special?.takeIf { it in armed }) }
        }
      grid.addView(
        button,
        GridLayout.LayoutParams(
          GridLayout.spec(GridLayout.UNDEFINED, 1f),
          GridLayout.spec(GridLayout.UNDEFINED, 1f),
        ),
      )
    }
    armedDeep = "deep" in armed
    setContentView(grid)
  }

  private fun onTap(index: Int, special: String?) {
    taps++
    status.text = "taps $taps, last B$index"
    deepStep = if (index == DEEP[deepStep]) deepStep + 1 else if (index == DEEP[0]) 1 else 0
    if (deepStep == DEEP.size) {
      deepStep = 0
      if (armedDeep) throw DeepCrash("B7, B14, B21 after $taps taps")
    }
    when (special) {
      "crash" -> throw IllegalStateException("the CRASH button, after $taps taps")
      "bg" ->
        Thread(
            {
              Thread.sleep(100)
              throw IllegalArgumentException("the BG button's thread, after $taps taps")
            },
          )
          .start()
      "anr" -> {
        Log.w("FuzzTarget", "blocking the main thread")
        Thread.sleep(60_000)
      }
    }
  }

  class DeepCrash(message: String) : RuntimeException(message)

  private companion object {
    const val COLUMNS = 4
    const val ROWS = 6
    val SPECIAL = mapOf(1 to "crash", 6 to "bg", 12 to "anr")
    val DEEP = intArrayOf(7, 14, 21)
  }
}
