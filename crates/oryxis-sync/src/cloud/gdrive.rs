//! Google Drive, in a folder the person sees: `Oryxis` in My Drive, one
//! folder per vault inside it. The `drive.file` permission reaches only
//! what this app made, so a query finds the app's own folders and
//! nothing else of the drive.
//!
//! Drive differs from the other providers in two ways, and the round
//! here is shaped by both.
//!
//! **A name is not unique.** Two devices that sync a new vault at once
//! each make a folder and a snapshot. Every device therefore looks at
//! ALL the copies and agrees on the one that counts: the oldest, then
//! the smallest id, which no later copy can displace. The others are
//! merged like it, and moved to the trash (where Drive keeps them for a
//! while) once what they held is written into the one that counts.
//!
//! **There is no documented conditional write.** The compare-and-swap is
//! made of what there is: the files and their head revisions are looked
//! at again just before the write, and once more after it. Anything else
//! there than expected is a lost write, and the round starts over. What
//! remains is another device's write landing between the last look and
//! ours: ours replaces it, and neither device sees that in this round.
//! Nothing is lost for good, because the other device's vault still
//! holds its own edits: its next round finds a signature that is not its
//! own, merges, and writes again. Until that round, the snapshot lacks
//! those edits.
//!
//! For that the signature must never vouch for a snapshot it does not
//! describe. The two are separate files, so the signature carries the
//! revision of the snapshot it was written for and counts for no other.
//!
//! Never run against a real drive here, the owner's QA.

use std::collections::HashMap;

use serde::Deserialize;
use serde_json::json;

use super::http::{self, Client, transport};
use super::{Account, App, CloudError, LIST_PAGES, MAX_SIGNATURE, MAX_SNAPSHOT, Remote, SIGNATURE_NAME, SNAPSHOT_NAME, Version, Wrote};

/// Only the files this app made. Google counts it as non-sensitive, so
/// the registration needs no review, and it covers the account's name.
const SCOPE: &str = "https://www.googleapis.com/auth/drive.file";

/// The app's folder in My Drive.
const ROOT_FOLDER: &str = "Oryxis";
const FOLDER_TYPE: &str = "application/vnd.google-apps.folder";
/// The signature's private property naming the snapshot revision it was
/// written for.
const DESCRIBES: &str = "snapshot";

/// The largest snapshot sent in one request. CHOSEN below the 5 MB
/// Google gives for a simple or multipart upload; a larger one goes
/// through a resumable session.
const SIMPLE_UPLOAD: usize = 4 * 1024 * 1024;
/// A resumable session's piece. Google wants a multiple of 256 KiB; this
/// size keeps each request well inside the client's time budget.
const CHUNK: usize = 8 * 1024 * 1024;
/// Copies of the snapshot one round reads. CHOSEN: more than two is
/// already rare; the rest wait for the next round instead of filling
/// memory.
const MAX_COPIES: usize = 8;

pub(crate) fn authorization_request(app: &App) -> oryxis_oauth::AuthorizationRequest {
    oryxis_oauth::AuthorizationRequest {
        authorize_url: app.endpoints.authorize.clone(),
        token_url: app.endpoints.token.clone(),
        client_id: app.client_id.clone(),
        client_secret: app.client_secret.clone(),
        scope: Some(SCOPE.to_owned()),
        // A "Desktop app" client takes the loopback address on any port,
        // with nothing to register.
        ports: oryxis_oauth::Ports::Any,
        redirect_host: "127.0.0.1",
        redirect_path: "",
        // A refresh token comes only with offline access, and on a later
        // sign-in only when the person is asked again.
        extra: vec![("access_type", "offline".to_owned()), ("prompt", "consent".to_owned())],
    }
}

/// `value` as a query's string literal.
fn quoted(value: &str) -> String {
    format!("'{}'", value.replace('\\', "\\\\").replace('\'', "\\'"))
}

/// `base/files[/id]` with `params`, everything escaped.
fn address(base: &str, id: Option<&str>, params: &[(&str, &str)]) -> Result<url::Url, CloudError> {
    let bad = |_| CloudError::Service("a bad Google Drive address".into());
    let mut url = url::Url::parse_with_params(&format!("{base}/files"), params).map_err(bad)?;
    if let (Some(id), Ok(mut path)) = (id, url.path_segments_mut()) {
        path.push(id);
    }
    Ok(url)
}

#[derive(Deserialize)]
struct Refusal {
    error: RefusalBody,
}

