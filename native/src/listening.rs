//! Android projection of checked listening replies and the shared one-action deletion.
use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use serde::Deserialize;
use serde_json::{Value, json};

use nexus_core::nexus::account::{self, NotAllowed, Password, Refusal, Reply, RequestId, Stamp};
use nexus_core::nexus::client::words as account_words;
use nexus_core::nexus::events::{self, HistoryDeleteError, HistoryDeletion, StatsPage, StatsRequest};
use nexus_core::nexus::events::stats;
use chrono::DateTime;
use crate::client::FeatureScope;

use crate::call_private;

#[derive(Deserialize)]
struct Answer {
    status: u16,
    body: String,
}

impl Answer {
    fn stats(&self, scope: &FeatureScope) -> Result<(Stamp, StatsPage), HistoryDeleteError> {
        match events::read_stats_reply(self.status, self.body.as_bytes())? {
            Reply::Done { result, receipt } if scope.owns(&receipt.stamp) => Ok((receipt.stamp, result)),
            Reply::Refused(reason) => Err(HistoryDeleteError::Refused(reason)),
            _ => Err(HistoryDeleteError::Invalid),
        }
    }
}

#[derive(Deserialize)]
struct Delete {
    stats: Answer,
    action: u64,
}

impl Delete {
    fn plan(&self, scope: &FeatureScope) -> Result<HistoryDeletion, HistoryDeleteError> {
        let (stamp, page) = self.stats.stats(scope)?;
        let id = RequestId::new(self.action).ok_or(HistoryDeleteError::Invalid)?;
        HistoryDeletion::new(scope.head(), &stamp, &page, id)
    }
}

#[derive(Deserialize)]
struct Input {
    scope: FeatureScope,
    #[serde(flatten)]
    step: Step,
}

#[derive(Deserialize)]
#[serde(tag = "step", rename_all = "snake_case")]
enum Step {
    Stats,
    Overview { span: OverviewSpan },
    ReadOverview { answer: Answer },
    ReadRevision { answer: Answer },
    Grant { delete: Delete, password: String },
    Spend { delete: Delete, answer: Answer },
    Confirm { delete: Delete, answer: Answer },
    /// P80 (C61 K7, L2): what the phone says of a delete's end, and whether that account's
    /// history goes. `signed_in`: the session the delete was made under is still signed in
    /// (core's own session, Offline or not).
    Shown { outcome: Outcome, signed_in: bool },
}

/// How a delete ended, as core gave it (the phone decides none of it).
#[derive(Deserialize, Debug, Clone, PartialEq, Eq)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum Outcome {
    /// Done: the server's confirmation read, or core's reconciliation found the life moved.
    Done,
    /// Core's reads up to its limit still showed the history (`AppResult::NotYet`).
    NotYet,
    /// Written, and nothing core could read settled it (`AppResult::Unsure`).
    Unsure,
    /// Never written: the server could not be reached (`AppResult::Unreachable`).
    Unreachable,
    /// Not done, in these words (a refusal, a wrong password, the session gone).
    NotDone { words: String },
}

