//! What one dial needs, read from the vault in one pass so the lock is
//! never held across the network. The order (group inheritance, then the
//! identity, then the host's own row, then each hop the same way) is the
//! desktop's (`connect_methods.rs`): a host must not log in differently
//! depending on the device.

use std::collections::HashMap;
use std::time::Duration;

use oryxis_core::models::connection::{AuthMethod, Connection, ConnectionProtocol, ProxyType};
use oryxis_core::models::{Group, Identity, SshKey};
use oryxis_ssh::{known_host_status, ConnectionResolver, KeyMaterial, SshEngine};
use oryxis_telnet::{TelnetConfig, TelnetTls};
use oryxis_vault::VaultStore;
use uuid::Uuid;

use crate::protocol::{protocol_of, HostProtocol};
use crate::terminal::Palette;
use crate::{appearance, MobileError};

#[derive(Default)]
struct Credentials {
    password: Option<String>,
    private_key: Option<String>,
    certificate: Option<String>,
}

pub(crate) struct DialPlan {
    pub conn: Connection,
    pub engine: SshEngine,
    credentials: Credentials,
    pub resolver: Option<ConnectionResolver>,
    pub startup: Option<Startup>,
    /// The host's own colours, or its group's.
    pub palette: Option<Palette>,
}

/// What happens first in a new shell.
pub(crate) enum Startup {
    Command(String),
    /// Something a desktop would do, told instead of skipped in silence.
    LeftOut(&'static str),
}

impl DialPlan {
    /// For a shell only: files and forwards have no use for an agent.
    pub fn forward_agent(&mut self) {
        if let Some(pem) = self.credentials.private_key.as_deref().filter(|_| self.conn.agent_forwarding) {
            self.engine = self.engine.clone().with_agent_key(pem);
        }
    }

    pub fn password(&self) -> Option<&str> {
        self.credentials.password.as_deref()
    }

    pub fn key(&self) -> Option<KeyMaterial<'_>> {
        self.credentials
            .private_key
            .as_deref()
            .map(|pem| KeyMaterial::new(pem, self.credentials.certificate.as_deref()))
    }
}

/// How a host's shell is reached.
pub(crate) enum Way {
    /// Also a Mosh host's, up to its handover.
    Ssh(Box<DialPlan>),
    /// With the host's own colours, or its group's.
    Telnet(Box<TelnetConfig>, Option<Palette>),
}

pub(crate) fn way(vault: &VaultStore, id: Uuid) -> Result<Way, MobileError> {
    let mut conn = find(&vault.list_connections()?, id)?;
    match protocol_of(&conn) {
        HostProtocol::Ssh | HostProtocol::Mosh => Ok(Way::Ssh(Box::new(plan(vault, id)?))),
        HostProtocol::Telnet => {
            let rows = Rows::read(vault)?;
            vault.apply_effective(&mut conn, &rows.groups, &rows.identities);
            let password = credentials(vault, &conn, &rows)?.password;
            let tls = conn.telnet.filter(|t| t.tls).map(|t| TelnetTls { insecure: t.tls_insecure });
            let usual = TelnetConfig::default();
            let palette = palette(vault, &conn)?;
            let config = TelnetConfig {
                host: conn.hostname,
                port: conn.port,
                username: conn.username.filter(|u| !u.trim().is_empty()),
                password: password.filter(|p| !p.is_empty()),
                term: conn.terminal_type.filter(|t| !t.trim().is_empty()).unwrap_or(usual.term.clone()),
                encoding: conn.encoding,
                address_family: conn.address_family,
                tls,
                ..usual
            };
            Ok(Way::Telnet(Box::new(config), palette))
        }
        HostProtocol::Other => Err(MobileError::Invalid("This host cannot be opened on this device".into())),
    }
}

fn palette(vault: &VaultStore, conn: &Connection) -> Result<Option<Palette>, MobileError> {
    match &conn.terminal_theme {
        Some(name) => appearance::find(vault, name),
        None => Ok(None),
    }
}

fn find(all: &[Connection], id: Uuid) -> Result<Connection, MobileError> {
    all.iter().find(|c| c.id == id).cloned().ok_or_else(|| MobileError::NotFound("host".into()))
}

