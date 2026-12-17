//! A scripted herdr-core on the far end of the socket: it answers every RPC
//! and records, in order, each attach and each DETACH, RESIZE and VISIBILITY
//! frame the phone sends, so the tests can say what claimed the grid when.

#![allow(clippy::unwrap_used, clippy::expect_used)]
use super::*;
use super::support::*;
use crate::remote::State;
use herdr_remote_transport::CancellationToken;
use std::sync::atomic::AtomicBool;

#[derive(Debug, PartialEq)]
enum Seen {
    Attach(Value),
    Frame(u32, u8, Vec<u8>),
    /// A `terminal.read` asked, and its (delayed) reply written.
    Read,
    Replied,
}

/// How the scripted core answers beyond the defaults: whether it echoes
/// the `resize_history` an attach asked for (the owner's confirmation),
/// and from which attach on (counting from 1) it refuses attaches.
#[derive(Default)]
struct Script {
    echo: bool,
    /// Echo `resize_history` only on attaches up to this one (counting from 1).
    echo_until: Option<usize>,
    /// The attach reply confirms RESIZE frames (and gives a 90x40 grid).
    resizes: bool,
    refuse_from: Option<usize>,
    /// How long the core takes to answer a `terminal.read` (it keeps reading meanwhile).
    read_delay: Duration,
}

struct Mock {
    owner: Arc<Session>,
    seen: mpsc::Receiver<Seen>,
    /// Frames for the core to write to the phone: (channel, kind, bytes).
    push: mpsc::Sender<(u32, u8, Vec<u8>)>,
    session: Option<std::thread::JoinHandle<Result<()>>>,
    peer: Option<std::thread::JoinHandle<()>>,
}

impl Mock {
    /// `features` is what hello advertises; `confirm` is whether the
    /// attach reply confirms VISIBILITY frames when asked for them.
    fn start(features: Value, confirm: bool, visible: bool, active: bool) -> Self {
        Self::start_with(features, confirm, visible, active, false)
    }

    /// As `start`; `used`: Wolf used the phone just before the session began.
    fn start_with(features: Value, confirm: bool, visible: bool, active: bool, used: bool) -> Self {
        Self::begin(features, confirm, visible, active, Script::default(), used)
    }

    fn scripted(features: Value, confirm: bool, visible: bool, active: bool, script: Script) -> Self {
        Self::begin(features, confirm, visible, active, script, false)
    }

    /// Each mock session reads its own record of use, so no test sees another's typing.
    fn begin(features: Value, confirm: bool, visible: bool, active: bool, script: Script, used: bool) -> Self {
        let uses: &'static crate::remote::LastUse = Box::leak(Box::new(crate::remote::LastUse::new()));
        if used {
            uses.mark();
        }
        let (phone, mut core) = UnixStream::pair().unwrap();
        core.set_read_timeout(Some(Duration::from_millis(20))).unwrap();
        let (commands, rx) = mpsc::sync_channel(256);
        let owner = Arc::new(Session {
            id: 0,
            state: Mutex::new(State::new(json!({"revision":0,"panes":[]}))),
            cancel: CancellationToken::new(),
            commands,
            focus: Mutex::new(None),
            heard: crate::remote::Heard::default(),
            visible: AtomicBool::new(visible),

            input: Arc::new(crate::remote::InputGate::open()),
            uses,
        });
        let worker = owner.clone();
        let session = std::thread::spawn(move || run(&worker, phone, 90, 40, active, rx));
        let (tx, seen) = mpsc::channel();
        let (push, pushed) = mpsc::channel::<(u32, u8, Vec<u8>)>();
        // The owner applies the focus rule (attach replies say focus_by_use).
        let rule = !features.as_array().is_some_and(|f| f.iter().any(|f| f == "no_rule"));
        let peer = std::thread::spawn(move || {
            let mut attaches = 0;
            let mut killed = false;
            let mut hello = String::new();
            read_hello(&core, &mut hello);
            let reply = json!({"jsonrpc":"2.0","id":0,"result":{"generation":1,"core":{"id":"fixture"},"framed":true,"features":features}});
            core.write_all(format!("{reply}\n").as_bytes()).unwrap();
            let mut decoder = Decoder::default();
            let mut next_channel = 2;
            let mut bytes = [0; 4096];
            let mut reading: Option<(Instant, Value)> = None;
            loop {
                if reading.as_ref().is_some_and(|(due, _)| Instant::now() >= *due) {
                    let (_, id) = reading.take().unwrap();
                    let reply = json!({"jsonrpc":"2.0","id":id,"result":{"text":"x","truncated":false,"incarnation":"ab"}});
                    if write_frame(&mut core, 0, 0, &serde_json::to_vec(&reply).unwrap()).is_err() { return; }
                    let _ = tx.send(Seen::Replied);
                }
                while let Ok((channel, kind, bytes)) = pushed.try_recv() {
                    // The phone hung up (the test is closing): done, as on a read error.
                    if write_frame(&mut core, channel, kind, &bytes).is_err() { return; }
                }
                match core.read(&mut bytes) {
                    Ok(0) => return,
                    Ok(n) => decoder.bytes.extend_from_slice(&bytes[..n]),
                    Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {}
                    Err(_) => return,
                }
                while let Some(frame) = decoder.next().unwrap() {
                    if frame.channel != 0 {
                        if matches!(frame.kind, DATA | AUTOMATIC_INPUT | DETACH | RESIZE | VISIBILITY | WINDOW_FOCUS) {
                            let _ = tx.send(Seen::Frame(frame.channel, frame.kind, frame.bytes));
                        }
                        continue;
                    }
                    let request: Value = serde_json::from_slice(&frame.bytes).unwrap();
                    let result = match request["method"].as_str().unwrap() {
                        "events.subscribe" => json!({"channel":1,"seq":0,"terminals":[]}),
                        "terminal.kill" => { killed = true; json!({}) },
                        "terminal.list" if killed => json!({"terminals": [{"address":"t2","state":"live","labels":{},"cwd":"/tmp"}]}),
                        "terminal.list" => json!({"terminals":[
                            {"address":"t1","state":"live","labels":{},"cwd":"/tmp"},
                            {"address":"t2","state":"live","labels":{},"cwd":"/tmp"}]}),
                        "doc.get" => json!({"value":null,"version":0}),
                        // The link's own pings (`Ping`).
                        "server.status" => json!({}),
                        "terminal.read" => {
                            let _ = tx.send(Seen::Read);
                            reading = Some((Instant::now() + script.read_delay, request["id"].clone()));
                            continue;
                        }
                        "terminal.attach" => {
                            let asked = request["params"]["visibility_updates"] == true;
                            let _ = tx.send(Seen::Attach(request["params"].clone()));
                            attaches += 1;
                            // A pane that ended under a stale pick.
                            if request["params"]["terminal"] == "gone" {
                                let error = json!({"jsonrpc":"2.0","id":request["id"],"error":{"code":1,"message":"gone has finished","data":{"kind":"finished"}}});
                                if write_frame(&mut core, 0, 0, &serde_json::to_vec(&error).unwrap()).is_err() { return; }
                                continue;
                            }
                            if killed || script.refuse_from.is_some_and(|from| attaches >= from) {
                                let error = json!({"jsonrpc":"2.0","id":request["id"],
                                    "error":{"code":1,"message":"t1 has finished","data":{"kind":"finished"}}});
                                if write_frame(&mut core, 0, 0, &serde_json::to_vec(&error).unwrap()).is_err() { return; }
                                continue;
                            }
                            next_channel += 1;
                            let focus = request["params"]["focus_updates"] == true;
                            let mut result = json!({"channel":next_channel - 1,"resize_notifications":script.resizes,"terminal":{"cols":90,"rows":40},
                                   "visibility_updates": asked && confirm,
                                   "focus_updates": focus && confirm});
                            if focus && confirm && rule {
                                result["focus_by_use"] = json!(true);
                            }
                            if script.echo && script.echo_until.is_none_or(|n| attaches <= n) && request["params"].get("resize_history").is_some() {
                                result["resize_history"] = request["params"]["resize_history"].clone();
                            }
                            result
                        }
                        other => panic!("unexpected {other}"),
                    };
                    let reply = json!({"jsonrpc":"2.0","id":request["id"],"result":result});
                    if write_frame(&mut core, 0, 0, &serde_json::to_vec(&reply).unwrap()).is_err() { return; }
                }
            }
        });
        Self { owner, seen, push, session: Some(session), peer: Some(peer) }
    }

