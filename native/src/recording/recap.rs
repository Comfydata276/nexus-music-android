//! Format 2 storage lives beside the shipped journal. The journal's single
//! writer owns these calls, including recovery, settlement and scope changes.
use super::{invalid, journal, private_directory, read, replace, to_value};
use journal::{Account, Observation, Scope};
use nexus_core::nexus::events::{
    self, EventId, Kind, Outcome, Placed, Record, Stopped,
    continuation::Continuation,
    recap::{self, Checkpoint, Credit, LocalTime, RecordingForm, Row, StartFacts},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    cell::RefCell,
    collections::{BTreeMap, BTreeSet, HashMap, HashSet},
    fs::{self, File, OpenOptions},
    io::{self, Write},
    path::{Path, PathBuf},
};

const CHECKPOINT_BYTES: usize = 256;
const STATE_BYTES: usize = 64 * 1024 * 1024;

#[derive(Deserialize)]
pub(super) struct Request {
    root: PathBuf,
    #[serde(flatten)]
    action: Action,
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum Action {
    RecapWords {},
    RecapSwitched { scope: Scope },
    RecapActivate { scope: Scope, confirmed: bool, now: u64, local: LocalTime },
    RecapAppend { scope: Scope, records: Vec<Capture> },
    RecapContinuation { scope: Scope, song_id: String },
    RecapRecent { scope: Scope },
    RecapChange { effect: Change, active: Option<Scope>, now: u64 },
    RecapRead { account: Account, life: u64, from_sequence: u64, max_events: usize, max_bytes: usize },
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum Change {
    Taken { account: Account, life: u64, ids: Vec<EventId>, at_ms: u64 },
    Refused { account: Account, life: u64, ids: Vec<EventId> },
    LifeMoved { account: Account, life: u64 },
    ResendAll { backend_id: String },
}

#[derive(Deserialize)]
struct Capture {
    scope: Scope,
    id: EventId,
    at: u64,
    data: Observation,
    #[serde(default)]
    local: LocalTime,
    #[serde(default)]
    facts: Facts,
    heard_ms: Option<u32>,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Facts {
    artists: Vec<CreditInput>,
    album_artists: Vec<CreditInput>,
    album_id: Option<String>,
    release_year: Option<u16>,
    track_length_ms: Option<u32>,
    track_number: Option<u16>,
    disc_number: Option<u16>,
    recording_mbid: Option<String>,
    album_mbid: Option<String>,
    source_name: Option<String>,
    from_downloads: bool,
    downloads_id: Option<String>,
    car_connected: Option<bool>,
    offline_mode: Option<bool>,
    shuffle: Option<bool>,
    repeat: Option<String>,
}

#[derive(Deserialize)]
struct CreditInput {
    id: Option<String>,
    name: String,
    mbid: Option<String>,
}

impl From<CreditInput> for Credit {
    fn from(value: CreditInput) -> Self {
        Self { id: value.id, name: value.name, mbid: value.mbid }
    }
}

impl Facts {
    fn start(self, local: LocalTime) -> StartFacts {
        StartFacts {
            local,
            artists: self.artists.into_iter().map(Into::into).collect(),
            album_artists: self.album_artists.into_iter().map(Into::into).collect(),
            album_id: self.album_id,
            release_year: self.release_year,
            track_length_ms: self.track_length_ms,
            track_number: self.track_number,
            disc_number: self.disc_number,
            recording_mbid: self.recording_mbid,
            album_mbid: self.album_mbid,
            source_name: self.source_name,
            from_downloads: self.from_downloads,
            downloads_id: self.downloads_id,
            car_connected: self.car_connected,
            offline_mode: self.offline_mode,
            shuffle: self.shuffle,
            repeat: self.repeat,
        }
    }
}

fn load<T: serde::de::DeserializeOwned>(path: &Path, limit: usize) -> io::Result<Option<T>> {
    match read(path, limit) {
        Ok(bytes) => serde_json::from_slice(&bytes).map(Some).map_err(invalid),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error),
    }
}

fn keep(path: &Path, data: &impl Serialize) -> io::Result<()> {
    private_directory(path.parent().ok_or_else(|| invalid(()))?)?;
    replace(path, &serde_json::to_vec(data).map_err(invalid)?)
}

#[derive(Clone, Serialize, Deserialize)]
struct Settled {
    outcome: Outcome,
    at: u64,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
struct Kept {
    settled: BTreeMap<u64, Settled>,
    continuation: Continuation,
}

struct Segment {
    rows: Vec<Row>,
    bytes: usize,
    complete: bool,
}

struct Lane {
    scope: Scope,
    folder: PathBuf,
    files: BTreeMap<u64, Segment>,
    kept: Kept,
    pending: BTreeSet<u64>,
    ids: HashSet<EventId>,
    legacy: Vec<Placed>,
    legacy_play: Continuation,
    open: HashMap<EventId, u64>,
}

impl Lane {
    fn scan(legacy_root: &Path, folder: PathBuf, scope: Scope) -> io::Result<Self> {
        let mut files = BTreeMap::new();
        for first in journal::segment_numbers(&folder, "events")? {
            let path = folder.join(format!("{first}.events"));
            let Ok(bytes) = read(&path, events::FILE_BYTES) else { continue; };
            let Ok(file) = recap::read_journal(&bytes) else { continue; };
            if file.life != scope.life { continue; }
            // Keep readable objects, and start a new segment after a torn tail.
            files.insert(first, Segment {
                rows: file.rows, bytes: bytes.len(), complete: file.skipped_lines == 0,
            });
        }
        let mut kept: Kept = load(&folder.join("settled.json"), STATE_BYTES)?.unwrap_or_default();
        for row in files.values().flat_map(|file| &file.rows) {
            observe_continuation(&mut kept.continuation, row);
        }
        let (legacy, legacy_play) = journal::recap_basis(legacy_root, &scope)?;
        let open = recap::open_intervals(&legacy, files.values().flat_map(|file| &file.rows),
            [Some(&legacy_play), Some(&kept.continuation)])
            .into_iter().filter_map(|(id, sequence)| sequence.map(|seq| (id, seq))).collect();
        let pending = files.values().flat_map(|file| &file.rows).map(Row::sequence)
            .filter(|seq| !kept.settled.contains_key(seq)).collect();
        let ids = files.values().flat_map(|file| &file.rows).map(Row::id).collect();
        Ok(Self { scope, folder, files, kept, pending, ids, legacy, legacy_play, open })
    }

    fn rows(&self) -> impl DoubleEndedIterator<Item = &Row> {
        self.files.values().flat_map(|file| &file.rows)
    }

    fn position(&self) -> PathBuf { self.folder.join("checkpoint.json") }

    fn saved_position(&self) -> Option<Checkpoint> {
        read(&self.position(), CHECKPOINT_BYTES).ok().and_then(|bytes| Checkpoint::read(&bytes))
    }

    fn checkpoint(&self, start: EventId, position_ms: u32, heard_ms: Option<u32>) -> io::Result<()> {
        let Some(&opened) = self.open.get(&start) else { return Ok(()); };
        let saved = Checkpoint { start, opened, life: self.scope.life, position_ms, heard_ms };
        let bytes = serde_json::to_vec(&saved).map_err(invalid)?;
        if bytes.len() > CHECKPOINT_BYTES || Checkpoint::read(&bytes) != Some(saved) { return Err(invalid(())); }
        // Best effort, unflushed. A rename prevents a partial checkpoint from
        // replacing the previous point; the interval check rejects a stale one.
        let path = self.position();
        private_directory(&self.folder)?;
        let temp = path.with_extension("next");
        fs::write(&temp, bytes)?;
        fs::rename(temp, path)
    }

    fn waiting(&self) -> Value {
        json!({"account": self.scope.account, "life": self.scope.life,
            "pending": self.pending.len(), "from_sequence": self.pending.first().copied().unwrap_or(0)})
    }

    fn pending(&self, row: &Row) -> bool {
        self.pending.contains(&row.sequence())
    }

    fn batch(&self, from: u64, count: usize, bytes: usize) -> io::Result<Value> {
        let mut used = 0;
        let mut result = Vec::new();
        for row in self.rows().filter(|row| row.sequence() >= from && self.pending(row)) {
            used += row.original().len() + 1;
            if used > bytes.min(events::BATCH_BYTES) || result.len() == count.min(events::BATCH_EVENTS) { break; }
            result.push(serde_json::value::RawValue::from_string(row.original().to_owned()).map_err(invalid)?);
        }
        to_value(result)
    }

    fn append(&mut self, legacy_root: &Path, row: Row) -> io::Result<()> {
        if self.ids.contains(&row.id()) { return Ok(()); }
        let last = self.files.last_key_value().filter(|(_, file)| file.complete && !file.rows.is_empty());
        let tail = last.map(|(_, file)| events::FileTail {
            life: self.scope.life, bytes: file.bytes, last_byte: b'\n',
        });
        let append = recap::append_journal(self.scope.life, tail, &row).map_err(invalid)?;
        let first = if append.new_file { row.sequence() } else { *last.ok_or_else(|| invalid(()))?.0 };
        let path = self.folder.join(format!("{first}.events"));
        if append.new_file {
            private_directory(&self.folder)?;
            replace(&path, &append.bytes)?;
        } else {
            let mut file = OpenOptions::new().append(true).open(&path)?;
            file.write_all(&append.bytes)?;
            file.sync_all()?;
        }
        let file = self.files.entry(first).or_insert(Segment { rows: Vec::new(), bytes: 0, complete: true });
        file.bytes += append.bytes.len();
        if let Some(event) = row.ordinary() {
            match event.record().kind() {
                Kind::Start { .. } => { self.open.insert(row.id(), row.sequence()); }
                Kind::Resume { start, .. } => { self.open.insert(*start, row.sequence()); }
                Kind::Stop { start, .. } => {
                    self.open.remove(start);
                    if self.saved_position().is_some_and(|saved| saved.start == *start) {
                        journal::remove(&self.position())?;
                    }
                    journal::mirror_recap_stop(legacy_root, &self.scope, &row, &self.legacy, &mut self.legacy_play)?;
                }
                _ => {}
            }
        }
        observe_continuation(&mut self.kept.continuation, &row);
        self.pending.insert(row.sequence());
        self.ids.insert(row.id());
        self.files.get_mut(&first).ok_or_else(|| invalid(()))?.rows.push(row);
        Ok(())
    }

    fn retain(&mut self, now: u64) -> io::Result<()> {
        let active = self.files.last_key_value().map(|(first, _)| *first);
        let plan: Vec<_> = self.files.iter().map(|(&first, file)| {
            recap::JournalSegment {
                oldest_at_ms: file.rows.first().map_or(0, Row::at_ms),
                file: events::KeptFile {
                    life: self.scope.life, bytes: file.bytes as u64, events: file.rows.len() as u64,
                    pending: file.rows.iter().filter(|r| self.pending(r)).count() as u64,
                    final_at_ms: file.rows.iter().filter_map(|r| self.kept.settled.get(&r.sequence())).map(|s| s.at).max(),
                },
                active: Some(first) == active && file.complete && file.bytes < events::FILE_BYTES - recap::EVENT_LIMIT * 2,
            }
        }).collect();
        let remove = recap::retention(&[], &plan, self.scope.life, now).recap;
        if remove.is_empty() { return Ok(()); }
        // A pruned Start is still resumable. Persist its private continuation
        // and the settlement before deleting the files that held them.
        keep(&self.folder.join("settled.json"), &self.kept)?;
        let names: Vec<_> = self.files.keys().copied().collect();
        for index in remove {
            let first = names[index];
            journal::remove(&self.folder.join(format!("{first}.events")))?;
            if let Some(file) = self.files.remove(&first) {
                for row in file.rows {
                    self.kept.settled.remove(&row.sequence());
                    self.pending.remove(&row.sequence());
                    self.ids.remove(&row.id());
                }
            }
        }
        keep(&self.folder.join("settled.json"), &self.kept)
    }

    fn settle(&mut self, ids: Vec<EventId>, outcome: Outcome, at: u64) -> io::Result<()> {
        let ids: HashSet<_> = ids.into_iter().collect();
        let placed: Vec<_> = self.rows().filter(|r| ids.contains(&r.id()) && self.pending(r)).map(Row::sequence).collect();
        for &sequence in &placed { self.kept.settled.insert(sequence, Settled { outcome, at }); }
        if let Err(error) = keep(&self.folder.join("settled.json"), &self.kept) {
            for sequence in placed { self.kept.settled.remove(&sequence); }
            return Err(error);
        }
        for sequence in placed { self.pending.remove(&sequence); }
        Ok(())
    }
}

struct Writer {
    root: PathBuf,
    legacy: PathBuf,
    sequence: u64,
    reserved: u64,
    lane: Option<Lane>,
    recovered: HashSet<Scope>,
}

impl Writer {
    fn open(legacy: PathBuf) -> io::Result<Self> {
        let root = legacy.with_file_name(recap::JOURNAL_DIRECTORY);
        let reserved = load(&root.join("sequence.json"), 32)?.unwrap_or(0);
        Ok(Self { root, legacy, sequence: reserved, reserved, lane: None, recovered: HashSet::new() })
    }

    fn next_sequence(&mut self) -> io::Result<u64> {
        let legacy = journal::reserved(&self.legacy)?;
        let sequence = recap::next_journal_sequence(Some(legacy), Some(self.sequence)).ok_or_else(|| invalid(()))?;
        if sequence > self.reserved {
            let reserved = sequence.saturating_add(63);
            keep(&self.root.join("sequence.json"), &reserved)?;
            self.reserved = reserved;
        }
        self.sequence = sequence;
        Ok(sequence)
    }

    fn switch(&self, scope: &Scope, confirmed: bool) -> io::Result<bool> {
        choose_form(&self.root, scope, confirmed)
    }

    fn lane(&mut self, scope: &Scope, rescan: bool) -> io::Result<&mut Lane> {
        if rescan || self.lane.as_ref().is_none_or(|lane| lane.scope != *scope) {
            let lane = Lane::scan(&self.legacy, scope.folder(&self.root)?, scope.clone())?;
            if let Some(row) = lane.rows().last() { self.sequence = self.sequence.max(row.sequence()); }
            self.lane = Some(lane);
        }
        self.lane.as_mut().ok_or_else(|| invalid(()))
    }

    fn append_row(&mut self, scope: &Scope, row: Row) -> io::Result<()> {
        let legacy = self.legacy.clone();
        let result = self.lane(scope, false)?.append(&legacy, row);
        if result.is_err() { self.lane = None; }
        result
    }

    fn recover(&mut self, scope: &Scope, now: u64, local: &LocalTime) -> io::Result<()> {
        if self.recovered.contains(scope) { return Ok(()); }
        // The legacy writer may already have made its pass before a mid-song switch.
        // Any legacy Starts it wrote after that belong to this process.
        if journal::recovered(&self.legacy, scope)? {
            self.recovered.insert(scope.clone());
            return Ok(());
        }
        let lane = self.lane(scope, false)?;
        let checkpoint = lane.saved_position();
        let intervals = recap::open_intervals(&lane.legacy, lane.rows(),
            [Some(&lane.legacy_play), Some(&lane.kept.continuation)]);
        // A partially completed write is uncertain. Do not make a second recovery pass with
        // new Stop identities, and never put Plays this process opens into a recovery pass.
        self.recovered.insert(scope.clone());
        for (start, opened) in intervals {
            let id = journal::random_id().ok_or_else(|| invalid(()))?;
            let record = recap::recovered_stop(start, scope.life, opened.unwrap_or_default(), checkpoint, id, now).map_err(invalid)?;
            let row = encode(record.place(self.next_sequence()?).map_err(invalid)?, local, None)?;
            self.append_row(scope, row)?;
        }
        let lane = self.lane(scope, false)?;
        journal::remove(&lane.position().with_extension("next"))?;
        journal::remove(&lane.position())
    }

    fn activate(&mut self, scope: &Scope, now: u64, local: LocalTime) -> io::Result<Value> {
        self.lane(scope, true)?;
        self.recover(scope, now, &local)?;
        let lane = self.lane(scope, false)?;
        lane.retain(now)?;
        Ok(json!({"switched": true, "waiting": lane.waiting()}))
    }

    fn observe(&mut self, captured: Capture) -> io::Result<()> {
        let Capture { scope, id, at, data, local, facts, heard_ms } = captured;
        // Activation must settle recovery before a process can open any play of its own.
        if !self.recovered.contains(&scope) { return Err(invalid(())); }
        let mut kind = match data {
            Observation::Position { start, position_ms } => {
                let id = EventId::from_hex(&start).ok_or_else(|| invalid(()))?;
                return self.lane(&scope, false)?.checkpoint(id, position_ms, heard_ms);
            }
            data => data.kind()?,
        };
        if let Kind::Pause { start, .. } | Kind::Resume { start, .. } | Kind::Seek { start, .. } | Kind::Stop { start, .. } = kind {
            let lane = self.lane(&scope, false)?;
            let known_start = lane.open.contains_key(&start) || lane.kept.continuation.latest() == Some(start)
                || lane.legacy_play.latest() == Some(start);
            if !known_start { return Ok(()); }
        }
        let reason = match &mut kind {
            Kind::Stop { duration_ms: None, why, .. } if !matches!(why, Stopped::Unknown) => {
                Some(std::mem::replace(why, Stopped::Unknown))
            }
            _ => None,
        };
        let is_start = matches!(kind, Kind::Start { .. });
        let placed = Record::new(id, at, kind).map_err(invalid)?.place(self.next_sequence()?).map_err(invalid)?;
        let row = if is_start {
            Row::start(&placed, facts.start(local)).map_err(invalid)?
        } else {
            encode(placed, &local, reason)?
        };
        self.append_row(&scope, row)
    }

    fn change(&mut self, effect: Change, now: u64) -> io::Result<()> {
        match effect {
            Change::Taken { account, life, ids, at_ms } => {
                let scope = Scope { account, life };
                if self.switch(&scope, false)? { self.lane(&scope, false)?.settle(ids, Outcome::Taken, at_ms)?; }
            }
            Change::Refused { account, life, ids } => {
                let scope = Scope { account, life };
                if self.switch(&scope, false)? { self.lane(&scope, false)?.settle(ids, Outcome::Refused, now)?; }
            }
            Change::LifeMoved { account, life } => {
                let folder = self.root.join(account.key()?);
                if !folder.exists() { return Ok(()); }
                let high: u64 = load(&folder.join("life.json"), 32)?.unwrap_or(0);
                if high > life { return Ok(()); }
                keep(&folder.join("life.json"), &life)?;
                for dir in fs::read_dir(&folder)? {
                    let dir = dir?;
                    let from = dir.file_name().to_str().and_then(|raw| raw.parse::<u64>().ok());
                    if from.is_some_and(|old| old < life) && dir.file_type()?.is_dir() {
                        fs::remove_dir_all(dir.path())?;
                    }
                }
                File::open(&folder)?.sync_all()?;
                if self.lane.as_ref().is_some_and(|lane| lane.scope.account == account && lane.scope.life < life) {
                    self.lane = None;
                }
            }
            Change::ResendAll { backend_id } => {
                let folder = self.root.join(Account { backend_id, account: 1 }.key()?).parent()
                    .ok_or_else(|| invalid(()))?.to_owned();
                if !folder.exists() { return Ok(()); }
                for account in fs::read_dir(folder)? {
                    let account = account?;
                    if !account.file_type()?.is_dir() { continue; }
                    for life in fs::read_dir(account.path())? {
                        let life = life?;
                        if !life.file_type()?.is_dir() { continue; }
                        let path = life.path().join("settled.json");
                        let mut kept: Kept = match load(&path, STATE_BYTES)? { Some(kept) => kept, None => continue };
                        kept.settled.retain(|_, entry| !entry.outcome.should_send(true));
                        keep(&path, &kept)?;
                    }
                }
                self.lane = None;
            }
        }
        Ok(())
    }

    fn continuation(&mut self, scope: &Scope, song: &str) -> io::Result<Value> {
        let lane = self.lane(scope, false)?;
        let recap_at = lane.rows().rev().find_map(|row| {
            matches!(row.ordinary()?.record().kind(), Kind::Start { .. }).then_some(row.at_ms())
        });
        let legacy_at = lane.legacy.iter().rev().find_map(|row| {
            matches!(row.record().kind(), Kind::Start { .. }).then_some(row.record().at_ms())
        });
        let play = match (legacy_at, recap_at, lane.kept.continuation.latest()) {
            (Some(old), Some(new), _) if old > new => &lane.legacy_play,
            (_, _, Some(_)) => &lane.kept.continuation,
            _ => &lane.legacy_play,
        };
        Ok(json!(play.for_song(song)))
    }
}

fn choose_form(root: &Path, scope: &Scope, confirmed: bool) -> io::Result<bool> {
    let account = root.join(scope.account.key()?);
    let high: u64 = load(&account.join("life.json"), 32)?.unwrap_or(0);
    if high > scope.life { return Ok(false); }
    let folder = scope.folder(root)?;
    let path = folder.join("switch.json");
    let mut kept = load(&path, 128)?;
    if kept.is_none() {
        let witness = journal::segment_numbers(&folder, "events")?.into_iter().rev().any(|first| {
            read(&folder.join(format!("{first}.events")), events::FILE_BYTES).ok()
                .and_then(|bytes| recap::read_journal(&bytes).ok())
                .is_some_and(|file| file.life == scope.life)
        });
        kept = witness.then_some(recap::Switch { life: scope.life });
    }
    match recap::recording_form(scope.life, kept, confirmed) {
        RecordingForm::Legacy => Ok(false),
        RecordingForm::Recap => Ok(true),
        RecordingForm::InstallSwitch(switch) => {
            keep(&path, &switch)?;
            Ok(true)
        }
    }
}

fn observe_continuation(state: &mut Continuation, row: &Row) {
    if let Some(event) = row.ordinary().filter(|event| event.sequence() > state.through()) {
        state.observe(event);
        row.close_legacy_play(state);
    }
}

fn encode(placed: Placed, local: &LocalTime, why: Option<Stopped>) -> io::Result<Row> {
    let mut value = to_value(placed)?;
    let mut fields = serde_json::Map::new();
    if let Some(offset) = local.offset_min.filter(|n| (-840..=840).contains(n)) {
        fields.insert("offset_min".into(), json!(offset));
    }
    if let Some(zone) = local.zone.as_ref().filter(|s| !s.is_empty() && s.len() <= 128 && !s.chars().any(char::is_control)) {
        fields.insert("zone".into(), json!(zone));
    }
    if !fields.is_empty() { value["local"] = Value::Object(fields); }
    if let Some(why) = why { value["event"]["why"] = to_value(why)?; }
    Row::read(&serde_json::to_vec(&value).map_err(invalid)?).map_err(invalid)
}

thread_local! { static WRITERS: RefCell<HashMap<PathBuf, Writer>> = RefCell::new(HashMap::new()); }

pub(super) fn call(request: Request) -> io::Result<Value> {
    let Request { root, action } = request;
    if matches!(action, Action::RecapWords {}) {
        return Ok(json!(nexus_core::nexus::account::Notice::RECAP_TEXT));
    }
    if let Action::RecapSwitched { scope } = &action {
        return Ok(json!(choose_form(&root.with_file_name(recap::JOURNAL_DIRECTORY), scope, false)?));
    }
    if let Action::RecapActivate { scope, confirmed, .. } = &action
        && !choose_form(&root.with_file_name(recap::JOURNAL_DIRECTORY), scope, *confirmed)?
    {
        return Ok(json!({"switched": false}));
    }
    WRITERS.with_borrow_mut(|writers| {
        if !writers.contains_key(&root) { writers.insert(root.clone(), Writer::open(root.clone())?); }
        let writer = writers.get_mut(&root).ok_or_else(|| invalid(()))?;
        match action {
            Action::RecapWords {} | Action::RecapSwitched { .. } => unreachable!(),
            Action::RecapActivate { scope, now, local, .. } => writer.activate(&scope, now, local),
            Action::RecapAppend { scope, records } => {
                if !writer.switch(&scope, false)? { return Err(invalid(())); }
                let mut now = 0;
                let mut changed = false;
                for record in records {
                    if record.scope != scope { return Err(invalid(())); }
                    now = now.max(record.at);
                    changed |= !matches!(record.data, Observation::Position { .. });
                    writer.observe(record)?;
                }
                let lane = writer.lane(&scope, false)?;
                if changed { lane.retain(now)?; }
                Ok(lane.waiting())
            }
            Action::RecapContinuation { scope, song_id } => {
                if !writer.switch(&scope, false)? { return Ok(Value::Null); }
                writer.continuation(&scope, &song_id)
            }
            Action::RecapRecent { scope } => {
                if !writer.switch(&scope, false)? { return Ok(json!([])); }
                let lane = writer.lane(&scope, false)?;
                let rows = lane.legacy.iter().chain(lane.rows().filter_map(Row::ordinary));
                to_value(nexus_core::nexus::record::recent_starts(rows.map(Placed::record)))
            }
            Action::RecapChange { effect, active, now } => {
                writer.change(effect, now)?;
                if let Some(scope) = active.filter(|scope| writer.switch(scope, false).unwrap_or(false)) {
                    let lane = writer.lane(&scope, false)?;
                    lane.retain(now)?;
                    Ok(lane.waiting())
                } else {
                    Ok(Value::Null)
                }
            }
            Action::RecapRead { account, life, from_sequence, max_events, max_bytes } => {
                let scope = Scope { account, life };
                if !writer.switch(&scope, false)? { return Ok(json!([])); }
                writer.lane(&scope, false)?.batch(from_sequence, max_events, max_bytes)
            }
        }
    })
}
