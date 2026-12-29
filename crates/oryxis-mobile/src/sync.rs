//! Sync with the person's other devices, and the scheduler that runs it
//! and the backup in turn, for as long as the vault is unlocked.
//!
//! The engine is the desktop's (`oryxis_sync::SyncEngine`). It works on a
//! vault handle of its own: a round that saw the vault lock under it would
//! read every password as removed, and say so to the other devices.

use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use oryxis_sync::{DeviceIdentity, SyncConfig, SyncEngine, SyncEvent, SyncHandle, SyncMode};
use oryxis_vault::VaultStore;
use tokio::sync::{mpsc, Notify};
use tokio::task::AbortHandle;
use uuid::Uuid;

use crate::backup::{self, setting, SECRETS};
use crate::vault::parse_id;
use crate::{MobileError, MobileVault};

// The desktop's keys.
const ENABLED: &str = "sync_enabled";
const SERVER: &str = "sync_signaling_url";
const TOKEN: &str = "sync_signaling_token";
const DEVICE_NAME: &str = "sync_device_name";

/// Between two rounds when nothing changes here, as on the desktop.
const INTERVAL: Duration = Duration::from_secs(300);
/// After an edit, so that a few in a row make one round.
const SETTLE: Duration = Duration::from_secs(2);

/// The crypto the HTTPS clients use. Asked for before each first use:
/// installing it twice does nothing.
pub(crate) fn tls() {
    let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
}

pub(crate) fn device_name(store: &VaultStore) -> String {
    setting(store, DEVICE_NAME).ok().flatten().unwrap_or_else(|| "Android".into())
}

