//! A2: what a play of a life is recorded in is core's one decision (`recap_form`), made from what
//! the recap journal directory holds: the switch file, the off marker beside it (core's Switch
//! off and on), and a recap file of the life. Rows journalled before an off are still offered,
//! read and settled once, whatever the form.
use super::{TestRoot, invalid, journal, recap};
use serde_json::{Value, json};
use std::{collections::BTreeMap, fs, path::PathBuf};

const START: &str = "01010101010101010101010101010101";
const STOP: &str = "03030303030303030303030303030303";
const BACKEND: &str = "02020202020202020202020202020202";
const SECOND: &str = "06060606060606060606060606060606";
const THIRD: &str = "07070707070707070707070707070707";
const FOURTH: &str = "08080808080808080808080808080808";
const NOW: u64 = 1_800_000_000_000;

fn account() -> Value {
    json!({"backend_id": BACKEND, "account": 1})
}

fn scope(life: u64) -> Value {
    json!({"account": account(), "life": life})
}

fn request(root: &TestRoot, body: Value) -> std::io::Result<Value> {
    let mut object = body.as_object().unwrap().clone();
    object.insert("root".to_owned(), json!(root.0.join("nexus-listening")));
    recap::call(serde_json::from_value(Value::Object(object)).map_err(invalid)?)
}

fn activate(root: &TestRoot, life: u64, confirmed: bool) -> Value {
    request(root, json!({"recap_activate": {"scope": scope(life), "confirmed": confirmed,
        "now": NOW + 9000, "local": {"offset_min": 600, "zone": "Australia/Brisbane"}}})).unwrap()
}

fn switched(root: &TestRoot, life: u64) -> bool {
    request(root, json!({"recap_switched": {"scope": scope(life)}})).unwrap() == json!(true)
}

fn change(root: &TestRoot, effect: Value, active: u64) -> Value {
    request(root, json!({"recap_change": {"effect": effect, "active": scope(active), "now": NOW + 20_000}})).unwrap()
}

/// Core's Switch on (`on`) or off for `life`, as the bridge hands it over.
fn switch(root: &TestRoot, on: bool, life: u64, active: u64) -> Value {
    let kind = if on { "switch_on" } else { "switch_off" };
    let mut effect = serde_json::Map::new();
    effect.insert(kind.to_owned(), json!({"account": account(), "life": life}));
    change(root, Value::Object(effect), active)
}

fn append(root: &TestRoot, records: Vec<Value>) -> std::io::Result<Value> {
    request(root, json!({"recap_append": {"scope": scope(1), "records": records}}))
}

fn action(root: &TestRoot) -> Value {
    request(root, json!({"recap_action": {"scope": scope(1), "claim": false, "now": NOW + 5, "actions": [],
        "press": {"id": "05050505050505050505050505050505", "at": NOW + 4, "local": {}}}})).unwrap()
}

fn read(root: &TestRoot) -> Vec<Value> {
    let rows = request(root, json!({"recap_read": {"account": account(), "life": 1, "from_sequence": 0,
        "max_events": 100, "max_bytes": 1_000_000}})).unwrap();
    rows.as_array().unwrap().iter().map(|row| row["id"].clone()).collect()
}

fn directory(root: &TestRoot, life: u64) -> PathBuf {
    root.0.join("listening-recap").join(BACKEND).join("1").join(life.to_string())
}

fn file(root: &TestRoot, name: &str) -> Option<Value> {
    fs::read(directory(root, 1).join(name)).ok().map(|bytes| serde_json::from_slice(&bytes).unwrap_or(json!("unreadable")))
}

fn rows_on_disk(root: &TestRoot) -> usize {
    fs::read_dir(directory(root, 1)).unwrap().filter_map(Result::ok)
        .filter(|entry| entry.path().extension().is_some_and(|ext| ext == "events"))
        .map(|entry| fs::read_to_string(entry.path()).unwrap().lines().count() - 1).sum()
}

/// A later start of the app: another thread has a writer of its own and nothing held in memory.
fn later<T: Send>(work: impl FnOnce() -> T + Send) -> T {
    std::thread::scope(|worker| worker.spawn(work).join().unwrap())
}

fn start() -> Value {
    json!({
        "scope": scope(1), "id": START, "at": NOW, "local": {"offset_min": 600, "zone": "Australia/Brisbane"},
        "facts": {"offline_mode": false, "shuffle": false, "repeat": "off", "track_length_ms": 61_000},
        "data": {"start": {"song_id": "track-one", "title": "First", "artist": "Pale Ferry", "album": "Paper Tracks",
            "from": {"kind": "queue"}, "began": "pressed_here", "sound": "streamed", "position_ms": 0}}
    })
}

