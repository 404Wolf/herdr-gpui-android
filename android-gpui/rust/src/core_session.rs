//! Core framing, request correlation and terminal stream ownership.
use crate::remote::{Error, Operation, Result, Session, bump, lock};
use crate::provider::{Key, Provider};
use serde_json::{Value, json};
use std::{
    collections::VecDeque,
    io::{self, Read, Write},
    os::unix::net::UnixStream,
    sync::{
        Arc, Mutex, Weak,
        atomic::{AtomicU64, Ordering},
        mpsc,
    },
    time::{Duration, Instant},
};
const MAX_FRAME: usize = 16 * 1024 * 1024;
/// A render id no session uses yet, for a terminal the UI draws.
pub(crate) fn next_render_id() -> u64 {
    NEXT_RENDER.fetch_add(1, Ordering::Relaxed)
}
const RENDER_ID_BASE: u64 = 1 << 32;
static NEXT_RENDER: AtomicU64 = AtomicU64::new(RENDER_ID_BASE);

#[derive(Debug, PartialEq)]
struct Frame {
    channel: u32,
    kind: u8,
    bytes: Vec<u8>,
}
#[derive(Default)]
struct Decoder {
    bytes: Vec<u8>,
}
impl Decoder {
    fn next(&mut self) -> Result<Option<Frame>> {
        if self.bytes.len() < 9 {
            return Ok(None);
        }
        let len =
            u32::from_le_bytes(self.bytes[5..9].try_into().map_err(|_| Error::Config)?) as usize;
        if len > MAX_FRAME {
            return Err(Error::Protocol("oversized frame".into()));
        }
        if self.bytes.len() < 9 + len {
            return Ok(None);
        }
        let frame = Frame {
            channel: u32::from_le_bytes(self.bytes[..4].try_into().map_err(|_| Error::Config)?),
            kind: self.bytes[4],
            bytes: self.bytes[9..9 + len].to_vec(),
        };
        self.bytes.drain(..9 + len);
        Ok(Some(frame))
    }
}
fn write_frame(socket: &mut impl Write, channel: u32, kind: u8, bytes: &[u8]) -> Result<()> {
    if bytes.len() > MAX_FRAME {
        return Err(Error::Capacity);
    }
    socket.write_all(&frame_header(channel, kind, bytes.len()))?;
    socket.write_all(bytes)?;
    Ok(())
}
/// The session's end of its socket to the core.
///
/// Silence is judged on reads alone (`Heard`): bytes a local buffer took are
/// never proof that the core is alive. While a frame is being written,
/// though, the session cannot read, and no ping can go inside the frame, so
/// its silence is no verdict then: the time spent in writes does not count
/// as quiet (`Heard::deaf`). A write is judged on its own progress instead:
/// one that takes no byte for [`WRITE_STALL`] fails with `TimedOut`, and
/// each byte taken restarts that wait (taking bytes only suspends the
/// verdict, it proves nothing). The socket's own write timeout is a short
/// [`WRITE_SLICE`], so a stall is seen within a slice of its true length.
///
/// A failed write may have left part of a frame on the stream: the link is
/// then torn, refuses every later write, and the session ends without its
/// framed goodbye (`Connection::release`).
struct Link<'a, S> {
    stream: S,
    heard: &'a crate::remote::Heard,
    torn: bool,
}
impl<'a, S> Link<'a, S> {
    fn new(stream: S, heard: &'a crate::remote::Heard) -> Self {
        Self { stream, heard, torn: false }
    }
}
impl<S: Read> Read for Link<'_, S> {
    fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
        self.stream.read(bytes)
    }
}
impl<S: Write> Write for Link<'_, S> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if self.torn {
            return Err(io::ErrorKind::BrokenPipe.into());
        }
        if bytes.is_empty() {
            return Ok(0);
        }
        let _deaf = self.heard.deaf();
        let waiting = Instant::now();
        let written = loop {
            match self.stream.write(bytes) {
                Err(error)
                    if matches!(
                        error.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut | io::ErrorKind::Interrupted
                    ) =>
                {
                    if waiting.elapsed() >= WRITE_STALL {
                        break Err(io::ErrorKind::TimedOut.into());
                    }
                }
                Ok(0) => break Err(io::ErrorKind::WriteZero.into()),
                done => break done,
            }
        };
        self.torn = written.is_err();
        written
    }
    fn flush(&mut self) -> io::Result<()> {
        self.stream.flush()
    }
}
/// How long a write may take no byte before the path counts as dead. A write
/// that keeps moving, however slowly, is never cut by it.
///
/// 12 s, not the 4 s a silent link takes to be dropped (2 s in doubt, 2 s
/// more: LinkMachine): the bytes this socket's peer (the local bridge) takes
/// come in bursts as its own and TCP's buffers drain, so on a slow uplink a
/// working upload can see several seconds with no local progress. Until the
/// transport reports its own progress (R2: `TCP_USER_TIMEOUT`, a probe beside
/// an upload), not cutting a working upload is preferred over finding a path
/// dead mid-upload sooner. Silence when no write is in progress is still
/// judged on reads after 2 s. R2 brings this back down.
const WRITE_STALL: Duration = Duration::from_secs(12);
/// The socket's write timeout: how often a blocked write looks at the clock.
const WRITE_SLICE: Duration = Duration::from_millis(250);
/// Answers an action or a file put. A transport failure during it (a write
/// stalled past [`WRITE_STALL`], a read error) ends the session as well: a frame
/// may be half written, so nothing more can go on this stream. Its caller is
/// told the session closed.
fn answer(reply: &mpsc::SyncSender<Result<String>>, done: Result<String>) -> Result<()> {
    match done {
        Err(Error::Io(error)) => {
            let _ = reply.send(Err(Error::Closed));
            Err(error.into())
        }
        done => {
            let _ = reply.send(done);
            Ok(())
        }
    }
}
/// Whether a held message (or a send-now press) may still be written: the
/// same attach on screen, the send-now's agent still working, and the phone's
/// input gate open in the epoch it was encoded in, all read under the state
/// lock. Asked right before each of its parts.
fn compose_holds(owner: &Session, compose: &crate::remote::Compose) -> bool {
    let state = lock(&owner.state);
    owner.input.admits(compose.ticket)
        && state.render_id == compose.attach
        && compose.only_if.is_none_or(|intent| intent.holds(&state.view, Instant::now()))
}
/// Writes `parts` on `channel` as DATA frames, each only while `holds()`
/// (read right before it): `Written` when all went, `Unwritten` when none
/// did, `Unsure` when some did (or a write failed: then with its error).
fn write_parts(
    socket: &mut impl Write,
    channel: u32,
    parts: &[Vec<u8>],
    mut holds: impl FnMut() -> bool,
) -> (crate::remote::Typed, Result<()>) {
    use crate::remote::Typed;
    for (at, part) in parts.iter().enumerate() {
        if !holds() {
            return (if at == 0 { Typed::Unwritten } else { Typed::Unsure }, Ok(()));
        }
        if let Err(error) = write_frame(socket, channel, DATA, part) {
            // Some of it may have left: the paste may sit unsent in the input box.
            return (Typed::Unsure, Err(error));
        }
    }
    (Typed::Written, Ok(()))
}
fn frame_header(channel: u32, kind: u8, len: usize) -> [u8; 9] {
    let mut header = [0; 9];
    header[..4].copy_from_slice(&channel.to_le_bytes());
    header[4] = kind;
    header[5..].copy_from_slice(&(len as u32).to_le_bytes());
    header
}
/// The view after herdr-core refused to attach `terminal` and nothing else is attached: ready
/// with no pane, and why, so the phone stops waiting for a landing that will not come.
fn refused(view: &mut Value, terminal: &str, why: &str) {
    view["state"] = json!("ready");
    view["pane_id"] = json!("");
    view["refused"] = json!({"terminal": terminal, "reason": why.chars().take(240).collect::<String>()});
    view["status"] = json!("herdr-core refused that terminal");
    bump(view);
}

/// How long the phone waits for an RPC: 15 s, or longer than the core itself was asked to
/// take (`machine.exec`'s `timeout`, in seconds) plus a margin, so the phone never gives up on a
/// command the computer is still allowed to run.
fn rpc_wait(params: &Value) -> Duration {
    const BASE: Duration = Duration::from_secs(15);
    const MARGIN: Duration = Duration::from_secs(5);
    const MOST: Duration = Duration::from_secs(120);
    params["timeout"]
        .as_u64()
        .map(|seconds| (Duration::from_secs(seconds) + MARGIN).clamp(BASE, MOST))
        .unwrap_or(BASE)
}

/// A reply's id against the call awaited: this call's, an earlier call's that timed out (ids
/// only grow), or one this session never sent.
#[derive(Debug, PartialEq, Eq)]
enum ReplyOrder {
    This,
    Late,
    Unknown,
}

fn reply_order(reply: &Value, awaited: u64) -> ReplyOrder {
    match reply.as_u64() {
        Some(id) if id == awaited => ReplyOrder::This,
        Some(id) if id < awaited => ReplyOrder::Late,
        _ => ReplyOrder::Unknown,
    }
}

struct Connection<'a> {
    socket: Link<'a, UnixStream>,
    /// Replies to calls this session had given up on, dropped (see `reply_order`).
    late_replies: u64,
    /// The session's queue, for slow RPCs to keep pumping what Wolf types (`call_slow`).
    commands: Option<&'a mpsc::Receiver<Operation>>,
    decoder: Decoder,
    owner: &'a Arc<Session>,
    serial: u64,
    channel: u32,
    output: Option<mpsc::SyncSender<Chunk>>,
    events: u32,
    event_carry: Vec<u8>,
    dirty: bool,
    /// The attached stream sends RESIZE (the PTY's grid) before repainting.
    negotiated: bool,
    /// How this viewer claims the attached pane's grid.
    claim: Claim,
    /// Whether to ask for `resize_history`: the core's hello offered it, and
    /// no attach reply has failed to echo it (a path that cannot carry it).
    /// Then the repaint after a RESIZE may carry the pane's history after an
    /// ESC[3J, which makes the phone's scrollback after a resize exactly the
    /// core's. Nothing depends on it arriving: the phone's own no-loss
    /// handling of a resize (the old screen kept on the paint's first ED 2)
    /// is erased by that ESC[3J when the history comes, and stands when only
    /// the screen comes (a paint the core had to cut to its cap).
    history_on_resize: bool,
    /// The attached stream ended with the pane still listed (a relay closes
    /// it when the path loses a confirmed `resize_history`, or on overflow):
    /// attach it again from the session loop. Any attach clears it.
    reattach: Option<String>,
    /// When the last such reattach was made: the next waits until
    /// REATTACH_EVERY has passed (it is put off, never dropped), so a pane
    /// that keeps closing is reattached at most that often. Only a refused
    /// attach leaves it ended.
    reattached_at: Option<Instant>,
    /// The pane whose stream the core ended: the next attach of it (the
    /// automatic reattach, also one parked while hidden and made when shown,
    /// or a person picking it again) is `resumed` where the path confirmed
    /// `resize_history`, so the owner owes one whole history replacement.
    ended: Option<String>,
    /// The core's hello advertised `automatic_input`: the terminal's own
    /// answers to the program's queries go as AUTOMATIC_INPUT, which the
    /// core never counts as someone using the pane (item 71).
    automatic_input: bool,
    /// The core's hello offered `read-bounded` and `incarnation`: a transcript
    /// read is bounded and says which program it read. Without both, the
    /// phone reads nothing and caches nothing (an old core keeps today's
    /// behaviour).
    transcripts: bool,
    /// An operation taken off the queue while a transcript read waited, that
    /// needs the RPC slot or the size: it runs first after the read, and
    /// nothing after it was taken, so the queue's order holds.
    held: Option<Operation>,
    /// What this viewer told the core about Wolf using it (item 71).
    focus: Focus,
    /// The attached stream has delivered output since its attach: the view
    /// says `painted`, and only then may a held message be sent into it.
    painted: bool,
    /// The link probe's own lane (see [`Ping`]).
    ping: Ping,
    /// While an action or a file put runs: the input epoch it was asked in,
    /// which each of its requests checks before it goes.
    admitting: Option<crate::remote::Ticket>,
}

/// The link probe's lane: one cheap call (`server.status`) beside the RPC
/// slot, never queued behind it, since herdr-core answers calls side by side.
/// It goes at once for each newer probe the phone asks for, whose proof is
/// that ping's reply (sent after the ask, so it crossed the link after the
/// doubt began), and every [`PING_EVERY`] while the session is on screen, so
/// that bytes arrive at least that often on a live link however long a slow
/// call (a transcript read, a command on the machine) keeps the slot.
///
/// A held message's receipt is a ping too: sent right after its bytes on the
/// same stream, its reply says herdr-core read them all.
///
/// The lane is the one exception to the single in-flight API request: a
/// ping is read-only (`server.status`), answered beside a call, correlated by
/// its own id range, and bounded (a heartbeat a second, a probe per ask, a
/// receipt per held message, each given up after [`PING_LOST`]). It cannot
/// interleave with a frame being written: while one large request is in its
/// write, the link's silence is no verdict, and the write is judged on its
/// own progress ([`Link`]).
struct Ping {
    /// Pings in flight, oldest first: id, what its reply settles, when it went.
    out: VecDeque<(u64, Awaits, Instant)>,
    /// When the last ping went.
    sent_at: Instant,
    /// Pings sent so far; ids are [`PING_IDS`] plus this.
    serial: u64,
}
/// What a ping's reply settles.
enum Awaits {
    /// Nothing but the bytes it brings: a heartbeat.
    Beat,
    /// The phone's probe of this number.
    Probe(u64),
    /// A held message's write: told `Written` at the reply, `Unsure` if none comes.
    Receipt(mpsc::SyncSender<crate::remote::Typed>),
}
impl Ping {
    fn new() -> Self {
        Self { out: VecDeque::new(), sent_at: Instant::now(), serial: 0 }
    }
    /// The newest probe a ping in flight answers, 0 for none.
    fn probing(&self) -> u64 {
        self.out
            .iter()
            .filter_map(|(_, awaits, _)| match awaits {
                Awaits::Probe(probe) => Some(*probe),
                _ => None,
            })
            .max()
            .unwrap_or(0)
    }
    /// Gives up pings unanswered for [`PING_LOST`]: a receipt is told `Unsure`.
    fn expire(&mut self) {
        while self.out.front().is_some_and(|(_, _, at)| at.elapsed() >= PING_LOST) {
            if let Some((_, Awaits::Receipt(reply), _)) = self.out.pop_front() {
                let _ = reply.send(crate::remote::Typed::Unsure);
            }
        }
    }
}
impl Drop for Ping {
    /// The session ended with receipts unanswered: their bytes may or may not have arrived.
    fn drop(&mut self) {
        for (_, awaits, _) in self.out.drain(..) {
            if let Awaits::Receipt(reply) = awaits {
                let _ = reply.send(crate::remote::Typed::Unsure);
            }
        }
    }
}
/// Ping ids start here, far above any call's: a reply on the lane is never
/// read as an RPC's (`reply_order`).
const PING_IDS: u64 = 1 << 48;
/// A session on screen pings at least this often.
const PING_EVERY: Duration = Duration::from_secs(1);
/// A ping unanswered this long is given up (a receipt then says `Unsure`).
const PING_LOST: Duration = Duration::from_secs(5);

/// Item 71, latest-touched device wins: with a core whose hello offers
/// `viewer_focus` and `focus_by_use`, the attach says whether Herdr is in
/// front showing the pane (`focused`) and how long ago Wolf last used the
/// phone (`idle_ms`); then, while the pane is shown, every use (a touch, a
/// key, Herdr coming to the front) is a WINDOW_FOCUS 1, at most one a second,
/// and hiding or leaving the pane a WINDOW_FOCUS 0 before VISIBILITY 0 or
/// DETACH. Anything older gets none of it.
#[derive(Default)]
struct Focus {
    /// The first hop's hello offered `viewer_focus` and `focus_by_use`.
    offered: bool,
    /// The current attach confirmed `focus_updates` and `focus_by_use`.
    frames: bool,
    /// The core was last told this viewer is focused (by the attach or a 1).
    on: bool,
    /// When the last WINDOW_FOCUS 1 went.
    sent_at: Option<Instant>,
    /// The phone's use count (`Session::uses`) last looked at.
    uses: u64,
    /// The attached terminal's typed inputs last looked at: typing (a key,
    /// the raw keyboard, a paste) is a use too.
    typed: u64,
}

