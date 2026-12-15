//! A transport for the core's Requests stand-in. The driver checks the reply
//! before the stand-in gets it, and a transport failure ends sends for this operation.

use std::collections::BTreeMap;
use std::sync::Mutex;

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use serde::Deserialize;
use serde_json::{Value, json};

use nexus_core::nexus::account::{Reply, RequestId};
use nexus_core::nexus::requests::{
    self, Answer, AppBatchNote, AppBatchResolution, AppBatchStep, AppRoute, BackendLidarr, BatchLine, BatchLineProgress, Change, JobId, MusicBrainzId, Progress, Refusal,
    RequestError, TransportError, TransportReply,
};

use crate::call_private;
use crate::client::FeatureScope;
use crate::wire;

pub(crate) fn backend(scope: &FeatureScope, operation: u64) -> BackendLidarr<'_> {
    tracking_backend(scope, operation, None)
}

pub(crate) fn tracking_backend<'a>(
    scope: &'a FeatureScope, operation: u64, following: Option<&'a std::sync::OnceLock<JobId>>,
) -> BackendLidarr<'a> {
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
            // Only core can issue After, and only after checking Begin's receipt.
            // Keep that job even when the phone locks before this read can leave.
            if let Some(following) = following && following.get().is_none()
                && let Ok(requests::Message { call: requests::Call::After { job }, .. }) = requests::read_call(body)
            {
                let _ = following.set(job);
            }
            #[cfg(not(test))] let answer = wire::nexus_post(operation, body);
            #[cfg(test)] let answer = tests::nexus_post(operation, body);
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

/// Every call core's requests client sends, by the name it goes by on the wire ("ask"). The
/// phone's door (`RequestsDoor`) holds each as a change or a read; its test checks that every
/// one of these is named there. Kept true by `every_call_core_sends_is_named` (an exhaustive
/// match: a call core adds does not build until it is named here).
pub(crate) const ASK_NAMES: [&str; 19] = [
    "status", "find_releases", "find_any", "find_artists", "tracked", "artist_numbers", "known_artist",
    "albums_of", "releases_of", "listed", "busy", "pending", "asked_history", "batch_lines",
    "resolve_batch_line", "begin", "after", "queue", "cancel_queued",
];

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
    /// `note`: what this phone keeps of the line beside `kept` (C83; ServerBatch.kt's `notes`).
    /// `down`: a look-up of this pass found MusicBrainz down (C83b), so no other is started in it.
    BatchStep { kept: Option<AppBatchResolution>, #[serde(default)] note: Option<AppBatchNote>, #[serde(default)] down: bool },
    AlbumProgress { scope: FeatureScope, operation: u64, job: JobId },
    BatchBegin { scope: FeatureScope, operation: u64, request: u64, singles: bool, lines: Vec<BatchLine> },
    /// `kept`: this phone's saved look-ups by line (ServerBatch.kt's `resolutions`; keys as text, as JSON has them).
    BatchProgress { scope: FeatureScope, operation: u64, job: JobId, #[serde(default)] kept: BTreeMap<String, AppBatchResolution>,
        #[serde(default)] notes: BTreeMap<String, AppBatchNote>, #[serde(default)] live: bool, #[serde(default)] waited: std::collections::BTreeSet<u16> },
    BatchResolve { scope: FeatureScope, operation: u64, job: JobId, index: u16, release: Option<MusicBrainzId>, #[serde(default)] note: Option<AppBatchNote>,
        #[serde(default)] watched_secs: u64 },
    BatchLookup { operation: u64, line: BatchLine, singles: bool, #[serde(default)] note: Option<AppBatchNote> },
    BatchQueue { scope: FeatureScope, operation: u64 },
    Queue { scope: FeatureScope, operation: u64 },
    /// The rows again, the list this phone's own batch block shows left out (C79). No server call.
    QueueShown { items: Vec<requests::QueuedItem>, shown: Option<JobId> },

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

/// `answered`: the server said how Requests stands, available or not (P99): kept for the ordinary time.
fn asked(status: &Result<requests::Availability, RequestError>, previous: Option<AppDecision>) -> Value {
    let found = requests::app_route(status);
    let mut told = route(found, previous);
    told["answered"] = json!(status.is_ok() || found != AppRoute::Unavailable);
    told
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
        Ok(run(given).unwrap_or_else(batch_error_json))
    })
}

fn batch_error_json(error: RequestError) -> Value {
    json!({
        "error": error.to_string(),
        "missing": error == RequestError::Refused(Refusal::JobNotFound),
        "temporary": error.temporarily_unreachable() || matches!(error, RequestError::Wire(_)),
        "stopped": matches!(error, RequestError::Transport(TransportError::Stopped)),
        "busy": error == RequestError::Refused(Refusal::Busy),
        "unconfirmed": matches!(error, RequestError::Transport(TransportError::Unconfirmed)),
        "switched_off": matches!(error, RequestError::Refused(Refusal::SwitchedOff | Refusal::LidarrNotSetUp)),
        "refused": matches!(error, RequestError::Refused(reason)
            if !error.temporarily_unreachable() && !matches!(reason, Refusal::Busy | Refusal::NotDealtWith)),
    })
}

fn batch_queue_states(items: &[requests::QueuedItem]) -> Value {
    let states: BTreeMap<String, &'static str> = items.iter().filter_map(|item| Some((item.job.0.get().to_string(), match item.state {
        requests::QueueState::WaitingForYou { can_resolve: true, .. } => "parked",
        requests::QueueState::WaitingForYou { can_resolve: false, .. } => "other",
        requests::QueueState::BatchWorking { .. } => "working",
        requests::QueueState::BatchQueued { .. } => "queued",
        _ => return None,
    }))).collect();
    json!({"states": states})
}

