//! Follows the logs of containers. The text goes from the channel into the
//! memory of the process and nowhere else.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

use oryxis_ssh::{ExecChunk, MonitorConn};
use tokio::sync::watch;
use tokio::task::JoinSet;

use super::book::{Book, Lines, LogChanges, LogFilter};
use super::{reason, OPEN_TIMEOUT};
use crate::MobileError;

/// OpenSSH allows 10 channels on a connection, unless told otherwise, and
/// the list needs one.
pub(crate) const MAX_SOURCES: usize = 8;

/// Implemented by the app. Called from a background thread.
#[uniffi::export(with_foreign)]
pub trait LogListener: Send + Sync {
    /// There is something new: read `changes`, `waiting` or `ended`. Not
    /// called again until one of them was.
    fn updated(&self);
}

/// Why nothing more comes.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum LogEnd {
    /// The containers stopped.
    Stopped,
    /// In the server's words.
    Failed { reason: String },
    ConnectionLost,
}

struct Shared {
    book: Mutex<Book>,
    ended: Mutex<Option<LogEnd>>,
    announced: AtomicBool,
    listener: Arc<dyn LogListener>,
}

impl Shared {
    fn book(&self) -> MutexGuard<'_, Book> {
        self.book.lock().unwrap_or_else(|p| p.into_inner())
    }

    fn announce(&self) {
        if !self.announced.swap(true, Ordering::AcqRel) {
            self.listener.updated();
        }
    }
}

/// Logs that are being followed.
#[derive(uniffi::Object)]
pub struct ContainerLogs {
    shared: Arc<Shared>,
    reading: watch::Sender<bool>,
    /// Dropping the task ends the commands on the server.
    task: Mutex<Option<tokio::task::AbortHandle>>,
}

impl Drop for ContainerLogs {
    fn drop(&mut self) {
        self.stop();
    }
}

/// One container's log, until it ends.
async fn follow(
    connection: Arc<MonitorConn>,
    command: String,
    sudo: bool,
    source: u32,
    shared: Arc<Shared>,
    mut reading: watch::Receiver<bool>,
) -> LogEnd {
    let mut stream = match connection.exec_stream(&command, sudo, OPEN_TIMEOUT).await {
        Ok(stream) => stream,
        Err(e) => return LogEnd::Failed { reason: e.to_string() },
    };
    let (mut out, mut err) = (Lines::new(source, false), Lines::new(source, true));
    loop {
        // Nobody looks: the server waits, and nothing is paid for.
        if reading.wait_for(|on| *on).await.is_err() {
            return LogEnd::Stopped;
        }
        let mut lines = Vec::new();
        let chunk = stream.next().await;
        let ended = chunk.is_none();
        match chunk {
            Some(ExecChunk::Stdout(data)) => out.read(&data, &mut lines),
            Some(ExecChunk::Stderr(data)) => err.read(&data, &mut lines),
            None => {
                out.finish(&mut lines);
                err.finish(&mut lines);
            }
        }
        if !lines.is_empty() {
            shared.book().add(lines);
            shared.announce();
        }
        if ended {
            break;
        }
    }
    match stream.exit_code() {
        Some(0) => LogEnd::Stopped,
        None if !connection.is_alive() => LogEnd::ConnectionLost,
        _ => LogEnd::Failed { reason: reason(&err.said) },
    }
}

impl ContainerLogs {
    pub(super) fn start(
        connection: Arc<MonitorConn>,
        commands: Vec<String>,
        sudo: bool,
        listener: Arc<dyn LogListener>,
    ) -> Arc<Self> {
        let shared = Arc::new(Shared {
            book: Mutex::default(),
            ended: Mutex::new(None),
            announced: AtomicBool::new(false),
            listener,
        });
        let (sender, reading) = watch::channel(true);
        let told = Arc::clone(&shared);
        let task = tokio::spawn(async move {
            // Dropped with this task, and the streams with it.
            let mut all = JoinSet::new();
            for (source, command) in commands.into_iter().take(MAX_SOURCES).enumerate() {
                let (connection, shared) = (Arc::clone(&connection), Arc::clone(&told));
                all.spawn(follow(connection, command, sudo, source as u32, shared, reading.clone()));
            }
            // What went wrong counts more than what simply ended.
            let mut end = LogEnd::Stopped;
            while let Some(one) = all.join_next().await {
                match one {
                    Ok(LogEnd::Stopped) | Err(_) => {}
                    Ok(other) => end = other,
                }
            }
            *told.ended.lock().unwrap_or_else(|p| p.into_inner()) = Some(end);
            told.announce();
        });
        Arc::new(Self { shared, reading: sender, task: Mutex::new(Some(task.abort_handle())) })
    }
}

#[uniffi::export]
impl ContainerLogs {
    /// Show other lines of those that are here. All come again as changes.
    pub fn set_filter(&self, filter: LogFilter) -> Result<(), MobileError> {
        self.shared.book().set_filter(&filter)
    }

    pub fn changes(&self) -> LogChanges {
        // Before the read: what comes during it is announced again.
        self.shared.announced.store(false, Ordering::Release);
        self.shared.book().changes()
    }

    /// How many shown lines `changes` would add.
    pub fn waiting(&self) -> u32 {
        self.shared.announced.store(false, Ordering::Release);
        self.shared.book().waiting() as u32
    }

    /// `None` while they are followed.
    pub fn ended(&self) -> Option<LogEnd> {
        self.shared.ended.lock().unwrap_or_else(|p| p.into_inner()).clone()
    }

    /// Whether to go on reading. Without, the server keeps what comes.
    pub fn set_reading(&self, on: bool) {
        self.reading.send_replace(on);
    }

    /// End the commands on the server. What was read stays.
    pub fn stop(&self) {
        if let Some(task) = self.task.lock().unwrap_or_else(|p| p.into_inner()).take() {
            task.abort();
        }
    }
}
