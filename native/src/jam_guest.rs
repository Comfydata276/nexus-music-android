//! The Jam this person joins, on somebody else's PC and maybe on somebody else's server: where
//! the rules (`nexus_core::nexus::jam::joined`, one machine for both apps) are kept, and how what
//! happens crosses to them and what they show crosses back. Nothing is decided here, nothing is
//! kept on disk, and nothing of it is written to a log.
//!
//! **One desk for each account that has been signed in**, by a number that only rises: when
//! another account's is made the last one's is gone, and what a line of that one still says is
//! said to nobody. Kotlin's side (`jam/JamDesk.kt`) makes every call, one at a time; it carries
//! out each `Do` in order, and calls `tick` when the answer says it is due.
//!
//! The clock is `SystemClock.elapsedRealtime()`, which counts the time asleep: a Clear and a Play
//! now are held to half a minute by it.
//!
//! Links, names, titles and proofs all pass here: every call is `call_private`. What crosses is
//! taken apart field by field, so that a field core gains is one this file will not compile without.

use std::collections::HashMap;
use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use serde::Deserialize;
use serde_json::{Value, json};

use nexus_core::nexus::jam::app::Repeat;
use nexus_core::nexus::jam::ids::{Handle, LIVE, Link, Pixels, SongId};
use nexus_core::nexus::jam::joined::aims::{Aims, OwnMusic};
use nexus_core::nexus::jam::joined::shown::*;
use nexus_core::nexus::jam::joined::{Do, Heard, Joined, words};
use nexus_core::nexus::jam::limits::GUEST_VIEW_MAX;

use crate::call_private;

struct Desk {
    rules: Joined,
    /// What the own player's sound means (`Aims::own_music`), asked after every turn.
    aims: Aims,
    /// Whether the own player sounds, as Kotlin said last.
    sounds: bool,
    /// The last handed over.
    shown: Option<Shown>,
}

#[derive(Default)]
struct Desks {
    /// The number of the last one made.
    last: u64,
    there: HashMap<u64, Desk>,
}

fn desks() -> MutexGuard<'static, Desks> {
    static DESKS: OnceLock<Mutex<Desks>> = OnceLock::new();
    DESKS.get_or_init(Default::default).lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

// ----- What comes in -------------------------------------------------------------------------

/// Another account is signed in, or the first, or nobody.
#[derive(Deserialize)]
struct Account {
    /// Its name, never its email address. None: nobody's, and there is no desk.
    name: Option<String>,
    /// The desk of the last one, which goes.
    before: Option<u64>,
    /// Whether this phone's own player sounds.
    sounds: bool,
}