struct Rows {
    groups: Vec<Group>,
    identities: Vec<Identity>,
    keys: Vec<SshKey>,
}

impl Rows {
    fn read(vault: &VaultStore) -> Result<Self, MobileError> {
        Ok(Self { groups: vault.list_groups()?, identities: vault.list_identities()?, keys: vault.list_keys()? })
    }
}

/// Over SSH, for a shell, a command, files or a port forward.
pub(crate) fn plan(vault: &VaultStore, id: Uuid) -> Result<DialPlan, MobileError> {
    let all = vault.list_connections()?;
    let mut conn = find(&all, id)?;
    if conn.protocol != ConnectionProtocol::Ssh {
        return Err(MobileError::Invalid("This takes a host that is reached over SSH".into()));
    }
    let rows = Rows::read(vault)?;
    let startup = startup(vault, &conn, &rows)?;
    vault.apply_effective(&mut conn, &rows.groups, &rows.identities);
    let credentials = credentials(vault, &conn, &rows)?;
    let resolver = hops(vault, &mut conn, &all, &rows)?;

    // The proxy that is dialed belongs to whatever comes first.
    let first = resolver.as_ref().and_then(|r| r.connections.first()).unwrap_or(&conn);
    if matches!(first.proxy.as_ref().map(|p| &p.proxy_type), Some(ProxyType::Command(_))) {
        return Err(MobileError::Invalid(
            "This host is reached through a program that a computer runs. A phone cannot run it".into(),
        ));
    }

    let known = vault.list_known_hosts()?;
    let env = conn
        .env_vars
        .iter()
        .filter(|e| !e.key.trim().is_empty())
        .map(|e| (e.key.clone(), e.value.clone()))
        .collect();
    let totp = vault.get_connection_totp_secret(&conn.id)?;
    let keepalive = match conn.keepalive_interval {
        Some(seconds) => Some(Duration::from_secs(seconds.into())).filter(|d| !d.is_zero()),
        None => Some(KEEPALIVE),
    };
    // No command-proxy consent is wired, so the engine refuses to run one:
    // a proxy command synced from a desktop names a desktop's programs.
    let engine = SshEngine::new()
        .with_host_key_check(std::sync::Arc::new(move |host, port, kind, fingerprint| {
            known_host_status(&known, host, port, kind, fingerprint)
        }))
        .with_totp_secret(totp.as_deref())
        // A host saved without a password asks for one, instead of failing.
        .with_auto_interactive_fallback(true)
        .with_keepalive(keepalive)
        .with_address_family(conn.address_family)
        .with_rekey_limit_mb(conn.rekey_limit_mb)
        .with_env_vars(env)
        .with_encoding(conn.encoding.clone())
        .with_terminal_type(conn.terminal_type.clone())
        .with_algorithm_overrides(
            conn.ciphers.clone(),
            conn.kex.clone(),
            conn.macs.clone(),
            conn.host_key_algorithms.clone(),
        );
    let palette = palette(vault, &conn)?;
    Ok(DialPlan { conn, engine, credentials, resolver, startup, palette })
}

/// CHOSEN: under the idle timeout of common mobile carrier NATs, without
/// waking the radio more often than a chatty shell does.
const KEEPALIVE: Duration = Duration::from_secs(30);

/// The desktop's order: the host's snippet, its groups', its command.
fn startup(vault: &VaultStore, conn: &Connection, rows: &Rows) -> Result<Option<Startup>, MobileError> {
    // As in `apply_effective`: a group that cannot be read stops no login.
    let effective = vault.resolve_effective(conn, &rows.groups, &rows.identities).ok();
    let snippet = effective.and_then(|e| e.startup_snippet_id);
    let startup = match snippet {
        Some((id, _)) => match vault.list_snippets()?.into_iter().find(|s| s.id == id) {
            Some(s) if s.has_steps() => {
                return Ok(Some(Startup::LeftOut("The startup snippet has several steps, which only a desktop runs.")));
            }
            Some(s) => Some(s.command),
            None => None,
        },
        None => conn.initial_command.clone(),
    };
    // Mosh can run something instead of a shell, which is not to be typed at.
    if conn.mosh.as_ref().is_some_and(|m| m.is_enabled() && !m.command.trim().is_empty()) {
        return Ok(None);
    }
    let startup = startup.filter(|c| !c.trim().is_empty());
    // It is meant for the shell that the script gets to, not for whatever
    // asks the script's questions.
    let script = conn.login_script_id;
    if script.is_some() && vault.list_login_scripts()?.iter().any(|s| Some(s.id) == script) {
        return Ok(Some(Startup::LeftOut("This host has a login script, which only a desktop runs.")));
    }
    Ok(startup.map(Startup::Command))
}

