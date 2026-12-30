//! The devices of a tailnet as hosts, against a played API whose answers
//! have the shape of `testdata/devices.json` in Tailscale's own Go client.

mod common;

use std::sync::{Arc, Mutex, OnceLock};

use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::routing::{get, post};
use base64::Engine as _;
use common::host;
use oryxis_mobile::{HostAuth, HostDraft, MobileError, MobileVault, TailnetDevice, TailnetHosts, TailscaleAccess};

const TOKEN: &str = "tskey-api-kGood-secret";

/// The device named "web" has this address; each test has a server of its own
/// behind the one address the environment can name, told apart by the token.
#[derive(Default)]
struct Played {
    web: Mutex<String>,
}

fn list(web: &str) -> String {
    format!(
        r#"{{"devices": [
        {{"addresses": ["{web}", "fd7a:115c:a1e0:ab12:4843:cd96:6265:6667"], "authorized": true, "clientVersion": "",
          "created": "", "expires": "0001-01-01T00:00:00Z", "hostname": "web", "id": "50052", "nodeId": "nWeb",
          "isExternal": false, "connectedToControl": true, "name": "Web.tail1234.ts.net", "os": "linux",
          "tags": ["tag:server"], "user": "ana@example.com", "futureField": {{"a": [1]}}}},
        {{"addresses": ["100.101.102.104"], "hostname": "Studio", "id": "50053", "nodeId": "nMac",
          "connectedToControl": false, "lastSeen": "2022-04-15T13:25:21Z", "name": "studio.tail1234.ts.net",
          "os": "macOS", "tags": null, "user": "ana@example.com"}},
        {{"addresses": ["not an address"], "hostname": "odd", "id": "50054", "nodeId": "nOdd", "name": "-oProxyCommand=x",
          "os": "linux", "user": "ana@example.com"}},
        {{"addresses": ["100.101.102.105"], "hostname": "bare\u0007", "id": "50055", "name": "", "os": "", "lastSeen": "",
          "user": ""}}
    ]}}"#
    )
}