#[derive(Deserialize)]
struct Turn {
    turn: u64,
    /// When it happened, not when it got here.
    now: u64,
    what: What,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum What {
    Press { press: Pressed },
    Line { line: u64, heard: Said },
    Sight { seen: bool },
    Network { up: bool },
    Sounds { on: bool },
    /// Out at once: another account, or nobody, is next.
    Part,
    Tick,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum Said {
    Opened,
    Refused { status: u16 },
    /// Empty: what came was no text, or too long.
    Message { text: String },
    Closed,
}

/// Kotlin's `Press`, as it writes it.
#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum Pressed {
    Join { link: String, name: String },
    Leave,
    Dismiss,
    Play,
    Pause,
    Skip,
    Back,
    Seek { song: String, to_ms: u64 },
    Shuffle { on: bool },
    /// `playback.Repeat`'s numbers.
    Repeat { mode: u8 },
    Jump { entry: String },
    Move { entry: String, after: Option<String> },
    Remove { entry: String },
    TakeBack { entry: String },
    Clear,
    Type { text: String },
    Search,
    SearchAgain,
    Choose { handle: String },
    Add { handle: String, at: At },
    Own { title: String, artist: String, at: At },
}

#[derive(Deserialize, Clone, Copy)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
enum At {
    Later,
    Next,
    Now,
}

impl From<At> for When {
    fn from(at: At) -> Self {
        match at {
            At::Later => Self::Later,
            At::Next => Self::Next,
            At::Now => Self::Now,
        }
    }
}

impl Pressed {
    /// None: an id that is none, which no screen of the app can hand over.
    fn press(self) -> Option<Press> {
        Some(match self {
            Self::Join { link, name } => Press::Join { link, name },
            Self::Leave => Press::Leave,
            Self::Dismiss => Press::Dismiss,
            Self::Play => Press::Play,
            Self::Pause => Press::Pause,
            Self::Skip => Press::Skip,
            Self::Back => Press::Back,
            Self::Seek { song, to_ms } => Press::Seek { song: SongId::from_hex(&song)?, to_ms },
            Self::Shuffle { on } => Press::Shuffle(on),
            Self::Repeat { mode } => Press::Repeat(REPEATS.into_iter().find(|it| repeat(*it) == mode)?),
            Self::Jump { entry } => Press::Jump(SongId::from_hex(&entry)?),
            Self::Move { entry, after } => Press::Move {
                entry: SongId::from_hex(&entry)?,
                after: match after {
                    Some(after) => Some(SongId::from_hex(&after)?),
                    None => None,
                },
            },
            Self::Remove { entry } => Press::Remove(SongId::from_hex(&entry)?),
            Self::TakeBack { entry } => Press::TakeBack(SongId::from_hex(&entry)?),
            Self::Clear => Press::Clear,
            Self::Type { text } => Press::Type(text),
            Self::Search => Press::Search,
            Self::SearchAgain => Press::SearchAgain,
            Self::Choose { handle } => Press::Choose(Handle::from_hex(&handle)?),
            Self::Add { handle, at } => Press::Add(Handle::from_hex(&handle)?, at.into()),
            Self::Own { title, artist, at } => Press::Own { title, artist, when: at.into() },
        })
    }
}

const REPEATS: [Repeat; 3] = [Repeat::Off, Repeat::All, Repeat::One];

/// `playback.Repeat`'s numbers.
fn repeat(it: Repeat) -> u8 {
    match it {
        Repeat::Off => 0,
        Repeat::All => 1,
        Repeat::One => 2,
    }
}

// ----- What goes out: Kotlin's `Shown`, by the names it has there -----------------------------

fn shown_out(shown: &Shown, same_picture: bool) -> Value {
    let Shown { stage, door, jam, ended, message } = shown;
    let Door { link, name, link_wrong, name_wrong, wrong, browser } = door;
    json!({
        "stage": match stage {
            Stage::Door => "DOOR",
            Stage::Joining => "JOINING",
            Stage::In => "IN",
            Stage::Over => "OVER",
        },
        "door": { "link": link, "name": name, "link_wrong": link_wrong, "name_wrong": name_wrong, "wrong": wrong, "browser": browser },
        "jam": jam.as_ref().map(|jam| jam_out(jam, same_picture)),
        "ended": ended.as_ref().map(|Ended { why, words, again, browser }| json!({ "why": end(*why), "words": words, "again": again, "browser": browser })),
        "message": message.as_ref().map(|Message { n, words }| json!({ "n": n, "words": words })),
    })
}

fn end(why: End) -> &'static str {
    match why {
        End::Left => "LEFT",
        End::Ended => "ENDED",
        End::LinkReplaced => "LINK_REPLACED",
        End::EndedOrReplaced => "ENDED_OR_REPLACED",
        End::Removed => "REMOVED",
        End::PlaceGone => "PLACE_GONE",
        End::Lost => "LOST",
        End::Unreadable => "UNREADABLE",
    }
}