fn credentials(vault: &VaultStore, conn: &Connection, rows: &Rows) -> Result<Credentials, MobileError> {
    let (password, key_id) = match conn.identity_id {
        Some(id) => (
            vault.get_identity_password(&id)?,
            rows.identities.iter().find(|i| i.id == id).and_then(|i| i.key_id),
        ),
        None => (
            vault.get_connection_password(&conn.id)?,
            conn.key_id.filter(|_| {
                matches!(
                    conn.auth_method,
                    AuthMethod::Key | AuthMethod::Auto | AuthMethod::Certificate | AuthMethod::SecurityKey
                )
            }),
        ),
    };
    let Some(key_id) = key_id else {
        return Ok(Credentials { password, ..Default::default() });
    };
    Ok(Credentials {
        password,
        private_key: vault.get_key_private(&key_id)?,
        certificate: rows.keys.iter().find(|k| k.id == key_id).and_then(|k| k.certificate.clone()),
    })
}

fn hops(
    vault: &VaultStore,
    conn: &mut Connection,
    all: &[Connection],
    rows: &Rows,
) -> Result<Option<ConnectionResolver>, MobileError> {
    if conn.jump_chain.is_empty() {
        return Ok(None);
    }
    conn.jump_chain = oryxis_core::jump_route::expanded_jump_chain(conn.id, &conn.jump_chain, all);
    let mut resolver = ConnectionResolver {
        connections: Vec::with_capacity(conn.jump_chain.len()),
        passwords: HashMap::new(),
        private_keys: HashMap::new(),
        certificates: HashMap::new(),
        proxies: HashMap::new(),
        totp_secrets: HashMap::new(),
    };
    for id in &conn.jump_chain {
        // A hop that was deleted stays in the route, and the engine names it.
        let Some(mut hop) = all.iter().find(|c| c.id == *id).cloned() else { continue };
        vault.apply_effective(&mut hop, &rows.groups, &rows.identities);
        let found = credentials(vault, &hop, rows)?;
        resolver.passwords.extend(found.password.map(|v| (*id, v)));
        resolver.private_keys.extend(found.private_key.map(|v| (*id, v)));
        resolver.certificates.extend(found.certificate.map(|v| (*id, v)));
        resolver.proxies.extend(hop.proxy.clone().map(|v| (*id, v)));
        resolver.totp_secrets.extend(vault.get_connection_totp_secret(id)?.map(|v| (*id, v)));
        resolver.connections.push(hop);
    }
    Ok(Some(resolver))
}

/// A remote desktop's host as it is dialled, the username of its own (not
/// one its group gives it), and its password.
pub(crate) fn remote_desktop(
    vault: &VaultStore,
    id: Uuid,
) -> Result<(Connection, Option<String>, Option<String>), MobileError> {
    let mut conn = vault
        .list_connections()?
        .into_iter()
        .find(|c| c.id == id && c.protocol == ConnectionProtocol::RemoteDesktop)
        .ok_or_else(|| MobileError::NotFound("host".into()))?;
    let own = conn.username.clone();
    let rows = Rows { groups: vault.list_groups()?, identities: vault.list_identities()?, keys: Vec::new() };
    vault.apply_effective(&mut conn, &rows.groups, &rows.identities);
    let password = match conn.identity_id {
        Some(id) => vault.get_identity_password(&id)?,
        None => vault.get_connection_password(&conn.id)?,
    };
    Ok((conn, own, password))
}
