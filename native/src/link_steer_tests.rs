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

const LINE: LineId = LineId { account_generation: 1, line_generation: 1 };
const SONG: &str = "north";
const LOADED: u64 = 7;

struct Rig {
    machine: u64,
    phone: Phone,
    den: line::Place,
    nonce: u8,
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
        Self { machine, phone: Phone::new(one_host), den, nonce: 100 }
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
        let nonces = (self.nonce..self.nonce + 4).map(|n| format!("{n:02x}").repeat(16)).collect();
        self.nonce += 4;
        let out = self.phone.turn_with_reply_read(Input {
            machine: self.machine, now_ms: at, event, player, nonces,
            choices: vec![], car: None, line_status: None, forget_host: false, events: vec![],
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
        let mut den = LiveState {
            speaks: rig.phone.device.speaks_now(), against: Against { at: At { generation: 1, minute: 1 }, queue_number: 9 },
            busy: false, playing, title: "North Arcade".into(), artist: "Fable".into(),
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
            songs: vec![SONG.into()], index: 0, queued: 0, position: 0.0, context: String::new(),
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
        let queue = LiveState {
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
    let mut den = LiveState {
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
    let queued = rig.turn(10_298, Event::HostControl {
        view: None, device: Some(device),
        action: ScreenAction::QueueSongs { songs: vec!["east".into(), "west".into()], next: false },
    }, stopped(), &no_command, &|| None);
    assert!(queued.effects.iter().any(|effect| effect["app_transport"] == "held"));
    let lookup = serde_json::from_value(json!({"host_control": {"device": device, "action": {"check_queue": {"here": false}}}})).unwrap();
    let held_lookup = rig.turn(10_298, lookup, stopped(), &no_command, &|| None);
    assert!(held_lookup.effects.iter().any(|effect| effect["app_transport"] == "held"));
    let local_lookup = rig.turn(10_298, Event::HostControl {
        device: None, view: None, action: ScreenAction::CheckQueue { here: true },
    }, stopped(), &no_command, &|| None);
    assert!(local_lookup.effects.iter().any(|effect| effect["app_transport"] == "held"));
    assert!(sends(&queued).all(|frame| !matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Do { .. }, _)))));
    let press = || Event::HostControl { view: None, device: Some(device), action: ScreenAction::Transport(Press::Toggle) };
    let before_expiry = rig.turn(10_299, press(), stopped(), &no_command, &|| None);
    let at_expiry = rig.turn(10_300, press(), stopped(), &no_command, &|| None);
    assert!(at_expiry.effects.iter().any(|e| e["say"] == words::STEERING_VIEW_CHANGED),
        "the old host's press is refused at the original deadline");
    assert!(before_expiry.effects.iter().any(|e| e["app_transport"] == "held"));
    assert!(!sends(&at_expiry).any(|frame| matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Do { .. }, _)))));
    let local_after_expiry = rig.turn(10_300, Event::HostControl {
        device: None, view: None, action: ScreenAction::CheckQueue { here: true },
    }, stopped(), &no_command, &|| None);
    assert!(local_after_expiry.effects.iter().any(|effect| effect["app_transport"] == "queue_lookup"));
}

#[test]
fn a_host_seek_uses_only_the_song_on_the_captured_rail() {
    use nexus_core::link::host::Heard;

    let mut rig = Rig::new(Some(7));
    rig.ask(1, LiveAsk::Look(Want::Brief));
    let mut den = LiveState {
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
    let stale = rig.turn(5_325, Event::HostControl { view: Some(old), device, action: ScreenAction::Transport(Press::Seek(45.0)) },
        stopped(), &no_command, &|| None);
    assert!(stale.effects.iter().any(|e| e["say"] == words::STEERING_VIEW_CHANGED));
    assert!(sends(&stale).all(|f| !matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { .. }, _)))));
    let current = stale.snapshot["remote"]["handle"].as_u64().unwrap();
    let lookup = serde_json::from_value(json!({"host_control": {"device": device, "view": current, "action": {"check_queue": {"here": false}}}})).unwrap();
    let permitted = rig.turn(5_340, lookup, stopped(), &no_command, &|| None);
    assert!(permitted.effects.iter().any(|effect| effect["app_transport"] == "queue_lookup"));
    assert!(sends(&permitted).all(|f| !matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Do { .. }, _)))));
    let seek = rig.turn(5_350, Event::HostControl { view: Some(current), device, action: ScreenAction::Transport(Press::Seek(45.0)) },
        stopped(), &no_command, &|| None);
    assert!(sends(&seek).any(|f| matches!(LiveAsk::read(&f.payload),
        Some((LiveAsk::Do { command: Command::Seek { to: 45.0 }, .. }, _)))));
}

