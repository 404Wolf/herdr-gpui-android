//! t217's review probes on fc3d430 (PR #29), kept: explicit state
//! transitions, frames captured on a socket pair, no timing guesses.

#![allow(clippy::unwrap_used, clippy::expect_used)]
use super::*;
use crate::remote::{Heard, State};
use herdr_remote_transport::CancellationToken;
use std::sync::{Mutex, atomic::AtomicBool};

fn owner() -> Arc<Session> {
    let (commands, _) = mpsc::sync_channel(256);
    Arc::new(Session {
        id: 0,
        state: Mutex::new(State::new(json!({"revision":0,"panes":[]}))),
        cancel: CancellationToken::new(),
        commands,
        focus: Mutex::new(None),
        heard: Heard::default(),
        visible: AtomicBool::new(true),

        input: Arc::new(crate::remote::InputGate::open()),
        uses: Box::leak(Box::new(crate::remote::LastUse::new())),
    })
}

/// After an automatic reconnect attached with an old idle_ms: focused,
/// not yet visible, waiting for the view's measured RESIZE.
fn awaiting_measurement(owner: &Arc<Session>) -> (Connection<'_>, UnixStream) {
    let (socket, peer) = UnixStream::pair().unwrap();
    peer.set_nonblocking(true).unwrap();
    let connection = Connection {
        socket: Link::new(socket, &owner.heard),
        late_replies: 0,
        commands: None,
        decoder: Decoder::default(),
        owner,
        serial: 1,
        channel: 2,
        output: None,
        events: 1,
        event_carry: Vec::new(),
        dirty: false,
        negotiated: false,
        claim: Claim {
            offered: true,
            frames: true,
            attached_at: Some(Instant::now()),
            ..Claim::default()
        },
        history_on_resize: false,
        reattach: None,
        reattached_at: None,
        ended: None,
        automatic_input: true,
        transcripts: false,
        held: None,
        focus: Focus {
            offered: true,
            frames: true,
            on: true,
            uses: owner.uses.count(),
            ..Focus::default()
        },
        painted: false,
        ping: Ping::new(),
    admitting: None,
    };
    (connection, peer)
}

#[test]
fn a_refused_attach_with_nothing_to_fall_back_to_is_ready_with_no_pane_and_says_why() {
    let mut view = json!({"state":"connecting","pane_id":"","revision":3});
    refused(&mut view, "t1b6", &"x".repeat(500));
    assert_eq!(view["state"], "ready");
    assert_eq!(view["pane_id"], "");
    assert_eq!(view["refused"]["terminal"], "t1b6");
    assert_eq!(view["refused"]["reason"].as_str().unwrap().chars().count(), 240);
    assert_ne!(view["revision"], 3, "the view changed, so the phone reads it");
}

/// A session whose link tore ends without its framed goodbye: focus,
/// visibility and detach frames would be read as the torn frame's rest.
#[test]
fn a_torn_link_says_no_goodbye() {
    let owner = owner();
    let (mut connection, mut peer) = awaiting_measurement(&owner);
    connection.socket.torn = true;
    connection.release();
    let mut byte = [0];
    assert!(matches!(peer.read(&mut byte), Err(error) if error.kind() == io::ErrorKind::WouldBlock));
    // Untorn, the same release says goodbye.
    connection.socket.torn = false;
    connection.release();
    assert!(!frames(&mut peer).is_empty());
}

/// Audit A5: keys typed while a command runs on the machine go out before its reply.
#[test]
fn typing_flows_while_a_slow_call_waits() {
    let owner = owner();
    let (mut connection, mut peer) = awaiting_measurement(&owner);
    connection.socket.stream.set_read_timeout(Some(Duration::from_millis(10))).unwrap();
    let (tx, rx) = mpsc::sync_channel(8);
    connection.commands = Some(&rx);
    tx.send(Operation::Frame(2, 0, b"typed".to_vec())).unwrap();
    // No reply comes: the call times out, but the keys left while it waited.
    let commands = connection.commands;
    let short = Duration::from_millis(80);
    let result = connection.call_pumping("machine.exec", json!({"argv":["true"]}), short, commands);
    assert!(matches!(result, Err(Error::Timeout { .. })), "{result:?}");
    let sent = frames(&mut peer);
    assert!(sent.iter().any(|(channel, kind, bytes)| (*channel, *kind) == (2, 0) && bytes == b"typed"), "{sent:?}");
    // An operation that needs the RPC slot waits for the reply instead of going out.
    let (reply, _) = mpsc::sync_channel(1);
    tx.send(Operation::Action("tab.new".into(), reply, None, owner.input.ticket().unwrap())).unwrap();
    let _ = connection.call_pumping("machine.exec", json!({"argv":["true"]}), short, commands);
    assert!(matches!(connection.held, Some(Operation::Action(..))));
}

#[test]
fn the_phone_waits_longer_than_the_core_was_asked_to_take() {
    assert_eq!(rpc_wait(&json!({})), Duration::from_secs(15));
    assert_eq!(rpc_wait(&json!({"timeout":5})), Duration::from_secs(15));
    assert_eq!(rpc_wait(&json!({"timeout":20})), Duration::from_secs(25));
    assert_eq!(rpc_wait(&json!({"timeout":100000})), Duration::from_secs(120));
    assert_eq!(rpc_wait(&json!({"timeout":"20"})), Duration::from_secs(15));
}

