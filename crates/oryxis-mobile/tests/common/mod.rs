//! What the tests share. Each test file uses a part of it.
#![allow(dead_code)]

pub mod github;
pub mod phone;
pub mod service;
pub mod view;

use std::path::Path;
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use oryxis_mobile::{ConnectPrompts, HostAuth, HostDraft, HostKeyDecision, HostKeyPrompt, LoginPage, LoginPrompt};

pub struct Server {
    process: Child,
    pub port: u16,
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
    pub fn start(authorized: &str) -> Self {
        Self::start_with(authorized, "")
    }

    /// `options` are more lines for its configuration.
    pub fn start_with(authorized: &str, options: &str) -> Self {
        let dir = tempfile::tempdir().unwrap();
        let port = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
        host_key(dir.path());
        std::fs::write(dir.path().join("authorized_keys"), authorized).unwrap();
        let config = format!(
            "Port {port}\nListenAddress 127.0.0.1\nHostKey {0}/host_key\nAuthorizedKeysFile {0}/authorized_keys\n\
             PidFile none\nStrictModes no\nUsePAM no\nPasswordAuthentication no\nPermitRootLogin yes\n\
             AcceptEnv ORYXIS_*\n\
             Subsystem sftp internal-sftp\n{options}\n",
            dir.path().display()
        );
        std::fs::write(dir.path().join("sshd_config"), config).unwrap();
        let process = spawn(dir.path(), port);
        Self { process, port, dir }
    }

    /// End every connection, as a lost network does: the processes that
    /// serve them are children of the one that listens.
    pub fn cut(&self) {
        let _ = Command::new("pkill").arg("-P").arg(self.process.id().to_string()).status();
    }

    /// The same address, answering with another key: what an interception
    /// looks like from the client.
    pub fn replace_host_key(&mut self) {
        let _ = self.process.kill();
        let _ = self.process.wait();
        host_key(self.dir.path());
        self.process = spawn(self.dir.path(), self.port);
    }
}

pub fn host(hostname: &str, port: u16) -> HostDraft {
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
        options: None,
        proxy_password: None,
        protocol: None,
        mosh: None,
        telnet: None,
        desktop: None,
    }
}

pub struct Answer {
    host_key: HostKeyDecision,
    asked: Mutex<Vec<HostKeyPrompt>>,
}

impl Answer {
    pub fn new(host_key: HostKeyDecision) -> Arc<Self> {
        Arc::new(Self { host_key, asked: Mutex::default() })
    }

    pub fn asked(&self) -> Vec<HostKeyPrompt> {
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

    async fn login_page(&self, _: LoginPage) {}
}
