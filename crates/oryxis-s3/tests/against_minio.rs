//! Against a real server that checks the signatures. Start a MinIO and name
//! it (`go install github.com/minio/minio@latest`):
//!
//! ```bash
//! minio server --address 127.0.0.1:9000 /tmp/minio &
//! ORYXIS_TEST_S3=http://127.0.0.1:9000 cargo test -p oryxis-s3 -- --include-ignored
//! ```

use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use oryxis_s3::{Access, Account, Client, S3Error, Tally, Told, Upload, Versioning};
use zeroize::Zeroizing;

const MIB: usize = 1024 * 1024;

fn account() -> Account {
    Account {
        endpoint: Some(std::env::var("ORYXIS_TEST_S3").expect("ORYXIS_TEST_S3")),
        region: "us-east-1".into(),
        access_key: Zeroizing::new("minioadmin".into()),
        secret_key: Zeroizing::new("minioadmin".into()),
        session_token: None,
        path_style: true,
        unencrypted: true,
        names_region: false,
    }
}

struct Place {
    client: Arc<Client>,
    bucket: String,
    dir: tempfile::TempDir,
}

impl Place {
    async fn new(name: &str) -> Self {
        let client = Arc::new(Client::new(account()).unwrap());
        let bucket = format!("{name}-{}", chrono::Utc::now().timestamp_micros());
        client.create_bucket(&bucket).await.unwrap();
        Self { client, bucket, dir: tempfile::tempdir().unwrap() }
    }

    fn file(&self, name: &str, data: &[u8]) -> std::path::PathBuf {
        let path = self.dir.path().join(name);
        std::fs::write(&path, data).unwrap();
        path
    }

    fn upload(&self, key: &str, data: &[u8]) -> Upload {
        let file = self.file("up", data);
        Upload::new(Arc::clone(&self.client), self.bucket.clone(), key.into(), file, "text/plain".into())
    }

    async fn put(&self, key: &str, data: &[u8]) {
        self.upload(key, data).run(false, &Arc::default()).await.unwrap_or_else(|e| panic!("{key}: {e}"));
    }

    async fn read(&self, key: &str) -> Vec<u8> {
        let local = self.dir.path().join("down");
        self.client.download(&self.bucket, key, &local, &Arc::default()).await.unwrap_or_else(|e| panic!("{key}: {e}"));
        std::fs::read(local).unwrap()
    }

    async fn keys(&self) -> Vec<String> {
        let mut keys = Vec::new();
        let mut page = None;
        loop {
            let found = self.client.list(&self.bucket, "", false, page.as_deref()).await.unwrap();
            keys.extend(found.objects.into_iter().map(|o| o.key));
            page = found.next;
            if page.is_none() {
                return keys;
            }
        }
    }

    /// Nothing is left, not even what no list shows.
    async fn end(self) {
        assert_eq!(self.client.unfinished(&self.bucket).await.unwrap().count, 0);
        self.client.empty_bucket(&self.bucket, &Tally::default()).await.unwrap();
        self.client.delete_bucket(&self.bucket).await.unwrap();
        assert!(!self.client.buckets().await.unwrap().iter().any(|b| b.name == self.bucket));
    }
}

fn content(length: usize) -> Vec<u8> {
    (0..length).map(|i| (i / 7 % 253) as u8).collect()
}

#[tokio::test]
#[ignore = "needs a MinIO at ORYXIS_TEST_S3"]
async fn an_object_of_any_name_is_put_found_read_moved_and_deleted() {
    let place = Place::new("names").await;
    // MinIO has no names with an empty part, like `a//b`.
    let names = [
        "plain.txt", "with space.txt", "plus+and%25percent.txt", "ümlaut/日本語 ✓.txt", "a&b<c>\"d'.txt", "q?x=1#y.txt",
        "deep/er/and;er,=:@$!*().txt", "back`tick^{}|~.txt", "new\nline\ttab.txt",
    ];
    for name in names {
        place.put(name, name.as_bytes()).await;
    }
    let mut sorted: Vec<_> = names.iter().map(|n| n.to_string()).collect();
    sorted.sort();
    assert_eq!(place.keys().await, sorted);
    for name in names {
        assert_eq!(place.read(name).await, name.as_bytes());
        let details = place.client.details(&place.bucket, name).await.unwrap();
        assert_eq!((details.size, details.content_type.as_str()), (name.len() as u64, "text/plain"));
        let moved = format!("moved/{name}");
        place.client.rename((&place.bucket, name), (&place.bucket, &moved), false).await.unwrap();
        assert_eq!(place.read(&moved).await, name.as_bytes());
        assert!(!place.client.exists(&place.bucket, name).await.unwrap());
    }
    let moved: Vec<_> = names.iter().map(|n| format!("moved/{n}")).collect();
    place.client.delete(&place.bucket, &moved).await.unwrap();
    assert!(place.keys().await.is_empty());
    place.end().await;
}

