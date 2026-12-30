//! A login that is finished on a web page.
//!
//! Some servers let a person in by what they do in a browser: Tailscale
//! SSH in its "check" mode answers the `none` request with a banner that
//! holds the address of a page, and keeps the request waiting until the
//! person has logged in there. OpenSSH shows the banner and waits too.
//!
//! An engine with [`SshEngine::with_login_page_ask`] shows the page to a
//! person and stops the dial's clock while they are at it. Without it
//! nothing here runs and a banner goes where it always did.

use std::future::Future;
use std::sync::Arc;
use std::time::Duration;

use super::*;

/// Servers greet with legal notices that hold links, and then refuse the
/// `none` request at once: only one that keeps waiting means its page.
const MEANT: Duration = Duration::from_millis(700);
/// The server words the banner, so what is kept of it is bounded.
const LONGEST: usize = 600;

/// A page the server waits for.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LoginPageQuery {
    /// Who asks: a jump host may, before the host itself does.
    pub hostname: String,
    /// Always `https://`.
    pub url: String,
    /// The server's words around it, one line each.
    pub text: String,
}

/// Channel for showing a login page. Answering, or dropping the answer,
/// gives up on the login. The receiving end is dropped once the server has
/// decided, which is when the page is not needed any more.
pub type LoginPageAskSender =
    tokio::sync::mpsc::Sender<(LoginPageQuery, tokio::sync::oneshot::Sender<()>)>;

#[derive(Clone)]
pub(crate) struct LoginPages {
    pub(super) ask: LoginPageAskSender,
    /// The other end is the handler's `banner_tx`.
    banners: Arc<tokio::sync::Mutex<tokio::sync::mpsc::UnboundedReceiver<String>>>,
}

/// The visible text of a banner, a line for each of its lines.
fn words(banner: &str) -> String {
    let lines: Vec<String> = banner
        .lines()
        .map(|line| sanitize_proxy_line(line).trim_start_matches('#').trim().to_owned())
        .filter(|line| !line.is_empty())
        .collect();
    lines.join("\n").chars().take(LONGEST).collect()
}

/// The first address in a banner that a browser may be sent to.
fn page_in(banner: &str) -> Option<&str> {
    let start = banner.find("https://")?;
    let url = banner[start..].split(|c: char| c.is_whitespace() || c.is_control()).next()?;
    let host = url["https://".len()..].split(['/', '?', '#']).next()?;
    let plain = url.len() <= 500 && url.bytes().all(|b| b.is_ascii_graphic());
    // `user@` in front of the host is how an address is made to look like
    // another one.
    (plain && !host.is_empty() && !host.contains('@') && !host.contains('\\')).then_some(url)
}

impl SshEngine {
    /// Show the page of a server that lets people in through one, while
    /// `AuthMethod::Auto` waits for the answer to its `none` request.
    /// Takes the place of [`Self::with_banner_sink`].
    pub fn with_login_page_ask(mut self, ask: LoginPageAskSender) -> Self {
        let (tx, rx) = tokio::sync::mpsc::unbounded_channel();
        self.banner_tx = Some(tx);
        self.login_pages = Some(LoginPages { ask, banners: Arc::new(tokio::sync::Mutex::new(rx)) });
        self
    }

    /// The `none` request, with the page the server may want first. The
    /// text is what the server said last.
    pub(super) async fn none_auth(
        &self,
        handle: &mut client::Handle<ClientHandler>,
        username: &str,
        hostname: &str,
    ) -> Result<(client::AuthResult, String), SshError> {
        let request = handle.authenticate_none(username);
        let Some(pages) = &self.login_pages else {
            return Ok((request.await?, String::new()));
        };
        // Held by another dial of the same engine: this one does without.
        let Ok(mut banners) = pages.banners.try_lock() else {
            return Ok((request.await?, String::new()));
        };
        pages.watch(&mut banners, hostname, async { Ok(request.await?) }).await
    }
}

