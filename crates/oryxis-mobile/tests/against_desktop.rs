//! The bridge's remote desktops against real servers, each with a terminal
//! on its screen. Linux only, and it needs `Xtigervnc`, `xterm`, `xrdp`,
//! `openssl` and `sshd` (`apt install tigervnc-standalone-server xterm xrdp
//! openssl openssh-server`).
#![cfg(target_os = "linux")]

mod common;

use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use oryxis_core::models::connection::{Connection, ConnectionProtocol};
use oryxis_core::models::remote_desktop::RemoteQuality;
use oryxis_mobile::{
    ConnectPrompts, DesktopButton, DesktopKind, DesktopListener, DesktopModifiers, DesktopSession, HostAuth,
    HostDraft, HostKeyDecision, HostKeyPrompt, KeyKind, LoginPage, LoginPrompt, MobileError, RemoteDesktop, TerminalKey,
};

use common::phone::Phone;
use common::{host, Server};

/// The terminal's colour, which nothing else on the screen has.
const BACKGROUND: [u8; 4] = [10, 80, 120, 255];
const NONE: DesktopModifiers = DesktopModifiers { ctrl: false, alt: false, shift: false, win: false };

fn free_port() -> u16 {
    std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port()
}

struct Running(Child);

impl Drop for Running {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn run(command: &mut Command) -> Running {
    Running(command.stdout(Stdio::null()).stderr(Stdio::null()).spawn().unwrap_or_else(|e| panic!("{command:?}: {e}")))
}

fn until_open(port: u16) {
    for _ in 0..200 {
        if std::net::TcpStream::connect(("127.0.0.1", port)).is_ok() {
            return;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    panic!("nothing answers on {port}");
}

/// A certificate of its own making, and its key.
fn certificate(dir: &Path, name: &str) -> (PathBuf, PathBuf) {
    let (cert, key) = (dir.join(format!("{name}.crt")), dir.join(format!("{name}.key")));
    let made = Command::new("openssl")
        .args(["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", "/CN=desktop.test"])
        .args(["-out".as_ref(), cert.as_os_str(), "-keyout".as_ref(), key.as_os_str()])
        .stderr(Stdio::null())
        .status();
    assert!(made.unwrap().success());
    (cert, key)
}

/// A desktop of 640x480 with one terminal, which writes the first line it is
/// given to a file and then copies "from the desktop".
struct Desktop {
    port: u16,
    display: String,
    dir: tempfile::TempDir,
    server: Option<Running>,
    terminal: Option<Running>,
}

impl Desktop {
    /// The password, where the security type has one, is "password".
    fn start(security: &str) -> Self {
        static DISPLAY: AtomicU32 = AtomicU32::new(0);
        let display = format!(":{}", 300 + std::process::id() % 5000 * 10 + DISPLAY.fetch_add(1, Ordering::Relaxed));
        let mut desktop =
            Self { port: free_port(), display, dir: tempfile::tempdir().unwrap(), server: None, terminal: None };
        // As the VNC password file holds it.
        std::fs::write(desktop.file("password"), [0xdb, 0xd8, 0x3c, 0xfd, 0x72, 0x7a, 0x14, 0x58]).unwrap();
        desktop.serve(security, "first");
        desktop
    }

    fn file(&self, name: &str) -> PathBuf {
        self.dir.path().join(name)
    }

    /// Start the server (again), with the certificate of that name.
    fn serve(&mut self, security: &str, name: &str) {
        (self.terminal, self.server) = (None, None);
        let mut command = Command::new("Xtigervnc");
        command
            .arg(&self.display)
            .args(["-rfbport", &self.port.to_string(), "-SecurityTypes", security])
            .args(["-geometry", "640x480", "-depth", "24", "-localhost", "-nolisten", "tcp"])
            // Each refused certificate counts as a failure.
            .args(["-BlacklistThreshold", "100"])
            .args(["-PasswordFile".as_ref(), self.file("password").as_os_str()]);
        if security.starts_with("X509") {
            let (cert, key) = certificate(self.dir.path(), name);
            command.args(["-X509Cert".as_ref(), cert.as_os_str(), "-X509Key".as_ref(), key.as_os_str()]);
        }
        self.server = Some(run(&mut command));
        until_open(self.port);
        let script = format!(
            "read line; echo \"$line\" > '{}'; printf '\\033]52;c;ZnJvbSB0aGUgZGVza3RvcA==\\007'; sleep 600",
            self.file("line").display()
        );
        let terminal = ["-geometry", "200x60+0+0", "-bg", "#0a5078", "-fg", "white", "-b", "0", "-xrm"];
        self.terminal = Some(run(Command::new("xterm")
            .args(["-display", &self.display])
            .args(terminal)
            .args(["*allowWindowOps: true", "-xrm", "*disallowedWindowOps:", "-e", "sh", "-c", &script])));
    }

    /// The line the terminal got.
    async fn line(&self) -> String {
        for _ in 0..200 {
            if let Ok(line) = std::fs::read_to_string(self.file("line")) && line.ends_with('\n') {
                return line.trim_end().to_owned();
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        panic!("the terminal got no line");
    }
}

/// The person, and what the session told them.
struct Person {
    decision: HostKeyDecision,
    without_encryption: bool,
    login: Vec<String>,
    asked: Mutex<Vec<HostKeyPrompt>>,
    logins: Mutex<Vec<LoginPrompt>>,
    asked_unencrypted: AtomicBool,
    copied: Mutex<Vec<String>>,
    lost: AtomicBool,
    back: AtomicBool,
    closed: Mutex<Option<Option<String>>>,
    news: tokio::sync::Notify,
}

impl Person {
    fn new(decision: HostKeyDecision, without_encryption: bool, login: &[&str]) -> Arc<Self> {
        Arc::new(Self {
            decision,
            without_encryption,
            login: login.iter().map(|s| s.to_string()).collect(),
            asked: Mutex::default(),
            logins: Mutex::default(),
            asked_unencrypted: AtomicBool::default(),
            copied: Mutex::default(),
            lost: AtomicBool::default(),
            back: AtomicBool::default(),
            closed: Mutex::default(),
            news: tokio::sync::Notify::new(),
        })
    }

    /// Nobody who agrees to anything.
    fn wary() -> Arc<Self> {
        Self::new(HostKeyDecision::Reject, false, &[])
    }

    fn asked(&self) -> Vec<HostKeyPrompt> {
        self.asked.lock().unwrap().clone()
    }

    async fn until(&self, what: &str, mut done: impl FnMut() -> bool) {
        let waiting = async {
            while !done() {
                let _ = tokio::time::timeout(Duration::from_millis(200), self.news.notified()).await;
            }
        };
        if tokio::time::timeout(Duration::from_secs(30), waiting).await.is_err() {
            panic!("{what}: never. Closed: {:?}", self.closed.lock().unwrap());
        }
    }
}

#[async_trait::async_trait]
impl ConnectPrompts for Person {
    async fn host_key(&self, prompt: HostKeyPrompt) -> HostKeyDecision {
        self.asked.lock().unwrap().push(prompt);
        self.decision
    }

    async fn login(&self, prompt: LoginPrompt) -> Option<Vec<String>> {
        self.logins.lock().unwrap().push(prompt);
        (!self.login.is_empty()).then(|| self.login.clone())
    }

    async fn login_page(&self, _: LoginPage) {}
}

#[async_trait::async_trait]
impl DesktopListener for Person {
    async fn unencrypted(&self) -> bool {
        self.asked_unencrypted.store(true, Ordering::Relaxed);
        self.without_encryption
    }

    fn updated(&self) {
        self.news.notify_one();
    }

    fn copied(&self, text: String) {
        self.copied.lock().unwrap().push(text);
        self.news.notify_one();
    }

    fn reconnecting(&self, lost: bool) {
        if lost { &self.lost } else { &self.back }.store(true, Ordering::Relaxed);
        self.news.notify_one();
    }

    fn relative_pointer(&self, _: bool) {}

    fn closed(&self, reason: Option<String>) {
        *self.closed.lock().unwrap() = Some(reason);
        self.news.notify_one();
    }
}

/// The picture as the app keeps it: only what changed is read.
#[derive(Default)]
struct Picture {
    size: (usize, usize),
    pixels: Vec<u8>,
}

impl Picture {
    fn read(&mut self, session: &DesktopSession) {
        let changes = session.changes(self.pixels.is_empty());
        let size = (usize::from(changes.width), usize::from(changes.height));
        if self.size != size {
            (self.size, self.pixels) = (size, vec![0; size.0 * size.1 * 4]);
        }
        for tile in changes.tiles {
            let pixels = session.tile(tile);
            for (row, line) in pixels.chunks(usize::from(tile.width) * 4).enumerate() {
                let at = ((usize::from(tile.y) + row) * size.0 + usize::from(tile.x)) * 4;
                self.pixels[at..at + line.len()].copy_from_slice(line);
            }
        }
    }

    fn is_mostly(&self, colour: [u8; 4]) -> bool {
        let of_it = self.pixels.chunks(4).filter(|p| **p == colour).count();
        of_it > self.size.0 * self.size.1 / 2
    }
}

async fn shows_the_terminal(person: &Person, session: &DesktopSession) -> Picture {
    let mut picture = Picture::default();
    person
        .until("the terminal in the picture", || {
            picture.read(session);
            picture.is_mostly(BACKGROUND)
        })
        .await;
    picture
}

fn desktop(kind: DesktopKind, gateway_id: Option<String>) -> Option<RemoteDesktop> {
    Some(RemoteDesktop { kind, gateway_id, clipboard: true, view_only: false })
}

fn draft(port: u16, password: Option<&str>) -> HostDraft {
    HostDraft {
        label: "desktop".into(),
        password: password.map(Into::into),
        desktop: desktop(DesktopKind::Vnc, None),
        ..host("127.0.0.1", port)
    }
}

async fn open(phone: &Phone, host: &str, person: &Arc<Person>) -> Result<Arc<DesktopSession>, MobileError> {
    let opening = phone.vault.open_desktop(host.into(), 800, 600, 100, person.clone(), person.clone());
    tokio::time::timeout(Duration::from_secs(60), opening).await.expect("an end to the dial")
}

fn refusal(opened: Result<Arc<DesktopSession>, MobileError>) -> String {
    match opened {
        Ok(_) => panic!("it opened"),
        Err(e) => e.to_string(),
    }
}

fn refused_for(why: &str, opened: Result<Arc<DesktopSession>, MobileError>) {
    let said = refusal(opened);
    assert!(said.contains(why), "{said}");
}

/// Type a line with a mistake taken back by a shortcut, and see it arrive.
async fn types(session: &DesktopSession, desktop: &Desktop) {
    session.move_to(200, 200);
    // The keyboard follows the pointer there, a moment later over xrdp.
    tokio::time::sleep(Duration::from_millis(500)).await;
    session.text("wrong".into(), NONE);
    session.text("u".into(), DesktopModifiers { ctrl: true, ..NONE });
    session.text("Right (A+B)?".into(), NONE);
    session.key(TerminalKey::Backspace, NONE);
    session.key(TerminalKey::Enter, NONE);
    assert_eq!(desktop.line().await, "Right (A+B)");
}

#[tokio::test]
async fn a_picture_input_and_a_pinned_certificate() {
    let mut server = Desktop::start("X509Vnc");
    let phone = Phone::with_vault();
    let id = phone.vault.save_host(draft(server.port, None)).unwrap();

    let refused = Person::new(HostKeyDecision::Reject, false, &["password"]);
    refused_for("certificate", open(&phone, &id, &refused).await);

    let person = Person::new(HostKeyDecision::Trust, false, &["password"]);
    let session = open(&phone, &id, &person).await.unwrap();
    assert_eq!(person.asked().len(), 1);
    assert_eq!(person.asked()[0].key_type, "TLS certificate");
    assert_eq!(person.asked()[0].previous_fingerprint, None);
    assert_eq!(person.logins.lock().unwrap().len(), 1);
    assert!(!person.asked_unencrypted.load(Ordering::Relaxed));
    assert_eq!(shows_the_terminal(&person, &session).await.size, (640, 480));
    types(&session, &server).await;
    person.until("the copied text", || *person.copied.lock().unwrap() == ["from the desktop"]).await;

    assert!(session.changes(true).resizable);
    session.resize(800, 600, 100);
    person.until("the new size", || (session.changes(false).width, session.changes(false).height) == (800, 600)).await;
    session.disconnect();
    person.until("the end", || *person.closed.lock().unwrap() == Some(None)).await;

    // The same certificate asks no more; another one is refused, whatever
    // is answered, until the first is forgotten.
    server.serve("X509Vnc", "first");
    let changed = Person::new(HostKeyDecision::Trust, false, &["password"]);
    refused_for("certificate", open(&phone, &id, &changed).await);
    assert_eq!(changed.asked()[0].previous_fingerprint.as_ref(), Some(&person.asked()[0].fingerprint));
    let known = phone.vault.known_servers().unwrap();
    assert_eq!((known.len(), &known[0].fingerprint), (1, &person.asked()[0].fingerprint));

    // Nor does a pinned server fall back to a connection without TLS.
    server.serve("VncAuth", "");
    let downgraded = Person::new(HostKeyDecision::Trust, true, &["password"]);
    refused_for("no longer", open(&phone, &id, &downgraded).await);
    assert!(!downgraded.asked_unencrypted.load(Ordering::Relaxed));

    server.serve("X509Vnc", "third");
    phone.vault.forget_server(known[0].id.clone()).unwrap();
    let again = Person::new(HostKeyDecision::Trust, false, &["password"]);
    open(&phone, &id, &again).await.unwrap().disconnect();
    let quiet = Person::new(HostKeyDecision::Reject, false, &["password"]);
    open(&phone, &id, &quiet).await.unwrap().disconnect();
    assert!(quiet.asked().is_empty());
}

#[tokio::test]
async fn an_unencrypted_server_is_agreed_to_first() {
    let server = Desktop::start("VncAuth");
    let phone = Phone::with_vault();
    let id = phone.vault.save_host(draft(server.port, Some("password"))).unwrap();

    let wary = Person::wary();
    refused_for("not be encrypted", open(&phone, &id, &wary).await);
    assert!(wary.asked_unencrypted.load(Ordering::Relaxed));

    let person = Person::new(HostKeyDecision::Reject, true, &[]);
    let session = open(&phone, &id, &person).await.unwrap();
    shows_the_terminal(&person, &session).await;
    // The middle button pastes what was offered.
    session.offer_text("from the phone".into());
    session.move_to(200, 200);
    tokio::time::sleep(Duration::from_millis(500)).await;
    session.button(DesktopButton::Middle, true);
    session.button(DesktopButton::Middle, false);
    tokio::time::sleep(Duration::from_millis(500)).await;
    session.key(TerminalKey::Enter, NONE);
    assert_eq!(server.line().await, "from the phone");
    // The server goes away for good.
    drop(server);
    person.until("the loss", || person.lost.load(Ordering::Relaxed) || person.closed.lock().unwrap().is_some()).await;
    session.disconnect();
    person.until("the end", || person.closed.lock().unwrap().is_some()).await;

    let wrong = Desktop::start("VncAuth");
    let id = phone.vault.save_host(draft(wrong.port, Some("else"))).unwrap();
    refusal(open(&phone, &id, &Person::new(HostKeyDecision::Reject, true, &[])).await);
}

#[tokio::test]
async fn through_an_ssh_host_and_back_after_a_loss() {
    let desktop_server = Desktop::start("VncAuth");
    let phone = Phone::with_vault();
    let key = phone.vault.generate_key("phone".into(), KeyKind::Ed25519).unwrap();
    let ssh = Server::start(&phone.vault.keys().unwrap()[0].public_key);
    let user = String::from_utf8(Command::new("whoami").output().unwrap().stdout).unwrap();
    let gateway = phone
        .vault
        .save_host(HostDraft {
            label: "gateway".into(),
            username: Some(user.trim().into()),
            auth: HostAuth::Key,
            key_id: Some(key),
            ..host("127.0.0.1", ssh.port)
        })
        .unwrap();
    let tunnelled =
        HostDraft { desktop: desktop(DesktopKind::Vnc, Some(gateway.clone())), ..draft(desktop_server.port, Some("password")) };
    let id = phone.vault.save_host(tunnelled).unwrap();

    refusal(open(&phone, &id, &Person::wary()).await);
    // Once: the way back after a loss still knows the answer.
    let person = Person::new(HostKeyDecision::Once, false, &[]);
    let session = open(&phone, &id, &person).await.unwrap();
    assert!(!person.asked_unencrypted.load(Ordering::Relaxed), "it is inside SSH");
    assert_eq!(person.asked().len(), 1);
    shows_the_terminal(&person, &session).await;

    ssh.cut();
    person.until("the loss", || person.lost.load(Ordering::Relaxed)).await;
    person.until("the way back", || person.back.load(Ordering::Relaxed)).await;
    assert_eq!(person.asked().len(), 1);
    types(&session, &desktop_server).await;
    session.disconnect();
    person.until("the end", || *person.closed.lock().unwrap() == Some(None)).await;

    // Without its SSH host it is not dialled directly.
    phone.vault.delete_host(gateway).unwrap();
    let direct = Person::new(HostKeyDecision::Trust, true, &[]);
    refusal(open(&phone, &id, &direct).await);
    assert!(!direct.asked_unencrypted.load(Ordering::Relaxed));
}

/// xrdp, showing the VNC desktop.
fn xrdp(desktop: &Desktop) -> (Running, u16) {
    let port = free_port();
    let (cert, key) = certificate(desktop.dir.path(), "rdp");
    let config = format!(
        "[Globals]\nini_version=1\nfork=false\nport=tcp://127.0.0.1:{port}\nsecurity_layer=tls\n\
         certificate={}\nkey_file={}\nssl_protocols=TLSv1.2, TLSv1.3\nautorun=vnc\nmax_bpp=32\n\
         bitmap_compression=true\nbulk_compression=true\nnew_cursors=true\nallow_channels=true\n\
         [Logging]\nLogFile={}\nLogLevel=INFO\nEnableSyslog=false\n[Channels]\ncliprdr=true\n\
         [vnc]\nname=vnc\nlib=libvnc.so\nip=127.0.0.1\nport={}\nusername=na\npassword=password\n",
        cert.display(),
        key.display(),
        desktop.file("xrdp.log").display(),
        desktop.port
    );
    let file = desktop.file("xrdp.ini");
    std::fs::write(&file, config).unwrap();
    let running = run(Command::new("xrdp").arg("--nodaemon").arg("--config").arg(&file));
    until_open(port);
    (running, port)
}

#[tokio::test]
async fn rdp_shows_a_picture_and_takes_input() {
    let desktop_server = Desktop::start("VncAuth");
    let (_server, port) = xrdp(&desktop_server);
    let phone = Phone::with_vault();
    let rdp = HostDraft { desktop: desktop(DesktopKind::Rdp, None), ..draft(port, None) };
    let id = phone.vault.save_host(rdp).unwrap();

    let nobody = Person::new(HostKeyDecision::Trust, false, &[]);
    refusal(open(&phone, &id, &nobody).await);
    assert_eq!(nobody.logins.lock().unwrap()[0].fields.len(), 2, "a username and a password");

    let person = Person::new(HostKeyDecision::Trust, false, &["me", "secret"]);
    let session = open(&phone, &id, &person).await.unwrap();
    assert_eq!(person.asked().len(), 1);
    // xrdp's own window first, where Enter is "OK".
    let mut picture = Picture::default();
    person
        .until("xrdp's window", || {
            picture.read(&session);
            picture.is_mostly([0, 0x9c, 0xb5, 255])
        })
        .await;
    assert_eq!(picture.size, (800, 600));
    session.key(TerminalKey::Enter, NONE);
    shows_the_terminal(&person, &session).await;
    types(&session, &desktop_server).await;
    session.disconnect();
    person.until("the end", || *person.closed.lock().unwrap() == Some(None)).await;

    let quiet = Person::new(HostKeyDecision::Reject, false, &["me", "secret"]);
    open(&phone, &id, &quiet).await.unwrap().disconnect();
    assert!(quiet.asked().is_empty());
}

#[tokio::test]
async fn an_edit_keeps_what_the_phone_does_not_show() {
    let phone = Phone::with_vault();
    let mut made = Connection::new("office", "10.0.0.7");
    made.protocol = ConnectionProtocol::RemoteDesktop;
    made.rd_options.set_quality(RemoteQuality::Low);
    made.rd_options.set_shared(false);
    phone.store().save_connection(&made, Some("secret")).unwrap();

    let shown = phone.vault.hosts().unwrap().remove(0);
    let was = shown.desktop.unwrap();
    assert_eq!((was.kind, was.view_only, shown.supported), (DesktopKind::Rdp, false, false));
    let edited = HostDraft {
        id: Some(shown.id),
        label: "office".into(),
        desktop: Some(RemoteDesktop { view_only: true, kind: DesktopKind::Vnc, ..was }),
        ..host("10.0.0.7", 5901)
    };
    // One that does not speak of a desktop leaves it one.
    for draft in [edited.clone(), HostDraft { desktop: None, ..edited }] {
        phone.vault.save_host(draft).unwrap();
        let kept = phone.store().list_connections().unwrap().remove(0);
        assert_eq!(kept.protocol, ConnectionProtocol::RemoteDesktop);
        assert_eq!((kept.rd_options.quality(), kept.rd_options.shared()), (RemoteQuality::Low, false));
        assert!(kept.rd_options.view_only());
    }
    assert_eq!(phone.password_of("office").as_deref(), Some("secret"));
}
