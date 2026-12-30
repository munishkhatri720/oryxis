//! Remote desktops (VNC and RDP): the desktop app's own sessions, dialled
//! as it dials them, and a picture the app reads in tiles, only the ones
//! that changed.

use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

use oryxis_core::models::connection::{Connection, ConnectionProtocol};
use oryxis_core::models::remote_desktop::{
    RemoteAudioMode, RemoteDesktopKind, RemoteDesktopOptions, RemoteLoginMode, RemoteQuality,
};
use oryxis_core::models::RdpCertificate;
use oryxis_desktop::{
    us_key, CertificateCheck, DesktopEvent, DesktopInput, InputSender, MouseButton, Password, PointerShape,
    ReconnectPolicy, ServerCertificate, SessionEnd, Stop, Surface, TILE,
};
use oryxis_rdp::{RdpConfig, RdpError, RemoteAudio};
use oryxis_ssh::{ForwardConn, SshError, TunnelStream};
use oryxis_vault::VaultStore;
use oryxis_vnc::{VncConfig, VncError};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::mpsc::UnboundedReceiver;
use uuid::Uuid;

use crate::dial::{self, DialPlan};
use crate::vault::{parse_id, parse_optional};
use crate::{
    prompts, ConnectPrompts, HostKeyDecision, HostKeyPrompt, LoginField, LoginPage, LoginPrompt, MobileError, MobileVault,
    TerminalKey,
};

/// CHOSEN: the largest desktop shown, 8K. Past it, the picture takes more
/// memory than a phone gives one app.
const MOST_PIXELS: u32 = 7680 * 4320;
/// CHOSEN: about the most text Android passes from app to app.
const MOST_TEXT: usize = 256 * 1024;
/// CHOSEN: the longest text typed key by key.
const MOST_TYPED: usize = 10_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DesktopKind {
    Rdp,
    Vnc,
}

/// What a host of the vault says about its remote desktop, as far as this
/// app shows it.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RemoteDesktop {
    pub kind: DesktopKind,
    /// The SSH host it is reached through.
    pub gateway_id: Option<String>,
    /// Copied text goes both ways.
    pub clipboard: bool,
    /// Keys and the pointer stay here (VNC).
    pub view_only: bool,
}

pub(crate) fn remote_desktop_of(conn: &Connection) -> Option<RemoteDesktop> {
    (conn.protocol == ConnectionProtocol::RemoteDesktop).then(|| RemoteDesktop {
        kind: match conn.rd_kind {
            RemoteDesktopKind::Rdp => DesktopKind::Rdp,
            RemoteDesktopKind::Vnc => DesktopKind::Vnc,
        },
        gateway_id: conn.rd_gateway_id.map(|id| id.to_string()),
        clipboard: conn.rd_options.clipboard_enabled(),
        view_only: conn.rd_options.view_only(),
    })
}

/// Make `conn` that remote desktop. The options the app does not show stay.
pub(crate) fn apply(desktop: &RemoteDesktop, conn: &mut Connection) -> Result<(), MobileError> {
    conn.protocol = ConnectionProtocol::RemoteDesktop;
    conn.rd_kind = match desktop.kind {
        DesktopKind::Rdp => RemoteDesktopKind::Rdp,
        DesktopKind::Vnc => RemoteDesktopKind::Vnc,
    };
    conn.rd_gateway_id = parse_optional(desktop.gateway_id.as_deref())?;
    conn.rd_options.set_clipboard(desktop.clipboard);
    conn.rd_options.set_view_only(desktop.view_only);
    Ok(())
}

