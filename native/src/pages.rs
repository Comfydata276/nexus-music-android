//! Request offers and library context, scoped to a Nexus endpoint.

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use nexus_core::asked::Asked;
use nexus_core::bulk;
use nexus_core::discover::{self, Kept};
use nexus_core::lidarr::{Offers, RequestLidarr};
use nexus_core::listenbrainz::ListenBrainz;
use nexus_core::musicbrainz::MusicBrainz;
use nexus_core::requests::{self, Library, Services, Snapshot, Stopped};
use serde::{Deserialize, Serialize};

use crate::requests::{Connection, Outcome, musicbrainz, outcome};
use crate::wire::{self, During, Host, Line, Whose};
use crate::{call, call_private};

/// What one connection to Lidarr has by it (see this file's own comment).
struct Place {
    /// What has been offered, **and the number of the connection it was offered under**
    /// (the app's own count: it moves whenever the address, the key or the sign-in
    /// changes). Whatever is done is done under a connection's number, and takes its
    /// offers by that number ([`Place::offers`]): so an operation's Lidarr and its offers
    /// are one connection's, whatever order things run in.
    offers: Mutex<(u64, Arc<Offers>)>,
    library: RwLock<Arc<Snapshot>>,
    singles: Arc<AtomicBool>,
    /// Where the way back from a change to Lidarr is written down, and what puts back what
    /// an earlier run left (see this file's own comment).
    job: bulk::Job,
}

// The shared request trait still takes a direct-job context. The server implementation
// owns its own job and never calls this desk.
struct ServerDesk {
    singles: Arc<AtomicBool>,
}

impl bulk::Desk for ServerDesk {
    fn keep(&self, _: Option<Vec<u8>>, _: bool) {}
    fn keep_checked(&self, _: Vec<u8>) -> bool { false }
    fn now(&self) -> i64 { 0 }
    fn singles(&self) -> bool { self.singles.load(Ordering::SeqCst) }
}

static PLACES: Mutex<Option<HashMap<u64, Arc<Place>>>> = Mutex::new(None);
static NEXT_PLACE: AtomicU64 = AtomicU64::new(1);

fn places<T>(act: impl FnOnce(&mut HashMap<u64, Arc<Place>>) -> T) -> T {
    act(PLACES.lock().unwrap_or_else(|stuck| stuck.into_inner()).get_or_insert_with(HashMap::new))
}

/// The place under this number. One that has been closed is an error: nothing is asked for
/// a connection that is over.
fn place(id: u64) -> Result<Arc<Place>, String> {
    places(|open| open.get(&id).cloned()).ok_or_else(|| "That Requests connection is no longer open.".to_string())
}

impl Place {
    fn library(&self) -> Arc<dyn Library> {
        self.library.read().unwrap_or_else(|stuck| stuck.into_inner()).clone()
    }

    fn singles(&self) -> bool {
        self.singles.load(Ordering::SeqCst)
    }

    /// What connection `connection` has been offered, held by whoever asks for as long as
    /// they are at it.
    ///
    /// - The connection the place is at: its offers.
    /// - A newer one: the place moves to it, and its offers start from nothing. What the
    ///   connection before was offered is let go of.
    /// - An older one (something that was begun, or was still waiting its turn, before the
    ///   connection changed): a set of its own, which nobody else will ever read. What the
    ///   old Lidarr offers it is nothing to the connection there is now.
    fn offers(&self, connection: u64) -> Arc<Offers> {
        let mut now = self.offers.lock().unwrap_or_else(|stuck| stuck.into_inner());
        if connection > now.0 {
            *now = (connection, Arc::new(Offers::new()));
        }
        if connection == now.0 { now.1.clone() } else { Arc::new(Offers::new()) }
    }

}

/// A connection begins: its place, under the number handed back.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_placeOpen<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |_: bool| {
        let id = NEXT_PLACE.fetch_add(1, Ordering::SeqCst);
        let singles = Arc::new(AtomicBool::new(true));
        let made = Place {
            offers: Mutex::new((0, Arc::new(Offers::new()))),
            library: RwLock::new(Arc::new(Snapshot::default())),
            singles: singles.clone(),
            job: bulk::Job::new(ServerDesk { singles }),
        };
        places(|open| open.insert(id, Arc::new(made)));
        Ok(id)
    })
}

