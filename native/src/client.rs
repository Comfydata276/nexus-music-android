//! The phone's one way to the Nexus server's rules: the core's `nexus::client`, one device's
//! dealings with the backend as a machine driven by four calls (the backend design's 5.5):
//! **start** with what was kept, **happened** for whatever happens, **do** each thing it gives
//! back, **stop** when the account changes. Everything that decides (signing in, what is kept,
//! a refused music login, what is shown and in what words) is the machine's.
//!
//! **This file only holds the machines.** Each call is the core's own JSON entry point,
//! `Client::call_json`, given the envelope exactly as Kotlin wrote it and giving back exactly
//! what the core wrote. Live events and one-use write permits go to the same Client as
//! account events. This preserves cancellation by Offline, sign-out and session replacement.
//! The one thing added here is the number of the machine a call is for:
//! a phone has one, but the unit tests make several apps in one process.
//!
//! Everything here can hold a secret (a password typed, a session, a music login): every call
//! is `call_private`, and nothing it was given is ever quoted.

use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use serde::Deserialize;
use serde_json::value::RawValue;

use nexus_core::link::host::ClaimHold;
use nexus_core::nexus::account::{Notice, RequestHead, Stamp};
use nexus_core::nexus::client::{AppResult, Client, ConnectReason, ConnectShows, LineId, RecapRow};
use nexus_core::nexus::proto::{BackendId, SPEAKS};

use crate::{call_private, link_ingress::{Inbox, Ingress}, link_phone::Phone};

struct Machine {
    client: Client,
    link: Option<LinkMachine>,
    #[cfg(test)]
    test_peer: Option<nexus_core::link::device::LivePeer>,
}

struct LinkMachine {
    inbox: Inbox,
    phone: OnceLock<Arc<Mutex<Phone>>>,
    /// The app's one switch (design D2 5.6): `Some(seed)` makes a one-host device, None
    /// today's steer device.
    one_host: Option<u64>,
}

fn machines() -> &'static Mutex<HashMap<u64, Machine>> {
    static MACHINES: OnceLock<Mutex<HashMap<u64, Machine>>> = OnceLock::new();
    MACHINES.get_or_init(|| Mutex::new(HashMap::new()))
}

static NEXT: AtomicU64 = AtomicU64::new(1);

const REFUSED: &str = "The shared library was handed something it doesn't take.";

pub(crate) type LinkBatch = (
    VecDeque<Ingress>,
    Vec<(LineId, nexus_core::link::device::LivePeer, nexus_core::link::message::LikeHint)>,
    Vec<(LineId, nexus_core::link::device::LivePeer, nexus_core::link::message::PlaylistHint)>,
);

pub(crate) fn take_link_batch(machine: u64) -> Result<LinkBatch, ()> {
    let mut all = machines().lock().map_err(|_| ())?;
    let link = all.get_mut(&machine).ok_or(())?.link.as_mut().ok_or(())?;
    let inputs = link.inbox.take();
    let likes = link.inbox.take_like_hints();
    let playlists = link.inbox.take_playlist_hints();
    Ok((inputs?, likes, playlists))
}

pub(crate) fn link_socket_lost(machine: u64, line: LineId, at_ms: u64) -> bool {
    machines().lock().ok().and_then(|mut all|
        all.get_mut(&machine)?.link.as_mut().map(|link| link.inbox.socket_lost(line, at_ms))
    ).unwrap_or(false)
}

#[derive(Deserialize)]
struct SocketLoss {
    machine: u64,
    line: LineId,
    at_ms: u64,
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusLinkSocketLost<'l>(
    env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>,
) -> jbyteArray {
    call_private(env, input, |loss: SocketLoss| Ok(link_socket_lost(loss.machine, loss.line, loss.at_ms)))
}