/// Implemented by the app. Called from background threads.
#[uniffi::export(with_foreign)]
#[async_trait::async_trait]
pub trait DesktopListener: Send + Sync {
    /// The server offers no connection that is encrypted and proves who it
    /// is. Nothing was sent yet: `true` goes on without.
    async fn unencrypted(&self) -> bool;
    /// The picture changed: read it with `changes`. Not called again until
    /// it was.
    fn updated(&self);
    /// The desktop put a text on its clipboard.
    fn copied(&self, text: String);
    /// The connection was lost and is being made again (`true`), or is
    /// back (`false`).
    fn reconnecting(&self, lost: bool);
    /// The desktop wants the pointer's movements, not its position.
    fn relative_pointer(&self, relative: bool);
    /// The session is over, with the reason when it was not asked for.
    fn closed(&self, reason: Option<String>);
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct DesktopTile {
    pub x: u16,
    pub y: u16,
    pub width: u16,
    pub height: u16,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum DesktopPointer {
    /// The usual arrow.
    Arrow,
    Hidden,
    Picture {
        width: u16,
        height: u16,
        /// The pixel that points.
        hotspot_x: u16,
        hotspot_y: u16,
        /// Four bytes to a pixel, not premultiplied.
        rgba: Vec<u8>,
    },
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct DesktopChanges {
    pub width: u16,
    pub height: u16,
    /// What to read again with `tile`.
    pub tiles: Vec<DesktopTile>,
    /// `None` when it looks as it did.
    pub pointer: Option<DesktopPointer>,
    /// The server takes another size (`resize`).
    pub resizable: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DesktopButton {
    Left,
    Middle,
    Right,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, uniffi::Record)]
pub struct DesktopModifiers {
    pub ctrl: bool,
    pub alt: bool,
    pub shift: bool,
    pub win: bool,
}

/// What the app was last told of the picture.
#[derive(Default)]
struct Seen {
    size: (u16, u16),
    /// The generation of each tile, row by row.
    tiles: Vec<u64>,
    pointer: Option<PointerShape>,
}

/// An open remote desktop.
#[derive(uniffi::Object)]
pub struct DesktopSession {
    stop: Mutex<Option<Stop>>,
    input: InputSender,
    surface: Arc<Mutex<Surface>>,
    wake: Arc<AtomicBool>,
    seen: Mutex<Seen>,
}

fn locked<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|p| p.into_inner())
}

/// A key: its scan code, whether it is an extended one, and its X11 name.
type Key = (u8, bool, u32);

fn press((code, extended, keysym): Key) -> DesktopInput {
    DesktopInput::KeyPressed { code, extended, keysym }
}

fn release((code, extended, keysym): Key) -> DesktopInput {
    DesktopInput::KeyReleased { code, extended, keysym }
}

const SHIFT: Key = (0x2a, false, 0xffe1);
const ENTER: Key = (0x1c, false, 0xff0d);
const TAB: Key = (0x0f, false, 0xff09);

fn named(key: TerminalKey) -> Option<Key> {
    Some(match key {
        TerminalKey::Enter => ENTER,
        TerminalKey::Tab => TAB,
        TerminalKey::Backspace => (0x0e, false, 0xff08),
        TerminalKey::Escape => (0x01, false, 0xff1b),
        TerminalKey::Up => (0x48, true, 0xff52),
        TerminalKey::Down => (0x50, true, 0xff54),
        TerminalKey::Left => (0x4b, true, 0xff51),
        TerminalKey::Right => (0x4d, true, 0xff53),
        TerminalKey::Home => (0x47, true, 0xff50),
        TerminalKey::End => (0x4f, true, 0xff57),
        TerminalKey::PageUp => (0x49, true, 0xff55),
        TerminalKey::PageDown => (0x51, true, 0xff56),
        TerminalKey::Insert => (0x52, true, 0xff63),
        TerminalKey::Delete => (0x53, true, 0xffff),
        TerminalKey::Function { number: number @ 1..=10 } => (0x3a + number, false, 0xffbd + u32::from(number)),
        TerminalKey::Function { number: number @ 11..=12 } => (0x4c + number, false, 0xffbd + u32::from(number)),
        TerminalKey::Function { .. } => return None,
    })
}

impl DesktopModifiers {
    fn keys(self) -> Vec<Key> {
        let all = [
            (self.ctrl, (0x1d, false, 0xffe3)),
            (self.alt, (0x38, false, 0xffe9)),
            (self.shift, SHIFT),
            (self.win, (0x5b, true, 0xffeb)),
        ];
        all.into_iter().filter_map(|(held, key)| held.then_some(key)).collect()
    }
}

/// `held` pressed, `what` done, and let go of again.
fn while_holding(held: &[Key], what: impl IntoIterator<Item = DesktopInput>) -> Vec<DesktopInput> {
    held.iter().map(|k| press(*k)).chain(what).chain(held.iter().rev().map(|k| release(*k))).collect()
}

/// The inputs that type `text`. With a modifier the keys count, not the
/// characters; without one a server with any layout gets the character.
fn typed(text: &str, modifiers: DesktopModifiers) -> Vec<DesktopInput> {
    let held = modifiers.keys();
    let mut inputs = Vec::new();
    for c in text.replace("\r\n", "\n").chars().take(MOST_TYPED) {
        let key = match c {
            '\n' | '\r' => Some((ENTER, false)),
            '\t' => Some((TAB, false)),
            c if c.is_control() => continue,
            c if !held.is_empty() => us_key(c).map(|(code, shift)| ((code, false, u32::from(c)), shift)),
            _ => None,
        };
        let character = match key {
            Some((key, false)) => vec![press(key), release(key)],
            Some((key, true)) if modifiers.shift => vec![press(key), release(key)],
            Some((key, true)) => while_holding(&[SHIFT], [press(key), release(key)]),
            None => vec![DesktopInput::UnicodePressed(c), DesktopInput::UnicodeReleased(c)],
        };
        inputs.extend(while_holding(&held, character));
    }
    inputs
}

impl DesktopSession {
    fn send(&self, inputs: impl IntoIterator<Item = DesktopInput>) {
        // To a session that ended they go nowhere, and `closed` says it did.
        inputs.into_iter().for_each(|input| self.input.send(input));
    }
}

#[uniffi::export]
impl DesktopSession {
    /// What changed since the last call; everything when `whole`.
    pub fn changes(&self, whole: bool) -> DesktopChanges {
        // Before the read: a change during it is announced again.
        self.wake.store(false, Ordering::Release);
        let mut seen = locked(&self.seen);
        let surface = locked(&self.surface);
        let size = (surface.width(), surface.height());
        let (across, down) = (surface.tiles_x(), surface.tiles_y());
        if whole || seen.size != size {
            // No generation is 0.
            seen.tiles = vec![0; usize::from(across) * usize::from(down)];
            seen.size = size;
            seen.pointer = None;
        }
        let mut tiles = Vec::new();
        for (at, last) in seen.tiles.iter_mut().enumerate() {
            let (tx, ty) = ((at % usize::from(across)) as u16, (at / usize::from(across)) as u16);
            let now = surface.tile_generation(tx, ty);
            if *last != now {
                *last = now;
                let (x, y, width, height) = surface.tile_rect(tx, ty);
                tiles.push(DesktopTile { x, y, width, height });
            }
        }
        let pointer = (seen.pointer.as_ref() != Some(surface.pointer())).then(|| surface.pointer().clone());
        if let Some(shape) = &pointer {
            seen.pointer = Some(shape.clone());
        }
        DesktopChanges { width: size.0, height: size.1, tiles, pointer: pointer.map(drawn), resizable: surface.resizable() }
    }

