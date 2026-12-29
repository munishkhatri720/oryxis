//! Agent forwarding on a device that has no agent of its own (a phone):
//! russh's agent, in this process, holding the one key it was given.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use russh::keys::agent::client::AgentClient;
use russh::keys::agent::server::{serve, Agent, MessageType};
use russh::keys::{Error, PrivateKey};

/// Between the channel and the agent; both sides wait when it is full.
const BUFFER: usize = 32 * 1024;

/// Takes the key it is given at the start. After that the other side, a
/// server, may list and sign, and change nothing.
#[derive(Clone, Default)]
struct Holder {
    filled: Arc<AtomicBool>,
}

impl Agent for Holder {
    async fn confirm_request(&self, message: MessageType) -> bool {
        match message {
            MessageType::RequestKeys | MessageType::Sign => true,
            MessageType::AddKeys => !self.filled.load(Ordering::Acquire),
            _ => false,
        }
    }
}

/// Answer the agent requests that arrive on `channel` until it closes.
pub(crate) async fn answer(
    channel: russh::Channel<russh::client::Msg>,
    key: &PrivateKey,
) -> Result<(), Error> {
    let mut agent = open(key).await?;
    tokio::io::copy_bidirectional(&mut channel.into_stream(), &mut agent).await?;
    Ok(())
}

async fn open(key: &PrivateKey) -> Result<tokio::io::DuplexStream, Error> {
    let (ours, inside) = tokio::io::duplex(BUFFER);
    let (theirs, outside) = tokio::io::duplex(BUFFER);
    let holder = Holder::default();
    let filled = Arc::clone(&holder.filled);
    // Two connections to one agent: they end with their streams.
    serve(futures::stream::iter([Ok(inside), Ok(outside)]), holder).await?;
    AgentClient::connect(ours).add_identity(key, &[]).await?;
    filled.store(true, Ordering::Release);
    Ok(theirs)
}

#[cfg(test)]
mod tests {
    use super::*;
    use russh::keys::ssh_key::Algorithm;

    #[tokio::test]
    async fn the_other_side_can_sign_and_change_nothing() {
        let key = PrivateKey::random(&mut rand010::rng(), Algorithm::Ed25519).unwrap();
        let mut remote = AgentClient::connect(open(&key).await.unwrap());
        let held = remote.request_identities().await.unwrap();
        assert_eq!(held.len(), 1);
        let public = key.public_key().clone();
        remote.sign_request(&held[0], None, b"data".to_vec()).await.unwrap();

        let other = PrivateKey::random(&mut rand010::rng(), Algorithm::Ed25519).unwrap();
        assert!(matches!(remote.add_identity(&other, &[]).await, Err(Error::AgentFailure)));
        let _ = remote.remove_identity(&public).await;
        let _ = remote.lock(b"secret").await;
        assert_eq!(remote.request_identities().await.unwrap().len(), 1);
    }
}
