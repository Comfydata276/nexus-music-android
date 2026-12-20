use super::{invalid, private_directory, read, replace, replace_file, to_value, version};
use nexus_core::nexus::{
    account::DeviceKind,
    events::{self, EventId, Kind, Loss, LossCounts, Outcome, Placed, Record},
    proto::BackendId,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    cell::RefCell,
    collections::{BTreeMap, HashMap, HashSet},
    fs::{self, File, OpenOptions},
    io::{self, Write},
    path::{Path, PathBuf},
};

#[derive(Clone, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub(super) struct Account {
    pub(super) backend_id: String,
    pub(super) account: u64,
}

impl Account {
    pub(super) fn key(&self) -> io::Result<String> {
        if BackendId::from_hex(&self.backend_id).is_none() || self.account == 0 {
            return Err(invalid(()));
        }
        Ok(format!("{}/{}", self.backend_id, self.account))
    }
}

#[derive(Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub(super) struct Scope {
    pub(super) account: Account,
    pub(super) life: u64,
}

#[derive(Deserialize)]
pub(super) struct Request {
    root: PathBuf,
    #[serde(flatten)]
    action: Action,
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum Action {
    Inspect {},
    Continuation { scope: Scope, song_id: String },
    Activate { scope: Scope, now: u64 },
    LegacyAfterRecap { scope: Scope },
    Append { records: Vec<Capture>, lost: u64, active: Option<Scope>, now: u64 },
    Change { effect: Change, active: Option<Scope>, now: u64 },
    Recent { scope: Scope, through: u64 },
    Read { account: Account, life: u64, from_sequence: u64, max_events: usize, max_bytes: usize, through: u64 },
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum Change {
    Taken { account: Account, life: u64, ids: Vec<String>, at_ms: u64 },
    Refused { account: Account, life: u64, ids: Vec<String> },
    LifeMoved { account: Account, life: u64 },
    ResendAll { backend_id: String },
}

#[derive(Deserialize)]
struct Capture {
    scope: Scope,
    id: String,
    at: u64,
    data: Observation,
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum Observation {
    Open { version: String },
    Start {
        song_id: String, title: String, artist: String, album: String,
        #[serde(default)]
        genre_names: Vec<String>,
        #[serde(default)]
        legacy_genre: String,
        from: events::PlayedFrom, began: events::Began, sound: events::Sound, position_ms: u32,
    },
    Stop {
        start: String, position_ms: u32, duration_ms: Option<u32>, heard_ms: u32, why: events::Stopped,
    },
    Pause { start: String, position_ms: u32 },
    Resume { start: String, position_ms: u32 },
    Seek { start: String, from_ms: u32, to_ms: u32 },
    Search { words: String, found: u32, requests: bool },
    Fault { fault: events::Fault, #[serde(default = "one_fault")] count: u32 },
    Position { start: String, position_ms: u32 },
}

fn one_fault() -> u32 { 1 }

impl Observation {
    pub(super) fn kind(self) -> io::Result<Kind> {
        Ok(match self {
            Self::Open { version: app } => Kind::Open { version: version(&app), device: DeviceKind::Phone },
            Self::Start { song_id, title, artist, album, genre_names, legacy_genre, from, began, sound, position_ms } =>
                Kind::Start {
                    song_id, title, artist, album, from, began, sound, position_ms,
                    genres: events::recorded_genres(genre_names.iter().map(String::as_str), &legacy_genre),
                },
            Self::Stop { start, position_ms, duration_ms, heard_ms, why } =>
                Kind::Stop { start: id(&start)?, position_ms: Some(position_ms), duration_ms, heard_ms: Some(heard_ms), why },
            Self::Pause { start, position_ms } => Kind::Pause { start: id(&start)?, position_ms },
            Self::Resume { start, position_ms } => Kind::Resume { start: id(&start)?, position_ms },
            Self::Seek { start, from_ms, to_ms } => Kind::Seek { start: id(&start)?, from_ms, to_ms },
            Self::Search { words, found, requests } => Kind::Search {
                words, found, where_: if requests { events::SearchedIn::Requests } else { events::SearchedIn::Library },
            },
            Self::Fault { fault, count } => Kind::Fault { fault, count },
            Self::Position { .. } => return Err(invalid(())),
        })
    }
}

fn id(text: &str) -> io::Result<EventId> {
    EventId::from_hex(text).ok_or_else(|| invalid(()))
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default)]
struct State {
    reserved: u64,
    loss: LossCounts,
    accounts: BTreeMap<String, AccountState>,
    repairs: Vec<Repair>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default)]
struct AccountState {
    life: u64,
    settled: BTreeMap<u64, Settled>,
    #[serde(rename = "position", skip_serializing)]
    old_position: Option<(String, u32)>,
    /// Kept when pruning so the active play does not expire with its sent event file.
    #[serde(skip_serializing_if = "Option::is_none")]
    last_play: Option<LastPlay>,
}

#[derive(Clone, Serialize, Deserialize)]
struct LastPlay {
    sequence: u64,
    id: EventId,
    song: String,
    stopped: bool,
}

#[derive(Clone, Serialize, Deserialize)]
struct Settled {
    outcome: Outcome,
    at: u64,
}

#[derive(Clone, Serialize, Deserialize)]
struct Repair {
    scope: Scope,
    first: u64,
    remove: bool,
    #[serde(default)]
    scratch: bool,
    #[serde(default)]
    position: bool,
}

#[derive(Default)]
struct Catalog {
    segments: BTreeMap<u64, Segment>,
}

struct Segment {
    bytes: usize,
    events: Vec<Placed>,
}

impl Scope {
    pub(super) fn folder(&self, root: &Path) -> io::Result<PathBuf> {
        Ok(root.join(self.account.key()?).join(self.life.to_string()))
    }
    fn position(&self, root: &Path) -> io::Result<PathBuf> {
        Ok(self.folder(root)?.join("position.json"))
    }

    fn segment(&self, root: &Path, first: u64) -> io::Result<PathBuf> {
        Ok(self.folder(root)?.join(format!("{first}.events")))
    }
}

const STATE_BYTES: usize = 64 * 1024 * 1024;
fn load(root: &Path) -> io::Result<State> {
    match read(&root.join("state.json"), STATE_BYTES) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(invalid),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(State::default()),
        Err(e) => Err(e),
    }
}

/// The second copy of the shipped reservation, beside `state.json` (an older app ignores it).
const COPY: &str = "reserved.json";

/// The copy: `Ok(None)` when there is none, an error when it cannot be read.
fn load_copy(root: &Path) -> io::Result<Option<u64>> {
    match read(&root.join(COPY), 32) {
        Ok(bytes) => serde_json::from_slice(&bytes).map(Some).map_err(invalid),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error),
    }
}

/// The shipped reservation, for the recap writer's own rebuild.
pub(super) fn reserved(root: &Path) -> io::Result<u64> {
    with_writer(root, |writer| Ok(writer.state.reserved))
}

