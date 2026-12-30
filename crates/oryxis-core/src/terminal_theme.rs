//! The built-in terminal colour themes, for every client that draws a
//! terminal: the desktop turns them into iced colours (`oryxis-terminal`),
//! a phone into its own.

/// An opaque sRGB colour, each part from 0 to 1.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Rgb {
    pub r: f32,
    pub g: f32,
    pub b: f32,
}

impl Rgb {
    const fn from_rgb(r: f32, g: f32, b: f32) -> Self {
        Self { r, g, b }
    }

    fn from_rgb8(r: u8, g: u8, b: u8) -> Self {
        Self { r: f32::from(r) / 255.0, g: f32::from(g) / 255.0, b: f32::from(b) / 255.0 }
    }
}

/// The colours of one theme.
#[derive(Debug, Clone, PartialEq)]
pub struct ThemeColors {
    pub foreground: Rgb,
    pub background: Rgb,
    pub cursor: Rgb,
    pub ansi: [Rgb; 16],
}

/// Terminal color theme name.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TerminalTheme {
    OryxisDark,
    OryxisLight,
    Termius,
    Darcula,
    IslandsDark,
    Dracula,
    Monokai,
    HackerGreen,
    OneDark,
    GruvboxDark,
    Nord,
    NordLight,
    SolarizedDark,
    SolarizedLight,
    NightOwl,
    NightOwlLight,
    PaperLight,
    AyuDark,
    AyuLight,
    CatppuccinLatte,
    CatppuccinMocha,
    EverforestDark,
    GithubDark,
    GithubLight,
    GruvboxLight,
    Horizon,
    Kanagawa,
    OneLight,
    RosePine,
    TokyoNight,
    Zenburn,
}

impl TerminalTheme {
    /// Picker order: the dark group first, then the light group,
    /// alphabetical by display name within each (the h3 curation
    /// decision; `list_order_is_dark_then_light_alphabetical` enforces
    /// it). Nothing else may depend on this order: themes persist by
    /// NAME everywhere.
    pub const ALL: &[TerminalTheme] = &[
        // Dark
        Self::AyuDark,
        Self::CatppuccinMocha,
        Self::Darcula,
        Self::Dracula,
        Self::EverforestDark,
        Self::GithubDark,
        Self::GruvboxDark,
        Self::HackerGreen,
        Self::Horizon,
        Self::IslandsDark,
        Self::Kanagawa,
        Self::Monokai,
        Self::NightOwl,
        Self::Nord,
        Self::OneDark,
        Self::OryxisDark,
        Self::RosePine,
        Self::SolarizedDark,
        Self::Termius,
        Self::TokyoNight,
        Self::Zenburn,
        // Light
        Self::AyuLight,
        Self::CatppuccinLatte,
        Self::GithubLight,
        Self::GruvboxLight,
        Self::NightOwlLight,
        Self::NordLight,
        Self::OneLight,
        Self::OryxisLight,
        Self::PaperLight,
        Self::SolarizedLight,
    ];

    pub fn name(&self) -> &'static str {
        match self {
            Self::OryxisDark => "Oryxis Dark",
            Self::OryxisLight => "Oryxis Light",
            Self::Termius => "Termius",
            Self::Darcula => "Darcula",
            Self::IslandsDark => "Islands Dark",
            Self::Dracula => "Dracula",
            Self::Monokai => "Monokai",
            Self::HackerGreen => "Hacker Green",
            Self::OneDark => "One Dark",
            Self::GruvboxDark => "Gruvbox Dark",
            Self::Nord => "Nord",
            Self::NordLight => "Nord Light",
            Self::SolarizedDark => "Solarized Dark",
            Self::SolarizedLight => "Solarized Light",
            Self::NightOwl => "Night Owl",
            Self::NightOwlLight => "Night Owl Light",
            Self::PaperLight => "Paper Light",
            Self::AyuDark => "Ayu Dark",
            Self::AyuLight => "Ayu Light",
            Self::CatppuccinLatte => "Catppuccin Latte",
            Self::CatppuccinMocha => "Catppuccin Mocha",
            Self::EverforestDark => "Everforest Dark",
            Self::GithubDark => "GitHub Dark",
            Self::GithubLight => "GitHub Light",
            Self::GruvboxLight => "Gruvbox Light",
            Self::Horizon => "Horizon",
            Self::Kanagawa => "Kanagawa",
            Self::OneLight => "One Light",
            Self::RosePine => "Rosé Pine",
            Self::TokyoNight => "Tokyo Night",
            Self::Zenburn => "Zenburn",
        }
    }

    pub fn colors(&self) -> ThemeColors {
        match self {
            Self::OryxisDark => ThemeColors::oryxis_dark(),
            Self::OryxisLight => ThemeColors::oryxis_light(),
            Self::Termius => ThemeColors::termius(),
            Self::Darcula => ThemeColors::darcula(),
            Self::IslandsDark => ThemeColors::islands_dark(),
            Self::Dracula => ThemeColors::dracula(),
            Self::Monokai => ThemeColors::monokai(),
            Self::HackerGreen => ThemeColors::hacker_green(),
            Self::OneDark => ThemeColors::one_dark(),
            Self::GruvboxDark => ThemeColors::gruvbox_dark(),
            Self::Nord => ThemeColors::nord(),
            Self::NordLight => ThemeColors::nord_light(),
            Self::SolarizedDark => ThemeColors::solarized_dark(),
            Self::SolarizedLight => ThemeColors::solarized_light(),
            Self::NightOwl => ThemeColors::night_owl(),
            Self::NightOwlLight => ThemeColors::night_owl_light(),
            Self::PaperLight => ThemeColors::paper_light(),
            Self::AyuDark => ThemeColors::ayu_dark(),
            Self::AyuLight => ThemeColors::ayu_light(),
            Self::CatppuccinLatte => ThemeColors::catppuccin_latte(),
            Self::CatppuccinMocha => ThemeColors::catppuccin_mocha(),
            Self::EverforestDark => ThemeColors::everforest_dark(),
            Self::GithubDark => ThemeColors::github_dark(),
            Self::GithubLight => ThemeColors::github_light(),
            Self::GruvboxLight => ThemeColors::gruvbox_light(),
            Self::Horizon => ThemeColors::horizon(),
            Self::Kanagawa => ThemeColors::kanagawa(),
            Self::OneLight => ThemeColors::one_light(),
            Self::RosePine => ThemeColors::rose_pine(),
            Self::TokyoNight => ThemeColors::tokyo_night(),
            Self::Zenburn => ThemeColors::zenburn(),
        }
    }
}

impl ThemeColors {
    /// Oryxis Dark, like Termius Dark: white text, teal cursor/accent, vivid ANSI colors
    fn oryxis_dark() -> Self {
        Self {
            foreground: Rgb::from_rgb(0.133, 0.60, 0.569), // teal (like Termius Dark green)
            background: Rgb::from_rgb(0.055, 0.071, 0.067),
            cursor: Rgb::from_rgb(0.133, 0.60, 0.569),     // teal cursor
            ansi: [
                Rgb::from_rgb(0.18, 0.20, 0.19),    // 0 Black
                Rgb::from_rgb(0.95, 0.40, 0.42),    // 1 Red (vivid)
                Rgb::from_rgb(0.30, 0.82, 0.55),    // 2 Green (vivid)
                Rgb::from_rgb(0.95, 0.78, 0.30),    // 3 Yellow (vivid)
                Rgb::from_rgb(0.45, 0.65, 0.95),    // 4 Blue (vivid)
                Rgb::from_rgb(0.75, 0.55, 0.90),    // 5 Magenta
                Rgb::from_rgb(0.20, 0.75, 0.70),    // 6 Cyan (teal)
                Rgb::from_rgb(0.80, 0.82, 0.80),    // 7 White
                Rgb::from_rgb(0.40, 0.42, 0.40),    // 8 Bright Black
                Rgb::from_rgb(1.0, 0.55, 0.55),     // 9 Bright Red
                Rgb::from_rgb(0.40, 0.90, 0.65),    // 10 Bright Green
                Rgb::from_rgb(1.0, 0.88, 0.45),     // 11 Bright Yellow
                Rgb::from_rgb(0.55, 0.75, 1.0),     // 12 Bright Blue
                Rgb::from_rgb(0.85, 0.68, 0.98),    // 13 Bright Magenta
                Rgb::from_rgb(0.33, 0.85, 0.78),    // 14 Bright Cyan
                Rgb::from_rgb(0.93, 0.94, 0.93),    // 15 Bright White
            ],
        }
    }

