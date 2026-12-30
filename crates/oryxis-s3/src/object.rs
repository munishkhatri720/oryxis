//! What is in a bucket.

use std::collections::BTreeMap;

use base64::prelude::{Engine, BASE64_STANDARD};
use chrono::DateTime;
use md5::{Digest, Md5};
use reqwest::Method;

use crate::client::{Call, Client, Reply};
use crate::error::tidy;
use crate::xml::{self, Element};
use crate::{S3Error, Tally};

/// What the storage deletes in one request.
const BATCH: usize = 1000;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Object {
    pub key: String,
    pub size: u64,
    /// Unix seconds.
    pub modified: Option<i64>,
    pub etag: String,
    /// Empty when the storage does not say.
    pub storage_class: String,
}

/// One page of a folder.
#[derive(Debug, Default)]
pub struct Listing {
    /// The whole prefixes, each with the slash at its end.
    pub folders: Vec<String>,
    pub objects: Vec<Object>,
    /// What to ask for the next page with.
    pub next: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub struct Details {
    pub size: u64,
    pub modified: Option<i64>,
    pub etag: String,
    pub content_type: String,
    pub storage_class: String,
    pub version: Option<String>,
    /// What the storage encrypts it with, in its own word.
    pub encryption: Option<String>,
    /// Cache-Control and the others that a browser reads.
    pub headers: Vec<(String, String)>,
    /// What the owner wrote on it.
    pub metadata: Vec<(String, String)>,
}

/// One that is to be deleted, or one version of it.
pub(crate) type Doomed = (String, Option<String>);

/// How a batch ended, when a part of it was refused.
#[derive(Debug, Default)]
pub(crate) struct Refused {
    pub count: u64,
    pub first: Option<S3Error>,
}

/// An `<ETag>` or header without its quotes.
pub(crate) fn bare(etag: &str) -> String {
    etag.trim().trim_matches('"').to_owned()
}

pub(crate) fn moment(text: Option<&str>) -> Option<i64> {
    let text = text?;
    DateTime::parse_from_rfc3339(text).or_else(|_| DateTime::parse_from_rfc2822(text)).ok().map(|t| t.timestamp())
}

/// Undo the encoding a listing was asked for: a space may be a `+`.
fn decode(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut at = 0;
    while at < bytes.len() {
        let code = bytes.get(at + 1..at + 3).and_then(|h| std::str::from_utf8(h).ok()).and_then(|h| u8::from_str_radix(h, 16).ok());
        match (bytes[at], code) {
            (b'%', Some(byte)) => {
                out.push(byte);
                at += 2;
            }
            (b'+', _) => out.push(b' '),
            (byte, _) => out.push(byte),
        }
        at += 1;
    }
    String::from_utf8(out).unwrap_or_else(|e| String::from_utf8_lossy(e.as_bytes()).into_owned())
}

/// A name in an answer to a request with `encoding-type=url`, which not
/// every storage heeds.
fn name(root: &Element, entry: &Element, field: &str) -> Option<String> {
    let text = entry.child(field)?.text.as_str();
    let is_encoded = root.get("EncodingType").is_some_and(|t| t.eq_ignore_ascii_case("url"));
    Some(if is_encoded { decode(text) } else { text.to_owned() })
}

impl Client {
    /// One page of what begins with `prefix`; with `by_folder`, only up to
    /// the next slash.
    pub async fn list(
        &self,
        bucket: &str,
        prefix: &str,
        by_folder: bool,
        page: Option<&str>,
    ) -> Result<Listing, S3Error> {
        self.list_some(bucket, prefix, by_folder, page, BATCH).await
    }

    async fn list_some(
        &self,
        bucket: &str,
        prefix: &str,
        by_folder: bool,
        page: Option<&str>,
        most: usize,
    ) -> Result<Listing, S3Error> {
        let mut call = Call::get(bucket)
            .ask("list-type", "2")
            .ask("encoding-type", "url")
            .ask("max-keys", most.to_string())
            .ask("prefix", prefix);
        if by_folder {
            call = call.ask("delimiter", "/");
        }
        if let Some(page) = page {
            call = call.ask("continuation-token", page);
        }
        let root = self.send(&call).await?.xml()?;
        if root.name != "ListBucketResult" {
            return Err(S3Error::Answer("it is not a list of objects".into()));
        }
        // Only what was asked for: one page may decide what is deleted.
        let fits = |name: &String| name.starts_with(prefix) && !name.is_empty();
        let folders = root
            .all("CommonPrefixes")
            .filter_map(|e| name(&root, e, "Prefix"))
            .filter(|n| fits(n) && n.len() > prefix.len())
            .collect();
        let objects = root
            .all("Contents")
            .filter_map(|e| {
                Some(Object {
                    key: name(&root, e, "Key").filter(fits)?,
                    size: e.get("Size").and_then(|s| s.trim().parse().ok()).unwrap_or(0),
                    modified: moment(e.get("LastModified")),
                    etag: bare(e.get("ETag").unwrap_or_default()),
                    storage_class: tidy(e.get("StorageClass").unwrap_or_default()),
                })
            })
            .collect();
        let has_more = root.get("IsTruncated").is_some_and(|t| t.trim() == "true");
        let next = root.get("NextContinuationToken").filter(|_| has_more).map(str::to_owned);
        if next.is_some() && next.as_deref() == page {
            return Err(S3Error::Answer("its list has no end".into()));
        }
        if has_more && next.is_none() {
            return Err(S3Error::Answer("its list stops in the middle".into()));
        }
        Ok(Listing { folders, objects, next })
    }

