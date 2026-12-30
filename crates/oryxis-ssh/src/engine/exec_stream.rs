//! A command whose output is read as it comes, for one that runs until it
//! is stopped (`tail -f`), or one whose caller has bounds of its own.
//!
//! Two things a plain exec channel does not give:
//!
//! - **An end on the other side.** A server closes the pipes of a command
//!   whose channel is gone and sends it no signal, so one that prints
//!   nothing stays for ever. Here a small shell around the command watches
//!   its standard input, which nobody writes to, and ends the command when
//!   that closes: on [`ExecStream::stop`], when the stream is dropped, and
//!   when the connection is lost.
//! - **Backpressure.** Nothing is queued on this side beyond the channel's
//!   own receive window, which opens again only as [`ExecStream::next`]
//!   takes the output out. A reader that pauses pauses the command, and no
//!   other channel of the connection waits for it.

use super::*;

/// One piece of output, as it came: not cut at lines or characters.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ExecChunk {
    Stdout(Vec<u8>),
    Stderr(Vec<u8>),
}

/// See the module's own words.
pub struct ExecStream {
    /// `None` once it was closed.
    channel: Option<russh::Channel<client::Msg>>,
    exit_code: Option<u32>,
}

/// `text` as one word of a POSIX shell. Also of fish and csh, for what has
/// neither a backslash nor an exclamation mark.
pub fn shell_word(text: &str) -> String {
    format!("'{}'", text.replace('\'', r"'\''"))
}

/// `command`, a single command of a POSIX shell without operators, ended
/// when standard input closes.
///
/// The watcher is a loop over the shell's own `read`: a program would
/// outlive the shell that started it and keep the channel open. A user may
/// not end what sudo runs, so with `as_root` that is asked of sudo as well,
/// from a session of its own because sudo ignores signals from its own
/// process group. Where sudo does not allow that, the command ends as one
/// does with its output gone: the next time it writes.
fn watched(command: &str, as_root: bool) -> String {
    let as_root = if as_root { r#" || setsid sudo -n kill "$p" || sudo -n kill "$p""# } else { "" };
    let script = format!(
        r#"exec 3<&0; {command} </dev/null 3<&- & p=$!; (while read -r _ <&3; do :; done; kill "$p"{as_root}) >/dev/null 2>&1 & w=$!; wait "$p"; s=$?; kill "$w" 2>/dev/null; exit "$s""#
    );
    format!("sh -c {}", shell_word(&script))
}

impl ExecStream {
    /// `open_timeout` bounds the way to the running command.
    pub(crate) async fn open_on(
        handle: &SharedHandle,
        command: &str,
        as_root: bool,
        open_timeout: std::time::Duration,
    ) -> Result<Self, SshError> {
        let open = async {
            let channel =
                handle.channel_open_session().await.map_err(|e| SshError::Channel(format!("open session: {e}")))?;
            // Held here from now on, so that giving up closes it.
            let stream = Self { channel: Some(channel), exit_code: None };
            if let Some(channel) = &stream.channel {
                channel
                    .exec(true, watched(command, as_root))
                    .await
                    .map_err(|e| SshError::Channel(format!("exec: {e}")))?;
            }
            Ok(stream)
        };
        tokio::time::timeout(open_timeout, open).await.map_err(|_| {
            SshError::Channel(format!("channel open timed out after {}s", open_timeout.as_secs()))
        })?
    }

    /// The next piece, or `None` at the end. May be given up and called
    /// again: nothing is lost.
    pub async fn next(&mut self) -> Option<ExecChunk> {
        loop {
            match self.channel.as_mut()?.wait().await {
                Some(ChannelMsg::Data { data }) => return Some(ExecChunk::Stdout(data.to_vec())),
                Some(ChannelMsg::ExtendedData { data, ext: 1 }) => return Some(ExecChunk::Stderr(data.to_vec())),
                Some(ChannelMsg::ExitStatus { exit_status }) => self.exit_code = Some(exit_status),
                // Some servers tell the exit status after the end of the output.
                Some(_) => {}
                None => {
                    self.channel = None;
                    return None;
                }
            }
        }
    }

    /// Known after the end. `None` then says that the connection was lost,
    /// or that a signal ended the command.
    pub fn exit_code(&self) -> Option<u32> {
        self.exit_code
    }

    /// End the command. Dropping the stream does the same in the background.
    pub async fn stop(mut self) {
        if let Some(channel) = self.channel.take() {
            close(channel).await;
        }
    }
}

/// Bounded: it only queues messages, but on a connection that may be stuck.
async fn close(channel: russh::Channel<client::Msg>) {
    let _ = tokio::time::timeout(std::time::Duration::from_secs(2), async {
        let _ = channel.eof().await;
        let _ = channel.close().await;
    })
    .await;
}

impl Drop for ExecStream {
    fn drop(&mut self) {
        // Outside of a runtime the connection itself is on its way out.
        if let Some((channel, runtime)) = self.channel.take().zip(tokio::runtime::Handle::try_current().ok()) {
            runtime.spawn(close(channel));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read as _, Write as _};
    use std::process::{Command, Stdio};

    #[test]
    fn a_word_stays_one_word() {
        let odd = r#"a 'b' "$HOME" `id` ; $(id)"#;
        let ran = Command::new("sh").arg("-c").arg(format!("printf %s {}", shell_word(odd))).output();
        if let Ok(ran) = ran {
            assert_eq!(String::from_utf8_lossy(&ran.stdout), odd);
        }
    }

    /// As a server runs it, with pipes for a channel.
    #[cfg(unix)]
    #[test]
    fn a_command_ends_with_its_input() {
        let run = |command: &str| {
            Command::new("sh")
                .arg("-c")
                .arg(watched(command, false))
                .stdin(Stdio::piped())
                .stdout(Stdio::piped())
                .spawn()
                .unwrap()
        };
        // By itself, with its exit code, though the input stays open.
        let mut ends = run("sh -c 'echo out; exit 3'");
        let mut said = String::new();
        ends.stdout.take().unwrap().read_to_string(&mut said).unwrap();
        assert_eq!((said.as_str(), ends.wait().unwrap().code()), ("out\n", Some(3)));

        // What is written to it is not an end.
        let mut stays = run("sleep 1000");
        let mut input = stays.stdin.take().unwrap();
        input.write_all(b"line\n").unwrap();
        std::thread::sleep(std::time::Duration::from_millis(300));
        assert!(stays.try_wait().unwrap().is_none());
        drop(input);
        // The output closes only when the command itself is gone.
        stays.stdout.take().unwrap().read_to_string(&mut said).unwrap();
        assert!(!stays.wait().unwrap().success());
    }
}
