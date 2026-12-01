//! P34: a search over sequences, through the full `Phone::turn`, for the one rule of the phone
//! as host (brief P34, R1-R4). A made-up player and a made-up line; each step is a press, a
//! change of the player's own, a line event, a word, an account or Offline change, or turns
//! that do not come; the app then takes a turn as it would (or does not). After every step
//! the rule is checked, and every report the turns emit is checked against the line it goes
//! out on. Each failure is printed with its seed and shortest steps; `replay` takes the seed.
//!
//! Two models of the app around the same bridge: `P34`, the app at `cf37c2e` (the first press
//! since the last turn, lost when a turn fails; a list resumed with nothing loaded not shown as
//! being looked up; a change of the account's life taken as a retirement), and `Cure`, the app
//! as round 2 of P34 makes it.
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

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Mode {
    P34,
    Cure,
}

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
    /// A list or song that has to be looked up first (a tapped album on a slow line, the car's
    /// browse): a ticket; the music starts when `LookupDone` comes, if no later lookup has
    /// overtaken it and it is not refused.
    Lookup,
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
    /// The app's next turn fails (the bridge is not run: an ingress fault, a failed apply).
    FailTurn,
    /// The next stop the word asks of the player is refused once (it comes again a second on).
    RefuseStop,
    Wait(u64),
}

const PRESSES: [Press; 12] = [
    Press::Start, Press::QueueRow, Press::PlayPause, Press::Next, Press::Previous, Press::Seek,
    Press::QueueEdit, Press::Pickup, Press::SongChosen, Press::MediaKey, Press::Lookup, Press::Resume,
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
    match rng.below(44) {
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
        25 => Step::Press(Press::Lookup),
        26 | 27 => Step::LookupDone,
        28 => Step::LookupRefused,
        29 => Step::Sounds,
        30 => Step::NextByItself,
        31 => Step::Stall,
        32 => Step::Recover,
        33 => if rng.below(2) == 0 { Step::CallStart } else { Step::CallEnd },
        34 => Step::SystemPause,
        35 | 36 => Step::NoTurn(1 + rng.below(4) as u8),
        37 => Step::FailTurn,
        38 => Step::RefuseStop,
        _ => Step::Wait(500 + rng.below(14_000)),
    }
}

/// The made-up player, as the app would capture it.
#[derive(Clone, Debug)]
struct Sim {
    queue_number: u64,
    playing: bool,
    sounding: bool,
    has_song: bool,
    paused_by_call: bool,
    /// A lookup out: its ticket, when its press was made, and whether it is a resumption.
    lookup: Option<(u64, u64, bool)>,
}

fn state_of(sim: &Sim, shows_choosing: bool) -> PlayerState {
    let mut full = Full::default();
    if sim.has_song {
        full.now = Some(Entry { id: "song".into(), title: "North Arcade".into(), artist: "Pine Atlas".into(), duration: 230, ..Entry::default() });
    }
    PlayerState {
        queue_number: sim.queue_number,
        playing: sim.playing && sim.has_song,
        sounding_queue: (sim.playing && sim.sounding && sim.has_song).then_some(sim.queue_number),
        accepts_control: true,
        choosing: sim.lookup.filter(|(_, _, resume)| shows_choosing || !resume).map(|(ticket, _, _)| ticket),
        full,
        ..Default::default()
    }
}

/// The start the rule says the current activation is for.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Truth {
    /// Made by a press here: its time.
    Pressed(u64),
    /// No press explains it: the first turn that sees it going (None until that turn).
    Unpressed(Option<u64>),
    /// Core made it (a move carried out here).
    Core,
}

/// The app's own view of presses (the model of `LinkSide` and `PhoneLink`).
#[derive(Default)]
struct App {
    /// `P34`: the first press since the last turn's capture; lost if the turn fails.
    first: Option<u64>,
    /// `P34`: a press not yet told (told again, with no time, after a failed turn).
    untold: bool,
    /// `Cure`: the latest press here since the player last started or stopped (`LinkSide`).
    last: Option<u64>,
    /// `Cure`: the newest start the app saw since its last turn, with the press that made it
    /// (the looked-up start's own press when a lookup's music loads); kept if a turn fails.
    edge: Option<Option<u64>>,
}

