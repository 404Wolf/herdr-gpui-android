//! Embedded, strictly pinned SSH transport. The caller owns the Tokio runtime.
//! Dropping a session or bridge cancels its network work without joining a thread.

mod iroh_target;

use iroh::{Endpoint, EndpointAddr, RelayMap, RelayMode, endpoint::presets};
pub use iroh_target::{
    IrohTarget, IrohTargetError, MAX_IROH_ADDRESSES, MAX_IROH_RELAY_LEN, MAX_IROH_TARGET_LEN,
};
use russh::{
    ChannelMsg, MethodKind, client,
    keys::{HashAlg, PrivateKeyWithHashAlg, PublicKeyOrCertificate},
};
use std::{
    collections::VecDeque,
    future::Future,
    io,
    net::{IpAddr, SocketAddr, ToSocketAddrs},
    pin::Pin,
    sync::{Arc, Mutex, OnceLock},
    task::{Context, Poll},
    time::Duration,
};
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::sync::Semaphore;
pub use tokio_util::sync::CancellationToken;
use zeroize::Zeroizing;

pub type Result<T> = std::result::Result<T, Error>;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const CHANNEL_TIMEOUT: Duration = Duration::from_secs(15);
/// How far apart the TCP dials of one connection start (RFC 8305's
/// connection attempt delay): a SYN lost while a tunnel or a new network
/// converges is retransmitted only after a second, and an address that drops
/// SYNs silently would hold its dial until the connect times out.
const TCP_DIAL_SPACING: Duration = Duration::from_millis(250);
/// The most TCP dials one connection makes (see [`dial_order`]).
const TCP_DIALS: usize = 3;
// rustonbsd/iroh-ssh 0.2.12 forwards one bidirectional stream directly to SSH.
// There is no application header or capability exchange before the SSH banner.
const IROH_SSH_ALPN: &[u8] = b"/iroh/ssh";

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("operation cancelled")]
    Cancelled,
    #[error("operation timed out")]
    Timeout,
    #[error("too many host name lookups are still under way; try again shortly")]
    LookupsBusy,
    #[error("this transport is not supported yet")]
    UnsupportedTransport,
    #[error("a SHA256 host-key fingerprint is required before authentication")]
    MissingFingerprint,
    #[error("the server host key does not match the saved fingerprint")]
    HostKeyMismatch,
    #[error("the SSH server rejected authentication")]
    AuthenticationRejected,
    #[error(
        "SSH accepted this credential but requires additional authentication; multi-factor authentication is not supported"
    )]
    AuthenticationIncomplete,
    #[error(
        "the SSH server does not offer {method} authentication at this stage; choose a supported method or check the server authentication policy"
    )]
    AuthenticationMethodUnavailable { method: &'static str },
    #[error("the SSH server rejected the command")]
    CommandRejected,
    #[error("the SSH channel closed before an exit status was received")]
    MissingExitStatus,
    #[error("remote output exceeded its {stream} byte limit ({limit})")]
    OutputLimit { stream: &'static str, limit: usize },
    #[error("invalid transport configuration: {0}")]
    InvalidConfig(&'static str),
    #[error(transparent)]
    IrohTarget(#[from] IrohTargetError),
    #[error("SSH transport failed")]
    Ssh(#[from] russh::Error),
    #[error("SSH private key could not be decoded")]
    PrivateKey(#[from] russh::keys::Error),
    #[error("transport I/O failed")]
    Io(#[from] io::Error),
    #[error("Iroh endpoint could not start")]
    IrohBind(#[from] iroh::endpoint::BindError),
    #[error("Iroh connection failed")]
    IrohConnect(#[from] iroh::endpoint::ConnectError),
    #[error("Iroh stream failed")]
    IrohStream(#[from] iroh::endpoint::ConnectionError),
}

/// A new Ed25519 identity made on this device: the unencrypted OpenSSH private
/// key (for the caller's own encrypted store) and its `ssh-ed25519 AAAA… comment`
/// line for authorized_keys. The seed comes from the OS RNG and is wiped.
pub fn generate_ed25519(comment: &str) -> Result<(Zeroizing<String>, String)> {
    use ring::rand::SecureRandom;
    use russh::keys::ssh_key::{LineEnding, private::Ed25519Keypair};
    let mut seed = Zeroizing::new([0u8; 32]);
    ring::rand::SystemRandom::new()
        .fill(seed.as_mut())
        .map_err(|_| Error::Io(io::Error::other("system random number generator failed")))?;
    let mut key = russh::keys::PrivateKey::from(Ed25519Keypair::from_seed(&seed));
    key.set_comment(comment);
    let private = key
        .to_openssh(LineEnding::LF)
        .map_err(russh::keys::Error::from)?;
    let public = key
        .public_key()
        .to_openssh()
        .map_err(russh::keys::Error::from)?;
    Ok((private, public))
}

#[derive(Clone, Debug)]
pub enum Transport {
    Tcp { host: String, port: u16 },
    Iroh { target: IrohTarget },
}

#[derive(Clone, Debug)]
pub struct Config {
    pub transport: Transport,
    pub username: String,
    pub expected_fingerprint: Option<String>,
}

/// Secrets are never formatted by this type, and its owned buffers zeroize on drop.
pub struct Credentials(CredentialKind);
enum CredentialKind {
    Password(Zeroizing<String>),
    PrivateKey {
        encoded: Zeroizing<String>,
        passphrase: Option<Zeroizing<String>>,
    },
}
impl Credentials {
    pub fn password(password: String) -> Self {
        Self(CredentialKind::Password(Zeroizing::new(password)))
    }
    pub fn private_key(encoded: String, passphrase: Option<String>) -> Self {
        Self(CredentialKind::PrivateKey {
            encoded: Zeroizing::new(encoded),
            passphrase: passphrase.map(Zeroizing::new),
        })
    }
}

#[derive(Clone, Copy, Debug)]
pub struct ExecLimits {
    pub timeout: Duration,
    pub max_stdout_bytes: usize,
    pub max_stderr_bytes: usize,
}
impl Default for ExecLimits {
    fn default() -> Self {
        Self {
            timeout: Duration::from_secs(15),
            max_stdout_bytes: 1024 * 1024,
            max_stderr_bytes: 64 * 1024,
        }
    }
}
#[derive(Debug)]
pub struct ExecOutput {
    pub stdout: Vec<u8>,
    pub stderr: Vec<u8>,
    pub exit_status: u32,
}

struct HostKeyHandler {
    expected: Option<String>,
    observed: Arc<Mutex<Option<String>>>,
}
impl client::Handler for HostKeyHandler {
    type Error = russh::Error;
    async fn check_server_key(
        &mut self,
        key: &PublicKeyOrCertificate,
    ) -> std::result::Result<bool, Self::Error> {
        let fingerprint = key.public_key().fingerprint(HashAlg::Sha256).to_string();
        if let Ok(mut observed) = self.observed.lock() {
            *observed = Some(fingerprint.clone());
        }
        Ok(self.expected.as_deref() == Some(fingerprint.as_str()))
    }
}

/// Cancels the underlying socket even when russh owns a background task.
struct ConnectionGuard(CancellationToken, Option<tokio::task::JoinHandle<()>>);
impl ConnectionGuard {
    async fn shutdown(&mut self) {
        self.0.cancel();
        if let Some(task) = self.1.take() {
            let _ = task.await;
        }
    }
}
impl Drop for ConnectionGuard {
    fn drop(&mut self) {
        self.0.cancel();
        // Detach the Iroh close task so QUIC can drain close packets. Joining or
        // aborting it here would block the UI or strand the remote SSH socket.
    }
}
struct CancelStream<S> {
    stream: S,
    cancelled: Pin<Box<dyn Future<Output = ()> + Send>>,
}
impl<S: AsyncRead + Unpin> AsyncRead for CancelStream<S> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        if self.cancelled.as_mut().poll(cx).is_ready() {
            return Poll::Ready(Ok(()));
        }
        Pin::new(&mut self.stream).poll_read(cx, buf)
    }
}
impl<S: AsyncWrite + Unpin> AsyncWrite for CancelStream<S> {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        bytes: &[u8],
    ) -> Poll<io::Result<usize>> {
        if self.cancelled.as_mut().poll(cx).is_ready() {
            return Poll::Ready(Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "SSH cancelled",
            )));
        }
        Pin::new(&mut self.stream).poll_write(cx, bytes)
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        if self.cancelled.as_mut().poll(cx).is_ready() {
            return Poll::Ready(Ok(()));
        }
        Pin::new(&mut self.stream).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.stream).poll_shutdown(cx)
    }
}

async fn bounded<T>(
    token: &CancellationToken,
    timeout: Duration,
    work: impl Future<Output = Result<T>>,
) -> Result<T> {
    tokio::select! {
        biased;
        _ = token.cancelled() => Err(Error::Cancelled),
        result = tokio::time::timeout(timeout, work) => result.map_err(|_| Error::Timeout)?,
    }
}

enum DialTarget {
    Tcp {
        host: String,
        port: u16,
    },
    Iroh {
        endpoint: Endpoint,
        address: EndpointAddr,
    },
}

// Tuple-based DNS resolution expects bare IPv6, unlike a host:port string.
// Only strip brackets after validating an IPv6 literal; never reinterpret a URL.
fn tcp_host(host: &str) -> Result<&str> {
    if host.contains(['[', ']']) {
        let literal = host
            .strip_prefix('[')
            .and_then(|value| value.strip_suffix(']'))
            .filter(|value| value.parse::<std::net::Ipv6Addr>().is_ok())
            .ok_or(Error::InvalidConfig(
                "brackets require an IPv6 address without a port",
            ))?;
        return Ok(literal);
    }
    Ok(host)
}

fn authentication_result(result: client::AuthResult, attempted: MethodKind) -> Result<()> {
    match result {
        client::AuthResult::Success => Ok(()),
        client::AuthResult::Failure {
            partial_success: true,
            ..
        } => Err(Error::AuthenticationIncomplete),
        client::AuthResult::Failure {
            remaining_methods, ..
        } if !remaining_methods.is_empty() && !remaining_methods.contains(&attempted) => {
            Err(Error::AuthenticationMethodUnavailable {
                method: (&attempted).into(),
            })
        }
        client::AuthResult::Failure { .. } => Err(Error::AuthenticationRejected),
    }
}

async fn dial_target(config: &Config) -> Result<DialTarget> {
    match &config.transport {
        Transport::Tcp { host, port } if !host.trim().is_empty() && *port != 0 => {
            Ok(DialTarget::Tcp {
                host: tcp_host(host)?.to_owned(),
                port: *port,
            })
        }
        Transport::Tcp { .. } => Err(Error::InvalidConfig("host and port are required")),
        Transport::Iroh { target } => {
            // Only the explicit Iroh connection path starts discovery or relay work.
            let endpoint = match target.relay() {
                // The user's relay alone: no N0 relays, address lookup or publishing.
                Some(relay) => {
                    Endpoint::builder(presets::Minimal)
                        .relay_mode(RelayMode::Custom(RelayMap::from(relay.clone())))
                        .bind()
                        .await?
                }
                // A ticket's addresses are dialled alongside N0 discovery and relays.
                None => Endpoint::bind(presets::N0).await?,
            };
            Ok(DialTarget::Iroh {
                endpoint,
                address: target.address(),
            })
        }
    }
}
async fn handshake<Tell>(
    target: impl Future<Output = Result<DialTarget>>,
    token: &CancellationToken,
    expected: Option<String>,
    observed: Arc<Mutex<Option<String>>>,
    following: Following<impl FnMut(Endpoint) -> Tell + Send + 'static>,
) -> Result<(client::Handle<HostKeyHandler>, ConnectionGuard)>
where
    Tell: Future<Output = ()> + Send + 'static,
{
    let owned = token.child_token();
    let mut guard = ConnectionGuard(owned.clone(), None);
    let result = bounded(token, CONNECT_TIMEOUT, async {
        let handle = match target.await? {
            DialTarget::Tcp { host, port } => {
                let stream = dial_tcp(
                    &host,
                    port,
                    host_lookups(),
                    resolve_host,
                    tokio::net::TcpStream::connect,
                )
                .await?;
                stream.set_nodelay(true)?;
                ssh_handshake(stream, owned, expected, observed).await?
            }
            DialTarget::Iroh { endpoint, address } => {
                // From before the QUIC handshake, so a change during it can unstick it.
                let Following { hints, mut tell } = following;
                let told = endpoint.clone();
                tokio::spawn(follow(hints, owned.clone(), move || tell(told.clone())));
                // Fully complete the QUIC handshake; never use replayable 0-RTT.
                let connection = endpoint.connect(address, IROH_SSH_ALPN).await?;
                let lifetime = owned.clone();
                let closing = connection.clone();
                guard.1 = Some(tokio::spawn(async move {
                    // Own both handles through the whole session/bridge lifetime.
                    lifetime.cancelled().await;
                    closing.close(0u32.into(), b"SSH session closed");
                    let _ = tokio::time::timeout(Duration::from_secs(4), endpoint.close()).await;
                }));
                let (send, recv) = connection.open_bi().await?;
                // Writing SSH's banner opens the stream at the peer. Waiting for a
                // server banner first would deadlock the raw-stream receiver.
                ssh_handshake(tokio::io::join(recv, send), owned, expected, observed).await?
            }
        };
        Ok(handle)
    })
    .await;
    match result {
        Ok(handle) => Ok((handle, guard)),
        Err(error) => {
            // Inspection rejects the key deliberately. Finish QUIC closure before
            // returning even when the caller destroys its runtime immediately.
            guard.shutdown().await;
            Err(error)
        }
    }
}

async fn ssh_handshake<S: AsyncRead + AsyncWrite + Unpin + Send + 'static>(
    stream: S,
    owned: CancellationToken,
    expected: Option<String>,
    observed: Arc<Mutex<Option<String>>>,
) -> Result<client::Handle<HostKeyHandler>> {
    let stream = CancelStream {
        stream,
        cancelled: Box::pin(owned.cancelled_owned()),
    };
    let settings = client::Config {
        window_size: 1024 * 1024,
        channel_buffer_size: 64,
        keepalive_interval: Some(Duration::from_secs(10)),
        keepalive_max: 3,
        nodelay: true,
        ..Default::default()
    };
    let handler = HostKeyHandler { expected, observed };
    Ok(client::connect_stream(Arc::new(settings), stream, handler).await?)
}

/// Observes and rejects the server key, without attempting any authentication.
/// The caller must obtain independent approval before persisting the returned key.
/// An Iroh endpoint is told of every hint in `hints` from now until it closes.
pub async fn inspect_host_key(
    config: &Config,
    token: CancellationToken,
    hints: &NetworkHints,
) -> Result<String> {
    inspect_with_target(dial_target(config), token, hints.following()).await
}

async fn inspect_with_target<Tell: Future<Output = ()> + Send + 'static>(
    target: impl Future<Output = Result<DialTarget>>,
    token: CancellationToken,
    following: Following<impl FnMut(Endpoint) -> Tell + Send + 'static>,
) -> Result<String> {
    let observed = Arc::new(Mutex::new(None));
    let result = handshake(target, &token, None, observed.clone(), following).await;
    if token.is_cancelled() {
        return Err(Error::Cancelled);
    }
    if let Some(fingerprint) = observed.lock().ok().and_then(|value| value.clone()) {
        return Ok(fingerprint);
    }
    match result {
        Err(error) => Err(error),
        Ok(_) => Err(Error::HostKeyMismatch),
    }
}

pub struct Session {
    handle: client::Handle<HostKeyHandler>,
    guard: ConnectionGuard,
}

/// Rejects unknown or changed keys before sending credentials. No reconnect/replay.
pub async fn connect(
    config: &Config,
    credentials: Credentials,
    token: CancellationToken,
) -> Result<Session> {
    connect_following(config, credentials, token, &NetworkHints::default()).await
}

/// As [`connect`], with an Iroh endpoint told of every hint in `hints` from
/// now until the session ends, its own dial included.
pub async fn connect_following(
    config: &Config,
    credentials: Credentials,
    token: CancellationToken,
    hints: &NetworkHints,
) -> Result<Session> {
    let following = hints.following();
    connect_with_target(config, credentials, token, dial_target(config), following).await
}

async fn connect_with_target<Tell: Future<Output = ()> + Send + 'static>(
    config: &Config,
    credentials: Credentials,
    token: CancellationToken,
    target: impl Future<Output = Result<DialTarget>>,
    following: Following<impl FnMut(Endpoint) -> Tell + Send + 'static>,
) -> Result<Session> {
    let expected = config
        .expected_fingerprint
        .as_deref()
        .filter(|value| value.starts_with("SHA256:"))
        .ok_or(Error::MissingFingerprint)?;
    if config.username.trim().is_empty() {
        return Err(Error::InvalidConfig("username is required"));
    }
    let observed = Arc::new(Mutex::new(None));
    let result = handshake(
        target,
        &token,
        Some(expected.to_owned()),
        observed.clone(),
        following,
    )
    .await;
    let (mut handle, mut guard) = match result {
        Ok(connection) => connection,
        Err(error) => {
            if observed
                .lock()
                .ok()
                .and_then(|value| value.clone())
                .is_some_and(|actual| actual != expected)
            {
                return Err(Error::HostKeyMismatch);
            }
            return Err(error);
        }
    };
    let authentication = bounded(&guard.0, CONNECT_TIMEOUT, async {
        let attempted = match &credentials.0 {
            CredentialKind::Password(_) => MethodKind::Password,
            CredentialKind::PrivateKey { .. } => MethodKind::PublicKey,
        };
        let result = match credentials.0 {
            CredentialKind::Password(password) => {
                handle
                    .authenticate_password(&config.username, password.as_str())
                    .await?
            }
            CredentialKind::PrivateKey {
                encoded,
                passphrase,
            } => {
                let key = russh::keys::decode_secret_key(
                    &encoded,
                    passphrase.as_ref().map(|secret| secret.as_str()),
                )?;
                // Never fall back to legacy SHA-1 signatures for RSA keys.
                let hash = Some(
                    handle
                        .best_supported_rsa_hash()
                        .await?
                        .flatten()
                        .unwrap_or(HashAlg::Sha256),
                );
                handle
                    .authenticate_publickey(
                        &config.username,
                        PrivateKeyWithHashAlg::new(Arc::new(key), hash),
                    )
                    .await?
            }
        };
        authentication_result(result, attempted)
    })
    .await;
    if let Err(error) = authentication {
        guard.shutdown().await;
        return Err(error);
    }
    Ok(Session { handle, guard })
}

