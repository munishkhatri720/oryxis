//! The devices of a tailnet, read from Tailscale's API, as hosts.
//!
//! The access and which host is which device are one sealed row of the
//! vault. It stays on this phone: no sync, no export.

use std::collections::HashMap;
use std::net::IpAddr;

use oryxis_core::models::connection::{AuthMethod, Connection};
use oryxis_core::os_brand;
use oryxis_vault::VaultStore;
use reqwest::{RequestBuilder, StatusCode};
use serde::{Deserialize, Serialize};
use uuid::Uuid;
use zeroize::{Zeroize, Zeroizing};

use crate::vault::{parse_optional, HostBrand};
use crate::web::{line, Service};
use crate::{MobileError, MobileVault};

/// CHOSEN: some thousands of devices, with room to spare.
const LONGEST_LIST: usize = 16 << 20;
const MOST_DEVICES: usize = 10_000;

/// What Tailscale lets an app in with.
#[derive(Clone, Serialize, Deserialize, uniffi::Enum)]
#[serde(rename_all = "snake_case")]
pub enum TailscaleAccess {
    /// An API access token: its person's rights, and it expires.
    Token { token: String },
    /// An OAuth client, which can be limited to reading the devices.
    Client { id: String, secret: String },
}

/// Wiped once used.
#[derive(Clone, Serialize, Deserialize)]
#[serde(transparent)]
struct Access(TailscaleAccess);