/// The connection is over: what was offered while it lasted is forgotten.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_placeClose<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |id: u64| Ok(places(|open| open.remove(&id)).is_some()))
}

#[derive(Deserialize)]
struct LibraryIn {
    place: u64,
    library: Snapshot,
}

/// The phone's copy of the library, handed over whenever it changes.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_placeLibrary<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |given: LibraryIn| {
        *place(given.place)?.library.write().unwrap_or_else(|stuck| stuck.into_inner()) = Arc::new(given.library);
        Ok(true)
    })
}

#[derive(Deserialize)]
struct SinglesIn {
    place: u64,
    on: bool,
}

/// The "singles and EPs" setting, handed over whenever it changes.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_placeSingles<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |given: SinglesIn| {
        place(given.place)?.singles.store(given.on, Ordering::SeqCst);
        Ok(true)
    })
}

// ---- the services, for one operation --------------------------------------------------------------

/// Lidarr, MusicBrainz and ListenBrainz as one operation asks them: each through that
/// operation's own way out.
struct Asking<'a> {
    lidarr: Box<dyn RequestLidarr + 'a>,
    musicbrainz: MusicBrainz,
    listenbrainz: ListenBrainz,
}

impl<'a> Asking<'a> {
    fn of(connection: &'a Connection, operation: u64) -> Result<Self, String> {
        // (The public services too are asked as this account's doing: nothing they answer
        // can send a request on to its music server.)
        let (musicbrainz, listenbrainz) = Self::public(connection, operation);
        Ok(Asking { lidarr: connection.request_lidarr(operation)?, musicbrainz, listenbrainz })
    }

    fn services(&self) -> Services<'_> {
        Services { lidarr: self.lidarr.as_ref(), musicbrainz: &self.musicbrainz, listenbrainz: &self.listenbrainz }
    }

    /// MusicBrainz and ListenBrainz as an operation asks them, without its Lidarr.
    fn public(connection: &Connection, operation: u64) -> (MusicBrainz, ListenBrainz) {
        let home = connection.home.as_deref();
        let listenbrainz = || ListenBrainz::new(Host::new(Whose::Operation(operation), Line::ListenBrainz).at_home(home));
        (musicbrainz().over(Host::new(Whose::Operation(operation), Line::MusicBrainz).at_home(home), listenbrainz()), listenbrainz())
    }
}

fn asked_for(connection: &Connection, operation: u64, place: &Place) -> Vec<Asked> {
    crate::nexus_requests::asked_history(
        &crate::nexus_requests::backend(&connection.nexus, operation), place.library().as_ref(),
    ).unwrap_or_default()
}

/// What a page or an action came to: found, or stopped. (Why something couldn't be had is
/// inside what was found, as the library puts it there for showing.)
fn found<T>(result: Result<T, Stopped>) -> Outcome<T> {
    match result {
        Ok(value) => Outcome::Got { value },
        Err(Stopped) => Outcome::Stopped,
    }
}

#[derive(Deserialize)]
struct PageIn {
    operation: u64,
    lidarr: Connection,
    place: u64,
    /// What is searched for; or MusicBrainz's name for the artist or the album.
    what: String,
    /// What the artist's page calls them (for their most played songs only).
    #[serde(default)]
    name: String,
}

