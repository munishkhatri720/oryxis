//! The bridge against a real OpenSSH server, run unprivileged on a free
//! port. Linux only, and it needs `sshd` (`apt install openssh-server`).
#![cfg(target_os = "linux")]

mod common;

use std::path::Path;
use std::process::Command;
use std::sync::Arc;
use std::time::Duration;

use oryxis_core::models::connection::{AuthMethod, Connection};
use oryxis_mobile::{
    FileKind, ForwardDirection, ForwardDraft, ForwardListener, Progress, stays_on_device,
    HostAuth, HostDraft, HostKeyDecision, IdentityDraft, KeyKind, KeyModifiers, MobileError,
    MobileVault, ScreenFrame, SessionListener, SnippetDraft, TerminalKey, TerminalSession,
};
use oryxis_vault::VaultStore;

use common::{host, Answer, Server};

const PASSWORD: &str = "correct horse";

#[derive(Default)]
struct View {
    updated: tokio::sync::Notify,
    closed: tokio::sync::Notify,
    recognized: tokio::sync::Notify,
}

impl SessionListener for View {
    fn updated(&self) {
        self.updated.notify_one();
    }

    fn copied(&self, _: String) {}

    fn recognized(&self) {
        self.recognized.notify_one();
    }

    fn closed(&self) {
        self.closed.notify_one();
    }
}

fn text_of(frame: &ScreenFrame) -> String {
    frame
        .cells
        .chunks(12)
        .map(|c| char::from_u32(u32::from_le_bytes(c[..4].try_into().unwrap()) & 0x1f_ffff).unwrap())
        .collect::<Vec<_>>()
        .chunks(frame.cols.into())
        .map(|row| row.iter().collect::<String>().trim_end().to_owned() + "\n")
        .collect()
}

/// Read the screen as the app does, whenever told, until `text` is there.
async fn wait_for(session: &TerminalSession, view: &View, text: &str) {
    let seen = async {
        while !text_of(&session.frame()).contains(text) {
            view.updated.notified().await;
        }
    };
    if tokio::time::timeout(Duration::from_secs(20), seen).await.is_err() {
        panic!("{text:?} never showed:\n{}", text_of(&session.frame()));
    }
}

/// A vault written by the desktop's own code, with a key and a host that
/// uses it, and the server that accepts that key.
fn desktop_vault(path: &Path) -> (Server, String) {
    let mut store = VaultStore::open(path).unwrap();
    store.set_master_password(PASSWORD).unwrap();
    let key = oryxis_vault::generate_ed25519("phone").unwrap();
    let server = Server::start(&key.key.public_key);
    store.save_key(&key.key, Some(&key.private_pem)).unwrap();
    let mut conn = Connection::new("server", "127.0.0.1");
    conn.port = server.port;
    conn.username = Some(String::from_utf8(Command::new("whoami").output().unwrap().stdout).unwrap().trim().into());
    conn.auth_method = AuthMethod::Key;
    conn.key_id = Some(key.key.id);
    store.save_connection(&conn, None).unwrap();
    (server, conn.id.to_string())
}

#[tokio::test]
async fn a_desktop_vault_opens_and_runs_a_command() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("vault.db");
    let (mut server, host) = desktop_vault(&path);

    let vault = MobileVault::open(path.display().to_string()).unwrap();
    assert!(vault.is_initialized() && vault.is_locked());
    assert!(matches!(vault.hosts(), Err(MobileError::Locked)));
    assert!(matches!(vault.unlock("wrong".into()), Err(MobileError::WrongPassword)));
    vault.unlock(PASSWORD.into()).unwrap();
    assert_eq!(vault.hosts().unwrap()[0].label, "server");

    // A refused key ends the dial, and is not remembered.
    let no = Answer::new(HostKeyDecision::Reject);
    assert!(vault.run_command(host.clone(), "true".into(), no.clone()).await.is_err());
    assert_eq!(no.asked().len(), 1);
    assert!(no.asked()[0].previous_fingerprint.is_none());

    let trust = Answer::new(HostKeyDecision::Trust);
    let ran = vault.run_command(host.clone(), "echo out; echo err >&2; exit 3".into(), trust.clone()).await.unwrap();
    assert_eq!((ran.exit_code, ran.stdout.trim(), ran.stderr.trim()), (3, "out", "err"));
    assert_eq!(trust.asked().len(), 1);

    // Pinned: not asked again.
    let again = Answer::new(HostKeyDecision::Reject);
    vault.run_command(host.clone(), "true".into(), again.clone()).await.unwrap();
    assert!(again.asked().is_empty());

    // Another key on a pinned address is reported as a change.
    let pinned = trust.asked()[0].fingerprint.clone();
    server.replace_host_key();
    let changed = Answer::new(HostKeyDecision::Reject);
    assert!(vault.run_command(host, "true".into(), changed.clone()).await.is_err());
    assert_eq!(changed.asked()[0].previous_fingerprint.as_deref(), Some(pinned.as_str()));
}

