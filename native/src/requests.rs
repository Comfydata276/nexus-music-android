//! JNI for account Requests and the public music catalogue.

use std::sync::OnceLock;

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JObject};
use jni::sys::jbyteArray;
use nexus_core::http::STOPPED;
use nexus_core::listenbrainz::ListenBrainz;
use nexus_core::musicbrainz::MusicBrainz;
use serde::{Deserialize, Serialize};

use crate::wire::{self, During, Host, Line, Whose};
use crate::{EXCEPTION, call, call_private};

/// How a call that waits on the network ended.
#[derive(Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub(crate) enum Outcome<T> {
    Got {
        value: T,
    },
    /// It failed, and this is the library's own sentence for why.
    Failed {
        why: String,
    },
    /// The app stopped it. Nothing was found out, and nothing is to be said.
    Stopped,
}

pub(crate) fn outcome<T>(result: Result<T, String>) -> Outcome<T> {
    match result {
        Ok(value) => Outcome::Got { value },
        // (The library reports a stop in words, as callers that only pass words on do: these.)
        Err(why) if why == STOPPED => Outcome::Stopped,
        Err(why) => Outcome::Failed { why },
    }
}

/// Tells the library which Kotlin object makes its requests. Once, before the first of them.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_wire<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, wire: JObject<'l>) {
    if let Err(why) = wire::open(&mut env, &wire) {
        if !env.exception_check().unwrap_or(false) {
            let _ = env.throw_new(EXCEPTION, why);
        }
    }
}

#[derive(Deserialize)]
pub(crate) struct Connection {
    pub(crate) connection: u64,
    pub(crate) home: Option<String>,
    pub(crate) nexus: crate::client::FeatureScope,
}

impl Connection {
    pub(crate) fn request_lidarr(&self, operation: u64) -> Result<Box<dyn nexus_core::lidarr::RequestLidarr + '_>, String> {
        Ok(Box::new(crate::nexus_requests::backend(&self.nexus, operation)))
    }
}

#[derive(Deserialize)]
struct SayIn {
    what: String,
    #[serde(default)]
    with: Vec<String>,
}

/// One of the library's own sentences, or one of the pages the browser is shown: what every
/// app says in the same words. Named as the library names it (`gate.turned_down` is
/// `nexus_core::gate::turned_down`), with what it is said of in `with`. A name the library
/// doesn't have is an error, never an empty sentence.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_say<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    use nexus_core::requests;
    call(env, input, |given: SayIn| {
        let with = |place: usize| given.with.get(place).map(String::as_str).unwrap_or_default();
        Ok(match given.what.as_str() {
            "requests.not_listed" => requests::NOT_LISTED.to_string(),
            "requests.no_longer_listed" => requests::NO_LONGER_LISTED.to_string(),
            "requests.asking_for" => requests::asking_for(with(0)),
            "requests.asked" => requests::asked_sentence(with(0)),
            "requests.adding_now" => requests::adding_now(with(0)),
            "requests.added" => requests::added(with(0)),
            "requests.off_the_list" => requests::off_the_list(with(0)),
            "requests.could_not_look" => requests::COULD_NOT_LOOK.to_string(),
            "requests.calls" => crate::nexus_requests::ASK_NAMES.join(","),
            other => return Err(format!("The shared library has no sentence called {other}.")),
        })
    })
}

// ---- Lidarr -------------------------------------------------------------------------------------

#[derive(Deserialize)]
struct CancelIn {
    operation: u64,
    lidarr: Connection,
    id: i64,
    #[serde(default)]
    album: String,
}

/// `Lidarr::cancel`: takes an album off Lidarr's list.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_lidarrCancel<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: CancelIn| {
        let _during = During::new(given.operation);
        Ok(outcome(crate::nexus_requests::cancel(&given.lidarr.nexus, given.operation, given.id, &given.album).map(|()| true)))
    })
}

// ---- MusicBrainz --------------------------------------------------------------------------------

/// MusicBrainz, of which there is one for the whole app: it keeps the gap MusicBrainz asks
/// for between requests, and two would each keep their own. Its requests are whichever
/// operation's the calling thread is carrying out.
pub(crate) fn musicbrainz() -> &'static MusicBrainz {
    static ONE: OnceLock<MusicBrainz> = OnceLock::new();
    ONE.get_or_init(|| {
        MusicBrainz::new(Host::new(Whose::TheThreads, Line::MusicBrainz), ListenBrainz::new(Host::new(Whose::TheThreads, Line::ListenBrainz)))
    })
}

#[derive(Deserialize)]
struct TracksIn {
    operation: u64,
    /// MusicBrainz's name for the album (which is Lidarr's too).
    album: String,
}

/// A song on an album, by name only (`nexus_core::musicbrainz::TrackName`).
#[derive(Serialize)]
struct TrackName {
    title: String,
    seconds: u32,
    disc: u32,
    number: u32,
}

