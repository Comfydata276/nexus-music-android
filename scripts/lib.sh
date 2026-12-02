# Shared by the test rig's scripts (server, emu, carcheck, dhu, measure). Sourced, not run.
# Everything the rig does happens in Docker; the host needs Docker and /dev/kvm, nothing else.

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cache="${NEXUS_ANDROID_CACHE:-$HOME/.cache/nexus-music-android}"
rig_image=nexus-music-android-rig
base_image=nexus-music-android

die() { echo "error: $*" >&2; exit 1; }
# This script, as typed from the repository's top (scripts/dx, tools/instep/run).
me="$(realpath --relative-to="$root" "$0" 2>/dev/null || basename "$0")"
say() { echo "$*" >&2; }

command -v docker >/dev/null || die "docker is not installed or not on PATH"

# --- sharing the machine (docs/TESTING.md, "Sharing the machine") ---------------------
# Every container the rig starts carries the name of the slice it belongs to,
# nexus-<slice>-<role>, and a memory limit. A missing slice name is refused.
need_slice() {
  slice="${NEXUS_SLICE:-}"
  [ -n "$slice" ] || die "NEXUS_SLICE is not set. Every container the rig starts is named for the slice it
belongs to (nexus-<slice>-<role>), so another engineer can tell whose it is. Say yours, e.g.:
  NEXUS_SLICE=p36 $me ..."
  [[ "$slice" =~ ^[a-z0-9][a-z0-9-]{0,30}$ ]] || die "NEXUS_SLICE='$slice': use lower-case letters, digits and dashes (e.g. p36)"
}

# A container's name and memory, for `docker run`: nexus-<slice>-<role> and NEXUS_MEMORY (6g
# unless told), or what DX_DOCKER_ARGS gives (a --name there must be this slice's). Sets
# `named` and `memory`. A container of that name already there is refused, in our words, with
# what to do: one fixed name per slice and role means a second run at once, or one a killed
# client left behind (the container goes on without it), would otherwise meet Docker's
# "remove that container", which can lead to killing a build that is still wanted.
container_args() {
  local role="$1" name="nexus-$slice-$1" given n i
  memory=(--memory "${NEXUS_MEMORY:-6g}")
  # shellcheck disable=SC2206
  given=(${DX_DOCKER_ARGS:-})
  for i in "${!given[@]}"; do
    case "${given[$i]}" in
      --name|--name=*)
        n="${given[$i]#--name}"; n="${n#=}"; [ -n "$n" ] || n="${given[$((i + 1))]:-}"
        case "$n" in "nexus-$slice-"?*) name="$n" ;; *) die "DX_DOCKER_ARGS names the container '$n', which is not this slice's (nexus-$slice-<role>); give the role with NEXUS_ROLE instead" ;; esac
        named=() ;;
      --memory|--memory=*|-m) memory=() ;;
    esac
  done
  case " ${DX_DOCKER_ARGS:-} " in *" --name"*) ;; *) named=(--name "$name") ;; esac
  local state
  state="$(docker inspect -f '{{.State.Status}}, started {{.State.StartedAt}}' "$name" 2>/dev/null || true)"
  if [ -n "$state" ]; then
    case "$state" in
      running*) die "a container named $name is already running ($state).
Either another $me of slice $slice is running now, or one whose client was killed
(a timeout, a closed terminal) is still working on without it.
  - It is a leftover you no longer want:  docker stop $name   (it is removed as it stops)
  - You want a second one at the same time:  NEXUS_ROLE=<another name> $me ...   (e.g. NEXUS_ROLE=${role}2)" ;;
      *) die "a stopped container named $name is in the way ($state). Remove it:  docker rm $name" ;;
    esac
  fi
}

# The one Android SDK on this machine. The rig never downloads one of its own: a missing
# link once cost 4.4 GB of disk for a private copy.
shared_sdk="${NEXUS_SHARED_SDK:-$HOME/.cache/nexus-music-android/sdk}"

# Points a cache of one's own at the shared SDK (`scripts/emu link-sdk`). Never inside the
# shared cache itself (its sdk folder IS the shared SDK: a link there would be a loop inside
# everyone's SDK), and never over a folder of its own (that is for its owner to remove).
link_sdk() {
  [ -d "$shared_sdk" ] || die "the shared Android SDK is missing: $shared_sdk"
  if [ "$(readlink -f "$cache/sdk" 2>/dev/null)" = "$(readlink -f "$shared_sdk")" ]; then
    say "$cache/sdk is the shared SDK already: nothing to do"; return
  fi
  [ "$(readlink -f "$cache")" != "$(readlink -f "$(dirname "$shared_sdk")")" ] \
    || die "$cache is the shared cache itself: its sdk folder is the shared SDK, nothing is linked there"
  [ ! -e "$cache/sdk" ] || [ -L "$cache/sdk" ] || die "$cache/sdk is an SDK of its own (a folder, not a link). Remove it first (rm -rf '$cache/sdk'), then run this again"
  mkdir -p "$cache"
  ln -sfn "$shared_sdk" "$cache/sdk"
  say "linked $cache/sdk to the shared SDK ($shared_sdk)"
}