    /// A tile's pixels, four bytes each (red, green, blue, opaque). Empty
    /// when the desktop has another size by now.
    pub fn tile(&self, tile: DesktopTile) -> Vec<u8> {
        let surface = locked(&self.surface);
        let (tx, ty) = (tile.x / TILE, tile.y / TILE);
        if tx >= surface.tiles_x()
            || ty >= surface.tiles_y()
            || surface.tile_rect(tx, ty) != (tile.x, tile.y, tile.width, tile.height)
        {
            return Vec::new();
        }
        surface.tile_rgba(tx, ty)
    }

    pub fn move_to(&self, x: u16, y: u16) {
        self.input.send(DesktopInput::MouseMove { x, y });
    }

    /// For a desktop that asked for the pointer's movements.
    pub fn move_by(&self, dx: i32, dy: i32) {
        self.input.send(DesktopInput::MouseMotion { dx, dy });
    }

    pub fn button(&self, button: DesktopButton, pressed: bool) {
        let button = match button {
            DesktopButton::Left => MouseButton::Left,
            DesktopButton::Middle => MouseButton::Middle,
            DesktopButton::Right => MouseButton::Right,
        };
        self.input.send(DesktopInput::MouseButton { button, pressed });
    }

    /// Turn the wheel, 120 to a notch: up, or to the right, when positive.
    pub fn wheel(&self, vertical: bool, units: i16) {
        self.input.send(DesktopInput::Wheel { vertical, units });
    }

    pub fn key(&self, key: TerminalKey, modifiers: DesktopModifiers) {
        if let Some(key) = named(key) {
            self.send(while_holding(&modifiers.keys(), [press(key), release(key)]));
        }
    }

    pub fn text(&self, text: String, modifiers: DesktopModifiers) {
        self.send(typed(&text, modifiers));
    }

    /// Press the modifiers by themselves, or let go of them.
    pub fn hold(&self, modifiers: DesktopModifiers, pressed: bool) {
        let keys = modifiers.keys();
        self.send(keys.into_iter().map(if pressed { press } else { release }));
    }

    /// Let go of everything that is held.
    pub fn release_all(&self) {
        self.input.send(DesktopInput::ReleaseAll);
    }

    /// Hand a text to the desktop's clipboard.
    pub fn offer_text(&self, text: String) {
        self.input.send(DesktopInput::LocalClipboard(text));
    }

    /// Ask for another size, in pixels, with text and icons at `scale`
    /// percent (RDP).
    pub fn resize(&self, width: u16, height: u16, scale: u32) {
        let (width, height) = asked_size(width, height);
        self.input.send(DesktopInput::Resize { width, height, scale_percent: scale });
    }

