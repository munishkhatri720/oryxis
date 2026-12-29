//! The bridge against a real OpenSSH server, run unprivileged on a free
//! port. Linux only, and it needs `sshd` (`apt install openssh-server`).
#![cfg(target_os = "linux")]

use std::path::Path;
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use oryxis_core::models::connection::{AuthMethod, Connection};
use oryxis_mobile::{
    ConnectPrompts, HostAuth, HostDraft, HostKeyDecision, HostKeyPrompt, IdentityDraft, KeyKind, KeyModifiers,
    LoginPrompt, MobileError, MobileVault, ScreenFrame, SessionListener, SnippetDraft, TerminalKey, TerminalSession,
};
use oryxis_vault::VaultStore;

const PASSWORD: &str = "correct horse";

struct Server {
    process: Child,
    port: u16,
    dir: tempfile::TempDir,
}

impl Drop for Server {
    fn drop(&mut self) {
        let _ = self.process.kill();
        let _ = self.process.wait();
    }
}

fn host_key(dir: &Path) {
    let key = dir.join("host_key");
    let _ = std::fs::remove_file(&key);
    let made = Command::new("ssh-keygen").args(["-q", "-t", "ed25519", "-N", "", "-f"]).arg(&key).status();
    assert!(made.expect("ssh-keygen").success());
}

fn spawn(dir: &Path, port: u16) -> Child {
    // sshd refuses to start as root without its privilege separation dir.
    let _ = std::fs::create_dir_all("/run/sshd");
    let mut child = Command::new("/usr/sbin/sshd")
        .args(["-D", "-e", "-f"])
        .arg(dir.join("sshd_config"))
        .stderr(Stdio::null())
        .spawn()
        .expect("sshd (apt install openssh-server)");
    for _ in 0..100 {
        if std::net::TcpStream::connect(("127.0.0.1", port)).is_ok() {
            return child;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    let _ = child.kill();
    let _ = child.wait();
    panic!("sshd did not start");
}

impl Server {
    fn start(authorized: &str) -> Self {
        let dir = tempfile::tempdir().unwrap();
        let port = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
        host_key(dir.path());
        std::fs::write(dir.path().join("authorized_keys"), authorized).unwrap();
        let config = format!(
            "Port {port}\nListenAddress 127.0.0.1\nHostKey {0}/host_key\nAuthorizedKeysFile {0}/authorized_keys\n\
             PidFile none\nStrictModes no\nUsePAM no\nPasswordAuthentication no\nPermitRootLogin yes\n",
            dir.path().display()
        );
        std::fs::write(dir.path().join("sshd_config"), config).unwrap();
        let process = spawn(dir.path(), port);
        Self { process, port, dir }
    }

    /// The same address, answering with another key: what an interception
    /// looks like from the client.
    fn replace_host_key(&mut self) {
        let _ = self.process.kill();
        let _ = self.process.wait();
        host_key(self.dir.path());
        self.process = spawn(self.dir.path(), self.port);
    }
}

fn host(hostname: &str, port: u16) -> HostDraft {
    HostDraft {
        id: None,
        label: " ".into(),
        hostname: hostname.into(),
        port,
        username: None,
        auth: HostAuth::Auto,
        password: None,
        key_id: None,
        identity_id: None,
        group: None,
        jump_hosts: Vec::new(),
    }
}

struct Answer {
    host_key: HostKeyDecision,
    asked: Mutex<Vec<HostKeyPrompt>>,
}

impl Answer {
    fn new(host_key: HostKeyDecision) -> Arc<Self> {
        Arc::new(Self { host_key, asked: Mutex::default() })
    }

    fn asked(&self) -> Vec<HostKeyPrompt> {
        self.asked.lock().unwrap().clone()
    }
}

#[async_trait::async_trait]
impl ConnectPrompts for Answer {
    async fn host_key(&self, prompt: HostKeyPrompt) -> HostKeyDecision {
        self.asked.lock().unwrap().push(prompt);
        self.host_key
    }

    async fn login(&self, _: LoginPrompt) -> Option<Vec<String>> {
        None
    }
}

#[derive(Default)]
struct View {
    updated: tokio::sync::Notify,
    closed: tokio::sync::Notify,
}

impl SessionListener for View {
    fn updated(&self) {
        self.updated.notify_one();
    }

    fn copied(&self, _: String) {}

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
