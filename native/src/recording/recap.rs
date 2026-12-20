//! Format 2 storage lives beside the shipped journal. The journal's single
//! writer owns these calls, including recovery, settlement and scope changes.
use super::{invalid, journal, private_directory, read, replace, to_value};
use journal::{Account, Observation, Scope};
use nexus_core::nexus::events::{
    self, EventId, Kind, Outcome, Placed, Record, Stopped,
    continuation::Continuation,
    recap::{self, ActionRow, Checkpoint, Credit, LocalTime, OffMarker, OnDisk, RecordingForm, Row, StartFacts},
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
const CLAIM_BYTES: usize = 8 * 1024 * 1024;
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
    /// RECENT-OFFLINE-OFF: Recently played for a life that does not record in the recap form
    /// here, read only (`through`: as far as the shipped writer has made its rows visible).
    RecapRecentRead { scope: Scope, through: u64 },
    RecapChange { effect: Change, active: Option<Scope>, now: u64 },
    RecapRead { account: Account, life: u64, from_sequence: u64, max_events: usize, max_bytes: usize },
    RecapAction { scope: Scope, press: Press, actions: Vec<ActionSpec>, claim: bool, now: u64 },
}

/// The press an action is recorded under: its id, time and local time, taken
/// when the person pressed, whatever happened since.
#[derive(Deserialize)]
struct Press {
    id: EventId,
    at: u64,
    #[serde(default)]
    local: LocalTime,
}