    /// End the session. Not `close`: Kotlin's own `close()` frees the object.
    pub fn disconnect(&self) {
        drop(locked(&self.stop).take());
    }
}

fn drawn(shape: PointerShape) -> DesktopPointer {
    match shape {
        PointerShape::Hidden => DesktopPointer::Hidden,
        PointerShape::Bitmap(p) if p.width.max(p.height) <= 512 && p.width.min(p.height) > 0 => DesktopPointer::Picture {
            width: p.width,
            height: p.height,
            hotspot_x: p.hotspot_x,
            hotspot_y: p.hotspot_y,
            rgba: p.rgba.clone(),
        },
        PointerShape::Default | PointerShape::Bitmap(_) => DesktopPointer::Arrow,
    }
}

/// Within what servers take, and in steps of 4 across, as the desktop asks.
fn asked_size(width: u16, height: u16) -> (u16, u16) {
    (width.clamp(640, 8192) & !3, height.clamp(480, 8192))
}

/// A server's own words, bounded.
fn said(text: &str) -> String {
    text.chars().filter(|c| !c.is_control()).take(300).collect()
}

/// What opening one needs from the vault.
struct Plan {
    conn: Connection,
    username: String,
    password: Option<String>,
    gateway: Option<DialPlan>,
    /// The certificates trusted on this route.
    pins: Vec<RdpCertificate>,
}

fn plan(vault: &VaultStore, id: Uuid) -> Result<Plan, MobileError> {
    let (conn, own_username, password) = dial::remote_desktop(vault, id)?;
    let options = &conn.rd_options;
    let vnc = conn.rd_kind == RemoteDesktopKind::Vnc;
    if !vnc && options.rd_gateway_endpoint().is_some() {
        return Err(MobileError::Invalid("This host is behind a Remote Desktop Gateway, which only the desktop app can use".into()));
    }
    if !vnc && options.login_mode() != RemoteLoginMode::Ntlm {
        return Err(MobileError::Invalid("This host logs in with Kerberos or Microsoft Entra ID, which only the desktop app can do".into()));
    }
    // Never straight to the desktop instead: it may be the tunnel that
    // keeps the connection private.
    let gateway = conn.rd_gateway_id.map(|id| dial::plan(vault, id)).transpose().map_err(|e| match e {
        MobileError::NotFound(_) => MobileError::Invalid("The SSH host this desktop is reached through was deleted".into()),
        other => other,
    })?;
    let pins = vault
        .list_rdp_certificates()?
        .into_iter()
        .filter(|pin| pin.gateway_id == conn.rd_gateway_id && pin.rd_gateway.is_none())
        .collect();
    // The name picks the kind of login in VNC, so one a group hands down for
    // SSH is not for it.
    let username = if vnc { own_username } else { conn.username.clone() }.unwrap_or_default().trim().to_owned();
    Ok(Plan { username, password: password.filter(|p| !p.is_empty()), gateway, pins, conn })
}

trait Io: AsyncRead + AsyncWrite + Unpin + Send + Sync + 'static {}

impl<T> Io for T where T: AsyncRead + AsyncWrite + Unpin + Send + Sync + 'static {}

type Opened = std::io::Result<(Box<dyn Io>, SocketAddr)>;

/// The person's answers to the first dial of the SSH host. A later one goes
/// on without anybody asked, and trusts what they trusted then.
struct Answered {
    prompts: Arc<dyn ConnectPrompts>,
    asking: AtomicBool,
    trusted: Mutex<Vec<(String, u16, String)>>,
}

#[async_trait::async_trait]
impl ConnectPrompts for Answered {
    async fn host_key(&self, prompt: HostKeyPrompt) -> HostKeyDecision {
        let server = (prompt.hostname.clone(), prompt.port, prompt.fingerprint.clone());
        if locked(&self.trusted).contains(&server) {
            return HostKeyDecision::Once;
        }
        if !self.asking.load(Ordering::Acquire) {
            return HostKeyDecision::Reject;
        }
        let decision = self.prompts.host_key(prompt).await;
        if decision != HostKeyDecision::Reject {
            locked(&self.trusted).push(server);
        }
        decision
    }

    async fn login(&self, prompt: LoginPrompt) -> Option<Vec<String>> {
        if self.asking.load(Ordering::Acquire) { self.prompts.login(prompt).await } else { None }
    }

    async fn login_page(&self, page: LoginPage) {
        if self.asking.load(Ordering::Acquire) {
            self.prompts.login_page(page).await;
        }
    }
}

/// The SSH connection a desktop is reached over.
struct Tunnel {
    plan: DialPlan,
    vault: Arc<Mutex<VaultStore>>,
    answered: Arc<Answered>,
    connection: tokio::sync::Mutex<Option<ForwardConn>>,
    /// The one the dial ran on: the session has a runtime of its own.
    runtime: tokio::runtime::Handle,
}

impl Tunnel {
    async fn dial(&self) -> Result<ForwardConn, SshError> {
        let prompts = Arc::clone(&self.answered) as Arc<dyn ConnectPrompts>;
        prompts::attach(self.plan.engine.clone(), Arc::clone(&self.vault), prompts, &self.plan.conn.label)
            .connect_forward_conn(&self.plan.conn, self.plan.password(), self.plan.key(), self.plan.resolver.as_ref())
            .await
    }

