use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use oryxis_core::models::mosh::MoshOptions;
use oryxis_core::models::Connection;
use oryxis_ssh::SshSession;
use oryxis_vault::{VaultError, VaultStore};
use tokio::sync::mpsc;
use uuid::Uuid;

use crate::activity::ShellActivity;
use crate::dial::{DialPlan, Startup, Way};
use crate::monitor::{Reader, Vitals};
use crate::shell::{open_telnet, Output, Shell};
use crate::terminal::{clamp_size, KeyModifiers, Palette, Requests, ScreenCursorShape, ScreenFrame, Terminal, TerminalKey};
use crate::{mosh, prompts, ConnectPrompts, MobileError, TerminalColors};

/// CHOSEN: long enough for a slow command, short enough that a wedged
/// host gives the screen back.
const COMMAND_TIMEOUT: Duration = Duration::from_secs(60);
/// CHOSEN: a host that takes longer to tell its system is asked next time.
const PROBE: Duration = Duration::from_secs(15);

/// Implemented by the app. Called from a background thread.
#[uniffi::export(with_foreign)]
pub trait SessionListener: Send + Sync {
    /// The screen changed: read it with `frame`. Not called again until
    /// it was, so a flood of output costs one redraw at a time.
    fn updated(&self);
    /// A program put a text on the clipboard.
    fn copied(&self, text: String);
    /// The host's system was found out, so it has an icon now.
    fn recognized(&self);
    /// The shell ended, or the connection was lost. `recognized` alone may
    /// still come after it.
    fn closed(&self);
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct CommandResult {
    pub exit_code: u32,
    pub stdout: String,
    pub stderr: String,
}

/// The screen and whether the view was told that it changed.
struct Screen {
    terminal: Mutex<Terminal>,
    announced: AtomicBool,
    listener: Arc<dyn SessionListener>,
}

impl Screen {
    fn terminal(&self) -> MutexGuard<'_, Terminal> {
        self.terminal.lock().unwrap_or_else(|p| p.into_inner())
    }

    fn announce(&self) {
        if !self.announced.swap(true, Ordering::AcqRel) {
            self.listener.updated();
        }
    }

    /// Act on what the emulator asked for, once its lock is released: the
    /// listener may call back into the session.
    fn answer(&self, requests: Requests, server: &mpsc::UnboundedSender<Vec<u8>>) {
        if !requests.replies.is_empty() {
            let _ = server.send(requests.replies);
        }
        if let Some(text) = requests.clipboard {
            self.listener.copied(text);
        }
        self.announce();
    }
}

/// An open shell and its screen.
#[derive(uniffi::Object)]
pub struct TerminalSession {
    shell: Shell,
    screen: Arc<Screen>,
    /// The host's own colours.
    palette: Option<Palette>,
    vitals: Reader,
}

impl TerminalSession {
    /// Send what the emulator made of an input, and show its effect.
    fn input(&self, act: impl FnOnce(&mut Terminal) -> Vec<u8>) {
        let bytes = act(&mut self.screen.terminal());
        if !bytes.is_empty() {
            self.shell.write(&bytes);
        }
        self.screen.announce();
    }
}

#[uniffi::export]
impl TerminalSession {
    pub fn frame(&self) -> ScreenFrame {
        // Before the read: a change during it is announced again.
        self.screen.announced.store(false, Ordering::Release);
        self.screen.terminal().frame()
    }

    /// `colors` are for a host that has none of its own.
    pub fn set_look(&self, colors: TerminalColors, cursor: ScreenCursorShape) {
        let palette = self.palette.clone().unwrap_or_else(|| colors.into());
        self.screen.terminal().set_look(palette, cursor);
        self.screen.announce();
    }

    pub fn key(&self, key: TerminalKey, modifiers: KeyModifiers) {
        self.input(|t| t.key(key, modifiers));
    }

    pub fn text(&self, text: String, modifiers: KeyModifiers) {
        self.input(|t| t.text(&text, modifiers));
    }

    pub fn paste(&self, text: String) {
        self.input(|t| t.paste(&text));
    }

    /// Scroll by `lines` over a cell, back in time when positive.
    pub fn scroll(&self, lines: i32, col: u16, row: u16) {
        self.input(|t| t.scroll(lines, col, row));
    }

    pub fn tap(&self, col: u16, row: u16) {
        self.input(|t| t.tap(col, row));
    }

