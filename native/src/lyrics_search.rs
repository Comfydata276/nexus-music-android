//! The ordinary search page's optional lookup. Core owns the wire, eligibility
//! and both lists. Only the phone knows which IDs are in its current copy.
use std::collections::HashSet;

use jni::{JNIEnv, objects::{JByteArray, JClass}, sys::jbyteArray};
use nexus_core::nexus::{account, lyrics};
use nexus_core::search::lyrics::{Source, View, merge};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{call_private, client::FeatureScope};

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum Input {
    Request { scope: FeatureScope, words: String },
    Merge { ordinary: Vec<String>, answer: String, available: HashSet<String> },
}

fn project(input: Input) -> Result<Value, ()> {
    match input {
        Input::Request { scope, words } => {
            if lyrics::query_words(&words).is_none() {
                return Ok(json!({}));
            }
            let body = account::encode(&lyrics::Request { head: scope.head(), words }).map_err(|_| ())?;
            let body = std::str::from_utf8(body.bytes()).map_err(|_| ())?;
            Ok(json!({"path": lyrics::PATH, "body": body, "within_ms": lyrics::WITHIN_MS}))
        }
        Input::Merge { ordinary, answer, available } => {
            let hits = account::read::<lyrics::Answer>(answer.as_bytes()).map_err(|_| ())?.hits;
            let rows = |view| merge(view, ordinary.iter().map(String::as_str), &hits, |id| available.contains(id));
            let all = rows(View::All);
            let songs = rows(View::Songs);
            let mut lines = serde_json::Map::new();
            for row in all.iter().chain(&songs) {
                if let Source::Both(line) | Source::Lyrics(line) = row.source {
                    lines.insert(row.id.to_owned(), json!(line));
                }
            }
            Ok(json!({
                "all": all.iter().map(|row| row.id).collect::<Vec<_>>(),
                "songs": songs.iter().map(|row| row.id).collect::<Vec<_>>(),
                "lines": lines,
            }))
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusLyrics<'l>(
    env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>,
) -> jbyteArray {
    call_private(env, input, |given| project(given).map_err(|_| "The lyric search could not be read.".to_owned()))
}