#[derive(Deserialize)]
struct RefusalBody {
    message: Option<String>,
    #[serde(default)]
    errors: Vec<Reason>,
}

#[derive(Deserialize)]
struct Reason {
    reason: Option<String>,
}

/// What a refused request means. Drive answers 403 for a missing
/// permission, a full drive and too many requests alike: the reason in
/// the body tells them apart.
async fn refused(response: reqwest::Response) -> CloudError {
    let status = response.status();
    match status {
        reqwest::StatusCode::UNAUTHORIZED => return CloudError::Unauthorized,
        reqwest::StatusCode::TOO_MANY_REQUESTS => return CloudError::Busy,
        _ => {}
    }
    let said = http::body(response, 64 * 1024).await.ok().and_then(|bytes| serde_json::from_slice::<Refusal>(&bytes).ok());
    let reason = said.as_ref().and_then(|r| r.error.errors.first()).and_then(|e| e.reason.as_deref()).unwrap_or_default();
    match reason {
        "rateLimitExceeded" | "userRateLimitExceeded" => return CloudError::Busy,
        "storageQuotaExceeded" => return CloudError::Service("the Google account's storage is full".into()),
        // The registration's own fault (the Drive API is not switched on
        // in its project): Google's words say where to fix it.
        "accessNotConfigured" => {}
        _ if status == reqwest::StatusCode::FORBIDDEN => return CloudError::NoAccess,
        _ => {}
    }
    let message: String = said.and_then(|r| r.error.message).unwrap_or_default().chars().take(300).collect();
    CloudError::Service(if message.is_empty() { format!("HTTP {status}") } else { format!("HTTP {status}: {message}") })
}

#[derive(Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
struct File {
    id: String,
    #[serde(default)]
    name: String,
    /// RFC 3339 in UTC, always in one shape: it sorts as text.
    #[serde(default)]
    created_time: String,
    /// Changes with every write of the content.
    head_revision_id: Option<String>,
    #[serde(default)]
    app_properties: HashMap<String, String>,
}

impl File {
    /// A file without one could not be told from its next version, so it
    /// is refused instead of written over blind.
    fn revision(&self) -> Result<&str, CloudError> {
        self.head_revision_id
            .as_deref()
            .filter(|r| !r.is_empty())
            .ok_or_else(|| CloudError::Service("Google Drive did not name the file's revision".into()))
    }
}

