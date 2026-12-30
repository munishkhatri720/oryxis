//! One account: where its requests go, and how they are sent.

use std::collections::{HashMap, HashSet};
use std::convert::Infallible;
use std::net::IpAddr;
use std::pin::{pin, Pin};
use std::sync::{Arc, Mutex, MutexGuard};
use std::task::{Context, Poll};
use std::time::Duration;

use bytes::Bytes;
use http_body::{Body, Frame, SizeHint};
use reqwest::header::HeaderMap;
use reqwest::{Method, Response};
use url::Url;
use zeroize::Zeroizing;

use crate::error::{network, tidy};
use crate::sign::{self, Keys, Pairs};
use crate::{xml, S3Error, Tally};

const CONNECT: Duration = Duration::from_secs(20);
/// CHOSEN: nothing comes or goes for this long, and it is over.
const IDLE: Duration = Duration::from_secs(60);
/// The storage puts a large object together, or copies one.
pub(crate) const LONG_WORK: Duration = Duration::from_secs(600);
/// A page of 1000 names of the greatest length, encoded.
const MOST_ANSWER: usize = 8 * 1024 * 1024;
const TRIES: u32 = 3;

/// What a person types in, or a provider's page says.
#[derive(Clone)]
pub struct Account {
    /// `https://host[:port]`, or `None` for Amazon's own, by the region.
    pub endpoint: Option<String>,
    pub region: String,
    pub access_key: Zeroizing<String>,
    pub secret_key: Zeroizing<String>,
    pub session_token: Option<Zeroizing<String>>,
    /// The bucket stands in the path, not before the host's name.
    pub path_style: bool,
    /// Whether `http://` is accepted: the person agreed to it.
    pub unencrypted: bool,
    /// Whether a new bucket has to name its region.
    pub names_region: bool,
}

pub struct Client {
    pub(crate) account: Account,
    http: reqwest::Client,
    endpoint: Option<Url>,
    /// The regions of the buckets that turned out to be elsewhere.
    regions: Mutex<HashMap<String, String>>,
    /// The uploads in parts that this app has begun and not ended.
    pub(crate) running: Mutex<HashSet<String>>,
}

pub(crate) fn hold<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|p| p.into_inner())
}

#[derive(Clone, Default)]
pub(crate) struct Payload {
    pub data: Bytes,
    /// Told of what left, on top of what was there before.
    pub tally: Option<(Arc<Tally>, u64)>,
}

pub(crate) struct Call<'a> {
    pub method: Method,
    pub bucket: Option<&'a str>,
    pub key: Option<&'a str>,
    pub query: Pairs,
    pub headers: Pairs,
    pub payload: Payload,
    pub patience: Duration,
    /// Whether it does the same when it is sent twice.
    pub again: bool,
}

impl<'a> Call<'a> {
    pub fn new(method: Method, bucket: Option<&'a str>, key: Option<&'a str>) -> Self {
        let again = method != Method::POST;
        Self {
            method, bucket, key, again,
            query: Vec::new(), headers: Vec::new(), payload: Payload::default(), patience: IDLE,
        }
    }

    pub fn get(bucket: &'a str) -> Self {
        Self::new(Method::GET, Some(bucket), None)
    }

    pub fn ask(mut self, name: &str, value: impl Into<String>) -> Self {
        self.query.push((name.into(), value.into()));
        self
    }

    pub fn header(mut self, name: &str, value: impl Into<String>) -> Self {
        self.headers.push((name.into(), value.into()));
        self
    }

    pub fn body(mut self, data: impl Into<Bytes>) -> Self {
        self.payload.data = data.into();
        self
    }

    pub fn patient(mut self) -> Self {
        self.patience = LONG_WORK;
        self
    }
}

/// An answer that was read to its end.
#[derive(Debug)]
pub(crate) struct Reply {
    pub headers: HeaderMap,
    pub body: Vec<u8>,
}