#[tokio::test]
#[ignore = "needs a MinIO at ORYXIS_TEST_S3"]
async fn folders_are_shown_page_by_page_copied_moved_and_deleted() {
    let place = Place::new("folders").await;
    let client = &place.client;
    let mut uploads = tokio::task::JoinSet::new();
    let small = place.file("small", b"x");
    for i in 0..1203 {
        let (client, bucket, file) = (Arc::clone(client), place.bucket.clone(), small.clone());
        uploads.spawn(async move {
            let key = if i < 1100 { format!("many/{i:04}") } else { format!("many/sub {}/{i}", i % 3) };
            Upload::new(client, bucket, key, file, "text/plain".into()).run(true, &Arc::default()).await.unwrap();
        });
        if uploads.len() == 16 {
            uploads.join_next().await.unwrap().unwrap();
        }
    }
    while uploads.join_next().await.is_some() {}
    place.put("top.txt", b"top").await;
    client.make_folder(&place.bucket, "empty/").await.unwrap();
    assert!(matches!(client.make_folder(&place.bucket, "many/").await, Err(S3Error::Exists(_))));

    let top = client.list(&place.bucket, "", true, None).await.unwrap();
    assert_eq!(top.folders, ["empty/", "many/"]);
    assert_eq!(top.objects.iter().map(|o| o.key.as_str()).collect::<Vec<_>>(), ["top.txt"]);
    assert!(top.next.is_none() && top.objects[0].modified.is_some() && top.objects[0].size == 3);
    let first = client.list(&place.bucket, "many/", true, None).await.unwrap();
    assert_eq!(first.objects.len() + first.folders.len(), 1000);
    let second = client.list(&place.bucket, "many/", true, first.next.as_deref()).await.unwrap();
    assert_eq!((first.objects.len() + second.objects.len(), second.folders.len()), (1100, 3));
    assert!(second.next.is_none());
    // A search: what begins like this.
    assert_eq!(client.list(&place.bucket, "many/109", true, None).await.unwrap().objects.len(), 10);

    let tally = Tally::default();
    let usage = client.measure(&place.bucket, &tally).await.unwrap();
    assert_eq!((usage.objects, usage.bytes, tally.objects()), (1205, 1206, 1205));
    assert_eq!((usage.folders[0].name.as_str(), usage.folders[0].objects), ("many", 1203));
    assert!(usage.modified.is_some());

    let bucket = place.bucket.as_str();
    client.copy_folder((bucket, "many/"), (bucket, "copy/of it/"), false, &tally).await.unwrap();
    assert_eq!((tally.objects(), tally.bytes()), (1203, 1203));
    let copied = client.list(bucket, "copy/of it/sub 1/", false, None).await.unwrap().objects;
    assert_eq!((copied.len(), copied[0].key.as_str()), (34, "copy/of it/sub 1/1102"));
    client.copy_folder((bucket, "copy/of it/"), (bucket, "moved/"), true, &tally).await.unwrap();
    let keys = place.keys().await;
    assert_eq!(keys.iter().filter(|k| k.starts_with("moved/sub ")).count(), 103);
    assert_eq!((keys.len(), keys.iter().any(|k| k.starts_with("copy/"))), (1205 + 1203, false));
    let into_itself = client.copy_folder((bucket, "many/"), (bucket, "many/sub/"), true, &tally).await;
    assert!(into_itself.unwrap_err().to_string().contains("into itself"));

    client.delete_folder(bucket, "many/", &tally).await.unwrap();
    client.delete_folder(bucket, "moved/", &tally).await.unwrap();
    assert_eq!(place.keys().await, ["empty/", "top.txt"]);
    place.end().await;
}