/// What the phone shows of a delete's end (as Windows' `listening::shown`).
#[derive(Debug, PartialEq, Eq)]
enum Shown {
    /// Done for the session still signed in: its history goes, the sheet closes, "deleted".
    Deleted,
    /// The account it was made for was signed out of since (or another is in): said as a toast
    /// for that account; `clear`: it was done, and that account's own history on disk goes.
    SignedOut { words: &'static str, clear: bool },
    /// Not done, or not known: said on the sheet (a toast if it was closed meanwhile).
    Words(String),
}

fn shown(outcome: Outcome, signed_in: bool) -> Shown {
    match (outcome, signed_in) {
        (Outcome::Done, true) => Shown::Deleted,
        (Outcome::Done, false) => Shown::SignedOut { words: stats::DELETED_SIGNED_OUT, clear: true },
        (Outcome::NotYet | Outcome::Unsure, false) => Shown::SignedOut { words: stats::DELETE_SIGNED_OUT_UNCONFIRMED, clear: false },
        (_, false) => Shown::SignedOut { words: stats::NOT_DELETED_SIGNED_OUT, clear: false },
        (Outcome::NotYet, true) => Shown::Words(stats::NOT_DELETED_YET.into()),
        (Outcome::Unsure, true) => Shown::Words(stats::DELETE_UNCONFIRMED.into()),
        (Outcome::Unreachable, true) => Shown::Words(stats::NOT_DELETED_UNREACHABLE.into()),
        (Outcome::NotDone { words }, true) => Shown::Words(words),
    }
}

fn shown_json(shown: Shown) -> Value {
    match shown {
        Shown::Deleted => json!({"shown": "deleted", "words": stats::DELETED, "clear": true}),
        Shown::SignedOut { words, clear } => json!({"shown": "signed_out", "words": words, "clear": clear}),
        Shown::Words(words) => json!({"shown": "words", "words": words, "clear": false}),
    }
}

#[derive(Deserialize)]
struct OverviewSpan {
    from_ms: u64,
    before_ms: u64,
}

#[derive(Deserialize)]
#[serde(tag = "step", rename_all = "snake_case")]
enum StatsDisplay {
    Words,
    Span { period: usize, local_ms: i64 },
    Filters { first_local_ms: Option<u64>, local_ms: i64 },
}

pub(crate) fn stats_step_json(input: Value) -> Result<Value, String> {
    use StatsDisplay::*;
    let Ok(given) = serde_json::from_value::<StatsDisplay>(input) else {
        return Ok(json!({
            "owner": 0,
            "source": 0,
            "generation": 0,
            "allowed": false,
            "effects": [],
            "projection": null,
        }));
    };
    Ok(match given {
        Words => json!({
            "title": stats::TITLE, "periods": stats::PERIODS, "all": stats::ALL,
            "empty": (0..=stats::ALL + 1).map(stats::empty).collect::<Vec<_>>(),
            "groups": [stats::TOP_SONGS_TITLE, stats::TOP_ARTISTS_TITLE, stats::TOP_ALBUMS_TITLE, stats::TOP_PLAYLISTS_TITLE],
            "top_genres": stats::TOP_GENRES_TITLE,
            "unnamed_playlist": stats::UNNAMED_PLAYLIST, "update_server": stats::UPDATE_SERVER,
            "checking": stats::CHECKING, "unreachable": stats::UNREACHABLE, "offline": stats::OFFLINE,
            "sign_in": stats::SIGN_IN, "unavailable": stats::UNAVAILABLE, "refresh": stats::REFRESH,
            "delete_history": stats::DELETE_HISTORY, "deleted": stats::DELETED,
            "about": stats::ABOUT, "recording_copies": stats::RECORDING_COPIES.replace("from Your stats", "in Settings under Account")
        }),
        Span { period, local_ms } => {
            let now = DateTime::from_timestamp_millis(local_ms).ok_or(stats::UNAVAILABLE)?;
            let span = stats::span(period, &now);
            json!({"span": span, "unbounded": span.from_ms == 0 && span.before_ms == events::TIME_MAX_MS + 1})
        }
        Filters { first_local_ms, local_ms } => {
            let now = DateTime::from_timestamp_millis(local_ms).ok_or(stats::UNAVAILABLE)?;
            json!(stats::filters(first_local_ms, &now).into_iter().map(|(first, second)| json!({"first": first, "second": second})).collect::<Vec<_>>())
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusStats<'l>(
    env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>,
) -> jbyteArray {
    call_private(env, input, stats_step_json)
}

fn words(error: HistoryDeleteError) -> String {
    match error {
        HistoryDeleteError::Refused(Refusal::NotAllowed(NotAllowed::WrongLogin)) => {
            "That password didn't match. Try again.".into()
        }
        HistoryDeleteError::Refused(Refusal::Busy { retry_after_seconds }) => {
            account_words::busy(retry_after_seconds.as_ref().map_or(0, |wait| wait.seconds()))
        }
        HistoryDeleteError::Refused(Refusal::TooManyTries(wait)) => account_words::too_many_tries(wait.seconds()),
        HistoryDeleteError::Refused(Refusal::NotSignedIn(_)) => {
            "Sign in again or turn off Offline mode to continue.".into()
        }
        HistoryDeleteError::MissingRevision => {
            "This Nexus server didn't provide the account revision needed to delete history.".into()
        }
        _ => "Your Nexus server couldn't complete this action. Try again.".into(),
    }
}

fn refusal(error: HistoryDeleteError) -> Value {
    let wait = match &error {
        HistoryDeleteError::Refused(Refusal::Busy { retry_after_seconds: Some(wait) } | Refusal::TooManyTries(wait)) => Some(wait.seconds()),
        _ => None,
    };
    json!({"error": words(error), "wait_s": wait})
}

fn post(path: &str, bytes: &[u8]) -> Result<Value, HistoryDeleteError> {
    let body = std::str::from_utf8(bytes).map_err(|_| HistoryDeleteError::Invalid)?;
    Ok(json!({"path": path, "body": body}))
}

fn step(Input { scope, step }: Input) -> Result<Value, HistoryDeleteError> {
    match step {
        Step::Stats => {
            let body = account::encode(&StatsRequest { head: scope.head(), after: None })?;
            post(events::STATS_PATH, body.bytes())
        }
        Step::Overview { span } => {
            let span = stats::Span { from_ms: span.from_ms, before_ms: span.before_ms };
            let body = account::encode(&stats::Request { head: scope.head(), span })?;
            post(stats::PATH, body.bytes())
        }
        Step::ReadRevision { answer } => {
            let (stamp, _) = answer.stats(&scope)?;
            Ok(json!({"change": stamp.change}))
        }
        Step::ReadOverview { answer } => {
            match stats::read_reply(answer.status, answer.body.as_bytes())? {
                Reply::Done { result, receipt } if scope.owns(&receipt.stamp) => {
                    let rank = |rows: &[stats::Rank]| rows.iter().map(|row| json!({
                        "key": row.key, "name": row.name, "detail": row.detail, "album": row.album,
                        "starts": stats::starts(row.starts),
                    })).collect::<Vec<_>>();
                    let mut overview = json!({
                        "change": receipt.stamp.change, "first_ms": result.first_ms, "starts": result.starts, "figures": result.figures().into_iter().map(|(first, second)| json!({"first": first, "second": second})).collect::<Vec<_>>(),
                        "partial": result.partial.then(stats::partial),
                        "songs": rank(&result.songs), "artists": rank(&result.artists),
                        "albums": rank(&result.albums), "playlists": rank(&result.playlists),
                    });
                    if !result.genres.is_empty() {
                        overview["genres"] = json!(rank(&result.genres));
                    }
                    Ok(overview)
                }
                Reply::Refused(Refusal::Busy { retry_after_seconds }) => Ok(json!({
                    "error": stats::UNAVAILABLE,
                    "wait_s": retry_after_seconds.map_or(0, |wait| wait.seconds()),
                })),
                _ => Ok(json!({"error": stats::UNAVAILABLE})),
            }
        }
        Step::Grant { delete, password } => {
            let Some(password) = Password::presented(&password) else {
                return Ok(json!({"error": "Enter your current Nexus password."}));
            };
            let body = delete.plan(&scope)?.grant(password)?;
            post(account::GRANT, body.bytes())
        }
        Step::Spend { delete, answer } => {
            let body = delete.plan(&scope)?.spend(answer.status, answer.body.as_bytes())?;
            post(account::DELETE_LISTENING_DATA, body.bytes())
        }
        Step::Confirm { delete, answer } => {
            if answer.status == 503 {
                return Ok(json!({"error": "Your listening history couldn't be deleted. Try again."}));
            }
            let life = delete.plan(&scope)?.confirmed_life(answer.status, answer.body.as_bytes())?;
            Ok(json!({"life": life}))
        }
        Step::Shown { outcome, signed_in } => Ok(shown_json(shown(outcome, signed_in))),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusListening<'l>(
    env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>,
) -> jbyteArray {
    call_private(env, input, |input: Input| {
        Ok(step(input).unwrap_or_else(refusal))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn deletion_grants_report_both_marked_and_legacy_password_waits() {
        let wait = account::Wait::new(2).unwrap();
        let marked = refusal(HistoryDeleteError::Refused(Refusal::TooManyTries(wait)));
        assert_eq!(marked["error"], account_words::too_many_tries(2));
        assert_eq!(marked["wait_s"], 2);

        let legacy = refusal(HistoryDeleteError::Refused(Refusal::Busy { retry_after_seconds: Some(wait) }));
        assert_eq!(legacy["error"], account_words::busy(2));
        assert_eq!(legacy["wait_s"], 2);
    }

    /// P80 N2 (C61 K7, L2): a delete's end is said for the account it was made for. Done with the
    /// session still in (Offline since or not): deleted, its history cleared. Signed out since:
    /// a toast for that account, never the next one's sheet; its history on disk goes only if
    /// it was done. Not known is never said as done or not done; one never written says nothing
    /// was deleted.
    #[test]
    fn a_delete_end_is_said_for_the_account_it_was_made_for() {
        assert_eq!(shown(Outcome::Done, true), Shown::Deleted);
        assert_eq!(shown(Outcome::Done, false), Shown::SignedOut { words: stats::DELETED_SIGNED_OUT, clear: true });
        for unknown in [Outcome::NotYet, Outcome::Unsure] {
            assert_eq!(shown(unknown, false), Shown::SignedOut { words: stats::DELETE_SIGNED_OUT_UNCONFIRMED, clear: false });
        }
        for not_done in [Outcome::Unreachable, Outcome::NotDone { words: "x".into() }] {
            assert_eq!(shown(not_done, false), Shown::SignedOut { words: stats::NOT_DELETED_SIGNED_OUT, clear: false });
        }
        assert_eq!(shown(Outcome::NotYet, true), Shown::Words(stats::NOT_DELETED_YET.into()));
        assert_eq!(shown(Outcome::Unsure, true), Shown::Words(stats::DELETE_UNCONFIRMED.into()));
        assert_eq!(shown(Outcome::Unreachable, true), Shown::Words(stats::NOT_DELETED_UNREACHABLE.into()));
        assert_eq!(shown(Outcome::NotDone { words: "That password didn't match. Try again.".into() }, true),
            Shown::Words("That password didn't match. Try again.".into()));
        assert!(!stats::DELETE_SIGNED_OUT_UNCONFIRMED.contains("Your listening history"), "never said as the next account's");
        assert!(stats::NOT_DELETED_UNREACHABLE.contains("nothing was deleted"));
        assert!(!stats::DELETE_UNCONFIRMED.contains("nothing was deleted") && stats::DELETE_UNCONFIRMED.contains("couldn't confirm whether"));
    }

    /// The same, through the JSON step Kotlin calls: only `deleted` and a done `signed_out` clear.
    #[test]
    fn the_shown_step_reads_cores_outcome_and_says_whether_to_clear() {
        let scope = json!({"backend": "07".repeat(16), "account": 21, "restore": 1, "life": 1});
        let ask = |outcome: Value, signed_in: bool| {
            let input: Input = serde_json::from_value(json!({"scope": scope, "step": "shown", "outcome": outcome, "signed_in": signed_in})).unwrap();
            step(input).unwrap()
        };
        let done = ask(json!({"kind": "done"}), true);
        assert_eq!((done["shown"].as_str(), done["words"].as_str(), done["clear"].as_bool()), (Some("deleted"), Some(stats::DELETED), Some(true)));
        let gone = ask(json!({"kind": "done"}), false);
        assert_eq!((gone["shown"].as_str(), gone["clear"].as_bool()), (Some("signed_out"), Some(true)));
        for kind in ["not_yet", "unsure", "unreachable"] {
            let said = ask(json!({"kind": kind}), true);
            assert_eq!((said["shown"].as_str(), said["clear"].as_bool()), (Some("words"), Some(false)), "{kind}");
        }
        let refused = ask(json!({"kind": "not_done", "words": "Busy."}), true);
        assert_eq!(refused["words"], "Busy.");
    }

    struct MachineGuard(u64);
    impl Drop for MachineGuard {
        fn drop(&mut self) {
            crate::client::test_remove_machine(self.0);
        }
    }

    fn signed_in_machine(account_id: u64, lookback_cap: bool) -> (MachineGuard, nexus_core::nexus::proto::BackendId, nexus_core::nexus::account::AccountId) {
        use nexus_core::nexus::account::{AccountId, Session, SessionId};
        use nexus_core::nexus::client::{App, Client, Given, Kept, Random, Saved};
        use nexus_core::nexus::events::lookback;
        use nexus_core::nexus::proto::{BackendId, Hello, SPEAKS, Version as ProtoVersion};

        let backend = BackendId::from_bytes([7; 16]);
        let account = AccountId::new(account_id).unwrap();
        let mut client = Client::default();
        let given = Given { now_ms: 1_796_074_920_000, local_offset_minutes: 600, random: Some(Random::new([3; 32])) };
        let app = App {
            version: ProtoVersion::parse("0.9.25").unwrap(),
            device_name: account::Name::new("Phone").unwrap(),
            kind: account::DeviceKind::Phone,
        };
        let saved = Saved {
            nexus: "https://nexus.example.org".into(),
            backend_id: backend.to_hex(),
            account,
            email: "a@example.org".into(),
            name: "Ada".into(),
            device: 1,
            restore: 1,
            life: 1,
            change: 1,
            session: Some(Session::from_bytes([9; 32])),
            sign_out: Some(account::SignOutNote {
                session: SessionId::new(11).unwrap(),
                secret: account::SignOutSecret::from_bytes([5; 32]),
            }),
            music: None,
            notice: None,
            notice_version: 0,
            prior_notice_version: 0,
        };
        let things = client.start(app, Kept { saved: Some(saved), ..Default::default() }, &given);
        let hello_ask = things.iter().find_map(|d| match d {
            nexus_core::nexus::client::Do::Ask(ask) if ask.url.ends_with("/nexus/api/hello") => Some(ask.id),
            _ => None,
        }).unwrap();
        let mut caps = vec!["accounts", stats::CAPABILITY];
        if lookback_cap {
            caps.push(lookback::CAPABILITY);
        }
        let hello = Hello::new(ProtoVersion::parse("0.2.0").unwrap(), backend, SPEAKS, &caps).unwrap();
        let _ = client.happened(
            nexus_core::nexus::client::Happened::Answered {
                ask: hello_ask,
                status: 200,
                body: nexus_core::nexus::client::AnswerBody::new(hello.to_json().into_bytes()).with_backend(Some(backend)),
            },
            &given,
        );
        assert!(client.stats_overview_supported());
        assert_eq!(client.stats_lookback_supported(), lookback_cap);
        let machine = crate::client::test_insert_machine(client);
        (MachineGuard(machine), backend, account)
    }

    fn live_day(period: usize, utc_ms: i64, offset_min: i32) -> Value {
        let offset = chrono::FixedOffset::east_opt(offset_min * 60).unwrap();
        let now = DateTime::from_timestamp_millis(utc_ms).unwrap().with_timezone(&offset);
        let span = stats::span(period, &now);
        json!({
            "page": "stats",
            "period": period,
            "utc_ms": utc_ms,
            "offset_min": offset_min,
            "span": {"from_ms": span.from_ms, "before_ms": span.before_ms},
        })
    }

    macro_rules! done_reply {
        ($backend:expr, $account:expr, $change:expr, $result:expr) => {{
            use nexus_core::nexus::account::{Receipt, StampTag};
            let reply = Reply::Done {
                result: $result,
                receipt: Receipt {
                    stamp: Stamp {
                        backend: $backend,
                        account: $account,
                        restore: 1,
                        life: 1,
                        change: $change,
                        tag: StampTag::from_bytes([1; 32]),
                    },
                    music_login_count: 1,
                },
            };
            let bytes = account::encode(&reply).unwrap();
            (reply.status(), std::str::from_utf8(bytes.bytes()).unwrap().to_owned())
        }};
    }

    fn sample_lookback(rule: nexus_core::nexus::events::lookback::CountRule, day: &str, starts: u64) -> nexus_core::nexus::events::lookback::Lookback {
        use nexus_core::nexus::events::lookback;
        let date = lookback::LocalDate::parse(day).unwrap();
        let mut by_hour = [0u64; 24];
        by_hour[7] = starts;
        let mut by_weekday = [0u64; 7];
        by_weekday[6] = starts;
        lookback::Lookback {
            first_ms: Some(1_796_074_920_000),
            rule,
            starts,
            plays: starts,
            heard_ms: starts * 180_000,
            short_heard: 0,
            unknown_heard: 0,
            unreadable_rows_scanned: 0,
            fallback_local_plays: if starts == 0 { 1 } else { 0 },
            estimated_offset_min: None,
            unique_songs: if starts > 0 { 1 } else { 0 },
            unique_artists: if starts > 0 { 1 } else { 0 },
            unique_albums: if starts > 0 { 1 } else { 0 },
            unique_playlists: if starts > 0 { 1 } else { 0 },
            unique_genres: if starts > 0 { 1 } else { 0 },
            songs: if starts > 0 {
                vec![lookback::Rank {
                    key: "song-1".into(), name: "Harbour Fog".into(), detail: "Lantern Crew".into(),
                    album: "Harbour Lights".into(), plays: starts, heard_ms: starts * 180_000,
                }]
            } else { Vec::new() },
            artists: if starts > 0 {
                vec![lookback::Rank {
                    key: "art-stale".into(), name: "Lantern Crew".into(), detail: String::new(),
                    album: String::new(), plays: starts, heard_ms: starts * 180_000,
                }]
            } else { Vec::new() },
            albums: Vec::new(),
            playlists: if starts > 0 {
                vec![lookback::Rank {
                    key: "pl-gone".into(), name: "Night Drive".into(), detail: String::new(),
                    album: String::new(), plays: starts, heard_ms: starts * 180_000,
                }]
            } else { Vec::new() },
            genres: if starts > 0 {
                vec![lookback::Rank {
                    key: String::new(), name: "Chamber Pop".into(), detail: String::new(),
                    album: String::new(), plays: starts, heard_ms: starts * 180_000,
                }]
            } else { Vec::new() },
            first_play: (starts > 0 && rule == lookback::CountRule::Heard30s).then(|| lookback::FirstPlay {
                song_id: "song-1".into(), title: "Harbour Fog".into(), artist: "Lantern Crew".into(),
                album: "Harbour Lights".into(), started_at_ms: 1_796_074_920_000,
                local_date: date, local_hour: 7, local_minute: 42, local_estimated: false,
            }),
            days: if starts > 0 { vec![lookback::DayTotal { date, plays: starts, heard_ms: starts * 180_000 }] } else { Vec::new() },
            by_hour_plays: by_hour,
            by_hour_heard_ms: [0; 24],
            by_weekday_plays: by_weekday,
            by_weekday_heard_ms: [0; 7],
        }
    }

    #[test]
    fn prefetch_faults_cured_revokes_slow_prefetch_and_blocks_late_error_and_delayed_prefetch() {
        use nexus_core::nexus::events::lookback;
        let (guard, backend, account) = signed_in_machine(401, true);
        let machine = guard.0;
        let t0 = 1_797_724_800_000i64; // 2026-12-20 10:00 +10:00
        let live0 = live_day(0, t0, 600);

        // Start-up prefetch starts Today.
        let pre = stats_step_json(json!({"step": "prefetch", "machine": machine, "live": live0})).unwrap();
        assert_eq!(pre["allowed"], true);
        let owner = pre["owner"].as_u64().unwrap();
        let pre_src = pre["source"].as_u64().unwrap();
        let pre_prep = pre["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();

        // Visible attach revokes the prefetch call immediately (even if slow/in-flight) and blocks later prefetch.
        let att = stats_step_json(json!({"step": "attach", "machine": machine})).unwrap();
        assert_eq!(att["owner"], owner);
        let vis_src = att["source"].as_u64().unwrap();
        assert!(att["effects"].as_array().unwrap().iter().any(|e| e["kind"] == "revoke" && e["call"] == pre_prep["call"]));

        // Delayed prefetch after route event is refused.
        let delayed = stats_step_json(json!({"step": "prefetch", "machine": machine, "live": live0})).unwrap();
        assert_eq!(delayed["allowed"], false);

        // Visible restore opens This week (period 1); old prefetch fails late with unreachable -> cannot stamp error!
        let live1 = live_day(1, t0, 600);
        let opened = stats_step_json(json!({"step": "restore", "machine": machine, "owner": owner, "source": vis_src, "live": live1})).unwrap();
        let vis_gen = opened["generation"].as_u64().unwrap();
        let late_fail = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": pre_src,
            "generation": pre_prep["generation"], "call": pre_prep["call"], "attempt": pre_prep["attempt"],
            "now_ms": 500, "transport": "unreachable", "live": live1,
        })).unwrap();
        assert_eq!(late_fail["generation"], vis_gen);
        // Late prefetch failure settles the old slot and prepares the visible summary (never stamps error!).
        assert!(late_fail["effects"].as_array().unwrap().iter().any(|e| e["kind"] == "prepare"));
        assert!(late_fail["effects"].as_array().unwrap().iter().all(|e| e["status"] != "error"));

        // Finish summary + lookback for visible route and project: 4-arg calendar + open_id + habits!
        let p_sum = late_fail["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();
        let (st, bd) = done_reply!(backend, account, 5, StatsPage { starts: 4, recent: vec![], next: None, account_revision: None });
        let after_sum = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": vis_src,
            "generation": p_sum["generation"], "call": p_sum["call"], "attempt": p_sum["attempt"],
            "now_ms": 600, "status": st, "body": bd, "live": live1,
        })).unwrap();
        let p_lb = after_sum["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();
        assert_eq!(p_lb["path"], lookback::PATH);
        let (st2, bd2) = done_reply!(backend, account, 5, sample_lookback(lookback::CountRule::AllStarts, "2026-12-20", 4));
        let after_lb = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": vis_src,
            "generation": p_lb["generation"], "call": p_lb["call"], "attempt": p_lb["attempt"],
            "now_ms": 700, "status": st2, "body": bd2, "live": live1,
        })).unwrap();
        let show = after_lb["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "show").unwrap().clone();
        let projected = stats_step_json(json!({
            "step": "project", "machine": machine, "owner": owner, "source": vis_src,
            "generation": show["generation"], "sequence": show["sequence"], "revision": 0, "browse": 0,
            "artists": [{"id": "art-resolved", "name": "Lantern Crew"}],
            "albums": [],
            "playlists": [],
            "live": live1,
        })).unwrap();
        let proj = &projected["projection"];
        assert_eq!(proj["legacy_overview"], false);
        let view = &proj["view"];
        assert_eq!(view["figures"].as_array().unwrap().len(), 6);
        assert!(view["habits"].as_array().unwrap().len() >= 2, "4-arg calendar populated S6 habits");
        // Verify key vs open_id separation: stale artist key remapped to art-resolved, deleted playlist has null open_id.
        let artists = view["sections"].as_array().unwrap().iter().find(|s| s["kind"] == "artists").unwrap();
        assert_eq!(artists["rows"][0]["key"], "art-stale");
        assert_eq!(artists["rows"][0]["open_id"], "art-resolved");
        let playlists = view["sections"].as_array().unwrap().iter().find(|s| s["kind"] == "playlists").unwrap();
        assert_eq!(playlists["rows"][0]["key"], "pl-gone");
        assert_eq!(playlists["rows"][0]["open_id"], Value::Null);
        assert_eq!(playlists["rows"][0]["title"], "Night Drive");
    }

    #[test]
    fn legacy_server_uses_overview_sets_legacy_flag_and_never_requests_lookback() {
        let (guard, backend, account) = signed_in_machine(402, false);
        let machine = guard.0;
        let t0 = 1_797_724_800_000i64;
        let live0 = live_day(0, t0, 600);
        let att = stats_step_json(json!({"step": "attach", "machine": machine})).unwrap();
        let owner = att["owner"].as_u64().unwrap();
        assert!(owner > 0, "attach must return a live owner id");
        let src = att["source"].as_u64().unwrap();
        let opened = stats_step_json(json!({"step": "want", "machine": machine, "owner": owner, "source": src, "live": live0})).unwrap();
        let p_sum = opened["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();
        let (st, bd) = done_reply!(backend, account, 3, StatsPage { starts: 2, recent: vec![], next: None, account_revision: None });
        let after_sum = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": src,
            "generation": p_sum["generation"], "call": p_sum["call"], "attempt": p_sum["attempt"],
            "now_ms": 100, "status": st, "body": bd, "live": live0,
        })).unwrap();
        let p_ov = after_sum["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();
        assert_eq!(p_ov["path"], stats::PATH, "legacy server must request overview, never lookback");
        let (st2, bd2) = done_reply!(backend, account, 3, stats::Overview { starts: 2, unique_songs: 2, unique_artists: 1, heard_ms: 60_000, ..Default::default() });
        let after_ov = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": src,
            "generation": p_ov["generation"], "call": p_ov["call"], "attempt": p_ov["attempt"],
            "now_ms": 200, "status": st2, "body": bd2, "live": live0,
        })).unwrap();
        let show = after_ov["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "show").unwrap().clone();
        let projected = stats_step_json(json!({
            "step": "project", "machine": machine, "owner": owner, "source": src,
            "generation": show["generation"], "sequence": show["sequence"], "revision": 0, "browse": 0,
            "artists": [], "albums": [], "playlists": [], "live": live0,
        })).unwrap();
        assert_eq!(projected["projection"]["legacy_overview"], true);
        assert_eq!(projected["projection"]["view"]["figures"].as_array().unwrap().len(), 4);
        assert_eq!(projected["projection"]["view"]["habits"], json!([]));
    }

    #[test]
    fn same_mark_recovery_and_midnight_before_grant_and_ask_correlation() {
        use nexus_core::nexus::events::lookback;
        let (guard, backend, account) = signed_in_machine(403, true);
        let machine = guard.0;
        let day1 = live_day(0, 1_797_775_199_000, 600); // 2026-12-20 23:59:59 +10:00
        let day2 = live_day(0, 1_797_775_201_000, 600); // 2026-12-21 00:00:01 +10:00
        let att = stats_step_json(json!({"step": "attach", "machine": machine})).unwrap();
        let owner = att["owner"].as_u64().unwrap();
        assert!(owner > 0, "attach must return a live owner id");
        let src = att["source"].as_u64().unwrap();
        let opened = stats_step_json(json!({"step": "restore", "machine": machine, "owner": owner, "source": src, "live": day1})).unwrap();
        let p_sum = opened["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();

        // Midnight rolls over before admission/grant: admit denies and reselects day2!
        let denied = stats_step_json(json!({
            "step": "admit", "machine": machine, "owner": owner, "source": src,
            "generation": p_sum["generation"], "call": p_sum["call"], "attempt": p_sum["attempt"],
            "now_ms": 100, "live": day2,
        })).unwrap();
        assert_eq!(denied["allowed"], false);
        assert!(denied["generation"].as_u64().unwrap() > p_sum["generation"].as_u64().unwrap());

        // Settle the ungranted day1 call; day2 summary prepares immediately.
        let settled = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": src,
            "generation": p_sum["generation"], "call": p_sum["call"], "attempt": p_sum["attempt"],
            "now_ms": 110, "transport": "stopped", "live": day2,
        })).unwrap();
        let p2 = settled["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();
        // Summary succeeds at change=5, all_starts succeeds, heard_30s fails -> same mark 5 MUST retry!
        let (st, bd) = done_reply!(backend, account, 5, StatsPage { starts: 3, recent: vec![], next: None, account_revision: None });
        let after_sum = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": src,
            "generation": p2["generation"], "call": p2["call"], "attempt": p2["attempt"],
            "now_ms": 120, "status": st, "body": bd, "live": day2,
        })).unwrap();
        let p_all = after_sum["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();
        let (st_all, bd_all) = done_reply!(backend, account, 5, sample_lookback(lookback::CountRule::AllStarts, "2026-12-21", 3));
        let after_all = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": src,
            "generation": p_all["generation"], "call": p_all["call"], "attempt": p_all["attempt"],
            "now_ms": 130, "status": st_all, "body": bd_all, "live": day2,
        })).unwrap();
        let p_first = after_all["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();
        // Fail heard_30s with unreachable.
        let _after_first_fail = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": src,
            "generation": p_first["generation"], "call": p_first["call"], "attempt": p_first["attempt"],
            "now_ms": 140, "transport": "unreachable", "live": day2,
        })).unwrap();
        // Refresh at the same change mark 5 must still request lookback to recover first song!
        let gen2 = p2["generation"].as_u64().unwrap();
        let ref_out = stats_step_json(json!({
            "step": "refresh", "machine": machine, "owner": owner, "source": src,
            "generation": gen2, "force": false, "live": day2,
        })).unwrap();
        let p_ref = ref_out["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();
        let after_ref = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": src,
            "generation": p_ref["generation"], "call": p_ref["call"], "attempt": p_ref["attempt"],
            "now_ms": 200, "status": st, "body": bd, "live": day2,
        })).unwrap();
        assert!(
            after_ref["effects"].as_array().unwrap().iter().any(|e| e["kind"] == "prepare" && e["path"] == lookback::PATH),
            "same-mark refresh after failed first_heard must retry lookback",
        );
    }
}