    /// Hacker Green, classic green-on-black
    fn hacker_green() -> Self {
        Self {
            foreground: Rgb::from_rgb(0.0, 0.87, 0.0),
            background: Rgb::from_rgb(0.0, 0.04, 0.0),
            cursor: Rgb::from_rgb(0.0, 1.0, 0.0),
            ansi: [
                Rgb::from_rgb(0.0, 0.0, 0.0),       // Black
                Rgb::from_rgb(0.80, 0.0, 0.0),       // Red
                Rgb::from_rgb(0.0, 0.80, 0.0),       // Green
                Rgb::from_rgb(0.80, 0.80, 0.0),      // Yellow
                Rgb::from_rgb(0.0, 0.50, 0.0),       // Blue → dark green
                Rgb::from_rgb(0.50, 0.0, 0.50),      // Magenta
                Rgb::from_rgb(0.0, 0.80, 0.50),      // Cyan
                Rgb::from_rgb(0.75, 0.75, 0.75),     // White
                Rgb::from_rgb(0.30, 0.30, 0.30),     // Bright Black
                Rgb::from_rgb(1.0, 0.0, 0.0),        // Bright Red
                Rgb::from_rgb(0.0, 1.0, 0.0),        // Bright Green
                Rgb::from_rgb(1.0, 1.0, 0.0),        // Bright Yellow
                Rgb::from_rgb(0.0, 0.70, 0.0),       // Bright Blue → green
                Rgb::from_rgb(0.70, 0.0, 0.70),      // Bright Magenta
                Rgb::from_rgb(0.0, 1.0, 0.70),       // Bright Cyan
                Rgb::from_rgb(1.0, 1.0, 1.0),        // Bright White
            ],
        }
    }

    /// Dracula
    fn dracula() -> Self {
        Self {
            foreground: Rgb::from_rgb8(248, 248, 242),
            background: Rgb::from_rgb8(40, 42, 54),
            cursor: Rgb::from_rgb8(248, 248, 242),
            ansi: [
                Rgb::from_rgb8(33, 34, 44),     // Black
                Rgb::from_rgb8(255, 85, 85),    // Red
                Rgb::from_rgb8(80, 250, 123),   // Green
                Rgb::from_rgb8(241, 250, 140),  // Yellow
                Rgb::from_rgb8(189, 147, 249),  // Blue (purple)
                Rgb::from_rgb8(255, 121, 198),  // Magenta (pink)
                Rgb::from_rgb8(139, 233, 253),  // Cyan
                Rgb::from_rgb8(248, 248, 242),  // White
                Rgb::from_rgb8(98, 114, 164),   // Bright Black
                Rgb::from_rgb8(255, 110, 110),  // Bright Red
                Rgb::from_rgb8(105, 255, 148),  // Bright Green
                Rgb::from_rgb8(255, 255, 165),  // Bright Yellow
                Rgb::from_rgb8(210, 170, 255),  // Bright Blue
                Rgb::from_rgb8(255, 146, 213),  // Bright Magenta
                Rgb::from_rgb8(164, 255, 255),  // Bright Cyan
                Rgb::from_rgb8(255, 255, 255),  // Bright White
            ],
        }
    }

    /// One Dark, the Atom editor classic (canonical terminal port from
    /// iTerm2-Color-Schemes; bright slots repeat the base hues, as
    /// upstream does).
    fn one_dark() -> Self {
        Self {
            foreground: Rgb::from_rgb8(171, 178, 191),  // #abb2bf
            background: Rgb::from_rgb8(40, 44, 52),     // #282c34
            cursor: Rgb::from_rgb8(82, 139, 255),       // #528bff
            ansi: [
                Rgb::from_rgb8(30, 33, 39),     // Black
                Rgb::from_rgb8(224, 108, 117),  // Red
                Rgb::from_rgb8(152, 195, 121),  // Green
                Rgb::from_rgb8(209, 154, 102),  // Yellow (orange)
                Rgb::from_rgb8(97, 175, 239),   // Blue
                Rgb::from_rgb8(198, 120, 221),  // Magenta
                Rgb::from_rgb8(86, 182, 194),   // Cyan
                Rgb::from_rgb8(171, 178, 191),  // White
                Rgb::from_rgb8(92, 99, 112),    // Bright Black
                Rgb::from_rgb8(224, 108, 117),  // Bright Red
                Rgb::from_rgb8(152, 195, 121),  // Bright Green
                Rgb::from_rgb8(229, 192, 123),  // Bright Yellow
                Rgb::from_rgb8(97, 175, 239),   // Bright Blue
                Rgb::from_rgb8(198, 120, 221),  // Bright Magenta
                Rgb::from_rgb8(86, 182, 194),   // Bright Cyan
                Rgb::from_rgb8(255, 255, 255),  // Bright White
            ],
        }
    }

    /// Gruvbox Dark, Pavel Pertsev's retro-warm classic (canonical
    /// medium-contrast palette).
    fn gruvbox_dark() -> Self {
        Self {
            foreground: Rgb::from_rgb8(235, 219, 178),  // #ebdbb2
            background: Rgb::from_rgb8(40, 40, 40),     // #282828
            cursor: Rgb::from_rgb8(235, 219, 178),
            ansi: [
                Rgb::from_rgb8(40, 40, 40),     // Black
                Rgb::from_rgb8(204, 36, 29),    // Red
                Rgb::from_rgb8(152, 151, 26),   // Green
                Rgb::from_rgb8(215, 153, 33),   // Yellow
                Rgb::from_rgb8(69, 133, 136),   // Blue
                Rgb::from_rgb8(177, 98, 134),   // Magenta
                Rgb::from_rgb8(104, 157, 106),  // Cyan
                Rgb::from_rgb8(168, 153, 132),  // White
                Rgb::from_rgb8(146, 131, 116),  // Bright Black
                Rgb::from_rgb8(251, 73, 52),    // Bright Red
                Rgb::from_rgb8(184, 187, 38),   // Bright Green
                Rgb::from_rgb8(250, 189, 47),   // Bright Yellow
                Rgb::from_rgb8(131, 165, 152),  // Bright Blue
                Rgb::from_rgb8(211, 134, 155),  // Bright Magenta
                Rgb::from_rgb8(142, 192, 124),  // Bright Cyan
                Rgb::from_rgb8(235, 219, 178),  // Bright White
            ],
        }
    }