/// `MusicBrainz::album_tracks`: what is on an album.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_albumTracks<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |given: TracksIn| {
        let _during = During::new(given.operation);
        let tracks = musicbrainz().album_tracks(&given.album);
        Ok(outcome(tracks.map(|all| all.into_iter().map(|one| TrackName { title: one.title, seconds: one.seconds, disc: one.disc, number: one.number }).collect::<Vec<_>>())))
    })
}

// ---- for the tests of the boundary itself ------------------------------------------------------
//
// (In every build of the library and called by nothing in a release build of the app, as
// `echo` and `stop` are: see there.)

#[derive(Deserialize)]
struct ProbeIn {
    operation: u64,
    /// "lidarr", "musicbrainz" or "listenbrainz".
    line: String,
    /// Asked as nobody's request, not the operation's.
    nobodys: bool,
    method: String,
    url: String,
    headers: Vec<(String, String)>,
    body: Option<String>,
    patience: Option<u64>,
    /// A wait asked for before the request, in milliseconds.
    pause: Option<u64>,
    /// Time the library is simply busy for before the request, which no stop cuts short.
    sleep: Option<u64>,
    /// When the library says "keep going", if it does: "first", or "after the wait".
    keep_going: Option<String>,
    /// What is done with the answer: "text", "json", "drop" or "panic".
    then: String,
    /// Asked through a way out bound to this place, if one is given (`wire::Host::bound`).
    #[serde(default)]
    bound: Option<String>,
    /// For an account whose music server is here (`wire::Host::at_home`), and as the way
    /// to Lidarr's own API at a typed address (`wire::Host::typed`).
    #[serde(default)]
    home: Option<String>,
    #[serde(default)]
    typed: bool,
}

#[derive(Serialize, Default)]
struct ProbeOut {
    /// Whether the wait asked for was waited out; none if none was asked for.
    waited: Option<bool>,
    status: u16,
    headers: Vec<(String, Option<String>)>,
    /// The body as text, or as the library wrote the JSON it read out again.
    body: Option<String>,
    /// Why the body couldn't be read, in the app's words.
    unread: Option<String>,
}

/// One request made through the library's own `Http`, and its answer read as the library
/// reads one: for the tests of what the boundary does with an answer (and with a panic
/// while one is held).
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_wireProbe<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    use nexus_core::http::{Failure, Http, Method, Request};
    call_private(env, input, |given: ProbeIn| {
        let _during = During::new(given.operation);
        let line = match given.line.as_str() {
            "musicbrainz" => Line::MusicBrainz,
            "listenbrainz" => Line::ListenBrainz,
            _ => Line::Lidarr,
        };
        let whose = if given.nobodys { Whose::Nobodys } else { Whose::Operation(given.operation) };
        let http = match given.bound.as_deref() {
            Some(origin) => Host::bound(whose, line, Some(origin)),
            None => Host::new(whose, line),
        }
        .at_home(given.home.as_deref());
        let http = if given.typed { http.typed() } else { http };
        let mut out = ProbeOut::default();
        if given.keep_going.as_deref() == Some("first") {
            http.keep_going();
        }
        if let Some(pause) = given.pause {
            out.waited = Some(http.pause(std::time::Duration::from_millis(pause)).is_ok());
        }
        if let Some(sleep) = given.sleep {
            std::thread::sleep(std::time::Duration::from_millis(sleep));
        }
        if given.keep_going.as_deref() == Some("after the wait") {
            http.keep_going();
        }
        let body = given.body.as_deref().unwrap_or_default();
        let method = match given.method.as_str() {
            "POST" => Method::Post(body),
            "PUT" => Method::Put(body),
            _ => Method::Get,
        };
        let headers: Vec<(&str, &str)> = given.headers.iter().map(|(name, value)| (name.as_str(), value.as_str())).collect();
        let request = Request { method, url: &given.url, headers: &headers, patience: given.patience.map(std::time::Duration::from_millis) };
        let response = match http.send(&request) {
            Ok(response) => response,
            Err(Failure::Stopped) => return Ok(outcome(Err(STOPPED.to_string()))),
            Err(Failure::Reach(why)) => return Ok(outcome(Err(why))),
        };
        out.status = response.status;
        out.headers = response.headers.clone();
        match given.then.as_str() {
            "text" => match response.body() {
                Ok(text) => out.body = Some(text),
                Err(why) => out.unread = Some(why),
            },
            "json" => match response.json::<serde_json::Value>() {
                Ok(value) => out.body = Some(value.to_string()),
                Err(why) => out.unread = Some(why),
            },
            "panic" => panic!("the probe was asked to, holding an answer"),
            _ => drop(response),
        }
        Ok(outcome(Ok(out)))
    })
}