/// A state for files whose `state.json` cannot be read: the reservation is the highest
/// number in the shipped files (the recap journal's is added by the caller), and each
/// account's life is its newest folder. Settlements and loss counts are not known: the
/// rows are sent again, and the server keeps each id once.
fn rebuild(root: &Path) -> io::Result<State> {
    let mut state = State::default();
    for backend in fs::read_dir(root)? {
        let backend = backend?;
        if !backend.file_type()?.is_dir() { continue; }
        let Some(backend_id) = backend.file_name().to_str().map(str::to_owned) else { continue };
        for account in fs::read_dir(backend.path())? {
            let account = account?;
            let Some(number) = account.file_name().to_str().and_then(|raw| raw.parse::<u64>().ok()) else { continue };
            let Ok(key) = (Account { backend_id: backend_id.clone(), account: number }).key() else { continue };
            if !account.file_type()?.is_dir() { continue; }
            let mut newest = None;
            for life in fs::read_dir(account.path())? {
                let life = life?;
                let Some(number) = life.file_name().to_str().and_then(|raw| raw.parse::<u64>().ok()) else { continue };
                if !life.file_type()?.is_dir() { continue; }
                newest = newest.max(Some(number));
                for first in segment_numbers(&life.path(), "events")? {
                    state.reserved = state.reserved.max(first);
                    if let Ok((file, _)) = event_file(&life.path().join(format!("{first}.events"))) {
                        state.reserved = state.reserved.max(file.events.iter().map(Placed::sequence).max().unwrap_or(0));
                    }
                }
            }
            if let Some(life) = newest {
                state.accounts.insert(key, AccountState { life, ..AccountState::default() });
            }
        }
    }
    Ok(state)
}

pub(super) fn segment_numbers(folder: &Path, extension: &str) -> io::Result<Vec<u64>> {
    let entries = match fs::read_dir(folder) {
        Ok(entries) => entries,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => return Err(e),
    };
    let mut numbers = Vec::new();
    for entry in entries {
        let path = entry?.path();
        if path.extension().is_some_and(|ext| ext == extension)
            && let Some(number) = path.file_stem().and_then(|n| n.to_str()).and_then(|n| n.parse().ok())
        {
            numbers.push(number);
        }
    }
    numbers.sort_unstable();
    Ok(numbers)
}

pub(super) fn remove(path: &Path) -> io::Result<()> {
    match fs::remove_file(path) {
        Ok(()) => File::open(path.parent().ok_or_else(|| invalid(()))?)?.sync_all(),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(error),
    }
}

fn event_file(path: &Path) -> io::Result<(events::JournalFile, usize)> {
    let bytes = read(path, events::FILE_BYTES)?;
    Ok((events::read_file(&bytes).map_err(invalid)?, bytes.len()))
}

struct Writer {
    root: PathBuf,
    state: State,
    through: u64,
    catalogs: HashMap<Scope, Catalog>,
    uncertain: HashSet<PathBuf>,
    recovered: HashSet<Scope>,
    unwritten: u64,
    /// Lives whose retention the recap writer plans, over both journals at once.
    recap_owned: HashSet<Scope>,
    /// What `reserved.json`, the second copy of the reservation, holds on disk (0: none).
    copy: u64,
}

impl Writer {
    fn open(root: PathBuf) -> io::Result<Self> {
        private_directory(&root)?;
        let recap_root = root.with_file_name(events::recap::JOURNAL_DIRECTORY);
        // The second copy of the reservation, rewritten at every raise. An older app put back
        // over these files raises only `state.json`, so a readable state always wins over it.
        let copy = load_copy(&root);
        // A state that cannot be read (or is gone while its copy is not) is rebuilt, never
        // below a number this phone used: the copy, the files left in both journals and the
        // recap reservation, the highest. With no readable copy there is no such bound: this
        // fails, every write fails aloud, and the phone counts each one as a loss.
        let copied = copy.as_ref().ok().copied().flatten();
        let read = root.join("state.json").exists().then(|| load(&root));
        let (state, rebuilt) = match (read, &copy) {
            (Some(Ok(state)), _) => (state, false),
            (Some(Err(error)), _) if error.kind() != io::ErrorKind::InvalidData => return Err(error),
            // No state and no copy: a fresh start, not an unreadable one. Files left without
            // their state (none on a fresh start) still bound the numbers.
            (None, Ok(None)) => {
                let state = rebuild(&root)?;
                let found = state.reserved > 0 || !state.accounts.is_empty();
                (state, found)
            }
            (_, Ok(Some(copy))) => {
                let mut state = rebuild(&root)?;
                state.reserved = state.reserved.max(*copy);
                (state, true)
            }
            _ => return Err(invalid(())),
        };
        let through = state.reserved;
        let mut writer = Self { root, state, through, catalogs: HashMap::new(), uncertain: HashSet::new(), recovered: HashSet::new(), unwritten: 0, recap_owned: HashSet::new(), copy: copied.unwrap_or(0) };
        // The reservation covers the recap journal's from the start, so an older app put back
        // over this data can never reuse a recap number, even when nothing is recorded first.
        let recap = super::recap::reserved_on_disk(&recap_root);
        if rebuilt || recap > writer.state.reserved {
            let mut state = writer.state.clone();
            state.reserved = state.reserved.max(recap);
            writer.commit(state)?;
            writer.through = writer.state.reserved;
        }
        // A copy missing, unreadable, or behind the state (after an older app) is brought up
        // to it: written even at 0, so a state damaged later always has its bound.
        if copied.is_none() || writer.copy < writer.state.reserved { writer.keep_copy(writer.state.reserved)?; }
        writer.repair()?;
        Ok(writer)
    }

    /// The copy is written before the state it covers, so it is never behind a raise.
    fn keep_copy(&mut self, reserved: u64) -> io::Result<()> {
        replace(&self.root.join(COPY), &serde_json::to_vec(&reserved).map_err(invalid)?)?;
        self.copy = reserved;
        Ok(())
    }

    fn commit(&mut self, state: State) -> io::Result<()> {
        let bytes = serde_json::to_vec(&state).map_err(invalid)?;
        if bytes.len() > STATE_BYTES {
            return Err(invalid(()));
        }
        if state.reserved > self.copy { self.keep_copy(state.reserved)?; }
        replace(&self.root.join("state.json"), &bytes)?;
        self.state = state;
        Ok(())
    }

    fn repair(&mut self) -> io::Result<()> {
        if self.state.repairs.is_empty() {
            return Ok(());
        }
        for repair in &self.state.repairs {
            let path = if repair.position { repair.scope.position(&self.root)? }
                else { repair.scope.segment(&self.root, repair.first)? };
            if repair.remove {
                if !repair.scratch { remove(&path)?; }
                remove(&path.with_extension("next"))?;
            } else {
                let (file, _) = event_file(&path)?;
                if file.skipped_lines > 0 {
                    let mut bytes = events::file_header(file.life).map_err(invalid)?;
                    for event in file.events {
                        bytes.extend(event.line().map_err(invalid)?);
                    }
                    replace(&path, &bytes)?;
                }
            }
            self.catalogs.remove(&repair.scope);
        }
        let mut state = self.state.clone();
        state.repairs.clear();
        self.commit(state)
    }