#[tokio::test]
#[ignore = "needs a MinIO at ORYXIS_TEST_S3"]
async fn a_large_file_goes_both_ways_and_nothing_is_left_of_one_that_was_given_up() {
    let place = Place::new("large").await;
    let data = content(20 * MIB + 5);
    let tally = Arc::new(Tally::default());

    // Stopped in the middle, it goes on with what is missing.
    let upload = place.upload("big.bin", &data);
    {
        let run = upload.run(false, &tally);
        tokio::pin!(run);
        while tally.bytes() < 9 * MIB as u64 {
            let _ = tokio::time::timeout(Duration::from_millis(1), &mut run).await;
        }
    }
    let parts = place.client.unfinished(&place.bucket).await.unwrap();
    assert_eq!(parts.count, 0, "it is one of ours");
    upload.run(false, &tally).await.unwrap();
    assert_eq!(tally.bytes(), data.len() as u64);
    assert!(place.client.details(&place.bucket, "big.bin").await.unwrap().etag.ends_with("-3"));
    assert!(place.read("big.bin").await == data);

    // A name that is taken is a question, and an answer.
    let again = place.upload("big.bin", &data);
    assert!(matches!(again.run(false, &tally).await, Err(S3Error::Exists(_))));
    again.run(true, &tally).await.unwrap();

    let given_up = place.upload("never.bin", &data);
    let _ = tokio::time::timeout(Duration::from_millis(60), given_up.run(false, &tally)).await;
    given_up.abort().await.unwrap();
    assert!(!place.client.exists(&place.bucket, "never.bin").await.unwrap());

    // A download that broke off goes on, unless the object is another now.
    let local = place.dir.path().join("resumed");
    let etag = place.client.details(&place.bucket, "big.bin").await.unwrap().etag;
    let half = |mark: &str, etag: &str| {
        let mut start = data[..7 * MIB].to_vec();
        start[0] = mark.as_bytes()[0];
        std::fs::write(place.dir.path().join("resumed.part"), start).unwrap();
        std::fs::write(place.dir.path().join("resumed.etag"), etag).unwrap();
    };
    half("!", &etag);
    place.client.download(&place.bucket, "big.bin", &local, &tally).await.unwrap();
    let got = std::fs::read(&local).unwrap();
    assert!(got[0] == b'!' && got[1..] == data[1..], "it did not go on from where it was");
    half("!", "another-etag");
    place.client.download(&place.bucket, "big.bin", &local, &tally).await.unwrap();
    assert!(std::fs::read(&local).unwrap() == data);
    let left: Vec<_> = std::fs::read_dir(place.dir.path()).unwrap().map(|f| f.unwrap().file_name()).collect();
    assert!(!left.iter().any(|n| n.to_string_lossy().starts_with("resumed.")), "{left:?}");
    place.end().await;
}

#[tokio::test]
#[ignore = "needs a MinIO at ORYXIS_TEST_S3"]
async fn an_object_is_described_retyped_and_shared() {
    let place = Place::new("details").await;
    place.put("page+one.html", b"<h1>").await;
    let client = &place.client;
    client.set_type(&place.bucket, "page+one.html", "text/html; charset=utf-8").await.unwrap();
    assert!(client.set_type(&place.bucket, "page+one.html", "html\r\nx: y").await.is_err());
    let details = client.details(&place.bucket, "page+one.html").await.unwrap();
    assert_eq!(details.content_type, "text/html; charset=utf-8");
    assert!(client.tags(&place.bucket, "page+one.html").await.unwrap().is_empty());

    let link = client.link(&place.bucket, "page+one.html", 60).unwrap();
    assert!(!link.contains("Signature=&") && !link.contains(":minioadmin"));
    let answer = reqwest::get(&link).await.unwrap();
    assert_eq!(answer.status(), 200);
    assert_eq!(answer.text().await.unwrap(), "<h1>");
    let forged = link.replace("X-Amz-Expires=60", "X-Amz-Expires=600");
    assert_eq!(reqwest::get(&forged).await.unwrap().status(), 403);
    let short = client.link(&place.bucket, "page+one.html", 1).unwrap();
    tokio::time::sleep(Duration::from_millis(2100)).await;
    assert_eq!(reqwest::get(&short).await.unwrap().status(), 403);
    place.end().await;
}

/// Ask for something the app has no need for: with the parts it signs with.
async fn set(place: &Place, what: &str, body: &str) {
    let python = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/set.py");
    let done = std::process::Command::new("python3")
        .arg(python)
        .args([&std::env::var("ORYXIS_TEST_S3").unwrap(), &place.bucket, what, body])
        .output()
        .unwrap();
    assert!(done.status.success(), "{}", String::from_utf8_lossy(&done.stderr));
}