async fn devices(State(played): State<Arc<Played>>, headers: HeaderMap) -> (StatusCode, String) {
    let given = headers.get("authorization").and_then(|h| h.to_str().ok()).unwrap_or_default();
    let basic = format!("Basic {}", base64::engine::general_purpose::STANDARD.encode(format!("{TOKEN}:")));
    if given == basic || given == "Bearer short-lived" {
        return (StatusCode::OK, list(&played.web.lock().unwrap()));
    }
    if given == "Bearer of-another-scope" {
        return (StatusCode::FORBIDDEN, r#"{"message": "calling actor does not have enough permissions"}"#.into());
    }
    (StatusCode::UNAUTHORIZED, r#"{"message": "API token invalid"}"#.into())
}

async fn token(body: String) -> (StatusCode, String) {
    assert!(body.contains("grant_type=client_credentials"), "{body}");
    let of = |text: &str| format!(r#"{{"access_token": "{text}", "token_type": "Bearer", "expires_in": 3600}}"#);
    if body.contains("client_secret=tskey-client-kGood%2Bsecret") {
        (StatusCode::OK, of("short-lived"))
    } else if body.contains("client_secret=tskey-client-narrow") {
        (StatusCode::OK, of("of-another-scope"))
    } else {
        (StatusCode::UNAUTHORIZED, r#"{"message": "API token invalid"}"#.into())
    }
}

/// One for the whole file: the environment names one address.
fn played() -> Arc<Played> {
    static PLAYED: OnceLock<Arc<Played>> = OnceLock::new();
    PLAYED
        .get_or_init(|| {
            let played = Arc::new(Played::default());
            *played.web.lock().unwrap() = "100.101.102.103".into();
            let state = played.clone();
            let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            listener.set_nonblocking(true).unwrap();
            // SAFETY: the tests of this file wait here before they do anything else.
            unsafe { std::env::set_var("ORYXIS_TEST_TAILSCALE", format!("http://{}", listener.local_addr().unwrap())) };
            std::thread::spawn(move || {
                let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
                runtime.block_on(async {
                    let app = axum::Router::new()
                        .route("/api/v2/tailnet/-/devices", get(devices))
                        .route("/api/v2/oauth/token", post(token))
                        .with_state(state);
                    axum::serve(tokio::net::TcpListener::from_std(listener).unwrap(), app).await.unwrap();
                });
            });
            played
        })
        .clone()
}

fn vault() -> (Arc<MobileVault>, tempfile::TempDir) {
    let dir = tempfile::tempdir().unwrap();
    let vault = MobileVault::open(dir.path().join("vault.db").display().to_string()).unwrap();
    vault.create("correct horse".into()).unwrap();
    (vault, dir)
}

fn api_token(text: &str) -> TailscaleAccess {
    TailscaleAccess::Token { token: text.into() }
}

fn oauth(secret: &str) -> TailscaleAccess {
    TailscaleAccess::Client { id: "kGood".into(), secret: secret.into() }
}

fn how(by_name: bool) -> TailnetHosts {
    TailnetHosts { username: Some(" root ".into()), key_id: None, by_name }
}

fn device(devices: &[TailnetDevice], id: &str) -> TailnetDevice {
    devices.iter().find(|d| d.id == id).unwrap_or_else(|| panic!("no {id} in {devices:?}")).clone()
}

/// The one test that changes what the server says goes through all of it.
#[tokio::test]
async fn devices_become_hosts_and_follow_their_address() {
    let played = played();
    let (vault, dir) = vault();
    // One that was added by hand before.
    let by_hand = vault.save_host(HostDraft { label: "Mine".into(), ..host("STUDIO.tail1234.ts.net.", 22) }).unwrap();

    let devices = vault.connect_tailscale(api_token(&format!(" {TOKEN}\n"))).await.unwrap();
    assert!(vault.has_tailscale().unwrap());
    assert_eq!(devices.len(), 3, "the one without any address is left out: {devices:?}");
    let web = device(&devices, "nWeb");
    assert_eq!((web.label.as_str(), web.name.as_str()), ("web", "web.tail1234.ts.net"));
    assert_eq!((web.online, web.last_seen, web.user.as_str()), (true, None, ""));
    assert_eq!(web.tags, ["tag:server"]);
    let mac = device(&devices, "nMac");
    assert_eq!(mac.last_seen, Some(1_650_029_121));
    assert_eq!(mac.brand.as_ref().unwrap().icon, "macos");
    assert_eq!(mac.host_id.as_deref(), Some(&*by_hand));
    assert_eq!(device(&devices, "50055").label, "bare");

    // The ones that are hosts already are not added twice.
    vault.add_tailnet_devices(devices, how(false)).unwrap();
    let hosts = vault.hosts().unwrap();
    assert_eq!(hosts.len(), 3);
    let added = hosts.iter().find(|h| h.label == "web").unwrap();
    assert_eq!((added.hostname.as_str(), added.username.as_deref(), added.auth), ("100.101.102.103", Some("root"), HostAuth::Auto));

    // The device moves; the host does only once that is asked for.
    *played.web.lock().unwrap() = "100.77.0.1".into();
    let devices = vault.tailnet_devices().await.unwrap();
    let web = device(&devices, "nWeb");
    assert_eq!(web.host_id.as_deref(), Some(&*added.id));
    assert_eq!((web.stale_address.as_deref(), web.new_address.as_deref()), (Some("100.101.102.103"), Some("100.77.0.1")));
    assert!(device(&devices, "nMac").stale_address.is_none());
    let address = || vault.hosts().unwrap().into_iter().find(|h| h.label == "web").unwrap().hostname;
    assert_eq!(address(), "100.101.102.103");
    vault.update_tailnet_hosts(devices).unwrap();
    assert_eq!(address(), "100.77.0.1");

    // An address the person gave it since is theirs.
    let draft = HostDraft { id: Some(added.id.clone()), label: "web".into(), ..host("192.168.1.5", 22) };
    vault.save_host(draft).unwrap();
    let web = device(&vault.tailnet_devices().await.unwrap(), "nWeb");
    assert_eq!((web.host_id.as_deref(), web.stale_address), (Some(&*added.id), None));

    // The access is sealed, and gone once it is forgotten.
    vault.lock();
    assert!(matches!(vault.tailnet_devices().await, Err(MobileError::Locked)));
    for file in std::fs::read_dir(dir.path()).unwrap() {
        let bytes = std::fs::read(file.unwrap().path()).unwrap();
        assert!(!bytes.windows(9).any(|w| w == b"tskey-api"), "the token is readable in the vault's file");
    }
    vault.unlock("correct horse".into()).unwrap();
    vault.disconnect_tailscale().unwrap();
    assert!(!vault.has_tailscale().unwrap());
    assert!(matches!(vault.tailnet_devices().await, Err(MobileError::NotFound(_))));
    assert_eq!(vault.hosts().unwrap().len(), 3);
}

#[tokio::test]
async fn an_oauth_client_reads_the_list() {
    played();
    let (vault, _dir) = vault();
    let devices = vault.connect_tailscale(oauth("tskey-client-kGood+secret")).await.unwrap();
    let web = device(&devices, "nWeb");
    vault.add_tailnet_devices(vec![web], how(true)).unwrap();
    assert_eq!(vault.hosts().unwrap()[0].hostname, "web.tail1234.ts.net");
    assert_eq!(vault.tailnet_devices().await.unwrap().len(), 3);
}

#[tokio::test]
async fn an_access_that_does_not_work_is_not_kept() {
    played();
    let (vault, _dir) = vault();
    for (access, why) in [
        (api_token("tskey-api-old"), "expired or been revoked"),
        (oauth("tskey-client-bad"), "expired or been revoked"),
        (oauth("tskey-client-narrow"), "devices:core:read"),
        (api_token("tskey-auth-k1"), "auth key"),
        (api_token("tskey-client-k1"), "client ID"),
        (api_token("two words"), "not a complete"),
        (api_token(""), "not a complete"),
    ] {
        let error = vault.connect_tailscale(access).await.unwrap_err().to_string();
        assert!(error.contains(why), "{error}");
        assert!(!error.contains("tskey-api-old") && !error.contains("client-bad"), "{error}");
        assert!(!vault.has_tailscale().unwrap());
    }
}
