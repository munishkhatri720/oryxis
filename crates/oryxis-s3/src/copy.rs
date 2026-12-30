//! Copies that the storage makes by itself: nothing goes through the phone.

use std::sync::Arc;

use reqwest::Method;
use tokio::runtime::Handle;
use tokio::task::JoinSet;

use crate::client::{header, hold, Call, Client};
use crate::object::{bare, Doomed, Refused, BROWSER_HEADERS};
use crate::sign::{encode, Pairs};
use crate::{S3Error, Tally};

/// The largest object that is copied in one request, everywhere.
const MOST_AT_ONCE: u64 = 5 * 1024 * 1024 * 1024;
/// CHOSEN: with 10,000 parts, enough for the largest object there is.
const PART: u64 = 512 * 1024 * 1024;
/// CHOSEN: each is a request of its own, and mostly waiting.
const AT_A_TIME: usize = 8;

/// An object, by its bucket and key.
type Place<'a> = (&'a str, &'a str);

/// `call` with its content from `from`, for as long as that is what it was.
fn taking<'a>(call: Call<'a>, (bucket, key): Place<'_>, etag: &str) -> Call<'a> {
    let call = call.patient().header("x-amz-copy-source", format!("/{bucket}/{}", encode(key, true)));
    if etag.is_empty() { call } else { call.header("x-amz-copy-source-if-match", format!("\"{etag}\"")) }
}

impl Client {
    /// Copy one object, with its type, its metadata and its storage class.
    /// One that is at `to` already is an error, unless it is to be replaced.
    pub async fn copy(self: &Arc<Self>, from: Place<'_>, to: Place<'_>, replace: bool) -> Result<(), S3Error> {
        if from == to {
            return Err(S3Error::Invalid("This is the same place".into()));
        }
        if !replace && self.exists(to.0, to.1).await? {
            return Err(S3Error::Exists(to.1.to_owned()));
        }
        self.copy_with(from, to, None, MOST_AT_ONCE, PART).await
    }

    /// Copy, then delete the original.
    pub async fn rename(self: &Arc<Self>, from: Place<'_>, to: Place<'_>, replace: bool) -> Result<(), S3Error> {
        self.copy(from, to, replace).await?;
        self.delete(from.0, &[from.1.to_owned()]).await
    }

    /// Give the object another type. S3 only knows this as a copy onto
    /// itself.
    pub async fn set_type(self: &Arc<Self>, bucket: &str, key: &str, content_type: &str) -> Result<(), S3Error> {
        let content_type = content_type.trim();
        let is_ok = content_type.contains('/') && content_type.len() <= 200 && content_type.bytes().all(|b| (b' '..=b'~').contains(&b));
        if !is_ok {
            return Err(S3Error::Invalid("A type is written like image/png".into()));
        }
        self.copy_with((bucket, key), (bucket, key), Some(content_type), MOST_AT_ONCE, PART).await
    }