fn jam_out(jam: &Jam, same_picture: bool) -> Value {
    let Jam { strip, line, steering, rule, me, people, song, instead, controls, queue, more, later, working, room, find, own } = jam;
    json!({
        "strip": strip,
        "line": match line {
            Line::Steady => "STEADY",
            Line::Reconnecting => "RECONNECTING",
            Line::HostAway => "HOST_AWAY",
        },
        "steering": steering,
        "rule": rule,
        "me": name(me),
        "people": people.iter().map(|person| match person {
            Person::Host => json!({ "kind": "host" }),
            Person::You(it) => json!({ "kind": "you", "name": name(it) }),
            Person::Guest(it) => json!({ "kind": "guest", "name": name(it) }),
        }).collect::<Vec<_>>(),
        "song": song.as_ref().map(|song| song_out(song, same_picture)),
        "instead": instead,
        "controls": controls_out(controls),
        "queue": queue.iter().map(row).collect::<Vec<_>>(),
        "more": more,
        "later": later.iter().map(row).collect::<Vec<_>>(),
        "working": working,
        "room": room,
        "find": find_out(find),
        "own": own.map(|Own { n, is }| json!({ "n": n, "looked": match is {
            Looked::Looking => "LOOKING",
            Looked::Settled => "SETTLED",
            Looked::OpenFind => "OPEN_FIND",
        } })),
    })
}

fn name(it: &Name) -> Value {
    let Name { start, number } = it;
    json!({ "start": start, "number": number })
}

fn by(it: &Option<By>) -> Value {
    match it {
        None => Value::Null,
        Some(By::You) => json!({ "kind": "you" }),
        Some(By::Gone) => json!({ "kind": "gone" }),
        Some(By::Guest(it)) => json!({ "kind": "guest", "name": name(it) }),
    }
}

/// `same_picture`: it is the one last handed over, and is not handed over again.
fn song_out(it: &Song, same_picture: bool) -> Value {
    let Song { song, title, artist, by: whose, duration_ms, position, picture } = it;
    let Position { ms, at, runs } = position;
    let rgb = picture.as_deref().filter(|_| !same_picture).and_then(|rgb| <&[u8; Pixels::BYTES]>::try_from(rgb).ok());
    json!({
        "song": song.to_hex(),
        "title": title,
        "artist": artist,
        "by": by(whose),
        "duration_ms": duration_ms,
        "position": { "ms": ms, "at": at, "runs": runs },
        // (In base64, as it came over the line.)
        "picture": rgb.map(Pixels::new),
    })
}

fn can(it: Can) -> &'static str {
    match it {
        Can::Hidden => "HIDDEN",
        Can::Grey => "GREY",
        Can::Yes => "YES",
    }
}

fn controls_out(controls: &Controls) -> Value {
    let Controls { play_pause, sounding, skip, back, seek, shuffle, shuffle_on, repeat: may_repeat, repeat_is, clear, rows, add, next } = *controls;
    json!({
        "play_pause": can(play_pause), "sounding": sounding, "skip": can(skip), "back": can(back), "seek": can(seek),
        "shuffle": can(shuffle), "shuffle_on": shuffle_on, "repeat": can(may_repeat), "repeat_is": repeat(repeat_is),
        "clear": can(clear), "rows": can(rows), "add": can(add), "next": can(next),
    })
}

fn row(it: &Row) -> Value {
    let Row { entry, title, artist, by: whose, take_back, going } = it;
    json!({ "entry": entry.to_hex(), "title": title, "artist": artist, "by": by(whose), "take_back": can(*take_back), "going": going })
}

fn find_out(find: &Find) -> Value {
    let Find { text, set, note, again, results } = find;
    json!({
        "text": text, "set": set, "note": note, "again": again,
        "results": results.iter().map(|Found { handle, title, artist, stands }| json!({
            "handle": handle.to_hex(), "title": title, "artist": artist,
            "stands": match stands {
                Stands::Ready => "READY",
                Stands::Adding => "ADDING",
                Stands::Added => "ADDED",
            },
        })).collect::<Vec<_>>(),
    })
}

