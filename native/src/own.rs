//! Hearts and the person's own lists keeping up by themselves (P76), as core decides it:
//!
//! - `likes::BarHeart`: when to read the song shown on Now Playing and the mini player for its
//!   heart (at once on a song change, coming to the front or back online, every 30 s, once
//!   more for a song that leaves the bar), and which answer counts;
//! - `own_lists::Lists`: when to look again at an open Liked songs, playlist or the list of
//!   playlists (opening it, coming to the front, every 30 s while on screen; one ask out,
//!   taken as lost after a minute, a failure backs off), and which answer is taken (none
//!   asked before Offline mode was switched on);
//! - `own_lists::kept_place`, `chosen_at`, `places_of`: where the scroll place and a selection
//!   go when the list changes under them.
//!
//! Each signed-in account holds one `Own` under a number. A sign-out closes it: an answer
//! that comes for a closed one is not taken and asks nothing (another account's turn).

use std::collections::HashMap;
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use nexus_core::likes::{BULK_HINT_PACE_MS, BarHeart, HintWork, LikeInbox};
use nexus_core::link::message::LikeHint;
use nexus_core::own_lists::{self, Lists, Moment, Seen, Ticket};
use serde::{Deserialize, Serialize};

use crate::call;

#[derive(Default)]
struct Own {
    bar: BarHeart,
    lists: Lists,
    inbox: LikeInbox,
    like_list_at: Option<u64>,
    liked_backoff_until: Option<u64>,
    offline_epoch: u64,
    hint_list_ticket: Option<u64>,
    hint_bar_number: Option<u64>,
    /// Core's tickets (opaque) by the number Kotlin was given.
    tickets: HashMap<u64, Ticket>,
    next_ticket: u64,
}

static HELD: Mutex<Option<HashMap<u64, Own>>> = Mutex::new(None);
static NEXT: AtomicU64 = AtomicU64::new(1);

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_ownOpen<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |_: bool| Ok(open()))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_ownClose<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |id: u64| Ok(close(id)))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_ownCall<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |given: OwnIn| ask(&given))
}

fn open() -> u64 {
    let id = NEXT.fetch_add(1, Ordering::SeqCst);
    HELD.lock().unwrap_or_else(|stuck| stuck.into_inner()).get_or_insert_with(HashMap::new).insert(id, Own::default());
    id
}