/// Tests: a machine with a link and no server behind it, whose inbox the test fills.
#[cfg(test)]
pub(crate) fn test_link_machine(one_host: Option<u64>) -> u64 {
    let number = NEXT.fetch_add(1, Ordering::Relaxed);
    let link = LinkMachine { inbox: Inbox::new(one_host.is_some()), phone: OnceLock::new(), one_host };
    machines().lock().unwrap().insert(number, Machine {
        client: Client::default(), link: Some(link), test_peer: None,
    });
    number
}

/// Tests: a line effect for that machine's player worker, as the account worker hands it.
#[cfg(test)]
pub(crate) fn test_push_ingress(machine: u64, ingress: Ingress) {
    machines().lock().unwrap().get_mut(&machine).unwrap().link.as_mut().unwrap().inbox.push(ingress);
}

/// A checked line effect from the fixture's admitted peer, through the real ingress parser.
#[cfg(test)]
pub(crate) fn test_dispatch(machine: u64, peer: nexus_core::link::device::LivePeer, frame: &nexus_core::nexus::line::FromPeer) {
    let output = crate::link_ingress::test_dispatch_output(peer.line, frame);
    let marked = {
        let mut all = machines().lock().unwrap();
        let machine = all.get_mut(&machine).unwrap();
        machine.test_peer = Some(peer);
        machine.link.as_mut().unwrap().inbox.mark(&output)
    };
    assert!(marked);
}

#[cfg(test)]
pub(crate) fn test_close_machine(machine: u64) {
    machines().lock().unwrap().remove(&machine);
}

/// Drive a stand-in account turn through core and the same ingress decoder as the app.
#[cfg(test)]
pub(crate) fn test_account_turn(machine: u64, input: &serde_json::Value) -> serde_json::Value {
    let mut all = machines().lock().unwrap();
    let machine = all.get_mut(&machine).unwrap();
    let answer = machine.client.call_json(&serde_json::to_vec(input).unwrap());
    machine.link.as_mut().unwrap().inbox.mark(&answer);
    serde_json::from_slice(&answer).unwrap()
}

pub(crate) fn link_phone(machine: u64) -> Option<Arc<Mutex<Phone>>> {
    let all = machines().lock().ok()?;
    let link = all.get(&machine)?.link.as_ref()?;
    Some(link.phone.get_or_init(|| Arc::new(Mutex::new(Phone::new(link.one_host)))).clone())
}

/// Resolve the stopping rule's exact query against the current account and line.
pub(crate) fn link_claim_for_stop(
    machine: u64, line: nexus_core::nexus::client::LineId,
    act: nexus_core::nexus::line::Act, hold: ClaimHold,
) -> Option<u64> {
    machines().lock().ok()?.get(&machine)?.client.line_claim_for_stop(line, act, hold)
}

pub(crate) fn link_authorized(machine: u64, peer: nexus_core::link::device::LivePeer, now_ms: u64) -> bool {
    machines().lock().is_ok_and(|all| all.get(&machine).is_some_and(|machine| {
        #[cfg(test)]
        if let Some(test_peer) = machine.test_peer {
            return peer == test_peer;
        }
        machine.client.line_has_peer(peer.line, peer.place, peer.device, now_ms)
    }))
}

#[derive(Deserialize)]
struct MachineIn {
    #[serde(default)]
    link: bool,
    /// One-host mode, with this run's random seed for activations (16 hex digits). Absent:
    /// steer mode, as before.
    #[serde(default)]
    one_host: Option<String>,
}

/// A new machine: its number.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusMachine<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: MachineIn| {
        let one_host = match given.one_host.as_deref() {
            None => None,
            Some(seed) => Some(u64::from_str_radix(seed, 16).ok().filter(|_| seed.len() == 16).ok_or(REFUSED)?),
        };
        let number = NEXT.fetch_add(1, Ordering::Relaxed);
        let link = given.link.then(|| LinkMachine { inbox: Inbox::new(one_host.is_some()), phone: OnceLock::new(), one_host });
        machines().lock().map_err(|_| REFUSED.to_string())?.insert(number, Machine {
            client: Client::default(), link,
            #[cfg(test)]
            test_peer: None,
        });
        Ok(number)
    })
}