fn do_out(what: Do) -> Value {
    match what {
        // (`most`: the longest message, in bytes, that is read to its end.)
        Do::Open { line, link } => json!({ "kind": "open", "line": line, "origin": link.origin(), "address": format!("{}{LIVE}", link.text()), "most": GUEST_VIEW_MAX }),
        Do::Send { line, text } => json!({ "kind": "send", "line": line, "text": text }),
        Do::Close { line } => json!({ "kind": "close", "line": line }),
    }
}

fn picture(shown: &Shown) -> Option<&Arc<[u8]>> {
    shown.jam.as_ref()?.song.as_ref()?.picture.as_ref()
}

impl Desk {
    fn new(account: &str, sounds: bool) -> Self {
        let mut rules = Joined::new(|bytes| getrandom::fill(bytes).is_ok());
        rules.account(account);
        Self { rules, aims: Aims::default(), sounds, shown: None }
    }

    /// What is to be done, when to come back, and what is shown now if that has changed.
    /// `pause`: the own player is to be paused, by the app and not by a press.
    fn answer(&mut self, turn: u64, mut todo: Vec<Do>, now: u64) -> Value {
        let mut shown = self.rules.shown();
        let own = self.aims.own_music(shown.stage == Stage::In, self.sounds);
        if matches!(own, Some(OwnMusic::Leave)) {
            todo.extend(self.rules.press(Press::Leave, now));
            shown = self.rules.shown();
        }
        let pause = matches!(own, Some(OwnMusic::Pause));
        let (shown, same_picture) = self.hand_over(shown);
        json!({ "turn": turn, "todo": todo.into_iter().map(do_out).collect::<Vec<_>>(), "due": self.rules.due(), "shown": shown, "same_picture": same_picture, "pause": pause })
    }

    /// Nothing, if it is what was handed over last; and whether its picture is, whichever copy.
    fn hand_over(&mut self, now: Shown) -> (Option<Value>, bool) {
        if self.shown.as_ref() == Some(&now) {
            return (None, false);
        }
        let same_picture = picture(&now).is_some() && self.shown.as_ref().and_then(picture) == picture(&now);
        let out = shown_out(&now, same_picture);
        self.shown = Some(now);
        (Some(out), same_picture)
    }

    fn take(&mut self, what: What, now: u64) -> Vec<Do> {
        match what {
            What::Press { press } => press.press().map(|press| self.rules.press(press, now)).unwrap_or_default(),
            What::Line { line, heard } => self.rules.line(line, match &heard {
                Said::Opened => Heard::Opened,
                Said::Refused { status } => Heard::Refused(*status),
                Said::Message { text } => Heard::Message(text.as_bytes()),
                Said::Closed => Heard::Closed,
            }, now),
            What::Sight { seen } => self.rules.sight(seen, now),
            What::Network { up } => self.rules.network(up, now),
            What::Sounds { on } => {
                self.sounds = on;
                Vec::new()
            }
            What::Part => self.rules.part(now),
            What::Tick => self.rules.tick(now),
        }
    }
}

fn account(given: &Account) -> Value {
    let mut desks = desks();
    if let Some(before) = given.before {
        desks.there.remove(&before);
    }
    let Some(name) = &given.name else { return nobody(0) };
    desks.last += 1;
    let turn = desks.last;
    desks.there.entry(turn).or_insert_with(|| Desk::new(name, given.sounds)).answer(turn, Vec::new(), 0)
}

fn nobody(turn: u64) -> Value {
    json!({ "turn": turn, "todo": [], "due": null, "shown": null, "same_picture": false, "pause": false })
}

fn turn(given: Turn) -> Value {
    let Turn { turn, now, what } = given;
    match desks().there.get_mut(&turn) {
        Some(desk) => {
            let todo = desk.take(what, now);
            desk.answer(turn, todo, now)
        }
        // Another account's by now.
        None => nobody(turn),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_jamAccount<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: Account| Ok(account(&given)))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_jamTurn<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |given: Turn| Ok(turn(given)))
}