/// The order every device agrees on: the oldest first, then the smallest
/// id.
fn settle(files: &mut [File]) {
    files.sort_by(|a, b| (&a.created_time, &a.id).cmp(&(&b.created_time, &b.id)));
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Page {
    #[serde(default)]
    files: Vec<File>,
    next_page_token: Option<String>,
}

/// Everything `query` finds, page by page, settled.
async fn list(client: &Client, bearer: &str, query: &str) -> Result<Vec<File>, CloudError> {
    let mut found = Vec::new();
    let mut token: Option<String> = None;
    for _ in 0..LIST_PAGES {
        let mut params = vec![
            ("q", query),
            ("spaces", "drive"),
            ("pageSize", "1000"),
            ("fields", "nextPageToken,files(id,name,createdTime,headRevisionId,appProperties)"),
        ];
        params.extend(token.as_deref().map(|t| ("pageToken", t)));
        let response =
            client.inner.get(address(&client.api, None, &params)?).bearer_auth(bearer).send().await.map_err(transport)?;
        if !response.status().is_success() {
            return Err(refused(response).await);
        }
        let page: Page = http::json(response).await?;
        found.extend(page.files);
        token = page.next_page_token.filter(|t| !t.is_empty());
        if token.is_none() {
            break;
        }
    }
    settle(&mut found);
    Ok(found)
}

/// The folders in `parent`, only those named `name` when one is given.
async fn folders_in(client: &Client, bearer: &str, parent: &str, name: Option<&str>) -> Result<Vec<File>, CloudError> {
    let mut query = format!("mimeType = {} and {} in parents and trashed = false", quoted(FOLDER_TYPE), quoted(parent));
    if let Some(name) = name {
        query = format!("name = {} and {query}", quoted(name));
    }
    let mut found = list(client, bearer, &query).await?;
    // Compared here too: no page says whether a query folds case.
    found.retain(|f| name.is_none_or(|name| f.name == name));
    Ok(found)
}

/// What a vault's folder holds, every copy of it, each list settled.
struct Found {
    /// The app's folder and the vault's folder a new file goes into.
    root: Option<String>,
    folder: Option<String>,
    snapshots: Vec<File>,
    signatures: Vec<File>,
}

impl Found {
    /// The snapshots and their revisions as one comparable version.
    fn version(&self) -> Result<Version, CloudError> {
        let mut seen = Vec::new();
        for file in &self.snapshots {
            seen.push(format!("{}@{}", file.id, file.revision()?));
        }
        Ok(if seen.is_empty() { Version::Absent } else { Version::Tag(seen.join(" ")) })
    }
}

async fn find(client: &Client, bearer: &str, folder: &str) -> Result<Found, CloudError> {
    let roots = folders_in(client, bearer, "root", Some(ROOT_FOLDER)).await?;
    let mut folders = Vec::new();
    for root in &roots {
        folders.extend(folders_in(client, bearer, &root.id, Some(folder)).await?);
    }
    settle(&mut folders);
    let mut files = Vec::new();
    for folder in &folders {
        let query = format!("mimeType != {} and {} in parents and trashed = false", quoted(FOLDER_TYPE), quoted(&folder.id));
        files.extend(list(client, bearer, &query).await?);
    }
    settle(&mut files);
    let named = |name: &str| files.iter().filter(|f| f.name == name).cloned().collect();
    Ok(Found {
        root: roots.into_iter().next().map(|f| f.id),
        folder: folders.into_iter().next().map(|f| f.id),
        snapshots: named(SNAPSHOT_NAME),
        signatures: named(SIGNATURE_NAME),
    })
}

/// A file's bytes, `None` when it is gone.
async fn download(client: &Client, bearer: &str, id: &str, cap: usize) -> Result<Option<Vec<u8>>, CloudError> {
    let url = address(&client.api, Some(id), &[("alt", "media")])?;
    let response = client.inner.get(url).bearer_auth(bearer).send().await.map_err(transport)?;
    match response.status() {
        reqwest::StatusCode::NOT_FOUND => Ok(None),
        s if s.is_success() => http::body(response, cap).await.map(Some),
        _ => Err(refused(response).await),
    }
}

pub(crate) async fn read(client: &Client, bearer: &str, folder: &str) -> Result<Remote, CloudError> {
    let found = find(client, bearer, folder).await?;
    let version = found.version()?;
    let mut snapshots = Vec::new();
    for file in found.snapshots.iter().take(MAX_COPIES) {
        // Listed a moment ago: another device is at it right now.
        snapshots.push(download(client, bearer, &file.id, MAX_SNAPSHOT).await?.ok_or(CloudError::Busy)?);
    }
    let mut signature = None;
    // Several copies have no signature: the round then writes what they
    // hold together, which settles them into one.
    if let [only] = found.snapshots.as_slice() {
        let revision = only.revision()?;
        if let Some(file) = found.signatures.iter().find(|s| s.app_properties.get(DESCRIBES).is_some_and(|r| r == revision)) {
            signature = download(client, bearer, &file.id, MAX_SIGNATURE)
                .await?
                .map(|bytes| String::from_utf8_lossy(&bytes).trim().to_owned());
        }
    }
    let mut snapshots = snapshots.into_iter();
    Ok(Remote { snapshot: snapshots.next(), copies: snapshots.collect(), signature, version })
}

/// Make a folder, in My Drive itself when `parent` is `None`.
async fn make_folder(client: &Client, bearer: &str, parent: Option<&str>, name: &str) -> Result<String, CloudError> {
    let mut metadata = json!({ "name": name, "mimeType": FOLDER_TYPE });
    if let Some(parent) = parent {
        metadata["parents"] = json!([parent]);
    }
    let response = client
        .inner
        .post(address(&client.api, None, &[("fields", "id")])?)
        .bearer_auth(bearer)
        .json(&metadata)
        .send()
        .await
        .map_err(transport)?;
    if !response.status().is_success() {
        return Err(refused(response).await);
    }
    Ok(http::json::<File>(response).await?.id)
}

/// Where an upload goes: a file already there, or a new one in a folder.
#[derive(Clone, Copy)]
enum Place<'a> {
    File(&'a str),
    New { folder: &'a str, name: &'a str },
}

impl Place<'_> {
    /// The request that sends content of this `kind` (`uploadType`).
    fn request(self, client: &Client, bearer: &str, kind: &str) -> Result<reqwest::RequestBuilder, CloudError> {
        let params = [("uploadType", kind), ("fields", "id,headRevisionId")];
        let request = match self {
            Place::File(id) => client.inner.patch(address(&client.content, Some(id), &params)?),
            Place::New { .. } => client.inner.post(address(&client.content, None, &params)?),
        };
        Ok(request.bearer_auth(bearer))
    }

    /// The metadata that makes the file; nothing for one already there.
    fn metadata(self) -> serde_json::Value {
        match self {
            Place::File(_) => json!({}),
            Place::New { folder, name } => json!({ "name": name, "parents": [folder] }),
        }
    }
}