fn run(given: In) -> Result<Value, RequestError> {
    Ok(match given {
        In::Status { scope, operation, previous } => asked(&backend(&scope, operation).status(), previous),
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
            "batch_watch_gap": requests::APP_BATCH_WATCH_GAP_SECS.to_string(), "batch_wait": requests::RESOLUTION_WAIT_SECONDS.to_string(),
            "batch_finished": requests::Completed::Batch.sentence(),
            "another_finished": requests::APP_BATCH_ANOTHER_FINISHED.replace("import", "batch"),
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
        // C83: a look-up met again as Started (the app ended during it) is done once more, then
        // given up. The note comes back to be saved with Started before the look-up starts.
        // C83b: one that would be looked up while MusicBrainz is down waits, its note as it was (P99).
        In::BatchStep { kept, note, down } => {
            let was = note.unwrap_or_default();
            let (step, mut note) = requests::app_batch_next(kept.as_ref(), was);
            let mut out = match step {
                AppBatchStep::Lookup if down => { note = was; json!({"step": "wait"}) }
                AppBatchStep::Lookup => { note.failed = false; json!({"step": "lookup"}) }
                AppBatchStep::Send { release, sends } => json!({"step": "send", "release": release, "sends": sends}),
                AppBatchStep::Wait => json!({"step": "wait"}),
            };
            out["note"] = note_json(note);
            out
        }
        In::AlbumProgress { scope, operation, job } => match backend(&scope, operation).after(job)? {
            Progress::Working => json!({"working": true}),
            Progress::Failed(reason) => json!({"failed": reason.app_sentence()}),
            Progress::Done(requests::Completed::Requested { .. }) => json!({"requested": true}),
            Progress::Done(_) => return Err(RequestError::UnexpectedAnswer),
        },
        In::BatchBegin { scope, operation, request, singles, lines } => {
            let request = RequestId::new(request).ok_or(RequestError::UnexpectedAnswer)?;
            let job = backend(&scope, operation).begin(request, Change::Batch { singles, lines })?;
            json!({"job": job})
        }
        In::BatchProgress { scope, operation, job, kept, notes, live, waited } => {
            let client = backend(&scope, operation);
            let progress = if live { Progress::Working } else { client.after(job)? };
            let working = matches!(progress, Progress::Working);
            let failed = matches!(progress, Progress::Failed(_));
            let rows = if failed { client.batch_lines(job).unwrap_or_default() } else { client.batch_lines(job)? };
            // How a line the server ended as not found reads, from what this phone kept of it (core decides).
            let not_found = |row: &requests::BatchLineView| {
                let at = row.index.to_string();
                let sent = kept.get(&at).filter(|r| !matches!(r, AppBatchResolution::Ready { sends: 0, .. }));
                requests::app_batch_not_found(&row.progress, sent, notes.get(&at).copied().unwrap_or_default())
            };
            let mut notice: String = match progress {
                Progress::Working => "Your Nexus server is working through this batch.".into(),
                Progress::Done(result) => result.sentence().into(),
                Progress::Failed(reason) => reason.app_sentence().into_owned(),
            };
            if let Some(again) = requests::app_batch_import_again(rows.iter().filter_map(not_found)).filter(|_| !working) {
                notice.push('\n');
                notice.push_str(&phone_hint(again));
            }
            let rows: Vec<_> = rows.into_iter().map(|row| {
                let detail = match &row.progress {
                    BatchLineProgress::Waiting | BatchLineProgress::NeedsResolution if failed => "Batch failed".into(),
                    BatchLineProgress::Waiting => "Waiting".into(),
                    BatchLineProgress::NeedsResolution => "Finding the song's release".into(),
                    BatchLineProgress::Found { .. } => "Release found".into(),
                    BatchLineProgress::Asked { .. } => "Asked".into(),
                    BatchLineProgress::Done { .. } => "On the list".into(),
                    BatchLineProgress::NotFound => match kept.get(&row.index.to_string()) {
                        Some(AppBatchResolution::Ready { sends: 0, .. }) => "The answer wasn't sent".into(),
                        state => not_found(&row).map_or_else(|| requests::APP_BATCH_NOT_FOUND.into(), |line|
                            line.words_when_waiting("phone", matches!(state, None | Some(AppBatchResolution::Started)) && waited.contains(&row.index))),
                    },
                    BatchLineProgress::Failed { reason, .. } => reason.app_sentence().into_owned(),
                };
                json!({"index": row.index, "detail": detail, "needs_resolution": working && row.progress == BatchLineProgress::NeedsResolution})
            }).collect();
            json!({"working": working, "notice": notice, "rows": rows})
        }
        In::BatchResolve { scope, operation, job, index, release, note, watched_secs } => {
            let note = note.unwrap_or_default();
            let (kept, note) = match backend(&scope, operation).resolve_batch_line(job, index, release) {
                // The line had closed before the answer arrived: never sent again, and kept so that it
                // reads missed, or too late if this phone watched it through the wait (C83b), in a
                // shape older builds read (C83: never a bare Late).
                Err(RequestError::Refused(Refusal::NotAllowed)) => requests::app_batch_kept_late(note, watched_secs),
                sent => { sent?; requests::app_batch_kept(AppBatchResolution::Accepted, note) }
            };
            json!({"kept": kept, "note": note_json(note)})
        }
        In::BatchLookup { operation, line, singles, note } => {
            use nexus_core::listenbrainz::ListenBrainz;
            use crate::wire::{During, Host, Line, Whose};
            let _during = During::new(operation);
            let musicbrainz = crate::requests::musicbrainz().over(
                Host::new(Whose::Operation(operation), Line::MusicBrainz),
                ListenBrainz::new(Host::new(Whose::Operation(operation), Line::ListenBrainz)),
            );
            looked_up(line.resolve_on_device(&musicbrainz, singles), note.unwrap_or_default())?
        }
        In::BatchQueue { scope, operation } => batch_queue_states(&match backend(&scope, operation).queue() {
            Ok(items) => items,
            Err(RequestError::Refused(Refusal::Incompatible)) => Vec::new(),
            Err(error) => return Err(error),
        }),
        In::Queue { scope, operation } => match backend(&scope, operation).queue() {
            Ok(items) => queue_projection_json(&items),
            Err(error) => queue_error_json(error),
        },
        In::QueueShown { items, shown } => queue_shown_json(&items, shown),
    })
}

/// Core's hint is worded for the PC, which imports a playlist of albums; on the phone a batch of
/// songs was asked for ("Request a batch…"), so the same hint in the phone's words.
fn phone_hint(again: &str) -> String {
    again.replacen("Import the playlist again to finish the albums", "Request the batch again to finish the songs", 1)
}

/// C83b: how a look-up ended. One that failed is no answer (never "no release"): `failed`, with the
/// line's note to keep, and `down` when MusicBrainz itself is unreachable, busy or at fault, not
/// only this song (core gives its errors as words, so they are told apart by them). A stop is a stop.
fn looked_up(found: Result<Option<MusicBrainzId>, String>, note: AppBatchNote) -> Result<Value, RequestError> {
    const DOWN: [&str; 4] = ["Couldn't reach MusicBrainz.", "MusicBrainz is busy.", "MusicBrainz answered with an error (5", "MusicBrainz answered with an error (429"];
    match found {
        Ok(release) => Ok(json!({"release": release})),
        Err(words) if words == nexus_core::http::STOPPED => Err(RequestError::Transport(TransportError::Stopped)),
        Err(words) => Ok(json!({"failed": true, "down": DOWN.iter().any(|down| words.starts_with(down)), "note": note_json(AppBatchNote { failed: true, ..note })})),
    }
}

/// A note as ServerBatch.kt keeps it: left out (null) when there is nothing in it.
fn note_json(note: AppBatchNote) -> Value { if note.is_empty() { Value::Null } else { json!(note) } }