    fn next(&self) -> Seen {
        self.seen.recv_timeout(Duration::from_secs(5)).expect("the core saw nothing more")
    }

    /// Nothing more reaches the core within this window.
    fn quiet(&self, window: Duration) {
        if let Ok(seen) = self.seen.recv_timeout(window) {
            panic!("unexpected {seen:?}");
        }
    }

    fn set_visible(&self, visible: bool) {
        self.owner.visible.store(visible, Ordering::Relaxed);
    }

    /// The attached terminal, as the phone's view types into it.
    fn terminal(&self) -> Arc<gpui_rio::Session> {
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            if let Some(terminal) = lock(&self.owner.state).terminal.clone() {
                return terminal;
            }
            assert!(Instant::now() < deadline, "no terminal attached");
            std::thread::sleep(Duration::from_millis(5));
        }
    }

    /// What the phone's terminal does when its view is laid out.
    fn measured(&self, channel: u32, cols: u16, rows: u16) {
        let mut bytes = Vec::from(cols.to_le_bytes());
        bytes.extend(rows.to_le_bytes());
        self.owner.commands.try_send(Operation::Frame(channel, RESIZE, bytes)).unwrap();
    }

    /// Ends the session as the activity does; returns what it sent last.
    fn close(mut self) -> Vec<Seen> {
        self.owner.cancel.cancel();
        let _ = self.session.take().unwrap().join().unwrap();
        self.peer.take().unwrap().join().unwrap();
        self.seen.try_iter().collect()
    }
}

fn size(cols: u16, rows: u16) -> Vec<u8> {
    let mut bytes = Vec::from(cols.to_le_bytes());
    bytes.extend(rows.to_le_bytes());
    bytes
}

/// A transcript read the core is slow to answer never holds back typing:
/// keys go out while it waits; a RESIZE queued during it, and everything
/// queued after that, waits for the reply, in order.
#[test]
fn typing_goes_out_while_a_transcript_read_waits_and_order_holds() {
    let script = Script { read_delay: Duration::from_millis(750), ..Script::default() };
    let core = Mock::scripted(json!(["read-bounded", "incarnation"]), true, true, true, script);
    assert!(matches!(core.next(), Seen::Attach(_)));
    core.measured(2, 100, 30);
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(100, 30)));

    let (tx, reply) = mpsc::sync_channel(1);
    let request = crate::remote::ReadRequest::new("t2", 2000, 65536).unwrap();
    core.owner.commands.try_send(Operation::Read(request, tx)).unwrap();
    assert_eq!(core.next(), Seen::Read);
    let typed = Instant::now();
    core.owner.commands.try_send(Operation::Frame(2, DATA, b"a".to_vec())).unwrap();
    assert_eq!(core.next(), Seen::Frame(2, DATA, b"a".to_vec()), "a key waits for no read");
    assert!(typed.elapsed() < Duration::from_millis(400), "{:?}", typed.elapsed());
    core.measured(2, 80, 24);
    core.owner.commands.try_send(Operation::Frame(2, DATA, b"b".to_vec())).unwrap();
    assert_eq!(core.next(), Seen::Replied);
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(80, 24)));
    assert_eq!(core.next(), Seen::Frame(2, DATA, b"b".to_vec()));
    let answer: Value = serde_json::from_str(&reply.recv_timeout(Duration::from_secs(5)).unwrap().unwrap()).unwrap();
    assert_eq!(answer["text"], "x");
    core.close();
}

#[test]
fn a_visibility_core_sees_hidden_attach_then_measured_resize_then_shown() {
    let core = Mock::start(json!(["viewer_visibility"]), true, true, true);
    let Seen::Attach(params) = core.next() else { panic!("attach first") };
    assert_eq!(params["terminal"], "t1");
    assert_eq!(params["visibility_updates"], true);
    assert_eq!(params["visible"], false, "the attach-time estimate never leads");
    core.measured(2, 100, 30);
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(100, 30)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));

    // Backgrounded: hidden, and no RESIZE while hidden.
    core.set_visible(false);
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![0]));
    core.measured(2, 60, 20);
    core.quiet(Duration::from_millis(300));

    // Foregrounded: a fresh measured RESIZE comes before showing.
    core.set_visible(true);
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(60, 20)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));

    assert_eq!(
        core.close(),
        vec![Seen::Frame(2, VISIBILITY, vec![0]), Seen::Frame(2, DETACH, Vec::new())]
    );
}

#[test]
fn without_a_measured_resize_the_attach_size_is_offered_before_showing() {
    let core = Mock::start(json!(["viewer_visibility"]), true, true, true);
    assert!(matches!(core.next(), Seen::Attach(_)));
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(90, 40)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));
    core.close();
}

