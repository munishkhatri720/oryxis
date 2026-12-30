//! Object storage accounts: what is kept, and that they come back.
#![cfg(target_os = "linux")]

mod common;

use std::sync::{Arc, LazyLock};

use common::phone::{Phone, GITHUB, PASSPHRASE, PASSWORD};
use oryxis_mobile::{
    BackupAccount, BucketAccess, BucketUsage, MobileError, ObjectPlace, StorageDraft, StorageProgress, StorageProvider,
};

const SECRET: &str = "wJalrXUtnFEMI-secret";

fn draft(name: &str) -> StorageDraft {
    StorageDraft {
        id: None,
        name: name.into(),
        provider: StorageProvider::BackblazeB2,
        region: "eu-central-003".into(),
        endpoint: String::new(),
        path_style: false,
        unencrypted: false,
        bucket: None,
        access_key: Some("AKIDEXAMPLE".into()),
        secret_key: Some(SECRET.into()),
        session_token: None,
    }
}

fn usage(bucket: &str, bytes: u64) -> BucketUsage {
    BucketUsage { bucket: bucket.into(), measured: 7, objects: 1, bytes, modified: None, folders: vec![], classes: vec![] }
}

#[test]
fn an_account_is_kept_changed_and_forgotten() {
    let phone = Phone::with_vault();
    let vault = &phone.vault;
    let id = vault.save_storage_account(draft(" Photos ")).unwrap();
    let account = vault.storage_accounts().unwrap().remove(0);
    assert_eq!((account.name.as_str(), account.provider, account.has_keys), ("Photos", StorageProvider::BackblazeB2, true));
    vault.open_storage(id.clone()).unwrap();

    // Both halves of the key are sealed, and stay when nothing is typed.
    let profile = phone.store().list_cloud_profiles().unwrap().remove(0);
    let seen = format!("{profile:?}");
    assert!(!seen.contains(SECRET) && !seen.contains("AKIDEXAMPLE"), "{seen}");
    let edit = StorageDraft { id: Some(id.clone()), access_key: None, secret_key: None, ..draft("Pictures") };
    assert_eq!(vault.save_storage_account(edit).unwrap(), id);
    let sealed = phone.store().get_cloud_profile_secret(&profile.id).unwrap().unwrap();
    assert!(sealed.contains(SECRET) && sealed.contains("AKIDEXAMPLE"));

    // What a later version wrote into it survives an edit here.
    let mut newer = phone.store().list_cloud_profiles().unwrap().remove(0);
    newer.config = newer.config.replacen('{', r#"{"colour":"red","#, 1);
    phone.store().save_cloud_profile(&newer, None).unwrap();
    let edit = StorageDraft { id: Some(id.clone()), access_key: None, secret_key: None, ..draft("Pictures 2") };
    vault.save_storage_account(edit).unwrap();
    let config = phone.store().list_cloud_profiles().unwrap().remove(0).config;
    assert!(config.contains(r#""colour":"red""#) && config.contains("Pictures 2"), "{config}");

    vault.keep_storage_usage(id.clone(), usage("a", 1)).unwrap();
    vault.keep_storage_usage(id.clone(), usage("b", 2)).unwrap();
    vault.keep_storage_usage(id.clone(), usage("a", 3)).unwrap();
    let kept: Vec<_> = vault.storage_usage(id.clone()).unwrap().into_iter().map(|u| (u.bucket, u.bytes)).collect();
    assert_eq!(kept, [("a".to_owned(), 3), ("b".to_owned(), 2)]);
    vault.forget_storage_usage(id.clone(), "a".into()).unwrap();
    assert_eq!(vault.storage_usage(id.clone()).unwrap().len(), 1);
    vault.delete_storage_account(id.clone()).unwrap();
    assert!(vault.storage_accounts().unwrap().is_empty() && vault.storage_usage(id.clone()).unwrap().is_empty());

    vault.lock();
    assert!(matches!(vault.storage_accounts(), Err(MobileError::Locked)));
    assert!(matches!(vault.open_storage(id), Err(MobileError::Locked)));
}

#[test]
fn an_account_that_cannot_work_is_not_kept() {
    let phone = Phone::with_vault();
    let refused = |draft: StorageDraft| phone.vault.save_storage_account(draft).unwrap_err().to_string();
    let own = |address: &str| StorageDraft { provider: StorageProvider::Other, endpoint: address.into(), ..draft("x") };
    assert!(refused(StorageDraft { name: " ".into(), ..draft("") }).contains("name"));
    assert!(refused(StorageDraft { region: String::new(), ..draft("x") }).contains("region is needed"));
    assert!(refused(StorageDraft { secret_key: None, ..draft("x") }).contains("secret key"));
    assert!(refused(own("")).contains("address is needed"));
    assert!(refused(own("http://10.0.0.5:9000")).contains("not encrypted"));
    assert!(phone.vault.storage_accounts().unwrap().is_empty());
    phone.vault.save_storage_account(StorageDraft { unencrypted: true, ..own("http://10.0.0.5:9000/photos") }).unwrap();
    assert_eq!(phone.vault.storage_accounts().unwrap()[0].bucket.as_deref(), Some("photos"));
}

/// The desktop's own profiles are none of ours.
#[test]
fn a_cloud_profile_of_the_desktop_is_left_alone() {
    let phone = Phone::with_vault();
    let theirs = oryxis_core::models::cloud_profile::CloudProfile::new("Work", "aws");
    phone.store().save_cloud_profile(&theirs, Some("theirs")).unwrap();
    assert!(phone.vault.storage_accounts().unwrap().is_empty());
    assert!(phone.vault.delete_storage_account(theirs.id.to_string()).is_err());
    assert!(phone.vault.save_storage_account(StorageDraft { id: Some(theirs.id.to_string()), ..draft("x") }).is_err());
    assert_eq!(phone.store().get_cloud_profile_secret(&theirs.id).unwrap().as_deref(), Some("theirs"));
}

async fn github() -> Arc<BackupAccount> {
    LazyLock::force(&GITHUB);
    BackupAccount::github("github_pat_1".into(), "storage".into()).await.unwrap()
}

async fn restored() -> Phone {
    let phone = Phone::new();
    phone.vault.restore(github().await, "mine".into(), PASSPHRASE.into(), PASSWORD.into()).await.unwrap();
    phone
}

/// The phone is lost, and before that another device that has never heard of
/// object storage worked on the same backup. That device is played by what
/// every version shares, the vault and the sync, whose code this feature did
/// not change: for them the account is a cloud profile of an unknown
/// provider.
#[tokio::test(flavor = "multi_thread")]
async fn an_account_comes_back_with_the_backup_and_passes_through_an_older_device() {
    let phone = Phone::with_vault();
    phone.add("server", None);
    let id = phone.vault.save_storage_account(draft("Photos")).unwrap();
    phone.vault.connect_backup(github().await, "mine".into(), PASSPHRASE.into()).await.unwrap();
    let snapshot = GITHUB.repository("me/storage", |r| r.file("mine/oryxis-sync.bin")).unwrap();
    assert!(!snapshot.windows(SECRET.len()).any(|w| w == SECRET.as_bytes()));
    drop(phone);

    let older = restored().await;
    older.start().await;
    older.add("added there", None);
    older.settled().await;
    drop(older);

    let back = restored().await;
    assert_eq!(back.labels(), ["added there", "server"]);
    let account = back.vault.storage_accounts().unwrap().remove(0);
    assert_eq!((account.id.as_str(), account.name.as_str(), account.has_keys), (id.as_str(), "Photos", true));
    let profile = back.store().list_cloud_profiles().unwrap().remove(0);
    assert!(back.store().get_cloud_profile_secret(&profile.id).unwrap().unwrap().contains(SECRET));

    // Deleted, it stays so.
    back.start().await;
    back.vault.delete_storage_account(id).unwrap();
    back.settled().await;
    assert!(restored().await.vault.storage_accounts().unwrap().is_empty());
}

#[test]
fn an_account_is_in_the_file_too() {
    let phone = Phone::with_vault();
    phone.vault.save_storage_account(draft("Photos")).unwrap();
    let file = phone.vault.export_file("file password".into()).unwrap();
    let other = Phone::with_vault();
    other.vault.import_file(file, "file password".into()).unwrap();
    let account = other.vault.storage_accounts().unwrap().remove(0);
    assert!(account.has_keys && account.name == "Photos");
    other.vault.open_storage(account.id).unwrap();
}

/// See `oryxis-s3/tests/against_minio.rs`, which has the many cases.
#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs a MinIO at ORYXIS_TEST_S3"]
async fn a_real_storage_is_used_through_the_interface() {
    let phone = Phone::with_vault();
    let own = StorageDraft {
        provider: StorageProvider::Other,
        endpoint: std::env::var("ORYXIS_TEST_S3").unwrap(),
        path_style: true,
        unencrypted: true,
        access_key: Some("minioadmin".into()),
        secret_key: Some("minioadmin".into()),
        region: String::new(),
        ..draft("MinIO")
    };
    let wrong = StorageDraft { secret_key: Some("no".into()), ..own.clone() };
    assert!(phone.vault.test_storage(wrong).await.unwrap_err().to_string().contains("secret key does not belong"));
    phone.vault.test_storage(own.clone()).await.unwrap();
    let id = phone.vault.save_storage_account(own.clone()).unwrap();
    // With nothing typed, the stored keys are tested.
    phone.vault.test_storage(StorageDraft { id: Some(id.clone()), access_key: None, secret_key: None, ..own }).await.unwrap();

    let storage = phone.vault.open_storage(id).unwrap();
    let bucket = format!("bridge-{}", chrono::Utc::now().timestamp_micros());
    storage.create_bucket(bucket.clone()).await.unwrap();
    let progress = || Arc::new(StorageProgress::new());
    let dir = tempfile::tempdir().unwrap();
    let file = dir.path().join("up");
    std::fs::write(&file, "hello").unwrap();
    let upload = |key: &str| storage.upload(bucket.clone(), key.into(), file.display().to_string(), "text/plain".into());
    let told = progress();
    upload("docs/a.txt").run(false, told.clone()).await.unwrap();
    assert_eq!(told.bytes(), 5);
    let taken = upload("docs/a.txt").run(false, progress()).await;
    assert!(matches!(taken, Err(MobileError::FileExists(name)) if name == "a.txt"));

    let place = |key: &str| ObjectPlace { bucket: bucket.clone(), key: key.into() };
    storage.copy(place("docs/"), place("old/"), false, false, progress()).await.unwrap();
    let taken = storage.copy(place("docs/"), place("old/"), false, false, progress()).await;
    assert!(matches!(taken, Err(MobileError::FileExists(name)) if name == "old"));
    storage.copy(place("docs/a.txt"), place("b.txt"), true, false, progress()).await.unwrap();
    let top = storage.list(bucket.clone(), String::new(), true, None).await.unwrap();
    assert_eq!((top.folders.as_slice(), top.objects[0].key.as_str()), (["old/".to_owned()].as_slice(), "b.txt"));
    assert!(storage.exists(bucket.clone(), "old/".into()).await.unwrap());
    assert!(!storage.exists(bucket.clone(), "docs/".into()).await.unwrap());

    let local = dir.path().join("down");
    storage.download(bucket.clone(), "old/a.txt".into(), local.display().to_string(), progress()).await.unwrap();
    assert_eq!(std::fs::read_to_string(local).unwrap(), "hello");
    let measured = storage.measure(bucket.clone(), progress()).await.unwrap();
    assert_eq!((measured.objects, measured.bytes), (2, 10));
    assert_eq!(storage.facts(bucket.clone()).await.unwrap().access, BucketAccess::Private);
    assert_eq!(storage.clear_unfinished(bucket.clone()).await.unwrap(), 0);
    let full = storage.delete_bucket(bucket.clone(), false, progress()).await.unwrap_err();
    assert_eq!(full.to_string(), "The bucket is not empty");
    storage.delete(bucket.clone(), vec!["old/".into(), "b.txt".into()], progress()).await.unwrap();
    assert!(!storage.exists(bucket.clone(), "b.txt".into()).await.unwrap());
    upload("again").run(false, progress()).await.unwrap();
    storage.delete_bucket(bucket, true, progress()).await.unwrap();
}
