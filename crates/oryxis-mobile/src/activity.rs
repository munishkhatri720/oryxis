//! What a shell is busy with, read off its screen the way a person would:
//! for the notification that stands for it while the app is away.

use crate::terminal::Terminal;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ShellActivity {
    /// The shell waits for a command, or a program fills the whole screen.
    Idle,
    /// A program asked something and waits for the answer.
    Asks,
    /// `percent` is what the program itself prints of its progress.
    Running { percent: Option<u8> },
}

/// What shells end their prompts with, common themes included.
const PROMPT_ENDS: [char; 9] = ['$', '#', '%', '>', '❯', '➜', 'λ', '»', '›'];
const QUESTIONS: [&str; 6] = ["[y/n]", "(y/n)", "(yes/no)", "[yes/no]", "?", "password:"];

impl Terminal {
    pub fn activity(&self) -> ShellActivity {
        let Some((above, line)) = self.around_cursor() else { return ShellActivity::Idle };
        read(&above, &line)
    }
}

/// `line` is the cursor's, up to the cursor.
fn read(above: &str, line: &str) -> ShellActivity {
    let percent = percent(line).or_else(|| percent(above));
    let text = line.trim_end();
    if text.is_empty() {
        return ShellActivity::Running { percent };
    }
    let lower = text.to_lowercase();
    if QUESTIONS.iter().any(|end| lower.ends_with(end)) || lower.contains("password for ") && lower.ends_with(':') {
        return ShellActivity::Asks;
    }
    let mut backwards = text.chars().rev();
    let last = backwards.next().unwrap_or_default();
    // "45%" is progress, and "host%" a prompt.
    let counts = last == '%' && backwards.next().is_some_and(|c| c.is_ascii_digit());
    if PROMPT_ENDS.contains(&last) && !counts {
        return ShellActivity::Idle;
    }
    // What was typed at a prompt and not sent yet: a prompt mark with a space
    // after it. A progress bar has one too ("===>   "), but also its number.
    let typed = text.char_indices().any(|(at, c)| PROMPT_ENDS.contains(&c) && text[at + c.len_utf8()..].starts_with(' '));
    if typed && percent.is_none() {
        return ShellActivity::Idle;
    }
    ShellActivity::Running { percent }
}

/// The last number before a `%`, rounded down.
fn percent(line: &str) -> Option<u8> {
    line.match_indices('%').rev().find_map(|(at, _)| {
        let before = line[..at].trim_end();
        let from = before.rfind(|c: char| !c.is_ascii_digit() && c != '.' && c != ',').map_or(0, |i| {
            i + before[i..].chars().next().map_or(1, char::len_utf8)
        });
        let whole = before[from..].split(['.', ',']).next()?;
        whole.parse::<u8>().ok().filter(|p| *p <= 100)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn busy(percent: Option<u8>) -> ShellActivity {
        ShellActivity::Running { percent }
    }

    #[test]
    fn prompts_wait() {
        for prompt in ["me@box:~$ ", "root@box:/etc# ", "box% ", "~/src ❯ ", "PS C:\\Users\\me> ", "mysql> ", "me@box:~$ ls -l"] {
            assert_eq!(read("", prompt), ShellActivity::Idle, "{prompt}");
        }
    }

    #[test]
    fn questions_ask() {
        for question in [
            "Do you want to continue? [Y/n] ",
            "Are you sure you want to continue connecting (yes/no)?",
            "[sudo] password for me: ",
            "Password: ",
            "Overwrite?",
        ] {
            assert_eq!(read("", question), ShellActivity::Asks, "{question}");
        }
    }

    #[test]
    fn programs_run_with_the_progress_they_print() {
        assert_eq!(read("", ""), busy(None));
        assert_eq!(read("Compiling serde", "   Compiling"), busy(None));
        // apt, rsync, wget, docker, pip.
        assert_eq!(read("", "Progress: [ 45%] [#####.....]"), busy(Some(45)));
        assert_eq!(read("", "  1,234,567  64%   12.3MB/s    0:00:10 "), busy(Some(64)));
        assert_eq!(read("", "file.iso    7%[=>        ]  70.1M  9.5MB/s "), busy(Some(7)));
        assert_eq!(read("Downloading 99.9%", ""), busy(Some(99)));
        assert_eq!(read("", "100%"), busy(Some(100)));
        assert_eq!(read("", "done: 45%"), busy(Some(45)));
        assert_eq!(read("", "load 250%"), busy(None));
        assert_eq!(read("", "✓5%"), busy(Some(5)));
    }

    #[test]
    fn the_screen_is_read_at_its_cursor() {
        let mut t = Terminal::new(40, 5);
        t.feed(b"me@box:~$ ");
        assert_eq!(t.activity(), ShellActivity::Idle);
        t.feed(b"make\r\n[ 12%] Building\r\n");
        assert_eq!(t.activity(), busy(Some(12)));
        t.feed(b"\r[ 50%] Building");
        assert_eq!(t.activity(), busy(Some(50)));
        t.feed(b"\r\nme@box:~$ ");
        assert_eq!(t.activity(), ShellActivity::Idle);
        // An editor is not something that ends by itself.
        t.feed(b"\x1b[?1049h\x1b[2J");
        assert_eq!(t.activity(), ShellActivity::Idle);
    }
}
