//! The screen of an open shell: the desktop's emulator behind the calls
//! an Android view makes. The view draws what [`Terminal::frame`] says and
//! reports what the person did; every byte sent to the server is decided
//! here, because what a key means depends on the emulator's modes.

use alacritty_terminal::event::{Event, EventListener};
use alacritty_terminal::grid::{Dimensions, Scroll};
use alacritty_terminal::index::{Column, Point, Side};
use alacritty_terminal::selection::{Selection, SelectionType};
use alacritty_terminal::term::cell::Flags;
use alacritty_terminal::term::color::Colors;
use alacritty_terminal::term::{viewport_to_point, Config, Osc52, Term, TermMode};
use alacritty_terminal::vte::ansi::{Color, CursorShape, NamedColor, Processor, Rgb};
use std::sync::{Arc, Mutex};
use std::time::Instant;

/// CHOSEN: a phone's memory, not the desktop's 10 000.
const SCROLLBACK: usize = 5_000;
/// The smallest grid asked of the server; full-screen programs misbehave
/// on less, and a view can briefly measure zero.
const MIN_COLS: u16 = 10;
const MIN_ROWS: u16 = 2;

/// Bytes per cell in [`ScreenFrame::cells`]: character and flags, text
/// colour, background, each a little-endian `u32`.
const CELL_BYTES: usize = 12;
/// The flags sit above the 21 bits a character takes.
const FLAG_BOLD: u32 = 1 << 21;
const FLAG_ITALIC: u32 = 1 << 22;
const FLAG_UNDERLINE: u32 = 1 << 23;
const FLAG_STRIKE: u32 = 1 << 24;
const FLAG_WIDE: u32 = 1 << 25;
const FLAG_SELECTED: u32 = 1 << 26;

/// The visible screen at one moment.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ScreenFrame {
    pub cols: u16,
    pub rows: u16,
    /// Row by row, 12 bytes a cell: `u32` LE character (21 bits) and
    /// flags, `u32` text colour, `u32` background (ARGB).
    pub cells: Vec<u8>,
    /// Marks that combine with a cell's character.
    pub combining: Vec<CombiningMark>,
    pub background: u32,
    /// `None` when the program hid it, or when scrolled back.
    pub cursor: Option<ScreenCursor>,
    /// How many lines are above the screen, and how many of them are
    /// scrolled into view.
    pub history: u32,
    pub scrolled: u32,
    /// The program's title, empty when it set none.
    pub title: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct CombiningMark {
    pub row: u16,
    pub col: u16,
    pub marks: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ScreenCursor {
    pub row: u16,
    pub col: u16,
    pub shape: ScreenCursorShape,
    pub color: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ScreenCursorShape {
    Block,
    Underline,
    Bar,
}

/// A key that is not text.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TerminalKey {
    Enter,
    Tab,
    Backspace,
    Escape,
    Up,
    Down,
    Left,
    Right,
    Home,
    End,
    PageUp,
    PageDown,
    Insert,
    Delete,
    Function { number: u8 },
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, uniffi::Record)]
pub struct KeyModifiers {
    pub ctrl: bool,
    pub alt: bool,
    pub shift: bool,
}

/// What the emulator asks of the outside while it reads output.
#[derive(Default)]
pub(crate) struct Requests {
    pub replies: Vec<u8>,
    pub clipboard: Option<String>,
    title: Option<String>,
}

#[derive(Clone, Default)]
struct Proxy(Arc<Mutex<Requests>>);

impl EventListener for Proxy {
    fn send_event(&self, event: Event) {
        let mut requests = self.0.lock().unwrap_or_else(|p| p.into_inner());
        match event {
            Event::PtyWrite(text) => requests.replies.extend(text.into_bytes()),
            Event::ColorRequest(index, reply) => {
                requests.replies.extend(reply(default_color(index)).into_bytes());
            }
            Event::Title(title) => requests.title = Some(title),
            Event::ResetTitle => requests.title = Some(String::new()),
            // A program may set the clipboard (tmux, vim), as on the
            // desktop; `ClipboardLoad` goes unanswered, because a server
            // has no business reading a phone's clipboard.
            Event::ClipboardStore(_, text) => requests.clipboard = Some(text),
            _ => {}
        }
    }
}

struct Size {
    cols: u16,
    rows: u16,
}

