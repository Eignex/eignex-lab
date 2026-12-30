#!/usr/bin/env bash
# Build eignex-lab and register its services with the host's service manager: launchd daemons on macOS, which
# start at boot without a login and run as this user, and systemd user units with lingering on Linux.
# LAB_INSTALL_DRY_RUN=1 checks and writes the service files to a temporary directory, and registers nothing; it
# builds only when there is no build yet.
set -euo pipefail
dry="${LAB_INSTALL_DRY_RUN:-}"
here="$(cd "$(dirname "$0")/.." && pwd)"
. "$here/deploy/release.sh"
. "$here/deploy/preflight.sh"
. "$here/deploy/launchd.sh"
envfile="$HOME/.config/eignex-lab/lab.env"
if [[ ! -f "$envfile" ]]; then
  if [[ -n "$dry" ]]; then envfile="$here/deploy/lab.env.example"
  else mkdir -p "$(dirname "$envfile")"; cp "$here/deploy/lab.env.example" "$envfile"
  fi
fi
unset JAVA_HOME LAB_DOCKER LAB_PATH
set -a; . "$envfile"; set +a
LAB_DATA="${LAB_DATA:-$HOME/eignex-lab-data}"
export LAB_DATA
[[ -n "$dry" ]] || mkdir -p "$LAB_DATA/logs"
os="$(uname -s)"

# LAB_JOBS or LAB_CORPUS on an external drive needs it mounted, at boot too, since the services start without a login.
# The lab holds its queue while it is not and never creates the path, so this only warns.
external=""
for var in LAB_JOBS LAB_CORPUS; do
  dir="${!var:-}"
  [[ "$dir" == /Volumes/?* ]] || continue
  external=1
  volume="/Volumes/$(cut -d/ -f3 <<< "$dir")"
  if ! mount | grep -qF " on $volume ("; then
    echo "warning: $var=$dir is on $volume, which is not mounted; the lab holds its queue until it is" >&2
  elif [[ ! -d "$dir" ]]; then
    echo "note: $var=$dir does not exist yet; the lab creates it on $volume"
  fi
done
if [[ -n "$external" && "$os" == Darwin ]] &&
  [[ "$(defaults read /Library/Preferences/SystemConfiguration/autodiskmount AutomountDisksWithoutUserLogin 2>/dev/null)" != 1 ]]; then
  echo "warning: external drives mount only at login; for the services to find it after a reboot run" >&2
  echo "  sudo defaults write /Library/Preferences/SystemConfiguration/autodiskmount AutomountDisksWithoutUserLogin -bool true" >&2
fi

# Toolchains are always provisioned, never taken from the host: a package-manager JDK can carry a trust store
# that lacks roots the corpus hosts use (Homebrew's openjdk refuses miplib.zib.de).
props="$HOME/.gradle/gradle.properties"
if [[ -z "$dry" ]] && ! grep -q '^org.gradle.java.installations.auto-detect=' "$props" 2>/dev/null; then
  mkdir -p "$(dirname "$props")"
  echo 'org.gradle.java.installations.auto-detect=false' >> "$props"
fi

# The services get a fixed PATH rather than this shell's, which may hold per-session directories that vanish.
case "$os" in
Darwin) path="/opt/homebrew/bin:/opt/homebrew/sbin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin" ;;
Linux) path="$HOME/.local/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin" ;;
*) echo "unsupported OS $os"; exit 1 ;;
esac
path="${LAB_PATH:+$LAB_PATH:}$path"

# Optional system Docker serves containerised reference tools. Native macOS workers do not require a VM.
docker_mode="${LAB_DOCKER:-}"
if [[ -z "$docker_mode" ]]; then
  if [[ "$os" == Linux ]] && PATH="$path" command -v docker >/dev/null; then docker_mode=system
  else docker_mode=none
  fi
fi
# The runner updates itself from this checkout between jobs (LAB_UPDATE_CHECK_SEC=0 leaves only `lab update`).
service_env=("LAB_SOURCE=$here" "LAB_DATA=$LAB_DATA")
case "$docker_mode" in
system) service_env+=("LAB_REQUIRE_DOCKER=true") ;;
none) ;;
*) echo "LAB_DOCKER must be system or none, not $docker_mode"; exit 1 ;;
esac
echo "docker: $docker_mode"

