//! Downloads, which go on where they stopped.

use std::io::ErrorKind;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use reqwest::Method;
use tokio::fs;
use tokio::io::AsyncWriteExt;

use crate::client::{chunk, header, Call, Client};
use crate::object::bare;
use crate::{S3Error, Tally};

/// How often a broken connection is taken up again by itself, as long as
/// something came each time.
const TRIES: u32 = 5;

fn unwritten(e: std::io::Error) -> S3Error {
    S3Error::File(if e.kind() == ErrorKind::StorageFull {
        "There is no room left on this device".into()
    } else {
        format!("The file could not be written: {e}")
    })
}

fn beside(local: &Path, end: &str) -> PathBuf {
    let mut name = local.as_os_str().to_owned();
    name.push(end);
    name.into()
}

impl Client {
    /// Copy the object to `local`. What came is kept beside it, in files
    /// whose names begin with that of `local`, and after a failure the same
    /// call goes on from there, if it is still the same object.
    pub async fn download(&self, bucket: &str, key: &str, local: &Path, tally: &Arc<Tally>) -> Result<(), S3Error> {
        let mut tried = 0;
        tally.reset();
        loop {
            let before = tally.bytes();
            match self.fetch(bucket, key, local, tally).await {
                Err(S3Error::Network(text)) if !text.contains("not trusted") && tried < TRIES && tally.bytes() > before => tried += 1,
                // It is another object now, so nothing that came is of use.
                Err(e) if matches!(e.status(), 412 | 416) && tried < TRIES => {
                    tried += 1;
                    let _ = fs::remove_file(beside(local, ".part")).await;
                }
                other => return other,
            }
        }
    }

    async fn fetch(&self, bucket: &str, key: &str, local: &Path, tally: &Arc<Tally>) -> Result<(), S3Error> {
        let (part, tag) = (beside(local, ".part"), beside(local, ".etag"));
        let etag = fs::read_to_string(&tag).await.unwrap_or_default();
        let mut at = if etag.is_empty() { 0 } else { fs::metadata(&part).await.map_or(0, |m| m.len()) };
        let mut call = Call::new(Method::GET, Some(bucket), Some(key));
        if at > 0 {
            call = call.header("range", format!("bytes={at}-")).header("if-match", format!("\"{etag}\""));
        }
        let mut answer = self.open(&call).await?;
        let range = header(answer.headers(), "content-range").map(str::to_owned);
        // "bytes 5-9/10", or the whole of it when the range was not heeded.
        let is_rest = answer.status().as_u16() == 206 && range.as_deref().is_some_and(|r| r.starts_with(&format!("bytes {at}-")));
        if !is_rest {
            if answer.status().as_u16() == 206 {
                return Err(S3Error::Answer("it is another part of the object".into()));
            }
            at = 0;
        }
        let length = answer.content_length().map(|l| l + at);
        let how = if at > 0 { fs::OpenOptions::new().append(true).open(&part).await } else { fs::File::create(&part).await };
        let mut file = how.map_err(unwritten)?;
        if at == 0 {
            let etag = header(answer.headers(), "etag").filter(|e| !e.starts_with("W/")).map(bare).unwrap_or_default();
            fs::write(&tag, etag).await.map_err(unwritten)?;
        }
        tally.set(at);
        let copied = async {
            while let Some(piece) = chunk(&mut answer, call.patience).await? {
                file.write_all(&piece).await.map_err(unwritten)?;
                at += piece.len() as u64;
                tally.set(at);
            }
            Ok(())
        }
        .await;
        file.flush().await.map_err(unwritten)?;
        drop(file);
        copied?;
        if length.is_some_and(|l| l != at) {
            return Err(S3Error::Network("The connection to the storage broke".into()));
        }
        fs::rename(&part, local).await.map_err(unwritten)?;
        let _ = fs::remove_file(&tag).await;
        Ok(())
    }
}
