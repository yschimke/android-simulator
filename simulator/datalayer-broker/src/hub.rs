//! `sim-transport/1` broker implementation (`docs/schema/sim-transport.schema.json`).
//!
//! Mirrors `DataLayerHub` in `simulator/launch`: length-prefixed UTF-8 JSON frames
//! (`int32` big-endian length + payload), routed by `to` or broadcast, with `hello`/`bye`
//! lifecycle, bounded frame holding for not-yet-joined nodes, and multi-listener
//! (TCP + multiple Unix domain sockets) support.

use crate::json::{encode_bye, parse_frame_meta, FrameMeta};
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Write};
use std::net::{Shutdown, SocketAddr, TcpListener, TcpStream};
#[cfg(unix)]
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

pub const DEFAULT_MAX_FRAME_BYTES: usize = 64 * 1024 * 1024;
pub const DEFAULT_MAX_CONNECTIONS: usize = 64;
pub const DEFAULT_HELLO_DEADLINE_MS: u64 = 30_000;
pub const DEFAULT_MAX_HELD_BYTES: usize = 4 * 1024 * 1024;
const READ_CHUNK: usize = 64 * 1024;

#[derive(Debug, Clone)]
pub struct HubConfig {
    pub max_frame_bytes: usize,
    pub max_connections: usize,
    pub hello_deadline: Duration,
    pub max_held_bytes: usize,
    pub verbose: bool,
    pub wire_log_dir: Option<PathBuf>,
}

impl Default for HubConfig {
    fn default() -> Self {
        Self {
            max_frame_bytes: DEFAULT_MAX_FRAME_BYTES,
            max_connections: DEFAULT_MAX_CONNECTIONS,
            hello_deadline: Duration::from_millis(DEFAULT_HELLO_DEADLINE_MS),
            max_held_bytes: DEFAULT_MAX_HELD_BYTES,
            verbose: false,
            wire_log_dir: std::env::var_os("SIM_WIRE_LOG")
                .filter(|v| !v.is_empty())
                .map(PathBuf::from),
        }
    }
}

struct WireLog {
    out: Mutex<BufWriter<File>>,
}

impl WireLog {
    fn open(dir: &Path) -> io::Result<Self> {
        static NEXT: AtomicU64 = AtomicU64::new(1);
        fs::create_dir_all(dir)?;
        let n = NEXT.fetch_add(1, Ordering::Relaxed);
        let name = format!("hub-rs-{}-{n}.jsonl", std::process::id());
        let file = File::create(dir.join(name))?;
        Ok(Self {
            out: Mutex::new(BufWriter::new(file)),
        })
    }

    fn write_frame(&self, bytes: &[u8]) {
        if let Ok(mut w) = self.out.lock() {
            let _ = w.write_all(bytes);
            let _ = w.write_all(b"\n");
            let _ = w.flush();
        }
    }
}

struct Connection {
    id: u64,
    writer: Mutex<BufWriter<Box<dyn Write + Send>>>,
    shutdown_fn: Box<dyn Fn() + Send + Sync>,
    identity: Mutex<Option<(String, Option<String>)>>,
}

impl Connection {
    fn node(&self) -> Option<String> {
        self.identity
            .lock()
            .ok()
            .and_then(|g| g.as_ref().map(|(n, _)| n.clone()))
    }

    fn has_node(&self, target: &str) -> bool {
        self.identity
            .lock()
            .ok()
            .and_then(|g| g.as_ref().map(|(n, _)| n == target))
            .unwrap_or(false)
    }

    fn send(&self, bytes: &[u8]) {
        let len = match i32::try_from(bytes.len()) {
            Ok(l) => l,
            Err(_) => return,
        };
        if let Ok(mut w) = self.writer.lock() {
            if w.write_all(&len.to_be_bytes()).is_ok() && w.write_all(bytes).is_ok() {
                let _ = w.flush();
            }
        }
    }

    fn close(&self) {
        (self.shutdown_fn)();
    }
}

