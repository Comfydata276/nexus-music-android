//! P34: a search over sequences, through the full `Phone::turn`, for the one rule of the phone
//! as host (brief P34, R1-R4). A made-up player and a made-up line; each step is a press, a
//! change of the player's own, a line event, a word, an account or Offline change, or turns
//! that do not come or fail. The search reports to the bridge what the phone's app reports
//! (round 3): raw events with times (a press; a start asked for, with its ticket and tap; that
//! start handed to the player or dropped; the player going or stopping, by core or not). Which
//! press a start belongs to is the bridge's rule (`HostSide::credit`), driven here as it is
//! driven on the phone. The truth is the search's own: the tap the person would say started
//! this music, from what each step means.
//!
//! After every step the rule is checked, and every report the turns emit is checked against
//! the line it goes out on. Each failure is printed with its seed and shortest steps;
//! `replay_a_seed` takes the seed. `Faults` reports as the app at `68b7ee2` did; `Mutation`
//! (in the bridge) takes one of the bridge's cures away: each check is shown to bite.
//!
//! What the search does not hold in the model: Den itself (a word naming Den is a start there,
//! newer than anything here), the server's judging, and the line client's own timing.

use std::cell::Cell;
use std::collections::BTreeMap;

use nexus_core::{
    link::{host::Heard, message::Entry},
    nexus::{account::Name, line, proto::Speaks},
};

use super::*;
use crate::client::{test_link_machine, test_push_ingress};

/// What the app reports wrongly, as it did at `68b7ee2` (all off: the app as round 3 has it).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct Faults {
    /// In-app and page starts get no ticket: their press is heard when the PLAY reaches the
    /// service (for a menu's Play, after its lookup).
    no_inapp_tickets: bool,
    /// A looked-up start that came to nothing hands its press on as though its queue had
    /// been loaded (`requestEnded` → `startEnded`).
    dropped_as_loaded: bool,
    /// A change of the account's life configures the line with the quiet report.
    quiet_on_life: bool,
    /// A turn that fails after the bridge ran keeps its events for the next turn.
    keep_after_run: bool,
    /// (The model's own, for the word check's bite: every stop the word asks is refused.)
    refuse_stops: bool,
    /// `86bf82f`: a car's request ends (`dropped`) before Media3 hands its queue over (`loaded`).
    car_dropped_first: bool,
    /// `86bf82f`: an in-app PLAY that comes to nothing never ends its ticket.
    play_never_closed: bool,
    /// `86bf82f`: a queue loaded for a place never asked for here (taken up from another device)
    /// is reported `loaded`.
    loaded_unknown: bool,
    /// `86bf82f`: playback resumption has no ticket of its own.
    resume_unticketed: bool,
    /// `ef954a2` (round 5, LATER 2): an unnamed voice request carrying on with the current
    /// queue never ends its ticket `loaded` (answered, swept later).
    carry_unloaded: bool,
    /// Round 5, LATER 3b: a service made again does not say so (`attached`).
    no_attached: bool,
}

const AT_68B7EE2: Faults = Faults {
    no_inapp_tickets: true, dropped_as_loaded: true, quiet_on_life: true, keep_after_run: true, refuse_stops: false,
    car_dropped_first: false, play_never_closed: false, loaded_unknown: false, resume_unticketed: true,
    carry_unloaded: true, no_attached: true,
};

/// The app's reports as at `86bf82f` (round 3); the bridge's own fault then, MUST 3, is
/// `Mutation::PressKeepsLoading`.
const AT_86BF82F: Faults = Faults {
    no_inapp_tickets: false, dropped_as_loaded: false, quiet_on_life: false, keep_after_run: false, refuse_stops: false,
    car_dropped_first: true, play_never_closed: true, loaded_unknown: true, resume_unticketed: true,
    carry_unloaded: true, no_attached: true,
};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Press {
    /// A list or album started from what the phone has: new music at once.
    Start,
    /// A row tapped in the queue (the app's JUMP): the player plays from it.
    QueueRow,
    PlayPause,
    Next,
    Previous,
    Seek,
    /// "Add to queue" and the like.
    QueueEdit,
    /// "Play here" / continue: new music.
    Pickup,
    /// A song chosen from a list already loaded: new music.
    SongChosen,
    /// A headset's or the car's Play/Pause.
    MediaKey,
    /// The car's browse or a voice request: looked up (a ticket at the tap, `onSetMediaItems`).
    Lookup,
    /// An unnamed voice request ("play music"): the current queue carried on with, handed
    /// over by the session and back (a ticket at the request; round 5, LATER 2).
    Carry,
    /// A menu's Play on an album, artist or playlist (`afterLookup`): looked up in the app,
    /// the PLAY reaching the player when the songs come back.
    InApp,
    /// A long list's Play (`playPage`): the PLAY at the tap, the list read before it plays.
    Page,
    /// Play with nothing loaded (Media3's playback resumption): the saved queue is looked up,
    /// then plays. With something loaded it is a media key.
    Resume,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Step {
    Ready,
    Lost,
    WordHere,
    /// Den starts music now and the judge names it: newer than anything here.
    WordElsewhere,
    WordNobody,
    /// A word carrying a move to this phone (an `adopt`), or a paused one: core makes the
    /// activation itself while the turn carries it out.
    MoveHere,
    MoveHerePaused,
    OfflineOn,
    OfflineOff,
    CarOn,
    CarOff,
    /// The account retired (Sign out tapped, or another account).
    Retire,
    /// The same account's life changes (a history deletion anywhere): not a new account.
    LifeChange,
    /// The service empties the player for the account change (seconds after the retire).
    Emptied,
    /// A new account named (signed in): its queue restored, paused; or nothing restored.
    Name,
    NameNothingLoaded,
    Press(Press),
    /// The lookup out finishes: its music starts (and buffers before it sounds).
    LookupDone,
    LookupRefused,
    /// The lookup's queue is handed to the player, but it is not let start (Android refusing
    /// the foreground: "open the app to play"); a press may start it later.
    LoadRefused,
    /// The lookup out comes to nothing while it still stands (offline, an empty list).
    LookupNothing,
    /// An older request, overtaken, ends now (its `dropped` comes when its own lookup does).
    StaleEnds,
    /// Core hands this phone a queue to hold, paused (one taken up from another device).
    PickupPaused,
    /// The service is made again (the system killed it, or it was swept away and started
    /// again): its requests out die with it, the player is new and stopped (round 5, LATER 3b).
    ServiceRestart,
    /// Music that was buffering now sounds.
    Sounds,
    NextByItself,
    Stall,
    Recover,
    CallStart,
    CallEnd,
    SystemPause,
    /// The app takes no turn for the next n steps (the worker busy, the process cold-starting
    /// before the machine's door opens).
    NoTurn(u8),
    /// The app's next turn fails before the bridge runs (the events are kept).
    FailTurn,
    /// The app's next turn fails after the bridge ran (its reports are lost; the events were
    /// taken).
    FailAfterRun,
    /// The next stop the word asks of the player is refused once (it comes again a second on).
    RefuseStop,
    Wait(u64),
}

const PRESSES: [Press; 15] = [
    Press::Start, Press::QueueRow, Press::PlayPause, Press::Next, Press::Previous, Press::Seek,
    Press::QueueEdit, Press::Pickup, Press::SongChosen, Press::MediaKey, Press::Lookup, Press::InApp,
    Press::Page, Press::Resume, Press::Carry,
];

struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        self.0
    }

    fn below(&mut self, n: u64) -> u64 {
        self.next() % n
    }
}