fn append_bounded(
    target: &mut Vec<u8>,
    bytes: &[u8],
    limit: usize,
    stream: &'static str,
) -> Result<()> {
    if bytes.len() > limit.saturating_sub(target.len()) {
        return Err(Error::OutputLimit { stream, limit });
    }
    target.extend_from_slice(bytes);
    Ok(())
}

impl Session {
    /// Close and drain transport resources before destroying the caller's runtime.
    /// Call this on a background thread; ordinary Drop remains nonblocking.
    pub async fn shutdown(mut self) {
        self.guard.shutdown().await;
    }

    pub async fn exec_bounded(&mut self, command: &str, limits: ExecLimits) -> Result<ExecOutput> {
        let result = bounded(&self.guard.0, limits.timeout, async {
            let mut channel = self.handle.channel_open_session().await?;
            channel.exec(true, command.as_bytes()).await?;
            channel.eof().await?;
            let mut stdout = Vec::new();
            let mut stderr = Vec::new();
            let mut status = None;
            while let Some(message) = channel.wait().await {
                match message {
                    ChannelMsg::Data { data } => {
                        append_bounded(&mut stdout, &data, limits.max_stdout_bytes, "stdout")?
                    }
                    ChannelMsg::ExtendedData { data, .. } => {
                        append_bounded(&mut stderr, &data, limits.max_stderr_bytes, "stderr")?
                    }
                    ChannelMsg::ExitStatus { exit_status } => status = Some(exit_status),
                    ChannelMsg::Failure => return Err(Error::CommandRejected),
                    ChannelMsg::Close => break,
                    _ => {}
                }
            }
            Ok(ExecOutput {
                stdout,
                stderr,
                exit_status: status.ok_or(Error::MissingExitStatus)?,
            })
        })
        .await;
        // Failed operations must not leave a remote command running behind the UI.
        if result.is_err() {
            self.guard.0.cancel();
        }
        result
    }

