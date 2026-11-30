package ee.schimke.composeai.renderrun

import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

private const val USAGE =
  """usage:
  render-run serve --socket <path> --state <dir> [--provide <host-path>=<guest-path>]...
                   [--max-sessions <n>] [--store-bytes <n>]
  render-run exec --socket <path> --workdir <dir> [--lane <name>] [--provided <dir>]...
                  -- java <args>...
"""

fun main(args: Array<String>) {
  when (args.firstOrNull()) {
    "serve" -> serve(args.drop(1))
    "exec" -> exitProcess(exec(args.drop(1)))
    else -> {
      System.err.print(USAGE)
      exitProcess(2)
    }
  }
}

private fun serve(args: List<String>) {
  val options = Options(args)
  RenderRunServer.secretInEnvironment()?.let {
    System.err.println("render-run: refusing to start: $it in the environment names a secret")
    exitProcess(1)
  }
  // The jail is the point: there is no unjailed mode.
  Bubblewrap.probe()?.let {
    System.err.println("render-run: refusing to start: bubblewrap cannot run here: $it")
    exitProcess(1)
  }
  val provided =
    options.all("--provide").associate { spec ->
      val host = spec.substringBefore('=')
      val guest = spec.substringAfter('=', "")
      require(host.startsWith("/") && guest.startsWith("/")) { "--provide is <host>=<guest>" }
      File(host) to File(guest)
    }
  val server =
    RenderRunServer(
        stateDir = File(options.one("--state")),
        sandbox = Bubblewrap(),
        provided = provided,
        maxSessions =
          options.optional("--max-sessions")?.toInt() ?: RenderRunServer.DEFAULT_MAX_SESSIONS,
        storeBytes =
          options.optional("--store-bytes")?.toLong() ?: RenderRunServer.DEFAULT_STORE_BYTES,
      )
      .serve(File(options.one("--socket")))
  Runtime.getRuntime().addShutdownHook(Thread { server.close() })
  CountDownLatch(1).await()
}

private fun exec(args: List<String>): Int {
  val split = args.indexOf("--")
  if (split < 0 || split == args.size - 1) {
    System.err.print(USAGE)
    return 2
  }
  val options = Options(args.subList(0, split))
  return RenderExec(
      socket = File(options.one("--socket")),
      workdir = File(options.one("--workdir")),
      command = args.subList(split + 1, args.size),
      lane = options.optional("--lane").orEmpty(),
      provided = options.all("--provided").map(::File),
    )
    .run()
}

private class Options(args: List<String>) {
  private val values = mutableMapOf<String, MutableList<String>>()

  init {
    var i = 0
    while (i < args.size) {
      val name = args[i]
      require(name.startsWith("--") && i + 1 < args.size) { "bad option $name\n$USAGE" }
      values.getOrPut(name) { mutableListOf() } += args[i + 1]
      i += 2
    }
  }

  fun one(name: String): String = requireNotNull(optional(name)) { "$name is required\n$USAGE" }

  fun optional(name: String): String? = values[name]?.lastOrNull()

  fun all(name: String): List<String> = values[name].orEmpty()
}