/// Every word a screen paints for itself, by the name core has for it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_jamWords<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |_: Value| Ok(words::FIXED.iter().copied().collect::<HashMap<_, _>>()))
}

/// As much of a shared text as the Join page is given when no link could be told in it.
const SHARED: usize = 2_000;

/// What another app shares is often a title and then the address. Its one Jam link, or as much of it
/// as a box can take: Join then says what is wrong with it.
fn link_in(text: &str) -> String {
    let mut links = text.split_whitespace().filter_map(Link::parse).map(|link| link.text());
    match links.next() {
        Some(link) if links.all(|other| other == link) => link,
        _ => text.trim().chars().take(SHARED).collect(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_medianexus_music_core_Core_jamLink<'l>(env: JNIEnv<'l>, _: JClass<'l>, input: JByteArray<'l>) -> jbyteArray {
    call_private(env, input, |text: String| Ok(link_in(&text)))
}

#[cfg(test)]
mod tests {
    use super::*;

    const LINK: &str = "https://jam.example.test/jam/0123456789abcdef0123456789abcdef0123456789abcdef";

    /// The two files the Kotlin side is held to as well (`jam/JamBridgeTest.kt`): what core shows,
    /// as Kotlin reads it, and what Kotlin presses, as core takes it.
    const SHOWN: &str = include_str!("../../app/src/test/resources/jam/shown.json");
    const PRESSES: &str = include_str!("../../app/src/test/resources/jam/presses.json");

    fn id(n: u8) -> SongId {
        SongId::from_bytes([n; 16])
    }

    fn handle(n: u8) -> Handle {
        Handle::from_bytes([n; 16])
    }

    fn called(start: &str, number: &str) -> Name {
        Name { start: start.into(), number: number.into() }
    }

    fn full() -> Jam {
        Jam {
            strip: "In a Jam · 4 people here".into(),
            line: Line::Steady,
            steering: true,
            rule: "You can choose what plays.".into(),
            me: called("Ash", ""),
            people: vec![Person::Host, Person::You(called("Ash", "")), Person::Guest(called("Sam", " (2)"))],
            song: Some(Song {
                song: id(1), title: "Title".into(), artist: "Artist".into(), by: Some(By::Guest(called("Sam", " (2)"))), duration_ms: 200_000,
                position: Position { ms: 61_000, at: 9_000_000_000, runs: true }, picture: Some((0..Pixels::BYTES).map(|at| (at % 251) as u8).collect()),
            }),
            instead: "instead".into(),
            controls: Controls {
                play_pause: Can::Yes, sounding: true, skip: Can::Grey, back: Can::Yes, seek: Can::Hidden, shuffle: Can::Grey, shuffle_on: true, repeat: Can::Yes, repeat_is: Repeat::One,
                clear: Can::Hidden, rows: Can::Yes, add: Can::Grey, next: Can::Hidden,
            },
            queue: vec![
                Row { entry: id(2), title: "Two".into(), artist: "B".into(), by: None, take_back: Can::Hidden, going: false },
                Row { entry: id(3), title: "Three".into(), artist: "C".into(), by: Some(By::You), take_back: Can::Yes, going: true },
            ],
            more: 40,
            later: vec![Row { entry: id(4), title: "Four".into(), artist: "D".into(), by: Some(By::Gone), take_back: Can::Grey, going: false }],
            working: "Skipping…".into(),
            room: "2 of your 5 songs waiting.".into(),
            find: Find {
                text: "ti".into(), set: 7, note: "Searching…".into(), again: true,
                results: [Stands::Ready, Stands::Adding, Stands::Added].into_iter().zip(5..).map(|(stands, n)| Found { handle: handle(n), title: format!("Found {n}"), artist: "E".into(), stands }).collect(),
            },
            own: Some(Own { n: 8, is: Looked::OpenFind }),
        }
    }

    /// One filled in as far as it goes, and then one for every kind there is of what has kinds.
    /// (`match`es without a last arm: a kind core gains is one this will not compile without.)
    fn examples() -> Vec<Shown> {
        let door = Door {
            link: LINK.into(), name: "Ash".into(), link_wrong: Some("link wrong".into()), name_wrong: Some("name wrong".into()), wrong: Some("wrong".into()), browser: Some(LINK.into()),
        };
        let told = Some(Message { n: 9, words: "Added: Title".into() });
        let inside = |jam: Jam| Shown { stage: Stage::In, jam: Some(jam), ..Shown::default() };
        let mut all = vec![
            Shown { stage: Stage::Door, door, jam: Some(full()), ended: Some(Ended { why: End::Ended, words: "The Jam has ended.".into(), again: true, browser: Some(LINK.into()) }), message: told },
            Shown::default(),
        ];
        for stage in [Stage::Door, Stage::Joining, Stage::In, Stage::Over] {
            match stage { Stage::Door | Stage::Joining | Stage::In | Stage::Over => {} }
            all.push(Shown { stage, ..Shown::default() });
        }
        for why in [End::Left, End::Ended, End::LinkReplaced, End::EndedOrReplaced, End::Removed, End::PlaceGone, End::Lost, End::Unreadable] {
            all.push(Shown { stage: Stage::Over, ended: Some(Ended { why, words: end(why).into(), again: false, browser: None }), ..Shown::default() });
        }
        for line in [Line::Steady, Line::Reconnecting, Line::HostAway] {
            all.push(inside(Jam { line, song: None, people: vec![], queue: vec![], later: vec![], own: None, ..full() }));
        }
        // Each control by itself.
        let hidden = Controls {
            play_pause: Can::Hidden, sounding: false, skip: Can::Hidden, back: Can::Hidden, seek: Can::Hidden, shuffle: Can::Hidden, shuffle_on: false, repeat: Can::Hidden, repeat_is: Repeat::Off,
            clear: Can::Hidden, rows: Can::Hidden, add: Can::Hidden, next: Can::Hidden,
        };
        for each in 0..10 {
            let mut controls = hidden;
            *[
                &mut controls.play_pause, &mut controls.skip, &mut controls.back, &mut controls.seek, &mut controls.shuffle, &mut controls.repeat, &mut controls.clear, &mut controls.rows,
                &mut controls.add, &mut controls.next,
            ][each] = Can::Yes;
            controls.repeat_is = REPEATS[each % 3];
            all.push(inside(Jam { controls, song: None, people: vec![], queue: vec![], later: vec![], own: None, ..full() }));
        }
        for is in [Looked::Looking, Looked::Settled, Looked::OpenFind] {
            all.push(inside(Jam { own: Some(Own { n: 1, is }), song: None, people: vec![], queue: vec![], later: vec![], ..full() }));
        }
        all
    }

    fn presses() -> Vec<Press> {
        vec![
            Press::Join { link: LINK.into(), name: "Ash".into() },
            Press::Leave,
            Press::Dismiss,
            Press::Play,
            Press::Pause,
            Press::Skip,
            Press::Back,
            Press::Seek { song: id(1), to_ms: 61_000 },
            Press::Shuffle(true),
            Press::Repeat(Repeat::Off),
            Press::Repeat(Repeat::All),
            Press::Repeat(Repeat::One),
            Press::Jump(id(2)),
            Press::Move { entry: id(3), after: Some(id(2)) },
            Press::Move { entry: id(3), after: None },
            Press::Remove(id(4)),
            Press::TakeBack(id(5)),
            Press::Clear,
            Press::Type("ti \"tle\"".into()),
            Press::Search,
            Press::SearchAgain,
            Press::Choose(handle(6)),
            Press::Add(handle(6), When::Later),
            Press::Add(handle(6), When::Next),
            Press::Own { title: "Title".into(), artist: "Artist".into(), when: When::Now },
        ]
    }

    #[test]
    fn every_field_of_what_is_shown_crosses() {
        let made = Value::Array(examples().iter().map(|shown| shown_out(shown, false)).collect());
        if std::env::var("NEXUS_WRITE_JAM").as_deref() == Ok("1") {
            std::fs::write(concat!(env!("CARGO_MANIFEST_DIR"), "/../app/src/test/resources/jam/shown.json"), format!("{made:#}\n")).unwrap();
        }
        assert!(serde_json::from_str::<Value>(SHOWN).unwrap() == made, "shown.json is not what core shows: write it again with NEXUS_WRITE_JAM=1, and see that JamBridgeTest reads it");
    }

    #[test]
    fn every_press_crosses() {
        let written: Vec<Value> = serde_json::from_str(PRESSES).unwrap();
        let read: Vec<Press> = written.into_iter().map(|press| serde_json::from_value::<Pressed>(press).unwrap().press().unwrap()).collect();
        assert!(read == presses());
        // One kind of press more in core is one more here.
        for press in presses() {
            match press {
                Press::Join { .. } | Press::Leave | Press::Dismiss | Press::Play | Press::Pause | Press::Skip | Press::Back | Press::Seek { .. } | Press::Shuffle(_) | Press::Repeat(_) => {}
                Press::Jump(_) | Press::Move { .. } | Press::Remove(_) | Press::TakeBack(_) | Press::Clear | Press::Type(_) | Press::Search | Press::SearchAgain => {}
                Press::Choose(_) | Press::Add(..) | Press::Own { .. } => {}
            }
        }
    }

    #[test]
    fn an_id_that_is_none_is_no_press() {
        for press in [Pressed::Jump { entry: "2".into() }, Pressed::Choose { handle: String::new() }, Pressed::Repeat { mode: 3 }, Pressed::Move { entry: id(1).to_hex(), after: Some("x".into()) }] {
            assert!(press.press().is_none());
        }
    }

    fn told(turn_of: u64, now: u64, what: Value) -> Value {
        turn(serde_json::from_value(json!({ "turn": turn_of, "now": now, "what": what })).unwrap())
    }

    fn join(of: u64, now: u64) -> Value {
        told(of, now, json!({ "kind": "press", "press": { "kind": "join", "link": LINK, "name": "Ash" } }))
    }

    #[test]
    fn a_line_is_opened_at_the_links_own_address_and_what_is_shown_crosses_only_when_it_changed() {
        let made = account(&Account { name: Some("Ash".into()), before: None, sounds: false });
        let of = made["turn"].as_u64().unwrap();
        assert_eq!(made["shown"]["door"]["name"], "Ash");
        let joining = join(of, 1_000);
        assert_eq!(joining["todo"], json!([{ "kind": "open", "line": 1, "origin": "https://jam.example.test", "address": format!("{LINK}/live"), "most": 40_960 }]));
        assert_eq!(joining["shown"]["stage"], "JOINING");
        assert!(joining["due"].is_u64());
        let ticked = told(of, 1_001, json!({ "kind": "tick" }));
        assert_eq!((&ticked["shown"], &ticked["todo"]), (&Value::Null, &json!([])));
        let refused = told(of, 1_002, json!({ "kind": "line", "line": 1, "heard": { "kind": "refused", "status": 404 } }));
        assert_eq!(refused["shown"]["stage"], "DOOR");
        assert_eq!(refused["shown"]["door"]["link_wrong"], words::DEAD_LINK);
    }

    #[test]
    fn another_accounts_desk_is_new_and_what_the_last_ones_line_says_is_said_to_nobody() {
        let first = account(&Account { name: Some("Ash".into()), before: None, sounds: false })["turn"].as_u64().unwrap();
        join(first, 1_000);
        let second = account(&Account { name: Some("Wren".into()), before: Some(first), sounds: false });
        assert!(second["turn"].as_u64().unwrap() > first);
        assert_eq!(second["shown"]["door"], json!({ "link": "", "name": "Wren", "link_wrong": null, "name_wrong": null, "wrong": null, "browser": null }));
        for what in [json!({ "kind": "line", "line": 1, "heard": { "kind": "opened" } }), json!({ "kind": "tick" }), json!({ "kind": "sight", "seen": false }), json!({ "kind": "network", "up": true })] {
            assert_eq!(told(first, 20_000, what), json!({ "turn": first, "todo": [], "due": null, "shown": null, "same_picture": false, "pause": false }));
        }
    }

    #[test]
    fn the_picture_crosses_once_and_again_only_when_it_is_another() {
        let mut desk = Desk::new("Ash", false);
        let shown = Shown { stage: Stage::In, jam: Some(full()), ..Shown::default() };
        let song = |shown: &mut Shown, change: fn(&mut Song)| change(shown.jam.as_mut().unwrap().song.as_mut().unwrap());
        let crossed = |out: &(Option<Value>, bool)| out.0.as_ref().unwrap()["jam"]["song"]["picture"].as_str().map(str::len);

        let first = desk.hand_over(shown.clone());
        assert_eq!((crossed(&first), first.1), (Some(Pixels::BYTES / 3 * 4), false));
        // Another copy of the same dots is nothing new.
        let mut copied = shown.clone();
        song(&mut copied, |song| song.picture = song.picture.as_deref().map(Arc::from));
        assert!(!Arc::ptr_eq(picture(&copied).unwrap(), picture(&shown).unwrap()));
        assert_eq!(desk.hand_over(copied.clone()), (None, false));
        // Another title over it, and it is said to be the same.
        song(&mut copied, |song| song.title = "Another".into());
        let same = desk.hand_over(copied.clone());
        assert_eq!((crossed(&same), same.1), (None, true));
        // One dot of it, and it crosses.
        song(&mut copied, |song| song.picture = song.picture.as_deref().map(|rgb| rgb.iter().map(|dot| dot ^ 1).collect()));
        let other = desk.hand_over(copied.clone());
        assert_eq!((crossed(&other), other.1), (Some(Pixels::BYTES / 3 * 4), false));
        song(&mut copied, |song| song.picture = None);
        let gone = desk.hand_over(copied.clone());
        assert_eq!((crossed(&gone), gone.1), (None, false));
        // And none twice is not "the same picture" either.
        song(&mut copied, |song| song.title = "A third".into());
        assert!(!desk.hand_over(copied).1);
    }

    #[test]
    fn with_nobody_signed_in_there_is_no_desk() {
        let first = account(&Account { name: Some("Ash".into()), before: None, sounds: false })["turn"].as_u64().unwrap();
        assert_eq!(account(&Account { name: None, before: Some(first), sounds: false }), nobody(0));
        assert!(!desks().there.contains_key(&first));
        assert_eq!(join(first, 1_000), nobody(first));
    }

    #[test]
    fn nothing_given_is_quoted_when_it_cannot_be_read() {
        // (What `call_private` answers is its own words; this is that nothing here prints one.)
        assert_eq!(format!("{:?}", presses()[0]), "Press(..)");
        assert_eq!(format!("{:?}", examples()[0].door), "Door(..)");
    }

    #[test]
    fn a_shared_text_gives_its_one_link_or_itself() {
        let two = LINK.replace("jam.example.test", "music.example.org:8443");
        for text in [LINK.to_owned(), format!("Come and listen\n{LINK}\n"), format!("  {LINK} (join me)"), format!("{LINK} {LINK}")] {
            assert_eq!(link_in(&text), LINK, "{text:?}");
        }
        assert_eq!(link_in(&two), two);
        for text in [format!("{LINK} {two}"), format!("<{LINK}>"), LINK.replace("https", "http"), "https://example.org/".into(), "Song of the day".into(), String::new()] {
            assert_eq!(link_in(&text), text);
        }
        assert_eq!(link_in(&format!("{} {LINK}", "word ".repeat(20_000))), LINK);
        assert_eq!(link_in(&"\u{e9}".repeat(100_000)).chars().count(), SHARED);
    }
}
