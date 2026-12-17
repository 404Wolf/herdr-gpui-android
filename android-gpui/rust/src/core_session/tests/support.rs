//! Fixtures the core session's tests share: a mock herdr-core on a socket pair, a session
//! held on one painted terminal, and the paints and scrollback reads of the scrollback tests.

#![allow(clippy::unwrap_used, clippy::expect_used)]

use super::*;
use crate::remote::State;
use herdr_remote_transport::CancellationToken;
use std::collections::HashMap;
use std::sync::Mutex;

/// A mock core reads the phone's hello line on a socket with a short read
/// timeout (so its frame loop can poll). A loaded machine may send the hello
/// later than that, so time-outs are retried here until a long deadline.
#[allow(clippy::unwrap_used)]
pub(super) fn read_hello(core: &UnixStream, hello: &mut String) {
    let mut reader = io::BufReader::new(core.try_clone().unwrap());
    let deadline = Instant::now() + Duration::from_secs(60);
    let mut line = Vec::new();
    while !line.ends_with(b"\n") {
        match io::BufRead::read_until(&mut reader, b'\n', &mut line) {
            Ok(0) => panic!("the phone closed before its hello"),
            Ok(_) => {}
            Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {
                assert!(Instant::now() < deadline, "no hello from the phone in 60 s");
            }
            Err(e) => panic!("reading the hello: {e}"),
        }
    }
    *hello = String::from_utf8(line).unwrap();
}

pub(super) fn frame(socket: &mut UnixStream, decoder: &mut Decoder) -> Frame {
    let until = Instant::now() + Duration::from_secs(5);
    loop {
        if let Some(frame) = decoder.next().unwrap() {
            return frame;
        }
        assert!(Instant::now() < until, "peer stalled");
        let mut bytes = [0; 4096];
        match socket.read(&mut bytes) {
            Ok(0) => panic!("peer closed"),
            Ok(n) => decoder.bytes.extend_from_slice(&bytes[..n]),
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock
                ) => {}
            Err(e) => panic!("{e}"),
        }
    }
}

/// A session attached to one live terminal `t1` with these labels, whose
/// core writes each `paint` on the attach's channel when sent and passes
/// on, with its arrival time, everything the phone types on that channel.
pub(super) struct HeldFixture {
    pub(super) owner: Arc<Session>,
    paint: mpsc::SyncSender<&'static [u8]>,
    typed: mpsc::Receiver<(Instant, Vec<u8>)>,
    /// While set, the core reads the phone's pings and never answers them.
    pub(super) mute: Arc<std::sync::atomic::AtomicBool>,
    runtime: std::thread::JoinHandle<Result<()>>,
    peer: std::thread::JoinHandle<()>,
}