    /// Solarized Dark
    fn solarized_dark() -> Self {
        Self {
            foreground: Rgb::from_rgb8(131, 148, 150),
            background: Rgb::from_rgb8(0, 43, 54),
            cursor: Rgb::from_rgb8(131, 148, 150),
            ansi: [
                Rgb::from_rgb8(7, 54, 66),      // Black
                Rgb::from_rgb8(220, 50, 47),    // Red
                Rgb::from_rgb8(133, 153, 0),    // Green
                Rgb::from_rgb8(181, 137, 0),    // Yellow
                Rgb::from_rgb8(38, 139, 210),   // Blue
                Rgb::from_rgb8(211, 54, 130),   // Magenta
                Rgb::from_rgb8(42, 161, 152),   // Cyan
                Rgb::from_rgb8(238, 232, 213),  // White
                Rgb::from_rgb8(0, 43, 54),      // Bright Black
                Rgb::from_rgb8(203, 75, 22),    // Bright Red (orange)
                Rgb::from_rgb8(88, 110, 117),   // Bright Green
                Rgb::from_rgb8(101, 123, 131),  // Bright Yellow
                Rgb::from_rgb8(131, 148, 150),  // Bright Blue
                Rgb::from_rgb8(108, 113, 196),  // Bright Magenta (violet)
                Rgb::from_rgb8(147, 161, 161),  // Bright Cyan
                Rgb::from_rgb8(253, 246, 227),  // Bright White
            ],
        }
    }

    /// Monokai
    fn monokai() -> Self {
        Self {
            foreground: Rgb::from_rgb8(248, 248, 242),
            background: Rgb::from_rgb8(39, 40, 34),
            cursor: Rgb::from_rgb8(248, 248, 240),
            ansi: [
                Rgb::from_rgb8(39, 40, 34),     // Black
                Rgb::from_rgb8(249, 38, 114),   // Red (pink)
                Rgb::from_rgb8(166, 226, 46),   // Green
                Rgb::from_rgb8(244, 191, 117),  // Yellow
                Rgb::from_rgb8(102, 217, 239),  // Blue (cyan)
                Rgb::from_rgb8(174, 129, 255),  // Magenta (purple)
                Rgb::from_rgb8(161, 239, 228),  // Cyan
                Rgb::from_rgb8(248, 248, 242),  // White
                Rgb::from_rgb8(117, 113, 94),   // Bright Black
                Rgb::from_rgb8(249, 38, 114),   // Bright Red
                Rgb::from_rgb8(166, 226, 46),   // Bright Green
                Rgb::from_rgb8(244, 191, 117),  // Bright Yellow
                Rgb::from_rgb8(102, 217, 239),  // Bright Blue
                Rgb::from_rgb8(174, 129, 255),  // Bright Magenta
                Rgb::from_rgb8(161, 239, 228),  // Bright Cyan
                Rgb::from_rgb8(248, 248, 242),  // Bright White
            ],
        }
    }

    /// Nord
    fn nord() -> Self {
        Self {
            foreground: Rgb::from_rgb8(216, 222, 233),
            background: Rgb::from_rgb8(46, 52, 64),
            cursor: Rgb::from_rgb8(216, 222, 233),
            ansi: [
                Rgb::from_rgb8(59, 66, 82),     // Black
                Rgb::from_rgb8(191, 97, 106),   // Red
                Rgb::from_rgb8(163, 190, 140),  // Green
                Rgb::from_rgb8(235, 203, 139),  // Yellow
                Rgb::from_rgb8(129, 161, 193),  // Blue
                Rgb::from_rgb8(180, 142, 173),  // Magenta
                Rgb::from_rgb8(136, 192, 208),  // Cyan
                Rgb::from_rgb8(229, 233, 240),  // White
                Rgb::from_rgb8(76, 86, 106),    // Bright Black
                Rgb::from_rgb8(191, 97, 106),   // Bright Red
                Rgb::from_rgb8(163, 190, 140),  // Bright Green
                Rgb::from_rgb8(235, 203, 139),  // Bright Yellow
                Rgb::from_rgb8(129, 161, 193),  // Bright Blue
                Rgb::from_rgb8(180, 142, 173),  // Bright Magenta
                Rgb::from_rgb8(143, 188, 187),  // Bright Cyan
                Rgb::from_rgb8(236, 239, 244),  // Bright White
            ],
        }
    }

    /// Oryxis Light, light counterpart of `oryxis_dark`. White paper
    /// surface, deep teal foreground, slightly desaturated ANSI so
    /// the colours don't strobe against the bright background.
    fn oryxis_light() -> Self {
        Self {
            foreground: Rgb::from_rgb8(33, 56, 66),     // deep teal-grey
            background: Rgb::from_rgb8(248, 250, 250),
            cursor: Rgb::from_rgb8(34, 153, 144),        // teal accent
            ansi: [
                Rgb::from_rgb8(60, 64, 64),     // Black
                Rgb::from_rgb8(193, 60, 60),    // Red
                Rgb::from_rgb8(46, 138, 87),    // Green
                Rgb::from_rgb8(170, 124, 22),   // Yellow / amber
                Rgb::from_rgb8(45, 102, 168),   // Blue
                Rgb::from_rgb8(140, 90, 175),   // Magenta
                Rgb::from_rgb8(33, 142, 134),   // Cyan / teal
                Rgb::from_rgb8(214, 217, 215),  // White
                Rgb::from_rgb8(110, 116, 116),  // Bright Black
                Rgb::from_rgb8(220, 90, 90),    // Bright Red
                Rgb::from_rgb8(70, 165, 110),   // Bright Green
                Rgb::from_rgb8(200, 152, 50),   // Bright Yellow
                Rgb::from_rgb8(75, 132, 198),   // Bright Blue
                Rgb::from_rgb8(170, 120, 200),  // Bright Magenta
                Rgb::from_rgb8(64, 174, 166),   // Bright Cyan
                Rgb::from_rgb8(244, 246, 244),  // Bright White
            ],
        }
    }

    /// Termius, neutral dark navy with cyan accent matching the app
    /// theme of the same name.
    fn termius() -> Self {
        Self {
            foreground: Rgb::from_rgb8(224, 229, 237),
            background: Rgb::from_rgb8(22, 26, 33),
            cursor: Rgb::from_rgb8(43, 194, 208),       // Termius cyan
            ansi: [
                Rgb::from_rgb8(38, 44, 56),
                Rgb::from_rgb8(232, 98, 98),
                Rgb::from_rgb8(95, 211, 101),
                Rgb::from_rgb8(231, 171, 82),
                Rgb::from_rgb8(91, 162, 232),
                Rgb::from_rgb8(178, 130, 220),
                Rgb::from_rgb8(43, 194, 208),
                Rgb::from_rgb8(207, 213, 222),
                Rgb::from_rgb8(70, 78, 92),
                Rgb::from_rgb8(255, 121, 121),
                Rgb::from_rgb8(120, 230, 130),
                Rgb::from_rgb8(255, 197, 102),
                Rgb::from_rgb8(120, 184, 250),
                Rgb::from_rgb8(206, 162, 240),
                Rgb::from_rgb8(80, 214, 226),
                Rgb::from_rgb8(237, 240, 245),
            ],
        }
    }

    /// Darcula, JetBrains' classic dark editor palette: bg `#2B2B2B`,
    /// orange keywords, green strings, blue selection.
    fn darcula() -> Self {
        Self {
            foreground: Rgb::from_rgb8(169, 183, 198),
            background: Rgb::from_rgb8(43, 43, 43),
            cursor: Rgb::from_rgb8(187, 181, 159),
            ansi: [
                Rgb::from_rgb8(43, 43, 43),
                Rgb::from_rgb8(207, 91, 86),
                Rgb::from_rgb8(106, 135, 89),    // string green
                Rgb::from_rgb8(204, 120, 50),    // keyword orange
                Rgb::from_rgb8(104, 151, 187),
                Rgb::from_rgb8(155, 110, 165),
                Rgb::from_rgb8(96, 156, 156),
                Rgb::from_rgb8(169, 183, 198),
                Rgb::from_rgb8(89, 89, 89),
                Rgb::from_rgb8(229, 130, 124),
                Rgb::from_rgb8(149, 174, 124),
                Rgb::from_rgb8(255, 198, 109),
                Rgb::from_rgb8(151, 195, 232),
                Rgb::from_rgb8(199, 159, 209),
                Rgb::from_rgb8(135, 195, 195),
                Rgb::from_rgb8(232, 232, 232),
            ],
        }
    }

