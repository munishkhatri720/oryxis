use std::sync::{Arc, Mutex, MutexGuard};

use oryxis_core::models::connection::{AuthMethod, Connection, ConnectionProtocol};
use oryxis_vault::VaultStore;
use uuid::Uuid;

use crate::prompts::secret;
use crate::session::{self, CommandResult, SessionListener, TerminalSession};
use crate::{dial, ConnectPrompts, MobileError};

/// The ways of logging in the app offers. A host synced with another one
/// shows as `Other` and keeps it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum HostAuth {
    Auto,
    Password,
    Key,
    /// Ask for the password on every connection and store none.
    AskPassword,
    Other,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Host {
    pub id: String,
    pub label: String,
    pub hostname: String,
    pub port: u16,
    /// The host's own username; `None` leaves it to its group or identity.
    pub username: Option<String>,
    pub auth: HostAuth,
    pub has_password: bool,
    /// Whether this device can open it (SSH only, for now).
    pub supported: bool,
}

/// What the host editor saves. On an existing host the fields the editor
/// does not show keep their value.
#[derive(Debug, Clone, uniffi::Record)]
pub struct HostDraft {
    /// `None` creates a host.
    pub id: Option<String>,
    pub label: String,
    pub hostname: String,
    pub port: u16,
    pub username: Option<String>,
    pub auth: HostAuth,
    /// `None` keeps the stored password, an empty text removes it.
    pub password: Option<String>,
}

/// One vault file. Safe to call from any thread; the calls that touch the
/// file or derive a key block, so the app makes them off the main thread.
#[derive(uniffi::Object)]
pub struct MobileVault {
    store: Arc<Mutex<VaultStore>>,
}

impl MobileVault {
    fn store(&self) -> MutexGuard<'_, VaultStore> {
        self.store.lock().unwrap_or_else(|p| p.into_inner())
    }

    fn unlocked(&self) -> Result<MutexGuard<'_, VaultStore>, MobileError> {
        let store = self.store();
        if store.is_locked() { Err(MobileError::Locked) } else { Ok(store) }
    }
}

#[uniffi::export]
impl MobileVault {
    /// Open the file at `path` (in the app's private storage), creating it
    /// when it is not there. It starts locked.
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Arc<Self>, MobileError> {
        let store = VaultStore::open(path)?;
        Ok(Arc::new(Self { store: Arc::new(Mutex::new(store)) }))
    }

    /// Whether a password was set, so the app asks for it or sets one up.
    pub fn is_initialized(&self) -> bool {
        self.store().is_initialized()
    }

    pub fn is_locked(&self) -> bool {
        self.store().is_locked()
    }

    /// First run. A phone is lost more easily than a desktop, so unlike
    /// there a vault without a password is refused.
    pub fn create(&self, password: String) -> Result<(), MobileError> {
        let password = secret(password);
        if password.is_empty() {
            return Err(MobileError::EmptyPassword);
        }
        if self.is_initialized() {
            return Err(MobileError::AlreadyExists);
        }
        // About a second, spent before the lock is taken: the key
        // derivation is tuned to this device, as the desktop does.
        let params = oryxis_vault::calibrate_kdf();
        Ok(self.store().set_master_password_with_params(&password, params)?)
    }

    pub fn unlock(&self, password: String) -> Result<(), MobileError> {
        let password = secret(password);
        Ok(self.store().unlock(&password)?)
    }

    pub fn lock(&self) {
        self.store().lock();
    }

    pub fn hosts(&self) -> Result<Vec<Host>, MobileError> {
        let store = self.unlocked()?;
        let with_password = store.list_connection_ids_with_password()?;
        let mut hosts: Vec<Host> = store
            .list_connections()?
            .into_iter()
            .map(|c| Host {
                id: c.id.to_string(),
                has_password: with_password.contains(&c.id),
                supported: c.protocol == ConnectionProtocol::Ssh,
                auth: auth_of(&c.auth_method),
                label: c.label,
                hostname: c.hostname,
                port: c.port,
                username: c.username.filter(|u| !u.is_empty()),
            })
            .collect();
        hosts.sort_by_cached_key(|h| h.label.to_lowercase());
        Ok(hosts)
    }

    /// Save a host and return its id.
    pub fn save_host(&self, draft: HostDraft) -> Result<String, MobileError> {
        let hostname = draft.hostname.trim();
        if hostname.is_empty() {
            return Err(MobileError::Invalid("A host needs an address".into()));
        }
        if draft.port == 0 {
            return Err(MobileError::Invalid("The port must be between 1 and 65535".into()));
        }
        let label = match draft.label.trim() {
            "" => hostname,
            label => label,
        };
        let store = self.unlocked()?;
        let mut conn = match &draft.id {
            Some(id) => {
                let id = parse_id(id)?;
                store
                    .list_connections()?
                    .into_iter()
                    .find(|c| c.id == id)
                    .ok_or_else(|| MobileError::NotFound("host".into()))?
            }
            None => Connection::new(label, hostname),
        };
        conn.label = label.to_owned();
        conn.hostname = hostname.to_owned();
        conn.port = draft.port;
        conn.username = draft.username.map(|u| u.trim().to_owned()).filter(|u| !u.is_empty());
        match draft.auth {
            HostAuth::Auto => conn.auth_method = AuthMethod::Auto,
            HostAuth::Password => conn.auth_method = AuthMethod::Password,
            HostAuth::Key => conn.auth_method = AuthMethod::Key,
            HostAuth::AskPassword => conn.auth_method = AuthMethod::PasswordPrompt,
            HostAuth::Other => {}
        }
        let password = draft.password.map(secret);
        store.save_connection(&conn, password.as_ref().map(|p| p.as_str()))?;
        Ok(conn.id.to_string())
    }

    pub fn delete_host(&self, id: String) -> Result<(), MobileError> {
        Ok(self.unlocked()?.delete_connection(&parse_id(&id)?)?)
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    /// Open a shell on a host. Output arrives on `listener`.
    pub async fn connect(
        &self,
        host_id: String,
        cols: u16,
        rows: u16,
        prompts: Arc<dyn ConnectPrompts>,
        listener: Arc<dyn SessionListener>,
    ) -> Result<Arc<TerminalSession>, MobileError> {
        let plan = dial::plan(&*self.unlocked()?, parse_id(&host_id)?)?;
        session::open(plan, Arc::clone(&self.store), cols, rows, prompts, listener).await
    }

    /// Run one command on a host and return what it printed.
    pub async fn run_command(
        &self,
        host_id: String,
        command: String,
        prompts: Arc<dyn ConnectPrompts>,
    ) -> Result<CommandResult, MobileError> {
        let plan = dial::plan(&*self.unlocked()?, parse_id(&host_id)?)?;
        session::run(plan, Arc::clone(&self.store), &command, prompts).await
    }
}

fn parse_id(id: &str) -> Result<Uuid, MobileError> {
    Uuid::parse_str(id).map_err(|_| MobileError::Invalid(format!("{id:?} is not an id")))
}

fn auth_of(method: &AuthMethod) -> HostAuth {
    match method {
        AuthMethod::Auto => HostAuth::Auto,
        AuthMethod::Password => HostAuth::Password,
        AuthMethod::Key => HostAuth::Key,
        AuthMethod::PasswordPrompt => HostAuth::AskPassword,
        AuthMethod::Agent | AuthMethod::Interactive | AuthMethod::Certificate | AuthMethod::SecurityKey => {
            HostAuth::Other
        }
    }
}