    /// Whether there is an object of this very name.
    pub async fn exists(&self, bucket: &str, key: &str) -> Result<bool, S3Error> {
        match self.head(bucket, key).await {
            Ok(_) => Ok(true),
            Err(e) if e.is_missing() => Ok(false),
            Err(e) => Err(e),
        }
    }

    /// Whether anything begins with `prefix`.
    pub async fn is_used(&self, bucket: &str, prefix: &str) -> Result<bool, S3Error> {
        let page = self.list_some(bucket, prefix, false, None, 1).await?;
        Ok(!page.objects.is_empty())
    }

    pub(crate) async fn head(&self, bucket: &str, key: &str) -> Result<Reply, S3Error> {
        self.send(&Call::new(Method::HEAD, Some(bucket), Some(key))).await
    }

    pub async fn details(&self, bucket: &str, key: &str) -> Result<Details, S3Error> {
        let head = self.head(bucket, key).await?;
        let text = |name: &str| head.header(name).map(tidy);
        let mut metadata = BTreeMap::new();
        for (name, value) in &head.headers {
            if let Some(name) = name.as_str().strip_prefix("x-amz-meta-") {
                metadata.insert(name.to_owned(), tidy(&String::from_utf8_lossy(value.as_bytes())));
            }
        }
        Ok(Details {
            size: head.header("content-length").and_then(|l| l.parse().ok()).unwrap_or(0),
            modified: moment(head.header("last-modified")),
            etag: head.header("etag").map(bare).unwrap_or_default(),
            content_type: text("content-type").unwrap_or_default(),
            storage_class: text("x-amz-storage-class").unwrap_or_else(|| "STANDARD".into()),
            version: text("x-amz-version-id").filter(|v| v != "null"),
            encryption: text("x-amz-server-side-encryption"),
            headers: BROWSER_HEADERS.iter().filter_map(|&n| Some((n.to_owned(), text(n)?))).collect(),
            metadata: metadata.into_iter().take(100).collect(),
        })
    }

    pub async fn tags(&self, bucket: &str, key: &str) -> Result<Vec<(String, String)>, S3Error> {
        let call = Call::new(Method::GET, Some(bucket), Some(key)).ask("tagging", "");
        let root = self.send(&call).await?.xml()?;
        let Some(set) = root.child("TagSet") else { return Ok(Vec::new()) };
        Ok(set
            .all("Tag")
            .take(50)
            .map(|t| (tidy(t.get("Key").unwrap_or_default()), tidy(t.get("Value").unwrap_or_default())))
            .collect())
    }

    /// An empty object with a slash at the end, as the consoles of the
    /// providers make a folder.
    pub async fn make_folder(&self, bucket: &str, prefix: &str) -> Result<(), S3Error> {
        if self.is_used(bucket, prefix).await? {
            return Err(S3Error::Exists(prefix.trim_end_matches('/').to_owned()));
        }
        self.send(&Call::new(Method::PUT, Some(bucket), Some(prefix)).header("content-type", "application/x-directory")).await?;
        Ok(())
    }

    /// Delete these. What is refused is told, and does not keep the others.
    pub async fn delete(&self, bucket: &str, keys: &[String]) -> Result<(), S3Error> {
        let doomed: Vec<Doomed> = keys.iter().map(|k| (k.clone(), None)).collect();
        let mut refused = Refused::default();
        for batch in doomed.chunks(BATCH) {
            self.delete_batch(bucket, batch, &mut refused).await?;
        }
        refused.told()
    }

    pub(crate) async fn delete_batch(&self, bucket: &str, batch: &[Doomed], refused: &mut Refused) -> Result<(), S3Error> {
        let mut body = String::from("<Delete xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Quiet>true</Quiet>");
        // Those that XML has no way to name go one by one.
        let mut alone = Vec::new();
        for (key, version) in batch {
            let Some(key_text) = xml::escape(key) else {
                alone.push((key, version));
                continue;
            };
            body.push_str(&format!("<Object><Key>{key_text}</Key>"));
            if let Some(version) = version.as_deref().and_then(xml::escape) {
                body.push_str(&format!("<VersionId>{version}</VersionId>"));
            }
            body.push_str("</Object>");
        }
        body.push_str("</Delete>");
        if alone.len() < batch.len() {
            let mut call = Call::new(Method::POST, Some(bucket), None)
                .ask("delete", "")
                .header("content-type", "application/xml")
                .header("content-md5", BASE64_STANDARD.encode(Md5::digest(&body)))
                .body(body);
            call.again = true;
            match self.send(&call).await.and_then(|reply| reply.xml()) {
                Ok(root) => {
                    for error in root.all("Error") {
                        refused.add(S3Error::Service {
                            status: 200,
                            code: tidy(error.get("Code").unwrap_or_default()),
                            message: tidy(error.get("Message").unwrap_or_default()),
                        });
                    }
                }
                Err(e) if e.is_not_offered() => alone = batch.iter().map(|(k, v)| (k, v)).collect(),
                Err(e) => return Err(e),
            }
        }
        for (key, version) in alone {
            let mut call = Call::new(Method::DELETE, Some(bucket), Some(key));
            if let Some(version) = version {
                call = call.ask("versionId", version);
            }
            match self.send(&call).await {
                Ok(_) => {}
                Err(e @ S3Error::Network(_)) => return Err(e),
                Err(e) => refused.add(e),
            }
        }
        Ok(())
    }

