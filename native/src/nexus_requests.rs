//! A transport for the core's Requests stand-in. The driver checks the reply
//! before the stand-in gets it, and a transport failure ends sends for this operation.

use std::sync::Mutex;

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use serde::Deserialize;
use serde_json::{Value, json};

use nexus_core::nexus::account::{Reply, RequestId};
use nexus_core::nexus::requests::{
    self, Answer, AppBatchResolution, AppBatchStep, AppRoute, BackendLidarr, BatchLine, BatchLineProgress, Change, JobId, MusicBrainzId, Progress, Refusal,
    RequestError, TransportError, TransportReply,
};

use crate::call_private;
use crate::client::FeatureScope;
use crate::wire;

pub(crate) fn backend(scope: &FeatureScope, operation: u64) -> BackendLidarr<'_> {
    enum Ended {
        Transport(TransportError),
        ExpiredOffer { status: u16, body: Vec<u8> },
    }

    // Core can poll again after transport loss or obtain a fresh expired offer.
    // The phone ends this operation at the first failure and shows its sentence.
    let ended = std::sync::Arc::new(Mutex::new(None::<Ended>));
    let paused = ended.clone();
    BackendLidarr::new(
        scope.head(),
        move |_, body, _| {
            if let Some(ended) = &*ended.lock().unwrap_or_else(|err| err.into_inner()) {
                return match ended {
                    Ended::Transport(error) => Err(*error),
                    Ended::ExpiredOffer { status, body } => Ok(TransportReply { status: *status, body: body.clone() }),
                };
            }
            let answer = wire::nexus_post(operation, body);
            match &answer {
                Err(error) => *ended.lock().unwrap_or_else(|err| err.into_inner()) = Some(Ended::Transport(*error)),
                Ok(reply) if reply.body.len() <= requests::SMALL_REPLY_MAX_BYTES && matches!(requests::read_reply(reply.status, &reply.body),
                    Ok(Reply::Done { result: Answer::Refused { reason: Refusal::SearchAgain }, .. })) =>
                    *ended.lock().unwrap_or_else(|err| err.into_inner()) = Some(Ended::ExpiredOffer {
                        status: reply.status,
                        body: reply.body.clone(),
                    }),
                Ok(_) => {}
            }
            answer
        },
        |receipt| scope.owns(&receipt.stamp).then_some(()).ok_or(RequestError::UnexpectedAnswer),
        move |wait, _| {
            // (After a failure ended this operation's sends, a pause says that failure, not
            // "stopped": "stopped" is only the app's, and a search ended so would be left
            // looking. The next send would say it anyway.)
            if let Some(said) = latched(paused.lock().unwrap_or_else(|err| err.into_inner()).as_ref().map(|ended| match ended {
                Ended::Transport(error) => Some(*error),
                Ended::ExpiredOffer { .. } => None,
            })) {
                return said;
            }
            wire::nexus_pause(operation, wait)
        },
        move || wire::nexus_id(operation).and_then(|id| RequestId::new(id).ok_or(TransportError::Stopped)),
    )
}

/// What a pause says once the operation's sends have ended: `Some(failure)` for a transport
/// failure (that failure: never "stopped" unless the app stopped it), `Some(None)` for an
/// expired offer (no wait: the next send says it). `None` while nothing has ended.
fn latched(ended: Option<Option<TransportError>>) -> Option<Result<(), TransportError>> {
    ended.map(|failure| match failure {
        Some(error) => Err(error),
        None => Ok(()),
    })
}

