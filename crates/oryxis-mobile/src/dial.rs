//! What one dial needs, read from the vault in one pass so the lock is
//! never held across the network. The order (group inheritance, then the
//! identity, then the host's own row, then each hop the same way) is the
//! desktop's (`connect_methods.rs`): a host must not log in differently
//! depending on the device.

use std::collections::HashMap;

use oryxis_core::models::connection::{AuthMethod, Connection, ConnectionProtocol};
use oryxis_core::models::{Group, Identity, SshKey};
use oryxis_ssh::{known_host_status, ConnectionResolver, KeyMaterial, SshEngine};
use oryxis_telnet::{TelnetConfig, TelnetTls};
use oryxis_vault::VaultStore;
use uuid::Uuid;

use crate::protocol::{protocol_of, HostProtocol};
use crate::MobileError;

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
}

impl DialPlan {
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
    Telnet(Box<TelnetConfig>),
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
            Ok(Way::Telnet(Box::new(TelnetConfig {
                host: conn.hostname,
                port: conn.port,
                username: conn.username.filter(|u| !u.trim().is_empty()),
                password: password.filter(|p| !p.is_empty()),
                term: conn.terminal_type.filter(|t| !t.trim().is_empty()).unwrap_or(usual.term.clone()),
                encoding: conn.encoding,
                address_family: conn.address_family,
                tls,
                ..usual
            })))
        }
        HostProtocol::Other => Err(MobileError::Invalid("This host cannot be opened on this device".into())),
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
    vault.apply_effective(&mut conn, &rows.groups, &rows.identities);
    let credentials = credentials(vault, &conn, &rows)?;
    let resolver = hops(vault, &mut conn, &all, &rows)?;

    let known = vault.list_known_hosts()?;
    let env = conn
        .env_vars
        .iter()
        .filter(|e| !e.key.trim().is_empty())
        .map(|e| (e.key.clone(), e.value.clone()))
        .collect();
    let totp = vault.get_connection_totp_secret(&conn.id)?;
    // No command-proxy consent is wired, so the engine refuses to run one:
    // a proxy command synced from a desktop names a desktop's programs.
    let engine = SshEngine::new()
        .with_host_key_check(std::sync::Arc::new(move |host, port, kind, fingerprint| {
            known_host_status(&known, host, port, kind, fingerprint)
        }))
        .with_totp_secret(totp.as_deref())
        // A host saved without a password asks for one, instead of failing.
        .with_auto_interactive_fallback(true)
        .with_keepalive(Some(KEEPALIVE))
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
    Ok(DialPlan { conn, engine, credentials, resolver })
}

/// CHOSEN: under the idle timeout of common mobile carrier NATs, without
/// waking the radio more often than a chatty shell does.
const KEEPALIVE: std::time::Duration = std::time::Duration::from_secs(30);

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
