use super::*;
use crate::client::{test_close_machine, test_dispatch, test_link_machine, test_push_ingress};
use nexus_core::{
    link::{
        command::Adopt,
        message::{Against, At, Entry, LiveAnswer, Why},
        moving::{MOVE_MS, START_MS},
    },
    nexus::{
        account::{Name, RequestId},
        line::{self, FromPeer, Payload, ToPeer},
        proto::Speaks,
    },
};

/// A state as a peer sends it. Core keeps one member to itself (the C48 facts), so a test
/// starts from a read blank state and sets the members it speaks of.
macro_rules! live_state {
    ($($field:ident: $value:expr),* $(,)?) => {{
        let mut state = blank_live_state();
        $(state.$field = $value;)*
        state
    }};
}

fn blank_live_state() -> LiveState {
    let blank = br#"{"speaks":2,"at":[0,0],"queue_number":0,"can_set_volume":false,"busy":false,"playing":false,"title":"","artist":"","steering":""}"#;
    LiveState::read(&Payload::read(blank).unwrap()).unwrap()
}

const LINE: LineId = LineId { account_generation: 1, line_generation: 1 };
const SONG: &str = "north";
const LOADED: u64 = 7;

struct Rig {
    machine: u64,
    phone: Phone,
    den: line::Place,
    nonce: u16,
    /// P71: what the app says of its screen and service, and the line client's status.
    follow: Option<FollowSeen>,
    line_status: Option<String>,
}

impl Rig {
    fn new(one_host: Option<u64>) -> Self {
        let place = |id, name, kind| line::Place {
            place: PlaceId::from_bytes([id; 16]),
            device: DeviceId::new(u64::from(id)).unwrap(),
            name: Name::new(name).unwrap(),
            kind,
            speaks: Speaks::new(1, 1).unwrap(),
        };
        let own = place(1, "Phone", DeviceKind::Phone);
        let den = place(2, "Den", DeviceKind::Pc);
        let machine = test_link_machine(one_host);
        test_push_ingress(machine, Ingress::Ready { line: LINE, ready: line::Ready {
            place: own.place,
            places: PlaceList::new(vec![own, den.clone()]).unwrap(),
            revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
        } });
        Self { machine, phone: Phone::new(one_host), den, nonce: 100, follow: None, line_status: None }
    }

    fn dispatch(&self, kind: PeerKind, nonce: Nonce, number: Option<RequestId>, payload: Payload) {
        let peer = LivePeer { line: LINE, place: self.den.place, device: self.den.device };
        test_dispatch(self.machine, peer, &FromPeer {
            from: peer.place, device: peer.device, kind, nonce, number, payload,
        });
    }

    fn ask(&self, id: u8, ask: LiveAsk) -> Nonce {
        let nonce = Nonce::from_bytes([id; 16]);
        let payload = ask.payload_speaking(self.phone.device.mode().speaks()).unwrap();
        self.dispatch(PeerKind::Ask, nonce, RequestId::new(id.into()), payload);
        nonce
    }

    fn turn(&mut self, at: u64, event: Event, player: PlayerState,
        apply: &dyn Fn(&Command) -> ApplyResult, read: &dyn Fn() -> Option<PlayerState>,
    ) -> Output {
        self.turn_with_reply(at, event, player, &|command, _, _| apply(command), read)
    }

    fn turn_with_reply(&mut self, at: u64, event: Event, player: PlayerState,
        apply: &dyn Fn(&Command, Who, Option<LivePeer>) -> ApplyResult, read: &dyn Fn() -> Option<PlayerState>,
    ) -> Output {
        // (Past 255, for the long timelines of P79: two bytes, so no nonce comes round again.)
        let nonces = (self.nonce..self.nonce + 4).map(|n| if n < 256 { format!("{n:02x}").repeat(16) } else { format!("{n:04x}").repeat(8) }).collect();
        self.nonce += 4;
        let out = self.phone.turn_with_reply_read(Input {
            machine: self.machine, now_ms: at, event, player, nonces,
            choices: vec![], car: None, line_status: self.line_status.clone(), forget_host: false, events: vec![], follow: self.follow,
        }, &|command, _, who, _, _, _, reply_peer| Some(apply(command, who, reply_peer)), &|_, _| {}, read, &|_| {});
        assert!(!out.ingress_fault);
        assert!(out.contract_broken.is_empty());
        out
    }

    fn brief(&mut self, at: u64) -> LiveState {
        let nonce = self.ask(1, LiveAsk::Look(Want::Brief));
        let out = self.turn(at, Event::Ingress, stopped(), &no_command, &|| Some(stopped()));
        LiveState::read(&answer(&out, nonce).unwrap()).unwrap()
    }
}

impl Drop for Rig {
    fn drop(&mut self) {
        test_close_machine(self.machine);
    }
}

fn no_command(command: &Command) -> ApplyResult {
    panic!("unexpected player command: {command:?}");
}

fn sends(out: &Output) -> impl Iterator<Item = ToPeer> + '_ {
    out.effects.iter().filter_map(|effect| effect["send"]["frame"].as_str()).map(|frame| {
        let ClientFrame::Peer(peer) = ClientFrame::read(frame.as_bytes()).unwrap() else {
            panic!("expected a peer frame");
        };
        peer
    })
}

fn answer(out: &Output, nonce: Nonce) -> Option<Payload> {
    sends(out).find(|peer| peer.kind == PeerKind::Answer && peer.nonce == nonce).map(|peer| peer.payload)
}

fn state(queue: u64, position: f64, playing: bool, sounding: bool, steer_playing: bool) -> PlayerState {
    PlayerState {
        queue_number: queue, playing, sounding_queue: sounding.then_some(queue),
        steer_playing: Some(steer_playing), accepts_control: true,
        full: Full {
            position,
            now: Some(Entry { id: SONG.into(), title: "North Arcade".into(), duration: 230, ..Default::default() }),
            ..Default::default()
        },
        ..Default::default()
    }
}

fn stopped() -> PlayerState { state(5, 0.0, false, false, false) }
fn starting() -> PlayerState { state(LOADED, 0.0, true, false, true) }
// Supply the opposite projection to catch anyone accidentally using it to judge a handover.
fn sounded() -> PlayerState { state(LOADED, 0.05, true, true, false) }

fn load(command: &Command) -> ApplyResult {
    assert!(matches!(command, Command::Adopt(_)), "{command:?}");
    ApplyResult { changed: 1, player: starting() }
}

#[test]
fn steer_changed_pause_and_play_retry_once_but_next_only_refreshes() {
    for (press, command, playing) in [
        (Press::Play(false), Command::Pause, true),
        (Press::Play(true), Command::Play, false),
        (Press::Next, Command::Next, true),
    ] {
        let mut rig = Rig::new(None);
        let player = stopped;
        rig.ask(1, LiveAsk::Look(Want::Brief));
        let out = rig.turn(1_000, Event::Tick, player(), &no_command, &|| None);
        let brief = sends(&out).find(|frame| frame.kind == PeerKind::Ask).unwrap();
        let mut den = live_state! {
            speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 1, minute: 1 }, queue_number: 9 },
            busy: false, playing: playing, title: "North Arcade".into(), artist: "Fable".into(),
            steering: String::new(), can_set_volume: true, full: None, queue: None,
            can_start: None, intends: None, applied: None,
        };
        rig.dispatch(PeerKind::Answer, brief.nonce, brief.number, den.payload().unwrap());
        let out = rig.turn(1_025, Event::Ingress, player(), &no_command, &|| None);
        let row = out.snapshot["rows"][0]["handle"].as_u64().unwrap();
        let out = rig.turn(1_050, Event::Choose { row }, player(), &no_command, &|| None);
        let full = sends(&out).find(|frame| frame.kind == PeerKind::Ask).unwrap();
        den.full = Some(state(9, 1.0, playing, playing, playing).full);
        rig.dispatch(PeerKind::Answer, full.nonce, full.number, den.payload().unwrap());
        let out = rig.turn(1_075, Event::Ingress, player(), &no_command, &|| None);
        let view = out.snapshot["remote"]["handle"].as_u64();
        assert!(view.is_some());
        let out = rig.turn(1_100, Event::Press {
            view, origin: PhoneOrigin::App, input: PhoneInput::Control(press),
        }, player(), &no_command, &|| None);
        let sent = sends(&out).find(|frame| matches!(LiveAsk::read(&frame.payload),
            Some((LiveAsk::Do { command: ref given, .. }, _)) if given == &command)).unwrap();

        let refusal = LiveAnswer::Refused(Why::Changed).payload().unwrap();
        rig.dispatch(PeerKind::Answer, sent.nonce, sent.number, refusal.clone());
        let refused = rig.turn(1_125, Event::Ingress, player(), &no_command, &|| None);
        let look = sends(&refused).find(|frame| matches!(LiveAsk::read(&frame.payload),
            Some((LiveAsk::Look(Want::Full), _)))).expect("a changed refusal requests a fresh Full");

        den.against.at.generation += 1;
        rig.dispatch(PeerKind::Answer, look.nonce, look.number, den.payload().unwrap());
        let updated = rig.turn(1_150, Event::Ingress, player(), &no_command, &|| None);
        let mut commands = sends(&updated).filter_map(|frame| match LiveAsk::read(&frame.payload) {
            Some((LiveAsk::Do { command, against }, _)) => Some((frame, command, against)),
            _ => None,
        });
        if command == Command::Next {
            assert!(commands.next().is_none(), "Next must never resend");
        } else {
            let (retry, retried, against) = commands.next().expect("one transport resend after Full");
            assert_eq!((retried, against), (command, den.against));
            assert_ne!(sent.nonce, retry.nonce);
            assert!(commands.next().is_none());

            rig.dispatch(PeerKind::Answer, retry.nonce, retry.number, refusal);
            let again = rig.turn(1_175, Event::Ingress, player(), &no_command, &|| None);
            assert!(!sends(&again).any(|frame| matches!(LiveAsk::read(&frame.payload),
                Some((LiveAsk::Do { .. }, _)))));
            let scoped = again.effects.iter().find_map(|effect| effect.get("scoped_refusal"))
                .expect("the second refusal has an account-scoped notice");
            assert_eq!(scoped["generation"], LINE.account_generation);
            assert!(scoped["say"].as_str().is_some_and(|said| said.contains("Nothing was done")));
            assert_eq!(scoped["refusal"], r#"refused: "Den"; decided by the other device; cause changed"#);
        }
    }
}

#[test]
fn losing_the_selected_row_ends_an_admitted_legacy_volume_key() {
    let mut rig = Rig::new(None);
    let peer = LivePeer { line: LINE, place: rig.den.place, device: rig.den.device };
    let row = rig.phone.rows.remember(peer);
    // The UI captured Den's row before the leave arrived at the bridge.
    rig.turn(1_000, Event::Leave, PlayerState::default(), &no_command, &|| None);
    let key = Nonce::from_bytes([9; 16]).to_hex();
    let out = rig.turn(1_050, Event::VolumeKey {
        row, to: 0.7333333, key: key.clone(), depends_on: None,
    }, PlayerState::default(), &no_command, &|| None);
    assert_eq!(out.effects.iter().filter_map(|effect| effect["volume_key_discarded"].as_str()).collect::<Vec<_>>(), vec![key.as_str()]);
    assert!(!sends(&out).any(|frame| matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Do { .. }, _)))));
}

#[test]
fn peer_pause_and_incoming_handoff_owe_replies_but_a_local_selection_pause_does_not() {
    let playing = || state(5, 0.0, true, true, true);
    for command in [Command::Pause, Command::Moved] {
        let mut rig = Rig::new(None);
        let against = rig.brief(1_000).against;
        let nonce = rig.ask(2, LiveAsk::Do { command: command.clone(), against });
        let out = rig.turn(1_050, Event::Ingress, playing(), &no_command, &|| None);
        let work = out.effects.iter().find_map(|effect| effect["work"]["handle"].as_u64()).unwrap();
        let sender = LivePeer { line: LINE, place: rig.den.place, device: rig.den.device };
        let stopped_with_reply = |given: &Command, who, reply_peer| {
            assert_eq!(given, &command);
            assert_eq!(who, command.chosen_by());
            assert_eq!(reply_peer, Some(sender));
            ApplyResult { changed: 1, player: stopped() }
        };
        let finish = Event::FinishWork { work, found: vec![] };
        let out = if command == Command::Moved {
            let out = rig.turn(1_100, finish, playing(), &no_command, &|| None);
            let writing = out.effects.iter().find_map(|effect| effect.get("write_mark")).unwrap();
            assert_eq!(writing["reply_peer"], json!(sender));
            let mark = writing["handle"].as_u64().unwrap();
            rig.turn_with_reply(1_150, Event::MarkFinished { mark, written: true }, playing(), &stopped_with_reply, &|| None)
        } else {
            rig.turn_with_reply(1_100, finish, playing(), &stopped_with_reply, &|| None)
        };
        assert_eq!(LiveAnswer::read(&answer(&out, nonce).unwrap()), Some(LiveAnswer::Changed));
    }

    let mut rig = Rig::new(None);
    rig.brief(1_000);
    let target = LivePeer { line: LINE, place: rig.den.place, device: rig.den.device };
    let row = rig.phone.rows.remember(target);
    let applied = Cell::new(false);
    rig.turn_with_reply(1_050, Event::Choose { row }, playing(), &|command, who, reply_peer| {
        assert_eq!(*command, Command::Pause);
        assert_eq!(who, Who::Nobody);
        assert_eq!(reply_peer, None);
        applied.set(true);
        ApplyResult { changed: 1, player: stopped() }
    }, &|| None);
    assert!(applied.get());
}

#[test]
fn one_host_reports_and_news_ignore_stray_steer_intent() {
    let mut rig = Rig::new(Some(0x5eed));
    let out = rig.turn(900, Event::Tick, sounded(), &no_command, &|| None);
    let report = out.effects.iter().find_map(|effect| effect.get("host_report")).unwrap();
    assert_eq!(report["sounding"], true);
    let act = &report["act"];
    let nonce = rig.ask(1, LiveAsk::Look(Want::Brief));
    let out = rig.turn(1_000, Event::Ingress, starting(), &no_command, &|| panic!("one-host late read"));
    let state = LiveState::read(&answer(&out, nonce).unwrap()).unwrap();
    assert_eq!(state.intends, Some(true));
    assert!(!state.playing);
    let report = out.effects.iter().find_map(|effect| effect.get("host_report")).unwrap();
    assert_eq!(&report["act"], act);
    assert_eq!(report["sounding"], false);

    // The first turn may send a discovery look. On the next turn news has the floor.
    let out = rig.turn(1_050, Event::Tick, starting(), &no_command, &|| None);
    assert!(!sends(&out).any(|peer| peer.kind == PeerKind::State));
    let mut player = Player::new(starting(), &|_, _, _, _, _| unreachable!());
    let turn = LiveTurn { now_ms: 1_050, authorized: &|_, _| true, player: &mut player };
    assert_eq!(rig.phone.news_stamp(&turn, None), None);
}

#[test]
fn steer_look_uses_a_fresh_capture_and_skips_an_unavailable_reading() {
    let mut rig = Rig::new(None);
    let nonce = rig.ask(1, LiveAsk::Look(Want::Full));
    let out = rig.turn(1_050, Event::Ingress, stopped(), &no_command, &|| {
        Some(state(LOADED, 0.05, true, true, true))
    });
    let reply = LiveState::read(&answer(&out, nonce).unwrap()).unwrap();
    assert!(reply.playing);
    assert_eq!(reply.against.queue_number, LOADED);
    assert_eq!(reply.full.unwrap().position, 0.05);

    let nonce = rig.ask(2, LiveAsk::Look(Want::Full));
    let read = Cell::new(false);
    let out = rig.turn(1_100, Event::Ingress, starting(), &no_command, &|| {
        read.set(true);
        None
    });
    assert!(read.get());
    assert!(answer(&out, nonce).is_none());
}

#[test]
fn steer_adopt_waits_for_real_sound_before_answering_changed() {
    for real_sound in [false, true] {
        let mut rig = Rig::new(None);
        let against = rig.brief(1_000).against;
        let command = Command::Adopt(Adopt {
            songs: vec![SONG.into()], index: 0, queued: 0, position: 0.0, context: String::new(), list: None,
        });
        let nonce = rig.ask(2, LiveAsk::Do { command, against });
        let out = rig.turn(1_050, Event::Ingress, stopped(), &no_command, &|| None);
        let work = out.effects.iter().find_map(|effect| effect["work"]["handle"].as_u64()).unwrap();
        let loaded_at = 1_100;
        let out = rig.turn(loaded_at, Event::FinishWork { work, found: vec![SONG.into()] }, stopped(), &load, &|| None);
        assert!(answer(&out, nonce).is_none());
        let out = rig.turn(loaded_at + 50, Event::Tick, starting(), &no_command, &|| None);
        assert!(answer(&out, nonce).is_none());

        if real_sound {
            let out = rig.turn(loaded_at + 100, Event::Tick, sounded(), &no_command, &|| None);
            assert_eq!(LiveAnswer::read(&answer(&out, nonce).unwrap()), Some(LiveAnswer::Changed));
        } else {
            let pauses = Cell::new(0);
            let out = rig.turn_with_reply(loaded_at + START_MS, Event::Tick, starting(), &|command, who, peer| {
                assert_eq!(*command, Command::Pause);
                assert_eq!(who, Who::Nobody);
                assert_eq!(peer, None);
                pauses.set(pauses.get() + 1);
                ApplyResult { changed: 1, player: state(LOADED, 0.0, false, false, false) }
            }, &|| None);
            assert_eq!(pauses.get(), 1);
            assert_eq!(LiveAnswer::read(&answer(&out, nonce).unwrap()), Some(LiveAnswer::Refused(Why::Cannot)));
        }
    }
}

#[test]
fn steer_pull_waits_for_real_sound_before_sending_moved() {
    let moved = |out: &Output| sends(out).any(|peer| {
        peer.kind == PeerKind::Ask &&
            matches!(LiveAsk::read(&peer.payload), Some((LiveAsk::Do { command: Command::Moved, .. }, _)))
    });
    for (real_sound, starts_at_apply) in [(false, false), (false, true), (true, false)] {
        let mut rig = Rig::new(None);
        rig.brief(1_000);
        let pressed_at = 1_050;
        let out = rig.turn(pressed_at, Event::ContinueHere { press: 1, device: rig.den.device.get() },
            stopped(), &no_command, &|| None);
        let ask = sends(&out).find(|peer| {
            matches!(LiveAsk::read(&peer.payload), Some((LiveAsk::Look(Want::Queue), _)))
        }).unwrap();
        let queue = live_state! {
            speaks: SPEAKS, against: Against { at: At { generation: 1, minute: 0 }, queue_number: 23 },
            busy: false, playing: true, title: "North Arcade".into(), artist: String::new(),
            steering: String::new(), can_set_volume: false, full: None,
            queue: Some(Handed::fitted(&[SONG.into()], 0, 0.0, "")),
            can_start: None, intends: None, applied: None,
        };
        rig.dispatch(PeerKind::Answer, ask.nonce, ask.number, queue.payload().unwrap());
        let out = rig.turn(1_100, Event::Ingress, stopped(), &no_command, &|| None);
        let work = out.effects.iter().find_map(|effect| effect["load_pull"]["handle"].as_u64()).unwrap();
        let out = rig.turn(1_150, Event::FinishPull { work, found: vec![SONG.into()] }, stopped(), &load, &|| None);
        assert!(!moved(&out));
        let out = rig.turn(1_200, Event::Tick, starting(), &no_command, &|| None);
        assert!(!moved(&out));

        if real_sound {
            let out = rig.turn(1_250, Event::Tick, sounded(), &no_command, &|| None);
            assert!(moved(&out));
        } else {
            let pauses = Cell::new(0);
            let out = rig.turn_with_reply(pressed_at + MOVE_MS + 1, Event::Tick, starting(), &|command, who, peer| {
                assert_eq!(*command, Command::Pause);
                assert_eq!(who, Who::Nobody);
                assert_eq!(peer, None);
                pauses.set(pauses.get() + 1);
                if starts_at_apply {
                    // First sound after this poll makes the Android apply refuse the Pause.
                    ApplyResult { changed: 0, player: starting() }
                } else {
                    ApplyResult { changed: 1, player: state(LOADED, 0.0, false, false, false) }
                }
            }, &|| None);
            assert_eq!(pauses.get(), 1);
            assert!(!moved(&out));
            assert!(out.effects.iter().any(|effect| effect["refusal"].as_str()
                .is_some_and(|text| text.ends_with("cause did-not-start"))));
        }
    }
}

#[test]
fn refused_step_gets_due_read_and_the_batch_ends_each_waiting_key() {
    let mut rig = Rig::new(None);
    let at = |queue_number, generation| Against { at: At { generation, minute: 1 }, queue_number };
    let mut den = live_state! {
        speaks: rig.phone.device.speaks_now(), against: at(9, 1), busy: false, playing: true,
        title: "North Arcade".into(), artist: "Fable".into(), steering: String::new(), can_set_volume: true,
        full: None, queue: None, can_start: None, intends: None, applied: None,
    };
    let wire = |state: &LiveState, applied: Value, changed: bool| {
        let mut value: Value = serde_json::from_slice(state.payload().unwrap().bytes()).unwrap();
        value["applied"] = applied;
        if changed { value = json!({"changed": true, "state": value}); }
        Payload::read(&serde_json::to_vec(&value).unwrap()).unwrap()
    };
    let event = |row, key: Nonce| Event::HardwareVolume { row, direction: -1, intervals: 15, repeat: false, key: key.to_hex() };
    let first = Nonce::from_bytes([9; 16]);
    let waiting = [10, 11, 12].map(|n| Nonce::from_bytes([n; 16]));

    rig.ask(1, LiveAsk::Look(Want::Brief));
    let opened = rig.turn(1_000, Event::Tick, stopped(), &no_command, &|| None);
    let brief = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Brief), _)))).unwrap();
    rig.dispatch(PeerKind::Answer, brief.nonce, brief.number, den.payload().unwrap());
    let discovered = rig.turn(1_025, Event::Ingress, stopped(), &no_command, &|| None);
    let row = discovered.snapshot["rows"][0]["handle"].as_u64().unwrap();
    let choose = rig.turn(1_050, Event::Choose { row }, stopped(), &no_command, &|| None);
    let full = sends(&choose).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
    den.full = Some(Full { volume: 0.8, ..state(9, 1.0, true, true, true).full });
    rig.dispatch(PeerKind::Answer, full.nonce, full.number, wire(&den, json!({"mask": 17, "sample": 1}), false));
    rig.turn(1_075, Event::Ingress, stopped(), &no_command, &|| None);

    let first_turn = rig.turn(1_100, event(row, first), stopped(), &no_command, &|| None);
    let sent = sends(&first_turn).find(|f| f.nonce == first).unwrap();
    for (i, key) in waiting.iter().enumerate() {
        let queued = rig.turn(1_120 + i as u64 * 10, event(row, *key), stopped(), &no_command, &|| None);
        assert!(sends(&queued).all(|f| f.nonce != *key));
    }
    rig.dispatch(PeerKind::Answer, sent.nonce, sent.number, LiveAnswer::Refused(Why::Cannot).payload().unwrap());
    let refused = rig.turn(1_155, Event::Ingress, stopped(), &no_command, &|| None);
    assert!(refused.effects.iter().any(|e| e["volume_step_ended"]["key"] == first.to_hex()
        && e["volume_step_ended"]["result"] == "reported"));
    let is_full = |f: &ToPeer| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)));
    let read = sends(&refused).find(&is_full).map(|f| (1_155, f)).unwrap_or_else(|| {
        let deadline = refused.next_ms.unwrap().max(2_075);
        let due = rig.turn(deadline, Event::Tick, stopped(), &no_command, &|| None);
        let read = sends(&due).find(&is_full).expect("deadline turn requests the recovery Full");
        (deadline, read)
    });
    den.against = at(9, 2);
    rig.dispatch(PeerKind::Answer, read.1.nonce, read.1.number, wire(&den, json!({"sample": 2, "volume": 0.8}), false));
    let ready = rig.turn(read.0 + 10, Event::Ingress, stopped(), &no_command, &|| None);
    let batch = sends(&ready).find(|f| f.nonce == waiting[0]).expect("one recovered batch for the waiting keys");
    assert!(matches!(LiveAsk::read(&batch.payload), Some((LiveAsk::Do { command: Command::VolumeStep { count: -3 }, .. }, _))));
    assert!(sends(&ready).all(|f| !waiting[1..].contains(&f.nonce)));
    den.full = None;
    den.against = at(9, 3);
    rig.dispatch(PeerKind::Answer, batch.nonce, batch.number, wire(&den, json!({"sample": 3, "volume": 0.65}), true));
    let done = rig.turn(read.0 + 20, Event::Ingress, stopped(), &no_command, &|| None);
    let outcomes: Vec<_> = done.effects.iter().filter_map(|e| e.get("volume_step_ended")).collect();
    assert_eq!(outcomes.len(), waiting.len());
    for key in waiting {
        assert!(outcomes.iter().any(|e| e["key"] == key.to_hex() && e["result"] == "applied"));
    }
    assert_eq!(done.snapshot["steering_volume"]["level"], 0.65);
    assert!(sends(&done).all(|f| !is_full(&f)));
}

#[test]
fn a_judged_peer_pause_names_its_line_at_the_player() {
    use nexus_core::link::host::Heard;

    let mut rig = Rig::new(Some(7));
    let playing = || state(5, 0.0, true, true, true);
    rig.turn(950, Event::Tick, stopped(), &no_command, &|| None);
    let act = rig.phone.device.activated(false, false, 975).unwrap();
    rig.phone.device.host_sounding(true);
    test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
        line: LINE,
        word: line::Word {
            n: 1, device: DeviceId::new(1), act: Some(act), away: false, car: false, seen: 0,
        },
    }));

    let look = rig.ask(1, LiveAsk::Look(Want::Brief));
    let looked = rig.turn(1_000, Event::Ingress, playing(), &no_command, &|| None);
    let against = LiveState::read(&answer(&looked, look).unwrap()).unwrap().against;
    let nonce = rig.ask(2, LiveAsk::Do { command: Command::Pause, against });
    let admitted = rig.turn(1_050, Event::Ingress, playing(), &no_command, &|| None);
    let work = admitted.effects.iter().find_map(|effect| effect["work"]["handle"].as_u64()).unwrap();
    let sender = LivePeer { line: LINE, place: rig.den.place, device: rig.den.device };
    let pause = |command: &Command, who, peer| {
        assert_eq!(*command, Command::Pause);
        assert_eq!(who, Who::Elsewhere);
        assert_eq!(peer, Some(sender), "the paused foreground service belongs to this line");
        ApplyResult { changed: 1, player: stopped() }
    };
    let paused = rig.turn_with_reply(1_100, Event::FinishWork { work, found: vec![] }, playing(), &pause, &|| None);
    let reply = answer(&paused, nonce).unwrap();
    assert_eq!(LiveAnswer::read(&reply), Some(LiveAnswer::Done));
}

#[test]
fn an_app_transport_press_advances_the_held_deadline_before_routing() {
    use nexus_core::link::host::Heard;

    let mut rig = Rig::new(Some(7));
    rig.turn(100, Event::Ingress, stopped(), &no_command, &|| None);
    test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
        line: LINE,
        word: line::Word {
            n: 1, device: Some(rig.den.device), act: Act::new(77), away: false, car: false, seen: 0,
        },
    }));
    let there = rig.turn(200, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(there.snapshot["host"]["shown"]["there"]["device"], rig.den.device.get());
    assert!(crate::client::link_socket_lost(rig.machine, LINE, 300));
    test_push_ingress(rig.machine, Ingress::Cancel { line: LINE });
    let held = rig.turn(800, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(held.snapshot["host"]["shown"]["held"]["device"], rig.den.device.get());

    let device = rig.den.device.get();
    let queued = rig.turn(10_298, Event::HostControl { list: None, summary: None,
        view: None, device: Some(device),
        action: ScreenAction::QueueSongs { songs: vec!["east".into(), "west".into()], next: false },
    }, stopped(), &no_command, &|| None);
    assert!(queued.effects.iter().any(|effect| effect["app_transport"] == "held"));
    let lookup = serde_json::from_value(json!({"host_control": {"device": device, "action": {"check_queue": {"here": false}}}})).unwrap();
    let held_lookup = rig.turn(10_298, lookup, stopped(), &no_command, &|| None);
    assert!(held_lookup.effects.iter().any(|effect| effect["app_transport"] == "held"));
    let local_lookup = rig.turn(10_298, Event::HostControl { list: None, summary: None,
        device: None, view: None, action: ScreenAction::CheckQueue { here: true },
    }, stopped(), &no_command, &|| None);
    assert!(local_lookup.effects.iter().any(|effect| effect["app_transport"] == "held"));
    assert!(sends(&queued).all(|frame| !matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Do { .. }, _)))));
    let press = || Event::HostControl { list: None, summary: None, view: None, device: Some(device), action: ScreenAction::Transport(Press::Toggle) };
    let before_expiry = rig.turn(10_299, press(), stopped(), &no_command, &|| None);
    let at_expiry = rig.turn(10_300, press(), stopped(), &no_command, &|| None);
    assert!(at_expiry.effects.iter().any(|e| e["say"] == words::STEERING_VIEW_CHANGED),
        "the old host's press is refused at the original deadline");
    assert!(before_expiry.effects.iter().any(|e| e["app_transport"] == "held"));
    assert!(!sends(&at_expiry).any(|frame| matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Do { .. }, _)))));
    let local_after_expiry = rig.turn(10_300, Event::HostControl { list: None, summary: None,
        device: None, view: None, action: ScreenAction::CheckQueue { here: true },
    }, stopped(), &no_command, &|| None);
    assert!(local_after_expiry.effects.iter().any(|effect| effect["app_transport"] == "queue_lookup"));
}

#[test]
fn a_host_seek_uses_only_the_song_on_the_captured_rail() {
    use nexus_core::link::host::Heard;

    let mut rig = Rig::new(Some(7));
    rig.ask(1, LiveAsk::Look(Want::Brief));
    let mut den = live_state! {
        speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 1, minute: 1 }, queue_number: 9 },
        busy: false, playing: true, title: "North Arcade".into(), artist: "Fable".into(),
        steering: String::new(), can_set_volume: true, full: Some(state(9, 1.0, true, true, true).full), queue: None,
        can_start: None, intends: None, applied: None,
    };
    test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
        line: LINE,
        word: line::Word {
            n: 1, device: Some(rig.den.device), act: Act::new(77), away: false, car: false, seen: 0,
        },
    }));
    let opened = rig.turn(200, Event::Ingress, stopped(), &no_command, &|| None);
    let look = |stage: &str, out: &Output| sends(out).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _))))
        .unwrap_or_else(|| panic!("no {stage} Full in {:?}", out.effects));
    let first = look("first", &opened);
    rig.dispatch(PeerKind::Answer, first.nonce, first.number, den.payload().unwrap());
    let painted = rig.turn(225, Event::Ingress, stopped(), &no_command, &|| None);
    let old = painted.snapshot["remote"]["handle"].as_u64().unwrap();

    let second = look("second", &rig.turn(5_300, Event::Tick, stopped(), &no_command, &|| None));
    let song = den.full.as_mut().unwrap().now.as_mut().unwrap();
    song.id = "south".into();
    song.title = "South Arcade".into();
    den.against.at.generation += 1;
    rig.dispatch(PeerKind::Answer, second.nonce, second.number, den.payload().unwrap());

    let device = Some(rig.den.device.get());
    let stale = rig.turn(5_325, Event::HostControl { list: None, summary: None, view: Some(old), device, action: ScreenAction::Transport(Press::Seek(45.0)) },
        stopped(), &no_command, &|| None);
    assert!(stale.effects.iter().any(|e| e["say"] == words::STEERING_VIEW_CHANGED));
    assert!(sends(&stale).all(|f| !matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { .. }, _)))));
    let current = stale.snapshot["remote"]["handle"].as_u64().unwrap();
    let lookup = serde_json::from_value(json!({"host_control": {"device": device, "view": current, "action": {"check_queue": {"here": false}}}})).unwrap();
    let permitted = rig.turn(5_340, lookup, stopped(), &no_command, &|| None);
    assert!(permitted.effects.iter().any(|effect| effect["app_transport"] == "queue_lookup"));
    assert!(sends(&permitted).all(|f| !matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { .. }, _)))));
    let seek = rig.turn(5_350, Event::HostControl { list: None, summary: None, view: Some(current), device, action: ScreenAction::Transport(Press::Seek(45.0)) },
        stopped(), &no_command, &|| None);
    assert!(sends(&seek).any(|f| matches!(LiveAsk::read(&f.payload),
        Some((LiveAsk::Do { command: Command::Seek { to: 45.0 }, .. }, _)))));
}

fn volume_rig() -> (Rig, u64, LiveState, ToPeer) {
    let mut rig = Rig::new(None);
    rig.ask(1, LiveAsk::Look(Want::Brief));
    let opened = rig.turn(1_000, Event::Tick, stopped(), &no_command, &|| None);
    let brief = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Brief), _)))).unwrap();
    let mut den = live_state! {
        speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 1, minute: 1 }, queue_number: 9 },
        busy: false, playing: true, title: "North Arcade".into(), artist: "Fable".into(),
        steering: String::new(), can_set_volume: true, full: None, queue: None,
        can_start: None, intends: None, applied: None,
    };
    rig.dispatch(PeerKind::Answer, brief.nonce, brief.number, den.payload().unwrap());
    let discovered = rig.turn(1_025, Event::Ingress, stopped(), &no_command, &|| None);
    let row = discovered.snapshot["rows"][0]["handle"].as_u64().unwrap();
    let choice = rig.turn(1_050, Event::Choose { row }, stopped(), &no_command, &|| None);
    let offer = sends(&choice).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
    den.full = Some(Full { volume: 0.8, ..state(9, 1.0, true, true, true).full });
    (rig, row, den, offer)
}

