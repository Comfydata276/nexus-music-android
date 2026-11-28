//! Android's typed boundary for the shared record, queue and Recent routes.
//! The app-session driver supplies the verified scope and performs the transport.
use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use nexus_core::nexus::account::{self, BadMessage, Reply};
use nexus_core::nexus::line::{Kind, SharingPost};
use nexus_core::nexus::{queue, record};

use crate::call_private;
use crate::client::FeatureScope;

mod record_state;
mod saved_queue;

#[derive(Deserialize)]
#[serde(tag = "step", rename_all = "snake_case")]
enum Input {
    RecordState { turn: Value },
    RecordResident { action: Value },
    SavedQueue { work: saved_queue::Work },
    RecordRead { scope: FeatureScope, cursor: record::Cursor },
    QueueRead { scope: FeatureScope, clock: Option<ClockReport> },
    RecentRead { scope: FeatureScope, cursor: Option<u64> },
    Answer { scope: FeatureScope, route: Route, status: u16, body: String },
    Clock { started_ms: i64, finished_ms: i64, nexus_time: String },
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum Route {
    RecordRead,
    RecordWrite,
    QueueRead,
    QueueSave,
    RecentRead,
}

#[derive(Deserialize)]
struct ClockReport {
    min_offset: i64,
    max_offset: i64,
    age_seconds: u64,
}

impl ClockReport {
    fn reading(self) -> Result<queue::ClockReading, BadMessage> {
        let sample = queue::ClockSample::new(self.min_offset, self.max_offset).ok_or(BadMessage::Form)?;
        Ok(queue::ClockReading { sample, age_seconds: self.age_seconds })
    }

    fn checked(self) -> Result<queue::ClockReport, BadMessage> {
        Ok(self.reading()?.into())
    }
}

fn clock(started_ms: i64, finished_ms: i64, header: &str) -> Option<queue::ClockReport> {
    if started_ms < 0 || started_ms > finished_ms || header.is_empty() || !header.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let server_ms = i64::try_from(header.parse::<u64>().ok()?).ok()?;
    let min_offset = server_ms.checked_sub(finished_ms)?.div_euclid(1000);
    let max_ms = server_ms.checked_sub(started_ms)?;
    let max_offset = max_ms.div_euclid(1000) + i64::from(max_ms.rem_euclid(1000) != 0);
    let sample = queue::ClockSample::new(min_offset, max_offset)?;
    Some(queue::ClockReading { sample, age_seconds: 0 }.into())
}

fn post(route: SharingPost, body: &[u8]) -> Result<Value, BadMessage> {
    let body = std::str::from_utf8(body).map_err(|_| BadMessage::Form)?;
    Ok(json!({ "path": route.path(), "body": body }))
}

fn checked<T>(scope: &FeatureScope, reply: Reply<T>) -> Result<T, BadMessage> {
    match reply {
        Reply::Done { result, receipt } if scope.owns(&receipt.stamp) => Ok(result),
        _ => Err(BadMessage::Form),
    }
}

fn answer<T: Serialize>(scope: &FeatureScope, reply: Reply<T>) -> Result<Value, BadMessage> {
    serde_json::to_value(checked(scope, reply)?).map_err(|_| BadMessage::Form)
}

fn run(input: Input) -> Result<Value, BadMessage> {
    match input {
        Input::RecordState { turn } => {
            let turn = serde_json::from_value(turn).map_err(|_| BadMessage::Form)?;
            record_state::step(turn)
        }
        Input::RecordResident { action } =>
            record_state::resident(serde_json::from_value(action).map_err(|_| BadMessage::Form)?),
        Input::SavedQueue { work } => saved_queue::step(work),
        Input::RecordRead { scope, cursor } => {
            let body = account::encode(&record::ReadRequest { head: scope.head(), cursor })?;
            post(SharingPost::Read(Kind::Record), body.bytes())
        }
        Input::QueueRead { scope, clock } => {
            let clock = clock.map(ClockReport::checked).transpose()?;
            let body = account::encode(&queue::ReadRequest { head: scope.head(), clock })?;
            post(SharingPost::Read(Kind::Queue), body.bytes())
        }
        Input::RecentRead { scope, cursor } => {
            let body = account::encode(&record::RecentRequest { head: scope.head(), cursor })?;
            post(SharingPost::Read(Kind::Recent), body.bytes())
        }
        Input::Answer { scope, route, status, body } => {
            let body = body.as_bytes();
            match route {
                Route::RecordRead => {
                    let page = checked(&scope, account::read_reply::<record::Page>(status, body)?)?;
                    let next = page.more.then(|| {
                        let after = page.rows.last().map_or(page.window.after, |row| row.revision.get());
                        record::Cursor::Continue(record::Window { after, ..page.window })
                    });
                    Ok(json!({ "page": page, "next_cursor": next }))
                }
                Route::RecordWrite => answer(&scope, account::read_reply::<record::WriteAnswer>(status, body)?),
                Route::QueueRead => answer(&scope, account::read_reply::<queue::ReadAnswer>(status, body)?),
                Route::QueueSave => answer(&scope, account::read_reply::<queue::SaveAnswer>(status, body)?),
                Route::RecentRead => answer(&scope, account::read_reply::<record::RecentPage>(status, body)?),
            }
        }
        Input::Clock { started_ms, finished_ms, nexus_time } =>
            serde_json::to_value(clock(started_ms, finished_ms, &nexus_time)).map_err(|_| BadMessage::Form),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusSharing<'l>(
    env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>,
) -> jbyteArray {
    call_private(env, input, |input: Input| {
        run(input).map_err(|_| "The shared library could not read this sharing request.".into())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sample_uses_milliseconds_and_keeps_the_entire_exchange_interval() {
        let sample = clock(1_800_000_000_300, 1_800_000_001_100, "1800000000500").unwrap();
        assert_eq!((sample.min_offset, sample.max_offset, sample.age_seconds), (-1, 1, 0));
        let sample = clock(1_800_000_000_300, 1_800_000_000_500, "1799999999980").unwrap();
        assert_eq!((sample.min_offset, sample.max_offset), (-1, 0));
    }

    #[test]
    fn malformed_or_unusable_clock_samples_are_absent() {
        for header in ["", "+1800000000500", "1800000000500 ", "Sun, 29 Nov 2026 00:00:00 GMT", "18446744073709551616"] {
            assert!(clock(1_800_000_000_000, 1_800_000_001_000, header).is_none());
        }
        assert!(clock(1_800_000_000_000, 1_800_000_031_000, "1800000001000").is_none());
        assert!(clock(1_800_000_001_000, 1_800_000_000_000, "1800000000500").is_none());
        assert!(clock(1_800_000_000_000, 1_800_000_001_000, "1800000310000").is_none());
    }

    #[test]
    fn large_restore_and_recent_watermark_keep_the_exact_wire_numbers() {
        let input = serde_json::from_value(json!({
            "step": "recent_read",
            "scope": {
                "backend": "11111111111111111111111111111111",
                "account": 1,
                "restore": u64::MAX,
                "life": 2
            },
            "cursor": u64::MAX - 1
        })).unwrap();
        let result = run(input).unwrap();
        assert_eq!(result["path"], "/nexus/api/recent-starts");
        let body: Value = serde_json::from_str(result["body"].as_str().unwrap()).unwrap();
        assert_eq!(body["head"]["restore"], json!(u64::MAX));
        assert_eq!(body["cursor"], json!(u64::MAX - 1));
    }
}
