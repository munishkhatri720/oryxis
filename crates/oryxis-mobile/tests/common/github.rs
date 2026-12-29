//! GitHub, as much of it as a backup uses, played on this machine from
//! its documentation. Every repository name works and starts empty;
//! one that starts with `public` is public. The token must start with
//! `github_pat_`, and one that ends in `-revoked` is refused.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use axum::body::Bytes;
use axum::http::{HeaderMap, Method, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::Router;
use base64::Engine as _;
use serde_json::{json, Value};

type Tree = HashMap<String, Vec<u8>>;

#[derive(Default)]
pub struct Repository {
    blobs: Vec<Vec<u8>>,
    trees: Vec<Tree>,
    /// The tree and the parent of each.
    commits: Vec<(usize, Option<usize>)>,
    pub head: Option<usize>,
}

impl Repository {
    pub fn file(&self, path: &str) -> Option<Vec<u8>> {
        self.trees[self.commits[self.head?].0].get(path).cloned()
    }
}

#[derive(Default)]
pub struct GitHub(Mutex<HashMap<String, Repository>>);

impl GitHub {
    pub fn repository<T>(&self, name: &str, look: impl FnOnce(&mut Repository) -> T) -> T {
        look(self.0.lock().unwrap().entry(name.to_owned()).or_default())
    }

    fn answer(&self, method: &Method, uri: &Uri, headers: &HeaderMap, body: &[u8]) -> Response {
        let token = headers.get("authorization").and_then(|v| v.to_str().ok()).unwrap_or_default();
        if !token.starts_with("Bearer github_pat_") || token.ends_with("-revoked") {
            return StatusCode::UNAUTHORIZED.into_response();
        }
        if uri.path() == "/user" {
            return reply(StatusCode::OK, json!({ "id": 42, "login": "me" }));
        }
        let mut parts = uri.path().trim_start_matches("/repos/").splitn(3, '/');
        let name = format!("{}/{}", parts.next().unwrap_or_default(), parts.next().unwrap_or_default());
        let rest = parts.next().unwrap_or_default().to_owned();
        self.repository(&name, |repo| {
            repository(repo, &name, method, &rest, uri.query().unwrap_or_default(), body)
        })
    }
}

fn reply(status: StatusCode, body: Value) -> Response {
    (status, [("content-type", "application/json")], body.to_string()).into_response()
}

fn index(text: &str) -> Option<usize> {
    text.get(1..)?.parse().ok()
}

fn repository(repo: &mut Repository, name: &str, method: &Method, rest: &str, query: &str, body: &[u8]) -> Response {
    let posted: Value = serde_json::from_slice(body).unwrap_or(Value::Null);
    let b64 = base64::engine::general_purpose::STANDARD;
    let missing = || StatusCode::NOT_FOUND.into_response();
    let (what, id) = rest.rsplit_once('/').unwrap_or(("", rest));
    match (method.as_str(), rest) {
        ("GET", "") => {
            let private = !name.contains("/public");
            reply(StatusCode::OK, json!({ "default_branch": "main", "private": private }))
        }
        ("GET", "git/ref/heads/main") => match repo.head {
            Some(head) => reply(StatusCode::OK, json!({ "object": { "sha": format!("c{head}") } })),
            None => reply(StatusCode::CONFLICT, json!({ "message": "Git Repository is empty." })),
        },
        ("PUT", path) if path.starts_with("contents/") => {
            if repo.head.is_some() {
                return reply(StatusCode::UNPROCESSABLE_ENTITY, json!({ "message": "\"sha\" wasn't supplied." }));
            }
            let content = b64.decode(posted["content"].as_str().unwrap_or_default()).unwrap();
            repo.trees.push(Tree::from([(path["contents/".len()..].to_owned(), content)]));
            repo.commits.push((repo.trees.len() - 1, None));
            repo.head = Some(repo.commits.len() - 1);
            reply(StatusCode::CREATED, json!({}))
        }
        ("GET", path) if path.starts_with("contents/") => {
            let commit = query.strip_prefix("ref=").and_then(index).and_then(|i| repo.commits.get(i));
            let found = commit.and_then(|(tree, _)| repo.trees[*tree].get(&path["contents/".len()..]));
            found.map_or_else(missing, |bytes| (StatusCode::OK, bytes.clone()).into_response())
        }
        ("POST", "git/blobs") => {
            let content = posted["content"].as_str().unwrap_or_default();
            repo.blobs.push(match posted["encoding"].as_str() {
                Some("base64") => b64.decode(content).unwrap(),
                _ => content.as_bytes().to_vec(),
            });
            reply(StatusCode::CREATED, json!({ "sha": format!("b{}", repo.blobs.len() - 1) }))
        }
        ("GET", _) if what == "git/commits" => match index(id).and_then(|i| repo.commits.get(i)) {
            Some((tree, _)) => reply(StatusCode::OK, json!({ "tree": { "sha": format!("t{tree}") } })),
            None => missing(),
        },
        ("POST", "git/trees") => {
            let mut tree = posted["base_tree"].as_str().and_then(index).map(|i| repo.trees[i].clone()).unwrap_or_default();
            for entry in posted["tree"].as_array().into_iter().flatten() {
                let blob = &repo.blobs[index(entry["sha"].as_str().unwrap()).unwrap()];
                tree.insert(entry["path"].as_str().unwrap().to_owned(), blob.clone());
            }
            repo.trees.push(tree);
            reply(StatusCode::CREATED, json!({ "sha": format!("t{}", repo.trees.len() - 1) }))
        }
        ("POST", "git/commits") => {
            let tree = index(posted["tree"].as_str().unwrap()).unwrap();
            repo.commits.push((tree, posted["parents"][0].as_str().and_then(index)));
            reply(StatusCode::CREATED, json!({ "sha": format!("c{}", repo.commits.len() - 1) }))
        }
        ("GET", _) if what == "git/trees" => match index(id).and_then(|i| repo.commits.get(i)) {
            Some((tree, _)) => {
                let entries: Vec<Value> =
                    repo.trees[*tree].keys().map(|path| json!({ "path": path, "type": "blob" })).collect();
                reply(StatusCode::OK, json!({ "tree": entries, "truncated": false }))
            }
            None => missing(),
        },
        ("PATCH", "git/refs/heads/main") => {
            let commit = posted["sha"].as_str().and_then(index).unwrap();
            if posted["force"] != false || repo.commits[commit].1 != repo.head {
                return reply(StatusCode::UNPROCESSABLE_ENTITY, json!({ "message": "Update is not a fast forward" }));
            }
            repo.head = Some(commit);
            reply(StatusCode::OK, json!({}))
        }
        _ => missing(),
    }
}

/// Answer on `port` (0 picks one) from a thread of its own, and return
/// the address.
pub fn play(port: u16) -> (Arc<GitHub>, String) {
    let github = Arc::new(GitHub::default());
    let listener = std::net::TcpListener::bind(("127.0.0.1", port)).unwrap();
    listener.set_nonblocking(true).unwrap();
    let address = format!("http://{}", listener.local_addr().unwrap());
    let played = Arc::clone(&github);
    std::thread::spawn(move || {
        let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
        runtime.block_on(async move {
            let router = Router::new().fallback(move |method: Method, uri: Uri, headers: HeaderMap, body: Bytes| {
                let github = Arc::clone(&played);
                async move { github.answer(&method, &uri, &headers, &body) }
            });
            axum::serve(tokio::net::TcpListener::from_std(listener).unwrap(), router).await.unwrap();
        });
    });
    (github, address)
}
