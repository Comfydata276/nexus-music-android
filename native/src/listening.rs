//! Android projection of checked listening replies, the shared LBQ `ReadQueue` owner registry,
//! and the shared one-action deletion.
use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};

use chrono::{DateTime, FixedOffset};
use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use nexus_core::nexus::account::{self, AccountId, NotAllowed, Password, Refusal, Reply, RequestId, Stamp};
use nexus_core::nexus::client::{Client, words as account_words};
use nexus_core::nexus::events::{
    self, HistoryDeleteError, HistoryDeletion, StatsPage, StatsRequest, habits, lookback,
    read_queue::{Access, Call, Data, Effects, Page, ReadQueue, Status, Version, Wake, Want},
    stats,
};
use nexus_core::nexus::proto::BackendId;
use nexus_core::nexus::requests::TransportError;

use crate::call_private;
use crate::client::{AppScopeWire, FeatureScope, MachineSnapshot, with_machine_access};

// ---- One-action history deletion (`Core.nexusListening`, kept separate from reads) ----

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

#[derive(Deserialize, Clone, Copy, Debug)]
pub(crate) struct OverviewSpan {
    pub(crate) from_ms: u64,
    pub(crate) before_ms: u64,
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
                        "change": receipt.stamp.change, "first_ms": result.first_ms, "starts": result.starts,
                        "figures": result.figures().into_iter().map(|(first, second)| json!({"first": first, "second": second})).collect::<Vec<_>>(),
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

// ---- Shared LBQ `ReadQueue` owner registry (`Core.nexusStats` + `stats_write`) ----

#[derive(Deserialize, Clone, Debug)]
pub(crate) struct LiveRoute {
    pub(crate) page: String,
    #[serde(default)]
    pub(crate) period: Option<usize>,
    pub(crate) utc_ms: i64,
    pub(crate) offset_min: i32,
    #[serde(default)]
    pub(crate) span: Option<OverviewSpan>,
}

#[derive(Deserialize, Clone, Debug)]
pub(crate) struct StatsWriteIn {
    pub(crate) request: u64,
    pub(crate) ask: u64,
    pub(crate) at_ms: u64,
    pub(crate) owner: u64,
    pub(crate) source: u64,
    pub(crate) generation: u64,
    pub(crate) call: u64,
    pub(crate) attempt: u64,
    pub(crate) now_ms: u64,
    #[serde(default)]
    pub(crate) live: Option<LiveRoute>,
    #[serde(default)]
    pub(crate) published_scope: Option<AppScopeWire>,
    #[serde(default)]
    pub(crate) check_published: bool,
}

#[derive(Deserialize)]
struct ArtistIn {
    id: String,
    name: String,
}

#[derive(Deserialize)]
struct AlbumIn {
    id: String,
    title: String,
    artist: String,
}

#[derive(Deserialize)]
struct PlaylistIn {
    id: String,
    name: String,
}

#[derive(Deserialize)]
#[serde(tag = "step", rename_all = "snake_case")]
enum StatsStep {
    Words,
    Span { period: usize, local_ms: i64 },
    Filters { first_local_ms: Option<u64>, local_ms: i64 },
    BlockedStatus {
        machine: u64,
        #[serde(default)]
        signed_in: bool,
        #[serde(default)]
        offline_here: bool,
    },
    Attach {
        machine: u64,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
    },
    Prefetch {
        machine: u64,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: LiveRoute,
    },
    RetirePrefetch {
        owner: u64,
        source: u64,
    },
    Want {
        machine: u64,
        owner: u64,
        source: u64,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    Hide {
        owner: u64,
        source: u64,
    },
    Restore {
        machine: u64,
        owner: u64,
        source: u64,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    Boundary {
        machine: u64,
        owner: u64,
        source: u64,
        generation: u64,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    Refresh {
        machine: u64,
        owner: u64,
        source: u64,
        generation: u64,
        #[serde(default)]
        force: bool,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    Reset {
        owner: u64,
        source: u64,
    },
    Close {
        owner: u64,
        source: u64,
    },
    Admit {
        machine: u64,
        owner: u64,
        source: u64,
        generation: u64,
        call: u64,
        attempt: u64,
        now_ms: u64,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    NoRoom {
        machine: u64,
        owner: u64,
        source: u64,
        generation: u64,
        call: u64,
        attempt: u64,
        now_ms: u64,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    DriverDone {
        machine: u64,
        owner: u64,
        source: u64,
        generation: u64,
        call: u64,
        attempt: u64,
        now_ms: u64,
        #[serde(default)]
        status: Option<u16>,
        #[serde(default)]
        body: Option<String>,
        #[serde(default)]
        transport: Option<String>,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    TransportEnded {
        machine: u64,
        ask: u64,
        owner: u64,
        source: u64,
        generation: u64,
        call: u64,
        attempt: u64,
        now_ms: u64,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    Installable {
        owner: u64,
        token: u64,
        due_ms: u64,
    },
    Timer {
        machine: u64,
        owner: u64,
        source: u64,
        token: u64,
        now_ms: u64,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    Candidates {
        owner: u64,
        source: u64,
        revision: u64,
    },
    Project {
        machine: u64,
        owner: u64,
        source: u64,
        generation: u64,
        sequence: u64,
        revision: u64,
        #[serde(default)]
        browse: u64,
        #[serde(default)]
        artists: Vec<ArtistIn>,
        #[serde(default)]
        albums: Vec<AlbumIn>,
        #[serde(default)]
        playlists: Vec<PlaylistIn>,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    ProjectionFilters {
        machine: u64,
        owner: u64,
        source: u64,
        generation: u64,
        sequence: u64,
        revision: u64,
        #[serde(default)]
        browse: u64,
        first_ms: Option<u64>,
        first_local_ms: Option<u64>,
        #[serde(default)]
        offline_here: bool,
        #[serde(default)]
        published_scope: Option<AppScopeWire>,
        #[serde(default)]
        check_published: bool,
        live: Option<LiveRoute>,
    },
    Current(ProjectionCheck),
    Month {
        #[serde(flatten)]
        check: ProjectionCheck,
        token: String,
    },
}

#[derive(Deserialize)]
struct ProjectionCheck {
    machine: u64,
    owner: u64,
    source: u64,
    generation: u64,
    sequence: u64,
    revision: u64,
    #[serde(default)]
    browse: u64,
    #[serde(default)]
    offline_here: bool,
    #[serde(default)]
    published_scope: Option<AppScopeWire>,
    #[serde(default)]
    check_published: bool,
    live: Option<LiveRoute>,
}

struct MonthLinks {
    version: Version,
    revision: u64,
    browse: u64,
    tokens: Vec<String>,
}

struct RetainedAttempt {
    call: Call,
    granted_ask: Option<u64>,
    withdrawn: bool,
    driver_finished: bool,
    wire_finished: bool,
}

impl RetainedAttempt {
    fn is_drained(&self) -> bool {
        self.driver_finished && (self.granted_ask.is_none() || self.wire_finished)
    }
}

#[derive(Clone, Debug)]
struct AcceptedCalendar {
    today: lookback::LocalDate,
    offset_min: i32,
    page: &'static str,
    period: Option<usize>,
    span: Option<stats::Span>,
    query: Option<lookback::Query>,
}

#[derive(Default)]
struct OwnerState {
    queue: ReadQueue,
    active_source: Option<u64>,
    /// False immediately after `attach`: the first visible `want` invokes `restore`.
    attached_once: bool,
    /// True once any visible route event occurred; blocks delayed non-visible prefetch.
    saw_route_event: bool,
    /// Active non-visible prefetch source & call ID, cancelled immediately when a visible route opens.
    prefetch_source: Option<u64>,
    prefetch_call_id: Option<u64>,
    hidden: bool,
    closed: bool,
    version: Version,
    candidates_rev: u64,
    // Local to one visible read. A newer first-song or library projection can be in
    // progress while the user is still looking at the previously published links.
    browse: u64,
    month: Option<String>,
    projected: Option<MonthLinks>,
    displayed: Option<MonthLinks>,
    calendar: Option<AcceptedCalendar>,
    attempts: HashMap<(u64, u64), RetainedAttempt>,
    active_timer: Option<u64>,
    log_gate: lookback::LookbackLogGate,
}

impl OwnerState {
    fn reset_browse(&mut self) {
        self.browse = 0;
        self.month = None;
        self.projected = None;
        self.displayed = None;
    }

    fn sync_calendar(&mut self, sample: Option<&ParsedLive>) {
        // Every change to the full Want, including scope, day or offset, starts a
        // generation. A late worker's sample must never replace its calendar.
        if self.version.generation != self.queue.generation() || self.queue.selected().is_none() {
            self.calendar = None;
            self.reset_browse();
        }
        let Some(want) = self.queue.selected() else { return };
        let Some(parsed) = sample.filter(|s| s.want == Some(want)) else { return };
        let (page, period, span, query) = match want.page() {
            Page::Stats { period, span, query } => ("stats", Some(period), Some(span), query),
            Page::December(query) => ("december", None, None, Some(query)),
        };
        self.calendar = Some(AcceptedCalendar {
            today: parsed.today, offset_min: parsed.offset_min, page, period, span, query,
        });
    }

    fn show(&self) -> Option<Value> {
        let (status, _) = self.queue.view(self.version)?;
        Some(json!({
            "kind": "show",
            "generation": self.version.generation,
            "sequence": self.version.sequence,
            "browse": self.browse,
            "status": status_name(status),
        }))
    }

    fn is_drained(&self) -> bool {
        self.closed
            && self.active_source.is_none()
            && self.prefetch_source.is_none()
            && self.attempts.is_empty()
            && self.active_timer.is_none()
    }
}

struct Owner {
    id: u64,
    account: (BackendId, AccountId),
    state: Mutex<OwnerState>,
}

struct Registry {
    next_owner: u64,
    next_source: u64,
    by_id: HashMap<u64, Arc<Owner>>,
    by_account: HashMap<(BackendId, AccountId), u64>,
}

impl Default for Registry {
    fn default() -> Self {
        Self { next_owner: 1, next_source: 1, by_id: HashMap::new(), by_account: HashMap::new() }
    }
}

impl Registry {
    fn alloc_owner(&mut self) -> Result<u64, String> {
        let id = self.next_owner;
        self.next_owner = id.checked_add(1).ok_or_else(|| "stats owner counter exhausted".to_string())?;
        Ok(id)
    }

    fn alloc_source(&mut self) -> Result<u64, String> {
        let id = self.next_source;
        self.next_source = id.checked_add(1).ok_or_else(|| "stats source counter exhausted".to_string())?;
        Ok(id)
    }

    fn get_or_create(&mut self, account: (BackendId, AccountId)) -> Result<Arc<Owner>, String> {
        if let Some(&id) = self.by_account.get(&account) {
            if let Some(owner) = self.by_id.get(&id) {
                return Ok(owner.clone());
            }
        }
        let id = self.alloc_owner()?;
        let owner = Arc::new(Owner { id, account, state: Mutex::new(OwnerState::default()) });
        self.by_id.insert(id, owner.clone());
        self.by_account.insert(account, id);
        Ok(owner)
    }

    fn lookup(&self, id: u64) -> Option<Arc<Owner>> {
        self.by_id.get(&id).cloned()
    }

    fn maybe_reap(&mut self, owner: &Arc<Owner>, drained: bool) {
        if !drained {
            return;
        }
        if self.by_account.get(&owner.account) == Some(&owner.id) {
            self.by_account.remove(&owner.account);
        }
        self.by_id.remove(&owner.id);
    }
}

fn registry() -> &'static Mutex<Registry> {
    static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();
    REGISTRY.get_or_init(|| Mutex::new(Registry::default()))
}

struct ParsedLive {
    now: DateTime<FixedOffset>,
    today: lookback::LocalDate,
    offset_min: i32,
    want: Option<Want>,
}

/// Validates a `LiveRoute` sample and computes `Option<Want>` against `access` and `account`.
/// Returns `Err(())` only if the sample itself is malformed (invalid offset/date/period/span).
fn resolve_live(
    account: (BackendId, AccountId),
    access: Option<Access>,
    live: Option<&LiveRoute>,
) -> Result<Option<ParsedLive>, ()> {
    let Some(live) = live else { return Ok(None) };
    if !(-840..=840).contains(&live.offset_min) {
        return Err(());
    }
    let offset = FixedOffset::east_opt(live.offset_min * 60).ok_or(())?;
    let utc = DateTime::from_timestamp_millis(live.utc_ms).ok_or(())?;
    let now = utc.with_timezone(&offset);
    let today = lookback::LocalDate::new(now.date_naive()).ok_or(())?;
    let matching_access = access.filter(|a| (a.session.scope.backend, a.session.scope.account) == account);
    let want = match live.page.as_str() {
        "stats" => {
            let period = live.period.ok_or(())?;
            if !(period <= 6 || (1000..=9999).contains(&period)) {
                return Err(());
            }
            let span = live.span.ok_or(())?;
            if span.from_ms >= span.before_ms || span.before_ms > events::TIME_MAX_MS + 1 {
                return Err(());
            }
            let core_span = stats::Span { from_ms: span.from_ms, before_ms: span.before_ms };
            matching_access.and_then(|a| a.stats(period, &now, core_span))
        }
        "december" => {
            // December entry rules arrive in S7A/S7b; reserve the page tag cleanly without inventing policy.
            None
        }
        _ => return Err(()),
    };
    Ok(Some(ParsedLive { now, today, offset_min: live.offset_min, want }))
}

fn status_name(status: Status) -> &'static str {
    match status {
        Status::Cleared => "cleared",
        Status::Loading => "loading",
        Status::Partial => "partial",
        Status::Ready => "ready",
        Status::RetryNextTick => "retry_next_tick",
        Status::Error(_) => "error",
    }
}

fn status_words(status: Status) -> Option<&'static str> {
    match status {
        Status::Cleared => None,
        Status::Loading => Some(stats::CHECKING),
        Status::Partial | Status::Ready | Status::RetryNextTick => None,
        Status::Error(words) => Some(words),
    }
}

fn blocked_status_words(snap: &MachineSnapshot, signed_in: bool, offline_here: bool) -> Option<&'static str> {
    match snap.session {
        None if signed_in => Some(stats::UNREACHABLE),
        None => Some(stats::SIGN_IN),
        Some(s) if offline_here || s.offline => Some(stats::OFFLINE),
        Some(s) if !s.verified && s.checking => Some(stats::CHECKING),
        Some(s) if !s.verified => Some(stats::UNREACHABLE),
        Some(_) if snap.held => Some(account_words::HELD_STATS),
        Some(_) if !snap.overview => Some(stats::UPDATE_SERVER),
        Some(_) => None,
    }
}

fn collect_effects(
    state: &mut OwnerState,
    effects: Effects,
    sample: Option<&ParsedLive>,
    fresh: Option<Want>,
    now_ms: u64,
    extra_revokes: &[u64],
) -> Vec<Value> {
    let mut out = Vec::new();
    for &call_id in extra_revokes {
        out.push(json!({"kind": "revoke", "call": call_id}));
    }
    collect_effects_into(state, effects, sample, fresh, now_ms, &mut out);
    out
}

fn collect_effects_into(
    state: &mut OwnerState,
    effects: Effects,
    sample: Option<&ParsedLive>,
    fresh: Option<Want>,
    now_ms: u64,
    out: &mut Vec<Value>,
) {
    state.sync_calendar(sample);
    if let Some(token) = effects.cancel_timer {
        if state.active_timer == Some(token) {
            state.active_timer = None;
        }
        out.push(json!({"kind": "cancel_timer", "token": token}));
    }
    if let Some(call_id) = effects.revoke {
        for attempt in state.attempts.values_mut() {
            if attempt.call.id() == call_id {
                attempt.withdrawn = true;
            }
        }
        out.push(json!({"kind": "revoke", "call": call_id}));
    }
    if let Some(wake) = effects.wait {
        if state.queue.installable(wake) {
            state.active_timer = Some(wake.token);
            out.push(json!({"kind": "wait", "token": wake.token, "due_ms": wake.due_ms}));
        }
    }
    if let Some(version) = effects.show {
        state.version = version;
        out.extend(state.show());
    }
    if let Some((rule, reason)) = effects.failure {
        if state.log_gate.should_log(rule, &reason) {
            let kind = match rule {
                lookback::CountRule::AllStarts => "all_starts",
                lookback::CountRule::Heard30s => "heard_30s",
            };
            out.push(json!({"kind": "failure", "rule": kind, "reason": reason}));
        }
    }
    if let Some(call) = effects.prepare {
        match call.post() {
            Ok((path, body, limit)) => {
                if let Ok(body_str) = std::str::from_utf8(body.bytes()) {
                    state.attempts.insert((call.id(), call.attempt()), RetainedAttempt {
                        call,
                        granted_ask: None,
                        withdrawn: false,
                        driver_finished: false,
                        wire_finished: false,
                    });
                    if state.prefetch_source.is_some() && state.active_source.is_none() {
                        state.prefetch_call_id = Some(call.id());
                    }
                    out.push(json!({
                        "kind": "prepare",
                        "generation": call.generation(),
                        "call": call.id(),
                        "attempt": call.attempt(),
                        "scope": call.scope(),
                        "path": path,
                        "body": body_str,
                        "limit": limit,
                    }));
                } else {
                    let settled = state.queue.driver_done(call.decode(Err(TransportError::Stopped)), fresh, now_ms);
                    collect_effects_into(state, settled, sample, fresh, now_ms, out);
                }
            }
            Err(_) => {
                let settled = state.queue.driver_done(call.decode(Err(TransportError::Stopped)), fresh, now_ms);
                collect_effects_into(state, settled, sample, fresh, now_ms, out);
            }
        }
    }
}

fn active_response_source(state: &OwnerState, fallback: u64) -> u64 {
    state.active_source.or(state.prefetch_source).unwrap_or(fallback)
}

fn envelope(owner: u64, source: u64, generation: u64, effects: Vec<Value>) -> Value {
    json!({
        "owner": owner,
        "source": source,
        "generation": generation,
        "effects": effects,
    })
}

fn envelope_allowed(owner: u64, source: u64, generation: u64, allowed: bool, effects: Vec<Value>) -> Value {
    json!({
        "owner": owner,
        "source": source,
        "generation": generation,
        "allowed": allowed,
        "effects": effects,
    })
}

#[derive(Serialize)]
struct ChipOut {
    period: usize,
    label: String,
    selected: bool,
}

fn stats_chips(period: usize) -> Vec<ChipOut> {
    let selected_chip = period.min(stats::ALL);
    stats::PERIODS.iter().enumerate().map(|(index, &label)| ChipOut {
        period: index,
        label: label.to_owned(),
        selected: index == selected_chip,
    }).collect()
}

fn stats_filter_chips(period: usize, first_local_ms: Option<u64>, now: &DateTime<FixedOffset>) -> Vec<ChipOut> {
    let wall_now = DateTime::from_timestamp_millis(
        now.naive_local().and_utc().timestamp_millis(),
    ).unwrap_or_else(|| now.to_utc());
    let mut rows = stats::filters(first_local_ms, &wall_now);
    // Preserve a selected calendar year even before the full first_ms list arrives.
    if period >= 1000 && !rows.iter().any(|(_, p)| *p == period) {
        rows.push((period.to_string(), period));
    }
    rows.into_iter().map(|(label, p)| ChipOut {
        period: p,
        label,
        selected: p == period,
    }).collect()
}

fn range_json(cal: Option<&AcceptedCalendar>) -> Value {
    let Some(cal) = cal else { return Value::Null };
    json!({
        "day": cal.today.to_string(),
        "offset_min": cal.offset_min,
        "span": cal.span,
        "query": cal.query,
    })
}

/// Combined native write guard called from `Core.nexusCall` under lock order
/// `machines() -> registered_stats() -> owner`.
pub(crate) fn stats_write_locked(
    client: &mut Client,
    registered_and_online: bool,
    sw: StatsWriteIn,
    access: Option<Access>,
) -> Value {
    let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(sw.owner) else {
        return json!({
            "owner": sw.owner, "source": sw.source, "generation": 0,
            "allowed": false, "withdraw": true, "effects": [],
        });
    };
    let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
    let parsed = resolve_live(owner.account, access, sw.live.as_ref());
    let (sample, fresh) = match &parsed {
        Ok(Some(p)) => (Some(p), p.want),
        Ok(None) | Err(()) => (None, None),
    };
    let Some(call) = state.attempts.get(&(sw.call, sw.attempt)).map(|a| a.call) else {
        let effects = if parsed.is_err() && state.active_source == Some(sw.source) {
            let next = state.queue.generation() + 1;
            let eff = state.queue.select(next, None);
            collect_effects(&mut state, eff, None, None, sw.now_ms, &[])
        } else {
            Vec::new()
        };
        let generation = state.queue.generation();
        let src = active_response_source(&state, sw.source);
        return json!({
            "owner": owner.id, "source": src, "generation": generation,
            "allowed": false, "withdraw": true, "effects": effects,
        });
    };
    let already_withdrawn = state.attempts.get(&(sw.call, sw.attempt)).is_some_and(|a| a.withdrawn);
    let already_granted = state.attempts.get(&(sw.call, sw.attempt)).is_some_and(|a| a.granted_ask.is_some());

    if already_withdrawn || already_granted || !registered_and_online || !client.app_call_waiting(sw.request) {
        // Normal gate denied: still process any live boundary change before returning.
        let eff = state.queue.boundary(call.generation(), fresh);
        let effects = collect_effects(&mut state, eff, sample, fresh, sw.now_ms, &[]);
        let generation = state.queue.generation();
        let src = active_response_source(&state, sw.source);
        return json!({
            "owner": owner.id, "source": src, "generation": generation,
            "allowed": false,
            "withdraw": already_withdrawn || !registered_and_online,
            "effects": effects,
        });
    }

    // Step 1: non-claiming queue admission check (evaluates live boundary & room timeout).
    let admit = state.queue.admit(call, fresh, sw.now_ms);
    let mut effects = Vec::new();
    collect_effects_into(&mut state, admit.effects, sample, fresh, sw.now_ms, &mut effects);
    if !admit.allowed {
        if let Some(a) = state.attempts.get_mut(&(sw.call, sw.attempt)) {
            a.withdrawn = true;
        }
        let generation = state.queue.generation();
        let src = active_response_source(&state, sw.source);
        return json!({
            "owner": owner.id, "source": src, "generation": generation,
            "allowed": false, "withdraw": true, "effects": effects,
        });
    }

    // Step 2: run the usual consuming `grant_ask` ONCE under the same locks.
    if !client.grant_ask(sw.ask, sw.at_ms) {
        // Ordinary core/epoch denial: do NOT mark withdrawn so core can re-hold the request.
        let generation = state.queue.generation();
        let src = active_response_source(&state, sw.source);
        return json!({
            "owner": owner.id, "source": src, "generation": generation,
            "allowed": false, "withdraw": false, "effects": effects,
        });
    }

    // Step 3: final one-use `claim` under the same locks; record the granted ask identity.
    let claim = state.queue.claim(call, fresh);
    collect_effects_into(&mut state, claim.effects, sample, fresh, sw.now_ms, &mut effects);
    if claim.allowed {
        if let Some(a) = state.attempts.get_mut(&(sw.call, sw.attempt)) {
            a.granted_ask = Some(sw.ask);
        }
    } else if let Some(a) = state.attempts.get_mut(&(sw.call, sw.attempt)) {
        a.withdrawn = true;
    }
    let generation = state.queue.generation();
    let src = active_response_source(&state, sw.source);
    json!({
        "owner": owner.id,
        "source": src,
        "generation": generation,
        "allowed": claim.allowed,
        "withdraw": !claim.allowed,
        "effects": effects,
    })
}

pub(crate) fn stats_write_missing_machine(sw: StatsWriteIn) -> Value {
    let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(sw.owner) else {
        return json!({
            "owner": sw.owner, "source": sw.source, "generation": 0,
            "allowed": false, "withdraw": true, "effects": [],
        });
    };
    let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
    let effects = if let Some(call) = state.attempts.get(&(sw.call, sw.attempt)).map(|a| a.call) {
        let eff = state.queue.boundary(call.generation(), None);
        collect_effects(&mut state, eff, None, None, sw.now_ms, &[])
    } else {
        Vec::new()
    };
    let generation = state.queue.generation();
    let src = active_response_source(&state, sw.source);
    json!({
        "owner": owner.id, "source": src, "generation": generation,
        "allowed": false, "withdraw": true, "effects": effects,
    })
}

fn maybe_reap_owner(owner: &Arc<Owner>, drained: bool) {
    if drained {
        registry().lock().unwrap_or_else(|e| e.into_inner()).maybe_reap(owner, true);
    }
}

pub(crate) fn stats_step_json(input: Value) -> Result<Value, String> {
    let given: StatsStep = serde_json::from_value(input).map_err(|_| "unsupported stats step".to_string())?;
    match given {
        StatsStep::Words => Ok(json!({
            "title": stats::TITLE, "periods": stats::PERIODS, "all": stats::ALL,
            "empty": (0..=stats::ALL + 1).map(stats::empty).collect::<Vec<_>>(),
            "groups": [stats::TOP_SONGS_TITLE, stats::TOP_ARTISTS_TITLE, stats::TOP_ALBUMS_TITLE, stats::TOP_PLAYLISTS_TITLE],
            "top_genres": stats::TOP_GENRES_TITLE,
            "unnamed_playlist": stats::UNNAMED_PLAYLIST, "update_server": stats::UPDATE_SERVER,
            "checking": stats::CHECKING, "unreachable": stats::UNREACHABLE, "offline": stats::OFFLINE,
            "sign_in": stats::SIGN_IN, "unavailable": stats::UNAVAILABLE, "refresh": stats::REFRESH,
            "delete_history": stats::DELETE_HISTORY, "deleted": stats::DELETED,
            "about": stats::ABOUT, "about_with_first_song": stats::ABOUT_WITH_FIRST_SONG,
            "recording_copies": stats::RECORDING_COPIES.replace("from Your stats", "in Settings under Account")
        })),
        StatsStep::Span { period, local_ms } => {
            let now = DateTime::from_timestamp_millis(local_ms).ok_or(stats::UNAVAILABLE)?;
            let span = stats::span(period, &now);
            Ok(json!({"span": span, "unbounded": span.from_ms == 0 && span.before_ms == events::TIME_MAX_MS + 1}))
        }
        StatsStep::Filters { first_local_ms, local_ms } => {
            let now = DateTime::from_timestamp_millis(local_ms).ok_or(stats::UNAVAILABLE)?;
            Ok(json!(stats::filters(first_local_ms, &now).into_iter().map(|(first, second)| json!({"first": first, "second": second})).collect::<Vec<_>>()))
        }
        StatsStep::BlockedStatus { machine, signed_in, offline_here } => {
            Ok(with_machine_access(machine, offline_here, None, false, |snap| {
                json!({"words": blocked_status_words(&snap, signed_in, offline_here)})
            }))
        }
        StatsStep::Attach { machine, offline_here, published_scope, check_published } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(account) = snap.account else {
                    return Ok(envelope(0, 0, 0, Vec::new()));
                };
                let mut reg = registry().lock().unwrap_or_else(|e| e.into_inner());
                let owner = reg.get_or_create(account)?;
                let source = reg.alloc_source()?;
                drop(reg);
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                state.reset_browse();
                state.active_source = Some(source);
                state.attached_once = false;
                state.saw_route_event = true;
                state.closed = false;
                state.prefetch_source = None;
                // Revoke any in-flight start-up prefetch immediately (even if already granted on
                // the wire) so a slow prefetch can never hold up a visible open/tap.
                let extra_revokes: Vec<u64> = state.prefetch_call_id.take().into_iter().collect();
                let mut effects = Vec::new();
                for &call_id in &extra_revokes {
                    for attempt in state.attempts.values_mut() {
                        if attempt.call.id() == call_id {
                            attempt.withdrawn = true;
                        }
                    }
                    effects.push(json!({"kind": "revoke", "call": call_id}));
                }
                let generation = state.queue.generation();
                let candidates_rev = state.candidates_rev;
                Ok(json!({
                    "owner": owner.id,
                    "source": source,
                    "generation": generation,
                    "candidates_rev": candidates_rev,
                    "effects": effects,
                }))
            })
        }
        StatsStep::Prefetch { machine, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(account) = snap.account else {
                    return Ok(envelope_allowed(0, 0, 0, false, Vec::new()));
                };
                // Prefetch is strictly for ordinary Today (period 0) only.
                if live.page != "stats" || live.period != Some(0) {
                    return Ok(envelope_allowed(0, 0, 0, false, Vec::new()));
                }
                let Ok(Some(parsed)) = resolve_live(account, snap.access, Some(&live)) else {
                    return Ok(envelope_allowed(0, 0, 0, false, Vec::new()));
                };
                if parsed.want.is_none() {
                    return Ok(envelope_allowed(0, 0, 0, false, Vec::new()));
                }
                let mut reg = registry().lock().unwrap_or_else(|e| e.into_inner());
                let owner = reg.get_or_create(account)?;
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                // Never disturb a hidden owner, an active visible source, or any owner that has
                // already seen a route event; refuse delayed prefetch cleanly.
                if state.saw_route_event || state.hidden || state.active_source.is_some()
                    || state.queue.selected().is_some() || state.prefetch_source.is_some()
                {
                    let current_gen = state.queue.generation();
                    let src = active_response_source(&state, 0);
                    return Ok(envelope_allowed(owner.id, src, current_gen, false, Vec::new()));
                }
                let source = reg.alloc_source()?;
                drop(reg);
                state.prefetch_source = Some(source);
                state.closed = false;
                let next = state.queue.generation() + 1;
                let eff = state.queue.select(next, parsed.want);
                let effects = collect_effects(&mut state, eff, Some(&parsed), parsed.want, 0, &[]);
                let current_gen = state.queue.generation();
                Ok(envelope_allowed(owner.id, source, current_gen, true, effects))
            })
        }
        StatsStep::RetirePrefetch { owner: owner_id, source } => {
            let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                return Ok(envelope(owner_id, source, 0, Vec::new()));
            };
            let (current_gen, effects, drained) = {
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                // Source-checked: only retire when this exact prefetch source owns the slot and
                // no visible route is attached. Never set saw_route_event or hidden so a later
                // foreground sign-in on the same account can still run its warm-up prefetch.
                if state.active_source.is_some() || state.prefetch_source != Some(source) {
                    let current_gen = state.queue.generation();
                    return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
                }
                state.prefetch_source = None;
                state.closed = true;
                let extra_revokes: Vec<u64> = state.prefetch_call_id.take().into_iter().collect();
                let next = state.queue.generation() + 1;
                let eff = state.queue.select(next, None);
                let effects = collect_effects(&mut state, eff, None, None, 0, &extra_revokes);
                (state.queue.generation(), effects, state.is_drained())
            };
            maybe_reap_owner(&owner, drained);
            Ok(envelope(owner.id, source, current_gen, effects))
        }
        StatsStep::Want { machine, owner: owner_id, source, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(envelope(owner_id, source, 0, Vec::new()));
                };
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                if state.active_source != Some(source) {
                    let current_gen = state.queue.generation();
                    return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
                }
                state.saw_route_event = true;
                let extra_revokes: Vec<u64> = state.prefetch_call_id.take().into_iter().collect();
                let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                let (sample, fresh) = match &parsed {
                    Ok(Some(p)) => (Some(p), p.want),
                    Ok(None) | Err(()) => (None, None),
                };
                let next = state.queue.generation() + 1;
                let eff = if !state.attached_once || state.hidden {
                    state.attached_once = true;
                    state.hidden = false;
                    state.queue.restore(next, fresh)
                } else {
                    state.queue.select(next, fresh)
                };
                let effects = collect_effects(&mut state, eff, sample, fresh, 0, &extra_revokes);
                let current_gen = state.queue.generation();
                Ok(envelope(owner.id, source, current_gen, effects))
            })
        }
        StatsStep::Restore { machine, owner: owner_id, source, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(envelope(owner_id, source, 0, Vec::new()));
                };
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                if state.active_source != Some(source) {
                    let current_gen = state.queue.generation();
                    return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
                }
                state.saw_route_event = true;
                state.attached_once = true;
                state.hidden = false;
                let extra_revokes: Vec<u64> = state.prefetch_call_id.take().into_iter().collect();
                let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                let (sample, fresh) = match &parsed {
                    Ok(Some(p)) => (Some(p), p.want),
                    Ok(None) | Err(()) => (None, None),
                };
                let next = state.queue.generation() + 1;
                let eff = state.queue.restore(next, fresh);
                let effects = collect_effects(&mut state, eff, sample, fresh, 0, &extra_revokes);
                let current_gen = state.queue.generation();
                Ok(envelope(owner.id, source, current_gen, effects))
            })
        }
        StatsStep::Hide { owner: owner_id, source } => {
            let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                return Ok(envelope(owner_id, source, 0, Vec::new()));
            };
            let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
            if state.active_source != Some(source) {
                let current_gen = state.queue.generation();
                return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
            }
            state.saw_route_event = true;
            state.hidden = true;
            let next = state.queue.generation() + 1;
            let eff = state.queue.hide(next);
            let effects = collect_effects(&mut state, eff, None, None, 0, &[]);
            let current_gen = state.queue.generation();
            Ok(envelope(owner.id, source, current_gen, effects))
        }
        StatsStep::Boundary { machine, owner: owner_id, source, generation, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(envelope(owner_id, source, 0, Vec::new()));
                };
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                if state.active_source != Some(source) || state.hidden {
                    let current_gen = state.queue.generation();
                    return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
                }
                let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                let (sample, fresh) = match &parsed {
                    Ok(Some(p)) => (Some(p), p.want),
                    Ok(None) | Err(()) => (None, None),
                };
                let eff = if state.queue.selected().is_none() && fresh.is_some() && generation == state.queue.generation() {
                    let next = state.queue.generation() + 1;
                    state.queue.select(next, fresh)
                } else {
                    state.queue.boundary(generation, fresh)
                };
                let effects = collect_effects(&mut state, eff, sample, fresh, 0, &[]);
                let current_gen = state.queue.generation();
                Ok(envelope(owner.id, source, current_gen, effects))
            })
        }
        StatsStep::Refresh { machine, owner: owner_id, source, generation, force, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(envelope(owner_id, source, 0, Vec::new()));
                };
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                if state.active_source != Some(source) || state.hidden {
                    let current_gen = state.queue.generation();
                    return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
                }
                let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                let (sample, fresh) = match &parsed {
                    Ok(Some(p)) => (Some(p), p.want),
                    Ok(None) | Err(()) => (None, None),
                };
                let eff = if state.queue.selected().is_none() && fresh.is_some() && generation == state.queue.generation() {
                    let next = state.queue.generation() + 1;
                    state.queue.select(next, fresh)
                } else if state.queue.selected() != fresh {
                    state.queue.boundary(generation, fresh)
                } else {
                    state.queue.refresh(generation, force)
                };
                let effects = collect_effects(&mut state, eff, sample, fresh, 0, &[]);
                let current_gen = state.queue.generation();
                Ok(envelope(owner.id, source, current_gen, effects))
            })
        }
        StatsStep::Reset { owner: owner_id, source } => {
            let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                return Ok(envelope(owner_id, source, 0, Vec::new()));
            };
            let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
            if state.active_source != Some(source) {
                let current_gen = state.queue.generation();
                return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
            }
            state.saw_route_event = true;
            let extra_revokes: Vec<u64> = state.prefetch_call_id.take().into_iter().collect();
            let next = state.queue.generation() + 1;
            let eff = state.queue.select(next, None);
            let effects = collect_effects(&mut state, eff, None, None, 0, &extra_revokes);
            let current_gen = state.queue.generation();
            Ok(envelope(owner.id, source, current_gen, effects))
        }
        StatsStep::Close { owner: owner_id, source } => {
            let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                return Ok(envelope(owner_id, source, 0, Vec::new()));
            };
            let (current_gen, effects, drained) = {
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                // A stale close cannot detach a newer subscriber.
                if state.active_source != Some(source) {
                    let current_gen = state.queue.generation();
                    return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
                }
                state.saw_route_event = true;
                state.active_source = None;
                state.closed = true;
                let extra_revokes: Vec<u64> = state.prefetch_call_id.take().into_iter().collect();
                let next = state.queue.generation() + 1;
                let eff = state.queue.select(next, None);
                let effects = collect_effects(&mut state, eff, None, None, 0, &extra_revokes);
                (state.queue.generation(), effects, state.is_drained())
            };
            maybe_reap_owner(&owner, drained);
            Ok(envelope(owner.id, source, current_gen, effects))
        }
        StatsStep::Admit { machine, owner: owner_id, source, generation: _, call: call_id, attempt, now_ms, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(envelope_allowed(owner_id, source, 0, false, Vec::new()));
                };
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                let Some(call) = state.attempts.get(&(call_id, attempt)).map(|a| a.call) else {
                    let current_gen = state.queue.generation();
                    return Ok(envelope_allowed(owner.id, active_response_source(&state, source), current_gen, false, Vec::new()));
                };
                if state.attempts.get(&(call_id, attempt)).is_some_and(|a| a.withdrawn) {
                    let current_gen = state.queue.generation();
                    return Ok(envelope_allowed(owner.id, active_response_source(&state, source), current_gen, false, Vec::new()));
                }
                let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                let (sample, fresh) = match &parsed {
                    Ok(Some(p)) => (Some(p), p.want),
                    Ok(None) | Err(()) => (None, None),
                };
                let perm = state.queue.admit(call, fresh, now_ms);
                if !perm.allowed {
                    if let Some(a) = state.attempts.get_mut(&(call_id, attempt)) {
                        a.withdrawn = true;
                    }
                }
                let effects = collect_effects(&mut state, perm.effects, sample, fresh, now_ms, &[]);
                let current_gen = state.queue.generation();
                let src = active_response_source(&state, source);
                Ok(envelope_allowed(owner.id, src, current_gen, perm.allowed, effects))
            })
        }
        StatsStep::NoRoom { machine, owner: owner_id, source, generation: _, call: call_id, attempt, now_ms, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(envelope(owner_id, source, 0, Vec::new()));
                };
                let (current_gen, src, effects, drained) = {
                    let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                    let Some(call) = state.attempts.get(&(call_id, attempt)).map(|a| a.call) else {
                        let current_gen = state.queue.generation();
                        return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
                    };
                    if let Some(a) = state.attempts.get_mut(&(call_id, attempt)) {
                        a.driver_finished = true;
                        if a.is_drained() {
                            state.attempts.remove(&(call_id, attempt));
                        }
                    }
                    let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                    let (sample, fresh) = match &parsed {
                        Ok(Some(p)) => (Some(p), p.want),
                        Ok(None) | Err(()) => (None, None),
                    };
                    let eff = state.queue.no_room(call, fresh, now_ms);
                    let effects = collect_effects(&mut state, eff, sample, fresh, now_ms, &[]);
                    (state.queue.generation(), active_response_source(&state, source), effects, state.is_drained())
                };
                maybe_reap_owner(&owner, drained);
                Ok(envelope(owner.id, src, current_gen, effects))
            })
        }
        StatsStep::DriverDone { machine, owner: owner_id, source, generation: _, call: call_id, attempt, now_ms, status, body, transport, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(envelope(owner_id, source, 0, Vec::new()));
                };
                let (current_gen, src, effects, drained) = {
                    let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                    let Some(call) = state.attempts.get(&(call_id, attempt)).map(|a| a.call) else {
                        let current_gen = state.queue.generation();
                        return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
                    };
                    if state.prefetch_call_id == Some(call_id) {
                        state.prefetch_call_id = None;
                    }
                    if let Some(a) = state.attempts.get_mut(&(call_id, attempt)) {
                        a.driver_finished = true;
                        if a.is_drained() {
                            state.attempts.remove(&(call_id, attempt));
                        }
                    }
                    let reply = match (status, body.as_deref(), transport.as_deref()) {
                        (Some(code), Some(text), None) => Ok((code, text.as_bytes())),
                        (_, _, Some("unreachable")) => Err(TransportError::Unreachable),
                        _ => Err(TransportError::Stopped),
                    };
                    let completed = call.decode(reply);
                    let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                    let (sample, fresh) = match &parsed {
                        Ok(Some(p)) => (Some(p), p.want),
                        Ok(None) | Err(()) => (None, None),
                    };
                    let eff = state.queue.driver_done(completed, fresh, now_ms);
                    let effects = collect_effects(&mut state, eff, sample, fresh, now_ms, &[]);
                    (state.queue.generation(), active_response_source(&state, source), effects, state.is_drained())
                };
                maybe_reap_owner(&owner, drained);
                Ok(envelope(owner.id, src, current_gen, effects))
            })
        }
        StatsStep::TransportEnded { machine, ask, owner: owner_id, source, generation: _, call: call_id, attempt, now_ms, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(envelope(owner_id, source, 0, Vec::new()));
                };
                let (current_gen, src, effects, drained) = {
                    let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                    // Require matching granted ask identity; ignore cleanup of any denied/replaced ask.
                    let matched = state.attempts.get(&(call_id, attempt))
                        .filter(|a| a.granted_ask == Some(ask) && !a.wire_finished)
                        .map(|a| a.call);
                    let Some(call) = matched else {
                        let current_gen = state.queue.generation();
                        return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
                    };
                    if let Some(a) = state.attempts.get_mut(&(call_id, attempt)) {
                        a.wire_finished = true;
                        if a.is_drained() {
                            state.attempts.remove(&(call_id, attempt));
                        }
                    }
                    let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                    let (sample, fresh) = match &parsed {
                        Ok(Some(p)) => (Some(p), p.want),
                        Ok(None) | Err(()) => (None, None),
                    };
                    let eff = state.queue.transport_ended(call, fresh, now_ms);
                    let effects = collect_effects(&mut state, eff, sample, fresh, now_ms, &[]);
                    (state.queue.generation(), active_response_source(&state, source), effects, state.is_drained())
                };
                maybe_reap_owner(&owner, drained);
                Ok(envelope(owner.id, src, current_gen, effects))
            })
        }
        StatsStep::Installable { owner: owner_id, token, due_ms } => {
            let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                return Ok(envelope_allowed(owner_id, 0, 0, false, Vec::new()));
            };
            let state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
            let allowed = state.queue.installable(Wake { token, due_ms });
            let current_gen = state.queue.generation();
            let src = active_response_source(&state, 0);
            Ok(envelope_allowed(owner.id, src, current_gen, allowed, Vec::new()))
        }
        StatsStep::Timer { machine, owner: owner_id, source, token, now_ms, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(envelope(owner_id, source, 0, Vec::new()));
                };
                let (current_gen, src, effects, drained) = {
                    let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                    if state.active_timer == Some(token) {
                        state.active_timer = None;
                    }
                    let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                    let (sample, fresh) = match &parsed {
                        Ok(Some(p)) => (Some(p), p.want),
                        Ok(None) | Err(()) => (None, None),
                    };
                    let eff = state.queue.timer(token, fresh, now_ms);
                    let effects = collect_effects(&mut state, eff, sample, fresh, now_ms, &[]);
                    (state.queue.generation(), active_response_source(&state, source), effects, state.is_drained())
                };
                maybe_reap_owner(&owner, drained);
                Ok(envelope(owner.id, src, current_gen, effects))
            })
        }
        StatsStep::Candidates { owner: owner_id, source, revision } => {
            let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                return Ok(envelope(owner_id, source, 0, Vec::new()));
            };
            let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
            if state.active_source != Some(source) || state.hidden || revision < state.candidates_rev {
                let current_gen = state.queue.generation();
                return Ok(envelope(owner.id, active_response_source(&state, source), current_gen, Vec::new()));
            }
            state.candidates_rev = revision;
            let effects = state.show().into_iter().collect();
            let current_gen = state.queue.generation();
            Ok(envelope(owner.id, source, current_gen, effects))
        }
        StatsStep::Project { machine, owner: owner_id, source, generation, sequence, revision, browse, artists, albums, playlists, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(json!({"owner": owner_id, "source": source, "generation": 0, "effects": [], "projection": Value::Null}));
                };
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                if state.active_source != Some(source) || state.hidden || state.closed {
                    let current_gen = state.queue.generation();
                    return Ok(json!({"owner": owner.id, "source": active_response_source(&state, source), "generation": current_gen, "effects": [], "projection": Value::Null}));
                }
                let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                let (sample, fresh) = match &parsed {
                    Ok(Some(p)) => (Some(p), p.want),
                    Ok(None) | Err(()) => (None, None),
                };
                let boundary_eff = state.queue.boundary(generation, fresh);
                let effects = collect_effects(&mut state, boundary_eff, sample, fresh, 0, &[]);
                let current_gen = state.queue.generation();
                let target = Version { generation, sequence };
                if current_gen != generation || state.version != target || state.candidates_rev != revision || state.browse != browse {
                    return Ok(json!({"owner": owner.id, "source": source, "generation": current_gen, "effects": effects, "projection": Value::Null}));
                }
                let Some((status, data)) = state.queue.view(target) else {
                    return Ok(json!({"owner": owner.id, "source": source, "generation": current_gen, "effects": effects, "projection": Value::Null}));
                };
                let cal = state.calendar.clone();
                let mut tokens = Vec::new();
                let (page, period, chips, filters, view_json, legacy_overview) = match (cal.as_ref(), data) {
                    (Some(c), Some(Data::Stats(stats_data))) if c.page == "stats" => {
                        let period = c.period.unwrap_or(0);
                        let artist_cands: Vec<lookback::ArtistCandidate<'_>> = artists.iter()
                            .map(|a| lookback::ArtistCandidate { id: a.id.as_str(), name: a.name.as_str() }).collect();
                        let album_cands: Vec<lookback::AlbumCandidate<'_>> = albums.iter()
                            .map(|a| lookback::AlbumCandidate { id: a.id.as_str(), title: a.title.as_str(), artist: a.artist.as_str() }).collect();
                        let playlist_cands: Vec<lookback::PlaylistCandidate<'_>> = playlists.iter()
                            .map(|p| lookback::PlaylistCandidate { id: p.id.as_str(), name: p.name.as_str() }).collect();
                        let candidates = lookback::LibraryCandidates {
                            artists: &artist_cands,
                            albums: &album_cands,
                            playlists: &playlist_cands,
                        };
                        let habit_cal = match stats_data {
                            lookback::StatsData::Lookback { .. } => {
                                let Some(query) = c.query else {
                                    return Ok(json!({"owner": owner.id, "source": source, "generation": current_gen, "effects": effects, "projection": Value::Null}));
                                };
                                Some(habits::Calendar { query, today: c.today, month: state.month.as_deref() })
                            }
                            lookback::StatsData::Overview(_) => None,
                        };
                        let projected = lookback::project_stats(period, stats_data, &candidates, habit_cal);
                        if let Some(days) = projected.habits.first() {
                            tokens.extend(days.previous.iter().chain(&days.next).map(|link| link.token.clone()));
                        }
                        let is_legacy = matches!(stats_data, lookback::StatsData::Overview(_));
                        let chips = stats_chips(period);
                        let filters = sample.map(|p| stats_filter_chips(period, None, &p.now)).unwrap_or_default();
                        (Some("stats"), Some(period), chips, filters, serde_json::to_value(&projected).unwrap_or(Value::Null), is_legacy)
                    }
                    (Some(c), None) if c.page == "stats" => {
                        let period = c.period.unwrap_or(0);
                        let chips = stats_chips(period);
                        let filters = sample.map(|p| stats_filter_chips(period, None, &p.now)).unwrap_or_default();
                        (Some("stats"), Some(period), chips, filters, Value::Null, false)
                    }
                    _ => (None, None, Vec::new(), Vec::new(), Value::Null, false),
                };
                state.projected = Some(MonthLinks { version: target, revision, browse, tokens });
                Ok(json!({
                    "owner": owner.id,
                    "source": source,
                    "generation": current_gen,
                    "effects": effects,
                    "projection": {
                        "generation": generation,
                        "sequence": sequence,
                        "revision": revision,
                        "browse": browse,
                        "page": page,
                        "period": period,
                        "range": range_json(cal.as_ref()),
                        "chips": chips,
                        "filters": filters,
                        "status": status_name(status),
                        "words": status_words(status),
                        "legacy_overview": legacy_overview,
                        "view": view_json,
                    }
                }))
            })
        }
        StatsStep::ProjectionFilters { machine, owner: owner_id, source, generation, sequence, revision, browse, first_ms, first_local_ms, offline_here, published_scope, check_published, live } => {
            with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
                let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
                    return Ok(json!({"owner": owner_id, "source": source, "generation": 0, "allowed": false, "effects": [], "filters": Value::Null}));
                };
                let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
                if state.active_source != Some(source) || state.hidden || state.closed {
                    let current_gen = state.queue.generation();
                    return Ok(json!({"owner": owner.id, "source": active_response_source(&state, source), "generation": current_gen, "allowed": false, "effects": [], "filters": Value::Null}));
                }
                let parsed = resolve_live(owner.account, snap.access, live.as_ref());
                let (sample, fresh) = match &parsed {
                    Ok(Some(p)) => (Some(p), p.want),
                    Ok(None) | Err(()) => (None, None),
                };
                let boundary_eff = state.queue.boundary(generation, fresh);
                let effects = collect_effects(&mut state, boundary_eff, sample, fresh, 0, &[]);
                let current_gen = state.queue.generation();
                let target = Version { generation, sequence };
                if current_gen != generation || state.version != target || state.candidates_rev != revision || state.browse != browse {
                    return Ok(json!({"owner": owner.id, "source": source, "generation": current_gen, "allowed": false, "effects": effects, "filters": Value::Null}));
                }
                let Some((_, data)) = state.queue.view(target) else {
                    return Ok(json!({"owner": owner.id, "source": source, "generation": current_gen, "allowed": false, "effects": effects, "filters": Value::Null}));
                };
                let version_first = match data {
                    Some(Data::Stats(s)) => s.first_ms(),
                    _ => None,
                };
                if version_first != first_ms {
                    return Ok(json!({"owner": owner.id, "source": source, "generation": current_gen, "allowed": false, "effects": effects, "filters": Value::Null}));
                }
                let period = state.calendar.as_ref().and_then(|c| c.period).unwrap_or(0);
                let Some(p) = sample else {
                    return Ok(json!({"owner": owner.id, "source": source, "generation": current_gen, "allowed": false, "effects": effects, "filters": Value::Null}));
                };
                let filters = stats_filter_chips(period, first_local_ms, &p.now);
                Ok(json!({
                    "owner": owner.id,
                    "source": source,
                    "generation": current_gen,
                    "allowed": true,
                    "effects": effects,
                    "filters": filters,
                }))
            })
        }
        StatsStep::Current(check) => check_projection(check, None),
        StatsStep::Month { check, token } => check_projection(check, Some(token)),
    }
}

