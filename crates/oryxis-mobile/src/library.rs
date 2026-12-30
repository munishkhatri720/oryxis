//! What a vault holds besides hosts: keys, identities, snippets, groups
//! and the servers it trusts.

use oryxis_core::snippet_vars::{snippet_placeholders, substitute_snippet_vars};
use oryxis_core::models::{self, Group};
use oryxis_vault::{EcdsaCurveChoice, GenerateSpec, GeneratedKey, RsaBits};

use crate::desktop::fingerprint;
use crate::prompts::secret;
use crate::vault::{parse_id, parse_optional};
use crate::{MobileError, MobileVault};

#[derive(Debug, Clone, uniffi::Record)]
pub struct Key {
    pub id: String,
    pub label: String,
    pub algorithm: String,
    pub fingerprint: String,
    pub public_key: String,
    /// `false` for a public line kept without its private half (or one a
    /// device synced without its secrets).
    pub has_private: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum KeyKind {
    Ed25519,
    Rsa4096,
    EcdsaP256,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Identity {
    pub id: String,
    pub label: String,
    pub username: Option<String>,
    pub key_id: Option<String>,
    pub has_password: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct IdentityDraft {
    pub id: Option<String>,
    pub label: String,
    pub username: Option<String>,
    /// `None` keeps the stored password, an empty text removes it.
    pub password: Option<String>,
    pub key_id: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Snippet {
    pub id: String,
    pub label: String,
    pub command: String,
    /// One command. A desktop snippet of several steps is shown here but
    /// neither run nor edited, which would lose its steps.
    pub simple: bool,
    /// What to ask for before it runs. Empty when it has none.
    #[uniffi(default = [])]
    pub variables: Vec<SnippetVariable>,
}

/// `{name}` or `{name:value}` in a snippet's command.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SnippetVariable {
    pub name: String,
    /// The default, or what was typed.
    pub value: String,
}

/// The command with its variables filled in.
#[uniffi::export]
pub fn fill_snippet(command: String, variables: Vec<SnippetVariable>) -> String {
    let variables: Vec<_> = variables.into_iter().map(|v| (v.name, v.value)).collect();
    substitute_snippet_vars(&command, &variables)
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SnippetDraft {
    pub id: Option<String>,
    pub label: String,
    pub command: String,
}

/// A server whose key, or a remote desktop's certificate, was trusted.
#[derive(Debug, Clone, uniffi::Record)]
pub struct KnownServer {
    pub id: String,
    pub hostname: String,
    pub port: u16,
    pub key_type: String,
    pub fingerprint: String,
}

pub(crate) fn named(label: &str) -> Result<&str, MobileError> {
    match label.trim() {
        "" => Err(MobileError::Invalid("A name is needed".into())),
        label => Ok(label),
    }
}

#[uniffi::export]
impl MobileVault {
    /// Every group's full path, sorted.
    pub fn groups(&self) -> Result<Vec<String>, MobileError> {
        let groups = self.unlocked()?.list_groups()?;
        let mut paths: Vec<String> = groups.iter().map(|g| Group::path_of(&groups, g.id)).collect();
        paths.sort_by_cached_key(|p| p.to_lowercase());
        Ok(paths)
    }

    pub fn keys(&self) -> Result<Vec<Key>, MobileError> {
        let store = self.unlocked()?;
        store
            .list_keys()?
            .into_iter()
            .map(|k| {
                Ok(Key {
                    has_private: store.get_key_private(&k.id)?.is_some(),
                    id: k.id.to_string(),
                    label: k.label,
                    algorithm: k.algorithm.to_string(),
                    fingerprint: k.fingerprint,
                    public_key: k.public_key,
                })
            })
            .collect()
    }

    /// Make a key pair and return its id. RSA takes seconds.
    pub fn generate_key(&self, label: String, kind: KeyKind) -> Result<String, MobileError> {
        let spec = match kind {
            KeyKind::Ed25519 => GenerateSpec::Ed25519,
            KeyKind::Rsa4096 => GenerateSpec::Rsa { bits: RsaBits::B4096 },
            KeyKind::EcdsaP256 => GenerateSpec::Ecdsa { curve: EcdsaCurveChoice::P256 },
        };
        // Before the work, and not held through it.
        drop(self.unlocked()?);
        self.keep_key(oryxis_vault::generate_key(named(&label)?, "", spec)?)
    }

    /// Keep a private key file's text (OpenSSH, PEM or PuTTY). A
    /// passphrase opens it here and is not stored: the vault is what
    /// protects the key from then on.
    pub fn import_key(
        &self,
        label: String,
        text: String,
        passphrase: Option<String>,
    ) -> Result<String, MobileError> {
        let text = secret(text);
        let passphrase = passphrase.map(secret);
        let key = oryxis_vault::import_key(named(&label)?, &text, passphrase.as_ref().map(|p| p.as_str()))?;
        self.keep_key(key)
    }

    pub fn delete_key(&self, id: String) -> Result<(), MobileError> {
        Ok(self.unlocked()?.delete_key(&parse_id(&id)?)?)
    }

    pub fn identities(&self) -> Result<Vec<Identity>, MobileError> {
        let store = self.unlocked()?;
        let with_password = store.list_identity_ids_with_password()?;
        Ok(store
            .list_identities()?
            .into_iter()
            .map(|i| Identity {
                has_password: with_password.contains(&i.id),
                id: i.id.to_string(),
                label: i.label,
                username: i.username,
                key_id: i.key_id.map(|id| id.to_string()),
            })
            .collect())
    }

    pub fn save_identity(&self, draft: IdentityDraft) -> Result<String, MobileError> {
        let label = named(&draft.label)?;
        let store = self.unlocked()?;
        let mut identity = match parse_optional(draft.id.as_deref())? {
            Some(id) => store
                .list_identities()?
                .into_iter()
                .find(|i| i.id == id)
                .ok_or_else(|| MobileError::NotFound("identity".into()))?,
            None => models::Identity::new(label),
        };
        identity.label = label.to_owned();
        identity.username = draft.username.map(|u| u.trim().to_owned()).filter(|u| !u.is_empty());
        identity.key_id = parse_optional(draft.key_id.as_deref())?;
        identity.updated_at = chrono::Utc::now();
        let password = draft.password.map(secret);
        store.save_identity(&identity, password.as_ref().map(|p| p.as_str()))?;
        Ok(identity.id.to_string())
    }

    pub fn delete_identity(&self, id: String) -> Result<(), MobileError> {
        Ok(self.unlocked()?.delete_identity(&parse_id(&id)?)?)
    }

    pub fn snippets(&self) -> Result<Vec<Snippet>, MobileError> {
        Ok(self
            .unlocked()?
            .list_snippets()?
            .into_iter()
            .map(|s| Snippet {
                simple: !s.has_steps(),
                variables: snippet_placeholders(&s.command)
                    .into_iter()
                    .map(|(name, value)| SnippetVariable { name, value })
                    .collect(),
                id: s.id.to_string(),
                label: s.label,
                command: s.command,
            })
            .collect())
    }

    pub fn save_snippet(&self, draft: SnippetDraft) -> Result<String, MobileError> {
        let label = named(&draft.label)?;
        if draft.command.trim().is_empty() {
            return Err(MobileError::Invalid("A snippet needs a command".into()));
        }
        let store = self.unlocked()?;
        let mut snippet = match parse_optional(draft.id.as_deref())? {
            Some(id) => store
                .list_snippets()?
                .into_iter()
                .find(|s| s.id == id)
                .ok_or_else(|| MobileError::NotFound("snippet".into()))?,
            None => models::Snippet::new(label, ""),
        };
        if snippet.has_steps() {
            return Err(MobileError::Invalid("This snippet has several steps: edit it on the desktop".into()));
        }
        snippet.label = label.to_owned();
        snippet.command = draft.command;
        snippet.updated_at = chrono::Utc::now();
        store.save_snippet(&snippet)?;
        Ok(snippet.id.to_string())
    }

    pub fn delete_snippet(&self, id: String) -> Result<(), MobileError> {
        Ok(self.unlocked()?.delete_snippet(&parse_id(&id)?)?)
    }

    pub fn known_servers(&self) -> Result<Vec<KnownServer>, MobileError> {
        let store = self.unlocked()?;
        let keys = store.list_known_hosts()?.into_iter().map(|h| KnownServer {
            id: h.id.to_string(),
            hostname: h.hostname,
            port: h.port,
            key_type: h.key_type,
            fingerprint: h.fingerprint,
        });
        let certificates = store.list_rdp_certificates()?.into_iter().map(|c| KnownServer {
            id: c.id.to_string(),
            hostname: c.hostname,
            port: c.port,
            key_type: "TLS certificate".into(),
            fingerprint: fingerprint(&c.sha256),
        });
        Ok(keys.chain(certificates).collect())
    }

    /// Stop trusting a server's key: the next connection asks again.
    pub fn forget_server(&self, id: String) -> Result<(), MobileError> {
        let (store, id) = (self.unlocked()?, parse_id(&id)?);
        if store.list_rdp_certificates()?.iter().any(|c| c.id == id) {
            return Ok(store.delete_rdp_certificate(&id)?);
        }
        Ok(store.delete_known_host(&id)?)
    }
}

impl MobileVault {
    fn keep_key(&self, made: GeneratedKey) -> Result<String, MobileError> {
        let pem = secret(made.private_pem);
        self.unlocked()?.save_key(&made.key, Some(&pem))?;
        Ok(made.key.id.to_string())
    }
}