fn step_at(rng: &mut Rng) -> Step {
    match rng.below(46) {
        0..=2 => Step::Ready,
        3 => Step::Lost,
        4 => Step::WordHere,
        5 | 6 => Step::WordElsewhere,
        7 => Step::WordNobody,
        8 => Step::MoveHere,
        9 => Step::MoveHerePaused,
        10 => Step::OfflineOn,
        11 => Step::OfflineOff,
        12 => Step::CarOn,
        13 => Step::CarOff,
        14 => Step::Retire,
        15 => Step::LifeChange,
        16 => Step::Emptied,
        17 => if rng.below(2) == 0 { Step::Name } else { Step::NameNothingLoaded },
        18..=24 => Step::Press(PRESSES[rng.below(PRESSES.len() as u64) as usize]),
        25 => Step::Press([Press::Lookup, Press::InApp, Press::Page][rng.below(3) as usize]),
        26 | 27 => Step::LookupDone,
        28 => [Step::LookupRefused, Step::LoadRefused, Step::LookupNothing, Step::StaleEnds, Step::PickupPaused][rng.below(5) as usize],
        29 => Step::Sounds,
        30 => Step::NextByItself,
        31 => Step::Stall,
        32 => Step::Recover,
        33 => if rng.below(2) == 0 { Step::CallStart } else { Step::CallEnd },
        34 => Step::SystemPause,
        35 | 36 => Step::NoTurn(1 + rng.below(4) as u8),
        37 => Step::FailTurn,
        38 => Step::FailAfterRun,
        39 => Step::RefuseStop,
        40 => Step::ServiceRestart,
        _ => Step::Wait(500 + rng.below(14_000)),
    }
}

/// A start being looked up, and how the app came to it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Lookup {
    Car,
    InApp,
    Page,
    Resume,
    Carry,
}

/// The made-up player, as the app would capture it.
#[derive(Clone, Debug)]
struct Sim {
    queue_number: u64,
    playing: bool,
    sounding: bool,
    has_song: bool,
    paused_by_call: bool,
    /// A lookup out: its ticket, when it was tapped, and how.
    lookup: Option<(u64, u64, Lookup)>,
}

fn state_of(sim: &Sim) -> PlayerState {
    let mut full = Full::default();
    if sim.has_song {
        full.now = Some(Entry { id: "song".into(), title: "North Arcade".into(), artist: "Pine Atlas".into(), duration: 230, ..Entry::default() });
    }
    PlayerState {
        queue_number: sim.queue_number,
        playing: sim.playing && sim.has_song,
        sounding_queue: (sim.playing && sim.sounding && sim.has_song).then_some(sim.queue_number),
        accepts_control: true,
        choosing: sim.lookup.filter(|(_, _, how)| matches!(how, Lookup::Car | Lookup::Carry)).map(|(ticket, _, _)| ticket),
        full,
        ..Default::default()
    }
}

/// The start the rule says the current activation is for.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Truth {
    /// Made by a tap here: its time.
    Pressed(u64),
    /// No press explains it: the first turn that sees it going (None until that turn).
    Unpressed(Option<u64>),
    /// Core made it (a move carried out here).
    Core,
}

struct World {
    faults: Faults,
    machine: u64,
    phone: Phone,
    now: u64,
    sim: Sim,
    /// The account named, if any (its number is its line's account generation).
    account: Option<u64>,
    accounts: u64,
    line: Option<LineId>,
    lines: u64,
    offline: bool,
    leave_owed: bool,
    car: Option<CarSeen>,
    car_changes: u64,
    /// What the app has to tell the bridge, in order, until a turn the bridge ran takes it.
    events: Vec<HostEvent>,
    /// The queue the player last started with (a new queue's start is new music).
    started_queue: u64,
    /// The latest ticket asked for (`68b7ee2`'s `asked`).
    latest_asked: Option<u64>,
    /// Tickets overtaken whose request has not ended yet, with when they were asked.
    stale: Vec<(u64, u64)>,
    /// Tickets never asked here (for `loaded_unknown`).
    unknown: u64,
    forget: bool,
    tickets: u64,
    /// Turns withheld for the coming steps, a turn that fails before the bridge runs, and one
    /// that fails after.
    skip: u8,
    fail_in: u8,
    fail_after_in: u8,
    refuse_stop: bool,
    refused_at: Option<u64>,
    /// Whether this step's turn ran the bridge (the rule is checked only against such a turn).
    turned: bool,
    truth: Option<Truth>,
    /// The activation there was when the current start was made (a start must not keep it).
    truth_from: Option<u64>,
    /// The activation the current start was given (one start, one activation).
    credited: Option<(Truth, u64)>,
    /// Activations seen: the account they were made under and the start they must carry.
    made: BTreeMap<u64, (Option<u64>, Option<u64>)>,
    /// The core report the line client holds while no line is up, sent after the next Ready.
    pending_report: Option<Value>,
    /// A fault found in what was sent, kept for this step's check.
    sent_fault: Option<&'static str>,
    /// Turns since a word named a newer start elsewhere, until the next press here.
    den_won: Option<u32>,
    /// A life change: whether the player was going.
    life_going: Option<bool>,
    /// The line client's claim record: reports sent claiming an activation, by line.
    claims: BTreeMap<(u64, u64, u64), u64>,
    /// Reports sent so far (each claim's number; a word's `seen` is the newest the judge had).
    seq: u64,
    /// The judge has seen a claim here after Den's newer start: it names Den again.
    rejudge: bool,
    /// Words other than a life change's own since the last turn the bridge ran, and in it.
    other_words: u32,
    other_words_seen: u32,
    /// The newest word (other than a life change's own) did not name this phone.
    word_against: bool,
    word: u64,
    nonce: u64,
}

const PHONE: u8 = 1;
const DEN: u8 = 2;

fn place(id: u8, name: &str, kind: DeviceKind) -> line::Place {
    line::Place {
        place: PlaceId::from_bytes([id; 16]),
        device: DeviceId::new(u64::from(id)).unwrap(),
        name: Name::new(name).unwrap(),
        kind,
        speaks: Speaks::new(1, 1).unwrap(),
    }
}

impl World {
    fn new(faults: Faults, mutation: Option<Mutation>, seed: u64) -> Self {
        let machine = test_link_machine(Some(seed | 1));
        let mut phone = Phone::new(Some(seed | 1));
        phone.test_mutation = mutation;
        Self {
            faults,
            machine,
            phone,
            now: 10_000,
            sim: Sim { queue_number: 1, playing: false, sounding: false, has_song: true, paused_by_call: false, lookup: None },
            account: Some(1),
            accounts: 1,
            line: None,
            lines: 0,
            offline: false,
            leave_owed: false,
            car: None,
            car_changes: 0,
            events: Vec::new(),
            started_queue: 0,
            latest_asked: None,
            stale: Vec::new(),
            unknown: 1_000_000,
            forget: false,
            tickets: 0,
            skip: 0,
            fail_in: 0,
            fail_after_in: 0,
            refuse_stop: false,
            refused_at: None,
            turned: false,
            truth: None,
            truth_from: None,
            credited: None,
            made: BTreeMap::new(),
            pending_report: None,
            sent_fault: None,
            den_won: None,
            life_going: None,
            claims: BTreeMap::new(),
            seq: 0,
            rejudge: false,
            other_words: 0,
            other_words_seen: 0,
            word_against: false,
            word: 0,
            nonce: 0,
        }
    }

    fn going(&self) -> bool {
        self.sim.playing && self.sim.has_song
    }

