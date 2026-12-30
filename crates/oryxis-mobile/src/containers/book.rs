//! The lines of a log that are kept, in the order of their times, and which
//! of them are shown. Bounded in lines and in bytes.

use std::collections::VecDeque;

use regex::{Regex, RegexBuilder};

use super::line::{clean, Levels, LogLevel, MAX_LINE};
use crate::MobileError;

/// CHOSEN: what a person can still search through on a phone.
pub(crate) const MAX_LINES: usize = 10_000;
/// CHOSEN: long lines reach this first.
const MAX_BYTES: usize = 16 * 1024 * 1024;
/// CHOSEN: one answer to the app, so that its screen goes on in between.
const PART_LINES: usize = 1_000;
const PART_BYTES: usize = 1024 * 1024;
/// CHOSEN: enough to see a line full of matches.
const MAX_MATCHES: usize = 32;
/// CHOSEN: far above what somebody types.
const MAX_PATTERN: usize = 500;

/// Which lines are shown.
#[derive(Debug, Clone, uniffi::Record)]
pub struct LogFilter {
    pub levels: Vec<LogLevel>,
    /// Only lines with this in them. All, when empty.
    pub text: String,
    /// `text` is a regular expression.
    #[uniffi(default = false)]
    pub regex: bool,
    #[uniffi(default = false)]
    pub case_sensitive: bool,
    /// No lines with this in them, as it stands here.
    #[uniffi(default = "")]
    pub exclude: String,
    #[uniffi(default = true)]
    pub stdout: bool,
    #[uniffi(default = true)]
    pub stderr: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct LogLine {
    /// Its own among the lines of this log.
    pub id: u64,
    /// Which of the containers wrote it, by its place among those asked for.
    pub source: u32,
    pub stderr: bool,
    /// Milliseconds since 1970.
    pub time: Option<i64>,
    pub level: LogLevel,
    pub text: String,
    /// Where the text that was searched for starts and ends, one pair after
    /// the other, counted as Kotlin counts characters.
    pub matches: Vec<u32>,
}

/// What became of the shown lines since the last time they were asked for:
/// take `dropped` from the front, keep `kept` of the rest, add `added`.
#[derive(Debug, Clone, uniffi::Record)]
pub struct LogChanges {
    pub dropped: u32,
    pub kept: u32,
    pub added: Vec<LogLine>,
    /// Ask again at once.
    pub more: bool,
}

struct Line {
    id: u64,
    source: u32,
    stderr: bool,
    /// Nanoseconds, to put lines in order with.
    time: Option<i64>,
    level: LogLevel,
    text: Box<str>,
}

/// A line on its way into the book.
pub(crate) struct NewLine {
    source: u32,
    stderr: bool,
    time: Option<i64>,
    level: LogLevel,
    text: Box<str>,
}

struct Filter {
    levels: [bool; 7],
    text: Option<Regex>,
    exclude: Option<Regex>,
    stdout: bool,
    stderr: bool,
}

fn compile(text: &str, regex: bool, case_sensitive: bool) -> Result<Option<Regex>, MobileError> {
    if text.is_empty() {
        return Ok(None);
    }
    if text.len() > MAX_PATTERN {
        return Err(MobileError::Invalid("This is too long to search for".into()));
    }
    let pattern = if regex { text.into() } else { regex::escape(text) };
    let made = RegexBuilder::new(&pattern)
        .case_insensitive(!case_sensitive)
        // This engine never takes longer than the text is long, only memory.
        .size_limit(1024 * 1024)
        .dfa_size_limit(1024 * 1024)
        .build();
    made.map(Some).map_err(|e| {
        MobileError::Invalid(match e {
            regex::Error::CompiledTooBig(_) => "This regular expression is too large".into(),
            // The parser draws a picture first; its last line says it in words.
            e => {
                let text = e.to_string();
                let why = text.lines().last().unwrap_or_default().trim_start_matches("error: ");
                format!("Not a regular expression: {why}")
            }
        })
    })
}

impl Filter {
    fn new(filter: &LogFilter) -> Result<Self, MobileError> {
        let mut levels = [false; 7];
        for level in &filter.levels {
            levels[*level as usize] = true;
        }
        Ok(Self {
            levels,
            text: compile(&filter.text, filter.regex, filter.case_sensitive)?,
            exclude: compile(&filter.exclude, false, filter.case_sensitive)?,
            stdout: filter.stdout,
            stderr: filter.stderr,
        })
    }

