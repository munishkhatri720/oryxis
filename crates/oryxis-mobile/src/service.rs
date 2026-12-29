//! The services a backup can go to, over `oryxis_sync::cloud::Provider`:
//! which ones this build knows, what a person registers with each, and
//! their failures in words.
//!
//! OneDrive, Dropbox and Google Drive are signed in to through an app
//! registration of the person's own: they type its client id (and the
//! secret, where the service hands one out) into the app.

use oryxis_oauth::{AuthorizationRequest, Ports};
use oryxis_sync::cloud::{self, App, CloudError, Endpoints, Provider};
use serde::{Deserialize, Serialize};
use zeroize::{Zeroize as _, Zeroizing};

use crate::MobileError;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum BackupService {
    GitHub,
    GoogleDrive,
    OneDrive,
    Dropbox,
}

impl BackupService {
    /// In the order the app offers them.
    const ALL: [Self; 4] = [Self::GitHub, Self::GoogleDrive, Self::OneDrive, Self::Dropbox];

    /// The engine's name for it.
    fn token(self) -> &'static str {
        match self {
            Self::GitHub => "github",
            Self::GoogleDrive => "gdrive",
            Self::OneDrive => "onedrive",
            Self::Dropbox => "dropbox",
        }
    }

    pub(crate) fn provider(self) -> Result<Provider, MobileError> {
        Provider::from_token(self.token())
            .ok_or_else(|| MobileError::Invalid("This version of the app does not know this service".into()))
    }

    pub(crate) fn of(provider: Provider) -> Result<Self, MobileError> {
        Self::ALL
            .into_iter()
            .find(|service| service.token() == provider.token())
            .ok_or_else(|| MobileError::Invalid(format!("This app does not back up to {}", provider.name())))
    }
}

/// The services this build can back up to.
#[uniffi::export]
pub fn backup_services() -> Vec<BackupService> {
    BackupService::ALL.into_iter().filter(|service| service.provider().is_ok()).collect()
}

/// The redirect address to register with `service`, exactly as written;
/// `None` where there is nothing to register.
#[uniffi::export]
pub fn redirect_address(service: BackupService) -> Option<String> {
    // A "Desktop app" client at Google takes the loopback address as is.
    if service == BackupService::GoogleDrive {
        return None;
    }
    let request = browser_request(&app(service.provider().ok()?, String::new(), None))?;
    let port = match request.ports {
        Ports::Any => String::new(),
        Ports::OneOf(ports) => format!(":{}", ports.first()?),
    };
    Some(format!("http://{}{port}{}", request.redirect_host, request.redirect_path))
}

/// The engine's sign-in request, `None` where no browser is involved.
///
/// Where the port is part of the registered address the engine knows a
/// few, in case one is taken. Here it is the first one only: the person
/// registers one address, and on a phone nothing else listens there.
pub(crate) fn browser_request(app: &App) -> Option<AuthorizationRequest> {
    let mut request = cloud::authorization_request(app)?;
    if let Ports::OneOf(ports) = request.ports {
        request.ports = Ports::OneOf(&ports[..ports.len().min(1)]);
    }
    Some(request)
}

pub(crate) fn app(provider: Provider, client_id: String, client_secret: Option<String>) -> App {
    #[allow(unused_mut)]
    let mut endpoints = Endpoints::of(provider);
    // The tests play the service on this machine. Never in a release build.
    #[cfg(debug_assertions)]
    if let Ok(played) = std::env::var(format!("ORYXIS_TEST_{}", provider.token().to_uppercase())) {
        endpoints.authorize = format!("{played}/authorize");
        endpoints.token = format!("{played}/token");
        endpoints.api = played.clone();
        endpoints.content = played;
    }
    App { provider, client_id, client_secret, slug: None, endpoints }
}

/// The person's app registration, as the vault keeps it: in the sealed
/// row of the grant it was given for. That row never leaves the device,
/// and the engine passes over what it does not know in it.
#[derive(Default, Serialize, Deserialize)]
struct Registration {
    #[serde(default)]
    client_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    client_secret: Option<String>,
}

impl Drop for Registration {
    fn drop(&mut self) {
        self.client_secret.zeroize();
    }
}

/// What to seal for `grant`, a JSON object: it and the registration of
/// `app` as one. A GitHub token has no registration and stays as it is.
pub(crate) fn with_registration(grant: &str, app: &App) -> Zeroizing<String> {
    let registration = Registration { client_id: app.client_id.clone(), client_secret: app.client_secret.clone() };
    let json = Zeroizing::new(serde_json::to_string(&registration).unwrap_or_default());
    Zeroizing::new(match (grant.strip_suffix('}'), json.strip_prefix('{')) {
        (Some(grant), Some(more)) if !registration.client_id.is_empty() => format!("{grant},{more}"),
        _ => grant.to_owned(),
    })
}

