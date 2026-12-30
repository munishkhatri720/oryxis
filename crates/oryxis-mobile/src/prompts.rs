//! The questions a dial can stop on. The app answers them; an app that
//! cannot (the prompt was dismissed, the screen is gone) answers no.

use std::sync::{Arc, Mutex};

use oryxis_core::models::known_host::KnownHost;
use oryxis_ssh::{HostKeyQuery, HostKeyStatus, KbiQuery, LoginPageQuery, SshEngine};
use oryxis_vault::VaultStore;
use zeroize::Zeroizing;

/// A server key the vault does not vouch for.
#[derive(Debug, Clone, uniffi::Record)]
pub struct HostKeyPrompt {
    pub hostname: String,
    pub port: u16,
    pub key_type: String,
    pub fingerprint: String,
    /// The fingerprint trusted until now, when the key CHANGED: a possible
    /// interception, to be shown as one. `None` is a first connection.
    pub previous_fingerprint: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum HostKeyDecision {
    Reject,
    /// Connect this time and ask again on the next.
    Once,
    /// Connect and pin the key in the vault.
    Trust,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct LoginField {
    pub label: String,
    /// Whether the typed text may be shown (a code) or not (a password).
    pub echo: bool,
}

/// A round of questions from the server: a password, a one-time code.
#[derive(Debug, Clone, uniffi::Record)]
pub struct LoginPrompt {
    /// The host being connected to, by its name in the vault: the rest is
    /// the server's own text, which may claim to be any other.
    pub host: String,
    pub title: String,
    pub instructions: String,
    pub fields: Vec<LoginField>,
}

/// A page in the browser on which the server wants the person to log in
/// (Tailscale SSH in its "check" mode).
#[derive(Debug, Clone, uniffi::Record)]
pub struct LoginPage {
    /// The host being connected to, by its name in the vault.
    pub host: String,
    /// The address of the server that asks: a jump host may.
    pub hostname: String,
    /// `https://`, and opened only by the person's own tap.
    pub url: String,
    /// Whose page it is, taken from the address.
    pub site: String,
    /// The server's own words.
    pub text: String,
}

/// Implemented by the app.
#[uniffi::export(with_foreign)]
#[async_trait::async_trait]
pub trait ConnectPrompts: Send + Sync {
    async fn host_key(&self, prompt: HostKeyPrompt) -> HostKeyDecision;
    /// One answer per field, in order; `None` cancels the login.
    async fn login(&self, prompt: LoginPrompt) -> Option<Vec<String>>;
    /// Show the page until the server lets the person in: this call is
    /// cancelled then. Returning gives up on the login.
    async fn login_page(&self, page: LoginPage);
}

/// Route the engine's questions to `prompts`. The bridges end by
/// themselves: the engine owns the only senders.
pub(crate) fn attach(
    engine: SshEngine,
    vault: Arc<Mutex<VaultStore>>,
    prompts: Arc<dyn ConnectPrompts>,
    host: &str,
) -> SshEngine {
    let host = host.to_owned();
    let (page_tx, page_rx) = tokio::sync::mpsc::channel(1);
    tokio::spawn(show_pages(page_rx, Arc::clone(&prompts), host.clone()));
    let (key_tx, mut key_rx) =
        tokio::sync::mpsc::channel::<(HostKeyQuery, tokio::sync::oneshot::Sender<bool>)>(1);
    let asker = Arc::clone(&prompts);
    tokio::spawn(async move {
        while let Some((query, answer)) = key_rx.recv().await {
            let decision = asker.host_key(prompt_for(&query)).await;
            if decision == HostKeyDecision::Trust {
                pin(&vault, &query);
            }
            let _ = answer.send(decision != HostKeyDecision::Reject);
        }
    });

    let (login_tx, mut login_rx) =
        tokio::sync::mpsc::channel::<(KbiQuery, tokio::sync::oneshot::Sender<Option<Vec<String>>>)>(1);
    tokio::spawn(async move {
        while let Some((query, answer)) = login_rx.recv().await {
            let expected = query.prompts.len();
            if expected > MOST_FIELDS {
                let _ = answer.send(None);
                continue;
            }
            let prompt = LoginPrompt {
                host: host.clone(),
                title: shorten(query.name),
                instructions: shorten(query.instructions),
                fields: query
                    .prompts
                    .into_iter()
                    .map(|p| LoginField { label: shorten(p.prompt), echo: p.echo })
                    .collect(),
            };
            let answers = prompts.login(prompt).await.filter(|a| a.len() == expected);
            let _ = answer.send(answers);
        }
    });

    engine.with_host_key_ask(key_tx).with_kbi_ask(login_tx).with_login_page_ask(page_tx)
}

/// CHOSEN: no login asks for more; a server that does would only fill the
/// screen, and the memory.
const MOST_FIELDS: usize = 16;

/// What a server says, as far as a person would read it.
fn shorten(said: String) -> String {
    if said.chars().count() > 4000 { said.chars().take(4000).collect() } else { said }
}

async fn show_pages(
    mut pages: tokio::sync::mpsc::Receiver<(LoginPageQuery, tokio::sync::oneshot::Sender<()>)>,
    prompts: Arc<dyn ConnectPrompts>,
    host: String,
) {
    while let Some((query, mut answer)) = pages.recv().await {
        // As a browser reads it, which is what the person has to be told.
        let Ok(url) = url::Url::parse(&query.url) else { continue };
        let Some(site) = url.host_str().map(str::to_owned) else { continue };
        if url.scheme() != "https" || !url.username().is_empty() || url.password().is_some() {
            continue;
        }
        let page = LoginPage { host: host.clone(), hostname: query.hostname, url: url.into(), site, text: query.text };
        tokio::select! {
            () = answer.closed() => {}
            () = prompts.login_page(page) => drop(answer),
        }
    }
}

fn prompt_for(query: &HostKeyQuery) -> HostKeyPrompt {
    HostKeyPrompt {
        hostname: query.hostname.clone(),
        port: query.port,
        key_type: query.key_type.clone(),
        fingerprint: query.fingerprint.clone(),
        previous_fingerprint: match &query.status {
            HostKeyStatus::Changed { old_fingerprint, .. } => Some(old_fingerprint.clone()),
            HostKeyStatus::Known | HostKeyStatus::Unknown => None,
        },
    }
}

fn pin(vault: &Mutex<VaultStore>, query: &HostKeyQuery) {
    let host = KnownHost::new(&query.hostname, query.port, &query.key_type, &query.fingerprint);
    let vault = vault.lock().unwrap_or_else(|p| p.into_inner());
    if let Err(e) = vault.save_known_host(&host) {
        // The person said yes to this connection either way; the next one
        // simply asks again.
        tracing::warn!("could not pin the host key: {e}");
    }
}

/// A secret that crossed the interface as a plain `String`, wiped once used.
pub(crate) fn secret(text: String) -> Zeroizing<String> {
    Zeroizing::new(text)
}