fn measured(state: &LiveState, applied: Value) -> Payload {
    let mut value: Value = serde_json::from_slice(state.payload().unwrap().bytes()).unwrap();
    value["applied"] = applied;
    Payload::read(&serde_json::to_vec(&value).unwrap()).unwrap()
}

fn confirm_volume(rig: &mut Rig, den: &LiveState, offer: &ToPeer) {
    rig.dispatch(PeerKind::Answer, offer.nonce, offer.number, measured(den, json!({"mask": 17, "sample": 1})));
    let confirmed = rig.turn(1_075, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(confirmed.snapshot["volume_steps"], true);
}

#[test]
fn a_legacy_volume_key_waiting_behind_pause_ends_when_selection_is_dropped() {
    waiting_legacy_volume_key_ends(false);
}

#[test]
fn a_waiting_legacy_volume_key_uses_the_core_notice_when_the_line_closes() {
    waiting_legacy_volume_key_ends(true);
}

fn waiting_legacy_volume_key_ends(line_closed: bool) {
    let (mut rig, row, den, offer) = volume_rig();
    rig.dispatch(PeerKind::Answer, offer.nonce, offer.number, den.payload().unwrap());
    rig.turn(1_075, Event::Ingress, stopped(), &no_command, &|| None);
    let pause = rig.turn(1_100, Event::Press {
        view: None, origin: PhoneOrigin::App, input: PhoneInput::Control(Press::Play(false)),
    }, stopped(), &no_command, &|| None);
    assert!(sends(&pause).any(|f| matches!(LiveAsk::read(&f.payload),
        Some((LiveAsk::Do { command: Command::Pause, .. }, _)))));

    let key = Nonce::from_bytes([8; 16]);
    let waiting = rig.turn(1_125, Event::HardwareVolume {
        row, direction: -1, intervals: 15, repeat: false, key: key.to_hex(),
    }, stopped(), &no_command, &|| None);
    assert!(rig.phone.legacy_in_flight.contains_key(&key));
    assert!(sends(&waiting).all(|f| f.nonce != key));
    assert!(waiting.effects.iter().all(|e| e["volume_step_ended"].is_null()));

    let (event, result, notice_count) = if line_closed {
        test_push_ingress(rig.machine, Ingress::Cancel { line: LINE });
        (Event::Ingress, "reported", 1)
    } else {
        (Event::Leave, "obsolete", 0)
    };
    let left = rig.turn(1_150, event, stopped(), &no_command, &|| None);
    let ends: Vec<_> = left.effects.iter().filter_map(|e| e.get("volume_step_ended")).collect();
    // C50: core says one message for the Pause and the press behind it (rule 12: a chain that
    // stops says so once); the bridge adds none.
    let notices: Vec<_> = left.effects.iter().filter_map(|e| e["say"].as_str().filter(|w| !w.is_empty())).collect();
    assert_eq!(notices.len(), notice_count, "{notices:?}");
    assert!(notices.iter().all(|w| w.contains("Den")), "{notices:?}");
    assert_eq!(ends, vec![&json!({"key": key.to_hex(), "row": row, "result": result})]);
    let later = rig.turn(1_175, Event::Tick, stopped(), &no_command, &|| None);
    assert!(later.effects.iter().all(|e| e["volume_step_ended"].is_null()));
}

#[test]
fn a_full_control_queue_gives_a_volume_key_only_cores_notice() {
    let (mut rig, row, den, offer) = volume_rig();
    rig.dispatch(PeerKind::Answer, offer.nonce, offer.number, den.payload().unwrap());
    rig.turn(1_075, Event::Ingress, stopped(), &no_command, &|| None);
    let pause = rig.turn(1_100, Event::Press {
        view: None, origin: PhoneOrigin::App, input: PhoneInput::Control(Press::Play(false)),
    }, stopped(), &no_command, &|| None);
    assert!(sends(&pause).any(|frame| matches!(LiveAsk::read(&frame.payload),
        Some((LiveAsk::Do { command: Command::Pause, .. }, _)))));
    for offset in 1..=8 {
        let queued = rig.turn(1_100 + offset, Event::Press {
            view: None, origin: PhoneOrigin::App, input: PhoneInput::Control(Press::Next),
        }, stopped(), &no_command, &|| None);
        assert!(sends(&queued).all(|frame| !matches!(LiveAsk::read(&frame.payload),
            Some((LiveAsk::Do { command: Command::Next, .. }, _)))));
        assert!(queued.effects.iter().all(|effect| effect["say"].is_null()));
    }

    let key = Nonce::from_bytes([8; 16]);
    let refused = rig.turn(1_125, Event::HardwareVolume {
        row, direction: -1, intervals: 15, repeat: false, key: key.to_hex(),
    }, stopped(), &no_command, &|| None);
    let notices: Vec<_> = refused.effects.iter().filter_map(|effect| effect["say"].as_str()).collect();
    assert_eq!(notices, [words::steering_presses_full("Den")]);
    let outcomes: Vec<_> = refused.effects.iter().filter_map(|effect| effect.get("volume_step_ended")).collect();
    assert_eq!(outcomes, [&json!({"key": key.to_hex(), "row": row, "result": "reported"})]);
}

#[test]
fn p53_review_a_down_uses_the_steps_confirmed_in_its_ingress_turn() {
    let (mut rig, row, den, offer) = volume_rig();
    let after_timeout = rig.turn(13_070, Event::Tick, stopped(), &no_command, &|| None);
    let ordinary = sends(&after_timeout).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
    assert_ne!(ordinary.nonce, offer.nonce);
    rig.dispatch(PeerKind::Answer, ordinary.nonce, ordinary.number, den.payload().unwrap());
    let before = rig.turn(13_085, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(before.snapshot["volume_steps"], false);
    assert_eq!(before.snapshot["volume_reading"]["level"], 0.8);
    rig.dispatch(PeerKind::Answer, offer.nonce, offer.number, measured(&den, json!({"mask": 17, "sample": 1})));

    let key = Nonce::from_bytes([8; 16]);
    let out = rig.turn(13_100, Event::HardwareVolume { row, direction: -1, intervals: 15, repeat: false, key: key.to_hex() },
        stopped(), &no_command, &|| None);
    assert_eq!(out.snapshot["volume_steps"], true);
    let press = sends(&out).find(|f| f.nonce == key).expect("Down should send after the late confirmation");
    assert!(matches!(LiveAsk::read(&press.payload), Some((LiveAsk::Do { command: Command::VolumeStep { count: -1 }, .. }, _))));
    assert_eq!(out.snapshot["volume_reading"]["level"], 0.8);
    assert!(out.effects.iter().any(|e| e["volume_feedback"]["row"] == row
        && e["volume_feedback"]["level"].is_null()));
}

#[test]
fn p53_review_a_measured_full_after_unknown_reopens_volume_once() {
    let (mut rig, row, mut den, offer) = volume_rig();
    confirm_volume(&mut rig, &den, &offer);
    let key = Nonce::from_bytes([8; 16]);
    let sent = rig.turn(1_100, Event::HardwareVolume { row, direction: -1, intervals: 15, repeat: false, key: key.to_hex() }, stopped(), &no_command, &|| None);
    assert!(sends(&sent).any(|f| f.nonce == key));
    let routine = rig.turn(6_100, Event::Tick, stopped(), &no_command, &|| None);
    let full = sends(&routine).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
    let timeout = rig.turn(13_100, Event::Tick, stopped(), &no_command, &|| None);
    let outcomes: Vec<_> = timeout.effects.iter().filter_map(|e| e.get("volume_step_ended"))
        .filter(|end| end["key"] == key.to_hex()).collect();
    assert_eq!(outcomes.len(), 1);
    assert_eq!(outcomes[0]["result"], "unknown_reported");
    assert_eq!(timeout.effects.iter().filter(|e| e["refusal"].as_str().is_some_and(|s| s.ends_with("cause no-answer"))).count(), 1);
    assert!(!timeout.effects.iter().any(|e| e.get("volume_recovered").is_some()));
    den.against.at.generation = 2;
    den.full.as_mut().unwrap().volume = 0.75;
    let payload = measured(&den, json!({"sample": 2, "volume": 0.75}));
    rig.dispatch(PeerKind::Answer, full.nonce, full.number, payload.clone());
    let updated = rig.turn(16_100, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(updated.snapshot["steering_volume"]["level"], 0.75);
    assert_eq!(updated.effects.iter().filter_map(|e| e["volume_recovered"].as_u64()).collect::<Vec<_>>(), vec![row]);
    rig.dispatch(PeerKind::Answer, full.nonce, full.number, payload);
    let next = rig.turn(16_200, Event::Ingress, stopped(), &no_command, &|| None);
    assert!(!next.effects.iter().any(|e| e.get("volume_recovered").is_some()));
    assert!(sends(&updated).chain(sends(&next)).all(|f| f.nonce != key));
}

#[test]
fn p53_review_late_apply_keeps_recovery_open_for_180_seconds() {
    let (mut rig, row, mut den, offer) = volume_rig();
    den.full.as_mut().unwrap().volume = 0.0;
    confirm_volume(&mut rig, &den, &offer);

    let key = Nonce::from_bytes([8; 16]);
    let sent = rig.turn(1_100, Event::HardwareVolume {
        row, direction: 1, intervals: 15, repeat: false, key: key.to_hex(),
    }, stopped(), &no_command, &|| None);
    assert!(sends(&sent).any(|f| f.nonce == key));
    assert_eq!(sent.snapshot["steering_volume"]["level"], 0.0);
    let routine = rig.turn(6_100, Event::Tick, stopped(), &no_command, &|| None);
    let read = sends(&routine).find(|frame| matches!(LiveAsk::read(&frame.payload),
        Some((LiveAsk::Look(Want::Full), _)))).unwrap();
    let before_apply = measured(&den, json!({"sample": 2, "volume": 0.0}));
    let timeout = rig.turn(13_100, Event::Tick, stopped(), &no_command, &|| None);
    assert!(timeout.effects.iter().any(|effect| effect["volume_step_ended"]["key"] == key.to_hex()
        && effect["volume_step_ended"]["result"] == "unknown_reported"));

    // Den applies the held Up before this earlier Full arrives and its changed notice follows.
    rig.dispatch(PeerKind::Answer, read.nonce, read.number, before_apply);
    let early = rig.turn(16_100, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(early.snapshot["steering_volume"]["level"], 0.0);
    den.full = None;
    den.against.at.generation += 1;
    rig.dispatch(PeerKind::State, Nonce::from_bytes([19; 16]), None,
        measured(&den, json!({"sample": 3, "volume": 0.05})));
    let applied = rig.turn(18_200, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(applied.snapshot["steering_volume"]["level"], 0.05);
    assert!(applied.effects.iter().any(|effect| effect["volume_recovered"] == row),
        "the older Full must leave recovery open for Den's changed measurement");
    assert!(!early.effects.iter().any(|effect| effect["volume_recovered"] == row),
        "the old level must not reopen the overlay");

    den.against.at.generation += 1;
    rig.dispatch(PeerKind::State, Nonce::from_bytes([20; 16]), None,
        measured(&den, json!({"sample": 4, "volume": 0.1})));
    let changed_again = rig.turn(19_000, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(changed_again.snapshot["steering_volume"]["level"], 0.1);
    assert!(changed_again.effects.iter().any(|effect| effect["volume_recovered"] == row));

    den.against.at.generation += 1;
    rig.dispatch(PeerKind::State, Nonce::from_bytes([21; 16]), None,
        measured(&den, json!({"sample": 5, "volume": 0.15})));
    let in_time = rig.turn(13_100 + 179_000, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(in_time.snapshot["steering_volume"]["level"], 0.15);
    assert!(in_time.effects.iter().any(|effect| effect["volume_recovered"] == row));

    den.against.at.generation += 1;
    rig.dispatch(PeerKind::State, Nonce::from_bytes([22; 16]), None,
        measured(&den, json!({"sample": 6, "volume": 0.2})));
    let expired = rig.turn(13_100 + 181_000, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(expired.snapshot["steering_volume"]["level"], 0.2);
    assert!(!expired.effects.iter().any(|effect| effect["volume_recovered"] == row));
    assert!(sends(&early).chain(sends(&applied)).chain(sends(&changed_again))
        .chain(sends(&in_time)).chain(sends(&expired)).all(|frame| frame.nonce != key));
}

#[test]
fn p53_review_waiting_volume_keys_expire_with_one_notice_for_the_run() {
    let (mut rig, row, den, offer) = volume_rig();
    confirm_volume(&mut rig, &den, &offer);
    let keys = [8, 9, 10].map(|n| Nonce::from_bytes([n; 16]));
    for (key, count) in keys.iter().zip([-1, 1, -1]) {
        let out = rig.turn(1_100, Event::HardwareVolume { row, direction: count, intervals: 15, repeat: false, key: key.to_hex() }, stopped(), &no_command, &|| None);
        assert_eq!(sends(&out).any(|f| f.nonce == *key), *key == keys[0]);
    }
    let expired = rig.turn(31_101, Event::Tick, stopped(), &no_command, &|| None);
    let results: Vec<_> = expired.effects.iter().filter_map(|e| e.get("volume_step_ended")).collect();
    for key in &keys[1..] {
        assert!(results.iter().any(|e| e["key"] == key.to_hex() && e["result"] == "expired"), "{results:?}");
    }
    assert_eq!(expired.effects.iter().filter_map(|e| e["volume_keys_expired"].as_u64()).collect::<Vec<_>>(), vec![2]);
}

fn den_hosts(rig: &mut Rig, at: u64) -> Output {
    use nexus_core::link::host::Heard;

    rig.ask(1, LiveAsk::Look(Want::Brief));
    test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
        line: LINE,
        word: line::Word {
            n: 1, device: Some(rig.den.device), act: Act::new(77), away: false, car: false, seen: 0,
        },
    }));
    rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None)
}


fn annex_joins(rig: &Rig) -> DeviceId {
    let own = line::Place {
        place: PlaceId::from_bytes([1; 16]), device: DeviceId::new(1).unwrap(),
        name: Name::new("Phone").unwrap(), kind: DeviceKind::Phone, speaks: Speaks::new(1, 1).unwrap(),
    };
    let annex = line::Place {
        place: PlaceId::from_bytes([3; 16]), device: DeviceId::new(3).unwrap(),
        name: Name::new("Annex").unwrap(), kind: DeviceKind::Pc, speaks: Speaks::new(1, 1).unwrap(),
    };
    let peer = LivePeer { line: LINE, place: annex.place, device: annex.device };
    test_push_ingress(rig.machine, Ingress::Places {
        line: LINE, places: PlaceList::new(vec![own, rig.den.clone(), annex.clone()]).unwrap(),
    });
    test_dispatch(rig.machine, peer, &FromPeer {
        from: annex.place, device: annex.device, kind: PeerKind::Ask,
        nonce: Nonce::from_bytes([2; 16]), number: RequestId::new(2),
        payload: LiveAsk::Look(Want::Brief).payload_speaking(rig.phone.device.mode().speaks()).unwrap(),
    });
    annex.device
}

fn painted_den() -> (Rig, LiveState, Output) {
    let mut rig = Rig::new(Some(7));
    let opened = den_hosts(&mut rig, 200);
    let full = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
    let den = live_state! {
        speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 1, minute: 1 }, queue_number: 9 },
        busy: false, playing: true, title: "North Arcade".into(), artist: "Fable".into(),
        steering: String::new(), can_set_volume: true, full: Some(state(9, 1.0, true, true, true).full),
        queue: None, can_start: None, intends: None, applied: None,
    };
    rig.dispatch(PeerKind::Answer, full.nonce, full.number, den.payload().unwrap());
    let painted = rig.turn(225, Event::Ingress, stopped(), &no_command, &|| None);
    (rig, den, painted)
}

#[test]
fn taking_a_replaced_offer_cannot_start_the_new_offers_music() {
    let (mut rig, den, painted) = painted_den();
    let row = painted.snapshot["selected_row"].as_u64().unwrap();

    let play = |rig: &mut Rig, at, song: &str| {
        let out = rig.turn(at, Event::Play { list: None, row, songs: vec![song.into()], start: 0, context: "Library".into() },
            stopped(), &no_command, &|| None);
        let sent = sends(&out).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { command: Command::PlayThis(_), .. }, _))))
            .unwrap_or_else(|| panic!("expected the remote Play for {song}: {:?}", out.effects));
        rig.dispatch(PeerKind::Answer, sent.nonce, sent.number, LiveAnswer::Refused(Why::Cannot).payload().unwrap());
        sent.nonce
    };
    let first = play(&mut rig, 600, "aster");
    let shown = rig.turn(650, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(shown.snapshot["host"]["trouble_press"], first.to_hex());
    assert_eq!(shown.snapshot["host"]["offer"], "Play on this phone");
    let refresh = sends(&shown).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _))))
        .expect("the bare refusal asks for a fresh Full");
    rig.dispatch(PeerKind::Answer, refresh.nonce, refresh.number, den.payload().unwrap());
    let refreshed = rig.turn(675, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(refreshed.snapshot["host"]["trouble_press"], first.to_hex());
    let second = play(&mut rig, 1_000, "willow");

    // The tap still carries the first paint when the second refusal is processed.
    let stale = rig.turn(1_050, Event::TakeOffer { press: first.to_hex() }, stopped(), &no_command, &|| None);
    assert!(stale.effects.iter().all(|effect| effect.get("offer_taken").is_none()),
        "the old offer must not start the newer offer's songs: {:?}", stale.effects);
    assert_eq!(stale.snapshot["host"]["trouble_press"], second.to_hex());
    assert!(stale.effects.iter().any(|effect| effect["say"] == words::STEERING_VIEW_CHANGED));

    let take = |rig: &mut Rig, at| rig.turn(at, Event::TakeOffer { press: second.to_hex() },
        stopped(), &no_command, &|| None);
    let current = take(&mut rig, 1_100);
    assert!(current.effects.iter().any(|effect| effect["offer_taken"]["play"]["songs"] == json!(["willow"])));
    let gone = take(&mut rig, 1_125);
    assert!(gone.effects.iter().all(|effect| effect.get("offer_taken").is_none()));
    assert!(gone.effects.iter().any(|effect| effect["say"] == words::STEERING_VIEW_CHANGED));
}

#[test]
fn taking_music_here_cannot_ask_a_host_named_after_the_paint() {
    use nexus_core::link::host::Heard;

    let mut rig = Rig::new(Some(7));
    let painted = den_hosts(&mut rig, 200);
    assert_eq!(painted.snapshot["host"]["shown"]["there"]["device"], rig.den.device.get());

    let annex = annex_joins(&rig);
    test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
        line: LINE,
        word: line::Word { n: 2, device: Some(annex), act: Act::new(78), away: false, car: false, seen: 0 },
    }));
    let taken = rig.turn(250, Event::HostControl { list: None, summary: None,
        device: Some(rig.den.device.get()), view: None, action: ScreenAction::TakeHere,
    }, stopped(), &no_command, &|| None);
    assert_eq!(taken.snapshot["host"]["shown"]["there"]["device"], annex.get());
    assert!(!rig.phone.device.play_here_pending(), "no pull may queue against Annex");
    assert!(taken.effects.iter().any(|effect| effect["say"] == words::STEERING_VIEW_CHANGED));

    rig.turn(275, Event::HostControl { list: None, summary: None, device: Some(annex.get()), view: None, action: ScreenAction::TakeHere },
        stopped(), &no_command, &|| None);
    assert!(rig.phone.device.play_here_pending(), "an aimed take still queues for its host");
}

#[test]
fn a_steered_play_here_cannot_take_from_a_new_selection() {
    let (mut rig, old_row, den, full) = volume_rig();
    rig.dispatch(PeerKind::Answer, full.nonce, full.number, den.payload().unwrap());
    let painted = rig.turn(1_075, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(painted.snapshot["selected_row"], old_row);

    let annex = annex_joins(&rig);
    let rows = rig.turn(1_100, Event::Ingress, stopped(), &no_command, &|| None);
    let next_row = rows.snapshot["rows"].as_array().unwrap().iter()
        .find(|row| row["row"]["peer"]["device"] == annex.get()).unwrap()["handle"].as_u64().unwrap();
    let selected = rig.turn(1_150, Event::Choose { row: next_row }, stopped(), &no_command, &|| None);
    assert_eq!(selected.snapshot["selected_row"], next_row);
    let take = serde_json::from_value(json!({"play_here": {"peer": painted.snapshot["selected"]}})).unwrap();
    let taken = rig.turn(1_200, take, stopped(), &no_command, &|| None);
    assert!(!rig.phone.device.play_here_pending(), "no pull may queue against Annex");
    assert!(taken.effects.iter().any(|effect| effect["say"] == words::STEERING_VIEW_CHANGED));
}

#[test]
fn the_collection_lookup_can_start_while_the_same_hosts_full_is_refreshing() {
    let (mut rig, den, painted) = painted_den();
    let row = painted.snapshot["selected_row"].as_u64().unwrap();
    let view = painted.snapshot["remote"]["handle"].as_u64().unwrap();
    let device = Some(rig.den.device.get());
    let command = rig.turn(600, Event::Play { list: None, row, songs: vec!["aster".into()], start: 0, context: "Library".into() },
        stopped(), &no_command, &|| None);
    let play = sends(&command).find(|frame| matches!(LiveAsk::read(&frame.payload),
        Some((LiveAsk::Do { command: Command::PlayThis(_), .. }, _)))).unwrap();
    rig.dispatch(PeerKind::Answer, play.nonce, play.number, LiveAnswer::Refused(Why::Cannot).payload().unwrap());
    let refused = rig.turn(650, Event::Ingress, stopped(), &no_command, &|| None);
    let refresh = sends(&refused).find(|frame| matches!(LiveAsk::read(&frame.payload),
        Some((LiveAsk::Look(Want::Full), _)))).unwrap();

    let check = rig.turn(700, Event::HostControl { list: None, summary: None, device, view: Some(view), action: ScreenAction::CheckQueue { here: false } },
        stopped(), &no_command, &|| None);
    assert!(check.effects.iter().any(|effect| effect["app_transport"] == "queue_lookup"),
        "the same host can be checked without fresh playback evidence: {:?}", check.effects);
    assert!(sends(&check).all(|frame| !matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Do { .. }, _)))));

    rig.dispatch(PeerKind::Answer, refresh.nonce, refresh.number, den.payload().unwrap());
    let add = rig.turn(750, Event::HostControl { list: None, summary: None,
        device, view: Some(view), action: ScreenAction::QueueSongs { songs: vec!["willow".into()], next: false },
    }, stopped(), &no_command, &|| None);
    assert!(sends(&add).any(|frame| matches!(LiveAsk::read(&frame.payload),
        Some((LiveAsk::Do { command: Command::Add { ids, next: false }, .. }, _)) if ids.as_slice() == ["willow"])));
}

// ---- C48: the phone as the player shown (P64 Part A) ---------------------------------------

/// A playing album entry with the C48 facts the adapter reports.
fn with_facts(mut player: PlayerState, sound: &str, position_ms: Option<u32>) -> PlayerState {
    player.song = Some(SONG.into());
    player.sound = Some(serde_json::from_value(json!({"status": sound, "position_ms": position_ms})).unwrap());
    player.list = "album:al-north".into();
    player.muted = Some(true);
    player
}

/// A numbered Full look as a C48 controller sends its first one (the page's probes).
fn offered_look(rig: &Rig, id: u8, offer: u64) -> Nonce {
    let speaks = rig.phone.device.mode().speaks();
    let nonce = Nonce::from_bytes([id; 16]);
    let payload = Payload::read(json!({"applied_v1": offer, "speaks": speaks, "t": "look", "want": "full"}).to_string().as_bytes()).unwrap();
    rig.dispatch(PeerKind::Ask, nonce, RequestId::new(id.into()), payload);
    nonce
}

fn applied(payload: &Payload) -> Value {
    let value: Value = serde_json::from_slice(payload.bytes()).unwrap();
    value.get("state").unwrap_or(&value).get("applied").cloned().unwrap_or(Value::Null)
}

#[test]
fn a_c48_controllers_first_full_carries_the_phones_song_sound_list_and_mute() {
    for (one_host, offer) in [(None, 119), (Some(7), 102)] {
        let mut rig = Rig::new(one_host);
        let playing = || with_facts(state(LOADED, 12.0, true, true, true), "playing", Some(12_000));
        let nonce = offered_look(&rig, 1, offer);
        let out = rig.turn(1_000, Event::Ingress, playing(), &no_command, &|| Some(playing()));
        let extra = applied(&answer(&out, nonce).expect("the Full is answered"));
        assert_eq!(extra["mask"].as_u64().unwrap() & 102, 102, "{one_host:?}: {extra}");
        assert_eq!(extra["song"], SONG, "{one_host:?}");
        assert_eq!(extra["sound"], "playing", "{one_host:?}");
        assert_eq!(extra["position_ms"], 12_000, "{one_host:?}");
        assert_eq!(extra["list"], json!({"kind": "album", "id": "al-north"}), "{one_host:?}");
        assert_eq!(extra["muted"], true, "{one_host:?}");
        assert!(extra["state_sample"].as_u64().is_some(), "{one_host:?}");
    }
}

#[test]
fn a_released_controllers_full_is_answered_without_any_of_the_new_facts() {
    for one_host in [None, Some(7)] {
        let mut rig = Rig::new(one_host);
        let nonce = rig.ask(1, LiveAsk::Look(Want::Full));
        let player = || with_facts(state(LOADED, 12.0, true, true, true), "playing", Some(12_000));
        let out = rig.turn(1_000, Event::Ingress, player(), &no_command, &|| Some(player()));
        let payload = answer(&out, nonce).expect("the Full is answered");
        let text = std::str::from_utf8(payload.bytes()).unwrap();
        for member in ["state_sample", "\"song\"", "\"sound\"", "\"list\"", "\"muted\"", "sound_notice"] {
            assert!(!text.contains(member), "{one_host:?}: {member} in {text}");
        }
    }
}

#[test]
fn a_change_of_sound_is_told_once_to_a_confirmed_peer_and_never_to_a_released_one() {
    for (one_host, offer) in [(None, 119), (Some(7), 102)] {
        let mut rig = Rig::new(one_host);
        let at = |sound: &str| with_facts(state(LOADED, 0.0, true, false, true), sound, None);
        offered_look(&rig, 1, offer);
        rig.turn(1_000, Event::Ingress, at("starting"), &no_command, &|| Some(at("starting")));
        let out = rig.turn(1_400, Event::Tick, at("buffering"), &no_command, &|| Some(at("buffering")));
        let notices: Vec<_> = sends(&out).filter(|peer| peer.kind == PeerKind::State).map(|peer| applied(&peer.payload)).collect();
        assert_eq!(notices.len(), 1, "{one_host:?}: {notices:?}");
        assert_eq!(notices[0]["sound_notice"], true);
        assert_eq!(notices[0]["sound"], "buffering");
        // The same status again is no news.
        let out = rig.turn(2_600, Event::Tick, at("buffering"), &no_command, &|| Some(at("buffering")));
        assert!(sends(&out).all(|peer| applied(&peer.payload).get("sound_notice").is_none()), "{one_host:?}");

        // A peer that never offered the bit hears nothing of it.
        let mut released = Rig::new(one_host);
        released.ask(1, LiveAsk::Look(Want::Full));
        released.turn(1_000, Event::Ingress, at("starting"), &no_command, &|| Some(at("starting")));
        let out = released.turn(1_400, Event::Tick, at("buffering"), &no_command, &|| Some(at("buffering")));
        assert!(sends(&out).all(|peer| applied(&peer.payload).get("sound_notice").is_none()), "{one_host:?}");
    }
}

#[test]
fn a_held_back_sound_notice_wakes_the_phone_when_it_may_go() {
    let mut rig = Rig::new(None);
    let at = |sound: &str| with_facts(state(LOADED, 0.0, true, false, true), sound, None);
    offered_look(&rig, 1, 119);
    rig.turn(1_000, Event::Ingress, at("starting"), &no_command, &|| Some(at("starting")));
    let out = rig.turn(1_100, Event::Tick, at("buffering"), &no_command, &|| Some(at("buffering")));
    assert_eq!(sends(&out).filter(|peer| applied(&peer.payload).get("sound_notice").is_some()).count(), 1);
    // Within the second: held back, and the phone is woken for it.
    let out = rig.turn(1_300, Event::Tick, at("stalled"), &no_command, &|| Some(at("stalled")));
    assert!(sends(&out).all(|peer| applied(&peer.payload).get("sound_notice").is_none()));
    let wake = out.next_ms.expect("a wake");
    assert!(wake <= 2_310, "{wake}");
    let out = rig.turn(wake.max(2_100), Event::Tick, at("stalled"), &no_command, &|| Some(at("stalled")));
    let notices: Vec<_> = sends(&out).map(|peer| applied(&peer.payload)).filter(|extra| extra.get("sound_notice").is_some()).collect();
    assert_eq!(notices.len(), 1, "{notices:?}");
    assert_eq!(notices[0]["sound"], "stalled");
}

#[test]
fn a_peers_start_hands_its_list_to_the_lookup_and_the_player_but_a_give_never_does() {
    let list = Some(SourceList::Playlist { id: "pl-evening".into() });
    let start = Adopt { songs: vec![SONG.into()], index: 0, queued: 0, position: 0.0, context: String::new(), list: list.clone() };
    for command in [Command::Adopt(start.clone()), Command::PlayThis(start.clone())] {
        assert_eq!(start_list(&command).as_deref(), Some("playlist:pl-evening"));
        let input = apply_input(&command, &Ready::Nothing, Who::Elsewhere, 3, false, false, None);
        assert_eq!(input["list"], "playlist:pl-evening");
        // The command itself crosses as it always has.
        assert!(input["command"]["with"].get("list").is_none(), "{input}");
    }
    let plain = Adopt { list: None, ..start.clone() };
    assert!(apply_input(&Command::Adopt(plain), &Ready::Nothing, Who::Elsewhere, 3, false, false, None).get("list").is_none());
    assert!(start_list(&Command::AdoptPaused(start)).is_none());
}

#[test]
fn a_confirmed_peers_start_with_a_list_reaches_the_lookup_with_it() {
    let mut rig = Rig::new(None);
    let at = || with_facts(stopped(), "paused", None);
    offered_look(&rig, 1, 119);
    let out = rig.turn(1_000, Event::Ingress, at(), &no_command, &|| Some(at()));
    assert!(out.effects.iter().all(|effect| effect.get("work").is_none()));
    let against = LiveState::read(&answer(&out, Nonce::from_bytes([1; 16])).unwrap()).unwrap().against;
    let nonce = Nonce::from_bytes([2; 16]);
    let ask = json!({"t": "do", "do": "adopt", "speaks": SPEAKS, "at": [against.at.generation, against.at.minute],
        "queue_number": against.queue_number,
        "with": {"songs": [SONG], "index": 0, "queued": 0, "position": 0.0, "context": "Evening", "list": {"kind": "album", "id": "al-north"}}});
    rig.dispatch(PeerKind::Ask, nonce, RequestId::new(2), Payload::read(ask.to_string().as_bytes()).unwrap());
    let out = rig.turn(1_050, Event::Ingress, at(), &no_command, &|| Some(at()));
    let work = out.effects.iter().find_map(|effect| effect.get("work")).expect("a lookup");
    assert_eq!(work["list"], "album:al-north", "{work}");

    // From a peer that never confirmed it, the same start carries none.
    let mut released = Rig::new(None);
    let against = released.brief(1_000).against;
    let ask = json!({"t": "do", "do": "adopt", "speaks": SPEAKS, "at": [against.at.generation, against.at.minute],
        "queue_number": against.queue_number,
        "with": {"songs": [SONG], "index": 0, "queued": 0, "position": 0.0, "context": "Evening", "list": {"kind": "album", "id": "al-north"}}});
    released.dispatch(PeerKind::Ask, nonce, RequestId::new(2), Payload::read(ask.to_string().as_bytes()).unwrap());
    let out = released.turn(1_050, Event::Ingress, stopped(), &no_command, &|| Some(stopped()));
    let work = out.effects.iter().find_map(|effect| effect.get("work")).expect("a lookup");
    assert!(work.get("list").is_none(), "{work}");
}

// ---- P64 audit round ---------------------------------------------------------------------------

/// MUST 1: the preview of a pushed state comes only from a push core takes as ordinary. A
/// sound notice for a newer song, from a player that confirmed no song bit, is dropped by
/// core, so it must not be painted ahead either.
#[test]
fn a_sound_notice_core_drops_is_never_painted_as_a_preview() {
    for notice in [true, false] {
        let (mut rig, _row, den, offer) = volume_rig();
        confirm_volume(&mut rig, &den, &offer);
        let before = rig.turn(1_100, Event::Tick, stopped(), &no_command, &|| None);
        assert!(before.snapshot["remote_preview"].is_null());
        let mut push = den.clone();
        push.full = None;
        push.against.at.generation += 1;
        push.title = "South Pier".into();
        let mut applied = json!({"state_sample": 2, "song": "song-200", "sound": "playing", "position_ms": 0});
        if notice {
            applied["sound_notice"] = true.into();
        }
        rig.dispatch(PeerKind::State, Nonce::from_bytes([9; 16]), None, measured(&push, applied));
        let after = rig.turn(1_125, Event::Ingress, stopped(), &no_command, &|| None);
        if notice {
            assert!(after.snapshot["remote_preview"].is_null(), "{}", after.snapshot["remote_preview"]);
            assert_eq!(after.snapshot["remote"]["view"], before.snapshot["remote"]["view"]);
            assert_eq!(after.snapshot["remote"]["handle"], before.snapshot["remote"]["handle"]);
        } else {
            assert_eq!(after.snapshot["remote_preview"]["title"], "South Pier", "the control: an ordinary push previews");
        }
    }
}