    /// A channel to the desktop, over a new connection when the last is gone.
    async fn open(self: Arc<Self>, host: String, port: u16) -> std::io::Result<TunnelStream> {
        use std::io::{Error, ErrorKind};
        let runtime = self.runtime.clone();
        let opened = runtime.spawn(async move {
            let mut connection = self.connection.lock().await;
            if !connection.as_ref().is_some_and(ForwardConn::is_alive) {
                *connection = Some(self.dial().await.map_err(|e| match e.is_network() {
                    true => Error::new(ErrorKind::ConnectionAborted, e.to_string()),
                    false => Error::other(e.to_string()),
                })?);
            }
            let Some(connection) = connection.as_ref() else { return Err(ErrorKind::NotConnected.into()) };
            // A desktop that does not answer the SSH host yet (it restarts)
            // is worth another try.
            connection
                .open_tunnel(&host, port)
                .await
                .map_err(|e| Error::new(ErrorKind::ConnectionRefused, e.to_string()))
        });
        opened.await.map_err(|e| Error::other(e.to_string()))?
    }
}

/// How the desktop is reached, as often as the session asks.
#[derive(Clone)]
struct Route {
    host: String,
    port: u16,
    tunnel: Option<Arc<Tunnel>>,
}

impl Route {
    /// To the desktop, or to where its server sent the session.
    async fn open(self, target: Option<(String, u16)>) -> Opened {
        let (host, port) = target.unwrap_or((self.host, self.port));
        if let Some(tunnel) = self.tunnel {
            let stream = tunnel.open(host, port).await?;
            return Ok((Box::new(stream), SocketAddr::from(([0, 0, 0, 0], 0))));
        }
        let stream = tokio::net::TcpStream::connect((host.as_str(), port)).await?;
        // A key press is a few bytes, and is not to wait for more.
        stream.set_nodelay(true)?;
        let local = stream.local_addr()?;
        Ok((Box::new(stream), local))
    }
}

/// Why a session did not open or did not go on.
enum Problem {
    Certificate(Box<ServerCertificate>),
    /// Nothing was sent: a login is missing.
    LoginNeeded { username: bool },
    /// Nothing was sent: the server offers no encryption that proves who
    /// it is.
    NotEncrypted,
    Stopped,
    Failed(String),
}

impl From<VncError> for Problem {
    fn from(error: VncError) -> Self {
        match error {
            VncError::CertificateRefused(cert) => Self::Certificate(cert),
            VncError::PasswordNeeded => Self::LoginNeeded { username: false },
            VncError::UsernameNeeded => Self::LoginNeeded { username: true },
            VncError::TlsGone => Self::NotEncrypted,
            VncError::Stopped => Self::Stopped,
            other => Self::Failed(said(&other.to_string())),
        }
    }
}

impl From<RdpError> for Problem {
    fn from(error: RdpError) -> Self {
        match error {
            RdpError::CertificateRefused(cert) => Self::Certificate(cert),
            RdpError::Stopped => Self::Stopped,
            other => Self::Failed(said(&other.to_string())),
        }
    }
}

type Finished = Pin<Box<dyn Future<Output = Result<SessionEnd, Problem>> + Send>>;

struct Running {
    stop: Stop,
    input: InputSender,
    finished: Finished,
    events: UnboundedReceiver<DesktopEvent>,
}

/// What a dial has learnt from the vault and the person so far.
struct Dial {
    plan: Plan,
    route: Route,
    password: Password,
    /// Certificates let through for this session.
    accepted: Vec<String>,
    /// Refuse a server without encryption that proves who it is.
    encrypted: bool,
    size: (u16, u16),
    scale: u32,
    surface: Arc<Mutex<Surface>>,
    wake: Arc<AtomicBool>,
}

impl Dial {
    fn pinned(&self, host: &str, port: u16) -> impl Iterator<Item = &RdpCertificate> {
        self.plan.pins.iter().filter(move |pin| pin.hostname == host && pin.port == port)
    }

    fn check(&self) -> CertificateCheck {
        let (pins, accepted) = (self.plan.pins.clone(), self.accepted.clone());
        let here = (self.route.host.clone(), self.route.port);
        Arc::new(move |cert| {
            let (host, port) = cert.redirected_to.as_ref().unwrap_or(&here);
            accepted.contains(&cert.sha256)
                || pins.iter().any(|p| p.hostname == *host && p.port == *port && p.sha256 == cert.sha256)
        })
    }

    fn start(&self) -> Result<Running, Problem> {
        let (events_tx, events) = tokio::sync::mpsc::unbounded_channel();
        let route = self.route.clone();
        let options = &self.plan.conn.rd_options;
        let (surface, wake) = (Arc::clone(&self.surface), Arc::clone(&self.wake));
        if self.plan.conn.rd_kind == RemoteDesktopKind::Vnc {
            let open = move |target| route.clone().open(target);
            let session = oryxis_vnc::start(open, self.vnc(options), self.check(), surface, events_tx, wake)?;
            let finished = Box::pin(async move { session.finished.await.map_err(Problem::from) });
            return Ok(Running { stop: session.stop, input: session.input, finished, events });
        }
        let open = move || route.clone().open(None);
        let session = oryxis_rdp::start(open, self.rdp(options), self.check(), surface, events_tx, wake)?;
        let finished = Box::pin(async move { session.finished.await.map_err(Problem::from) });
        Ok(Running { stop: session.stop, input: session.input, finished, events })
    }

