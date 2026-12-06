use super::{TestRoot, invalid, journal, recap};
use nexus_core::nexus::events::{self, Kind};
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

fn legacy(root: &TestRoot, body: Value) -> Value {
    let mut object = body.as_object().unwrap().clone();
    object.insert("root".to_owned(), json!(root.0.join("nexus-listening")));
    journal::call(serde_json::from_value(Value::Object(object)).unwrap()).unwrap()
}

fn legacy_start(root: &TestRoot) {
    let mut capture = start();
    capture["data"]["start"]["sound"] = json!("streamed");
    capture["data"]["start"]["began"] = json!("pressed_here");
    let result = legacy(root, json!({"append": {"active": scope(1), "records": [capture], "lost": 0, "now": NOW}}));
    assert_eq!(result["waiting"]["pending"], 1);
}

fn stop() -> Value {
    json!({"scope": scope(1), "id": "03030303030303030303030303030303", "at": NOW + 12_000,
        "data": {"stop": {"start": START, "position_ms": 12000, "duration_ms": 61000, "heard_ms": 12000,
            "why": {"kind": "finished"}}}})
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
    std::thread::scope(|worker| {
        worker.spawn(|| {
            form(&root, 1, false, true);
            form(&root, 1, false, true);
        }).join().unwrap();
    });
    let written = rows(&root);
    assert_eq!(written.len(), 2);
    assert_eq!(written[1]["event"], json!({"kind": "stop", "start": START,
        "position_ms": 3100, "duration_ms": null, "heard_ms": 2900, "why": {"kind": "unknown"}}));
    assert_eq!(written[1]["local"], json!({"offset_min": 570, "zone": "Australia/Darwin"}));
    assert_eq!(request(&root, json!({"recap_continuation": {
        "scope": scope(1), "song_id": "track-one"
    }})).unwrap(), START);
}

#[test]
fn activation_retry_does_not_end_a_legacy_play_opened_in_this_process() {
    let root = TestRoot::new();
    legacy_start(&root);
    let blocked = directory(&root, 1).join("settled.json");
    fs::create_dir_all(&blocked).unwrap();
    assert!(request(&root, json!({"recap_activate": {"scope": scope(1), "confirmed": true,
        "recover": false, "now": NOW + 1000, "local": {}}})).is_err());
    assert!(directory(&root, 1).join("switch.json").is_file());
    fs::remove_dir(&blocked).unwrap();
    form(&root, 1, true, true);
    append(&root, vec![stop()]);
    let written = rows(&root);
    assert_eq!(written.len(), 1);
    assert_eq!(written[0]["id"], stop()["id"]);
}

#[test]
fn restart_after_mid_song_acceptance_only_recovers_the_prior_process() {
    let root = TestRoot::new();
    std::thread::scope(|worker| {
        worker.spawn(|| {
            legacy_start(&root);
            form(&root, 1, true, false);
        }).join().unwrap();
    });
    form(&root, 1, false, true);
    let mut next = start();
    next["id"] = json!("04040404040404040404040404040404");
    next["at"] = json!(NOW + 10_000);
    append(&root, vec![next]);
    form(&root, 1, false, true);
    let written = rows(&root);
    assert_eq!(written.len(), 2);
    assert_eq!(written[0]["event"]["start"], START);
    assert_eq!(written[1]["event"]["kind"], "start");
}

