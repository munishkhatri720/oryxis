//! OneDrive or Dropbox, as much of either as a sign-in and a backup use,
//! played on this machine from their documentation.
//!
//! `GET /authorize` is the page of the browser: it says yes at once and
//! redirects back. What a person would do there is added to its address:
//! `&as=NAME` signs in as another account than `me`, `&deny=1` says no.
//! A client id that ends in `-with-secret` has the secret `played-secret`.
//! As at the real services, every client id has a folder of its own.
//! `GET /played/revoke` ends every sign-in, as the person can in their
//! account, and `GET /played/expire` ends the access tokens, which the
//! app can renew.

use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::sync::{Arc, Mutex};

use axum::body::Bytes;
use axum::http::{HeaderMap, Method, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::Router;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use serde_json::{json, Value};
use sha2::Digest as _;

#[derive(Clone, Copy, PartialEq)]
pub enum Kind {
    OneDrive,
    Dropbox,
}

impl Kind {
    pub fn named(name: &str) -> Option<Self> {
        match name {
            "onedrive" => Some(Self::OneDrive),
            "dropbox" => Some(Self::Dropbox),
            _ => None,
        }
    }
}

/// An app folder: each file with the number of its last write.
#[derive(Default)]
struct Drive {
    folders: BTreeSet<String>,
    files: BTreeMap<String, (usize, Vec<u8>)>,
}

/// What a yes on the page is waiting to be traded for.
struct Code {
    drive: (String, String),
    redirect: String,
    challenge: String,
}

struct SignIn {
    /// The client id and the account.
    drive: (String, String),
    /// The number in the tokens given out last.
    turn: usize,
    expired: bool,
    ended: bool,
}

#[derive(Default)]
struct World {
    drives: HashMap<(String, String), Drive>,
    codes: HashMap<String, Code>,
    sign_ins: Vec<SignIn>,
    /// Addresses that need no token, each good for one file.
    downloads: Vec<Vec<u8>>,
    writes: usize,
}

pub struct Service {
    kind: Kind,
    address: String,
    world: Mutex<World>,
}

type Pairs = HashMap<String, String>;

fn pairs(text: &[u8]) -> Pairs {
    url::form_urlencoded::parse(text).into_owned().collect()
}

fn reply(status: StatusCode, body: Value) -> Response {
    (status, [("content-type", "application/json")], body.to_string()).into_response()
}

fn refuse(error: &str) -> Response {
    reply(StatusCode::BAD_REQUEST, json!({ "error": error, "error_description": "played" }))
}

/// The two numbers of `at-1-2`.
fn numbers(token: &str, prefix: &str) -> Option<(usize, usize)> {
    let (sign_in, turn) = token.strip_prefix(prefix)?.split_once('-')?;
    Some((sign_in.parse().ok()?, turn.parse().ok()?))
}

impl Service {
    /// The bytes at `path`, as the service sees them.
    pub fn file(&self, client: &str, account: &str, path: &str) -> Option<Vec<u8>> {
        let world = self.world.lock().unwrap();
        let drive = world.drives.get(&(client.to_owned(), account.to_owned()))?;
        drive.files.get(path).map(|(_, bytes)| bytes.clone())
    }

    /// How often the app renewed its access, over all sign-ins.
    pub fn renewals(&self) -> usize {
        self.world.lock().unwrap().sign_ins.iter().map(|s| s.turn).sum()
    }

    pub fn expire(&self) {
        self.world.lock().unwrap().sign_ins.iter_mut().for_each(|s| s.expired = true);
    }

    pub fn revoke(&self) {
        self.world.lock().unwrap().sign_ins.iter_mut().for_each(|s| s.ended = true);
    }

    /// Whether any sign-in still works.
    pub fn is_signed_in(&self) -> bool {
        self.world.lock().unwrap().sign_ins.iter().any(|s| !s.ended)
    }

    fn answer(&self, method: &Method, uri: &Uri, headers: &HeaderMap, body: &[u8]) -> Response {
        let query = pairs(uri.query().unwrap_or_default().as_bytes());
        match (method.as_str(), uri.path()) {
            ("GET", "/authorize") => return self.authorize(&query),
            ("POST", "/token") => return self.token(&pairs(body)),
            ("GET", "/played/revoke") => {
                self.revoke();
                return StatusCode::OK.into_response();
            }
            ("GET", "/played/expire") => {
                self.expire();
                return StatusCode::OK.into_response();
            }
            _ => {}
        }
        let mut world = self.world.lock().unwrap();
        if let Some(number) = uri.path().strip_prefix("/download/") {
            let bytes = number.parse().ok().and_then(|n: usize| world.downloads.get(n).cloned());
            return bytes.map_or_else(|| StatusCode::NOT_FOUND.into_response(), IntoResponse::into_response);
        }
        let token = headers.get("authorization").and_then(|v| v.to_str().ok()).unwrap_or_default();
        let sign_in = numbers(token, "Bearer at-").and_then(|(id, turn)| {
            let sign_in = world.sign_ins.get(id)?;
            (sign_in.turn == turn && !sign_in.expired && !sign_in.ended).then_some(id)
        });
        let Some(sign_in) = sign_in else { return StatusCode::UNAUTHORIZED.into_response() };
        match self.kind {
            Kind::OneDrive => self.onedrive(&mut world, sign_in, method, uri.path(), &query, headers, body),
            Kind::Dropbox => dropbox(&mut world, sign_in, uri.path(), headers, body),
        }
    }

    fn authorize(&self, query: &Pairs) -> Response {
        let get = |name: &str| query.get(name).cloned().unwrap_or_default();
        let redirect = get("redirect_uri");
        let port = redirect.strip_prefix("http://localhost:").unwrap_or_default();
        // As registered: any port at Microsoft, this address at Dropbox.
        let registered = match self.kind {
            Kind::OneDrive => port.parse::<u16>().is_ok(),
            Kind::Dropbox => port == "53417/" && get("token_access_type") == "offline",
        };
        if !registered || get("response_type") != "code" || get("code_challenge_method") != "S256" {
            return refuse("invalid_request");
        }
        let mut answer = url::form_urlencoded::Serializer::new(String::new());
        answer.append_pair("state", &get("state"));
        if query.contains_key("deny") {
            answer.append_pair("error", "access_denied");
        } else {
            let mut world = self.world.lock().unwrap();
            let code = format!("code-{}", world.codes.len());
            let account = query.get("as").cloned().unwrap_or_else(|| "me".into());
            let drive = (get("client_id"), account);
            answer.append_pair("code", &code);
            world.codes.insert(code, Code { drive, redirect: redirect.clone(), challenge: get("code_challenge") });
        }
        let to = format!("{}/?{}", redirect.trim_end_matches('/'), answer.finish());
        (StatusCode::FOUND, [("location", to)]).into_response()
    }

    fn token(&self, form: &Pairs) -> Response {
        let get = |name: &str| form.get(name).map(String::as_str).unwrap_or_default();
        let client = get("client_id");
        if client.ends_with("-with-secret") && get("client_secret") != "played-secret" {
            return refuse("invalid_client");
        }
        let mut world = self.world.lock().unwrap();
        let (id, first) = match get("grant_type") {
            "authorization_code" => {
                // Good once, whatever comes of it.
                let Some(code) = world.codes.get_mut(get("code")) else { return refuse("invalid_grant") };
                let challenge = std::mem::take(&mut code.challenge);
                let verifier = URL_SAFE_NO_PAD.encode(sha2::Sha256::digest(get("code_verifier")));
                if verifier != challenge || code.redirect != get("redirect_uri") || code.drive.0 != client {
                    return refuse("invalid_grant");
                }
                let drive = code.drive.clone();
                world.sign_ins.push(SignIn { drive, turn: 0, expired: false, ended: false });
                (world.sign_ins.len() - 1, true)
            }
            "refresh_token" => {
                let Some((id, turn)) = numbers(get("refresh_token"), "rt-") else { return refuse("invalid_grant") };
                let retires = self.kind == Kind::OneDrive;
                let Some(sign_in) = world.sign_ins.get_mut(id) else { return refuse("invalid_grant") };
                if sign_in.ended || sign_in.drive.0 != client || (retires && turn != sign_in.turn) {
                    return refuse("invalid_grant");
                }
                sign_in.turn += 1;
                sign_in.expired = false;
                (id, false)
            }
            _ => return refuse("unsupported_grant_type"),
        };
        let sign_in = &world.sign_ins[id];
        let mut granted = json!({ "access_token": format!("at-{id}-{}", sign_in.turn), "expires_in": 3600 });
        if first || self.kind == Kind::OneDrive {
            granted["refresh_token"] = format!("rt-{id}-{}", sign_in.turn).into();
        }
        if self.kind == Kind::OneDrive {
            let claims = json!({ "preferred_username": format!("{}@example.com", sign_in.drive.1) });
            granted["id_token"] = format!("h.{}.s", URL_SAFE_NO_PAD.encode(claims.to_string())).into();
        }
        reply(StatusCode::OK, granted)
    }

    #[allow(clippy::too_many_arguments)]
    fn onedrive(
        &self,
        world: &mut World,
        sign_in: usize,
        method: &Method,
        path: &str,
        query: &Pairs,
        headers: &HeaderMap,
        body: &[u8],
    ) -> Response {
        let owner = world.sign_ins[sign_in].drive.clone();
        let drive = world.drives.entry(owner.clone()).or_default();
        let Some(rest) = path.strip_prefix("/me/drive/special/approot") else {
            return StatusCode::NOT_FOUND.into_response();
        };
        match (method.as_str(), rest) {
            ("GET", "") => {
                reply(StatusCode::OK, json!({ "parentReference": { "driveId": format!("drive-{}", owner.1) } }))
            }
            ("GET", "/children") => {
                let folders: Vec<Value> = drive.folders.iter().map(|f| json!({ "name": f, "folder": {} })).collect();
                reply(StatusCode::OK, json!({ "value": folders }))
            }
            ("POST", "/children") => {
                let posted: Value = serde_json::from_slice(body).unwrap_or_default();
                let new = drive.folders.insert(posted["name"].as_str().unwrap_or_default().to_owned());
                reply(if new { StatusCode::CREATED } else { StatusCode::CONFLICT }, json!({}))
            }
            ("GET", file) => {
                let Some((write, bytes)) = drive.files.get(file.trim_start_matches(":/")).cloned() else {
                    return reply(StatusCode::NOT_FOUND, json!({ "error": { "code": "itemNotFound" } }));
                };
                world.downloads.push(bytes);
                let url = format!("{}/download/{}", self.address, world.downloads.len() - 1);
                reply(StatusCode::OK, json!({ "eTag": format!("e{write}"), "@microsoft.graph.downloadUrl": url }))
            }
            ("PUT", file) => {
                let name = file.trim_start_matches(":/").trim_end_matches(":/content").to_owned();
                let there = drive.files.get(&name).map(|(write, _)| format!("e{write}"));
                let expected = headers.get("if-match").and_then(|v| v.to_str().ok()).map(str::to_owned);
                if expected.is_some() && expected != there {
                    return StatusCode::PRECONDITION_FAILED.into_response();
                }
                let only_new = query.get("@microsoft.graph.conflictBehavior").is_some_and(|b| b == "fail");
                if only_new && there.is_some() {
                    return StatusCode::CONFLICT.into_response();
                }
                world.writes += 1;
                drive.files.insert(name, (world.writes, body.to_vec()));
                reply(StatusCode::OK, json!({}))
            }
            _ => StatusCode::NOT_FOUND.into_response(),
        }
    }
}

fn dropbox(world: &mut World, sign_in: usize, path: &str, headers: &HeaderMap, body: &[u8]) -> Response {
    let owner = world.sign_ins[sign_in].drive.clone();
    let drive = world.drives.entry(owner.clone()).or_default();
    let posted: Value = serde_json::from_slice(body).unwrap_or_default();
    let arg = headers.get("dropbox-api-arg").and_then(|v| v.to_str().ok()).unwrap_or_default();
    let arg: Value = serde_json::from_str(arg).unwrap_or_default();
    let name = arg["path"].as_str().unwrap_or_default().trim_start_matches('/').to_owned();
    let conflict = |summary: &str| reply(StatusCode::CONFLICT, json!({ "error_summary": summary }));
    match path {
        "/2/users/get_current_account" => reply(
            StatusCode::OK,
            json!({ "account_id": format!("dbid:{}", owner.1), "email": format!("{}@example.com", owner.1) }),
        ),
        "/2/auth/token/revoke" => {
            world.sign_ins[sign_in].ended = true;
            reply(StatusCode::OK, Value::Null)
        }
        "/2/files/list_folder" => {
            let folders: Vec<Value> = drive.folders.iter().map(|f| json!({ ".tag": "folder", "name": f })).collect();
            reply(StatusCode::OK, json!({ "entries": folders, "cursor": "end", "has_more": false }))
        }
        "/2/files/create_folder_v2" => {
            let new = posted["path"].as_str().unwrap_or_default().trim_start_matches('/').to_owned();
            if drive.folders.insert(new) { reply(StatusCode::OK, json!({})) } else { conflict("path/conflict/folder/") }
        }
        "/2/files/download" => match drive.files.get(&name) {
            Some((write, bytes)) => {
                let result = json!({ "rev": format!("r{write}") }).to_string();
                (StatusCode::OK, [("dropbox-api-result", result)], bytes.clone()).into_response()
            }
            None => conflict("path/not_found/"),
        },
        "/2/files/upload" => {
            let there = drive.files.get(&name).map(|(write, _)| format!("r{write}"));
            let free = match (&arg["mode"], &there) {
                (Value::String(mode), Some(_)) => mode == "overwrite",
                (Value::String(_), None) => true,
                (mode, there) => mode["update"].as_str() == there.as_deref(),
            };
            if !free {
                return conflict("path/conflict/file/");
            }
            world.writes += 1;
            drive.files.insert(name, (world.writes, body.to_vec()));
            reply(StatusCode::OK, json!({}))
        }
        _ => StatusCode::NOT_FOUND.into_response(),
    }
}

/// Answer on `port` (0 picks one) from a thread of its own, and return
/// the address.
pub fn play(kind: Kind, port: u16) -> (Arc<Service>, String) {
    let listener = std::net::TcpListener::bind(("127.0.0.1", port)).unwrap();
    listener.set_nonblocking(true).unwrap();
    let address = format!("http://{}", listener.local_addr().unwrap());
    let service = Arc::new(Service { kind, address: address.clone(), world: Mutex::default() });
    let played = Arc::clone(&service);
    std::thread::spawn(move || {
        let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
        runtime.block_on(async move {
            let router = Router::new().fallback(move |method: Method, uri: Uri, headers: HeaderMap, body: Bytes| {
                let service = Arc::clone(&played);
                async move { service.answer(&method, &uri, &headers, &body) }
            });
            axum::serve(tokio::net::TcpListener::from_std(listener).unwrap(), router).await.unwrap();
        });
    });
    (service, address)
}
