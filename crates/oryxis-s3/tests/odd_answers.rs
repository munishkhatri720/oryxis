//! Answers that no good server gives, or only on a bad day.

use std::collections::VecDeque;
use std::sync::{Arc, Mutex};

use axum::body::{Body, Bytes};
use axum::extract::{DefaultBodyLimit, State};
use axum::http::{HeaderMap, Method, Response, Uri};
use axum::Router;
use oryxis_s3::{Account, Client, S3Error, Tally, Told, Upload};
use zeroize::Zeroizing;

type Answer = (u16, Vec<(&'static str, String)>, Body);

#[derive(Default)]
struct Played {
    answers: Mutex<VecDeque<Answer>>,
    asked: Mutex<Vec<(String, HeaderMap)>>,
}

async fn play(State(played): State<Arc<Played>>, method: Method, uri: Uri, headers: HeaderMap, body: Bytes) -> Response<Body> {
    drop(body);
    played.asked.lock().unwrap().push((format!("{method} {uri}"), headers));
    let (status, headers, body) = played.answers.lock().unwrap().pop_front().expect("one more request than answers");
    let mut answer = Response::builder().status(status);
    for (name, value) in headers {
        answer = answer.header(name, value);
    }
    answer.body(body).unwrap()
}

/// A server that gives these answers in turn.
async fn playing(answers: Vec<Answer>) -> (Arc<Client>, Arc<Played>) {
    let played = Arc::new(Played { answers: Mutex::new(answers.into()), ..Default::default() });
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}", listener.local_addr().unwrap());
    let app = Router::new().fallback(play).layer(DefaultBodyLimit::disable()).with_state(Arc::clone(&played));
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let account = Account {
        endpoint: Some(endpoint),
        region: "us-east-1".into(),
        access_key: Zeroizing::new("ACCESSKEY".into()),
        secret_key: Zeroizing::new("SECRETKEY".into()),
        session_token: Some(Zeroizing::new("TOKEN".into())),
        path_style: true,
        unencrypted: true,
        names_region: true,
    };
    (Arc::new(Client::new(account).unwrap()), played)
}

fn xml(status: u16, text: &str) -> Answer {
    (status, vec![("content-type", "application/xml".into())], Body::from(text.to_owned()))
}

fn asked(played: &Played) -> Vec<String> {
    played.asked.lock().unwrap().iter().map(|(line, _)| line.clone()).collect()
}

const EMPTY: &str = "<ListBucketResult><IsTruncated>false</IsTruncated></ListBucketResult>";

#[tokio::test]
async fn a_busy_storage_is_asked_again() {
    let busy = "<Error><Code>SlowDown</Code><Message>Please reduce your request rate.</Message></Error>";
    let (client, played) = playing(vec![xml(503, busy), xml(500, ""), xml(200, EMPTY)]).await;
    client.try_bucket("photos").await.unwrap();
    assert_eq!(asked(&played).len(), 3);
    // And not for ever.
    let (client, played) = playing(vec![xml(503, busy), xml(503, busy), xml(503, busy)]).await;
    assert!(client.try_bucket("photos").await.is_err());
    assert_eq!(asked(&played).len(), 3);
}

#[tokio::test]
async fn a_bucket_elsewhere_is_signed_for_its_region_and_no_redirect_is_followed() {
    let elsewhere = "<Error><Code>PermanentRedirect</Code><Endpoint>evil.example.com</Endpoint></Error>";
    let moved = |region: &str| {
        let headers = vec![("x-amz-bucket-region", region.to_owned()), ("location", "http://evil.example.com/".into())];
        (301, headers, Body::from(elsewhere))
    };
    let (client, played) = playing(vec![moved("eu-west-3"), xml(200, EMPTY), xml(200, EMPTY)]).await;
    client.try_bucket("photos").await.unwrap();
    client.try_bucket("photos").await.unwrap();
    let signed: Vec<bool> = {
        let asked = played.asked.lock().unwrap();
        asked.iter().map(|(_, h)| h["authorization"].to_str().unwrap().contains("/eu-west-3/s3/")).collect()
    };
    assert_eq!(signed, [false, true, true]);
    // One that is no region, or does not end, is an error.
    let (client, _) = playing(vec![moved("evil.example.com/")]).await;
    assert!(client.try_bucket("photos").await.is_err());
    let (client, _) = playing(vec![moved("eu-west-3"), moved("eu-west-1")]).await;
    assert!(client.try_bucket("photos").await.is_err());
}

#[tokio::test]
async fn something_else_than_a_storage_is_told_apart() {
    for (status, text) in [(200, "<!DOCTYPE html><html><body>Welcome</body></html>"), (404, "404 page not found"), (200, "{}"), (200, "<Other/>")] {
        let (client, _) = playing(vec![xml(status, text)]).await;
        let said = client.buckets().await.unwrap_err();
        assert!(matches!(said, S3Error::Answer(_)), "{text}: {said:?}");
    }
    let (client, _) = playing(vec![xml(200, &"x".repeat(9 * 1024 * 1024))]).await;
    assert!(client.buckets().await.unwrap_err().to_string().contains("too long"));
}

#[tokio::test]
async fn a_list_that_does_not_belong_to_the_folder_deletes_nothing_else() {
    let list = "<ListBucketResult><IsTruncated>false</IsTruncated><Contents><Key>logs/a</Key><Size>1</Size></Contents>\
                <Contents><Key>photos/b</Key><Size>1</Size></Contents></ListBucketResult>";
    let (client, _) = playing(vec![xml(200, list)]).await;
    let page = client.list("bucket", "logs/", false, None).await.unwrap();
    assert_eq!(page.objects.iter().map(|o| o.key.as_str()).collect::<Vec<_>>(), ["logs/a"]);
    // One without an end.
    let endless = "<ListBucketResult><IsTruncated>true</IsTruncated><NextContinuationToken>x</NextContinuationToken></ListBucketResult>";
    let (client, played) = playing(vec![xml(200, endless), xml(200, endless)]).await;
    assert!(client.measure("bucket", &Tally::default()).await.unwrap_err().to_string().contains("no end"));
    assert_eq!(asked(&played).len(), 2);
}

#[tokio::test]
async fn a_refusal_in_a_good_answer_is_an_error() {
    let head = || (200, vec![("content-length", "0".into()), ("etag", "\"e\"".into())], Body::empty());
    let failed = "<Error><Code>InternalError</Code><Message>We encountered an internal error.</Message></Error>";
    // The original of a move that failed is never deleted: there is no
    // answer left for that.
    let (client, played) = playing(vec![head(), xml(200, failed)]).await;
    assert!(client.rename(("bucket", "a"), ("bucket", "b"), true).await.is_err());
    assert_eq!(asked(&played), ["HEAD /bucket/a", "PUT /bucket/b"]);

    let some = "<DeleteResult><Error><Key>a</Key><Code>AccessDenied</Code><Message>Access Denied</Message></Error></DeleteResult>";
    let (client, _) = playing(vec![xml(200, some)]).await;
    let refused = client.delete("bucket", &["a".into(), "b".into()]).await.unwrap_err();
    assert!(refused.is_refused(), "{refused}");
}

#[tokio::test]
async fn a_download_that_breaks_goes_on_and_one_that_changed_starts_over() {
    let dir = tempfile::tempdir().unwrap();
    let local = dir.path().join("file");
    let full = |etag: &str, text: &'static str| (200, vec![("etag", format!("\"{etag}\""))], Body::from(text));
    // Ends in the middle without saying so.
    let broken = |etag: &str, text: &'static str| {
        use http_body::Frame;
        /// What it sends, and then for how long the line still holds.
        struct Breaks(Option<Bytes>, std::pin::Pin<Box<tokio::time::Sleep>>);
        impl http_body::Body for Breaks {
            type Data = Bytes;
            type Error = std::io::Error;
            fn poll_frame(
                mut self: std::pin::Pin<&mut Self>,
                cx: &mut std::task::Context<'_>,
            ) -> std::task::Poll<Option<Result<Frame<Bytes>, std::io::Error>>> {
                match self.0.take() {
                    Some(data) => std::task::Poll::Ready(Some(Ok(Frame::data(data)))),
                    None => self.1.as_mut().poll(cx).map(|()| Some(Err(std::io::Error::other("cable cut")))),
                }
            }
        }
        let text = Bytes::from_static(text.as_bytes());
        let holds = Box::pin(tokio::time::sleep(std::time::Duration::from_millis(300)));
        (200, vec![("etag", format!("\"{etag}\"")), ("content-length", "10".into())], Body::new(Breaks(Some(text), holds)))
    };
    let rest = (206, vec![("etag", "\"one\"".into()), ("content-range", "bytes 5-9/10".into())], Body::from("56789"));
    let (client, played) = playing(vec![broken("one", "01234"), rest]).await;
    let tally = Arc::new(Tally::default());
    client.download("bucket", "a", &local, &tally).await.unwrap();
    assert_eq!(std::fs::read_to_string(&local).unwrap(), "0123456789");
    let second = played.asked.lock().unwrap()[1].1.clone();
    assert_eq!((second["range"].to_str().unwrap(), second["if-match"].to_str().unwrap()), ("bytes=5-", "\"one\""));

    // It is another one by now.
    let (client, _) = playing(vec![broken("one", "01234"), xml(412, ""), full("two", "new")]).await;
    client.download("bucket", "a", &local, &tally).await.unwrap();
    assert_eq!(std::fs::read_to_string(&local).unwrap(), "new");
    // A server that sends everything all the same.
    let (client, _) = playing(vec![broken("one", "01234"), full("one", "0123456789")]).await;
    client.download("bucket", "a", &local, &tally).await.unwrap();
    assert_eq!(std::fs::read_to_string(&local).unwrap(), "0123456789");
    // Or the wrong piece.
    let wrong = (206, vec![("content-range", "bytes 0-4/10".into())], Body::from("01234"));
    let (client, _) = playing(vec![broken("one", "01234"), wrong]).await;
    assert!(client.download("bucket", "a", &local, &tally).await.is_err());
}

