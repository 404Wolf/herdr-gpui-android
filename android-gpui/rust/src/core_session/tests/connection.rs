//! A session against a mock herdr-core on a socket pair: the handshake, attach, input and held
//! messages, operations, the link's pings and stalls, and the grid's scrollback.

#![allow(clippy::unwrap_used, clippy::expect_used)]
use super::*;
use super::support::*;
use crate::remote::State;
use herdr_remote_transport::CancellationToken;
use std::sync::Mutex;

#[test]
fn core_handshake_attach_credit_input_and_detach_use_only_core_protocol() {
    let (phone, mut core) = UnixStream::pair().unwrap();
    core.set_read_timeout(Some(Duration::from_millis(50)))
        .unwrap();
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
    let (observed, events) = mpsc::sync_channel(2);
    let peer = std::thread::spawn(move || {
        let mut hello = String::new();
        read_hello(&core, &mut hello);
        let hello: Value = serde_json::from_str(&hello).unwrap();
        assert_eq!(hello["method"], "hello");
        assert_eq!(hello["params"], json!({"framed":true,"generation":1}));
        core.write_all(b"{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":{\"generation\":1,\"core\":{\"id\":\"fixture\"},\"framed\":true}}\n").unwrap();
        let mut decoder = Decoder::default();
        // The second doc.get is projects.order (the project switcher's order).
        for expected in [
            "events.subscribe",
            "terminal.list",
            "doc.get",
            "doc.get",
            "terminal.attach",
        ] {
            let request: Value =
                serde_json::from_slice(&frame(&mut core, &mut decoder).bytes).unwrap();
            assert_eq!(request["method"], expected);
            let result = match expected {
                "events.subscribe" => json!({"channel":1,"seq":0,"terminals":[]}),
                "terminal.list" => {
                    json!({"terminals":[{"address":"t1","state":"live","labels":{},"cwd":"/tmp"}]})
                }
                "doc.get" => json!({"value":null,"version":0}),
                _ => {
                    assert_eq!(request["params"]["terminal"], "t1");
                    json!({"channel":2})
                }
            };
            write_frame(
                &mut core,
                0,
                0,
                &serde_json::to_vec(
                    &json!({"jsonrpc":"2.0","id":request["id"],"result":result}),
                )
                .unwrap(),
            )
            .unwrap();
        }
        write_frame(&mut core, 2, 0, b"hello core\r\n").unwrap();
        let credit = frame(&mut core, &mut decoder);
        assert_eq!((credit.channel, credit.kind), (2, 1));
        assert_eq!(credit.bytes, 12u32.to_le_bytes());
        observed.send(()).unwrap();
        let input = frame(&mut core, &mut decoder);
        assert_eq!((input.channel, input.kind), (2, 0));
        assert_eq!(input.bytes, b"x");
        observed.send(()).unwrap();
        // Closing the viewer releases its claim with a DETACH and never
        // requests terminal.kill or server.stop.
        let mut trailing = Vec::new();
        let mut bytes = [0; 4096];
        loop {
            match core.read(&mut bytes) {
                Ok(0) => break,
                Ok(n) => decoder.bytes.extend_from_slice(&bytes[..n]),
                Err(e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                    ) => {}
                Err(_) => break,
            }
            while let Some(frame) = decoder.next().unwrap() {
                trailing.push((frame.channel, frame.kind, frame.bytes));
            }
        }
        assert_eq!(trailing, vec![(2, DETACH, Vec::new())]);
    });
    events.recv_timeout(Duration::from_secs(5)).unwrap();
    let terminal = lock(&owner.state).terminal.clone().unwrap();
    assert!(terminal.type_text("x"));
    events.recv_timeout(Duration::from_secs(5)).unwrap();
    owner.cancel.cancel();
    assert!(runtime.join().unwrap().is_ok());
    peer.join().unwrap();
}
/// Stage 1's one-tap send: a held message is typed only into the attach
/// that was on screen at the tap, after its first paint, as one paste
/// then Enter; a stale or unpainted attach gets nothing (E5, E7, E14).
#[test]
fn a_held_message_is_typed_only_into_the_painted_attach_it_was_tapped_over() {
    use crate::remote::{Typed, compose_on};
    let fixture = HeldFixture::start(json!({}));
    let attach = fixture.attach();
    let wait = Duration::from_secs(5);
    // Attached but not painted yet: nothing is typed.
    assert_eq!(compose_on(&fixture.owner, attach, "too early", wait), Typed::Unwritten);
    fixture.paint(b"$ ", "$");
    // Another attach than the one on screen (an older tap): nothing is typed.
    assert_eq!(compose_on(&fixture.owner, attach + 1, "stale tap", wait), Typed::Unwritten);
    assert_eq!(compose_on(&fixture.owner, 0, "no attach", wait), Typed::Unwritten);
    // The attach on screen: one paste, then Enter, in that order.
    assert_eq!(compose_on(&fixture.owner, attach, "go\nnow", wait), Typed::Written);
    assert_eq!(fixture.next().1, b"go\rnow");
    assert_eq!(fixture.next().1, b"\r");
    // Nothing else was typed: not the early tap, not the stale ones.
    let owner = fixture.owner.clone();
    fixture.finish();
    // The session is gone: a later tap writes nothing.
    assert_eq!(compose_on(&owner, attach, "after the end", wait), Typed::Unwritten);
}
/// Antigravity's prompt with bracketed paste on and this status line.
const AGY_INSERT: &[u8] = b"\x1b[?2004h\xe2\x97\x8f Done.\r\n\r\n> \r\n\r\n-- INSERT --  ? for shortcuts   auto \xc2\xb7 Gemini";
const AGY_INSERT_KITTY: &[u8] = b"\x1b[>1u\x1b[H\x1b[2J\xe2\x97\x8f Done again.\r\n\r\n> \r\n\r\n-- INSERT --  ? for shortcuts";
const AGY_NORMAL: &[u8] = b"\x1b[?2004h\x1b[H\x1b[2J\xe2\x97\x8f Idle.\r\n\r\n> \r\n\r\n? for shortcuts   auto \xc2\xb7 Gemini";
/// Antigravity, Insert mode or Normal: the held message is pasted and
/// submitted with Ctrl+Enter, in the same write, encoded for the keyboard
/// mode it asked for. No Escape, whatever the screen shows: in Normal
/// mode while a turn runs Escape would cancel it. A multiline message
/// stays one bracketed paste, its line breaks inside it.
#[test]
fn a_held_message_to_antigravity_is_submitted_with_ctrl_enter_in_either_mode() {
    use crate::remote::{Typed, compose_on};
    let fixture = HeldFixture::start(json!({"agent.kind":"agy"}));
    let attach = fixture.attach();
    let wait = Duration::from_secs(5);
    fixture.paint(AGY_INSERT, "-- INSERT --");
    assert_eq!(compose_on(&fixture.owner, attach, "fix the tests", wait), Typed::Written);
    assert_eq!(fixture.next().1, b"\x1b[200~fix the tests\x1b[201~");
    assert_eq!(fixture.next().1, b"\x1b[27;5;13~");
    fixture.paint(AGY_NORMAL, "Idle.");
    assert_eq!(compose_on(&fixture.owner, attach, "a\nb", wait), Typed::Written);
    assert_eq!(fixture.next().1, b"\x1b[200~a\rb\x1b[201~");
    assert_eq!(fixture.next().1, b"\x1b[27;5;13~");
    // Under the kitty keyboard protocol: CSI 13;5u.
    fixture.paint(AGY_INSERT_KITTY, "again");
    assert_eq!(compose_on(&fixture.owner, attach, "one\ntwo\nthree", wait), Typed::Written);
    assert_eq!(fixture.next().1, b"\x1b[200~one\rtwo\rthree\x1b[201~");
    assert_eq!(fixture.next().1, b"\x1b[13;5u");
    fixture.finish();
}
/// The composer's Enter button and its message, through the same input
/// path as a tap: the submit key of the agent on screen, encoded for its
/// keyboard mode (Antigravity's Ctrl+Enter), never a raw Enter there; a
/// raw Enter key stays Enter.
#[test]
fn the_composer_enter_button_presses_the_agents_submit_key() {
    use crate::remote::input_on;
    let fixture = HeldFixture::start_terminal(json!({"labels":{},"status":{"app":"antigravity","state":"idle"}}));
    fixture.paint(AGY_NORMAL, "Idle.");
    let owner = fixture.owner.clone();
    let queued = |raw: &str| input_on(&owner, "t1", raw).unwrap();
    assert_eq!(queued(r#"{"type":"enter"}"#), r#"{"queued":true}"#);
    assert_eq!(fixture.next().1, b"\x1b[27;5;13~");
    assert_eq!(queued(r#"{"type":"keys","keys":["enter"]}"#), r#"{"queued":true}"#);
    assert_eq!(fixture.next().1, b"\r");
    fixture.paint(AGY_INSERT_KITTY, "again");
    assert_eq!(queued(r#"{"type":"enter"}"#), r#"{"queued":true}"#);
    assert_eq!(fixture.next().1, b"\x1b[13;5u");
    assert!(matches!(input_on(&owner, "t2", r#"{"type":"enter"}"#), Err(Error::StaleTarget)));
    fixture.finish();
}
/// A composer Send or Enter names the pane and attach it was tapped for:
/// written there, and refused (not failed, nothing written) once another
/// pane or attach is on screen, whatever the pump thinks is shown: the
/// owner is the one decision, in both directions of a Java/native pane
/// mismatch.
#[test]
fn an_owned_composer_command_is_written_only_into_its_attach() {
    use crate::remote::input_on;
    let fixture = HeldFixture::start_terminal(json!({"labels":{},"status":{"app":"antigravity","state":"idle"}}));
    fixture.paint(AGY_NORMAL, "Idle.");
    let owner = fixture.owner.clone();
    let attach = fixture.attach();
    // `shown` is the pane Java believes is on screen; native shows t1.
    let owned = |shown: &str, pane: &str, attach: u64| {
        input_on(&owner, shown, &format!(r#"{{"type":"compose","text":"hi","owner":{{"pane":"{pane}","attach":{attach}}}}}"#))
            .unwrap()
    };
    let stale = r#"{"queued":false,"why":"stale"}"#;
    assert_eq!(owned("t1", "t2", attach), stale, "another pane");
    assert_eq!(owned("t2", "t2", attach), stale, "Java already moved to the owner's pane; native has not");
    assert_eq!(owned("t1", "t1", attach + 1), stale, "another attach");
    let enter = format!(r#"{{"type":"enter","owner":{{"pane":"t1","attach":{}}}}}"#, attach + 1);
    assert_eq!(input_on(&owner, "t1", &enter).unwrap(), stale);
    // Java moved on to t2 (a pick still on its way); native still shows the owner's attach.
    assert_eq!(owned("t2", "t1", attach), r#"{"queued":true}"#);
    // The refused ones wrote nothing: the first frame is the owned message, pasted.
    assert_eq!(fixture.next().1, b"\x1b[200~hi\x1b[201~");
    assert_eq!(fixture.next().1, b"\x1b[27;5;13~", "its agent's submit key");
    fixture.finish();
}
/// The send-now key after a flush is written only while its intent
/// holds where it is written: the attach tapped over is still on screen,
/// its pane still runs that agent, still working, before the deadline.
/// The session thread checks again right before the write, so a pane
/// switch, a turn's end or the deadline after the key was queued drops it.
#[test]
fn the_send_now_key_is_written_only_while_its_intent_holds_at_the_write() {
    use crate::provider::{Key, Provider};
    use crate::remote::{Compose, SendNow, Typed, press_on};
    let fixture = HeldFixture::start_terminal(json!({"labels":{},"status":{"app":"antigravity","state":"working"}}));
    let owner = fixture.owner.clone();
    let attach = fixture.attach();
    let wait = Duration::from_secs(5);
    let agy = || SendNow { provider: Provider::Antigravity, until: Instant::now() + Duration::from_secs(2) };
    assert_eq!(press_on(&owner, attach, Key::AltM, agy(), wait), Typed::Unwritten, "not painted yet");
    fixture.paint(AGY_NORMAL, "Idle.");
    assert_eq!(press_on(&owner, attach + 1, Key::AltM, agy(), wait), Typed::Unwritten, "another attach");
    assert_eq!(press_on(&owner, 0, Key::AltM, agy(), wait), Typed::Unwritten);
    let claude = SendNow { provider: Provider::ClaudeCode, until: Instant::now() + Duration::from_secs(2) };
    assert_eq!(press_on(&owner, attach, Key::CtrlEnter, claude, wait), Typed::Unwritten, "another agent");
    let expired = SendNow { provider: Provider::Antigravity, until: Instant::now() };
    assert_eq!(press_on(&owner, attach, Key::AltM, expired, wait), Typed::Unwritten, "expired");
    assert_eq!(press_on(&owner, attach, Key::AltM, agy(), wait), Typed::Written);
    assert_eq!(fixture.next().1, b"\x1bm");
    // Encoded while it held; by the write the projection moved on.
    let write = |compose: Compose| {
        let (tx, rx) = mpsc::sync_channel(1);
        owner.commands.try_send(Operation::Compose(compose, tx)).unwrap();
        rx.recv_timeout(wait).unwrap()
    };
    let key = || vec![b"\x1bm".to_vec()];
    let ticket = owner.input.ticket().unwrap();
    let soon = || Instant::now() + wait;
    let set = |field: &str, value: Value| {
        let mut state = lock(&owner.state);
        match field {
            "pane_id" => state.view["pane_id"] = value,
            _ => state.view["panes"][0][field] = value,
        }
    };
    set("status", json!("idle"));
    assert_eq!(write(Compose { attach, parts: key(), only_if: Some(agy()), ticket, start_by: soon() }), Typed::Unwritten, "the turn ended");
    set("status", json!("working"));
    set("provider", json!("claude-code"));
    assert_eq!(write(Compose { attach, parts: key(), only_if: Some(agy()), ticket, start_by: soon() }), Typed::Unwritten, "another agent now");
    set("provider", json!("antigravity"));
    set("pane_id", json!("t9"));
    assert_eq!(write(Compose { attach, parts: key(), only_if: Some(agy()), ticket, start_by: soon() }), Typed::Unwritten, "another pane focused");
    set("pane_id", json!("t1"));
    assert_eq!(write(Compose { attach: attach + 1, parts: key(), only_if: Some(agy()), ticket, start_by: soon() }), Typed::Unwritten, "attach switched");
    let expired = SendNow { provider: Provider::Antigravity, until: Instant::now() };
    assert_eq!(write(Compose { attach, parts: key(), only_if: Some(expired), ticket, start_by: soon() }), Typed::Unwritten, "expired in the queue");
    let late = Instant::now();
    assert_eq!(write(Compose { attach, parts: key(), only_if: Some(agy()), ticket, start_by: late }), Typed::Unwritten, "its caller stopped waiting");
    // Under the kitty keyboard protocol: CSI 109;3u.
    fixture.paint(AGY_INSERT_KITTY, "again");
    assert_eq!(press_on(&owner, attach, Key::AltM, agy(), wait), Typed::Written);
    assert_eq!(fixture.next().1, b"\x1b[109;3u");
    // Nothing else reached the terminal: each key exactly once.
    fixture.finish();
}
/// Review of PR #135: input carries the input epoch it was admitted in.
/// A send-now press, a held message, keys and an action admitted while
/// the link was live, and run after the phone closed its input (the link
/// in doubt, or parked), write nothing, even once the phone opened it
/// again; nothing new is admitted while it is closed.
#[test]
fn input_admitted_before_a_close_never_runs_even_after_a_reopen() {
    use crate::provider::{Key, Provider};
    use crate::remote::{Compose, SendNow, Typed, compose_on, press_on};
    let fixture = HeldFixture::start_terminal(json!({"labels":{},"status":{"app":"antigravity","state":"working"}}));
    let owner = fixture.owner.clone();
    let attach = fixture.attach();
    let wait = Duration::from_secs(5);
    fixture.paint(AGY_NORMAL, "Idle.");
    let before = owner.input.ticket().unwrap();
    owner.set_input_for_test(false);
    let agy = SendNow { provider: Provider::Antigravity, until: Instant::now() + Duration::from_secs(5) };
    assert_eq!(press_on(&owner, attach, Key::AltM, agy, wait), Typed::Unwritten);
    assert_eq!(compose_on(&owner, attach, "hello", wait), Typed::Unwritten);
    assert!(owner.input.ticket().is_none(), "nothing is admitted while closed");
    owner.set_input_for_test(true);
    assert_ne!(owner.input.ticket(), Some(before), "the reopen is a new epoch");
    // Admitted before the close, run after the reopen.
    let (tx, rx) = mpsc::sync_channel(1);
    let start_by = Instant::now() + wait;
    let held = Compose { attach, parts: vec![b"hello".to_vec(), b"\r".to_vec()], only_if: None, ticket: before, start_by };
    owner.commands.try_send(Operation::Compose(held, tx)).unwrap();
    assert_eq!(rx.recv_timeout(wait).unwrap(), Typed::Unwritten);
    owner.commands.try_send(Operation::Input(2, before, b"typed".to_vec())).unwrap();
    let (tx, rx) = mpsc::sync_channel(1);
    owner.commands.try_send(Operation::Action("tab.new".into(), tx, None, before)).unwrap();
    assert!(matches!(rx.recv_timeout(wait).unwrap(), Err(Error::InputClosed)));
    // This epoch's input goes, and only it.
    owner.commands.try_send(Operation::Input(2, owner.input.ticket().unwrap(), b"after".to_vec())).unwrap();
    assert_eq!(fixture.next().1, b"after");
    fixture.finish();
}
/// Review of PR #135: the gate is read before each part of a held
/// message. Closed while the paste is being written, the submit key never
/// goes, and the message is Unsure (the paste may sit in the input box),
/// never Written; closed before the paste, nothing goes and it is Unwritten.
#[test]
fn a_close_between_the_paste_and_the_submit_stops_the_submit_and_is_unsure() {
    use crate::remote::{Compose, Typed};
    /// A stream that closes the phone's input as it takes each write.
    struct Closing<'a> {
        owner: &'a Session,
        taken: Vec<u8>,
    }
    impl Write for Closing<'_> {
        fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
            self.taken.extend_from_slice(bytes);
            self.owner.set_input_for_test(false);
            Ok(bytes.len())
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }
    let (commands, _rx) = mpsc::sync_channel(1);
    let owner = operation_owner(commands);
    lock(&owner.state).render_id = 7;
    let compose = Compose {
        attach: 7,
        parts: vec![b"paste".to_vec(), b"\r".to_vec()],
        only_if: None,
        ticket: owner.input.ticket().unwrap(),
        start_by: Instant::now() + Duration::from_secs(5),
    };
    let mut stream = Closing { owner: &owner, taken: Vec::new() };
    let (typed, written) = write_parts(&mut stream, 2, &compose.parts, || compose_holds(&owner, &compose));
    assert!(written.is_ok());
    assert_eq!(typed, Typed::Unsure);
    let mut decoder = Decoder { bytes: stream.taken };
    assert_eq!(decoder.next().unwrap().unwrap().bytes, b"paste");
    assert!(decoder.next().unwrap().is_none(), "the submit went after the close");
    // Opened again, the same message is still of the closed epoch: nothing goes.
    owner.set_input_for_test(true);
    let mut stream = Closing { owner: &owner, taken: Vec::new() };
    let (typed, written) = write_parts(&mut stream, 2, &compose.parts, || compose_holds(&owner, &compose));
    assert!(written.is_ok());
    assert_eq!(typed, Typed::Unwritten);
    assert!(stream.taken.is_empty());
}
/// A held message is Written only once herdr-core has read it: the ping
/// sent after its bytes came back. Bytes the phone's buffers took and no
/// answer to are Unsure, never Written.
#[test]
fn a_held_message_is_written_only_once_the_core_answers_the_ping_after_it() {
    use crate::remote::{Typed, compose_on};
    let fixture = HeldFixture::start(json!({"agent.kind":"claude"}));
    let attach = fixture.attach();
    fixture.paint(AGY_INSERT, "-- INSERT --");
    fixture.mute.store(true, Ordering::SeqCst);
    assert_eq!(compose_on(&fixture.owner, attach, "one", Duration::from_secs(2)), Typed::Unsure);
    assert_eq!(fixture.next().1, b"\x1b[200~one\x1b[201~");
    assert_eq!(fixture.next().1, b"\r");
    fixture.mute.store(false, Ordering::SeqCst);
    assert_eq!(compose_on(&fixture.owner, attach, "two", Duration::from_secs(5)), Typed::Written);
    assert_eq!(fixture.next().1, b"\x1b[200~two\x1b[201~");
    assert_eq!(fixture.next().1, b"\r");
    fixture.finish();
}
/// The same screen in another agent's pane: paste and Enter, never Escape.
#[test]
fn a_held_message_to_claude_or_codex_is_pasted_and_entered_whatever_the_screen_shows() {
    use crate::remote::{Typed, compose_on};
    for kind in ["claude", "codex"] {
        let fixture = HeldFixture::start(json!({"agent.kind":kind}));
        let attach = fixture.attach();
        fixture.paint(AGY_INSERT, "-- INSERT --");
        assert_eq!(compose_on(&fixture.owner, attach, "x\ny", Duration::from_secs(5)), Typed::Written);
        assert_eq!(fixture.next().1, b"\x1b[200~x\ry\x1b[201~", "{kind}");
        assert_eq!(fixture.next().1, b"\r", "{kind}");
        fixture.finish();
    }
}
#[test]
fn a_coalesced_attach_reply_initial_resize_and_paint_are_all_applied_without_echo() {
    let (phone, mut core) = UnixStream::pair().unwrap();
    core.set_read_timeout(Some(Duration::from_millis(50))).unwrap();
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
    let (observed, events) = mpsc::sync_channel(2);
    let peer = std::thread::spawn(move || {
        let mut hello = String::new();
        read_hello(&core, &mut hello);
        core.write_all(b"{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":{\"generation\":1,\"core\":{\"id\":\"fixture\"},\"framed\":true}}\n").unwrap();
        let mut decoder = Decoder::default();
        // The second doc.get is projects.order (the project switcher's order).
        for expected in ["events.subscribe", "terminal.list", "doc.get", "doc.get", "terminal.attach"] {
            let request: Value = serde_json::from_slice(&frame(&mut core, &mut decoder).bytes).unwrap();
            assert_eq!(request["method"], expected);
            let result = match expected {
                "events.subscribe" => json!({"channel":1,"seq":0,"terminals":[]}),
                "terminal.list" => json!({"terminals":[{"address":"t1","state":"live","labels":{},"cwd":"/tmp"}]}),
                "doc.get" => json!({"value":null,"version":0}),
                _ => {
                    assert_eq!(request["params"]["resize_notifications"], true);
                    json!({"channel":2,"resize_notifications":true,"terminal":{"cols":100,"rows":30}})
                }
            };
            let mut bytes = Vec::new();
            write_frame(&mut bytes, 0, 0,
                &serde_json::to_vec(&json!({"jsonrpc":"2.0","id":request["id"],"result":result})).unwrap()).unwrap();
            if expected == "terminal.attach" {
                // The initial RESIZE (always sent, even at the same size) and the
                // first paint, coalesced with the reply into ONE write.
                let mut size = Vec::from(100u16.to_le_bytes());
                size.extend(30u16.to_le_bytes());
                write_frame(&mut bytes, 2, 3, &size).unwrap();
                write_frame(&mut bytes, 2, 0, b"hello core\r\n").unwrap();
            }
            core.write_all(&bytes).unwrap();
        }
        // The paint arrived (it is credited), and the phone sent no RESIZE back.
        let credit = frame(&mut core, &mut decoder);
        assert_eq!((credit.channel, credit.kind), (2, 1));
        assert_eq!(credit.bytes, 12u32.to_le_bytes());
        observed.send(()).unwrap();
        let until = Instant::now() + Duration::from_millis(300);
        while Instant::now() < until {
            let mut bytes = [0; 4096];
            match core.read(&mut bytes) {
                Ok(0) => break,
                Ok(n) => decoder.bytes.extend_from_slice(&bytes[..n]),
                Err(_) => {}
            }
            while let Some(frame) = decoder.next().unwrap() {
                assert_ne!(frame.kind, 3, "the phone echoed a resize");
            }
        }
        observed.send(()).unwrap();
        // Stay connected until the phone closes, as a core would.
        let mut byte = [0];
        loop {
            match core.read(&mut byte) {
                Ok(0) => break,
                Ok(_) => {}
                Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {}
                Err(_) => break,
            }
        }
    });
    events.recv_timeout(Duration::from_secs(5)).unwrap();
    let terminal = lock(&owner.state).terminal.clone().unwrap();
    assert!(terminal.negotiated());
    assert_eq!(terminal.grid_size(), (100, 30));
    let deadline = Instant::now() + Duration::from_secs(2);
    while !terminal.screen_text().contains("hello core") {
        assert!(Instant::now() < deadline, "the coalesced paint was lost");
        std::thread::sleep(Duration::from_millis(10));
    }
    events.recv_timeout(Duration::from_secs(5)).unwrap();
    owner.cancel.cancel();
    assert!(runtime.join().unwrap().is_ok());
    peer.join().unwrap();
}
/// Runs the phone's core session against a fixture core that answers each
/// request with `answer(method, params, nth call of that method)`, asks for
/// one Start Deacon, and returns the reply and every method the core saw.
fn start_deacon_against(
    answer: impl Fn(&str, &Value, usize) -> std::result::Result<Value, &'static str> + Send + 'static,
) -> (Result<String>, Vec<(String, Value)>) {
    action_against(r#"{"op":"deacon.start","name":"laptop"}"#, answer)
}

/// Runs one phone action against a scripted core; returns its reply and
/// every request the core saw, in order.
fn action_against(
    action: &str,
    answer: impl Fn(&str, &Value, usize) -> std::result::Result<Value, &'static str> + Send + 'static,
) -> (Result<String>, Vec<(String, Value)>) {
    operation_against(|tx| Operation::Action(action.into(), tx, None, open_ticket()), answer)
}

/// Audit A4: an action whose caller already gave up (and was told Busy) never runs, so a
/// retry cannot launch a second shell; one still in time runs as before.
#[test]
fn an_action_its_caller_gave_up_on_never_runs_late() {
    let answer = |method: &str, _: &Value, _: usize| -> std::result::Result<Value, &'static str> {
        Ok(match method {
            "terminal.run" => json!({"address":"t9"}),
            "terminal.attach" => json!({"channel":2}),
            other => base_answer(other),
        })
    };
    let past = Instant::now() - Duration::from_millis(1);
    let (result, seen) = operation_against(|tx| Operation::Action("tab.new".into(), tx, Some(past), open_ticket()), answer);
    assert!(matches!(result, Err(Error::Busy)), "{result:?}");
    assert!(seen.iter().all(|(method, _)| method != "terminal.run"), "{seen:?}");
    let soon = Instant::now() + Duration::from_secs(30);
    let (result, seen) = operation_against(|tx| Operation::Action("tab.new".into(), tx, Some(soon), open_ticket()), answer);
    assert!(result.is_ok(), "{result:?}");
    assert!(seen.iter().any(|(method, _)| method == "terminal.run"), "{seen:?}");
}

/// As `action_against`, for any operation the worker takes.
fn operation_against(
    make: impl FnOnce(mpsc::SyncSender<Result<String>>) -> Operation,
    answer: impl Fn(&str, &Value, usize) -> std::result::Result<Value, &'static str> + Send + 'static,
) -> (Result<String>, Vec<(String, Value)>) {
    operation_against_with(&[], make, answer)
}

/// As [`operation_against`], with a core whose hello offers `features`.
fn operation_against_with(
    features: &'static [&'static str],
    make: impl FnOnce(mpsc::SyncSender<Result<String>>) -> Operation,
    answer: impl Fn(&str, &Value, usize) -> std::result::Result<Value, &'static str> + Send + 'static,
) -> (Result<String>, Vec<(String, Value)>) {
    let (commands, rx) = mpsc::sync_channel(256);
    operation_on(&operation_owner(commands), rx, features, make, answer)
}

/// A session for [`operation_on`], fed by `commands`.
/// Input admitted on a session's gate as it starts: open, in its first epoch.
fn open_ticket() -> crate::remote::Ticket {
    crate::remote::InputGate::open().ticket().unwrap()
}

fn operation_owner(commands: mpsc::SyncSender<Operation>) -> Arc<Session> {
    Arc::new(Session {
        id: 0,
        state: Mutex::new(State::new(json!({"revision":0,"panes":[]}))),
        cancel: CancellationToken::new(),
        commands,
        focus: Mutex::new(None),
        heard: crate::remote::Heard::default(),
        visible: std::sync::atomic::AtomicBool::new(true),

        input: Arc::new(crate::remote::InputGate::open()),
        uses: Box::leak(Box::new(crate::remote::LastUse::new())),
    })
}

/// What a core with terminals t1 and t2 answers.
fn two_terminals(method: &str) -> Value {
    match method {
        "events.subscribe" => json!({"channel":1,"seq":0,"terminals":[]}),
        "terminal.list" => json!({"terminals":[
            {"address":"t1","state":"live","labels":{},"cwd":"/tmp"},
            {"address":"t2","state":"live","labels":{},"cwd":"/tmp"}]}),
        "terminal.attach" => json!({"channel":2,"resize_notifications":true,"terminal":{"cols":80,"rows":24}}),
        _ => json!({"value":null,"version":0}),
    }
}

/// Waits up to `limit` for `done`; whether it came.
fn within(limit: Duration, done: impl Fn() -> bool) -> bool {
    let until = Instant::now() + limit;
    while !done() {
        if Instant::now() > until {
            return false;
        }
        std::thread::sleep(Duration::from_millis(5));
    }
    true
}

/// Each call a test core saw: its method, when it came, and when it was answered.
type CallLog = Arc<Mutex<Vec<(String, Instant, Option<Instant>)>>>;

/// A core that answers side by side, as herdr-core does: each call after
/// `delay(method)`, on its own thread. Logs each request's method with
/// when it arrived and when its reply went. While `stall` is set, it
/// stops reading at the start of a large request (a file put): the path
/// stops taking bytes mid-frame.
fn side_by_side_core(
    core: UnixStream,
    delay: fn(&str) -> Duration,
    log: CallLog,
    stall: Arc<std::sync::atomic::AtomicBool>,
) {
    let mut reader = core.try_clone().unwrap();
    let writer = Arc::new(Mutex::new(core));
    let mut hello = String::new();
    read_hello(&reader, &mut hello);
    let mut answer_hello = serde_json::to_vec(&json!({"jsonrpc":"2.0","id":0,"result":{
        "generation":1,"core":{"id":"fixture"},"framed":true,"features":[]}})).unwrap();
    answer_hello.push(b'\n');
    lock(&writer).write_all(&answer_hello).unwrap();
    let mut decoder = Decoder::default();
    let mut replies = Vec::new();
    let until = Instant::now() + Duration::from_secs(20);
    while Instant::now() < until {
        let large = decoder.bytes.get(5..9).is_some_and(|len| {
            u32::from_le_bytes([len[0], len[1], len[2], len[3]]) as usize > 64 * 1024
        });
        if large && stall.load(Ordering::SeqCst) {
            std::thread::sleep(Duration::from_millis(10));
            continue;
        }
        let mut bytes = [0; 4096];
        match reader.read(&mut bytes) {
            Ok(0) => break,
            Ok(n) => decoder.bytes.extend_from_slice(&bytes[..n]),
            Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {}
            Err(_) => break,
        }
        while let Some(frame) = decoder.next().unwrap() {
            if frame.channel != 0 {
                continue;
            }
            let request: Value = serde_json::from_slice(&frame.bytes).unwrap();
            let method = request["method"].as_str().unwrap_or("").to_owned();
            let entry = {
                let mut log = lock(&log);
                log.push((method.clone(), Instant::now(), None));
                log.len() - 1
            };
            let (writer, log) = (writer.clone(), log.clone());
            replies.push(std::thread::spawn(move || {
                std::thread::sleep(delay(&method));
                let reply = json!({"jsonrpc":"2.0","id":request["id"],"result":two_terminals(&method)});
                let sent = write_frame(&mut *lock(&writer), 0, 0, &serde_json::to_vec(&reply).unwrap());
                if sent.is_ok() {
                    lock(&log)[entry].2 = Some(Instant::now());
                }
            }));
        }
    }
    for reply in replies {
        let _ = reply.join();
    }
}

/// A session with no pane attached against [`side_by_side_core`], whose
/// document reads take `delay`: its log, and how to stop it.
fn pinging_session(
    visible: bool,
    delay: fn(&str) -> Duration,
) -> (Arc<Session>, CallLog, impl FnOnce()) {
    pinging_session_with(visible, delay, Arc::default())
}
/// As [`pinging_session`], with a core that stalls on a large request while `stall` is set.
fn pinging_session_with(
    visible: bool,
    delay: fn(&str) -> Duration,
    stall: Arc<std::sync::atomic::AtomicBool>,
) -> (Arc<Session>, CallLog, impl FnOnce()) {
    let (commands, rx) = mpsc::sync_channel(256);
    let owner = operation_owner(commands);
    owner.visible.store(visible, Ordering::Relaxed);
    let (phone, core) = UnixStream::pair().unwrap();
    core.set_read_timeout(Some(Duration::from_millis(10))).unwrap();
    let worker = owner.clone();
    let runtime = std::thread::spawn(move || run(&worker, phone, 80, 24, false, rx));
    let log = Arc::new(Mutex::new(Vec::new()));
    let peer = {
        let log = log.clone();
        std::thread::spawn(move || side_by_side_core(core, delay, log, stall))
    };
    let stop = {
        let owner = owner.clone();
        move || {
            owner.cancel.cancel();
            let _ = runtime.join();
            let _ = peer.join();
        }
    };
    (owner, log, stop)
}

fn slow_documents(method: &str) -> Duration {
    if method == "doc.get" { Duration::from_millis(1500) } else { Duration::ZERO }
}

fn count(log: &Mutex<Vec<(String, Instant, Option<Instant>)>>, method: &str) -> usize {
    lock(log).iter().filter(|(called, _, _)| called == method).count()
}

/// Review of PR #135: a probe is proved by its own ping's reply, which
/// herdr-core sends beside a refresh whose document reads are slow; never
/// by the refresh, and never by a reply to anything sent before the ask.
#[test]
fn a_probe_is_proved_by_its_pings_reply_beside_a_slow_refresh() {
    let (owner, log, stop) = pinging_session(true, slow_documents);
    // The first refresh is waiting on its slow document read.
    assert!(within(Duration::from_secs(5), || count(&log, "doc.get") == 1));
    let asked = Instant::now();
    owner.heard.ask_probe(1);
    assert!(within(Duration::from_millis(500), || owner.heard.proved() == 1), "the probe waited on the refresh");
    let proved_at = Instant::now();
    let log = lock(&log).clone();
    let ping = log
        .iter()
        .find(|(method, at, _)| method == "server.status" && *at >= asked)
        .expect("a ping sent after the ask");
    let replied = ping.2.expect("its reply went");
    assert!(replied <= proved_at, "proved before its reply");
    let document = log.iter().find(|(method, _, _)| method == "doc.get").expect("the refresh's read");
    assert!(document.2.is_none_or(|at| at > proved_at), "proved only after the slow read: {log:?}");
    stop();
}

/// On screen, the link pings every second, also while a slow call holds
/// the RPC slot: bytes keep coming, so the phone never takes a busy link
/// for a dead one.
#[test]
fn a_session_on_screen_hears_its_core_every_second_while_a_call_is_slow() {
    let (owner, log, stop) = pinging_session(true, slow_documents);
    assert!(within(Duration::from_secs(5), || count(&log, "doc.get") == 1));
    let mut loudest = 0;
    let until = Instant::now() + Duration::from_millis(2_500);
    while Instant::now() < until {
        loudest = loudest.max(owner.heard.quiet_ms());
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(count(&log, "server.status") >= 2, "{:?}", lock(&log));
    assert!(loudest < 1_400, "quiet for {loudest} ms with pings every second");
    stop();
}

/// Parked off screen: no refresh and no heartbeat, only the ping a probe asks for.
#[test]
fn a_parked_session_pings_only_when_probed() {
    let (owner, log, stop) = pinging_session(false, |_| Duration::ZERO);
    assert!(within(Duration::from_secs(5), || count(&log, "terminal.list") == 1));
    std::thread::sleep(Duration::from_millis(2_500));
    assert_eq!(count(&log, "terminal.list"), 1, "no refresh while parked");
    assert_eq!(count(&log, "server.status"), 0, "no heartbeat while parked");
    owner.heard.ask_probe(1);
    assert!(within(Duration::from_secs(1), || owner.heard.proved() == 1));
    assert_eq!(count(&log, "server.status"), 1);
    stop();
}

/// Liveness is bytes read, never bytes taken, and a write is judged on
/// its own progress. A large put into a path that takes nothing more (the
/// core reads nothing) blocks inside one frame, where no ping can go: the
/// phone's poll never calls that silent, and the write gives up once it
/// has taken nothing for [`WRITE_STALL`], ending the session on time.
#[test]
fn a_write_the_path_stops_taking_ends_the_session_at_the_stall() {
    let stall = Arc::new(std::sync::atomic::AtomicBool::new(true));
    let (owner, log, stop) = pinging_session_with(true, |_| Duration::ZERO, stall.clone());
    assert!(within(Duration::from_secs(5), || lock(&log).iter().any(|(m, _, done)| m == "doc.get" && done.is_some())));
    let file = crate::remote::PutFile::new("t1", "big.bin", vec![7; 4 * 1024 * 1024]).unwrap();
    let (tx, rx) = mpsc::sync_channel(1);
    let asked = Instant::now();
    owner.commands.try_send(Operation::Put(file, tx, owner.input.ticket().unwrap())).unwrap();
    let mut loudest = 0;
    let put = loop {
        loudest = loudest.max(owner.heard.quiet_ms());
        match rx.recv_timeout(Duration::from_millis(20)) {
            Err(mpsc::RecvTimeoutError::Timeout) if asked.elapsed() < WRITE_STALL * 3 => {}
            done => break done.expect("the put never ended"),
        }
    };
    let took = asked.elapsed();
    assert!(matches!(put, Err(Error::Closed)), "{put:?}");
    assert!(took >= WRITE_STALL - Duration::from_millis(300), "gave up early: {took:?}");
    assert!(took < WRITE_STALL + Duration::from_secs(2), "gave up late: {took:?}");
    assert!(loudest < 2_000, "the poll saw a write in progress as silence: {loudest} ms");
    // The core reads again, to the phone's closed end.
    stall.store(false, Ordering::SeqCst);
    stop();
}

/// A path taking bytes at the pace `take` gives for the time since it
/// began (0: none now), looking at the clock every `slice`, as a socket
/// with that write timeout would.
struct Paced<F> {
    began: Instant,
    slice: Duration,
    take: F,
    taken: usize,
    calls: usize,
}
impl<F: FnMut(Duration) -> usize> Write for Paced<F> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.calls += 1;
        std::thread::sleep(self.slice);
        match (self.take)(self.began.elapsed()).min(bytes.len()) {
            0 => Err(io::ErrorKind::WouldBlock.into()),
            n => {
                self.taken += n;
                Ok(n)
            }
        }
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}
fn paced<F: FnMut(Duration) -> usize>(take: F) -> Paced<F> {
    Paced { began: Instant::now(), slice: Duration::from_millis(50), take, taken: 0, calls: 0 }
}
/// Writes a frame of `len` bytes through a link on `path`; the loudest
/// silence a poll saw meanwhile, and the result.
fn write_watched<F: FnMut(Duration) -> usize>(
    path: Paced<F>,
    len: usize,
) -> (Link<'static, Paced<F>>, u64, Result<()>) {
    let heard: &'static crate::remote::Heard = Box::leak(Box::default());
    heard.mark();
    let mut link = Link::new(path, heard);
    let writing = std::sync::atomic::AtomicBool::new(true);
    let (loudest, written) = std::thread::scope(|scope| {
        let poll = scope.spawn(|| {
            let mut loudest = 0;
            while writing.load(Ordering::SeqCst) {
                loudest = loudest.max(heard.quiet_ms());
                std::thread::sleep(Duration::from_millis(20));
            }
            loudest
        });
        let written = write_frame(&mut link, 2, DATA, &vec![1; len]);
        writing.store(false, Ordering::SeqCst);
        (poll.join().unwrap_or(u64::MAX), written)
    });
    (link, loudest, written)
}

/// The reviewer's case: a path that takes one byte just before the stall
/// and then nothing for nearly as long again, then drains. Each byte taken
/// restarts the wait, so the frame goes, though it took longer than
/// [`WRITE_STALL`]; meanwhile the poll never saw the link silent.
#[test]
fn a_write_that_takes_a_byte_just_before_the_stall_goes_on() {
    let nearly = WRITE_STALL - Duration::from_millis(400);
    let mut first = None;
    let path = paced(move |at: Duration| {
        if at < nearly {
            return 0;
        }
        let first = *first.get_or_insert(at);
        if at == first { 1 } else if at < first + nearly { 0 } else { usize::MAX }
    });
    let began = Instant::now();
    let (link, loudest, written) = write_watched(path, 64 * 1024);
    assert!(written.is_ok(), "{written:?}");
    assert!(began.elapsed() > WRITE_STALL, "the wait never restarted at the byte");
    assert_eq!(link.stream.taken, 9 + 64 * 1024);
    assert!(!link.torn);
    assert!(loudest < 2_000, "a write in progress counted as silence: {loudest} ms");
}

/// A slow but steady upload (2 KB/s) stays live for longer than [`WRITE_STALL`].
#[test]
fn a_slow_but_steady_write_is_never_cut() {
    let path = paced(|_| 100);
    let began = Instant::now();
    let seconds = usize::try_from(WRITE_STALL.as_secs()).unwrap() + 2;
    let (link, loudest, written) = write_watched(path, seconds * 2_000);
    assert!(written.is_ok(), "{written:?}");
    assert!(began.elapsed() > WRITE_STALL + Duration::from_secs(1), "{:?}", began.elapsed());
    assert!(!link.torn);
    assert!(loudest < 2_000, "a moving write counted as silence: {loudest} ms");
}

/// A path that takes nothing fails the write at [`WRITE_STALL`] (not a
/// slice later than its true length), and the link is torn: nothing more
/// is written on it, not even the session's goodbye.
#[test]
fn a_write_that_takes_nothing_fails_at_the_stall_and_tears_the_link() {
    let path = paced(|_| 0);
    let began = Instant::now();
    let (mut link, _, written) = write_watched(path, 1024);
    let took = began.elapsed();
    assert!(matches!(&written, Err(Error::Io(error)) if error.kind() == io::ErrorKind::TimedOut), "{written:?}");
    assert!(took >= WRITE_STALL && took < WRITE_STALL + Duration::from_millis(400), "{took:?}");
    assert!(link.torn);
    let calls = link.stream.calls;
    assert!(write_frame(&mut link, 2, DATA, b"more").is_err());
    assert_eq!(link.stream.calls, calls, "a torn link wrote again");
}

/// As [`operation_against_with`], on a session the test holds (to look at it meanwhile).
fn operation_on(
    owner: &Arc<Session>,
    rx: mpsc::Receiver<Operation>,
    features: &'static [&'static str],
    make: impl FnOnce(mpsc::SyncSender<Result<String>>) -> Operation,
    answer: impl Fn(&str, &Value, usize) -> std::result::Result<Value, &'static str> + Send + 'static,
) -> (Result<String>, Vec<(String, Value)>) {
    let (phone, core) = UnixStream::pair().unwrap();
    core.set_read_timeout(Some(Duration::from_millis(50))).unwrap();
    let commands = owner.commands.clone();
    let worker = owner.clone();
    let runtime = std::thread::spawn(move || run(&worker, phone, 80, 24, true, rx));
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    let peer = std::thread::spawn(move || mock_core(core, features, answer, &log));
    let (tx, reply) = mpsc::sync_channel(1);
    commands.try_send(make(tx)).unwrap();
    let result = reply.recv_timeout(Duration::from_secs(60)).unwrap();
    owner.cancel.cancel();
    let _ = runtime.join();
    let _ = peer.join();
    let methods = lock(&seen).clone();
    (result, methods)
}

/// Home's and the rail's `pane.send` against a core for one terminal
/// with `fields` (its status, its template's `submit`): what the phone
/// answered, and what it asked the core.
fn pane_send(
    fields: Value,
    until: Instant,
    answer: impl Fn(&str) -> Option<std::result::Result<Value, &'static str>> + Send + 'static,
) -> (Value, Vec<(String, Value)>) {
    let action = r#"{"op":"pane.send","terminal":"t1","text":"go on"}"#;
    let (result, seen) = operation_against(
        |tx| Operation::Action(action.into(), tx, Some(until), open_ticket()),
        move |method, _, _| {
            answer(method).unwrap_or_else(|| match method {
                "terminal.list" => {
                    let mut terminal = json!({"address":"t1","state":"live","labels":{}});
                    terminal.as_object_mut().unwrap().extend(fields.as_object().unwrap().clone());
                    Ok(json!({"terminals":[terminal]}))
                }
                // The phone attaches the one pane it lists.
                "terminal.attach" => Ok(json!({"channel":2})),
                m => Ok(base_answer(m)),
            })
        },
    );
    (serde_json::from_str(&result.unwrap()).unwrap(), seen)
}
fn called<'a>(seen: &'a [(String, Value)], method: &str) -> Vec<&'a Value> {
    seen.iter().filter(|(m, _)| m == method).map(|(_, p)| p).collect()
}
fn agy(state: &str) -> Value {
    json!({"status":{"app":"antigravity","state":state}})
}
fn sends(reply: &'static str) -> impl Fn(&str) -> Option<std::result::Result<Value, &'static str>> + Send + 'static {
    move |method| (method == "terminal.send").then(|| Ok(serde_json::from_str(reply).unwrap()))
}

/// `pane.send` is the core's own guarded, non-forced send and nothing
/// after it: no key, no read. Where Enter may not submit (Antigravity),
/// it answers sent only on evidence (its template's submit is Ctrl+Enter,
/// or an idle program started a turn), else submitted: unknown.
#[test]
fn pane_send_is_the_cores_guarded_send_alone() {
    let soon = || Instant::now() + Duration::from_secs(20);
    let sent = json!({"queued":true,"terminal":"t1"});
    let unsubmitted = json!({"queued":false,"typed":true,"submitted":"unknown","error":UNSUBMITTED});
    let maybe = json!({"queued":false,"typed":"unknown","submitted":"unknown","error":MAYBE_TYPED});
    let working = r#"{"via":"typed","status":"working","started":true,"turn":3}"#;
    let rows: [(&str, Value, &'static str, &Value); 8] = [
        ("agy working: Enter may be a newline", agy("working"), working, &unsubmitted),
        (
            "its template submits with Ctrl+Enter",
            json!({"status":{"app":"antigravity","state":"working"},"submit":"ctrl+enter"}),
            working,
            &sent,
        ),
        ("idle, and a turn started", agy("idle"), r#"{"via":"typed","status":"idle","started":true,"turn":3}"#, &sent),
        ("idle, nothing started", agy("idle"), r#"{"via":"typed","status":"idle","started":false,"turn":3}"#, &unsubmitted),
        ("its inbox", agy("working"), r#"{"via":"inbox","turn":3}"#, &sent),
        ("a core that does not say how", agy("working"), r#"{"turn":3}"#, &maybe),
        ("Claude Code: Enter submits", json!({"status":{"app":"claude-code","state":"working"}}), working, &sent),
        ("a shell", json!({}), r#"{"via":"typed","status":null,"started":null,"turn":0}"#, &sent),
    ];
    for (why, fields, reply, expected) in rows {
        let (answer, seen) = pane_send(fields, soon(), sends(reply));
        assert_eq!(&answer, expected, "{why}");
        assert_eq!(called(&seen, "terminal.send"), [&json!({"terminal":"t1","text":"go on"})], "never forced: {why}");
        assert!(called(&seen, "terminal.keys").is_empty() && called(&seen, "terminal.get").is_empty(), "{why}");
    }
    // Refused by the core's guard: nothing typed, so trying again is safe.
    let (answer, _) = pane_send(agy("blocked"), soon(), |m| (m == "terminal.send").then_some(Err("blocked")));
    assert_eq!(answer, json!({"queued":false,"refused":"blocked","code":9}));
    let (answer, _) = pane_send(agy("idle"), soon(), |m| (m == "terminal.send").then_some(Err("drafting")));
    assert_eq!((answer["queued"].as_bool(), answer.get("submitted")), (Some(false), None));
}

/// A send the core took and never answered in time may still be typed
/// (a person's draft holds it up to minutes): uncertain, never a failure
/// the phone would offer to send again; for any agent.
#[test]
fn pane_send_without_an_answer_is_uncertain_never_failed() {
    for fields in [agy("working"), json!({"status":{"app":"claude-code","state":"idle"}})] {
        let until = Instant::now() + REPLY_MARGIN + Duration::from_secs(2);
        let (answer, seen) = pane_send(fields, until, |method| {
            (method == "terminal.send").then(|| {
                std::thread::sleep(Duration::from_secs(4));
                Ok(json!({"via":"typed","turn":3}))
            })
        });
        assert_eq!(answer, json!({"queued":false,"typed":"unknown","submitted":"unknown","error":MAYBE_TYPED}));
        assert_eq!(called(&seen, "terminal.send").len(), 1);
        assert!(Instant::now() < until + Duration::from_secs(5));
    }
}

fn base_answer(method: &str) -> Value {
    match method {
        "events.subscribe" => json!({"channel":1,"seq":0,"terminals":[]}),
        "terminal.list" => json!({"terminals":[]}),
        "doc.get" => json!({"value":{"spaces":[]},"version":1}),
        _ => json!({}),
    }
}

fn exec_ok(path: &str) -> Value {
    use base64::Engine;
    json!({"code":0,"stdout":base64::engine::general_purpose::STANDARD.encode(format!("{path}\n")),"truncated":false})
}

#[test]
fn a_layout_edit_retries_when_the_core_reports_a_version_conflict() {
    let action = r#"{"op":"tab.rename","space":"s1","tab":"a","name":"Bee"}"#;
    let (result, seen) = action_against(action, |method, _, nth| match method {
        "doc.get" => Ok(json!({"value":{"spaces":[{"id":"s1","tabs":[{"id":"a","name":"A"}]}]},"version":nth})),
        "doc.set" if nth == 1 => Err("conflict"),
        m => Ok(base_answer(m)),
    });
    assert!(result.is_ok(), "{result:?}");
    assert_eq!(seen.iter().filter(|(m, _)| m == "doc.set").count(), 2);
}

/// Stage 2: a transcript is read only from a core that offers
/// `read-bounded` and `incarnation`, as one bounded, never-stitched
/// `terminal.read`; an old core is asked nothing.
#[test]
fn a_transcript_read_is_bounded_never_stitched_and_only_where_the_core_offers_it() {
    use crate::remote::ReadRequest;
    let request = || ReadRequest::new("t7", 2000, 65536).unwrap();
    // An old core: nothing is asked, nothing is cached.
    let (result, seen) = operation_against(
        |tx| Operation::Read(request(), tx),
        |method, _, _| match method {
            "terminal.read" => panic!("an old core is never read"),
            m => Ok(base_answer(m)),
        },
    );
    assert_eq!(serde_json::from_str::<Value>(&result.unwrap()).unwrap(), json!({"supported":false}));
    assert!(seen.iter().all(|(m, _)| m != "terminal.read"));
    // One of the two features alone is not enough.
    let (result, _) = operation_against_with(&["read-bounded"], |tx| Operation::Read(request(), tx), |method, _, _| {
        assert_ne!(method, "terminal.read");
        Ok(base_answer(method))
    });
    assert_eq!(serde_json::from_str::<Value>(&result.unwrap()).unwrap()["supported"], false);
    // A core that offers both: one bounded read that never scrolls a full-screen program.
    let both: &[&str] = &["read-bounded", "incarnation"];
    let (result, seen) = operation_against_with(both, |tx| Operation::Read(request(), tx), |method, _, _| match method {
        "terminal.read" => Ok(json!({"text":"a\nb","complete":false,"how":"history","truncated":true,"incarnation":"0a1b2c3d4e5f6a7b"})),
        m => Ok(base_answer(m)),
    });
    let reply: Value = serde_json::from_str(&result.unwrap()).unwrap();
    assert_eq!(reply, json!({"supported":true,"text":"a\nb","truncated":true,"screen":false,"incarnation":"0a1b2c3d4e5f6a7b"}));
    // A full-screen program read without stitching is its screen only, and says so.
    let (result, _) = operation_against_with(both, |tx| Operation::Read(request(), tx), |method, _, _| match method {
        "terminal.read" => Ok(json!({"text":"top","complete":false,"how":"screen","truncated":false,"incarnation":"ab"})),
        m => Ok(base_answer(m)),
    });
    assert_eq!(serde_json::from_str::<Value>(&result.unwrap()).unwrap()["screen"], true);
    let read = seen.iter().find(|(m, _)| m == "terminal.read").unwrap();
    assert_eq!(read.1, json!({"terminal":"t7","lines":2000,"max_bytes":65536,"stitch":false}));
    assert!(seen.iter().all(|(m, _)| m != "terminal.send" && m != "terminal.keys"));
    // No incarnation in the answer: the phone gets none, and keeps nothing.
    let (result, _) = operation_against_with(both, |tx| Operation::Read(request(), tx), |method, _, _| match method {
        "terminal.read" => Ok(json!({"text":"x","truncated":false,"incarnation":null})),
        m => Ok(base_answer(m)),
    });
    assert!(serde_json::from_str::<Value>(&result.unwrap()).unwrap()["incarnation"].is_null());
    // A refusal says why; text past the bound asked for is a broken core, never kept.
    let (result, _) = operation_against_with(both, |tx| Operation::Read(request(), tx), |method, _, _| match method {
        "terminal.read" => Err("not_found"),
        m => Ok(base_answer(m)),
    });
    assert_eq!(serde_json::from_str::<Value>(&result.unwrap()).unwrap()["error"], "not_found");
    let (result, _) = operation_against_with(
        both,
        |tx| Operation::Read(ReadRequest::new("t7", 10, 4).unwrap(), tx),
        |method, _, _| match method {
            "terminal.read" => Ok(json!({"text":"far too long","truncated":false,"incarnation":"ab"})),
            m => Ok(base_answer(m)),
        },
    );
    assert!(result.is_err());
}

#[test]
fn a_transcript_read_is_of_a_direct_terminal_within_its_bounds() {
    use crate::remote::{MAX_READ_BYTES, MAX_READ_LINES, ReadRequest};
    assert!(ReadRequest::new("t7", MAX_READ_LINES, MAX_READ_BYTES).is_ok());
    assert!(matches!(ReadRequest::new("macro/t7", 10, 10), Err(Error::StaleTarget)));
    assert!(matches!(ReadRequest::new("", 10, 10), Err(Error::StaleTarget)));
    assert!(matches!(ReadRequest::new("t7", 0, 10), Err(Error::Config)));
    assert!(matches!(ReadRequest::new("t7", MAX_READ_LINES + 1, 10), Err(Error::Config)));
    assert!(matches!(ReadRequest::new("t7", 10, MAX_READ_BYTES + 1), Err(Error::Config)));
}

#[test]
fn the_pane_list_carries_each_programs_incarnation_when_the_core_has_one() {
    let mut view = json!({"pane_id":"t1","panes":[],"workspaces":[],"tabs":[],"revision":0,"token":0,"chrome_token":0});
    let terminals = json!([
        {"address":"t1","state":"live","labels":{},"incarnation":"0123456789abcdef"},
        {"address":"t2","state":"live","labels":{}},
        {"address":"t3","state":"live","labels":{},"incarnation":"bad value!"}
    ]);
    project(&mut view, &terminals, &json!({})).unwrap();
    let incarnation = |id: &str| view["panes"].as_array().unwrap().iter().find(|p| p["id"] == id).unwrap()["incarnation"].clone();
    assert_eq!(incarnation("t1"), "0123456789abcdef");
    assert!(incarnation("t2").is_null());
    assert!(incarnation("t3").is_null());
}

#[test]
fn an_image_is_put_beside_its_terminal_and_its_path_comes_back() {
    use base64::Engine;
    let bytes = b"\x89PNG fixture".to_vec();
    let file = crate::remote::PutFile::new("server/t7", "herdr-paste-5.png", bytes.clone()).unwrap();
    let (result, seen) = operation_against(
        |tx| Operation::Put(file, tx, open_ticket()),
        |method, _, _| match method {
            "terminal.put" => Ok(json!({"path":"/run/herdr/t7/herdr-paste-5.png","bytes":13})),
            m => Ok(base_answer(m)),
        },
    );
    let reply: Value = serde_json::from_str(&result.unwrap()).unwrap();
    assert_eq!(reply["path"], "/run/herdr/t7/herdr-paste-5.png");
    assert_eq!(reply["queued"], true);
    let put = seen.iter().find(|(m, _)| m == "terminal.put").unwrap();
    assert_eq!(put.1["terminal"], "server/t7");
    assert_eq!(put.1["name"], "herdr-paste-5.png");
    // The bytes cross as base64, over the one core connection, nothing typed.
    assert_eq!(put.1["data"], base64::engine::general_purpose::STANDARD.encode(&bytes));
    assert!(seen.iter().all(|(m, _)| m != "terminal.send" && m != "terminal.keys"));
}

#[test]
fn a_core_that_refuses_a_put_says_why_and_a_broken_link_is_an_error() {
    for kind in ["needs_update", "unknown_method", "not_found", "io"] {
        let file = crate::remote::PutFile::new("t7", "a.png", vec![1, 2, 3]).unwrap();
        let (result, _) = operation_against(
            |tx| Operation::Put(file, tx, open_ticket()),
            move |method, _, _| match method {
                "terminal.put" => Err(kind),
                m => Ok(base_answer(m)),
            },
        );
        let reply: Value = serde_json::from_str(&result.unwrap()).unwrap();
        assert_eq!((reply["queued"].as_bool(), reply["kind"].as_str()), (Some(false), Some(kind)));
    }
}

#[test]
fn a_put_is_bounded_and_its_name_is_one_plain_file_name() {
    use crate::remote::{MAX_PUT, PutFile};
    assert!(PutFile::new("t1", "herdr-paste-1.jpg", vec![0; MAX_PUT]).is_ok());
    assert!(matches!(PutFile::new("t1", "a.png", vec![0; MAX_PUT + 1]), Err(Error::PutBounds)));
    assert!(matches!(PutFile::new("t1", "a.png", Vec::new()), Err(Error::PutBounds)));
    for bad in ["", ".", "..", "../a.png", "a/b.png", "a\nb.png", &"x".repeat(129)] {
        assert!(matches!(PutFile::new("t1", bad, vec![1]), Err(Error::PutName)), "{bad:?}");
    }
    assert!(matches!(PutFile::new("", "a.png", vec![1]), Err(Error::StaleTarget)));
}

#[test]
fn a_file_is_read_on_its_terminals_machine_from_its_folder_or_home() {
    let answer = |method: &str, _: &Value, _| Ok(match method {
        "terminal.list" => json!({"terminals":[{"address":"server/t7","state":"live","cwd":"/w/proj"}]}),
        "terminal.attach" => json!({"channel":3}),
        "machine.exec" => json!({"code":0,"stdout":"L2hvbWUvd29sZg==","truncated":false}),
        "file.read" => json!({"text":"fn main() {}\n","first":1,"last":1,"lines":1}),
        m => base_answer(m),
    });
    let (result, seen) = action_against(r#"{"op":"file.read","terminal":"server/t7","path":"src/main.rs"}"#, answer);
    let reply: Value = serde_json::from_str(&result.unwrap()).unwrap();
    assert_eq!((reply["path"].as_str(), reply["text"].as_str()), (Some("/w/proj/src/main.rs"), Some("fn main() {}\n")));
    let read = seen.iter().find(|(m, _)| m == "file.read").unwrap();
    assert_eq!(read.1, json!({"path":"src/main.rs","cwd":"/w/proj","on":"server","offset":1,"limit":FILE_LINES}));
    // ~/ is that machine's home, asked of that machine.
    let (result, seen) = action_against(r#"{"op":"file.read","terminal":"server/t7","path":"~/notes.md"}"#, answer);
    let reply: Value = serde_json::from_str(&result.unwrap()).unwrap();
    assert_eq!(reply["path"], "/home/wolf/notes.md");
    let exec = seen.iter().find(|(m, _)| m == "machine.exec").unwrap();
    assert_eq!(exec.1["on"], "server");
    let read = seen.iter().find(|(m, _)| m == "file.read").unwrap();
    assert_eq!((read.1["path"].as_str(), read.1["cwd"].as_str()), (Some("notes.md"), Some("/home/wolf")));
    // A failed read is the phone's message to show, not a dropped session.
    let (result, _) = action_against(r#"{"op":"file.read","terminal":"server/t7","path":"/bin/sh"}"#, |method, _, _| match method {
        "file.read" => Err("not_text"),
        m => Ok(base_answer(m)),
    });
    let reply: Value = serde_json::from_str(&result.unwrap()).unwrap();
    assert_eq!(reply["queued"], false);
    assert!(reply["error"].as_str().unwrap().contains("not_text"));
}

#[test]
fn start_deacon_runs_in_the_targets_own_deacon_folder() {
    let (result, seen) = start_deacon_against(|method, _, _| Ok(match method {
        "machine.exec" => exec_ok("/home/wolf/.herdr/deacon"),
        "terminal.run" => json!({"address":"t9","cwd":"/home/wolf/.herdr/deacon"}),
        "doc.set" => json!({"version":2}),
        m => base_answer(m),
    }));
    let reply: Value = serde_json::from_str(&result.unwrap()).unwrap();
    assert_eq!(reply["started"], true);
    let exec = seen.iter().find(|(m, _)| m == "machine.exec").unwrap();
    assert_eq!(exec.1["argv"], json!(["sh","-c",DEACON_DIR]));
    let run = seen.iter().find(|(m, _)| m == "terminal.run").unwrap();
    assert_eq!(run.1["cwd"], "/home/wolf/.herdr/deacon");
    assert!(!run.1["line"].as_str().unwrap_or("").contains("Config"));
    let set = seen.iter().find(|(m, _)| m == "doc.set").unwrap();
    assert_eq!(set.1["value"]["spaces"][0]["folder"], "/home/wolf/.herdr/deacon");
    // The folder was resolved before the second duplicate check, which came before the launch.
    let order: Vec<&str> = seen.iter().map(|(m, _)| m.as_str()).collect();
    let exec_at = order.iter().position(|m| *m == "machine.exec").unwrap();
    let run_at = order.iter().position(|m| *m == "terminal.run").unwrap();
    assert!(order[exec_at..run_at].contains(&"terminal.list"), "{order:?}");
}

#[test]
fn a_deacon_that_appeared_while_the_folder_resolved_is_returned_not_relaunched() {
    let (result, seen) = start_deacon_against(|method, _, nth| Ok(match method {
        "machine.exec" => exec_ok("/home/wolf/.herdr/deacon"),
        // The 1st list is the session's own refresh, the 2nd the first check;
        // by the 3rd (after the folder resolved) another client's Deacon is up.
        "terminal.list" if nth >= 3 => json!({"terminals":[{"address":"t7","state":"live","labels":{"role":"deacon"},"created_ms":5}]}),
        m => base_answer(m),
    }));
    let reply: Value = serde_json::from_str(&result.unwrap()).unwrap();
    assert_eq!((reply["terminal"].as_str(), reply["started"].as_bool()), (Some("t7"), Some(false)));
    assert!(!seen.iter().any(|(m, _)| m == "terminal.run"), "launched a duplicate");
}

#[test]
fn a_computer_that_stops_answering_while_the_folder_resolves_gets_no_launch() {
    // The folder could not be made, or the computer went away mid-start: nothing runs.
    let (result, seen) = start_deacon_against(|method, _, _| match method {
        "machine.exec" => Err("unavailable"),
        m => Ok(base_answer(m)),
    });
    assert!(result.is_err());
    assert!(!seen.iter().any(|(m, _)| m == "terminal.run"));
    let (result, seen) = start_deacon_against(|method, _, nth| match method {
        "machine.exec" => Ok(exec_ok("/home/wolf/.herdr/deacon")),
        "terminal.list" if nth >= 3 => Err("unavailable"),
        m => Ok(base_answer(m)),
    });
    assert!(result.is_err());
    assert!(!seen.iter().any(|(m, _)| m == "terminal.run"));
}

/// Review of PR #135: the held frame stays through a poll that finds the
/// adopted pane ready with nothing drawn (activating input in between, as
/// Java does on that poll), goes on its first output, and a poll for an
/// older generation neither releases it nor installs anything.
#[test]
fn a_held_frame_waits_for_the_adopted_renders_first_output_and_ignores_a_stale_generation() {
    let held = grid_with("kept while offline");
    crate::remote::hold(3, held);
    let mut mailbox = crate::model::Mailbox::default();
    mailbox.hold(5);
    mailbox.set_shell(5, 3, Some(crate::model::FrameTarget::new("h", "t1")));
    let target = || Some(crate::model::FrameTarget::new("h", "t2"));
    // Ready, no output yet; input opened for the generation (clears the input's held flag).
    mailbox.set_active(5, true);
    crate::remote::publish(&mut mailbox, 5, 8, false, target()).unwrap();
    assert_eq!(mailbox.state().shell, 3, "the held frame is still the one drawn");
    assert!(crate::remote::held_for_test(), "and its grid is kept");
    // A poll of an older generation: refused, nothing changes.
    assert!(matches!(
        crate::remote::publish(&mut mailbox, 4, 8, true, target()),
        Err(Error::StaleTarget)
    ));
    assert_eq!(mailbox.state().shell, 3);
    assert!(crate::remote::held_for_test());
    // The adopted render's first output: it is drawn, the held grid let go.
    crate::remote::publish(&mut mailbox, 5, 8, true, target()).unwrap();
    assert_eq!(mailbox.state().shell, 8);
    assert!(!crate::remote::held_for_test());
    // Nothing held: a pane switch draws at once, before its output.
    crate::remote::publish(&mut mailbox, 5, 9, false, target()).unwrap();
    assert_eq!(mailbox.state().shell, 9);
}

/// Review of PR #135: holding the frame captures the renderer on screen,
/// under the mailbox lock, whether its session's close (off the UI
/// thread) lands after the hold or before it. A render that has drawn
/// nothing never replaces it, and a close landing after a live pane
/// released it holds nothing again.
#[test]
fn holding_the_frame_captures_the_renderer_on_screen_whenever_its_session_closes() {
    // The closed slot is shared with the departed-pane tests.
    let _serial = crate::remote::departed_test_lock();
    let target = || Some(crate::model::FrameTarget::new("h", "t1"));
    for close_first in [false, true] {
        let shown = written((20, 4), (20, 4), 30);
        let (commands, _rx) = mpsc::sync_channel(1);
        let owner = operation_owner(commands);
        {
            let mut state = lock(&owner.state);
            state.render_id = 3;
            state.terminal = Some(shown.clone());
        }
        owner.heard.show();
        let id = 9_000_001;
        crate::remote::register_for_test(id, owner);
        let mut mailbox = crate::model::Mailbox::default();
        mailbox.hold(4);
        mailbox.set_shell(4, 3, target());
        mailbox.set_active(4, true);
        if close_first {
            crate::remote::close(id);
        }
        let captured = crate::remote::hold_frame_in(&mut mailbox, 5);
        assert_eq!(captured, Some(3));
        crate::remote::fill_held(3);
        // The adopted render is ready with nothing drawn: the frame stays.
        crate::remote::publish(&mut mailbox, 5, 8, false, target()).unwrap();
        assert_eq!(mailbox.state().shell, 3, "close first: {close_first}");
        // The held grid is the one on screen: it scrolls.
        let step: Value = serde_json::from_str(&crate::remote::scroll_held(1, false)).unwrap();
        assert_eq!(step["local_offset"], 1, "close first: {close_first}");
        assert_eq!(shown.grid().lock().display_offset(), 1);
        // Its first output: drawn, the held grid let go.
        crate::remote::publish(&mut mailbox, 5, 8, true, target()).unwrap();
        assert!(!crate::remote::held_for_test());
        // The old session's close, late: nothing is held again.
        crate::remote::close(id);
        assert!(!crate::remote::held_for_test(), "close first: {close_first}");
        crate::remote::publish(&mut mailbox, 5, 9, false, target()).unwrap();
        assert_eq!(mailbox.state().shell, 9, "nothing held: a pane switch draws at once");
    }
}

#[test]
fn a_held_frame_scrolls_its_own_history_with_no_link_and_lets_go_on_attach() {
    // The closed slot is shared with the departed-pane test.
    let _serial = crate::remote::departed_test_lock();
    let (tx, rx) = mpsc::sync_channel(16);
    let (commands, _credits) = mpsc::sync_channel(64);
    let slot = Arc::new(Mutex::new(Weak::new()));
    let output = StreamRead { rx, chunks: VecDeque::new(), commands: commands.clone(), channel: 9, session: slot.clone() };
    let input = StreamWrite { commands, channel: 9, to: StreamTo::Answers(DATA) };
    let session = gpui_rio::Session::start(output, input, |_, _| {}, crate::shell::theme(&crate::model::palette()), 20, 4).unwrap();
    *lock(&slot) = Arc::downgrade(&session);
    let lines: String = (0..30).map(|n| format!("line {n}\r\n")).collect();
    tx.send(Chunk::Data(lines.into_bytes())).unwrap();
    let deadline = Instant::now() + Duration::from_secs(5);
    while session.grid().lock().history_size() < 20 {
        assert!(Instant::now() < deadline, "the lines never reached the history");
        std::thread::sleep(Duration::from_millis(10));
    }
    // The link is gone: the stream ends, the grid stays.
    drop(tx);
    crate::remote::hold(1, session.clone());
    let offset = |reply: String| serde_json::from_str::<Value>(&reply).unwrap()["local_offset"].as_u64().unwrap();
    assert_eq!(offset(crate::remote::scroll_held(5, false)), 5);
    assert_eq!(offset(crate::remote::scroll_held(-2, false)), 3);
    assert!(session.screen_text().contains("line"));
    assert_eq!(offset(crate::remote::scroll_held(0, true)), 0);
    // Saved for its own pane only, then read back as the held frame.
    let path = std::env::temp_dir().join(format!("herdr-held-{}.snap", std::process::id()));
    let path = path.to_str().unwrap();
    assert!(!crate::remote::save_pane(0, "held-other", path).unwrap());
    crate::remote::closed_for_test(0, session.clone(), "t9");
    assert!(!crate::remote::save_pane(0, "held-other", path).unwrap());
    assert!(crate::remote::save_pane(0, "t9", path).unwrap());
    let id = crate::remote::open_saved(path).unwrap();
    let restored = crate::remote::renderer(id).unwrap();
    let deadline = Instant::now() + Duration::from_secs(5);
    while restored.is_alive() {
        assert!(Instant::now() < deadline);
        std::thread::sleep(Duration::from_millis(5));
    }
    assert_eq!(restored.screen_text(), session.screen_text());
    assert_eq!(offset(crate::remote::scroll_held(4, false)), 4);
    assert_eq!(session.grid().lock().display_offset(), 0, "the restored copy scrolls, not the old grid");
    std::fs::remove_file(path).unwrap();
    // A new pane attached: nothing is held, and a scroll is a no-op.
    crate::remote::release_held();
    assert_eq!(offset(crate::remote::scroll_held(5, false)), 0);
    assert!(crate::remote::renderer(id).is_none());
}
/// A grid for tests: 20x4, with `text` written into it.
fn grid_with(text: &str) -> Arc<gpui_rio::Session> {
    let (tx, rx) = mpsc::sync_channel(16);
    let (commands, _credits) = mpsc::sync_channel(64);
    let slot = Arc::new(Mutex::new(Weak::new()));
    let output = StreamRead { rx, chunks: VecDeque::new(), commands: commands.clone(), channel: 9, session: slot.clone() };
    let input = StreamWrite { commands, channel: 9, to: StreamTo::Answers(DATA) };
    let session = gpui_rio::Session::start(output, input, |_, _| {}, crate::shell::theme(&crate::model::palette()), 20, 4).unwrap();
    *lock(&slot) = Arc::downgrade(&session);
    tx.send(Chunk::Data(text.as_bytes().to_vec())).unwrap();
    drop(tx);
    let deadline = Instant::now() + Duration::from_secs(5);
    while !session.screen_text().contains(text) {
        assert!(Instant::now() < deadline, "the text never reached the grid");
        std::thread::sleep(Duration::from_millis(10));
    }
    session
}

/// A grid started at `start` (the phone's own size), then given the
/// core's `grid` before any byte (as an attach does), with `lines`
/// numbered rows written into it: "row 0" first, the caret on a blank row
/// after the last.
fn written(start: (u16, u16), grid: (u16, u16), lines: usize) -> Arc<gpui_rio::Session> {
    let (tx, rx) = mpsc::sync_channel(16);
    let (commands, _credits) = mpsc::sync_channel(64);
    let slot = Arc::new(Mutex::new(Weak::new()));
    let output = StreamRead { rx, chunks: VecDeque::new(), commands: commands.clone(), channel: 9, session: slot.clone() };
    let input = StreamWrite { commands, channel: 9, to: StreamTo::Answers(DATA) };
    let session = gpui_rio::Session::start(output, input, |_, _| {}, crate::shell::theme(&crate::model::palette()), start.0, start.1).unwrap();
    *lock(&slot) = Arc::downgrade(&session);
    session.set_grid(grid.0, grid.1);
    let text: String = (0..lines).map(|n| format!("row {n}\r\n")).collect();
    tx.send(Chunk::Data(text.into_bytes())).unwrap();
    drop(tx);
    let last = format!("row {}", lines - 1);
    let deadline = Instant::now() + Duration::from_secs(5);
    while !session.screen_text().contains(&last) || session.is_alive() {
        assert!(Instant::now() < deadline, "the rows never reached the grid");
        std::thread::sleep(Duration::from_millis(5));
    }
    session
}

/// What `offset` rows back must show on a `rows`-row screen after
/// `lines` numbered rows and a blank caret row: rows in order, newest last.
fn expected_back(lines: usize, rows: usize, offset: usize) -> Vec<String> {
    // Screen rows are the last `rows` of: row 0 .. row lines-1, then "".
    let all: Vec<String> = (0..lines).map(|n| format!("row {n}")).chain([String::new()]).collect();
    let bottom = all.len() - offset;
    all[bottom - rows..bottom].to_vec()
}

#[test]
fn scrolled_back_a_grid_shows_its_history_in_order_whatever_size_it_started_at() {
    for (start, grid) in [((20, 4), (20, 4)), ((20, 6), (20, 4)), ((20, 3), (20, 4)), ((30, 5), (20, 4))] {
        let session = written(start, grid, 30);
        let history = session.grid().lock().history_size();
        assert_eq!(history, 27, "{start:?} -> {grid:?}");
        for offset in [1, 5, 21, 27] {
            assert_eq!(rows_back(&session, offset as i32), expected_back(30, 4, offset), "{start:?} -> {grid:?} at {offset}");
        }
    }
}

#[test]
fn a_grid_made_smaller_then_larger_again_keeps_its_scrollback_in_order() {
    // Each size the phone's pane goes through (keyboard up and down, a
    // fold, the core's RESIZE): rows go into history and come back.
    for (lines, small) in [(8usize, 5u16), (8, 3), (30, 5), (30, 8), (12, 9)] {
        let session = written((20, 10), (20, 10), lines);
        let before = all_rows(&session);
        session.set_grid(20, small);
        session.set_grid(20, 10);
        let history = session.grid().lock().history_size();
        let after = all_rows(&session);
        assert_eq!(after.iter().filter(|r| !r.is_empty()).collect::<Vec<_>>(),
            before.iter().filter(|r| !r.is_empty()).collect::<Vec<_>>(),
            "{lines} rows, 10 -> {small} -> 10, history {history}");
        // No row is shown twice: history never repeats the screen.
        let mut seen = std::collections::HashSet::new();
        for row in after.iter().filter(|r| !r.is_empty()) {
            assert!(seen.insert(row.clone()), "{row} shown twice after 10 -> {small} -> 10: {after:?}");
        }
    }
}

/// A pane fed `chunks` in order, as one attach would deliver them.
fn painted(cols: u16, rows: u16, chunks: Vec<Vec<u8>>) -> Arc<gpui_rio::Session> {
    let (tx, rx) = mpsc::sync_channel(16);
    let (commands, _credits) = mpsc::sync_channel(64);
    let slot = Arc::new(Mutex::new(Weak::new()));
    let output = StreamRead { rx, chunks: VecDeque::new(), commands: commands.clone(), channel: 9, session: slot.clone() };
    let input = StreamWrite { commands, channel: 9, to: StreamTo::Answers(DATA) };
    let session = gpui_rio::Session::start(output, input, |_, _| {}, crate::shell::theme(&crate::model::palette()), cols, rows).unwrap();
    *lock(&slot) = Arc::downgrade(&session);
    for chunk in chunks {
        tx.send(Chunk::Data(chunk)).unwrap();
    }
    drop(tx);
    let deadline = Instant::now() + Duration::from_secs(5);
    while session.is_alive() {
        assert!(Instant::now() < deadline, "the paint was never parsed");
        std::thread::sleep(Duration::from_millis(5));
    }
    session
}

/// Item 77 (A): scrolling back showed the screen again, as if the rows
/// had rotated. Each core repaint (first paint, a RESIZE, showing the
/// viewer again) starts with ESC[2J, which copied the screen into the
/// phone's scrollback. The scrollback is the pane's history, once, and
/// meets the screen with no blank row between (rev-pr38's seam).
#[test]
fn core_repaints_never_copy_the_screen_into_the_scrollback() {
    let line = |name: &str, n: usize| format!("{name} {n}");
    // A pane longer than the screen: 30 history rows, a 10-row screen.
    let history: Vec<String> = (0..30).map(|n| line("old", n)).collect();
    let screen: Vec<String> = (0..10).map(|n| line("now", n)).collect();
    let first = core_paint(&history, &screen, 10);
    let again = core_paint(&[], &screen, 10);
    let pane = painted(20, 10, vec![first, again.clone(), again]);
    // Every row counts, blank ones too.
    let expected: Vec<String> = history.iter().chain(&screen).cloned().collect();
    assert_eq!(all_rows(&pane), expected);
    assert_eq!(pane.grid().lock().history_size(), history.len());
    // Every offset shows rows in order, newest at the bottom.
    let history_rows = pane.grid().lock().history_size();
    let top = rows_back(&pane, history_rows as i32);
    assert_eq!(top.first().map(String::as_str), Some("old 0"));
    // A pane that fits its screen has nothing to scroll back to, however often it is repainted.
    let short: Vec<String> = (0..4).map(|n| line("note", n)).collect();
    let fits = painted(20, 10, vec![core_paint(&[], &short, 10), core_paint(&[], &short, 10), core_paint(&[], &short, 10)]);
    assert_eq!(fits.grid().lock().history_size(), 0);
    assert_eq!(rows_back(&fits, 5), rows_back(&fits, 0), "nothing to scroll back to");
}

fn streamed(cols: u16, rows: u16, chunks: Vec<Chunk>) -> Arc<gpui_rio::Session> {
    let (tx, rx) = mpsc::sync_channel(64);
    let (commands, _credits) = mpsc::sync_channel(4096);
    let slot = Arc::new(Mutex::new(Weak::new()));
    let output = StreamRead { rx, chunks: VecDeque::new(), commands: commands.clone(), channel: 9, session: slot.clone() };
    let input = StreamWrite { commands, channel: 9, to: StreamTo::Answers(DATA) };
    let pane = gpui_rio::Session::start(output, input, |_, _| {}, crate::shell::theme(&crate::model::palette()), cols, rows).unwrap();
    *lock(&slot) = Arc::downgrade(&pane);
    pane.set_grid(cols, rows);
    for chunk in chunks {
        tx.send(chunk).unwrap();
    }
    drop(tx);
    let deadline = Instant::now() + Duration::from_secs(5);
    while pane.is_alive() {
        assert!(Instant::now() < deadline, "the stream was never parsed");
        std::thread::sleep(Duration::from_millis(5));
    }
    pane
}

/// Item 77 / review of #24: after the core resizes a pane it repaints
/// only its screen, and it may have moved more (or fewer) rows into its
/// history than the phone did. The repaint right after a RESIZE keeps the
/// phone's old screen in history, so no row is ever lost; at worst a few
/// show twice. Repaints without a RESIZE still copy nothing.
#[test]
fn a_core_resize_never_loses_a_row_whichever_side_moved_more() {
    let all: Vec<String> = (0..50).map(|n| format!("line {n}")).collect();
    let first = core_paint(&all[..40], &all[40..], 10);
    // The core moved 4 rows into its history (the phone moves 2), and the
    // core moved none on the way back (the phone pulls some back).
    for (rows, shown) in [(8u16, 6usize), (8, 8), (6, 6), (12, 10)] {
        let after = core_paint(&[], &all[all.len() - shown..], usize::from(rows));
        let pane = streamed(20, 10, vec![Chunk::Data(first.clone()), Chunk::Grid(20, rows), Chunk::Data(after)]);
        let rows_seen: Vec<String> = all_rows(&pane).into_iter().filter(|r| !r.is_empty()).collect();
        for line in &all {
            assert!(rows_seen.contains(line), "{line} lost at 10 -> {rows} rows: {rows_seen:?}");
        }
        // In order: each line first appears after the one before it.
        let firsts: Vec<usize> = all.iter().map(|l| rows_seen.iter().position(|r| r == l).unwrap()).collect();
        assert!(firsts.windows(2).all(|w| w[0] < w[1]), "out of order at 10 -> {rows}: {rows_seen:?}");
    }
    // A repaint with no resize before it copies nothing.
    let again = core_paint(&[], &all[40..], 10);
    let pane = streamed(20, 10, vec![Chunk::Data(first), Chunk::Data(again.clone()), Chunk::Data(again)]);
    let rows_seen: Vec<String> = all_rows(&pane).into_iter().filter(|r| !r.is_empty()).collect();
    assert_eq!(rows_seen, all);
}

/// With a core that sends its history after a RESIZE, the scrollback
/// becomes exactly the core's, whichever side moved more rows: the old
/// screen the phone keeps on the paint's first erase is cleared by the
/// ESC[3J that follows. No row is lost and none shows twice.
#[test]
fn a_history_repaint_after_a_resize_leaves_exactly_the_cores_scrollback() {
    let all: Vec<String> = (0..50).map(|n| format!("line {n}")).collect();
    let first = core_paint(&all[..40], &all[40..], 10);
    for (rows, shown) in [(8u16, 6usize), (8, 8), (6, 6), (12, 10)] {
        // The core's history after its own resize, with a row only it still holds.
        let at = all.len() - shown;
        let mut history = vec!["only the core".to_owned()];
        history.extend_from_slice(&all[..at]);
        let repaint = core_resize_paint(&history, &all[at..], usize::from(rows));
        let pane = streamed(20, 10, vec![Chunk::Data(first.clone()), Chunk::Grid(20, rows), Chunk::Data(repaint)]);
        let rows_seen: Vec<String> = all_rows(&pane).into_iter().filter(|r| !r.is_empty()).collect();
        let expected: Vec<String> = history.iter().chain(&all[at..]).cloned().collect();
        assert_eq!(rows_seen, expected, "10 -> {rows} rows");
    }
}

/// The core's policy (#88): a RESIZE is followed by ESC[3J and the
/// history only when the whole confirmed N fits; otherwise by a
/// screen-only paint with no ESC[3J. That paint must keep every row the
/// phone held, whichever side moved more rows, even when it arrives cut
/// into 3-byte pieces (escape sequences split across frames).
#[test]
fn a_screen_only_paint_after_a_resize_keeps_the_old_history() {
    let all: Vec<String> = (0..50).map(|n| format!("line {n}")).collect();
    let pieces = |bytes: Vec<u8>| bytes.chunks(3).map(|piece| Chunk::Data(piece.to_vec())).collect::<Vec<_>>();
    for (rows, shown) in [(8u16, 5usize), (8, 8), (6, 6), (12, 10)] {
        let mut chunks = pieces(core_paint(&all[..40], &all[40..], 10));
        chunks.push(Chunk::Grid(20, rows));
        // Screen-only: no ESC[3J, no history, just the core's screen.
        let screen_only = core_paint(&[], &all[all.len() - shown..], usize::from(rows));
        assert!(!screen_only.windows(4).any(|w| w == b"\x1b[3J"));
        chunks.extend(pieces(screen_only));
        let pane = streamed(20, 10, chunks);
        let rows_seen: Vec<String> = all_rows(&pane).into_iter().filter(|r| !r.is_empty()).collect();
        for line in &all {
            assert!(rows_seen.contains(line), "{line} lost at 10 -> {rows}: {rows_seen:?}");
        }
        let firsts: Vec<usize> = all.iter().map(|l| rows_seen.iter().position(|r| r == l).unwrap()).collect();
        assert!(firsts.windows(2).all(|w| w[0] < w[1]), "out of order at 10 -> {rows}: {rows_seen:?}");
    }
}

/// The core's repair (#88): a history replacement that was cut (live
/// output overflowed the backlog, or the line dropped) is sent again
/// whole later, with no RESIZE before it. Whatever the phone held then,
/// rows doubled by a screen-only paint or a replacement cut short, the
/// repair leaves exactly the core's scrollback.
#[test]
fn a_repair_without_a_resize_leaves_exactly_the_cores_scrollback() {
    let all: Vec<String> = (0..50).map(|n| format!("line {n}")).collect();
    let first = core_paint(&all[..40], &all[40..], 10);
    let screen_only = core_paint(&[], &all[42..], 8);
    let mut cut = core_resize_paint(&all[..42], &all[42..], 8);
    cut.truncate(cut.len() / 2);
    let repair = core_resize_paint(&all[..42], &all[42..], 8);
    let seen = |chunks: Vec<Chunk>| -> Vec<String> {
        all_rows(&streamed(20, 10, chunks)).into_iter().filter(|r| !r.is_empty()).collect()
    };
    for (name, before) in [("screen-only", screen_only), ("cut", cut)] {
        let held = || vec![Chunk::Data(first.clone()), Chunk::Grid(20, 8), Chunk::Data(before.clone())];
        assert_ne!(seen(held()), all, "{name}: the phone's rows differ before the repair");
        let mut repaired = held();
        repaired.push(Chunk::Data(repair.clone()));
        assert_eq!(seen(repaired), all, "{name}");
    }
}

/// A saved copy read back (a switch, a close or a checkpoint wrote it).
fn restored(session: &gpui_rio::Session, max_bytes: usize) -> Arc<gpui_rio::Session> {
    let bytes = crate::snapshot::encode(&session.grid().lock(), max_bytes);
    let (cols, rows) = session.grid_size();
    let copy = crate::snapshot::restore(crate::snapshot::Saved { cols, rows, pane: "t1".into(), bytes }).unwrap();
    let deadline = Instant::now() + Duration::from_secs(5);
    while copy.is_alive() {
        assert!(Instant::now() < deadline, "the copy was never parsed");
        std::thread::sleep(Duration::from_millis(5));
    }
    copy
}

#[test]
fn a_saved_copy_scrolls_back_through_the_same_history_in_order() {
    let session = written((20, 6), (20, 4), 30);
    let copy = restored(&session, crate::snapshot::MAX_BYTES);
    assert_eq!(copy.grid().lock().history_size(), 27);
    for offset in [1, 5, 21, 27] {
        assert_eq!(rows_back(&copy, offset), expected_back(30, 4, offset as usize), "at {offset}");
    }
}

#[test]
fn a_copy_cut_to_its_size_cap_keeps_the_newest_history_in_order() {
    let session = written((20, 4), (20, 4), 300);
    // Room for the screen and about 50 rows of history ("row NNN" + CRLF).
    let copy = restored(&session, 60 * 9);
    let history = copy.grid().lock().history_size();
    assert!((40..60).contains(&history), "kept {history} rows");
    for offset in [1, history / 2, history] {
        assert_eq!(rows_back(&copy, offset as i32), expected_back(300, 4, offset), "at {offset}");
    }
}

#[test]
fn a_grid_wider_than_the_pane_scrolls_back_in_order_and_keeps_its_pan() {
    // The core holds a 40-column grid; the phone's pane is 20 wide (#15).
    let session = written((20, 4), (40, 4), 30);
    assert_eq!(session.grid_size(), (40, 4));
    assert_eq!(rows_back(&session, 9), expected_back(30, 4, 9));
    // Scrolled back, the drawn window starts at the top row and the panned column.
    assert_eq!(gpui_rio::view_origin((40, 4), (20, 4), (3, 0), true, Some(12)), (0, 12));
    assert_eq!(gpui_rio::view_origin((40, 4), (20, 4), (3, 0), true, None), (0, 0));
}

#[test]
fn a_pane_switched_away_from_is_saved_once_from_the_kept_grid_and_the_slot_stays_bounded() {
    let _serial = crate::remote::departed_test_lock();
    let dir = std::env::temp_dir().join(format!("herdr-departed-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("p.snap");
    let path = path.to_str().unwrap();
    let read_back = |path: &str| {
        let saved = crate::snapshot::load(std::path::Path::new(path)).unwrap();
        let restored = crate::snapshot::restore(saved).unwrap();
        let deadline = Instant::now() + Duration::from_secs(5);
        while restored.is_alive() {
            assert!(Instant::now() < deadline);
            std::thread::sleep(Duration::from_millis(5));
        }
        restored.screen_text()
    };
    // Closed first, then looked at again and switched away from: the
    // switch's grid is the newer one and wins.
    crate::remote::closed_for_test(0, grid_with("old copy"), "dep-a");
    let newer = grid_with("new copy");
    crate::remote::depart(0, newer.clone(), "dep-a".into());
    assert!(crate::remote::save_pane(0, "dep-a", path).unwrap());
    assert!(read_back(path).contains("new copy"));
    // Freed once saved, and the older closed copy went with the switch.
    assert!(!crate::remote::departed_holds(&newer));
    assert!(!crate::remote::save_pane(0, "dep-a", path).unwrap());
    // Never more than DEPARTED_MAX grids: the oldest goes first.
    let grids: Vec<_> = (0..=crate::remote::DEPARTED_MAX).map(|n| grid_with(&format!("pane {n}"))).collect();
    for (n, grid) in grids.iter().enumerate() {
        crate::remote::depart(0, grid.clone(), format!("dep-b{n}"));
    }
    assert!(!crate::remote::departed_holds(&grids[0]));
    assert!(grids[1..].iter().all(crate::remote::departed_holds));
    assert!(!crate::remote::save_pane(0, "dep-b0", path).unwrap());
    // An empty pane id keeps nothing.
    let nameless = grid_with("nameless");
    crate::remote::depart(0, nameless.clone(), String::new());
    assert!(!crate::remote::departed_holds(&nameless));
    for n in 1..=crate::remote::DEPARTED_MAX {
        assert!(crate::remote::save_pane(0, &format!("dep-b{n}"), path).unwrap());
    }
    std::fs::remove_dir_all(&dir).unwrap();
}
/// Review #22 finding 2: two computers both have a t1. A save queued for
/// one computer's t1 must write that computer's grid, even after the
/// other's t1 was switched away from (or closed) before the save ran.
#[test]
fn a_saved_pane_is_the_grid_its_own_session_showed_never_another_computers_same_pane_id() {
    let _serial = crate::remote::departed_test_lock();
    let dir = std::env::temp_dir().join(format!("herdr-origin-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("a.snap");
    let path = path.to_str().unwrap();
    let text = |path: &str| {
        let copy = crate::snapshot::restore(crate::snapshot::load(std::path::Path::new(path)).unwrap()).unwrap();
        let deadline = Instant::now() + Duration::from_secs(5);
        while copy.is_alive() {
            assert!(Instant::now() < deadline);
            std::thread::sleep(Duration::from_millis(5));
        }
        copy.screen_text()
    };
    // Session 901 (computer A) leaves its t1; then session 902 (B) leaves its t1.
    crate::remote::depart(901, grid_with("host A data"), "t1".into());
    crate::remote::depart(902, grid_with("host B data"), "t1".into());
    // A's queued save runs now: A's grid, not B's.
    assert!(crate::remote::save_pane(901, "t1", path).unwrap());
    assert!(text(path).contains("host A data"));
    // B's is still kept for B, and a save for a session that kept nothing finds nothing.
    assert!(!crate::remote::save_pane(903, "t1", path).unwrap());
    assert!(crate::remote::save_pane(902, "t1", path).unwrap());
    assert!(text(path).contains("host B data"));
    // Closes are kept per session too: B's close does not drop A's switch copy, nor the reverse.
    crate::remote::depart(901, grid_with("A again"), "t1".into());
    crate::remote::closed_for_test(902, grid_with("B closed"), "t1");
    crate::remote::depart(902, grid_with("B moved"), "t2".into());
    assert!(crate::remote::save_pane(901, "t1", path).unwrap());
    assert!(text(path).contains("A again"));
    assert!(crate::remote::save_pane(902, "t1", path).unwrap());
    assert!(text(path).contains("B closed"));
    assert!(crate::remote::save_pane(902, "t2", path).unwrap());
    std::fs::remove_dir_all(&dir).unwrap();
}

/// Review #22 finding 4: the grid is copied under its lock and written
/// after it is released, so a save stuck on the disk never blocks the
/// painter (which takes the same lock).
#[test]
fn a_save_waiting_on_the_disk_does_not_hold_the_grid() {
    let _serial = crate::remote::departed_test_lock();
    let dir = std::env::temp_dir().join(format!("herdr-fifo-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("p.snap");
    // The save writes p.tmp first: a FIFO there blocks it until a reader opens it.
    let fifo = dir.join("p.tmp");
    let _ = std::fs::remove_file(&fifo);
    assert!(std::process::Command::new("mkfifo").arg(&fifo).status().unwrap().success());
    let grid = grid_with("painted");
    crate::remote::depart(904, grid.clone(), "t1".into());
    let target = path.to_str().unwrap().to_owned();
    let saver = std::thread::spawn(move || crate::remote::save_pane(904, "t1", &target));
    // Wait until the save is blocked opening the FIFO, then the grid must be free.
    std::thread::sleep(Duration::from_millis(300));
    assert!(!saver.is_finished(), "the save should be waiting on the FIFO");
    assert!(grid.grid().try_lock_unfair().is_some(), "the grid is locked during disk I/O");
    // Release the writer: read the FIFO to its end.
    let mut bytes = Vec::new();
    std::fs::File::open(&fifo).unwrap().read_to_end(&mut bytes).unwrap();
    // (A FIFO cannot be synced, so this save then fails; a file would not.)
    let _ = saver.join().unwrap();
    assert!(String::from_utf8_lossy(&bytes).contains("painted"));
    std::fs::remove_dir_all(&dir).unwrap();
}

#[test]
fn a_resize_inside_a_synchronized_update_flushes_it_at_the_old_grid_first() {
    // BSU, then a move to column 30 on a 20-column grid plus "A" (buffered
    // by the pending update), then RESIZE to 40, then ESU and a second move.
    let (tx, rx) = mpsc::sync_channel(16);
    let (commands, _credits) = mpsc::sync_channel(64);
    let slot = Arc::new(Mutex::new(Weak::new()));
    let output = StreamRead { rx, chunks: VecDeque::new(), commands: commands.clone(), channel: 9, session: slot.clone() };
    let input = StreamWrite { commands, channel: 9, to: StreamTo::Answers(DATA) };
    let session = gpui_rio::Session::start(output, input, |_, _| {}, crate::shell::theme(&crate::model::palette()), 20, 4).unwrap();
    assert!(session.set_grid(20, 4));
    *lock(&slot) = Arc::downgrade(&session);
    tx.send(Chunk::Data(b"\x1b[?2026h".to_vec())).unwrap();
    tx.send(Chunk::Data(b"\x1b[1;30HA".to_vec())).unwrap();
    tx.send(Chunk::Grid(40, 4)).unwrap();
    tx.send(Chunk::Data(b"\x1b[?2026l\x1b[2;30HB".to_vec())).unwrap();
    let cell = |row: usize, col: usize| {
        session.screen_text().lines().nth(row).and_then(|line| line.chars().nth(col)).unwrap_or(' ')
    };
    let deadline = Instant::now() + Duration::from_secs(2);
    while cell(1, 29) != 'B' {
        assert!(Instant::now() < deadline, "the content after ESU never rendered at the new grid:\n{}", session.screen_text());
        std::thread::sleep(Duration::from_millis(5));
    }
    assert_eq!(session.grid_size(), (40, 4));
    // The buffered move was parsed under the old 20-column grid: column 20.
    assert_eq!(cell(0, 19), 'A', "{}", session.screen_text());
    assert_eq!(cell(0, 29), ' ', "{}", session.screen_text());
}

#[test]
fn a_resize_never_overtakes_older_data_still_queued() {
    // DATA at the old grid, RESIZE, DATA: all queued before Rio parses any.
    let (tx, rx) = mpsc::sync_channel(16);
    let (commands, _credits) = mpsc::sync_channel(64);
    let slot = Arc::new(Mutex::new(Weak::new()));
    let output = StreamRead { rx, chunks: VecDeque::new(), commands: commands.clone(), channel: 9, session: slot.clone() };
    let input = StreamWrite { commands, channel: 9, to: StreamTo::Answers(DATA) };
    let session = gpui_rio::Session::start(output, input, |_, _| {}, crate::shell::theme(&crate::model::palette()), 20, 4).unwrap();
    assert!(session.set_grid(20, 4));
    // As attach does: the slot is set before the stream's first item.
    *lock(&slot) = Arc::downgrade(&session);
    // One burst, as the network thread queues it, before Rio parses any:
    // old DATA (go to row 1 column 30: on a 20-column grid, column 20),
    // RESIZE to 40 columns, new DATA (the same move: column 30).
    tx.send(Chunk::Data(b"\x1b[1;30HA".to_vec())).unwrap();
    tx.send(Chunk::Grid(40, 4)).unwrap();
    tx.send(Chunk::Data(b"\x1b[2;30HB".to_vec())).unwrap();
    let cell = |row: usize, col: usize| {
        session.screen_text().lines().nth(row).and_then(|line| line.chars().nth(col)).unwrap_or(' ')
    };
    let deadline = Instant::now() + Duration::from_secs(2);
    while cell(1, 29) != 'B' {
        assert!(Instant::now() < deadline, "later DATA never met the new grid:\n{}", session.screen_text());
        std::thread::sleep(Duration::from_millis(5));
    }
    assert_eq!(session.grid_size(), (40, 4));
    // The old DATA was parsed at the old grid: A sits in column 20, not 30.
    assert_eq!(cell(0, 19), 'A', "{}", session.screen_text());
    assert_eq!(cell(0, 29), ' ', "{}", session.screen_text());
}

// t21s's probes from the #27 review (gpui-pr27-artifacts), kept as regression tests.
fn reviewer_rows(chunks: Vec<Chunk>) -> Vec<String> {
    all_rows(&streamed(20, 10, chunks)).into_iter().filter(|s| !s.is_empty()).collect()
}

#[test]
fn reviewer_interrupted_paint_then_two_resizes_and_repair() {
    let all: Vec<String> = (0..70).map(|n| format!("row {n:03}")).collect();
    let first = core_paint(&all[..60], &all[60..], 10);
    let paint8 = core_resize_paint(&all[..62], &all[62..], 8);
    let paint6 = core_resize_paint(&all[..64], &all[64..], 6);
    let paint12 = core_resize_paint(&all[..58], &all[58..], 12);
    // Interrupt inside CAN/reset, ED3, history, the history/screen separator,
    // and final screen, then resize again. Final repair is unfragmented in
    // stream meaning only: DATA splits every escape into three-byte pieces.
    for cut in [0, 1, 2, 5, 20, 35, 45, 80, paint8.len()/2, paint8.len()-2, paint8.len()] {
        for (final_rows, final_paint) in [(6, &paint6), (12, &paint12)] {
            let mut chunks = vec![Chunk::Data(first.clone()), Chunk::Grid(20, 8)];
            chunks.extend(paint8[..cut].chunks(3).map(|b| Chunk::Data(b.to_vec())));
            chunks.push(Chunk::Grid(20, final_rows));
            chunks.extend(final_paint.chunks(3).map(|b| Chunk::Data(b.to_vec())));
            assert_eq!(reviewer_rows(chunks), all, "cut {cut}, final rows {final_rows}");
        }
    }
}

#[test]
fn reviewer_alt_resize_and_main_repair_keep_history() {
    let all: Vec<String> = (0..50).map(|n| format!("row {n:03}")).collect();
    let first = core_paint(&all[..40], &all[40..], 10);
    let enter = b"\x1b[?1049h\x1b[H\x1b[2JALT".to_vec();
    let alt = b"\x18\x1b[!p\x1b[?2026l\x1b[?1049l\x1b[?1047l\x1b[?47l\x1b[H\x1b[2J\x1b[?1049h\x1b[H\x1b[2JALT resized".to_vec();
    let repair = core_resize_paint(&all[..42], &all[42..], 8);
    let mut chunks = vec![Chunk::Data(first), Chunk::Data(enter), Chunk::Grid(20, 8)];
    chunks.extend(alt.chunks(3).map(|b| Chunk::Data(b.to_vec())));
    chunks.extend(repair.chunks(3).map(|b| Chunk::Data(b.to_vec())));
    assert_eq!(reviewer_rows(chunks), all);
}