    /// Islands Dark, JetBrains' New UI variant. Cooler outer frame,
    /// brighter foreground than Darcula, blue accent.
    fn islands_dark() -> Self {
        Self {
            foreground: Rgb::from_rgb8(223, 225, 229),
            background: Rgb::from_rgb8(30, 31, 34),
            cursor: Rgb::from_rgb8(117, 163, 255),
            ansi: [
                Rgb::from_rgb8(46, 48, 53),
                Rgb::from_rgb8(221, 92, 92),
                Rgb::from_rgb8(98, 174, 108),
                Rgb::from_rgb8(233, 174, 76),
                Rgb::from_rgb8(117, 163, 255),
                Rgb::from_rgb8(189, 147, 249),
                Rgb::from_rgb8(96, 196, 196),
                Rgb::from_rgb8(206, 209, 214),
                Rgb::from_rgb8(80, 84, 92),
                Rgb::from_rgb8(244, 124, 124),
                Rgb::from_rgb8(125, 198, 135),
                Rgb::from_rgb8(255, 200, 110),
                Rgb::from_rgb8(140, 180, 255),
                Rgb::from_rgb8(208, 175, 255),
                Rgb::from_rgb8(135, 215, 215),
                Rgb::from_rgb8(238, 240, 245),
            ],
        }
    }

    /// Nord Light, Snow Storm base. Light counterpart of `nord()`,
    /// keeps the same Frost / Aurora hues but on a near-white surface.
    fn nord_light() -> Self {
        Self {
            foreground: Rgb::from_rgb8(46, 52, 64),
            background: Rgb::from_rgb8(236, 239, 244),
            cursor: Rgb::from_rgb8(94, 129, 172),       // Frost blue
            ansi: [
                Rgb::from_rgb8(59, 66, 82),
                Rgb::from_rgb8(191, 97, 106),
                Rgb::from_rgb8(163, 190, 140),
                Rgb::from_rgb8(208, 165, 86),
                Rgb::from_rgb8(94, 129, 172),
                Rgb::from_rgb8(180, 142, 173),
                Rgb::from_rgb8(136, 192, 208),
                Rgb::from_rgb8(216, 222, 233),
                Rgb::from_rgb8(76, 86, 106),
                Rgb::from_rgb8(208, 116, 124),
                Rgb::from_rgb8(180, 205, 162),
                Rgb::from_rgb8(220, 178, 100),
                Rgb::from_rgb8(129, 161, 193),
                Rgb::from_rgb8(196, 162, 188),
                Rgb::from_rgb8(143, 188, 187),
                Rgb::from_rgb8(229, 233, 240),
            ],
        }
    }

    /// Solarized Light, Ethan Schoonover's bright variant. Same
    /// accent ramp as Solarized Dark, mirrored against the cream
    /// `#FDF6E3` paper.
    fn solarized_light() -> Self {
        Self {
            foreground: Rgb::from_rgb8(101, 123, 131),    // base00
            background: Rgb::from_rgb8(253, 246, 227),    // base3
            cursor: Rgb::from_rgb8(101, 123, 131),
            ansi: [
                Rgb::from_rgb8(7, 54, 66),       // base02
                Rgb::from_rgb8(220, 50, 47),     // red
                Rgb::from_rgb8(133, 153, 0),     // green
                Rgb::from_rgb8(181, 137, 0),     // yellow
                Rgb::from_rgb8(38, 139, 210),    // blue
                Rgb::from_rgb8(211, 54, 130),    // magenta
                Rgb::from_rgb8(42, 161, 152),    // cyan
                Rgb::from_rgb8(238, 232, 213),   // base2
                Rgb::from_rgb8(0, 43, 54),       // base03
                Rgb::from_rgb8(203, 75, 22),     // orange
                Rgb::from_rgb8(88, 110, 117),    // base01
                Rgb::from_rgb8(101, 123, 131),   // base00
                Rgb::from_rgb8(131, 148, 150),   // base0
                Rgb::from_rgb8(108, 113, 196),   // violet
                Rgb::from_rgb8(147, 161, 161),   // base1
                Rgb::from_rgb8(253, 246, 227),   // base3
            ],
        }
    }

    /// Night Owl, Sarah Drasner's theme (the palette Termius ships),
    /// taken from the upstream `Night Owl-color-theme.json`.
    ///
    /// The dark variant declares no `terminal.background` /
    /// `terminal.foreground`, so those come from `editor.background` /
    /// `editor.foreground`, which is what the VS Code terminal falls back
    /// to and what every port of this theme uses. Its light sibling DOES
    /// declare them, so the two are read from different keys on purpose.
    /// Cursor is `editorCursor.foreground`, matching how the rest of this
    /// file gives each palette its own accent cursor.
    fn night_owl() -> Self {
        Self {
            foreground: Rgb::from_rgb8(214, 222, 235),   // #d6deeb
            background: Rgb::from_rgb8(1, 22, 39),       // #011627
            cursor: Rgb::from_rgb8(128, 164, 194),       // #80a4c2
            ansi: [
                Rgb::from_rgb8(1, 22, 39),       // Black   #011627
                Rgb::from_rgb8(239, 83, 80),     // Red     #EF5350
                Rgb::from_rgb8(34, 218, 110),    // Green   #22da6e
                Rgb::from_rgb8(197, 228, 120),   // Yellow  #c5e478
                Rgb::from_rgb8(130, 170, 255),   // Blue    #82AAFF
                Rgb::from_rgb8(199, 146, 234),   // Magenta #C792EA
                Rgb::from_rgb8(33, 199, 168),    // Cyan    #21c7a8
                Rgb::from_rgb8(255, 255, 255),   // White   #ffffff
                Rgb::from_rgb8(87, 86, 86),      // Bright Black   #575656
                Rgb::from_rgb8(239, 83, 80),     // Bright Red     #EF5350
                Rgb::from_rgb8(34, 218, 110),    // Bright Green   #22da6e
                Rgb::from_rgb8(255, 235, 149),   // Bright Yellow  #ffeb95
                Rgb::from_rgb8(130, 170, 255),   // Bright Blue    #82AAFF
                Rgb::from_rgb8(199, 146, 234),   // Bright Magenta #C792EA
                Rgb::from_rgb8(127, 219, 202),   // Bright Cyan    #7fdbca
                Rgb::from_rgb8(255, 255, 255),   // Bright White   #ffffff
            ],
        }
    }

    /// Night Owl Light, the daylight sibling from the same theme (the
    /// README calls it "Light Owl"; the theme file names it "Night Owl
    /// Light", which is what the picker shows so it sorts beside its dark
    /// half like Nord Light and Solarized Light do).
    ///
    /// Upstream sets bright black to the same value as black and bright
    /// blue to the same value as blue. Kept faithful: with
    /// `bold_is_bright` on, bold black text stays exactly as legible as
    /// plain black text, which is the author's intent for a light theme,
    /// and deviating would make this palette not-Night-Owl.
    fn night_owl_light() -> Self {
        Self {
            foreground: Rgb::from_rgb8(64, 63, 83),      // #403f53
            background: Rgb::from_rgb8(246, 246, 246),   // #F6F6F6
            cursor: Rgb::from_rgb8(144, 167, 178),       // #90A7B2
            ansi: [
                Rgb::from_rgb8(64, 63, 83),      // Black   #403f53
                Rgb::from_rgb8(222, 61, 59),     // Red     #de3d3b
                Rgb::from_rgb8(8, 145, 106),     // Green   #08916a
                Rgb::from_rgb8(224, 175, 2),     // Yellow  #E0AF02
                Rgb::from_rgb8(40, 142, 215),    // Blue    #288ed7
                Rgb::from_rgb8(214, 67, 138),    // Magenta #d6438a
                Rgb::from_rgb8(42, 162, 152),    // Cyan    #2AA298
                Rgb::from_rgb8(147, 161, 161),   // White   #93A1A1
                Rgb::from_rgb8(64, 63, 83),      // Bright Black   #403f53
                Rgb::from_rgb8(222, 61, 59),     // Bright Red     #de3d3b
                Rgb::from_rgb8(8, 145, 106),     // Bright Green   #08916a
                Rgb::from_rgb8(218, 170, 1),     // Bright Yellow  #daaa01
                Rgb::from_rgb8(40, 142, 215),    // Bright Blue    #288ed7
                Rgb::from_rgb8(214, 67, 138),    // Bright Magenta #d6438a
                Rgb::from_rgb8(42, 162, 152),    // Bright Cyan    #2AA298
                Rgb::from_rgb8(147, 161, 161),   // Bright White   #93A1A1
            ],
        }
    }