    fn shows(&self, line: &Line) -> bool {
        self.levels[line.level as usize]
            && (if line.stderr { self.stderr } else { self.stdout })
            && self.text.as_ref().is_none_or(|t| t.is_match(&line.text))
            && !self.exclude.as_ref().is_some_and(|t| t.is_match(&line.text))
    }

    fn matches(&self, text: &str) -> Vec<u32> {
        let mut places = Vec::new();
        let (mut at, mut counted) = (0, 0u32);
        for found in self.text.iter().flat_map(|t| t.find_iter(text)).filter(|m| !m.is_empty()).take(MAX_MATCHES) {
            for place in [found.start(), found.end()] {
                counted += text[at..place].chars().map(|c| c.len_utf16() as u32).sum::<u32>();
                at = place;
                places.push(counted);
            }
        }
        places
    }
}

pub(crate) struct Book {
    lines: VecDeque<Line>,
    bytes: usize,
    /// How many lines left the front. A line's position is its place in
    /// `lines` and this, so that it stays the same.
    gone: usize,
    next_id: u64,
    filter: Filter,
    /// The positions of the shown lines.
    shown: VecDeque<usize>,
    /// How many of `shown` the app has, and what it has to undo first.
    told: usize,
    dropped: u32,
}

impl Default for Book {
    fn default() -> Self {
        let filter = Filter { levels: [true; 7], text: None, exclude: None, stdout: true, stderr: true };
        Self {
            lines: VecDeque::new(),
            bytes: 0,
            gone: 0,
            next_id: 0,
            filter,
            shown: VecDeque::new(),
            told: 0,
            dropped: 0,
        }
    }
}

impl Book {
    /// Put lines where their times belong: the two streams of a container
    /// come apart, and several containers come one after the other.
    pub fn add(&mut self, mut new: Vec<NewLine>) {
        // Stable, so equal times stay as they came. A line without one stays
        // behind the line before it.
        let mut last = None;
        for line in &mut new {
            line.time = line.time.or(last);
            last = line.time;
        }
        new.sort_by_key(|line| line.time);
        let Some(first) = new.first().map(|line| line.time) else { return };
        let mut place = self.lines.len();
        if self.lines.back().is_some_and(|line| line.time > first) {
            place = self.lines.partition_point(|line| line.time <= first);
        }
        let mut after = self.lines.split_off(place);
        let from = self.gone + place;
        let still_shown = self.shown.partition_point(|at| *at < from);
        self.shown.truncate(still_shown);
        self.told = self.told.min(still_shown);
        for line in new {
            while after.front().is_some_and(|old| old.time <= line.time) {
                self.lines.extend(after.pop_front());
            }
            self.bytes += line.text.len();
            let id = self.next_id;
            self.next_id += 1;
            let NewLine { source, stderr, time, level, text } = line;
            self.lines.push_back(Line { id, source, stderr, time, level, text });
        }
        self.lines.append(&mut after);
        self.show_from(place);
        while self.lines.len() > MAX_LINES || self.bytes > MAX_BYTES {
            let Some(old) = self.lines.pop_front() else { break };
            self.bytes -= old.text.len();
            if self.shown.front() == Some(&self.gone) {
                self.shown.pop_front();
                if self.told > 0 {
                    self.told -= 1;
                    self.dropped += 1;
                }
            }
            self.gone += 1;
        }
    }

