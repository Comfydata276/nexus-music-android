//! The port's contract (P34 round 4): what the app hands the bridge as `events`, and the order it
//! hands them in. Checked here, on every report in the app (debug builds and tests: a violation
//! fails) and on every turn in the bridge (release: counted, and the offending event read safely).
//!
//! **C1 A ticket is opened once and ended once.** `asked` opens a ticket; `loaded` or `dropped` ends
//! it. A ticket is not opened while it is open; an end names a ticket that is open; a ticket still
//! open `OPEN_MOST_MS` after it was opened was never ended.
//! **C2 Never both.** A ticket ended `dropped` is never `loaded` after, nor one `loaded` `dropped`.
//! **C3 A ticket is opened at its tap, before anything that depends on it.** Its tap is not after
//! the moment it is reported; its end comes after it (C1); its music's start comes after its end.
//! **C4 `went` reports a change, and who made it.** A start only when stopped, or with a new queue
//! while going; a stop only when going. A person's start with a new queue follows a ticket loaded
//! or a press since the last change (only core starts a new queue by itself).
//! **C5 Times never go backwards.** Each press's and each `went`'s time is at or after the last
//! such time, and none is after the bridge's now.
//! **C6 With the one-host switch off, the port changes nothing of today's linking.** No events are
//! sent, and no start is asked for that today's linking would not ask for (an in-app PLAY's
//! ticket, which sets `choosing`, and so "Busy" to other devices).
//!
//! **The safe reading** (release; the bridge's own state either way). An event that breaks a
//! clause is not taken, and nothing is inferred from it; each break is counted (`contract_count`,
//! and a line per clause in Diagnostics' local lines, counted there). Per clause:
//! - C1: a second `asked` for an open ticket is not taken (the first tap stands); an end for a
//!   ticket not open is not taken (no tap is credited, none is cleared); a ticket open too long is
//!   forgotten here, and its tap is never credited.
//! - C2: a `loaded` after `dropped` is not taken: the dropped request's tap times nothing.
//! - C3: an `asked` whose tap is after the report is not taken: its start is then timed from a
//!   press of its own, or from the turn that first sees it.
//! - C4: a start or a stop that is no change is not taken (no activation, no press cleared); a
//!   person's start of a new queue with no press or ticket is not taken as a start of theirs:
//!   the turn's own look at the player makes its activation, timed from that turn (R3's fallback).
//! - C5: a press or a `went` whose time goes backwards, or is ahead of now, is not taken.
//! - C6: with the switch off every event is dropped unread, as though none was sent.

use std::collections::{BTreeMap, VecDeque};

use serde::{Deserialize, Serialize};

/// The longest a ticket may stay open: a car's lookup (seven seconds at most to wait, then the
/// server's own reads) or a long list's page read, with room to spare.
pub(crate) const OPEN_MOST_MS: u64 = 120_000;

/// How many ended tickets are remembered, for C2.
const ENDED_KEPT: usize = 64;

/// One thing that happened on the phone, as the app reports it (P34 round 3, 4).
#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq)]
#[serde(rename_all = "snake_case")]
pub(crate) enum HostEvent {
    /// A press of the person's here, of any kind, on the bridge's clock.
    Press { at_ms: u64 },
    /// A start asked for here that is looked up before it plays (a ticket), taken at the tap.
    /// `play`: the in-app PLAY (not the car's or a controller's request).
    Asked {
        ticket: u64,
        at_ms: u64,
        #[serde(default)]
        play: bool,
    },
    /// That start's queue was handed to the player.
    Loaded { ticket: u64 },
    /// That start came to nothing (overtaken, failed, refused).
    Dropped { ticket: u64 },
    /// A new reporter (round 5, LATER 3b): the service was made again, and its `LinkSide`
    /// with it. The old one's tickets end here, unread (its requests died with it), and the
    /// player's last change is not known to the new one.
    Attached {},
    /// The player started (`going`, from stopped or with a new queue) or stopped; `by_core`:
    /// carrying out a command of core's, not a press's doing; `at_ms`: when.
    Went {
        going: bool,
        #[serde(default)]
        new_queue: bool,
        #[serde(default)]
        by_core: bool,
        #[serde(default)]
        at_ms: Option<u64>,
    },
}

#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Ended {
    Loaded,
    Dropped,
}

/// What the contract remembers between reports.
#[derive(Serialize, Deserialize, Default, Clone, Debug)]
pub(crate) struct Contract {
    /// Tickets open: when they were reported open.
    open: BTreeMap<u64, u64>,
    ended: VecDeque<(u64, Ended)>,
    last_at: Option<u64>,
    going: Option<bool>,
    /// Since the last change: a press, or a ticket loaded (C4).
    pressed_since: bool,
    loaded_since: bool,
    /// Breaks found so far (counted in release).
    pub(crate) broken: u64,
}

