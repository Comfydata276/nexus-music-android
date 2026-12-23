//! Account and player turns of a phone against a local stand-in judge, on one clock.
use std::cell::RefCell;

use super::*;
use crate::client::{test_account_turn, test_close_machine, test_link_machine};
use nexus_core::nexus::{
    account::{self, AccountId, DevicePage, MusicLoginResult, Receipt, Reply, Stamp, StampTag},
    line,
    proto::{self, BackendId, Hello, HAS_ACCOUNTS, HAS_LIVE, SPEAKS as BACKEND_SPEAKS, Version},
};
use serde_json::json;

const RECOVERED: u64 = 1_000;

struct Rig {
    machine: u64,
    phone: ArcPhone,
    scope: Value,
    hello: String,
    playing: Cell<bool>,
    fenced: Cell<Option<Act>>,
    report: RefCell<Option<Value>>,
}

type ArcPhone = std::sync::Arc<std::sync::Mutex<Phone>>;

impl Rig {
    fn new() -> Self {
        let machine = test_link_machine(Some(10));
        let backend = BackendId::from_bytes([8; 16]);
        let hello = Hello::new(
            Version::parse("0.41.16").unwrap(), backend, BACKEND_SPEAKS, &[HAS_ACCOUNTS, HAS_LIVE],
        ).unwrap().to_json();
        let mut rig = Self {
            machine,
            phone: link_phone(machine).unwrap(),
            scope: Value::Null,
            hello,
            playing: Cell::new(true),
            fenced: Cell::new(None),
            report: RefCell::new(None),
        };
        let out = rig.account(1, json!({"start":{
            "app":{"version":"0.9.2","kind":"phone","device_name":"Wren"},
            "kept":{"saved":{
                "nexus":"https://fixture.invalid", "backend_id":backend.to_hex(),
                "account":10, "email":"wren@example.invalid", "name":"Wren","device":3,
                "restore":41,"life":1,"change":1,"session":"07".repeat(32),
                "sign_out":{"session":30,"secret":"08".repeat(32)},
            }},
            "given":Rig::given(), "at_ms":1
        }}));
        assert_eq!(out["app_session"]["verified"], true, "{out}");
        rig.scope = out["app_session"]["scope"].clone();
        rig
    }

    fn given() -> Value {
        json!({"now_ms":1_800_000_000_000u64,"local_offset_minutes":0})
    }

    fn account(&self, at: u64, request: Value) -> Value {
        let mut current = test_account_turn(self.machine, &request);
        let mut effects = current["line"]["effects"].as_array().cloned().unwrap_or_default();
        // The stand-in can answer verification on the turn that asks. Other account
        // routes are deliberately unavailable, with a stamp from this same origin.
        for _ in 0..8 {
            assert!(current.get("error").is_none(), "{current}");
            let Some(asks) = current["do"].as_array() else { return current };
            let mut next = Vec::new();
            for ask in asks.iter().filter_map(|effect| effect.get("ask")) {
                let url = ask["url"].as_str().unwrap();
                let backend = BackendId::from_bytes([8; 16]);
                let receipt = Receipt {
                    stamp: Stamp {
                        backend, account: AccountId::new(10).unwrap(), restore: 41,
                        life: 1, change: 1, tag: StampTag::from_bytes([1; 32]),
                    },
                    music_login_count: 0,
                };
                let body = if url.ends_with(proto::HELLO) {
                    self.hello.clone()
                } else if url.ends_with(account::LIST_DEVICES) {
                    serde_json::to_string(&Reply::Done { result: DevicePage::new(Vec::new(), false).unwrap(), receipt }).unwrap()
                } else if url.ends_with(account::MUSIC_LOGIN) {
                    serde_json::to_string(&Reply::Done { result: MusicLoginResult::NoneSetYet, receipt }).unwrap()
                } else {
                    continue;
                };
                let granted = test_account_turn(self.machine, &json!({"waits_for":{"ask":ask["id"],"at_ms":at}}));
                assert_eq!(granted["waits"], true, "{url}: {granted}");
                let reply = test_account_turn(self.machine, &json!({"happened":{
                    "event":{"answered":{"ask":ask["id"],"status":200,
                        "body":body,"backend":backend.to_hex()}},
                    "given":Self::given(),"at_ms":at
                }}));
                effects.extend(reply["line"]["effects"].as_array().into_iter().flatten().cloned());
                next.push(reply);
            }
            if next.is_empty() {
                current["line"]["effects"] = json!(effects);
                return current;
            }
            current = next.pop().unwrap();
        }
        panic!("stand-in requests did not settle")
    }

