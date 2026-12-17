//! Raw SSH shells: the host's own login shell on a remote PTY, parsed and drawn
//! by the vendored Rio terminal instead of Herdr's protocol. Herdr's panes,
//! rail and agent status do not exist in this mode; the host's shell does.
use crate::{
    model::{self, Command, Palette},
    remote::{self, Error, Result},
    provider::Key,
};
use gpui_rio::{KeyPress, Session, TerminalColor, TerminalTheme, Then};
use herdr_remote_transport::{BridgeGuard, CancellationToken, ShellExit};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, VecDeque},
    sync::{
        Arc, LazyLock, Mutex, MutexGuard, PoisonError,
        atomic::{AtomicU64, Ordering},
        mpsc,
    },
    time::Duration,
};

/// Each shell holds an SSH connection, a runtime and a scrollback grid.
const MAX_SHELLS: usize = 4;
/// What remote programs are told they draw on; Rio implements xterm's set.
const TERM: &str = "xterm-256color";
/// How long the reader idles before flushing an unfinished synchronized update.
const READ_TIMEOUT: Duration = Duration::from_millis(50);

struct Shell {
    session: Arc<Session>,
    /// Set when the host ended the shell, not when the connection was lost.
    exit: ShellExit,
    guard: BridgeGuard,
    runtime: tokio::runtime::Runtime,
    /// Owned input whose outcome the phone waits for: its attempt, and the
    /// marker Rio's input thread fires once its bytes are written.
    outcomes: Arc<Waiting>,
}

static SHELLS: LazyLock<Mutex<HashMap<u64, Shell>>> = LazyLock::new(Default::default);
static NEXT_ID: AtomicU64 = AtomicU64::new(1);

fn shells() -> MutexGuard<'static, HashMap<u64, Shell>> {
    SHELLS.lock().unwrap_or_else(PoisonError::into_inner)
}

/// The palette as a terminal theme, so colour queries match what is drawn.
pub(crate) fn theme(palette: &Palette) -> TerminalTheme {
    let color = |rgb: u32| TerminalColor {
        r: (rgb >> 16) as u8,
        g: (rgb >> 8) as u8,
        b: rgb as u8,
    };
    TerminalTheme::new(
        color(palette.background),
        color(palette.foreground),
        palette.ansi.map(color),
    )
}

/// Connects, starts a login shell on a `columns` × `rows` PTY and returns its
/// handle. Blocks for the SSH handshake, so call it from a worker thread.
pub fn open(config: &str, credentials: &str, columns: u16, rows: u16) -> Result<u64> {
    if shells().len() >= MAX_SHELLS {
        return Err(Error::Capacity);
    }
    let (config, _) = remote::parse_config(config)?;
    let credentials = remote::parse_credentials(credentials)?;
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(1)
        .enable_all()
        .build()?;
    let ssh = runtime.block_on(herdr_remote_transport::connect(
        &config,
        credentials,
        CancellationToken::new(),
    ))?;
    let shell = runtime.block_on(ssh.into_shell(TERM, u32::from(columns), u32::from(rows)))?;
    let exit = shell.exit();
    let (socket, size, guard) = shell.into_parts();
    let started = (|| -> Result<Arc<Session>> {
        socket.set_read_timeout(Some(READ_TIMEOUT))?;
        let output = socket.try_clone()?;
        Ok(Session::start(
            output,
            socket,
            move |columns, rows| size.resize(u32::from(columns), u32::from(rows)),
            theme(&model::palette()),
            columns,
            rows,
        )?)
    })();
    let session = match started {
        Ok(session) => session,
        Err(error) => {
            runtime.block_on(guard.shutdown());
            return Err(error);
        }
    };
    let mut all = shells();
    if all.len() >= MAX_SHELLS {
        drop(all);
        runtime.block_on(guard.shutdown());
        return Err(Error::Capacity);
    }
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    all.insert(
        id,
        Shell {
            session,
            exit,
            guard,
            runtime,
            outcomes: Arc::default(),
        },
    );
    Ok(id)
}

pub fn session(id: u64) -> Option<Arc<Session>> {
    shells().get(&id).map(|shell| shell.session.clone())
}

/// Sends one mailbox command (the JSON `nativeTakeCommand` returns). False when
/// the shell's input queue is full and the command was not sent.
pub fn input(id: u64, raw: &str) -> Result<bool> {
    let command = model::parse_command(raw)?;
    let session = session(id).ok_or(Error::Closed)?;
    Ok(send(&session, &command))
}

