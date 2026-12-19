//! The two journals share one plan for storage and one run of sequence numbers,
//! and a damaged small file does not stop recording for good.
use super::{TestRoot, invalid, journal, recap};
use nexus_core::nexus::events::{self, EventId, Kind, Record, recap as core_recap};
use serde_json::{Value, json};
use std::{fs, path::PathBuf};

const BACKEND: &str = "02020202020202020202020202020202";
const DAY: u64 = 24 * 60 * 60 * 1000;
const NOW: u64 = 1_800_000_000_000;

fn scope(account: u64, life: u64) -> Value {
    json!({"account": {"backend_id": BACKEND, "account": account}, "life": life})
}

fn recap_call(root: &TestRoot, body: Value) -> std::io::Result<Value> {
    let mut object = body.as_object().unwrap().clone();
    object.insert("root".to_owned(), json!(root.0.join("nexus-listening")));
    recap::call(serde_json::from_value(Value::Object(object)).map_err(invalid)?)
}

fn legacy_call(root: &TestRoot, body: Value) -> Value {
    let mut object = body.as_object().unwrap().clone();
    object.insert("root".to_owned(), json!(root.0.join("nexus-listening")));
    journal::call(serde_json::from_value(Value::Object(object)).unwrap()).unwrap()
}

/// Recap activation as the phone's writer makes it, then the shipped summary it publishes.
fn activate(root: &TestRoot, account: u64, life: u64, confirmed: bool, now: u64) -> Value {
    let result = recap_call(root, json!({"recap_activate": {"scope": scope(account, life), "confirmed": confirmed,
        "now": now, "local": {}}})).unwrap();
    if result["switched"] == true {
        legacy_call(root, json!({"legacy_after_recap": {"scope": scope(account, life)}}));
    } else {
        legacy_call(root, json!({"activate": {"scope": scope(account, life), "now": now}}));
    }
    result
}

fn fresh<T: Send>(work: impl FnOnce() -> T + Send) -> T {
    std::thread::scope(|worker| worker.spawn(work).join().unwrap())
}

fn legacy_dir(root: &TestRoot, account: u64, life: u64) -> PathBuf {
    root.0.join("nexus-listening").join(BACKEND).join(account.to_string()).join(life.to_string())
}

fn recap_dir(root: &TestRoot, account: u64, life: u64) -> PathBuf {
    root.0.join("listening-recap").join(BACKEND).join(account.to_string()).join(life.to_string())
}

fn files(dir: &PathBuf) -> Vec<u64> {
    journal::segment_numbers(dir, "events").unwrap()
}

fn search(id: u64, at: u64) -> Value {
    json!({"scope": scope(1, 1), "id": format!("{id:032x}"), "at": at,
        "data": {"search": {"words": "a fictional search", "found": 3, "requests": false}}})
}

fn state(root: &TestRoot) -> Value {
    serde_json::from_slice(&fs::read(root.0.join("nexus-listening").join("state.json")).unwrap()).unwrap()
}

fn id_of(sequence: u64, tag: u8) -> EventId {
    let mut id = [tag; 16];
    id[..8].copy_from_slice(&sequence.to_be_bytes());
    EventId::from_bytes(id)
}

/// A shipped journal file of 1 MiB of unsent searches, at `at`, written by the core's own
/// append. Returns the next sequence and the ids written.
fn legacy_file(dir: &PathBuf, life: u64, first: u64, at: u64) -> (u64, Vec<EventId>) {
    let mut bytes: Vec<u8> = Vec::new();
    let mut ids = Vec::new();
    let mut sequence = first;
    loop {
        let kind = Kind::Search { words: "w".repeat(100), found: 1, where_: events::SearchedIn::Library };
        let placed = Record::new(id_of(sequence, 7), at, kind).unwrap().place(sequence).unwrap();
        let tail = (!bytes.is_empty()).then(|| events::FileTail { life, bytes: bytes.len(), last_byte: b'\n' });
        let append = events::append(life, tail, &placed).unwrap();
        if append.new_file && !bytes.is_empty() { break; }
        bytes.extend(append.bytes);
        ids.push(id_of(sequence, 7));
        sequence += 1;
    }
    fs::create_dir_all(dir).unwrap();
    fs::write(dir.join(format!("{first}.events")), bytes).unwrap();
    (sequence, ids)
}