#[tokio::test]
async fn a_shell_draws_resizes_and_reports_its_end() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("vault.db");
    let (_server, host) = desktop_vault(&path);
    let vault = MobileVault::open(path.display().to_string()).unwrap();
    vault.unlock(PASSWORD.into()).unwrap();

    let view = Arc::new(View::default());
    let session =
        vault.connect(host, 100, 30, Answer::new(HostKeyDecision::Once), view.clone()).await.unwrap();
    assert!(vault.hosts().unwrap()[0].brand.is_none());
    // The system the tests run on, whichever it is.
    tokio::time::timeout(Duration::from_secs(20), view.recognized.notified()).await.expect("the system");
    let brand = vault.hosts().unwrap().remove(0).brand.unwrap();
    let icons = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../resources/icons/brand");
    assert!(icons.join(brand.icon + ".svg").exists());
    let plain = KeyModifiers::default();
    session.resize(120, 40);
    // The sum proves the shell ran it: the echo of the input lacks it.
    session.text("stty size; echo sum-$((40+2))".into(), plain);
    session.key(TerminalKey::Enter, plain);
    wait_for(&session, &view, "40 120\nsum-42").await;

    // Ctrl-C reaches the program, and a full screen one draws.
    session.text("sleep 100; echo not-reached\n".into(), plain);
    tokio::time::sleep(Duration::from_millis(500)).await;
    session.text("c".into(), KeyModifiers { ctrl: true, ..plain });
    session.text("echo back-$((1+1))\n".into(), plain);
    wait_for(&session, &view, "\nback-2").await;

    session.text("exit\n".into(), plain);
    tokio::time::timeout(Duration::from_secs(20), view.closed.notified()).await.expect("the shell's end");
    assert!(!session.is_alive());
}

#[tokio::test]
async fn a_host_is_reached_through_another() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("vault.db");
    let (_server, bastion) = desktop_vault(&path);
    let vault = MobileVault::open(path.display().to_string()).unwrap();
    vault.unlock(PASSWORD.into()).unwrap();
    let near = vault.hosts().unwrap().remove(0);

    // An identity holds the login; the host names neither user nor key.
    let key = vault.keys().unwrap().remove(0);
    let identity = vault
        .save_identity(IdentityDraft {
            id: None,
            label: "me".into(),
            username: near.username.clone(),
            password: None,
            key_id: Some(key.id),
        })
        .unwrap();
    let draft = HostDraft {
        label: "inner".into(),
        identity_id: Some(identity),
        group: Some("Work / Web".into()),
        jump_hosts: vec![bastion],
        ..host("127.0.0.1", near.port)
    };
    let inner = vault.save_host(draft.clone()).unwrap();
    let ran = vault
        .run_command(inner.clone(), "echo $SSH_CONNECTION".into(), Answer::new(HostKeyDecision::Trust))
        .await
        .unwrap();
    assert!(ran.stdout.starts_with("127.0.0.1"), "{ran:?}");

    let hosts = vault.hosts().unwrap();
    assert_eq!(hosts[0].group.as_deref(), Some("Work / Web"));
    assert_eq!(vault.groups().unwrap(), ["Work", "Work / Web"]);
    let to_itself = HostDraft { id: Some(inner.clone()), jump_hosts: vec![inner], ..draft };
    assert!(matches!(vault.save_host(to_itself), Err(MobileError::Invalid(_))));
}