#[derive(Deserialize)]
#[serde(tag = "step", rename_all = "snake_case")]
enum In {
    Status { scope: FeatureScope, operation: u64, previous: Option<AppDecision> },
    StatusUnavailable { previous: Option<AppDecision> },
    Words,
    Retired { asked: Option<String>, batch: Option<String> },
    BatchStep { kept: Option<AppBatchResolution> },
    BatchBegin { scope: FeatureScope, operation: u64, request: u64, singles: bool, lines: Vec<BatchLine> },
    BatchProgress { scope: FeatureScope, operation: u64, job: JobId },
    BatchResolve { scope: FeatureScope, operation: u64, job: JobId, index: u16, release: Option<MusicBrainzId> },
    BatchLookup { operation: u64, line: BatchLine, singles: bool },

}

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "snake_case")]
enum AppDecision { Server, Disabled }

impl From<AppDecision> for AppRoute {
    fn from(decision: AppDecision) -> Self {
        match decision {
            AppDecision::Server => Self::Server,
            AppDecision::Disabled => Self::Disabled,
        }
    }
}

fn route(status: AppRoute, previous: Option<AppDecision>) -> Value {
    let (state, words) = match status {
        AppRoute::Server => ("server", ""),
        AppRoute::Disabled => ("disabled", requests::APP_DISABLED),
        AppRoute::Unavailable => ("unavailable", requests::APP_UNAVAILABLE),
    };
    let decision = match status.checked(previous.map(Into::into)) {
        AppRoute::Server => Some("server"),
        AppRoute::Disabled => Some("disabled"),
        AppRoute::Unavailable => None,
    };
    json!({"state": state, "decision": decision, "words": words})
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusRequests<'l>(
    env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>,
) -> jbyteArray {
    call_private(env, input, |given: In| {
        Ok(run(given).unwrap_or_else(|error| json!({
            "error": error.to_string(),
            "missing": error == RequestError::Refused(Refusal::JobNotFound),
            "temporary": error.temporarily_unreachable() || matches!(error, RequestError::Wire(_)),
            "refused": matches!(error, RequestError::Refused(reason)
                if !error.temporarily_unreachable() && !matches!(reason, Refusal::Busy | Refusal::NotDealtWith)),
        })))
    })
}