/// The queue as read, with the items it was worked out from (the phone hands them back for [`In::QueueShown`]).
fn queue_projection_json(items: &[requests::QueuedItem]) -> Value { let mut out = queue_shown_json(items, None); out["items"] = json!(items); out }
fn queue_shown_json(items: &[requests::QueuedItem], shown: Option<JobId>) -> Value {
    let proj = requests::project_queue_shown(items, shown);
    let rows = |list: Vec<requests::QueueRow>| list.into_iter().map(|r| json!({"job": r.job.0.get(), "title": r.title, "detail": r.detail})).collect::<Vec<_>>();
    json!({"in_progress": rows(proj.in_progress), "failed": rows(proj.failed), "sidebar": proj.sidebar})
}

fn queue_error_json(error: RequestError) -> Value {
    if matches!(error, RequestError::Transport(TransportError::Stopped)) { json!({"stopped": true}) }
    else { json!({"error": if error.temporarily_unreachable() { requests::APP_UNAVAILABLE.to_owned() } else { error.to_string() }}) }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// No wildcard: a call core adds does not build here until it is named (and the door's
    /// test then fails until the door names it too).
    fn ask_of(call: &requests::Call) -> &'static str {
        use requests::Call;
        match call {
            Call::Status => "status",
            Call::FindReleases { .. } => "find_releases",
            Call::FindAny { .. } => "find_any",
            Call::FindArtists { .. } => "find_artists",
            Call::Tracked { .. } => "tracked",
            Call::ArtistNumbers { .. } => "artist_numbers",
            Call::KnownArtist { .. } => "known_artist",
            Call::AlbumsOf { .. } => "albums_of",
            Call::ReleasesOf { .. } => "releases_of",
            Call::Listed { .. } => "listed",
            Call::Busy { .. } => "busy",
            Call::Pending { .. } => "pending",
            Call::AskedHistory { .. } => "asked_history",
            Call::BatchLines { .. } => "batch_lines",
            Call::ResolveBatchLine { .. } => "resolve_batch_line",
            Call::Begin { .. } => "begin",
            Call::After { .. } => "after",
            Call::Queue { .. } => "queue",
            Call::CancelQueued { .. } => "cancel_queued",
        }
    }

    #[test]
    fn every_call_core_sends_is_named() {
        use requests::{Call, Change, LidarrNumber, MusicBrainzId, OfferName, Search};
        let id = || MusicBrainzId::new("5e1f0000-0000-4000-8000-000000000101").unwrap();
        let search = || Search::new("iron kite").unwrap();
        let number = || LidarrNumber::new(7).unwrap();
        let job = || JobId(std::num::NonZeroU64::new(9).unwrap());
        let calls = [
            Call::Status,
            Call::FindReleases { search: search(), after: None },
            Call::FindAny { search: search(), after: None },
            Call::FindArtists { search: search(), after: None },
            Call::Tracked { after: None },
            Call::ArtistNumbers { after: None },
            Call::KnownArtist { artist: id() },
            Call::AlbumsOf { artist: number(), after: None },
            Call::ReleasesOf { artist: number(), after: None },
            Call::Listed { artist: number(), after: None },
            Call::Busy { artists: vec![number()] },
            Call::Pending { after: None },
            Call::AskedHistory { after: None },
            Call::BatchLines { job: job(), after: None },
            Call::ResolveBatchLine { job: job(), index: 0, release: None },
            Call::Begin { request_id: RequestId::new(1).unwrap(), change: Change::Request { offer: OfferName(id()) } },
            Call::After { job: job() },
            Call::Queue { after: None },
            Call::CancelQueued { job: job() },
        ];
        let mut named = Vec::new();
        for call in calls {
            let name = ask_of(&call);
            // The name is the one core writes on the wire for it, and reads back.
            let head = nexus_core::nexus::account::RequestHead { speaks: nexus_core::nexus::proto::SPEAKS, restore: 1 };
            let body = requests::write_call(&requests::Message { head, call }).unwrap();
            let wire: Value = serde_json::from_slice(body.bytes()).unwrap();
            assert_eq!(wire["call"]["ask"], name);
            assert!(requests::read_call(body.bytes()).is_ok(), "{name}");
            named.push(name);
        }
        assert_eq!(named, ASK_NAMES);
    }

    /// P92: a reply the server refused as late, kept by 0.9.15 as a bare "Late" (the pinned core
    /// reads it), is never sent again (P98: this build keeps it as Accepted + missed instead).
    #[test]
    fn a_reply_kept_as_late_is_never_sent_again() {
        let given: In = serde_json::from_value(json!({"step": "batch_step", "kept": "Late"})).unwrap();
        assert_eq!(run(given).unwrap(), json!({"step": "wait", "note": null}));
    }

    /// P98 and P98b: every sentence core adds to a finished list, whatever mix of lines it ends
    /// with, says a batch of songs requested again, never the PC's playlist import of albums.
    #[test]
    fn p98_every_hint_core_gives_reads_in_the_phones_words() {
        use requests::AppBatchNotFound::{Failed, Missed, TooLate, Truly, Unconfirmed};
        let hint = |lines: &[requests::AppBatchNotFound]| requests::app_batch_import_again(lines.iter().copied()).map(phone_hint);
        let hints: Vec<_> = [&[Missed][..], &[Unconfirmed], &[Missed, Unconfirmed], &[Failed], &[TooLate], &[Failed, TooLate]].into_iter()
            .map(|lines| hint(lines).unwrap()).collect();
        assert_eq!(hints, [
            "Request the batch again to finish the songs that were missed.",
            "Request the batch again to finish the songs whose look-up couldn't be confirmed.",
            "Request the batch again to finish the songs that were missed or couldn't be confirmed.",
            "Request the batch again to finish the songs whose look-up failed.",
            "Request the batch again to finish the songs that were looked up too late.",
            "Request the batch again to finish the songs that are still missing.",
        ]);
        for mix in 0..32u8 {
            let lines: Vec<_> = [Truly, Missed, Unconfirmed, Failed, TooLate].into_iter().enumerate().filter(|(at, _)| mix & (1 << at) != 0).map(|(_, l)| l).collect();
            if let Some(words) = hint(&lines) {
                assert!(words.starts_with("Request the batch again to finish the songs "), "{words}");
                assert!(!words.contains("mport") && !words.contains("playlist") && !words.contains("album"), "{words}");
            }
        }
        let words = run(In::Words).unwrap();
        assert_eq!(words["batch_finished"], json!("The request batch has finished."));
        assert_eq!(words["another_finished"], json!("Another batch has finished."));
    }

    /// P98b (C83b): a look-up that failed comes back as failed with its note, never as "no
    /// release"; a stop is a stop (the line is put back). Through core's own MusicBrainz, so its
    /// sentences are the ones told apart: unreachable or busy ends the pass's look-ups, an error
    /// for this song alone does not.
    #[test]
    fn p98b_a_failed_look_up_is_never_no_release() {
        use nexus_core::http::{Failure, Http, Request, Response};
        use nexus_core::listenbrainz::ListenBrainz;
        struct Says(fn() -> Result<Response, Failure>, std::sync::atomic::AtomicUsize);
        impl Http for Says {
            fn send(&self, _: &Request) -> Result<Response, Failure> { self.1.fetch_add(1, std::sync::atomic::Ordering::SeqCst); (self.0)() }
            fn pause(&self, _: std::time::Duration) -> Result<(), Failure> { Ok(()) }
        }
        let line: BatchLine = serde_json::from_value(json!({"artist": "Wren Hollow", "album": "", "song": "Field Song"})).unwrap();
        let note = AppBatchNote { cut_off: 1, ..Default::default() };
        let ended = |says: fn() -> Result<Response, Failure>| {
            let http = std::sync::Arc::new(Says(says, Default::default()));
            let musicbrainz = nexus_core::musicbrainz::MusicBrainz::new(http.clone(), ListenBrainz::new(http.clone()));
            (looked_up(line.resolve_on_device(&musicbrainz, true), note), http.1.load(std::sync::atomic::Ordering::SeqCst))
        };
        let failed = |down: bool| json!({"failed": true, "down": down, "note": {"cut_off": 1, "missed": false, "failed": true}});
        assert_eq!(ended(|| Err(Failure::Reach("No route.".into()))).0.unwrap(), failed(true), "unreachable");
        let (busy, asked) = ended(|| Ok(Response::new(503, Vec::new(), || Ok(String::new()))));
        assert_eq!((busy.unwrap(), asked), (failed(true), 4), "busy, after core's own four tries");
        assert_eq!(ended(|| Ok(Response::new(500, Vec::new(), || Ok(String::new())))).0.unwrap(), failed(true), "its own fault");
        assert_eq!(ended(|| Ok(Response::new(400, Vec::new(), || Ok(String::new())))).0.unwrap(), failed(false), "this song only");
        assert_eq!(ended(|| Ok(Response::new(200, Vec::new(), || Ok("not an answer".into())))).0.unwrap(), failed(false), "this answer only");
        assert_eq!(ended(|| Err(Failure::Stopped)).0, Err(RequestError::Transport(TransportError::Stopped)), "left: put back, not failed");
        assert_eq!(ended(|| Ok(Response::new(200, Vec::new(), || Ok(r#"{"recordings":[]}"#.into())))).0.unwrap(), json!({"release": null}), "answered: truly none");
    }

    /// P98b (C83b), P99: while MusicBrainz is down the list's other lines wait, what was kept of
    /// them and their notes left as they were: one never looked up has not failed, and reads as
    /// missed if the phone then leaves. An answer already found still goes out. The next look-up
    /// starts with the note cleared, so only the last one counts.
    #[test]
    fn p99_the_lines_that_wait_out_an_outage_keep_their_notes() {
        let step = |kept: Value, note: Value, down: bool| run(serde_json::from_value(json!({"step": "batch_step", "kept": kept, "note": note, "down": down})).unwrap()).unwrap();
        let failed = json!({"cut_off": 0, "missed": false, "failed": true});
        assert_eq!(step(Value::Null, Value::Null, true), json!({"step": "wait", "note": null}), "never looked up: not failed");
        assert_eq!(step(Value::Null, failed.clone(), true), json!({"step": "wait", "note": failed}), "its own look-up failed before");
        assert_eq!(step(json!("Started"), Value::Null, true), json!({"step": "wait", "note": null}), "not a cut-off: no look-up began");
        let closed = |note: &Value| requests::app_batch_not_found(&BatchLineProgress::NotFound, None, serde_json::from_value::<Option<AppBatchNote>>(note.clone()).unwrap().unwrap_or_default()).unwrap().words("phone");
        assert_eq!(closed(&step(Value::Null, Value::Null, true)["note"]), "Missed while this phone was away");
        assert_eq!(closed(&failed), "Look-up failed");
        assert_eq!(step(json!({"Ready": {"release": null, "sends": 1}}), Value::Null, true)["step"], json!("send"));
        assert_eq!(step(json!("Accepted"), Value::Null, true), json!({"step": "wait", "note": null}));
        assert_eq!(step(Value::Null, failed.clone(), false), json!({"step": "lookup", "note": null}));
    }

    /// P98 (C83): a look-up met again as Started is done once more, the note saying so given
    /// back to be saved first; met again a second time it is given up, empty and missed.
    #[test]
    fn p98_a_cut_off_look_up_is_done_once_more_then_given_up() {
        let step = |kept: Value, note: Value| run(serde_json::from_value(json!({"step": "batch_step", "kept": kept, "note": note})).unwrap()).unwrap();
        assert_eq!(step(Value::Null, Value::Null), json!({"step": "lookup", "note": null}), "never started: looked up, nothing to note");
        assert_eq!(step(json!("Started"), Value::Null), json!({"step": "lookup", "note": {"cut_off": 1, "missed": false}}), "cut off once: once more");
        assert_eq!(step(json!("Started"), json!({"cut_off": 1})),
            json!({"step": "send", "release": null, "sends": 1, "note": {"cut_off": 1, "missed": true}}), "cut off twice: given up");
        assert_eq!(step(json!({"Ready": {"release": null, "sends": 1}}), json!({"cut_off": 1})),
            json!({"step": "send", "release": null, "sends": 2, "note": {"cut_off": 1, "missed": false}}), "a kept answer is sent again, the note kept");
        assert_eq!(step(json!("Accepted"), json!({"missed": true}))["step"], json!("wait"));
        // A file written before the note (0.9.15 and earlier): no note at all.
        let old: In = serde_json::from_value(json!({"step": "batch_step", "kept": "Started"})).unwrap();
        assert_eq!(run(old).unwrap()["step"], json!("lookup"));
    }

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
        // P99: an answer is told from an ask that got none.
        for kept in [Availability::Ready, Availability::Unconfigured, Availability::Unavailable] { assert_eq!(asked(&Ok(kept), None)["answered"], true); }
        assert_eq!(asked(&Err(RequestError::Transport(TransportError::Unreachable)), Some(AppDecision::Server))["answered"], false);
        assert_eq!(route(outage, None)["answered"], Value::Null);
    }

    #[test]
    fn queue_projection_json_matches_core_and_error_mapping() {
        use requests::{QueueState, QueuedItem, QueuedKind};
        let empty = queue_projection_json(&[]);
        assert_eq!(empty["in_progress"], json!([]));
        assert_eq!(empty["failed"], json!([]));
        assert_eq!(empty["sidebar"], json!("Requests"));

        let job = |n| JobId(std::num::NonZeroU64::new(n).unwrap());
        let out = queue_projection_json(&[
            QueuedItem {
                job: job(1), kind: QueuedKind::Batch, release: None, artist_id: None,
                title: String::new(), artist: String::new(), cover: String::new(),
                state: QueueState::BatchWorking { added: 3, total: 20 },
            },
            QueuedItem {
                job: job(2), kind: QueuedKind::Album, release: None, artist_id: None,
                title: "Glass Orchard".into(), artist: "Quillon Vane".into(), cover: String::new(),
                state: QueueState::Queued,
            },
            QueuedItem {
                job: job(3), kind: QueuedKind::Album, release: None, artist_id: None,
                title: "Iron Kite".into(), artist: "Alder Shore".into(), cover: String::new(),
                state: QueueState::Failed { reason: Refusal::LidarrUnavailable },
            },
        ]);
        assert_eq!(out["sidebar"], json!("Requests (2)"));
        assert_eq!(out["in_progress"][0], json!({"job": 1, "title": "List of albums", "detail": "3 of 20 added"}));
        assert_eq!(out["in_progress"][1], json!({"job": 2, "title": "Glass Orchard", "detail": "Quillon Vane · Queued"}));
        assert_eq!(out["failed"][0], json!({"job": 3, "title": "Iron Kite", "detail": "Alder Shore · Requests couldn't be reached in time. Request it again."}));

        assert_eq!(queue_error_json(RequestError::Transport(TransportError::Stopped)), json!({"stopped": true}));
        assert_eq!(queue_error_json(RequestError::Transport(TransportError::Unreachable)), json!({"error": requests::APP_UNAVAILABLE}));
    }

    /// P94 (C79): the queue's items come back with its rows, and the rows are worked out again
    /// from them (no call) with the list this phone's own batch block shows left out.
    #[test]
    fn p94_the_rows_again_leave_out_the_list_in_this_phones_block() {
        use requests::{QueueState, QueuedItem, QueuedKind};
        let job = |n| JobId(std::num::NonZeroU64::new(n).unwrap());
        let item = |n, kind, title: &str, state| QueuedItem {
            job: job(n), kind, release: None, artist_id: None, title: title.into(),
            artist: if title.is_empty() { String::new() } else { "Quillon Vane".into() }, cover: String::new(), state,
        };
        let read = queue_projection_json(&[
            item(1, QueuedKind::Batch, "", QueueState::BatchWorking { added: 0, total: 2 }),
            item(2, QueuedKind::Album, "Glass Orchard", QueueState::Queued),
            item(3, QueuedKind::Batch, "", QueueState::WaitingForYou { pending: 1, total: 3, can_resolve: false }),
            item(4, QueuedKind::Album, "Iron Kite", QueueState::Failed { reason: Refusal::LidarrUnavailable }),
        ]);
        let again = |shown: Value| run(serde_json::from_value(json!({"step": "queue_shown", "items": read["items"], "shown": shown})).unwrap()).unwrap();
        let jobs = |v: &Value| v["in_progress"].as_array().unwrap().iter().map(|r| r["job"].as_u64().unwrap()).collect::<Vec<_>>();
        assert_eq!(jobs(&read), [1, 2, 3]);
        let none = again(Value::Null);
        assert_eq!((jobs(&none), &none["failed"], &none["sidebar"]), (vec![1, 2, 3], &read["failed"], &read["sidebar"]), "nothing in the block: as read");
        let shown = again(json!(1));
        assert_eq!(jobs(&shown), [2, 3], "the list in the block is not also a row; the single and another device's list stay");
        assert_eq!(shown["sidebar"], json!("Requests (3)"), "the list in the block still counts");
        assert_eq!(shown["failed"], read["failed"], "Didn't go through is never trimmed");
        assert_eq!(jobs(&again(json!(4))), [1, 2, 3], "a failed job hides nothing");
        assert_eq!(jobs(&again(json!(99))), [1, 2, 3], "a job the queue no longer lists hides nothing");
    }

    /// P96: core's QueueState and RequestError classify batch states and errors without Kotlin copies.
    #[test]
    fn p96_batch_queue_classifies_core_states_and_keeps_errors_apart() {
        use requests::{QueueState, QueuedItem, QueuedKind};
        let job = |n| JobId(std::num::NonZeroU64::new(n).unwrap());
        let item = |n, kind, state| QueuedItem {
            job: job(n), kind, release: None, artist_id: None,
            title: String::new(), artist: String::new(), cover: String::new(), state,
        };
        let states = batch_queue_states(&[
            item(1, QueuedKind::Batch, QueueState::WaitingForYou { pending: 2, total: 4, can_resolve: true }),
            item(2, QueuedKind::Batch, QueueState::WaitingForYou { pending: 1, total: 3, can_resolve: false }),
            item(3, QueuedKind::Batch, QueueState::BatchWorking { added: 1, total: 6 }),
            item(4, QueuedKind::Batch, QueueState::BatchQueued { total: 3 }),
            item(5, QueuedKind::Batch, QueueState::Failed { reason: Refusal::LidarrUnavailable }),
            item(6, QueuedKind::Album, QueueState::Queued),
        ]);
        assert_eq!(states["states"], json!({"1": "parked", "2": "other", "3": "working", "4": "queued"}));

        let stopped = batch_error_json(RequestError::Transport(TransportError::Stopped));
        assert_eq!(stopped["stopped"], json!(true));
        let busy = batch_error_json(RequestError::Refused(Refusal::Busy));
        assert_eq!(busy["busy"], json!(true));
        let unconfirmed = batch_error_json(RequestError::Transport(TransportError::Unconfirmed));
        assert_eq!(unconfirmed["unconfirmed"], json!(true));
        let gone = batch_error_json(RequestError::Refused(Refusal::JobNotFound));
        assert_eq!(gone["missing"], json!(true));
        assert_eq!(gone["error"], json!("The Nexus server no longer has that request."));
        let off = batch_error_json(RequestError::Refused(Refusal::SwitchedOff));
        assert_eq!(off["switched_off"], json!(true));
        let not_dealt = batch_error_json(RequestError::Refused(Refusal::NotDealtWith));
        assert_eq!(not_dealt["temporary"], json!(false));
        assert_eq!(not_dealt["busy"], json!(false));
    }

    thread_local! {
        static TEST_POST: std::cell::RefCell<Option<Box<dyn FnMut(u64, &[u8]) -> Result<TransportReply, TransportError>>>> =
            std::cell::RefCell::new(None);
    }

    pub(super) fn nexus_post(operation: u64, body: &[u8]) -> Result<TransportReply, TransportError> {
        TEST_POST.with(|slot| match slot.borrow_mut().as_mut() {
            Some(handler) => handler(operation, body),
            None => wire::nexus_post(operation, body),
        })
    }

    fn album_history_and_pending() -> FeatureScope {
        use nexus_core::nexus::account::{AccountId, Receipt, Reply, Stamp, StampTag};
        use nexus_core::nexus::proto::BackendId;
        use requests::{AskedRelease, Call, LidarrNumber, PendingView};
        let scope: FeatureScope = serde_json::from_value(json!({"backend": "11".repeat(16), "account": 7, "restore": 1, "life": 1})).unwrap();
        let id = |n: u64| MusicBrainzId::new(&format!("5e1f0000-0000-4000-8000-{n:012}")).unwrap();
        TEST_POST.with(|slot| *slot.borrow_mut() = Some(Box::new(move |_, raw| {
            let result = match requests::read_call(raw).unwrap().call {
                Call::AskedHistory { after: None } => Answer::AskedHistory {
                    rows: [3, 2].map(|n| AskedRelease { release: id(n), artist_id: id(10),
                        title: format!("Album {n}"), artist: "Amber".into(), cover: String::new(), asked_ms: n * 1000 }).into(),
                    next: None,
                },
                Call::Pending { after: None } => Answer::Pending {
                    albums: [1, 3].map(|n| PendingView { album: id(n), id: LidarrNumber::new(n as i64).unwrap(),
                        title: format!("Album {n}"), artist: "Amber".into(), removable: n == 3, progress: Some(45) }).into(),
                    next: None,
                },
                other => panic!("unexpected {other:?}"),
            };
            let stamp = Stamp { backend: BackendId::from_hex(&"11".repeat(16)).unwrap(), restore: 1,
                account: AccountId::new(7).unwrap(), life: 1, change: 1, tag: StampTag::from_bytes([7; 32]) };
            let body = requests::write_reply(&Reply::Done { result, receipt: Receipt { stamp, music_login_count: 0 } }).unwrap();
            Ok(TransportReply { status: 200, body: body.bytes().to_vec() })
        })));
        scope
    }

    fn library_of(titles: &[&str]) -> nexus_core::requests::Snapshot {
        use nexus_core::requests::{LibraryAlbum, Snapshot};
        Snapshot {
            albums: titles.iter().map(|title| LibraryAlbum { id: format!("in-{title}"), title: (*title).into(), artist: "Amber".into(), cover: String::new() }).collect(),
            ..Snapshot::default()
        }
    }

    fn titles(rows: &Value) -> Vec<String> {
        rows.as_array().unwrap().iter().map(|row| row[0]["title"].as_str().unwrap().to_string()).collect()
    }

    /// P107 (core's rule since S19i, as on Windows): an album in the library is "Arrived" from
    /// the first drawing, whatever Lidarr still lists of it, also while it downloads: one card,
    /// no row under "Asked for", and nothing of it to take off Lidarr's list from here.
    #[test]
    fn p107_an_album_in_the_library_is_arrived_at_once_whatever_lidarr_lists() {
        let scope = album_history_and_pending();
        let mut preview = Value::Null;
        let got = waiting(&backend(&scope, 1), &library_of(&["Album 3"]), |early| preview = early).unwrap();
        TEST_POST.with(|slot| *slot.borrow_mut() = None);
        assert_eq!(titles(&preview["arrived"]), ["Album 3"]);
        assert_eq!(titles(&preview["pending"]), ["Album 2"]);
        assert_eq!(preview["pending"][0][1], "Amber • Asked");
        assert_eq!(titles(&got["arrived"]), ["Album 3"]);
        assert_eq!(titles(&got["pending"]), ["Album 2", "Album 1"]);
        assert_eq!(got["pending"][0][1], "Amber • Asked");
        assert_eq!(got["pending"][1][1], "Amber • Downloading, 45%");
        assert_eq!(got["removable"], json!([]));
    }

    /// P107: the first drawing goes out whenever there is history, also when all of it has
    /// arrived: the cards do not wait for Lidarr's answer.
    #[test]
    fn p107_the_first_drawing_goes_out_when_all_that_was_asked_for_has_arrived() {
        let scope = album_history_and_pending();
        let mut preview = Value::Null;
        let got = waiting(&backend(&scope, 1), &library_of(&["Album 3", "Album 2"]), |early| preview = early).unwrap();
        TEST_POST.with(|slot| *slot.borrow_mut() = None);
        assert!(!preview.is_null(), "no first drawing went out before Lidarr's answer");
        assert_eq!(titles(&preview["arrived"]), ["Album 3", "Album 2"]);
        assert_eq!(titles(&preview["pending"]), Vec::<String>::new());
        assert_eq!(titles(&got["arrived"]), ["Album 3", "Album 2"]);
        assert_eq!(titles(&got["pending"]), ["Album 1"]);
        assert_eq!(got["removable"], json!([]));
    }

    /// P108 (core's stricter rule since S19j, as on Windows): asked for by "Amber", a
    /// same-titled album by an artist whose name only holds hers ("Amber Lyre", as "Queen" and
    /// "Queen Latifah") is not "Arrived"; one by her group ("Amber & The Kites") still is.
    #[test]
    fn p108_an_album_by_a_longer_name_is_not_arrived_and_a_groups_album_is() {
        use nexus_core::requests::{LibraryAlbum, Snapshot};
        let scope = album_history_and_pending();
        let library = Snapshot {
            albums: [("Album 3", "Amber Lyre"), ("Album 2", "Amber & The Kites")].iter()
                .map(|(title, artist)| LibraryAlbum { id: format!("in-{title}"), title: (*title).into(), artist: (*artist).into(), cover: String::new() })
                .collect(),
            ..Snapshot::default()
        };
        let mut preview = Value::Null;
        let got = waiting(&backend(&scope, 1), &library, |early| preview = early).unwrap();
        TEST_POST.with(|slot| *slot.borrow_mut() = None);
        assert_eq!(titles(&preview["arrived"]), ["Album 2"]);
        assert_eq!(titles(&preview["pending"]), ["Album 3"]);
        assert_eq!(titles(&got["arrived"]), ["Album 2"]);
        assert_eq!(titles(&got["pending"])[0], "Album 3");
        assert!(!titles(&got["pending"]).contains(&"Album 2".to_string()));
    }

    #[test]
    fn p103_the_latest_request_keeps_its_place_when_download_details_arrive() {
        let scope = album_history_and_pending();
        let id = |n: u64| MusicBrainzId::new(&format!("5e1f0000-0000-4000-8000-{n:012}")).unwrap();
        let mut preview = Value::Null;
        let got = waiting(&backend(&scope, 1), &nexus_core::requests::Snapshot::default(), |early| preview = early).unwrap();
        assert_eq!(preview["pending"][0][0]["title"], "Album 3");
        assert_eq!(preview["pending"][0][1], "Amber • Asked");
        assert_eq!(preview["removable"], json!([]));
        TEST_POST.with(|slot| *slot.borrow_mut() = None);
        let rows = got["pending"].as_array().unwrap();
        assert_eq!(rows.iter().map(|r| r[0]["title"].as_str().unwrap()).collect::<Vec<_>>(), ["Album 3", "Album 2", "Album 1"]);
        assert_eq!(rows[0][1], "Amber • Downloading, 45%");
        assert_eq!(got["removable"], json!([format!("3/{}", id(3).as_str())]));
    }

    /// P96 fix 3: if reading a finished batch's lines fails, the error is returned so the phone
    /// retries on the next pass (keeping the entry on disk), and when the read succeeds the lines
    /// and missed hint appear. A Failed job still shows its sentence if batch_lines fails.
    #[test]
    fn p96_final_batch_lines_failure_retries_until_lines_and_missed_hint_arrive() {
        use nexus_core::nexus::account::{AccountId, Receipt, Reply, Stamp, StampTag};
        use nexus_core::nexus::proto::BackendId;
        use requests::{Answer, BatchAlbum, BatchLineProgress, BatchLineView, Call, Completed, OfferName};
        let backend_hex = "11".repeat(16);
        let backend_id = BackendId::from_hex(&backend_hex).unwrap();
        let mk_scope = || -> FeatureScope {
            serde_json::from_value(json!({"backend": backend_hex, "account": 7, "restore": 1, "life": 1})).unwrap()
        };
        let reply_for = move |answer: Answer| -> TransportReply {
            let body = requests::write_reply(&Reply::Done {
                result: answer,
                receipt: Receipt {
                    stamp: Stamp {
                        backend: backend_id,
                        restore: 1,
                        account: AccountId::new(7).unwrap(),
                        life: 1,
                        change: 1,
                        tag: StampTag::from_bytes([7; 32]),
                    },
                    music_login_count: 0,
                },
            }).unwrap();
            TransportReply { status: 200, body: body.bytes().to_vec() }
        };
        let line_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mode = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let line_calls_c = line_calls.clone();
        let mode_c = mode.clone();
        TEST_POST.with(|slot| {
            *slot.borrow_mut() = Some(Box::new(move |_, raw| {
                let msg = requests::read_call(raw).unwrap();
                match msg.call {
                    Call::After { .. } => {
                        let answer = if mode_c.load(std::sync::atomic::Ordering::SeqCst) == 0 {
                            Answer::Done { result: Completed::Batch }
                        } else {
                            Answer::Failed { reason: Refusal::LidarrUnavailable }
                        };
                        Ok(reply_for(answer))
                    }
                    Call::BatchLines { .. } => {
                        let n = line_calls_c.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                        if mode_c.load(std::sync::atomic::Ordering::SeqCst) == 2 {
                            Ok(reply_for(Answer::BatchLines { lines: vec![
                                BatchLineView { index: 0, placed: false, progress: BatchLineProgress::Waiting },
                                BatchLineView { index: 1, placed: false, progress: BatchLineProgress::NeedsResolution },
                            ], next: None }))
                        } else if mode_c.load(std::sync::atomic::Ordering::SeqCst) == 1 || n == 0 {
                            Err(TransportError::Unreachable)
                        } else {
                            Ok(reply_for(Answer::BatchLines {
                                lines: vec![
                                    BatchLineView { index: 0, placed: false, progress: BatchLineProgress::NotFound },
                                    BatchLineView {
                                        index: 1,
                                        placed: false,
                                        progress: BatchLineProgress::Done {
                                            album: BatchAlbum {
                                                offer: OfferName(MusicBrainzId::new("5e1f0000-0000-4000-8000-000000000101").unwrap()),
                                                title: "Glass Orchard".into(),
                                                artist: "Quillon Vane".into(),
                                            },
                                        },
                                    },
                                ],
                                next: None,
                            }))
                        }
                    }
                    other => panic!("unexpected call {other:?}"),
                }
            }));
        });
        let call_progress = || run(In::BatchProgress {
            scope: mk_scope(), operation: 1, job: JobId(std::num::NonZeroU64::new(7).unwrap()),
            kept: BTreeMap::new(), notes: BTreeMap::new(), live: false, waited: Default::default(),
        });
        // Pass 1: Done + batch_lines fails -> must return Err (retried, nothing deleted).
        let first = call_progress();
        assert!(matches!(first, Err(RequestError::Transport(TransportError::Unreachable))), "expected retryable error on failed final batch_lines, got {first:?}");
        assert_eq!(batch_error_json(first.unwrap_err())["temporary"], json!(true));
        // Pass 2: Done + batch_lines succeeds -> shows both lines and missed hint.
        let second = call_progress().expect("second pass succeeds");
        assert_eq!(second["working"], json!(false));
        assert!(second["notice"].as_str().unwrap().contains("The request batch has finished."));
        assert!(second["notice"].as_str().unwrap().ends_with("\nRequest the batch again to finish the songs that were missed."), "{}", second["notice"]);
        assert_eq!(second["rows"][0]["detail"], json!("Missed while this phone was away"));
        assert_eq!(second["rows"][1]["detail"], json!("On the list"));
        // Pass 3: Failed job + batch_lines fails -> keeps the Failed sentence without hanging forever.
        mode.store(1, std::sync::atomic::Ordering::SeqCst);
        let failed = call_progress().expect("Failed job still returns its sentence");
        assert_eq!(failed["working"], json!(false));
        assert_eq!(failed["notice"], json!(Refusal::LidarrUnavailable.app_sentence()));
        assert_eq!(failed["rows"], json!([]));
        // A failed batch can still have rows saved before its failure.
        mode.store(2, std::sync::atomic::Ordering::SeqCst);
        let ended = call_progress().unwrap();
        assert_eq!(ended["notice"], json!(Refusal::LidarrUnavailable.app_sentence()));
        for i in 0..2 {
            assert_eq!(ended["rows"][i]["detail"], "Batch failed");
            assert_eq!(ended["rows"][i]["needs_resolution"], false);
        }
        TEST_POST.with(|slot| *slot.borrow_mut() = None);
    }

    /// P98 (C83): every way a not-found line ends reads as core says for the phone, with the
    /// hint; a reply refused as late is kept as Accepted + missed (never a bare Late).
    #[test]
    fn p98_not_found_lines_read_from_what_was_kept_and_late_is_kept_as_older_builds_read() {
        use nexus_core::nexus::account::{AccountId, Receipt, Reply, Stamp, StampTag};
        use nexus_core::nexus::proto::BackendId;
        use requests::{Answer, BatchLineProgress, BatchLineView, Call, Completed};
        let backend_hex = "11".repeat(16);
        let backend_id = BackendId::from_hex(&backend_hex).unwrap();
        let scope = || json!({"backend": backend_hex, "account": 7, "restore": 1, "life": 1});
        let reply = move |answer: Answer| -> TransportReply {
            let stamp = Stamp { backend: backend_id, restore: 1, account: AccountId::new(7).unwrap(), life: 1, change: 1, tag: StampTag::from_bytes([7; 32]) };
            let body = requests::write_reply(&Reply::Done { result: answer, receipt: Receipt { stamp, music_login_count: 0 } }).unwrap();
            TransportReply { status: 200, body: body.bytes().to_vec() }
        };
        TEST_POST.with(|slot| *slot.borrow_mut() = Some(Box::new(move |_, raw| Ok(match requests::read_call(raw).unwrap().call {
            Call::After { .. } => reply(Answer::Done { result: Completed::Batch }),
            Call::BatchLines { .. } => reply(Answer::BatchLines {
                lines: (0..8).map(|index| BatchLineView { index, placed: false, progress: BatchLineProgress::NotFound }).collect(), next: None }),
            Call::ResolveBatchLine { index: 0, .. } => return Ok(TransportReply { status: 200, body: requests::write_reply(&Reply::Done {
                result: Answer::Refused { reason: Refusal::NotAllowed },
                receipt: Receipt { stamp: Stamp { backend: backend_id, restore: 1, account: AccountId::new(7).unwrap(), life: 1, change: 1,
                    tag: StampTag::from_bytes([7; 32]) }, music_login_count: 0 } }).unwrap().bytes().to_vec() }),
            other => panic!("unexpected call {other:?}"),
        }))));
        let job = JobId(std::num::NonZeroU64::new(7).unwrap());
        let progress = run(serde_json::from_value(json!({"step": "batch_progress", "scope": scope(), "operation": 1, "job": job,
            "kept": {"1": "Started", "2": "Accepted", "3": {"Ready": {"release": null, "sends": 2}}, "4": "Accepted", "5": "Late", "7": "Accepted"},
            "notes": {"1": {"cut_off": 1}, "4": {"cut_off": 0, "missed": true}, "6": {"failed": true}, "7": {"late": true}}})).unwrap()).unwrap();
        let words: Vec<_> = progress["rows"].as_array().unwrap().iter().map(|r| r["detail"].as_str().unwrap().to_owned()).collect();
        assert_eq!(words, [
            "Missed while this phone was away", // never looked up here
            "Missed while this phone was away", // cut off (even when once more was due)
            "Couldn't find a release",          // looked up, the answer taken
            "Look-up couldn't be confirmed",     // sent, never confirmed
            "Missed while this phone was away", // given up, or refused as late (kept Accepted + missed)
            "Missed while this phone was away", // a bare Late, as 0.9.15 kept it
            "Look-up failed",                    // P98b: its look-ups failed to the end
            "Looked up too late",                // P98b: refused as late with the page open all along
        ]);
        assert_eq!(progress["notice"], json!("The request batch has finished.\nRequest the batch again to finish the songs that are still missing."));
        let here = run(serde_json::from_value(json!({"step": "batch_progress", "scope": scope(), "operation": 1, "job": job,
            "waited": [0,1,2,3,4,5], "kept": {"1":"Started", "2":{"Ready":{"release": null, "sends":0}},
                "3":{"Ready":{"release": null, "sends":1}}, "4":"Accepted"}, "notes": {"5":{"failed":true}}
        })).unwrap()).unwrap();
        let details: Vec<_> = here["rows"].as_array().unwrap().iter().map(|r| r["detail"].as_str().unwrap()).collect();
        assert_eq!(&details[..6], &["Look-up didn't finish in time", "Look-up didn't finish in time", "The answer wasn't sent",
            "Look-up couldn't be confirmed", "Couldn't find a release", "Look-up failed"]);
        let late = run(serde_json::from_value(json!({"step": "batch_resolve", "scope": scope(), "operation": 1, "job": job, "index": 0,
            "release": null, "note": {"cut_off": 1}})).unwrap()).unwrap();
        assert_eq!(late, json!({"kept": "Accepted", "note": {"cut_off": 1, "missed": true}}));
        // P98b: how long this phone watched the line comes with it; core's bar (240 s) decides.
        let refused = |watched: u64| run(serde_json::from_value(json!({"step": "batch_resolve", "scope": scope(), "operation": 1, "job": job, "index": 0,
            "release": null, "note": null, "watched_secs": watched})).unwrap()).unwrap();
        assert_eq!(refused(requests::APP_BATCH_WATCHED_SECS - 1), json!({"kept": "Accepted", "note": {"cut_off": 0, "missed": true}}), "watched for less: missed");
        assert_eq!(refused(requests::APP_BATCH_WATCHED_SECS), json!({"kept": "Accepted", "note": {"cut_off": 0, "missed": false, "late": true}}));
        TEST_POST.with(|slot| *slot.borrow_mut() = None);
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
    history_rows(client.asked_history(), library)
}

/// The same with one try: for a search, whose "requested" marks are not worth waiting for
/// the server's turn (Windows' `asked_history_once`).
pub(crate) fn asked_history_once(
    client: &BackendLidarr<'_>, library: &dyn nexus_core::requests::Library,
) -> Result<Vec<nexus_core::asked::Asked>, RequestError> {
    history_rows(client.asked_history_once(), library)
}

fn history_rows(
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
    client: &BackendLidarr<'_>, library: &dyn nexus_core::requests::Library, publish: impl FnOnce(Value),
) -> Result<Value, String> {
    let history = asked_history(client, library).map_err(|error| error.to_string())?;
    // The first drawing: what is in the library has arrived whatever Lidarr's answer will say
    // (core's rule), so it goes out with the whole history, before Lidarr is read.
    if !history.is_empty() {
        publish(waiting_view(history.clone(), Vec::new(), String::new())?);
    }
    let (pending, words) = match client.pending_rows() {
        Ok(rows) => (rows, String::new()),
        Err(reason) => (Vec::new(), reason.to_string()),
    };
    waiting_view(history, pending, words)
}

fn waiting_view(
    history: Vec<nexus_core::asked::Asked>, pending: Vec<requests::PendingView>, words: String,
) -> Result<Value, String> {
    // Core's rule, the same as the Windows app's: an album in the library has arrived, whatever
    // Lidarr still lists of it, and is not a row. The rows are the history's, newest first, with
    // Lidarr's words where it has the album, then what Lidarr is getting that was not asked for.
    let mut waiting = nexus_core::requests::Waiting::default();
    waiting.arrived = nexus_core::requests::arrived(&history).map(|row| (row.clone(), row.artist.clone())).collect();
    let rows = nexus_core::requests::asked_rows(&history, &pending);
    let removable: Vec<_> = rows.iter().filter_map(|row| match row {
        nexus_core::requests::AskedRow::Coming(row) if row.removable => Some(format!("{}/{}", row.id.get(), row.album.as_str())),
        _ => None,
    }).collect();
    for row in rows {
        match row {
            nexus_core::requests::AskedRow::Asked(row) => {
                let line = format!("{} • Asked", row.artist);
                waiting.pending.push((nexus_core::lidarr::Pending {
                    album: row.album, title: row.title, artist: row.artist, ..Default::default()
                }, line));
            }
            nexus_core::requests::AskedRow::Coming(row) => {
                let progress = row.progress.map_or_else(|| "Being looked for".to_string(), |percent| format!("Downloading, {percent}%"));
                let line = format!("{} • {progress}", row.artist);
                waiting.pending.push((row.into(), line));
            }
        }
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
