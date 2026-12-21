mod hub;
mod json;

use hub::{
    Hub, HubConfig, DEFAULT_HELLO_DEADLINE_MS, DEFAULT_MAX_CONNECTIONS, DEFAULT_MAX_HELD_BYTES,
};
use std::io::{self, BufRead, Write};
use std::path::PathBuf;
use std::process::ExitCode;
use std::time::Duration;

fn usage() {
    eprintln!(
        "sim-datalayer-broker: standalone sim-transport/1 broker\n\
         \n\
         USAGE:\n\
         \tsim-datalayer-broker [OPTIONS]\n\
         \n\
         OPTIONS:\n\
         \t--tcp <ADDR>               Bind a TCP listener (repeatable, e.g. 127.0.0.1:0)\n\
         \t--unix <PATH>              Bind a Unix domain socket listener (repeatable)\n\
         \t--stdin-commands           Read `listen <unix-path>` / `quit` commands from stdin\n\
         \t--max-connections <N>      Max concurrent peers (default: {DEFAULT_MAX_CONNECTIONS})\n\
         \t--hello-deadline-ms <MS>   Hello/hold deadline in ms (default: {DEFAULT_HELLO_DEADLINE_MS})\n\
         \t--max-held-bytes <BYTES>   Max buffered bytes for unjoined nodes (default: {DEFAULT_MAX_HELD_BYTES})\n\
         \t--wire-log <DIR>           Record frames as JSONL in DIR (or set SIM_WIRE_LOG)\n\
         \t--verbose                  Log frame summaries and lifecycle events to stderr\n\
         \t-h, --help                 Show this help\n\
         \n\
         If no --tcp, --unix, or --stdin-commands is given, binds 127.0.0.1:0.\n\
         Prints `ready ...` to stdout once listeners are bound, and exits cleanly on stdin EOF."
    );
}

fn next_arg(args: &mut impl Iterator<Item = String>, flag: &str) -> Result<String, String> {
    args.next()
        .ok_or_else(|| format!("{flag} requires a value"))
}

fn run() -> Result<(), String> {
    let mut tcp_addrs: Vec<String> = Vec::new();
    let mut unix_paths: Vec<PathBuf> = Vec::new();
    let mut stdin_commands = false;
    let mut config = HubConfig::default();

    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "-h" | "--help" => {
                usage();
                return Ok(());
            }
            "--tcp" => tcp_addrs.push(next_arg(&mut args, "--tcp")?),
            "--unix" => unix_paths.push(PathBuf::from(next_arg(&mut args, "--unix")?)),
            "--stdin-commands" => stdin_commands = true,
            "--max-connections" => {
                let raw = next_arg(&mut args, "--max-connections")?;
                config.max_connections = raw
                    .parse()
                    .map_err(|_| format!("invalid --max-connections: {raw}"))?;
            }
            "--hello-deadline-ms" => {
                let raw = next_arg(&mut args, "--hello-deadline-ms")?;
                let ms: u64 = raw
                    .parse()
                    .map_err(|_| format!("invalid --hello-deadline-ms: {raw}"))?;
                config.hello_deadline = Duration::from_millis(ms);
            }
            "--max-held-bytes" => {
                let raw = next_arg(&mut args, "--max-held-bytes")?;
                config.max_held_bytes = raw
                    .parse()
                    .map_err(|_| format!("invalid --max-held-bytes: {raw}"))?;
            }
            "--wire-log" => {
                config.wire_log_dir = Some(PathBuf::from(next_arg(&mut args, "--wire-log")?));
            }
            "--verbose" => config.verbose = true,
            other => return Err(format!("unknown argument: {other}")),
        }
    }

    if tcp_addrs.is_empty() && unix_paths.is_empty() && !stdin_commands {
        tcp_addrs.push("127.0.0.1:0".to_string());
    }

    let hub = Hub::new(config).map_err(|e| format!("failed to initialize broker: {e}"))?;
    let mut ready_parts: Vec<String> = Vec::new();

    for addr in &tcp_addrs {
        let bound = hub
            .listen_tcp(addr)
            .map_err(|e| format!("failed to bind tcp {addr}: {e}"))?;
        ready_parts.push(format!("tcp={bound}"));
    }

    #[cfg(unix)]
    for path in &unix_paths {
        let bound = hub
            .listen_unix(path)
            .map_err(|e| format!("failed to bind unix {}: {e}", path.display()))?;
        ready_parts.push(format!("unix={}", bound.display()));
    }
    #[cfg(not(unix))]
    if !unix_paths.is_empty() {
        return Err("--unix is only supported on Unix platforms".to_string());
    }

    let stdout = io::stdout();
    {
        let mut out = stdout.lock();
        if ready_parts.is_empty() {
            let _ = writeln!(out, "ready");
        } else {
            let _ = writeln!(out, "ready {}", ready_parts.join(" "));
        }
        let _ = out.flush();
    }

    let stdin = io::stdin();
    for line in stdin.lock().lines() {
        let line = match line {
            Ok(l) => l,
            Err(_) => break,
        };
        if !stdin_commands {
            continue;
        }
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if trimmed == "quit" {
            break;
        }
        if let Some(path_str) = trimmed.strip_prefix("listen ") {
            #[cfg(unix)]
            {
                let mut out = stdout.lock();
                match hub.listen_unix(std::path::Path::new(path_str.trim())) {
                    Ok(bound) => {
                        let _ = writeln!(out, "listening {}", bound.display());
                    }
                    Err(e) => {
                        let _ = writeln!(out, "error {e}");
                    }
                }
                let _ = out.flush();
            }
            #[cfg(not(unix))]
            {
                let _ = path_str;
                let mut out = stdout.lock();
                let _ = writeln!(out, "error unix sockets are not supported on this platform");
                let _ = out.flush();
            }
        } else {
            let mut out = stdout.lock();
            let _ = writeln!(out, "error unknown command: {trimmed}");
            let _ = out.flush();
        }
    }

    hub.close();
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(msg) => {
            eprintln!("error: {msg}");
            ExitCode::FAILURE
        }
    }
}
