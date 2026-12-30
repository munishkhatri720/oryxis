//! The containers of a server, through the `docker` or `podman` that is
//! installed there, over a connection of its own.

mod book;
mod line;
mod logs;
mod read;

use std::sync::{Arc, Mutex};
use std::time::Duration;

use oryxis_core::models::mosh::MoshOptions;
use oryxis_ssh::{shell_word, ExecChunk, MonitorConn, SshError};

pub use book::{LogChanges, LogFilter, LogLine};
pub use line::LogLevel;
pub use logs::{ContainerLogs, LogEnd, LogListener};
pub use read::{
    Container, ContainerDetails, ContainerHealth, ContainerImage, ContainerLoad, ContainerMount, ContainerNetwork,
    ContainerState, ContainerVolume,
};

use crate::dial::{self, Startup, Way};
use crate::vault::parse_id;
use crate::{prompts, ConnectPrompts, MobileError, MobileVault, SessionListener, TerminalSession};

/// CHOSEN: a link that takes longer to open a channel is as good as lost.
const OPEN_TIMEOUT: Duration = Duration::from_secs(10);
/// CHOSEN: a busy daemon takes seconds for a list.
const ASK_TIMEOUT: Duration = Duration::from_secs(30);
/// CHOSEN: a stop waits for the container as long as it was told to, 10
/// seconds if nobody said, and measuring volumes reads through all of them.
const LONG_TIMEOUT: Duration = Duration::from_secs(180);
/// CHOSEN: thousands of containers. More than that is not taken in.
const MAX_ANSWER: usize = 4 * 1024 * 1024;
const MAX_REASON: usize = 500;

/// The program that manages the containers there.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ContainerTool {
    Docker,
    Podman,
}