fn close(id: u64) -> bool {
    HELD.lock().unwrap_or_else(|stuck| stuck.into_inner()).get_or_insert_with(HashMap::new).remove(&id).is_some()
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct SeenIn {
    on_screen: bool,
    window_shown: bool,
    offline: bool,
}

impl From<&SeenIn> for Seen {
    fn from(seen: &SeenIn) -> Self {
        Seen { on_screen: seen.on_screen, window_shown: seen.window_shown, offline: seen.offline }
    }
}

/// One question, by name (`call`), with what it takes.
#[derive(Deserialize, Default)]
#[serde(default)]
struct OwnIn {
    own: u64,
    call: String,
    now: u64,
    /// `bar_look`: the song shown, if its id is known.
    song: Option<String>,
    /// `bar_look`, `bar_next`: the app in front with the screen on.
    shown: bool,
    offline: bool,
    /// `bar_answered`: the reading's number, and the song's like (None: not read).
    number: u64,
    liked: Option<bool>,
    /// The lists' calls: which list, what happened, how things stand, the ask's number.
    key: String,
    moment: String,
    seen: SeenIn,
    ticket: u64,
    /// `kept_place`, `carry`: the list's ids as drawn before and after, the row at the top of
    /// the view, the rows chosen.
    old: Vec<String>,
    new: Vec<String>,
    first: usize,
    places: Vec<usize>,
    ids: Vec<String>, all: bool, pending: Vec<String>, list_wanted: bool,
}

#[derive(Serialize, Default)]
struct OwnOut {
    /// `bar_look`, `like_drain`: the bar reading to ask now.
    #[serde(skip_serializing_if = "Option::is_none")]
    read: Option<Read>,
    /// `bar_answered`: the song and its like to take.
    #[serde(skip_serializing_if = "Option::is_none")]
    take: Option<Read>,
    /// `bar_next`, `list_next`, `like_drain`: when to look again; `kept_place`: the new top row.
    #[serde(skip_serializing_if = "Option::is_none")]
    at: Option<u64>,
    /// `list_ask`, `like_drain`: the ask made now.
    #[serde(skip_serializing_if = "Option::is_none")]
    ticket: Option<u64>,
    /// `list_answered`, `list_gone`, `list_failed`, `list_owed`.
    yes: bool,
    /// `carry`: the chosen rows' places in the new list.
    places: Vec<usize>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    songs: Vec<String>,
    /// `like_drain`: the offline epoch at launch, echoed back on `like_song_done`.
    number: u64,
}

#[derive(Serialize)]
struct Read {
    number: u64,
    id: String,
    liked: bool,
}

fn moment(name: &str) -> Result<Moment, String> {
    Ok(match name {
        "opened" => Moment::Opened,
        "front" => Moment::Front,
        "tick" => Moment::Tick,
        "forced" => Moment::Forced,
        "changed" => Moment::Changed,
        "playing" => Moment::Playing,
        other => return Err(format!("No moment {other}.")),
    })
}

fn ask(given: &OwnIn) -> Result<OwnOut, String> {
    let mut out = OwnOut::default();
    match given.call.as_str() {
        // Pure: no account needed.
        "kept_place" => {
            out.at = own_lists::kept_place(&given.old, &given.new, given.first).map(|at| at as u64);
            return Ok(out);
        }
        "carry" => {
            out.places = own_lists::places_of(&given.new, &own_lists::chosen_at(&given.old, given.places.iter().copied()));
            return Ok(out);
        }
        _ => {}
    }
    let mut all = HELD.lock().unwrap_or_else(|stuck| stuck.into_inner());
    // Closed (signed out, another account): nothing is asked, and no answer is taken.
    let Some(own) = all.get_or_insert_with(HashMap::new).get_mut(&given.own) else { return Ok(out) };
    let seen = Seen::from(&given.seen);
    match given.call.as_str() {
        "bar_look" => {
            out.read = own.bar.look(given.now, given.song.as_deref(), given.shown, given.offline)
                .map(|ask| Read { number: ask.number, id: ask.id, liked: false });
        }
        "bar_answered" => {
            out.take = own.bar.answered(given.now, given.number, given.liked).map(|(id, liked)| Read { number: given.number, id, liked });
            if own.hint_bar_number == Some(given.number) {
                own.hint_bar_number = None;
                own.inbox.bar_done();
            }
        }
        "bar_skipped" => {
            if own.hint_bar_number == Some(given.number) {
                own.hint_bar_number = None;
                own.inbox.bar_done();
                own.bar.look(given.now, given.song.as_deref(), false, true);
                own.bar.look(given.now, given.song.as_deref(), false, given.offline);
            }
        }
        "bar_next" => out.at = own.bar.next_ms(given.now, given.shown, given.offline),
        "list_ask" => {
            if let Some(ticket) = own.lists.ask(&given.key, moment(&given.moment)?, given.now, seen) {
                own.next_ticket += 1;
                own.tickets.insert(own.next_ticket, ticket);
                own.lists.started(&given.key, ticket, given.now);
                out.ticket = Some(own.next_ticket);
            }
        }
        "list_answered" => {
            if let Some(ticket) = own.tickets.remove(&given.ticket) {
                out.yes = own.lists.answered(&given.key, ticket);
                if out.yes && given.key == "liked" { own.liked_backoff_until = None; }
            }
            if own.hint_list_ticket == Some(given.ticket) {
                own.hint_list_ticket = None;
                own.inbox.list_done();
            }
        }
        "list_failed" => {
            if let Some(ticket) = own.tickets.remove(&given.ticket) {
                out.yes = own.lists.failed(&given.key, ticket, given.now);
                if out.yes && given.key == "liked" {
                    own.liked_backoff_until = own.lists.next_check_ms("liked", given.now, Seen { on_screen: true, window_shown: true, offline: false });
                }
            }
            if own.hint_list_ticket == Some(given.ticket) {
                own.hint_list_ticket = None;
                own.inbox.list_done();
            }
        }
        "list_skipped" => {
            if let Some(ticket) = own.tickets.remove(&given.ticket) {
                own.lists.outdated(&given.key, given.now);
                own.lists.answered(&given.key, ticket);
            }
            if own.hint_list_ticket == Some(given.ticket) {
                own.hint_list_ticket = None;
                own.inbox.list_done();
            }
        }
        "list_gone" => {
            if let Some(ticket) = own.tickets.remove(&given.ticket) {
                out.yes = own.lists.gone(&given.key, ticket);
            }
            if own.hint_list_ticket == Some(given.ticket) {
                own.hint_list_ticket = None;
                own.inbox.list_done();
            }
        }
        "list_next" => out.at = own.lists.next_check_ms(&given.key, given.now, seen),
        "list_owed" => out.yes = own.lists.owed_now(&given.key),
        "offline" => {
            own.lists.offline(given.offline);
            if given.offline {
                own.offline_epoch += 1;
                own.tickets.clear();
                own.inbox.clear_pending();
                own.like_list_at = None;
                own.liked_backoff_until = None;
            }
        }
        "like_hint" => {
            let hint = if given.all { LikeHint::All } else { LikeHint::Songs(given.ids.clone()) };
            own.inbox.receive(hint, given.shown, given.offline, &|id| given.pending.iter().any(|p| p == id));
            out.yes = own.inbox.has_owed();
        }
        "like_drain" => {
            let backoff = own.liked_backoff_until.filter(|&until| until > given.now);
            if backoff.is_none() { own.liked_backoff_until = None; }
            let list_blocked = own.lists.reading("liked", given.now) || backoff.is_some();
            let work = own.inbox.drain(given.now, given.shown, given.offline, list_blocked,
                given.list_wanted, own.bar.reading(given.now), given.song.as_deref(), &|id| given.pending.iter().any(|p| p == id));
            out.number = own.offline_epoch;
            for item in work {
                match item {
                    HintWork::ReadSong(id) => out.songs.push(id),
                    HintWork::ReadList => {
                        let m = if seen.on_screen { Moment::Changed } else { Moment::Playing };
                        if let Some(ticket) = own.lists.ask("liked", m, given.now, seen) {
                            own.next_ticket += 1; own.tickets.insert(own.next_ticket, ticket);
                            own.lists.started("liked", ticket, given.now); own.like_list_at = Some(given.now);
                            own.hint_list_ticket = Some(own.next_ticket);
                            out.ticket = Some(own.next_ticket);
                        } else { own.inbox.list_done(); }
                    }
                    HintWork::ReadBar => {
                        own.bar.wake();
                        out.read = own.bar.look(given.now, given.song.as_deref(), given.shown, given.offline)
                            .map(|ask| { own.hint_bar_number = Some(ask.number); Read { number: ask.number, id: ask.id, liked: false } });
                        if out.read.is_none() { own.inbox.bar_done(); }
                    }
                }
            }
            if given.shown && !given.offline && own.inbox.has_owed() {
                let pace = own.like_list_at.map(|t| t.saturating_add(BULK_HINT_PACE_MS)).filter(|&due| due > given.now);
                out.at = match (pace, backoff) {
                    (Some(a), Some(b)) => Some(a.max(b)),
                    (Some(a), None) => Some(a),
                    (None, Some(b)) => Some(b),
                    (None, None) => None,
                };
            }
        }
        "like_song_done" => {
            out.yes = given.number == own.offline_epoch && !given.offline;
            own.inbox.song_done(&given.key, !given.offline && given.shown && !given.pending.iter().any(|p| p == &given.key));
        }
        "like_line_lost" => own.inbox.clear_pending(),
        other => return Err(format!("No call {other}.")),
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(own: u64, call: &str, fill: impl FnOnce(&mut OwnIn)) -> OwnOut {
        let mut given = OwnIn { own, call: call.into(), ..OwnIn::default() };
        fill(&mut given);
        ask(&given).unwrap()
    }

    fn front() -> SeenIn {
        SeenIn { on_screen: true, window_shown: true, offline: false }
    }

    #[test]
    fn an_answer_for_a_closed_account_is_not_taken_and_asks_nothing() {
        let own = open();
        let read = run(own, "bar_look", |g| { g.now = 1_000; g.song = Some("a".into()); g.shown = true }).read.unwrap();
        let ticket = run(own, "list_ask", |g| { g.now = 1_000; g.key = "liked".into(); g.moment = "opened".into(); g.seen = front() }).ticket.unwrap();
        assert!(close(own));
        assert!(run(own, "bar_answered", |g| { g.now = 1_500; g.number = read.number; g.liked = Some(true) }).take.is_none());
        assert!(!run(own, "list_answered", |g| { g.key = "liked".into(); g.ticket = ticket }).yes);
        assert!(run(own, "bar_look", |g| { g.now = 40_000; g.song = Some("a".into()); g.shown = true }).read.is_none());
    }

    #[test]
    fn the_bar_reading_of_a_song_gone_from_the_bar_is_not_taken() {
        let own = open();
        let read = run(own, "bar_look", |g| { g.now = 1_000; g.song = Some("a".into()); g.shown = true }).read.unwrap();
        // Next before the answer, under 2 s after the reading: the new song's own.
        run(own, "bar_look", |g| { g.now = 1_200; g.song = Some("b".into()); g.shown = true });
        assert!(run(own, "bar_answered", |g| { g.now = 1_300; g.number = read.number; g.liked = Some(true) }).take.is_none());
        close(own);
    }

    #[test]
    fn nothing_is_read_in_the_background_or_offline_and_a_reading_out_then_is_not_taken() {
        let own = open();
        assert!(run(own, "bar_look", |g| { g.now = 1_000; g.song = Some("a".into()); g.shown = false }).read.is_none());
        assert_eq!(run(own, "bar_next", |g| { g.now = 1_000; g.shown = false }).at, None);
        let read = run(own, "bar_look", |g| { g.now = 2_000; g.song = Some("a".into()); g.shown = true }).read.unwrap();
        run(own, "bar_look", |g| { g.now = 2_100; g.song = Some("a".into()); g.shown = true; g.offline = true });
        assert!(run(own, "bar_answered", |g| { g.now = 2_200; g.number = read.number; g.liked = Some(true) }).take.is_none());
        // Lists: Offline mode switched on with a look out.
        let ticket = run(own, "list_ask", |g| { g.now = 3_000; g.key = "liked".into(); g.moment = "opened".into(); g.seen = front() }).ticket.unwrap();
        run(own, "offline", |g| g.offline = true);
        assert!(!run(own, "list_answered", |g| { g.key = "liked".into(); g.ticket = ticket }).yes);
        let mut seen = front();
        seen.window_shown = false;
        assert!(run(own, "list_ask", |g| { g.now = 90_000; g.key = "liked".into(); g.moment = "tick".into(); g.seen = seen }).ticket.is_none());
        close(own);
    }

    #[test]
    fn an_open_list_is_looked_at_every_30_s_while_on_screen() {
        let own = open();
        let ticket = run(own, "list_ask", |g| { g.now = 1_000; g.key = "liked".into(); g.moment = "opened".into(); g.seen = front() }).ticket.unwrap();
        assert!(run(own, "list_answered", |g| { g.key = "liked".into(); g.ticket = ticket }).yes);
        let at = run(own, "list_next", |g| { g.now = 2_000; g.key = "liked".into(); g.seen = front() }).at.unwrap();
        assert_eq!(at, 1_000 + own_lists::LOOK_EVERY_MS);
        assert!(run(own, "list_ask", |g| { g.now = 20_000; g.key = "liked".into(); g.moment = "tick".into(); g.seen = front() }).ticket.is_none());
        assert!(run(own, "list_ask", |g| { g.now = at; g.key = "liked".into(); g.moment = "tick".into(); g.seen = front() }).ticket.is_some());
        close(own);
    }

    #[test]
    fn the_place_and_a_selection_follow_their_songs() {
        let old: Vec<String> = ["a", "b", "c", "d"].map(String::from).to_vec();
        let new: Vec<String> = ["x", "a", "b", "d"].map(String::from).to_vec();
        let at = run(0, "kept_place", |g| { g.old = old.clone(); g.new = new.clone(); g.first = 1 }).at;
        assert_eq!(at, Some(2));
        let places = run(0, "carry", |g| { g.old = old.clone(); g.new = new.clone(); g.places = vec![1, 2, 3] }).places;
        assert_eq!(places, vec![2, 3]);
    }

    #[test]
    fn p84_like_hint_bulk_trailing_refresh_cap_pending_and_clears_on_offline_signout_and_behind() {
        let own = open();
        // Ordering (e): `all` 3 times inside 5 s -> 1 read immediately, then 1 trailing read after 5 s gate, none after.
        run(own, "like_hint", |g| { g.all = true; g.shown = true });
        let d1 = run(own, "like_drain", |g| { g.now = 1_000; g.shown = true; g.list_wanted = true; g.seen = front() });
        let t1 = d1.ticket.expect("first bulk Liked read starts");
        assert!(d1.at.is_none());
        for at in [1_500, 2_000, 2_500] {
            run(own, "like_hint", |g| { g.all = true; g.shown = true });
            let d = run(own, "like_drain", |g| { g.now = at; g.shown = true; g.list_wanted = true; g.seen = front() });
            assert!(d.ticket.is_none(), "no second read while first out/inside gate");
            assert_eq!(d.at, Some(1_000 + BULK_HINT_PACE_MS));
        }
        assert!(run(own, "list_answered", |g| { g.key = "liked".into(); g.ticket = t1 }).yes);
        let before_gate = run(own, "like_drain", |g| { g.now = 5_999; g.shown = true; g.list_wanted = true; g.seen = front() });
        assert!(before_gate.ticket.is_none());
        assert_eq!(before_gate.at, Some(6_000));
        let trailing = run(own, "like_drain", |g| { g.now = 6_000; g.shown = true; g.list_wanted = true; g.seen = front() });
        let t2 = trailing.ticket.expect("exactly one trailing bulk read after 5 s gate");
        assert!(run(own, "list_answered", |g| { g.key = "liked".into(); g.ticket = t2 }).yes);
        let after = run(own, "like_drain", |g| { g.now = 12_000; g.shown = true; g.list_wanted = true; g.seen = front() });
        assert!(after.ticket.is_none() && after.at.is_none(), "no further read after trailing refresh");

        // Ordering (b): hint arrives, app goes behind before read starts -> nothing started, no wake timer.
        run(own, "like_hint", |g| { g.ids = vec!["s1".into()]; g.shown = true });
        let hidden = run(own, "like_drain", |g| { g.now = 13_000; g.shown = false; g.list_wanted = true; g.seen = front() });
        assert!(hidden.songs.is_empty() && hidden.ticket.is_none() && hidden.read.is_none() && hidden.at.is_none());
        let back = run(own, "like_drain", |g| { g.now = 14_000; g.shown = true; g.list_wanted = true; g.seen = front() });
        assert!(back.songs.is_empty(), "cleared when app went behind, not replayed on return");

        // Ordering (d) + P5 cap of 2: pending song ignored; 3 songs start at most 2 at once.
        run(own, "like_hint", |g| { g.ids = vec!["p1".into(), "s1".into(), "s2".into(), "s3".into()]; g.shown = true; g.pending = vec!["p1".into()] });
        let batch1 = run(own, "like_drain", |g| { g.now = 15_000; g.shown = true; g.list_wanted = true; g.seen = front(); g.pending = vec!["p1".into()] });
        assert_eq!(batch1.songs, vec!["s1", "s2"]);
        run(own, "like_song_done", |g| { g.key = "s1".into(); g.shown = true });
        let batch2 = run(own, "like_drain", |g| { g.now = 15_100; g.shown = true; g.list_wanted = true; g.seen = front() });
        assert_eq!(batch2.songs, vec!["s3"]);
        run(own, "like_song_done", |g| { g.key = "s2".into(); g.shown = true });
        run(own, "like_song_done", |g| { g.key = "s3".into(); g.shown = true });

        // Ordering (f): Offline clears owed mark and rejects in-flight read; line_lost clears owed mark; close rejects in-flight read.
        run(own, "like_hint", |g| { g.all = true; g.shown = true });
        let t3 = run(own, "like_drain", |g| { g.now = 20_000; g.shown = true; g.list_wanted = true; g.seen = front() }).ticket.unwrap();
        run(own, "like_hint", |g| { g.all = true; g.shown = true });
        run(own, "offline", |g| g.offline = true);
        assert!(!run(own, "list_answered", |g| { g.key = "liked".into(); g.ticket = t3 }).yes, "in-flight read rejected after Offline");
        let after_off = run(own, "like_drain", |g| { g.now = 26_000; g.shown = true; g.list_wanted = true; g.seen = front() });
        assert!(after_off.ticket.is_none() && after_off.at.is_none(), "owed mark cleared by Offline");

        run(own, "like_hint", |g| { g.all = true; g.shown = true });
        let t4 = run(own, "like_drain", |g| { g.now = 30_000; g.shown = true; g.list_wanted = true; g.seen = front() }).ticket.unwrap();
        run(own, "like_hint", |g| { g.all = true; g.shown = true });
        run(own, "like_line_lost", |_| {});
        assert!(run(own, "list_answered", |g| { g.key = "liked".into(); g.ticket = t4 }).yes);
        let after_loss = run(own, "like_drain", |g| { g.now = 36_000; g.shown = true; g.list_wanted = true; g.seen = front() });
        assert!(after_loss.ticket.is_none() && after_loss.at.is_none(), "owed mark cleared by line loss");

        let t5 = run(own, "list_ask", |g| { g.now = 40_000; g.key = "liked".into(); g.moment = "opened".into(); g.seen = front() }).ticket.unwrap();
        close(own);
        assert!(!run(own, "list_answered", |g| { g.key = "liked".into(); g.ticket = t5 }).yes, "closed account takes nothing");
    }

    #[test]
    fn p84b_offline_keeps_slots_fences_stale_answers_and_backoff_preserves_trailing_refresh() {
        let own = open();
        // Rejected hint (behind or offline) returns yes=false (no wake).
        assert!(!run(own, "like_hint", |g| { g.ids = vec!["s0".into()]; g.shown = false }).yes);
        assert!(!run(own, "like_hint", |g| { g.ids = vec!["s0".into()]; g.shown = true; g.offline = true }).yes);
        assert!(run(own, "like_hint", |g| { g.ids = vec!["s1".into(), "s2".into()]; g.shown = true }).yes);

        // Two songs launched at epoch 0; Offline ON then OFF before either finishes.
        let d0 = run(own, "like_drain", |g| { g.now = 1_000; g.shown = true; g.list_wanted = true; g.seen = front() });
        assert_eq!(d0.songs, vec!["s1", "s2"]);
        let epoch0 = d0.number;
        run(own, "offline", |g| g.offline = true);
        // Post-Offline hints for s3 (new) and s1 (still in-flight from epoch0): capacity still full at 2!
        assert!(run(own, "like_hint", |g| { g.ids = vec!["s3".into()]; g.shown = true }).yes);
        run(own, "like_hint", |g| { g.ids = vec!["s1".into()]; g.shown = true });
        let blocked = run(own, "like_drain", |g| { g.now = 2_000; g.shown = true; g.list_wanted = true; g.seen = front() });
        assert!(blocked.songs.is_empty(), "pre-Offline requests still hold the 2 slots");

        // Pre-Offline s1 finishes: fenced (yes=false), frees slot AND re-queues post-Offline s1!
        assert!(!run(own, "like_song_done", |g| { g.key = "s1".into(); g.number = epoch0; g.shown = true }).yes);
        let d1 = run(own, "like_drain", |g| { g.now = 2_100; g.shown = true; g.list_wanted = true; g.seen = front() });
        assert_eq!(d1.songs, vec!["s1"]);
        assert!(d1.number > epoch0);
        // Pre-Offline s2 finishes: fenced (yes=false), frees second slot -> s3 launches.
        assert!(!run(own, "like_song_done", |g| { g.key = "s2".into(); g.number = epoch0; g.shown = true }).yes);
        let d2 = run(own, "like_drain", |g| { g.now = 2_200; g.shown = true; g.list_wanted = true; g.seen = front() });
        assert_eq!(d2.songs, vec!["s3"]);
        assert!(run(own, "like_song_done", |g| { g.key = "s1".into(); g.number = d1.number; g.shown = true }).yes);
        assert!(run(own, "like_song_done", |g| { g.key = "s3".into(); g.number = d2.number; g.shown = true }).yes);

        // Bulk list read fails -> 30s backoff must NOT drop a trailing bulk refresh (even off-page).
        let off_page = SeenIn { on_screen: false, window_shown: true, offline: false };
        assert!(run(own, "like_hint", |g| { g.all = true; g.shown = true }).yes);
        let t_fail = run(own, "like_drain", |g| { g.now = 10_000; g.shown = true; g.list_wanted = true; g.seen = SeenIn { on_screen: false, window_shown: true, offline: false } }).ticket.unwrap();
        assert!(run(own, "like_hint", |g| { g.all = true; g.shown = true }).yes); // owes trailing read
        assert!(run(own, "list_failed", |g| { g.key = "liked".into(); g.ticket = t_fail; g.now = 10_500 }).yes);
        let during_backoff = run(own, "like_drain", |g| { g.now = 16_000; g.shown = true; g.list_wanted = true; g.seen = SeenIn { ..off_page } });
        assert!(during_backoff.ticket.is_none(), "backoff still active at 16s");
        assert_eq!(during_backoff.at, Some(40_500), "wakes at exact 30s backoff deadline");
        let after_backoff = run(own, "like_drain", |g| { g.now = 40_500; g.shown = true; g.list_wanted = true; g.seen = off_page });
        let t_ok = after_backoff.ticket.expect("trailing bulk read runs after backoff expires");
        assert!(run(own, "list_answered", |g| { g.key = "liked".into(); g.ticket = t_ok }).yes);
        close(own);
    }
}
