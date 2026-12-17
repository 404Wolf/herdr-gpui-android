#![allow(clippy::unwrap_used, clippy::expect_used)]

use super::*;
use russh::{Channel, ChannelId, server};
use std::sync::atomic::{AtomicUsize, Ordering};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

/// RFC 8032 test vector 1's public key: a valid Iroh endpoint ID.
const ENDPOINT: &str = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a";

#[derive(Clone, Copy)]
enum TestAuth {
    Normal,
    PublicKeyOnly,
    KeyboardInteractiveOnly,
}

struct Fixture {
    config: Config,
    password_attempts: Arc<AtomicUsize>,
    publickey_attempts: Arc<AtomicUsize>,
    disconnected: Arc<tokio::sync::Notify>,
    stop: CancellationToken,
    task: tokio::task::JoinHandle<()>,
}
impl Fixture {
    async fn new() -> Self {
        Self::with_options("127.0.0.1", TestAuth::Normal).await
    }
    async fn with_options(address: &str, auth: TestAuth) -> Self {
        let key =
            russh::keys::PrivateKey::random(&mut rand::rng(), russh::keys::Algorithm::Ed25519)
                .unwrap();
        let fingerprint = key.public_key().fingerprint(HashAlg::Sha256).to_string();
        let server_config = Arc::new(server::Config {
            keys: vec![key],
            auth_rejection_time: Duration::ZERO,
            auth_rejection_time_initial: Some(Duration::ZERO),
            inactivity_timeout: Some(Duration::from_secs(10)),
            ..Default::default()
        });
        let listener = tokio::net::TcpListener::bind((address, 0)).await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let password_attempts = Arc::new(AtomicUsize::new(0));
        let publickey_attempts = Arc::new(AtomicUsize::new(0));
        let disconnected = Arc::new(tokio::sync::Notify::new());
        let stop = CancellationToken::new();
        let task_stop = stop.clone();
        let attempts = password_attempts.clone();
        let key_attempts = publickey_attempts.clone();
        let ended = disconnected.clone();
        let task = tokio::spawn(async move {
            let mut sessions = tokio::task::JoinSet::new();
            loop {
                tokio::select! {
                    biased;
                    _ = task_stop.cancelled() => break,
                    connection = listener.accept() => {
                        let Ok((stream, _)) = connection else { break };
                        let handler = TestServer { password_attempts: attempts.clone(), publickey_attempts: key_attempts.clone(), disconnected: ended.clone(), echo: false, pty: None, auth };
                        let server_config = server_config.clone();
                        let connection_stop = task_stop.clone();
                        sessions.spawn(async move {
                            if let Ok(running) = server::run_stream(server_config, stream, handler).await {
                                let handle = running.handle();
                                tokio::select! {
                                    _ = connection_stop.cancelled() => { let _ = handle.disconnect(russh::Disconnect::ByApplication, "fixture finished".into(), "".into()).await; },
                                    _ = running => {},
                                }
                            }
                        });
                    }
                }
            }
            while sessions.join_next().await.is_some() {}
        });
        Self {
            config: Config {
                transport: Transport::Tcp {
                    host: address.into(),
                    port,
                },
                username: "fixture".into(),
                expected_fingerprint: Some(fingerprint),
            },
            password_attempts,
            publickey_attempts,
            disconnected,
            stop,
            task,
        }
    }
    async fn session(&self) -> Session {
        connect(
            &self.config,
            Credentials::password("public-test-password".into()),
            CancellationToken::new(),
        )
        .await
        .unwrap()
    }
    async fn finish(self) {
        self.stop.cancel();
        tokio::time::timeout(Duration::from_secs(2), self.task)
            .await
            .unwrap()
            .unwrap();
    }
}
struct TestServer {
    auth: TestAuth,
    password_attempts: Arc<AtomicUsize>,
    publickey_attempts: Arc<AtomicUsize>,
    disconnected: Arc<tokio::sync::Notify>,
    echo: bool,
    /// The terminal type and size of the last PTY request.
    pty: Option<(String, u32, u32)>,
}
impl Drop for TestServer {
    fn drop(&mut self) {
        self.disconnected.notify_one();
    }
}
impl server::Handler for TestServer {
    type Error = russh::Error;
    async fn auth_password(
        &mut self,
        user: &str,
        password: &str,
    ) -> std::result::Result<server::Auth, Self::Error> {
        self.password_attempts.fetch_add(1, Ordering::SeqCst);
        match self.auth {
            TestAuth::PublicKeyOnly => {
                return Ok(server::Auth::Reject {
                    proceed_with_methods: Some([MethodKind::PublicKey].as_slice().into()),
                    partial_success: false,
                });
            }
            TestAuth::KeyboardInteractiveOnly => {
                return Ok(server::Auth::Reject {
                    proceed_with_methods: Some([MethodKind::KeyboardInteractive].as_slice().into()),
                    partial_success: false,
                });
            }
            TestAuth::Normal => {}
        }
        Ok(if user == "fixture" && password == "public-test-password" {
            server::Auth::Accept
        } else {
            // Keep password available after a wrong password, as OpenSSH does.
            server::Auth::Reject {
                proceed_with_methods: Some(
                    [MethodKind::Password, MethodKind::PublicKey]
                        .as_slice()
                        .into(),
                ),
                partial_success: false,
            }
        })
    }
    async fn auth_publickey(
        &mut self,
        user: &str,
        _key: &russh::keys::PublicKey,
    ) -> std::result::Result<server::Auth, Self::Error> {
        self.publickey_attempts.fetch_add(1, Ordering::SeqCst);
        Ok(if user == "fixture" {
            server::Auth::Accept
        } else {
            server::Auth::reject()
        })
    }
    async fn channel_open_session(
        &mut self,
        _channel: Channel<server::Msg>,
        reply: server::ChannelOpenHandle,
        _session: &mut server::Session,
    ) -> std::result::Result<(), Self::Error> {
        reply.accept().await;
        Ok(())
    }
    async fn exec_request(
        &mut self,
        channel: ChannelId,
        command: &[u8],
        session: &mut server::Session,
    ) -> std::result::Result<(), Self::Error> {
        if command == b"reject" {
            session.channel_failure(channel)?;
            return Ok(());
        }
        session.channel_success(channel)?;
        match command {
            b"echo" => {
                self.echo = true;
                session.extended_data(channel, 1, b"not protocol data".as_slice())?;
            }
            b"hang" => {}
            b"overflow" => {
                session.data(channel, vec![b'x'; 1024])?;
            }
            b"stderr-overflow" => {
                session.extended_data(channel, 1, vec![b'x'; 1024])?;
            }
            b"no-status" => {
                session.eof(channel)?;
                session.close(channel)?;
            }
            _ => {
                session.data(channel, b"hello".as_slice())?;
                session.extended_data(channel, 1, b"warning".as_slice())?;
                session.exit_status_request(channel, 7)?;
                session.eof(channel)?;
                session.close(channel)?;
            }
        }
        Ok(())
    }
    async fn data(
        &mut self,
        channel: ChannelId,
        data: &[u8],
        session: &mut server::Session,
    ) -> std::result::Result<(), Self::Error> {
        if self.echo && self.pty.is_some() && data == b"exit\r" {
            // The login shell's own exit: its status, then the channel ends.
            session.exit_status_request(channel, 0)?;
            session.eof(channel)?;
            session.close(channel)?;
            return Ok(());
        }
        if self.echo {
            session.data(channel, data.to_vec())?;
        }
        Ok(())
    }
    #[allow(clippy::too_many_arguments)]
    async fn pty_request(
        &mut self,
        channel: ChannelId,
        term: &str,
        columns: u32,
        rows: u32,
        _pix_width: u32,
        _pix_height: u32,
        _modes: &[(russh::Pty, u32)],
        session: &mut server::Session,
    ) -> std::result::Result<(), Self::Error> {
        self.pty = Some((term.into(), columns, rows));
        session.channel_success(channel)?;
        Ok(())
    }
    async fn shell_request(
        &mut self,
        channel: ChannelId,
        session: &mut server::Session,
    ) -> std::result::Result<(), Self::Error> {
        let Some((term, columns, rows)) = self.pty.clone() else {
            session.channel_failure(channel)?;
            return Ok(());
        };
        session.channel_success(channel)?;
        self.echo = true;
        session.data(
            channel,
            format!("shell on {term} {columns}x{rows}\r\n$ ").into_bytes(),
        )?;
        Ok(())
    }
    async fn window_change_request(
        &mut self,
        channel: ChannelId,
        columns: u32,
        rows: u32,
        _pix_width: u32,
        _pix_height: u32,
        session: &mut server::Session,
    ) -> std::result::Result<(), Self::Error> {
        session.data(
            channel,
            format!("resized {columns}x{rows}\r\n").into_bytes(),
        )?;
        Ok(())
    }
}