/// `requests::search_progressive`: songs, artists and albums beyond the library. What has been found so
/// far is handed up each time more of it is known (`CoreHttp.published`); all of it, with
/// what to offer if a lookup failed ([`Searched`]), is the answer.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_pageSearch<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: PageIn| {
        let _during = During::new(given.operation);
        let place = place(given.place)?;
        let operation = given.operation;
        // The search's own client, kept as itself: after the search, its last lasting
        // refusal says whether trying again could help.
        let lidarr = crate::nexus_requests::backend(&given.lidarr.nexus, operation);
        let (musicbrainz, listenbrainz) = Asking::public(&given.lidarr, operation);
        let services = Services { lidarr: &lidarr, musicbrainz: &musicbrainz, listenbrainz: &listenbrainz };
        // The library is a Rust snapshot. The independent history worker uses the same
        // operation number and wire's per-call JNI attachment, with its own transport state.
        let history = crate::nexus_requests::backend(&given.lidarr.nexus, operation);
        let asked = || crate::nexus_requests::asked_history_once(&history, place.library().as_ref()).ok();
        let found = requests::search_progressive(
            services, &|| place.library(), &place.offers(given.lidarr.connection), &|| place.singles(),
            &asked, Arc::new(move || wire::nexus_pause(operation, std::time::Duration::ZERO).is_ok()),
            &given.what, &mut |update| {
                if let Ok(bytes) = serde_json::to_vec(&update) {
                    wire::publish(operation, &bytes);
                }
            },
        );
        Ok(self::found(found.map(|update| SearchPage::finish(update, lidarr.last_refusal().or_else(|| history.last_refusal())))))
    })
}

#[derive(Serialize)]
struct SearchPage {
    outside: Searched,
    marks_ready: bool,
}

impl SearchPage {
    fn finish(update: requests::SearchUpdate, refusal: Option<nexus_core::nexus::requests::Refusal>) -> Self {
        let outside = Searched::of(update.outside, refusal);
        Self { marks_ready: update.marks_ready && !outside.off, outside }
    }
}

/// A finished search as the page shows it (Windows' `search_extras`): what was found, and,
/// when a lookup failed, whether "Try again" could help. A lasting refusal is said for what
/// it is, with nothing to try again; requests switched off or Lidarr not set up say what the
/// Requests page says (`off`), and the page checks requests again.
#[derive(Serialize)]
struct Searched {
    #[serde(flatten)]
    found: requests::Outside,
    retry: bool,
    off: bool,
}

impl Searched {
    fn of(mut found: requests::Outside, refusal: Option<nexus_core::nexus::requests::Refusal>) -> Self {
        use nexus_core::nexus::requests::{self as nexus, Refusal};
        match refusal.filter(|_| found.failed) {
            Some(Refusal::SwitchedOff | Refusal::LidarrNotSetUp) => {
                found.note = nexus::APP_DISABLED.into();
                Searched { found, retry: false, off: true }
            }
            Some(reason @ (Refusal::LidarrNoProfiles | Refusal::LidarrSinglesProfileNoNumber | Refusal::LidarrSoundtracksProfileNoNumber
                | Refusal::LidarrBehindSignIn | Refusal::LidarrSignInRejected | Refusal::LidarrKeyRefused | Refusal::LidarrUnrecognized
                | Refusal::Incompatible | Refusal::NotAllowed | Refusal::NotSignedIn | Refusal::StartAgain | Refusal::TooLarge)) => {
                // (Something was found all the same, MusicBrainz's songs say: it keeps the
                // partly-looked words. Trying again won't help either way.)
                if found.songs.is_empty() && found.artists.is_empty() && found.albums.is_empty() {
                    found.note = reason.app_sentence().into_owned();
                }
                Searched { found, retry: false, off: false }
            }
            _ => {
                let retry = found.failed;
                Searched { found, retry, off: false }
            }
        }
    }
}

/// `requests::artist`: an artist as the wider world knows them.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_pageArtist<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: PageIn| {
        let _during = During::new(given.operation);
        let place = place(given.place)?;
        let asking = match Asking::of(&given.lidarr, given.operation) {
            Ok(asking) => asking,
            Err(why) => return Ok(outcome(Err(why))),
        };
        Ok(found(requests::artist(asking.services(), &|| place.library(), &place.offers(given.lidarr.connection), &|| place.singles(), &given.what)))
    })
}

/// `requests::artist_popular`: the songs an artist is most played for that the library
/// doesn't have; no value if there are none.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_pageArtistPopular<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: PageIn| {
        let _during = During::new(given.operation);
        let place = place(given.place)?;
        let asking = match Asking::of(&given.lidarr, given.operation) {
            Ok(asking) => asking,
            Err(why) => return Ok(outcome(Err(why))),
        };
        // (None: said as one with no songs, which is what the screens are told.)
        let popular = requests::artist_popular(asking.services(), &|| place.library(), &place.offers(given.lidarr.connection), &|| place.singles(), &|| asked_for(&given.lidarr, given.operation, &place), &given.what, &given.name);
        Ok(found(popular.map(Option::unwrap_or_default)))
    })
}

