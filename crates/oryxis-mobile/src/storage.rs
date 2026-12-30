//! Object storage: the accounts, and what is in them.
//!
//! An account is kept as a cloud profile, which every version of Oryxis
//! stores, syncs, backs up and exports. A desktop knows no provider `s3`,
//! and leaves such a profile alone: it hides those whose provider it does
//! not have, and passes them on.

use std::path::PathBuf;
use std::sync::Arc;

use oryxis_core::models::cloud_profile::CloudProfile;
use oryxis_s3::{self as s3, Account, Client, Tally, Upload};
use oryxis_vault::VaultStore;
use serde::{Deserialize, Serialize};
use zeroize::{Zeroize, Zeroizing};

use crate::library::named;
use crate::prompts::secret;
use crate::vault::{parse_id, parse_optional};
use crate::{MobileError, MobileVault};

/// What the profile says instead of `aws` or another plugin of the desktop.
const PROVIDER: &str = "s3";
/// CHOSEN: buckets whose last measurement is kept, the newest of them.
const MOST_MEASURED: usize = 500;
/// Uploads that began this long ago belong to nobody any more. A younger
/// one may be another device's, still under way.
const ABANDONED: i64 = 24 * 60 * 60;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum StorageProvider {
    Aws,
    CloudflareR2,
    BackblazeB2,
    Wasabi,
    DigitalOcean,
    /// MinIO, or anything else that speaks S3, at an address of its own.
    Other,
}

const PROVIDERS: [(StorageProvider, &str); 6] = [
    (StorageProvider::Aws, "aws"),
    (StorageProvider::CloudflareR2, "r2"),
    (StorageProvider::BackblazeB2, "b2"),
    (StorageProvider::Wasabi, "wasabi"),
    (StorageProvider::DigitalOcean, "digitalocean"),
    (StorageProvider::Other, "other"),
];

impl StorageProvider {
    fn name(self) -> &'static str {
        PROVIDERS.iter().find(|(p, _)| *p == self).map_or("other", |(_, name)| name)
    }

    /// One that a later version knows still has an address.
    fn of(name: &str) -> Self {
        PROVIDERS.iter().find(|(_, n)| *n == name).map_or(Self::Other, |(p, _)| *p)
    }

    /// Where its storage is, for the providers whose address is made of the
    /// region.
    fn address(self, region: &str) -> Option<String> {
        match self {
            Self::BackblazeB2 => Some(format!("https://s3.{region}.backblazeb2.com")),
            Self::Wasabi => Some(format!("https://s3.{region}.wasabisys.com")),
            Self::DigitalOcean => Some(format!("https://{region}.digitaloceanspaces.com")),
            Self::Aws | Self::CloudflareR2 | Self::Other => None,
        }
    }
}

/// What the form asks for with a provider.
#[derive(Debug, Clone, uniffi::Record)]
pub struct StoragePreset {
    pub needs_region: bool,
    pub needs_endpoint: bool,
    /// A region of this provider, to show how one is written.
    pub example_region: String,
    pub path_style: bool,
}