impl Dimensions for Size {
    fn total_lines(&self) -> usize {
        self.screen_lines()
    }

    fn screen_lines(&self) -> usize {
        usize::from(self.rows)
    }

    fn columns(&self) -> usize {
        usize::from(self.cols)
    }
}

pub(crate) fn clamp_size(cols: u16, rows: u16) -> (u16, u16) {
    (cols.max(MIN_COLS), rows.max(MIN_ROWS))
}

pub(crate) struct Terminal {
    term: Term<Proxy>,
    parser: Processor,
    proxy: Proxy,
    title: String,
}

impl Terminal {
    pub fn new(cols: u16, rows: u16) -> Self {
        let (cols, rows) = clamp_size(cols, rows);
        let proxy = Proxy::default();
        let config = Config { scrolling_history: SCROLLBACK, osc52: Osc52::OnlyCopy, ..Default::default() };
        Self {
            term: Term::new(config, &Size { cols, rows }, proxy.clone()),
            parser: Processor::new(),
            proxy,
            title: String::new(),
        }
    }

    /// Read a piece of the server's output.
    pub fn feed(&mut self, output: &[u8]) -> Requests {
        // As on the desktop: output that trips the parser loses that piece,
        // not the session.
        let read = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            self.parser.advance(&mut self.term, output);
        }));
        if read.is_err() {
            tracing::error!("the terminal could not read {} bytes", output.len());
        }
        self.take_requests()
    }

    /// When a synchronized update that never ended must be shown anyway.
    pub fn update_deadline(&self) -> Option<Instant> {
        self.parser.sync_timeout().sync_timeout()
    }

    pub fn end_update(&mut self) -> Requests {
        self.parser.stop_sync(&mut self.term);
        self.take_requests()
    }

    fn take_requests(&mut self) -> Requests {
        let mut requests =
            std::mem::take(&mut *self.proxy.0.lock().unwrap_or_else(|p| p.into_inner()));
        if let Some(title) = requests.title.take() {
            self.title = title;
        }
        requests
    }

    pub fn resize(&mut self, cols: u16, rows: u16) {
        let (cols, rows) = clamp_size(cols, rows);
        self.term.resize(Size { cols, rows });
    }

    pub fn frame(&self) -> ScreenFrame {
        let (cols, rows) = (self.term.columns(), self.term.screen_lines());
        let content = self.term.renderable_content();
        let offset = content.display_offset;
        let mut cells = Vec::with_capacity(cols * rows * CELL_BYTES);
        let mut combining = Vec::new();
        for indexed in content.display_iter {
            let cell = indexed.cell;
            let flags = cell.flags;
            let mut fg = resolve(cell.fg, content.colors, flags.contains(Flags::BOLD));
            let mut bg = resolve(cell.bg, content.colors, false);
            if flags.contains(Flags::DIM) {
                fg = blend(fg, bg);
            }
            if flags.contains(Flags::INVERSE) {
                std::mem::swap(&mut fg, &mut bg);
            }
            let hidden = flags.intersects(
                Flags::HIDDEN | Flags::WIDE_CHAR_SPACER | Flags::LEADING_WIDE_CHAR_SPACER,
            );
            let mut code = if hidden || cell.c.is_control() { u32::from(' ') } else { u32::from(cell.c) };
            for (set, bit) in [
                (flags.contains(Flags::BOLD), FLAG_BOLD),
                (flags.contains(Flags::ITALIC), FLAG_ITALIC),
                (flags.intersects(Flags::ALL_UNDERLINES) || cell.hyperlink().is_some(), FLAG_UNDERLINE),
                (flags.contains(Flags::STRIKEOUT), FLAG_STRIKE),
                (flags.contains(Flags::WIDE_CHAR), FLAG_WIDE),
                (content.selection.is_some_and(|s| s.contains(indexed.point)), FLAG_SELECTED),
            ] {
                if set {
                    code |= bit;
                }
            }
            for word in [code, argb(fg), argb(bg)] {
                cells.extend_from_slice(&word.to_le_bytes());
            }
            if let Some(marks) = cell.zerowidth().filter(|_| !hidden) {
                combining.push(CombiningMark {
                    row: (indexed.point.line.0 + offset as i32) as u16,
                    col: indexed.point.column.0 as u16,
                    marks: marks.iter().collect(),
                });
            }
        }
        let shape = match content.cursor.shape {
            CursorShape::Hidden => None,
            CursorShape::Underline => Some(ScreenCursorShape::Underline),
            CursorShape::Beam => Some(ScreenCursorShape::Bar),
            CursorShape::Block | CursorShape::HollowBlock => Some(ScreenCursorShape::Block),
        };
        let cursor = shape.filter(|_| offset == 0).map(|shape| ScreenCursor {
            row: content.cursor.point.line.0.max(0) as u16,
            col: content.cursor.point.column.0 as u16,
            shape,
            color: argb(resolve(Color::Named(NamedColor::Cursor), content.colors, false)),
        });
        ScreenFrame {
            cols: cols as u16,
            rows: rows as u16,
            cells,
            combining,
            background: argb(resolve(Color::Named(NamedColor::Background), content.colors, false)),
            cursor,
            history: self.term.history_size() as u32,
            scrolled: offset as u32,
            title: self.title.clone(),
        }
    }

    /// A key's bytes. Sending anything returns to the newest line.
    pub fn key(&mut self, key: TerminalKey, modifiers: KeyModifiers) -> Vec<u8> {
        self.typed();
        encode_key(key, modifiers, self.term.mode().contains(TermMode::APP_CURSOR))
    }

    pub fn text(&mut self, text: &str, modifiers: KeyModifiers) -> Vec<u8> {
        self.typed();
        encode_text(text, modifiers)
    }

    pub fn paste(&mut self, text: &str) -> Vec<u8> {
        self.typed();
        encode_paste(text, self.term.mode().contains(TermMode::BRACKETED_PASTE))
    }

    fn typed(&mut self) {
        self.term.selection = None;
        self.term.scroll_display(Scroll::Bottom);
    }

    /// A drag of `lines` over a cell, up the history when positive. A
    /// program that reads the wheel gets it; one that only fills the
    /// screen (`less`) gets arrows; else the history scrolls.
    pub fn scroll(&mut self, lines: i32, col: u16, row: u16) -> Vec<u8> {
        let mode = *self.term.mode();
        let steps = lines.unsigned_abs().min(100) as usize;
        if mode.intersects(TermMode::MOUSE_MODE) {
            let button = if lines > 0 { 64 } else { 65 };
            return mouse_report(mode, button, col, row, true).repeat(steps);
        }
        if mode.contains(TermMode::ALT_SCREEN) {
            if !mode.contains(TermMode::ALTERNATE_SCROLL) {
                return Vec::new();
            }
            let key = if lines > 0 { TerminalKey::Up } else { TerminalKey::Down };
            return encode_key(key, KeyModifiers::default(), mode.contains(TermMode::APP_CURSOR)).repeat(steps);
        }
        self.term.scroll_display(Scroll::Delta(lines));
        Vec::new()
    }

    /// A tap, for a program that reads the mouse. Empty for any other.
    pub fn tap(&mut self, col: u16, row: u16) -> Vec<u8> {
        let mode = *self.term.mode();
        if !mode.intersects(TermMode::MOUSE_MODE) {
            return Vec::new();
        }
        let mut bytes = mouse_report(mode, 0, col, row, true);
        bytes.extend(mouse_report(mode, 0, col, row, false));
        bytes
    }

    fn point(&self, col: u16, row: u16) -> Point {
        let col = usize::from(col).min(self.term.columns() - 1);
        let row = usize::from(row).min(self.term.screen_lines() - 1);
        viewport_to_point(self.term.grid().display_offset(), Point::new(row, Column(col)))
    }

    /// Select the word under a long press.
    pub fn select_word(&mut self, col: u16, row: u16) {
        let point = self.point(col, row);
        self.term.selection = Some(Selection::new(SelectionType::Semantic, point, Side::Left));
    }

    /// Drag the selection's end.
    pub fn extend_selection(&mut self, col: u16, row: u16) {
        let point = self.point(col, row);
        if let Some(selection) = &mut self.term.selection {
            selection.update(point, Side::Right);
        }
    }

    pub fn select_all(&mut self) {
        let mut selection =
            Selection::new(SelectionType::Lines, Point::new(self.term.topmost_line(), Column(0)), Side::Left);
        selection.update(Point::new(self.term.bottommost_line(), self.term.last_column()), Side::Right);
        self.term.selection = Some(selection);
    }

    pub fn clear_selection(&mut self) {
        self.term.selection = None;
    }

    pub fn selected_text(&self) -> Option<String> {
        self.term.selection_to_string().filter(|t| !t.is_empty())
    }
}

