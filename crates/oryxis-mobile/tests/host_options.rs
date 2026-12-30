//! What a host has besides its address and login, against a real server.
#![cfg(target_os = "linux")]

mod common;

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::Path;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use base64::Engine;
use common::{host, Answer, Server};
use oryxis_core::models::connection::{Connection, ProxyConfig, ProxyType};
use oryxis_core::models::snippet::SnippetStep;
use oryxis_core::models::{ProxyIdentity, Snippet};
use oryxis_mobile::{
    EnvironmentVariable, Host, HostDraft, HostKeyDecision, HostOptions, HostProxy, KeyKind, MobileError,
    MobileVault, ProxyKind, SessionListener, TerminalSession,
};
use oryxis_vault::VaultStore;

const PASSWORD: &str = "correct horse";

struct View(tokio::sync::Notify);

impl SessionListener for View {
    fn updated(&self) {
        self.0.notify_one();
    }

    fn copied(&self, _: String) {}
    fn recognized(&self) {}
    fn closed(&self) {}
}

fn text_of(session: &TerminalSession) -> String {
    let frame = session.frame();
    let chars: Vec<char> = frame
        .cells
        .chunks(12)
        .map(|c| char::from_u32(u32::from_le_bytes(c[..4].try_into().unwrap()) & 0x1f_ffff).unwrap())
        .collect();
    chars.chunks(frame.cols.into()).map(|row| row.iter().collect::<String>().trim_end().to_owned() + "\n").collect()
}

/// Open a shell and wait until `text` is on its screen.
async fn shell_shows(vault: &MobileVault, id: &str, text: &str) {
    let view = Arc::new(View(tokio::sync::Notify::new()));
    let trust = Answer::new(HostKeyDecision::Trust);
    let session = vault.connect(id.into(), 100, 30, trust, view.clone()).await.unwrap();
    let seen = async {
        while !text_of(&session).contains(text) {
            view.0.notified().await;
        }
    };
    if tokio::time::timeout(Duration::from_secs(20), seen).await.is_err() {
        panic!("{text:?} never showed:\n{}", text_of(&session));
    }
    session.disconnect();
}

/// A server, and a vault and a draft of a host that logs in to it.
fn vault_on(path: &Path) -> (Server, Arc<MobileVault>, HostDraft) {
    let vault = MobileVault::open(path.display().to_string()).unwrap();
    vault.create(PASSWORD.into()).unwrap();
    let key = vault.generate_key("phone".into(), KeyKind::Ed25519).unwrap();
    let server = Server::start(&vault.keys().unwrap()[0].public_key);
    let user = std::process::Command::new("whoami").output().unwrap().stdout;
    let draft = HostDraft {
        label: "server".into(),
        username: Some(String::from_utf8(user).unwrap().trim().into()),
        key_id: Some(key),
        ..host("127.0.0.1", server.port)
    };
    (server, vault, draft)
}

/// The same file, as a desktop reads it.
fn store(path: &Path) -> VaultStore {
    let mut store = VaultStore::open(path).unwrap();
    store.unlock(PASSWORD).unwrap();
    store
}

fn only(vault: &MobileVault) -> Host {
    vault.hosts().unwrap().remove(0)
}

/// What the app's editor sends for a host it did not change.
fn unchanged(shown: &Host) -> HostDraft {
    HostDraft {
        id: Some(shown.id.clone()),
        label: shown.label.clone(),
        username: shown.username.clone(),
        auth: shown.auth,
        options: Some(shown.options.clone()),
        ..host(&shown.hostname, shown.port)
    }
}