    /// Paper Light, neutral high-contrast light theme. Pure-ish
    /// paper background, near-black text, restrained ANSI for
    /// long-form readability (matches the app's `Paper Light` UI).
    fn paper_light() -> Self {
        Self {
            foreground: Rgb::from_rgb8(34, 34, 34),
            background: Rgb::from_rgb8(250, 250, 250),
            cursor: Rgb::from_rgb8(34, 34, 34),
            ansi: [
                Rgb::from_rgb8(34, 34, 34),
                Rgb::from_rgb8(170, 50, 50),
                Rgb::from_rgb8(50, 130, 80),
                Rgb::from_rgb8(160, 110, 30),
                Rgb::from_rgb8(45, 95, 165),
                Rgb::from_rgb8(140, 90, 175),
                Rgb::from_rgb8(40, 130, 130),
                Rgb::from_rgb8(230, 230, 230),
                Rgb::from_rgb8(90, 90, 90),
                Rgb::from_rgb8(200, 70, 70),
                Rgb::from_rgb8(70, 160, 100),
                Rgb::from_rgb8(190, 140, 50),
                Rgb::from_rgb8(70, 125, 195),
                Rgb::from_rgb8(170, 120, 200),
                Rgb::from_rgb8(60, 160, 160),
                Rgb::from_rgb8(245, 245, 245),
            ],
        }
    }

    /// Catppuccin Mocha, from the org's own alacritty port
    /// (catppuccin/alacritty). Bright 9-14 REPEAT normal 1-6 upstream;
    /// only the black/white pairs differ (surface1/surface2,
    /// subtext1/subtext0; bright white is DARKER than normal white by
    /// design). Cursor is rosewater.
    fn catppuccin_mocha() -> Self {
        Self {
            foreground: Rgb::from_rgb8(205, 214, 244), // text #cdd6f4
            background: Rgb::from_rgb8(30, 30, 46),    // base #1e1e2e
            cursor: Rgb::from_rgb8(245, 224, 220),     // rosewater #f5e0dc
            ansi: [
                Rgb::from_rgb8(69, 71, 90),     // Black          #45475a (surface1)
                Rgb::from_rgb8(243, 139, 168),  // Red            #f38ba8
                Rgb::from_rgb8(166, 227, 161),  // Green          #a6e3a1
                Rgb::from_rgb8(249, 226, 175),  // Yellow         #f9e2af
                Rgb::from_rgb8(137, 180, 250),  // Blue           #89b4fa
                Rgb::from_rgb8(245, 194, 231),  // Magenta        #f5c2e7 (pink)
                Rgb::from_rgb8(148, 226, 213),  // Cyan           #94e2d5 (teal)
                Rgb::from_rgb8(186, 194, 222),  // White          #bac2de (subtext1)
                Rgb::from_rgb8(88, 91, 112),    // Bright Black   #585b70 (surface2)
                Rgb::from_rgb8(243, 139, 168),  // Bright Red     #f38ba8
                Rgb::from_rgb8(166, 227, 161),  // Bright Green   #a6e3a1
                Rgb::from_rgb8(249, 226, 175),  // Bright Yellow  #f9e2af
                Rgb::from_rgb8(137, 180, 250),  // Bright Blue    #89b4fa
                Rgb::from_rgb8(245, 194, 231),  // Bright Magenta #f5c2e7
                Rgb::from_rgb8(148, 226, 213),  // Bright Cyan    #94e2d5
                Rgb::from_rgb8(166, 173, 200),  // Bright White   #a6adc8 (subtext0)
            ],
        }
    }

    /// Catppuccin Latte, the light flavour, same source and the same
    /// bright-repeats-normal pattern as Mocha; being a light theme the
    /// "black" slots are light greys and the "white" slots are dark.
    fn catppuccin_latte() -> Self {
        Self {
            foreground: Rgb::from_rgb8(76, 79, 105),   // text #4c4f69
            background: Rgb::from_rgb8(239, 241, 245), // base #eff1f5
            cursor: Rgb::from_rgb8(220, 138, 120),     // rosewater #dc8a78
            ansi: [
                Rgb::from_rgb8(188, 192, 204),  // Black          #bcc0cc (surface1)
                Rgb::from_rgb8(210, 15, 57),    // Red            #d20f39
                Rgb::from_rgb8(64, 160, 43),    // Green          #40a02b
                Rgb::from_rgb8(223, 142, 29),   // Yellow         #df8e1d
                Rgb::from_rgb8(30, 102, 245),   // Blue           #1e66f5
                Rgb::from_rgb8(234, 118, 203),  // Magenta        #ea76cb (pink)
                Rgb::from_rgb8(23, 146, 153),   // Cyan           #179299 (teal)
                Rgb::from_rgb8(92, 95, 119),    // White          #5c5f77 (subtext1)
                Rgb::from_rgb8(172, 176, 190),  // Bright Black   #acb0be (surface2)
                Rgb::from_rgb8(210, 15, 57),    // Bright Red     #d20f39
                Rgb::from_rgb8(64, 160, 43),    // Bright Green   #40a02b
                Rgb::from_rgb8(223, 142, 29),   // Bright Yellow  #df8e1d
                Rgb::from_rgb8(30, 102, 245),   // Bright Blue    #1e66f5
                Rgb::from_rgb8(234, 118, 203),  // Bright Magenta #ea76cb
                Rgb::from_rgb8(23, 146, 153),   // Bright Cyan    #179299
                Rgb::from_rgb8(108, 111, 133),  // Bright White   #6c6f85 (subtext0)
            ],
        }
    }

    /// Tokyo Night, the default "night" style, from folke's own
    /// alacritty extra (agrees with the ghostty extra on all 16 slots).
    /// The brights are genuinely brightened variants; bright white is
    /// the foreground.
    fn tokyo_night() -> Self {
        Self {
            foreground: Rgb::from_rgb8(192, 202, 245), // #c0caf5
            background: Rgb::from_rgb8(26, 27, 38),    // #1a1b26
            cursor: Rgb::from_rgb8(192, 202, 245),     // = foreground (ghostty extra)
            ansi: [
                Rgb::from_rgb8(21, 22, 30),     // Black          #15161e
                Rgb::from_rgb8(247, 118, 142),  // Red            #f7768e
                Rgb::from_rgb8(158, 206, 106),  // Green          #9ece6a
                Rgb::from_rgb8(224, 175, 104),  // Yellow         #e0af68
                Rgb::from_rgb8(122, 162, 247),  // Blue           #7aa2f7
                Rgb::from_rgb8(187, 154, 247),  // Magenta        #bb9af7
                Rgb::from_rgb8(125, 207, 255),  // Cyan           #7dcfff
                Rgb::from_rgb8(169, 177, 214),  // White          #a9b1d6
                Rgb::from_rgb8(65, 72, 104),    // Bright Black   #414868
                Rgb::from_rgb8(255, 137, 157),  // Bright Red     #ff899d
                Rgb::from_rgb8(159, 224, 68),   // Bright Green   #9fe044
                Rgb::from_rgb8(250, 186, 74),   // Bright Yellow  #faba4a
                Rgb::from_rgb8(141, 176, 255),  // Bright Blue    #8db0ff
                Rgb::from_rgb8(199, 169, 255),  // Bright Magenta #c7a9ff
                Rgb::from_rgb8(164, 218, 255),  // Bright Cyan    #a4daff
                Rgb::from_rgb8(192, 202, 245),  // Bright White   #c0caf5
            ],
        }
    }

