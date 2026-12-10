//! Keep the checked C12 frame's raw payload until C15 has marked it. JSON object
//! conversion on the way to Kotlin would lose the byte identity of a numbered ask.

use std::collections::{BTreeMap, VecDeque};

use nexus_core::{
    link::{bind::MarkedPeer, device::{AskId, LivePeer}, host::Heard, message::{Against, LikeHint, LiveAsk, LiveState, PlaylistHint}},
    nexus::{
        client::{HostLineEffect, LineId, LineJudging},
        line::{Nonce, Payload, PeerKind, PlaceId, PlaceList, Ready, Reply, ServerFrame},
    },
};
use serde::Deserialize;
use serde_json::value::RawValue;

/// P79b: a player's "done" for a command, and the version its state says the command left it at:
/// how the bridge knows a version was made by a seek of this phone's (by that seek's own nonce).
#[derive(Clone, Copy, Debug)]
pub(crate) struct Done {
    pub peer: LivePeer,
    pub nonce: Nonce,
    pub made: Against,
}

impl Done {
    /// An answer `{"done": true, "state": {...}}` whose state core can read.
    fn read(peer: LivePeer, nonce: Nonce, payload: &Payload) -> Option<Self> {
        let answer: serde_json::Value = serde_json::from_slice(payload.bytes()).ok()?;
        if answer.get("done") != Some(&serde_json::Value::Bool(true)) {
            return None;
        }
        let state = Payload::read(&serde_json::to_vec(answer.get("state")?).ok()?).ok()?;
        Some(Done { peer, nonce, made: LiveState::read(&state)?.against })
    }
}

/// Volume from a real Full, before core applies its UI projections.
pub(crate) struct FullVolume {
    pub id: AskId,
    pub against: Against,
    pub level: Option<f64>,
}