    fn vnc(&self, options: &RemoteDesktopOptions) -> VncConfig {
        VncConfig {
            server_name: self.route.host.clone(),
            username: self.plan.username.clone(),
            xvp_target: options.xvp_target().unwrap_or_default().to_owned(),
            password: self.password.clone(),
            shared: options.shared(),
            apple_profile: options.apple_mode(),
            clipboard: options.clipboard_enabled(),
            reconnect: ReconnectPolicy::default(),
            encodings: None,
            require_tls: self.encrypted,
            security: None,
            openh264_library: None,
            quality: match options.quality() {
                RemoteQuality::Auto => oryxis_vnc::Quality::Auto,
                RemoteQuality::Lossless => oryxis_vnc::Quality::Lossless,
                RemoteQuality::Low => oryxis_vnc::Quality::Low,
                RemoteQuality::Video => oryxis_vnc::Quality::Video,
            },
            view_only: options.view_only(),
            audio: false,
            audio_tap: None,
            tally: None,
        }
    }

    fn rdp(&self, options: &RemoteDesktopOptions) -> RdpConfig {
        // `DOMAIN\user`; any other form goes whole.
        let (domain, username) = match self.plan.username.split_once('\\') {
            Some((domain, user)) if !domain.is_empty() && !user.is_empty() => (Some(domain.to_owned()), user),
            _ => (None, self.plan.username.as_str()),
        };
        RdpConfig {
            server_name: self.route.host.clone(),
            username: username.to_owned(),
            password: self.password.clone(),
            domain,
            desktop_width: self.size.0,
            desktop_height: self.size.1,
            client_name: "oryxis-phone".into(),
            // The keys of `us_key`; characters go as characters.
            keyboard_layout: oryxis_rdp::US_KEYBOARD_LAYOUT,
            scale_percent: self.scale,
            display_control: true,
            reconnect: ReconnectPolicy::default(),
            clipboard: options.clipboard_enabled(),
            // This device plays no sound, so the host's wish for it is none.
            audio: match options.audio() {
                RemoteAudioMode::OnServer => RemoteAudio::OnServer,
                RemoteAudioMode::Here | RemoteAudioMode::Off => RemoteAudio::Off,
            },
            shared_folder: None,
            graphics_pipeline: true,
            openh264_library: None,
            rd_gateway: None,
            kerberos: None,
            kdc_tunnel: None,
            entra: None,
        }
    }

    async fn ask_login(&mut self, prompts: &dyn ConnectPrompts, username: bool) -> Result<(), MobileError> {
        let mut fields = vec![LoginField { label: "Password".into(), echo: false }];
        if username {
            fields.insert(0, LoginField { label: "Username".into(), echo: true });
        }
        let prompt = LoginPrompt {
            host: self.plan.conn.label.clone(),
            title: String::new(),
            instructions: String::new(),
            fields,
        };
        let answer = prompts.login(prompt).await.filter(|a| a.len() == 1 + usize::from(username));
        let none = || MobileError::Connection("The server needs a login".into());
        let mut answer = answer.ok_or_else(none)?;
        self.password = Password::new(answer.pop().unwrap_or_default());
        if let Some(username) = answer.pop() {
            self.plan.username = username.trim().to_owned();
        }
        if self.password.is_empty() || (username && self.plan.username.is_empty()) { Err(none()) } else { Ok(()) }
    }