/// P79b B2 (the read's NOTE 1): a pushed preview gives a song id (the heart's) from the last
/// Full's queue only while it is that queue. Den's Full has "Song X" by Fable up next (song-310);
/// a push of "Song X" by Fable in the same queue is that song, with its id. The same push in another
/// queue (a new list started at Den: the studio album, whose "Song X" is another id) gives no id,
/// and no cover from the old queue: the heart likes nothing (`likeTarget`) and says so.
#[test]
fn a_pushed_preview_of_another_queue_gives_no_song_from_the_old_one() {
    // (The bridge's own preview, used when core gives no summary of the push: `RemotePreview`.)
    let entry = |id: &str, title: &str, album: &str| Entry {
        id: id.into(), title: title.into(), artist: "Fable".into(), album: album.into(), duration: 200, queued: false,
    };
    let peer = LivePeer { line: LINE, place: PlaceId::from_bytes([2; 16]), device: DeviceId::new(2).unwrap() };
    let painted = RemoteView {
        peer, against: Against { at: At { generation: 1, minute: 1 }, queue_number: 9 },
        can_set_volume: true, stale: false, confirmed_playing: true, pending: false,
        player: nexus_core::link::view::View {
            full: Full { now: Some(entry("song-184", "North Arcade", "Best Of")), queue: vec![entry("song-310", "Song X", "Best Of")], ..Default::default() },
            playing: true, heard_ms: 1_000,
        },
    };
    for new_queue in [false, true] {
        let push = live_state! {
            speaks: SPEAKS, against: Against { at: At { generation: 2, minute: 1 }, queue_number: if new_queue { 10 } else { 9 } },
            busy: false, playing: true, title: "Song X".into(), artist: "Fable".into(), steering: String::new(), can_set_volume: true,
            full: None, queue: None, can_start: None, intends: None, applied: None,
        };
        let preview = RemotePreview::from_push(peer, push, &painted, 1_100).expect("a push of another song previews");
        if new_queue {
            assert!(preview.song.get("id").is_none(), "another queue's push names no song of the old queue: {}", preview.song);
            assert!(preview.song.get("album").is_none(), "{}", preview.song);
            assert_eq!(preview.song["title"], "Song X");
        } else {
            assert_eq!(preview.song["id"], "song-310", "the same queue: that song, by its id: {}", preview.song);
        }
    }
}

/// MUST 4: a player captured under one account is told only on that account's line. The
/// app took the player for account 1; before the turn ran, account 2 signed in on the same
/// machine and its Ready and a C48 peer's Full arrived. That Full gets no song, list or title
/// of account 1's queue. The control: a player captured under account 2 is told.
#[test]
fn a_player_captured_under_one_account_is_never_told_on_the_next_accounts_line() {
    for (one_host, offer) in [(Some(7), 102), (None, 119)] {
        for captured in [1, 2] {
            let mut rig = Rig::new(one_host);
            let player = || {
                let mut player = with_facts(state(LOADED, 12.0, true, true, true), "playing", Some(12_000));
                player.account = Some(1);
                player
            };
            rig.turn(500, Event::Ingress, player(), &no_command, &|| Some(player()));
            let next = LineId { account_generation: 2, line_generation: 1 };
            let place = |id, name, kind| line::Place {
                place: PlaceId::from_bytes([id; 16]), device: DeviceId::new(u64::from(id)).unwrap(),
                name: Name::new(name).unwrap(), kind, speaks: Speaks::new(1, 1).unwrap(),
            };
            test_push_ingress(rig.machine, Ingress::Ready { line: next, ready: line::Ready {
                place: PlaceId::from_bytes([1; 16]),
                places: PlaceList::new(vec![place(1, "Phone", DeviceKind::Phone), rig.den.clone()]).unwrap(),
                revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
            } });
            let speaks = rig.phone.device.mode().speaks();
            let nonce = Nonce::from_bytes([3; 16]);
            let payload = Payload::read(json!({"applied_v1": offer, "speaks": speaks, "t": "look", "want": "full"}).to_string().as_bytes()).unwrap();
            test_dispatch(rig.machine, LivePeer { line: next, place: rig.den.place, device: rig.den.device }, &FromPeer {
                from: rig.den.place, device: rig.den.device, kind: PeerKind::Ask, nonce, number: RequestId::new(3), payload,
            });
            let stamped = || {
                let mut player = player();
                player.account = Some(captured);
                player
            };
            let out = rig.turn(1_000, Event::Ingress, stamped(), &no_command, &|| Some(stamped()));
            let Some(payload) = answer(&out, nonce) else {
                assert_eq!(captured, 1, "{one_host:?}: the next account's own player is answered");
                continue;
            };
            let text = std::str::from_utf8(payload.bytes()).unwrap();
            if captured == 1 {
                for member in [SONG, "al-north", "North Arcade"] {
                    assert!(!text.contains(member), "{one_host:?}: {member} told on the next account's line: {text}");
                }
            } else {
                assert_eq!(applied(&payload)["song"], SONG, "{one_host:?}: {text}");
            }
        }
    }
}

// ---- C48: the phone showing another player (P64 Part B) --------------------------------------

/// The applied members a C48 Windows copy sends with its state.
fn facts(sample: u64, sound: &str, list: &str) -> Value {
    json!({"mask": 119, "sample": sample, "state_sample": sample, "song": "song-184", "sound": sound,
        "position_ms": 1_000, "list": {"kind": "album", "id": list}, "muted": true})
}

fn body(payload: &Payload) -> Value {
    serde_json::from_slice(payload.bytes()).unwrap()
}

/// Den steered, its first Full answered with these applied members.
fn steered_den(applied: Value) -> (Rig, u64, Output) {
    let (mut rig, row, den, offer) = volume_rig();
    assert_eq!(body(&offer.payload)["applied_v1"], 119);
    rig.dispatch(PeerKind::Answer, offer.nonce, offer.number, measured(&den, applied));
    let out = rig.turn(1_075, Event::Ingress, stopped(), &no_command, &|| None);
    (rig, row, out)
}

fn selected_row(out: &Output, row: u64) -> Value {
    out.snapshot["rows"].as_array().unwrap().iter().find(|r| r["handle"] == row).cloned().unwrap()
}

#[test]
fn a_steered_players_sound_and_list_are_painted_and_its_clock_stands_while_buffering() {
    let (mut rig, row, out) = steered_den(facts(1, "buffering", "al-north"));
    let snapshot = &out.snapshot;
    assert_eq!(snapshot["remote_facts"]["words"], "Buffering…", "{snapshot}");
    assert_eq!(snapshot["remote_facts"]["sound"], "buffering");
    assert_eq!(snapshot["remote_facts"]["list"], "album:al-north");
    assert_eq!(snapshot["remote_facts"]["song"], "song-184");
    assert_eq!(snapshot["remote_facts"]["muted"], true);
    assert_eq!(snapshot["remote_facts"]["play_wanted"], true);
    // The words come before an owed Full or other steering status.
    assert_eq!(snapshot["steering_status"], "Buffering…");
    assert_eq!(snapshot["remote"]["play_wanted"], true);
    assert_eq!(snapshot["remote"]["sounding"], false);
    assert_eq!(selected_row(&out, row)["row"]["about"], "Buffering… · North Arcade");
    let later = rig.turn(4_075, Event::Tick, stopped(), &no_command, &|| None);
    assert_eq!(later.snapshot["remote"]["position_ms"], snapshot["remote"]["position_ms"], "the clock stands still");
    assert_eq!(snapshot["remote"]["position_ms"], 1_000);
}

#[test]
fn a_playing_steered_player_says_nothing_extra_and_its_clock_runs() {
    let (mut rig, row, out) = steered_den(facts(1, "playing", "al-north"));
    assert_eq!(out.snapshot["remote_facts"]["words"], "");
    assert_eq!(out.snapshot["remote"]["sounding"], true);
    assert!(!selected_row(&out, row)["row"]["about"].as_str().unwrap_or_default().contains('…'));
    let first = out.snapshot["remote"]["position_ms"].as_u64().unwrap();
    let later = rig.turn(3_075, Event::Tick, stopped(), &no_command, &|| None);
    assert!(later.snapshot["remote"]["position_ms"].as_u64().unwrap() >= first + 1_900, "{first} {}", later.snapshot["remote"]);
}

#[test]
fn a_released_steered_player_paints_no_facts_even_with_members_it_was_not_asked_for() {
    let mut applied = facts(1, "stalled", "al-north");
    applied["mask"] = 17.into();
    let (_rig, row, out) = steered_den(applied);
    let snapshot = &out.snapshot;
    assert!(snapshot["remote_facts"]["sound"].is_null(), "{snapshot}");
    assert!(snapshot["remote_facts"]["list"].is_null(), "{snapshot}");
    assert!(snapshot["remote_facts"]["muted"].is_null(), "{snapshot}");
    assert_eq!(snapshot["remote_facts"]["words"], "");
    assert_ne!(snapshot["steering_status"], "Playback stalled");
    assert!(snapshot["remote"].get("play_wanted").is_none(), "{}", snapshot["remote"]);
    assert!(!selected_row(&out, row)["row"]["about"].as_str().unwrap_or_default().contains("stalled"));
}

#[test]
fn a_page_pause_for_the_list_playing_there_is_sent_and_a_lapsed_one_comes_back_to_the_page() {
    let (mut rig, row, out) = steered_den(facts(1, "playing", "al-north"));
    let view = out.snapshot["remote"]["handle"].as_u64().unwrap();
    let press = |list: &str| serde_json::from_value::<Event>(json!({"steer_control": {
        "row": row, "view": view, "action": {"transport": {"play": false}}, "list": list,
    }})).unwrap();
    let asks = |out: &Output| sends(out).map(|frame| body(&frame.payload)).filter(|ask| ask["t"] == "do").count();
    let lapsed = rig.turn(1_100, press("album:al-south"), stopped(), &no_command, &|| None);
    assert!(lapsed.effects.iter().any(|effect| effect["app_transport"] == "list_lapsed"), "{:?}", lapsed.effects);
    assert_eq!(asks(&lapsed), 0);
    let sent = rig.turn(1_125, press("album:al-north"), stopped(), &no_command, &|| None);
    assert!(sent.effects.iter().all(|effect| effect["app_transport"] != "list_lapsed"));
    assert_eq!(asks(&sent), 1);
}

#[test]
fn a_start_from_a_page_carries_its_list_only_to_a_player_that_confirmed_it() {
    for (mask, carried) in [(119, true), (17, false)] {
        let mut applied = facts(1, "paused", "al-north");
        applied["mask"] = mask.into();
        let (mut rig, row, _) = steered_den(applied);
        let play = serde_json::from_value::<Event>(json!({"play": {
            "row": row, "songs": [SONG], "start": 0, "context": "North", "list": "album:al-north",
        }})).unwrap();
        let out = rig.turn(1_100, play, stopped(), &no_command, &|| None);
        let ask = sends(&out).map(|frame| body(&frame.payload)).find(|ask| ask["t"] == "do").expect("a start");
        assert_eq!(ask["with"].get("list").is_some(), carried, "{mask}: {ask}");
        if carried {
            assert_eq!(ask["with"]["list"], json!({"kind": "album", "id": "al-north"}));
        }
    }
}

fn followed_den(applied: Value) -> (Rig, Output) {
    let mut rig = Rig::new(Some(7));
    let opened = den_hosts(&mut rig, 200);
    let full = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
    assert_eq!(body(&full.payload)["applied_v1"], 102);
    let den = live_state! {
        speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 1, minute: 1 }, queue_number: 9 },
        busy: false, playing: true, title: "North Arcade".into(), artist: "Fable".into(),
        steering: String::new(), can_set_volume: true, full: Some(state(9, 1.0, true, true, true).full),
        queue: None, can_start: None, intends: None, applied: None,
    };
    rig.dispatch(PeerKind::Answer, full.nonce, full.number, measured(&den, applied));
    let painted = rig.turn(225, Event::Ingress, stopped(), &no_command, &|| None);
    (rig, painted)
}

#[test]
fn a_followed_hosts_sound_is_said_with_its_name_and_a_held_host_keeps_its_own_words() {
    let mut applied = facts(1, "starting", "al-north");
    applied["mask"] = 102.into();
    let (mut rig, out) = followed_den(applied);
    let host = &out.snapshot["host"];
    assert_eq!(host["sound_words"], "Starting…", "{host}");
    assert_eq!(host["line"], "Den \u{b7} Starting…");
    assert_eq!(host["playing_on"]["about"], "Starting…");
    assert_eq!(out.snapshot["remote_facts"]["list"], "album:al-north");
    // A page's Pause painted for another device has lapsed; painted for the host, it goes.
    let view = out.snapshot["remote"]["handle"].as_u64();
    let press = |device: u64| serde_json::from_value::<Event>(json!({"host_control": {
        "device": device, "view": view, "action": {"transport": {"play": false}}, "list": "album:al-north",
    }})).unwrap();
    let elsewhere = rig.turn(250, press(3), stopped(), &no_command, &|| None);
    assert!(elsewhere.effects.iter().any(|effect| effect["app_transport"] == "list_lapsed"), "{:?}", elsewhere.effects);
    let here = rig.turn(260, press(rig.den.device.get()), stopped(), &no_command, &|| None);
    assert!(here.effects.iter().all(|effect| effect["app_transport"] != "list_lapsed"), "{:?}", here.effects);

    assert!(crate::client::link_socket_lost(rig.machine, LINE, 300));
    test_push_ingress(rig.machine, Ingress::Cancel { line: LINE });
    let held = rig.turn(800, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(held.snapshot["host"]["shown"]["held"]["device"], rig.den.device.get());
    assert_eq!(held.snapshot["host"]["sound_words"], "");
    assert!(!held.snapshot["host"]["line"].as_str().unwrap_or_default().contains("Starting"));
    assert!(held.snapshot["remote_facts"].is_null(), "{}", held.snapshot["remote_facts"]);
}

#[test]
fn a_one_host_start_from_a_page_carries_its_list_as_play_this() {
    let mut applied = facts(1, "playing", "al-north");
    applied["mask"] = 102.into();
    let (mut rig, out) = followed_den(applied);
    let row = out.snapshot["selected_row"].as_u64().expect("the followed host's row");
    let play = serde_json::from_value::<Event>(json!({"play": {
        "row": row, "songs": [SONG], "start": 0, "context": "North", "list": "album:al-north",
    }})).unwrap();
    let started = rig.turn(400, play, stopped(), &no_command, &|| None);
    let sent = sends(&started).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { command: Command::PlayThis(_), .. }, _))))
        .unwrap_or_else(|| panic!("expected play_this: {:?}", started.effects));
    assert_eq!(body(&sent.payload)["with"]["list"], json!({"kind": "album", "id": "al-north"}), "{}", body(&sent.payload));
}

// ---- P64 read round: what core says is current, and a waiting press, are what is painted ----

/// Den's state for its next song B ("Harbour Road"), a newer player version than Full A's.
fn harbour(rig: &Rig) -> LiveState {
    live_state! {
        speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 2, minute: 1 }, queue_number: 10 },
        busy: false, playing: true, title: "Harbour Road".into(), artist: "Fable".into(),
        steering: String::new(), can_set_volume: true, full: None, queue: None,
        can_start: None, intends: None, applied: None,
    }
}

fn harbour_facts(notice: bool) -> Value {
    let mut applied = json!({"mask": 119, "sample": 2, "state_sample": 2, "song": "song-201", "sound": "starting",
        "position_ms": 0, "list": {"kind": "album", "id": "al-harbour"}, "muted": false});
    if notice {
        applied["sound_notice"] = true.into();
    }
    applied
}

/// Ruling 2, transition first (core's own order in `player_facts_tests`): with Full A still in
/// place, a sound notice for B, or an ordinary Brief for B, moves core's display on. The players
/// paint B, its cover's song and Starting at once, with the actions that need a Full fenced.
#[test]
fn a_notice_or_brief_for_the_next_song_is_painted_before_its_full() {
    for notice in [true, false] {
        let (mut rig, row, before) = steered_den(facts(1, "playing", "al-north"));
        assert_eq!(before.snapshot["remote"]["view"]["player"]["full"]["now"]["title"], "North Arcade");
        assert!(before.snapshot["remote_preview"].is_null());
        let b = harbour(&rig);
        rig.dispatch(PeerKind::State, Nonce::from_bytes([61; 16]), None, measured(&b, harbour_facts(notice)));
        let out = rig.turn(1_200, Event::Ingress, stopped(), &no_command, &|| None);
        let snapshot = &out.snapshot;
        assert_eq!(snapshot["remote_preview"]["title"], "Harbour Road", "notice {notice}: {snapshot}");
        assert_eq!(snapshot["remote_preview"]["artist"], "Fable");
        assert_eq!(snapshot["remote_facts"]["song"], "song-201", "notice {notice}: the cover is B's");
        assert_eq!(snapshot["remote_facts"]["words"], "Starting…", "notice {notice}");
        assert_eq!(snapshot["remote_summary"]["playing"], true);
        assert_eq!(selected_row(&out, row)["row"]["about"], "Starting… · Harbour Road");
        // B's Full has not come: nothing of B is drawn from a Full, so the row and queue actions
        // that need one stay fenced (a notice leaves A's Full in place; a Brief leaves none).
        let full = &snapshot["remote"]["view"]["player"]["full"]["now"]["title"];
        assert!(full.is_null() || full == "North Arcade", "notice {notice}: {}", snapshot["remote"]);
    }
}

/// The same in one-host mode, and a Pause pressed on that painting goes to core's
/// summary-bound entry rather than being refused for want of a Full.
#[test]
fn a_followed_hosts_next_song_is_painted_before_its_full_and_its_pause_is_taken() {
    let mut applied = facts(1, "playing", "al-north");
    applied["mask"] = 102.into();
    let (mut rig, before) = followed_den(applied);
    assert_eq!(before.snapshot["remote_preview"]["title"], "North Arcade", "core's summary of A");
    let b = harbour(&rig);
    let mut notice = harbour_facts(true);
    notice["mask"] = 102.into();
    rig.dispatch(PeerKind::State, Nonce::from_bytes([62; 16]), None, measured(&b, notice));
    let out = rig.turn(300, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(out.snapshot["remote_preview"]["title"], "Harbour Road", "{}", out.snapshot);
    assert_eq!(out.snapshot["host"]["sound_words"], "Starting…");
    let pause = serde_json::from_value::<Event>(json!({"host_control": {
        "device": rig.den.device.get(), "action": {"transport": {"play": false}},
        "summary": out.snapshot["remote_summary"]["handle"],
    }})).unwrap();
    let pressed = rig.turn(320, pause, stopped(), &no_command, &|| None);
    assert!(pressed.effects.iter().all(|effect| effect["say"] != words::STEERING_VIEW_CHANGED), "{:?}", pressed.effects);
}

/// Ruling 3 on C50: while a press waits for its answer, its projection wins over sound
/// measured before it, on the players, the Devices row and Connect; from 300 ms after the press
/// core's "Waiting for the device…" takes the sound words' line and the row (`shown.words`).
/// After the answer, newer readings are painted again. A press staged behind it is the same.
#[test]
fn a_waiting_press_is_shown_over_sound_measured_before_it_until_its_answer() {
    let (mut rig, row, before) = steered_den(facts(1, "buffering", "al-north"));
    assert_eq!(before.snapshot["remote_facts"]["words"], "Buffering…");
    let view = before.snapshot["remote"]["handle"].as_u64().unwrap();
    let press = |play: bool| serde_json::from_value::<Event>(json!({"steer_control": {
        "row": row, "view": view, "action": {"transport": {"play": play}},
    }})).unwrap();
    let waiting = |out: &Output, playing: bool, cue: bool| {
        let snapshot = &out.snapshot;
        let words = if cue { "Waiting for the device\u{2026}" } else { "" };
        assert_eq!(snapshot["remote"]["view"]["pending"], true, "{snapshot}");
        assert_eq!(snapshot["remote"]["view"]["player"]["playing"], playing, "the projection");
        assert_eq!(snapshot["shown"], json!({"playing": playing, "waiting": true, "words": words}), "{snapshot}");
        assert!(snapshot["remote"].get("play_wanted").is_none(), "{}", snapshot["remote"]);
        assert!(snapshot["remote_facts"]["play_wanted"].is_null());
        assert_eq!(snapshot["remote_facts"]["words"], words);
        assert_eq!(snapshot["steering_status"], words);
        let about = selected_row(out, row)["row"]["about"].clone();
        let press = if playing { "Playing North Arcade" } else { "Paused on North Arcade" };
        assert_eq!(about, if cue { words } else { press }, "the row says the press");
    };
    let paused = rig.turn(1_100, press(false), stopped(), &no_command, &|| None);
    let ask = sends(&paused).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { command: Command::Pause, .. }, _))))
        .expect("the Pause is sent");
    waiting(&paused, false, false);
    waiting(&rig.turn(1_399, Event::Tick, stopped(), &no_command, &|| None), false, false);
    // Core's cue, 300 ms after the press, and the bridge is woken for it.
    assert!(paused.next_ms.is_some_and(|at| at <= 1_400), "woken for the cue: {:?}", paused.next_ms);
    waiting(&rig.turn(1_400, Event::Tick, stopped(), &no_command, &|| None), false, true);
    // A Play pressed behind it is staged; its own projection is shown, still over the words.
    let played = rig.turn(1_450, press(true), stopped(), &no_command, &|| None);
    waiting(&played, true, true);
    // The Pause is carried out (an exact reply: C50's evidence for the press behind it); the
    // staged Play then goes, against the version the Pause reached, and is carried out too.
    let mut den = harbour(&rig);
    den.against = Against { at: At { generation: 2, minute: 1 }, queue_number: 9 };
    (den.title, den.playing) = ("North Arcade".into(), false);
    rig.dispatch(PeerKind::Answer, ask.nonce, ask.number, exact_reply(&den));
    let mut outs = vec![rig.turn(1_600, Event::Ingress, stopped(), &no_command, &|| None)];
    for at in [1_650, 1_700] {
        let looks: Vec<_> = sends(outs.last().unwrap()).filter(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(_), _)))).collect();
        for look in looks {
            let mut full = den.clone();
            full.full = Some(Full { volume: 0.8, ..state(9, 1.0, false, false, false).full });
            rig.dispatch(PeerKind::Answer, look.nonce, look.number, measured(&full, facts(2, "paused", "al-north")));
        }
        outs.push(rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None));
    }
    let staged: Vec<_> = sends(&played).chain(outs.iter().flat_map(sends))
        .filter_map(|frame| match LiveAsk::read(&frame.payload) {
            Some((LiveAsk::Do { command: Command::Play, against }, _)) => Some((frame, against)),
            _ => None,
        }).collect();
    assert_eq!(staged.len(), 1, "{:?}", outs.iter().map(|out| &out.effects).collect::<Vec<_>>());
    assert_eq!(staged[0].1, den.against, "the Play goes against what the Pause reached");
    den.against = Against { at: At { generation: 3, minute: 1 }, queue_number: 9 };
    den.playing = true;
    rig.dispatch(PeerKind::Answer, staged[0].0.nonce, staged[0].0.number, exact_reply(&den));
    let play_answered = rig.turn(1_750, Event::Ingress, stopped(), &no_command, &|| None);
    // Both answered, a newer reading of the player is painted: Den's Full, asked for or told.
    let mut told = den.clone();
    told.full = Some(Full { volume: 0.8, ..state(9, 1.0, true, true, true).full });
    match sends(&play_answered).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))) {
        Some(look) => rig.dispatch(PeerKind::Answer, look.nonce, look.number, measured(&told, facts(3, "stalled", "al-north"))),
        None => rig.dispatch(PeerKind::State, Nonce::from_bytes([67; 16]), None, measured(&told, facts(3, "stalled", "al-north"))),
    }
    let settled = rig.turn(1_900, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(settled.snapshot["remote"]["view"]["pending"], false, "{}", settled.snapshot["remote"]);
    assert_eq!(settled.snapshot["remote_facts"]["words"], "Playback stalled", "{}", settled.snapshot);
    assert_eq!(selected_row(&settled, row)["row"]["about"], "Playback stalled \u{b7} North Arcade");
}

// ---- P64 closing round: what a press quotes, how it ends, and one projection ----

/// Den's state for a song after B ("Cedar Lane"), same queue, a newer generation.
fn cedar(rig: &Rig, full: bool) -> LiveState {
    let mut state = harbour(rig);
    state.against = Against { at: At { generation: 3, minute: 1 }, queue_number: 10 };
    state.title = "Cedar Lane".into();
    if full {
        state.full = Some(Full {
            now: Some(Entry { id: "song-301".into(), title: "Cedar Lane".into(), duration: 200, ..Default::default() }),
            volume: 0.8, ..Default::default()
        });
    }
    state
}

fn cedar_facts(sample: u64) -> Value {
    json!({"mask": 102, "sample": sample, "state_sample": sample, "song": "song-301", "sound": "starting",
        "position_ms": 0, "list": {"kind": "album", "id": "al-harbour"}, "muted": false, "sound_notice": true})
}

/// The followed host painted from core's summary of B ("Harbour Road"); its summary's handle.
fn followed_on_harbour() -> (Rig, Output, u64) {
    let mut applied = facts(1, "playing", "al-north");
    applied["mask"] = 102.into();
    let (mut rig, _) = followed_den(applied);
    let b = harbour(&rig);
    let mut notice = harbour_facts(true);
    notice["mask"] = 102.into();
    rig.dispatch(PeerKind::State, Nonce::from_bytes([62; 16]), None, measured(&b, notice));
    let out = rig.turn(300, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(out.snapshot["remote_preview"]["title"], "Harbour Road", "{}", out.snapshot);
    let handle = out.snapshot["remote_summary"]["handle"].as_u64().expect("the painted summary's handle");
    (rig, out, handle)
}

fn host_next(device: u64, summary: Option<u64>) -> Event {
    serde_json::from_value(json!({"host_control": {"device": device, "action": {"transport": "next"}, "summary": summary}})).unwrap()
}

/// Every notice an output says: plain ones and core's scoped refusals (both reach the person).
fn said(out: &Output) -> Vec<String> {
    out.effects.iter().filter_map(|effect| effect["say"].as_str().or_else(|| effect["scoped_refusal"]["say"].as_str())
        .filter(|words| !words.is_empty()).map(str::to_owned)).collect()
}

fn nexts<'a>(outs: impl IntoIterator<Item = &'a Output>) -> usize {
    outs.into_iter().flat_map(sends)
        .filter(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { command: Command::Next, .. }, _)))).count()
}

/// Rule A: a Next begun on B and taken after the summary became C is guarded by B, the song
/// that surface painted, not by the bridge's latest summary. Core refuses it in words (on C50
/// at once, from C's song id; else when C's Full arrives) and nothing is skipped.
#[test]
fn a_press_quotes_the_summary_painted_when_its_gesture_began() {
    let (mut rig, _, on_b) = followed_on_harbour();
    let c = cedar(&rig, false);
    rig.dispatch(PeerKind::State, Nonce::from_bytes([64; 16]), None, measured(&c, cedar_facts(3)));
    let moved = rig.turn(400, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(moved.snapshot["remote_preview"]["title"], "Cedar Lane", "{}", moved.snapshot);
    assert_ne!(moved.snapshot["remote_summary"]["handle"].as_u64(), Some(on_b));
    let den = rig.den.device.get();
    let pressed = rig.turn(450, host_next(den, Some(on_b)), stopped(), &no_command, &|| None);
    let tick = rig.turn(500, Event::Tick, stopped(), &no_command, &|| None);
    if let Some(look) = sends(&pressed).chain(sends(&tick))
        .find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _))))
    {
        rig.dispatch(PeerKind::Answer, look.nonce, look.number, measured(&cedar(&rig, true), cedar_facts(4)));
    }
    let answered = rig.turn(600, Event::Ingress, stopped(), &no_command, &|| None);
    let after = rig.turn(700, Event::Tick, stopped(), &no_command, &|| None);
    assert_eq!(nexts([&pressed, &tick, &answered, &after]), 0, "C was skipped: {:?}", answered.effects);
    let words: Vec<String> = [&pressed, &tick, &answered, &after].into_iter().flat_map(said).collect();
    assert!(words.iter().any(|w| w.contains("Den") && (w.contains("which song") || w.contains("changed"))), "{words:?}");
    assert_eq!(words.len(), 1, "one voice: {words:?}");
    // A press that quotes nothing painted aims at nothing: it is refused, not filled in.
    let bare = rig.turn(800, host_next(den, None), stopped(), &no_command, &|| None);
    assert!(said(&bare).iter().any(|w| w == words::STEERING_VIEW_CHANGED), "{:?}", bare.effects);
    assert_eq!(nexts([&bare]), 0);
}

/// Rule B: a summary-bound Next whose Full never comes expires in core unannounced; the phone
/// says so in words, once. (Answered in time, it says nothing of the kind.)
#[test]
fn a_summary_bound_press_that_expires_unannounced_ends_in_words() {
    let (mut rig, _, on_b) = followed_on_harbour();
    let den = rig.den.device.get();
    let mut outs = vec![rig.turn(450, host_next(den, Some(on_b)), stopped(), &no_command, &|| None)];
    for at in [1_000, 6_000, 12_600, 20_000, 31_000, 44_000] {
        outs.push(rig.turn(at, Event::Tick, stopped(), &no_command, &|| None));
    }
    assert_eq!(nexts(&outs), 0);
    let words: Vec<String> = outs.iter().flat_map(said).collect();
    let ended: Vec<_> = words.iter().filter(|w| w.starts_with("Next wasn\u{2019}t sent")).collect();
    assert_eq!(ended.len(), 1, "{words:?}");
    assert!(ended[0].contains("timed out"), "{ended:?}");
}

/// Rule C: one projection for every surface, one-host too. A Pause waiting on a slow answer
/// is what the host's Devices row says, not the Buffering measured before it; from 300 ms,
/// core's waiting cue on the host's line and row (C50).
#[test]
fn a_followed_hosts_row_says_the_waiting_press_not_the_old_sound() {
    let mut applied = facts(1, "buffering", "al-north");
    applied["mask"] = 102.into();
    let (mut rig, out) = followed_den(applied);
    assert_eq!(out.snapshot["host"]["sound_words"], "Buffering…", "{}", out.snapshot["host"]);
    assert!(out.snapshot["host"]["playing_on"]["about"].as_str().unwrap_or_default().contains("Buffering"));
    let view = out.snapshot["remote"]["handle"].as_u64();
    let pause = serde_json::from_value::<Event>(json!({"host_control": {
        "device": rig.den.device.get(), "view": view, "action": {"transport": {"play": false}},
    }})).unwrap();
    for (at, event, cue) in [(250, pause, false), (549, Event::Tick, false), (550, Event::Tick, true)] {
        let waiting = rig.turn(at, event, stopped(), &no_command, &|| None);
        let host = &waiting.snapshot["host"];
        let words = if cue { "Waiting for the device\u{2026}" } else { "" };
        // (P70 closing round: through core's host entry, as on Windows, the Pause first looks at
        // Den, so core's view has no command in flight yet; what every surface draws is `shown`.)
        assert_eq!(waiting.snapshot["shown"], json!({"playing": false, "waiting": true, "words": words}), "{}", waiting.snapshot);
        assert_eq!(host["sound_words"], words, "{host}");
        assert_eq!(host["playing_on"]["about"], if cue { words } else { "Paused on North Arcade" }, "{host}");
        assert!(!host["line"].as_str().unwrap_or_default().contains("Buffering"), "{host}");
        assert_eq!(waiting.snapshot["remote_facts"]["words"], words);
        if !cue {
            assert!(waiting.next_ms.is_some_and(|next| next <= 550), "woken for the cue: {:?}", waiting.next_ms);
        }
    }
}

/// P68 across a press: a real waiting Pause is held while the playback service is gone (the
/// turns hand the bridge no player), its answer and the Full it owes arrive meanwhile, and a
/// new service attaches. The press is settled once, nothing is applied to either port, and the
/// resumed surface paints the answered player with its own words, not the old ones.
#[test]
fn a_waiting_press_is_settled_across_the_service_going_and_coming_back() {
    let mut applied = facts(1, "buffering", "al-north");
    applied["mask"] = 102.into();
    let (mut rig, out) = followed_den(applied);
    let view = out.snapshot["remote"]["handle"].as_u64();
    let den = rig.den.device.get();
    let pause = serde_json::from_value::<Event>(json!({"host_control": {
        "device": den, "view": view, "action": {"transport": {"play": false}},
    }})).unwrap();
    let pressed = rig.turn(250, pause, stopped(), &no_command, &|| None);
    // (Through core's host entry, as on Windows, the Pause first looks at Den; Den answers.)
    let pause_of = |out: &Output| sends(out).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { command: Command::Pause, .. }, _))));
    let ask = match pause_of(&pressed) {
        Some(ask) => ask,
        None => {
            let look = sends(&pressed).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(_), _))))
                .expect("the Pause is sent, or core looks first");
            let den_now = live_state! {
                speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 1, minute: 1 }, queue_number: 9 },
                busy: false, playing: true, title: "North Arcade".into(), artist: "Fable".into(),
                steering: String::new(), can_set_volume: true, full: Some(state(9, 1.0, true, true, true).full),
                queue: None, can_start: None, intends: None, applied: None,
            };
            let mut facts = facts(1, "buffering", "al-north");
            facts["mask"] = 102.into();
            rig.dispatch(PeerKind::Answer, look.nonce, look.number, measured(&den_now, facts));
            pause_of(&rig.turn(300, Event::Ingress, stopped(), &no_command, &|| None)).expect("the Pause is sent")
        }
    };
    // The service stops: no player is handed over (PhoneLink's empty player).
    let gone = rig.turn(400, Event::Ingress, PlayerState::default(), &no_command, &|| None);
    assert_eq!(gone.snapshot["remote"]["view"]["pending"], true, "the press is held: {}", gone.snapshot["remote"]);
    rig.dispatch(PeerKind::Answer, ask.nonce, ask.number, LiveAnswer::Changed.payload().unwrap());
    let answered = rig.turn(500, Event::Ingress, PlayerState::default(), &no_command, &|| None);
    let mut outs = vec![answered];
    let owed = sends(&outs[0]).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _))));
    if let Some(look) = owed {
        let paused = live_state! {
            speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 1, minute: 2 }, queue_number: 9 },
            busy: false, playing: false, title: "North Arcade".into(), artist: "Fable".into(),
            steering: String::new(), can_set_volume: true, full: Some(state(9, 1.0, false, false, false).full),
            queue: None, can_start: None, intends: None, applied: None,
        };
        let mut facts = facts(2, "paused", "al-north");
        facts["mask"] = 102.into();
        rig.dispatch(PeerKind::Answer, look.nonce, look.number, measured(&paused, facts));
        outs.push(rig.turn(600, Event::Ingress, PlayerState::default(), &no_command, &|| None));
    }
    // A new service attaches with its own (stopped) player.
    let resumed = rig.turn(900, Event::Ingress, stopped(), &no_command, &|| None);
    let snapshot = &resumed.snapshot;
    assert_eq!(snapshot["remote"]["view"]["pending"], false, "{}", snapshot["remote"]);
    assert_eq!(snapshot["remote"]["view"]["player"]["playing"], false, "{}", snapshot["remote"]);
    assert_eq!(snapshot["host"]["sound_words"], "", "{}", snapshot["host"]);
    assert!(!snapshot["host"]["playing_on"]["about"].as_str().unwrap_or_default().contains("Buffering"), "{}", snapshot["host"]);
    assert_ne!(snapshot["remote_summary"]["playing"], true, "{}", snapshot);
    assert_eq!(snapshot["remote_facts"]["play_wanted"], false, "{}", snapshot["remote_facts"]);
    outs.push(resumed);
    let pauses = outs.iter().flat_map(sends)
        .filter(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { command: Command::Pause, .. }, _)))).count();
    assert_eq!(pauses, 0, "the press was sent again");
}