/// `requests::album`: an album that isn't in the library.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_pageAlbum<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: PageIn| {
        let _during = During::new(given.operation);
        let place = place(given.place)?;
        let asking = match Asking::of(&given.lidarr, given.operation) {
            Ok(asking) => asking,
            Err(why) => return Ok(outcome(Err(why))),
        };
        Ok(found(requests::album(asking.services(), &place.offers(given.lidarr.connection), &given.what)))
    })
}

/// `requests::on_their_way`: what has arrived lately, and what Lidarr has still to get.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_pageOnTheirWay<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: PageIn| {
        let _during = During::new(given.operation);
        let place = place(given.place)?;
        let client = crate::nexus_requests::backend(&given.lidarr.nexus, given.operation);
        Ok(outcome(crate::nexus_requests::waiting(&client, place.library().as_ref(), |early| {
            if let Ok(bytes) = serde_json::to_vec(&early) {
                wire::publish(given.operation, &bytes);
            }
        })))
    })
}

// ---- asking for an album ---------------------------------------------------------------------------

#[derive(Deserialize)]
struct AskingIn {
    place: u64,
    /// The connection the album was offered under (the row that was pressed says).
    #[serde(default)]
    connection: u64,
    album: String,
    title: String,
    #[serde(default)]
    by: String,
    #[serde(default)]
    song: String,
    #[serde(default)]
    kind: String,
}

/// `requests::asking`: whether to ask, and how the question is put. Asks nobody.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_asking<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |given: AskingIn| Ok(requests::asking(&place(given.place)?.offers(given.connection), &given.album, &given.title, &given.by, &given.song, &given.kind)))
}

#[derive(Serialize)]
struct AlbumAnswer {
    follow: Option<nexus_core::nexus::requests::JobId>,
}

fn album_result(
    result: Result<Result<String, String>, Stopped>, accepted: Option<nexus_core::nexus::requests::JobId>,
) -> Outcome<AlbumAnswer> {
    use nexus_core::nexus::requests::RequestError;
    // The RequestLidarr trait passes failures as sentences. Compare only
    // against core's own pending answer for this confirmed job.
    if let Some(job) = accepted && (result.is_err() || matches!(&result, Ok(Err(why)) if *why == RequestError::StillWorking(job).to_string())) {
        return Outcome::Got { value: AlbumAnswer { follow: Some(job) } };
    }
    match result {
        Ok(result) => outcome(result.map(|_| AlbumAnswer { follow: None })),
        Err(Stopped) => Outcome::Stopped,
    }
}

/// Ask once. An accepted change whose wait was interrupted can be followed by number.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_request<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: PageIn| {
        let _during = During::new(given.operation);
        let place = place(given.place)?;
        let following = std::sync::OnceLock::new();
        let lidarr = crate::nexus_requests::tracking_backend(&given.lidarr.nexus, given.operation, Some(&following));
        let result = requests::request(&lidarr, &place.offers(given.lidarr.connection), &given.what, &place.job);
        Ok(album_result(result, following.get().copied()))
    })
}

/// `Lidarr::add_artist`: has Lidarr get everything by an artist (`what` is Lidarr's name
/// for them, a MusicBrainz id; `name` what they're called). Answers with how many of their
/// albums were newly asked for (none, for an artist new to Lidarr: it learns their albums
/// in its own time). One step of the way back at a time with every other change to an
/// artist's record, which is why it takes the place.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_addArtist<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: PageIn| {
        let _during = During::new(given.operation);
        let place = place(given.place)?;
        Ok(outcome(given.lidarr.request_lidarr(given.operation).and_then(|lidarr| lidarr.add_artist(&given.what, &given.name, &place.job))))
    })
}

#[derive(Deserialize)]
struct MarkedIn {
    place: u64,
    /// The connection it was asked for under: marked among that connection's offers only.
    #[serde(default)]
    connection: u64,
    album: String,
    requested: bool,
}