    fn line(&self, at: u64, event: Value) -> Value {
        self.account(at, json!({"line":{"event":event,"at_ms":at,"given":Self::given()}}))
    }

    fn tick(&self, at: u64) -> Value {
        self.line(at, json!({"tick":{"scope":self.scope}}))
    }

    fn effect(out: &Value, name: &str) -> Value {
        out["line"]["effects"].as_array().unwrap().iter()
            .find_map(|effect| effect.get(name))
            .unwrap_or_else(|| panic!("missing {name} in {out}"))
            .clone()
    }

    fn ready(&self, at: u64, open: &Value) -> Value {
        let permit = &open["permit"];
        let line = &permit["line"];
        let grant = test_account_turn(self.machine, &json!({"waits_for":{"permit":permit,"at_ms":at}}));
        assert!(grant["line_send"]["upgrade"].is_object(), "{grant}");
        self.line(at, json!({"upgraded":{"line":line,"backend":BackendId::from_bytes([8;16]).to_hex()}}));
        let frame = json!({"ready":{
            "place":"01".repeat(16),
            "places":[
                {"place":"01".repeat(16),"device":3,"name":"Wren","kind":"phone","speaks":[1,1]},
                {"place":"02".repeat(16),"device":4,"name":"Den","kind":"pc","speaks":[1,1]}
            ],
            "revisions":{"record":0,"queue":0,"recent":0}
        }});
        self.line(at, json!({"text":{"line":line,"body":frame.to_string()}}));
        line.clone()
    }

    fn word(&self, at: u64, line: &Value, rival: bool) -> Value {
        self.verdict(at, line, line::Word {
            n: 1, seen: 0, device: rival.then(|| DeviceId::new(4).unwrap()),
            act: rival.then(|| Act::new(1).unwrap()), away: false, car: false,
        })
    }

    fn verdict(&self, at: u64, line: &Value, word: line::Word) -> Value {
        let frame = line::ServerFrame::Host(word).encode().unwrap();
        let body = std::str::from_utf8(frame.bytes()).unwrap();
        self.line(at, json!({"text":{"line":line,"body":body}}))
    }

    fn state(&self) -> PlayerState {
        let playing = self.playing.get();
        PlayerState {
            queue_number: 9,
            playing,
            sounding_queue: playing.then_some(9),
            full: Full {
                now: Some(nexus_core::link::message::Entry {
                    id: "moon".into(), title: "Moon road".into(), duration: 240, ..Default::default()
                }),
                ..Default::default()
            },
            ..Default::default()
        }
    }

    fn player(&self, at: u64) -> Output {
        let mut phone = self.phone.lock().unwrap();
        let out = phone.turn(Input {
            machine: self.machine, now_ms: at, event: Event::Ingress, player: self.state(),
            nonces: Vec::new(), choices: Vec::new(), car: None, in_jam: false, line_status: None,
            forget_host: false, events: Vec::new(),
        },
            &|command, _, who, _, _, _| {
                assert_eq!((command, who), (&Command::Moved, Who::Nobody));
                assert!(self.fenced.get().is_some(), "fence before stop");
                self.playing.set(false);
                Some(ApplyResult { changed:1, player:self.state() })
            },
            &|act, set| self.fenced.set(set.then_some(act)));
        assert!(!out.ingress_fault);
        assert!(out.contract_broken.is_empty());
        out
    }

    fn hold(&self, at: u64) -> Value {
        if let Some(report) = self.player(at).effects.into_iter().find_map(|effect| effect.get("host_report").cloned()) {
            self.report.replace(Some(report));
        }
        assert!(self.playing.get(), "sound holds until the stopping verdict");
        let report = self.report.borrow().clone().expect("the phone published a report");
        assert_eq!(report["sounding"], true);
        report
    }

    fn first_retirement(&self) -> Value {
        let out = self.line(2, json!({"host":{"configure":{
            "scope":self.scope,"sharing":false,"eligible_until_ms":120_000,"report":self.hold(2)
        }}}));
        let line = self.ready(RECOVERED, &Self::effect(&out, "open"));
        self.word(RECOVERED, &line, false);
        self.hold(RECOVERED);
        let closed = self.tick(RECOVERED + 5_000);
        assert_eq!(Self::effect(&closed, "cancel")["line"], line);
        self.hold(RECOVERED + 5_000);
        closed
    }