/// A recap journal file of 1 MiB of unsent playlist rows, at `at`.
fn recap_file(dir: &PathBuf, life: u64, first: u64, at: u64) -> (u64, Vec<EventId>) {
    let mut bytes: Vec<u8> = Vec::new();
    let mut ids = Vec::new();
    let mut sequence = first;
    let songs: Vec<String> = (0..24).map(|n| format!("{n:0>200}")).collect();
    loop {
        let rows = core_recap::playlist_songs(id_of(sequence, 1), core_recap::SongsChange::Added, "pl", None,
            songs.iter().map(String::as_str));
        let row = core_recap::action_row(rows[0].id, sequence, at, &Default::default(), &rows[0].event).unwrap();
        let tail = (!bytes.is_empty()).then(|| events::FileTail { life, bytes: bytes.len(), last_byte: b'\n' });
        let append = core_recap::append_journal(life, tail, &row).unwrap();
        if append.new_file && !bytes.is_empty() { break; }
        bytes.extend(append.bytes);
        ids.push(rows[0].id);
        sequence += 1;
    }
    fs::create_dir_all(dir).unwrap();
    fs::write(dir.join(format!("{first}.events")), bytes).unwrap();
    (sequence, ids)
}

fn recap_rows(dir: &PathBuf) -> Vec<core_recap::Row> {
    let mut rows: Vec<_> = fs::read_dir(dir).unwrap().map(|f| f.unwrap().path())
        .filter(|p| p.extension().is_some_and(|e| e == "events"))
        .flat_map(|p| core_recap::read_journal(&fs::read(p).unwrap()).unwrap().rows).collect();
    rows.sort_by_key(|row| row.sequence());
    rows
}

fn hex(ids: &[EventId]) -> Vec<String> {
    ids.iter().map(|id| serde_json::to_value(id).unwrap().as_str().unwrap().to_owned()).collect()
}

fn event_bytes(dirs: &[PathBuf]) -> u64 {
    dirs.iter().flat_map(|dir| fs::read_dir(dir).unwrap()).map(|f| f.unwrap().path())
        .filter(|p| p.extension().is_some_and(|e| e == "events"))
        .map(|p| fs::metadata(p).unwrap().len()).sum()
}

fn files_full(root: &TestRoot) -> u64 {
    state(root)["loss"]["files_full"].as_u64().unwrap_or(0)
}

fn offline(root: &TestRoot, account: u64, life: u64, press: u64, on: bool) {
    recap_call(root, json!({"recap_action": {"scope": scope(account, life), "claim": false, "now": NOW,
        "press": {"id": format!("{press:032x}"), "at": NOW}, "actions": [{"offline_switched": {"on": on}}]}})).unwrap();
}

#[test]
fn both_journals_share_one_waiting_cap_and_the_oldest_files_go_first() {
    let root = TestRoot::scratch();
    // 40 older shipped files and 30 newer recap files, all unsent: over 64 MiB together,
    // under it apart.
    let mut next = 1_000;
    for file in 0..40 { next = legacy_file(&legacy_dir(&root, 1, 1), 1, next, NOW - 30 * DAY + file).0; }
    // The shipped journal was this account's before the switch: under the cap on its own.
    fresh(|| legacy_call(&root, json!({"activate": {"scope": scope(1, 1), "now": NOW}})));
    assert_eq!(files(&legacy_dir(&root, 1, 1)).len(), 40);
    for file in 0..30 { next = recap_file(&recap_dir(&root, 1, 1), 1, next, NOW - DAY + file).0; }
    let legacy_before = files(&legacy_dir(&root, 1, 1));
    assert_eq!(fresh(|| activate(&root, 1, 1, true, NOW))["switched"], true);
    let legacy_after = files(&legacy_dir(&root, 1, 1));
    let kept = event_bytes(&[legacy_dir(&root, 1, 1), recap_dir(&root, 1, 1)]);
    let report = format!("{} shipped files left, {kept} bytes kept, {} files counted full",
        legacy_after.len(), files_full(&root));
    assert_eq!(files(&recap_dir(&root, 1, 1)).len(), 30, "the newer recap plays stay; {report}");
    assert!(legacy_after.len() < 40, "the oldest shipped files make room; {report}");
    assert_eq!(legacy_before[legacy_before.len() - legacy_after.len()..], legacy_after[..], "oldest first");
    assert!(kept <= events::WAITING_BYTES, "{report}");
    assert!(files_full(&root) > 0, "{report}");
}