/// `Offers::mark`: an album has been asked for (or no longer is), so it is shown that way.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_marked<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |given: MarkedIn| {
        place(given.place)?.offers(given.connection).mark(&given.album, given.requested);
        Ok(true)
    })
}

#[derive(Deserialize)]
struct AddingIn {
    name: String,
    open: usize,
}

/// `requests::adding`: the question before Lidarr is set to keep track of an artist, its
/// heading and its text.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_adding<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |given: AddingIn| Ok(requests::adding(&given.name, given.open)))
}

#[derive(Deserialize)]
struct Played {
    artist_id: String,
    artist: String,
    plays: u32,
}

/// `discover::favourites`: the artists played most, favourite first, as the music server's
/// id for each and their name.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_discoverFavourites<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |songs: Vec<Played>| {
        let songs: Vec<nexus_core::model::Song> =
            songs.into_iter().map(|song| nexus_core::model::Song { artist_id: song.artist_id, artist: song.artist, play_count: song.plays, ..Default::default() }).collect();
        Ok(discover::favourites(&songs))
    })
}

#[derive(Deserialize)]
struct LookIn {
    operation: u64,
    lidarr: Connection,
    place: u64,
    /// For each favourite, in order: their name and who the music server says they are
    /// like, most alike first.
    similar: Vec<(String, Vec<String>)>,
    now: i64,
}

/// `discover::look`: suggestions looked for afresh. **Kept only if it is got**: a stopped
/// look is no answer.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_discoverLook<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: LookIn| {
        let _during = During::new(given.operation);
        let place = place(given.place)?;
        let lidarr = match given.lidarr.request_lidarr(given.operation) {
            Ok(lidarr) => lidarr,
            Err(why) => return Ok(outcome(Err(why))),
        };
        let library = place.library();
        Ok(found(discover::look(lidarr.as_ref(), &given.similar, library.as_ref(), given.now)))
    })
}

#[derive(Deserialize)]
struct KeptIn {
    place: u64,
    kept: Kept,
    #[serde(default)]
    now: i64,
    /// An artist to stop suggesting, if that is what is asked.
    #[serde(default)]
    forget: String,
}

/// What is to be shown of the suggestions that are kept, and whether they will still do.
#[derive(Serialize)]
struct Suggested {
    /// `Kept::fresh`: they will do; if not, it is time to look again.
    fresh: bool,
    /// `Kept::shown`: what is kept, less anyone the library has gained since.
    shown: Vec<discover::Suggestion>,
    /// What is kept, after `forget` if one was asked: to be kept again if `changed`.
    kept: Kept,
    changed: bool,
}

/// The suggestions that are kept, read as the library reads them.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_discoverKept<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call(env, input, |given: KeptIn| {
        let mut kept = given.kept;
        let changed = !given.forget.is_empty() && kept.forget(&given.forget);
        let have = place(given.place)?.library().artist_names();
        Ok(Suggested { fresh: kept.fresh(given.now), shown: kept.clone().shown(&have), kept, changed })
    })
}

#[cfg(test)]
mod tests {
    use super::Searched;
    use nexus_core::nexus::requests::{self as nexus, Refusal};
    use nexus_core::requests::{COULD_NOT_LOOK, Outside, PARTLY_LOOKED};

    fn failed(note: &str) -> Outside {
        Outside { note: note.into(), failed: true, ..Default::default() }
    }

    #[test]
    fn p104_only_an_accepted_unfinished_album_carries_a_job_to_follow() {
        use nexus_core::nexus::requests::{JobId, RequestError};
        use super::{album_result, Outcome, Stopped};
        let job = JobId(17.try_into().unwrap());
        for result in [Err(Stopped), Ok(Err(RequestError::StillWorking(job).to_string()))] {
            let Outcome::Got { value } = album_result(result, Some(job)) else { panic!("lost job") };
            assert_eq!(value.follow, Some(job));
        }
        assert!(matches!(album_result(Err(Stopped), None), Outcome::Stopped));
        assert!(matches!(album_result(Ok(Err("refused".into())), Some(job)), Outcome::Failed { .. }));
        let Outcome::Got { value } = album_result(Ok(Ok("band".into())), Some(job)) else { panic!("lost answer") };
        assert_eq!(value.follow, None);
    }