    #[cfg(unix)]
    pub async fn into_bridge(mut self, command: &str) -> Result<Bridge> {
        let prepared = bounded(&self.guard.0, CHANNEL_TIMEOUT, async {
            let mut channel = self.handle.channel_open_session().await?;
            channel.exec(true, command.as_bytes()).await?;
            expect_success(&mut channel).await?;
            let (socket, pump_socket) = std::os::unix::net::UnixStream::pair()?;
            pump_socket.set_nonblocking(true)?;
            let pump_socket = tokio::net::UnixStream::from_std(pump_socket)?;
            Ok((channel, socket, pump_socket))
        })
        .await;
        let (channel, socket, mut pump_socket) = match prepared {
            Ok(prepared) => prepared,
            Err(error) => {
                self.shutdown().await;
                return Err(error);
            }
        };
        let token = self.guard.0.clone();
        let cancel = token.clone();
        let iroh_close = self.guard.1.take();
        let task = tokio::spawn(async move {
            // Session and its socket guard remain owned until the pump finishes.
            let _session = self;
            let mut stream = channel.into_stream();
            tokio::select! {
                biased;
                _ = cancel.cancelled() => {},
                _ = tokio::io::copy_bidirectional(&mut pump_socket, &mut stream) => {},
            }
        });
        Ok(Bridge {
            socket,
            guard: BridgeGuard {
                token,
                task,
                iroh_close,
            },
        })
    }