#[test]
fn uploaded_rows_never_make_an_unsent_play_go() {
    let root = TestRoot::scratch();
    // 30 shipped files already uploaded, and 60 recap files unsent: under the waiting cap.
    let mut next = 1_000;
    let mut uploaded = Vec::new();
    for file in 0..30 {
        let (after, ids) = legacy_file(&legacy_dir(&root, 1, 1), 1, next, NOW - 3 * DAY + file);
        next = after;
        uploaded.extend(ids);
    }
    fresh(|| {
        legacy_call(&root, json!({"activate": {"scope": scope(1, 1), "now": NOW}}));
        legacy_call(&root, json!({"change": {"active": scope(1, 1), "now": NOW, "effect": {"taken": {
            "account": {"backend_id": BACKEND, "account": 1}, "life": 1, "ids": hex(&uploaded), "at_ms": NOW - 2 * DAY}}}}));
    });
    for file in 0..60 { next = recap_file(&recap_dir(&root, 1, 1), 1, next, NOW - DAY + file).0; }
    assert_eq!(fresh(|| activate(&root, 1, 1, true, NOW))["switched"], true);
    assert_eq!(files(&recap_dir(&root, 1, 1)).len(), 60, "no unsent play goes");
    let left = files(&legacy_dir(&root, 1, 1)).len();
    assert!(left <= 17, "uploaded rows past their allowance go ({left} files left)");
    assert_eq!(files_full(&root), 0);
}

#[test]
fn an_uploaded_shipped_file_past_its_time_goes_with_the_recap_plan() {
    let root = TestRoot::new();
    fresh(|| {
        legacy_call(&root, json!({"activate": {"scope": scope(1, 1), "now": NOW}}));
        legacy_call(&root, json!({"append": {"active": scope(1, 1), "records": [search(7, NOW)], "lost": 0, "now": NOW}}));
        legacy_call(&root, json!({"change": {"active": scope(1, 1), "now": NOW, "effect": {"taken": {
            "account": {"backend_id": BACKEND, "account": 1}, "life": 1, "ids": [format!("{:032x}", 7)], "at_ms": NOW}}}}));
    });
    assert_eq!(files(&legacy_dir(&root, 1, 1)).len(), 1);
    // Nine days on, the recap journal's own work plans the shipped file too.
    fresh(|| activate(&root, 1, 1, true, NOW + 9 * DAY));
    assert!(files(&legacy_dir(&root, 1, 1)).is_empty());
}

#[test]
fn other_accounts_lanes_and_retired_lives_are_pruned() {
    let root = TestRoot::new();
    let (_, ids) = recap_file(&recap_dir(&root, 2, 2), 2, 5_000, NOW);
    fresh(|| {
        activate(&root, 2, 1, true, NOW);
        activate(&root, 2, 2, true, NOW);
        recap_call(&root, json!({"recap_change": {"active": scope(2, 2), "now": NOW, "effect": {"taken": {
            "account": {"backend_id": BACKEND, "account": 2}, "life": 2, "ids": hex(&ids), "at_ms": NOW}}}})).unwrap();
    });
    assert_eq!(files(&recap_dir(&root, 2, 2)).len(), 1);
    // A first life left behind, as by an older app that never told the recap writer.
    recap_file(&recap_dir(&root, 2, 1), 1, 10, NOW);
    fresh(|| activate(&root, 1, 1, true, NOW + 9 * DAY));
    assert!(!recap_dir(&root, 2, 1).exists(), "a retired life goes");
    assert!(files(&recap_dir(&root, 2, 2)).is_empty(), "a lane nothing appends to is planned too");
}

