//! P71: whether the phone keeps the follower card (the hold) while it only follows another
//! device, decided once a turn from what the turn gives it (design P71 section 4, the lead's
//! rulings of 9 Dec). It has no clock of its own: the turn's, which counts through sleep.
//! Slice A only decides; nothing is drawn, posted or held from it yet.

use serde::Serialize;

/// How long the hold outlives the phone's own line being down (ruling 8).
pub(crate) const LINE_DOWN_MS: u64 = 120_000;

/// Who core shows as the host (`HostRule::shown`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Host {
    /// Nobody, or the phone is in the car.
    Nobody,
    /// This phone: it sounds, holds or starts its own.
    Here,
    /// Another device.
    There,
    /// Another device, held: it is away, or this phone's own line is down.
    Held,
}

/// This phone's line, from the line client's status.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Line {
    Up,
    /// Lost and coming back (opening, reopening, unavailable after a ready line).
    Down,
    /// Let go on purpose (not eligible, or closed: recents, sign-out), or Offline, or linking
    /// off: nothing to follow by.
    Gone,
}

/// What a turn gives the hold.
#[derive(Clone, Copy, Debug)]
pub(crate) struct Seen {
    pub now_ms: u64,
    pub visible: bool,
    pub service_foreground: bool,
    /// Android refused the card's foreground since the last turn.
    pub card_failed: bool,
    pub host: Host,
    pub in_car: bool,
    pub line: Line,
    /// A hand-over to or from this phone is under way.
    pub moving: bool,
    pub signed_out: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Face { Host, Own }

/// The card's line, as a kind (its words name the host, and are the app's: slice B).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Says { Away, Reconnecting, Moving }

/// Why the hold ended, on the turn it did.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Ended { Nobody, Here, Car, LetGo, SignedOut, LineDown, Refused }

/// The decision (`card` in the snapshot).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub(crate) struct Card {
    pub face: Face,
    /// The hold is in force: the card shows the host and keeps the phone awake.
    pub hold: bool,
    /// A hold may begin now (Android allows a foreground start).
    pub may_begin: bool,
    pub controls: bool,
    pub line: Option<Says>,
    /// When the hold ends if nothing changes (the line down's 2 minutes).
    pub ends_at_ms: Option<u64>,
    pub ended: Option<Ended>,
}

#[derive(Debug, Default)]
pub(crate) struct FollowHold {
    held: bool,
    /// While held, the line went down then.
    down_since: Option<u64>,
    /// Android refused the card: nothing begins again until the app is next shown.
    refused: bool,
    was_visible: bool,
}

impl FollowHold {
    pub(crate) fn turn(&mut self, seen: Seen) -> Card {
        if seen.visible && !self.was_visible {
            self.refused = false;
        }
        self.was_visible = seen.visible;
        let was_held = self.held;
        let ended = self.end(&seen);
        if let Some(why) = ended {
            (self.held, self.down_since) = (false, None);
            self.refused |= why == Ended::Refused;
        }
        let may_begin = (seen.visible || seen.service_foreground) && !self.refused;
        let down = seen.line == Line::Down;
        if !down {
            self.down_since = None;
        }
        if ended.is_none() && !self.held && may_begin && !down && seen.host == Host::There {
            self.held = true;
        }
        let following = self.held;
        Card {
            face: if following { Face::Host } else { Face::Own },
            hold: self.held,
            may_begin,
            controls: following && !down && seen.host == Host::There && !seen.moving,
            line: following.then(|| if down { Some(Says::Reconnecting) } else if seen.host == Host::Held { Some(Says::Away) }
                else if seen.moving { Some(Says::Moving) } else { None }).flatten(),
            ends_at_ms: self.down_since.map(|since| since.saturating_add(LINE_DOWN_MS)),
            ended: ended.filter(|_| was_held),
        }
    }