/// History rows asked for in the repaint after a RESIZE: the attach's own
/// (`attach_params`). That ESC[3J replaces the whole scrollback, so fewer
/// would cut the phone's history shorter than the attach gave it, and more
/// buys nothing the phone ever had. Bounding the bytes is the core's cap.
const RESIZE_HISTORY: usize = 1000;
/// At most one automatic reattach of an ended stream this often.
const REATTACH_EVERY: Duration = Duration::from_secs(5);

/// Frame kinds this viewer sends besides CREDIT (1).
const DATA: u8 = 0;
const DETACH: u8 = 2;
const RESIZE: u8 = 3;
/// Bytes for the program that nobody typed: the terminal's answers.
const AUTOMATIC_INPUT: u8 = 6;
/// herdr-core's viewer VISIBILITY frame: one byte, 0 hidden or 1 visible.
const VISIBILITY: u8 = 7;
/// herdr-core's viewer WINDOW_FOCUS frame: one byte, 1 Wolf is using this
/// viewer (again), 0 he left it.
const WINDOW_FOCUS: u8 = 8;
/// WINDOW_FOCUS 1 goes on a use's leading edge, at most this often.
const FOCUS_EVERY: Duration = Duration::from_secs(1);
/// How long a fresh attach waits for the terminal's own measured RESIZE
/// before offering the size it attached with and showing itself.
const MEASURE_WAIT: Duration = Duration::from_secs(1);