# Gradle itself needs a Java to launch; any 17+ on PATH does. The services run on the toolchain JDK.
command -v java >/dev/null || [[ -n "${JAVA_HOME:-}" ]] || { echo "install any JDK 17+ so Gradle can launch"; exit 1; }
# Clear generated launchers from previous project names before packaging the distribution.
(cd "$here" && ./gradlew clean installDist --max-workers="${LAB_GRADLE_WORKERS:-2}" -q)
JAVA_HOME="${JAVA_HOME:-$(cd "$here" && ./gradlew -q :lab-app:printJavaHome)}"
export JAVA_HOME
echo "services run on $JAVA_HOME"
# macOS keeps a daemon off a removable volume until the binary it runs has Full Disk Access, and leaves its calls there
# blocked rather than failed; the lab then holds its queue with that reason until access is granted.
if [[ -n "$external" && "$os" == Darwin ]]; then
  java_bin="$(cd "$JAVA_HOME/bin" && pwd -P)/java"
  echo "warning: LAB_JOBS or LAB_CORPUS is on an external drive: grant Full Disk Access to the services' java," >&2
  echo "  $java_bin" >&2
  echo "  in System Settings → Privacy & Security → Full Disk Access: click +, press Cmd-Shift-G, paste the path above," >&2
  echo "  click Open and switch it on. Do it again whenever the JDK above changes." >&2
fi
# lab.env with comments, blanks and the keys set above removed, quotes stripped. macOS ships bash 3.2, where an
# empty array is unbound under `set -u`, hence the guarded expansion.
owned='JAVA_HOME|PATH|LAB_DOCKER|LAB_PATH|LAB_SOURCE|LAB_DATA'
owned="$owned|LAB_EXECUTION_BACKEND"
[[ "$docker_mode" == system ]] && owned="$owned|LAB_REQUIRE_DOCKER"
service_settings() {
  # grep exits 1 on a lab.env with nothing set, which pipefail would turn into a silent exit.
  { grep -v '^[[:space:]]*#' "$envfile" | grep '=' | grep -vE "^($owned)=" || true; } |
    while IFS='=' read -r key value; do value="${value%\"}"; value="${value#\"}"; echo "$key=$value"; done
  for entry in ${service_env[@]+"${service_env[@]}"}; do echo "$entry"; done
}

if [[ -n "$dry" ]]; then
  candidate="$here/lab-app/build/install/eignex-lab/bin/eignex-lab"
else
  staged="$(stage_release "$here" "$LAB_DATA")"
  candidate="$staged/bin/eignex-lab"
fi
check_api_and_runner() (
  local directory="$LAB_DATA" environment inherited unit_paths role
  if [[ ! -d "$directory" ]]; then
    directory="$(mktemp -d)"
    trap 'rm -rf "$directory"' EXIT
  fi
  environment="$({
    printf '%s\n' "PATH=$path" "JAVA_HOME=$JAVA_HOME"
    [[ "$os" != Darwin ]] || printf '%s\n' "HOME=$HOME"
    service_settings
  } | jq -Rsc 'split("\n")[:-1]')"
  if [[ "$os" == Linux && -z "$dry" ]]; then
    inherited="$(systemd_manager_property Environment)"
    unit_paths="$(systemd_manager_property UnitPath)"
    environment="$(jq -cn --argjson inherited "$inherited" --argjson unit "$environment" '$inherited + $unit')"
    for role in api runner; do check_systemd_install_dropins "$role" "$unit_paths"; done
  fi
  for role in api runner; do preflight_service "$candidate" "$directory" "$environment" "$role"; done
)
check_api_and_runner

# Nomad's server/client/supervisor have independent lifetimes. Existing agents require an explicit maintenance
# command to change or restart; ordinary installs/updates may restart only the coordinator.
if [[ -n "${LAB_NOMAD_NATIVE_CONFIG:-}" ]]; then
  . "$here/deploy/nomad/native-services.sh"
  native_stage="$(mktemp -d)"
  trap 'rm -rf "$native_stage"' EXIT
  PATH="$path" load_native_settings "$LAB_NOMAD_NATIVE_CONFIG"
  PATH="$path" render "$native_stage"
  PATH="$path" preflight_launchd "$candidate" nomad-coordinator "$native_stage/com.eignex.lab.nomad-coordinator.plist"
  if [[ -n "$dry" ]]; then
    echo "Rendered native service files in $native_stage; registered nothing"
    trap - EXIT
  else
    PATH="$path" check_install_services "" >/dev/null
  fi