    /// An interactive login shell on a remote PTY of `columns` × `rows`: the
    /// raw terminal bytes, not Herdr's protocol. The returned socket carries
    /// them both ways; [`ShellSize`] changes the PTY's window size.
    #[cfg(unix)]
    pub async fn into_shell(mut self, term: &str, columns: u32, rows: u32) -> Result<Shell> {
        let prepared = bounded(&self.guard.0, CHANNEL_TIMEOUT, async {
            let mut channel = self.handle.channel_open_session().await?;
            channel
                .request_pty(true, term, columns, rows, 0, 0, &[])
                .await?;
            expect_success(&mut channel).await?;
            channel.request_shell(true).await?;
            expect_success(&mut channel).await?;
            let (socket, pump_socket) = std::os::unix::net::UnixStream::pair()?;
            pump_socket.set_nonblocking(true)?;
            let pump_socket = tokio::net::UnixStream::from_std(pump_socket)?;
            Ok((channel, socket, pump_socket))
        })
        .await;
        let (channel, socket, pump_socket) = match prepared {
            Ok(prepared) => prepared,
            Err(error) => {
                self.shutdown().await;
                return Err(error);
            }
        };
        let (size, mut resized) = tokio::sync::watch::channel((columns, rows));
        let exit = ShellExit::default();
        let ended = exit.clone();
        let token = self.guard.0.clone();
        let cancel = token.clone();
        let iroh_close = self.guard.1.take();
        let task = tokio::spawn(async move {
            use tokio::io::{AsyncReadExt, AsyncWriteExt};
            // Session and its socket guard remain owned until the pump finishes.
            let _session = self;
            let (mut remote, local) = channel.split();
            let (mut from_app, mut to_app) = pump_socket.into_split();
            let mut buffer = vec![0; 32 * 1024];
            let mut resizable = true;
            loop {
                tokio::select! {
                    biased;
                    _ = cancel.cancelled() => break,
                    message = remote.wait() => match message {
                        Some(ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. }) => {
                            if to_app.write_all(&data).await.is_err() {
                                break;
                            }
                        }
                        // The host ended the shell (it exited, or the server closed
                        // its channel): said before the bytes stop, so a reader that
                        // sees the end can tell it from a connection that was lost.
                        Some(ChannelMsg::ExitStatus { .. } | ChannelMsg::ExitSignal { .. }) => {
                            ended.mark();
                        }
                        Some(ChannelMsg::Eof | ChannelMsg::Close) => {
                            ended.mark();
                            break;
                        }
                        None => break,
                        Some(_) => {}
                    },
                    read = from_app.read(&mut buffer) => match read {
                        Ok(0) | Err(_) => break,
                        Ok(read) => {
                            if local.data(&buffer[..read]).await.is_err() {
                                break;
                            }
                        }
                    },
                    changed = resized.changed(), if resizable => {
                        if changed.is_err() {
                            // The size handle is gone; the PTY keeps its last size.
                            resizable = false;
                            continue;
                        }
                        let (columns, rows) = *resized.borrow_and_update();
                        if local.window_change(columns, rows, 0, 0).await.is_err() {
                            break;
                        }
                    }
                }
            }
        });
        Ok(Shell {
            socket,
            size: ShellSize(size),
            exit,
            guard: BridgeGuard {
                token,
                task,
                iroh_close,
            },
        })
    }
}