#[tokio::test]
async fn inspection_never_authenticates() {
    let fixture = Fixture::new().await;
    let fingerprint = inspect_host_key(
        &fixture.config,
        CancellationToken::new(),
        &NetworkHints::default(),
    )
    .await
    .unwrap();
    assert_eq!(Some(fingerprint), fixture.config.expected_fingerprint);
    assert_eq!(fixture.password_attempts.load(Ordering::SeqCst), 0);
    fixture.finish().await;
}

#[tokio::test]
async fn changed_key_is_rejected_before_authentication() {
    let fixture = Fixture::new().await;
    let mut config = fixture.config.clone();
    config.expected_fingerprint = Some("SHA256:wrong-key".into());
    let result = connect(
        &config,
        Credentials::password("public-test-password".into()),
        CancellationToken::new(),
    )
    .await;
    assert!(matches!(result, Err(Error::HostKeyMismatch)));
    assert_eq!(fixture.password_attempts.load(Ordering::SeqCst), 0);
    fixture.finish().await;
}

#[tokio::test]
async fn missing_pin_is_rejected_before_network_or_authentication() {
    let config = Config {
        transport: Transport::Tcp {
            host: "127.0.0.1".into(),
            port: 1,
        },
        username: "fixture".into(),
        expected_fingerprint: None,
    };
    let result = connect(
        &config,
        Credentials::password("public-test-password".into()),
        CancellationToken::new(),
    )
    .await;
    assert!(matches!(result, Err(Error::MissingFingerprint)));
}

#[tokio::test]
async fn bounded_exec_preserves_streams_and_status() {
    let fixture = Fixture::new().await;
    let mut session = fixture.session().await;
    let output = session
        .exec_bounded("output", ExecLimits::default())
        .await
        .unwrap();
    assert_eq!(output.stdout, b"hello");
    assert_eq!(output.stderr, b"warning");
    assert_eq!(output.exit_status, 7);
    drop(session);
    fixture.finish().await;
}

#[tokio::test]
async fn oversized_streams_cancel_session() {
    for (command, stream) in [("overflow", "stdout"), ("stderr-overflow", "stderr")] {
        let fixture = Fixture::new().await;
        let mut session = fixture.session().await;
        let result = session
            .exec_bounded(
                command,
                ExecLimits {
                    max_stdout_bytes: 16,
                    max_stderr_bytes: 16,
                    ..Default::default()
                },
            )
            .await;
        assert!(
            matches!(result, Err(Error::OutputLimit { stream: actual, limit: 16 }) if actual == stream)
        );
        assert!(session.guard.0.is_cancelled());
        drop(session);
        fixture.finish().await;
    }
}

