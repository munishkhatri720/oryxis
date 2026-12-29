//! Server-side dispatcher for relay-inbound sync sessions. The relay
//! transport has no TLS channel binding, so this module also implements
//! the v5 Ed25519 handshake (`RelayHello` / `RelayHelloAck` /
//! `RelayAuth`) before falling through to the regular sync session
//! handler in `mod.rs::handle_sync_session`.

use std::collections::HashMap;
use std::sync::{Arc, Mutex, MutexGuard};

use tokio::sync::mpsc::{unbounded_channel, UnboundedSender, WeakUnboundedSender};
use uuid::Uuid;

use crate::error::SyncError;
use crate::{crypto, pake};
use crate::protocol::{SyncMessage, PROTOCOL_VERSION};
use crate::relay_seal::{End, RelaySeal};
use crate::transport;

use super::session::{handle_sync_session, relay_secret, Route};
use super::{pairing, SyncEvent};

/// How long a peer that greeted has to prove who it is.
const RELAY_AUTH_WAIT: std::time::Duration = std::time::Duration::from_secs(15);

/// The sessions this device opened over the relay, by peer, so that the
/// inbox listener hands them their answers.
///
/// A device has ONE inbox and the relay gives each frame to one reader.
/// While the listener runs it is that reader; a session polling the inbox
/// beside it would lose about half of its answers to it.
#[derive(Clone, Default)]
pub(super) struct RelayRoutes(Arc<Mutex<Routes>>);

#[derive(Default)]
struct Routes {
    listening: bool,
    opened: HashMap<Uuid, (Purpose, UnboundedSender<SyncMessage>)>,
    /// The sync session each peer opened with this device last, `None`
    /// until it is set up.
    served: HashMap<Uuid, Option<WeakUnboundedSender<SyncMessage>>>,
}

impl Routes {
    /// Whether a sync session `peer` opened is still running.
    fn serving(&self, peer: &Uuid) -> bool {
        match self.served.get(peer) {
            None => false,
            Some(None) => true,
            Some(Some(session)) => session.upgrade().is_some_and(|session| !session.is_closed()),
        }
    }
}

/// What a session is opened for, which tells its answers from the last
/// frames of an earlier session, still under way when it starts: a pairing
/// ends with one that would otherwise fail the first sync.
#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Purpose {
    Pair,
    Sync,
}

impl Purpose {
    fn answered_by(self, msg: &SyncMessage) -> bool {
        let of_sync = matches!(msg, SyncMessage::RelayHelloAck { .. } | SyncMessage::Sealed { .. });
        of_sync == (self == Self::Sync)
    }
}

/// Whether `msg` is the first of a session.
pub(super) fn opens_session(msg: &SyncMessage) -> bool {
    matches!(
        msg,
        SyncMessage::RelayHello { .. } | SyncMessage::PairingHello { .. } | SyncMessage::PairingRequest { .. }
    )
}

/// What the listener does with a frame.
pub(super) enum Routed {
    /// It went to the session it answers, or needs no answer.
    Taken,
    /// It belongs to a session the sender opened.
    Theirs(SyncMessage),
}

