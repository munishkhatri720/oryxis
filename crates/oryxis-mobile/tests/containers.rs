//! The containers of a server: a real Docker daemon, behind a real sshd.
#![cfg(target_os = "linux")]

mod common;

use std::io::{BufRead as _, BufReader};
use std::path::Path;
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::Arc;
use std::time::Duration;

use common::view::{wait_for, View};
use common::{host, Answer, Server};
use oryxis_mobile::{
    ContainerAccess, ContainerAction, ContainerHealth, ContainerHost, ContainerLogs, ContainerState, ContainerTool,
    HostAuth, HostDraft, HostKeyDecision, KeyKind, KeyModifiers, LogEnd, LogFilter, LogLevel, LogLine, LogListener,
    MobileVault,
};

/// The daemon of `docker.sh`, with what it starts there.
struct Docker {
    process: Child,
    input: Option<ChildStdin>,
    address: String,
}

impl Docker {
    fn start() -> Self {
        let script = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/docker.sh");
        let mut process = Command::new(script).stdin(Stdio::piped()).stdout(Stdio::piped()).spawn().unwrap();
        let mut address = String::new();
        BufReader::new(process.stdout.take().unwrap()).read_line(&mut address).unwrap();
        assert!(address.starts_with("unix://"), "no daemon: it needs root, dockerd and bash");
        Self { input: process.stdin.take(), process, address: address.trim().into() }
    }

    fn run(&self, arguments: &[&str]) -> String {
        let ran = Command::new("docker").env("DOCKER_HOST", &self.address).args(arguments).output().unwrap();
        assert!(ran.status.success(), "{arguments:?}: {}", String::from_utf8_lossy(&ran.stderr));
        String::from_utf8(ran.stdout).unwrap().trim().into()
    }
}

impl Drop for Docker {
    fn drop(&mut self) {
        drop(self.input.take());
        let _ = self.process.wait();
    }
}

struct Phone {
    vault: Arc<MobileVault>,
    host: String,
    server: Server,
    _dir: tempfile::TempDir,
}

impl Phone {
    /// `options` go into the configuration of the server.
    fn new(options: &str) -> Self {
        let dir = tempfile::tempdir().unwrap();
        let vault = MobileVault::open(dir.path().join("vault.db").display().to_string()).unwrap();
        vault.create("correct horse".into()).unwrap();
        let key = vault.generate_key("phone".into(), KeyKind::Ed25519).unwrap();
        let server = Server::start_with(&vault.keys().unwrap()[0].public_key, options);
        let user = String::from_utf8(Command::new("whoami").output().unwrap().stdout).unwrap();
        let draft = HostDraft {
            username: Some(user.trim().into()),
            auth: HostAuth::Key,
            key_id: Some(key),
            ..host("127.0.0.1", server.port)
        };
        let host = vault.save_host(draft).unwrap();
        Self { vault, host, server, _dir: dir }
    }

    async fn containers(&self) -> Arc<ContainerHost> {
        self.vault.containers(self.host.clone(), Answer::new(HostKeyDecision::Once)).await.unwrap()
    }
}

/// Whether anything on this machine still follows the log of a container.
fn follows(id: &str) -> bool {
    let all = std::fs::read_dir("/proc").unwrap().flatten();
    all.filter_map(|entry| std::fs::read(entry.path().join("cmdline")).ok())
        .map(|line| String::from_utf8_lossy(&line).replace('\0', " "))
        .any(|line| line.contains("logs --follow") && line.contains(id))
}

