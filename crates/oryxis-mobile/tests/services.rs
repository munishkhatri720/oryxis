//! Backups to the services a person signs in to in the browser, with real
//! vaults and the services played on this machine.
#![cfg(target_os = "linux")]

mod common;

use std::io::{Read as _, Write as _};
use std::sync::Arc;

use common::github;
use common::phone::{Phone, DROPBOX, GITHUB, ONEDRIVE, PASSPHRASE, PASSWORD};
use oryxis_mobile::{
    backup_services, redirect_address, BackupAccount, BackupProblem, BackupService, BrowserSignIn, MobileError,
};

const SNAPSHOT: &str = "mine/oryxis-sync.bin";

/// One GET, as a browser sends it: the status, and the body or the
/// address it is sent on to.
fn get(url: &str) -> (u16, String) {
    let url = url::Url::parse(url).unwrap();
    let mut stream =
        std::net::TcpStream::connect((url.host_str().unwrap(), url.port().unwrap())).expect("nothing listens");
    let target = &url[url::Position::BeforePath..];
    write!(stream, "GET {target} HTTP/1.1\r\nHost: {}\r\nConnection: close\r\n\r\n", url.host_str().unwrap()).unwrap();
    let mut answer = String::new();
    stream.read_to_string(&mut answer).unwrap();
    let status = answer.split(' ').nth(1).unwrap().parse().unwrap();
    let (head, body) = answer.split_once("\r\n\r\n").unwrap();
    let location = head.lines().find_map(|line| line.strip_prefix("location: "));
    (status, location.unwrap_or(body).to_owned())
}

async fn start(service: BackupService, client: &str, secret: Option<&str>) -> Result<Arc<BrowserSignIn>, MobileError> {
    BrowserSignIn::start(service, client.into(), secret.map(Into::into), "All done".into(), "It failed".into()).await
}

/// Go through the sign-in as a person: `there` is what they do on the
/// service's page (see `common::service`). Returns what the browser shows
/// at the end, too.
async fn browse(sign_in: &BrowserSignIn, there: &str) -> (Result<Arc<BackupAccount>, MobileError>, String) {
    let page = format!("{}{there}", sign_in.page());
    let browser = tokio::task::spawn_blocking(move || {
        let (status, back) = get(&page);
        assert_eq!(status, 302, "{back}");
        get(&back).1
    });
    (sign_in.finish().await, browser.await.unwrap())
}

async fn account(service: BackupService, client: &str, name: &str) -> Arc<BackupAccount> {
    let sign_in = start(service, client, None).await.unwrap();
    browse(&sign_in, &format!("&as={name}")).await.0.unwrap()
}

fn text(error: Result<impl Sized, MobileError>) -> String {
    error.map(|_| ()).expect_err("this should fail").to_string()
}

fn problem(phone: &Phone) -> Option<BackupProblem> {
    phone.vault.backup_status().unwrap().unwrap().problem
}

/// The whole life of a backup at a service that replaces the refresh
/// token at every use.
#[tokio::test(flavor = "multi_thread")]
async fn a_vault_lives_at_onedrive() {
    const CLIENT: &str = "life";
    let phone = Phone::with_vault();
    let id = phone.add("server", Some("hunter2"));
    let mine = account(BackupService::OneDrive, " life\n", "me").await;
    assert_eq!((mine.service(), mine.name().as_str()), (BackupService::OneDrive, "me@example.com"));
    assert!(mine.repository().is_empty() && mine.folders().is_empty());
    phone.vault.connect_backup(mine, "mine".into(), PASSPHRASE.into()).await.unwrap();

    let status = phone.vault.backup_status().unwrap().unwrap();
    assert_eq!((status.service, status.account.as_str()), (BackupService::OneDrive, "me@example.com"));
    assert!(status.repository.is_empty() && status.problem.is_none() && status.last_success.is_some());
    let sheet = phone.vault.recovery_sheet().unwrap();
    assert_eq!((sheet.service, sheet.folder.as_str()), (BackupService::OneDrive, "mine"));
    assert_eq!((sheet.client_id.as_deref(), sheet.client_secret, sheet.passphrase.as_str()), (Some(CLIENT), None, PASSPHRASE));
    let snapshot = ONEDRIVE.file(CLIENT, "me", SNAPSHOT).unwrap();
    assert!(!snapshot.windows(7).any(|w| w == b"hunter2"), "a password is readable");

    // Every renewal retires the token before it, so each of these rounds
    // only works with the one that the last renewal stored.
    let row = |phone: &Phone| phone.store().get_sync_cloud_grant("onedrive").unwrap().unwrap();
    let mut rows = vec![row(&phone)];
    phone.start().await;
    phone.settled().await;
    rows.push(row(&phone));
    ONEDRIVE.expire();
    phone.add("added", None);
    phone.settled().await;
    rows.push(row(&phone));
    phone.vault.lock();
    phone.vault.unlock(PASSWORD.into()).unwrap();
    phone.start().await;
    phone.vault.delete_host(id).unwrap();
    phone.settled().await;
    rows.push(row(&phone));
    assert_eq!(problem(&phone), None);
    rows.dedup();
    assert_eq!(rows.len(), 4, "a renewed token was not stored");
    assert!(rows.iter().all(|row| row.contains(CLIENT)), "the registration stays beside it");
    // Between renewals the access is kept, not asked for every round.
    phone.settled().await;
    assert_eq!(row(&phone), rows[3]);

    // A new phone, from the account and the passphrase.
    let back = Phone::new();
    let mine = account(BackupService::OneDrive, CLIENT, "me").await;
    assert_eq!(mine.folders(), ["mine"]);
    // Before there is a vault the renewed access has nowhere to go but the
    // account itself.
    ONEDRIVE.expire();
    let wrong = back.vault.restore(mine.clone(), "mine".into(), "not the passphrase".into(), PASSWORD.into()).await;
    assert!(matches!(wrong, Err(MobileError::WrongPassphrase)));
    assert!(!back.vault.is_initialized());
    back.vault.restore(mine, "mine".into(), PASSPHRASE.into(), PASSWORD.into()).await.unwrap();
    assert_eq!(back.labels(), ["added"]);
    back.start().await;
    back.settled().await;
    assert_eq!(problem(&back), None);
}