fn run(given: In) -> Result<Value, RequestError> {
    Ok(match given {
        In::Status { scope, operation, previous } =>
            route(requests::app_route(&backend(&scope, operation).status()), previous),
        In::StatusUnavailable { previous } => route(AppRoute::Unavailable, previous),
        In::Words => json!({
            "disabled": requests::APP_DISABLED, "checking": requests::APP_CHECKING,
            "offline": requests::APP_OFFLINE, "sign_in": requests::APP_SIGN_IN,
            "unavailable": requests::APP_UNAVAILABLE, "revoked": requests::APP_REVOKED,
            "singles": requests::APP_SINGLES_TITLE, "singles_detail": requests::APP_SINGLES_DETAIL,
            "empty": requests::APP_EMPTY, "batch_busy": requests::APP_BATCH_BUSY,
            "upgrade_title": requests::APP_UPGRADE_TITLE.replace("this PC", "this phone"),
            "cleanup_retry": requests::APP_REMOVAL_RETRY,
            "changed": Refusal::NoLongerListed.app_sentence(),
        }),
        In::Retired { asked, batch } => {
            let mut sections = Vec::new();
            if let Some(batch) = batch {
                match requests::app_dropped_batch(batch.as_bytes()) {
                    Ok(Some(items)) => {
                        let list = if items.is_empty() { requests::APP_DROPPED_BATCH_NO_ITEMS.to_owned() }
                            else { items.join("\n") };
                        sections.push(format!("{}\n\n{list}\n\n{}", requests::APP_DROPPED_BATCH_TITLE, requests::APP_DROPPED_BATCH_RETRY));
                    }
                    Ok(None) => {}
                    Err(_) => sections.push(requests::APP_DROPPED_BATCH_UNREADABLE.to_owned()),
                }
            }
            if let Some(asked) = asked {
                let retired = requests::app_retired_requests(asked.as_bytes()).replace("This PC", "This phone");
                if !retired.is_empty() { sections.push(retired); }
            }
            json!({"notice": sections.join("\n\n")})
        }
        In::BatchStep { kept } => match requests::app_batch_step(kept.as_ref()) {
            AppBatchStep::Lookup => json!({"step": "lookup"}),
            AppBatchStep::Send { release, sends } => json!({"step": "send", "release": release, "sends": sends}),
            AppBatchStep::Wait => json!({"step": "wait"}),
        },
        In::BatchBegin { scope, operation, request, singles, lines } => {
            let request = RequestId::new(request).ok_or(RequestError::UnexpectedAnswer)?;
            let job = backend(&scope, operation).begin(request, Change::Batch { singles, lines })?;
            json!({"job": job})
        }
        In::BatchProgress { scope, operation, job } => {
            let client = backend(&scope, operation);
            let progress = client.after(job)?;
            let rows = client.batch_lines(job)?;
            let working = matches!(progress, Progress::Working);
            let notice = match progress {
                Progress::Working => "Your Nexus server is working through this batch.".into(),
                Progress::Done(result) => result.sentence().into(),
                Progress::Failed(reason) => reason.app_sentence().into_owned(),
            };
            let rows: Vec<_> = rows.into_iter().map(|row| {
                let detail = match &row.progress {
                    BatchLineProgress::Waiting => "Waiting".into(),
                    BatchLineProgress::NeedsResolution => "Finding the song's release".into(),
                    BatchLineProgress::Found { .. } => "Release found".into(),
                    BatchLineProgress::Asked { .. } => "Asked".into(),
                    BatchLineProgress::Done { .. } => "On the list".into(),
                    BatchLineProgress::NotFound => "Couldn't find a release".into(),
                    BatchLineProgress::Failed { reason, .. } => reason.app_sentence().into_owned(),
                };
                json!({"index": row.index, "detail": detail, "needs_resolution": row.progress == BatchLineProgress::NeedsResolution})
            }).collect();
            json!({"working": working, "notice": notice, "rows": rows})
        }
        In::BatchResolve { scope, operation, job, index, release } => {
            backend(&scope, operation).resolve_batch_line(job, index, release)?;
            json!({"accepted": true})
        }
        In::BatchLookup { operation, line, singles } => {
            use nexus_core::listenbrainz::ListenBrainz;
            use crate::wire::{During, Host, Line, Whose};
            let _during = During::new(operation);
            let musicbrainz = crate::requests::musicbrainz().over(
                Host::new(Whose::Operation(operation), Line::MusicBrainz),
                ListenBrainz::new(Host::new(Whose::Operation(operation), Line::ListenBrainz)),
            );
            json!({"release": line.resolve_on_device(&musicbrainz, singles).ok().flatten()})
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_pause_after_a_failure_says_that_failure_not_stopped() {
        // One lookup's line failed while the other waited its turn: the other's next pause
        // says the line failed (a failed lookup, "Couldn't look…"), not "stopped".
        assert_eq!(latched(Some(Some(TransportError::Unreachable))), Some(Err(TransportError::Unreachable)));
        // The app stopped the operation: that is "stopped".
        assert_eq!(latched(Some(Some(TransportError::Stopped))), Some(Err(TransportError::Stopped)));
        // An expired offer: no wait, the next send says it.
        assert_eq!(latched(Some(None)), Some(Ok(())));
        // Nothing has ended: a real pause.
        assert_eq!(latched(None), None);
    }

    #[test]
    fn checked_outage_keeps_only_a_known_account_decision() {
        use requests::Availability;
        let outage = requests::app_route(&Ok(Availability::Unavailable));
        assert_eq!(route(outage, None)["decision"], Value::Null);
        assert_eq!(route(outage, Some(AppDecision::Server))["decision"], "server");
        assert_eq!(route(outage, Some(AppDecision::Disabled))["decision"], "disabled");
        assert_eq!(route(outage, Some(AppDecision::Server))["state"], "unavailable");
        let disabled = requests::app_route(&Ok(Availability::Unconfigured));
        assert_eq!(route(disabled, Some(AppDecision::Server))["decision"], "disabled");
    }
}

pub(crate) fn cancel(
    scope: &FeatureScope, operation: u64, id: i64, album: &str,
) -> Result<(), String> {
    let (Some(id), Some(album)) = (requests::LidarrNumber::new(id), requests::MusicBrainzId::new(album)) else {
        return Err(Refusal::NoLongerListed.app_sentence().into_owned());
    };
    backend(scope, operation).cancel_release(id, album).map_err(|error| error.to_string())
}

pub(crate) fn asked_history(
    client: &BackendLidarr<'_>, library: &dyn nexus_core::requests::Library,
) -> Result<Vec<nexus_core::asked::Asked>, RequestError> {
    asked_rows(client.asked_history(), library)
}

/// The same with one try: for a search, whose "requested" marks are not worth waiting for
/// the server's turn (Windows' `asked_history_once`).
pub(crate) fn asked_history_once(
    client: &BackendLidarr<'_>, library: &dyn nexus_core::requests::Library,
) -> Result<Vec<nexus_core::asked::Asked>, RequestError> {
    asked_rows(client.asked_history_once(), library)
}

fn asked_rows(
    rows: Result<Vec<requests::AskedRelease>, RequestError>, library: &dyn nexus_core::requests::Library,
) -> Result<Vec<nexus_core::asked::Asked>, RequestError> {
    rows.map(|rows| rows.into_iter().map(|row| {
        let at = i64::try_from(row.asked_ms / 1_000).unwrap_or(i64::MAX);
        let (arrived, library_album, cover) = library.same_album(&row.title, &row.artist)
            .map_or((0, String::new(), row.cover), |(album, cover)| (at.max(1), album, cover));
        nexus_core::asked::Asked { album: row.release.into(), title: row.title, artist: row.artist, at,
            arrived, library_album, cover, ..Default::default() }
    }).collect())
}

pub(crate) fn waiting(
    client: &BackendLidarr<'_>, library: &dyn nexus_core::requests::Library,
) -> Result<Value, String> {
    let history = asked_history(client, library).map_err(|error| error.to_string())?;
    let (pending, words) = match client.pending_rows() {
        Ok(rows) => (rows, String::new()),
        Err(reason) => (Vec::new(), reason.to_string()),
    };
    let ids: std::collections::HashSet<_> = pending.iter().map(|row| row.album.as_str()).collect();
    let mut waiting = nexus_core::requests::Waiting::default();
    for row in history.into_iter().filter(|row| !ids.contains(row.album.as_str())) {
        if row.arrived != 0 {
            let line = row.artist.clone();
            waiting.arrived.push((row, line));
        } else {
            let line = format!("{} • Asked", row.artist);
            waiting.pending.push((nexus_core::lidarr::Pending {
                album: row.album, title: row.title, artist: row.artist, ..Default::default()
            }, line));
        }
    }
    let removable: Vec<_> = pending.iter().filter(|row| row.removable).map(|row| format!("{}/{}", row.id.get(), row.album.as_str())).collect();
    for row in pending {
        let progress = row.progress.map_or_else(|| "Being looked for".to_string(), |percent| format!("Downloading, {percent}%"));
        let line = format!("{} • {progress}", row.artist);
        waiting.pending.push((row.into(), line));
    }
    if !waiting.pending.is_empty() {
        waiting.heading = "Asked for".into();
    }
    waiting.failed = !words.is_empty();
    waiting.empty = if !words.is_empty() {
        words
    } else if waiting.pending.is_empty() && waiting.arrived.is_empty() {
        requests::APP_EMPTY.into()
    } else {
        String::new()
    };
    let mut answer = serde_json::to_value(waiting).map_err(|_| "Couldn't show Requests.".to_string())?;
    answer["removable"] = json!(removable);
    Ok(answer)
}
