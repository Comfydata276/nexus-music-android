//! Action rows through the bridge: built by the shared core, written once, and
//! whole or finished later.
use super::{TestRoot, invalid, recap};
use serde_json::{Value, json};
use std::{fs, path::PathBuf};

const BACKEND: &str = "02020202020202020202020202020202";
const NOW: u64 = 1_800_000_000_000;
/// The press of the core's fixed vectors (`core/src/nexus/events/recap/action.rs`).
const PRESS: &str = "00112233445566778899aabbccddeeff";

fn scope(life: u64) -> Value {
    json!({"account": {"backend_id": BACKEND, "account": 1}, "life": life})
}

fn request(root: &TestRoot, body: Value) -> std::io::Result<Value> {
    let mut object = body.as_object().unwrap().clone();
    object.insert("root".to_owned(), json!(root.0.join("nexus-listening")));
    recap::call(serde_json::from_value(Value::Object(object)).map_err(invalid)?)
}

fn activate(root: &TestRoot, life: u64, confirmed: bool) -> Value {
    request(root, json!({"recap_activate": {"scope": scope(life), "confirmed": confirmed,
        "now": NOW, "local": {}}})).unwrap()
}

fn act(root: &TestRoot, life: u64, press: &str, actions: Value, claim: bool) -> std::io::Result<Value> {
    request(root, json!({"recap_action": {"scope": scope(life), "claim": claim, "now": NOW + 5,
        "press": {"id": press, "at": 1_700_000_000_000u64, "local": {"offset_min": 600, "zone": "Australia/Brisbane"}},
        "actions": actions}}))
}

fn directory(root: &TestRoot, life: u64) -> PathBuf {
    root.0.join("listening-recap").join(BACKEND).join("1").join(life.to_string())
}

fn rows(root: &TestRoot, life: u64) -> Vec<Value> {
    let mut rows = Vec::new();
    let Ok(files) = fs::read_dir(directory(root, life)) else { return rows };
    for file in files {
        let file = file.unwrap().path();
        if file.extension().is_some_and(|ext| ext == "events") {
            let bytes = fs::read(file).unwrap();
            rows.extend(std::str::from_utf8(&bytes).unwrap().lines().skip(1).map(|line| {
                serde_json::from_str::<String>(line).unwrap()
            }).map(|text| serde_json::from_str::<Value>(&text).unwrap()));
        }
    }
    rows.sort_by_key(|row| row["sequence"].as_u64());
    rows
}

fn songs(count: usize) -> Vec<String> {
    (0..count).map(|n| format!("song-{n}")).collect()
}

/// Every action the phone records, from the press of the core's fixed vectors.
fn vector_actions() -> Value {
    let long = "x".repeat(201);
    json!([
        {"playlist": {"change": "created", "playlist_id": "pl-1", "name": "Road  Trip\u{7}"}},
        {"playlist": {"change": "renamed", "playlist_id": "pl-1", "name": "New", "previous": "Old"}},
        {"playlist": {"change": "deleted", "playlist_id": "pl-1"}},
        {"download": {"added": true, "song_id": "song-1"}},
        {"download": {"added": false, "song_id": "song-1"}},
        {"offline_switched": {"on": true}},
        {"offline_switched": {"on": false}},
        {"playlist_songs": {"change": "added", "playlist_id": "pl-1", "name": "Mix", "songs": songs(30)}},
        {"playlist_songs": {"change": "removed", "playlist_id": "pl-1", "songs": ["a", "", "b\nc", long, "a"]}},
        {"like": {"target": "artistId", "target_id": "ar-1", "liked": true}},
    ])
}

