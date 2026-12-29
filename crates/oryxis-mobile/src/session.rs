use std::sync::{Arc, Mutex};
use std::time::Duration;

use oryxis_ssh::SshSession;
use oryxis_vault::VaultStore;
use tokio::sync::mpsc;

use crate::dial::DialPlan;
use crate::{prompts, ConnectPrompts, MobileError};

/// CHOSEN: long enough for a slow command, short enough that a wedged
/// host gives the screen back.
const COMMAND_TIMEOUT: Duration = Duration::from_secs(60);

/// Implemented by the app. Called from a background thread.
#[uniffi::export(with_foreign)]
pub trait SessionListener: Send + Sync {
    fn output(&self, data: Vec<u8>);
    /// The shell ended, or the connection was lost. The last call made.
    fn closed(&self);
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct CommandResult {
    pub exit_code: u32,
    pub stdout: String,
    pub stderr: String,
}

/// An open shell.
#[derive(uniffi::Object)]
pub struct TerminalSession {
    session: SshSession,
}

#[uniffi::export]
impl TerminalSession {
    pub fn write(&self, data: Vec<u8>) -> Result<(), MobileError> {
        Ok(self.session.write(&data)?)
    }

    pub fn resize(&self, cols: u16, rows: u16) {
        self.session.resize(cols, rows);
    }

    pub fn is_alive(&self) -> bool {
        self.session.is_alive()
    }

    /// End the shell. Not `close`: Kotlin's own `close()` frees the object.
    pub fn disconnect(&self) {
        self.session.close();
    }
}

impl Drop for TerminalSession {
    fn drop(&mut self) {
        self.session.close();
    }
}

async fn dial(
    plan: DialPlan,
    vault: Arc<Mutex<VaultStore>>,
    cols: u16,
    rows: u16,
    prompts: Arc<dyn ConnectPrompts>,
) -> Result<(SshSession, mpsc::Receiver<Vec<u8>>), MobileError> {
    let engine = prompts::attach(plan.engine.clone(), vault, prompts);
    Ok(engine
        .connect_with_resolver(
            &plan.conn,
            plan.password(),
            plan.key(),
            u32::from(cols),
            u32::from(rows),
            plan.resolver.as_ref(),
        )
        .await?)
}

pub(crate) async fn open(
    plan: DialPlan,
    vault: Arc<Mutex<VaultStore>>,
    cols: u16,
    rows: u16,
    prompts: Arc<dyn ConnectPrompts>,
    listener: Arc<dyn SessionListener>,
) -> Result<Arc<TerminalSession>, MobileError> {
    let (session, mut output) = dial(plan, vault, cols, rows, prompts).await?;
    tokio::spawn(async move {
        while let Some(data) = output.recv().await {
            listener.output(data);
        }
        listener.closed();
    });
    Ok(Arc::new(TerminalSession { session }))
}

pub(crate) async fn run(
    plan: DialPlan,
    vault: Arc<Mutex<VaultStore>>,
    command: &str,
    prompts: Arc<dyn ConnectPrompts>,
) -> Result<CommandResult, MobileError> {
    // Nobody reads the shell (the command has a channel of its own), but
    // its receiver is kept: the session takes a dropped one for its end.
    let (session, _output) = dial(plan, vault, 80, 24, prompts).await?;
    let result = session.exec_capture(command, None, COMMAND_TIMEOUT).await;
    session.close();
    let result = result.ok_or_else(|| MobileError::Connection("The command did not finish".into()))?;
    Ok(CommandResult { exit_code: result.exit_code, stdout: result.stdout, stderr: result.stderr })
}