fn encode_key(key: TerminalKey, m: KeyModifiers, app_cursor: bool) -> Vec<u8> {
    // xterm's modifier parameter.
    let code = 1 + u8::from(m.shift) + 2 * u8::from(m.alt) + 4 * u8::from(m.ctrl);
    let letter = |c: char| match (code, app_cursor) {
        (1, true) => format!("\x1bO{c}"),
        (1, false) => format!("\x1b[{c}"),
        _ => format!("\x1b[1;{code}{c}"),
    };
    let tilde = |n: u8| if code == 1 { format!("\x1b[{n}~") } else { format!("\x1b[{n};{code}~") };
    let alt = |bytes: &str| if m.alt { format!("\x1b{bytes}") } else { bytes.to_owned() };
    match key {
        TerminalKey::Enter => alt("\r"),
        TerminalKey::Tab if m.shift => "\x1b[Z".into(),
        TerminalKey::Tab => alt("\t"),
        TerminalKey::Backspace => alt(if m.ctrl { "\x08" } else { "\x7f" }),
        TerminalKey::Escape => alt("\x1b"),
        TerminalKey::Up => letter('A'),
        TerminalKey::Down => letter('B'),
        TerminalKey::Right => letter('C'),
        TerminalKey::Left => letter('D'),
        TerminalKey::Home => letter('H'),
        TerminalKey::End => letter('F'),
        TerminalKey::Insert => tilde(2),
        TerminalKey::Delete => tilde(3),
        TerminalKey::PageUp => tilde(5),
        TerminalKey::PageDown => tilde(6),
        TerminalKey::Function { number: n @ 1..=4 } => {
            let c = char::from(b'O' + n);
            if code == 1 { format!("\x1bO{c}") } else { format!("\x1b[1;{code}{c}") }
        }
        TerminalKey::Function { number: n @ 5..=12 } => {
            tilde([15, 17, 18, 19, 20, 21, 23, 24][usize::from(n - 5)])
        }
        TerminalKey::Function { .. } => String::new(),
    }
    .into_bytes()
}

