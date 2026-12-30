use iced::Color;
use alacritty_terminal::vte::ansi::{self, NamedColor};

pub use oryxis_core::terminal_theme::TerminalTheme;
use oryxis_core::terminal_theme::{Rgb, ThemeColors};

/// The built-in themes as this crate draws them.
pub trait ThemePalette {
    fn palette(&self) -> TerminalPalette;

    /// The built-in's measured traits (`TerminalPalette::traits`).
    fn traits(&self) -> Vec<ThemeTrait> {
        self.palette().traits()
    }
}

impl ThemePalette for TerminalTheme {
    fn palette(&self) -> TerminalPalette {
        self.colors().into()
    }
}

impl From<ThemeColors> for TerminalPalette {
    fn from(colors: ThemeColors) -> Self {
        let iced = |c: Rgb| Color::from_rgb(c.r, c.g, c.b);
        Self {
            foreground: iced(colors.foreground),
            background: iced(colors.background),
            cursor: iced(colors.cursor),
            ansi: colors.ansi.map(iced),
        }
    }
}

/// Terminal color palette.
#[derive(Debug, Clone)]
pub struct TerminalPalette {
    pub foreground: Color,
    pub background: Color,
    pub cursor: Color,
    pub ansi: [Color; 16],
}

/// Light or dark, decided by the background's luminance. The one
/// property every picker offers as a quick filter, kept apart from the
/// other traits because it is the one a user asks for by name ("is
/// there a light theme?", issue #230).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ThemeTone {
    Dark,
    Light,
}

/// A MEASURED property of a palette, never a hand-written tag: a theme
/// is dark because its background is dark, warm because its base
/// colours lean red, vivid because its accents are saturated. Measured
/// so that a custom or imported palette gets exactly the same answers
/// as a built-in one, and so a built-in whose port drifts fails a test
/// rather than keeping a label it no longer earns. The thresholds in
/// `palette_traits` were chosen against the shipped palettes (the
/// tests pin the well-known cases); re-measure before moving one.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ThemeTrait {
    Dark,
    Light,
    /// Foreground over background at 12:1 or better.
    HighContrast,
    /// Foreground over background under 6:1 (the readability floor
    /// every built-in passes is 4:1, so "low" still means readable).
    LowContrast,
    /// Base colours (background and foreground) lean red / yellow.
    Warm,
    /// Base colours lean blue.
    Cool,
    /// Accent swatches average 72% saturation or more.
    Vivid,
    /// Accent swatches average 45% saturation or less.
    Muted,
}

impl ThemeTrait {
    /// English keyword, the identifier a filter matches on in ANY UI
    /// language next to the localized label; also what a custom theme
    /// exporter may print. Lower-case, stable.
    pub fn keyword(self) -> &'static str {
        match self {
            Self::Dark => "dark",
            Self::Light => "light",
            Self::HighContrast => "high contrast",
            Self::LowContrast => "low contrast",
            Self::Warm => "warm",
            Self::Cool => "cool",
            Self::Vivid => "vivid",
            Self::Muted => "muted",
        }
    }

    /// The tone this trait is, when it is one.
    pub fn tone(self) -> Option<ThemeTone> {
        match self {
            Self::Dark => Some(ThemeTone::Dark),
            Self::Light => Some(ThemeTone::Light),
            _ => None,
        }
    }
}

/// WCAG 2.x relative luminance for an sRGB colour in `[0, 1]`. The one
/// copy in this crate: the smart-contrast fallback in the renderer, the
/// theme traits and the picker-order test all read it, so they cannot
/// disagree about what "dark" is.
pub fn relative_luminance(c: Color) -> f32 {
    fn channel(v: f32) -> f32 {
        if v <= 0.03928 {
            v / 12.92
        } else {
            ((v + 0.055) / 1.055).powf(2.4)
        }
    }
    0.2126 * channel(c.r) + 0.7152 * channel(c.g) + 0.0722 * channel(c.b)
}