#[tokio::test]
async fn exec_timeout_closes_owned_transport() {
    let fixture = Fixture::new().await;
    let mut session = fixture.session().await;
    let result = session
        .exec_bounded(
            "hang",
            ExecLimits {
                timeout: Duration::from_millis(50),
                ..Default::default()
            },
        )
        .await;
    assert!(matches!(result, Err(Error::Timeout)));
    tokio::time::timeout(Duration::from_secs(2), fixture.disconnected.notified())
        .await
        .unwrap();
    fixture.finish().await;
}

#[tokio::test]
async fn cancel_is_observed_without_replaying_commands() {
    let fixture = Fixture::new().await;
    let token = CancellationToken::new();
    let mut session = connect(
        &fixture.config,
        Credentials::password("public-test-password".into()),
        token.clone(),
    )
    .await
    .unwrap();
    token.cancel();
    assert!(matches!(
        session.exec_bounded("output", ExecLimits::default()).await,
        Err(Error::Cancelled)
    ));
    fixture.finish().await;
}

#[tokio::test]
async fn rejected_command_and_missing_status_are_errors() {
    for (command, rejected) in [("reject", true), ("no-status", false)] {
        let fixture = Fixture::new().await;
        let mut session = fixture.session().await;
        let result = session.exec_bounded(command, ExecLimits::default()).await;
        if rejected {
            assert!(matches!(result, Err(Error::CommandRejected)));
        } else {
            assert!(matches!(result, Err(Error::MissingExitStatus)));
        }
        fixture.finish().await;
    }
}

#[cfg(unix)]
#[tokio::test]
async fn bridge_forwards_binary_bytes_and_guard_drop_disconnects() {
    let fixture = Fixture::new().await;
    let bridge = fixture.session().await.into_bridge("echo").await.unwrap();
    let (socket, guard) = bridge.into_parts();
    socket.set_nonblocking(true).unwrap();
    let mut socket = tokio::net::UnixStream::from_std(socket).unwrap();
    let payload = [0, 255, 1, 13, 10, 0, 127];
    socket.write_all(&payload).await.unwrap();
    let mut output = [0; 7];
    tokio::time::timeout(Duration::from_secs(2), socket.read_exact(&mut output))
        .await
        .unwrap()
        .unwrap();
    assert_eq!(output, payload);
    drop(guard);
    let mut remaining = Vec::new();
    tokio::time::timeout(Duration::from_secs(2), socket.read_to_end(&mut remaining))
        .await
        .unwrap()
        .unwrap();
    assert!(remaining.is_empty());
    tokio::time::timeout(Duration::from_secs(2), fixture.disconnected.notified())
        .await
        .unwrap();
    fixture.finish().await;
}

#[cfg(unix)]
#[tokio::test]
async fn shell_runs_on_a_pty_forwards_bytes_and_window_changes() {
    let fixture = Fixture::new().await;
    let shell = fixture
        .session()
        .await
        .into_shell("xterm-256color", 80, 24)
        .await
        .unwrap();
    let (socket, size, guard) = shell.into_parts();
    socket.set_nonblocking(true).unwrap();
    let mut socket = tokio::net::UnixStream::from_std(socket).unwrap();
    async fn expect(socket: &mut tokio::net::UnixStream, text: &str) {
        let mut received = vec![0; text.len()];
        tokio::time::timeout(Duration::from_secs(2), socket.read_exact(&mut received))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(String::from_utf8_lossy(&received), text);
    }
    // The shell started only after the PTY it was given.
    expect(&mut socket, "shell on xterm-256color 80x24\r\n$ ").await;
    socket.write_all(b"ls\r").await.unwrap();
    expect(&mut socket, "ls\r").await;
    size.resize(100, 30);
    expect(&mut socket, "resized 100x30\r\n").await;
    drop(guard);
    let mut remaining = Vec::new();
    tokio::time::timeout(Duration::from_secs(2), socket.read_to_end(&mut remaining))
        .await
        .unwrap()
        .unwrap();
    assert!(remaining.is_empty());
    tokio::time::timeout(Duration::from_secs(2), fixture.disconnected.notified())
        .await
        .unwrap();
    fixture.finish().await;
}

#[cfg(unix)]
async fn read_to_end(socket: std::os::unix::net::UnixStream) -> Vec<u8> {
    socket.set_nonblocking(true).unwrap();
    let mut socket = tokio::net::UnixStream::from_std(socket).unwrap();
    let mut seen = Vec::new();
    tokio::time::timeout(Duration::from_secs(5), socket.read_to_end(&mut seen))
        .await
        .unwrap()
        .unwrap();
    seen
}

#[cfg(unix)]
#[tokio::test]
async fn a_shell_the_host_ended_says_it_exited() {
    let fixture = Fixture::new().await;
    let shell = fixture
        .session()
        .await
        .into_shell("xterm-256color", 80, 24)
        .await
        .unwrap();
    let exit = shell.exit();
    let (socket, _size, guard) = shell.into_parts();
    assert!(!exit.exited(), "a running shell has not exited");
    std::io::Write::write_all(&mut socket.try_clone().unwrap(), b"exit\r").unwrap();
    let seen = read_to_end(socket).await;
    assert!(String::from_utf8_lossy(&seen).starts_with("shell on"));
    // Its bytes ended because the host ended it: never a lost connection.
    assert!(exit.exited());
    guard.shutdown().await;
    fixture.finish().await;
}