fn stop() -> Value {
    json!({"scope": scope(1), "id": STOP, "at": NOW + 12_000,
        "data": {"stop": {"start": START, "position_ms": 12000, "duration_ms": 61000, "heard_ms": 12000,
            "why": {"kind": "finished"}}}})
}

#[test]
fn an_off_marker_is_the_old_form_whatever_else_is_on_disk_and_holds_at_a_later_start() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, true)["switched"], true);
    append(&root, vec![start()]).unwrap();
    // The switch file and a recap file of the life are both on disk: the marker wins over both.
    switch(&root, false, 1, 1);
    assert_eq!(file(&root, "off.json"), Some(json!({"life": 1})), "the off marker, at once");
    assert_eq!(file(&root, "switch.json"), None, "the switch file goes after the marker is written");
    assert!(!switched(&root, 1));
    assert_eq!(activate(&root, 1, true)["switched"], false, "a confirmation does not lift it");
    assert!(append(&root, vec![stop()]).is_err(), "no play is written in the recap form");
    assert_eq!(action(&root), Value::Null, "an action pressed before the off is dropped");
    assert_eq!(rows_on_disk(&root), 1);
    // A later start, connection or not: what is on disk decides, and it is off.
    later(|| {
        assert_eq!(activate(&root, 1, false)["switched"], false);
        assert_eq!(activate(&root, 1, true)["switched"], false);
        assert!(!switched(&root, 1));
    });
}

#[test]
fn switch_on_writes_the_switch_then_takes_the_marker_away_and_both_on_disk_read_as_off() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, false)["switched"], false);
    switch(&root, false, 1, 1);
    assert_eq!(file(&root, "off.json"), Some(json!({"life": 1})), "not_told: off before OK");
    assert!(!switched(&root, 1));
    switch(&root, true, 1, 1);
    assert_eq!(file(&root, "switch.json"), Some(json!({"life": 1})));
    assert_eq!(file(&root, "off.json"), None);
    assert!(switched(&root, 1));
    assert_eq!(activate(&root, 1, false)["switched"], true);
    append(&root, vec![start()]).unwrap();
    assert_eq!(rows_on_disk(&root), 1);
    // A crash between the two steps of an On leaves both files: off (records less).
    fs::write(directory(&root, 1).join("off.json"), br#"{"life":1}"#).unwrap();
    later(|| assert!(!switched(&root, 1)));
}

#[test]
fn an_unreadable_off_marker_is_off_and_an_unreadable_switch_is_no_switch() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, true)["switched"], true);
    fs::write(directory(&root, 1).join("off.json"), b"{\"li").unwrap();
    later(|| {
        assert!(!switched(&root, 1));
        assert_eq!(activate(&root, 1, true)["switched"], false);
    });
    fs::remove_file(directory(&root, 1).join("off.json")).unwrap();
    // No recap file of the life yet: an unreadable switch is not taken as On, nor repaired as On.
    fs::write(directory(&root, 1).join("switch.json"), b"{\"li").unwrap();
    later(|| {
        assert!(!switched(&root, 1));
        assert_eq!(activate(&root, 1, false)["switched"], false);
    });
    assert_eq!(file(&root, "switch.json"), Some(json!("unreadable")));
    // A confirmation installs it again.
    later(|| assert_eq!(activate(&root, 1, true)["switched"], true));
    assert_eq!(file(&root, "switch.json"), Some(json!({"life": 1})));
}

#[test]
fn rows_journalled_before_an_off_are_offered_read_and_settled_once() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, true)["switched"], true);
    append(&root, vec![start(), stop()]).unwrap();
    let waiting = switch(&root, false, 1, 1);
    assert_eq!(waiting["pending"], 2, "still waiting after the off: {waiting}");
    assert_eq!(read(&root), vec![json!(START), json!(STOP)]);
    // A later start while off offers them too, and writes nothing to find them.
    later(|| {
        let activated = activate(&root, 1, false);
        assert_eq!(activated["switched"], false);
        assert_eq!(activated["waiting"]["pending"], 2, "{activated}");
        assert_eq!(read(&root).len(), 2);
    });
    assert_eq!(rows_on_disk(&root), 2);
    let taken = change(&root, json!({"taken": {"account": account(), "life": 1, "ids": [START], "at_ms": NOW + 30_000}}), 1);
    assert_eq!(taken["pending"], 1, "{taken}");
    let refused = change(&root, json!({"refused": {"account": account(), "life": 1, "ids": [STOP]}}), 1);
    assert_eq!(refused, Value::Null, "nothing waits once both are settled");
    assert!(read(&root).is_empty());
    // Settled once, for good: not read or offered again, nor at a later start.
    later(|| {
        assert!(read(&root).is_empty());
        assert_eq!(activate(&root, 1, false)["waiting"], Value::Null);
    });
    assert_eq!(rows_on_disk(&root), 2);
}

