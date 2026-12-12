# Steering the PC, and taking its music, with the phone locked

What we learned before the work was shelved, so nobody has to find it out twice.

## 1. What was wanted, and where it stands

Three things, all with the phone locked in a pocket or on a table:

- **The remote:** while the PC plays, its song on the phone's lock screen, with Play, Pause and Next that work the PC.
- **The playing hand-over:** press Connect on the PC and choose the locked phone; the music moves across and keeps playing.
- **The paused hand-over:** the same from a paused PC, with a later Play starting the phone.

**The owner shelved all three on 12 December 2026. It was a choice, not a wall:** each was made to work on an
emulator. They were not wanted enough to pay for what they change in the phone's player. None of it is in the app.

## 2. What the apps do today instead

- With Nexus Music open on the phone, its small player and Now Playing show the PC's song and work the PC.
- A locked phone that is not playing sits in the PC's Connect list under "Not here just now". Choosing it says
  "Open Nexus Music on <device>, then choose it here."
- A phone that was playing, was paused from the PC and then locked can be started again from the PC for about ten
  minutes.

## 3. What was measured

All on an Android 17 emulator (API 37) with the Windows app under Wine, from 10 to 12 December 2026. **Nobody listened
to a speaker.** "Sounds" means Android says the player is started, its position moves, and Android has not muted it. The
car was a stand-in for Android Auto, not a head unit.

**Android's own rules**

1. **A start in the dark is allowed, but can be silent.** Android let the locked phone's player start every time. It
   then muted it about 5 to 6 seconds later (`AudioHardening background playback muted`, 13 times), with the position
   still moving and the card saying "playing". Sound stays on only if the app still holds a foreground it *entered while
   it was on screen*. With such a foreground kept: 16 of 16 playing hand-overs sounded, after 25 s and after 11 minutes
   locked. 15 took 0.74 to 1.84 s. One took 12.9 s, on a busy machine.
2. **Two media sessions of one app fight.** With the PC's card and the phone's own card both up, Android's media
   controls dropped the player's card and sent the player a stop, in 4 of 5 tries. The cause is read from the order of
   events, not from Android's source.
3. **A quiet media session lasts 600 seconds.** Ten minutes after its music pauses, Android takes away a foreground
   tied to that session (600.0 s in both full-length runs) and refuses a new one in the dark. A later paused player lost
   its foreground 0.23 s after entering it.
4. **An ordinary notification does not run out.** A plain one, with no media session, held the foreground for 660 s in
   the bare test and 27 minutes in the fuller one.
5. **Play and Next on a plain notification keep working.** On a phone locked with a PIN, its Play worked the PC 745 s
   after the pause and its Next 727 s after.
6. **Letting go of the old media session can drop the service.** If its notification is still the current foreground,
   the service goes 6 to 8 ms later. Put the new notification up first, under a different number, then let go.
7. **The media card always says "This phone"** for the PC's music. An app cannot change that label.
8. **A silent-channel notification is not on the lock screen** with Android's default settings, only in the pulled-down
   shade. A paused PC's row needs an ordinary-importance channel with its sound off.

**A correction.** An early note said the paused hand-over worked "5 of 5". That was wrong: the moving position had been
counted as sound. The first try was muted, and the other four sounded only because of a foreground left over from a
moment with the app on screen. Counted properly, with Android's mute state read twice in each try, the PC's Play after
an 11-minute pause sounded **0 of 2** on the last build but one and **3 of 3** on the last.

**Also measured on the last builds:** forced Doze 4 of 4, not muted. Music moved back to the PC in all 28 tries, and
the PC's card came back by itself in 25 of them. The car stand-in got its library as fast as without the work (Home in
50 against 71 ms).

**Why the PC sends nothing to a locked phone.** Windows repo at 19546ec9, the same at 35a4253a:

- A locked phone with no player reports **queue number 0** (phone, `native/src/link_phone.rs:44-47`).
- The PC orders what it hears by generation, then queue number, then minute (`core/src/link/device/live.rs:5506`). So 0
  looks *older* than the last real number and is thrown away (`live.rs:4354-4359`).
- What the PC kept counts as fresh for 45 s (`live.rs:5146-5147`, `FRESH_MS` at `core/src/link.rs:86`). After that the
  row cannot be chosen (`live/one_host.rs:1001-1018`), and a click did nothing at all (`ui/chrome.slint:1592`, `:1620`).
- The PC needs no change if the phone's number never goes back. Accepting 0 as "newest" on the PC is 3 to 6 lines, but
  weakens the rule that keeps stale news out.

**What a locked hand-over needed in the phone's player: six pieces**

1. Start the playback service as soon as following begins on screen, not when the music arrives.
2. A new reason in the rule for starts that come from the link (`canStartLinkedPlayback`).
3. Take the PC's card down before the phone's own card goes up.
4. A paused hand-over takes the foreground, gets the song ready and remembers that it is waiting.
5. Every later update of the player's notification keeps asking for the foreground.
6. The foreground entered on screen stays up underneath as a plain row, or the sound is muted (rule 1).

**What it still got wrong:**

- **Two cards on the lock screen:** the phone's own and the PC's, or the player's card and the plain row of piece 6.
- **The sender was not checked.** Which device asked is dropped on arrival (`link_phone.rs`, `adopt`), so any linked
  device's Play could start the phone in a pocket. There was **no time limit** on it either.