impl RelayRoutes {
    fn lock(&self) -> MutexGuard<'_, Routes> {
        self.0.lock().unwrap_or_else(|p| p.into_inner())
    }

    /// The inbox has a reader from now on, until the guard drops.
    pub(super) fn listen(&self) -> Listening {
        self.lock().listening = true;
        Listening(self.clone())
    }

    /// Hand `msg` from `from` to the session opened with it, if any.
    pub(super) fn route(&self, my_id: &Uuid, from: &Uuid, msg: SyncMessage) -> Routed {
        let mut routes = self.lock();
        let hello = matches!(msg, SyncMessage::RelayHello { .. });
        let routed = Self::route_answer(&mut routes, my_id, from, msg);
        if hello && matches!(routed, Routed::Theirs(_)) {
            routes.served.insert(*from, None);
        }
        routed
    }

    /// The session set up for the sync `from` opened.
    pub(super) fn serve(&self, from: Uuid, session: &UnboundedSender<SyncMessage>) {
        if let Some(served) = self.lock().served.get_mut(&from) {
            *served = Some(session.downgrade());
        }
    }

    fn route_answer(routes: &mut Routes, my_id: &Uuid, from: &Uuid, msg: SyncMessage) -> Routed {
        let Some((purpose, answers)) = routes.opened.get(from) else { return Routed::Theirs(msg) };
        match msg {
            // Both opened a session at once, and frames of two sessions
            // between the same two devices cannot be told apart. Both sides
            // keep the one of the lower id; it syncs both ways anyway.
            SyncMessage::RelayHello { .. } if my_id < from => Routed::Taken,
            msg if opens_session(&msg) => {
                routes.opened.remove(from);
                Routed::Theirs(msg)
            }
            other if !purpose.answered_by(&other) => Routed::Theirs(other),
            answer => match answers.send(answer) {
                Ok(()) => Routed::Taken,
                Err(e) => {
                    routes.opened.remove(from);
                    Routed::Theirs(e.0)
                }
            },
        }
    }

    /// The transport of a session this device opens with `peer_id`. The
    /// guard is kept for as long as the session. Waits for a sync the peer
    /// opened to end, for the same reason that two do not start at once.
    pub(super) async fn open(
        &self,
        client: crate::relay::RelayClient,
        peer_id: Uuid,
        my_id: Uuid,
        purpose: Purpose,
    ) -> (transport::SessionTransport, Option<Opened>) {
        loop {
            {
                let mut routes = self.lock();
                if !routes.listening {
                    return (transport::SessionTransport::RelayClient { client, peer_id, my_id, seal: None }, None);
                }
                if !routes.serving(&peer_id) {
                    let (tx, inbox) = unbounded_channel();
                    let opened = Opened { routes: self.clone(), peer_id, tx: tx.downgrade() };
                    routes.opened.insert(peer_id, (purpose, tx));
                    return (transport::SessionTransport::RelayServer { client, peer_id, inbox, seal: None }, Some(opened));
                }
            }
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
        }
    }
}

/// See [`RelayRoutes::listen`].
pub(super) struct Listening(RelayRoutes);

impl Drop for Listening {
    fn drop(&mut self) {
        let mut routes = self.0.lock();
        routes.listening = false;
        routes.served.clear();
        // Nobody answers them any more: end them now.
        routes.opened.clear();
    }
}

/// See [`RelayRoutes::open`].
pub(super) struct Opened {
    routes: RelayRoutes,
    peer_id: Uuid,
    /// Weak, so that taking the route away ends the session at once.
    tx: WeakUnboundedSender<SyncMessage>,
}

impl Drop for Opened {
    fn drop(&mut self) {
        let mut routes = self.routes.lock();
        // A later session with the same peer keeps its place.
        let Some(own) = self.tx.upgrade() else { return };
        if routes.opened.get(&self.peer_id).is_some_and(|(_, tx)| tx.same_channel(&own)) {
            routes.opened.remove(&self.peer_id);
        }
    }
}