#[cfg(unix)]
#[tokio::test]
async fn a_shell_whose_connection_dropped_never_says_it_exited() {
    let fixture = Fixture::new().await;
    let shell = fixture
        .session()
        .await
        .into_shell("xterm-256color", 80, 24)
        .await
        .unwrap();
    let exit = shell.exit();
    let (socket, _size, guard) = shell.into_parts();
    // The server goes away under the shell (no exit status, no channel close).
    fixture.stop.cancel();
    read_to_end(socket).await;
    assert!(
        !exit.exited(),
        "a dropped connection is not the shell's exit"
    );
    guard.shutdown().await;
    fixture.finish().await;
}

#[cfg(unix)]
#[tokio::test]
async fn shell_without_a_pty_is_refused_and_closes_the_session() {
    let fixture = Fixture::new().await;
    let session = fixture.session().await;
    // A bare shell request (no PTY) is what this server refuses.
    let refused = bounded(&session.guard.0, CHANNEL_TIMEOUT, async {
        let mut channel = session.handle.channel_open_session().await?;
        channel.request_shell(true).await?;
        expect_success(&mut channel).await
    })
    .await;
    assert!(matches!(refused, Err(Error::CommandRejected)));
    session.shutdown().await;
    fixture.finish().await;
}

#[test]
fn output_limit_never_partially_appends_or_overflows() {
    let mut target = vec![1, 2];
    assert!(matches!(
        append_bounded(&mut target, &[3, 4], 3, "stdout"),
        Err(Error::OutputLimit { .. })
    ));
    assert_eq!(target, [1, 2]);
    assert!(append_bounded(&mut target, &[3], usize::MAX, "stdout").is_ok());
    assert!(matches!(
        append_bounded(&mut target, &[], 0, "stdout"),
        Ok(())
    ));
}

#[tokio::test]
async fn private_key_authentication_uses_in_memory_key() {
    let fixture = Fixture::new().await;
    let key =
        russh::keys::PrivateKey::random(&mut rand::rng(), russh::keys::Algorithm::Ed25519).unwrap();
    let encoded = key
        .to_openssh(russh::keys::ssh_key::LineEnding::LF)
        .unwrap()
        .to_string();
    let mut session = connect(
        &fixture.config,
        Credentials::private_key(encoded, None),
        CancellationToken::new(),
    )
    .await
    .unwrap();
    let output = session
        .exec_bounded("output", ExecLimits::default())
        .await
        .unwrap();
    assert_eq!(output.stdout, b"hello");
    assert_eq!(fixture.password_attempts.load(Ordering::SeqCst), 0);
    drop(session);
    fixture.finish().await;
}

#[tokio::test]
async fn wrong_password_is_typed_and_does_not_start_a_session() {
    let fixture = Fixture::new().await;
    let result = connect(
        &fixture.config,
        Credentials::password("wrong-public-test-password".into()),
        CancellationToken::new(),
    )
    .await;
    assert!(matches!(result, Err(Error::AuthenticationRejected)));
    assert_eq!(fixture.password_attempts.load(Ordering::SeqCst), 1);
    fixture.finish().await;
}

mod iroh_target;
mod iroh_transport;

#[test]
fn tcp_ipv6_brackets_are_normalized_without_reinterpreting_other_addresses() {
    for (input, expected) in [
        ("[::1]", "::1"),
        ("[2001:db8::1]", "2001:db8::1"),
        ("::1", "::1"),
        ("localhost", "localhost"),
        ("127.0.0.1", "127.0.0.1"),
    ] {
        assert_eq!(tcp_host(input).unwrap(), expected);
    }
    for bad in [
        "[localhost]",
        "[127.0.0.1]",
        "[::1]:22",
        "[::1",
        "::1]",
        "https://[::1]",
    ] {
        assert!(matches!(tcp_host(bad), Err(Error::InvalidConfig(_))));
    }
}

#[tokio::test]
async fn bracketed_ipv6_supports_pinned_ssh_inspection_and_exec() {
    let mut fixture = Fixture::with_options("::1", TestAuth::Normal).await;
    if let Transport::Tcp { host, .. } = &mut fixture.config.transport {
        *host = "[::1]".into();
    }
    assert_eq!(
        inspect_host_key(
            &fixture.config,
            CancellationToken::new(),
            &NetworkHints::default(),
        )
        .await
        .unwrap(),
        fixture.config.expected_fingerprint.clone().unwrap()
    );
    assert_eq!(fixture.password_attempts.load(Ordering::SeqCst), 0);
    let mut session = fixture.session().await;
    assert_eq!(
        session
            .exec_bounded("output", ExecLimits::default())
            .await
            .unwrap()
            .stdout,
        b"hello"
    );
    session.shutdown().await;
    fixture.finish().await;
}

#[tokio::test]
async fn tcp_auth_policy_failure_never_retries_or_falls_back() {
    for mode in [TestAuth::PublicKeyOnly, TestAuth::KeyboardInteractiveOnly] {
        let fixture = Fixture::with_options("127.0.0.1", mode).await;
        let result = connect(
            &fixture.config,
            Credentials::password("public-test-password".into()),
            CancellationToken::new(),
        )
        .await;
        match mode {
            TestAuth::PublicKeyOnly => assert!(matches!(
                result,
                Err(Error::AuthenticationMethodUnavailable { method: "password" })
            )),
            TestAuth::KeyboardInteractiveOnly => {
                assert!(matches!(
                    result,
                    Err(Error::AuthenticationMethodUnavailable { method: "password" })
                ))
            }
            _ => unreachable!(),
        }
        assert_eq!(fixture.password_attempts.load(Ordering::SeqCst), 1);
        assert_eq!(fixture.publickey_attempts.load(Ordering::SeqCst), 0);
        fixture.finish().await;
    }
}

