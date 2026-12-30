//! Mosh against a real `mosh-server` started over a real sshd, and Telnet
//! against a server played here. Linux only, and it needs both
//! (`apt install openssh-server mosh`).
#![cfg(target_os = "linux")]

mod common;

use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::process::Command;
use std::sync::Arc;
use std::time::{Duration, Instant};

use oryxis_core::models::connection::{Connection, ConnectionProtocol};
use oryxis_mobile::{
    HostDraft, HostKeyDecision, HostProtocol, KeyModifiers, MobileError, MobileVault, MoshSettings, TelnetSettings,
};
use oryxis_vault::VaultStore;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpListener;

use common::view::{text_of, wait_for, View};
use common::{host, Answer, Server};

const PASSWORD: &str = "correct horse";
const PLAIN: KeyModifiers = KeyModifiers { ctrl: false, alt: false, shift: false };

fn new_vault(dir: &Path) -> Arc<MobileVault> {
    let vault = MobileVault::open(dir.join("vault.db").display().to_string()).unwrap();
    vault.create(PASSWORD.into()).unwrap();
    vault
}

/// A Mosh host on a server that takes the vault's key.
fn mosh_host(vault: &MobileVault, mosh: MoshSettings) -> (Server, HostDraft) {
    let key = vault.generate_key("phone".into(), oryxis_mobile::KeyKind::Ed25519).unwrap();
    let server = Server::start(&vault.keys().unwrap()[0].public_key);
    let user = String::from_utf8(Command::new("whoami").output().unwrap().stdout).unwrap();
    let draft = HostDraft {
        username: Some(user.trim().into()),
        key_id: Some(key),
        protocol: Some(HostProtocol::Mosh),
        mosh: Some(mosh),
        ..host("127.0.0.1", server.port)
    };
    let id = vault.save_host(draft.clone()).unwrap();
    (server, HostDraft { id: Some(id), ..draft })
}

/// A script that answers in place of `mosh-server`.
fn pretending(dir: &Path, says: &str) -> MoshSettings {
    let path = dir.join("pretends");
    std::fs::write(&path, format!("#!/bin/sh\n{says}\n")).unwrap();
    std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
    MoshSettings { server_path: path.display().to_string(), ..Default::default() }
}

fn signal(name: &str, pid: &str) {
    assert!(Command::new("kill").args([name, pid]).status().unwrap().success());
}

