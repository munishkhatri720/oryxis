/// Why a request did not work, in words for the person: never a key, a
/// signed address or a header.
#[derive(Debug, Clone, thiserror::Error)]
pub enum S3Error {
    /// The storage said no.
    #[error("{}", plain(.code, .message, *.status))]
    Service { status: u16, code: String, message: String },
    /// It is out of reach, or the connection broke.
    #[error("{0}")]
    Network(String),
    /// Something answers there, but not as S3 storage does.
    #[error("The answer cannot be used: {0}")]
    Answer(String),
    #[error("{0}")]
    Invalid(String),
    #[error("{0} is there already")]
    Exists(String),
    /// A file on this device.
    #[error("{0}")]
    File(String),
}

/// CHOSEN: longer than any message seen, shorter than a screen.
const LONGEST_MESSAGE: usize = 300;

/// A server's own words, kept to one line of a size that fits.
pub(crate) fn tidy(text: &str) -> String {
    text.chars().map(|c| if c.is_control() { ' ' } else { c }).take(LONGEST_MESSAGE).collect::<String>().trim().to_owned()
}

fn plain(code: &str, message: &str, status: u16) -> String {
    let known = match code {
        "InvalidAccessKeyId" => "The storage does not know this access key",
        "SignatureDoesNotMatch" => "The secret key does not belong to this access key",
        "AccessDenied" | "AllAccessDisabled" | "UnauthorizedAccess" | "Forbidden" => {
            "The storage does not allow this with your key"
        }
        "AccountProblem" | "NotSignedUp" => "There is a problem with the account: look at the provider's page",
        "ExpiredToken" | "TokenRefreshRequired" | "RequestExpired" => "The session token has run out",
        "InvalidToken" => "The storage does not accept the session token",
        "RequestTimeTooSkewed" => "This phone's clock is wrong: set it to the right time",
        "NoSuchBucket" => "There is no bucket of that name",
        "NoSuchKey" | "NoSuchVersion" => "The object is not there any more",
        "BucketNotEmpty" => "The bucket is not empty",
        "BucketAlreadyExists" => "Somebody has a bucket of that name: names are shared by everyone",
        "BucketAlreadyOwnedByYou" => "You have a bucket of that name",
        "InvalidBucketName" => "The storage does not accept this name for a bucket",
        "TooManyBuckets" => "The account has as many buckets as it may have",
        "PermanentRedirect" | "TemporaryRedirect" | "AuthorizationHeaderMalformed"
        | "IllegalLocationConstraintException" | "InvalidLocationConstraint" | "InvalidRegionName" => {
            "The region is not the right one"
        }
        "InvalidObjectState" => "The object is archived, and has to be restored first at the provider",
        "NotImplemented" | "MethodNotAllowed" => "This storage does not offer that",
        "SlowDown" | "ServiceUnavailable" | "Busy" => "The storage is busy: try again later",
        "InternalError" => "The storage has a problem of its own: try again later",
        "QuotaExceeded" | "XMinioStorageFull" | "StorageFull" => "The storage is full",
        "PreconditionFailed" => "The object changed meanwhile",
        "EntityTooLarge" => "The file is larger than the storage takes",
        "" if status == 403 => "The storage does not allow this with your key",
        "" if status == 404 => "The object is not there",
        "" => return format!("The storage refused it (HTTP {status})"),
        _ => {
            return if message.is_empty() {
                format!("The storage refused it: {code}")
            } else {
                format!("The storage refused it: {message} ({code})")
            };
        }
    };
    known.to_owned()
}

impl S3Error {
    /// The storage's own word for it.
    pub fn code(&self) -> &str {
        match self {
            Self::Service { code, .. } => code,
            _ => "",
        }
    }

    pub(crate) fn status(&self) -> u16 {
        match self {
            Self::Service { status, .. } => *status,
            _ => 0,
        }
    }

    /// Nothing is there, as opposed to: it could not be found out.
    pub fn is_missing(&self) -> bool {
        self.status() == 404 && self.code() != "NoSuchBucket"
    }

    /// Whether the storage does not know such a request at all.
    pub(crate) fn is_not_offered(&self) -> bool {
        matches!(self.status(), 405 | 501) || matches!(self.code(), "NotImplemented" | "MethodNotAllowed" | "InvalidRequest")
    }

    pub fn is_refused(&self) -> bool {
        self.status() == 403 || self.code() == "AccessDenied"
    }
}

/// The whole chain of a failure, without the address: it may be a signed one.
pub(crate) fn network(error: reqwest::Error) -> S3Error {
    let error = error.without_url();
    let mut text = String::new();
    let mut cause: Option<&dyn std::error::Error> = Some(&error);
    while let Some(e) = cause {
        text = e.to_string();
        cause = e.source();
    }
    let lower = text.to_lowercase();
    if lower.contains("certificate") || lower.contains("unknownissuer") {
        return S3Error::Network(format!("The storage's certificate is not trusted: {}", tidy(&text)));
    }
    if error.is_timeout() {
        return S3Error::Network("The storage does not answer".into());
    }
    let what = if error.is_connect() { "The storage cannot be reached" } else { "The connection to the storage broke" };
    S3Error::Network(format!("{what}: {}", tidy(&text)))
}