// ---- P64 second closing round: a steered press keeps its summary; one decision per entry ----

/// B's own Playing report (a sound notice), ahead of any Full of B.
fn harbour_playing(rig: &Rig, mask: u64) -> Payload {
    let mut applied = harbour_facts(true);
    applied["mask"] = mask.into();
    applied["sound"] = "playing".into();
    applied["position_ms"] = 2_000.into();
    measured(&harbour(rig), applied)
}

/// What every surface must say about B once B is painted while a Pause pressed on A still waits:
/// B as reported (playing), the press's projection nowhere, and the row the same as the players.
fn b_drawn_as_reported(snapshot: &Value, about: &Value) {
    assert_eq!(snapshot["remote_preview"]["title"], "Harbour Road", "{snapshot}");
    assert_eq!(snapshot["remote"]["view"]["pending"], true, "the Pause still waits on A: {}", snapshot["remote"]);
    assert_eq!(about, "Playing Harbour Road", "the row draws B as reported: {snapshot}");
    assert_eq!(snapshot["shown"]["playing"], true, "the players draw B as reported: {snapshot}");
    // (C50: `waiting` is core's "a press on this device owes an outcome"; A's still does. It
    // holds no control and draws nothing of A's press on B; its words come only from core.)
    assert_eq!(snapshot["shown"]["waiting"], true, "A's press still owes its outcome: {snapshot}");
    assert_eq!(snapshot["shown"]["words"], "", "{snapshot}");
}

/// Rule C (second closing round): a projection belongs to the song the press was made on.
/// Pause pressed on A waits; Den starts B and B's Playing report arrives before a Full for B.
/// B is drawn from what was reported about it: the players' one decision (`shown`) and the
/// Devices row (steer) or the host's row (one-host) both say B is playing, never "Paused on B".
#[test]
fn a_waiting_pause_on_one_song_is_never_drawn_on_the_next() {
    // Steer mode.
    let (mut rig, row, before) = steered_den(facts(1, "buffering", "al-north"));
    let view = before.snapshot["remote"]["handle"].as_u64().unwrap();
    let pause = serde_json::from_value::<Event>(json!({"steer_control": {
        "row": row, "view": view, "action": {"transport": {"play": false}},
    }})).unwrap();
    let paused = rig.turn(1_100, pause, stopped(), &no_command, &|| None);
    assert_eq!(selected_row(&paused, row)["row"]["about"], "Paused on North Arcade");
    rig.dispatch(PeerKind::State, Nonce::from_bytes([63; 16]), None, harbour_playing(&rig, 119));
    let moved = rig.turn(1_200, Event::Ingress, stopped(), &no_command, &|| None);
    b_drawn_as_reported(&moved.snapshot, &selected_row(&moved, row)["row"]["about"]);
    // While A was painted, its Pause was projected and waiting (the same one decision).
    assert_eq!(paused.snapshot["shown"], json!({"playing": false, "waiting": true, "words": ""}), "{}", paused.snapshot);
}

/// Rule C, one-host mode: the same sequence, with the host's row.
#[test]
fn a_waiting_pause_on_one_song_is_never_drawn_on_the_next_one_host() {
    let mut applied = facts(1, "buffering", "al-north");
    applied["mask"] = 102.into();
    let (mut rig, out) = followed_den(applied);
    let pause = serde_json::from_value::<Event>(json!({"host_control": {
        "device": rig.den.device.get(), "view": out.snapshot["remote"]["handle"], "action": {"transport": {"play": false}},
    }})).unwrap();
    let paused = rig.turn(250, pause, stopped(), &no_command, &|| None);
    assert_eq!(paused.snapshot["host"]["playing_on"]["about"], "Paused on North Arcade");
    rig.dispatch(PeerKind::State, Nonce::from_bytes([63; 16]), None, harbour_playing(&rig, 102));
    let moved = rig.turn(300, Event::Ingress, stopped(), &no_command, &|| None);
    // (P70 closing round: through core's host entry the Pause first looks at Den, so B can come
    // before it is sent; core then never sends it onto B. Either way B is drawn as reported.)
    let snapshot = &moved.snapshot;
    assert_eq!(snapshot["remote_preview"]["title"], "Harbour Road", "{snapshot}");
    assert_eq!(snapshot["host"]["playing_on"]["about"], "Playing Harbour Road", "{snapshot}");
    assert_eq!(snapshot["shown"]["playing"], true, "{snapshot}");
    assert_eq!(snapshot["shown"]["words"], "", "{snapshot}");
    assert_eq!(paused.snapshot["shown"], json!({"playing": false, "waiting": true, "words": ""}), "{}", paused.snapshot);
    assert!(sends(&moved).all(|f| !matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { command: Command::Pause, .. }, _)))),
        "the Pause made on A went onto B");
}

/// Rule A in steer mode, on C50: a Next begun on core's summary of B carries that summary to
/// core's summary-bound entry (`press_on_summary`). It is never a bare row the steer path would
/// aim at whatever is current: towards a PC with no Full of B, core first asks for B's Full and
/// then sends the Next against B; aimed at B once Den has moved on to C, it is refused in words
/// and nothing is sent.
#[test]
fn a_steered_press_begun_on_a_summary_carries_it_and_is_never_a_bare_row() {
    let start = || {
        let (mut rig, row, _) = steered_den(facts(1, "playing", "al-north"));
        rig.dispatch(PeerKind::State, Nonce::from_bytes([64; 16]), None, harbour_playing(&rig, 119));
        let painted = rig.turn(1_200, Event::Ingress, stopped(), &no_command, &|| None);
        assert_eq!(painted.snapshot["remote_preview"]["title"], "Harbour Road", "{}", painted.snapshot);
        let on_b = painted.snapshot["remote_summary"]["handle"].as_u64().expect("B's summary");
        (rig, row, on_b)
    };
    let next = |row: u64, summary: u64| serde_json::from_value::<Event>(json!({"steer_control": {
        "row": row, "action": {"transport": "next"}, "summary": summary,
    }})).unwrap();
    // On B, with no Full of B yet: core asks for it, then the Next goes, against B.
    let (mut rig, row, on_b) = start();
    let pressed = rig.turn(1_250, next(row, on_b), stopped(), &no_command, &|| None);
    assert!(said(&pressed).is_empty(), "{:?}", pressed.effects);
    assert_eq!(nexts([&pressed]), 0, "a Next went before B's Full: {:?}", pressed.effects);
    let tick = rig.turn(1_300, Event::Tick, stopped(), &no_command, &|| None);
    let look = sends(&pressed).chain(sends(&tick)).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _))))
        .unwrap_or_else(|| panic!("B's Full is asked for: {:?} {:?}", pressed.effects, tick.effects));
    let mut b = harbour(&rig);
    b.full = Some(Full {
        now: Some(Entry { id: "song-201".into(), title: "Harbour Road".into(), duration: 200, ..Default::default() }),
        volume: 0.8, ..Default::default()
    });
    let mut facts_b = harbour_facts(false);
    facts_b["sound"] = "playing".into();
    rig.dispatch(PeerKind::Answer, look.nonce, look.number, measured(&b, facts_b));
    let full_in = rig.turn(1_350, Event::Ingress, stopped(), &no_command, &|| None);
    let after = rig.turn(1_400, Event::Tick, stopped(), &no_command, &|| None);
    let sent: Vec<_> = sends(&full_in).chain(sends(&after)).filter_map(|f| match LiveAsk::read(&f.payload) {
        Some((LiveAsk::Do { command: Command::Next, against }, _)) => Some(against),
        _ => None,
    }).collect();
    assert_eq!(sent, vec![harbour(&rig).against], "one Next, against B: {:?} {:?}", full_in.effects, after.effects);
    // On B, taken after Den moved on to C: refused in words, nothing sent.
    let (mut rig, row, on_b) = start();
    let mut c = cedar(&rig, false);
    c.playing = true;
    let mut on_c = cedar_facts(3);
    on_c["mask"] = 119.into();
    rig.dispatch(PeerKind::State, Nonce::from_bytes([65; 16]), None, measured(&c, on_c));
    let moved = rig.turn(1_300, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(moved.snapshot["remote_preview"]["title"], "Cedar Lane", "{}", moved.snapshot);
    let late = rig.turn(1_350, next(row, on_b), stopped(), &no_command, &|| None);
    let tick = rig.turn(1_400, Event::Tick, stopped(), &no_command, &|| None);
    assert_eq!(nexts([&late, &tick]), 0, "C was skipped: {:?}", late.effects);
    let words: Vec<_> = [&late, &tick].into_iter().flat_map(said).collect();
    assert_eq!(words.len(), 1, "one voice: {words:?}");
    assert!(words[0].contains("Den"), "{words:?}");
}

// ---- P70: a press on another device, from tap to outcome (core's C50) ----

const P70_SONGS: [(&str, &str); 4] = [("song-184", "North Arcade"), ("song-201", "Harbour Road"),
    ("song-301", "Cedar Lane"), ("song-401", "Delta Pier")];

/// Den as it is at `generation` of queue 9, on the song at `at`.
fn den_at(rig: &Rig, generation: u64, at: usize, playing: bool, full: bool) -> LiveState {
    den_in(rig, (generation, 9), at, playing, full)
}

/// Den at a version (generation, queue number), on the song at `at`; with `full`, its Full.
fn den_in(rig: &Rig, (generation, queue): (u64, u64), at: usize, playing: bool, full: bool) -> LiveState {
    let (id, title) = P70_SONGS[at];
    live_state! {
        speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation, minute: 1 }, queue_number: queue },
        busy: false, playing: playing, title: title.into(), artist: "Fable".into(), steering: String::new(), can_set_volume: true,
        full: full.then(|| Full {
            position: 1.0, volume: 0.8,
            now: Some(Entry { id: id.into(), title: title.into(), duration: 230, ..Default::default() }),
            queue: P70_SONGS[at + 1..].iter().map(|(id, title)| Entry { id: (*id).into(), title: (*title).into(), duration: 200, ..Default::default() }).collect(),
            ..Default::default()
        }),
        queue: None, can_start: None, intends: None, applied: None,
    }
}

/// An exact reply (C50's evidence for the press behind it): carried out, with Den's state after it.
fn exact_reply(state: &LiveState) -> Payload {
    let value: Value = serde_json::from_slice(state.payload().unwrap().bytes()).unwrap();
    Payload::read(&serde_json::to_vec(&json!({"changed": true, "state": value})).unwrap()).unwrap()
}

/// What Den did, and what the phone said, when the person made `presses` one after another on
/// A's painted Full (each before any answer), and Den carried each command out as it came (or
/// answered as `answer` says), moving on as a PC does: one generation per change.
fn presses_in_a_row(presses: &[Value], refuse_first: bool) -> (Vec<(Command, Against)>, Vec<String>, LiveState) {
    let (mut rig, row, _, offer) = volume_rig();
    let den = den_at(&rig, 1, 0, true, true);
    rig.dispatch(PeerKind::Answer, offer.nonce, offer.number, measured(&den, facts(1, "playing", "al-north")));
    let out = rig.turn(1_075, Event::Ingress, stopped(), &no_command, &|| None);
    let view = out.snapshot["remote"]["handle"].as_u64().expect("A's Full is painted");
    let mut outs = Vec::new();
    for (i, action) in presses.iter().enumerate() {
        let press = serde_json::from_value::<Event>(json!({"steer_control": {"row": row, "view": view, "action": {"transport": action}}})).unwrap();
        outs.push(rig.turn(1_100 + 10 * i as u64, press, stopped(), &no_command, &|| None));
    }
    let doing = |out: &Output| sends(out).filter(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { .. }, _)))).count();
    assert_eq!(outs.iter().map(doing).sum::<usize>(), 1, "only the first press is in flight: {:?}", outs.iter().map(|o| &o.effects).collect::<Vec<_>>());
    answer_as_den(&mut rig, &outs, (1, 9), 0, den, 1_200, refuse_first)
}

/// Den answering what the phone sends, from `outs` on: a look with its Full, each command
/// carried out with an exact reply (one generation per change), or the first refused.
fn answer_as_den(rig: &mut Rig, outs: &[Output], (mut generation, queue_number): (u64, u64), mut song: usize,
    mut den: LiveState, mut at: u64, refuse_first: bool) -> (Vec<(Command, Against)>, Vec<String>, LiveState)
{
    let mut queue: VecDeque<ToPeer> = outs.iter().flat_map(sends).collect();
    let mut words: Vec<String> = outs.iter().flat_map(said).collect();
    let mut done = Vec::new();
    for _ in 0..24 {
        let Some(frame) = queue.pop_front() else {
            let out = rig.turn(at, Event::Tick, stopped(), &no_command, &|| None);
            at += 50;
            words.extend(said(&out));
            queue.extend(sends(&out));
            continue;
        };
        eprintln!("den at {at}: {:?}", LiveAsk::read(&frame.payload).map(|(ask, _)| ask));
        match LiveAsk::read(&frame.payload) {
            Some((LiveAsk::Do { command, against }, _)) => {
                let refused = refuse_first && done.is_empty();
                done.push((command.clone(), against));
                if refused {
                    rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, LiveAnswer::Refused(Why::Changed).payload().unwrap());
                } else {
                    generation += 1;
                    let playing = match &command {
                        Command::Next => { song += 1; den.playing }
                        Command::Previous => { song = song.saturating_sub(1); den.playing }
                        Command::Pause => false,
                        Command::Play => true,
                        Command::Jump { id, .. } => { song = P70_SONGS.iter().position(|(song, _)| song == id).unwrap(); true }
                        other => panic!("{other:?}"),
                    };
                    den = den_in(rig, (generation, queue_number), song, playing, false);
                    rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, exact_reply(&den));
                }
            }
            Some((LiveAsk::Look(_), _)) => {
                let full = den_in(rig, (generation, queue_number), song, den.playing, true);
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, full.payload().unwrap());
            }
            _ => continue,
        }
        let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
        at += 50;
        words.extend(said(&out));
        queue.extend(sends(&out));
    }
    (done, words, den)
}

/// Item 3: presses in a row work. Next, Next skips two songs, each Next sent against the song
/// the one before reached, and nothing is said.
#[test]
fn two_nexts_in_a_row_skip_two_songs() {
    let (done, words, den) = presses_in_a_row(&[json!("next"), json!("next")], false);
    let at = |generation| Against { at: At { generation, minute: 1 }, queue_number: 9 };
    assert_eq!(done, vec![(Command::Next, at(1)), (Command::Next, at(2))], "{words:?}");
    assert_eq!(den.title, "Cedar Lane");
    assert!(words.is_empty(), "{words:?}");
}

/// Item 3, begun on core's summary (steer and one-host): B painted from a report, no Full of B.
/// Next, Next pressed on that paint skip two songs, the second against the version the first
/// reached (core chains it), and nothing is said. Before C50 the steered press was refused for
/// want of B's Full, and the second one-host Next was refused as an older view.
#[test]
fn two_nexts_in_a_row_on_a_summary_skip_two_songs() {
    let at = |generation| Against { at: At { generation, minute: 1 }, queue_number: 10 };
    // Steer.
    let (mut rig, row, _) = steered_den(facts(1, "playing", "al-north"));
    rig.dispatch(PeerKind::State, Nonce::from_bytes([64; 16]), None, harbour_playing(&rig, 119));
    let painted = rig.turn(1_200, Event::Ingress, stopped(), &no_command, &|| None);
    let on_b = painted.snapshot["remote_summary"]["handle"].as_u64().expect("B's summary");
    let next = || serde_json::from_value::<Event>(json!({"steer_control": {"row": row, "action": {"transport": "next"}, "summary": on_b}})).unwrap();
    let outs = [rig.turn(1_250, next(), stopped(), &no_command, &|| None), rig.turn(1_260, next(), stopped(), &no_command, &|| None)];
    let den = den_in(&rig, (2, 10), 1, true, false);
    let (done, words, den) = answer_as_den(&mut rig, &outs, (2, 10), 1, den, 1_300, false);
    assert_eq!(done, vec![(Command::Next, at(2)), (Command::Next, at(3))], "steer: {words:?}");
    assert_eq!(den.title, "Delta Pier");
    assert!(words.is_empty(), "steer: {words:?}");
    // One-host.
    let (mut rig, _, on_b) = followed_on_harbour();
    let device = rig.den.device.get();
    let outs = [rig.turn(450, host_next(device, Some(on_b)), stopped(), &no_command, &|| None),
        rig.turn(460, host_next(device, Some(on_b)), stopped(), &no_command, &|| None)];
    let den = den_in(&rig, (2, 10), 1, true, false);
    let (done, words, den) = answer_as_den(&mut rig, &outs, (2, 10), 1, den, 500, false);
    assert_eq!(done.iter().map(|(command, _)| command.clone()).collect::<Vec<_>>(), vec![Command::Next, Command::Next], "one-host: {words:?}");
    assert_eq!(done[1].1, at(3), "one-host: the second Next goes against what the first reached");
    assert_eq!(den.title, "Delta Pier");
    assert!(words.is_empty(), "one-host: {words:?}");
}

/// Item 3: Next then Pause pauses the next song.
#[test]
fn next_then_pause_pauses_the_next_song() {
    let (done, words, den) = presses_in_a_row(&[json!("next"), json!({"play": false})], false);
    let at = |generation| Against { at: At { generation, minute: 1 }, queue_number: 9 };
    assert_eq!(done, vec![(Command::Next, at(1)), (Command::Pause, at(2))], "{words:?}");
    assert_eq!((den.title.as_str(), den.playing), ("Harbour Road", false));
    assert!(words.is_empty(), "{words:?}");
}

/// Item 3 (rule 13): a queue row tapped behind a Pause that Den refuses still plays the row,
/// and the refusal is said once, by core.
#[test]
fn a_queue_row_tapped_behind_a_refused_pause_still_plays() {
    let (done, words, den) = presses_in_a_row(&[json!({"play": false}), json!({"jump": 1})], true);
    assert_eq!(done.iter().map(|(command, _)| command.clone()).collect::<Vec<_>>(),
        vec![Command::Pause, Command::Jump { at: 1, id: "song-301".into() }], "{words:?}");
    assert_eq!((den.title.as_str(), den.playing), ("Cedar Lane", true));
    assert_eq!(words.len(), 1, "one voice for the refused Pause: {words:?}");
    assert!(words[0].contains("Den"), "{words:?}");
}

/// Item 2: one outcome for every press, from core. A press still waiting when the person lets
/// go of the device (Stop steering, or Link my devices switched off) ends quietly: letting go is
/// their own doing. Before C50's typed outcome the bridge said "Play wasn't sent to Den".
#[test]
fn letting_go_ends_a_waiting_press_without_words() {
    let (mut rig, row, before) = steered_den(facts(1, "playing", "al-north"));
    let view = before.snapshot["remote"]["handle"].as_u64().unwrap();
    let press = |play: bool| serde_json::from_value::<Event>(json!({"steer_control": {
        "row": row, "view": view, "action": {"transport": {"play": play}},
    }})).unwrap();
    let paused = rig.turn(1_100, press(false), stopped(), &no_command, &|| None);
    assert!(sends(&paused).any(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { command: Command::Pause, .. }, _)))));
    let staged = rig.turn(1_150, press(true), stopped(), &no_command, &|| None);
    assert!(said(&staged).is_empty(), "{:?}", staged.effects);
    let mut outs = vec![rig.turn(1_200, Event::Leave, stopped(), &no_command, &|| None)];
    for at in [1_300, 2_000, 13_000] {
        outs.push(rig.turn(at, Event::Tick, stopped(), &no_command, &|| None));
    }
    let words: Vec<String> = outs.iter().flat_map(said).collect();
    assert!(words.iter().all(|w| !w.contains("wasn\u{2019}t sent")), "{words:?}");
    assert_eq!(outs.iter().flat_map(sends).filter(|f| matches!(LiveAsk::read(&f.payload),
        Some((LiveAsk::Do { command: Command::Play, .. }, _)))).count(), 0, "the staged Play went after letting go");
}

/// Item 5: a Next held across a song change ends in the changed-song words when core can show
/// the song changed (B's id painted, C's id reported), in one voice.
#[test]
fn a_held_next_ends_in_the_changed_song_words_when_core_can_show_it() {
    let (mut rig, _, on_b) = followed_on_harbour();
    rig.dispatch(PeerKind::State, Nonce::from_bytes([66; 16]), None, measured(&cedar(&rig, false), cedar_facts(3)));
    rig.turn(400, Event::Ingress, stopped(), &no_command, &|| None);
    let den = rig.den.device.get();
    let mut outs = vec![rig.turn(450, host_next(den, Some(on_b)), stopped(), &no_command, &|| None)];
    for at in [500, 1_000, 13_000] {
        outs.push(rig.turn(at, Event::Tick, stopped(), &no_command, &|| None));
    }
    assert_eq!(nexts(&outs), 0);
    let words: Vec<String> = outs.iter().flat_map(said).collect();
    assert_eq!(words, vec!["The song on Den changed. Check what is playing there and try again.".to_owned()]);
}

// ---- P70 closing round: one-host presses on a painted Full go to core with what was seen ----

/// One-host: the phone follows Den, and Den's Full of A (P70's songs, generation 1 of queue 9,
/// A playing) is painted. The rig, Den's device and the painted view's handle.
fn followed_den_on_a() -> (Rig, u64, u64) {
    let mut rig = Rig::new(Some(7));
    let opened = den_hosts(&mut rig, 200);
    let full = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _))))
        .expect("the host's first Full is asked for");
    let mut applied = facts(1, "playing", "al-north");
    applied["mask"] = 102.into();
    rig.dispatch(PeerKind::Answer, full.nonce, full.number, measured(&den_at(&rig, 1, 0, true, true), applied));
    let painted = rig.turn(225, Event::Ingress, stopped(), &no_command, &|| None);
    let view = painted.snapshot["remote"]["handle"].as_u64().unwrap_or_else(|| panic!("A's Full is painted: {}", painted.snapshot));
    let device = rig.den.device.get();
    (rig, device, view)
}

fn host_press(device: u64, view: u64, action: Value) -> Event {
    serde_json::from_value(json!({"host_control": {"device": device, "view": view, "action": {"transport": action}}})).unwrap()
}

fn host_summary_press(device: u64, summary: u64, action: Value) -> Event {
    serde_json::from_value(json!({"host_control": {"device": device, "summary": summary, "action": {"transport": action}}})).unwrap()
}

fn commands(done: &[(Command, Against)]) -> Vec<Command> {
    done.iter().map(|(command, _)| command.clone()).collect()
}

/// One-host: `presses` made one after another on A's painted Full, each before any answer;
/// Den carries each out as it comes (or refuses the first).
fn host_presses_in_a_row(presses: &[Value], refuse_first: bool) -> (Vec<(Command, Against)>, Vec<String>, LiveState) {
    let (mut rig, device, view) = followed_den_on_a();
    let outs: Vec<Output> = presses.iter().enumerate()
        .map(|(i, action)| rig.turn(250 + 10 * i as u64, host_press(device, view, action.clone()), stopped(), &no_command, &|| None))
        .collect();
    let den = den_at(&rig, 1, 0, true, false);
    answer_as_den(&mut rig, &outs, (1, 9), 0, den, 300, refuse_first)
}

/// Ruling 1: one-host Next, Next on a painted Full skips two songs, the second against the
/// version the first reached (core chains it), and nothing is said.
#[test]
fn one_host_next_next_on_a_painted_full_skips_two_songs() {
    let (done, words, den) = host_presses_in_a_row(&[json!("next"), json!("next")], false);
    assert_eq!(commands(&done), vec![Command::Next, Command::Next], "{words:?}");
    assert_eq!(done[1].1.at.generation, 2, "the second Next goes against what the first reached: {done:?}");
    assert_eq!(den.title, "Cedar Lane");
    assert!(words.is_empty(), "{words:?}");
}

/// Ruling 1: one-host Next then Pause on a painted Full pauses the next song, in silence.
#[test]
fn one_host_next_then_pause_on_a_painted_full_pauses_the_next_song() {
    let (done, words, den) = host_presses_in_a_row(&[json!("next"), json!({"play": false})], false);
    assert_eq!(commands(&done), vec![Command::Next, Command::Pause], "{words:?}");
    assert_eq!((den.title.as_str(), den.playing), ("Harbour Road", false));
    assert!(words.is_empty(), "{words:?}");
}

/// Ruling 1: a one-host Next on a painted Full that a song change elsewhere has overtaken (the
/// finger was down while Den moved on to B) is refused by core, in core's words, and skips
/// nothing. Before, the bridge refused it in its own "older player view" words.
#[test]
fn one_host_held_next_on_a_painted_full_is_refused_in_cores_words() {
    let (mut rig, device, view) = followed_den_on_a();
    rig.dispatch(PeerKind::State, Nonce::from_bytes([66; 16]), None, harbour_playing(&rig, 102));
    let moved = rig.turn(300, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(moved.snapshot["remote_preview"]["title"], "Harbour Road", "{}", moved.snapshot);
    let mut outs = vec![rig.turn(350, host_press(device, view, json!("next")), stopped(), &no_command, &|| None)];
    // Core looks at Den before sending (one-host, a press on a Full); Den answers with B's Full.
    let mut b = harbour(&rig);
    b.full = Some(Full {
        now: Some(Entry { id: "song-201".into(), title: "Harbour Road".into(), duration: 200, ..Default::default() }),
        volume: 0.8, ..Default::default()
    });
    let mut on_b = harbour_facts(false);
    on_b["mask"] = 102.into();
    let mut answered = 0;
    for at in [400, 500, 1_000, 13_000] {
        let looks: Vec<ToPeer> = outs.iter().flat_map(sends)
            .filter(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(_), _)))).collect();
        for look in &looks[answered..] {
            rig.dispatch(PeerKind::Answer, look.nonce, look.number, measured(&b, on_b.clone()));
        }
        answered = looks.len();
        outs.push(rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None));
    }
    assert_eq!(nexts(&outs), 0, "B was skipped");
    let words: Vec<String> = outs.iter().flat_map(said).collect();
    assert_eq!(words, vec!["The song on Den changed. Check what is playing there and try again.".to_owned()]);
    assert!(rig.phone.presses.is_empty(), "the press is settled: {:?}", rig.phone.presses);
}

/// As [`answer_as_den`] for one press, ending sooner (the rig has nonces for some 64 turns): Den
/// answers looks and carries out the press, then three quiet ticks. With the time it ended.
/// The press's own words are kept with the rest.
fn answer_one_press_as_den(rig: &mut Rig, out: Output, (generation, queue_number): (u64, u64), song: usize,
    mut den: LiveState, mut at: u64) -> (Vec<(Command, Against)>, Vec<String>, LiveState, u64)
{
    let mut queue: VecDeque<ToPeer> = sends(&out).collect();
    let mut words: Vec<String> = said(&out);
    let mut done = Vec::new();
    let (mut quiet, mut idle) = (0, 0);
    // (Never carried out: given up after 20 quiet ticks, a second of the rig's time, and the
    // caller's assertion says so.)
    while quiet < 3 && idle < 20 {
        let Some(frame) = queue.pop_front() else {
            let out = rig.turn(at, Event::Tick, stopped(), &no_command, &|| None);
            at += 50;
            if done.is_empty() { idle += 1; } else { quiet += 1; }
            words.extend(said(&out));
            queue.extend(sends(&out));
            continue;
        };
        let (generation, song) = if done.is_empty() { (generation, song) } else { (generation + 1, song + 1) };
        match LiveAsk::read(&frame.payload) {
            Some((LiveAsk::Do { command: Command::Next, against }, _)) => {
                done.push((Command::Next, against));
                den = den_in(rig, (generation + 1, queue_number), song + 1, den.playing, false);
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, exact_reply(&den));
            }
            Some((LiveAsk::Look(_), _)) => {
                let full = den_in(rig, (generation, queue_number), song, den.playing, true);
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, full.payload().unwrap());
            }
            Some((other, _)) => panic!("{other:?}"),
            None => continue,
        }
        let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
        at += 50;
        words.extend(said(&out));
        queue.extend(sends(&out));
    }
    (done, words, den, at)
}

/// P72 (core C52; P70 pinned the refusal here, the case C52 was to cure): a second Next made on
/// A's paint after Den confirmed the first, before the phone repainted, continues the person's
/// run. The bridge hands core the same capture (A's view) each time; core sends the press
/// against what the run produced, Den skips once more, and nothing is said. A third on the same
/// capture, within 2,000 ms of the second's confirmation, skips a third song.
#[test]
fn one_host_next_after_the_first_was_confirmed_but_before_the_repaint_continues_the_run() {
    let (mut rig, device, view) = followed_den_on_a();
    let first = rig.turn(250, host_press(device, view, json!("next")), stopped(), &no_command, &|| None);
    let den = den_at(&rig, 1, 0, true, false);
    // Den answers core's look, then the Next: core takes the confirmation at that turn.
    let (done, words, den, at) = answer_one_press_as_den(&mut rig, first, (1, 9), 0, den, 300);
    assert_eq!(commands(&done), vec![Command::Next], "{words:?}");
    assert!(words.is_empty(), "{words:?}");
    // Still on A's view (the same capture), 1,000 ms after that turn.
    let second = rig.turn(at + 850, host_press(device, view, json!("next")), stopped(), &no_command, &|| None);
    let (done, words, den, at) = answer_one_press_as_den(&mut rig, second, (2, 9), 1, den, at + 900);
    assert_eq!(commands(&done), vec![Command::Next], "the second Next was not carried out: {words:?}");
    assert_eq!(done[0].1.at.generation, 2, "the second goes against what the first produced: {done:?}");
    assert_eq!(den.title, "Cedar Lane");
    assert!(words.is_empty(), "{words:?}");
    let third = rig.turn(at + 850, host_press(device, view, json!("next")), stopped(), &no_command, &|| None);
    let (done, words, den, _) = answer_one_press_as_den(&mut rig, third, (3, 9), 2, den, at + 900);
    assert_eq!(commands(&done), vec![Command::Next], "the third Next was not carried out: {words:?}");
    assert_eq!(done[0].1.at.generation, 3, "{done:?}");
    assert_eq!(den.title, "Delta Pier");
    assert!(words.is_empty(), "{words:?}");
}

/// P72 (core C52's bound): a Next on A's paint reaching core more than 2,000 ms after core took
/// the first's confirmation continues nothing: core refuses it once, in its own words (never the
/// bridge's), and nothing more is skipped.
#[test]
fn one_host_next_more_than_two_seconds_after_the_confirmation_is_refused_once_by_core() {
    let (mut rig, device, view) = followed_den_on_a();
    let first = rig.turn(250, host_press(device, view, json!("next")), stopped(), &no_command, &|| None);
    let den = den_at(&rig, 1, 0, true, false);
    let (done, words, _) = answer_as_den(&mut rig, &[first], (1, 9), 0, den, 300, false);
    assert_eq!(commands(&done), vec![Command::Next], "{words:?}");
    let second = rig.turn(2_600, host_press(device, view, json!("next")), stopped(), &no_command, &|| None);
    let mut outs = vec![second];
    for at in [2_650, 3_000, 15_000] {
        outs.push(rig.turn(at, Event::Tick, stopped(), &no_command, &|| None));
    }
    assert_eq!(nexts(&outs), 0, "a second song was skipped");
    let words: Vec<String> = outs.iter().flat_map(said).collect();
    assert_eq!(words.len(), 1, "one voice: {words:?}");
    assert_ne!(words[0], words::STEERING_VIEW_CHANGED, "the bridge spoke, not core");
    assert!(words[0].contains("Den"), "{words:?}");
}