#[tokio::test]
async fn a_mosh_shell_outlives_the_silence_of_its_network() {
    let dir = tempfile::tempdir().unwrap();
    let vault = new_vault(dir.path());
    let (server, draft) = mosh_host(&vault, MoshSettings::default());
    let id = draft.id.unwrap();
    let shown = vault.hosts().unwrap().remove(0);
    assert_eq!((shown.protocol, shown.supported), (HostProtocol::Mosh, true));

    // The question about the host key is the one of an SSH login.
    let no = Answer::new(HostKeyDecision::Reject);
    let view = Arc::new(View::default());
    assert!(vault.connect(id.clone(), 80, 24, no.clone(), view.clone()).await.is_err());
    assert_eq!(no.asked().len(), 1);
    let trust = Answer::new(HostKeyDecision::Trust);
    let session = vault.connect(id.clone(), 80, 24, trust, view.clone()).await.unwrap();

    // The parent of the shell is the server: nothing else could name it.
    session.text("PS1='$ '; clear; echo pid-$PPID-$((40+2))\n".into(), PLAIN);
    wait_for(&session, &view, "-42").await;
    let screen = text_of(&session.frame());
    let pid = screen.split("pid-").find_map(|s| s.split_once("-42")).unwrap().0.to_owned();
    let name = std::fs::read_to_string(format!("/proc/{pid}/comm")).unwrap();
    assert_eq!(name.trim(), "mosh-server");
    tokio::time::timeout(Duration::from_secs(20), view.recognized.notified()).await.expect("the system");

    session.resize(100, 30);
    session.text("clear; stty size\n".into(), PLAIN);
    wait_for(&session, &view, "30 100").await;

    // SSH was let go of, and its end does not matter.
    server.cut();
    session.network_changed();
    session.text("echo moved-$((1+1))\n".into(), PLAIN);
    wait_for(&session, &view, "moved-2").await;
    assert_eq!(session.quiet_seconds(), None);

    // A network that is gone: said after a while, and over when it is back,
    // with what was typed meanwhile.
    signal("-STOP", &pid);
    let start = Instant::now();
    while session.quiet_seconds().is_none() {
        assert!(start.elapsed() < Duration::from_secs(15), "the silence was never noticed");
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    assert!(session.quiet_seconds().unwrap() >= 6 && session.is_alive());
    session.text("echo late-$((1+2))\n".into(), PLAIN);
    signal("-CONT", &pid);
    wait_for(&session, &view, "late-3").await;
    assert_eq!(session.quiet_seconds(), None);

    // Beside the shell, the host is an SSH host like any other.
    let trust = Answer::new(HostKeyDecision::Reject);
    let ran = vault.run_command(id.clone(), "echo over-ssh".into(), trust.clone()).await.unwrap();
    assert_eq!(ran.stdout.trim(), "over-ssh");
    vault.browse(id, trust).await.unwrap().disconnect().await;

    session.disconnect();
    tokio::time::timeout(Duration::from_secs(20), view.closed.notified()).await.expect("the end");
    assert!(!session.is_alive());
    let gone = Instant::now();
    while Path::new(&format!("/proc/{pid}")).exists() {
        assert!(gone.elapsed() < Duration::from_secs(10), "the server was left running");
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}

#[tokio::test]
async fn a_mosh_host_that_cannot_says_why() {
    let dir = tempfile::tempdir().unwrap();
    let vault = new_vault(dir.path());
    let nowhere = MoshSettings { server_path: "/nowhere/mosh-server".into(), ..Default::default() };
    let (_server, draft) = mosh_host(&vault, nowhere);
    let error = |settings: Option<MoshSettings>| {
        let (vault, draft) = (Arc::clone(&vault), HostDraft { mosh: settings, ..draft.clone() });
        async move {
            let id = vault.save_host(draft).unwrap();
            let dial = vault.connect(id, 80, 24, Answer::new(HostKeyDecision::Trust), Arc::new(View::default()));
            match dial.await {
                Err(MobileError::Connection(why)) => why,
                Err(other) => panic!("{other:?}"),
                Ok(_) => panic!("it opened"),
            }
        }
    };
    let missing = error(None).await;
    assert_eq!(missing, "There is no mosh-server at /nowhere/mosh-server on this host");

    let missing = error(Some(pretending(dir.path(), "echo 'sh: mosh-server: not found' >&2; exit 127"))).await;
    assert!(missing.contains("no mosh-server"), "{missing}");

    let refused = error(Some(pretending(dir.path(), "echo 'Could not bind to any port' >&2; exit 1"))).await;
    assert!(refused.contains("Could not bind to any port"), "{refused}");

    // The key of a session is not for the screen, however it came.
    for says in ["echo 'MOSH CONNECT 60001 c2VjcmV0'", "echo 'Hello MOSH CONNECT 60001 AAAAAAAAAAAAAAAAsecret'"] {
        let garbled = error(Some(pretending(dir.path(), says))).await;
        assert!(!garbled.contains("60001"), "{garbled}");
    }

    let firewall = error(Some(pretending(dir.path(), "echo 'MOSH CONNECT 9 AAAAAAAAAAAAAAAAAAAAAA'"))).await;
    assert!(firewall.contains("UDP port 9"), "{firewall}");
}

const IAC: u8 = 255;
const WILL: u8 = 251;
const DO: u8 = 253;
const SB: u8 = 250;
const SE: u8 = 240;
const ECHO: u8 = 1;
const WINDOW_SIZE: u8 = 31;

async fn read_until(stream: &mut (impl AsyncRead + Unpin), got: &mut Vec<u8>, wanted: &[u8]) {
    let mut buffer = [0; 512];
    while !got.windows(wanted.len()).any(|w| w == wanted) {
        let read = tokio::time::timeout(Duration::from_secs(20), stream.read(&mut buffer)).await;
        let read = read.unwrap_or_else(|_| panic!("{wanted:?} never came: {got:?}")).unwrap();
        assert!(read > 0, "hung up");
        got.extend_from_slice(&buffer[..read]);
    }
}

/// A login, a window size, a command, and the end.
async fn play_telnet(mut stream: impl AsyncRead + AsyncWrite + Unpin) {
    let mut got = Vec::new();
    stream.write_all(&[IAC, WILL, ECHO, IAC, DO, WINDOW_SIZE]).await.unwrap();
    stream.write_all(b"router login: ").await.unwrap();
    read_until(&mut stream, &mut got, b"admin\r\n").await;
    stream.write_all(b"admin\r\nPassword: ").await.unwrap();
    read_until(&mut stream, &mut got, b"hunter2\r\n").await;
    stream.write_all(b"\r\nwelcome\r\nrouter# ").await.unwrap();
    read_until(&mut stream, &mut got, &[IAC, SB, WINDOW_SIZE, 0, 100, 0, 30, IAC, SE]).await;
    read_until(&mut stream, &mut got, b"show version\r\n").await;
    stream.write_all(b"show version\r\nv1.2.3\r\n").await.unwrap();
    read_until(&mut stream, &mut got, b"exit\r\n").await;
}

fn telnet_host(port: u16, telnet: TelnetSettings) -> HostDraft {
    HostDraft {
        username: Some("admin".into()),
        password: Some("hunter2".into()),
        protocol: Some(HostProtocol::Telnet),
        telnet: Some(telnet),
        ..host("127.0.0.1", port)
    }
}

async fn use_telnet(vault: &MobileVault, id: String) {
    let view = Arc::new(View::default());
    let nobody = Answer::new(HostKeyDecision::Reject);
    let session = vault.connect(id, 80, 24, nobody.clone(), view.clone()).await.unwrap();
    assert!(nobody.asked().is_empty());
    wait_for(&session, &view, "router#").await;
    assert!(!text_of(&session.frame()).contains("hunter2"));
    session.resize(100, 30);
    session.text("show version\n".into(), PLAIN);
    wait_for(&session, &view, "v1.2.3").await;
    session.network_changed();
    assert!(session.is_alive() && session.quiet_seconds().is_none());
    session.text("exit\n".into(), PLAIN);
    tokio::time::timeout(Duration::from_secs(20), view.closed.notified()).await.expect("the end");
    assert!(!session.is_alive());
}

#[tokio::test]
async fn a_telnet_host_is_logged_in_to() {
    let dir = tempfile::tempdir().unwrap();
    let vault = new_vault(dir.path());
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let server = tokio::spawn(async move { play_telnet(listener.accept().await.unwrap().0).await });
    let id = vault.save_host(telnet_host(port, TelnetSettings::default())).unwrap();
    let shown = vault.hosts().unwrap().remove(0);
    assert_eq!((shown.protocol, shown.supported), (HostProtocol::Telnet, true));
    use_telnet(&vault, id.clone()).await;
    server.await.unwrap();

    // It has a shell and nothing else.
    let nobody = Answer::new(HostKeyDecision::Reject);
    assert!(matches!(vault.browse(id.clone(), nobody.clone()).await, Err(MobileError::Invalid(_))));
    assert!(matches!(vault.run_command(id.clone(), "true".into(), nobody.clone()).await, Err(MobileError::Invalid(_))));
    let gone = vault.connect(id, 80, 24, nobody, Arc::new(View::default())).await;
    assert!(matches!(gone, Err(MobileError::Connection(_))));
}

#[tokio::test]
async fn a_telnet_certificate_is_checked_unless_told_not_to() {
    let dir = tempfile::tempdir().unwrap();
    let vault = new_vault(dir.path());
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        let made = rcgen::generate_simple_self_signed(vec!["127.0.0.1".into()]).unwrap();
        let provider = Arc::new(rustls::crypto::aws_lc_rs::default_provider());
        let config = rustls::ServerConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![made.cert.der().clone()], made.signing_key.serialize_der().try_into().unwrap())
            .unwrap();
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(config));
        loop {
            let (stream, _) = listener.accept().await.unwrap();
            if let Ok(stream) = acceptor.accept(stream).await {
                play_telnet(stream).await;
            }
        }
    });
    let checked = telnet_host(port, TelnetSettings { tls: true, any_certificate: false });
    let id = vault.save_host(checked.clone()).unwrap();
    let nobody = Answer::new(HostKeyDecision::Trust);
    match vault.connect(id.clone(), 80, 24, nobody, Arc::new(View::default())).await {
        Err(MobileError::Connection(why)) => assert!(why.contains("not trusted"), "{why}"),
        _ => panic!("a certificate nobody vouches for was accepted"),
    }
    let telnet = Some(TelnetSettings { tls: true, any_certificate: true });
    vault.save_host(HostDraft { id: Some(id.clone()), telnet, ..checked }).unwrap();
    use_telnet(&vault, id).await;
}

