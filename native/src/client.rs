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

use nexus_core::nexus::account::{RequestHead, Stamp};
use nexus_core::nexus::client::Client;
use nexus_core::nexus::proto::{BackendId, SPEAKS};

use crate::{call_private, link_ingress::{Inbox, Ingress}, link_phone::Phone};

struct Machine {
    client: Client,
    link: Option<LinkMachine>,
}

struct LinkMachine {
    inbox: Inbox,
    phone: OnceLock<Arc<Mutex<Phone>>>,
}

fn machines() -> &'static Mutex<HashMap<u64, Machine>> {
    static MACHINES: OnceLock<Mutex<HashMap<u64, Machine>>> = OnceLock::new();
    MACHINES.get_or_init(|| Mutex::new(HashMap::new()))
}

static NEXT: AtomicU64 = AtomicU64::new(1);

const REFUSED: &str = "The shared library was handed something it doesn't take.";

pub(crate) fn take_link_ingress(machine: u64) -> Result<VecDeque<Ingress>, ()> {
    machines().lock().map_err(|_| ())?.get_mut(&machine).ok_or(())?.link.as_mut().ok_or(())?.inbox.take()
}

pub(crate) fn link_phone(machine: u64) -> Option<Arc<Mutex<Phone>>> {
    Some(machines().lock().ok()?.get(&machine)?.link.as_ref()?.phone
        .get_or_init(|| Arc::new(Mutex::new(Phone::new()))).clone())
}

pub(crate) fn link_authorized(machine: u64, peer: nexus_core::link::device::LivePeer, now_ms: u64) -> bool {
    machines().lock().is_ok_and(|all| all.get(&machine).is_some_and(|machine|
        machine.client.line_has_peer(peer.line, peer.place, peer.device, now_ms)
    ))
}

#[derive(Deserialize)]
struct MachineIn {
    #[serde(default)]
    link: bool,
}

/// A new machine: its number.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusMachine<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: MachineIn| {
        let number = NEXT.fetch_add(1, Ordering::Relaxed);
        machines().lock().map_err(|_| REFUSED.to_string())?.insert(number, Machine { client: Client::default(), link: given.link.then(|| LinkMachine { inbox: Inbox::default(), phone: OnceLock::new() }) });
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
}

/// One call to the machine of that number, through `Client::call_json`: its answer as the core
/// wrote it (`{"generation":N,"do":[…]}`, or `{"error":"input"}`).
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusCall<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: CallIn| {
        let mut all = machines().lock().map_err(|_| REFUSED.to_string())?;
        if given.close {
            all.remove(&given.machine);
            return Ok(serde_json::json!({}));
        }
        let machine = all.get_mut(&given.machine).ok_or_else(|| "There is no such machine.".to_string())?;
        let call = given.call.ok_or(REFUSED)?;
        let answer = machine.client.call_json(call.get().as_bytes());
        let mut parsed = serde_json::from_slice::<serde_json::Value>(&answer).map_err(|_| REFUSED.to_string())?;
        parsed["stats_overview_supported"] = machine.client.stats_overview_supported().into();
        let wake_link = parsed["line"]["effects"].as_array().is_some_and(|effects|
            effects.iter().any(|effect| ["ready", "places", "dispatch", "delivery", "cancel"].iter().any(|key| effect.get(key).is_some()))
        ) && machine.link.as_mut().is_some_and(|link| link.inbox.mark(&answer));
        if wake_link {
            parsed["link_ready"] = true.into();
            if machine.link.as_ref().is_some_and(|link| link.inbox.pause_reader()) {
                parsed["link_pause_reader"] = true.into();
            }
        }
        Ok(parsed)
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
