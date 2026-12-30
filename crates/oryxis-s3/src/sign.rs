//! AWS Signature Version 4, as S3 wants it: the path is encoded once and
//! never tidied up.

use chrono::{DateTime, Utc};
use hmac::{Hmac, KeyInit, Mac};
use sha2::{Digest, Sha256};
use zeroize::Zeroizing;

const ALGORITHM: &str = "AWS4-HMAC-SHA256";
/// In a presigned link, where nobody knows the body yet.
const UNSIGNED: &str = "UNSIGNED-PAYLOAD";

#[derive(Clone, Copy)]
pub(crate) struct Keys<'a> {
    pub access: &'a str,
    pub secret: &'a str,
    pub token: Option<&'a str>,
    pub region: &'a str,
}

pub(crate) type Pairs = Vec<(String, String)>;

pub(crate) fn sha256_hex(data: &[u8]) -> String {
    hex::encode(Sha256::digest(data))
}

/// Percent-encode everything but the unreserved characters, and in a path
/// the slashes.
pub(crate) fn encode(text: &str, is_path: bool) -> String {
    let mut out = String::with_capacity(text.len());
    for byte in text.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'.' | b'_' | b'~' => out.push(byte as char),
            b'/' if is_path => out.push('/'),
            _ => {
                out.push('%');
                out.push_str(&hex::encode_upper([byte]));
            }
        }
    }
    out
}

/// The query as it is signed and sent: encoded, and in order.
pub(crate) fn query_string(query: &[(String, String)]) -> String {
    let mut pairs: Vec<_> = query.iter().map(|(k, v)| (encode(k, false), encode(v, false))).collect();
    pairs.sort();
    pairs.iter().map(|(k, v)| format!("{k}={v}")).collect::<Vec<_>>().join("&")
}

fn hmac(key: &[u8], data: &str) -> Zeroizing<Vec<u8>> {
    let mut mac = Hmac::<Sha256>::new_from_slice(key).expect("HMAC takes a key of any length");
    mac.update(data.as_bytes());
    Zeroizing::new(mac.finalize().into_bytes().to_vec())
}

fn scope(region: &str, now: DateTime<Utc>) -> String {
    format!("{}/{region}/s3/aws4_request", now.format("%Y%m%d"))
}

pub(crate) fn stamp(now: DateTime<Utc>) -> String {
    now.format("%Y%m%dT%H%M%SZ").to_string()
}

/// `path` is encoded already. Returns the names of the headers that were
/// signed, and the signature.
fn signature(
    method: &str,
    path: &str,
    query: &str,
    headers: &[(String, String)],
    payload: &str,
    keys: &Keys<'_>,
    now: DateTime<Utc>,
) -> (String, String) {
    let mut headers: Vec<_> = headers.iter().map(|(k, v)| (k.to_lowercase(), v.trim())).collect();
    headers.sort();
    let names = headers.iter().map(|(k, _)| k.as_str()).collect::<Vec<_>>().join(";");
    let lines: String = headers.iter().map(|(k, v)| format!("{k}:{v}\n")).collect();
    let request = format!("{method}\n{path}\n{query}\n{lines}\n{names}\n{payload}");
    let scope = scope(keys.region, now);
    let text = format!("{ALGORITHM}\n{}\n{scope}\n{}", stamp(now), sha256_hex(request.as_bytes()));

    let start = Zeroizing::new(format!("AWS4{}", keys.secret));
    let mut key = Zeroizing::new(start.as_bytes().to_vec());
    for part in scope.split('/') {
        key = hmac(&key, part);
    }
    (names, hex::encode(&*hmac(&key, &text)))
}

/// Add to `headers` what signs them. They have to hold `host` and
/// `x-amz-content-sha256`, and be sent as they are.
pub(crate) fn sign(
    method: &str,
    path: &str,
    query: &[(String, String)],
    headers: &mut Pairs,
    keys: &Keys<'_>,
    now: DateTime<Utc>,
) {
    headers.push(("x-amz-date".into(), stamp(now)));
    if let Some(token) = keys.token {
        headers.push(("x-amz-security-token".into(), token.into()));
    }
    let payload = headers.iter().find(|(k, _)| k == "x-amz-content-sha256").map(|(_, v)| v.clone()).unwrap_or_default();
    let (names, signature) =
        signature(method, path, &query_string(query), headers, &payload, keys, now);
    let credential = format!("{}/{}", keys.access, scope(keys.region, now));
    headers.push((
        "authorization".into(),
        format!("{ALGORITHM} Credential={credential},SignedHeaders={names},Signature={signature}"),
    ));
}

