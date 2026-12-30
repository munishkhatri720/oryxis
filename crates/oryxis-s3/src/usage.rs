//! What a bucket comes to. S3 has no request for that: every object is
//! listed, a thousand at a time, and only the sums are kept.

use std::collections::BTreeMap;

use crate::client::Client;
use crate::object::Object;
use crate::{S3Error, Tally};

/// The largest folders that are told.
const FOLDERS: usize = 8;
/// More classes than any provider has: a server may make up others.
const CLASSES: usize = 16;

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Folder {
    /// Without its slash. Empty for what is in no folder.
    pub name: String,
    pub objects: u64,
    pub bytes: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StorageClass {
    pub name: String,
    pub objects: u64,
    pub bytes: u64,
}

#[derive(Debug, Clone, Default)]
pub struct Usage {
    pub objects: u64,
    pub bytes: u64,
    /// When something last changed, in Unix seconds.
    pub modified: Option<i64>,
    /// The largest ones at the top of the bucket, the largest first.
    pub folders: Vec<Folder>,
    pub classes: Vec<StorageClass>,
}

/// The sums so far. A list is in the order of the names, so a folder that is
/// over does not come again: only the largest ones are kept.
#[derive(Default)]
struct Sums {
    usage: Usage,
    open: Folder,
    loose: Folder,
    classes: BTreeMap<String, (u64, u64)>,
}

impl Sums {
    fn add(&mut self, object: Object) {
        self.usage.objects += 1;
        self.usage.bytes += object.size;
        self.usage.modified = self.usage.modified.max(object.modified);
        let folder = match object.key.split_once('/') {
            None => &mut self.loose,
            Some((name, _)) => {
                if self.open.name != name || self.open.objects == 0 {
                    self.close();
                    self.open.name = name.to_owned();
                }
                &mut self.open
            }
        };
        folder.objects += 1;
        folder.bytes += object.size;
        let class = if object.storage_class.is_empty() { "STANDARD".into() } else { object.storage_class };
        if self.classes.len() < CLASSES || self.classes.contains_key(&class) {
            let sum = self.classes.entry(class).or_default();
            *sum = (sum.0 + 1, sum.1 + object.size);
        }
    }

    fn close(&mut self) {
        let done = std::mem::take(&mut self.open);
        if done.objects == 0 {
            return;
        }
        let folders = &mut self.usage.folders;
        // One that comes a second time all the same is still one folder.
        match folders.iter_mut().find(|f| f.name == done.name) {
            Some(known) => {
                known.objects += done.objects;
                known.bytes += done.bytes;
            }
            None => folders.push(done),
        }
        folders.sort_by(|a, b| b.bytes.cmp(&a.bytes).then_with(|| a.name.cmp(&b.name)));
        folders.truncate(FOLDERS);
    }

    fn done(mut self) -> Usage {
        self.close();
        self.open = std::mem::take(&mut self.loose);
        self.close();
        let mut classes: Vec<_> =
            self.classes.into_iter().map(|(name, (objects, bytes))| StorageClass { name, objects, bytes }).collect();
        classes.sort_by_key(|c| std::cmp::Reverse(c.bytes));
        self.usage.classes = classes;
        self.usage
    }
}

impl Client {
    /// Add up what is in the bucket. `tally` says how far it is; dropped, it
    /// stops.
    pub async fn measure(&self, bucket: &str, tally: &Tally) -> Result<Usage, S3Error> {
        tally.reset();
        let mut sums = Sums::default();
        let mut page = None;
        loop {
            let found = self.list(bucket, "", false, page.as_deref()).await?;
            tally.add(found.objects.len() as u64, found.objects.iter().map(|o| o.size).sum());
            found.objects.into_iter().for_each(|o| sums.add(o));
            page = found.next;
            if page.is_none() {
                return Ok(sums.done());
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn object(key: &str, size: u64, modified: i64, class: &str) -> Object {
        Object { key: key.into(), size, modified: Some(modified), etag: String::new(), storage_class: class.into() }
    }

    #[test]
    fn a_bucket_is_added_up() {
        let mut sums = Sums::default();
        for (key, size, class) in
            [("/x", 1, ""), ("a", 5, "STANDARD"), ("b/1", 10, "GLACIER"), ("b/c/2", 20, ""), ("b.txt", 5, ""), ("d/", 0, "")]
        {
            sums.add(object(key, size, size as i64, class));
        }
        let usage = sums.done();
        assert_eq!((usage.objects, usage.bytes, usage.modified), (6, 41, Some(20)));
        let folders: Vec<_> = usage.folders.iter().map(|f| (f.name.as_str(), f.objects, f.bytes)).collect();
        // What has no folder and what is in one without a name are one sum.
        assert_eq!(folders, [("b", 2, 30), ("", 3, 11), ("d", 1, 0)]);
        let classes: Vec<_> = usage.classes.iter().map(|c| (c.name.as_str(), c.objects, c.bytes)).collect();
        assert_eq!(classes, [("STANDARD", 5, 31), ("GLACIER", 1, 10)]);
    }

    #[test]
    fn many_folders_leave_the_largest() {
        let mut sums = Sums::default();
        for i in 0..5000u64 {
            sums.add(object(&format!("{i:05}/x"), i, 0, &format!("CLASS{i}")));
        }
        let usage = sums.done();
        assert_eq!(usage.bytes, 4999 * 5000 / 2);
        assert_eq!(usage.folders.len(), FOLDERS);
        assert_eq!((usage.folders[0].name.as_str(), usage.folders[7].name.as_str()), ("04999", "04992"));
        assert_eq!(usage.classes.len(), CLASSES);
    }
}
