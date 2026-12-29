//! Backup, recovery and device sync, with real vaults, the real relay and
//! a GitHub played on this machine.
#![cfg(target_os = "linux")]

mod common;

use std::path::Path;
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, LazyLock};
use std::time::Duration;

use common::github::{self, GitHub};
use common::{host, Answer, Server};
use oryxis_mobile::{
    suggest_passphrase, BackupAccount, BackupProblem, HostAuth, HostDraft, HostKeyDecision, KeyKind, MobileError,
    MobileVault, SyncListener, SyncSettings,
};
use oryxis_sync::discovery::signaling::SignalingClient;
use oryxis_sync::DeviceIdentity;
use oryxis_vault::VaultStore;
use tokio::sync::Notify;

const PASSWORD: &str = "correct horse";
const PASSPHRASE: &str = "a long passphrase";
const RELAY_TOKEN: &str = "relay-token-for-a-test";

static GITHUB: LazyLock<Arc<GitHub>> = LazyLock::new(|| {
    let (github, address) = github::play(0);
    // SAFETY: every test comes through here before its first other call,
    // so no thread reads the environment meanwhile.
    unsafe { std::env::set_var("ORYXIS_TEST_GITHUB", address) };
    github
});

struct Phone {
    vault: Arc<MobileVault>,
    dir: tempfile::TempDir,
    told: Arc<Told>,
}

#[derive(Default)]
struct Told(Notify);

impl SyncListener for Told {
    fn changed(&self, _: bool) {
        self.0.notify_one();
    }
}

impl Phone {
    fn new() -> Self {
        LazyLock::force(&GITHUB);
        let dir = tempfile::tempdir().unwrap();
        let vault = MobileVault::open(dir.path().join("vault.db").display().to_string()).unwrap();
        Self { vault, dir, told: Arc::default() }
    }

    fn with_vault() -> Self {
        let phone = Self::new();
        phone.vault.create(PASSWORD.into()).unwrap();
        phone
    }

    fn store(&self) -> VaultStore {
        let mut store = VaultStore::open(self.dir.path().join("vault.db")).unwrap();
        store.unlock(PASSWORD).unwrap();
        store
    }

    fn labels(&self) -> Vec<String> {
        self.vault.hosts().unwrap().into_iter().map(|h| h.label).collect()
    }

    fn password_of(&self, label: &str) -> Option<String> {
        let store = self.store();
        let host = store.list_connections().unwrap().into_iter().find(|c| c.label == label)?;
        store.get_connection_password(&host.id).unwrap()
    }

    fn add(&self, label: &str, password: Option<&str>) -> String {
        let draft = HostDraft { label: label.into(), password: password.map(Into::into), ..host("10.0.0.1", 22) };
        self.vault.save_host(draft).unwrap()
    }

    async fn start(&self) {
        self.vault.start_sync(self.told.clone()).await.unwrap();
    }

    async fn until(&self, what: &str, done: impl Fn(&Self) -> bool) {
        let waiting = async {
            while !done(self) {
                let _ = tokio::time::timeout(Duration::from_millis(200), self.told.0.notified()).await;
            }
        };
        if tokio::time::timeout(Duration::from_secs(40), waiting).await.is_err() {
            panic!("{what}: never. {:?} {:?}", self.vault.sync_status(), self.vault.backup_status());
        }
    }

    async fn settled(&self) {
        let status = |p: &Self| p.vault.backup_status().unwrap().unwrap();
        let before = status(self).last_success;
        self.vault.sync_soon();
        self.until("a backup", |p| status(p).last_success > before && !p.vault.sync_status().unwrap().working).await;
    }
}

async fn github(repository: &str) -> Arc<BackupAccount> {
    LazyLock::force(&GITHUB);
    BackupAccount::github(" github_pat_1\n".into(), repository.into()).await.unwrap()
}

async fn restored(repository: &str) -> Phone {
    let phone = Phone::new();
    let account = github(repository).await;
    assert_eq!(account.folders(), ["mine"]);
    phone.vault.restore(account, "mine".into(), PASSPHRASE.into(), PASSWORD.into()).await.unwrap();
    phone
}