/// WCAG contrast ratio between two opaque colours: 1.0 = identical,
/// 21.0 = white-on-black.
pub fn contrast_ratio(a: Color, b: Color) -> f32 {
    let la = relative_luminance(a);
    let lb = relative_luminance(b);
    let (lighter, darker) = if la >= lb { (la, lb) } else { (lb, la) };
    (lighter + 0.05) / (darker + 0.05)
}

/// Light or dark for a background colour: the 0.5 luminance split the
/// picker order has always been measured with.
pub fn tone_of(background: Color) -> ThemeTone {
    if relative_luminance(background) >= 0.5 {
        ThemeTone::Light
    } else {
        ThemeTone::Dark
    }
}

/// HSV saturation in `[0, 1]`: how far a colour sits from grey.
fn saturation(c: Color) -> f32 {
    let max = c.r.max(c.g).max(c.b);
    let min = c.r.min(c.g).min(c.b);
    if max <= f32::EPSILON { 0.0 } else { (max - min) / max }
}

/// Traits of a palette described by its background, its foreground and
/// its accent swatches (the six ANSI colours of a terminal palette; the
/// accent and the three semantic colours of a chrome theme). One
/// function for both kinds of theme, so "warm" means the same thing
/// in both galleries.
pub fn palette_traits(background: Color, foreground: Color, swatches: &[Color]) -> Vec<ThemeTrait> {
    let mut traits = Vec::with_capacity(5);
    traits.push(match tone_of(background) {
        ThemeTone::Dark => ThemeTrait::Dark,
        ThemeTone::Light => ThemeTrait::Light,
    });
    let contrast = contrast_ratio(foreground, background);
    if contrast >= 12.0 {
        traits.push(ThemeTrait::HighContrast);
    } else if contrast < 6.0 {
        traits.push(ThemeTrait::LowContrast);
    }
    // Temperature: how far the base pair leans from grey toward red
    // (positive) or blue (negative). A neutral base stays untagged.
    let lean = |c: Color| c.r - c.b;
    let temperature = (lean(background) + lean(foreground)) / 2.0;
    if temperature >= 0.04 {
        traits.push(ThemeTrait::Warm);
    } else if temperature <= -0.04 {
        traits.push(ThemeTrait::Cool);
    }
    if !swatches.is_empty() {
        let mean_saturation =
            swatches.iter().map(|c| saturation(*c)).sum::<f32>() / swatches.len() as f32;
        if mean_saturation >= 0.72 {
            traits.push(ThemeTrait::Vivid);
        } else if mean_saturation <= 0.45 {
            traits.push(ThemeTrait::Muted);
        }
    }
    traits
}

impl TerminalPalette {
    /// The palette's measured traits; see `ThemeTrait`.
    pub fn traits(&self) -> Vec<ThemeTrait> {
        let swatches: Vec<Color> = [1usize, 2, 3, 4, 5, 6].iter().map(|&i| self.ansi[i]).collect();
        palette_traits(self.background, self.foreground, &swatches)
    }

    /// Light or dark, by the background.
    pub fn tone(&self) -> ThemeTone {
        tone_of(self.background)
    }
}

impl Default for TerminalPalette {
    fn default() -> Self {
        TerminalTheme::OryxisDark.palette()
    }
}

impl TerminalPalette {
    /// Resolve an alacritty Color to an iced Color.
    pub fn resolve(
        &self,
        color: &ansi::Color,
        term_colors: &alacritty_terminal::term::color::Colors,
    ) -> Color {
        match color {
            ansi::Color::Named(named) => self.resolve_named(*named, term_colors),
            ansi::Color::Spec(rgb) => Color::from_rgb8(rgb.r, rgb.g, rgb.b),
            ansi::Color::Indexed(idx) => {
                if let Some(rgb) = term_colors[*idx as usize] {
                    Color::from_rgb8(rgb.r, rgb.g, rgb.b)
                } else if (*idx as usize) < 16 {
                    self.ansi[*idx as usize]
                } else {
                    self.color_from_256(*idx)
                }
            }
        }
    }