    fn show_from(&mut self, place: usize) {
        for (at, line) in self.lines.iter().enumerate().skip(place) {
            if self.filter.shows(line) {
                self.shown.push_back(self.gone + at);
            }
        }
    }

    pub fn set_filter(&mut self, filter: &LogFilter) -> Result<(), MobileError> {
        self.filter = Filter::new(filter)?;
        self.shown.clear();
        self.told = 0;
        self.show_from(0);
        Ok(())
    }

    /// Shown lines that the app does not have yet.
    pub fn waiting(&self) -> usize {
        self.shown.len() - self.told
    }

    pub fn changes(&mut self) -> LogChanges {
        let mut added = Vec::new();
        let mut bytes = 0;
        for at in self.shown.iter().skip(self.told).take(PART_LINES) {
            let line = &self.lines[at - self.gone];
            bytes += line.text.len();
            added.push(LogLine {
                id: line.id,
                source: line.source,
                stderr: line.stderr,
                time: line.time.map(|t| t.div_euclid(1_000_000)),
                level: line.level,
                text: line.text.to_string(),
                matches: self.filter.matches(&line.text),
            });
            if bytes > PART_BYTES {
                break;
            }
        }
        let kept = self.told as u32;
        self.told += added.len();
        LogChanges { dropped: std::mem::take(&mut self.dropped), kept, added, more: self.waiting() > 0 }
    }
}

/// Makes lines of one stream of one container.
pub(crate) struct Lines {
    source: u32,
    stderr: bool,
    levels: Levels,
    /// The line that is not complete yet, up to `MAX_LINE` and the time.
    rest: Vec<u8>,
    cut: bool,
    /// What the program itself said, not the container: it has no time.
    pub said: String,
}

/// CHOSEN: the length of a time with nanoseconds and a time zone.
const MAX_TIME: usize = 40;
/// CHOSEN: one reason why there is no log.
const MAX_SAID: usize = 500;

impl Lines {
    pub fn new(source: u32, stderr: bool) -> Self {
        Self { source, stderr, levels: Levels::default(), rest: Vec::new(), cut: false, said: String::new() }
    }

    pub fn read(&mut self, mut data: &[u8], lines: &mut Vec<NewLine>) {
        while let Some(end) = data.iter().position(|b| *b == b'\n') {
            self.keep(&data[..end]);
            self.end(lines);
            data = &data[end + 1..];
        }
        self.keep(data);
    }

    /// The last line may have no end.
    pub fn finish(&mut self, lines: &mut Vec<NewLine>) {
        if !self.rest.is_empty() {
            self.end(lines);
        }
    }

    fn keep(&mut self, data: &[u8]) {
        let room = (MAX_LINE + MAX_TIME).saturating_sub(self.rest.len());
        self.rest.extend_from_slice(&data[..data.len().min(room)]);
        self.cut |= data.len() > room;
    }