fn encode_text(text: &str, m: KeyModifiers) -> Vec<u8> {
    let mut out = Vec::with_capacity(text.len());
    let mut buffer = [0; 4];
    // A keyboard commits its Enter as a line feed, sometimes as CR LF.
    for c in text.replace("\r\n", "\r").chars() {
        if m.alt {
            out.push(0x1b);
        }
        match c {
            '\n' => out.push(b'\r'),
            c if m.ctrl && control(c).is_some() => out.extend(control(c)),
            c => out.extend_from_slice(c.encode_utf8(&mut buffer).as_bytes()),
        }
    }
    out
}

fn control(c: char) -> Option<u8> {
    match c {
        'a'..='z' | 'A'..='Z' | '@' | '[' | '\\' | ']' | '^' | '_' => Some(c as u8 & 0x1f),
        ' ' | '2' => Some(0),
        '3' => Some(0x1b),
        '4' => Some(0x1c),
        '5' => Some(0x1d),
        '6' => Some(0x1e),
        '7' | '/' => Some(0x1f),
        '8' | '?' => Some(0x7f),
        _ => None,
    }
}

/// The desktop's `wrap_paste`: a pasted text can neither end the bracket
/// early nor smuggle one in.
fn encode_paste(text: &str, bracketed: bool) -> Vec<u8> {
    const START: &str = "\x1b[200~";
    const END: &str = "\x1b[201~";
    let mut text = text.replace("\r\n", "\r").replace('\n', "\r");
    if !bracketed {
        return text.into_bytes();
    }
    while text.contains(START) || text.contains(END) {
        text = text.replace(START, "").replace(END, "");
    }
    format!("{START}{text}{END}").into_bytes()
}

fn mouse_report(mode: TermMode, button: u8, col: u16, row: u16, press: bool) -> Vec<u8> {
    let (col, row) = (col + 1, row + 1);
    if mode.contains(TermMode::SGR_MOUSE) {
        let end = if press { 'M' } else { 'm' };
        return format!("\x1b[<{button};{col};{row}{end}").into_bytes();
    }
    // The first protocol has one byte per coordinate, offset by 32.
    let (Ok(x), Ok(y)) = (u8::try_from(col + 32), u8::try_from(row + 32)) else {
        return Vec::new();
    };
    vec![0x1b, b'[', b'M', 32 + if press { button } else { 3 }, x, y]
}