    fn resolve_named(
        &self,
        named: NamedColor,
        term_colors: &alacritty_terminal::term::color::Colors,
    ) -> Color {
        let idx = named as usize;
        if let Some(rgb) = term_colors[idx] {
            return Color::from_rgb8(rgb.r, rgb.g, rgb.b);
        }

        match named {
            NamedColor::Black => self.ansi[0],
            NamedColor::Red => self.ansi[1],
            NamedColor::Green => self.ansi[2],
            NamedColor::Yellow => self.ansi[3],
            NamedColor::Blue => self.ansi[4],
            NamedColor::Magenta => self.ansi[5],
            NamedColor::Cyan => self.ansi[6],
            NamedColor::White => self.ansi[7],
            NamedColor::BrightBlack => self.ansi[8],
            NamedColor::BrightRed => self.ansi[9],
            NamedColor::BrightGreen => self.ansi[10],
            NamedColor::BrightYellow => self.ansi[11],
            NamedColor::BrightBlue => self.ansi[12],
            NamedColor::BrightMagenta => self.ansi[13],
            NamedColor::BrightCyan => self.ansi[14],
            NamedColor::BrightWhite => self.ansi[15],
            NamedColor::Foreground | NamedColor::BrightForeground => self.foreground,
            NamedColor::Background => self.background,
            NamedColor::Cursor => self.cursor,
            NamedColor::DimBlack => dim(self.ansi[0]),
            NamedColor::DimRed => dim(self.ansi[1]),
            NamedColor::DimGreen => dim(self.ansi[2]),
            NamedColor::DimYellow => dim(self.ansi[3]),
            NamedColor::DimBlue => dim(self.ansi[4]),
            NamedColor::DimMagenta => dim(self.ansi[5]),
            NamedColor::DimCyan => dim(self.ansi[6]),
            NamedColor::DimWhite => dim(self.ansi[7]),
            _ => self.foreground,
        }
    }

    fn color_from_256(&self, idx: u8) -> Color {
        if idx < 16 {
            return self.ansi[idx as usize];
        }
        if idx >= 232 {
            let value = ((idx - 232) as f32 * 10.0 + 8.0) / 255.0;
            return Color::from_rgb(value, value, value);
        }
        let idx = idx - 16;
        let r = (idx / 36) % 6;
        let g = (idx / 6) % 6;
        let b = idx % 6;
        let to_f = |v: u8| if v == 0 { 0.0 } else { (v as f32 * 40.0 + 55.0) / 255.0 };
        Color::from_rgb(to_f(r), to_f(g), to_f(b))
    }
}

fn dim(color: Color) -> Color {
    Color::from_rgba(color.r * 0.66, color.g * 0.66, color.b * 0.66, color.a)
}


#[cfg(test)]
mod tests {
    use super::*;

    /// WCAG relative luminance, and the contrast ratio built on it.
    /// Local to the tests: the app has its own copy for UI colours
    /// (`oryxis-app/src/theme.rs`), and this crate has no other use for
    /// it, so a second five-line helper beats a new dependency edge.
    fn luminance(c: Color) -> f32 {
        let channel = |v: f32| {
            if v <= 0.03928 {
                v / 12.92
            } else {
                ((v + 0.055) / 1.055).powf(2.4)
            }
        };
        0.2126 * channel(c.r) + 0.7152 * channel(c.g) + 0.0722 * channel(c.b)
    }

    fn contrast(a: Color, b: Color) -> f32 {
        let (x, y) = (luminance(a), luminance(b));
        (x.max(y) + 0.05) / (x.min(y) + 0.05)
    }