    /// Rosé Pine (main), from the org's own alacritty dist. The slot
    /// semantics are deliberately unusual upstream: "green" is pine (a
    /// blue-teal), "blue" is foam (light cyan) and "cyan" is rose
    /// (pinkish); do not "fix" them. Bright 9-15 repeat normal 1-7;
    /// only black differs (overlay vs muted).
    fn rose_pine() -> Self {
        Self {
            foreground: Rgb::from_rgb8(224, 222, 244), // text #e0def4
            background: Rgb::from_rgb8(25, 23, 36),    // base #191724
            cursor: Rgb::from_rgb8(82, 79, 103),       // highlight-high #524f67
            ansi: [
                Rgb::from_rgb8(38, 35, 58),     // Black          #26233a (overlay)
                Rgb::from_rgb8(235, 111, 146),  // Red            #eb6f92 (love)
                Rgb::from_rgb8(49, 116, 143),   // Green          #31748f (pine)
                Rgb::from_rgb8(246, 193, 119),  // Yellow         #f6c177 (gold)
                Rgb::from_rgb8(156, 207, 216),  // Blue           #9ccfd8 (foam)
                Rgb::from_rgb8(196, 167, 231),  // Magenta        #c4a7e7 (iris)
                Rgb::from_rgb8(235, 188, 186),  // Cyan           #ebbcba (rose)
                Rgb::from_rgb8(224, 222, 244),  // White          #e0def4 (text)
                Rgb::from_rgb8(110, 106, 134),  // Bright Black   #6e6a86 (muted)
                Rgb::from_rgb8(235, 111, 146),  // Bright Red     #eb6f92
                Rgb::from_rgb8(49, 116, 143),   // Bright Green   #31748f
                Rgb::from_rgb8(246, 193, 119),  // Bright Yellow  #f6c177
                Rgb::from_rgb8(156, 207, 216),  // Bright Blue    #9ccfd8
                Rgb::from_rgb8(196, 167, 231),  // Bright Magenta #c4a7e7
                Rgb::from_rgb8(235, 188, 186),  // Bright Cyan    #ebbcba
                Rgb::from_rgb8(224, 222, 244),  // Bright White   #e0def4
            ],
        }
    }

    /// Kanagawa (wave), from rebelot's kitty extra, cross-checked with
    /// the ghostty extra (the alacritty extra's normal black 0x090618
    /// is stale; 2 of 3 official exports and the sumiInk0 palette say
    /// #16161d). Some brights are deliberately DULLER than their
    /// normal slot (bright magenta is springViolet). Cursor is
    /// oldWhite.
    fn kanagawa() -> Self {
        Self {
            foreground: Rgb::from_rgb8(220, 215, 186), // fujiWhite #dcd7ba
            background: Rgb::from_rgb8(31, 31, 40),    // sumiInk3 #1f1f28
            cursor: Rgb::from_rgb8(200, 192, 147),     // oldWhite #c8c093
            ansi: [
                Rgb::from_rgb8(22, 22, 29),     // Black          #16161d (sumiInk0)
                Rgb::from_rgb8(195, 64, 67),    // Red            #c34043
                Rgb::from_rgb8(118, 148, 106),  // Green          #76946a
                Rgb::from_rgb8(192, 163, 110),  // Yellow         #c0a36e
                Rgb::from_rgb8(126, 156, 216),  // Blue           #7e9cd8
                Rgb::from_rgb8(149, 127, 184),  // Magenta        #957fb8
                Rgb::from_rgb8(106, 149, 137),  // Cyan           #6a9589
                Rgb::from_rgb8(200, 192, 147),  // White          #c8c093 (oldWhite)
                Rgb::from_rgb8(114, 113, 105),  // Bright Black   #727169
                Rgb::from_rgb8(232, 36, 36),    // Bright Red     #e82424
                Rgb::from_rgb8(152, 187, 108),  // Bright Green   #98bb6c
                Rgb::from_rgb8(230, 195, 132),  // Bright Yellow  #e6c384
                Rgb::from_rgb8(127, 180, 202),  // Bright Blue    #7fb4ca
                Rgb::from_rgb8(147, 138, 169),  // Bright Magenta #938aa9 (springViolet)
                Rgb::from_rgb8(122, 168, 159),  // Bright Cyan    #7aa89f
                Rgb::from_rgb8(220, 215, 186),  // Bright White   #dcd7ba
            ],
        }
    }

    /// Everforest Dark (medium background), from the scheme's own
    /// palette.md plus its vim terminal mapping (the only official
    /// terminal export). Upstream repeats every normal slot into its
    /// bright twin, and defines no cursor (vim uses reverse video), so
    /// the cursor is the foreground.
    fn everforest_dark() -> Self {
        Self {
            foreground: Rgb::from_rgb8(211, 198, 170), // fg #d3c6aa
            background: Rgb::from_rgb8(45, 53, 59),    // bg0 #2d353b
            cursor: Rgb::from_rgb8(211, 198, 170),     // = foreground
            ansi: [
                Rgb::from_rgb8(71, 82, 88),     // Black          #475258 (bg3)
                Rgb::from_rgb8(230, 126, 128),  // Red            #e67e80
                Rgb::from_rgb8(167, 192, 128),  // Green          #a7c080
                Rgb::from_rgb8(219, 188, 127),  // Yellow         #dbbc7f
                Rgb::from_rgb8(127, 187, 179),  // Blue           #7fbbb3
                Rgb::from_rgb8(214, 153, 182),  // Magenta        #d699b6 (purple)
                Rgb::from_rgb8(131, 192, 146),  // Cyan           #83c092 (aqua)
                Rgb::from_rgb8(211, 198, 170),  // White          #d3c6aa (fg)
                Rgb::from_rgb8(71, 82, 88),     // Bright Black   #475258
                Rgb::from_rgb8(230, 126, 128),  // Bright Red     #e67e80
                Rgb::from_rgb8(167, 192, 128),  // Bright Green   #a7c080
                Rgb::from_rgb8(219, 188, 127),  // Bright Yellow  #dbbc7f
                Rgb::from_rgb8(127, 187, 179),  // Bright Blue    #7fbbb3
                Rgb::from_rgb8(214, 153, 182),  // Bright Magenta #d699b6
                Rgb::from_rgb8(131, 192, 146),  // Bright Cyan    #83c092
                Rgb::from_rgb8(211, 198, 170),  // Bright White   #d3c6aa
            ],
        }
    }