#[test]
fn an_older_core_is_detached_while_hidden_and_reattached_with_a_fresh_resize() {
    let core = Mock::start(json!([]), true, true, true);
    let Seen::Attach(params) = core.next() else { panic!("attach first") };
    assert_eq!(params["terminal"], "t1");
    assert!(params.get("visibility_updates").is_none(), "never asked of an older core");
    core.measured(2, 100, 30);
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(100, 30)));

    core.set_visible(false);
    assert_eq!(core.next(), Seen::Frame(2, DETACH, Vec::new()));
    core.measured(2, 60, 20);
    core.quiet(Duration::from_millis(300));

    core.set_visible(true);
    let Seen::Attach(params) = core.next() else { panic!("reattach") };
    assert_eq!(params["terminal"], "t1", "the same pane comes back");
    assert_eq!(core.next(), Seen::Frame(3, RESIZE, size(100, 30)));
    assert_eq!(core.close(), vec![Seen::Frame(3, DETACH, Vec::new())]);
}

/// The program asks for a cursor report (DSR 6) and device attributes (DA)
/// and the phone types: what core sees as the terminal's answers and as typing.
fn answers_and_typing(features: Value) -> Vec<Seen> {
    let core = Mock::start(features, true, true, true);
    assert!(matches!(core.next(), Seen::Attach(_)));
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(90, 40)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));
    let terminal = core.terminal();
    core.push.send((2, DATA, b"\x1b[6n".to_vec())).unwrap();
    let mut seen = vec![core.next()];
    core.push.send((2, DATA, b"\x1b[c".to_vec())).unwrap();
    seen.push(core.next());
    assert!(terminal.type_text("ls"));
    seen.push(core.next());
    // A core without the focus rule: typing is no use this session records.
    std::thread::sleep(Duration::from_millis(150));
    assert_eq!(core.owner.uses.count(), 0, "uses recorded without focus_by_use");
    core.close();
    seen
}

#[test]
fn a_query_from_the_program_is_answered_as_automatic_input_not_typing() {
    let seen = answers_and_typing(json!(["viewer_visibility", "automatic_input"]));
    assert_eq!(seen[0], Seen::Frame(2, AUTOMATIC_INPUT, b"\x1b[1;1R".to_vec()));
    let Seen::Frame(2, AUTOMATIC_INPUT, ref attributes) = seen[1] else { panic!("DA: {:?}", seen[1]) };
    assert!(attributes.starts_with(b"\x1b[?"));
    assert_eq!(seen[2], Seen::Frame(2, DATA, b"ls".to_vec()), "typing stays DATA");
}

#[test]
fn an_older_core_gets_the_answers_as_data_as_before() {
    let seen = answers_and_typing(json!(["viewer_visibility"]));
    assert_eq!(seen[0], Seen::Frame(2, DATA, b"\x1b[1;1R".to_vec()));
    assert!(matches!(seen[1], Seen::Frame(2, DATA, _)));
    assert_eq!(seen[2], Seen::Frame(2, DATA, b"ls".to_vec()));
}

const FOCUS_CORE: [&str; 3] = ["viewer_visibility", "viewer_focus", "focus_by_use"];

#[test]
fn a_focus_core_hears_each_use_at_most_once_a_second_and_a_zero_before_hiding() {
    // Wolf used the phone just before the attach.
    let core = Mock::start_with(json!(FOCUS_CORE), true, true, true, true);
    let Seen::Attach(params) = core.next() else { panic!("attach first") };
    assert_eq!(params["focus_updates"], true);
    assert_eq!(params["focused"], true, "Herdr in front, showing the pane");
    let idle = params["idle_ms"].as_u64().unwrap();
    assert!(idle < 5_000, "Wolf used the phone just now: {idle} ms");
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(90, 40)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));
    // The attach said it all: no WINDOW_FOCUS until Wolf does something.
    core.quiet(Duration::from_millis(300));

    core.owner.uses.mark();
    assert_eq!(core.next(), Seen::Frame(2, WINDOW_FOCUS, vec![1]));
    // Leading edge: more uses within the second add nothing.
    core.owner.uses.mark();
    core.owner.uses.mark();
    core.quiet(Duration::from_millis(400));
    std::thread::sleep(FOCUS_EVERY);
    core.owner.uses.mark();
    assert_eq!(core.next(), Seen::Frame(2, WINDOW_FOCUS, vec![1]));

    // Hidden: 0 first, then VISIBILITY 0; uses while hidden say nothing.
    core.set_visible(false);
    assert_eq!(core.next(), Seen::Frame(2, WINDOW_FOCUS, vec![0]));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![0]));
    core.owner.uses.mark();
    core.quiet(Duration::from_millis(300));

    // Shown again (a resume): sized, visible, then focused.
    core.set_visible(true);
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(90, 40)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));
    assert_eq!(core.next(), Seen::Frame(2, WINDOW_FOCUS, vec![1]));

    assert_eq!(
        core.close(),
        vec![
            Seen::Frame(2, WINDOW_FOCUS, vec![0]),
            Seen::Frame(2, VISIBILITY, vec![0]),
            Seen::Frame(2, DETACH, Vec::new())
        ]
    );
}

/// #27 attaches a pane again by itself when the core ends its stream.
/// That stream is gone: no focus frame goes on it, and the new attach
/// carries the focus (Herdr still shows the pane) and the true idle time.
#[test]
fn a_stream_the_core_ended_gets_no_focus_frames_and_its_reattach_is_focused() {
    let core = Mock::start_with(json!(FOCUS_CORE), true, true, true, true);
    let Seen::Attach(_) = core.next() else { panic!("attach first") };
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(90, 40)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));
    core.owner.uses.mark();
    assert_eq!(core.next(), Seen::Frame(2, WINDOW_FOCUS, vec![1]));
    // The core ends the stream, and Wolf keeps using the phone.
    core.push.send((2, DETACH, Vec::new())).unwrap();
    std::thread::sleep(FOCUS_EVERY);
    core.owner.uses.mark();
    let mut before = Vec::new();
    let again = loop {
        match core.next() {
            Seen::Attach(params) => break params,
            seen => before.push(seen),
        }
    };
    assert!(
        !before.iter().any(|seen| matches!(seen, Seen::Frame(2, WINDOW_FOCUS, _))),
        "a focus frame on the ended stream: {before:?}"
    );
    assert_eq!(again["terminal"], "t1");
    assert_eq!(again["focus_updates"], true);
    assert_eq!(again["focused"], true, "Herdr still shows the pane");
    assert!(again["idle_ms"].as_u64().unwrap() < 5_000);
    assert_eq!(core.next(), Seen::Frame(3, RESIZE, size(90, 40)));
    assert_eq!(core.next(), Seen::Frame(3, VISIBILITY, vec![1]));
    core.close();
}

