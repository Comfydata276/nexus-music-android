//! The phone's own sound status for linked devices (C48): core's shared `SoundTracker`, fed
//! on the player's application looper with what Media3 says, one tracker per player.
//!
//! Nothing here decides what the sound is doing: the tracker in core does (`link::sound`).
//! The adapter (`playback/LinkSound.kt`) reports, in order, the presses, seeks, reloads and
//! failures since its last call, then one observation of the player; the answer is the
//! tracker's sample for the entry the adapter is about to describe. The link turn hands that
//! sample on as the player's `applied_sound` (see `link_phone.rs`), so the classification a
//! peer is told is the one made on the player's own thread, with the player's own reads.

use std::{collections::BTreeMap, sync::Mutex};

use jni::{JNIEnv, objects::{JByteArray, JClass}, sys::jbyteArray};
use nexus_core::link::{message::{SoundSample, SoundStatus}, sound::{SoundTick, SoundTracker}};
use serde::{Deserialize, Serialize};

/// No more trackers than this are kept: one per player service, and a service that went
/// without closing its own is the oldest.
const KEPT: usize = 8;

/// What happened to the player since the adapter last called, in the order it happened.
#[derive(Debug, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum SoundEvent {
    /// The player's intent changed: a Play or a Pause. `parked`: where the entry stood.
    Press { playing: bool, parked: Option<f64> },
    /// A seek within the current entry. `before`: where it stood.
    Seek { before: Option<f64> },
    /// The same entry's stream was opened again (recovery), under a new token.
    Reload { token: u64 },
    /// The player gave up on the entry (a terminal failure).
    Failed,
}

/// One observation of the player, as Media3 reports it.
#[derive(Debug, Deserialize)]
pub(crate) struct SoundRead {
    pub now_ms: u64,
    pub has_entry: bool,
    pub playing: bool,
    pub current: u64,
    #[serde(default)]
    pub next: u64,
    #[serde(default)]
    pub decoder_finished: bool,
    /// False when the player could not be read at all (the outer option).
    pub readable: bool,
    /// The entry whose audio is coming out, and where: absent when none is.
    #[serde(default)]
    pub sounding: Option<Sounding>,
    #[serde(default)]
    pub server_wait: bool,
}

#[derive(Debug, Clone, Copy, Deserialize)]
pub(crate) struct Sounding {
    pub token: u64,
    pub seconds: f64,
}

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
pub(crate) struct SoundIn {
    /// 0: a new tracker.
    pub tracker: u64,
    pub events: Vec<SoundEvent>,
    pub read: Option<SoundRead>,
    /// The player is gone: its tracker is let go.
    pub close: bool,
}

/// The sample as the link turn takes it back (`PlayerState.sound`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub(crate) struct SoundOut {
    pub status: SoundStatus,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub position_ms: Option<u32>,
}

impl SoundOut {
    pub(crate) fn sample(self) -> SoundSample {
        SoundSample { status: self.status, position_ms: self.position_ms }
    }
}

#[derive(Debug, Serialize)]
pub(crate) struct SoundAnswer {
    pub tracker: u64,
    pub sample: Option<SoundOut>,
}

#[derive(Default)]
struct Trackers {
    next: u64,
    kept: BTreeMap<u64, SoundTracker>,
}

static TRACKERS: Mutex<Trackers> = Mutex::new(Trackers { next: 0, kept: BTreeMap::new() });

impl SoundRead {
    fn tick(&self) -> SoundTick {
        SoundTick {
            now_ms: self.now_ms,
            has_entry: self.has_entry,
            playing: self.playing,
            current: self.current,
            next: self.next,
            decoder_finished: self.decoder_finished,
            output: self.readable.then(|| self.sounding.map(|sound| (sound.token, sound.seconds))),
            server_wait: self.server_wait,
        }
    }
}

fn apply(tracker: &mut SoundTracker, events: Vec<SoundEvent>, read: Option<&SoundRead>) -> Option<SoundOut> {
    for event in events {
        match event {
            SoundEvent::Press { playing, parked } => tracker.play_press(playing, parked.filter(|at| at.is_finite() && *at >= 0.0)),
            SoundEvent::Seek { before } => tracker.seek(before.filter(|at| at.is_finite() && *at >= 0.0)),
            SoundEvent::Reload { token } => tracker.reload(token),
            SoundEvent::Failed => tracker.failed(),
        }
    }
    let read = read?;
    tracker.observe(read.tick());
    tracker.sample(read.current).map(|sample| SoundOut { status: sample.status, position_ms: sample.position_ms })
}