    pub fn select_word(&self, col: u16, row: u16) {
        self.input(|t| {
            t.select_word(col, row);
            Vec::new()
        });
    }

    pub fn extend_selection(&self, col: u16, row: u16) {
        self.input(|t| {
            t.extend_selection(col, row);
            Vec::new()
        });
    }

    pub fn select_all(&self) {
        self.input(|t| {
            t.select_all();
            Vec::new()
        });
    }

    pub fn clear_selection(&self) {
        self.input(|t| {
            t.clear_selection();
            Vec::new()
        });
    }

    pub fn selected_text(&self) -> Option<String> {
        self.screen.terminal().selected_text()
    }

    pub fn resize(&self, cols: u16, rows: u16) {
        let (cols, rows) = clamp_size(cols, rows);
        self.screen.terminal().resize(cols, rows);
        self.shell.resize(cols, rows);
        self.screen.announce();
    }

    pub fn activity(&self) -> ShellActivity {
        self.screen.terminal().activity()
    }

    pub fn is_alive(&self) -> bool {
        self.shell.is_alive()
    }

    /// For how many seconds nothing came back from the server, once that is
    /// worth telling. A Mosh shell outlives the silence, so it goes on
    /// saying nothing where the others would end.
    pub fn quiet_seconds(&self) -> Option<u32> {
        self.shell.quiet_ms().map(|ms| u32::try_from(ms / 1000).unwrap_or(u32::MAX))
    }

    /// The phone moved to another network: a Mosh shell goes on from there
    /// at once.
    pub fn network_changed(&self) {
        self.shell.network_changed();
    }