    /// A certificate nobody vouches for: ask about a new one, refuse a
    /// changed one.
    async fn ask_certificate(
        &mut self,
        vault: &Mutex<VaultStore>,
        prompts: &dyn ConnectPrompts,
        cert: ServerCertificate,
    ) -> Result<(), MobileError> {
        let (host, port) = cert.redirected_to.unwrap_or((self.route.host.clone(), self.route.port));
        let previous = self.pinned(&host, port).map(|pin| pin.sha256.clone()).next();
        let changed = previous.is_some();
        let decision = prompts
            .host_key(HostKeyPrompt {
                hostname: said(&host),
                port,
                key_type: "TLS certificate".into(),
                fingerprint: fingerprint(&cert.sha256),
                previous_fingerprint: previous.as_deref().map(fingerprint),
            })
            .await;
        if changed || decision == HostKeyDecision::Reject {
            return Err(MobileError::Connection("The server's certificate was refused".into()));
        }
        if decision == HostKeyDecision::Trust {
            let pin = RdpCertificate::new(&host, port, self.plan.conn.rd_gateway_id, &cert.sha256);
            if let Err(e) = locked(vault).save_rdp_certificate(&pin) {
                // Accepted either way; the next connection asks again.
                tracing::warn!("could not pin the certificate: {e}");
            }
        }
        self.accepted.push(cert.sha256);
        Ok(())
    }
}

/// As certificate viewers show it.
pub(crate) fn fingerprint(sha256: &str) -> String {
    let pairs: Vec<&str> =
        sha256.as_bytes().chunks(2).map(|pair| std::str::from_utf8(pair).unwrap_or_default()).collect();
    pairs.join(":").to_uppercase()
}

fn too_large(surface: &Mutex<Surface>) -> bool {
    let surface = locked(surface);
    u32::from(surface.width()) * u32::from(surface.height()) > MOST_PIXELS
}

const TOO_LARGE: &str = "The desktop is larger than this phone can show";

/// Pass the session's news on until it is over.
async fn listen(
    mut events: UnboundedReceiver<DesktopEvent>,
    mut finished: Finished,
    session: std::sync::Weak<DesktopSession>,
    surface: Arc<Mutex<Surface>>,
    listener: Arc<dyn DesktopListener>,
) {
    let mut oversized = false;
    let end = loop {
        let event = tokio::select! {
            event = events.recv() => event,
            end = &mut finished => break end,
        };
        match event {
            None => break finished.await,
            Some(DesktopEvent::Changed | DesktopEvent::Connected { .. }) if too_large(&surface) => {
                oversized = true;
                if let Some(session) = session.upgrade() {
                    session.disconnect();
                }
            }
            Some(DesktopEvent::Changed) => listener.updated(),
            Some(DesktopEvent::Connected { .. }) => listener.reconnecting(false),
            Some(DesktopEvent::Reconnecting { .. }) => listener.reconnecting(true),
            Some(DesktopEvent::RemoteClipboard(text)) if text.len() <= MOST_TEXT => listener.copied(text),
            Some(DesktopEvent::RelativePointer(relative)) => listener.relative_pointer(relative),
            Some(_) => {}
        }
    };
    listener.closed(match end {
        _ if oversized => Some(TOO_LARGE.into()),
        Ok(SessionEnd::Stopped) | Err(Problem::Stopped) => None,
        Ok(SessionEnd::Closed(reason)) => Some(said(&reason)).filter(|r| !r.is_empty()),
        Err(problem) => Some(described(problem)),
    });
}

fn described(problem: Problem) -> String {
    match problem {
        Problem::Certificate(_) => "The server's certificate has changed".into(),
        Problem::LoginNeeded { .. } => "The server asks for the login again".into(),
        Problem::NotEncrypted => "This server spoke an encrypted protocol before and no longer does".into(),
        Problem::Stopped => "The connection was stopped".into(),
        Problem::Failed(text) => text,
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    /// Open a host's remote desktop. An RDP server is asked for a desktop
    /// of this size, with text and icons at `scale` percent; a VNC one has
    /// its own.
    pub async fn open_desktop(
        &self,
        host_id: String,
        width: u16,
        height: u16,
        scale: u32,
        prompts: Arc<dyn ConnectPrompts>,
        listener: Arc<dyn DesktopListener>,
    ) -> Result<Arc<DesktopSession>, MobileError> {
        let id = parse_id(&host_id)?;
        let plan = {
            let store = self.unlocked()?;
            let plan = plan(&store, id)?;
            if let Err(e) = store.mark_connection_used(&id, chrono::Utc::now()) {
                tracing::warn!("could not note the host as used: {e}");
            }
            plan
        };
        let vault = self.shared_store();
        crate::session::with_room(move || dial(plan, vault, (width, height, scale), prompts, listener)).await
    }
}

async fn dial(
    mut plan: Plan,
    vault: Arc<Mutex<VaultStore>>,
    (width, height, scale): (u16, u16, u32),
    prompts: Arc<dyn ConnectPrompts>,
    listener: Arc<dyn DesktopListener>,
) -> Result<Arc<DesktopSession>, MobileError> {
    let (host, port) = (plan.conn.hostname.clone(), plan.conn.port);
    let answered = Arc::new(Answered {
        prompts: Arc::clone(&prompts),
        asking: AtomicBool::new(true),
        trusted: Mutex::default(),
    });
    let tunnel = match plan.gateway.take() {
        None => None,
        Some(plan) => {
            let tunnel = Tunnel {
                plan,
                vault: Arc::clone(&vault),
                answered: Arc::clone(&answered),
                connection: tokio::sync::Mutex::new(None),
                runtime: tokio::runtime::Handle::current(),
            };
            // Here, where a question may take its time.
            *tunnel.connection.lock().await = Some(tunnel.dial().await?);
            Some(Arc::new(tunnel))
        }
    };
    let vnc = plan.conn.rd_kind == RemoteDesktopKind::Vnc;
    let mut dial = Dial {
        password: plan.password.take().map(Password::new).unwrap_or_default(),
        accepted: Vec::new(),
        // Inside SSH it needs none of its own.
        encrypted: vnc && tunnel.is_none(),
        size: asked_size(width, height),
        scale,
        surface: Arc::new(Mutex::new(Surface::new(0, 0))),
        wake: Arc::default(),
        route: Route { host, port, tunnel },
        plan,
    };
    // A server that proved who it was once has to go on doing so.
    let must = vnc && dial.pinned(&dial.route.host, dial.route.port).next().is_some();
    dial.encrypted |= must;
    if !vnc && (dial.password.is_empty() || dial.plan.username.is_empty()) {
        dial.ask_login(&*prompts, dial.plan.username.is_empty()).await?;
    }
    loop {
        let mut running = dial.start().map_err(|p| MobileError::Connection(described(p)))?;
        let ended = loop {
            tokio::select! {
                event = running.events.recv() => match event {
                    Some(DesktopEvent::Connected { .. }) => break None,
                    Some(_) => {}
                    None => break Some(running.finished.as_mut().await),
                },
                end = &mut running.finished => break Some(end),
            }
        };
        match ended {
            None if too_large(&dial.surface) => return Err(MobileError::Connection(TOO_LARGE.into())),
            None => {
                answered.asking.store(false, Ordering::Release);
                let session = Arc::new(DesktopSession {
                    stop: Mutex::new(Some(running.stop)),
                    input: running.input,
                    surface: Arc::clone(&dial.surface),
                    wake: dial.wake,
                    seen: Mutex::default(),
                });
                let weak = Arc::downgrade(&session);
                tokio::spawn(listen(running.events, running.finished, weak, dial.surface, listener));
                return Ok(session);
            }
            Some(Err(Problem::Certificate(cert))) => dial.ask_certificate(&vault, &*prompts, *cert).await?,
            Some(Err(Problem::LoginNeeded { username })) => dial.ask_login(&*prompts, username).await?,
            Some(Err(Problem::NotEncrypted)) if !must => {
                if !listener.unencrypted().await {
                    return Err(MobileError::Connection("The connection would not be encrypted".into()));
                }
                dial.encrypted = false;
            }
            Some(Err(problem)) => return Err(MobileError::Connection(described(problem))),
            Some(Ok(_)) => return Err(MobileError::Connection("The server closed the connection".into())),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const NONE: DesktopModifiers = DesktopModifiers { ctrl: false, alt: false, shift: false, win: false };

    fn keys(inputs: &[DesktopInput]) -> Vec<String> {
        inputs
            .iter()
            .map(|input| match input {
                DesktopInput::KeyPressed { code, .. } => format!("+{code:x}"),
                DesktopInput::KeyReleased { code, .. } => format!("-{code:x}"),
                DesktopInput::UnicodePressed(c) => format!("+{c}"),
                DesktopInput::UnicodeReleased(c) => format!("-{c}"),
                other => panic!("{other:?}"),
            })
            .collect()
    }

    #[test]
    fn text_goes_as_characters_and_shortcuts_as_keys() {
        assert_eq!(keys(&typed("é\n\u{7}", NONE)), ["+é", "-é", "+1c", "-1c"]);
        let ctrl = DesktopModifiers { ctrl: true, ..NONE };
        assert_eq!(keys(&typed("c", ctrl)), ["+1d", "+2e", "-2e", "-1d"]);
        assert_eq!(keys(&typed("+", ctrl)), ["+1d", "+2a", "+d", "-d", "-2a", "-1d"]);
        assert_eq!(keys(&typed("é", ctrl)), ["+1d", "+é", "-é", "-1d"]);
    }

    #[test]
    fn function_keys_have_their_codes() {
        let f = |number| named(TerminalKey::Function { number });
        assert_eq!(f(1), Some((0x3b, false, 0xffbe)));
        assert_eq!(f(10), Some((0x44, false, 0xffc7)));
        assert_eq!(f(12), Some((0x58, false, 0xffc9)));
        assert_eq!((f(0), f(13)), (None, None));
    }

    #[test]
    fn only_what_changed_is_read_again() {
        let surface = Arc::new(Mutex::new(Surface::new(600, 300)));
        let session = DesktopSession {
            stop: Mutex::default(),
            input: InputSender::detached(),
            surface: Arc::clone(&surface),
            wake: Arc::default(),
            seen: Mutex::default(),
        };
        let first = session.changes(false);
        assert_eq!((first.width, first.height, first.tiles.len()), (600, 300, 6));
        assert_eq!(first.pointer, Some(DesktopPointer::Arrow));
        let nothing = session.changes(false);
        assert!(nothing.tiles.is_empty() && nothing.pointer.is_none());

        locked(&surface).fill_rect(520, 260, 4, 4, [1, 2, 3]);
        let tiles = session.changes(false).tiles;
        assert_eq!(tiles, [DesktopTile { x: 512, y: 256, width: 88, height: 44 }]);
        let pixels = session.tile(tiles[0]);
        assert_eq!(pixels.len(), 88 * 44 * 4);
        assert_eq!(pixels[(4 * 88 + 8) * 4..][..4], [1, 2, 3, 255]);
        assert_eq!(session.changes(true).tiles.len(), 6);

        // Read for the size before.
        locked(&surface).resize(300, 200);
        assert!(session.tile(tiles[0]).is_empty());
        assert_eq!(session.changes(false).tiles.len(), 2);
    }
}