/// Server-side dispatcher for a relay-inbound session. The listener
/// in `start()` has already routed the very first frame from this
/// sender into our mpsc; we peek that frame to decide whether the
/// other side is opening a pairing or a sync session, then call the
/// matching handler with a `RelayServer` transport that consumes the
/// rest of the frames from the same mpsc.
pub(super) async fn run_relay_inbound_session(
    client: crate::relay::RelayClient,
    sender_id: Uuid,
    rx: tokio::sync::mpsc::UnboundedReceiver<SyncMessage>,
    route: Route,
) {
    let mut transport = transport::SessionTransport::RelayServer {
        client,
        peer_id: sender_id,
        inbox: rx,
        seal: None,
    };
    let first = match transport.recv().await {
        Ok(m) => m,
        Err(e) => {
            tracing::warn!("relay session from {sender_id}: {e}");
            return;
        }
    };
    let Route { vault, identity, event_tx, .. } = &route;
    match first {
        SyncMessage::PairingHello { protocol_version, pake, .. } => {
            let binding = pake::relay_channel(&sender_id, &route.identity.device_id);
            if let Err(e) = pairing::handle_pairing_hello(
                &mut transport,
                &route,
                protocol_version,
                &pake,
                &pairing::source_key_for_relay(&sender_id),
                pairing::PairingChannel { binding, addr: None },
            )
            .await
            {
                tracing::warn!("relay pairing with {sender_id}: {e}");
            }
        }
        SyncMessage::PairingRequest { pairing_code, .. } => {
            let _ = pairing::refuse_old_pairing(&mut transport, &route, &pairing_code).await;
        }
        SyncMessage::RelayHello {
            device_id,
            protocol_version,
            client_nonce,
        } => {
            // Authenticated relay session. Pre-v5 the sender_id check
            // above was the only gate, so an attacker who knew a
            // paired device's UUID could push forged tombstones
            // (empty payload skips AEAD). v5 makes the client prove
            // it holds the paired Ed25519 private key over a fresh
            // nonce pair before any sync frames are processed.
            if device_id != sender_id {
                tracing::warn!(
                    "relay session: RelayHello device_id {device_id} != relay sender_id {sender_id}"
                );
                return;
            }
            if protocol_version != PROTOCOL_VERSION {
                let _ = event_tx.send(SyncEvent::VersionMismatch {
                    peer_id: sender_id,
                    peer_version: protocol_version,
                    local_version: PROTOCOL_VERSION,
                });
                return;
            }
            let peer_pubkey = {
                let Ok(v) = vault.lock() else { return };
                let Ok(peers) = v.list_sync_peers() else { return };
                peers
                    .into_iter()
                    .find(|p| p.peer_id == sender_id && p.is_active)
                    .map(|p| p.public_key)
            };
            let Some(peer_pubkey) = peer_pubkey else {
                tracing::warn!(
                    "relay session: rejecting unknown sender {sender_id}"
                );
                return;
            };
            let server_nonce = crypto::random_relay_nonce();
            let transcript = crypto::relay_handshake_transcript(
                &sender_id,
                &identity.device_id,
                &client_nonce,
                &server_nonce,
            );
            let server_sig =
                crypto::sign_relay_handshake(&identity.signing_key, &transcript);
            let ack = SyncMessage::RelayHelloAck {
                device_id: identity.device_id,
                protocol_version: PROTOCOL_VERSION,
                server_nonce,
                server_signature: server_sig.to_vec(),
            };
            if let Err(e) = transport.send(&ack).await {
                tracing::warn!(
                    "relay session: send RelayHelloAck to {sender_id} failed: {e}"
                );
                return;
            }
            // A greeting can have waited at the relay since its sender gave
            // up. Nothing answers then, and this device's own sync with the
            // peer waits for this one to end.
            let auth = tokio::time::timeout(RELAY_AUTH_WAIT, transport.recv());
            let auth_msg = match auth.await.unwrap_or(Err(SyncError::Timeout)) {
                Ok(m) => m,
                Err(e) => {
                    tracing::warn!(
                        "relay session: recv RelayAuth from {sender_id} failed: {e}"
                    );
                    return;
                }
            };
            let SyncMessage::RelayAuth { client_signature } = auth_msg else {
                tracing::warn!(
                    "relay session: expected RelayAuth from {sender_id}, got {auth_msg:?}"
                );
                return;
            };
            if let Err(e) = crypto::verify_relay_handshake(
                &peer_pubkey,
                &transcript,
                &client_signature,
            ) {
                tracing::warn!(
                    "relay session: RelayAuth signature from {sender_id} did not verify: {e}"
                );
                return;
            }
            let _ = event_tx.send(SyncEvent::SyncStarted { peer_id: sender_id });
            match relay_secret(vault, &sender_id) {
                Ok(secret) => transport.seal_frames(RelaySeal::new(&secret, &transcript, End::Server)),
                Err(e) => {
                    let _ = event_tx.send(SyncEvent::SyncFailed { peer_id: sender_id, error: e.to_string() });
                    return;
                }
            }
            match handle_sync_session(&mut transport, vault, &sender_id, None).await {
                Ok((pushed, pulled)) => {
                    let _ = event_tx.send(SyncEvent::SyncCompleted {
                        peer_id: sender_id,
                        pushed,
                        pulled,
                    });
                }
                Err(e) => {
                    let _ = event_tx.send(SyncEvent::SyncFailed {
                        peer_id: sender_id,
                        error: e.to_string(),
                    });
                }
            }
        }
        other => {
            // Pre-v5 the bare ManifestRequest / DeltaRequest / Ping
            // were accepted here on the basis of the relay sender_id
            // alone. They are now rejected so a stranger that knows
            // a paired device's UUID cannot skip the RelayHello
            // round and slip frames straight into the sync session.
            tracing::warn!(
                "relay session from {sender_id}: unexpected opener {other:?} (RelayHello required)"
            );
        }
    }
}
