//! The cloud backup: an encrypted snapshot of the vault in the person's
//! own GitHub repository, OneDrive, Dropbox or Google Drive, enough to
//! start again on a new phone with nothing but the account and the
//! passphrase.
//!
//! It is the desktop's cloud sync (`oryxis_sync::cloud`), the same files
//! in the same place, so a desktop can join the folder. GitHub is reached
//! with a fine-grained token the person makes for that one repository.
//! The others are signed in to in the browser (`sign_in`) and only open
//! the app's own folder there. What a sign-in leaves is sealed in the
//! vault and never leaves with a backup.
//!
//! Some services replace that access each time it is renewed and refuse
//! the old one from then on, so a round stores the new one before it uses
//! it ([`Held::save`]).

use std::sync::{Arc, Mutex};

use oryxis_sync::cloud::{self, Account, App, Auth, Grant, Place, Provider, SharedGrant, Target};
use oryxis_vault::{ExportFilter, ExportOptions, ExportSelection, VaultStore};
use zeroize::Zeroizing;

use crate::prompts::secret;
use crate::service::{app, describe, registered_app, with_registration};
use crate::{sync, BackupService, MobileError, MobileVault};

// The desktop's own keys, so both read one meaning. The account's is
// `account_key`.
/// The connected service. A vault from before there was a choice has none
/// and a repository.
const TRANSPORT: &str = "sync_transport";
const REPOSITORY: &str = "sync_github_repo";
const FOLDER: &str = "sync_cloud_folder";
/// Where the folder was chosen, which the desktop compares.
const FOLDER_PLACE: &str = "sync_cloud_folder_place";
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
    pub service: BackupService,
    pub account: String,
    /// GitHub's; empty elsewhere.
    pub repository: String,
    pub folder: String,
    /// Milliseconds since 1970.
    pub last_success: Option<i64>,
    pub last_error: Option<String>,
    pub problem: Option<BackupProblem>,
}

/// Everything a person needs to get the vault back, to keep on paper. The
/// access itself is not on it: a new phone signs in again.
#[derive(Clone, uniffi::Record)]
pub struct RecoverySheet {
    pub service: BackupService,
    pub account: String,
    /// GitHub's; empty elsewhere.
    pub repository: String,
    pub folder: String,
    pub passphrase: String,
    /// The person's app registration. The service gives another one a
    /// folder of its own, so the backup is only found with this one.
    pub client_id: Option<String>,
    pub client_secret: Option<String>,
}

/// An account that can be reached, and what is in its place for backups.
#[derive(uniffi::Object)]
pub struct BackupAccount {
    service: BackupService,
    app: App,
    /// The only place a renewed access is kept until a vault takes it.
    grant: SharedGrant,
    account: Account,
    place: Place,
    folders: Vec<String>,
}

fn account_key(provider: Provider) -> String {
    format!("sync_{}_account", provider.token())
}

/// The desktop's text for a place.
fn place_key(provider: Provider, place: &Place, account: &Account) -> String {
    match place {
        Place::Repository(name) => format!("{}:{}", provider.token(), name.to_lowercase()),
        Place::AppFolder => format!("{}:{}", provider.token(), account.id),
    }
}

fn repository_of(place: &Place) -> String {
    match place {
        Place::Repository(name) => name.clone(),
        Place::AppFolder => String::new(),
    }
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
        let app = app(Provider::GitHub, String::new(), None);
        let failed = |e| describe(Provider::GitHub, e);
        let account = cloud::account(&app, token, None).await.map_err(failed)?;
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
        let grant = Grant::from_stored(&stored)
            .ok_or_else(|| MobileError::Invalid("This is not a GitHub token".into()))?;
        let grant: SharedGrant = Arc::new(Mutex::new(Some(grant)));
        // A token does not renew.
        let auth = Auth { app: &app, grant: &grant, save: &|_| Ok(()) };
        if !cloud::repository(&auth, &repository).await.map_err(failed)?.private {
            return Err(MobileError::Invalid(format!(
                "{repository} is public. Make it private on GitHub first."
            )));
        }
        Self::open(app, grant, account, Place::Repository(repository)).await
    }
}

#[uniffi::export]
impl BackupAccount {
    pub fn service(&self) -> BackupService {
        self.service
    }

    pub fn name(&self) -> String {
        self.account.name.clone()
    }