    /// Ayu Dark, from the ayu-theme org's own VSCode theme
    /// (terminal.ansi* keys; the widely-shipped alacritty port drifts
    /// slightly on the normal slots, the org values win). Cursor is
    /// the ayu accent.
    fn ayu_dark() -> Self {
        Self {
            foreground: Rgb::from_rgb8(191, 189, 182), // #bfbdb6
            background: Rgb::from_rgb8(13, 16, 23),    // #0d1017
            cursor: Rgb::from_rgb8(230, 180, 80),      // accent #e6b450
            ansi: [
                Rgb::from_rgb8(27, 31, 41),     // Black          #1b1f29
                Rgb::from_rgb8(240, 107, 115),  // Red            #f06b73
                Rgb::from_rgb8(112, 191, 86),   // Green          #70bf56
                Rgb::from_rgb8(253, 176, 76),   // Yellow         #fdb04c
                Rgb::from_rgb8(79, 191, 255),   // Blue           #4fbfff
                Rgb::from_rgb8(208, 161, 255),  // Magenta        #d0a1ff
                Rgb::from_rgb8(147, 226, 200),  // Cyan           #93e2c8
                Rgb::from_rgb8(199, 199, 199),  // White          #c7c7c7
                Rgb::from_rgb8(104, 104, 104),  // Bright Black   #686868
                Rgb::from_rgb8(240, 113, 120),  // Bright Red     #f07178
                Rgb::from_rgb8(170, 217, 76),   // Bright Green   #aad94c
                Rgb::from_rgb8(255, 180, 84),   // Bright Yellow  #ffb454
                Rgb::from_rgb8(89, 194, 255),   // Bright Blue    #59c2ff
                Rgb::from_rgb8(210, 166, 255),  // Bright Magenta #d2a6ff
                Rgb::from_rgb8(149, 230, 203),  // Bright Cyan    #95e6cb
                Rgb::from_rgb8(255, 255, 255),  // Bright White   #ffffff
            ],
        }
    }

    /// Ayu Light, same source as Ayu Dark. Bright white is DARKER than
    /// the near-white background by light-theme convention. The cursor
    /// is the accent the org's VSCode theme actually ships (#f29718).
    fn ayu_light() -> Self {
        Self {
            foreground: Rgb::from_rgb8(92, 97, 102),   // #5c6166
            background: Rgb::from_rgb8(248, 249, 250), // #f8f9fa
            cursor: Rgb::from_rgb8(242, 151, 24),      // accent #f29718
            ansi: [
                Rgb::from_rgb8(0, 0, 0),        // Black          #000000
                Rgb::from_rgb8(240, 107, 108),  // Red            #f06b6c
                Rgb::from_rgb8(108, 191, 67),   // Green          #6cbf43
                Rgb::from_rgb8(231, 161, 0),    // Yellow         #e7a100
                Rgb::from_rgb8(33, 161, 226),   // Blue           #21a1e2
                Rgb::from_rgb8(161, 118, 203),  // Magenta        #a176cb
                Rgb::from_rgb8(74, 188, 150),   // Cyan           #4abc96
                Rgb::from_rgb8(199, 199, 199),  // White          #c7c7c7
                Rgb::from_rgb8(104, 104, 104),  // Bright Black   #686868
                Rgb::from_rgb8(240, 113, 113),  // Bright Red     #f07171
                Rgb::from_rgb8(134, 179, 0),    // Bright Green   #86b300
                Rgb::from_rgb8(235, 164, 0),    // Bright Yellow  #eba400
                Rgb::from_rgb8(34, 164, 230),   // Bright Blue    #22a4e6
                Rgb::from_rgb8(163, 122, 204),  // Bright Magenta #a37acc
                Rgb::from_rgb8(76, 191, 153),   // Bright Cyan    #4cbf99
                Rgb::from_rgb8(209, 209, 209),  // Bright White   #d1d1d1
            ],
        }
    }

    /// GitHub Dark (Default), from primer/github-vscode-theme's
    /// terminal.ansi* keys (primitives 7.10, with the theme's own
    /// foreground override). No cursor upstream, so the foreground.
    fn github_dark() -> Self {
        Self {
            foreground: Rgb::from_rgb8(230, 237, 243), // #e6edf3
            background: Rgb::from_rgb8(13, 17, 23),    // #0d1117
            cursor: Rgb::from_rgb8(230, 237, 243),     // = foreground
            ansi: [
                Rgb::from_rgb8(72, 79, 88),     // Black          #484f58
                Rgb::from_rgb8(255, 123, 114),  // Red            #ff7b72
                Rgb::from_rgb8(63, 185, 80),    // Green          #3fb950
                Rgb::from_rgb8(210, 153, 34),   // Yellow         #d29922
                Rgb::from_rgb8(88, 166, 255),   // Blue           #58a6ff
                Rgb::from_rgb8(188, 140, 255),  // Magenta        #bc8cff
                Rgb::from_rgb8(57, 197, 207),   // Cyan           #39c5cf
                Rgb::from_rgb8(177, 186, 196),  // White          #b1bac4
                Rgb::from_rgb8(110, 118, 129),  // Bright Black   #6e7681
                Rgb::from_rgb8(255, 161, 152),  // Bright Red     #ffa198
                Rgb::from_rgb8(86, 211, 100),   // Bright Green   #56d364
                Rgb::from_rgb8(227, 179, 65),   // Bright Yellow  #e3b341
                Rgb::from_rgb8(121, 192, 255),  // Bright Blue    #79c0ff
                Rgb::from_rgb8(210, 168, 255),  // Bright Magenta #d2a8ff
                Rgb::from_rgb8(86, 212, 221),   // Bright Cyan    #56d4dd
                Rgb::from_rgb8(255, 255, 255),  // Bright White   #ffffff
            ],
        }
    }

    /// GitHub Light (Default), same source. Several "bright" slots are
    /// deliberately DARKER than their normal twin (bright-as-bold must
    /// stay readable on white), the yellows are dark browns, and both
    /// whites are mid greys: faithful upstream, not an error.
    fn github_light() -> Self {
        Self {
            foreground: Rgb::from_rgb8(31, 35, 40),    // #1f2328
            background: Rgb::from_rgb8(255, 255, 255), // #ffffff
            cursor: Rgb::from_rgb8(31, 35, 40),        // = foreground
            ansi: [
                Rgb::from_rgb8(36, 41, 47),     // Black          #24292f
                Rgb::from_rgb8(207, 34, 46),    // Red            #cf222e
                Rgb::from_rgb8(17, 99, 41),     // Green          #116329
                Rgb::from_rgb8(77, 45, 0),      // Yellow         #4d2d00
                Rgb::from_rgb8(9, 105, 218),    // Blue           #0969da
                Rgb::from_rgb8(130, 80, 223),   // Magenta        #8250df
                Rgb::from_rgb8(27, 124, 131),   // Cyan           #1b7c83
                Rgb::from_rgb8(110, 119, 129),  // White          #6e7781
                Rgb::from_rgb8(87, 96, 106),    // Bright Black   #57606a
                Rgb::from_rgb8(164, 14, 38),    // Bright Red     #a40e26
                Rgb::from_rgb8(26, 127, 55),    // Bright Green   #1a7f37
                Rgb::from_rgb8(99, 60, 1),      // Bright Yellow  #633c01
                Rgb::from_rgb8(33, 139, 255),   // Bright Blue    #218bff
                Rgb::from_rgb8(164, 117, 249),  // Bright Magenta #a475f9
                Rgb::from_rgb8(49, 146, 170),   // Bright Cyan    #3192aa
                Rgb::from_rgb8(140, 149, 159),  // Bright White   #8c959f
            ],
        }
    }

