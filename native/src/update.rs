//! The app's own updater (P41), as the shared core decides it: `nexus_core::update`.
//!
//! **Today: the offer, the checks and the download as one (`Offers`)**, the state machine
//! the Windows app runs, which names no repository and is the phone's as it stands. Each
//! updater holds one, under a number handed back (as a Lidarr connection holds its place,
//! `pages.rs`). Which releases count, which addresses may be fetched and which redirects
//! followed come with the core that takes a project (the phone's repository and its APK)
//! instead of the Windows constants: until the phone pins that core, the app has no updater
//! that checks (`update/Rules.kt`).
//!
//! An `Offer` cannot be made outside the core (its number is the core's own), so each one
//! the core hands back is kept here and Kotlin is given its place in that list: what Kotlin
//! hands back is that place, and the core is asked about the very offer it made.

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use nexus_core::update::{Answered, Downloaded, Offer, Offers, Version};
use serde::{Deserialize, Serialize};

use crate::call;

/// One updater's offers, and every offer the core has handed it (by place).
#[derive(Default)]
struct Held {
    offers: Offers,
    made: Vec<Offer>,
}

impl Held {
    /// The place of `offer` in the list, kept there the first time it is seen.
    fn place(&mut self, offer: Offer) -> usize {
        if let Some(at) = self.made.iter().position(|made| *made == offer) {
            return at;
        }
        self.made.push(offer);
        self.made.len() - 1
    }

    fn shown(&mut self, offer: Offer) -> OfferOut {
        OfferOut { id: self.place(offer), version: offer.version, beta: offer.beta }
    }

    fn offer(&self, id: usize) -> Result<Offer, String> {
        self.made.get(id).copied().ok_or_else(|| format!("No offer {id} was made by this updater."))
    }
}

static HELD: Mutex<Option<HashMap<u64, Held>>> = Mutex::new(None);
static NEXT: AtomicU64 = AtomicU64::new(1);

fn held<T>(id: u64, act: impl FnOnce(&mut Held) -> Result<T, String>) -> Result<T, String> {
    let mut all = HELD.lock().unwrap_or_else(|stuck| stuck.into_inner());
    let one = all.get_or_insert_with(HashMap::new).get_mut(&id).ok_or_else(|| format!("No updater {id} is open."))?;
    act(one)
}

/// An updater begins: its offers, under the number handed back.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_updateOpen<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |_: bool| {
        let id = NEXT.fetch_add(1, Ordering::SeqCst);
        HELD.lock().unwrap_or_else(|stuck| stuck.into_inner()).get_or_insert_with(HashMap::new).insert(id, Held::default());
        Ok(id)
    })
}

/// The updater is gone (a test's, or the process's at its end).
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_updateClose<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |id: u64| Ok(HELD.lock().unwrap_or_else(|stuck| stuck.into_inner()).get_or_insert_with(HashMap::new).remove(&id).is_some()))
}

/// One question to an updater's `Offers`, by name (`call`), with what that question takes.
#[derive(Deserialize)]
struct OffersIn {
    updater: u64,
    call: String,
    #[serde(default)]
    ticket: u64,
    /// `answered`: what the check found (its version and whether it is a beta), or nothing.
    #[serde(default)]
    found: Option<Found>,
    /// Whether the Beta channel is chosen: `channel_changed`, `allowed`, `start_download`,
    /// `download_done`.
    #[serde(default)]
    beta: bool,
    /// `allowed`, `download_done`: an offer's place, as handed out.
    #[serde(default)]
    offer: usize,
}

#[derive(Deserialize)]
struct Found {
    version: Version,
    beta: bool,
}

#[derive(Serialize, Clone, Copy)]
struct OfferOut {
    id: usize,
    version: Version,
    beta: bool,
}

/// Each question's answer in the field named for it; `offer` and `busy` always, as they
/// stand after it.
#[derive(Serialize, Default)]
struct OffersOut {
    #[serde(skip_serializing_if = "Option::is_none")]
    ticket: Option<u64>,
    /// `answered`: "stale", "offered" (with `offer` and `new`) or "latest".
    #[serde(skip_serializing_if = "Option::is_none")]
    answered: Option<&'static str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    new: Option<bool>,
    /// `channel_changed`: a beta on offer was taken back.
    #[serde(skip_serializing_if = "Option::is_none")]
    withdrew: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    allowed: Option<bool>,
    /// `start_download`: the offer to download, if one may start.
    #[serde(skip_serializing_if = "Option::is_none")]
    started: Option<Option<OfferOut>>,
    /// `download_done`: "install" or "superseded" (with `held_busy`).
    #[serde(skip_serializing_if = "Option::is_none")]
    downloaded: Option<&'static str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    held_busy: Option<bool>,
    offer: Option<OfferOut>,
    busy: bool,
}

