//! P34: a search over sequences, through the full `Phone::turn`, for the one rule of the phone
//! as host (brief P34, R1-R4). A made-up player and a made-up line; each step is a press, a
//! change of the player's own, a line event or an account or Offline change, and the app then
//! takes a turn as it would. After every step the rule is checked; the shortest failing
//! sequence of each kind is printed.
//!
//! Two models of the app: `Head`, what the app does at `d4e5bae` (the hand-over gated on the
//! line, Offline and a retired account; a press's time only for some kinds), kept to show what
//! the search finds there; and `Rule`, the app P34 makes (the player on every turn, every
//! press's time, the player stopped when the account is retired).

use std::collections::BTreeMap;

use nexus_core::{
    link::{host::Heard, message::Entry},
    nexus::{account::Name, line, proto::Speaks},
};

use super::*;
use crate::client::{test_link_machine, test_push_ingress};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Mode {
    Head,
    Rule,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Press {
    /// A list or album started: new music.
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
    /// A song chosen from a list: new music.
    SongChosen,
    /// A headset's or the car's Play/Pause.
    MediaKey,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Step {
    Ready,
    Lost,
    WordHere,
    WordElsewhere,
    WordNobody,
    OfflineOn,
    OfflineOff,
    CarOn,
    CarOff,
    /// The account retired (Sign out tapped, or another account).
    Retire,
    /// The service empties the player for the account change (seconds after the retire).
    Emptied,
    /// A new account named (signed in), its queue restored, paused.
    Name,
    Press(Press),
    NextByItself,
    Stall,
    Recover,
    CallStart,
    CallEnd,
    SystemPause,
    Wait(u64),
}

const PRESSES: [Press; 10] = [
    Press::Start, Press::QueueRow, Press::PlayPause, Press::Next, Press::Previous, Press::Seek,
    Press::QueueEdit, Press::Pickup, Press::SongChosen, Press::MediaKey,
];

/// The kinds of press the app timed at `d4e5bae` (`PlaybackPress.mayStart`).
fn head_times(press: Press) -> bool {
    matches!(press, Press::Start | Press::PlayPause | Press::Pickup | Press::SongChosen | Press::MediaKey)
}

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
    match rng.below(24) {
        0 | 1 => Step::Ready,
        2 => Step::Lost,
        3 => Step::WordHere,
        4 => Step::WordElsewhere,
        5 => Step::WordNobody,
        6 => Step::OfflineOn,
        7 => Step::OfflineOff,
        8 => Step::CarOn,
        9 => Step::CarOff,
        10 => Step::Retire,
        11 => Step::Emptied,
        12 => Step::Name,
        13..=17 => Step::Press(PRESSES[rng.below(PRESSES.len() as u64) as usize]),
        18 => Step::NextByItself,
        19 => Step::Stall,
        20 => Step::Recover,
        21 => if rng.below(2) == 0 { Step::CallStart } else { Step::CallEnd },
        22 => Step::SystemPause,
        _ => Step::Wait(500 + rng.below(20_000)),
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
        full,
        ..Default::default()
    }
}

/// What the rule says the report must hold, kept beside the run.
struct World {
    mode: Mode,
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
    /// The app's view (the model of `PhoneLink`): presses since the last turn with the player.
    presses: Vec<(Press, u64)>,
    /// `d4e5bae`'s `accountRetired` and baseline.
    retired_gate: bool,
    baseline: bool,
    forget: bool,
    /// The newest press the bridge has been told of (the app's `lastChoice`).
    told: Option<(Press, u64)>,
    newest: Option<(Press, u64)>,
    /// The start the rule says the activation is for: when the person made the player go.
    start: Option<u64>,
    /// Activations seen, with the account they were made under.
    made: BTreeMap<u64, Option<u64>>,
    /// Turns taken since the line's last Ready (the report is read after one).
    since_ready: u32,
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
            machine,
            phone: Phone::new(Some(seed | 1)),
            now: 10_000,
            sim: Sim { queue_number: 1, playing: false, sounding: false, has_song: true, paused_by_call: false },
            account: Some(1),
            accounts: 1,
            line: None,
            lines: 0,
            offline: false,
            leave_owed: false,
            car: None,
            car_changes: 0,
            presses: Vec::new(),
            retired_gate: false,
            baseline: false,
            forget: false,
            told: None,
            newest: None,
            start: None,
            made: BTreeMap::new(),
            since_ready: 0,
            word: 0,
            nonce: 0,
        }
    }

    fn going(&self) -> bool {
        self.sim.playing && self.sim.has_song
    }

    fn press(&mut self, press: Press) {
        // Signed out (Sign out tapped, no account named yet): the app starts nothing (R4).
        if !self.sim.has_song || self.mode == Mode::Rule && self.account.is_none() {
            return;
        }
        let at = self.now;
        let was = self.going();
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
            Press::Next | Press::Previous | Press::Seek | Press::QueueEdit => {}
        }
        self.sim.paused_by_call = false;
        let new_music = matches!(press, Press::Start | Press::Pickup | Press::SongChosen);
        if self.going() && (!was || new_music) {
            self.start = Some(at);
        }
        self.presses.push((press, at));
        self.newest = Some((press, at));
    }

    fn by_itself(&mut self, going: bool) {
        let was = self.going();
        self.sim.playing = going;
        self.sim.sounding = going;
        if self.going() && !was {
            self.start = Some(self.now);
        }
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
                self.retired_gate = false;
                self.since_ready = 0;
            }
            Step::Lost => {
                if let Some(line) = self.line.take() {
                    self.ingress(Ingress::Cancel { line });
                }
            }
            Step::WordHere | Step::WordElsewhere | Step::WordNobody => {
                let Some(line) = self.line else { return };
                let act = self.phone.device.host_rule().and_then(|rule| rule.act());
                let host = match step {
                    Step::WordHere => act.map(|act| (PHONE, act.get())),
                    Step::WordElsewhere => Some((DEN, 77)),
                    _ => None,
                };
                if step == Step::WordHere && host.is_none() {
                    return;
                }
                self.word += 1;
                self.ingress(Ingress::Host(Heard::Word { line, word: line::Word {
                    n: self.word,
                    device: host.map(|(id, _)| DeviceId::new(u64::from(id)).unwrap()),
                    act: host.map(|(_, act)| Act::new(act).unwrap()),
                    away: false, car: false, seen: 0,
                } }));
            }
            Step::OfflineOn => {
                if !self.offline {
                    self.offline = true;
                    self.leave_owed = true;
                    if let Some(line) = self.line.take() {
                        self.ingress(Ingress::Cancel { line });
                    }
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
                self.forget = true;
                if self.mode == Mode::Head {
                    self.retired_gate = true;
                    self.baseline = true;
                } else {
                    // R4: the player stops when the account is retired.
                    self.sim.playing = false;
                    self.sim.sounding = false;
                }
            }
            Step::Emptied => {
                if self.account.is_none() {
                    self.sim = Sim { queue_number: self.sim.queue_number + 1, playing: false, sounding: false, has_song: false, paused_by_call: false };
                }
            }
            Step::Name => {
                if self.account.is_some() {
                    return;
                }
                self.accounts += 1;
                self.account = Some(self.accounts);
                self.sim = Sim { queue_number: self.sim.queue_number + 1, playing: false, sounding: false, has_song: true, paused_by_call: false };
            }
            Step::Press(press) => self.press(press),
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
                // (Signed out, the app starts nothing, a call's end included: R4.)
                if self.sim.paused_by_call && self.sim.has_song && !(self.mode == Mode::Rule && self.account.is_none()) {
                    self.sim.paused_by_call = false;
                    self.by_itself(true);
                }
            }
            Step::SystemPause => {
                if self.going() {
                    self.by_itself(false);
                }
            }
            Step::Wait(ms) => self.now += ms,
        }
        self.now += 200;
    }

    /// The app hands this turn the player (the model of `PhoneLink.playerTurns`).
    fn hands_player(&self) -> bool {
        match self.mode {
            Mode::Head => !self.offline && (self.line.is_some() || !self.retired_gate),
            Mode::Rule => true,
        }
    }

    fn state(&self) -> PlayerState {
        state_of(&self.sim)
    }

    /// One turn of the app's, as it would take it now.
    fn turn(&mut self) {
        let hands = self.hands_player();
        let player = if hands { self.state() } else { PlayerState::default() };
        let event = match self.mode {
            Mode::Head if self.offline => Event::Leave,
            Mode::Rule if std::mem::take(&mut self.leave_owed) => Event::Leave,
            _ => Event::Ingress,
        };
        let mut choices = Vec::new();
        if hands {
            let pressed = match self.mode {
                // The app's `lastChoice`: the newest press, once, if it changed; after a
                // retired account the first capture is the baseline.
                Mode::Head => {
                    let news = self.newest != self.told;
                    self.told = self.newest;
                    if std::mem::take(&mut self.baseline) { None } else if news { self.newest } else { None }
                }
                // P34: the first press since the last turn with the player, with its time.
                Mode::Rule => self.presses.first().copied(),
            };
            self.presses.clear();
            if let Some((press, at)) = pressed {
                let at_ms = match self.mode {
                    Mode::Head => head_times(press).then_some(at),
                    Mode::Rule => Some(at),
                };
                choices.push(Choice { who: Who::Here, what: What::Playing, at_ms });
            }
        }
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
        };
        let stopped = std::cell::Cell::new(false);
        let sim = self.sim.clone();
        let apply = |command: &Command, _: &Ready, _, _, _, _| {
            if *command == Command::Moved {
                stopped.set(true);
                let mut player = state_of(&sim);
                player.playing = false;
                player.sounding_queue = None;
                Some(ApplyResult { changed: 1, player })
            } else {
                None
            }
        };
        self.phone.turn(input, &apply, &|_: Act, _: bool| {});
        if stopped.get() {
            self.sim.playing = false;
            self.sim.sounding = false;
        }
        if self.line.is_some() {
            self.since_ready += 1;
        }
        if let Some(act) = self.phone.device.host_rule().and_then(|rule| rule.act()) {
            self.made.entry(act.get()).or_insert(self.account);
        }
    }

    /// The rule, after a step and its turn: what is wrong, if anything.
    fn check(&self, step: Step) -> Option<&'static str> {
        let rule = self.phone.device.host_rule()?;
        let act = rule.act();
        let report = serde_json::to_value(rule.state()).ok()?;
        // R2: sound (the player going) if and only if an activation; one with nothing to play
        // is ended.
        if self.going() && act.is_none() {
            return Some("R2: the phone plays with no activation");
        }
        if act.is_some() && !self.sim.has_song {
            return Some("R2: an activation with the player emptied");
        }
        // R4: the account's activation ends when it is retired.
        if step == Step::Retire && self.account.is_none() && act.is_some() {
            return Some("R4: an activation outlives its account's retirement");
        }
        // The report, once the line has been Ready and a turn taken on it.
        if let (Some(line), Some(act)) = (self.line, act)
            && self.since_ready >= 1
        {
            if self.made.get(&act.get()).copied().flatten() != Some(line.account_generation) {
                return Some("R4: the report names an activation made under another account");
            }
            let started = report["started_at_ms"].as_u64();
            if self.going() {
                if let (Some(start), Some(started)) = (self.start, started)
                    && (started < start || started > self.now)
                {
                    return Some("R3: the report's start is not the last start");
                }
                if report["sounding"].as_bool() != Some(self.sim.sounding) {
                    return Some("R2: the report's sounding is not the player's");
                }
            } else if report["sounding"].as_bool() == Some(true) {
                return Some("R2: the report says sounding with the player stopped");
            }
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
        world.turn();
        if let Some(why) = world.check(step) {
            return Some((steps, why));
        }
    }
    None
}