struct HeldQueue {
    generation: u64,
    frames: Vec<(u64, Vec<u8>)>,
    draining: bool,
}

#[derive(Default)]
struct HeldState {
    next_gen: u64,
    queues: HashMap<String, HeldQueue>,
    held_bytes: usize,
}

struct State {
    config: HubConfig,
    closed: AtomicBool,
    next_conn_id: AtomicU64,
    connections: Mutex<Vec<Arc<Connection>>>,
    held: Mutex<HeldState>,
    unix_paths: Mutex<Vec<PathBuf>>,
    wire_log: Option<WireLog>,
}

pub struct Hub {
    state: Arc<State>,
}

impl Hub {
    pub fn new(config: HubConfig) -> io::Result<Self> {
        let wire_log = match &config.wire_log_dir {
            Some(dir) => Some(WireLog::open(dir)?),
            None => None,
        };
        Ok(Self {
            state: Arc::new(State {
                config,
                closed: AtomicBool::new(false),
                next_conn_id: AtomicU64::new(1),
                connections: Mutex::new(Vec::new()),
                held: Mutex::new(HeldState::default()),
                unix_paths: Mutex::new(Vec::new()),
                wire_log,
            }),
        })
    }

    /// Number of currently connected peers.
    #[cfg(test)]
    pub fn connected(&self) -> usize {
        self.state.connections.lock().map(|c| c.len()).unwrap_or(0)
    }

    /// Binds a TCP listener (e.g. `127.0.0.1:0`) and spawns its accept loop.
    pub fn listen_tcp(&self, addr: &str) -> io::Result<SocketAddr> {
        let listener = TcpListener::bind(addr)?;
        let local = listener.local_addr()?;
        let state = Arc::clone(&self.state);
        thread::Builder::new()
            .name("broker-tcp".into())
            .spawn(move || {
                for incoming in listener.incoming() {
                    if state.closed.load(Ordering::Relaxed) {
                        break;
                    }
                    let stream = match incoming {
                        Ok(s) => s,
                        Err(_) => break,
                    };
                    let _ = stream.set_nodelay(true);
                    accept_tcp(Arc::clone(&state), stream);
                }
            })?;
        Ok(local)
    }

    /// Binds a Unix domain socket listener at `path` and spawns its accept loop.
    /// Can be called multiple times to expose the same hub into multiple sandboxed jails.
    #[cfg(unix)]
    pub fn listen_unix(&self, path: &Path) -> io::Result<PathBuf> {
        let abs = if path.is_absolute() {
            path.to_path_buf()
        } else {
            std::env::current_dir()?.join(path)
        };
        if let Some(parent) = abs.parent() {
            fs::create_dir_all(parent)?;
        }
        let _ = fs::remove_file(&abs);
        let listener = UnixListener::bind(&abs)?;
        if let Ok(mut paths) = self.state.unix_paths.lock() {
            paths.push(abs.clone());
        }
        let state = Arc::clone(&self.state);
        thread::Builder::new()
            .name("broker-unix".into())
            .spawn(move || {
                for incoming in listener.incoming() {
                    if state.closed.load(Ordering::Relaxed) {
                        break;
                    }
                    let stream = match incoming {
                        Ok(s) => s,
                        Err(_) => break,
                    };
                    accept_unix(Arc::clone(&state), stream);
                }
            })?;
        Ok(abs)
    }

    /// Closes all active connections and removes all bound Unix socket files.
    pub fn close(&self) {
        if self.state.closed.swap(true, Ordering::SeqCst) {
            return;
        }
        if let Ok(conns) = self.state.connections.lock() {
            for c in conns.iter() {
                c.close();
            }
        }
        if let Ok(mut paths) = self.state.unix_paths.lock() {
            for p in paths.drain(..) {
                let _ = fs::remove_file(&p);
            }
        }
    }
}

impl Drop for Hub {
    fn drop(&mut self) {
        self.close();
    }
}