#[test]
fn an_unfocused_attach_still_says_how_long_ago_the_phone_was_used() {
    // t1x1 (core #94): idle_ms dates an unfocused attach's history too.
    let core = Mock::start_with(json!(FOCUS_CORE), true, false, true, true);
    let Seen::Attach(params) = core.next() else { panic!("attach first") };
    assert_eq!(params["focus_updates"], true);
    assert_eq!(params["focused"], false, "Herdr is not showing it");
    assert!(params["idle_ms"].as_u64().unwrap() < 5_000);
    core.owner.uses.mark();
    core.quiet(Duration::from_millis(300));
    core.close();
}

#[test]
fn typing_on_a_focus_core_is_a_use_and_says_so() {
    let core = Mock::start(json!(FOCUS_CORE), true, true, true);
    assert!(matches!(core.next(), Seen::Attach(_)));
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(90, 40)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));
    assert!(core.terminal().type_text("ls"));
    let mut seen = vec![core.next(), core.next()];
    seen.sort_by_key(|seen| matches!(seen, Seen::Frame(_, WINDOW_FOCUS, _)));
    assert_eq!(
        seen,
        vec![Seen::Frame(2, DATA, b"ls".to_vec()), Seen::Frame(2, WINDOW_FOCUS, vec![1])]
    );
    assert_eq!(core.owner.uses.count(), 1);
    core.close();
}

#[test]
fn leaving_a_pane_for_another_unfocuses_it_first() {
    let _departed = crate::remote::departed_test_lock();
    let core = Mock::start(json!(FOCUS_CORE), true, true, true);
    assert!(matches!(core.next(), Seen::Attach(_)));
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(90, 40)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));
    *lock(&core.owner.focus) = Some(("t2".into(), Instant::now()));
    assert_eq!(core.next(), Seen::Frame(2, WINDOW_FOCUS, vec![0]));
    assert_eq!(core.next(), Seen::Frame(2, DETACH, Vec::new()));
    let Seen::Attach(params) = core.next() else { panic!("attach the pick") };
    assert_eq!(params["terminal"], "t2");
    assert_eq!(params["focused"], true);
    core.close();
}

#[test]
fn a_core_without_focus_by_use_is_never_asked_or_told() {
    for features in [json!(["viewer_visibility", "viewer_focus"]), json!(["viewer_visibility"])] {
        let core = Mock::start(features, true, true, true);
        let Seen::Attach(params) = core.next() else { panic!("attach first") };
        for key in ["focus_updates", "focused", "idle_ms"] {
            assert!(params.get(key).is_none(), "{key} asked of an older core");
        }
        assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(90, 40)));
        assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));
        core.owner.uses.mark();
        core.quiet(Duration::from_millis(300));
        assert_eq!(
            core.close(),
            vec![Seen::Frame(2, VISIBILITY, vec![0]), Seen::Frame(2, DETACH, Vec::new())]
        );
    }
}

#[test]
fn a_path_that_does_not_confirm_focus_gets_no_focus_frames() {
    // Asked, not confirmed (an older relay on the way): nothing is sent.
    let core = Mock::start(json!(FOCUS_CORE), false, true, true);
    let Seen::Attach(params) = core.next() else { panic!("attach first") };
    assert_eq!(params["focus_updates"], true);
    core.owner.uses.mark();
    core.quiet(Duration::from_millis(1300));
    assert!(core.close().iter().all(|seen| !matches!(seen, Seen::Frame(_, WINDOW_FOCUS, _))));
}

#[test]
fn an_owner_that_does_not_apply_the_rule_gets_no_focus_frames() {
    // focus_updates confirmed, focus_by_use absent from the reply (an owner
    // or hop without the rule; "no_rule" makes the mock leave it out).
    let core = Mock::start(json!(["viewer_visibility", "viewer_focus", "focus_by_use", "no_rule"]), true, true, true);
    let Seen::Attach(params) = core.next() else { panic!("attach first") };
    assert_eq!(params["focus_updates"], true);
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(90, 40)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));
    core.owner.uses.mark();
    core.quiet(Duration::from_millis(300));
    assert_eq!(
        core.close(),
        vec![Seen::Frame(2, VISIBILITY, vec![0]), Seen::Frame(2, DETACH, Vec::new())]
    );
}

#[test]
fn idle_is_the_time_since_the_phones_last_use() {
    let uses = crate::remote::LastUse::new();
    assert_eq!(uses.idle_ms(), crate::remote::NEVER_USED_MS, "never used");
    assert_eq!(uses.count(), 0);
    uses.mark();
    assert!(uses.idle_ms() < 1_000);
    assert_eq!(uses.count(), 1);
    std::thread::sleep(Duration::from_millis(30));
    assert!(uses.idle_ms() >= 30);
}

#[test]
fn a_relay_that_drops_visibility_falls_back_to_detaching() {
    let core = Mock::start(json!(["viewer_visibility"]), false, true, true);
    let Seen::Attach(params) = core.next() else { panic!("attach first") };
    assert_eq!(params["visibility_updates"], true);
    core.quiet(Duration::from_millis(1300));
    core.set_visible(false);
    assert_eq!(core.next(), Seen::Frame(2, DETACH, Vec::new()));
    core.quiet(Duration::from_millis(300));
    assert!(core.close().is_empty(), "nothing left to release");
}

#[test]
fn a_session_hidden_from_the_start_claims_no_grid_on_an_older_core() {
    let core = Mock::start(json!([]), true, false, true);
    core.quiet(Duration::from_millis(500));
    core.set_visible(true);
    let Seen::Attach(params) = core.next() else { panic!("attach when shown") };
    assert_eq!(params["terminal"], "t1");
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(90, 40)));
    core.close();
}