const fn rgb(hex: u32) -> Rgb {
    Rgb { r: (hex >> 16) as u8, g: (hex >> 8) as u8, b: hex as u8 }
}

/// Oryxis Dark, with its text in a neutral light grey: teal on black is
/// hard to read at a phone's size.
const FOREGROUND: Rgb = rgb(0xD5DBD8);
const BACKGROUND: Rgb = rgb(0x0E1211);
const CURSOR: Rgb = rgb(0x22C0B0);
const ANSI: [Rgb; 16] = [
    rgb(0x2E3330),
    rgb(0xF2666B),
    rgb(0x4DD18C),
    rgb(0xF2C74D),
    rgb(0x73A6F2),
    rgb(0xBF8CE6),
    rgb(0x33BFB3),
    rgb(0xCCD1CC),
    rgb(0x666B66),
    rgb(0xFF8C8C),
    rgb(0x66E6A6),
    rgb(0xFFE073),
    rgb(0x8CBFFF),
    rgb(0xD9ADFA),
    rgb(0x54D9C7),
    rgb(0xEDF0ED),
];

fn default_color(index: usize) -> Rgb {
    match index {
        0..=15 => ANSI[index],
        16..=231 => {
            let level = |v: usize| if v == 0 { 0 } else { (v * 40 + 55) as u8 };
            let i = index - 16;
            Rgb { r: level(i / 36), g: level(i / 6 % 6), b: level(i % 6) }
        }
        232..=255 => {
            let v = ((index - 232) * 10 + 8) as u8;
            Rgb { r: v, g: v, b: v }
        }
        i if i == NamedColor::Background as usize => BACKGROUND,
        i if i == NamedColor::Cursor as usize => CURSOR,
        i if (NamedColor::DimBlack as usize..=NamedColor::DimWhite as usize).contains(&i) => {
            blend(ANSI[i - NamedColor::DimBlack as usize], BACKGROUND)
        }
        _ => FOREGROUND,
    }
}

fn resolve(color: Color, set: &Colors, bold: bool) -> Rgb {
    let index = match color {
        Color::Spec(rgb) => return rgb,
        Color::Indexed(i) => usize::from(i),
        // Bold brightens the eight basic colours, as terminals always have.
        Color::Named(named) if bold => named.to_bright() as usize,
        Color::Named(named) => named as usize,
    };
    set[index].unwrap_or_else(|| default_color(index))
}

/// Two thirds of the way from `under` to `over`.
fn blend(over: Rgb, under: Rgb) -> Rgb {
    let mix = |a: u8, b: u8| ((u16::from(a) * 2 + u16::from(b)) / 3) as u8;
    Rgb { r: mix(over.r, under.r), g: mix(over.g, under.g), b: mix(over.b, under.b) }
}

fn argb(c: Rgb) -> u32 {
    u32::from_be_bytes([0xff, c.r, c.g, c.b])
}

#[cfg(test)]
mod tests {
    use super::*;

    const NONE: KeyModifiers = KeyModifiers { ctrl: false, alt: false, shift: false };
    const CTRL: KeyModifiers = KeyModifiers { ctrl: true, alt: false, shift: false };

    fn cell(frame: &ScreenFrame, col: usize, row: usize) -> (char, u32, u32, u32) {
        let at = (row * usize::from(frame.cols) + col) * CELL_BYTES;
        let word = |i: usize| u32::from_le_bytes(frame.cells[at + i..at + i + 4].try_into().unwrap());
        let code = word(0);
        (char::from_u32(code & 0x1f_ffff).unwrap(), code & !0x1f_ffff, word(4), word(8))
    }