#[test]
fn recap_numbers_are_reserved_where_an_older_app_continues_from() {
    let root = TestRoot::new();
    fresh(|| {
        activate(&root, 1, 1, true, NOW);
        for n in 0..70 { offline(&root, 1, 1, 100 + n, n % 2 == 0); }
    });
    let highest = recap_rows(&recap_dir(&root, 1, 1)).iter().map(|row| row.sequence()).max().unwrap();
    assert_eq!(recap_rows(&recap_dir(&root, 1, 1)).len(), 70);
    assert!(state(&root)["reserved"].as_u64().unwrap() >= highest, "the shipped state reserves the recap numbers");
    // The shipped writer opens it as an older app does, knowing nothing of the recap journal:
    // its next number is above every recap row.
    fresh(|| {
        legacy_call(&root, json!({"activate": {"scope": scope(1, 1), "now": NOW}}));
        legacy_call(&root, json!({"append": {"active": scope(1, 1), "records": [search(9, NOW + 1)], "lost": 0, "now": NOW}}));
    });
    let shipped: Vec<u64> = files(&legacy_dir(&root, 1, 1)).iter().flat_map(|first| {
        events::read_file(&fs::read(legacy_dir(&root, 1, 1).join(format!("{first}.events"))).unwrap()).unwrap().events
    }).map(|event| event.sequence()).collect();
    assert_eq!(shipped.len(), 1);
    assert!(shipped[0] > highest, "{} is not above {highest}", shipped[0]);
    // And the recap journal, back again, carries on above both.
    fresh(|| {
        activate(&root, 1, 1, false, NOW);
        offline(&root, 1, 1, 999, true);
    });
    assert!(recap_rows(&recap_dir(&root, 1, 1)).last().unwrap().sequence() > shipped[0]);
}

/// A2 (R-A2P, the lead's ruling): an unreadable switch file is no switch (core's `recap_form`
/// reads it as absent, records less) and is not repaired as On; a confirmation installs it again.
#[test]
fn an_unreadable_switch_is_no_switch_until_a_confirmation_installs_it_again() {
    let root = TestRoot::new();
    fresh(|| activate(&root, 1, 1, true, NOW));
    fs::write(recap_dir(&root, 1, 1).join("switch.json"), b"{\"li").unwrap();
    assert_eq!(fresh(|| activate(&root, 1, 1, false, NOW))["switched"], false);
    assert_eq!(fs::read(recap_dir(&root, 1, 1).join("switch.json")).unwrap(), b"{\"li");
    assert_eq!(fresh(|| activate(&root, 1, 1, true, NOW))["switched"], true);
    let switch: Value = serde_json::from_slice(&fs::read(recap_dir(&root, 1, 1).join("switch.json")).unwrap()).unwrap();
    assert_eq!(switch["life"], 1);
    // An absent switch is not invented: another account without one stays on the old form.
    assert_eq!(fresh(|| activate(&root, 3, 1, false, NOW))["switched"], false);
}

#[test]
fn unreadable_life_settled_and_sequence_files_do_not_stop_recording() {
    let root = TestRoot::new();
    fresh(|| {
        activate(&root, 1, 1, true, NOW);
        activate(&root, 1, 2, true, NOW);
        offline(&root, 1, 2, 1, true);
    });
    let account = root.0.join("listening-recap").join(BACKEND).join("1");
    fs::create_dir_all(recap_dir(&root, 1, 1)).unwrap();
    fs::write(account.join("life.json"), b"x").unwrap();
    fs::write(recap_dir(&root, 1, 2).join("settled.json"), b"{\"settled\":").unwrap();
    fs::write(root.0.join("listening-recap").join("sequence.json"), b"?").unwrap();
    fresh(|| {
        assert_eq!(activate(&root, 1, 2, false, NOW)["switched"], true);
        // The older life stays retired.
        assert_eq!(recap_call(&root, json!({"recap_switched": {"scope": scope(1, 1)}})).unwrap(), false);
        offline(&root, 1, 2, 2, false);
    });
    let rows = recap_rows(&recap_dir(&root, 1, 2));
    assert_eq!(rows.len(), 2);
    assert!(rows[1].sequence() > rows[0].sequence());
    assert_eq!(fs::read(account.join("life.json")).unwrap(), b"2");
    assert!(!recap_dir(&root, 1, 1).exists());
}