/// Every device is lost. The GitHub account and the passphrase bring back
/// a login that works, and what was deleted stays deleted.
#[tokio::test(flavor = "multi_thread")]
async fn a_lost_vault_comes_back_and_logs_in() {
    let phone = Phone::with_vault();
    let key = phone.vault.generate_key("phone".into(), KeyKind::Ed25519).unwrap();
    let server = Server::start(&phone.vault.keys().unwrap()[0].public_key);
    let user = String::from_utf8(Command::new("whoami").output().unwrap().stdout).unwrap();
    phone
        .vault
        .save_host(HostDraft {
            label: "server".into(),
            username: Some(user.trim().into()),
            auth: HostAuth::Key,
            key_id: Some(key),
            group: Some("Work".into()),
            ..host("127.0.0.1", server.port)
        })
        .unwrap();
    phone.add("with password", Some("hunter2"));
    let gone = phone.add("deleted later", None);

    assert!(phone.vault.backup_status().unwrap().is_none());
    let account = github("").await;
    assert_eq!((account.name().as_str(), account.repository().as_str()), ("me", "me/oryxis-sync"));
    assert!(account.folders().is_empty());
    let short = phone.vault.connect_backup(account.clone(), "mine".into(), "short".into()).await;
    assert!(matches!(short, Err(MobileError::Invalid(_))));
    phone.vault.connect_backup(account, "mine".into(), PASSPHRASE.into()).await.unwrap();
    let status = phone.vault.backup_status().unwrap().unwrap();
    assert!(status.last_success.is_some() && status.problem.is_none(), "{status:?}");
    assert_eq!(phone.vault.recovery_sheet().unwrap().passphrase, PASSPHRASE);

    // An edit and a deletion follow by themselves.
    phone.start().await;
    phone.vault.delete_host(gone).unwrap();
    phone.add("added later", None);
    phone.settled().await;

    // Nothing readable reached GitHub.
    let snapshot = GITHUB.repository("me/oryxis-sync", |r| r.file("mine/oryxis-sync.bin")).unwrap();
    for secret in ["hunter2", "with password", "OPENSSH PRIVATE KEY", "127.0.0.1"] {
        assert!(!snapshot.windows(secret.len()).any(|w| w == secret.as_bytes()), "{secret} is readable");
    }

    drop(phone);
    let empty = Phone::new();
    let account = github("").await;
    let wrong = empty.vault.restore(account.clone(), "mine".into(), "not the passphrase".into(), PASSWORD.into()).await;
    assert!(matches!(wrong, Err(MobileError::WrongPassphrase)));
    let nothing = empty.vault.restore(account, "other".into(), PASSPHRASE.into(), PASSWORD.into()).await;
    assert!(matches!(nothing, Err(MobileError::NotFound(_))));
    assert!(!empty.vault.is_initialized(), "a mistake leaves nothing behind");

    let back = restored("").await;
    assert_eq!(back.labels(), ["added later", "server", "with password"]);
    assert_eq!(back.password_of("with password").as_deref(), Some("hunter2"));
    let id = back.vault.hosts().unwrap().into_iter().find(|h| h.label == "server").unwrap().id;
    let ran = back.vault.run_command(id, "echo in".into(), Answer::new(HostKeyDecision::Trust)).await.unwrap();
    assert_eq!(ran.stdout.trim(), "in");
    assert!(back.vault.backup_status().unwrap().unwrap().problem.is_none(), "and it is backed up again");
}

/// Passwords left out at first, or by another device, are added.
#[tokio::test(flavor = "multi_thread")]
async fn secrets_turned_on_late_reach_the_backup() {
    let phone = Phone::with_vault();
    phone.add("server", Some("hunter2"));
    phone.vault.connect_backup(github("late").await, "mine".into(), PASSPHRASE.into()).await.unwrap();
    phone.start().await;
    let settings = phone.vault.sync_settings().unwrap();
    assert!(settings.secrets, "on with the first backup");
    phone.vault.save_sync_settings(SyncSettings { secrets: false, ..settings.clone() }).await.unwrap();
    assert_eq!(phone.vault.backup_status().unwrap().unwrap().problem, Some(BackupProblem::WithoutSecrets));
    phone.add("another", None);
    phone.settled().await;
    assert_eq!(restored("late").await.password_of("server"), None);

    phone.vault.save_sync_settings(settings).await.unwrap();
    phone.settled().await;
    assert_eq!(restored("late").await.password_of("server").as_deref(), Some("hunter2"));
}

