//! What one line of a log is: its text without what a terminal would do
//! with it, and how serious it says it is.

use std::sync::LazyLock;

use regex::Regex;
use serde_json::Value;

/// CHOSEN: several screens of a phone. The rest of a longer line is cut.
pub(crate) const MAX_LINE: usize = 8 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum LogLevel {
    Trace,
    Debug,
    Info,
    Warn,
    Error,
    Fatal,
    /// The line does not say.
    Unknown,
}

/// The text of a line as it can be shown: escape sequences are taken out
/// whole, and so is what else has no shape or turns the text around.
pub(crate) fn clean(raw: &[u8]) -> String {
    let text = String::from_utf8_lossy(raw);
    // A progress bar draws over itself: what stays is its last state.
    let text = text.trim_end_matches('\r');
    let text = text.rsplit('\r').next().unwrap_or(text);
    let mut clean = String::with_capacity(text.len());
    let mut chars = text.chars();
    while let Some(c) = chars.next() {
        match c {
            '\u{1b}' => skip_escape(&mut chars),
            '\u{9b}' => skip_until(&mut chars, |c| ('@'..='~').contains(&c)),
            '\t' => clean.push_str("    "),
            '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}' | '\u{feff}' => {}
            c if c.is_control() => {}
            c => clean.push(c),
        }
    }
    clean
}

fn skip_until(chars: &mut std::str::Chars, end: impl Fn(char) -> bool) {
    for c in chars.by_ref() {
        if end(c) {
            return;
        }
    }
}

fn skip_escape(chars: &mut std::str::Chars) {
    match chars.next() {
        Some('[') => skip_until(chars, |c| ('@'..='~').contains(&c)),
        // Titles, links and device strings, up to BEL or ESC \.
        Some(']' | 'P' | 'X' | '^' | '_') => {
            while let Some(c) = chars.next() {
                if c == '\u{7}' || c == '\u{9c}' {
                    return;
                }
                if c == '\u{1b}' {
                    if chars.clone().next() == Some('\\') {
                        chars.next();
                    }
                    return;
                }
            }
        }
        Some(' '..='/') => skip_until(chars, |c| !(' '..='/').contains(&c)),
        _ => {}
    }
}

/// The level a word stands for, in any case.
fn named(word: &str) -> Option<LogLevel> {
    if word.len() > 13 {
        return None;
    }
    Some(match word.to_ascii_lowercase().as_str() {
        "trace" | "trc" | "trce" | "finest" | "finer" | "verbose" | "silly" => LogLevel::Trace,
        "debug" | "debu" | "dbg" | "dbug" | "fine" => LogLevel::Debug,
        "info" | "inf" | "information" | "informational" | "notice" | "log" => LogLevel::Info,
        "warn" | "warning" | "wrn" => LogLevel::Warn,
        "error" | "erro" | "err" | "eror" | "fail" | "failure" | "severe" => LogLevel::Error,
        "fatal" | "ftl" | "critical" | "crit" | "panic" | "dpanic" | "emerg" | "emergency" | "alert" => {
            LogLevel::Fatal
        }
        _ => return None,
    })
}

/// The numbers of pino and bunyan.
fn numbered(number: f64) -> Option<LogLevel> {
    Some(match number {
        n if !(10.0..=69.0).contains(&n) => return None,
        n if n < 20.0 => LogLevel::Trace,
        n if n < 30.0 => LogLevel::Debug,
        n if n < 40.0 => LogLevel::Info,
        n if n < 50.0 => LogLevel::Warn,
        n if n < 60.0 => LogLevel::Error,
        _ => LogLevel::Fatal,
    })
}

fn lettered(letter: &str) -> Option<LogLevel> {
    Some(match letter {
        "T" => LogLevel::Trace,
        "D" => LogLevel::Debug,
        "I" => LogLevel::Info,
        "W" => LogLevel::Warn,
        "E" => LogLevel::Error,
        "F" | "C" => LogLevel::Fatal,
        _ => return None,
    })
}

fn valued(value: &Value) -> Option<LogLevel> {
    match value {
        Value::String(word) => named(word).or_else(|| numbered(word.parse().ok()?)),
        Value::Number(number) => numbered(number.as_f64()?),
        // `"level":{"name":"info"}`
        Value::Object(fields) => valued(fields.get("name")?),
        _ => None,
    }
}

const FIELDS: [&str; 11] = [
    "level", "severity", "lvl", "loglevel", "log.level", "levelname", "Level", "@l", "LogLevel", "level_name",
    "severity_text",
];