pub(crate) enum Ingress {
    Ready { line: LineId, ready: Ready },
    Places { line: LineId, places: PlaceList },
    Dispatch { line: LineId, marked: MarkedPeer, preview: Option<(LivePeer, LiveState)>, look: bool, volume: Option<FullVolume>,
        done: Option<Done>, ask: Option<(PlaceId, Nonce, &'static str)> },
    Delivery { line: LineId, reply: Reply },
    Cancel { line: LineId },
    /// The phone's socket closed before the account worker could mark its Cancel.
    SocketLost { line: LineId, at_ms: u64 },
    /// One-host mode only: what the line hands up for the rule (C21's `HostLineEffect`).
    Host(Heard),
}

impl Ingress {
    /// The line this came over (none for the host rule's own word).
    pub(crate) fn line(&self) -> Option<LineId> {
        match self {
            Self::Ready { line, .. } | Self::Places { line, .. } | Self::Dispatch { line, .. }
            | Self::Delivery { line, .. } | Self::Cancel { line } | Self::SocketLost { line, .. } => Some(*line),
            Self::Host(_) => None,
        }
    }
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

/// C21's host effect as core writes it, read back strictly: every field, nothing else.
#[derive(Deserialize)]
#[serde(rename_all = "snake_case", deny_unknown_fields)]
enum HostWire<'a> {
    Judging { line: LineId, status: JudgingWire },
    Word { line: LineId, #[serde(borrow)] word: &'a RawValue },
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum JudgingWire {
    Waiting,
    Judging,
    Unsupported,
}

impl HostWire<'_> {
    /// None for what the rule does not hear (Waiting comes with Ready; Judging with the word).
    fn heard(self) -> Result<Option<Heard>, ()> {
        let effect = match self {
            Self::Judging { line, status } => HostLineEffect::Judging { line, status: match status {
                JudgingWire::Waiting => LineJudging::Waiting,
                JudgingWire::Judging => LineJudging::Judging,
                JudgingWire::Unsupported => LineJudging::Unsupported,
            } },
            Self::Word { line, word } => match ServerFrame::read(format!(r#"{{"host":{}}}"#, word.get()).as_bytes()) {
                Ok(ServerFrame::Host(word)) => HostLineEffect::Word { line, word },
                _ => return Err(()),
            },
        };
        Ok(Heard::from_line(effect))
    }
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
    fn marked(self, one_host: bool, like: &mut Option<(LineId, LivePeer, LikeHint)>, playlist: &mut Option<(LineId, LivePeer, PlaylistHint)>) -> Result<Option<Ingress>, ()> {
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
                    if peer.kind == PeerKind::State && peer.number.is_none() {
                        let from = LivePeer { line, place: peer.from, device: peer.device };
                        if let Some(hint) = LikeHint::read(&peer.payload) { *like = Some((line, from, hint)); return Ok(None); }
                        if let Some(hint) = PlaylistHint::read(&peer.payload) { *playlist = Some((line, from, hint)); return Ok(None); }
                    }
                    // A push may name the new track before the correlated Full reply.
                    let preview = (peer.kind == PeerKind::State && peer.number.is_none())
                        .then(|| LiveState::read(&peer.payload))
                        .flatten()
                        .filter(|state| state.queue.is_none())
                        .map(|state| (LivePeer { line, place: peer.from, device: peer.device }, state));
                    let look = !one_host && peer.kind == PeerKind::Ask &&
                        matches!(LiveAsk::read(&peer.payload), Some((LiveAsk::Look(_), _)));
                    let ask = (peer.kind == PeerKind::Ask).then(|| (peer.from, peer.nonce, classify_ask(&peer.payload)));
                    let volume = peer.number.filter(|_| peer.kind == PeerKind::Answer).and_then(|number| {
                        let state = LiveState::read(&peer.payload)?;
                        let full = state.full?;
                        Some(FullVolume {
                            id: AskId { peer: LivePeer { line, place: peer.from, device: peer.device }, number, nonce: peer.nonce },
                            against: state.against,
                            level: state.can_set_volume.then_some(full.volume),
                        })
                    });
                    let done = (peer.kind == PeerKind::Answer && peer.number.is_some())
                        .then(|| Done::read(LivePeer { line, place: peer.from, device: peer.device }, peer.nonce, &peer.payload))
                        .flatten();
                    let marked = MarkedPeer::at_ingress(line, peer);
                    // Paint ahead only from a push core takes as an ordinary state: a sound
                    // notice, or one core cannot read, is never shown here before core decides.
                    let preview = preview.filter(|_| marked.carries_ordinary_state_notice());
                    Ingress::Dispatch { line, marked, preview, look, volume, done, ask }
                },
                _ => return Err(()),
            },
            Self::Delivery { line, reply } => match frame("reply", reply)? {
                Frame::Reply(reply) => Ingress::Delivery { line, reply },
                _ => return Err(()),
            },
            Self::Cancel { line } => Ingress::Cancel { line },
        };
        Ok(Some(effect))
    }
}

#[derive(Deserialize)]
struct AskVerb<'a> { t: Option<&'a str>, #[serde(rename = "do")] verb: Option<&'a str> }

fn classify_ask(payload: &Payload) -> &'static str {
    match serde_json::from_slice::<AskVerb<'_>>(payload.bytes()).ok().map(|v| (v.t, v.verb)) {
        Some((Some("look"), _)) => "look",
        Some((Some("do"), Some(v @ ("adopt" | "play_this" | "start")))) => match v { "adopt" => "adopt", "play_this" => "play_this", _ => "start" },
        Some((Some("do"), Some("volume" | "volume_step"))) => "volume",
        Some((Some("do"), Some("play" | "pause" | "next" | "previous" | "seek" | "moved"))) => "transport",
        Some((Some("do"), Some("jump" | "move" | "remove" | "clear" | "shuffle" | "repeat" | "add"))) => "queue",
        _ => "other",
    }
}