#[test]
fn auth_failure_classification_preserves_partial_success_and_unknown_policy() {
    for attempted in [MethodKind::Password, MethodKind::PublicKey] {
        assert!(authentication_result(client::AuthResult::Success, attempted).is_ok());
        for methods in [russh::MethodSet::empty(), [attempted].as_slice().into()] {
            assert!(matches!(
                authentication_result(
                    client::AuthResult::Failure {
                        remaining_methods: methods,
                        partial_success: false,
                    },
                    attempted
                ),
                Err(Error::AuthenticationRejected)
            ));
        }
        let error = authentication_result(
            client::AuthResult::Failure {
                remaining_methods: [attempted].as_slice().into(),
                partial_success: true,
            },
            attempted,
        )
        .unwrap_err();
        assert!(matches!(error, Error::AuthenticationIncomplete));
        assert!(error.to_string().contains("additional authentication"));
    }
}

#[test]
fn unavailable_public_key_method_is_reported_without_server_text() {
    let error = authentication_result(
        client::AuthResult::Failure {
            remaining_methods: [MethodKind::KeyboardInteractive].as_slice().into(),
            partial_success: false,
        },
        MethodKind::PublicKey,
    )
    .unwrap_err();
    assert!(matches!(
        error,
        Error::AuthenticationMethodUnavailable {
            method: "publickey"
        }
    ));
    assert!(
        error
            .to_string()
            .contains("publickey authentication at this stage")
    );
}

#[test]
fn generated_identity_is_an_openssh_ed25519_key_matching_its_public_line() {
    let (private, public) = generate_ed25519("phone").expect("generate");
    let key = russh::keys::decode_secret_key(&private, None).expect("decode");
    assert_eq!(key.public_key().to_openssh().expect("encode"), public);
    assert!(public.starts_with("ssh-ed25519 AAAA") && public.ends_with(" phone"));
    let (other, _) = generate_ed25519("phone").expect("generate");
    assert_ne!(*private, *other, "every key gets a fresh seed");
}

fn v4(last: u8) -> SocketAddr {
    SocketAddr::from(([192, 0, 2, last], 22))
}
fn v6(last: u16) -> SocketAddr {
    SocketAddr::from(([0x2001, 0xdb8, 0, 0, 0, 0, 0, last], 22))
}

#[test]
fn dials_alternate_families_from_the_resolvers_first_and_stay_within_their_budget() {
    assert_eq!(
        dial_order(&[v6(1), v6(2), v4(1), v4(2)], 4),
        [v6(1), v4(1), v6(2), v4(2)]
    );
    assert_eq!(dial_order(&[v4(1), v4(2), v6(1)], 3), [v4(1), v6(1), v4(2)]);
    assert_eq!(dial_order(&[v4(1), v6(1), v4(2), v6(2)], 2), [v4(1), v6(1)]);
    // One address: dialed again, as a lost first SYN would want.
    assert_eq!(dial_order(&[v4(1)], 3), [v4(1); 3]);
    assert_eq!(dial_order(&[v6(1), v4(1)], 3), [v6(1), v4(1), v6(1)]);
    assert!(dial_order(&[], 3).is_empty());
}

/// Marks its flag when dropped: a dial's future, to see that a loser was stopped.
struct Dropped(Arc<std::sync::atomic::AtomicBool>);
impl Drop for Dropped {
    fn drop(&mut self) {
        self.0.store(true, Ordering::SeqCst);
    }
}

#[tokio::test(start_paused = true)]
async fn a_blackholed_first_address_gives_way_to_a_reachable_second_and_is_closed() {
    let started = tokio::time::Instant::now();
    let stopped = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let flag = stopped.clone();
    let won = race(
        dial_order(&[v6(1), v4(1)], 3),
        Duration::from_millis(250),
        move |address| {
            // Only the blackholed dial marks the flag, when it is dropped.
            let blackholed = (address == v6(1)).then(|| Dropped(flag.clone()));
            async move {
                if let Some(_held) = blackholed {
                    // Its SYNs vanish: it never answers.
                    std::future::pending::<()>().await;
                }
                Ok(address)
            }
        },
    )
    .await
    .unwrap();
    assert_eq!(won, v4(1));
    assert_eq!(started.elapsed(), Duration::from_millis(250));
    assert!(
        stopped.load(Ordering::SeqCst),
        "the blackholed dial was left running"
    );
}

#[tokio::test(start_paused = true)]
async fn the_first_dial_still_wins_when_it_answers_first() {
    let started = tokio::time::Instant::now();
    let tries = Arc::new(AtomicUsize::new(0));
    let counted = tries.clone();
    let won = race(
        [v4(1), v4(2), v4(3)],
        Duration::from_millis(250),
        move |address| {
            counted.fetch_add(1, Ordering::SeqCst);
            async move {
                // The first answers at 400 ms; the second, begun at 250 ms, would take a second.
                let takes = if address == v4(1) { 400 } else { 1_000 };
                tokio::time::sleep(Duration::from_millis(takes)).await;
                Ok(address)
            }
        },
    )
    .await
    .unwrap();
    assert_eq!(won, v4(1));
    assert_eq!(started.elapsed(), Duration::from_millis(400));
    assert_eq!(
        tries.load(Ordering::SeqCst),
        2,
        "nothing more once one connected"
    );
}