/// The app a sealed row was given for.
pub(crate) fn registered_app(provider: Provider, sealed: &str) -> App {
    let mut registration: Registration = serde_json::from_str(sealed).unwrap_or_default();
    app(provider, std::mem::take(&mut registration.client_id), registration.client_secret.take())
}

fn offline(provider: Provider, cause: &str) -> MobileError {
    let name = provider.name();
    MobileError::Offline(format!("{name} cannot be reached. Check your internet connection. ({cause})"))
}

/// OAuth's codes for an app registration that does not work.
fn bad_registration(code: &str) -> bool {
    matches!(code, "invalid_client" | "unauthorized_client")
}

fn check_registration(provider: Provider) -> String {
    format!(
        "{} does not accept the client ID or its secret. Compare them with the app you registered there.",
        provider.name()
    )
}

/// A failed request or round, in words.
pub(crate) fn describe(provider: Provider, error: CloudError) -> MobileError {
    let name = provider.name();
    let github = provider == Provider::GitHub;
    MobileError::Backup(match error {
        CloudError::NotConnected | CloudError::SignInAgain | CloudError::Unauthorized if github => {
            "GitHub does not accept the token. It may have expired: connect again with a new one.".into()
        }
        CloudError::NotConnected | CloudError::SignInAgain | CloudError::Unauthorized => {
            format!("{name} does not accept the sign-in any more. Sign in again.")
        }
        CloudError::Network(cause) => return offline(provider, &cause),
        CloudError::NoAccess if github => {
            "The token does not reach this repository, or may not write to it. \
             It needs the permission Contents: Read and write."
                .into()
        }
        CloudError::NoAccess => format!(
            "{name} does not let the app use its own folder. \
             Check the permissions of the app you registered there, then sign in again."
        ),
        CloudError::Busy => "Another device is writing the backup. It will be tried again.".into(),
        CloudError::Service(text) if bad_registration(text.split(':').next().unwrap_or_default()) => {
            check_registration(provider)
        }
        CloudError::Service(text) => format!("{name} refused: {text}"),
        CloudError::Sync(text) | CloudError::Save(text) => text,
    })
}

/// A failed sign-in, in words.
pub(crate) fn describe_sign_in(provider: Provider, error: oryxis_oauth::Error) -> MobileError {
    use oryxis_oauth::Error;
    let name = provider.name();
    MobileError::Backup(match error {
        Error::Network(cause) => return offline(provider, &cause),
        Error::TimedOut => "The sign-in did not finish in time. Try again.".into(),
        Error::Refused { code, .. } if code == "access_denied" => {
            format!("The access to {name} was not allowed in the browser")
        }
        Error::Refused { code, .. } if bad_registration(&code) => check_registration(provider),
        refused @ Error::Refused { .. } => format!("{name} refused the sign-in: {refused}"),
        Error::Other(text) => format!("The sign-in did not work: {text}"),
    })
}

#[cfg(test)]
mod tests {
    use oryxis_sync::cloud::Grant;

    use super::*;

    #[test]
    fn a_registration_travels_in_the_sealed_row() {
        let theirs = app(Provider::Dropbox, "an \"id\"".into(), Some("a secret".into()));
        let grant = r#"{"refresh_token":"rt"}"#;
        let sealed = with_registration(grant, &theirs);
        let back = registered_app(Provider::Dropbox, &sealed);
        assert_eq!((back.client_id, back.client_secret), (theirs.client_id, theirs.client_secret));
        assert_eq!(Grant::from_stored(&sealed).unwrap().stored().as_str(), grant);

        let github = app(Provider::GitHub, String::new(), None);
        assert_eq!(with_registration(r#"{"access_token":"t"}"#, &github).as_str(), r#"{"access_token":"t"}"#);
    }

    #[test]
    fn the_address_to_register_is_the_one_used() {
        assert_eq!(redirect_address(BackupService::GitHub), None);
        assert_eq!(redirect_address(BackupService::OneDrive).as_deref(), Some("http://localhost"));
        assert_eq!(redirect_address(BackupService::Dropbox).as_deref(), Some("http://localhost:53417/"));
        assert_eq!(redirect_address(BackupService::GoogleDrive), None);
    }

    #[test]
    fn errors_name_their_service() {
        for provider in Provider::ALL {
            for error in [
                CloudError::SignInAgain,
                CloudError::Network("no route".into()),
                CloudError::Service("invalid_client: unknown".into()),
                CloudError::Service("HTTP 500".into()),
            ] {
                let text = describe(provider, error).to_string();
                assert!(text.contains(provider.name()), "{text}");
                assert!(provider == Provider::GitHub || !text.contains("GitHub"), "{text}");
            }
        }
    }
}