    fn act(&self) -> Option<u64> {
        self.phone.device.host_rule().and_then(|rule| rule.act()).map(|act| act.get())
    }

    /// The player has just changed: a start sets what the rule says it must be timed from,
    /// and the app reports the edge as it happens (`LinkSide.playerChanged`); anything that
    /// leaves it not going clears the truth.
    fn changed(&mut self, was: bool, new_music: bool, truth: Truth) {
        let by_core = truth == Truth::Core;
        if self.going() && (!was || new_music) {
            self.truth = Some(truth);
            self.truth_from = self.act();
            self.events.push(HostEvent::Went { going: true, new_queue: self.sim.queue_number != self.started_queue, by_core, at_ms: Some(self.now) });
            self.started_queue = self.sim.queue_number;
        } else if !self.going() {
            self.truth = None;
            if was {
                self.events.push(HostEvent::Went { going: false, new_queue: false, by_core, at_ms: Some(self.now) });
            }
        }
    }

    fn pressed(&mut self, at: u64) {
        self.events.push(HostEvent::Press { at_ms: at });
        self.den_won = None;
    }

    fn asked(&mut self, ticket: u64, at: u64, play: bool) {
        self.events.push(HostEvent::Asked { ticket, at_ms: at, play });
        self.latest_asked = Some(ticket);
    }

    /// A lookup out comes to nothing (overtaken, refused): the app says so; at `68b7ee2` the
    /// latest one asked handed its press on as though loaded.
    fn ticketed(&self, how: Lookup) -> bool {
        match how {
            Lookup::Car | Lookup::Carry => true,
            Lookup::Page => !self.faults.no_inapp_tickets,
            Lookup::Resume => !self.faults.resume_unticketed,
            Lookup::InApp => false,
        }
    }

    /// The lookup out comes to nothing now (refused, or it was a PLAY that plays nothing).
    fn dropped(&mut self) {
        let Some((ticket, _, how)) = self.sim.lookup.take() else { return };
        if !self.ticketed(how) {
            return;
        }
        if self.faults.dropped_as_loaded && self.latest_asked == Some(ticket) {
            self.events.push(HostEvent::Loaded { ticket });
        } else {
            self.events.push(HostEvent::Dropped { ticket });
        }
    }

    /// The lookup out is overtaken by a newer choice: its request ends later, dropped.
    fn overtaken(&mut self) {
        let Some((ticket, at, how)) = self.sim.lookup.take() else { return };
        if self.ticketed(how) {
            self.stale.push((ticket, at));
        }
    }

    /// An overtaken request's end (the oldest first), or all of them that have waited a minute.
    fn stale_ends(&mut self, all_old: bool) {
        let now = self.now;
        let ending: Vec<u64> = if all_old {
            self.stale.iter().filter(|(_, at)| now.saturating_sub(*at) > 60_000).map(|(t, _)| *t).collect()
        } else {
            self.stale.first().map(|(t, _)| *t).into_iter().collect()
        };
        for ticket in ending {
            self.stale.retain(|(t, _)| *t != ticket);
            if self.faults.dropped_as_loaded && self.latest_asked == Some(ticket) {
                self.events.push(HostEvent::Loaded { ticket });
            } else {
                self.events.push(HostEvent::Dropped { ticket });
            }
        }
    }

    fn press(&mut self, press: Press) {
        // Signed out (Sign out tapped, no account named yet): the app starts nothing.
        if self.account.is_none() {
            return;
        }
        let press = if press == Press::Resume && self.sim.has_song { Press::MediaKey } else { press };
        // ("Play music" with nothing to carry on with chooses from Liked songs: a lookup.)
        let press = if press == Press::Carry && !self.sim.has_song { Press::Lookup } else { press };
        let lookup = matches!(press, Press::Lookup | Press::InApp | Press::Page | Press::Resume | Press::Carry);
        if !self.sim.has_song && !lookup {
            return;
        }
        let at = self.now;
        let was = self.going();
        if lookup {
            // A newer start asked for overtakes the one out.
            self.overtaken();
            self.tickets += 1;
            let ticket = self.tickets;
            let how = match press {
                Press::Lookup => Lookup::Car,
                Press::InApp => Lookup::InApp,
                Press::Page => Lookup::Page,
                Press::Carry => Lookup::Carry,
                _ => Lookup::Resume,
            };
            match how {
                // The car's request: its ticket at the tap.
                Lookup::Car | Lookup::Carry => self.asked(ticket, at, false),
                // The PLAY reaches the service at the tap (`claimQueue`'s press), with its ticket.
                Lookup::Page => {
                    self.pressed(at);
                    if !self.faults.no_inapp_tickets {
                        self.asked(ticket, at, true);
                    }
                }
                // Nothing reaches the service until the songs come back.
                Lookup::InApp => self.den_won = None,
                // Media3 asks the command first (`claimQueue`'s press), then resumes, with a
                // ticket of its own (round 4).
                Lookup::Resume => {
                    self.pressed(at);
                    if !self.faults.resume_unticketed {
                        self.asked(ticket, at, false);
                    }
                }
            }
            self.sim.lookup = Some((ticket, at, how));
            return;
        }
        // (A start takes a newer place than a request still out: that request is overtaken.)
        if matches!(press, Press::Start | Press::Pickup | Press::SongChosen | Press::QueueRow) {
            self.overtaken();
        }
        self.pressed(at);
        match press {
            Press::Start | Press::Pickup | Press::SongChosen => {
                self.sim.queue_number += 1;
                self.sim.playing = true;
                self.sim.sounding = true;
            }
            Press::QueueRow => {
                self.sim.playing = true;
                self.sim.sounding = true;
            }
            Press::PlayPause | Press::MediaKey => {
                self.sim.playing = !self.sim.playing;
                self.sim.sounding = self.sim.playing;
            }
            _ => {}
        }
        self.sim.paused_by_call = false;
        let new_music = matches!(press, Press::Start | Press::Pickup | Press::SongChosen);
        self.changed(was, new_music, Truth::Pressed(at));
    }

    fn by_itself(&mut self, going: bool) {
        let was = self.going();
        self.sim.playing = going;
        self.sim.sounding = going;
        self.changed(was, false, Truth::Unpressed(None));
    }

    fn ingress(&mut self, ingress: Ingress) {
        test_push_ingress(self.machine, ingress);
    }

    fn word_now(&mut self, line: LineId, host: Option<(u8, u64)>) {
        self.other_words += 1;
        self.word_against = host.is_none_or(|(id, _)| id != PHONE);
        self.word += 1;
        self.ingress(Ingress::Host(Heard::Word { line, word: line::Word {
            n: self.word,
            device: host.map(|(id, _)| DeviceId::new(u64::from(id)).unwrap()),
            act: host.map(|(_, act)| Act::new(act).unwrap()),
            away: false, car: false, seen: self.seq,
        } }));
    }