    /// GitHub's; empty elsewhere.
    pub fn repository(&self) -> String {
        repository_of(&self.place)
    }

    /// The vaults already there.
    pub fn folders(&self) -> Vec<String> {
        self.folders.clone()
    }
}

impl BackupAccount {
    /// Look at what is in `place` already.
    pub(crate) async fn open(
        app: App,
        grant: SharedGrant,
        account: Account,
        place: Place,
    ) -> Result<Arc<Self>, MobileError> {
        let service = BackupService::of(app.provider)?;
        let mut opened = Self { service, app, grant, account, place, folders: Vec::new() };
        opened.folders =
            cloud::folders(&opened.place, &opened.auth()).await.map_err(|e| describe(opened.app.provider, e))?;
        Ok(Arc::new(opened))
    }

    /// There may be no vault yet to store a renewed access in: it stays in
    /// `grant`, and connecting stores that.
    fn auth(&self) -> Auth<'_> {
        Auth { app: &self.app, grant: &self.grant, save: &|_| Ok(()) }
    }

    fn target(&self, folder: &str) -> Target {
        Target { place: self.place.clone(), folder: folder.to_owned() }
    }

    /// Whether the passphrase opens what is in `folder`, `false` when the
    /// folder holds nothing yet.
    async fn try_key(&self, folder: &str, key: &[u8; 32]) -> Result<bool, MobileError> {
        cloud::check_folder(folder).map_err(|_| MobileError::Invalid("Choose a folder name".into()))?;
        let opens = cloud::opens(&self.target(folder), &self.auth(), key).await;
        match opens.map_err(|e| describe(self.app.provider, e))? {
            Some(false) => Err(MobileError::WrongPassphrase),
            found => Ok(found.is_some()),
        }
    }

    /// Seal the access and who it is for in the vault.
    fn keep(&self, store: &VaultStore) -> Result<(), MobileError> {
        let provider = self.app.provider;
        let grant = self.grant.lock().unwrap_or_else(|p| p.into_inner()).as_ref().map(Grant::stored);
        let sealed = grant.map(|grant| with_registration(&grant, &self.app));
        store.set_sync_cloud_grant(provider.token(), sealed.as_deref().map_or("", String::as_str))?;
        let who = serde_json::to_string(&self.account).map_err(|e| MobileError::Backup(e.to_string()))?;
        Ok(store.set_setting(&account_key(provider), &who)?)
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    /// Back up into `folder` from now on: a new one, or one another device
    /// writes, which is merged into this vault. The first backup is done
    /// when this returns; nothing is kept when it fails.
    /// There is one backup: this one takes the place of another.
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
        let before = hold(&store).get_setting(SECRETS)?;
        hold(&store).set_setting(SECRETS, "true")?;
        let device = sync::device_name(&hold(&store));
        let provider = account.app.provider;
        let round = cloud::sync_round(&account.target(&folder), &account.auth(), Arc::clone(&store), *key, &device).await;
        if let Err(e) = round {
            // Paired devices go by it too: without a backup it is as it was.
            hold(&store).set_setting(SECRETS, before.as_deref().unwrap_or("false"))?;
            return Err(describe(provider, e));
        }
        {
            let store = hold(&store);
            forget(&store)?;
            account.keep(&store)?;
            store.set_sync_sftp_passphrase(&passphrase)?;
            store.set_setting(FOLDER, &folder)?;
            store.set_setting(FOLDER_PLACE, &place_key(provider, &account.place, &account.account))?;
            note(&store, Ok(()))?;
            // Last: these say that a backup is connected.
            store.set_setting(REPOSITORY, &account.repository())?;
            store.set_setting(TRANSPORT, provider.token())?;
        }
        self.restart_sync().await
    }

    /// Go on with the same backup after the service stopped accepting the
    /// old sign-in or token. `account` must reach that very backup.
    pub async fn reconnect_backup(&self, account: Arc<BackupAccount>) -> Result<(), MobileError> {
        let store = Arc::new(Mutex::new(self.unlocked()?.second_handle()?));
        let (connected, passphrase, old_app) = {
            let store = hold(&store);
            let connected = connection(&store)?.ok_or_else(|| MobileError::NotFound("a backup".into()))?;
            let passphrase = Zeroizing::new(store.get_sync_sftp_passphrase()?.unwrap_or_default());
            let old_app = registered_app(connected.provider, &sealed_grant(&store, connected.provider)?);
            (connected, passphrase, old_app)
        };
        connected.check_same(&account)?;
        let found = account.try_key(&connected.folder, &*key_of(passphrase).await?).await?;
        // Nothing there is fine for the same registration (the next round
        // writes it again), but another one has another folder.
        if !found && old_app.client_id != account.app.client_id {
            return Err(MobileError::Invalid(
                "The backup is not there with this client ID. Sign in with the one it was made with.".into(),
            ));
        }
        {
            let store = hold(&store);
            if connection(&store)?.as_ref() != Some(&connected) {
                return Err(MobileError::Invalid("The backup was changed meanwhile".into()));
            }
            account.keep(&store)?;
            store.set_setting(LAST_ERROR, "")?;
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
        let Some(connected) = connection(&store)? else { return Ok(None) };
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
            service: BackupService::of(connected.provider)?,
            repository: repository_of(&connected.place),
            account: connected.name(),
            folder: connected.folder,
            last_success,
            last_error,
            problem,
        }))
    }

    /// Stop backing up and forget the access. What is backed up stays.
    pub fn disconnect_backup(&self) -> Result<(), MobileError> {
        let store = self.unlocked()?;
        let held = connection(&store)?.map(|c| Held::read(&store, c.provider)).transpose()?;
        forget(&store)?;
        if let Some(held) = held {
            held.give_back();
        }
        Ok(())
    }

    pub fn recovery_sheet(&self) -> Result<RecoverySheet, MobileError> {
        let store = self.unlocked()?;
        let none = || MobileError::NotFound("a backup".into());
        let connected = connection(&store)?.ok_or_else(none)?;
        let app = registered_app(connected.provider, &sealed_grant(&store, connected.provider)?);
        Ok(RecoverySheet {
            service: BackupService::of(connected.provider)?,
            account: connected.name(),
            repository: repository_of(&connected.place),
            folder: connected.folder,
            passphrase: store.get_sync_sftp_passphrase()?.ok_or_else(none)?,
            client_id: Some(app.client_id).filter(|id| !id.is_empty()),
            client_secret: app.client_secret,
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

/// The backup this vault is connected to.
#[derive(PartialEq)]
struct Connection {
    provider: Provider,
    place: Place,
    folder: String,
    account: Option<Account>,
}

/// `None` when no backup is connected.
fn connection(store: &VaultStore) -> Result<Option<Connection>, MobileError> {
    let repository = setting(store, REPOSITORY)?;
    let chosen = setting(store, TRANSPORT)?.and_then(|token| Provider::from_token(&token));
    let (provider, place) = match (chosen, repository) {
        (Some(provider), _) if provider != Provider::GitHub => (provider, Place::AppFolder),
        (_, Some(repository)) => (Provider::GitHub, Place::Repository(repository)),
        (_, None) => return Ok(None),
    };
    Ok(Some(Connection {
        provider,
        place,
        folder: setting(store, FOLDER)?.unwrap_or_default(),
        account: setting(store, &account_key(provider))?.and_then(|json| serde_json::from_str(&json).ok()),
    }))
}

impl Connection {
    fn name(&self) -> String {
        self.account.as_ref().map(|a| a.name.clone()).unwrap_or_default()
    }

    /// Refuse an account that leads anywhere but to this backup.
    fn check_same(&self, other: &BackupAccount) -> Result<(), MobileError> {
        let refuse = |text| Err(MobileError::Invalid(text));
        let (ours, theirs) = (self.provider, other.app.provider);
        if ours != theirs {
            return refuse(format!("This vault is backed up to {}, not to {}", ours.name(), theirs.name()));
        }
        if let Some(account) = &self.account
            && account.id != other.account.id
        {
            return refuse(format!(
                "The backup belongs to {}, and this sign-in to {}. Sign in with the account of the backup.",
                account.name, other.account.name
            ));
        }
        let (ours, theirs) = (repository_of(&self.place), other.repository());
        if !ours.eq_ignore_ascii_case(&theirs) {
            return refuse(format!("The backup is in {ours}, not in {theirs}"));
        }
        Ok(())
    }
}

/// Forget the backup and everything that leads to it.
fn forget(store: &VaultStore) -> Result<(), MobileError> {
    for key in [TRANSPORT, REPOSITORY, FOLDER, FOLDER_PLACE, LAST_SUCCESS, LAST_ERROR] {
        store.set_setting(key, "")?;
    }
    for provider in Provider::ALL {
        store.set_setting(&account_key(provider), "")?;
        store.set_sync_cloud_grant(provider.token(), "")?;
    }
    Ok(store.set_sync_sftp_passphrase("")?)
}

/// The sealed row of the access, opened; empty when there is none.
fn sealed_grant(store: &VaultStore, provider: Provider) -> Result<Zeroizing<String>, MobileError> {
    Ok(Zeroizing::new(store.get_sync_cloud_grant(provider.token())?.unwrap_or_default()))
}

/// The access a round works with. Kept from one round to the next: what
/// the vault stores has to be renewed before its first use.
pub(crate) struct Held {
    app: App,
    grant: SharedGrant,
    /// The vault's row as this one read or last wrote it.
    sealed: Mutex<Zeroizing<String>>,
}

impl Held {
    fn read(store: &VaultStore, provider: Provider) -> Result<Self, MobileError> {
        let sealed = sealed_grant(store, provider)?;
        Ok(Self {
            app: registered_app(provider, &sealed),
            grant: Arc::new(Mutex::new(Grant::from_stored(&sealed))),
            sealed: Mutex::new(sealed),
        })
    }

    /// Whether the vault still holds this access, and not one of a sign-in
    /// since, or none.
    fn is_current(&self, store: &VaultStore) -> Result<bool, MobileError> {
        let sealed = self.sealed.lock().unwrap_or_else(|p| p.into_inner());
        Ok(*sealed == sealed_grant(store, self.app.provider)?)
    }

    /// Store a renewed access. The engine calls this between two requests,
    /// when nothing of the round holds the vault.
    fn save(&self, store: &Mutex<VaultStore>, grant: &str) -> Result<(), String> {
        let store = hold(store);
        if !self.is_current(&store).map_err(|e| e.to_string())? {
            return Err("The backup was changed meanwhile".into());
        }
        let renewed = with_registration(grant, &self.app);
        store.set_sync_cloud_grant(self.app.provider.token(), &renewed).map_err(|e| e.to_string())?;
        *self.sealed.lock().unwrap_or_else(|p| p.into_inner()) = renewed;
        Ok(())
    }

    /// End the access at the service too, where it offers that. The vault
    /// has forgotten it already, so nobody waits for this.
    fn give_back(self) {
        std::thread::spawn(move || {
            sync::tls();
            match tokio::runtime::Builder::new_current_thread().enable_all().build() {
                Ok(runtime) => runtime.block_on(cloud::revoke(&self.app, &self.grant)),
                Err(e) => tracing::warn!("backup: the access was not given back: {e}"),
            }
        });
    }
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
/// it may have changed the vault. `held` is this function's own, from one
/// round to the next.
pub(crate) async fn round(store: &Arc<Mutex<VaultStore>>, held: &mut Option<Held>) -> Result<bool, MobileError> {
    let (connected, passphrase, device, access) = {
        let store = hold(store);
        let Some(connected) = connection(&store)? else {
            *held = None;
            return Ok(false);
        };
        let access = match held.take() {
            Some(held) if held.app.provider == connected.provider && held.is_current(&store)? => held,
            _ => Held::read(&store, connected.provider)?,
        };
        let passphrase = Zeroizing::new(store.get_sync_sftp_passphrase()?.unwrap_or_default());
        (connected, passphrase, sync::device_name(&store), access)
    };
    let access = held.insert(access);
    let key = key_of(passphrase).await?;
    let target = Target { place: connected.place.clone(), folder: connected.folder.clone() };
    let save = |grant: &str| access.save(store, grant);
    let auth = Auth { app: &access.app, grant: &access.grant, save: &save };
    let result = cloud::sync_round(&target, &auth, Arc::clone(store), *key, &device)
        .await
        .map_err(|e| describe(connected.provider, e));
    let store = hold(store);
    // Disconnected or signed in again meanwhile: how this one ended says
    // nothing about the backup there is now.
    if connection(&store)?.as_ref() != Some(&connected) || !access.is_current(&store)? {
        return Ok(false);
    }
    let changed = result.is_ok();
    note(&store, result.map(|_| ()))?;
    Ok(changed)
}