    /// Delete the folder `prefix` with everything in it.
    pub async fn delete_folder(&self, bucket: &str, prefix: &str, tally: &Tally) -> Result<(), S3Error> {
        if !prefix.ends_with('/') {
            return Err(S3Error::Invalid("This is not a folder".into()));
        }
        tally.reset();
        self.delete_objects_in(bucket, prefix, tally).await
    }

    async fn delete_objects_in(&self, bucket: &str, prefix: &str, tally: &Tally) -> Result<(), S3Error> {
        let mut refused = Refused::default();
        let mut page = None;
        loop {
            let found = self.list(bucket, prefix, false, page.as_deref()).await?;
            let bytes = found.objects.iter().map(|o| o.size).sum();
            let doomed: Vec<Doomed> = found.objects.into_iter().map(|o| (o.key, None)).collect();
            if !doomed.is_empty() {
                self.delete_batch(bucket, &doomed, &mut refused).await?;
                tally.add(doomed.len() as u64, bytes);
            }
            page = found.next;
            if page.is_none() {
                return refused.told();
            }
        }
    }

    /// Delete everything in the bucket, old versions too: nothing brings it
    /// back.
    pub async fn empty_bucket(&self, bucket: &str, tally: &Tally) -> Result<(), S3Error> {
        tally.reset();
        let mut refused = Refused::default();
        let mut from: Option<(String, String)> = None;
        loop {
            let mut call = Call::get(bucket).ask("versions", "").ask("encoding-type", "url").ask("max-keys", "1000");
            if let Some((key, version)) = &from {
                call = call.ask("key-marker", key).ask("version-id-marker", version);
            }
            let root = match self.send(&call).await {
                Ok(reply) => reply.xml()?,
                Err(e) if e.is_not_offered() && from.is_none() => break,
                Err(e) => return Err(e),
            };
            let mut bytes = 0;
            let mut doomed: Vec<Doomed> = Vec::new();
            for entry in root.children.iter().filter(|e| e.name == "Version" || e.name == "DeleteMarker") {
                bytes += entry.get("Size").and_then(|s| s.trim().parse::<u64>().ok()).unwrap_or(0);
                if let Some(key) = name(&root, entry, "Key") {
                    doomed.push((key, entry.get("VersionId").map(str::to_owned)));
                }
            }
            if !doomed.is_empty() {
                self.delete_batch(bucket, &doomed, &mut refused).await?;
                tally.add(doomed.len() as u64, bytes);
            }
            if root.get("IsTruncated").is_none_or(|t| t.trim() != "true") {
                break;
            }
            let next = (
                name(&root, &root, "NextKeyMarker").unwrap_or_default(),
                root.get("NextVersionIdMarker").unwrap_or_default().to_owned(),
            );
            if from.as_ref() == Some(&next) || next.0.is_empty() {
                return Err(S3Error::Answer("its list has no end".into()));
            }
            from = Some(next);
        }
        refused.told()?;
        // For a storage without versions, and what came meanwhile.
        self.delete_objects_in(bucket, "", tally).await
    }
}

/// What a browser is told beside the type, and a copy has to keep.
pub(crate) const BROWSER_HEADERS: [&str; 5] =
    ["cache-control", "content-disposition", "content-encoding", "content-language", "expires"];

impl Refused {
    fn add(&mut self, error: S3Error) {
        self.count += 1;
        self.first.get_or_insert(error);
    }

    pub(crate) fn told(self) -> Result<(), S3Error> {
        match self.first {
            None => Ok(()),
            Some(e) if self.count == 1 => Err(e),
            Some(e) => Err(S3Error::Invalid(format!("{} objects could not be deleted. The first: {e}", self.count))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_listed_name_is_decoded() {
        assert_eq!(decode("a+b%2Bc%25d/%E6%97%A5"), "a b+c%d/日");
        assert_eq!(decode("100%"), "100%");
        assert_eq!(decode("%zz%4"), "%zz%4");
        assert_eq!(decode("%é"), "%é");
    }

    #[test]
    fn both_kinds_of_time_are_read() {
        assert_eq!(moment(Some("2009-10-12T17:50:30.000Z")), Some(1255369830));
        assert_eq!(moment(Some("Mon, 12 Oct 2009 17:50:30 GMT")), Some(1255369830));
        assert_eq!(moment(Some("yesterday")), None);
    }
}