#[test]
fn the_settings_are_the_desktops() {
    let dir = tempfile::tempdir().unwrap();
    let vault = new_vault(dir.path());
    let mut store = VaultStore::open(dir.path().join("vault.db")).unwrap();
    store.unlock(PASSWORD).unwrap();
    let stored = || store.list_connections().unwrap().remove(0);

    let mosh = MoshSettings { server_path: "/opt/mosh-server ".into(), port_range: "60000:60010".into(), ..Default::default() };
    let draft = HostDraft { protocol: Some(HostProtocol::Mosh), mosh: Some(mosh), ..host("example.org", 22) };
    let draft = HostDraft { id: Some(vault.save_host(draft.clone()).unwrap()), ..draft };
    let options = stored().mosh.unwrap();
    assert_eq!((stored().protocol, options.enabled), (ConnectionProtocol::Ssh, true));
    assert_eq!((options.server_path.as_str(), options.port_range.as_str()), ("/opt/mosh-server", "60000:60010"));

    // Off, and still there; a caller that does not know them changes nothing.
    vault.save_host(HostDraft { protocol: Some(HostProtocol::Ssh), mosh: None, ..draft.clone() }).unwrap();
    assert_eq!(stored().mosh.unwrap().server_path, "/opt/mosh-server");
    vault.save_host(HostDraft { protocol: None, mosh: None, ..draft.clone() }).unwrap();
    assert!(!stored().mosh.unwrap().enabled);

    // A certificate is not waved through for a later day.
    let telnet = Some(TelnetSettings { tls: false, any_certificate: true });
    vault.save_host(HostDraft { protocol: Some(HostProtocol::Telnet), telnet, ..draft.clone() }).unwrap();
    assert_eq!((stored().protocol, stored().telnet), (ConnectionProtocol::Telnet, None));

    // What this device cannot open keeps what it is.
    let mut line = Connection::new("console", "10.0.0.9");
    line.protocol = ConnectionProtocol::Raw;
    vault.delete_host(draft.id.clone().unwrap()).unwrap();
    store.save_connection(&line, None).unwrap();
    let shown = vault.hosts().unwrap().remove(0);
    assert_eq!((shown.protocol, shown.supported), (HostProtocol::Other, false));
    vault.save_host(HostDraft { id: Some(shown.id), protocol: None, mosh: None, ..draft }).unwrap();
    assert_eq!(stored().protocol, ConnectionProtocol::Raw);
}