/// P72 (core C52): three quick Nexts on one capture (A's painted view, each before any answer)
/// skip three songs, each sent against what the one before produced, in silence.
#[test]
fn one_host_three_quick_nexts_on_one_capture_skip_three_songs() {
    let (done, words, den) = host_presses_in_a_row(&[json!("next"), json!("next"), json!("next")], false);
    assert_eq!(commands(&done), vec![Command::Next, Command::Next, Command::Next], "{words:?}");
    let generations: Vec<u64> = done.iter().map(|(_, against)| against.at.generation).collect();
    assert_eq!(generations, vec![1, 2, 3], "each against what the one before reached: {done:?}");
    assert_eq!(den.title, "Delta Pier");
    assert!(words.is_empty(), "{words:?}");
}

/// P72 (core C52, one message per run): two or three quick Nexts on one capture, the first
/// refused by Den: the run ends there, nothing behind it is sent, and the phone says ONE thing.
#[test]
fn one_host_a_refused_run_of_quick_nexts_says_one_thing() {
    for presses in [2, 3] {
        let (done, words, den) = host_presses_in_a_row(&vec![json!("next"); presses], true);
        assert_eq!(commands(&done), vec![Command::Next], "{presses} presses: only the first reached Den: {words:?}");
        assert_eq!(den.title, "North Arcade", "{presses} presses");
        assert_eq!(words.len(), 1, "{presses} presses, one message: {words:?}");
        assert_ne!(words[0], words::STEERING_VIEW_CHANGED, "the bridge spoke, not core");
    }
}

/// Ruling 1 (core's rule 13): a queue row tapped on a paint one generation old (Den paused
/// meanwhile, the same queue) plays the row. Before, the bridge refused it.
#[test]
fn one_host_row_tapped_on_a_paint_one_generation_old_plays() {
    let (mut rig, device, view) = followed_den_on_a();
    // Den moves on one generation (the same song and queue; say its volume changed), and its
    // Full of that version answers the phone's next look, so the phone repaints; the row is
    // tapped on the paint before.
    let second = rig.turn(5_300, Event::Tick, stopped(), &no_command, &|| None);
    let look = sends(&second).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _))))
        .unwrap_or_else(|| panic!("the phone's next look: {:?}", second.effects));
    let mut applied = facts(2, "playing", "al-north");
    applied["mask"] = 102.into();
    rig.dispatch(PeerKind::Answer, look.nonce, look.number, measured(&den_at(&rig, 2, 0, true, true), applied));
    let repainted = rig.turn(5_325, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(repainted.snapshot["remote"]["view"]["against"]["at"][0], 2, "the newer Full is painted: {}", repainted.snapshot["remote"]);
    let tapped = rig.turn(5_350, host_press(device, view, json!({"jump": 1})), stopped(), &no_command, &|| None);
    let den = den_at(&rig, 2, 0, true, false);
    let (done, words, den) = answer_as_den(&mut rig, &[tapped], (2, 9), 0, den, 5_400, false);
    assert_eq!(commands(&done), vec![Command::Jump { at: 1, id: "song-301".into() }], "{words:?}");
    assert_eq!((den.title.as_str(), den.playing), ("Cedar Lane", true));
    assert!(words.is_empty(), "{words:?}");
}

/// Ruling 1: a one-host queue row tapped during a chain (Next, Next on A's paint; the first
/// answered, the second still out) goes behind it and ends on the tapped song.
#[test]
fn one_host_row_tapped_during_a_chain_plays_the_row() {
    let (mut rig, device, view) = followed_den_on_a();
    let outs = [rig.turn(250, host_press(device, view, json!("next")), stopped(), &no_command, &|| None),
        rig.turn(260, host_press(device, view, json!("next")), stopped(), &no_command, &|| None)];
    // Den answers core's look (A's Full), then carries out the first Next; the second waits on
    // that Next's exact reply.
    let mut queue: VecDeque<ToPeer> = outs.iter().flat_map(sends).collect();
    let mut at = 270;
    let den = den_at(&rig, 2, 1, true, false);
    let answered = loop {
        assert!(at < 2_000, "the first Next never went");
        let Some(frame) = queue.pop_front() else {
            queue.extend(sends(&rig.turn(at, Event::Tick, stopped(), &no_command, &|| None)));
            at += 50;
            continue;
        };
        match LiveAsk::read(&frame.payload) {
            Some((LiveAsk::Look(_), _)) => rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                den_at(&rig, 1, 0, true, true).payload().unwrap()),
            Some((LiveAsk::Do { command: Command::Next, .. }, _)) => {
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, exact_reply(&den));
                break rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
            }
            Some((other, _)) => panic!("{other:?}"),
            None => continue,
        }
        queue.extend(sends(&rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None)));
        at += 10;
    };
    assert!(queue.is_empty(), "{queue:?}");
    // The second Next is out (chained on the first's exact reply); the row is tapped on A's paint.
    let row = rig.turn(at + 10, host_press(device, view, json!({"jump": 2})), stopped(), &no_command, &|| None);
    let (done, words, den) = answer_as_den(&mut rig, &[answered, row], (2, 9), 1, den, at + 50, false);
    assert_eq!(commands(&done), vec![Command::Next, Command::Jump { at: 2, id: "song-401".into() }], "{words:?}");
    assert_eq!((den.title.as_str(), den.playing), ("Delta Pier", true));
    assert!(words.is_empty(), "{words:?}");
}

/// Previous begun on core's summary of B goes through core's summary-bound entry in both
/// modes: one Previous, against B, nothing said.
#[test]
fn previous_on_a_summary_goes_through_cores_summary_route_in_both_modes() {
    let at = |generation| Against { at: At { generation, minute: 1 }, queue_number: 10 };
    // Steer.
    let (mut rig, row, _) = steered_den(facts(1, "playing", "al-north"));
    rig.dispatch(PeerKind::State, Nonce::from_bytes([64; 16]), None, harbour_playing(&rig, 119));
    let painted = rig.turn(1_200, Event::Ingress, stopped(), &no_command, &|| None);
    let on_b = painted.snapshot["remote_summary"]["handle"].as_u64().expect("B's summary");
    let previous = serde_json::from_value::<Event>(json!({"steer_control": {"row": row, "action": {"transport": "previous"}, "summary": on_b}})).unwrap();
    let outs = [rig.turn(1_250, previous, stopped(), &no_command, &|| None)];
    let den = den_in(&rig, (2, 10), 1, true, false);
    let (done, words, den) = answer_as_den(&mut rig, &outs, (2, 10), 1, den, 1_300, false);
    assert_eq!(done, vec![(Command::Previous, at(2))], "steer: {words:?}");
    assert_eq!(den.title, "North Arcade");
    assert!(words.is_empty(), "steer: {words:?}");
    // One-host.
    let (mut rig, _, on_b) = followed_on_harbour();
    let device = rig.den.device.get();
    let outs = [rig.turn(450, host_summary_press(device, on_b, json!("previous")), stopped(), &no_command, &|| None)];
    let den = den_in(&rig, (2, 10), 1, true, false);
    let (done, words, den) = answer_as_den(&mut rig, &outs, (2, 10), 1, den, 500, false);
    assert_eq!(commands(&done), vec![Command::Previous], "one-host: {words:?}");
    assert_eq!(den.title, "North Arcade");
    assert!(words.is_empty(), "one-host: {words:?}");
}

/// Item 2 in one-host mode: a press still waiting when the person lets go ends quietly (no
/// "wasn't sent"), and the staged press never goes.
#[test]
fn one_host_letting_go_ends_a_waiting_press_without_words() {
    let (mut rig, device, view) = followed_den_on_a();
    // (Core's one-host route first looks at Den, then sends the Pause: it is waiting either way.)
    let paused = rig.turn(250, host_press(device, view, json!({"play": false})), stopped(), &no_command, &|| None);
    assert!(sends(&paused).next().is_some(), "the Pause is under way: {:?}", paused.effects);
    let staged = rig.turn(260, host_press(device, view, json!({"play": true})), stopped(), &no_command, &|| None);
    assert!(said(&staged).is_empty(), "{:?}", staged.effects);
    let mut outs = vec![rig.turn(300, Event::Leave, stopped(), &no_command, &|| None)];
    for at in [400, 2_000, 13_000] {
        outs.push(rig.turn(at, Event::Tick, stopped(), &no_command, &|| None));
    }
    let words: Vec<String> = outs.iter().flat_map(said).collect();
    assert!(words.iter().all(|w| !w.contains("wasn\u{2019}t sent")), "{words:?}");
    assert_eq!(outs.iter().flat_map(sends).filter(|f| matches!(LiveAsk::read(&f.payload),
        Some((LiveAsk::Do { command: Command::Play, .. }, _)))).count(), 0, "the staged Play went after letting go");
}

/// Ruling 4: a press the bridge refuses itself (nothing painted to hand core) leaves no note
/// in `presses` that core would never settle.
#[test]
fn a_press_the_bridge_refuses_leaves_no_note() {
    let (mut rig, device, _) = followed_den_on_a();
    let bare = serde_json::from_value::<Event>(json!({"host_control": {"device": device, "action": {"transport": "next"}}})).unwrap();
    let refused = rig.turn(250, bare, stopped(), &no_command, &|| None);
    assert_eq!(said(&refused), vec![words::STEERING_VIEW_CHANGED.to_owned()]);
    assert_eq!(nexts([&refused]), 0);
    assert!(rig.phone.presses.is_empty(), "a note was left: {:?}", rig.phone.presses);
}

// ---- P74: a Pause or Play on the followed (or steered) player keeps every line in place ----

/// Den on A ("North Arcade" from "Long Hours", queue 9) at `generation`, as a PC tells it:
/// with `full` (its position), the Full a player draws every line from; else the Brief a PC
/// answers a command with (no Full).
fn p74_den(rig: &Rig, generation: u64, playing: bool, full: Option<f64>) -> LiveState {
    let entry = |id: &str, title: &str| Entry {
        id: id.into(), title: title.into(), artist: "Fable".into(), album: "Long Hours".into(), duration: 600, queued: false,
    };
    live_state! {
        speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation, minute: 1 }, queue_number: 9 },
        busy: false, playing: playing, title: "North Arcade".into(), artist: "Fable".into(), steering: String::new(), can_set_volume: true,
        full: full.map(|position| Full {
            position, volume: 0.8, context: "Long Hours".into(),
            now: Some(entry("song-184", "North Arcade")), queue: vec![entry("song-201", "Harbour Road")],
            ..Default::default()
        }),
        queue: None, can_start: None, intends: None, applied: None,
    }
}

fn p74_facts(mask: u64, sample: u64, sound: &str) -> Value {
    json!({"mask": mask, "sample": sample, "state_sample": sample, "song": "song-184", "sound": sound,
        "position_ms": 61_000, "list": {"kind": "album", "id": "al-long"}, "muted": false})
}

/// The real states the players are given while the person pauses, then plays, the player they
/// follow (one-host) or steer: each turn's snapshot, named. Den answers the way a PC does: a look
/// with its Full, the command with an exact reply that carries no Full, and the Full after it
/// when core asks for one. A turn 300 ms after each press, before Den answers, shows core's cue.
fn p74_pause_and_play(one_host: bool) -> Vec<(String, Value)> {
    let mask = if one_host { 102 } else { 119 };
    let (mut rig, press): (Rig, Box<dyn Fn(u64, bool) -> Event>) = if one_host {
        let mut rig = Rig::new(Some(7));
        let opened = den_hosts(&mut rig, 200);
        let full = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
        rig.dispatch(PeerKind::Answer, full.nonce, full.number, measured(&p74_den(&rig, 1, true, Some(61.0)), p74_facts(mask, 1, "playing")));
        let device = rig.den.device.get();
        (rig, Box::new(move |view, play| host_press(device, view, json!({"play": play}))))
    } else {
        let (rig, row, _, offer) = volume_rig();
        rig.dispatch(PeerKind::Answer, offer.nonce, offer.number, measured(&p74_den(&rig, 1, true, Some(61.0)), p74_facts(mask, 1, "playing")));
        (rig, Box::new(move |view, play| serde_json::from_value(json!({"steer_control": {
            "row": row, "view": view, "action": {"transport": {"play": play}},
        }})).unwrap()))
    };
    let mut states = Vec::new();
    let mut at = 1_100;
    // Den's own clock: 61 s into A at 1,100 ms, playing until the Pause is carried out.
    let (mut den_at, mut den_position, mut den_playing) = (at, 61.0, true);
    let den_clock = |den_at: u64, den_position: f64, den_playing: bool, now: u64| if den_playing {
        den_position + now.saturating_sub(den_at) as f64 / 1_000.0
    } else {
        den_position
    };
    let first = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
    states.push(("playing".to_owned(), first.snapshot.clone()));
    let mut generation = 1;
    for play in [false, true] {
        let name = if play { "play" } else { "pause" };
        let view = states.last().unwrap().1["remote"]["handle"].as_u64()
            .unwrap_or_else(|| panic!("{name}: a Full is painted to press on: {}", states.last().unwrap().1));
        at += 400;
        let pressed = rig.turn(at, press(view, play), stopped(), &no_command, &|| None);
        states.push((format!("{name} pressed"), pressed.snapshot.clone()));
        let cue = rig.turn(at + 300, Event::Tick, stopped(), &no_command, &|| None);
        states.push((format!("{name} waiting, with core's cue"), cue.snapshot.clone()));
        at += 350;
        let mut queue: VecDeque<ToPeer> = sends(&pressed).chain(sends(&cue)).collect();
        let mut carried = false;
        while let Some(frame) = queue.pop_front() {
            let what = match LiveAsk::read(&frame.payload) {
                Some((LiveAsk::Look(_), _)) => {
                    let sound = if den_playing { "playing" } else { "paused" };
                    let position = den_clock(den_at, den_position, den_playing, at);
                    let mut facts = p74_facts(mask, generation + 1, sound);
                    facts["position_ms"] = ((position * 1_000.0) as u64).into();
                    rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                        measured(&p74_den(&rig, generation, den_playing, Some(position)), facts));
                    if carried { format!("{name}: its Full") } else { format!("{name}: Den looked at") }
                }
                Some((LiveAsk::Do { command, .. }, _)) => {
                    assert_eq!(command, if play { Command::Play } else { Command::Pause });
                    carried = true;
                    generation += 1;
                    (den_position, den_at, den_playing) = (den_clock(den_at, den_position, den_playing, at), at, play);
                    rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, exact_reply(&p74_den(&rig, generation, play, None)));
                    format!("{name} carried out, before its Full")
                }
                _ => continue,
            };
            let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
            at += 50;
            let carried_now = what.ends_with("before its Full");
            states.push((what, out.snapshot.clone()));
            queue.extend(sends(&out));
            if carried_now {
                // (The Full is not answered yet: the players' state 200 ms into that window.)
                at += 200;
                let later = rig.turn(at, Event::Tick, stopped(), &no_command, &|| None);
                states.push((format!("{name} carried out, 200 ms on"), later.snapshot.clone()));
                queue.extend(sends(&later));
            }
        }
        assert!(carried, "{name} was carried out");
        let settled = rig.turn(at, Event::Tick, stopped(), &no_command, &|| None);
        states.push((format!("{name} settled"), settled.snapshot.clone()));
    }
    states
}

/// P74: while a Pause or a Play waits, and after Den has carried it out (core's summary of that
/// very song ahead of the Full that follows), every player is given the Full's view of A: never a
/// preview of A in its place, which the players draw as a song with no list, album, seek bar or
/// modes (the jump the acceptance walk saw on 7 of 7 presses). Only what the player is doing
/// changes. The states are also the ones `FollowedPressLayoutTest` paints: the file it reads is
/// checked here to be what the bridge gives today (`NEXUS_BLESS=1` writes it again).
#[test]
fn a_pause_or_play_on_the_followed_player_keeps_its_full_painted() {
    let mut file = serde_json::Map::new();
    let mut modes = Vec::new();
    for one_host in [true, false] {
        let mode = if one_host { "one_host" } else { "steer" };
        let states = p74_pause_and_play(one_host);
        file.insert(mode.into(), Value::Array(states.iter().map(|(name, snapshot)| json!({"state": name, "snapshot": snapshot})).collect()));
        modes.push((mode, states));
    }
    // (Written first, with NEXUS_BLESS, so that a red run can write the states it gives.)
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/test/resources/link/p74-followed-pause-play.json");
    // (One state to a line, so that a change to the bridge's snapshot reads as a short diff.)
    let written = format!("{{\n{}\n}}\n", file.iter().map(|(mode, states)| format!("{:?}: [\n{}\n]", mode,
        states.as_array().unwrap().iter().map(Value::to_string).collect::<Vec<_>>().join(",\n"))).collect::<Vec<_>>().join(",\n"));
    if std::env::var_os("NEXUS_BLESS").is_some() {
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(&path, &written).unwrap();
    }
    let kept = std::fs::read_to_string(&path).unwrap_or_default();
    for (mode, states) in modes {
        assert!(states.iter().any(|(name, snapshot)| name.contains("before its Full") && !snapshot["remote_summary"].is_null()),
            "{mode}: core's summary is ahead of the Full in some state, else this test proves nothing");
        for (name, snapshot) in &states {
            assert!(snapshot["remote_preview"].is_null(), "{mode}, {name}: A is painted as a preview: {snapshot}");
            let full = &snapshot["remote"]["view"]["player"]["full"];
            assert_eq!(full["now"]["title"], "North Arcade", "{mode}, {name}: {snapshot}");
            assert_eq!(full["now"]["album"], "Long Hours", "{mode}, {name}");
            assert_eq!(full["context"], "Long Hours", "{mode}, {name}");
        }
        let playing = |name: &str| states.iter().find(|(n, _)| n == name).map(|(_, s)| s["shown"]["playing"].clone()).unwrap();
        assert_eq!(playing("pause carried out, before its Full"), false, "{mode}: the control says Play");
        assert_eq!(playing("play carried out, before its Full"), true, "{mode}: the control says Pause");
        // The clock goes on from where it was drawn: it stands once the Pause is carried out, and
        // runs once the Play is, never going back to the older Full's own position.
        let at = |name: &str| states.iter().find(|(n, _)| n == name).unwrap().1["remote"]["position_ms"].as_u64().unwrap();
        assert!(at("pause carried out, before its Full") >= at("pause waiting, with core's cue"), "{mode}: the clock went back");
        assert_eq!(at("pause carried out, before its Full"), at("pause carried out, 200 ms on"), "{mode}: the clock ran on after the Pause");
        assert!(at("play carried out, before its Full") >= at("play waiting, with core's cue"), "{mode}: the clock went back");
        assert!(at("play carried out, 200 ms on") > at("play carried out, before its Full"), "{mode}: the clock stood after the Play");
        for (name, snapshot) in states.iter().filter(|(name, _)| name.contains("carried out")) {
            assert_eq!(snapshot["remote"]["lines_current"], true, "{mode}, {name}: the Full's lines are the painted entry's");
            // P74 R12: what the player is doing is the summary's (the queue sheet's playing mark).
            assert_eq!(snapshot["remote"]["summary_playing"], name.starts_with("play"), "{mode}, {name}");
        }
    }
    assert!(kept == written, "{} is not what the bridge gives today: run this test with NEXUS_BLESS=1 and commit it", path.display());
}

// ---- P74 item 3: a take's end is typed, and goes once this phone plays (F16 M6) -------------

/// One-host mode, "This phone" pressed while Den is the host and Den stays silent: the take has
/// core's one deadline (F16, as Windows' "This computer"), and its end is said once, marked as a
/// take's end (`take_end`), with its reason; never read back from the words. Then this phone's
/// player starts: the bridge says so (`plays_here`), once, so the app lets that notice go.
#[test]
fn a_take_here_that_runs_out_is_a_take_end_until_this_phone_plays() {
    let mut rig = Rig::new(Some(7));
    den_hosts(&mut rig, 200);
    let device = Some(rig.den.device.get());
    let pressed = rig.turn(250, Event::HostControl { list: None, summary: None, device, view: None, action: ScreenAction::TakeHere },
        stopped(), &no_command, &|| None);
    assert!(pressed.effects.iter().all(|effect| effect.get("say").is_none() && effect.get("plays_here").is_none()),
        "{:?}", pressed.effects);
    let held = nexus_core::link::host::HELD_MS;
    let early = rig.turn(250 + held / 2, Event::Tick, stopped(), &no_command, &|| None);
    assert!(early.effects.iter().all(|effect| effect.get("say").is_none()), "{:?}", early.effects);
    let mut ended = Vec::new();
    let mut at = 250 + held - 500;
    while at < 250 + held + 5_000 && ended.is_empty() {
        at += 250;
        let out = rig.turn(at, Event::Tick, stopped(), &no_command, &|| None);
        ended.extend(out.effects.iter().filter(|effect| effect.get("say").is_some()).cloned());
    }
    let name = rig.den.name.as_str().to_owned();
    assert_eq!(ended.len(), 1, "one notice for the take: {ended:?}");
    assert_eq!(ended[0]["say"], words::take_timed_out(&name), "{ended:?}");
    assert_eq!(ended[0]["take_end"], true, "{ended:?}");
    assert!(ended[0]["refusal"].as_str().is_some_and(|line| line.contains("timed-out")), "{ended:?}");
    assert!(at <= 250 + held + 500, "said within half a second of its ten seconds: at {at}");

    let quiet = rig.turn(at + 250, Event::Tick, stopped(), &no_command, &|| None);
    assert!(quiet.effects.iter().all(|effect| effect.get("plays_here").is_none() && effect.get("say").is_none()));
    let playing = || state(5, 0.0, true, true, false);
    let started = rig.turn(at + 500, Event::Tick, playing(), &no_command, &|| None);
    assert_eq!(started.effects.iter().filter(|effect| effect.get("plays_here") == Some(&json!(true))).count(), 1,
        "{:?}", started.effects);
    let still = rig.turn(at + 750, Event::Tick, playing(), &no_command, &|| None);
    assert!(still.effects.iter().all(|effect| effect.get("plays_here").is_none()), "said once per start");
    let mut next = playing();
    next.queue_number = 6;
    let new_queue = rig.turn(at + 1_000, Event::Tick, next, &no_command, &|| None);
    assert!(new_queue.effects.iter().any(|effect| effect.get("plays_here") == Some(&json!(true))),
        "a new queue playing is a start too (as Windows)");
}

/// P74 item 4b: Den has just carried out a Pause pressed on the PC itself (told by its exact
/// reply, a newer version, its Full stale), and the surface still shows the Full painted a moment
/// before. Gives (device, painted view, time).
fn p74_paused_from_the_pc(rig: &mut Rig) -> (u64, u64, u64) {
    let opened = den_hosts(rig, 200);
    let full = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
    rig.dispatch(PeerKind::Answer, full.nonce, full.number, measured(&p74_den(rig, 1, true, Some(61.0)), p74_facts(102, 1, "playing")));
    let painted = rig.turn(1_100, Event::Ingress, stopped(), &no_command, &|| None);
    let view = painted.snapshot["remote"]["handle"].as_u64().expect("a Full painted");
    let device = rig.den.device.get();
    let pause = rig.turn(1_200, host_press(device, view, json!({"play": false})), stopped(), &no_command, &|| None);
    let mut queue: VecDeque<ToPeer> = sends(&pause).collect();
    let mut at = 1_300;
    let mut done = false;
    while let Some(frame) = queue.pop_front() {
        match LiveAsk::read(&frame.payload) {
            Some((LiveAsk::Do { .. }, _)) => {
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, exact_reply(&p74_den(rig, 2, false, None)));
                done = true;
                break;
            }
            Some((LiveAsk::Look(_), _)) => rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                measured(&p74_den(rig, 1, true, Some(61.3)), p74_facts(102, 2, "playing"))),
            _ => continue,
        }
        let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
        queue.extend(sends(&out));
        at += 50;
    }
    assert!(done, "the Pause was carried out");
    let carried = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(carried.snapshot["remote"]["view"]["stale"], true, "Den's Full is stale: {}", carried.snapshot["remote"]);
    (device, view, at + 50)
}

fn p74_add(device: u64, view: u64, songs: &[&str], next: bool) -> Event {
    Event::HostControl { list: None, summary: None, device: Some(device), view: Some(view),
        action: ScreenAction::QueueSongs { songs: songs.iter().map(|song| (*song).into()).collect(), next } }
}

/// Every add frame among `outs`: (to, nonce, ids, next, the version it quotes).
fn p74_adds(outs: &[&Output]) -> Vec<(PlaceId, Nonce, Vec<String>, bool, Against)> {
    outs.iter().flat_map(|out| sends(out).collect::<Vec<_>>()).filter_map(|frame| match LiveAsk::read(&frame.payload) {
        Some((LiveAsk::Do { command: Command::Add { ids, next }, against }, _)) => Some((frame.to, frame.nonce, ids, next, against)),
        _ => None,
    }).collect()
}

/// P74 item 4b: "Add to queue" on the followed player is handed to core with what the surface
/// painted, and core decides; the bridge does not refuse it because the paint is older. The
/// ordinary case: an add made a moment after a Pause pressed on the PC. It goes to Den (the host
/// whose queue was shown), once: answered, nothing sends it again; never to this phone's player
/// (`no_command` would panic).
#[test]
fn an_add_on_an_older_paint_of_the_same_host_goes_to_core() {
    let mut rig = Rig::new(Some(7));
    let (device, view, at) = p74_paused_from_the_pc(&mut rig);
    let add = rig.turn(at, p74_add(device, view, &["willow"], false), stopped(), &no_command, &|| None);
    assert!(add.effects.iter().all(|effect| effect["say"] != words::STEERING_VIEW_CHANGED), "{:?}", add.effects);
    let later = rig.turn(at + 50, Event::Tick, stopped(), &no_command, &|| None);
    let adds = p74_adds(&[&add, &later]);
    assert_eq!(adds.len(), 1, "one add frame: {adds:?}");
    let (to, nonce, ids, next, _) = adds[0].clone();
    assert_eq!((to, ids.as_slice(), next), (rig.den.place, ["willow".to_string()].as_slice(), false), "the add goes to Den");
    let number = sends(&add).chain(sends(&later)).find(|frame| frame.nonce == nonce).and_then(|frame| frame.number);
    rig.dispatch(PeerKind::Answer, nonce, number, exact_reply(&p74_den(&rig, 3, false, None)));
    let mut outs = vec![rig.turn(at + 100, Event::Ingress, stopped(), &no_command, &|| None)];
    // (Twenty seconds of turns: past any wait core keeps for an answer. The rig has nonces
    // for about forty turns in all.)
    for step in 1..=10 {
        outs.push(rig.turn(at + 100 + step * 2_000, Event::Tick, stopped(), &no_command, &|| None));
    }
    let again = p74_adds(&outs.iter().collect::<Vec<_>>());
    assert!(again.is_empty(), "applied once: the answered add is never sent again: {again:?}");
}

/// P74 item 4b: "Play next" a moment after the Pause goes to Den as an add with `next` and no
/// place in it, quoting Den's latest version (the Pause's, generation 2), not the older painted
/// one (generation 1). Den places it after the song it is on when it carries it out (Windows'
/// `queue_up`: the cursor + 1 at that moment); had Den moved on again, its own guard refuses the
/// add (`Why::Changed`) rather than putting it anywhere else, and core says so.
#[test]
fn play_next_on_an_older_paint_quotes_the_hosts_latest_version_and_no_place() {
    let mut rig = Rig::new(Some(7));
    let (device, view, at) = p74_paused_from_the_pc(&mut rig);
    let add = rig.turn(at, p74_add(device, view, &["willow", "aster"], true), stopped(), &no_command, &|| None);
    let later = rig.turn(at + 50, Event::Tick, stopped(), &no_command, &|| None);
    let adds = p74_adds(&[&add, &later]);
    assert_eq!(adds.len(), 1, "{adds:?}");
    let (to, _, ids, next, against) = adds[0].clone();
    assert_eq!(to, rig.den.place);
    assert_eq!(ids, vec!["willow".to_string(), "aster".to_string()]);
    assert!(next, "Play next stays Play next");
    assert_eq!(against.at.generation, 2, "quotes Den's version after the Pause, not the painted one: {against:?}");
    assert_eq!(against.queue_number, 9);
}

/// P74 item 4b: the host changed between the paint and the press (Annex took the music): the add
/// aimed at Den's painted queue is refused in core's words, and nothing is added anywhere: no add
/// frame to Den or Annex, and this phone's player is asked nothing (`no_command` would panic).
#[test]
fn an_add_aimed_at_a_host_that_is_no_longer_the_host_adds_nothing_anywhere() {
    use nexus_core::link::host::Heard;

    let mut rig = Rig::new(Some(7));
    let (device, view, at) = p74_paused_from_the_pc(&mut rig);
    let annex = annex_joins(&rig);
    test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
        line: LINE,
        word: line::Word { n: 2, device: Some(annex), act: Act::new(78), away: false, car: false, seen: 0 },
    }));
    let add = rig.turn(at, p74_add(device, view, &["willow"], true), stopped(), &no_command, &|| None);
    assert_eq!(add.snapshot["host"]["shown"]["there"]["device"], annex.get(), "Annex is the host now");
    assert!(add.effects.iter().any(|effect| effect["say"] == words::STEERING_VIEW_CHANGED), "{:?}", add.effects);
    let mut outs = vec![add];
    for step in 1..=10 {
        outs.push(rig.turn(at + step * 500, Event::Tick, stopped(), &no_command, &|| None));
    }
    let adds = p74_adds(&outs.iter().collect::<Vec<_>>());
    assert!(adds.is_empty(), "nothing added anywhere: {adds:?}");
}

// ---- P74 R8, R11, R12: a seek here, the same song again, and the playing mark -----------------

/// Den painted playing A ("North Arcade", 600 s) at `position` from 1,100 ms (one-host): the rig,
/// Den's device and the painted Full's handle.
fn p74_den_painted(position: f64) -> (Rig, u64, u64) {
    let mut rig = Rig::new(Some(7));
    let opened = den_hosts(&mut rig, 200);
    let full = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
    let mut facts = p74_facts(102, 1, "playing");
    facts["position_ms"] = ((position * 1000.0) as u64).into();
    rig.dispatch(PeerKind::Answer, full.nonce, full.number, measured(&p74_den(&rig, 1, true, Some(position)), facts));
    let painted = rig.turn(1_100, Event::Ingress, stopped(), &no_command, &|| None);
    let view = painted.snapshot["remote"]["handle"].as_u64().expect("a Full painted");
    let device = rig.den.device.get();
    (rig, device, view)
}

/// P74 R8: a seek from 1:01 to 3:00 pressed here on the followed player. Den carries it out and
/// answers with a short reply (no Full); core's summary of the same song comes, and the Full that
/// follows is held back two seconds (mobile data). Through all of it the bar shows where the
/// person let go, running on as Den plays: never the position from before the seek. Then the
/// Full comes and the bar is the Full's.
#[test]
fn a_seek_on_the_followed_player_shows_where_it_was_let_go_until_the_player_says_better() {
    let (mut rig, device, view) = p74_den_painted(61.0);
    let seek = rig.turn(1_200, Event::HostControl { list: None, summary: None, view: Some(view), device: Some(device),
        action: ScreenAction::Transport(Press::Seek(180.0)) }, stopped(), &no_command, &|| None);
    let position = |out: &Output| out.snapshot["remote"]["position_ms"].as_u64().unwrap_or_else(|| panic!("a position: {}", out.snapshot));
    let mut shown = vec![(1_200u64, position(&seek), seek.snapshot.clone())];
    let mut queue: VecDeque<ToPeer> = sends(&seek).collect();
    let mut held_look: Option<ToPeer> = None;
    let mut carried = false;
    let mut at = 1_250;
    while let Some(frame) = queue.pop_front() {
        match LiveAsk::read(&frame.payload) {
            Some((LiveAsk::Do { command: Command::Seek { to }, .. }, _)) => {
                assert_eq!(to, 180.0);
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, exact_reply(&p74_den(&rig, 2, true, None)));
                carried = true;
            }
            // Before the seek is carried out Den answers a look as a PC does (its Full, 61 s on);
            // after it, the Full is slow: held back.
            Some((LiveAsk::Look(_), _)) if !carried => {
                let mut facts = p74_facts(102, 2, "playing");
                facts["position_ms"] = (61_000 + at - 1_100).into();
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                    measured(&p74_den(&rig, 1, true, Some((61_000 + at - 1_100) as f64 / 1000.0)), facts));
            }
            Some((LiveAsk::Look(_), _)) => {
                held_look.get_or_insert(frame);
                continue;
            }
            _ => continue,
        }
        let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
        shown.push((at, position(&out), out.snapshot.clone()));
        queue.extend(sends(&out));
        at += 50;
    }
    assert!(carried, "Den carried out the seek");
    let until = at + 2_000;
    while at < until {
        let out = rig.turn(at, Event::Tick, stopped(), &no_command, &|| None);
        shown.push((at, position(&out), out.snapshot.clone()));
        for frame in sends(&out) {
            if matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Look(_), _))) {
                held_look.get_or_insert(frame);
            }
        }
        at += 250;
    }
    // A sound status for the version the seek was pressed on, heard after the press (Den had not
    // carried it out when it measured): it says where Den was, not where it was sent.
    let mut old = p74_facts(102, 3, "playing");
    old["position_ms"] = 62_500.into();
    old["sound_notice"] = true.into();
    rig.dispatch(PeerKind::State, Nonce::from_bytes([63; 16]), None, measured(&p74_den(&rig, 1, true, None), old));
    let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
    shown.push((at, position(&out), out.snapshot.clone()));
    at += 250;
    for (when, position, _) in &shown {
        assert!(*position >= 180_000 && *position <= 180_000 + (when - 1_200) + 10,
            "at {when} ms the bar shows {position} ms: it is where the seek let go, running on: {:?}",
            shown.iter().map(|(at, position, _)| (at, position)).collect::<Vec<_>>());
    }
    // A sound status for Den's version after the seek, with its position: the bar is the status's.
    let mut after = p74_facts(102, 4, "playing");
    let den_now = 180_000 + at - 1_250;
    after["position_ms"] = den_now.into();
    after["sound_notice"] = true.into();
    rig.dispatch(PeerKind::State, Nonce::from_bytes([64; 16]), None, measured(&p74_den(&rig, 2, true, None), after));
    let told = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
    assert!(position(&told).abs_diff(den_now) < 300, "the status after the seek moves the bar: {} against {den_now}: {}", position(&told), told.snapshot["remote"]);
    at += 250;
    let look = held_look.expect("core asked for the Full after the seek");
    let den_at = 180.0 + (at - 1_250) as f64 / 1000.0;
    let mut facts = p74_facts(102, 5, "playing");
    facts["position_ms"] = ((den_at * 1000.0) as u64).into();
    rig.dispatch(PeerKind::Answer, look.nonce, look.number, measured(&p74_den(&rig, 2, true, Some(den_at)), facts));
    let full = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
    assert!(full.snapshot["remote"]["lines_current"].is_null(), "the Full is painted: {}", full.snapshot["remote"]);
    let now = position(&full);
    assert!(now.abs_diff((den_at * 1000.0) as u64) < 300, "the bar is the Full's: {now} against {den_at}");
}