struct World {
    mode: Mode,
    seed: u64,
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
    app: App,
    forget: bool,
    tickets: u64,
    /// Turns withheld for the coming steps, and a turn that will fail.
    skip: u8,
    /// Counts down to a turn that fails (the turn after the `FailTurn` step's own).
    fail_in: u8,
    refuse_stop: bool,
    refused_at: Option<u64>,
    /// Whether this step's turn was taken (the rule is checked only against a turn the
    /// bridge has had).
    turned: bool,
    truth: Option<Truth>,
    /// The activation there was when the current start was made (a start must not keep it).
    truth_from: Option<u64>,
    /// Activations seen: the account they were made under and the start they must carry.
    made: BTreeMap<u64, (Option<u64>, Option<u64>)>,
    since_ready: u32,
    /// The core report the line client holds while no line is up, sent after the next Ready.
    pending_report: Option<Value>,
    /// A fault found in what was sent, kept for this step's check.
    sent_fault: Option<&'static str>,
    /// Turns since a word named a newer start elsewhere, until the next press here.
    den_won: Option<u32>,
    /// The line client's claim record: reports sent claiming an activation, by line.
    claims: BTreeMap<(u64, u64, u64), u64>,
    /// Reports sent so far (each claim's number; a word's `seen` is the newest the judge had).
    seq: u64,
    /// The judge has seen a claim here after Den's newer start: it names Den again.
    rejudge: bool,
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
    fn new(mode: Mode, seed: u64) -> Self {
        let machine = test_link_machine(Some(seed | 1));
        Self {
            mode,
            seed,
            machine,
            phone: Phone::new(Some(seed | 1)),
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
            app: App::default(),
            forget: false,
            tickets: 0,
            skip: 0,
            fail_in: 0,
            refuse_stop: false,
            refused_at: None,
            turned: false,
            truth: None,
            truth_from: None,
            made: BTreeMap::new(),
            since_ready: 0,
            pending_report: None,
            sent_fault: None,
            den_won: None,
            claims: BTreeMap::new(),
            seq: 0,
            rejudge: false,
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

    /// The player has just changed: a start sets what the rule says it must be timed from;
    /// anything that leaves it not going clears it. The cured app sees the same edges as they
    /// happen (not a command core carried out): a start is credited to the looked-up start's
    /// press (`ticket_at`) or to the latest press since the last edge; a stop forgets presses.
    fn started(&mut self, was: bool, new_music: bool, truth: Truth, ticket_at: Option<u64>) {
        if self.going() && (!was || new_music) {
            self.truth = Some(truth);
            self.truth_from = self.act();
            if self.mode == Mode::Cure && truth != Truth::Core {
                self.app.edge = Some(ticket_at.or(self.app.last));
                self.app.last = None;
            }
        } else if !self.going() {
            self.truth = None;
            if was {
                self.app.last = None;
            }
        }
    }

    /// The app notes a press of the person's here (and the model of what the player does).
    fn note_press(&mut self, lookup: Option<u64>) {
        let at = self.now;
        match self.mode {
            Mode::P34 => {
                self.app.first.get_or_insert(at);
                self.app.untold = true;
            }
            // A looked-up start's press is kept with its ticket (`startAsked`), not as the
            // latest press: it times that start's music when it loads, and nothing else.
            Mode::Cure => {
                if lookup.is_none() {
                    self.app.last = Some(at);
                }
            }
        }
        self.den_won = None;
    }

    fn press(&mut self, press: Press) {
        // Signed out (Sign out tapped, no account named yet): the app starts nothing.
        if self.account.is_none() {
            return;
        }
        let press = if press == Press::Resume && self.sim.has_song { Press::MediaKey } else { press };
        if !self.sim.has_song && press != Press::Resume && press != Press::Lookup {
            return;
        }
        let at = self.now;
        let was = self.going();
        match press {
            Press::Lookup | Press::Resume => {
                self.tickets += 1;
                let ticket = self.tickets;
                // (A resumption is no ticket in the app: a plain press.)
                self.note_press((press == Press::Lookup).then_some(ticket));
                self.sim.lookup = Some((ticket, at, press == Press::Resume));
                return;
            }
            _ => self.note_press(None),
        }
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
        self.started(was, new_music, Truth::Pressed(at), None);
    }

    fn by_itself(&mut self, going: bool) {
        let was = self.going();
        self.sim.playing = going;
        self.sim.sounding = going;
        self.started(was, false, Truth::Unpressed(None), None);
    }

    fn ingress(&mut self, ingress: Ingress) {
        test_push_ingress(self.machine, ingress);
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
                self.since_ready = 0;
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
                let act = self.phone.device.host_rule().and_then(|rule| rule.act());
                let host = match step {
                    Step::WordHere => act.map(|act| (PHONE, act.get())),
                    Step::WordElsewhere => Some((DEN, 1_000_000 + self.word)),
                    _ => None,
                };
                if step == Step::WordHere && host.is_none() {
                    return;
                }
                self.word += 1;
                // The newest word decides: one naming here or nobody ends Den's.
                self.den_won = (step == Step::WordElsewhere).then_some(0);
                self.ingress(Ingress::Host(Heard::Word { line, word: line::Word {
                    n: self.word,
                    device: host.map(|(id, _)| DeviceId::new(u64::from(id)).unwrap()),
                    act: host.map(|(_, act)| Act::new(act).unwrap()),
                    away: false, car: false, seen: self.seq,
                } }));
            }
            Step::MoveHere | Step::MoveHerePaused => {
                // (A move is carried out in a turn: none while turns are withheld.)
                if self.line.is_none() || self.account.is_none() || self.skip > 0 || self.fail_in > 0 {
                    return;
                }
                let paused = step == Step::MoveHerePaused;
                let was = self.going();
                self.sim.queue_number += 1;
                self.sim.has_song = true;
                self.sim.playing = !paused;
                self.sim.sounding = !paused;
                self.sim.paused_by_call = false;
                self.phone.test_adopt = Some(paused);
                self.den_won = None;
                self.started(was, true, Truth::Core, None);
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
                // R4: the player stops when the account is retired; the lookup out is dropped.
                self.sim.playing = false;
                self.sim.sounding = false;
                self.sim.lookup = None;
                self.app = App::default();
                self.truth = None;
            }
            Step::LifeChange => {
                if self.account.is_none() {
                    return;
                }
                if self.mode == Mode::P34 {
                    // (What the app does here is the fault: it stops the music, or has the
                    // bridge forget the activation, though the account is the same.)
                    if self.going() {
                        self.sent_fault.get_or_insert("R4: a change of the account's life stopped its music");
                    } else if self.act().is_some() {
                        self.sent_fault.get_or_insert("R4: a change of the account's life ended its activation");
                    }
                    // `cf37c2e`: the scope changed, so the account was taken as retired: the
                    // bridge forgets and the player is stopped.
                    self.forget = true;
                    self.sim.playing = false;
                    self.sim.sounding = false;
                    self.truth = None;
                }
            }
            Step::Emptied => {
                if self.account.is_none() {
                    self.sim = Sim { queue_number: self.sim.queue_number + 1, playing: false, sounding: false, has_song: false, paused_by_call: false, lookup: None };
                }
            }
            Step::Name | Step::NameNothingLoaded => {
                if self.account.is_some() {
                    return;
                }
                self.accounts += 1;
                self.account = Some(self.accounts);
                let has_song = step == Step::Name;
                self.sim = Sim { queue_number: self.sim.queue_number + 1, playing: false, sounding: false, has_song, paused_by_call: false, lookup: None };
            }
            Step::Press(press) => self.press(press),
            Step::LookupDone => {
                let Some((_, at, resume)) = self.sim.lookup.take() else { return };
                if self.account.is_none() {
                    return;
                }
                let was = self.going();
                self.sim.queue_number += 1;
                self.sim.has_song = true;
                self.sim.playing = true;
                self.sim.sounding = false;
                self.sim.paused_by_call = false;
                self.den_won = None;
                // (A resumption is not a ticket in the app: its press is the latest one.)
                self.started(was, true, Truth::Pressed(at), (!resume).then_some(at));
            }
            Step::LookupRefused => self.sim.lookup = None,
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
            Step::RefuseStop => self.refuse_stop = true,
            Step::Wait(ms) => self.now += ms,
        }
        if !self.going() && !matches!(self.truth, Some(Truth::Core)) {
            self.truth = None;
        }
        self.now += 200;
    }