/// Kotlin polls a call on its own threads, whose stack is half of what the
/// runtime's have. Overrunning it ends the app without a word.
#[test]
fn a_login_fits_the_stack_of_the_callers_thread() {
    let dir = tempfile::tempdir().unwrap();
    let vault = new_vault(dir.path());
    let (_server, draft) = mosh_host(&vault, MoshSettings::default());
    let runtime = tokio::runtime::Builder::new_multi_thread().enable_all().build().unwrap();
    std::thread::scope(|scope| {
        let login = || {
            let trust = Answer::new(HostKeyDecision::Trust);
            let connect = vault.connect(draft.id.clone().unwrap(), 80, 24, trust, Arc::new(View::default()));
            runtime.block_on(connect).unwrap().disconnect();
            let id = draft.id.clone().unwrap();
            let trust = || Answer::new(HostKeyDecision::Trust);
            runtime.block_on(vault.run_command(id.clone(), "true".into(), trust())).unwrap();
            eprintln!("ran");
            let files = runtime.block_on(vault.browse(id.clone(), trust())).unwrap();
            eprintln!("browsed");
            let monitor = runtime.block_on(vault.monitor(id.clone(), trust())).unwrap();
            eprintln!("monitored");
            runtime.block_on(files.disconnect());
            runtime.block_on(monitor.disconnect());
        };
        std::thread::Builder::new().stack_size(512 * 1024).spawn_scoped(scope, login).unwrap();
    });
}