    fn set_life(&mut self, scope: &Scope) -> io::Result<bool> {
        let key = scope.account.key()?;
        let prior = self.state.accounts.get(&key).map(|a| a.life);
        if prior.is_some_and(|life| life > scope.life) {
            return Ok(false);
        }
        if prior != Some(scope.life) {
            let mut state = self.state.clone();
            state.accounts.insert(key.clone(), AccountState { life: scope.life, ..AccountState::default() });
            let folder = self.root.join(key);
            if folder.exists() {
                for dir in fs::read_dir(folder)? {
                    let dir = dir?;
                    let Some(life) = dir.file_name().to_str().and_then(|name| name.parse().ok()) else { continue };
                    if life == scope.life { continue; }
                    let older = Scope { account: scope.account.clone(), life };
                    let position = older.position(&self.root)?;
                    if position.exists() || position.with_extension("next").exists() {
                        state.repairs.push(Repair { scope: older.clone(), first: 0, remove: true, scratch: false, position: true });
                    }
                    for extension in ["events", "next"] {
                        for first in segment_numbers(&dir.path(), extension)? {
                            state.repairs.push(Repair { scope: older.clone(), first, remove: true, scratch: extension == "next", position: false });
                        }
                    }
                }
            }
            self.commit(state)?;
            self.repair()?;
        }
        Ok(true)
    }

    fn catalog(&mut self, scope: &Scope) -> io::Result<()> {
        self.repair()?;
        if self.catalogs.contains_key(scope) {
            return Ok(());
        }
        let mut catalog = Catalog::default();
        let mut state = self.state.clone();
        let folder = scope.folder(&self.root)?;
        for first in segment_numbers(&folder, "next")? {
            // An interrupted first rename has no sibling. Replacement scratch for an
            // existing file adds no new event and must not count the file again.
            if !scope.segment(&self.root, first)?.exists() {
                state.loss.add(Loss::LineFull, 1);
            }
            state.repairs.push(Repair { scope: scope.clone(), first, remove: true, scratch: true, position: false });
        }
        for first in segment_numbers(&folder, "events")? {
            let path = scope.segment(&self.root, first)?;
            if self.uncertain.contains(&path) {
                File::open(&path)?.sync_all()?;
                self.uncertain.remove(&path);
            }
            match event_file(&path) {
                Ok((file, bytes)) if file.life == scope.life => {
                    if file.skipped_lines != 0 {
                        state.loss.add(Loss::LineFull, file.skipped_lines as u64);
                        state.repairs.push(Repair { scope: scope.clone(), first, remove: false, scratch: false, position: false });
                    }
                    catalog.segments.insert(first, Segment { bytes, events: file.events });
                }
                Ok(_) => return Err(invalid(())),
                Err(error) if error.kind() == io::ErrorKind::InvalidData => {
                    // A crash before the first header's newline left no committed line.
                    state.loss.add(Loss::LineFull, 1);
                    state.repairs.push(Repair { scope: scope.clone(), first, remove: true, scratch: false, position: false });
                }
                Err(error) => return Err(error),
            }
        }
        if !state.repairs.is_empty() {
            self.commit(state)?;
            self.repair()?;
            return self.catalog(scope);
        }
        self.catalogs.insert(scope.clone(), catalog);
        Ok(())
    }

    fn append(&mut self, scope: &Scope, record: Record) -> io::Result<()> {
        self.catalog(scope)?;
        let sequence = events::next_sequence(self.through).ok_or_else(|| invalid(()))?;
        if sequence > self.state.reserved {
            let mut state = self.state.clone();
            state.reserved = sequence.saturating_add(63);
            self.commit(state)?;
        }
        self.through = sequence;
        let event = record.place(sequence).map_err(invalid)?;
        let catalog = self.catalogs.get_mut(scope).unwrap();
        let last = catalog.segments.last_key_value();
        let tail = last.map(|(_, tail)| events::FileTail { life: scope.life, bytes: tail.bytes, last_byte: b'\n' });
        let append = events::append(scope.life, tail, &event).map_err(invalid)?;
        let first = if append.new_file { sequence } else { *last.unwrap().0 };
        let path = scope.segment(&self.root, first)?;
        let old_len = if append.new_file { 0 } else { last.unwrap().1.bytes };
        let result = (|| {
            if append.new_file {
                private_directory(path.parent().ok_or_else(|| invalid(()))?)?;
                // Publish a first segment atomically so a failed header never looks like an event.
                replace(&path, &append.bytes)
            } else {
                let mut file = OpenOptions::new().append(true).open(&path)?;
                file.write_all(&append.bytes)?;
                file.sync_all()
            }
        })();
        if let Err(error) = result {
            // If the kernel accepted the full line, a later scan decides whether it survived.
            // A partial line is also counted by that scan, once its repair intent is kept.
            if fs::metadata(&path).is_ok_and(|m| m.len() > old_len as u64) {
                self.catalogs.remove(scope);
                self.uncertain.insert(path);
                return Ok(());
            }
            if append.new_file && path.with_extension("next").exists() {
                self.catalogs.remove(scope);
                return Ok(()); // The scan records the orphaned first append exactly once.
            }
            return Err(error);
        }
        let segment = catalog.segments.entry(first).or_insert_with(|| Segment { bytes: 0, events: Vec::new() });
        segment.bytes += append.bytes.len();
        segment.events.push(event);
        Ok(())
    }

    fn activate(&mut self, scope: &Scope, now: u64) -> io::Result<bool> {
        if !self.set_life(scope)? { return Ok(false); }
        self.catalog(scope)?;
        if self.recovered.contains(scope) { return Ok(true); }
        let open = open_plays(self.catalogs[scope].segments.values().flat_map(|s| &s.events));
        let key = scope.account.key()?;
        let checkpoint: Option<(String, u32)> = read(&scope.position(&self.root)?, 128).ok()
            .and_then(|bytes| serde_json::from_slice(&bytes).ok())
            .or_else(|| self.state.accounts[&key].old_position.clone());
        let position = checkpoint.and_then(|(start, ms)| Some((id(&start).ok()?, ms)));
        // Recovery runs once per process/scope. New IDs are made on the writer thread.
        for start in open {
            let new_id = random_id().ok_or_else(|| invalid(()))?;
            let stop = events::end_open_start(start, position, new_id, now).map_err(invalid)?;
            self.append(scope, stop)?;
        }
        self.catalog(scope)?;
        self.recovered.insert(scope.clone());
        self.prune(scope, now)?;
        Ok(true)
    }

