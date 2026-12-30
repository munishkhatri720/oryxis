//! Sharing a service from a real server, through a played `cloudflared`.
#![cfg(target_os = "linux")]

mod common;

use std::os::unix::fs::{symlink, PermissionsExt};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::routing::get;
use common::{host, Answer, Server};
use oryxis_mobile::{
    HostDraft, HostKeyDecision, KeyKind, MobileVault, ServiceSharing, ShareDraft, ShareRisk,
};
use sha2::Digest as _;

const PLAYED: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/played");

/// A server whose programs and home directory are this test's own.
struct Machine {
    vault: Arc<MobileVault>,
    server: Server,
    id: String,
    home: PathBuf,
    bin: PathBuf,
    _dir: tempfile::TempDir,
}

impl Machine {
    fn new(programs: &[&str]) -> Self {
        let dir = tempfile::tempdir().unwrap();
        // A name that a careless script trips over.
        let home = dir.path().join("a home's $dir");
        let bin = dir.path().join("bin");
        std::fs::create_dir(&home).unwrap();
        std::fs::create_dir(&bin).unwrap();
        for program in programs {
            symlink(format!("{PLAYED}/{program}"), bin.join(program)).unwrap();
        }
        let vault = MobileVault::open(dir.path().join("vault.db").display().to_string()).unwrap();
        vault.create("correct horse".into()).unwrap();
        let key = vault.generate_key("phone".into(), KeyKind::Ed25519).unwrap();
        let more = format!(
            "SetEnv \"HOME={}\" PATH={}:/usr/bin:/bin TUNNEL_TOKEN=of-another-tunnel",
            home.display(),
            bin.display()
        );
        let server = Server::start_with(&vault.keys().unwrap()[0].public_key, &more);
        let user = Command::new("whoami").output().unwrap().stdout;
        let draft = HostDraft {
            username: Some(String::from_utf8(user).unwrap().trim().into()),
            key_id: Some(key),
            ..host("127.0.0.1", server.port)
        };
        let id = vault.save_host(draft).unwrap();
        Self { vault, server, id, home, bin, _dir: dir }
    }

    async fn sharing(&self) -> Arc<ServiceSharing> {
        self.vault.sharing(self.id.clone(), Answer::new(HostKeyDecision::Trust)).await.unwrap()
    }

    fn played(&self, how: &str) {
        std::fs::write(self.home.join("played"), how).unwrap();
    }

    fn shares(&self) -> PathBuf {
        self.home.join(".oryxis-shares")
    }

    fn pid_of(&self, id: &str) -> String {
        std::fs::read_to_string(self.shares().join(id).join("pid")).unwrap().trim().to_owned()
    }

    /// What `cloudflared` was started with.
    fn asked(&self) -> String {
        std::fs::read_to_string(self.home.join("asked")).unwrap()
    }
}

fn runs(pid: &str) -> bool {
    // Without a command line it is a zombie, over but not yet counted.
    std::fs::read(format!("/proc/{pid}/cmdline")).is_ok_and(|line| !line.is_empty())
}

