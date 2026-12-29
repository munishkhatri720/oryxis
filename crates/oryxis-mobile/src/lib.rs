//! The Oryxis engine for the Android app.
//!
//! Everything here is glue: the vault, the crypto and the SSH engine are
//! the same crates the desktop runs, so a vault, a pinned host key or a
//! synced host means the same thing on both. UniFFI writes the Kotlin
//! side from the types exported here.

mod dial;
mod error;
mod library;
mod prompts;
mod session;
mod terminal;
mod vault;

pub use error::MobileError;
pub use library::{Identity, IdentityDraft, Key, KeyKind, KnownServer, Snippet, SnippetDraft};
pub use prompts::{ConnectPrompts, HostKeyDecision, HostKeyPrompt, LoginField, LoginPrompt};
pub use session::{CommandResult, SessionListener, TerminalSession};
pub use terminal::{
    CombiningMark, KeyModifiers, ScreenCursor, ScreenCursorShape, ScreenFrame, TerminalKey,
};
pub use vault::{Host, HostAuth, HostDraft, MobileVault};

uniffi::setup_scaffolding!();
