//! A service of a server, on the internet for a while: a "quick tunnel" of
//! Cloudflare's, run by `cloudflared` on the server itself. The end is kept
//! there too, by `share.sh`, so it comes whatever happens to this phone.

use std::sync::Arc;
use std::time::Duration;

use oryxis_core::monitor::probe;
use oryxis_ssh::{MonitorConn, SshError};
use serde::Deserialize;

use crate::vault::parse_id;
use crate::web::{line, Service};
use crate::{dial, prompts, ConnectPrompts, MobileError, MobileVault};

const SCRIPT: &str = include_str!("share.sh");
/// Every login shell knows this much; the rest goes to its input.
const SHELL: &str = "exec sh -s";

/// CHOSEN: a link that takes longer to open a channel is as good as lost.
const OPEN_TIMEOUT: Duration = Duration::from_secs(10);
/// CHOSEN: the script itself waits up to 12 seconds for a process to end.
const RUN_TIMEOUT: Duration = Duration::from_secs(40);
/// Longer than the script gives the download.
const FETCH_TIMEOUT: Duration = Duration::from_secs(320);
/// CHOSEN: where UDP is blocked cloudflared tries that for a while first.
const UP_TIMEOUT: Duration = Duration::from_secs(90);
/// CHOSEN: "for a while". No share outlives this, extended or not.
const LONGEST: u32 = 7 * 24 * 3600;
/// CHOSEN: the server says how many there are.
const MAX_SERVICES: usize = 200;
const MAX_SHARES: usize = 50;
const MAX_RELEASE: usize = 2 * 1024 * 1024;

/// What strangers could do through a port, beyond seeing a page.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ShareRisk {
    /// A login to the machine or its screen.
    Login,
    /// A database or a file share.
    Data,
    /// Control of the machine's containers or cluster.
    Control,
}

/// A TCP port that something listens on.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ListeningService {
    pub port: u16,
    /// Where the server itself reaches it.
    pub address: String,
    /// Only known for the processes of the person logged in.
    pub process: Option<String>,
    pub risk: Option<ShareRisk>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ShareTool {
    pub path: String,
    pub version: String,
    /// Put there by this app, which can take it away again.
    pub fetched: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Share {
    pub id: String,
    /// `None` until the link leads somewhere.
    pub link: Option<String>,
    pub target: String,
    pub host_header: Option<String>,
    pub any_certificate: bool,
    /// By the server's clock, which is the one that ends it.
    pub seconds_left: u32,
}

/// What a server has to share, and shares.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ShareOverview {
    /// `None` where `cloudflared` is not installed.
    pub tool: Option<ShareTool>,
    /// There is a release that this app could fetch for this server.
    pub fetchable: bool,
    /// How a person installs it themselves.
    pub install: String,
    pub services: Vec<ListeningService>,
    pub shares: Vec<Share>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ShareDraft {
    pub address: String,
    pub port: u16,
    pub https: bool,
    /// Take whatever certificate the service shows, a self-signed one too.
    pub any_certificate: bool,
    pub host_header: Option<String>,
    pub seconds: u32,
}

/// A release of `cloudflared` as Cloudflare publishes it, to say yes to.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ToolRelease {
    pub version: String,
    pub url: String,
    pub bytes: u64,
    /// SHA-256, from the release's own page.
    pub checksum: String,
    /// Where it would go on the server.
    pub destination: String,
}

/// By the port alone, for one that was typed.
#[uniffi::export]
pub fn share_risk(port: u16) -> Option<ShareRisk> {
    match port {
        22 | 23 | 512..=514 | 3389 | 5900..=5909 | 5985 | 5986 => Some(ShareRisk::Login),
        111 | 139 | 389 | 445 | 636 | 873 | 1433 | 1521 | 2049 | 3306 | 5432 | 5984 | 6379 | 6432 | 7474 | 7687
        | 8086 | 9042 | 9200 | 9300 | 11211 | 27017..=27019 | 33060 => Some(ShareRisk::Data),
        2375..=2380 | 6443 | 8200 | 8500 | 10250 | 10255 => Some(ShareRisk::Control),
        _ => None,
    }
}