/// Waits for the server to accept a channel request; refusal is an error.
async fn expect_success(channel: &mut russh::Channel<client::Msg>) -> Result<()> {
    loop {
        match channel.wait().await {
            Some(ChannelMsg::Success) => return Ok(()),
            Some(ChannelMsg::WindowAdjusted { .. }) => {}
            _ => return Err(Error::CommandRejected),
        }
    }
}

#[cfg(unix)]
pub struct Bridge {
    socket: std::os::unix::net::UnixStream,
    guard: BridgeGuard,
}
#[cfg(unix)]
impl Bridge {
    pub fn into_parts(self) -> (std::os::unix::net::UnixStream, BridgeGuard) {
        (self.socket, self.guard)
    }
}

/// A remote shell's PTY bytes, its window size and the guard that ends it.
#[cfg(unix)]
pub struct Shell {
    socket: std::os::unix::net::UnixStream,
    size: ShellSize,
    exit: ShellExit,
    guard: BridgeGuard,
}
#[cfg(unix)]
impl Shell {
    /// Whether the host ended this shell; take it before [`Shell::into_parts`].
    pub fn exit(&self) -> ShellExit {
        self.exit.clone()
    }
    pub fn into_parts(self) -> (std::os::unix::net::UnixStream, ShellSize, BridgeGuard) {
        (self.socket, self.size, self.guard)
    }
}