/// P74 second closing round: what may happen inside a seek's hold on the followed player.
#[derive(Clone, Copy, Debug)]
enum InHold { Nothing, Refused, PausedOnPc, SeekOnPc, NextOnPc }

/// What the bar must show in a state: where (ms, within 100), the new song painted at 0:00 as a
/// preview, or anything but the place the refused seek was let go.
#[derive(Clone, Copy, Debug)]
enum Bar { At(u64), NewSong, NotHeld }

/// The states the players are given for a seek from 1:01 to 3:00 pressed here on the followed
/// (one-host) or steered player, with the bar each must show (ms; `None`: the new song at 0:00,
/// painted as a preview). Den answers as the walk rig's Windows PC did (7 Dec): the seek "done"
/// with its sound status at that moment, "buffering" and no position yet (the bar stands where it
/// was let go, as it does until Den says where it is); a state push 50 ms later with the new position, unless `then` happens first; the
/// Full when core asks.
fn p74_seek(one_host: bool, then: InHold) -> Vec<(String, Bar, Value)> {
    let mask = if one_host { 102 } else { 119 };
    let (mut rig, press): (Rig, Box<dyn Fn(u64) -> Event>) = if one_host {
        let mut rig = Rig::new(Some(7));
        let opened = den_hosts(&mut rig, 200);
        let full = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
        rig.dispatch(PeerKind::Answer, full.nonce, full.number, measured(&p74_den(&rig, 1, true, Some(61.0)), p74_facts(mask, 1, "playing")));
        let device = rig.den.device.get();
        (rig, Box::new(move |view| host_press(device, view, json!({"seek": 180.0}))))
    } else {
        let (rig, row, _, offer) = volume_rig();
        rig.dispatch(PeerKind::Answer, offer.nonce, offer.number, measured(&p74_den(&rig, 1, true, Some(61.0)), p74_facts(mask, 1, "playing")));
        (rig, Box::new(move |view| serde_json::from_value(json!({"steer_control": {
            "row": row, "view": view, "action": {"transport": {"seek": 180.0}},
        }})).unwrap()))
    };
    let mut states = Vec::new();
    let first = rig.turn(1_100, Event::Ingress, stopped(), &no_command, &|| None);
    let view = first.snapshot["remote"]["handle"].as_u64().expect("a Full painted");
    states.push(("playing".to_owned(), Bar::At(61_000), first.snapshot.clone()));
    let push = |rig: &mut Rig, n: u8, den: LiveState, applied: Value| rig.dispatch(PeerKind::State, Nonce::from_bytes([n; 16]), None, measured(&den, applied));
    let facts = |sample: u64, sound: &str, position: Option<u64>| {
        let mut facts = p74_facts(mask, sample, sound);
        match position { Some(at) => facts["position_ms"] = at.into(), None => { facts.as_object_mut().unwrap().remove("position_ms"); } }
        facts["sound_notice"] = true.into();
        facts
    };
    if let InHold::Refused = then {
        // Den moves on by itself (another queue, at 0:10) before the press: core refuses the
        // seek pressed on the older view, and the bar shows where Den is at once.
        let mut moved = p74_den(&rig, 2, true, Some(10.0));
        moved.against.queue_number = 10;
        rig.dispatch(PeerKind::State, Nonce::from_bytes([61; 16]), None, measured(&moved, p74_facts(mask, 2, "playing")));
        rig.turn(1_150, Event::Ingress, stopped(), &no_command, &|| None);
        let refused = rig.turn(1_200, press(view), stopped(), &no_command, &|| None);
        states.push(("seek pressed on an older view, refused".to_owned(), Bar::NotHeld, refused.snapshot.clone()));
        let later = rig.turn(1_300, Event::Tick, stopped(), &no_command, &|| None);
        states.push(("refused, later".to_owned(), Bar::NotHeld, later.snapshot.clone()));
        return states;
    }
    let pressed = rig.turn(1_200, press(view), stopped(), &no_command, &|| None);
    states.push(("seek pressed".to_owned(), Bar::At(180_000), pressed.snapshot.clone()));
    let mut queue: VecDeque<ToPeer> = sends(&pressed).collect();
    let mut held: Option<ToPeer> = None;
    let mut carried = false;
    let mut at = 1_250;
    while let Some(frame) = queue.pop_front() {
        match LiveAsk::read(&frame.payload) {
            Some((LiveAsk::Do { command: Command::Seek { .. }, .. }, _)) => {
                // As the rig's PC: "done", with its sound status as it seeks (no position yet).
                let mut state: Value = serde_json::from_slice(p74_den(&rig, 2, true, None).payload().unwrap().bytes()).unwrap();
                state["applied"] = json!({"state_sample": 2, "song": "song-184", "sound": "buffering",
                    "list": {"kind": "album", "id": "al-long"}, "muted": false});
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                    Payload::read(&serde_json::to_vec(&json!({"done": true, "state": state})).unwrap()).unwrap());
                carried = true;
            }
            Some((LiveAsk::Look(_), _)) if !carried => rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                measured(&p74_den(&rig, 1, true, Some((61_000 + at - 1_100) as f64 / 1000.0)), facts(2, "playing", Some(61_000 + at - 1_100)))),
            Some((LiveAsk::Look(_), _)) => {
                held.get_or_insert(frame);
                continue;
            }
            _ => continue,
        }
        let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
        let name = if carried { "seek carried out: \"done\", buffering, no position" } else { "seek: Den looked at" };
        // (The bar stands where it was let go until Den says where it is.)
        states.push((name.to_owned(), Bar::At(180_000), out.snapshot.clone()));
        queue.extend(sends(&out));
        at += 50;
    }
    assert!(carried, "Den carried out the seek");
    // The Full after the seek, held back until now: the bar is the Full's from here.
    // The Full after the seek: answered when core asks for it (steering, core may not ask
    // within the second; the PC's Full then comes as its own state, as a PC tells a change).
    // `den(at)` and `position(at)` are Den and its position at that moment.
    let full_of = |rig: &mut Rig, den: &dyn Fn(&Rig, u64) -> LiveState, position: &dyn Fn(u64) -> u64, mut at: u64, name: &str, song: &str,
                   states: &mut Vec<(String, Bar, Value)>, held: &mut Option<ToPeer>| {
        let until = at + 1_000;
        while held.is_none() && at < until {
            let out = rig.turn(at, Event::Tick, stopped(), &no_command, &|| None);
            *held = sends(&out).find(|frame| matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Look(_), _))));
            at += 100;
        }
        let mut applied = facts(9, "playing", Some(position(at)));
        applied["song"] = song.into();
        let full = measured(&den(rig, at), applied);
        match held.take() {
            Some(look) => rig.dispatch(PeerKind::Answer, look.nonce, look.number, full),
            None => rig.dispatch(PeerKind::State, Nonce::from_bytes([66; 16]), None, full),
        }
        let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
        states.push((name.to_owned(), Bar::At(position(at)), out.snapshot.clone()));
    };
    // (Every turn's asks for a Full are caught, to be answered as the Full after the seek.)
    let turn = |rig: &mut Rig, at: u64, event: Event, held: &mut Option<ToPeer>| {
        let out = rig.turn(at, event, stopped(), &no_command, &|| None);
        for frame in sends(&out) {
            if matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Look(_), _))) {
                held.get_or_insert(frame);
            }
        }
        out
    };
    match then {
        InHold::Nothing => {
            let den = p74_den(&rig, 2, true, None);
            push(&mut rig, 62, den, facts(3, "playing", Some(180_000 + at - 1_250)));
            let out = turn(&mut rig, at, Event::Ingress, &mut held);
            states.push(("the state push with the new position".to_owned(), Bar::At(180_000 + at - 1_250), out.snapshot.clone()));
            full_of(&mut rig, &|rig, at| p74_den(rig, 2, true, Some((180_000 + at - 1_250) as f64 / 1000.0)), &|at| 180_000 + at - 1_250,
                at + 200, "the Full after the seek", "song-184", &mut states, &mut held);
        }
        InHold::PausedOnPc => {
            // Den paused on the PC itself, 50 ms after carrying out the seek: where Den stopped.
            let den = p74_den(&rig, 3, false, None);
            push(&mut rig, 62, den, facts(3, "paused", Some(180_050)));
            let out = turn(&mut rig, at, Event::Ingress, &mut held);
            states.push(("paused on the PC inside the hold".to_owned(), Bar::At(180_050), out.snapshot.clone()));
            let later = turn(&mut rig, at + 500, Event::Tick, &mut held);
            states.push(("paused, half a second on".to_owned(), Bar::At(180_050), later.snapshot.clone()));
            full_of(&mut rig, &|rig, _| p74_den(rig, 3, false, Some(180.05)), &|_| 180_050, at + 700, "the Full, paused", "song-184", &mut states, &mut held);
        }
        InHold::SeekOnPc => {
            // Someone at the PC seeks it to 0:30 just after: the bar is the PC's, not the let-go place.
            let den = p74_den(&rig, 3, true, None);
            push(&mut rig, 62, den, facts(3, "playing", Some(30_000)));
            let out = turn(&mut rig, at, Event::Ingress, &mut held);
            states.push(("sought on the PC inside the hold".to_owned(), Bar::At(30_000), out.snapshot.clone()));
            let later = turn(&mut rig, at + 500, Event::Tick, &mut held);
            states.push(("sought on the PC, half a second on".to_owned(), Bar::At(30_500), later.snapshot.clone()));
            let pc_seek = at;
            full_of(&mut rig, &|rig, now| p74_den(rig, 3, true, Some((30_000 + now - pc_seek) as f64 / 1000.0)), &|now| 30_000 + now - pc_seek,
                at + 700, "the Full after the PC's seek", "song-184", &mut states, &mut held);
        }
        InHold::NextOnPc => {
            // The PC goes on to the next song by itself just after: the new song, from 0:00.
            let mut facts_b = facts(3, "starting", Some(0));
            facts_b["song"] = "song-201".into();
            let den = p74_den_on_b(&rig, 3, None);
            push(&mut rig, 62, den, facts_b);
            let out = turn(&mut rig, at, Event::Ingress, &mut held);
            states.push(("next on the PC inside the hold, its Full not yet in".to_owned(), Bar::NewSong, out.snapshot.clone()));
            let next = at;
            full_of(&mut rig, &|rig, now| p74_den_on_b(rig, 3, Some((now - next) as f64 / 1000.0)), &|now| now - next,
                at, "the new song's Full", "song-201", &mut states, &mut held);
        }
        InHold::Refused => unreachable!(),
    }
    states
}

/// P74 second closing round, S-A: every state of every path gives the bar the players must show
/// (`expect`, within 100 ms), and the screens' tests paint the same states (written to
/// `app/src/test/resources/link/p74-followed-seek.json` with `NEXUS_BLESS=1`; checked here to be
/// what the bridge gives today). The stray frame: Den's "done, buffering, no position" answer to
/// the seek drew the painted Full's clock from before the seek (1:01) for that turn.
#[test]
fn a_seek_on_the_followed_player_shows_the_bridges_hold_on_every_path() {
    let mut file = serde_json::Map::new();
    let mut failed = Vec::new();
    for one_host in [true, false] {
        let mode = if one_host { "one_host" } else { "steer" };
        let mut cases = serde_json::Map::new();
        // (Steering, core asks for no Full after a seek and the PC's own changes do not end the
        // hold: the three paths inside the hold are one-host's here; see the P74 report.)
        let paths: &[InHold] = if one_host { &[InHold::Nothing, InHold::Refused, InHold::PausedOnPc, InHold::SeekOnPc, InHold::NextOnPc] }
            else { &[InHold::Nothing, InHold::Refused] };
        for &then in paths {
            let states = p74_seek(one_host, then);
            for (name, expect, snapshot) in &states {
                let shown = snapshot["remote"]["position_ms"].as_u64();
                let preview = snapshot["remote_preview"].is_object();
                let right = match expect {
                    Bar::At(at) => !preview && shown.is_some_and(|shown| shown.abs_diff(*at) <= 100),
                    Bar::NewSong => preview,
                    Bar::NotHeld => shown.is_none_or(|shown| shown < 170_000),
                };
                if !right {
                    failed.push(format!("{mode} {then:?}, {name}: the bar at {shown:?} (preview {preview}), not {expect:?}"));
                }
            }
            cases.insert(format!("{then:?}"), Value::Array(states.iter()
                .map(|(name, expect, snapshot)| json!({"state": name, "snapshot": snapshot, "expect": match expect {
                    Bar::At(at) => json!({"at_ms": at}), Bar::NewSong => json!("new_song"), Bar::NotHeld => json!("not_held") }}))
                .collect()));
        }
        file.insert(mode.into(), Value::Object(cases));
    }
    assert!(failed.is_empty(), "{}", failed.join("\n"));
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/test/resources/link/p74-followed-seek.json");
    let written = format!("{}\n", serde_json::to_string(&Value::Object(file)).unwrap());
    if std::env::var_os("NEXUS_BLESS").is_some() {
        std::fs::write(&path, &written).unwrap();
    }
    let kept = std::fs::read_to_string(&path).unwrap_or_default();
    assert!(kept == written, "{} is not what the bridge gives today: run this test with NEXUS_BLESS=1 and commit it", path.display());
}

/// P74 third round (M1): what Den does with the seeks it is sent, and what happens before the Full
/// for the first one comes.
#[derive(Clone, Copy, PartialEq, Debug)]
enum Seeks { Carried, SecondRefused, HostChanges, SongChanges, PcSeeks, FullTooLate, OtherQueue }

/// Seeks let go one after another on the followed player (one-host), each before the PC's Full
/// for the first has come: at once, before Den has answered the first (each pressed on the view
/// the screen then has), or with `after_done` once Den has answered each "done". Den carries out each seek it is sent as the walk's PC did ("done",
/// buffering, no position), refusing the second "changed" with `SecondRefused`; it answers core's
/// asks for a Full only after the last let go, at the place of the last seek it carried out (on
/// another song with `SongChanges`; never, with Annex the host, with `HostChanges`). P74b: with
/// `PcSeeks` someone at the PC seeks it to 2:30 after the lets, before the Full (a summary of the
/// same entry, a newer version); with `FullTooLate` the Full comes 3.1 s after the last let go;
/// with `OtherQueue` the Full is of the same song in another queue (number 10, not 9). Gives each
/// turn's bar (ms, `None` with the new song painted as a preview), the seeks Den was sent, in
/// order, and what was said.
fn p74_seeks(lets: &[f64], then: Seeks, after_done: bool) -> (Vec<(String, Option<u64>)>, Vec<f64>, Vec<String>) {
    use nexus_core::link::host::Heard;
    let (mut rig, device, view) = p74_den_painted(61.0);
    let mut bars = Vec::new();
    let mut sent = Vec::new();
    let mut words = Vec::new();
    let mut generation = 1;
    let mut place = 61.0;
    let mut held: Vec<ToPeer> = Vec::new();
    let mut at = 1_200;
    let mut handle = view;
    let record = |out: &Output, name: String, bars: &mut Vec<(String, Option<u64>)>, words: &mut Vec<String>| {
        let preview = out.snapshot["remote_preview"].is_object();
        bars.push((name, if preview { None } else { out.snapshot["remote"]["position_ms"].as_u64() }));
        words.extend(said(out));
    };
    // Den's frames: seeks carried out (or the second refused), Looks before any seek answered
    // with Den's Full as it plays, later Looks held until `release`.
    let answer = |rig: &mut Rig, frames: Vec<ToPeer>, release: bool, sent: &mut Vec<f64>, held: &mut Vec<ToPeer>,
                      generation: &mut u64, place: &mut f64| {
        for frame in frames {
            match LiveAsk::read(&frame.payload) {
                Some((LiveAsk::Do { command: Command::Seek { to }, against }, _)) => {
                    sent.push(to);
                    // As a PC: a seek quoting a version older than its own is refused "changed".
                    if against.at.generation < *generation || then == Seeks::SecondRefused && sent.len() == 2 {
                        rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, LiveAnswer::Refused(Why::Changed).payload().unwrap());
                    } else {
                        *generation += 1;
                        *place = to;
                        let mut state: Value = serde_json::from_slice(p74_den(rig, *generation, true, None).payload().unwrap().bytes()).unwrap();
                        state["applied"] = json!({"state_sample": *generation, "song": "song-184", "sound": "buffering",
                            "list": {"kind": "album", "id": "al-long"}, "muted": false});
                        rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                            Payload::read(&serde_json::to_vec(&json!({"done": true, "state": state})).unwrap()).unwrap());
                    }
                }
                Some((LiveAsk::Look(_), _)) if sent.is_empty() => rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                    measured(&p74_den(rig, *generation, true, Some(*place)), p74_facts(102, *generation, "playing"))),
                Some((LiveAsk::Look(_), _)) if release => {
                    let mut full = if then == Seeks::SongChanges { p74_den_on_b(rig, *generation + 1, Some(0.0)) }
                        else { p74_den(rig, *generation, true, Some(*place)) };
                    if then == Seeks::OtherQueue {
                        full.against.queue_number = 10;
                    }
                    let mut facts = p74_facts(102, *generation + 10, "playing");
                    facts["position_ms"] = ((*place * 1000.0) as u64).into();
                    if then == Seeks::SongChanges { facts["song"] = "song-201".into(); facts["position_ms"] = 0.into(); }
                    rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, measured(&full, facts));
                }
                Some((LiveAsk::Look(_), _)) => held.push(frame),
                _ => {}
            }
        }
    };
    for (i, to) in lets.iter().enumerate() {
        let out = rig.turn(at, host_press(device, handle, json!({"seek": to})), stopped(), &no_command, &|| None);
        record(&out, format!("let go at {to}"), &mut bars, &mut words);
        let mut frames: Vec<ToPeer> = sends(&out).collect();
        if let Some(shown) = out.snapshot["remote"]["handle"].as_u64() { handle = shown; }
        if !after_done {
            held.extend(frames);
            at += 50;
            continue;
        }
        // Den answers what it was sent before the next seek is let go (the first is carried out).
        for _ in 0..2 {
            at += 50;
            answer(&mut rig, std::mem::take(&mut frames), false, &mut sent, &mut held, &mut generation, &mut place);
            let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
            record(&out, format!("after seek {}", i + 1), &mut bars, &mut words);
            frames = sends(&out).collect();
            if let Some(shown) = out.snapshot["remote"]["handle"].as_u64() { handle = shown; }
        }
        held.extend(frames.into_iter().filter(|frame| matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Look(_), _)))));
    }
    if then == Seeks::HostChanges {
        let annex = annex_joins(&rig);
        test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
            line: LINE,
            word: line::Word { n: 2, device: Some(annex), act: Act::new(78), away: false, car: false, seen: 0 },
        }));
    }
    if then == Seeks::PcSeeks {
        // Someone at the PC seeks it to 2:30 itself: a summary of the same entry, a newer version.
        at += 50;
        generation += 1;
        place = 150.0;
        let mut facts = p74_facts(102, generation + 5, "playing");
        facts["position_ms"] = 150_000.into();
        facts["sound_notice"] = true.into();
        rig.dispatch(PeerKind::State, Nonce::from_bytes([62; 16]), None, measured(&p74_den(&rig, generation, true, None), facts));
        let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
        record(&out, "the PC seeks itself to 150".to_owned(), &mut bars, &mut words);
        held.extend(sends(&out).filter(|frame| matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Look(_), _)))));
    }
    if then == Seeks::FullTooLate {
        at += 3_100;
        let out = rig.turn(at, Event::Tick, stopped(), &no_command, &|| None);
        record(&out, "3.1 s on, no Full yet".to_owned(), &mut bars, &mut words);
        held.extend(sends(&out).filter(|frame| matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Look(_), _)))));
    }
    let before = sent.len();
    // The Full after the seeks; then whatever follows, answered as it comes.
    let mut frames = std::mem::take(&mut held);
    for step in 0..14 {
        at += 50;
        let release = then != Seeks::HostChanges;
        answer(&mut rig, std::mem::take(&mut frames), release, &mut sent, &mut held, &mut generation, &mut place);
        let event = if step % 3 == 2 { Event::Tick } else { Event::Ingress };
        let out = rig.turn(at, event, stopped(), &no_command, &|| None);
        record(&out, format!("after the Full, {step}"), &mut bars, &mut words);
        frames = sends(&out).collect();
        frames.extend(std::mem::take(&mut held).into_iter().filter(|_| release));
    }
    if matches!(then, Seeks::HostChanges | Seeks::SongChanges | Seeks::OtherQueue) {
        assert_eq!(&sent[before..], &[] as &[f64], "nothing sent once the host or the song changed: {sent:?}");
    }
    (bars, sent, words)
}

fn p74_bars_from(bars: &[(String, Option<u64>)], from: usize) -> String {
    bars[from..].iter().map(|(name, bar)| format!("{name}: {bar:?}")).collect::<Vec<_>>().join("; ")
}

/// P74 third round, T1 and T2, through core's chaining (P74b: let go before Den's "done", so the
/// press is not on a view core counts as older and the bridge's waiting seek is not used): a
/// second seek refused by the PC: the bar never goes back to the place from before the first seek
/// (1:01), and the second is not lost without a word.
#[test]
fn core_chains_a_second_seek_let_go_before_the_firsts_done_and_its_refusal_never_shows_the_old_place() {
    let (bars, sent, words) = p74_seeks(&[180.0, 190.0], Seeks::SecondRefused, false);
    let old: Vec<_> = bars.iter().skip(1).filter(|(_, bar)| bar.is_some_and(|bar| bar < 170_000)).collect();
    assert!(old.is_empty(), "the bar showed the old place: {old:?}; all: {}", p74_bars_from(&bars, 0));
    assert_eq!(sent.len(), 2, "both seeks went to Den: {sent:?}");
    let last = bars.last().unwrap().1.unwrap();
    assert!(last.abs_diff(180_000) <= 2_000, "the bar ends where Den is (3:00), not {last}: {}", p74_bars_from(&bars, 0));
    assert!(!words.is_empty(), "the refused second seek is said: {}", p74_bars_from(&bars, 0));
}

/// P74 third round, T2, through core's chaining (let go before Den's "done"): both carried out, the
/// bar ending at the second place.
#[test]
fn core_chains_a_second_seek_let_go_before_the_firsts_done() {
    let (bars, sent, words) = p74_seeks(&[180.0, 190.0], Seeks::Carried, false);
    assert_eq!(sent, vec![180.0, 190.0], "Den carried out both, in order: {}", p74_bars_from(&bars, 0));
    let old: Vec<_> = bars.iter().skip(1).filter(|(_, bar)| bar.is_some_and(|bar| bar < 170_000)).collect();
    assert!(old.is_empty(), "the bar showed the old place: {old:?}");
    let last = bars.last().unwrap().1.unwrap();
    assert!(last.abs_diff(190_000) <= 2_000, "the bar ends at 3:10, not {last}: {}", p74_bars_from(&bars, 0));
    assert!(words.is_empty(), "{words:?}");
}

/// P74 third round, T3, through core's chaining (let go before Den's "done"): three seeks in a row
/// end at the last place let go, and the bar stands meanwhile only at places let go.
#[test]
fn core_chains_three_seeks_let_go_before_the_firsts_done_to_the_last_place() {
    let (bars, sent, words) = p74_seeks(&[180.0, 190.0, 200.0], Seeks::Carried, false);
    assert_eq!(sent.first(), Some(&180.0), "{sent:?}");
    assert_eq!(sent.last(), Some(&200.0), "the last place let go is the last sent: {sent:?}");
    assert!(sent.len() <= 2, "at most one seek waits, the newest: {sent:?}");
    let stray: Vec<_> = bars.iter().skip(1).filter(|(_, bar)| bar.is_some_and(|bar|
        ![180_000, 190_000, 200_000].iter().any(|place: &u64| bar.abs_diff(*place) <= 2_000))).collect();
    assert!(stray.is_empty(), "the bar stood elsewhere than a place let go: {stray:?}");
    let last = bars.last().unwrap().1.unwrap();
    assert!(last.abs_diff(200_000) <= 2_000, "the bar ends at 3:20, not {last}: {}", p74_bars_from(&bars, 0));
    assert!(words.is_empty(), "{words:?}");
}

/// P74 third round, T2: the same once Den has answered the first "done" (the screen then holds a
/// view core counts as older, and core refused the second at once: "That control was for an older
/// player view").
#[test]
fn a_second_seek_let_go_after_the_first_is_done_is_carried_out_after_the_firsts_full() {
    let (bars, sent, words) = p74_seeks(&[180.0, 190.0], Seeks::Carried, true);
    assert_eq!(sent, vec![180.0, 190.0], "Den carried out both, in order: {}; {words:?}", p74_bars_from(&bars, 0));
    // T3: from the second let go on, the bar stands where it was let go (or where Den then is),
    // never back at the first place (the walk on 6a525f97 showed 3:49 for 0.4 s after 6:42).
    let second = bars.iter().position(|(name, _)| name == "let go at 190").unwrap();
    // T3: in the window after the first "done" the bar stands where the first was let go; it does
    // not run on through the PC's summary and step back at the Full (6:36, 6:37, 6:36 on the walk).
    let ran: Vec<_> = bars[..second].iter().filter(|(_, bar)| *bar != Some(180_000)).collect();
    assert!(ran.is_empty(), "before the second let go the bar left 3:00: {ran:?}; all: {}", p74_bars_from(&bars, 0));
    let back: Vec<_> = bars[second..].iter().filter(|(_, bar)| bar.is_some_and(|bar| bar.abs_diff(190_000) > 2_000)).collect();
    assert!(back.is_empty(), "after the second let go the bar left 3:10: {back:?}; all: {}", p74_bars_from(&bars, 0));
    let last = bars.last().unwrap().1.unwrap();
    assert!(last.abs_diff(190_000) <= 2_000, "the bar ends at 3:10, not {last}: {}", p74_bars_from(&bars, 0));
    assert!(words.is_empty(), "{words:?}");
}

/// P74b F2 (T1, T2), through the bridge's waiting seek (the second let go after Den's "done"): sent
/// after the first's Full and refused by Den, the bar is at Den's place (3:00), never the place
/// from before the first (1:01), and the refusal is said once.
#[test]
fn a_waiting_seek_refused_when_sent_puts_the_bar_at_the_pcs_place_and_says_so_once() {
    let (bars, sent, words) = p74_seeks(&[180.0, 190.0], Seeks::SecondRefused, true);
    assert_eq!(sent, vec![180.0, 190.0], "the second was sent after the first's Full: {}", p74_bars_from(&bars, 0));
    let old: Vec<_> = bars.iter().skip(1).filter(|(_, bar)| bar.is_some_and(|bar| bar < 170_000)).collect();
    assert!(old.is_empty(), "the bar showed the old place: {old:?}");
    let last = bars.last().unwrap().1.unwrap();
    assert!(last.abs_diff(180_000) <= 2_000, "the bar ends where Den is (3:00), not {last}: {}; {words:?}", p74_bars_from(&bars, 0));
    assert_eq!(words.len(), 1, "the refusal is said once: {words:?}");
}

/// P74b F2 (T3), through the bridge's waiting seek: the second and third let go after Den's
/// "done"; the newest wins, one send after the first's Full, and from the third's let go the bar
/// is never at an older place.
#[test]
fn three_seeks_the_last_two_after_done_send_only_the_newest_and_the_bar_never_goes_back() {
    let (bars, sent, words) = p74_seeks(&[180.0, 190.0, 200.0], Seeks::Carried, true);
    assert_eq!(sent, vec![180.0, 200.0], "the first, then only the newest: {}", p74_bars_from(&bars, 0));
    let third = bars.iter().position(|(name, _)| name == "let go at 200").unwrap();
    let older: Vec<_> = bars[third..].iter().filter(|(_, bar)| bar.is_some_and(|bar| bar.abs_diff(200_000) > 2_000)).collect();
    assert!(older.is_empty(), "after the third let go the bar left 3:20: {older:?}; all: {}", p74_bars_from(&bars, 0));
    assert!(words.is_empty(), "{words:?}");
}

/// P74b F1 (a): a waiting seek whose first Full has not come within 3 s is dropped: not sent when
/// the Full comes later, the bar back at the first seek's place (3:00), and said once.
#[test]
fn a_seek_waiting_longer_than_three_seconds_is_dropped_and_said() {
    let (bars, sent, words) = p74_seeks(&[180.0, 190.0], Seeks::FullTooLate, true);
    assert_eq!(sent, vec![180.0], "the late Full does not send it: {}", p74_bars_from(&bars, 0));
    let late = bars.iter().position(|(name, _)| name == "3.1 s on, no Full yet").unwrap();
    let off: Vec<_> = bars[late..].iter().filter(|(_, bar)| bar.is_some_and(|bar| bar.abs_diff(180_000) > 2_000)).collect();
    assert!(off.is_empty(), "from the drop the bar is at the first seek's place: {off:?}; all: {}", p74_bars_from(&bars, 0));
    assert_eq!(words.len(), 1, "said once: {words:?}");
}

/// P74b F1 (b): while a seek waits, someone at the PC seeks it itself (a newer summary of the same
/// entry, not caused here): the PC's choice wins. The waiting seek is not sent, the bar goes to
/// the PC's place (2:30), and the person is told once with core's "changed" words.
#[test]
fn a_seek_waiting_when_the_pc_seeks_itself_gives_way_to_the_pcs_choice() {
    let (bars, sent, words) = p74_seeks(&[180.0, 190.0], Seeks::PcSeeks, true);
    assert_eq!(sent, vec![180.0], "the PC's newer choice is not overridden: {}", p74_bars_from(&bars, 0));
    let sought = bars.iter().position(|(name, _)| name == "the PC seeks itself to 150").unwrap();
    let off: Vec<_> = bars[sought..].iter().filter(|(_, bar)| bar.is_some_and(|bar| bar.abs_diff(150_000) > 2_000)).collect();
    assert!(off.is_empty(), "from the PC's seek the bar is at the PC's place: {off:?}; all: {}", p74_bars_from(&bars, 0));
    assert_eq!(words.len(), 1, "said once: {words:?}");
    assert!(words[0].contains("changed before that reached it"), "core's changed words: {words:?}");
}

/// P74b F3: a waiting seek is never sent to the same song as another queue's entry: the first's
/// Full is of the same song in another queue (the PC was given a new queue meanwhile).
#[test]
fn a_waiting_seek_is_not_sent_to_the_same_song_in_another_queue() {
    let (bars, sent, _) = p74_seeks(&[180.0, 190.0], Seeks::OtherQueue, true);
    assert_eq!(sent, vec![180.0], "nothing sent to the other queue's entry: {}", p74_bars_from(&bars, 0));
}

/// P74 third round, T2's bound: a seek waiting when the PC stops being the host is dropped with the
/// hold, and nothing is sent to Den or to the new host.
#[test]
fn a_waiting_seek_is_dropped_when_the_host_changes() {
    let (_, sent, _) = p74_seeks(&[180.0, 190.0], Seeks::HostChanges, true);
    assert!(!sent.contains(&190.0), "the waiting seek was not sent: {sent:?}");
}

/// P74 third round, T2's bound: a seek waiting when the PC's Full comes on another song is dropped:
/// it is never sent to a song other than the one it was let go on.
#[test]
fn a_waiting_seek_is_dropped_when_the_song_changes() {
    let (bars, sent, _) = p74_seeks(&[180.0, 190.0], Seeks::SongChanges, true);
    assert!(!sent.contains(&190.0), "the waiting seek was not sent to the next song: {sent:?}; {}", p74_bars_from(&bars, 0));
}

/// P74 R8: a seek core refuses (pressed on a Full older than one Den has since told) does not hold
/// the bar where it was let go.
#[test]
fn a_seek_refused_does_not_hold_the_bar() {
    let (mut rig, device, view) = p74_den_painted(61.0);
    // Den moves on by itself (another queue) before the press: core refuses the seek on the old view.
    let mut moved = p74_den(&rig, 2, true, Some(10.0));
    moved.against.queue_number = 10;
    rig.dispatch(PeerKind::State, Nonce::from_bytes([61; 16]), None, measured(&moved, p74_facts(102, 2, "playing")));
    rig.turn(1_150, Event::Ingress, stopped(), &no_command, &|| None);
    let seek = rig.turn(1_200, Event::HostControl { list: None, summary: None, view: Some(view), device: Some(device),
        action: ScreenAction::Transport(Press::Seek(180.0)) }, stopped(), &no_command, &|| None);
    let later = rig.turn(1_300, Event::Tick, stopped(), &no_command, &|| None);
    for out in [&seek, &later] {
        let position = out.snapshot["remote"]["position_ms"].as_u64().unwrap_or(0);
        assert!(position < 170_000, "a refused seek holds the bar at {position}: {:?}", out.effects);
    }
}

