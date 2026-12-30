//! What a host has besides its address and login. The rest of it, which
//! only a desktop shows, is kept as it is when a host is saved here.

use oryxis_core::models::connection::{Connection, EnvVar, ProxyConfig, ProxyType};
use oryxis_core::models::ProxyIdentity;
use oryxis_vault::VaultStore;

use crate::prompts::secret;
use crate::vault::parse_optional;
use crate::{MobileError, MobileVault};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct EnvironmentVariable {
    pub name: String,
    pub value: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ProxyKind {
    Socks5,
    Socks4,
    Http,
    /// A program a desktop runs to reach the host. It is kept, but a phone
    /// cannot run it.
    Command,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HostProxy {
    pub kind: ProxyKind,
    pub address: String,
    pub port: u16,
    pub username: Option<String>,
    pub has_password: bool,
}

/// A proxy that several hosts share, made on a desktop.
#[derive(Debug, Clone, uniffi::Record)]
pub struct SavedProxy {
    pub id: String,
    pub label: String,
    pub kind: ProxyKind,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, uniffi::Record)]
pub struct HostOptions {
    /// Typed into every new shell. The snippet wins over it.
    pub startup_command: Option<String>,
    pub startup_snippet: Option<String>,
    pub environment: Vec<EnvironmentVariable>,
    /// Lets programs on the server log in elsewhere with this host's key.
    pub agent_forwarding: bool,
    /// Seconds between two signs of life; 0 sends none, `None` is this
    /// device's own choice.
    pub keepalive: Option<u32>,
    /// The id of a proxy in `MobileVault.proxies`. It wins over `proxy`.
    pub saved_proxy: Option<String>,
    pub proxy: Option<HostProxy>,
    pub tags: Vec<String>,
    pub notes: Option<String>,
    /// `0xRRGGBB`, behind the icon. `None` is the icon's own.
    pub color: Option<u32>,
    /// A theme of `MobileVault.terminal_themes`. `None` is its group's, or
    /// the one chosen for all shells.
    pub terminal_theme: Option<String>,
}

fn kind_of(proxy: &ProxyType) -> ProxyKind {
    match proxy {
        ProxyType::Socks5 => ProxyKind::Socks5,
        ProxyType::Socks4 => ProxyKind::Socks4,
        ProxyType::Http => ProxyKind::Http,
        ProxyType::Command(_) => ProxyKind::Command,
    }
}

/// `0xRRGGBB` of the desktop's `#RRGGBB`.
pub(crate) fn hex(text: &str) -> Option<u32> {
    let digits = text.trim().trim_start_matches('#');
    if digits.len() == 6 { u32::from_str_radix(digits, 16).ok() } else { None }
}

pub(crate) fn color_of(conn: &Connection) -> Option<u32> {
    // The icon's colour, before the accent that stands in for it.
    [&conn.custom_color, &conn.color].into_iter().flatten().find_map(|text| hex(text))
}

fn filled(text: Option<String>) -> Option<String> {
    text.map(|t| t.trim_end().to_owned()).filter(|t| !t.trim().is_empty())
}

pub(crate) fn read(store: &VaultStore, conn: &Connection) -> Result<HostOptions, MobileError> {
    let proxy = match &conn.proxy {
        Some(p) => Some(HostProxy {
            kind: kind_of(&p.proxy_type),
            address: p.host.clone(),
            port: p.port,
            username: p.username.clone().filter(|u| !u.is_empty()),
            has_password: store.get_proxy_password(&conn.id)?.is_some(),
        }),
        None => None,
    };
    Ok(HostOptions {
        startup_command: conn.initial_command.clone(),
        startup_snippet: conn.startup_snippet_id.map(|id| id.to_string()),
        environment: conn
            .env_vars
            .iter()
            .map(|e| EnvironmentVariable { name: e.key.clone(), value: e.value.clone() })
            .collect(),
        agent_forwarding: conn.agent_forwarding,
        keepalive: conn.keepalive_interval,
        saved_proxy: conn.proxy_identity_id.map(|id| id.to_string()),
        proxy,
        tags: conn.tags.clone(),
        notes: conn.notes.clone(),
        color: color_of(conn),
        terminal_theme: conn.terminal_theme.clone(),
    })
}

/// Everything but the proxy's password, which is sealed once the host is
/// saved.
pub(crate) fn apply(conn: &mut Connection, options: HostOptions) -> Result<(), MobileError> {
    let before = color_of(conn);
    conn.startup_snippet_id = parse_optional(options.startup_snippet.as_deref())?;
    conn.initial_command =
        if conn.startup_snippet_id.is_some() { None } else { filled(options.startup_command) };
    conn.env_vars = options
        .environment
        .into_iter()
        .map(|e| EnvVar { key: e.name.trim().to_owned(), value: e.value })
        .filter(|e| !e.key.is_empty())
        .collect();
    if let Some(bad) = conn.env_vars.iter().find(|e| e.key.contains(['=', '\0']) || e.value.contains('\0')) {
        return Err(MobileError::Invalid(format!("{} is not a name for a variable", bad.key)));
    }
    conn.agent_forwarding = options.agent_forwarding;
    conn.keepalive_interval = options.keepalive;
    conn.proxy_identity_id = parse_optional(options.saved_proxy.as_deref())?;
    conn.proxy = match options.proxy {
        _ if conn.proxy_identity_id.is_some() => None,
        None => None,
        // As it was: this device can neither show nor change the program.
        Some(HostProxy { kind: ProxyKind::Command, .. }) => match conn.proxy.take() {
            Some(kept) if matches!(kept.proxy_type, ProxyType::Command(_)) => Some(kept),
            _ => return Err(MobileError::Invalid("A phone cannot run a program as a proxy".into())),
        },
        Some(proxy) => Some(proxy_of(proxy)?),
    };
    let mut tags: Vec<String> = Vec::new();
    for tag in options.tags.iter().map(|t| t.trim()).filter(|t| !t.is_empty()) {
        if !tags.iter().any(|t| t.eq_ignore_ascii_case(tag)) {
            tags.push(tag.to_owned());
        }
    }
    conn.tags = tags;
    conn.notes = filled(options.notes);
    conn.terminal_theme = options.terminal_theme;
    if options.color != before {
        conn.custom_color = options.color.map(|c| format!("#{:06X}", c & 0xff_ffff));
        // Or the accent would show again.
        conn.color = None;
    }
    Ok(())
}

fn proxy_of(proxy: HostProxy) -> Result<ProxyConfig, MobileError> {
    let address = proxy.address.trim();
    if address.is_empty() || proxy.port == 0 {
        return Err(MobileError::Invalid("The proxy needs an address and a port".into()));
    }
    Ok(ProxyConfig {
        proxy_type: match proxy.kind {
            ProxyKind::Socks4 => ProxyType::Socks4,
            ProxyKind::Http => ProxyType::Http,
            ProxyKind::Socks5 | ProxyKind::Command => ProxyType::Socks5,
        },
        host: address.to_owned(),
        port: proxy.port,
        username: proxy.username.map(|u| u.trim().to_owned()).filter(|u| !u.is_empty()),
        password: None,
    })
}

/// `password` as in `HostDraft.proxy_password`. One left behind by a proxy
/// that is gone would be sent to the next.
pub(crate) fn seal(store: &VaultStore, conn: &Connection, password: Option<String>) -> Result<(), MobileError> {
    match (&conn.proxy, password.map(secret)) {
        (None, _) => store.set_proxy_password(&conn.id, None)?,
        (Some(_), Some(password)) => store.set_proxy_password(&conn.id, Some(&password))?,
        (Some(_), None) => {}
    }
    Ok(())
}

#[uniffi::export]
impl MobileVault {
    pub fn proxies(&self) -> Result<Vec<SavedProxy>, MobileError> {
        let saved: Vec<ProxyIdentity> = self.unlocked()?.list_proxy_identities()?;
        Ok(saved
            .into_iter()
            .map(|p| SavedProxy { id: p.id.to_string(), label: p.label, kind: kind_of(&p.proxy_type) })
            .collect())
    }
}