    fn apply_step(&mut self, step: Step) {
        match step {
            Step::Ready => {
                let Some(account) = self.account else { return };
                if self.offline || self.line.is_some() {
                    return;
                }
                self.lines += 1;
                let line = LineId { account_generation: account, line_generation: self.lines };
                self.line = Some(line);
                let own = place(PHONE, "Phone", DeviceKind::Phone);
                let den = place(DEN, "Den", DeviceKind::Pc);
                self.ingress(Ingress::Ready { line, ready: line::Ready {
                    place: own.place,
                    places: PlaceList::new(vec![own, den]).unwrap(),
                    revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
                } });
                // What the line client held while there was no line goes out now.
                if let Some(report) = self.pending_report.take() {
                    self.sent(account, &report);
                }
            }
            Step::Lost => {
                if let Some(line) = self.line.take() {
                    self.ingress(Ingress::Cancel { line });
                }
                // (A move not carried out yet dies with its line.)
                self.phone.test_adopt = None;
            }
            Step::WordHere | Step::WordElsewhere | Step::WordNobody => {
                let Some(line) = self.line else { return };
                let act = self.act();
                let host = match step {
                    Step::WordHere => act.map(|act| (PHONE, act)),
                    Step::WordElsewhere => Some((DEN, 1_000_000 + self.word)),
                    _ => None,
                };
                if step == Step::WordHere && host.is_none() {
                    return;
                }
                // The newest word decides: one naming here or nobody ends Den's.
                self.den_won = (step == Step::WordElsewhere).then_some(0);
                self.word_now(line, host);
            }
            Step::MoveHere | Step::MoveHerePaused => {
                // (A move is carried out in a turn: none while turns are withheld.)
                if self.line.is_none() || self.account.is_none() || self.skip > 0 || self.fail_in > 0 || self.fail_after_in > 0 {
                    return;
                }
                let paused = step == Step::MoveHerePaused;
                // (A move takes a later place in the order of choices: a start being looked up
                // here is overtaken.)
                self.overtaken();
                let was = self.going();
                self.sim.queue_number += 1;
                self.sim.has_song = true;
                self.sim.playing = !paused;
                self.sim.sounding = !paused;
                self.sim.paused_by_call = false;
                self.phone.test_adopt = Some(paused);
                self.den_won = None;
                self.changed(was, true, Truth::Core);
            }
            Step::OfflineOn => {
                if !self.offline {
                    self.offline = true;
                    self.leave_owed = true;
                    if let Some(line) = self.line.take() {
                        self.ingress(Ingress::Cancel { line });
                    }
                    self.phone.test_adopt = None;
                }
            }
            Step::OfflineOff => self.offline = false,
            Step::CarOn | Step::CarOff => {
                let connected = step == Step::CarOn;
                if self.car.is_none_or(|car| car.connected != connected) {
                    self.car_changes += 1;
                    self.car = Some(CarSeen { connected, at_ms: self.now, changes: self.car_changes });
                }
            }
            Step::Retire => {
                if self.account.is_none() {
                    return;
                }
                self.account = None;
                if let Some(line) = self.line.take() {
                    self.ingress(Ingress::Cancel { line });
                }
                self.pending_report = None;
                self.phone.test_adopt = None;
                self.forget = true;
                self.den_won = None;
                // (The player stops on the turn that tells the bridge: `stop_here`.)
            }
            Step::LifeChange => {
                if self.account.is_none() {
                    return;
                }
                self.life_going = Some(self.going());
                if self.faults.quiet_on_life && let Some(line) = self.line {
                    // `68b7ee2`'s `LiveDriver`: configured again with the quiet report, which the
                    // line writes; the judge, hearing the host has no activation, names nobody.
                    self.seq += 1;
                    let against = self.word_against;
                    self.word_now(line, None);
                    self.other_words -= 1;
                    self.word_against = against;
                }
            }
            Step::Emptied => {
                if self.account.is_none() {
                    self.signed_out_reset();
                    self.sim = Sim { queue_number: self.sim.queue_number + 1, playing: false, sounding: false, has_song: false, paused_by_call: false, lookup: None };
                }
            }
            Step::Name | Step::NameNothingLoaded => {
                if self.account.is_some() {
                    return;
                }
                self.signed_out_reset();
                self.accounts += 1;
                self.account = Some(self.accounts);
                let has_song = step == Step::Name;
                self.sim = Sim { queue_number: self.sim.queue_number + 1, playing: false, sounding: false, has_song, paused_by_call: false, lookup: None };
            }
            Step::Press(press) => self.press(press),
            Step::LookupDone | Step::LoadRefused => {
                let Some((ticket, at, how)) = self.sim.lookup else { return };
                // (Signed out: the lookup fails, its request ends dropped.)
                if self.account.is_none() {
                    self.dropped();
                    return;
                }
                self.sim.lookup = None;
                match how {
                    Lookup::Car if self.faults.car_dropped_first => {
                        self.events.push(HostEvent::Dropped { ticket });
                        self.events.push(HostEvent::Loaded { ticket });
                    }
                    Lookup::Car => self.events.push(HostEvent::Loaded { ticket }),
                    // The current queue comes back from the session and is carried on with:
                    // `loaded` there (`carried`); at `ef954a2` answered, and swept later.
                    Lookup::Carry if self.faults.carry_unloaded => self.stale.push((ticket, self.now)),
                    // (Already going with the queue it carries on with: nothing starts, and the
                    // request ends `dropped`.)
                    Lookup::Carry if self.going() => self.events.push(HostEvent::Dropped { ticket }),
                    Lookup::Carry => self.events.push(HostEvent::Loaded { ticket }),
                    Lookup::Resume if !self.faults.resume_unticketed => self.events.push(HostEvent::Loaded { ticket }),
                    Lookup::Page if !self.faults.no_inapp_tickets => self.events.push(HostEvent::Loaded { ticket }),
                    // The menu's PLAY reaches the service now (`claimQueue`'s press), carrying
                    // its tap and its ticket (round 3), which is handed straight to the player.
                    Lookup::InApp => {
                        self.pressed(self.now);
                        if !self.faults.no_inapp_tickets {
                            self.asked(ticket, at, true);
                            self.events.push(HostEvent::Loaded { ticket });
                        }
                    }
                    Lookup::Page | Lookup::Resume => {}
                }
                let was = self.going();
                // (A resumption puts back the saved queue: the queue last started, carried on
                // (odd tickets), or read back from disk as another (even).)
                if !(how == Lookup::Resume && ticket % 2 == 1 || how == Lookup::Carry) {
                    self.sim.queue_number += 1;
                }
                self.sim.has_song = true;
                self.sim.paused_by_call = false;
                self.den_won = None;
                if step == Step::LoadRefused {
                    // Loaded, held: the start is refused (a press may start it later).
                    let going = self.going();
                    self.sim.playing = false;
                    self.sim.sounding = false;
                    if going {
                        self.changed(true, false, Truth::Pressed(at));
                    }
                } else if how == Lookup::Carry && was {
                    // ("Play music" while the queue it carries on with is already going: no
                    // change, and its music's start is still the earlier one.)
                } else {
                    self.sim.playing = true;
                    self.sim.sounding = false;
                    self.changed(was, how != Lookup::Carry, Truth::Pressed(at));
                }
            }
            Step::LookupRefused => self.dropped(),
            Step::LookupNothing => {
                if self.faults.play_never_closed && matches!(self.sim.lookup, Some((_, _, Lookup::Page))) {
                    self.sim.lookup = None;
                } else {
                    self.dropped();
                }
            }
            Step::StaleEnds => self.stale_ends(false),
            Step::ServiceRestart => {
                // The old service's requests die with it, unended; what it had not yet told is
                // lost; the new one says it is new (`attached`), and its player is stopped.
                self.sim.lookup = None;
                self.stale.clear();
                self.events.clear();
                if !self.faults.no_attached {
                    self.events.push(HostEvent::Attached {});
                }
                self.sim.playing = false;
                self.sim.sounding = false;
                self.sim.paused_by_call = false;
                self.truth = None;
            }
            Step::PickupPaused => {
                if self.account.is_none() || !self.sim.has_song || self.skip > 0 || self.fail_in > 0 || self.fail_after_in > 0 {
                    return;
                }
                let going = self.going();
                self.sim.queue_number += 1;
                self.sim.playing = false;
                self.sim.sounding = false;
                // (It takes a later place: a call's waiting Play is let go.)
                self.sim.paused_by_call = false;
                if going {
                    self.events.push(HostEvent::Went { going: false, new_queue: false, by_core: true, at_ms: Some(self.now) });
                }
                self.truth = None;
                if self.faults.loaded_unknown {
                    self.unknown += 1;
                    self.events.push(HostEvent::Loaded { ticket: self.unknown });
                }
            }
            Step::Sounds => {
                if self.going() {
                    self.sim.sounding = true;
                }
            }
            // (The player's own advance does not move `QueuePlayer.whole`: not a start, and
            // nothing the captured player shows changes.)
            Step::NextByItself => {}
            Step::Stall => {
                if self.going() {
                    self.sim.sounding = false;
                }
            }
            Step::Recover => {
                if self.going() {
                    self.sim.sounding = true;
                }
            }
            Step::CallStart => {
                if self.going() {
                    self.by_itself(false);
                    self.sim.paused_by_call = true;
                }
            }
            Step::CallEnd => {
                // (Signed out, the app starts nothing, a call's end included.)
                if self.sim.paused_by_call && self.sim.has_song && self.account.is_some() {
                    self.sim.paused_by_call = false;
                    self.by_itself(true);
                }
            }
            Step::SystemPause => {
                if self.going() {
                    self.by_itself(false);
                }
            }
            // (The step's own turn is taken; the next n are not.)
            Step::NoTurn(n) => self.skip = self.skip.max(n + 1),
            Step::FailTurn => self.fail_in = 2,
            Step::FailAfterRun => self.fail_after_in = 2,
            Step::RefuseStop => self.refuse_stop = true,
            Step::Wait(ms) => self.now += ms,
        }
        if !self.going() && !matches!(self.truth, Some(Truth::Core)) {
            self.truth = None;
        }
        self.now += 200;
    }

