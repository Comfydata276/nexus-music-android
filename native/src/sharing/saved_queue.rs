//! Translate player observations to the shared queue types. The player only
//! hands an immutable choice or snapshot to the worker that calls these turns.
use nexus_core::model::Song;
use nexus_core::nexus::account::DeviceId;
use nexus_core::nexus::line::PlaceId;
use nexus_core::ways::Owed;

use super::*;

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub(super) enum Work {
    Cadence,
    Chose { at: i64, revision: u64 },
    Capture {
        pending: Value,
        this_run: bool,
        local: LocalQueue,
        captured_at: i64,
        sounding: bool,
        place: Option<String>,
    },
    Look {
        scope: FeatureScope,
        status: u16,
        body: String,
        local: Option<LocalQueue>,
        device: u64,
        stamp: i64,
        taken: Option<String>,
        sounding: bool,
        dismissed: u64,
        now: i64,
        clock: Option<ClockReport>,
    },
    Pickup { queue: Value, songs: Vec<Option<crate::QueueSong>> },
}

#[derive(Deserialize)]
pub(super) struct LocalQueue {
    songs: Vec<crate::QueueSong>,
    cursor: usize,
    position: f64,
    queued: usize,
    context: String,
}

impl LocalQueue {
    fn window(self) -> Result<Option<queue::Queue>, BadMessage> {
        let songs: Vec<_> = self.songs.iter().map(crate::QueueSong::song).collect();
        let refs: Vec<_> = songs.iter().collect();
        queue::saved_window(&refs, self.cursor, self.position, self.queued, &self.context)
    }
}

fn chose(at: i64, revision: u64) -> queue::QueueClaim {
    let mut claim = queue::QueueClaim::default();
    claim.chose(Owed { count: true, claim: true }, at, revision);
    claim
}

fn checked_claim(raw: Value, this_run: bool) -> Result<queue::QueueClaim, BadMessage> {
    let bytes = serde_json::to_vec(&raw).map_err(|_| BadMessage::Form)?;
    let pending = account::read::<queue::PendingClaim>(&bytes)?;
    if !this_run {
        return Ok(queue::QueueClaim::resume(pending));
    }
    #[derive(Deserialize)]
    struct Fields {
        claimed_at: i64,
        observed_revision: u64,
    }
    let saved: Fields = serde_json::from_value(raw).map_err(|_| BadMessage::Form)?;
    Ok(chose(saved.claimed_at, saved.observed_revision))
}