#[tokio::test(start_paused = true)]
async fn dials_refused_at_once_go_out_back_to_back_and_the_last_error_is_kept() {
    let started = tokio::time::Instant::now();
    let tries = Arc::new(AtomicUsize::new(0));
    let counted = tries.clone();
    let error = race(
        [v4(1), v4(2), v4(3)],
        Duration::from_millis(250),
        move |address| {
            counted.fetch_add(1, Ordering::SeqCst);
            async move {
                Err::<(), _>(io::Error::new(
                    io::ErrorKind::ConnectionRefused,
                    format!("refused {address}"),
                ))
            }
        },
    )
    .await
    .unwrap_err();
    assert_eq!(error.kind(), io::ErrorKind::ConnectionRefused);
    assert_eq!(error.to_string(), format!("refused {}", v4(3)));
    assert_eq!(tries.load(Ordering::SeqCst), 3);
    assert_eq!(
        started.elapsed(),
        Duration::ZERO,
        "no wait between dials that fail outright"
    );
}

#[tokio::test(start_paused = true)]
async fn a_dial_that_fails_while_another_waits_starts_the_next_at_once() {
    let started = tokio::time::Instant::now();
    let won = race(
        [v4(1), v4(2), v4(3)],
        Duration::from_millis(250),
        |address| async move {
            if address == v4(1) {
                std::future::pending::<()>().await;
            }
            if address == v4(2) {
                tokio::time::sleep(Duration::from_millis(50)).await;
                return Err(io::ErrorKind::ConnectionRefused.into());
            }
            Ok(address)
        },
    )
    .await
    .unwrap();
    assert_eq!(won, v4(3));
    // The second began at 250 ms and was refused at 300 ms: the third went then, not at 500 ms.
    assert_eq!(started.elapsed(), Duration::from_millis(300));
}

/// A host name: looked up, unlike an address.
const HOST: &str = "host.test";

/// A resolver answering `addresses`.
fn resolver(
    addresses: Vec<SocketAddr>,
) -> impl FnOnce(&str, u16) -> io::Result<Vec<SocketAddr>> + Send + 'static {
    move |_, _| Ok(addresses)
}

/// The production limit, the test's own (tests run side by side).
fn lookups() -> Arc<Semaphore> {
    Arc::new(Semaphore::new(HOST_LOOKUPS))
}

/// Review of PR #145: the production dial, from the resolver's answer. A
/// first address that never answers gives way to the second after RFC 8305's
/// 250 ms, and is closed when the second wins.
#[tokio::test(start_paused = true)]
async fn the_dial_tries_the_resolvers_second_address_while_the_first_hangs() {
    let stopped = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let flag = stopped.clone();
    let starts = Arc::new(Mutex::new(Vec::new()));
    let started = starts.clone();
    let won = dial_tcp(
        HOST,
        22,
        &lookups(),
        resolver(vec![v6(1), v4(1)]),
        move |address| {
            started
                .lock()
                .unwrap()
                .push((address, tokio::time::Instant::now()));
            let blackholed = (address == v6(1)).then(|| Dropped(flag.clone()));
            async move {
                if let Some(_held) = blackholed {
                    // Its SYNs vanish until the kernel gives up.
                    tokio::time::sleep(CONNECT_TIMEOUT).await;
                    return Err(io::ErrorKind::TimedOut.into());
                }
                Ok(address)
            }
        },
    )
    .await
    .unwrap();
    assert_eq!(won, v4(1));
    let starts = starts.lock().unwrap().clone();
    assert_eq!(
        starts
            .iter()
            .map(|(address, _)| *address)
            .collect::<Vec<_>>(),
        [v6(1), v4(1)]
    );
    assert_eq!(starts[1].1 - starts[0].1, Duration::from_millis(250));
    assert!(
        stopped.load(Ordering::SeqCst),
        "the hung dial was left running"
    );
}

/// Review of PR #145: a connect cancelled while its dial holds a socket has
/// closed that socket by the time the error returns, not when the runtime
/// next gets round to it.
#[tokio::test]
async fn a_cancelled_dial_has_closed_its_socket_by_the_time_it_returns() {
    use std::io::Read;
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let address = listener.local_addr().unwrap();
    let token = CancellationToken::new();
    let cancel = token.clone();
    let lookups = lookups();
    let dial = dial_tcp(HOST, 22, &lookups, resolver(vec![address]), |address| {
        let cancel = cancel.clone();
        async move {
            let socket = tokio::net::TcpStream::connect(address).await?;
            // Connected, but not through yet: the connect is cancelled meanwhile.
            cancel.cancel();
            std::future::pending::<()>().await;
            Ok(socket)
        }
    });
    let result = bounded(&token, CONNECT_TIMEOUT, dial).await;
    assert!(matches!(result, Err(Error::Cancelled)));
    let (mut accepted, _) = listener.accept().unwrap();
    accepted.set_nonblocking(true).unwrap();
    let mut byte = [0; 1];
    assert_eq!(
        accepted.read(&mut byte).unwrap(),
        0,
        "the dial's socket is still open"
    );
}

/// A lookup that hangs until released, as `getaddrinfo` can on a network
/// that went away.
struct HungLookup {
    release: std::sync::mpsc::Sender<()>,
    ended: std::sync::mpsc::Receiver<()>,
}

fn hung_lookup(
    began: impl FnOnce() + Send + 'static,
) -> (
    impl FnOnce(&str, u16) -> io::Result<Vec<SocketAddr>> + Send + 'static,
    HungLookup,
) {
    let (release, released) = std::sync::mpsc::channel();
    let (end, ended) = std::sync::mpsc::channel();
    let resolve = move |_: &str, _: u16| {
        began();
        let _ = released.recv();
        let _ = end.send(());
        Err(io::ErrorKind::TimedOut.into())
    };
    (resolve, HungLookup { release, ended })
}