fn risk(port: u16, process: Option<&str>) -> Option<ShareRisk> {
    let named = process.and_then(|name| match name {
        "sshd" | "dropbear" | "telnetd" | "xrdp" | "Xvnc" | "x11vnc" => Some(ShareRisk::Login),
        "postgres" | "mysqld" | "mariadbd" | "redis-server" | "valkey-server" | "mongod" | "memcached" | "smbd" => {
            Some(ShareRisk::Data)
        }
        "dockerd" | "containerd" | "etcd" | "kubelet" | "kube-apiserver" => Some(ShareRisk::Control),
        _ => None,
    });
    named.or_else(|| share_risk(port))
}

/// A connection to a server that shares things.
#[derive(uniffi::Object)]
pub struct ServiceSharing {
    connection: MonitorConn,
}

/// A word of `sh`, whatever is in it.
fn quoted(word: &str) -> String {
    format!("'{}'", word.replace('\'', r"'\''"))
}

fn invalid(text: &str) -> MobileError {
    MobileError::Invalid(text.to_owned())
}

/// `--url` of a draft. The alphabets are narrow because the address ends
/// up in a URL; the shell is kept out by `quoted`.
fn target(draft: &ShareDraft) -> Result<String, MobileError> {
    let address = draft.address.trim().trim_start_matches('[').trim_end_matches(']');
    let v6 = address.parse::<std::net::Ipv6Addr>().is_ok();
    let name = !address.is_empty()
        && address.len() <= 253
        && address.starts_with(|c: char| c.is_ascii_alphanumeric())
        && address.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_'));
    if !v6 && !name {
        return Err(invalid("The address is a name or an IP address, without a path"));
    }
    if draft.port == 0 {
        return Err(invalid("The port is a number from 1 to 65535"));
    }
    let scheme = if draft.https { "https" } else { "http" };
    Ok(if v6 {
        format!("{scheme}://[{address}]:{}", draft.port)
    } else {
        format!("{scheme}://{address}:{}", draft.port)
    })
}

fn header(draft: &ShareDraft) -> Result<&str, MobileError> {
    let header = draft.host_header.as_deref().unwrap_or_default().trim();
    let fine = |c: char| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_' | ':' | '[' | ']');
    if header.len() > 253 || !header.chars().all(fine) {
        return Err(invalid("The Host header is a name, with a port if need be"));
    }
    Ok(header)
}

fn known(id: &str) -> Result<&str, MobileError> {
    if id.len() == 16 && id.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
        Ok(id)
    } else {
        Err(invalid("This is not a share of this app"))
    }
}

/// A quick tunnel's address, and nothing else that a log could hold.
fn link(text: &str) -> Option<String> {
    let name = text.strip_prefix("https://")?.strip_suffix(".trycloudflare.com")?;
    let fine = !name.is_empty() && name.len() <= 63 && name != "api";
    (fine && name.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')).then(|| text.to_owned())
}

#[derive(PartialEq)]
enum State {
    Starting,
    Up,
    Ended,
}

struct Told {
    share: Share,
    state: State,
    why: String,
}

/// The shares in what the script printed. Another program of the same
/// login could have written the files, so none of it is taken as it is.
fn shares(output: &str) -> Vec<Told> {
    let mut all: Vec<Told> = Vec::new();
    for text in output.lines().take_while(|text| *text != "sockets") {
        let (word, rest) = text.split_once(' ').unwrap_or((text, ""));
        if word == "share" {
            if all.len() == MAX_SHARES || known(rest).is_err() {
                break;
            }
            let share = Share {
                id: rest.to_owned(),
                link: None,
                target: String::new(),
                host_header: None,
                any_certificate: false,
                seconds_left: 0,
            };
            all.push(Told { share, state: State::Starting, why: String::new() });
            continue;
        }
        let Some(told) = all.last_mut() else { continue };
        match word {
            "state" if rest == "up" => told.state = State::Up,
            "state" if rest == "ended" => told.state = State::Ended,
            "left" => told.share.seconds_left = rest.parse::<u32>().unwrap_or(0).min(LONGEST),
            "url" => told.share.link = link(rest),
            "target" => told.share.target = line(rest, 300),
            "header" => told.share.host_header = Some(line(rest, 300)).filter(|h| !h.is_empty()),
            "insecure" => told.share.any_certificate = rest == "1",
            "why" => told.why = line(rest, 400),
            _ => {}
        }
    }
    all
}

/// cloudflared's last words without the time and the level before them.
fn reason(why: &str) -> &str {
    [" ERR ", " FTL ", " WRN "].iter().find_map(|level| why.split_once(level)).map_or(why, |(_, text)| text)
}

fn value<'a>(output: &'a str, name: &str) -> Option<&'a str> {
    output
        .lines()
        .take_while(|text| *text != "sockets")
        .find_map(|text| text.strip_prefix(name)?.strip_prefix(' '))
        .filter(|value| !value.is_empty())
}