#[test]
fn action_rows_carry_the_shared_fixed_vectors() {
    let root = TestRoot::new();
    activate(&root, 1, true);
    act(&root, 1, PRESS, vector_actions(), false).unwrap();
    let written = rows(&root, 1);
    let ids: Vec<_> = written.iter().map(|row| row["id"].as_str().unwrap().to_owned()).collect();
    assert_eq!(ids, [
        "f00b1647157616849ec529d3c752cb49", "ecc1aa8b564b74f50a0eff0748a4764e", "e9f0d91c352bbb47c076d8ae7571f965",
        "1d1e7701e50bae1e441353cc26c77713", "27fa8dde9d0e33fadce007b06463bce5", "243f835459d64fe65a33515b0a5c6177",
        "4eb276b53ec3a776ec0d870eec0e5663", "624973c9098646528ee2bc9dba76616b", "2d2cd393d93b19d626904ecba2aadc40",
        "75d678dc5214e73a6a06c216b2369b03",
    ]);
    assert_eq!(written[0]["event"], json!({"kind": "playlist_created", "playlist_id": "pl-1", "playlist_name": "Road Trip"}));
    assert_eq!(written[8]["event"], json!({"kind": "playlist_songs_added", "playlist_id": "pl-1", "playlist_name": "Mix",
        "song_ids": songs(30)[24..], "action_id": "5d2868045d32cd3cf73d4f35642ccdb9", "part": 2, "part_count": 2}));
    assert_eq!(written[9]["event"]["song_ids"], json!(["a", "a"]));
    for row in &written {
        assert_eq!((row["at_ms"].as_u64(), &row["local"]), (Some(1_700_000_000_000), &json!({"offset_min": 600, "zone": "Australia/Brisbane"})));
    }

    // The like row, byte for byte as the core's vector, under the press id itself.
    act(&root, 1, PRESS, json!([{"like": {"target": "albumId", "target_id": "al-1", "liked": false}}]), true).unwrap();
    let file = fs::read_dir(directory(&root, 1)).unwrap().map(|f| f.unwrap().path())
        .find(|p| p.extension().is_some_and(|e| e == "events")).unwrap();
    let last: String = serde_json::from_str(fs::read_to_string(file).unwrap().lines().last().unwrap()).unwrap();
    let sequence = rows(&root, 1).last().unwrap()["sequence"].as_u64().unwrap();
    assert_eq!(last, format!(concat!(r#"{{"at_ms":1700000000000,"event":{{"kind":"unlike","target_id":"al-1","#,
        r#""target_kind":"album"}},"id":"00112233445566778899aabbccddeeff","#,
        r#""local":{{"offset_min":600,"zone":"Australia/Brisbane"}},"sequence":{}}}"#), sequence));
}

#[test]
fn nothing_is_recorded_before_acceptance_or_for_a_retired_life() {
    let root = TestRoot::new();
    activate(&root, 1, false);
    assert_eq!(act(&root, 1, PRESS, json!([{"offline_switched": {"on": true}}]), false).unwrap(), Value::Null);
    assert!(!root.0.join("listening-recap").exists());
    activate(&root, 1, true);
    activate(&root, 2, true);
    // The history was deleted since the press: the old life's action is not written anywhere.
    assert_eq!(act(&root, 1, PRESS, json!([{"offline_switched": {"on": true}}]), false).unwrap(), Value::Null);
    assert!(rows(&root, 1).is_empty() && rows(&root, 2).is_empty());
}

#[test]
fn a_like_offered_again_by_its_replay_is_recorded_once_across_restarts() {
    let root = TestRoot::new();
    let like = json!([{"like": {"target": "id", "target_id": "song-1", "liked": true}}]);
    std::thread::scope(|worker| {
        worker.spawn(|| {
            activate(&root, 1, true);
            act(&root, 1, PRESS, like.clone(), true).unwrap();
            act(&root, 1, PRESS, like.clone(), true).unwrap();
        }).join().unwrap();
    });
    // A new process, the like's replay succeeding: no second row, even with the row pruned.
    std::thread::scope(|worker| {
        worker.spawn(|| {
            activate(&root, 1, false);
            for file in fs::read_dir(directory(&root, 1)).unwrap() {
                let file = file.unwrap().path();
                if file.extension().is_some_and(|e| e == "events") { fs::remove_file(file).unwrap(); }
            }
            activate(&root, 1, false);
            act(&root, 1, PRESS, like.clone(), true).unwrap();
        }).join().unwrap();
    });
    assert!(rows(&root, 1).is_empty(), "the claim must outlive the row");
}

#[test]
fn a_like_that_failed_part_way_is_written_by_its_retry_in_the_same_process() {
    let root = TestRoot::new();
    activate(&root, 1, true);
    let like = json!([{"like": {"target": "id", "target_id": "song-1", "liked": true}}]);
    recap::FAIL_APPENDS_AFTER.set(Some(0));
    assert!(act(&root, 1, PRESS, like.clone(), true).is_err());
    recap::FAIL_APPENDS_AFTER.set(None);
    act(&root, 1, PRESS, like.clone(), true).unwrap();
    assert_eq!(rows(&root, 1).len(), 1);
}

#[test]
fn a_many_song_add_cut_part_way_is_finished_whole_and_once() {
    let root = TestRoot::new();
    let add = json!([{"playlist_songs": {"change": "added", "playlist_id": "pl-1", "songs": songs(60)}}]);
    // The process stops after the first of three parts.
    std::thread::scope(|worker| {
        worker.spawn(|| {
            activate(&root, 1, true);
            recap::FAIL_APPENDS_AFTER.set(Some(1));
            assert!(act(&root, 1, PRESS, add.clone(), false).is_err());
        }).join().unwrap();
    });
    assert_eq!(rows(&root, 1).len(), 1);
    // The next process finishes it at activation, under the same ids.
    std::thread::scope(|worker| {
        worker.spawn(|| {
            activate(&root, 1, false);
            activate(&root, 1, false);
        }).join().unwrap();
    });
    let written = rows(&root, 1);
    let parts: Vec<_> = written.iter().map(|row| row["event"]["part"].as_u64().unwrap()).collect();
    assert_eq!(parts, [1, 2, 3]);
    let ids: std::collections::HashSet<_> = written.iter().map(|row| row["id"].clone()).collect();
    assert_eq!(ids.len(), 3);
    assert!(written.iter().all(|row| row["at_ms"] == 1_700_000_000_000u64));
    assert_eq!(written.iter().flat_map(|row| row["event"]["song_ids"].as_array().unwrap().clone()).count(), 60);
    assert!(fs::read_dir(directory(&root, 1).join("actions")).unwrap().next().is_none());
}

#[test]
fn an_intent_cut_before_it_was_kept_records_nothing_and_its_leftover_goes() {
    let root = TestRoot::new();
    std::thread::scope(|worker| {
        worker.spawn(|| activate(&root, 1, true)).join().unwrap();
    });
    // The process stopped while the intent of an add was being written, before its rename.
    let actions = directory(&root, 1).join("actions");
    fs::create_dir_all(&actions).unwrap();
    fs::write(actions.join("c850f0efac3194ebd555641ac357464f.next"), b"{\"at\":1700000000000,\"rows\":[").unwrap();
    std::thread::scope(|worker| {
        worker.spawn(|| activate(&root, 1, false)).join().unwrap();
    });
    assert!(rows(&root, 1).is_empty());
    assert!(fs::read_dir(&actions).unwrap().next().is_none(), "the cut write's leftover is removed");
}

#[test]
fn a_retried_add_in_the_same_process_adds_only_its_missing_parts() {
    let root = TestRoot::new();
    activate(&root, 1, true);
    let add = json!([{"playlist_songs": {"change": "removed", "playlist_id": "pl-1", "songs": songs(30)}}]);
    recap::FAIL_APPENDS_AFTER.set(Some(1));
    assert!(act(&root, 1, PRESS, add.clone(), false).is_err());
    recap::FAIL_APPENDS_AFTER.set(None);
    act(&root, 1, PRESS, add.clone(), false).unwrap();
    act(&root, 1, PRESS, add, false).unwrap();
    let parts: Vec<_> = rows(&root, 1).iter().map(|row| row["event"]["part"].as_u64().unwrap()).collect();
    assert_eq!(parts, [1, 2]);
}
