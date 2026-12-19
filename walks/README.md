# Walk kit: the phone half

The phone side of the walk kit. The command, the stand-in servers, the Windows driver and the
checks live in the Windows repository's `walks/` (see its README); this folder holds what is
tied to this app's internals.

- `emulator up <cert> <port>...` / `down` / `status`: starts the emulator from `scripts/emu`
  (Google APIs image, rooted), installs the walk's front certificate as a user CA, maps the walk
  names (`music.example.org`, `nexus.example.org`, `api.github.com`) to 127.0.0.1, reverses the
  given ports from the host, and refuses every other address (iptables; port 443 to the last
  port given, the GitHub refusal). Refuses with exit 3 when two `nexus-emu*` containers are
  already up on the machine. Environment: `NEXUS_SLICE` (the container is
  `nexus-emu-<slice>-phone`), `NEXUS_ANDROID_CACHE`, `NEXUS_EMU_PORT` (default 5566).
  Made from X15's `boot-local-gpu.sh`.
- `phone.py`: the driver. Installs the APK (checked by hash), signs in, presses by
  uiautomator labels, and reads three things the screen cannot fake: the library copy
  (`copy.bin` header and CRC, no `fetching/` folder), the settings, and whether the phone's
  player is started (`dumpsys audio`). Knows the mini player (anchored on its Play/Pause
  button), Now Playing (its device button sits at the left of the row that holds Queue), the
  Devices sheet, search, album pages and stats. Made from X15's `phone.py` and `x6.py`'s Phone.
  Also the Library tabs and Songs rows, seeking on Now Playing, Settings tabs (Offline mode,
  Sign out), the screen off and on, an album's Download, and the media session (`dumpsys media_session`: title,
  state, position, read even with the screen off). Its `hook` lets the Windows kit's
  `--break` faults drop or change a tap, key or typing.
  The yearly recap notice opens by itself once a run for an account that has not accepted it
  (the made-up people of a fresh server): by default the driver presses Later wherever it meets
  it (signing in, a tap or label looked for, `home`, `clear_notices`) and carries on, so the
  account stays not accepted. `recap="accept"` (on `sign_in`, `clear_notices`, or `phone.recap`)
  presses Accept, then Done, for a walk that wants the account accepted; `"leave"` touches
  nothing, for a walk about the notice. Accept is never pressed unless a walk asks for it.
  At a server that takes recap choices (A2) the notice has Read what is recorded, Switch off and
  OK, and no Later: `"later"` presses nothing and closes it with Back (nothing is sent; the
  account stays not told and the notice is back at the next start); `"accept"` or `"ok"` presses
  OK; `"off"` presses Switch off; `"leave"` touches nothing.

- `car.py`: the car. Installs the car probe (`tools/carprobe`), gives it notification access (so
  the app trusts it as it trusts Android Auto), sets the probe's stand-in for Android Auto's
  car-connection provider, and runs the probe's `steps` mode: a list kept open (every load the
  app sends, with the phone's clock), a row opened or chosen by its title, the car's search,
  Play, Pause, Next. Returns what the car was given as data. Used by the Windows repository's
  `walks/kit/checks/car.py` (the `car` set). Its `hook` lets that kit's `--break` faults drop or
  change a step.

If a screen's labels change in the app, `phone.py` is where the walks need the change.