/// Whether the host ended a shell: it exited or its channel was closed by the
/// server. False while it runs, and when its bytes stopped because the
/// connection was lost or the phone closed it, so a client can say "exited"
/// for the one and offer a new connection for the other.
#[cfg(unix)]
#[derive(Clone, Default)]
pub struct ShellExit(Arc<std::sync::atomic::AtomicBool>);
#[cfg(unix)]
impl ShellExit {
    fn mark(&self) {
        self.0.store(true, std::sync::atomic::Ordering::Release);
    }
    pub fn exited(&self) -> bool {
        self.0.load(std::sync::atomic::Ordering::Acquire)
    }
}

/// Changes a remote shell's window size. Only the newest pending size is sent.
#[cfg(unix)]
#[derive(Clone)]
pub struct ShellSize(tokio::sync::watch::Sender<(u32, u32)>);
#[cfg(unix)]
impl ShellSize {
    pub fn resize(&self, columns: u32, rows: u32) {
        // No receiver means the shell already ended; there is nothing to resize.
        let _ = self.0.send((columns, rows));
    }
}
#[cfg(unix)]
pub struct BridgeGuard {
    token: CancellationToken,
    task: tokio::task::JoinHandle<()>,
    iroh_close: Option<tokio::task::JoinHandle<()>>,
}
#[cfg(unix)]
impl BridgeGuard {
    /// Stop the byte pump and finish bounded QUIC shutdown before its runtime ends.
    pub async fn shutdown(mut self) {
        self.token.cancel();
        self.task.abort();
        let _ = (&mut self.task).await;
        if let Some(task) = self.iroh_close.take() {
            let _ = task.await;
        }
    }
}
#[cfg(unix)]
impl Drop for BridgeGuard {
    fn drop(&mut self) {
        self.token.cancel();
        self.task.abort();
    }
}

