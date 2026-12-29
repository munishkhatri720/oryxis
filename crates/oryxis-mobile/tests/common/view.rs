//! A view that reads the screen of a shell as the app does.

use std::time::Duration;

use oryxis_mobile::{ScreenFrame, SessionListener, TerminalSession};

#[derive(Default)]
pub struct View {
    pub updated: tokio::sync::Notify,
    pub closed: tokio::sync::Notify,
    pub recognized: tokio::sync::Notify,
}

impl SessionListener for View {
    fn updated(&self) {
        self.updated.notify_one();
    }

    fn copied(&self, _: String) {}

    fn recognized(&self) {
        self.recognized.notify_one();
    }

    fn closed(&self) {
        self.closed.notify_one();
    }
}

pub fn text_of(frame: &ScreenFrame) -> String {
    frame
        .cells
        .chunks(12)
        .map(|c| char::from_u32(u32::from_le_bytes(c[..4].try_into().unwrap()) & 0x1f_ffff).unwrap())
        .collect::<Vec<_>>()
        .chunks(frame.cols.into())
        .map(|row| row.iter().collect::<String>().trim_end().to_owned() + "\n")
        .collect()
}

/// Read the screen as the app does, whenever told, until `text` is there.
pub async fn wait_for(session: &TerminalSession, view: &View, text: &str) {
    let seen = async {
        while !text_of(&session.frame()).contains(text) {
            view.updated.notified().await;
        }
    };
    if tokio::time::timeout(Duration::from_secs(20), seen).await.is_err() {
        panic!("{text:?} never showed:\n{}", text_of(&session.frame()));
    }
}
