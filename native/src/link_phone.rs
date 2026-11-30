//! The phone's C15 event turn. The account machine stays available to ingress
//! while the link worker is waiting for an ordinary player operation to return.

use std::{
    collections::{BTreeMap, HashSet, VecDeque, hash_map::DefaultHasher},
    hash::{Hash, Hasher},
};

use jni::{JNIEnv, JavaVM, objects::{GlobalRef, JByteArray, JClass, JObject, JValue}, sys::jbyteArray};
use nexus_core::{
    link::{
        LOOK_EVERY_MS, LOOK_IDLE_MS,
        command::Command,
        device::{AskId, Brief, Carried, LiveDevice, LiveEffect, LiveFacts, LivePeer, LivePlayer, LiveRow, LiveTurn, Ready},
        message::{Full, Handed, LiveAsk, LiveState, SPEAKS, Want},
        moving::{InstalledMark, MarkKey, MarkRequest, MarkResult},
        news::{News, gap_ms},
        rule::Waiting,
        view::{PhoneAction, PhoneInput, PhoneOrigin, PhoneRouting, Press, RemoteView},
        words::{self, Here},
    },
    nexus::{account::{DeviceId, DeviceKind}, client::LineId, line::{ClientFrame, Delivery, Nonce, PeerKind, PlaceId, PlaceList}},
    requests::{AlbumRef, Library, SongRef},
    ways::{Ways, What, Who},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{call_private, client::{link_authorized, link_phone, take_link_ingress}, link_ingress::Ingress};

const UNAVAILABLE: &str = "The phone's link turn could not be completed.";

#[derive(Default, Deserialize)]
#[serde(default)]
struct PlayerState {
    queue_number: u64,
    playing: bool,
    sounding_queue: Option<u64>,
    can_set_volume: bool,
    accepts_control: bool,
    full: Full,
    ahead: Vec<String>,
    movable: Vec<String>,
    queued: usize,
    revision: u64,
    choosing: Option<u64>,
}

#[derive(Deserialize)]
struct ApplyResult {
    changed: i32,
    player: PlayerState,
}

struct Player<'a> {
    state: PlayerState,
    apply: &'a dyn Fn(&Command, &Ready, Who, u64, bool) -> Option<ApplyResult>,
}

impl LivePlayer for Player<'_> {
    fn catch_up(&mut self) -> bool {
        // The main looper observes choices and reads the actual Exo window
        // before this turn. Every mutation returns the new facts synchronously.
        false
    }

    fn facts(&self) -> LiveFacts {
        let s = &self.state;
        LiveFacts {
            queue_number: s.queue_number,
            playing: s.playing,
            sounding_queue: s.sounding_queue,
            can_set_volume: s.can_set_volume,
            accepts_control: s.accepts_control,
        }
    }

    fn brief(&self) -> Brief {
        let now = self.state.full.now.as_ref();
        Brief {
            playing: self.state.playing,
            title: now.map_or_else(String::new, |entry| entry.title.clone()),
            artist: now.map_or_else(String::new, |entry| entry.artist.clone()),
        }
    }

    fn full(&self) -> Full {
        let f = &self.state.full;
        Full::fitted(f.position, f.now.clone(), f.queue.iter().cloned(), self.to_come(), &f.context, f.shuffle, f.repeat, f.volume)
    }

    fn handed(&self) -> Handed {
        let s = &self.state;
        Handed::fitted(&s.movable, s.queued, s.full.position, &s.full.context)
    }

    fn has_song(&self) -> bool { self.state.full.now.is_some() }
    fn entry_at(&self, at: usize) -> Option<String> { self.state.ahead.get(at).cloned() }
    fn ahead(&self) -> Vec<String> { self.state.ahead.clone() }
    fn to_come(&self) -> usize { self.state.ahead.len() }

    fn carry_out(&mut self, command: &Command, ready: &Ready, who: Who) -> Carried {
        let mut ways = Ways::default();
        ways.begin(who, true);
        let owed = ways.touch(who, command.touches());
        ways.end();
        let Some(applied) = (self.apply)(command, ready, who, self.state.revision, owed.claim) else {
            return Carried::Refused;
        };
        self.state = applied.player;
        match applied.changed {
            1 => Carried::Changed,
            2 => Carried::AlreadySo,
            _ => Carried::Refused,
        }
    }
}