    fn append_batch(&mut self, records: Vec<Capture>, lost: u64, now: u64) -> u64 {
        let mut dirty = HashSet::new();
        let mut positions = HashMap::new();
        let mut records = records.into_iter().peekable();
        while let Some(mut capture) = records.next() {
            let scope = capture.scope;
            let mut observation_count = 1;
            if let Observation::Fault { fault, count } = &mut capture.data {
                while let Some(next) = records.peek() {
                    let Observation::Fault { fault: other, count: extra } = &next.data else { break };
                    if *fault != *other || scope != next.scope { break; }
                    *count = count.saturating_add(*extra);
                    records.next();
                }
                observation_count = u64::from(*count);
            }
            let position_only = matches!(&capture.data, Observation::Position { .. });
            let result = (|| {
                let key = scope.account.key()?;
                if self.state.accounts.get(&key).is_some_and(|a| a.life > scope.life) {
                    return Ok(()); // Deletion retires these deliberately.
                }
                if !self.activate(&scope, now)? { return Ok(()); }
                if let Observation::Position { start, position_ms } = capture.data {
                    positions.insert(scope.clone(), (start, position_ms));
                    return Ok(());
                }
                let record = Record::new(id(&capture.id)?, capture.at, capture.data.kind()?).map_err(invalid)?;
                self.append(&scope, record)?;
                dirty.insert(scope.clone());
                Ok::<_, io::Error>(())
            })();
            if result.is_err() && !position_only {
                self.unwritten = self.unwritten.saturating_add(observation_count);
            }
        }
        for scope in dirty {
            let _ = self.prune(&scope, now);
        }
        for (scope, position) in positions {
            // A checkpoint is best effort. It may lag after power loss, but an atomic
            // replacement guarantees any usable checkpoint still names its exact Start.
            let _ = self.keep_position(&scope, position);
        }
        let counted = self.unwritten.saturating_add(lost);
        if counted != 0 {
            let mut state = self.state.clone();
            state.loss.add(Loss::LineFull, counted);
            if self.commit(state).is_ok() {
                self.unwritten = 0;
                return lost;
            }
        }
        0
    }

    fn keep_position(&self, scope: &Scope, position: (String, u32)) -> io::Result<()> {
        id(&position.0)?;
        let path = scope.position(&self.root)?;
        private_directory(path.parent().ok_or_else(|| invalid(()))?)?;
        replace_file(&path, &serde_json::to_vec(&position).map_err(invalid)?)
    }

    fn kept_files(&mut self, scope: &Scope) -> io::Result<Vec<(u64, u64, events::KeptFile)>> {
        self.catalog(scope)?;
        let key = scope.account.key()?;
        let account = &self.state.accounts[&key];
        Ok(self.catalogs[scope].segments.iter().map(|(&first, segment)| {
            let pending = segment.events.iter().filter(|e| waiting(account, e)).count() as u64;
            let final_at_ms = segment.events.iter().filter_map(|e| account.settled.get(&e.sequence()).map(|s| s.at)).max();
            let oldest = segment.events.first().map_or(0, |e| e.record().at_ms());
            (first, oldest, events::KeptFile { life: scope.life, bytes: segment.bytes as u64, events: segment.events.len() as u64, pending, final_at_ms })
        }).collect())
    }

    fn prune(&mut self, scope: &Scope, now: u64) -> io::Result<()> {
        // Once recap records this life, one plan covers both journals (`recap::retention`).
        if self.recap_owned.contains(scope) { return Ok(()); }
        let files: Vec<_> = self.kept_files(scope)?.into_iter().map(|(_, _, file)| file).collect();
        let plan = events::remove_files(&files, scope.life, now);
        self.remove_segments(scope, plan.remove, plan.dropped)
    }

    /// Removes these segments (indices in order of their first sequence), keeping the
    /// identity of the last play and counting `dropped` unsent events.
    fn remove_segments(&mut self, scope: &Scope, remove: Vec<usize>, dropped: u64) -> io::Result<()> {
        if remove.is_empty() && dropped == 0 { return Ok(()); }
        self.catalog(scope)?;
        let key = scope.account.key()?;
        let catalog = &self.catalogs[scope];
        let plan = events::RemoveFiles { remove, dropped };
        let mut state = self.state.clone();
        let account = state.accounts.get_mut(&key).unwrap();
        for event in catalog.segments.values().flat_map(|segment| &segment.events) {
            let record = event.record();
            match record.kind() {
                Kind::Start { song_id, .. } if account.last_play.as_ref().is_none_or(|last| last.sequence < event.sequence()) => {
                    account.last_play = Some(LastPlay {
                        sequence: event.sequence(), id: record.id(), song: song_id.clone(), stopped: false,
                    });
                }
                Kind::Stop { start, heard_ms: Some(_), .. } => {
                    if let Some(last) = account.last_play.as_mut().filter(|last| last.id == *start) {
                        last.stopped = true;
                    }
                }
                _ => {}
            }
        }
        for index in plan.remove {
            let (first, segment) = catalog.segments.iter().nth(index).ok_or_else(|| invalid(()))?;
            for event in &segment.events {
                account.settled.remove(&event.sequence());
            }
            state.repairs.push(Repair { scope: scope.clone(), first: *first, remove: true, scratch: false, position: false });
        }
        state.loss.add(Loss::FilesFull, plan.dropped);
        self.commit(state)?;
        self.repair()
    }

    fn settle(&mut self, scope: &Scope, ids: Vec<String>, outcome: Outcome, at: u64, now: u64) -> io::Result<()> {
        let key = scope.account.key()?;
        if self.state.accounts.get(&key).map(|a| a.life) != Some(scope.life) { return Ok(()); }
        self.catalog(scope)?;
        let ids: HashSet<_> = ids.iter().filter_map(|one| EventId::from_hex(one)).collect();
        let mut state = self.state.clone();
        let account = state.accounts.get_mut(&key).unwrap();
        for event in self.catalogs[scope].segments.values().flat_map(|segment| &segment.events) {
            if ids.contains(&event.record().id()) && waiting(account, event) {
                account.settled.insert(event.sequence(), Settled { outcome, at });
                if outcome == Outcome::Refused { state.loss.add(Loss::Refused, 1); }
            }
        }
        self.commit(state)?;
        self.prune(scope, now)
    }

    fn change(&mut self, effect: Change, now: u64) -> io::Result<()> {
        self.repair()?;
        match effect {
            Change::Taken { account, life, ids, at_ms } => self.settle(&Scope { account, life }, ids, Outcome::Taken, at_ms, now),
            Change::Refused { account, life, ids } => self.settle(&Scope { account, life }, ids, Outcome::Refused, now, now),
            Change::LifeMoved { account, life } => {
                self.set_life(&Scope { account, life })?;
                Ok(())
            }
            Change::ResendAll { backend_id } => {
                if BackendId::from_hex(&backend_id).is_none() { return Err(invalid(())); }
                let mut state = self.state.clone();
                let prefix = format!("{backend_id}/");
                let mut scopes = Vec::new();
                for (key, account) in state.accounts.range_mut(prefix.clone()..).take_while(|(key, _)| key.starts_with(&prefix)) {
                    let number = key.strip_prefix(&prefix).and_then(|value| value.parse().ok()).ok_or_else(|| invalid(()))?;
                    account.settled.retain(|_, settled| !settled.outcome.should_send(true));
                    scopes.push(Scope { account: Account { backend_id: backend_id.clone(), account: number }, life: account.life });
                }
                self.commit(state)?;
                for scope in scopes {
                    self.prune(&scope, now)?;
                    self.catalogs.remove(&scope);
                }
                Ok(())
            }
        }
    }