/// The file of a release for `uname -s` and `uname -m`.
fn asset(system: &str) -> Option<&'static str> {
    let (kernel, machine) = system.split_once(' ')?;
    if kernel != "Linux" {
        return None;
    }
    match machine {
        "x86_64" | "amd64" => Some("cloudflared-linux-amd64"),
        "aarch64" | "arm64" => Some("cloudflared-linux-arm64"),
        "armv5tel" | "armv5tejl" | "armv6l" | "armv7l" | "armv8l" => Some("cloudflared-linux-arm"),
        "i386" | "i486" | "i586" | "i686" => Some("cloudflared-linux-386"),
        _ => None,
    }
}

fn install(system: &str) -> String {
    match asset(system) {
        Some(asset) => format!(
            "curl -fLO https://github.com/cloudflare/cloudflared/releases/latest/download/{asset} && \
             sudo install -m 755 {asset} /usr/local/bin/cloudflared"
        ),
        None if system.starts_with("Darwin") => "brew install cloudflared".into(),
        None if system.starts_with("FreeBSD") => "pkg install cloudflared".into(),
        None => "https://developers.cloudflare.com/cloudflare-one/connections/connect-networks/downloads/".into(),
    }
}

#[derive(Deserialize)]
struct Release {
    tag_name: String,
    #[serde(default)]
    body: Option<String>,
    #[serde(default)]
    assets: Vec<Asset>,
}

#[derive(Deserialize)]
struct Asset {
    name: String,
    #[serde(default)]
    size: u64,
    /// `sha256:…`, which GitHub works out for itself.
    #[serde(default)]
    digest: Option<String>,
}

fn sha256(text: &str) -> Option<String> {
    let text = text.trim();
    (text.len() == 64 && text.bytes().all(|b| b.is_ascii_hexdigit())).then(|| text.to_ascii_lowercase())
}

impl Release {
    /// The checksum of `asset`: Cloudflare lists them in the text of the
    /// release, GitHub gives its own. Where both do, they have to agree.
    fn checksum(&self, asset: &Asset) -> Option<String> {
        let listed = self.body.iter().flat_map(|body| body.lines()).find_map(|text| {
            let (name, sum) = text.trim().split_once(':')?;
            (name.trim() == asset.name).then(|| sha256(sum)).flatten()
        });
        let counted = asset.digest.as_deref().and_then(|d| d.strip_prefix("sha256:")).and_then(sha256);
        match (listed, counted) {
            (Some(listed), Some(counted)) => (listed == counted).then_some(listed),
            (listed, counted) => listed.or(counted),
        }
    }
}