    #[test]
    fn p104_history_readiness_is_explicit_and_a_lasting_refusal_never_enables_actions() {
        use nexus_core::requests::SearchUpdate;
        let page = |marks_ready, refusal| {
            let update = SearchUpdate { outside: failed(COULD_NOT_LOOK), marks_ready };
            serde_json::to_value(super::SearchPage::finish(update, refusal)).unwrap()
        };
        let missing = page(false, None);
        assert_eq!(missing["marks_ready"], false);
        assert_eq!(missing["outside"]["retry"], true);
        assert_eq!(page(true, None)["marks_ready"], true);
        for refusal in [Refusal::SwitchedOff, Refusal::LidarrNotSetUp] {
            let off = page(true, Some(refusal));
            assert_eq!(off["marks_ready"], false);
            assert_eq!(off["outside"]["off"], true);
            assert_eq!(off["outside"]["retry"], false);
        }
    }

    #[test]
    fn a_failed_search_offers_to_try_again_unless_the_refusal_lasts() {
        // Failed or ran out of time (busy, Lidarr slow or down): try again.
        for refusal in [None, Some(Refusal::LidarrUnavailable)] {
            let searched = Searched::of(failed(COULD_NOT_LOOK), refusal);
            assert!(searched.retry && !searched.off);
            assert_eq!(searched.found.note, COULD_NOT_LOOK);
        }
        let partly = Searched::of(failed(PARTLY_LOOKED), None);
        assert!(partly.retry);
        assert_eq!(partly.found.note, PARTLY_LOOKED);
        // Switched off, or Lidarr not set up: the Requests page's words, nothing to try again.
        for refusal in [Refusal::SwitchedOff, Refusal::LidarrNotSetUp] {
            let searched = Searched::of(failed(COULD_NOT_LOOK), Some(refusal));
            assert!(!searched.retry && searched.off);
            assert_eq!(searched.found.note, nexus::APP_DISABLED);
        }
        // A refusal that trying again won't change: said in core's words, nothing to try again.
        let key = Searched::of(failed(COULD_NOT_LOOK), Some(Refusal::LidarrKeyRefused));
        assert!(!key.retry && !key.off);
        assert_eq!(key.found.note, Refusal::LidarrKeyRefused.app_sentence());
        // Words the server turns down are said as they are, with nothing to try again.
        let words = Searched::of(Outside { note: nexus::SEARCH_WORDS_REFUSED.into(), ..Default::default() }, None);
        assert!(!words.retry && !words.off);
        assert_eq!(words.found.note, nexus::SEARCH_WORDS_REFUSED);
        // A lasting refusal with something found all the same: the partly-looked words stay
        // over what was found; nothing to try again.
        let mut some = failed(PARTLY_LOOKED);
        some.albums.push(Default::default());
        let some = Searched::of(some, Some(Refusal::LidarrKeyRefused));
        assert!(!some.retry);
        assert_eq!(some.found.note, PARTLY_LOOKED);
        // Too much to show: said so; trying again won't change it.
        let large = Searched::of(failed(COULD_NOT_LOOK), Some(Refusal::TooLarge));
        assert!(!large.retry);
        assert_eq!(large.found.note, Refusal::TooLarge.app_sentence());
        // A search that ran its course is as it was, whatever was refused earlier.
        let whole = Searched::of(Outside { note: "Nothing else was found beyond your library.".into(), ..Default::default() }, Some(Refusal::SwitchedOff));
        assert!(!whole.retry && !whole.off);
        assert_eq!(whole.found.note, "Nothing else was found beyond your library.");
    }

    #[test]
    fn the_answer_carries_what_was_found_and_whether_to_try_again() {
        let value = serde_json::to_value(Searched::of(failed(PARTLY_LOOKED), None)).unwrap();
        assert_eq!(value["note"], PARTLY_LOOKED);
        assert_eq!(value["failed"], true);
        assert_eq!(value["retry"], true);
        assert_eq!(value["off"], false);
    }
}
