//! The tests' GitHub on the port given, for the app's own tests.

#[allow(dead_code)]
#[path = "../tests/common/github.rs"]
mod github;

fn main() {
    let port = std::env::args().nth(1).and_then(|p| p.parse().ok()).expect("a port");
    println!("{}", github::play(port).1);
    loop {
        std::thread::park();
    }
}