    /// One Light, Atom's light half, from the canonical terminal port's
    /// own hex table (nathanbuchar/atom-one-dark-terminal COLORS, which
    /// is verbatim atom/one-light-syntax; its .itermcolors drifts a few
    /// units through colorspace-less floats and the mbadolato port is a
    /// different, cruder palette). Bright 9-14 repeat normal 1-6;
    /// bright black is the foreground.
    fn one_light() -> Self {
        Self {
            foreground: Rgb::from_rgb8(56, 58, 66),    // mono-1 #383a42
            background: Rgb::from_rgb8(249, 249, 249), // #f9f9f9
            cursor: Rgb::from_rgb8(56, 58, 66),        // = foreground (explicit upstream)
            ansi: [
                Rgb::from_rgb8(0, 0, 0),        // Black          #000000
                Rgb::from_rgb8(228, 86, 73),    // Red            #e45649
                Rgb::from_rgb8(80, 161, 79),    // Green          #50a14f
                Rgb::from_rgb8(152, 104, 1),    // Yellow         #986801
                Rgb::from_rgb8(64, 120, 242),   // Blue           #4078f2
                Rgb::from_rgb8(166, 38, 164),   // Magenta        #a626a4
                Rgb::from_rgb8(1, 132, 188),    // Cyan           #0184bc
                Rgb::from_rgb8(160, 161, 167),  // White          #a0a1a7
                Rgb::from_rgb8(56, 58, 66),     // Bright Black   #383a42
                Rgb::from_rgb8(228, 86, 73),    // Bright Red     #e45649
                Rgb::from_rgb8(80, 161, 79),    // Bright Green   #50a14f
                Rgb::from_rgb8(152, 104, 1),    // Bright Yellow  #986801
                Rgb::from_rgb8(64, 120, 242),   // Bright Blue    #4078f2
                Rgb::from_rgb8(166, 38, 164),   // Bright Magenta #a626a4
                Rgb::from_rgb8(1, 132, 188),    // Bright Cyan    #0184bc
                Rgb::from_rgb8(255, 255, 255),  // Bright White   #ffffff
            ],
        }
    }

    /// Gruvbox Light (medium contrast), from morhetz's own xresources
    /// export next to the vim palette. The light-mode inversion is
    /// upstream-intended: slot 0 "black" is a cream tone, slot 15
    /// "bright white" is the DARK foreground, and the bright 9-14 row
    /// is the faded_* set, darker than the neutral row. Slot 6/14 are
    /// gruvbox "aqua" serving as cyan. No cursor upstream, so the
    /// foreground.
    fn gruvbox_light() -> Self {
        Self {
            foreground: Rgb::from_rgb8(60, 56, 54),    // dark1 #3c3836
            background: Rgb::from_rgb8(251, 241, 199), // light0 #fbf1c7
            cursor: Rgb::from_rgb8(60, 56, 54),        // = foreground
            ansi: [
                Rgb::from_rgb8(253, 244, 193),  // Black          #fdf4c1
                Rgb::from_rgb8(204, 36, 29),    // Red            #cc241d
                Rgb::from_rgb8(152, 151, 26),   // Green          #98971a
                Rgb::from_rgb8(215, 153, 33),   // Yellow         #d79921
                Rgb::from_rgb8(69, 133, 136),   // Blue           #458588
                Rgb::from_rgb8(177, 98, 134),   // Magenta        #b16286
                Rgb::from_rgb8(104, 157, 106),  // Cyan           #689d6a (aqua)
                Rgb::from_rgb8(124, 111, 100),  // White          #7c6f64 (dark4)
                Rgb::from_rgb8(146, 131, 116),  // Bright Black   #928374 (gray)
                Rgb::from_rgb8(157, 0, 6),      // Bright Red     #9d0006 (faded)
                Rgb::from_rgb8(121, 116, 14),   // Bright Green   #79740e (faded)
                Rgb::from_rgb8(181, 118, 20),   // Bright Yellow  #b57614 (faded)
                Rgb::from_rgb8(7, 102, 120),    // Bright Blue    #076678 (faded)
                Rgb::from_rgb8(143, 63, 113),   // Bright Magenta #8f3f71 (faded)
                Rgb::from_rgb8(66, 123, 88),    // Bright Cyan    #427b58 (faded)
                Rgb::from_rgb8(60, 56, 54),     // Bright White   #3c3836 (dark1)
            ],
        }
    }

    /// Zenburn, via the mbadolato/iTerm2-Color-Schemes alacritty export
    /// (the de-facto terminal mapping; the original vim scheme's bg/fg
    /// agree). Bright black is Zenburn's famous green-grey and the
    /// bright green/yellow are muted tans: faithful, not an error.
    /// The port's #73635a cursor measures 1.8:1 against the background,
    /// under this crate's own visibility floor, and the ORIGINAL scheme
    /// leaves the cursor to reverse video, so the foreground stands in.
    fn zenburn() -> Self {
        Self {
            foreground: Rgb::from_rgb8(220, 220, 204), // #dcdccc
            background: Rgb::from_rgb8(63, 63, 63),    // #3f3f3f
            cursor: Rgb::from_rgb8(220, 220, 204),     // = foreground (see above)
            ansi: [
                Rgb::from_rgb8(77, 77, 77),     // Black          #4d4d4d
                Rgb::from_rgb8(125, 93, 93),    // Red            #7d5d5d
                Rgb::from_rgb8(96, 180, 138),   // Green          #60b48a
                Rgb::from_rgb8(240, 223, 175),  // Yellow         #f0dfaf
                Rgb::from_rgb8(93, 109, 125),   // Blue           #5d6d7d
                Rgb::from_rgb8(220, 140, 195),  // Magenta        #dc8cc3
                Rgb::from_rgb8(140, 208, 211),  // Cyan           #8cd0d3
                Rgb::from_rgb8(220, 220, 204),  // White          #dcdccc
                Rgb::from_rgb8(112, 144, 128),  // Bright Black   #709080
                Rgb::from_rgb8(220, 163, 163),  // Bright Red     #dca3a3
                Rgb::from_rgb8(195, 191, 159),  // Bright Green   #c3bf9f
                Rgb::from_rgb8(224, 207, 159),  // Bright Yellow  #e0cf9f
                Rgb::from_rgb8(148, 191, 243),  // Bright Blue    #94bff3
                Rgb::from_rgb8(236, 147, 211),  // Bright Magenta #ec93d3
                Rgb::from_rgb8(147, 224, 227),  // Bright Cyan    #93e0e3
                Rgb::from_rgb8(255, 255, 255),  // Bright White   #ffffff
            ],
        }
    }

    /// Horizon (dark), from the official VSCode theme's terminal keys.
    /// Upstream defines only the 12 coloured slots; the black/white
    /// four come from the faithful Windows Terminal extension of the
    /// same values (black = background, whites = foreground; there is
    /// no #ffffff anywhere in Horizon). The "yellow" slots are
    /// peach/salmon by design. The upstream cursor is a translucent
    /// grey; its opaque base colour is used here.
    fn horizon() -> Self {
        Self {
            foreground: Rgb::from_rgb8(213, 216, 218), // #d5d8da
            background: Rgb::from_rgb8(28, 30, 38),    // #1c1e26
            cursor: Rgb::from_rgb8(108, 111, 147),     // #6c6f93
            ansi: [
                Rgb::from_rgb8(28, 30, 38),     // Black          #1c1e26 (= background)
                Rgb::from_rgb8(233, 86, 120),   // Red            #e95678
                Rgb::from_rgb8(41, 211, 152),   // Green          #29d398
                Rgb::from_rgb8(250, 183, 149),  // Yellow         #fab795
                Rgb::from_rgb8(38, 187, 217),   // Blue           #26bbd9
                Rgb::from_rgb8(238, 100, 172),  // Magenta        #ee64ac
                Rgb::from_rgb8(89, 225, 227),   // Cyan           #59e1e3
                Rgb::from_rgb8(213, 216, 218),  // White          #d5d8da (= foreground)
                Rgb::from_rgb8(46, 48, 62),     // Bright Black   #2e303e
                Rgb::from_rgb8(236, 106, 136),  // Bright Red     #ec6a88
                Rgb::from_rgb8(63, 218, 164),   // Bright Green   #3fdaa4
                Rgb::from_rgb8(251, 195, 167),  // Bright Yellow  #fbc3a7
                Rgb::from_rgb8(63, 196, 222),   // Bright Blue    #3fc4de
                Rgb::from_rgb8(240, 117, 181),  // Bright Magenta #f075b5
                Rgb::from_rgb8(107, 228, 230),  // Bright Cyan    #6be4e6
                Rgb::from_rgb8(213, 216, 218),  // Bright White   #d5d8da
            ],
        }
    }
}
