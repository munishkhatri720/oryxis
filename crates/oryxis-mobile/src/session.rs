use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use oryxis_ssh::SshSession;
use oryxis_vault::{VaultError, VaultStore};
use tokio::sync::mpsc;
use uuid::Uuid;

use crate::dial::{DialPlan, Startup};
use crate::terminal::{clamp_size, KeyModifiers, Palette, Requests, ScreenCursorShape, ScreenFrame, Terminal, TerminalKey};
use crate::{prompts, ConnectPrompts, MobileError, TerminalColors};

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
    session: Arc<SshSession>,
    screen: Arc<Screen>,
    /// The host's own colours.
    palette: Option<Palette>,
}

impl TerminalSession {
    /// Send what the emulator made of an input, and show its effect.
    fn input(&self, act: impl FnOnce(&mut Terminal) -> Vec<u8>) {
        let bytes = act(&mut self.screen.terminal());
        if !bytes.is_empty() {
            // Fails only when the shell is gone, which `closed` reports.
            let _ = self.session.write(&bytes);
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
        self.session.resize(cols, rows);
        self.screen.announce();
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

pub(crate) async fn open(
    mut plan: DialPlan,
    vault: Arc<Mutex<VaultStore>>,
    cols: u16,
    rows: u16,
    prompts: Arc<dyn ConnectPrompts>,
    listener: Arc<dyn SessionListener>,
) -> Result<Arc<TerminalSession>, MobileError> {
    let (cols, rows) = clamp_size(cols, rows);
    let (host, unknown) = ((plan.conn.id, plan.conn.hostname.clone()), plan.conn.detected_os.is_none());
    plan.forward_agent();
    let startup = plan.startup.take();
    let palette = plan.palette.take();
    let (session, mut output) = dial(plan, Arc::clone(&vault), cols, rows, prompts).await?;
    let session = Arc::new(session);
    if unknown {
        // Bounded, or a server that never answers would keep the connection
        // open after the shell was closed.
        let (session, listener) = (Arc::clone(&session), Arc::clone(&listener));
        tokio::spawn(async move {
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
    let mut terminal = Terminal::new(cols, rows);
    if let Some(own) = &palette {
        terminal.set_look(own.clone(), ScreenCursorShape::Block);
    }
    let screen = Arc::new(Screen {
        terminal: Mutex::new(terminal),
        announced: AtomicBool::new(false),
        listener,
    });
    let server = session.write_sender();
    match startup {
        // As keys: the server keeps them until the shell reads.
        Some(Startup::Command(command)) => {
            let _ = session.write(format!("{command}\n").as_bytes());
        }
        Some(Startup::LeftOut(why)) => {
            screen.terminal().feed(format!("\x1b[2m{why}\x1b[0m\r\n").as_bytes());
        }
        None => {}
    }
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
    Ok(Arc::new(TerminalSession { session, screen, palette }))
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