/// An upload's answer: the file as it is now, `None` when the file or
/// its folder went away meanwhile.
async fn uploaded(response: reqwest::Response) -> Result<Option<File>, CloudError> {
    match response.status() {
        reqwest::StatusCode::NOT_FOUND => Ok(None),
        s if s.is_success() => http::json(response).await.map(Some),
        _ => Err(refused(response).await),
    }
}

/// Metadata and content in one request.
async fn upload_multipart(
    client: &Client,
    bearer: &str,
    place: Place<'_>,
    metadata: serde_json::Value,
    content: &[u8],
) -> Result<Option<File>, CloudError> {
    // Random, so the content cannot hold it.
    let boundary = uuid::Uuid::new_v4().simple().to_string();
    let mut body = format!(
        "--{boundary}\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n{metadata}\r\n\
         --{boundary}\r\nContent-Type: application/octet-stream\r\n\r\n"
    )
    .into_bytes();
    body.extend_from_slice(content);
    body.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());
    let response = place
        .request(client, bearer, "multipart")?
        .header(reqwest::header::CONTENT_TYPE, format!("multipart/related; boundary={boundary}"))
        .body(body)
        .send()
        .await
        .map_err(transport)?;
    uploaded(response).await
}

/// A small snapshot, in one request.
async fn upload_small(client: &Client, bearer: &str, place: Place<'_>, content: Vec<u8>) -> Result<Option<File>, CloudError> {
    if let Place::New { .. } = place {
        return upload_multipart(client, bearer, place, place.metadata(), &content).await;
    }
    let response = place
        .request(client, bearer, "media")?
        .header(reqwest::header::CONTENT_TYPE, "application/octet-stream")
        .body(content)
        .send()
        .await
        .map_err(transport)?;
    uploaded(response).await
}

/// A resumable upload under way. Nothing of it shows in the drive before
/// its last byte arrived.
struct Session<'a> {
    client: &'a Client,
    /// Whoever holds this address can write the file: never logged.
    url: url::Url,
    /// Sent only to Google's own upload address.
    bearer: Option<&'a str>,
    content: &'a [u8],
    sent: usize,
}

impl<'a> Session<'a> {
    /// `None` when the file or its folder went away.
    async fn open(client: &'a Client, bearer: &'a str, place: Place<'_>, content: &'a [u8]) -> Result<Option<Self>, CloudError> {
        let response = place
            .request(client, bearer, "resumable")?
            .header("X-Upload-Content-Type", "application/octet-stream")
            .header("X-Upload-Content-Length", content.len())
            .json(&place.metadata())
            .send()
            .await
            .map_err(transport)?;
        match response.status() {
            reqwest::StatusCode::NOT_FOUND => return Ok(None),
            s if s.is_success() => {}
            _ => return Err(refused(response).await),
        }
        let url = response
            .headers()
            .get(reqwest::header::LOCATION)
            .and_then(|v| v.to_str().ok())
            .and_then(|v| url::Url::parse(v).ok())
            .ok_or_else(|| CloudError::Service("Google Drive gave no upload address".into()))?;
        let ours = url::Url::parse(&client.content).is_ok_and(|content| content.origin() == url.origin());
        Ok(Some(Self { client, url, bearer: ours.then_some(bearer), content, sent: 0 }))
    }

    /// Send the next piece.
    async fn send_piece(&mut self) -> Result<reqwest::Response, CloudError> {
        let end = self.content.len().min(self.sent + CHUNK);
        let mut request = self
            .client
            .inner
            .put(self.url.clone())
            .header(reqwest::header::CONTENT_RANGE, format!("bytes {}-{}/{}", self.sent, end - 1, self.content.len()))
            .body(self.content[self.sent..end].to_vec());
        if let Some(bearer) = self.bearer {
            request = request.bearer_auth(bearer);
        }
        request.send().await.map_err(|e| transport(e.without_url()))
    }