#[tokio::test]
async fn files_are_copied_both_ways() {
    let dir = tempfile::tempdir().unwrap();
    let (_server, host) = desktop_vault(&dir.path().join("vault.db"));
    let vault = MobileVault::open(dir.path().join("vault.db").display().to_string()).unwrap();
    vault.unlock(PASSWORD.into()).unwrap();
    let files = vault.browse(host, Answer::new(HostKeyDecision::Once)).await.unwrap();
    assert!(files.home().await.unwrap().starts_with('/'));

    let far = dir.path().join("far");
    let at = |name: &str| far.join(name).display().to_string();
    files.make_directory(at(""), None).await.unwrap();
    files.make_directory(at("Sub dir"), None).await.unwrap();
    std::fs::write(far.join("Sub dir/inside"), "x").unwrap();

    // As closed as what they are copied from, and never setuid.
    use std::os::unix::fs::PermissionsExt;
    let mode = |name: &str| std::fs::metadata(far.join(name)).unwrap().permissions().mode() & 0o7777;
    files.make_directory(at("closed"), Some(0o4550)).await.unwrap();
    assert_eq!(mode("closed"), 0o750);
    let program = dir.path().join("program").display().to_string();
    std::fs::write(&program, "x").unwrap();
    files.upload(program, at("program"), false, Some(0o4711), Arc::new(Progress::new())).await.unwrap();
    assert_eq!(mode("program"), 0o711);
    assert!(files.exists(at("program")).await.unwrap());
    assert!(!files.exists(at("nothing")).await.unwrap());
    std::fs::remove_file(far.join("program")).unwrap();
    std::fs::remove_dir(far.join("closed")).unwrap();

    // Large enough for the parallel path, and one below it.
    let big: Vec<u8> = (0..9_000_000u32).map(|i| (i % 251) as u8).collect();
    let near = dir.path().join("near").display().to_string();
    for bytes in [&big[..], b"#!/bin/sh\n"] {
        std::fs::write(&near, bytes).unwrap();
        let progress = Arc::new(Progress::new());
        files.upload(near.clone(), at("it's.sh"), true, None, progress.clone()).await.unwrap();
        assert_eq!(progress.bytes(), bytes.len() as u64);
        assert_eq!(std::fs::read(far.join("it's.sh")).unwrap(), bytes);
        files.set_mode(at("it's.sh"), 0o750).await.unwrap();
        let back = dir.path().join("back").display().to_string();
        files.download(at("it's.sh"), back.clone(), progress).await.unwrap();
        assert_eq!(std::fs::read(back).unwrap(), bytes);
    }

    // Replaced only when told to, through a link, and with its mode kept.
    std::os::unix::fs::symlink("it's.sh", far.join("link")).unwrap();
    std::fs::write(&near, "new").unwrap();
    let progress = Arc::new(Progress::new());
    let kept = files.upload(near.clone(), at("link"), false, None, progress.clone()).await;
    assert!(matches!(kept, Err(MobileError::FileExists(_))));
    files.upload(near.clone(), at("link"), true, None, progress.clone()).await.unwrap();
    assert_eq!(std::fs::read_to_string(far.join("it's.sh")).unwrap(), "new");
    assert!(matches!(files.upload(near, at("Sub dir"), true, None, progress).await, Err(MobileError::Invalid(_))));

    let listed = files.list(at("")).await.unwrap();
    let shown: Vec<_> = listed.iter().map(|f| (f.name.as_str(), f.kind, f.mode)).collect();
    assert_eq!(shown[0].1, FileKind::Directory);
    assert_eq!(shown[1], ("it's.sh", FileKind::File, Some(0o750)));
    assert_eq!((shown[2].0, shown[2].1, shown.len()), ("link", FileKind::Link, 3));
    std::os::unix::fs::symlink("Sub dir", far.join("to dir")).unwrap();
    assert_eq!(files.kind(at("to dir")).await.unwrap(), FileKind::Directory);

    assert!(matches!(files.rename(at("link"), at("Sub dir")).await, Err(MobileError::FileExists(_))));
    files.rename(at("link"), at("renamed")).await.unwrap();
    // A link to a directory goes without what is in it.
    files.delete(at("to dir"), FileKind::Link).await.unwrap();
    assert!(far.join("Sub dir/inside").exists());
    files.delete(at("Sub dir"), FileKind::Directory).await.unwrap();
    files.delete(at("renamed"), FileKind::Link).await.unwrap();
    assert_eq!(files.list(at("")).await.unwrap().len(), 1);

    files.disconnect().await;
    assert!(files.list(at("")).await.is_err() && !files.is_alive());
}

#[derive(Default)]
struct Stopped(tokio::sync::Notify);

impl ForwardListener for Stopped {
    fn stopped(&self) {
        self.0.notify_one();
    }
}