/// The access ends at the service; only the same account takes over.
#[tokio::test(flavor = "multi_thread")]
async fn a_sign_in_that_ended_is_done_again() {
    // The only test at Dropbox: it ends every sign-in there, and there is
    // one port to answer at.
    let service = BackupService::Dropbox;
    let phone = Phone::with_vault();
    phone.add("server", Some("hunter2"));
    assert!(text(phone.vault.reconnect_backup(account(service, "again", "me").await).await).contains("a backup"));

    let mine = account(service, "again", "me").await;
    phone.vault.connect_backup(mine, "mine".into(), PASSPHRASE.into()).await.unwrap();
    phone.start().await;
    phone.settled().await;
    DROPBOX.revoke();
    phone.vault.sync_soon();
    phone.until("the refusal", |p| problem(p).is_some()).await;
    let said = phone.vault.backup_status().unwrap().unwrap().last_error.unwrap();
    assert!(said.contains("Dropbox") && said.contains("Sign in again") && !said.contains("GitHub"), "{said}");

    let other = phone.vault.reconnect_backup(account(service, "again", "other").await).await;
    let said = text(other);
    assert!(said.contains("me@example.com") && said.contains("other@example.com"), "{said}");
    let elsewhere = phone.vault.reconnect_backup(account(BackupService::OneDrive, "again", "me").await).await;
    assert!(text(elsewhere).contains("Dropbox"));
    // The same person with another registration has another app folder.
    let said = text(phone.vault.reconnect_backup(account(service, "another", "me").await).await);
    assert!(said.contains("client ID"), "{said}");
    assert_eq!(problem(&phone), Some(BackupProblem::Failing), "none of these changed anything");

    phone.vault.reconnect_backup(account(service, "again", "me").await).await.unwrap();
    phone.add("added", None);
    phone.settled().await;
    assert_eq!(problem(&phone), None);
    let sheet = phone.vault.recovery_sheet().unwrap();
    assert_eq!((sheet.folder.as_str(), sheet.passphrase.as_str()), ("mine", PASSPHRASE));

    a_sign_in_is_refused_in_words().await;

    // Another backup takes its place.
    let github = BackupAccount::github("github_pat_1".into(), "moved".into()).await.unwrap();
    phone.vault.connect_backup(github, "mine".into(), PASSPHRASE.into()).await.unwrap();
    assert_eq!(phone.vault.backup_status().unwrap().unwrap().service, BackupService::GitHub);
    assert_eq!(phone.store().get_sync_cloud_grant("dropbox").unwrap(), None);
    let sheet = phone.vault.recovery_sheet().unwrap();
    assert_eq!((sheet.repository.as_str(), sheet.client_id), ("me/moved", None));

    // Disconnecting ends the access at Dropbox too, and keeps the backup.
    DROPBOX.revoke();
    phone.vault.connect_backup(account(service, "again", "me").await, "mine".into(), PASSPHRASE.into()).await.unwrap();
    assert!(DROPBOX.is_signed_in());
    phone.vault.disconnect_backup().unwrap();
    assert!(phone.vault.backup_status().unwrap().is_none());
    assert!(phone.vault.recovery_sheet().is_err());
    let store = phone.store();
    assert_eq!(store.get_sync_cloud_grant("dropbox").unwrap(), None);
    for key in ["sync_transport", "sync_dropbox_account", "sync_cloud_folder"] {
        assert_eq!(store.get_setting(key).unwrap().unwrap_or_default(), "", "{key}");
    }
    phone.until("the end of the access", |_| !DROPBOX.is_signed_in()).await;
    assert!(DROPBOX.file("again", "me", SNAPSHOT).is_some());
}