/// `{"machine": n, "call": <the core's envelope>}`; or `{"machine": n, "close": true}`.
#[derive(Deserialize)]
struct CallIn {
    machine: u64,
    #[serde(default)]
    call: Option<Box<RawValue>>,
    #[serde(default)]
    close: bool,
    /// Offline mode as the app has it this moment (W28's `connect_shows`, core is told a step
    /// later).
    #[serde(default)]
    offline_here: bool,
    #[serde(default)]
    stats_write: Option<serde::de::IgnoredAny>,
}

#[cfg(test)]
pub(crate) fn test_insert_machine(client: Client) -> u64 {
    let number = NEXT.fetch_add(1, Ordering::Relaxed);
    machines().lock().unwrap().insert(number, Machine { client, link: None, test_peer: None });
    number
}

#[cfg(test)]
pub(crate) fn test_remove_machine(number: u64) {
    machines().lock().unwrap().remove(&number);
}

/// What Connect shows (core's `Client::connect_shows`, W28), with core's words for a reason:
/// `{"shows":"hidden"}`, `{"shows":"linking"}`, or `{"shows":"reason","reason":"offline",
/// "words":"…"}`. The phone reads it from every answer; it decides nothing of its own.
fn connect_json(shows: ConnectShows) -> serde_json::Value {
    match shows {
        ConnectShows::Hidden => serde_json::json!({"shows": "hidden"}),
        ConnectShows::Linking => serde_json::json!({"shows": "linking"}),
        ConnectShows::Reason(reason) => serde_json::json!({
            "shows": "reason",
            "reason": serde_json::to_value(reason).unwrap_or(serde_json::Value::Null),
            "words": ConnectReason::words(reason),
        }),
    }
}

/// P74 R14: what core says of Settings' one recap row that its JSON leaves for the app to work
/// out, added to the status it gave (as Windows' `recap_row_shown` reads them from core):
/// `readable`, whether the row has a notice to open (`RecapRow::readable`), and for an
/// accepted row `accepted_text`, the text read with Done (the body of core's `RECAP_TEXT`), so
/// an accepted row can always be opened. Only beside the status of this answer, and only if it
/// is still the row core holds.
fn recap_row_shown(row: Option<RecapRow>, parsed: &mut serde_json::Value) {
    let Some(given) = parsed.get_mut("recap_status").filter(|status| status.is_object()) else { return };
    let Some(row) = row else { return };
    if serde_json::to_value(row).ok().as_ref() != given.get("row") { return; }
    given["readable"] = row.readable().into();
    if row == RecapRow::Accepted {
        given["accepted_text"] = Notice::RECAP_TEXT.split_once("\n\n").map_or("", |(_, body)| body).into();
    }
}

// Core keeps NoRoom as "unreachable" in JSON for old callers. Preserve the typed
// decision on the phone before the driver takes it. Never infer it from a failed post.
fn mark_no_room(parsed: &mut serde_json::Value, result: impl Fn(u64) -> Option<AppResult>) {
    for item in parsed.get_mut("do").and_then(|v| v.as_array_mut()).into_iter().flatten() {
        let Some(call) = item.get_mut("app_result") else { continue };
        if call["request"].as_u64().and_then(&result) == Some(AppResult::NoRoom) {
            call["result"] = "no_room".into();
        }
    }
}

/// P80 (C61 L1, L2): which of the calls that core's JSON answers without a call's result this
/// envelope is. Only the envelope's outer key is read (the rest is skipped unread, so nothing
/// private is kept).
#[derive(Deserialize, Default)]
struct Peek {
    #[serde(default)]
    stop: Option<serde::de::IgnoredAny>,
    #[serde(default)]
    app_call: Option<AppCallPeek>,
}

#[derive(Deserialize)]
struct AppCallPeek {
    request: u64,
}

