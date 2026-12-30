//! The file browser's side: a connection without a shell that speaks SFTP.

use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use oryxis_ssh::{MonitorConn, SftpClient, UploadOptions, remote_part_path};
use oryxis_vault::VaultStore;

use crate::dial::{self, DialPlan};
use crate::vault::parse_id;
use crate::{prompts, ConnectPrompts, MobileError, MobileVault};

/// CHOSEN: generous for a slow link, bounded for a server without SFTP.
const OPEN_TIMEOUT: Duration = Duration::from_secs(20);

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FileKind {
    Directory,
    File,
    /// `FileBrowser.kind` says what it leads to.
    Link,
    /// A device, a socket: neither opened nor downloaded.
    Other,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RemoteFile {
    pub name: String,
    pub kind: FileKind,
    pub size: u64,
    /// Unix seconds.
    pub modified: Option<u32>,
    /// The permission bits alone, `0o755`.
    pub mode: Option<u32>,
}

/// How far a transfer is, for the app to read while it runs.
#[derive(Default, uniffi::Object)]
pub struct Progress {
    bytes: Arc<AtomicU64>,
}

#[uniffi::export]
impl Progress {
    #[uniffi::constructor]
    pub fn new() -> Self {
        Self::default()
    }

    pub fn bytes(&self) -> u64 {
        self.bytes.load(Ordering::Relaxed)
    }
}

/// Files on one host. Ending the browser ends its connection.
#[derive(uniffi::Object)]
pub struct FileBrowser {
    connection: MonitorConn,
    sftp: SftpClient,
}

const TYPE_BITS: u32 = 0o170000;

/// What the type bits say; a server that sends none lists plain files.
fn kind_of(permissions: Option<u32>) -> FileKind {
    match permissions.unwrap_or(0) & TYPE_BITS {
        0o040000 => FileKind::Directory,
        0o120000 => FileKind::Link,
        0 | 0o100000 => FileKind::File,
        _ => FileKind::Other,
    }
}

impl FileBrowser {
    /// The file an upload to `path` lands in, and its mode when there is
    /// one: a link is written through, not replaced by a file.
    async fn destination(&self, path: &str) -> Result<(String, Option<Option<u32>>), MobileError> {
        // SFTP v3 has no "does it exist": a failed stat is taken for no,
        // and an upload that cannot work says why itself.
        let Ok(found) = self.sftp.stat(path).await else { return Ok((path.to_owned(), None)) };
        if kind_of(found.permissions) != FileKind::File {
            return Err(MobileError::Invalid(format!("{path} is there already, and is not a file")));
        }
        Ok((self.sftp.canonicalize(path).await?, Some(found.permissions)))
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl FileBrowser {
    pub fn is_alive(&self) -> bool {
        self.connection.is_alive()
    }

    /// Not `close`: Kotlin's own `close()` frees the object.
    pub async fn disconnect(&self) {
        self.connection.disconnect().await;
    }

    /// The directory the login starts in.
    pub async fn home(&self) -> Result<String, MobileError> {
        Ok(self.sftp.canonicalize(".").await?)
    }

    /// Directories first, then by name.
    pub async fn list(&self, path: String) -> Result<Vec<RemoteFile>, MobileError> {
        let mut files: Vec<RemoteFile> = self
            .sftp
            .list_dir(&path)
            .await?
            .into_iter()
            // A name with a slash would act on another directory.
            .filter(|e| !e.name.is_empty() && !e.name.contains('/'))
            .map(|e| RemoteFile {
                kind: if e.is_symlink {
                    FileKind::Link
                } else if e.is_dir {
                    FileKind::Directory
                } else {
                    kind_of(e.permissions)
                },
                name: e.name,
                size: e.size,
                modified: e.mtime,
                mode: e.permissions.map(|p| p & 0o7777),
            })
            .collect();
        files.sort_by_cached_key(|f| (f.kind != FileKind::Directory, f.name.to_lowercase()));
        Ok(files)
    }

    /// What `path` is, seen through links.
    pub async fn kind(&self, path: String) -> Result<FileKind, MobileError> {
        Ok(kind_of(self.sftp.stat(&path).await?.permissions))
    }

    /// Whether there is anything at `path`. An answer that could not be had
    /// is an error, not a no: the caller may be about to write there.
    pub async fn exists(&self, path: String) -> Result<bool, MobileError> {
        match self.sftp.lstat(&path).await {
            Ok(_) => Ok(true),
            Err(e) if e.to_string().to_lowercase().contains("no such file") => Ok(false),
            Err(e) => Err(e.into()),
        }
    }

    /// With `mode`, as closed to others as the folder it is a copy of; its
    /// owner can always write to it.
    pub async fn make_directory(&self, path: String, mode: Option<u32>) -> Result<(), MobileError> {
        self.sftp.create_dir(&path).await?;
        if let Some(mode) = mode {
            self.sftp.chmod(&path, mode & 0o777 | 0o700).await?;
        }
        Ok(())
    }

    pub async fn rename(&self, from: String, to: String) -> Result<(), MobileError> {
        // Some servers replace what is there, which nobody asked for.
        if self.sftp.lstat(&to).await.is_ok() {
            return Err(MobileError::FileExists(to));
        }
        Ok(self.sftp.rename(&from, &to).await?)
    }

    /// A directory goes with everything in it; a link goes alone.
    pub async fn delete(&self, path: String, kind: FileKind) -> Result<(), MobileError> {
        if kind != FileKind::Directory {
            return Ok(self.sftp.remove_file(&path).await?);
        }
        if self.sftp.remove_dir(&path).await.is_ok() {
            return Ok(());
        }
        Ok(self.sftp.remove_dir_recursive(&path).await?)
    }

    pub async fn set_mode(&self, path: String, mode: u32) -> Result<(), MobileError> {
        Ok(self.sftp.chmod(&path, mode & 0o7777).await?)
    }

    /// Copy a remote file to `local`, in the app's private storage. After a
    /// failure, the same call goes on where it stopped.
    pub async fn download(&self, path: String, local: String, progress: Arc<Progress>) -> Result<(), MobileError> {
        progress.bytes.store(0, Ordering::Relaxed);
        let bytes = Some(Arc::clone(&progress.bytes));
        Ok(self.sftp.download_to_progress(&path, Path::new(&local), None, bytes).await?)
    }

    /// Copy `local` to `path`. The file shows up there once it is whole. One
    /// that is there already is an error, unless it is to be replaced.
    ///
    /// With `mode`, or in place of another file, nobody else can read it
    /// before it has that mode. Only the nine permission bits of `mode`
    /// count: it may be another server's word, and who a program runs as is
    /// not for that one to say.
    pub async fn upload(
        &self,
        local: String,
        path: String,
        replace: bool,
        mode: Option<u32>,
        progress: Arc<Progress>,
    ) -> Result<(), MobileError> {
        let (target, existing) = self.destination(&path).await?;
        if existing.is_some() && !replace {
            return Err(MobileError::FileExists(path));
        }
        progress.bytes.store(0, Ordering::Relaxed);
        let mode = mode.map(|m| m & 0o777).or(existing.flatten().map(|m| m & 0o7777));
        if mode.is_some() {
            // The upload writes into this file and renames it at the end.
            let scratch = remote_part_path(&target);
            self.sftp.write_file(&scratch, b"").await?;
            self.sftp.chmod(&scratch, 0o600).await?;
        }
        let options = UploadOptions {
            progress: Some(Arc::clone(&progress.bytes)),
            temp_name: true,
            ..Default::default()
        };
        self.sftp.upload_from_options(Path::new(&local), &target, options).await?;
        // A script stays executable, a private file private.
        if let Some(mode) = mode {
            self.sftp.chmod(&target, mode).await?;
        }
        Ok(())
    }

    /// Remove what a cancelled upload to `path` left on the server.
    pub async fn discard_upload(&self, path: String) {
        if let Ok((target, _)) = self.destination(&path).await {
            self.sftp.discard_upload_scratch(&target).await;
        }
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    /// Open a host's files, over a connection of their own.
    pub async fn browse(
        &self,
        host_id: String,
        prompts: Arc<dyn ConnectPrompts>,
    ) -> Result<Arc<FileBrowser>, MobileError> {
        let plan = dial::plan(&*self.unlocked()?, parse_id(&host_id)?)?;
        let vault = self.shared_store();
        crate::session::with_room(move || open(plan, vault, prompts)).await
    }
}

async fn open(
    plan: DialPlan,
    vault: Arc<Mutex<VaultStore>>,
    prompts: Arc<dyn ConnectPrompts>,
) -> Result<Arc<FileBrowser>, MobileError> {
    let engine = prompts::attach(plan.engine.clone(), vault, prompts, &plan.conn.label);
    let connection =
        engine.connect_monitor(&plan.conn, plan.password(), plan.key(), plan.resolver.as_ref()).await?;
    let sftp = connection.open_sftp(OPEN_TIMEOUT).await?;
    Ok(Arc::new(FileBrowser { connection, sftp }))
}
