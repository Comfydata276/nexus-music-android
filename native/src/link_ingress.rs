//! Keep the checked C12 frame's raw payload until C15 has marked it. JSON object
//! conversion on the way to Kotlin would lose the byte identity of a numbered ask.

use std::collections::{BTreeMap, VecDeque};

use nexus_core::{
    link::{bind::MarkedPeer, device::LivePeer, message::LiveState},
    nexus::{
        client::LineId,
        line::{Nonce, PeerKind, PlaceList, Ready, Reply, ServerFrame},
    },
};
use serde::Deserialize;
use serde_json::value::RawValue;

pub(crate) enum Ingress {
    Ready { line: LineId, ready: Ready },
    Places { line: LineId, places: PlaceList },
    Dispatch { marked: MarkedPeer, preview: Option<(LivePeer, LiveState)>, paused_answer: Option<(LivePeer, Nonce)> },
    Delivery { line: LineId, reply: Reply },
    Cancel { line: LineId },
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum WireEffect<'a> {
    Ready { line: LineId, #[serde(borrow)] ready: &'a RawValue },
    Places { line: LineId, #[serde(borrow)] places: &'a RawValue },
    Dispatch { line: LineId, #[serde(borrow)] peer: &'a RawValue },
    Delivery { line: LineId, #[serde(borrow)] reply: &'a RawValue },
    Cancel { line: LineId },
}

#[derive(Deserialize)]
struct Output<'a> {
    #[serde(borrow)]
    line: Option<LineOutput<'a>>,
}

#[derive(Deserialize)]
struct LineOutput<'a> {
    #[serde(borrow)]
    effects: Vec<BTreeMap<&'a str, &'a RawValue>>,
}

impl WireEffect<'_> {
    fn marked(self) -> Result<Ingress, ()> {
        use ServerFrame as Frame;

        fn frame(kind: &str, body: &RawValue) -> Result<Frame, ()> {
            Frame::read(format!(r#"{{"{kind}":{}}}"#, body.get()).as_bytes()).map_err(|_| ())
        }

        let effect = match self {
            Self::Ready { line, ready } => match frame("ready", ready)? {
                Frame::Ready(ready) => Ingress::Ready { line, ready },
                _ => return Err(()),
            },
            Self::Places { line, places } => {
                let wrapped = RawValue::from_string(format!(r#"{{"places":{}}}"#, places.get())).map_err(|_| ())?;
                match frame("places", &wrapped)? {
                    Frame::Places(places) => Ingress::Places { line, places: places.places },
                    _ => return Err(()),
                }
            }
            Self::Dispatch { line, peer } => match frame("peer", peer)? {
                Frame::Peer(peer) => {
                    // A push may name the new track before the correlated Full reply.
                    let preview = (peer.kind == PeerKind::State && peer.number.is_none())
                        .then(|| LiveState::read(&peer.payload))
                        .flatten()
                        .filter(|state| state.queue.is_none())
                        .map(|state| (LivePeer { line, place: peer.from, device: peer.device }, state));
                    let paused_answer = (peer.kind == PeerKind::Answer)
                        .then(|| LiveState::read(&peer.payload)).flatten()
                        .filter(|state| state.speaks == nexus_core::link::message::SPEAKS && !state.playing && !state.busy)
                        .map(|_| (LivePeer { line, place: peer.from, device: peer.device }, peer.nonce));
                    Ingress::Dispatch { marked: MarkedPeer::at_ingress(line, peer), preview, paused_answer }
                },
                _ => return Err(()),
            },
            Self::Delivery { line, reply } => match frame("reply", reply)? {
                Frame::Reply(reply) => Ingress::Delivery { line, reply },
                _ => return Err(()),
            },
            Self::Cancel { line } => Ingress::Cancel { line },
        };
        Ok(effect)
    }
}

/// The account worker deposits whole C12 turns. The player worker takes them in
/// order. Overflow retires the link instead of silently missing a player's turn.
#[derive(Default)]
pub(crate) struct Inbox {
    marked: VecDeque<Ingress>,
    fault: bool,
}

impl Inbox {
    const CAPACITY: usize = 16;
    const READ_WATERMARK: usize = 12;

    pub(crate) fn pause_reader(&self) -> bool {
        self.marked.len() >= Self::READ_WATERMARK
    }

    /// True if the player worker needs waking. Call before publishing the C12
    /// turn to any other worker, while the C12 client still owns that turn.
    pub(crate) fn mark(&mut self, output: &[u8]) -> bool {
        let result = self.mark_checked(output);
        if result.is_err() {
            self.marked.clear();
            self.fault = true;
        }
        result.unwrap_or(true)
    }

    fn mark_checked(&mut self, output: &[u8]) -> Result<bool, ()> {
        let Output { line: Some(line) } = serde_json::from_slice(output).map_err(|_| ())? else {
            return Ok(false);
        };
        let mut changed = false;
        for effect in line.effects {
            let Some((kind, body)) = effect.into_iter().next() else { return Err(()); };
            if !matches!(kind, "ready" | "places" | "dispatch" | "delivery" | "cancel") {
                continue;
            }
            let effect = format!(r#"{{"{kind}":{}}}"#, body.get());
            let marked = serde_json::from_str::<WireEffect>(&effect).map_err(|_| ())?.marked()?;
            if matches!((&marked, self.marked.back()),
                (Ingress::Places { line: next, .. }, Some(Ingress::Places { line: previous, .. })) if next == previous)
            {
                self.marked.pop_back();
            }
            if self.marked.len() == Self::CAPACITY {
                return Err(());
            }
            self.marked.push_back(marked);
            changed = true;
        }
        Ok(changed)
    }

    pub(crate) fn take(&mut self) -> Result<VecDeque<Ingress>, ()> {
        let marked = std::mem::take(&mut self.marked);
        if std::mem::take(&mut self.fault) {
            Err(())
        } else {
            Ok(marked)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const CANCEL: &str = r#"{"cancel":{"line":{"account_generation":1,"line_generation":2}}}"#;
    const DELIVERY: &str = r#"{"delivery":{"line":{"account_generation":1,"line_generation":2},"reply":{"to":"01010101010101010101010101010101","nonce":"02020202020202020202020202020202","delivery":"not_delivered"}}}"#;

    #[test]
    fn checked_effects_kept_in_their_account_turn_order() {
        let mut inbox = Inbox::default();
        let output = format!(r#"{{"line":{{"effects":[{DELIVERY},{{"show":{{"status":"away"}}}},{CANCEL}],"next_ms":null}}}}"#);
        assert!(inbox.mark(output.as_bytes()));
        let mut taken = inbox.take().unwrap();
        assert!(matches!(taken.pop_front(), Some(Ingress::Delivery { .. })));
        assert!(matches!(taken.pop_front(), Some(Ingress::Cancel { .. })));
        assert!(taken.is_empty());
        assert!(inbox.take().unwrap().is_empty());
    }

    #[test]
    fn a_stalled_player_cannot_accumulate_unbounded_ingress() {
        let mut inbox = Inbox::default();
        let output = format!(r#"{{"line":{{"effects":[{CANCEL}]}}}}"#);
        for _ in 0..=Inbox::CAPACITY {
            assert!(inbox.mark(output.as_bytes()));
        }
        assert!(inbox.take().is_err());
        assert!(inbox.take().unwrap().is_empty());
    }

    #[test]
    fn pause_the_socket_reader_before_the_reliable_slots_are_full() {
        let mut inbox = Inbox::default();
        let one = format!(r#"{{"line":{{"effects":[{DELIVERY}]}}}}"#);
        for _ in 0..Inbox::READ_WATERMARK - 1 {
            assert!(inbox.mark(one.as_bytes()));
            assert!(!inbox.pause_reader());
        }
        inbox.mark(one.as_bytes());
        assert!(inbox.pause_reader());
        assert_eq!(inbox.take().unwrap().len(), Inbox::READ_WATERMARK);
        assert!(!inbox.pause_reader());
    }
}