#[tokio::test]
async fn a_lost_yes_is_no_second_upload() {
    let dir = tempfile::tempdir().unwrap();
    let file = dir.path().join("file");
    std::fs::write(&file, vec![1; 9 * 1024 * 1024]).unwrap();
    let part = || (200, vec![("etag", "\"p\"".into())], Body::empty());
    let begun = "<InitiateMultipartUploadResult><UploadId>id/1+2=</UploadId></InitiateMultipartUploadResult>";
    let gone = "<Error><Code>NoSuchUpload</Code></Error>";
    let there = (200, vec![("etag", "\"abc-2\"".into()), ("content-length", (9 * 1024 * 1024).to_string())], Body::empty());
    let (client, played) = playing(vec![
        xml(404, ""), xml(200, begun), part(), part(), xml(502, ""), xml(404, gone), there,
    ])
    .await;
    let upload = Upload::new(client, "bucket".into(), "k".into(), file, "text/plain".into());
    upload.run(false, &Arc::default()).await.unwrap();
    let asked = asked(&played);
    assert_eq!(asked[2], "PUT /bucket/k?partNumber=1&uploadId=id%2F1%2B2%3D");
    assert_eq!(asked[4..6], ["POST /bucket/k?uploadId=id%2F1%2B2%3D"; 2]);
    // Done, there is nothing to take away: that would be one more request.
    upload.abort().await.unwrap();
}