    fn summary(&mut self, scope: Option<Scope>, counted: u64) -> Value {
        self.catalogs.retain(|one, _| Some(one) == scope.as_ref());
        let waiting = scope.and_then(|scope| {
            let key = scope.account.key().ok()?;
            let account = self.state.accounts.get(&key)?;
            if account.life != scope.life { return None; }
            self.catalog(&scope).ok()?;
            let account = &self.state.accounts[&key];
            let mut events = self.catalogs[&scope].segments.values().flat_map(|s| &s.events).filter(|e| waiting(account, e));
            let first = events.next().map(|e| e.sequence());
            Some(json!({
                "account": scope.account, "life": scope.life,
                "pending": first.map_or(0, |_| 1 + events.count()),
                "from_sequence": first.unwrap_or(0)
            }))
        });
        let mut loss = self.state.loss;
        loss.add(Loss::LineFull, self.unwritten);
        json!({ "waiting": waiting, "through": self.through, "loss": loss, "counted": counted, "retry": self.unwritten > 0 || !self.uncertain.is_empty() })
    }
}

fn waiting(account: &AccountState, event: &Placed) -> bool {
    !account.settled.contains_key(&event.sequence())
}

pub(super) fn random_id() -> Option<EventId> {
    use std::io::Read;
    let mut bytes = [0; 16];
    File::open("/dev/urandom").ok()?.read_exact(&mut bytes).ok()?;
    Some(EventId::from_bytes(bytes))
}

// A Resume after a recovery Stop continues the same Start into another process.
fn open_plays<'a>(events: impl Iterator<Item = &'a Placed>) -> Vec<EventId> {
    let mut open = HashMap::new();
    for event in events {
        match event.record().kind() {
            Kind::Start { .. } => { open.insert(event.record().id(), event.sequence()); }
            Kind::Resume { start, .. } => { open.entry(*start).or_insert(event.sequence()); }
            Kind::Stop { start, .. } => { open.remove(start); }
            _ => {}
        }
    }
    let mut plays: Vec<_> = open.into_iter().collect();
    plays.sort_unstable_by_key(|(_, sequence)| *sequence);
    plays.into_iter().map(|(id, _)| id).collect()
}

/// Inspect the newest play, including sent events. A Stop made by recovery has no
/// heard time. It closes the lost process's run without ending the person's play.
fn continuation(root: &Path, scope: &Scope, song: &str) -> io::Result<Option<EventId>> {
    let state = load(root)?;
    let Some(account) = state.accounts.get(&scope.account.key()?).filter(|account| account.life == scope.life) else {
        return Ok(None);
    };
    let cached = account.last_play.as_ref();
    let mut ended = HashSet::new();
    'segments: for first in segment_numbers(&scope.folder(root)?, "events")?.into_iter().rev() {
        if state.repairs.iter().any(|repair| repair.remove && !repair.scratch && !repair.position
            && repair.scope == *scope && repair.first == first) {
            continue;
        }
        let (file, _) = match event_file(&scope.segment(root, first)?) {
            Ok(file) => file,
            Err(error) if error.kind() == io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error),
        };
        if file.life != scope.life {
            return Err(invalid(()));
        }
        for event in file.events.iter().rev() {
            if cached.is_some_and(|last| event.sequence() <= last.sequence) {
                break 'segments;
            }
            let record = event.record();
            match record.kind() {
                Kind::Stop { start, heard_ms: Some(_), .. } => { ended.insert(*start); }
                Kind::Start { song_id, .. } => {
                    return Ok((song_id == song && !ended.contains(&record.id())).then(|| record.id()));
                }
                _ => {}
            }
        }
    }
    Ok(cached.filter(|last| last.song == song && !last.stopped && !ended.contains(&last.id)).map(|last| last.id))
}

fn read_events(root: &Path, scope: &Scope, from: u64, limit: usize, bytes: usize, through: u64) -> io::Result<Value> {
    let state = load(root)?;
    let Some(account) = state.accounts.get(&scope.account.key()?).filter(|a| a.life == scope.life) else {
        return Ok(json!([]));
    };
    let mut batch = Vec::new();
    let mut used = 0;
    let numbers = segment_numbers(&scope.folder(root)?, "events")?;
    for (index, &first) in numbers.iter().enumerate() {
        if state.repairs.iter().any(|repair| repair.remove && !repair.scratch && !repair.position && repair.scope == *scope && repair.first == first) { continue; }
        if numbers.get(index + 1).is_some_and(|&next| next <= from) { continue; }
        let (file, _) = match event_file(&scope.segment(root, first)?) {
            Ok(file) => file,
            Err(error) if error.kind() == io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error),
        };
        if file.life != scope.life { return Err(invalid(())); }
        for event in file.events {
            if event.sequence() < from || event.sequence() > through || !waiting(account, &event) { continue; }
            used += event.line().map_err(invalid)?.len();
            if used > bytes.min(events::BATCH_BYTES) || batch.len() == limit.min(events::BATCH_EVENTS) {
                return to_value(batch);
            }
            batch.push(event);
        }
    }
    to_value(batch)
}

pub(super) fn recent(root: &Path, scope: &Scope, through: u64) -> io::Result<Value> {
    let state = load(root)?;
    if state.accounts.get(&scope.account.key()?).map(|a| a.life) != Some(scope.life) {
        return Ok(json!([]));
    }
    to_value(nexus_core::nexus::record::recent_starts(starts(root, scope, through, &state)?.iter().map(Placed::record)))
}

/// RECENT-OFFLINE-OFF: the Starts `recent` reads, for the recap journal's read while Off.
/// `None` when this journal has the account in another life (a stale request); none when it
/// does not have the account yet. Reads only, as `recent` does.
pub(super) fn visible_starts(root: &Path, scope: &Scope, through: u64) -> io::Result<Option<Vec<Placed>>> {
    let state = load(root)?;
    match state.accounts.get(&scope.account.key()?) {
        Some(account) if account.life != scope.life => Ok(None),
        Some(_) => starts(root, scope, through, &state).map(Some),
        None => Ok(Some(Vec::new())),
    }
}

/// The Starts of this life's segments as far as `through`, leaving out segments queued for removal.
fn starts(root: &Path, scope: &Scope, through: u64, state: &State) -> io::Result<Vec<Placed>> {
    let mut records = Vec::new();
    for first in segment_numbers(&scope.folder(root)?, "events")? {
        if first > through
            || state.repairs.iter().any(|repair| repair.remove && !repair.scratch && !repair.position && repair.scope == *scope && repair.first == first)
        {
            continue;
        }
        let (file, _) = match event_file(&scope.segment(root, first)?) {
            Ok(file) => file,
            Err(error) if error.kind() == io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error),
        };
        if file.life != scope.life { return Err(invalid(())); }
        records.extend(file.events.into_iter().filter(|placed| {
            placed.sequence() <= through && matches!(placed.record().kind(), Kind::Start { .. })
        }));
    }
    Ok(records)
}