impl Reply {
    pub fn xml(&self) -> Result<xml::Element, S3Error> {
        xml::parse(&self.body)
    }

    pub fn header(&self, name: &str) -> Option<&str> {
        header(&self.headers, name)
    }
}

pub(crate) fn header<'a>(headers: &'a HeaderMap, name: &str) -> Option<&'a str> {
    headers.get(name).and_then(|v| v.to_str().ok()).filter(|v| !v.is_empty())
}

/// Sends `data` in small pieces, and counts them: only so the screen shows
/// an upload move.
struct Counted {
    data: Bytes,
    tally: Arc<Tally>,
}

const PIECE: usize = 32 * 1024;

impl Body for Counted {
    type Data = Bytes;
    type Error = Infallible;

    fn poll_frame(mut self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<Option<Result<Frame<Bytes>, Infallible>>> {
        if self.data.is_empty() {
            return Poll::Ready(None);
        }
        let length = self.data.len().min(PIECE);
        let piece = self.data.split_to(length);
        self.tally.add(0, length as u64);
        Poll::Ready(Some(Ok(Frame::data(piece))))
    }

    fn is_end_stream(&self) -> bool {
        self.data.is_empty()
    }

    fn size_hint(&self) -> SizeHint {
        SizeHint::with_exact(self.data.len() as u64)
    }
}

/// A region as it may stand in a host's name.
fn is_region(text: &str) -> bool {
    (1..=40).contains(&text.len()) && text.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
}

/// Whether `bucket` can be a part of a host's name. With a dot in it, no
/// certificate would fit.
fn fits_host(bucket: &str) -> bool {
    (3..=63).contains(&bucket.len())
        && bucket.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
        && !bucket.starts_with('-')
        && !bucket.ends_with('-')
}

impl Client {
    pub fn new(mut account: Account) -> Result<Self, S3Error> {
        let invalid = |text: &str| S3Error::Invalid(text.into());
        if account.access_key.is_empty() || account.secret_key.is_empty() {
            return Err(invalid("The access key and the secret key are needed"));
        }
        // They go into a header, where such a character ends it.
        let texts = [Some(&account.access_key), account.session_token.as_ref()];
        if texts.into_iter().flatten().any(|t| !t.bytes().all(|b| b.is_ascii_graphic())) {
            return Err(invalid("The access key or the session token has a character that cannot be in one"));
        }
        if account.region.is_empty() && account.endpoint.is_some() {
            // What storage without regions expects.
            account.region = "us-east-1".into();
        }
        if !is_region(&account.region) {
            return Err(invalid("The region is written like eu-central-1"));
        }
        let endpoint = account.endpoint.as_deref().map(|text| {
            let url = Url::parse(text).map_err(|_| invalid("The address is written like https://s3.example.com"))?;
            let is_plain = url.host().is_some()
                && url.path() == "/"
                && url.query().is_none()
                && url.fragment().is_none()
                && url.username().is_empty()
                && url.password().is_none();
            match url.scheme() {
                _ if !is_plain => Err(invalid("The address is only the server's, like https://s3.example.com")),
                "https" => Ok(url),
                "http" if account.unencrypted => Ok(url),
                "http" => Err(invalid("This address is not encrypted, which has to be allowed first")),
                _ => Err(invalid("The address starts with https://")),
            }
        });
        let endpoint = endpoint.transpose()?;
        let http = reqwest::Client::builder()
            .https_only(!account.unencrypted)
            // Followed, a redirect would take the signed request elsewhere.
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(CONNECT)
            .user_agent(concat!("Oryxis/", env!("CARGO_PKG_VERSION")))
            .build()
            .map_err(network)?;
        Ok(Self { account, http, endpoint, regions: Mutex::default(), running: Mutex::default() })
    }

    pub(crate) fn region_of(&self, bucket: Option<&str>) -> String {
        bucket
            .and_then(|b| hold(&self.regions).get(b).cloned())
            .unwrap_or_else(|| self.account.region.clone())
    }