    /// Whether the next piece is the one that completes the file.
    fn at_last(&self) -> bool {
        self.content.len() - self.sent <= CHUNK
    }

    /// Google took a piece, or the part of it its answer names.
    fn advance(&mut self, response: &reqwest::Response) -> Result<(), CloudError> {
        let taken = response
            .headers()
            .get(reqwest::header::RANGE)
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.strip_prefix("bytes=0-")?.parse::<usize>().ok())
            .map_or(0, |last| last.saturating_add(1));
        // No progress, or more than was sent: it would never end.
        if taken <= self.sent || taken > self.content.len() {
            return Err(CloudError::Service("Google Drive stopped taking the upload".into()));
        }
        self.sent = taken;
        Ok(())
    }

    /// Everything but the last piece.
    async fn send_most(&mut self) -> Result<(), CloudError> {
        while !self.at_last() {
            let response = self.send_piece().await?;
            if response.status() != reqwest::StatusCode::PERMANENT_REDIRECT {
                return Err(refused(response).await);
            }
            self.advance(&response)?;
        }
        Ok(())
    }

    /// The last piece, which puts the file in the drive.
    async fn finish(mut self) -> Result<Option<File>, CloudError> {
        loop {
            let response = self.send_piece().await?;
            if response.status() != reqwest::StatusCode::PERMANENT_REDIRECT {
                return uploaded(response).await;
            }
            self.advance(&response)?;
        }
    }
}

/// The revision a file is at, `None` when it is gone.
async fn revision_of(client: &Client, bearer: &str, id: &str) -> Result<Option<String>, CloudError> {
    let url = address(&client.api, Some(id), &[("fields", "id,headRevisionId")])?;
    let response = client.inner.get(url).bearer_auth(bearer).send().await.map_err(transport)?;
    match response.status() {
        reqwest::StatusCode::NOT_FOUND => Ok(None),
        s if s.is_success() => Ok(http::json::<File>(response).await?.head_revision_id),
        _ => Err(refused(response).await),
    }
}

async fn trash(client: &Client, bearer: &str, id: &str) -> Result<(), CloudError> {
    let url = address(&client.api, Some(id), &[("fields", "id")])?;
    let response = client.inner.patch(url).bearer_auth(bearer).json(&json!({ "trashed": true })).send().await.map_err(transport)?;
    match response.status() {
        reqwest::StatusCode::NOT_FOUND => Ok(()),
        s if s.is_success() => Ok(()),
        _ => Err(refused(response).await),
    }
}

pub(crate) async fn write(
    client: &Client,
    bearer: &str,
    folder: &str,
    snapshot: Vec<u8>,
    signature: &str,
    version: &Version,
) -> Result<Wrote, CloudError> {
    let before = find(client, bearer, folder).await?;
    if before.version()? != *version {
        return Ok(Wrote::Conflict);
    }
    let vault_folder = match before.folder.clone() {
        Some(id) => id,
        None => {
            let root = match before.root.clone() {
                Some(id) => id,
                None => make_folder(client, bearer, None, ROOT_FOLDER).await?,
            };
            make_folder(client, bearer, Some(&root), folder).await?
        }
    };
    let place = match before.snapshots.first() {
        Some(file) => Place::File(&file.id),
        None => Place::New { folder: &vault_folder, name: SNAPSHOT_NAME },
    };
    let written = if snapshot.len() <= SIMPLE_UPLOAD {
        upload_small(client, bearer, place, snapshot).await?
    } else {
        let Some(mut session) = Session::open(client, bearer, place, &snapshot).await? else {
            return Ok(Wrote::Conflict);
        };
        session.send_most().await?;
        // The pieces took their time, and only the last one changes the
        // file: this is the moment before the write.
        if find(client, bearer, folder).await?.version()? != *version {
            return Ok(Wrote::Conflict);
        }
        session.finish().await?
    };
    let Some(written) = written else { return Ok(Wrote::Conflict) };
    let revision = written.revision()?;

    // What is there now must be what was written, and no copy may have
    // come up beside it. The file is asked for by its id when the
    // listing does not show it yet: taken for missing, it would be made
    // a second time.
    let after = find(client, bearer, folder).await?;
    let now = match after.snapshots.iter().find(|f| f.id == written.id) {
        Some(file) => file.head_revision_id.clone(),
        None => revision_of(client, bearer, &written.id).await?,
    };
    let newcomer = after.snapshots.iter().any(|f| f.id != written.id && !before.snapshots.iter().any(|b| b.id == f.id));
    if now.as_deref() != Some(revision) || newcomer {
        return Ok(Wrote::Conflict);
    }

    // The copies the read merged are in what was just written. One that
    // changed since is left for the next round.
    for copy in before.snapshots.iter().take(MAX_COPIES).skip(1) {
        let unchanged = after.snapshots.iter().any(|f| f.id == copy.id && f.head_revision_id == copy.head_revision_id);
        if unchanged {
            if let Err(e) = trash(client, bearer, &copy.id).await {
                tracing::warn!("cloud sync: a merged copy stays in Google Drive: {e}");
            }
        }
    }

    // The signature follows the snapshot it describes; a failure costs
    // one extra write on the next round.
    let place = match after.signatures.first() {
        Some(file) => Place::File(&file.id),
        None => Place::New { folder: &vault_folder, name: SIGNATURE_NAME },
    };
    let mut metadata = place.metadata();
    metadata["appProperties"] = json!({ DESCRIBES: revision });
    match upload_multipart(client, bearer, place, metadata, signature.as_bytes()).await {
        Ok(Some(_)) => {}
        Ok(None) => tracing::warn!("cloud sync: Google Drive kept the snapshot but not its signature: its folder is gone"),
        Err(e) => tracing::warn!("cloud sync: Google Drive kept the snapshot but not its signature: {e}"),
    }
    Ok(Wrote::Done)
}