/// Review of PR #145: a lookup that hangs ends the connect at its deadline.
#[tokio::test(start_paused = true)]
async fn a_hung_lookup_ends_the_connect_at_its_deadline() {
    let (resolve, lookup) = hung_lookup(|| {});
    let started = tokio::time::Instant::now();
    let result = bounded(&CancellationToken::new(), CONNECT_TIMEOUT, async {
        dial_tcp(
            HOST,
            22,
            &lookups(),
            resolve,
            tokio::net::TcpStream::connect,
        )
        .await
    })
    .await;
    assert!(matches!(result, Err(Error::Timeout)));
    assert_eq!(started.elapsed(), CONNECT_TIMEOUT);
    lookup.release.send(()).unwrap();
}

/// Review of PR #145: the connect's own runtime, dropped once the connect
/// ended, does not wait for a lookup still hung (a reconnect slot would be
/// held for as long).
#[test]
fn a_runtime_dropped_while_a_lookup_hangs_does_not_wait_for_it() {
    let token = CancellationToken::new();
    let cancel = token.clone();
    // Cancelled once the lookup is under way.
    let (resolve, lookup) = hung_lookup(move || cancel.cancel());
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let result = runtime.block_on(bounded(&token, CONNECT_TIMEOUT, async {
        dial_tcp(
            HOST,
            22,
            &lookups(),
            resolve,
            tokio::net::TcpStream::connect,
        )
        .await
    }));
    assert!(matches!(result, Err(Error::Cancelled)));
    let (dropped, dropping) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        drop(runtime);
        let _ = dropped.send(());
    });
    let waited = dropping.recv_timeout(Duration::from_secs(10));
    let hung = lookup.ended.try_recv().is_err();
    lookup.release.send(()).unwrap();
    assert!(waited.is_ok(), "the runtime waited for the lookup");
    assert!(hung);
    lookup.ended.recv().unwrap();
}

/// Review of PR #145: an address is dialed as it is, with no lookup (here
/// none is allowed, and the resolver would fail the dial).
#[tokio::test]
async fn an_address_is_dialed_without_a_lookup() {
    let none = Arc::new(Semaphore::new(0));
    for (host, address) in [("192.0.2.1", v4(1)), ("2001:db8::1", v6(1))] {
        let won = dial_tcp(
            host,
            22,
            &none,
            |_, _| Err(io::ErrorKind::NotFound.into()),
            |address| async move { Ok(address) },
        )
        .await
        .unwrap();
        assert_eq!(won, address);
    }
}

/// Holds whoever waits on it until it is opened.
#[derive(Clone, Default)]
struct Gate(Arc<(Mutex<bool>, std::sync::Condvar)>);
impl Gate {
    fn wait(&self) {
        let (open, opened) = &*self.0;
        let mut is_open = open.lock().unwrap();
        while !*is_open {
            is_open = opened.wait(is_open).unwrap();
        }
    }
    fn open(&self) {
        let (open, opened) = &*self.0;
        *open.lock().unwrap() = true;
        opened.notify_all();
    }
}

/// Waits, a few seconds at most, for `done`; while it waits, other threads go on.
fn eventually(what: &str, done: impl Fn() -> bool) {
    let waited = std::time::Instant::now();
    while !done() {
        assert!(waited.elapsed() < Duration::from_secs(5), "never: {what}");
        std::thread::sleep(Duration::from_millis(1));
    }
}

/// A dial on `lookups` whose resolver waits for `gate`, counted in `running`.
fn gated_dial(
    lookups: &Arc<Semaphore>,
    gate: &Gate,
    running: &Arc<AtomicUsize>,
) -> impl Future<Output = Result<SocketAddr>> + Send + 'static {
    let (lookups, gate, running) = (lookups.clone(), gate.clone(), running.clone());
    let resolve = move |_: &str, _: u16| {
        running.fetch_add(1, Ordering::SeqCst);
        gate.wait();
        running.fetch_sub(1, Ordering::SeqCst);
        Ok(vec![v4(1)])
    };
    async move {
        dial_tcp(
            HOST,
            22,
            &lookups,
            resolve,
            |address| async move { Ok(address) },
        )
        .await
    }
}

/// Review of PR #145: dials given up on (at their deadline) while their
/// lookups hang hold at most the process's lookup slots, for as long as
/// `getaddrinfo` has not returned. Each dial beyond waits a while for a slot,
/// then says so, typed, until a lookup returns.
#[tokio::test(start_paused = true)]
async fn hung_lookups_are_capped_and_a_dial_beyond_says_so_until_one_returns() {
    let lookups = lookups();
    let gate = Gate::default();
    let running = Arc::new(AtomicUsize::new(0));
    let mut outcomes = Vec::new();
    for _ in 0..24 {
        let dial = gated_dial(&lookups, &gate, &running);
        outcomes.push(bounded(&CancellationToken::new(), CONNECT_TIMEOUT, dial).await);
    }
    let count = |error: fn(&Error) -> bool| {
        outcomes
            .iter()
            .filter(|outcome| outcome.as_ref().is_err_and(error))
            .count()
    };
    let timed_out = count(|error| matches!(error, Error::Timeout));
    let busy = count(|error| matches!(error, Error::LookupsBusy));
    assert_eq!((timed_out, busy), (HOST_LOOKUPS, 24 - HOST_LOOKUPS));
    eventually("each slot's lookup running", || {
        running.load(Ordering::SeqCst) == HOST_LOOKUPS
    });
    // Still hung: a new dial is turned away too.
    assert!(matches!(
        gated_dial(&lookups, &gate, &running).await,
        Err(Error::LookupsBusy)
    ));
    assert_eq!(
        running.load(Ordering::SeqCst),
        HOST_LOOKUPS,
        "beyond the cap"
    );
    gate.open();
    eventually("the lookups returned", || {
        lookups.available_permits() == HOST_LOOKUPS
    });
    assert_eq!(gated_dial(&lookups, &gate, &running).await.unwrap(), v4(1));
}