/// Writes one owned input (`model::Command::Owned`) into the shell: bound by
/// the generation alone, it has no attach. All its bytes are admitted as one
/// item of Rio's input queue or none are (`{"outcome":"unwritten"}`, the queue
/// is full); else `{"outcome":"queued"}`, and an input with an attempt is
/// answered by [`outcomes`] once Rio's input thread wrote it, or
/// `{"outcome":"unsure"}` when its answer could not be asked for.
pub fn input_owned(id: u64, raw: &str) -> Result<String> {
    let Command::Owned { attempt, command, .. } = model::parse_command(raw)? else {
        return Err(Error::Input(crate::Error::InvalidCommand));
    };
    let (session, outcomes) = {
        let all = shells();
        let shell = all.get(&id).ok_or(Error::Closed)?;
        (shell.session.clone(), shell.outcomes.clone())
    };
    let outcome = write_owned(&session, &outcomes, &command, attempt)?;
    Ok(json!({"outcome":outcome}).to_string())
}

/// Owned shell input waiting for its answer: its attempt, and the marker.
type Waiting = Mutex<VecDeque<(String, mpsc::Receiver<()>)>>;

/// [`input_owned`]'s write of `command` into `session`, its answer awaited
/// in `waiting` under `attempt` ("" for none).
fn write_owned(session: &Session, waiting: &Waiting, command: &Command, attempt: String) -> Result<&'static str> {
    // A shell's submit key is Enter, and it has no send-now.
    let Some((parts, None, _)) = remote::owned_parts(session, &json!({}), command) else {
        return Err(Error::Input(crate::Error::InvalidKeys));
    };
    if !session.then(move |_| parts.into_iter().map(Then::Write).collect()) {
        return Ok("unwritten");
    }
    if attempt.is_empty() {
        return Ok("queued");
    }
    let (tx, rx) = mpsc::sync_channel(1);
    if !session.then(move |_| {
        let _ = tx.send(());
        Vec::new()
    }) {
        return Ok("unsure");
    }
    waiting.lock().unwrap_or_else(PoisonError::into_inner).push_back((attempt, rx));
    Ok("queued")
}

/// The outcomes of owned shell input answered since the last call, as
/// `remote::outcomes` answers them: `written` once Rio's input thread wrote
/// every byte to the SSH channel; `unsure` when it stopped first (a write
/// failed: some may have gone). A shell that is gone has none.
pub fn outcomes(id: u64) -> Value {
    shells().get(&id).map(|shell| shell.outcomes.clone()).map_or_else(|| json!([]), |waiting| answered(&waiting))
}

fn answered(waiting: &Waiting) -> Value {
    let mut waiting = waiting.lock().unwrap_or_else(PoisonError::into_inner);
    let mut answered = Vec::new();
    waiting.retain(|(attempt, rx)| {
        let outcome = match rx.try_recv() {
            Ok(()) => "written",
            Err(mpsc::TryRecvError::Empty) => return true,
            Err(mpsc::TryRecvError::Disconnected) => "unsure",
        };
        answered.push(json!({"attempt":attempt,"outcome":outcome}));
        false
    });
    Value::Array(answered)
}

/// Whether the remote shell is still running.
pub fn alive(id: u64) -> bool {
    session(id).is_some_and(|session| session.is_alive())
}

/// Whether the host ended the shell (it exited) rather than its connection
/// being lost: once `alive` is false, the phone says "exited" for the one and
/// offers a new shell for the other. Never replays anything either way.
pub fn exited(id: u64) -> bool {
    shells().get(&id).is_some_and(|shell| shell.exit.exited())
}

/// The rows on screen, for copying.
pub fn text(id: u64) -> Option<String> {
    session(id).map(|session| session.screen_text())
}

/// Forgets the shell and ends its SSH connection on a background thread, so
/// any thread may call this, including Android's UI thread.
pub fn close(id: u64) -> bool {
    let Some(Shell { guard, runtime, .. }) = shells().remove(&id) else {
        return false;
    };
    // If no thread can start, the guard's drop still cancels the connection.
    let _ = std::thread::Builder::new()
        .name("herdr-shell-close".into())
        .spawn(move || {
            runtime.block_on(guard.shutdown());
            drop(runtime);
        });
    true
}

pub(crate) fn send(session: &Session, command: &Command) -> bool {
    match command {
        Command::Text { text } => session.type_text(text),
        Command::Keys { keys } => keys.iter().all(|key| send_key(session, key)),
        Command::Submit { text } => session.type_text(text) && send_key(session, "enter"),
        Command::Compose { text } => compose(session, text, Key::Enter),
        Command::Enter {} => session.key(&Key::Enter.press()),
        // Written only through the session that checks their target and intent.
        Command::Close | Command::SendNow { .. } | Command::Owned { .. } => false,
    }
}

/// A composer message: one paste, then `submit`, the key that submits to
/// the program on screen (`provider::Input::submit`), encoded for the
/// keyboard mode the program asked for.
pub(crate) fn compose(session: &Session, text: &str, submit: Key) -> bool {
    session.paste(text) && session.key(&submit.press())
}