fn free_port() -> u16 {
    std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port()
}

/// The greeting of the SSH server behind `port`.
async fn greeting(port: u16, first: &[u8], skip: usize) -> String {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let mut stream = tokio::net::TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    stream.write_all(first).await.unwrap();
    let mut got = vec![0; skip + 8];
    let read = tokio::time::timeout(Duration::from_secs(20), stream.read_exact(&mut got)).await;
    read.expect("an answer").unwrap();
    String::from_utf8_lossy(&got[skip..]).into_owned()
}

#[tokio::test]
async fn ports_are_forwarded_three_ways() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("vault.db");
    let (server, host) = desktop_vault(&path);
    let vault = MobileVault::open(path.display().to_string()).unwrap();
    vault.unlock(PASSWORD.into()).unwrap();

    let draft = |direction| ForwardDraft {
        id: None,
        label: "ssh".into(),
        direction,
        host_id: host.clone(),
        listen_host: String::new(),
        listen_port: free_port(),
        target_host: "127.0.0.1".into(),
        target_port: server.port,
    };
    // SOCKS5: no login, then connect to 127.0.0.1 at the server's port. The
    // answers are 2 and 10 bytes long.
    let mut socks = vec![5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1];
    socks.extend(server.port.to_be_bytes());
    for (direction, first, skip) in [
        (ForwardDirection::Local, &[][..], 0),
        (ForwardDirection::Remote, &[][..], 0),
        (ForwardDirection::Dynamic, &socks[..], 12),
    ] {
        let rule = draft(direction);
        let id = vault.save_forward(rule.clone()).unwrap();
        let stopped = Arc::new(Stopped::default());
        let running =
            vault.start_forward(id.clone(), Answer::new(HostKeyDecision::Trust), stopped.clone()).await.unwrap();
        assert_eq!(greeting(rule.listen_port, first, skip).await, "SSH-2.0-", "{direction:?}");
        running.stop().await;
        tokio::time::timeout(Duration::from_secs(10), stopped.0.notified()).await.expect("the end");
        tokio::time::sleep(Duration::from_millis(200)).await;
        assert!(std::net::TcpStream::connect(("127.0.0.1", rule.listen_port)).is_err(), "{direction:?}");
        vault.delete_forward(id).unwrap();
    }

    // A lost connection is told of.
    let id = vault.save_forward(draft(ForwardDirection::Local)).unwrap();
    let saved = vault.forwards().unwrap().remove(0);
    assert_eq!((saved.id.as_str(), saved.listen_host.as_str()), (id.as_str(), "127.0.0.1"));
    let stopped = Arc::new(Stopped::default());
    let low = ForwardDraft { listen_port: 80, ..draft(ForwardDirection::Local) };
    let low = vault.save_forward(low).unwrap();
    let trust = Answer::new(HostKeyDecision::Trust);
    assert!(matches!(
        vault.start_forward(low, trust.clone(), stopped.clone()).await,
        Err(MobileError::Invalid(_))
    ));
    let _running = vault.start_forward(id, trust, stopped.clone()).await.unwrap();
    server.cut();
    tokio::time::timeout(Duration::from_secs(20), stopped.0.notified()).await.expect("the loss");

    let nowhere = ForwardDraft { target_host: " ".into(), ..draft(ForwardDirection::Local) };
    assert!(matches!(vault.save_forward(nowhere), Err(MobileError::Invalid(_))));
    assert!(stays_on_device("localhost".into()) && !stays_on_device("0.0.0.0".into()));
}

#[test]
fn a_vault_made_on_the_phone_opens_on_the_desktop() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("vault.db");
    let vault = MobileVault::open(path.display().to_string()).unwrap();
    assert!(matches!(vault.create(String::new()), Err(MobileError::EmptyPassword)));
    vault.create(PASSWORD.into()).unwrap();
    assert!(matches!(vault.create("other".into()), Err(MobileError::AlreadyExists)));
    let draft = HostDraft {
        username: Some("me".into()),
        auth: HostAuth::Password,
        password: Some("hunter2".into()),
        ..host("example.org", 2222)
    };
    let id = vault.save_host(draft.clone()).unwrap();
    // An edit that does not touch the password keeps it.
    vault.save_host(HostDraft { id: Some(id.clone()), label: "Example".into(), password: None, ..draft }).unwrap();

    let mut store = VaultStore::open(&path).unwrap();
    store.unlock(PASSWORD).unwrap();
    let edited = store.list_connections().unwrap().remove(0);
    assert!(edited.updated_at > edited.created_at, "an edit the sync cannot see");
    let saved = store.list_connections().unwrap().remove(0);
    assert_eq!((saved.label.as_str(), saved.port), ("Example", 2222));
    assert_eq!(store.get_connection_password(&saved.id).unwrap().as_deref(), Some("hunter2"));

    vault.lock();
    assert!(matches!(vault.delete_host(id), Err(MobileError::Locked)));
}