/// P80 (C61 L1, L2): what core decided of app calls, beside the answer that does not carry it,
/// so the phone completes nothing itself:
/// - `{"app_call":{"request":N}}`: core's `waiting` and `written`, and `result`, the one result
///   core gave that call and the phone has not yet said it took (`null` if none yet);
/// - `{"stop":{}}`: `app_results`, every result core gave and the phone has not taken; on a
///   stop core gives one to every call still open (written: not known; else stopped).
fn app_results_beside(client: &Client, peek: &Peek, parsed: &mut serde_json::Value) {
    mark_no_room(parsed, |id| client.app_call_result(id));
    if let Some(call) = &peek.app_call {
        parsed["result"] = serde_json::to_value(client.app_call_result(call.request)).unwrap_or(serde_json::Value::Null);
    }
    if peek.stop.is_some() {
        parsed["app_results"] = client.app_results().into_iter()
            .map(|(request, result)| serde_json::json!({"request": request, "result": result}))
            .collect::<Vec<_>>().into();
    }
}

fn app_result_json(result: AppResult) -> serde_json::Value {
    serde_json::to_value(result).unwrap_or(serde_json::Value::Null)
}

fn nexus_call_in(given: CallIn) -> Result<serde_json::Value, String> {
    let mut all = machines().lock().map_err(|_| REFUSED.to_string())?;
    if given.close {
        all.remove(&given.machine);
        return Ok(serde_json::json!({}));
    }
    if given.stats_write.is_some() {
        return Ok(serde_json::json!({}));
    }
    let machine = all.get_mut(&given.machine).ok_or_else(|| "There is no such machine.".to_string())?;
    let call = given.call.ok_or(REFUSED)?;
    let answer = machine.client.call_json(call.get().as_bytes());
    let mut parsed = serde_json::from_slice::<serde_json::Value>(&answer).map_err(|_| REFUSED.to_string())?;
    let peek = serde_json::from_str::<Peek>(call.get()).unwrap_or_default();
    app_results_beside(&machine.client, &peek, &mut parsed);
    parsed["lyrics_search_supported"] = machine.client.lyrics_search_supported().into();
    parsed["stats_overview_supported"] = machine.client.stats_overview_supported().into();
    parsed["connect_shows"] = connect_json(machine.client.connect_shows(given.offline_here));
    recap_row_shown(machine.client.recap_status().and_then(|status| status.row), &mut parsed);
    let wake_link = machine.link.as_ref().is_some_and(|link| parsed["line"]["effects"].as_array().is_some_and(|effects|
        effects.iter().filter_map(|effect| effect.as_object()).any(|effect| effect.keys().any(|key| link.inbox.wakes(key)))
    )) && machine.link.as_mut().is_some_and(|link| link.inbox.mark(&answer));
    if wake_link {
        parsed["link_ready"] = true.into();
        if machine.link.as_ref().is_some_and(|link| link.inbox.pause_reader()) {
            parsed["link_pause_reader"] = true.into();
        }
    }
    Ok(parsed)
}

/// One call to the machine of that number, through `Client::call_json`: its answer as the core
/// wrote it (`{"generation":N,"do":[…]}`, or `{"error":"input"}`).
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusCall<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, nexus_call_in)
}

#[derive(Deserialize)]
struct AsksIn {
    machine: u64,
    asks: Vec<u64>,
}

/// Return asks whose registrations were retired. The caller cancels sockets after this read.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusRetiredAsks<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: AsksIn| {
        let all = machines().lock().map_err(|_| REFUSED.to_string())?;
        let machine = all.get(&given.machine);
        Ok(given.asks.into_iter().filter(|ask|
            machine.is_none_or(|machine| !machine.client.knows_ask(*ask))
        ).collect::<Vec<_>>())
    })
}

