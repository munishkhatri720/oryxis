//! What a server says before and while it refuses the `none` request.
//! Waiting for the page itself is tested in `engine::login_page`: russh's
//! server only sends its banner along with the answer.

use std::sync::Arc;
use std::time::Duration;

use russh::server::Auth;
use russh::MethodSet;
use tokio::sync::mpsc;

use crate::sftp_harness::HARNESS_HOST_KEY;
use crate::{HostKeyCheckCallback, HostKeyStatus, LoginPageQuery, SshEngine, SshError};
use oryxis_core::models::connection::Connection;

#[derive(Clone, Copy, PartialEq)]
enum Policy {
    /// As Tailscale SSH does (`ssh/tailssh/tailssh.go`): the reason in a
    /// banner, and a failure that leaves nothing to try.
    Denied,
    /// A greeting with a link in it, on a server that refuses `none`.
    Greeting,
}

struct Refusing {
    policy: Policy,
}

impl russh::server::Handler for Refusing {
    type Error = russh::Error;

    async fn authentication_banner(&mut self) -> Result<Option<String>, Self::Error> {
        Ok(Some(match self.policy {
            Policy::Greeting => "Rules of the house: https://example.org/rules\n".into(),
            Policy::Denied => "tailscale: tailnet policy does not permit you to SSH as user \"root\"\n".into(),
        }))
    }

    async fn auth_none(&mut self, _: &str) -> Result<Auth, Self::Error> {
        Ok(match self.policy {
            Policy::Greeting => Auth::reject(),
            Policy::Denied => Auth::Reject { proceed_with_methods: Some(MethodSet::empty()), partial_success: true },
        })
    }
}

async fn server(policy: Policy) -> u16 {
    let mut config = russh::server::Config::default();
    config.keys.push(russh::keys::PrivateKey::from_openssh(HARNESS_HOST_KEY).expect("parse host key"));
    config.auth_rejection_time = Duration::ZERO;
    config.auth_rejection_time_initial = Some(Duration::ZERO);
    let config = Arc::new(config);
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.expect("bind loopback");
    let port = listener.local_addr().expect("local_addr").port();
    tokio::spawn(async move {
        while let Ok((socket, _)) = listener.accept().await {
            let config = config.clone();
            tokio::spawn(async move {
                if let Ok(running) = russh::server::run_stream(config, socket, Refusing { policy }).await {
                    let _ = running.await;
                }
            });
        }
    });
    port
}

type Asked = mpsc::Receiver<(LoginPageQuery, tokio::sync::oneshot::Sender<()>)>;

fn engine() -> (SshEngine, Asked) {
    let accept_all: HostKeyCheckCallback = Arc::new(|_, _, _, _| HostKeyStatus::Known);
    let (tx, rx) = mpsc::channel(1);
    (SshEngine::new().with_host_key_check(accept_all).with_login_page_ask(tx), rx)
}

async fn log_in(engine: SshEngine, port: u16) -> Result<(), SshError> {
    let mut conn = Connection::new("tailnet", "127.0.0.1");
    conn.port = port;
    conn.username = Some("root".into());
    engine.connect_monitor(&conn, None, None, None).await.map(drop)
}

#[tokio::test]
async fn a_refusal_comes_with_the_words_of_the_server() {
    let (engine, _asked) = engine();
    let error = log_in(engine, server(Policy::Denied).await).await.unwrap_err().to_string();
    assert!(error.contains("refused the login") && error.contains("does not permit you to SSH as user"), "{error}");
}

#[tokio::test]
async fn a_link_in_a_greeting_is_no_login_page() {
    let (engine, mut asked) = engine();
    let error = log_in(engine, server(Policy::Greeting).await).await.unwrap_err().to_string();
    assert!(error.contains("Tried: none"), "{error}");
    assert!(asked.recv().await.is_none(), "a page was shown");
}