/// Dials beyond the cap while the lookups answer wait for a slot rather than
/// fail: several machines dialed at once all get through.
#[tokio::test]
async fn dials_beyond_the_cap_wait_for_lookups_that_answer() {
    let lookups = lookups();
    let gate = Gate::default();
    let running = Arc::new(AtomicUsize::new(0));
    let dials: Vec<_> = (0..HOST_LOOKUPS + 3)
        .map(|_| tokio::spawn(gated_dial(&lookups, &gate, &running)))
        .collect();
    // Once the first lookups hold every slot, they answer.
    tokio::time::timeout(Duration::from_secs(5), async {
        while running.load(Ordering::SeqCst) < HOST_LOOKUPS {
            tokio::time::sleep(Duration::from_millis(1)).await;
        }
    })
    .await
    .expect("no lookup began");
    gate.open();
    for dial in dials {
        assert_eq!(dial.await.unwrap().unwrap(), v4(1));
    }
}

/// The dial budget reaches a third dial: here the first address, dialed
/// again, answers when neither first dial did (a lost SYN).
#[tokio::test(start_paused = true)]
async fn the_third_dial_goes_back_to_the_first_address() {
    let started = tokio::time::Instant::now();
    let tries = Arc::new(AtomicUsize::new(0));
    let counted = tries.clone();
    let won = dial_tcp(
        HOST,
        22,
        &lookups(),
        resolver(vec![v6(1), v4(1)]),
        move |address| {
            let attempt = counted.fetch_add(1, Ordering::SeqCst);
            async move {
                if attempt < 2 {
                    tokio::time::sleep(CONNECT_TIMEOUT).await;
                    return Err(io::ErrorKind::TimedOut.into());
                }
                Ok(address)
            }
        },
    )
    .await
    .unwrap();
    assert_eq!(won, v6(1));
    assert_eq!(started.elapsed(), Duration::from_millis(500));
}

#[tokio::test(start_paused = true)]
async fn a_hint_before_following_began_is_told_at_once_and_each_later_one_once() {
    let hints = NetworkHints::default();
    let subscribed = hints.subscribe();
    // A change during the dial, before its endpoint follows: not lost.
    hints.changed();
    let told = Arc::new(AtomicUsize::new(0));
    let count = told.clone();
    let stop = CancellationToken::new();
    let task = tokio::spawn(follow(subscribed, stop.clone(), move || {
        count.fetch_add(1, Ordering::SeqCst);
        async {}
    }));
    tokio::time::sleep(Duration::from_millis(10)).await;
    assert_eq!(told.load(Ordering::SeqCst), 1);
    tokio::time::sleep(Duration::from_secs(1)).await;
    assert_eq!(
        told.load(Ordering::SeqCst),
        1,
        "told again with no new hint"
    );
    hints.changed();
    tokio::time::sleep(Duration::from_millis(10)).await;
    assert_eq!(told.load(Ordering::SeqCst), 2);
    stop.cancel();
    tokio::time::timeout(Duration::from_secs(1), task)
        .await
        .unwrap()
        .unwrap();
}

#[tokio::test(start_paused = true)]
async fn hints_while_the_endpoint_is_being_told_are_kept_for_one_more() {
    let hints = NetworkHints::default();
    let told = Arc::new(AtomicUsize::new(0));
    let count = told.clone();
    let stop = CancellationToken::new();
    let task = tokio::spawn(follow(hints.subscribe(), stop.clone(), move || {
        count.fetch_add(1, Ordering::SeqCst);
        // The endpoint takes a while over each.
        tokio::time::sleep(Duration::from_millis(100))
    }));
    hints.changed();
    tokio::time::sleep(Duration::from_millis(10)).await;
    assert_eq!(told.load(Ordering::SeqCst), 1);
    // Two more while it takes the first: one more telling covers both.
    hints.changed();
    hints.changed();
    tokio::time::sleep(Duration::from_millis(500)).await;
    assert_eq!(told.load(Ordering::SeqCst), 2);
    stop.cancel();
    tokio::time::timeout(Duration::from_secs(1), task)
        .await
        .unwrap()
        .unwrap();
}

/// Review of PR #145: stopping a follower ends a telling under way, so the
/// endpoint it holds is let go at once.
#[tokio::test(start_paused = true)]
async fn stopping_a_follower_ends_a_telling_under_way() {
    let hints = NetworkHints::default();
    let let_go = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let flag = let_go.clone();
    let (told, mut heard) = tokio::sync::mpsc::unbounded_channel();
    let stop = CancellationToken::new();
    let task = tokio::spawn(follow(hints.subscribe(), stop.clone(), move || {
        let _ = told.send(());
        let held = Dropped(flag.clone());
        async move {
            let _held = held;
            // The endpoint's actor never takes the notice.
            std::future::pending::<()>().await;
        }
    }));
    hints.changed();
    heard.recv().await.unwrap();
    stop.cancel();
    tokio::time::timeout(Duration::from_secs(1), task)
        .await
        .unwrap()
        .unwrap();
    assert!(
        let_go.load(Ordering::SeqCst),
        "the telling was left running"
    );
}
