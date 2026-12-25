package ee.schimke.composeai.cli.simulator

/** The windows that a device with a desktop (Waydroid, a tablet) shows apps in. */
internal object AdbWindows {
  /** An app's task in a window of its own, and that window's top left corner. */
  data class Task(val id: Int, val left: Int, val top: Int)

  private val MODE = Regex("""mWindowingMode=(\w+)""")
  private val TASK = Regex("""taskId=(\d+): ([^/\s]+)/\S* bounds=\[(-?\d+),(-?\d+)]""")

  /**
   * `am stack list`'s tasks of [packageName] that are in a window: each stack says its mode first.
   */
  fun freeform(stacks: String, packageName: String): List<Task> {
    var mode: String? = null
    return stacks.lines().mapNotNull { line ->
      MODE.find(line)?.let { mode = it.groupValues[1] }
      val task = TASK.find(line)?.destructured ?: return@mapNotNull null
      val (id, owner, left, top) = task
      if (mode == "freeform" && owner == packageName) Task(id.toInt(), left.toInt(), top.toInt())
      else null
    }
  }
}
