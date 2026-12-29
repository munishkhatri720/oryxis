//! The cloud backup: an encrypted snapshot of the vault in the person's
//! own GitHub repository, enough to start again on a new phone with
//! nothing but the account and the passphrase.
//!
//! It is the desktop's GitHub sync (`oryxis_sync::cloud`), the same files
//! in the same place, so a desktop can join the folder. GitHub is reached
//! with a fine-grained token the person makes for that one repository;
//! it is sealed in the vault and never leaves with a backup.

use std::sync::{Arc, Mutex};

use oryxis_sync::cloud::{self, Account, App, Auth, CloudError, Endpoints, Grant, Place, Provider, SharedGrant, Target};
use oryxis_vault::{ExportFilter, ExportOptions, ExportSelection, VaultStore};
use zeroize::Zeroizing;

use crate::prompts::secret;
use crate::{sync, MobileError, MobileVault};

// The desktop's own keys, so both read one meaning.
const ACCOUNT: &str = "sync_github_account";
const REPOSITORY: &str = "sync_github_repo";
const FOLDER: &str = "sync_cloud_folder";
pub(crate) const SECRETS: &str = "sync_passwords";
// This app's.
const LAST_SUCCESS: &str = "mobile_backup_last_success";
const LAST_ERROR: &str = "mobile_backup_last_error";