    /// Plain text has to be readable in every palette we ship.
    ///
    /// SECOND CONSUMER: `scripts/gen_theme_index.py` measures community
    /// submissions against this same 4.0 (and the 2.0 below), except
    /// that it LABELS rather than refuses. The numbers are duplicated
    /// across a language boundary; moving one means moving the other.
    ///
    /// The bar is 4.0, just under WCAG AA (4.5), on purpose: canonical
    /// Solarized Light lands at 4.13 and is shipped faithfully rather
    /// than "corrected", so a 4.5 bar would either fail a palette we
    /// deliberately keep authentic or push us into editing someone
    /// else's design. What this catches is the real failure mode, a new
    /// palette whose text is genuinely hard to read (or whose foreground
    /// and background got typed the wrong way round).
    #[test]
    fn text_is_readable_in_every_builtin_palette() {
        for theme in TerminalTheme::ALL {
            let p = theme.palette();
            let ratio = contrast(p.foreground, p.background);
            assert!(
                ratio >= 4.0,
                "{}: foreground on background is only {ratio:.2}:1",
                theme.name()
            );
        }
    }

    /// The cursor is a filled block, so it needs far less contrast than
    /// text to be spotted, but it cannot vanish into the background.
    /// Night Owl Light sits lowest at 2.33:1, which reads fine as a
    /// block; the bar sits below it so upstream palettes stay faithful
    /// and an actually invisible cursor still fails.
    #[test]
    fn the_cursor_is_visible_in_every_builtin_palette() {
        for theme in TerminalTheme::ALL {
            let p = theme.palette();
            let ratio = contrast(p.cursor, p.background);
            assert!(
                ratio >= 2.0,
                "{}: cursor on background is only {ratio:.2}:1",
                theme.name()
            );
        }
    }

    /// Note deliberately NOT tested: contrast of the 16 ANSI slots
    /// against the background. Slot 0 is meant to be near-black on a
    /// dark theme and slot 15 near-white on a light one, so most
    /// palettes measure ~1:1 there by design. Asserting on those would
    /// fail every faithful port in the set.
    ///
    /// Names are the real coupling: settings persist the theme as a
    /// STRING (`terminal_theme`, the per-host override, the `.cast`
    /// exporter), and `terminal_palette_for_name` resolves it by
    /// scanning this list, so two entries sharing a name would make the
    /// user's saved choice ambiguous.
    #[test]
    fn builtin_names_are_unique_and_non_empty() {
        let mut seen: Vec<&str> = Vec::new();
        for theme in TerminalTheme::ALL {
            let name = theme.name();
            assert!(!name.trim().is_empty(), "{theme:?} has a blank name");
            assert!(
                !seen.contains(&name),
                "two built-in themes are both called {name:?}"
            );
            seen.push(name);
        }
    }

    /// `ALL` is the picker order: the dark group, then the light group,
    /// alphabetical by display name within each. Group membership is
    /// MEASURED (background luminance), not hand-tagged, so a new theme
    /// slotted into the wrong half (or dropped at the end of the list,
    /// the natural mistake) fails here with its name.
    #[test]
    fn list_order_is_dark_then_light_alphabetical() {
        let is_light = |t: &TerminalTheme| t.palette().tone() == ThemeTone::Light;
        let mut seen_light = false;
        let mut prev: Option<(bool, String)> = None;
        for theme in TerminalTheme::ALL {
            let light = is_light(theme);
            assert!(
                !(seen_light && !light),
                "{}: dark theme listed after the light group started",
                theme.name()
            );
            seen_light |= light;
            let key = theme.name().to_lowercase();
            if let Some((prev_light, prev_key)) = &prev
                && *prev_light == light
            {
                assert!(
                    *prev_key < key,
                    "{}: out of alphabetical order within its group",
                    theme.name()
                );
            }
            prev = Some((light, key));
        }
    }

