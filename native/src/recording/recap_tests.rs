use super::{TestRoot, invalid, recap};
use serde_json::{Value, json};
use std::{fs, path::PathBuf};

const START: &str = "01010101010101010101010101010101";
const BACKEND: &str = "02020202020202020202020202020202";
const NOW: u64 = 1_800_000_000_000;

fn scope(life: u64) -> Value {
    json!({"account": {"backend_id": BACKEND, "account": 1}, "life": life})
}

fn request(root: &TestRoot, body: Value) -> std::io::Result<Value> {
    let mut object = body.as_object().unwrap().clone();
    object.insert("root".to_owned(), json!(root.0.join("nexus-listening")));
    recap::call(serde_json::from_value(Value::Object(object)).map_err(invalid)?)
}

fn form(root: &TestRoot, life: u64, confirmed: bool, recover: bool) -> Value {
    request(root, json!({"recap_activate": {
        "scope": scope(life), "confirmed": confirmed, "recover": recover,
        "now": NOW + 9000, "local": {"offset_min": 570, "zone": "Australia/Darwin"}
    }})).unwrap()
}

fn directory(root: &TestRoot, life: u64) -> PathBuf {
    root.0.join("listening-recap").join(BACKEND).join("1").join(life.to_string())
}

fn append(root: &TestRoot, records: Vec<Value>) {
    request(root, json!({"recap_append": {"scope": scope(1), "records": records}})).unwrap();
}

fn start() -> Value {
    json!({
        "scope": scope(1), "id": START, "at": NOW,
        "local": {"offset_min": 600, "zone": "Australia/Brisbane"},
        "facts": {"from_downloads": true, "source_name": "Paper Tracks", "offline_mode": false,
            "shuffle": true, "repeat": "one", "track_length_ms": 61_000,
            "artists": [{"id": "artist-one", "name": "Pale Ferry"}]},
        "data": {"start": {"song_id": "track-one", "title": "First",
            "artist": "Pale Ferry", "album": "Paper Tracks", "from": {"kind": "queue"},
            "began": "another_device", "sound": "unknown", "position_ms": 120}}
    })
}

fn rows(root: &TestRoot) -> Vec<Value> {
    let mut rows = Vec::new();
    for file in fs::read_dir(directory(root, 1)).unwrap() {
        let file = file.unwrap().path();
        if file.extension().is_some_and(|ext| ext == "events") {
            let bytes = fs::read(file).unwrap();
            let mut lines = std::str::from_utf8(&bytes).unwrap().lines();
            assert_eq!(serde_json::from_str::<Value>(lines.next().unwrap()).unwrap(), json!({"format": 2, "life": 1}));
            rows.extend(lines.map(|line| {
                serde_json::from_str::<Value>(&serde_json::from_str::<String>(line).unwrap()).unwrap()
            }));
        }
    }
    rows.sort_by_key(|v| v["sequence"].as_u64());
    rows
}

#[test]
fn confirmation_switches_durably_per_life_and_separate_from_legacy() {
    let root = TestRoot::new();
    assert_eq!(form(&root, 1, false, true)["switched"], false);
    assert!(!root.0.join("listening-recap").exists());
    assert!(request(&root, json!({"recap_append": {"scope": scope(1), "records": [start()]}})).is_err());

    assert_eq!(form(&root, 1, true, false)["switched"], true);
    append(&root, vec![start()]);
    assert_eq!(form(&root, 1, false, false)["switched"], true);
    assert_eq!(form(&root, 2, false, false)["switched"], false);
    let row = &rows(&root)[0];
    assert_eq!(row["id"], START);
    assert_eq!(row["local"]["zone"], "Australia/Brisbane");
    let event = &row["event"];
    assert_eq!(event["from"], json!({"kind": "downloads", "name": "Paper Tracks"}));
    assert_eq!(event["began"], "another_device");
    assert_eq!(event["artists"][0]["id"], "artist-one");
    assert_eq!(event["track_length_ms"], 61_000);
    assert_eq!(event["offline_mode"], false);
    assert_eq!(event["shuffle"], true);
    assert_eq!(event["repeat"], "one");
    assert!(event.get("sound").is_none());
    assert!(event.get("car_connected").is_none());
    assert!(!root.0.join("nexus-listening").join(BACKEND).join("1").join("1").exists());
}

#[test]
fn measured_recovery_is_one_stop_uses_its_own_zone_and_keeps_the_start() {
    let root = TestRoot::new();
    form(&root, 1, true, false);
    append(&root, vec![start(), json!({
        "scope": scope(1), "id": START, "at": NOW + 3000,
        "heard_ms": 2900, "data": {"position": {"start": START, "position_ms": 3100}}
    })]);
    form(&root, 1, false, true);
    form(&root, 1, false, true);
    let written = rows(&root);
    assert_eq!(written.len(), 2);
    assert_eq!(written[1]["event"], json!({"kind": "stop", "start": START,
        "position_ms": 3100, "duration_ms": null, "heard_ms": 2900, "why": {"kind": "unknown"}}));
    assert_eq!(written[1]["local"], json!({"offset_min": 570, "zone": "Australia/Darwin"}));
    assert_eq!(request(&root, json!({"recap_continuation": {
        "scope": scope(1), "song_id": "track-one"
    }})).unwrap(), START);
}