#[derive(Deserialize)]
struct KeptRecording {
    backend_id: String,
    account: u64,
    notice: Option<String>,
    #[serde(default = "nexus_core::nexus::client::initial_notice_version")]
    notice_version: u32,
    #[serde(default)]
    prior_notice_version: u32,
    session: Option<Box<RawValue>>,
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusRecordingNotice<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    use nexus_core::nexus::{
        account::{AccountId, Notice, Session},
        client::{RecordingScope, Saved},
    };
    use serde_json::json;
    call_private(env, input, |kept: KeptRecording| {
        let session = kept.session.as_ref().and_then(|raw| serde_json::from_str::<&str>(raw.get()).ok())
            .and_then(Session::from_hex);
        let Some(account) = AccountId::new(kept.account).filter(|_| session.is_some()) else { return Ok(json!({})); };
        let saved = Saved {
            backend_id: kept.backend_id, account, notice: kept.notice, notice_version: kept.notice_version,
            prior_notice_version: kept.prior_notice_version, session,
            nexus: String::new(), email: String::new(), name: String::new(), device: 0,
            restore: 0, life: 0, change: 0, sign_out: None, music: None,
        };
        let scope = match saved.recording_scope() {
            RecordingScope::None => "none",
            RecordingScope::Listening => "listening",
            RecordingScope::ListeningWithGenres => "listening_with_genres",
        };
        Ok(json!({"scope": scope, "words": Notice::recording_at(saved.notice_version).as_str()}))
    })
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum FormIn {
    Confirmation { password: String, again: String },
    Visibility { visible: bool, api_key: bool },
    SignIn { working: bool, wait_s: u64 },
    PasswordWait { too_many_tries: bool },
    /// H1: the question about a listening history the server holds.
    Held,
    /// What a server's hello says it can do (`has`): whether it offers Jams.
    Offers { has: Vec<String> },
}

/// H1: every word of the question about a held listening history, core's, as Windows shows them.
fn held_words() -> serde_json::Value {
    use nexus_core::nexus::client::words;
    serde_json::json!({
        "title": words::HELD_TITLE, "question": words::HELD_QUESTION, "meanwhile": words::HELD_MEANWHILE,
        "keep": words::HELD_KEEP, "delete": words::HELD_DELETE, "later": words::HELD_LATER,
        "password": words::HELD_PASSWORD, "working": words::HELD_WORKING,
        "stats": words::HELD_STATS, "answer": words::HELD_ANSWER,
    })
}

/// Whether a server that says it can do all this offers Jams, by core's own word for it. The
/// phone takes no part in Jams (its machine is never told it hosts them, so core itself never
/// says); it says only what deleting the listening history takes with it.
fn offers(has: &[String]) -> serde_json::Value {
    serde_json::json!({"jams": has.iter().any(|word| word == nexus_core::nexus::jam::HAS_JAMS)})
}

/// The same form feedback and accessible action names that the desktop asks core for.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusForm<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    use nexus_core::nexus::client::words;
    use serde_json::json;
    call_private(env, input, |form| Ok(match form {
        FormIn::Confirmation { password, again } => {
            let confirmation = words::PasswordConfirmation::compare(&password, &again);
            json!({"words": confirmation.words(), "can_submit": confirmation.can_submit()})
        }
        FormIn::Visibility { visible, api_key } => json!({"words": if api_key {
            words::api_key_visibility(visible)
        } else {
            words::password_visibility(visible)
        }}),
        FormIn::PasswordWait { too_many_tries } => json!({
            "words": if too_many_tries { "Too many password attempts. Try again after the countdown.".to_owned() } else { words::busy(0) }
        }),
        FormIn::SignIn { working, wait_s } => json!({
            "words": words::sign_in_button(working, wait_s),
            "slow_ms": words::SIGN_IN_SLOW_MS,
            "slow_words": words::SIGN_IN_SLOW,
        }),
        FormIn::Held => held_words(),
        FormIn::Offers { has } => offers(&has),
    }))
}

#[derive(Deserialize)]
struct CarriesIn {
    before_address: String,
    before_user: String,
    /// The music login handed over, as the machine wrote it (`Hand::Login`).
    music: MusicIn,
}

