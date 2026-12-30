//! Uploads. A large file goes in parts: after a failure only what is missing
//! is sent again, and one that is given up takes its parts with it.

use std::collections::btree_map::Entry;
use std::collections::BTreeMap;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::sync::Arc;

use bytes::Bytes;
use reqwest::Method;
use tokio::sync::Mutex;
use tokio::task::JoinHandle;

use crate::client::{hold, Call, Client};
use crate::object::bare;
use crate::{S3Error, Tally};

const MIB: u64 = 1024 * 1024;
/// CHOSEN: little to send again on a bad line, and what is held in memory
/// of a file of up to 80 GB. The least that S3 takes is 5 MiB.
const PART: u64 = 8 * MIB;
/// The most that is held in memory, for the largest files.
const LARGEST_PART: u64 = 64 * MIB;
const MOST_PARTS: u64 = 10_000;

/// One size for all parts: Cloudflare insists on it.
fn part_size(length: u64) -> Result<u64, S3Error> {
    let part = length.div_ceil(MOST_PARTS).max(PART).div_ceil(MIB) * MIB;
    if part > LARGEST_PART { Err(S3Error::Invalid("The file is too large for this app".into())) } else { Ok(part) }
}

/// One file on its way to one key, from the first try to the last.
pub struct Upload {
    client: Arc<Client>,
    bucket: String,
    key: String,
    file: PathBuf,
    content_type: String,
    state: Mutex<State>,
}

#[derive(Default)]
struct State {
    /// Whether what is at the key is not in the way.
    may_write: bool,
    /// Runs on when nobody waits: otherwise the parts of an upload whose
    /// name never arrived would stay for good.
    beginning: Option<JoinHandle<Result<String, S3Error>>>,
    id: Option<String>,
    /// What arrived, by its number.
    parts: BTreeMap<u32, String>,
}

impl Upload {
    pub fn new(client: Arc<Client>, bucket: String, key: String, file: PathBuf, content_type: String) -> Self {
        Self { client, bucket, key, file, content_type, state: Mutex::default() }
    }

    /// Send it. Called again after a failure, it goes on. An object of that
    /// name is an error, unless it is to be replaced.
    pub async fn run(&self, replace: bool, tally: &Arc<Tally>) -> Result<(), S3Error> {
        let mut state = self.state.lock().await;
        tally.reset();
        let length = std::fs::metadata(&self.file).map_err(unread)?.len();
        let part = part_size(length)?;
        state.may_write |= replace;
        if !state.may_write {
            if self.client.exists(&self.bucket, &self.key).await? {
                return Err(S3Error::Exists(self.key.clone()));
            }
            state.may_write = true;
        }
        if length <= part {
            let mut call = Call::new(Method::PUT, Some(&self.bucket), Some(&self.key))
                .header("content-type", &self.content_type)
                .body(self.piece(0, length).await?);
            call.payload.tally = Some((Arc::clone(tally), 0));
            self.client.send(&call).await?;
            return Ok(());
        }
        match self.in_parts(&mut state, length, part, tally).await {
            // The storage threw the parts away meanwhile: from the start.
            Err(e) if e.code() == "NoSuchUpload" => {
                self.forget(&mut state);
                self.in_parts(&mut state, length, part, tally).await
            }
            other => other,
        }
    }

    async fn in_parts(&self, state: &mut State, length: u64, part: u64, tally: &Arc<Tally>) -> Result<(), S3Error> {
        let id = self.begin(state).await?;
        let count = length.div_ceil(part) as u32;
        for number in 1..=count {
            let at = u64::from(number - 1) * part;
            let size = part.min(length - at);
            tally.set(at);
            if let Entry::Vacant(missing) = state.parts.entry(number) {
                let mut call = Call::new(Method::PUT, Some(&self.bucket), Some(&self.key))
                    .ask("partNumber", number.to_string())
                    .ask("uploadId", &id)
                    .body(self.piece(at, size).await?);
                call.payload.tally = Some((Arc::clone(tally), at));
                let reply = self.client.send(&call).await?;
                let etag = reply.header("etag").map(bare).filter(|e| !e.is_empty());
                missing.insert(etag.ok_or_else(|| S3Error::Answer("a part arrived without a tag".into()))?);
            }
            tally.set(at + size);
        }
        let parts: Vec<_> = state.parts.iter().map(|(n, e)| (*n, e.clone())).collect();
        match self.client.complete(&self.bucket, &self.key, &id, &parts).await {
            // The first yes may have been lost on its way here.
            Err(e) if e.code() == "NoSuchUpload" && self.has_arrived(length, parts.len()).await => {}
            other => other?,
        }
        self.forget(state);
        Ok(())
    }