/// Told when there is something new to read. Called from any thread.
#[uniffi::export(with_foreign)]
pub trait SyncListener: Send + Sync {
    /// `vault`: hosts and the like may have changed, not only the status.
    fn changed(&self, vault: bool);
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SyncSettings {
    pub enabled: bool,
    /// The relay's address; empty syncs on the same network only.
    pub server: String,
    pub token: String,
    pub device_name: String,
    /// Send passwords and private keys too, to the backup as well.
    pub secrets: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Peer {
    pub id: String,
    pub name: String,
    /// Milliseconds since 1970.
    pub last_synced: Option<i64>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SyncStatus {
    /// A round is running.
    pub working: bool,
    pub peers: Vec<Peer>,
    /// Oryxis devices seen on this network and not paired yet.
    pub nearby: Vec<String>,
    /// Why the relay does not work.
    pub server_error: Option<String>,
}

/// What the other device needs to pair with this one.
#[derive(Debug, Clone, uniffi::Record)]
pub struct PairingOffer {
    pub code: String,
    pub link: String,
}

#[derive(Default)]
struct State {
    working: bool,
    nearby: HashMap<Uuid, SocketAddr>,
    peer_errors: HashMap<Uuid, String>,
    server_error: Option<String>,
}

/// What runs while the vault is unlocked. Dropping it stops everything
/// and forgets its key.
pub(crate) struct Live {
    engine: Option<SyncEngine>,
    state: Arc<Mutex<State>>,
    nudge: Arc<Notify>,
    tasks: Vec<AbortHandle>,
}

impl Drop for Live {
    fn drop(&mut self) {
        for task in &self.tasks {
            task.abort();
        }
        if let Some(engine) = &mut self.engine {
            engine.stop();
        }
    }
}

fn hold<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|p| p.into_inner())
}

impl Live {
    /// Must run inside the runtime.
    fn start(store: VaultStore, listener: Arc<dyn SyncListener>) -> Result<Self, MobileError> {
        tls();
        let enabled = setting(&store, ENABLED)?.as_deref() == Some("true");
        let server = setting(&store, SERVER)?;
        let token = setting(&store, TOKEN)?;
        let identity = enabled
            .then(|| DeviceIdentity::load_or_generate(&store, &device_name(&store)))
            .transpose()
            .map_err(failed)?;
        let store = Arc::new(Mutex::new(store));
        let mut live = Self { engine: None, state: Arc::default(), nudge: Arc::default(), tasks: Vec::new() };
        if let Some(identity) = identity {
            let config = SyncConfig {
                enabled: true,
                // The rounds are this module's, one after another with the
                // backup's.
                mode: SyncMode::Manual,
                signaling_url: server,
                signaling_token: token,
                ..SyncConfig::default()
            };
            let mut engine = SyncEngine::new(config, identity, Arc::clone(&store));
            let events = engine.take_events();
            engine.start().map_err(failed)?;
            if let Some(events) = events {
                let watching = watch(events, Arc::clone(&live.state), Arc::clone(&live.nudge), Arc::clone(&listener));
                live.tasks.push(tokio::spawn(watching).abort_handle());
            }
            live.engine = Some(engine);
        }
        let handle = live.engine.as_ref().map(SyncEngine::handle);
        let rounds = run(store, handle, Arc::clone(&live.state), Arc::clone(&live.nudge), listener);
        live.tasks.push(tokio::spawn(rounds).abort_handle());
        Ok(live)
    }
}

async fn run(
    store: Arc<Mutex<VaultStore>>,
    engine: Option<SyncHandle>,
    state: Arc<Mutex<State>>,
    nudge: Arc<Notify>,
    listener: Arc<dyn SyncListener>,
) {
    let mut held = None;
    loop {
        hold(&state).working = true;
        listener.changed(false);
        // Devices first: what they bring goes into the same backup.
        if let Some(engine) = &engine
            && let Err(e) = engine.sync_now().await
        {
            tracing::warn!("sync: the round failed: {e}");
        }
        let changed = backup::round(&store, &mut held).await.unwrap_or_else(|e| {
            tracing::warn!("backup: the round failed: {e}");
            false
        });
        hold(&state).working = false;
        listener.changed(changed);
        tokio::select! {
            () = tokio::time::sleep(INTERVAL) => {}
            () = nudge.notified() => tokio::time::sleep(SETTLE).await,
        }
    }
}

async fn watch(
    mut events: mpsc::UnboundedReceiver<SyncEvent>,
    state: Arc<Mutex<State>>,
    nudge: Arc<Notify>,
    listener: Arc<dyn SyncListener>,
) {
    while let Some(event) = events.recv().await {
        let vault = {
            let mut state = hold(&state);
            match event {
                SyncEvent::PeerDiscovered { device_id, addr, .. } => {
                    state.nearby.insert(device_id, addr);
                    false
                }
                SyncEvent::PairingCompleted { .. } => {
                    nudge.notify_one();
                    false
                }
                SyncEvent::SyncCompleted { peer_id, .. } => {
                    state.peer_errors.remove(&peer_id);
                    true
                }
                SyncEvent::SyncFailed { peer_id, error } => {
                    state.peer_errors.insert(peer_id, error);
                    false
                }
                SyncEvent::VersionMismatch { peer_id, .. } => {
                    state.peer_errors.insert(peer_id, "It runs another version of Oryxis. Update both.".into());
                    false
                }
                SyncEvent::SignalingRegistered { .. } => {
                    state.server_error = None;
                    false
                }
                SyncEvent::SignalingFailed { reason } => {
                    state.server_error = Some(reason);
                    false
                }
                _ => continue,
            }
        };
        listener.changed(vault);
    }
}

fn failed(e: oryxis_sync::SyncError) -> MobileError {
    MobileError::Sync(e.to_string())
}

/// The token goes with every request, so the address must be `https`, but
/// for a relay on the person's own network.
fn check_server(server: &str) -> Result<(), MobileError> {
    let private = |host: &str| match host.trim_matches(['[', ']']).parse() {
        Ok(IpAddr::V4(ip)) => ip.is_private() || ip.is_loopback(),
        Ok(IpAddr::V6(ip)) => ip.is_loopback() || ip.is_unique_local(),
        Err(_) => false,
    };
    let url = url::Url::parse(server).ok();
    let fine = url.is_some_and(|url| match (url.scheme(), url.host_str()) {
        ("https", Some(_)) => true,
        ("http", Some(host)) => private(host),
        _ => false,
    });
    if fine { Ok(()) } else { Err(MobileError::Invalid("The relay's address must start with https://".into())) }
}

impl MobileVault {
    fn live(&self) -> MutexGuard<'_, Option<Live>> {
        hold(&self.live)
    }

    fn engine(&self) -> Result<SyncHandle, MobileError> {
        let handle = self.live().as_ref().and_then(|live| live.engine.as_ref().map(SyncEngine::handle));
        handle.ok_or_else(|| MobileError::Sync("Turn sync on first".into()))
    }

    /// Start again with the settings as they are now, if it was started.
    pub(crate) async fn restart_sync(&self) -> Result<(), MobileError> {
        let Some(listener) = hold(&self.listener).clone() else { return Ok(()) };
        // The old one first: it holds the port the new one asks for.
        drop(self.live().take());
        let store = self.unlocked()?.second_handle()?;
        let started = Live::start(store, listener)?;
        let mut live = self.live();
        // Locked in between: `started` is dropped, and with it its key.
        if !self.is_locked() {
            *live = Some(started);
        }
        Ok(())
    }