/// Hints that the device's network changed, from whoever hears of it (on
/// Android only Java does: netwatch's monitor sees nothing there), for every
/// Iroh endpoint to look for a new path. Clones share one source. Hints sent
/// while an endpoint is still taking the last collapse into one more.
#[derive(Clone)]
pub struct NetworkHints(Arc<tokio::sync::watch::Sender<u64>>);
impl Default for NetworkHints {
    fn default() -> Self {
        Self(Arc::new(tokio::sync::watch::channel(0).0))
    }
}
impl NetworkHints {
    /// The network changed: every endpoint following these hints is told.
    pub fn changed(&self) {
        self.0.send_modify(|count| *count = count.wrapping_add(1));
    }
    /// Hints from now on.
    fn subscribe(&self) -> tokio::sync::watch::Receiver<u64> {
        self.0.subscribe()
    }
    /// Hints from now on, each one told to the endpoint.
    fn following(&self) -> Following<fn(Endpoint) -> NetworkChange> {
        Following {
            hints: self.subscribe(),
            tell: network_change,
        }
    }
}

/// A connection's network hints, and what its Iroh endpoint is told on each.
struct Following<F> {
    hints: tokio::sync::watch::Receiver<u64>,
    tell: F,
}

type NetworkChange = Pin<Box<dyn Future<Output = ()> + Send>>;

/// The endpoint checks its network again: a path that went away is left, a new one taken.
fn network_change(endpoint: Endpoint) -> NetworkChange {
    Box::pin(async move { endpoint.network_change().await })
}

/// Runs `tell` once for each hint since `hints` was subscribed, one at a
/// time, until `stop`, which also ends a `tell` under way: a hint that came
/// before this began is told at once, and hints during a `tell` are told once
/// after it.
async fn follow<F, Fut>(
    mut hints: tokio::sync::watch::Receiver<u64>,
    stop: CancellationToken,
    mut tell: F,
) where
    F: FnMut() -> Fut,
    Fut: Future<Output = ()>,
{
    loop {
        tokio::select! {
            biased;
            _ = stop.cancelled() => return,
            changed = hints.changed() => {
                if changed.is_err() {
                    return;
                }
            }
        }
        tokio::select! {
            biased;
            _ = stop.cancelled() => return,
            () = tell() => {}
        }
    }
}

/// Host name lookups under way at most, across the process. A lookup keeps
/// its thread until `getaddrinfo` returns, whatever became of its dial, so
/// dials given up on and retried must not pile threads up behind a resolver
/// that hangs.
const HOST_LOOKUPS: usize = 2;
/// How long a dial waits for a lookup slot: lookups that answer free theirs
/// in moments; slots still taken by then are held by lookups that hang.
const LOOKUP_SLOT_WAIT: Duration = Duration::from_secs(5);

fn host_lookups() -> &'static Arc<Semaphore> {
    static LOOKUPS: OnceLock<Arc<Semaphore>> = OnceLock::new();
    LOOKUPS.get_or_init(|| Arc::new(Semaphore::new(HOST_LOOKUPS)))
}

/// The system resolver. Blocks.
fn resolve_host(host: &str, port: u16) -> io::Result<Vec<SocketAddr>> {
    (host, port).to_socket_addrs().map(Iterator::collect)
}

/// One TCP dial: `host` resolved once by `resolve`, on a thread of its own and
/// within `lookups` (an address is not looked up at all), then `connect` raced
/// across its addresses (see [`dial_order`] and [`race`]). With every lookup
/// slot still taken after [`LOOKUP_SLOT_WAIT`], [`Error::LookupsBusy`]: the
/// caller retries later.
async fn dial_tcp<R, T, F, Fut>(
    host: &str,
    port: u16,
    lookups: &Arc<Semaphore>,
    resolve: R,
    connect: F,
) -> Result<T>
where
    R: FnOnce(&str, u16) -> io::Result<Vec<SocketAddr>> + Send + 'static,
    F: FnMut(SocketAddr) -> Fut,
    Fut: Future<Output = io::Result<T>>,
{
    let addresses = match host.parse::<IpAddr>() {
        Ok(ip) => vec![SocketAddr::new(ip, port)],
        Err(_) => {
            let slot = tokio::time::timeout(LOOKUP_SLOT_WAIT, Arc::clone(lookups).acquire_owned())
                .await
                .map_err(|_| Error::LookupsBusy)?
                .map_err(|_| Error::LookupsBusy)?;
            let host = host.to_owned();
            detached(move || {
                let addresses = resolve(&host, port);
                // Held until the lookup returned, not until the dial ended.
                drop(slot);
                addresses
            })
            .await?
        }
    };
    Ok(race(dial_order(&addresses, TCP_DIALS), TCP_DIAL_SPACING, connect).await?)
}