/// The account worker deposits whole C12 turns. The player worker takes them in
/// order. Overflow retires the link instead of silently missing a player's turn.
#[derive(Default)]
pub(crate) struct Inbox {
    marked: VecDeque<Ingress>,
    /// Like and playlist hints stripped before `marked` (P84/P85): never count toward pause/fault limits.
    like_hints: Vec<(LineId, LivePeer, LikeHint)>,
    playlist_hints: Vec<(LineId, LivePeer, PlaylistHint)>,
    fault: bool,
    /// One-host mode: the line's host effects are taken, strictly. In steer mode they are
    /// passed over as every other effect this inbox does not carry (core sends none there).
    one_host: bool,
}

impl Inbox {
    const CAPACITY: usize = 16;

    pub(crate) fn new(one_host: bool) -> Self {
        Self { one_host, ..Self::default() }
    }

    pub(crate) fn socket_lost(&mut self, line: LineId, at_ms: u64) -> bool {
        if !self.one_host {
            return false;
        }
        if self.marked.len() >= Self::CAPACITY {
            self.marked.clear();
            self.fault = true;
        } else {
            self.marked.push_back(Ingress::SocketLost { line, at_ms });
        }
        true
    }

    /// The effect names that wake the player worker.
    pub(crate) fn wakes(&self, kind: &str) -> bool {
        matches!(kind, "ready" | "places" | "dispatch" | "delivery" | "cancel") || self.one_host && kind == "host"
    }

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
            self.like_hints.clear();
            self.playlist_hints.clear();
            self.fault = true;
        }
        result.unwrap_or(true)
    }

    fn note_like_hint(&mut self, line: LineId, peer: LivePeer, hint: LikeHint) {
        if let Some((_, _, existing)) = self.like_hints.iter_mut().find(|(l, p, _)| *l == line && *p == peer) {
            *existing = std::mem::replace(existing, LikeHint::All).merge(hint);
        } else if self.like_hints.len() < Self::CAPACITY {
            self.like_hints.push((line, peer, hint));
        }
    }

    fn note_playlist_hint(&mut self, line: LineId, peer: LivePeer, hint: PlaylistHint) {
        if let Some((_, _, existing)) = self.playlist_hints.iter_mut().find(|(l, p, _)| *l == line && *p == peer) {
            *existing = std::mem::replace(existing, PlaylistHint::All).merge(hint);
        } else if self.playlist_hints.len() < Self::CAPACITY { self.playlist_hints.push((line, peer, hint)); }
    }

    fn mark_checked(&mut self, output: &[u8]) -> Result<bool, ()> {
        let Output { line: Some(line) } = serde_json::from_slice(output).map_err(|_| ())? else {
            return Ok(false);
        };
        let mut changed = false;
        for effect in line.effects {
            let Some((kind, body)) = effect.into_iter().next() else { return Err(()); };
            if !self.wakes(kind) {
                continue;
            }
            let marked = if kind == "host" {
                match serde_json::from_str::<HostWire>(body.get()).map_err(|_| ())?.heard()? {
                    Some(heard) => Ingress::Host(heard),
                    None => continue,
                }
            } else {
                let effect = format!(r#"{{"{kind}":{}}}"#, body.get());
                let (mut like, mut playlist) = (None, None);
                match serde_json::from_str::<WireEffect>(&effect).map_err(|_| ())?.marked(self.one_host, &mut like, &mut playlist)? {
                    Some(ingress) => ingress,
                    None => {
                        if let Some((l, p, h)) = like { self.note_like_hint(l, p, h); }
                        if let Some((l, p, h)) = playlist { self.note_playlist_hint(l, p, h); }
                        changed = true;
                        continue;
                    }
                }
            };
            if matches!(marked, Ingress::Ready { .. } | Ingress::Cancel { .. }) {
                self.like_hints.clear();
                self.playlist_hints.clear();
            }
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

    pub(crate) fn take_like_hints(&mut self) -> Vec<(LineId, LivePeer, LikeHint)> {
        std::mem::take(&mut self.like_hints)
    }

    pub(crate) fn take_playlist_hints(&mut self) -> Vec<(LineId, LivePeer, PlaylistHint)> { std::mem::take(&mut self.playlist_hints) }

    /// Tests: a line effect put straight in, as a C12 turn would have marked it.
    #[cfg(test)]
    pub(crate) fn push(&mut self, ingress: Ingress) {
        self.marked.push_back(ingress);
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
pub(crate) fn test_dispatch_output(line: LineId, frame: &nexus_core::nexus::line::FromPeer) -> Vec<u8> {
    serde_json::to_vec(&serde_json::json!({"line": {"effects": [{"dispatch": {"line": line, "peer": frame}}]}})).unwrap()
}

#[cfg(test)]
mod tests {
    use super::*;
    use nexus_core::link::host::Heard;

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

    const WORD: &str = r#"{"host":{"word":{"line":{"account_generation":1,"line_generation":2},"word":{"n":3,"device":7,"act":9,"away":false,"car":false,"seen":1}}}}"#;

    #[test]
    fn one_host_reads_the_lines_host_effects_strictly() {
        let mut inbox = Inbox::new(true);
        let unsupported = r#"{"host":{"judging":{"line":{"account_generation":1,"line_generation":2},"status":"unsupported"}}}"#;
        let judging = r#"{"host":{"judging":{"line":{"account_generation":1,"line_generation":2},"status":"judging"}}}"#;
        let output = format!(r#"{{"line":{{"effects":[{judging},{WORD},{unsupported}]}}}}"#);
        assert!(inbox.mark(output.as_bytes()));
        let mut taken = inbox.take().unwrap();
        assert!(matches!(taken.pop_front(), Some(Ingress::Host(Heard::Word { word, .. })) if word.n == 3 && word.seen == 1));
        assert!(matches!(taken.pop_front(), Some(Ingress::Host(Heard::NotJudging(_)))));
        assert!(taken.is_empty());

        for bad in [
            WORD.replace(r#""seen":1"#, r#""seen":1,"extra":0"#),
            WORD.replace(r#""act":9"#, r#""act":0"#),
            WORD.replace(r#""device":7,"#, ""),
            WORD.replace(r#""word":{"line""#, r#""word":{"more":1,"line""#),
            r#"{"host":{"judging":{"line":{"account_generation":1,"line_generation":2},"status":"maybe"}}}"#.into(),
        ] {
            let mut inbox = Inbox::new(true);
            inbox.mark(format!(r#"{{"line":{{"effects":[{bad}]}}}}"#).as_bytes());
            assert!(inbox.take().is_err(), "{bad}");
        }
    }

    #[test]
    fn steer_mode_passes_host_effects_over_as_before() {
        let mut inbox = Inbox::new(false);
        assert!(!inbox.wakes("host"));
        assert!(!inbox.mark(format!(r#"{{"line":{{"effects":[{WORD}]}}}}"#).as_bytes()));
        assert!(inbox.take().unwrap().is_empty());
    }

    #[test]
    fn one_host_inbox_never_marks_a_dispatch_as_a_late_look() {
        use nexus_core::link::message::Want;
        use nexus_core::nexus::{
            account::{DeviceId, RequestId},
            line::{FromPeer, Nonce, PlaceId},
        };

        let line = LineId { account_generation: 1, line_generation: 2 };
        for want in [Want::Brief, Want::Full, Want::Queue] {
            let frame = FromPeer {
                from: PlaceId::from_bytes([1; 16]),
                device: DeviceId::new(1).unwrap(),
                nonce: Nonce::from_bytes([2; 16]),
                kind: PeerKind::Ask,
                number: RequestId::new(1),
                payload: LiveAsk::Look(want).payload().unwrap(),
            };
            let output = test_dispatch_output(line, &frame);
            for one_host in [true, false] {
                let mut inbox = Inbox::new(one_host);
                assert!(inbox.mark(&output));
                assert!(matches!(inbox.take().unwrap().pop_front(),
                    Some(Ingress::Dispatch { look, .. }) if look != one_host));
            }
        }
    }

    #[test]
    fn p84_twenty_like_hints_beside_playback_news_never_pause_or_fault_ingress() {
        use nexus_core::nexus::{account::DeviceId, line::{FromPeer, Nonce, PlaceId}};

        let line = LineId { account_generation: 1, line_generation: 2 };
        let peer_id = PlaceId::from_bytes([7; 16]);
        let device = DeviceId::new(4).unwrap();
        let mut effects = Vec::new();
        for i in 0..20u8 {
            let hint = FromPeer {
                from: peer_id, device, nonce: Nonce::from_bytes([i; 16]),
                kind: PeerKind::State, number: None,
                payload: LikeHint::Songs(vec![format!("song-{i}")]).payload().unwrap(),
            };
            effects.push(serde_json::json!({"dispatch": {"line": line, "peer": hint}}));
        }
        let playback = FromPeer {
            from: peer_id, device, nonce: Nonce::from_bytes([99; 16]),
            kind: PeerKind::State, number: None,
            payload: Payload::read(br#"{"speaks":2,"at":[1,0],"queue_number":1,"can_set_volume":true,"busy":false,"playing":true,"title":"Harbour","artist":"Artist","steering":""}"#).unwrap(),
        };
        effects.push(serde_json::json!({"dispatch": {"line": line, "peer": playback}}));
        let output = serde_json::to_vec(&serde_json::json!({"line": {"effects": effects}})).unwrap();

        let mut inbox = Inbox::new(true);
        assert!(inbox.mark(&output));
        assert!(!inbox.pause_reader(), "20 like hints must never pause the reader");
        let marked = inbox.take().expect("20 like hints must never fault the inbox");
        assert_eq!(marked.len(), 1, "only the 1 playback notice entered marked");
        assert!(matches!(marked[0], Ingress::Dispatch { preview: Some((_, ref s)), .. } if s.title == "Harbour"));
        let hints = inbox.take_like_hints();
        assert_eq!(hints.len(), 1, "20 hints from same peer coalesced into 1");
        assert_eq!(hints[0].2, LikeHint::All);
    }

    #[test]
    fn p85_twenty_playlist_hints_beside_playback_news_never_pause_or_fault_ingress() {
        use nexus_core::nexus::{account::DeviceId, line::{FromPeer, Nonce, PlaceId}};

        let line = LineId { account_generation: 1, line_generation: 2 };
        let peer_id = PlaceId::from_bytes([8; 16]);
        let device = DeviceId::new(5).unwrap();
        let mut effects = Vec::new();
        for i in 0..20u8 {
            let hint = FromPeer {
                from: peer_id, device, nonce: Nonce::from_bytes([i; 16]),
                kind: PeerKind::State, number: None,
                payload: PlaylistHint::Ids(vec![format!("pl-{i}")]).payload().unwrap(),
            };
            effects.push(serde_json::json!({"dispatch": {"line": line, "peer": hint}}));
        }
        let playback = FromPeer {
            from: peer_id, device, nonce: Nonce::from_bytes([99; 16]),
            kind: PeerKind::State, number: None,
            payload: Payload::read(br#"{"speaks":2,"at":[1,0],"queue_number":1,"can_set_volume":true,"busy":false,"playing":true,"title":"Harbour","artist":"Artist","steering":""}"#).unwrap(),
        };
        effects.push(serde_json::json!({"dispatch": {"line": line, "peer": playback}}));
        let output = serde_json::to_vec(&serde_json::json!({"line": {"effects": effects}})).unwrap();

        let mut inbox = Inbox::new(true);
        assert!(inbox.mark(&output));
        assert!(!inbox.pause_reader(), "20 playlist hints must never pause the reader");
        let marked = inbox.take().expect("20 playlist hints must never fault the inbox");
        assert_eq!(marked.len(), 1, "only the 1 playback notice entered marked");
        let hints = inbox.take_playlist_hints();
        assert_eq!(hints.len(), 1, "20 playlist hints from same peer coalesced into 1");
        assert_eq!(hints[0].2, PlaylistHint::All);
    }
}