impl LoginPages {
    async fn watch<T>(
        &self,
        banners: &mut tokio::sync::mpsc::UnboundedReceiver<String>,
        hostname: &str,
        request: impl Future<Output = Result<T, SshError>>,
    ) -> Result<(T, String), SshError> {
        tokio::pin!(request);
        let mut said = String::new();
        let mut next: Option<LoginPageQuery> = None;
        let mut shown: Option<(tokio::sync::oneshot::Receiver<()>, Option<dial_clock::Hold>)> = None;
        loop {
            let waiting = next.is_some();
            tokio::select! {
                biased;
                result = &mut request => {
                    while let Ok(banner) = banners.try_recv() {
                        said = words(&banner);
                    }
                    return Ok((result?, said));
                }
                Some(banner) = banners.recv() => {
                    said = words(&banner);
                    if let Some(url) = page_in(&banner) {
                        next = Some(LoginPageQuery {
                            hostname: hostname.to_owned(),
                            url: url.to_owned(),
                            text: said.clone(),
                        });
                    }
                }
                () = tokio::time::sleep(MEANT), if waiting => {
                    let Some(query) = next.take() else { continue };
                    let (answer, answered) = tokio::sync::oneshot::channel();
                    // The page before it is out of date.
                    shown = None;
                    if self.ask.send((query, answer)).await.is_ok() {
                        shown = Some((answered, dial_clock::hold_current(dial_clock::HoldKind::Human)));
                    }
                }
                () = async {
                    match shown.as_mut() {
                        Some((answered, _)) => drop(answered.await),
                        None => std::future::pending().await,
                    }
                } => return Err(SshError::Cancelled),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_plain_https_address_is_a_page() {
        let tailscale = "# Tailscale SSH requires an additional check.\n# To authenticate, visit: https://login.tailscale.com/a/1234abcd\n";
        assert_eq!(page_in(tailscale), Some("https://login.tailscale.com/a/1234abcd"));
        assert_eq!(
            words(tailscale),
            "Tailscale SSH requires an additional check.\nTo authenticate, visit: https://login.tailscale.com/a/1234abcd"
        );
        for wrong in ["", "http://login.tailscale.com/a/1", "https://", "https:///a", "https://login.tailscale.com@evil.example/",
            "https://a\\@b.example", "https://bücher.example/"] {
            assert_eq!(page_in(wrong), None, "{wrong}");
        }
        assert_eq!(page_in("see https://a.example/x\u{1b}[31m"), Some("https://a.example/x"));
        assert_eq!(words("a\u{1b}[2Jb\u{202e}c\n\n"), "a[2Jbc");
        assert_eq!(words(&"x".repeat(5000)).len(), LONGEST);
    }

    const CHECK: &str = "# Tailscale SSH requires an additional check.\n# To authenticate, visit: https://login.tailscale.com/a/1234abcd\n";

    type Asked = tokio::sync::mpsc::Receiver<(LoginPageQuery, tokio::sync::oneshot::Sender<()>)>;

    /// The pages, what stands for the server's banners, and the person.
    fn pages() -> (LoginPages, tokio::sync::mpsc::UnboundedSender<String>, Asked) {
        let (ask, asked) = tokio::sync::mpsc::channel(1);
        let engine = SshEngine::new().with_login_page_ask(ask);
        (engine.login_pages.unwrap(), engine.banner_tx.unwrap(), asked)
    }

    #[tokio::test(start_paused = true)]
    async fn the_page_is_shown_until_the_server_is_content() {
        let (pages, server, mut asked) = pages();
        let (visited, was_there) = tokio::sync::oneshot::channel::<()>();
        server.send(CHECK.into()).unwrap();
        // The connect timeout covers the logins of the jump hosts. A person
        // at a page is not the network being slow.
        let clock = dial_clock::DialClock::new();
        let login = clock.run(Duration::from_secs(15), async {
            let mut banners = pages.banners.lock().await;
            pages.watch(&mut banners, "box.tail1234.ts.net", async { was_there.await.map_err(|_| SshError::AuthFailed) }).await
        });
        let person = async {
            let (query, mut answer) = asked.recv().await.unwrap();
            assert_eq!((query.hostname.as_str(), query.url.as_str()), ("box.tail1234.ts.net", "https://login.tailscale.com/a/1234abcd"));
            tokio::time::sleep(Duration::from_secs(600)).await;
            visited.send(()).unwrap();
            // The page is taken down by itself.
            answer.closed().await;
        };
        let (done, ()) = tokio::join!(login, person);
        done.unwrap().unwrap();
    }

    #[tokio::test(start_paused = true)]
    async fn giving_up_on_the_page_ends_the_login() {
        let (pages, server, mut asked) = pages();
        server.send(CHECK.into()).unwrap();
        let mut banners = pages.banners.lock().await;
        let login = pages.watch(&mut banners, "box", std::future::pending::<Result<(), SshError>>());
        let person = async {
            // Dropped, as by a screen that is gone.
            drop(asked.recv().await.unwrap());
        };
        let (done, ()) = tokio::join!(login, person);
        assert!(matches!(done, Err(SshError::Cancelled)));
    }

    #[tokio::test(start_paused = true)]
    async fn a_page_that_is_over_at_once_is_not_shown() {
        let (pages, server, mut asked) = pages();
        server.send(CHECK.into()).unwrap();
        server.send("tailscale: no\n".into()).unwrap();
        let mut banners = pages.banners.lock().await;
        let quick = async {
            tokio::time::sleep(Duration::from_millis(300)).await;
            Ok(())
        };
        let ((), said) = pages.watch(&mut banners, "box", quick).await.unwrap();
        assert_eq!(said, "tailscale: no");
        assert!(asked.try_recv().is_err());
    }
}