fn legacy_sequences(root: &TestRoot) -> Vec<u64> {
    let base = root.0.join("nexus-listening").join(BACKEND);
    let mut found = Vec::new();
    let Ok(accounts) = fs::read_dir(&base) else { return found };
    for account in accounts {
        for life in fs::read_dir(account.unwrap().path()).unwrap() {
            let life = life.unwrap().path();
            if !life.is_dir() { continue; }
            for first in files(&life) {
                let file = events::read_file(&fs::read(life.join(format!("{first}.events"))).unwrap()).unwrap();
                found.extend(file.events.iter().map(|event| event.sequence()));
            }
        }
    }
    found
}

/// Ruling 1: another account's files never stop this account's recording. Its shipped
/// file names another life in its header, which the shipped writer refuses to read.
#[test]
fn another_accounts_damaged_files_never_stop_this_accounts_recording() {
    let root = TestRoot::new();
    fresh(|| {
        activate(&root, 2, 1, true, NOW);
        offline(&root, 2, 1, 1, true);
    });
    legacy_file(&legacy_dir(&root, 2, 1), 5, 10, NOW);
    let first = fresh(|| activate(&root, 1, 1, true, NOW + DAY));
    assert_eq!(first["switched"], true);
    assert_eq!(first["sweep_faults"], 1, "the other account's failure is counted");
    fresh(|| {
        let again = activate(&root, 1, 1, false, NOW + DAY);
        assert_eq!(again["switched"], true);
        assert_eq!(again["sweep_faults"], 1, "counted once a process: this is a new one");
        assert_eq!(activate(&root, 1, 1, false, NOW + DAY)["sweep_faults"], 0, "and not again in it");
        recap_call(&root, json!({"recap_append": {"scope": scope(1, 1), "records": [{
            "scope": scope(1, 1), "id": format!("{:032x}", 77), "at": NOW + DAY,
            "local": {"offset_min": 600, "zone": "Australia/Brisbane"},
            "facts": {"from_downloads": false, "offline_mode": false, "shuffle": false, "repeat": "off",
                "track_length_ms": 61_000, "artists": [{"id": "artist-one", "name": "Pale Ferry"}]},
            "data": {"start": {"song_id": "track-one", "title": "First", "artist": "Pale Ferry",
                "album": "Paper Tracks", "from": {"kind": "queue"}, "began": "pressed_here",
                "sound": "unknown", "position_ms": 0}}}]}})).unwrap();
    });
    let rows = recap_rows(&recap_dir(&root, 1, 1));
    assert_eq!(rows.len(), 1, "the play is recorded");
    assert_eq!(rows[0].id(), EventId::from_hex(&format!("{:032x}", 77)).unwrap());
}

/// Ruling 2: an unreadable shipped `state.json` is rebuilt from the highest number in both
/// journals, so recording carries on in both forms, above every number either has used.
#[test]
fn an_unreadable_shipped_state_is_rebuilt_above_both_journals() {
    let root = TestRoot::new();
    fresh(|| {
        activate(&root, 1, 1, true, NOW);
        for n in 0..3 { offline(&root, 1, 1, 10 + n, true); }
    });
    // Another account's older shipped rows numbered above all of them.
    let (next, _) = legacy_file(&legacy_dir(&root, 2, 1), 1, 5_000, NOW);
    fs::write(root.0.join("nexus-listening").join("state.json"), b"{\"reserved\":").unwrap();
    fresh(|| {
        assert_eq!(activate(&root, 1, 1, false, NOW)["switched"], true);
        offline(&root, 1, 1, 20, false);
        // An account on the old form records too.
        assert_eq!(activate(&root, 3, 1, false, NOW)["switched"], false);
        legacy_call(&root, json!({"append": {"active": scope(3, 1), "records": [{
            "scope": scope(3, 1), "id": format!("{:032x}", 9), "at": NOW + 1,
            "data": {"search": {"words": "a fictional search", "found": 3, "requests": false}}}], "lost": 0, "now": NOW}}));
    });
    let rows = recap_rows(&recap_dir(&root, 1, 1));
    assert_eq!(rows.len(), 4);
    assert!(rows[3].sequence() >= next, "{} is not above the shipped {}", rows[3].sequence(), next - 1);
    let shipped = files(&legacy_dir(&root, 3, 1));
    assert_eq!(shipped.len(), 1);
    assert!(shipped[0] > rows[3].sequence());
    assert!(state(&root)["reserved"].as_u64().unwrap() >= shipped[0]);
    assert_eq!(state(&root)["accounts"][format!("{BACKEND}/2")]["life"], 1, "lives are rebuilt from the folders");
}