async fn until(what: &str, mut condition: impl AsyncFnMut() -> bool) {
    let seen = async {
        while !condition().await {
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
    };
    tokio::time::timeout(Duration::from_secs(20), seen).await.unwrap_or_else(|_| panic!("never: {what}"));
}

#[derive(Default)]
struct Told(tokio::sync::Notify);

impl LogListener for Told {
    fn updated(&self) {
        self.0.notify_one();
    }
}

/// The app's side of a log.
struct Shown {
    logs: Arc<ContainerLogs>,
    told: Arc<Told>,
    lines: Vec<LogLine>,
}

impl Shown {
    async fn new(containers: &ContainerHost, ids: &[&str], tail: u32, since: Option<u32>) -> Self {
        let told = Arc::new(Told::default());
        let ids = ids.iter().map(ToString::to_string).collect();
        Self { logs: containers.logs(ids, tail, since, told.clone()).await.unwrap(), told, lines: Vec::new() }
    }

    fn read(&mut self) {
        loop {
            let changes = self.logs.changes();
            self.lines.drain(..changes.dropped as usize);
            self.lines.truncate(changes.kept as usize);
            self.lines.extend(changes.added);
            if !changes.more {
                return;
            }
        }
    }

    fn has(&self, text: &str) -> bool {
        self.lines.iter().any(|line| line.text.contains(text))
    }

    /// Only as often as it is told, or a listener that is not called would
    /// go unnoticed.
    async fn wait(&mut self, what: &str, mut condition: impl FnMut(&Self) -> bool) {
        let seen = async {
            loop {
                self.read();
                if condition(self) {
                    return;
                }
                self.told.0.notified().await;
            }
        };
        if tokio::time::timeout(Duration::from_secs(20), seen).await.is_err() {
            panic!("never: {what}, {:?} {:#?}", self.logs.ended(), self.lines);
        }
    }

    fn level(&self, text: &str) -> LogLevel {
        self.lines.iter().find(|line| line.text.contains(text)).unwrap_or_else(|| panic!("{text}")).level
    }
}

fn everything() -> LogFilter {
    use LogLevel::*;
    LogFilter {
        levels: vec![Trace, Debug, Info, Warn, Error, Fatal, Unknown],
        text: String::new(),
        regex: false,
        case_sensitive: false,
        exclude: String::new(),
        stdout: true,
        stderr: true,
    }
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs root and Docker (dockerd), run with --ignored"]
async fn the_containers_of_a_server_are_managed() {
    let docker = Docker::start();
    let phone = Phone::new(&format!("SetEnv DOCKER_HOST={}", docker.address));
    let containers = phone.containers().await;
    assert!(containers.list().await.is_err(), "nothing was looked for yet");
    assert_eq!(containers.find(false).await.unwrap(), ContainerAccess::Ready { tool: ContainerTool::Docker });

    let all = containers.list().await.unwrap();
    let names: Vec<_> = all.iter().map(|c| c.name.as_str()).collect();
    assert_eq!(names, ["backup", "cache", "shop-api-1", "shop-db-1", "shop-web-1"]);
    let states: Vec<_> = all.iter().map(|c| c.state).collect();
    use ContainerState::*;
    assert_eq!(states, [Exited, Paused, Running, Running, Running]);
    assert_eq!((all[0].project.as_deref(), all[2].project.as_deref()), (None, Some("shop")));
    assert!(all[2].ports[0].starts_with("127.0.0.1:") && all[2].ports[0].ends_with("→8000"), "{:?}", all[2].ports);
    assert_eq!(all[4].ports.len(), 1);
    let named = |name: &str| all.iter().find(|c| c.name == name).unwrap().id.clone();
    let find = async |name: &str| containers.list().await.unwrap().into_iter().find(|c| c.name == name);
    until("a healthy database", async || {
        find("shop-db-1").await.unwrap().health == Some(ContainerHealth::Healthy)
    })
    .await;

    let loads = containers.loads().await.unwrap();
    assert_eq!(loads.len(), 4);
    let load = loads.iter().find(|l| l.id == named("shop-web-1")).unwrap();
    assert!(load.cpu_percent.is_some() && load.memory.unwrap() > 0);

    let details = containers.details(named("shop-db-1")).await.unwrap();
    assert_eq!((details.image.as_str(), details.restart_policy.as_str()), ("oryxis/plain:1", "always"));
    assert!(details.created.is_some() && details.exit_code.is_none());
    assert_eq!((details.mounts[0].source.as_str(), details.mounts[0].target.as_str()), ("shop_db", "/data"));
    assert_eq!(details.networks[0].name, "shop_default");
    assert!(details.networks[0].address.is_some());
    assert!(details.environment.iter().any(|v| v.name == "POSTGRES_PASSWORD" && v.value == "hunter2"));
    assert_eq!(containers.details(named("backup")).await.unwrap().exit_code, Some(3));

    let act = async |name: &str, action| containers.act(named(name), action).await;
    let state = async |name: &str| find(name).await.unwrap().state;
    act("cache", ContainerAction::Unpause).await.unwrap();
    assert_eq!(state("cache").await, Running);
    act("cache", ContainerAction::Pause).await.unwrap();
    assert_eq!(state("cache").await, Paused);
    act("shop-web-1", ContainerAction::Stop).await.unwrap();
    assert_eq!(state("shop-web-1").await, Exited);
    act("shop-web-1", ContainerAction::Start).await.unwrap();
    act("shop-web-1", ContainerAction::Restart).await.unwrap();
    assert_eq!(state("shop-web-1").await, Running);
    // What docker says against it is what the person reads.
    let careful = ContainerAction::Remove { force: false, volumes: false };
    let said = act("shop-web-1", careful).await.unwrap_err().to_string();
    assert!(said.contains("running") && !said.starts_with("Error"), "{said}");
    act("shop-web-1", ContainerAction::Remove { force: true, volumes: true }).await.unwrap();
    act("backup", careful).await.unwrap();
    assert!(find("shop-web-1").await.is_none() && find("backup").await.is_none());
    assert!(act("backup", ContainerAction::Start).await.unwrap_err().to_string().contains("No such container"));
    for injected in ["", "a; touch /tmp/x", "$(id)", "--all", "shop-db-1"] {
        assert!(containers.act(injected.into(), ContainerAction::Stop).await.is_err());
        assert!(containers.shell_command(injected.into()).is_err());
    }

    let storage = containers.storage().await.unwrap();
    let images: Vec<_> = storage.images.iter().map(|i| (i.reference.as_str(), i.used)).collect();
    assert_eq!(images, [("oryxis/plain:1", Some(true)), ("oryxis/shell:1", Some(true)), ("oryxis/unused:2", Some(false))]);
    let volumes: Vec<_> = storage.volumes.iter().map(|v| (v.name.as_str(), v.used, v.size.is_some())).collect();
    assert_eq!(volumes, [("shop_db", true, true), ("shop_forgotten", false, true)]);
    assert!(containers.remove_volumes(vec!["shop_db".into()]).await.unwrap_err().to_string().contains("in use"));
    assert!(containers.remove_volumes(vec!["--force".into()]).await.is_err());
    containers.remove_volumes(vec!["shop_forgotten".into()]).await.unwrap();
    assert!(containers.remove_image("oryxis/plain:1".into()).await.is_err());
    containers.prune_images(false).await.unwrap();
    assert_eq!(containers.storage().await.unwrap().images.len(), 3, "all of them have tags");
    containers.prune_images(true).await.unwrap();
    let left = containers.storage().await.unwrap();
    assert_eq!((left.images.len(), left.volumes.len()), (2, 1));

    // A shell in a container, bash where there is one.
    for (name, shell) in [("shop-api-1", "bash"), ("shop-db-1", "sh")] {
        let view = Arc::new(View::default());
        let command = containers.shell_command(named(name)).unwrap();
        let session = phone
            .vault
            .connect_container(phone.host.clone(), command, 100, 30, Answer::new(HostKeyDecision::Once), view.clone())
            .await
            .unwrap();
        session.text("echo in-$0-$HOSTNAME-$((1+1))\n".into(), KeyModifiers::default());
        wait_for(&session, &view, &format!("in-{shell}-{}-2\n", &named(name)[..12])).await;
        session.disconnect();
    }
    containers.disconnect().await;
    assert!(containers.list().await.is_err());
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs root and Docker (dockerd), run with --ignored"]
async fn logs_are_followed_until_they_are_not_wanted() {
    let docker = Docker::start();
    let phone = Phone::new(&format!("SetEnv DOCKER_HOST={}", docker.address));
    let containers = phone.containers().await;
    containers.find(false).await.unwrap();
    let ids: Vec<_> = containers
        .list()
        .await
        .unwrap()
        .into_iter()
        .filter(|c| c.project.is_some())
        .map(|c| (c.name, c.id))
        .collect();
    let id = |name: &str| ids.iter().find(|(n, _)| n == name).unwrap().1.as_str();
    let (api, db, web) = (id("shop-api-1"), id("shop-db-1"), id("shop-web-1"));

    // A whole project, in the order of its times.
    let mut shown = Shown::new(&containers, &[api, db, web], 1000, None).await;
    shown.wait("all three", |s| s.has("checkout failed") && s.has("STATEMENT") && s.has("upstream timed out")).await;
    assert!(shown.lines.is_sorted_by_key(|line| line.time));
    assert_eq!(shown.lines.iter().find(|l| l.text.contains("STATEMENT")).unwrap().source, 1);
    assert_eq!(shown.level("Payments.java"), LogLevel::Error);
    assert_eq!(shown.level("cache warmed"), LogLevel::Debug);
    assert_eq!(shown.level("STATEMENT"), LogLevel::Error);
    assert_eq!(shown.level("[notice]"), LogLevel::Info);
    assert_eq!(shown.level("GET /products/1 "), LogLevel::Unknown);
    let green = shown.lines.iter().find(|l| l.text.contains("Configuration complete")).unwrap();
    assert!(!green.stderr && green.text.starts_with("/docker-entrypoint.sh"));
    // Lines that are written now.
    let last = shown.lines.iter().rfind(|l| l.source == 2).unwrap().id;
    shown.wait("the next request", |s| s.lines.iter().any(|l| l.source == 2 && l.id > last && l.text.contains("GET"))).await;

    // Only some of them, and what is new is only counted while it is paused.
    let filter = LogFilter { text: "/products/\\d+".into(), regex: true, ..everything() };
    shown.logs.set_filter(filter).unwrap();
    shown.read();
    assert!(!shown.lines.is_empty() && shown.lines.iter().all(|l| l.source == 2 && l.matches.len() == 2));
    let before = shown.lines.len();
    until("two more", async || shown.logs.waiting() >= 2).await;
    assert_eq!(shown.lines.len(), before);
    shown.read();
    assert!(shown.lines.len() >= before + 2);
    assert_eq!(shown.logs.ended(), None);

    // Its end is one on the server too, also for one that says nothing more.
    assert!(follows(db));
    shown.logs.stop();
    until("the end of the commands", async || !ids.iter().any(|(_, id)| follows(id))).await;
    drop(shown);

    let some = Shown::new(&containers, &[db], 2, Some(60)).await;
    let mut some = some;
    some.wait("the last two", |s| s.lines.len() == 2).await;
    assert!(some.lines[1].text.contains("STATEMENT"));
    // A log that is let go of is ended as well.
    drop(some);
    until("the end of that", async || !follows(db)).await;

    // A container that ends, and one that is gone.
    let mut short = Shown::new(&containers, &[&docker.run(&["ps", "-aq", "--no-trunc", "--filter", "name=backup"])], 100, None).await;
    short.wait("its end", |s| s.logs.ended().is_some()).await;
    assert_eq!(short.logs.ended(), Some(LogEnd::Stopped));
    assert_eq!((short.level("no space"), short.lines[0].stderr), (LogLevel::Fatal, true));
    let mut gone = Shown::new(&containers, &[&"0".repeat(64)], 100, None).await;
    gone.wait("the refusal", |s| s.logs.ended().is_some()).await;
    let Some(LogEnd::Failed { reason }) = gone.logs.ended() else { panic!("{:?}", gone.logs.ended()) };
    assert!(reason.contains("No such container"), "{reason}");
    assert!(gone.lines.is_empty());

    // Far more than fits: the newest stay, and one that nobody reads holds
    // up nothing but itself.
    let flood = docker.run(&["run", "-d", "--network", "none", "oryxis/plain:1", "sh", "-c", "seq 1 400000; exec sleep 100000"]);
    until("the flood", async || docker.run(&["logs", "--tail", "1", &flood]) == "400000").await;
    let mut held = Shown::new(&containers, &[&flood], 10_000, None).await;
    held.wait("the last line", |s| s.has("400000")).await;
    assert_eq!((held.lines.len(), held.lines[0].text.as_str()), (10_000, "390001"));
    held.logs.set_reading(false);
    docker.run(&["exec", "-d", &flood, "sh", "-c", "seq 1 400000 >/proc/1/fd/1; echo after >/proc/1/fd/1"]);
    until("more than the window", async || docker.run(&["logs", "--tail", "1", &flood]) == "after").await;
    for _ in 0..3 {
        assert_eq!(containers.list().await.unwrap().len(), 6);
    }
    // One piece may have been on its way.
    assert!(held.logs.waiting() <= 10_000);
    held.read();
    assert!(!held.has("after"));
    held.logs.set_reading(true);
    held.wait("what was held back", |s| s.has("after")).await;
    assert_eq!(held.lines.len(), 10_000);

    // A lost connection says so, and leaves nothing behind.
    phone.server.cut();
    held.wait("the loss", |s| s.logs.ended().is_some()).await;
    assert_eq!(held.logs.ended(), Some(LogEnd::ConnectionLost));
    until("the end of the last command", async || !follows(&flood)).await;
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs root and Docker (dockerd), run with --ignored"]
async fn it_is_told_why_there_are_no_containers() {
    let docker = Docker::start();
    let dir = tempfile::tempdir().unwrap();
    // The server does this to every command it is sent.
    let through = |name: &str, script: &str| {
        let path = dir.path().join(name);
        std::fs::write(&path, format!("#!/bin/sh\n{script}\n")).unwrap();
        use std::os::unix::fs::PermissionsExt as _;
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
        Phone::new(&format!("SetEnv DOCKER_HOST={}\nForceCommand {}", docker.address, path.display()))
    };

    let without = through(
        "without",
        r#"exec unshare -m sh -c 'for tool in docker podman; do
            at=$(command -v $tool) && mount --bind /dev/null "$(readlink -f "$at")"
        done; exec sh -c "$SSH_ORIGINAL_COMMAND"'"#,
    );
    assert_eq!(without.containers().await.find(false).await.unwrap(), ContainerAccess::NotInstalled);

    let stopped = Phone::new("SetEnv DOCKER_HOST=unix:///run/no-such.sock");
    let ContainerAccess::NotRunning { reason } = stopped.containers().await.find(false).await.unwrap() else { panic!() };
    assert!(reason.contains("/run/no-such.sock"), "{reason}");

    // A user who may not talk to the daemon, and may not use sudo either.
    let as_nobody = r#"setpriv --reuid=65534 --regid=65534 --clear-groups sh -c "$SSH_ORIGINAL_COMMAND""#;
    // The daemon's folder is closed to others, and so would be its socket.
    let open = Path::new(docker.address.strip_prefix("unix://").unwrap()).parent().unwrap();
    Command::new("chmod").arg("711").arg(open).status().unwrap();
    let nobody = through("nobody", &format!("exec {as_nobody}"));
    let containers = nobody.containers().await;
    let access = containers.find(false).await.unwrap();
    assert!(matches!(access, ContainerAccess::NotAllowed { .. }), "{access:?}");
    let access = containers.find(true).await.unwrap();
    assert!(matches!(access, ContainerAccess::SudoRefused { .. }), "{access:?}");
    assert!(containers.list().await.is_err());

    // The same user, with a sudo that lets them.
    let rules = dir.path().join("sudoers");
    std::fs::write(&rules, "Defaults env_keep += \"DOCKER_HOST\"\n#65534 ALL=(ALL) NOPASSWD: ALL\n").unwrap();
    let sudoer = through(
        "sudoer",
        &format!(
            "chown root:root {0}; chmod 440 {0}\nexport RULES={0}\nexec unshare -m sh -c 'mount --bind \"$RULES\" /etc/sudoers; exec {as_nobody}'",
            rules.display()
        ),
    );
    let containers = sudoer.containers().await;
    assert!(matches!(containers.find(false).await.unwrap(), ContainerAccess::NotAllowed { .. }));
    assert_eq!(containers.find(true).await.unwrap(), ContainerAccess::Ready { tool: ContainerTool::Docker });
    let db = containers.list().await.unwrap().into_iter().find(|c| c.name == "shop-db-1").unwrap().id;
    assert!(containers.shell_command(db.clone()).unwrap().starts_with("sudo -n docker exec -it "));
    // What root runs ends as well, and this one says nothing by itself.
    let mut shown = Shown::new(&containers, &[&db], 10, None).await;
    shown.wait("the log", |s| s.has("STATEMENT")).await;
    assert!(follows(&db));
    shown.logs.stop();
    until("the end of the command", async || !follows(&db)).await;
}