    /// The app hands the bridge this turn, as it would (or does not take it, or it fails).
    fn take_turn(&mut self) {
        self.turned = false;
        if self.skip > 0 {
            self.skip -= 1;
            return;
        }
        if self.fail_in > 0 && {
            self.fail_in -= 1;
            self.fail_in == 0
        } {
            // The bridge did not run: the app keeps what it had to tell.
            return;
        }
        let failed_after = self.fail_after_in > 0 && {
            self.fail_after_in -= 1;
            self.fail_after_in == 0
        };
        self.turn(failed_after);
        self.turned = !failed_after;
    }

    /// Signed out, the player is emptied or given the next account's queue before the turn
    /// that stops it: a lookup still out fails (its request ends dropped), and music going
    /// stops, told as the app's own stop.
    fn signed_out_reset(&mut self) {
        self.dropped();
        if self.going() {
            self.events.push(HostEvent::Went { going: false, new_queue: false, by_core: false, at_ms: Some(self.now) });
        }
        self.truth = None;
    }

    /// R4: the account was retired: on the turn that tells the bridge, before it looks, the app
    /// stops the player (`LinkSide.stopHere`): a start still being looked up is overtaken and
    /// will not play, every ticket ends, and the stop is told. What was done before it, even
    /// after the retirement, is the retired account's: the bridge credits none of it.
    fn stop_here(&mut self) {
        if let Some((ticket, _, how)) = self.sim.lookup.take()
            && self.ticketed(how)
        {
            self.events.push(HostEvent::Dropped { ticket });
        }
        for (ticket, _) in std::mem::take(&mut self.stale) {
            self.events.push(HostEvent::Dropped { ticket });
        }
        let was = self.going();
        self.sim.playing = false;
        self.sim.sounding = false;
        self.sim.paused_by_call = false;
        if was {
            self.events.push(HostEvent::Went { going: false, new_queue: false, by_core: false, at_ms: Some(self.now) });
        }
        self.truth = None;
    }

    /// A report the line client sends on the current line: it names only that account's
    /// activations, and a sounding one carries its true start.
    fn sent(&mut self, account: u64, report: &Value) {
        let Some(act) = report["act"].as_u64() else { return };
        if let Some(line) = self.line {
            self.seq += 1;
            self.claims.insert((line.account_generation, line.line_generation, act), self.seq);
            // The judge, hearing a claim after Den's newer start, names Den again.
            if self.den_won.is_some() {
                self.rejudge = true;
            }
        }
        let Some(&(made_under, start)) = self.made.get(&act) else { return };
        if made_under != Some(account) {
            self.sent_fault.get_or_insert("R4: a report sent names an activation made under another account");
        } else if report["sounding"].as_bool() == Some(true) && start.is_some() && report["started_at_ms"].as_u64() != start {
            self.sent_fault.get_or_insert("R3: a report sent carries a start that is not the start's");
        }
    }

    /// One turn of the app's; `failed_after`: the bridge runs, then the app's turn fails (its
    /// reports are lost; its events were taken, unless the app keeps them).
    fn turn(&mut self, failed_after: bool) {
        if self.forget {
            self.stop_here();
        }
        // (An overtaken request ends within a minute: its lookup's own end.)
        self.stale_ends(true);
        if let Some(Truth::Unpressed(None)) = self.truth
            && self.going()
        {
            self.truth = Some(Truth::Unpressed(Some(self.now)));
        }
        if std::mem::take(&mut self.rejudge) && let Some(line) = self.line {
            self.word_now(line, Some((DEN, 1_000_000 + self.word)));
        }
        self.phone.test_claims = Some(self.claims.clone());
        let player = state_of(&self.sim);
        let event = if std::mem::take(&mut self.leave_owed) { Event::Leave } else { Event::Ingress };
        let forget_host = std::mem::take(&mut self.forget);
        self.nonce += 1;
        let base = self.nonce * 100;
        let input = Input {
            machine: self.machine,
            now_ms: self.now,
            event,
            player,
            nonces: (0..14).map(|n| format!("{:032x}", base + n)).collect(),
            choices: Vec::new(),
            car: self.car,
            in_jam: false,
            line_status: None,
            forget_host,
            events: self.events.clone(),
        };
        if !(failed_after && self.faults.keep_after_run) {
            self.events.clear();
        }
        let stopped = Cell::new(false);
        let refuse_all = self.faults.refuse_stops;
        let refuse = Cell::new(std::mem::take(&mut self.refuse_stop));
        let refused = Cell::new(false);
        let sim = self.sim.clone();
        let apply = |command: &Command, _: &Ready, _, _, _, _| {
            if *command != Command::Moved {
                return None;
            }
            let mut player = state_of(&sim);
            if refuse_all || refuse.replace(false) {
                refused.set(true);
                return Some(ApplyResult { changed: 0, player });
            }
            stopped.set(true);
            player.playing = false;
            player.sounding_queue = None;
            Some(ApplyResult { changed: 1, player })
        };
        let output = self.phone.turn(input, &apply, &|_: Act, _: bool| {});
        self.other_words_seen = std::mem::take(&mut self.other_words);
        // The port's contract: a stream the app may not send is a fault of the app's (or of this
        // search's generator).
        if let Some(clause) = output.contract_broken.first() {
            self.sent_fault.get_or_insert(clause);
        }
        self.refuse_stop |= refuse.get() && !refuse_all;
        if refused.get() && !refuse_all {
            self.refused_at = Some(self.now);
        }
        if stopped.get() {
            let was = self.going();
            self.sim.playing = false;
            self.sim.sounding = false;
            self.sim.paused_by_call = false;
            self.truth = None;
            // (The word's stop is core's: the app reports it as such.)
            if was {
                self.events.push(HostEvent::Went { going: false, new_queue: false, by_core: true, at_ms: Some(self.now) });
            }
        }
        if let Some(den) = self.den_won.as_mut() {
            *den += 1;
        }
        if let Some(act) = self.act() {
            let start = match self.truth {
                Some(Truth::Pressed(at) | Truth::Unpressed(Some(at))) if self.going() => Some(at),
                _ => None,
            };
            self.made.entry(act).or_insert((self.account, start));
        }
        if failed_after {
            // (The bridge made what it made: the start's activation is that one.)
            if let (Some(truth @ (Truth::Pressed(_) | Truth::Unpressed(Some(_)))), Some(act), true) = (self.truth, self.act(), self.going())
                && Some(act) != self.truth_from
            {
                self.credited = Some((truth, act));
            }
            return;
        }
        for effect in &output.effects {
            if let Some(report) = effect.get("host_report") {
                match (self.line, self.offline) {
                    (Some(line), false) => self.sent(line.account_generation, report),
                    _ => self.pending_report = Some(report.clone()),
                }
            }
        }
    }