    /// `at_once` and `part` are parameters for the tests.
    pub(crate) async fn copy_with(
        self: &Arc<Self>,
        from: Place<'_>,
        to: Place<'_>,
        content_type: Option<&str>,
        at_once: u64,
        part: u64,
    ) -> Result<(), S3Error> {
        let head = self.head(from.0, from.1).await?;
        let size: u64 = head.header("content-length").and_then(|l| l.parse().ok()).unwrap_or(0);
        let etag = head.header("etag").map(bare).unwrap_or_default();
        // Left out, a copy would land in the standard class.
        let class = head.header("x-amz-storage-class").filter(|c| *c != "STANDARD").map(str::to_owned);
        // What a request has to say when the storage does not take it over.
        let mut described: Pairs = Vec::new();
        for (name, value) in &head.headers {
            let name = name.as_str();
            if name.starts_with("x-amz-meta-") || BROWSER_HEADERS.contains(&name) {
                let value = value.to_str().map_err(|_| S3Error::Invalid("The object's metadata cannot be copied".into()))?;
                described.push((name.to_owned(), value.to_owned()));
            }
        }
        if let Some(kind) = content_type.or(header(&head.headers, "content-type")) {
            described.push(("content-type".into(), kind.to_owned()));
        }

        if size <= at_once {
            let mut call = taking(Call::new(Method::PUT, Some(to.0), Some(to.1)), from, &etag);
            if content_type.is_some() {
                call = call.header("x-amz-metadata-directive", "REPLACE");
                call.headers.append(&mut described);
            }
            if let Some(class) = class {
                call = call.header("x-amz-storage-class", class);
            }
            self.send_and_look(&call).await?;
            return Ok(());
        }

        let mut begin = Call::new(Method::POST, Some(to.0), Some(to.1)).ask("uploads", "");
        begin.headers = described;
        if let Some(class) = class {
            begin = begin.header("x-amz-storage-class", class);
        }
        if let Ok(tags) = self.tags(from.0, from.1).await
            && !tags.is_empty()
        {
            let text = tags.iter().map(|(k, v)| format!("{}={}", encode(k, false), encode(v, false))).collect::<Vec<_>>();
            begin = begin.header("x-amz-tagging", text.join("&"));
        }
        let id = self.begin_parts(&begin).await?;
        let leftover = Leftover {
            client: Arc::clone(self),
            runtime: Handle::current(),
            place: Some((to.0.to_owned(), to.1.to_owned(), id.clone())),
        };
        let mut done = Vec::new();
        let mut at = 0;
        while at < size {
            let end = (at + part).min(size);
            let call = taking(Call::new(Method::PUT, Some(to.0), Some(to.1)), from, &etag)
                .header("x-amz-copy-source-range", format!("bytes={at}-{}", end - 1))
                .ask("partNumber", (done.len() + 1).to_string())
                .ask("uploadId", &id);
            let root = self.send_and_look(&call).await?;
            let etag = root.get("ETag").ok_or_else(|| S3Error::Answer("a part was copied without a tag".into()))?;
            done.push((done.len() as u32 + 1, bare(etag)));
            at = end;
        }
        self.complete(to.0, to.1, &id, &done).await?;
        leftover.keep();
        Ok(())
    }

    /// Copy or move the folder `from` (a prefix with its slash) to `to`.
    /// Called again after a failure, a move goes on with what is left.
    pub async fn copy_folder(
        self: &Arc<Self>,
        from: Place<'_>,
        to: Place<'_>,
        moving: bool,
        tally: &Tally,
    ) -> Result<(), S3Error> {
        if !from.1.ends_with('/') || !to.1.ends_with('/') {
            return Err(S3Error::Invalid("This is not a folder".into()));
        }
        if from.0 == to.0 && to.1.starts_with(from.1) {
            return Err(S3Error::Invalid("A folder cannot go into itself".into()));
        }
        tally.reset();
        let mut page = None;
        let mut refused = Refused::default();
        loop {
            let found = self.list(from.0, from.1, false, page.as_deref()).await?;
            let mut waiting = found.objects.iter();
            let mut copies = JoinSet::new();
            loop {
                while copies.len() < AT_A_TIME
                    && let Some(object) = waiting.next()
                {
                    let client = Arc::clone(self);
                    // Each keeps the rest of its name under the new prefix.
                    let rest = object.key.strip_prefix(from.1).unwrap_or_default();
                    let target = (to.0.to_owned(), format!("{}{rest}", to.1));
                    let original = (from.0.to_owned(), object.key.clone());
                    let size = object.size;
                    copies.spawn(async move {
                        let place = (target.0.as_str(), target.1.as_str());
                        client.copy((&original.0, &original.1), place, true).await.map(|()| size)
                    });
                }
                match copies.join_next().await {
                    // Dropped with an error, the set ends the others.
                    Some(done) => tally.add(1, done.map_err(|e| S3Error::Answer(e.to_string()))??),
                    None => break,
                }
            }
            if moving {
                // Only now that each of them is there.
                let doomed: Vec<Doomed> = found.objects.into_iter().map(|o| (o.key, None)).collect();
                if !doomed.is_empty() {
                    self.delete_batch(from.0, &doomed, &mut refused).await?;
                }
            }
            page = found.next;
            if page.is_none() {
                return refused.told();
            }
        }
    }
}