    /// End the shell. Not `close`: Kotlin's own `close()` frees the object.
    pub fn disconnect(&self) {
        self.shell.close();
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl TerminalSession {
    /// How the server is doing, asked beside the shell on its own login.
    /// `None` for a shell that has none (Mosh and Telnet), and for a server
    /// that does not tell.
    pub async fn vitals(&self) -> Option<Vitals> {
        match &self.shell {
            Shell::Ssh(session) => self.vitals.ask(session).await,
            Shell::Mosh(_) | Shell::Telnet(_) => None,
        }
    }
}

/// Does `work` on a thread of the runtime: a login goes deep, and the
/// threads that Kotlin calls from have half the stack. Ends with its caller.
///
/// Given as a closure, because the future of a login is itself so large
/// that only passing it on overruns such a stack.
pub(crate) async fn with_room<T, F>(work: impl FnOnce() -> F + Send + 'static) -> Result<T, MobileError>
where
    T: Send + 'static,
    F: Future<Output = Result<T, MobileError>> + Send + 'static,
{
    // Dropping the set ends the task.
    let mut set = tokio::task::JoinSet::new();
    set.spawn(async move { Box::pin(work()).await });
    let done = set.join_next().await.and_then(Result::ok);
    done.ok_or_else(|| MobileError::Connection("The connection ended unexpectedly".into()))?
}

async fn dial(
    plan: DialPlan,
    vault: Arc<Mutex<VaultStore>>,
    cols: u16,
    rows: u16,
    prompts: Arc<dyn ConnectPrompts>,
) -> Result<(SshSession, mpsc::Receiver<Vec<u8>>), MobileError> {
    let engine = prompts::attach(plan.engine.clone(), vault, prompts, &plan.conn.label);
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

/// `false` when the host was deleted, or leads to another machine by now.
fn note_system(vault: &VaultStore, (id, hostname): &(Uuid, String), os: &str) -> Result<bool, VaultError> {
    let same = vault.list_connections()?.iter().any(|c| c.id == *id && c.hostname == *hostname);
    if same {
        vault.set_detected_os(id, Some(os))?;
    }
    Ok(same)
}

/// Find out the host's system in the background, over the login that is there.
fn recognize(session: Arc<SshSession>, vault: Arc<Mutex<VaultStore>>, conn: &Connection, listener: Arc<dyn SessionListener>) {
    let host = (conn.id, conn.hostname.clone());
    tokio::spawn(async move {
        // Bounded, or a server that never answers would keep the connection
        // open after the shell was closed.
        let Ok(Some(os)) = tokio::time::timeout(PROBE, session.detect_os()).await else { return };
        drop(session);
        let saved = note_system(&vault.lock().unwrap_or_else(|p| p.into_inner()), &host, &os);
        match saved {
            Ok(true) => listener.recognized(),
            Ok(false) => {}
            Err(e) => tracing::warn!("could not note the host's system: {e}"),
        }
    });
}

async fn open_ssh(
    mut plan: DialPlan,
    vault: Arc<Mutex<VaultStore>>,
    cols: u16,
    rows: u16,
    prompts: Arc<dyn ConnectPrompts>,
    listener: &Arc<dyn SessionListener>,
) -> Result<(Shell, Output), MobileError> {
    let options = plan.conn.mosh.clone().filter(MoshOptions::is_enabled);
    if options.is_some() {
        mosh::prefer_ipv4(&mut plan).await;
    } else {
        // Mosh leaves SSH behind, and the agent with it.
        plan.forward_agent();
    }
    let conn = plan.conn.clone();
    let (session, output) = dial(plan, Arc::clone(&vault), cols, rows, prompts).await?;
    let session = Arc::new(session);
    let opened = match options {
        None => (Shell::Ssh(Arc::clone(&session)), Output::Bounded(output)),
        Some(options) => mosh::open(Arc::clone(&session), &conn, &options, cols, rows).await?,
    };
    if conn.detected_os.is_none() {
        recognize(session, vault, &conn, Arc::clone(listener));
    }
    Ok(opened)
}

pub(crate) async fn open(
    mut way: Way,
    vault: Arc<Mutex<VaultStore>>,
    cols: u16,
    rows: u16,
    prompts: Arc<dyn ConnectPrompts>,
    listener: Arc<dyn SessionListener>,
) -> Result<Arc<TerminalSession>, MobileError> {
    let (cols, rows) = clamp_size(cols, rows);
    let (startup, palette, disks) = match &mut way {
        Way::Ssh(plan) => (plan.startup.take(), plan.palette.take(), plan.conn.monitor_disks.clone()),
        Way::Telnet(_, palette) => (None, palette.take(), None),
    };
    let told = Arc::clone(&listener);
    let (shell, mut output) = with_room(move || async move {
        match way {
            Way::Ssh(plan) => open_ssh(*plan, vault, cols, rows, prompts, &told).await,
            Way::Telnet(config, _) => open_telnet(*config, cols, rows).await,
        }
    })
    .await?;
    let mut terminal = Terminal::new(cols, rows);
    if let Some(own) = &palette {
        terminal.set_look(own.clone(), ScreenCursorShape::Block);
    }
    let screen = Arc::new(Screen {
        terminal: Mutex::new(terminal),
        announced: AtomicBool::new(false),
        listener,
    });
    match startup {
        // As keys: the server keeps them until the shell reads.
        Some(Startup::Command(command)) => shell.write(format!("{command}\n").as_bytes()),
        Some(Startup::LeftOut(why)) => {
            screen.terminal().feed(format!("\x1b[2m{why}\x1b[0m\r\n").as_bytes());
        }
        None => {}
    }
    let server = shell.write_sender();
    let shown = Arc::clone(&screen);
    tokio::spawn(async move {
        loop {
            let deadline = shown.terminal().update_deadline();
            let read = match deadline {
                Some(at) => tokio::time::timeout_at(at.into(), output.recv()).await,
                None => Ok(output.recv().await),
            };
            let requests = match read {
                Ok(Some(data)) => shown.terminal().feed(&data),
                Ok(None) => break,
                Err(_) => shown.terminal().end_update(),
            };
            shown.answer(requests, &server);
        }
        shown.listener.closed();
    });
    Ok(Arc::new(TerminalSession { shell, screen, palette, vitals: Reader::new(disks) }))
}

pub(crate) async fn run(
    plan: DialPlan,
    vault: Arc<Mutex<VaultStore>>,
    command: String,
    prompts: Arc<dyn ConnectPrompts>,
) -> Result<CommandResult, MobileError> {
    // Nobody reads the shell (the command has a channel of its own), but
    // its receiver is kept: the session takes a dropped one for its end.
    let (session, _output) = dial(plan, vault, 80, 24, prompts).await?;
    let result = session.exec_capture(&command, None, COMMAND_TIMEOUT).await;
    session.close();
    let result = result.ok_or_else(|| MobileError::Connection("The command did not finish".into()))?;
    Ok(CommandResult { exit_code: result.exit_code, stdout: result.stdout, stderr: result.stderr })
}
