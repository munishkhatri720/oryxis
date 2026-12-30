//! From an SSH login to a Mosh session, as the desktop hands it over
//! (`dispatch_ssh/mosh.rs`): `mosh-server` is started over SSH, says its
//! port and key there, and SSH has done its part.

use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use oryxis_core::models::connection::{AddressFamily, Connection};
use oryxis_core::models::mosh::MoshOptions;
use oryxis_mosh::{BootstrapError, Handover, MoshSession, ServerCommand};
use oryxis_ssh::SshSession;

use crate::dial::DialPlan;
use crate::shell::{Output, Shell};
use crate::MobileError;

/// CHOSEN, as on the desktop: a login profile runs before the server does.
const HANDOVER: Duration = Duration::from_secs(20);
/// CHOSEN: several times what a slow mobile link takes for one round trip.
const FIRST_ANSWER: Duration = Duration::from_secs(12);
/// The most of a server's own words that is shown.
const MAX_REASON: usize = 300;
/// Its own words. What follows them reads as if it were not installed.
const NO_LOCALE: &str = "needs a UTF-8 native locale";
const UNREADABLE: &str = "The answer of mosh-server could not be read";

/// Prefer IPv4, as Mosh itself does. A session stays with the address it
/// began with, and of a phone's networks it is IPv6 that some do not have.
/// Decided before the login, because `mosh-server` listens on the address
/// that SSH came in on.
pub(crate) async fn prefer_ipv4(plan: &mut DialPlan) {
    if plan.conn.address_family != AddressFamily::Auto || plan.conn.proxy.is_some() || !plan.conn.jump_chain.is_empty()
    {
        return;
    }
    if resolve(&plan.conn, AddressFamily::V4, plan.conn.port).await.is_ok() {
        plan.conn.address_family = AddressFamily::V4;
        plan.engine = plan.engine.clone().with_address_family(AddressFamily::V4);
    }
}

async fn resolve(conn: &Connection, family: AddressFamily, port: u16) -> Result<SocketAddr, MobileError> {
    let found: Vec<_> = tokio::net::lookup_host(oryxis_core::net::host_port(&conn.hostname, port))
        .await
        .map_err(|e| MobileError::Connection(format!("{}: {e}", conn.hostname)))?
        .collect();
    oryxis_core::net::filter_addrs(&found, family)
        .first()
        .copied()
        .ok_or_else(|| MobileError::Connection(format!("{} has no address to reach it at", conn.hostname)))
}

pub(crate) async fn open(
    ssh: Arc<SshSession>,
    conn: &Connection,
    options: &MoshOptions,
    cols: u16,
    rows: u16,
) -> Result<(Shell, Output), MobileError> {
    let handover = start_server(&ssh, options).await?;
    // Where the person said the host is. With a jump host in between, that
    // address may only mean something on the other side: UDP does not go
    // through SSH, and the first answer never comes.
    let at = resolve(conn, conn.address_family, handover.port).await?;
    // The phone's terminal draws characters of ambiguous width narrow.
    let (session, output) = MoshSession::connect(&at.ip().to_string(), at.port(), &handover.key, cols, rows, false)
        .map_err(|e| MobileError::Connection(e.to_string()))?;
    let shell = Shell::Mosh(session);
    let answered = async {
        while !matches!(&shell, Shell::Mosh(session) if session.has_heard()) {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    };
    if tokio::time::timeout(FIRST_ANSWER, answered).await.is_err() {
        return Err(MobileError::Connection(format!(
            "mosh-server was started, but nothing comes back from it over UDP port {}. A firewall may be in the way, \
             or a jump host: Mosh has to reach the host directly.",
            handover.port
        )));
    }
    Ok((shell, Output::Unbounded(output)))
}

async fn start_server(ssh: &SshSession, options: &MoshOptions) -> Result<Handover, MobileError> {
    let mut command = ServerCommand {
        server_path: options.server_path.clone(),
        port_range: options.port_range.clone(),
        command: Some(options.command.clone()).filter(|c| !c.trim().is_empty()),
        ..Default::default()
    };
    let mut said = output_of(ssh, &command).await?;
    if said.contains(NO_LOCALE) {
        // A small Debian has this one alone.
        command.locale = "C.UTF-8".into();
        said = output_of(ssh, &command).await?;
        if said.contains(NO_LOCALE) {
            return Err(MobileError::Connection("mosh-server needs a UTF-8 locale, and this host has none".into()));
        }
    }
    oryxis_mosh::parse(&said).map_err(|e| {
        MobileError::Connection(match e {
            BootstrapError::NotInstalled if !options.server_path.trim().is_empty() => {
                format!("There is no mosh-server at {} on this host", options.server_path.trim())
            }
            BootstrapError::NotInstalled => {
                "This host has no mosh-server. Install the package \"mosh\" there, or use SSH for this host.".into()
            }
            // Without the line itself: the session's key is in it.
            BootstrapError::Refused(why) if why.contains("MOSH CONNECT") => UNREADABLE.into(),
            BootstrapError::Malformed(_) => UNREADABLE.into(),
            BootstrapError::Refused(why) => {
                format!("mosh-server did not start: {}", why.chars().take(MAX_REASON).collect::<String>())
            }
            BootstrapError::NoAnnouncement => "mosh-server did not say where it listens".into(),
        })
    })
}

/// What starting the server printed: the port is on one stream, the reason
/// there is none on the other.
async fn output_of(ssh: &SshSession, command: &ServerCommand) -> Result<String, MobileError> {
    let said = ssh
        .exec_capture(&command.render(), None, HANDOVER)
        .await
        .ok_or_else(|| MobileError::Connection("The host did not answer while starting mosh-server".into()))?;
    Ok(format!("{}\n{}", said.stdout, said.stderr))
}