#[tokio::test]
async fn a_shell_starts_with_the_hosts_options() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("vault.db");
    let (_server, vault, draft) = vault_on(&path);
    let public = dir.path().join("key.pub");
    std::fs::write(&public, &vault.keys().unwrap()[0].public_key).unwrap();
    // `-T` has the agent sign, and checks what it signed.
    let command = format!("clear; echo is-$ORYXIS_TEST; ssh-add -T {} && echo signed-$((1+1))", public.display());
    let options = HostOptions {
        startup_command: Some(command),
        environment: vec![
            EnvironmentVariable { name: " ORYXIS_TEST ".into(), value: "set here".into() },
            EnvironmentVariable { name: " ".into(), value: "unfinished".into() },
        ],
        agent_forwarding: true,
        keepalive: Some(0),
        ..Default::default()
    };
    let id = vault.save_host(HostDraft { options: Some(options.clone()), ..draft.clone() }).unwrap();
    let saved = |options: HostOptions| HostDraft { id: Some(id.clone()), options: Some(options), ..draft.clone() };
    shell_shows(&vault, &id, "is-set here\nsigned-2").await;

    let off = HostOptions {
        agent_forwarding: false,
        startup_command: Some("SSH_AUTH_SOCK=${SSH_AUTH_SOCK:-none}; echo agent-$SSH_AUTH_SOCK".into()),
        ..options.clone()
    };
    vault.save_host(saved(off)).unwrap();
    shell_shows(&vault, &id, "agent-none").await;

    // A snippet is looked up when the shell opens; one of several steps is
    // told, not run.
    let store = store(&path);
    let mut snippet = Snippet::new("hello", "echo from-$((40+2))");
    store.save_snippet(&snippet).unwrap();
    vault.save_host(saved(HostOptions { startup_snippet: Some(snippet.id.to_string()), ..options })).unwrap();
    assert_eq!(only(&vault).options.startup_command, None);
    shell_shows(&vault, &id, "\nfrom-42").await;
    snippet.set_actions(vec![SnippetStep::Command { text: "one".into() }, SnippetStep::Command { text: "two".into() }]);
    store.save_snippet(&snippet).unwrap();
    shell_shows(&vault, &id, "The startup snippet has several steps").await;

    let bad = EnvironmentVariable { name: "A=B".into(), value: String::new() };
    let bad = HostOptions { environment: vec![bad], ..Default::default() };
    assert!(matches!(vault.save_host(saved(bad)), Err(MobileError::Invalid(_))));
}

#[test]
fn what_the_phone_does_not_show_survives_an_edit() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("vault.db");
    let mut desktop = VaultStore::open(&path).unwrap();
    desktop.set_master_password(PASSWORD).unwrap();
    let mut conn = Connection::new("server", "10.0.0.1");
    conn.tags = vec!["prod".into()];
    conn.notes = Some("in the basement".into());
    conn.color = Some("#112233".into());
    conn.custom_icon = Some("debian".into());
    conn.x11_forwarding = true;
    conn.monitor_disks = Some(vec!["/data".into()]);
    conn.terminal_type = Some("linux".into());
    conn.encoding = Some("Big5".into());
    conn.ciphers = Some(vec!["aes256-cbc".into()]);
    conn.mcp_enabled = true;
    conn.keepalive_interval = Some(7);
    conn.mac_address = Some("AA:BB:CC:DD:EE:FF".into());
    conn.terminal_theme = Some("Dracula".into());
    conn.proxy = Some(ProxyConfig {
        proxy_type: ProxyType::Command("cloudflared access %h".into()),
        host: String::new(),
        port: 0,
        username: None,
        password: None,
    });
    desktop.save_connection(&conn, Some("hunter2")).unwrap();
    desktop.set_connection_totp_secret(&conn.id, Some("JBSWY3DPEHPK3PXP")).unwrap();
    let before = serde_json::to_value(desktop.list_connections().unwrap().remove(0)).unwrap();

    let vault = MobileVault::open(path.display().to_string()).unwrap();
    vault.unlock(PASSWORD.into()).unwrap();
    let shown = only(&vault);
    assert_eq!(shown.options.color, Some(0x112233));
    assert_eq!(shown.options.proxy.as_ref().unwrap().kind, ProxyKind::Command);
    let same = |label: &str| {
        let after = serde_json::to_value(desktop.list_connections().unwrap().remove(0)).unwrap();
        let mut expected = before.clone();
        expected["label"] = label.into();
        expected["updated_at"] = after["updated_at"].clone();
        assert_eq!(after, expected);
    };
    vault.save_host(HostDraft { label: "renamed".into(), ..unchanged(&shown) }).unwrap();
    same("renamed");
    // An editor that knows nothing of the options leaves them be, too.
    vault.save_host(HostDraft { label: "again".into(), options: None, ..unchanged(&shown) }).unwrap();
    same("again");
    assert_eq!(desktop.get_connection_password(&conn.id).unwrap().as_deref(), Some("hunter2"));
    assert!(desktop.get_connection_totp_secret(&conn.id).unwrap().is_some());

    // The program is not run, and cannot be made up here.
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let no = runtime.block_on(vault.run_command(shown.id.clone(), "true".into(), Answer::new(HostKeyDecision::Once)));
    assert!(matches!(no, Err(MobileError::Invalid(why)) if why.contains("program")));
    let made_up = HostOptions { proxy: shown.options.proxy.clone(), ..Default::default() };
    let made_up = HostDraft { options: Some(made_up), ..host("10.0.0.2", 22) };
    assert!(matches!(vault.save_host(made_up), Err(MobileError::Invalid(_))));

    let tags = vec![" a ".into(), "A".into(), String::new()];
    let gone = HostOptions { proxy: None, color: None, tags, ..shown.options.clone() };
    vault.save_host(HostDraft { options: Some(gone), ..unchanged(&shown) }).unwrap();
    let after = only(&vault).options;
    assert_eq!((after.proxy, after.color, after.tags), (None, None, vec!["a".to_owned()]));
}

