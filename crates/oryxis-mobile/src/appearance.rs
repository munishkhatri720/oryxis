//! How a shell looks: the desktop's themes, and the ones made on one.

use alacritty_terminal::vte::ansi::Rgb;
use oryxis_core::models::custom_terminal_theme::CustomTerminalTheme;
use oryxis_core::terminal_theme::TerminalTheme;
use oryxis_vault::VaultStore;

use crate::terminal::{argb, rgb, Palette};
use crate::{MobileError, MobileVault};

/// Colours as ARGB.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TerminalColors {
    pub name: String,
    pub foreground: u32,
    pub background: u32,
    pub cursor: u32,
    /// Black, red, green, yellow, blue, magenta, cyan, white, and the
    /// bright eight.
    pub ansi: Vec<u32>,
}

impl TerminalColors {
    fn new(name: &str, p: &Palette) -> Self {
        Self {
            name: name.to_owned(),
            foreground: argb(p.foreground),
            background: argb(p.background),
            cursor: argb(p.cursor),
            ansi: p.ansi.map(argb).to_vec(),
        }
    }
}

impl From<TerminalColors> for Palette {
    fn from(colors: TerminalColors) -> Self {
        let mut palette = Palette {
            foreground: rgb(colors.foreground),
            background: rgb(colors.background),
            cursor: rgb(colors.cursor),
            ..Default::default()
        };
        for (slot, color) in palette.ansi.iter_mut().zip(colors.ansi) {
            *slot = rgb(color);
        }
        palette
    }
}

/// `None` for one with a colour that cannot be read.
fn custom(theme: &CustomTerminalTheme) -> Option<Palette> {
    let read = |text: &String| -> Option<Rgb> { crate::options::hex(text).map(rgb) };
    let mut ansi = Palette::default().ansi;
    for (slot, text) in ansi.iter_mut().zip(&theme.ansi) {
        *slot = read(text)?;
    }
    Some(Palette {
        foreground: read(&theme.foreground)?,
        background: read(&theme.background)?,
        cursor: read(&theme.cursor)?,
        ansi,
    })
}

/// The theme of that name. As on the desktop, the user's own comes first.
pub(crate) fn find(vault: &VaultStore, name: &str) -> Result<Option<Palette>, MobileError> {
    let own = vault.list_custom_terminal_themes()?;
    Ok(own.iter().find(|t| t.name == name).and_then(custom).or_else(|| {
        TerminalTheme::ALL.iter().find(|t| t.name() == name).map(|t| t.colors().into())
    }))
}

/// The look of a shell when nothing else is chosen.
#[uniffi::export]
pub fn standard_terminal_colors() -> TerminalColors {
    TerminalColors::new("", &Palette::default())
}

#[uniffi::export]
impl MobileVault {
    /// The user's own themes, then the built-in ones: the dark, then the
    /// light, each by name.
    pub fn terminal_themes(&self) -> Result<Vec<TerminalColors>, MobileError> {
        let own = self.unlocked()?.list_custom_terminal_themes()?;
        let mut themes: Vec<TerminalColors> =
            own.iter().filter_map(|t| Some(TerminalColors::new(&t.name, &custom(t)?))).collect();
        for theme in TerminalTheme::ALL {
            if !themes.iter().any(|t| t.name == theme.name()) {
                themes.push(TerminalColors::new(theme.name(), &theme.colors().into()));
            }
        }
        Ok(themes)
    }
}
