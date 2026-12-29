//! The tests' OneDrive or Dropbox, for the app's own tests:
//! `play_service onedrive 47854`.

#[allow(dead_code)]
#[path = "../tests/common/service.rs"]
mod service;

fn main() {
    let mut args = std::env::args().skip(1);
    let kind = args.next().and_then(|name| service::Kind::named(&name)).expect("onedrive or dropbox");
    let port = args.next().and_then(|p| p.parse().ok()).expect("a port");
    println!("{}", service::play(kind, port).1);
    loop {
        std::thread::park();
    }
}