/// The repository a token is expected to reach when none is named.
const DEFAULT_REPOSITORY: &str = "oryxis-sync";
/// CHOSEN: a typed passphrase shorter than this is refused for a new
/// backup. The file can be attacked offline by whoever gets hold of it.
const MIN_PASSPHRASE: usize = 14;
/// A backup this old is worth a warning, whatever the reason.
const OLD: chrono::Duration = chrono::Duration::days(7);

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum BackupProblem {
    /// The last round failed for a reason that will not pass by itself.
    Failing,
    /// None got through for a week.
    Old,
    /// Passwords and private keys are left out.
    WithoutSecrets,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct BackupStatus {
    pub account: String,
    pub repository: String,
    pub folder: String,
    /// Milliseconds since 1970.
    pub last_success: Option<i64>,
    pub last_error: Option<String>,
    pub problem: Option<BackupProblem>,
}

/// Everything a person needs to get the vault back, to keep on paper.
#[derive(Clone, uniffi::Record)]
pub struct RecoverySheet {
    pub account: String,
    pub repository: String,
    pub folder: String,
    pub passphrase: String,
}

/// A GitHub token that works, and what is in the repository it reaches.
#[derive(uniffi::Object)]
pub struct BackupAccount {
    grant: SharedGrant,
    account: Account,
    repository: String,
    folders: Vec<String>,
}

/// GitHub as an app without a registration: a token needs none.
fn app() -> App {
    #[allow(unused_mut)]
    let mut endpoints = Endpoints::of(Provider::GitHub);
    // The tests play GitHub on this machine. Never in a release build.
    #[cfg(debug_assertions)]
    if let Ok(played) = std::env::var("ORYXIS_TEST_GITHUB") {
        endpoints.api = played.clone();
        endpoints.content = played;
    }
    App { provider: Provider::GitHub, client_id: String::new(), client_secret: None, slug: None, endpoints }
}

/// A token does not renew, so nothing is ever saved back.
fn auth<'a>(app: &'a App, grant: &'a SharedGrant) -> Auth<'a> {
    Auth { app, grant, save: &|_| Ok(()) }
}

fn target(repository: &str, folder: &str) -> Target {
    Target { place: Place::Repository(repository.to_owned()), folder: folder.to_owned() }
}

fn describe(error: CloudError) -> MobileError {
    MobileError::Backup(match error {
        CloudError::NotConnected => "No backup is connected".into(),
        CloudError::SignInAgain | CloudError::Unauthorized => {
            "GitHub does not accept the token. It may have expired: connect again with a new one.".into()
        }
        CloudError::Network(cause) => return MobileError::Offline(cause),
        CloudError::NoAccess => {
            "The token does not reach this repository, or may not write to it. \
             It needs the permission Contents: Read and write."
                .into()
        }
        CloudError::Busy => "Another device is writing the backup. It will be tried again.".into(),
        CloudError::Service(text) => format!("GitHub refused: {text}"),
        CloudError::Sync(text) | CloudError::Save(text) => text,
    })
}

async fn key_of(passphrase: Zeroizing<String>) -> Result<Zeroizing<[u8; 32]>, MobileError> {
    let key = tokio::task::spawn_blocking(move || oryxis_vault::derive_sync_secret(&passphrase))
        .await
        .map_err(|e| MobileError::Backup(e.to_string()))??;
    Ok(Zeroizing::new(key))
}

/// 100 bits, in groups a person can copy by hand: no letter or digit that
/// looks like another.
#[uniffi::export]
pub fn suggest_passphrase() -> String {
    const LETTERS: &[u8; 32] = b"abcdefghijkmnpqrstuvwxyz23456789";
    let random = Zeroizing::new(oryxis_sync::crypto::random_challenge());
    let mut text = String::with_capacity(23);
    for (i, byte) in random.iter().take(20).enumerate() {
        if i > 0 && i % 5 == 0 {
            text.push('-');
        }
        text.push(char::from(LETTERS[usize::from(byte % 32)]));
    }
    text
}

/// What a folder's name becomes as it is typed.
#[uniffi::export]
pub fn backup_folder_typed(text: String) -> String {
    cloud::folder_typed(&text)
}

/// GitHub's page for a new private repository, filled in.
#[uniffi::export]
pub fn new_repository_page() -> String {
    cloud::new_repository_url()
}

/// GitHub's page for the token, filled in as far as it lets a link.
#[uniffi::export]
pub fn new_token_page() -> String {
    "https://github.com/settings/personal-access-tokens/new?name=Oryxis+backup\
     &description=Encrypted+vault+backup&expires_in=366&contents=write"
        .into()
}

#[uniffi::export(async_runtime = "tokio")]
impl BackupAccount {
    /// Try a token. `repository` is `owner/name`, or empty for the
    /// account's `oryxis-sync`.
    #[uniffi::constructor]
    pub async fn github(token: String, repository: String) -> Result<Arc<Self>, MobileError> {
        sync::tls();
        let token = secret(token);
        let token = token.trim();
        if token.is_empty() || !token.bytes().all(|b| b.is_ascii_graphic()) {
            return Err(MobileError::Invalid("This is not a GitHub token".into()));
        }
        let app = app();
        let account = cloud::account(&app, token, None).await.map_err(describe)?;
        let repository = match repository.trim() {
            "" => format!("{}/{DEFAULT_REPOSITORY}", account.name),
            name if name.contains('/') => name.to_owned(),
            name => format!("{}/{name}", account.name),
        };
        // The alphabet checked above needs no escaping in JSON but for
        // these two, which no token has.
        let stored = Zeroizing::new(format!(
            r#"{{"access_token":"{}"}}"#,
            Zeroizing::new(token.replace(['"', '\\'], "")).as_str()
        ));
        let grant: SharedGrant = Arc::new(Mutex::new(Grant::from_stored(&stored)));
        let auth = auth(&app, &grant);
        if !cloud::repository(&auth, &repository).await.map_err(describe)?.private {
            return Err(MobileError::Invalid(format!(
                "{repository} is public. Make it private on GitHub first."
            )));
        }
        let folders = cloud::folders(&Place::Repository(repository.clone()), &auth).await.map_err(describe)?;
        Ok(Arc::new(Self { grant, account, repository, folders }))
    }
}

#[uniffi::export]
impl BackupAccount {
    pub fn name(&self) -> String {
        self.account.name.clone()
    }

    pub fn repository(&self) -> String {
        self.repository.clone()
    }

    /// The vaults already there.
    pub fn folders(&self) -> Vec<String> {
        self.folders.clone()
    }
}

impl BackupAccount {
    /// Whether the passphrase opens what is in `folder`, `false` when the
    /// folder holds nothing yet.
    async fn try_key(&self, folder: &str, key: &[u8; 32]) -> Result<bool, MobileError> {
        cloud::check_folder(folder).map_err(|_| MobileError::Invalid("Choose a folder name".into()))?;
        let app = app();
        match cloud::opens(&target(&self.repository, folder), &auth(&app, &self.grant), key).await.map_err(describe)? {
            Some(false) => Err(MobileError::WrongPassphrase),
            found => Ok(found.is_some()),
        }
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    /// Back up into `folder` from now on: a new one, or one another device
    /// writes, which is merged into this vault. The first backup is done
    /// when this returns; nothing is kept when it fails.
    pub async fn connect_backup(
        &self,
        account: Arc<BackupAccount>,
        folder: String,
        passphrase: String,
    ) -> Result<(), MobileError> {
        let passphrase = Zeroizing::new(secret(passphrase).trim().to_owned());
        let store = Arc::new(Mutex::new(self.unlocked()?.second_handle()?));
        let key = key_of(passphrase.clone()).await?;
        if !account.try_key(&folder, &key).await? && passphrase.chars().count() < MIN_PASSPHRASE {
            return Err(MobileError::Invalid(format!("Use at least {MIN_PASSPHRASE} characters")));
        }
        // A backup without the passwords and keys would not bring back a
        // single login.
        hold(&store).set_setting(SECRETS, "true")?;
        let device = sync::device_name(&hold(&store));
        let app = app();
        cloud::sync_round(
            &target(&account.repository, &folder),
            &auth(&app, &account.grant),
            Arc::clone(&store),
            *key,
            &device,
        )
        .await
        .map_err(describe)?;
        {
            let store = hold(&store);
            let grant = account.grant.lock().unwrap_or_else(|p| p.into_inner()).as_ref().map(Grant::stored);
            store.set_sync_cloud_grant(Provider::GitHub.token(), grant.as_deref().map_or("", String::as_str))?;
            store.set_sync_sftp_passphrase(&passphrase)?;
            let who = serde_json::to_string(&account.account).map_err(|e| MobileError::Backup(e.to_string()))?;
            store.set_setting(ACCOUNT, &who)?;
            store.set_setting(FOLDER, &folder)?;
            note(&store, Ok(()))?;
            // Last: this one says that a backup is connected.
            store.set_setting(REPOSITORY, &account.repository)?;
        }
        self.restart_sync().await
    }

    /// First run with nothing but the account and the passphrase: create
    /// the vault and fill it from the backup.
    pub async fn restore(
        &self,
        account: Arc<BackupAccount>,
        folder: String,
        passphrase: String,
        password: String,
    ) -> Result<(), MobileError> {
        let passphrase = secret(passphrase);
        let password = secret(password);
        if self.is_initialized() {
            return Err(MobileError::AlreadyExists);
        }
        // Everything that can be wrong is tried before the vault exists.
        let key = key_of(Zeroizing::new(passphrase.trim().to_owned())).await?;
        if !account.try_key(&folder, &key).await? {
            return Err(MobileError::NotFound("a backup in this folder".into()));
        }
        self.create(password.to_string())?;
        self.connect_backup(account, folder, passphrase.to_string()).await
    }
}

#[uniffi::export]
impl MobileVault {
    /// `None` when no backup is connected.
    pub fn backup_status(&self) -> Result<Option<BackupStatus>, MobileError> {
        let store = self.unlocked()?;
        let Some(repository) = setting(&store, REPOSITORY)? else { return Ok(None) };
        let last_success = setting(&store, LAST_SUCCESS)?.and_then(|at| at.parse().ok());
        let last_error = setting(&store, LAST_ERROR)?;
        let old = last_success
            .and_then(chrono::DateTime::from_timestamp_millis)
            .is_none_or(|at| chrono::Utc::now() - at > OLD);
        let problem = if last_error.is_some() {
            Some(BackupProblem::Failing)
        } else if old {
            Some(BackupProblem::Old)
        } else if setting(&store, SECRETS)?.as_deref() != Some("true") {
            Some(BackupProblem::WithoutSecrets)
        } else {
            None
        };
        Ok(Some(BackupStatus {
            account: account(&store)?,
            repository,
            folder: setting(&store, FOLDER)?.unwrap_or_default(),
            last_success,
            last_error,
            problem,
        }))
    }

    /// Stop backing up and forget the token. What is on GitHub stays.
    pub fn disconnect_backup(&self) -> Result<(), MobileError> {
        let store = self.unlocked()?;
        for key in [REPOSITORY, ACCOUNT, FOLDER, LAST_SUCCESS, LAST_ERROR] {
            store.set_setting(key, "")?;
        }
        store.set_sync_cloud_grant(Provider::GitHub.token(), "")?;
        store.set_sync_sftp_passphrase("")?;
        Ok(())
    }

    pub fn recovery_sheet(&self) -> Result<RecoverySheet, MobileError> {
        let store = self.unlocked()?;
        Ok(RecoverySheet {
            account: account(&store)?,
            repository: setting(&store, REPOSITORY)?.unwrap_or_default(),
            folder: setting(&store, FOLDER)?.unwrap_or_default(),
            passphrase: store
                .get_sync_sftp_passphrase()?
                .ok_or_else(|| MobileError::NotFound("a backup".into()))?,
        })
    }

    /// The whole vault as an encrypted `.oryxis` file, which the desktop
    /// opens too.
    pub fn export_file(&self, password: String) -> Result<Vec<u8>, MobileError> {
        let password = secret(password);
        if password.is_empty() {
            return Err(MobileError::EmptyPassword);
        }
        let store = self.unlocked()?;
        let options = ExportOptions {
            include_private_keys: true,
            filter: ExportFilter::All,
            selection: ExportSelection { settings: false, ..ExportSelection::all() },
        };
        Ok(oryxis_vault::export_vault(&store, &password, options)?)
    }

    /// Add what an `.oryxis` file holds; what is newer here stays.
    pub fn import_file(&self, data: Vec<u8>, password: String) -> Result<(), MobileError> {
        let password = secret(password);
        let store = self.unlocked()?;
        let selection = ExportSelection { settings: false, ..ExportSelection::all() };
        match oryxis_vault::import_vault(&store, &data, &password, &selection, None) {
            Ok(_) => Ok(()),
            Err(oryxis_vault::VaultError::InvalidPassword) => Err(MobileError::WrongPassphrase),
            Err(e) => Err(e.into()),
        }
    }
}

fn hold(store: &Mutex<VaultStore>) -> std::sync::MutexGuard<'_, VaultStore> {
    store.lock().unwrap_or_else(|p| p.into_inner())
}

/// A stored text, `None` when empty.
pub(crate) fn setting(store: &VaultStore, key: &str) -> Result<Option<String>, MobileError> {
    Ok(store.get_setting(key)?.filter(|v| !v.is_empty()))
}

fn account(store: &VaultStore) -> Result<String, MobileError> {
    let who = setting(store, ACCOUNT)?.and_then(|json| serde_json::from_str::<Account>(&json).ok());
    Ok(who.map(|a| a.name).unwrap_or_default())
}

/// Remember how a round ended. Being offline is no failure: the age of the
/// last success tells when it has gone on too long.
fn note(store: &VaultStore, result: Result<(), MobileError>) -> Result<(), MobileError> {
    match result {
        Ok(()) => {
            store.set_setting(LAST_SUCCESS, &chrono::Utc::now().timestamp_millis().to_string())?;
            store.set_setting(LAST_ERROR, "")?;
        }
        Err(MobileError::Offline(_)) => {}
        Err(e) => store.set_setting(LAST_ERROR, &e.to_string())?,
    }
    Ok(())
}

/// One round with the connected backup, if there is one. Returns whether
/// it may have changed the vault.
pub(crate) async fn round(store: &Arc<Mutex<VaultStore>>) -> Result<bool, MobileError> {
    let (repository, folder, passphrase, grant, device) = {
        let store = hold(store);
        let Some(repository) = setting(&store, REPOSITORY)? else { return Ok(false) };
        (
            repository,
            setting(&store, FOLDER)?.unwrap_or_default(),
            Zeroizing::new(store.get_sync_sftp_passphrase()?.unwrap_or_default()),
            store.get_sync_cloud_grant(Provider::GitHub.token())?.map(Zeroizing::new),
            sync::device_name(&store),
        )
    };
    let app = app();
    let grant: SharedGrant = Arc::new(Mutex::new(grant.and_then(|g| Grant::from_stored(&g))));
    let key = key_of(passphrase).await?;
    let result =
        cloud::sync_round(&target(&repository, &folder), &auth(&app, &grant), Arc::clone(store), *key, &device)
            .await
            .map_err(describe);
    let store = hold(store);
    // Disconnected meanwhile: nothing to note.
    if setting(&store, REPOSITORY)?.is_none() {
        return Ok(false);
    }
    let changed = result.is_ok();
    note(&store, result.map(|_| ()))?;
    Ok(changed)
}