    pub(crate) fn stop_sync(&self) {
        drop(self.live().take());
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    /// Sync and back up until the vault locks.
    pub async fn start_sync(&self, listener: Arc<dyn SyncListener>) -> Result<(), MobileError> {
        *hold(&self.listener) = Some(listener);
        self.restart_sync().await
    }

    pub async fn save_sync_settings(&self, settings: SyncSettings) -> Result<(), MobileError> {
        let server = settings.server.trim();
        if !server.is_empty() {
            check_server(server)?;
        }
        {
            let store = self.unlocked()?;
            let on = |yes| if yes { "true" } else { "false" };
            store.set_setting(ENABLED, on(settings.enabled))?;
            store.set_setting(SERVER, server)?;
            store.set_setting(TOKEN, settings.token.trim())?;
            store.set_setting(DEVICE_NAME, settings.device_name.trim())?;
            store.set_setting(SECRETS, on(settings.secrets))?;
        }
        self.restart_sync().await
    }

    /// Pair with the device that made `link`, through the relay.
    pub async fn pair_with_link(&self, link: String) -> Result<(), MobileError> {
        self.engine()?.join_pairing_remote(link.trim()).await.map_err(failed)
    }

    /// Pair with a device on this network that shows `code`.
    pub async fn pair_nearby(&self, address: String, code: String) -> Result<(), MobileError> {
        let address = address.trim().parse().map_err(|_| {
            MobileError::Invalid("Write the address as the other device shows it, like 192.168.1.5:40123".into())
        })?;
        self.engine()?.join_pairing(address, code.trim().to_owned()).await.map_err(failed)
    }
}

#[uniffi::export]
impl MobileVault {
    /// Something changed here: run a round soon.
    pub fn sync_soon(&self) {
        if let Some(live) = &*self.live() {
            live.nudge.notify_one();
        }
    }

    pub fn sync_settings(&self) -> Result<SyncSettings, MobileError> {
        let store = self.unlocked()?;
        Ok(SyncSettings {
            enabled: setting(&store, ENABLED)?.as_deref() == Some("true"),
            server: setting(&store, SERVER)?.unwrap_or_default(),
            token: setting(&store, TOKEN)?.unwrap_or_default(),
            device_name: device_name(&store),
            secrets: setting(&store, SECRETS)?.as_deref() == Some("true"),
        })
    }

    pub fn sync_status(&self) -> Result<SyncStatus, MobileError> {
        let peers = self.unlocked()?.list_sync_peers()?;
        let live = self.live();
        let state = live.as_ref().map(|live| hold(&live.state));
        let mut nearby: Vec<String> = state
            .iter()
            .flat_map(|s| &s.nearby)
            .filter(|(id, _)| !peers.iter().any(|p| p.peer_id == **id))
            .map(|(_, addr)| addr.to_string())
            .collect();
        nearby.sort();
        Ok(SyncStatus {
            working: state.as_ref().is_some_and(|s| s.working),
            server_error: state.as_ref().and_then(|s| s.server_error.clone()),
            nearby,
            peers: peers
                .into_iter()
                .map(|p| Peer {
                    id: p.peer_id.to_string(),
                    error: state.as_ref().and_then(|s| s.peer_errors.get(&p.peer_id).cloned()),
                    name: p.device_name,
                    last_synced: p.last_synced_at.map(|at| at.timestamp_millis()),
                })
                .collect(),
        })
    }

    /// Show a code for another device to join with. It works once, for a
    /// few minutes.
    pub fn offer_pairing(&self) -> Result<PairingOffer, MobileError> {
        let engine = self.engine()?;
        let code = engine.start_hosting_pairing();
        Ok(PairingOffer { link: engine.pairing_link(&code), code })
    }

    pub fn cancel_pairing(&self) {
        if let Ok(engine) = self.engine() {
            engine.cancel_hosting_pairing();
        }
    }

    pub fn remove_peer(&self, id: String) -> Result<(), MobileError> {
        Ok(self.unlocked()?.delete_sync_peer(&parse_id(&id)?)?)
    }
}

/// Whether `text` is a link [`MobileVault::pair_with_link`] takes.
#[uniffi::export]
pub fn is_pairing_link(text: String) -> bool {
    oryxis_sync::parse_pairing_link(&text).is_some()
}
