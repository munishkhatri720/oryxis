/// What a file system takes for one name.
const LONGEST: usize = 200;

/// One part of an object's name, as a name for a file on this device. An
/// object may be called `../../x`: here it leads nowhere, and nothing is
/// left out.
pub fn safe_name(part: &str) -> String {
    let name: String = part.chars().map(|c| if c.is_control() || matches!(c, '/' | '\\' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}') { '_' } else { c }).collect();
    if name.trim().is_empty() || name.chars().all(|c| c == '.') {
        return "_".repeat(name.len().clamp(1, 3));
    }
    if name.len() <= LONGEST {
        return name;
    }
    // The end says what kind of file it is.
    let end = name.rfind('.').filter(|&at| at > 0 && name.len() - at <= 16).map_or("", |at| &name[at..]);
    let mut cut = LONGEST - end.len();
    while !name.is_char_boundary(cut) {
        cut -= 1;
    }
    format!("{}{end}", &name[..cut])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn no_name_leads_elsewhere() {
        assert_eq!(safe_name("notes (1).txt"), "notes (1).txt");
        assert_eq!(safe_name(".."), "__");
        assert_eq!(safe_name("."), "_");
        assert_eq!(safe_name(""), "_");
        assert_eq!(safe_name("..\\..\\x"), ".._.._x");
        assert_eq!(safe_name("a/b\0\n"), "a_b__");
        assert_eq!(safe_name("photo\u{202e}gpj.exe"), "photo_gpj.exe");
        assert_eq!(safe_name(".profile"), ".profile");
        let long = safe_name(&format!("{}.tar", "é".repeat(400)));
        assert!(long.len() <= LONGEST && long.ends_with("é.tar"));
        assert_eq!(safe_name(&"x".repeat(900)).len(), LONGEST);
    }
}