thread_local! { static WRITERS: RefCell<HashMap<PathBuf, Writer>> = RefCell::new(HashMap::new()); }

fn with_writer<T>(root: &Path, operation: impl FnOnce(&mut Writer) -> io::Result<T>) -> io::Result<T> {
    WRITERS.with_borrow_mut(|writers| {
        let writer = match writers.entry(root.to_owned()) {
            std::collections::hash_map::Entry::Occupied(entry) => entry.into_mut(),
            std::collections::hash_map::Entry::Vacant(entry) => entry.insert(Writer::open(root.to_owned())?),
        };
        operation(writer)
    })
}

pub(super) fn recovered(root: &Path, scope: &Scope) -> io::Result<bool> {
    with_writer(root, |writer| Ok(writer.recovered.contains(scope)))
}

/// A2: this life no longer records in the recap form in this run (core's Switch off): the
/// shipped journal plans its own files again, as it does at a start while off.
pub(super) fn recap_released(root: &Path, scope: &Scope) -> io::Result<()> {
    with_writer(root, |writer| { writer.recap_owned.remove(scope); Ok(()) })
}

/// Allocate the next number for a recap row from the shipped journal's own
/// reservation, so an older app put back over this data continues above every
/// number either journal has used. `recap` is the highest the recap journal has seen.
pub(super) fn take_sequence(root: &Path, recap: u64) -> io::Result<u64> {
    with_writer(root, |writer| {
        let sequence = events::next_sequence(writer.through.max(recap)).ok_or_else(|| invalid(()))?;
        if sequence > writer.state.reserved {
            let mut state = writer.state.clone();
            state.reserved = sequence.saturating_add(63);
            writer.commit(state)?;
        }
        writer.through = sequence;
        Ok(sequence)
    })
}

/// The shipped journal's files of this life, for the one retention plan over
/// both journals: their first sequences and their summaries, oldest first.
pub(super) fn retention_segments(root: &Path, scope: &Scope) -> io::Result<(Vec<u64>, Vec<events::recap::JournalSegment>)> {
    with_writer(root, |writer| {
        let key = scope.account.key()?;
        if writer.state.accounts.get(&key).is_none_or(|a| a.life != scope.life) { return Ok((Vec::new(), Vec::new())); }
        // A life the recap writer owns is never appended to by the shipped writer here.
        Ok(writer.kept_files(scope)?.into_iter().map(|(first, oldest, file)| {
            (first, events::recap::JournalSegment { oldest_at_ms: oldest, file, active: false })
        }).unzip())
    })
}

/// Apply the shipped journal's part of that plan.
pub(super) fn remove_for_recap(root: &Path, scope: &Scope, firsts: &[u64], dropped: u64) -> io::Result<()> {
    with_writer(root, |writer| {
        let key = scope.account.key()?;
        if writer.state.accounts.get(&key).is_none_or(|a| a.life != scope.life) { return Ok(()); }
        writer.catalog(scope)?;
        let indices = writer.catalogs[scope].segments.keys().enumerate()
            .filter(|(_, first)| firsts.contains(first)).map(|(index, _)| index).collect();
        writer.remove_segments(scope, indices, dropped)
    })
}

/// Use only retained, committed legacy rows. Preserve the identity of the
/// last play if its Start segment was already pruned by the shipped writer.
pub(super) fn recap_basis(root: &Path, scope: &Scope) -> io::Result<(Vec<Placed>, events::continuation::Continuation)> {
    with_writer(root, |writer| recap_basis_from(root, scope, &writer.state))
}

fn recap_basis_from(root: &Path, scope: &Scope, state: &State) -> io::Result<(Vec<Placed>, events::continuation::Continuation)> {
    let mut rows = Vec::new();
    let mut play = events::continuation::Continuation::default();
    let Some(account) = state.accounts.get(&scope.account.key()?).filter(|a| a.life == scope.life) else {
        return Ok((rows, play));
    };
    for first in segment_numbers(&scope.folder(root)?, "events")? {
        if state.repairs.iter().any(|repair|
            repair.remove && !repair.scratch && !repair.position && repair.scope == *scope && repair.first == first
        ) { continue; }
        // One broken segment is not an unreadable journal. Only the legacy writer repairs it.
        let Ok((file, _)) = event_file(&scope.segment(root, first)?) else { continue; };
        if file.life != scope.life { continue; }
        rows.extend(file.events);
    }
    if let Some(last) = &account.last_play {
        // This reconstructs only the private observation of an open Start. It
        // is never an event made visible, appended or sent.
        let snapshot = json!({
            "through": last.sequence,
            "last": {"start": last.id, "song": last.song, "opened": last.sequence,
                "state": if last.stopped { "Ended" } else { "Open" }}
        });
        play = serde_json::from_value(snapshot).map_err(invalid)?;
    }
    for row in &rows { play.observe(row); }
    Ok((rows, play))
}

pub(super) fn mirror_recap_stop(
    root: &Path, scope: &Scope, row: &events::recap::Row, placed: &[Placed],
    play: &mut events::continuation::Continuation,
) -> io::Result<()> {
    let Some(start) = play.latest() else { return Ok(()); };
    let was_open = play.open().is_some();
    if !row.close_legacy_play(play) || (was_open == play.open().is_some() && play.resumable().is_some()) {
        return Ok(());
    }
    // An interrupted interval can still resume if the old app is installed.
    // Its per-life state has no separate field for interruption.
    if play.resumable().is_some() { return Ok(()); }
    with_writer(root, |writer| {
        let mut state = writer.state.clone();
        let Some(account) = state.accounts.get_mut(&scope.account.key()?).filter(|a| a.life == scope.life) else {
            return Ok(());
        };
        if let Some(last) = account.last_play.as_mut().filter(|last| last.id == start) {
            last.stopped = true;
        } else if let Some(row) = placed.iter().find(|row| row.record().id() == start)
            && let Kind::Start { song_id, .. } = row.record().kind()
        {
            account.last_play = Some(LastPlay {
                sequence: row.sequence(), id: start, song: song_id.clone(), stopped: true,
            });
        }
        writer.commit(state)
    })
}

