use std::sync::{Arc, Mutex, MutexGuard};

use oryxis_core::models::connection::{AuthMethod, Connection};
use oryxis_core::models::Group;
use oryxis_core::os_brand;
use oryxis_vault::VaultStore;
use uuid::Uuid;

use crate::desktop::{self, RemoteDesktop};
use crate::prompts::secret;
use crate::protocol::{self, HostProtocol, MoshSettings, TelnetSettings};
use crate::session::{self, CommandResult, SessionListener, TerminalSession};
use crate::sync::Live;
use crate::{dial, options, ConnectPrompts, HostOptions, MobileError, SyncListener};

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
    pub key_id: Option<String>,
    pub identity_id: Option<String>,
    /// The group's full path, `Work / Web`.
    pub group: Option<String>,
    /// The hosts it is reached through, first hop first.
    pub jump_hosts: Vec<String>,
    /// Its system, or the icon picked for it on a desktop.
    pub brand: Option<HostBrand>,
    /// Whether this device can open a shell on it.
    pub supported: bool,
    pub options: HostOptions,
    /// When a shell was last opened on it, in Unix seconds.
    #[uniffi(default = None)]
    pub last_used: Option<i64>,
    pub protocol: HostProtocol,
    pub mosh: MoshSettings,
    pub telnet: TelnetSettings,
    /// Set for a remote desktop.
    #[uniffi(default = None)]
    pub desktop: Option<RemoteDesktop>,
}

/// What a host is drawn with.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HostBrand {
    /// The name of a file in `resources/icons/brand/`.
    pub icon: String,
    /// `0xRRGGBB`, behind the icon.
    pub color: u32,
}

/// The desktop's order: the picked icon, the detected system, a hint in the
/// username. The desktop's icons that are no brand have no picture here.
fn brand_of(conn: &Connection) -> Option<HostBrand> {
    let picked = conn.custom_icon.as_deref().and_then(os_brand::canonical_brand_id);
    let detected = || conn.detected_os.as_deref().map(|os| os_brand::canonical_brand_id(os).unwrap_or("linux"));
    let hinted = || conn.username.as_deref().and_then(os_brand::infer_from_username);
    let own = options::color_of(conn);
    // Tux on the picked colour, before the system is known.
    let icon = picked.or_else(detected).or_else(hinted).or(own.map(|_| "linux"))?;
    let color = own.or_else(|| os_brand::brand_color(icon).map(|(r, g, b)| u32::from_be_bytes([0, r, g, b])))?;
    Some(HostBrand { icon: icon.to_owned(), color })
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
    pub key_id: Option<String>,
    /// Logs in as this identity; its password and key win over the host's.
    pub identity_id: Option<String>,
    /// A group's name or path; one that does not exist is created.
    pub group: Option<String>,
    pub jump_hosts: Vec<String>,
    /// `None` keeps what an existing host has.
    #[uniffi(default = None)]
    pub options: Option<HostOptions>,
    /// `None` keeps the stored password, an empty text removes it.
    #[uniffi(default = None)]
    pub proxy_password: Option<String>,
    /// `None` keeps the host's own; a new one is reached over SSH.
    #[uniffi(default = None)]
    pub protocol: Option<HostProtocol>,
    /// `None` keeps the settings that are there.
    #[uniffi(default = None)]
    pub mosh: Option<MoshSettings>,
    #[uniffi(default = None)]
    pub telnet: Option<TelnetSettings>,
    /// Makes the host this remote desktop. `None` leaves the kind of an
    /// existing host as it is.
    #[uniffi(default = None)]
    pub desktop: Option<RemoteDesktop>,
}

/// One vault file. Safe to call from any thread; the calls that touch the
/// file or derive a key block, so the app makes them off the main thread.
#[derive(uniffi::Object)]
pub struct MobileVault {
    store: Arc<Mutex<VaultStore>>,
    pub(crate) live: Mutex<Option<Live>>,
    pub(crate) listener: Mutex<Option<Arc<dyn SyncListener>>>,
}