    /// The app hands the bridge this turn, as it would (or does not take it).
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
            // The turn's capture was taken, the bridge did not run it.
            if self.mode == Mode::P34 {
                self.app.first = None;
            }
            return;
        }
        self.turn();
        self.turned = true;
    }

    fn choices(&mut self) -> Vec<Choice> {
        let mut choices = Vec::new();
        match self.mode {
            Mode::P34 => {
                if std::mem::take(&mut self.app.untold) {
                    choices.push(Choice { who: Who::Here, what: What::Playing, at_ms: self.app.first.take() });
                }
            }
            Mode::Cure => {}
        }
        choices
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

    /// One turn of the app's.
    fn turn(&mut self) {
        if let Some(Truth::Unpressed(None)) = self.truth
            && self.going()
        {
            self.truth = Some(Truth::Unpressed(Some(self.now)));
        }
        if std::mem::take(&mut self.rejudge) && let Some(line) = self.line {
            self.word += 1;
            self.ingress(Ingress::Host(Heard::Word { line, word: line::Word {
                n: self.word,
                device: Some(DeviceId::new(u64::from(DEN)).unwrap()),
                act: Some(Act::new(1_000_000 + self.word).unwrap()),
                away: false, car: false, seen: self.seq,
            } }));
        }
        self.phone.test_claims = Some(self.claims.clone());
        let shows_choosing = self.mode == Mode::Cure;
        let player = state_of(&self.sim, shows_choosing);
        let event = if std::mem::take(&mut self.leave_owed) { Event::Leave } else { Event::Ingress };
        let choices = self.choices();
        let start = self.app.edge.take().map(|at_ms| StartSeen { at_ms });
        let forget_host = std::mem::take(&mut self.forget);
        self.nonce += 1;
        let base = self.nonce * 100;
        let input = Input {
            machine: self.machine,
            now_ms: self.now,
            event,
            player,
            nonces: (0..14).map(|n| format!("{:032x}", base + n)).collect(),
            choices,
            car: self.car,
            line_status: None,
            forget_host,
            start,
        };
        let stopped = Cell::new(false);
        let refuse = Cell::new(std::mem::take(&mut self.refuse_stop));
        let refused = Cell::new(false);
        let sim = self.sim.clone();
        let apply = |command: &Command, _: &Ready, _, _, _, _| {
            if *command != Command::Moved {
                return None;
            }
            let mut player = state_of(&sim, shows_choosing);
            if refuse.replace(false) {
                refused.set(true);
                return Some(ApplyResult { changed: 0, player });
            }
            stopped.set(true);
            player.playing = false;
            player.sounding_queue = None;
            Some(ApplyResult { changed: 1, player })
        };
        let output = self.phone.turn(input, &apply, &|_: Act, _: bool| {});
        self.refuse_stop |= refuse.get();
        if refused.get() {
            self.refused_at = Some(self.now);
        }
        if stopped.get() {
            self.sim.playing = false;
            self.sim.sounding = false;
            self.sim.paused_by_call = false;
            self.truth = None;
        }
        if self.line.is_some() {
            self.since_ready += 1;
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
        if !self.turned {
            return None;
        }
        let act = self.act();
        let rule = self.phone.device.host_rule()?;
        let state = serde_json::to_value(rule.state()).ok()?;
        let stopping = rule.stopping().is_some();
        // R2: sound (the player going) if and only if an activation; one with nothing to play
        // is ended.
        if self.going() && act.is_none() && !stopping {
            return Some("R2: the phone plays with no activation");
        }
        if act.is_some() && !self.sim.has_song {
            return Some("R2: an activation with the player emptied");
        }
        // R4: the account's activation ends when it is retired.
        if step == Step::Retire && act.is_some() {
            return Some("R4: an activation outlives its account's retirement");
        }
        // R3, exactly: a start is a new activation, timed from the press that made it, or from
        // the first turn that saw it going.
        if self.going() && let Some(act) = act {
            match self.truth {
                Some(Truth::Pressed(at) | Truth::Unpressed(Some(at))) => {
                    if Some(act) == self.truth_from {
                        return Some("R3: a start did not make a new activation");
                    }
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
fn run(mode: Mode, seed: u64, length: usize) -> Option<(Vec<Step>, &'static str)> {
    let mut rng = Rng(seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1);
    let mut world = World::new(mode, seed);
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
    None
}

/// What set a failing sequence apart, for grouping.
fn trigger(steps: &[Step]) -> &'static str {
    let has = |wanted: fn(&Step) -> bool| steps.iter().any(wanted);
    if has(|step| matches!(step, Step::Press(Press::Lookup | Press::Resume))) {
        "a lookup"
    } else if has(|step| matches!(step, Step::NoTurn(_) | Step::FailTurn)) {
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

fn search(mode: Mode, sequences: u64, length: usize) -> (u64, Found) {
    let mut shortest = Found::new();
    let mut ran = 0;
    for seed in 1..=sequences {
        ran += 1;
        if let Some((steps, why)) = run(mode, seed, length) {
            let key = (why, trigger(&steps));
            if shortest.get(&key).is_none_or(|(_, known)| steps.len() < known.len()) {
                shortest.insert(key, (seed, steps));
            }
        }
    }
    (ran, shortest)
}

fn print(mode: Mode, ran: u64, found: &Found, took: std::time::Duration) {
    eprintln!("search ({mode:?}): {ran} sequences in {:.1} s, {} kinds of fault", took.as_secs_f64(), found.len());
    for ((why, trigger), (seed, steps)) in found {
        eprintln!("  {why} [{trigger}]\n    seed {seed}, shortest ({} steps): {steps:?}", steps.len());
    }
}

const SEQUENCES: u64 = 20_000;
const LENGTH: usize = 40;

#[test]
#[ignore = "P34 round 2: run by hand to show what the search finds with the app as it was at cf37c2e"]
fn the_search_on_the_app_at_cf37c2e() {
    let started = std::time::Instant::now();
    let (ran, found) = search(Mode::P34, SEQUENCES, LENGTH);
    print(Mode::P34, ran, &found, started.elapsed());
    assert_eq!(ran, SEQUENCES);
    assert!(!found.is_empty());
}

#[test]
fn the_search_finds_nothing_with_the_rule() {
    let started = std::time::Instant::now();
    let (ran, found) = search(Mode::Cure, SEQUENCES, LENGTH);
    print(Mode::Cure, ran, &found, started.elapsed());
    assert_eq!(ran, SEQUENCES, "the search ran fewer sequences than asked");
    assert!(found.is_empty(), "the rule is broken: see the shortest sequences above");
}

/// A failing sequence again, from its seed: the step that broke the rule and why.
fn replay(mode: Mode, seed: u64) -> Option<(usize, Step, &'static str)> {
    let (steps, why) = run(mode, seed, LENGTH)?;
    Some((steps.len() - 1, *steps.last().unwrap(), why))
}

#[test]
#[ignore = "run by hand: P34_REPLAY=<mode>:<seed>, e.g. P34:123"]
fn replay_a_seed() {
    let wanted = std::env::var("P34_REPLAY").expect("P34_REPLAY=<P34|Cure>:<seed>");
    let (mode, seed) = wanted.split_once(':').unwrap();
    let mode = if mode == "P34" { Mode::P34 } else { Mode::Cure };
    let seed: u64 = seed.parse().unwrap();
    let mut rng = Rng(seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1);
    let mut world = World::new(mode, seed);
    for n in 0..LENGTH {
        let step = step_at(&mut rng);
        world.apply_step(step);
        world.take_turn();
        let why = world.check(step);
        eprintln!("{n:2} {step:?} now {} turned {} going {} act {:?} truth {:?} report {}", world.now, world.turned, world.going(), world.act(),
            world.truth, world.phone.device.host_rule().map(|rule| serde_json::to_string(&rule.state()).unwrap()).unwrap_or_default());
        if let Some(why) = why {
            eprintln!("broken: {why}");
            break;
        }
    }
    eprintln!("replay: {:?}", replay(mode, seed));
}

// ---- Fixed sequences, through the full `Phone::turn` -----------------------------------------
//
// The re-check's findings, the reviews' cases and the away cases, as steps through the whole
// turn (ingress Ready and Cancel, the choices with their times, `forget_host`), the app as
// round 2 makes it, checked after every step as the search is.

fn clean(steps: &[Step]) -> World {
    let mut world = World::new(Mode::Cure, 7);
    for step in steps {
        world.apply_step(*step);
        world.take_turn();
        assert_eq!(world.check(*step), None, "{step:?} in {steps:?}");
    }
    world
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
        // Review of P34, MUST 1: list A at T1, slow; song B at T1 + 8 s overtakes it and plays.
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
    fn review_5_a_change_of_the_accounts_life_keeps_its_music_and_activation() {
        let world = clean(&[Step::Ready, press(Press::Start), Step::LifeChange, Step::Wait(2_000)]);
        assert!(world.going() && world.act().is_some());
    }

    #[test]
    fn review_6_a_failed_turn_keeps_the_press_time() {
        let world = clean(&[Step::Ready, Step::FailTurn, press(Press::Start), Step::Wait(1_000)]);
        assert_eq!(world.started_at(), world.truth_at());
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