/// What the script gave up on, in words.
fn failure(output: &str) -> Option<MobileError> {
    let (code, more) = {
        let text = value(output, "failed")?;
        text.split_once(' ').unwrap_or((text, ""))
    };
    Some(MobileError::Connection(match code {
        "home" => "The server did not let this app write to .oryxis-shares in your home directory there".into(),
        "tool" => "cloudflared is not installed on this server".into(),
        "over" => "This share is over already".into(),
        "stop" => "The share did not stop: its process on the server does not end".into(),
        "downloader" => "This server has neither curl nor wget to download with".into(),
        "summer" => "This server has no tool to check the download with, so it was thrown away".into(),
        "checksum" => "The download does not match its published checksum and was thrown away".into(),
        "unusable" => "The download does not run on this server and was thrown away".into(),
        "download" => format!("The server could not download it. {}", line(more, 300)),
        _ => "The server gave an answer that this app does not know".into(),
    }))
}

impl ServiceSharing {
    async fn run(&self, arguments: &[&str], limit: Duration) -> Result<String, MobileError> {
        let words: Vec<String> = arguments.iter().map(|word| quoted(word)).collect();
        let input = format!("set -- {}\n{SCRIPT}", words.join(" "));
        let ran = self.connection.exec_capture(SHELL, Some(input.into_bytes()), OPEN_TIMEOUT, limit, None).await;
        let output = match ran {
            Ok(ran) if ran.stdout.is_empty() && ran.exit_code != 0 => {
                let said = line(ran.stderr.lines().next().unwrap_or_default(), 300);
                return Err(MobileError::Connection(format!("The server did not run the command. {said}")));
            }
            Ok(ran) => ran.stdout,
            Err(SshError::ExecTimeout(_)) => {
                return Err(MobileError::Connection("The server took too long to answer".into()));
            }
            Err(e) => return Err(e.into()),
        };
        failure(&output).map_or(Ok(output), Err)
    }