/// Item 77 keeps the outgoing pane's grid on a switch; what the core sees
/// (attach parameters, DETACH, RESIZE and VISIBILITY frames, in order, byte
/// for byte) is the same as before that change: this test passes unchanged
/// on phone-feedback 0ba5116.
#[test]
fn a_switch_sends_the_core_exactly_what_it_did_and_keeps_the_outgoing_grid() {
    let _serial = crate::remote::departed_test_lock();
    let core = Mock::start(json!(["viewer_visibility"]), true, true, true);
    let Seen::Attach(first) = core.next() else { panic!("attach first") };
    assert_eq!(first, attach_params("t1", 90, 40, true, None));
    core.measured(2, 100, 30);
    assert_eq!(core.next(), Seen::Frame(2, RESIZE, size(100, 30)));
    assert_eq!(core.next(), Seen::Frame(2, VISIBILITY, vec![1]));
    let outgoing = lock(&core.owner.state).terminal.clone().unwrap();

    *lock(&core.owner.focus) = Some(("t2".into(), Instant::now()));
    assert_eq!(core.next(), Seen::Frame(2, DETACH, Vec::new()));
    let Seen::Attach(second) = core.next() else { panic!("attach the pick") };
    assert_eq!(second, attach_params("t2", 100, 30, true, None), "the attach starts at the measured size");
    core.measured(3, 100, 30);
    assert_eq!(core.next(), Seen::Frame(3, RESIZE, size(100, 30)));
    assert_eq!(core.next(), Seen::Frame(3, VISIBILITY, vec![1]));
    core.quiet(Duration::from_millis(300));
    assert!(crate::remote::departed_holds(&outgoing), "t1's grid is kept for the phone to save");
    assert_eq!(
        core.close(),
        vec![Seen::Frame(3, VISIBILITY, vec![0]), Seen::Frame(3, DETACH, Vec::new())]
    );
}

/// The history repaint is asked for only from a core whose hello offers
/// it, and asked again only while the owner echoes it: no echo means the
/// path cannot carry it. An older core gets exactly the attach it always got.
#[test]
fn resize_history_is_asked_for_only_while_offered_and_echoed() {
    // Its switches put mock session 0's t1 in the shared departed slot.
    let _serial = crate::remote::departed_test_lock();
    let echoing = Mock::scripted(json!(["viewer_visibility", "resize_history"]), true, true, true,
        Script { echo: true, ..Script::default() });
    let Seen::Attach(params) = echoing.next() else { panic!("attach first") };
    assert_eq!(params["resize_history"], 1000);
    let mut without = params.clone();
    without.as_object_mut().unwrap().remove("resize_history");
    assert_eq!(without, attach_params("t1", 90, 40, true, None), "nothing else changes");
    *lock(&echoing.owner.focus) = Some(("t2".into(), Instant::now()));
    let second = loop {
        if let Seen::Attach(params) = echoing.next() { break params }
    };
    assert_eq!(second["resize_history"], 1000, "echoed: asked again");
    echoing.close();

    // Offered but not echoed (a relay whose owner lacks it): asked once, then not.
    let silent = Mock::scripted(json!(["viewer_visibility", "resize_history"]), true, true, true, Script::default());
    let Seen::Attach(params) = silent.next() else { panic!("attach first") };
    assert_eq!(params["resize_history"], 1000);
    *lock(&silent.owner.focus) = Some(("t2".into(), Instant::now()));
    let second = loop {
        if let Seen::Attach(params) = silent.next() { break params }
    };
    assert!(second.get("resize_history").is_none(), "not echoed: not asked again");
    silent.close();

    let older = Mock::start(json!(["viewer_visibility"]), true, true, true);
    let Seen::Attach(params) = older.next() else { panic!("attach first") };
    assert!(params.get("resize_history").is_none());
    assert_eq!(params, attach_params("t1", 90, 40, true, None));
    older.close();
}

/// A stream the core closes while the pane is still there (a relay does
/// that when the path loses a confirmed `resize_history`) is attached
/// again; a pane that refuses (its program ended) stays ended.
#[test]
fn a_stream_closed_again_soon_is_attached_again_when_the_wait_ends() {
    let core = Mock::scripted(json!(["viewer_visibility", "resize_history"]), true, true, true,
        Script { echo: true, refuse_from: Some(3), ..Script::default() });
    let Seen::Attach(first) = core.next() else { panic!("attach first") };
    assert_eq!(first["terminal"], "t1");
    // The core ends the stream: the phone attaches t1 again by itself.
    core.push.send((2, 2, Vec::new())).unwrap();
    let again = loop {
        if let Seen::Attach(params) = core.next() { break params }
    };
    assert_eq!(again["terminal"], "t1");
    let reattached = Instant::now();
    // Ended again 1 s later: no loop, but not dropped either. It is
    // attached again once REATTACH_EVERY has passed since the last one.
    std::thread::sleep(Duration::from_secs(1));
    core.push.send((3, 2, Vec::new())).unwrap();
    std::thread::sleep(Duration::from_millis(500));
    assert_eq!(lock(&core.owner.state).view["state"], "connecting");
    let third = loop {
        if let Seen::Attach(params) = core.next() { break params }
    };
    // Not before the wait was over, and soon after it.
    let after = reattached.elapsed();
    assert_eq!(third["terminal"], "t1");
    assert!(after >= REATTACH_EVERY && after < REATTACH_EVERY + Duration::from_millis(1500), "{after:?}");
    // That one is refused (the program ended): the pane stays ended, and
    // nothing is tried again.
    let deadline = Instant::now() + Duration::from_secs(5);
    while lock(&core.owner.state).view["status"] != "Terminal stream ended; select a terminal to attach again" {
        assert!(Instant::now() < deadline);
        std::thread::sleep(Duration::from_millis(10));
    }
    let deadline = Instant::now() + REATTACH_EVERY + Duration::from_millis(500);
    while let Some(left) = deadline.checked_duration_since(Instant::now()) {
        if let Ok(seen) = core.seen.recv_timeout(left) {
            assert!(!matches!(seen, Seen::Attach(_)), "tried again after a refusal");
        }
    }
    core.close();
}

/// A reattach put off past the moment the phone hid the session, on a
/// core that cannot be told it is hidden, is parked like any hidden pane:
/// nothing is attached while hidden, and the pane comes back when shown.
#[test]
fn a_reattach_put_off_while_hidden_waits_to_be_shown() {
    let core = Mock::start(json!([]), true, true, true);
    assert!(matches!(core.next(), Seen::Attach(_)));
    core.push.send((2, 2, Vec::new())).unwrap();
    let again = loop {
        if let Seen::Attach(params) = core.next() { break params }
    };
    assert_eq!(again["terminal"], "t1");
    core.push.send((3, 2, Vec::new())).unwrap();
    std::thread::sleep(Duration::from_millis(200));
    core.set_visible(false);
    let deadline = Instant::now() + REATTACH_EVERY + Duration::from_millis(1000);
    while let Some(left) = deadline.checked_duration_since(Instant::now()) {
        if let Ok(seen) = core.seen.recv_timeout(left) {
            assert!(!matches!(seen, Seen::Attach(_)), "attached while hidden");
        }
    }
    core.set_visible(true);
    let shown = loop {
        if let Seen::Attach(params) = core.next() { break params }
    };
    assert_eq!(shown["terminal"], "t1", "the same pane comes back");
    core.close();
}