    fn end(&mut self, lines: &mut Vec<NewLine>) {
        let raw = std::mem::take(&mut self.rest);
        let cut = std::mem::take(&mut self.cut);
        let space = raw.iter().take(MAX_TIME).position(|b| *b == b' ').unwrap_or(raw.len().min(MAX_TIME));
        let time = std::str::from_utf8(&raw[..space]).ok().and_then(|t| chrono::DateTime::parse_from_rfc3339(t).ok());
        let Some(time) = time else {
            if self.stderr && self.said.len() < MAX_SAID {
                self.said.push_str(&clean(&raw));
                self.said.push('\n');
            }
            return;
        };
        let mut text = clean(raw.get(space + 1..).unwrap_or_default());
        let level = self.levels.next(&text);
        if cut {
            text.push('…');
        }
        lines.push(NewLine {
            source: self.source,
            stderr: self.stderr,
            time: time.timestamp_nanos_opt(),
            level,
            text: text.into(),
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use LogLevel::*;

    fn all() -> LogFilter {
        LogFilter {
            levels: vec![Trace, Debug, Info, Warn, Error, Fatal, Unknown],
            text: String::new(),
            regex: false,
            case_sensitive: false,
            exclude: String::new(),
            stdout: true,
            stderr: true,
        }
    }

    fn line(second: i64, text: &str) -> NewLine {
        NewLine { source: 0, stderr: false, time: Some(second * 1_000_000_000), level: Unknown, text: text.into() }
    }

    /// The app's side: a list that only ever sees the changes.
    #[derive(Default)]
    struct App(Vec<LogLine>);

    impl App {
        fn update(&mut self, book: &mut Book) -> Vec<&str> {
            loop {
                let changes = book.changes();
                self.0.drain(..changes.dropped as usize);
                self.0.truncate(changes.kept as usize);
                self.0.extend(changes.added);
                if !changes.more {
                    break self.0.iter().map(|l| l.text.as_str()).collect();
                }
            }
        }
    }

    #[test]
    fn lines_are_cut_out_of_a_stream() {
        let mut stream = Lines::new(2, true);
        let mut lines = Vec::new();
        stream.read(b"2024-01-01T00:00:01.5Z level=er", &mut lines);
        assert!(lines.is_empty());
        stream.read(b"ror x\r\n2024-01-01T02:00:02+02:00   more\n2024-01-01T00:00:03Z\nError response", &mut lines);
        stream.read(b" from daemon: gone", &mut lines);
        stream.finish(&mut lines);
        let read: Vec<_> = lines.iter().map(|l| (l.time.unwrap() / 1_000_000 % 100_000, l.level, &*l.text)).collect();
        assert_eq!(read, [(1500, Error, "level=error x"), (2000, Error, "  more"), (3000, Error, "")]);
        assert!(lines.iter().all(|l| l.source == 2 && l.stderr));
        assert_eq!(stream.said, "Error response from daemon: gone\n");

        // A line without an end takes no more room than another.
        lines.clear();
        stream.read(b"2024-01-01T00:00:04Z ", &mut lines);
        for _ in 0..1000 {
            stream.read(&[b'x'; 1000], &mut lines);
        }
        assert!(stream.rest.len() <= MAX_LINE + MAX_TIME);
        stream.read(b"\n2024-01-01T00:00:05Z next\n", &mut lines);
        assert!(lines[0].text.ends_with("x…") && lines[0].text.len() <= MAX_LINE + MAX_TIME + 3);
        assert_eq!(&*lines[1].text, "next");
    }

    #[test]
    fn late_lines_go_where_their_times_belong() {
        let (mut book, mut app) = (Book::default(), App::default());
        book.add(vec![line(1, "a"), line(3, "c"), line(5, "e")]);
        assert_eq!(app.update(&mut book), ["a", "c", "e"]);
        book.add(vec![line(4, "d"), line(2, "b"), line(5, "f")]);
        let changes = book.changes();
        assert_eq!((changes.dropped, changes.kept, changes.added.len()), (0, 1, 5));
        app.0.truncate(1);
        app.0.extend(changes.added);
        assert_eq!(app.update(&mut book), ["a", "b", "c", "d", "e", "f"]);
        // Behind what the app has, nothing is sent twice.
        book.add(vec![line(7, "h")]);
        book.add(vec![line(6, "g"), NewLine { time: None, ..line(0, "g too") }]);
        let changes = book.changes();
        assert_eq!((changes.kept, changes.added.len()), (6, 3));
        app.0.extend(changes.added);
        assert_eq!(app.update(&mut book)[6..], ["g", "g too", "h"]);
        let mut ids: Vec<_> = app.0.iter().map(|l| l.id).collect();
        ids.sort();
        ids.dedup();
        assert_eq!(ids.len(), 9);
    }

    #[test]
    fn the_oldest_lines_make_room() {
        let (mut book, mut app) = (Book::default(), App::default());
        book.set_filter(&LogFilter { text: "0".into(), ..all() }).unwrap();
        let numbers = |from: usize, to: usize| (from..to).map(|n| line(n as i64, &n.to_string())).collect::<Vec<_>>();
        book.add(numbers(0, MAX_LINES));
        let shown = app.update(&mut book).len();
        assert!(shown > PART_LINES, "comes in parts");
        for from in (MAX_LINES..3 * MAX_LINES).step_by(333) {
            book.add(numbers(from, from + 333));
            // Not every time, as when the screen is paused.
            if from % 2 == 0 {
                app.update(&mut book);
            }
        }
        let shown: Vec<String> = app.update(&mut book).into_iter().map(Into::into).collect();
        let expected: Vec<_> = book.lines.iter().map(|l| l.text.to_string()).filter(|t| t.contains('0')).collect();
        assert_eq!(shown, expected);
        assert_eq!(book.lines.len(), MAX_LINES);

        let long = "x".repeat(MAX_LINE);
        book.add((0..4_000).map(|_| line(1_000_000, &long)).collect());
        assert!(book.bytes <= MAX_BYTES && book.lines.len() < 4_000);
        assert_eq!(book.bytes, book.lines.iter().map(|l| l.text.len()).sum::<usize>());
        // Older than everything in a full book: gone at once.
        book.add(vec![line(1, "0")]);
        assert!(app.update(&mut book).is_empty());
    }

    #[test]
    fn lines_are_found_and_left_out() {
        let mut book = Book::default();
        let with = |text: &str, level, stderr| NewLine { level, stderr, ..line(1, text) };
        book.add(vec![
            with("GET /Health 200", Info, false),
            with("POST /pay 500", Error, true),
            with("Grüße 🎉 get", Unknown, false),
            with("a.b", Debug, true),
        ]);
        let mut shown = |filter: LogFilter| {
            book.set_filter(&filter).unwrap();
            App::default().update(&mut book).into_iter().map(String::from).collect::<Vec<_>>()
        };
        assert_eq!(shown(all()).len(), 4);
        assert_eq!(shown(LogFilter { text: "get".into(), ..all() }), ["GET /Health 200", "Grüße 🎉 get"]);
        assert_eq!(shown(LogFilter { text: "get".into(), case_sensitive: true, ..all() }), ["Grüße 🎉 get"]);
        assert_eq!(shown(LogFilter { text: ".".into(), ..all() }), ["a.b"], "a dot is a dot");
        assert_eq!(shown(LogFilter { text: r"\b[25]00$".into(), regex: true, ..all() }).len(), 2);
        assert_eq!(shown(LogFilter { exclude: "HEALTH".into(), ..all() }).len(), 3);
        assert_eq!(shown(LogFilter { stdout: false, ..all() }), ["POST /pay 500", "a.b"]);
        assert_eq!(shown(LogFilter { stderr: false, exclude: "get".into(), ..all() }), [""; 0]);
        assert_eq!(shown(LogFilter { levels: vec![Error, Unknown], ..all() }), ["POST /pay 500", "Grüße 🎉 get"]);

        book.set_filter(&LogFilter { text: "[a-zü]+".into(), regex: true, ..all() }).unwrap();
        let found = &book.changes().added[2];
        let units: Vec<u16> = found.text.encode_utf16().collect();
        let words: Vec<_> = found
            .matches
            .chunks(2)
            .map(|m| String::from_utf16(&units[m[0] as usize..m[1] as usize]).unwrap())
            .collect();
        assert_eq!(words, ["Grü", "e", "get"]);

        let no = book.set_filter(&LogFilter { text: "(".into(), regex: true, ..all() });
        assert_eq!(no.unwrap_err().to_string(), "Not a regular expression: unclosed group");
        assert!(book.set_filter(&LogFilter { text: "a{9999}{9999}".into(), regex: true, ..all() }).is_err());
        // An empty match is in every line, and nothing to mark.
        book.set_filter(&LogFilter { text: "x*".into(), regex: true, ..all() }).unwrap();
        let every = book.changes().added;
        assert!(every.len() == 4 && every.iter().all(|l| l.matches.is_empty()));
    }
}
