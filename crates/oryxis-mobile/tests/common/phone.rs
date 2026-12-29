//! A phone with a vault, and the services it backs up to.

use std::sync::{Arc, LazyLock};
use std::time::Duration;

use oryxis_mobile::{HostDraft, MobileVault, SyncListener};
use oryxis_vault::VaultStore;
use tokio::sync::Notify;

use super::github::{self, GitHub};
use super::host;
use super::service::{self, Kind, Service};

pub const PASSWORD: &str = "correct horse";
pub const PASSPHRASE: &str = "a long passphrase";

/// The services played on this machine, all started before the first
/// call: the engine finds them through the environment.
struct Played {
    github: Arc<GitHub>,
    onedrive: Arc<Service>,
    dropbox: Arc<Service>,
}

static PLAYED: LazyLock<Played> = LazyLock::new(|| {
    let (github, github_at) = github::play(0);
    let (onedrive, onedrive_at) = service::play(Kind::OneDrive, 0);
    let (dropbox, dropbox_at) = service::play(Kind::Dropbox, 0);
    // SAFETY: every test comes through here before its first other call,
    // so no thread reads the environment meanwhile.
    unsafe {
        std::env::set_var("ORYXIS_TEST_GITHUB", github_at);
        std::env::set_var("ORYXIS_TEST_ONEDRIVE", onedrive_at);
        std::env::set_var("ORYXIS_TEST_DROPBOX", dropbox_at);
    }
    Played { github, onedrive, dropbox }
});

pub static GITHUB: LazyLock<Arc<GitHub>> = LazyLock::new(|| Arc::clone(&PLAYED.github));
pub static ONEDRIVE: LazyLock<Arc<Service>> = LazyLock::new(|| Arc::clone(&PLAYED.onedrive));
pub static DROPBOX: LazyLock<Arc<Service>> = LazyLock::new(|| Arc::clone(&PLAYED.dropbox));

pub struct Phone {
    pub vault: Arc<MobileVault>,
    dir: tempfile::TempDir,
    told: Arc<Told>,
}

#[derive(Default)]
pub struct Told(Notify);

impl SyncListener for Told {
    fn changed(&self, _: bool) {
        self.0.notify_one();
    }
}

impl Phone {
    pub fn new() -> Self {
        LazyLock::force(&PLAYED);
        let dir = tempfile::tempdir().unwrap();
        let vault = MobileVault::open(dir.path().join("vault.db").display().to_string()).unwrap();
        Self { vault, dir, told: Arc::default() }
    }

    pub fn with_vault() -> Self {
        let phone = Self::new();
        phone.vault.create(PASSWORD.into()).unwrap();
        phone
    }

    pub fn store(&self) -> VaultStore {
        let mut store = VaultStore::open(self.dir.path().join("vault.db")).unwrap();
        store.unlock(PASSWORD).unwrap();
        store
    }

    pub fn labels(&self) -> Vec<String> {
        self.vault.hosts().unwrap().into_iter().map(|h| h.label).collect()
    }

    pub fn password_of(&self, label: &str) -> Option<String> {
        let store = self.store();
        let host = store.list_connections().unwrap().into_iter().find(|c| c.label == label)?;
        store.get_connection_password(&host.id).unwrap()
    }

    pub fn add(&self, label: &str, password: Option<&str>) -> String {
        let draft = HostDraft { label: label.into(), password: password.map(Into::into), ..host("10.0.0.1", 22) };
        self.vault.save_host(draft).unwrap()
    }

    pub async fn start(&self) {
        self.vault.start_sync(self.told.clone()).await.unwrap();
    }

    pub async fn until(&self, what: &str, done: impl Fn(&Self) -> bool) {
        let waiting = async {
            while !done(self) {
                let _ = tokio::time::timeout(Duration::from_millis(200), self.told.0.notified()).await;
            }
        };
        if tokio::time::timeout(Duration::from_secs(40), waiting).await.is_err() {
            panic!("{what}: never. {:?} {:?}", self.vault.sync_status(), self.vault.backup_status());
        }
    }

    pub async fn settled(&self) {
        let status = |p: &Self| p.vault.backup_status().unwrap().unwrap();
        let before = status(self).last_success;
        self.vault.sync_soon();
        self.until("a backup", |p| status(p).last_success > before && !p.vault.sync_status().unwrap().working).await;
    }
}