#[test]
fn an_off_marker_that_cannot_be_written_holds_for_the_run_and_is_written_at_the_next_call() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, true)["switched"], true);
    recap::FAIL_OFF_WRITES.set(true);
    switch(&root, false, 1, 1);
    assert_eq!(file(&root, "off.json"), None);
    assert_eq!(file(&root, "switch.json"), Some(json!({"life": 1})), "kept until the marker is written");
    assert!(!switched(&root, 1), "the old form for the rest of this run");
    assert!(append(&root, vec![start()]).is_err());
    recap::FAIL_OFF_WRITES.set(false);
    assert!(!switched(&root, 1));
    assert_eq!(file(&root, "off.json"), Some(json!({"life": 1})), "written again at the next call");
    assert_eq!(file(&root, "switch.json"), None);
    later(|| assert!(!switched(&root, 1)));
}

#[test]
fn a_switch_for_an_older_life_than_the_journals_is_not_kept() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, true)["switched"], true);
    assert_eq!(activate(&root, 2, true)["switched"], true);
    switch(&root, false, 1, 2);
    switch(&root, true, 1, 2);
    assert!(!directory(&root, 1).join("off.json").exists());
    assert!(!directory(&root, 1).join("switch.json").exists());
    assert!(!directory(&root, 2).join("off.json").exists());
    assert!(switched(&root, 2));
}

/// The shipped writer, as the phone's own journal calls it.
fn legacy(root: &TestRoot, body: Value) -> Value {
    let mut object = body.as_object().unwrap().clone();
    object.insert("root".to_owned(), json!(root.0.join("nexus-listening")));
    journal::call(serde_json::from_value(Value::Object(object)).unwrap()).unwrap()
}

/// A play started in the ordinary form: the shipped writer's `through` after it (its sequence).
fn ordinary_start(root: &TestRoot, life: u64, id: &str, song: &str, at: u64) -> u64 {
    legacy(root, json!({"activate": {"scope": scope(life), "now": at}}));
    let mut capture = start();
    capture["scope"] = scope(life);
    capture["id"] = json!(id);
    capture["at"] = json!(at);
    capture["data"]["start"]["song_id"] = json!(song);
    let answer = legacy(root, json!({"append": {"active": scope(life), "records": [capture], "lost": 0, "now": at}}));
    answer["through"].as_u64().unwrap_or_else(|| panic!("{answer}"))
}

/// The songs of Recently played while not recording in the recap form, newest first, as the
/// phone's reader asks for them.
fn recent_read(root: &TestRoot, life: u64, through: u64) -> Vec<Value> {
    let starts = request(root, json!({"recap_recent_read": {"scope": scope(life), "through": through}})).unwrap();
    starts.as_array().unwrap_or_else(|| panic!("{starts}")).iter().map(|start| start["song"].clone()).collect()
}

/// Every file under the phone's folders, byte for byte.
fn files(root: &TestRoot) -> BTreeMap<PathBuf, Vec<u8>> {
    fn walk(folder: &std::path::Path, found: &mut BTreeMap<PathBuf, Vec<u8>>) {
        let Ok(entries) = fs::read_dir(folder) else { return; };
        for entry in entries.map(Result::unwrap) {
            let path = entry.path();
            if path.is_dir() { walk(&path, found) } else { found.insert(path.clone(), fs::read(&path).unwrap()); }
        }
    }
    let mut found = BTreeMap::new();
    walk(&root.0, &mut found);
    found
}

/// RECENT-OFFLINE-OFF: a play recorded in the recap form before an Off stays in Recently played
/// after it, beside the plays after it, at a later start.
#[test]
fn recently_played_while_off_keeps_the_plays_from_before_the_off_at_a_later_start() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, true)["switched"], true);
    append(&root, vec![start(), stop()]).unwrap();
    switch(&root, false, 1, 1);
    let through = ordinary_start(&root, 1, SECOND, "track-two", NOW + 20_000);
    later(|| assert_eq!(recent_read(&root, 1, through), vec![json!("track-two"), json!("track-one")]));
}