elif [[ -z "$dry" ]]; then
  preflight_installed_coordinator "$candidate"
fi

bin="$candidate"
if [[ -z "$dry" ]]; then
  activate_release "$staged"
  bin="$LAB_DATA/releases/current/bin/eignex-lab"
  if [[ -n "${LAB_NOMAD_NATIVE_CONFIG:-}" ]]; then
    # Install the same service files that preflight checked.
    # shellcheck disable=SC2174 # only the destination itself is private
    mkdir -p -m 700 "$data/nomad/service-files"
    for label in "${labels[@]}"; do
      cp "$native_stage/$label.plist" "$data/nomad/service-files/$label.plist"
    done
    PATH="$path" install_services ""
  fi
fi

# plist <label> <keep alive: true, false or on-failure> <working dir> <log> <program args...>
plist() {
  local label="$1" keepalive="$2" workdir="$3" log="$4" interval=""
  shift 4
  case "$label" in
  com.eignex.lab.gradle-maintenance) interval=300 ;;
  com.eignex.lab.watchdog) interval=60 ;;
  esac
  { echo "PATH=$path"; echo "HOME=$HOME"; echo "JAVA_HOME=$JAVA_HOME"; service_settings; } |
    launchd_plist "$label" "$(id -un)" "$workdir" "$log" "$keepalive" "$interval" "$@"
}

case "$os" in
Darwin)
  stage="$(mktemp -d)"
  maintenance="$here/deploy/host-maintenance.sh"
  watchdog="$here/deploy/lab-watchdog.sh"
  if [[ -z "$dry" ]]; then
    mkdir -p "$LAB_DATA/maintenance"
    for script in host-maintenance.sh public-address.sh worker-rollout.sh lab-watchdog.sh; do
      cp "$here/deploy/$script" "$LAB_DATA/maintenance/$script.new"
      chmod 700 "$LAB_DATA/maintenance/$script.new"
      mv "$LAB_DATA/maintenance/$script.new" "$LAB_DATA/maintenance/$script"
    done
    if [[ -f "$here/deploy/nomad/prune-runtime.sh" ]]; then
      cp "$here/deploy/nomad/prune-runtime.sh" "$LAB_DATA/maintenance/prune-runtime.sh.new"
      chmod 700 "$LAB_DATA/maintenance/prune-runtime.sh.new"
      mv "$LAB_DATA/maintenance/prune-runtime.sh.new" "$LAB_DATA/maintenance/prune-runtime.sh"
    fi
    maintenance="$LAB_DATA/maintenance/host-maintenance.sh"
    watchdog="$LAB_DATA/maintenance/lab-watchdog.sh"
  fi
  if [[ -f "$HOME/.config/eignex-lab/dynamic-dns.json" ]] && ! PATH="$path" command -v jq >/dev/null; then
    echo "warning: following the public address (dynamic-dns.json) needs jq on the services' PATH: $path" >&2
  fi
  watchdog_args=(/bin/bash "$watchdog" --data "$LAB_DATA" --quiet)
  if [[ -n "${LAB_NOMAD_NATIVE_CONFIG:-}" && -r "$LAB_NOMAD_NATIVE_CONFIG" ]]; then
    watchdog_coordinator_config="$(jq -r '.coordinatorConfig // empty' "$LAB_NOMAD_NATIVE_CONFIG" 2>/dev/null || true)"
    [[ -z "$watchdog_coordinator_config" ]] || watchdog_args+=(--coordinator-config "$watchdog_coordinator_config")
  fi
  roles=(api runner gradle-maintenance watchdog)
  for role in "${roles[@]}"; do
    label="com.eignex.lab.$role"
    case "$role" in
    # caffeinate holds the machine awake for as long as the runner lives, whatever the energy settings say.
    runner) plist "$label" on-failure "$LAB_DATA" "$LAB_DATA/logs/runner.log" \
      /usr/bin/caffeinate -i "$bin" runner ;;
    api) plist "$label" on-failure "$LAB_DATA" "$LAB_DATA/logs/api.log" "$bin" api ;;
    gradle-maintenance) plist "$label" false "$LAB_DATA" "$LAB_DATA/logs/gradle-maintenance.log" \
      /bin/bash "$maintenance" --data "$LAB_DATA" --quiet \
      --cache-gib "${LAB_GRADLE_CACHE_GIB:-2}" --log-mib "${LAB_GRADLE_LOG_MIB:-20}" ;;
    watchdog) plist "$label" false "$LAB_DATA" "$LAB_DATA/logs/watchdog.log" "${watchdog_args[@]}" ;;
    esac > "$stage/$label.plist"
    plutil -lint -s "$stage/$label.plist"
  done
  # Keep Spotlight off on every lab volume across reboots and macOS updates. The plist is root-owned (0644 root:wheel)
  # and runs an inline script so a root daemon never executes user-writable files under $LAB_DATA.
  IFS= read -r -d '' spotlight_guard <<'SPOTLIGHT_GUARD' || true
