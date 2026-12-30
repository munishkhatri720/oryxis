use oryxis_s3::S3Error;
use oryxis_ssh::SshError;
use oryxis_vault::VaultError;

/// What a call can fail with. The app branches on the variants it can act
/// on (a wrong password, a locked vault); everything else is a text to show.
#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum MobileError {
    #[error("The vault is locked")]
    Locked,
    #[error("Wrong vault password")]
    WrongPassword,
    #[error("The vault password cannot be empty")]
    EmptyPassword,
    #[error("A vault already exists here")]
    AlreadyExists,
    #[error("This key has a passphrase")]
    KeyNeedsPassphrase,
    #[error("Wrong key passphrase")]
    WrongKeyPassphrase,
    #[error("The passphrase does not open this backup")]
    WrongPassphrase,
    /// A cloud service is out of reach; the text names it.
    #[error("{0}")]
    Offline(String),
    #[error("{0} is there already")]
    FileExists(String),
    #[error("Not found: {0}")]
    NotFound(String),
    #[error("{0}")]
    Invalid(String),
    #[error("{0}")]
    Vault(String),
    #[error("{0}")]
    Connection(String),
    #[error("{0}")]
    Backup(String),
    #[error("{0}")]
    Sync(String),
}

impl From<VaultError> for MobileError {
    fn from(e: VaultError) -> Self {
        match e {
            VaultError::Locked => Self::Locked,
            VaultError::InvalidPassword => Self::WrongPassword,
            VaultError::KeyNeedsPassphrase => Self::KeyNeedsPassphrase,
            VaultError::WrongKeyPassphrase => Self::WrongKeyPassphrase,
            VaultError::NotFound(what) => Self::NotFound(what),
            other => Self::Vault(other.to_string()),
        }
    }
}

impl From<S3Error> for MobileError {
    fn from(e: S3Error) -> Self {
        match e {
            S3Error::Exists(key) => Self::FileExists(key.trim_end_matches('/').rsplit('/').next().unwrap_or_default().into()),
            S3Error::Invalid(text) | S3Error::File(text) => Self::Invalid(text),
            other => Self::Connection(other.to_string()),
        }
    }
}

impl From<SshError> for MobileError {
    fn from(e: SshError) -> Self {
        Self::Connection(e.to_string())
    }
}
