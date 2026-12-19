//! A2: what a play of a life is recorded in is core's one decision (`recap_form`), made from what
//! the recap journal directory holds: the switch file, the off marker beside it (core's Switch
//! off and on), and a recap file of the life. Rows journalled before an off are still offered,
//! read and settled once, whatever the form.
use super::{TestRoot, invalid, recap};
use serde_json::{Value, json};
use std::{fs, path::PathBuf};

const START: &str = "01010101010101010101010101010101";
const STOP: &str = "03030303030303030303030303030303";
const BACKEND: &str = "02020202020202020202020202020202";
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