    /// The address without its path, the host as it is signed, and the path.
    fn place(&self, bucket: Option<&str>, key: Option<&str>, region: &str) -> Result<(String, String, String), S3Error> {
        let (scheme, mut host, port) = match &self.endpoint {
            Some(url) => (url.scheme(), url.host_str().unwrap_or_default().to_owned(), url.port()),
            None => {
                let end = if region.starts_with("cn-") { ".cn" } else { "" };
                ("https", format!("s3.{region}.amazonaws.com{end}"), None)
            }
        };
        let mut path = String::from("/");
        if let Some(bucket) = bucket {
            let is_ok = (1..=255).contains(&bucket.len())
                && bucket.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_'))
                && !bucket.bytes().all(|b| b == b'.');
            if !is_ok {
                return Err(S3Error::Invalid("The storage has no bucket of such a name".into()));
            }
            let is_address = host.starts_with('[') || host.parse::<IpAddr>().is_ok();
            if self.account.path_style || is_address || !fits_host(bucket) {
                path = format!("/{bucket}/");
            } else {
                host = format!("{bucket}.{host}");
            }
        }
        path.push_str(&sign::encode(key.unwrap_or_default(), true));
        if let Some(port) = port {
            host = format!("{host}:{port}");
        }
        Ok((format!("{scheme}://{host}"), host, path))
    }

    fn keys<'a>(&'a self, region: &'a str) -> Keys<'a> {
        Keys {
            access: &self.account.access_key,
            secret: &self.account.secret_key,
            token: self.account.session_token.as_deref().map(String::as_str),
            region,
        }
    }

    /// The whole address. One that would arrive as another path is refused:
    /// a name with `..` in it could mean another object by then.
    fn url(base: &str, path: &str, query: &str) -> Result<Url, S3Error> {
        let mark = if query.is_empty() { "" } else { "?" };
        let url = Url::parse(&format!("{base}{path}{mark}{query}"))
            .map_err(|_| S3Error::Invalid("The storage's address cannot be used".into()))?;
        if url.path() != path {
            return Err(S3Error::Invalid(
                "The name has \".\" or \"..\" for a folder, which cannot be asked for over the web".into(),
            ));
        }
        Ok(url)
    }

    async fn once(&self, call: &Call<'_>, region: &str) -> Result<Response, S3Error> {
        let (base, host, path) = self.place(call.bucket, call.key, region)?;
        let url = Self::url(&base, &path, &sign::query_string(&call.query))?;
        let hash = sign::sha256_hex(&call.payload.data);
        let mut headers: Pairs = vec![("host".into(), host), ("x-amz-content-sha256".into(), hash)];
        headers.extend(call.headers.iter().cloned());
        sign::sign(call.method.as_str(), &path, &call.query, &mut headers, &self.keys(region), chrono::Utc::now());

        let mut request = self.http.request(call.method.clone(), url);
        for (name, value) in &headers {
            if name != "host" {
                request = request.header(name, value);
            }
        }
        let data = call.payload.data.clone();
        let tally = call.payload.tally.as_ref().map(|(tally, before)| {
            tally.set(*before);
            Arc::clone(tally)
        });
        request = match &tally {
            Some(tally) => request.body(reqwest::Body::wrap(Counted { data, tally: Arc::clone(tally) })),
            None if data.is_empty() && matches!(call.method, Method::GET | Method::HEAD) => request,
            None => request.body(data),
        };
        // As long as something still leaves, it is only slow.
        let mut sending = pin!(request.send());
        let mut left = 0;
        loop {
            if let Ok(done) = tokio::time::timeout(call.patience, &mut sending).await {
                return done.map_err(network);
            }
            let now = tally.as_ref().map_or(0, |t| t.bytes());
            if now == left {
                return Err(S3Error::Network("The storage does not answer".into()));
            }
            left = now;
        }
    }