    fn replay(&self, writes: bool) -> u64 {
        let mut closing = self.first_retirement();
        for index in 0..3 {
            let at = closing["line"]["next_ms"].as_u64().unwrap();
            let line = self.ready(at, &Self::effect(&self.tick(at), "open"));
            let first = self.word(at, &line, true);
            if index == 2 {
                let out = self.player(at);
                assert!(!self.playing.get(), "the bridge must give way after two uncovered rival lines");
                assert!(out.effects.iter().any(|effect| effect.get("host_stopped").is_some()));
                return at - RECOVERED;
            }
            self.hold(at);
            let grant_at = if writes { at } else { at + 1_800 };
            let offer = if writes { first } else { self.tick(grant_at) };
            let permit = Self::effect(&offer, "send")["permit"].clone();
            let grant = test_account_turn(self.machine, &json!({"waits_for":{"permit":permit,"at_ms":grant_at}}));
            let write = &grant["line_send"]["report"]["write"];
            assert!(write["seq"].is_number(), "{grant}");
            let end = if writes {
                self.line(at + 1, json!({"host":{"written":{"permit":permit}}}));
                at + 5_000
            } else {
                write["write_by_ms"].as_u64().unwrap()
            };
            self.hold(end - 1);
            closing = if writes {
                let closed = self.tick(end);
                assert_eq!(Self::effect(&closed, "cancel")["line"], line);
                closed
            } else {
                // The writer cancels its socket at write_by, before the account watchdog.
                self.line(end, json!({"closed":{"line":line}}))
            };
            self.hold(end);
        }
        unreachable!()
    }
}

impl Drop for Rig {
    fn drop(&mut self) {
        test_close_machine(self.machine);
    }
}

#[test]
fn the_bridge_preserves_the_unwritten_claim_only_for_the_nobody_query() {
    let rig = Rig::new();
    let report = rig.hold(2);
    let opened = rig.line(2, json!({"host":{"configure":{
        "scope":rig.scope,"sharing":false,"eligible_until_ms":120_000,"report":report,
    }}}));
    let wire = rig.ready(RECOVERED, &Rig::effect(&opened, "open"));
    let line: LineId = serde_json::from_value(wire.clone()).unwrap();
    let act = Act::new(report["act"].as_u64().unwrap()).unwrap();

    let complete = |offer: Value, at| {
        let permit = Rig::effect(&offer, "send")["permit"].clone();
        let granted = test_account_turn(rig.machine, &json!({"waits_for":{"permit":permit,"at_ms":at}}));
        let seq = granted["line_send"]["report"]["write"]["seq"].as_u64().unwrap();
        rig.line(at + 1, json!({"host":{"written":{"permit":permit}}}));
        seq
    };
    let own = DeviceId::new(3);
    let held = rig.word(RECOVERED, &wire, false);
    let claimed = complete(held, RECOVERED);
    rig.verdict(RECOVERED + 2, &wire, line::Word {
        n: 2, seen: claimed, device: own, act: Some(act), away: false, car: false,
    });

    let tell = |at, sounding| {
        let mut report = report.clone();
        report["sounding"] = json!(sounding);
        rig.line(at, json!({"host":{"report":{"scope":rig.scope,"report":report}}}))
    };
    let quiet = complete(tell(1_500, false), 1_500);
    rig.verdict(1_502, &wire, line::Word {
        n: 3, seen: quiet, device: own, act: Some(act), away: false, car: false,
    });
    tell(2_000, true);
    rig.tick(4_500);
    let claim = |hold| link_claim_for_stop(rig.machine, line, act, hold);
    assert_eq!(claim(ClaimHold::Bounded), Some(claimed));
    assert!(claim(ClaimHold::UntilWritten) > Some(quiet));
    assert_eq!(claim(ClaimHold::GiveWay), None);
}

#[test]
fn p50_blocked_writes_give_way_on_the_third_rival_word() {
    let elapsed = Rig::new().replay(false);
    eprintln!("S33 blocked-write stop: {elapsed} ms from the start of recovery");
    assert!(elapsed <= 20_000);
}

#[test]
fn p50_written_but_unanswered_reports_give_way_on_the_third_rival_word() {
    let elapsed = Rig::new().replay(true);
    eprintln!("S33 unanswered-write stop: {elapsed} ms from the start of recovery");
    assert!(elapsed <= 20_000);
}