/// `nexus_core::update::Offers`, asked one question.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_updateOffers<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |given: OffersIn| held(given.updater, |one| ask(one, &given)))
}

fn ask(one: &mut Held, given: &OffersIn) -> Result<OffersOut, String> {
    let mut out = OffersOut::default();
    match given.call.as_str() {
        "ticket" => out.ticket = Some(one.offers.ticket()),
        "answered" => match one.offers.answered(given.ticket, given.found.as_ref().map(|found| (found.version, found.beta))) {
            Answered::Stale => out.answered = Some("stale"),
            Answered::Latest => out.answered = Some("latest"),
            Answered::Offered { new, .. } => {
                out.answered = Some("offered");
                out.new = Some(new);
            }
        },
        "channel_changed" => out.withdrew = Some(one.offers.channel_changed(given.beta)),
        "allowed" => {
            let offer = one.offer(given.offer)?;
            out.allowed = Some(one.offers.allowed(offer, given.beta));
        }
        "start_download" => {
            let started = one.offers.start_download(given.beta);
            out.started = Some(started.map(|offer| one.shown(offer)));
        }
        "download_done" => {
            let offer = one.offer(given.offer)?;
            match one.offers.download_done(offer, given.beta) {
                Downloaded::Install => out.downloaded = Some("install"),
                Downloaded::Superseded { held_busy } => {
                    out.downloaded = Some("superseded");
                    out.held_busy = Some(held_busy);
                }
            }
        }
        "state" => {}
        other => return Err(format!("The updater has no question \"{other}\".")),
    }
    out.offer = one.offers.offer().map(|offer| one.shown(offer));
    out.busy = one.offers.busy();
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn asked(one: &mut Held, call: &str, edit: impl FnOnce(&mut OffersIn)) -> OffersOut {
        let mut given = OffersIn { updater: 0, call: call.into(), ticket: 0, found: None, beta: false, offer: 0 };
        edit(&mut given);
        ask(one, &given).unwrap()
    }

    #[test]
    fn an_offer_handed_back_by_its_place_is_the_one_the_core_made() {
        let mut one = Held::default();
        let ticket = asked(&mut one, "ticket", |_| {}).ticket.unwrap();
        let out = asked(&mut one, "answered", |g| { g.ticket = ticket; g.found = Some(Found { version: (0, 9, 1), beta: true }) });
        assert_eq!((out.answered, out.new, out.offer.map(|o| o.id)), (Some("offered"), Some(true), Some(0)));
        let started = asked(&mut one, "start_download", |g| g.beta = true).started.unwrap().unwrap();
        assert_eq!(started.id, 0);
        // Stable chosen during the download: the beta is taken back and never installed.
        assert_eq!(asked(&mut one, "channel_changed", |g| g.beta = false).withdrew, Some(true));
        let done = asked(&mut one, "download_done", |g| g.offer = 0);
        assert_eq!((done.downloaded, done.held_busy), (Some("superseded"), Some(false)));
        // The same version offered again is another offer, at another place.
        asked(&mut one, "channel_changed", |g| g.beta = true);
        let ticket = asked(&mut one, "ticket", |_| {}).ticket.unwrap();
        let again = asked(&mut one, "answered", |g| { g.ticket = ticket; g.found = Some(Found { version: (0, 9, 1), beta: true }) });
        assert_eq!(again.offer.map(|o| o.id), Some(1));
        assert_eq!(asked(&mut one, "allowed", |g| { g.offer = 0; g.beta = true }).allowed, Some(false));
        assert_eq!(asked(&mut one, "allowed", |g| { g.offer = 1; g.beta = true }).allowed, Some(true));
        assert!(ask(&mut one, &OffersIn { updater: 0, call: "allowed".into(), ticket: 0, found: None, beta: true, offer: 7 }).is_err());
    }
}