/// The search: a fixed number of sequences and a time limit; the shortest failing sequence for
/// each kind of fault.
/// What set a failing sequence apart: the re-check's three findings are a row tapped in the
/// queue, Offline, and an account retired.
fn trigger(steps: &[Step]) -> &'static str {
    if steps.contains(&Step::Retire) {
        "an account retired"
    } else if steps.contains(&Step::OfflineOn) {
        "Offline"
    } else if steps.contains(&Step::Press(Press::QueueRow)) {
        "a row tapped in the queue"
    } else {
        "none of those"
    }
}

type Found = BTreeMap<(&'static str, &'static str), Vec<Step>>;

fn search(mode: Mode, sequences: u64, length: usize, limit: std::time::Duration) -> (u64, Found) {
    let started = std::time::Instant::now();
    let mut shortest = Found::new();
    let mut ran = 0;
    for seed in 1..=sequences {
        if started.elapsed() > limit {
            break;
        }
        ran += 1;
        if let Some((steps, why)) = run(mode, seed, length) {
            let key = (why, trigger(&steps));
            if shortest.get(&key).is_none_or(|known| steps.len() < known.len()) {
                shortest.insert(key, steps);
            }
        }
    }
    (ran, shortest)
}

fn print(mode: Mode, ran: u64, found: &Found) {
    eprintln!("search ({mode:?}): {ran} sequences, {} kinds of fault", found.len());
    for ((why, trigger), steps) in found {
        eprintln!("  {why} [{trigger}]\n    shortest ({} steps): {steps:?}", steps.len());
    }
}