/// An HTTP proxy that lets one name and password through, and notes for
/// which address it was asked.
fn http_proxy(asked: Arc<Mutex<Vec<String>>>) -> u16 {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let login = base64::engine::general_purpose::STANDARD.encode("me:sesame");
    std::thread::spawn(move || {
        for client in listener.incoming() {
            let mut client = client.unwrap();
            let mut head = Vec::new();
            let mut byte = [0];
            while !head.ends_with(b"\r\n\r\n") && client.read(&mut byte).unwrap_or(0) == 1 {
                head.push(byte[0]);
            }
            let head = String::from_utf8(head).unwrap();
            if !head.contains(&format!("Basic {login}")) {
                let _ = client.write_all(b"HTTP/1.1 407 No\r\n\r\n");
                continue;
            }
            let target = head.split(' ').nth(1).unwrap().to_owned();
            let server = TcpStream::connect(&target).unwrap();
            asked.lock().unwrap().push(target);
            client.write_all(b"HTTP/1.1 200 OK\r\n\r\n").unwrap();
            let back = (server.try_clone().unwrap(), client.try_clone().unwrap());
            for (mut from, mut to) in [(client, server), back] {
                std::thread::spawn(move || std::io::copy(&mut from, &mut to));
            }
        }
    });
    port
}

#[tokio::test]
async fn a_host_is_reached_through_its_proxy() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("vault.db");
    let (server, vault, draft) = vault_on(&path);
    let asked = Arc::new(Mutex::new(Vec::new()));
    let proxy = HostProxy {
        kind: ProxyKind::Http,
        address: "127.0.0.1".into(),
        port: http_proxy(asked.clone()),
        username: Some("me".into()),
        has_password: false,
    };
    let through = |proxy: &HostProxy| Some(HostOptions { proxy: Some(proxy.clone()), ..Default::default() });
    let run = |id: String| vault.run_command(id, "echo there".into(), Answer::new(HostKeyDecision::Trust));
    let wrong = HostDraft { options: through(&proxy), proxy_password: Some("wrong".into()), ..draft };
    let id = vault.save_host(wrong.clone()).unwrap();
    assert!(run(id.clone()).await.is_err());
    let right = HostDraft { id: Some(id.clone()), proxy_password: Some("sesame".into()), ..wrong };
    vault.save_host(right.clone()).unwrap();
    assert_eq!(run(id.clone()).await.unwrap().stdout, "there\n");
    // The password stays when the editor does not name it, sealed.
    vault.save_host(HostDraft { proxy_password: None, ..right.clone() }).unwrap();
    assert!(only(&vault).options.proxy.unwrap().has_password);
    assert_eq!(run(id.clone()).await.unwrap().stdout, "there\n");
    let target = format!("127.0.0.1:{}", server.port);
    assert_eq!(asked.lock().unwrap().as_slice(), [target.clone(), target]);
    let bytes = std::fs::read(&path).unwrap();
    assert!(!bytes.windows(6).any(|w| w == b"sesame"));

    let empty = HostProxy { address: " ".into(), ..proxy.clone() };
    let empty = HostDraft { options: through(&empty), ..right.clone() };
    assert!(matches!(vault.save_host(empty), Err(MobileError::Invalid(_))));

    // One that hosts share, made on a desktop. The host's own is gone then,
    // and its password with it.
    let desktop = store(&path);
    let mut shared = ProxyIdentity::new("office");
    shared.proxy_type = ProxyType::Http;
    shared.host = "127.0.0.1".into();
    shared.port = proxy.port;
    shared.username = Some("me".into());
    desktop.save_proxy_identity(&shared, Some("sesame")).unwrap();
    let saved = vault.proxies().unwrap().remove(0);
    assert_eq!((saved.label.as_str(), saved.kind), ("office", ProxyKind::Http));
    let shared = HostOptions { saved_proxy: Some(saved.id), proxy: Some(proxy), ..Default::default() };
    vault.save_host(HostDraft { options: Some(shared), proxy_password: None, ..right }).unwrap();
    assert_eq!(run(id.clone()).await.unwrap().stdout, "there\n");
    assert_eq!(asked.lock().unwrap().len(), 3);
    assert_eq!(only(&vault).options.proxy, None);
    assert_eq!(desktop.get_proxy_password(&id.parse().unwrap()).unwrap(), None);
}