impl Drop for Access {
    fn drop(&mut self) {
        match &mut self.0 {
            TailscaleAccess::Token { token } => token.zeroize(),
            TailscaleAccess::Client { secret, .. } => secret.zeroize(),
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TailnetDevice {
    pub id: String,
    /// `web`, of `web.tail1234.ts.net`.
    pub label: String,
    /// Its MagicDNS name, or empty.
    pub name: String,
    pub addresses: Vec<String>,
    /// As Tailscale writes it: `linux`, `macOS`.
    pub os: String,
    pub brand: Option<HostBrand>,
    pub tags: Vec<String>,
    /// Whose it is; empty for a tagged device.
    pub user: String,
    pub online: bool,
    /// Unix seconds, for one that is not online.
    pub last_seen: Option<i64>,
    /// The host in the vault that is this device.
    pub host_id: Option<String>,
    /// That host's address, when the device does not have it any more.
    pub stale_address: Option<String>,
    /// What it would become: a name for a name, a number for a number.
    pub new_address: Option<String>,
}

/// How devices become hosts.
#[derive(Debug, Clone, uniffi::Record)]
pub struct TailnetHosts {
    pub username: Option<String>,
    pub key_id: Option<String>,
    /// By its MagicDNS name, where it has one; else by its address.
    pub by_name: bool,
}

/// The sealed row.
#[derive(Serialize, Deserialize)]
struct Saved {
    access: Access,
    #[serde(default)]
    hosts: HashMap<Uuid, Link>,
}

/// Which device a host is, and the address it was given for that. A
/// person who typed another one since meant it.
#[derive(Clone, PartialEq, Serialize, Deserialize)]
struct Link {
    device: String,
    address: String,
}

fn load(store: &VaultStore) -> Result<Option<Saved>, MobileError> {
    let Some(text) = store.get_tailscale()?.map(Zeroizing::new) else { return Ok(None) };
    Ok(serde_json::from_str(&text).ok())
}

fn save(store: &VaultStore, saved: &Saved) -> Result<(), MobileError> {
    let text = serde_json::to_string(saved).map_err(|_| MobileError::Invalid("Tailscale's access".into()))?;
    Ok(store.set_tailscale(&Zeroizing::new(text))?)
}

// What the API answers, as far as it is used here.

#[derive(Deserialize)]
struct Answer {
    #[serde(default)]
    devices: Vec<Device>,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Device {
    id: String,
    node_id: String,
    name: String,
    hostname: String,
    os: String,
    user: String,
    addresses: Option<Vec<String>>,
    tags: Option<Vec<String>>,
    connected_to_control: bool,
    last_seen: Option<String>,
    distro: Option<Distro>,
}

#[derive(Default, Deserialize)]
struct Distro {
    #[serde(default, rename = "Name", alias = "name")]
    name: String,
}

#[derive(Deserialize)]
struct Problem {
    #[serde(default)]
    message: String,
}

#[derive(Deserialize)]
struct Granted {
    access_token: String,
}

/// A name as it goes into a host's address: no root dot, one case.
fn dns_name(text: &str) -> String {
    let name = line(text, 253).trim_end_matches('.').to_ascii_lowercase();
    let plain = name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_'));
    if plain && !name.starts_with('-') { name } else { String::new() }
}

/// The system as the vault keeps it. A plain "linux" is left to the first
/// connection, which finds out which one.
fn system(device: &Device) -> Option<&'static str> {
    device
        .distro
        .as_ref()
        .and_then(|d| os_brand::canonical_brand_id(&d.name.to_ascii_lowercase()))
        .or_else(|| os_brand::canonical_brand_id(&device.os.to_ascii_lowercase()))
        .filter(|brand| *brand != "linux")
}

impl Device {
    fn read(self) -> Option<TailnetDevice> {
        let id = line(if self.node_id.is_empty() { &self.id } else { &self.node_id }, 100);
        let addresses: Vec<String> = self
            .addresses
            .iter()
            .flatten()
            .take(8)
            .filter_map(|a| a.parse::<IpAddr>().ok())
            .map(|a| a.to_string())
            .collect();
        let name = dns_name(&self.name);
        if id.is_empty() || (addresses.is_empty() && name.is_empty()) {
            return None;
        }
        let label = match name.split('.').next().unwrap_or_default() {
            "" => line(&self.hostname, 100),
            first => first.to_owned(),
        };
        let brand = system(&self).or_else(|| self.os.eq_ignore_ascii_case("linux").then_some("linux"));
        let tags: Vec<String> = self.tags.iter().flatten().take(50).map(|t| line(t, 100)).collect();
        Some(TailnetDevice {
            label: if label.is_empty() { addresses.first().cloned().unwrap_or_default() } else { label },
            brand: brand.and_then(|icon| {
                let (r, g, b) = os_brand::brand_color(icon)?;
                Some(HostBrand { icon: icon.to_owned(), color: u32::from_be_bytes([0, r, g, b]) })
            }),
            os: line(&self.os, 40),
            user: if tags.is_empty() { line(&self.user, 200) } else { String::new() },
            online: self.connected_to_control,
            last_seen: self
                .last_seen
                .as_deref()
                .and_then(|t| chrono::DateTime::parse_from_rfc3339(t).ok())
                .map(|t| t.timestamp())
                .filter(|t| *t > 0),
            id,
            name,
            addresses,
            tags,
            host_id: None,
            stale_address: None,
            new_address: None,
        })
    }
}

impl TailnetDevice {
    fn has(&self, address: &str) -> bool {
        let address = address.trim().trim_end_matches('.');
        if let Ok(ip) = address.parse::<IpAddr>() {
            return self.addresses.iter().any(|a| a.parse() == Ok(ip));
        }
        !self.name.is_empty() && address.eq_ignore_ascii_case(&self.name)
    }

    /// IPv4 is what people know a device by.
    fn ip(&self) -> Option<&String> {
        self.addresses.iter().find(|a| !a.contains(':')).or(self.addresses.first())
    }

    fn address(&self, by_name: bool) -> Option<String> {
        let name = (!self.name.is_empty()).then_some(&self.name);
        if by_name { name.or(self.ip()) } else { self.ip().or(name) }.cloned()
    }
}

/// Find each device's host, and note the ones found by their address: that
/// is what tells later that the address changed.
fn mark(devices: &mut [TailnetDevice], hosts: &[Connection], links: &mut HashMap<Uuid, Link>) {
    links.retain(|id, _| hosts.iter().any(|h| h.id == *id));
    for device in devices {
        let linked = hosts.iter().find(|h| links.get(&h.id).is_some_and(|l| l.device == device.id));
        let found = linked.or_else(|| hosts.iter().find(|h| device.has(&h.hostname)));
        let Some(host) = found else { continue };
        device.host_id = Some(host.id.to_string());
        if device.has(&host.hostname) {
            links.insert(host.id, Link { device: device.id.clone(), address: host.hostname.clone() });
        } else if links.get(&host.id).is_some_and(|l| l.address == host.hostname) {
            device.new_address = device.address(host.hostname.parse::<IpAddr>().is_err());
            device.stale_address = Some(host.hostname.clone());
        }
    }
}

fn service() -> Service {
    Service::at("Tailscale", "https://api.tailscale.com", "ORYXIS_TEST_TAILSCALE")
}

/// What a refusal means to the person, and else Tailscale's own words.
fn refused(status: StatusCode, body: &[u8]) -> MobileError {
    let said = serde_json::from_slice::<Problem>(body).map(|p| line(&p.message, 200)).unwrap_or_default();
    let what = match status {
        StatusCode::UNAUTHORIZED => "Tailscale does not accept this access. It may have expired or been revoked.",
        StatusCode::FORBIDDEN => {
            "This access may not read the list of devices. An OAuth client needs the scope devices:core:read."
        }
        _ => "Tailscale could not answer.",
    };
    MobileError::Invalid(if said.is_empty() { format!("{what} ({})", status.as_u16()) } else { format!("{what} ({said})") })
}

/// The pasted text, or why it cannot be right.
fn checked(access: &Access) -> Result<Access, MobileError> {
    let clean = |text: &str| -> Result<String, MobileError> {
        let text = text.trim();
        if text.is_empty() || text.len() > 500 || !text.bytes().all(|b| b.is_ascii_graphic()) {
            return Err(MobileError::Invalid("That is not a complete Tailscale credential".into()));
        }
        if text.starts_with("tskey-auth-") {
            return Err(MobileError::Invalid(
                "That is an auth key, which adds a device. An access token starts with tskey-api-.".into(),
            ));
        }
        Ok(text.to_owned())
    };
    Ok(Access(match &access.0 {
        TailscaleAccess::Token { token } if token.trim().starts_with("tskey-client-") => {
            return Err(MobileError::Invalid("That is the secret of an OAuth client. It needs its client ID too.".into()));
        }
        TailscaleAccess::Token { token } => TailscaleAccess::Token { token: clean(token)? },
        TailscaleAccess::Client { id, secret } => TailscaleAccess::Client { id: clean(id)?, secret: clean(secret)? },
    }))
}

async fn fetch(access: &Access) -> Result<Vec<TailnetDevice>, MobileError> {
    let service = service();
    let client = service.client()?;
    let list = client.get(format!("{}/api/v2/tailnet/-/devices", service.base));
    let list: RequestBuilder = match &access.0 {
        TailscaleAccess::Token { token } => list.basic_auth(token, Some("")),
        TailscaleAccess::Client { id, secret } => {
            let form = Zeroizing::new(
                url::form_urlencoded::Serializer::new(String::new())
                    .extend_pairs([("grant_type", "client_credentials"), ("client_id", id), ("client_secret", secret)])
                    .finish(),
            );
            let ask = client
                .post(format!("{}/api/v2/oauth/token", service.base))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .body(form.as_bytes().to_vec());
            let (status, body) = service.ask(ask, 64 << 10).await?;
            let body = Zeroizing::new(body);
            if !status.is_success() {
                // OAuth words its errors in another shape.
                let status = if status == StatusCode::BAD_REQUEST { StatusCode::UNAUTHORIZED } else { status };
                return Err(refused(status, &body));
            }
            let granted: Granted = serde_json::from_slice(&body)
                .map_err(|_| MobileError::Invalid("Tailscale's answer could not be read".into()))?;
            list.bearer_auth(&*Zeroizing::new(granted.access_token))
        }
    };
    let (status, body) = service.ask(list, LONGEST_LIST).await?;
    if !status.is_success() {
        return Err(refused(status, &body));
    }
    let answer: Answer = serde_json::from_slice(&body)
        .map_err(|_| MobileError::Invalid("Tailscale's answer could not be read".into()))?;
    let mut devices: Vec<TailnetDevice> =
        answer.devices.into_iter().take(MOST_DEVICES).filter_map(Device::read).collect();
    devices.sort_by_cached_key(|d| d.label.to_lowercase());
    Ok(devices)
}

/// Whether an address is one that only a device in a tailnet reaches:
/// 100.64.0.0/10, fd7a:115c:a1e0::/48 or a MagicDNS name.
#[uniffi::export]
pub fn is_tailscale_address(address: String) -> bool {
    let address = address.trim().trim_matches(['[', ']']);
    match address.parse() {
        Ok(IpAddr::V4(ip)) => ip.octets()[0] == 100 && ip.octets()[1] & 0xc0 == 64,
        Ok(IpAddr::V6(ip)) => ip.segments()[..3] == [0xfd7a, 0x115c, 0xa1e0],
        Err(_) => address.trim_end_matches('.').to_ascii_lowercase().ends_with(".ts.net"),
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    /// Try this access, and keep it once it lists the devices.
    pub async fn connect_tailscale(&self, access: TailscaleAccess) -> Result<Vec<TailnetDevice>, MobileError> {
        let access = checked(&Access(access))?;
        let mut devices = fetch(&access).await?;
        let store = self.unlocked()?;
        let mut saved = Saved { access, hosts: HashMap::new() };
        mark(&mut devices, &store.list_connections()?, &mut saved.hosts);
        save(&store, &saved)?;
        Ok(devices)
    }

    pub async fn tailnet_devices(&self) -> Result<Vec<TailnetDevice>, MobileError> {
        let missing = || MobileError::NotFound("Tailscale's access".into());
        let access = load(&*self.unlocked()?)?.ok_or_else(missing)?.access.clone();
        let mut devices = fetch(&access).await?;
        let store = self.unlocked()?;
        // Read again: it may have been removed while Tailscale answered.
        let mut saved = load(&store)?.ok_or_else(missing)?;
        let before = saved.hosts.clone();
        mark(&mut devices, &store.list_connections()?, &mut saved.hosts);
        if saved.hosts != before {
            save(&store, &saved)?;
        }
        Ok(devices)
    }
}

#[uniffi::export]
impl MobileVault {
    pub fn has_tailscale(&self) -> Result<bool, MobileError> {
        Ok(load(&*self.unlocked()?)?.is_some())
    }

    /// Forget the access. The hosts stay.
    pub fn disconnect_tailscale(&self) -> Result<(), MobileError> {
        Ok(self.unlocked()?.set_tailscale("")?)
    }

    /// Save these devices as hosts, except the ones that already are.
    pub fn add_tailnet_devices(&self, devices: Vec<TailnetDevice>, how: TailnetHosts) -> Result<(), MobileError> {
        let store = self.unlocked()?;
        let mut saved = load(&store)?.ok_or_else(|| MobileError::NotFound("Tailscale's access".into()))?;
        let key_id = parse_optional(how.key_id.as_deref())?;
        let username = how.username.map(|u| u.trim().to_owned()).filter(|u| !u.is_empty());
        for device in devices.iter().filter(|d| d.host_id.is_none()) {
            let Some(address) = device.address(how.by_name) else { continue };
            let mut conn = Connection::new(&device.label, &address);
            conn.username = username.clone();
            conn.key_id = key_id;
            // Which begins with a login that needs nothing: Tailscale SSH.
            conn.auth_method = AuthMethod::Auto;
            conn.detected_os = device.brand.as_ref().map(|b| b.icon.clone()).filter(|icon| icon != "linux");
            store.save_connection(&conn, None)?;
            saved.hosts.insert(conn.id, Link { device: device.id.clone(), address });
        }
        save(&store, &saved)
    }

    /// Give the hosts of these devices the address their device has now.
    pub fn update_tailnet_hosts(&self, devices: Vec<TailnetDevice>) -> Result<(), MobileError> {
        let store = self.unlocked()?;
        let mut saved = load(&store)?.ok_or_else(|| MobileError::NotFound("Tailscale's access".into()))?;
        let mut hosts = store.list_connections()?;
        for device in &devices {
            let Some(conn) = hosts.iter_mut().find(|h| device.host_id.as_deref() == Some(&*h.id.to_string())) else {
                continue;
            };
            // Edited since the list was read: the person's own address.
            if device.stale_address.as_deref() != Some(&*conn.hostname) {
                continue;
            }
            let Some(address) = device.new_address.clone() else { continue };
            let before = conn.clone();
            conn.hostname = address.clone();
            conn.mark_customized_since(&before);
            conn.updated_at = chrono::Utc::now();
            store.save_connection(conn, None)?;
            saved.hosts.insert(conn.id, Link { device: device.id.clone(), address });
        }
        save(&store, &saved)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_addresses_of_a_tailnet() {
        for yes in ["100.64.0.1", "100.127.255.254", "fd7a:115c:a1e0:ab12::1", "[fd7a:115c:a1e0::53]", "Box.tail1234.TS.net."] {
            assert!(is_tailscale_address(yes.into()), "{yes}");
        }
        for no in ["100.63.0.1", "100.128.0.1", "10.64.0.1", "fd7a:115c:a1e1::1", "ts.net", "box.ts.net.example.org", "box", ""] {
            assert!(!is_tailscale_address(no.into()), "{no}");
        }
    }

    #[test]
    fn a_name_that_is_no_name_is_not_used_as_an_address() {
        assert_eq!(dns_name("Web.Tail1234.ts.net."), "web.tail1234.ts.net");
        for odd in ["-oProxyCommand=x", "a b", "a;b", "ü.example"] {
            assert_eq!(dns_name(odd), "", "{odd}");
        }
    }
}
