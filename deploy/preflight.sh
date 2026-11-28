# shellcheck shell=bash
# Run the candidate's startup parsers with the environment and working directory of the service it will replace.

# preflight_service <candidate> <directory> <environment array as JSON> <service command arguments...>
preflight_service() (
  local candidate="$1" directory="$2" environment="$3" entry
  local -a assignments=()
  shift 3
  while IFS= read -r -d '' entry; do assignments+=("$entry"); done \
    < <(jq -j '.[] | . + "\u0000"' <<< "$environment")
  cd "$directory" || return 1
  /usr/bin/env -i ${assignments[@]+"${assignments[@]}"} "$candidate" "$@" --check-config
)

# preflight_launchd <candidate> <role> <installed or staged plist>
preflight_launchd() {
  local candidate="$1" role="$2" plist="$3" description directory environment config
  description="$(plutil -convert json -o - "$plist")" || return 1
  directory="$(jq -er '.WorkingDirectory' <<< "$description")" || return 1
  environment="$(jq -c '(.EnvironmentVariables // {}) | to_entries | map("\(.key)=\(.value)")' <<< "$description")" || return 1
  if [[ "$role" == nomad-coordinator ]]; then
    config="$(jq -er '.ProgramArguments | select(.[-2] == "nomad-coordinator") | .[-1]' <<< "$description")" || {
      printf 'Cannot find the coordinator settings argument in %s\n' "$plist" >&2
      return 1
    }
    preflight_service "$candidate" "$directory" "$environment" "$role" "$config"
  else
    preflight_service "$candidate" "$directory" "$environment" "$role"
  fi
}

systemd_manager_property() {
  busctl --user --json=short --no-pager get-property org.freedesktop.systemd1 /org/freedesktop/systemd1 \
    org.freedesktop.systemd1.Manager "$1" | jq -ec .data
}

# An install replaces the main unit file. Startup overrides live in separate files whose prospective
# merged properties are invisible until a daemon reload. Other drop-ins, such as restart policy, can stay.
check_systemd_install_dropins() {
  local role="$1" paths="$2" path directory file
  while IFS= read -r -d '' path; do
    for directory in service.d eignex-.service.d eignex-lab-.service.d "eignex-lab-$role.service.d"; do
      for file in "$path/$directory/"*.conf; do
        [[ -f "$file" ]] || continue
        if [[ ! -r "$file" ]] || grep -Eq '^[[:space:]]*(Environment(File)?|UnsetEnvironment|WorkingDirectory|ExecStart|RootDirectory|RootImage|PAMName|User)[[:space:]]*=' "$file"; then
          printf 'Cannot preflight the new eignex-lab-%s.service with startup overrides in %s\n' "$role" "$file" >&2
          return 1
        fi
      done
    done
  done < <(jq -j '.[] | . + "\u0000"' <<< "$paths")
}

# preflight_systemd <candidate> <role>: use the user manager's decoded unit properties and environment.
preflight_systemd() {
  local candidate="$1" role="$2" object properties inherited directory environment config
  local manager=org.freedesktop.systemd1 root=/org/freedesktop/systemd1
  local -a bus=(busctl --user --json=short --no-pager)
  object="$("${bus[@]}" call "$manager" "$root" "$manager.Manager" LoadUnit s "eignex-lab-$role.service" |
    jq -er '.data[0]')" || return 1
  properties="$("${bus[@]}" get-property "$manager" "$object" "$manager.Service" \
    WorkingDirectory Environment EnvironmentFiles UnsetEnvironment ExecStart)" || return 1
  # The installer uses Environment=; a custom EnvironmentFile may have changed since the service started.
  jq -es '.[2].data == []' <<< "$properties" >/dev/null || {
    printf 'Cannot preflight eignex-lab-%s.service with EnvironmentFile overrides\n' "$role" >&2
    return 1
  }
  inherited="$(systemd_manager_property Environment)" || return 1
  directory="$(jq -ers '.[0].data | if . == "" or . == "~" then env.HOME else . end' <<< "$properties")" || return 1
  environment="$(jq -ecs --argjson inherited "$inherited" '
    def key: split("=")[0];
    .[3].data as $unset |
    reduce (($inherited + .[1].data)[]) as $entry ({}; .[($entry | key)] = $entry) |
    [.[] | select((. | key) as $key | . as $entry | ($unset | index($key) // index($entry)) == null)]
  ' <<< "$properties")" || return 1
  if [[ "$role" == nomad-coordinator ]]; then
    config="$(jq -ers '.[4].data | select(length == 1) | .[0][1] | select(.[-2] == "nomad-coordinator") | .[-1]' \
      <<< "$properties")" || {
      printf 'Cannot find the coordinator settings argument in eignex-lab-%s.service\n' "$role" >&2
      return 1
    }
    preflight_service "$candidate" "$directory" "$environment" "$role" "$config"
  else
    preflight_service "$candidate" "$directory" "$environment" "$role"
  fi
}

preflight_installed_services() {
  local candidate="$1" role plist
  case "$(uname -s)" in
  Darwin)
    for role in api runner; do
      plist="/Library/LaunchDaemons/com.eignex.lab.$role.plist"
      preflight_launchd "$candidate" "$role" "$plist" || return 1
    done
    ;;
  Linux)
    for role in api runner; do
      preflight_systemd "$candidate" "$role" || return 1
    done
    ;;
  *) echo 'Unsupported service manager' >&2; return 1 ;;
  esac
  preflight_installed_coordinator "$candidate"
}

preflight_installed_coordinator() {
  local candidate="$1" plist=/Library/LaunchDaemons/com.eignex.lab.nomad-coordinator.plist
  case "$(uname -s)" in
  Darwin)
    [[ ! -f "$plist" ]] || preflight_launchd "$candidate" nomad-coordinator "$plist"
    ;;
  Linux)
    ! systemctl --user is-enabled eignex-lab-nomad-coordinator >/dev/null 2>&1 ||
      preflight_systemd "$candidate" nomad-coordinator
    ;;
  esac
}