#[derive(Deserialize)]
struct MusicIn {
    address: String,
    name: String,
    salt: String,
    token: String,
    count: u64,
}

/// `client::carries_over`: whether the folder this phone had goes to the person this music login
/// was handed to (section 11). The one rule both apps apply.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusCarriesOver<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    use nexus_core::nexus::account::{MusicAddress, MusicLogin, MusicSalt, MusicToken, Name};
    call_private(env, input, |given: CarriesIn| {
        let music = &given.music;
        let login = (|| {
            Some(MusicLogin {
                address: MusicAddress::new(&music.address)?,
                name: Name::new(&music.name)?,
                salt: MusicSalt::new(&music.salt)?,
                token: MusicToken::from_hex(&music.token)?,
                count: music.count,
            })
        })();
        Ok(login.is_some_and(|login| nexus_core::nexus::client::carries_over(&given.before_address, &given.before_user, &login)))
    })
}

/// The part of the app-session scope a checked feature receipt can attest to.
#[derive(Deserialize)]
pub(crate) struct FeatureScope {
    backend: String,
    account: u64,
    restore: u64,
    life: u64,
}

impl FeatureScope {
    pub(crate) fn head(&self) -> RequestHead {
        RequestHead { speaks: SPEAKS, restore: self.restore }
    }

    pub(crate) fn owns_write_scope(&self, scope: nexus_core::nexus::write::Scope) -> bool {
        scope.account.get() == self.account
            && BackendId::from_hex(&self.backend) == Some(scope.backend)
            && scope.restore == self.restore
    }

    pub(crate) fn owns(&self, stamp: &Stamp) -> bool {
        stamp.account.get() == self.account
            && BackendId::from_hex(&self.backend) == Some(stamp.backend)
            && stamp.restore == self.restore
            && stamp.life == self.life
    }
}

#[cfg(test)]
mod connect_tests {
    use super::*;

    fn given() -> serde_json::Value {
        serde_json::json!({"now_ms": 1_000_000, "local_offset_minutes": 0, "random": "00".repeat(32)})
    }

    fn call(client: &mut Client, envelope: serde_json::Value) -> serde_json::Value {
        let text = serde_json::to_string(&envelope).unwrap();
        let mut parsed: serde_json::Value = serde_json::from_slice(&client.call_json(text.as_bytes())).unwrap();
        app_results_beside(client, &serde_json::from_str::<Peek>(&text).unwrap_or_default(), &mut parsed);
        parsed
    }

    #[test]
    fn only_an_unsent_call_is_marked_as_having_no_room() {
        let mut parsed = serde_json::json!({"do": [
            {"app_result":{"request":1,"result":AppResult::Unreachable}},
            {"app_result":{"request":2,"result":AppResult::NoRoom}}, {"other":{}}
        ]});
        assert_eq!(parsed["do"][1]["app_result"]["result"], "unreachable");
        mark_no_room(&mut parsed, |id| Some(if id == 2 { AppResult::NoRoom } else { AppResult::Unreachable }));
        assert_eq!(parsed["do"][0]["app_result"]["result"], "unreachable");
        assert_eq!(parsed["do"][1]["app_result"]["result"], "no_room");
    }

