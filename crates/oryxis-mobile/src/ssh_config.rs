//! Hosts from the `~/.ssh/config` of a computer.

use oryxis_core::models::connection::{AuthMethod, Connection, ProxyType};
use oryxis_core::ssh_config::{link_proxy_jumps, parse_for, to_connection, SshConfigHost};

use crate::vault::parse_optional;
use crate::{MobileError, MobileVault};

/// CHOSEN: far more hosts than anybody writes down.
const MAX_HOSTS: usize = 2_000;

/// One host of the file, before anything is saved.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ConfigHost {
    pub label: String,
    pub hostname: String,
    pub port: u16,
    pub username: Option<String>,
    /// It names a key, which stayed on the computer.
    pub names_key: bool,
    /// It is reached through a program, which a phone cannot run.
    pub needs_program: bool,
    /// The host it is reached through.
    pub jump_host: Option<String>,
    /// The vault has a host of this name, or for the same login.
    pub known: bool,
}

fn read(text: &str) -> Vec<SshConfigHost> {
    // `~` is a folder of the computer the file is from.
    let mut hosts = parse_for(text, None);
    hosts.retain(|h| !h.alias.is_empty());
    hosts.truncate(MAX_HOSTS);
    hosts
}

/// As a phone can use it: the key's file is noted, not looked for.
fn to_host(host: &SshConfigHost) -> Connection {
    let mut conn = to_connection(host);
    if let Some(file) = conn.identity_file.take() {
        conn.use_disk_key = false;
        conn.auth_method = AuthMethod::Auto;
        let notes = conn.notes.take().unwrap_or_default();
        conn.notes = Some(format!("{notes}\nIdentityFile: {file}"));
    }
    conn
}

#[uniffi::export]
impl MobileVault {
    /// What an import of this file could add, in the file's order.
    pub fn read_ssh_config(&self, text: String) -> Result<Vec<ConfigHost>, MobileError> {
        let here = self.unlocked()?.list_connections()?;
        Ok(read(&text)
            .iter()
            .map(|host| {
                let conn = to_host(host);
                ConfigHost {
                    known: here.iter().any(|c| {
                        c.label == conn.label
                            || (&c.hostname, c.port, &c.username) == (&conn.hostname, conn.port, &conn.username)
                    }),
                    names_key: !host.identity_files.is_empty(),
                    needs_program: matches!(conn.proxy.map(|p| p.proxy_type), Some(ProxyType::Command(_))),
                    jump_host: host.proxy_jump.clone(),
                    label: conn.label,
                    hostname: conn.hostname,
                    port: conn.port,
                    username: conn.username,
                }
            })
            .collect())
    }

    /// Save the hosts at these places of `read_ssh_config`'s list. `key_id`
    /// is what they log in with; without one, each asks for a password.
    pub fn import_ssh_config(
        &self,
        text: String,
        chosen: Vec<u32>,
        key_id: Option<String>,
    ) -> Result<(), MobileError> {
        let store = self.unlocked()?;
        let key_id = parse_optional(key_id.as_deref())?;
        let hosts = read(&text);
        let picked: Vec<SshConfigHost> =
            chosen.iter().filter_map(|i| hosts.get(usize::try_from(*i).ok()?).cloned()).collect();
        let mut conns: Vec<Connection> = picked.iter().map(to_host).collect();
        link_proxy_jumps(&picked, &mut conns);
        for conn in &mut conns {
            conn.key_id = key_id;
            store.save_connection(conn, None)?;
        }
        Ok(())
    }
}