/// What came of looking for it.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum ContainerAccess {
    Ready { tool: ContainerTool },
    NotInstalled,
    /// Installed, but the service behind it does not run. `reason` is always
    /// in the program's own words.
    NotRunning { reason: String },
    /// This user may not use it.
    NotAllowed { reason: String },
    /// `sudo` was asked for, and wants a password or refuses.
    SudoRefused { reason: String },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ContainerAction {
    Start,
    Stop,
    Restart,
    Pause,
    Unpause,
    /// `force` ends it first when it runs. `volumes`: those without a name,
    /// which nothing else could use.
    Remove { force: bool, volumes: bool },
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ContainerStorage {
    pub images: Vec<ContainerImage>,
    pub volumes: Vec<ContainerVolume>,
}

/// How the program is called.
#[derive(Debug, Clone, Copy)]
struct Program {
    /// `docker` or `podman`. A `docker` can be podman under another name.
    name: &'static str,
    tool: ContainerTool,
    sudo: bool,
}

/// Servers keep these out of the path of a command that is not a login.
const PLACES: &str = "$PATH:/usr/local/bin:/usr/bin:/snap/bin:/opt/homebrew/bin";

impl Program {
    /// `arguments` are quoted already.
    fn call(self, arguments: &str) -> String {
        let sudo = if self.sudo { "sudo -n " } else { "" };
        format!(r#"LC_ALL=C PATH="{PLACES}" {sudo}{} {arguments}"#, self.name)
    }
}

struct Answer {
    exit_code: Option<u32>,
    stdout: String,
    stderr: String,
}

/// The connection behind the containers of a host.
#[derive(uniffi::Object)]
pub struct ContainerHost {
    connection: Arc<MonitorConn>,
    program: Mutex<Option<Program>>,
}

fn reason(said: &str) -> String {
    let text = line::clean(said.trim().replace('\n', " ").as_bytes());
    let text = text.trim_start_matches("Error response from daemon: ").trim_start_matches("Error: ");
    text.chars().take(MAX_REASON).collect()
}

fn failed(said: &str) -> MobileError {
    let reason = reason(said);
    MobileError::Connection(if reason.is_empty() { "The server did not say what went wrong".into() } else { reason })
}

/// What a look at the program means. `None` when it is something else.
fn refusal(said: &str, sudo: bool) -> Option<ContainerAccess> {
    let lower = said.to_ascii_lowercase();
    let reason = reason(said);
    if sudo && (lower.starts_with("sudo:") || lower.contains("not allowed to execute") || lower.contains("sudo: not found")) {
        Some(ContainerAccess::SudoRefused { reason })
    } else if lower.contains("permission denied") {
        Some(ContainerAccess::NotAllowed { reason })
    } else if ["cannot connect to the docker daemon", "failed to connect to the docker api", "is the docker daemon running"]
        .iter()
        .any(|text| lower.contains(text))
    {
        Some(ContainerAccess::NotRunning { reason })
    } else {
        None
    }
}

async fn ask(connection: &MonitorConn, command: &str, sudo: bool, most: Duration) -> Result<Answer, MobileError> {
    let mut stream = connection.exec_stream(command, sudo, OPEN_TIMEOUT).await?;
    let (mut stdout, mut stderr) = (Vec::new(), Vec::new());
    let read = async {
        while let Some(chunk) = stream.next().await {
            match chunk {
                ExecChunk::Stdout(data) => stdout.extend_from_slice(&data),
                ExecChunk::Stderr(data) => {
                    let room = MAX_ANSWER.saturating_sub(stderr.len()).min(data.len());
                    stderr.extend_from_slice(&data[..room]);
                }
            }
            // Half an answer would look like containers that are gone.
            if stdout.len() > MAX_ANSWER {
                return Err(MobileError::Connection("The answer of the server is too long".into()));
            }
        }
        Ok(())
    };
    match tokio::time::timeout(most, read).await {
        Ok(read) => read?,
        Err(_) => return Err(SshError::ExecTimeout(most.as_secs()).into()),
    }
    let text = |bytes: Vec<u8>| String::from_utf8_lossy(&bytes).into_owned();
    Ok(Answer { exit_code: stream.exit_code(), stdout: text(stdout), stderr: text(stderr) })
}

impl ContainerHost {
    fn program(&self) -> Result<Program, MobileError> {
        let program = *self.program.lock().unwrap_or_else(|p| p.into_inner());
        program.ok_or_else(|| MobileError::Invalid("Nothing was found that manages containers".into()))
    }

    /// Run the program and give what it prints, or its complaint.
    async fn run(&self, arguments: &str, most: Duration) -> Result<String, MobileError> {
        let program = self.program()?;
        let answer = ask(&self.connection, &program.call(arguments), program.sudo, most).await?;
        match answer.exit_code {
            Some(0) => Ok(answer.stdout),
            // Nothing else ends without a code but a lost connection.
            None if !self.connection.is_alive() => Err(MobileError::Connection("The connection was lost".into())),
            _ => Err(failed(&answer.stderr)),
        }
    }
}

fn id(id: &str) -> Result<&str, MobileError> {
    if read::is_id(id) { Ok(id) } else { Err(MobileError::Invalid("This is not the id of a container".into())) }
}

#[uniffi::export(async_runtime = "tokio")]
impl ContainerHost {
    /// Look for the program, with `sudo` only when the person said so.
    pub async fn find(&self, sudo: bool) -> Result<ContainerAccess, MobileError> {
        let asked = if sudo { "sudo -n " } else { "" };
        // The last answer decides: the list only works with the service.
        let script = format!(
            r#"LC_ALL=C; PATH="{PLACES}"; export LC_ALL PATH
for tool in docker podman; do
  if command -v "$tool" >/dev/null 2>&1; then
    echo "found $tool"; "$tool" --version 2>/dev/null; {asked}"$tool" ps -q -n 1 >/dev/null; exit
  fi
done
exit 127"#
        );
        let answer = ask(&self.connection, &format!("sh -c {}", shell_word(&script)), sudo, ASK_TIMEOUT).await?;
        let name = answer.stdout.lines().find_map(|line| match line.trim() {
            "found docker" => Some("docker"),
            "found podman" => Some("podman"),
            _ => None,
        });
        let Some(name) = name else {
            return if answer.exit_code == Some(127) { Ok(ContainerAccess::NotInstalled) } else { Err(failed(&answer.stderr)) };
        };
        // Podman calls itself what it was called.
        let docker = answer.stdout.lines().any(|line| line.starts_with("Docker version "));
        let tool = if docker { ContainerTool::Docker } else { ContainerTool::Podman };
        if answer.exit_code != Some(0) {
            return refusal(&answer.stderr, sudo).ok_or_else(|| failed(&answer.stderr));
        }
        *self.program.lock().unwrap_or_else(|p| p.into_inner()) = Some(Program { name, tool, sudo });
        Ok(ContainerAccess::Ready { tool })
    }

    /// All of them, by name.
    pub async fn list(&self) -> Result<Vec<Container>, MobileError> {
        let format = read::container_format(self.program()?.tool == ContainerTool::Podman);
        let output = self.run(&format!("ps -a --no-trunc --format {}", shell_word(&format)), ASK_TIMEOUT).await?;
        Ok(read::containers(&output))
    }

    /// What the running ones use. Takes a second or two: it measures.
    pub async fn loads(&self) -> Result<Vec<ContainerLoad>, MobileError> {
        let arguments = format!("stats --no-stream --no-trunc --format {}", shell_word(read::LOAD_FORMAT));
        Ok(read::loads(&self.run(&arguments, ASK_TIMEOUT).await?))
    }

    pub async fn details(&self, container: String) -> Result<ContainerDetails, MobileError> {
        let output = self.run(&format!("container inspect {}", shell_word(id(&container)?)), ASK_TIMEOUT).await?;
        read::details(&output).ok_or_else(|| MobileError::Connection("The server gave no details".into()))
    }

    pub async fn act(&self, container: String, action: ContainerAction) -> Result<(), MobileError> {
        let verb = match action {
            ContainerAction::Start => "start",
            ContainerAction::Stop => "stop",
            ContainerAction::Restart => "restart",
            ContainerAction::Pause => "pause",
            ContainerAction::Unpause => "unpause",
            ContainerAction::Remove { force: false, volumes: false } => "rm",
            ContainerAction::Remove { force: true, volumes: false } => "rm --force",
            ContainerAction::Remove { force: false, volumes: true } => "rm --volumes",
            ContainerAction::Remove { force: true, volumes: true } => "rm --force --volumes",
        };
        self.run(&format!("{verb} {}", shell_word(id(&container)?)), LONG_TIMEOUT).await.map(drop)
    }

    /// The images and the volumes. Slow where volumes are large.
    pub async fn storage(&self) -> Result<ContainerStorage, MobileError> {
        let (images, volumes) = if self.program()?.tool == ContainerTool::Docker {
            let arguments = format!("system df -v --format {}", shell_word(read::USAGE_FORMAT));
            read::usage(&self.run(&arguments, LONG_TIMEOUT).await?)
                .ok_or_else(|| MobileError::Connection("The server did not tell its images and volumes".into()))?
        } else {
            let images = format!("images --no-trunc --format {}", shell_word(read::IMAGE_FORMAT));
            read::listed(
                &self.run(&images, ASK_TIMEOUT).await?,
                &self.run("volume ls -q", ASK_TIMEOUT).await?,
                &self.run("volume ls -q --filter dangling=true", ASK_TIMEOUT).await?,
            )
        };
        Ok(ContainerStorage { images, volumes })
    }

    pub async fn remove_image(&self, reference: String) -> Result<(), MobileError> {
        if !read::is_reference(&reference) {
            return Err(MobileError::Invalid("This is not the name of an image".into()));
        }
        self.run(&format!("image rm {}", shell_word(&reference)), LONG_TIMEOUT).await.map(drop)
    }

    /// Remove the images that no tag points to, or with `all` every one
    /// that no container uses.
    pub async fn prune_images(&self, all: bool) -> Result<(), MobileError> {
        self.run(if all { "image prune --force --all" } else { "image prune --force" }, LONG_TIMEOUT).await.map(drop)
    }

    /// By name, and not `volume prune`: that takes others in every version
    /// of docker, and this takes what the person saw. Those in use stay.
    pub async fn remove_volumes(&self, names: Vec<String>) -> Result<(), MobileError> {
        if names.is_empty() || !names.iter().all(|name| read::is_name(name)) {
            return Err(MobileError::Invalid("This is not the name of a volume".into()));
        }
        // A command has a longest length.
        for some in names.chunks(100) {
            let words: Vec<_> = some.iter().map(|name| shell_word(name)).collect();
            self.run(&format!("volume rm {}", words.join(" ")), LONG_TIMEOUT).await?;
        }
        Ok(())
    }

    /// The logs of up to [`logs::MAX_SOURCES`] containers as one, followed
    /// until `stop`. `tail` lines of each to begin with, none of them older
    /// than `since_minutes`.
    pub async fn logs(
        &self,
        containers: Vec<String>,
        tail: u32,
        since_minutes: Option<u32>,
        listener: Arc<dyn LogListener>,
    ) -> Result<Arc<ContainerLogs>, MobileError> {
        let program = self.program()?;
        let since = since_minutes.map(|m| format!("--since {m}m ")).unwrap_or_default();
        let tail = tail.clamp(1, book::MAX_LINES as u32);
        let commands = containers.iter().map(|container| {
            let word = shell_word(id(container)?);
            Ok(program.call(&format!("logs --follow --timestamps --tail {tail} {since}{word}")))
        });
        let commands = commands.collect::<Result<Vec<_>, MobileError>>()?;
        Ok(ContainerLogs::start(Arc::clone(&self.connection), commands, program.sudo, listener))
    }

    /// What opens a shell in a container, for [`MobileVault::connect_container`].
    pub fn shell_command(&self, container: String) -> Result<String, MobileError> {
        let program = self.program()?;
        let sudo = if program.sudo { "sudo -n " } else { "" };
        let choose = "if command -v bash >/dev/null 2>&1; then exec bash; else exec sh; fi";
        Ok(format!("{sudo}{} exec -it {} sh -c {}", program.name, shell_word(id(&container)?), shell_word(choose)))
    }

    /// Not `close`: Kotlin's own `close()` frees the object.
    pub async fn disconnect(&self) {
        self.connection.disconnect().await;
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    pub async fn containers(
        &self,
        host_id: String,
        prompts: Arc<dyn ConnectPrompts>,
    ) -> Result<Arc<ContainerHost>, MobileError> {
        let plan = dial::plan(&*self.unlocked()?, parse_id(&host_id)?)?;
        let engine = prompts::attach(plan.engine.clone(), self.shared_store(), prompts, &plan.conn.label);
        crate::session::with_room(move || async move {
            let connection =
                engine.connect_monitor(&plan.conn, plan.password(), plan.key(), plan.resolver.as_ref()).await?;
            Ok(Arc::new(ContainerHost { connection: Arc::new(connection), program: Mutex::default() }))
        })
        .await
    }

    /// A shell of the host with `command` typed into it, in place of the
    /// host's own startup command. Always over SSH: with Mosh there may be
    /// something else than a shell.
    pub async fn connect_container(
        &self,
        host_id: String,
        command: String,
        cols: u16,
        rows: u16,
        prompts: Arc<dyn ConnectPrompts>,
        listener: Arc<dyn SessionListener>,
    ) -> Result<Arc<TerminalSession>, MobileError> {
        let mut plan = dial::plan(&*self.unlocked()?, parse_id(&host_id)?)?;
        plan.conn.mosh = None::<MoshOptions>;
        plan.startup = Some(Startup::Command(command));
        crate::session::open(Way::Ssh(Box::new(plan)), self.shared_store(), cols, rows, prompts, listener).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn what_stands_in_the_way_is_told_apart() {
        let kind = |said: &str, sudo| match refusal(said, sudo) {
            Some(ContainerAccess::NotRunning { .. }) => "not running",
            Some(ContainerAccess::NotAllowed { .. }) => "not allowed",
            Some(ContainerAccess::SudoRefused { .. }) => "sudo",
            _ => "else",
        };
        // Before and since docker 29.
        assert_eq!(kind("Cannot connect to the Docker daemon at unix:///var/run/docker.sock. Is the docker daemon running?", false), "not running");
        assert_eq!(kind("failed to connect to the docker API at unix:///var/run/docker.sock; check if the path is correct and if the daemon is running: dial unix /var/run/docker.sock: connect: no such file or directory", false), "not running");
        assert_eq!(kind("permission denied while trying to connect to the Docker daemon socket at unix:///var/run/docker.sock: Get \"http://%2Fvar%2Frun\": dial unix: connect: permission denied", false), "not allowed");
        assert_eq!(kind("permission denied while trying to connect to the docker API at unix:///var/run/docker.sock", false), "not allowed");
        assert_eq!(kind("sudo: a password is required", true), "sudo");
        assert_eq!(kind("sh: 1: sudo: not found", true), "sudo");
        assert_eq!(kind("Sorry, user me is not allowed to execute '/usr/bin/docker ps' as root on vm.", true), "sudo");
        assert_eq!(kind("something new", false), "else");
        assert_eq!(reason("Error response from daemon: \x1b[31mconflict\nmore"), "conflict more");
    }
}