    /// The rule, after a step and its turn: what is wrong, if anything.
    fn check(&mut self, step: Step) -> Option<&'static str> {
        if let Some(fault) = self.sent_fault.take() {
            return Some(fault);
        }
        let life_going = self.life_going.take().filter(|_| step == Step::LifeChange);
        if !self.turned {
            return None;
        }
        let act = self.act();
        let rule = self.phone.device.host_rule()?;
        let state = serde_json::to_value(rule.state()).ok()?;
        let stopping = rule.stopping().is_some();
        // R2: sound (the player going) if and only if an activation; one with nothing to play
        // is ended.
        if self.going() && act.is_none() && !stopping && !self.faults.refuse_stops {
            return Some("R2: the phone plays with no activation");
        }
        if act.is_some() && !self.sim.has_song {
            return Some("R2: an activation with the player emptied");
        }
        // R4: the account's activation ends when it is retired; a change of the same account's
        // life is not a retirement.
        if step == Step::Retire && act.is_some() {
            return Some("R4: an activation outlives its account's retirement");
        }
        // (Only a turn in which no other word came: the judge's other words stop the phone by
        // their own right.)
        if life_going == Some(true) && !self.going() && self.other_words_seen == 0 && !self.word_against {
            return Some("R4: a change of the account's life stopped its music");
        }
        // R3, exactly: a start is a new activation, and one only, timed from the tap that made
        // it, or from the first turn that saw it going.
        if self.going() && let Some(act) = act {
            match self.truth {
                Some(truth @ (Truth::Pressed(at) | Truth::Unpressed(Some(at)))) => {
                    if Some(act) == self.truth_from {
                        return Some("R3: a start did not make a new activation");
                    }
                    if self.credited.is_some_and(|(credited, first)| credited == truth && first != act) {
                        return Some("R3: one start made a second activation");
                    }
                    self.credited = Some((truth, act));
                    if state["started_at_ms"].as_u64() != Some(at) {
                        return Some("R3: the activation's start is not the start's");
                    }
                }
                _ => {}
            }
        }
        // The word: after a newer start elsewhere the phone does not play, and holds nothing,
        // until the next press here (a refused stop is asked again a second later).
        // (Only what the judge could have heard: an activation of the phone's claimed on this
        // line; one not reported yet is judged when it is, and the judge names Den again.)
        if let Some(turns) = self.den_won
            && turns >= 2
            && !self.rejudge
            && self.refused_at.is_none_or(|at| self.now > at + 2_000)
            && let Some(line) = self.line
            && let Some(act) = act
            && self.claims.contains_key(&(line.account_generation, line.line_generation, act))
        {
            if self.going() && self.sim.sounding {
                return Some("word: two sounding at rest after a newer start elsewhere");
            }
            return Some("word: the phone holds an activation after a newer start elsewhere");
        }
        None
    }
}

/// One sequence: the first step that breaks the rule, if any.
fn run(faults: Faults, mutation: Option<Mutation>, seed: u64, length: usize) -> Option<(Vec<Step>, &'static str)> {
    let mut rng = Rng(seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1);
    let mut world = World::new(faults, mutation, seed);
    let mut steps = Vec::new();
    for _ in 0..length {
        let step = step_at(&mut rng);
        steps.push(step);
        world.apply_step(step);
        world.take_turn();
        if let Some(why) = world.check(step) {
            return Some((steps, why));
        }
    }
    // Round 4: the world comes to rest. The turns come again, the lookup still out comes to
    // nothing, and two minutes pass: a ticket the app opened and never ended is found (C1).
    world.skip = 0;
    world.fail_in = 0;
    world.fail_after_in = 0;
    for step in [Step::LookupNothing, Step::Wait(crate::link_contract::OPEN_MOST_MS + 1_000)] {
        steps.push(step);
        world.apply_step(step);
        world.take_turn();
        if let Some(why) = world.check(step) {
            return Some((steps, why));
        }
    }
    None
}

/// What set a failing sequence apart, for grouping.
fn trigger(steps: &[Step]) -> &'static str {
    let has = |wanted: fn(&Step) -> bool| steps.iter().any(wanted);
    if has(|step| matches!(step, Step::Press(Press::InApp | Press::Page))) {
        "a start looked up in the app"
    } else if has(|step| matches!(step, Step::Press(Press::Lookup | Press::Resume))) {
        "a lookup"
    } else if has(|step| matches!(step, Step::NoTurn(_) | Step::FailTurn | Step::FailAfterRun)) {
        "turns that did not come"
    } else if has(|step| *step == Step::LifeChange) {
        "a life change"
    } else if has(|step| *step == Step::Retire) {
        "an account retired"
    } else if has(|step| *step == Step::OfflineOn) {
        "Offline"
    } else if has(|step| matches!(step, Step::WordElsewhere | Step::MoveHere | Step::MoveHerePaused)) {
        "a word"
    } else {
        "none of those"
    }
}

/// Each kind of fault: the seed of its shortest failing sequence, and the sequence.
type Found = BTreeMap<(&'static str, &'static str), (u64, Vec<Step>)>;

/// `first`: stop at the first failing sequence (a check shown to bite).
fn search(faults: Faults, mutation: Option<Mutation>, sequences: u64, length: usize, first: bool) -> (u64, Found) {
    let mut shortest = Found::new();
    let mut ran = 0;
    for seed in 1..=sequences {
        ran += 1;
        if let Some((steps, why)) = run(faults, mutation, seed, length) {
            let key = (why, trigger(&steps));
            if shortest.get(&key).is_none_or(|(_, known)| steps.len() < known.len()) {
                shortest.insert(key, (seed, steps));
            }
            if first {
                break;
            }
        }
    }
    (ran, shortest)
}

fn print(name: &str, ran: u64, found: &Found, took: std::time::Duration) {
    eprintln!("search ({name}): {ran} sequences in {:.1} s, {} kinds of fault", took.as_secs_f64(), found.len());
    for ((why, trigger), (seed, steps)) in found {
        eprintln!("  {why} [{trigger}]\n    seed {seed}, shortest ({} steps): {steps:?}", steps.len());
    }
}

const SEQUENCES: u64 = 20_000;
const LENGTH: usize = 40;

