//! Signing in to a service in the phone's own browser.
//!
//! The app listens on a port of the phone, the browser opens the
//! service's page, and the service sends the browser back to that port
//! with a code, which only this process can trade for access (PKCE,
//! `oryxis_oauth`). No server of ours is involved.

use std::sync::{Arc, Mutex};

use oryxis_oauth::{Page, PendingSignIn};
use oryxis_sync::cloud::{self, App, Grant, Place};

use crate::service::{app, browser_request, describe, describe_sign_in};
use crate::{sync, BackupAccount, BackupService, MobileError};

/// One sign-in under way. The port is open until it finishes or is
/// dropped.
#[derive(uniffi::Object)]
pub struct BrowserSignIn {
    app: App,
    page: String,
    shown: Page,
    /// Taken by the one `finish`.
    pending: Mutex<Option<PendingSignIn>>,
}

/// A client id or secret as pasted.
fn pasted(text: &str) -> Option<String> {
    let text = text.trim();
    (!text.is_empty() && text.bytes().all(|b| b.is_ascii_graphic())).then(|| text.to_owned())
}

#[uniffi::export(async_runtime = "tokio")]
impl BrowserSignIn {
    /// Open the port. `done` and `failed` are what the page says that the
    /// browser shows at the end.
    #[uniffi::constructor]
    pub async fn start(
        service: BackupService,
        client_id: String,
        client_secret: Option<String>,
        done: String,
        failed: String,
    ) -> Result<Arc<Self>, MobileError> {
        sync::tls();
        let provider = service.provider()?;
        let client_id =
            pasted(&client_id).ok_or_else(|| MobileError::Invalid("This is not a client ID".into()))?;
        let client_secret = client_secret
            .map(zeroize::Zeroizing::new)
            .filter(|secret| !secret.trim().is_empty())
            .map(|secret| pasted(&secret).ok_or_else(|| MobileError::Invalid("This is not a client secret".into())))
            .transpose()?;
        let app = app(provider, client_id, client_secret);
        let request = browser_request(&app)
            .ok_or_else(|| MobileError::Invalid(format!("{} has no sign-in in the browser", provider.name())))?;
        // Nothing but the port can fail here.
        let pending = request.begin().await.map_err(|e| {
            MobileError::Backup(format!("Another sign-in is still open. Close it and try again. ({e})"))
        })?;
        Ok(Arc::new(Self {
            app,
            page: pending.url().to_owned(),
            shown: Page { done, failed },
            pending: Mutex::new(Some(pending)),
        }))
    }

    /// Wait for the person to finish in the browser, ten minutes at most.
    /// Once: a sign-in that failed is started again.
    pub async fn finish(&self) -> Result<Arc<BackupAccount>, MobileError> {
        let provider = self.app.provider;
        let pending = self.pending.lock().unwrap_or_else(|p| p.into_inner()).take();
        let pending = pending.ok_or_else(|| MobileError::Invalid("This sign-in is over. Start a new one.".into()))?;
        let extra: Vec<(&str, &str)> =
            self.app.client_secret.as_deref().map(|secret| ("client_secret", secret)).into_iter().collect();
        let tokens = pending.finish_with(&self.shown, &extra).await.map_err(|e| describe_sign_in(provider, e))?;
        if tokens.refresh_token.is_none() && tokens.expires_in.is_some() {
            // It would back up for an hour and then stop.
            return Err(MobileError::Backup(format!(
                "{0} gave access for a short time only. Remove this app's access in your {0} account, then sign in again.",
                provider.name()
            )));
        }
        let id_token = tokens.id_token.as_deref().map(String::as_str);
        let account =
            cloud::account(&self.app, &tokens.access_token, id_token).await.map_err(|e| describe(provider, e))?;
        let grant = Arc::new(Mutex::new(Some(Grant::from_tokens(tokens))));
        BackupAccount::open(self.app.clone(), grant, account, Place::AppFolder).await
    }
}

#[uniffi::export]
impl BrowserSignIn {
    /// The address to open in the browser.
    pub fn page(&self) -> String {
        self.page.clone()
    }
}