#[tokio::test(flavor = "multi_thread")]
async fn a_backup_that_stops_working_says_so() {
    let phone = Phone::with_vault();
    let refused = BackupAccount::github("github_pat_1-revoked".into(), String::new()).await;
    assert!(matches!(refused, Err(MobileError::Backup(_))));
    let public = BackupAccount::github("github_pat_1".into(), "public".into()).await;
    assert!(matches!(public, Err(MobileError::Invalid(_))));

    phone.vault.connect_backup(github("stops").await, "mine".into(), PASSPHRASE.into()).await.unwrap();
    phone.store().set_sync_cloud_grant("github", r#"{"access_token":"github_pat_1-revoked"}"#).unwrap();
    phone.start().await;
    phone.until("the refusal", |p| p.vault.backup_status().unwrap().unwrap().problem.is_some()).await;
    assert_eq!(phone.vault.backup_status().unwrap().unwrap().problem, Some(BackupProblem::Failing));

    // Joining what is there needs its passphrase, however long the other.
    let other = Phone::with_vault();
    let wrong = other.vault.connect_backup(github("stops").await, "mine".into(), "not the passphrase".into()).await;
    assert!(matches!(wrong, Err(MobileError::WrongPassphrase)));

    phone.vault.disconnect_backup().unwrap();
    assert!(phone.vault.backup_status().unwrap().is_none());
    assert!(phone.vault.recovery_sheet().is_err());
}

#[test]
fn a_file_carries_the_vault() {
    let phone = Phone::with_vault();
    phone.add("server", Some("hunter2"));
    phone.vault.generate_key("phone".into(), KeyKind::Ed25519).unwrap();
    let file = phone.vault.export_file("for the file".into()).unwrap();
    let other = Phone::with_vault();
    assert!(matches!(other.vault.import_file(file.clone(), "wrong".into()), Err(MobileError::WrongPassphrase)));
    other.vault.import_file(file, "for the file".into()).unwrap();
    assert_eq!(other.password_of("server").as_deref(), Some("hunter2"));
    assert!(other.vault.keys().unwrap()[0].has_private);
}

#[test]
fn a_suggested_passphrase_is_long_and_new() {
    let one = suggest_passphrase();
    assert_eq!(one.len(), 23);
    assert_ne!(one, suggest_passphrase());
}

struct Relay(Child, String);

impl Drop for Relay {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

impl Relay {
    fn start() -> Self {
        let built = Command::new(env!("CARGO")).args(["build", "--locked", "-q", "-p", "oryxis-relay"]).status();
        assert!(built.unwrap().success());
        let port = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
        let binary = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../target/debug/oryxis-relay");
        let child = Command::new(binary)
            .args(["--bind", "127.0.0.1", "--port", &port.to_string(), "--token", RELAY_TOKEN])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .unwrap();
        let relay = Self(child, format!("http://127.0.0.1:{port}"));
        for _ in 0..100 {
            if std::net::TcpStream::connect(("127.0.0.1", port)).is_ok() {
                return relay;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        panic!("the relay did not start");
    }
}

/// Two devices pair by a link and exchange through the relay.
#[tokio::test(flavor = "multi_thread")]
async fn two_devices_pair_and_sync() {
    let relay = Relay::start();
    let (one, two) = (Phone::with_vault(), Phone::with_vault());
    let first = one.add("from one", Some("hunter2"));
    two.add("from two", None);
    let plain = SyncSettings {
        enabled: true,
        server: "http://relay.example.com".into(),
        token: RELAY_TOKEN.into(),
        device_name: "One".into(),
        secrets: true,
    };
    assert!(matches!(one.vault.save_sync_settings(plain.clone()).await, Err(MobileError::Invalid(_))));
    assert!(one.vault.offer_pairing().is_err(), "sync is off");
    for (phone, name) in [(&one, "One"), (&two, "Two")] {
        phone.start().await;
        let settings = SyncSettings { server: relay.1.clone(), device_name: name.into(), ..plain.clone() };
        phone.vault.save_sync_settings(settings).await.unwrap();
    }
    // Where the first one is reached. It finds that out from a STUN server,
    // which a test does not ask; the address leads nowhere, so the pairing
    // takes the relay.
    let identity = DeviceIdentity::load_or_generate(&one.store(), "One").unwrap();
    let signaling = SignalingClient::new(&relay.1, RELAY_TOKEN).unwrap();
    signaling.register(&identity, "127.0.0.1", 9).await.unwrap();

    let offer = one.vault.offer_pairing().unwrap();
    let wrong = offer.link.replace(&offer.code, if offer.code == "000000" { "000001" } else { "000000" });
    assert!(two.vault.pair_with_link(wrong).await.is_err());
    two.vault.pair_with_link(offer.link.clone()).await.unwrap();
    assert_eq!(two.vault.sync_status().unwrap().peers[0].name, "One");

    two.until("both hosts", |p| p.labels() == ["from one", "from two"]).await;
    one.until("both hosts", |p| p.labels() == ["from one", "from two"]).await;
    assert_eq!(two.password_of("from one").as_deref(), Some("hunter2"));

    // Both change the same host: the newest edit wins on both sides.
    let there = two.vault.hosts().unwrap().into_iter().find(|h| h.label == "from one").unwrap().id;
    let rename = |id: String, label: &str| HostDraft { id: Some(id), label: label.into(), ..host("10.0.0.1", 22) };
    one.vault.save_host(rename(first, "older")).unwrap();
    two.vault.save_host(rename(there.clone(), "newer")).unwrap();
    two.vault.sync_soon();
    one.until("the newer name", |p| p.labels() == ["from two", "newer"]).await;
    two.until("the newer name", |p| p.labels() == ["from two", "newer"]).await;

    // A deletion travels too.
    two.vault.delete_host(there).unwrap();
    two.vault.sync_soon();
    one.until("the deletion", |p| p.labels() == ["from two"]).await;

    // Locked in the middle, nothing of the vault is lost on either side.
    one.add("last", Some("hunter3"));
    one.vault.sync_soon();
    one.vault.lock();
    one.vault.unlock(PASSWORD.into()).unwrap();
    one.start().await;
    two.until("the last host", |p| p.password_of("last").is_some()).await;
    assert_eq!(one.password_of("last").as_deref(), Some("hunter3"));

    let peer = two.vault.sync_status().unwrap().peers.remove(0);
    two.vault.remove_peer(peer.id).unwrap();
    assert!(two.vault.sync_status().unwrap().peers.is_empty());
}