/// Ruling 2: when it cannot be rebuilt, recording does not stop silently. The call fails,
/// and the phone counts what it could not write in the loss the Settings line shows.
#[test]
fn a_shipped_state_that_cannot_be_rebuilt_fails_aloud() {
    let root = TestRoot::new();
    fresh(|| activate(&root, 1, 1, true, NOW));
    let folder = root.0.join("nexus-listening");
    fs::write(folder.join("state.json"), b"?").unwrap();
    fs::create_dir(folder.join("state.next")).unwrap();
    fresh(|| assert!(recap_call(&root, json!({"recap_activate": {"scope": scope(1, 1), "confirmed": false,
        "now": NOW, "local": {}}})).is_err()));
    fs::remove_dir(folder.join("state.next")).unwrap();
    assert_eq!(fresh(|| activate(&root, 1, 1, false, NOW))["switched"], true);
}

/// Ruling 3: at open the shipped reservation is at least the recap one, so an older app
/// put back over this data can never reuse a recap number, even when nothing new was
/// recorded in between (a build that took recap numbers without reserving them).
#[test]
fn the_shipped_reservation_covers_the_recap_one_at_open() {
    let root = TestRoot::new();
    fresh(|| {
        activate(&root, 1, 1, true, NOW);
        for n in 0..5 { offline(&root, 1, 1, 30 + n, true); }
    });
    let highest = recap_rows(&recap_dir(&root, 1, 1)).iter().map(|row| row.sequence()).max().unwrap();
    let mut shipped = state(&root);
    shipped["reserved"] = json!(0);
    fs::write(root.0.join("nexus-listening").join("state.json"), serde_json::to_vec(&shipped).unwrap()).unwrap();
    fresh(|| activate(&root, 1, 1, false, NOW));
    assert!(state(&root)["reserved"].as_u64().unwrap() >= highest, "opened without raising its reservation");
    assert!(legacy_sequences(&root).is_empty());
}

fn settle_shipped(root: &TestRoot, ids: &[String]) {
    legacy_call(root, json!({"change": {"active": scope(1, 1), "now": NOW, "effect": {"taken": {
        "account": {"backend_id": BACKEND, "account": 1}, "life": 1, "ids": ids, "at_ms": NOW}}}}));
}

fn shipped_call(root: &TestRoot, body: Value) -> std::io::Result<Value> {
    let mut object = body.as_object().unwrap().clone();
    object.insert("root".to_owned(), json!(root.0.join("nexus-listening")));
    journal::call(serde_json::from_value(Value::Object(object)).map_err(invalid)?)
}

/// MUST 1: on the old form, with every file sent and pruned, an unreadable `state.json` is
/// rebuilt from the copy of its reservation: the next number is above every one used.
#[test]
fn a_rebuilt_shipped_state_is_never_below_a_number_already_used() {
    let root = TestRoot::new();
    let ids: Vec<String> = (1..=70u64).map(|n| format!("{n:032x}")).collect();
    fresh(|| {
        legacy_call(&root, json!({"activate": {"scope": scope(1, 1), "now": NOW}}));
        let records: Vec<Value> = (1..=70u64).map(|n| search(n, NOW)).collect();
        legacy_call(&root, json!({"append": {"active": scope(1, 1), "records": records, "lost": 0, "now": NOW}}));
        settle_shipped(&root, &ids);
    });
    let highest = *legacy_sequences(&root).iter().max().unwrap();
    assert_eq!(legacy_sequences(&root).len(), 70);
    fresh(|| legacy_call(&root, json!({"activate": {"scope": scope(1, 1), "now": NOW + 9 * DAY}})));
    assert!(legacy_sequences(&root).is_empty(), "every settled file went at 9 days");
    fs::write(root.0.join("nexus-listening").join("state.json"), b"{\"reserved\":").unwrap();
    fresh(|| {
        legacy_call(&root, json!({"activate": {"scope": scope(1, 1), "now": NOW + 9 * DAY}}));
        legacy_call(&root, json!({"append": {"active": scope(1, 1), "records": [search(999, NOW + 9 * DAY)], "lost": 0, "now": NOW + 9 * DAY}}));
    });
    let after = legacy_sequences(&root);
    assert_eq!(after.len(), 1);
    assert!(after[0] > highest, "{} is not above {highest}, a number already used", after[0]);
}