## 4. What was tried, and why each was held out

- **One owner for every notification (`nexus-b1r`).** One piece of code decides who holds the notification: the phone's
  player, the PC's card or the car. Read twice, **eight must-fix findings each time**, mostly new ones the second time.
  - First read: a cut during a move silenced the phone's own music. A car or an end swallowed "Play here". A cancelled
    choice could start, or cancel its replacement. The wrong start could hand back. An old callback took down a new
    foreground. An old track showed after a swap. An expired PC came back. Closing the service left a row behind.
  - Second read: a local start ran twice, or for a dead service. The PC's card came up without an accepted start. A
    confirmed move could be undone. Old presses and swipes still counted. Proof of a foreground crossed from one life of
    the service to the next. Unfinished clean-up counted as done. The car could wait without end. Unconfirmed writes
    stalled or went round and round.
  - Why held out: the rule grew from 468 to 617 lines and the findings did not shrink. It put ordinary playback and the
    car at risk for an extra.
- **A follower kept apart (`nexus-b1s-spike`).** Its own small service (373 lines) shows the PC's card and never touches
  the player. The remote, the paused row and the car all passed. All six dark hand-overs were refused, because the
  player cannot borrow another service's standing. Good for the remote only.
- **Two services working together (`nexus-b2s-spike`).** The same plus the six pieces. Sound, pause, Doze and the car
  passed. It failed on the two cards and on the pocket start (no sender check, no time limit).

## 5. The plan agreed before it was shelved

- **Stages, each shipped alone:** (1) the remote; (2) the playing hand-over; (3) the paused hand-over.
- **One service, not two.** The player's own service enters the foreground on screen when following begins and keeps it.
  There is one media session, which shows the PC's music or the phone's own. That removes both cards' fight and the
  second row.
- **What may start a phone in a pocket.** Only the PC it is following now. The sender and the sign-in are checked and
  carried from the hand-over to the Play. Used once. Within 60 seconds of a paused hand-over. Ended by a car (or not
  knowing about a car), a call, signing out, Offline mode, linking switched off, the music moving away, or the service
  closing.
- **How the remote ends.** Choosing a PC by name on screen starts a new visit. If the phone's own line drops, the card
  stays without buttons for at most 120 s from the first loss. Otherwise the shared core says when the PC is gone.
- **The PC-list rule.** A phone of the same version that reports queue number 0, says it cannot start and is not
  playing goes under "Not here just now", and nothing is sent to it. This is kept apart from what the PC knows of its
  playback and never makes old news fresh. Only clearly newer news lifts it; in doubt, the PC asks the phone again.
- **Size ceilings:** the remote 165 deciding lines and 620 in all; the PC-list rule 10 and 30; both together 175 and
  650. Beyond that, estimated: the playing hand-over 60–100 deciding and 150–260 in all, the paused one 90–150 and
  220–370.
- **What exists:** the remote's deciding code in the core (`core/src/link/follow.rs` on `t3/nexus-f1-core`: 113 deciding
  lines, 323 in all, 40 tests). The core tests passed. The full gate was never run and nothing uses it.
- **The last read of that code said "merge after fixes". Not fixed:**
  1. If the PC comes back as the first thing heard after the time ran out, the old remote carries on. Check the old
     deadline before taking new news.
  2. A late "written" for an older row leaves the current row's buttons dead. Count only the newest write.
  3. A press does not carry the PC's play number, so with the same song twice in a row it can skip the wrong one.
  4. A press accepted but still waiting can go out after the phone has started its own music or the car has connected.

  Also: a tap needs its number once, when it first arrives, not at each delivery.

## 6. Where everything is

Shelved branches: never merged, never deleted, never rebased.

| Repo | Branch | Tip | What it is |
|---|---|---|---|
| phone | `nexus-b1r` | 7658315d | one owner for every notification |
| phone | `nexus-b1r-spike` | 7d2d74a7 | Android's foreground and session rules, measured |
| phone | `nexus-b1s-spike` | 9e55549e | the follower kept apart |
| phone | `nexus-b2s-spike` | 6f21cef2 | two services; the last working hand-over |
| Windows | `t3/nexus-f1-core` | 9c8cb9fb | the remote's deciding code |
| Windows | `t3/nexus-f1-pclist` | b2c81e2f | the PC-list rule: tests begun, no rule; the tests do not compile |

On devbox, under `~/.cache/nexus-music-android/`:

- `briefs/`: the plan `nexus-b1r-spec.md`; the reports `nexus-b1r-spike-report.md`, `nexus-b1s-report.md`,
  `nexus-b2s-report.md` and `nexus-f1-report.md`; the reads `review-b1r-step1-result.md`,
  `review-b1r-step1c-result.md` and `review-f1-core-result.md`.
- `experiments/b1rs/`, `b1s/` and `b2s/`: logs, pictures, tables and the scripts that drove each walk.

An earlier piece of groundwork (`FollowHold`) decided on paper when such a card would show. It did go out in the app,
shown to nobody. It is taken out on the branch that adds this page.

## 7. What was never measured

- A real phone, and a real speaker with someone listening.
- Phone makers' own battery limits, and real Doze. The emulator runs Google's plain Android, and Doze was only forced.
- A real head unit or real Android Auto, a phone call coming in, and a second PC.
- A lock longer than about half an hour, and any Android version but 17.