impl Contract {
    /// Checks one event, reported at `now_ms`; the clause it breaks, if any. The contract's own
    /// state moves on either way, as the safe reading has it (a broken event is not taken).
    pub(crate) fn check(&mut self, event: &HostEvent, now_ms: u64, one_host: bool) -> Option<&'static str> {
        let broken = self.judge(event, now_ms, one_host);
        if broken.is_some() {
            self.broken += 1;
        } else {
            self.take(event);
        }
        broken
    }

    /// C1's lasting half: a ticket open too long.
    pub(crate) fn overdue(&mut self, now_ms: u64) -> Option<&'static str> {
        let stale: Vec<_> = self.open.iter().filter(|(_, at)| now_ms.saturating_sub(**at) > OPEN_MOST_MS).map(|(ticket, _)| *ticket).collect();
        if stale.is_empty() {
            return None;
        }
        for ticket in stale {
            self.open.remove(&ticket);
        }
        self.broken += 1;
        Some("C1: a ticket was never ended")
    }

    fn judge(&self, event: &HostEvent, now_ms: u64, one_host: bool) -> Option<&'static str> {
        if !one_host && matches!(event, HostEvent::Asked { play: true, .. }) {
            return Some("C6: with the switch off, an in-app PLAY asked for a ticket");
        }
        match *event {
            HostEvent::Asked { ticket, at_ms, .. } => {
                if self.open.contains_key(&ticket) {
                    return Some("C1: a ticket opened while it is open");
                }
                if self.ended.iter().any(|(ended, _)| *ended == ticket) {
                    return Some("C1: a ticket opened again after it was ended");
                }
                if at_ms > now_ms {
                    return Some("C3: a ticket's tap is after the moment it is reported");
                }
            }
            HostEvent::Loaded { ticket } | HostEvent::Dropped { ticket } => {
                let loaded = matches!(event, HostEvent::Loaded { .. });
                if let Some((_, how)) = self.ended.iter().find(|(ended, _)| *ended == ticket) {
                    return Some(match (how, loaded) {
                        (Ended::Dropped, true) => "C2: a ticket loaded after it was dropped",
                        (Ended::Loaded, false) => "C2: a ticket dropped after it was loaded",
                        _ => "C1: a ticket ended twice",
                    });
                }
                if !self.open.contains_key(&ticket) {
                    return Some("C1: a ticket ended that was never opened");
                }
            }
            HostEvent::Press { at_ms } => {
                if self.last_at.is_some_and(|last| at_ms < last) || at_ms > now_ms {
                    return Some("C5: a press's time goes backwards, or is ahead of now");
                }
            }
            HostEvent::Went { going, new_queue, by_core, at_ms } => {
                if let Some(at) = at_ms
                    && (self.last_at.is_some_and(|last| at < last) || at > now_ms)
                {
                    return Some("C5: a change's time goes backwards, or is ahead of now");
                }
                match (going, self.going) {
                    (true, Some(true)) if !new_queue => return Some("C4: a start reported while already going, with the same queue"),
                    (false, Some(false)) => return Some("C4: a stop reported while already stopped"),
                    _ => {}
                }
                if going && new_queue && !by_core && !self.pressed_since && !self.loaded_since {
                    return Some("C4: a person's start of a new queue with no press and no ticket loaded since the last change");
                }
            }
            HostEvent::Attached {} => {}
        }
        None
    }

    fn take(&mut self, event: &HostEvent) {
        match *event {
            HostEvent::Asked { ticket, at_ms: _, .. } => {
                self.open.insert(ticket, self.last_at.unwrap_or(0).max(0));
            }
            HostEvent::Loaded { ticket } | HostEvent::Dropped { ticket } => {
                self.open.remove(&ticket);
                let how = if matches!(event, HostEvent::Loaded { .. }) { Ended::Loaded } else { Ended::Dropped };
                self.ended.push_back((ticket, how));
                while self.ended.len() > ENDED_KEPT {
                    self.ended.pop_front();
                }
                if how == Ended::Loaded {
                    self.loaded_since = true;
                }
            }
            HostEvent::Press { at_ms } => {
                self.last_at = Some(at_ms);
                self.pressed_since = true;
            }
            HostEvent::Went { going, at_ms, .. } => {
                if let Some(at) = at_ms {
                    self.last_at = Some(at);
                }
                self.going = Some(going);
                self.pressed_since = false;
                self.loaded_since = false;
            }
            HostEvent::Attached {} => {
                self.open.clear();
                self.going = None;
                self.loaded_since = false;
            }
        }
    }

    /// The account was retired (round 5, LATER 3a): its tickets end with it, unread.
    pub(crate) fn forget_open(&mut self) {
        self.open.clear();
        self.loaded_since = false;
    }

    /// When a ticket was opened, on the contract's clock (for C1's lasting half).
    pub(crate) fn opened(&mut self, ticket: u64, now_ms: u64) {
        if let Some(at) = self.open.get_mut(&ticket) {
            *at = now_ms;
        }
    }
}

/// The app's check of one report (debug builds and tests): `{"state", "event", "now_ms",
/// "one_host"}` in, `{"state", "broken"}` out.
#[derive(Deserialize)]
pub(crate) struct CheckIn {
    #[serde(default)]
    state: Option<Contract>,
    event: HostEvent,
    now_ms: u64,
    one_host: bool,
}

