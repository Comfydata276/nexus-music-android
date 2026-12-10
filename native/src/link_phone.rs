//! The phone's C15 event turn. The account machine stays available to ingress
//! while the link worker is waiting for an ordinary player operation to return.

use std::{
    cell::Cell,
    collections::{BTreeMap, HashSet, VecDeque, hash_map::DefaultHasher},
    hash::{Hash, Hasher},
};

use jni::{JNIEnv, JavaVM, objects::{GlobalRef, JByteArray, JClass, JObject, JValue}, sys::jbyteArray};
use nexus_core::{
    link::{
        LOOK_EVERY_MS, LOOK_IDLE_MS,
        command::{Command, SourceList},
        device::{AskId, Brief, Carried, LiveDevice, LiveEffect, LiveFacts, LivePeer, LivePlayer, LiveRow, LiveTurn, PressFailure, PressRefusalReason, PressResult, PressWaiting, Ready, SteeringSummary},
        host::{Authority, ClaimHold, LatestClaim, Pressed as HostPressed, Route},
        message::{Against, Full, Handed, LiveAnswer, LiveAsk, LiveState, SPEAKS, SoundSample, SoundStatus, Want, Why},
        moving::{InstalledMark, MarkKey, MarkRequest, MarkResult},
        news::{News, gap_ms},
        rule::Waiting,
        view::{PhoneAction, PhoneInput, PhoneOrigin, PhoneRouting, Press, RemoteView},
        steer::Outcome,
        words::{self, Here},
    },
    nexus::{account::{DeviceId, DeviceKind}, client::LineId, line::{Act, ClientFrame, Nonce, PeerKind, PlaceId, PlaceList}},
    requests::{AlbumRef, Library, SongRef},
    ways::{Ways, What, Who},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{call_private, client::{link_authorized, link_claim_for_stop, link_phone, take_link_batch}, link_ingress::{FullVolume, Ingress}};

#[path = "link_volume_keys.rs"]
mod volume_keys;
#[path = "follow_hold.rs"]
mod follow_hold;
use volume_keys::{HardwareKey, LegacyKeys, PendingKeys};

const UNAVAILABLE: &str = "The phone's link turn could not be completed.";
/// Core's spacing of sound notices to one peer (one a rolling second), and a little after.
const SOUND_NOTICE_WAKE_MS: u64 = 1_010;

#[derive(Default, Deserialize)]
#[serde(default)]
struct PlayerState {
    queue_number: u64,
    playing: bool,
    sounding_queue: Option<u64>,
    /// Steer-mode display only. Sound evidence remains separate for the move rules.
    steer_playing: Option<bool>,
    audio_start: u64,
    can_set_volume: bool,
    applied_volume: Option<f64>,
    accepts_control: bool,
    /// One-host mode: Android would let a remote Play start this phone now (the app's
    /// `canStartFromLink`). Absent, today's `accepts_control` stands for it, as core's default.
    can_start: Option<bool>,
    full: Full,
    ahead: Vec<String>,
    movable: Vec<String>,
    queued: usize,
    revision: u64,
    choosing: Option<u64>,
    /// C48: the current entry's library ID (none for a station, or with nothing loaded).
    song: Option<String>,
    /// C48: core's sound tracker's sample for that entry, taken on the player's own looper
    /// (`link_sound.rs`, fed by `playback/LinkSound.kt`).
    sound: Option<crate::link_sound::SoundOut>,
    /// C48: the route key of the list the queue was started from ("album:<id>", "songs"…),
    /// or one a peer's start named and the phone found in this account's library.
    list: String,
    /// C48: the platform music stream's mute flag (not the player's own volume).
    muted: Option<bool>,
    /// The account generation the app captured this under (the number its lines carry):
    /// the player is told only on that account's line (P64 audit, MUST 4). Negative: an
    /// account's queue whose lines the app has not yet seen (told on no line). Absent: nobody's
    /// queue, told as before.
    account: Option<i64>,
}

#[derive(Deserialize)]
struct ApplyResult {
    changed: i32,
    player: PlayerState,
}

type Apply<'a> = dyn Fn(&Command, &Ready, Who, u64, bool) -> Option<ApplyResult> + 'a;

struct Player<'a> {
    state: PlayerState,
    apply: &'a Apply<'a>,
    presentation: Option<&'a Cell<bool>>,
    /// Set once this turn meets a line of an account other than the one the player was
    /// captured under: from then on the turn tells no player at all (P64 audit, MUST 4).
    withheld: Option<&'a Cell<bool>>,
    blank: PlayerState,
}

impl<'a> Player<'a> {
    fn new(state: PlayerState, apply: &'a Apply<'a>) -> Self {
        Self { state, apply, presentation: None, withheld: None, blank: PlayerState::default() }
    }

    fn presenting(mut self, flag: &'a Cell<bool>) -> Self {
        self.presentation = Some(flag);
        self
    }

    fn withholding(mut self, flag: &'a Cell<bool>) -> Self {
        self.withheld = Some(flag);
        self
    }

    fn held_back(&self) -> bool {
        self.withheld.is_some_and(Cell::get)
    }

    /// The player as this turn may tell it: nothing once it is held back.
    fn s(&self) -> &PlayerState {
        if self.held_back() { &self.blank } else { &self.state }
    }
}

