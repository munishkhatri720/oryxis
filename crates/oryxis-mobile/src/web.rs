//! Questions to a web service whose answers are only read: bounded, over
//! https, and never followed to another host with what was sent along.

use std::time::Duration;

use reqwest::{Client, RequestBuilder, StatusCode};

use crate::MobileError;

/// CHOSEN: a phone on a bad network is slow, not silent.
const TIMEOUT: Duration = Duration::from_secs(30);

/// Where a service is, and whether a test plays it on this machine.
pub(crate) struct Service {
    /// As a person knows it.
    pub name: &'static str,
    pub base: String,
    played: bool,
}

impl Service {
    /// `variable` names the environment variable with which the tests put
    /// their own server in its place. Never in a release build.
    pub fn at(name: &'static str, base: &str, variable: &str) -> Self {
        #[cfg(debug_assertions)]
        if let Ok(base) = std::env::var(variable) {
            return Self { name, base, played: true };
        }
        let _ = variable;
        Self { name, base: base.to_owned(), played: false }
    }

    pub fn client(&self) -> Result<Client, MobileError> {
        Client::builder()
            .https_only(!self.played)
            .redirect(reqwest::redirect::Policy::none())
            .timeout(TIMEOUT)
            // GitHub refuses a request without one.
            .user_agent(concat!("Oryxis/", env!("CARGO_PKG_VERSION")))
            .build()
            .map_err(|e| MobileError::Offline(format!("The HTTPS client: {e}")))
    }

    /// Send it, and read at most `limit` bytes of the answer.
    pub async fn ask(&self, request: RequestBuilder, limit: usize) -> Result<(StatusCode, Vec<u8>), MobileError> {
        // Without the address: a query may hold what the person typed.
        let offline = |e: reqwest::Error| {
            let e = e.without_url();
            let cause = std::error::Error::source(&e).map(ToString::to_string).unwrap_or_else(|| e.to_string());
            MobileError::Offline(format!(
                "{} cannot be reached. Check your internet connection. ({cause})",
                self.name
            ))
        };
        let mut answer = request.send().await.map_err(offline)?;
        let mut body = Vec::new();
        while let Some(part) = answer.chunk().await.map_err(offline)? {
            if body.len() + part.len() > limit {
                return Err(MobileError::Invalid(format!("{} sent more than this app reads", self.name)));
            }
            body.extend_from_slice(&part);
        }
        Ok((answer.status(), body))
    }
}

/// Text from outside, for one line of a screen.
pub(crate) fn line(text: &str, most: usize) -> String {
    text.chars().filter(|c| !c.is_control()).take(most).collect::<String>().trim().to_owned()
}