    /// P80 N1: a call core gives a result to is told with that result, and after the stop the
    /// results not yet taken are there to deliver; once taken, core forgets it. Nothing here
    /// decides a result: each is core's.
    #[test]
    fn an_app_calls_result_and_the_results_at_a_stop_are_cores() {
        let mut client = Client::default();
        let scope = serde_json::json!({"backend": "07".repeat(16), "account": 21, "restore": 1, "life": 1, "session": 9, "generation": 0});
        let posted = call(&mut client, serde_json::json!({"happened": {"event": {"app_post": {
            "request": 5, "scope": scope, "path": "/nexus/api/events/stats", "body": "{}"}}, "given": given()}}));
        let results: Vec<_> = posted["do"].as_array().into_iter().flatten().filter_map(|thing| thing.get("app_result")).collect();
        assert_eq!(results.len(), 1, "core answers a call it cannot take at once: {posted}");
        let asked = call(&mut client, serde_json::json!({"app_call": {"request": 5}}));
        assert_eq!(asked["result"], results[0]["result"], "the one result core gave, read back: {asked}");
        assert_eq!(asked["waiting"], false);
        let stopped = call(&mut client, serde_json::json!({"stop": {}}));
        assert_eq!(stopped["app_results"], serde_json::json!([{"request": 5, "result": results[0]["result"]}]));
        call(&mut client, serde_json::json!({"happened": {"event": {"app_taken": {"request": 5}}, "given": given()}}));
        assert_eq!(call(&mut client, serde_json::json!({"app_call": {"request": 5}}))["result"], serde_json::Value::Null, "taken: forgotten");
        assert_eq!(call(&mut client, serde_json::json!({"stop": {}}))["app_results"], serde_json::json!([]));
        // Any other envelope carries neither.
        let other = call(&mut client, serde_json::json!({"happened": {"event": {"wake": {}}, "given": given()}}));
        assert!(other.get("app_results").is_none() && other.get("result").is_none());
    }

    /// P40 item 2: what Connect shows comes from core's own function, words included.
    #[test]
    fn connect_shows_is_cores_answer_with_its_words() {
        assert_eq!(connect_json(Client::default().connect_shows(false)), serde_json::json!({"shows": "hidden"}), "nobody signed in");
        assert_eq!(connect_json(ConnectShows::Linking), serde_json::json!({"shows": "linking"}));
        for reason in [ConnectReason::Offline, ConnectReason::Connecting, ConnectReason::CantReach, ConnectReason::NoLinking, ConnectReason::TooOld] {
            let shown = connect_json(ConnectShows::Reason(reason));
            assert_eq!(shown["shows"], "reason");
            assert_eq!(shown["words"], reason.words(), "core's words, not the phone's");
            assert!(shown["reason"].as_str().is_some_and(|name| !name.is_empty()));
        }
        assert_eq!(connect_json(ConnectShows::Reason(ConnectReason::CantReach))["reason"], "cant_reach");
    }

    /// P74 R14: Settings' recap row is told core's `RecapRow::readable` and, accepted, the text
    /// read with Done (the body of core's `RECAP_TEXT`, as Windows shows it), beside the status
    /// core gave; nothing for another row than core holds, or with no status.
    #[test]
    fn the_recap_row_is_told_cores_readable_and_the_accepted_text() {
        let body = Notice::RECAP_TEXT.split_once("\n\n").unwrap().1;
        assert!(!body.is_empty());
        for row in [RecapRow::Checking, RecapRow::Offered, RecapRow::Accepted, RecapRow::Offline, RecapRow::Unreached, RecapRow::Stranger, RecapRow::TooOld] {
            let mut parsed = serde_json::json!({"recap_status": {"row": serde_json::to_value(row).unwrap(), "notice": null}});
            recap_row_shown(Some(row), &mut parsed);
            assert_eq!(parsed["recap_status"]["readable"], row.readable(), "{row:?}");
            let accepted = parsed["recap_status"].get("accepted_text");
            if row == RecapRow::Accepted {
                assert_eq!(accepted.and_then(|text| text.as_str()), Some(body), "accepted: core's text, so it can always be opened");
            } else {
                assert!(accepted.is_none(), "{row:?}: no accepted text");
            }
        }
        assert!(RecapRow::Offered.readable() && RecapRow::Accepted.readable() && !RecapRow::Unreached.readable());
        // Another row than core holds now: left as core gave it.
        let mut parsed = serde_json::json!({"recap_status": {"row": "offered"}});
        recap_row_shown(Some(RecapRow::Accepted), &mut parsed);
        assert_eq!(parsed, serde_json::json!({"recap_status": {"row": "offered"}}));
        // No status in this answer, or none in core: nothing added.
        let mut parsed = serde_json::json!({"recap_status": null});
        recap_row_shown(Some(RecapRow::Accepted), &mut parsed);
        assert_eq!(parsed, serde_json::json!({"recap_status": null}));
        let mut parsed = serde_json::json!({"recap_status": {"row": "accepted"}});
        recap_row_shown(None, &mut parsed);
        assert_eq!(parsed, serde_json::json!({"recap_status": {"row": "accepted"}}));
    }