/// The shipped writer's recovery pass stands in for the recap one only when it ran in
/// this process, which happens only for a life not yet switched when this process
/// reached it. A life with a recap play in it is switched (its rows are the witness), so
/// an earlier process's recap play is never skipped, with or without its switch file.
#[test]
fn an_earlier_process_recap_play_is_never_skipped_by_the_legacy_short_cut() {
    for switch_kept in [true, false] {
        let root = TestRoot::new();
        std::thread::scope(|worker| {
            worker.spawn(|| {
                form(&root, 1, true, false);
                append(&root, vec![start()]);
            }).join().unwrap();
        });
        if !switch_kept { fs::remove_file(directory(&root, 1).join("switch.json")).unwrap(); }
        // The next process, in the app's order: the recap journal decides first; the shipped
        // journal is activated after it, or on its own when the life is not switched, and an
        // Accept then switches it mid-song.
        std::thread::scope(|worker| {
            worker.spawn(|| {
                let switched = form(&root, 1, false, true)["switched"] == true;
                if switched {
                    legacy(&root, json!({"legacy_after_recap": {"scope": scope(1)}}));
                } else {
                    legacy(&root, json!({"activate": {"scope": scope(1), "now": NOW + 100}}));
                    form(&root, 1, true, true);
                }
            }).join().unwrap();
        });
        let written = rows(&root);
        assert_eq!(written.len(), 2, "switch kept: {switch_kept}");
        assert_eq!(written[1]["event"]["kind"], "stop", "switch kept: {switch_kept}");
        assert_eq!(written[1]["event"]["start"], START);
    }
}

#[test]
fn torn_journal_segments_do_not_block_recap_in_either_activation_order() {
    for legacy_first in [false, true] {
        let root = TestRoot::new();
        std::thread::scope(|worker| {
            worker.spawn(|| legacy_start(&root)).join().unwrap();
        });
        let folder = root.0.join("nexus-listening").join(BACKEND).join("1").join("1");
        let torn = folder.join("500.events");
        fs::write(&torn, b"{\"format\":").unwrap();
        if legacy_first { legacy(&root, json!({"activate": {"scope": scope(1), "now": NOW + 100}})); }
        form(&root, 1, true, true);
        if !legacy_first {
            // Recap's recovery reads around the torn file and never repairs it. The plan over
            // both journals then reads the shipped files through the shipped writer, whose own
            // rule repairs it, as its summary after `legacy_after_recap` did before: once.
            assert!(!torn.is_file());
            let state: Value = serde_json::from_slice(&fs::read(root.0.join("nexus-listening").join("state.json")).unwrap()).unwrap();
            assert_eq!(state["loss"]["line_full"], 1);
        }
        // The readable shipped Start written before the torn file survives, and the
        // recovery closes it once, in one journal or the other.
        let mut shipped_starts = 0;
        let mut shipped_stops = 0;
        for first in journal::segment_numbers(&folder, "events").unwrap() {
            let file = events::read_file(&fs::read(folder.join(format!("{first}.events"))).unwrap()).unwrap();
            for event in &file.events {
                match event.record().kind() {
                    Kind::Start { .. } if event.record().id().to_hex() == START => shipped_starts += 1,
                    Kind::Stop { start, .. } if start.to_hex() == START => shipped_stops += 1,
                    _ => {}
                }
            }
        }
        let recap_stops = rows(&root).iter().filter(|row| row["event"]["kind"] == "stop" && row["event"]["start"] == START).count();
        assert_eq!(shipped_starts, 1, "legacy first: {legacy_first}");
        assert_eq!(shipped_stops + recap_stops, 1, "legacy first: {legacy_first}");
        let recap_torn = directory(&root, 1).join("501.events");
        fs::write(&recap_torn, b"{\"format\":").unwrap();
        form(&root, 1, false, true);
        let mut next = start();
        next["id"] = json!("04040404040404040404040404040404");
        next["at"] = json!(NOW + 10000);
        append(&root, vec![next]);
        fs::remove_file(recap_torn).unwrap();
        assert_eq!(rows(&root).last().unwrap()["id"], "04040404040404040404040404040404");
    }
}

#[test]
#[ignore = "one-row measurement with a 48 MiB legacy state file"]
fn measure_one_row_with_large_legacy_state() {
    let root = TestRoot::new();
    let folder = root.0.join("nexus-listening");
    fs::create_dir(&folder).unwrap();
    let mut state = b"{}".to_vec();
    state.resize(48 * 1024 * 1024, b' ');
    fs::write(folder.join("state.json"), state).unwrap();
    form(&root, 1, true, false);
    let at = std::time::Instant::now();
    append(&root, vec![start()]);
    println!("One recap row, 48 MiB legacy state: {:.3} ms", at.elapsed().as_secs_f64() * 1000.0);
    assert_eq!(rows(&root).len(), 1);
}