/// Takes the parts of a copy away when it failed or nobody waits for it any
/// more: they would cost storage, and no list shows them.
struct Leftover {
    client: Arc<Client>,
    /// A future that is given up is dropped outside of it.
    runtime: Handle,
    place: Option<(String, String, String)>,
}

impl Leftover {
    fn keep(mut self) {
        if let Some((_, _, id)) = self.place.take() {
            hold(&self.client.running).remove(&id);
        }
    }
}

impl Drop for Leftover {
    fn drop(&mut self) {
        let Some((bucket, key, id)) = self.place.take() else { return };
        let client = Arc::clone(&self.client);
        self.runtime.spawn(async move { client.abort(&bucket, &key, &id).await });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Account;
    use zeroize::Zeroizing;

    /// Against the server of `tests/against_minio.rs`: only here can the
    /// size of a part be one that a test has time for.
    #[tokio::test]
    #[ignore = "needs a MinIO at ORYXIS_TEST_S3"]
    async fn a_large_object_is_copied_in_parts_and_stays_what_it_was() {
        let account = Account {
            endpoint: Some(std::env::var("ORYXIS_TEST_S3").unwrap()),
            region: "us-east-1".into(),
            access_key: Zeroizing::new("minioadmin".into()),
            secret_key: Zeroizing::new("minioadmin".into()),
            session_token: None,
            path_style: true,
            unencrypted: true,
            names_region: false,
        };
        let client = Arc::new(Client::new(account).unwrap());
        let bucket = format!("in-parts-{}", chrono::Utc::now().timestamp_micros());
        client.create_bucket(&bucket).await.unwrap();
        let data: Vec<u8> = (0..12 * 1024 * 1024u32).map(|i| (i % 251) as u8).collect();
        let call = Call::new(Method::PUT, Some(&bucket), Some("a b/large"))
            .header("content-type", "image/x-test")
            .header("cache-control", "max-age=5")
            .header("x-amz-meta-owner", "me")
            .header("x-amz-tagging", "team=a%20b")
            .body(data.clone());
        client.send(&call).await.unwrap();
        const MIB: u64 = 1024 * 1024;
        client.copy_with((&bucket, "a b/large"), (&bucket, "copy+1"), None, MIB, 5 * MIB).await.unwrap();
        let copy = client.details(&bucket, "copy+1").await.unwrap();
        assert!(copy.etag.ends_with("-3"), "{copy:?}");
        assert_eq!((copy.size, copy.content_type.as_str()), (data.len() as u64, "image/x-test"));
        assert_eq!(copy.metadata, [("owner".to_owned(), "me".to_owned())]);
        assert_eq!(copy.headers, [("cache-control".to_owned(), "max-age=5".to_owned())]);
        assert_eq!(client.tags(&bucket, "copy+1").await.unwrap(), [("team".to_owned(), "a b".to_owned())]);
        assert_eq!(client.send(&Call::new(Method::GET, Some(&bucket), Some("copy+1"))).await.unwrap_err().to_string(), "The answer cannot be used: it is too long");

        // Given up in the middle, it leaves no parts.
        let copying = client.copy_with((&bucket, "a b/large"), (&bucket, "never"), None, MIB, 5 * MIB);
        let _ = tokio::time::timeout(std::time::Duration::from_millis(12), copying).await;
        tokio::time::sleep(std::time::Duration::from_secs(1)).await;
        assert_eq!(client.unfinished(&bucket).await.unwrap().count, 0);
        client.empty_bucket(&bucket, &Tally::default()).await.unwrap();
        client.delete_bucket(&bucket).await.unwrap();
    }
}