/// P74 R11: with repeat-one (or the same song queued next), a Next pressed here is answered with a
/// summary naming the very same song. Core's summary names the song, not its place in the queue,
/// so the bridge does not guess: after a Next it is another entry, painted as the new song with its
/// clock from 0:00 (a preview), never the older Full's up-next list and clock running on.
#[test]
fn a_next_to_the_same_song_is_another_entry() {
    let (mut rig, device, view) = p74_den_painted(200.0);
    let next = rig.turn(1_200, host_press(device, view, json!("next")), stopped(), &no_command, &|| None);
    let mut queue: VecDeque<ToPeer> = sends(&next).collect();
    let mut at = 1_250;
    let mut after = None;
    while let Some(frame) = queue.pop_front() {
        match LiveAsk::read(&frame.payload) {
            Some((LiveAsk::Do { command, .. }, _)) => {
                assert_eq!(command, Command::Next);
                // Den plays the same song again from the start (repeat-one): same song, newer version.
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, exact_reply(&p74_den(&rig, 2, true, None)));
                let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
                after = Some(out);
                break;
            }
            Some((LiveAsk::Look(_), _)) => rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                measured(&p74_den(&rig, 1, true, Some(200.1)), p74_facts(102, 2, "playing"))),
            _ => continue,
        }
        let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
        queue.extend(sends(&out));
        at += 50;
    }
    let after = after.expect("Den carried out the Next");
    assert!(after.snapshot["remote_summary"].is_object(), "core's summary came: {}", after.snapshot);
    assert!(after.snapshot["remote"]["lines_current"].is_null(), "the older Full is not painted as the same entry: {}", after.snapshot["remote"]);
    assert_eq!(after.snapshot["remote_preview"]["title"], "North Arcade", "the new entry is painted as itself: {}", after.snapshot);
}

/// P79b B3 (the read's NOTE 3): a Next pressed here that Den refuses without moving (`why`), then
/// then a seek let go here on that entry and carried out: each turn's (time, entry number, preview
/// painted, where the bar stands). (A drag under way in the app is kept while the entry holds.)
fn p79b_refused_next(why: Why) -> Vec<(u64, Option<u64>, bool, u64)> {
    let (mut rig, device, view) = p74_den_painted(200.0);
    let mut generation = 1;
    let mut place = 200.0;
    let mut turns = Vec::new();
    let note = |at: u64, out: &Output, turns: &mut Vec<(u64, Option<u64>, bool, u64)>| {
        let remote = &out.snapshot["remote"];
        if remote.is_object() {
            turns.push((at, remote["entry"].as_u64(), out.snapshot["remote_preview"].is_object(),
                remote["position_ms"].as_u64().unwrap_or(0)));
        }
    };
    let next = rig.turn(1_200, host_press(device, view, json!("next")), stopped(), &no_command, &|| None);
    note(1_200, &next, &mut turns);
    let mut queue: VecDeque<ToPeer> = sends(&next).collect();
    let mut at = 1_250;
    let mut seeked = false;
    let mut handle = next.snapshot["remote"]["handle"].as_u64();
    while at < 6_000 {
        let mut answered = false;
        while let Some(frame) = queue.pop_front() {
            answered = true;
            match LiveAsk::read(&frame.payload) {
                Some((LiveAsk::Do { command: Command::Next, .. }, _)) => {
                    // Den does not move: it refuses the Next.
                    rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, LiveAnswer::Refused(why).payload().unwrap());
                }
                Some((LiveAsk::Do { command: Command::Seek { to }, against }, _)) => {
                    assert_eq!(against.at.generation, generation, "the seek is sent on Den's version");
                    generation += 1;
                    place = to;
                    let mut state: Value = serde_json::from_slice(p74_den(&rig, generation, true, None).payload().unwrap().bytes()).unwrap();
                    state["applied"] = json!({"state_sample": generation + 5, "song": "song-184", "sound": "buffering",
                        "list": {"kind": "album", "id": "al-long"}, "muted": false});
                    rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                        Payload::read(&serde_json::to_vec(&json!({"done": true, "state": state})).unwrap()).unwrap());
                }
                Some((LiveAsk::Look(_), _)) => {
                    let mut facts = p74_facts(102, generation + 10, "playing");
                    facts["position_ms"] = ((place * 1000.0) as u64).into();
                    rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                        measured(&p74_den(&rig, generation, true, Some(place)), facts));
                }
                _ => {}
            }
        }
        let out = if !seeked && at >= 2_000 {
            // The person lets go a seek on the same Full, the Next's refusal said.
            seeked = true;
            let view = handle.expect("the Full is painted");
            rig.turn(at, Event::HostControl { list: None, summary: None, view: Some(view), device: Some(device),
                action: ScreenAction::Transport(Press::Seek(300.0)) }, stopped(), &no_command, &|| None)
        } else if answered {
            rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None)
        } else {
            rig.turn(at, Event::Tick, stopped(), &no_command, &|| None)
        };
        note(at, &out, &mut turns);
        handle = out.snapshot["remote"]["handle"].as_u64().or(handle);
        queue.extend(sends(&out));
        at += 50;
    }
    assert_eq!(generation, 2, "Den carried out the seek: {turns:?}");
    turns
}

/// P79b B3 (NOTE 3): when Den refuses a Next pressed here without moving, the bar's entry does not
/// change because of it: the Full the seek let go next brings keeps the entry (a second drag under
/// way is kept), and the seek's summary is painted on the Full, not as a new entry.
#[test]
fn a_refused_next_does_not_change_the_bars_entry() {
    for why in [Why::Cannot, Why::Changed] {
        let turns = p79b_refused_next(why);
        let first = turns[0].1;
        assert!(first.is_some(), "{why:?}: an entry painted: {turns:?}");
        assert!(turns.iter().all(|turn| turn.1 == first), "{why:?}: the entry moved after a refused Next: {turns:?}");
        assert!(turns.iter().all(|turn| !turn.2), "{why:?}: a preview (a new entry) painted after a refused Next: {turns:?}");
        assert!(turns.last().unwrap().3 >= 300_000, "{why:?}: the bar ends at the seek: {turns:?}");
    }
}

/// P79b B4: what moves the seek bar's entry (the read's NOTE 5).
#[derive(Clone, Copy, Debug, PartialEq)]
enum EntryMove { NextHereSameSong { answered: bool }, QueueReplaced { pushed: bool }, AnotherHost }

/// P79b B4: Den painted on A ("North Arcade", song-184, queue 9) at 3:20, then `change`, each with
/// the PC's real frames: a Next pressed here that Den carries out onto the same song again (its
/// "done" carries no Full; or, that "done" lost on the way, only the Full of core's next look); Den's queue replaced by one starting with the same song (a pushed
/// state, then its Full; or, the push lost on the way, only the Full of core's next look); or Annex taking the music, playing the same song in a queue numbered 9
/// as well. Each turn's (time, entry number, preview painted, the device painted).
fn p79b_entry_after(change: EntryMove) -> Vec<(u64, Option<u64>, bool, Option<u64>)> {
    use nexus_core::link::host::Heard;
    let (mut rig, device, view) = p74_den_painted(200.0);
    let annex_place = PlaceId::from_bytes([3; 16]);
    let mut annex = None;
    let mut generation = 1;
    let mut queue = 9;
    let mut place = 200.0;
    let mut turns = Vec::new();
    let note = |at: u64, out: &Output, turns: &mut Vec<(u64, Option<u64>, bool, Option<u64>)>| {
        let remote = &out.snapshot["remote"];
        if remote.is_object() {
            turns.push((at, remote["entry"].as_u64(), out.snapshot["remote_preview"].is_object(),
                out.snapshot["host"]["shown"]["there"]["device"].as_u64()));
        }
    };
    let den_at = |rig: &Rig, generation: u64, queue: u64, full: Option<f64>| {
        let mut state = p74_den(rig, generation, true, full);
        state.against.queue_number = queue;
        state
    };
    let first = rig.turn(1_200, Event::Tick, stopped(), &no_command, &|| None);
    note(1_200, &first, &mut turns);
    let out = match change {
        EntryMove::NextHereSameSong { .. } => rig.turn(1_250, host_press(device, view, json!("next")), stopped(), &no_command, &|| None),
        EntryMove::QueueReplaced { pushed } => {
            generation += 1;
            queue = 10;
            place = 0.0;
            let mut facts = p74_facts(102, generation + 5, "playing");
            facts["position_ms"] = 0.into();
            facts["sound_notice"] = true.into();
            if pushed {
                rig.dispatch(PeerKind::State, Nonce::from_bytes([64; 16]), None, measured(&den_at(&rig, generation, queue, None), facts));
            }
            rig.turn(1_250, if pushed { Event::Ingress } else { Event::Tick }, stopped(), &no_command, &|| None)
        }
        EntryMove::AnotherHost => {
            let joined = annex_joins(&rig);
            annex = Some(joined);
            test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
                line: LINE,
                word: line::Word { n: 2, device: Some(joined), act: Act::new(78), away: false, car: false, seen: 0 },
            }));
            place = 30.0;
            rig.turn(1_250, Event::Ingress, stopped(), &no_command, &|| None)
        }
    };
    note(1_250, &out, &mut turns);
    let mut frames: VecDeque<ToPeer> = sends(&out).collect();
    let mut at = 1_300;
    // (Past core's next look, 5 s on, for a change pushed without its Full.)
    while at < 8_000 {
        let answered = !frames.is_empty();
        while let Some(frame) = frames.pop_front() {
            let from_annex = annex.filter(|_| frame.to == annex_place);
            let reply = |kind: PeerKind, payload: Payload| match from_annex {
                Some(device) => {
                    let peer = LivePeer { line: LINE, place: annex_place, device };
                    test_dispatch(rig.machine, peer, &FromPeer { from: annex_place, device, kind, nonce: frame.nonce, number: frame.number, payload });
                }
                None => rig.dispatch(kind, frame.nonce, frame.number, payload),
            };
            match LiveAsk::read(&frame.payload) {
                Some((LiveAsk::Do { command: Command::Next, against }, _)) => {
                    assert_eq!(against.at.generation, generation);
                    // Repeat-one: Den plays the same song again from the start.
                    generation += 1;
                    place = 0.0;
                    let state: Value = serde_json::from_slice(den_at(&rig, generation, queue, None).payload().unwrap().bytes()).unwrap();
                    if change != (EntryMove::NextHereSameSong { answered: false }) {
                        reply(PeerKind::Answer, Payload::read(&serde_json::to_vec(&json!({"done": true, "state": state})).unwrap()).unwrap());
                    }
                }
                Some((LiveAsk::Look(_), _)) => {
                    let mut facts = p74_facts(102, generation + 10, "playing");
                    facts["position_ms"] = ((place * 1000.0) as u64).into();
                    let state = if from_annex.is_some() { den_at(&rig, 1, 9, Some(place)) } else { den_at(&rig, generation, queue, Some(place)) };
                    reply(PeerKind::Answer, measured(&state, facts));
                }
                _ => {}
            }
        }
        let out = rig.turn(at, if answered { Event::Ingress } else { Event::Tick }, stopped(), &no_command, &|| None);
        note(at, &out, &mut turns);
        frames.extend(sends(&out));
        at += 50;
    }
    turns
}

/// P79b B4: the entry number moves for a Next pressed here onto the same song (repeat-one), for a
/// queue replaced by one starting with the same song, and for another device becoming the host
/// playing the same song: a drag begun on the entry before is not carried onto the new one. It
/// holds before the change, and stands on the new entry's Full once that is painted.
#[test]
fn the_bars_entry_moves_for_a_next_here_a_replaced_queue_and_another_host() {
    let changes = [EntryMove::NextHereSameSong { answered: true }, EntryMove::NextHereSameSong { answered: false }, EntryMove::QueueReplaced { pushed: true },
        EntryMove::QueueReplaced { pushed: false }, EntryMove::AnotherHost];
    for change in changes {
        let turns = p79b_entry_after(change);
        let before = turns[0].1.expect("an entry painted");
        let last = turns.last().unwrap();
        assert!(!last.2, "{change:?}: the new entry's Full is painted at the end: {turns:?}");
        assert!(last.1.is_some_and(|entry| entry > before), "{change:?}: the entry moved: {turns:?}");
        if change == EntryMove::AnotherHost {
            assert_eq!(last.3, Some(3), "Annex is painted: {turns:?}");
        }
        // Once the new entry's Full is painted (no preview over it), the entry stands.
        let settled = turns.iter().rposition(|turn| turn.2 || turn.1 != last.1).map_or(0, |i| i + 1);
        assert!(settled < turns.len() - 10, "{change:?}: the entry stood on the new Full: {turns:?}");
    }
}

/// P74 R11: the painted song reaches its end (599 s of 600) and Den then says it plays the same
/// song again (repeat-one: a newer version, the same song). Another entry, as after a Next.
#[test]
fn the_same_song_again_after_its_end_is_another_entry() {
    let (mut rig, _, _) = p74_den_painted(598.0);
    let near_end = rig.turn(2_200, Event::Tick, stopped(), &no_command, &|| None);
    assert!(near_end.snapshot["remote"]["position_ms"].as_u64().unwrap() >= 599_000, "{}", near_end.snapshot["remote"]);
    let mut facts = p74_facts(102, 2, "starting");
    facts["position_ms"] = 0.into();
    facts["sound_notice"] = true.into();
    rig.dispatch(PeerKind::State, Nonce::from_bytes([62; 16]), None, measured(&p74_den(&rig, 2, true, None), facts));
    let again = rig.turn(2_300, Event::Ingress, stopped(), &no_command, &|| None);
    assert!(again.snapshot["remote_summary"].is_object(), "core's summary came: {}", again.snapshot);
    assert!(again.snapshot["remote"]["lines_current"].is_null(), "not the same entry: {}", again.snapshot["remote"]);
    assert_eq!(again.snapshot["remote_preview"]["title"], "North Arcade");
}

/// Den on B ("Harbour Road", the next song of the same queue) at `generation`: the Brief a PC
/// answers a Next with (no Full), or with `full` its Full.
fn p74_den_on_b(rig: &Rig, generation: u64, full: Option<f64>) -> LiveState {
    let entry = |id: &str, title: &str| Entry {
        id: id.into(), title: title.into(), artist: "Fable".into(), album: "Long Hours".into(), duration: 480, queued: false,
    };
    live_state! {
        speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation, minute: 1 }, queue_number: 9 },
        busy: false, playing: true, title: "Harbour Road".into(), artist: "Fable".into(), steering: String::new(), can_set_volume: true,
        full: full.map(|position| Full {
            position, volume: 0.8, context: "Long Hours".into(),
            now: Some(entry("song-201", "Harbour Road")), queue: vec![entry("song-202", "Lantern Street")],
            ..Default::default()
        }),
        queue: None, can_start: None, intends: None, applied: None,
    }
}

/// P74 R10: the real states the players are given when the person presses Next on the player
/// they follow (one-host) or steer, and the Full of the next song is slow (held back two seconds,
/// as on mobile data): each turn's snapshot, named.
fn p74_next_with_a_slow_full(one_host: bool) -> Vec<(String, Value)> {
    let mask = if one_host { 102 } else { 119 };
    let (mut rig, press): (Rig, Box<dyn Fn(u64) -> Event>) = if one_host {
        let mut rig = Rig::new(Some(7));
        let opened = den_hosts(&mut rig, 200);
        let full = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).unwrap();
        rig.dispatch(PeerKind::Answer, full.nonce, full.number, measured(&p74_den(&rig, 1, true, Some(61.0)), p74_facts(mask, 1, "playing")));
        let device = rig.den.device.get();
        (rig, Box::new(move |view| host_press(device, view, json!("next"))))
    } else {
        let (rig, row, _, offer) = volume_rig();
        rig.dispatch(PeerKind::Answer, offer.nonce, offer.number, measured(&p74_den(&rig, 1, true, Some(61.0)), p74_facts(mask, 1, "playing")));
        (rig, Box::new(move |view| serde_json::from_value(json!({"steer_control": {
            "row": row, "view": view, "action": {"transport": "next"},
        }})).unwrap()))
    };
    let mut states = Vec::new();
    let mut at = 1_100;
    let first = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
    states.push(("playing".to_owned(), first.snapshot.clone()));
    let view = first.snapshot["remote"]["handle"].as_u64().expect("a Full painted");
    at += 400;
    let pressed = rig.turn(at, press(view), stopped(), &no_command, &|| None);
    states.push(("next pressed".to_owned(), pressed.snapshot.clone()));
    let mut queue: VecDeque<ToPeer> = sends(&pressed).collect();
    let mut held: Option<ToPeer> = None;
    let mut carried_at = None;
    at += 50;
    while let Some(frame) = queue.pop_front() {
        match LiveAsk::read(&frame.payload) {
            Some((LiveAsk::Do { command, .. }, _)) => {
                assert_eq!(command, Command::Next);
                // (A PC answers a command with an exact reply, no Full; then says B is starting.)
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, exact_reply(&p74_den_on_b(&rig, 2, None)));
                let mut facts = p74_facts(mask, 3, "starting");
                facts["song"] = "song-201".into();
                facts["position_ms"] = 0.into();
                facts["sound_notice"] = true.into();
                rig.dispatch(PeerKind::State, Nonce::from_bytes([65; 16]), None, measured(&p74_den_on_b(&rig, 2, None), facts));
                carried_at = Some(at);
            }
            Some((LiveAsk::Look(_), _)) if carried_at.is_none() => rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                measured(&p74_den(&rig, 1, true, Some(61.4)), p74_facts(mask, 2, "playing"))),
            Some((LiveAsk::Look(_), _)) => {
                held.get_or_insert(frame);
                continue;
            }
            _ => continue,
        }
        let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
        let name = if carried_at.is_some() { "next carried out, B's Full held back" } else { "next: Den looked at" };
        if carried_at.is_some() && states.iter().all(|(n, _)| n != name) {
            states.push((name.to_owned(), out.snapshot.clone()));
        }
        queue.extend(sends(&out));
        at += 50;
    }
    let carried_at = carried_at.expect("Den carried out the Next");
    for (offset, name) in [(1_000, "B's Full held back, 1 s on"), (2_000, "B's Full held back, 2 s on")] {
        let out = rig.turn(carried_at + offset, Event::Tick, stopped(), &no_command, &|| None);
        for frame in sends(&out) {
            if matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Look(_), _))) {
                held.get_or_insert(frame);
            }
        }
        states.push((name.to_owned(), out.snapshot.clone()));
    }
    // (Core asks for B's Full on its own pace: let its turns run until it does.)
    let mut later = carried_at + 2_000;
    while held.is_none() && later < carried_at + 20_000 {
        later += 500;
        let out = rig.turn(later, Event::Tick, stopped(), &no_command, &|| None);
        for frame in sends(&out) {
            if matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Look(_), _))) {
                held.get_or_insert(frame);
            }
        }
    }
    let look = held.expect("core asked for B's Full");
    let mut facts = p74_facts(mask, 4, "playing");
    facts["song"] = "song-201".into();
    facts["position_ms"] = 2_000.into();
    rig.dispatch(PeerKind::Answer, look.nonce, look.number, measured(&p74_den_on_b(&rig, 2, Some(2.0)), facts));
    let full = rig.turn(later + 50, Event::Ingress, stopped(), &no_command, &|| None);
    states.push(("B's Full".to_owned(), full.snapshot.clone()));
    states
}

/// P74 R10: on Next with a slow Full, the states `FollowedNextLayoutTest` paints (written with
/// `NEXUS_BLESS=1`; checked here to be what the bridge gives today). While B's Full is held back,
/// core's summary of B is painted as a preview over A's Full: B's title, and A's Full kept for the
/// last known look of everything else.
#[test]
fn a_next_with_a_slow_full_paints_the_new_song_over_the_last_full() {
    let mut file = serde_json::Map::new();
    let mut modes = Vec::new();
    for one_host in [true, false] {
        let mode = if one_host { "one_host" } else { "steer" };
        let states = p74_next_with_a_slow_full(one_host);
        file.insert(mode.into(), Value::Array(states.iter().map(|(name, snapshot)| json!({"state": name, "snapshot": snapshot})).collect()));
        modes.push((mode, states));
    }
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/test/resources/link/p74-followed-next.json");
    let written = format!("{{\n{}\n}}\n", file.iter().map(|(mode, states)| format!("{:?}: [\n{}\n]", mode,
        states.as_array().unwrap().iter().map(Value::to_string).collect::<Vec<_>>().join(",\n"))).collect::<Vec<_>>().join(",\n"));
    if std::env::var_os("NEXUS_BLESS").is_some() {
        std::fs::write(&path, &written).unwrap();
    }
    let kept = std::fs::read_to_string(&path).unwrap_or_default();
    for (mode, states) in modes {
        for (name, snapshot) in states.iter().filter(|(name, _)| name.contains("held back")) {
            assert_eq!(snapshot["remote_preview"]["title"], "Harbour Road", "{mode}, {name}: B is painted: {snapshot}");
            assert_eq!(snapshot["remote"]["view"]["player"]["full"]["now"]["title"], "North Arcade", "{mode}, {name}: A's Full is kept for the look");
        }
        let last = &states.last().unwrap().1;
        assert!(last["remote_preview"].is_null(), "{mode}: B's Full painted: {last}");
        assert_eq!(last["remote"]["view"]["player"]["full"]["now"]["title"], "Harbour Road", "{mode}");
    }
    assert!(kept == written, "{} is not what the bridge gives today: run this test with NEXUS_BLESS=1 and commit it", path.display());
}

/// P74 R18: an add made with no painted view held (the songs' own menu, say) goes to core while
/// the host is shown: never "That control was for an older player view…". With no host shown it
/// is refused in core's NOT_HERE words, and nothing is added anywhere.
#[test]
fn an_add_with_no_painted_view_goes_to_the_shown_host() {
    let mut rig = Rig::new(Some(7));
    let (device, _, at) = p74_paused_from_the_pc(&mut rig);
    let add = rig.turn(at, Event::HostControl { list: None, summary: None, device: Some(device), view: None,
        action: ScreenAction::QueueSongs { songs: vec!["willow".into()], next: false } }, stopped(), &no_command, &|| None);
    assert!(add.effects.iter().all(|effect| effect["say"] != words::STEERING_VIEW_CHANGED), "{:?}", add.effects);
    let later = rig.turn(at + 50, Event::Tick, stopped(), &no_command, &|| None);
    let adds = p74_adds(&[&add, &later]);
    assert_eq!(adds.len(), 1, "{adds:?}");
    assert_eq!(adds[0].0, rig.den.place);
    let none = Rig::new(Some(7));
    let mut none = none;
    let out = none.turn(1_000, Event::HostControl { list: None, summary: None, device: None, view: None,
        action: ScreenAction::QueueSongs { songs: vec!["willow".into()], next: true } }, stopped(), &no_command, &|| None);
    assert!(out.effects.iter().any(|effect| effect["say"] == words::NOT_HERE), "no host shown: {:?}", out.effects);
    assert!(p74_adds(&[&out]).is_empty());
}

/// P74 R9: in the window between a press carried out and the player's next Full (Den's Full held
/// stale, core's summary over it), the controls that stay pressable there, Play/Pause, Next and
/// Previous, go to core and are carried to Den: none meets core's older-view refusal ("That
/// control was for an older player view…"). (The window's other controls take no press at all:
/// `FollowedPressLayoutTest`.)
#[test]
fn the_controls_pressable_in_the_window_never_meet_the_older_view_refusal() {
    for (press, command) in [(json!({"play": true}), Command::Play), (json!("next"), Command::Next), (json!("previous"), Command::Previous)] {
        let mut rig = Rig::new(Some(7));
        let (device, view, at) = p74_paused_from_the_pc(&mut rig);
        let first = rig.turn(at, host_press(device, view, press.clone()), stopped(), &no_command, &|| None);
        let mut outs = vec![first];
        let mut queue: VecDeque<ToPeer> = sends(&outs[0]).collect();
        let mut t = at + 50;
        let mut sent = None;
        while let Some(frame) = queue.pop_front() {
            match LiveAsk::read(&frame.payload) {
                Some((LiveAsk::Do { command: given, .. }, _)) => {
                    sent = Some(given);
                    break;
                }
                Some((LiveAsk::Look(_), _)) => rig.dispatch(PeerKind::Answer, frame.nonce, frame.number,
                    measured(&p74_den(&rig, 2, false, Some(61.3)), p74_facts(102, 3, "paused"))),
                _ => continue,
            }
            let out = rig.turn(t, Event::Ingress, stopped(), &no_command, &|| None);
            queue.extend(sends(&out));
            outs.push(out);
            t += 50;
        }
        outs.push(rig.turn(t, Event::Tick, stopped(), &no_command, &|| None));
        for out in &outs {
            assert!(out.effects.iter().all(|effect| effect["say"] != words::STEERING_VIEW_CHANGED),
                "{press}: refused as an older view in the window: {:?}", out.effects);
        }
        assert_eq!(sent, Some(command), "{press} pressed in the window is carried to Den");
    }
}

// ---- P79: a second seek let go soon after the first, on the tester's timeline -------------------

/// What happened on one timeline of [`p79_two_seeks`].
struct P79Run {
    /// Each turn's bar after the second let go (ms of the turn, the bar), `None` for a preview.
    bars_after: Vec<(u64, Option<u64>)>,
    /// The seeks Den was sent, in order, and those it carried out.
    sent: Vec<f64>,
    carried: Vec<f64>,
    words: Vec<String>,
    /// Where Den is at the end.
    den_place: f64,
    /// Every turn, for a failure's message.
    trace: Vec<String>,
    /// The seek bar's entry number, every turn it was given (P79: the app keys the bar on it).
    entries: std::collections::BTreeSet<u64>,
    /// P79b: when the second drag began, and when words were said.
    grab_at: u64,
    said_at: Vec<u64>,
    /// Every turn's bar.
    bars: Vec<(u64, Option<u64>)>,
}

/// Something else on a [`p79_timeline`].
#[derive(Clone, Copy, PartialEq, Debug)]
enum P79Also {
    Nothing,
    /// Den's Fulls carry the next minute (a minute's end between its "done" and its Full).
    FullInTheNextMinute,
    /// Someone at the PC seeks it to 1:00 itself at this time (ms).
    PcSeeksAt(u64),
    /// The rig's PC (P79's walk): each leg 5 ms; it pushes its state (same version, its sound
    /// "playing" at its place, no Full) 18 ms after "done" and 80 ms after each Full.
    FastPcThatPushes,
    /// As `FastPcThatPushes`, with a screen `behind` ms behind the bridge (a drag captures the
    /// view painted that long before it begins: the walk's emulator), and its Fulls `full_late`
    /// ms later (the walk: the phone's Look went 120 ms after "done", paced by the Looks before
    /// it, so the Full came after a second let go).
    FastPcAnd { behind: u64, full_late: u64 },
    /// P79b: see [`Crossing`].
    Crossing(Crossing),
}

/// P79b (the read's S1): the first seek let go just after the phone's own routine Look has left
/// (so a Full is on its way back across it), with someone at the PC choosing in that moment.
#[derive(Clone, Copy, PartialEq, Debug)]
struct Crossing {
    /// The first seek is let go this many ms after the phone's first Look from 1.5 s.
    seek_after_look: u64,
    /// Someone at the PC chooses (Den's own time) this many ms after that Look left the phone:
    /// before the Look reaches Den (75 ms), so Den's Full is of its own choice, and before the
    /// phone's seek does, so Den refuses that seek "changed". Its summary push follows.
    pc: Option<(u64, PcChoice)>,
    /// Den's refusal of a seek is held this much more on its way back.
    refusal_late: u64,
    /// Den's "done" for the first seek is held and handed to the phone on the turn its next Full
    /// comes, `Some(true)` the Full first, `Some(false)` the "done" first; and the second drag is
    /// begun 50 ms before that turn and let go 30 ms after it.
    same_turn: Option<bool>,
    /// Den's "done" for the first seek never reaches the phone.
    done_lost: bool,
}

#[derive(Clone, Copy, PartialEq, Debug)]
enum PcChoice {
    /// A seek to 1:00 at the PC.
    Seek,
    /// Next at the PC, onto the same song again (repeat-one, or the song twice in a row): the same
    /// song and queue, a newer version, at 0:00.
    NextSameSong,
}

/// X18's B3 as the bridge sees it (one-host, the phone following Den). From 2:00 the first seek is let
/// go to 3:00; a second drag begins `gap_ms` after that let go, on the view the screen shows at
/// that moment (as `SeekBar` captures it), and is let go `drag_ms` later at 4:10. Each leg through
/// the relay takes 75 ms (X18: the PC answered 0.1 to 0.25 s after a let go), and every answer of
/// Den's is held `late_ms` more on its way back (a slow relay). Den is a PC: a seek quoting an
/// older generation than its own is refused "changed"; a seek carried out moves its generation
/// and is answered "done" (buffering, no place); a Look is answered with its Full at its place.
fn p79_two_seeks(gap_ms: u64, drag_ms: u64, late_ms: u64) -> P79Run {
    p79_timeline(gap_ms, drag_ms, late_ms, P79Also::Nothing)
}

