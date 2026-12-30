//! Port forwards: the rules a vault holds, and the ones that are on.

use std::sync::Arc;
use std::time::Duration;

use oryxis_core::models::port_forward_rule::{ForwardKind, LocalBind, PortForwardRule};
use oryxis_ssh::{ForwardConn, ForwardSession};
use tokio::sync::watch;

use crate::library::named;
use crate::vault::{parse_id, parse_optional};
use crate::{dial, prompts, ConnectPrompts, MobileError, MobileVault};

/// CHOSEN: how soon the app learns that a connection is gone. Only looks at
/// a flag, so it wakes no radio.
const LOOK: Duration = Duration::from_secs(2);

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ForwardDirection {
    /// A port on this phone leads to an address the server reaches.
    Local,
    /// A port on the server leads to an address this phone reaches.
    Remote,
    /// A SOCKS proxy on this phone.
    Dynamic,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Forward {
    pub id: String,
    pub label: String,
    pub direction: ForwardDirection,
    pub host_id: String,
    pub listen_host: String,
    pub listen_port: u16,
    /// Empty for a SOCKS proxy.
    pub target_host: String,
    pub target_port: u16,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ForwardDraft {
    /// `None` creates a rule.
    pub id: Option<String>,
    pub label: String,
    pub direction: ForwardDirection,
    pub host_id: String,
    pub listen_host: String,
    pub listen_port: u16,
    pub target_host: String,
    pub target_port: u16,
}

/// Whether only programs on the device that listens can use the port.
#[uniffi::export]
pub fn stays_on_device(listen_host: String) -> bool {
    LocalBind::parse(&listen_host).is_loopback()
}

/// Implemented by the app. Called from a background thread.
#[uniffi::export(with_foreign)]
pub trait ForwardListener: Send + Sync {
    /// The connection was lost, or the forward was stopped.
    fn stopped(&self);
}

/// A forward that is on.
#[derive(uniffi::Object)]
pub struct RunningForward {
    /// Dropped, it stops too.
    forward: ForwardSession,
}

#[uniffi::export(async_runtime = "tokio")]
impl RunningForward {
    pub async fn stop(&self) {
        self.forward.cancel().await;
    }
}

#[uniffi::export]
impl MobileVault {
    pub fn forwards(&self) -> Result<Vec<Forward>, MobileError> {
        let mut rules: Vec<Forward> = self
            .unlocked()?
            .list_port_forward_rules()?
            .into_iter()
            .map(|r| Forward {
                id: r.id.to_string(),
                label: r.label,
                direction: match r.kind {
                    ForwardKind::Local => ForwardDirection::Local,
                    ForwardKind::Remote => ForwardDirection::Remote,
                    ForwardKind::Dynamic => ForwardDirection::Dynamic,
                },
                host_id: r.host_id.to_string(),
                listen_host: r.listen_host,
                listen_port: r.listen_port,
                target_host: r.target_host,
                target_port: r.target_port,
            })
            .collect();
        rules.sort_by_cached_key(|r| r.label.to_lowercase());
        Ok(rules)
    }

    pub fn save_forward(&self, draft: ForwardDraft) -> Result<String, MobileError> {
        let label = named(&draft.label)?;
        let host_id = parse_id(&draft.host_id)?;
        let kind = match draft.direction {
            ForwardDirection::Local => ForwardKind::Local,
            ForwardDirection::Remote => ForwardKind::Remote,
            ForwardDirection::Dynamic => ForwardKind::Dynamic,
        };
        let target = draft.target_host.trim();
        if draft.listen_port == 0 || (kind.has_target() && draft.target_port == 0) {
            return Err(MobileError::Invalid("The port must be between 1 and 65535".into()));
        }
        if kind.has_target() && target.is_empty() {
            return Err(MobileError::Invalid("A destination address is needed".into()));
        }
        let store = self.unlocked()?;
        let mut rule = match parse_optional(draft.id.as_deref())? {
            Some(id) => store
                .list_port_forward_rules()?
                .into_iter()
                .find(|r| r.id == id)
                .ok_or_else(|| MobileError::NotFound("port forward".into()))?,
            None => PortForwardRule::new(label, kind, host_id),
        };
        rule.label = label.to_owned();
        rule.kind = kind;
        rule.host_id = host_id;
        rule.listen_host = match draft.listen_host.trim() {
            "" => "127.0.0.1".to_owned(),
            host => host.to_owned(),
        };
        rule.listen_port = draft.listen_port;
        (rule.target_host, rule.target_port) =
            if kind.has_target() { (target.to_owned(), draft.target_port) } else { Default::default() };
        rule.updated_at = chrono::Utc::now();
        store.save_port_forward_rule(&rule)?;
        Ok(rule.id.to_string())
    }

    pub fn delete_forward(&self, id: String) -> Result<(), MobileError> {
        Ok(self.unlocked()?.delete_port_forward_rule(&parse_id(&id)?)?)
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    /// Turn a rule on, over a connection of its own.
    pub async fn start_forward(
        &self,
        id: String,
        prompts: Arc<dyn ConnectPrompts>,
        listener: Arc<dyn ForwardListener>,
    ) -> Result<Arc<RunningForward>, MobileError> {
        let id = parse_id(&id)?;
        let (rule, plan) = {
            let store = self.unlocked()?;
            let rule = store
                .list_port_forward_rules()?
                .into_iter()
                .find(|r| r.id == id)
                .ok_or_else(|| MobileError::NotFound("port forward".into()))?;
            let plan = dial::plan(&store, rule.host_id)?;
            (rule, plan)
        };
        // A rule made on a desktop may name one.
        if rule.kind != ForwardKind::Remote && rule.listen_port < 1024 {
            return Err(MobileError::Invalid("On a phone, an app can only listen on ports from 1024 up".into()));
        }
        let engine = prompts::attach(plan.engine.clone(), self.shared_store(), prompts, &plan.conn.label);
        let (connection, forward) = crate::session::with_room(move || async move {
            let connection = engine
                .connect_forward_conn(&plan.conn, plan.password(), plan.key(), plan.resolver.as_ref())
                .await?;
            let forward = connection.attach(&rule).await?;
            Ok((connection, forward))
        })
        .await?;
        tokio::spawn(watch(connection, forward.subscribe_cancel(), listener));
        Ok(Arc::new(RunningForward { forward }))
    }
}

async fn watch(connection: ForwardConn, mut cancelled: watch::Receiver<bool>, listener: Arc<dyn ForwardListener>) {
    while connection.is_alive() {
        // Any answer but the timeout: it was stopped, or let go of.
        if tokio::time::timeout(LOOK, cancelled.changed()).await.is_ok() {
            break;
        }
    }
    listener.stopped();
}