#[derive(Serialize)]
pub(crate) struct CheckOut {
    state: Contract,
    broken: Option<&'static str>,
}

pub(crate) fn check_one(given: CheckIn) -> CheckOut {
    let mut state = given.state.unwrap_or_default();
    let mut broken = state.check(&given.event, given.now_ms, given.one_host);
    if broken.is_none()
        && let HostEvent::Asked { ticket, .. } = given.event
    {
        state.opened(ticket, given.now_ms);
    }
    if broken.is_none() {
        broken = state.overdue(given.now_ms);
    }
    CheckOut { state, broken }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(events: &[HostEvent], one_host: bool) -> Vec<&'static str> {
        let mut contract = Contract::default();
        events.iter().filter_map(|event| {
            let broken = contract.check(event, 100_000, one_host);
            if broken.is_none() && let HostEvent::Asked { ticket, .. } = event {
                contract.opened(*ticket, 100_000);
            }
            broken
        }).collect()
    }

    #[test]
    fn each_clause_is_checked() {
        use HostEvent::*;
        let went = |going, new_queue, by_core| Went { going, new_queue, by_core, at_ms: None };
        // The car's order at 86bf82f: dropped (its request's end) before loaded.
        assert_eq!(run(&[Asked { ticket: 1, at_ms: 10, play: false }, Dropped { ticket: 1 }, Loaded { ticket: 1 }], true), ["C2: a ticket loaded after it was dropped"]);
        assert_eq!(run(&[Loaded { ticket: 9 }], true), ["C1: a ticket ended that was never opened"]);
        assert_eq!(run(&[Asked { ticket: 1, at_ms: 10, play: false }, Asked { ticket: 1, at_ms: 10, play: false }], true), ["C1: a ticket opened while it is open"]);
        assert_eq!(run(&[Asked { ticket: 1, at_ms: 200_000, play: false }], true), ["C3: a ticket's tap is after the moment it is reported"]);
        assert_eq!(run(&[went(true, true, false)], true), ["C4: a person's start of a new queue with no press and no ticket loaded since the last change"]);
        assert_eq!(run(&[Press { at_ms: 5 }, went(true, true, false), went(true, false, false)], true), ["C4: a start reported while already going, with the same queue"]);
        assert_eq!(run(&[went(false, false, false), went(false, false, false)], true), ["C4: a stop reported while already stopped"]);
        assert_eq!(run(&[Press { at_ms: 50 }, Press { at_ms: 40 }], true), ["C5: a press's time goes backwards, or is ahead of now"]);
        assert_eq!(run(&[Asked { ticket: 1, at_ms: 10, play: true }], false), ["C6: with the switch off, an in-app PLAY asked for a ticket"]);
        // A legal stream: nothing.
        assert!(run(&[
            Press { at_ms: 10 }, went(true, true, false), Asked { ticket: 2, at_ms: 20, play: false }, Press { at_ms: 30 },
            Loaded { ticket: 2 }, went(true, true, false), went(false, false, true), Press { at_ms: 40 }, went(true, false, false),
        ], true).is_empty());
        // C1's lasting half.
        let mut contract = Contract::default();
        assert_eq!(contract.check(&Asked { ticket: 3, at_ms: 10, play: false }, 1_000, true), None);
        contract.opened(3, 1_000);
        assert_eq!(contract.overdue(1_000 + OPEN_MOST_MS + 1), Some("C1: a ticket was never ended"));
        // Round 5, LATER 3b: a new reporter ends the old one's tickets unread; its first change
        // is not judged against the old player's.
        let mut contract = Contract::default();
        assert_eq!(contract.check(&Asked { ticket: 4, at_ms: 10, play: false }, 1_000, true), None);
        assert_eq!(contract.check(&Press { at_ms: 20 }, 1_000, true), None);
        assert_eq!(contract.check(&went(false, false, false), 1_000, true), None);
        assert_eq!(contract.check(&Attached {}, 1_000, true), None);
        assert_eq!(contract.overdue(1_000 + OPEN_MOST_MS + 1), None);
        assert_eq!(contract.check(&went(false, false, false), 1_000, true), None);
        assert_eq!(contract.check(&Loaded { ticket: 4 }, 1_000, true), Some("C1: a ticket ended that was never opened"));
        // LATER 3a: a retired account's tickets end with it.
        let mut contract = Contract::default();
        assert_eq!(contract.check(&Asked { ticket: 5, at_ms: 10, play: false }, 1_000, true), None);
        contract.forget_open();
        assert_eq!(contract.overdue(1_000 + OPEN_MOST_MS + 1), None);
        // The event as the app writes it.
        assert_eq!(serde_json::from_str::<HostEvent>(r#"{"attached":{}}"#).unwrap(), Attached {});
    }
}

/// The app's check of one report, `Core.nexusPortContract` (debug builds and tests).
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusPortContract<'l>(
    env: jni::JNIEnv<'l>, _: jni::objects::JClass<'l>, input: jni::objects::JByteArray<'l>,
) -> jni::sys::jbyteArray {
    crate::call_private(env, input, |given: CheckIn| Ok(check_one(given)))
}
