//! What a terminal talks to: one surface over the three ways to a shell.

use std::sync::Arc;

use oryxis_mosh::{LinkState, MoshSession};
use oryxis_ssh::SshSession;
use oryxis_telnet::{TelnetConfig, TelnetError, TelnetSession};
use tokio::sync::mpsc;

use crate::MobileError;

pub(crate) enum Shell {
    Ssh(Arc<SshSession>),
    Mosh(MoshSession),
    Telnet(TelnetSession),
}

/// What the shell prints.
pub(crate) enum Output {
    Bounded(mpsc::Receiver<Vec<u8>>),
    /// Mosh sends the difference to the screen it last sent, so there is
    /// never more waiting than was drawn.
    Unbounded(mpsc::UnboundedReceiver<Vec<u8>>),
}

impl Output {
    pub async fn recv(&mut self) -> Option<Vec<u8>> {
        match self {
            Self::Bounded(output) => output.recv().await,
            Self::Unbounded(output) => output.recv().await,
        }
    }
}

impl Shell {
    pub fn write_sender(&self) -> mpsc::UnboundedSender<Vec<u8>> {
        match self {
            Self::Ssh(session) => session.write_sender(),
            Self::Mosh(session) => session.write_sender(),
            Self::Telnet(session) => session.write_sender(),
        }
    }

    pub fn write(&self, bytes: &[u8]) {
        // Fails only when the shell is gone, which `closed` reports.
        let _ = self.write_sender().send(bytes.to_vec());
    }

    pub fn resize(&self, cols: u16, rows: u16) {
        match self {
            Self::Ssh(session) => session.resize(cols, rows),
            Self::Mosh(session) => session.resize(cols, rows),
            Self::Telnet(session) => session.resize(cols, rows),
        }
    }

    pub fn is_alive(&self) -> bool {
        match self {
            Self::Ssh(session) => session.is_alive(),
            Self::Mosh(session) => session.is_alive(),
            Self::Telnet(session) => session.is_alive(),
        }
    }

    pub fn close(&self) {
        match self {
            Self::Ssh(session) => session.close(),
            Self::Mosh(session) => session.close(),
            Self::Telnet(session) => session.close(),
        }
    }

    /// Since when nothing came back, in milliseconds, once that is worth
    /// telling. Only Mosh knows: the others end with their connection.
    pub fn quiet_ms(&self) -> Option<u64> {
        match self {
            Self::Mosh(session) => match session.link_state() {
                LinkState::Healthy => None,
                LinkState::NoContact { ms } | LinkState::NoReply { ms } => Some(ms),
            },
            Self::Ssh(_) | Self::Telnet(_) => None,
        }
    }

    pub fn network_changed(&self) {
        if let Self::Mosh(session) = self {
            session.roam();
        }
    }
}

impl Drop for Shell {
    /// Also when a dial is given up half way: a Mosh session that is only
    /// dropped goes on, and so does the shell on its server.
    fn drop(&mut self) {
        self.close();
    }
}

pub(crate) async fn open_telnet(
    config: TelnetConfig,
    cols: u16,
    rows: u16,
) -> Result<(Shell, Output), MobileError> {
    let (session, output) = TelnetSession::connect(config).await.map_err(|e| {
        MobileError::Connection(match e {
            TelnetError::Tls(why) if why.contains("invalid peer certificate") => {
                format!("The certificate of this host is not trusted ({why})")
            }
            e => e.to_string(),
        })
    })?;
    let shell = Shell::Telnet(session);
    // Told to the server once it asks.
    shell.resize(cols, rows);
    Ok((shell, Output::Bounded(output)))
}
