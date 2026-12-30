//! S3 object storage, as much of it as a person with a phone needs: the
//! buckets of an account, what is in them and what they come to, and
//! transfers that go on where they stopped.
//!
//! The AWS SDK is not used: it would double the size of the app, for the
//! dozen requests made here. A request is signed with Signature Version 4
//! ([`sign`]), and an answer is read by a small parser with limits
//! ([`xml`]), since the server is not always one that can be trusted.

mod bucket;
mod client;
mod copy;
mod download;
mod error;
mod names;
mod object;
mod sign;
mod upload;
mod usage;
mod xml;

pub use bucket::{Access, Bucket, Facts, LifecycleRule, Told, Unfinished, Versioning};
pub use client::{Account, Client};
pub use error::S3Error;
pub use names::safe_name;
pub use object::{Details, Listing, Object};
pub use upload::Upload;
pub use usage::{Folder, StorageClass, Usage};

use std::sync::atomic::{AtomicU64, Ordering};

/// How far something is, to read while it runs.
#[derive(Debug, Default)]
pub struct Tally {
    bytes: AtomicU64,
    objects: AtomicU64,
}

impl Tally {
    pub fn bytes(&self) -> u64 {
        self.bytes.load(Ordering::Relaxed)
    }

    pub fn objects(&self) -> u64 {
        self.objects.load(Ordering::Relaxed)
    }

    fn set(&self, bytes: u64) {
        self.bytes.store(bytes, Ordering::Relaxed);
    }

    fn add(&self, objects: u64, bytes: u64) {
        self.objects.fetch_add(objects, Ordering::Relaxed);
        self.bytes.fetch_add(bytes, Ordering::Relaxed);
    }

    fn reset(&self) {
        self.set(0);
        self.objects.store(0, Ordering::Relaxed);
    }
}
