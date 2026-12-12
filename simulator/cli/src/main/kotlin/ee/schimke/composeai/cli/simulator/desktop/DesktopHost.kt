package ee.schimke.composeai.cli.simulator.desktop

import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/**
 * What the desktop shell does on the host for the app: the host's browser and mail client, its file
 * dialogs, its clipboard, and asking the person at the window. Behind an interface so the broker
 * ([DesktopBroker]) is tested without a display.
 */
internal interface DesktopHost {
  /** Opens [uri] (http, https) in the host's browser; false when the host cannot. */
  fun browse(uri: URI): Boolean

  /** Opens [uri] (mailto) in the host's mail client; false when the host cannot. */
  fun mail(uri: URI): Boolean

  /** The files the person picked in an open dialog, or empty when they cancelled. */
  fun chooseFiles(title: String, multiple: Boolean): List<File>

  /** Where the person chose to save [suggestedName], or null when they cancelled. */
  fun chooseSaveFile(title: String, suggestedName: String): File?

  fun clipboardText(): String?

  fun setClipboardText(text: String)

  /** Asks the person a yes/no [question]; true for yes. */
  fun confirm(title: String, question: String): Boolean

  /**
   * Asks the person to choose between [yes] and [no], [lines] the question (plain text, one label
   * each: never markup, since an app's strings are in them); true for [yes].
   */
  fun choose(title: String, lines: List<String>, yes: String, no: String): Boolean =
    confirm(title, lines.joinToString(" "))

  /** A short message for the window's status line. */
  fun notice(message: String)
}

/** [DesktopHost] on AWT and Swing, owned by [owner] (the shell's window) for its dialogs. */
internal class AwtDesktopHost(
  private val owner: () -> Frame?,
  private val onNotice: (String) -> Unit,
) : DesktopHost {

  override fun browse(uri: URI): Boolean =
    desktop(Desktop.Action.BROWSE)?.let {
      it.browse(uri)
      true
    } ?: open(uri)

  override fun mail(uri: URI): Boolean =
    desktop(Desktop.Action.MAIL)?.let {
      it.mail(uri)
      true
    } ?: open(uri)

  override fun chooseFiles(title: String, multiple: Boolean): List<File> = onEdt {
    if (useNativeDialogs()) {
      val dialog = FileDialog(owner(), title, FileDialog.LOAD)
      dialog.isMultipleMode = multiple
      dialog.isVisible = true
      dialog.files.toList()
    } else {
      val chooser =
        JFileChooser().apply {
          dialogTitle = title
          isMultiSelectionEnabled = multiple
        }
      if (chooser.showOpenDialog(owner()) != JFileChooser.APPROVE_OPTION) emptyList()
      else if (multiple) chooser.selectedFiles.toList() else listOfNotNull(chooser.selectedFile)
    }
  }

  override fun chooseSaveFile(title: String, suggestedName: String): File? = onEdt {
    if (useNativeDialogs()) {
      val dialog = FileDialog(owner(), title, FileDialog.SAVE)
      dialog.file = suggestedName
      dialog.isVisible = true
      dialog.files.firstOrNull()
    } else {
      val chooser =
        JFileChooser().apply {
          dialogTitle = title
          selectedFile = File(suggestedName)
        }
      if (chooser.showSaveDialog(owner()) == JFileChooser.APPROVE_OPTION) chooser.selectedFile
      else null
    }
  }

  override fun clipboardText(): String? = runCatching {
    val clipboard = Toolkit.getDefaultToolkit().systemClipboard
    if (clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
      clipboard.getData(DataFlavor.stringFlavor) as String
    } else null
  }
    .getOrNull()

  override fun setClipboardText(text: String) {
    runCatching {
      Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    }
  }

  override fun confirm(title: String, question: String): Boolean = onEdt {
    JOptionPane.showConfirmDialog(owner(), question, title, JOptionPane.OK_CANCEL_OPTION) ==
      JOptionPane.OK_OPTION
  }

  override fun choose(title: String, lines: List<String>, yes: String, no: String): Boolean =
    onEdt {
      // A JLabel renders `<html>` as markup (remote images included), and decides so when its text
      // is set: each label is made empty, has that turned off, and only then gets its line.
      val labels =
        lines
          .map { line ->
            javax.swing.JLabel().apply {
              putClientProperty("html.disable", true)
              text = line
            }
          }
          .toTypedArray()
      JOptionPane.showOptionDialog(
        owner(),
        labels,
        title,
        JOptionPane.YES_NO_OPTION,
        JOptionPane.QUESTION_MESSAGE,
        null,
        arrayOf(yes, no),
        no,
      ) == 0
    }

  override fun notice(message: String) = onNotice(message)

  private fun desktop(action: Desktop.Action): Desktop? =
    if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(action)) {
      Desktop.getDesktop()
    } else null

  /** The platform's opener (`xdg-open`, `open`), when AWT's Desktop has no such action. */
  private fun open(uri: URI): Boolean {
    val os = System.getProperty("os.name") ?: ""
    val command =
      when {
        os.startsWith("Mac") -> listOf("open", uri.toString())
        os.startsWith("Windows") -> listOf("rundll32", "url.dll,FileProtocolHandler", "$uri")
        else -> listOf("xdg-open", uri.toString())
      }
    return runCatching {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0
      }
      .getOrDefault(false)
  }

  /** macOS's and Windows' own dialogs; Swing's on Linux, where AWT's is a dated Motif one. */
  private fun useNativeDialogs(): Boolean {
    val os = System.getProperty("os.name") ?: ""
    return os.startsWith("Mac") || os.startsWith("Windows")
  }

  private fun <T> onEdt(body: () -> T): T {
    if (SwingUtilities.isEventDispatchThread()) return body()
    var result: Result<T>? = null
    SwingUtilities.invokeAndWait { result = runCatching(body) }
    return result!!.getOrThrow()
  }
}