    /// H1: the question's words are core's, each one there is for the app to show.
    #[test]
    fn the_held_question_is_told_in_cores_words() {
        use nexus_core::nexus::client::words;
        let shown = held_words();
        assert_eq!(shown["title"], words::HELD_TITLE);
        assert_eq!(shown["question"], words::HELD_QUESTION);
        assert_eq!(shown["meanwhile"], words::HELD_MEANWHILE);
        assert_eq!([&shown["later"], &shown["delete"], &shown["keep"]], ["Later", "Delete it again", "Keep it"]);
        assert_eq!(shown["stats"], words::HELD_STATS);
        let words = shown.as_object().unwrap();
        assert_eq!(words.len(), 10);
        assert!(words.values().all(|word| word.as_str().is_some_and(|word| !word.is_empty())));
        assert!(matches!(serde_json::from_str::<FormIn>(r#"{"kind":"held"}"#), Ok(FormIn::Held)));
    }

    /// Jams by core's word of today, not by one before it.
    #[test]
    fn a_server_offers_jams_by_cores_word() {
        let given = |words: &str| match serde_json::from_str(words) { Ok(FormIn::Offers { has }) => offers(&has), _ => panic!() };
        assert_eq!(given(r#"{"kind":"offers","has":["accounts","jams3"]}"#)["jams"], true);
        assert_eq!(given(r#"{"kind":"offers","has":["accounts","jams2","jams","live_1"]}"#)["jams"], false);
        assert_eq!(given(r#"{"kind":"offers","has":[]}"#)["jams"], false);
    }

    #[test]
    fn app_result_no_room_is_preserved_not_collapsed_to_unreachable() {
        // Core serializes AppResult::NoRoom as "unreachable" for legacy JSON callers;
        // phone snapshots (do, app_call, stop) must preserve "no_room".
        let mut parsed = serde_json::json!({
            "do": [{"app_result": {"request": 7, "result": AppResult::NoRoom}}]
        });
        let client = Client::default();
        let peek = Peek { stop: None, app_call: Some(AppCallPeek { request: 7 }) };
        app_results_beside(&client, &peek, &mut parsed);
        assert_eq!(app_result_json(AppResult::NoRoom), serde_json::json!("no_room"));
        assert_eq!(app_result_json(AppResult::Unreachable), serde_json::json!("unreachable"));
    }

    #[test]
    fn nexus_call_exposes_stats_lookback_and_handles_stats_write() {
        let number = test_insert_machine(Client::default());
        struct Guard(u64);
        impl Drop for Guard { fn drop(&mut self) { test_remove_machine(self.0); } }
        let _guard = Guard(number);

        let out = nexus_call_in(serde_json::from_value(serde_json::json!({
            "machine": number,
            "call": {"happened": {"event": {"wake": {}}, "given": given()}},
        })).unwrap()).unwrap();
        assert_eq!(out.get("stats_lookback_supported"), Some(&serde_json::json!(false)));

        // Unregistered stats_write must return allowed=false (never panic or fall into call_json).
        let denied = nexus_call_in(serde_json::from_value(serde_json::json!({
            "machine": number,
            "stats_write": {
                "request": 99, "ask": 100, "at_ms": 10,
                "owner": 1, "source": 1, "generation": 1, "call": 1, "attempt": 0, "now_ms": 10,
                "live": null
            }
        })).unwrap()).unwrap();
        assert_eq!(denied["allowed"], serde_json::json!(false));
    }
}