#[uniffi::export]
pub fn storage_provider(provider: StorageProvider) -> StoragePreset {
    let has_own_address = matches!(provider, StorageProvider::CloudflareR2 | StorageProvider::Other);
    StoragePreset {
        needs_region: !has_own_address,
        needs_endpoint: has_own_address,
        example_region: match provider {
            StorageProvider::Aws | StorageProvider::Wasabi => "eu-central-1",
            StorageProvider::CloudflareR2 => "auto",
            StorageProvider::BackblazeB2 => "eu-central-003",
            StorageProvider::DigitalOcean => "fra1",
            StorageProvider::Other => "us-east-1",
        }
        .into(),
        path_style: has_own_address,
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct StorageAccount {
    pub id: String,
    pub name: String,
    pub provider: StorageProvider,
    pub region: String,
    /// Empty for a provider whose address follows from the region.
    pub endpoint: String,
    pub path_style: bool,
    /// The person agreed to `http://`.
    pub unencrypted: bool,
    /// The only bucket the key is for.
    pub bucket: Option<String>,
    /// `false` when another device synced it without its secrets.
    pub has_keys: bool,
    pub has_session_token: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct StorageDraft {
    pub id: Option<String>,
    pub name: String,
    pub provider: StorageProvider,
    #[uniffi(default = "")]
    pub region: String,
    #[uniffi(default = "")]
    pub endpoint: String,
    #[uniffi(default = false)]
    pub path_style: bool,
    #[uniffi(default = false)]
    pub unencrypted: bool,
    #[uniffi(default = None)]
    pub bucket: Option<String>,
    /// `None` keeps the stored one, here and below.
    #[uniffi(default = None)]
    pub access_key: Option<String>,
    #[uniffi(default = None)]
    pub secret_key: Option<String>,
    /// An empty text removes it.
    #[uniffi(default = None)]
    pub session_token: Option<String>,
}

/// The profile's `config`.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct Config {
    #[serde(default)]
    name: String,
    #[serde(default)]
    provider: String,
    #[serde(default)]
    region: String,
    #[serde(default)]
    endpoint: String,
    #[serde(default)]
    path_style: bool,
    #[serde(default)]
    unencrypted: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    bucket: Option<String>,
    /// What a later version adds, so an edit here does not lose it.
    #[serde(flatten)]
    more: serde_json::Map<String, serde_json::Value>,
}

/// The profile's sealed secret.
#[derive(Clone, Default, Serialize, Deserialize, Zeroize)]
#[zeroize(drop)]
struct Secrets {
    #[serde(default)]
    access_key: String,
    #[serde(default)]
    secret_key: String,
    #[serde(default)]
    session_token: String,
}

impl Secrets {
    fn read(store: &VaultStore, profile: &CloudProfile) -> Result<Self, MobileError> {
        let sealed = store.get_cloud_profile_secret(&profile.id)?.map(Zeroizing::new);
        Ok(sealed.and_then(|text| serde_json::from_str(&text).ok()).unwrap_or_default())
    }

    fn are_there(&self) -> bool {
        !self.access_key.is_empty() && !self.secret_key.is_empty()
    }
}

fn config(profile: &CloudProfile) -> Config {
    serde_json::from_str(&profile.config).unwrap_or_default()
}

/// An address as it is typed: without `https://`, with a bucket at its end
/// as Cloudflare shows it, or only the account's id there.
fn address(provider: StorageProvider, typed: &str) -> (String, Option<String>) {
    let typed = typed.trim().trim_end_matches('/');
    if typed.is_empty() {
        return Default::default();
    }
    if provider == StorageProvider::CloudflareR2 && typed.len() == 32 && typed.bytes().all(|b| b.is_ascii_hexdigit()) {
        return (format!("https://{}.r2.cloudflarestorage.com", typed.to_lowercase()), None);
    }
    let whole = if typed.contains("://") { typed.to_owned() } else { format!("https://{typed}") };
    let (scheme, rest) = whole.split_once("://").unwrap_or_default();
    match rest.split_once('/') {
        Some((host, bucket)) if !bucket.contains('/') => (format!("{scheme}://{host}"), Some(bucket.to_owned())),
        _ => (whole, None),
    }
}

fn client(config: &Config, secrets: &Secrets) -> Result<Client, MobileError> {
    let provider = StorageProvider::of(&config.provider);
    if !secrets.are_there() {
        return Err(MobileError::Invalid("The access key and the secret key are needed".into()));
    }
    let preset = storage_provider(provider);
    if preset.needs_region && config.region.is_empty() {
        return Err(MobileError::Invalid(format!("The region is needed, like {}", preset.example_region)));
    }
    if preset.needs_endpoint && config.endpoint.is_empty() {
        return Err(MobileError::Invalid("The address is needed, like https://s3.example.com".into()));
    }
    let endpoint = if preset.needs_endpoint { Some(config.endpoint.clone()) } else { provider.address(&config.region) };
    let region = if provider == StorageProvider::CloudflareR2 && config.region.is_empty() { "auto" } else { &config.region };
    Ok(Client::new(Account {
        endpoint,
        region: region.to_owned(),
        access_key: Zeroizing::new(secrets.access_key.clone()),
        secret_key: Zeroizing::new(secrets.secret_key.clone()),
        session_token: Some(&secrets.session_token).filter(|t| !t.is_empty()).map(|t| Zeroizing::new(t.clone())),
        path_style: config.path_style,
        unencrypted: config.unencrypted && preset.needs_endpoint,
        names_region: matches!(provider, StorageProvider::Aws | StorageProvider::Wasabi),
    })?)
}

fn profile(store: &VaultStore, id: &str) -> Result<CloudProfile, MobileError> {
    let id = parse_id(id)?;
    let found = store.list_cloud_profiles()?.into_iter().find(|p| p.id == id && p.provider == PROVIDER);
    found.ok_or_else(|| MobileError::NotFound("storage account".into()))
}

/// The account as it will be: what is stored, with the draft over it.
fn drafted(store: &VaultStore, draft: StorageDraft) -> Result<(CloudProfile, Config, Secrets), MobileError> {
    let typed_access = draft.access_key.map(secret);
    let typed_secret = draft.secret_key.map(secret);
    let typed_token = draft.session_token.map(secret);
    let name = named(&draft.name)?.to_owned();
    let (mut profile, mut config, mut secrets) = match parse_optional(draft.id.as_deref())? {
        Some(id) => {
            let profile = profile(store, &id.to_string())?;
            let (config, secrets) = (config(&profile), Secrets::read(store, &profile)?);
            (profile, config, secrets)
        }
        None => {
            let mut profile = CloudProfile::new("", PROVIDER);
            profile.auth_kind = "keys".into();
            (profile, Config::default(), Secrets::default())
        }
    };
    let preset = storage_provider(draft.provider);
    let (endpoint, in_address) = if preset.needs_endpoint { address(draft.provider, &draft.endpoint) } else { Default::default() };
    config.name = name;
    // One that only a later version knows stays what it is.
    if StorageProvider::of(&config.provider) != draft.provider || config.provider.is_empty() {
        config.provider = draft.provider.name().into();
    }
    config.region = draft.region.trim().to_lowercase();
    config.endpoint = endpoint;
    config.path_style = draft.path_style;
    config.unencrypted = draft.unencrypted;
    config.bucket = draft.bucket.map(|b| b.trim().to_owned()).filter(|b| !b.is_empty()).or(in_address);
    for (typed, kept) in [
        (typed_access, &mut secrets.access_key),
        (typed_secret, &mut secrets.secret_key),
        (typed_token, &mut secrets.session_token),
    ] {
        if let Some(typed) = typed {
            kept.zeroize();
            kept.push_str(typed.trim());
        }
    }
    // Not the bare name: the desktop gives a group of hosts that is called
    // like a cloud profile the icon of its provider.
    profile.label = format!("{} (object storage)", config.name);
    profile.config = serde_json::to_string(&config).map_err(|e| MobileError::Invalid(e.to_string()))?;
    profile.updated_at = chrono::Utc::now();
    Ok((profile, config, secrets))
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    pub fn storage_accounts(&self) -> Result<Vec<StorageAccount>, MobileError> {
        let store = self.unlocked()?;
        let mut accounts = Vec::new();
        for profile in store.list_cloud_profiles()?.iter().filter(|p| p.provider == PROVIDER) {
            let (config, secrets) = (config(profile), Secrets::read(&store, profile)?);
            accounts.push(StorageAccount {
                id: profile.id.to_string(),
                name: if config.name.is_empty() { profile.label.clone() } else { config.name },
                provider: StorageProvider::of(&config.provider),
                region: config.region,
                endpoint: config.endpoint,
                path_style: config.path_style,
                unencrypted: config.unencrypted,
                bucket: config.bucket,
                has_keys: secrets.are_there(),
                has_session_token: !secrets.session_token.is_empty(),
            });
        }
        accounts.sort_by_cached_key(|a| a.name.to_lowercase());
        Ok(accounts)
    }

    /// Ask the storage whether this account works, before it is saved.
    pub async fn test_storage(&self, draft: StorageDraft) -> Result<(), MobileError> {
        let (_, config, secrets) = drafted(&*self.unlocked()?, draft)?;
        let client = client(&config, &secrets)?;
        match &config.bucket {
            Some(bucket) => client.try_bucket(bucket).await?,
            None => match client.buckets().await {
                Err(e) if e.code() == "AccessDenied" => {
                    return Err(MobileError::Invalid(
                        "This key may not list the buckets. Under Advanced, name the bucket it is for.".into(),
                    ));
                }
                other => drop(other?),
            },
        }
        Ok(())
    }

    pub fn save_storage_account(&self, draft: StorageDraft) -> Result<String, MobileError> {
        let store = self.unlocked()?;
        let (profile, config, secrets) = drafted(&store, draft)?;
        client(&config, &secrets)?;
        let sealed = Zeroizing::new(serde_json::to_string(&secrets).map_err(|e| MobileError::Invalid(e.to_string()))?);
        store.save_cloud_profile(&profile, Some(&sealed))?;
        Ok(profile.id.to_string())
    }

    /// Forget the account. What it stores is not touched.
    pub fn delete_storage_account(&self, id: String) -> Result<(), MobileError> {
        let store = self.unlocked()?;
        store.delete_cloud_profile(&profile(&store, &id)?.id)?;
        let mut kept = measured(&store)?;
        kept.retain(|m| m.account != id);
        keep(&store, &kept)
    }

    pub fn open_storage(&self, id: String) -> Result<Arc<ObjectStorage>, MobileError> {
        let store = self.unlocked()?;
        let profile = profile(&store, &id)?;
        let secrets = Secrets::read(&store, &profile)?;
        if !secrets.are_there() {
            return Err(MobileError::Invalid("The keys of this account are not on this device. Edit it to add them.".into()));
        }
        let config = config(&profile);
        let client = Arc::new(client(&config, &secrets)?);
        Ok(Arc::new(ObjectStorage { client, bucket: config.bucket }))
    }

    /// What the buckets of this account came to when they were last measured.
    pub fn storage_usage(&self, account: String) -> Result<Vec<BucketUsage>, MobileError> {
        let kept = measured(&*self.unlocked()?)?;
        Ok(kept.into_iter().filter(|m| m.account == account).map(|m| m.usage).collect())
    }

    pub fn keep_storage_usage(&self, account: String, usage: BucketUsage) -> Result<(), MobileError> {
        let store = self.unlocked()?;
        let mut kept = measured(&store)?;
        kept.retain(|m| m.account != account || m.usage.bucket != usage.bucket);
        kept.insert(0, Measured { account, usage });
        kept.truncate(MOST_MEASURED);
        keep(&store, &kept)
    }

    /// For a bucket that is gone.
    pub fn forget_storage_usage(&self, account: String, bucket: String) -> Result<(), MobileError> {
        let store = self.unlocked()?;
        let mut kept = measured(&store)?;
        kept.retain(|m| m.account != account || m.usage.bucket != bucket);
        keep(&store, &kept)
    }
}

#[derive(Serialize, Deserialize)]
struct Measured {
    account: String,
    usage: BucketUsage,
}

fn measured(store: &VaultStore) -> Result<Vec<Measured>, MobileError> {
    Ok(store.get_storage_usage()?.and_then(|text| serde_json::from_str(&text).ok()).unwrap_or_default())
}

fn keep(store: &VaultStore, kept: &[Measured]) -> Result<(), MobileError> {
    let text = serde_json::to_string(kept).map_err(|e| MobileError::Invalid(e.to_string()))?;
    Ok(store.set_storage_usage(&text)?)
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct StorageBucket {
    pub name: String,
    /// Unix seconds, as every time here.
    pub created: Option<i64>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct StorageObject {
    pub key: String,
    pub size: u64,
    pub modified: Option<i64>,
    pub storage_class: String,
}

/// One page of a folder.
#[derive(Debug, Clone, uniffi::Record)]
pub struct StorageListing {
    /// The whole prefixes, each with the slash at its end.
    pub folders: Vec<String>,
    pub objects: Vec<StorageObject>,
    /// What the next page is asked for with.
    pub next: Option<String>,
}

/// A name with a value: metadata, a tag, a header.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ObjectLabel {
    pub name: String,
    pub value: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ObjectDetails {
    pub size: u64,
    pub modified: Option<i64>,
    pub etag: String,
    pub content_type: String,
    pub storage_class: String,
    pub version: Option<String>,
    pub encryption: Option<String>,
    pub headers: Vec<ObjectLabel>,
    pub metadata: Vec<ObjectLabel>,
    /// Empty too when the storage has none, or does not tell this key.
    pub tags: Vec<ObjectLabel>,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct FolderUsage {
    /// A folder at the top of the bucket, or a storage class. Empty for the
    /// objects in no folder.
    pub name: String,
    pub objects: u64,
    pub bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct BucketUsage {
    pub bucket: String,
    pub measured: i64,
    pub objects: u64,
    pub bytes: u64,
    /// When an object last came or changed.
    pub modified: Option<i64>,
    /// The largest, the largest first.
    pub folders: Vec<FolderUsage>,
    pub classes: Vec<FolderUsage>,
}

/// Whether the storage answered a question at all.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum Told {
    Yes,
    /// The key may not ask.
    NotAllowed,
    /// The storage has no such thing.
    NotOffered,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum BucketVersioning {
    On,
    Paused,
    Off,
    NotAllowed,
    NotOffered,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum BucketAccess {
    /// Anyone can read or write something in it.
    Public,
    Private,
    NotAllowed,
    NotOffered,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct LifecycleRule {
    pub name: String,
    pub enabled: bool,
    pub prefix: String,
    /// It is only for some of the objects under the prefix.
    pub has_filter: bool,
    pub delete_after_days: Option<u32>,
    pub delete_on: Option<i64>,
    pub move_after_days: Option<u32>,
    pub move_to: Option<String>,
    pub delete_old_versions_after_days: Option<u32>,
    pub abort_uploads_after_days: Option<u32>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct UnfinishedUploads {
    pub count: u32,
    pub has_more: bool,
    pub oldest: Option<i64>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct BucketFacts {
    pub region: Option<String>,
    pub versioning: BucketVersioning,
    pub access: BucketAccess,
    pub lifecycle_told: Told,
    pub lifecycle: Vec<LifecycleRule>,
    /// `None` when the storage does not tell.
    pub unfinished: Option<UnfinishedUploads>,
}

/// How far something is, for the app to read while it runs.
#[derive(Default, uniffi::Object)]
pub struct StorageProgress(Arc<Tally>);

#[uniffi::export]
impl StorageProgress {
    #[uniffi::constructor]
    pub fn new() -> Self {
        Self::default()
    }

    pub fn bytes(&self) -> u64 {
        self.0.bytes()
    }

    pub fn objects(&self) -> u64 {
        self.0.objects()
    }
}

/// What an object is called as a file on this device: never a way out of
/// the folder it is saved in.
#[uniffi::export]
pub fn safe_file_name(name: String) -> String {
    s3::safe_name(&name)
}

/// The storage of one account. It has no connection to end: each question
/// is a request.
#[derive(uniffi::Object)]
pub struct ObjectStorage {
    client: Arc<Client>,
    bucket: Option<String>,
}

fn labels(pairs: Vec<(String, String)>) -> Vec<ObjectLabel> {
    pairs.into_iter().map(|(name, value)| ObjectLabel { name, value }).collect()
}

#[uniffi::export(async_runtime = "tokio")]
impl ObjectStorage {
    /// The buckets by name, or the one the key is for.
    pub async fn buckets(&self) -> Result<Vec<StorageBucket>, MobileError> {
        if let Some(name) = &self.bucket {
            self.client.try_bucket(name).await?;
            return Ok(vec![StorageBucket { name: name.clone(), created: None }]);
        }
        let buckets = self.client.buckets().await?;
        Ok(buckets.into_iter().map(|b| StorageBucket { name: b.name, created: b.created }).collect())
    }

    pub async fn create_bucket(&self, name: String) -> Result<(), MobileError> {
        Ok(self.client.create_bucket(name.trim()).await?)
    }

    /// Without `contents`, only one that is empty. With it, every object and
    /// every old version goes first, for good.
    pub async fn delete_bucket(
        &self,
        name: String,
        contents: bool,
        progress: Arc<StorageProgress>,
    ) -> Result<(), MobileError> {
        if contents {
            self.client.empty_bucket(&name, &progress.0).await?;
        }
        Ok(self.client.delete_bucket(&name).await?)
    }

    pub async fn facts(&self, bucket: String) -> Result<BucketFacts, MobileError> {
        let facts = self.client.facts(&bucket).await?;
        let (lifecycle_told, rules) = match facts.lifecycle {
            s3::Told::Yes(rules) => (Told::Yes, rules),
            s3::Told::NotAllowed => (Told::NotAllowed, Vec::new()),
            s3::Told::NotOffered => (Told::NotOffered, Vec::new()),
        };
        Ok(BucketFacts {
            region: facts.region,
            versioning: match facts.versioning {
                s3::Told::Yes(s3::Versioning::On) => BucketVersioning::On,
                s3::Told::Yes(s3::Versioning::Paused) => BucketVersioning::Paused,
                s3::Told::Yes(s3::Versioning::Off) => BucketVersioning::Off,
                s3::Told::NotAllowed => BucketVersioning::NotAllowed,
                s3::Told::NotOffered => BucketVersioning::NotOffered,
            },
            access: match facts.access {
                s3::Told::Yes(s3::Access::Public) => BucketAccess::Public,
                s3::Told::Yes(s3::Access::Private) => BucketAccess::Private,
                s3::Told::NotAllowed => BucketAccess::NotAllowed,
                s3::Told::NotOffered => BucketAccess::NotOffered,
            },
            lifecycle_told,
            lifecycle: rules
                .into_iter()
                .map(|r| {
                    let (move_after_days, move_to) = r.move_after_days.unzip();
                    LifecycleRule {
                        name: r.name,
                        enabled: r.enabled,
                        prefix: r.prefix,
                        has_filter: r.has_filter,
                        delete_after_days: r.delete_after_days,
                        delete_on: r.delete_on,
                        move_after_days,
                        move_to,
                        delete_old_versions_after_days: r.delete_old_versions_after_days,
                        abort_uploads_after_days: r.abort_uploads_after_days,
                    }
                })
                .collect(),
            unfinished: match facts.unfinished {
                s3::Told::Yes(u) => Some(UnfinishedUploads { count: u.count, has_more: u.has_more, oldest: u.oldest }),
                _ => None,
            },
        })
    }

    /// Delete what is left of uploads that began more than a day ago.
    /// Returns how many there were.
    pub async fn clear_unfinished(&self, bucket: String) -> Result<u32, MobileError> {
        Ok(self.client.clear_unfinished(&bucket, ABANDONED).await?)
    }

    /// Add up what is in the bucket, by listing all of it.
    pub async fn measure(&self, bucket: String, progress: Arc<StorageProgress>) -> Result<BucketUsage, MobileError> {
        let usage = self.client.measure(&bucket, &progress.0).await?;
        Ok(BucketUsage {
            bucket,
            measured: chrono::Utc::now().timestamp(),
            objects: usage.objects,
            bytes: usage.bytes,
            modified: usage.modified,
            folders: usage.folders.into_iter().map(|f| FolderUsage { name: f.name, objects: f.objects, bytes: f.bytes }).collect(),
            classes: usage.classes.into_iter().map(|c| FolderUsage { name: c.name, objects: c.objects, bytes: c.bytes }).collect(),
        })
    }

    /// One page of what begins with `prefix`, up to the next slash; without
    /// `by_folder`, all of it.
    pub async fn list(
        &self,
        bucket: String,
        prefix: String,
        by_folder: bool,
        page: Option<String>,
    ) -> Result<StorageListing, MobileError> {
        let found = self.client.list(&bucket, &prefix, by_folder, page.as_deref()).await?;
        let objects = found.objects.into_iter();
        Ok(StorageListing {
            folders: found.folders,
            objects: objects
                .map(|o| StorageObject { key: o.key, size: o.size, modified: o.modified, storage_class: o.storage_class })
                .collect(),
            next: found.next,
        })
    }

    /// Whether there is an object `key`, or with a slash at its end anything
    /// in that folder.
    pub async fn exists(&self, bucket: String, key: String) -> Result<bool, MobileError> {
        Ok(if key.ends_with('/') { self.client.is_used(&bucket, &key).await? } else { self.client.exists(&bucket, &key).await? })
    }

    pub async fn details(&self, bucket: String, key: String) -> Result<ObjectDetails, MobileError> {
        let details = self.client.details(&bucket, &key).await?;
        // Many have none, or do not tell: the rest is worth showing.
        let tags = self.client.tags(&bucket, &key).await.unwrap_or_default();
        Ok(ObjectDetails {
            size: details.size,
            modified: details.modified,
            etag: details.etag,
            content_type: details.content_type,
            storage_class: details.storage_class,
            version: details.version,
            encryption: details.encryption,
            headers: labels(details.headers),
            metadata: labels(details.metadata),
            tags: labels(tags),
        })
    }

    pub async fn make_folder(&self, bucket: String, prefix: String) -> Result<(), MobileError> {
        Ok(self.client.make_folder(&bucket, &prefix).await?)
    }

    pub async fn set_type(&self, bucket: String, key: String, content_type: String) -> Result<(), MobileError> {
        Ok(self.client.set_type(&bucket, &key, &content_type).await?)
    }

    /// Delete these objects, and the folders among them (with a slash at the
    /// end) with everything in them.
    pub async fn delete(
        &self,
        bucket: String,
        keys: Vec<String>,
        progress: Arc<StorageProgress>,
    ) -> Result<(), MobileError> {
        let (folders, objects): (Vec<_>, Vec<_>) = keys.into_iter().partition(|k| k.ends_with('/'));
        self.client.delete(&bucket, &objects).await?;
        for folder in folders {
            self.client.delete_folder(&bucket, &folder, &progress.0).await?;
        }
        Ok(())
    }

    /// Copy or move an object, or a folder (both with a slash at the end),
    /// within the storage: nothing goes through this device.
    pub async fn copy(
        &self,
        from: ObjectPlace,
        to: ObjectPlace,
        moving: bool,
        replace: bool,
        progress: Arc<StorageProgress>,
    ) -> Result<(), MobileError> {
        let (from, to) = ((from.bucket.as_str(), from.key.as_str()), (to.bucket.as_str(), to.key.as_str()));
        if from.1.ends_with('/') {
            if !replace && self.client.is_used(to.0, to.1).await? {
                return Err(MobileError::FileExists(to.1.trim_end_matches('/').rsplit('/').next().unwrap_or_default().into()));
            }
            self.client.copy_folder(from, to, moving, &progress.0).await?;
        } else if moving {
            self.client.rename(from, to, replace).await?;
        } else {
            self.client.copy(from, to, replace).await?;
        }
        Ok(())
    }

    /// A link that opens the object without a key, for `seconds`: a week at
    /// the most.
    pub fn link(&self, bucket: String, key: String, seconds: u32) -> Result<String, MobileError> {
        Ok(self.client.link(&bucket, &key, seconds)?)
    }

    pub fn upload(&self, bucket: String, key: String, local: String, content_type: String) -> Arc<StorageUpload> {
        Arc::new(StorageUpload(Upload::new(Arc::clone(&self.client), bucket, key, PathBuf::from(local), content_type)))
    }

    /// Save the object at `local`, a file of the app's own. After a failure
    /// the same call goes on from where it was.
    pub async fn download(
        &self,
        bucket: String,
        key: String,
        local: String,
        progress: Arc<StorageProgress>,
    ) -> Result<(), MobileError> {
        Ok(self.client.download(&bucket, &key, &PathBuf::from(local), &progress.0).await?)
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ObjectPlace {
    pub bucket: String,
    pub key: String,
}

/// One upload, over as many tries as it takes.
#[derive(uniffi::Object)]
pub struct StorageUpload(Upload);

#[uniffi::export(async_runtime = "tokio")]
impl StorageUpload {
    /// Called again after a failure, it goes on.
    pub async fn run(&self, replace: bool, progress: Arc<StorageProgress>) -> Result<(), MobileError> {
        Ok(self.0.run(replace, &progress.0).await?)
    }

    /// Give it up, and leave no part of it in the storage.
    pub async fn abort(&self) -> Result<(), MobileError> {
        Ok(self.0.abort().await?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_address_is_taken_as_it_is_typed() {
        let of = |provider, typed: &str| {
            let (address, bucket) = address(provider, typed);
            (address, bucket.unwrap_or_default())
        };
        let is = |address: &str, bucket: &str| (address.to_owned(), bucket.to_owned());
        let other = StorageProvider::Other;
        assert_eq!(of(other, " s3.example.com/ "), is("https://s3.example.com", ""));
        assert_eq!(of(other, "http://10.0.0.5:9000"), is("http://10.0.0.5:9000", ""));
        assert_eq!(of(other, "https://s3.example.com/photos/"), is("https://s3.example.com", "photos"));
        assert_eq!(of(other, "https://s3.example.com/a/b"), is("https://s3.example.com/a/b", ""));
        let id = "0123456789ABCDEF0123456789abcdef";
        let r2 = "https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com";
        assert_eq!(of(StorageProvider::CloudflareR2, id), is(r2, ""));
        assert_eq!(of(StorageProvider::CloudflareR2, &format!("{r2}/photos")), is(r2, "photos"));
    }
}