impl HeldFixture {
    pub(super) fn start(labels: Value) -> Self {
        Self::start_terminal(json!({"labels":labels}))
    }
    /// As [`Self::start`], its one terminal with these fields (labels, status).
    pub(super) fn start_terminal(fields: Value) -> Self {
        let (phone, mut core) = UnixStream::pair().unwrap();
        core.set_read_timeout(Some(Duration::from_millis(10))).unwrap();
        let (commands, rx) = mpsc::sync_channel(256);
        let owner = Arc::new(Session {
            id: 0,
            state: Mutex::new(State::new(json!({"revision":0,"panes":[]}))),
            cancel: CancellationToken::new(),
            commands,
            focus: Mutex::new(None),
            heard: crate::remote::Heard::default(),
            visible: std::sync::atomic::AtomicBool::new(true),
            input: Arc::new(crate::remote::InputGate::open()),
            uses: Box::leak(Box::new(crate::remote::LastUse::new())),
        });
        let worker = owner.clone();
        let runtime = std::thread::spawn(move || run(&worker, phone, 80, 24, true, rx));
        let (paint, paint_rx) = mpsc::sync_channel::<&'static [u8]>(4);
        let (typed, typed_rx) = mpsc::sync_channel(8);
        let mute = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let muted = mute.clone();
        let peer = std::thread::spawn(move || {
            let mut hello = String::new();
            read_hello(&core, &mut hello);
            core.write_all(b"{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":{\"generation\":1,\"core\":{\"id\":\"fixture\"},\"framed\":true}}\n").unwrap();
            let mut decoder = Decoder::default();
            for expected in ["events.subscribe", "terminal.list", "doc.get", "doc.get", "terminal.attach"] {
                let mut request: Value = serde_json::from_slice(&frame(&mut core, &mut decoder).bytes).unwrap();
                // The link's own pings, beside the calls: answered, not counted.
                while request["method"] == "server.status" {
                    let reply = json!({"jsonrpc":"2.0","id":request["id"],"result":{}});
                    write_frame(&mut core, 0, 0, &serde_json::to_vec(&reply).unwrap()).unwrap();
                    request = serde_json::from_slice(&frame(&mut core, &mut decoder).bytes).unwrap();
                }
                assert_eq!(request["method"], expected);
                let result = match expected {
                    "events.subscribe" => json!({"channel":1,"seq":0,"terminals":[]}),
                    "terminal.list" => {
                        let mut terminal = json!({"address":"t1","state":"live","cwd":"/tmp"});
                        terminal.as_object_mut().unwrap().extend(fields.as_object().unwrap().clone());
                        json!({"terminals":[terminal]})
                    }
                    "doc.get" => json!({"value":null,"version":0}),
                    _ => json!({"channel":2}),
                };
                let reply = json!({"jsonrpc":"2.0","id":request["id"],"result":result});
                write_frame(&mut core, 0, 0, &serde_json::to_vec(&reply).unwrap()).unwrap();
            }
            // Everything the phone types on the attach's channel, and each
            // paint the test asks for (the first paint only when it does).
            let until = Instant::now() + Duration::from_secs(20);
            while Instant::now() < until {
                if let Ok(bytes) = paint_rx.try_recv() {
                    write_frame(&mut core, 2, 0, bytes).unwrap();
                }
                let mut bytes = [0; 4096];
                match core.read(&mut bytes) {
                    Ok(0) => break,
                    Ok(n) => decoder.bytes.extend_from_slice(&bytes[..n]),
                    Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {}
                    Err(_) => break,
                }
                while let Some(frame) = decoder.next().unwrap() {
                    if frame.channel == 2 && frame.kind == DATA {
                        typed.send((Instant::now(), frame.bytes)).unwrap();
                    } else if frame.channel == 0 && !muted.load(Ordering::SeqCst) {
                        // A ping (a heartbeat, or a held message's receipt): read, answered.
                        let request: Value = serde_json::from_slice(&frame.bytes).unwrap();
                        let reply = json!({"jsonrpc":"2.0","id":request["id"],"result":{}});
                        write_frame(&mut core, 0, 0, &serde_json::to_vec(&reply).unwrap()).unwrap();
                    }
                }
            }
        });
        let until = Instant::now() + Duration::from_secs(20);
        while lock(&owner.state).render_id == 0 {
            assert!(Instant::now() < until, "never attached");
            std::thread::sleep(Duration::from_millis(10));
        }
        Self { owner, paint, typed: typed_rx, mute, runtime, peer }
    }
    pub(super) fn attach(&self) -> u64 {
        lock(&self.owner.state).render_id
    }
    /// Paints `bytes` and waits until the phone's screen shows `shown`.
    pub(super) fn paint(&self, bytes: &'static [u8], shown: &str) {
        self.paint.send(bytes).unwrap();
        let until = Instant::now() + Duration::from_secs(10);
        loop {
            let ready = {
                let state = lock(&self.owner.state);
                state.painted && state.terminal.as_ref().is_some_and(|t| t.live_screen_text().contains(shown))
            };
            if ready {
                return;
            }
            assert!(Instant::now() < until, "never painted {shown:?}");
            std::thread::sleep(Duration::from_millis(10));
        }
    }
    pub(super) fn next(&self) -> (Instant, Vec<u8>) {
        self.typed.recv_timeout(Duration::from_secs(5)).unwrap()
    }
    /// Asserts nothing more was typed, and ends the session.
    pub(super) fn finish(self) {
        assert!(self.typed.recv_timeout(Duration::from_millis(300)).is_err());
        self.owner.cancel.cancel();
        let ended = self.runtime.join().unwrap();
        assert!(ended.is_ok(), "{ended:?}");
        self.peer.join().unwrap();
    }
}

/// A herdr-core for tests: answers the hello with `features`, then every
/// request with `answer` (method, params, its nth call), logging each to
/// `log`, until the phone closes or 5 s pass without a request.
pub(super) fn mock_core(
    mut core: UnixStream,
    features: &'static [&'static str],
    answer: impl Fn(&str, &Value, usize) -> std::result::Result<Value, &'static str>,
    log: &Mutex<Vec<(String, Value)>>,
) {
    let mut hello = String::new();
    read_hello(&core, &mut hello);
    let mut answer_hello = serde_json::to_vec(&json!({"jsonrpc":"2.0","id":0,"result":{
        "generation":1,"core":{"id":"fixture"},"framed":true,"features":features}})).unwrap();
    answer_hello.push(b'\n');
    core.write_all(&answer_hello).unwrap();
    let mut decoder = Decoder::default();
    let mut counts: HashMap<String, usize> = HashMap::new();
    loop {
        let until = Instant::now() + Duration::from_secs(5);
        let request = loop {
            if let Some(frame) = decoder.next().unwrap() {
                if frame.channel == 0 { break Some(frame); }
                continue;
            }
            if Instant::now() > until { break None; }
            let mut bytes = [0; 4096];
            match core.read(&mut bytes) {
                Ok(0) => break None,
                Ok(n) => decoder.bytes.extend_from_slice(&bytes[..n]),
                Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {}
                Err(_) => break None,
            }
        };
        let Some(frame) = request else { break };
        let request: Value = serde_json::from_slice(&frame.bytes).unwrap();
        let method = request["method"].as_str().unwrap_or("").to_owned();
        if method == "server.status" {
            // The link's own pings (`Ping`): answered at once, not what tests look at.
            let reply = json!({"jsonrpc":"2.0","id":request["id"],"result":{}});
            write_frame(&mut core, 0, 0, &serde_json::to_vec(&reply).unwrap()).unwrap();
            continue;
        }
        let nth = { let n = counts.entry(method.clone()).or_insert(0); *n += 1; *n };
        lock(log).push((method.clone(), request["params"].clone()));
        let reply = match answer(&method, &request["params"], nth) {
            Ok(result) => json!({"jsonrpc":"2.0","id":request["id"],"result":result}),
            Err(kind) => json!({"jsonrpc":"2.0","id":request["id"],"error":{"code":-32000,"message":kind,"data":{"kind":kind}}}),
        };
        write_frame(&mut core, 0, 0, &serde_json::to_vec(&reply).unwrap()).unwrap();
    }
}