impl MobileVault {
    fn store(&self) -> MutexGuard<'_, VaultStore> {
        self.store.lock().unwrap_or_else(|p| p.into_inner())
    }

    /// For a dial, which pins the host key once the person trusts it.
    pub(crate) fn shared_store(&self) -> Arc<Mutex<VaultStore>> {
        Arc::clone(&self.store)
    }

    pub(crate) fn unlocked(&self) -> Result<MutexGuard<'_, VaultStore>, MobileError> {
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
        Ok(Arc::new(Self {
            store: Arc::new(Mutex::new(store)),
            live: Mutex::default(),
            listener: Mutex::default(),
        }))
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

    /// Also ends the sync, whose handle has a key of its own.
    pub fn lock(&self) {
        self.store().lock();
        self.stop_sync();
    }

    pub fn hosts(&self) -> Result<Vec<Host>, MobileError> {
        let store = self.unlocked()?;
        let with_password = store.list_connection_ids_with_password()?;
        let groups = store.list_groups()?;
        let mut hosts: Vec<Host> = store
            .list_connections()?
            .into_iter()
            .map(|c| Ok(Host {
                options: options::read(&store, &c)?,
                brand: brand_of(&c),
                last_used: c.last_used.map(|t| t.timestamp()),
                desktop: desktop::remote_desktop_of(&c),
                id: c.id.to_string(),
                has_password: with_password.contains(&c.id),
                supported: protocol::protocol_of(&c) != HostProtocol::Other,
                protocol: protocol::protocol_of(&c),
                mosh: protocol::mosh_of(&c),
                telnet: protocol::telnet_of(&c),
                auth: auth_of(&c.auth_method),
                key_id: c.key_id.map(|id| id.to_string()),
                identity_id: c.identity_id.map(|id| id.to_string()),
                group: c.group_id.map(|id| Group::path_of(&groups, id)).filter(|p| !p.is_empty()),
                jump_hosts: c.jump_chain.iter().map(Uuid::to_string).collect(),
                label: c.label,
                hostname: c.hostname,
                port: c.port,
                username: c.username.filter(|u| !u.is_empty()),
            }))
            .collect::<Result<_, MobileError>>()?;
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
        let before = conn.clone();
        conn.label = label.to_owned();
        if conn.hostname != hostname {
            // Another machine, for all we know.
            conn.detected_os = None;
        }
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
        conn.key_id = parse_optional(draft.key_id.as_deref())?;
        conn.identity_id = parse_optional(draft.identity_id.as_deref())?;
        conn.jump_chain = draft.jump_hosts.iter().map(|id| parse_id(id)).collect::<Result<_, _>>()?;
        if conn.jump_chain.contains(&conn.id) {
            return Err(MobileError::Invalid("A host cannot be reached through itself".into()));
        }
        if let Some(options) = draft.options {
            options::apply(&mut conn, options)?;
        }
        let chosen = draft.protocol.unwrap_or_else(|| protocol::protocol_of(&conn));
        protocol::apply(&mut conn, chosen, draft.mosh, draft.telnet);
        conn.group_id = group_id(&store, draft.group.as_deref())?;
        if let Some(desktop) = &draft.desktop {
            desktop::apply(desktop, &mut conn)?;
        }
        // Or a refresh from the cloud it came from would undo the edit.
        conn.mark_customized_since(&before);
        // The sync keeps the newest edit by this stamp, and the store
        // writes it as given.
        conn.updated_at = chrono::Utc::now();
        let password = draft.password.map(secret);
        store.save_connection(&conn, password.as_ref().map(|p| p.as_str()))?;
        options::seal(&store, &conn, draft.proxy_password)?;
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
        let way = {
            let store = self.unlocked()?;
            let id = parse_id(&host_id)?;
            let way = dial::way(&store, id)?;
            if let Err(e) = store.mark_connection_used(&id, chrono::Utc::now()) {
                tracing::warn!("could not note the host as used: {e}");
            }
            way
        };
        session::open(way, self.shared_store(), cols, rows, prompts, listener).await
    }

    /// Run one command on a host and return what it printed.
    pub async fn run_command(
        &self,
        host_id: String,
        command: String,
        prompts: Arc<dyn ConnectPrompts>,
    ) -> Result<CommandResult, MobileError> {
        let plan = dial::plan(&*self.unlocked()?, parse_id(&host_id)?)?;
        let vault = self.shared_store();
        session::with_room(move || session::run(plan, vault, command, prompts)).await
    }
}

pub(crate) fn parse_id(id: &str) -> Result<Uuid, MobileError> {
    Uuid::parse_str(id).map_err(|_| MobileError::Invalid(format!("{id:?} is not an id")))
}

pub(crate) fn parse_optional(id: Option<&str>) -> Result<Option<Uuid>, MobileError> {
    id.map(parse_id).transpose()
}

fn group_id(store: &VaultStore, path: Option<&str>) -> Result<Option<Uuid>, MobileError> {
    let Some(path) = path.map(str::trim).filter(|p| !p.is_empty()) else { return Ok(None) };
    let mut groups = store.list_groups()?;
    let mut created = Vec::new();
    let id = Group::resolve_or_create_path(&mut groups, path, &mut created);
    for group in &created {
        store.save_group(group)?;
    }
    Ok(id)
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
