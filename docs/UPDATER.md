# The app's own updater

The phone updates itself from this repository's GitHub releases (P41, `app/src/main/kotlin/
org/medianexus/music/update/`). Which release is offered, which addresses are fetched and
which redirects followed are the shared core's rules (`core/src/update.rs`, `update::ANDROID`);
the download, the checks of the file, the installer and **when** to install are the phone's.

## What a downloaded file must pass

- It came over HTTPS from GitHub's origins, every address and each redirect put to the core.
  GitHub's hosts trust only the phone's own certificate authorities
  (`res/xml/network_security_config.xml`), never one a person added.
- Its size and SHA-256 are what the release states (GitHub's `digest`). **What that proves:**
  the file is the one GitHub's API lists for that asset: not cut short, not damaged, not
  another file served in its place. **What it does not:** anything about whoever could publish
  to the repository or forge the API's answer. Against those only the signer stands.
- It is `org.medianexus.music`, at exactly the offered version, so above the installed one.
- **It is signed with exactly the running app's certificates** (`Apk.kt`), read from the file
  before Android sees it. Android checks the same again.
- The bytes copied into Android's session are hashed as they go in and must be the bytes
  checked.

## Rotating the signing key one day

The app compares the update's current signing certificates with its own, **exactly**. A build
signed with a rotated key (APK signature scheme v3, a lineage from the old key to a new one)
is therefore refused as "signed with another certificate than this app", although Android
itself would accept it. Self-update fails closed: it stops, and nothing wrong is installed.
Whoever rotates the key must know that **every phone then needs one install by hand** (the
rotated build over the old one; Android accepts it), after which the app's own certificate is
the new one and it updates itself again. To avoid that hand install, teach `Apk.kt` to accept
a file whose `signingCertificateHistory` contains the running app's certificate, and walk it
before the first rotated release.

## When it installs

`update/Moment.kt`: never while music sounds or is about to (a Play pressed and not yet past
idle), with Android Auto connected, or while a song download or a write is in flight; by itself
off screen a minute after the music stopped; "Update now" at once. Decided again from live facts
after the file is checked and once more immediately before the session is committed. After an
install that failed or was declined, not again by itself until the app's next start or "Update
now".

## Releasing

`scripts/release-beta [--dry-run] --one-host|--linking-off <version> <notes>` (see the script's
head). Give each option once, before the version. The version is three plain numbers.
The build computes `versionCode` from it (`app/build.gradle.kts`).

Every run says whether the beta has one-host linking: `--one-host` for ON, `--linking-off` for
OFF. A run that says neither is refused before anything is asked of GitHub: a beta built with
linking OFF would take it away from the phones that have it. The script checks the release build's
switch against the requested setting and reports it in the dry run and on publication. The updater
stays ON. With linking ON, the debug suite still checks the OFF default, and the release checks run
with ON.