#[test]
#[ignore = "P34: run by hand to show what the search finds with the app as it was at d4e5bae"]
fn the_search_on_the_app_as_it_was() {
    let (ran, found) = search(Mode::Head, 20_000, 40, std::time::Duration::from_secs(60));
    print(Mode::Head, ran, &found);
    assert!(!found.is_empty());
}

#[test]
fn the_search_finds_nothing_with_the_rule() {
    let (ran, found) = search(Mode::Rule, 20_000, 40, std::time::Duration::from_secs(60));
    print(Mode::Rule, ran, &found);
    assert!(found.is_empty(), "the rule is broken: see the shortest sequences above");
}

// ---- Fixed sequences, through the full `Phone::turn` -----------------------------------------
//
// Review of P28 round 2, item 5: the round-2 tests drove `host_turn` alone, with the line closed
// and opened by hand, and would pass without the cure. These replay sequences through the whole
// turn (ingress Ready and Cancel, the choices with their times, `forget_host`), the app modelled
// as P34 has it (`Mode::Rule`), checked after every step as the search is; the re-check's three
// findings and LATER 7 also fail with the app as it was (`Mode::Head`).

/// A sequence, step by step: the first step that breaks the rule, if any, and the world after.
fn replay(mode: Mode, steps: &[Step]) -> (World, Option<(usize, &'static str)>) {
    let mut world = World::new(mode, 7);
    for (n, step) in steps.iter().enumerate() {
        world.apply_step(*step);
        world.turn();
        if let Some(why) = world.check(*step) {
            return (world, Some((n, why)));
        }
    }
    (world, None)
}

fn clean(steps: &[Step]) -> World {
    let (world, broken) = replay(Mode::Rule, steps);
    assert_eq!(broken, None, "{steps:?}");
    world
}

impl World {
    fn act(&self) -> Option<u64> {
        self.phone.device.host_rule().and_then(|rule| rule.act()).map(|act| act.get())
    }

    fn report(&self) -> serde_json::Value {
        serde_json::to_value(self.phone.device.host_rule().unwrap().state()).unwrap()
    }

    /// The report's start, which must be the last start the person made (or the player began).
    fn started(&self) -> Option<u64> {
        self.report()["started_at_ms"].as_u64()
    }

    /// A start with no press is timed from the turn that first saw it going (R3), the turn
    /// after the step that began it.
    fn began_unpressed(&self) {
        let (started, start) = (self.started().unwrap(), self.start.unwrap());
        assert!((start..=start + 200).contains(&started), "{started} for a start at {start}");
    }
}

mod fixed {
    use super::*;

    #[test]
    fn finding_1_a_row_tapped_in_the_queue_is_a_new_start_from_its_tap() {
        // (Found by the search on d4e5bae, `[PlayPause, Ready, MediaKey, QueueRow]`: the bridge
        // there timed a start from the newest press. Cured in the bridge, so `Mode::Head`, which
        // models only the app as it was, no longer shows it.)
        let mut world = clean(&[Step::Ready, Step::Press(Press::Start), Step::Wait(4_000), Step::Press(Press::PlayPause)]);
        let first = world.act();
        for step in [Step::Wait(4_000), Step::Press(Press::QueueRow)] {
            world.apply_step(step);
            world.turn();
            assert_eq!(world.check(step), None);
        }
        assert_ne!(world.act(), first);
        assert_eq!(world.started(), world.start);
    }

    #[test]
    fn finding_2_a_start_in_offline_is_an_activation_with_its_time_and_offline_off_changes_nothing() {
        let (_, broken) = replay(Mode::Head, &[Step::OfflineOn, Step::Press(Press::MediaKey)]);
        assert!(broken.is_some());
        let world = clean(&[
            Step::Ready, Step::Press(Press::Start), Step::Press(Press::PlayPause), Step::OfflineOn, Step::Wait(4_000), Step::Press(Press::MediaKey),
            Step::Wait(4_000), Step::OfflineOff, Step::Ready, Step::Wait(1_000),
        ]);
        assert!(world.going());
        assert_eq!(world.started(), world.start);
    }

    #[test]
    fn finding_3_a_start_before_the_next_accounts_ready_is_its_own_with_its_time() {
        let (_, broken) = replay(Mode::Head, &[Step::Press(Press::Start), Step::Retire]);
        assert!(broken.is_some());
        for left in [true, false] {
            let mut steps = vec![Step::Ready];
            if left {
                steps.push(Step::Press(Press::Start));
            }
            steps.extend([Step::Retire, Step::Name, Step::Wait(4_000), Step::Press(Press::PlayPause), Step::Wait(4_000), Step::Ready, Step::Wait(1_000)]);
            let world = clean(&steps);
            assert!(world.going() && world.act().is_some(), "{steps:?}");
            assert_eq!(world.made[&world.act().unwrap()], Some(2));
            assert_eq!(world.started(), world.start);
        }
    }

    #[test]
    fn later_7_a_start_with_no_press_is_not_the_old_paused_activation_resumed() {
        // A Play during a call, carried out when the call ends (no press then): the start is when
        // the music began again, not the old activation's.
        let steps = [
            Step::WordElsewhere, Step::Press(Press::QueueEdit), Step::Press(Press::MediaKey), Step::Press(Press::Next), Step::CallStart, Step::Ready,
            Step::CallEnd,
        ];
        // (Found by the search on d4e5bae, these steps; cured in the bridge, as finding 1.)
        let world = clean(&steps);
        world.began_unpressed();
    }

    #[test]
    fn away_a_pause_and_a_play_again_is_a_new_start_from_its_press() {
        let mut world = clean(&[Step::Ready, Step::Press(Press::Start), Step::Lost, Step::Wait(3_000), Step::Press(Press::PlayPause)]);
        let first = world.act();
        for step in [Step::Wait(3_000), Step::Press(Press::PlayPause), Step::Wait(3_000), Step::Ready, Step::Wait(1_000)] {
            world.apply_step(step);
            world.turn();
            assert_eq!(world.check(step), None);
        }
        assert_ne!(world.act(), first);
        assert_eq!(world.started(), world.start);
        assert_eq!(world.report()["sounding"], true);
    }

    #[test]
    fn away_a_play_then_next_is_timed_from_the_play() {
        let world = clean(&[Step::Ready, Step::Lost, Step::Wait(1_000), Step::Press(Press::MediaKey), Step::Wait(3_000), Step::Press(Press::Next), Step::Wait(3_000), Step::Ready]);
        assert_eq!(world.started(), world.start);
    }

    #[test]
    fn away_a_start_with_no_press_is_timed_from_when_it_began() {
        let world = clean(&[
            Step::Ready, Step::Press(Press::Start), Step::CallStart, Step::Lost, Step::Wait(20_000), Step::CallEnd, Step::Wait(30_000), Step::Ready, Step::Wait(1_000),
        ]);
        assert!(world.going());
        world.began_unpressed();
    }

    #[test]
    fn away_a_pause_before_the_return_claims_no_sound() {
        let world = clean(&[Step::Ready, Step::Lost, Step::Press(Press::MediaKey), Step::Wait(1_000), Step::Press(Press::MediaKey), Step::Ready, Step::Wait(1_000)]);
        assert_eq!(world.report()["sounding"], false);
    }

    #[test]
    fn away_two_starts_the_later_is_claimed_once() {
        let mut world = clean(&[
            Step::Ready, Step::Lost, Step::Press(Press::MediaKey), Step::Wait(1_000), Step::Press(Press::MediaKey), Step::Wait(3_000), Step::Press(Press::MediaKey),
        ]);
        let act = world.act();
        for step in [Step::Ready, Step::Wait(500), Step::Wait(500)] {
            world.apply_step(step);
            world.turn();
            assert_eq!(world.check(step), None);
        }
        assert_eq!(world.act(), act);
        assert_eq!(world.started(), world.start);
    }
}
