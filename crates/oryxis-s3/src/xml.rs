//! Reads the XML of an answer into a small tree. The server may be anyone's:
//! there are limits, and a document type with entities of its own is refused.

use quick_xml::escape::resolve_predefined_entity;
use quick_xml::events::Event;
use quick_xml::Reader;

use crate::S3Error;

/// A page of 1000 objects has some 7000.
const MOST_ELEMENTS: usize = 100_000;
const DEEPEST: usize = 16;

#[derive(Debug, Default)]
pub(crate) struct Element {
    pub name: String,
    pub text: String,
    pub children: Vec<Element>,
}

impl Element {
    pub fn child(&self, name: &str) -> Option<&Element> {
        self.children.iter().find(|c| c.name == name)
    }

    /// The text of the child `name`, when it says anything.
    pub fn get(&self, name: &str) -> Option<&str> {
        self.child(name).map(|c| c.text.as_str()).filter(|t| !t.trim().is_empty())
    }

    pub fn all<'a>(&'a self, name: &'a str) -> impl Iterator<Item = &'a Element> {
        self.children.iter().filter(move |c| c.name == name)
    }
}

pub(crate) fn parse(document: &[u8]) -> Result<Element, S3Error> {
    read(document).ok_or_else(|| S3Error::Answer("it is not XML that S3 storage sends".into()))
}

fn read(document: &[u8]) -> Option<Element> {
    let mut reader = Reader::from_reader(document);
    reader.config_mut().expand_empty_elements = true;
    let mut open = vec![Element::default()];
    let mut count = 0;
    loop {
        match reader.read_event().ok()? {
            Event::Start(start) => {
                count += 1;
                if count > MOST_ELEMENTS || open.len() > DEEPEST {
                    return None;
                }
                let name = std::str::from_utf8(start.local_name().as_ref()).ok()?.to_owned();
                open.push(Element { name, ..Default::default() });
            }
            Event::End(_) => {
                let done = open.pop()?;
                open.last_mut()?.children.push(done);
            }
            Event::Text(text) => open.last_mut()?.text.push_str(&text.decode().ok()?),
            Event::CData(text) => open.last_mut()?.text.push_str(&text.decode().ok()?),
            Event::GeneralRef(entity) => {
                let text = &mut open.last_mut()?.text;
                match entity.resolve_char_ref().ok()? {
                    Some(character) => text.push(character),
                    None => text.push_str(resolve_predefined_entity(&entity.decode().ok()?)?),
                }
            }
            Event::DocType(_) => return None,
            Event::Eof => break,
            _ => {}
        }
    }
    let mut root = open.pop()?;
    // Something is still open.
    if !open.is_empty() {
        return None;
    }
    root.children.pop()
}

/// `text` as the content of an element, or `None` when XML cannot say it.
pub(crate) fn escape(text: &str) -> Option<String> {
    let mut out = String::with_capacity(text.len());
    for character in text.chars() {
        match character {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            // Bare, a reader would make a space or another line end of them.
            '\t' | '\n' | '\r' => out.push_str(&format!("&#{};", character as u32)),
            '\0'..='\u{1f}' | '\u{fffe}' | '\u{ffff}' => return None,
            _ => out.push(character),
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_listing_is_read() {
        let root = parse(
            br#"<?xml version="1.0" encoding="UTF-8"?>
            <ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
              <Name>b</Name><IsTruncated>false</IsTruncated>
              <Contents><Key>a &amp; b &#233;.txt</Key><ETag>&quot;x&quot;</ETag><Size>3</Size></Contents>
              <Contents><Key><![CDATA[<c>]]></Key><Size/></Contents>
            </ListBucketResult>"#,
        )
        .unwrap();
        assert_eq!(root.name, "ListBucketResult");
        let keys: Vec<_> = root.all("Contents").map(|c| (c.get("Key").unwrap(), c.get("Size"))).collect();
        assert_eq!(keys, [("a & b é.txt", Some("3")), ("<c>", None)]);
        assert_eq!(root.child("Contents").unwrap().get("ETag"), Some("\"x\""));
    }

    #[test]
    fn what_is_escaped_comes_back() {
        let text = "a<b>&\"'\r\n\té";
        let root = parse(format!("<Key>{}</Key>", escape(text).unwrap()).as_bytes()).unwrap();
        assert_eq!(root.text, text);
        assert!(escape("a\u{1}").is_none());
    }

    #[test]
    fn a_hostile_answer_is_refused() {
        let bomb = r#"<!DOCTYPE x [<!ENTITY a "aaaaaaaaaa"><!ENTITY b "&a;&a;">]><x>&b;</x>"#;
        assert!(parse(bomb.as_bytes()).is_err());
        assert!(parse(b"<x>&secret;</x>").is_err());
        assert!(parse("<x>".repeat(100).as_bytes()).is_err());
        assert!(parse(format!("<x>{}</x>", "<y/>".repeat(MOST_ELEMENTS)).as_bytes()).is_err());
        assert!(parse(b"<x><y></x>").is_err());
        assert!(parse(b"<html><body>Not found").is_err());
        assert!(parse(b"").is_err() && parse(b"ok").is_err() && parse(&[0xff, 0xfe, b'<']).is_err());
    }
}
