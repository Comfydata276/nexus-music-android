//! **For the tests' stand-in for the Nexus server only**: the bodies a backend answers with, and
//! the status each goes with, written by the core's own types and encoder
//! (`nexus::account::encode`, `Reply::status`, `Hello::for_accounts`), so that what the phone's
//! tests are answered with is exactly what the real backend would send, never a copy of the
//! shapes written by hand in Kotlin.
//!
//! (In every build of the library, as `echo` and `stop` are, and called by nothing in the app:
//! the library is built once for every kind of build, so that the library that ships is the
//! library that was tested.)

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use serde::{Deserialize, Serialize};

use nexus_core::nexus::account::{
    self, AccountId, DeviceId, DeviceKind, DevicePage, Email, ForcedOut, MusicAddress, MusicLogin, MusicLoginResult, MusicSalt, MusicToken, Name,
    NotSignedIn, Notice, PasswordChanged, Person, Receipt, Refusal, Reply, Session, SessionId, SignInAnswer, SignOutNote, SignOutSecret, SignedIn,
    SignedOut, Stamp, StampTag,
};
use nexus_core::nexus::events;
use nexus_core::nexus::proto::{BackendId, Hello, SPEAKS, Version};

use crate::call_private;

#[derive(Deserialize)]
struct MusicIn {
    address: String,
    name: String,
    salt: String,
    token: String,
    count: u64,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct CustomRankIn {
    key: String,
    name: String,
    detail: String,
    album: String,
    starts: u64,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct CustomOverviewIn {
    starts: u64,
    first_ms: Option<u64>,
    unique_songs: u64,
    unique_artists: u64,
    heard_ms: u64,
    partial: bool,
    songs: Vec<CustomRankIn>,
    artists: Vec<CustomRankIn>,
    albums: Vec<CustomRankIn>,
    playlists: Vec<CustomRankIn>,
    genres: Vec<CustomRankIn>,
}

#[derive(Deserialize)]
struct StandInIn {
    /// "hello", "recap_notice", "recap_notice_accepted", "signed_in", "music_login", "devices", "signed_out", "forced_out",
    /// "password_changed", "session_ended", "wrong_login".
    kind: String,
    backend: String,
    #[serde(default)]
    email: String,
    #[serde(default)]
    name: String,
    #[serde(default)]
    session: String,
    #[serde(default)]
    device: u64,
    #[serde(default)]
    music: Option<MusicIn>,
    #[serde(default)]
    count: u64,
    #[serde(default = "first_life")]
    life: u64,
    #[serde(default)]
    change: Option<u64>,
    #[serde(default)]
    day: Option<String>,
    #[serde(default)]
    overview: Option<CustomOverviewIn>,
    /// Whose answer it is, for a test with more than one person.
    #[serde(default = "first_account")]
    account: u64,
    /// The events of an "events_taken".
    #[serde(default)]
    ids: Vec<String>,    /// A2: the account's recap recording in a "recap_state" ("accepted", "on", "off", "not_told").
    #[serde(default)]
    recording: String,
    #[serde(default)]
    in_comparisons: bool,
}

fn first_life() -> u64 { 1 }
fn first_account() -> u64 { ACCOUNT }

#[derive(Serialize)]
struct StandInOut {
    status: u16,
    body: Vec<u8>,
}

const BAD: &str = "The stand-in was asked for an answer the core can't write.";
const ACCOUNT: u64 = 7;
const SESSION_ID: u64 = 11;

fn receipt(given: &StandInIn, count: u64) -> Option<Receipt> {
    Some(Receipt {
        stamp: Stamp {
            backend: BackendId::from_hex(&given.backend)?,
            restore: 1,
            account: AccountId::new(given.account)?,
            life: given.life,
            change: given.change.unwrap_or(given.life),
            tag: StampTag::from_bytes([7; 32]),
        },
        music_login_count: count,
    })
}

fn music(given: &MusicIn) -> Option<MusicLogin> {
    Some(MusicLogin {
        address: MusicAddress::new(&given.address)?,
        name: Name::new(&given.name)?,
        salt: MusicSalt::new(&given.salt)?,
        token: MusicToken::from_hex(&given.token)?,
        count: given.count,
    })
}

/// A reply, written by the core's own encoder (which checks it as a reader would), with the
/// status the core gives its kind.
macro_rules! reply {
    ($reply:expr) => {{
        let reply = $reply.ok_or(BAD)?;
        let status = reply.status();
        Ok(StandInOut { status, body: account::encode(&reply).map_err(|_| BAD.to_string())?.bytes().to_vec() })
    }};
}

/// An answer of the backend's, for the tests' stand-in.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_nexusStandIn<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: StandInIn| {
        let count = given.music.as_ref().map(|music| music.count).unwrap_or(given.count);
        match given.kind.as_str() {
            "hello" | "hello_overview" | "hello_lookback" | "hello_recording_2" | "hello_recording_3" | "hello_recap" => {
                let version = Version::parse("0.2.0").ok_or(BAD)?;
                let backend = BackendId::from_hex(&given.backend).ok_or(BAD)?;
                let hello = match given.kind.as_str() {
                    "hello_overview" => Hello::new(version, backend, SPEAKS, &["accounts", events::stats::CAPABILITY]).ok_or(BAD)?,
                    "hello_lookback" => Hello::new(version, backend, SPEAKS, &["accounts", events::stats::CAPABILITY, events::lookback::CAPABILITY]).ok_or(BAD)?,
                    "hello_recording_2" => Hello::new(version, backend, SPEAKS, &["accounts", Notice::GENRES_CAPABILITY]).ok_or(BAD)?,
                    "hello_recording_3" => Hello::new(version, backend, SPEAKS, &["accounts", Notice::GENRES_CAPABILITY, Notice::RECORDING_CAPABILITY]).ok_or(BAD)?,
                    "hello_recap" => Hello::new(version, backend, SPEAKS, &["accounts", Notice::RECORDING_CAPABILITY, events::recap::CAPABILITY, events::recap::NOTICE_CAPABILITY]).ok_or(BAD)?,
                    _ => Hello::for_accounts(version, backend, SPEAKS),
                };
                Ok(StandInOut { status: 200, body: hello.to_json().into_bytes() })
            }
            "recap_notice" => reply!((|| Some(Reply::Done {
                result: events::recap::NoticeStatus { version: 0, account_full: false },
                receipt: receipt(&given, count)?,
            }))()),
            // The account accepted the notice (on any device): the version the notice is at.
            "recap_notice_accepted" => reply!((|| Some(Reply::Done {
                result: events::recap::NoticeStatus { version: events::recap::NOTICE_VERSION, account_full: false },
                receipt: receipt(&given, count)?,
            }))()),
            // A2: the account's recap recording, as the server answers a choice or a read of it.
            "recap_state" => reply!((|| {
                let recording = match given.recording.as_str() {
                    "accepted" => events::recap::Recording::Accepted,
                    "on" => events::recap::Recording::On,
                    "off" => events::recap::Recording::Off,
                    "not_told" => events::recap::Recording::NotTold,
                    _ => return None,
                };
                let version = if recording == events::recap::Recording::Accepted { events::recap::NOTICE_VERSION } else { 0 };
                Some(Reply::Done {
                    result: events::recap::RecapState { version, account_full: false, recording, in_comparisons: given.in_comparisons },
                    receipt: receipt(&given, count)?,
                })
            })()),
            // H1: what the account's listening history is now: held until the person answers, or open.
            "history_held" | "history_open" => reply!((|| Some(Reply::Done {
                result: events::held::Now {
                    history: if given.kind == "history_held" { events::held::History::Held } else { events::held::History::Open },
                },
                receipt: receipt(&given, count)?,
            }))()),
            // Every event of the batch is taken.
            "events_taken" => reply!((|| {
                let taken = given.ids.iter().map(|id| Some(events::Answered { id: events::EventId::from_hex(id)?, outcome: events::Outcome::Taken }));
                Some(Reply::Done { result: events::BatchAnswer::new(taken.collect::<Option<_>>()?).ok()?, receipt: receipt(&given, count)? })
            })()),
            // A2: every event of a recap-form upload taken.
            "recap_events_taken" => reply!((|| {
                let taken = given.ids.iter().map(|id| Some(events::Answered { id: events::EventId::from_hex(id)?, outcome: events::Outcome::Taken }));
                Some(Reply::Done {
                    result: events::recap::ResultOfUpload::Events { result: events::BatchAnswer::new(taken.collect::<Option<_>>()?).ok()? },
                    receipt: receipt(&given, count)?,
                })
            })()),
            "signed_in" => reply!((|| {
                let signed = SignedIn {
                    session: Session::from_hex(&given.session)?,
                    session_id: SessionId::new(SESSION_ID)?,
                    sign_out: SignOutNote { session: SessionId::new(SESSION_ID)?, secret: SignOutSecret::from_bytes([9; 32]) },
                    person: Person { id: AccountId::new(given.account)?, revision: 1, email: Email::new(&given.email)?, name: Name::new(&given.name)?, admin: false },
                    device: DeviceId::new(given.device.max(1))?,
                    restore: 1,
                    music: MusicLoginResult::Login(music(given.music.as_ref()?)?),
                    notice: Notice::new("This server records what you play.")?,
                };
                Some(Reply::<SignInAnswer>::Done { result: signed, receipt: receipt(&given, count)? })
            })()),
            "music_login" => reply!((|| Some(Reply::Done { result: MusicLoginResult::Login(music(given.music.as_ref()?)?), receipt: receipt(&given, count)? }))()),
            "devices" => reply!((|| {
                let me = account::Device {
                    id: DeviceId::new(given.device.max(1))?,
                    name: Name::new("Test phone")?,
                    kind: DeviceKind::Phone,
                    app_version: Version::parse("0.6.3")?,
                    last_seen_ms: 0,
                    session: SessionId::new(SESSION_ID),
                    this_device: true,
                };
                Some(Reply::Done { result: DevicePage::new(vec![me], false)?, receipt: receipt(&given, count)? })
            })()),
            "signed_out" => reply!((|| Some(Reply::Done { result: SignedOut {}, receipt: receipt(&given, count)? }))()),
            "forced_out" => reply!((|| Some(Reply::Done { result: ForcedOut { music_cut_off: false }, receipt: receipt(&given, count)? }))()),
            "password_backoff" => reply!(Some(Reply::<PasswordChanged>::Refused(
                Refusal::TooManyTries(account::Wait::new(12).ok_or(BAD)?),
            ))),
            "password_changed" => reply!((|| Some(Reply::Done { result: PasswordChanged {}, receipt: receipt(&given, count)? }))()),
            "overview" | "overview_empty" | "overview_genres" | "overview_custom" => reply!((|| {
                let mut result = if given.kind == "overview_custom" {
                    let custom = given.overview.as_ref()?;
                    let map_ranks = |rows: &[CustomRankIn]| rows.iter().map(|r| events::stats::Rank {
                        key: r.key.clone(),
                        name: r.name.clone(),
                        detail: r.detail.clone(),
                        album: r.album.clone(),
                        starts: r.starts,
                    }).collect();
                    events::stats::Overview {
                        starts: custom.starts,
                        first_ms: custom.first_ms,
                        unique_songs: custom.unique_songs,
                        unique_artists: custom.unique_artists,
                        heard_ms: custom.heard_ms,
                        partial: custom.partial,
                        songs: map_ranks(&custom.songs),
                        artists: map_ranks(&custom.artists),
                        albums: map_ranks(&custom.albums),
                        playlists: map_ranks(&custom.playlists),
                        genres: map_ranks(&custom.genres),
                    }
                } else if given.kind != "overview_empty" {
                    events::stats::Overview {
                        starts: 2, unique_songs: 2, unique_artists: 1, heard_ms: 76_000,
                        ..Default::default()
                    }
                } else { events::stats::Overview::default() };
                if given.kind == "overview_genres" {
                    result.genres.push(events::stats::Rank {
                        name: "Fixture genre".into(), starts: 2, key: String::new(), detail: String::new(), album: String::new(),
                    });
                }
                Some(Reply::Done { result, receipt: receipt(&given, count)? })
            })()),
            "lookback" | "lookback_first_heard" | "lookback_empty" => reply!((|| {
                use events::lookback::{CountRule, DayTotal, FirstPlay, LocalDate, Lookback, Rank};
                let rule = if given.kind == "lookback_first_heard" { CountRule::Heard30s } else { CountRule::AllStarts };
                let empty = given.kind == "lookback_empty";
                let date = given.day.as_deref().and_then(LocalDate::parse)
                    .unwrap_or_else(|| LocalDate::from_ymd(2026, 12, 20).unwrap());
                let starts = if empty { 0 } else { 4 };
                let mut by_hour = [0u64; 24];
                let mut by_hour_heard_ms = [0u64; 24];
                let mut by_weekday = [0u64; 7];
                let mut by_weekday_heard_ms = [0u64; 7];
                if !empty {
                    by_hour[7] = starts;
                    by_hour_heard_ms[7] = starts * 180_000;
                    by_weekday[6] = starts;
                    by_weekday_heard_ms[6] = starts * 180_000;
                }
                let result = Lookback {
                    first_ms: (!empty).then_some(1_796_074_920_000),
                    rule,
                    starts,
                    plays: starts,
                    heard_ms: starts * 180_000,
                    short_heard: 0,
                    unknown_heard: 0,
                    unreadable_rows_scanned: 0,
                    fallback_local_plays: 0,
                    estimated_offset_min: None,
                    unique_songs: if empty { 0 } else { 2 },
                    unique_artists: if empty { 0 } else { 1 },
                    unique_albums: if empty { 0 } else { 1 },
                    unique_playlists: if empty { 0 } else { 1 },
                    unique_genres: if empty { 0 } else { 1 },
                    songs: if empty { Vec::new() } else {
                        vec![Rank {
                            key: "song-1".into(), name: "Harbour Fog".into(), detail: "Lantern Crew".into(),
                            album: "Harbour Lights".into(), plays: 4, heard_ms: 720_000,
                        }]
                    },
                    artists: if empty { Vec::new() } else {
                        vec![Rank {
                            key: String::new(), name: "Lantern Crew".into(), detail: String::new(),
                            album: String::new(), plays: 4, heard_ms: 720_000,
                        }]
                    },
                    albums: if empty { Vec::new() } else {
                        vec![Rank {
                            key: String::new(), name: "Harbour Lights".into(), detail: "Lantern Crew".into(),
                            album: String::new(), plays: 4, heard_ms: 720_000,
                        }]
                    },
                    playlists: if empty { Vec::new() } else {
                        vec![Rank {
                            key: "pl-1".into(), name: "Night Drive".into(), detail: String::new(),
                            album: String::new(), plays: 4, heard_ms: 720_000,
                        }]
                    },
                    genres: if empty { Vec::new() } else {
                        vec![Rank {
                            key: String::new(), name: "Chamber Pop".into(), detail: String::new(),
                            album: String::new(), plays: 4, heard_ms: 720_000,
                        }]
                    },
                    first_play: (!empty).then(|| FirstPlay {
                        song_id: "song-1".into(), title: "Harbour Fog".into(), artist: "Lantern Crew".into(),
                        album: "Harbour Lights".into(), started_at_ms: 1_796_074_920_000,
                        local_date: date, local_hour: 7, local_minute: 42, local_estimated: false,
                    }),
                    days: if empty { Vec::new() } else { vec![DayTotal { date, plays: 4, heard_ms: 720_000 }] },
                    by_hour_plays: by_hour,
                    by_hour_heard_ms,
                    by_weekday_plays: by_weekday,
                    by_weekday_heard_ms,
                };
                Some(Reply::Done { result, receipt: receipt(&given, count)? })
            })()),
            "stats" => reply!((|| {
                let result = nexus_core::nexus::events::StatsPage {
                    starts: 0, recent: Vec::new(), next: None, account_revision: Some(1),
                };
                Some(Reply::Done { result, receipt: receipt(&given, count)? })
            })()),
            "granted" => reply!((|| Some(Reply::Done {
                result: account::GrantIssued { grant: account::GrantSecret::from_bytes([4; 32]) },
                receipt: receipt(&given, count)?,
            }))()),
            "requests_ready" | "requests_away" | "requests_unconfigured" | "requests_off" | "requests_denied" | "album_offer" | "batch_begun" | "batch_done" | "batch_lines" => {
                use nexus_core::nexus::requests::{Answer, Availability, Completed, JobId, Refusal};
                let result = match given.kind.as_str() {
                    "requests_ready" => Answer::Status { lidarr: Availability::Ready },
                    "requests_away" => Answer::Status { lidarr: Availability::Unavailable },
                    "requests_unconfigured" => Answer::Refused { reason: Refusal::LidarrNotSetUp },
                    "requests_off" => Answer::Refused { reason: Refusal::SwitchedOff },
                    "album_offer" => {
                        use nexus_core::nexus::requests::{AlbumView, Kind, MusicBrainzId, OfferName};
                        Answer::FoundAny { albums: vec![AlbumView {
                            album: OfferName(MusicBrainzId::new("5e1f0000-0000-4000-8000-000000000101").ok_or("invalid fixture album")?),
                            artist_id: MusicBrainzId::new("5e1f0000-0000-4000-8000-000000000001"),
                            title: "Orchard".into(), artist: "Finch".into(), year: "2024".into(),
                            cover: String::new(), requested: false, kind: Kind::Album, soundtrack: false,
                        }], next: None }
                    }
                    "batch_begun" => Answer::Begun { job: JobId(std::num::NonZeroU64::new(9).unwrap()) },
                    "batch_done" => Answer::Done { result: Completed::Batch },
                    "batch_lines" => Answer::BatchLines { lines: Vec::new(), next: None },
                    _ => Answer::Refused { reason: Refusal::NotAllowed },
                };
                reply!((|| Some(Reply::Done { result, receipt: receipt(&given, count)? }))())
            }
            // (P92) Working; the first line waiting for this phone's look-up; four lines the server
            // ended as not found; a resolve refused because the line had closed.
            "batch_working" | "batch_lines_open" | "batch_lines_ended" | "batch_late" | "requests_queue_empty" => {
                use nexus_core::nexus::requests::{Answer, BatchLineProgress, BatchLineView, Refusal};
                let lines = |count: u16, progress: BatchLineProgress| (0..count).map(|index| BatchLineView { index, placed: false, progress: progress.clone() }).collect();
                let result = match given.kind.as_str() {
                    "batch_working" => Answer::Working,
                    "batch_lines_open" => Answer::BatchLines { lines: lines(1, BatchLineProgress::NeedsResolution), next: None },
                    "batch_lines_ended" => Answer::BatchLines { lines: lines(4, BatchLineProgress::NotFound), next: None },
                    "requests_queue_empty" => Answer::Queue { items: Vec::new(), next: None },
                    _ => Answer::Refused { reason: Refusal::NotAllowed },
                };
                reply!((|| Some(Reply::Done { result, receipt: receipt(&given, count)? }))())
            }
            "session_ended" => reply!(Some(Reply::<SignedOut>::Refused(Refusal::NotSignedIn(NotSignedIn::SessionEnded)))),
            // What the server says to plays sent while it holds the history.
            "denied" => reply!(Some(Reply::<events::BatchAnswer>::Refused(Refusal::NotAllowed(account::NotAllowed::Denied)))),
            "wrong_login" => reply!(Some(Reply::<SignInAnswer>::Refused(Refusal::NotAllowed(account::NotAllowed::WrongLogin)))),
            _ => Err(BAD.to_string()),
        }
    })
}