    /// Night Owl's dark and light halves are read from DIFFERENT keys of
    /// the upstream theme files (the light one declares
    /// `terminal.background` / `terminal.foreground`, the dark one only
    /// `editor.*`), which is the kind of asymmetry someone tidies up by
    /// mistake. Pin both against the published values.
    #[test]
    fn night_owl_matches_the_published_palette() {
        let dark = TerminalTheme::NightOwl.palette();
        assert_eq!(dark.background, Color::from_rgb8(1, 22, 39), "editor.background #011627");
        assert_eq!(dark.foreground, Color::from_rgb8(214, 222, 235), "editor.foreground #d6deeb");
        assert_eq!(dark.ansi[5], Color::from_rgb8(199, 146, 234), "ansiMagenta #C792EA");
        assert_eq!(dark.ansi[14], Color::from_rgb8(127, 219, 202), "ansiBrightCyan #7fdbca");

        let light = TerminalTheme::NightOwlLight.palette();
        assert_eq!(light.background, Color::from_rgb8(246, 246, 246), "terminal.background #F6F6F6");
        assert_eq!(light.foreground, Color::from_rgb8(64, 63, 83), "terminal.foreground #403f53");
        // Upstream really does repeat these two in the bright slots.
        assert_eq!(light.ansi[0], light.ansi[8], "ansiBrightBlack repeats ansiBlack upstream");
        assert_eq!(light.ansi[4], light.ansi[12], "ansiBrightBlue repeats ansiBlue upstream");
    }

    /// Every built-in carries exactly one tone trait, and it is the tone
    /// the picker order is measured with.
    #[test]
    fn every_builtin_has_exactly_one_tone_trait() {
        for theme in TerminalTheme::ALL {
            let traits = theme.traits();
            let tones: Vec<ThemeTone> = traits.iter().filter_map(|t| t.tone()).collect();
            assert_eq!(tones, vec![theme.palette().tone()], "{}", theme.name());
        }
    }

    /// The traits are measured, so the well-known cases are the check on
    /// the thresholds: a port that drifts, or a threshold moved without
    /// re-measuring, fails here with the theme's name.
    #[test]
    fn well_known_palettes_measure_as_expected() {
        let has = |theme: TerminalTheme, t: ThemeTrait| {
            assert!(theme.traits().contains(&t), "{} should be {:?}: {:?}", theme.name(), t, theme.traits());
        };
        let lacks = |theme: TerminalTheme, t: ThemeTrait| {
            assert!(!theme.traits().contains(&t), "{} should not be {:?}: {:?}", theme.name(), t, theme.traits());
        };
        has(TerminalTheme::GruvboxDark, ThemeTrait::Warm);
        has(TerminalTheme::GruvboxLight, ThemeTrait::Warm);
        has(TerminalTheme::Nord, ThemeTrait::Cool);
        has(TerminalTheme::Nord, ThemeTrait::Muted);
        has(TerminalTheme::TokyoNight, ThemeTrait::Cool);
        has(TerminalTheme::SolarizedDark, ThemeTrait::LowContrast);
        has(TerminalTheme::SolarizedDark, ThemeTrait::Vivid);
        has(TerminalTheme::GithubLight, ThemeTrait::HighContrast);
        has(TerminalTheme::PaperLight, ThemeTrait::HighContrast);
        has(TerminalTheme::HackerGreen, ThemeTrait::Vivid);
        has(TerminalTheme::Zenburn, ThemeTrait::Muted);
        // A neutral base is neither warm nor cool.
        lacks(TerminalTheme::PaperLight, ThemeTrait::Warm);
        lacks(TerminalTheme::PaperLight, ThemeTrait::Cool);
        lacks(TerminalTheme::HackerGreen, ThemeTrait::Warm);
        lacks(TerminalTheme::HackerGreen, ThemeTrait::Cool);
    }

    /// Keywords are what a filter matches in any language: lower-case
    /// ASCII, unique, and never empty.
    #[test]
    fn trait_keywords_are_lowercase_and_unique() {
        let all = [
            ThemeTrait::Dark,
            ThemeTrait::Light,
            ThemeTrait::HighContrast,
            ThemeTrait::LowContrast,
            ThemeTrait::Warm,
            ThemeTrait::Cool,
            ThemeTrait::Vivid,
            ThemeTrait::Muted,
        ];
        let mut seen = std::collections::HashSet::new();
        for t in all {
            let k = t.keyword();
            assert!(!k.is_empty());
            assert!(k.chars().all(|c| c.is_ascii_lowercase() || c == ' '), "{k}");
            assert!(seen.insert(k), "duplicate keyword {k}");
        }
    }
}