    /// The endings of table 4.1 that come at once, and the line down's clock.
    fn end(&mut self, seen: &Seen) -> Option<Ended> {
        let why = if seen.signed_out {
            Ended::SignedOut
        } else if seen.in_car {
            Ended::Car
        } else if seen.line == Line::Gone {
            Ended::LetGo
        } else if seen.card_failed {
            Ended::Refused
        } else if seen.host == Host::Here {
            Ended::Here
        } else if seen.line == Line::Down {
            // (Core's own view lasts only its ten seconds of a lost line: not read meanwhile.)
            if !self.held {
                return None;
            }
            let since = *self.down_since.get_or_insert(seen.now_ms);
            if seen.now_ms < since.saturating_add(LINE_DOWN_MS) {
                return None;
            }
            Ended::LineDown
        } else if seen.host == Host::Nobody {
            Ended::Nobody
        } else {
            return None;
        };
        Some(why)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Following a host that plays, the app on screen, the line up.
    fn there(now_ms: u64) -> Seen {
        Seen { now_ms, visible: true, service_foreground: false, card_failed: false, host: Host::There,
            in_car: false, line: Line::Up, moving: false, signed_out: false }
    }

    fn behind(now_ms: u64) -> Seen {
        Seen { visible: false, ..there(now_ms) }
    }

    /// A hold begun with the app on screen, then the app behind.
    fn holding() -> FollowHold {
        let mut hold = FollowHold::default();
        assert!(hold.turn(there(0)).hold);
        assert!(hold.turn(behind(1_000)).hold);
        hold
    }

    // ---- Table 4.1, row by row ----

    #[test]
    fn the_host_starts_playing_with_the_app_in_front_and_the_hold_begins() {
        let card = FollowHold::default().turn(there(0));
        assert_eq!(card, Card { face: Face::Host, hold: true, may_begin: true, controls: true, line: None, ends_at_ms: None, ended: None });
    }

    #[test]
    fn the_host_starts_playing_while_held_and_the_hold_continues() {
        let mut hold = holding();
        assert!(hold.turn(behind(5_000)).hold);
    }

    #[test]
    fn the_host_starts_playing_with_the_phone_asleep_and_not_holding_and_nothing_begins() {
        let mut hold = FollowHold::default();
        let card = hold.turn(behind(0));
        assert!(!card.hold && !card.may_begin, "{card:?}");
        assert_eq!((card.face, card.controls, card.line), (Face::Own, false, None));
        // It begins when the app is next opened.
        assert!(hold.turn(there(9_000)).hold);
    }

    #[test]
    fn the_host_pauses_and_the_hold_lasts_while_core_shows_a_host() {
        // Ruling 9: no clock of its own. (Core's word is the same for a paused host: There.)
        let mut hold = holding();
        for at in [599_000, 601_000, 900_000] {
            assert!(hold.turn(behind(at)).hold, "{at}");
        }
        let card = hold.turn(Seen { host: Host::Nobody, ..behind(901_000) });
        assert_eq!((card.hold, card.ended, card.face), (false, Some(Ended::Nobody), Face::Own));
    }

    #[test]
    fn the_host_stops_being_the_host_held_away_first_then_nobody() {
        let mut hold = holding();
        let away = hold.turn(Seen { host: Host::Held, ..behind(2_000) });
        assert_eq!((away.hold, away.controls, away.line, away.face), (true, false, Some(Says::Away), Face::Host));
        let gone = hold.turn(Seen { host: Host::Nobody, ..behind(12_000) });
        assert_eq!((gone.hold, gone.ended), (false, Some(Ended::Nobody)));
    }

    #[test]
    fn another_device_becoming_the_host_keeps_the_hold() {
        // (Core shows There for the new host: the same to the hold; its name is the app's.)
        let mut hold = holding();
        assert!(hold.turn(behind(3_000)).hold);
    }

    #[test]
    fn the_phones_link_drops_and_the_hold_lasts_two_minutes() {
        let mut hold = holding();
        let down = |at| Seen { line: Line::Down, host: Host::Held, ..behind(at) };
        let card = hold.turn(down(10_000));
        assert_eq!((card.hold, card.controls, card.line, card.ends_at_ms), (true, false, Some(Says::Reconnecting), Some(130_000)));
        // Core shows nobody after its own ten seconds: not read while the line is down.
        assert!(hold.turn(Seen { host: Host::Nobody, ..down(25_000) }).hold);
        assert!(hold.turn(Seen { host: Host::Nobody, ..down(129_000) }).hold, "1:59");
        assert!(hold.turn(Seen { host: Host::Nobody, ..down(129_999) }).hold);
        let over = hold.turn(Seen { host: Host::Nobody, ..down(131_000) });
        assert_eq!((over.hold, over.ended, over.ends_at_ms), (false, Some(Ended::LineDown), None));
    }

    #[test]
    fn first_turn_after_clock_jump_past_two_minutes_ends_the_hold() {
        let mut hold = holding();
        let down = hold.turn(Seen { line: Line::Down, host: Host::Held, ..behind(10_000) });
        assert!(down.hold && down.ends_at_ms == Some(130_000));
        // CPU slept past two minutes with no intermediate ticks: the very first wake ends the hold.
        let woke = hold.turn(Seen { line: Line::Down, host: Host::Nobody, ..behind(600_000) });
        assert_eq!((woke.hold, woke.face, woke.ended, woke.ends_at_ms), (false, Face::Own, Some(Ended::LineDown), None));
    }

    #[test]
    fn the_link_comes_back_at_1_59_with_the_host_still_there_and_the_hold_goes_on() {
        let mut hold = holding();
        hold.turn(Seen { line: Line::Down, ..behind(10_000) });
        let back = hold.turn(behind(129_000));
        assert_eq!((back.hold, back.controls, back.ends_at_ms, back.line), (true, true, None, None));
        // A later drop has its own two minutes.
        let again = hold.turn(Seen { line: Line::Down, ..behind(200_000) });
        assert_eq!(again.ends_at_ms, Some(320_000));
        assert!(hold.turn(Seen { line: Line::Down, ..behind(201_000) }).hold, "2:01 after the first drop");
    }

    #[test]
    fn the_line_drops_and_the_host_goes_meanwhile_and_the_hold_ends_when_the_line_is_back() {
        let mut hold = holding();
        hold.turn(Seen { line: Line::Down, host: Host::Nobody, ..behind(10_000) });
        let back = hold.turn(Seen { host: Host::Nobody, ..behind(60_000) });
        assert_eq!((back.hold, back.ended), (false, Some(Ended::Nobody)));
    }

    #[test]
    fn the_music_taken_to_the_phone_ends_the_hold_and_the_face_is_its_own() {
        // Play here, This phone, a local start, the PC handing to the phone awake or asleep: core
        // shows this phone as soon as it sounds or starts. The phone beginning its own music while
        // following is the same.
        let mut hold = holding();
        let card = hold.turn(Seen { host: Host::Here, service_foreground: true, ..behind(4_000) });
        assert_eq!((card.face, card.hold, card.ended), (Face::Own, false, Some(Ended::Here)));
    }

    #[test]
    fn a_hand_over_under_way_disables_the_controls() {
        // Ruling 7.
        let mut hold = holding();
        let card = hold.turn(Seen { moving: true, ..behind(4_000) });
        assert_eq!((card.hold, card.controls, card.line), (true, false, Some(Says::Moving)));
        assert!(hold.turn(behind(5_000)).controls);
    }

    #[test]
    fn the_phone_handing_its_music_to_the_pc_begins_the_hold_without_a_new_start() {
        // Media3 still holds the service in the foreground after the phone's own pause.
        let mut hold = FollowHold::default();
        assert!(!hold.turn(Seen { host: Host::Here, service_foreground: true, ..behind(0) }).hold);
        let card = hold.turn(Seen { service_foreground: true, ..behind(500) });
        assert_eq!((card.hold, card.may_begin, card.face), (true, true, Face::Host));
    }

    #[test]
    fn the_car_connecting_ends_the_hold_at_once_and_its_going_begins_one_only_if_allowed() {
        let mut hold = holding();
        let car = hold.turn(Seen { in_car: true, host: Host::Nobody, ..behind(2_000) });
        assert_eq!((car.hold, car.face, car.ended), (false, Face::Own, Some(Ended::Car)));
        assert!(!hold.turn(behind(20_000)).hold, "the car gone, the app behind, the service not in front");
        assert!(hold.turn(there(21_000)).hold, "the app opened");
    }

    #[test]
    fn the_car_connecting_while_the_line_is_down_ends_the_hold_at_once() {
        let mut hold = holding();
        hold.turn(Seen { line: Line::Down, ..behind(2_000) });
        let car = hold.turn(Seen { in_car: true, line: Line::Down, ..behind(3_000) });
        assert_eq!((car.hold, car.ended, car.ends_at_ms), (false, Some(Ended::Car), None));
    }

    #[test]
    fn sign_out_ends_the_hold_at_once() {
        let mut hold = holding();
        let card = hold.turn(Seen { signed_out: true, ..behind(2_000) });
        assert_eq!((card.hold, card.ended), (false, Some(Ended::SignedOut)));
    }

    #[test]
    fn offline_switched_on_ends_the_hold_at_once_even_with_core_still_showing_the_host() {
        let mut hold = holding();
        let card = hold.turn(Seen { line: Line::Gone, ..behind(2_000) });
        assert_eq!((card.hold, card.ended, card.face), (false, Some(Ended::LetGo), Face::Own));
    }

    #[test]
    fn the_app_closed_from_recents_lets_go_of_the_line_and_ends_the_hold() {
        // (The line closed on purpose says `away`; so does slice A's 30 s quiet close.)
        let mut hold = holding();
        let card = hold.turn(Seen { line: Line::Gone, host: Host::Held, ..behind(2_000) });
        assert_eq!((card.hold, card.ended), (false, Some(Ended::LetGo)));
    }

    #[test]
    fn a_process_started_again_holds_nothing_until_the_app_is_opened() {
        // Android stopping the process, a restart, an update: a new hold begins from nothing.
        let mut hold = FollowHold::default();
        assert!(!hold.turn(behind(0)).hold);
        assert!(hold.turn(there(1_000)).hold);
    }

    #[test]
    fn opening_the_app_while_following_and_not_holding_begins_the_hold() {
        let mut hold = FollowHold::default();
        hold.turn(behind(0));
        assert!(hold.turn(there(60_000)).hold);
    }

    // ---- Android refusing the card ----

    #[test]
    fn card_failed_while_a_hold_may_begin_ends_it_and_nothing_begins_again_until_the_app_is_shown_again() {
        let mut hold = FollowHold::default();
        assert!(hold.turn(there(0)).hold);
        let failed = hold.turn(Seen { card_failed: true, ..there(100) });
        assert_eq!((failed.hold, failed.may_begin, failed.ended), (false, false, Some(Ended::Refused)));
        // Still on screen: not tried again on every turn, and face/controls stay off.
        let again = hold.turn(there(200));
        assert_eq!((again.hold, again.face, again.controls), (false, Face::Own, false));
        assert!(!hold.turn(Seen { service_foreground: true, ..behind(300) }).hold);
        assert!(hold.turn(there(5_000)).hold, "shown again");
    }

    // ---- The states of 3.1 ----

    #[test]
    fn each_state_has_its_face_hold_and_controls() {
        let base = there(0);
        let cases = [
            ("S0 nothing anywhere", Seen { host: Host::Nobody, ..base }, Face::Own, false, false),
            ("S1 this phone plays", Seen { host: Host::Here, ..base }, Face::Own, false, false),
            ("S2/S3 follows a host", base, Face::Host, true, true),
            ("S4 host unreachable (not held)", Seen { host: Host::Held, ..base }, Face::Own, false, false),
            ("S5 hand-over", Seen { moving: true, ..base }, Face::Host, true, false),
            ("S6 Android Auto", Seen { in_car: true, host: Host::Nobody, ..base }, Face::Own, false, false),
            ("S7 Offline", Seen { line: Line::Gone, ..base }, Face::Own, false, false),
            ("S8 signed out", Seen { signed_out: true, host: Host::Nobody, ..base }, Face::Own, false, false),
        ];
        for (name, seen, face, hold, controls) in cases {
            let card = FollowHold::default().turn(seen);
            assert_eq!((card.face, card.hold, card.controls), (face, hold, controls), "{name}");
        }
        // S4 reached from S2 keeps the hold, controls off, face host.
        let mut held = holding();
        let s4 = held.turn(Seen { host: Host::Held, ..behind(2_000) });
        assert_eq!((s4.face, s4.hold, s4.controls, s4.line), (Face::Host, true, false, Some(Says::Away)));
    }
}