    /// Whether the object there is the one these parts make.
    async fn has_arrived(&self, length: u64, parts: usize) -> bool {
        let found = self.client.details(&self.bucket, &self.key).await;
        found.is_ok_and(|d| d.size == length && d.etag.ends_with(&format!("-{parts}")))
    }

    async fn begin(&self, state: &mut State) -> Result<String, S3Error> {
        if let Some(id) = &state.id {
            return Ok(id.clone());
        }
        let beginning = state.beginning.get_or_insert_with(|| {
            let (client, bucket, key) = (Arc::clone(&self.client), self.bucket.clone(), self.key.clone());
            let content_type = self.content_type.clone();
            tokio::spawn(async move {
                let call = Call::new(Method::POST, Some(&bucket), Some(&key))
                    .ask("uploads", "")
                    .header("content-type", content_type);
                client.begin_parts(&call).await
            })
        });
        let begun = beginning.await;
        state.beginning = None;
        let id = begun.map_err(|e| S3Error::Answer(e.to_string()))??;
        state.id = Some(id.clone());
        Ok(id)
    }

    fn forget(&self, state: &mut State) {
        if let Some(id) = state.id.take() {
            hold(&self.client.running).remove(&id);
        }
        state.parts.clear();
    }

    /// Give it up: nothing of it stays there. For after [`Self::run`] ended
    /// or was dropped.
    pub async fn abort(&self) -> Result<(), S3Error> {
        let mut state = self.state.lock().await;
        if state.id.is_none() && state.beginning.is_none() {
            return Ok(());
        }
        // One that never began has nothing there.
        let Ok(id) = self.begin(&mut state).await else { return Ok(()) };
        self.client.abort(&self.bucket, &self.key, &id).await?;
        self.forget(&mut state);
        Ok(())
    }

    async fn piece(&self, at: u64, length: u64) -> Result<Bytes, S3Error> {
        let file = self.file.clone();
        tokio::task::spawn_blocking(move || read_piece(&file, at, length))
            .await
            .map_err(|e| S3Error::File(e.to_string()))?
            .map_err(unread)
    }
}

fn read_piece(file: &Path, at: u64, length: u64) -> std::io::Result<Bytes> {
    let mut file = File::open(file)?;
    file.seek(SeekFrom::Start(at))?;
    let mut data = vec![0; length as usize];
    file.read_exact(&mut data)?;
    Ok(data.into())
}

fn unread(e: std::io::Error) -> S3Error {
    S3Error::File(format!("The file could not be read: {e}"))
}

impl Client {
    /// Begin an upload in parts, and remember it as one of ours.
    pub(crate) async fn begin_parts(&self, call: &Call<'_>) -> Result<String, S3Error> {
        let root = self.send(call).await?.xml()?;
        let id = root.get("UploadId").ok_or_else(|| S3Error::Answer("the upload has no name".into()))?.to_owned();
        hold(&self.running).insert(id.clone());
        Ok(id)
    }

    pub(crate) async fn complete(
        &self,
        bucket: &str,
        key: &str,
        id: &str,
        parts: &[(u32, String)],
    ) -> Result<(), S3Error> {
        let mut body = String::from("<CompleteMultipartUpload xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">");
        for (number, etag) in parts {
            let etag = crate::xml::escape(etag).ok_or_else(|| S3Error::Answer("a part has an odd tag".into()))?;
            body.push_str(&format!("<Part><PartNumber>{number}</PartNumber><ETag>&quot;{etag}&quot;</ETag></Part>"));
        }
        body.push_str("</CompleteMultipartUpload>");
        let mut call = Call::new(Method::POST, Some(bucket), Some(key))
            .ask("uploadId", id)
            .header("content-type", "application/xml")
            .body(body)
            .patient();
        call.again = true;
        self.send_and_look(&call).await?;
        Ok(())
    }

    /// Take the parts of an upload away.
    pub(crate) async fn abort(&self, bucket: &str, key: &str, id: &str) -> Result<(), S3Error> {
        let call = Call::new(Method::DELETE, Some(bucket), Some(key)).ask("uploadId", id);
        let gone = |done: Result<_, S3Error>| match done {
            Err(e) if e.code() != "NoSuchUpload" => Err(e),
            _ => Ok(()),
        };
        gone(self.send(&call).await.map(|_| ()))?;
        // A part that was still on its way may have come after it.
        gone(self.send(&call).await.map(|_| ()))?;
        hold(&self.running).remove(id);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_file_of_any_size_fits_into_its_parts() {
        assert_eq!(part_size(PART + 1).unwrap(), PART);
        for gib in [1u64, 79, 100, 600] {
            let length = gib * 1024 * MIB + 7;
            let part = part_size(length).unwrap();
            assert!(length.div_ceil(part) <= MOST_PARTS && part <= LARGEST_PART, "{gib}");
        }
        assert!(part_size(5 * 1024 * 1024 * MIB).is_err());
    }
}