/// When the reattach is refused, the pane says it ended.
#[test]
fn a_refused_reattach_leaves_the_pane_ended() {
    let core = Mock::scripted(json!(["viewer_visibility"]), true, true, true,
        Script { refuse_from: Some(2), ..Script::default() });
    assert!(matches!(core.next(), Seen::Attach(_)));
    core.push.send((2, 2, Vec::new())).unwrap();
    let again = loop {
        if let Seen::Attach(params) = core.next() { break params }
    };
    assert_eq!(again["terminal"], "t1", "tried once");
    let deadline = Instant::now() + Duration::from_secs(5);
    while lock(&core.owner.state).view["status"] != "Terminal stream ended; select a terminal to attach again" {
        assert!(Instant::now() < deadline);
        std::thread::sleep(Duration::from_millis(10));
    }
    core.close();
}

#[test]
fn an_inactive_session_attaches_nothing_until_a_pane_is_picked() {
    let core = Mock::start(json!(["viewer_visibility"]), true, true, false);
    core.quiet(Duration::from_millis(500));
    *lock(&core.owner.focus) = Some(("t2".into(), Instant::now()));
    let Seen::Attach(params) = core.next() else { panic!("attach the pick") };
    assert_eq!(params["terminal"], "t2");
    // Closed only once the attach was answered: closing while it waits
    // for its reply ends the session before there is a channel to detach.
    let deadline = Instant::now() + Duration::from_secs(5);
    while lock(&core.owner.state).view["pane_id"] != "t2" {
        assert!(Instant::now() < deadline, "the attach was never answered");
        std::thread::sleep(Duration::from_millis(5));
    }
    assert!(core.close().iter().any(|seen| *seen == Seen::Frame(2, DETACH, Vec::new())));
}

/// A machine switch's candidate on a core that can attach a hidden viewer
/// is hidden before its first focus, and that focus can be queued just
/// before the phone leaves the screen, with its close still waiting to
/// run. Until the phone adopts (shows) it, it claims nothing: the attach
/// says hidden and unfocused, and nothing sizes, shows or focuses the pane.
#[test]
fn a_hidden_switch_candidate_claims_no_pane_before_it_is_shown() {
    let core = Mock::start(json!(FOCUS_CORE), true, false, false);
    reviewer_wait(|| lock(&core.owner.state).view["features"]["viewer_visibility"] == true);
    core.quiet(Duration::from_millis(300));
    // The switch's focus, queued just before the pause; the close is held.
    *lock(&core.owner.focus) = Some(("t2".into(), Instant::now()));
    let Seen::Attach(params) = core.next() else { panic!("a hidden attach") };
    assert_eq!(params["terminal"], "t2");
    assert_eq!(params["visible"], false);
    assert_eq!(params["focused"], false);
    // No RESIZE, VISIBILITY or WINDOW_FOCUS while it is hidden.
    core.quiet(Duration::from_millis(500));
    core.close();
}

// t21s's probes from the #27 review (gpui-pr27-artifacts), kept as regression tests.
fn reviewer_wait(mut done: impl FnMut() -> bool) {
    let until = Instant::now() + Duration::from_secs(5);
    while !done() {
        assert!(Instant::now() < until, "fixture condition timed out");
        std::thread::sleep(Duration::from_millis(5));
    }
}

fn reviewer_attach(core: &Mock) -> Value {
    loop {
        if let Seen::Attach(params) = core.next() { return params; }
    }
}