#[test]
fn keys_and_snippets_are_kept() {
    let dir = tempfile::tempdir().unwrap();
    let vault = MobileVault::open(dir.path().join("vault.db").display().to_string()).unwrap();
    vault.create(PASSWORD.into()).unwrap();

    let id = vault.generate_key("phone".into(), KeyKind::Ed25519).unwrap();
    let key = vault.keys().unwrap().remove(0);
    assert_eq!((key.id.as_str(), key.has_private), (id.as_str(), true));
    assert!(key.public_key.starts_with("ssh-ed25519 "));

    // A key OpenSSH made, with a passphrase.
    let file = dir.path().join("id");
    let made = Command::new("ssh-keygen").args(["-q", "-t", "ed25519", "-N", "pass", "-f"]).arg(&file).status();
    assert!(made.unwrap().success());
    let pem = std::fs::read_to_string(&file).unwrap();
    let import = |pass: Option<&str>| vault.import_key("file".into(), pem.clone(), pass.map(Into::into));
    assert!(matches!(import(None), Err(MobileError::KeyNeedsPassphrase)));
    assert!(matches!(import(Some("no")), Err(MobileError::WrongKeyPassphrase)));
    let imported = import(Some("pass")).unwrap();
    let public = std::fs::read_to_string(file.with_extension("pub")).unwrap();
    let key = vault.keys().unwrap().into_iter().find(|k| k.id == imported).unwrap();
    assert_eq!(key.public_key.split(' ').nth(1), public.split(' ').nth(1));
    vault.delete_key(imported).unwrap();
    assert_eq!(vault.keys().unwrap().len(), 1);

    let draft = SnippetDraft { id: None, label: "Disk".into(), command: "df -h".into() };
    let id = vault.save_snippet(draft.clone()).unwrap();
    vault.save_snippet(SnippetDraft { id: Some(id.clone()), command: "df -hT".into(), ..draft }).unwrap();
    let snippets = vault.snippets().unwrap();
    assert_eq!((snippets.len(), snippets[0].command.as_str(), snippets[0].simple), (1, "df -hT", true));
    vault.delete_snippet(id).unwrap();
    assert!(vault.snippets().unwrap().is_empty());
}

#[tokio::test]
async fn a_server_tells_how_it_is_doing() {
    let dir = tempfile::tempdir().unwrap();
    let (server, host) = desktop_vault(&dir.path().join("vault.db"));
    let vault = MobileVault::open(dir.path().join("vault.db").display().to_string()).unwrap();
    vault.unlock(PASSWORD.into()).unwrap();
    let no = vault.monitor(host.clone(), Answer::new(HostKeyDecision::Reject)).await;
    assert!(matches!(no, Err(MobileError::Connection(_))));

    let monitor = vault.monitor(host.clone(), Answer::new(HostKeyDecision::Once)).await.unwrap();
    let first = monitor.sample().await.unwrap();
    // Rates need something to compare with.
    assert!(first.cpu_percent.is_none() && first.network.is_none());
    let memory = first.memory.unwrap();
    assert!(memory.used > 0 && memory.used <= memory.total);
    assert!(first.uptime_seconds.unwrap() > 0 && first.load.is_some());
    assert!(!first.disks.is_empty());
    tokio::time::sleep(Duration::from_millis(300)).await;
    let second = monitor.sample().await.unwrap();
    assert!((0.0..=100.0).contains(&second.cpu_percent.unwrap()));

    // A lost connection is an error, not a server without a processor.
    server.cut();
    tokio::time::timeout(Duration::from_secs(20), async {
        while monitor.sample().await.is_ok() {
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
    })
    .await
    .expect("the lost connection");

    // Left alone, the connection ends with the monitor.
    let monitor = vault.monitor(host, Answer::new(HostKeyDecision::Once)).await.unwrap();
    monitor.disconnect().await;
    assert!(monitor.sample().await.is_err());
}