// Both publication and a tap re-sample access under the same machine and owner
// locks. A turn consumes only the published offer and reuses the latest answer.
fn check_projection(check: ProjectionCheck, month: Option<String>) -> Result<Value, String> {
    let ProjectionCheck {
        machine, owner: owner_id, source, generation, sequence, revision, browse,
        offline_here, published_scope, check_published, live,
    } = check;
    with_machine_access(machine, offline_here, published_scope.as_ref(), check_published, |snap| {
        let Some(owner) = registry().lock().unwrap_or_else(|e| e.into_inner()).lookup(owner_id) else {
            return Ok(envelope_allowed(owner_id, source, 0, false, Vec::new()));
        };
        let mut state = owner.state.lock().unwrap_or_else(|e| e.into_inner());
        if state.active_source != Some(source) || state.hidden || state.closed {
            let current_gen = state.queue.generation();
            return Ok(envelope_allowed(owner.id, active_response_source(&state, source), current_gen, false, Vec::new()));
        }
        let parsed = resolve_live(owner.account, snap.access, live.as_ref());
        let (sample, fresh) = match &parsed {
            Ok(Some(p)) => (Some(p), p.want),
            Ok(None) | Err(()) => (None, None),
        };
        let boundary_eff = state.queue.boundary(generation, fresh);
        let mut effects = collect_effects(&mut state, boundary_eff, sample, fresh, 0, &[]);
        let current_gen = state.queue.generation();
        let target = Version { generation, sequence };
        let matches = |links: &MonthLinks| {
            links.version == target && links.revision == revision && links.browse == browse
        };
        let allowed = if current_gen != generation || state.browse != browse {
            false
        } else if let Some(token) = month {
            if fresh.is_some() && fresh == state.queue.selected()
                && state.displayed.as_ref().is_some_and(|links| matches(links) && links.tokens.contains(&token))
            {
                state.displayed = None;
                state.projected = None;
                state.month = Some(token);
                state.browse += 1;
                effects.extend(state.show());
                true
            } else {
                false
            }
        } else if state.version == target && state.candidates_rev == revision
            && state.queue.view(target).is_some()
        {
            if state.projected.as_ref().is_some_and(matches) {
                state.displayed = state.projected.take();
            }
            true
        } else {
            false
        };
        Ok(envelope_allowed(owner.id, source, current_gen, allowed, effects))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusStats<'l>(
    env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>,
) -> jbyteArray {
    call_private(env, input, stats_step_json)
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
        let mut by_hour_heard_ms = [0u64; 24];
        let mut by_weekday = [0u64; 7];
        let mut by_weekday_heard_ms = [0u64; 7];
        if starts > 0 {
            by_hour[7] = starts;
            by_hour_heard_ms[7] = starts * 180_000;
            by_weekday[6] = starts;
            by_weekday_heard_ms[6] = starts * 180_000;
        }
        lookback::Lookback {
            first_ms: Some(1_796_074_920_000),
            rule,
            starts,
            plays: starts,
            heard_ms: starts * 180_000,
            short_heard: 0,
            unknown_heard: 0,
            unreadable_rows_scanned: 0,
            fallback_local_plays: 0,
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
            first_play: (starts > 0).then(|| lookback::FirstPlay {
                song_id: "song-1".into(), title: "Harbour Fog".into(), artist: "Lantern Crew".into(),
                album: "Harbour Lights".into(), started_at_ms: 1_796_074_920_000,
                local_date: date, local_hour: 7, local_minute: 42, local_estimated: false,
            }),
            days: if starts > 0 { vec![lookback::DayTotal { date, plays: starts, heard_ms: starts * 180_000 }] } else { Vec::new() },
            by_hour_plays: by_hour,
            by_hour_heard_ms,
            by_weekday_plays: by_weekday,
            by_weekday_heard_ms,
        }
    }

    fn claim_for_test(machine: u64, owner_id: u64, call_id: u64, attempt: u64, ask: u64, live: &Value) {
        let live_route: LiveRoute = serde_json::from_value(live.clone()).unwrap();
        let access = with_machine_access(machine, false, None, false, |snap| snap.access);
        let owner = registry().lock().unwrap().lookup(owner_id).expect("owner present");
        let mut state = owner.state.lock().unwrap();
        let parsed = resolve_live(owner.account, access, Some(&live_route)).unwrap();
        let fresh = parsed.as_ref().and_then(|p| p.want);
        let call = state.attempts.get(&(call_id, attempt)).expect("prepared attempt present").call;
        let perm = state.queue.claim(call, fresh);
        assert!(perm.allowed, "claim must allow prepared call {call_id}/{attempt}");
        state.attempts.get_mut(&(call_id, attempt)).unwrap().granted_ask = Some(ask);
    }

    fn deliver_granted_reply(
        machine: u64, owner: u64, source: u64, prep: &Value, ask: u64, now_ms: u64,
        reply: Result<(u16, String), &str>, live: &Value,
    ) -> Value {
        let call_id = prep["call"].as_u64().unwrap();
        let attempt = prep["attempt"].as_u64().unwrap();
        let adm = stats_step_json(json!({
            "step": "admit", "machine": machine, "owner": owner, "source": source,
            "generation": prep["generation"], "call": call_id, "attempt": attempt,
            "now_ms": now_ms, "live": live,
        })).unwrap();
        assert_eq!(adm["allowed"], true, "admit denied for {prep}: {adm}");
        claim_for_test(machine, owner, call_id, attempt, ask, live);
        let mut done_in = json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": source,
            "generation": prep["generation"], "call": call_id, "attempt": attempt,
            "now_ms": now_ms + 1, "live": live,
        });
        match reply {
            Ok((status, body)) => {
                done_in["status"] = json!(status);
                done_in["body"] = json!(body);
            }
            Err(transport) => {
                done_in["transport"] = json!(transport);
            }
        }
        let after_driver = stats_step_json(done_in).unwrap();
        assert!(
            after_driver["effects"].as_array().unwrap().is_empty(),
            "granted call must wait for transport_ended before settling: {after_driver}",
        );
        let wrong_wire = stats_step_json(json!({
            "step": "transport_ended", "machine": machine, "ask": ask + 99_999,
            "owner": owner, "source": source,
            "generation": prep["generation"], "call": call_id, "attempt": attempt,
            "now_ms": now_ms + 2, "live": live,
        })).unwrap();
        assert!(
            wrong_wire["effects"].as_array().unwrap().is_empty(),
            "unmatched ask id must not settle granted call: {wrong_wire}",
        );
        stats_step_json(json!({
            "step": "transport_ended", "machine": machine, "ask": ask,
            "owner": owner, "source": source,
            "generation": prep["generation"], "call": call_id, "attempt": attempt,
            "now_ms": now_ms + 3, "live": live,
        })).unwrap()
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
        let pre_prep = pre["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected prefetch prepare in {pre}")).clone();

        // Visible attach revokes the prefetch call immediately (even if slow/in-flight) and blocks later prefetch.
        let att = stats_step_json(json!({"step": "attach", "machine": machine})).unwrap();
        assert_eq!(att["owner"], owner);
        let vis_src = att["source"].as_u64().unwrap();
        assert!(att["effects"].as_array().unwrap().iter().any(|e| e["kind"] == "revoke" && e["call"] == pre_prep["call"]));

        // Delayed prefetch after route event is refused.
        let delayed = stats_step_json(json!({"step": "prefetch", "machine": machine, "live": live0})).unwrap();
        assert_eq!(delayed["allowed"], false);

        // Visible restore opens This week (period 1); old ungranted prefetch fails late with unreachable -> cannot stamp error!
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
        assert!(late_fail["effects"].as_array().unwrap().iter().any(|e| e["kind"] == "prepare"), "expected prepare in {late_fail}");
        assert!(late_fail["effects"].as_array().unwrap().iter().all(|e| e["status"] != "error"), "unexpected error in {late_fail}");

        // Finish summary + lookback for visible route through the real grant + transport_ended lifecycle,
        // then project: 4-arg calendar + open_id + habits!
        let p_sum = late_fail["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected summary prepare in {late_fail}")).clone();
        let (st, bd) = done_reply!(backend, account, 5, StatsPage { starts: 4, recent: vec![], next: None, account_revision: None });
        let after_sum = deliver_granted_reply(machine, owner, vis_src, &p_sum, 5001, 600, Ok((st, bd)), &live1);
        let p_lb = after_sum["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected lookback prepare in {after_sum}")).clone();
        assert_eq!(p_lb["path"], lookback::PATH);
        let (st2, bd2) = done_reply!(backend, account, 5, sample_lookback(lookback::CountRule::AllStarts, "2026-12-20", 4));
        let after_lb = deliver_granted_reply(machine, owner, vis_src, &p_lb, 5002, 700, Ok((st2, bd2)), &live1);
        let show = after_lb["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "show")
            .unwrap_or_else(|| panic!("expected show effect in {after_lb}")).clone();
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
        let p_sum = opened["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected summary prepare in {opened}")).clone();
        let (st, bd) = done_reply!(backend, account, 3, StatsPage { starts: 2, recent: vec![], next: None, account_revision: None });
        let after_sum = deliver_granted_reply(machine, owner, src, &p_sum, 6001, 100, Ok((st, bd)), &live0);
        let p_ov = after_sum["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected overview prepare in {after_sum}")).clone();
        assert_eq!(p_ov["path"], stats::PATH, "legacy server must request overview, never lookback");
        let (st2, bd2) = done_reply!(backend, account, 3, stats::Overview { starts: 2, unique_songs: 2, unique_artists: 1, heard_ms: 60_000, ..Default::default() });
        let after_ov = deliver_granted_reply(machine, owner, src, &p_ov, 6002, 200, Ok((st2, bd2)), &live0);
        let show = after_ov["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "show")
            .unwrap_or_else(|| panic!("expected show effect in {after_ov}")).clone();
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
        let p_sum = opened["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected day1 summary prepare in {opened}")).clone();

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
        let p2 = settled["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected day2 summary prepare in {settled}")).clone();
        // Summary succeeds at change=5, all_starts succeeds, heard_30s fails -> same mark 5 MUST retry!
        let (st, bd) = done_reply!(backend, account, 5, StatsPage { starts: 3, recent: vec![], next: None, account_revision: None });
        let after_sum = deliver_granted_reply(machine, owner, src, &p2, 7001, 120, Ok((st, bd.clone())), &day2);
        let p_all = after_sum["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected all_starts prepare in {after_sum}")).clone();
        let (st_all, bd_all) = done_reply!(backend, account, 5, sample_lookback(lookback::CountRule::AllStarts, "2026-12-21", 3));
        let after_all = deliver_granted_reply(machine, owner, src, &p_all, 7002, 130, Ok((st_all, bd_all)), &day2);
        let p_first = after_all["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected heard_30s prepare in {after_all}")).clone();
        // Fail heard_30s with unreachable (granted call still waits for matching transport_ended).
        let _after_first_fail = deliver_granted_reply(machine, owner, src, &p_first, 7003, 140, Err("unreachable"), &day2);
        // Refresh at the same change mark 5 must still request lookback to recover first song!
        let gen2 = p2["generation"].as_u64().unwrap();
        let ref_out = stats_step_json(json!({
            "step": "refresh", "machine": machine, "owner": owner, "source": src,
            "generation": gen2, "force": false, "live": day2,
        })).unwrap();
        let p_ref = ref_out["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected refresh summary prepare in {ref_out}")).clone();
        let after_ref = deliver_granted_reply(machine, owner, src, &p_ref, 7004, 200, Ok((st, bd)), &day2);
        assert!(
            after_ref["effects"].as_array().unwrap().iter().any(|e| e["kind"] == "prepare" && e["path"] == lookback::PATH),
            "same-mark refresh after failed first_heard must retry lookback: {after_ref}",
        );
    }

    #[test]
    fn retire_prefetch_is_source_checked_revokes_inflight_and_reaps_owner() {
        let (guard, backend, account) = signed_in_machine(404, true);
        let machine = guard.0;
        let t0 = 1_797_724_800_000i64;
        let live0 = live_day(0, t0, 600);

        let pre = stats_step_json(json!({
            "step": "prefetch", "machine": machine, "live": live0,
        })).unwrap();
        assert_eq!(pre["allowed"], true);
        let owner = pre["owner"].as_u64().unwrap();
        let src = pre["source"].as_u64().unwrap();
        let p_sum = pre["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected prefetch summary prepare in {pre}")).clone();

        // Wrong source cannot retire the active prefetch.
        let wrong = stats_step_json(json!({
            "step": "retire_prefetch", "owner": owner, "source": src + 999,
        })).unwrap();
        assert!(wrong["effects"].as_array().unwrap().is_empty());

        // Matching source revokes the in-flight call and clears selection without marking saw_route_event.
        let retired = stats_step_json(json!({
            "step": "retire_prefetch", "owner": owner, "source": src,
        })).unwrap();
        assert!(
            retired["effects"].as_array().unwrap().iter().any(|e| e["kind"] == "revoke" && e["call"] == p_sum["call"]),
            "retire_prefetch must revoke in-flight prefetch call: {retired}",
        );

        // Completing the retired Summary with null live emits ZERO follow-on prepares and reaps the owner.
        let done = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": src,
            "generation": p_sum["generation"], "call": p_sum["call"], "attempt": p_sum["attempt"],
            "now_ms": 100, "transport": "stopped", "live": Value::Null,
        })).unwrap();
        assert!(
            !done["effects"].as_array().unwrap().iter().any(|e| e["kind"] == "prepare"),
            "retired prefetch must emit no follow-on prepare: {done}",
        );

        // A later sign-in on the same account is allowed to prefetch again.
        let pre2 = stats_step_json(json!({
            "step": "prefetch", "machine": machine, "live": live0,
        })).unwrap();
        assert_eq!(pre2["allowed"], true, "fresh prefetch must be allowed after retire_prefetch: {pre2}");
        let owner2 = pre2["owner"].as_u64().unwrap();
        let src2 = pre2["source"].as_u64().unwrap();
        assert_ne!(owner2, owner, "drained prefetch-only owner should have been reaped before second prefetch");
        let p_sum2 = pre2["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare").unwrap().clone();
        // Clean up the second prefetch owner too.
        let _ = stats_step_json(json!({ "step": "retire_prefetch", "owner": owner2, "source": src2 })).unwrap();
        let _ = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner2, "source": src2,
            "generation": p_sum2["generation"], "call": p_sum2["call"], "attempt": p_sum2["attempt"],
            "now_ms": 200, "transport": "stopped", "live": Value::Null,
        })).unwrap();
        let _ = (&guard, backend, account);
    }

    #[test]
    fn retire_prefetch_changes_nothing_once_visible_source_is_attached() {
        let (guard, backend, account) = signed_in_machine(405, true);
        let machine = guard.0;
        let t0 = 1_797_724_800_000i64;
        let live0 = live_day(0, t0, 600);

        let pre = stats_step_json(json!({
            "step": "prefetch", "machine": machine, "live": live0,
        })).unwrap();
        assert_eq!(pre["allowed"], true);
        let owner = pre["owner"].as_u64().unwrap();
        let pre_src = pre["source"].as_u64().unwrap();
        let p_pre = pre["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected prefetch prepare in {pre}")).clone();

        // Visible route attaches and opens Today (settling the revoked prefetch first).
        let att = stats_step_json(json!({ "step": "attach", "machine": machine })).unwrap();
        assert_eq!(att["owner"], owner);
        let vis_src = att["source"].as_u64().unwrap();
        let opened = stats_step_json(json!({
            "step": "restore", "machine": machine, "owner": owner, "source": vis_src, "live": live0,
        })).unwrap();
        let vis_gen = opened["generation"].as_u64().unwrap();
        let settled = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": pre_src,
            "generation": p_pre["generation"], "call": p_pre["call"], "attempt": p_pre["attempt"],
            "now_ms": 100, "transport": "stopped", "live": live0,
        })).unwrap();
        let p_vis = settled["effects"].as_array().unwrap().iter().find(|e| e["kind"] == "prepare")
            .unwrap_or_else(|| panic!("expected visible summary prepare in {settled}")).clone();

        // retire_prefetch with either the old prefetch source OR the visible source is a strict no-op.
        for candidate_src in [pre_src, vis_src] {
            let noop = stats_step_json(json!({
                "step": "retire_prefetch", "owner": owner, "source": candidate_src,
            })).unwrap();
            assert!(noop["effects"].as_array().unwrap().is_empty(), "expected no effects for src {candidate_src}: {noop}");
            assert_eq!(noop["generation"].as_u64().unwrap(), vis_gen);
            assert_eq!(noop["source"].as_u64().unwrap(), vis_src);
        }

        // Visible route's prepared summary still admits cleanly.
        let admitted = stats_step_json(json!({
            "step": "admit", "machine": machine, "owner": owner, "source": vis_src,
            "generation": p_vis["generation"], "call": p_vis["call"], "attempt": p_vis["attempt"],
            "now_ms": 110, "live": live0,
        })).unwrap();
        assert_eq!(admitted["allowed"], true, "visible route admission must stay intact after retire_prefetch: {admitted}");

        // Clean up visible source.
        let _ = stats_step_json(json!({ "step": "close", "owner": owner, "source": vis_src })).unwrap();
        let _ = stats_step_json(json!({
            "step": "driver_done", "machine": machine, "owner": owner, "source": vis_src,
            "generation": p_vis["generation"], "call": p_vis["call"], "attempt": p_vis["attempt"],
            "now_ms": 120, "transport": "stopped", "live": Value::Null,
        })).unwrap();
        let _ = (&guard, backend, account);
    }

    #[test]
    fn month_turn_consumes_only_displayed_links_and_rejects_late_paints() {
        use nexus_core::nexus::events::lookback::CountRule;

        fn effect(out: &Value, kind: &str) -> Value {
            out["effects"].as_array().unwrap().iter().find(|e| e["kind"] == kind)
                .unwrap_or_else(|| panic!("missing {kind}: {out}")).clone()
        }

        let now = 1_797_724_800_000;
        for (index, period) in [4, 5, 6, 2026, stats::ALL].into_iter().enumerate() {
            let (guard, backend, account) = signed_in_machine(461 + index as u64, true);
            let machine = guard.0;
            let live = live_day(period, now, 600);
            let attached = stats_step_json(json!({"step": "attach", "machine": machine})).unwrap();
            let owner = attached["owner"].as_u64().unwrap();
            let source = attached["source"].as_u64().unwrap();
            let open = stats_step_json(json!({
                "step": "restore", "machine": machine, "owner": owner, "source": source, "live": live,
            })).unwrap();
            let send = |out: &Value, id, reply| {
                deliver_granted_reply(machine, owner, source, &effect(out, "prepare"), id, id, reply, &live)
            };
            let summary = done_reply!(backend, account, 5, StatsPage {
                starts: 4, recent: vec![], next: None, account_revision: None,
            });
            let mut answer = sample_lookback(CountRule::AllStarts, "2026-12-20", 4);
            if period == stats::ALL {
                // Everything has no lower bound, so give it a real earlier month.
                answer.days[0].plays -= 1;
                answer.days[0].heard_ms -= 180_000;
                answer.days.insert(0, lookback::DayTotal {
                    date: lookback::LocalDate::parse("2026-10-18").unwrap(), plays: 1, heard_ms: 180_000,
                });
            }
            let starts = done_reply!(backend, account, 5, answer);
            let after_summary = send(&open, 8010, Ok(summary.clone()));
            let partial = send(&after_summary, 8020, Ok(starts.clone()));
            let stamp = |step: &str, out: &Value, revision: u64, browse: u64| {
                let show = effect(out, "show");
                json!({
                    "step": step, "machine": machine, "owner": owner, "source": source,
                    "generation": show["generation"], "sequence": show["sequence"],
                    "revision": revision, "browse": browse, "live": live,
                })
            };
            let project = |out: &Value, revision, browse| {
                stats_step_json(stamp("project", out, revision, browse)).unwrap()["projection"].clone()
            };
            let current = |out: &Value, revision, browse| {
                stats_step_json(stamp("current", out, revision, browse)).unwrap()["allowed"] == true
            };
            let original = project(&partial, 0, 0);
            assert!(current(&partial, 0, 0));
            let mut tap = stamp("month", &partial, 0, 0);
            tap["token"] = original["view"]["habits"][0]["previous"]["token"].clone();
            let turned = stats_step_json(tap.clone());
            // RED checkpoint line 2230 previous month accepted
            assert!(turned.as_ref().is_ok_and(|v| v["allowed"] == true), "previous month accepted");
            let turned = turned.unwrap();
            assert_eq!(turned["effects"].as_array().unwrap().len(), 1, "only a local show");
            assert_eq!(effect(&turned, "show")["browse"], 1);
            assert!(!current(&partial, 0, 0));
            assert!(project(&partial, 0, 0).is_null());
            assert_eq!(stats_step_json(tap.clone()).unwrap()["allowed"], false);
            let quiet = project(&turned, 0, 1);
            assert!(current(&turned, 0, 1));
            let days = &quiet["view"]["habits"][0];
            assert_eq!(days["range"], "1–30 Nov 2026");
            assert!(days["bars"].as_array().unwrap().iter().all(|bar| bar["height"] == 0));
            for i in [1usize, 2] {
                assert_eq!(quiet["view"]["habits"][i], original["view"]["habits"][i]);
            }
            let mut next = stamp("month", &turned, 0, 1);
            for bad in ["2026-1", "2026-09", "2026-11", "2027-01", ""] {
                next["token"] = json!(bad);
                assert_eq!(stats_step_json(next.clone()).unwrap()["allowed"], false);
            }
            next["token"] = days["next"]["token"].clone();
            for field in ["sequence", "revision", "generation", "source", "owner"] {
                let mut stale = next.clone();
                stale[field] = json!(999999);
                assert_eq!(stats_step_json(stale).unwrap()["allowed"], false, "{field}");
            }

            // The supplementary failure and candidate change are queued but not yet displayed.
            let failed = send(&partial, 8030, Err("unreachable"));
            assert_eq!(effect(&failed, "show")["browse"], 1);
            let rematch = stats_step_json(json!({
                "step": "candidates", "owner": owner, "source": source, "revision": 1,
            })).unwrap();
            assert_eq!(effect(&rematch, "show")["browse"], 1);
            assert_eq!(project(&rematch, 1, 1)["view"]["habits"][0], *days);
            let back = stats_step_json(next.clone()).unwrap();
            assert_eq!(back["allowed"], true);
            assert_eq!(back["effects"].as_array().unwrap().len(), 1);
            assert!(!current(&rematch, 1, 1));
            assert!(!current(&back, 0, 2));
            assert_eq!(project(&back, 1, 2)["view"]["habits"], original["view"]["habits"]);
            assert!(current(&back, 1, 2));

            let refresh = stats_step_json(json!({
                "step": "refresh", "owner": owner, "source": source, "machine": machine,
                "generation": open["generation"], "force": false, "live": live,
            })).unwrap();
            let retried = send(&send(&refresh, 8040, Ok(summary)), 8050, Ok(starts));
            let mut again = stamp("month", &back, 1, 2);
            again["token"] = tap["token"].clone();
            assert_eq!(stats_step_json(again).unwrap()["allowed"], true);
            let heard = done_reply!(backend, account, 5, sample_lookback(CountRule::Heard30s, "2026-12-20", 4));
            let ready = send(&retried, 8060, Ok(heard));
            assert_eq!(effect(&ready, "show")["browse"], 3);
            let final_view = project(&ready, 1, 3);
            assert_eq!(final_view["view"]["habits"][0], *days);
            assert!(final_view["view"]["first_song"].is_object());
            assert!(current(&ready, 1, 3));
            let mut boundary = stamp("month", &ready, 1, 3);
            boundary["token"] = next["token"].clone();
            if period == stats::ALL {
                let (other, _, _) = signed_in_machine(480, true);
                let mut switched = boundary.clone();
                switched["machine"] = json!(other.0);
                assert_eq!(stats_step_json(switched).unwrap()["allowed"], false);
                let restored = stats_step_json(json!({
                    "step": "restore", "machine": machine, "owner": owner, "source": source, "live": live,
                })).unwrap();
                assert_ne!(restored["generation"], open["generation"]);
                assert_eq!(effect(&restored, "show")["browse"], 0);
            }
            match index {
                0 => boundary["live"] = live_day(period, now + 86_400_000, 600),
                1 => boundary["live"] = live_day(period, now, 540),
                2 => boundary["offline_here"] = json!(true),
                3 => {
                    stats_step_json(json!({"step": "hide", "owner": owner, "source": source})).unwrap();
                }
                _ => {} // A → B → A has already invalidated the displayed links.
            }
            let rejected = stats_step_json(boundary).unwrap();
            assert_eq!(rejected["allowed"], false);
            assert_ne!(rejected["generation"], open["generation"]);
            assert!(!current(&ready, 1, 3));
        }
    }
}