/// One of the app's key names (see `model::valid_key`) as a terminal key.
/// Single characters that are not terminal keys (space, digits, y/n) are typed.
fn send_key(session: &Session, name: &str) -> bool {
    let (press, plain) = press_for(name);
    if session.key(&press) {
        return true;
    }
    match &press.text {
        Some(text) if plain => session.type_text(text),
        _ => false,
    }
}

/// What [`send_key`] would send for `name`, without sending it: for a caller
/// that writes on its own ordered path. None when it is no terminal key.
pub(crate) fn key_bytes(session: &Session, name: &str) -> Option<Vec<u8>> {
    let (press, plain) = press_for(name);
    if let Some(bytes) = session.key_bytes(&press) {
        return Some(bytes);
    }
    match &press.text {
        Some(text) if plain => Some(session.text_bytes(text)),
        _ => None,
    }
}

/// `name` as a key press, and whether it has no modifier.
fn press_for(name: &str) -> (KeyPress, bool) {
    let (modifier, key) = name.split_once('+').unwrap_or(("", name));
    let key = if key == "esc" { "escape" } else { key };
    let typed = if key == "space" { " " } else { key };
    let press = KeyPress {
        key: key.into(),
        control: modifier == "ctrl",
        alt: modifier == "alt",
        shift: modifier == "shift",
        text: (typed.chars().count() == 1).then(|| typed.into()),
    };
    (press, modifier.is_empty())
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]
    use super::{Command, close, compose, input, send, theme};
    use crate::provider::Key;
    use crate::{model, remote::Error};
    use gpui_rio::Session;
    use std::{io::Read, os::unix::net::UnixStream, time::Duration};

    /// The composer's message into a raw shell: its bytes admitted whole as
    /// one item, then answered `written` once Rio's input thread wrote them
    /// to the stream, never at admission.
    #[test]
    fn an_owned_message_is_answered_written_once_its_bytes_are_written() {
        use super::{answered, write_owned};
        use serde_json::json;
        let (local, mut remote) = UnixStream::pair().unwrap();
        local.set_read_timeout(Some(Duration::from_millis(20))).unwrap();
        remote.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let session = Session::start(local.try_clone().unwrap(), local, |_, _| {}, theme(&model::palette()), 80, 24).unwrap();
        let waiting = std::sync::Mutex::default();
        let compose = Command::Compose { text: "ls -l".into() };
        assert_eq!(write_owned(&session, &waiting, &compose, "m1".into()).unwrap(), "queued");
        let mut received = vec![0; 6];
        remote.read_exact(&mut received).unwrap();
        assert_eq!(received, b"ls -l\r");
        let until = std::time::Instant::now() + Duration::from_secs(2);
        loop {
            let done = answered(&waiting);
            if done != json!([]) {
                assert_eq!(done, json!([{"attempt":"m1","outcome":"written"}]));
                break;
            }
            assert!(std::time::Instant::now() < until, "never answered");
            std::thread::sleep(Duration::from_millis(5));
        }
        let send_now = Command::SendNow { provider: "claude".into(), within_ms: 100, alone: false };
        assert!(matches!(write_owned(&session, &waiting, &send_now, "m2".into()), Err(Error::Input(_))));
    }

    #[test]
    fn commands_become_the_bytes_a_shell_expects() {
        let (local, mut remote) = UnixStream::pair().unwrap();
        local
            .set_read_timeout(Some(Duration::from_millis(20)))
            .unwrap();
        remote
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let session = Session::start(
            local.try_clone().unwrap(),
            local,
            |_, _| {},
            theme(&model::palette()),
            80,
            24,
        )
        .unwrap();
        let keys = [
            "ctrl+c",
            "esc",
            "alt+x",
            "space",
            "y",
            "7",
            "shift+tab",
            "up",
            "f5",
            "backspace",
        ];
        assert!(send(
            &session,
            &Command::Keys {
                keys: keys.map(String::from).to_vec()
            }
        ));
        assert!(send(&session, &Command::Submit { text: "ls".into() }));
        assert!(send(&session, &Command::Text { text: "é".into() }));
        // Not bracketed: the shell never enabled bracketed paste. Escapes are
        // dropped and line breaks become carriage returns before the Enter.
        assert!(send(
            &session,
            &Command::Compose {
                text: "a\nb\x1b".into()
            }
        ));
        // The composer's Enter button: a shell's submit key is Enter.
        assert!(send(&session, &Command::Enter {}));
        let expected = "\x03\x1b\x1bx y7\x1b[Z\x1b[A\x1b[15~\x7fls\réa\rb\r\r".as_bytes();
        let mut received = vec![0; expected.len()];
        remote.read_exact(&mut received).unwrap();
        assert_eq!(received, expected);
    }

    /// A composer message ends in the provider's submit key, encoded for
    /// the keyboard mode the program asked for: Antigravity's Ctrl+Enter is
    /// xterm's modifyOtherKeys form until it pushes the kitty keyboard
    /// protocol, then CSI 13;5u. Its send-now Alt+M likewise. Never Escape.
    #[test]
    fn a_compose_ends_in_the_submit_key_for_the_keyboard_mode() {
        use std::io::Write;
        let (local, mut remote) = UnixStream::pair().unwrap();
        local
            .set_read_timeout(Some(Duration::from_millis(20)))
            .unwrap();
        remote
            .set_read_timeout(Some(Duration::from_secs(3)))
            .unwrap();
        let session = Session::start(
            local.try_clone().unwrap(),
            local,
            |_, _| {},
            theme(&model::palette()),
            80,
            24,
        )
        .unwrap();
        let mut draw = remote.try_clone().unwrap();
        let mut read = |expected: &[u8]| {
            let mut received = vec![0; expected.len()];
            remote.read_exact(&mut received).unwrap();
            assert_eq!(received, expected, "{}", String::from_utf8_lossy(&received));
        };
        let alt_m = Command::Keys { keys: vec![Key::AltM.name().into()] };
        assert!(compose(&session, "one\ntwo", Key::CtrlEnter));
        read(b"one\rtwo\x1b[27;5;13~");
        assert!(send(&session, &alt_m));
        read(b"\x1bm");
        assert!(compose(&session, "a", Key::Enter));
        read(b"a\r");
        // The program pushes the kitty keyboard protocol (disambiguate).
        draw.write_all(b"\x1b[>1u").unwrap();
        let deadline = std::time::Instant::now() + Duration::from_secs(3);
        while session.key_bytes(&Key::CtrlEnter.press()).is_none_or(|b| b != b"\x1b[13;5u") {
            assert!(std::time::Instant::now() < deadline, "the kitty protocol never took effect");
            std::thread::sleep(Duration::from_millis(5));
        }
        assert!(compose(&session, "b", Key::CtrlEnter));
        read(b"b\x1b[13;5u");
        assert!(send(&session, &alt_m));
        read(b"\x1b[109;3u");
        assert!(compose(&session, "c", Key::Enter));
        read(b"c\r");
    }

    /// Alt+letter is ESC and the key, unless the program pushed a kitty
    /// flag that replaces it: disambiguation (1) or all keys as escape codes
    /// (8). Alternate keys (4) alone only adds fields to keys already
    /// reported as CSI u, so Alt+X stays ESC x.
    #[test]
    fn alt_keys_follow_only_the_kitty_flags_that_replace_esc_prefixes() {
        use std::io::Write;
        for (flags, expected) in [
            (&b""[..], &b"\x1bx"[..]),
            (b"\x1b[>4u", b"\x1bx"),
            (b"\x1b[>1u", b"\x1b[120;3u"),
            (b"\x1b[>8u", b"\x1b[120;3u"),
            (b"\x1b[>5u", b"\x1b[120;3u"),
        ] {
            let (local, mut remote) = UnixStream::pair().unwrap();
            local.set_read_timeout(Some(Duration::from_millis(20))).unwrap();
            remote.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
            let session = Session::start(local.try_clone().unwrap(), local, |_, _| {}, theme(&model::palette()), 80, 24).unwrap();
            // A marker after the flags: once it is on screen, the flags took effect.
            remote.write_all(flags).unwrap();
            remote.write_all(b"ready").unwrap();
            let deadline = std::time::Instant::now() + Duration::from_secs(3);
            while !session.live_screen_text().contains("ready") {
                assert!(std::time::Instant::now() < deadline, "never drew");
                std::thread::sleep(Duration::from_millis(5));
            }
            let alt_x = Command::Keys { keys: vec!["alt+x".into()] };
            assert!(send(&session, &alt_x));
            let mut received = vec![0; expected.len()];
            remote.read_exact(&mut received).unwrap();
            assert_eq!(received, expected, "{}", String::from_utf8_lossy(flags));
        }
    }

    #[test]
    fn unknown_shells_fail_closed() {
        assert!(matches!(
            input(u64::MAX, r#"{"type":"text","text":"x"}"#),
            Err(Error::Closed)
        ));
        // Invalid commands are refused before any shell is looked up.
        assert!(matches!(
            input(u64::MAX, r#"{"type":"close"}"#),
            Err(Error::Input(_))
        ));
        assert!(!super::alive(u64::MAX));
        assert!(super::text(u64::MAX).is_none());
        assert!(!close(u64::MAX));
    }
}