fn accept_tcp(state: Arc<State>, stream: TcpStream) {
    let reader = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let closer = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let shutdown_fn = Box::new(move || {
        let _ = closer.shutdown(Shutdown::Both);
    });
    accepted(state, Box::new(reader), Box::new(stream), shutdown_fn);
}

#[cfg(unix)]
fn accept_unix(state: Arc<State>, stream: UnixStream) {
    let reader = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let closer = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let shutdown_fn = Box::new(move || {
        let _ = closer.shutdown(Shutdown::Both);
    });
    accepted(state, Box::new(reader), Box::new(stream), shutdown_fn);
}

fn accepted(
    state: Arc<State>,
    reader: Box<dyn Read + Send>,
    writer: Box<dyn Write + Send>,
    shutdown_fn: Box<dyn Fn() + Send + Sync>,
) {
    let id = state.next_conn_id.fetch_add(1, Ordering::Relaxed);
    let conn = Arc::new(Connection {
        id,
        writer: Mutex::new(BufWriter::new(writer)),
        shutdown_fn,
        identity: Mutex::new(None),
    });

    {
        let mut conns = state.connections.lock().unwrap();
        if conns.len() >= state.config.max_connections {
            if state.config.verbose {
                eprintln!(
                    "broker: refused a connection: {} connected",
                    state.config.max_connections
                );
            }
            conn.close();
            return;
        }
        conns.push(Arc::clone(&conn));
    }

    // Enforce hello deadline: close connections that never identify themselves.
    let deadline = state.config.hello_deadline;
    let weak_conn = Arc::downgrade(&conn);
    let _ = thread::Builder::new()
        .name("broker-hello-deadline".into())
        .spawn(move || {
            thread::sleep(deadline);
            if let Some(c) = weak_conn.upgrade() {
                if c.node().is_none() {
                    c.close();
                }
            }
        });

    let _ = thread::Builder::new()
        .name("broker-peer".into())
        .spawn(move || relay(state, conn, reader));
}

fn read_frame(
    reader: &mut BufReader<Box<dyn Read + Send>>,
    max_frame_bytes: usize,
) -> io::Result<Vec<u8>> {
    let mut len_buf = [0u8; 4];
    reader.read_exact(&mut len_buf)?;
    let len_i32 = i32::from_be_bytes(len_buf);
    if len_i32 < 0 || (len_i32 as usize) > max_frame_bytes {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("bad frame length {len_i32}"),
        ));
    }
    let length = len_i32 as usize;
    // Grow buffer in chunks as bytes arrive so announcing MAX_FRAME does not OOM upfront.
    let mut bytes = Vec::with_capacity(length.min(READ_CHUNK));
    let mut remaining = length;
    let mut chunk = [0u8; READ_CHUNK];
    while remaining > 0 {
        let want = remaining.min(READ_CHUNK);
        reader.read_exact(&mut chunk[..want])?;
        bytes.extend_from_slice(&chunk[..want]);
        remaining -= want;
    }
    Ok(bytes)
}