fn in_json(line: &str) -> Option<LogLevel> {
    let fields = match serde_json::from_str(line) {
        Ok(Value::Object(fields)) => fields,
        _ => return None,
    };
    let own = FIELDS.iter().find_map(|name| valued(fields.get(*name)?));
    // The Elastic schema nests it, MongoDB writes one letter.
    own.or_else(|| valued(fields.get("log")?.get("level")?)).or_else(|| {
        let letter = fields.get("s").filter(|_| fields.contains_key("c") && fields.contains_key("msg"))?;
        lettered(letter.as_str()?.get(..1)?)
    })
}

fn pattern(text: &str) -> Regex {
    Regex::new(text).expect("a pattern of ours")
}

/// `level=info`, `"severity": "ERROR"` in JSON that was cut.
static FIELD: LazyLock<Regex> = LazyLock::new(|| {
    pattern(r#"(?i)(?:^|[\s,{\["])(?:log[._]?)?(?:level|lvl|severity)(?:name)?"?\s?[=:]\s?"?([a-z]{3,13}|\d\d)\b"#)
});
/// klog's `E0102 03:04:05`, `[E]`, `[W 2024-…`, and Android's ` E/tag`.
static LETTER: LazyLock<Regex> =
    LazyLock::new(|| pattern(r"^(?:([IWEF])\d{4} \d\d:\d\d:|.{0,40}?\[([TDIWEFC])(?:\]| \d))"));
/// `1:M 01 Jan 2024 00:00:00.000 * Ready`
static REDIS: LazyLock<Regex> =
    LazyLock::new(|| pattern(r"^\d+:[XCSM] \d\d [A-Z][a-z]{2} \d{4} [\d:.]+ ([.\-*#]) "));
static SYSLOG: LazyLock<Regex> = LazyLock::new(|| pattern(r"^<(\d{1,3})>"));
/// `[error]`, `|INFO|`, `<warn>`
static ENCLOSED: LazyLock<Regex> = LazyLock::new(|| {
    pattern(
        r"(?i)[\[(<|]\s?(?:[a-z_]{1,24}:)?(trace|debug|info|notice|warn|warning|error|err|crit|critical|alert|emerg|fatal|panic|severe)\s?[\])>|]",
    )
});
/// A word in capitals on its own.
static CAPITALS: LazyLock<Regex> = LazyLock::new(|| {
    pattern(
        r#"(?:^|[\s\[(<|:;,/-])(TRACE|TRC|DEBUG|DEBU|DBG|INFO|INF|NOTICE|WARN|WARNING|WRN|ERROR|ERRO|ERR|SEVERE|FATAL|FTL|CRITICAL|CRIT|PANIC|EMERG|ALERT)(?:$|[\s\])>|:;,!/-])"#,
    )
});
/// `error: no such file`, `warn: Microsoft.AspNetCore[0]`, `LOG:  ready`
static BEFORE_COLON: LazyLock<Regex> = LazyLock::new(|| {
    pattern(r"(?i)(?:^|[\s\]])(trace|trce|debug|dbug|info|log|notice|warn|warning|error|fail|crit|critical|fatal|panic)(?:\[[^\]]{0,20}\])?:(?:\s|$)")
});
/// An exception that nobody gave a level.
static EXCEPTION: LazyLock<Regex> = LazyLock::new(|| {
    pattern(r"^(?:Traceback \(most recent call last\)|Exception in thread|(?:[\w$]+\.)*[\w$]*(?:Exception|Error)(?::|$))")
});
static PANIC: LazyLock<Regex> = LazyLock::new(|| pattern(r"^thread '[^']*' (?:\(\d+\) )?panicked at"));

/// What PostgreSQL adds to the message before.
static MORE_ABOUT_IT: LazyLock<Regex> =
    LazyLock::new(|| pattern(r"(?:^|\s)(?:DETAIL|HINT|STATEMENT|CONTEXT|QUERY|LOCATION):  "));

/// CHOSEN: a level stands near the start of a line; further on it is part
/// of what the line tells.
const HEAD: usize = 200;

/// The level a line gives itself.
pub(crate) fn level(line: &str) -> Option<LogLevel> {
    let text = line.trim_start();
    if text.starts_with('{')
        && let Some(level) = in_json(text)
    {
        return Some(level);
    }
    let head = &text[..text.floor_char_boundary(HEAD)];
    let word = |pattern: &Regex| named(pattern.captures(head)?.get(1)?.as_str());
    let field = || {
        let found = FIELD.captures(head)?;
        let value = found.get(1)?.as_str();
        named(value).or_else(|| numbered(value.parse().ok()?))
    };
    let letter = || {
        let found = LETTER.captures(head)?;
        lettered(found.get(1).or(found.get(2))?.as_str())
    };
    let redis = || {
        Some(match REDIS.captures(head)?.get(1)?.as_str() {
            "." => LogLevel::Debug,
            "#" => LogLevel::Warn,
            _ => LogLevel::Info,
        })
    };
    let syslog = || {
        let priority: u32 = SYSLOG.captures(head)?.get(1)?.as_str().parse().ok()?;
        Some(match priority % 8 {
            0..=2 => LogLevel::Fatal,
            3 => LogLevel::Error,
            4 => LogLevel::Warn,
            7 => LogLevel::Debug,
            _ => LogLevel::Info,
        })
    };
    let exception = || EXCEPTION.is_match(head).then_some(LogLevel::Error);
    let panic = || PANIC.is_match(head).then_some(LogLevel::Fatal);
    field()
        .or_else(letter)
        .or_else(redis)
        .or_else(syslog)
        .or_else(|| word(&ENCLOSED))
        .or_else(|| word(&CAPITALS))
        .or_else(|| word(&BEFORE_COLON))
        .or_else(exception)
        .or_else(panic)
}

/// Gives lines that go on with the one before, such as a stack trace, its
/// level. One for each stream of a container.
#[derive(Default)]
pub(crate) struct Levels {
    last: Option<LogLevel>,
    /// A Python trace ends with a line that is not indented.
    in_trace: bool,
}

impl Levels {
    pub fn next(&mut self, line: &str) -> LogLevel {
        if line.trim().is_empty() {
            return self.last.unwrap_or(LogLevel::Unknown);
        }
        let goes_on = line.starts_with([' ', '}', ')', ']'])
            || ["at ", "Caused by:", "... ", "goroutine ", "stack backtrace:"]
                .iter()
                .any(|start| line.starts_with(start))
            || MORE_ABOUT_IT.is_match(&line[..line.floor_char_boundary(HEAD)]);
        let own = level(line);
        if line.starts_with("Traceback (") {
            self.in_trace = true;
            // Logged by something that said how serious it is, or not.
            let before = self.last.filter(|l| matches!(l, LogLevel::Warn | LogLevel::Error | LogLevel::Fatal));
            self.last = before.or(own);
        } else if goes_on {
            // `  INFO ready` is indented and still a line of its own, but a
            // trace quotes code that may name any level.
            if !self.in_trace && own.is_some() {
                self.last = own;
            }
        } else if self.in_trace {
            self.in_trace = false;
            if !EXCEPTION.is_match(line) {
                self.last = own;
            }
        } else {
            self.last = own;
        }
        self.last.unwrap_or(LogLevel::Unknown)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use LogLevel::*;

    #[test]
    fn a_line_is_shown_without_what_a_terminal_does_with_it() {
        let shown = |raw: &str| clean(raw.as_bytes());
        assert_eq!(shown("\x1b[1;31merror\x1b[0m: \x1b[38;2;1;2;3mred\x1b[m"), "error: red");
        assert_eq!(shown("\x1b]0;title\x07a\x1b]8;;http://x\x1b\\link\x1b]8;;\x1b\\"), "alink");
        assert_eq!(shown("\x1b(Ba\x1b=b\u{9b}31mc"), "abc");
        assert_eq!(shown(" 10 %\r 50 %\r100 %\r"), "100 %");
        assert_eq!(shown("a\tb\0c\u{7}\u{8}"), "a    bc");
        assert_eq!(shown("user\u{202e}gpj.exe"), "usergpj.exe");
        // Cut in the middle.
        assert_eq!(shown("a\x1b[31"), "a");
        assert_eq!(shown("a\x1b]0;never ends"), "a");
        assert_eq!(shown("a\x1b"), "a");
        assert_eq!(clean(b"caf\xc3\xa9 \xff"), "café \u{fffd}");
    }

    #[test]
    fn a_level_is_read_from_the_usual_formats() {
        for (line, expected) in [
            // JSON.
            (r#"{"level":"info","msg":"an ERROR in the text"}"#, Info),
            (r#"{"time":1,"level":50,"msg":"pino"}"#, Error),
            (r#"{"severity":"WARNING","message":"x"}"#, Warn),
            (r#"{"log":{"level":"debug"},"message":"x"}"#, Debug),
            (r#"{"@t":"2024","@l":"Fatal","@m":"serilog"}"#, Fatal),
            (r#"{"t":{"$date":"2024"},"s":"W","c":"NETWORK","id":1,"msg":"x"}"#, Warn),
            (r#"{"msg":"cut in the middle","level":"error","stack":"at"#, Error),
            // key=value.
            (r#"time="2024-01-01T00:00:00Z" level=warning msg="disk ERROR soon""#, Warn),
            ("ts=1 lvl=eror msg=x", Error),
            ("severity: critical", Fatal),
            // Enclosed.
            ("2024/01/01 00:00:00 [error] 7#7: *1 open() failed", Error),
            ("[Mon Jan 01 00:00:00 2024] [core:notice] [pid 1] resuming", Info),
            ("2024-01-01 00:00:00,000 |DEBUG| x", Debug),
            ("2024-01-01T00:00:00Z 0 [Warning] [MY-010068] CA certificate", Warn),
            ("[2024-01-01 00:00:00 +0000] [1] [INFO] Booting worker", Info),
            // In capitals.
            ("2024-01-01 00:00:00.000  INFO 1 --- [main] o.s.App : Started", Info),
            ("2024-01-01T00:00:00Z ERROR my::crate: failed", Error),
            ("ERROR:root:python", Error),
            ("2024-01-01 00:00:00 UTC [1] FATAL:  the database system is starting up", Fatal),
            ("2024-01-01 00:00:00 UTC [1] LOG:  ready to accept connections", Info),
            ("npm ERR! missing script", Error),
            // Letters and signs.
            ("E0102 03:04:05.000000       1 server.go:1] x", Error),
            ("[W 2024-01-01 00:00:00 app] x", Warn),
            ("[I] ready", Info),
            ("1:M 01 Jan 2024 00:00:00.000 # WARNING overcommit", Warn),
            ("1:M 01 Jan 2024 00:00:00.000 * Ready to accept connections", Info),
            ("<11>kernel: x", Error),
            // Before a colon.
            ("info: Microsoft.Hosting.Lifetime[0]", Info),
            ("fail: Microsoft.AspNetCore[1]", Error),
            ("panic: runtime error: index out of range", Fatal),
            ("Error: listen EADDRINUSE", Error),
            // Exceptions.
            ("java.lang.NullPointerException: x", Error),
            ("Exception in thread \"main\" x", Error),
            ("thread 'main' panicked at src/main.rs:1:1:", Fatal),
        ] {
            assert_eq!(level(line), Some(expected), "{line}");
        }
        for line in [
            r#"127.0.0.1 - - [01/Jan/2024:00:00:00 +0000] "GET /info HTTP/1.1" 200 5"#,
            "Listening on port 80",
            "loading information about warnings",
            r#"{"msg":"no level"}"#,
            "level of the water: high",
            "",
            "<999999>x",
        ] {
            assert_eq!(level(line), None, "{line}");
        }
        // Far into a line it is a word like any other.
        assert_eq!(level(&format!("{} ERROR", "x ".repeat(200))), None);
        assert_eq!(level(&"é".repeat(300)), None);
    }

    #[test]
    fn a_stack_trace_has_the_level_of_its_first_line() {
        let read = |lines: &[&str]| {
            let mut levels = Levels::default();
            lines.iter().map(|line| levels.next(line)).collect::<Vec<_>>()
        };
        assert_eq!(
            read(&["ERROR x", "java.lang.Error: y", "    at a.B(C.java:1)", "Caused by: z", "    ... 3 more", "INFO fine", "plain"]),
            [Error, Error, Error, Error, Error, Info, Unknown]
        );
        let python = ["Traceback (most recent call last):", "  File \"a.py\", line 1", "    raise INFO ", "ValueError: x", "plain"];
        assert_eq!(read(&python), [Error, Error, Error, Error, Unknown]);
        assert_eq!(read(&["WARNING:root:x", python[0], python[1], "KeyError: 'a'"]), [Warn; 4]);
        assert_eq!(read(&["  INFO indented", "    WARN too", "    more"]), [Info, Warn, Warn]);
        assert_eq!(read(&["panic: x", "", "goroutine 1 [running]:"]), [Fatal; 3]);
        assert_eq!(read(&["    nothing before"]), [Unknown]);
        let postgres = ["2024-01-01 UTC [7] ERROR:  duplicate key", "2024-01-01 UTC [7] DETAIL:  Key (id)=(1) already exists."];
        assert_eq!(read(&postgres), [Error, Error]);
    }
}