/// MUST 1: a switched life whose uploaded files were pruned, with both `state.json` and the
/// recap `sequence.json` unreadable: the next recap number is above every one used.
#[test]
fn a_rebuilt_recap_reservation_is_never_below_a_number_already_used() {
    let root = TestRoot::new();
    fresh(|| {
        activate(&root, 1, 1, true, NOW);
        for n in 0..70 { offline(&root, 1, 1, 100 + n, n % 2 == 0); }
    });
    let rows = recap_rows(&recap_dir(&root, 1, 1));
    let highest = rows.iter().map(|row| row.sequence()).max().unwrap();
    let ids: Vec<EventId> = rows.iter().map(|row| row.id()).collect();
    fresh(|| {
        recap_call(&root, json!({"recap_change": {"active": scope(1, 1), "now": NOW, "effect": {"taken": {
            "account": {"backend_id": BACKEND, "account": 1}, "life": 1, "ids": hex(&ids), "at_ms": NOW}}}})).unwrap();
        // Another account in use nine days on: the first one's lane is planned with nothing
        // appended to it, and its uploaded files go.
        activate(&root, 2, 1, true, NOW + 9 * DAY);
    });
    assert!(files(&recap_dir(&root, 1, 1)).is_empty(), "the uploaded files went");
    fs::write(root.0.join("nexus-listening").join("state.json"), b"?").unwrap();
    fs::write(root.0.join("listening-recap").join("sequence.json"), b"?").unwrap();
    fresh(|| {
        assert_eq!(activate(&root, 2, 1, false, NOW + 9 * DAY)["switched"], true);
        offline(&root, 2, 1, 999, true);
    });
    let next = recap_rows(&recap_dir(&root, 2, 1)).last().unwrap().sequence();
    assert!(next > highest, "{next} is not above {highest}, a number already used");
}

/// MUST 1: with `state.json` and its copy both unreadable there is no bound, so recording
/// fails aloud (the phone counts every write it cannot make). A copy behind a readable state,
/// as after the released 0.9.9 raised only its own, is never trusted over it, and is brought up.
#[test]
fn with_no_readable_copy_the_shipped_journal_fails_aloud_and_a_copy_behind_is_not_trusted() {
    let root = TestRoot::new();
    let folder = root.0.join("nexus-listening");
    fresh(|| {
        legacy_call(&root, json!({"activate": {"scope": scope(1, 1), "now": NOW}}));
        legacy_call(&root, json!({"append": {"active": scope(1, 1), "records": [search(1, NOW)], "lost": 0, "now": NOW}}));
    });
    let reserved = state(&root)["reserved"].as_u64().unwrap();
    fs::write(folder.join("reserved.json"), b"0").unwrap();
    fresh(|| legacy_call(&root, json!({"append": {"active": scope(1, 1), "records": [search(2, NOW)], "lost": 0, "now": NOW}})));
    assert_eq!(legacy_sequences(&root).len(), 2);
    let copy: u64 = serde_json::from_slice(&fs::read(folder.join("reserved.json")).unwrap()).unwrap();
    assert!(copy >= reserved, "the copy behind was brought up to the state");
    fs::write(folder.join("state.json"), b"?").unwrap();
    fs::write(folder.join("reserved.json"), b"?").unwrap();
    fresh(|| {
        assert!(shipped_call(&root, json!({"activate": {"scope": scope(1, 1), "now": NOW}})).is_err());
        assert!(shipped_call(&root, json!({"append": {"active": scope(1, 1), "records": [search(3, NOW)], "lost": 0, "now": NOW}})).is_err());
    });
    assert_eq!(legacy_sequences(&root).len(), 2, "nothing written under a guessed number");
    // And a phone with nothing at all on disk starts normally.
    let fresh_root = TestRoot::new();
    fresh(|| {
        legacy_call(&fresh_root, json!({"activate": {"scope": scope(1, 1), "now": NOW}}));
        legacy_call(&fresh_root, json!({"append": {"active": scope(1, 1), "records": [search(4, NOW)], "lost": 0, "now": NOW}}));
    });
    assert_eq!(legacy_sequences(&fresh_root), vec![1]);
}