fn p79_timeline(gap_ms: u64, drag_ms: u64, late_ms: u64, also: P79Also) -> P79Run {
    let fast = matches!(also, P79Also::FastPcThatPushes | P79Also::FastPcAnd { .. });
    let (lag, full_late) = if let P79Also::FastPcAnd { behind, full_late } = also { (behind, full_late) } else { (0, 0) };
    let leg: u64 = if fast { 5 } else { 75 };
    let (mut rig, device, view) = p74_den_painted(120.0);
    let mut generation = 1u64;
    let mut place = 120.0;
    let (mut sent, mut carried, mut words, mut trace, mut bars_after) = (Vec::new(), Vec::new(), Vec::new(), Vec::new(), Vec::new());
    let mut entries = std::collections::BTreeSet::new();
    let mut pushes = 0u8;
    let mut pc_seek = match also { P79Also::PcSeeksAt(at) => Some(at), _ => None };
    let crossing = if let P79Also::Crossing(crossing) = also { Some(crossing) } else { None };
    let mut pc_choice: Option<(u64, PcChoice)> = None;
    let mut first_seek: Option<Nonce> = None;
    let mut held_done: Option<(PeerKind, Nonce, Option<RequestId>, Payload)> = None;
    let full_minute = |mut state: LiveState| {
        if also == P79Also::FullInTheNextMinute { state.against.at.minute = 2; }
        state
    };
    // Frames on their way to Den (when they arrive), and Den's answers on their way back.
    let mut to_den: Vec<(u64, ToPeer)> = Vec::new();
    let mut to_phone: Vec<(u64, PeerKind, Nonce, Option<RequestId>, Payload)> = Vec::new();
    // (A crossing's first let go is set by the Look it follows; until then, far off.)
    let mut start = if crossing.is_some() { 60_000 } else { 2_000u64 };
    let (mut grab, mut release) = (start + gap_ms, start + gap_ms + drag_ms);
    let mut handle = view;
    let mut painted = vec![(0u64, view)];
    let mut captured = None;
    let mut pressed_first = false;
    let mut released = false;
    let mut now = 1_100u64;
    // (A lost "done" is given up on by core after `WAIT_MS`, 12 s.)
    let more = if crossing.is_some_and(|crossing| crossing.done_lost) { 16_000 } else { 9_000 };
    let mut said_at = Vec::new();
    let mut bars = Vec::new();
    while now < start.min(20_000) + more {
        // The next thing to happen: a frame arriving, a finger, or a tick every 50 ms.
        let mut next = now + 50 - now % 50;
        for at in to_den.iter().map(|(at, _)| *at).chain(to_phone.iter().map(|(at, ..)| *at)) {
            next = next.min(at.max(now + 1));
        }
        if !pressed_first { next = next.min(start); }
        if captured.is_none() { next = next.min(grab.max(now + 1)); }
        if !released { next = next.min(release.max(now + 1)); }
        if let Some(at) = pc_seek { next = next.min(at.max(now + 1)); }
        if let Some((at, _)) = pc_choice { next = next.min(at.max(now + 1)); }
        now = next;
        if let Some((_, choice)) = pc_choice.filter(|(at, _)| now >= *at) {
            // Someone at the PC chooses: Den moves on, and pushes its summary (a leg later).
            pc_choice = None;
            generation += 1;
            place = if choice == PcChoice::Seek { 60.0 } else { 0.0 };
            let mut facts = p74_facts(102, generation + 5, "playing");
            facts["position_ms"] = ((place * 1000.0) as u64).into();
            facts["sound_notice"] = true.into();
            to_phone.push((now + leg, PeerKind::State, Nonce::from_bytes([63; 16]), None, measured(&p74_den(&rig, generation, true, None), facts)));
        }
        let mut pc_sought = false;
        if pc_seek.is_some_and(|at| now >= at) {
            // Someone at the PC seeks it itself: a summary of the same entry, a newer version.
            pc_seek = None;
            pc_sought = true;
            generation += 1;
            place = 60.0;
            let mut facts = p74_facts(102, generation + 5, "playing");
            facts["position_ms"] = 60_000.into();
            facts["sound_notice"] = true.into();
            rig.dispatch(PeerKind::State, Nonce::from_bytes([62; 16]), None, measured(&p74_den(&rig, generation, true, None), facts));
        }
        // Den takes what has reached it, and answers.
        let (arrived, waiting): (Vec<_>, Vec<_>) = std::mem::take(&mut to_den).into_iter().partition(|(at, _)| *at <= now);
        to_den = waiting;
        for (_, frame) in arrived {
            let back = now + leg + late_ms;
            match LiveAsk::read(&frame.payload) {
                Some((LiveAsk::Do { command: Command::Seek { to }, against }, _)) => {
                    sent.push(to);
                    if against.at.generation < generation {
                        let late = crossing.map_or(0, |crossing| crossing.refusal_late);
                        to_phone.push((back + late, PeerKind::Answer, frame.nonce, frame.number, LiveAnswer::Refused(Why::Changed).payload().unwrap()));
                    } else {
                        generation += 1;
                        place = to;
                        carried.push(to);
                        let mut state: Value = serde_json::from_slice(p74_den(&rig, generation, true, None).payload().unwrap().bytes()).unwrap();
                        state["applied"] = json!({"state_sample": generation, "song": "song-184", "sound": "buffering",
                            "list": {"kind": "album", "id": "al-long"}, "muted": false});
                        let done = Payload::read(&serde_json::to_vec(&json!({"done": true, "state": state})).unwrap()).unwrap();
                        let first = first_seek == Some(frame.nonce);
                        let lost = first && crossing.is_some_and(|crossing| crossing.done_lost);
                        if first && crossing.is_some_and(|crossing| crossing.same_turn.is_some()) {
                            held_done = Some((PeerKind::Answer, frame.nonce, frame.number, done));
                        } else if !lost {
                            to_phone.push((back, PeerKind::Answer, frame.nonce, frame.number, done));
                        }
                        if fast {
                            // (As the walk's PC: its sound "playing" at the new place 18 ms after "done".)
                            let mut facts = p74_facts(102, generation + 12, "playing");
                            facts["position_ms"] = ((place * 1000.0) as u64).into();
                            facts["sound_notice"] = true.into();
                            pushes += 1;
                            to_phone.push((back + 18, PeerKind::State, Nonce::from_bytes([200u8.wrapping_add(pushes); 16]), None,
                                measured(&p74_den(&rig, generation, true, None), facts)));
                        }
                    }
                }
                Some((LiveAsk::Look(_), _)) => {
                    let mut facts = p74_facts(102, generation + 10, "playing");
                    facts["position_ms"] = ((place * 1000.0) as u64).into();
                    let full = (back + full_late, PeerKind::Answer, frame.nonce, frame.number, measured(&full_minute(p74_den(&rig, generation, true, Some(place))), facts));
                    match (held_done.take(), crossing.and_then(|crossing| crossing.same_turn)) {
                        (Some((kind, nonce, number, done)), Some(full_first)) => {
                            // (The held "done" and this Full, handed over on one turn, in that order;
                            // the second drag begun 50 ms before it, let go 30 ms after.)
                            let at = full.0;
                            let done = (at, kind, nonce, number, done);
                            if full_first { to_phone.extend([full, done]); } else { to_phone.extend([done, full]); }
                            (grab, release) = (at - 50, at + 30);
                        }
                        _ => to_phone.push(full),
                    }
                    if fast {
                        let mut facts = p74_facts(102, generation + 11, "playing");
                        facts["position_ms"] = ((place * 1000.0) as u64 + 80).into();
                        facts["sound_notice"] = true.into();
                        pushes += 1;
                        to_phone.push((back + full_late + 80, PeerKind::State, Nonce::from_bytes([200u8.wrapping_add(pushes); 16]), None,
                            measured(&p74_den(&rig, generation, true, None), facts)));
                    }
                }
                _ => {}
            }
        }
        let (home, still): (Vec<_>, Vec<_>) = std::mem::take(&mut to_phone).into_iter().partition(|(at, ..)| *at <= now);
        to_phone = still;
        let any_home = !home.is_empty() || pc_sought;
        for (_, kind, nonce, number, payload) in home {
            rig.dispatch(kind, nonce, number, payload);
        }
        // The finger: a drag captures the view shown when it begins (`SeekBar`'s `captured`).
        if captured.is_none() && now >= grab && pressed_first {
            captured = painted.iter().rev().find(|(at, _)| *at + lag <= now).map(|(_, shown)| *shown);
        }
        let (event, name) = if !pressed_first && now >= start {
            pressed_first = true;
            first_seek = None;
            (host_press(device, handle, json!({"seek": 180.0})), "let go at 3:00".to_owned())
        } else if !released && now >= release && captured.is_some() {
            released = true;
            (host_press(device, captured.unwrap(), json!({"seek": 250.0})), format!("let go at 4:10 on view {}", captured.unwrap()))
        } else if any_home {
            (Event::Ingress, "ingress".to_owned())
        } else {
            (Event::Tick, "tick".to_owned())
        };
        let pressing = matches!(event, Event::HostControl { .. });
        let out = rig.turn(now, event, stopped(), &no_command, &|| None);
        let preview = out.snapshot["remote_preview"].is_object();
        let bar = if preview { None } else { out.snapshot["remote"]["position_ms"].as_u64() };
        let said_now = said(&out);
        if let Some(shown) = out.snapshot["remote"]["handle"].as_u64() {
            if shown != handle { painted.push((now, shown)); }
            handle = shown;
        }
        entries.extend(out.snapshot["remote"]["entry"].as_u64());
        trace.push(format!("{now} {name}: bar {bar:?} view {handle} stale {} entry {}{}", out.snapshot["remote"]["view"]["stale"],
            out.snapshot["remote"]["entry"], if said_now.is_empty() { String::new() } else { format!(" said {said_now:?}") }));
        if !said_now.is_empty() { said_at.push(now); }
        bars.push((now, bar));
        words.extend(said_now);
        if released && (pressing || !bars_after.is_empty()) {
            bars_after.push((now, bar));
        }
        for frame in sends(&out) {
            match LiveAsk::read(&frame.payload) {
                Some((LiveAsk::Look(_), _)) => {
                    if let Some(crossing) = crossing.filter(|_| start == 60_000 && now >= 1_500) {
                        start = now + crossing.seek_after_look;
                        (grab, release) = (start + gap_ms, start + gap_ms + drag_ms);
                        pc_choice = crossing.pc.map(|(after, choice)| (now + after, choice));
                    }
                }
                Some((LiveAsk::Do { command: Command::Seek { .. }, .. }, _)) if first_seek.is_none() && pressed_first => first_seek = Some(frame.nonce),
                _ => {}
            }
            to_den.push((now + leg, frame));
        }
    }
    P79Run { bars_after, sent, carried, words, den_place: place, trace, entries, grab_at: grab, said_at, bars }
}

/// P79-1: every gap the tester used (and those around it), each with a drag of 250 and 400 ms, the
/// answers on time: the last seek let go wins, nothing is said, and from its let go the bar stands
/// at 4:10 (running on from there as Den plays), never back at 3:00 or 2:00.
fn p79_last_seek_wins(late_ms: u64) {
    let mut failures = Vec::new();
    for gap in [150, 250, 360, 409, 450, 458, 520, 523, 600, 1_000] {
        for drag in [250, 400] {
            let run = p79_two_seeks(gap, drag, late_ms);
            let back: Vec<_> = run.bars_after.iter().filter(|(_, bar)| bar.is_some_and(|bar| bar < 249_000)).collect();
            if run.den_place != 250.0 || !run.words.is_empty() || !back.is_empty() || run.carried.last() != Some(&250.0) || run.entries.len() != 1 {
                failures.push(format!("gap {gap} drag {drag} late {late_ms}: Den at {} sent {:?} carried {:?} words {:?} back {:?} entries {:?}\n    {}",
                    run.den_place, run.sent, run.carried, run.words, back, run.entries, run.trace.join("\n    ")));
            }
        }
    }
    assert!(failures.is_empty(), "{} of 20 lost the last seek or showed an older place:\n{}", failures.len(), failures.join("\n"));
}

#[test]
fn a_second_seek_at_the_testers_gaps_wins_with_the_answers_on_time() {
    p79_last_seek_wins(0);
}

#[test]
fn a_second_seek_at_the_testers_gaps_wins_with_the_answers_a_second_late() {
    p79_last_seek_wins(1_000);
}

#[test]
fn a_second_seek_at_the_testers_gaps_wins_with_the_answers_three_seconds_late() {
    p79_last_seek_wins(3_000);
}

/// P79: the second drag begun before the first seek's Full and let go after it, but someone at the
/// PC sought it to 1:00 meanwhile: the PC's own choice wins (as for a waiting seek, P74b F1), and
/// the person is told. (Known here before the let go, it is refused here, as for any older view;
/// on its way, the PC refuses 4:10 itself.)
#[test]
fn a_second_seek_let_go_after_the_pc_sought_itself_is_refused_in_words() {
    for (gap, pc) in [(150, 2_350), (250, 2_450), (150, 2_200), (150, 2_250)] {
        let run = p79_timeline(gap, 250, 0, P79Also::PcSeeksAt(pc));
        assert!(!run.carried.contains(&250.0), "gap {gap}, the PC at {pc}: 4:10 was carried out over the PC's own seek: {:?}\n    {}", run.sent, run.trace.join("\n    "));
        assert_eq!(run.den_place, 60.0, "gap {gap}: {}", run.trace.join("\n    "));
        assert!(!run.words.is_empty(), "gap {gap}, the PC at {pc}: refused without a word\n    {}", run.trace.join("\n    "));
    }
}

/// P79 (P74b F1's measure): a seek waiting in the window, the first's Full carrying the next minute
/// (a minute's end between its "done" and its Full). The PC chose nothing: the waiting seek is
/// sent, not dropped as "changed".
#[test]
fn a_waiting_seek_is_sent_when_the_firsts_full_is_in_the_next_minute() {
    // The answers a second late: "done" at 3.15 s, the Full at 4.3 s; let go at 3.55 s, in between.
    let run = p79_timeline(1_300, 250, 1_000, P79Also::FullInTheNextMinute);
    assert_eq!(run.carried, vec![180.0, 250.0], "{:?}\n    {}", run.words, run.trace.join("\n    "));
    assert!(run.words.is_empty(), "{:?}", run.words);
}

/// P79: the entry number the app keys the seek bar on holds through this phone's seeks (the PC's
/// generation moving for each), and moves when the same song starts again after its end
/// (repeat-one: the bridge's other entry), once its Full has come.
#[test]
fn the_seek_bars_entry_holds_through_seeks_and_moves_for_the_same_song_again() {
    let run = p79_two_seeks(450, 250, 0);
    assert_eq!(run.entries.len(), 1, "{:?}", run.entries);

    let (mut rig, _, _) = p74_den_painted(598.0);
    let near_end = rig.turn(2_200, Event::Tick, stopped(), &no_command, &|| None);
    let before = near_end.snapshot["remote"]["entry"].as_u64().expect("an entry number");
    let mut facts = p74_facts(102, 2, "starting");
    facts["position_ms"] = 0.into();
    facts["sound_notice"] = true.into();
    rig.dispatch(PeerKind::State, Nonce::from_bytes([62; 16]), None, measured(&p74_den(&rig, 2, true, None), facts));
    let again = rig.turn(2_300, Event::Ingress, stopped(), &no_command, &|| None);
    assert!(again.snapshot["remote_preview"].is_object(), "{}", again.snapshot);
    let mut frames: Vec<ToPeer> = sends(&again).collect();
    let mut at = 2_350;
    let mut after = None;
    let mut seen = Vec::new();
    for _ in 0..120 {
        for frame in std::mem::take(&mut frames) {
            if let Some((LiveAsk::Look(_), _)) = LiveAsk::read(&frame.payload) {
                let mut facts = p74_facts(102, 3, "playing");
                facts["position_ms"] = 0.into();
                rig.dispatch(PeerKind::Answer, frame.nonce, frame.number, measured(&p74_den(&rig, 2, true, Some(0.0)), facts));
            }
        }
        let out = rig.turn(at, Event::Ingress, stopped(), &no_command, &|| None);
        frames = sends(&out).collect();
        at += 50;
        seen.push(format!("{at}: preview {} stale {} entry {}", out.snapshot["remote_preview"], out.snapshot["remote"]["view"]["stale"], out.snapshot["remote"]["entry"]));
        if out.snapshot["remote_preview"].is_null() && out.snapshot["remote"]["view"]["stale"] == false {
            after = out.snapshot["remote"]["entry"].as_u64();
            break;
        }
    }
    let after = after.unwrap_or_else(|| panic!("the new Full painted: {seen:#?}"));
    assert_ne!(after, before, "the same song again is another entry for the bar");
}

/// P79 walk (the rig's own PC): it answers in a few ms and pushes its state 80 ms after each Full.
/// The second seek at the short gaps (from let go to let go, as the walk's tapper measured them,
/// with its 100 ms drags: the second drag begun 30 ms after the first let go) still wins, with
/// nothing said, whether the screen paints with the bridge or up to 200 ms behind it.
#[test]
fn a_second_seek_wins_against_a_fast_pc_that_pushes_its_state() {
    let mut failures = Vec::new();
    let gaps = [130, 140, 150, 170, 200, 220, 233, 250, 300, 360, 450].into_iter()
        .flat_map(|gap| [100, 250].into_iter().filter(move |drag| drag + 30 <= gap).map(move |drag| (gap, drag)));
    let screens = [(0, 0), (60, 0), (120, 0), (200, 0), (0, 60), (0, 120), (0, 200), (100, 120)];
    for ((gap, drag), (lag, full_late)) in gaps.flat_map(|gap| screens.into_iter().map(move |screen| (gap, screen))) {
        for late in [0, 1_000, 3_000] {
            let also = if (lag, full_late) == (0, 0) { P79Also::FastPcThatPushes } else { P79Also::FastPcAnd { behind: lag, full_late } };
            let run = p79_timeline(gap - drag, drag, late, also);
            let back: Vec<_> = run.bars_after.iter().filter(|(_, bar)| bar.is_some_and(|bar| bar < 249_000)).collect();
            if run.den_place != 250.0 || !run.words.is_empty() || !back.is_empty() || run.carried.last() != Some(&250.0) {
                failures.push(format!("gap {gap} drag {drag} screen {lag} ms behind, Full {full_late} ms late, answers {late} ms late: \
                    Den at {} sent {:?} words {:?} back {:?}\n    {}",
                    run.den_place, run.sent, run.words, &back[..back.len().min(3)], run.trace.join("\n    ")));
            }
        }
    }
    assert!(failures.is_empty(), "{} lost:\n{}", failures.len(), failures.join("\n"));
}



/// P79b B1 (the read's S1): someone at the PC seeks, or presses Next onto the same song again, in
/// the moment the phone's first seek is let go, with the phone's own Look already on its way: Den's
/// Full of its own choice lands before its refusal of that seek (on time, or the refusal 1 s or 3 s
/// late). A second seek whose drag began before the phone showed or said the PC's choice (let go
/// before or after that Full, or after the refusal) is refused in words, never sent over it: Den
/// stays where it was put there, no seek of the phone's is carried out (so no words about one are
/// untrue), and the bar ends at Den's place. A drag begun after that is a new seek of the person's
/// own: on the PC's place now shown it goes, with nothing more said; on the view the refusal had
/// just made out of date it is refused in words.
#[test]
fn a_choice_at_the_pc_crossing_the_phones_first_seek_is_kept_and_the_second_seek_refused_in_words() {
    let mut failures = Vec::new();
    let (mut refused, mut fresh) = (0, 0);
    for choice in [PcChoice::Seek, PcChoice::NextSameSong] {
        for refusal_late in [0, 1_000, 3_000] {
            // (Drags of 100 to 300 ms: the longer ones begun before Den's Full of its choice and let go
            // after its refusal, on the view from before: the old count's settled run sent those.)
            for (gap, drag) in [100, 130, 150, 200, 250, 300, 400, 500, 900].into_iter()
                .flat_map(|gap| [100, 200, 300].into_iter().filter(move |drag| *drag <= gap).map(move |drag| (gap, drag)))
            {
                let crossing = Crossing { seek_after_look: 10, pc: Some((50, choice)), refusal_late, same_turn: None, done_lost: false };
                let run = p79_timeline(gap - drag, drag, 0, P79Also::Crossing(crossing));
                let theirs = if choice == PcChoice::Seek { 60.0 } else { 0.0 };
                let end = run.bars_after.last().and_then(|(_, bar)| *bar);
                // (Shown: the bar at Den's choice, from its summary or its Full, before the drag began.)
                let shown = run.bars.iter().find(|(_, bar)| bar.is_some_and(|bar| bar.abs_diff((theirs * 1000.0) as u64) <= 2_000)).map(|(at, _)| *at);
                let told_first = run.said_at.first().is_some_and(|said| *said < run.grab_at) || shown.is_some_and(|at| at < run.grab_at);
                let words_after = run.said_at.iter().filter(|said| **said > run.grab_at).count();
                let right = if told_first {
                    // (Begun on the Full the refusal made out of date, it is refused in words too.)
                    fresh += 1;
                    run.den_place == 250.0 && run.carried == [250.0] && words_after == 0
                        || run.den_place == theirs && run.carried.is_empty() && words_after > 0
                } else {
                    refused += 1;
                    run.den_place == theirs && run.carried.is_empty() && !run.words.is_empty()
                        && end.is_some_and(|bar| bar.abs_diff((theirs * 1000.0) as u64) <= 15_000)
                };
                if !right {
                    failures.push(format!("{choice:?} refusal {refusal_late} ms late, gap {gap} drag {drag} (told first {told_first}): Den at {} sent {:?} \
                        carried {:?} words {:?} bar at the end {end:?}\n    {}", run.den_place, run.sent, run.carried, run.words,
                        run.trace.iter().filter(|line| !line.contains(" tick:")).cloned().collect::<Vec<_>>().join("\n    ")));
                }
            }
        }
    }
    assert!(failures.is_empty(), "{} overrode the PC or were not said:\n{}", failures.len(), failures.join("\n"));
    assert!(refused >= 30 && fresh >= 2, "the crossing reached ({refused} begun before the words, {fresh} after)");
}

/// P79b B1: the first seek's "done" and the Full after it reach the phone on one turn, in either
/// order, with the second drag begun before that turn and let go after it: the version is the
/// phone's own by the "done" (whatever the order on the turn), and the second seek wins with
/// nothing said.
#[test]
fn a_seeks_done_and_its_full_on_one_turn_in_either_order_are_the_phones_own() {
    let mut failures = Vec::new();
    for full_first in [true, false] {
        let crossing = Crossing { seek_after_look: 10, pc: None, refusal_late: 0, same_turn: Some(full_first), done_lost: false };
        let run = p79_timeline(5_000, 100, 0, P79Also::Crossing(crossing));
        let back: Vec<_> = run.bars_after.iter().filter(|(_, bar)| bar.is_some_and(|bar| bar < 249_000)).collect();
        if run.den_place != 250.0 || !run.words.is_empty() || run.carried != [180.0, 250.0] || !back.is_empty() {
            failures.push(format!("Full first {full_first}: Den at {} carried {:?} words {:?} back {:?}\n    {}", run.den_place, run.carried,
                run.words, &back[..back.len().min(3)], run.trace.iter().filter(|line| !line.contains(" tick:")).cloned().collect::<Vec<_>>().join("\n    ")));
        }
    }
    assert!(failures.is_empty(), "{}", failures.join("\n"));
}

/// P79b B1: the first seek's "done" never reaches the phone (Den carried it out). Its Full, with no
/// "done" for it, is not known to be the phone's own, so nothing is sent over it on that account. A
/// second seek let go before that Full waits behind the first in core and is given up with it,
/// in words, when core stops waiting for the first's answer (`WAIT_MS`, 12 s); the bar shows
/// where Den is meanwhile. Never silent, never a third place.
#[test]
fn a_lost_done_never_lets_a_second_seek_be_lost_in_silence() {
    let mut failures = Vec::new();
    for gap in [100, 150, 200, 300, 500, 900] {
        let crossing = Crossing { seek_after_look: 10, pc: None, refusal_late: 0, same_turn: None, done_lost: true };
        let run = p79_timeline(gap - 100, 100, 0, P79Also::Crossing(crossing));
        let won = run.den_place == 250.0 && run.carried.contains(&250.0);
        let refused = run.den_place == 180.0 && !run.words.is_empty() && !run.carried.contains(&250.0);
        let end = run.bars_after.last().and_then(|(_, bar)| *bar);
        let bar_true = end.is_some_and(|bar| bar.abs_diff((run.den_place * 1000.0) as u64) <= 15_000);
        if !(won || refused) || !bar_true {
            failures.push(format!("gap {gap}: Den at {} carried {:?} words {:?} bar at the end {end:?}\n    {}", run.den_place, run.carried, run.words,
                run.trace.iter().filter(|line| !line.contains(" tick:")).cloned().collect::<Vec<_>>().join("\n    ")));
        }
        println!("lost done, gap {gap}: Den at {} carried {:?} words {:?}", run.den_place, run.carried, run.words);
    }
    assert!(failures.is_empty(), "{}", failures.join("\n"));
}


// ---- P71 slice A: the quiet cadence, and the follower card decided ----

/// The app behind (or its screen off): nothing painting.
fn painting(presenting: bool) -> Option<FollowSeen> {
    Some(FollowSeen { visible: presenting, presenting, service_foreground: false, card_failed: false })
}

fn full_looks(out: &Output) -> Vec<ToPeer> {
    sends(out).filter(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Full), _)))).collect()
}

/// Den followed and playing (its Full looked for at 200 and answered at 225).
fn followed_playing() -> (Rig, Output) {
    let mut applied = facts(1, "playing", "al-north");
    applied["mask"] = 102.into();
    followed_den(applied)
}

/// B1 ruling 2: on screen, a playing host's position turns every 250 ms; while holding with
/// nothing presenting, there is no 250 ms position wake while the 5 s look stays as on base;
/// on return, 250 ms turns resume immediately and the first turn recomputes the position.
#[test]
fn holding_with_nothing_presenting_drops_position_turns_while_keeping_5_s_looks() {
    let (mut rig, _) = followed_playing();
    rig.follow = painting(true);
    let shown = rig.turn(300, Event::Tick, stopped(), &no_command, &|| None);
    assert_eq!(shown.snapshot["card"]["hold"], true);
    assert_eq!(shown.next_ms, Some(550));
    let pos_before = shown.snapshot["remote"]["position_ms"].as_u64().unwrap();
    rig.follow = painting(false);
    let mut next = rig.turn(400, Event::Tick, stopped(), &no_command, &|| None).next_ms;
    assert_ne!(next, Some(650), "no 250 ms position wake while holding and dark");
    let (mut turns, mut looked) = (Vec::new(), None);
    while let Some(due) = next.filter(|due| *due <= 5_200) {
        let out = rig.turn(due, Event::Tick, stopped(), &no_command, &|| None);
        turns.push(due);
        if !full_looks(&out).is_empty() {
            looked = Some(due);
            break;
        }
        next = out.next_ms;
    }
    assert_eq!(looked, Some(5_200), "5 s look kept as on base: turns at {turns:?}");
    assert!(turns.len() <= 3, "{turns:?}");
    // Returning to presenting resumes 250 ms turns at once and recomputes position on the first turn.
    rig.follow = painting(true);
    let back = rig.turn(4_300, Event::Tick, stopped(), &no_command, &|| None);
    assert_eq!(back.next_ms, Some(4_550));
    let pos_after = back.snapshot["remote"]["position_ms"].as_u64().unwrap();
    assert!(pos_after >= pos_before + 3_500, "recomputed on return: {pos_before} -> {pos_after}");
}

/// R3: the host's news while holding and dark is a turn at once, painted, with its look; still no
/// 250 ms position wake.
#[test]
fn a_host_announcement_while_holding_dark_is_a_turn_at_once_with_its_look() {
    let (mut rig, _) = followed_playing();
    rig.follow = painting(true);
    rig.turn(250, Event::Tick, stopped(), &no_command, &|| None);
    rig.follow = painting(false);
    rig.turn(300, Event::Tick, stopped(), &no_command, &|| None);
    let b = harbour(&rig);
    let mut notice = harbour_facts(true);
    notice["mask"] = 102.into();
    rig.dispatch(PeerKind::State, Nonce::from_bytes([63; 16]), None, measured(&b, notice));
    let out = rig.turn(10_000, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(out.snapshot["remote_preview"]["title"], "Harbour Road", "{}", out.snapshot);
    assert_eq!(full_looks(&out).len(), 1, "{:?}", out.effects);
    assert_ne!(out.next_ms, Some(10_250));
}

/// R5: a press made with nothing painting, on a view 20 s old (a phone frozen behind and back),
/// is not sent on that view: core reads a Full after the press first, and the Next goes once it
/// has come.
#[test]
fn a_press_with_nothing_painting_waits_for_a_full_read_after_it() {
    let (mut rig, painted) = followed_playing();
    let view = painted.snapshot["remote"]["handle"].as_u64().expect("the followed view");
    rig.follow = painting(false);
    rig.turn(300, Event::Tick, stopped(), &no_command, &|| None);
    let pressed = rig.turn(20_000, host_press(rig.den.device.get(), view, json!("next")), stopped(), &no_command, &|| None);
    assert_eq!(nexts([&pressed]), 0, "{:?}", pressed.effects);
    let looks = full_looks(&pressed);
    assert_eq!(looks.len(), 1, "{:?}", pressed.effects);
    let den = live_state! {
        speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 1, minute: 1 }, queue_number: 9 },
        busy: false, playing: true, title: "North Arcade".into(), artist: "Fable".into(),
        steering: String::new(), can_set_volume: true, full: Some(state(9, 1.0, true, true, true).full),
        queue: None, can_start: None, intends: None, applied: None,
    };
    let mut applied = facts(2, "playing", "al-north");
    applied["mask"] = 102.into();
    rig.dispatch(PeerKind::Answer, looks[0].nonce, looks[0].number, measured(&den, applied));
    let sent = rig.turn(20_100, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!(nexts([&sent]), 1, "{:?}", sent.effects);
}

/// R1/R2 + B1 2-minute wake: the card is in the snapshot in one-host mode only; while a hold
/// stands with the line down and no other wake due, next_ms wakes the turn right at ends_at_ms
/// (2 minutes) and stops waking once the hold ends.
#[test]
fn the_follower_card_is_decided_each_turn_and_the_line_downs_two_minutes_wake_the_turn() {
    let (mut rig, _) = followed_playing();
    rig.follow = painting(true);
    let shown = rig.turn(300, Event::Tick, stopped(), &no_command, &|| None);
    assert_eq!(shown.snapshot["card"], json!({"face": "host", "hold": true, "may_begin": true, "controls": true,
        "line": null, "ends_at_ms": null, "ended": null}));
    rig.follow = painting(false);
    assert!(crate::client::link_socket_lost(rig.machine, LINE, 1_000));
    test_push_ingress(rig.machine, Ingress::Cancel { line: LINE });
    rig.line_status = Some("reopening".into());
    let down = rig.turn(1_000, Event::Ingress, stopped(), &no_command, &|| None);
    let card = &down.snapshot["card"];
    assert_eq!((&card["hold"], &card["line"], &card["ends_at_ms"], &card["controls"]),
        (&json!(true), &json!("reconnecting"), &json!(121_000), &json!(false)), "{card}");
    // Past core's 10 s HELD_MS: no core deadline or look is due, yet next_ms wakes at 121_000.
    let quiet = rig.turn(15_000, Event::Tick, stopped(), &no_command, &|| None);
    assert_eq!(quiet.snapshot["card"]["hold"], json!(true));
    assert_eq!(quiet.next_ms, Some(121_000), "2-minute wake stands alone while holding");
    let before = rig.turn(120_999, Event::Tick, stopped(), &no_command, &|| None);
    assert_eq!(before.snapshot["card"]["hold"], json!(true));
    assert_eq!(before.next_ms, Some(121_000));
    let over = rig.turn(121_000, Event::Tick, stopped(), &no_command, &|| None);
    assert_eq!((&over.snapshot["card"]["hold"], &over.snapshot["card"]["ended"]), (&json!(false), &json!("line_down")));
    assert_eq!(over.next_ms, None, "no wake once hold ended");

    let (mut steer, _, _) = steered_den(facts(1, "playing", "al-north"));
    steer.follow = painting(true);
    assert!(steer.turn(1_100, Event::Tick, stopped(), &no_command, &|| None).snapshot["card"].is_null());
}

/// B1 fix (a): after a >10 s line drop, ServerFrame::Ready arrives before ServerFrame::Host(word)
/// while authority is Unknown; Ready keeps the hold in Line::Down inside the 2-minute clock until
/// the Host word restores Line::Up.
#[test]
fn reconnect_after_ten_seconds_keeps_hold_across_ready_until_host_word() {
    let (mut rig, _) = followed_playing();
    rig.follow = painting(true);
    assert_eq!(rig.turn(300, Event::Tick, stopped(), &no_command, &|| None).snapshot["card"]["hold"], true);
    rig.follow = painting(false);
    assert!(crate::client::link_socket_lost(rig.machine, LINE, 1_000));
    test_push_ingress(rig.machine, Ingress::Cancel { line: LINE });
    rig.line_status = Some("reopening".into());
    assert_eq!(rig.turn(1_000, Event::Ingress, stopped(), &no_command, &|| None).snapshot["card"]["hold"], true);
    // Past 10 s HELD_MS: core clears dropped, so authority is Unknown and shown is Nobody.
    assert_eq!(rig.turn(20_000, Event::Tick, stopped(), &no_command, &|| None).snapshot["card"]["hold"], true);
    // Reconnect at 1:59 (120_000 ms, 1 s before 121_000 expiry): Ready arrives before Host(word).
    let line2 = LineId { account_generation: 1, line_generation: 2 };
    let phone_place = line::Place {
        place: PlaceId::from_bytes([1; 16]), device: DeviceId::new(1).unwrap(),
        name: Name::new("Phone").unwrap(), kind: DeviceKind::Phone, speaks: Speaks::new(1, 1).unwrap(),
    };
    test_push_ingress(rig.machine, Ingress::Ready { line: line2, ready: line::Ready {
        place: phone_place.place, places: PlaceList::new(vec![phone_place, rig.den.clone()]).unwrap(),
        revisions: line::Revisions { record: 0, queue: 0, recent: 0 },
    } });
    rig.line_status = Some("ready".into());
    let ready = rig.turn(120_000, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!((&ready.snapshot["card"]["hold"], &ready.snapshot["card"]["line"], &ready.snapshot["card"]["ended"]),
        (&json!(true), &json!("reconnecting"), &Value::Null), "{}", ready.snapshot["card"]);
    // Milliseconds later Host(word) arrives with Den still hosting: hold continues with controls on.
    use nexus_core::link::host::Heard;
    test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
        line: line2, word: line::Word { n: 2, device: Some(rig.den.device), act: Some(Act::new(1).unwrap()), away: false, car: false, seen: 0 },
    }));
    let back = rig.turn(120_050, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!((&back.snapshot["card"]["hold"], &back.snapshot["card"]["controls"], &back.snapshot["card"]["line"]),
        (&json!(true), &json!(true), &Value::Null), "{}", back.snapshot["card"]);
}

/// B1 fix (d): Offline (Event::Leave) ends the hold on the same turn without waiting for
/// line_status="offline", and both a take-here and an active `HostSide.moving_to` row disable
/// card controls with line="moving".
#[test]
fn offline_leave_ends_hold_immediately_and_host_to_host_move_marks_moving() {
    let (mut rig, _) = followed_playing();
    rig.follow = painting(true);
    assert_eq!(rig.turn(250, Event::Tick, stopped(), &no_command, &|| None).snapshot["card"]["hold"], true);
    // Phone takes music from Den: card controls disable with line="moving".
    let taking = rig.turn(300, Event::HostControl {
        view: None, device: Some(rig.den.device.get()), action: ScreenAction::TakeHere, list: None, summary: None,
    }, stopped(), &no_command, &|| None);
    assert_eq!((&taking.snapshot["card"]["hold"], &taking.snapshot["card"]["controls"], &taking.snapshot["card"]["line"]),
        (&json!(true), &json!(false), &json!("moving")), "{}", taking.snapshot["card"]);
    // Also exercise `host_moving` (`HostSide.moving_to` on a `play_on` row): with nobody hosting,
    // choose Annex (sets `moving_to = Annex`), then Den claims while Annex's move is still pending.
    let annex_dev = annex_joins(&rig);
    let annex_place = PlaceId::from_bytes([3; 16]);
    let annex_peer = LivePeer { line: LINE, place: annex_place, device: annex_dev };
    use nexus_core::link::host::Heard;
    test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
        line: LINE, word: line::Word { n: 2, device: None, act: None, away: false, car: false, seen: 0 },
    }));
    let looked = rig.turn(350, Event::Ingress, stopped(), &no_command, &|| None);
    let brief = sends(&looked).find(|f| f.to == annex_place && matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Brief), _)))).unwrap();
    let annex_state = live_state! {
        speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 1, minute: 1 }, queue_number: 1 },
        busy: false, playing: false, title: String::new(), artist: String::new(),
        steering: String::new(), can_set_volume: true, full: None,
        queue: None, can_start: Some(true), intends: Some(false), applied: None,
    };
    test_dispatch(rig.machine, annex_peer, &FromPeer {
        from: annex_place, device: annex_dev, kind: PeerKind::Answer,
        nonce: brief.nonce, number: brief.number, payload: annex_state.payload().unwrap(),
    });
    let shown = rig.turn(400, Event::Ingress, stopped(), &no_command, &|| None);
    let annex_row = shown.snapshot["host"]["play_on"].as_array().unwrap().iter()
        .find(|row| row["name"] == "Annex").unwrap()["handle"].as_u64().unwrap();
    let _chose = rig.turn(450, Event::Choose { row: annex_row }, stopped(), &no_command, &|| None);
    test_push_ingress(rig.machine, Ingress::Host(Heard::Word {
        line: LINE, word: line::Word { n: 3, device: Some(rig.den.device), act: Some(Act::new(2).unwrap()), away: false, car: false, seen: 0 },
    }));
    let moving = rig.turn(500, Event::Ingress, stopped(), &no_command, &|| None);
    assert_eq!((&moving.snapshot["card"]["hold"], &moving.snapshot["card"]["controls"], &moving.snapshot["card"]["line"]),
        (&json!(true), &json!(false), &json!("moving")), "{}", moving.snapshot["card"]);
    // Offline: Event::Leave arrives one turn before line_status="offline", and ends the hold at once.
    let left = rig.turn(550, Event::Leave, stopped(), &no_command, &|| None);
    assert_eq!((&left.snapshot["card"]["hold"], &left.snapshot["card"]["face"], &left.snapshot["card"]["ended"]),
        (&json!(false), &json!("own"), &json!("let_go")), "{}", left.snapshot["card"]);
}