impl LivePlayer for Player<'_> {
    fn catch_up(&mut self) -> bool {
        // The Kotlin side counts choices before the turn. Look and command reply
        // paths take their own readings, without moving that choice fence.
        false
    }

    fn facts(&self) -> LiveFacts {
        let s = self.s();
        let shown = s.steer_playing.filter(|_| self.presentation.is_some_and(Cell::get));
        LiveFacts {
            queue_number: s.queue_number,
            playing: shown.unwrap_or(s.playing),
            sounding_queue: shown.map_or(s.sounding_queue, |playing| playing.then_some(s.queue_number)),
            can_set_volume: s.can_set_volume,
            accepts_control: s.accepts_control,
        }
    }

    fn brief(&self) -> Brief {
        let now = self.s().full.now.as_ref();
        Brief {
            playing: self.s().playing,
            title: now.map_or_else(String::new, |entry| entry.title.clone()),
            artist: now.map_or_else(String::new, |entry| entry.artist.clone()),
        }
    }

    fn full(&self) -> Full {
        let f = &self.s().full;
        Full::fitted(f.position, f.now.clone(), f.queue.iter().cloned(), self.to_come(), &f.context, f.shuffle, f.repeat, f.volume)
    }

    fn applied_song(&self) -> Option<String> {
        self.s().song.clone().filter(|_| self.has_song())
    }

    fn applied_sound(&self) -> Option<SoundSample> {
        self.s().sound.filter(|_| self.has_song()).map(crate::link_sound::SoundOut::sample)
    }

    fn applied_list(&self) -> Option<SourceList> {
        self.has_song().then(|| SourceList::from_route_key(&self.s().list)).flatten()
    }

    fn applied_muted(&self) -> Option<bool> {
        self.s().muted
    }

    fn applied_volume(&self) -> Option<f64> {
        self.s().applied_volume.filter(|level| level.is_finite() && (0.0..=1.0).contains(level))
    }

    fn apply_volume_step(&mut self, count: i8) -> Carried {
        let command = Command::VolumeStep { count };
        self.carry_out(&command, &Ready::Nothing, command.chosen_by())
    }

    fn handed(&self) -> Handed {
        let s = self.s();
        Handed::fitted(&s.movable, s.queued, s.full.position, &s.full.context)
    }

    fn has_song(&self) -> bool { self.s().full.now.is_some() }
    fn can_start(&self) -> bool { self.s().can_start.unwrap_or(self.s().accepts_control) }
    fn entry_at(&self, at: usize) -> Option<String> { self.s().ahead.get(at).cloned() }
    fn ahead(&self) -> Vec<String> { self.s().ahead.clone() }
    fn to_come(&self) -> usize { self.s().ahead.len() }

    fn carry_out(&mut self, command: &Command, ready: &Ready, who: Who) -> Carried {
        if self.held_back() {
            return Carried::Refused;
        }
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
    /// C48: `list` is the source list a collection page painted as playing on that player
    /// (its route key): the press is for that list, and lapses with it (P57).
    /// `summary`: the handle of core's summary the surface painted when the gesture began
    /// (rule A); a press with neither a view nor a summary aims at nothing painted.
    HostControl { view: Option<u64>, device: Option<u64>, action: ScreenAction, #[serde(default)] list: Option<String>,
        #[serde(default)] summary: Option<u64> },
    SteerControl { row: Option<u64>, view: Option<u64>, action: ScreenAction, #[serde(default)] list: Option<String>,
        #[serde(default)] summary: Option<u64> },
    HardwareVolume { row: u64, direction: i8, intervals: u32, repeat: bool, key: String },
    #[cfg(test)]
    VolumeKey { row: u64, to: f64, key: String, depends_on: Option<String> },
    Takeover { routing: u64, stale: bool, origin: usize, input: usize },
    /// C48: `list` is the route key of the list the songs were started from, if known.
    Play { row: u64, songs: Vec<String>, start: usize, context: String, #[serde(default)] list: Option<String> },
    PlayHere { peer: Option<PaintedPeer> },
    ContinueHere { press: u64, device: u64 },
    CancelContinue { press: u64 },
    FinishWork { work: u64, found: Vec<String> },
    FinishPull { work: u64, found: Vec<String> },
    LookupBusy { work: u64, pull: bool },
    PrepareMark { mark: u64, previous: Option<String> },
    MarkFinished { mark: u64, written: bool },
    /// One-host mode: "Play on this phone" taken. The local start that follows is deliberate.
    TakeOffer { press: String },
    /// One-host mode: the words for a press that did not get through were seen.
    ClearTrouble,
    /// P84: a song like or unlike made on this phone was confirmed by the music server.
    LikeSettled { id: String },
    /// P85: a playlist write made on this phone was confirmed by the music server.
    PlaylistSettled { #[serde(default)] id: Option<String> },
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum ScreenAction {
    Transport(Press),
    QueueSongs { songs: Vec<String>, next: bool },
    CheckQueue { here: bool },
    TakeHere,
}

#[derive(Deserialize)]
struct PaintedPeer {
    line: LineId,
    place: String,
    device: u64,
}

impl PaintedPeer {
    fn identifies(&self, peer: LivePeer) -> bool {
        self.line == peer.line && PlaceId::from_hex(&self.place) == Some(peer.place)
            && self.device == peer.device.get()
    }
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
    /// One-host mode: the car as the app last saw it (design D2 4.9), raw. Core counts the
    /// five seconds of a disconnect; nothing here does.
    #[serde(default)]
    car: Option<CarSeen>,
    /// One-host mode: the line client's status as last shown (C25), for Settings' line.
    #[serde(default)]
    line_status: Option<String>,
    /// One-host mode: the account was retired (sign-out, another account): what the bridge
    /// kept of the player and its presses is forgotten (review of P28, 4).
    #[serde(default)]
    forget_host: bool,
    /// One-host mode: what happened here since the last turn the bridge ran, in order, as
    /// the app saw it (P34 round 3). Raw facts with times; which press a start belongs to is
    /// decided here (`HostSide::credit`), not in the app.
    #[serde(default)]
    events: Vec<HostEvent>,
    /// One-host mode (P71): the app on screen, its screen lit as well (`presenting`), the
    /// playback service in Android's foreground, and Android refusing the card since the last
    /// turn. Absent: no card decided. (The turn's own pace does not read them.)
    #[serde(default)]
    follow: Option<FollowSeen>,
}

#[derive(Clone, Copy, Deserialize)]
struct FollowSeen {
    visible: bool,
    // (P71 slice B paces the turns by it; slice A's quiet cadence was taken out.)
    #[allow(dead_code)]
    presenting: bool,
    service_foreground: bool,
    #[serde(default)]
    card_failed: bool,
}

pub(crate) use crate::link_contract::HostEvent;

/// Tests (the search): one of the bridge's cures taken away, to show a check bites. (Never
/// made outside tests.)
#[allow(dead_code)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Mutation {
    /// A looked-up start's music is not credited to its own press.
    NoTicketCredit,
    /// A dropped start leaves its press for the next queue.
    DroppedLeavesPress,
    /// A press that started nothing survives the player stopping.
    StopKeepsPress,
    /// A press survives a start or stop core made.
    CoreKeepsPress,
    /// The retired account's activation is not ended.
    NoForget,
    /// A press after a queue was loaded does not take its claim from the loaded tap.
    PressKeepsLoading,
}

/// The time of the first press of the person's here among these (brief P34, R3): a later Next,
/// seek or queue edit never moves the start a first press made.
fn press_time(choices: &[Choice], now_ms: u64) -> Option<u64> {
    choices.iter().filter(|choice| choice.who == Who::Here).find_map(|choice| choice.at_ms).map(|at| at.min(now_ms))
}

/// The line client's status as the app's driver shows it (its `show` effect, snake case).
fn line_status_of(text: &str) -> Option<nexus_core::nexus::client::LineStatus> {
    use nexus_core::nexus::client::LineStatus::*;
    Some(match text {
        "disabled" => Disabled,
        "unsupported" => Unsupported,
        "offline" => Offline,
        "away" => Away,
        "opening" => Opening,
        "ready" => Ready,
        "unavailable" => Unavailable,
        "reopening" => Reopening,
        _ => return None,
    })
}

/// The car's connection as the app last saw it change. `changes` counts every change since
/// the process started, so a connection that came and went between two turns is not lost.
#[derive(Deserialize, Clone, Copy, Default)]
struct CarSeen {
    connected: bool,
    at_ms: u64,
    changes: u64,
}

#[derive(Deserialize)]
struct Choice {
    who: Who,
    what: What,
    /// When a person's press here was made, on the clock that counts through sleep: what
    /// one-host mode times an activation from. (The press's kind is not read: a press here
    /// becomes an activation only if the player then starts.)
    #[serde(default)]
    at_ms: Option<u64>,
}

#[derive(Serialize)]
struct Output {
    effects: Vec<Value>,
    snapshot: Value,
    next_ms: Option<u64>,
    ingress_fault: bool,
    /// The port's contract (`link_contract`): the clauses this turn's events broke (debug builds
    /// fail the turn on them), and how many breaks so far (release: counted).
    #[serde(skip_serializing_if = "Vec::is_empty")]
    contract_broken: Vec<&'static str>,
    #[serde(skip_serializing_if = "is_zero")]
    contract_count: u64,
}

fn is_zero(count: &u64) -> bool {
    *count == 0
}

/// A press's name in its words, as Windows' `host_press_name`.
fn press_name(action: &ScreenAction) -> Option<&'static str> {
    Some(match action {
        ScreenAction::Transport(press) => match press {
            Press::Toggle => "Play/Pause",
            Press::Play(true) => "Play",
            Press::Play(false) => "Pause",
            Press::Next => "Next",
            Press::Previous => "Previous",
            Press::Seek(_) => "Seek",
            // A volume press has its own outcome (the volume steps' notices).
            Press::Volume(_) => return None,
            Press::Remove(_) => "Remove from queue",
            Press::Jump(_) => "Play queue entry",
            Press::Move(..) => "Move queue entry",
            Press::Clear(_) => "Clear queue",
            Press::Shuffle => "Shuffle",
            Press::Repeat => "Repeat",
        },
        ScreenAction::QueueSongs { .. } => "Add to queue",
        // A queue lookup is not a press; a take here has its own outcome (the offer's).
        ScreenAction::CheckQueue { .. } | ScreenAction::TakeHere => return None,
    })
}

/// The words for a press that ended unannounced (Windows' `HostPresses::settle`).
fn press_not_sent(name: &str, target: Option<&str>, reason: PressRefusalReason) -> String {
    let why = match reason {
        PressRefusalReason::SelectionChanged => "The host or its connection changed. ",
        PressRefusalReason::Expired => "The request timed out. ",
        PressRefusalReason::ViewUnavailable => "The player information wasn\u{2019}t available. ",
        _ => "",
    };
    let to = target.map_or_else(String::new, |target| format!(" to {target}"));
    format!("{name} wasn\u{2019}t sent{to}. {why}Check Connect and try again.")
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

/// One-host mode: the same table, filled from core's routing (design D2 4.6, 3.1). The app's
/// own presses go where core says: a start to the host or here, a control to the host, here,
/// or nowhere while the view is held. The notification, the lock screen, a headset and the
/// other system callers act on the phone's own player, as today. A view the app already
/// knows is stale disables the controls and starts a tapped song here.
fn host_actions(device: &LiveDevice, stale: bool, offer: bool) -> [[u8; INPUTS.len()]; ORIGINS.len()] {
    // The offer taken: until its start here has happened, the app's own presses play here
    // (review MUST 2: the other device is still the shown host meanwhile).
    if offer {
        return [[0; INPUTS.len()]; ORIGINS.len()];
    }
    // In the car every press acts here: there is no host's view to have gone stale (4.9).
    let stale = stale && !device.host_rule().is_some_and(|rule| rule.in_car());
    let song = device.host_route(HostPressed::Song);
    let transport = device.host_route(HostPressed::Transport);
    ORIGINS.map(|origin| INPUTS.map(|input| {
        let start = matches!(input, PhoneInput::Start | PhoneInput::ResumeProbe);
        match (origin, start) {
            (PhoneOrigin::App, true) if !stale && matches!(song, Some(Route::Host(_))) => 2,
            (PhoneOrigin::App, false) if stale => 4,
            (PhoneOrigin::App, false) => match transport {
                Some(Route::Host(_)) => 1,
                Some(Route::Disabled) => 4,
                _ => 0,
            },
            _ => 0,
        }
    }))
}

struct RemotePreview {
    peer: LivePeer,
    /// The player version the push was for: the version its player facts are painted for.
    against: Against,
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
        // P79b B2 (the read's NOTE 1): and only in that queue still. A push of another queue (its
        // queue number not the Full's: a new list started there) gives no song from the old one,
        // even of the same title and artist: a copy of it under another id (another album) is
        // never taken for the song on screen. The heart then likes nothing and says so.
        let same_queue = state.against.queue_number == before.queue_number;
        let mut matching = full.now.iter().chain(&full.queue)
            .filter(|song| same_queue && song.title == state.title && song.artist == state.artist);
        let entry = matching.next()
            .filter(|first| matching.all(|other| other.id == first.id));
        let song = entry.map_or_else(
            || json!({"title": state.title, "artist": state.artist}),
            |entry| json!(entry),
        );
        Some(Self { peer, against: state.against, order, until_ms: now_ms.saturating_add(5_000), song })
    }
}

struct ContinueMove {
    press: u64,
    nonce: Nonce,
    cancelled: bool,
}

/// How long after "Play on this phone" is taken its local start counts as that choice (a
/// tapped list is looked up first).
const OFFER_TAKEN_MS: u64 = 10_000;

#[derive(Clone, Copy)]
struct HostFacts {
    queue_number: u64,
    playing: bool,
    has_song: bool,
}

/// One-host mode's own bookkeeping beside the device (design D2 4.1, 4.4). What is decided
/// is core's; this only turns the player's facts into the rule's inputs.
#[derive(Default)]
struct HostSide {
    /// The player as the last turn left it: what a change is measured from.
    last: Option<HostFacts>,
    /// "Play on this phone" taken then: core has made its deliberate activation, and the
    /// local start that follows is that one, not another.
    offer_taken: Option<u64>,
    /// The activation the writer was last fenced for: once per stop, however often the player
    /// refuses it.
    fenced: Option<Act>,
    /// The car as last handed to core: connected, and the app's count of changes then.
    car: Option<(bool, u64)>,
    /// R3's bookkeeping (round 3): the latest press here since the player last started or
    /// stopped; the starts asked for and being looked up (ticket, tap); the press of the one
    /// whose queue was just handed to the player.
    last_press: Option<u64>,
    asked: VecDeque<(u64, u64)>,
    loading: Option<u64>,
    /// The port's contract, as the bridge has been told the events (round 4).
    contract: crate::link_contract::Contract,
}

/// How many looked-up starts are remembered at once (each is soon loaded or dropped).
const ASKED_KEPT: usize = 8;

impl HostSide {
    /// The events since the last turn, in order: the newest start among them, credited to the
    /// press that made it (None inside: no press of the person's explains it), or None if the
    /// player did not start.
    ///
    /// - A looked-up start's music is timed from its own tap, when its queue is handed over and
    ///   then plays; a start that came to nothing leaves nothing behind, and the tap that asked
    ///   for it is not "the latest press" for anything else.
    /// - Any other start is the latest press since the player last started or stopped (the
    ///   press that set it going: a Next or a seek before it, while stopped, is overtaken by it).
    /// - A start or stop of core's, and the player stopping, leave no press to credit later.
    fn credit(&mut self, events: &[HostEvent], mutation: Option<Mutation>) -> Option<Option<u64>> {
        let mut start = None;
        for event in events {
            match *event {
                // A press after a looked-up queue was handed over is newer than its tap: the
                // queue, if it starts now, is this press's (round 2 had it; review of round 3, 3).
                HostEvent::Press { at_ms } => {
                    self.last_press = Some(at_ms);
                    if mutation != Some(Mutation::PressKeepsLoading) {
                        self.loading = None;
                    }
                }
                HostEvent::Asked { ticket, at_ms, .. } => {
                    // The press that asked for it is credited through its ticket only: the
                    // old queue going on meanwhile (a call ending) is not that tap's doing.
                    self.last_press = None;
                    self.asked.retain(|(asked, _)| *asked != ticket);
                    self.asked.push_back((ticket, at_ms));
                    if self.asked.len() > ASKED_KEPT {
                        self.asked.pop_front();
                    }
                }
                HostEvent::Loaded { ticket } => {
                    let at = self.asked.iter().find(|(asked, _)| *asked == ticket).map(|(_, at)| *at);
                    self.asked.retain(|(asked, _)| *asked != ticket);
                    if mutation != Some(Mutation::NoTicketCredit) {
                        self.loading = at;
                    }
                }
                HostEvent::Dropped { ticket } => {
                    if mutation == Some(Mutation::DroppedLeavesPress) {
                        self.loading = self.asked.iter().find(|(asked, _)| *asked == ticket).map(|(_, at)| *at);
                    }
                    self.asked.retain(|(asked, _)| *asked != ticket);
                }
                // A new reporter: the old one's requests died with its service; their taps
                // time nothing (round 5, LATER 3b).
                HostEvent::Attached {} => {
                    self.asked.clear();
                    self.loading = None;
                }
                HostEvent::Went { by_core: true, .. } => {
                    if mutation != Some(Mutation::CoreKeepsPress) {
                        self.last_press = None;
                        self.loading = None;
                    }
                }
                // (A queue handed over and not yet started is the start's whether or not it is
                // another queue: the saved queue a resumption puts back is the same one. A press
                // since, or core's change, has cleared it.)
                HostEvent::Went { going: true, .. } => {
                    let credit = self.loading.take().or(self.last_press);
                    self.last_press = None;
                    self.loading = None;
                    start = Some(credit);
                }
                // (A looked-up start's press stands through the stop its own load makes.)
                HostEvent::Went { going: false, .. } => {
                    if mutation != Some(Mutation::StopKeepsPress) {
                        self.last_press = None;
                    }
                }
            }
        }
        start
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum VolumeStatus { Queued, Sent, Applied, Failed }

/// Terminal results for this phone's hardware keys. Reported means core supplied the words.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
enum VolumeEnd { Applied, Coalesced, Obsolete, Reported, Refused, Expired, Unknown, UnknownReported }


struct VolumeKey {
    peer: LivePeer,
    nonce: Nonce,
    status: VolumeStatus,
}

struct VolumeReading {
    peer: LivePeer,
    level: Option<f64>,
    after: Option<Nonce>,
}

const VOLUME_RECOVERY_MS: u64 = 180_000;

#[derive(Clone, Copy, PartialEq, Eq)]
struct VolumeDevice {
    account_generation: u64,
    device: DeviceId,
}

impl From<LivePeer> for VolumeDevice {
    fn from(peer: LivePeer) -> Self {
        Self { account_generation: peer.line.account_generation, device: peer.device }
    }
}

struct VolumeRecovery {
    device: VolumeDevice,
    until_ms: u64,
}

pub(crate) struct Phone {
    device: LiveDevice,
    volume_key: Option<VolumeKey>,
    #[cfg(test)]
    volume_key_discarded: Option<Nonce>,
    volume_reading: Option<VolumeReading>,
    volume_steps: BTreeMap<Nonce, (LivePeer, u64)>,
    volume_steps_ended: Vec<(Nonce, u64, VolumeEnd)>,
    legacy_keys: LegacyKeys,
    legacy_in_flight: BTreeMap<Nonce, PendingKeys>,
    volume_feedback: Option<(u64, Option<f64>)>,
    volume_unknown: Option<VolumeDevice>,
    volume_recovery: Option<VolumeRecovery>,
    volume_recovered: Option<LivePeer>,
    volume_shown: Option<(VolumeDevice, Option<i32>)>,
    volume_expired: usize,
    volume_expiry_shown: bool,
    preview: Option<RemotePreview>,
    /// Core's display of the shown player while its Full catches up (a notice or a command
    /// answer's Brief moved it on), as last painted: presses on that painting quote it.
    shown_summary: Option<SteeringSummary>,
    /// P74: the clock as the players last drew it for a view (its peer and version), and the
    /// clock held while core's summary of that very entry is painted over it: from when that
    /// summary was first painted, the position then, and whether it runs.
    drawn_clock: Option<(LivePeer, Against, u64)>,
    held_clock: Option<(LivePeer, Against, u64, u64)>,
    /// P74 R8: a seek pressed here on the followed (or steered) player, handed to core: the bar
    /// shows where the person let go until that player's next Full, or a sound status for a
    /// version after the one the seek was made on, says better. Never the position from before.
    seek_hold: Option<SeekHold>,
    /// P74 third round (T2): a seek let go on that player while `seek_hold` still waits, on a view
    /// core counts as older (the PC has answered the first "done", its Full not yet come). Core
    /// would refuse it as for an older view; it is kept here instead, the newest only, and sent
    /// against the first seek's Full when that comes, on the same song alone. It goes with the hold.
    seek_wanted: Option<SeekWanted>,
    /// P79: the seeks let go here on that player whose Full has come with nothing else moved: the
    /// version the first of them was let go on, and the Full the last brought. A drag begun on any
    /// view between them is on what the person saw, moved only by their own seeks.
    seek_settled: Option<SeekSettled>,
    /// P79b: the seeks let go here on that player since the run began (a seek with no hold or
    /// settled run before it), by nonce, and the versions the player's "done" for each of them
    /// said it made. Only these are this phone's own: a version is never taken as its own by
    /// counting (the read's S1: a choice made at the PC in the same moment fills the same slot).
    seek_run: Option<SeekRun>,
    /// P79: the entry the seek bar belongs to, as a number the app keys the bar on (a drag lives as
    /// long as it): that player, its queue and its song, and the number. A Full of the same entry
    /// (after a seek, a Pause, a minute) keeps it; another song, queue or player, or a Next or
    /// Previous pressed here, moves it. (Not the PC's generation: that moves for every command it
    /// carries out, this phone's own seek too, and threw away a second drag in progress: X18 B3.)
    bar_entry: (Option<(LivePeer, u64, Option<String>)>, u64),
    /// P79: another entry was painted as a preview (the bridge's "another entry": core's summary
    /// of a song that is not the painted Full's, even the same song after a Next or its end):
    /// the next Full is another entry for the bar.
    bar_entry_previewed: bool,
    /// P74 R11: a Next or Previous pressed here, handed to core, and the version it was pressed
    /// on. A summary of that player newer than it is another entry, even of the same song (core's
    /// summary names the song, not its place in the queue). P79b B3: with the press's nonce; its
    /// refusal ends it (`press_effects_for`).
    entry_moved: Option<(LivePeer, Against, Nonce)>,
    /// P74 (F16 M6): this phone's player as the last turn saw it (sound wanted, and its queue),
    /// for the start that makes a take's "nothing was moved" untrue (`plays_here` below).
    player_seen: Option<(bool, u64)>,
    /// The summaries painted, by handle: a press quotes the one its surface showed when the
    /// gesture began, never the bridge's latest (P64 closing round, rule A).
    summaries: Slots<SteeringSummary>,
    /// Each press of the person's still owed an outcome, with its name and where it went: a
    /// refusal core does not announce is given words here, as Windows' `HostPresses` (rule B).
    presses: VecDeque<(Nonce, &'static str, Option<String>)>,
    /// The press this call made (its own plain notice already says what became of it).
    calling_press: Option<Nonce>,
    /// Set when the bridge itself refused the press this call made (nothing to hand core):
    /// its note in `presses` is dropped at once, as core will never settle it.
    refused_here: std::cell::Cell<bool>,
    continuing: Option<ContinueMove>,
    continue_result: Option<(u64, &'static str)>,
    rows: Slots<LivePeer>,
    views: Slots<RemoteView>,
    work: Slots<AskId>,
    pulls: Slots<AskId>,
    marks: BTreeMap<u64, MarkRequest>,
    incoming_mark: Option<(MarkKey, LivePeer)>,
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
    /// C48: the sound status last seen on a turn, and since when (`sound_wake`).
    sound_seen: Option<(Option<SoundStatus>, u64)>,
    /// One-host mode (the app's switch on); None is today's steer device.
    host: Option<HostSide>,
    /// One-host mode: the offer just taken, for the app to play.
    offer: Option<nexus_core::link::device::OfferTaken>,
    /// One-host mode (P71): the follower card's hold, and the line client's status last given.
    follow_hold: follow_hold::FollowHold,
    follow_line: Option<nexus_core::nexus::client::LineStatus>,
    /// P84/P85: coalesce and pace outgoing like and playlist hints after server confirmation.
    like_outbox: nexus_core::likes::LikeOutbox,
    playlist_outbox: nexus_core::own_lists::PlaylistOutbox,
    /// Tests (the search): a move to this phone carried out on the next turn, as a carried
    /// `adopt` (or a paused one) makes core's own activation inside the turn.
    #[cfg(test)]
    test_adopt: Option<bool>,
    /// Tests (the search): the line client's claim record, as (account generation, line
    /// generation, activation) of the reports sent; None reads the machine's own.
    #[cfg(test)]
    test_claims: Option<BTreeMap<(u64, u64, u64), u64>>,
    /// Tests (the search): a cure taken away.
    #[cfg(test)]
    pub(crate) test_mutation: Option<Mutation>,
}

impl Phone {
    /// `one_host`: the run's seed with the app's switch on; None builds today's steer device.
    pub(crate) fn new(one_host: Option<u64>) -> Self {
        let mut device = one_host.map_or_else(|| LiveDevice::new(Here::Phone), |seed| LiveDevice::one_host(Here::Phone, seed));
        if one_host.is_none() {
            device.enable_volume_steps();
        }
        // C48: the player facts, served for this phone's player and offered for the one it
        // shows. Core keeps released peers' bytes as they were.
        device.enable_applied_song();
        device.enable_applied_sound();
        device.enable_applied_list();
        device.enable_applied_mute();
        Self {
            device,
            host: one_host.map(|_| HostSide::default()),
            volume_key: None,
            #[cfg(test)]
            volume_key_discarded: None,
            volume_reading: None,
            volume_steps: BTreeMap::new(),
            volume_steps_ended: Vec::new(),
            legacy_keys: LegacyKeys::default(),
            legacy_in_flight: BTreeMap::new(),
            volume_feedback: None,
            volume_unknown: None,
            volume_recovery: None,
            volume_recovered: None,
            volume_shown: None,
            volume_expired: 0,
            volume_expiry_shown: false,
            offer: None,
            follow_hold: follow_hold::FollowHold::default(),
            follow_line: None,
            like_outbox: nexus_core::likes::LikeOutbox::default(),
            playlist_outbox: nexus_core::own_lists::PlaylistOutbox::default(),
            #[cfg(test)]
            test_adopt: None,
            #[cfg(test)]
            test_claims: None,
            #[cfg(test)]
            test_mutation: None,
            preview: None,
            shown_summary: None,
            drawn_clock: None,
            held_clock: None,
            seek_hold: None,
            seek_wanted: None,
            seek_settled: None,
            seek_run: None,
            bar_entry: (None, 0),
            bar_entry_previewed: false,
            entry_moved: None,
            player_seen: None,
            summaries: Slots { next: 0, values: BTreeMap::new() },
            presses: VecDeque::new(),
            calling_press: None,
            refused_here: std::cell::Cell::new(false),
            continuing: None,
            continue_result: None,
            rows: Slots { next: 0, values: BTreeMap::new() },
            views: Slots { next: 0, values: BTreeMap::new() },
            work: Slots { next: 0, values: BTreeMap::new() },
            pulls: Slots { next: 0, values: BTreeMap::new() },
            marks: BTreeMap::new(),
            incoming_mark: None,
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
            sound_seen: None,
        }
    }

    #[cfg(test)]
    fn turn(&mut self, input: Input, apply: &dyn Fn(&Command, &Ready, Who, u64, bool, bool) -> Option<ApplyResult>, fence: &dyn Fn(Act, bool)) -> Output {
        self.turn_with_player_read(input, apply, fence, &|| None)
    }

    #[cfg(test)]
    fn turn_with_player_read(
        &mut self, input: Input,
        apply: &dyn Fn(&Command, &Ready, Who, u64, bool, bool) -> Option<ApplyResult>,
        fence: &dyn Fn(Act, bool), read: &dyn Fn() -> Option<PlayerState>,
    ) -> Output {
        self.turn_with_reply_read(input, &|command, ready, who, revision, claim, continuing, _|
            apply(command, ready, who, revision, claim, continuing), fence, read, &|_| {})
    }

    fn volume_effects(&mut self, effects: &[LiveEffect]) {
        let Some(key) = self.volume_key.as_mut() else { return; };
        let matches_key = |id: &AskId| id.peer == key.peer && id.nonce == key.nonce;
        for effect in effects {
            if matches!(key.status, VolumeStatus::Applied | VolumeStatus::Failed) {
                break;
            }
            match effect {
                LiveEffect::Send { line, peer, .. } if *line == key.peer.line && peer.to == key.peer.place
                    && peer.nonce == key.nonce && peer.kind == PeerKind::Ask => key.status = VolumeStatus::Sent,
                LiveEffect::Answered { id, answer: Some(answer) } if matches_key(id) => {
                    key.status = match answer {
                        LiveAnswer::Changed | LiveAnswer::Done | LiveAnswer::AlreadySo => VolumeStatus::Applied,
                        _ => VolumeStatus::Failed,
                    };
                }
                LiveEffect::Unknown(id) | LiveEffect::NotDelivered(id) if matches_key(id) => {
                    key.status = VolumeStatus::Failed;
                }
                LiveEffect::PressRefused { peer, line, nonce, .. } if *nonce == key.nonce
                    && peer.is_none_or(|peer| peer == key.peer)
                    && line.is_none_or(|line| line == key.peer.line) => key.status = VolumeStatus::Failed,
                LiveEffect::PressRoutedHere { nonce } if *nonce == key.nonce => key.status = VolumeStatus::Failed,
                LiveEffect::PressOutcomesLost => key.status = VolumeStatus::Failed,
                _ => {}
            }
        }
    }

    fn end_hardware_volume(&mut self, key: HardwareKey, outcome: VolumeEnd) {
        self.volume_steps_ended.push((key.nonce, key.row, outcome));
    }

    fn end_legacy_run(&mut self, pending: PendingKeys, outcome: VolumeEnd) {
        for key in pending.keys {
            self.end_hardware_volume(key, outcome);
        }
    }

    fn hardware_step(&mut self, peer: LivePeer, key: HardwareKey, turn: &mut LiveTurn<'_>) -> Vec<LiveEffect> {
        if self.volume_steps.is_empty() {
            self.volume_expiry_shown = false;
        }
        let device = VolumeDevice::from(peer);
        if self.volume_shown.is_none_or(|(shown, _)| shown != device) {
            self.volume_shown = Some((device, None));
        }
        self.volume_steps.insert(key.nonce, (peer, key.row));
        let effects = self.device.step_volume(key.direction, key.nonce, turn);
        self.press_effects_for(effects, Some((key.nonce, false)))
    }

    fn legacy_level(&mut self, peer: LivePeer, turn: &LiveTurn<'_>) -> Option<f64> {
        let reading = self.volume_reading.as_ref().filter(|reading| reading.peer == peer);
        let after = reading.and_then(|reading| reading.after);
        let level = if let Some((level, can_set)) = self.device.steering_volume(turn.now_ms, turn.authorized) {
            can_set.then_some(level)
        } else if let Some(reading) = reading {
            reading.level
        } else {
            self.device.view(turn.now_ms, turn.authorized)
                .filter(|view| view.peer == peer && view.can_set_volume)
                .map(|view| view.player.full.volume)
        };
        let status = self.volume_key.as_ref().filter(|key| key.peer == peer)
            .map(|key| (key.nonce, key.status));
        let (base, superseded) = self.legacy_keys.reading(peer, level?, after, status, turn.now_ms);
        if let Some(keys) = superseded {
            self.end_legacy_run(keys, VolumeEnd::Obsolete);
        }
        Some(base)
    }

    fn flush_legacy_keys(&mut self, turn: &mut LiveTurn<'_>) -> Vec<LiveEffect> {
        let Some(peer) = self.legacy_keys.pending.as_ref().map(|pending| pending.peer) else {
            return Vec::new();
        };
        if self.device.selected_peer() != Some(peer) || !(turn.authorized)(peer, turn.now_ms)
            || self.device.host_route(HostPressed::Transport) == Some(Route::Disabled)
        {
            let keys = self.legacy_keys.forget().unwrap();
            self.end_legacy_run(keys, VolumeEnd::Obsolete);
            return Vec::new();
        }
        if self.device.volume_steps_ready(turn.now_ms, turn.authorized) {
            let keys = self.legacy_keys.forget().unwrap();
            let mut out = Vec::new();
            for key in keys.keys {
                out.extend(self.hardware_step(peer, key, turn));
            }
            return out;
        }
        if self.legacy_keys.deadline().is_some_and(|at| turn.now_ms < at) {
            return Vec::new();
        }
        let base = self.legacy_level(peer, turn);
        let Some(keys) = self.legacy_keys.pending.take() else { return Vec::new(); };
        if base.is_none() {
            self.end_legacy_run(keys, VolumeEnd::Obsolete);
            return Vec::new();
        }
        if base == Some(keys.level) {
            self.end_legacy_run(keys, VolumeEnd::Coalesced);
            return Vec::new();
        }
        let nonce = keys.keys[0].nonce;
        let level = keys.level;
        self.legacy_keys.sent(peer, nonce, level, turn.now_ms);
        self.legacy_in_flight.insert(nonce, keys);
        self.volume_key = Some(VolumeKey { peer, nonce, status: VolumeStatus::Queued });
        let effects = self.device.press_on_player(None, Press::Volume(level), nonce, turn);
        self.press_effects_for(effects, Some((nonce, true)))
    }

    fn hardware_volume(&mut self, key: HardwareKey, repeat: bool, turn: &mut LiveTurn<'_>) -> Vec<LiveEffect> {
        let Some(&peer) = self.rows.get(key.row).filter(|peer| Some(**peer) == self.device.selected_peer()
            && (turn.authorized)(**peer, turn.now_ms)) else {
            self.end_hardware_volume(key, VolumeEnd::Obsolete);
            return Vec::new();
        };
        if ![-1, 1].contains(&key.direction) || self.device.host_route(HostPressed::Transport) == Some(Route::Disabled) {
            self.end_hardware_volume(key, VolumeEnd::Obsolete);
            return Vec::new();
        }
        if self.device.volume_steps_ready(turn.now_ms, turn.authorized) {
            self.volume_feedback = Some((key.row, None));
            return self.hardware_step(peer, key, turn);
        }
        let Some(base) = self.legacy_level(peer, turn).filter(|_| key.intervals != 0) else {
            self.end_hardware_volume(key, VolumeEnd::Obsolete);
            return Vec::new();
        };
        let (level, cancelled) = self.legacy_keys.push(peer, key, repeat, base);
        if let Some(keys) = cancelled {
            self.end_legacy_run(keys, VolumeEnd::Coalesced);
        }
        if self.legacy_keys.pending.as_ref().and_then(|run| run.keys.last()).is_none_or(|pending| pending.nonce != key.nonce) {
            self.end_hardware_volume(key, VolumeEnd::Coalesced);
        }
        self.volume_feedback = Some((key.row, Some(level)));
        self.flush_legacy_keys(turn)
    }

    fn settle_volume_step(&mut self, effect: &LiveEffect, refusal_notice: bool) {
        // Closing a line can itself settle an unanswered step as Unknown.
        let selected_device = self.device.selected_peer().map(VolumeDevice::from)
            .or_else(|| self.volume_shown.map(|(device, _)| device));
        let (nonce, peer, line, result) = match effect {
            LiveEffect::Answered { id, answer: Some(answer) } => {
                let result = match answer {
                    LiveAnswer::Changed | LiveAnswer::Done | LiveAnswer::AlreadySo => VolumeEnd::Applied,
                    LiveAnswer::Refused(_) => VolumeEnd::Reported,
                    LiveAnswer::Added(_) => VolumeEnd::Refused,
                };
                (id.nonce, Some(id.peer), Some(id.peer.line), result)
            }
            LiveEffect::NotDelivered(id) => (id.nonce, Some(id.peer), Some(id.peer.line), VolumeEnd::Reported),
            // Core's sent volume commands have a named notice alongside their timeout outcome.
            LiveEffect::Unknown(id) => (id.nonce, Some(id.peer), Some(id.peer.line), VolumeEnd::UnknownReported),
            LiveEffect::PressRefused { peer, line, nonce, reason, .. } => {
                use PressRefusalReason::*;
                let result = match (reason, refusal_notice) {
                    (_, true) => VolumeEnd::Reported,
                    (LetGo | SelectionChanged | NoSelection, false) => VolumeEnd::Obsolete,
                    (Expired, false) => VolumeEnd::Expired,
                    (QueueFull | OlderView | ViewUnavailable | NoVolumePermission | Superseded
                    | EarlierRefused | RouteUnavailable | AlreadySelected | IncompatiblePeer
                    | RemoteStartUnavailable | InvalidInput | NoLocalPlayback | LocalBusy | RemoteBusy
                    | HandoverStarted | RequestLimit, false) => VolumeEnd::Refused,
                };
                (*nonce, *peer, *line, result)
            }
            LiveEffect::PressRoutedHere { nonce } => (*nonce, None, None, VolumeEnd::Refused),
            LiveEffect::PressOutcomesLost => {
                for (nonce, (peer, row)) in std::mem::take(&mut self.volume_steps) {
                    if selected_device == Some(peer.into()) {
                        self.volume_unknown = Some(peer.into());
                    }
                    self.volume_steps_ended.push((nonce, row, VolumeEnd::Unknown));
                }
                for (_, pending) in std::mem::take(&mut self.legacy_in_flight) {
                    self.end_legacy_run(pending, VolumeEnd::Unknown);
                }
                return;
            }
            _ => return,
        };
        if let Some(&(_, row)) = self.volume_steps.get(&nonce).filter(|(pending, _)|
            peer.is_none_or(|peer| peer == *pending) && line.is_none_or(|line| line == pending.line))
        {
            let (pending, _) = self.volume_steps.remove(&nonce).unwrap();
            if result == VolumeEnd::UnknownReported && selected_device == Some(pending.into()) {
                self.volume_unknown = Some(pending.into());
            }
            if result == VolumeEnd::Expired {
                self.volume_expired += 1;
            }
            self.volume_steps_ended.push((nonce, row, result));
        } else if self.legacy_in_flight.get(&nonce).is_some_and(|pending|
            peer.is_none_or(|peer| peer == pending.peer) && line.is_none_or(|line| line == pending.peer.line))
        {
            let pending = self.legacy_in_flight.remove(&nonce).unwrap();
            if result == VolumeEnd::Expired {
                self.volume_expired += 1;
            }
            self.end_legacy_run(pending, result);
        }
    }

    /// Settle each input's ordinary receipts and drained outcomes before the next input
    /// can replace a key or publish a Full. A drain also belongs to calls with no effects.
    fn press_effects(&mut self, effects: Vec<LiveEffect>) -> Vec<LiveEffect> {
        self.press_effects_for(effects, None)
    }

    fn press_effects_for(&mut self, effects: Vec<LiveEffect>, volume_press: Option<(Nonce, bool)>) -> Vec<LiveEffect> {
        let outcomes = self.device.take_press_outcomes();
        let mut effects = effects;
        let said = self.settle_presses(&effects, &outcomes);
        effects.extend(said);
        self.volume_effects(&effects);
        self.volume_effects(&outcomes);
        let plain_notice = effects.iter().any(|effect| matches!(effect, LiveEffect::Say(words) if !words.is_empty()));
        let has_notice = plain_notice || effects.iter().any(|effect|
            matches!(effect, LiveEffect::ScopedRefusal(refusal) if !refusal.said.words.is_empty()));
        for effect in effects.iter().chain(&outcomes) {
            // P79b B3 (the read's NOTE 3): a Next or Previous pressed here that was refused (by core,
            // or by the player without moving) moved no entry: the bar's entry does not change
            // because of it, and a later summary or Full of the same song is not taken as another.
            let refused = match effect {
                LiveEffect::PressRefused { nonce, .. } => Some(*nonce),
                LiveEffect::Answered { id, answer: Some(LiveAnswer::Refused(_)) } => Some(id.nonce),
                _ => None,
            };
            if refused.is_some() && self.entry_moved.is_some_and(|(_, _, nonce)| Some(nonce) == refused) {
                self.entry_moved = None;
            }
            let refusal_notice = match effect {
                LiveEffect::PressRefused { nonce, reason, announced, .. } => {
                    use PressRefusalReason::*;
                    // These immediate helpers issue a plain notice without setting `announced`.
                    // Count it only for the key that made this call, before another key or
                    // incoming receipt can add its own notice. An absolute press can also
                    // lose its selection here; the step helper makes that refusal quietly.
                    (*announced && has_notice) || plain_notice && volume_press.is_some_and(|(press, absolute)|
                        press == *nonce && (*reason == QueueFull || absolute && matches!(reason, SelectionChanged | NoSelection)))
                }
                _ => false,
            };
            self.settle_volume_step(effect, refusal_notice);
            match effect {
                LiveEffect::VolumeApplied { id, level } if self.volume_key.as_ref().is_some_and(|key|
                    key.peer == id.peer && key.nonce == id.nonce && key.status == VolumeStatus::Applied) => {
                    self.volume_reading = Some(VolumeReading { peer: id.peer, level: Some(*level), after: Some(id.nonce) });
                }
                LiveEffect::ContinueSaved(id) => self.finish_continue(id.nonce, "pickup"),
                LiveEffect::Continued(id) => self.finish_continue(id.nonce, "moved"),
                LiveEffect::PressRefused { nonce, .. } => {
                    // (A seek core refused shows where the player is, not where it was let go.)
                    if self.seek_hold.is_some_and(|hold| hold.nonce == *nonce) {
                        self.seek_hold = None;
                    }
                    self.finish_continue(*nonce, "declined")
                }
                // P74b: and a seek sent from waiting that the player itself refused ("changed"): it
                // was sent against the Full that ended the first's hold, so no newer Full follows to
                // end its own, and the bar stood at the refused place. (A chained seek's hold, which
                // replaced the first's, is left as it was: NOTE 1, parked.)
                LiveEffect::Answered { id, answer: Some(LiveAnswer::Refused(_)) }
                    if self.seek_hold.is_some_and(|hold| hold.from_waiting && hold.nonce == id.nonce) => self.seek_hold = None,
                LiveEffect::PressRoutedHere { nonce } => self.finish_continue(*nonce, "pickup"),
                LiveEffect::PressOutcomesLost => {
                    if let Some(moving) = self.continuing.as_mut().filter(|moving| !moving.cancelled) {
                        moving.cancelled = true;
                        self.continue_result = Some((moving.press, "declined"));
                    }
                }
                _ => {}
            }
        }
        effects
    }

    /// P79b: a seek sent here to that player, by its nonce: one more of the run (`fresh`: the first
    /// of a new one, or another player's).
    fn seek_sent(&mut self, peer: LivePeer, nonce: Nonce, fresh: bool) {
        if fresh || self.seek_run.as_ref().is_none_or(|run| run.peer != peer) {
            self.seek_run = Some(SeekRun { peer, nonces: Vec::new(), made: Vec::new() });
        }
        if let Some(run) = self.seek_run.as_mut() {
            run.nonces.push(nonce);
            // (A run is a few seeks; a person dragging on and on keeps the latest.)
            if run.nonces.len() > 32 {
                run.nonces.remove(0);
            }
        }
    }

    /// The followed (or steered) player's view as core holds it now.
    fn current_player_view(&self, now_ms: u64, authorized: &dyn Fn(LivePeer, u64) -> bool) -> Option<RemoteView> {
        self.device.view(now_ms, authorized)
            .or_else(|| self.host.is_some().then(|| self.device.host_view(now_ms, authorized).and_then(|host| host.host_player)).flatten())
    }

    /// Note a press of the person's as it is made: its name, and the player it went to.
    fn note_press(&mut self, name: Option<&'static str>, nonce: Option<Nonce>) {
        self.calling_press = None;
        self.refused_here.set(false);
        let (Some(name), Some(nonce)) = (name, nonce) else { return };
        self.calling_press = Some(nonce);
        let target = self.device.steering().map(str::to_owned);
        self.presses.push_back((nonce, name, target));
        while self.presses.len() > 64 {
            self.presses.pop_front();
        }
    }

    /// The bridge's own refusal of the press this call made: it never reached core, so it ends
    /// here, in these words, and its note is dropped (core will never settle it).
    fn refuse_here(&self, words: &str) -> Vec<LiveEffect> {
        self.refused_here.set(true);
        vec![LiveEffect::Say(words.into())]
    }

    /// A press the bridge passed to Kotlin to explain (held host, lapsed list): it never
    /// reached core either.
    fn hand_back(&self, staged: &mut Vec<Value>, note: Value) -> Vec<LiveEffect> {
        self.refused_here.set(true);
        staged.push(note);
        Vec::new()
    }

    /// Rule B on C50's typed outcome (Windows' `HostPresses`): every press the person made ends
    /// in one outcome, read from core's `PressResult` and nowhere else. Core speaks for every
    /// outcome it announces: an answer or a remote refusal, a press not delivered or not
    /// answered (`words::outcome`), and a chain that stops (one message for all of it). The
    /// bridge words only a refusal core marks as not announced, unless it is the person's own
    /// doing (letting go of the device: `LetGo`; a newer press of theirs: `Replaced`), or this
    /// very call already said why.
    fn settle_presses(&mut self, effects: &[LiveEffect], outcomes: &[LiveEffect]) -> Vec<LiveEffect> {
        let plain_notice = effects.iter().any(|effect| matches!(effect, LiveEffect::Say(words) if !words.is_empty())
            || matches!(effect, LiveEffect::ScopedRefusal(refusal) if !refusal.said.words.is_empty()));
        let mut said = Vec::new();
        let take = |presses: &mut VecDeque<(Nonce, &'static str, Option<String>)>, nonce: &Nonce| {
            presses.iter().position(|(noted, _, _)| noted == nonce).and_then(|at| presses.remove(at))
        };
        for result in effects.iter().chain(outcomes).filter_map(PressResult::from_effect) {
            match result {
                PressResult::Refused { nonce, reason: PressFailure::BeforeSend(reason), announced, .. } => {
                    let Some((_, name, target)) = take(&mut self.presses, &nonce) else { continue };
                    let own_notice = plain_notice && self.calling_press == Some(nonce);
                    if announced || own_notice || reason == PressRefusalReason::LetGo {
                        continue;
                    }
                    said.push(LiveEffect::Say(press_not_sent(name, target.as_deref(), reason)));
                }
                PressResult::Refused { nonce, .. } | PressResult::Replaced { nonce } | PressResult::RoutedHere { nonce } => {
                    take(&mut self.presses, &nonce);
                }
                PressResult::CarriedOut { id, .. } | PressResult::ReadAnswered { id }
                | PressResult::NotDelivered { id } | PressResult::Unknown { id } => {
                    take(&mut self.presses, &id.nonce);
                }
                PressResult::OutcomesLost => self.presses.clear(),
            }
        }
        said
    }

    fn drain_press_outcomes(&mut self) {
        self.press_effects(Vec::new());
    }

    fn hear_volume(&mut self, full: Option<FullVolume>, effects: &[LiveEffect], turn: &LiveTurn<'_>) -> bool {
        let Some(full) = full else { return false; };
        if Some(full.id.peer) != self.device.selected_peer()
            || !effects.iter().any(|effect| matches!(effect,
                LiveEffect::Answered { id, answer: None } if *id == full.id))
            || !self.device.view(turn.now_ms, turn.authorized).is_some_and(|view|
                !view.stale && view.against == full.against)
        {
            return false;
        }
        // A correlated Full and command answer are read in ingress order. Other
        // transport projections cannot change the level or its relation to that answer.
        let after = self.volume_key.as_ref().filter(|key| key.peer == full.id.peer && key.status == VolumeStatus::Applied)
            .map(|key| key.nonce);
        self.volume_reading = Some(VolumeReading { peer: full.id.peer, level: full.level, after });
        full.level.is_some()
    }

    fn update_volume_recovery(&mut self, now_ms: u64) {
        if let Some(device) = self.volume_unknown.take() {
            self.volume_recovery = Some(VolumeRecovery { device, until_ms: now_ms.saturating_add(VOLUME_RECOVERY_MS) });
        } else if self.volume_recovery.as_ref().is_some_and(|recovery| now_ms >= recovery.until_ms) {
            self.volume_recovery = None;
        }
    }

    fn displayed_step_volume(&self, peer: LivePeer, turn: &LiveTurn<'_>) -> Option<i32> {
        let level = self.device.steering_volume(turn.now_ms, turn.authorized).map(|(level, _)| level)
            .or_else(|| self.volume_reading.as_ref().filter(|reading| reading.peer == peer)?.level)?;
        Some((level * 100.0).round() as i32)
    }

    fn turn_with_reply_read(
        &mut self, input: Input,
        apply: &dyn Fn(&Command, &Ready, Who, u64, bool, bool, Option<LivePeer>) -> Option<ApplyResult>,
        fence: &dyn Fn(Act, bool), read: &dyn Fn() -> Option<PlayerState>,
        other_host_named: &dyn Fn(u64),
    ) -> Output {
        let Input { machine, now_ms, event, player, nonces, choices, car, line_status, forget_host, mut events, follow } = input;
        let mut contract_broken = Vec::new();
        // C6: with the switch off nothing of the port's events is sent.
        if self.host.is_none() && !events.is_empty() {
            contract_broken.push("C6: events sent with the switch off");
            events.clear();
        }
        if forget_host {
            self.forget_host();
        }
        if let Some(car) = car {
            self.car(car, now_ms);
        }
        if let Some(status) = line_status.as_deref().and_then(line_status_of) {
            self.device.host_line_status(status);
            self.follow_line = Some(status);
        }
        let continuing = matches!(&event, Event::FinishPull { work, .. } if self.continuing_pull(*work));
        let reply_peer = Cell::new(None);
        let steer = self.host.is_none();
        let apply = |command: &Command, ready: &Ready, who, revision, claim| {
            // A judged peer Pause needs its exact line for the Android service hold.
            let peer = reply_peer.get().filter(|_| steer || matches!(command, Command::Pause));
            apply(command, ready, who, revision, claim, continuing && matches!(command, Command::Adopt(_)), peer)
        };
        let presentation = Cell::new(false);
        let audio_start = player.audio_start;
        // P64 audit, MUST 4: a player captured under one account is told only on that
        // account's lines (a sign-out and a sign-in while the app's turn waited: the next
        // account's Ready and asks arrive in this turn); on any other line it is not told.
        let account = player.account;
        let foreign = |line: LineId| account.is_some_and(|account| u64::try_from(account).ok() != Some(line.account_generation));
        let withheld = Cell::new(self.place_kinds.as_ref().is_some_and(|(line, _)| foreign(*line)));
        let mut player = Player::new(player, &apply).presenting(&presentation).withholding(&withheld);
        let authorized = |peer, at| link_authorized(machine, peer, at);
        let mut nonces = nonces.iter().filter_map(|text| Nonce::from_hex(text));
        let mut ways = Ways::default();
        let mut pressed_at = None;
        let act_before = self.device.host_rule().and_then(|rule| rule.act());
        // (An app that sends no events: the first press of the person's here among this
        // turn's choices. It becomes an activation only if the player has started.)
        if events.is_empty() && let Some(at) = press_time(&choices, now_ms) {
            pressed_at = Some(at);
        }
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
        self.drain_press_outcomes();
        let mut effects = Vec::new();
        let mut ingress_fault = false;
        let (mut like_hints, mut playlist_hints) = (Vec::new(), Vec::new());
        match take_link_batch(machine) {
            Ok((inputs, likes, playlists)) => {
                like_hints = likes;
                playlist_hints = playlists;
                for input in inputs {
                // (Judged by the line each input came over: a player of account 1 is not told
                // on account 2's line, and is told again on its own.)
                if let Some(line) = input.line() {
                    withheld.set(foreign(line));
                }
                let mut full = None;
                let was_volume = self.device.steering_volume(now_ms, &authorized).map(|(level, _)| level);
                let received = match input {
                    Ingress::Ready { line, ready } => {
                        self.remember_places(line, &ready.places);
                        self.news.forget();
                        self.told = None;
                        self.telling.clear();
                        self.looked.clear();
                        self.like_outbox.clear();
                        self.playlist_outbox.clear();
                        self.device.ready(line, ready, now_ms)
                    }
                    Ingress::Places { line, places } => {
                        if self.place_kinds.as_ref().is_some_and(|(current, _)| *current == line) {
                            self.remember_places(line, &places);
                        }
                        self.device.places(line, places, now_ms)
                    }
                    Ingress::Dispatch { line, marked, preview, look, volume, done } => {
                        if let Some(done) = done
                            && let Some(run) = self.seek_run.as_mut().filter(|run| run.peer == done.peer && run.nonces.contains(&done.nonce))
                        {
                            run.made.push(done.made);
                        }
                        if let Some((peer, state)) = preview
                            && self.device.selected_peer() == Some(peer) && authorized(peer, now_ms)
                            && let Some(before) = self.views.values.values().rev().find(|view| view.peer == peer)
                            && let Some(next) = RemotePreview::from_push(peer, state, before, now_ms)
                            && self.preview.as_ref().is_none_or(|old| old.peer != peer || next.order > old.order)
                        {
                            self.preview = Some(next);
                        }
                        if look {
                            // (A fresh reading is told only on its own account's line too.)
                            read().filter(|current| !withheld.get() && current.account.is_none_or(|account| u64::try_from(account).ok() == Some(line.account_generation)))
                                .map_or_else(Vec::new, |current| self.receive_steered_look(marked, current, &turn))
                        } else {
                            full = volume;
                            self.device.receive(marked, &mut turn)
                        }
                    },
                    Ingress::Delivery { line, reply } => self.device.delivery_on_turn(line, reply, &turn),
                    Ingress::Cancel { line } => self.close_player_line(line, now_ms),
                    Ingress::SocketLost { line, at_ms } => self.close_player_line(line, at_ms.min(now_ms)),
                    Ingress::Host(heard) => {
                        let previous = self.device.host_rule().map(|rule| rule.authority());
                        self.device.host_heard(heard, now_ms);
                        if let Some(rule) = self.device.host_rule()
                            && let authority @ Authority::Host { device, .. } = rule.authority()
                            && Some(authority) != previous
                            && rule.me().is_some_and(|me| device != me)
                            && let Some(line) = rule.line()
                        {
                            other_host_named(line.account_generation);
                        }
                        Vec::new()
                    }
                };
                let received = self.press_effects(received);
                let read_full = self.hear_volume(full, &received, &turn);
                self.update_volume_recovery(now_ms);
                if let Some(peer) = self.device.selected_peer().filter(|peer|
                    self.volume_recovery.as_ref().is_some_and(|recovery| recovery.device == (*peer).into()))
                {
                    let now_volume = self.device.steering_volume(now_ms, &authorized).map(|(level, _)| level);
                    let measured_answer = received.iter().any(|effect|
                        matches!(effect, LiveEffect::VolumeApplied { id, .. } if id.peer == peer));
                    if read_full || measured_answer || now_volume.is_some() && was_volume != now_volume {
                        self.volume_recovered = Some(peer);
                    }
                }
                effects.extend(received);
                }
            },
            Err(()) => {
                ingress_fault = true;
                self.like_outbox.clear();
                self.playlist_outbox.clear();
                self.device.let_go();
                effects.extend(self.press_effects(Vec::new()));
            }
        }
        // The rest of the turn speaks on the current line.
        withheld.set(self.place_kinds.as_ref().is_some_and(|(line, _)| foreign(*line)));
        let mut staged = Vec::new();
        if !ingress_fault {
            for (line, peer, hint) in like_hints {
                if !foreign(line) && self.place_kinds.as_ref().is_some_and(|(cur, _)| *cur == line) && authorized(peer, now_ms) {
                    let body = match hint {
                        nexus_core::link::message::LikeHint::All => json!({"all": true}),
                        nexus_core::link::message::LikeHint::Songs(ids) => json!({"ids": ids}),
                    };
                    staged.push(json!({"like_hint": body}));
                }
            }
            for (line, peer, hint) in playlist_hints {
                if !foreign(line) && self.place_kinds.as_ref().is_some_and(|(cur, _)| *cur == line) && authorized(peer, now_ms) {
                    let body = match hint { nexus_core::link::message::PlaylistHint::All => json!({"all": true}), nexus_core::link::message::PlaylistHint::Ids(ids) => json!({"ids": ids}) };
                    staged.push(json!({"playlist_hint": body}));
                }
            }
            if let Some(pending) = self.legacy_keys.retain_peer(self.device.selected_peer()) {
                self.end_legacy_run(pending, VolumeEnd::Obsolete);
            }
            let due_keys = self.flush_legacy_keys(&mut turn);
            effects.extend(self.press_effects(due_keys));
            let mut offer_press = None;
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
                // Finish validates identity and applies a command under the ordinary
                // player fence. Its brief command reply can show intended playback.
                // Poll (including an adoption's first-sound check) uses real evidence.
                let finishing_work = matches!(event, Event::FinishWork { .. });
                if steer || finishing_work {
                    reply_peer.set(match &event {
                        Event::FinishWork { work, .. } => self.work.get(*work).map(|id| id.peer),
                        Event::MarkFinished { mark, .. } => self.marks.get(mark)
                            .map(MarkRequest::key)
                            .and_then(|key| self.incoming_mark.take_if(|(incoming, _)| *incoming == key))
                            .map(|(_, peer)| peer),
                        _ => None,
                    });
                }
                presentation.set(steer && finishing_work);
                // P74 R8, R11: a seek, or a Next or Previous, pressed on a painted player.
                let aimed = match &event {
                    Event::HostControl { view: Some(handle), action: ScreenAction::Transport(press), .. }
                    | Event::SteerControl { view: Some(handle), action: ScreenAction::Transport(press), .. } =>
                        self.views.get(*handle).map(|view| (view.peer, view.against, *press)),
                    _ => None,
                };
                // P74 third round (T2): a seek let go on a view core counts as older, while a seek
                // let go here still waits on that player: kept (the newest), its place shown, and
                // sent when the first's Full has come (below), not refused as for an older view.
                // P79: a view is older when core now knows a newer version of that player, or counts the
                // version it shows as out of date (a "done" has come): a view kept by a handle is as it
                // was painted, so a drag begun before "done" quotes a view stored as current.
                let seek_here = !steer && matches!(&event, Event::HostControl { view: Some(_), action: ScreenAction::Transport(Press::Seek(_)), .. });
                let followed = if seek_here { self.current_player_view(now_ms, &authorized) } else { None };
                let older = |view: &RemoteView| view.stale || followed.as_ref().is_some_and(|now| now.peer == view.peer
                    && (now.stale || version_order(now.against) > version_order(view.against)));
                let wanted = match &event {
                    Event::HostControl { view: Some(handle), action: ScreenAction::Transport(Press::Seek(to)), .. } if !steer =>
                        self.views.get(*handle)
                            .filter(|view| older(view) && self.seek_hold.as_ref().is_some_and(|hold| hold.peer == view.peer))
                            .and_then(|view| self.seek_hold.map(|hold| (view, hold)))
                            .map(|(view, hold)| {
                                SeekWanted {
                                    peer: view.peer, to: *to, song: view.player.full.now.as_ref().map(|entry| entry.id.clone()),
                                    queue_number: view.against.queue_number, at_ms: now_ms,
                                    // (Where the bar goes back to if it is dropped: the seek that holds.)
                                    held_ms: self.seek_wanted.as_ref().filter(|older| older.peer == view.peer).map_or(hold.to_ms, |older| older.held_ms),
                                    pressed_since: false,
                                }
                            }),
                    _ => None,
                };
                // P79: a seek let go on an older view of that player after the seeks let go here before
                // it have been carried out and their Full has come (the hold over): a drag begun before
                // that Full, let go after it. If nothing but this phone's own seeks has moved that
                // player since the view the drag began on, and it still plays that entry, the seek
                // goes now, against that Full: the last seek let go wins. (Else core refuses it, as
                // for any older view, and says so: the PC's own choice wins.)
                let resumed = match &event {
                    Event::HostControl { view: Some(handle), action: ScreenAction::Transport(Press::Seek(to)), .. } if !steer && wanted.is_none() =>
                        self.views.get(*handle).filter(|view| older(view)).and_then(|view| {
                            let settled = self.seek_settled.filter(|settled| settled.peer == view.peer)?;
                            let now = followed.as_ref().filter(|now| now.peer == view.peer && !now.stale)?;
                            let same_entry = now.player.full.now.as_ref().map(|entry| &entry.id) == view.player.full.now.as_ref().map(|entry| &entry.id)
                                && now.against.queue_number == view.against.queue_number;
                            let ours = (now.against.at.generation, now.against.queue_number) == (settled.to.at.generation, settled.to.queue_number)
                                && version_order(view.against) >= version_order(settled.from)
                                && version_order(view.against) <= version_order(now.against);
                            let held = self.seek_hold.is_some_and(|hold| hold.peer == view.peer);
                            (same_entry && ours && !held).then(|| (now.clone(), *to, settled))
                        }),
                    _ => None,
                };
                // P74b F1: anything else pressed here on a player meanwhile: a newer version of it
                // may be this phone's own doing, so it is not taken as the PC's choice.
                if wanted.is_none() && presses_a_player(&event) && let Some(waiting) = self.seek_wanted.as_mut() {
                    waiting.pressed_since = true;
                }
                let resumed_sent = resumed.is_some();
                let acted = if let Some(wanted) = wanted {
                    if let Some(hold) = self.seek_hold.as_mut() {
                        hold.to_ms = (wanted.to.max(0.0) * 1000.0) as u64;
                    }
                    self.seek_wanted = Some(wanted);
                    Vec::new()
                } else if let Some((full, to, settled)) = resumed {
                    let press = Press::Seek(to);
                    let nonce = nonces.next();
                    self.note_press(press_name(&ScreenAction::Transport(press)), nonce);
                    match nonce {
                        Some(nonce) => {
                            let acted = self.device.press_on_player(Some(&full), press, nonce, &mut turn);
                            let refused = self.refused_here.get() || acted.iter().any(|effect| matches!(effect, LiveEffect::Say(words) if !words.is_empty()));
                            // (Sent against the Full that is shown: like a seek sent from waiting, no
                            // newer Full follows a refusal to end its hold.)
                            self.seek_hold = (!refused).then(|| SeekHold {
                                peer: full.peer, against: full.against, to_ms: (to.max(0.0) * 1000.0) as u64, nonce,
                                from_waiting: true, chain_from: settled.from,
                            });
                            if !refused {
                                self.seek_sent(full.peer, nonce, false);
                            }
                            acted
                        }
                        None => Vec::new(),
                    }
                } else { match event {
                    Event::TakeOffer { press } => {
                        offer_press = Some(press);
                        Vec::new()
                    }
                    Event::HostControl { view, device, action, list, summary } if !steer => {
                        let nonce = nonces.next();
                        self.note_press(press_name(&action), nonce);
                        self.app_host_transport(action, view, summary, device.and_then(DeviceId::new), list.as_deref(), nonce, &mut turn, &mut staged)
                    }
                    Event::SteerControl { row, ref list, .. } if steer && self.list_lapsed(list.as_deref(),
                        row.and_then(|row| self.rows.get(row)).map(|peer| peer.device), now_ms, turn.authorized) => {
                        staged.push(json!({"app_transport": "list_lapsed"}));
                        Vec::new()
                    }
                    other => {
                        let nonce = nonces.next();
                        let name = match &other {
                            Event::SteerControl { action, .. } => press_name(action),
                            Event::Play { .. } => Some("Play"),
                            Event::PauseRow { .. } => Some("Pause"),
                            Event::Press { input: PhoneInput::Control(press), .. } => press_name(&ScreenAction::Transport(*press)),
                            _ => None,
                        };
                        self.note_press(name, nonce);
                        self.act(other, nonce, &mut turn)
                    }
                } };
                if steer && finishing_work && let Some(peer) = reply_peer.get()
                    && let Some(key) = acted.iter().find_map(|effect| match effect {
                        LiveEffect::WriteMark(request) => Some(request.key()),
                        _ => None,
                    })
                {
                    // An incoming Moved still owes an answer after the durable handoff mark.
                    // A local give also marks before stopping, but owes no peer answer.
                    self.incoming_mark = Some((key, peer));
                }
                let refused_at_once = self.refused_here.get()
                    || acted.iter().any(|effect| matches!(effect, LiveEffect::Say(words) if !words.is_empty()));
                if let (Some((peer, against, press)), Some(nonce), false, false) = (aimed, self.calling_press, refused_at_once, resumed_sent) {
                    match press {
                        Press::Seek(to) => {
                            // P79: chained by core onto a seek let go here on the same version (before
                            // its "done"), or let go on the Full the last seek here brought.
                            let chained = self.seek_hold.filter(|hold| hold.peer == peer && hold.against == against);
                            let after = self.seek_settled.filter(|settled| settled.peer == peer && settled.to == against);
                            self.seek_hold = Some(SeekHold {
                                peer, against, to_ms: (to.max(0.0) * 1000.0) as u64, nonce, from_waiting: false,
                                chain_from: chained.map(|hold| hold.chain_from).or(after.map(|settled| settled.from)).unwrap_or(against),
                            });
                            self.seek_sent(peer, nonce, chained.is_none() && after.is_none());
                        }
                        Press::Next | Press::Previous => {
                            self.entry_moved = Some((peer, against, nonce));
                            self.seek_hold = None;
                            self.seek_settled = None;
                            self.seek_run = None;
                        }
                        _ => {}
                    }
                }
                if self.refused_here.take()
                    && let Some(nonce) = self.calling_press
                {
                    self.presses.retain(|(noted, _, _)| *noted != nonce);
                }
                effects.extend(self.press_effects(acted));
                self.calling_press = None;
                presentation.set(false);
                reply_peer.set(None);
            }
            let polled = self.device.poll(nonces.next(), &mut turn);
            effects.extend(self.press_effects(polled));
            // P74 third round (T2): the waiting seek goes once the first seek's Full has come (a
            // version after the one the first was made on, core's own), against that Full; on
            // another entry (another song, or the same song in another queue: P74b F3), or with
            // the hold gone (refused, a Next, another player), it is dropped.
            // P74b F1: it is also dropped, the bar going back to the seek that holds, and said,
            // when it has waited longer than `SEEK_WAITS_MS`, or when the PC has made a newer
            // choice on that entry itself (with nothing else pressed here since): the PC's choice
            // wins.
            // P79b (the read's S1): a newer version of that player is this phone's own only when the
            // player's "done" for one of its seeks said it made it (`seek_run`). Any other (a
            // summary or a Full) is a choice made there: by someone at the PC, or another device,
            // even in the same moment as the seek let go here, and even if its Full lands before
            // the PC's refusal of that seek. The PC answers in order, so a Full of a version made by
            // a seek here never comes before that seek's "done": with the answers on time or late,
            // a drag begun before the Full, or the Full on the turn the second is let go, the
            // "done" is in hand first.
            if let Some(wanted) = self.seek_wanted.clone() {
                let hold = self.seek_hold.filter(|hold| hold.peer == wanted.peer);
                let full = hold.and_then(|hold| self.device.view(now_ms, &authorized)
                    .or_else(|| self.host.is_some().then(|| self.device.host_view(now_ms, &authorized).and_then(|host| host.host_player)).flatten())
                    .filter(|view| view.peer == hold.peer && !view.stale && version_order(view.against) > version_order(hold.against)));
                // (P79: by the generation, which only a change moves; not the minute, which a Full
                // after a "done" can carry on by itself across a minute's end.)
                let run = self.seek_run.clone();
                let chosen_there = |against: Against| !wanted.pressed_since && against.queue_number == wanted.queue_number
                    && hold.is_some_and(|hold| against.at.generation > hold.against.at.generation)
                    && !run.as_ref().is_some_and(|run| run.made_it(wanted.peer, against));
                let summary_there = self.device.host_summary(now_ms, &authorized).is_some_and(|summary| summary.peer == wanted.peer
                    && summary.entry.as_ref().is_none_or(|entry| Some(entry) == wanted.song.as_ref()) && chosen_there(summary.against));
                let full_there = full.as_ref().is_some_and(|full| chosen_there(full.against));
                let expired = now_ms.saturating_sub(wanted.at_ms) > SEEK_WAITS_MS;
                if hold.is_none() {
                    self.seek_wanted = None;
                } else if summary_there || full_there || expired {
                    self.seek_wanted = None;
                    if let Some(hold) = self.seek_hold.as_mut() {
                        hold.to_ms = wanted.held_ms;
                    }
                    let name = self.device.rows(now_ms, &authorized).into_iter().find(|row| row.peer == wanted.peer)
                        .map_or_else(|| "The other device".to_owned(), |row| row.name);
                    let outcome = if summary_there || full_there { Outcome::Refused(Why::Changed) } else { Outcome::NotReached };
                    effects.extend(self.press_effects(vec![LiveEffect::Say(words::outcome(outcome, &name))]));
                } else if let Some(full) = full {
                    self.seek_wanted = None;
                    let same_entry = full.player.full.now.as_ref().map(|entry| &entry.id) == wanted.song.as_ref()
                        && full.against.queue_number == wanted.queue_number;
                    if same_entry && let Some(nonce) = nonces.next() {
                        let press = Press::Seek(wanted.to);
                        self.note_press(press_name(&ScreenAction::Transport(press)), Some(nonce));
                        let acted = self.device.press_on_player(Some(&full), press, nonce, &mut turn);
                        let refused = self.refused_here.get() || acted.iter().any(|effect| matches!(effect, LiveEffect::Say(words) if !words.is_empty()));
                        let chain_from = hold.map_or(full.against, |hold| hold.chain_from);
                        self.seek_hold = (!refused).then(|| SeekHold {
                            peer: full.peer, against: full.against, to_ms: (wanted.to.max(0.0) * 1000.0) as u64, nonce,
                            from_waiting: true, chain_from,
                        });
                        if !refused {
                            self.seek_sent(full.peer, nonce, false);
                        }
                        effects.extend(self.press_effects(acted));
                        self.calling_press = None;
                    }
                }
            }
            // The poll also expires the words and offer, even when the tap beat its timer.
            if let Some(press) = offer_press {
                effects.extend(self.take_offer(Nonce::from_hex(&press), now_ms));
            }
            for (peer, want) in self.device.looks_due(now_ms) {
                if let Some(nonce) = nonces.next() {
                    let ask = self.device.ask(peer, LiveAsk::Look(want), nonce, &turn);
                    effects.extend(self.press_effects(ask.into_iter().collect()));
                }
            }
        }

        #[cfg(test)]
        if let Some(paused) = self.test_adopt.take() {
            self.device.activated(true, paused, now_ms);
            self.drain_press_outcomes();
        }
        if !ingress_fault && self.host.is_some() {
            #[cfg(test)]
            let test_claims = self.test_claims.clone();
            let claim = |line: LineId, act: Act, hold: ClaimHold| {
                #[cfg(test)]
                if let Some(claims) = &test_claims {
                    return match hold {
                        ClaimHold::Bounded | ClaimHold::UntilWritten => claims.get(&(line.account_generation, line.line_generation, act.get())).copied(),
                        ClaimHold::GiveWay => None,
                    };
                }
                link_claim_for_stop(machine, line, act, hold)
            };
            // R3 (round 3): the events, in order, decide which press the newest start belongs to.
            let mut start_seen = false;
            #[cfg(test)]
            let mutation = self.test_mutation;
            #[cfg(not(test))]
            let mutation: Option<Mutation> = None;
            if let Some(side) = self.host.as_mut() {
                // The port's contract: an event that breaks it is not taken (the safe reading).
                let mut taken = Vec::with_capacity(events.len());
                for event in &events {
                    match side.contract.check(event, now_ms, true) {
                        Some(clause) => contract_broken.push(clause),
                        None => {
                            if let HostEvent::Asked { ticket, .. } = event {
                                side.contract.opened(*ticket, now_ms);
                            }
                            taken.push(*event);
                        }
                    }
                }
                contract_broken.extend(side.contract.overdue(now_ms));
                events = taken;
            }
            // (The account was retired this turn: its events are checked, and none is credited;
            // its tickets still open end with it, unread: round 5, LATER 3a.)
            if forget_host {
                events.clear();
                if let Some(side) = self.host.as_mut() {
                    side.contract.forget_open();
                }
            }
            if let Some(side) = self.host.as_mut()
                && let Some(credit) = side.credit(&events, mutation)
            {
                start_seen = true;
                pressed_at = credit.map(|at| at.min(now_ms));
            }
            staged.extend(self.host_turn(now_ms, pressed_at, start_seen, act_before, &claim, fence, &mut turn, &mut effects));
            if let Some(taken) = self.offer.take() {
                staged.push(json!({"offer_taken": taken}));
            }

        }
        let rows = self.device.rows(now_ms, &authorized);
        let facts = turn.player.facts();
        // P74 (F16 M6, as Windows' `link_plays_here`): this phone's player started, sound wanted
        // from quiet or on a new queue, whoever started it. A take's end said meanwhile
        // ("nothing was moved", `Said::take_end`) is no longer true: the app lets it go, after
        // this turn's notices. With no turn before, the player is taken as having been quiet.
        let (was_playing, was_queue) = self.player_seen.unwrap_or((false, facts.queue_number));
        let plays_here = facts.playing && (!was_playing || facts.queue_number != was_queue);
        self.player_seen = Some((facts.playing, facts.queue_number));
        let steer_audio = steer.then_some((audio_start, facts.sounding_queue == Some(facts.queue_number)));
        presentation.set(steer);
        if !ingress_fault && effects.is_empty() && let Some(nonce) = nonces.next() {
            let notice = self.announce_with_audio(&rows, nonce, &mut turn, steer_audio);
            effects.extend(self.press_effects(notice.into_iter().collect()));
        }
        // C48: after ordinary state, a change of sound for the peers that asked to hear it,
        // unless an ordinary notice of this state is still to go to them and can carry it.
        let sound_wake = if ingress_fault { None } else {
            let pending = self.ordinary_pending(&rows, &turn, steer_audio);
            effects.extend(self.device.publish_sound(|| nonces.next(), &pending, &mut turn));
            if !rows.is_empty() && let Some(hint) = self.like_outbox.take(now_ms, rows.len()) {
                for row in &rows {
                    if let Some(nonce) = nonces.next() {
                        effects.extend(self.device.send_like_hint(row.peer, nonce, &hint, &turn));
                    }
                }
            }
            if !rows.is_empty() && let Some(hint) = self.playlist_outbox.take(now_ms, rows.len()) {
                for row in &rows { if let Some(nonce) = nonces.next() { effects.extend(self.device.send_playlist_hint(row.peer, nonce, &hint, &turn)); } }
            }
            self.sound_wake(turn.player.applied_sound().map(|sample| sample.status), now_ms)
        };
        for effect in &effects {
            if !steer && let LiveEffect::Send { peer, .. } = effect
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
            // Steer discovery, including paced Busy probes, has its own core deadline.
            let look = (!steer).then(|| {
                rows.iter().filter(|row| authorized(row.peer, now_ms)).filter_map(|row| {
                    let every = if selected == Some(row.peer) { LOOK_EVERY_MS } else { LOOK_IDLE_MS };
                    self.looked.get(&row.peer.place).map(|at| at.saturating_add(every))
                }).filter(|at| *at > now_ms).min()
            }).flatten();
            let news = self.news_stamp(&turn, steer_audio).filter(|_| !rows.is_empty()).and_then(|stamp| {
                match self.told {
                    Some((old, _)) if old == stamp && self.telling.is_empty() => None,
                    Some((_, at)) if self.telling.is_empty() => Some(at.saturating_add(gap_ms(rows.len()))),
                    _ => Some(now_ms),
                }.map(|at| at.max(now_ms.saturating_add(250)))
            });
            let position = routing.displayed_playing().then(|| now_ms.saturating_add(250));
            // (P74b F1: a waiting seek is dropped on time even with nothing else due.)
            let seek_due = self.seek_wanted.as_ref().map(|wanted| wanted.at_ms.saturating_add(SEEK_WAITS_MS + 1));
            let like_due = self.like_outbox.next_ms(now_ms).filter(|_| !rows.is_empty());
            let playlist_due = self.playlist_outbox.next_ms(now_ms).filter(|_| !rows.is_empty());
            wake_at([look, news, position, self.preview.as_ref().map(|preview| preview.until_ms), sound_wake, seek_due, like_due, playlist_due],
                [self.device.next_deadline_ms(), self.device.presentation_deadline_ms(now_ms)], now_ms)
        });
        presentation.set(false);
        let rows: Vec<_> = rows.into_iter().map(|row| {
            let handle = self.rows.remember(row.peer);
            let kind = self.place_kinds.as_ref().and_then(|(_, kinds)| kinds.get(&row.peer.device)).copied();
            let detail = kind.map(|kind| words::device_detail(kind, row.peer.device.get()));
            json!({"handle": handle, "row": row, "detail": detail, "kind": kind})
        }).collect();
        let steering_words = self.device.steering_words(view.as_ref(), now_ms, &authorized);
        let controls_remote = !ingress_fault && selected.is_some_and(|peer| authorized(peer, now_ms));
        let play_here_waiting = controls_remote && self.device.play_here_pending();
        // Core's display of the shown player when it is ahead of the Full (a sound notice, or a
        // command answer's Brief): the players paint that song at once (P64 read round, ruling 2).
        self.shown_summary = self.shown_summary(view.as_ref(), selected, controls_remote, now_ms, &authorized);
        // C48: the selected (steer) or followed (one-host) peer's player facts, for the version
        // painted: core's summary's, else the push preview's, else the current view's, never a
        // stale one; none while a one-host view is held, whose reason comes first (contract,
        // "Android integration").
        let painted = self.painted_version(view.as_ref(), selected, controls_remote, now_ms, &authorized);
        let facts = painted.map(|(peer, version)| self.device.remote_player_facts(peer, version, now_ms, &authorized))
            .unwrap_or_default();
        // C50: what core says about the presses waiting on the painted player, one decision
        // that every player, the Devices row, the one-host row and Connect's status read
        // (`shown`). Core projects a waiting Play or Pause only onto the player version it was
        // pressed on (rule C, second closing round), says "Waiting for the device…" only once
        // a non-volume press has waited 300 ms, and keeps a press pending until its outcome.
        // What the person just asked for wins over sound measured before it (ruling 3): a
        // projection over the sound's play state, the waiting words over its words.
        let waiting = painted.filter(|_| !ingress_fault)
            .map_or_else(PressWaiting::default, |(peer, _)| self.device.press_waiting(peer, now_ms, &authorized));
        let pressing = play_here_waiting || waiting.pending;
        let sound = facts.sound.filter(|_| waiting.playing.is_none() && !waiting.show_words);
        let sound_words = if waiting.show_words { waiting.words() } else {
            sound.and_then(|sound| sound.status.words()).unwrap_or_default()
        };
        let legacy_playing = self.shown_summary.as_ref().map_or_else(
            || view.as_ref().is_some_and(|view| !view.stale && view.player.playing), |summary| summary.playing);
        let shown_playing = waiting.playing
            .or_else(|| sound.map(|sound| sound.status.play_wanted(legacy_playing)))
            .unwrap_or(legacy_playing);
        let painted_title = self.shown_summary.as_ref().map(|summary| summary.title.clone())
            .or_else(|| self.preview.as_ref().and_then(|preview| preview.song.get("title").and_then(Value::as_str).map(str::to_owned)))
            .or_else(|| view.as_ref().and_then(|view| view.player.full.now.as_ref().map(|entry| entry.title.clone())))
            .unwrap_or_default();
        // The selected row says what that player is doing, as Windows' summary does.
        let painted_row = painted.map(|(peer, _)| self.rows.remember(peer));
        // The painted row says the same decision the players draw: core's waiting words, else a
        // waiting press's projection in core's own summary words, else the sound measured.
        let waiting_about = painted.and_then(|(peer, against)| if waiting.show_words {
            Some(waiting.words().to_owned())
        } else if waiting.playing.is_some() {
            Some(SteeringSummary {
                peer, against, title: painted_title.clone(), artist: String::new(), playing: shown_playing, entry: None,
            }.about())
        } else {
            None
        });
        let rows: Vec<Value> = rows.into_iter().map(|mut row| {
            if painted_row.is_some_and(|handle| row["handle"] == handle) {
                if let Some(about) = &waiting_about {
                    row["row"]["about"] = about.clone().into();
                } else if let Some(sound) = sound.filter(|sound| sound.status.words().is_some()) {
                    row["row"]["about"] = sound.status.about(&painted_title).into();
                }
            }
            row
        }).collect();
        // One-host mode: while the view is held, the screens show the host's last player.
        let view = view.or_else(|| self.host.is_some().then(|| self.device.host_view(now_ms, &authorized)
            .and_then(|host| host.host_player)).flatten());
        // P74: core's summary of the very entry the painted Full shows (a Pause, a Play or a seek
        // carried out, before the Full that follows it) changes only what that player is doing.
        // The players keep the Full's song, list, seek bar and modes, and its lines count as
        // current (`lines_current`; the view core keeps for presses is untouched, and core judges
        // a press on it). Only a summary of another song (a Next, a Previous, a song changed
        // elsewhere) is painted in the Full's place.
        // P74 R11: core's summary names the song, not its place in the queue, so with repeat-one
        // or the same song twice it cannot tell the same entry from the next. Not guessed: a
        // summary that follows a Next or Previous pressed here, or the painted song's end, is
        // another entry (its clock from 0:00), whatever its song.
        let entry_moved = self.entry_moved;
        let drawn_clock = self.drawn_clock;
        let moved_on = |view: &RemoteView, summary: &SteeringSummary| {
            let pressed = entry_moved.is_some_and(|(peer, against, _)| peer == summary.peer
                && version_order(summary.against) > version_order(against));
            let ended = drawn_clock.is_some_and(|(peer, against, position)| peer == summary.peer
                && version_order(summary.against) > version_order(against)
                && view.player.full.now.as_ref().is_some_and(|entry| entry.duration > 0
                    && position.saturating_add(SONG_END_MS) >= u64::from(entry.duration) * 1000));
            pressed || ended
        };
        let on_full = self.shown_summary.clone()
            .filter(|summary| view.as_ref().is_some_and(|view| summary_names_the_full(view, summary) && !moved_on(view, summary)));
        let summary_on_full = on_full.is_some();
        // A Full newer than the press's version is that player's word on it: the press is done with.
        if let Some(view) = view.as_ref().filter(|view| !view.stale) {
            let moved = self.entry_moved.is_some();
            self.entry_moved = self.entry_moved.filter(|(peer, against, _)| *peer == view.peer
                && version_order(view.against) <= version_order(*against));
            if moved && self.entry_moved.is_none() {
                // P79: a Next or Previous pressed here has its Full: another entry for the seek bar,
                // even of the same song.
                self.bar_entry.0 = None;
            }
        }
        // P74 R8: a seek pressed here holds the bar where it was let go until the player's next
        // Full (a version after the seek's, painted with no summary over it) or a sound status for
        // such a version; one on another player, or a Next, ends it.
        if let Some(hold) = self.seek_hold {
            let ended = view.as_ref().is_none_or(|view| view.peer != hold.peer
                || !summary_on_full && version_order(view.against) > version_order(hold.against));
            if ended {
                self.seek_hold = None;
                // P79: ended by that player's Full, moved by this hold's seeks and nothing else:
                // settled. P79b: a Full of a version a seek here made, by its "done" (the read's
                // S1: never by counting), the same queue.
                let run = self.seek_run.as_ref();
                self.seek_settled = view.as_ref().filter(|view| view.peer == hold.peer && !view.stale
                    && view.against.queue_number == hold.against.queue_number
                    && run.is_some_and(|run| run.made_it(hold.peer, view.against)))
                    .map(|view| SeekSettled { peer: hold.peer, from: hold.chain_from, to: view.against });
                if self.seek_settled.is_none() {
                    self.seek_run = None;
                }
            }
        }
        let seek_hold = self.seek_hold;
        // A sound status for the seek's version or one before it says where the player was, not
        // where it was sent: it does not move the bar while the seek holds it.
        let sound_after_seek = |version: Option<(LivePeer, Against)>| seek_hold.is_none_or(|hold|
            version.is_some_and(|(peer, against)| peer == hold.peer && version_order(against) > version_order(hold.against)));
        // The clock through that summary: from where it was drawn when the summary came, standing
        // after a Pause and running after a Play, until a sound status or the Full says better
        // (core's stale view would show the Full's own, older position instead).
        if let Some(summary) = &on_full {
            let held = self.held_clock.filter(|(peer, against, ..)| *peer == summary.peer && *against == summary.against);
            if held.is_none() {
                let drawn = self.drawn_clock.filter(|(peer, against, _)| view.as_ref().is_some_and(|view| view.peer == *peer && view.against == *against));
                self.held_clock = drawn.map(|(peer, _, position)| (peer, summary.against, now_ms, position));
            }
        } else {
            self.held_clock = None;
        }
        let held_clock = self.held_clock;
        let summary_playing = on_full.as_ref().is_some_and(|summary| summary.playing);
        let mut drawn = None;
        let one_host = self.host.is_some();
        let seek_wanted = self.seek_wanted.clone();
        // (P79: as `remote_preview` below decides it.)
        let previewing = self.shown_summary.as_ref().is_some_and(|summary| !summary.title.is_empty() && !summary_on_full) || self.preview.is_some();
        self.bar_entry_previewed |= previewing;
        let view = view.map(|view| {
            let handle = self.views.remember(view.clone());
            let (peer, against) = (view.peer, view.against);
            let mut position_ms = (view.player.position(now_ms) * 1000.0) as u64;
            if let Some(hold) = seek_hold.filter(|hold| hold.peer == peer) {
                // (It stands where it was let go: run on, it crossed into the next second while
                // the PC's last sample still said playing, and stepped back when the PC answered
                // "buffering", as it does to a seek. Second closing round, R8 as ruled.)
                position_ms = hold.to_ms;
                let duration = view.player.full.now.as_ref().map_or(0, |entry| u64::from(entry.duration) * 1000);
                position_ms = position_ms.min(duration);
            }
            // (P74 third round, T3, one host: not while a seek let go here holds on this player: the summary
            // is the PC's "done" to that seek, and its clock ran the bar on from the place let go
            // and stepped it back at the Full: 6:36, 6:37, 6:36 on the walk on 0194aaca.)
            let seek_holds_here = one_host && seek_hold.is_some_and(|hold| hold.peer == peer);
            if let Some((_, _, since, at)) = held_clock.filter(|_| summary_on_full && !seek_holds_here) {
                position_ms = at + if summary_playing { now_ms.saturating_sub(since) } else { 0 };
                let duration = view.player.full.now.as_ref().map_or(0, |entry| u64::from(entry.duration) * 1000);
                position_ms = position_ms.min(duration);
            }
            let mut envelope = json!({"handle": handle, "view": view, "position_ms": position_ms});
            let entry = (peer, against.queue_number, view.player.full.now.as_ref().map(|entry| entry.id.clone()));
            if self.bar_entry.0.as_ref() != Some(&entry) || self.bar_entry_previewed && !previewing {
                self.bar_entry = (Some(entry), self.bar_entry.1 + 1);
                self.bar_entry_previewed = false;
            }
            envelope["entry"] = self.bar_entry.1.into();
            if one_host && seek_hold.is_some_and(|hold| hold.peer == peer) {
                // P74 third round (T2): a seek let go here still holds on this player. A newer
                // seek let go on this view in the window before its Full waits in the bridge for
                // that Full and then goes, so the bar takes it (R9 kept it from core's refusal).
                envelope["seek_waits"] = true.into();
            }
            if summary_on_full {
                envelope["lines_current"] = true.into();
                // P74 R12: what the player is doing is the summary's, not the older Full's (the
                // queue sheet's playing mark after a Pause carried out).
                envelope["summary_playing"] = summary_playing.into();
            }
            // With a sound status for this very version (or for the summary of this very entry
            // painted over it): the clock runs only while Playing, and the play button says what
            // the player means to do (Windows' `play_wanted`).
            if let Some(sample) = sound.filter(|_| (painted == Some((view.peer, view.against)) || summary_on_full) && sound_after_seek(painted)) {
                // While a seek here holds the bar, a status with no position (a PC answers the
                // seek "buffering", before it can say where it is) leaves the bar where it was let
                // go: the clock it would fall back on is the painted Full's, from before the seek
                // (the stray frame of the R8 walk, second closing round).
                let holding = seek_hold.is_some_and(|hold| hold.peer == view.peer);
                if sample.position_ms.is_some() || !holding {
                    let duration = view.player.full.now.as_ref().map_or(0.0, |entry| f64::from(entry.duration));
                    let position = nexus_core::link::sound::position(sample, view.player.position(facts.heard_ms), duration, facts.heard_ms, now_ms);
                    envelope["position_ms"] = ((position.max(0.0) * 1000.0) as u64).into();
                }
                envelope["play_wanted"] = sample.status.play_wanted(view.player.playing).into();
                envelope["sounding"] = (sample.status == SoundStatus::Playing).into();
            }
            if let Some(wanted) = seek_wanted.as_ref().filter(|wanted| wanted.peer == peer) {
                // P74 third round (T3): a newer seek waits for this player's Full: the bar stands
                // where it was let go, not on the first seek's clock through the summary (the walk
                // on 6a525f97 showed 3:49 for 0.4 s after 6:42 was let go).
                let duration = view.player.full.now.as_ref().map_or(0, |entry| u64::from(entry.duration) * 1000);
                envelope["position_ms"] = ((wanted.to.max(0.0) * 1000.0) as u64).min(duration).into();
            }
            drawn = envelope["position_ms"].as_u64().map(|position| (peer, against, position));
            envelope
        });
        self.drawn_clock = drawn;
        let selected_row = selected.map(|peer| self.rows.remember(peer));
        self.route_peer = routing.steering().then(|| selected.or(self.route_peer)).flatten();
        let stale_route = self.device.routing(now_ms, false, &|_, _| false);
        let routing_handle = self.routes.remember(RoutingCapture { shown: routing, stale: stale_route, peer: self.route_peer });
        let route_target = self.route_peer.map(|peer| self.rows.remember(peer));
        let offer = self.host.as_ref().is_some_and(|side| side.offer_taken.is_some_and(|taken| now_ms <= taken.saturating_add(OFFER_TAKEN_MS)));
        let (route_actions, stale_route_actions) = if self.host.is_some() {
            (host_actions(&self.device, false, offer), host_actions(&self.device, true, offer))
        } else {
            (actions(routing), actions(stale_route))
        };
        // In the car the phone shows its own player everywhere: no line about answering, and
        // the answer to a press sent before the car connected is not shown (3.1, 4.11).
        self.quiet_in_car();
        self.drain_press_outcomes();
        let brief = turn.player.brief();
        let host = self.host.is_some().then(|| self.host_snapshot(now_ms, &authorized, &brief, sound_words, waiting));
        // P71: the follower card, decided once a turn from core's view and the app's facts.
        let card = follow.filter(|_| self.host.is_some()).map(|follow| {
            use follow_hold::{Host, Line};
            use nexus_core::{link::host::Shown, nexus::client::LineStatus};
            let rule = self.device.host_rule();
            self.follow_hold.turn(follow_hold::Seen {
                now_ms, visible: follow.visible, service_foreground: follow.service_foreground, card_failed: follow.card_failed,
                host: match rule.map(|rule| rule.shown()) {
                    Some(Shown::Here) => Host::Here,
                    Some(Shown::There { .. }) => Host::There,
                    Some(Shown::Held { .. }) => Host::Held,
                    Some(Shown::Nobody) | None => Host::Nobody,
                },
                in_car: rule.is_some_and(|rule| rule.in_car()),
                line: match self.follow_line {
                    None | Some(LineStatus::Ready) => Line::Up,
                    Some(LineStatus::Opening | LineStatus::Reopening | LineStatus::Unavailable) => Line::Down,
                    Some(LineStatus::Away | LineStatus::Offline | LineStatus::Disabled | LineStatus::Unsupported) => Line::Gone,
                },
                moving: offer || play_here_waiting || self.device.take_under_way(),
                signed_out: forget_host,
            })
        });
        let next_ms = if self.host.is_some() {
            // (Core schedules a declined stop's retry in `next_deadline_ms`; a stop still under
            // way finishes on the turn the player's change wakes.)
            // A waiting press's cue is due 300 ms after it was made (C50): core says when.
            wake_at(std::iter::empty(), [next_ms, self.device.host_deadline(), self.device.next_deadline_ms(),
                self.device.press_waiting_deadline_ms(now_ms)], now_ms)
        } else {
            next_ms
        };
        // The painted song while the Full catches up: core's summary's (its cover from the song
        // the facts name), else the bridge's push preview.
        // (P79-2: with the song core saw that player play at that version, when it did: the heart
        // likes the song painted, and this is the only ID that is that song's.)
        let remote_preview = self.shown_summary.as_ref().filter(|summary| !summary.title.is_empty() && !summary_on_full)
            .map(|summary| match &summary.entry {
                Some(id) => json!({"title": summary.title, "artist": summary.artist, "id": id}),
                None => json!({"title": summary.title, "artist": summary.artist}),
            })
            .or_else(|| self.preview.as_ref().map(|preview| preview.song.clone()));
        let snapshot = json!({
            "rows": rows, "remote": view, "remote_preview": remote_preview,
            "remote_summary": self.shown_summary.clone().map(|summary| {
                let playing = summary.playing;
                json!({"handle": self.summaries.remember(summary), "playing": playing})
            }),
            "routing": routing, "steering": self.device.steering(),
            "route_handle": routing_handle, "route_target": route_target,
            "route_actions": route_actions, "stale_route_actions": stale_route_actions,
            "controls_remote": controls_remote, "selected": selected, "selected_row": selected_row,
            "play_here_waiting": play_here_waiting,
            // The painted entry as every player draws it, and whether a press made on it waits.
            // `words` is core's waiting cue, on the line the sound words take.
            "shown": painted.map(|_| json!({"playing": shown_playing, "waiting": pressing, "words": waiting.words()})),
            // Core's waiting cue or the player's sound (one line, `sound_words`); nothing else
            // while a press waits; then an owed Full or other steering status (contract,
            // "Android integration").
            "steering_status": if !sound_words.is_empty() { sound_words } else if pressing { "" } else { steering_words.status },
            "remote_facts": painted.map(|_| json!({
                "song": facts.song, "sound": sound.map(|sound| sound.status), "words": sound_words,
                "list": facts.list.as_ref().map(SourceList::route_key), "muted": facts.muted,
                "play_wanted": sound.map(|sound| sound.status.play_wanted(legacy_playing)),
            })),
            "player_version": self.device.player_version(turn.player.facts().queue_number),
            "away": words::NOT_HERE,
        });
        let mut snapshot = snapshot;
        // (The card's two minutes are no wake of their own: the turn's pace is the base's.)
        let next_ms = next_ms.into_iter().chain(self.legacy_keys.deadline()).min();
        if let Some(card) = card {
            snapshot["card"] = serde_json::to_value(card).unwrap_or(Value::Null);
        }
        if steer {
            snapshot["volume_steps"] = self.device.volume_steps_ready(now_ms, &authorized).into();
            if let Some((level, can_set)) = self.device.steering_volume(now_ms, &authorized) {
                snapshot["steering_volume"] = json!({"level": level, "can_set": can_set});
            }
        }
        if let Some(pending) = self.legacy_keys.retain_peer(selected) {
            self.end_legacy_run(pending, VolumeEnd::Obsolete);
        }
        self.update_volume_recovery(now_ms);
        self.volume_key = self.volume_key.take().filter(|key| Some(key.peer) == selected);
        self.volume_reading = self.volume_reading.take().filter(|reading| Some(reading.peer) == selected);
        if controls_remote {
            if let Some(reading) = &self.volume_reading {
                snapshot["volume_reading"] = json!({"level": reading.level, "after": reading.after.map(Nonce::to_hex)});
            }
        }
        if let Some(host) = host {
            snapshot["host"] = host;
            // C50: the host's sound words are core's waiting cue (they take the words' place).
            if snapshot["host"].is_object() {
                snapshot["host"]["cue"] = waiting.show_words.into();
            }
            // One-host mode: the player's guard against starts that would take over from a
            // steered device stands only while core sends this phone's starts to the host. In a
            // held view a tapped song starts here (design D2 4.6).
            snapshot["routing"]["steering"] = (!offer && matches!(self.device.host_route(HostPressed::Song), Some(Route::Host(_)))).into();
        }
        staged.extend(effects.into_iter().filter_map(|effect| self.effect(effect)));
        #[cfg(test)]
        if let Some(key) = self.volume_key_discarded.take() {
            staged.push(json!({"volume_key_discarded": key.to_hex()}));
        }
        staged.extend(self.volume_steps_ended.drain(..).map(|(key, row, result)|
            json!({"volume_step_ended": {"key": key.to_hex(), "row": row, "result": result}})));
        let steps = snapshot["volume_steps"] == true;
        if let Some((row, level)) = self.volume_feedback.take() {
            if steps && let Some(peer) = selected.filter(|_| selected_row == Some(row)) {
                self.volume_shown = Some((peer.into(), self.displayed_step_volume(peer, &turn)));
            }
            staged.push(json!({"volume_feedback": {"row": row, "level": level.filter(|_| !steps)}}));
        }
        if let Some(peer) = self.volume_recovered.take().filter(|peer| steps && Some(*peer) == selected)
            && let Some(level) = self.displayed_step_volume(peer, &turn)
            && self.volume_shown != Some((peer.into(), Some(level)))
        {
            self.volume_shown = Some((peer.into(), Some(level)));
            staged.push(json!({"volume_recovered": self.rows.remember(peer)}));
        }
        let expired = std::mem::take(&mut self.volume_expired);
        if expired != 0 && !self.volume_expiry_shown {
            self.volume_expiry_shown = true;
            staged.push(json!({"volume_keys_expired": expired}));
        }
        self.settle_continue();
        if let Some((press, result)) = self.continue_result.take() {
            staged.push(json!({"continued": {"press": press, "result": result}}));
        }
        if std::mem::take(&mut self.took_over_at_fallback) {
            staged.push(json!({"takeover_fallback": true}));
        }
        if let Some(mark) = self.settled_mark.take() {
            staged.push(json!({"settled_mark": mark}));
        }
        if plays_here {
            staged.push(json!({"plays_here": true}));
        }
        let effects = staged;
        let contract_count = self.host.as_ref().map_or(0, |side| side.contract.broken);
        Output { effects, snapshot, next_ms, ingress_fault, contract_broken, contract_count }
    }

    fn receive_steered_look(&mut self, marked: nexus_core::link::bind::MarkedPeer, current: PlayerState, turn: &LiveTurn<'_>) -> Vec<LiveEffect> {
        // The read may advance past the current turn's input. It gets a read-only
        // player, keeping the original mutation fence for later commands in the turn.
        let showing = Cell::new(true);
        let mut player = Player::new(current, &|_, _, _, _, _| None).presenting(&showing);
        self.device.receive(marked, &mut LiveTurn { player: &mut player, ..*turn })
    }

    /// One-host mode: the car's connection, handed to core as it changed (design D2 4.9).
    /// Connecting takes effect at once; core counts the five seconds of a disconnect from the
    /// moment it happened, not from this turn. A connection that came and went between two
    /// turns is handed over too, so its five seconds start again from the last disconnect.
    fn car(&mut self, seen: CarSeen, now_ms: u64) {
        let Some(side) = self.host.as_mut() else { return };
        let fed = side.car.replace((seen.connected, seen.changes));
        let (was, before) = fed.unwrap_or((false, 0));
        if fed.is_some() && before == seen.changes {
            return;
        }
        let at = seen.at_ms.min(now_ms);
        if !seen.connected && !was && seen.changes > before {
            self.device.host_car(true, at);
            self.drain_press_outcomes();
        }
        self.device.host_car(seen.connected, at);
        self.drain_press_outcomes();
    }

    /// The account was retired (brief P34, R4): its activation ends now, and the kept press and
    /// offer go with it. The player goes on being handed over, so whatever starts after this is
    /// a new start.
    fn forget_host(&mut self) {
        self.like_outbox.clear();
        self.playlist_outbox.clear();
        if let Some(side) = self.host.as_mut() {
            side.offer_taken = None;
            side.last_press = None;
            side.asked.clear();
            side.loading = None;
            #[cfg(test)]
            if self.test_mutation == Some(Mutation::NoForget) {
                return;
            }
            self.device.host_ended();
            self.drain_press_outcomes();
        }
    }

    fn quiet_in_car(&self) {
        if self.device.host_rule().is_some_and(|rule| rule.in_car()) {
            self.device.host_clear_trouble();
        }
    }

    /// One-host mode, on every player turn (design D2 4.1, 4.4): the player's facts become the
    /// rule's inputs; a stop the word has made is carried out at once, the writer fenced
    /// before it, and "handed on" left to the app to write afterwards; then what is owed to
    /// the line is handed over.
    fn host_turn(
        &mut self, now_ms: u64, pressed_at: Option<u64>, start_seen: bool, act_before: Option<Act>, claim: LatestClaim<'_>,
        fence: &dyn Fn(Act, bool), turn: &mut LiveTurn<'_>, effects: &mut Vec<LiveEffect>,
    ) -> Vec<Value> {
        let mut staged = Vec::new();
        let Some(side) = self.host.as_mut() else { return staged };
        side.offer_taken = side.offer_taken.filter(|taken| now_ms <= taken.saturating_add(OFFER_TAKEN_MS));
        let facts = turn.player.facts();
        // A turn taken while the app has no line (a socket just dropped) is handed no player at
        // all (every capture numbers its queue from 1). Nothing is known of the player then: its
        // facts are not news to the rule, and nothing is stopped without it.
        if facts.queue_number == 0 {
            self.device.host_tick(now_ms);
            self.drain_press_outcomes();
            if let Some(state) = self.device.host_report(now_ms) {
                staged.push(json!({"host_report": state}));
            }
            return staged;
        }
        let now = HostFacts { queue_number: facts.queue_number, playing: facts.playing, has_song: turn.player.has_song() };
        let before = side.last;
        // R3 (brief P34, round 2): a start is the player going from stopped, or different
        // music, whether this turn's facts show it or the app saw it happen between turns (a
        // pause and a play, a busy worker, a cold start); it is timed from the press that made
        // it, as the app attributed it, or, with no press of the person's, from now, the first
        // turn that sees it. Nothing is held from one turn to the next (as Windows'
        // `host_observe`). Core makes the activation itself for a command carried out here, a
        // take and the offer taken; then this start is that one, not another.
        let core_made = self.device.host_rule().and_then(|rule| rule.act()) != act_before;
        let started = now.playing && (start_seen || before.is_none_or(|before| !before.playing || before.queue_number != now.queue_number));
        if core_made {
        } else if started && side.offer_taken.take().is_some() {
        } else if started {
            self.device.activated(false, false, pressed_at.unwrap_or(now_ms));
            self.drain_press_outcomes();
        }
        if before.is_some_and(|before| before.playing) && !now.playing {
            self.device.host_paused();
            self.drain_press_outcomes();
        }
        // R2, on every turn: an activation with nothing to play is ended; sound with no
        // activation is claimed there and then (never deliberate).
        let (act, stopping) = self.device.host_rule().map_or((None, None), |rule| (rule.act(), rule.stopping()));
        if !now.has_song && act.is_some() {
            self.device.host_ended();
            self.drain_press_outcomes();
        } else if now.playing && now.has_song && act.is_none() && stopping.is_none() {
            self.device.activated(false, false, pressed_at.filter(|_| started).unwrap_or(now_ms));
            self.drain_press_outcomes();
        }
        // Sounding is actual sound (4.8): buffering and stalls are not.
        self.device.host_sounding(facts.playing && facts.sounding_queue == Some(facts.queue_number));
        self.drain_press_outcomes();
        self.device.host_tick(now_ms);
        self.drain_press_outcomes();
        let Some(side) = self.host.as_mut() else { return staged };

        // The stopping rule, read against the line client's claim record now (4.4). The writer
        // is fenced first, in memory, once for that activation; the player stops at once; the
        // stop is committed only once the player has stopped (core keeps a refused one due for
        // the next turn); "handed on" is written to disk only after that.
        // (Asked without handing the stop over: core hands it in `host_turn`, on its schedule.)
        let due = self.device.host_rule().and_then(|rule| rule.stopping().or_else(|| rule.due(claim)));
        if let Some(due) = due
            && side.fenced != Some(due.act)
        {
            side.fenced = Some(due.act);
            fence(due.act, true);
        }
        // A stop that stopped being due without being carried out (a newer word names this
        // phone again): the writer is not held for it any longer.
        if due.is_none() && let Some(fenced) = side.fenced.take()
            && !self.device.host_retired(fenced)
        {
            fence(fenced, false);
        }
        if let Some((stop, said)) = self.device.host_turn(turn, claim) {
            effects.extend(self.press_effects(said));
            staged.push(json!({"host_stopped": {"act": stop.act, "owner": nexus_core::handover::HANDED}}));
        } else {
            self.drain_press_outcomes();
        }
        let facts = turn.player.facts();
        if let Some(side) = self.host.as_mut() {
            side.last = Some(HostFacts { queue_number: facts.queue_number, playing: facts.playing, has_song: turn.player.has_song() });
        }
        if let Some(state) = self.device.host_report(now_ms) {
            staged.push(json!({"host_report": state}));
        }
        staged
    }

    /// What the screens read in one-host mode: core's `HostView`, with each row's handle for
    /// a tap, and the activation the writer's fence is asked about.
    /// The peer and player version whose C48 facts the screens may paint: the selected peer
    /// while it is steered (steer) or followed as the host (one-host, not held or dimmed), at
    /// the version shown: the push preview's, else the current view's; never a stale view.
    /// Core's display of the selected (steer) or followed (one-host, shown there and not held)
    /// player when it is ahead of that player's Full: Windows' `steering_presentation` and
    /// `followed_summary`. A followed host's last summary stands, as not playing, until a
    /// fresh Full covers it.
    fn shown_summary(&self, view: Option<&RemoteView>, selected: Option<LivePeer>, controls_remote: bool,
        now_ms: u64, authorized: &dyn Fn(LivePeer, u64) -> bool) -> Option<SteeringSummary>
    {
        let selected = selected.filter(|peer| authorized(*peer, now_ms))?;
        let summary = if self.host.is_some() {
            let host = self.device.host_view(now_ms, authorized)?;
            if host.dim || !matches!(host.shown, nexus_core::link::host::Shown::There { device, .. } if device == selected.device) {
                return None;
            }
            let fresh_full = view.is_some_and(|view| view.peer == selected && !view.stale);
            match self.device.host_summary(now_ms, authorized) {
                Some(current) => Some(current),
                None if fresh_full => None,
                None => self.shown_summary.clone().filter(|prior| prior.peer == selected)
                    .map(|prior| SteeringSummary { playing: false, ..prior }),
            }
        } else if controls_remote {
            self.device.steering_presentation(view, now_ms, authorized).0
        } else {
            None
        };
        summary.filter(|summary| summary.peer == selected)
    }

    fn painted_version(&self, view: Option<&RemoteView>, selected: Option<LivePeer>, controls_remote: bool,
        now_ms: u64, authorized: &dyn Fn(LivePeer, u64) -> bool) -> Option<(LivePeer, Against)>
    {
        let shown = if self.host.is_some() {
            self.device.host_view(now_ms, authorized).is_some_and(|host|
                !host.dim && matches!(host.shown, nexus_core::link::host::Shown::There { .. }))
                && selected.is_some_and(|peer| authorized(peer, now_ms))
        } else {
            controls_remote
        };
        if !shown {
            return None;
        }
        self.shown_summary.as_ref().map(|summary| (summary.peer, summary.against))
            .or_else(|| self.preview.as_ref().map(|preview| (preview.peer, preview.against)))
            .or_else(|| view.filter(|view| !view.stale).map(|view| (view.peer, view.against)))
            .filter(|(peer, _)| Some(*peer) == selected)
    }

    /// A press painted for a list (a collection page's Pause) is for that list on that player
    /// (`aimed`: the device it was painted for). It has lapsed unless the player shown now is
    /// that one and still plays from that list (P57, and Windows' `controls_shown_list`: the
    /// page then does what it does with nothing playing from it, and the press is not dropped).
    fn list_lapsed(&self, list: Option<&str>, aimed: Option<DeviceId>, now_ms: u64, authorized: &dyn Fn(LivePeer, u64) -> bool) -> bool {
        let Some(list) = list else { return false };
        let selected = self.device.selected_peer();
        let controls = selected.is_some_and(|peer| authorized(peer, now_ms));
        let view = self.device.view(now_ms, authorized);
        let Some((peer, version)) = self.painted_version(view.as_ref(), selected, controls, now_ms, authorized) else { return true };
        if aimed != Some(peer.device) {
            return true;
        }
        self.device.remote_player_facts(peer, version, now_ms, authorized).list.map(|known| known.route_key()).as_deref() != Some(list)
    }

    fn host_snapshot(&mut self, now_ms: u64, authorized: &dyn Fn(LivePeer, u64) -> bool, brief: &Brief, sound_words: &str,
        waiting: PressWaiting) -> Value {
        let Some(view) = self.device.host_view(now_ms, authorized) else { return Value::Null };
        let mut wire = serde_json::to_value(&view).unwrap_or(Value::Null);
        let rows = std::iter::once(&view.playing_on).flatten().chain(&view.play_on).chain(&view.not_here);
        let handles: Vec<_> = rows.map(|row| {
            let kind = self.place_kinds.as_ref().and_then(|(_, kinds)| kinds.get(&row.peer.device)).copied();
            (self.rows.remember(row.peer), kind)
        }).collect();
        let mut handles = handles.into_iter();
        let mut mark = |row: &mut Value| {
            if let Some((handle, kind)) = handles.next() {
                row["handle"] = handle.into();
                row["kind"] = serde_json::to_value(kind).unwrap_or(Value::Null);
            }
        };
        let summary = self.shown_summary.clone().or_else(|| self.device.host_summary(now_ms, authorized));
        let reported = summary.as_ref().map(|brief| (brief.playing, (brief.title.as_str(), brief.artist.as_str())))
            .or_else(|| self.preview.as_ref().filter(|p| view.playing_on.as_ref().is_some_and(|r| r.peer == p.peer)).and_then(|p| {
                Some((true, (p.song.get("title").and_then(Value::as_str)?, p.song.get("artist").and_then(Value::as_str).unwrap_or(""))))
            }))
            .or_else(|| view.host_player.as_ref().filter(|full| !full.stale).map(|full| (
                full.confirmed_playing,
                full.player.full.now.as_ref().map_or(("", ""), |song| (song.title.as_str(), song.artist.as_str())),
            )));
        let (playing, song) = reported.map_or((false, None), |(playing, song)| (waiting.playing.unwrap_or(playing), Some(song)));
        let press_waiting = view.press_waiting.show_words || waiting.show_words;
        if let Some(row) = wire.get_mut("playing_on").filter(|row| row.is_object()) {
            mark(row);
            row["about"] = host_row_about(true, view.dim, press_waiting, playing, song).into();
        }
        for key in ["play_on", "not_here"] {
            if let Some(rows) = wire.get_mut(key).and_then(Value::as_array_mut) {
                for row in rows {
                    mark(row);
                    row["about"] = host_row_about(false, false, false, false, None).into();
                }
            }
        }
        let rule = self.device.host_rule();
        wire["act"] = serde_json::to_value(rule.and_then(|rule| rule.act())).unwrap_or(Value::Null);
        wire["held_until_ms"] = rule.and_then(|rule| rule.held_view_deadline()).into();
        // When that activation started (for the walks' logs and the app's tests; the screens
        // do not read it).
        wire["started_at_ms"] = rule.and_then(|rule| rule.state().started_at_ms).map_or(Value::Null, Value::from);
        // The press the trouble words belong to (for the offer), and a take under way here.
        wire["trouble_press"] = self.device.host_trouble_press().map_or(Value::Null, |press| press.to_hex().into());
        wire["take_under_way"] = self.device.take_under_way().into();
        // C48: the followed host's sound, with its name (Windows' device line). (Empty while
        // held: no facts are painted then, and the held reason stands.)
        wire["sound_words"] = sound_words.into();
        if !sound_words.is_empty() && let Some(name) = view.host_name.as_deref() {
            wire["line"] = format!("{name} \u{b7} {sound_words}").into();
            if !view.dim && let Some(row) = wire.get_mut("playing_on").filter(|row| row.is_object()) {
                row["about"] = sound_words.into();
            }
        }
        // (The held host's player goes to the screens as the remote view instead.)
        if let Some(object) = wire.as_object_mut() {
            object.remove("host_player");
        }
        // This phone's own row in "Play on": a take is possible from the host shown.
        wire["this_name"] = Here::Phone.this().into();
        wire["may_take"] = rule.and_then(|rule| rule.may_take_from()).is_some().into();
        let here = matches!(view.shown, nexus_core::link::host::Shown::Here);
        wire["this_about"] = host_row_about(here, view.dim, false, brief.playing, Some((&brief.title, &brief.artist))).into();
        let shown_host = match rule.map(|rule| rule.shown()) {
            Some(nexus_core::link::host::Shown::There { device, .. } | nexus_core::link::host::Shown::Held { device }) => Some(device),
            _ => None,
        };
        wire["host_kind"] = serde_json::to_value(shown_host.and_then(|device|
            self.place_kinds.as_ref().and_then(|(_, kinds)| kinds.get(&device)).copied())).unwrap_or(Value::Null);
        wire
    }

    /// Prompt each peer to read again after a local choice. The notice alone
    /// never authorizes an action against the new player state.
    #[cfg(test)]
    fn announce(&mut self, rows: &[LiveRow], nonce: Nonce, turn: &mut LiveTurn<'_>) -> Option<LiveEffect> {
        self.announce_with_audio(rows, nonce, turn, None)
    }

    fn announce_with_audio(&mut self, rows: &[LiveRow], nonce: Nonce, turn: &mut LiveTurn<'_>, steer_audio: Option<(u64, bool)>) -> Option<LiveEffect> {
        let stamp = self.news_stamp(turn, steer_audio)?;
        if self.telling.is_empty() && self.news.due(stamp, rows.len(), turn.now_ms) {
            self.told = Some((stamp, turn.now_ms));
            self.telling.extend(rows.iter().map(|row| row.peer));
        }
        self.telling.pop_front().and_then(|peer| self.device.publish(peer, nonce, Want::Brief, turn))
    }

    /// The peers an ordinary notice of this state is still owed to (queued, or held back by
    /// its spacing): that notice carries the sound itself (core's `publish_sound`).
    fn ordinary_pending(&self, rows: &[LiveRow], turn: &LiveTurn<'_>, steer_audio: Option<(u64, bool)>) -> Vec<LivePeer> {
        if !self.telling.is_empty() {
            return self.telling.iter().copied().collect();
        }
        match self.news_stamp(turn, steer_audio) {
            Some(stamp) if self.news.pending(stamp, rows.len()) => rows.iter().map(|row| row.peer).collect(),
            _ => Vec::new(),
        }
    }

    /// C48: core sends at most one sound notice a second to each peer and keeps no deadline
    /// for one it held back; a change of sound wakes the phone once that second has passed.
    fn sound_wake(&mut self, status: Option<SoundStatus>, now_ms: u64) -> Option<u64> {
        if self.sound_seen.is_none_or(|(seen, _)| seen != status) {
            self.sound_seen = Some((status, now_ms));
        }
        self.sound_seen.map(|(_, since)| since.saturating_add(SOUND_NOTICE_WAKE_MS)).filter(|at| *at > now_ms)
    }

    fn news_stamp(&self, turn: &LiveTurn<'_>, steer_audio: Option<(u64, bool)>) -> Option<u64> {
        let facts = turn.player.facts();
        let sounding = facts.sounding_queue == Some(facts.queue_number);
        // A look or command can say Play while buffering. Reserve the unsolicited
        // announcement's rate allowance for the moment the audio really starts.
        if facts.playing && (!sounding || steer_audio.is_some_and(|(_, heard)| !heard)) {
            return None;
        }
        let brief = turn.player.brief();
        let mut stamp = DefaultHasher::new();
        (self.device.rule().generation(), facts.queue_number, self.device.rule().busy(turn.now_ms),
            sounding, facts.can_set_volume, brief.title, brief.artist, self.device.steering()).hash(&mut stamp);
        if let Some((start, _)) = steer_audio {
            start.hash(&mut stamp);
        }
        Some(stamp.finish())
    }

    fn remember_places(&mut self, line: LineId, places: &PlaceList) {
        self.looked.retain(|place, _| places.find(*place).is_some());
        self.place_kinds = Some((line, places.as_slice().iter().map(|row| (row.device, row.kind)).collect()));
    }

    fn take_selection(&mut self, nonce: Option<Nonce>, turn: &mut LiveTurn<'_>) -> Vec<LiveEffect> {
        // Two taps can reach the worker before Compose has drawn the waiting button.
        if self.device.play_here_pending() {
            return Vec::new();
        }
        // P74 (F16): one-host mode's take is bounded, as Windows' "This computer": one deadline
        // from the press through the queue's arrival and loading, one notice when it ends,
        // marked as a take's end. (Steering keeps the plain take: core decides by the mode.)
        nonce.map_or_else(|| vec![LiveEffect::Say(words::NOT_HERE.into())], |nonce| self.device.play_here_with_bounded_wait(nonce, turn))
    }

    fn take_offer(&mut self, press: Option<Nonce>, now_ms: u64) -> Vec<LiveEffect> {
        self.quiet_in_car();
        // The player hides offers while it shows a held host.
        let held = self.device.host_rule().is_some_and(|rule|
            matches!(rule.shown(), nexus_core::link::host::Shown::Held { .. }));
        let taken = press.filter(|press| !held && Some(*press) == self.device.host_trouble_press())
            .and_then(|_| self.device.host_take_offer(now_ms));
        let Some(taken) = taken else {
            return vec![LiveEffect::Say(words::STEERING_VIEW_CHANGED.into())];
        };
        if let Some(side) = self.host.as_mut() {
            side.offer_taken = Some(now_ms);
        }
        self.offer = Some(taken);
        Vec::new()
    }

    fn begin_continue(&mut self, press: u64, source: DeviceId, nonce: Option<Nonce>, turn: &mut LiveTurn<'_>) -> Vec<LiveEffect> {
        if self.continuing.is_some() || self.device.play_here_pending() {
            self.device.let_go();
            self.continue_result = Some((press, "declined"));
            return Vec::new();
        }
        let Some(effects) = self.device.continue_from(source, nonce, turn) else {
            self.continue_result = Some((press, "pickup"));
            return Vec::new();
        };
        if let Some(nonce) = nonce {
            self.continuing = Some(ContinueMove { press, nonce, cancelled: false });
        } else {
            self.continue_result = Some((press, "declined"));
        }
        effects
    }

    fn continuing_pull(&self, work: u64) -> bool {
        self.pulls.get(work).zip(self.continuing.as_ref())
            .is_some_and(|(id, moving)| moving.nonce == id.nonce && !moving.cancelled)
    }

    fn finish_continue(&mut self, nonce: Nonce, result: &'static str) {
        if let Some(moving) = self.continuing.take_if(|moving| moving.nonce == nonce && !moving.cancelled) {
            self.continue_result = Some((moving.press, result));
        }
    }

    fn settle_continue(&mut self) {
        if let Some(moving) = self.continuing.take_if(|moving| !self.device.continuing(moving.nonce))
            && !moving.cancelled
        {
            self.continue_result = Some((moving.press, "declined"));
        }
    }

    fn close_player_line(&mut self, line: LineId, at_ms: u64) -> Vec<LiveEffect> {
        self.like_outbox.clear();
        self.playlist_outbox.clear();
        if self.incoming_mark.is_some_and(|(key, _)| key.line == line) {
            self.incoming_mark = None;
        }
        if self.place_kinds.as_ref().is_some_and(|(current, _)| *current == line) {
            self.place_kinds = None;
        }
        self.device.close(line, at_ms)
    }

    fn app_host_transport(&mut self, action: ScreenAction, view: Option<u64>, summary: Option<u64>, device: Option<DeviceId>,
        list: Option<&str>, nonce: Option<Nonce>, turn: &mut LiveTurn<'_>, staged: &mut Vec<Value>,
    ) -> Vec<LiveEffect> {
        use nexus_core::link::host::Shown;

        if self.device.host_rule().and_then(|rule| rule.held_view_deadline()).is_some_and(|at| turn.now_ms >= at) {
            self.device.host_tick(turn.now_ms);
        }
        let capture = view.and_then(|handle| self.views.get(handle));
        let aimed_at = device.or_else(|| capture.map(|view| view.peer.device));
        let current = self.device.host_rule().map(|rule| rule.shown());
        let lookup = matches!(action, ScreenAction::CheckQueue { .. });
        if let Some(Shown::Held { device }) = current
            && (lookup || aimed_at == Some(device))
        {
            let name = self.device.host_view(turn.now_ms, turn.authorized).and_then(|view| view.host_name);
            return self.hand_back(staged, json!({"app_transport": "held", "host_name": name}));
        }
        if self.list_lapsed(list, aimed_at, turn.now_ms, turn.authorized) {
            return self.hand_back(staged, json!({"app_transport": "list_lapsed"}));
        }
        if let ScreenAction::CheckQueue { here } = action {
            // The edit checks the queue and song once the library has supplied its songs.
            let same_player = match current {
                Some(Shown::There { device: host, .. }) => !here && device == Some(host),
                _ => here,
            };
            if !same_player {
                return self.refuse_here(words::STEERING_VIEW_CHANGED);
            }
            staged.push(json!({"app_transport": "queue_lookup"}));
            return Vec::new();
        }
        // P74 item 4b and R18: an add goes to core as Windows' does (`link_host_add`); core decides,
        // and needs no view (its add quotes none: it does not depend on the song playing). With a
        // host shown it goes to core, a view painted or not, unless it was aimed at another device
        // than the host now shown (the host changed between the paint and the press); with no host
        // shown it is refused in core's words for that.
        if let ScreenAction::QueueSongs { songs, next } = &action {
            let Some(Shown::There { device: host, .. }) = current else { return self.refuse_here(words::NOT_HERE) };
            if aimed_at.is_some_and(|aimed| aimed != host) {
                return self.refuse_here(words::STEERING_VIEW_CHANGED);
            }
            let Some(nonce) = nonce else { return self.refuse_here(words::NOT_HERE) };
            return match self.device.add(songs, *next, nonce, turn) {
                Some(effects) => effects,
                None => self.refuse_here(words::NOT_HERE),
            };
        }
        let Some(Shown::There { device, .. }) = current.filter(|_| aimed_at.is_some()) else {
            return self.refuse_here(words::STEERING_VIEW_CHANGED);
        };
        if aimed_at != Some(device) {
            return self.refuse_here(words::STEERING_VIEW_CHANGED);
        }
        if matches!(action, ScreenAction::TakeHere) {
            let current = self.device.selected_peer().is_some_and(|peer|
                peer.device == device && (turn.authorized)(peer, turn.now_ms));
            return if current {
                self.take_selection(nonce, turn)
            } else {
                self.refuse_here(words::STEERING_VIEW_CHANGED)
            };
        }
        // P70 closing round, ruling 1: the bridge never judges a press core could judge. Each
        // press goes to core with what the person saw at finger-down, through the entry Windows
        // uses (`src/link.rs`, `link_press_view_from`): core guards it against that view, chains
        // it behind an outstanding press of this device's, and says why in its own words when it
        // refuses. The bridge refuses by itself only when there is nothing to hand over.
        let transport = match &action {
            ScreenAction::Transport(press @ (Press::Next | Press::Previous | Press::Play(_) | Press::Toggle)) => Some(*press),
            _ => None,
        };
        // Painted from core's summary while the Full catches up: the summary that surface
        // painted (rule A), never the latest.
        let painted = summary.and_then(|handle| self.summaries.get(handle)).cloned()
            .filter(|summary| summary.peer.device == device);
        if capture.is_none()
            && let (Some(press), Some(summary)) = (transport, painted)
        {
            let Some(nonce) = nonce else { return self.refuse_here(words::NOT_HERE) };
            return self.device.press_on_host_player(None, Some(&summary.aim()), press, nonce, turn);
        }
        let Some(capture) = capture else {
            return self.refuse_here(words::STEERING_VIEW_CHANGED);
        };
        let Some(nonce) = nonce else { return self.refuse_here(words::NOT_HERE) };
        match action {
            // Next, Play and Pause are guarded by the captured song (core's `ShownSong`); Previous
            // goes on to `press_on_player` inside core, as on Windows.
            ScreenAction::Transport(press) if transport.is_some() =>
                self.device.press_on_host_player(Some(capture), None, press, nonce, turn),
            // A row, a seek, a queue edit: core quotes the captured view's version for each.
            ScreenAction::Transport(press) => self.device.press_on_player(Some(capture), press, nonce, turn),
            // (An add went to core above; a lookup and a take were answered above too.)
            ScreenAction::QueueSongs { .. } | ScreenAction::CheckQueue { .. } | ScreenAction::TakeHere =>
                self.refuse_here(words::STEERING_VIEW_CHANGED),
        }
    }

    fn screen_action(device: &mut LiveDevice, action: ScreenAction, capture: Option<&RemoteView>,
        nonce: Nonce, turn: &mut LiveTurn<'_>, refused_here: &std::cell::Cell<bool>) -> Vec<LiveEffect> {
        let refuse = || {
            refused_here.set(true);
            vec![LiveEffect::Say(words::STEERING_VIEW_CHANGED.into())]
        };
        match action {
            ScreenAction::Transport(press) => device.press_on_player(capture, press, nonce, turn),
            ScreenAction::QueueSongs { songs, next } => device.add(&songs, next, nonce, turn).unwrap_or_else(refuse),
            ScreenAction::CheckQueue { .. } | ScreenAction::TakeHere => refuse(),
        }
    }

    fn act(&mut self, event: Event, nonce: Option<Nonce>, turn: &mut LiveTurn<'_>) -> Vec<LiveEffect> {
        match event {
            Event::Ingress | Event::Tick | Event::PrepareMark { .. } | Event::HostControl { .. }
            | Event::TakeOffer { .. } => Vec::new(),
            Event::ClearTrouble => {
                self.device.host_clear_trouble();
                Vec::new()
            }
            Event::QueueViewChanged => vec![LiveEffect::Say(words::STEERING_VIEW_CHANGED.into())],
            // (One-host mode hands the line no "leaving" from here: core's line writes it from the
            // paused phone's deadline, and the line driver's leave-now for sign-out and closing.)
            Event::Leave => { self.like_outbox.clear(); self.playlist_outbox.clear(); self.device.let_go(); Vec::new() }
            Event::LikeSettled { id } => { self.like_outbox.note(&id, turn.now_ms); Vec::new() }
            Event::PlaylistSettled { id } => { self.playlist_outbox.note(id.as_deref(), turn.now_ms); Vec::new() }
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
            Event::Choose { row } => self.rows.get(row).zip(nonce).map_or_else(Vec::new, |(&peer, nonce)| {
                let effects = self.device.choose(peer, false, nonce, turn);
                if self.device.selected_peer() == Some(peer) {
                    let device = VolumeDevice::from(peer);
                    self.volume_unknown = self.volume_unknown.filter(|unknown| *unknown == device);
                    self.volume_recovery = self.volume_recovery.take().filter(|recovery| recovery.device == device);
                    self.volume_recovered = self.volume_recovered.filter(|recovered| VolumeDevice::from(*recovered) == device);
                    self.volume_shown = self.volume_shown.filter(|(shown, _)| *shown == device);
                }
                effects
            }),
            Event::PauseRow { row } => self.rows.get(row).zip(nonce).map_or_else(Vec::new, |(&peer, nonce)|
                self.device.pause_row(peer, nonce, turn)),
            Event::SteerControl { row, view, action, summary, .. } => {
                let refused = &self.refused_here;
                let changed = || {
                    refused.set(true);
                    vec![LiveEffect::Say(words::STEERING_VIEW_CHANGED.into())]
                };
                let Some(peer) = row.and_then(|row| self.rows.get(row)).copied() else { return changed() };
                if Some(peer) != self.device.selected_peer() || !(turn.authorized)(peer, turn.now_ms) {
                    return changed();
                }
                let captured = view.and_then(|handle| self.views.get(handle));
                if view.is_some() && captured.is_none_or(|capture| capture.peer != peer) {
                    return changed();
                }
                // Rule A in steer mode (second closing round), on C50: a transport press begun
                // on core's summary goes through core's summary-bound entry with the aim that
                // surface painted (its version and song), never as a bare row aimed at whatever
                // is current by then. Core checks that aim, or links the press to the one before
                // it (presses in a row), and says why when it cannot.
                if view.is_none()
                    && let Some(handle) = summary
                    && let ScreenAction::Transport(press @ (Press::Next | Press::Previous | Press::Play(_) | Press::Toggle)) = &action
                {
                    let Some(painted) = self.summaries.get(handle).filter(|summary| summary.peer == peer).cloned() else {
                        return changed();
                    };
                    let Some(nonce) = nonce else { return changed() };
                    return self.device.press_on_summary(&painted.aim(), *press, nonce, turn);
                }
                let Some(nonce) = nonce else { return changed() };
                Self::screen_action(&mut self.device, action, captured, nonce, turn, &self.refused_here)
            }
            Event::Press { view: Some(handle), origin: PhoneOrigin::App, input: PhoneInput::Control(press @ Press::Move(..)) } => {
                match (self.views.get(handle), nonce) {
                    (Some(view), Some(nonce)) => self.device.press(Some(view), press, nonce, turn),
                    (None, _) => self.refuse_here(words::STEERING_VIEW_CHANGED),
                    _ => Vec::new(),
                }
            }
            Event::Press { view, origin, input } => {
                let decision = self.device.routing(turn.now_ms, false, turn.authorized).decide(origin, input);
                match decision.action() {
                    PhoneAction::Remote(press) => {
                        let captured = view.and_then(|handle| self.views.get(handle));
                        if view.is_some() && captured.is_none() {
                            self.refuse_here(words::STEERING_VIEW_CHANGED)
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
            Event::HardwareVolume { row, direction, intervals, repeat, key } => {
                Nonce::from_hex(&key).map_or_else(Vec::new, |nonce|
                    self.hardware_volume(HardwareKey { row, direction, intervals, nonce }, repeat, turn))
            }
            #[cfg(test)]
            Event::VolumeKey { row, to, key, depends_on } => {
                let Some(nonce) = Nonce::from_hex(&key) else { return Vec::new(); };
                let Some(&peer) = self.rows.get(row).filter(|peer| Some(**peer) == self.device.selected_peer()) else {
                    self.volume_key_discarded = Some(nonce);
                    return Vec::new();
                };
                let based_on_failed_key = self.volume_key.as_ref().is_some_and(|previous|
                    previous.peer == peer && previous.status == VolumeStatus::Failed
                        && depends_on.as_deref().and_then(Nonce::from_hex) == Some(previous.nonce));
                let may_send = !based_on_failed_key && (turn.authorized)(peer, turn.now_ms)
                    && !self.device.volume_steps_ready(turn.now_ms, turn.authorized)
                    && self.device.host_route(HostPressed::Transport) != Some(Route::Disabled);
                self.volume_key = Some(VolumeKey { peer, nonce, status:
                    if may_send { VolumeStatus::Queued } else { VolumeStatus::Failed },
                });
                if may_send { self.device.press_on_player(None, Press::Volume(to), nonce, turn) } else { Vec::new() }
            }
            Event::Play { row, songs, start, context, list } => {
                if self.rows.get(row).copied().zip(self.device.selected_peer()).is_some_and(|(seen, now)| seen == now) {
                    // C48: the start's list goes with it (core keeps it only for a peer that
                    // confirmed list identity, and drops it to fit).
                    let list = list.as_deref().and_then(SourceList::from_route_key);
                    nonce.and_then(|nonce| self.device.play_from(&songs, start, &context, list, nonce, turn)).unwrap_or_default()
                } else {
                    self.refuse_here(words::STEERING_VIEW_CHANGED)
                }
            }
            Event::PlayHere { peer } => {
                let selected = self.device.selected_peer().filter(|selected| (turn.authorized)(*selected, turn.now_ms));
                if self.host.is_none() && peer.zip(selected).is_some_and(|(painted, selected)| painted.identifies(selected)) {
                    self.take_selection(nonce, turn)
                } else {
                    vec![LiveEffect::Say(words::STEERING_VIEW_CHANGED.into())]
                }
            }
            Event::ContinueHere { press, device } => {
                let Some(device) = DeviceId::new(device) else {
                    self.device.let_go();
                    self.continue_result = Some((press, "declined"));
                    return Vec::new();
                };
                self.begin_continue(press, device, nonce, turn)
            }
            Event::CancelContinue { press } => {
                if let Some(moving) = self.continuing.as_mut().filter(|moving| moving.press == press) {
                    moving.cancelled = true;
                }
                Vec::new()
            }
            Event::FinishWork { work, found } => self.work.remove(work).map_or_else(Vec::new, |id| {
                let library = Available(found.iter().cloned().collect());
                self.device.finish(id, &library, &found, turn)
            }),
            Event::FinishPull { work, found } => self.pulls.remove(work).map_or_else(Vec::new, |id| {
                if self.continuing.as_ref().is_some_and(|moving| moving.nonce == id.nonce && moving.cancelled) {
                    self.device.lookup_busy(id, turn);
                    Vec::new()
                } else {
                    self.device.finish_pull(id, &Available(found.into_iter().collect()), turn)
                }
            }),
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
                self.drain_press_outcomes();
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
                // C48: a start's list (`with.list`, from a peer that confirmed it), for the
                // app to check against this account's library while it looks the songs up.
                match start_list(&command) {
                    Some(list) => json!({"work": {"handle": handle, "command": command, "list": list}}),
                    None => json!({"work": {"handle": handle, "command": command}}),
                }
            }
            LiveEffect::LoadPull { id, queue } => {
                let handle = self.pulls.remember(id);
                json!({"load_pull": {"handle": handle, "queue": queue}})
            }
            LiveEffect::ContinueSaved(_) | LiveEffect::Continued(_) => return None,
            LiveEffect::WriteMark(request) => {
                let key = request.key();
                let handle = self.keys.remember(key);
                let peer = self.incoming_mark.filter(|(incoming, _)| *incoming == key).map(|(_, peer)| peer);
                self.marks.insert(handle, request);
                json!({"write_mark": {"handle": handle, "player": key.player, "reply_peer": peer}})
            }
            LiveEffect::UndoMark(key) => {
                let handle = self.keys.remember(key);
                let compare = self.installed.remove(&handle).and_then(|(installed_key, installed)|
                    installed.compare_and_undo(key, key.player.queue_number, Some(installed_key))
                        .map(|previous| previous.map(str::to_owned))
                );
                json!({"undo_mark": {"handle": handle, "previous": compare.flatten()}})
            }
            LiveEffect::Send { line, peer, until_ms } => {
                // Client::call_json takes the complete checked frame as body text. An Ask's
                // local deadline (C49, the request's own, on the turn's monotonic clock) goes
                // with it to the line's `peer` event, unchanged: the account turn hands the
                // writer `write_by_ms` beside the Ask's text.
                let frame = ClientFrame::Peer(peer).encode().ok()?;
                let mut send = json!({"line": line, "frame": std::str::from_utf8(frame.bytes()).ok()?});
                if let Some(until_ms) = until_ms {
                    send["until_ms"] = until_ms.into();
                }
                json!({"send": send})
            }
            // C36: core's record of this notice, taken in the turn it was said; a refusal's one
            // line goes to the app for the account's own record (P43 item 3).
            LiveEffect::Say(words) => {
                let said = self.device.said(&words);
                say_effect(&words, &said)
            }
            // (Core says these only on a PC; the record travels with the words.)
            LiveEffect::PressNotice(said) => say_effect(&said.words, &said),
            LiveEffect::ScopedRefusal(refusal) => {
                let mut notice = say_effect(&refusal.said.words, &refusal.said);
                notice["generation"] = refusal.account_generation.into();
                json!({"scoped_refusal": notice})
            }
            LiveEffect::PressRefused { .. } | LiveEffect::PressRoutedHere { .. } | LiveEffect::PressOutcomesLost => return None,
            LiveEffect::PauseMarked(_) | LiveEffect::Answered { .. } | LiveEffect::NotDelivered(_) | LiveEffect::Unknown(_)
                | LiveEffect::VolumeApplied { .. } | LiveEffect::LikeHint { .. } | LiveEffect::PlaylistHint { .. } => return None,
        })
    }
}

/// P74: whether core's summary names the very entry this Full shows: the same peer and queue,
/// and the same song by its ID (by its title and artist from a peer that gives none). Windows'
/// `seek_entry` makes the same test before it keeps a drag through a summary. (Core marks such a
/// Full stale once the newer version is known; its lines are still that entry's.)
/// P74 R11: a painted song this near its end when another summary of the player comes has ended.
const SONG_END_MS: u64 = 1_500;

/// P74 R8: where a seek pressed here let go, on which player and version.
#[derive(Debug, Clone, Copy)]
struct SeekHold {
    peer: LivePeer,
    against: Against,
    to_ms: u64,
    nonce: Nonce,
    /// P74b: sent from waiting (against the Full that ended the first's hold): no newer Full
    /// follows to end it, so the player's own refusal of it ends it.
    from_waiting: bool,
    /// P79: the version the first of this run of seeks let go here was let go on (its own, or an
    /// earlier seek's whose Full this one was sent against).
    chain_from: Against,
}

/// P79b: see `seek_run`.
#[derive(Debug, Clone)]
struct SeekRun {
    peer: LivePeer,
    nonces: Vec<Nonce>,
    /// The versions the player's "done" for those seeks said they made.
    made: Vec<Against>,
}

impl SeekRun {
    /// A seek of this run made that version of that player (by generation and queue: the
    /// minute can move on by itself).
    fn made_it(&self, peer: LivePeer, version: Against) -> bool {
        self.peer == peer && self.made.iter().any(|made|
            made.at.generation == version.at.generation && made.queue_number == version.queue_number)
    }
}

/// P79: see `seek_settled`.
#[derive(Debug, Clone, Copy)]
struct SeekSettled {
    peer: LivePeer,
    from: Against,
    to: Against,
}

/// P74 third round (T2): a seek let go while another let go here still waits on that player.
#[derive(Debug, Clone)]
struct SeekWanted {
    peer: LivePeer,
    /// Where, in seconds.
    to: f64,
    /// The song it was let go on (the Full's), by id: it is never sent to another.
    song: Option<String>,
    /// P74b F3: and the queue it was let go on: never sent to the same song in another queue.
    queue_number: u64,
    /// P74b F1: when it was let go.
    at_ms: u64,
    /// Where the seek that holds was let go: the bar goes back there if this one is dropped.
    held_ms: u64,
    /// P74b F1: something else was pressed here on a player since.
    pressed_since: bool,
}

/// P74b F1: how long a seek let go may wait for the first seek's Full before it is dropped.
/// The PC answers a seek "done" and core asks its Full at once, so the Full comes one round
/// trip later (well under a second on the walks). Core's next Full look is 5 s on
/// (`LOOK_EVERY_MS`): waiting for that would send a seek the person may have moved on from,
/// so the bound is shorter than one look, 3 s.
const SEEK_WAITS_MS: u64 = 3_000;

/// P74b F1: an event that presses something on a player here (a newer version of it may be
/// this phone's own doing).
fn presses_a_player(event: &Event) -> bool {
    matches!(event, Event::Press { .. } | Event::HostControl { .. } | Event::SteerControl { .. }
        | Event::HardwareVolume { .. } | Event::Takeover { .. } | Event::Play { .. }
        | Event::PlayHere { .. } | Event::ContinueHere { .. } | Event::PauseRow { .. } | Event::Choose { .. }
        | Event::TakeOffer { .. })
}

/// A player version's place in that player's order (as `RemotePreview` reads it).
fn version_order(against: Against) -> (u64, u64, u64) {
    (against.at.generation, against.queue_number, against.at.minute)
}

fn summary_names_the_full(view: &RemoteView, summary: &SteeringSummary) -> bool {
    view.peer == summary.peer && view.against.queue_number == summary.against.queue_number
        && view.player.full.now.as_ref().is_some_and(|entry| summary.entry.as_deref().map_or_else(
            || entry.title == summary.title && entry.artist == summary.artist,
            |id| entry.id == id))
}

/// The one-host device list's second line for a row (P87, matching Windows C74): only the
/// host carries a song line, in one format whichever device it is (`Title — Artist`, or
/// `Paused · Title — Artist`).
fn host_row_about(
    is_host: bool, dimmed: bool, waiting: bool, playing: bool, song: Option<(&str, &str)>,
) -> String {
    if !is_host || dimmed {
        return String::new();
    }
    if waiting {
        return words::WAITING_FOR_DEVICE.into();
    }
    let Some((title, artist)) = song.filter(|(title, _)| !title.is_empty()) else {
        return String::new();
    };
    let track = if artist.is_empty() { title.to_owned() } else { format!("{title} \u{2014} {artist}") };
    if playing { track } else { format!("Paused \u{b7} {track}") }
}

/// When the bridge is to be woken next (P44): the app's own times while still ahead (a passed
/// one has been done, or is done again on its own turn), and **core's deadlines always**, one
/// already passed being due now. Core's `next_deadline_ms` is the earliest of all its deadlines,
/// so dropping a passed one dropped every other with it (W31's review). A wake that stays due
/// after the turn that drove it is the app's clock's to hold back (`PhoneLink`'s backstop).
fn wake_at(own: impl IntoIterator<Item = Option<u64>>, cores: impl IntoIterator<Item = Option<u64>>, now_ms: u64) -> Option<u64> {
    own.into_iter().flatten().filter(|at| *at > now_ms)
        .chain(cores.into_iter().flatten().map(|at| at.max(now_ms)))
        .min()
}

/// A notice for the app: its words, and for a refusal core's one line of who decided and why
/// (`Said::refusal_line`, the device's name escaped), which the app keeps per account (P43).
fn say_effect(words: &str, said: &nexus_core::link::notice::Said) -> Value {
    let mut notice = match said.refusal_line() {
        Some(line) => json!({"say": words, "refusal": line}),
        None => json!({"say": words}),
    };
    // P74 (F16 M6): core's typed marks, never read back from the words. A take's end ("nothing
    // was moved") goes once this phone plays; a notice that says this phone plays ends any.
    if said.take_end {
        notice["take_end"] = true.into();
    }
    if said.plays_here {
        notice["plays_here"] = true.into();
    }
    notice
}

/// One-host mode: the writer's fence, set on the app's side before the player is stopped
/// (`set`), or lifted for a stop that stopped being due without being carried out.
fn fence_player(vm: &JavaVM, port: &GlobalRef, act: Act, set: bool) {
    let Ok(mut env) = vm.get_env() else { return };
    let number = JValue::Long(i64::from_ne_bytes(act.get().to_ne_bytes()));
    let _ = env.call_method(port.as_obj(), if set { "fenceActivation" } else { "fenceLifted" }, "(J)V", &[number]);
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
}

fn read_steered_player(vm: &JavaVM, port: &GlobalRef) -> Option<PlayerState> {
    let mut env = vm.get_env().ok()?;
    let outcome = env.with_local_frame(4, |env| {
        let output = env.call_method(port.as_obj(), "readSteeredPlayer", "()[B", &[])?.l()?;
        if output.is_null() {
            return Ok(None);
        }
        env.convert_byte_array(JByteArray::from(output)).map(Some)
    });
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
    serde_json::from_slice(&outcome.ok()??).ok()
}

/// C48: the list a start named (`with.list`), by its route key; never a give's, a pull's or an
/// add's (core strips it from those, and from a peer that did not confirm it).
fn start_list(command: &Command) -> Option<String> {
    match command {
        Command::Adopt(adopt) | Command::PlayThis(adopt) => adopt.list.as_ref().map(SourceList::route_key),
        _ => None,
    }
}

/// What the app's player is handed to carry out (`LinkSide.PlayerCommand`).
fn apply_input(command: &Command, ready: &Ready, who: Who, revision: u64, claim: bool, continuing: bool, reply_peer: Option<LivePeer>) -> Value {
    let mut input = json!({
        "command": command, "ready": ready, "who": who, "revision": revision, "claim": claim, "continuing": continuing,
        "reply_line": reply_peer.map(|peer| peer.line), "reply_peer": reply_peer,
    });
    if let Some(list) = start_list(command) {
        input["list"] = list.into();
    }
    input
}

fn apply_player(vm: &JavaVM, port: &GlobalRef, command: &Command, ready: &Ready, who: Who, revision: u64, claim: bool, continuing: bool, reply_peer: Option<LivePeer>) -> Option<ApplyResult> {
    let input = serde_json::to_vec(&apply_input(command, ready, who, revision, claim, continuing, reply_peer)).ok()?;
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

#[derive(Deserialize)]
struct PlayerAuthority {
    machine: u64,
    now_ms: u64,
    line: LineId,
    place: String,
    device: u64,
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusLinkPeerAllowed<'l>(
    env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>,
) -> jbyteArray {
    call_private(env, input, |given: PlayerAuthority| {
        let PlayerAuthority { machine, now_ms, line, place, device } = given;
        let Some(place) = PlaceId::from_hex(&place) else { return Ok(false) };
        let Some(device) = DeviceId::new(device) else { return Ok(false) };
        Ok(link_authorized(machine, LivePeer { line, place, device }, now_ms))
    })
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
        let apply = |command: &Command, ready: &Ready, who, revision, claim, continuing, reply_peer|
            apply_player(&vm, &port, command, ready, who, revision, claim, continuing, reply_peer);
        let fence = |act: Act, set: bool| fence_player(&vm, &port, act, set);
        let read = || read_steered_player(&vm, &port);
        let other_host_named = |generation: u64| {
            let Ok(mut env) = vm.get_env() else { return };
            let number = JValue::Long(i64::from_ne_bytes(generation.to_ne_bytes()));
            let _ = env.call_method(port.as_obj(), "otherHostNamed", "(J)V", &[number]);
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
        };
        let output = phone.lock().map_err(|_| UNAVAILABLE)?
            .turn_with_reply_read(input, &apply, &fence, &read, &other_host_named);
        Ok(output)
    })
}

/// P34: a search over sequences through the full `Phone::turn` (see that file).
#[cfg(test)]
#[path = "link_search.rs"]
mod search;

#[cfg(test)]
#[path = "link_steer_tests.rs"]
mod steer_tests;

#[cfg(test)]
#[path = "link_recovery_tests.rs"]
mod recovery_tests;

#[cfg(test)]
mod tests {
    use super::*;
    use nexus_core::{
        link::{bind::MarkedPeer, message::LiveState},
        nexus::{account::Name, line::{self, Payload, ToPeer}, proto::Speaks},
    };

    /// P44 (W31's review): a deadline core has let pass wakes the bridge at once, and is never
    /// dropped with the others; the app's own passed times are dropped as before.
    #[test]
    fn a_passed_deadline_from_core_wakes_at_once_and_keeps_the_others() {
        let now = 10_000;
        // Core's earliest deadline passed: due now, whatever else is ahead.
        assert_eq!(wake_at([Some(now + 5_000)], [Some(now - 300), Some(now + 2_000)], now), Some(now));
        // Not passed: the earliest of everything, as before.
        assert_eq!(wake_at([Some(now + 5_000)], [Some(now + 2_000), None], now), Some(now + 2_000));
        assert_eq!(wake_at([Some(now + 250)], [Some(now + 2_000)], now), Some(now + 250));
        // The app's own passed time is dropped; the others stand.
        assert_eq!(wake_at([Some(now - 1), Some(now + 900)], [None], now), Some(now + 900));
        assert_eq!(wake_at([Some(now - 1)], [None, None], now), None);
        // Before: a passed value from core was filtered out with `*at > now`, so this was None.
        assert_eq!(wake_at([None], [Some(0)], now), Some(now));
    }

    /// P43 item 3 (C36 for the phone): a refusal reaches the app with core's one line of who
    /// decided and why, the device's name escaped so it stays one line of the account's file; a
    /// notice with no refusal is its words alone, as before.
    #[test]
    fn a_refusal_goes_to_the_app_with_its_one_line_and_a_plain_notice_without() {
        use nexus_core::link::notice::{Reason, Said};
        let words = "Pocket couldn't play that. Still playing here.";
        let mut said = Said::plain(words);
        said.name = "Pocket \"Mini\"\nTwo".into();
        said.reason = Some(Reason::device_state("cannot"));
        let value = say_effect(words, &said);
        assert_eq!(value["say"], words);
        let line = value["refusal"].as_str().unwrap();
        assert_eq!(line, r#"refused: "Pocket \"Mini\"\nTwo"; decided by the other device; cause cannot"#);
        assert!(!line.contains('\n'));
        assert_eq!(say_effect(words, &Said::plain(words)), json!({"say": words}));
        // Through the bridge: a notice core kept no record of comes out as the words alone.
        let mut phone = Phone::new(None);
        assert_eq!(phone.effect(LiveEffect::Say("Hello".into())), Some(json!({"say": "Hello"})));
    }

    struct WaitingPhone {
        phone: Phone,
        line: LineId,
        full: line::FromPeer,
        first_full_offer: Option<u64>,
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
            let mut phone = Phone::new(None);
            phone.device.ready(line, ready(own.place), 0);
            let mut pc = LiveDevice::new(Here::Pc);
            pc.ready(line, ready(den.place), 0);
            let mut pc_player = Player::new(
                PlayerState { queue_number: 5, playing: true, sounding_queue: Some(5), accepts_control: true, ..Default::default() },
                &|_, _, _, _, _| unreachable!(),
        );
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
            let first_full_offer = serde_json::from_slice::<Value>(ask.payload.bytes()).unwrap()["applied_v1"].as_u64();
            Self { phone, line, full: answer(ask), first_full_offer }
        }

        fn nonce(id: u8) -> Nonce { Nonce::from_bytes([id; 16]) }

        fn turn<T>(now_ms: u64, run: impl FnOnce(&mut LiveTurn<'_>) -> T) -> T {
            let mut player = Player::new(PlayerState::default(), &|_, _, _, _, _| unreachable!());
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

        fn play_here(&mut self, id: u8) -> Vec<LiveEffect> {
            self.act(Event::PlayHere { peer: Some(PaintedPeer {
                line: self.line, place: self.full.from.to_hex(), device: self.full.device.get(),
            }) }, id)
        }

        fn act(&mut self, event: Event, id: u8) -> Vec<LiveEffect> {
            Self::turn(2, |turn| self.phone.act(event, Some(Self::nonce(id)), turn))
        }

        fn release(&mut self, at: u64) -> Vec<LiveEffect> {
            Self::turn(at, |turn| self.phone.device.receive(MarkedPeer::at_ingress(self.line, self.full.clone()), turn))
        }
    }

    #[test]
    fn phone_offers_steps_and_sends_a_notch_after_confirmation() {
        let mut link = WaitingPhone::new();
        // The steer offer: volume and steps, and since C48 the four player facts (119). A peer
        // that confirms only the volume bits (17) still gets the notch.
        assert_eq!(link.first_full_offer, Some(119));
        let mut full: Value = serde_json::from_slice(link.full.payload.bytes()).unwrap();
        full["applied"] = json!({"mask": 17, "sample": 1});
        full["full"]["volume"] = json!(0.8);
        full["can_set_volume"] = json!(true);
        link.full.payload = line::Payload::read(&serde_json::to_vec(&full).unwrap()).unwrap();
        link.release(2);
        let peer = link.phone.device.selected_peer().unwrap();
        let row = link.phone.rows.remember(peer);
        let key = WaitingPhone::nonce(9);
        let event = serde_json::from_value(json!({"hardware_volume": {"row": row, "direction": -1, "intervals": 15, "repeat": false, "key": key.to_hex()}})).unwrap();
        let sent = WaitingPhone::send(&link.act(event, 10));
        let payload: Value = serde_json::from_slice(sent.payload.bytes()).unwrap();
        assert_eq!(payload["do"], "volume_step");
        assert_eq!(payload["with"], json!({"count": -1}));
        assert_eq!(sent.nonce, key);

        let mut state = full;
        state.as_object_mut().unwrap().remove("full");
        state["applied"] = json!({"sample": 2, "volume": 0.75});
        let answer = line::FromPeer {
            number: sent.number,
            nonce: key,
            payload: line::Payload::read(&serde_json::to_vec(&json!({"changed": true, "state": state})).unwrap()).unwrap(),
            ..link.full.clone()
        };
        WaitingPhone::turn(3, |turn| {
            let effects = link.phone.device.receive(nexus_core::link::bind::MarkedPeer::at_ingress(link.line, answer), turn);
            link.phone.press_effects(effects);
            assert_eq!(link.phone.device.steering_volume(turn.now_ms, turn.authorized), Some((0.75, true)));
        });
        assert_eq!(link.phone.volume_steps_ended, vec![(key, row, VolumeEnd::Applied)]);
        link.phone.settle_volume_step(&LiveEffect::Unknown(AskId { peer, number: sent.number.unwrap(), nonce: key }), false);
        assert_eq!(link.phone.volume_steps_ended.len(), 1);
    }

    #[test]
    fn lost_step_outcomes_end_the_unresolved_keys_once() {
        let mut link = WaitingPhone::new();
        let peer = link.phone.device.selected_peer().unwrap();
        let row = link.phone.rows.remember(peer);
        let first = WaitingPhone::nonce(12);
        let second = WaitingPhone::nonce(13);
        link.phone.volume_steps.extend([(first, (peer, row)), (second, (peer, row))]);
        let id = AskId { peer, number: link.full.number.unwrap(), nonce: first };
        link.phone.settle_volume_step(&LiveEffect::Answered { id, answer: Some(LiveAnswer::AlreadySo) }, false);
        link.phone.settle_volume_step(&LiveEffect::PressOutcomesLost, false);
        link.phone.settle_volume_step(&LiveEffect::Answered {
            id: AskId { nonce: second, ..id }, answer: Some(LiveAnswer::Changed),
        }, false);
        assert!(link.phone.volume_steps.is_empty());
        assert_eq!(link.phone.volume_steps_ended, vec![
            (first, row, VolumeEnd::Applied), (second, row, VolumeEnd::Unknown),
        ]);
    }

    #[test]
    fn a_typed_drop_fails_only_its_own_pending_volume_key() {
        use nexus_core::link::device::PressRefusalReason;

        let mut link = WaitingPhone::new();
        let peer = link.phone.device.selected_peer().unwrap();
        let nonce = WaitingPhone::nonce(21);
        for reason in [PressRefusalReason::QueueFull, PressRefusalReason::OlderView,
            PressRefusalReason::NoVolumePermission, PressRefusalReason::EarlierRefused,
            PressRefusalReason::Expired, PressRefusalReason::Superseded,
            PressRefusalReason::LetGo]
        {
            link.phone.volume_key = Some(VolumeKey { peer, nonce, status: VolumeStatus::Queued });
            let retired = LineId { line_generation: peer.line.line_generation + 1, ..peer.line };
            {
                link.phone.volume_effects(&[LiveEffect::PressRefused {
                    peer: Some(LivePeer { line: retired, ..peer }), line: Some(retired), nonce, reason, announced: false,
                }]);
                assert_eq!(link.phone.volume_key.as_ref().unwrap().status, VolumeStatus::Queued);
                link.phone.volume_effects(&[LiveEffect::PressRefused {
                    peer: Some(peer), line: Some(peer.line), nonce: WaitingPhone::nonce(22), reason, announced: false,
                }]);
                assert_eq!(link.phone.volume_key.as_ref().unwrap().status, VolumeStatus::Queued);
                link.phone.volume_effects(&[LiveEffect::PressRefused {
                    peer: Some(peer), line: Some(peer.line), nonce, reason, announced: false,
                }]);
                assert_eq!(link.phone.volume_key.as_ref().unwrap().status, VolumeStatus::Failed, "{reason:?}");
            }
        }
    }

    #[test]
    fn lost_press_outcomes_fail_pending_volume_without_revoking_applied_volume() {
        let mut link = WaitingPhone::new();
        let peer = link.phone.device.selected_peer().unwrap();
        let nonce = WaitingPhone::nonce(21);
        for (before, after) in [(VolumeStatus::Queued, VolumeStatus::Failed),
            (VolumeStatus::Sent, VolumeStatus::Failed), (VolumeStatus::Applied, VolumeStatus::Applied)]
        {
            link.phone.volume_key = Some(VolumeKey { peer, nonce, status: before });
            link.phone.volume_effects(&[LiveEffect::PressOutcomesLost]);
            assert_eq!(link.phone.volume_key.as_ref().unwrap().status, after);
        }
    }

    #[test]
    fn a_volume_notice_by_itself_never_settles_a_press() {
        let mut link = WaitingPhone::new();
        let peer = link.phone.device.selected_peer().unwrap();
        let nonce = WaitingPhone::nonce(21);
        link.phone.volume_key = Some(VolumeKey { peer, nonce, status: VolumeStatus::Queued });
        link.phone.volume_effects(&[LiveEffect::Say(words::remote_volume_unavailable("Den"))]);
        assert_eq!(link.phone.volume_key.as_ref().unwrap().status, VolumeStatus::Queued);
    }

    #[test]
    fn a_scoped_refusal_preserves_its_own_account_and_record() {
        use nexus_core::link::{device::ScopedRefusal, notice::{Reason, Said}};
        let mut said = Said::plain("The view changed.");
        said.name = "Den".into();
        said.reason = Some(Reason::device_state("changed"));
        let record = said.refusal_line().unwrap();
        let mut phone = Phone::new(None);
        let effect = LiveEffect::ScopedRefusal(ScopedRefusal { account_generation: 23, said });
        assert_eq!(phone.effect(effect), Some(json!({
            "scoped_refusal": {"generation": 23, "say": "The view changed.", "refusal": record}
        })));
    }

    #[test]
    fn a_volume_refusal_does_not_confirm_the_key_over_a_full_received_first() {
        use nexus_core::link::message::{LiveAnswer, Why};

        let mut link = WaitingPhone::new();
        let target = link.phone.device.selected_peer().unwrap();
        let row = link.phone.rows.remember(target);
        let mut state = LiveState::read(&link.full.payload).unwrap();
        state.can_set_volume = true;
        state.full.as_mut().unwrap().volume = 0.8;
        link.full.payload = state.payload().unwrap();
        link.release(2);

        let key = WaitingPhone::nonce(21);
        WaitingPhone::turn(5_004, |turn| {
            let read = link.phone.device.ask(target, LiveAsk::Look(Want::Full), WaitingPhone::nonce(20), turn).unwrap();
            let press = link.phone.act(Event::VolumeKey { row, to: 0.7333333333, key: key.to_hex(), depends_on: None }, None, turn);
            let press = WaitingPhone::send(&press);
            assert!(matches!(LiveAsk::read(&press.payload), Some((LiveAsk::Do { command: Command::Volume { .. }, against }, _)) if against == state.against));

            let read = WaitingPhone::send(&[read]);
            state.against.at.generation += 1;
            state.full.as_mut().unwrap().volume = 0.4;
            let full = line::FromPeer {
                nonce: read.nonce, number: read.number, payload: state.payload().unwrap(), ..link.full.clone()
            };
            let reading = FullVolume {
                id: AskId { peer: target, number: full.number.unwrap(), nonce: full.nonce },
                against: state.against, level: Some(0.4),
            };
            let effects = link.phone.device.receive(MarkedPeer::at_ingress(link.line, full), turn);
            let effects = link.phone.press_effects(effects);
            link.phone.hear_volume(Some(reading), &effects, turn);

            let refusal = line::FromPeer {
                nonce: press.nonce, number: press.number,
                payload: LiveAnswer::Refused(Why::Changed).payload().unwrap(), ..link.full.clone()
            };
            let effects = link.phone.device.receive(MarkedPeer::at_ingress(link.line, refusal), turn);
            assert!(effects.iter().any(|effect| matches!(effect, LiveEffect::Answered {
                id, answer: Some(LiveAnswer::Refused(Why::Changed))
            } if id.nonce == key)));
            link.phone.press_effects(effects);

            let saved = link.phone.volume_reading.as_ref().unwrap();
            assert_eq!(saved.level, Some(0.4));
            assert_eq!(saved.after, None);
            assert_eq!(link.phone.volume_key.as_ref().unwrap().status, VolumeStatus::Failed);

            // A JVM turn already queued behind the ingress still carries the old base.
            let dependent = WaitingPhone::nonce(22);
            let effects = link.phone.act(Event::VolumeKey {
                row, to: 0.6666666667, key: dependent.to_hex(), depends_on: Some(key.to_hex()),
            }, None, turn);
            assert!(effects.is_empty());
            assert_eq!(link.phone.volume_key.as_ref().unwrap().status, VolumeStatus::Failed);
        });
    }

    #[test]
    fn unsuccessful_volume_outcomes_release_the_remembered_level() {
        use nexus_core::link::{WAIT_MS, message::Why};

        for failure in [
            Some(LiveAnswer::Refused(Why::Busy)),
            Some(LiveAnswer::Refused(Why::Cannot)),
            None,
        ] {
            let mut link = WaitingPhone::new();
            let peer = link.phone.device.selected_peer().unwrap();
            let row = link.phone.rows.remember(peer);
            let mut state = LiveState::read(&link.full.payload).unwrap();
            state.can_set_volume = true;
            link.full.payload = state.payload().unwrap();
            link.release(2);
            let key = WaitingPhone::nonce(21);
            let effects = link.act(Event::VolumeKey {
                row, to: 0.7, key: key.to_hex(), depends_on: None,
            }, 20);
            let sent = WaitingPhone::send(&effects);
            link.phone.volume_effects(&effects);

            let effects = match failure {
                Some(answer) => WaitingPhone::turn(3, |turn| {
                    let reply = line::FromPeer {
                        nonce: sent.nonce, number: sent.number, payload: answer.payload().unwrap(), ..link.full.clone()
                    };
                    link.phone.device.receive(MarkedPeer::at_ingress(link.line, reply), turn)
                }),
                None => WaitingPhone::turn(2 + WAIT_MS, |turn| link.phone.device.poll(None, turn)),
            };
            link.phone.press_effects(effects);
            assert_eq!(link.phone.volume_key.as_ref().unwrap().status, VolumeStatus::Failed);
        }
    }

    #[test]
    fn core_drops_the_volume_queued_behind_a_refused_press() {
        use nexus_core::link::message::Why;

        let mut link = WaitingPhone::new();
        let target = link.phone.device.selected_peer().unwrap();
        let row = link.phone.rows.remember(target);
        let mut state = LiveState::read(&link.full.payload).unwrap();
        state.can_set_volume = true;
        link.full.payload = state.payload().unwrap();
        link.release(2);

        let first = WaitingPhone::nonce(21);
        let sent = WaitingPhone::send(&link.act(Event::VolumeKey {
            row, to: 0.7, key: first.to_hex(), depends_on: None,
        }, 20));
        let next = WaitingPhone::nonce(23);
        let queued = link.act(Event::VolumeKey {
            row, to: 0.6, key: next.to_hex(), depends_on: Some(first.to_hex()),
        }, 22);
        assert!(queued.is_empty());
        assert_eq!(link.phone.volume_key.as_ref().unwrap().status, VolumeStatus::Queued);

        WaitingPhone::turn(3, |turn| {
            let refusal = line::FromPeer {
                nonce: sent.nonce, number: sent.number,
                payload: LiveAnswer::Refused(Why::Cannot).payload().unwrap(), ..link.full.clone()
            };
            let effects = link.phone.device.receive(MarkedPeer::at_ingress(link.line, refusal), turn);
            let effects = link.phone.press_effects(effects);
            assert_eq!(link.phone.volume_key.as_ref().unwrap().status, VolumeStatus::Failed);
            assert!(!effects.iter().any(|effect| matches!(effect, LiveEffect::Send { .. })));
        });
    }

    #[test]
    fn a_volume_core_never_stages_is_failed_at_the_enqueue_turn() {
        let mut link = WaitingPhone::new();
        let target = link.phone.device.selected_peer().unwrap();
        let row = link.phone.rows.remember(target);
        link.release(2);
        let effects = link.act(Event::VolumeKey {
            row, to: 0.7, key: WaitingPhone::nonce(21).to_hex(), depends_on: None,
        }, 20);
        assert!(!effects.iter().any(|effect| matches!(effect, LiveEffect::Send { .. })));
        link.phone.press_effects(effects);
        assert_eq!(link.phone.volume_key.as_ref().unwrap().status, VolumeStatus::Failed);
    }

    #[test]
    fn steer_look_uses_the_state_published_after_the_turn_started() {
        let mut link = WaitingPhone::new();
        link.phone.device.let_go();
        let marked = |n| MarkedPeer::at_ingress(link.line, line::FromPeer {
            nonce: WaitingPhone::nonce(n),
            number: nexus_core::nexus::account::RequestId::new(u64::from(n)),
            kind: PeerKind::Ask,
            payload: LiveAsk::Look(Want::Full).payload().unwrap(),
            ..link.full.clone()
        });
        let mut current = PlayerState {
            full: Full {
                position: 0.05,
                now: Some(nexus_core::link::message::Entry {
                    id: "first".into(), title: "First light".into(), duration: 180, ..Default::default()
                }),
                ..Default::default()
            },
            queue_number: 7, playing: true, steer_playing: Some(true),
            ..Default::default()
        };
        let ask = marked(20);
        WaitingPhone::turn(1_050, |turn| {
            let out = link.phone.receive_steered_look(ask, current, turn);
            let state = LiveState::read(&WaitingPhone::send(&out).payload).unwrap();
            assert!(state.playing);
            assert_eq!(state.against.queue_number, 7);
            assert_eq!(state.full.unwrap().position, 0.05);
            assert!(!turn.player.facts().playing);
        });

        current = PlayerState { queue_number: 7, steer_playing: Some(false), ..Default::default() };
        let ask = marked(21);
        WaitingPhone::turn(1_100, |turn| {
            let out = link.phone.receive_steered_look(ask, current, turn);
            assert!(!LiveState::read(&WaitingPhone::send(&out).payload).unwrap().playing);
        });
    }

    #[test]
    fn steer_wait_does_not_spend_the_audio_starts_announcement() {
        let phone = Phone::new(None);
        let showing = Cell::new(true);
        let mut player = Player::new(PlayerState {
            playing: true, queue_number: 7, steer_playing: Some(true), ..Default::default()
        }, &|_, _, _, _, _| None).presenting(&showing);
        let turn = LiveTurn { now_ms: 1_050, authorized: &|_, _| true, player: &mut player };
        assert!(phone.news_stamp(&turn, Some((0, false))).is_none());
        let started = phone.news_stamp(&turn, Some((1, true))).unwrap();
        assert_ne!(phone.news_stamp(&turn, Some((2, true))), Some(started));
    }

    #[test]
    fn steer_next_and_pause_reply_with_intent_without_adding_sound_evidence() {
        use nexus_core::link::message::LiveAnswer;
        let mut link = WaitingPhone::new();
        link.phone.device.let_go();

        for (n, command, playing) in [(20, Command::Next, true), (21, Command::Pause, false)] {
            let full = |id: &str| Full {
                now: Some(nexus_core::link::message::Entry {
                    id: id.into(), title: id.into(), duration: 180, ..Default::default()
                }),
                ..Default::default()
            };
            let state = PlayerState {
                queue_number: 7, playing: true, sounding_queue: Some(7), accepts_control: true,
                full: full("first"), ..Default::default()
            };
            let apply = |command: &Command, _: &Ready, _, _, _| Some(ApplyResult {
                changed: 1,
                player: PlayerState {
                    queue_number: 7, playing: *command == Command::Next,
                    steer_playing: Some(*command == Command::Next),
                    full: full(if *command == Command::Next { "second" } else { "first" }),
                    ..Default::default()
                },
            });
            let showing = Cell::new(false);
            let mut player = Player::new(state, &apply).presenting(&showing);
            let mut turn = LiveTurn { now_ms: 1_000 + u64::from(n), authorized: &|_, _| true, player: &mut player };
            let look = MarkedPeer::at_ingress(link.line, line::FromPeer {
                nonce: WaitingPhone::nonce(n - 10),
                number: nexus_core::nexus::account::RequestId::new(u64::from(n - 10)),
                kind: PeerKind::Ask,
                payload: LiveAsk::Look(Want::Brief).payload().unwrap(),
                ..link.full.clone()
            });
            let out = link.phone.device.receive(look, &mut turn);
            let against = LiveState::read(&WaitingPhone::send(&out).payload).unwrap().against;
            let ask = MarkedPeer::at_ingress(link.line, line::FromPeer {
                nonce: WaitingPhone::nonce(n),
                number: nexus_core::nexus::account::RequestId::new(u64::from(n)),
                kind: PeerKind::Ask,
                payload: LiveAsk::Do { command, against }.payload().unwrap(),
                ..link.full.clone()
            });
            let effects = link.phone.device.receive(ask, &mut turn);
            let [LiveEffect::Work { id, .. }] = effects.as_slice() else {
                panic!("expected an admitted command");
            };
            let work = link.phone.work.remember(*id);
            showing.set(true);
            let out = link.phone.act(Event::FinishWork { work, found: vec![] }, None, &mut turn);
            showing.set(false);
            let payload = WaitingPhone::send(&out).payload;
            assert_eq!(LiveAnswer::read(&payload), Some(LiveAnswer::Changed));
            let reply: Value = serde_json::from_slice(payload.bytes()).unwrap();
            assert_eq!(reply["state"]["playing"], playing);
            assert_eq!(reply["state"]["title"], if playing { "second" } else { "first" });
            assert_eq!(turn.player.facts().sounding_queue, None);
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
    fn continue_here_routes_core_results_to_the_origination_press() {
        for result in ["pickup", "moved"] {
            let mut link = WaitingPhone::new();
            let peer = link.phone.device.selected_peer().unwrap();
            let nonce = WaitingPhone::nonce(3);
            let effects = WaitingPhone::turn(3, |turn| link.phone.begin_continue(41, peer.device, Some(nonce), turn));
            let id = AskId { peer, nonce, number: WaitingPhone::send(&effects).number.unwrap() };
            link.phone.settle_continue();
            assert!(link.phone.continue_result.is_none());
            assert!(link.phone.device.steering().is_none());

            let effect = if result == "pickup" { LiveEffect::ContinueSaved(id) } else { LiveEffect::Continued(id) };
            let settled = link.phone.press_effects(vec![effect]);
            assert!(settled.into_iter().all(|effect| link.phone.effect(effect).is_none()));
            assert_eq!(link.phone.continue_result, Some((41, result)));
        }
    }

    #[test]
    fn only_the_continuation_adoption_keeps_the_offer_during_a_claim() {
        let mut link = WaitingPhone::new();
        let peer = link.phone.device.selected_peer().unwrap();
        let nonce = WaitingPhone::nonce(3);
        let effects = WaitingPhone::turn(3, |turn| link.phone.begin_continue(41, peer.device, Some(nonce), turn));
        let id = AskId { peer, nonce, number: WaitingPhone::send(&effects).number.unwrap() };
        let pull = link.phone.pulls.remember(id);
        let other = link.phone.pulls.remember(AskId { nonce: WaitingPhone::nonce(4), ..id });
        assert!(link.phone.continuing_pull(pull));
        assert!(!link.phone.continuing_pull(other));

        link.act(Event::CancelContinue { press: 41 }, 5);
        assert!(!link.phone.continuing_pull(pull));
    }

    #[test]
    fn continue_here_pickup_for_absent_peer_and_decline_after_expiry() {
        let mut link = WaitingPhone::new();
        let peer = link.phone.device.selected_peer().unwrap();
        let nonce = WaitingPhone::nonce(3);
        WaitingPhone::turn(3, |turn| link.phone.begin_continue(40, DeviceId::new(999).unwrap(), Some(nonce), turn));
        assert_eq!(link.phone.continue_result.take(), Some((40, "pickup")));

        WaitingPhone::turn(4, |turn| link.phone.begin_continue(41, peer.device, Some(nonce), turn));
        WaitingPhone::turn(25_000, |turn| link.phone.device.poll(None, turn));
        link.phone.settle_continue();
        assert_eq!(link.phone.continue_result, Some((41, "declined")));
        assert!(link.phone.device.steering().is_none());
    }

    #[test]
    fn waiting_phone_first_play_here_sends_one_queue_ask_on_full() {
        let mut link = WaitingPhone::new();
        assert!(link.play_here(3).is_empty());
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
    fn waiting_phone_ignores_duplicate_play_here_until_the_selection_is_gone() {
        let mut link = WaitingPhone::new();
        link.play_here(3);
        assert!(link.play_here(4).is_empty());
        let effects = link.release(3);
        assert_eq!(WaitingPhone::send(&effects).nonce, WaitingPhone::nonce(3));
        assert!(effects.iter().all(|effect| !matches!(effect, LiveEffect::Say(words) if words.contains("queued press"))));
        let stale = link.play_here(5);
        assert!(matches!(stale.as_slice(), [LiveEffect::Say(note)] if note == words::STEERING_VIEW_CHANGED));
    }

    #[test]
    fn waiting_phone_expired_lookup_uses_core_words_and_retires_the_reply() {
        let mut link = WaitingPhone::new();
        link.play_here(3);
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
        assert!(link.play_here(10).is_empty());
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
        let mut phone = Phone::new(None);
        phone.device.ready(line, ready(android.place), 0);
        let mut desk = LiveDevice::new(Here::Pc);
        desk.ready(line, ready(pc.place), 0);

        let mut player = Player::new(
            PlayerState { queue_number: 5, playing: true, sounding_queue: Some(5), ..Default::default() },
            &|_, _, _, _, _| unreachable!(),
        );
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
        let mut phone = Phone::new(None);
        phone.device.ready(line, line::Ready {
            place: phone_row.place,
            places: PlaceList::new(vec![phone_row, desk]).unwrap(),
            revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
        }, 10);
        let mut player = Player::new(PlayerState::default(), &|_, _, _, _, _| unreachable!());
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
        let mut player = Player::new(PlayerState::default(), &|_, _, _, _, _| unreachable!());
        let authorized = |_: LivePeer, _: u64| true;
        let mut turn = LiveTurn { now_ms: 10, authorized: &authorized, player: &mut player };
        assert!(phone.steer(peer, &turn));
        let nonce = Nonce::from_bytes([7; 16]);
        let Some(LiveEffect::Send { peer: look, .. }) = phone.ask(peer, LiveAsk::Look(Want::Brief), nonce, &turn) else {
            panic!("no look for the selected PC");
        };
        let mut pc_player = Player::new(
            PlayerState { queue_number: 5, playing: true, sounding_queue: Some(5), ..Default::default() },
            &|_, _, _, _, _| unreachable!(),
        );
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
        let effect = Phone::new(None).effect(LiveEffect::Send { line, peer, until_ms: None }).unwrap();
        let send = &effect["send"];
        assert_eq!(send["line"]["line_generation"], 4);
        let frame = send["frame"].as_str().unwrap();
        assert!(matches!(ClientFrame::read(frame.as_bytes()), Ok(ClientFrame::Peer(_))));
        assert!(send.get("until_ms").is_none(), "a state has no deadline of its own: {send}");
    }

    /// C49: an Ask's local deadline travels with its frame to the line's `peer` event, and the
    /// account turn gives the writer that deadline as `write_by_ms` beside the unchanged text.
    #[test]
    fn an_asks_deadline_goes_with_its_frame_and_comes_back_as_its_write_by() {
        let line = LineId { account_generation: 2, line_generation: 4 };
        let ask = || ToPeer {
            to: PlaceId::from_hex("02020202020202020202020202020202").unwrap(),
            nonce: Nonce::from_hex("03030303030303030303030303030303").unwrap(),
            kind: PeerKind::Ask,
            number: nexus_core::nexus::account::RequestId::new(7),
            payload: Payload::read(br#"{"read":{}}"#).unwrap(),
        };
        let effect = Phone::new(None).effect(LiveEffect::Send { line, peer: ask(), until_ms: Some(41_500) }).unwrap();
        let send = &effect["send"];
        assert_eq!(send["until_ms"], 41_500);
        let expected = ClientFrame::Peer(ask()).encode().unwrap();
        assert_eq!(send["frame"].as_str().unwrap().as_bytes(), expected.bytes(), "the frame goes unchanged");
    }

    /// One-host mode (the app's switch on): a phone and a PC on one judged line.
    mod one_host {
        use super::*;
        use nexus_core::link::{host::Heard, message::Entry};
        use std::cell::{Cell, RefCell};

        const LINE: LineId = LineId { account_generation: 3, line_generation: 9 };

        fn place(id: u8, name: &str, kind: DeviceKind) -> line::Place {
            line::Place {
                place: PlaceId::from_bytes([id; 16]),
                device: DeviceId::new(u64::from(id)).unwrap(),
                name: Name::new(name).unwrap(),
                kind,
                speaks: Speaks::new(1, 1).unwrap(),
            }
        }

        fn phone() -> Phone {
            let own = place(1, "Phone", DeviceKind::Phone);
            let pc = place(2, "Den", DeviceKind::Pc);
            let mut phone = Phone::new(Some(0x5eed));
            phone.device.ready(LINE, line::Ready {
                place: own.place,
                places: PlaceList::new(vec![own, pc]).unwrap(),
                revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
            }, 0);
            phone
        }

        fn word(n: u64, host: Option<(u8, u64)>, seen: u64) -> Heard {
            Heard::Word { line: LINE, word: line::Word {
                n, device: host.map(|(id, _)| DeviceId::new(u64::from(id)).unwrap()),
                act: host.map(|(_, act)| Act::new(act).unwrap()), away: false, car: false, seen,
            } }
        }

        fn state(playing: bool) -> PlayerState {
            let mut full = Full::default();
            full.now = Some(Entry { id: "hill".into(), title: "North Arcade".into(), artist: "Pine Atlas".into(), duration: 230, ..Entry::default() });
            PlayerState {
                queue_number: 5, playing, sounding_queue: playing.then_some(5), accepts_control: true, full,
                ..Default::default()
            }
        }

        /// The player's answers to `moved`, in order (1 changed, 0 refused), and what it did.
        struct Script {
            answers: RefCell<Vec<i32>>,
            moved: Cell<usize>,
            fenced: RefCell<Vec<u64>>,
            /// What happened first: the fence (`f`) or the stop applied (`m`).
            order: RefCell<String>,
        }

        impl Script {
            fn new(answers: Vec<i32>) -> Self {
                Self { answers: RefCell::new(answers), moved: Cell::new(0), fenced: RefCell::new(Vec::new()), order: RefCell::new(String::new()) }
            }
        }

        fn turn(phone: &mut Phone, now_ms: u64, playing: bool, pressed_at: Option<u64>, claim: LatestClaim<'_>, script: &Script) -> (Vec<Value>, Vec<LiveEffect>, bool) {
            let apply = |command: &Command, _: &Ready, _, _, _| {
                assert_eq!(*command, Command::Moved);
                script.moved.set(script.moved.get() + 1);
                script.order.borrow_mut().push('m');
                let changed = script.answers.borrow_mut().remove(0);
                Some(ApplyResult { changed, player: state(changed != 1) })
            };
            let fence = |act: Act, set: bool| {
                script.order.borrow_mut().push('f');
                script.fenced.borrow_mut().push(if set { act.get() } else { 0 });
            };
            let mut player = Player::new(state(playing), &apply);
            let mut effects = Vec::new();
            let staged = {
                let mut turn = LiveTurn { now_ms, authorized: &|_, _| true, player: &mut player };
                phone.host_turn(now_ms, pressed_at, false, phone.device.host_rule().and_then(|rule| rule.act()), claim, &fence, &mut turn, &mut effects)
            };
            (staged, effects, player.state.playing)
        }

        fn reports(staged: &[Value]) -> Vec<&Value> {
            staged.iter().filter_map(|effect| effect.get("host_report")).collect()
        }

        fn stopped(staged: &[Value]) -> Vec<u64> {
            staged.iter().filter_map(|effect| effect["host_stopped"]["act"].as_u64()).collect()
        }

        #[test]
        fn the_turns_input_reads_every_choice_the_app_writes() {
            let input = r#"{"machine":1,"now_ms":5,"event":"tick","player":{},"nonces":[],"choices":[
                {"who":"here","what":"playing","origin":"app","press":"start","at_ms":3},
                {"who":"here","what":"playing","origin":"headset","transport":1},
                {"who":"here","what":"playing","origin":"app","queue_edit":"move"},
                {"who":"nobody","what":"playing"}]}"#;
            let input: Input = serde_json::from_str(input).unwrap();
            assert_eq!(input.choices[1].at_ms, None);
            assert_eq!(input.choices[0].at_ms, Some(3));
        }

        #[test]
        fn leave_hands_the_line_no_leaving_state() {
            // Sign-out, Offline: the bridge never says "leaving" itself (core's line writes it
            // from the deadline, the driver's leave-now for sign-out and closing); a "leaving"
            // state kept by the rule would shut the line for the rest of the run (review MUST 1).
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            WaitingPhone::turn(1_100, |turn| phone.act(Event::Leave, None, turn));
            let (staged, _, _) = turn(&mut phone, 1_200, false, None, &none, &script);
            assert!(reports(&staged).iter().all(|report| report["leaving"] == false));
            assert!(!phone.device.host_rule().unwrap().state().leaving);
        }

        #[test]
        fn may_be_started_from_elsewhere_is_its_own_fact() {
            let apply = |_: &Command, _: &Ready, _, _, _| None;
            let mut refused = state(false);
            refused.accepts_control = true;
            refused.can_start = Some(false);
            assert!(!Player::new(refused, &apply).can_start());
            // Without the fact (steer mode never writes it): core's default, as before.
            let mut unsaid = state(false);
            unsaid.accepts_control = true;
            assert!(Player::new(unsaid, &apply).can_start());
        }

        #[test]
        fn the_switch_off_builds_todays_steer_device() {
            let phone = Phone::new(None);
            assert!(phone.host.is_none());
            assert_eq!(phone.device.mode(), nexus_core::link::host::Mode::Steer);
            assert_eq!(Phone::new(Some(1)).device.mode(), nexus_core::link::host::Mode::OneHost);
        }

        #[test]
        fn a_local_press_is_reported_from_confirmed_sound_with_its_press_time() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            // Pressed, still buffering: an activation, not sounding; nothing reported before
            // it sounds (4.2).
            let mut buffering = state(true);
            buffering.sounding_queue = None;
            let (staged, _, _) = {
                let apply = |_: &Command, _: &Ready, _, _, _| None;
                let mut player = Player::new(buffering, &apply);
                let mut effects = Vec::new();
                let mut turn = LiveTurn { now_ms: 1_000, authorized: &|_, _| true, player: &mut player };
                (phone.host_turn(1_000, Some(940), false, None, &none, &|_: Act, _: bool| {}, &mut turn, &mut effects), effects, ())
            };
            assert!(reports(&staged).is_empty());
            let act = phone.device.host_rule().unwrap().act().unwrap();
            let (staged, _, _) = turn(&mut phone, 1_400, true, None, &none, &script);
            let report = reports(&staged)[0];
            assert_eq!(report["act"], act.get());
            assert_eq!(report["sounding"], true);
            assert_eq!(report["deliberate"], false);
            assert_eq!(report["started_at_ms"], 940);
            // Next, a seek, a song ending: not activations.
            let (staged, _, _) = turn(&mut phone, 1_500, true, Some(1_450), &none, &script);
            assert!(reports(&staged).is_empty());
            assert_eq!(phone.device.host_rule().unwrap().act(), Some(act));
        }

        #[test]
        fn a_start_with_no_press_told_is_still_this_phones_and_claimed() {
            // X6 fault 1: whatever lost the press (a line away, a start the app did not see),
            // a phone that starts playing while it has no activation claims from that moment,
            // never sounding on while showing another device as the host.
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            phone.device.host_heard(word(2, Some((2, 77)), 0), 900);
            turn(&mut phone, 1_000, false, None, &none, &script);
            assert_eq!(phone.device.host_rule().unwrap().act(), None);
            let (staged, _, _) = turn(&mut phone, 1_200, true, None, &none, &script);
            let act = phone.device.host_rule().unwrap().act().expect("an activation");
            let report = reports(&staged)[0];
            assert_eq!(report["act"], act.get());
            assert_eq!(report["sounding"], true);
            assert_eq!(report["started_at_ms"], 1_200);
            // Playing on: the same activation, not a new one each turn.
            turn(&mut phone, 1_400, true, None, &none, &script);
            assert_eq!(phone.device.host_rule().unwrap().act(), Some(act));
        }

        #[test]
        fn a_stopped_phone_is_not_claimed_again_while_it_stays_stopped() {
            let mut phone = phone();
            let script = Script::new(vec![1]);
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let act = phone.device.host_rule().unwrap().act().unwrap();
            phone.device.host_heard(word(2, Some((2, 77)), 1), 1_100);
            let claim = |_: LineId, asked: Act, _: ClaimHold| (asked == act).then_some(1);
            turn(&mut phone, 1_200, true, None, &claim, &script);
            turn(&mut phone, 1_300, false, None, &claim, &script);
            assert_eq!(phone.device.host_rule().unwrap().act(), None);
        }

        const LINE2: LineId = LineId { account_generation: 3, line_generation: 10 };

        fn away(phone: &mut Phone, now_ms: u64) {
            phone.device.close(LINE, now_ms);
        }

        fn back(phone: &mut Phone, now_ms: u64) {
            let own = place(1, "Phone", DeviceKind::Phone);
            let pc = place(2, "Den", DeviceKind::Pc);
            phone.device.ready(LINE2, line::Ready {
                place: own.place,
                places: PlaceList::new(vec![own, pc]).unwrap(),
                revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
            }, now_ms);
        }

        #[test]
        fn the_first_press_since_the_last_turn_times_a_start() {
            // Brief P34, R3: Play at 100, then Next at 200: the start is the first press's,
            // whatever the press. (The sequences through the whole turn are in `link_search`.)
            let choices: Vec<Choice> = serde_json::from_str(r#"[
                {"who":"here","what":"playing","origin":"media_key","transport":1,"at_ms":100},
                {"who":"here","what":"playing","origin":"media_key","transport":9,"at_ms":200}]"#).unwrap();
            assert_eq!(press_time(&choices, 500), Some(100));
            let later: Vec<Choice> = serde_json::from_str(r#"[{"who":"here","what":"playing","at_ms":900}]"#).unwrap();
            assert_eq!(press_time(&later, 500), Some(500));
            let none: Vec<Choice> = serde_json::from_str(r#"[{"who":"nobody","what":"playing"}]"#).unwrap();
            assert_eq!(press_time(&none, 500), None);
        }

        #[test]
        fn back_on_a_server_that_does_not_judge_nothing_is_stopped_and_the_start_is_kept() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, false, None, &none, &script);
            away(&mut phone, 2_000);
            turn(&mut phone, 3_050, true, Some(3_000), &none, &script);
            let act = phone.device.host_rule().unwrap().act().unwrap();
            back(&mut phone, 6_000);
            phone.device.host_heard(Heard::NotJudging(LINE2), 11_500);
            let (staged, _, playing) = turn(&mut phone, 11_600, true, None, &none, &script);
            assert!(playing);
            assert!(stopped(&staged).is_empty());
            assert_eq!(phone.device.host_rule().unwrap().act(), Some(act));
        }

        #[test]
        fn after_the_account_is_retired_music_still_sounding_is_no_new_start() {
            // Brief P34, R4: the retired account's activation ends at the retire, and its press
            // goes with it. Music still going after that (the app stops it; this is only the
            // bridge) is a new start of its own, never the old account's activation or time.
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let old = phone.device.host_rule().unwrap().act().unwrap();
            phone.forget_host();
            assert_eq!(phone.device.host_rule().unwrap().act(), None);
            turn(&mut phone, 2_000, true, None, &none, &script);
            let new = phone.device.host_rule().unwrap().act().unwrap();
            assert_ne!(new, old);
            assert_eq!(phone.device.host_rule().unwrap().state().started_at_ms, Some(2_000));
        }

        #[test]
        fn after_the_account_is_retired_the_old_activation_ends_with_the_player_stopped() {
            // The walk: wren's start was still reported on gannet's line (not sounding), as core
            // keeps the activation across a sign-in. The player emptied at the change ends it.
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            assert!(phone.device.host_rule().unwrap().act().is_some());
            phone.forget_host();
            turn(&mut phone, 2_000, false, None, &none, &script);
            assert_eq!(phone.device.host_rule().unwrap().act(), None);
        }

        #[test]
        fn the_turns_input_reads_forget_host() {
            let input: Input = serde_json::from_str(r#"{"machine":1,"now_ms":5,"event":"tick","player":{},"nonces":[],"forget_host":true}"#).unwrap();
            assert!(input.forget_host);
        }

        #[test]
        fn a_word_that_has_seen_the_claim_fences_the_writer_then_stops_the_player() {
            let mut phone = phone();
            let script = Script::new(vec![1]);
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let act = phone.device.host_rule().unwrap().act().unwrap();
            phone.device.host_heard(word(2, Some((2, 77)), 1), 1_100);
            // The word has seen report 1, which claimed this activation.
            let claim = |_: LineId, asked: Act, _: ClaimHold| (asked == act).then_some(1);
            let (staged, _, playing) = turn(&mut phone, 1_200, true, None, &claim, &script);
            assert!(!playing);
            assert_eq!(*script.order.borrow(), "fm");
            assert_eq!(*script.fenced.borrow(), vec![act.get()]);
            assert_eq!(stopped(&staged), vec![act.get()]);
            assert_eq!(staged.iter().find_map(|effect| effect["host_stopped"]["owner"].as_str()), Some(nexus_core::handover::HANDED));
            assert_eq!(reports(&staged)[0]["act"], Value::Null);
            assert!(phone.device.host_retired(act));
        }

        #[test]
        fn a_word_that_has_not_seen_the_latest_claim_stops_nothing() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            phone.device.host_heard(word(2, Some((2, 77)), 1), 1_100);
            let claim = |_: LineId, _: Act, _: ClaimHold| Some(2);
            let (staged, _, playing) = turn(&mut phone, 1_200, true, None, &claim, &script);
            assert!(playing);
            assert_eq!(script.moved.get(), 0);
            assert!(script.fenced.borrow().is_empty() && stopped(&staged).is_empty());
        }

        #[test]
        fn a_start_named_here_for_under_two_seconds_then_lost_says_the_music_moved() {
            // C62 (core 58fb264b): a deliberate start pressed here (the offer, a take) that the
            // server named for under 2 s and then lost to the PC's start says so, in Windows'
            // words. (A song tapped here is not a deliberate start in core: nothing is said, as
            // on Windows.)
            let mut phone = phone();
            let script = Script::new(vec![1]);
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            phone.device.activated(true, false, 1_050);
            let act = phone.device.host_rule().unwrap().act().unwrap();
            turn(&mut phone, 1_060, true, None, &none, &script);
            phone.device.host_heard(word(2, Some((1, act.get())), 1), 1_100);
            phone.device.host_heard(word(3, Some((2, 77)), 1), 1_900);
            let claim = |_: LineId, asked: Act, _: ClaimHold| (asked == act).then_some(1);
            let (staged, effects, playing) = turn(&mut phone, 2_000, true, None, &claim, &script);
            assert!(!playing);
            assert_eq!(stopped(&staged), vec![act.get()]);
            assert!(effects.iter().any(|effect| matches!(effect, LiveEffect::Say(said) if said == nexus_core::link::words::MOVED_ELSEWHERE)), "{effects:?}");
        }

        #[test]
        fn a_refused_stop_is_tried_again_on_the_next_turn_and_handed_on_only_once_stopped() {
            let mut phone = phone();
            let script = Script::new(vec![0, 1]);
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let act = phone.device.host_rule().unwrap().act().unwrap();
            phone.device.host_heard(word(2, Some((2, 77)), 1), 1_100);
            let claim = |_: LineId, asked: Act, _: ClaimHold| (asked == act).then_some(1);
            let (staged, _, playing) = turn(&mut phone, 1_200, true, None, &claim, &script);
            assert!(playing);
            assert!(stopped(&staged).is_empty());
            assert_eq!(*script.fenced.borrow(), vec![act.get()]);
            // Core tries a declined stop again after its own second (STOP_RETRY_MS), not before.
            let (staged, _, _) = turn(&mut phone, 1_450, true, None, &claim, &script);
            assert_eq!(script.moved.get(), 1);
            assert!(stopped(&staged).is_empty());
            let (staged, _, playing) = turn(&mut phone, 2_250, true, None, &claim, &script);
            assert!(!playing);
            assert_eq!(script.moved.get(), 2);
            assert_eq!(stopped(&staged), vec![act.get()]);
            let (staged, _, _) = turn(&mut phone, 2_500, false, None, &claim, &script);
            assert!(stopped(&staged).is_empty());
        }

        #[test]
        fn a_newer_press_here_is_never_stopped_for_an_older_one() {
            let mut phone = phone();
            let script = Script::new(vec![0]);
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let old = phone.device.host_rule().unwrap().act().unwrap();
            phone.device.host_heard(word(2, Some((2, 77)), 1), 1_100);
            let claim = |_: LineId, asked: Act, _: ClaimHold| (asked == old).then_some(1);
            turn(&mut phone, 1_200, true, None, &claim, &script);
            // The refused stop is pending; the person starts different music here.
            let mut different = state(true);
            different.queue_number = 6;
            different.sounding_queue = Some(6);
            let apply = |_: &Command, _: &Ready, _, _, _| -> Option<ApplyResult> { panic!("nothing is stopped") };
            let mut player = Player::new(different, &apply);
            let mut effects = Vec::new();
            let mut live = LiveTurn { now_ms: 1_300, authorized: &|_, _| true, player: &mut player };
            let before = phone.device.host_rule().and_then(|rule| rule.act());
            // (The old stop is no longer due: its fence may be lifted, never set again.)
            let staged = phone.host_turn(1_300, Some(1_290), false, before, &claim, &|_: Act, set: bool| assert!(!set, "not fenced"), &mut live, &mut effects);
            let new = phone.device.host_rule().unwrap().act().unwrap();
            assert_ne!(new, old);
            assert!(stopped(&staged).is_empty());
            assert!(!phone.device.host_retired(new));
        }

        #[test]
        fn a_tapped_song_that_starts_a_turn_after_its_press_is_one_activation_from_the_press() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            // The press is seen while the song is still being looked up: nothing plays yet, and
            // nothing is held (P34 round 2: the app attributes the start when it happens).
            turn_looking(&mut phone, 1_000, Some(990), &script);
            assert_eq!(phone.device.host_rule().unwrap().act(), None);
            // The song plays: the app says it started, made by the press at 990.
            turn_started(&mut phone, 1_800, Some(990));
            assert_eq!(phone.device.host_rule().unwrap().state().started_at_ms, Some(990));
            // R3: a pause then a play is a new start, timed from when it was seen going where no
            // press explains it.
            let first = phone.device.host_rule().unwrap().act();
            turn(&mut phone, 1_900, false, None, &none, &script);
            turn(&mut phone, 2_000, true, None, &none, &script);
            let second = phone.device.host_rule().unwrap().act();
            assert_ne!(second, first);
            assert_eq!(phone.device.host_rule().unwrap().state().started_at_ms, Some(2_000));
            // A pause and a play between two turns: the app saw the start, so it is a new one,
            // timed from its press, though both turns see the player going.
            turn_started(&mut phone, 2_600, Some(2_500));
            assert_ne!(phone.device.host_rule().unwrap().act(), second);
            assert_eq!(phone.device.host_rule().unwrap().state().started_at_ms, Some(2_500));
        }

        /// A turn on which the app says the player started, made by the press at `at`.
        fn turn_started(phone: &mut Phone, now_ms: u64, at: Option<u64>) {
            let apply = |_: &Command, _: &Ready, _, _, _| None;
            let mut player = Player::new(state(true), &apply);
            let mut effects = Vec::new();
            let mut live = LiveTurn { now_ms, authorized: &|_, _| true, player: &mut player };
            phone.host_turn(now_ms, at, true, phone.device.host_rule().and_then(|rule| rule.act()), &|_, _, _| None, &|_: Act, _: bool| {}, &mut live, &mut effects);
        }

        /// A turn while a start asked for here is still being looked up (`choosing`).
        fn turn_looking(phone: &mut Phone, now_ms: u64, pressed_at: Option<u64>, script: &Script) {
            let apply = |_: &Command, _: &Ready, _, _, _| None;
            let mut looking = state(false);
            looking.choosing = Some(7);
            let mut player = Player::new(looking, &apply);
            let mut effects = Vec::new();
            let mut live = LiveTurn { now_ms, authorized: &|_, _| true, player: &mut player };
            let _ = script;
            phone.host_turn(now_ms, pressed_at, false, phone.device.host_rule().and_then(|rule| rule.act()), &|_, _, _| None, &|_: Act, _: bool| {}, &mut live, &mut effects);
        }

        #[test]
        fn a_turn_with_no_player_seen_changes_nothing_the_rule_knows_of_the_player() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let act = phone.device.host_rule().unwrap().act().unwrap();
            // The socket dropped: the app has no line, and hands an empty player.
            let apply = |_: &Command, _: &Ready, _, _, _| -> Option<ApplyResult> { panic!("nothing is applied") };
            let mut player = Player::new(PlayerState::default(), &apply);
            let mut effects = Vec::new();
            let mut live = LiveTurn { now_ms: 1_100, authorized: &|_, _| true, player: &mut player };
            let staged = phone.host_turn(1_100, None, false, Some(act), &none, &|_: Act, _: bool| panic!("not fenced"), &mut live, &mut effects);
            assert!(reports(&staged).is_empty());
            assert_eq!(phone.device.host_rule().unwrap().state().act, Some(act));
            assert!(phone.device.host_rule().unwrap().state().sounding);
            // Back with a player that still sounds: the same activation, nothing new to say.
            let (staged, _, _) = turn(&mut phone, 1_200, true, None, &none, &script);
            assert!(reports(&staged).is_empty());
            assert_eq!(phone.device.host_rule().unwrap().act(), Some(act));
        }

        #[test]
        fn a_start_before_the_first_ready_is_kept_by_core_and_reported_from_its_press() {
            let mut phone = Phone::new(Some(0x5eed));
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            // A headset's Play starts the app cold: it sounds before the line is up.
            let (first, _, _) = turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let own = place(1, "Phone", DeviceKind::Phone);
            phone.device.ready(LINE, line::Ready {
                place: own.place, places: PlaceList::new(vec![own]).unwrap(),
                revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
            }, 2_000);
            let (second, _, _) = turn(&mut phone, 2_100, true, None, &none, &script);
            let all: Vec<_> = reports(&first).into_iter().chain(reports(&second)).collect();
            assert_eq!(all.last().unwrap()["started_at_ms"], 990);
            assert_eq!(all.last().unwrap()["sounding"], true);
        }

        #[test]
        fn a_stop_that_stops_being_due_lifts_the_fence_once() {
            let mut phone = phone();
            let script = Script::new(vec![0]);
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let act = phone.device.host_rule().unwrap().act().unwrap();
            phone.device.host_heard(word(2, Some((2, 77)), 1), 1_100);
            let claim = |_: LineId, asked: Act, _: ClaimHold| (asked == act).then_some(1);
            turn(&mut phone, 1_200, true, None, &claim, &script);
            assert_eq!(*script.fenced.borrow(), vec![act.get()]);
            // A newer word names this phone again: the stop is no longer due.
            phone.device.host_heard(word(3, Some((1, act.get())), 2), 1_300);
            turn(&mut phone, 1_400, true, None, &claim, &script);
            turn(&mut phone, 1_500, true, None, &claim, &script);
            assert_eq!(*script.fenced.borrow(), vec![act.get(), 0]);
            assert!(!phone.device.host_retired(act));
        }

        /// Media3 stops asynchronously: the stop is handed over, the player takes it, and its
        /// facts still say it plays for a turn or more. Whatever arrives meanwhile (a new word, a
        /// press here, the line dropping), the same music never restarts, `Moved` is applied once
        /// and the stop is committed once, when the player has stopped (C22 third round).
        #[test]
        fn a_two_step_stop_is_committed_once_whatever_arrives_meanwhile() {
            for arrives in ["word", "press", "line dropped"] {
                let mut phone = phone();
                let none = |_: LineId, _: Act, _: ClaimHold| None;
                let script = Script::new(Vec::new());
                turn(&mut phone, 1_000, true, Some(990), &none, &script);
                let act = phone.device.host_rule().unwrap().act().unwrap();
                phone.device.host_heard(word(2, Some((2, 77)), 1), 1_100);
                let claim = |_: LineId, asked: Act, _: ClaimHold| (asked == act).then_some(1);
                let moved = Cell::new(0);
                let stopping = |now_ms: u64, phone: &mut Phone, playing: bool, pressed: Option<u64>, empty: bool| {
                    let apply = |command: &Command, _: &Ready, _, _, _| {
                        assert_eq!(*command, Command::Moved, "{arrives}: only the stop is applied");
                        moved.set(moved.get() + 1);
                        Some(ApplyResult { changed: 1, player: state(true) })
                    };
                    let mut player = Player::new(if empty { PlayerState::default() } else { state(playing) }, &apply);
                    let mut effects = Vec::new();
                    let mut live = LiveTurn { now_ms, authorized: &|_, _| true, player: &mut player };
                    let before = phone.device.host_rule().and_then(|rule| rule.act());
                    phone.host_turn(now_ms, pressed, false, before, &claim, &|_: Act, _: bool| {}, &mut live, &mut effects)
                };
                // Handed over and taken; the player still plays.
                let staged = stopping(1_200, &mut phone, true, None, false);
                assert!(stopped(&staged).is_empty(), "{arrives}");
                assert_eq!(moved.get(), 1, "{arrives}");
                // Meanwhile:
                let staged = match arrives {
                    "word" => {
                        phone.device.host_heard(word(3, Some((1, act.get())), 1), 1_250);
                        stopping(1_300, &mut phone, true, None, false)
                    }
                    "press" => stopping(1_300, &mut phone, true, Some(1_290), false),
                    _ => stopping(1_300, &mut phone, true, None, true),
                };
                assert!(stopped(&staged).is_empty(), "{arrives}");
                assert_eq!(moved.get(), 1, "{arrives}: not sent again while under way");
                // The player has stopped: committed once, and nothing new is playing.
                let staged = stopping(1_400, &mut phone, false, None, false);
                assert_eq!(stopped(&staged), vec![act.get()], "{arrives}");
                assert!(phone.device.host_retired(act), "{arrives}");
                assert_eq!(phone.device.host_rule().unwrap().act(), None, "{arrives}: the same music is not started again");
                let staged = stopping(1_500, &mut phone, false, None, false);
                assert!(stopped(&staged).is_empty(), "{arrives}: once");
                assert_eq!(moved.get(), 1, "{arrives}");
            }
        }

        /// The two-step stop while the car connects (P24, brief item 5): the stop is handed to
        /// the player, the car connects before the player has stopped. The begun stop is never
        /// cancelled; the car's report does not claim the stopped music; it is committed once
        /// when the player stops and never restarts; a new Play in the car is a new start.
        #[test]
        fn a_two_step_stop_is_not_undone_by_the_car_connecting_and_a_new_car_play_is_a_new_start() {
            let mut phone = phone();
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            let script = Script::new(Vec::new());
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let act = phone.device.host_rule().unwrap().act().unwrap();
            phone.device.host_heard(word(2, Some((2, 77)), 1), 1_100);
            let claim = |_: LineId, asked: Act, _: ClaimHold| (asked == act).then_some(1);
            let moved = Cell::new(0);
            let stopping = |now_ms: u64, phone: &mut Phone, playing: bool, pressed: Option<u64>| {
                let apply = |command: &Command, _: &Ready, _, _, _| {
                    assert_eq!(*command, Command::Moved, "only the stop is applied");
                    moved.set(moved.get() + 1);
                    Some(ApplyResult { changed: 1, player: state(true) })
                };
                let mut player = Player::new(state(playing), &apply);
                let mut effects = Vec::new();
                let mut live = LiveTurn { now_ms, authorized: &|_, _| true, player: &mut player };
                let before = phone.device.host_rule().and_then(|rule| rule.act());
                phone.host_turn(now_ms, pressed, false, before, &claim, &|_: Act, _: bool| {}, &mut live, &mut effects)
            };
            // Handed over and taken; the player still plays.
            let staged = stopping(1_200, &mut phone, true, None);
            assert!(stopped(&staged).is_empty());
            assert_eq!(moved.get(), 1);
            // The car connects before the player has stopped.
            car(&mut phone, true, 1_250, 1, 1_250);
            let staged = stopping(1_300, &mut phone, true, None);
            assert!(stopped(&staged).is_empty());
            assert_eq!(moved.get(), 1, "the begun stop is neither sent again nor cancelled");
            for report in reports(&staged) {
                assert_eq!(report["car"], true);
                assert!(report["act"] != act.get() || report["sounding"] == false && report["holding"] == false,
                    "the car's report does not claim the music being stopped: {report}");
            }
            // The player has stopped: committed once; the same music is not started again.
            let staged = stopping(1_400, &mut phone, false, None);
            assert_eq!(stopped(&staged), vec![act.get()]);
            assert!(phone.device.host_retired(act));
            assert_eq!(phone.device.host_rule().unwrap().act(), None);
            assert!(reports(&staged).iter().all(|report| report["act"] != act.get()));
            // A new Play in the car: a new start, reported sounding in the car.
            let staged = stopping(2_000, &mut phone, true, Some(1_990));
            let new = phone.device.host_rule().unwrap().act().expect("a new activation");
            assert_ne!(new, act);
            let report = reports(&staged)[0];
            assert_eq!((report["act"].clone(), report["sounding"].clone(), report["car"].clone()), (json!(new.get()), json!(true), json!(true)));
            assert_eq!(moved.get(), 1);
        }

        #[test]
        fn a_new_activation_with_no_gap_in_the_sound_is_reported_sounding_at_once() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let old = phone.device.host_rule().unwrap().act().unwrap();
            // A Jump carried out for another device (or the offer taken) while the player plays
            // on: core makes a new activation during the turn; the sound never paused.
            let mut player = Player::new(state(true), &|_, _, _, _, _| None);
            let mut effects = Vec::new();
            let mut live = LiveTurn { now_ms: 1_200, authorized: &|_, _| true, player: &mut player };
            let new = phone.device.activated(false, false, 1_190).unwrap();
            let staged = phone.host_turn(1_200, None, false, Some(old), &none, &|_: Act, _: bool| {}, &mut live, &mut effects);
            let report = reports(&staged)[0];
            assert_eq!(report["act"], new.get());
            assert_eq!(report["sounding"], true);
        }

        #[test]
        fn a_stop_whose_player_has_not_stopped_yet_is_neither_committed_nor_undone() {
            let mut phone = phone();
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            let script = Script::new(vec![1]);
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            let act = phone.device.host_rule().unwrap().act().unwrap();
            phone.device.host_heard(word(2, Some((2, 77)), 1), 1_100);
            let claim = |_: LineId, asked: Act, _: ClaimHold| (asked == act).then_some(1);
            // Media3 takes the stop, but the player still says it plays (it stops asynchronously).
            let moved = Cell::new(0);
            let apply = |_: &Command, _: &Ready, _, _, _| { moved.set(moved.get() + 1); Some(ApplyResult { changed: 1, player: state(true) }) };
            let mut player = Player::new(state(true), &apply);
            let mut effects = Vec::new();
            let mut live = LiveTurn { now_ms: 1_200, authorized: &|_, _| true, player: &mut player };
            let staged = phone.host_turn(1_200, None, false, Some(act), &claim, &|_: Act, _: bool| {}, &mut live, &mut effects);
            assert_eq!(moved.get(), 1);
            assert!(stopped(&staged).is_empty());
            assert!(!phone.device.host_retired(act));
            // A press arriving meanwhile does not start that music again: nothing new is made,
            // and once the player has stopped the stop is committed.
            let (staged, _, _) = turn(&mut phone, 1_300, false, Some(1_290), &claim, &script);
            assert_eq!(stopped(&staged), vec![act.get()]);
            assert!(phone.device.host_retired(act));
        }

        #[test]
        fn with_no_offer_shown_taking_it_does_nothing_and_the_offers_own_start_is_not_a_second_one() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            let refused = phone.take_offer(Some(Nonce::from_bytes([7; 16])), 500);
            assert!(matches!(refused.as_slice(), [LiveEffect::Say(note)] if note == words::STEERING_VIEW_CHANGED));
            assert!(phone.offer.is_none());
            assert_eq!(phone.device.host_rule().unwrap().act(), None);
            // Core made the offer's deliberate activation; the start that plays it here is it.
            phone.host.as_mut().unwrap().offer_taken = Some(600);
            let made = phone.device.activated(true, false, 600).unwrap();
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            assert_eq!(phone.device.host_rule().unwrap().act(), Some(made));
            assert_eq!(phone.device.host_rule().unwrap().state().deliberate, true);
        }

        #[test]
        fn presses_go_where_core_routes_them() {
            let mut phone = phone();
            let app = |table: [[u8; INPUTS.len()]; ORIGINS.len()], input: usize| table[0][input];
            // No word yet: everything acts here.
            assert_eq!(host_actions(&phone.device, false, false), [[0; INPUTS.len()]; ORIGINS.len()]);
            // The PC is the host: a tapped song and the app's transport go to it.
            phone.device.host_heard(word(1, Some((2, 77)), 0), 100);
            let table = host_actions(&phone.device, false, false);
            assert_eq!(app(table, 5), 2, "a tapped song starts there");
            assert_eq!(app(table, 0), 1, "Play works the host");
            assert_eq!(app(table, 3), 1, "Next works the host");
            for origin in 1..ORIGINS.len() {
                assert_eq!(table[origin], [0; INPUTS.len()], "{:?} acts on the phone's own player", ORIGINS[origin]);
            }
            // A view the app knows is stale: the controls are disabled, a song starts here.
            let stale = host_actions(&phone.device, true, false);
            assert_eq!(app(stale, 5), 0);
            assert_eq!(app(stale, 0), 4);
            // The offer taken: until its start here, the app's presses play here.
            assert_eq!(host_actions(&phone.device, false, true), [[0; INPUTS.len()]; ORIGINS.len()]);
            // Nobody the host: everything here.
            phone.device.host_heard(word(2, None, 0), 200);
            assert_eq!(host_actions(&phone.device, false, false), [[0; INPUTS.len()]; ORIGINS.len()]);
        }

        #[test]
        fn a_replacement_that_never_judged_does_not_renew_the_held_host() {
            use nexus_core::link::host::Shown;

            let mut phone = phone();
            phone.device.host_heard(word(1, Some((2, 77)), 0), 100);
            away(&mut phone, 300);
            back(&mut phone, 1_500);
            phone.device.close(LINE2, 4_000);
            assert_eq!(phone.device.host_deadline(), Some(10_300));
            phone.device.host_tick(10_299);
            assert!(matches!(phone.device.host_rule().unwrap().shown(), Shown::Held { .. }));
            assert_eq!(host_actions(&phone.device, false, false)[0][0], 4);
            phone.device.host_tick(10_300);
            assert_eq!(phone.device.host_rule().unwrap().shown(), Shown::Nobody);
            assert_eq!(host_actions(&phone.device, false, false)[0][0], 0);
        }

        #[test]
        fn in_the_held_view_a_press_from_outside_the_apps_screens_acts_here() {
            // P38 (C3b, the lead's rule of 2 Dec): the PC was the host and this phone's own line
            // is down (the held view). A press from outside the app's own screens (the
            // notification, the system, a headset, the car, an assistant) acts on the phone's
            // own player; the app's own transport is disabled, as on Windows; a song chosen in
            // the app starts here.
            let mut phone = phone();
            let app = |table: [[u8; INPUTS.len()]; ORIGINS.len()], input: usize| table[0][input];
            phone.device.host_heard(word(1, Some((2, 77)), 0), 100);
            assert_eq!(app(host_actions(&phone.device, false, false), 0), 1, "with the line up, Play works the host");
            // (The own line closes: core holds the view for the server's ten seconds.)
            phone.device.host_heard(Heard::Closed(LINE), 300);
            let held = host_actions(&phone.device, false, false);
            assert_eq!(app(held, 0), 4, "the app's Play is disabled in the held view");
            assert_eq!(app(held, 3), 4, "the app's Next is disabled in the held view");
            assert_eq!(app(held, 5), 0, "a song chosen in the app starts here");
            for origin in 1..ORIGINS.len() {
                assert_eq!(held[origin], [0; INPUTS.len()], "{:?} acts on the phone's own player in the held view", ORIGINS[origin]);
            }
        }

        fn car(phone: &mut Phone, connected: bool, at_ms: u64, changes: u64, now_ms: u64) {
            phone.car(CarSeen { connected, at_ms, changes }, now_ms);
        }

        fn in_car(phone: &Phone) -> bool {
            phone.device.host_rule().unwrap().in_car()
        }

        #[test]
        fn settings_say_the_server_has_linking_off_from_the_lines_status() {
            // X6 fault 6: the status the driver shows reaches core, and the view says it.
            let mut phone = phone();
            let input = r#"{"machine":1,"now_ms":5,"event":"tick","player":{},"nonces":[],"line_status":"unsupported"}"#;
            let input: Input = serde_json::from_str(input).unwrap();
            let apply = |_: &Command, _: &Ready, _, _, _, _| None;
            let out = phone.turn(input, &apply, &|_: Act, _: bool| {});
            assert_eq!(out.snapshot["host"]["settings"],
                "Your Nexus server has device linking switched off. Each device plays by itself.");
        }

        #[test]
        fn the_turns_input_reads_the_car() {
            let input = r#"{"machine":1,"now_ms":5,"event":"tick","player":{},"nonces":[],
                "car":{"connected":true,"at_ms":4,"changes":1}}"#;
            let input: Input = serde_json::from_str(input).unwrap();
            let car = input.car.unwrap();
            assert!(car.connected && car.at_ms == 4 && car.changes == 1);
            let input: Input = serde_json::from_str(r#"{"machine":1,"now_ms":5,"event":"tick","player":{},"nonces":[]}"#).unwrap();
            assert!(input.car.is_none());
        }

        #[test]
        fn the_car_is_reported_at_once_and_its_renewal_every_five_seconds() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 1_000, true, Some(990), &none, &script);
            car(&mut phone, true, 1_100, 1, 1_200);
            assert!(in_car(&phone));
            let (staged, _, _) = turn(&mut phone, 1_200, true, None, &none, &script);
            let report = reports(&staged)[0];
            assert_eq!((report["car"].clone(), report["sounding"].clone()), (json!(true), json!(true)));
            // Renewed every five seconds while sounding in the car, and not between.
            assert_eq!(phone.device.host_deadline(), Some(6_200));
            let (staged, _, _) = turn(&mut phone, 4_000, true, None, &none, &script);
            assert!(reports(&staged).is_empty());
            let (staged, _, _) = turn(&mut phone, 6_200, true, None, &none, &script);
            assert_eq!(reports(&staged)[0]["car"], true);
            // The same answer seen again on later turns is not a new connection.
            car(&mut phone, true, 1_100, 1, 6_300);
            let (staged, _, _) = turn(&mut phone, 6_300, true, None, &none, &script);
            assert!(reports(&staged).is_empty());
        }

        #[test]
        fn the_five_seconds_of_a_disconnect_are_counted_once_by_core_from_the_disconnect() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            car(&mut phone, true, 1_000, 1, 1_000);
            turn(&mut phone, 1_000, false, None, &none, &script);
            // Gone at 2,000, seen by a turn only at 2,600: due at 7,000, not 7,600.
            car(&mut phone, false, 2_000, 2, 2_600);
            let (staged, _, _) = turn(&mut phone, 2_600, false, None, &none, &script);
            assert!(reports(&staged).is_empty());
            assert!(in_car(&phone));
            assert_eq!(phone.device.host_deadline(), Some(7_000));
            let (staged, _, _) = turn(&mut phone, 6_999, false, None, &none, &script);
            assert!(reports(&staged).is_empty() && in_car(&phone));
            let (staged, _, _) = turn(&mut phone, 7_000, false, None, &none, &script);
            let report = reports(&staged)[0];
            assert_eq!((report["car"].clone(), report["act"].clone()), (json!(false), Value::Null));
            assert!(!in_car(&phone));
        }

        #[test]
        fn flapping_ten_times_in_ten_seconds_does_nothing_until_it_has_stayed_gone_five_seconds() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            turn(&mut phone, 500, true, Some(490), &none, &script);
            let mut car_reports = Vec::new();
            for i in 0..20u64 {
                let at = 1_000 + i * 500;
                car(&mut phone, i % 2 == 0, at, i + 1, at);
                let (staged, _, _) = turn(&mut phone, at, true, None, &none, &script);
                car_reports.extend(reports(&staged).into_iter().map(|report| report["car"].clone()));
            }
            // One report on the first connect, renewals while it sounds, never "not in the car".
            assert!(!car_reports.is_empty() && car_reports.iter().all(|car| *car == json!(true)), "{car_reports:?}");
            // The last disconnect was at 10,500: the car is gone at 15,500 and not before.
            let (staged, _, _) = turn(&mut phone, 15_499, true, None, &none, &script);
            assert!(reports(&staged).iter().all(|report| report["car"] == true) && in_car(&phone));
            let (staged, _, _) = turn(&mut phone, 15_500, true, None, &none, &script);
            let report = reports(&staged)[0];
            assert_eq!((report["car"].clone(), report["sounding"].clone()), (json!(false), json!(true)));
        }

        #[test]
        fn a_connection_that_came_and_went_between_two_turns_is_still_a_connection() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            let none = |_: LineId, _: Act, _: ClaimHold| None;
            car(&mut phone, false, 0, 0, 0);
            assert!(!in_car(&phone));
            // Connected and gone again (two changes) before the next turn.
            car(&mut phone, false, 3_000, 2, 3_200);
            assert!(in_car(&phone));
            assert_eq!(phone.device.host_deadline(), Some(8_000));
            // Gone, back and gone again since the last turn: counted from the last disconnect.
            let mut phone = super::one_host::phone();
            car(&mut phone, true, 1_000, 1, 1_000);
            car(&mut phone, false, 2_000, 2, 2_000);
            car(&mut phone, false, 4_000, 4, 4_100);
            assert_eq!(phone.device.host_deadline(), Some(9_000));
            let (_, _, _) = turn(&mut phone, 8_999, false, None, &none, &script);
            assert!(in_car(&phone));
        }

        #[test]
        fn in_the_car_the_phone_shows_nobody_and_every_press_acts_here() {
            let mut phone = phone();
            phone.place_kinds = Some((LINE, [(DeviceId::new(2).unwrap(), DeviceKind::Pc)].into_iter().collect()));
            let brief = Brief { playing: false, title: String::new(), artist: String::new() };
            // Following Den.
            phone.device.host_heard(word(1, Some((2, 77)), 0), 100);
            assert_eq!(host_actions(&phone.device, false, false)[0][0], 1);
            car(&mut phone, true, 200, 1, 200);
            phone.quiet_in_car();
            assert_eq!(host_actions(&phone.device, false, false), [[0; INPUTS.len()]; ORIGINS.len()]);
            assert_eq!(host_actions(&phone.device, true, false)[0][0], 0, "nothing disabled in the car");
            let view = phone.host_snapshot(300, &|_, _| true, &brief, "", PressWaiting::default());
            assert_eq!(view["shown"], "nobody");
            assert_eq!(view["line"], "");
            assert_eq!(view["dim"], false);
            assert_eq!(view["trouble"], "");
            // Authority is still the word: Den is listed as playing, and the phone obeys it.
            assert_eq!(view["playing_on"]["kind"], "pc");
            assert_eq!(phone.device.host_rule().unwrap().may_take_from(), DeviceId::new(2));
            // Gone for five seconds: following again by the ordinary rules.
            car(&mut phone, false, 1_000, 2, 1_000);
            phone.device.host_tick(6_000);
            assert_eq!(host_actions(&phone.device, false, false)[0][0], 1);
        }

        #[test]
        fn a_car_play_that_is_buffering_is_not_stopped_and_is_reported_when_it_sounds() {
            let mut phone = phone();
            let script = Script::new(Vec::new());
            // Den is the host; the word has seen report 3 from this line.
            phone.device.host_heard(word(1, Some((2, 77)), 3), 100);
            car(&mut phone, true, 200, 1, 200);
            let claim = |_: LineId, _: Act, _: ClaimHold| None;
            // The car's Play: the player starts and buffers.
            let mut buffering = state(true);
            buffering.sounding_queue = None;
            let staged = {
                let apply = |_: &Command, _: &Ready, _, _, _| panic!("a buffering car Play must not be stopped");
                let mut player = Player::new(buffering, &apply);
                let mut effects = Vec::new();
                let mut turn = LiveTurn { now_ms: 1_000, authorized: &|_, _| true, player: &mut player };
                phone.host_turn(1_000, Some(950), false, None, &claim, &|_: Act, _: bool| panic!("nothing to fence"), &mut turn, &mut effects)
            };
            assert!(reports(&staged).iter().all(|report| report["sounding"] == false));
            let act = phone.device.host_rule().unwrap().act().unwrap();
            let (staged, _, playing) = turn(&mut phone, 1_400, true, None, &claim, &script);
            assert!(playing && script.moved.get() == 0);
            let report = reports(&staged)[0];
            assert_eq!(report["act"], act.get());
            assert_eq!((report["sounding"].clone(), report["car"].clone()), (json!(true), json!(true)));
            assert_eq!(report["started_at_ms"], 950);
        }

        #[test]
        fn when_the_car_has_gone_a_paused_phone_reports_no_car_and_a_playing_one_plays_on() {
            for playing in [false, true] {
                let mut phone = phone();
                let script = Script::new(Vec::new());
                let none = |_: LineId, _: Act, _: ClaimHold| None;
                turn(&mut phone, 1_000, true, Some(990), &none, &script);
                car(&mut phone, true, 1_000, 1, 1_000);
                turn(&mut phone, 1_100, true, None, &none, &script);
                if !playing {
                    turn(&mut phone, 2_000, false, None, &none, &script);
                }
                car(&mut phone, false, 3_000, 2, 3_000);
                turn(&mut phone, 3_000, playing, None, &none, &script);
                let (staged, _, still) = turn(&mut phone, 8_000, playing, None, &none, &script);
                let report = reports(&staged)[0];
                assert_eq!(report["car"], false);
                assert_eq!(report["sounding"], playing);
                assert_eq!(still, playing);
                assert_eq!(script.moved.get(), 0);
            }
        }

        #[test]
        fn the_view_names_the_host_and_hands_each_row_a_handle() {
            let mut phone = phone();
            phone.place_kinds = Some((LINE, [(DeviceId::new(2).unwrap(), DeviceKind::Pc)].into_iter().collect()));
            phone.device.host_heard(word(1, Some((2, 77)), 0), 100);
            let view = phone.host_snapshot(200, &|_, _| true, &Brief { playing: false, title: "North Arcade".into(), artist: "Pine Atlas".into() }, "", PressWaiting::default());
            assert_eq!(view["host_name"], "Den");
            assert_eq!(view["line"], words::playing_on("Den"));
            let row = &view["playing_on"];
            assert_eq!(row["kind"], "pc");
            let handle = row["handle"].as_u64().unwrap();
            assert_eq!(phone.rows.get(handle).map(|peer| peer.device.get()), Some(2));
            assert_eq!(view["act"], Value::Null);
            assert_eq!(view["host_kind"], "pc");
            assert_eq!(view["this_name"], "This phone");
            assert_eq!(view["this_about"], "");
            assert_eq!(view["may_take"], true);
        }

        #[test]
        fn p84_like_hint_outbox_sends_when_behind_clears_on_line_loss_and_receives_without_loop() {
            use crate::client::{test_close_machine, test_dispatch, test_link_machine, test_push_ingress};
            use nexus_core::link::message::LikeHint;
            use nexus_core::nexus::line::{FromPeer, PeerKind, ServerFrame};

            let machine = test_link_machine(Some(7));
            let mut phone = Phone::new(Some(7));
            let line1 = LineId { account_generation: 1, line_generation: 1 };
            let line2 = LineId { account_generation: 1, line_generation: 2 };
            let pc_place = PlaceId::from_bytes([2; 16]);
            let pc_dev = DeviceId::new(2).unwrap();
            let make_ready = |line| {
                let body = json!({"ready": {
                    "place": "01010101010101010101010101010101",
                    "places": [
                        {"place": "01010101010101010101010101010101", "device": 1, "name": "Phone", "kind": "phone", "speaks": [1, 1]},
                        {"place": "02020202020202020202020202020202", "device": 2, "name": "Den", "kind": "pc", "speaks": [1, 1]}
                    ],
                    "revisions": {"record": 0, "queue": 0, "recent": 0}
                }});
                let Ok(ServerFrame::Ready(ready)) = ServerFrame::read(body.to_string().as_bytes()) else { panic!("ready") };
                Ingress::Ready { line, ready }
            };
            let run_turn = |phone: &mut Phone, now_ms: u64, event: Event, visible: bool| {
                let nonces = (1u8..=14).map(|n| Nonce::from_bytes([n; 16]).to_hex()).collect();
                let input = Input {
                    machine, now_ms, event,
                    player: PlayerState { account: Some(1), ..PlayerState::default() },
                    nonces, choices: Vec::new(), car: None, line_status: None, forget_host: false,
                    events: Vec::new(),
                    follow: Some(FollowSeen { visible, presenting: visible, service_foreground: false, card_failed: false }),
                };
                phone.turn_with_reply_read(input, &|_, _, _, _, _, _, _| None, &|_, _| {}, &|| None, &|_| {})
            };
            let like_sends = |out: &Output| -> Vec<LikeHint> {
                out.effects.iter().filter_map(|e| {
                    let frame = e.get("send")?.get("frame")?.as_str()?;
                    let ClientFrame::Peer(peer) = ClientFrame::read(frame.as_bytes()).ok()? else { return None };
                    LikeHint::read(&peer.payload)
                }).collect()
            };

            // Bring line1 up and authorise Den via test_dispatch helper.
            let peer1 = LivePeer { line: line1, place: pc_place, device: pc_dev };
            test_push_ingress(machine, make_ready(line1));
            // Seed test_peer authorization in client.rs by sending a single harmless like hint on line1.
            let init_hint = FromPeer {
                from: pc_place, device: pc_dev, nonce: Nonce::from_bytes([30; 16]),
                kind: PeerKind::State, number: None,
                payload: LikeHint::Songs(vec!["init".into()]).payload().unwrap(),
            };
            test_dispatch(machine, peer1, &init_hint);
            let out0 = run_turn(&mut phone, 1_000, Event::Ingress, true);
            assert!(out0.effects.iter().any(|e| e.get("like_hint") == Some(&json!({"ids": ["init"]}))));
            assert!(like_sends(&out0).is_empty(), "receiving a hint must never send a hint");

            // Ordering (a): app goes behind (visible=false) before server's yes -> hint IS sent after 150 ms.
            let out1 = run_turn(&mut phone, 2_000, Event::LikeSettled { id: "s1".into() }, false);
            assert!(like_sends(&out1).is_empty(), "inside 150 ms coalesce window");
            assert!(out1.next_ms.is_some_and(|at| at <= 2_150), "wakes at 150 ms coalesce deadline");
            let out2 = run_turn(&mut phone, 2_150, Event::Tick, false);
            assert_eq!(like_sends(&out2), vec![LikeHint::Songs(vec!["s1".into()])]);

            // Ordering (g): LikeSettled queued, line drops (Cancel) and returns (Ready on line2) -> cleared, nothing sent late.
            run_turn(&mut phone, 3_000, Event::LikeSettled { id: "s2".into() }, true);
            test_push_ingress(machine, Ingress::Cancel { line: line1 });
            test_push_ingress(machine, make_ready(line2));
            let out_re = run_turn(&mut phone, 3_050, Event::Ingress, true);
            assert!(like_sends(&out_re).is_empty());
            let out_late = run_turn(&mut phone, 3_200, Event::Tick, true);
            assert!(like_sends(&out_late).is_empty(), "queued hint before drop must not send on new line");

            // P84b-min: single-lock take_link_batch drains Ready and a same-line like hint together.
            let line3 = LineId { account_generation: 1, line_generation: 3 };
            let peer3 = LivePeer { line: line3, place: pc_place, device: pc_dev };
            let hint3 = FromPeer {
                from: pc_place, device: pc_dev, nonce: Nonce::from_bytes([31; 16]),
                kind: PeerKind::State, number: None,
                payload: LikeHint::Songs(vec!["batch-one".into()]).payload().unwrap(),
            };
            test_push_ingress(machine, make_ready(line3));
            test_dispatch(machine, peer3, &hint3);
            let (batch_inputs, batch_hints, batch_playlists) = take_link_batch(machine).expect("batch ok");
            assert_eq!(batch_inputs.len(), 1);
            assert_eq!(batch_hints.len(), 1);
            assert!(batch_playlists.is_empty());
            let (empty_inputs, empty_hints, empty_playlists) = take_link_batch(machine).expect("batch drained");
            assert!(empty_inputs.is_empty() && empty_hints.is_empty() && empty_playlists.is_empty());

            // And a single turn delivers Ready + first hint from that batch together.
            test_push_ingress(machine, make_ready(line3));
            test_dispatch(machine, peer3, &hint3);
            let out_batch = run_turn(&mut phone, 4_100, Event::Ingress, true);
            assert!(out_batch.effects.iter().any(|e| e.get("like_hint") == Some(&json!({"ids": ["batch-one"]}))));

            test_close_machine(machine);
        }

        #[test]
        fn p85_burst_of_ten_removes_paces_at_one_per_second_clears_on_drop_and_delivers_ready_with_first_hint() {
            use nexus_core::link::message::PlaylistHint;
            use nexus_core::nexus::line::{FromPeer, ServerFrame};
            use crate::client::{test_close_machine, test_dispatch, test_link_machine, test_push_ingress};

            let machine = test_link_machine(Some(0x1122334455667788));
            let mut phone = Phone::new(Some(0x1122334455667788));
            let line1 = LineId { account_generation: 1, line_generation: 1 };
            let line2 = LineId { account_generation: 1, line_generation: 2 };
            let pc_place = PlaceId::from_bytes([2; 16]);
            let pc_dev = DeviceId::new(2).unwrap();
            let make_ready = |line| {
                let body = json!({"ready": {
                    "place": "01010101010101010101010101010101",
                    "places": [
                        {"place": "01010101010101010101010101010101", "device": 1, "name": "Phone", "kind": "phone", "speaks": [1, 1]},
                        {"place": "02020202020202020202020202020202", "device": 2, "name": "Den", "kind": "pc", "speaks": [1, 1]}
                    ],
                    "revisions": {"record": 0, "queue": 0, "recent": 0}
                }});
                let Ok(ServerFrame::Ready(ready)) = ServerFrame::read(body.to_string().as_bytes()) else { panic!("ready") };
                Ingress::Ready { line, ready }
            };
            let run_turn = |phone: &mut Phone, now_ms: u64, event: Event| {
                let nonces = (1u8..=14).map(|n| Nonce::from_bytes([n; 16]).to_hex()).collect();
                let input = Input {
                    machine, now_ms, event,
                    player: PlayerState { account: Some(1), ..PlayerState::default() },
                    nonces, choices: Vec::new(), car: None, line_status: None, forget_host: false,
                    events: Vec::new(),
                    follow: Some(FollowSeen { visible: true, presenting: true, service_foreground: false, card_failed: false }),
                };
                phone.turn_with_reply_read(input, &|_, _, _, _, _, _, _| None, &|_, _| {}, &|| None, &|_| {})
            };
            let playlist_sends = |out: &Output| -> Vec<PlaylistHint> {
                out.effects.iter().filter_map(|e| {
                    let frame = e.get("send")?.get("frame")?.as_str()?;
                    let ClientFrame::Peer(peer) = ClientFrame::read(frame.as_bytes()).ok()? else { return None };
                    PlaylistHint::read(&peer.payload)
                }).collect()
            };

            // A playlist hint arriving between Ready and the first batch is delivered in the same turn.
            let peer1 = LivePeer { line: line1, place: pc_place, device: pc_dev };
            let first_hint = FromPeer {
                from: pc_place, device: pc_dev, nonce: Nonce::from_bytes([40; 16]),
                kind: PeerKind::State, number: None,
                payload: PlaylistHint::Ids(vec!["pl-1".into()]).payload().unwrap(),
            };
            test_push_ingress(machine, make_ready(line1));
            test_dispatch(machine, peer1, &first_hint);
            let out0 = run_turn(&mut phone, 1_000, Event::Ingress);
            assert!(out0.effects.iter().any(|e| e.get("playlist_hint") == Some(&json!({"ids": ["pl-1"]}))));
            assert!(playlist_sends(&out0).is_empty(), "receiving a playlist hint must never echo");

            // Burst of 10 removes on one playlist (every 400 ms over 3.6 s): paced at 1 frame/s (4 frames total).
            let mut sent_at = Vec::new();
            for i in 0..10u64 {
                let t = 2_000 + i * 400;
                let out = run_turn(&mut phone, t, Event::PlaylistSettled { id: Some("pl-1".into()) });
                if !playlist_sends(&out).is_empty() { sent_at.push(t); }
                if let Some(due) = out.next_ms.filter(|&d| d < t + 400) {
                    let tick = run_turn(&mut phone, due, Event::Tick);
                    if !playlist_sends(&tick).is_empty() { sent_at.push(due); }
                }
            }
            let tail = run_turn(&mut phone, 6_500, Event::Tick);
            if !playlist_sends(&tail).is_empty() { sent_at.push(6_500); }
            assert_eq!(sent_at.len(), 5, "10 removes over 3.6 s coalesce and pace to 5 frames at >=1 s gaps: {sent_at:?}");
            for pair in sent_at.windows(2) {
                assert!(pair[1] - pair[0] >= 1_000, "frames must be >=1 s apart: {sent_at:?}");
            }

            // Line drop (Cancel + Ready on line2) clears queued playlist outbox so nothing sends late.
            run_turn(&mut phone, 8_000, Event::PlaylistSettled { id: Some("pl-drop".into()) });
            test_push_ingress(machine, Ingress::Cancel { line: line1 });
            test_push_ingress(machine, make_ready(line2));
            assert!(playlist_sends(&run_turn(&mut phone, 8_050, Event::Ingress)).is_empty());
            assert!(playlist_sends(&run_turn(&mut phone, 9_500, Event::Tick)).is_empty());

            test_close_machine(machine);
        }

        #[test]
        fn p87_host_row_about_table() {
            let cases: &[(&str, bool, bool, bool, bool, Option<(&str, &str)>, &str)] = &[
                ("host playing, title + artist", true, false, false, true, Some(("North Arcade", "Pine Atlas")), "North Arcade \u{2014} Pine Atlas"),
                ("host playing, title only", true, false, false, true, Some(("North Arcade", "")), "North Arcade"),
                ("host paused, title + artist", true, false, false, false, Some(("North Arcade", "Pine Atlas")), "Paused \u{b7} North Arcade \u{2014} Pine Atlas"),
                ("host paused, title only", true, false, false, false, Some(("North Arcade", "")), "Paused \u{b7} North Arcade"),
                ("host known, song not yet known (None)", true, false, false, false, None, ""),
                ("host known, empty title", true, false, false, true, Some(("", "Pine Atlas")), ""),
                ("host held/dimmed", true, true, false, true, Some(("North Arcade", "Pine Atlas")), ""),
                ("host waiting on press", true, false, true, true, Some(("North Arcade", "Pine Atlas")), words::WAITING_FOR_DEVICE),
                ("host dimmed overrides waiting", true, true, true, true, Some(("North Arcade", "Pine Atlas")), ""),
                ("non-host playing", false, false, false, true, Some(("North Arcade", "Pine Atlas")), ""),
                ("non-host paused", false, false, false, false, Some(("North Arcade", "Pine Atlas")), ""),
                ("non-host waiting", false, false, true, false, Some(("North Arcade", "Pine Atlas")), ""),
            ];
            for &(label, is_host, dimmed, waiting, playing, song, want) in cases {
                assert_eq!(host_row_about(is_host, dimmed, waiting, playing, song), want, "{label}");
            }
        }

        #[test]
        fn p87_one_host_sheet_rows_across_all_states() {
            use crate::client::{test_close_machine, test_dispatch, test_link_machine, test_push_ingress};
            use nexus_core::link::message::{At, Entry, Full, LiveState};
            use nexus_core::nexus::line::{FromPeer, Payload, PeerKind, ServerFrame};

            let machine = test_link_machine(Some(0x8701));
            let mut phone = Phone::new(Some(0x8701));
            let line = LineId { account_generation: 1, line_generation: 1 };
            let den_place = PlaceId::from_bytes([2; 16]);
            let den_dev = DeviceId::new(2).unwrap();
            let pocket_place = PlaceId::from_bytes([3; 16]);
            let pocket_dev = DeviceId::new(3).unwrap();
            let den_peer = LivePeer { line, place: den_place, device: den_dev };
            let pocket_peer = LivePeer { line, place: pocket_place, device: pocket_dev };
            let ready_body = json!({"ready": {
                "place": "01010101010101010101010101010101",
                "places": [
                    {"place": "01010101010101010101010101010101", "device": 1, "name": "Phone", "kind": "phone", "speaks": [1, 1]},
                    {"place": "02020202020202020202020202020202", "device": 2, "name": "Den", "kind": "pc", "speaks": [1, 1]},
                    {"place": "03030303030303030303030303030303", "device": 3, "name": "Pocket", "kind": "phone", "speaks": [1, 1]},
                    {"place": "04040404040404040404040404040404", "device": 4, "name": "Study", "kind": "pc", "speaks": [1, 1]}
                ],
                "revisions": {"record": 0, "queue": 0, "recent": 0}
            }});
            let Ok(ServerFrame::Ready(ready)) = ServerFrame::read(ready_body.to_string().as_bytes()) else { panic!("ready") };
            test_push_ingress(machine, Ingress::Ready { line, ready });
            let local_player = |playing: bool, title: &str, artist: &str| {
                let mut p = PlayerState { account: Some(1), playing, queue_number: 1, sounding_queue: playing.then_some(1), ..PlayerState::default() };
                if !title.is_empty() {
                    p.full.now = Some(Entry {
                        id: "local-1".into(), title: title.into(), artist: artist.into(),
                        album: String::new(), duration: 180, queued: false,
                    });
                }
                p
            };
            let run_turn = |phone: &mut Phone, now_ms: u64, event: Event, player: PlayerState| {
                let nonces = (1u8..=14).map(|n| Nonce::from_bytes([n; 16]).to_hex()).collect();
                let input = Input {
                    machine, now_ms, event, player, nonces, choices: Vec::new(), car: None,
                    line_status: None, forget_host: false, events: Vec::new(), follow: None,
                };
                phone.turn_with_reply_read(input, &|_, _, _, _, _, _, _| None, &|_, _| {}, &|| None, &|_| {})
            };
            let send_brief = |peer: LivePeer, gen_n: u64, playing: bool, title: &str, artist: &str, with_full: bool| {
                let blank = br#"{"speaks":3,"at":[0,0],"queue_number":0,"can_set_volume":true,"busy":false,"playing":false,"title":"","artist":"","steering":""}"#;
                let mut st = LiveState::read(&Payload::read(blank).unwrap()).unwrap();
                st.speaks = 3;
                st.against = Against { at: At { generation: gen_n, minute: 1 }, queue_number: gen_n };
                st.playing = playing;
                st.title = title.into();
                st.artist = artist.into();
                st.full = with_full.then(|| Full {
                    now: (!title.is_empty()).then(|| Entry {
                        id: format!("s-{gen_n}"), title: title.into(), artist: artist.into(),
                        album: String::new(), duration: 200, queued: false,
                    }),
                    position: 10.0, queue: Vec::new(), more: 0, context: String::new(),
                    shuffle: false, repeat: 0, volume: 0.8,
                });
                let frame = FromPeer {
                    from: peer.place, device: peer.device, nonce: Nonce::from_bytes([(gen_n as u8).wrapping_add(10); 16]),
                    kind: PeerKind::State, number: None, payload: st.payload().unwrap(),
                };
                test_dispatch(machine, peer, &frame);
            };
            let row_abouts = |host: &Value, key: &str| -> Vec<(String, String)> {
                let mut rows: Vec<_> = host[key].as_array().cloned().unwrap_or_default().into_iter().map(|r| {
                    (r["name"].as_str().unwrap_or("").to_owned(), r["about"].as_str().unwrap_or("").to_owned())
                }).collect();
                rows.sort();
                rows
            };
            let host_word = |n: u64, dev: Option<(u64, u64)>| Heard::Word {
                line,
                word: line::Word {
                    n,
                    device: dev.map(|(d, _)| DeviceId::new(d).unwrap()),
                    act: dev.map(|(_, a)| Act::new(a).unwrap()),
                    away: false,
                    car: false,
                    seen: 0,
                },
            };

            // Bring peers up: Den reports paused song ("Paused on Glass Harbour" in core), Pocket empty.
            run_turn(&mut phone, 1_000, Event::Ingress, local_player(false, "", ""));
            send_brief(den_peer, 1, false, "Glass Harbour", "Juniper Static", false);
            run_turn(&mut phone, 1_050, Event::Ingress, local_player(false, "", ""));
            send_brief(pocket_peer, 1, false, "", "", false);
            let out = run_turn(&mut phone, 1_100, Event::Ingress, local_player(false, "Old Local", "Old Artist"));

            // 1. Nobody holds music: all play_on, not_here and this_about must be bare.
            let host = &out.snapshot["host"];
            assert_eq!(host["shown"], "nobody");
            assert_eq!(host["this_about"], "", "nobody host: this_about bare");
            assert!(row_abouts(host, "play_on").iter().all(|(_, a)| a.is_empty()), "nobody host: play_on bare");
            assert!(row_abouts(host, "not_here").iter().all(|(_, a)| a.is_empty()), "nobody host: not_here bare");
            // With Den and Pocket both authorized and Study unauthorized: play_on and not_here both bare.
            let direct = phone.host_snapshot(1_150, &|peer, _| peer.device != DeviceId::new(4).unwrap(),
                &Brief { playing: false, title: "Old Local".into(), artist: "Old Artist".into() }, "", PressWaiting::default());
            assert_eq!(direct["this_about"], "");
            assert_eq!(row_abouts(&direct, "play_on"), vec![("Den".into(), "".into()), ("Pocket".into(), "".into())]);
            assert_eq!(row_abouts(&direct, "not_here"), vec![("Study".into(), "".into())]);

            // 2. Phone is host (Shown::Here): playing / paused / no artist / no song; peers bare.
            let mut gen_word = 1u64;
            phone.device.host_heard(host_word(gen_word, Some((1, 11))), 1_200);
            for (i, &(label, playing, title, artist, want)) in [
                ("phone host playing + artist", true, "Copper One", "Slow Signal", "Copper One \u{2014} Slow Signal"),
                ("phone host playing, no artist", true, "Copper One", "", "Copper One"),
                ("phone host paused + artist", false, "Copper One", "Slow Signal", "Paused \u{b7} Copper One \u{2014} Slow Signal"),
                ("phone host paused, no artist", false, "Copper One", "", "Paused \u{b7} Copper One"),
                ("phone host no song", false, "", "", ""),
            ].iter().enumerate() {
                let out = run_turn(&mut phone, 1_300 + i as u64 * 10, Event::Tick, local_player(playing, title, artist));
                let host = &out.snapshot["host"];
                assert_eq!(host["this_about"], want, "{label}");
                assert!(row_abouts(host, "play_on").iter().all(|(_, a)| a.is_empty()), "{label}: play_on bare");
                assert!(row_abouts(host, "not_here").iter().all(|(_, a)| a.is_empty()), "{label}: not_here bare");
            }

            // 3. Remote PC (Den) and remote Phone (Pocket) as host: Brief and Full, playing and paused,
            //    with and without artist; phone's own local paused song must NOT appear in this_about.
            for &(host_dev, host_peer) in [(2u64, den_peer), (3u64, pocket_peer)].iter() {
                gen_word += 1;
                phone.device.host_heard(host_word(gen_word, Some((host_dev, 20 + host_dev))), 2_000 + host_dev * 500);
                for (i, &(label, with_full, playing, title, artist, want)) in [
                    ("host playing (brief, artist)", false, true, "North Arcade", "Pine Atlas", "North Arcade \u{2014} Pine Atlas"),
                    ("host playing (brief, no artist)", false, true, "North Arcade", "", "North Arcade"),
                    ("host paused (brief, artist)", false, false, "North Arcade", "Pine Atlas", "Paused \u{b7} North Arcade \u{2014} Pine Atlas"),
                    ("host paused (brief, no artist)", false, false, "North Arcade", "", "Paused \u{b7} North Arcade"),
                    ("host playing (full, artist)", true, true, "Harbour Lights", "Sea Glass", "Harbour Lights \u{2014} Sea Glass"),
                    ("host paused (full, artist)", true, false, "Harbour Lights", "Sea Glass", "Paused \u{b7} Harbour Lights \u{2014} Sea Glass"),
                    ("host empty title", false, false, "", "", ""),
                ].iter().enumerate() {
                    send_brief(host_peer, 10 + host_dev * 10 + i as u64, playing, title, artist, with_full);
                    let out = run_turn(&mut phone, 2_100 + host_dev * 500 + i as u64 * 10, Event::Ingress, local_player(false, "Old Local", "Old Artist"));
                    let host = &out.snapshot["host"];
                    assert_eq!(host["playing_on"]["about"], want, "dev {host_dev} {label}");
                    assert_eq!(host["this_about"], "", "dev {host_dev} {label}: non-host phone bare");
                    assert!(row_abouts(host, "play_on").iter().all(|(_, a)| a.is_empty()), "dev {host_dev} {label}: play_on bare");
                    assert!(row_abouts(host, "not_here").iter().all(|(_, a)| a.is_empty()), "dev {host_dev} {label}: not_here bare");
                }
            }

            // 4. Device that held music a moment ago (Den -> Phone): Den keeps its paused song on the
            //    wire, moves into play_on, and must immediately lose its song line.
            gen_word += 1;
            phone.device.host_heard(host_word(gen_word, Some((2, 40))), 5_000);
            send_brief(den_peer, 90, true, "Glass Harbour", "Juniper Static", true);
            run_turn(&mut phone, 5_050, Event::Ingress, local_player(false, "Old Local", "Old Artist"));
            gen_word += 1;
            phone.device.host_heard(host_word(gen_word, Some((1, 41))), 5_100);
            send_brief(den_peer, 91, false, "Glass Harbour", "Juniper Static", false);
            let taken = run_turn(&mut phone, 5_150, Event::Ingress, local_player(true, "Copper One", "Slow Signal"));
            assert_eq!(taken.snapshot["host"]["this_about"], "Copper One \u{2014} Slow Signal");
            assert_eq!(row_abouts(&taken.snapshot["host"], "play_on"), vec![("Den".into(), "".into())]);

            // 5. Waiting for the device cue on host row stays intact, and dimmed host clears about.
            gen_word += 1;
            phone.device.host_heard(host_word(gen_word, Some((2, 50))), 5_200);
            send_brief(den_peer, 95, true, "North Arcade", "Pine Atlas", true);
            run_turn(&mut phone, 5_250, Event::Ingress, local_player(false, "", ""));
            let cue = phone.host_snapshot(5_300, &|_, _| true,
                &Brief { playing: false, title: String::new(), artist: String::new() }, "",
                PressWaiting { pending: true, playing: None, show_words: true });
            assert_eq!(cue["playing_on"]["about"], words::WAITING_FOR_DEVICE);
            // Host marked away on the judge's word: dim = true while playing_on row is still present -> about = "".
            gen_word += 1;
            phone.device.host_heard(Heard::Word {
                line,
                word: line::Word {
                    n: gen_word, device: Some(den_dev), act: Some(Act::new(50).unwrap()),
                    away: true, car: false, seen: 0,
                },
            }, 5_350);
            let away_held = run_turn(&mut phone, 5_400, Event::Tick, local_player(false, "", ""));
            assert_eq!(away_held.snapshot["host"]["dim"], true);
            assert!(away_held.snapshot["host"]["playing_on"].is_object());
            assert_eq!(away_held.snapshot["host"]["playing_on"]["about"], "", "dimmed host row bare");
            // Line cancel: dim = true and playing_on is null.
            test_push_ingress(machine, Ingress::Cancel { line });
            let held = run_turn(&mut phone, 5_500, Event::Ingress, local_player(false, "", ""));
            assert_eq!(held.snapshot["host"]["dim"], true);
            assert!(held.snapshot["host"]["playing_on"].is_null());

            // 6. Steer mode (one-host OFF) is untouched: peer row still carries core's "Paused on ...".
            let steer_machine = test_link_machine(None);
            let mut steer_phone = Phone::new(None);
            let Ok(ServerFrame::Ready(ready2)) = ServerFrame::read(ready_body.to_string().as_bytes()) else { panic!("ready") };
            test_push_ingress(steer_machine, Ingress::Ready { line, ready: ready2 });
            let steer_turn = |phone: &mut Phone, now_ms: u64| phone.turn_with_reply_read(Input {
                machine: steer_machine, now_ms, event: Event::Ingress,
                player: local_player(false, "", ""),
                nonces: (1u8..=14).map(|n| Nonce::from_bytes([n; 16]).to_hex()).collect(),
                choices: Vec::new(), car: None, line_status: None, forget_host: false,
                events: Vec::new(), follow: None,
            }, &|_, _, _, _, _, _, _| None, &|_, _| {}, &|| None, &|_| {});
            steer_turn(&mut steer_phone, 1_000);
            let blank = br#"{"speaks":2,"at":[1,1],"queue_number":1,"can_set_volume":true,"busy":false,"playing":false,"title":"North Arcade","artist":"Pine Atlas","steering":""}"#;
            let st = LiveState::read(&Payload::read(blank).unwrap()).unwrap();
            test_dispatch(steer_machine, den_peer, &FromPeer {
                from: den_place, device: den_dev, nonce: Nonce::from_bytes([88; 16]),
                kind: PeerKind::State, number: None, payload: st.payload().unwrap(),
            });
            let asked = steer_turn(&mut steer_phone, 1_050);
            let (look_nonce, look_number) = asked.effects.iter().find_map(|e| {
                let frame = e.get("send")?.get("frame")?.as_str()?;
                let ClientFrame::Peer(peer) = ClientFrame::read(frame.as_bytes()).ok()? else { return None };
                (peer.to == den_place).then_some((peer.nonce, peer.number))
            }).expect("steer look sent to Den");
            test_dispatch(steer_machine, den_peer, &FromPeer {
                from: den_place, device: den_dev, nonce: look_nonce,
                kind: PeerKind::Answer, number: look_number, payload: st.payload().unwrap(),
            });
            let steer_out = steer_turn(&mut steer_phone, 1_100);
            let den_steer = steer_out.snapshot["rows"].as_array().unwrap().iter()
                .find(|r| r["row"]["name"] == "Den").expect("Den in steer rows");
            assert_eq!(den_steer["row"]["about"], "Paused on North Arcade");

            test_close_machine(steer_machine);
            test_close_machine(machine);
        }
    }
}