    /// Send it, and again when the storage is busy or the bucket turns out
    /// to be in another region. The answer is one that says yes.
    pub(crate) async fn open(&self, call: &Call<'_>) -> Result<Response, S3Error> {
        let mut region = self.region_of(call.bucket);
        let mut has_moved = false;
        let mut tried = 1;
        loop {
            let error = match self.once(call, &region).await {
                Ok(answer) if answer.status().is_success() => return Ok(answer),
                Ok(answer) => {
                    let (error, elsewhere) = refusal(answer).await;
                    if let (Some(bucket), Some(found), false) = (call.bucket, elsewhere, has_moved)
                        && found != region
                        && is_region(&found)
                    {
                        region = found.clone();
                        hold(&self.regions).insert(bucket.to_owned(), found);
                        has_moved = true;
                        continue;
                    }
                    error
                }
                Err(error) => error,
            };
            let is_passing = match &error {
                S3Error::Service { status, .. } => matches!(status, 429 | 503) || (call.again && matches!(status, 500 | 502 | 504)),
                S3Error::Network(text) => call.again && !text.contains("not trusted"),
                _ => false,
            };
            if !is_passing || tried == TRIES {
                return Err(error);
            }
            tokio::time::sleep(Duration::from_millis(400) * 3u32.pow(tried - 1)).await;
            tried += 1;
        }
    }

    pub(crate) async fn send(&self, call: &Call<'_>) -> Result<Reply, S3Error> {
        let answer = self.open(call).await?;
        let headers = answer.headers().clone();
        let body = read(answer, call.patience).await?;
        Ok(Reply { headers, body })
    }

    /// For what may fail after it said yes: putting parts together, and
    /// copies. The error then stands in the body.
    pub(crate) async fn send_and_look(&self, call: &Call<'_>) -> Result<xml::Element, S3Error> {
        let root = self.send(call).await?.xml()?;
        if root.name == "Error" { Err(said(&root, 200)) } else { Ok(root) }
    }

    /// A link that opens the object without a key, for `seconds`.
    pub fn link(&self, bucket: &str, key: &str, seconds: u32) -> Result<String, S3Error> {
        let region = self.region_of(Some(bucket));
        let (base, host, path) = self.place(Some(bucket), Some(key), &region)?;
        let query = sign::presign(&path, &host, &self.keys(&region), seconds, chrono::Utc::now());
        Ok(Self::url(&base, &path, &query)?.into())
    }
}

/// The next piece of a body, or `None` at its end.
pub(crate) async fn chunk(answer: &mut Response, patience: Duration) -> Result<Option<Bytes>, S3Error> {
    match tokio::time::timeout(patience, answer.chunk()).await {
        Ok(chunk) => chunk.map_err(network),
        Err(_) => Err(S3Error::Network("The storage stopped answering".into())),
    }
}

async fn read(mut answer: Response, patience: Duration) -> Result<Vec<u8>, S3Error> {
    let mut body = Vec::new();
    while let Some(chunk) = chunk(&mut answer, patience).await? {
        if body.len() + chunk.len() > MOST_ANSWER {
            return Err(S3Error::Answer("it is too long".into()));
        }
        body.extend_from_slice(&chunk);
    }
    Ok(body)
}

fn said(root: &xml::Element, status: u16) -> S3Error {
    S3Error::Service {
        status,
        code: tidy(root.get("Code").unwrap_or_default()),
        message: tidy(root.get("Message").unwrap_or_default()),
    }
}

/// What an answer that is no yes means, and the region it sends to.
async fn refusal(answer: Response) -> (S3Error, Option<String>) {
    let status = answer.status().as_u16();
    let mut region = header(answer.headers(), "x-amz-bucket-region").map(str::to_owned);
    let body = read(answer, IDLE).await.unwrap_or_default();
    let error = match xml::parse(&body) {
        Ok(root) if root.name == "Error" => {
            region = region.or_else(|| root.get("Region").map(str::to_owned));
            said(&root, status)
        }
        _ if (300..400).contains(&status) => S3Error::Service {
            status,
            code: if region.is_some() { "PermanentRedirect".into() } else { String::new() },
            message: String::new(),
        },
        // An answer to HEAD has no body, and a proxy's has another.
        _ if body.is_empty() || status >= 500 => {
            S3Error::Service { status, code: String::new(), message: String::new() }
        }
        _ => S3Error::Answer(format!("this address does not answer as S3 storage does (HTTP {status})")),
    };
    (error, region)
}

#[cfg(test)]
mod tests {
    use super::*;