/// What took effect. The rows themselves are built by the shared core.
#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum ActionSpec {
    Like { target: String, target_id: String, liked: bool },
    Playlist { change: String, playlist_id: String, #[serde(default)] name: Option<String>, #[serde(default)] previous: Option<String> },
    PlaylistSongs { change: String, playlist_id: String, #[serde(default)] name: Option<String>, songs: Vec<String> },
    Download { added: bool, song_id: String },
    OfflineSwitched { on: bool },
}

fn action_rows(press: EventId, specs: Vec<ActionSpec>) -> io::Result<Vec<ActionRow>> {
    let mut rows = Vec::new();
    for spec in specs {
        match spec {
            ActionSpec::Like { target, target_id, liked } => {
                if let Some(target) = recap::LikeTarget::from_subsonic(&target) {
                    rows.push(recap::like(press, target, &target_id, liked));
                }
            }
            ActionSpec::Playlist { change, playlist_id, name, previous } => {
                let change = match change.as_str() {
                    "created" => recap::PlaylistChange::Created,
                    "renamed" => recap::PlaylistChange::Renamed,
                    "deleted" => recap::PlaylistChange::Deleted,
                    _ => return Err(invalid(())),
                };
                rows.push(recap::playlist(press, change, &playlist_id, name.as_deref(), previous.as_deref()));
            }
            ActionSpec::PlaylistSongs { change, playlist_id, name, songs } => {
                let change = match change.as_str() {
                    "added" => recap::SongsChange::Added,
                    "removed" => recap::SongsChange::Removed,
                    _ => return Err(invalid(())),
                };
                rows.extend(recap::playlist_songs(press, change, &playlist_id, name.as_deref(), songs.iter().map(String::as_str)));
            }
            ActionSpec::Download { added, song_id } => rows.push(recap::download(press, added, &song_id)),
            ActionSpec::OfflineSwitched { on } => rows.push(recap::offline_switched(press, on)),
        }
    }
    Ok(rows)
}

/// An action of several rows, kept until every row is in the journal, so a
/// process that ends part-way finishes it at the next activation.
#[derive(Serialize, Deserialize)]
struct Intent {
    at: u64,
    local: LocalTime,
    rows: Vec<(EventId, Value)>,
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum Change {
    Taken { account: Account, life: u64, ids: Vec<EventId>, at_ms: u64 },
    Refused { account: Account, life: u64, ids: Vec<EventId> },
    LifeMoved { account: Account, life: u64 },
    ResendAll { backend_id: String },
    /// A2: the server answered `accepted` or `on` for this life (core's `RecapJournalDo::SwitchOn`).
    SwitchOn { account: Account, life: u64 },
    /// A2: the server answered `off` or `not_told`, or a Switch off is going to it
    /// (core's `RecapJournalDo::SwitchOff`).
    SwitchOff { account: Account, life: u64 },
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
    claims: Option<HashSet<EventId>>,
}

/// The readable segments of a life's recap journal, read only.
fn segments(folder: &Path, life: u64) -> io::Result<BTreeMap<u64, Segment>> {
    let mut files = BTreeMap::new();
    for first in journal::segment_numbers(folder, "events")? {
        let path = folder.join(format!("{first}.events"));
        let Ok(bytes) = read(&path, events::FILE_BYTES) else { continue; };
        let Ok(file) = recap::read_journal(&bytes) else { continue; };
        if file.life != life { continue; }
        // Keep readable objects, and start a new segment after a torn tail.
        files.insert(first, Segment {
            rows: file.rows, bytes: bytes.len(), complete: file.skipped_lines == 0,
        });
    }
    Ok(files)
}

impl Lane {
    fn scan(legacy_root: &Path, folder: PathBuf, scope: Scope) -> io::Result<Self> {
        let files = segments(&folder, scope.life)?;
        // Settlements that cannot be read are treated as none: those rows are sent again,
        // and the server keeps each original id once.
        let mut kept: Kept = match load(&folder.join("settled.json"), STATE_BYTES) {
            Ok(kept) => kept.unwrap_or_default(),
            Err(error) if error.kind() == io::ErrorKind::InvalidData => Kept::default(),
            Err(error) => return Err(error),
        };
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
        Ok(Self { scope, folder, files, kept, pending, ids, legacy, legacy_play, open, claims: None })
    }

    /// Likes that can be offered again by a replay are claimed once, durably,
    /// before their row: a later offer of the same press records nothing.
    fn claimed(&mut self, id: EventId) -> io::Result<bool> {
        if self.claims.is_none() {
            let mut claims = HashSet::new();
            match read(&self.folder.join("claims"), CLAIM_BYTES) {
                Ok(bytes) => claims.extend(bytes.split(|byte| *byte == b'\n')
                    .filter_map(|line| std::str::from_utf8(line).ok().and_then(EventId::from_hex))),
                Err(error) if error.kind() == io::ErrorKind::NotFound => {}
                Err(error) => return Err(error),
            }
            self.claims = Some(claims);
        }
        Ok(self.claims.as_ref().is_some_and(|claims| claims.contains(&id)))
    }

    fn claim(&mut self, id: EventId) -> io::Result<()> {
        private_directory(&self.folder)?;
        let path = self.folder.join("claims");
        let new = !path.exists();
        let mut file = OpenOptions::new().append(true).create(true).open(&path)?;
        // Each claim on its own line, even after a torn one.
        file.write_all(format!("\n{}\n", id.to_hex()).as_bytes())?;
        file.sync_all()?;
        if new { File::open(&self.folder)?.sync_all()?; }
        self.claims.get_or_insert_with(HashSet::new).insert(id);
        Ok(())
    }

    fn intent(&self, press: EventId) -> PathBuf {
        self.folder.join("actions").join(format!("{}.json", press.to_hex()))
    }

    fn intents(&self) -> io::Result<Vec<(PathBuf, Option<Intent>)>> {
        let folder = self.folder.join("actions");
        let entries = match fs::read_dir(&folder) {
            Ok(entries) => entries,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(error) => return Err(error),
        };
        let mut intents = Vec::new();
        for entry in entries {
            let path = entry?.path();
            if path.extension().is_some_and(|ext| ext == "json") {
                // Written whole by replacement: one that cannot be read held nothing usable.
                let intent = read(&path, STATE_BYTES).ok().and_then(|bytes| serde_json::from_slice(&bytes).ok());
                intents.push((path, intent));
            } else if path.extension().is_some_and(|ext| ext == "next") {
                // A replacement cut before its rename: the intent was never kept, and its
                // action never recorded (absent, not wrong). Only the leftover goes.
                intents.push((path, None));
            }
        }
        intents.sort_by(|a, b| a.0.cmp(&b.0));
        Ok(intents)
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

    /// One plan over both journals of this life, oldest first, inside the one cap.
    /// `appending`: this is the lane rows go to now, so its open tail is kept.
    fn retain(&mut self, legacy_root: &Path, now: u64, appending: bool) -> io::Result<()> {
        let active = self.files.last_key_value().map(|(first, _)| *first).filter(|_| appending);
        let (legacy_firsts, legacy) = journal::retention_segments(legacy_root, &self.scope)?;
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
        let planned = recap::retention(&legacy, &plan, self.scope.life, now);
        if !planned.legacy.is_empty() || planned.dropped != 0 {
            let firsts: Vec<_> = planned.legacy.iter().map(|&index| legacy_firsts[index]).collect();
            journal::remove_for_recap(legacy_root, &self.scope, &firsts, planned.dropped)?;
            // The removed rows leave the basis; the last play's identity stays with the shipped state.
            let (rows, play) = journal::recap_basis(legacy_root, &self.scope)?;
            self.legacy = rows;
            self.legacy_play = play;
        }
        let remove = planned.recap;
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
    /// Claims this process made whose rows are not all written yet: a retry
    /// of the same press writes them.
    claiming: HashSet<EventId>,
    /// Other accounts' lanes (or folders) this process could not sweep (ruling: never this
    /// account's recording). Each is counted once, as a loss, in the activation's answer.
    swept_bad: HashSet<String>,
}

impl Writer {
    fn open(legacy: PathBuf) -> io::Result<Self> {
        let root = legacy.with_file_name(recap::JOURNAL_DIRECTORY);
        // The second copy of the reservation, rewritten at every raise: the highest wins.
        let copy = load::<u64>(&root.join(COPY), 32).ok().flatten().unwrap_or(0);
        // A reservation that cannot be read is rebuilt, never below a number this phone used:
        // the rows left, the copy, and the shipped reservation every recap number came from.
        let reserved = match load(&root.join("sequence.json"), 32) {
            Ok(reserved) => reserved.unwrap_or(0).max(copy),
            Err(error) if error.kind() == io::ErrorKind::InvalidData => {
                let high = high_sequence(&root)?.max(copy).max(journal::reserved(&legacy)?);
                keep(&root.join(COPY), &high)?;
                keep(&root.join("sequence.json"), &high)?;
                high
            }
            Err(error) => return Err(error),
        };
        Ok(Self { root, legacy, sequence: reserved, reserved, lane: None, recovered: HashSet::new(), claiming: HashSet::new(), swept_bad: HashSet::new() })
    }

    /// The shipped journal reserves every number, as on Windows: an older app put back
    /// over this data continues above them (rule 6).
    fn next_sequence(&mut self) -> io::Result<u64> {
        let sequence = journal::take_sequence(&self.legacy, self.sequence)?;
        if sequence > self.reserved {
            let reserved = sequence.saturating_add(63);
            keep(&self.root.join(COPY), &reserved)?;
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
        #[cfg(test)]
        if let Some(left) = FAIL_APPENDS_AFTER.get() {
            if left == 0 {
                self.lane = None;
                return Err(io::Error::other("the test stopped this append"));
            }
            FAIL_APPENDS_AFTER.set(Some(left - 1));
        }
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

    /// Rows already in the journal keep their place; the rest are placed now
    /// with the press's time and local time, in order.
    fn write_rows(&mut self, scope: &Scope, at: u64, local: &LocalTime, rows: impl IntoIterator<Item = (EventId, Value)>) -> io::Result<()> {
        for (id, event) in rows {
            if self.lane(scope, false)?.ids.contains(&id) { continue; }
            let row = recap::action_row(id, self.next_sequence()?, at, local, &event).map_err(invalid)?;
            self.append_row(scope, row)?;
        }
        Ok(())
    }

    fn action(&mut self, scope: &Scope, press: Press, specs: Vec<ActionSpec>, claim: bool, now: u64) -> io::Result<()> {
        let rows = action_rows(press.id, specs)?;
        if rows.is_empty() { return Ok(()); }
        if claim && !self.claiming.contains(&press.id) {
            let lane = self.lane(scope, false)?;
            if lane.claimed(press.id)? { return Ok(()); }
            lane.claim(press.id)?;
            self.claiming.insert(press.id);
        }
        let several = rows.len() > 1;
        if several {
            let intent = Intent { at: press.at, local: press.local.clone(), rows: rows.iter().map(|row| (row.id, row.event.clone())).collect() };
            keep(&self.lane(scope, false)?.intent(press.id), &intent)?;
        }
        self.write_rows(scope, press.at, &press.local, rows.into_iter().map(|row| (row.id, row.event)))?;
        if several { journal::remove(&self.lane(scope, false)?.intent(press.id))?; }
        self.claiming.remove(&press.id);
        self.retain(scope, now, true)
    }

    fn retain(&mut self, scope: &Scope, now: u64, appending: bool) -> io::Result<()> {
        let legacy = self.legacy.clone();
        self.lane(scope, false)?.retain(&legacy, now, appending)
    }

    /// The lives and lanes of other accounts on this phone: a retired life goes, and a lane
    /// nothing is appended to is planned with its own shipped files (settled rows past their
    /// time, or the cap). The writer's current lane is untouched. Another account's files can
    /// never stop this account's recording: each failure is counted and the sweep goes on.
    fn sweep(&mut self, active: &Scope, now: u64) -> u64 {
        let mut folders = 0;
        let mut faults = 0;
        for scope in other_lanes(&self.root, &active.account, &mut folders) {
            let swept = (|| {
                self.retire(&scope.account, scope.life)?;
                if !scope.folder(&self.root)?.exists() { return Ok(()); }
                let mut lane = Lane::scan(&self.legacy, scope.folder(&self.root)?, scope.clone())?;
                lane.retain(&self.legacy, now, false)
            })();
            if swept.is_err() && self.swept_bad.insert(format!("{}/{}", scope.account.key().unwrap_or_default(), scope.life)) {
                faults += 1;
            }
        }
        if folders > 0 && self.swept_bad.insert("folders".to_owned()) { faults += folders; }
        faults
    }

    /// Finish actions of several rows that an earlier process left part-way.
    fn finish_intents(&mut self, scope: &Scope) -> io::Result<()> {
        for (path, intent) in self.lane(scope, false)?.intents()? {
            if let Some(intent) = intent {
                self.write_rows(scope, intent.at, &intent.local, intent.rows)?;
            }
            journal::remove(&path)?;
        }
        Ok(())
    }

    fn activate(&mut self, scope: &Scope, now: u64, local: LocalTime) -> io::Result<Value> {
        self.retire(&scope.account, scope.life)?;
        self.lane(scope, true)?;
        self.recover(scope, now, &local)?;
        self.finish_intents(scope)?;
        self.retain(scope, now, true)?;
        let faults = self.sweep(scope, now);
        Ok(json!({"switched": true, "waiting": self.lane(scope, false)?.waiting(), "sweep_faults": faults}))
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

    /// Lives before this one were erased on purpose: their rows go, and a late
    /// row of theirs finds the high-water mark and records nothing.
    fn retire(&mut self, account: &Account, life: u64) -> io::Result<()> {
        let folder = self.root.join(account.key()?);
        if !folder.exists() { return Ok(()); }
        let high = high_water(&folder)?;
        if high > life { return Ok(()); }
        let mut older = false;
        for dir in fs::read_dir(&folder)? {
            let dir = dir?;
            let from = dir.file_name().to_str().and_then(|raw| raw.parse::<u64>().ok());
            older |= from.is_some_and(|old| old < life) && dir.file_type()?.is_dir();
        }
        if high == life && !older { return Ok(()); }
        keep(&folder.join("life.json"), &life)?;
        for dir in fs::read_dir(&folder)? {
            let dir = dir?;
            let from = dir.file_name().to_str().and_then(|raw| raw.parse::<u64>().ok());
            if from.is_some_and(|old| old < life) && dir.file_type()?.is_dir() {
                fs::remove_dir_all(dir.path())?;
            }
        }
        File::open(&folder)?.sync_all()?;
        if self.lane.as_ref().is_some_and(|lane| lane.scope.account == *account && lane.scope.life < life) {
            self.lane = None;
        }
        Ok(())
    }

    fn change(&mut self, effect: Change, now: u64) -> io::Result<()> {
        match effect {
            Change::Taken { account, life, ids, at_ms } => {
                let scope = Scope { account, life };
                // A2: by id, whatever the form now: rows journalled before an off are settled once.
                if self.has_lane(&scope)? { self.lane(&scope, false)?.settle(ids, Outcome::Taken, at_ms)?; }
            }
            Change::Refused { account, life, ids } => {
                let scope = Scope { account, life };
                if self.has_lane(&scope)? { self.lane(&scope, false)?.settle(ids, Outcome::Refused, now)?; }
            }
            Change::LifeMoved { account, life } => self.retire(&account, life)?,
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
            Change::SwitchOn { account, life } => switch_recap(&self.root, &self.legacy, &Scope { account, life }, true)?,
            Change::SwitchOff { account, life } => switch_recap(&self.root, &self.legacy, &Scope { account, life }, false)?,
        }
        Ok(())
    }

    /// A2: this life's recap journal, whatever the form: it was not retired and has a file on disk.
    fn has_lane(&self, scope: &Scope) -> io::Result<bool> {
        let account = self.root.join(scope.account.key()?);
        if account.exists() && high_water(&account)? > scope.life { return Ok(false); }
        Ok(!journal::segment_numbers(&scope.folder(&self.root)?, "events")?.is_empty())
    }

    /// What core is told is waiting in this life's recap journal: whenever it records in the
    /// recap form, and while any row of it is pending however it records now (A2: rows
    /// journalled before an off are still sent, and settled once).
    fn report(&mut self, scope: &Scope, now: u64) -> io::Result<Value> {
        if self.switch(scope, false)? {
            self.retain(scope, now, true)?;
            return Ok(self.lane(scope, false)?.waiting());
        }
        if !self.has_lane(scope)? { return Ok(Value::Null); }
        let lane = self.lane(scope, false)?;
        Ok(if lane.pending.is_empty() { Value::Null } else { lane.waiting() })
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

/// RECENT-OFFLINE-OFF: Recently played for a life that does not record in the recap form here
/// (Off said or on disk, or the form not known yet). The shipped journal's Starts as far as its
/// writer has made them visible, beside the Starts of this life's recap journal, which were
/// journalled before the Off. A life the recap journal has moved on from (its high-water, read
/// without saving a rebuilt `life.json`) is not read, though its folder is left behind.
///
/// Reads only: no writer is opened, no Off retried, nothing recovered, repaired or saved; those
/// stay with the writers. A torn last line is skipped, as the writers' scans skip it.
fn recent_read(legacy: &Path, scope: &Scope, through: u64) -> io::Result<Value> {
    // With no ordinary Start in it the answer is what the line gave, nothing, so the phone shows
    // its own Recently played file as before: the plays from before the Off come only beside one.
    let Some(shipped) = journal::visible_starts(legacy, scope, through)?.filter(|starts| !starts.is_empty())
    else { return Ok(json!([])); };
    let root = legacy.with_file_name(recap::JOURNAL_DIRECTORY);
    let account = root.join(scope.account.key()?);
    let retired = account.exists() && newest_life(&account)? > scope.life;
    let segments = if retired { BTreeMap::new() } else { segments(&scope.folder(&root)?, scope.life)? };
    let recap = segments.values().flat_map(|segment| &segment.rows).filter_map(Row::ordinary);
    to_value(nexus_core::nexus::record::recent_starts(shipped.iter().chain(recap).map(Placed::record)))
}

/// The newest life of every account on this phone except `active`'s. A folder that
/// cannot be read is counted in `faults` and passed over.
fn other_lanes(root: &Path, active: &Account, faults: &mut u64) -> Vec<Scope> {
    let mut lanes = Vec::new();
    let backends = match fs::read_dir(root) {
        Ok(entries) => entries,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return lanes,
        Err(_) => { *faults += 1; return lanes; }
    };
    for backend in backends {
        let Ok(backend) = backend else { *faults += 1; continue };
        if !backend.file_type().is_ok_and(|kind| kind.is_dir()) { continue; }
        let Some(backend_id) = backend.file_name().to_str().map(str::to_owned) else { continue };
        let Ok(accounts) = fs::read_dir(backend.path()) else { *faults += 1; continue };
        for account in accounts {
            let Ok(account) = account else { *faults += 1; continue };
            let Some(number) = account.file_name().to_str().and_then(|raw| raw.parse::<u64>().ok()) else { continue };
            if !account.file_type().is_ok_and(|kind| kind.is_dir()) { continue; }
            let Ok(owner) = serde_json::from_value::<Account>(json!({"backend_id": backend_id, "account": number})) else { continue };
            if owner == *active { continue; }
            let life = high_water(&account.path()).and_then(|high| Ok(high.max(
                fs::read_dir(account.path())?.filter_map(Result::ok)
                    .filter_map(|dir| dir.file_name().to_str().and_then(|raw| raw.parse::<u64>().ok())).max().unwrap_or(0))));
            match life {
                Ok(life) => lanes.push(Scope { account: owner, life }),
                Err(_) => *faults += 1,
            }
        }
    }
    lanes
}

/// The highest number the recap journal has reserved or used, for the shipped journal's
/// own reservation: its `sequence.json`, or, when that cannot be read, its highest row.
/// Best effort: what cannot be read here is raised again at the next recap number.
pub(super) fn reserved_on_disk(root: &Path) -> u64 {
    let copy = load::<u64>(&root.join(COPY), 32).ok().flatten().unwrap_or(0);
    let kept = match load::<u64>(&root.join("sequence.json"), 32) {
        Ok(Some(reserved)) => reserved,
        _ => high_sequence(root).unwrap_or(0),
    };
    kept.max(copy)
}

/// The second copy of the recap reservation, beside `sequence.json`.
const COPY: &str = "reserved.json";

/// The newest life this account has recorded under. A `life.json` that cannot
/// be read is rebuilt from the life folders present: the newest folder is the
/// current life, and older ones are retired.
fn high_water(account: &Path) -> io::Result<u64> {
    match load::<u64>(&account.join("life.json"), 32) {
        Ok(high) => Ok(high.unwrap_or(0)),
        Err(error) if error.kind() == io::ErrorKind::InvalidData => {
            let high = newest_folder(account)?;
            keep(&account.join("life.json"), &high)?;
            Ok(high)
        }
        Err(error) => Err(error),
    }
}

/// The same, read only: a `life.json` that cannot be read is rebuilt in memory, not saved.
fn newest_life(account: &Path) -> io::Result<u64> {
    match load::<u64>(&account.join("life.json"), 32) {
        Ok(high) => Ok(high.unwrap_or(0)),
        Err(error) if error.kind() == io::ErrorKind::InvalidData => newest_folder(account),
        Err(error) => Err(error),
    }
}

/// The newest numbered life folder of an account.
fn newest_folder(account: &Path) -> io::Result<u64> {
    let mut high = 0;
    for dir in fs::read_dir(account)? {
        let dir = dir?;
        if let Some(life) = dir.file_name().to_str().and_then(|raw| raw.parse::<u64>().ok())
            && dir.file_type()?.is_dir()
        {
            high = high.max(life);
        }
    }
    Ok(high)
}

fn choose_form(root: &Path, scope: &Scope, confirmed: bool) -> io::Result<bool> {
    let account = root.join(scope.account.key()?);
    let high = if account.exists() { high_water(&account)? } else { 0 };
    if high > scope.life { return Ok(false); }
    retry_offs(root);
    let folder = scope.folder(root)?;
    let mut disk = on_disk(&folder, scope.life)?;
    // An off not yet on disk holds for this run (A2).
    if OFFS_UNWRITTEN.with_borrow(|offs| offs.contains(&(root.to_owned(), scope.clone()))) {
        disk.off = OffMarker::Kept(recap::SwitchedOff { life: scope.life });
        disk.switch = None;
    }
    // A2: core's one decision for both apps' journals; the phone decides nothing itself.
    match recap::recap_form(scope.life, disk, confirmed) {
        RecordingForm::Legacy => Ok(false),
        RecordingForm::Recap => Ok(true),
        RecordingForm::InstallSwitch(switch) => {
            keep(&folder.join(recap::SWITCH_FILE), &switch)?;
            Ok(true)
        }
    }
}

/// A2: what this life's recap journal directory holds that decides the form, for core's
/// `recap_form`. A switch file that cannot be read is no switch (records less; a confirmation
/// rewrites it); an off marker that is there and cannot be read is an off.
fn on_disk(folder: &Path, life: u64) -> io::Result<OnDisk> {
    let switch = load::<recap::Switch>(&folder.join(recap::SWITCH_FILE), 128).ok().flatten();
    let off = match load::<recap::SwitchedOff>(&folder.join(recap::OFF_FILE), 128) {
        Ok(None) => OffMarker::Absent,
        Ok(Some(marker)) => OffMarker::Kept(marker),
        Err(_) => OffMarker::Unreadable,
    };
    let recap_file_of_life = journal::segment_numbers(folder, "events")?.into_iter().rev().any(|first| {
        read(&folder.join(format!("{first}.events")), events::FILE_BYTES).ok()
            .and_then(|bytes| recap::read_journal(&bytes).ok())
            .is_some_and(|file| file.life == life)
    });
    Ok(OnDisk { switch, off, recap_file_of_life })
}

thread_local! {
    /// A2: core's Switch offs whose marker is not on disk yet, by recap root and life: held for
    /// the rest of this run (the old form) and written again at the next call.
    static OFFS_UNWRITTEN: RefCell<HashSet<(PathBuf, Scope)>> = RefCell::new(HashSet::new());
}

/// The off marker first, then the switch file goes: a crash between leaves both, which reads
/// as off.
fn write_off(root: &Path, scope: &Scope) -> io::Result<()> {
    let folder = scope.folder(root)?;
    keep_off(&folder.join(recap::OFF_FILE), &recap::SwitchedOff { life: scope.life })?;
    journal::remove(&folder.join(recap::SWITCH_FILE))
}

/// The marker's write alone: a test can make it fail (as a full disk would) to see the switch file stay.
fn keep_off(path: &Path, marker: &recap::SwitchedOff) -> io::Result<()> {
    #[cfg(test)]
    if FAIL_OFF_WRITES.get() { return Err(io::Error::other("the test stopped this write")); }
    keep(path, marker)
}

fn retry_offs(root: &Path) {
    let waiting: Vec<_> = OFFS_UNWRITTEN.with_borrow(|offs| offs.iter().filter(|(at, _)| at == root).cloned().collect());
    for key in waiting {
        if write_off(root, &key.1).is_ok() { OFFS_UNWRITTEN.with_borrow_mut(|offs| offs.remove(&key)); }
    }
}

/// A2: core's SwitchOn (`on`) or SwitchOff for this life, kept on disk before anything else is
/// recorded. An off holds in memory from the start, so a marker that cannot be written is still
/// the old form for the rest of this run; an on holds only once both files are done. One for a
/// life older than the journal's is not kept.
fn switch_recap(root: &Path, legacy: &Path, scope: &Scope, on: bool) -> io::Result<()> {
    let account = root.join(scope.account.key()?);
    if account.exists() && high_water(&account)? > scope.life { return Ok(()); }
    let key = (root.to_owned(), scope.clone());
    if on {
        let folder = scope.folder(root)?;
        keep(&folder.join(recap::SWITCH_FILE), &recap::Switch { life: scope.life })?;
        journal::remove(&folder.join(recap::OFF_FILE))?;
        OFFS_UNWRITTEN.with_borrow_mut(|offs| offs.remove(&key));
    } else {
        OFFS_UNWRITTEN.with_borrow_mut(|offs| offs.insert(key.clone()));
        // The shipped journal plans its own files again, as at a start while off.
        journal::recap_released(legacy, scope)?;
        if write_off(root, scope).is_ok() { OFFS_UNWRITTEN.with_borrow_mut(|offs| offs.remove(&key)); }
    }
    Ok(())
}

/// The highest sequence of any recap row kept on this phone.
fn high_sequence(root: &Path) -> io::Result<u64> {
    let mut high = 0;
    let Ok(backends) = fs::read_dir(root) else { return Ok(0) };
    for backend in backends.filter_map(Result::ok) {
        let Ok(accounts) = fs::read_dir(backend.path()) else { continue };
        for account in accounts.filter_map(Result::ok) {
            let Ok(lives) = fs::read_dir(account.path()) else { continue };
            for life in lives.filter_map(Result::ok) {
                // (Beside the life folders: the account's `life.json`.)
                if !life.file_type().is_ok_and(|kind| kind.is_dir()) { continue; }
                for first in journal::segment_numbers(&life.path(), "events")? {
                    high = high.max(first);
                    let Ok(bytes) = read(&life.path().join(format!("{first}.events")), events::FILE_BYTES) else { continue };
                    if let Ok(file) = recap::read_journal(&bytes) {
                        high = high.max(file.rows.iter().map(Row::sequence).max().unwrap_or(0));
                    }
                }
            }
        }
    }
    Ok(high)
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

#[cfg(test)]
thread_local! {
    /// Appends left before the next one fails, as a full phone or a cut process would.
    pub(super) static FAIL_APPENDS_AFTER: std::cell::Cell<Option<usize>> = const { std::cell::Cell::new(None) };
    /// The off marker cannot be written, as on a disk that refuses writes.
    pub(super) static FAIL_OFF_WRITES: std::cell::Cell<bool> = const { std::cell::Cell::new(false) };
}

pub(super) fn call(request: Request) -> io::Result<Value> {
    let Request { root, action } = request;
    if matches!(action, Action::RecapWords {}) {
        return Ok(json!(nexus_core::nexus::account::Notice::RECAP_TEXT));
    }
    // RECENT-OFFLINE-OFF: a read only, before any writer, form choice or retried Off.
    if let Action::RecapRecentRead { scope, through } = &action {
        return recent_read(&root, scope, *through);
    }
    if let Action::RecapSwitched { scope } = &action {
        return Ok(json!(choose_form(&root.with_file_name(recap::JOURNAL_DIRECTORY), scope, false)?));
    }
    if let Action::RecapActivate { scope, confirmed, .. } = &action
        && !choose_form(&root.with_file_name(recap::JOURNAL_DIRECTORY), scope, *confirmed)?
    {
        // A2: not the recap form now, but rows of this life journalled before an off are
        // still offered to core (read without recovery or anything written).
        let recap_root = root.with_file_name(recap::JOURNAL_DIRECTORY);
        if journal::segment_numbers(&scope.folder(&recap_root)?, "events")?.is_empty() {
            return Ok(json!({"switched": false}));
        }
    }
    WRITERS.with_borrow_mut(|writers| {
        if !writers.contains_key(&root) { writers.insert(root.clone(), Writer::open(root.clone())?); }
        let writer = writers.get_mut(&root).ok_or_else(|| invalid(()))?;
        match action {
            Action::RecapWords {} | Action::RecapSwitched { .. } | Action::RecapRecentRead { .. } => unreachable!(),
            Action::RecapActivate { scope, now, local, .. } => {
                if !writer.switch(&scope, false)? {
                    return Ok(json!({"switched": false, "waiting": writer.report(&scope, now)?}));
                }
                writer.activate(&scope, now, local)
            }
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
                if changed { writer.retain(&scope, now, true)?; }
                Ok(writer.lane(&scope, false)?.waiting())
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
                match active {
                    Some(scope) => writer.report(&scope, now),
                    None => Ok(Value::Null),
                }
            }
            Action::RecapAction { scope, press, actions, claim, now } => {
                // The switch was decided at the press. A life retired since records nothing.
                if !writer.switch(&scope, false)? { return Ok(Value::Null); }
                writer.action(&scope, press, actions, claim, now)?;
                Ok(writer.lane(&scope, false)?.waiting())
            }
            Action::RecapRead { account, life, from_sequence, max_events, max_bytes } => {
                let scope = Scope { account, life };
                // A2: the unsettled rows of the life, whatever the form now.
                if !writer.has_lane(&scope)? { return Ok(json!([])); }
                writer.lane(&scope, false)?.batch(from_sequence, max_events, max_bytes)
            }
        }
    })
}
