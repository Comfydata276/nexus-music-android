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

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusStats<'l>(
    env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>,
) -> jbyteArray {
    use StatsDisplay::*;
    call_private(env, input, |given: StatsDisplay| Ok(match given {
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
    }))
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
}
