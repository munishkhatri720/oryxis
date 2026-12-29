//! What carries a host's shell. The settings are the desktop's own fields,
//! so a synced host opens the same way on both.

use oryxis_core::models::connection::{Connection, ConnectionProtocol};
use oryxis_core::models::mosh::MoshOptions;
use oryxis_core::models::telnet::TelnetOptions;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum HostProtocol {
    Ssh,
    /// Started over SSH, carried over UDP: survives a change of network.
    Mosh,
    /// Not encrypted, unless its settings ask for TLS.
    Telnet,
    /// One this device cannot open. The host keeps it.
    Other,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, uniffi::Record)]
pub struct MoshSettings {
    /// Empty finds `mosh-server` on the host's `PATH`.
    pub server_path: String,
    /// `60000` or `60000:60010`; empty lets the host choose.
    pub port_range: String,
    /// Runs instead of the login shell, unless empty.
    pub command: String,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, uniffi::Record)]
pub struct TelnetSettings {
    pub tls: bool,
    /// Take a certificate that nobody vouches for. It counts only with
    /// `tls`, and never leaves the device it was turned on.
    pub any_certificate: bool,
}

pub(crate) fn protocol_of(conn: &Connection) -> HostProtocol {
    match conn.protocol {
        ConnectionProtocol::Ssh if conn.mosh.as_ref().is_some_and(MoshOptions::is_enabled) => HostProtocol::Mosh,
        ConnectionProtocol::Ssh => HostProtocol::Ssh,
        ConnectionProtocol::Telnet => HostProtocol::Telnet,
        ConnectionProtocol::Raw
        | ConnectionProtocol::Serial
        | ConnectionProtocol::Local
        | ConnectionProtocol::RemoteDesktop => HostProtocol::Other,
    }
}

pub(crate) fn mosh_of(conn: &Connection) -> MoshSettings {
    let options = conn.mosh.clone().unwrap_or_default();
    MoshSettings { server_path: options.server_path, port_range: options.port_range, command: options.command }
}

pub(crate) fn telnet_of(conn: &Connection) -> TelnetSettings {
    let options = conn.telnet.unwrap_or_default();
    TelnetSettings { tls: options.tls, any_certificate: options.tls_insecure }
}

/// Write what the editor chose, by the desktop editor's rules: Mosh keeps
/// its settings while it is off, another protocol's are dropped, and
/// settings that say nothing are not stored.
pub(crate) fn apply(
    conn: &mut Connection,
    protocol: HostProtocol,
    mosh: Option<MoshSettings>,
    telnet: Option<TelnetSettings>,
) {
    let mosh = mosh.unwrap_or_else(|| mosh_of(conn));
    let telnet = telnet.unwrap_or_else(|| telnet_of(conn));
    match protocol {
        HostProtocol::Ssh | HostProtocol::Mosh => {
            let options = MoshOptions {
                enabled: protocol == HostProtocol::Mosh,
                server_path: mosh.server_path.trim().to_owned(),
                port_range: mosh.port_range.trim().to_owned(),
                command: mosh.command.trim().to_owned(),
            };
            conn.protocol = ConnectionProtocol::Ssh;
            conn.mosh = Some(options).filter(|o| !o.is_default());
            conn.telnet = None;
        }
        HostProtocol::Telnet => {
            let options =
                TelnetOptions { tls: telnet.tls, tls_insecure: telnet.tls && telnet.any_certificate };
            conn.protocol = ConnectionProtocol::Telnet;
            conn.telnet = Some(options).filter(|o| !o.is_default());
            conn.mosh = None;
        }
        HostProtocol::Other => {}
    }
}
