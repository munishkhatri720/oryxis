//! Terminal themes, an `ssh_config` and snippets with variables, as a
//! desktop has them.
#![cfg(target_os = "linux")]

mod common;

use std::path::Path;
use std::sync::Arc;

use common::{host, Answer, Server};
use oryxis_core::models::custom_terminal_theme::CustomTerminalTheme;
use oryxis_mobile::{
    fill_snippet, standard_terminal_colors, HostDraft, HostKeyDecision, HostOptions, KeyKind, MobileVault, ProxyKind,
    ScreenCursorShape, SessionListener, SnippetDraft, SnippetVariable,
};
use oryxis_vault::VaultStore;

const PASSWORD: &str = "correct horse";

struct Nobody;

impl SessionListener for Nobody {
    fn updated(&self) {}
    fn copied(&self, _: String) {}
    fn recognized(&self) {}
    fn closed(&self) {}
}

fn vault(path: &Path) -> Arc<MobileVault> {
    let vault = MobileVault::open(path.display().to_string()).unwrap();
    vault.create(PASSWORD.into()).unwrap();
    vault
}

#[tokio::test]
async fn a_shell_wears_its_hosts_theme_or_the_chosen_one() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("vault.db");
    let vault = vault(&path);
    let mut desktop = VaultStore::open(&path).unwrap();
    desktop.unlock(PASSWORD).unwrap();
    // The user's own wins over a built-in one of the same name.
    let mut own = CustomTerminalTheme::new_default("Nord".into());
    own.background = "#010203".into();
    desktop.save_custom_terminal_theme(&own).unwrap();
    let mut broken = CustomTerminalTheme::new_default("Broken".into());
    broken.cursor = "red".into();
    desktop.save_custom_terminal_theme(&broken).unwrap();

    let themes = vault.terminal_themes().unwrap();
    assert!(themes.len() > 30);
    assert_eq!((themes[0].name.as_str(), themes[0].background), ("Nord", 0xff01_0203));
    assert_eq!(themes.iter().filter(|t| t.name == "Nord").count(), 1);
    assert!(themes.iter().all(|t| t.ansi.len() == 16 && t.name != "Broken"));
    let light = themes.iter().find(|t| t.name == "GitHub Light").unwrap().clone();

    let key = vault.generate_key("phone".into(), KeyKind::Ed25519).unwrap();
    let server = Server::start(&vault.keys().unwrap()[0].public_key);
    let user = std::process::Command::new("whoami").output().unwrap().stdout;
    let draft = HostDraft {
        label: "server".into(),
        username: Some(String::from_utf8(user).unwrap().trim().into()),
        key_id: Some(key),
        ..host("127.0.0.1", server.port)
    };
    let id = vault.save_host(draft.clone()).unwrap();
    let open = || vault.connect(id.clone(), 80, 24, Answer::new(HostKeyDecision::Trust), Arc::new(Nobody));
    let shell = open().await.unwrap();
    assert_eq!(shell.frame().background, standard_terminal_colors().background);
    shell.set_look(light.clone(), ScreenCursorShape::Bar);
    assert_eq!(shell.frame().background, light.background);
    assert_eq!(shell.frame().cursor.unwrap().shape, ScreenCursorShape::Bar);

    let options = HostOptions { terminal_theme: Some("Nord".into()), ..Default::default() };
    vault.save_host(HostDraft { id: Some(id.clone()), options: Some(options), ..draft }).unwrap();
    let shell = open().await.unwrap();
    assert_eq!(shell.frame().background, 0xff01_0203);
    // The host's own colours stay, whatever is chosen for the others.
    shell.set_look(light, ScreenCursorShape::Underline);
    let frame = shell.frame();
    assert_eq!((frame.background, frame.cursor.unwrap().shape), (0xff01_0203, ScreenCursorShape::Underline));
    assert!(vault.hosts().unwrap()[0].last_used.is_some());
}

#[test]
fn hosts_come_from_an_ssh_config() {
    let dir = tempfile::tempdir().unwrap();
    let vault = vault(&dir.path().join("vault.db"));
    let key = vault.generate_key("phone".into(), KeyKind::Ed25519).unwrap();
    vault.save_host(HostDraft { label: "old".into(), ..host("old.example.org", 22) }).unwrap();
    let text = "\
Host *
    User everybody
Host bastion
    HostName bastion.example.org
    User admin
    Port 2222
    IdentityFile ~/.ssh/id_work
Host inner
    HostName 10.0.0.5
    ProxyJump bastion
Host tunnel
    ProxyCommand cloudflared access ssh --hostname %h
Host old
";
    let hosts = vault.read_ssh_config(text.into()).unwrap();
    let names: Vec<&str> = hosts.iter().map(|h| h.label.as_str()).collect();
    assert_eq!(names, ["bastion", "inner", "tunnel", "old"]);
    let bastion = &hosts[0];
    assert_eq!(
        (bastion.hostname.as_str(), bastion.port, bastion.username.as_deref(), bastion.names_key, bastion.known),
        ("bastion.example.org", 2222, Some("admin"), true, false),
    );
    assert_eq!(hosts[1].jump_host.as_deref(), Some("bastion"));
    assert!(hosts[2].needs_program && hosts[3].known);
    assert_eq!(vault.hosts().unwrap().len(), 1);

    // A place that is not in the list is no host.
    vault.import_ssh_config(text.into(), vec![0, 1, 2, 99], Some(key.clone())).unwrap();
    let saved = vault.hosts().unwrap();
    assert_eq!(saved.len(), 4);
    let find = |name: &str| saved.iter().find(|h| h.label == name).unwrap();
    assert_eq!(find("bastion").key_id.as_ref(), Some(&key));
    assert!(find("bastion").options.notes.as_ref().unwrap().contains("~/.ssh/id_work"));
    assert_eq!(find("inner").jump_hosts, [find("bastion").id.clone()]);
    assert_eq!(find("tunnel").options.proxy.as_ref().unwrap().kind, ProxyKind::Command);

    assert!(vault.read_ssh_config("not one \u{0} line of it".into()).unwrap().is_empty());
}

#[test]
fn a_snippet_says_what_it_asks_for() {
    let dir = tempfile::tempdir().unwrap();
    let vault = vault(&dir.path().join("vault.db"));
    let command = "deploy {env:prod} {tag} for ${USER}, {env}";
    vault.save_snippet(SnippetDraft { id: None, label: "Deploy".into(), command: command.into() }).unwrap();
    let mut variables = vault.snippets().unwrap().remove(0).variables;
    let named = |name: &str, value: &str| SnippetVariable { name: name.into(), value: value.into() };
    assert_eq!(variables, [named("env", "prod"), named("tag", "")]);
    variables[1].value = "v{env}".into();
    // What was typed is not read again.
    assert_eq!(fill_snippet(command.into(), variables), "deploy prod v{env} for ${USER}, prod");
}