pub(crate) fn sound(given: SoundIn) -> SoundAnswer {
    let mut trackers = TRACKERS.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    if given.close {
        trackers.kept.remove(&given.tracker);
        return SoundAnswer { tracker: 0, sample: None };
    }
    let id = if given.tracker != 0 && trackers.kept.contains_key(&given.tracker) {
        given.tracker
    } else {
        // A new player, or one whose tracker was let go: it starts afresh (nothing known yet
        // is the same as a player just made).
        trackers.next += 1;
        let id = trackers.next;
        while trackers.kept.len() >= KEPT {
            let oldest = *trackers.kept.keys().next().expect("kept is not empty");
            trackers.kept.remove(&oldest);
        }
        trackers.kept.insert(id, SoundTracker::default());
        id
    };
    let tracker = trackers.kept.get_mut(&id).expect("just kept");
    let sample = apply(tracker, given.events, given.read.as_ref());
    SoundAnswer { tracker: id, sample }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_linkSound<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    crate::call(env, input, |given: SoundIn| Ok(sound(given)))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn read(now_ms: u64, playing: bool, current: u64, sounding: Option<(u64, f64)>) -> SoundRead {
        SoundRead {
            now_ms, has_entry: true, playing, current, next: 0, decoder_finished: false, readable: true,
            sounding: sounding.map(|(token, seconds)| Sounding { token, seconds }), server_wait: false,
        }
    }

    fn turn(tracker: u64, events: Vec<SoundEvent>, read: SoundRead) -> (u64, Option<SoundStatus>) {
        let answer = sound(SoundIn { tracker, events, read: Some(read), close: false });
        (answer.tracker, answer.sample.map(|sample| sample.status))
    }

    fn status(tracker: u64, events: Vec<SoundEvent>, read: SoundRead) -> Option<SoundStatus> {
        turn(tracker, events, read).1
    }

    #[test]
    fn a_play_accepted_while_media3_prepares_is_starting_for_as_long_as_it_takes() {
        let (id, first) = turn(0, vec![SoundEvent::Press { playing: true, parked: Some(0.0) }], read(0, true, 7, None));
        assert_eq!(first, Some(SoundStatus::Starting));
        // Five seconds of a held stream: never Stalled, never Buffering.
        for now in (250..=5_000).step_by(250) {
            assert_eq!(status(id, vec![], read(now, true, 7, None)), Some(SoundStatus::Starting), "{now} ms");
        }
        assert_eq!(status(id, vec![], read(5_250, true, 7, Some((7, 0.12)))), Some(SoundStatus::Playing));
    }

    #[test]
    fn waiting_for_the_server_before_any_sound_is_still_starting_and_after_sound_is_stalled() {
        let (id, _) = turn(0, vec![], read(0, true, 3, None));
        let mut waiting = read(10_000, true, 3, None);
        waiting.server_wait = true;
        assert_eq!(status(id, vec![], waiting), Some(SoundStatus::Starting));
        assert_eq!(status(id, vec![], read(10_250, true, 3, Some((3, 0.2)))), Some(SoundStatus::Playing));
        let mut waiting = read(10_500, true, 3, None);
        waiting.server_wait = true;
        assert_eq!(status(id, vec![], waiting), Some(SoundStatus::Stalled));
    }

    #[test]
    fn a_resume_is_starting_until_the_position_moves_past_where_it_was_parked() {
        let (id, _) = turn(0, vec![], read(0, true, 1, Some((1, 12.0))));
        assert_eq!(status(id, vec![SoundEvent::Press { playing: false, parked: Some(13.0) }], read(100, false, 1, Some((1, 13.0)))),
            Some(SoundStatus::Paused));
        assert_eq!(status(id, vec![SoundEvent::Press { playing: true, parked: Some(13.0) }], read(5_000, true, 1, Some((1, 13.0)))),
            Some(SoundStatus::Starting));
        assert_eq!(status(id, vec![], read(5_250, true, 1, Some((1, 13.2)))), Some(SoundStatus::Playing));
    }

    #[test]
    fn a_reload_under_a_new_token_describes_that_token_and_a_failure_latches_until_a_press() {
        let (id, _) = turn(0, vec![], read(0, true, 1, Some((1, 4.0))));
        assert_eq!(status(id, vec![SoundEvent::Reload { token: 2 }], read(10, true, 2, None)), Some(SoundStatus::Buffering));
        assert_eq!(status(id, vec![SoundEvent::Failed], read(20, false, 2, None)), Some(SoundStatus::Stalled));
        assert_eq!(status(id, vec![], read(9_000, false, 2, None)), Some(SoundStatus::Stalled));
        assert_eq!(status(id, vec![SoundEvent::Press { playing: false, parked: None }], read(9_010, false, 2, None)),
            Some(SoundStatus::Paused));
    }

    #[test]
    fn an_unreadable_player_keeps_its_status_until_the_stall_deadline() {
        let (id, _) = turn(0, vec![], read(0, true, 1, Some((1, 1.0))));
        let mut missed = read(400, true, 1, None);
        missed.readable = false;
        assert_eq!(status(id, vec![], missed), Some(SoundStatus::Playing));
        let mut missed = read(1_500, true, 1, None);
        missed.readable = false;
        assert_eq!(status(id, vec![], missed), Some(SoundStatus::Stalled));
    }

    #[test]
    fn no_entry_has_no_sample_and_a_closed_tracker_starts_afresh() {
        let (id, _) = turn(0, vec![], read(0, true, 1, Some((1, 1.0))));
        let mut idle = read(10, false, 0, None);
        idle.has_entry = false;
        assert_eq!(status(id, vec![], idle), None);
        sound(SoundIn { tracker: id, close: true, ..Default::default() });
        let (again, first) = turn(id, vec![], read(20, true, 1, None));
        assert_ne!(again, id);
        assert_eq!(first, Some(SoundStatus::Starting));
    }

    #[test]
    fn the_events_read_from_the_adapters_json() {
        let given: SoundIn = serde_json::from_str(r#"{"tracker":0,"events":[{"press":{"playing":true,"parked":2.5}},{"seek":{"before":null}},{"reload":{"token":9}},"failed"],"read":{"now_ms":1,"has_entry":true,"playing":true,"current":9,"readable":true,"sounding":{"token":9,"seconds":0.5}}}"#).unwrap();
        assert_eq!(given.events.len(), 4);
        let answer = sound(given);
        assert_eq!(answer.sample.map(|sample| sample.status), Some(SoundStatus::Stalled));
        let out = serde_json::to_value(SoundOut { status: SoundStatus::Starting, position_ms: None }).unwrap();
        assert_eq!(out, serde_json::json!({"status": "starting"}));
    }
}
