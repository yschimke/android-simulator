package ee.schimke.composeai.cli.simulator.desktop

import java.util.concurrent.TimeUnit

/**
 * Whether the host's screen is locked, which sends the desk clock to ambient whatever the pointer
 * does. Each platform's answer, where there is a cheap one:
 * - **Linux (systemd-logind):** the session's `LockedHint`, which GNOME, KDE and most lockers set
 *   (`loginctl show-session`).
 * - **Windows:** `LogonUI.exe` runs while the lock screen is up.
 * - **macOS:** no public answer without native code (`CGSessionCopyCurrentDictionary`); null, so
 *   only the pointer counts. A locked Mac has nobody's pointer over the face either.
 */
internal fun interface HostIdle {
  /** True when locked, false when not, null when this host cannot tell. */
  fun locked(): Boolean?

  companion object {
    const val POLL_MS = 10_000L

    fun forThisHost(): HostIdle =
      when (DesktopOs.of()) {
        DesktopOs.LINUX -> HostIdle { linuxLocked() }
        DesktopOs.WINDOWS -> HostIdle { windowsLocked() }
        DesktopOs.MAC -> HostIdle { null }
      }

    /** `LockedHint` of this process's logind session ([sessionId], else `auto`). */
    fun linuxLocked(sessionId: String? = System.getenv("XDG_SESSION_ID")): Boolean? = runCatching {
      val process =
        ProcessBuilder(
            "loginctl",
            "show-session",
            sessionId?.takeIf { it.isNotBlank() } ?: "auto",
            "-p",
            "LockedHint",
            "--value",
          )
          .redirectErrorStream(true)
          .start()
      if (!process.waitFor(2, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return null
      }
      parseLockedHint(process.inputStream.bufferedReader().readText(), process.exitValue())
    }
      .getOrNull()

    internal fun parseLockedHint(output: String, exit: Int): Boolean? =
      if (exit != 0) null
      else
        when (output.trim()) {
          "yes" -> true
          "no" -> false
          else -> null
        }

    fun windowsLocked(): Boolean =
      ProcessHandle.allProcesses().anyMatch { p ->
        p.info().command().map { it.endsWith("LogonUI.exe", ignoreCase = true) }.orElse(false)
      }
  }
}