pub(super) fn step(work: Work) -> Result<Value, BadMessage> {
    match work {
        Work::Cadence => Ok(json!({
            "settle_seconds": queue::SAVE_SETTLE_SECONDS,
            "sound_seconds": queue::SOUND_SAVE_EVERY
        })),
        Work::Chose { at, revision } => Ok(json!(chose(at, revision).pending())),
        Work::Capture { pending, this_run, local, captured_at, sounding, place } => {
            let claim = checked_claim(pending, this_run)?;
            let Some(window) = local.window()? else { return Ok(Value::Null) };
            let place = if sounding {
                place.as_deref().map(|text| PlaceId::from_hex(text).ok_or(BadMessage::Form)).transpose()?
            } else {
                None
            };
            Ok(json!(claim.capture(window, captured_at, sounding, place)?))
        }
        Work::Look { scope, status, body, local, device, stamp, taken, sounding, dismissed, now, clock } => {
            let read = checked(&scope, account::read_reply::<queue::ReadAnswer>(status, body.as_bytes())?)?;
            let device = DeviceId::new(device).ok_or(BadMessage::Form)?;
            let (ownership, window) = match local {
                Some(local) => (queue::Ownership::from_released(stamp, taken.as_deref()), local.window()?),
                None => (queue::Ownership::Empty, None),
            };
            let here = queue::SharingHere {
                device, ownership, sounding, queue: window.as_ref(), dismissed_through: dismissed,
            };
            let clock = clock.map(ClockReport::reading).transpose()?;
            let view = &read.current;
            let offer = match queue::sharing_look(view, &here, clock, now) {
                queue::SharingLook::Nothing => Value::Null,
                queue::SharingLook::TakeUp(offer) | queue::SharingLook::Continue(offer) => json!({
                    "revision": offer.revision, "queue": offer.authority.queue, "device": offer.authority.device
                }),
            };
            Ok(json!({ "revision": view.revision, "offer": offer }))
        }
        Work::Pickup { queue, songs } => {
            let bytes = serde_json::to_vec(&queue).map_err(|_| BadMessage::Form)?;
            let queue = account::read::<queue::Queue>(&bytes)?;
            let songs: Vec<Option<Song>> = songs.iter().map(|slot| slot.as_ref().map(crate::QueueSong::song)).collect();
            let refs: Vec<_> = songs.iter().map(Option::as_ref).collect();
            Ok(json!(queue::pickup(&queue, &refs).map(|place| json!({
                "ids": place.songs.iter().map(|song| &song.id).collect::<Vec<_>>(),
                "index": place.index,
                "position": place.position,
                "queued": place.queued,
                "context": place.context
            }))))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn turn(input: Value) -> Value {
        let input = json!({ "step": "saved_queue", "work": input });
        run(serde_json::from_str(&input.to_string()).unwrap()).unwrap()
    }

    #[test]
    fn pending_claim_restores_its_original_press_and_only_reports_silence() {
        let revision = u64::MAX - 1;
        let pending = turn(json!({ "kind": "chose", "at": 1000, "revision": revision }));
        let local = json!({
            "songs": [{ "id": "repeat" }, { "id": "repeat" }, { "id": "after" }],
            "cursor": 1,
            "position": 4.5,
            "queued": 1,
            "context": "Lanterns",
        });
        let resumed = turn(json!({
            "kind": "capture", "pending": pending, "this_run": false, "local": local,
            "captured_at": 1200, "sounding": true, "place": "11111111111111111111111111111111",
        }));
        assert_eq!(resumed["claimed_at"], 1000);
        assert_eq!(resumed["observed_revision"], revision);
        assert_eq!(resumed["sounding"], false);
        assert!(resumed["place"].is_null());
        assert_eq!(resumed["queue"]["index"], 1);
        assert_eq!(resumed["queue"]["position_ms"], 4500);
    }

    #[test]
    fn a_capture_that_is_not_sounding_names_no_place() {
        let pending = turn(json!({ "kind": "chose", "at": 1000, "revision": 5 }));
        let local = json!({
            "songs": [{ "id": "a" }, { "id": "b" }],
            "cursor": 0,
            "position": 18.5,
            "queued": 0,
            "context": "Harbour",
        });
        let paused = turn(json!({
            "kind": "capture",
            "pending": pending,
            "this_run": true,
            "local": local,
            "captured_at": 1003,
            "sounding": false,
            "place": "11111111111111111111111111111111",
        }));
        assert_eq!(paused["sounding"], false);
        assert!(paused["place"].is_null());
        assert_eq!(paused["queue"]["position_ms"], 18500);
    }

    #[test]
    fn pickup_prefers_the_exact_playable_occurrence_then_a_later_slot() {
        let queue = json!({
            "ids": ["repeat", "repeat", "after"], "current": "repeat", "index": 1,
            "position_ms": 4500, "queued": 1, "context": "Lanterns"
        });
        let pickup = turn(json!({
            "kind": "pickup", "queue": queue,
            "songs": [{ "id": "repeat", "duration": 20 }, { "id": "repeat", "duration": 20 }, { "id": "after" }]
        }));
        assert_eq!(pickup["ids"], json!(["repeat", "repeat", "after"]));
        assert_eq!(pickup["index"], 1);
        assert_eq!(pickup["position"], 4.5);
        assert_eq!(pickup["queued"], 1);
        let fallback = turn(json!({
            "kind": "pickup", "queue": queue,
            "songs": [{ "id": "repeat", "duration": 20 }, null, { "id": "after" }]
        }));
        assert_eq!(fallback["ids"], json!(["repeat", "after"]));
        assert_eq!(fallback["index"], 1);
        assert_eq!(fallback["position"], 0.0);
        assert_eq!(fallback["queued"], 0);
    }
}