/// herdr-core sizes a pane from its eligible viewers. A phone in a pocket must
/// not hold a desktop's terminals at its own small grid, so this viewer is
/// eligible only while the activity is on screen (`Session::visible`).
///
/// A core and relay path that negotiated `viewer_visibility` get VISIBILITY
/// frames: the attach starts hidden, shows itself only after a measured
/// RESIZE, and hides without detaching. Anything older is detached while
/// hidden (no RESIZE alone releases the claim) and reattached, with a fresh
/// RESIZE, when shown again.
#[derive(Default)]
struct Claim {
    /// The core's hello advertised `viewer_visibility`.
    offered: bool,
    /// The current attach confirmed VISIBILITY frames on every hop.
    frames: bool,
    /// The core was last told this viewer is visible.
    shown: bool,
    /// A RESIZE was sent since the attach (or since the last hide).
    measured: bool,
    attached_at: Option<Instant>,
    /// Without frames: the pane detached while hidden, attached again when shown.
    parked: Option<String>,
}
impl Connection<'_> {
    fn wants_visible(&self) -> bool {
        self.owner.visible.load(Ordering::Relaxed)
    }
    /// Sends a ping when one is due (see [`Ping`]): a newer probe than the
    /// one in flight, or the session is on screen and the last ping is a
    /// [`PING_EVERY`] old (or lost).
    fn ping_if_due(&mut self) -> Result<()> {
        self.ping.expire();
        let probing = self.ping.probing();
        if let Some(probe) = self.owner.heard.probe_due().filter(|asked| *asked > probing) {
            return self.ping(Awaits::Probe(probe));
        }
        // Heartbeats do not wait for each other: on a slow path each reply still
        // brings bytes a second after the last.
        if self.wants_visible() && self.ping.sent_at.elapsed() >= PING_EVERY {
            return self.ping(Awaits::Beat);
        }
        Ok(())
    }
    /// Sends one ping on the lane, for `awaits`.
    fn ping(&mut self, awaits: Awaits) -> Result<()> {
        self.ping.serial += 1;
        let id = PING_IDS + self.ping.serial;
        let request = json!({"jsonrpc":"2.0","id":id,"method":"server.status","params":{}});
        let written = write_frame(&mut self.socket, 0, 0, &serde_json::to_vec(&request)?);
        let now = Instant::now();
        // Kept even when the write failed: a receipt is then told Unsure as the session ends.
        self.ping.out.push_back((id, awaits, now));
        self.ping.sent_at = now;
        written
    }
    /// Takes a reply on the ping's lane (true): it proves its probe, or tells
    /// its receipt `Written`; one given up on is dropped. False for an RPC's reply.
    fn ping_reply(&mut self, reply: &Value) -> bool {
        let Some(id) = reply["id"].as_u64().filter(|id| *id > PING_IDS) else {
            return false;
        };
        if let Some(at) = self.ping.out.iter().position(|(out, _, _)| *out == id)
            && let Some((_, awaits, _)) = self.ping.out.remove(at)
        {
            match awaits {
                Awaits::Beat => {}
                Awaits::Probe(probe) => self.owner.heard.probe_answered(probe),
                Awaits::Receipt(reply) => {
                    let _ = reply.send(crate::remote::Typed::Written);
                }
            }
        }
        true
    }
    /// Whether an attach now would not claim the grid while hidden: it is
    /// shown, or the core can be told it is hidden (frames, as far as known).
    fn may_attach(&self) -> bool {
        self.wants_visible()
            || self.claim.offered && (self.claim.frames || self.claim.attached_at.is_none())
    }
    /// The viewer's size for the attached pane; marks it measured.
    fn resize(&mut self, cols: u16, rows: u16) -> Result<()> {
        let mut bytes = Vec::from(cols.to_le_bytes());
        bytes.extend(rows.to_le_bytes());
        write_frame(&mut self.socket, self.channel, RESIZE, &bytes)?;
        self.claim.measured = true;
        Ok(())
    }
    /// Wolf left the pane (hidden, switched away, closed): WINDOW_FOCUS 0,
    /// before whatever hides or detaches it.
    fn unfocus(&mut self) -> Result<()> {
        if self.focus.frames && self.focus.on && self.channel != 0 {
            write_frame(&mut self.socket, self.channel, WINDOW_FOCUS, &[0])?;
        }
        self.focus.on = false;
        Ok(())
    }
    /// While the pane is shown: WINDOW_FOCUS 1 when it becomes shown without
    /// being focused, and for each new use, at most one a second (leading edge).
    /// A use while the pane waits to be shown (its measured RESIZE) is kept
    /// and sent once it is; a use while hidden is not Wolf using this pane.
    /// Hidden before ever being shown, a focused attach is unfocused.
    fn sync_focus(&mut self) -> Result<()> {
        // Only a session with a core that has the rule reports or records uses.
        if !self.focus.offered {
            return Ok(());
        }
        let typed = lock(&self.owner.state).terminal.as_ref().map(|t| t.inputs());
        if let Some(typed) = typed.filter(|typed| *typed != self.focus.typed) {
            self.focus.typed = typed;
            self.owner.uses.mark();
        }
        if !self.focus.frames || self.channel == 0 {
            return Ok(());
        }
        let uses = self.owner.uses.count();
        if !self.wants_visible() {
            self.focus.uses = uses;
            // VISIBILITY 0 unfocuses a shown pane (sync_claim); this one never was.
            return self.unfocus();
        }
        if self.claim.frames && !self.claim.shown {
            // Measuring before showing: any use waits for the show.
            return Ok(());
        }
        let used = uses != self.focus.uses;
        self.focus.uses = uses;
        let due = self
            .focus
            .sent_at
            .is_none_or(|at| at.elapsed() >= FOCUS_EVERY);
        if !self.focus.on || used && due {
            write_frame(&mut self.socket, self.channel, WINDOW_FOCUS, &[1])?;
            self.focus.on = true;
            self.focus.sent_at = Some(Instant::now());
        }
        Ok(())
    }
    fn detach(&mut self) -> Result<()> {
        self.unfocus()?;
        if self.channel != 0 {
            write_frame(&mut self.socket, self.channel, DETACH, &[])?;
        }
        self.channel = 0;
        self.output = None;
        self.claim.shown = false;
        Ok(())
    }
    /// Brings the core's view of this viewer in line with `Session::visible`.
    fn sync_claim(&mut self, cols: u16, rows: u16) -> Result<()> {
        let want = self.wants_visible();
        if self.claim.frames && self.channel != 0 {
            if want && !self.claim.shown {
                let waited = self
                    .claim
                    .attached_at
                    .is_none_or(|at| at.elapsed() >= MEASURE_WAIT);
                if !self.claim.measured && !waited {
                    return Ok(());
                }
                if !self.claim.measured {
                    self.resize(cols, rows)?;
                }
                write_frame(&mut self.socket, self.channel, VISIBILITY, &[1])?;
                self.claim.shown = true;
            } else if !want && self.claim.shown {
                self.unfocus()?;
                write_frame(&mut self.socket, self.channel, VISIBILITY, &[0])?;
                self.claim.shown = false;
                // Showing again offers a fresh size first.
                self.claim.measured = false;
            }
            return Ok(());
        }
        if !want && self.channel != 0 {
            let pane = lock(&self.owner.state).view["pane_id"]
                .as_str()
                .unwrap_or("")
                .to_owned();
            self.claim.parked = (!pane.is_empty()).then_some(pane);
            self.detach()?;
        } else if want
            && self.channel == 0
            && let Some(pane) = self.claim.parked.take()
        {
            self.attach(&pane, cols, rows)?;
            if !self.claim.frames {
                self.resize(cols, rows)?;
            }
        }
        Ok(())
    }
    /// Best effort as the session ends: the core forgets this viewer now
    /// rather than when the transport finally times out.
    fn release(&mut self) {
        if self.channel == 0 {
            return;
        }
        let _ = self.unfocus();
        if self.claim.frames && self.claim.shown {
            let _ = write_frame(&mut self.socket, self.channel, VISIBILITY, &[0]);
        }
        let _ = self.detach();
    }
    fn read(&mut self) -> Result<Option<Frame>> {
        if self.owner.cancel.is_cancelled() {
            return Err(Error::Closed);
        }
        if let Some(frame) = self.decoder.next()? {
            return Ok(Some(frame));
        }
        let mut buffer = [0; 64 * 1024];
        match self.socket.read(&mut buffer) {
            Ok(0) => Err(Error::Closed),
            Ok(n) => {
                self.owner.heard.mark();
                self.decoder.bytes.extend_from_slice(&buffer[..n]);
                self.decoder.next()
            }
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::TimedOut
                        | io::ErrorKind::WouldBlock
                        | io::ErrorKind::Interrupted
                ) =>
            {
                Ok(None)
            }
            Err(e) => Err(e.into()),
        }
    }
    fn call(&mut self, method: &str, params: Value) -> Result<Value> {
        let wait = rpc_wait(&params);
        self.call_within(method, params, wait)
    }
    /// A call that may take seconds (a command on the machine, a file put, a refresh): what
    /// Wolf types keeps going out while it waits (audit A5), as a transcript read's does.
    fn call_slow(&mut self, method: &str, params: Value) -> Result<Value> {
        let wait = rpc_wait(&params);
        let commands = self.commands;
        self.call_pumping(method, params, wait, commands)
    }
    fn call_within(&mut self, method: &str, params: Value, wait: Duration) -> Result<Value> {
        self.call_pumping(method, params, wait, None)
    }
    /// As `call_within`; with `commands`, what Wolf types keeps going out
    /// while the reply is awaited (see `pump`).
    fn call_pumping(
        &mut self,
        method: &str,
        params: Value,
        wait: Duration,
        commands: Option<&mpsc::Receiver<Operation>>,
    ) -> Result<Value> {
        // An action or a file put asked in an input epoch now over sends nothing more.
        if let Some(ticket) = self.admitting
            && !self.owner.admits(ticket)
        {
            return Err(Error::InputClosed);
        }
        self.serial += 1;
        let id = self.serial;
        write_frame(
            &mut self.socket,
            0,
            0,
            &serde_json::to_vec(&json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}))?,
        )?;
        let deadline = Instant::now() + wait;
        while Instant::now() < deadline {
            if let Some(commands) = commands {
                self.pump(commands)?;
            }
            // However long this call takes, the link's probe and heartbeat go beside it.
            self.ping_if_due()?;
            let Some(frame) = self.read()? else { continue };
            if frame.channel == 0 && frame.kind == 0 {
                let reply: Value = serde_json::from_slice(&frame.bytes)?;
                if self.ping_reply(&reply) {
                    continue;
                }
                match reply_order(&reply["id"], id) {
                    // A call this session gave up on answered late: it is over, drop it.
                    ReplyOrder::Late => {
                        self.late_replies += 1;
                        #[cfg(feature = "android-ui")]
                        log::debug!("dropped a late RPC reply ({} so far)", self.late_replies);
                        continue;
                    }
                    ReplyOrder::Unknown => return Err(Error::Protocol("uncorrelated RPC reply".into())),
                    ReplyOrder::This => {}
                }
                if let Some(error) = reply.get("error") {
                    return Err(Error::Rpc {
                        kind: error["data"]["kind"].as_str().unwrap_or("").into(),
                        message: error["message"].as_str().unwrap_or("").into(),
                    });
                }
                return reply
                    .get("result")
                    .cloned()
                    .ok_or_else(|| Error::Protocol("missing RPC result".into()));
            }
            self.deliver(frame)?;
        }
        Err(Error::Timeout { method: method.to_owned() })
    }
    /// While a slow RPC (a transcript read) waits for its reply: keystrokes,
    /// output credit and other frames for the attached pane, held messages and
    /// focus still go out, in queue order, since they are only frames. The
    /// first operation that needs the RPC slot or changes the size (a RESIZE,
    /// which may reattach) is held, and with it everything queued after it,
    /// until the reply is in.
    fn pump(&mut self, commands: &mpsc::Receiver<Operation>) -> Result<()> {
        for _ in 0..64 {
            if self.held.is_some() {
                break;
            }
            let Ok(operation) = commands.try_recv() else { break };
            match operation {
                Operation::Frame(channel, kind, bytes)
                    if channel == self.channel && channel != 0 && kind != RESIZE =>
                {
                    write_frame(&mut self.socket, channel, kind, &bytes)?
                }
                Operation::Input(channel, ticket, bytes) if channel == self.channel && channel != 0 => {
                    self.type_keys(channel, ticket, &bytes)?
                }
                Operation::Compose(compose, reply) => self.compose(compose, &reply)?,
                other => self.held = Some(other),
            }
        }
        self.sync_focus()
    }
    fn deliver(&mut self, frame: Frame) -> Result<()> {
        if frame.channel == 0 && frame.kind == 0 {
            // No call awaits a reply here: a ping's, or a call's given up on.
            if let Ok(reply) = serde_json::from_slice::<Value>(&frame.bytes) {
                self.ping_reply(&reply);
            }
            return Ok(());
        }
        if frame.channel == self.events && frame.kind == 0 {
            self.event_carry.extend_from_slice(&frame.bytes);
            if self.event_carry.len() > MAX_FRAME {
                return Err(Error::Capacity);
            }
            while let Some(end) = self.event_carry.iter().position(|b| *b == b'\n') {
                let message: Value = serde_json::from_slice(&self.event_carry[..end])?;
                self.event_carry.drain(..=end);
                if let Some(open) = open_file_event(&message) {
                    // Not a fact the projection needs: no refresh, only the view.
                    let mut state = lock(&self.owner.state);
                    state.view["open_file"] = open;
                    bump(&mut state.view);
                } else if message["method"] != "heartbeat" {
                    #[cfg(feature = "android-ui")]
                    if message["method"] == "missed"
                        || (message["method"] == "event" && message["params"]["type"] == "foreground")
                    {
                        let mut state = lock(&self.owner.state);
                        if message["method"] == "missed" {
                            state.invalidate_footer_foreground();
                        } else if message["params"]["terminal"] == state.view["pane_id"] {
                            state.footer_foreground_changed(&message["params"]["data"]);
                        }
                    }
                    self.dirty = true;
                }
            }
            write_frame(
                &mut self.socket,
                self.events,
                1,
                &(frame.bytes.len() as u32).to_le_bytes(),
            )?;
        } else if frame.channel == self.channel && self.channel != 0 {
            match frame.kind {
                0 => {
                    self.owner.heard.printed(frame.bytes.len());
                    if !self.painted && self.output.is_some() {
                        self.painted = true;
                        lock(&self.owner.state).painted = true;
                    }
                    if let Some(output) = &self.output {
                        // 256 KiB starting credit bounds this queue. Credit is returned
                        // only as Rio consumes bytes, never when the network receives them.
                        output.try_send(Chunk::Data(frame.bytes)).map_err(|_| Error::Capacity)?;
                    }
                }
                // RESIZE from the core: the PTY's authoritative grid, sent before
                // the paint at that size (only on a path that negotiated it). It
                // joins the same ordered queue as DATA, so it applies only after
                // every earlier byte was parsed (StreamRead::read).
                3 if self.negotiated => {
                    if let (Some(output), Some((cols, rows))) = (&self.output, resize_frame(&frame.bytes)) {
                        output.try_send(Chunk::Grid(cols, rows)).map_err(|_| Error::Capacity)?;
                    }
                }
                2 => {
                    self.output = None;
                    // That stream is gone: no focus frame goes on it. The
                    // reattach (or a pick) negotiates focus again.
                    self.focus.frames = false;
                    self.focus.on = false;
                    let mut state = lock(&self.owner.state);
                    let pane = state.view["pane_id"].as_str().unwrap_or("").to_owned();
                    if !pane.is_empty() {
                        self.ended = Some(pane.clone());
                    }
                    state.view["state"] = json!("connecting");
                    state.view["status"] =
                        json!("Terminal stream ended; select a terminal to attach again");
                    #[cfg(feature = "android-ui")]
                    state.invalidate_footer_foreground();
                    state.terminal = None;
                    state.render_id = 0;
                    state.painted = false;
                    bump(&mut state.view);
                    drop(state);
                    // Attached again by the session loop, at most once per
                    // REATTACH_EVERY: a close sooner than that is put off, not
                    // dropped. A pane whose program ended refuses the attach
                    // and stays ended.
                    if !pane.is_empty() {
                        self.reattach = Some(pane);
                    }
                }
                _ => {}
            }
        }
        Ok(())
    }
    /// `pane.send`: herdr-core's own `terminal.send`, never forced, so a
    /// blocked program or a person's unsent draft keeps the core's guard (a
    /// refusal is answered, nothing typed). The core pastes and presses its
    /// submit key for that terminal: Enter, or the key its template names.
    /// Nothing follows it: a key sent after the send would leave that guard
    /// (between any check and the key a person may start a draft), so the
    /// phone presses none.
    ///
    /// Where Enter does not submit (Antigravity's Vim Insert mode, where it is
    /// a newline) the answer says sent only on evidence: the terminal's own
    /// submit key is the provider's, or an idle program started a turn. Else
    /// `submitted: "unknown"`: the text may wait in the prompt, and the phone
    /// opens it there for the person to submit. A send that may have reached
    /// the core without an answer (timed out, connection lost) is uncertain
    /// too, never a failure to retry: the core may still type it.
    fn send_to(&mut self, terminal: &str, text: &str, until: Option<Instant>) -> Value {
        let (submit, own_submit) = {
            let state = lock(&self.owner.state);
            let pane = state.view["panes"]
                .as_array()
                .and_then(|panes| panes.iter().find(|pane| pane["id"] == terminal));
            let submit = Provider::of_pane(&state.view, &json!(terminal)).input().submit;
            (submit, pane.is_some_and(|pane| pane["core_submit"] == submit.name()))
        };
        let maybe = json!({"queued":false,"typed":"unknown","submitted":"unknown","error":MAYBE_TYPED});
        // The answer must reach the caller before it gives up on it (`remote::session_action`).
        let params = json!({"terminal":terminal,"text":text});
        let mut wait = rpc_wait(&params);
        if let Some(until) = until {
            wait = until.saturating_duration_since(Instant::now()).saturating_sub(REPLY_MARGIN).min(wait);
            if wait.is_zero() {
                // Too late to start: nothing was asked of the core.
                return json!({"queued":false,"error":"no time left to send; try again"});
            }
        }
        let sent = match self.call_within("terminal.send", params, wait) {
            Ok(sent) => sent,
            // A definite answer: refused, nothing typed.
            Err(error @ Error::Rpc { .. }) => return send_refusal(&error),
            // Asked, and no answer: it may yet be typed.
            Err(_) => return maybe,
        };
        if submit == Key::Enter || own_submit {
            return json!({"queued":true,"terminal":terminal});
        }
        match sent["via"].as_str() {
            // Its program reads its inbox itself: nothing waits in a prompt.
            Some("inbox") => json!({"queued":true,"terminal":terminal}),
            // Idle, and Enter started a turn: Normal mode, where Enter submitted it.
            Some("typed") if sent["status"] != "working" && sent["started"] == true => {
                json!({"queued":true,"terminal":terminal})
            }
            Some("typed") => json!({"queued":false,"typed":true,"submitted":"unknown","error":UNSUBMITTED}),
            // An older core, or a way this client does not know: maybe typed.
            _ => maybe,
        }
    }
    fn action(&mut self, action: &str, until: Option<Instant>, cols: u16, rows: u16) -> Result<String> {
        let view = lock(&self.owner.state).view.clone();
        let terminal = view["pane_id"].as_str().unwrap_or("");
        let selected = view["panes"]
            .as_array()
            .and_then(|p| p.iter().find(|p| p["id"] == terminal));
        match action {
            "tab.new" | "agent.claude" | "agent.codex" => {
                let unique = format!(
                    "mobile-{}-{}",
                    std::process::id(),
                    NEXT_RENDER.fetch_add(1, Ordering::Relaxed)
                );
                let space = selected
                    .and_then(|p| p["workspace_id"].as_str())
                    .filter(|s| *s != "loose")
                    .unwrap_or(&unique);
                let cwd = selected.and_then(|p| p["cwd"].as_str());
                // No `name`: herdr-core names are unique ids (a-z 0-9 - _ .), and
                // "Mobile shell" was refused, so these actions never ran. The
                // app shows the program's title instead.
                let mut run = json!({"cwd":cwd,"keep":true,"labels":{"herdr.space":space,"herdr.tab":unique},"size":{"cols":cols,"rows":rows},"display":display()});
                if let Some(program) = match action {
                    "agent.claude" => Some("claude"),
                    "agent.codex" => Some("codex"),
                    _ => None,
                } {
                    // Through the machine's login shell, as a typed command would
                    // be: its PATH has the Nix wrappers, which run interactive
                    // sessions as `aswap run <agent> --auto` with that machine's
                    // account, so a new agent never stops at a login screen.
                    // keep: when the agent exits, the terminal stays as a shell.
                    run["line"] = json!(format!("exec \"${{SHELL:-/bin/sh}}\" -lic {program}"));
                    run["labels"]["agent.kind"] = json!(program);
                }
                let result = self.call("terminal.run", run)?;
                let terminal = result["address"]
                    .as_str()
                    .ok_or_else(|| Error::Protocol("missing terminal address".into()))?;
                self.refresh()?;
                self.attach(terminal, cols, rows)?;
            }
            "pane.close" if !terminal.is_empty() => {
                self.call("terminal.kill", json!({"terminal":terminal}))?;
                self.refresh()?;
            }
            _ => match TabEdit::parse(action) {
                Some(TabEdit::DeaconStart { machine }) => {
                    return self.start_deacon(&machine, cols, rows);
                }
                Some(TabEdit::GitLook { paths }) => return self.git_look(&paths),
                Some(TabEdit::FileRead { terminal, path, limit }) => {
                    return Ok(match self.read_file(&view, &terminal, &path, limit) {
                        Ok(reply) => reply,
                        Err(error) => json!({"queued":false,"error":error.to_string()}),
                    }
                    .to_string());
                }
                Some(TabEdit::SpaceOpen { folder }) => {
                    // Fresh, not cached: a retry after a slow answer must find
                    // the space it already made instead of making a second.
                    let list = self.call("terminal.list", json!({}))?;
                    let doc = self.call("doc.get", json!({"name":"herdr-app"}))?;
                    if let Some(terminal) = existing_at(&list["terminals"], &doc["value"], &folder) {
                        self.refresh()?;
                        return Ok(json!({"queued":true,"terminal":terminal,"existing":true}).to_string());
                    }
                    let (terminal, layout_error) =
                        self.launch_space("", Some(&folder), None, json!({}), cols, rows)?;
                    let mut reply = json!({"queued":true,"terminal":terminal});
                    if let Some(error) = layout_error {
                        reply["layout_error"] = json!(error);
                    }
                    return Ok(reply.to_string());
                }
                Some(TabEdit::Send { terminal, text }) => return Ok(self.send_to(&terminal, &text, until).to_string()),
                Some(edit) => self.edit_tab(edit, cols, rows)?,
                None => match crate::phone_ops::PhoneOp::parse(action) {
                    Some(op) => {
                        let reply = op.run(|method, params| self.call_slow(method, params))?;
                        // Done is done: a failed re-read leaves the view for the next poll, never an error.
                        if op.edits() && self.refresh().is_err() {
                            self.dirty = true;
                        }
                        return Ok(reply);
                    }
                    None => return Err(Error::StaleTarget),
                },
            },
        }
        Ok(json!({"queued":true}).to_string())
    }
    /// A held message, typed into the attach it was tapped over and nowhere
    /// else: every part goes on that attach's channel, in order, or the
    /// reply says how far it got. Answered before a write error ends the
    /// session, so the phone never reads a lost reply as "nothing typed".
    fn compose(
        &mut self,
        compose: crate::remote::Compose,
        reply: &mpsc::SyncSender<crate::remote::Typed>,
    ) -> Result<()> {
        use crate::remote::Typed;
        // Its caller is about to stop waiting: never started now, so never written unheard.
        if self.channel == 0 || self.output.is_none() || !self.painted || Instant::now() >= compose.start_by {
            let _ = reply.send(Typed::Unwritten);
            return Ok(());
        }
        // Each part (the paste, then the submit key) only while it still holds.
        let owner = self.owner;
        let holds = || compose_holds(owner, &compose);
        let (typed, written) = write_parts(&mut self.socket, self.channel, &compose.parts, holds);
        if typed != Typed::Written {
            let _ = reply.send(typed);
            return written;
        }
        // Written to the stream: a ping after it says when herdr-core has read it all.
        self.ping(Awaits::Receipt(reply.clone()))
    }
    /// Keys typed in `ticket`'s epoch, written as DATA only while it holds.
    fn type_keys(&mut self, channel: u32, ticket: crate::remote::Ticket, bytes: &[u8]) -> Result<()> {
        if !self.owner.admits(ticket) {
            return Ok(());
        }
        write_frame(&mut self.socket, channel, DATA, bytes)
    }
    /// One bounded transcript read (see `remote::read_transcript`). Never on a
    /// core without `read-bounded` and `incarnation`: its read formats the
    /// whole history under its lock and may scroll a full-screen program.
    fn read_transcript(
        &mut self,
        request: &crate::remote::ReadRequest,
        commands: &mpsc::Receiver<Operation>,
    ) -> Result<String> {
        if !self.transcripts {
            return Ok(json!({"supported":false}).to_string());
        }
        let params = json!({
            "terminal": request.terminal,
            "lines": request.lines,
            "max_bytes": request.max_bytes,
            "stitch": false,
        });
        match self.call_pumping("terminal.read", params, READ_WAIT, Some(commands)) {
            Ok(result) => Ok(transcript_reply(&result, request.max_bytes)?.to_string()),
            Err(Error::Rpc { kind, .. }) => Ok(json!({"supported":true,"error":kind}).to_string()),
            Err(error) => Err(error),
        }
    }
    /// `terminal.put`: the file lands beside the terminal on its machine, in a
    /// folder of the terminal's own, for its program to read; nothing is typed.
    fn put(&mut self, file: &crate::remote::PutFile) -> Result<String> {
        use base64::Engine;
        let params = json!({
            "terminal": file.terminal,
            "name": file.name,
            "data": base64::engine::general_purpose::STANDARD.encode(&file.bytes),
        });
        let commands = self.commands;
        let put = self.call_pumping("terminal.put", params, PUT_WAIT, commands);
        match put {
            Ok(result) => {
                let path = result["path"]
                    .as_str()
                    .filter(|p| p.starts_with('/') && p.len() <= 4096 && !p.chars().any(char::is_control))
                    .ok_or_else(|| Error::Protocol("missing put path".into()))?;
                Ok(json!({"queued":true,"path":path,"bytes":result["bytes"]}).to_string())
            }
            // A refusal after the bytes began to arrive can leave a partial file at the destination (the
            // core's put.rs creates the final name before writing; its cleanup is a tracked core follow-up),
            // so the phone reports the kind and never says the file is absent.
            Err(Error::Rpc { kind, .. }) => Ok(json!({"queued":false,"kind":kind}).to_string()),
            Err(error) => Err(error),
        }
    }
    /// This computer's deacon, as the desktop's Fleet starts one: a `deacon`
    /// space with a `deacon` tab running Claude, labelled `role=deacon` from
    /// birth. Rechecks first: an existing local deacon is returned, never a
    /// second launch. `{"queued":true,"terminal":..,"started":bool}`.
    fn start_deacon(&mut self, machine: &str, cols: u16, rows: u16) -> Result<String> {
        let existing = self.call("terminal.list", json!({}))?;
        let doc = self.call("doc.get", json!({"name":"herdr-app"}))?;
        if let Some(terminal) = canonical_deacon(&existing["terminals"], &doc["value"]) {
            self.refresh()?;
            return Ok(json!({"queued":true,"terminal":terminal,"started":false}).to_string());
        }
        // The Deacon's own folder on this computer ($HOME/.herdr/deacon, made
        // if missing), never the folder of whatever happens to be focused.
        let folder = self.deacon_folder()?;
        // Resolving it took a round trip: check again, and launch only if no
        // Deacon appeared meanwhile and this computer still answers (a failed
        // call ends here with its error, nothing launched).
        let again = self.call("terminal.list", json!({}))?;
        let doc = self.call("doc.get", json!({"name":"herdr-app"}))?;
        if let Some(terminal) = canonical_deacon(&again["terminals"], &doc["value"]) {
            self.refresh()?;
            return Ok(json!({"queued":true,"terminal":terminal,"started":false}).to_string());
        }
        let (terminal, layout_error) = self.launch_space(
            "deacon",
            Some(&folder),
            Some(deacon_line(machine)),
            json!({"role":"deacon","agent.kind":"claude"}),
            cols,
            rows,
        )?;
        // The deacon runs and is labelled either way: report it for recovery,
        // and a retry finds it instead of launching another.
        let mut reply = json!({"queued":true,"terminal":terminal,"started":true});
        if let Some(error) = layout_error {
            reply["layout_error"] = json!(error);
        }
        Ok(reply.to_string())
    }
    /// `$HOME/.herdr/deacon` on this computer, created if missing, as an
    /// absolute path (one exec, as the desktop does; the same path as git.look).
    fn deacon_folder(&mut self) -> Result<String> {
        use base64::Engine;
        let result = self.call_slow("machine.exec", json!({"argv":["sh","-c",DEACON_DIR],"timeout":10}))?;
        if result["code"] != 0 {
            return Err(Error::Protocol("the Deacon's folder could not be made".into()));
        }
        let bytes = base64::engine::general_purpose::STANDARD
            .decode(result["stdout"].as_str().unwrap_or(""))
            .map_err(|_| Error::Protocol("invalid command output".into()))?;
        deacon_dir(&String::from_utf8_lossy(&bytes))
            .ok_or_else(|| Error::Protocol("the Deacon's folder could not be read".into()))
    }
    /// A new space in herdr-app's document with one tab running `line` (a
    /// shell when None) in `folder` (the core's default when None), labelled
    /// at birth. The terminal is returned even when the document update
    /// fails, with that error, so a caller can recover instead of relaunching.
    fn launch_space(
        &mut self,
        name: &str,
        folder: Option<&str>,
        line: Option<String>,
        labels: Value,
        cols: u16,
        rows: u16,
    ) -> Result<(String, Option<String>)> {
        let unique = format!(
            "{:x}{:016x}",
            std::process::id(),
            NEXT_RENDER.fetch_add(1, Ordering::Relaxed)
                ^ std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .map(|d| d.as_nanos() as u64)
                    .unwrap_or(0)
        );
        let (space, tab, block) = (format!("sp{unique}"), format!("tb{unique}"), format!("pb{unique}"));
        let mut run = json!({
            "keep": true,
            "labels": {"herdr.space": space, "herdr.tab": tab},
            "size": {"cols": cols, "rows": rows},
            "display": display(),
        });
        if let Some(folder) = folder {
            run["cwd"] = json!(folder);
        }
        if let Some(line) = line {
            run["line"] = json!(line);
        }
        if let Some(extra) = labels.as_object() {
            for (key, value) in extra {
                run["labels"][key] = value.clone();
            }
        }
        let result = self.call("terminal.run", run)?;
        let terminal = result["address"]
            .as_str()
            .ok_or_else(|| Error::Protocol("missing terminal address".into()))?
            .to_owned();
        // Labelled at birth above; set again so a core that drops run labels
        // still has them (an agent labelling itself is the last backup). A
        // failure here is reported, never a reason to launch again.
        let mut label_error = None;
        if labels.as_object().is_some_and(|l| !l.is_empty())
            && let Err(error) = self.call("terminal.label", json!({"terminal":terminal,"labels":labels}))
        {
            label_error = Some(format!("it could not be labelled ({error}); it will label itself"));
        }
        let folder = folder.map(|f| json!(f)).unwrap_or_else(|| result["cwd"].clone());
        let root = json!({"children":[{"content":{"terminal":terminal},"id":block,"type":"block"}],"id":tab,"type":"row"});
        let tab_name = if name.is_empty() { "shell" } else { name };
        // edit_doc re-reads the document each try and retries on a version
        // conflict, so every other space and tab is kept.
        let entry = json!({"folder":folder,"id":space,"name":name,"tabs":[{"id":tab,"name":tab_name,"root":root}]});
        let placed = self.edit_doc(|doc| add_space(doc, &entry));
        let layout_error = placed.err().map(|e| format!("its space could not be added ({e})"));
        Ok((terminal, label_error.into_iter().chain(layout_error).reduce(|a, b| format!("{a}; {b}"))))
    }
    /// One exec on this computer answers, for each folder, its repo (git
    /// common dir), checkout top and branch, and lists each repo's worktrees
    /// once (FleetTree.parseGitLook reads it). Only folders the phone already
    /// shows are asked about; output is bounded.
    fn git_look(&mut self, paths: &[String]) -> Result<String> {
        let mut argv = vec![json!("sh"), json!("-c"), json!(GIT_LOOK), json!("sh")];
        argv.extend(paths.iter().map(|p| json!(p)));
        let result = self.call_slow("machine.exec", json!({"argv":argv,"timeout":10}))?;
        let text = exec_stdout(&result)?;
        Ok(json!({"queued":true,"text":text,"truncated":result["truncated"]}).to_string())
    }
    /// A text file for the file view, read on the machine `terminal` runs on:
    /// a relative path from that terminal's folder, `~/` from its home.
    /// Bounded to the first `limit` lines, at most FILE_LINES (and file.read's 8 MB).
    fn read_file(&mut self, view: &Value, terminal: &str, path: &str, limit: u64) -> Result<Value> {
        let machine = terminal.rsplit_once('/').map(|(machine, _)| machine);
        let cwd = view["panes"]
            .as_array()
            .and_then(|panes| panes.iter().find(|p| p["id"] == terminal))
            .and_then(|pane| pane["cwd"].as_str())
            .filter(|cwd| cwd.starts_with('/'))
            .map(str::to_owned);
        let (path, cwd) = match path.strip_prefix("~/") {
            Some(rest) => {
                let mut exec = json!({"argv":["sh","-c",r#"printf %s "$HOME""#],"timeout":5});
                if let Some(machine) = machine {
                    exec["on"] = json!(machine);
                }
                let result = self.call_slow("machine.exec", exec)?;
                let home = exec_stdout(&result)?;
                (rest.to_owned(), Some(home).filter(|h| h.starts_with('/')))
            }
            None => (path.to_owned(), cwd),
        };
        let mut params = json!({"path":path,"offset":1,"limit":limit.min(FILE_LINES)});
        if let Some(cwd) = &cwd {
            params["cwd"] = json!(cwd);
        }
        if let Some(machine) = machine {
            params["on"] = json!(machine);
        }
        let shown = if path.starts_with('/') {
            path.clone()
        } else {
            cwd.clone().map_or(path.clone(), |cwd| format!("{}/{path}", cwd.trim_end_matches('/')))
        };
        let result = match self.call("file.read", params) {
            Ok(result) => result,
            // Not a regular file: a folder opens as its listing (t2kg 11-23), read on the same
            // machine; anything else, or a path that is no folder either, keeps file.read's error.
            Err(Error::Rpc { kind, message }) if kind == "invalid_params" && shown.starts_with('/') => {
                return match self.list_folder(&shown, machine)? {
                    Some(entries) => Ok(entries),
                    None => Err(Error::Rpc { kind, message }),
                };
            }
            Err(error) => return Err(error),
        };
        Ok(json!({
            "queued": true,
            "path": shown,
            "text": result["text"],
            "lines": result["lines"],
            "last": result["last"],
        }))
    }
    /// A folder for the file view: its entries (name, folder or not, size, modified time),
    /// folders first then by name, at most FOLDER_ENTRIES, read with one exec on `machine`.
    /// None when `folder` is not one. The path is an argument, never part of the script.
    fn list_folder(&mut self, folder: &str, machine: Option<&str>) -> Result<Option<Value>> {
        let mut exec = json!({"argv":["sh","-c",LIST_FOLDER,"sh",folder],"timeout":10});
        if let Some(machine) = machine {
            exec["on"] = json!(machine);
        }
        let result = self.call_slow("machine.exec", exec)?;
        if result["code"] != 0 {
            return Ok(None);
        }
        Ok(Some(folder_reply(folder, &exec_stdout(&result)?)))
    }
    /// Changes herdr-app's layout document, which the desktop app reads too,
    /// so a rename or reorder made here shows there. Retries on a version race.
    fn edit_doc(&mut self, mut change: impl FnMut(&mut Value) -> Result<()>) -> Result<()> {
        for _ in 0..3 {
            let doc = self.call("doc.get", json!({"name":"herdr-app"}))?;
            let mut value = doc["value"].clone();
            change(&mut value)?;
            match self.call(
                "doc.set",
                json!({"name":"herdr-app","value":value,"version":doc["version"]}),
            ) {
                Ok(_) => return self.refresh(),
                Err(Error::Rpc { kind, .. }) if kind == "conflict" => continue,
                Err(error) => return Err(error),
            }
        }
        Err(Error::Protocol("the layout kept changing; try again".into()))
    }
    /// The terminals the phone's view puts in this space's tab.
    fn tab_terminals(&self, space: &str, tab: &str) -> Vec<String> {
        lock(&self.owner.state).view["panes"]
            .as_array()
            .map(|panes| {
                panes
                    .iter()
                    .filter(|p| p["workspace_id"] == space && p["tab_id"] == tab)
                    .filter_map(|p| p["id"].as_str().map(str::to_owned))
                    .collect()
            })
            .unwrap_or_default()
    }
    fn edit_tab(&mut self, edit: TabEdit, cols: u16, rows: u16) -> Result<()> {
        match edit {
            TabEdit::Rename { space, tab, name } => self.edit_doc(|doc| rename_tab(doc, &space, &tab, &name)),
            TabEdit::Move { space, tab, index } => self.edit_doc(|doc| {
                let tabs = tabs_mut(doc, &space)?;
                let at = tabs
                    .iter()
                    .position(|t| t["id"] == tab.as_str())
                    .ok_or(Error::StaleTarget)?;
                let item = tabs.remove(at);
                tabs.insert(index.min(tabs.len()), item);
                Ok(())
            }),
            TabEdit::Close { space, tab } => {
                for terminal in self.tab_terminals(&space, &tab) {
                    self.call("terminal.kill", json!({"terminal":terminal}))?;
                }
                self.edit_doc(|doc| {
                    let tabs = tabs_mut(doc, &space)?;
                    tabs.retain(|t| t["id"] != tab.as_str());
                    Ok(())
                })
            }
            TabEdit::Split { space, tab } => {
                let cwd = {
                    let state = lock(&self.owner.state);
                    let shown = state.view["pane_id"].clone();
                    state.view["panes"]
                        .as_array()
                        .and_then(|p| p.iter().find(|p| p["id"] == shown))
                        .map(|p| p["cwd"].clone())
                        .unwrap_or(Value::Null)
                };
                let run = json!({"cwd":cwd,"keep":true,"labels":{"herdr.space":space,"herdr.tab":tab},"size":{"cols":cols,"rows":rows},"display":display()});
                let result = self.call("terminal.run", run)?;
                let terminal = result["address"]
                    .as_str()
                    .ok_or_else(|| Error::Protocol("missing terminal address".into()))?
                    .to_owned();
                let block = format!("p{:x}", NEXT_RENDER.fetch_add(1, Ordering::Relaxed));
                self.edit_doc(|doc| {
                    let item = tab_mut(doc, &space, &tab)?;
                    let leaf = json!({"content":{"terminal":terminal},"id":block,"type":"block"});
                    let root = &mut item["root"];
                    if let Some(children) = root["children"].as_array_mut() {
                        children.push(leaf);
                    } else {
                        let old = root.take();
                        *root = json!({"children":[old, leaf],"id":tab,"type":"row"});
                    }
                    Ok(())
                })?;
                self.attach(&terminal, cols, rows)
            }
            TabEdit::SpaceRename { space, name } => self.edit_doc(|doc| {
                doc["spaces"]
                    .as_array_mut()
                    .and_then(|spaces| spaces.iter_mut().find(|s| s["id"] == space.as_str()))
                    .ok_or(Error::StaleTarget)?["name"] = json!(name);
                Ok(())
            }),
            TabEdit::SpaceMove { space, index } => self.edit_doc(|doc| {
                let spaces = doc["spaces"].as_array_mut().ok_or(Error::StaleTarget)?;
                let at = spaces
                    .iter()
                    .position(|s| s["id"] == space.as_str())
                    .ok_or(Error::StaleTarget)?;
                let item = spaces.remove(at);
                spaces.insert(index.min(spaces.len()), item);
                Ok(())
            }),
            TabEdit::SpaceNew { space, kind } => {
                let cwd = {
                    let state = lock(&self.owner.state);
                    state.view["panes"]
                        .as_array()
                        .and_then(|p| p.iter().find(|p| p["workspace_id"] == space.as_str()))
                        .map(|p| p["cwd"].clone())
                        .unwrap_or(Value::Null)
                };
                let tab = format!(
                    "mobile-{}-{}",
                    std::process::id(),
                    NEXT_RENDER.fetch_add(1, Ordering::Relaxed)
                );
                let mut run = json!({"cwd":cwd,"keep":true,"labels":{"herdr.space":space,"herdr.tab":tab},"size":{"cols":cols,"rows":rows},"display":display()});
                if kind != "shell" {
                    run["line"] = json!(format!("exec \"${{SHELL:-/bin/sh}}\" -lic {kind}"));
                    run["labels"]["agent.kind"] = json!(kind);
                }
                let result = self.call("terminal.run", run)?;
                let terminal = result["address"]
                    .as_str()
                    .ok_or_else(|| Error::Protocol("missing terminal address".into()))?
                    .to_owned();
                self.refresh()?;
                self.attach(&terminal, cols, rows)
            }
            TabEdit::WindowNew {
                space,
                lead,
                folder,
                kind,
            } => {
                let (cwd, space, space_name) = {
                    let state = lock(&self.owner.state);
                    let cwd = folder.map(Value::from).unwrap_or_else(|| {
                        state.view["panes"]
                            .as_array()
                            .and_then(|p| p.iter().find(|p| p["id"] == lead.as_str()))
                            .map(|p| p["cwd"].clone())
                            .unwrap_or(Value::Null)
                    });
                    let (space, name) = window_space(&state.view, &space, &lead);
                    (cwd, space, name)
                };
                let tab = format!(
                    "mobile-{}-{}",
                    std::process::id(),
                    NEXT_RENDER.fetch_add(1, Ordering::Relaxed)
                );
                let run = window_run(&space, &tab, &lead, cwd.clone(), kind, cols, rows);
                let result = self.call("terminal.run", run)?;
                let terminal = result["address"]
                    .as_str()
                    .ok_or_else(|| Error::Protocol("missing terminal address".into()))?
                    .to_owned();
                // Its tab in herdr-app's layout, so it can be renamed, moved or
                // closed from here and the desktop places it without a repair;
                // a space the layout lacks (one only labels name) is added to it.
                let block = format!("p{:x}", NEXT_RENDER.fetch_add(1, Ordering::Relaxed));
                let entry = window_tab(&tab, &terminal, &block, kind);
                let placed = self.edit_doc(|doc| add_window_tab(doc, &space, &space_name, &cwd, &entry));
                // Labelled at birth; set again for a core that drops run labels.
                // A failure leaves the run's own label, which a current core keeps.
                let _ = self.call(
                    "terminal.label",
                    json!({"terminal":terminal,"labels":{"parent":lead}}),
                );
                self.refresh()?;
                self.attach(&terminal, cols, rows)?;
                // Started, and shown; but say so when its tab is not in the
                // layout, rather than offer a menu that cannot work.
                placed.map_err(|error| Error::WindowNotPlaced(Box::new(error)))
            }
            TabEdit::OrderMove {
                scope,
                id,
                target,
                after,
                shown,
            } => {
                // One compare-and-set per try, from the doc as it is now: a drop
                // never writes back another window's stale order.
                for _ in 0..5 {
                    let doc = self.call("doc.get", json!({"name":"projects.order"}))?;
                    // Nothing moves: done. A list at its cap is refused out loud (Capacity), never as a no-op.
                    let Some(value) = order_move(&doc["value"], &scope, &id, &target, after, &shown)? else {
                        return Ok(());
                    };
                    match self.call(
                        "doc.set",
                        json!({"name":"projects.order","value":value,"version":doc["version"]}),
                    ) {
                        Ok(_) => return self.refresh(),
                        Err(Error::Rpc { kind, .. }) if kind == "conflict" => continue,
                        Err(error) => return Err(error),
                    }
                }
                Err(Error::Protocol("the window order kept changing; try again".into()))
            }
            TabEdit::Interrupt { terminal } => {
                self.call("terminal.interrupt", json!({"terminal":terminal}))?;
                Ok(())
            }
            TabEdit::Kill { terminal } => {
                self.call("terminal.kill", json!({"terminal":terminal}))?;
                self.refresh()
            }
            TabEdit::GroupSet { terminal, group } => {
                // A PM dropped into another group, or back onto its repo (factory-r8f.8): its
                // herdr.group label only, presentation; "" removes it.
                self.call(
                    "terminal.label",
                    json!({"terminal":terminal,"labels":{"herdr.group":group.unwrap_or_default()}}),
                )?;
                self.refresh()
            }
            TabEdit::DeaconStart { machine } => self.start_deacon(&machine, cols, rows).map(drop),
            TabEdit::GitLook { .. }
            | TabEdit::FileRead { .. }
            | TabEdit::SpaceOpen { .. }
            | TabEdit::Send { .. } => {
                Err(Error::StaleTarget)
            }
            TabEdit::ToSpace { space, tab, to } => {
                for terminal in self.tab_terminals(&space, &tab) {
                    self.call(
                        "terminal.label",
                        json!({"terminal":terminal,"labels":{"herdr.space":to}}),
                    )?;
                }
                self.edit_doc(|doc| {
                    let tabs = tabs_mut(doc, &space)?;
                    let at = tabs
                        .iter()
                        .position(|t| t["id"] == tab.as_str())
                        .ok_or(Error::StaleTarget)?;
                    let item = tabs.remove(at);
                    tabs_mut(doc, &to)?.push(item);
                    Ok(())
                })
            }
        }
    }
    fn discover(&mut self) -> Result<String> {
        use base64::Engine;
        let result = self.call_slow(
            "machine.exec",
            json!({"argv":["tailscale","status","--json"],"timeout":5}),
        )?;
        if result["code"] != 0 || result["truncated"] == true {
            return Err(Error::Protocol(
                "tailscale status failed on bootstrap host".into(),
            ));
        }
        let bytes = base64::engine::general_purpose::STANDARD
            .decode(result["stdout"].as_str().unwrap_or(""))
            .map_err(|_| Error::Protocol("invalid command output".into()))?;
        let status: Value = serde_json::from_slice(&bytes)?;
        let mut peers = discovery_peers(&status)?;
        let deadline = Instant::now() + Duration::from_secs(30);
        for peer in &mut peers {
            if peer["self"] == true {
                peer["core"] = json!("available");
                continue;
            }
            if peer["online"] != true {
                peer["core"] = json!("offline");
                continue;
            }
            if Instant::now() >= deadline
                || !matches!(
                    peer["os"].as_str(),
                    Some("linux" | "macOS" | "windows" | "freebsd")
                )
            {
                continue;
            }
            let host = peer["host"].as_str().unwrap_or("");
            // Peer names enter argv, never a shell string. Reuse only the
            // bootstrap machine's existing trust; never accept new host keys.
            let probe = self.call_slow("machine.exec", json!({"argv":["ssh","-oBatchMode=yes","-oStrictHostKeyChecking=yes","-oConnectTimeout=2","--",host,"command -v herdr-core >/dev/null && herdr-core server status >/dev/null"],"timeout":3}))?;
            peer["core"] = json!(if probe["code"] == 0 {
                "available"
            } else {
                "unverified"
            });
        }
        Ok(json!({"peers":peers}).to_string())
    }
    fn refresh(&mut self) -> Result<()> {
        // Subscribe precedes reading the app document; doc events/missed force
        // another read. Polling also handles older cores and unlabelled workers.
        self.dirty = false;
        let list = self.call_slow("terminal.list", json!({}))?;
        #[cfg(feature = "android-ui")]
        {
            let mut state = lock(&self.owner.state);
            let selected = state.view["pane_id"].as_str();
            let terminal = list["terminals"].as_array().and_then(|terminals| {
                terminals.iter().find(|terminal| selected.is_some_and(|pane| address(terminal) == Some(pane)))
            });
            state.observe_footer_foreground(terminal, Instant::now());
        }
        let doc = self.call_slow("doc.get", json!({"name":"herdr-app"}))?;
        // Wolf's order of the projects (item 62), kept in this core's doc
        // projects.order by the desktop's sidebar; the phone's project
        // switcher reads it. A core without it (older, or never dragged) has
        // no order: birth order then.
        let order = self
            .call_slow("doc.get", json!({"name":"projects.order"}))
            .map(|o| o["value"].clone())
            .unwrap_or(Value::Null);
        let mut state = lock(&self.owner.state);
        project(&mut state.view, &list["terminals"], &doc["value"])?;
        if state.view["projects_order"] != order {
            state.view["projects_order"] = order;
            bump(&mut state.view);
        }
        Ok(())
    }
    fn attach(&mut self, terminal: &str, cols: u16, rows: u16) -> Result<()> {
        // This attach replaces any reattach still waiting for its turn.
        self.reattach = None;
        // Taken only once an attach of that pane is accepted (below): a pick
        // the core refuses leaves it for the fallback to the previous pane.
        let resumed = self.ended.as_deref() == Some(terminal);
        self.detach()?;
        {
            let mut state = lock(&self.owner.state);
            // The outgoing pane's grid is kept for the phone to save (item 77:
            // panes looked at online read offline). Only the grid object moves;
            // what is sent to the core, and when, is unchanged.
            if let Some(outgoing) = state.terminal.take() {
                let pane = state.view["pane_id"].as_str().unwrap_or("");
                if pane != terminal {
                    crate::remote::depart(self.owner.id, outgoing, pane.to_owned());
                }
            }
            #[cfg(feature = "android-ui")]
            state.invalidate_footer_foreground();
            state.render_id = 0;
            state.painted = false;
            state.view["state"] = json!("connecting");
            bump(&mut state.view);
        }
        // Herdr in front showing it, and how long ago Wolf last used the phone.
        let focus = self
            .focus
            .offered
            .then(|| (self.wants_visible(), self.owner.uses.idle_ms()));
        let uses = self.owner.uses.count();
        let mut params = attach_params(terminal, cols, rows, self.claim.offered, focus);
        if self.history_on_resize {
            params["resize_history"] = json!(RESIZE_HISTORY);
        }
        if resumed && self.history_on_resize {
            // The same pane again after the core ended its stream, on a path
            // that confirmed `resize_history`: the owner then owes one whole
            // history replacement (at once on the main screen, or on the
            // return to it), which replaces this grid's history; the phone
            // replays nothing itself. Elsewhere an ordinary attach (its
            // history, maybe some rows twice; on the alternate screen an old
            // owner sends none, so the main history is not brought back).
            params["resumed"] = json!(true);
        }
        let reply = self.call("terminal.attach", params)?;
        if resumed {
            self.ended = None;
        }
        // Only the owner's echo confirms it (relays pass on only that): no
        // echo, and the path cannot carry it, so it is not asked again.
        if self.history_on_resize && reply["resize_history"].as_u64().unwrap_or(0) == 0 {
            self.history_on_resize = false;
        }
        // Uses before this attach are in its idle_ms, not a WINDOW_FOCUS of their own.
        // Frames only where the pane's owner applies the rule through every hop:
        // the reply says focus_by_use as well as focus_updates.
        self.focus.frames =
            self.focus.offered && reply["focus_updates"] == true && reply["focus_by_use"] == true;
        self.focus.on = self.focus.frames && focus.is_some_and(|(focused, _)| focused);
        self.focus.sent_at = None;
        self.focus.uses = uses;
        self.focus.typed = 0;
        // A core (and path) that will send RESIZE before repainting says so;
        // an older one does not, and the phone's own size stays the grid.
        self.negotiated = reply["resize_notifications"] == true;
        self.claim.frames = self.claim.offered && reply["visibility_updates"] == true;
        self.claim.shown = false;
        self.claim.measured = false;
        self.claim.attached_at = Some(Instant::now());
        self.claim.parked = None;
        let channel = reply["channel"]
            .as_u64()
            .filter(|c| *c > 0 && *c <= u32::MAX as u64)
            .ok_or_else(|| Error::Protocol("invalid attach channel".into()))?
            as u32;
        let (tx, rx) = mpsc::sync_channel(256);
        let commands = self.owner.commands.clone();
        let input = StreamWrite {
            commands: commands.clone(),
            channel,
            to: StreamTo::Typed(self.owner.input.clone()),
        };
        // Answers the core left to this viewer (a cursor report, device
        // attributes): AUTOMATIC_INPUT where the core knows it, else DATA as
        // before. Not typed input: no gate holds them.
        let answers = StreamWrite {
            commands: commands.clone(),
            channel,
            to: StreamTo::Answers(if self.automatic_input { AUTOMATIC_INPUT } else { DATA }),
        };
        let session_slot = Arc::new(Mutex::new(Weak::new()));
        let output = StreamRead {
            rx,
            chunks: VecDeque::new(),
            commands: commands.clone(),
            channel,
            session: session_slot.clone(),
        };
        let terminal_session = gpui_rio::Session::start_with_replies(
            output,
            input,
            answers,
            move |cols, rows| {
                let mut bytes = Vec::from(cols.to_le_bytes());
                bytes.extend(rows.to_le_bytes());
                let _ = commands.try_send(Operation::Frame(channel, 3, bytes));
            },
            crate::shell::theme(&crate::model::palette()),
            cols,
            rows,
        )?;
        // The PTY's grid, set before a single replay byte can reach the parser
        // (the output channel opens just below): the first frame is laid out
        // at the program's width, never the phone's.
        if let Some((cols, rows)) = initial_grid(&reply) {
            terminal_session.set_grid(cols, rows);
        }
        *lock(&session_slot) = Arc::downgrade(&terminal_session);
        // The held frame stays until the terminal that adopts this session
        // polls it painted (remote::poll_terminal): a reconnect candidate
        // attaching here may still lose its race.
        self.channel = channel;
        self.output = Some(tx);
        self.painted = false;
        let mut state = lock(&self.owner.state);
        state.terminal = Some(terminal_session);
        state.render_id = NEXT_RENDER.fetch_add(1, Ordering::Relaxed);
        state.painted = false;
        state.view["pane_id"] = json!(terminal);
        state.view["focused_pane"] = json!(terminal);
        state.view["state"] = json!("ready");
        state.view["status"] = json!("Connected to herdr-core");
        // An attach that landed answers any earlier refusal.
        if let Some(view) = state.view.as_object_mut() {
            view.remove("refused");
        }
        mark_focus(&mut state.view);
        bump(&mut state.view);
        Ok(())
    }
}
/// A change asked for from the phone's tab strip or rail, as JSON:
/// `{"op":"tab.rename","space":..,"tab":..,"name":..}`, `tab.move` with
/// `index`, `tab.close`, `tab.split`, `tab.space` with `to`; `space.rename`
/// with `name`, `space.move` with `index`, `space.new` with `kind`
/// (shell, claude or codex); `pane.interrupt` and `pane.kill` with `terminal`.
#[derive(Debug, PartialEq)]
pub(crate) enum TabEdit {
    Rename { space: String, tab: String, name: String },
    Move { space: String, tab: String, index: usize },
    Close { space: String, tab: String },
    Split { space: String, tab: String },
    ToSpace { space: String, tab: String, to: String },
    SpaceRename { space: String, name: String },
    SpaceMove { space: String, index: usize },
    SpaceNew { space: String, kind: &'static str },
    /// A new window of a project (the desktop's C-a c): a tab in `space`,
    /// in `folder` (else the lead's), its terminal labelled parent=<lead>
    /// so it is that project's window wherever its tab goes.
    WindowNew { space: String, lead: String, folder: Option<String>, kind: &'static str },
    /// One drag in the core doc projects.order, as herdr-projects-order moves it:
    /// `id` just before or after `target` in `scope`'s list (an [`OrderScope`]);
    /// `shown`: that list as drawn. A project's window (item 79, `windows.move`)
    /// is the scope `windows:<project>`; the groups and a group's projects
    /// (factory-r8f.8, `order.move`) are `groups` and `group:<name>`.
    OrderMove { scope: OrderScope, id: String, target: String, after: bool, shown: Vec<String> },
    Interrupt { terminal: String },
    Kill { terminal: String },
    /// A PM's sidebar group (factory-r8f.8): `terminal`'s herdr.group label set to
    /// `group`, or removed (None). Display only: no other label is written.
    GroupSet { terminal: String, group: Option<String> },
    DeaconStart { machine: String },
    GitLook { paths: Vec<String> },
    /// `limit`: lines to read, at most FILE_LINES (the phone's offline copies ask for fewer).
    FileRead { terminal: String, path: String, limit: u64 },
    SpaceOpen { folder: String },
    Send { terminal: String, text: String },
}
/// A JSON edit's bound: room for one compose command's text, JSON-escaped.
pub(crate) const MAX_ACTION: usize = 2 * crate::model::MAX_TEXT_BYTES + 1024;
impl TabEdit {
    pub(crate) fn parse(action: &str) -> Option<Self> {
        if !action.starts_with('{') || action.len() > MAX_ACTION {
            return None;
        }
        let value: Value = serde_json::from_str(action).ok()?;
        let id = |key: &str| {
            value[key]
                .as_str()
                .filter(|v| !v.is_empty() && v.len() <= 128 && !v.chars().any(char::is_control))
                .map(str::to_owned)
        };
        let name = || {
            let name = value["name"].as_str()?.trim();
            (!name.is_empty() && name.chars().count() <= 64 && !name.chars().any(char::is_control))
                .then(|| name.to_owned())
        };
        let index = || usize::try_from(value["index"].as_u64()?).ok().map(|i| i.min(512));
        // An absolute folder on that computer: bounded, no control characters.
        let folder = |v: &Value| {
            v.as_str()
                .filter(|p| p.starts_with('/') && p.len() <= 1024 && !p.chars().any(char::is_control))
                .map(str::to_owned)
        };
        Some(match value["op"].as_str()? {
            "tab.rename" => Self::Rename { space: id("space")?, tab: id("tab")?, name: name()? },
            "tab.move" => Self::Move { space: id("space")?, tab: id("tab")?, index: index()? },
            "tab.close" => Self::Close { space: id("space")?, tab: id("tab")? },
            "tab.split" => Self::Split { space: id("space")?, tab: id("tab")? },
            "tab.space" => Self::ToSpace { space: id("space")?, tab: id("tab")?, to: id("to")? },
            "space.rename" => Self::SpaceRename { space: id("space")?, name: name()? },
            "space.move" => Self::SpaceMove { space: id("space")?, index: index()? },
            "space.new" => Self::SpaceNew {
                space: id("space")?,
                kind: match value["kind"].as_str()? {
                    "shell" => "shell",
                    "claude" => "claude",
                    "codex" => "codex",
                    _ => return None,
                },
            },
            "window.new" => Self::WindowNew {
                space: id("space")?,
                // A lead on this core only: a parent never names another computer's terminal.
                lead: id("lead").filter(|l| !l.contains('/'))?,
                folder: match &value["folder"] {
                    Value::Null => None,
                    v => Some(folder(v)?),
                },
                kind: match value["kind"].as_str()? {
                    "shell" => "shell",
                    "claude" => "claude",
                    "codex" => "codex",
                    _ => return None,
                },
            },
            "windows.move" => {
                // As herdr-projects-order bounds them: 1 to 200 characters, at most 1000 names.
                let name = |v: &Value| {
                    v.as_str()
                        .filter(|x| !x.is_empty() && x.len() <= 200 && !x.chars().any(char::is_control))
                        .map(str::to_owned)
                };
                let shown = value["shown"].as_array()?;
                if shown.len() > 1000 {
                    return None;
                }
                Self::OrderMove {
                    scope: OrderScope::Windows(name(&value["project"])?),
                    id: name(&value["id"])?,
                    target: name(&value["target"])?,
                    after: value["after"].as_bool()?,
                    shown: shown.iter().map(name).collect::<Option<Vec<_>>>()?,
                }
            }
            "order.move" => {
                let name = |v: &Value| {
                    v.as_str()
                        .filter(|x| !x.is_empty() && x.len() <= 200 && !x.chars().any(char::is_control))
                        .map(str::to_owned)
                };
                let shown = value["shown"].as_array()?;
                if shown.len() > 1000 {
                    return None;
                }
                let (id, target) = (name(&value["id"])?, name(&value["target"])?);
                if id == target {
                    return None;
                }
                Self::OrderMove {
                    scope: OrderScope::parse(value["scope"].as_str()?)?,
                    id,
                    target,
                    after: value["after"].as_bool()?,
                    shown: shown.iter().map(name).collect::<Option<Vec<_>>>()?,
                }
            }
            "pane.interrupt" => Self::Interrupt { terminal: id("terminal")? },
            "pane.kill" => Self::Kill { terminal: id("terminal")? },
            "group.set" => Self::GroupSet {
                // A lead on this core only, as window.new's.
                terminal: id("terminal").filter(|t| !t.contains('/'))?,
                group: match &value["group"] {
                    Value::Null => None,
                    v => Some(
                        v.as_str()
                            .map(str::trim)
                            .filter(|g| !g.is_empty() && *g != "none" && g.chars().count() <= 40 && !g.chars().any(char::is_control))?
                            .to_owned(),
                    ),
                },
            },
            "deacon.start" => Self::DeaconStart { machine: name().unwrap_or_default() },
            "git.look" => Self::GitLook {
                paths: {
                    let list = value["paths"].as_array()?;
                    if list.is_empty() || list.len() > 96 {
                        return None;
                    }
                    list.iter().map(&folder).collect::<Option<Vec<_>>>()?
                },
            },
            "file.read" => Self::FileRead {
                terminal: id("terminal")?,
                path: value["path"]
                    .as_str()
                    .filter(|p| !p.is_empty() && p.len() <= 4096 && !p.chars().any(char::is_control))
                    .map(str::to_owned)?,
                limit: match &value["limit"] {
                    Value::Null => FILE_LINES,
                    limit => limit.as_u64().filter(|l| (1..=FILE_LINES).contains(l))?,
                },
            },
            "space.open" => Self::SpaceOpen { folder: folder(&value["folder"])? },
            "pane.send" => Self::Send {
                terminal: id("terminal")?,
                text: value["text"]
                    .as_str()
                    .filter(|t| !t.trim().is_empty() && t.chars().count() <= 1000 && !t.chars().any(char::is_control))
                    .map(str::to_owned)?,
            },
            _ => return None,
        })
    }
}
/// The terminal.run of a project's new window (`WindowNew`): a tab of its own
/// in `space`, in `cwd`, working for `lead` (parent=<lead>), as the desktop's
/// C-a c adopts it; an agent through the login shell, as `space.new` starts one.
fn window_run(space: &str, tab: &str, lead: &str, cwd: Value, kind: &str, cols: u16, rows: u16) -> Value {
    let mut run = json!({"cwd":cwd,"keep":true,"labels":{"herdr.space":space,"herdr.tab":tab,"parent":lead},"size":{"cols":cols,"rows":rows},"display":display()});
    if kind != "shell" {
        run["line"] = json!(format!("exec \"${{SHELL:-/bin/sh}}\" -lic {kind}"));
        run["labels"]["agent.kind"] = json!(kind);
    }
    run
}
/// The herdr-app tab of a project's new window: unnamed, so it goes by its
/// agent's task, as a tab the desktop makes does.
fn window_tab(tab: &str, terminal: &str, block: &str, kind: &str) -> Value {
    let root = json!({"children":[{"content":{"terminal":terminal},"id":block,"type":"block"}],"id":tab,"type":"row"});
    json!({"id":tab,"name":kind,"named":false,"root":root})
}
/// Where a project's new window goes: its lead's space, named as the phone
/// shows it; for a lead in no space ("loose", no herdr.space label) a space
/// of its own, named after the lead's project, else its folder.
fn window_space(view: &Value, space: &str, lead: &str) -> (String, String) {
    if space != "loose" && !space.is_empty() {
        let name = view["workspaces"]
            .as_array()
            .and_then(|s| s.iter().find(|s| s["id"] == space))
            .and_then(|s| s["label"].as_str())
            .unwrap_or(space);
        return (space.to_owned(), name.to_owned());
    }
    let pane = view["panes"].as_array().and_then(|p| p.iter().find(|p| p["id"] == lead));
    let text = |key: &str| pane.and_then(|p| p[key].as_str()).filter(|v| !v.is_empty());
    let name = text("project")
        .or_else(|| text("cwd").and_then(|cwd| cwd.trim_end_matches('/').rsplit('/').next()).filter(|n| !n.is_empty()))
        .unwrap_or(lead);
    let id = format!("mobile-{}-{}", std::process::id(), NEXT_RENDER.fetch_add(1, Ordering::Relaxed));
    (id, name.to_owned())
}
/// Puts a new window's tab in herdr-app's layout: appended to `space`'s
/// tabs, the space itself added when the layout lacks it (a space only
/// labels name), so the window can be renamed, moved and closed.
fn add_window_tab(doc: &mut Value, space: &str, name: &str, folder: &Value, entry: &Value) -> Result<()> {
    if doc.is_null() {
        *doc = json!({});
    }
    if !doc["spaces"].is_array() {
        doc["spaces"] = json!([]);
    }
    let spaces = doc["spaces"].as_array_mut().ok_or(Error::StaleTarget)?;
    match spaces.iter_mut().find(|s| s["id"] == space) {
        Some(found) => {
            if !found["tabs"].is_array() {
                found["tabs"] = json!([]);
            }
            let tabs = found["tabs"].as_array_mut().ok_or(Error::StaleTarget)?;
            if !tabs.iter().any(|t| t["id"] == entry["id"]) {
                tabs.push(entry.clone());
            }
            Ok(())
        }
        None => {
            spaces.push(json!({"folder":folder,"id":space,"name":name,"tabs":[entry]}));
            Ok(())
        }
    }
}
/// A rename names the tab for good: `named`, so its window goes by this name
/// and no longer by its agent's task.
fn rename_tab(doc: &mut Value, space: &str, tab: &str, name: &str) -> Result<()> {
    let item = tab_mut(doc, space, tab)?;
    item["name"] = json!(name);
    item["named"] = json!(true);
    Ok(())
}
/// Which list of projects.order a drop moves, as herdr-projects-order names
/// them: `repos`, `repo:<name>` (`repo:` for no repo), `groups`,
/// `group:<name>` (factory-r8f.8), or `windows:<project>` (item 79).
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum OrderScope {
    Repos,
    Repo(String),
    Groups,
    Group(String),
    Windows(String),
}
impl OrderScope {
    fn parse(scope: &str) -> Option<Self> {
        if scope.len() > 210 || scope.chars().any(char::is_control) {
            return None;
        }
        match scope {
            "repos" => return Some(Self::Repos),
            "groups" => return Some(Self::Groups),
            _ => {}
        }
        if let Some(repo) = scope.strip_prefix("repo:") {
            return Some(Self::Repo(repo.to_owned()));
        }
        if let Some(group) = scope.strip_prefix("group:") {
            return (!group.is_empty()).then(|| Self::Group(group.to_owned()));
        }
        let project = scope.strip_prefix("windows:")?;
        (!project.is_empty()).then(|| Self::Windows(project.to_owned()))
    }
    /// Its list in the doc: the top key, and the key in that object (None: a top list).
    fn place(&self) -> (&'static str, Option<&str>) {
        match self {
            Self::Repos => ("repos", None),
            Self::Groups => ("groups", None),
            Self::Repo(repo) => ("projects", Some(repo)),
            Self::Group(group) => ("grouped", Some(group)),
            Self::Windows(project) => ("windows", Some(project)),
        }
    }
}
/// herdr-projects-order's bound on one list.
const ORDER_MAX_IDS: usize = 1000;
/// The keys herdr-projects-order reads; any other key is a newer writer's, kept as it is.
const ORDER_KNOWN: [&str; 5] = ["repos", "projects", "windows", "groups", "grouped"];
/// herdr-projects-order's reading of the projects.order doc: lists of names
/// only; `windows`, `groups` and `grouped` only once something is stored
/// there, so older readers see the doc as before; and every key it doesn't
/// know kept as it is, so a move here never erases another surface's order.
fn order_clean(value: &Value) -> Value {
    let names = |v: &Value| -> Vec<Value> {
        v.as_array()
            .map(|a| a.iter().filter(|x| x.is_string()).cloned().collect())
            .unwrap_or_default()
    };
    let lists = |v: &Value| -> serde_json::Map<String, Value> {
        v.as_object()
            .map(|o| o.iter().filter(|(_, ids)| ids.is_array()).map(|(k, ids)| (k.clone(), Value::from(names(ids)))).collect())
            .unwrap_or_default()
    };
    let mut out = json!({"repos": names(&value["repos"]), "projects": lists(&value["projects"])});
    let windows = lists(&value["windows"]);
    if !windows.is_empty() {
        out["windows"] = Value::from(windows);
    }
    let groups = names(&value["groups"]);
    if !groups.is_empty() {
        out["groups"] = Value::from(groups);
    }
    let grouped = lists(&value["grouped"]);
    if !grouped.is_empty() {
        out["grouped"] = Value::from(grouped);
    }
    if let Some(all) = value.as_object() {
        for (key, kept) in all.iter().filter(|(key, _)| !ORDER_KNOWN.contains(&key.as_str())) {
            out[key] = kept.clone();
        }
    }
    out
}
/// One drag in projects.order, as herdr-projects-order makes it: `scope`'s
/// stored list (a project's windows less those no longer shown: they ended),
/// then the names `shown` adds, with `id` just before or after `target`.
/// Only that list changes. Ok(None): nothing moves (either is missing, or it
/// is already there); Err(Capacity): the list would pass herdr-projects-order's
/// 1000 names, which it refuses too.
fn order_move(value: &Value, scope: &OrderScope, id: &str, target: &str, after: bool, shown: &[String]) -> Result<Option<Value>> {
    let mut v = order_clean(value);
    let (top, key) = scope.place();
    let list = match key {
        None => &v[top],
        Some(key) => &v[top][key],
    };
    let stored: Vec<String> = list
        .as_array()
        .map(|a| a.iter().filter_map(|x| x.as_str().map(str::to_owned)).collect())
        .unwrap_or_default();
    let windows = matches!(scope, OrderScope::Windows(_));
    let stored: Vec<String> =
        if windows && !shown.is_empty() { stored.into_iter().filter(|x| shown.contains(x)).collect() } else { stored };
    let mut ids = stored.clone();
    ids.extend(shown.iter().filter(|x| !stored.contains(x)).cloned());
    if id == target || !ids.iter().any(|x| x == id) || !ids.iter().any(|x| x == target) {
        return Ok(None);
    }
    let mut rest: Vec<String> = ids.iter().filter(|x| *x != id).cloned().collect();
    let Some(at) = rest.iter().position(|x| x == target).map(|i| i + usize::from(after)) else {
        return Ok(None);
    };
    rest.insert(at, id.to_owned());
    if rest == ids {
        return Ok(None);
    }
    if rest.len() > ORDER_MAX_IDS {
        return Err(Error::Capacity);
    }
    match key {
        None => v[top] = json!(rest),
        Some(key) => {
            if !v[top].is_object() {
                v[top] = json!({});
            }
            v[top][key] = json!(rest);
        }
    }
    Ok(Some(v))
}
/// Appends one space to herdr-app's document, keeping every space and tab
/// already there (edit_doc hands it the freshest version on each try).
fn add_space(doc: &mut Value, entry: &Value) -> Result<()> {
    if doc.is_null() {
        *doc = json!({});
    }
    if !doc["spaces"].is_array() {
        doc["spaces"] = json!([]);
    }
    let spaces = doc["spaces"].as_array_mut().ok_or(Error::StaleTarget)?;
    if !spaces.iter().any(|s| s["id"] == entry["id"]) {
        spaces.push(entry.clone());
    }
    Ok(())
}
/// What the phone hears when terminal.send fails: `refused: "blocked"` (code
/// 9, as hc exits) when the program waits on its own question, else the error.
/// What `pane.send` answers when herdr-core typed the text where Enter may
/// not submit it: it may wait in the prompt.
const UNSUBMITTED: &str = "typed; it may not be submitted; check its prompt";
/// As [`UNSUBMITTED`], when the core did not say whether it typed the text.
const MAYBE_TYPED: &str = "may have been typed, and may not be submitted; check its prompt";
/// How long before the caller gives up `pane.send` stops starting calls, so
/// its answer (sent or not) reaches the caller rather than a Busy.
const REPLY_MARGIN: Duration = Duration::from_secs(2);
fn send_refusal(error: &Error) -> Value {
    match error {
        Error::Rpc { kind, .. } if kind == "blocked" => {
            json!({"queued":false,"refused":"blocked","code":9})
        }
        _ => json!({"queued":false,"error":error.to_string()}),
    }
}
/// How long a bounded transcript read may take: the core formats only the
/// rows asked for, so this is generous.
pub(crate) const READ_WAIT: Duration = Duration::from_secs(10);
/// A bounded read's answer as the phone keeps it: the text (within the bound
/// asked for, else a protocol error), whether the core cut it, whether it is
/// the screen only, and the
/// incarnation it read, or null when the core could not say (then the phone
/// keeps nothing of it).
fn transcript_reply(result: &Value, max_bytes: usize) -> Result<Value> {
    let text = result["text"]
        .as_str()
        .ok_or_else(|| Error::Protocol("missing read text".into()))?;
    // The bound is on JSON-escaped bytes, which are never fewer than the raw ones.
    if text.len() > max_bytes {
        return Err(Error::Protocol("read past its bound".into()));
    }
    let incarnation = result["incarnation"]
        .as_str()
        .filter(|i| !i.is_empty() && i.len() <= 64 && i.chars().all(|c| c.is_ascii_alphanumeric()));
    Ok(json!({
        "supported": true,
        "text": text,
        "truncated": result["truncated"].as_bool().unwrap_or(false),
        // The screen alone (a full-screen program read without stitching), not
        // its history: offline, the phone says so instead of offering more.
        "screen": result["how"] == "screen",
        "incarnation": incarnation,
    }))
}
/// A put sends up to 8 MiB (about 11 MB of base64) down the phone's link.
pub(crate) const PUT_WAIT: Duration = Duration::from_secs(60);
/// The phone's git look, one `sh -c` over the folders it shows (see git_look).
/// Entries a folder listing shows; more says so.
const FOLDER_ENTRIES: usize = 500;
/// One line per entry, `type<TAB>size<TAB>mtime<TAB>name` (GNU find); exit 3 when `$1` is no
/// folder. A find without -printf (macOS) falls back to names, a trailing / marking folders.
const LIST_FOLDER: &str = r#"[ -d "$1" ] || exit 3
cd -- "$1" || exit 3
find . -mindepth 1 -maxdepth 1 -printf '%y\t%s\t%T@\t%P\n' 2>/dev/null | head -n 2000 && exit 0
ls -1Ap | head -n 2000"#;

/// The file view's reply for a folder: `{"queued":true,"path","folder":true,"entries":[{"name",
/// "dir","size","mtime"}],"more"}`, folders first, then by name. Names with control
/// characters (a line break inside a name) are left out rather than shown wrong.
fn folder_reply(folder: &str, out: &str) -> Value {
    let mut entries: Vec<(bool, String, Option<u64>, Option<f64>)> = Vec::new();
    for line in out.lines() {
        let fields: Vec<&str> = line.splitn(4, '\t').collect();
        let (dir, size, mtime, name) = match fields.as_slice() {
            [kind, size, mtime, name] => (*kind == "d", size.parse().ok(), mtime.parse().ok(), (*name).to_owned()),
            [name] => match name.strip_suffix('/') {
                Some(folder) => (true, None, None, folder.to_owned()),
                None => (false, None, None, (*name).to_owned()),
            },
            _ => continue,
        };
        if name.is_empty() || name == "." || name == ".." || name.chars().any(char::is_control) {
            continue;
        }
        entries.push((dir, name, size, mtime));
    }
    entries.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    let more = entries.len() > FOLDER_ENTRIES;
    entries.truncate(FOLDER_ENTRIES);
    let entries: Vec<Value> = entries
        .into_iter()
        .map(|(dir, name, size, mtime)| json!({"name":name,"dir":dir,"size":size,"mtime":mtime.map(|m| m as i64)}))
        .collect();
    json!({"queued":true,"path":folder,"folder":true,"entries":entries,"more":more})
}

const GIT_LOOK: &str = r#"seen='
'
tab=$(printf '\t')
counts=''
for p in "$@"; do
  c=$(git -C "$p" rev-parse --path-format=absolute --git-common-dir 2>/dev/null) || { printf 'P\t%s\n' "$p"; continue; }
  t=$(git -C "$p" rev-parse --show-toplevel 2>/dev/null)
  b=$(git -C "$p" symbolic-ref --short -q HEAD 2>/dev/null)
  hit=0
  a='?'; d='?'
  while IFS="$tab" read -r top ahead behind; do
    if [ "$top" = "$t" ]; then
      a=$ahead; d=$behind; hit=1; break
    fi
  done <<EOF
$counts
EOF
  if [ "$hit" = 0 ]; then
    if git -C "$p" rev-parse --verify '@{upstream}' >/dev/null 2>&1; then
      ab=$(git -C "$p" rev-list --left-right --count 'HEAD...@{upstream}' 2>/dev/null) || ab=''
      if [ -n "$ab" ]; then
        IFS="$tab" read -r a d <<EOF
$ab
EOF
      fi
    else
      a=0; d=0
    fi
    counts="$counts
$t$tab$a$tab$d"
  fi
  printf 'P\t%s\t%s\t%s\t%s\t%s\t%s\n' "$p" "$c" "$t" "$b" "$a" "$d"
  case "$seen" in *"
$c
"*) continue;; esac
  seen="$seen$c
"
  u=$(git -C "$p" remote get-url origin 2>/dev/null) || u=$(git -C "$p" remote -v 2>/dev/null | sed -n '1s/^[^	]*	\([^ ]*\).*/\1/p')
  printf 'U\t%s\t%s\n' "$c" "$u"
  printf 'R\t%s\n' "$c"
  w=$(git -C "$p" worktree list --porcelain 2>/dev/null)
  if [ "${#w}" -gt 2000000 ]; then
    printf '%s' "$w" | head -c 2000000; printf '\nT\n'
  else
    printf '%s\n' "$w"
  fi
  printf '\nE\n'
done"#;
/// terminal.attach's parameters: the pane's size is an offer; the phone asks
/// for RESIZE frames so it can follow the PTY's authoritative grid.
fn attach_params(
    terminal: &str,
    cols: u16,
    rows: u16,
    visibility: bool,
    focus: Option<(bool, u64)>,
) -> Value {
    let mut params = json!({"terminal":terminal,"cols":cols,"rows":rows,"history":1000,"display":display(),"resize_notifications":true});
    if visibility {
        // Hidden until a measured RESIZE: the attach-time size is only the
        // phone's estimate and must not lead the grid.
        params["visibility_updates"] = json!(true);
        params["visible"] = json!(false);
    }
    if let Some((focused, idle_ms)) = focus {
        // Item 71: whether Herdr is in front showing this pane, and how long
        // ago Wolf last used the phone (an attach he caused: just now).
        params["focus_updates"] = json!(true);
        params["focused"] = json!(focused);
        params["idle_ms"] = json!(idle_ms);
    }
    params
}
/// Whether the core's hello lists `feature`.
fn offers(hello: &Value, feature: &str) -> bool {
    hello["result"]["features"]
        .as_array()
        .is_some_and(|features| features.iter().any(|f| f == feature))
}
/// The PTY's grid from an attach reply, when the path negotiated RESIZE.
fn initial_grid(reply: &Value) -> Option<(u16, u16)> {
    if reply["resize_notifications"] != true {
        return None;
    }
    let size = |key: &str| reply["terminal"][key].as_u64().and_then(|v| u16::try_from(v).ok()).filter(|v| *v > 0);
    Some((size("cols")?, size("rows")?))
}
/// A RESIZE frame's payload: columns then rows, little-endian u16 each.
fn resize_frame(bytes: &[u8]) -> Option<(u16, u16)> {
    match bytes {
        [c0, c1, r0, r1] => {
            let (cols, rows) = (u16::from_le_bytes([*c0, *c1]), u16::from_le_bytes([*r0, *r1]));
            (cols > 0 && rows > 0).then_some((cols, rows))
        }
        _ => None,
    }
}
/// The deacon's shell line: from ~/Config when it exists (Wolf's own config,
/// never a user repo), else home; Claude with its brief as one argument. The
/// machine name is reduced to plain characters, so it can sit in the quotes.
fn deacon_line(machine: &str) -> String {
    let name: String = machine.chars().filter(|c| !c.is_control()).take(64).collect();
    let name = name.trim();
    let here = if name.is_empty() { "this computer".to_owned() } else { format!("this computer ({name})") };
    let task = format!(
        "You are the Deacon for {here}; use the deacon skill. If you are not labelled yet, run hc label $HC_TERMINAL_ID role=deacon. Take inventory only until Wolf gives you a goal. Do not start duplicate project managers or workers, and do not restart or switch anything."
    );
    // The terminal starts in the Deacon's folder (terminal.run's cwd).
    format!("exec \"${{SHELL:-/bin/sh}}\" -lic 'claude \"$0\"' {}", sh_quote(&task))
}
/// Makes and prints the Deacon's folder on the computer that runs it. Fixed
/// text: nothing from the phone is put into it.
const DEACON_DIR: &str = r#"mkdir -p "$HOME/.herdr/deacon" && cd "$HOME/.herdr/deacon" && pwd"#;
/// The folder DEACON_DIR printed: one absolute path ending in .herdr/deacon.
fn deacon_dir(stdout: &str) -> Option<String> {
    let path = stdout.strip_suffix('\n').unwrap_or(stdout);
    (path.starts_with('/')
        && path.trim_end_matches('/').ends_with("/.herdr/deacon")
        && !path.chars().any(char::is_control))
    .then(|| path.to_owned())
}
/// Lines the file view reads at most; a longer file says it was cut.
const FILE_LINES: u64 = 20_000;
/// What machine.exec wrote to stdout, as text.
fn exec_stdout(result: &Value) -> Result<String> {
    use base64::Engine;
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(result["stdout"].as_str().unwrap_or(""))
        .map_err(|_| Error::Protocol("invalid command output".into()))?;
    Ok(String::from_utf8_lossy(&bytes).into_owned())
}
/// An `open_file` event (an agent's `hc open-file`, proposed for herdr-core):
/// `{"terminal","path","line","seq"}` for the file view, or None for any
/// other message or a malformed one.
fn open_file_event(message: &Value) -> Option<Value> {
    let params = &message["params"];
    if message["method"] != "event" || params["type"] != "open_file" {
        return None;
    }
    let terminal = params["terminal"].as_str().filter(|t| !t.is_empty() && t.len() <= 128)?;
    let path = params["data"]["path"]
        .as_str()
        .filter(|p| p.starts_with('/') && p.len() <= 4096 && !p.chars().any(char::is_control))?;
    let line = params["data"]["line"].as_u64().filter(|l| *l <= u64::from(u32::MAX)).unwrap_or(0);
    Some(json!({"terminal":terminal,"path":path,"line":line,"seq":params["seq"].as_u64().unwrap_or(0)}))
}
/// One POSIX shell word for any text: single quotes, each ' as '\''.
fn sh_quote(text: &str) -> String {
    format!("'{}'", text.replace('\'', r"'\''"))
}
/// This core's one deacon, as the Fleet picks it: a live local terminal
/// labelled role=deacon (oldest first, then address), else the first
/// unlabelled agent in a space named "deacon" (space, then tab order).
/// Federated `machine/tN` entries belong to other computers and never count.
fn canonical_deacon(terminals: &Value, doc: &Value) -> Option<String> {
    let live: Vec<&Value> = terminals
        .as_array()?
        .iter()
        .filter(|t| t["state"] == "live")
        .filter(|t| address(t).is_some_and(|a| !a.contains('/')))
        .collect();
    fn role(t: &Value) -> Option<&str> {
        t["labels"]["role"].as_str().filter(|r| !r.is_empty() && *r != "none")
    }
    let labelled = live
        .iter()
        .filter(|t| role(t) == Some("deacon"))
        .min_by_key(|t| (t["created_ms"].as_u64().unwrap_or(u64::MAX), address(t).unwrap_or("").to_owned()));
    if let Some(t) = labelled {
        return address(t).map(str::to_owned);
    }
    let spaces = doc["spaces"].as_array()?;
    let place = |t: &Value| -> Option<(usize, usize)> {
        let space = t["labels"]["herdr.space"].as_str()?;
        let tab = t["labels"]["herdr.tab"].as_str().unwrap_or("");
        let at = spaces.iter().position(|s| {
            s["id"] == space && s["name"].as_str().is_some_and(|n| n.eq_ignore_ascii_case("deacon"))
        })?;
        let tabs = spaces[at]["tabs"].as_array();
        let tab_at = tabs.and_then(|ts| ts.iter().position(|x| x["id"] == tab)).unwrap_or(usize::MAX);
        Some((at, tab_at))
    };
    let agent = |t: &Value| {
        t["status"]["state"].as_str().is_some_and(|s| !s.is_empty())
            || t["labels"]["agent.kind"].as_str().is_some_and(|k| !k.is_empty() && k != "none")
    };
    live.iter()
        .filter(|t| role(t).is_none() && agent(t))
        .filter_map(|t| place(t).map(|p| (p, t["created_ms"].as_u64().unwrap_or(u64::MAX), *t)))
        .min_by_key(|(p, created, t)| (*p, *created, address(t).unwrap_or("").to_owned()))
        .and_then(|(_, _, t)| address(t).map(str::to_owned))
}
/// A live local terminal already at `folder`: one in a space whose folder it
/// is, else one whose working directory is in it.
fn existing_at(terminals: &Value, doc: &Value, folder: &str) -> Option<String> {
    let folder = folder.trim_end_matches('/');
    let within = |path: &str| {
        let path = path.trim_end_matches('/');
        path == folder || path.strip_prefix(folder).is_some_and(|rest| rest.starts_with('/'))
    };
    let live: Vec<&Value> = terminals
        .as_array()?
        .iter()
        .filter(|t| t["state"] == "live" && address(t).is_some_and(|a| !a.contains('/')))
        .collect();
    let spaces: Vec<&str> = doc["spaces"]
        .as_array()
        .map(|list| {
            list.iter()
                .filter(|s| s["folder"].as_str().is_some_and(|f| f.trim_end_matches('/') == folder))
                .filter_map(|s| s["id"].as_str())
                .collect()
        })
        .unwrap_or_default();
    live.iter()
        .find(|t| t["labels"]["herdr.space"].as_str().is_some_and(|s| spaces.contains(&s)))
        .or_else(|| live.iter().find(|t| t["cwd"].as_str().is_some_and(within)))
        .and_then(|t| address(t).map(str::to_owned))
}
fn address(terminal: &Value) -> Option<&str> {
    terminal["address"].as_str().or(terminal["id"].as_str())
}
fn tabs_mut<'a>(doc: &'a mut Value, space: &str) -> Result<&'a mut Vec<Value>> {
    doc["spaces"]
        .as_array_mut()
        .and_then(|spaces| spaces.iter_mut().find(|s| s["id"] == space))
        .and_then(|s| s["tabs"].as_array_mut())
        .ok_or(Error::StaleTarget)
}
fn tab_mut<'a>(doc: &'a mut Value, space: &str, tab: &str) -> Result<&'a mut Value> {
    tabs_mut(doc, space)?
        .iter_mut()
        .find(|t| t["id"] == tab)
        .ok_or(Error::StaleTarget)
}
/// One item of an attached stream, in the core's order.
enum Chunk {
    Data(Vec<u8>),
    /// The PTY's authoritative grid (a RESIZE frame).
    Grid(u16, u16),
}
struct StreamRead {
    rx: mpsc::Receiver<Chunk>,
    chunks: VecDeque<u8>,
    commands: mpsc::SyncSender<Operation>,
    channel: u32,
    /// The session this stream feeds, for in-order grid changes.
    session: Arc<Mutex<Weak<gpui_rio::Session>>>,
}
impl Read for StreamRead {
    /// A Grid item is reached only once every earlier byte was handed out
    /// (and so parsed: Rio parses each read before reading again). It is
    /// queued with the session and this read returns no bytes, so Rio's
    /// reader applies it next, at its parser boundary: it first ends a
    /// synchronized update pending under the old grid, then switches grids,
    /// and only then reads the DATA after it.
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        if buffer.is_empty() {
            return Ok(0);
        }
        while self.chunks.is_empty() {
            match self.rx.recv_timeout(Duration::from_millis(50)) {
                Ok(Chunk::Data(bytes)) => self.chunks.extend(bytes),
                Ok(Chunk::Grid(cols, rows)) => {
                    if let Some(session) = lock(&self.session).upgrade() {
                        session.queue_grid(cols, rows);
                    }
                    return Err(io::ErrorKind::TimedOut.into());
                }
                Err(mpsc::RecvTimeoutError::Timeout) => return Err(io::ErrorKind::TimedOut.into()),
                Err(_) => return Ok(0),
            }
        }
        let n = buffer.len().min(self.chunks.len());
        for byte in &mut buffer[..n] {
            *byte = self
                .chunks
                .pop_front()
                .ok_or(io::ErrorKind::UnexpectedEof)?;
        }
        self.commands
            .try_send(Operation::Frame(
                self.channel,
                1,
                (n as u32).to_le_bytes().to_vec(),
            ))
            .map_err(|_| io::ErrorKind::BrokenPipe)?;
        Ok(n)
    }
}
struct StreamWrite {
    commands: mpsc::SyncSender<Operation>,
    channel: u32,
    to: StreamTo,
}
/// What a terminal's writes are.
enum StreamTo {
    /// What is typed into it: admitted by this gate, with its epoch.
    Typed(Arc<crate::remote::InputGate>),
    /// Its own answers to the program's queries, as frames of this kind.
    Answers(u8),
}
impl Write for StreamWrite {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        let operation = match &self.to {
            StreamTo::Typed(gate) => match gate.ticket() {
                Some(ticket) => Operation::Input(self.channel, ticket, bytes.to_vec()),
                // Typed with input closed: nothing goes, now or later.
                None => return Ok(bytes.len()),
            },
            StreamTo::Answers(kind) => Operation::Frame(self.channel, *kind, bytes.to_vec()),
        };
        self.commands
            .try_send(operation)
            .map_err(|_| io::ErrorKind::BrokenPipe)?;
        Ok(bytes.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

/// The palette as herdr-core display facts: the core answers the program's
/// color queries (OSC 10/11) with them and strips those queries from the
/// stream, so the phone's emulator never answers twice.
fn display() -> Value {
    let palette = crate::model::palette();
    json!({
        "fg": format!("#{:06x}", palette.foreground),
        "bg": format!("#{:06x}", palette.background),
    })
}

pub(crate) fn run(
    owner: &Arc<Session>,
    socket: UnixStream,
    cols: u16,
    rows: u16,
    active: bool,
    commands: mpsc::Receiver<Operation>,
) -> Result<()> {
    socket.set_read_timeout(Some(Duration::from_millis(50)))?;
    socket.set_write_timeout(Some(WRITE_SLICE))?;
    let mut socket = Link::new(socket, &owner.heard);
    socket.write_all(b"{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"hello\",\"params\":{\"generation\":1,\"framed\":true}}\n")?;
    // Preserve bytes read past the plain-mode newline in the framed decoder.
    let mut hello = Vec::new();
    let deadline = Instant::now() + Duration::from_secs(15);
    loop {
        if owner.cancel.is_cancelled() {
            return Err(Error::Closed);
        }
        if Instant::now() >= deadline {
            return Err(Error::Protocol("hello timed out".into()));
        }
        let mut byte = [0];
        match socket.read(&mut byte) {
            Ok(0) => return Err(Error::Closed),
            Ok(_) if byte[0] == b'\n' => break,
            Ok(_) => hello.push(byte[0]),
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::WouldBlock
                        | io::ErrorKind::TimedOut
                        | io::ErrorKind::Interrupted
                ) =>
            {
                continue;
            }
            Err(e) => return Err(e.into()),
        }
        if hello.len() > 1024 * 1024 {
            return Err(Error::Capacity);
        }
    }
    let hello: Value = serde_json::from_slice(&hello)?;
    if hello["id"] != 0 || hello["result"]["generation"] != 1 {
        return Err(Error::Protocol("incompatible herdr-core handshake".into()));
    }
    {
        let mut state = lock(&owner.state);
        state.view["boot_id"] = hello["result"]["core"]["id"].clone();
        // What the phone may rely on from this core, for its offline transcripts.
        state.view["features"] = json!({
            "read_bounded": offers(&hello, "read-bounded"),
            "incarnation": offers(&hello, "incarnation"),
            // A hidden viewer can attach, claiming no grid (a machine switch's candidate).
            "viewer_visibility": offers(&hello, "viewer_visibility"),
        });
    }
    let mut connection = Connection {
        socket,
        late_replies: 0,
        commands: Some(&commands),
        decoder: Decoder::default(),
        owner,
        serial: 0,
        channel: 0,
        output: None,
        events: 0,
        event_carry: Vec::new(),
        dirty: false,
        negotiated: false,
        claim: Claim {
            offered: offers(&hello, "viewer_visibility"),
            ..Claim::default()
        },
        history_on_resize: offers(&hello, "resize_history"),
        reattach: None,
        reattached_at: None,
        ended: None,
        automatic_input: offers(&hello, "automatic_input"),
        transcripts: offers(&hello, "read-bounded") && offers(&hello, "incarnation"),
        held: None,
        focus: Focus {
            offered: offers(&hello, "viewer_focus") && offers(&hello, "focus_by_use"),
            ..Focus::default()
        },
        painted: false,
        ping: Ping::new(),
        admitting: None,
    };
    let result = serve(&mut connection, cols, rows, active, &commands);
    // A torn link may have half a frame on it: anything more would be read as
    // that frame's rest, so the session ends without its framed goodbye, and
    // dropping the socket aborts the transport.
    if !connection.socket.torn {
        connection.release();
    }
    match result {
        // Cancelled while waiting on the socket: the phone closed the session,
        // which is how it ends normally, not a failure.
        Err(Error::Closed) if owner.cancel.is_cancelled() => Ok(()),
        result => result,
    }
}

fn serve(
    connection: &mut Connection<'_>,
    mut cols: u16,
    mut rows: u16,
    active: bool,
    commands: &mpsc::Receiver<Operation>,
) -> Result<()> {
    let owner = connection.owner;
    let subscribed = connection.call("events.subscribe", json!({}))?;
    connection.events = subscribed["channel"]
        .as_u64()
        .ok_or_else(|| Error::Protocol("missing event channel".into()))?
        as u32;
    connection.refresh()?;
    let first = lock(&owner.state).view["panes"]
        .as_array()
        .and_then(|panes| panes.first())
        .and_then(|p| p["id"].as_str())
        .map(str::to_owned);
    if let Some(first) = first.as_ref().filter(|_| active) {
        if connection.may_attach() {
            connection.attach(first, cols, rows)?;
        } else {
            connection.claim.parked = Some(first.clone());
        }
    } else {
        let mut state = lock(&owner.state);
        state.view["state"] = json!("ready");
        state.view["status"] = json!(if first.is_some() {
            "Connected to herdr-core"
        } else {
            "No live terminals on this host"
        });
        bump(&mut state.view);
    }
    let mut refreshed = Instant::now();
    while !owner.cancel.is_cancelled() {
        for _ in 0..64 {
            let next = connection.held.take().map_or_else(|| commands.try_recv(), Ok);
            match next {
                // A slow call keeps the core quiet on its slot, never the link: its
                // pings go beside it (call_pumping), so silence still means a dead path.
                Ok(Operation::Discover(reply)) => {
                    let _ = reply.send(connection.discover());
                }
                Ok(Operation::Action(action, reply, until, ticket)) => {
                    // Its caller gave up (and was told Busy): never run it late, so a retry
                    // cannot start a second shell or Deacon.
                    if until.is_some_and(|until| Instant::now() >= until) {
                        let _ = reply.send(Err(Error::Busy));
                    } else {
                        // Asked while the link was live: none of its requests goes once the
                        // phone closed its input since (in doubt, parked).
                        connection.admitting = Some(ticket);
                        let done = connection.action(&action, until, cols, rows);
                        connection.admitting = None;
                        answer(&reply, done)?;
                    }
                }
                Ok(Operation::Put(file, reply, ticket)) => {
                    connection.admitting = Some(ticket);
                    let done = connection.put(&file);
                    connection.admitting = None;
                    answer(&reply, done)?;
                }
                Ok(Operation::Input(channel, ticket, bytes)) if channel == connection.channel => {
                    connection.type_keys(channel, ticket, &bytes)?
                }
                Ok(Operation::Compose(compose, reply)) => connection.compose(compose, &reply)?,
                Ok(Operation::Read(request, reply)) => {
                    let _ = reply.send(connection.read_transcript(&request, commands));
                }
                Ok(Operation::Frame(channel, kind, bytes)) if channel == connection.channel => {
                    // Later attaches and new shells start at the viewer's
                    // current size, not the size it connected with.
                    if let (RESIZE, [c0, c1, r0, r1]) = (kind, bytes.as_slice()) {
                        (cols, rows) = (
                            u16::from_le_bytes([*c0, *c1]),
                            u16::from_le_bytes([*r0, *r1]),
                        );
                        // Hidden, the size is only remembered: it is offered
                        // again, fresh, when the viewer is shown.
                        if !connection.wants_visible() {
                            continue;
                        }
                        connection.claim.measured = true;
                    }
                    write_frame(&mut connection.socket, channel, kind, &bytes)?
                }
                Ok(_) => {}
                Err(_) => break,
            }
        }
        connection.sync_claim(cols, rows)?;
        connection.sync_focus()?;
        let mut switch = lock(&owner.focus).take();
        if !connection.may_attach() {
            // Hidden without VISIBILITY frames: remember the pick, claim nothing.
            if let Some((terminal, _)) = switch.take() {
                // A person's pick: an owed reattach of another pane is off.
                if connection.reattach.as_ref().is_some_and(|owed| *owed != terminal) {
                    connection.reattach = None;
                }
                connection.claim.parked = Some(terminal);
            }
        }
        if let Some((terminal, asked)) = switch {
            let previous = lock(&owner.state).view["pane_id"]
                .as_str()
                .unwrap_or("")
                .to_owned();
            match connection.attach(&terminal, cols, rows) {
                Ok(()) => {
                    #[cfg(feature = "android-ui")]
                    log::warn!("switch {terminal}: attached after {:?}", asked.elapsed());
                }
                // herdr-core refused (the window closed, an agent restarted
                // under a new id): stay on the window that was showing and
                // refresh, instead of ending the session.
                Err(reason @ (Error::Protocol(_) | Error::Timeout { .. } | Error::Rpc { .. })) => {
                    #[cfg(feature = "android-ui")]
                    log::warn!("switch {terminal} refused: {reason}");
                    #[cfg(not(feature = "android-ui"))]
                    let _ = reason;
                    let why = reason.to_string();
                    connection.refresh()?;
                    let back = !previous.is_empty()
                        && previous != terminal
                        && connection.attach(&previous, cols, rows).map_or_else(
                            |error| match error {
                                Error::Protocol(_) | Error::Timeout { .. } | Error::Rpc { .. } => Ok(false),
                                other => Err(other),
                            },
                            |()| Ok(true),
                        )?;
                    if !back {
                        connection.refresh()?;
                        // Nothing to fall back to (a session opened for this switch, or the
                        // previous pane refused too): say so, instead of "connecting" forever.
                        refused(&mut lock(&owner.state).view, &terminal, &why);
                    }
                }
                Err(error) => return Err(error),
            }
            #[cfg(not(feature = "android-ui"))]
            let _ = asked;
        }
        if let Some(frame) = connection.read()? {
            connection.deliver(frame)?;
        }
        if connection.reattached_at.is_none_or(|at| at.elapsed() >= REATTACH_EVERY)
            && let Some(pane) = connection.reattach.take()
            // A newer pick (also one parked while hidden) wins over the old pane.
            && connection.claim.parked.as_ref().is_none_or(|parked| *parked == pane)
            && lock(&owner.state).view["pane_id"] == pane.as_str()
        {
            if !connection.may_attach() {
                // Hidden by now on a path that cannot say so: parked like any
                // hidden pane, attached when shown.
                connection.detach()?;
                connection.claim.parked = Some(pane);
            } else {
                connection.reattached_at = Some(Instant::now());
                match connection.attach(&pane, cols, rows) {
                    Ok(()) => {}
                    // Refused (the program ended, the pane is gone): it stays ended.
                    Err(Error::Protocol(_) | Error::Timeout { .. } | Error::Rpc { .. }) => {
                        let mut state = lock(&owner.state);
                        state.view["state"] = json!("connecting");
                        state.view["status"] = json!("Terminal stream ended; select a terminal to attach again");
                        bump(&mut state.view);
                    }
                    Err(error) => return Err(error),
                }
            }
        }
        // The phone's probe, and the heartbeat while on screen.
        connection.ping_if_due()?;
        // Parked off screen (hidden), nothing is refreshed on its own: the
        // phone probes when it shows the session again.
        let due = connection.wants_visible()
            && (refreshed.elapsed() >= Duration::from_secs(2)
                || (connection.dirty
                    && refreshed.elapsed()
                        >= if connection.channel != 0 {
                            // The session on screen: quick, but no busier than the
                            // rail's eye needs while agents report constantly.
                            Duration::from_millis(400)
                        } else {
                            // A host only sampled for the rail or Home.
                            Duration::from_secs(1)
                        }));
        if due {
            let started = Instant::now();
            connection.refresh()?;
            #[cfg(feature = "android-ui")]
            if started.elapsed() > Duration::from_secs(1) {
                log::warn!("refresh took {:?}", started.elapsed());
            }
            #[cfg(not(feature = "android-ui"))]
            let _ = started;
            refreshed = Instant::now();
        }
    }
    Ok(())
}

/// The herdr-app document owns layout; labels associate terminals with its IDs.
/// Unlabelled hc terminals remain available without inventing server layout.
fn project(view: &mut Value, terminals: &Value, doc: &Value) -> Result<()> {
    let terminals = terminals
        .as_array()
        .ok_or_else(|| Error::Protocol("invalid terminal list".into()))?;
    if terminals.len() > 16_384 {
        return Err(Error::Capacity);
    }
    let mut spaces = Vec::new();
    let mut tabs = Vec::new();
    let mut panes = Vec::new();
    let mut seen_spaces = std::collections::HashSet::new();
    let mut seen_tabs = std::collections::HashSet::new();
    if let Some(items) = doc["spaces"].as_array() {
        for space in items {
            let Some(id) = space["id"].as_str() else {
                continue;
            };
            seen_spaces.insert(id.to_owned());
            spaces.push(json!({"id":id,"label":space["name"].as_str().unwrap_or(id),"focused":false,"status":""}));
            if let Some(items) = space["tabs"].as_array() {
                for tab in items {
                    if let Some(tab_id) = tab["id"].as_str() {
                        seen_tabs.insert((id.to_owned(), tab_id.to_owned()));
                        // `named`: whether someone named the tab (the desktop's
                        // window names: an unnamed one goes by its task).
                        tabs.push(json!({"id":tab_id,"workspace_id":id,"label":tab["name"].as_str().unwrap_or(tab_id),"named":tab["named"].as_bool(),"focused":false,"zoomed":false,"status":""}));
                    }
                }
            }
        }
    }
    for terminal in terminals {
        let Some(id) = terminal["address"].as_str().or(terminal["id"].as_str()) else {
            continue;
        };
        if terminal["state"] != "live" {
            continue;
        }
        // Empty labels are a parked terminal (the desktop's Park, the phone's
        // tab.detach): in no tab, so loose, its own window, under its lead.
        let space = terminal["labels"]["herdr.space"]
            .as_str()
            .filter(|s| !s.is_empty())
            .unwrap_or("loose");
        let tab = terminal["labels"]["herdr.tab"].as_str().filter(|t| !t.is_empty()).unwrap_or(id);
        if seen_spaces.insert(space.to_owned()) {
            // A space missing from the app document is named as the desktop
            // shows it: the `where` label's space part, else the folder.
            let named = terminal["labels"]["where"]
                .as_str()
                .and_then(|w| w.split(" / ").next())
                .filter(|w| !w.is_empty())
                .or_else(|| {
                    terminal["cwd"]
                        .as_str()
                        .and_then(|cwd| cwd.trim_end_matches('/').rsplit('/').next())
                        .filter(|name| !name.is_empty())
                });
            let label = if space == "loose" {
                "Other terminals"
            } else {
                named.unwrap_or(space)
            };
            spaces.push(json!({"id":space,"label":label,"focused":false,"status":""}));
        }
        if seen_tabs.insert((space.to_owned(), tab.to_owned())) {
            tabs.push(json!({"id":tab,"workspace_id":space,"label":terminal["name"].as_str().unwrap_or(tab),"focused":false,"zoomed":false,"status":""}));
        }
        let title = terminal["title"]
            .as_str()
            .filter(|s| !s.is_empty())
            .or(terminal["name"].as_str())
            .unwrap_or(id);
        // The agent hierarchy (deacon, managers, workers) as the deacon skill
        // labels it, with hc's own parent as the fallback.
        let labels = &terminal["labels"];
        let label = |key: &str| {
            labels[key]
                .as_str()
                .filter(|v| !v.is_empty() && *v != "none" && v.len() <= 128)
        };
        // Only a harness the agent hook named (claude, codex, ...): a shell's
        // own program name says nothing about an agent.
        let kind = label("agent.kind");
        let mut pane = json!({
            "id": id,
            "title": title,
            "cwd": terminal["cwd"],
            "workspace_id": space,
            "tab_id": tab,
            "status": terminal["status"]["state"].as_str().unwrap_or(""),
            "parent": label("parent").or(terminal["parent"].as_str()).unwrap_or(""),
            "role": label("role").unwrap_or(""),
            "project": label("project").unwrap_or(""),
            // The repo a project sits under, when a label says so (item 61).
            "repo": label("repo").unwrap_or(""),
            "kind": kind.unwrap_or(""),
            // The agent's session id (factory-9zz.12): the phone asks for its history by it.
            "session": label("agent.session").filter(|s| crate::agent_history::plain_session(s)).unwrap_or(""),
            // Its hc name ("phone-rail"): what the phone's rows call it, never its id (factory-jmc).
            "name": terminal["name"].as_str().filter(|n| !n.is_empty() && n.len() <= 128).unwrap_or(""),
            // The factory's join labels: the bead a worker is on, a helper's role (BeadsModel).
            "issue": label("issue").unwrap_or(""),
            "task": label("task").unwrap_or(""),
            "helper": label("helper").unwrap_or(""),
            // A PM's sidebar group (factory-r8f.6): presentation only. herdr.group,
            // else the older group= label, as every reader takes it (factory-r8f.8);
            // the older label on its own too, which a drop never clears.
            "group": label("herdr.group").or_else(|| label("group")).unwrap_or(""),
            "old_group": label("group").unwrap_or(""),
            // What the deacon view shows under each agent: the program's own
            // status message, why it is blocked, and since when (core clock, ms).
            "msg": terminal["status"]["msg"].as_str().map(|m| m.chars().take(240).collect::<String>()).unwrap_or_default(),
            "wait_kind": terminal["status"]["kind"].as_str().unwrap_or(""),
            "status_ms": terminal["status_ms"].as_u64().unwrap_or(0),
            // Picks the canonical deacon when a computer has several candidates.
            "created_ms": terminal["created_ms"].as_u64().unwrap_or(0),
            // Which program runs in it (feature `incarnation`): a transcript
            // is shown offline only for the incarnation it was read from.
            "incarnation": terminal["incarnation"]
                .as_str()
                .filter(|i| !i.is_empty() && i.len() <= 64 && i.chars().all(|c| c.is_ascii_alphanumeric())),
            // What runs in it now: a deacon whose claude ended is a kept shell.
            "program": terminal["foreground"]["name"].as_str().unwrap_or(""),
            // The key herdr-core's own send submits with there, when its
            // template names one (else Enter).
            "core_submit": terminal["submit"].as_str().filter(|k| k.len() <= 32).unwrap_or(""),
        });
        // The agent in it and how input reaches it: provider, send_now, prompt,
        // history (provider.rs).
        if let (Some(pane), Value::Object(fields)) = (pane.as_object_mut(), Provider::detect(terminal).view_fields()) {
            pane.extend(fields);
        }
        panes.push(pane);
    }
    if spaces.len() > 4096 || tabs.len() > 16_384 {
        return Err(Error::Capacity);
    }
    // Compare with focus already marked: the fresh lists start unfocused, so
    // comparing them bare changed the revision on every refresh and made the
    // phone rebuild its chrome every couple of seconds for nothing.
    let mut next = json!({"pane_id": view["pane_id"], "panes": panes, "workspaces": spaces, "tabs": tabs});
    mark_focus(&mut next);
    if [&view["panes"], &view["workspaces"], &view["tabs"]]
        != [&next["panes"], &next["workspaces"], &next["tabs"]]
    {
        view["panes"] = next["panes"].take();
        view["workspaces"] = next["workspaces"].take();
        view["tabs"] = next["tabs"].take();
        bump(view);
    }
    mark_focus(view);
    Ok(())
}

fn mark_focus(view: &mut Value) {
    let selected = view["pane_id"].as_str().unwrap_or("");
    let pane = view["panes"]
        .as_array()
        .and_then(|p| p.iter().find(|p| p["id"] == selected))
        .cloned();
    let space = pane
        .as_ref()
        .and_then(|p| p["workspace_id"].as_str())
        .unwrap_or("");
    let tab = pane
        .as_ref()
        .and_then(|p| p["tab_id"].as_str())
        .unwrap_or("");
    if let Some(spaces) = view["workspaces"].as_array_mut() {
        for item in spaces {
            item["focused"] = json!(item["id"] == space);
        }
    }
    if let Some(tabs) = view["tabs"].as_array_mut() {
        for item in tabs {
            item["focused"] = json!(item["id"] == tab && item["workspace_id"] == space);
        }
    }
}

/// Tailnet peers from `tailscale status --json`, the bootstrap host first.
/// Only names safe as one SSH argv word survive.
fn discovery_peers(status: &Value) -> Result<Vec<Value>> {
    let mut peers = Vec::new();
    let entries = std::iter::once((&status["Self"], true)).chain(
        status["Peer"]
            .as_object()
            .into_iter()
            .flat_map(|p| p.values())
            .map(|p| (p, false)),
    );
    for (peer, is_self) in entries {
        let dns = peer["DNSName"].as_str().unwrap_or("").trim_end_matches('.');
        let host = if dns.is_empty() {
            peer["TailscaleIPs"][0].as_str().unwrap_or("")
        } else {
            dns
        };
        if host.is_empty()
            || host.starts_with('-')
            || host.len() > 253
            || !host
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || b".:-".contains(&c))
        {
            continue;
        }
        peers.push(json!({"host":host,"name":peer["HostName"].as_str().unwrap_or(host),"online":peer["Online"].as_bool().unwrap_or(is_self),"os":peer["OS"].as_str().unwrap_or(""),"self":is_self,"core":"unverified"}));
        if peers.len() >= 1024 {
            break;
        }
    }
    peers.sort_by_key(|p| {
        let name = p["name"].as_str().unwrap_or("");
        (
            p["online"] != true,
            !matches!(name, "server" | "laptop" | "desktop"),
            name.to_lowercase(),
        )
    });
    Ok(peers)
}

#[cfg(test)]
mod tests;