#[test]
fn the_search_finds_nothing_with_the_rule() {
    let started = std::time::Instant::now();
    let (ran, found) = search(Faults::default(), None, SEQUENCES, LENGTH, false);
    print("the app and bridge as they are", ran, &found, started.elapsed());
    assert_eq!(ran, SEQUENCES, "the search ran fewer sequences than asked");
    assert!(found.is_empty(), "the rule is broken: see the shortest sequences above");
}

#[test]
#[ignore = "P34 round 4: run by hand to show what the search finds with the app and bridge as at 86bf82f"]
fn the_search_on_the_app_as_at_86bf82f() {
    let started = std::time::Instant::now();
    let (ran, found) = search(AT_86BF82F, Some(Mutation::PressKeepsLoading), SEQUENCES, LENGTH, false);
    print("the app reporting, and the bridge, as at 86bf82f", ran, &found, started.elapsed());
    assert_eq!(ran, SEQUENCES);
    assert!(!found.is_empty());
}

#[test]
#[ignore = "P34 round 3: run by hand to show what the search finds with the app reporting as at 68b7ee2"]
fn the_search_on_the_app_as_at_68b7ee2() {
    let started = std::time::Instant::now();
    let (ran, found) = search(AT_68B7EE2, None, SEQUENCES, LENGTH, false);
    print("the app reporting as at 68b7ee2", ran, &found, started.elapsed());
    assert_eq!(ran, SEQUENCES);
    assert!(!found.is_empty());
}

#[test]
fn each_check_bites_when_its_cure_is_taken_away() {
    // P34 round 3: one cure taken away at a time, the search finds a fault within its count.
    let one = |set: fn(&mut Faults)| {
        let mut faults = Faults::default();
        set(&mut faults);
        faults
    };
    let cases: Vec<(&str, Faults, Option<Mutation>)> = vec![
        ("app: in-app and page starts with no ticket (MUST 1a)", one(|f| f.no_inapp_tickets = true), None),
        ("app: the quiet report on a life change (MUST 2)", one(|f| f.quiet_on_life = true), None),
        ("app: a dropped start handed on as loaded (round 3, MUST 1b)", one(|f| f.dropped_as_loaded = true), None),
        ("app: events kept after a turn the bridge ran (LATER 5)", one(|f| f.keep_after_run = true), None),
        ("model: every stop the word asks refused (the word check)", one(|f| f.refuse_stops = true), None),
        ("bridge: a looked-up start not credited to its tap", Faults::default(), Some(Mutation::NoTicketCredit)),
        ("bridge: a dropped start leaves its press", Faults::default(), Some(Mutation::DroppedLeavesPress)),
        ("bridge: a press survives the player stopping", Faults::default(), Some(Mutation::StopKeepsPress)),
        ("bridge: the retired account's activation not ended", Faults::default(), Some(Mutation::NoForget)),
        ("app: a car's request ended before its queue is handed over (round 4, MUST 1)", one(|f| f.car_dropped_first = true), None),
        ("app: an in-app PLAY that plays nothing never ends its ticket (round 4, MUST 2)", one(|f| f.play_never_closed = true), None),
        ("app: a queue taken up unasked reported loaded (round 4, MUST 3)", one(|f| f.loaded_unknown = true), None),
        ("app: \"play music\" carrying on never ends its ticket loaded (round 5, LATER 2)", one(|f| f.carry_unloaded = true), None),
        ("app: a service made again does not say so (round 5, LATER 3b)", one(|f| f.no_attached = true), None),
        ("bridge: a press does not take a loaded queue's claim (round 4, MUST 3)", Faults::default(), Some(Mutation::PressKeepsLoading)),
    ];
    let mut missed = Vec::new();
    for (name, faults, mutation) in cases {
        let started = std::time::Instant::now();
        let (ran, found) = search(faults, mutation, SEQUENCES, LENGTH, true);
        print(name, ran, &found, started.elapsed());
        if found.is_empty() {
            missed.push(name);
        }
    }
    assert!(missed.is_empty(), "no fault found with these cures taken away: {missed:?}");
    // (LATER 4's cure, a press cleared by core's start or stop, is kept though nothing reaches
    // it: every start with no press of its own comes after a stop of the player's own, which
    // clears the press too. Run, and shown, not asserted.)
    let started = std::time::Instant::now();
    let (ran, found) = search(Faults::default(), Some(Mutation::CoreKeepsPress), SEQUENCES, LENGTH, true);
    print("bridge: a press survives core's start or stop (LATER 4; not reached)", ran, &found, started.elapsed());
}

/// A failing sequence again, from its seed: the step that broke the rule and why.
fn replay(faults: Faults, seed: u64) -> Option<(usize, Step, &'static str)> {
    let (steps, why) = run(faults, None, seed, LENGTH)?;
    Some((steps.len() - 1, *steps.last().unwrap(), why))
}

#[test]
#[ignore = "run by hand: P34_REPLAY=<now|68b7ee2>:<seed>, e.g. 68b7ee2:123"]
fn replay_a_seed() {
    let wanted = std::env::var("P34_REPLAY").expect("P34_REPLAY=<now|68b7ee2>:<seed>");
    let (faults, seed) = wanted.split_once(':').unwrap();
    let faults = if faults == "68b7ee2" { AT_68B7EE2 } else { Faults::default() };
    let seed: u64 = seed.parse().unwrap();
    let mut rng = Rng(seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1);
    let mut world = World::new(faults, None, seed);
    for n in 0..LENGTH {
        let step = step_at(&mut rng);
        world.apply_step(step);
        let sent = format!("{:?}", world.events);
        world.take_turn();
        let why = world.check(step);
        eprintln!("   events {sent}");
        eprintln!("{n:2} {step:?} now {} turned {} going {} act {:?} truth {:?} report {}", world.now, world.turned, world.going(), world.act(),
            world.truth, world.phone.device.host_rule().map(|rule| serde_json::to_string(&rule.state()).unwrap()).unwrap_or_default());
        if let Some(why) = why {
            eprintln!("broken: {why}");
            break;
        }
    }
    eprintln!("replay: {:?}", replay(faults, seed));
}

// ---- Fixed sequences, through the full `Phone::turn` -----------------------------------------
//
// The re-checks' findings, the reviews' cases and the away cases, as steps through the whole
// turn, the app reporting as round 3 has it, checked after every step as the search is.

fn clean(steps: &[Step]) -> World {
    let mut world = World::new(Faults::default(), None, 7);
    for step in steps {
        world.apply_step(*step);
        world.take_turn();
        assert_eq!(world.check(*step), None, "{step:?} in {steps:?}");
    }
    world
}

/// The same steps with the app reporting as at `68b7ee2`: the first fault, if any.
fn at_68b7ee2(steps: &[Step]) -> Option<&'static str> {
    let mut world = World::new(AT_68B7EE2, None, 7);
    steps.iter().find_map(|step| {
        world.apply_step(*step);
        world.take_turn();
        world.check(*step)
    })
}

impl World {
    fn started_at(&self) -> Option<u64> {
        serde_json::to_value(self.phone.device.host_rule().unwrap().state()).unwrap()["started_at_ms"].as_u64()
    }

    fn truth_at(&self) -> Option<u64> {
        match self.truth {
            Some(Truth::Pressed(at) | Truth::Unpressed(Some(at))) => Some(at),
            _ => None,
        }
    }
}

mod fixed {
    use super::*;

    fn press(press: Press) -> Step {
        Step::Press(press)
    }

    #[test]
    fn finding_1_a_row_tapped_in_the_queue_is_a_new_start_from_its_tap() {
        let world = clean(&[Step::Ready, press(Press::Start), Step::Wait(4_000), press(Press::PlayPause), Step::Wait(4_000), press(Press::QueueRow)]);
        assert!(world.going());
        assert_eq!(world.started_at(), world.truth_at());
    }