    #[test]
    fn a_frame_carries_text_colours_and_the_cursor() {
        let mut t = Terminal::new(20, 4);
        t.feed("\x1b[1;31mred\x1b[0m 漢e\u{301}\r\n\x1b[7mx".as_bytes());
        let f = t.frame();
        assert_eq!(f.cells.len(), 20 * 4 * CELL_BYTES);
        assert_eq!(cell(&f, 0, 0), ('r', FLAG_BOLD, argb(ANSI[9]), argb(BACKGROUND)));
        let wide = cell(&f, 4, 0);
        assert_eq!((wide.0, wide.1), ('漢', FLAG_WIDE));
        assert_eq!(cell(&f, 5, 0).0, ' ');
        assert_eq!((f.combining[0].col, f.combining[0].marks.as_str()), (6, "\u{301}"));
        let inverse = cell(&f, 0, 1);
        assert_eq!((inverse.2, inverse.3), (argb(BACKGROUND), argb(FOREGROUND)));
        let cursor = f.cursor.unwrap();
        assert_eq!((cursor.row, cursor.col), (1, 1));
    }

    #[test]
    fn the_history_scrolls_and_typing_returns() {
        let mut t = Terminal::new(20, 4);
        for i in 0..10 {
            t.feed(format!("line{i}\r\n").as_bytes());
        }
        assert!(t.scroll(3, 0, 0).is_empty());
        let f = t.frame();
        assert_eq!((f.scrolled, f.history), (3, 7));
        assert!(f.cursor.is_none());
        assert_eq!(cell(&f, 4, 0).0, '4');
        t.text("x", NONE);
        assert_eq!(t.frame().scrolled, 0);
    }

    #[test]
    fn a_program_that_reads_the_mouse_gets_the_drag_and_the_tap() {
        let mut t = Terminal::new(20, 4);
        assert!(t.tap(0, 0).is_empty());
        t.feed(b"\x1b[?1049h");
        assert_eq!(t.scroll(2, 0, 0), b"\x1b[A\x1b[A");
        t.feed(b"\x1b[?1000h\x1b[?1006h");
        assert_eq!(t.scroll(-1, 4, 1), b"\x1b[<65;5;2M");
        assert_eq!(t.tap(4, 1), b"\x1b[<0;5;2M\x1b[<0;5;2m");
    }

    #[test]
    fn a_long_press_selects_a_word_and_a_drag_extends_it() {
        let mut t = Terminal::new(20, 4);
        t.feed(b"alpha beta gamma");
        t.select_word(7, 0);
        assert_eq!(t.selected_text().as_deref(), Some("beta"));
        t.extend_selection(12, 0);
        assert_eq!(t.selected_text().as_deref(), Some("beta gamma"));
        assert_eq!(cell(&t.frame(), 6, 0).1 & FLAG_SELECTED, FLAG_SELECTED);
        t.clear_selection();
        assert_eq!(t.selected_text(), None);
    }

    #[test]
    fn keys_follow_the_modes() {
        assert_eq!(encode_key(TerminalKey::Up, NONE, false), b"\x1b[A");
        assert_eq!(encode_key(TerminalKey::Up, NONE, true), b"\x1bOA");
        assert_eq!(encode_key(TerminalKey::Right, CTRL, true), b"\x1b[1;5C");
        assert_eq!(encode_key(TerminalKey::Function { number: 1 }, NONE, false), b"\x1bOP");
        assert_eq!(encode_key(TerminalKey::Function { number: 12 }, NONE, false), b"\x1b[24~");
        assert_eq!(encode_text("c", CTRL), [3]);
        assert_eq!(encode_text("ls\n", NONE), b"ls\r");
        assert_eq!(encode_text("b", KeyModifiers { alt: true, ..NONE }), b"\x1bb");
    }

    #[test]
    fn a_paste_cannot_end_its_own_bracket() {
        assert_eq!(encode_paste("a\nb", false), b"a\rb");
        assert_eq!(encode_paste("a\x1b[20\x1b[201~1~b", true), b"\x1b[200~ab\x1b[201~");
    }

    #[test]
    fn the_emulator_answers_queries_and_hands_over_a_copy() {
        let mut t = Terminal::new(20, 4);
        assert_eq!(t.feed(b"\x1b[6n").replies, b"\x1b[1;1R");
        assert_eq!(t.feed(b"\x1b]52;c;aGk=\x07").clipboard.as_deref(), Some("hi"));
        assert!(t.feed(b"\x1b]52;c;?\x07").replies.is_empty());
        t.feed(b"\x1b]0;htop\x07");
        assert_eq!(t.frame().title, "htop");
    }

    #[test]
    fn a_size_of_zero_is_survived() {
        let mut t = Terminal::new(0, 0);
        t.resize(0, 0);
        t.feed(b"hello");
        assert_eq!(t.frame().cols, MIN_COLS);
    }
}