/// The vault folders in the app's folder; two of one name are one vault.
pub(crate) async fn folders(client: &Client, bearer: &str) -> Result<Vec<String>, CloudError> {
    let mut found = Vec::new();
    for root in folders_in(client, bearer, "root", Some(ROOT_FOLDER)).await? {
        found.extend(folders_in(client, bearer, &root.id, None).await?.into_iter().map(|f| f.name));
    }
    Ok(found)
}

#[derive(Deserialize)]
struct About {
    user: User,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct User {
    permission_id: Option<String>,
    email_address: Option<String>,
    display_name: Option<String>,
}

pub(crate) async fn account(client: &Client, bearer: &str) -> Result<Account, CloudError> {
    let response = client
        .inner
        .get(format!("{}/about?fields=user(permissionId,emailAddress,displayName)", client.api))
        .bearer_auth(bearer)
        .send()
        .await
        .map_err(transport)?;
    if !response.status().is_success() {
        return Err(refused(response).await);
    }
    let user = http::json::<About>(response).await?.user;
    let id = user
        .permission_id
        .filter(|id| !id.is_empty())
        .ok_or_else(|| CloudError::Service("Google Drive did not name the account".into()))?;
    let name = user.email_address.or(user.display_name).filter(|n| !n.is_empty()).unwrap_or_else(|| "Google Drive".to_owned());
    Ok(Account { id, name })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_query_string_is_escaped() {
        assert_eq!(quoted("work"), "'work'");
        assert_eq!(quoted(r"a'b\c"), r"'a\'b\\c'");
    }

    #[test]
    fn an_id_stays_one_path_segment() {
        let url = address("https://www.googleapis.com/drive/v3", Some("a/../b?c"), &[("alt", "media")]).unwrap();
        assert_eq!(url.as_str(), "https://www.googleapis.com/drive/v3/files/a%2F..%2Fb%3Fc?alt=media");
    }

    #[tokio::test]
    async fn a_refusal_is_told_by_its_reason() {
        let answer = |status: u16, reason: &str| {
            let body = json!({ "error": { "code": status, "message": "said", "errors": [{ "domain": "global", "reason": reason }] } });
            refused(axum::http::Response::builder().status(status).body(body.to_string()).unwrap().into())
        };
        assert_eq!(answer(401, "authError").await, CloudError::Unauthorized);
        assert_eq!(answer(429, "rateLimitExceeded").await, CloudError::Busy);
        assert_eq!(answer(403, "rateLimitExceeded").await, CloudError::Busy);
        assert_eq!(answer(403, "userRateLimitExceeded").await, CloudError::Busy);
        assert_eq!(answer(403, "insufficientFilePermissions").await, CloudError::NoAccess);
        assert_eq!(answer(403, "storageQuotaExceeded").await, CloudError::Service("the Google account's storage is full".into()));
        let CloudError::Service(said) = answer(403, "accessNotConfigured").await else { panic!("not a service error") };
        assert!(said.ends_with("said"), "{said}");
    }
}