need_shared_sdk() {
  [ -d "$shared_sdk" ] || die "the shared Android SDK is missing: $shared_sdk
The rig never downloads an SDK by itself. Make the shared one once, on purpose:
  mkdir -p '$shared_sdk' && NEXUS_ANDROID_CACHE='$(dirname "$shared_sdk")' scripts/dx android sdk install <package>"
  if [ ! -e "$cache/sdk" ]; then
    [ -L "$cache/sdk" ] && die "$cache/sdk is a link to nothing ($(readlink "$cache/sdk")). Link the shared SDK:
  NEXUS_ANDROID_CACHE='$cache' scripts/emu link-sdk"
    die "there is no Android SDK at $cache/sdk. The rig never downloads a copy of its own (4 GB or more);
link the shared one:
  NEXUS_ANDROID_CACHE='$cache' scripts/emu link-sdk"
  fi
  [ "$(readlink -f "$cache/sdk")" = "$(readlink -f "$shared_sdk")" ] || die "$cache/sdk is an SDK of its own, not the shared one ($shared_sdk).
Remove it, and link the shared one:
  rm -rf '$cache/sdk' && NEXUS_ANDROID_CACHE='$cache' scripts/emu link-sdk"
}

# Build the images the first time they are needed.
need_rig_image() {
  if ! docker image inspect "$base_image" >/dev/null 2>&1; then
    say "building $base_image (once)..."
    docker build -q -f "$root/docker/build.Dockerfile" -t "$base_image" "$root/docker" >/dev/null \
      || die "could not build $base_image"
  fi
  if ! docker image inspect "$rig_image" >/dev/null 2>&1; then
    say "building $rig_image (once)..."
    docker build -q -f "$root/docker/rig.Dockerfile" -t "$rig_image" "$root/docker" >/dev/null \
      || die "could not build $rig_image"
  fi
}

# Run one command in a throwaway rig container, as the current user, with the repository
# at /work and the cache at /cache. Extra docker arguments go in RIG_DOCKER_ARGS.
rig_run() {
  need_slice; need_shared_sdk; need_rig_image
  mkdir -p "$cache/home"
  local tty=()
  [ -t 0 ] && [ -t 1 ] && tty=(-t)
  # shellcheck disable=SC2086
  docker run --rm -i "${tty[@]}" --name "nexus-$slice-rig-$$" --memory "${NEXUS_RIG_MEMORY:-1g}" ${RIG_DOCKER_ARGS:-} \
    -u "$(id -u):$(id -g)" --network host \
    -e HOME=/home/dev -e GRADLE_USER_HOME=/home/dev/.gradle \
    -v "$root":/work -v "$cache":/cache -v "$cache/home":/home/dev -v "$cache/sdk":/sdk \
    -w /work "$rig_image" "$@"
}

container_running() {
  [ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" = "true" ]
}

# --- which emulator a command talks to -------------------------------------------------
# The devices: the phone (default, Android 17), the same on Android 16 (phone36) and on
# Android 12 (phone31), and the car (Android Automotive OS).
# Choose with `-d car` on scripts/emu, or NEXUS_DEVICE=car for the other scripts.
device_setup() {
  need_slice
  device="${1:-${NEXUS_DEVICE:-phone}}"
  case "$device" in
    phone)
      # Android 17: what a current flagship runs, and the level the app targets.
      # "Google APIs" rather than "Google Play": the same system, but adb can become root
      # (which the measurements need) and nothing asks for a Google account.
      avd=nexus-phone; port=5554
      image="${NEXUS_PHONE_IMAGE:-system-images/android-37.0/google_apis/x86_64}"
      ram="${NEXUS_PHONE_RAM:-2048}"
      ;;
    phone36)
      # Android 16 (its second quarterly release, API 36.1: what One UI 8.5 is built on),
      # the version the first phone the app goes onto runs. Not downloaded until first used.
      avd=nexus-phone36; port=5560
      image="system-images/android-36.1/google_apis/x86_64"
      ram="${NEXUS_PHONE_RAM:-2048}"
      ;;
    phone31)
      # Android 12, the oldest version the app supports. Not downloaded until first used.
      avd=nexus-phone31; port=5558
      image="system-images/android-31/google_apis/x86_64"
      ram="${NEXUS_PHONE_RAM:-1536}"
      ;;
    car)
      # Android Automotive OS: a car's own built-in system, whose media app browses
      # media services with the same library Android Auto's screens are built on.
      avd=nexus-car; port=5556
      image="${NEXUS_CAR_IMAGE:-system-images/android-35-ext15/android-automotive/x86_64}"
      ram="${NEXUS_CAR_RAM:-2560}"
      ;;
    *) die "unknown device '$device' (use phone, phone36, phone31 or car)" ;;
  esac
  # Another slice's emulator of the same kind needs a port of its own (even, 5554 to 5584).
  port="${NEXUS_EMU_PORT:-$port}"
  [[ "$port" =~ ^55(5[4-9]|[67][0-9]|8[0-4])$ ]] && [ $((port % 2)) = 0 ] \
    || die "NEXUS_EMU_PORT=$port: an even port from 5554 to 5584"
  container="nexus-emu-$slice-$device"
  serial="emulator-$port"
  # This emulator's own adb server, in its container, on a port of its own: no other rig's
  # client can kill it (or take its forwardings with it), and it looks at no other emulator.
  adb_port=$((port + 10000))
}

