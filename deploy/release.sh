# shellcheck shell=bash
# Sourced by install.sh, update.sh and proxy/install-proxy.sh. The services run releases/current, a copy of a build
# that nothing rewrites: a rebuild changes the jars a running JVM still loads classes from, and breaks it until it restarts.

# stage_release <repo dir> <data dir>: copy the built distribution into a fresh immutable release directory.
# Copies inside a dot-prefixed temporary directory (ignored by prune-runtime.sh) and writes a .staging marker with
# the caller's PID before publishing the release directory so periodic pruning never deletes an in-progress deploy.
stage_release() {
  local here="$1" releases="$2/releases" commit tmp staged name
  # Explicit returns: this runs inside $(...), where bash 3.2 does not carry set -e.
  commit="$(git -C "$here" rev-parse HEAD)" || return 1
  mkdir -p "$releases" || return 1
  tmp="$(mktemp -d "$releases/.staging-${commit:0:8}-$(date +%Y%m%d%H%M%S)-XXXXXX")" || return 1
  name="${tmp##*/.staging-}"
  staged="$releases/$name"
  # The services report this commit in /health (RunningRelease), so a deploy can be checked without a host shell.
  if ! cp -R "$here/lab-app/build/install/eignex-lab/." "$tmp" || ! chmod 755 "$tmp" ||
    ! printf '%s\n' "$commit" > "$tmp/COMMIT" || ! printf '%s\n' "$$" > "$tmp/.staging" ||
    ! mv "$tmp" "$staged"; then
    rm -rf -- "$tmp"
    return 1
  fi
  printf '%s\n' "$staged"
}

# activate_release <staged dir>: replace current without a window where it is missing. Nomad's workers can still
# be using an older release, so only the runtime pruner removes releases after checking their references.
activate_release() {
  local releases="${1%/*}" id="${1##*/}" switch
  local -a replace=(-fT)
  [[ -x "$1/bin/eignex-lab" ]] || { printf 'No staged launcher in %s\n' "$1" >&2; return 1; }
  [[ "$(uname -s)" != Darwin ]] || replace=(-fh)
  switch="$(mktemp -d "$releases/.activate-XXXXXX")" || return 1
  if ! ln -s "$id" "$switch/current" || ! mv "${replace[@]}" "$switch/current" "$releases/current"; then
    rm -rf -- "$switch"
    return 1
  fi
  rmdir "$switch"
  rm -f -- "$1/.staging"
}

# restart_services: stop both services so their service manager starts them again on releases/current. A command
# the runner had running is left queued and reruns from the start.
restart_services() {
  case "$(uname -s)" in
  Darwin)
    local pids
    # -a: BSD pgrep leaves out its own ancestors, and the runner is one when its self-update runs this. The optional cli.
    # package also matches services still running a release from before the layered packages.
    pids="$(pgrep -af 'com\.eignex\.lab\.(cli\.)?MainKt (api|runner|nomad-coordinator)( |$)' || true)"
    # shellcheck disable=SC2086 # one PID per word
    if [[ -n "$pids" ]]; then kill $pids; fi
    ;;
  Linux)
    systemctl --user restart eignex-lab-api eignex-lab-runner
    if systemctl --user is-enabled eignex-lab-nomad-coordinator >/dev/null 2>&1; then
      systemctl --user restart eignex-lab-nomad-coordinator
    fi
    ;;
  esac
}

# lab_port: the API port, LAB_PORT as lab.env sets it, else the lab's default (Defaults.PORT in Config.kt).
lab_port() {
  echo "${LAB_PORT:-8420}"
}