    async fn system(&self) -> Result<String, MobileError> {
        let output = self.run(&["look"], RUN_TIMEOUT).await?;
        Ok(value(&output, "system").unwrap_or_default().to_owned())
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl ServiceSharing {
    pub async fn look(&self) -> Result<ShareOverview, MobileError> {
        let output = self.run(&["look"], RUN_TIMEOUT).await?;
        let system = value(&output, "system").unwrap_or_default();
        let sockets = output.split_once("\nsockets\n").map_or("", |(_, sockets)| sockets);
        Ok(ShareOverview {
            tool: value(&output, "tool").map(|path| ShareTool {
                path: line(path, 300),
                version: line(value(&output, "version").unwrap_or_default(), 120),
                fetched: value(&output, "fetched").is_some(),
            }),
            fetchable: asset(system).is_some(),
            install: install(system),
            services: probe::parse_listening_ports_any(sockets)
                .into_iter()
                .filter(|port| port.proto == "tcp")
                .take(MAX_SERVICES)
                .map(|port| {
                    let process = port.process.map(|name| line(&name, 60)).filter(|name| !name.is_empty());
                    ListeningService {
                        port: port.port,
                        address: port.bind.map_or_else(|| "127.0.0.1".into(), |bind| line(&bind, 60)),
                        risk: risk(port.port, process.as_deref()),
                        process,
                    }
                })
                .collect(),
            shares: shares(&output).into_iter().map(|told| told.share).collect(),
        })
    }

    /// Comes back once the link works. Who does not wait for that finds the
    /// share in the next `look`.
    pub async fn start(&self, draft: ShareDraft) -> Result<Share, MobileError> {
        let target = target(&draft)?;
        let header = header(&draft)?;
        if draft.seconds == 0 || draft.seconds > LONGEST {
            return Err(invalid("A share lasts up to 7 days"));
        }
        let id = uuid::Uuid::new_v4().simple().to_string()[..16].to_owned();
        let insecure = if draft.https && draft.any_certificate { "1" } else { "0" };
        let (seconds, ceiling) = (draft.seconds.to_string(), LONGEST.to_string());
        self.run(&["start", &id, &seconds, &ceiling, &target, header, insecure], RUN_TIMEOUT).await?;

        let deadline = tokio::time::Instant::now() + UP_TIMEOUT;
        loop {
            tokio::time::sleep(Duration::from_secs(1)).await;
            let output = self.run(&["show", &id], RUN_TIMEOUT).await?;
            match shares(&output).pop() {
                Some(told) if told.state == State::Up && told.share.link.is_some() => return Ok(told.share),
                Some(told) if told.state == State::Ended => {
                    return Err(MobileError::Connection(format!(
                        "cloudflared did not open the tunnel. {}",
                        reason(&told.why)
                    )));
                }
                Some(_) if tokio::time::Instant::now() < deadline => {}
                Some(_) => {
                    self.stop(id).await?;
                    return Err(MobileError::Connection(
                        "cloudflared got no connection to Cloudflare. A firewall of the server may keep it from \
                         reaching port 7844"
                            .into(),
                    ));
                }
                None => return Err(MobileError::Connection("The share ended before its link worked".into())),
            }
        }
    }

    /// Later by `seconds`, with the same link. Its end is the longest there
    /// is where that would be earlier.
    pub async fn extend(&self, id: String, seconds: u32) -> Result<Share, MobileError> {
        let (seconds, ceiling) = (seconds.min(LONGEST).to_string(), LONGEST.to_string());
        let output = self.run(&["extend", known(&id)?, &seconds, &ceiling], RUN_TIMEOUT).await?;
        let told = shares(&output).pop();
        told.map(|told| told.share).ok_or_else(|| MobileError::Connection("This share is over already".into()))
    }

    /// Comes back once its process is gone from the server.
    pub async fn stop(&self, id: String) -> Result<(), MobileError> {
        self.run(&["stop", known(&id)?], RUN_TIMEOUT).await.map(drop)
    }

    /// What `fetch_tool` would download. Only asks GitHub, from this device:
    /// so the checksum does not come over the way the file does.
    pub async fn find_tool(&self) -> Result<ToolRelease, MobileError> {
        let system = self.system().await?;
        let name = asset(&system)
            .ok_or_else(|| invalid("Cloudflare has no download of cloudflared that this app could use on this server"))?;
        let github = Service::at("GitHub", "https://api.github.com", "ORYXIS_TEST_CLOUDFLARED");
        let url = format!("{}/repos/cloudflare/cloudflared/releases/latest", github.base);
        let request = github.client()?.get(url).header("accept", "application/vnd.github+json");
        let (status, body) = github.ask(request, MAX_RELEASE).await?;
        if !status.is_success() {
            return Err(MobileError::Offline(format!("GitHub did not name the latest release ({})", status.as_u16())));
        }
        let release: Release =
            serde_json::from_slice(&body).map_err(|_| invalid("GitHub named the latest release in a way this app does not know"))?;
        let version = release.tag_name.clone();
        let fine = !version.is_empty()
            && version.len() <= 40
            && version.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-'));
        let file = release.assets.iter().find(|file| file.name == name);
        let (true, Some(file)) = (fine, file) else {
            return Err(invalid("The latest release has no file for this server"));
        };
        let checksum = release
            .checksum(file)
            .ok_or_else(|| invalid("The latest release has no checksum to check the download with"))?;
        Ok(ToolRelease {
            url: format!("https://github.com/cloudflare/cloudflared/releases/download/{version}/{name}"),
            version,
            bytes: file.size,
            checksum,
            destination: "~/.oryxis-shares/bin/cloudflared".into(),
        })
    }

    /// Let the server download `release`, after the person said yes to it.
    pub async fn fetch_tool(&self, release: ToolRelease) -> Result<(), MobileError> {
        self.run(&["fetch", &release.url, &release.checksum], FETCH_TIMEOUT).await.map(drop)
    }

    /// Take away what `fetch_tool` put there.
    pub async fn remove_tool(&self) -> Result<(), MobileError> {
        self.run(&["remove"], RUN_TIMEOUT).await.map(drop)
    }

    /// Not `close`: Kotlin's own `close()` frees the object. The shares go
    /// on without it.
    pub async fn disconnect(&self) {
        self.connection.disconnect().await;
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    pub async fn sharing(
        &self,
        host_id: String,
        prompts: Arc<dyn ConnectPrompts>,
    ) -> Result<Arc<ServiceSharing>, MobileError> {
        let plan = dial::plan(&*self.unlocked()?, parse_id(&host_id)?)?;
        let engine = prompts::attach(plan.engine.clone(), self.shared_store(), prompts, &plan.conn.label);
        crate::session::with_room(move || async move {
            let connection =
                engine.connect_monitor(&plan.conn, plan.password(), plan.key(), plan.resolver.as_ref()).await?;
            Ok(Arc::new(ServiceSharing { connection }))
        })
        .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn draft(address: &str) -> ShareDraft {
        ShareDraft {
            address: address.into(),
            port: 8080,
            https: false,
            any_certificate: false,
            host_header: None,
            seconds: 60,
        }
    }

    #[test]
    fn only_an_address_becomes_one() {
        assert_eq!(target(&draft("127.0.0.1")).unwrap(), "http://127.0.0.1:8080");
        assert_eq!(target(&draft("::1")).unwrap(), "http://[::1]:8080");
        assert_eq!(target(&draft("[fe80::1]")).unwrap(), "http://[fe80::1]:8080");
        for wrong in ["", "-x", "a b", "a/b", "a'b", "$(id)", "a;b", "me@host", "a\nb", "::1::"] {
            assert!(target(&draft(wrong)).is_err(), "{wrong:?}");
        }
        let with = |text: &str| ShareDraft { host_header: Some(text.into()), ..draft("localhost") };
        assert_eq!(header(&with(" app.test:80 ")).unwrap(), "app.test:80");
        assert!(header(&with("a\r\nX: y")).is_err());
        assert_eq!(quoted("a'b"), r"'a'\''b'");
    }

    #[test]
    fn only_a_quick_tunnel_is_a_link() {
        assert!(link("https://a-few-random-words.trycloudflare.com").is_some());
        for wrong in ["https://api.trycloudflare.com", "http://a.trycloudflare.com", "https://evil.example/.trycloudflare.com",
            "https://a.b.trycloudflare.com", "https://.trycloudflare.com", ""] {
            assert!(link(wrong).is_none(), "{wrong:?}");
        }
    }

    #[test]
    fn a_checksum_is_published_or_there_is_none() {
        let (a, b) = ("a".repeat(64), "B".repeat(64));
        let release = |body: &str, digest: Option<String>| {
            let file = Asset { name: "cloudflared-linux-arm".into(), size: 1, digest };
            Release { tag_name: "1".into(), body: Some(body.into()), assets: vec![file] }
        };
        let sum = |r: Release| r.checksum(&r.assets[0]);
        // The text as github_message.py of cloudflared writes it.
        let body = format!("### SHA256 Checksums:\n```\ncloudflared-linux-arm64: {b}\ncloudflared-linux-arm: {a}\n```");
        assert_eq!(sum(release(&body, None)), Some(a.clone()));
        assert_eq!(sum(release(&body, Some(format!("sha256:{a}")))), Some(a.clone()));
        assert_eq!(sum(release(&body, Some(format!("sha256:{b}")))), None);
        assert_eq!(sum(release("", Some(format!("sha256:{b}")))), Some(b.to_lowercase()));
        assert_eq!(sum(release("nothing", None)), None);
    }

    #[test]
    fn dangerous_ports_are_known_by_number_or_name() {
        assert_eq!(risk(2375, None), Some(ShareRisk::Control));
        assert_eq!(risk(8022, Some("sshd")), Some(ShareRisk::Login));
        assert_eq!(risk(5432, Some("docker-proxy")), Some(ShareRisk::Data));
        assert_eq!(risk(8080, Some("node")), None);
    }
}