seen="
"
for dir in "$@"; do
  [ -n "$dir" ] && [ -d "$dir" ] || continue
  volume="$(df -P "$dir" 2>/dev/null | awk 'NR == 2 { line = $0; for (i = 1; i < 6; i++) sub(/^[^ ]+ +/, "", line); print line }')" || continue
  case "$seen" in
    *"
$volume
"*) continue ;;
  esac
  seen="${seen}${volume}
"
  state="$(mdutil -s "$volume" 2>/dev/null | awk 'NR > 1 && NF { sub(/^[ \t]+/, ""); print; exit }')" || state=""
  case "$state" in
    "Indexing enabled"*)
      if [ "$volume" = / ]; then
        mdutil -i off "$volume" >/dev/null
      else
        # -X removes .Spotlight-V100 (including VolumeConfiguration.plist), so -i off and -d must run after -X to persist across reboots.
        mdutil -i off "$volume" >/dev/null && mdutil -X "$volume" >/dev/null && mdutil -i off "$volume" >/dev/null && mdutil -d "$volume" >/dev/null
      fi
      ;;
  esac
  # Keep FSEvents from writing per-file history logs on external archive volumes, where churning job trees can
  # accumulate tens of thousands of .fseventsd files and cause fseventsd to leak memory and thrash the spinning disk.
  if [ "$volume" != / ] && [ "$volume" != /System/Volumes/Data ] && [ -d "$volume" ] && [ ! -e "$volume/.fseventsd/no_log" ]; then
    mkdir -p "$volume/.fseventsd" && : > "$volume/.fseventsd/no_log"
  fi