    pub(crate) fn account(endpoint: Option<&str>) -> Account {
        Account {
            endpoint: endpoint.map(Into::into),
            region: "eu-central-1".into(),
            access_key: Zeroizing::new("key".into()),
            secret_key: Zeroizing::new("secret".into()),
            session_token: None,
            path_style: false,
            unencrypted: false,
            names_region: true,
        }
    }

    fn link(account: Account, bucket: &str, key: &str) -> String {
        let link = Client::new(account).unwrap().link(bucket, key, 60).unwrap();
        link.split_once('?').unwrap().0.to_owned()
    }

    #[test]
    fn a_bucket_stands_where_the_provider_wants_it() {
        assert_eq!(link(account(None), "photos", "a b.jpg"), "https://photos.s3.eu-central-1.amazonaws.com/a%20b.jpg");
        assert_eq!(link(account(None), "my.photos", "/x//y"), "https://s3.eu-central-1.amazonaws.com/my.photos//x//y");
        let china = Account { region: "cn-north-1".into(), ..account(None) };
        assert_eq!(link(china, "photos", "a"), "https://photos.s3.cn-north-1.amazonaws.com.cn/a");
        let own = account(Some("https://s3.example.com:9000/"));
        assert_eq!(link(own.clone(), "photos", "a"), "https://photos.s3.example.com:9000/a");
        assert_eq!(link(Account { path_style: true, ..own }, "photos", "a"), "https://s3.example.com:9000/photos/a");
        assert_eq!(link(account(Some("https://10.0.0.5")), "photos", "a"), "https://10.0.0.5/photos/a");
    }

    #[test]
    fn a_name_that_means_another_one_is_refused() {
        let client = Client::new(account(None)).unwrap();
        for key in ["../other/secret", "a/../b", "./a", "a/..", "a/./b"] {
            assert!(client.link("photos", key, 60).is_err(), "{key}");
        }
        for key in ["a/..b", "...", "%2e%2e/a", "a?b#c", "a\\b"] {
            assert!(client.link("photos", key, 60).is_ok(), "{key}");
        }
        assert!(client.link("..", "a", 60).is_err() && client.link("a/b", "a", 60).is_err());
    }

    #[test]
    fn an_account_that_cannot_work_says_why() {
        let refused = |account: Account| Client::new(account).err().unwrap().to_string();
        assert!(refused(account(Some("http://10.0.0.5:9000"))).contains("not encrypted"));
        assert!(Client::new(Account { unencrypted: true, ..account(Some("http://10.0.0.5:9000")) }).is_ok());
        assert!(refused(account(Some("https://s3.example.com/bucket"))).contains("only the server's"));
        assert!(refused(account(Some("https://me:pw@s3.example.com"))).contains("only the server's"));
        assert!(refused(account(Some("s3.example.com"))).contains("https://"));
        assert!(refused(Account { region: "eu.evil.com/".into(), ..account(None) }).contains("region"));
        assert!(refused(Account { secret_key: Zeroizing::default(), ..account(None) }).contains("secret key"));
        assert!(refused(Account { access_key: Zeroizing::new("a\r\nb".into()), ..account(None) }).contains("character"));
    }
}