/// The query of a link that needs no key to open, for `seconds` from `now`.
pub(crate) fn presign(
    path: &str,
    host: &str,
    keys: &Keys<'_>,
    seconds: u32,
    now: DateTime<Utc>,
) -> String {
    let mut query: Pairs = vec![
        ("X-Amz-Algorithm".into(), ALGORITHM.into()),
        ("X-Amz-Credential".into(), format!("{}/{}", keys.access, scope(keys.region, now))),
        ("X-Amz-Date".into(), stamp(now)),
        ("X-Amz-Expires".into(), seconds.to_string()),
        ("X-Amz-SignedHeaders".into(), "host".into()),
    ];
    if let Some(token) = keys.token {
        query.push(("X-Amz-Security-Token".into(), token.into()));
    }
    let query = query_string(&query);
    let headers = [("host".to_owned(), host.to_owned())];
    let (_, signature) = signature("GET", path, &query, &headers, UNSIGNED, keys, now);
    format!("{query}&X-Amz-Signature={signature}")
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::TimeZone;

    const EXAMPLE: Keys<'_> = Keys {
        access: "AKIAIOSFODNN7EXAMPLE",
        secret: "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
        token: None,
        region: "us-east-1",
    };
    const NOTHING: &str = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    fn then() -> DateTime<Utc> {
        Utc.with_ymd_and_hms(2013, 5, 24, 0, 0, 0).unwrap()
    }

    fn pairs(all: &[(&str, &str)]) -> Pairs {
        all.iter().map(|(k, v)| ((*k).into(), (*v).into())).collect()
    }

    fn signed(method: &str, path: &str, query: &[(&str, &str)], headers: &[(&str, &str)], hash: &str) -> String {
        let mut all = pairs(&[("host", "examplebucket.s3.amazonaws.com"), ("x-amz-content-sha256", hash)]);
        all.extend(pairs(headers));
        sign(method, path, &pairs(query), &mut all, &EXAMPLE, then());
        all.pop().unwrap().1.rsplit_once("Signature=").unwrap().1.to_owned()
    }

    /// The examples of the S3 API reference, "Signature Calculations for
    /// the Authorization Header: Transferring Payload in a Single Chunk".
    #[test]
    fn the_examples_that_amazon_publishes() {
        assert_eq!(sha256_hex(b""), NOTHING);
        assert_eq!(
            signed("GET", "/test.txt", &[], &[("range", "bytes=0-9")], NOTHING),
            "f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"
        );
        assert_eq!(
            signed(
                "PUT",
                &encode("/test$file.text", true),
                &[],
                &[("date", "Fri, 24 May 2013 00:00:00 GMT"), ("x-amz-storage-class", "REDUCED_REDUNDANCY")],
                &sha256_hex(b"Welcome to Amazon S3."),
            ),
            "98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd"
        );
        assert_eq!(
            signed("GET", "/", &[("lifecycle", "")], &[], NOTHING),
            "fea454ca298b7da1c68078a5d1bdbfbbe0d65c699e0f91ac7a200a0136783543"
        );
        assert_eq!(
            signed("GET", "/", &[("prefix", "J"), ("max-keys", "2")], &[], NOTHING),
            "34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7"
        );
    }

    /// "Authenticating Requests: Using Query Parameters", in the same place.
    #[test]
    fn the_link_that_amazon_publishes() {
        let query = presign("/test.txt", "examplebucket.s3.amazonaws.com", &EXAMPLE, 86400, then());
        assert!(query.starts_with(
            "X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=AKIAIOSFODNN7EXAMPLE%2F20130524%2Fus-east-1%2Fs3%2F\
             aws4_request&X-Amz-Date=20130524T000000Z&X-Amz-Expires=86400&X-Amz-SignedHeaders=host&"
        ));
        assert!(
            query.ends_with("X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404"),
            "{query}"
        );
    }

    /// Made with botocore 1.x, Amazon's own signer for Python: names that are
    /// easily encoded wrong, and a session token.
    #[test]
    fn the_same_as_botocore() {
        let keys = Keys { token: Some("a/session+token=="), ..EXAMPLE };
        for (method, key, body, expected) in [
            (
                "GET", "a b+c%25//é 日本/~x (1)!*'.txt", "hello",
                "b55d4693117b5ee8d2c1f26ed41460365ab7a68f80a0e51cfa96ef5a25964c07",
            ),
            (
                "DELETE", "/start//", "hello",
                "91cbe1c8c80d675a4c5264938a62529652d881fc0fe111e2947e8facfbf77264",
            ),
        ] {
            let mut headers = pairs(&[
                ("host", "s3.eu-central-1.amazonaws.com"),
                ("x-amz-content-sha256", &sha256_hex(body.as_bytes())),
            ]);
            let path = format!("/examplebucket/{}", encode(key, true));
            sign(method, &path, &[], &mut headers, &Keys { region: "eu-central-1", ..keys }, then());
            assert!(headers.pop().unwrap().1.ends_with(&format!("Signature={expected}")), "{key}");
        }
        let query =
            presign(&encode("/a b+c.txt", true), "examplebucket.s3.amazonaws.com", &keys, 60, then());
        assert!(
            query.ends_with("X-Amz-Signature=92965a9b02ac7b2547697b0af712689d6704d76a482a264b229044d3a5abae68"),
            "{query}"
        );
    }

    #[test]
    fn a_name_is_encoded_as_s3_wants_it() {
        assert_eq!(encode("a b+c%d//é/日本~_-.", true), "a%20b%2Bc%25d//%C3%A9/%E6%97%A5%E6%9C%AC~_-.");
        assert_eq!(encode("a/b=c", false), "a%2Fb%3Dc");
        assert_eq!(query_string(&pairs(&[("uploads", ""), ("part number", "1"), ("a-b", "/")])), "a-b=%2F&part%20number=1&uploads=");
    }
}