done
SPOTLIGHT_GUARD
  spotlight_dirs=(/)
  for dir in "$LAB_DATA" "${LAB_JOBS:-}" "${LAB_CORPUS:-}" "${LAB_JOBS_ARCHIVE:-}" "${LAB_ARTIFACT_ARCHIVE:-}"; do
    [[ -n "$dir" ]] && spotlight_dirs+=("$dir")
  done
  printf 'PATH=/usr/bin:/bin:/usr/sbin:/sbin\n' |
    launchd_plist "com.eignex.lab.spotlight-off" root / /var/log/eignex-lab-spotlight-off.log false 3600 \
      /bin/sh -c "$spotlight_guard" spotlight-off "${spotlight_dirs[@]}" > "$stage/com.eignex.lab.spotlight-off.plist"
  plutil -lint -s "$stage/com.eignex.lab.spotlight-off.plist"
  [[ -n "$dry" ]] && { echo "dry run: service files in $stage"; exit 0; }
  # Login agents under the same labels, or brew's own colima agent, would run a second copy once someone logs in.
  for agent in "$HOME"/Library/LaunchAgents/com.eignex.lab.*.plist "$HOME/Library/LaunchAgents/sh.brew.colima.plist"; do
    [[ -f "$agent" ]] || continue
    launchctl bootout "gui/$(id -u)" "$agent" 2>/dev/null || true
    mv "$agent" "$agent.disabled"
    echo "disabled login agent $agent"
  done
  for role in "${roles[@]}" spotlight-off; do
    label="com.eignex.lab.$role"
    reload_daemon "$label" "$stage/$label.plist"
  done
  rm -rf "$stage"
  sudo pmset -a sleep 0 disksleep 0
  # Spotlight indexing the lab's churning job files grew its index on the data volume to 67 GB and filled it
  # (2026-12-04): keep indexing off on every volume the lab writes to, and drop an index that was being kept.
  # mdutil -X removes .Spotlight-V100 (including VolumeConfiguration.plist), so -i off and -d must run after -X
  # to persist across reboots. The spotlight-off daemon enforces the same rule at boot and hourly, and the
  # maintenance job reports a lab volume it comes back to.
  seen=$'\n'
  for dir in / "$LAB_DATA" "${LAB_JOBS:-}" "${LAB_CORPUS:-}" "${LAB_JOBS_ARCHIVE:-}" "${LAB_ARTIFACT_ARCHIVE:-}"; do
    [[ -n "$dir" && -d "$dir" ]] || continue
    # The mount point: mdutil reports no state for a directory inside a volume.
    volume="$(df -P "$dir" |
      awk 'NR == 2 { line = $0; for (i = 1; i < 6; i++) sub(/^[^ ]+ +/, "", line); print line }')" || continue
    [[ -n "$volume" && "$seen" != *$'\n'"$volume"$'\n'* ]] || continue
    seen+="$volume"$'\n'
    state="$(mdutil -s "$volume" 2>/dev/null | awk 'NR > 1 && NF { sub(/^[ \t]+/, ""); print; exit }')" || state=""
    if [[ "$state" == "Indexing enabled"* ]]; then
      if [[ "$volume" == / ]]; then
        if sudo mdutil -i off "$volume" >/dev/null; then
          echo "turned Spotlight indexing off on $volume"
        else
          echo "warning: cannot turn Spotlight indexing off on $volume; run: sudo mdutil -i off '$volume'" >&2
        fi
      elif sudo mdutil -i off "$volume" >/dev/null && sudo mdutil -X "$volume" >/dev/null &&
        sudo mdutil -i off "$volume" >/dev/null && sudo mdutil -d "$volume" >/dev/null; then
        echo "turned Spotlight indexing off on $volume"
      else
        echo "warning: cannot turn Spotlight indexing off on $volume; run: sudo mdutil -i off '$volume' && sudo mdutil -X '$volume' && sudo mdutil -i off '$volume' && sudo mdutil -d '$volume'" >&2
      fi
    fi
    if [[ "$volume" != / && "$volume" != /System/Volumes/Data && -d "$volume" && ! -e "$volume/.fseventsd/no_log" ]]; then
      if sudo mkdir -p "$volume/.fseventsd" && sudo touch "$volume/.fseventsd/no_log"; then
        echo "disabled FSEvents logging on $volume"
      else
        echo "warning: cannot disable FSEvents logging on $volume; run: sudo mkdir -p '$volume/.fseventsd' && sudo touch '$volume/.fseventsd/no_log'" >&2
      fi
    fi
  done
  ;;
Linux)
  units="$HOME/.config/systemd/user"
  [[ -n "$dry" ]] && units="$(mktemp -d)"
  mkdir -p "$units"
  for role in api runner; do
    {
      cat <<UNIT
[Unit]
Description=eignex lab $role
After=network-online.target

[Service]
Environment=PATH=$path
Environment=JAVA_HOME=$JAVA_HOME
UNIT
      service_settings | while IFS= read -r line; do echo "Environment=\"$line\""; done
      cat <<UNIT
WorkingDirectory=$LAB_DATA
ExecStart=$bin $role
Restart=on-failure
RestartSec=30
# The host check exits 78 on a machine without SIMD; retrying cannot fix that.
RestartPreventExitStatus=78
StandardOutput=append:$LAB_DATA/logs/$role.log
StandardError=append:$LAB_DATA/logs/$role.log

[Install]
WantedBy=default.target
UNIT
    } > "$units/eignex-lab-$role.service"
  done
  [[ -n "$dry" ]] && { echo "dry run: service files in $units"; exit 0; }
  systemctl --user daemon-reload
  systemctl --user enable eignex-lab-api eignex-lab-runner
  systemctl --user restart eignex-lab-api eignex-lab-runner
  loginctl enable-linger "$(id -un)"   # start at boot without a login session
  ;;
esac
echo "api on http://127.0.0.1:$(lab_port)/ (LAB_HOST in lab.env opens it beyond this machine)"