#[test]
fn a_reply_to_a_call_given_up_on_is_dropped_and_the_next_call_still_gets_its_own() {
    assert_eq!(reply_order(&json!(4), 4), ReplyOrder::This);
    assert_eq!(reply_order(&json!(3), 4), ReplyOrder::Late);
    assert_eq!(reply_order(&json!(5), 4), ReplyOrder::Unknown);
    assert_eq!(reply_order(&json!("4"), 4), ReplyOrder::Unknown);
    let owner = owner();
    let (mut connection, mut peer) = awaiting_measurement(&owner);
    connection.socket.stream.set_read_timeout(Some(Duration::from_millis(10))).unwrap();
    // The first call times out: a typed Timeout, never "uncorrelated" or Closed.
    let first = connection.call_within("machine.exec", json!({}), Duration::from_millis(60));
    assert!(matches!(&first, Err(Error::Timeout { method }) if method == "machine.exec"), "{first:?}");
    let asked: Vec<Value> = frames(&mut peer).into_iter().map(|(_, _, b)| serde_json::from_slice(&b).unwrap()).collect();
    let late = asked[0]["id"].as_u64().unwrap();
    // Its reply arrives during the next call, before that call's own reply.
    let reply = |id: u64, result: Value| {
        serde_json::to_vec(&json!({"jsonrpc":"2.0","id":id,"result":result})).unwrap()
    };
    write_frame(&mut peer, 0, 0, &reply(late, json!({"stdout":"late"}))).unwrap();
    write_frame(&mut peer, 0, 0, &reply(late + 1, json!({"stdout":"mine"}))).unwrap();
    let second = connection.call("terminal.list", json!({})).unwrap();
    assert_eq!(second["stdout"], "mine");
    assert_eq!(connection.late_replies, 1);
    // A reply this session never asked for still ends it as a protocol error.
    write_frame(&mut peer, 0, 0, &reply(late + 9, json!({}))).unwrap();
    let third = connection.call_within("doc.get", json!({}), Duration::from_secs(2));
    assert!(matches!(third, Err(Error::Protocol(_))), "{third:?}");
}

fn frames(peer: &mut UnixStream) -> Vec<(u32, u8, Vec<u8>)> {
    let mut bytes = Vec::new();
    let result = peer.read_to_end(&mut bytes);
    assert!(matches!(result, Err(e) if e.kind() == io::ErrorKind::WouldBlock));
    let mut decoder = Decoder { bytes };
    let mut frames = Vec::new();
    while let Some(frame) = decoder.next().unwrap() {
        frames.push((frame.channel, frame.kind, frame.bytes));
    }
    frames
}

#[test]
fn a_touch_while_waiting_for_size_is_reported_when_the_pane_is_shown() {
    let owner = owner();
    let (mut connection, mut peer) = awaiting_measurement(&owner);
    owner.uses.mark();
    connection.sync_focus().unwrap();
    assert!(frames(&mut peer).is_empty());
    connection.resize(90, 40).unwrap();
    connection.sync_claim(90, 40).unwrap();
    connection.sync_focus().unwrap();
    let kinds: Vec<_> = frames(&mut peer).into_iter().map(|(_, kind, _)| kind).collect();
    assert_eq!(
        kinds,
        [RESIZE, VISIBILITY, WINDOW_FOCUS],
        "the touch after attach must refresh the old attach idle_ms when shown"
    );
}

#[test]
fn an_untouched_reconnect_is_shown_without_a_focus_frame() {
    let owner = owner();
    let (mut connection, mut peer) = awaiting_measurement(&owner);
    connection.resize(90, 40).unwrap();
    connection.sync_claim(90, 40).unwrap();
    connection.sync_focus().unwrap();
    let kinds: Vec<_> = frames(&mut peer).into_iter().map(|(_, kind, _)| kind).collect();
    assert_eq!(kinds, [RESIZE, VISIBILITY], "its attach's idle_ms stands");
}

#[test]
fn hiding_before_first_measurement_unfocuses_the_focused_attach() {
    let owner = owner();
    let (mut connection, mut peer) = awaiting_measurement(&owner);
    owner.visible.store(false, Ordering::Relaxed);
    connection.sync_claim(90, 40).unwrap();
    connection.sync_focus().unwrap();
    assert_eq!(
        frames(&mut peer),
        [(2, WINDOW_FOCUS, vec![0])],
        "the focused attach must receive 0 even though VISIBILITY is already 0"
    );
}

#[test]
fn first_use_after_hide_bypasses_the_existing_rate_limit() {
    let owner = owner();
    let (mut connection, mut peer) = awaiting_measurement(&owner);
    connection.claim.shown = true;
    connection.focus.sent_at = Some(Instant::now());
    owner.visible.store(false, Ordering::Relaxed);
    connection.sync_claim(90, 40).unwrap();
    assert_eq!(
        frames(&mut peer),
        [(2, WINDOW_FOCUS, vec![0]), (2, VISIBILITY, vec![0])]
    );
    owner.visible.store(true, Ordering::Relaxed);
    connection.resize(90, 40).unwrap();
    connection.sync_claim(90, 40).unwrap();
    owner.uses.mark();
    connection.sync_focus().unwrap();
    let frames = frames(&mut peer);
    assert_eq!(frames.last(), Some(&(2, WINDOW_FOCUS, vec![1])));
}