pub(super) fn call(request: Request) -> io::Result<Value> {
    let Request { root, action } = request;
    if let Action::Inspect {} = action {
        let state = load(&root)?;
        return Ok(json!({ "loss": state.loss, "through": 0, "waiting": null }));
    }
    if let Action::Continuation { scope, song_id } = action {
        return Ok(json!(continuation(&root, &scope, &song_id)?.map(|id| id.to_hex())));
    }
    if let Action::Read { account, life, from_sequence, max_events, max_bytes, through } = action {
        return read_events(&root, &Scope { account, life }, from_sequence, max_events, max_bytes, through);
    }
    if let Action::Recent { scope, through } = &action {
        return recent(&root, scope, *through);
    }
    WRITERS.with_borrow_mut(|writers| {
        let writer = match writers.entry(root.clone()) {
            std::collections::hash_map::Entry::Occupied(entry) => entry.into_mut(),
            std::collections::hash_map::Entry::Vacant(entry) => entry.insert(Writer::open(root)?),
        };
        match action {
            Action::Activate { scope, now } => {
                writer.activate(&scope, now)?;
                Ok(writer.summary(Some(scope), 0))
            }
            Action::LegacyAfterRecap { scope } => {
                // Recap has recovered both lanes for this life. Publish the legacy
                // summary without independently recovering a second Stop.
                if writer.set_life(&scope)? {
                    writer.recovered.insert(scope.clone());
                    writer.recap_owned.insert(scope.clone());
                }
                Ok(writer.summary(Some(scope), 0))
            }
            Action::Append { records, lost, active, now } => {
                let counted = writer.append_batch(records, lost, now);
                Ok(writer.summary(active, counted))
            }
            Action::Change { effect, active, now } => {
                writer.change(effect, now)?;
                Ok(writer.summary(active, 0))
            }
            Action::Read { .. } | Action::Inspect {} | Action::Recent { .. } | Action::Continuation { .. } => unreachable!(),
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::TestRoot;
    use std::process::{Command, Stdio};
    use std::time::{Duration, Instant};

    const BACKEND: &str = "01010101010101010101010101010101";
    const START: &str = "02020202020202020202020202020202";
    const NOW: u64 = 1_800_000_000_000;

    fn scope() -> Scope {
        Scope { account: Account { backend_id: BACKEND.to_owned(), account: 1 }, life: 1 }
    }

    fn request(root: &TestRoot, action: Value) -> Value {
        let mut input = action.as_object().unwrap().clone();
        input.insert("root".to_owned(), json!(root.0));
        call(serde_json::from_value(Value::Object(input)).unwrap()).unwrap()
    }

    fn append_start(root: &TestRoot, scope: &Scope) {
        request(root, json!({ "activate": { "scope": scope, "now": NOW } }));
        let reply = request(root, json!({
            "append": {
                "active": scope, "lost": 0, "now": NOW,
                "records": [
                    { "scope": scope, "id": START, "at": NOW, "data": {
                        "start": {
                            "song_id": "song", "title": "Title", "artist": "Artist", "album": "Album",
                            "from": { "kind": "album", "id": "collection" }, "began": "car", "sound": "download", "position_ms": 0,
                        }
                    } },
                    { "scope": scope, "id": START, "at": NOW, "data": {
                        "position": { "start": START, "position_ms": 1234 }
                    } },
                ]
            }
        }));
        assert_eq!(reply["waiting"]["pending"], 1);
    }

    #[test]
    fn a_committed_start_is_resumable_across_two_deaths_and_sent_once() {
        const RESUME: &str = "03030303030303030303030303030303";
        let root = TestRoot::new();
        let scope = scope();
        append_start(&root, &scope);
        drop(WRITERS.with_borrow_mut(|writers| writers.remove(&root.0)));
        request(&root, json!({ "activate": { "scope": scope, "now": NOW } }));

        let saved = || request(&root, json!({ "continuation": { "scope": scope, "song_id": "song" } }));
        assert_eq!(saved(), START);
        assert!(request(&root, json!({ "continuation": { "scope": scope, "song_id": "other" } })).is_null());
        let pending = read_events(&root.0, &scope, 1, 500, events::BATCH_BYTES, u64::MAX).unwrap();
        assert_eq!(pending[0]["id"], START);
        assert_eq!(pending[1]["event"]["position_ms"], 1234);
        let taken = json!({ "taken": { "account": scope.account, "life": scope.life, "ids": [START], "at_ms": NOW } });
        request(&root, json!({ "change": { "effect": taken, "active": scope, "now": NOW } }));
        assert_eq!(saved(), START);

        request(&root, json!({ "append": { "active": scope, "lost": 0, "now": NOW, "records": [{
            "scope": scope, "id": RESUME, "at": NOW, "data": { "resume": { "start": START, "position_ms": 0 } }
        }] } }));
        drop(WRITERS.with_borrow_mut(|writers| writers.remove(&root.0)));
        request(&root, json!({ "activate": { "scope": scope, "now": NOW } }));
        let pending = read_events(&root.0, &scope, 1, 500, events::BATCH_BYTES, u64::MAX).unwrap();
        let events = pending.as_array().unwrap();
        assert_eq!(events.iter().map(|event| event["event"]["kind"].as_str().unwrap()).collect::<Vec<_>>(),
            ["stop", "resume", "stop"]);
        assert!(events.iter().all(|event| event["event"]["start"] == START));
        assert_eq!(saved(), START);
    }

    #[test]
    fn a_real_stop_or_a_different_account_life_blocks_continuation() {
        const STOP: &str = "04040404040404040404040404040404";
        let root = TestRoot::new();
        let scope = scope();
        append_start(&root, &scope);
        let other_life = Scope { life: scope.life + 1, ..scope.clone() };
        assert!(continuation(&root.0, &other_life, "song").unwrap().is_none());
        request(&root, json!({ "append": { "active": scope, "lost": 0, "now": NOW, "records": [{
            "scope": scope, "id": STOP, "at": NOW, "data": { "stop": {
                "start": START, "position_ms": 1500, "duration_ms": null, "heard_ms": 1500, "why": { "kind": "unknown" }
            } }
        }] } }));
        assert!(continuation(&root.0, &scope, "song").unwrap().is_none());
    }

    #[test]
    fn replay_keeps_ids_and_taken_expiration_uses_the_core_lifetime() {
        let root = TestRoot::new();
        let scope = scope();
        append_start(&root, &scope);
        let ack = json!({ "taken": { "account": scope.account, "life": scope.life, "ids": [START], "at_ms": NOW } });
        let result = request(&root, json!({ "change": { "effect": ack, "active": scope, "now": NOW } }));
        assert_eq!(result["waiting"]["pending"], 0);
        let result = request(&root, json!({
            "change": { "effect": { "resend_all": { "backend_id": BACKEND } }, "active": scope, "now": NOW }
        }));
        assert_eq!(result["waiting"]["pending"], 1);
        let reply = read_events(&root.0, &scope, 1, 500, events::BATCH_BYTES, u64::MAX).unwrap();
        assert_eq!(reply[0]["id"], START);
        request(&root, json!({ "change": { "effect": ack, "active": scope, "now": NOW + events::KEEP_MS } }));
        assert!(!scope.segment(&root.0, 1).unwrap().exists());
        assert_eq!(continuation(&root.0, &scope, "song").unwrap(), Some(id(START).unwrap()));
        assert_eq!(load(&root.0).unwrap().loss, LossCounts::default());
    }

    #[test]
    fn periodic_position_write_budget() {
        use std::os::unix::fs::MetadataExt;
        let root = TestRoot::scratch();
        let scope = scope();
        let mut writer = Writer::open(root.0.clone()).unwrap();
        writer.activate(&scope, NOW).unwrap();
        let mut state = writer.state.clone();
        state.reserved = 8_000;
        state.accounts.get_mut(&scope.account.key().unwrap()).unwrap().settled =
            (1..=8_000).map(|seq| (seq, Settled { outcome: Outcome::Taken, at: NOW })).collect();
        writer.commit(state).unwrap();
        let state_file = root.0.join("state.json");
        let position_file = scope.folder(&root.0).unwrap().join("position.json");
        let measure = |path: &Path| fs::metadata(path).ok().map(|info| (info.ino(), info.len()));
        // The writer at 0f1db80 committed the whole state, with the position in it, at every
        // checkpoint: 720 rewrites of this file are what one hour of playback cost before.
        let old_writer_bytes = 720 * (fs::metadata(&state_file).unwrap().len() + 48);
        let mut previous_state = measure(&state_file);
        let mut previous_position = measure(&position_file);
        let mut state_bytes = 0;
        let mut position_bytes = 0;
        let mut position_replacements = 0;
        for tick in 1..=360 {
            writer.append_batch(vec![Capture {
                scope: scope.clone(), id: START.to_owned(), at: NOW + tick * 10_000,
                data: Observation::Position { start: START.to_owned(), position_ms: (tick * 10_000) as u32 },
            }], 0, NOW + tick * 10_000);
            if measure(&position_file) != previous_position { position_replacements += 1; }
            for (path, previous, total) in [
                (&state_file, &mut previous_state, &mut state_bytes),
                (&position_file, &mut previous_position, &mut position_bytes),
            ] {
                let next = measure(path);
                if next != *previous {
                    if let Some((_, size)) = next { *total += size; }
                    *previous = next;
                }
            }
        }
        println!("360 position checkpoints: before at least {old_writer_bytes} state bytes; now {state_bytes} state bytes, {position_bytes} checkpoint bytes");
        assert!(old_writer_bytes > 200_000_000);
        assert_eq!(state_bytes, 0);
        assert_eq!(position_replacements, 360);
        assert!(position_bytes > 0 && position_bytes <= 360 * 48);
        assert_eq!(serde_json::from_slice::<(String, u32)>(&fs::read(position_file).unwrap()).unwrap(), (START.to_owned(), 3_600_000));
    }

    #[test]
    fn cut_child() {
        let Some(path) = std::env::var_os("NEXUS_RECORDING_CUT_FIXTURE") else { return; };
        let path = std::path::PathBuf::from(path);
        let segment = scope().segment(&path, 1).unwrap();
        let mut file = OpenOptions::new().append(true).open(segment).unwrap();
        file.write_all(br#"{"interrupted":"#).unwrap();
        file.sync_all().unwrap();
        fs::write(path.join("cut-ready"), []).unwrap();
        // The parent kills this process with the interrupted event's file still open.
        std::thread::sleep(Duration::from_secs(10));
    }

    #[test]
    fn checkpoint_child() {
        let Some(path) = std::env::var_os("NEXUS_RECORDING_CHECKPOINT_FIXTURE") else { return; };
        let path = std::path::PathBuf::from(path);
        let writer = Writer::open(path.clone()).unwrap();
        for tick in 1..=1_000_000u32 {
            writer.keep_position(&scope(), (START.to_owned(), tick * 1_000)).unwrap();
            if tick == 20 { fs::write(path.join("checkpoint-ready"), []).unwrap(); }
        }
    }

    #[test]
    fn killed_while_checkpointing_keeps_a_whole_recent_position_and_never_touches_state() {
        let root = TestRoot::new();
        let scope = scope();
        append_start(&root, &scope);
        drop(WRITERS.with_borrow_mut(|writers| writers.remove(&root.0)));
        let state = fs::read(root.0.join("state.json")).unwrap();
        let mut child = Command::new(std::env::current_exe().unwrap())
            .args(["--exact", "recording::journal::tests::checkpoint_child"])
            .env("NEXUS_RECORDING_CHECKPOINT_FIXTURE", &root.0)
            .stdout(Stdio::null())
            .spawn().unwrap();
        let ready = root.0.join("checkpoint-ready");
        let until = Instant::now() + Duration::from_secs(10);
        while !ready.exists() && Instant::now() < until {
            std::thread::sleep(Duration::from_millis(1));
        }
        // Killed while it goes on replacing the checkpoint, at no chosen point in a replace.
        std::thread::sleep(Duration::from_millis(37));
        child.kill().unwrap();
        child.wait().unwrap();
        assert!(ready.exists());
        assert_eq!(fs::read(root.0.join("state.json")).unwrap(), state);
        let recovered = request(&root, json!({ "activate": { "scope": scope, "now": NOW } }));
        assert_eq!(recovered["loss"]["line_full"], 0);
        let found = read_events(&root.0, &scope, 1, 500, events::BATCH_BYTES, u64::MAX).unwrap();
        assert_eq!(found[1]["event"]["why"]["kind"], "unknown");
        let position = found[1]["event"]["position_ms"].as_u64().unwrap();
        // A whole value the child wrote, no older than the moment it said it was ready.
        assert!(position >= 20_000 && position % 1_000 == 0, "{position}");
    }

    #[test]
    fn killed_mid_append_recovers_flushed_start_and_counts_the_torn_line_once() {
        let root = TestRoot::new();
        let scope = scope();
        append_start(&root, &scope);
        let mut child = Command::new(std::env::current_exe().unwrap())
            .args(["--exact", "recording::journal::tests::cut_child"])
            .env("NEXUS_RECORDING_CUT_FIXTURE", &root.0)
            .stdout(Stdio::null())
            .spawn().unwrap();
        let ready = root.0.join("cut-ready");
        let until = Instant::now() + Duration::from_secs(5);
        while !ready.exists() && Instant::now() < until {
            std::thread::sleep(Duration::from_millis(10));
        }
        child.kill().unwrap();
        child.wait().unwrap();
        assert!(ready.exists());
        drop(WRITERS.with_borrow_mut(|writers| writers.remove(&root.0)));
        let recovered = request(&root, json!({ "activate": { "scope": scope, "now": NOW } }));
        assert_eq!(recovered["loss"]["line_full"], 1);
        let found = read_events(&root.0, &scope, 1, 500, events::BATCH_BYTES, u64::MAX).unwrap();
        assert_eq!(found[0]["id"], START);
        assert_eq!(found[1]["event"]["why"]["kind"], "unknown");
        assert_eq!(found[1]["event"]["position_ms"], 1234);
        drop(WRITERS.with_borrow_mut(|writers| writers.remove(&root.0)));
        let recovered = request(&root, json!({ "activate": { "scope": scope, "now": NOW } }));
        assert_eq!(recovered["loss"]["line_full"], 1);
        assert_eq!(recovered["waiting"]["pending"], 2);
    }
}