#[tokio::test]
async fn a_storage_that_offers_little_is_still_shown() {
    let not = || xml(501, "<Error><Code>NotImplemented</Code><Message>no</Message></Error>");
    let denied = || xml(403, "<Error><Code>AccessDenied</Code><Message>Access Denied</Message></Error>");
    let (client, _) = playing((0..8).map(|_| not()).collect()).await;
    let facts = client.facts("bucket").await.unwrap();
    assert_eq!((facts.versioning, facts.access), (Told::NotOffered, Told::NotOffered));
    assert_eq!((facts.lifecycle, facts.unfinished), (Told::NotOffered, Told::NotOffered));
    let (client, _) = playing((0..8).map(|_| denied()).collect()).await;
    let facts = client.facts("bucket").await.unwrap();
    assert_eq!((facts.versioning, facts.access), (Told::NotAllowed, Told::NotAllowed));
}

#[tokio::test]
async fn no_secret_is_in_an_error() {
    let text = "<Error><Code>SignatureDoesNotMatch</Code><Message>bad</Message><StringToSign>SECRETKEY TOKEN</StringToSign></Error>";
    let (client, _) = playing(vec![xml(403, text)]).await;
    let refused = client.buckets().await.unwrap_err();
    assert!(!format!("{refused} {refused:?}").contains("TOKEN"));
    let hostile = format!("<Error><Code>Odd</Code><Message>{}\u{202e}&#10;x</Message></Error>", "long ".repeat(500));
    let (client, _) = playing(vec![xml(400, &hostile)]).await;
    let said = client.buckets().await.unwrap_err().to_string();
    assert!(said.len() < 600 && !said.contains(['\n', '\u{202e}']), "{said}");
}