/// The same in the run that switched off.
#[test]
fn recently_played_while_off_in_the_same_run_keeps_the_plays_from_before_the_off() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, true)["switched"], true);
    append(&root, vec![start()]).unwrap();
    switch(&root, false, 1, 1);
    let through = ordinary_start(&root, 1, SECOND, "track-two", NOW + 20_000);
    assert_eq!(recent_read(&root, 1, through), vec![json!("track-two"), json!("track-one")]);
    assert_eq!(rows_on_disk(&root), 1, "nothing more in the recap form");
}

/// The shipped rows are read only as far as their writer has made them visible: just before
/// the newest ordinary play it is not there, and exactly at it, it is. B is written into a
/// segment that is already visible at B-1 (an earlier ordinary play opened it), so it is the
/// check on each row that leaves B out, not the segment's first number. The recap rows of the
/// life are there either way, beside the ordinary play that is.
#[test]
fn recently_played_while_off_reads_the_ordinary_rows_through_the_visible_bound() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, true)["switched"], true);
    append(&root, vec![start()]).unwrap();
    switch(&root, false, 1, 1);
    let a = ordinary_start(&root, 1, SECOND, "track-two", NOW + 20_000);
    let b = ordinary_start(&root, 1, THIRD, "track-three", NOW + 40_000);
    assert!(a < b, "{a} {b}");
    let shipped = root.0.join("nexus-listening").join(BACKEND).join("1").join("1");
    let firsts: Vec<u64> = fs::read_dir(&shipped).unwrap().map(|entry| entry.unwrap().path())
        .filter(|path| path.extension().is_some_and(|ext| ext == "events"))
        .filter_map(|path| path.file_stem()?.to_str()?.parse().ok()).collect();
    assert!(firsts.iter().all(|first| *first < b), "B went into a segment opened before it: {firsts:?}, B {b}");
    assert_eq!(recent_read(&root, 1, b - 1), vec![json!("track-two"), json!("track-one")], "just before B");
    assert_eq!(recent_read(&root, 1, b), vec![json!("track-three"), json!("track-two"), json!("track-one")], "exactly at B");
}

/// RECENT-OFFLINE-OFF round 2 (MUST): with no ordinary Start in it, the Off read answers as the
/// line did, nothing, so the phone shows its own Recently played file exactly as before. The
/// recap rows from before the Off come in only beside at least one ordinary Start.
#[test]
fn recently_played_while_off_answers_nothing_when_no_ordinary_play_is_in_it() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, true)["switched"], true);
    append(&root, vec![start(), stop()]).unwrap();
    switch(&root, false, 1, 1);
    assert_eq!(recent_read(&root, 1, 0), Vec::<Value>::new(), "no ordinary journal at all");
    later(|| assert_eq!(recent_read(&root, 1, 0), Vec::<Value>::new(), "the same at a later start"));
    let b = ordinary_start(&root, 1, SECOND, "track-two", NOW + 20_000);
    assert_eq!(recent_read(&root, 1, b - 1), Vec::<Value>::new(), "the ordinary Start there but not yet visible");
    assert_eq!(recent_read(&root, 1, b), vec![json!("track-two"), json!("track-one")], "beside an ordinary Start");
    assert_eq!(rows_on_disk(&root), 2, "the recap rows are still there, untouched");
}

/// A life the recap journal has moved on from is not read, though its folder is still there
/// (the high-water is written first, and a removal cut short leaves the folder); and once the
/// shipped journal has moved on too, the old life answers nothing at all.
#[test]
fn recently_played_for_an_older_life_never_reads_its_recap_journal_left_behind() {
    let root = TestRoot::new();
    assert_eq!(activate(&root, 1, true)["switched"], true);
    append(&root, vec![start()]).unwrap();
    switch(&root, false, 1, 1);
    let first = ordinary_start(&root, 1, SECOND, "track-two", NOW + 20_000);
    assert_eq!(recent_read(&root, 1, first), vec![json!("track-two"), json!("track-one")], "life 1, current");
    // Retiring life 1, as `retire` does for life 2, cut short after the high-water.
    fs::write(root.0.join("listening-recap").join(BACKEND).join("1").join("life.json"), b"2").unwrap();
    assert_eq!(rows_on_disk(&root), 1, "life 1's recap journal is left behind");
    assert_eq!(recent_read(&root, 1, first), vec![json!("track-two")], "only the shipped rows of life 1");
    let second = ordinary_start(&root, 2, THIRD, "track-three", NOW + 40_000);
    assert_eq!(recent_read(&root, 1, second), Vec::<Value>::new(), "a stale life answers nothing");
    assert_eq!(recent_read(&root, 2, second), vec![json!("track-three")]);
}