fn relay(state: Arc<State>, from: Arc<Connection>, reader: Box<dyn Read + Send>) {
    let mut reader = BufReader::new(reader);
    loop {
        let bytes = match read_frame(&mut reader, state.config.max_frame_bytes) {
            Ok(b) => b,
            Err(e) => {
                if state.config.verbose && e.kind() != io::ErrorKind::UnexpectedEof {
                    eprintln!("broker: connection {} ended: {e}", from.id);
                }
                break;
            }
        };

        let meta = parse_frame_meta(&bytes);
        let msg_type = meta.as_ref().and_then(|m| m.msg_type.as_deref());
        let to = meta.as_ref().and_then(|m| m.to.as_deref());

        let mut joined: Option<String> = None;
        if msg_type == Some("hello") && from.node().is_none() {
            if let Some(node_name) = meta.as_ref().and_then(|m| m.from.clone()) {
                let pkg = meta.as_ref().and_then(|m| m.package.clone());
                let mut held = state.held.lock().unwrap();
                *from.identity.lock().unwrap() = Some((node_name.clone(), pkg));
                if let Some(q) = held.queues.get_mut(&node_name) {
                    q.draining = true;
                }
                joined = Some(node_name);
            }
        }

        if state.config.verbose {
            log_summary(meta.as_ref(), bytes.len());
        }
        if let Some(ref wl) = state.wire_log {
            wl.write_frame(&bytes);
        }

        if hold(&state, &from, msg_type, to, &bytes) {
            continue;
        }
        route(&state, &from, to, &bytes);
        if let Some(node) = joined {
            drain(&state, &node, &from);
        }
    }

    // Disconnect cleanup.
    {
        let mut conns = state.connections.lock().unwrap();
        conns.retain(|c| c.id != from.id);
    }
    from.close();

    // Drop any still-held frames sent by this connection.
    {
        let mut held = state.held.lock().unwrap();
        let mut total_removed = 0usize;
        for q in held.queues.values_mut() {
            q.frames.retain(|(sender_id, b)| {
                if *sender_id == from.id {
                    total_removed += b.len();
                    false
                } else {
                    true
                }
            });
        }
        held.held_bytes = held.held_bytes.saturating_sub(total_removed);
    }

    // Broadcast `bye` if the connection had identified itself.
    let identity = from.identity.lock().unwrap().clone();
    if let Some((node, pkg)) = identity {
        let bye = encode_bye(&node, pkg.as_deref());
        if let Some(ref wl) = state.wire_log {
            wl.write_frame(&bye);
        }
        if state.config.verbose {
            eprintln!("broker: {node} left");
        }
        let targets: Vec<Arc<Connection>> = state.connections.lock().unwrap().clone();
        for peer in targets {
            peer.send(&bye);
        }
    }
}

fn route(state: &State, from: &Connection, to: Option<&str>, bytes: &[u8]) {
    let snapshot: Vec<Arc<Connection>> = state.connections.lock().unwrap().clone();
    let mut sent = false;
    for conn in snapshot {
        if conn.id == from.id {
            continue;
        }
        if let Some(target) = to {
            if !conn.has_node(target) {
                continue;
            }
        }
        conn.send(bytes);
        sent = true;
    }
    if !sent && to.is_some() && state.config.verbose {
        eprintln!(
            "broker: dropped a frame to {}: not connected",
            to.unwrap_or_default()
        );
    }
}

fn hold(
    state: &Arc<State>,
    from: &Connection,
    msg_type: Option<&str>,
    to: Option<&str>,
    bytes: &[u8],
) -> bool {
    let target = match to {
        Some(t) => t,
        None => return false,
    };

    let fresh_gen: Option<u64>;
    {
        // Lock ordering: always `connections` before `held` is avoided by snapshotting
        // joined status first? No: `relay` acquires `held` then `identity`, never `connections`.
        // Here we check `connections` first, then `held` — no lock inversion exists.
        let joined = state
            .connections
            .lock()
            .unwrap()
            .iter()
            .any(|c| c.has_node(target));

        let mut held = state.held.lock().unwrap();
        if joined && !held.queues.contains_key(target) {
            return false;
        }
        if !joined && msg_type == Some("reply") {
            if state.config.verbose {
                eprintln!("broker: dropped a reply to {target}: it left");
            }
            return true;
        }
        if held.held_bytes + bytes.len() > state.config.max_held_bytes {
            if state.config.verbose {
                eprintln!(
                    "broker: dropped a frame to {target}: {} bytes held",
                    state.config.max_held_bytes
                );
            }
            return true;
        }
        held.held_bytes += bytes.len();
        if let Some(q) = held.queues.get_mut(target) {
            q.frames.push((from.id, bytes.to_vec()));
            fresh_gen = None;
        } else {
            held.next_gen += 1;
            let gen = held.next_gen;
            held.queues.insert(
                target.to_string(),
                HeldQueue {
                    generation: gen,
                    frames: vec![(from.id, bytes.to_vec())],
                    draining: false,
                },
            );
            fresh_gen = Some(gen);
        }
    }

    if let Some(gen) = fresh_gen {
        let state_bg = Arc::clone(state);
        let target_owned = target.to_string();
        let deadline = state.config.hello_deadline;
        let _ = thread::Builder::new()
            .name("broker-held-deadline".into())
            .spawn(move || {
                let start = Instant::now();
                while start.elapsed() < deadline {
                    if state_bg.closed.load(Ordering::Relaxed) {
                        return;
                    }
                    let rem = deadline.saturating_sub(start.elapsed());
                    thread::sleep(rem.min(Duration::from_millis(50)));
                }
                let mut held = state_bg.held.lock().unwrap();
                let should_drop = held
                    .queues
                    .get(&target_owned)
                    .map(|q| q.generation == gen && !q.draining)
                    .unwrap_or(false);
                if should_drop {
                    if let Some(q) = held.queues.remove(&target_owned) {
                        let dropped_bytes: usize = q.frames.iter().map(|(_, b)| b.len()).sum();
                        held.held_bytes = held.held_bytes.saturating_sub(dropped_bytes);
                        if state_bg.config.verbose {
                            eprintln!(
                                "broker: dropped {} held frame(s) to {target_owned}",
                                q.frames.len()
                            );
                        }
                    }
                }
            });
    }

    true
}