async fn a_sign_in_is_refused_in_words() {
    let service = BackupService::Dropbox;
    let refused = |what| start(service, what, None);
    assert!(matches!(refused(" ").await, Err(MobileError::Invalid(_))));
    assert!(matches!(refused("two words").await, Err(MobileError::Invalid(_))));
    assert!(matches!(refused("clé").await, Err(MobileError::Invalid(_))));
    assert!(matches!(start(service, "id", Some("clé")).await, Err(MobileError::Invalid(_))));
    assert!(matches!(start(BackupService::GitHub, "id", None).await, Err(MobileError::Invalid(_))));

    // The person says no.
    let sign_in = start(service, "words", None).await.unwrap();
    let (result, shown) = browse(&sign_in, "&deny=1").await;
    assert!(text(result).contains("not allowed"));
    assert!(shown.contains("It failed"), "{shown}");
    assert!(text(sign_in.finish().await).contains("Start a new one"));

    // An answer to another sign-in is passed over; the right one counts.
    let sign_in = start(service, "words", None).await.unwrap();
    let page = sign_in.page();
    let browser = tokio::task::spawn_blocking(move || {
        let back = get(&page).1;
        let mut wrong = url::Url::parse(&back).unwrap();
        wrong.set_query(Some("code=stolen&state=wrong"));
        assert_eq!(get(wrong.as_str()).0, 400);
        get(&back)
    });
    sign_in.finish().await.unwrap();
    let (status, shown) = browser.await.unwrap();
    assert!(status == 200 && shown.contains("All done"), "{shown}");

    // The port is taken while one is open, and free once it is given up,
    // before or while it waits.
    let sign_in = start(service, "words", None).await.unwrap();
    assert!(sign_in.page().contains(&redirect_address(service).unwrap().replace(':', "%3A").replace('/', "%2F")));
    assert!(text(refused("words").await).contains("Another sign-in"));
    drop(sign_in);
    let sign_in = start(service, "words", None).await.unwrap();
    let waiting = tokio::time::timeout(std::time::Duration::from_millis(100), sign_in.finish()).await;
    assert!(waiting.is_err());
    refused("words").await.unwrap();

    // The secret goes with the code and with every renewal.
    let sign_in = start(service, "words-with-secret", Some("wrong")).await.unwrap();
    let said = text(browse(&sign_in, "").await.0);
    assert!(said.contains("client ID") && !said.contains("wrong"), "{said}");
    let sign_in = start(service, "words-with-secret", Some(" played-secret ")).await.unwrap();
    let mine = browse(&sign_in, "").await.0.unwrap();
    let phone = Phone::with_vault();
    phone.vault.connect_backup(mine, "mine".into(), PASSPHRASE.into()).await.unwrap();
    assert_eq!(phone.vault.recovery_sheet().unwrap().client_secret.as_deref(), Some("played-secret"));
    // Sealed: the row does not show it.
    let row = phone.store().get_setting("sync_dropbox_grant").unwrap().unwrap();
    assert!(!row.contains("played-secret") && !row.contains("refresh_token"));
    let before = DROPBOX.renewals();
    phone.start().await;
    phone.settled().await;
    assert!(DROPBOX.renewals() > before);
    assert_eq!(problem(&phone), None);
}

/// A vault that the first released app connected, which knew GitHub only.
#[tokio::test(flavor = "multi_thread")]
async fn a_backup_from_before_there_was_a_choice_goes_on() {
    let phone = Phone::with_vault();
    phone.add("server", None);
    {
        let store = phone.store();
        store.set_sync_cloud_grant("github", r#"{"access_token":"github_pat_1"}"#).unwrap();
        store.set_sync_sftp_passphrase(PASSPHRASE).unwrap();
        for (key, value) in [
            ("sync_github_account", r#"{"id":"42","name":"me"}"#),
            ("sync_github_repo", "me/before"),
            ("sync_cloud_folder", "mine"),
            ("sync_passwords", "true"),
            ("mobile_backup_last_success", "1"),
            ("mobile_backup_last_error", ""),
        ] {
            store.set_setting(key, value).unwrap();
        }
    }
    let status = phone.vault.backup_status().unwrap().unwrap();
    assert_eq!((status.service, status.repository.as_str()), (BackupService::GitHub, "me/before"));
    phone.start().await;
    phone.settled().await;
    assert_eq!(problem(&phone), None);
    let there = |repository: &github::Repository| repository.file(SNAPSHOT).is_some();
    assert!(GITHUB.repository("me/before", |r| there(r)));

    let elsewhere = BackupAccount::github("github_pat_2".into(), "elsewhere".into()).await.unwrap();
    assert!(text(phone.vault.reconnect_backup(elsewhere).await).contains("me/before"));
    let again = BackupAccount::github("github_pat_2".into(), "before".into()).await.unwrap();
    phone.vault.reconnect_backup(again).await.unwrap();
    let grant = phone.store().get_sync_cloud_grant("github").unwrap().unwrap();
    assert_eq!(grant, r#"{"access_token":"github_pat_2"}"#);
    phone.vault.disconnect_backup().unwrap();
    assert!(phone.vault.backup_status().unwrap().is_none());
}

#[test]
fn the_engine_decides_which_services_there_are() {
    let services = backup_services();
    for service in [BackupService::GitHub, BackupService::OneDrive, BackupService::Dropbox] {
        assert!(services.contains(&service), "{service:?}");
    }
}