struct Available(HashSet<String>);
impl Library for Available {
    fn albums(&self) -> Box<dyn Iterator<Item = AlbumRef<'_>> + '_> { Box::new(std::iter::empty()) }
    fn songs(&self) -> Box<dyn Iterator<Item = SongRef<'_>> + '_> { Box::new(std::iter::empty()) }
    fn artists(&self) -> Box<dyn Iterator<Item = &str> + '_> { Box::new(std::iter::empty()) }
    fn has_songs(&self, ids: &[String]) -> Vec<bool> {
        ids.iter().map(|id| self.0.contains(id)).collect()
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum Event {
    Ingress,
    Tick,
    Leave,
    QueueViewChanged,
    Choose { row: u64 },
    PauseRow { row: u64 },
    Press { view: Option<u64>, origin: PhoneOrigin, input: PhoneInput },
    Takeover { routing: u64, stale: bool, origin: usize, input: usize },
    Add { row: u64, songs: Vec<String>, next: bool },
    Play { row: u64, songs: Vec<String>, start: usize, context: String },
    PlayHere,
    ContinueHere { press: u64, line: LineId, place: String, device: u64 },
    CancelContinue { press: u64 },
    FinishWork { work: u64, found: Vec<String> },
    FinishPull { work: u64, found: Vec<String> },
    LookupBusy { work: u64, pull: bool },
    PrepareMark { mark: u64, previous: Option<String> },
    MarkFinished { mark: u64, written: bool },
}

#[derive(Deserialize)]
struct Input {
    machine: u64,
    now_ms: u64,
    event: Event,
    player: PlayerState,
    nonces: Vec<String>,
    #[serde(default)]
    choices: Vec<Choice>,
}

#[derive(Deserialize)]
struct Choice {
    who: Who,
    what: What,
}

#[derive(Serialize)]
struct Output {
    effects: Vec<Value>,
    snapshot: Value,
    next_ms: Option<u64>,
    ingress_fault: bool,
}

#[derive(Default)]
struct Slots<T> {
    next: u64,
    values: BTreeMap<u64, T>,
}

impl<T: PartialEq> Slots<T> {
    fn remember(&mut self, value: T) -> u64 {
        if let Some((&handle, _)) = self.values.iter().find(|(_, previous)| **previous == value) {
            return handle;
        }
        self.next += 1;
        self.values.insert(self.next, value);
        if self.values.len() > 32 {
            self.values.pop_first();
        }
        self.next
    }

    fn get(&self, handle: u64) -> Option<&T> { self.values.get(&handle) }
    fn remove(&mut self, handle: u64) -> Option<T> { self.values.remove(&handle) }
}

// Keep the ordinal order in step with LinkRouting in the phone adapter.
const ORIGINS: [PhoneOrigin; 10] = [
    PhoneOrigin::App, PhoneOrigin::Notification, PhoneOrigin::System, PhoneOrigin::Headset,
    PhoneOrigin::AuthorizedController, PhoneOrigin::ColdReceiver, PhoneOrigin::OwnDevice,
    PhoneOrigin::HostedJamGuest, PhoneOrigin::Untrusted, PhoneOrigin::LocalMayPlay,
];
const INPUTS: [PhoneInput; 15] = [
    PhoneInput::Control(Press::Play(true)), PhoneInput::Control(Press::Play(false)),
    PhoneInput::Control(Press::Toggle), PhoneInput::Control(Press::Next), PhoneInput::Control(Press::Previous),
    PhoneInput::Start, PhoneInput::ResumeProbe,
    PhoneInput::Control(Press::Seek(0.0)), PhoneInput::Control(Press::Volume(0.0)),
    PhoneInput::Control(Press::Remove(0)), PhoneInput::Control(Press::Jump(0)),
    PhoneInput::Control(Press::Move(0, 0, false)), PhoneInput::Control(Press::Clear(false)),
    PhoneInput::Control(Press::Shuffle), PhoneInput::Control(Press::Repeat),
];

#[derive(Clone, Copy, PartialEq, Eq)]
struct RoutingCapture {
    shown: PhoneRouting,
    stale: PhoneRouting,
    peer: Option<LivePeer>,
}

// Android presents the parked phone player to system callers. Keep C15's
// start, fallback and caller decisions, and let its external non-start
// controls operate the displayed local player.
fn action_code(routing: PhoneRouting, origin: PhoneOrigin, input: PhoneInput) -> u8 {
    match routing.decide(origin, input).action() {
        PhoneAction::Existing => 0,
        PhoneAction::Remote(_) | PhoneAction::Ignore
            if matches!(origin, PhoneOrigin::Notification | PhoneOrigin::System |
                PhoneOrigin::Headset | PhoneOrigin::AuthorizedController)
                && matches!(input, PhoneInput::Control(_)) => 0,
        PhoneAction::Remote(_) => 1,
        PhoneAction::RemoteStart => 2,
        PhoneAction::TakeOver => 3,
        PhoneAction::Ignore => 4,
        PhoneAction::TakeOverAndCountFallback => 5,
    }
}

fn actions(routing: PhoneRouting) -> [[u8; INPUTS.len()]; ORIGINS.len()] {
    ORIGINS.map(|origin| INPUTS.map(|input| action_code(routing, origin, input)))
}

struct RemotePreview {
    peer: LivePeer,
    order: (u64, u64, u64),
    until_ms: u64,
    song: Value,
}

impl RemotePreview {
    fn from_push(peer: LivePeer, state: LiveState, previous: &RemoteView, now_ms: u64) -> Option<Self> {
        let at = state.against.at;
        let order = (at.generation, state.against.queue_number, at.minute);
        let before = previous.against;
        let full = &previous.player.full;
        let unchanged_song = full.now.as_ref().is_some_and(|song| song.title == state.title && song.artist == state.artist);
        if state.speaks != SPEAKS || peer != previous.peer || state.title.is_empty()
            || order <= (before.at.generation, before.queue_number, before.at.minute)
            || state.against.queue_number == before.queue_number && unchanged_song
        {
            return None;
        }
        // The push does not identify the song. Only reuse a cached cover when
        // the title and artist identify one song in the last full queue.
        let mut matching = full.now.iter().chain(&full.queue)
            .filter(|song| song.title == state.title && song.artist == state.artist);
        let entry = matching.next()
            .filter(|first| matching.all(|other| other.id == first.id));
        let song = entry.map_or_else(
            || json!({"title": state.title, "artist": state.artist}),
            |entry| json!(entry),
        );
        Some(Self { peer, order, until_ms: now_ms.saturating_add(5_000), song })
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ContinueStage { Waiting, Asked, Loading }

struct ContinueMove {
    press: u64,
    peer: LivePeer,
    nonce: Nonce,
    stage: ContinueStage,
    deadline: u64,
}

impl ContinueMove {
    fn matches(&self, id: &AskId) -> bool {
        self.peer == id.peer && self.nonce == id.nonce
    }
}

pub(crate) struct Phone {
    device: LiveDevice,
    preview: Option<RemotePreview>,
    continuing: Option<ContinueMove>,
    continue_result: Option<(u64, &'static str)>,
    rows: Slots<LivePeer>,
    views: Slots<RemoteView>,
    work: Slots<AskId>,
    pulls: Slots<AskId>,
    marks: BTreeMap<u64, MarkRequest>,
    installed: BTreeMap<u64, (MarkKey, InstalledMark)>,
    keys: Slots<MarkKey>,
    choosing: Option<(u64, Waiting)>,
    place_kinds: Option<(LineId, BTreeMap<DeviceId, DeviceKind>)>,
    news: News,
    told: Option<(u64, u64)>,
    telling: VecDeque<LivePeer>,
    looked: BTreeMap<PlaceId, u64>,
    routes: Slots<RoutingCapture>,
    route_peer: Option<LivePeer>,
    took_over_at_fallback: bool,
    settled_mark: Option<u64>,
}

impl Phone {
    pub(crate) fn new() -> Self {
        Self {
            device: LiveDevice::new(Here::Phone),
            preview: None,
            continuing: None,
            continue_result: None,
            rows: Slots { next: 0, values: BTreeMap::new() },
            views: Slots { next: 0, values: BTreeMap::new() },
            work: Slots { next: 0, values: BTreeMap::new() },
            pulls: Slots { next: 0, values: BTreeMap::new() },
            marks: BTreeMap::new(),
            installed: BTreeMap::new(),
            keys: Slots { next: 0, values: BTreeMap::new() },
            choosing: None,
            place_kinds: None,
            news: News::default(),
            told: None,
            telling: VecDeque::new(),
            looked: BTreeMap::new(),
            routes: Slots { next: 0, values: BTreeMap::new() },
            route_peer: None,
            took_over_at_fallback: false,
            settled_mark: None,
        }
    }

    fn turn(&mut self, input: Input, apply: &dyn Fn(&Command, &Ready, Who, u64, bool) -> Option<ApplyResult>) -> Output {
        let Input { machine, now_ms, event, player, nonces, choices } = input;
        let mut player = Player { state: player, apply };
        let authorized = |peer, at| link_authorized(machine, peer, at);
        let mut nonces = nonces.iter().filter_map(|text| Nonce::from_hex(text));
        let mut ways = Ways::default();
        for choice in choices {
            self.device.counted(ways.touch(choice.who, choice.what));
        }
        if self.choosing.as_ref().map(|(id, _)| *id) != player.state.choosing {
            if let Some((_, waiting)) = self.choosing.take() {
                self.device.local_done(waiting);
            }
            self.choosing = player.state.choosing.map(|id| (id, self.device.local_wait(now_ms, 7_000)));
        }
        let mut turn = LiveTurn { now_ms, authorized: &authorized, player: &mut player };
        let mut effects = Vec::new();
        let mut ingress_fault = false;
        match take_link_ingress(machine) {
            Ok(inputs) => for input in inputs {
                effects.extend(match input {
                    Ingress::Ready { line, ready } => {
                        self.remember_places(line, &ready.places);
                        self.news.forget();
                        self.told = None;
                        self.telling.clear();
                        self.looked.clear();
                        self.device.ready(line, ready, now_ms)
                    }
                    Ingress::Places { line, places } => {
                        if self.place_kinds.as_ref().is_some_and(|(current, _)| *current == line) {
                            self.remember_places(line, &places);
                        }
                        self.device.places(line, places, now_ms)
                    }
                    Ingress::Dispatch { marked, preview, paused_answer } => {
                        if let Some((peer, state)) = preview
                            && self.device.selected_peer() == Some(peer) && authorized(peer, now_ms)
                            && let Some(before) = self.views.values.values().rev().find(|view| view.peer == peer)
                            && let Some(next) = RemotePreview::from_push(peer, state, before, now_ms)
                            && self.preview.as_ref().is_none_or(|old| old.peer != peer || next.order > old.order)
                        {
                            self.preview = Some(next);
                        }
                        let effects = self.device.receive(marked, &mut turn);
                        self.continue_receive(&effects, paused_answer);
                        effects
                    },
                    Ingress::Delivery { line, reply } => {
                        let unreachable = matches!(reply.delivery, Delivery::NotThere);
                        let effects = self.device.delivery(line, reply);
                        if let Some(moving) = &self.continuing
                            && effects.iter().any(|effect| matches!(effect, LiveEffect::NotDelivered(id) if moving.matches(id)))
                        {
                            self.end_continue(if unreachable { "pickup" } else { "declined" });
                        }
                        effects
                    },
                    Ingress::Cancel { line } => {
                        if self.place_kinds.as_ref().is_some_and(|(current, _)| *current == line) {
                            self.place_kinds = None;
                        }
                        self.device.close(line, now_ms)
                    }
                });
            },
            Err(()) => {
                ingress_fault = true;
                self.device.let_go();
            }
        }
        let mut staged = Vec::new();
        if !ingress_fault {
            if let Event::PrepareMark { mark, previous } = event {
                let current = self.device.player_version(turn.player.facts().queue_number);
                if let Some(request) = self.marks.get(&mark)
                    && let Some(installed) = request.install(current, previous)
                {
                    staged.push(json!({"install_mark": {"handle": mark, "owner": installed.owner()}}));
                    self.installed.insert(mark, (request.key(), installed));
                } else {
                    staged.push(json!({"reject_mark": mark}));
                }
            } else {
                effects.extend(self.act(event, nonces.next(), &mut turn));
            }
            effects.extend(self.device.poll(nonces.next(), &mut turn));
            self.continue_progress(&effects, &turn);
            for (peer, want) in self.device.looks_due(now_ms) {
                if let Some(nonce) = nonces.next() {
                    effects.extend(self.device.ask(peer, LiveAsk::Look(want), nonce, &turn));
                }
            }
        }

        let rows = self.device.rows(now_ms, &authorized);
        if !ingress_fault && effects.is_empty() && let Some(nonce) = nonces.next() {
            effects.extend(self.announce(&rows, nonce, &mut turn));
        }
        for effect in &effects {
            if let LiveEffect::Send { peer, .. } = effect
                && peer.kind == PeerKind::Ask
                && matches!(LiveAsk::read(&peer.payload), Some((LiveAsk::Look(Want::Brief | Want::Full), _)))
            {
                self.looked.insert(peer.to, now_ms);
            }
        }
        let routing = self.device.routing(now_ms, false, &authorized);
        let selected = self.device.selected_peer();
        let view = self.device.view(now_ms, &authorized);
        if self.preview.as_ref().is_some_and(|preview| {
            Some(preview.peer) != selected || !authorized(preview.peer, now_ms) || now_ms >= preview.until_ms ||
                view.as_ref().is_some_and(|view| {
                    let at = view.against;
                    (at.at.generation, at.queue_number, at.at.minute) >= preview.order
                })
        }) {
            self.preview = None;
        }
        let next_ms = self.place_kinds.as_ref().and_then(|_| {
            let look = rows.iter().filter(|row| authorized(row.peer, now_ms)).filter_map(|row| {
                let every = if selected == Some(row.peer) { LOOK_EVERY_MS } else { LOOK_IDLE_MS };
                self.looked.get(&row.peer.place).map(|at| at.saturating_add(every))
            }).filter(|at| *at > now_ms).min();
            let news = self.news_stamp(&turn).filter(|_| !rows.is_empty()).and_then(|stamp| {
                match self.told {
                    Some((old, _)) if old == stamp && self.telling.is_empty() => None,
                    Some((_, at)) if self.telling.is_empty() => Some(at.saturating_add(gap_ms(rows.len()))),
                    _ => Some(now_ms),
                }.map(|at| at.max(now_ms.saturating_add(250)))
            });
            let position = routing.displayed_playing().then(|| now_ms.saturating_add(250));
            [look, news, position, self.device.next_deadline_ms(), self.device.presentation_deadline_ms(now_ms),
                self.preview.as_ref().map(|preview| preview.until_ms),
                self.continuing.as_ref().map(|moving| moving.deadline)]
                .into_iter().flatten().filter(|at| *at > now_ms).min()
        });
        let rows: Vec<_> = rows.into_iter().map(|row| {
            let handle = self.rows.remember(row.peer);
            let kind = self.place_kinds.as_ref().and_then(|(_, kinds)| kinds.get(&row.peer.device)).copied();
            let detail = kind.map(|kind| words::device_detail(kind, row.peer.device.get()));
            json!({"handle": handle, "row": row, "detail": detail, "kind": kind})
        }).collect();
        let steering_words = self.device.steering_words(view.as_ref(), now_ms, &authorized);
        let action_waiting = !steering_words.play_here.is_empty() || !steering_words.transport.is_empty() ||
            view.as_ref().is_some_and(|view| view.pending);
        let view = view.map(|view| {
            let handle = self.views.remember(view.clone());
            let position_ms = (view.player.position(now_ms) * 1000.0) as u64;
            json!({"handle": handle, "view": view, "position_ms": position_ms})
        });
        let selected_row = selected.map(|peer| self.rows.remember(peer));
        self.route_peer = routing.steering().then(|| selected.or(self.route_peer)).flatten();
        let stale_route = self.device.routing(now_ms, false, &|_, _| false);
        let routing_handle = self.routes.remember(RoutingCapture { shown: routing, stale: stale_route, peer: self.route_peer });
        let route_target = self.route_peer.map(|peer| self.rows.remember(peer));
        let controls_remote = !ingress_fault && selected.is_some_and(|peer| authorized(peer, now_ms));
        let snapshot = json!({
            "rows": rows, "remote": view, "remote_preview": self.preview.as_ref().map(|preview| &preview.song),
            "routing": routing, "steering": self.device.steering(),
            "route_handle": routing_handle, "route_target": route_target,
            "route_actions": actions(routing), "stale_route_actions": actions(stale_route),
            "controls_remote": controls_remote, "selected": selected, "selected_row": selected_row,
            "play_here_waiting": !steering_words.play_here.is_empty(), "transport_waiting": !steering_words.transport.is_empty(),
            "steering_status": if action_waiting || steering_words.status == words::WAITING_FOR_DEVICE { "" } else { steering_words.status },
            "player_version": self.device.player_version(turn.player.facts().queue_number),
            "away": words::NOT_HERE,
        });
        staged.extend(effects.into_iter().filter_map(|effect| self.effect(effect)));
        if let Some((press, result)) = self.continue_result.take() {
            staged.push(json!({"continued": {"press": press, "result": result}}));
        }
        if std::mem::take(&mut self.took_over_at_fallback) {
            staged.push(json!({"takeover_fallback": true}));
        }
        if let Some(mark) = self.settled_mark.take() {
            staged.push(json!({"settled_mark": mark}));
        }
        let effects = staged;
        Output { effects, snapshot, next_ms, ingress_fault }
    }

    /// Prompt each peer to read again after a local choice. The notice alone
    /// never authorizes an action against the new player state.
    fn announce(&mut self, rows: &[LiveRow], nonce: Nonce, turn: &mut LiveTurn<'_>) -> Option<LiveEffect> {
        let stamp = self.news_stamp(turn)?;
        if self.telling.is_empty() && self.news.due(stamp, rows.len(), turn.now_ms) {
            self.told = Some((stamp, turn.now_ms));
            self.telling.extend(rows.iter().map(|row| row.peer));
        }
        self.telling.pop_front().and_then(|peer| self.device.publish(peer, nonce, Want::Brief, turn))
    }

    fn news_stamp(&self, turn: &LiveTurn<'_>) -> Option<u64> {
        let facts = turn.player.facts();
        let sounding = facts.sounding_queue == Some(facts.queue_number);
        if facts.playing && !sounding {
            return None;
        }
        let brief = turn.player.brief();
        let mut stamp = DefaultHasher::new();
        (self.device.rule().generation(), facts.queue_number, self.device.rule().busy(turn.now_ms),
            sounding, facts.can_set_volume, brief.title, brief.artist, self.device.steering()).hash(&mut stamp);
        Some(stamp.finish())
    }

    fn remember_places(&mut self, line: LineId, places: &PlaceList) {
        self.looked.retain(|place, _| places.find(*place).is_some());
        self.place_kinds = Some((line, places.as_slice().iter().map(|row| (row.device, row.kind)).collect()));
    }

    fn play_here(&mut self, nonce: Option<Nonce>, turn: &mut LiveTurn<'_>) -> Vec<LiveEffect> {
        // Two taps can reach the worker before Compose has drawn the waiting button.
        if self.device.play_here_pending() || self.device.steering().is_none() {
            return Vec::new();
        }
        nonce.map_or_else(Vec::new, |nonce| self.device.play_here(nonce, turn))
    }

    fn begin_continue(&mut self, press: u64, peer: LivePeer, nonce: Nonce, turn: &mut LiveTurn<'_>) -> Vec<LiveEffect> {
        let row = self.device.rows(turn.now_ms, turn.authorized).into_iter().find(|row| row.peer == peer);
        if !(turn.authorized)(peer, turn.now_ms)
            || row.as_ref().is_none_or(|row| row.ready && !row.playing)
        {
            self.device.let_go();
            self.continue_result = Some((press, "pickup"));
            return Vec::new();
        }
        if self.continuing.is_some() || self.device.play_here_pending() || !self.device.steer(peer, turn) {
            if self.continuing.is_none() {
                self.device.let_go();
            }
            self.continue_result = Some((press, "declined"));
            return Vec::new();
        }
        self.continuing = Some(ContinueMove {
            press, peer, nonce, stage: ContinueStage::Waiting, deadline: turn.now_ms.saturating_add(24_000),
        });
        self.play_here(Some(nonce), turn)
    }

    fn end_continue(&mut self, result: &'static str) {
        if let Some(moving) = self.continuing.take() {
            if self.device.selected_peer().is_none_or(|peer| peer == moving.peer) {
                self.device.let_go();
            }
            self.continue_result = Some((moving.press, result));
        }
    }

    fn continue_receive(&mut self, effects: &[LiveEffect], paused: Option<(LivePeer, Nonce)>) {
        let Some(moving) = &mut self.continuing else { return };
        if let Some(id) = effects.iter().find_map(|effect| match effect {
            LiveEffect::Answered { id, .. } if moving.matches(id) => Some(*id),
            _ => None,
        }) {
            if effects.iter().any(|effect| matches!(effect, LiveEffect::LoadPull { id: loaded, .. } if *loaded == id)) {
                moving.stage = ContinueStage::Loading;
            } else {
                self.end_continue(if paused == Some((id.peer, id.nonce)) { "pickup" } else { "declined" });
            }
        }
    }

    fn continue_progress(&mut self, effects: &[LiveEffect], turn: &LiveTurn<'_>) {
        let Some(moving) = &mut self.continuing else { return };
        for effect in effects {
            if let LiveEffect::Send { line, peer } = effect
                && *line == moving.peer.line && peer.to == moving.peer.place && peer.kind == PeerKind::Ask
            {
                match LiveAsk::read(&peer.payload) {
                    Some((LiveAsk::Look(Want::Queue), _)) if peer.nonce == moving.nonce && moving.stage == ContinueStage::Waiting =>
                        moving.stage = ContinueStage::Asked,
                    Some((LiveAsk::Do { command: Command::Moved, .. }, _)) if moving.stage == ContinueStage::Loading => {
                        self.end_continue("sent");
                        return;
                    }
                    _ => {}
                }
            }
        }
        let unreachable = !(turn.authorized)(moving.peer, turn.now_ms) ||
            effects.iter().any(|effect| matches!(effect, LiveEffect::Unknown(id) if moving.matches(id)));
        if unreachable {
            let outcome = if moving.stage == ContinueStage::Loading { "declined" } else { "pickup" };
            self.end_continue(outcome);
        } else if turn.now_ms >= moving.deadline ||
            moving.stage == ContinueStage::Waiting && !self.device.play_here_pending()
        {
            self.end_continue("declined");
        }
    }

    fn act(&mut self, event: Event, nonce: Option<Nonce>, turn: &mut LiveTurn<'_>) -> Vec<LiveEffect> {
        match event {
            Event::Ingress | Event::Tick | Event::PrepareMark { .. } => Vec::new(),
            Event::QueueViewChanged => vec![LiveEffect::Say(words::STEERING_VIEW_CHANGED.into())],
            Event::Leave => { self.device.let_go(); Vec::new() }
            Event::Takeover { routing, stale, origin, input } => {
                if let (Some(route), Some(&origin), Some(&input)) =
                    (self.routes.get(routing), ORIGINS.get(origin), INPUTS.get(input))
                    && route.peer.is_some()
                    && route.peer == self.device.selected_peer().or(self.route_peer)
                {
                    let decision = if stale { route.stale } else { route.shown }.decide(origin, input);
                    if let Some((words, fallback)) = self.device.phone_takeover(decision) {
                        self.took_over_at_fallback = fallback;
                        return vec![LiveEffect::Say(words)];
                    }
                }
                // The phone already took back its player. An old capture can
                // lose its words, but cannot bring back the native selection.
                self.device.let_go();
                Vec::new()
            }
            Event::Choose { row } => self.rows.get(row).zip(nonce).map_or_else(Vec::new, |(&peer, nonce)|
                self.device.choose(peer, false, nonce, turn)),
            Event::PauseRow { row } => self.rows.get(row).zip(nonce).map_or_else(Vec::new, |(&peer, nonce)|
                self.device.pause_row(peer, nonce, turn)),
            Event::Press { view: Some(handle), origin: PhoneOrigin::App, input: PhoneInput::Control(press @ Press::Move(..)) } => {
                match (self.views.get(handle), nonce) {
                    (Some(view), Some(nonce)) => self.device.press(Some(view), press, nonce, turn),
                    (None, _) => vec![LiveEffect::Say(words::STEERING_VIEW_CHANGED.into())],
                    _ => Vec::new(),
                }
            }
            Event::Press { view, origin, input } => {
                let decision = self.device.routing(turn.now_ms, false, turn.authorized).decide(origin, input);
                match decision.action() {
                    PhoneAction::Remote(press) => {
                        let captured = view.and_then(|handle| self.views.get(handle));
                        if view.is_some() && captured.is_none() {
                            vec![LiveEffect::Say(words::STEERING_VIEW_CHANGED.into())]
                        } else {
                            nonce.map_or_else(Vec::new, |nonce| {
                                if origin == PhoneOrigin::App {
                                    self.device.press_on_player(captured, press, nonce, turn)
                                } else {
                                    self.device.press(captured, press, nonce, turn)
                                }
                            })
                        }
                    }
                    PhoneAction::TakeOver | PhoneAction::TakeOverAndCountFallback => {
                        self.device.phone_takeover(decision).map(|(words, _)| LiveEffect::Say(words)).into_iter().collect()
                    }
                    _ => Vec::new(),
                }
            }
            Event::Add { row, songs, next } => {
                if self.rows.get(row).copied().zip(self.device.selected_peer()).is_some_and(|(seen, now)| seen == now) {
                    nonce.and_then(|nonce| self.device.add(&songs, next, nonce, turn)).unwrap_or_default()
                } else {
                    vec![LiveEffect::Say(words::STEERING_VIEW_CHANGED.into())]
                }
            }
            Event::Play { row, songs, start, context } => {
                if self.rows.get(row).copied().zip(self.device.selected_peer()).is_some_and(|(seen, now)| seen == now) {
                    nonce.and_then(|nonce| self.device.play(&songs, start, &context, nonce, turn)).unwrap_or_default()
                } else {
                    vec![LiveEffect::Say(words::STEERING_VIEW_CHANGED.into())]
                }
            }
            Event::PlayHere => self.play_here(nonce, turn),
            Event::ContinueHere { press, line, place, device } => {
                let (Some(place), Some(device), Some(nonce)) = (PlaceId::from_hex(&place), DeviceId::new(device), nonce) else {
                    self.continue_result = Some((press, "declined"));
                    return Vec::new();
                };
                self.begin_continue(press, LivePeer { line, place, device }, nonce, turn)
            }
            Event::CancelContinue { press } => {
                if self.continuing.as_ref().is_some_and(|moving| moving.press == press) {
                    self.end_continue("cancelled");
                }
                Vec::new()
            }
            Event::FinishWork { work, found } => self.work.remove(work).map_or_else(Vec::new, |id| {
                let library = Available(found.iter().cloned().collect());
                self.device.finish(id, &library, &found, turn)
            }),
            Event::FinishPull { work, found } => self.pulls.remove(work).map_or_else(Vec::new, |id|
                self.device.finish_pull(id, &Available(found.into_iter().collect()), turn)),
            Event::LookupBusy { work, pull } => {
                let id = if pull { self.pulls.remove(work) } else { self.work.remove(work) };
                id.map_or_else(Vec::new, |id| self.device.lookup_busy(id, turn))
            }
            Event::MarkFinished { mark, written } => self.marks.remove(&mark).map_or_else(Vec::new, |request| {
                let result = if written { MarkResult::Written } else { MarkResult::Failed };
                let key = request.key();
                let mut effects = self.device.mark_finished(request, result, turn);
                let Some(pause) = effects.iter().position(|effect| matches!(effect, LiveEffect::PauseMarked(_))) else {
                    return effects;
                };
                let pause_effects = self.device.pause_marked(key, turn);
                if !pause_effects.iter().any(|effect| matches!(effect, LiveEffect::UndoMark(undo) if *undo == key)) {
                    self.installed.remove(&mark);
                    self.settled_mark = Some(mark);
                }
                effects.splice(pause..=pause, pause_effects);
                effects
            }),
        }
    }

    fn effect(&mut self, effect: LiveEffect) -> Option<Value> {
        Some(match effect {
            LiveEffect::Work { id, command } => {
                let handle = self.work.remember(id);
                json!({"work": {"handle": handle, "command": command}})
            }
            LiveEffect::LoadPull { id, queue } => {
                let handle = self.pulls.remember(id);
                json!({"load_pull": {"handle": handle, "queue": queue}})
            }
            LiveEffect::WriteMark(request) => {
                let handle = self.keys.remember(request.key());
                let player = request.key().player;
                self.marks.insert(handle, request);
                json!({"write_mark": {"handle": handle, "player": player}})
            }
            LiveEffect::UndoMark(key) => {
                let handle = self.keys.remember(key);
                let compare = self.installed.remove(&handle).and_then(|(installed_key, installed)|
                    installed.compare_and_undo(key, key.player.queue_number, Some(installed_key))
                        .map(|previous| previous.map(str::to_owned))
                );
                json!({"undo_mark": {"handle": handle, "previous": compare.flatten()}})
            }
            LiveEffect::Send { line, peer } => {
                // Client::call_json takes the complete checked frame as body text.
                let frame = ClientFrame::Peer(peer).encode().ok()?;
                json!({"send": {"line": line, "frame": std::str::from_utf8(frame.bytes()).ok()?}})
            }
            LiveEffect::Say(_) => serde_json::to_value(effect).ok()?,
            LiveEffect::PauseMarked(_) | LiveEffect::Answered { .. } | LiveEffect::NotDelivered(_) | LiveEffect::Unknown(_) => return None,
        })
    }
}

fn apply_player(vm: &JavaVM, port: &GlobalRef, command: &Command, ready: &Ready, who: Who, revision: u64, claim: bool) -> Option<ApplyResult> {
    let input = serde_json::to_vec(&json!({
        "command": command, "ready": ready, "who": who, "revision": revision, "claim": claim,
    })).ok()?;
    let mut env = vm.get_env().ok()?;
    let outcome = env.with_local_frame(8, |env| {
        let input = JObject::from(env.byte_array_from_slice(&input)?);
        let output = env.call_method(port.as_obj(), "applyLinkCommand", "([B)[B", &[JValue::Object(&input)])?.l()?;
        env.convert_byte_array(JByteArray::from(output))
    });
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
    serde_json::from_slice(&outcome.ok()?).ok()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusLink<'l>(
    env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>, port: JObject<'l>,
) -> jbyteArray {
    let vm = env.get_java_vm();
    let port = env.new_global_ref(port);
    call_private(env, input, |input: Input| {
        let vm = vm.map_err(|_| UNAVAILABLE)?;
        let port = port.map_err(|_| UNAVAILABLE)?;
        let phone = link_phone(input.machine).ok_or(UNAVAILABLE)?;
        let apply = |command: &Command, ready: &Ready, who, revision, claim|
            apply_player(&vm, &port, command, ready, who, revision, claim);
        let output = phone.lock().map_err(|_| UNAVAILABLE)?.turn(input, &apply);
        Ok(output)
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use nexus_core::{
        link::{bind::MarkedPeer, message::LiveState},
        nexus::{account::Name, line::{self, Payload, ToPeer}, proto::Speaks},
    };

    struct WaitingPhone {
        phone: Phone,
        line: LineId,
        full: line::FromPeer,
    }

    impl WaitingPhone {
        fn new() -> Self {
            let line = LineId { account_generation: 1, line_generation: 1 };
            let place = |id, name, kind| line::Place {
                place: PlaceId::from_bytes([id; 16]),
                device: DeviceId::new(u64::from(id)).unwrap(),
                name: Name::new(name).unwrap(),
                kind,
                speaks: Speaks::new(1, 1).unwrap(),
            };
            let own = place(1, "Phone", DeviceKind::Phone);
            let den = place(2, "Den", DeviceKind::Pc);
            let ready = |place| line::Ready {
                place,
                places: PlaceList::new(vec![own.clone(), den.clone()]).unwrap(),
                revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
            };
            let mut phone = Phone::new();
            phone.device.ready(line, ready(own.place), 0);
            let mut pc = LiveDevice::new(Here::Pc);
            pc.ready(line, ready(den.place), 0);
            let mut pc_player = Player {
                state: PlayerState { queue_number: 5, playing: true, sounding_queue: Some(5), accepts_control: true, ..Default::default() },
                apply: &|_, _, _, _, _| unreachable!(),
            };
            let mut pc_turn = LiveTurn { now_ms: 0, authorized: &|_, _| true, player: &mut pc_player };
            let mut answer = |ask: ToPeer| {
                let effects = pc.receive(MarkedPeer::at_ingress(line, ask.forward(&own)), &mut pc_turn);
                Self::send(&effects).forward(&den)
            };
            let target = LivePeer { line, place: den.place, device: den.device };
            Self::turn(0, |turn| {
                let ask = phone.device.ask(target, LiveAsk::Look(Want::Brief), Self::nonce(1), turn).unwrap();
                let brief = answer(Self::send(&[ask]));
                phone.device.receive(MarkedPeer::at_ingress(line, brief), turn);
            });
            let row = phone.rows.remember(target);
            let choose = Self::turn(1, |turn| phone.act(Event::Choose { row }, Some(Self::nonce(2)), turn));
            let ask = Self::send(&choose);
            assert!(matches!(LiveAsk::read(&ask.payload), Some((LiveAsk::Look(Want::Full), _))));
            Self { phone, line, full: answer(ask) }
        }

        fn nonce(id: u8) -> Nonce { Nonce::from_bytes([id; 16]) }

        fn turn<T>(now_ms: u64, run: impl FnOnce(&mut LiveTurn<'_>) -> T) -> T {
            let mut player = Player { state: PlayerState::default(), apply: &|_, _, _, _, _| unreachable!() };
            run(&mut LiveTurn { now_ms, authorized: &|_, _| true, player: &mut player })
        }

        fn send(effects: &[LiveEffect]) -> ToPeer {
            let mut sends = effects.iter().filter_map(|effect| match effect {
                LiveEffect::Send { peer, .. } => Some(peer.clone()),
                _ => None,
            });
            let send = sends.next().expect("expected an outbound frame");
            assert!(sends.next().is_none(), "expected only one outbound frame");
            send
        }

        fn act(&mut self, event: Event, id: u8) -> Vec<LiveEffect> {
            Self::turn(2, |turn| self.phone.act(event, Some(Self::nonce(id)), turn))
        }

        fn release(&mut self, at: u64) -> Vec<LiveEffect> {
            Self::turn(at, |turn| self.phone.device.receive(MarkedPeer::at_ingress(self.line, self.full.clone()), turn))
        }
    }

    #[test]
    fn a_track_advance_in_the_same_queue_previews_from_the_last_full() {
        use nexus_core::link::message::Entry;
        let mut link = WaitingPhone::new();
        link.release(3);
        let mut previous = link.phone.device.view(3, &|_, _| true).unwrap();
        previous.player.full.now = Some(Entry { id: "first".into(), title: "First".into(),
            artist: "Fixture artist".into(), album: "".into(), duration: 8, queued: false });
        previous.player.full.queue = vec![Entry { id: "second".into(), title: "Second".into(),
            artist: "Fixture artist".into(), album: "".into(), duration: 10, queued: false }];
        let mut state = LiveState::read(&link.full.payload).unwrap();
        state.against.at.generation += 1;
        state.title = "Second".into();
        state.artist = "Fixture artist".into();
        let next = RemotePreview::from_push(previous.peer, state, &previous, 4).unwrap();
        assert_eq!(next.song["id"], "second");
        assert_eq!(next.order.1, previous.against.queue_number);
    }

    #[test]
    fn continue_here_keeps_the_offer_until_the_move_and_distinguishes_a_paused_reply() {
        let mut link = WaitingPhone::new();
        let peer = link.phone.device.selected_peer().unwrap();
        let nonce = WaitingPhone::nonce(3);
        let queued = WaitingPhone::turn(3, |turn| link.phone.begin_continue(41, peer, nonce, turn));
        assert!(queued.is_empty());
        assert!(link.phone.continue_result.is_none());
        let effects = link.release(4);
        WaitingPhone::turn(4, |turn| link.phone.continue_progress(&effects, turn));
        assert!(link.phone.continue_result.is_none());
        assert!(link.phone.device.steering().is_none());

        let id = AskId { peer, nonce, number: WaitingPhone::send(&effects).number.unwrap() };
        let declined = [LiveEffect::Answered { id, answer: None }];
        link.phone.continue_receive(&declined, Some((peer, nonce)));
        assert_eq!(link.phone.continue_result, Some((41, "pickup")));
        assert!(link.phone.device.steering().is_none());
    }

    #[test]
    fn continue_here_other_declines_and_expiry_do_not_leave_a_selection() {
        let mut link = WaitingPhone::new();
        let peer = link.phone.device.selected_peer().unwrap();
        let nonce = WaitingPhone::nonce(3);
        WaitingPhone::turn(3, |turn| link.phone.begin_continue(41, peer, nonce, turn));
        let expired = 25_000;
        let effects = WaitingPhone::turn(expired, |turn| link.phone.device.poll(None, turn));
        WaitingPhone::turn(expired, |turn| link.phone.continue_progress(&effects, turn));
        assert_eq!(link.phone.continue_result, Some((41, "declined")));
        assert!(link.phone.device.steering().is_none());
    }

    #[test]
    fn waiting_phone_first_play_here_sends_one_queue_ask_on_full() {
        let mut link = WaitingPhone::new();
        assert!(link.act(Event::PlayHere, 3).is_empty());
        let effects = link.release(3);
        let ask = WaitingPhone::send(&effects);
        assert_eq!(ask.nonce, WaitingPhone::nonce(3));
        assert!(matches!(LiveAsk::read(&ask.payload), Some((LiveAsk::Look(Want::Queue), _))));
        let wire: Vec<_> = effects.into_iter().filter_map(|effect| link.phone.effect(effect)).collect();
        assert_eq!(wire.len(), 2);
        assert!(wire[0].get("send").is_some());
        assert_eq!(wire[1]["say"], words::moving(Here::Phone.this_lower()));
        assert!(link.release(4).is_empty());
    }

    #[test]
    fn waiting_phone_duplicate_play_here_is_ignored() {
        let mut link = WaitingPhone::new();
        link.act(Event::PlayHere, 3);
        assert!(link.act(Event::PlayHere, 4).is_empty());
        let effects = link.release(3);
        assert_eq!(WaitingPhone::send(&effects).nonce, WaitingPhone::nonce(3));
        assert!(effects.iter().all(|effect| !matches!(effect, LiveEffect::Say(words) if words.contains("queued press"))));
        assert!(link.act(Event::PlayHere, 5).is_empty());
    }

    #[test]
    fn waiting_phone_expired_lookup_uses_core_words_and_retires_the_reply() {
        let mut link = WaitingPhone::new();
        link.act(Event::PlayHere, 3);
        let expired = 1 + nexus_core::link::WAIT_MS;
        let effects = WaitingPhone::turn(expired, |turn| link.phone.device.poll(None, turn));
        assert!(effects.into_iter().filter_map(|effect| link.phone.effect(effect)).any(|effect|
            effect["say"] == "1 queued press wasn't sent to Den."));
        assert!(link.release(expired + 1).is_empty());
    }

    #[test]
    fn waiting_phone_transport_and_play_here_share_eight_slots() {
        let mut link = WaitingPhone::new();
        for (i, press) in [Press::Shuffle, Press::Toggle, Press::Repeat, Press::Next,
            Press::Previous, Press::Next, Press::Previous].into_iter().enumerate()
        {
            assert!(link.act(Event::Press { view: None, origin: PhoneOrigin::App, input: PhoneInput::Control(press) },
                3 + i as u8).is_empty());
        }
        assert!(link.act(Event::PlayHere, 10).is_empty());
        let overflow = link.act(Event::Press {
            view: None, origin: PhoneOrigin::App, input: PhoneInput::Control(Press::Toggle),
        }, 11);
        assert!(matches!(overflow.as_slice(), [LiveEffect::Say(note)] if note == &words::steering_presses_full("Den")));
        let ask = WaitingPhone::send(&link.release(3));
        assert_eq!(ask.nonce, WaitingPhone::nonce(3));
        assert!(matches!(LiveAsk::read(&ask.payload),
            Some((LiveAsk::Do { command: Command::Shuffle { on: true }, .. }, _))));
    }

    #[test]
    fn an_unprojectable_queue_move_only_says_why() {
        let mut link = WaitingPhone::new();
        link.release(2);
        let event = serde_json::from_value(json!("queue_view_changed")).unwrap();
        let effects = link.act(event, 3);
        assert!(matches!(effects.as_slice(), [LiveEffect::Say(note)] if note == words::STEERING_VIEW_CHANGED));
    }

    #[test]
    fn dropping_a_captured_queue_row_after_leaving_still_says_why() {
        let mut link = WaitingPhone::new();
        link.release(2);
        let view = link.phone.device.view(2, &|_, _| true).unwrap();
        let handle = link.phone.views.remember(view);
        link.phone.device.let_go();
        let effects = link.act(Event::Press {
            view: Some(handle),
            origin: PhoneOrigin::App,
            input: PhoneInput::Control(Press::Move(0, 1, true)),
        }, 3);
        let wire: Vec<_> = effects.into_iter().filter_map(|effect| link.phone.effect(effect)).collect();
        assert_eq!(wire, [json!({"say": words::NOT_HERE})]);
    }

    #[test]
    fn a_local_pause_prompts_the_pc_to_refresh_its_give_stamp() {
        let line = LineId { account_generation: 2, line_generation: 4 };
        let place = |id, name, kind| line::Place {
            place: PlaceId::from_bytes([id; 16]),
            device: DeviceId::new(u64::from(id)).unwrap(),
            name: Name::new(name).unwrap(),
            kind,
            speaks: Speaks::new(1, 1).unwrap(),
        };
        let android = place(1, "Phone", DeviceKind::Phone);
        let pc = place(2, "Desk", DeviceKind::Pc);
        let ready = |own| line::Ready {
            place: own,
            places: PlaceList::new(vec![android.clone(), pc.clone()]).unwrap(),
            revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
        };
        let mut phone = Phone::new();
        phone.device.ready(line, ready(android.place), 0);
        let mut desk = LiveDevice::new(Here::Pc);
        desk.ready(line, ready(pc.place), 0);

        let mut player = Player {
            state: PlayerState { queue_number: 5, playing: true, sounding_queue: Some(5), ..Default::default() },
            apply: &|_, _, _, _, _| unreachable!(),
        };
        let authorized = |_: LivePeer, _| true;
        let mut turn = LiveTurn { now_ms: 0, authorized: &authorized, player: &mut player };
        let rows = phone.device.rows(0, &authorized);
        let nonce = Nonce::from_bytes([7; 16]);
        let target = LivePeer { line, place: android.place, device: android.device };
        let Some(LiveEffect::Send { peer: look, .. }) = desk.ask(target, LiveAsk::Look(Want::Brief), nonce, &turn) else {
            panic!("no initial look");
        };
        let answers = phone.device.receive(MarkedPeer::at_ingress(line, look.forward(&pc)), &mut turn);
        let [LiveEffect::Send { peer: brief, .. }] = answers.as_slice() else {
            panic!("no initial brief");
        };
        desk.receive(MarkedPeer::at_ingress(line, brief.clone().forward(&android)), &mut turn);
        assert!(desk.looks_due(2_000).is_empty());
        assert!(phone.announce(&rows, nonce, &mut turn).is_some());

        player.state.playing = false;
        player.state.sounding_queue = None;
        phone.device.counted(Ways::default().touch(Who::Here, What::Playing));
        let mut turn = LiveTurn { now_ms: 1_000, authorized: &authorized, player: &mut player };
        assert!(phone.announce(&rows, nonce, &mut turn).is_none());

        turn.now_ms = 2_000;
        let Some(LiveEffect::Send { peer, .. }) = phone.announce(&rows, nonce, &mut turn) else {
            panic!("the paused phone was silent until the next periodic read");
        };
        let state = LiveState::read(&peer.payload).unwrap();
        assert_eq!(peer.kind, PeerKind::State);
        assert_eq!(state.against.at.generation, 2);
        assert_eq!(state.against.queue_number, 5);
        assert!(!state.playing);
        desk.receive(MarkedPeer::at_ingress(line, peer.forward(&android)), &mut turn);
        assert_eq!(desk.looks_due(2_000), vec![(target, Want::Brief)]);
        turn.now_ms = 4_000;
        assert!(phone.announce(&rows, nonce, &mut turn).is_none());
    }

    #[test]
    fn stale_routes_use_cores_play_takeover_and_count_it_only_once() {
        let line = LineId { account_generation: 3, line_generation: 4 };
        let place = |id, name, kind| line::Place {
            place: PlaceId::from_bytes([id; 16]),
            device: DeviceId::new(u64::from(id)).unwrap(),
            name: Name::new(name).unwrap(),
            kind,
            speaks: Speaks::new(1, 1).unwrap(),
        };
        let phone_row = place(1, "Phone", DeviceKind::Phone);
        let desk = place(2, "Desk", DeviceKind::Pc);
        let peer = LivePeer { line, place: desk.place, device: desk.device };
        let mut phone = Phone::new();
        phone.device.ready(line, line::Ready {
            place: phone_row.place,
            places: PlaceList::new(vec![phone_row, desk]).unwrap(),
            revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
        }, 10);
        let mut player = Player { state: PlayerState::default(), apply: &|_, _, _, _, _| unreachable!() };
        let mut turn = LiveTurn { now_ms: 10, authorized: &|_, _| true, player: &mut player };
        assert!(phone.device.steer(peer, &turn));
        let stale = phone.device.routing(10, false, &|_, _| false);
        assert!(!stale.displayed_playing());
        assert_eq!(actions(stale)[1][2], 3); // Notification Toggle -> TakeOver.
        let routing = phone.routes.remember(RoutingCapture { shown: stale, stale, peer: Some(peer) });
        phone.route_peer = Some(peer);
        let take = || Event::Takeover { routing, stale: true, origin: 9, input: 0 };
        assert!(matches!(phone.act(take(), None, &mut turn)[..], [LiveEffect::Say(_)]));
        assert!(std::mem::take(&mut phone.took_over_at_fallback));
        assert!(phone.act(take(), None, &mut turn).is_empty());
        assert!(!phone.took_over_at_fallback);
        assert!(phone.device.steer(peer, &turn));
        let lost = Event::Takeover { routing: u64::MAX, stale: true, origin: 9, input: 0 };
        assert!(phone.act(lost, None, &mut turn).is_empty());
        assert!(!phone.device.routing(10, false, &|_, _| false).steering());
        assert!(!phone.took_over_at_fallback);
    }

    #[test]
    fn android_external_controls_follow_the_local_surface_at_every_cell() {
        let line = LineId { account_generation: 3, line_generation: 4 };
        let own = line::Place {
            place: PlaceId::from_bytes([1; 16]),
            device: DeviceId::new(1).unwrap(),
            name: Name::new("Phone").unwrap(),
            kind: DeviceKind::Phone,
            speaks: Speaks::new(1, 1).unwrap(),
        };
        let desk = line::Place {
            place: PlaceId::from_bytes([2; 16]),
            device: DeviceId::new(2).unwrap(),
            name: Name::new("Desk").unwrap(),
            kind: DeviceKind::Pc,
            speaks: Speaks::new(1, 1).unwrap(),
        };
        let peer = LivePeer { line, place: desk.place, device: desk.device };
        let ready = |place| line::Ready {
            place,
            places: PlaceList::new(vec![own.clone(), desk.clone()]).unwrap(),
            revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
        };
        let mut phone = LiveDevice::new(Here::Phone);
        phone.ready(line, ready(own.place), 10);
        let mut pc = LiveDevice::new(Here::Pc);
        pc.ready(line, ready(desk.place), 10);
        let mut player = Player { state: PlayerState::default(), apply: &|_, _, _, _, _| unreachable!() };
        let authorized = |_: LivePeer, _: u64| true;
        let mut turn = LiveTurn { now_ms: 10, authorized: &authorized, player: &mut player };
        assert!(phone.steer(peer, &turn));
        let nonce = Nonce::from_bytes([7; 16]);
        let Some(LiveEffect::Send { peer: look, .. }) = phone.ask(peer, LiveAsk::Look(Want::Brief), nonce, &turn) else {
            panic!("no look for the selected PC");
        };
        let mut pc_player = Player {
            state: PlayerState { queue_number: 5, playing: true, sounding_queue: Some(5), ..Default::default() },
            apply: &|_, _, _, _, _| unreachable!(),
        };
        let mut pc_turn = LiveTurn { now_ms: 10, authorized: &authorized, player: &mut pc_player };
        let answer = pc.receive(MarkedPeer::at_ingress(line, look.forward(&own)), &mut pc_turn);
        let [LiveEffect::Send { peer: brief, .. }] = answer.as_slice() else {
            panic!("the PC did not answer with its confirmed player");
        };
        phone.receive(MarkedPeer::at_ingress(line, brief.clone().forward(&desk)), &mut turn);
        assert!(phone.routing(10, false, &authorized).displayed_playing());
        use PhoneInput::{Control, ResumeProbe, Start};
        use PhoneOrigin::*;
        let external = [
            (Control(Press::Play(true)), 3),
            (Control(Press::Play(false)), 0), // Pause and Android's Stop/dismissal.
            (Control(Press::Next), 0),
            (Control(Press::Previous), 0),
            (Control(Press::Seek(0.5)), 0),
            (Control(Press::Jump(1)), 0),
            (Control(Press::Shuffle), 0),
            (Control(Press::Repeat), 0),
            (Start, 3),
            (ResumeProbe, 4),
        ];
        let rows = [
            (App, Control(Press::Toggle), 1),
            (App, Control(Press::Next), 1),
            (App, Start, 2),
            (ColdReceiver, Control(Press::Play(true)), 0),
            (OwnDevice, Control(Press::Play(true)), 4),
            (HostedJamGuest, Start, 4),
            (Untrusted, Control(Press::Play(true)), 4),
            (LocalMayPlay, Control(Press::Play(true)), 5),
            (LocalMayPlay, Control(Press::Toggle), 5),
            (LocalMayPlay, ResumeProbe, 4),
        ];
        let expired = 10 + nexus_core::link::FRESH_MS;
        for (condition, route, confirmed_playing) in [
            ("up", phone.routing(10, false, &authorized), true),
            ("down", phone.routing(10, false, &|_, _| false), false),
            ("swallowing", phone.routing(expired, false, &authorized), false),
        ] {
            assert_eq!(route.displayed_playing(), confirmed_playing, "{condition}");
            for origin in [Notification, System, Headset, AuthorizedController] {
                for (input, code) in external {
                    assert_eq!(action_code(route, origin, input), code, "{condition}: {origin:?} {input:?}");
                }
            }
            for (origin, input, code) in rows {
                assert_eq!(action_code(route, origin, input), code, "{condition}: {origin:?} {input:?}");
            }
        }
        let jam = phone.routing(10, true, &authorized);
        assert_eq!(actions(jam), [[0; INPUTS.len()]; ORIGINS.len()]);
        phone.let_go();
        assert_eq!(actions(phone.routing(10, false, &authorized)), [[0; INPUTS.len()]; ORIGINS.len()]);
    }

    #[test]
    fn outbound_effect_carries_the_complete_c12_frame_as_body_text() {
        let line = LineId { account_generation: 2, line_generation: 4 };
        let peer = ToPeer {
            to: PlaceId::from_hex("01010101010101010101010101010101").unwrap(),
            nonce: Nonce::from_hex("02020202020202020202020202020202").unwrap(),
            kind: PeerKind::State,
            number: None,
            payload: Payload::read(br#"{"playing":false}"#).unwrap(),
        };
        let effect = Phone::new().effect(LiveEffect::Send { line, peer }).unwrap();
        let send = &effect["send"];
        assert_eq!(send["line"]["line_generation"], 4);
        let frame = send["frame"].as_str().unwrap();
        assert!(matches!(ClientFrame::read(frame.as_bytes()), Ok(ClientFrame::Peer(_))));
    }
}