/// RECENT-OFFLINE-OFF: reading Recently played while Off writes nothing, from the very first
/// query, on the thread that holds an Off whose marker could not be written and on a cold one,
/// though the files ask for what a writer would do: reservations that differ, a `life.json` and
/// a recap `sequence.json` that cannot be read, and a removal queued in the shipped journal. A
/// real writer afterwards still does each of them.
#[test]
fn reading_recently_played_while_off_writes_nothing_and_leaves_every_repair_to_the_writers() {
    let root = TestRoot::new();
    // One ordinary row first, then one recap row: the two reservations differ.
    ordinary_start(&root, 1, SECOND, "track-two", NOW - 20_000);
    // The same song again, adjacent: folded into one row, and it gives the bound room below it.
    let through = ordinary_start(&root, 1, FOURTH, "track-two", NOW - 19_000);
    assert_eq!(activate(&root, 1, true)["switched"], true);
    append(&root, vec![start()]).unwrap();
    // The Off holds in memory on this thread, but its marker could not be written.
    recap::FAIL_OFF_WRITES.set(true);
    switch(&root, false, 1, 1);
    recap::FAIL_OFF_WRITES.set(false);
    assert_eq!(file(&root, "off.json"), None, "the marker could not be written");
    let recap_root = root.0.join("listening-recap");
    let account = recap_root.join(BACKEND).join("1");
    fs::write(account.join("life.json"), b"not a life").unwrap();
    fs::write(recap_root.join("sequence.json"), b"{").unwrap();
    // A removal queued in the shipped journal, for a segment still on disk whose Starts are a
    // song of their own and within the visible bound: only the queued removal keeps them out.
    let legacy_folder = root.0.join("nexus-listening").join(BACKEND).join("1").join("1");
    let segments: Vec<PathBuf> = fs::read_dir(&legacy_folder).unwrap().map(|entry| entry.unwrap().path())
        .filter(|path| path.extension().is_some_and(|ext| ext == "events")).collect();
    let taken: Vec<u64> = segments.iter().filter_map(|path| path.file_stem()?.to_str()?.parse().ok()).collect();
    let first = (1..=through).find(|number| !taken.contains(number))
        .unwrap_or_else(|| panic!("no segment number free within the bound {through}: {taken:?}"));
    let queued = legacy_folder.join(format!("{first}.events"));
    let gone = fs::read_to_string(&segments[0]).unwrap().replace("\"track-two\"", "\"track-gone\"");
    assert!(gone.contains("\"track-gone\""), "the queued segment holds a Start of its own");
    fs::write(&queued, gone).unwrap();
    let state_path = root.0.join("nexus-listening").join("state.json");
    let mut state: Value = serde_json::from_slice(&fs::read(&state_path).unwrap()).unwrap();
    state["repairs"].as_array_mut().unwrap().push(json!({"scope": scope(1), "first": first, "remove": true}));
    fs::write(&state_path, serde_json::to_vec(&state).unwrap()).unwrap();

    let before = files(&root);
    let expected = vec![json!("track-one"), json!("track-two")];
    assert_eq!(recent_read(&root, 1, through), expected, "the first query, on the thread holding the Off");
    later(|| assert_eq!(recent_read(&root, 1, through), expected, "a cold query: nothing opened before it"));
    assert!(files(&root) == before, "reading Recently played while Off writes nothing");

    // The writers still do their work afterwards.
    assert!(!switched(&root, 1), "Off");
    assert_eq!(file(&root, "off.json"), Some(json!({"life": 1})), "the unwritten Off is retried by the writer");
    assert_eq!(serde_json::from_slice::<u64>(&fs::read(account.join("life.json")).unwrap()).ok(), Some(1), "life.json rebuilt by the writer");
    later(|| activate(&root, 1, false));
    assert!(!queued.exists(), "the queued removal done by the shipped writer");
    assert_ne!(fs::read(recap_root.join("sequence.json")).unwrap(), b"{", "the recap reservation repaired by its writer");
}
