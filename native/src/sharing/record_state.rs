//! The record portion of the phone's durable sharing state. Each transition
//! returns a replacement that the caller keeps atomically before using its result.
use std::collections::{BTreeMap, VecDeque};
use std::num::NonZeroU64;
use std::sync::Mutex;

use nexus_core::nexus::account::{AccountId, DeviceId};
use nexus_core::nexus::proto::BackendId;
use nexus_core::nexus::write::{Operation, Scope, Stream};
use nexus_core::notes::{Note, Notes};
use nexus_core::step::{Change, Choices};
use nexus_core::sync::ListPrefs;
use serde_json::value::RawValue;

use super::*;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Owner {
    backend: String,
    account: u64,
    device: u64,
    restore: u64,
}

impl Owner {
    fn scope(&self) -> Result<Scope, BadMessage> {
        Ok(Scope {
            backend: BackendId::from_hex(&self.backend).ok_or(BadMessage::Form)?,
            account: AccountId::new(self.account).ok_or(BadMessage::Form)?,
            device: DeviceId::new(self.device).ok_or(BadMessage::Form)?,
            restore: self.restore,
        })
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Kept {
    stream: Box<RawValue>,
    pending: Vec<Box<RawValue>>,
    held: Vec<Held>,
    seed: Seed,
    #[serde(default)]
    seed_receipts: Vec<serde::de::IgnoredAny>,
    #[serde(default)]
    seed_checked: usize,
    #[serde(default)]
    dates_through: u64,
    #[serde(default)]
    clock_waiting: bool,
    revision: Option<u64>,
    observed: u64,
    items: Vec<KeptVersion>,
    #[serde(default)]
    queue: SavedQueueWrite,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Held {
    edit: Box<RawValue>,
    reason: record::Refused,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct SavedQueueWrite {
    flight: Option<QueueFlight>,
    acknowledged_choice: Option<u64>,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct QueueFlight {
    choice: u64,
    capture: Box<RawValue>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct KeptVersion {
    edit: Box<RawValue>,
    device: u64,
    restore: u64,
    number: NonZeroU64,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum Seed {
    #[default]
    WaitingForLocal,
    Pending { remaining: usize, held: bool },
    Complete,
}

struct State {
    stream: Stream,
    outbox: record::Outbox,
    held: BTreeMap<record::Key, Held>,
    seed: Seed,
    seed_checked: usize,
    dates_through: u64,
    clock_waiting: bool,
    replica: record::Replica,
    queue: SavedQueueWrite,
}

impl Kept {
    fn open(self, scope: Scope) -> Result<State, BadMessage> {
        let stream = account::read::<Stream>(self.stream.get().as_bytes())?;
        let pending = self.pending.into_iter()
            .map(|raw| account::read::<record::Edit>(raw.get().as_bytes()))
            .collect::<Result<VecDeque<_>, _>>()?;
        let old = stream.scope();
        let mut outbox = record::Outbox::restore(old, pending);
        // Core validates identity and restore direction before carrying pending edits.
        outbox.carry(scope)?;
        if self.items.len() > record::MAX_ITEMS
            || matches!(self.seed, Seed::Pending { remaining, .. } if remaining > outbox.pending().len())
        {
            return Err(BadMessage::Form);
        }
        let mut replica = record::Replica::new(scope);
        let stream = if old == scope {
            replica.revision = self.revision;
            replica.observed = self.observed;
            for version in self.items {
                let edit = account::read::<record::Edit>(version.edit.get().as_bytes())?;
                let version = record::Version {
                    edit: record::Edit::new(edit.changed_at(), edit.item().clone())?,
                    device: DeviceId::new(version.device).ok_or(BadMessage::Form)?,
                    restore: version.restore,
                    number: version.number,
                };
                if replica.items.insert(version.edit.item().key(), version).is_some() {
                    return Err(BadMessage::Form);
                }
            }
            stream
        } else {
            Stream::new(scope)
        };
        let queue = if old == scope { self.queue } else { SavedQueueWrite::default() };
        match (stream.unresolved().filter(|id| id.operation == Operation::Queue), &queue.flight) {
            (Some(identity), Some(flight)) => {
                let payload = account::read::<queue::Capture>(flight.capture.get().as_bytes())?;
                let write = nexus_core::nexus::write::Numbered { scope, number: identity.number, payload };
                if write.identity()? != identity {
                    return Err(BadMessage::Form);
                }
            }
            (None, None) => {}
            _ => return Err(BadMessage::Form),
        }
        let held = self.held.into_iter().map(|held| {
            let edit = account::read::<record::Edit>(held.edit.get().as_bytes())?;
            Ok((edit.item().key(), held))
        }).collect::<Result<_, BadMessage>>()?;
        Ok(State {
            stream, outbox, held, seed: self.seed,
            seed_checked: self.seed_checked.max(self.seed_receipts.len()),
            dates_through: self.dates_through, clock_waiting: self.clock_waiting, replica, queue,
        })
    }
}

impl State {
    fn carry(&mut self, scope: Scope) -> Result<bool, BadMessage> {
        if self.stream.scope() == scope {
            return Ok(false);
        }
        self.outbox.carry(scope)?;
        self.stream = Stream::new(scope);
        self.replica = record::Replica::new(scope);
        self.queue = SavedQueueWrite::default();
        Ok(true)
    }

    fn reading(&self) -> (Option<u64>, u64) {
        (self.replica.revision, self.replica.observed)
    }

    fn new(scope: Scope) -> Self {
        Self {
            stream: Stream::new(scope),
            outbox: record::Outbox::new(scope),
            held: BTreeMap::new(),
            seed: Seed::WaitingForLocal,
            seed_checked: 0,
            dates_through: 0,
            clock_waiting: false,
            replica: record::Replica::new(scope),
            queue: SavedQueueWrite::default(),
        }
    }

    fn kept(&self) -> Value {
        json!({
            "stream": self.stream,
            "pending": self.outbox.pending(),
            "held": self.held.values().collect::<Vec<_>>(),
            "seed": self.seed,
            "seed_checked": self.seed_checked,
            "dates_through": self.dates_through,
            "clock_waiting": self.clock_waiting,
            "revision": self.replica.revision,
            "observed": self.replica.observed,
            "items": self.replica.items.values().collect::<Vec<_>>(),
            "queue": self.queue,
        })
    }

    fn seed(&mut self, local: Local, enabled: bool) -> Result<(), record::SeedError> {
        if !matches!(self.seed, Seed::WaitingForLocal) {
            return Ok(());
        }
        let owner = record::SeedMark::from(self.outbox.scope());
        let start = record::LocalSeed {
            agreed_owner: local.choices_owned.then_some(owner),
            added_owner: local.added_owned.then_some(owner),
            choices: &local.choices,
            added: &local.added,
            legacy_account: local.waiting_tag.as_deref().map(|tag| record::AdoptedLogin { owner, tag }),
            now: local.now,
        };
        let seeded = self.outbox.bootstrap(None, enabled, Some(start))?.is_some();
        if seeded {
            let remaining = self.outbox.pending().len();
            self.seed = if remaining == 0 { Seed::Complete } else { Seed::Pending { remaining, held: false } };
        }
        Ok(())
    }

    fn apply_read(&mut self, scope: &FeatureScope, base: ReadBase, replies: Vec<ReadAnswer>) -> Result<(), BadMessage> {
        let mut start = record::Replica::new(self.outbox.scope());
        start.revision = base.revision;
        start.observed = base.observed;
        let mut catch_up = record::CatchUp::new(&start);
        let count = replies.len();
        if count == 0 {
            return Err(BadMessage::Form);
        }
        for (index, answer) in replies.into_iter().enumerate() {
            let page = checked(scope, account::read_reply::<record::Page>(answer.status, answer.body.as_bytes())?)?;
            if catch_up.take(page, &mut self.replica)? != (index + 1 == count) {
                return Err(BadMessage::Form);
            }
        }
        Ok(())
    }

    fn local_choice(&mut self, at: i64, change: Change) -> Result<(), BadMessage> {
        fn list(item: Option<&record::Item>) -> ListPrefs {
            match item {
                Some(record::Item::List { shuffle, sort, descending, sort_chosen, .. }) => ListPrefs {
                    shuffle: *shuffle,
                    sort: *sort as usize,
                    descending: *descending,
                    sort_chosen: *sort_chosen,
                    at: 0,
                },
                _ => ListPrefs::default(),
            }
        }
        let key = match &change {
            Change::Pin(id) | Change::Unpin(id) => record::Key::Pin(id.clone()),
            Change::Theme(_) => record::Key::Theme,
            Change::Shuffle { key, .. } | Change::Sort { key, .. } | Change::Usual { key } => record::Key::List(key.clone()),
        };
        let held = self.held.get(&key).and_then(|held| account::read::<record::Edit>(held.edit.get().as_bytes()).ok());
        let before = if self.outbox.pending().iter().any(|e| e.item().key() == key) {
            self.outbox.visible(&key, self.replica.items.get(&key))
        } else {
            held.as_ref().map(record::Edit::item).or_else(|| self.outbox.visible(&key, self.replica.items.get(&key)))
        };
        let item = match change {
            Change::Pin(key) => {
                if held.is_none() && matches!(before, Some(record::Item::Pin { rank: Some(_), .. })) {
                    return Ok(());
                }
                let max = self.replica.items.values().map(|v| v.edit.item())
                    .chain(self.outbox.pending().iter().map(record::Edit::item))
                    .filter_map(|item| match item {
                        record::Item::Pin { rank, .. } => *rank,
                        _ => None,
                    }).max();
                let rank = max.map_or(Some(0), |rank| rank.checked_add(1)).ok_or(BadMessage::Form)?;
                record::Item::Pin { key, rank: Some(rank) }
            }
            Change::Unpin(key) => record::Item::Pin { key, rank: None },
            Change::Theme(name) => record::Item::Theme { name },
            Change::Shuffle { key, on } => {
                let prefs = list(before);
                record::Item::List { key, shuffle: on, sort: prefs.sort as u32, descending: prefs.descending, sort_chosen: prefs.sort_chosen }
            }
            Change::Sort { key, sort, descending } => {
                record::Item::List {
                    key, shuffle: list(before).shuffle, sort: u32::try_from(sort).map_err(|_| BadMessage::Form)?,
                    descending, sort_chosen: true,
                }
            }
            Change::Usual { key } => record::Item::List { key, shuffle: false, sort: 0, descending: false, sort_chosen: false },
        };
        let edit = record::Edit::new(at, item)?;
        self.held.remove(&key);
        self.outbox.push(edit);
        Ok(())
    }

    fn notice(&self) -> Value {
        if self.clock_waiting {
            return json!("clock");
        }
        match self.held.values().next() {
            Some(held) => json!(held.reason),
            None => Value::Null,
        }
    }

    fn shown(&self) -> Value {
        // Partition the FIFO without changing order. Overlay each key with the
        // core's conflict rule without rescanning every pending edit for each row.
        let mut pending: BTreeMap<_, VecDeque<_>> = BTreeMap::new();
        for edit in self.outbox.pending() {
            pending.entry(edit.item().key()).or_default().push_back(edit.clone());
        }
        for key in self.replica.items.keys().chain(self.held.keys()) {
            pending.entry(key.clone()).or_default();
        }
        let mut pins = Vec::new();
        let mut theme = None;
        let mut lists = BTreeMap::new();
        let mut dates = Notes::new();
        for (key, group) in pending {
            let kept_here = group.is_empty().then(|| self.held.get(&key)).flatten()
                .and_then(|held| account::read::<record::Edit>(held.edit.get().as_bytes()).ok());
            let outbox = record::Outbox::restore(self.outbox.scope(), group);
            let before = self.replica.items.get(&key);
            let Some(item) = kept_here.as_ref().map(record::Edit::item).or_else(|| outbox.visible(&key, before)) else { continue };
            let at = kept_here.as_ref().map(record::Edit::changed_at)
                .or_else(|| before.filter(|v| std::ptr::eq(item, v.edit.item())).map(|v| v.edit.changed_at()))
                .or_else(|| outbox.pending().iter().find(|e| std::ptr::eq(item, e.item())).map(record::Edit::changed_at))
                .unwrap_or_default();
            match item {
                record::Item::Pin { .. } => pins.push(item.clone()),
                record::Item::Theme { name } => theme = Some(name.clone()),
                record::Item::List { key, shuffle, sort, descending, sort_chosen } => {
                    lists.insert(key.clone(), ListPrefs {
                        shuffle: *shuffle, sort: *sort as usize, descending: *descending, sort_chosen: *sort_chosen, at,
                    });
                }
                record::Item::Dates { playlist, song, dates: times } => {
                    dates.entry(playlist.clone()).or_default().insert(song.clone(), Note { times: times.clone(), at });
                }
            }
        }
        let ordered = (!pins.is_empty()).then(|| record::pin_order(&pins));
        json!({ "pins": ordered, "theme": theme, "lists": lists, "dates": dates })
    }

    fn abandon_queue(&mut self) {
        if let Some(identity) = self.stream.unresolved().filter(|id| id.operation == Operation::Queue) {
            self.stream.retire(identity);
            self.queue.flight = None;
        }
    }

    fn queue_reserve(
        &mut self, choice: u64, capture: Box<RawValue>, sent_at: i64, clock: Option<ClockReport>,
    ) -> Result<Value, BadMessage> {
        if choice == 0 {
            return Err(BadMessage::Form);
        }
        let payload = account::read::<queue::Capture>(capture.get().as_bytes())?;
        if self.stream.unresolved().is_some_and(|id| id.operation == Operation::Record) {
            return Ok(Value::Null);
        }
        if self.queue.flight.as_ref().is_some_and(|flight| {
            flight.choice != choice
                || account::read::<queue::Capture>(flight.capture.get().as_bytes()).ok().as_ref() != Some(&payload)
        }) {
            self.abandon_queue();
        }
        let write = self.stream.reserve(payload).map_err(|_| BadMessage::Form)?;
        self.queue.flight = Some(QueueFlight { choice, capture });
        let head = account::RequestHead { speaks: nexus_core::nexus::proto::SPEAKS, restore: self.stream.scope().restore };
        let clock = clock.map(ClockReport::checked).transpose()?;
        let body = account::encode(&queue::SaveRequest { head, write, sent_at, clock })?;
        post(SharingPost::QueueSave, body.bytes())
    }

    fn queue_finish(&mut self, scope: &FeatureScope, status: u16, body: &str) -> Result<Value, BadMessage> {
        let answer = checked(scope, account::read_reply::<queue::SaveAnswer>(status, body.as_bytes())?)?;
        let Some(disposition) = answer.finish_reservation(&mut self.stream) else {
            return Ok(Value::Null);
        };
        let flight = self.queue.flight.take().ok_or(BadMessage::Form)?;
        let after = match disposition {
            queue::AfterSave::Stored => "stored",
            queue::AfterSave::ReadQueue => "read_queue",
            queue::AfterSave::Refused => "refused",
        };
        if disposition != queue::AfterSave::Refused {
            self.queue.acknowledged_choice = Some(flight.choice);
        }
        Ok(json!({ "after": after, "choice": flight.choice, "revision": answer.revision }))
    }

    fn record_receipt(&mut self, scope: &FeatureScope, status: u16, body: &str) -> Result<&'static str, BadMessage> {
        let reply = account::read_reply::<record::WriteAnswer>(status, body.as_bytes())?;
        let answer = checked(scope, reply)?;
        let key = self.outbox.pending().front().map(|edit| edit.item().key()).ok_or(BadMessage::Form)?;
        let disposition = self.outbox.finish(&mut self.stream, &mut self.replica, answer)?;
        self.clock_waiting = disposition == record::Disposition::WaitForClock;
        let (word, terminal, refused) = match disposition {
            record::Disposition::Confirmed => {
                self.held.remove(&key);
                ("confirmed", true, false)
            }
            record::Disposition::WaitForClock => ("wait_for_clock", false, false),
            record::Disposition::ReserveAgain => ("reserve_again", false, false),
            record::Disposition::Hold { edit, reason } => {
                let edit = serde_json::value::to_raw_value(&edit).map_err(|_| BadMessage::Form)?;
                self.held.insert(key, Held { edit, reason });
                ("held", true, true)
            }
        };
        if terminal && let Seed::Pending { remaining, held } = &mut self.seed && *remaining != 0 {
            // The validated receipt advances durable seed progress with the
            // disposition, replica and outbox. A crash before that replace
            // replays the same reservation. No envelope is needed afterward.
            self.seed_checked = self.seed_checked.checked_add(1).ok_or(BadMessage::Form)?;
            *remaining -= 1;
            *held |= refused;
            if *remaining == 0 && !*held {
                self.seed = Seed::Complete;
            }
        }
        if word == "confirmed" && matches!(self.seed, Seed::Pending { remaining, .. } if remaining > 0) {
            return Ok("confirmed_seed");
        }
        Ok(word)
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Local {
    choices: Choices,
    choices_owned: bool,
    added: Notes,
    added_owned: bool,
    waiting_tag: Option<String>,
    now: i64,
}

#[derive(Deserialize)]
pub(super) struct Turn {
    owner: Owner,
    state: Option<Kept>,
    work: Work,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum Work {
    Open,
    Shown,
    OpenRead,
    Notice,
    Pending,
    ApplyRead { scope: FeatureScope, base: ReadBase, replies: Vec<ReadAnswer> },
    Choice { at: i64, change: crate::ChangeIn },
    Seed { local: Local, enabled: bool },
    Edit { edit: Value },
    Dates { batches: Vec<DateIntent> },
    Reserve { sent_at: i64 },
    Finish { scope: FeatureScope, status: u16, body: String },
    QueueAcknowledged,
    QueueAbandon,
    QueueForget,
    QueueReserve { choice: u64, capture: Value, sent_at: i64, clock: Option<ClockReport> },
    QueueFinish { scope: FeatureScope, status: u16, body: String },
}

#[derive(Deserialize)]
struct DateIntent {
    serial: u64,
    playlist: String,
    edits: BTreeMap<String, Note>,
}

#[derive(Deserialize)]
struct ReadBase {
    revision: Option<u64>,
    observed: u64,
}

#[derive(Deserialize)]
struct ReadAnswer {
    status: u16,
    body: String,
}

pub(super) fn step(Turn { owner, state, work }: Turn) -> Result<Value, BadMessage> {
    let scope = owner.scope()?;
    let mut state = match state {
        None => State::new(scope),
        Some(kept) => kept.open(scope)?,
    };
    let read = matches!(work, Work::ApplyRead { .. });
    let (_, mut result) = execute(&mut state, scope, work, true)?;
    if read && result.is_null() {
        result = state.shown();
    }
    if result.get("refused").is_some() {
        return Ok(json!({ "result": result }));
    }
    Ok(json!({ "state": state.kept(), "result": result }))
}

fn execute(state: &mut State, scope: Scope, work: Work, project: bool) -> Result<(bool, Value), BadMessage> {
    let mut changed = false;
    let before_stream = state.stream.unresolved();
    let result = match work {
        Work::Open => Value::Null,
        Work::Shown => if project { state.shown() } else { Value::Null },
        Work::Notice => state.notice(),
        Work::Pending => json!(!state.outbox.pending().is_empty()),
        Work::OpenRead => json!({
            "revision": state.replica.revision, "observed": state.replica.observed
        }),
        Work::ApplyRead { scope: feature, base, replies } => {
            if !feature.owns_write_scope(scope) {
                return Err(BadMessage::Form);
            }
            let before = state.reading();
            state.apply_read(&feature, base, replies)?;
            changed = state.reading() != before;
            if project && changed { state.shown() } else { Value::Null }
        }
        Work::Choice { at, change } => {
            let count = state.outbox.pending().len();
            state.local_choice(at, change.into())?;
            changed = count != state.outbox.pending().len();
            Value::Null
        }
        Work::Seed { local, enabled } => match state.seed(local, enabled) {
            Ok(()) => {
                changed = true;
                Value::Null
            }
            // Keep these words with the planning result. The phone's pin predates
            // the shared SeedError::words used by Windows.
            Err(error) => return Ok((false, json!({ "refused": match error {
                record::SeedError::TooMany => "This phone has more choices than the shared record can keep.",
                record::SeedError::Invalid(BadMessage::TooLarge) => "One choice on this phone is too large for the shared record.",
                record::SeedError::DuplicateKey => "This phone has a duplicate choice the shared record can't keep.",
                record::SeedError::WrongScope | record::SeedError::Invalid(_) => "This phone has choices the shared record can't use.",
            }}))),
        },
        Work::Edit { edit } => {
            let edit = serde_json::to_vec(&edit).map_err(|_| BadMessage::Form)?;
            state.outbox.push(account::read::<record::Edit>(&edit)?);
            changed = true;
            Value::Null
        }
        Work::Dates { batches } => {
            for batch in batches {
                if batch.serial <= state.dates_through {
                    continue;
                }
                for (song, note) in batch.edits {
                    let item = record::Item::Dates { playlist: batch.playlist.clone(), song, dates: note.times };
                    let edit = record::Edit::new(note.at, item)?;
                    // A date staged while the legacy workers drained may already be
                    // in the seed. Keep the pending number and take the local receipt.
                    if !state.outbox.pending().contains(&edit) {
                        state.held.remove(&edit.item().key());
                        state.outbox.push(edit);
                    }
                }
                state.dates_through = batch.serial;
                changed = true;
            }
            json!(state.dates_through)
        }
        Work::Reserve { .. } if state.queue.flight.is_some() => Value::Null,
        Work::Reserve { sent_at } => {
            let write = state.outbox.prepare(&mut state.stream).map_err(|_| BadMessage::Form)?;
            match write {
                None => Value::Null,
                Some(write) => {
                    let head = account::RequestHead { speaks: nexus_core::nexus::proto::SPEAKS, restore: scope.restore };
                    let body = account::encode(&record::WriteRequest { head, write, sent_at })?;
                    post(SharingPost::RecordWrite, body.bytes())?
                }
            }
        }
        Work::QueueAcknowledged => json!(state.queue.acknowledged_choice),
        Work::QueueAbandon => {
            state.abandon_queue();
            Value::Null
        }
        Work::QueueForget => {
            state.abandon_queue();
            changed = state.queue.flight.is_some() || state.queue.acknowledged_choice.is_some();
            state.queue = SavedQueueWrite::default();
            Value::Null
        }
        Work::QueueReserve { choice, capture, sent_at, clock } => {
            let capture = serde_json::value::to_raw_value(&capture).map_err(|_| BadMessage::Form)?;
            state.queue_reserve(choice, capture, sent_at, clock)?
        }
        Work::QueueFinish { scope: feature, status, body } => {
            if !feature.owns_write_scope(scope) {
                return Err(BadMessage::Form);
            }
            state.queue_finish(&feature, status, &body)?
        }
        Work::Finish { scope: feature, status, body } => {
            if !feature.owns_write_scope(scope) {
                return Err(BadMessage::Form);
            }
            let receipt = state.record_receipt(&feature, status, &body)?;
            changed = true;
            json!(receipt)
        }
    };
    Ok((changed || before_stream != state.stream.unresolved(), result))
}

/// One parsed checkpoint per open Android profile. Kotlin owns durability and drops a
/// handle after a failed or superseded turn, before the result can be used.
static OPEN: Mutex<BTreeMap<u64, State>> = Mutex::new(BTreeMap::new());

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub(super) enum Resident {
    Open { id: u64, owner: Owner, base: Option<Value> },
    Replay { id: u64, entries: Vec<Entry> },
    Turn { id: u64, entry: Entry },
    Snapshot { id: u64 },
    Close { id: u64 },
}

#[derive(Deserialize)]
pub(super) struct Entry {
    owner: Owner,
    work: Work,
}

fn apply(state: &mut State, entry: Entry, project: bool) -> Result<(bool, Value), BadMessage> {
    let scope = entry.owner.scope()?;
    let carried = state.carry(scope)?;
    let (changed, result) = execute(state, scope, entry.work, project)?;
    Ok((changed || carried, result))
}

pub(super) fn resident(input: Resident) -> Result<Value, BadMessage> {
    // A JNI panic is caught by the bridge. An uncommitted state is discarded by
    // Android on that path, so the other profiles can still use their own state.
    let mut open = OPEN.lock().unwrap_or_else(|error| error.into_inner());
    match input {
        Resident::Open { id, owner, base } => {
            let scope = owner.scope()?;
            let state = match base {
                Some(value) => serde_json::from_value::<Kept>(value)
                    .map_err(|_| BadMessage::Form)?.open(scope)?,
                None => State::new(scope),
            };
            open.insert(id, state);
            Ok(Value::Null)
        }
        Resident::Replay { id, entries } => {
            let state = open.get_mut(&id).ok_or(BadMessage::Form)?;
            for entry in entries {
                apply(state, entry, false)?;
            }
            Ok(json!({ "owner": state.stream.scope() }))
        }
        Resident::Turn { id, entry } => {
            let state = open.get_mut(&id).ok_or(BadMessage::Form)?;
            let seeding = matches!(state.seed, Seed::Pending { remaining, .. } if remaining != 0);
            let (changed, result) = apply(state, entry, true)?;
            let seed_active = matches!(state.seed, Seed::Pending { remaining, .. } if remaining != 0);
            Ok(json!({
                "changed": changed, "result": result,
                "seed_finished": seeding && !seed_active,
                "seed_active": seed_active,
            }))
        }
        Resident::Snapshot { id } => Ok(open.get(&id).ok_or(BadMessage::Form)?.kept()),
        Resident::Close { id } => {
            open.remove(&id);
            Ok(Value::Null)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const BACKEND: &str = "11111111111111111111111111111111";
    const NOW: i64 = 1_800_000_000;

    fn owner(restore: u64) -> Value {
        json!({ "backend": BACKEND, "account": 7, "device": 3, "restore": restore })
    }

    fn work(state: Value, restore: u64, work: Value) -> Result<Value, BadMessage> {
        let input = json!({
            "step": "record_state",
            "turn": { "owner": owner(restore), "state": state, "work": work }
        });
        run(serde_json::from_str(&input.to_string()).unwrap())
    }

    fn seed(owned: bool, waiting_tag: Option<&str>, enabled: bool) -> Value {
        json!({
            "kind": "seed",
            "enabled": enabled,
            "local": {
                "now": NOW,
                "choices_owned": owned,
                "added_owned": owned,
                "waiting_tag": waiting_tag,
                "choices": {
                    "agreed": { "pins": ["old"], "pins_at": NOW - 50, "theme": "Violet" },
                    "waiting": [
                        { "id": 1, "account": "adopted", "change": { "Unpin": "old" } },
                        { "id": 2, "account": "another", "change": { "Pin": "foreign" } }
                    ],
                    "next": 3
                },
                "added": { "list": { "song": { "at": NOW - 10, "times": [0, NOW - 35, NOW - 20] } } }
            }
        })
    }

    fn reserve(state: Value, restore: u64, sent_at: i64) -> (Value, record::WriteRequest) {
        let turn = work(state, restore, json!({ "kind": "reserve", "sent_at": sent_at })).unwrap();
        assert_eq!(turn["result"]["path"], SharingPost::RecordWrite.path());
        let body = turn["result"]["body"].as_str().unwrap();
        (turn["state"].clone(), account::read(body.as_bytes()).unwrap())
    }

    fn confirmed(write: record::WriteRequest, revision: u64) -> Value {
        let number = write.write.number;
        let identity = write.write.identity().unwrap();
        let restore = write.head.restore;
        let body = json!({
            "done": {
                "result": {
                    "identity": identity,
                    "floor": number,
                    "revision": revision,
                    "outcome": { "winner": {
                        "edit": write.write.payload, "device": 3, "restore": restore, "number": number
                    }}
                },
                "receipt": {
                    "stamp": {
                        "backend": BACKEND, "restore": restore, "account": 7,
                        "life": 1, "change": revision, "tag": "22".repeat(32)
                    },
                    "music_login_count": 0
                }
            }
        });
        json!({
            "kind": "finish",
            "scope": { "backend": BACKEND, "account": 7, "restore": restore, "life": 1 },
            "status": 200,
            "body": body.to_string()
        })
    }

    #[test]
    fn only_owned_dated_choices_and_waiting_intents_seed() {
        for turn in [seed(false, None, true), seed(true, Some("adopted"), false)] {
            let opened = work(Value::Null, 2, turn).unwrap();
            assert_eq!(opened["state"]["seed"], "waiting_for_local");
            assert_eq!(opened["state"]["pending"], json!([]));
        }
        let started = work(Value::Null, 2, seed(true, Some("adopted"), true)).unwrap();
        assert_eq!(started["state"]["seed"]["pending"]["remaining"], 2);
        let pending = started["state"]["pending"].as_array().unwrap();
        assert_eq!(pending[0]["item"], json!({ "kind": "pin", "key": "old", "rank": null }));
        assert_eq!(pending[1]["item"]["dates"], json!([0, NOW - 35, NOW - 20]));
    }

    #[test]
    fn a_refused_plan_returns_words_without_a_checkpoint() {
        let mut local = seed(true, Some("adopted"), true);
        local["local"]["added"]["list"]["song"]["times"] = json!(vec![NOW; 200]);
        let refused = work(Value::Null, 2, local).unwrap();
        assert_eq!(refused["result"]["refused"], "One choice on this phone is too large for the shared record.");
        assert!(refused.get("state").is_none());
    }

    #[test]
    fn a_kill_before_ack_retains_the_reservation_and_never_seeds_twice() {
        let started = work(Value::Null, 2, seed(true, Some("adopted"), true)).unwrap();
        let pending = work(started["state"].clone(), 2, json!({"kind": "pending"})).unwrap();
        assert_eq!(pending["result"], true);
        assert_eq!(pending["state"], started["state"]);
        let (durable, sent) = reserve(started["state"].clone(), 2, NOW);
        let resumed = work(durable, 2, seed(true, Some("adopted"), true)).unwrap();
        let (durable, replay) = reserve(resumed["state"].clone(), 2, NOW + 4);
        assert_eq!(sent.write.identity().unwrap(), replay.write.identity().unwrap());
        assert_ne!(sent.sent_at, replay.sent_at);

        let ack = confirmed(replay, 5);
        let settled = work(durable, 2, ack.clone()).unwrap();
        assert_eq!(settled["result"], "confirmed_seed");
        assert_eq!(settled["state"]["seed"]["pending"]["remaining"], 1);
        assert_eq!(settled["state"]["seed_checked"], 1);
        assert!(settled["state"].get("seed_receipts").is_none());
        assert!(work(settled["state"].clone(), 2, ack).is_err());

        let (durable, last) = reserve(settled["state"].clone(), 2, NOW + 6);
        let settled = work(durable, 2, confirmed(last, 6)).unwrap();
        assert_eq!(settled["result"], "confirmed");
        assert_eq!(settled["state"]["seed"], "complete");
        assert_eq!(settled["state"]["seed_checked"], 2);
        assert_eq!(settled["state"]["items"].as_array().unwrap().len(), 2);
        assert_eq!(work(settled["state"].clone(), 2, json!({"kind": "pending"})).unwrap()["result"], false);
    }

    #[test]
    fn clock_and_held_choices_survive_reopening_with_their_reason() {
        let started = work(Value::Null, 2, json!({ "kind": "choice", "at": NOW, "change": {
            "kind": "theme", "name": "Ocean"
        }})).unwrap();
        let (durable, sent) = reserve(started["state"].clone(), 2, NOW);
        let refusal = |sent, reason| {
            let mut result = confirmed(sent, 1);
            let mut body: Value = serde_json::from_str(result["body"].as_str().unwrap()).unwrap();
            body["done"]["result"]["outcome"] = json!({ "refused": reason });
            result["body"] = json!(body.to_string());
            result
        };
        let clock = work(durable, 2, refusal(sent, "clock")).unwrap();
        assert_eq!(work(clock["state"].clone(), 2, json!({"kind":"notice"})).unwrap()["result"], "clock");
        let (durable, sent) = reserve(clock["state"].clone(), 2, NOW);
        let held = work(durable, 2, refusal(sent, "account_full")).unwrap();
        assert_eq!(work(held["state"].clone(), 2, json!({"kind":"notice"})).unwrap()["result"], "account_full");
        assert_eq!(work(held["state"].clone(), 2, json!({"kind":"shown"})).unwrap()["result"]["theme"], "Ocean");
    }

    #[test]
    fn restore_drops_confirmed_rows_and_carries_the_pending_head() {
        let started = work(Value::Null, 2, seed(true, Some("adopted"), true)).unwrap();
        let (durable, first) = reserve(started["state"].clone(), 2, NOW);
        let settled = work(durable, 2, confirmed(first, 5)).unwrap();
        let (durable, pending) = reserve(settled["state"].clone(), 2, NOW + 1);
        let (restored, sent) = reserve(durable.clone(), 3, NOW + 5);
        assert_eq!(sent.write.payload, pending.write.payload);
        assert_eq!(sent.write.number.get(), 1);
        assert_eq!(sent.write.scope.restore, 3);
        assert_eq!(restored["items"], json!([]));
        assert_eq!(restored["observed"], 0);
        assert_eq!(restored["seed"]["pending"]["remaining"], 1);
        assert!(work(durable, 1, json!({ "kind": "open" })).is_err());
    }

    #[test]
    fn a_losing_queue_receipt_advances_the_shared_stream_and_requests_one_read() {
        let capture = json!({
            "queue": { "ids": ["song"], "current": "song", "index": 0, "position_ms": 333, "queued": 0, "context": "" },
            "observed_revision": 4, "claimed_at": NOW, "captured_at": NOW + 3,
            "sounding": false, "place": null
        });
        let queue = json!({ "kind": "queue_reserve", "choice": 18, "capture": capture, "sent_at": NOW + 3, "clock": null });
        let started = work(Value::Null, 2, seed(true, Some("adopted"), true)).unwrap();
        let (durable, first) = reserve(started["state"].clone(), 2, NOW);
        let occupied = work(durable.clone(), 2, queue.clone()).unwrap();
        assert!(occupied["result"].is_null());
        let receipt = work(durable, 2, confirmed(first, 5)).unwrap();
        let queued = work(receipt["state"].clone(), 2, queue).unwrap();
        let body = queued["result"]["body"].as_str().unwrap();
        let save = account::read::<queue::SaveRequest>(body.as_bytes()).unwrap();
        assert_eq!(save.write.number.get(), 2);
        let before_ack = queued["state"].clone();
        let reply = json!({
            "kind": "queue_finish",
            "scope": { "backend": BACKEND, "account": 7, "restore": 2, "life": 1 },
            "status": 200,
            "body": json!({
                "done": {
                    "result": {
                        "identity": save.write.identity().unwrap(), "floor": 2, "revision": 6,
                        "outcome": { "other": {
                            "device": 4, "claimed_at": { "earliest": NOW + 1, "latest": NOW + 2 }, "saved_at": NOW + 3
                        }}
                    },
                    "receipt": {
                        "stamp": { "backend": BACKEND, "restore": 2, "account": 7, "life": 1, "change": 6, "tag": "22".repeat(32) },
                        "music_login_count": 0
                    }
                }
            }).to_string()
        });
        let settled = work(before_ack, 2, reply.clone()).unwrap();
        assert_eq!(settled["result"], json!({ "after": "read_queue", "choice": 18, "revision": 6 }));
        assert_eq!(settled["state"]["queue"]["acknowledged_choice"], 18);
        let duplicate = work(settled["state"].clone(), 2, reply).unwrap();
        assert!(duplicate["result"].is_null());
        let (_, next) = reserve(duplicate["state"].clone(), 2, NOW + 4);
        assert_eq!(next.write.number.get(), 3);
    }

    #[test]
    fn dated_intents_cross_the_files_once_and_keep_duplicate_song_dates() {
        let state = work(Value::Null, 5, json!({ "kind": "open" })).unwrap()["state"].clone();
        let dates = json!({
            "kind": "dates",
            "batches": [{ "serial": 1, "playlist": "road", "edits": {
                "twice": { "times": [100, 200], "at": 200 }
            }}]
        });
        let first = work(state, 5, dates.clone()).unwrap();
        assert_eq!(first["result"], 1);
        assert_eq!(first["state"]["pending"].as_array().unwrap().len(), 1);
        let again = work(first["state"].clone(), 5, dates).unwrap();
        assert_eq!(again["state"], first["state"]);
        let shown = work(again["state"].clone(), 5, json!({ "kind": "shown" })).unwrap();
        assert_eq!(shown["result"]["dates"]["road"]["twice"]["times"], json!([100, 200]));
    }

}
