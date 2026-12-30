//! The Oryxis engine for the Android app.
//!
//! Everything here is glue: the vault, the crypto and the SSH engine are
//! the same crates the desktop runs, so a vault, a pinned host key or a
//! synced host means the same thing on both. UniFFI writes the Kotlin
//! side from the types exported here.

mod activity;
#[cfg(target_os = "android")]
mod android;
mod appearance;
mod backup;
mod containers;
mod desktop;
mod dial;
mod error;
mod files;
mod forwards;
mod library;
mod monitor;
mod mosh;
mod options;
mod prompts;
mod protocol;
mod service;
mod session;
mod share;
mod shell;
mod sign_in;
mod ssh_config;
mod storage;
mod sync;
mod tailscale;
mod terminal;
mod vault;
mod web;

pub use appearance::{standard_terminal_colors, TerminalColors};
pub use activity::ShellActivity;
pub use backup::{
    backup_folder_typed, new_repository_page, new_token_page, suggest_passphrase, BackupAccount, BackupProblem,
    BackupStatus, RecoverySheet,
};
pub use containers::{
    Container, ContainerAccess, ContainerAction, ContainerDetails, ContainerHealth, ContainerHost, ContainerImage,
    ContainerLoad, ContainerLogs, ContainerMount, ContainerNetwork, ContainerState, ContainerStorage, ContainerTool,
    ContainerVolume, LogChanges, LogEnd, LogFilter, LogLevel, LogLine, LogListener,
};
pub use desktop::{
    DesktopButton, DesktopChanges, DesktopKind, DesktopListener, DesktopModifiers, DesktopPointer, DesktopSession,
    DesktopTile, RemoteDesktop,
};
pub use error::MobileError;
pub use files::{FileBrowser, FileKind, Progress, RemoteFile};
pub use forwards::{stays_on_device, Forward, ForwardDirection, ForwardDraft, ForwardListener, RunningForward};
pub use library::{
    fill_snippet, Identity, IdentityDraft, Key, KeyKind, KnownServer, Snippet, SnippetDraft, SnippetVariable,
};
pub use monitor::{Disk, Gpu, HostMonitor, Load, Network, Usage, Vitals};
pub use options::{EnvironmentVariable, HostOptions, HostProxy, ProxyKind, SavedProxy};
pub use prompts::{ConnectPrompts, HostKeyDecision, HostKeyPrompt, LoginField, LoginPage, LoginPrompt};
pub use protocol::{HostProtocol, MoshSettings, TelnetSettings};
pub use service::{backup_services, redirect_address, BackupService};
pub use session::{CommandResult, SessionListener, TerminalSession};
pub use share::{
    share_risk, ListeningService, ServiceSharing, Share, ShareDraft, ShareOverview, ShareRisk, ShareTool, ToolRelease,
};
pub use sign_in::BrowserSignIn;
pub use ssh_config::ConfigHost;
pub use storage::{
    safe_file_name, storage_provider, BucketAccess, BucketFacts, BucketUsage, BucketVersioning, FolderUsage,
    LifecycleRule, ObjectDetails, ObjectLabel, ObjectPlace, ObjectStorage, StorageAccount, StorageBucket, StorageDraft,
    StorageListing, StorageObject, StorageProgress, StorageProvider, StorageUpload, StoragePreset, Told,
    UnfinishedUploads,
};
pub use sync::{is_pairing_link, PairingOffer, Peer, SyncListener, SyncSettings, SyncStatus};
pub use tailscale::{is_tailscale_address, TailnetDevice, TailnetHosts, TailscaleAccess};
pub use terminal::{
    CombiningMark, KeyModifiers, ScreenCursor, ScreenCursorShape, ScreenFrame, TerminalKey,
};
pub use vault::{Host, HostBrand, HostAuth, HostDraft, MobileVault};

uniffi::setup_scaffolding!();