/// The rows drawn `offset` rows back, read the way the renderer reads
/// them (Line(row - offset) for each screen row), each trimmed; every
/// screen row is returned, blank ones too.
pub(super) fn rows_back(session: &gpui_rio::Session, offset: i32) -> Vec<String> {
    use rio_vt::crosswords::{grid::Scroll, pos::{Column, Line}};
    let mut grid = session.grid().lock();
    grid.scroll_display(Scroll::Bottom);
    grid.scroll_display(Scroll::Delta(offset));
    let shown = grid.display_offset() as i32;
    let rows = (0..grid.screen_lines() as i32)
        .map(|row| {
            (0..grid.columns())
                .map(|col| match grid.grid[Line(row - shown)][Column(col)].c() {
                    '\0' => ' ',
                    c => c,
                })
                .collect::<String>()
                .trim_end()
                .to_owned()
        })
        .collect();
    grid.scroll_display(Scroll::Bottom);
    rows
}

/// All rows from the oldest history row to the last screen row, read the
/// way the renderer reads them: what scrolling all the way back shows,
/// then the screen.
pub(super) fn all_rows(session: &gpui_rio::Session) -> Vec<String> {
    let history = session.grid().lock().history_size();
    let mut out: Vec<String> = Vec::new();
    for offset in (0..=history).rev() {
        let shown = rows_back(session, offset as i32);
        if offset == history {
            out.extend(shown);
        } else if let Some(last) = shown.last() {
            out.push(last.clone());
        }
    }
    out
}

/// What herdr-core sends a viewer to repaint a pane (ghostty-vt
/// `Terminal::paint`): a reset ending in ESC[H ESC[2J, then (on a first
/// paint) the history pushed up with a CRLF and `rows - 1` newlines (exactly
/// off the top, home-manager-conf #103) and erased, then the scroll region
/// and the screen rows from the top.
pub(super) fn core_paint(history: &[String], screen: &[String], rows: usize) -> Vec<u8> {
    let mut out = String::from("\x1b[!p\x1b[?2026l\x1b[?1049l\x1b[?1047l\x1b[?47l\x1b[H\x1b[2J");
    if !history.is_empty() {
        out.push_str(&history.join("\r\n"));
        out.push_str("\x1b[0m\r\n");
        out.push_str(&"\n".repeat(rows.saturating_sub(1)));
        out.push_str("\x1b[H\x1b[2J");
    }
    out.push_str(&format!("\x1b[1;{rows}r\x1b[H"));
    out.push_str(&screen.join("\r\n"));
    out.into_bytes()
}

/// A pane fed `chunks` (DATA and the core's RESIZE) in stream order.
/// What herdr-core sends after a RESIZE to a viewer that asked for
/// `resize_history` (home-manager-conf #88): CAN, the paint's reset
/// (ending ESC[H ESC[2J), ESC[3J, then the history and the screen.
pub(super) fn core_resize_paint(history: &[String], screen: &[String], rows: usize) -> Vec<u8> {
    let paint = core_paint(history, screen, rows);
    let reset = b"\x1b[H\x1b[2J";
    let at = paint.windows(reset.len()).position(|w| w == reset).unwrap() + reset.len();
    [b"\x18".as_slice(), &paint[..at], b"\x1b[3J", &paint[at..]].concat()
}