#[test]
fn reviewer_downgrade_echo_is_sticky_across_close_and_switch() {
    let _serial = crate::remote::departed_test_lock();
    let core = Mock::scripted(json!(["viewer_visibility", "resize_history"]), true, true, true,
        Script { echo: true, echo_until: Some(1), ..Script::default() });
    assert_eq!(reviewer_attach(&core)["resize_history"], 1000);
    reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
    core.push.send((2, 2, br#"{"reason":"relay_overflow"}"#.to_vec())).unwrap();
    assert_eq!(reviewer_attach(&core)["resize_history"], 1000);
    reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
    *lock(&core.owner.focus) = Some(("t2".into(), Instant::now()));
    let third = reviewer_attach(&core);
    assert_eq!(third["terminal"], "t2");
    assert!(third.get("resize_history").is_none(), "downgrade must disable later requests");
    reviewer_wait(|| lock(&core.owner.state).view["pane_id"] == "t2");
    core.close();
}

#[test]
fn reviewer_a_user_switch_cancels_the_owed_reattach() {
    let _serial = crate::remote::departed_test_lock();
    let core = Mock::start(json!(["viewer_visibility"]), true, true, true);
    reviewer_attach(&core);
    core.push.send((2, 2, Vec::new())).unwrap();
    reviewer_attach(&core);
    reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
    core.push.send((3, 2, Vec::new())).unwrap();
    reviewer_wait(|| lock(&core.owner.state).terminal.is_none());
    *lock(&core.owner.focus) = Some(("t2".into(), Instant::now()));
    assert_eq!(reviewer_attach(&core)["terminal"], "t2");
    reviewer_wait(|| lock(&core.owner.state).view["pane_id"] == "t2");
    let until = Instant::now() + REATTACH_EVERY + Duration::from_millis(500);
    while let Some(left) = until.checked_duration_since(Instant::now()) {
        if let Ok(seen) = core.seen.recv_timeout(left) {
            assert!(!matches!(seen, Seen::Attach(_)), "unexpected old-pane reattach: {seen:?}");
        }
    }
    core.close();
}

#[test]
fn reviewer_hidden_user_pick_wins_over_the_owed_reattach() {
    let _serial = crate::remote::departed_test_lock();
    let core = Mock::start(json!([]), false, true, true);
    reviewer_attach(&core);
    core.push.send((2, 2, Vec::new())).unwrap();
    reviewer_attach(&core);
    reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
    core.push.send((3, 2, Vec::new())).unwrap();
    reviewer_wait(|| lock(&core.owner.state).terminal.is_none());
    core.set_visible(false);
    loop {
        if core.next() == Seen::Frame(3, DETACH, Vec::new()) { break; }
    }
    *lock(&core.owner.focus) = Some(("t2".into(), Instant::now()));
    reviewer_wait(|| lock(&core.owner.focus).is_none());
    let until = Instant::now() + REATTACH_EVERY + Duration::from_millis(500);
    while let Some(left) = until.checked_duration_since(Instant::now()) {
        if let Ok(seen) = core.seen.recv_timeout(left) {
            assert!(!matches!(seen, Seen::Attach(_)), "attached while hidden");
        }
    }
    core.set_visible(true);
    let shown = reviewer_attach(&core);
    core.close();
    assert_eq!(shown["terminal"], "t2", "the user's newer parked pick must win");
}

#[test]
fn reviewer_close_on_alt_screen_retains_main_history() {
    let core = Mock::scripted(json!(["viewer_visibility", "resize_history"]), true, true, true,
        Script { echo: true, resizes: true, ..Script::default() });
    reviewer_attach(&core);
    reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
    let first = lock(&core.owner.state).terminal.as_ref().unwrap().clone();
    let all: Vec<String> = (0..50).map(|n| format!("row {n:03}")).collect();
    let paint = core_paint(&all[..40], &all[40..], 40);
    core.push.send((2, 0, paint)).unwrap();
    reviewer_wait(|| first.screen_text().contains("row 049"));
    let rows = |p: &gpui_rio::Session| all_rows(p)
        .into_iter().filter(|s| !s.is_empty()).collect::<Vec<_>>();
    assert_eq!(rows(&first), all, "fixture starts with all main rows");
    core.push.send((2, 0, b"\x1b[?1049h\x1b[H\x1b[2JALT before close".to_vec())).unwrap();
    reviewer_wait(|| first.screen_text().contains("ALT before close"));
    core.push.send((2, 2, br#"{"reason":"relay_overflow"}"#.to_vec())).unwrap();
    let reattach = reviewer_attach(&core);
    eprintln!("automatic reattach parameters: {reattach}");
    reviewer_wait(|| lock(&core.owner.state).terminal.as_ref().is_some_and(|p| !Arc::ptr_eq(p, &first)));
    let second = lock(&core.owner.state).terminal.as_ref().unwrap().clone();
    // A fresh attach on the alternate screen has no history in its
    // first paint. No `resumed` loss is recorded by the owner, so exit
    // from alt has only the program's screen, not a history repair.
    let mut alt = core_paint(&[], &[], 40);
    alt.extend_from_slice(b"\x1b[?1049h\x1b[H\x1b[2JALT after reattach");
    core.push.send((3, 0, alt)).unwrap();
    reviewer_wait(|| second.screen_text().contains("ALT after reattach"));
    // The owner contract (#88): this resumed, opted-in stream owes a
    // whole history replacement on its return to the main screen.
    let main = owner_main_paint(&reattach, &all[..40], &all[40..], 40);
    core.push.send((3, 0, main)).unwrap();
    reviewer_wait(|| second.screen_text().contains("row 049"));
    let got = rows(&second);
    core.close();
    assert_eq!(got, all, "main history held before a stream CLOSE must survive reattach on alt");
}

#[test]
fn reviewer_user_closed_pane_is_never_revived_or_started() {
    let core = Mock::start(json!(["viewer_visibility"]), true, true, true);
    reviewer_attach(&core);
    core.push.send((2, 2, Vec::new())).unwrap();
    reviewer_attach(&core);
    reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
    core.push.send((3, 2, Vec::new())).unwrap();
    reviewer_wait(|| lock(&core.owner.state).terminal.is_none());
    let (tx, rx) = mpsc::sync_channel(1);
    core.owner.commands.send(Operation::Action("pane.close".into(), tx, None, core.owner.input.ticket().unwrap())).unwrap();
    assert!(rx.recv_timeout(Duration::from_secs(5)).unwrap().is_ok());
    // Current code still attempts the pending attach, but the owner's
    // finished/missing rejection must leave the pane ended. No run/start
    // RPC is supported by this mock: either would panic the test.
    assert_eq!(reviewer_attach(&core)["terminal"], "t1");
    reviewer_wait(|| lock(&core.owner.state).view["status"] == "Terminal stream ended; select a terminal to attach again");
    assert!(lock(&core.owner.state).terminal.is_none());
    let until = Instant::now() + REATTACH_EVERY + Duration::from_millis(500);
    while let Some(left) = until.checked_duration_since(Instant::now()) {
        if let Ok(seen) = core.seen.recv_timeout(left) {
            assert!(!matches!(seen, Seen::Attach(_)), "reattempt after closed-pane refusal");
        }
    }
    core.close();
}

/// What a #88 owner sends a stream when its program is (back) on the main
/// screen: to a `resumed` attach that asked `resize_history`, the one
/// whole history replacement it owes (CAN, reset, ESC[3J, history,
/// screen); otherwise the screen only.
fn owner_main_paint(request: &Value, history: &[String], screen: &[String], rows: usize) -> Vec<u8> {
    if request["resumed"] == true && request["resize_history"].as_u64().unwrap_or(0) > 0 {
        core_resize_paint(history, screen, rows)
    } else {
        core_paint(&[], screen, rows)
    }
}

/// #27 (t21s's reviews, t1jf's decision): the reattach of a pane whose
/// stream the core ended is `resumed` with `resize_history`, also when it
/// was put off while hidden on a path without visibility frames (parked)
/// and made when shown; the owner's replacement on the return to the main
/// screen then gives back every row.
#[test]
fn a_parked_reattach_shown_later_is_resumed_and_gets_the_history_back() {
    let core = Mock::scripted(json!(["resize_history"]), false, true, true,
        Script { echo: true, resizes: true, ..Script::default() });
    reviewer_attach(&core);
    reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
    let first = lock(&core.owner.state).terminal.clone().unwrap();
    let all: Vec<String> = (0..50).map(|n| format!("row {n:03}")).collect();
    core.push.send((2, 0, core_paint(&all[..40], &all[40..], 40))).unwrap();
    reviewer_wait(|| first.screen_text().contains("row 049"));
    core.push.send((2, 0, b"\x1b[?1049h\x1b[H\x1b[2JALT".to_vec())).unwrap();
    reviewer_wait(|| first.screen_text().contains("ALT"));
    // Ended, reattached at once, then ended again within 5 s.
    core.push.send((2, 2, Vec::new())).unwrap();
    let again = reviewer_attach(&core);
    assert_eq!((again["resumed"].clone(), again["resize_history"].clone()), (json!(true), json!(1000)));
    reviewer_wait(|| lock(&core.owner.state).terminal.as_ref().is_some_and(|p| !Arc::ptr_eq(p, &first)));
    core.push.send((3, 2, Vec::new())).unwrap();
    reviewer_wait(|| lock(&core.owner.state).terminal.is_none());
    core.set_visible(false);
    let until = Instant::now() + REATTACH_EVERY + Duration::from_millis(500);
    while let Some(left) = until.checked_duration_since(Instant::now()) {
        if let Ok(seen) = core.seen.recv_timeout(left) {
            assert!(!matches!(seen, Seen::Attach(_)), "attached while hidden");
        }
    }
    core.set_visible(true);
    let shown = reviewer_attach(&core);
    assert_eq!(shown["terminal"], "t1");
    assert_eq!(shown["resumed"], true, "still the reattach after park and show");
    reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
    let third = lock(&core.owner.state).terminal.clone().unwrap();
    let mut alt = core_paint(&[], &[], 40);
    alt.extend_from_slice(b"\x1b[?1049h\x1b[H\x1b[2JALT again");
    core.push.send((4, 0, alt)).unwrap();
    reviewer_wait(|| third.screen_text().contains("ALT again"));
    core.push.send((4, 0, owner_main_paint(&shown, &all[..40], &all[40..], 40))).unwrap();
    reviewer_wait(|| third.screen_text().contains("row 049"));
    let rows: Vec<String> = all_rows(&third).into_iter().filter(|s| !s.is_empty()).collect();
    core.close();
    assert_eq!(rows, all);
}

/// (B), documented: where the path does not confirm `resize_history` (an
/// old owner or relay, a downgrade), the reattach is an ordinary attach
/// asking the attach's history. On the main screen that history comes
/// back (some rows maybe twice, none lost). On the alternate screen an
/// old owner sends none, so on the return to main the old main history is
/// gone: the same as before #27 on such paths.
#[test]
fn without_resize_history_the_reattach_is_ordinary() {
    let all: Vec<String> = (0..50).map(|n| format!("row {n:03}")).collect();
    for on_alt in [false, true] {
        let core = Mock::scripted(json!(["viewer_visibility"]), true, true, true,
            Script { resizes: true, ..Script::default() });
        reviewer_attach(&core);
        reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
        let first = lock(&core.owner.state).terminal.clone().unwrap();
        core.push.send((2, 0, core_paint(&all[..40], &all[40..], 40))).unwrap();
        reviewer_wait(|| first.screen_text().contains("row 049"));
        if on_alt {
            core.push.send((2, 0, b"\x1b[?1049h\x1b[H\x1b[2JALT".to_vec())).unwrap();
            reviewer_wait(|| first.screen_text().contains("ALT"));
        }
        core.push.send((2, 2, Vec::new())).unwrap();
        let again = reviewer_attach(&core);
        assert!(again.get("resumed").is_none() && again.get("resize_history").is_none());
        assert_eq!(again["history"], 1000, "never history 0: the core sends what it has");
        reviewer_wait(|| lock(&core.owner.state).terminal.as_ref().is_some_and(|p| !Arc::ptr_eq(p, &first)));
        let second = lock(&core.owner.state).terminal.clone().unwrap();
        if on_alt {
            // The old owner's attach paint on the alternate screen: no history.
            let mut alt = core_paint(&[], &[], 40);
            alt.extend_from_slice(b"\x1b[?1049h\x1b[H\x1b[2JALT again");
            core.push.send((3, 0, alt)).unwrap();
            reviewer_wait(|| second.screen_text().contains("ALT again"));
            core.push.send((3, 0, owner_main_paint(&again, &all[..40], &all[40..], 40))).unwrap();
        } else {
            core.push.send((3, 0, core_paint(&all[..40], &all[40..], 40))).unwrap();
        }
        reviewer_wait(|| second.screen_text().contains("row 049"));
        let rows: Vec<String> = all_rows(&second).into_iter().filter(|s| !s.is_empty()).collect();
        core.close();
        if on_alt {
            assert_eq!(rows, all[40..].to_vec(), "documented: the old main history is not brought back");
        } else {
            assert_eq!(rows, all, "the attach's own history brings every row back");
        }
    }
}

/// t21s, #27 at ea56f49: a pick the core refuses must not use up the
/// previous pane's owed replacement; the fallback to it is `resumed`.
#[test]
fn reviewer_refused_pick_keeps_the_previous_panes_resume_debt() {
    let _serial = crate::remote::departed_test_lock();
    let core = Mock::scripted(json!(["viewer_visibility", "resize_history"]), true, true, true,
        Script { echo: true, resizes: true, ..Script::default() });
    reviewer_attach(&core);
    reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
    // First CLOSE establishes the cooldown for the next CLOSE.
    core.push.send((2, 2, Vec::new())).unwrap();
    let again = reviewer_attach(&core);
    assert_eq!(again["resumed"], true);
    reviewer_wait(|| lock(&core.owner.state).terminal.is_some());
    let previous = lock(&core.owner.state).terminal.as_ref().unwrap().clone();
    let all: Vec<String> = (0..50).map(|n| format!("row {n:03}")).collect();
    core.push.send((3, 0, owner_main_paint(&again, &all[..40], &all[40..], 40))).unwrap();
    reviewer_wait(|| previous.screen_text().contains("row 049"));
    core.push.send((3, 0, b"\x1b[?1049h\x1b[H\x1b[2JALT".to_vec())).unwrap();
    reviewer_wait(|| previous.screen_text().contains("ALT"));
    core.push.send((3, 2, Vec::new())).unwrap();
    reviewer_wait(|| lock(&core.owner.state).terminal.is_none());
    // A stale pane pick fails; the normal connection loop falls back to t1.
    *lock(&core.owner.focus) = Some(("gone".into(), Instant::now()));
    assert_eq!(reviewer_attach(&core)["terminal"], "gone");
    let fallback = reviewer_attach(&core);
    assert_eq!(fallback["terminal"], "t1");
    assert_eq!(fallback["resize_history"], 1000);
    eprintln!("fallback after refused pick: {fallback}");
    reviewer_wait(|| lock(&core.owner.state).terminal.as_ref().is_some_and(|p| !Arc::ptr_eq(p, &previous)));
    let pane = lock(&core.owner.state).terminal.as_ref().unwrap().clone();
    let mut alt = core_paint(&[], &[], 40);
    alt.extend_from_slice(b"\x1b[?1049h\x1b[H\x1b[2JALT restored");
    core.push.send((4, 0, alt)).unwrap();
    reviewer_wait(|| pane.screen_text().contains("ALT restored"));
    core.push.send((4, 0, owner_main_paint(&fallback, &all[..40], &all[40..], 40))).unwrap();
    reviewer_wait(|| pane.screen_text().contains("row 049"));
    let got: Vec<String> = all_rows(&pane).into_iter().filter(|s| !s.is_empty()).collect();
    core.close();
    assert_eq!(got, all, "path A fallback to the previous pane still owes its repair");
}