fn volume_rig() -> (Rig, u64, LiveState, ToPeer) {
    let mut rig = Rig::new(None);
    rig.ask(1, LiveAsk::Look(Want::Brief));
    let opened = rig.turn(1_000, Event::Tick, stopped(), &no_command, &|| None);
    let brief = sends(&opened).find(|f| matches!(LiveAsk::read(&f.payload), Some((LiveAsk::Look(Want::Brief), _)))).unwrap();
    let mut den = LiveState {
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
    let notice = nexus_core::link::words::steering_presses_dropped("Den", 1);
    assert_eq!(left.effects.iter().filter(|e| e["say"] == notice).count(), notice_count);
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
    let den = LiveState {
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
        let out = rig.turn(at, Event::Play { row, songs: vec![song.into()], start: 0, context: "Library".into() },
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
    let taken = rig.turn(250, Event::HostControl {
        device: Some(rig.den.device.get()), view: None, action: ScreenAction::TakeHere,
    }, stopped(), &no_command, &|| None);
    assert_eq!(taken.snapshot["host"]["shown"]["there"]["device"], annex.get());
    assert!(!rig.phone.device.play_here_pending(), "no pull may queue against Annex");
    assert!(taken.effects.iter().any(|effect| effect["say"] == words::STEERING_VIEW_CHANGED));

    rig.turn(275, Event::HostControl { device: Some(annex.get()), view: None, action: ScreenAction::TakeHere },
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
    let command = rig.turn(600, Event::Play { row, songs: vec!["aster".into()], start: 0, context: "Library".into() },
        stopped(), &no_command, &|| None);
    let play = sends(&command).find(|frame| matches!(LiveAsk::read(&frame.payload),
        Some((LiveAsk::Do { command: Command::PlayThis(_), .. }, _)))).unwrap();
    rig.dispatch(PeerKind::Answer, play.nonce, play.number, LiveAnswer::Refused(Why::Cannot).payload().unwrap());
    let refused = rig.turn(650, Event::Ingress, stopped(), &no_command, &|| None);
    let refresh = sends(&refused).find(|frame| matches!(LiveAsk::read(&frame.payload),
        Some((LiveAsk::Look(Want::Full), _)))).unwrap();

    let check = rig.turn(700, Event::HostControl { device, view: Some(view), action: ScreenAction::CheckQueue { here: false } },
        stopped(), &no_command, &|| None);
    assert!(check.effects.iter().any(|effect| effect["app_transport"] == "queue_lookup"),
        "the same host can be checked without fresh playback evidence: {:?}", check.effects);
    assert!(sends(&check).all(|frame| !matches!(LiveAsk::read(&frame.payload), Some((LiveAsk::Do { .. }, _)))));

    rig.dispatch(PeerKind::Answer, refresh.nonce, refresh.number, den.payload().unwrap());
    let add = rig.turn(750, Event::HostControl {
        device, view: Some(view), action: ScreenAction::QueueSongs { songs: vec!["willow".into()], next: false },
    }, stopped(), &no_command, &|| None);
    assert!(sends(&add).any(|frame| matches!(LiveAsk::read(&frame.payload),
        Some((LiveAsk::Do { command: Command::Add { ids, next: false }, .. }, _)) if ids.as_slice() == ["willow"])));
}
