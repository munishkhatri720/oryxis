//! Makes sense of what docker and podman print. All of it is a server's
//! text: bounded, and never part of a command unless it passed `is_*` here.

use serde::Deserialize;
use serde_json::Value;

use crate::EnvironmentVariable;

/// CHOSEN: more than anybody looks through on a phone.
const MAX_ROWS: usize = 2_000;
/// CHOSEN: rows of one container, such as its variables.
const MAX_PARTS: usize = 500;
const MAX_NAME: usize = 256;
/// CHOSEN: a variable can hold a certificate, a command a script.
const MAX_LONG: usize = 8 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ContainerState {
    Running,
    Paused,
    Restarting,
    Created,
    Exited,
    /// Dead, or being removed.
    Other,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ContainerHealth {
    Healthy,
    Unhealthy,
    Starting,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Container {
    pub id: String,
    pub name: String,
    pub image: String,
    pub state: ContainerState,
    pub health: Option<ContainerHealth>,
    /// In docker's words: `Up 3 hours (healthy)`.
    pub status: String,
    /// Those that the host answers at: `8080→80`.
    pub ports: Vec<String>,
    /// The compose project it belongs to.
    pub project: Option<String>,
}

/// What a running container uses right now.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ContainerLoad {
    pub id: String,
    /// Of one processor, so several of them make more than 100.
    pub cpu_percent: Option<f32>,
    pub memory: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ContainerMount {
    /// `volume`, `bind` or `tmpfs`.
    pub kind: String,
    /// The volume's name, or the path on the host.
    pub source: String,
    pub target: String,
    pub writable: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ContainerNetwork {
    pub name: String,
    pub address: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ContainerDetails {
    pub image: String,
    pub command: String,
    /// Milliseconds since 1970.
    pub created: Option<i64>,
    pub started: Option<i64>,
    /// Of a container that ended.
    pub exit_code: Option<i64>,
    pub restarts: u32,
    /// `no`, `always`, `unless-stopped` or `on-failure`.
    pub restart_policy: String,
    pub ports: Vec<String>,
    pub mounts: Vec<ContainerMount>,
    pub networks: Vec<ContainerNetwork>,
    /// The values are often secrets: shown only when asked for.
    pub environment: Vec<EnvironmentVariable>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ContainerImage {
    /// What to name it by to remove it.
    pub reference: String,
    /// `None` for one that no tag points to any more.
    pub name: Option<String>,
    pub size: String,
    /// `7 months ago`
    pub age: String,
    /// `None` when that is not told.
    pub used: Option<bool>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ContainerVolume {
    pub name: String,
    pub size: Option<String>,
    pub used: bool,
}

/// Without what would change how the text around it reads.
fn text(raw: &str, most: usize) -> String {
    super::line::clean(raw.as_bytes()).chars().take(most).collect()
}

fn name(raw: &str) -> String {
    text(raw, MAX_NAME)
}

/// Docker writes the whole id; podman's `stats` half of it.
pub(super) fn is_id(id: &str) -> bool {
    (12..=64).contains(&id.len()) && id.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// The names docker allows for a volume.
pub(super) fn is_name(name: &str) -> bool {
    name.len() <= 255
        && name.starts_with(|c: char| c.is_ascii_alphanumeric())
        && name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
}

/// `registry:5000/name:tag`, or an id with or without its kind.
pub(super) fn is_reference(name: &str) -> bool {
    name.len() <= 512
        && name.starts_with(|c: char| c.is_ascii_alphanumeric())
        && name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-' | b'/' | b':' | b'@'))
}

/// One JSON object on each line. A line that is not one is passed over.
fn rows<'a, T: Deserialize<'a>>(output: &'a str) -> impl Iterator<Item = T> {
    output.lines().filter_map(|line| serde_json::from_str(line).ok()).take(MAX_ROWS)
}

fn state(status: &str) -> ContainerState {
    let first = status.split([' ', '(']).next().unwrap_or_default();
    match first.to_ascii_lowercase().as_str() {
        "up" if status.contains("(Paused)") => ContainerState::Paused,
        "up" | "running" => ContainerState::Running,
        "paused" => ContainerState::Paused,
        "restarting" => ContainerState::Restarting,
        "created" | "initialized" | "configured" => ContainerState::Created,
        "exited" | "stopped" => ContainerState::Exited,
        _ => ContainerState::Other,
    }
}

fn health(status: &str) -> Option<ContainerHealth> {
    if status.contains("(healthy)") {
        Some(ContainerHealth::Healthy)
    } else if status.contains("(unhealthy)") {
        Some(ContainerHealth::Unhealthy)
    } else if status.contains("(health: starting)") || status.contains("(starting)") {
        Some(ContainerHealth::Starting)
    } else {
        None
    }
}

/// `host` answers at `outside` for `inside`, which is `80/tcp`.
fn port(host: &str, outside: &str, inside: &str) -> String {
    // Everywhere, in either kind of address: the usual case needs no words.
    let host = match host {
        "" | "0.0.0.0" | "::" | "[::]" | ":::" => String::new(),
        host if host.contains(':') && !host.starts_with('[') => format!("[{host}]:"),
        host => format!("{host}:"),
    };
    name(&format!("{host}{outside}→{}", inside.trim_end_matches("/tcp")))
}

fn unique(all: impl Iterator<Item = String>) -> Vec<String> {
    let mut kept: Vec<String> = Vec::new();
    for one in all.take(MAX_PARTS) {
        if !kept.contains(&one) {
            kept.push(one);
        }
    }
    kept
}

/// `0.0.0.0:8080->80/tcp, [::]:8080->80/tcp, 443/tcp`
fn published(ports: &str) -> Vec<String> {
    unique(ports.split(", ").filter_map(|one| {
        let (outside, inside) = one.split_once("->")?;
        let (host, outside) = outside.rsplit_once(':').unwrap_or(("", outside));
        Some(port(host, outside, inside))
    }))
}

const PROJECT: &str = "com.docker.compose.project";

#[derive(Deserialize)]
struct ContainerRow {
    id: String,
    names: String,
    image: String,
    status: String,
    ports: String,
    /// The project itself from docker, all labels from podman.
    project: Value,
}

/// Docker's own template language. Podman cannot name one label in it.
pub(super) fn container_format(podman: bool) -> String {
    let project = if podman { ".Labels".into() } else { format!("(.Label \"{PROJECT}\")") };
    format!(
        r#"{{"id":{{{{json .ID}}}},"names":{{{{json .Names}}}},"image":{{{{json .Image}}}},"status":{{{{json .Status}}}},"ports":{{{{json .Ports}}}},"project":{{{{json {project}}}}}}}"#
    )
}

pub(super) fn containers(output: &str) -> Vec<Container> {
    let mut all: Vec<_> = rows::<ContainerRow>(output)
        .filter(|row| is_id(&row.id))
        .map(|row| Container {
            // A container linked to from others has several.
            name: name(row.names.split(',').min_by_key(|n| n.len()).unwrap_or_default()),
            image: name(&row.image),
            state: state(&row.status),
            health: health(&row.status),
            status: name(&row.status),
            ports: published(&row.ports),
            project: match &row.project {
                Value::String(project) => Some(project.as_str()),
                labels => labels.get(PROJECT).and_then(Value::as_str),
            }
            .map(name)
            .filter(|p| !p.is_empty()),
            id: row.id,
        })
        .collect();
    all.sort_by_cached_key(|c| c.name.to_lowercase());
    all
}

#[derive(Deserialize)]
struct LoadRow {
    id: String,
    cpu: String,
    memory: String,
}

pub(super) const LOAD_FORMAT: &str = r#"{"id":{{json .ID}},"cpu":{{json .CPUPerc}},"memory":{{json .MemUsage}}}"#;

pub(super) fn loads(output: &str) -> Vec<ContainerLoad> {
    rows::<LoadRow>(output)
        .filter(|row| is_id(&row.id))
        .map(|row| ContainerLoad {
            cpu_percent: row.cpu.trim_end_matches('%').parse().ok().filter(|p: &f32| p.is_finite() && *p >= 0.0),
            memory: row.memory.split(" / ").next().and_then(bytes),
            id: row.id,
        })
        .collect()
}

/// `1.566MiB` or `270.3kB`
fn bytes(size: &str) -> Option<u64> {
    let unit = size.find(|c: char| c.is_ascii_alphabetic())?;
    let (number, unit) = size.split_at(unit);
    let step: f64 = if unit.contains('i') { 1024.0 } else { 1000.0 };
    let power = match unit.bytes().next()?.to_ascii_lowercase() {
        b'b' => 0,
        b'k' => 1,
        b'm' => 2,
        b'g' => 3,
        b't' => 4,
        _ => return None,
    };
    let number: f64 = number.trim().parse().ok()?;
    Some((number * step.powi(power)) as u64)
}

fn time(value: &Value) -> Option<i64> {
    let time = chrono::DateTime::parse_from_rfc3339(value.as_str()?).ok()?.timestamp_millis();
    // Docker's word for never is the year 1.
    (time > 0).then_some(time)
}

/// As it would be typed, so that its parts can be told apart.
fn command(path: &Value, arguments: &Value) -> String {
    let all = path.as_str().into_iter().chain(arguments.as_array().into_iter().flatten().filter_map(Value::as_str));
    let words = all.map(|word| {
        let plain = !word.is_empty() && !word.contains(|c: char| c.is_whitespace() || "'\"$`\\|&;<>()*?#~".contains(c));
        if plain { word.to_owned() } else { oryxis_ssh::shell_word(word) }
    });
    let all = words.collect::<Vec<_>>().join(" ");
    // Lines stay lines: it is often a script.
    all.lines().map(|line| text(line, MAX_LONG)).collect::<Vec<_>>().join("\n").chars().take(MAX_LONG).collect()
}

/// Of `docker container inspect`, for one container.
pub(super) fn details(output: &str) -> Option<ContainerDetails> {
    let all: Value = serde_json::from_str(output).ok()?;
    let it = all.get(0)?;
    let at = |path: &str| it.pointer(path).unwrap_or(&Value::Null);
    let word = |value: &Value| name(value.as_str().unwrap_or_default());
    let fields = |path: &str| at(path).as_object().into_iter().flatten().take(MAX_PARTS);
    let list = |path: &str| at(path).as_array().into_iter().flatten().take(MAX_PARTS);
    let bindings = |path: &str| {
        unique(fields(path).flat_map(|(inside, outside)| {
            outside.as_array().into_iter().flatten().map(move |one| {
                let part = |key: &str| one.get(key).and_then(Value::as_str).unwrap_or_default();
                port(part("HostIp"), part("HostPort"), inside)
            })
        }))
    };
    // Those of a stopped container are only in its settings.
    let ports = Some(bindings("/NetworkSettings/Ports")).filter(|p| !p.is_empty());
    let running = at("/State/Running").as_bool().unwrap_or(false);
    let policy = Some(word(at("/HostConfig/RestartPolicy/Name"))).filter(|p| !p.is_empty());
    Some(ContainerDetails {
        image: word(at("/Config/Image")),
        command: command(at("/Path"), at("/Args")),
        created: time(at("/Created")),
        started: time(at("/State/StartedAt")),
        exit_code: at("/State/ExitCode").as_i64().filter(|_| !running && time(at("/State/FinishedAt")).is_some()),
        restarts: at("/RestartCount").as_u64().unwrap_or(0).try_into().unwrap_or(u32::MAX),
        restart_policy: policy.unwrap_or_else(|| "no".into()),
        ports: ports.unwrap_or_else(|| bindings("/HostConfig/PortBindings")),
        mounts: list("/Mounts")
            .map(|mount| {
                let part = |key: &str| mount.get(key).map(word).unwrap_or_default();
                let volume = part("Name");
                ContainerMount {
                    kind: part("Type"),
                    source: if volume.is_empty() { part("Source") } else { volume },
                    target: part("Destination"),
                    writable: mount.get("RW").and_then(Value::as_bool).unwrap_or(true),
                }
            })
            .collect(),
        networks: fields("/NetworkSettings/Networks")
            .map(|(name_, network)| {
                let address = ["IPAddress", "GlobalIPv6Address"].iter().find_map(|key| {
                    network.get(*key).map(word).filter(|a| !a.is_empty())
                });
                ContainerNetwork { name: name(name_), address }
            })
            .collect(),
        environment: list("/Config/Env")
            .filter_map(Value::as_str)
            .map(|one| {
                let (key, value) = one.split_once('=').unwrap_or((one, ""));
                EnvironmentVariable { name: name(key), value: value.chars().take(MAX_LONG).collect() }
            })
            .collect(),
    })
}

#[derive(Deserialize)]
struct ImageRow {
    #[serde(alias = "ID")]
    id: String,
    #[serde(alias = "Repository")]
    repository: String,
    #[serde(alias = "Tag")]
    tag: String,
    #[serde(alias = "Size")]
    size: String,
    #[serde(alias = "CreatedSince")]
    age: String,
    /// A number, from docker in quotes.
    #[serde(alias = "Containers", default)]
    containers: Value,
}

#[derive(Deserialize)]
struct VolumeRow {
    #[serde(alias = "Name")]
    name: String,
    #[serde(alias = "Size", default)]
    size: Option<String>,
    #[serde(alias = "Links", default)]
    links: Option<String>,
}

#[derive(Deserialize)]
struct Usage {
    images: Option<Vec<ImageRow>>,
    volumes: Option<Vec<VolumeRow>>,
}

/// For `docker system df -v`, which is the only one that measures volumes.
pub(super) const USAGE_FORMAT: &str = r#"{"images":{{json .Images}},"volumes":{{json .Volumes}}}"#;
/// For podman, which cannot say that in JSON.
pub(super) const IMAGE_FORMAT: &str = r#"{"id":{{json .ID}},"repository":{{json .Repository}},"tag":{{json .Tag}},"size":{{json .Size}},"age":{{json .CreatedSince}},"containers":{{json .Containers}}}"#;

fn image(row: ImageRow) -> Option<ContainerImage> {
    let untagged = [&row.repository, &row.tag].iter().any(|part| part.is_empty() || *part == "<none>");
    let tagged = format!("{}:{}", row.repository, row.tag);
    // By its tag: by its id, one with several tags stays.
    let reference = if untagged { row.id } else { tagged.clone() };
    let used = match &row.containers {
        Value::String(count) => count.parse::<u64>().ok(),
        count => count.as_u64(),
    };
    is_reference(&reference).then(|| ContainerImage {
        reference,
        name: (!untagged).then(|| name(&tagged)),
        size: name(&row.size),
        age: name(&row.age),
        used: used.map(|count| count > 0),
    })
}

fn sorted(mut images: Vec<ContainerImage>, mut volumes: Vec<ContainerVolume>) -> Storage {
    images.sort_by_cached_key(|i| (i.name.is_none(), i.name.as_ref().map(|n| n.to_lowercase())));
    volumes.sort_by_cached_key(|v| v.name.to_lowercase());
    (images, volumes)
}

type Storage = (Vec<ContainerImage>, Vec<ContainerVolume>);

pub(super) fn usage(output: &str) -> Option<Storage> {
    let usage: Usage = serde_json::from_str(output.trim()).ok()?;
    let volumes = usage.volumes.unwrap_or_default().into_iter().take(MAX_ROWS).filter(|row| is_name(&row.name));
    Some(sorted(
        usage.images.unwrap_or_default().into_iter().take(MAX_ROWS).filter_map(image).collect(),
        volumes
            .map(|row| ContainerVolume {
                size: row.size.map(|s| name(&s)).filter(|s| s != "N/A"),
                // In doubt it is used: unused ones can be removed at once.
                used: row.links.as_deref() != Some("0"),
                name: row.name,
            })
            .collect(),
    ))
}

/// The same from three lists: images, names of volumes, and those of them
/// that nothing uses.
pub(super) fn listed(images: &str, volumes: &str, unused: &str) -> Storage {
    let unused: Vec<_> = unused.lines().map(str::trim).collect();
    let volumes = volumes.lines().map(str::trim).filter(|v| is_name(v)).take(MAX_ROWS);
    sorted(
        rows(images).filter_map(image).collect(),
        volumes.map(|v| ContainerVolume { name: v.into(), size: None, used: !unused.contains(&v) }).collect(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    const ID: &str = "77fabc721a126a4d485e244ed630f42e8825d620d25fae6fa824ad261046355c";

    // The outputs here are docker's 29.10.2 and podman's 4.9.3.

    #[test]
    fn the_containers_of_both_are_read() {
        let docker = format!(
            r#"{{"id":"{ID}","names":"web","image":"busybox","status":"Up 2 seconds (health: starting)","ports":"0.0.0.0:18080-\u003e80/tcp, [::]:18080-\u003e80/tcp, 127.0.0.1:18443-\u003e443/udp, 9000/tcp","project":"shop"}}
not JSON
{{"id":"$(reboot)","names":"x","image":"x","status":"Up","ports":"","project":""}}
{{"id":"{ID}","names":"old","image":"busybox","status":"Exited (137) 2 days ago","ports":"","project":""}}
"#
        );
        let all = containers(&docker);
        assert_eq!(all.len(), 2);
        assert_eq!((all[0].name.as_str(), all[0].state, all[0].project.clone()), ("old", ContainerState::Exited, None));
        assert_eq!(all[1].ports, ["18080→80", "127.0.0.1:18443→443/udp"]);
        assert_eq!((all[1].state, all[1].health), (ContainerState::Running, Some(ContainerHealth::Starting)));
        assert_eq!(all[1].project.as_deref(), Some("shop"));

        let podman = format!(
            r#"{{"id":"{ID}","names":"pweb","image":"docker.io/library/busybox:latest","status":"Up 2 seconds","ports":"","project":{{"a":"b","com.docker.compose.project":"shop"}}}}
{{"id":"{ID}","names":"pold","image":"x","status":"Paused","ports":"","project":null}}"#
        );
        let all = containers(&podman);
        assert_eq!((all[0].state, all[0].project.clone()), (ContainerState::Paused, None));
        assert_eq!(all[1].project.as_deref(), Some("shop"));
        for (status, expected) in [
            ("Up 3 hours (Paused)", ContainerState::Paused),
            ("Up 3 hours (unhealthy)", ContainerState::Running),
            ("Restarting (1) 2 seconds ago", ContainerState::Restarting),
            ("Created", ContainerState::Created),
            ("Removal In Progress", ContainerState::Other),
            ("Dead", ContainerState::Other),
        ] {
            assert_eq!(state(status), expected, "{status}");
        }
    }

    #[test]
    fn the_load_is_read() {
        let short = &ID[..12];
        let all = loads(&format!(
            r#"{{"id":"{ID}","cpu":"0.03%","memory":"1.5MiB / 15.71GiB"}}
{{"id":"{short}","cpu":"250.00%","memory":"270.3kB / 16.87GB"}}
{{"id":"{ID}","cpu":"--","memory":"-- / --"}}"#
        ));
        assert_eq!((all[0].cpu_percent, all[0].memory), (Some(0.03), Some(1_572_864)));
        assert_eq!((all[1].cpu_percent, all[1].memory), (Some(250.0), Some(270_300)));
        assert_eq!((all[2].cpu_percent, all[2].memory), (None, None));
    }

    #[test]
    fn the_details_are_read() {
        let inspected = r#"[{"Created":"2026-12-30T03:55:40.704588537Z","Path":"sh","Args":["-c","echo \"$A\"\nsleep 1"],
            "State":{"Running":false,"ExitCode":137,"StartedAt":"2026-12-30T03:55:41Z","FinishedAt":"2026-12-30T03:55:42Z"},
            "RestartCount":2,"HostConfig":{"RestartPolicy":{"Name":"unless-stopped"},
            "PortBindings":{"80/tcp":[{"HostIp":"","HostPort":"18080"}],"443/udp":null}},
            "Mounts":[{"Type":"volume","Name":"data","Source":"/var/lib","Destination":"/data","RW":true},
                      {"Type":"bind","Source":"/etc","Destination":"/etc","RW":false}],
            "Config":{"Image":"busybox","Env":["SECRET=hunter2","A=b=c","EMPTY="]},
            "NetworkSettings":{"Ports":{},"Networks":{"bridge":{"IPAddress":"172.17.0.2"},"host":{"IPAddress":""}}}}]"#;
        let it = details(inspected).unwrap();
        assert_eq!(it.command, "sh -c 'echo \"$A\"\nsleep 1'");
        assert_eq!((it.exit_code, it.restarts, it.restart_policy.as_str()), (Some(137), 2, "unless-stopped"));
        assert_eq!(it.created, Some(1_798_602_940_704));
        assert_eq!(it.ports, ["18080→80"]);
        assert_eq!((it.mounts[0].source.as_str(), it.mounts[1].source.as_str()), ("data", "/etc"));
        assert!(it.mounts[0].writable && !it.mounts[1].writable);
        assert_eq!((it.networks[0].address.as_deref(), it.networks[1].address.as_deref()), (Some("172.17.0.2"), None));
        let variables: Vec<_> = it.environment.iter().map(|v| (v.name.as_str(), v.value.as_str())).collect();
        assert_eq!(variables, [("SECRET", "hunter2"), ("A", "b=c"), ("EMPTY", "")]);
        // A container that never ran, with nothing filled in.
        let empty = details(r#"[{"Created":"0001-01-01T00:00:00Z","State":{"ExitCode":0,"FinishedAt":"0001-01-01T00:00:00Z"},"Mounts":null}]"#);
        let empty = empty.unwrap();
        assert!(empty.exit_code.is_none() && empty.created.is_none() && empty.restart_policy == "no");
        assert!(details("[]").is_none() && details("").is_none());
    }

    #[test]
    fn images_and_volumes_are_read() {
        let docker = r#"{"images":[{"Containers":"2","CreatedSince":"7 months ago","ID":"sha256:850f","Repository":"busybox","Size":"6.8MB","Tag":"latest","UniqueSize":"6.805MB"},
            {"Containers":"0","CreatedSince":"1 day ago","ID":"sha256:0a","Repository":"<none>","Size":"1GB","Tag":"<none>"},
            {"Containers":"0","CreatedSince":"","ID":"x","Repository":"-f","Size":"","Tag":"a"}],
            "volumes":[{"Links":"1","Name":"data","Size":"0B"},{"Links":"0","Name":"old","Size":"3MB"},{"Links":"0","Name":"--force","Size":"3MB"}]}"#;
        let (images, volumes) = usage(docker).unwrap();
        let seen: Vec<_> = images.iter().map(|i| (i.reference.as_str(), i.name.as_deref(), i.used)).collect();
        assert_eq!(seen, [("busybox:latest", Some("busybox:latest"), Some(true)), ("sha256:0a", None, Some(false))]);
        assert_eq!(volumes.iter().map(|v| (v.name.as_str(), v.used)).collect::<Vec<_>>(), [("data", true), ("old", false)]);
        assert_eq!(usage(r#"{"images":null,"volumes":null}"#).unwrap(), (vec![], vec![]));

        let podman = r#"{"id":"62fb","repository":"docker.io/library/busybox","tag":"latest","size":"4.69 MB","age":"7 months ago","containers":2}"#;
        let (images, volumes) = listed(podman, "pdata\nold\n", "old\n");
        assert_eq!((images[0].used, images[0].size.as_str()), (Some(true), "4.69 MB"));
        assert_eq!((volumes[0].used, volumes[1].used), (false, true));
    }

    #[test]
    fn nothing_else_becomes_part_of_a_command() {
        assert!(is_id(ID) && is_id(&ID[..12]) && is_name("shop_data.1") && is_reference("ghcr.io:443/a/b:1@sha256:0a"));
        for bad in ["", "-f", "a b", "a;b", "$(a)", "a'b", "a\nb", "ä"] {
            assert!(!is_id(bad) && !is_name(bad) && !is_reference(bad), "{bad:?}");
        }
        assert!(!is_name("a/b") && !is_id("ABCDEF012345") && !is_id(&ID[..11]));
    }
}