    #[test]
    fn finding_2_a_start_in_offline_is_an_activation_with_its_time() {
        let world = clean(&[
            Step::Ready, press(Press::Start), press(Press::PlayPause), Step::OfflineOn, Step::Wait(4_000), press(Press::MediaKey),
            Step::Wait(4_000), Step::OfflineOff, Step::Ready, Step::Wait(1_000),
        ]);
        assert!(world.going());
        assert_eq!(world.started_at(), world.truth_at());
    }

    #[test]
    fn finding_3_a_start_before_the_next_accounts_ready_is_its_own_with_its_time() {
        for left in [true, false] {
            let mut steps = vec![Step::Ready];
            if left {
                steps.push(press(Press::Start));
            }
            steps.extend([Step::Retire, Step::Name, Step::Wait(4_000), press(Press::PlayPause), Step::Wait(4_000), Step::Ready, Step::Wait(1_000)]);
            let world = clean(&steps);
            assert!(world.going() && world.act().is_some(), "{steps:?}");
            assert_eq!(world.made[&world.act().unwrap()].0, Some(2));
            assert_eq!(world.started_at(), world.truth_at());
        }
    }

    #[test]
    fn must_1_a_lookup_overtaken_by_a_later_one_is_timed_from_the_later_press() {
        let world = clean(&[Step::Ready, press(Press::Lookup), Step::Wait(8_000), press(Press::Lookup), Step::Wait(500), Step::LookupDone]);
        assert!(world.going());
        assert_eq!(world.started_at(), world.truth_at());
    }

    #[test]
    fn must_1_play_on_the_old_queue_while_a_lookup_is_out_and_then_the_lookup() {
        let mut world = clean(&[Step::Ready, press(Press::Start), press(Press::PlayPause), press(Press::Lookup), Step::Wait(3_000), press(Press::PlayPause)]);
        assert!(world.going());
        assert_eq!(world.started_at(), world.truth_at());
        for step in [Step::Wait(3_000), Step::LookupDone] {
            world.apply_step(step);
            world.take_turn();
            assert_eq!(world.check(step), None);
        }
        assert_eq!(world.started_at(), world.truth_at());
    }

    #[test]
    fn must_1_a_lookup_longer_than_ten_seconds_keeps_its_press() {
        let world = clean(&[Step::Ready, press(Press::Lookup), Step::Wait(14_000), Step::Wait(6_000), Step::LookupDone]);
        assert_eq!(world.started_at(), world.truth_at());
    }

    #[test]
    fn round_3_must_1a_a_menus_play_is_timed_from_its_tap_not_its_songs() {
        // A menu's Play on an album, its lookup 3 s: the music is the tap's.
        let steps = [Step::Ready, press(Press::Start), press(Press::PlayPause), press(Press::InApp), Step::Wait(3_000), Step::LookupDone];
        let world = clean(&steps);
        assert_eq!(world.started_at(), world.truth_at());
        assert_eq!(at_68b7ee2(&steps), Some("R3: the activation's start is not the start's"));
    }

    #[test]
    fn round_3_must_1b_a_dropped_car_start_leaves_nothing_for_the_next_list() {
        // The car's list A, slow; a long list B tapped on the phone overtakes it (A's request
        // ends, dropped); B plays: B is B's tap, not A's.
        // (A's own lookup comes back, overtaken, while B's list is still being read.)
        let steps = [Step::Ready, press(Press::Lookup), Step::Wait(6_000), press(Press::Page), Step::Wait(500), Step::StaleEnds, Step::LookupDone];
        let world = clean(&steps);
        assert!(world.going());
        assert_eq!(world.started_at(), world.truth_at());
        assert_eq!(at_68b7ee2(&steps), Some("R3: the activation's start is not the start's"));
    }

    #[test]
    fn review_5_a_change_of_the_accounts_life_keeps_its_music_and_activation() {
        let steps = [Step::Ready, press(Press::Start), Step::Wait(1_000), Step::LifeChange, Step::Wait(2_000)];
        let world = clean(&steps);
        assert!(world.going() && world.act().is_some());
    }

    #[test]
    fn review_6_a_failed_turn_keeps_the_press_time() {
        let world = clean(&[Step::Ready, Step::FailTurn, press(Press::Start), Step::Wait(1_000)]);
        assert_eq!(world.started_at(), world.truth_at());
    }

    #[test]
    fn later_5_a_turn_that_fails_after_the_bridge_ran_makes_no_second_activation() {
        let steps = [Step::Ready, Step::FailAfterRun, press(Press::Start), Step::Wait(1_000), Step::Wait(1_000)];
        let world = clean(&steps);
        assert_eq!(world.started_at(), world.truth_at());
        assert_eq!(at_68b7ee2(&steps), Some("R3: one start made a second activation"));
    }

    #[test]
    fn review_6_play_pause_play_before_the_first_turn_is_timed_from_the_last_play() {
        let world = clean(&[Step::NoTurn(4), press(Press::MediaKey), press(Press::MediaKey), Step::Wait(2_000), press(Press::MediaKey), Step::Ready]);
        assert!(world.going());
        assert_eq!(world.started_at(), world.truth_at());
    }

    #[test]
    fn review_6_play_with_nothing_loaded_is_timed_from_the_press() {
        let world = clean(&[Step::Ready, Step::Retire, Step::NameNothingLoaded, press(Press::Resume), Step::Wait(5_000), Step::LookupDone]);
        assert!(world.going());
        assert_eq!(world.started_at(), world.truth_at());
    }

    #[test]
    fn a_word_naming_a_newer_start_elsewhere_stops_the_phone_even_after_a_refused_stop() {
        let world = clean(&[
            Step::Ready, press(Press::Start), Step::RefuseStop, Step::WordElsewhere, Step::Wait(1_500), Step::Wait(500), Step::Wait(500),
        ]);
        assert!(!world.going());
        assert_eq!(world.act(), None);
    }

    #[test]
    fn a_move_to_this_phone_is_cores_activation_and_no_second_one() {
        let world = clean(&[Step::Ready, Step::MoveHere, Step::Wait(1_000), Step::Sounds]);
        assert!(world.going() && world.act().is_some());
    }

    #[test]
    fn away_a_pause_and_a_play_again_is_a_new_start_from_its_press() {
        let world = clean(&[
            Step::Ready, press(Press::Start), Step::Lost, Step::Wait(3_000), press(Press::PlayPause), Step::Wait(3_000), press(Press::PlayPause),
            Step::Wait(3_000), Step::Ready, Step::Wait(1_000),
        ]);
        assert_eq!(world.started_at(), world.truth_at());
    }

    #[test]
    fn away_a_play_then_next_is_timed_from_the_play() {
        let world = clean(&[Step::Ready, Step::Lost, Step::Wait(1_000), press(Press::MediaKey), Step::Wait(3_000), press(Press::Next), Step::Wait(3_000), Step::Ready]);
        assert_eq!(world.started_at(), world.truth_at());
    }

    #[test]
    fn away_a_start_with_no_press_is_timed_from_the_turn_that_saw_it() {
        let world = clean(&[
            Step::Ready, press(Press::Start), Step::CallStart, Step::Lost, Step::Wait(20_000), Step::CallEnd, Step::Wait(30_000), Step::Ready, Step::Wait(1_000),
        ]);
        assert!(world.going());
        assert_eq!(world.started_at(), world.truth_at());
    }
}