fn drain(state: &State, node: &str, to: &Connection) {
    loop {
        let batch: Vec<Vec<u8>> = {
            let mut held = state.held.lock().unwrap();
            let q = match held.queues.get_mut(node) {
                Some(q) => q,
                None => return,
            };
            if q.frames.is_empty() {
                held.queues.remove(node);
                return;
            }
            let frames: Vec<Vec<u8>> = q.frames.drain(..).map(|(_, b)| b).collect();
            let bytes: usize = frames.iter().map(|b| b.len()).sum();
            held.held_bytes = held.held_bytes.saturating_sub(bytes);
            frames
        };
        for frame in batch {
            to.send(&frame);
        }
    }
}

fn log_summary(meta: Option<&FrameMeta>, len: usize) {
    match meta {
        None => eprintln!("broker: unreadable frame of {len} bytes"),
        Some(m) => {
            let mut line = String::new();
            line.push_str(m.msg_type.as_deref().unwrap_or("?"));
            line.push(' ');
            line.push_str(m.from.as_deref().unwrap_or("?"));
            if let Some(to) = m.to.as_deref() {
                line.push_str(" -> ");
                line.push_str(to);
            }
            if let Some(p) = m.path.as_deref().or(m.uri.as_deref()) {
                line.push(' ');
                line.push_str(p);
            }
            eprintln!("broker: {line} ({len} bytes)");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};

    fn send_frame(w: &mut impl Write, json: &str) {
        let bytes = json.as_bytes();
        w.write_all(&(bytes.len() as i32).to_be_bytes()).unwrap();
        w.write_all(bytes).unwrap();
        w.flush().unwrap();
    }

    fn read_frame_str(r: &mut impl Read) -> String {
        let mut len_buf = [0u8; 4];
        r.read_exact(&mut len_buf).unwrap();
        let len = i32::from_be_bytes(len_buf) as usize;
        let mut buf = vec![0u8; len];
        r.read_exact(&mut buf).unwrap();
        String::from_utf8(buf).unwrap()
    }

    fn read_past_hellos(r: &mut impl Read) -> String {
        loop {
            let s = read_frame_str(r);
            if !s.contains("\"type\":\"hello\"") {
                return s;
            }
        }
    }

    fn wait_connected(hub: &Hub, n: usize) {
        let deadline = Instant::now() + Duration::from_secs(5);
        while hub.connected() < n && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert_eq!(hub.connected(), n);
    }

    #[test]
    fn relays_hello_message_and_bye_over_tcp() {
        let hub = Hub::new(HubConfig::default()).unwrap();
        let addr = hub.listen_tcp("127.0.0.1:0").unwrap();

        let mut phone = TcpStream::connect(addr).unwrap();
        let mut watch = TcpStream::connect(addr).unwrap();
        phone
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        watch
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        wait_connected(&hub, 2);

        let hello_phone = r#"{"type":"hello","from":"phone-sim","package":"com.a"}"#;
        let hello_watch = r#"{"type":"hello","from":"watch-sim","package":"com.w"}"#;
        send_frame(&mut phone, hello_phone);
        assert_eq!(read_frame_str(&mut watch), hello_phone);
        send_frame(&mut watch, hello_watch);
        assert_eq!(read_frame_str(&mut phone), hello_watch);

        let msg = r#"{"type":"message","from":"phone-sim","to":"watch-sim","path":"/ping"}"#;
        send_frame(&mut phone, msg);
        assert_eq!(read_frame_str(&mut watch), msg);

        drop(phone);
        assert_eq!(
            read_frame_str(&mut watch),
            r#"{"type":"bye","from":"phone-sim","package":"com.a"}"#
        );
    }

    #[test]
    fn holds_frames_until_target_joins_and_never_holds_replies() {
        let hub = Hub::new(HubConfig::default()).unwrap();
        let addr = hub.listen_tcp("127.0.0.1:0").unwrap();

        let mut a = TcpStream::connect(addr).unwrap();
        a.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        send_frame(&mut a, r#"{"type":"hello","from":"phone-sim"}"#);

        // Send a reply and a message to watch-sim before watch-sim joins.
        let reply = r#"{"type":"reply","from":"phone-sim","to":"watch-sim","id":1}"#;
        let msg = r#"{"type":"message","from":"phone-sim","to":"watch-sim","path":"/sync"}"#;
        send_frame(&mut a, reply);
        send_frame(&mut a, msg);
        thread::sleep(Duration::from_millis(30));

        let mut b = TcpStream::connect(addr).unwrap();
        b.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        send_frame(&mut b, r#"{"type":"hello","from":"watch-sim"}"#);

        // Watch receives the held message, NOT the dropped reply.
        assert_eq!(read_past_hellos(&mut b), msg);
    }

    #[cfg(unix)]
    #[test]
    fn relays_across_multiple_unix_sockets_and_cleans_up_on_close() {
        let dir = std::env::temp_dir().join(format!(
            "sim-broker-test-{}-{}",
            std::process::id(),
            Instant::now().elapsed().as_nanos()
        ));
        let sock1 = dir.join("phone/dl.sock");
        let sock2 = dir.join("watch/dl.sock");

        {
            let hub = Hub::new(HubConfig::default()).unwrap();
            hub.listen_unix(&sock1).unwrap();
            hub.listen_unix(&sock2).unwrap();

            let mut c1 = UnixStream::connect(&sock1).unwrap();
            let mut c2 = UnixStream::connect(&sock2).unwrap();
            c1.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
            c2.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
            wait_connected(&hub, 2);

            send_frame(&mut c1, r#"{"type":"hello","from":"phone"}"#);
            send_frame(&mut c2, r#"{"type":"hello","from":"watch"}"#);

            let msg = r#"{"type":"message","from":"phone","to":"watch","path":"/hi"}"#;
            send_frame(&mut c1, msg);
            assert_eq!(read_past_hellos(&mut c2), msg);
        }

        assert!(!sock1.exists(), "sock1 should be removed on drop");
        assert!(!sock2.exists(), "sock2 should be removed on drop");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn enforces_hello_deadline() {
        let hub = Hub::new(HubConfig {
            hello_deadline: Duration::from_millis(80),
            ..HubConfig::default()
        })
        .unwrap();
        let addr = hub.listen_tcp("127.0.0.1:0").unwrap();

        let mut silent = TcpStream::connect(addr).unwrap();
        silent
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let mut buf = [0u8; 1];
        // Hub closes silent connection after hello_deadline.
        let n = silent.read(&mut buf).unwrap_or(0);
        assert_eq!(n, 0);
    }
}