#[tokio::test]
#[ignore = "needs a MinIO at ORYXIS_TEST_S3"]
async fn a_bucket_tells_what_it_is() {
    let place = Place::new("facts").await;
    let facts = place.client.facts(&place.bucket).await.unwrap();
    assert_eq!(facts.region.as_deref(), Some("us-east-1"));
    assert_eq!((facts.versioning, facts.access), (Told::Yes(Versioning::Off), Told::Yes(Access::Private)));
    assert_eq!(facts.lifecycle, Told::Yes(Vec::new()));
    assert_eq!(facts.unfinished, Told::Yes(Default::default()));

    let versioned = "<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>";
    set(&place, "versioning", versioned).await;
    let policy = format!(
        r#"{{"Version":"2012-10-17","Statement":[{{"Effect":"Allow","Principal":{{"AWS":["*"]}},"Action":["s3:GetObject"],"Resource":["arn:aws:s3:::{}/*"]}}]}}"#,
        place.bucket
    );
    set(&place, "policy", &policy).await;
    set(
        &place,
        "lifecycle",
        "<LifecycleConfiguration><Rule><ID>old</ID><Status>Enabled</Status><Filter><Prefix>logs/</Prefix></Filter>\
         <Expiration><Days>30</Days></Expiration></Rule></LifecycleConfiguration>",
    )
    .await;
    let facts = place.client.facts(&place.bucket).await.unwrap();
    assert_eq!((facts.versioning, facts.access), (Told::Yes(Versioning::On), Told::Yes(Access::Public)));
    let Told::Yes(rules) = facts.lifecycle else { panic!() };
    assert_eq!((rules[0].name.as_str(), rules[0].prefix.as_str(), rules[0].delete_after_days), ("old", "logs/", Some(30)));

    // Deleted, an object of a versioned bucket is still in it; emptied, the
    // bucket really is.
    place.put("a", b"1").await;
    place.client.delete(&place.bucket, &["a".into()]).await.unwrap();
    assert!(place.keys().await.is_empty());
    let refused = place.client.delete_bucket(&place.bucket).await.unwrap_err();
    assert_eq!(refused.to_string(), "The bucket is not empty");
    place.end().await;
}

#[tokio::test]
#[ignore = "needs a MinIO at ORYXIS_TEST_S3"]
async fn what_goes_wrong_is_said_plainly() {
    let place = Place::new("errors").await;
    let with = |change: fn(&mut Account)| {
        let mut account = account();
        change(&mut account);
        Client::new(account).unwrap()
    };
    let text = |r: Result<Vec<oryxis_s3::Bucket>, S3Error>| r.unwrap_err().to_string();
    let wrong = with(|a| a.secret_key = Zeroizing::new("wrong-secret".into()));
    assert_eq!(text(wrong.buckets().await), "The secret key does not belong to this access key");
    let unknown = with(|a| a.access_key = Zeroizing::new("nobody".into()));
    assert_eq!(text(unknown.buckets().await), "The storage does not know this access key");
    // Found and corrected by itself.
    with(|a| a.region = "eu-west-9".into()).try_bucket(&place.bucket).await.unwrap();
    let nowhere = with(|a| a.endpoint = Some("http://127.0.0.1:1".into()));
    assert!(text(nowhere.buckets().await).starts_with("The storage cannot be reached"));
    let encrypted = with(|a| a.endpoint = Some(a.endpoint.clone().unwrap().replace("http:", "https:")));
    assert!(text(encrypted.buckets().await).starts_with("The storage cannot be reached"));

    let client = &place.client;
    assert_eq!(client.try_bucket("no-such-bucket").await.unwrap_err().to_string(), "There is no bucket of that name");
    assert_eq!(client.create_bucket(&place.bucket).await.unwrap_err().to_string(), "You have a bucket of that name");
    assert!(client.create_bucket("Has Spaces").await.unwrap_err().to_string().contains("3 to 63"));
    let missing = client.details(&place.bucket, "nothing").await.unwrap_err();
    assert!(missing.is_missing(), "{missing}");
    let local = place.dir.path().join("x");
    let missing = client.download(&place.bucket, "nothing", &local, &Arc::default()).await.unwrap_err();
    assert_eq!(missing.to_string(), "The object is not there any more");
    place.end().await;
}

/// What another app, or this one before it was ended, left behind.
#[tokio::test]
#[ignore = "needs a MinIO at ORYXIS_TEST_S3"]
async fn unfinished_uploads_are_found_and_cleared() {
    let place = Place::new("unfinished").await;
    let upload = place.upload("a b+c.bin", &content(20 * MIB));
    let tally = Arc::new(Tally::default());
    {
        let run = upload.run(false, &tally);
        tokio::pin!(run);
        while tally.bytes() < 9 * MIB as u64 {
            let _ = tokio::time::timeout(Duration::from_millis(1), &mut run).await;
        }
    }
    // Another app does not know it as its own.
    let other = Client::new(account()).unwrap();
    let found = other.unfinished(&place.bucket).await.unwrap();
    assert!(found.count == 1 && found.oldest.is_some(), "{found:?}");
    assert_eq!(other.clear_unfinished(&place.bucket, 3600).await.unwrap(), 0);
    assert_eq!(other.clear_unfinished(&place.bucket, -5).await.unwrap(), 1);
    assert_eq!(other.unfinished(&place.bucket).await.unwrap().count, 0);
    // The one that was cut off starts over.
    upload.run(false, &tally).await.unwrap();
    assert_eq!(place.read("a b+c.bin").await.len(), 20 * MIB);
    place.end().await;
}