async fn until(what: &str, seconds: u64, mut come: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(seconds);
    while !come() {
        assert!(Instant::now() < deadline, "{what}: never");
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}

fn draft(seconds: u32) -> ShareDraft {
    ShareDraft {
        address: "127.0.0.1".into(),
        port: 3000,
        https: false,
        any_certificate: false,
        host_header: None,
        seconds,
    }
}

fn empty(dir: &Path) -> bool {
    std::fs::read_dir(dir).unwrap().next().is_none()
}

#[tokio::test(flavor = "multi_thread")]
async fn a_share_opens_is_seen_extended_and_stopped() {
    let machine = Machine::new(&["cloudflared", "ss"]);
    // The person's own tunnel, which is none of this app's business.
    let own = machine.home.join(".cloudflared");
    std::fs::create_dir(&own).unwrap();
    std::fs::write(own.join("config.yml"), "tunnel: mine\n").unwrap();

    let sharing = machine.sharing().await;
    let seen = sharing.look().await.unwrap();
    let tool = seen.tool.unwrap();
    assert!(tool.version.contains("2026.12.2") && !tool.fetched);
    assert!(seen.shares.is_empty());
    let ports: Vec<_> = seen.services.iter().map(|s| (s.port, s.address.as_str(), s.process.as_deref(), s.risk)).collect();
    assert_eq!(
        ports,
        [
            (22, "127.0.0.1", None, Some(ShareRisk::Login)),
            (3000, "127.0.0.1", Some("node"), None),
            (5432, "192.168.1.10", Some("postgres"), Some(ShareRisk::Data)),
            (8080, "127.0.0.1", Some("nginx"), None),
        ]
    );
    // Looking leaves nothing behind.
    assert!(!machine.shares().exists());

    let wanted = ShareDraft {
        https: true,
        any_certificate: true,
        host_header: Some("app.test".into()),
        ..draft(900)
    };
    let share = sharing.start(wanted).await.unwrap();
    assert_eq!(share.link.as_deref(), Some("https://played-by-a-test.trycloudflare.com"));
    assert!((880..=900).contains(&share.seconds_left), "{}", share.seconds_left);
    let asked = machine.asked();
    assert!(asked.contains("--url https://127.0.0.1:3000 --http-host-header app.test --no-tls-verify"), "{asked}");
    let environment = std::fs::read_to_string(machine.home.join("environment")).unwrap();
    assert!(!environment.contains("TUNNEL_TOKEN"));
    assert_eq!(std::fs::read_to_string(own.join("config.yml")).unwrap(), "tunnel: mine\n");
    for dir in [machine.shares(), machine.shares().join(&share.id)] {
        assert_eq!(std::fs::metadata(&dir).unwrap().permissions().mode() & 0o777, 0o700);
    }

    // From another device, over a connection of its own.
    let other = machine.sharing().await;
    let shares = other.look().await.unwrap().shares;
    assert_eq!(shares.len(), 1);
    assert_eq!((&shares[0].id, &shares[0].link), (&share.id, &share.link));
    assert_eq!(shares[0].host_header.as_deref(), Some("app.test"));
    assert!(shares[0].any_certificate);

    let later = other.extend(share.id.clone(), 3600).await.unwrap();
    assert_eq!(later.link, share.link);
    assert!((4400..=4500).contains(&later.seconds_left));
    // Not for ever, though.
    let latest = other.extend(share.id.clone(), 7 * 24 * 3600).await.unwrap();
    assert!(latest.seconds_left <= 7 * 24 * 3600);

    let pid = machine.pid_of(&share.id);
    assert!(runs(&pid));
    other.stop(share.id.clone()).await.unwrap();
    assert!(!runs(&pid));
    assert!(sharing.look().await.unwrap().shares.is_empty());
    assert!(empty(&machine.shares()));
    // Once more is no error, and an extension of nothing is one.
    sharing.stop(share.id.clone()).await.unwrap();
    assert!(sharing.extend(share.id, 60).await.is_err());
}

#[tokio::test(flavor = "multi_thread")]
async fn the_server_ends_it_when_nobody_is_there() {
    let machine = Machine::new(&["cloudflared"]);
    // Even one that does not listen when told to end.
    machine.played("stubborn");
    let share = machine.sharing().await.start(draft(8)).await.unwrap();
    let pid = machine.pid_of(&share.id);
    // The phone is gone, and with it every connection.
    machine.server.cut();
    tokio::time::sleep(Duration::from_secs(1)).await;
    assert!(runs(&pid), "a lost connection ended the share");
    until("the end", 25, || !runs(&pid)).await;
    until("a clean server", 5, || empty(&machine.shares())).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn an_extended_share_outlives_its_first_end() {
    let machine = Machine::new(&["cloudflared"]);
    let sharing = machine.sharing().await;
    let share = sharing.start(draft(6)).await.unwrap();
    let pid = machine.pid_of(&share.id);
    sharing.extend(share.id.clone(), 8).await.unwrap();
    tokio::time::sleep(Duration::from_secs(7)).await;
    assert!(runs(&pid));
    until("the end", 15, || !runs(&pid)).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn a_number_that_went_to_another_process_is_left_alone() {
    let machine = Machine::new(&["cloudflared"]);
    let sharing = machine.sharing().await;
    let share = sharing.start(draft(900)).await.unwrap();
    let pid = machine.pid_of(&share.id);
    let mut other = Command::new("sleep").arg("600").spawn().unwrap();
    std::fs::write(machine.shares().join(&share.id).join("pid"), other.id().to_string()).unwrap();
    sharing.stop(share.id.clone()).await.unwrap();
    assert!(runs(&other.id().to_string()), "somebody else's process was ended");
    other.kill().unwrap();
    other.wait().unwrap();
    // The watcher knows the number from before.
    until("the end", 10, || !runs(&pid)).await;

    // After a restart of the server: the files, and no process.
    let share = sharing.start(draft(900)).await.unwrap();
    let dir = machine.shares().join(&share.id);
    let pid = machine.pid_of(&share.id);
    assert!(Command::new("kill").args(["-KILL", &pid]).status().unwrap().success());
    until("its own notice", 10, || dir.join("over").exists()).await;
    assert!(sharing.look().await.unwrap().shares.is_empty());
    std::fs::write(dir.join("started"), "1000000000\n").unwrap();
    sharing.look().await.unwrap();
    assert!(empty(&machine.shares()));
}

#[tokio::test(flavor = "multi_thread")]
async fn a_share_whose_watcher_was_killed_ends_at_the_next_look() {
    let machine = Machine::new(&["cloudflared"]);
    let sharing = machine.sharing().await;
    let share = sharing.start(draft(6)).await.unwrap();
    let pid = machine.pid_of(&share.id);
    let watcher = format!("watch.sh {}", machine.shares().join(&share.id).display());
    // `$` and the rest are no pattern here.
    let pattern: String =
        watcher.chars().map(|c| if c.is_ascii_alphanumeric() || c == '/' { c.to_string() } else { ".".into() }).collect();
    assert!(Command::new("pkill").args(["-KILL", "-f", &pattern]).status().unwrap().success());
    tokio::time::sleep(Duration::from_secs(8)).await;
    // Only for this is there the `timeout` above it.
    let parent = std::fs::read_to_string(format!("/proc/{pid}/stat")).unwrap();
    let parent = parent.rsplit_once(") ").unwrap().1.split(' ').nth(1).unwrap().to_owned();
    let above = std::fs::read(format!("/proc/{parent}/cmdline")).unwrap();
    assert!(String::from_utf8_lossy(&above).starts_with("timeout\x00604800\0"));
    assert!(sharing.look().await.unwrap().shares.is_empty());
    assert!(!runs(&pid));
}

#[tokio::test(flavor = "multi_thread")]
async fn a_tunnel_that_does_not_open_says_why() {
    let machine = Machine::new(&["cloudflared"]);
    machine.played("refused");
    let sharing = machine.sharing().await;
    let error = sharing.start(draft(900)).await.unwrap_err().to_string();
    assert!(error.contains("failed to request quick Tunnel") && error.contains("no such host"), "{error}");
    assert!(empty(&machine.shares()));

    // A link alone is not enough: it leads nowhere yet.
    machine.played("offline");
    let waiting = tokio::time::timeout(Duration::from_secs(5), sharing.start(draft(900))).await;
    assert!(waiting.is_err());
    // Who left the page finds it, and can end it.
    let shares = sharing.look().await.unwrap().shares;
    assert_eq!((shares.len(), &shares[0].link), (1, &None));
    let pid = machine.pid_of(&shares[0].id);
    sharing.stop(shares[0].id.clone()).await.unwrap();
    assert!(!runs(&pid));

    for wrong in [draft(0), draft(8 * 24 * 3600), ShareDraft { address: "x; touch /tmp/no".into(), ..draft(60) }] {
        assert!(sharing.start(wrong).await.is_err());
    }
    assert!(sharing.stop("../../etc".into()).await.is_err());
}

/// GitHub's answer about the latest release, in the shape its API documents.
async fn github(release: serde_json::Value) -> String {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = format!("http://{}", listener.local_addr().unwrap());
    let app = axum::Router::new()
        .route("/repos/cloudflare/cloudflared/releases/latest", get(move || async move { axum::Json(release) }));
    tokio::spawn(async move { axum::serve(listener, app).await });
    address
}

#[tokio::test(flavor = "multi_thread")]
async fn a_missing_cloudflared_is_fetched_only_when_told_to() {
    let machine = Machine::new(&[]);
    let sharing = machine.sharing().await;
    let seen = sharing.look().await.unwrap();
    assert!(seen.tool.is_none() && seen.fetchable);
    assert!(seen.install.contains("https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-"));
    let error = sharing.start(draft(60)).await.unwrap_err().to_string();
    assert!(error.contains("not installed"), "{error}");
    assert!(!machine.shares().join("bin").exists());

    // The server's curl, which has the played file for that address only.
    let curl = "#!/bin/sh\necho \"$*\" > \"$HOME/curled\"\nwhile [ $# -gt 1 ]; do [ \"$1\" = -o ] && out=$2; shift; done\n\
                case $1 in https://github.com/cloudflare/cloudflared/releases/download/2026.12.2/cloudflared-linux-*) ;; *) exit 22 ;; esac\n\
                exec cat PLAYED/cloudflared > \"$out\"\n";
    std::fs::write(machine.bin.join("curl"), curl.replace("PLAYED", PLAYED)).unwrap();
    std::fs::set_permissions(machine.bin.join("curl"), PermissionsExt::from_mode(0o755)).unwrap();

    let file = std::fs::read(format!("{PLAYED}/cloudflared")).unwrap();
    let checksum: String = sha2::Sha256::digest(&file).iter().map(|b| format!("{b:02x}")).collect();
    let assets: Vec<_> = ["amd64", "arm64", "arm", "386"]
        .iter()
        .map(|arch| {
            serde_json::json!({
                "name": format!("cloudflared-linux-{arch}"), "size": file.len(), "digest": format!("sha256:{checksum}"),
            })
        })
        .collect();
    let played = github(serde_json::json!({ "tag_name": "2026.12.2", "body": "Notes", "assets": assets })).await;
    // SAFETY: the only test of this file that reads or sets it.
    unsafe { std::env::set_var("ORYXIS_TEST_CLOUDFLARED", played) };
    let release = sharing.find_tool().await.unwrap();
    assert_eq!((release.version.as_str(), release.checksum.as_str()), ("2026.12.2", checksum.as_str()));
    assert!(!machine.shares().join("bin").exists());

    let mut wrong = release.clone();
    wrong.checksum = "0".repeat(64);
    let error = sharing.fetch_tool(wrong).await.unwrap_err().to_string();
    assert!(error.contains("does not match"), "{error}");
    assert!(empty(&machine.shares().join("bin")));

    sharing.fetch_tool(release).await.unwrap();
    let curled = std::fs::read_to_string(machine.home.join("curled")).unwrap();
    assert!(curled.contains("--proto =https --proto-redir =https"), "{curled}");
    let tool = sharing.look().await.unwrap().tool.unwrap();
    assert!(tool.fetched);
    let share = sharing.start(draft(900)).await.unwrap();
    sharing.stop(share.id).await.unwrap();
    sharing.remove_tool().await.unwrap();
    assert!(sharing.look().await.unwrap().tool.is_none());
    assert!(!machine.shares().exists());
}