need_emulator() {
  container_running "$container" \
    || die "the $device emulator is not running. Start it with: scripts/emu${device:+ -d $device} start"
}

# adb against the chosen emulator, run inside its container, where its own adb server lives
# (the container's environment carries the server's port, so a plain `docker exec <container>
# adb ...` from a rig's own script uses it too).
adb_() {
  docker exec -i "$container" adb -s "$serial" "$@"
}
adb_sh() {
  docker exec -i "$container" adb -s "$serial" shell "$@"
}

# The person at the wheel. A phone has one user, 0. A car's system runs its screens as a
# second user (10 on the emulator) and keeps user 0 for the system with no screen at all,
# so anything started without saying which user would start where nobody can see it.
# Forwardings from the device back to this machine (`adb reverse`), set and then checked:
# fails loudly, naming the port, if one is not there afterwards. Call it before each case of
# a walk; it costs a fraction of a second.
reverse_ports() {
  local p listed
  for p in "$@"; do adb_ reverse "tcp:$p" "tcp:$p" >/dev/null 2>&1 || true; done
  listed="$(adb_ reverse --list 2>/dev/null | tr -d '\r')"
  for p in "$@"; do
    grep -q -E "tcp:$p tcp:$p\$" <<<"$listed" \
      || die "the forwarding of port $p to the $device emulator could not be set (adb reverse --list: ${listed:-nothing}). Is the emulator still running? scripts/emu${device:+ -d $device} status"
  done
}

current_user() {
  adb_sh am get-current-user | tr -d '\r\n'
}

# --- the rig's own tools (the car probe and the stand-in fixture) ----------------------
probe_apk="$root/tools/carprobe/build/outputs/apk/debug/carprobe-debug.apk"
standin_apk="$root/tools/standin/build/outputs/apk/debug/standin-debug.apk"

# Build them if an APK is missing or older than its sources. One Gradle build at a time on
# this machine: if the app's build is running, wait for it rather than fight it for memory.
build_tools() {
  local stale=0 apk
  for apk in "$probe_apk" "$standin_apk"; do
    if [ ! -f "$apk" ]; then stale=1; continue; fi
    local module; module="$(echo "$apk" | sed -E 's|.*/tools/([^/]+)/build/.*|\1|')"
    if [ -n "$(find "$root/tools/$module/src" "$root/tools/$module/build.gradle.kts" "$root/tools/settings.gradle.kts" \
               "$root/gradle/libs.versions.toml" -newer "$apk" -print -quit 2>/dev/null)" ]; then stale=1; fi
  done
  [ "$stale" = 1 ] || return 0
  need_rig_image
  local waited=0
  while docker ps --format '{{.Image}} {{.Command}}' | grep -q -E "^$base_image .*gradlew"; do
    [ "$waited" = 0 ] && say "another Gradle build is running; waiting for it to finish..."
    waited=$((waited + 5)); [ "$waited" -lt 900 ] || die "another Gradle build has been running for 15 minutes; try again later"
    sleep 5
  done
  say "building the rig's tools (about a minute)..."
  local log="$cache/logs/tools-build.log"; mkdir -p "$cache/logs"
  if ! "$root/scripts/dx" ./gradlew --no-daemon -q -p tools :carprobe:assembleDebug :standin:assembleDebug >"$log" 2>&1; then
    tail -n 30 "$log" >&2
    die "the rig's tools did not build (full log: $log)"
  fi
}

# Is this package installed, at the same version as this APK file? Installs it if not.
ensure_installed() {
  local apk="$1" package="$2" stamp
  stamp="$(stat -c %Y "$apk")"
  if [ "$(adb_sh "pm path $package >/dev/null 2>&1 && cat /data/local/tmp/$package.stamp 2>/dev/null" | tr -d '\r\n')" != "$stamp" ]; then
    docker exec -i "$container" sh -c "cat > /tmp/$package.apk" < "$apk"
    adb_ install -r -t -g "/tmp/$package.apk" >/dev/null 2>&1 \
      || { adb_ uninstall "$package" >/dev/null 2>&1; adb_ install -r -t -g "/tmp/$package.apk" >/dev/null; } \
      || die "could not install $(basename "$apk") on the $device emulator"
    docker exec "$container" rm -f "/tmp/$package.apk"
    adb_sh "echo $stamp > /data/local/tmp/$package.stamp"
  fi
}