/// Runs blocking `work` on a thread of its own, which nothing waits for once
/// this is dropped. For a lookup: `getaddrinfo` cannot be cancelled, and the
/// runtime's blocking pool is joined when the runtime is dropped, so a lookup
/// there would hold a connect past its deadline, and its caller with it.
async fn detached<T: Send + 'static>(
    work: impl FnOnce() -> io::Result<T> + Send + 'static,
) -> io::Result<T> {
    let (done, result) = tokio::sync::oneshot::channel();
    std::thread::Builder::new()
        .name("herdr-resolve".into())
        .spawn(move || {
            // The dial may have ended meanwhile: then nobody wants the answer.
            let _ = done.send(work());
        })?;
    result
        .await
        .unwrap_or_else(|_| Err(io::ErrorKind::Interrupted.into()))
}

/// The addresses `count` dials go to, in order: the resolver's first, then
/// the first of the other family, alternating while both last (RFC 8305), then
/// the rest; round again from the start while dials remain, so a single
/// address is dialed again (its first SYN may have been lost).
fn dial_order(addresses: &[SocketAddr], count: usize) -> Vec<SocketAddr> {
    let Some(first) = addresses.first() else {
        return Vec::new();
    };
    let (mut same, mut other): (VecDeque<SocketAddr>, VecDeque<SocketAddr>) = addresses
        .iter()
        .copied()
        .partition(|address| address.is_ipv6() == first.is_ipv6());
    let mut interleaved = Vec::with_capacity(addresses.len());
    while let Some(address) = same.pop_front() {
        interleaved.push(address);
        if let Some(address) = other.pop_front() {
            interleaved.push(address);
        }
    }
    interleaved.extend(other);
    interleaved.iter().copied().cycle().take(count).collect()
}

/// Starts `connect` on each of `targets` in turn, `spacing` apart, and returns
/// the first to succeed. A failure starts the next at once; when all have
/// failed, the last error. The dials are polled here rather than spawned, so
/// the others are dropped (their sockets closed) before this returns, and all
/// of them when this is dropped (a cancelled or timed-out connect).
async fn race<A, T, F, Fut>(
    targets: impl IntoIterator<Item = A>,
    spacing: Duration,
    mut connect: F,
) -> io::Result<T>
where
    F: FnMut(A) -> Fut,
    Fut: Future<Output = io::Result<T>>,
{
    let mut targets = targets.into_iter().peekable();
    let mut running: Vec<Pin<Box<Fut>>> = Vec::new();
    let mut last = None;
    let mut next_at = tokio::time::Instant::now();
    loop {
        let more = targets.peek().is_some();
        if running.is_empty() && !more {
            return Err(last.unwrap_or_else(|| io::ErrorKind::AddrNotAvailable.into()));
        }
        let due = more && (running.is_empty() || tokio::time::Instant::now() >= next_at);
        if due {
            if let Some(target) = targets.next() {
                running.push(Box::pin(connect(target)));
                next_at = tokio::time::Instant::now() + spacing;
            }
            continue;
        }
        tokio::select! {
            biased;
            settled = first_settled(&mut running) => match settled {
                Ok(value) => return Ok(value),
                Err(error) => {
                    last = Some(error);
                    next_at = tokio::time::Instant::now();
                }
            },
            () = tokio::time::sleep_until(next_at), if more => {}
        }
    }
}

/// The first of `running` to finish, taken out of it.
fn first_settled<Fut: Future>(
    running: &mut Vec<Pin<Box<Fut>>>,
) -> impl Future<Output = Fut::Output> + '_ {
    std::future::poll_fn(move |context| {
        let settled = running.iter_mut().enumerate().find_map(|(index, dial)| {
            match dial.as_mut().poll(context) {
                Poll::Ready(output) => Some((index, output)),
                Poll::Pending => None,
            }
        });
        match settled {
            Some((index, output)) => {
                running.swap_remove(index);
                Poll::Ready(output)
            }
            None => Poll::Pending,
        }
    })
}

#[cfg(test)]
mod tests;
