//! The buckets of an account, and what the storage says about one.

use reqwest::Method;

use crate::client::{hold, Call, Client};
use crate::error::tidy;
use crate::object::moment;
use crate::xml::{self, Element};
use crate::S3Error;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Bucket {
    pub name: String,
    /// Unix seconds.
    pub created: Option<i64>,
}

/// An answer that not every storage gives, and not to every key.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Told<T> {
    Yes(T),
    /// The key may not ask.
    NotAllowed,
    /// The storage has no such thing.
    NotOffered,
}

impl<T> Told<T> {
    /// `missing` stands for: there is none.
    fn from(answer: Result<T, S3Error>, missing: impl FnOnce() -> T) -> Result<Self, S3Error> {
        match answer {
            Ok(value) => Ok(Self::Yes(value)),
            Err(e) if e.is_refused() => Ok(Self::NotAllowed),
            Err(e) if e.is_not_offered() => Ok(Self::NotOffered),
            Err(e) if e.is_missing() => Ok(Self::Yes(missing())),
            Err(e @ S3Error::Service { .. }) if e.code() != "NoSuchBucket" => Ok(Self::NotOffered),
            Err(e) => Err(e),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Versioning {
    On,
    /// It was on: the old versions are still there.
    Paused,
    Off,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Access {
    /// Anyone can read or write something in it.
    Public,
    Private,
}

/// What the storage does with objects by itself, after a while.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LifecycleRule {
    pub name: String,
    pub enabled: bool,
    /// Empty for the whole bucket.
    pub prefix: String,
    /// It does not hold for every object under the prefix.
    pub has_filter: bool,
    pub delete_after_days: Option<u32>,
    pub delete_on: Option<i64>,
    /// After how many days, and to which class.
    pub move_after_days: Option<(u32, String)>,
    pub delete_old_versions_after_days: Option<u32>,
    pub abort_uploads_after_days: Option<u32>,
}

/// Uploads in parts that nobody finished. They cost storage and are in no
/// list of objects.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Unfinished {
    pub count: u32,
    /// There are more than were counted.
    pub has_more: bool,
    pub oldest: Option<i64>,
}

#[derive(Debug, Clone)]
pub struct Facts {
    pub region: Option<String>,
    pub versioning: Told<Versioning>,
    pub access: Told<Access>,
    pub lifecycle: Told<Vec<LifecycleRule>>,
    pub unfinished: Told<Unfinished>,
}

const EVERYONE: &str = "http://acs.amazonaws.com/groups/global/AllUsers";
/// Pages of unfinished uploads that are looked through.
const UPLOAD_PAGES: usize = 10;

struct Begun {
    key: String,
    id: String,
    at: Option<i64>,
}

impl Client {
    pub async fn buckets(&self) -> Result<Vec<Bucket>, S3Error> {
        let mut buckets: Vec<Bucket> = Vec::new();
        let mut page: Option<String> = None;
        // As many as an account can have, and an end to a server that has none.
        for _ in 0..100 {
            let mut call = Call::new(Method::GET, None, None);
            if let Some(page) = &page {
                call = call.ask("continuation-token", page);
            }
            let root = self.send(&call).await?.xml()?;
            if root.name != "ListAllMyBucketsResult" {
                return Err(S3Error::Answer("it is not a list of buckets".into()));
            }
            if let Some(all) = root.child("Buckets") {
                buckets.extend(all.all("Bucket").filter_map(|b| {
                    Some(Bucket { name: tidy(b.get("Name")?), created: moment(b.get("CreationDate")) })
                }));
            }
            page = root.get("ContinuationToken").map(str::to_owned);
            if page.is_none() {
                break;
            }
        }
        buckets.sort_by(|a, b| a.name.cmp(&b.name));
        buckets.dedup();
        Ok(buckets)
    }

    /// Whether the key opens this bucket, for one that may not list them.
    pub async fn try_bucket(&self, bucket: &str) -> Result<(), S3Error> {
        self.list(bucket, "", true, None).await.map(|_| ())
    }

    pub async fn create_bucket(&self, name: &str) -> Result<(), S3Error> {
        let is_ok = (3..=63).contains(&name.len())
            && name.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-' || b == b'.')
            && name.starts_with(|c: char| c.is_ascii_alphanumeric())
            && name.ends_with(|c: char| c.is_ascii_alphanumeric())
            && !name.contains("..");
        if !is_ok {
            return Err(S3Error::Invalid(
                "A bucket's name has 3 to 63 small letters, digits and hyphens, and begins and ends with a letter or digit".into(),
            ));
        }
        let region = &self.account.region;
        let mut call = Call::new(Method::PUT, Some(name), None);
        // Amazon's first region is the one without a name.
        if self.account.names_region && region != "us-east-1" {
            call = call.header("content-type", "application/xml").body(format!(
                "<CreateBucketConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">\
                 <LocationConstraint>{region}</LocationConstraint></CreateBucketConfiguration>"
            ));
        }
        call.again = false;
        self.send(&call).await.map(|_| ())
    }

    /// Only one that is empty: the storage refuses the others.
    pub async fn delete_bucket(&self, name: &str) -> Result<(), S3Error> {
        self.send(&Call::new(Method::DELETE, Some(name), None)).await.map(|_| ())
    }

    async fn about(&self, bucket: &str, what: &str) -> Result<Element, S3Error> {
        self.send(&Call::get(bucket).ask(what, "")).await?.xml()
    }

    /// What the storage says about the bucket. A question it does not
    /// answer does not keep the others.
    pub async fn facts(&self, bucket: &str) -> Result<Facts, S3Error> {
        let versioning = self.about(bucket, "versioning").await.map(|root| match root.get("Status") {
            Some("Enabled") => Versioning::On,
            Some("Suspended") => Versioning::Paused,
            _ => Versioning::Off,
        });
        let lifecycle = self.about(bucket, "lifecycle").await.map(|root| root.all("Rule").take(100).map(rule).collect());
        let location = self.about(bucket, "location").await.ok();
        let known = self.region_of(Some(bucket));
        let region = location.map(|root| tidy(&root.text)).map(|r| if r.is_empty() { known.clone() } else { r });
        Ok(Facts {
            region: region.or(Some(known)).filter(|r| !r.is_empty()),
            versioning: Told::from(versioning, || Versioning::Off)?,
            access: self.access(bucket).await?,
            lifecycle: Told::from(lifecycle, Vec::new)?,
            unfinished: Told::from(self.unfinished(bucket).await, Unfinished::default)?,
        })
    }

    /// Two things can open a bucket to everyone, its policy and its access
    /// list, and one switch closes both. It is only called private when
    /// nothing was left unsaid.
    async fn access(&self, bucket: &str) -> Result<Told<Access>, S3Error> {
        let block = self.about(bucket, "publicAccessBlock").await.ok();
        let blocks = |what: &str| block.as_ref().and_then(|b| b.get(what)).is_some_and(|t| t.trim().eq_ignore_ascii_case("true"));
        let status = Told::from(
            self.about(bucket, "policyStatus").await.map(|r| r.get("IsPublic").is_some_and(|t| t.trim().eq_ignore_ascii_case("true"))),
            || false,
        )?;
        let policy = self.send(&Call::get(bucket).ask("policy", "")).await.map(|reply| opens(&reply.body));
        let policy = Told::from(policy, || false)?;
        let list = Told::from(self.about(bucket, "acl").await.map(|root| lets_everyone(&root)), || false)?;

        let by_policy = match (&status, &policy) {
            _ if blocks("RestrictPublicBuckets") => Told::Yes(false),
            (Told::Yes(true), _) | (_, Told::Yes(true)) => Told::Yes(true),
            (Told::Yes(false), _) | (_, Told::Yes(false)) => Told::Yes(false),
            _ => policy,
        };
        let by_list = if blocks("IgnorePublicAcls") { Told::Yes(false) } else { list };
        Ok(match (by_policy, by_list) {
            (Told::Yes(true), _) | (_, Told::Yes(true)) => Told::Yes(Access::Public),
            (Told::NotAllowed, _) | (_, Told::NotAllowed) => Told::NotAllowed,
            (Told::NotOffered, Told::NotOffered) => Told::NotOffered,
            _ => Told::Yes(Access::Private),
        })
    }

    /// The uploads in parts that are in the bucket, but not those under way
    /// here.
    pub async fn unfinished(&self, bucket: &str) -> Result<Unfinished, S3Error> {
        let (begun, has_more) = self.begun(bucket).await?;
        Ok(Unfinished { count: begun.len() as u32, has_more, oldest: begun.iter().filter_map(|b| b.at).min() })
    }

    /// Delete what is left of uploads that began more than `older_than`
    /// seconds ago. Returns how many there were.
    pub async fn clear_unfinished(&self, bucket: &str, older_than: i64) -> Result<u32, S3Error> {
        let before = chrono::Utc::now().timestamp() - older_than;
        let mut cleared = 0;
        loop {
            let (mut begun, has_more) = self.begun(bucket).await?;
            begun.retain(|b| b.at.is_none_or(|at| at <= before));
            for upload in &begun {
                self.abort(bucket, &upload.key, &upload.id).await?;
                cleared += 1;
            }
            if !has_more || begun.is_empty() {
                return Ok(cleared);
            }
        }
    }

    async fn begun(&self, bucket: &str) -> Result<(Vec<Begun>, bool), S3Error> {
        let mut found = Vec::new();
        let mut from: Option<(String, String)> = None;
        for _ in 0..UPLOAD_PAGES {
            let mut call = Call::get(bucket).ask("uploads", "").ask("max-uploads", "1000");
            if let Some((key, id)) = &from {
                call = call.ask("key-marker", key).ask("upload-id-marker", id);
            }
            let root = self.send(&call).await?.xml()?;
            let ours = hold(&self.running).clone();
            found.extend(root.all("Upload").filter_map(|u| {
                let id = u.get("UploadId").filter(|id| !ours.contains(*id))?.to_owned();
                Some(Begun { key: u.child("Key")?.text.clone(), id, at: moment(u.get("Initiated")) })
            }));
            let next = root.get("NextKeyMarker").zip(root.get("NextUploadIdMarker"));
            let next = next.map(|(k, i)| (k.to_owned(), i.to_owned()));
            if root.get("IsTruncated").is_none_or(|t| t.trim() != "true") || next.is_none() || next == from {
                return Ok((found, false));
            }
            from = next;
        }
        Ok((found, true))
    }
}

fn rule(rule: &Element) -> LifecycleRule {
    let number = |parent: &str, name: &str| -> Option<u32> { rule.child(parent)?.get(name)?.trim().parse().ok() };
    let filter = rule.child("Filter");
    let both = filter.and_then(|f| f.child("And"));
    let prefix = rule.get("Prefix").or(filter.and_then(|f| f.get("Prefix"))).or(both.and_then(|b| b.get("Prefix")));
    LifecycleRule {
        name: tidy(rule.get("ID").unwrap_or_default()),
        enabled: rule.get("Status").is_some_and(|s| s.trim() == "Enabled"),
        prefix: tidy(prefix.unwrap_or_default()),
        has_filter: both.or(filter).is_some_and(|f| f.children.iter().any(|c| c.name != "Prefix")),
        delete_after_days: number("Expiration", "Days"),
        delete_on: rule.child("Expiration").and_then(|e| moment(e.get("Date"))),
        move_after_days: number("Transition", "Days")
            .zip(rule.child("Transition").and_then(|t| t.get("StorageClass")).map(tidy)),
        delete_old_versions_after_days: number("NoncurrentVersionExpiration", "NoncurrentDays"),
        abort_uploads_after_days: number("AbortIncompleteMultipartUpload", "DaysAfterInitiation"),
    }
}

/// Whether an access list has everyone on it.
fn lets_everyone(root: &xml::Element) -> bool {
    root.child("AccessControlList").is_some_and(|list| {
        list.all("Grant").any(|g| g.child("Grantee").and_then(|g| g.get("URI")).is_some_and(|uri| uri.trim() == EVERYONE))
    })
}

/// Whether a policy allows something to everyone, without a condition: some
/// storage only calls a bucket public when everything is allowed.
fn opens(policy: &[u8]) -> bool {
    let Ok(policy) = serde_json::from_slice::<serde_json::Value>(policy) else { return false };
    let statements = match &policy["Statement"] {
        serde_json::Value::Array(all) => all.clone(),
        one => vec![one.clone()],
    };
    let is_all = |value: &serde_json::Value| match value {
        serde_json::Value::String(who) => who == "*",
        serde_json::Value::Array(all) => all.iter().any(|who| who == "*"),
        _ => false,
    };
    statements.iter().any(|s| {
        let has_condition = s["Condition"].as_object().is_some_and(|c| !c.is_empty());
        s["Effect"] == "Allow" && !has_condition && (is_all(&s["Principal"]) || is_all(&s["Principal"]["AWS"]))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_policy_for_everyone_is_seen() {
        let policy = |principal: &str, more: &str| {
            opens(format!(r#"{{"Statement":[{{"Effect":"Allow","Principal":{principal},"Action":"s3:GetObject"{more}}}]}}"#).as_bytes())
        };
        assert!(policy(r#""*""#, "") && policy(r#"{"AWS":"*"}"#, "") && policy(r#"{"AWS":["1","*"]}"#, ""));
        assert!(!policy(r#"{"AWS":"arn:aws:iam::1:root"}"#, ""));
        assert!(!policy(r#""*""#, r#","Condition":{"IpAddress":{"aws:SourceIp":"10.0.0.0/8"}}"#));
        assert!(opens(br#"{"Statement":{"Effect":"Allow","Principal":"*"}}"#));
        assert!(!opens(br#"{"Statement":{"Effect":"Deny","Principal":"*"}}"#) && !opens(b"nonsense"));
    }

    #[test]
    fn an_access_list_for_everyone_is_seen() {
        let list = |uri: &str| {
            let text = format!(
                r#"<AccessControlPolicy><AccessControlList><Grant><Grantee xmlns:xsi="x" xsi:type="Group"><URI>{uri}</URI></Grantee>
                   <Permission>READ</Permission></Grant></AccessControlList></AccessControlPolicy>"#
            );
            lets_everyone(&xml::parse(text.as_bytes()).unwrap())
        };
        assert!(list(EVERYONE));
        assert!(!list("http://acs.amazonaws.com/groups/s3/LogDelivery"));
    }

    #[test]
    fn a_lifecycle_rule_is_read() {
        let root = xml::parse(
            br#"<LifecycleConfiguration><Rule><ID>old logs</ID><Status>Enabled</Status>
            <Filter><And><Prefix>logs/</Prefix><Tag><Key>a</Key><Value>b</Value></Tag></And></Filter>
            <Transition><Days>30</Days><StorageClass>GLACIER</StorageClass></Transition><Expiration><Days>365</Days></Expiration>
            <NoncurrentVersionExpiration><NoncurrentDays>7</NoncurrentDays></NoncurrentVersionExpiration>
            <AbortIncompleteMultipartUpload><DaysAfterInitiation>3</DaysAfterInitiation></AbortIncompleteMultipartUpload></Rule>
            <Rule><Status>Disabled</Status><Prefix/><Expiration><Date>2030-01-01T00:00:00Z</Date></Expiration></Rule></LifecycleConfiguration>"#,
        )
        .unwrap();
        let rules: Vec<_> = root.all("Rule").map(rule).collect();
        assert_eq!(
            rules[0],
            LifecycleRule {
                name: "old logs".into(),
                enabled: true,
                prefix: "logs/".into(),
                has_filter: true,
                delete_after_days: Some(365),
                delete_on: None,
                move_after_days: Some((30, "GLACIER".into())),
                delete_old_versions_after_days: Some(7),
                abort_uploads_after_days: Some(3),
            }
        );
        assert_eq!(rules[1], LifecycleRule { delete_on: Some(1893456000), ..Default::default() });
    }
}
